package org.lolicode.moemusic.core.runtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.lolicode.moemusic.api.MoeMusicApi
import org.lolicode.moemusic.api.MoeMusicUser
import org.lolicode.moemusic.api.MusicSource
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.event.OnContentFilterRulesApplied
import org.lolicode.moemusic.api.model.*
import org.lolicode.moemusic.api.permission.MoeMusicPermission
import org.lolicode.moemusic.api.plugin.Plugin
import org.lolicode.moemusic.api.plugin.ServerRuntimeContext
import org.lolicode.moemusic.api.plugin.pluginConfigSpec
import org.lolicode.moemusic.api.service.*
import org.lolicode.moemusic.core.plugin.PluginConfigIO
import org.lolicode.moemusic.core.plugin.PluginManager
import org.lolicode.moemusic.core.plugin.resetPluginTestState
import org.lolicode.moemusic.core.protocol.PacketId
import org.lolicode.moemusic.core.source.SourceOperationBucket
import org.lolicode.moemusic.core.source.SourceUpstreamGuard
import org.lolicode.moemusic.core.transport.NetworkChannel
import java.nio.file.Files
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*

class ServerRuntimeCoordinatorTest {

    @BeforeTest
    fun resetStateBeforeTest() {
        resetPluginTestState()
    }

    @AfterTest
    fun resetStateAfterTest() {
        ServerRuntimeCoordinator.serverShutdown(finalRuntime = true)
        resetPluginTestState()
    }

    @Test
    fun `server shutdown cancels session packet tasks`() = runBlocking {
        val configDir = Files.createTempDirectory("moemusic-session-task-cancel")
        try {
            ServerRuntimeCoordinator.serverInit(
                channel = NoopNetworkChannel,
                configDir = configDir,
                pluginServicesFactory = { _, _, _ -> testPluginServices },
            )
            val started = CompletableDeferred<Unit>()
            val task = ServerRuntimeCoordinator.launchServerSessionTask {
                started.complete(Unit)
                awaitCancellation()
            }

            withTimeout(3_000) { started.await() }
            ServerRuntimeCoordinator.serverShutdown(finalRuntime = false)
            withTimeout(3_000) { task.join() }

            assertTrue(task.isCancelled)
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `reloadServerConfigFromDisk notifies plugin configs before filter and autoplay refresh`() {
        @Serializable
        data class TestConfig(val playlistId: String = "old-playlist")

        val events = Collections.synchronizedList(mutableListOf<String>())
        val activePlaylistId = AtomicReference("old-playlist")
        val recordReloadFetch = AtomicBoolean(false)
        val initialFetch = CountDownLatch(1)
        val reloadFetch = CountDownLatch(1)

        val source = object : MusicSource {
            override val id = "test-reload-order-source"

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("https://example.test/${track.id}"))

            override suspend fun getAutoplayTracks(): List<TrackInfo> {
                val playlistId = activePlaylistId.get()
                if (recordReloadFetch.get()) {
                    events += "autoplay:$playlistId"
                    reloadFetch.countDown()
                } else {
                    initialFetch.countDown()
                }
                return listOf(
                    TrackInfo(id = playlistId, title = "Track $playlistId", artists = listOf("Artist").toArtistInfos(), durationMs = 60_000) { sourceId = "test-reload-order-source" }
                )
            }
        }

        val plugin = object : Plugin {
            override val id = "test-reload-order-plugin-${System.nanoTime()}"
            override val version = "1.0.0"
            override val supportedApiVersions = "*"
            override val configSpec = pluginConfigSpec(::TestConfig) {
                string(
                    "playlist_id",
                    { it.playlistId },
                    updater = { config, value -> config.copy(playlistId = value) },
                )
            }

            override fun onServerRuntimeLoad(ctx: ServerRuntimeContext) {
                activePlaylistId.set(ctx.loadConfig(configSpec).playlistId)
                ctx.registerMusicSource(source)
                ctx.eventBus.subscribe(OnContentFilterRulesApplied::class.java) {
                    events += "filter"
                }
                ctx.onConfigChanged(configSpec) { updated ->
                    activePlaylistId.set(updated.playlistId)
                    events += "plugin:${updated.playlistId}"
                }
            }
        }

        val configDir = Files.createTempDirectory("moemusic-runtime-reload-order")
        try {
            MoeMusicApi.registerPlugin(plugin)
            ServerRuntimeCoordinator.serverInit(
                channel = NoopNetworkChannel,
                configDir = configDir,
                pluginServicesFactory = { _, _, _ -> testPluginServices },
            )
            assertFalse(
                initialFetch.await(150, TimeUnit.MILLISECONDS),
                "idle server without audience should defer initial autoplay fetch",
            )
            ServerRuntimeCoordinator.ensureNativeAudienceLease()
            assertTrue(initialFetch.await(3, TimeUnit.SECONDS), "first audience lease should trigger initial autoplay fetch")

            val configFile = PluginConfigIO.fileFor(configDir, plugin)
            PluginConfigIO.save(configFile, TestConfig(playlistId = "new-playlist"), TestConfig::class)
            events.clear()
            recordReloadFetch.set(true)

            ServerRuntimeCoordinator.reloadServerConfigFromDisk()

            assertTrue(reloadFetch.await(3, TimeUnit.SECONDS), "reload should refresh autoplay while audience is active")
            assertEquals(
                listOf("plugin:new-playlist", "filter", "autoplay:new-playlist"),
                synchronized(events) { events.toList() },
            )
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `reloadServerConfigFromDisk clears upstream circuit breaker state`() {
        val configDir = Files.createTempDirectory("moemusic-runtime-reload-breaker-test")
        try {
            ServerRuntimeCoordinator.serverInit(
                channel = NoopNetworkChannel,
                configDir = configDir,
                pluginServicesFactory = { _, _, _ -> testPluginServices },
            )
            SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK)
            SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK)
            assertTrue(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.PLAYBACK))

            ServerRuntimeCoordinator.reloadServerConfigFromDisk()

            assertFalse(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.PLAYBACK))
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `applyReloadableServerConfig and plugin notifyConfigChanged clear playback cache and plugin breaker`() = runBlocking {
        @Serializable
        data class LiveCacheConfig(val playlistId: String = "initial")

        val configDir = Files.createTempDirectory("moemusic-runtime-live-config-cache-test")
        val resolveCalls = AtomicInteger(0)
        val plugin = object : Plugin {
            override val id: String = "live-cache-plugin"
            override val version: String = "1.0.0"
            override val supportedApiVersions: String = "*"
            override val configSpec = pluginConfigSpec(::LiveCacheConfig) {
                string("playlist_id", getter = LiveCacheConfig::playlistId, updater = { cfg, v -> cfg.copy(playlistId = v) })
            }

            override fun onServerRuntimeLoad(ctx: ServerRuntimeContext) {
                ctx.registerMusicSource(object : MusicSource {
                    override val id: String = "live-cache-source"
                    override val supportsDeferredMetadataRefresh: Boolean = false
                    override val supportsAutoplay: Boolean = false
                    override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                        val call = resolveCalls.incrementAndGet()
                        return PlaybackResolution(
                            PlaybackResource("https://cdn.example.com/${track.id}-$call.mp3") {
                                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L
                            }
                        )
                    }
                })
            }
        }
        try {
            MoeMusicApi.registerPlugin(plugin)
            ServerRuntimeCoordinator.serverInit(
                channel = NoopNetworkChannel,
                configDir = configDir,
                pluginServicesFactory = { _, _, _ -> testPluginServices },
            )
            val ctrl = ServerRuntimeCoordinator.playbackController
            val track = TrackInfo("t1", "Track 1", emptyList(), 60_000L) { sourceId = "live-cache-source" }

            ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            assertEquals(1, resolveCalls.get())

            // Replaying before config change reuses cached playback URL.
            ctrl.stop()
            ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            assertEquals(1, resolveCalls.get())

            // applyReloadableServerConfig clears playback cache.
            ServerRuntimeCoordinator.applyReloadableServerConfig()
            ctrl.stop()
            ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            assertEquals(2, resolveCalls.get())

            // PluginManager.notifyConfigChanged clears both playback cache and that plugin's breaker.
            SourceUpstreamGuard.recordRateLimit("live-cache-source", SourceOperationBucket.PLAYBACK)
            SourceUpstreamGuard.recordRateLimit("live-cache-source", SourceOperationBucket.PLAYBACK)
            SourceUpstreamGuard.recordRateLimit("other-source", SourceOperationBucket.PLAYBACK)
            SourceUpstreamGuard.recordRateLimit("other-source", SourceOperationBucket.PLAYBACK)
            PluginManager.notifyConfigChanged(plugin.id, LiveCacheConfig(playlistId = "updated"))
            assertFalse(SourceUpstreamGuard.isOpen("live-cache-source", SourceOperationBucket.PLAYBACK))
            assertTrue(SourceUpstreamGuard.isOpen("other-source", SourceOperationBucket.PLAYBACK))

            ctrl.stop()
            ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            assertEquals(3, resolveCalls.get())
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `single plugin config update wakes idle autoplay while disk reload does not double fetch`() {
        @Serializable
        data class AutoplayToggleConfig(val enabled: Boolean = false)

        val configDir = Files.createTempDirectory("moemusic-runtime-plugin-autoplay-wake-test")
        val autoplayEnabled = AtomicBoolean(false)
        val fetchCalls = AtomicInteger(0)
        val plugin = object : Plugin {
            override val id: String = "autoplay-toggle-plugin"
            override val version: String = "1.0.0"
            override val supportedApiVersions: String = "*"
            override val configSpec = pluginConfigSpec(::AutoplayToggleConfig) {
                boolean("enabled", getter = AutoplayToggleConfig::enabled, updater = { cfg, v -> cfg.copy(enabled = v) })
            }

            override fun onServerRuntimeLoad(ctx: ServerRuntimeContext) {
                ctx.registerMusicSource(object : MusicSource {
                    override val id: String = "autoplay-toggle-source"
                    override val supportsDeferredMetadataRefresh: Boolean = false
                    override val supportsAutoplay: Boolean
                        get() = autoplayEnabled.get()

                    override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                        PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.mp3"))

                    override suspend fun getAutoplayTracks(): List<TrackInfo> {
                        fetchCalls.incrementAndGet()
                        return if (autoplayEnabled.get()) {
                            listOf(TrackInfo("ap-1", "Autoplay 1", emptyList(), 60_000L) { sourceId = id })
                        } else {
                            emptyList()
                        }
                    }
                })
                ctx.onConfigChanged(configSpec) { updated ->
                    autoplayEnabled.set(updated.enabled)
                }
            }
        }
        try {
            MoeMusicApi.registerPlugin(plugin)
            ServerRuntimeCoordinator.serverInit(
                channel = NoopNetworkChannel,
                configDir = configDir,
                pluginServicesFactory = { _, _, _ -> testPluginServices },
            )
            // First audience joins while plugin has supportsAutoplay == false -> no fetch.
            ServerRuntimeCoordinator.ensureNativeAudienceLease()
            Thread.sleep(100)
            assertEquals(0, fetchCalls.get())

            // Live single-plugin config update enables autoplay -> wakes idle AutoplayManager immediately.
            PluginManager.notifyConfigChanged(plugin.id, AutoplayToggleConfig(enabled = true))
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline && fetchCalls.get() < 1) {
                Thread.sleep(10)
            }
            assertEquals(1, fetchCalls.get(), "live plugin config change should wake idle autoplay when audience is present")

            // Disk reload refreshes AutoplayManager once without pre-fetching on the soon-to-be-closed old manager.
            val beforeReload = fetchCalls.get()
            Files.writeString(
                requireNotNull(PluginManager.pluginConfigFile(plugin)),
                "enabled = true\n",
            )
            ServerRuntimeCoordinator.reloadServerConfigFromDisk()
            val reloadDeadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < reloadDeadline && fetchCalls.get() < beforeReload + 1) {
                Thread.sleep(10)
            }
            Thread.sleep(120)
            assertEquals(
                beforeReload + 1,
                fetchCalls.get(),
                "reloadServerConfigFromDisk must fetch once on the rebuilt AutoplayManager, not twice",
            )
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `reloadServerConfigFromDisk wakes deferred user tracks immediately after clearing breakers`() {
        val configDir = Files.createTempDirectory("moemusic-runtime-reload-wake-user-queue-test")
        val failFirst = AtomicBoolean(true)
        val plugin = object : Plugin {
            override val id: String = "reload-wake-plugin"
            override val version: String = "1.0.0"
            override val supportedApiVersions: String = "*"

            override fun onServerRuntimeLoad(ctx: ServerRuntimeContext) {
                ctx.registerMusicSource(object : MusicSource {
                    override val id: String = "reload-wake-source"
                    override val supportsDeferredMetadataRefresh: Boolean = false
                    override val supportsAutoplay: Boolean = false
                    override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                        if (failFirst.get()) {
                            throw SourceRateLimitException()
                        }
                        return PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.mp3"))
                    }
                })
            }
        }
        try {
            MoeMusicApi.registerPlugin(plugin)
            ServerRuntimeCoordinator.serverInit(
                channel = NoopNetworkChannel,
                configDir = configDir,
                pluginServicesFactory = { _, _, _ -> testPluginServices },
            )
            ServerRuntimeCoordinator.ensureNativeAudienceLease()
            val ctrl = ServerRuntimeCoordinator.playbackController
            ctrl.graceRetryDelayMs = 20L
            ctrl.enqueueAndPlay(TrackInfo("deferred-1", "Deferred 1", emptyList(), 60_000L) { sourceId = "reload-wake-source" })

            val rlDeadline = System.currentTimeMillis() + 2_000L
            while (
                System.currentTimeMillis() < rlDeadline &&
                (!SourceUpstreamGuard.isOpen("reload-wake-source", SourceOperationBucket.PLAYBACK) ||
                    ctrl.isSkipInFlight ||
                    ctrl.userQueueSize() != 1)
            ) {
                Thread.sleep(10)
            }
            assertTrue(SourceUpstreamGuard.isOpen("reload-wake-source", SourceOperationBucket.PLAYBACK))
            assertFalse(ctrl.isSkipInFlight)
            assertEquals(1, ctrl.userQueueSize())
            assertNull(ctrl.currentContext)

            // Fix upstream and run disk reload -> breaker clears and deferred user track starts immediately.
            failFirst.set(false)
            ServerRuntimeCoordinator.reloadServerConfigFromDisk()
            val wakeDeadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < wakeDeadline && ctrl.currentContext?.track?.id != "deferred-1") {
                Thread.sleep(10)
            }
            assertEquals("deferred-1", ctrl.currentContext?.track?.id)
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    private val testPluginServices = ServerPluginServices(
        permissionService = AllowAllPermissionService,
        userActionService = UnusedUserActionService,
        mediaProbeService = NoopMediaProbeService,
    )

    private object NoopNetworkChannel : NetworkChannel {
        override fun sendToServer(packetId: PacketId, payload: ByteArray) = Unit
        override fun sendToClient(user: MoeMusicUser, packetId: PacketId, payload: ByteArray) = Unit
        override fun sendToAllClients(packetId: PacketId, payload: ByteArray) = Unit
    }

    private object AllowAllPermissionService : IPermissionService {
        override fun has(permission: MoeMusicPermission, user: MoeMusicUser): Boolean = true
        override fun require(permission: MoeMusicPermission, user: MoeMusicUser?) = Unit
    }

    private object NoopMediaProbeService : IMediaProbeService {
        override suspend fun probeHttp(url: String, headers: Map<String, String>): UserResult<MediaProbeResult?> =
            UserResult.Success(null)
    }

    private object UnusedUserActionService : IUserActionService {
        override suspend fun search(query: SearchQuery, submitter: MoeMusicUser?): SearchResult = error("unused")

        override suspend fun submitBySourceAndId(
            sourceId: String,
            trackId: String,
            submitter: MoeMusicUser?,
            mode: TrackAddMode,
        ): SubmitOutcome = error("unused")

        override suspend fun submitBySelection(
            sourceId: String,
            selectionId: String,
            submitter: MoeMusicUser?,
            mode: TrackAddMode,
        ): SelectionSubmitOutcome = error("unused")

        override suspend fun submitResolved(
            track: TrackInfo,
            submitter: MoeMusicUser?,
            mode: TrackAddMode,
        ): SubmitOutcome = SubmitOutcome(track, TrackAddResult.QUEUED)

        override suspend fun submitIdentifier(
            identifier: String,
            submitter: MoeMusicUser?,
            mode: TrackAddMode,
        ): IdentifierSubmitOutcome = error("unused")

        override fun removeQueuedTrack(
            sourceId: String,
            trackId: String,
            requester: MoeMusicUser?,
        ): QueueRemoveOutcome = error("unused")

        override fun controlPlayback(
            action: PlaybackAction,
            requester: MoeMusicUser?,
            positionMs: Long,
        ): PlaybackActionOutcome = error("unused")
    }
}
