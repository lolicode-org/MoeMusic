package org.lolicode.moemusic.core.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.parallel.ResourceLock
import org.lolicode.moemusic.api.*
import org.lolicode.moemusic.api.event.*
import org.lolicode.moemusic.api.model.*
import org.lolicode.moemusic.api.service.QueueRemoveResult
import org.lolicode.moemusic.core.config.AutoplayConfig
import org.lolicode.moemusic.core.config.MediaPolicyConfig
import org.lolicode.moemusic.core.config.ModConfigManager
import org.lolicode.moemusic.core.config.MoeMusicConfig
import org.lolicode.moemusic.core.event.EventBusImpl
import org.lolicode.moemusic.core.playback.audience.PlaybackAudienceLeaseCoordinator
import org.lolicode.moemusic.core.playback.autoplay.AutoplayManager
import org.lolicode.moemusic.core.source.SourceOperationBucket
import org.lolicode.moemusic.core.source.SourceUpstreamGuard
import org.lolicode.moemusic.core.source.builtin.HttpMusicSource
import org.lolicode.moemusic.core.transport.NetworkChannel
import org.lolicode.moemusic.core.protocol.PacketId
import org.lolicode.moemusic.core.protocol.PacketIds
import org.lolicode.moemusic.core.protocol.proto.PlaybackSnapshotPush
import org.lolicode.moemusic.core.protocol.proto.PlaybackSnapshotPushReason
import org.lolicode.moemusic.core.protocol.proto.PlaybackStateProto
import org.lolicode.moemusic.core.protocol.proto.StateUpdate
import org.lolicode.moemusic.core.plugin.PluginManager
import java.nio.file.Files
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

// ---------------------------------------------------------------------------
// Test doubles
// ---------------------------------------------------------------------------

private const val SAMPLE_SOURCE_ID = "test-source"

private val SAMPLE_TRACK = TrackInfo(id = "test-1", title = "Test Track", artists = listOf("Test Artist").toArtistInfos(), durationMs = 180_000) { sourceId = SAMPLE_SOURCE_ID }

private const val RESOLVED_PLAYBACK_URL = "https://cdn.example.com/audio/test-1.mp3?sig=abc123"
private val RESOLVED_PLAYBACK = PlaybackResource(url = RESOLVED_PLAYBACK_URL) { headers = mapOf(
        "Referer" to "https://example.com/player",
        "User-Agent" to "MoeMusic-Test/1.0",
    ) }

// For HTTP-source tests, the id IS the URL.
private fun TrackInfo.directPlayback(): PlaybackResource = PlaybackResource(id.takeIf { it.startsWith("http") } ?: "https://example.com/audio.mp3")

/**
 * A test [MusicSource] that resolves any track belonging to [SAMPLE_SOURCE_ID] by returning
 * a [PlaybackResource] built from [TrackInfo.id] as a local test URL. Used to satisfy
 * [ServerPlaybackController.resolveTrackForPlayback] in tests that do not exercise resolution errors.
 */
private val SAMPLE_SOURCE = object : MusicSource {
    override val id: String = SAMPLE_SOURCE_ID
    override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
        PlaybackResolution(track.directPlayback())
}

private val SAMPLE_PLAYER = object : MoeMusicUser() {
    override val displayName: String = "tester"
    override val id: UUID = UUID.randomUUID()
    override val locale: String = "en_us"
    override fun hasPermission(permission: String, defaultLevel: Int): Boolean = false
}

private class CapturingChannel : NetworkChannel {
    data class Packet(val id: PacketId, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as Packet

            if (id != other.id) return false
            if (!payload.contentEquals(other.payload)) return false

            return true
        }

        override fun hashCode(): Int {
            var result = id.hashCode()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    val broadcasts = CopyOnWriteArrayList<Packet>()
    val clientPackets = CopyOnWriteArrayList<Pair<MoeMusicUser, Packet>>()
    var throwOnBroadcast = false

    override fun sendToServer(packetId: PacketId, payload: ByteArray) = Unit
    override fun sendToClient(user: MoeMusicUser, packetId: PacketId, payload: ByteArray) {
        clientPackets += user to Packet(packetId, payload)
    }
    override fun sendToAllClients(packetId: PacketId, payload: ByteArray) {
        if (throwOnBroadcast) throw IllegalStateException("network closed")
        broadcasts += Packet(packetId, payload)
    }
}

private fun freshController(queue: TrackQueue = TrackQueue()): Pair<ServerPlaybackController, CapturingChannel> {
    val channel = CapturingChannel()
    val ctrl = ServerPlaybackController(
        channel = channel,
        queue = queue,
        eventBus = EventBusImpl(),
    )
    return ctrl to channel
}

/**
 * Runs [block] with [SAMPLE_SOURCE] registered in [PluginManager.musicSources], removing it after.
 */
private fun withSampleSource(block: () -> Unit) {
    PluginManager.musicSources += SAMPLE_SOURCE
    try {
        block()
    } finally {
        PluginManager.musicSources -= SAMPLE_SOURCE
    }
}

private suspend fun withSampleSourceSuspend(block: suspend () -> Unit) {
    PluginManager.musicSources += SAMPLE_SOURCE
    try {
        block()
    } finally {
        PluginManager.musicSources -= SAMPLE_SOURCE
    }
}

private fun awaitCondition(timeoutMs: Long = 1_000, condition: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (System.nanoTime() < deadline) {
        if (condition()) return true
        Thread.sleep(10)
    }
    return condition()
}

// ---------------------------------------------------------------------------
// TrackQueue tests
// ---------------------------------------------------------------------------

@ResourceLock("PluginManager")
class TrackQueueTest {

    @Test
    fun `user queue takes priority over autoplay supplier`() {
        val queue = TrackQueue()
        val autoplay = TrackInfo("autoplay", "Autoplay", listOf("Bot").toArtistInfos(), 60_000)
        val userTrack = TrackInfo("player", "Player", listOf("Human").toArtistInfos(), 60_000)

        queue.autoplaySupplier = { autoplay }
        queue.enqueueUser(userTrack)

        val next = queue.nextTrack()?.track
        assertEquals(userTrack.id, next?.id, "User track should come first")
        assertEquals(autoplay.id, queue.nextTrack()?.track?.id, "Autoplay track should come second via supplier")
    }

    @Test
    fun `nextTrack returns null when both queues empty`() {
        val queue = TrackQueue()
        assertNull(queue.nextTrack())
    }

    @Test
    fun `multiple user tracks preserve FIFO order`() {
        val queue = TrackQueue()
        val t1 = SAMPLE_TRACK.copy { id = "a" }
        val t2 = SAMPLE_TRACK.copy { id = "b" }
        val t3 = SAMPLE_TRACK.copy { id = "c" }
        queue.enqueueUser(t1)
        queue.enqueueUser(t2)
        queue.enqueueUser(t3)
        assertEquals(listOf("a", "b", "c"), listOf(queue.nextTrack()?.track?.id, queue.nextTrack()?.track?.id, queue.nextTrack()?.track?.id))
    }

    @Test
    fun `enqueueUserIfAbsent rejects duplicate source track already queued`() {
        val queue = TrackQueue()
        val queued = SAMPLE_TRACK.copy { id = "same"; sourceId = "ncm" }
        val duplicate = queued.copy { title = "Renamed" }

        assertTrue(queue.enqueueUserIfAbsent(queued))
        assertFalse(queue.enqueueUserIfAbsent(duplicate))
        assertEquals(listOf(queued.id), queue.userQueueSnapshot().map { it.id })
    }

    @Test
    fun `enqueueUserIfAbsent tracks without source identity are never deduplicated`() {
        val queue = TrackQueue()
        // Both have no sourceId — matchesQueueIdentity returns false, so both are allowed
        val a = SAMPLE_TRACK.copy { id = ""; sourceId = null }
        val b = a.copy { title = "Another Title" }

        assertTrue(queue.enqueueUserIfAbsent(a))
        assertTrue(queue.enqueueUserIfAbsent(b), "no source identity — dedup is not possible")
        assertEquals(2, queue.userQueueSize())
    }

    @Test
    fun `distinctSubmitterNames extracts unique non-blank user names`() {
        val queue = TrackQueue()
        val t1 = SAMPLE_TRACK.copy { id = "t1"; submittedByUserName = "Alice" }
        val t2 = SAMPLE_TRACK.copy { id = "t2"; submittedByUserName = "Bob" }
        val t3 = SAMPLE_TRACK.copy { id = "t3"; submittedByUserName = "Alice" }
        val t4 = SAMPLE_TRACK.copy { id = "t4"; submittedByUserName = "" }
        val t5 = SAMPLE_TRACK.copy { id = "t5"; submittedByUserName = null }

        queue.enqueueUser(t1)
        queue.enqueueUser(t2)
        queue.enqueueUser(t3)
        queue.enqueueUser(t4)
        queue.enqueueUser(t5)

        assertEquals(setOf("Alice", "Bob"), queue.distinctSubmitterNames())
    }

    @Test
    fun `getQueuedTrack returns track at index or null`() {
        val queue = TrackQueue()
        val t1 = SAMPLE_TRACK.copy { id = "track-0" }
        val t2 = SAMPLE_TRACK.copy { id = "track-1" }
        queue.enqueueUser(t1)
        queue.enqueueUser(t2)

        assertNull(queue.getQueuedTrack(-1))
        assertEquals("track-0", queue.getQueuedTrack(0)?.id)
        assertEquals("track-1", queue.getQueuedTrack(1)?.id)
        assertNull(queue.getQueuedTrack(2))
    }

    @Test
    fun `enqueueAndPlay rejects duplicate of current track`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())

        assertFailsWith<AlreadyQueuedException> {
            ctrl.enqueueAndPlay(SAMPLE_TRACK.copy { title = "Renamed" })
        }
    }

    @Test
    fun `removeUserTrack allows the original enqueuer without bypass permission`() {
        val queue = TrackQueue()
        val owner = UUID.randomUUID()
        val other = UUID.randomUUID()
        val queued = SAMPLE_TRACK.copy { id = "owned-track" }
        queue.enqueueUser(queued, enqueuedBy = owner)

        assertEquals(
            TrackQueue.UserQueueRemovalResult.FORBIDDEN,
            queue.removeUserTrack(sourceId = SAMPLE_SOURCE_ID, trackId = "owned-track", requesterId = other, bypassOwnership = false),
        )
        assertEquals(
            TrackQueue.UserQueueRemovalResult.REMOVED,
            queue.removeUserTrack(sourceId = SAMPLE_SOURCE_ID, trackId = "owned-track", requesterId = owner, bypassOwnership = false),
        )
        assertTrue(queue.userQueueSnapshot().isEmpty())
    }

    @Test
    fun `removeUserTrack allows privileged removal of another users track`() {
        val queue = TrackQueue()
        val owner = UUID.randomUUID()
        val moderator = UUID.randomUUID()
        val queued = SAMPLE_TRACK.copy { id = "moderated-track" }
        queue.enqueueUser(queued, enqueuedBy = owner)

        assertEquals(
            TrackQueue.UserQueueRemovalResult.REMOVED,
            queue.removeUserTrack(sourceId = SAMPLE_SOURCE_ID, trackId = "moderated-track", requesterId = moderator, bypassOwnership = true),
        )
        assertTrue(queue.userQueueSnapshot().isEmpty())
    }

    @Test
    fun `removeUserTrack matches the exact queued source and track identity`() {
        val queue = TrackQueue()
        val first = SAMPLE_TRACK.copy { sourceId = "alpha"; id = "shared" }
        val second = SAMPLE_TRACK.copy { sourceId = "beta"; id = "shared"; title = "Other Source" }
        queue.enqueueUser(first)
        queue.enqueueUser(second)

        assertEquals(
            TrackQueue.UserQueueRemovalResult.REMOVED,
            queue.removeUserTrack(sourceId = "beta", trackId = "shared", requesterId = null, bypassOwnership = true),
        )
        assertEquals(listOf(first.id), queue.userQueueSnapshot().map { it.id })
    }

    @Test
    fun `enqueueUser stamps unique queueEntryId when missing`() {
        val queue = TrackQueue()
        val track1 = SAMPLE_TRACK.copy { id = "t1" }
        val track2 = SAMPLE_TRACK.copy { id = "t2" }
        queue.enqueueUser(track1)
        queue.enqueueUser(track2)

        val snapshot = queue.userQueueSnapshot()
        assertEquals(2, snapshot.size)
        assertNotNull(snapshot[0].queueEntryId)
        assertNotNull(snapshot[1].queueEntryId)
        assertNotEquals(snapshot[0].queueEntryId, snapshot[1].queueEntryId)
    }

    @Test
    fun `enqueueUserIfAbsent restamps caller supplied queueEntryId`() {
        val queue = TrackQueue()
        val supplied = SAMPLE_TRACK.copy { id = "conditional-entry"; queueEntryId = "caller-supplied" }

        assertTrue(queue.enqueueUserIfAbsent(supplied))
        assertNotEquals("caller-supplied", queue.userQueueSnapshot().single().queueEntryId)
    }

    @Test
    fun `removeUserTrack with queueEntryId removes exact instance among duplicates`() {
        val queue = TrackQueue()
        val user1 = UUID.randomUUID()
        val user2 = UUID.randomUUID()
        val track1 = SAMPLE_TRACK.copy {
            id = "duplicate-track"
            title = "Submission 1"
            queueEntryId = "caller-supplied"
        }
        val track2 = SAMPLE_TRACK.copy {
            id = "duplicate-track"
            title = "Submission 2"
            queueEntryId = "caller-supplied"
        }
        queue.enqueueUser(track1, enqueuedBy = user1)
        queue.enqueueUser(track2, enqueuedBy = user2)

        val snapshot = queue.userQueueSnapshot()
        val entry1 = snapshot[0].queueEntryId!!
        val entry2 = snapshot[1].queueEntryId!!

        // User 2 removes their own track via queueEntryId
        val details = queue.removeUserTrackDetailed(
            sourceId = SAMPLE_SOURCE_ID,
            trackId = "duplicate-track",
            queueEntryId = entry2,
            requesterId = user2,
            bypassOwnership = false,
        )
        assertEquals(TrackQueue.UserQueueRemovalResult.REMOVED, details.result)
        assertEquals("Submission 2", details.removedTrack?.title)

        val remaining = queue.userQueueSnapshot()
        assertEquals(1, remaining.size)
        assertEquals(entry1, remaining[0].queueEntryId)
        assertEquals("Submission 1", remaining[0].title)
    }

    @Test
    fun `removeUserTrack without queueEntryId prefers requesters own instance when duplicates exist`() {
        val queue = TrackQueue()
        val user1 = UUID.randomUUID()
        val user2 = UUID.randomUUID()
        val track1 = SAMPLE_TRACK.copy { id = "duplicate-track"; title = "User 1 Track" }
        val track2 = SAMPLE_TRACK.copy { id = "duplicate-track"; title = "User 2 Track" }
        queue.enqueueUser(track1, enqueuedBy = user1)
        queue.enqueueUser(track2, enqueuedBy = user2)

        // User 2 removes without queueEntryId, non-bypass: should target track2 (User 2's own track) instead of failing on track1
        val details = queue.removeUserTrackDetailed(
            sourceId = SAMPLE_SOURCE_ID,
            trackId = "duplicate-track",
            queueEntryId = null,
            requesterId = user2,
            bypassOwnership = false,
        )
        assertEquals(TrackQueue.UserQueueRemovalResult.REMOVED, details.result)
        assertEquals("User 2 Track", details.removedTrack?.title)

        val remaining = queue.userQueueSnapshot()
        assertEquals(1, remaining.size)
        assertEquals("User 1 Track", remaining[0].title)
    }

    @Test
    fun `removeUserTrack with queueEntryId rejects removal when non-moderator targets another users entry`() {
        val queue = TrackQueue()
        val user1 = UUID.randomUUID()
        val user2 = UUID.randomUUID()
        val track1 = SAMPLE_TRACK.copy { id = "track-1" }
        queue.enqueueUser(track1, enqueuedBy = user1)

        val entry1 = queue.userQueueSnapshot()[0].queueEntryId!!

        val details = queue.removeUserTrackDetailed(
            sourceId = SAMPLE_SOURCE_ID,
            trackId = "track-1",
            queueEntryId = entry1,
            requesterId = user2,
            bypassOwnership = false,
        )
        assertEquals(TrackQueue.UserQueueRemovalResult.FORBIDDEN, details.result)
        assertEquals(1, queue.userQueueSnapshot().size)
    }

    @Test
    fun `clearUserQueue clears only requested user tracks for self`() {
        val queue = TrackQueue()
        val user1 = UUID.randomUUID()
        val user2 = UUID.randomUUID()
        queue.enqueueUser(SAMPLE_TRACK.copy { id = "t1"; title = "T1" }, enqueuedBy = user1)
        queue.enqueueUser(SAMPLE_TRACK.copy { id = "t2"; title = "T2" }, enqueuedBy = user2)
        queue.enqueueUser(SAMPLE_TRACK.copy { id = "t3"; title = "T3" }, enqueuedBy = user1)

        val outcome = queue.clearUserQueue(targetUserId = user1, targetUserName = null, requesterId = user1, bypassOwnership = false)
        assertEquals(2, outcome.removedCount)
        assertEquals(listOf("t1", "t3"), outcome.removedTracks.map { it.id })
        val remaining = queue.userQueueSnapshot()
        assertEquals(1, remaining.size)
        assertEquals("t2", remaining[0].id)
    }

    @Test
    fun `clearUserQueue clears all tracks when target is null and bypass is true`() {
        val queue = TrackQueue()
        val user1 = UUID.randomUUID()
        val user2 = UUID.randomUUID()
        val mod = UUID.randomUUID()
        queue.enqueueUser(SAMPLE_TRACK.copy { id = "t1"; title = "T1" }, enqueuedBy = user1)
        queue.enqueueUser(SAMPLE_TRACK.copy { id = "t2"; title = "T2" }, enqueuedBy = user2)

        val outcome = queue.clearUserQueue(targetUserId = null, targetUserName = null, requesterId = mod, bypassOwnership = true)
        assertEquals(2, outcome.removedCount)
        assertTrue(queue.userQueueSnapshot().isEmpty())
    }

    @Test
    fun `clearUserQueue rejects clearing all tracks when bypass is false`() {
        val queue = TrackQueue()
        val user1 = UUID.randomUUID()
        queue.enqueueUser(SAMPLE_TRACK.copy { id = "t1"; title = "T1" }, enqueuedBy = user1)

        val outcome = queue.clearUserQueue(targetUserId = null, targetUserName = null, requesterId = user1, bypassOwnership = false)
        assertEquals(0, outcome.removedCount)
        assertEquals(1, queue.userQueueSnapshot().size)
    }

    @Test
    fun `clearUserQueue rejects clearing another users tracks without bypass`() {
        val queue = TrackQueue()
        val user1 = UUID.randomUUID()
        val user2 = UUID.randomUUID()
        queue.enqueueUser(SAMPLE_TRACK.copy { id = "t1"; title = "T1" }, enqueuedBy = user2)

        val outcome = queue.clearUserQueue(targetUserId = user2, targetUserName = null, requesterId = user1, bypassOwnership = false)
        assertEquals(0, outcome.removedCount)
        assertEquals(1, queue.userQueueSnapshot().size)
    }

    @Test
    fun `clearUserQueue matches offline player by targetUserName`() {
        val queue = TrackQueue()
        val mod = UUID.randomUUID()
        val track = SAMPLE_TRACK.copy {
            id = "offline-t1"
            title = "Offline Track"
            submittedByUserName = "OfflineUser"
        }
        queue.enqueueUser(track)

        val outcome = queue.clearUserQueue(targetUserId = null, targetUserName = "offlineuser", requesterId = mod, bypassOwnership = true)
        assertEquals(1, outcome.removedCount)
        assertEquals("offline-t1", outcome.removedTracks[0].id)
        assertTrue(queue.userQueueSnapshot().isEmpty())
    }

    @Test
    fun `clearUserQueue does not clear tracks when targetUserName is blank even if bypass is true`() {
        val queue = TrackQueue()
        val mod = UUID.randomUUID()
        val track = SAMPLE_TRACK.copy {
            id = "offline-t1"
            title = "Offline Track"
            submittedByUserName = "OfflineUser"
        }
        queue.enqueueUser(track)

        val outcome = queue.clearUserQueue(targetUserId = null, targetUserName = "   ", requesterId = mod, bypassOwnership = true)
        assertEquals(0, outcome.removedCount)
        assertEquals(1, queue.userQueueSnapshot().size)
    }

    @Test
    fun `autoplay manager notifies when initial async deck becomes available`() {
        val queue = TrackQueue()
        val latch = CountDownLatch(1)
        val manager = AutoplayManager(
            config = AutoplayConfig(enabled = true, maxTracksPerSource = 10),
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
        )
        val source = object : MusicSource {
            override val id: String = "test-autoplay"

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = TODO()

            override suspend fun getAutoplayTracks(): List<TrackInfo> = listOf(
                SAMPLE_TRACK.copy { id = "autoplay-1"; sourceId = "test-autoplay" },
            )
        }

        manager.initialize(queue, listOf(source)) { latch.countDown() }

        assertTrue(latch.await(3, TimeUnit.SECONDS), "Initial autoplay refetch should notify when tracks become available")
        assertEquals("autoplay-1", queue.nextTrack()?.track?.id)
    }

    @Test
    fun `autoplay manager throttles repeated empty refetch attempts`() {
        val queue = TrackQueue()
        val fetchCount = AtomicInteger(0)
        val manager = AutoplayManager(
            config = AutoplayConfig(enabled = true, maxTracksPerSource = 10),
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            minimumRefetchIntervalMs = 5_000L,
        )
        val source = object : MusicSource {
            override val id: String = "empty-autoplay"
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = TODO()

            override suspend fun getAutoplayTracks(): List<TrackInfo> {
                fetchCount.incrementAndGet()
                return emptyList()
            }
        }

        try {
            manager.initialize(queue, listOf(source))
            assertTrue(awaitCondition(timeoutMs = 1_000) { fetchCount.get() == 1 })

            repeat(5) {
                assertNull(queue.nextTrack())
            }
            Thread.sleep(100)

            assertEquals(1, fetchCount.get(), "empty autoplay decks should not retrigger immediate refetch loops")
        } finally {
            manager.close()
        }
    }

    @Test
    fun `autoplay failure does not trigger repeated immediate refetches`() {
        val queue = TrackQueue()
        val controller = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = queue,
            eventBus = EventBusImpl(),
        )
        val autoplayFetchCount = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = "broken-autoplay"

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = throw SourceNetworkException()

            override suspend fun getAutoplayTracks(): List<TrackInfo> {
                val count = autoplayFetchCount.incrementAndGet()
                return listOf(
                    SAMPLE_TRACK.copy { id = "broken-autoplay-$count"; sourceId = "broken-autoplay" },
                )
            }
        }
        val manager = AutoplayManager(
            config = AutoplayConfig(enabled = true, maxTracksPerSource = 10),
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            minimumRefetchIntervalMs = 5_000L,
        )
        PluginManager.musicSources += source
        try {
            manager.initialize(queue, listOf(source), controller::startNextIfStopped)

            assertTrue(awaitCondition(timeoutMs = 1_000) { autoplayFetchCount.get() >= 1 })
            Thread.sleep(200)

            assertTrue(autoplayFetchCount.get() <= 2, "all-fail autoplay tracks should not hammer autoplay refetches")
            assertNull(controller.currentContext)
        } finally {
            manager.close()
            controller.cancelBackgroundJobs()
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `deferred autoplay manager waits until ensureInitialFetchTriggered`() {
        val queue = TrackQueue()
        val fetchCalls = AtomicInteger(0)
        val latch = CountDownLatch(1)
        val source = object : MusicSource {
            override val id: String = "deferred-autoplay"
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = TODO()
            override suspend fun getAutoplayTracks(): List<TrackInfo> {
                fetchCalls.incrementAndGet()
                return listOf(SAMPLE_TRACK.copy { id = "deferred-1"; sourceId = "deferred-autoplay" })
            }
        }
        val manager = AutoplayManager(
            config = AutoplayConfig(enabled = true, maxTracksPerSource = 10),
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            deferInitialFetch = true,
        )

        manager.initialize(queue, listOf(source)) { latch.countDown() }
        Thread.sleep(100)
        assertEquals(0, fetchCalls.get(), "deferred autoplay should not fetch before audience arrives")

        manager.ensureInitialFetchTriggered()
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(1, fetchCalls.get())
        assertEquals("deferred-1", queue.nextTrack()?.track?.id)
    }

    @Test
    fun `autoplay manager skips sources whose playback circuit breaker is open`() {
        SourceUpstreamGuard.resetForTests()
        try {
            val queue = TrackQueue()
            val blockedCalls = AtomicInteger(0)
            val healthyCalls = AtomicInteger(0)
            val latch = CountDownLatch(1)

            val blockedSource = object : MusicSource {
                override val id: String = "blocked-autoplay"
                override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = TODO()
                override suspend fun getAutoplayTracks(): List<TrackInfo> {
                    blockedCalls.incrementAndGet()
                    return listOf(SAMPLE_TRACK.copy { id = "blocked-1"; sourceId = "blocked-autoplay" })
                }
            }
            val healthySource = object : MusicSource {
                override val id: String = "healthy-autoplay"
                override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = TODO()
                override suspend fun getAutoplayTracks(): List<TrackInfo> {
                    healthyCalls.incrementAndGet()
                    return listOf(SAMPLE_TRACK.copy { id = "healthy-1"; sourceId = "healthy-autoplay" })
                }
            }

            SourceUpstreamGuard.recordRateLimit(blockedSource.id, SourceOperationBucket.PLAYBACK)
            SourceUpstreamGuard.recordRateLimit(blockedSource.id, SourceOperationBucket.PLAYBACK)
            val manager = AutoplayManager(
                config = AutoplayConfig(enabled = true, maxTracksPerSource = 10),
                scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            )
            manager.initialize(queue, listOf(blockedSource, healthySource)) { latch.countDown() }

            assertTrue(latch.await(2, TimeUnit.SECONDS))
            assertEquals(0, blockedCalls.get())
            assertEquals(1, healthyCalls.get())
            assertEquals("healthy-1", queue.nextTrack()?.track?.id)
        } finally {
            SourceUpstreamGuard.resetForTests()
        }
    }
}

// ---------------------------------------------------------------------------
// ServerPlaybackController tests
// ---------------------------------------------------------------------------

@ResourceLock("PluginManager")
class ServerPlaybackControllerTest {

    @BeforeEach
    fun resetGuardBefore() {
        SourceUpstreamGuard.resetForTests()
    }

    @AfterEach
    fun resetConfig() {
        ModConfigManager.save(MoeMusicConfig())
        SourceUpstreamGuard.resetForTests()
    }

    @Test
    fun `play broadcasts PlaybackSnapshotPush packet`() {
        val (ctrl, channel) = freshController()
        ctrl.play(SAMPLE_TRACK, RESOLVED_PLAYBACK)

        val pkt = channel.broadcasts.singleOrNull { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH }
        assertNotNull(pkt, "PlaybackSnapshotPush broadcast expected")

        val decoded = PlaybackSnapshotPush.ADAPTER.decode(pkt.payload)
        assertEquals(
            PlaybackSnapshotPushReason.PLAYBACK_SNAPSHOT_PUSH_REASON_NEW_TRACK,
            decoded.reason,
        )
        val snapshot = assertNotNull(decoded.snapshot)
        assertEquals(SAMPLE_TRACK.id, snapshot.track?.id)
        assertEquals(RESOLVED_PLAYBACK_URL, snapshot.playback?.url)
        assertEquals(RESOLVED_PLAYBACK.headers, snapshot.playback?.headers)
        assertEquals("", snapshot.lyric_lrc)
        assertEquals("", snapshot.secondary_lyric_lrc)
        assertTrue(snapshot.position_anchor_server_monotonic > System.nanoTime() - 3_000_000_000L,
            "position anchor should be recent + 2s buffer")
    }

    @Test
    fun `play rejects file playback URLs unless server config opts in`() {
        ModConfigManager.load(Files.createTempDirectory("moemusic-playback-policy-test"))
        ModConfigManager.save(MoeMusicConfig(media = MediaPolicyConfig(allowLocalFiles = false)))

        val (ctrl, channel) = freshController()
        ctrl.play(SAMPLE_TRACK, PlaybackResource("file:///tmp/test.mp3"))

        assertNull(channel.broadcasts.singleOrNull { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH })
        assertNull(ctrl.currentContext)
    }

    @Test
    fun `play broadcasts lyric payload when track has lyrics`() {
        val (ctrl, channel) = freshController()
        val track = SAMPLE_TRACK.copy { lyricLrc = "[00:01.00]Hello"; secondaryLyricLrc = "[00:01.00]你好"; lyricsFetched = true }

        ctrl.play(track, RESOLVED_PLAYBACK)

        val pkt = channel.broadcasts.single { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH }
        val decoded = PlaybackSnapshotPush.ADAPTER.decode(pkt.payload)
        val snapshot = assertNotNull(decoded.snapshot)
        assertEquals("[00:01.00]Hello", snapshot.lyric_lrc)
        assertEquals("[00:01.00]你好", snapshot.secondary_lyric_lrc)
    }

    @Test
    fun `play updates currentContext to Playing`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK, RESOLVED_PLAYBACK)
        assertNotNull(ctrl.currentContext)
        assertTrue(ctrl.currentContext?.state is PlaybackState.Playing)
        assertEquals(SAMPLE_TRACK.id, ctrl.currentContext?.track?.id)
        assertEquals(RESOLVED_PLAYBACK, ctrl.currentContext?.playback)
    }

    @Test
    fun `submitTrack preserves resolve time metadata patch across getTrackInfo refresh`() = runBlocking {
        var getTrackInfoCalls = 0
        val source = object : MusicSource {
            override val id: String = SAMPLE_SOURCE_ID

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=resolve")) {
                    trackPatch = ResolvedTrackPatch {
                        loudness = LoudnessInfo { integratedLufs = -9.5 }
                        album = "Resolve Album"
                    }
                }

            override suspend fun getTrackInfo(trackId: String, submitter: MoeMusicUser?): UserResult<TrackInfo?> {
                getTrackInfoCalls += 1
                return UserResult.Success(
                    TrackInfo(
                        id = trackId,
                        title = "Authoritative",
                        artists = listOf("Artist").toArtistInfos(),
                        durationMs = 180_000,
                    ) {
                        sourceId = id
                    }
                )
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            val result = ctrl.submitTrack(
                track = SAMPLE_TRACK.copy { id = "resolve-metadata-track"; sourceId = source.id },
                requesterId = SAMPLE_PLAYER.id,
                mode = TrackAddMode.PLAY_NOW,
            )

            assertEquals(TrackAddResult.PLAYING_NOW, result)
            assertEquals(1, getTrackInfoCalls)
            assertEquals("Authoritative", ctrl.currentContext?.track?.title)
            assertEquals("Resolve Album", ctrl.currentContext?.track?.album)
            assertEquals(-9.5, ctrl.currentContext?.track?.loudness?.integratedLufs)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `submitTrack merges lufs from metadata refresh with peak from resolve patch`() = runBlocking {
        val source = object : MusicSource {
            override val id: String = SAMPLE_SOURCE_ID

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=resolve")) {
                    trackPatch = ResolvedTrackPatch {
                        loudness = LoudnessInfo {
                            peak = PeakInfo(0.42) { kind = PeakKind.UNKNOWN }
                        }
                    }
                }

            override suspend fun getTrackInfo(trackId: String, submitter: MoeMusicUser?): UserResult<TrackInfo?> =
                UserResult.Success(
                    TrackInfo(
                        id = trackId,
                        title = "Authoritative",
                        artists = listOf("Artist").toArtistInfos(),
                        durationMs = 180_000,
                    ) {
                        sourceId = id
                        loudness = LoudnessInfo { integratedLufs = -11.5 }
                    }
                )
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            val result = ctrl.submitTrack(
                track = SAMPLE_TRACK.copy { id = "resolve-loudness-merge-track"; sourceId = source.id },
                requesterId = SAMPLE_PLAYER.id,
                mode = TrackAddMode.PLAY_NOW,
            )

            assertEquals(TrackAddResult.PLAYING_NOW, result)
            assertEquals(-11.5, ctrl.currentContext?.track?.loudness?.integratedLufs)
            assertEquals(0.42, ctrl.currentContext?.track?.loudness?.peak?.amplitudeLinear)
            assertEquals(PeakKind.UNKNOWN, ctrl.currentContext?.track?.loudness?.peak?.kind)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `resolve lyricsFetched suppresses extra getTrackInfo refresh`() = runBlocking {
        var getTrackInfoCalls = 0
        val source = object : MusicSource {
            override val id: String = SAMPLE_SOURCE_ID

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=resolve")) {
                    trackPatch = ResolvedTrackPatch {
                        lyricLrc = "[00:01.00]Hello"
                        secondaryLyricLrc = "[00:01.00]你好"
                        lyricsFetched = true
                    }
                }

            override suspend fun getTrackInfo(trackId: String, submitter: MoeMusicUser?): UserResult<TrackInfo?> {
                getTrackInfoCalls += 1
                return UserResult.Error(LocalizedText.plain("should not be called"))
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, channel) = freshController()
            val result = ctrl.submitTrack(
                track = SAMPLE_TRACK.copy { id = "resolve-lyrics-track"; sourceId = source.id },
                requesterId = SAMPLE_PLAYER.id,
                mode = TrackAddMode.PLAY_NOW,
            )

            val pkt = channel.broadcasts.single { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH }
            val decoded = PlaybackSnapshotPush.ADAPTER.decode(pkt.payload)
            val snapshot = assertNotNull(decoded.snapshot)
            assertEquals(TrackAddResult.PLAYING_NOW, result)
            assertEquals(0, getTrackInfoCalls)
            assertEquals("[00:01.00]Hello", snapshot.lyric_lrc)
            assertEquals("[00:01.00]你好", snapshot.secondary_lyric_lrc)
            assertTrue(ctrl.currentContext?.track?.lyricsFetched == true)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `generic proto conversion omits unavailable reason`() {
        val track = SAMPLE_TRACK.copy {
            unavailableReason = LocalizedText.plain("Requires VIP")
            loudness = LoudnessInfo { integratedLufs = -13.5 }
        }

        val roundTrip = track.toProto().toApi()

        assertTrue(roundTrip.isAvailable)
        assertEquals(null, roundTrip.unavailableReason)
        assertEquals(-13.5, roundTrip.loudness?.integratedLufs)
    }

    @Test
    fun `pause broadcasts StateUpdate PAUSED and updates state`() {
        val (ctrl, channel) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
        Thread.sleep(50) // let a little time pass so position > 0
        ctrl.pause()

        val pkt = channel.broadcasts.last { it.id == PacketIds.STATE_UPDATE }
        val decoded = StateUpdate.ADAPTER.decode(pkt.payload)
        assertEquals(PlaybackStateProto.PAUSED, decoded.state)
        assertTrue(ctrl.currentContext?.state is PlaybackState.Paused)
    }

    @Test
    fun `broadcast failure does not block playback state transitions`() {
        val (ctrl, channel) = freshController()
        channel.throwOnBroadcast = true

        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
        ctrl.pause()

        assertIs<PlaybackState.Paused>(ctrl.currentContext?.state)
    }

    @Test
    fun `resume after pause broadcasts StateUpdate PLAYING`() {
        val (ctrl, channel) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
        ctrl.pause()
        ctrl.resume()

        val updates = channel.broadcasts.filter { it.id == PacketIds.STATE_UPDATE }
        val last = StateUpdate.ADAPTER.decode(updates.last().payload)
        assertEquals(PlaybackStateProto.PLAYING, last.state)
        assertNotNull(last.playback)
        assertTrue(last.position_anchor_server_monotonic <= System.nanoTime(),
            "resume should use an immediate position anchor")
        assertTrue(ctrl.currentContext?.state is PlaybackState.Playing)
    }

    @Test
    fun `seek while playing rebases state update to the requested position`() {
        val (ctrl, channel) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())

        ctrl.seek(42_000L)

        val updates = channel.broadcasts.filter { it.id == PacketIds.STATE_UPDATE }
        val last = StateUpdate.ADAPTER.decode(updates.last().payload)
        assertEquals(PlaybackStateProto.PLAYING, last.state)
        assertEquals(42_000L, last.position_ms)
        assertNotNull(last.playback)
        assertTrue(last.position_anchor_server_monotonic <= System.nanoTime(),
            "seek should use an immediate position anchor")
        assertEquals(42_000L, (ctrl.currentContext?.state as? PlaybackState.Playing)?.positionMs)
    }

    @Test
    fun `seek while playing resets auto advance to the new remaining duration`() {
        val queue = TrackQueue().apply {
            enqueueUser(SAMPLE_TRACK.copy { id = "next-track"; title = "Next Track" })
        }
        val (ctrl, channel) = freshController(queue)
        val shortTrack = SAMPLE_TRACK.copy { id = "short-track"; title = "Short Track"; durationMs = 180L }

        withSampleSource {
            try {
                ctrl.play(shortTrack, shortTrack.directPlayback())
                ctrl.seek(150L)

                assertTrue(awaitCondition(timeoutMs = 1_000) {
                    channel.broadcasts.count { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH } >= 2
                }, "seek should rebuild the advance timer based on the new remaining duration")
                assertEquals("next-track", ctrl.currentContext?.track?.id)
            } finally {
                ctrl.cancelBackgroundJobs()
            }
        }
    }

    @Test
    fun `pause cancels auto advance until playback resumes`() {
        val queue = TrackQueue().apply {
            enqueueUser(SAMPLE_TRACK.copy { id = "next-track"; title = "Next Track" })
        }
        val (ctrl, channel) = freshController(queue)
        val shortTrack = SAMPLE_TRACK.copy { id = "short-track"; title = "Short Track"; durationMs = 300L }

        withSampleSource {
            try {
                ctrl.play(shortTrack, shortTrack.directPlayback())
                ctrl.seek(150L)
                ctrl.pause()

                Thread.sleep(220)
                assertEquals(1, channel.broadcasts.count { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH },
                    "pause should cancel the in-flight advance timer")

                ctrl.resume()

                assertTrue(awaitCondition(timeoutMs = 1_000) {
                    channel.broadcasts.count { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH } >= 2
                }, "resume should rebuild the advance timer from the paused position")
                assertEquals("next-track", ctrl.currentContext?.track?.id)
            } finally {
                ctrl.cancelBackgroundJobs()
            }
        }
    }

    @Test
    fun `stop broadcasts StateUpdate STOPPED and clears context`() {
        val (ctrl, channel) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
        ctrl.stop()

        val pkt = channel.broadcasts.last { it.id == PacketIds.STATE_UPDATE }
        val decoded = StateUpdate.ADAPTER.decode(pkt.payload)
        assertEquals(PlaybackStateProto.STOPPED, decoded.state)
        assertNull(ctrl.currentContext)
    }

    @Test
    fun `playback lifecycle emits runtime events exactly once`() {
        val events = mutableListOf<String>()
        var started: OnPlaybackStarted? = null
        var paused: OnPlaybackPaused? = null
        var resumed: OnPlaybackResumed? = null
        var seeked: OnPlaybackSeeked? = null
        var stopped: OnPlaybackStopped? = null
        val eventBus = EventBusImpl().apply {
            subscribe(OnPlaybackStarted::class.java) { started = it; events += "started" }
            subscribe(OnPlaybackPaused::class.java) { paused = it; events += "paused" }
            subscribe(OnPlaybackResumed::class.java) { resumed = it; events += "resumed" }
            subscribe(OnPlaybackSeeked::class.java) { seeked = it; events += "seeked" }
            subscribe(OnPlaybackStopped::class.java) { stopped = it; events += "stopped" }
        }
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = TrackQueue(),
            eventBus = eventBus,
        )

        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
        ctrl.pause()
        ctrl.resume()
        ctrl.seek(12_345L)
        ctrl.stop()

        assertEquals(listOf("started", "paused", "resumed", "seeked", "stopped"), events)
        assertEquals(false, assertNotNull(started).fromAutoplay)
        assertEquals(false, assertNotNull(paused).automatic)
        assertEquals(false, assertNotNull(resumed).automatic)
        assertEquals(true, assertNotNull(seeked).wasPlaying)
        assertEquals(true, assertNotNull(stopped).manual)
    }

    @Test
    fun `queue removal emits runtime event`() {
        val queue = TrackQueue().apply {
            enqueueUser(SAMPLE_TRACK.copy { id = "queued-1"; title = "Queued 1" }, enqueuedBy = SAMPLE_PLAYER.id)
        }
        var removedEvent: OnQueueTrackRemoved? = null
        val eventBus = EventBusImpl().apply {
            subscribe(OnQueueTrackRemoved::class.java) { removedEvent = it }
        }
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = queue,
            eventBus = eventBus,
        )

        val removal = ctrl.removeQueuedTrack(
            sourceId = SAMPLE_SOURCE_ID,
            trackId = "queued-1",
            requester = SAMPLE_PLAYER,
            bypassOwnership = false,
        )

        assertEquals(QueueRemoveResult.REMOVED, removal)
        val removed = assertNotNull(removedEvent)
        assertEquals("queued-1", removed.track.id)
        assertEquals(SAMPLE_PLAYER, removed.requester)
        assertEquals(false, removed.bypassOwnership)
    }

    @Test
    fun `clearQueue emits OnQueueCleared event and preserves currently playing track`() {
        val user1 = object : MoeMusicUser() {
            override val displayName: String = "User1"
            override val id: UUID = UUID.randomUUID()
            override val locale: String = "en_us"
            override fun hasPermission(permission: String, defaultLevel: Int): Boolean = false
        }
        val queue = TrackQueue().apply {
            enqueueUser(SAMPLE_TRACK.copy { id = "q-1"; title = "Queued 1" }, enqueuedBy = user1.id)
            enqueueUser(SAMPLE_TRACK.copy { id = "q-2"; title = "Queued 2" }, enqueuedBy = user1.id)
        }
        var clearedEvent: OnQueueCleared? = null
        val eventBus = EventBusImpl().apply {
            subscribe(OnQueueCleared::class.java) { clearedEvent = it }
        }
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = queue,
            eventBus = eventBus,
        )

        withSampleSource {
            val playingTrack = SAMPLE_TRACK.copy { id = "playing-now"; title = "Currently Playing" }
            ctrl.play(playingTrack, playingTrack.directPlayback())
            assertTrue(ctrl.currentContext?.state is PlaybackState.Playing)

            val outcome = ctrl.clearQueue(
                targetUserId = user1.id,
                requester = user1,
                bypassOwnership = false,
            )

            assertEquals(2, outcome.removedCount)
            assertNull(outcome.failure)
            assertTrue(queue.userQueueSnapshot().isEmpty())

            // Playing track remains active and unaffected
            val current = assertNotNull(ctrl.currentContext)
            assertEquals("playing-now", current.track.id)
            assertTrue(current.state is PlaybackState.Playing)

            // Event verification
            val evt = assertNotNull(clearedEvent)
            assertEquals(2, evt.removedTracks.size)
            assertEquals(listOf("q-1", "q-2"), evt.removedTracks.map { it.id })
            assertEquals(user1, evt.requester)
            assertEquals(user1.id, evt.targetUserId)
            assertFalse(evt.bypassOwnership)
        }
    }

    @Test
    fun `skip to next track does not broadcast STOPPED between tracks`() {
        val queue = TrackQueue().apply {
            enqueueUser(SAMPLE_TRACK.copy { id = "next-track"; title = "Next Track" })
        }
        val (ctrl, channel) = freshController(queue)

        withSampleSource {
            ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
            channel.broadcasts.clear()

            ctrl.skip()

            assertTrue(awaitCondition(timeoutMs = 1_000) {
                channel.broadcasts.any { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH }
            })
            assertFalse(
                channel.broadcasts.any { packet ->
                    packet.id == PacketIds.STATE_UPDATE &&
                        StateUpdate.ADAPTER.decode(packet.payload).state == PlaybackStateProto.STOPPED
                },
                "normal track advance should switch directly to PlaybackSnapshotPush without a transient STOPPED packet",
            )
            assertEquals("next-track", ctrl.currentContext?.track?.id)
        }
    }

    @Test
    fun `concurrent skip calls coalesce and discard redundant skip while advancing`() {
        val sourceId = "coalesce-skip-source"
        val resolveStarted = CountDownLatch(1)
        val allowResolveFinish = CountDownLatch(1)
        val resolveCalls = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls.incrementAndGet()
                if (track.id == "track-1") {
                    resolveStarted.countDown()
                    allowResolveFinish.await(5, TimeUnit.SECONDS)
                }
                return PlaybackResolution(track.directPlayback())
            }
        }
        val t1 = SAMPLE_TRACK.copy { id = "track-1"; title = "Track 1"; this.sourceId = sourceId }
        val t2 = SAMPLE_TRACK.copy { id = "track-2"; title = "Track 2"; this.sourceId = sourceId }
        val queue = TrackQueue().apply {
            enqueueUser(t1)
            enqueueUser(t2)
        }
        val (ctrl, _) = freshController(queue)

        PluginManager.musicSources += source
        try {
            ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
            // First skip triggers advance to track-1 and pauses inside resolve().
            ctrl.skip()
            assertTrue(resolveStarted.await(2, TimeUnit.SECONDS), "first skip should enter resolve() for track-1")
            assertTrue(ctrl.isSkipInFlight)

            // Redundant skip issued while track-1 is still resolving must be discarded.
            ctrl.skip()
            assertTrue(ctrl.isSkipInFlight)

            allowResolveFinish.countDown()

            assertTrue(awaitCondition(timeoutMs = 2_000) {
                ctrl.currentContext?.track?.id == "track-1" && !ctrl.isSkipInFlight
            })
            // track-2 must still be pending in the queue, not popped or dropped
            assertEquals(1, resolveCalls.get())
            assertEquals(1, queue.userQueueSize())
            assertEquals("track-2", queue.getQueuedTrack(0)?.id)
            assertFalse(ctrl.isSkipInFlight)
        } finally {
            allowResolveFinish.countDown()
            ctrl.cancelBackgroundJobs()
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `manual stop blocks autoplay start until resume`() {
        val queue = TrackQueue().apply {
            autoplaySupplier = { SAMPLE_TRACK.copy { id = "autoplay-track"; title = "Autoplay Track" } }
        }
        val (ctrl, channel) = freshController(queue)

        withSampleSource {
            ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
            ctrl.stop()

            ctrl.startNextIfStopped()
            Thread.sleep(100)

            assertEquals(1, channel.broadcasts.count { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH })
            assertNull(ctrl.currentContext)

            ctrl.resume()

            assertTrue(awaitCondition(timeoutMs = 1_000) {
                channel.broadcasts.count { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH } >= 2
            })
            assertEquals("autoplay-track", ctrl.currentContext?.track?.id)
        }
    }

    @Test
    fun `manual stop keeps submitted track queued without starting playback`() {
        val (ctrl, channel) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
        ctrl.stop()
        val queuedTrack = SAMPLE_TRACK.copy { id = "queued-after-stop"; title = "Queued After Stop" }

        ctrl.enqueueAndPlay(queuedTrack)
        Thread.sleep(100)

        assertEquals(1, channel.broadcasts.count { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH })
        assertNull(ctrl.currentContext)
        assertEquals(listOf("queued-after-stop"), ctrl.queue.userQueueSnapshot().map { it.id })
    }

    @Test
    fun `resume after manual stop starts queued track`() {
        val (ctrl, channel) = freshController()

        withSampleSource {
            ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
            ctrl.stop()
            val queuedTrack = SAMPLE_TRACK.copy { id = "queued-after-stop"; title = "Queued After Stop" }
            ctrl.enqueueAndPlay(queuedTrack)

            ctrl.resume()

            assertTrue(awaitCondition(timeoutMs = 1_000) {
                channel.broadcasts.count { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH } >= 2
            })
            assertEquals("queued-after-stop", ctrl.currentContext?.track?.id)
        }
    }

    @Test
    fun `auto pause does not arm on manual pause`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
        ctrl.pause()

        ctrl.autoPause()
        ctrl.autoResume()

        assertTrue(ctrl.currentContext?.state is PlaybackState.Paused)
    }

    @Test
    fun `auto pause followed by stop does not auto resume`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())
        ctrl.autoPause()
        ctrl.stop()

        ctrl.autoResume()

        assertNull(ctrl.currentContext)
    }

    @Test
    fun `natural exhaustion still allows later autoplay start`() {
        val queue = TrackQueue()
        val (ctrl, channel) = freshController(queue)
        val shortTrack = SAMPLE_TRACK.copy { id = "short-track"; title = "Short Track"; durationMs = 120L }

        withSampleSource {
            try {
                ctrl.play(shortTrack, shortTrack.directPlayback())
                ctrl.seek(100L)

                assertTrue(awaitCondition(timeoutMs = 1_000) {
                    ctrl.currentContext == null && !ctrl.isSkipInFlight
                })

                queue.autoplaySupplier = { SAMPLE_TRACK.copy { id = "autoplay-after-exhaust"; title = "Autoplay After Exhaust" } }
                ctrl.startNextIfStopped()

                assertTrue(awaitCondition(timeoutMs = 1_000) {
                    channel.broadcasts.count { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH } >= 2
                })
                assertEquals("autoplay-after-exhaust", ctrl.currentContext?.track?.id)
            } finally {
                ctrl.cancelBackgroundJobs()
            }
        }
    }

    @Test
    fun `play failure emits start failed event and prevents PlaybackSnapshotPush broadcast`() {
        ModConfigManager.load(Files.createTempDirectory("moemusic-playback-start-failed-test"))
        ModConfigManager.save(MoeMusicConfig(media = MediaPolicyConfig(allowLocalFiles = false)))
        val channel = CapturingChannel()
        var failure: OnPlaybackStartFailed? = null
        val eventBus = EventBusImpl().apply {
            subscribe(OnPlaybackStartFailed::class.java) { failure = it }
        }

        val ctrl = ServerPlaybackController(
            channel = channel,
            queue = TrackQueue(),
            eventBus = eventBus,
        )
        ctrl.play(SAMPLE_TRACK, PlaybackResource("file:///tmp/test.mp3"))

        val event = assertNotNull(failure)
        assertEquals(SAMPLE_TRACK.id, event.track.id)
        assertEquals(false, event.fromAutoplay)
        assertEquals(LocalizedText.key("error.moemusic.media_policy.local_file_disabled"), event.reason)
        assertTrue(channel.broadcasts.none { it.id == PacketIds.PLAYBACK_SNAPSHOT_PUSH })
        assertNull(ctrl.currentContext)
    }

    @Test
    fun `user queue failure callback is invoked when resolve fails`() {
        val queue = TrackQueue().apply {
            enqueueUser(SAMPLE_TRACK.copy { id = "bad-track"; title = "Bad Track"; sourceId = "broken" })
            enqueueUser(SAMPLE_TRACK.copy { id = "good-track"; title = "Good Track" })
        }
        val incidents = CopyOnWriteArrayList<Pair<String, LocalizedText?>>()
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = queue,
            eventBus = EventBusImpl(),
            onUserQueueTrackSkipped = { track, reason -> incidents += track.title to reason },
        )
        val source = object : MusicSource {
            override val id: String = "broken"

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = throw SourceNetworkException()
        }
        PluginManager.musicSources += source
        PluginManager.musicSources += SAMPLE_SOURCE
        try {
            ctrl.startNextIfStopped()

            assertTrue(awaitCondition(timeoutMs = 1_000) { incidents.isNotEmpty() && ctrl.currentContext?.track?.id == "good-track" })
            assertEquals(listOf("Bad Track"), incidents.map { it.first })
            assertEquals(LocalizedText.key("error.moemusic.source.network"), incidents.single().second)
        } finally {
            ctrl.cancelBackgroundJobs()
            PluginManager.musicSources -= source
            PluginManager.musicSources -= SAMPLE_SOURCE
        }
    }

    @Test
    fun `user queue failure callback is invoked when playback resource is blocked`() {
        ModConfigManager.load(Files.createTempDirectory("moemusic-playback-policy-failure-test"))
        ModConfigManager.save(MoeMusicConfig(media = MediaPolicyConfig(allowLocalFiles = false)))
        val queue = TrackQueue().apply {
            enqueueUser(SAMPLE_TRACK.copy { id = "blocked-track"; title = "Blocked Track"; sourceId = "blocked" })
            enqueueUser(SAMPLE_TRACK.copy { id = "good-track"; title = "Good Track" })
        }
        val incidents = CopyOnWriteArrayList<Pair<String, LocalizedText?>>()
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = queue,
            eventBus = EventBusImpl(),
            onUserQueueTrackSkipped = { track, reason -> incidents += track.title to reason },
        )
        val blockedSource = object : MusicSource {
            override val id: String = "blocked"
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("file:///tmp/${track.id}.mp3"))
        }

        PluginManager.musicSources += blockedSource
        PluginManager.musicSources += SAMPLE_SOURCE
        try {
            ctrl.startNextIfStopped()

            assertTrue(awaitCondition(timeoutMs = 1_000) { incidents.isNotEmpty() && ctrl.currentContext?.track?.id == "good-track" })
            assertEquals(listOf("Blocked Track"), incidents.map { it.first })
            assertEquals(LocalizedText.key("error.moemusic.media_policy.local_file_disabled"), incidents.single().second)
        } finally {
            ctrl.cancelBackgroundJobs()
            PluginManager.musicSources -= blockedSource
            PluginManager.musicSources -= SAMPLE_SOURCE
        }
    }

    @Test
    fun `enqueueAndPlay rejects unavailable tracks before queueing`() {
        val (ctrl, _) = freshController()
        val blocked = SAMPLE_TRACK.copy { unavailableReason = LocalizedText.plain("Copyright restricted") }

        val error = kotlin.runCatching { ctrl.enqueueAndPlay(blocked) }.exceptionOrNull()

        val unavailable = assertIs<TrackUnavailableException>(error)
        assertEquals(LocalizedText.key("error.moemusic.track_unavailable.reason", LocalizedText.plain("Copyright restricted")), unavailable.userMessage)
        assertTrue(ctrl.queue.userQueueSnapshot().isEmpty())
        assertNull(ctrl.currentContext)
    }

    @Test
    fun `play now surfaces typed source failures as user facing exceptions`() = runBlocking {
        val source = object : MusicSource {
            override val id: String = "ncm"
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = throw SourceNetworkException()
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            val track = SAMPLE_TRACK.copy { id = "net-1"; sourceId = source.id }

            val error = kotlin.runCatching { ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW) }.exceptionOrNull()

            val userFacing = assertIs<UserFacingException>(error)
            assertEquals(LocalizedText.key("error.moemusic.source.network"), userFacing.userMessage)
            assertNull(ctrl.currentContext)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `play now converts unexpected source failures to internal user feedback`() = runBlocking {
        val source = object : MusicSource {
            override val id: String = "ncm"
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = throw IllegalStateException("boom")
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            val track = SAMPLE_TRACK.copy { id = "broken-1"; sourceId = source.id }

            val error = kotlin.runCatching { ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW) }.exceptionOrNull()

            val userFacing = assertIs<UserFacingException>(error)
            assertEquals(LocalizedText.key("error.moemusic.internal"), userFacing.userMessage)
            assertNull(ctrl.currentContext)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `buildPlaybackSnapshot returns null when stopped`() {
        val (ctrl, _) = freshController()
        assertNull(ctrl.buildPlaybackSnapshot())
    }

    @Test
    fun `buildPlaybackSnapshot returns snapshot when playing`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK.copy { sourceId = "ncm" }, RESOLVED_PLAYBACK)
        val snapshot = ctrl.buildPlaybackSnapshot()
        assertNotNull(snapshot)
        assertEquals("", snapshot.lyric_lrc)
        assertEquals("", snapshot.secondary_lyric_lrc)
    }

    @Test
    fun `buildPlaybackSnapshot includes playing position for unsynced clients`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK.copy { sourceId = "ncm" }, RESOLVED_PLAYBACK)
        ctrl.seek(65_000L)

        val snapshot = ctrl.buildPlaybackSnapshot()

        assertNotNull(snapshot)
        assertEquals(PlaybackStateProto.PLAYING, snapshot.state)
        assertTrue(snapshot.position_ms in 65_000L..66_000L)
        assertTrue(snapshot.position_anchor_server_monotonic > 0L)
    }

    @Test
    fun `buildPlaybackSnapshot includes lyrics for late joiners`() {
        val (ctrl, _) = freshController()
        ctrl.play(
            SAMPLE_TRACK.copy { sourceId = "ncm"; lyricLrc = "[00:01.00]Hello"; secondaryLyricLrc = "[00:01.00]你好"; lyricsFetched = true },
            RESOLVED_PLAYBACK,
        )

        val snapshot = ctrl.buildPlaybackSnapshot()
        assertNotNull(snapshot)
        assertEquals("[00:01.00]Hello", snapshot.lyric_lrc)
        assertEquals("[00:01.00]你好", snapshot.secondary_lyric_lrc)
    }

    @Test
    fun `buildPlaybackSnapshot refreshes playback at most once per cooldown window`() {
        val refreshSourceId = "refresh-cooldown-source"
        val source = object : MusicSource {
            override val id: String = refreshSourceId
            var resolveCalls: Int = 0

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls += 1
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=$resolveCalls"))
            }
        }
        PluginManager.musicSources += source
        try {
            val ctrl = ServerPlaybackController(
                channel = CapturingChannel(),
                queue = TrackQueue(),
                eventBus = EventBusImpl(),
            ).apply {
                playbackRefreshCooldownNanos = 0L
                playbackRefreshFailureBackoffNanos = TimeUnit.MINUTES.toNanos(1)
            }
            val track = SAMPLE_TRACK.copy { id = "refreshable-track"; sourceId = source.id }
            ctrl.play(track, PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=initial"))
            ctrl.playbackRefreshCooldownNanos = TimeUnit.MINUTES.toNanos(1)

            val first = assertNotNull(ctrl.buildPlaybackSnapshot())
            val second = assertNotNull(ctrl.buildPlaybackSnapshot())

            assertEquals(1, source.resolveCalls)
            assertEquals("https://cdn.example.com/audio/${track.id}.mp3?sig=1", first.playback?.url)
            assertEquals(first.playback?.url, second.playback?.url)
            assertEquals(first.playback?.url, ctrl.currentContext?.playback?.url)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `buildPlaybackSnapshot refresh updates current track metadata from resolve`() {
        val refreshSourceId = "refresh-metadata-source"
        val source = object : MusicSource {
            override val id: String = refreshSourceId
            var resolveCalls: Int = 0

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls += 1
                return PlaybackResolution(
                    PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=$resolveCalls")
                ) {
                    trackPatch = ResolvedTrackPatch {
                        loudness = LoudnessInfo {
                            integratedLufs = -12.0
                            peak = PeakInfo(0.85) { kind = PeakKind.TRUE }
                        }
                        lyricLrc = "[00:01.00]Hello"
                        secondaryLyricLrc = "[00:01.00]你好"
                        lyricsFetched = true
                    }
                }
            }
        }
        PluginManager.musicSources += source
        try {
            val ctrl = ServerPlaybackController(
                channel = CapturingChannel(),
                queue = TrackQueue(),
                eventBus = EventBusImpl(),
            ).apply {
                playbackRefreshCooldownNanos = 0L
                playbackRefreshFailureBackoffNanos = TimeUnit.MINUTES.toNanos(1)
            }
            val track = SAMPLE_TRACK.copy { id = "refresh-metadata-track"; sourceId = source.id }
            ctrl.play(track, PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=initial"))

            val snapshot = assertNotNull(ctrl.buildPlaybackSnapshot())

            assertEquals(1, source.resolveCalls)
            assertEquals("https://cdn.example.com/audio/${track.id}.mp3?sig=1", snapshot.playback?.url)
            assertEquals(-12.0, snapshot.track?.loudness?.integrated_lufs)
            assertEquals(0.85, snapshot.track?.loudness?.peak?.amplitude_linear)
            assertEquals("[00:01.00]Hello", snapshot.lyric_lrc)
            assertEquals("[00:01.00]你好", snapshot.secondary_lyric_lrc)
            assertEquals(-12.0, ctrl.currentContext?.track?.loudness?.integratedLufs)
            assertEquals(0.85, ctrl.currentContext?.track?.loudness?.peak?.amplitudeLinear)
            assertEquals("[00:01.00]Hello", ctrl.currentContext?.track?.lyricLrc)
            assertTrue(ctrl.currentContext?.track?.lyricsFetched == true)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `buildPlaybackSnapshot backs off repeated refresh failures and keeps existing playback`() {
        val refreshSourceId = "failing-refresh-source"
        val source = object : MusicSource {
            override val id: String = refreshSourceId
            var resolveCalls: Int = 0

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls += 1
                throw SourceNetworkException()
            }
        }
        PluginManager.musicSources += source
        try {
            val ctrl = ServerPlaybackController(
                channel = CapturingChannel(),
                queue = TrackQueue(),
                eventBus = EventBusImpl(),
            ).apply {
                playbackRefreshCooldownNanos = 0L
                playbackRefreshFailureBackoffNanos = TimeUnit.MINUTES.toNanos(1)
            }
            val track = SAMPLE_TRACK.copy { id = "failing-refresh-track"; sourceId = source.id }
            val initialPlayback = PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=initial")
            ctrl.play(track, initialPlayback)

            val first = assertNotNull(ctrl.buildPlaybackSnapshot())
            val second = assertNotNull(ctrl.buildPlaybackSnapshot())

            assertEquals(1, source.resolveCalls)
            assertEquals(initialPlayback.url, first.playback?.url)
            assertEquals(initialPlayback.url, second.playback?.url)
            assertEquals(initialPlayback.url, ctrl.currentContext?.playback?.url)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `resume refreshes playback and includes it in state update`() {
        val refreshSourceId = "resume-refresh-source"
        val source = object : MusicSource {
            override val id: String = refreshSourceId
            var resolveCalls: Int = 0

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls += 1
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=$resolveCalls"))
            }
        }
        PluginManager.musicSources += source
        try {
            val channel = CapturingChannel()
            val ctrl = ServerPlaybackController(
                channel = channel,
                queue = TrackQueue(),
                eventBus = EventBusImpl(),
            ).apply {
                playbackRefreshCooldownNanos = 0L
                playbackRefreshFailureBackoffNanos = 50L * 1_000_000L
            }
            val track = SAMPLE_TRACK.copy { id = "resume-refresh-track"; sourceId = source.id }
            ctrl.play(track, PlaybackResource("https://cdn.example.com/audio/${track.id}.mp3?sig=initial"))
            ctrl.pause()

            ctrl.resume()

            val updates = channel.broadcasts.filter { it.id == PacketIds.STATE_UPDATE }
            val last = StateUpdate.ADAPTER.decode(updates.last().payload)
            assertEquals(1, source.resolveCalls)
            assertEquals("https://cdn.example.com/audio/${track.id}.mp3?sig=1", last.playback?.url)
            assertEquals(last.playback?.url, ctrl.currentContext?.playback?.url)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `skip autoplay mode interrupts only autoplay`() = runBlocking {
        val queue = TrackQueue().apply {
            autoplaySupplier = { SAMPLE_TRACK.copy { id = "autoplay-track"; title = "Autoplay Track" } }
        }
        val autoplayStarted = CountDownLatch(1)
        val releaseAutoplayStart = CountDownLatch(1)
        val eventBus = EventBusImpl().apply {
            subscribe(OnPlaybackStarted::class.java) { event ->
                if (event.track.id == "autoplay-track") {
                    autoplayStarted.countDown()
                    releaseAutoplayStart.await(1, TimeUnit.SECONDS)
                }
            }
        }
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = queue,
            eventBus = eventBus,
        )

        withSampleSourceSuspend {
            ctrl.startNextIfStopped()
            assertTrue(autoplayStarted.await(1, TimeUnit.SECONDS), "autoplay should reach OnPlaybackStarted before the source marker is finalized")
            assertEquals("autoplay-track", ctrl.currentContext?.track?.id)

            val result = try {
                ctrl.submitTrack(SAMPLE_TRACK.copy { id = "queued-track"; title = "Queued Track" }, null, TrackAddMode.SKIP_AUTOPLAY)
            } finally {
                releaseAutoplayStart.countDown()
            }

            assertEquals(TrackAddResult.INTERRUPTING_AUTOPLAY, result)
            assertTrue(awaitCondition { ctrl.currentContext?.track?.id == "queued-track" })
        }
    }

    @Test
    fun `submit track invokes success callback with final result`() = runBlocking {
        val submissions = mutableListOf<Pair<TrackInfo, TrackAddResult>>()
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = TrackQueue(),
            eventBus = EventBusImpl(),
            onTrackSubmitted = { track, result -> submissions += track to result },
        )

        val track = SAMPLE_TRACK.copy { id = "queued-track"; title = "Queued Track" }
        val result = ctrl.submitTrack(track, null, TrackAddMode.NORMAL)

        assertEquals(TrackAddResult.QUEUED, result)
        assertEquals(listOf(track to TrackAddResult.QUEUED), submissions)
    }

    @Test
    fun `skip autoplay mode does not interrupt user playback`() = runBlocking {
        val (ctrl, _) = freshController()
        val currentTrack = SAMPLE_TRACK.copy { id = "current-track"; title = "Current Track" }
        ctrl.play(currentTrack, currentTrack.directPlayback())

        ctrl.submitTrack(SAMPLE_TRACK.copy { id = "queued-track"; title = "Queued Track" }, null, TrackAddMode.SKIP_AUTOPLAY)

        Thread.sleep(100)
        assertEquals("current-track", ctrl.currentContext?.track?.id)
        assertEquals(listOf("queued-track"), ctrl.queue.userQueueSnapshot().map { it.id })
    }

    @Test
    fun `play now replaces current playback immediately and preserves older queue`() = runBlocking {
        val queue = TrackQueue().apply {
            enqueueUser(SAMPLE_TRACK.copy { id = "older-queued"; title = "Older Queued" })
        }
        val (ctrl, _) = freshController(queue)
        val currentTrack = SAMPLE_TRACK.copy { id = "current-track"; title = "Current Track" }
        ctrl.play(currentTrack, currentTrack.directPlayback())

        withSampleSourceSuspend {
            ctrl.submitTrack(
                SAMPLE_TRACK.copy { id = "play-now-track"; title = "Play Now Track" },
                null,
                TrackAddMode.PLAY_NOW,
            )

            assertEquals("play-now-track", ctrl.currentContext?.track?.id)
            assertEquals(listOf("older-queued"), ctrl.queue.userQueueSnapshot().map { it.id })
        }
    }

    @Test
    fun `play now removes duplicate queued copy`() = runBlocking {
        val duplicate = SAMPLE_TRACK.copy { id = "dup-track"; title = "Queued Copy" }
        val queue = TrackQueue().apply {
            enqueueUser(duplicate)
        }
        val (ctrl, _) = freshController(queue)
        val currentTrack = SAMPLE_TRACK.copy { id = "current-track"; title = "Current Track" }
        ctrl.play(currentTrack, currentTrack.directPlayback())

        withSampleSourceSuspend {
            ctrl.submitTrack(
                duplicate,
                null,
                TrackAddMode.PLAY_NOW,
            )

            assertEquals("dup-track", ctrl.currentContext?.track?.id)
            assertTrue(ctrl.queue.userQueueSnapshot().isEmpty())
        }
    }

    @Test
    fun `enqueueAndPlay without bypass rejects duplicate of current track`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())

        assertFailsWith<AlreadyQueuedException> {
            ctrl.enqueueAndPlay(SAMPLE_TRACK.copy { title = "Renamed" }, requesterId = null, allowDuplicate = false)
        }
    }

    @Test
    fun `enqueueAndPlay with allowDuplicate bypasses current-track check`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK, SAMPLE_TRACK.directPlayback())

        // Should not throw even though the track is currently playing
        ctrl.enqueueAndPlay(SAMPLE_TRACK.copy { title = "Renamed" }, requesterId = null, allowDuplicate = true)

        assertEquals(1, ctrl.queue.userQueueSize(), "Duplicate should be force-enqueued when bypass is active")
    }

    @Test
    fun `enqueueAndPlay with allowDuplicate bypasses already-queued check`() {
        val queue = TrackQueue().apply { enqueueUser(SAMPLE_TRACK) }
        val (ctrl, _) = freshController(queue)
        ctrl.play(SAMPLE_TRACK.copy { id = "manual-stop-guard"; sourceId = null }, SAMPLE_TRACK.directPlayback())
        ctrl.stop()

        // No current track, and manual stop keeps startNextIfStopped from asynchronously draining the queue.
        assertFailsWith<AlreadyQueuedException> {
            ctrl.enqueueAndPlay(SAMPLE_TRACK.copy { title = "Renamed" }, requesterId = null, allowDuplicate = false)
        }

        // With bypass the second copy is accepted
        ctrl.enqueueAndPlay(SAMPLE_TRACK.copy { title = "Renamed" }, requesterId = null, allowDuplicate = true)
        assertEquals(2, ctrl.queue.userQueueSize(), "Both copies should be in queue when bypass is active")
    }

    @Test
    fun `userQueueSlice returns paginated slices with accurate metadata`() {
        val queue = TrackQueue()
        val tracks = (1..15).map { i -> SAMPLE_TRACK.copy { id = "track-$i"; title = "Title $i" } }
        tracks.forEach { queue.enqueueUser(it) }

        // First page
        val slice1 = queue.userQueueSlice(offset = 0, limit = 6)
        assertEquals(6, slice1.size)
        assertEquals("track-1", slice1.first().id)
        assertEquals("track-6", slice1.last().id)

        // Second page
        val slice2 = queue.userQueueSlice(offset = 6, limit = 6)
        assertEquals(6, slice2.size)
        assertEquals("track-7", slice2.first().id)
        assertEquals("track-12", slice2.last().id)

        // Third page
        val slice3 = queue.userQueueSlice(offset = 12, limit = 6)
        assertEquals(3, slice3.size)
        assertEquals("track-13", slice3.first().id)
        assertEquals("track-15", slice3.last().id)

        // Out-of-bounds offset
        val sliceOob = queue.userQueueSlice(offset = 50, limit = 6)
        assertTrue(sliceOob.isEmpty())
    }

    @Test
    fun `buildPlaybackSnapshot respects expiresAtEpochMs and only refreshes near expiry`() {
        val sourceId = "ttl-refresh-source"
        val resolveCalls = AtomicInteger(0)
        var fakeEpochMs = 1_700_000_000_000L
        var fakeNanos = 1_000_000_000L
        val source = object : MusicSource {
            override val id: String = sourceId
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                val n = resolveCalls.incrementAndGet()
                return PlaybackResolution(
                    PlaybackResource("https://cdn.example.com/${track.id}?sig=$n") {
                        expiresAtEpochMs = fakeEpochMs + TimeUnit.HOURS.toMillis(2)
                    }
                )
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            ctrl.nanoClock = { fakeNanos }
            ctrl.epochMillisClock = { fakeEpochMs }
            ctrl.playbackRefreshCooldownNanos = 0L // Would force immediate refresh if TTL were ignored
            val track = SAMPLE_TRACK.copy { id = "ttl-track"; this.sourceId = sourceId }
            ctrl.play(
                track,
                PlaybackResource("https://cdn.example.com/ttl-track?sig=initial") {
                    expiresAtEpochMs = fakeEpochMs + TimeUnit.HOURS.toMillis(1)
                },
            )

            // Immediately after play and 50 minutes later (10m remaining): still outside 2m pre-expiry margin.
            val freshSnapshot = assertNotNull(ctrl.buildPlaybackSnapshot())
            assertEquals(0, resolveCalls.get(), "fresh explicit TTL should skip upstream refresh")
            assertEquals("https://cdn.example.com/ttl-track?sig=initial", freshSnapshot.playback?.url)

            fakeEpochMs += TimeUnit.MINUTES.toMillis(50)
            fakeNanos += TimeUnit.MINUTES.toNanos(50)
            val stillFreshSnapshot = assertNotNull(ctrl.buildPlaybackSnapshot())
            assertEquals(0, resolveCalls.get(), "TTL with 10m remaining should still skip upstream refresh")
            assertEquals("https://cdn.example.com/ttl-track?sig=initial", stillFreshSnapshot.playback?.url)

            // Advance to 59 minutes (1m remaining, inside 2m pre-expiry margin): should refresh now.
            fakeEpochMs += TimeUnit.MINUTES.toMillis(9)
            fakeNanos += TimeUnit.MINUTES.toNanos(9)
            val refreshedSnapshot = assertNotNull(ctrl.buildPlaybackSnapshot())
            assertEquals(1, resolveCalls.get(), "near-expiry resource should trigger upstream refresh")
            assertEquals("https://cdn.example.com/ttl-track?sig=1", refreshedSnapshot.playback?.url)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `buildPlaybackSnapshot skips refresh for neverExpires playback resources`() {
        val sourceId = "never-expires-source"
        val resolveCalls = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls.incrementAndGet()
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/re-resolved.mp3"))
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            ctrl.playbackRefreshCooldownNanos = 0L
            val track = SAMPLE_TRACK.copy { id = "direct-track"; this.sourceId = sourceId }
            ctrl.play(
                track,
                PlaybackResource("https://cdn.example.com/static.mp3") {
                    neverExpires = true
                },
            )

            val snapshot = assertNotNull(ctrl.buildPlaybackSnapshot())
            assertEquals(0, resolveCalls.get())
            assertEquals("https://cdn.example.com/static.mp3", snapshot.playback?.url)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `buildPlaybackSnapshot skips upstream refresh while playback is paused`() {
        val sourceId = "paused-no-refresh-source"
        val resolveCalls = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                val n = resolveCalls.incrementAndGet()
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/track.mp3?sig=$n"))
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            ctrl.playbackRefreshCooldownNanos = 0L
            val track = SAMPLE_TRACK.copy { id = "paused-track"; this.sourceId = sourceId }
            ctrl.play(track, PlaybackResource("https://cdn.example.com/track.mp3?sig=initial"))
            ctrl.pause()

            val snapshot = assertNotNull(ctrl.buildPlaybackSnapshot())
            assertEquals(0, resolveCalls.get(), "paused snapshot must not trigger upstream refresh")
            assertEquals("https://cdn.example.com/track.mp3?sig=initial", snapshot.playback?.url)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `cross-track TTL cache reuses unexpired playback resolution on replay`() = runBlocking {
        val sourceId = "ttl-cache-source"
        val resolveCalls = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                val n = resolveCalls.incrementAndGet()
                return PlaybackResolution(
                    PlaybackResource("https://cdn.example.com/${track.id}?sig=$n") {
                        expiresAtEpochMs = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1)
                    }
                )
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            val track = SAMPLE_TRACK.copy { id = "cached-track"; this.sourceId = sourceId }

            ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            assertEquals("https://cdn.example.com/cached-track?sig=1", ctrl.currentContext?.playback?.url)
            assertEquals(1, resolveCalls.get())

            // Replay the same track -> should reuse cached unexpired resolution without calling resolve() again.
            ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            assertEquals("https://cdn.example.com/cached-track?sig=1", ctrl.currentContext?.playback?.url)
            assertEquals(1, resolveCalls.get())
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `resolveTrackForPlayback skips getTrackInfo when source disables deferred metadata refresh`() = runBlocking {
        val sourceId = "no-deferred-meta-source"
        val getTrackInfoCalls = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false

            override suspend fun getTrackInfo(trackId: String, submitter: MoeMusicUser?): UserResult<TrackInfo?> {
                getTrackInfoCalls.incrementAndGet()
                return UserResult.Success(
                    SAMPLE_TRACK.copy { this.id = trackId; this.sourceId = sourceId; durationMs = 123_000L }
                )
            }

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls.incrementAndGet()
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.m4s"))
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            val knownDuration = SAMPLE_TRACK.copy { id = "known-dur"; this.sourceId = sourceId; durationMs = 180_000L }
            ctrl.submitTrack(knownDuration, null, TrackAddMode.PLAY_NOW)
            assertEquals(0, getTrackInfoCalls.get(), "should not call getTrackInfo when durationMs > 0 and deferred metadata refresh is false")
            assertEquals(1, resolveCalls.get())

            val unknownDuration = SAMPLE_TRACK.copy { id = "unknown-dur"; this.sourceId = sourceId; durationMs = 0L }
            ctrl.submitTrack(unknownDuration, null, TrackAddMode.PLAY_NOW)
            assertEquals(1, getTrackInfoCalls.get(), "should still fetch metadata when durationMs <= 0")
            assertEquals(123_000L, ctrl.currentContext?.track?.durationMs)
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `single transient rate limit recovers via grace retry without opening breaker or emitting deferred notice`() {
        val sourceId = "transient-rate-limit-source"
        val resolveCalls = AtomicInteger(0)
        val skippedTracks = CopyOnWriteArrayList<String>()
        val deferredTracks = CopyOnWriteArrayList<Pair<String, LocalizedText?>>()
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                val attempt = resolveCalls.incrementAndGet()
                if (attempt == 1) {
                    throw SourceRateLimitException(IllegalStateException("NCM code=-460: cheating"))
                }
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.mp3"))
            }
        }
        PluginManager.musicSources += source
        try {
            val queue = TrackQueue()
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "rl-transient"; this.sourceId = sourceId })
            val ctrl = ServerPlaybackController(
                channel = CapturingChannel(),
                queue = queue,
                eventBus = EventBusImpl(),
                onUserQueueTrackSkipped = { track, _ -> skippedTracks += track.id },
                onUserQueueTrackDeferred = { track, reason -> deferredTracks += track.id to reason },
                hasAudience = { false },
            ).apply {
                graceRetryDelayMs = 10L
            }

            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { ctrl.currentContext?.track?.id == "rl-transient" })
            assertEquals(2, resolveCalls.get())
            assertEquals(emptyList(), skippedTracks)
            assertEquals(emptyList(), deferredTracks, "single transient hit that recovers must not emit deferred notice")
            assertFalse(SourceUpstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK))
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `startNextPlayableTrack aborts after grace retry on persistent rate limit and preserves full user queue`() {
        val sourceId = "rate-limit-queue-source"
        val resolveCalls = AtomicInteger(0)
        val skippedTracks = CopyOnWriteArrayList<String>()
        val deferredTracks = CopyOnWriteArrayList<Pair<String, LocalizedText?>>()
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false

            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls.incrementAndGet()
                throw SourceRateLimitException(IllegalStateException("HTTP 429 Too Many Requests"))
            }
        }
        PluginManager.musicSources += source
        try {
            val queue = TrackQueue()
            repeat(5) { idx ->
                queue.enqueueUser(SAMPLE_TRACK.copy { id = "rl-$idx"; this.sourceId = sourceId })
            }
            val channel = CapturingChannel()
            val ctrl = ServerPlaybackController(
                channel = channel,
                queue = queue,
                eventBus = EventBusImpl(),
                onUserQueueTrackSkipped = { track, _ -> skippedTracks += track.id },
                onUserQueueTrackDeferred = { track, reason -> deferredTracks += track.id to reason },
                hasAudience = { false },
            ).apply {
                graceRetryDelayMs = 10L
            }

            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { resolveCalls.get() >= 2 && !ctrl.isSkipInFlight })
            Thread.sleep(150)

            assertEquals(2, resolveCalls.get(), "persistent rate-limited source should do 1 grace retry then trip breaker instead of burning through the queue")
            assertEquals(
                listOf("rl-0", "rl-1", "rl-2", "rl-3", "rl-4"),
                queue.userQueueSnapshot().map { it.id },
                "all user queue tracks including the triggering head track should remain queued in FIFO order",
            )
            assertEquals(emptyList(), skippedTracks, "rate-limited deferred track must not emit skipped notice")
            assertEquals(listOf("rl-0"), deferredTracks.map { it.first }, "triggering rate-limited track should emit one deferred notice")
            val reasonKey = assertIs<LocalizedText.Key>(deferredTracks.single().second)
            assertEquals(
                "action.moemusic.playback.retry_in_seconds",
                reasonKey.key,
                "deferred notice must report retry ETA instead of repeating generic error.moemusic.source.rate_limit",
            )
            assertTrue(SourceUpstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK))
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `startNextPlayableTrack falls back to healthy source when primary source is rate limited`() {
        val limitedId = "limited-multi-source"
        val healthyId = "healthy-multi-source"
        val limitedCalls = AtomicInteger(0)
        val healthyCalls = AtomicInteger(0)

        val limitedSource = object : MusicSource {
            override val id: String = limitedId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                limitedCalls.incrementAndGet()
                throw SourceRateLimitException()
            }
        }
        val healthySource = object : MusicSource {
            override val id: String = healthyId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                healthyCalls.incrementAndGet()
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.mp3"))
            }
        }
        PluginManager.musicSources += limitedSource
        PluginManager.musicSources += healthySource
        try {
            val queue = TrackQueue()
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "bad-1"; sourceId = limitedId })
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "good-1"; sourceId = healthyId })
            val (ctrl, _) = freshController(queue)
            ctrl.graceRetryDelayMs = 10L

            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { ctrl.currentContext?.track?.id == "good-1" })
            assertEquals(2, limitedCalls.get())
            assertEquals(1, healthyCalls.get())
            assertTrue(SourceUpstreamGuard.isOpen(limitedId, SourceOperationBucket.PLAYBACK))
            assertFalse(SourceUpstreamGuard.isOpen(healthyId, SourceOperationBucket.PLAYBACK))
        } finally {
            PluginManager.musicSources -= limitedSource
            PluginManager.musicSources -= healthySource
        }
    }

    @Test
    fun `autoResume refreshes expired URL asynchronously and honors early autoPause`() {
        val sourceId = "async-autoresume-source"
        val refreshStarted = CountDownLatch(1)
        val allowRefreshFinish = CountDownLatch(1)
        val firstRefreshFinished = CountDownLatch(1)
        val resolveCalls = AtomicInteger(0)
        val nowEpoch = AtomicLong(1_700_000_000_000L)
        val nowNanos = AtomicLong(1_000_000_000L)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                val call = resolveCalls.incrementAndGet()
                val baseEpoch = nowEpoch.get()
                if (call == 1) {
                    refreshStarted.countDown()
                    allowRefreshFinish.await(5, TimeUnit.SECONDS)
                }
                return try {
                    PlaybackResolution(
                        PlaybackResource("https://cdn.example.com/${track.id}-$call.mp3") {
                            expiresAtEpochMs = baseEpoch + 3_600_000L
                        }
                    )
                } finally {
                    if (call == 1) {
                        firstRefreshFinished.countDown()
                    }
                }
            }
        }
        val (ctrl, _) = freshController()
        PluginManager.musicSources += source
        try {
            ctrl.epochMillisClock = { nowEpoch.get() }
            ctrl.nanoClock = { nowNanos.get() }

            val track = SAMPLE_TRACK.copy { id = "async-1"; this.sourceId = sourceId }
            ctrl.play(
                track,
                PlaybackResource("https://cdn.example.com/initial.mp3") {
                    expiresAtEpochMs = nowEpoch.get() + 600_000L
                }
            )
            ctrl.autoPause()
            // Advance past pre-expiry refresh deadline so autoResume needs an upstream refresh.
            nowEpoch.addAndGet(550_000L)
            nowNanos.addAndGet(550_000L * 1_000_000L)

            // autoResume must return immediately without blocking on the gated resolve().
            ctrl.autoResume()
            assertTrue(refreshStarted.await(1, TimeUnit.SECONDS), "async refresh should start on background scope")
            assertTrue(ctrl.currentContext?.state is PlaybackState.Paused)

            // Simulate last listener leaving before refresh completes -> cancel pending auto-resume.
            ctrl.autoPause()
            allowRefreshFinish.countDown()
            assertTrue(firstRefreshFinished.await(2, TimeUnit.SECONDS), "first resolve should finish after latch release")
            Thread.sleep(100)
            assertTrue(
                ctrl.currentContext?.state is PlaybackState.Paused,
                "cancelled autoResume must not resume playback after listeners left",
            )

            // Next listener joining triggers autoResume again and succeeds cleanly.
            nowEpoch.addAndGet(3_600_000L)
            nowNanos.addAndGet(3_600_000L * 1_000_000L)
            ctrl.autoResume()
            assertTrue(awaitCondition(timeoutMs = 1_500) { ctrl.currentContext?.state is PlaybackState.Playing })
            assertEquals("https://cdn.example.com/async-1-2.mp3", ctrl.currentContext?.playback?.url)
        } finally {
            allowRefreshFinish.countDown()
            ctrl.cancelBackgroundJobs()
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `playback cache does not store blank or policy-blocked URLs and clamps huge expiresAt`() = runBlocking {
        val sourceId = "cache-policy-source"
        val resolveCalls = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                val call = resolveCalls.incrementAndGet()
                val url = when (call) {
                    1 -> "http://127.0.0.1/blocked.mp3" // blocked by private-address media policy
                    else -> "https://cdn.example.com/allowed-$call.mp3"
                }
                return PlaybackResolution(
                    PlaybackResource(url) {
                        expiresAtEpochMs = Long.MAX_VALUE
                    }
                )
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            val track = SAMPLE_TRACK.copy { id = "policy-track"; this.sourceId = sourceId }
            assertFailsWith<UserFacingException> {
                ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            }
            assertEquals(1, resolveCalls.get())

            // Second attempt must NOT reuse the blocked URL from cache; it should re-resolve and succeed.
            ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            assertEquals(2, resolveCalls.get())
            assertEquals("https://cdn.example.com/allowed-2.mp3", ctrl.currentContext?.playback?.url)
            assertFalse(ctrl.needsPlaybackRefreshNow(), "huge expiresAtEpochMs must not overflow to an immediate refresh")
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `autoplay ignores non-autoplay sources when all autoplay sources are rate limited`() {
        val autoplayCalls = AtomicInteger(0)
        val nonAutoplayCalls = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)
        val autoplaySource = object : MusicSource {
            override val id: String = "autoplay-only-source"
            override val supportsDeferredMetadataRefresh: Boolean = false
            override val supportsAutoplay: Boolean = true
            override suspend fun getAutoplayTracks(): List<TrackInfo> {
                autoplayCalls.incrementAndGet()
                return listOf(
                    SAMPLE_TRACK.copy { id = "ap-1"; sourceId = id },
                    SAMPLE_TRACK.copy { id = "ap-2"; sourceId = id },
                    SAMPLE_TRACK.copy { id = "ap-3"; sourceId = id },
                    SAMPLE_TRACK.copy { id = "ap-4"; sourceId = id },
                ).map { it.copy { sourceId = "autoplay-only-source" } }
            }
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                resolveCalls.incrementAndGet()
                throw SourceRateLimitException()
            }
        }
        val nonAutoplaySource = object : MusicSource {
            override val id: String = "non-autoplay-source"
            override val supportsAutoplay: Boolean = false
            override suspend fun getAutoplayTracks(): List<TrackInfo> {
                nonAutoplayCalls.incrementAndGet()
                return emptyList()
            }
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("https://cdn.example.com/unused.mp3"))
        }

        PluginManager.musicSources += listOf(HttpMusicSource, nonAutoplaySource, autoplaySource)
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val queue = TrackQueue()
        val loadedLatch = CountDownLatch(1)
        val manager = AutoplayManager(
            config = AutoplayConfig(enabled = true),
            scope = scope,
            minimumRefetchIntervalMs = 0L,
            deferInitialFetch = false,
        )
        try {
            manager.initialize(queue, listOf(HttpMusicSource, nonAutoplaySource, autoplaySource)) {
                loadedLatch.countDown()
            }
            assertTrue(loadedLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, autoplayCalls.get())
            assertEquals(0, nonAutoplayCalls.get(), "non-autoplay source must not be polled during refetch")

            val (ctrl, _) = freshController(queue)
            ctrl.graceRetryDelayMs = 10L
            try {
                ctrl.startNextIfStopped()
                assertTrue(awaitCondition(timeoutMs = 1_500) {
                    resolveCalls.get() == 2 &&
                        !ctrl.isSkipInFlight &&
                        SourceUpstreamGuard.isOpen("autoplay-only-source", SourceOperationBucket.PLAYBACK)
                })
                Thread.sleep(150)

                assertEquals(2, resolveCalls.get(), "controller must stop after grace retry trips breaker when only HttpMusicSource/non-autoplay sources remain healthy")
                assertEquals(1, autoplayCalls.get(), "AutoplayManager must not trigger redundant refetches because HttpMusicSource is registered")
                assertEquals(0, nonAutoplayCalls.get())
                assertNull(queue.nextTrack())
                assertEquals(1, autoplayCalls.get(), "nextTrack() must not refetch when only non-autoplay sources are outside cooldown")
            } finally {
                ctrl.cancelBackgroundJobs()
            }
        } finally {
            manager.close()
            PluginManager.musicSources -= listOf(HttpMusicSource, nonAutoplaySource, autoplaySource)
        }
    }

    @Test
    fun `stop during async autoResume prevents resurrecting stopped playback`() {
        val sourceId = "async-stop-race-source"
        val refreshStarted = CountDownLatch(1)
        val allowRefreshFinish = CountDownLatch(1)
        val refreshFinished = CountDownLatch(1)
        val nowEpoch = AtomicLong(1_700_000_000_000L)
        val nowNanos = AtomicLong(1_000_000_000L)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                refreshStarted.countDown()
                allowRefreshFinish.await(5, TimeUnit.SECONDS)
                return try {
                    PlaybackResolution(
                        PlaybackResource("https://cdn.example.com/${track.id}-refreshed.mp3") {
                            expiresAtEpochMs = nowEpoch.get() + 3_600_000L
                        }
                    )
                } finally {
                    refreshFinished.countDown()
                }
            }
        }
        val (ctrl, _) = freshController()
        PluginManager.musicSources += source
        try {
            ctrl.epochMillisClock = { nowEpoch.get() }
            ctrl.nanoClock = { nowNanos.get() }

            val track = SAMPLE_TRACK.copy { id = "stop-race-1"; this.sourceId = sourceId }
            ctrl.play(
                track,
                PlaybackResource("https://cdn.example.com/initial.mp3") {
                    expiresAtEpochMs = nowEpoch.get() + 600_000L
                }
            )
            ctrl.autoPause()
            nowEpoch.addAndGet(550_000L)
            nowNanos.addAndGet(550_000L * 1_000_000L)

            ctrl.autoResume()
            assertTrue(refreshStarted.await(1, TimeUnit.SECONDS))

            ctrl.stop()
            allowRefreshFinish.countDown()
            assertTrue(refreshFinished.await(2, TimeUnit.SECONDS))
            Thread.sleep(100)

            assertNull(ctrl.currentContext, "stop() during in-flight async autoResume must not resurrect stopped track")
            assertFalse(ctrl.isAutoPaused)
        } finally {
            allowRefreshFinish.countDown()
            ctrl.cancelBackgroundJobs()
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `autoplay manager preserves remaining healthy tracks across consecutive pops`() {
        val fetchCalls = AtomicInteger(0)
        val latch = CountDownLatch(1)
        val source = object : MusicSource {
            override val id: String = "multi-deck-autoplay"
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution = TODO()
            override suspend fun getAutoplayTracks(): List<TrackInfo> {
                fetchCalls.incrementAndGet()
                return (1..6).map { idx ->
                    SAMPLE_TRACK.copy { id = "deck-$idx"; sourceId = "multi-deck-autoplay" }
                }
            }
        }
        val queue = TrackQueue()
        val manager = AutoplayManager(
            config = AutoplayConfig(enabled = true, maxTracksPerSource = 10),
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            minimumRefetchIntervalMs = 60_000L,
            deferInitialFetch = false,
        )
        try {
            manager.initialize(queue, listOf(source)) { latch.countDown() }
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            assertEquals(1, fetchCalls.get())

            val popped = (1..6).mapNotNull { queue.nextTrack()?.track?.id }
            assertEquals(6, popped.size, "every fetched autoplay track must be popped instead of discarded on first pop")
            assertEquals(6, popped.toSet().size)
            assertEquals(1, fetchCalls.get(), "deck should serve all 6 tracks without refetching within throttle window")
        } finally {
            manager.close()
        }
    }

    @Test
    fun `startNextPlayableTrack skips multiple rate-limited user tracks to reach healthy track while preserving them`() {
        val limitedId = "limited-multi-preserve"
        val healthyId = "healthy-multi-preserve"
        val limitedCalls = AtomicInteger(0)
        val healthyCalls = AtomicInteger(0)

        val limitedSource = object : MusicSource {
            override val id: String = limitedId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                limitedCalls.incrementAndGet()
                throw SourceRateLimitException()
            }
        }
        val healthySource = object : MusicSource {
            override val id: String = healthyId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                healthyCalls.incrementAndGet()
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.mp3"))
            }
        }
        PluginManager.musicSources += listOf(limitedSource, healthySource)
        try {
            val queue = TrackQueue()
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "bad-1"; sourceId = limitedId })
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "bad-2"; sourceId = limitedId })
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "bad-3"; sourceId = limitedId })
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "good-1"; sourceId = healthyId })
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "good-2"; sourceId = healthyId })
            val (ctrl, _) = freshController(queue)
            ctrl.graceRetryDelayMs = 10L

            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { ctrl.currentContext?.track?.id == "good-1" })
            assertEquals(2, limitedCalls.get())
            assertEquals(1, healthyCalls.get())
            assertEquals(
                listOf("bad-1", "bad-2", "bad-3", "good-2"),
                queue.userQueueSnapshot().map { it.id },
                "all rate-limited user tracks should stay queued in FIFO order",
            )

            // Subsequent skip while source is still cooled down must NOT drop bad-1 either.
            ctrl.skip()
            assertTrue(awaitCondition(timeoutMs = 1_500) { ctrl.currentContext?.track?.id == "good-2" })
            assertEquals(2, limitedCalls.get())
            assertEquals(2, healthyCalls.get())
            assertEquals(
                listOf("bad-1", "bad-2", "bad-3"),
                queue.userQueueSnapshot().map { it.id },
                "subsequent advances during cooldown must continue skipping rate-limited tracks in-place",
            )
        } finally {
            PluginManager.musicSources -= listOf(limitedSource, healthySource)
        }
    }

    @Test
    fun `clearPlaybackCache drops stale in-flight resolve write-back`() = runBlocking {
        val sourceId = "cache-gen-source"
        val firstResolveStarted = CountDownLatch(1)
        val allowFirstResolveFinish = CountDownLatch(1)
        val resolveCalls = AtomicInteger(0)
        val nowEpoch = AtomicLong(1_700_000_000_000L)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                val call = resolveCalls.incrementAndGet()
                if (call == 1) {
                    firstResolveStarted.countDown()
                    allowFirstResolveFinish.await(5, TimeUnit.SECONDS)
                }
                return PlaybackResolution(
                    PlaybackResource("https://cdn.example.com/v$call.mp3") {
                        expiresAtEpochMs = nowEpoch.get() + 3_600_000L
                    }
                )
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            ctrl.epochMillisClock = { nowEpoch.get() }
            val track = SAMPLE_TRACK.copy { id = "gen-1"; this.sourceId = sourceId }

            val firstJob = CoroutineScope(Dispatchers.IO).launch {
                ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            }
            assertTrue(firstResolveStarted.await(2, TimeUnit.SECONDS))
            ctrl.clearPlaybackCache()
            allowFirstResolveFinish.countDown()
            firstJob.join()
            assertEquals("https://cdn.example.com/v1.mp3", ctrl.currentContext?.playback?.url)

            // Next play must not reuse v1 from cache because clearPlaybackCache() invalidated its generation.
            ctrl.submitTrack(track, null, TrackAddMode.PLAY_NOW)
            assertEquals(2, resolveCalls.get())
            assertEquals("https://cdn.example.com/v2.mp3", ctrl.currentContext?.playback?.url)
        } finally {
            allowFirstResolveFinish.countDown()
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `reentrant pause inside OnPlaybackStarted preserves FIFO NEW_TRACK then PAUSED order without deadlock`() {
        val channel = CapturingChannel()
        val eventBus = EventBusImpl()
        val events = CopyOnWriteArrayList<String>()
        val ctrl = ServerPlaybackController(channel = channel, queue = TrackQueue(), eventBus = eventBus)

        eventBus.subscribe<OnPlaybackStarted> {
            events += "started:${it.track.id}"
            ctrl.pause()
        }
        eventBus.subscribe<OnPlaybackPaused> {
            events += "paused:${it.track.id}"
        }

        ctrl.play(SAMPLE_TRACK, RESOLVED_PLAYBACK)

        assertTrue(ctrl.currentContext?.state is PlaybackState.Paused)
        assertEquals(listOf("started:test-1", "paused:test-1"), events)
        assertEquals(
            listOf(PacketIds.PLAYBACK_SNAPSHOT_PUSH, PacketIds.STATE_UPDATE),
            channel.broadcasts.map { it.id },
            "NEW_TRACK snapshot must be broadcast before PAUSED state update even under reentrant pause",
        )
        val pausePacket = StateUpdate.ADAPTER.decode(channel.broadcasts[1].payload)
        assertEquals(PlaybackStateProto.PAUSED, pausePacket.state)
    }

    @Test
    fun `publication exception in one callback does not wedge subsequent publications`() {
        val (ctrl, channel) = freshController()
        ctrl.play(SAMPLE_TRACK, RESOLVED_PLAYBACK)
        channel.broadcasts.clear()

        ctrl.publishCatchUpSnapshot {
            throw IllegalStateException("simulated client send failure")
        }
        ctrl.pause()

        assertEquals(listOf(PacketIds.STATE_UPDATE), channel.broadcasts.map { it.id })
        assertEquals(PlaybackStateProto.PAUSED, StateUpdate.ADAPTER.decode(channel.broadcasts.single().payload).state)
    }

    @Test
    fun `startNextPlayableTrack skips over 20 cooled-down user tracks without hitting MAX_START_ATTEMPTS`() {
        val limitedId = "many-limited-source"
        val healthyId = "many-healthy-source"
        val healthySource = object : MusicSource {
            override val id: String = healthyId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.mp3"))
        }
        PluginManager.musicSources += healthySource
        SourceUpstreamGuard.recordRateLimit(limitedId, SourceOperationBucket.PLAYBACK)
        SourceUpstreamGuard.recordRateLimit(limitedId, SourceOperationBucket.PLAYBACK)
        try {
            val queue = TrackQueue()
            repeat(20) { idx ->
                queue.enqueueUser(SAMPLE_TRACK.copy { id = "rl-$idx"; sourceId = limitedId })
            }
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "healthy-21"; sourceId = healthyId })
            val (ctrl, _) = freshController(queue)

            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { ctrl.currentContext?.track?.id == "healthy-21" })
            assertEquals(20, queue.userQueueSize())
            assertEquals("rl-0", queue.userQueueSnapshot().first().id)
            assertEquals("rl-19", queue.userQueueSnapshot().last().id)
        } finally {
            PluginManager.musicSources -= healthySource
        }
    }

    @Test
    fun `requeue preserves duplicate tracks when allowDuplicate is enabled`() = runBlocking {
        val limitedId = "dup-limited-source"
        val limitedSource = object : MusicSource {
            override val id: String = limitedId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                throw SourceRateLimitException()
            }
        }
        PluginManager.musicSources += limitedSource
        try {
            val queue = TrackQueue()
            val dupTrack = SAMPLE_TRACK.copy { id = "dup-1"; sourceId = limitedId }
            queue.enqueueUser(dupTrack)
            queue.enqueueUser(dupTrack)
            val ctrl = ServerPlaybackController(
                channel = CapturingChannel(),
                queue = queue,
                eventBus = EventBusImpl(),
                hasAudience = { false },
            ).apply {
                graceRetryDelayMs = 10L
            }

            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { SourceUpstreamGuard.isOpen(limitedId, SourceOperationBucket.PLAYBACK) && !ctrl.isSkipInFlight })
            assertEquals(2, queue.userQueueSize(), "requeuing a rate-limited duplicate entry must keep both queue entries")
        } finally {
            PluginManager.musicSources -= limitedSource
        }
    }

    @Test
    fun `option 1B falls back to healthy autoplay while user tracks are cooled down and protects SKIP_AUTOPLAY`() = runBlocking {
        val limitedId = "opt1b-limited"
        val healthyId = "opt1b-healthy"
        val limitedSource = object : MusicSource {
            override val id: String = limitedId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override val supportsAutoplay: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                throw SourceRateLimitException()
            }
        }
        val healthySource = object : MusicSource {
            override val id: String = healthyId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.mp3"))
        }
        PluginManager.musicSources += listOf(limitedSource, healthySource)
        try {
            val queue = TrackQueue()
            var autoplayIdx = 0
            queue.autoplaySupplier = {
                autoplayIdx += 1
                SAMPLE_TRACK.copy { id = "auto-$autoplayIdx"; sourceId = healthyId }
            }
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "bad-1"; sourceId = limitedId })
            val (ctrl, _) = freshController(queue)
            ctrl.graceRetryDelayMs = 10L

            // bad-1 hits rate limit -> stays queued while healthy autoplay steps in.
            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { ctrl.currentContext?.track?.id == "auto-1" })
            assertEquals(listOf("bad-1"), queue.userQueueSnapshot().map { it.id })

            // Submitting another cooled-down track with SKIP_AUTOPLAY must NOT interrupt the healthy fallback autoplay.
            val cooledResult = ctrl.submitTrack(
                SAMPLE_TRACK.copy { id = "bad-2"; sourceId = limitedId },
                requesterId = null,
                mode = TrackAddMode.SKIP_AUTOPLAY,
            )
            assertEquals(TrackAddResult.QUEUED, cooledResult)
            assertEquals("auto-1", ctrl.currentContext?.track?.id)
            assertEquals(listOf("bad-1", "bad-2"), queue.userQueueSnapshot().map { it.id })

            // Submitting a healthy track with SKIP_AUTOPLAY interrupts autoplay and skips over cooled-down bad-1/bad-2.
            val healthyResult = ctrl.submitTrack(
                SAMPLE_TRACK.copy { id = "good-1"; sourceId = healthyId },
                requesterId = null,
                mode = TrackAddMode.SKIP_AUTOPLAY,
            )
            assertEquals(TrackAddResult.INTERRUPTING_AUTOPLAY, healthyResult)
            assertTrue(awaitCondition(timeoutMs = 1_500) { ctrl.currentContext?.track?.id == "good-1" })
            assertEquals(listOf("bad-1", "bad-2"), queue.userQueueSnapshot().map { it.id })
        } finally {
            PluginManager.musicSources -= listOf(limitedSource, healthySource)
        }
    }

    @Test
    fun `recoveryJob automatically resumes deferred user track after cooldown expires and cancels on autoPause`() {
        val sourceId = "recovery-user-source"
        val attempts = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                val attempt = attempts.incrementAndGet()
                if (attempt <= 2) {
                    throw SourceRateLimitException()
                }
                return PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}-ok.mp3"))
            }
        }
        val guard = SourceUpstreamGuard(baseCooldownMs = 80L, maxCooldownMs = 200L)
        PluginManager.musicSources += source
        try {
            val queue = TrackQueue()
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "recover-1"; this.sourceId = sourceId })
            val audiencePresent = AtomicBoolean(true)
            val ctrl = ServerPlaybackController(
                channel = CapturingChannel(),
                queue = queue,
                eventBus = EventBusImpl(),
                onUserQueueTrackSkipped = null,
                onTrackSubmitted = null,
                onUserQueueTrackDeferred = null,
                hasAudience = { audiencePresent.get() },
                upstreamGuard = guard,
            ).apply {
                minRecoveryDelayMs = 20L
                recoveryBufferMs = 20L
                graceRetryDelayMs = 10L
            }

            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 2_000) { ctrl.currentContext?.track?.id == "recover-1" })
            assertEquals(3, attempts.get())
            assertEquals(0, queue.userQueueSize())
            ctrl.cancelBackgroundJobs()
        } finally {
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `autoPause while stopped cancels scheduled recoveryJob`() {
        val sourceId = "recovery-cancel-source"
        val attempts = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                attempts.incrementAndGet()
                throw SourceRateLimitException()
            }
        }
        val guard = SourceUpstreamGuard(baseCooldownMs = 250L, maxCooldownMs = 500L)
        PluginManager.musicSources += source
        val queue = TrackQueue()
        queue.enqueueUser(SAMPLE_TRACK.copy { id = "cancel-rec-1"; this.sourceId = sourceId })
        val audiencePresent = AtomicBoolean(true)
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = queue,
            eventBus = EventBusImpl(),
            onUserQueueTrackSkipped = null,
            onTrackSubmitted = null,
            onUserQueueTrackDeferred = null,
            hasAudience = { audiencePresent.get() },
            upstreamGuard = guard,
        ).apply {
            minRecoveryDelayMs = 20L
            recoveryBufferMs = 20L
            graceRetryDelayMs = 10L
        }
        try {
            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { attempts.get() == 2 && !ctrl.isSkipInFlight })
            // Audience leaves while stopped and waiting for recovery -> recovery must be cancelled.
            audiencePresent.set(false)
            ctrl.autoPause()
            Thread.sleep(350)
            assertEquals(2, attempts.get(), "cancelled recoveryJob must not probe upstream with zero audience")
        } finally {
            ctrl.cancelBackgroundJobs()
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `autoplay recovers automatically after failed async refetch via onRefetchEmpty`() {
        val sourceId = "recovery-autoplay-source"
        val fetchCalls = AtomicInteger(0)
        val source = object : MusicSource {
            override val id: String = sourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution =
                PlaybackResolution(PlaybackResource("https://cdn.example.com/${track.id}.mp3"))

            override suspend fun getAutoplayTracks(): List<TrackInfo> {
                val call = fetchCalls.incrementAndGet()
                if (call == 1) return emptyList()
                return listOf(SAMPLE_TRACK.copy { id = "auto-rec-1"; this.sourceId = sourceId })
            }
        }
        val guard = SourceUpstreamGuard()
        PluginManager.musicSources += source
        val queue = TrackQueue()
        val ctrl = ServerPlaybackController(
            channel = CapturingChannel(),
            queue = queue,
            eventBus = EventBusImpl(),
            onUserQueueTrackSkipped = null,
            onTrackSubmitted = null,
            onUserQueueTrackDeferred = null,
            hasAudience = { true },
            upstreamGuard = guard,
        ).apply {
            minRecoveryDelayMs = 20L
            recoveryBufferMs = 20L
        }
        val manager = AutoplayManager(
            config = AutoplayConfig(enabled = true, maxTracksPerSource = 5),
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            minimumRefetchIntervalMs = 80L,
            deferInitialFetch = false,
        ).apply {
            upstreamGuard = guard
        }
        try {
            manager.initialize(
                queue = queue,
                sources = listOf(source),
                onTracksAvailable = { ctrl.startNextIfStopped() },
                onRefetchEmpty = { ctrl.scheduleRecoveryIfNeeded() },
            )
            assertTrue(awaitCondition(timeoutMs = 2_000) { ctrl.currentContext?.track?.id == "auto-rec-1" })
            assertEquals(2, fetchCalls.get())
        } finally {
            manager.close()
            ctrl.cancelBackgroundJobs()
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `refresh failure racing with track switch does not clobber new track NeverExpires deadline`() = runBlocking {
        val slowSourceId = "slow-fail-refresh-source"
        val refreshStarted = CountDownLatch(1)
        val allowRefreshFail = CountDownLatch(1)
        val source = object : MusicSource {
            override val id: String = slowSourceId
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                refreshStarted.countDown()
                allowRefreshFail.await(5, TimeUnit.SECONDS)
                throw SourceNetworkException()
            }
        }
        PluginManager.musicSources += source
        try {
            val (ctrl, _) = freshController()
            ctrl.playbackRefreshCooldownNanos = 0L
            ctrl.play(
                SAMPLE_TRACK.copy { id = "expiring-1"; sourceId = slowSourceId },
                PlaybackResource("https://cdn.example.com/old.mp3"),
            )
            val refreshJob = CoroutineScope(Dispatchers.IO).launch {
                ctrl.buildPlaybackSnapshotAsync()
            }
            assertTrue(refreshStarted.await(2, TimeUnit.SECONDS))

            // Switch to a neverExpires track while the old refresh is in flight.
            ctrl.play(
                SAMPLE_TRACK.copy { id = "https://cdn.example.com/static.mp3"; sourceId = HttpMusicSource.id },
                PlaybackResource("https://cdn.example.com/static.mp3") { neverExpires = true },
            )
            allowRefreshFail.countDown()
            refreshJob.join()

            assertFalse(
                ctrl.needsPlaybackRefreshNow(),
                "stale refresh failure must not overwrite NeverExpires deadline of newly started track",
            )
        } finally {
            allowRefreshFail.countDown()
            PluginManager.musicSources -= source
        }
    }

    @Test
    fun `requeueing a second rate-limited source preserves relative FIFO order behind earlier deferred source`() {
        val sourceA = "fifo-limited-a"
        val sourceB = "fifo-limited-b"
        val srcB = object : MusicSource {
            override val id: String = sourceB
            override val supportsDeferredMetadataRefresh: Boolean = false
            override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
                throw SourceRateLimitException()
            }
        }
        PluginManager.musicSources += srcB
        SourceUpstreamGuard.recordRateLimit(sourceA, SourceOperationBucket.PLAYBACK)
        SourceUpstreamGuard.recordRateLimit(sourceA, SourceOperationBucket.PLAYBACK)
        try {
            val queue = TrackQueue()
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "a-1"; sourceId = sourceA })
            queue.enqueueUser(SAMPLE_TRACK.copy { id = "b-1"; sourceId = sourceB })
            val ctrl = ServerPlaybackController(
                channel = CapturingChannel(),
                queue = queue,
                eventBus = EventBusImpl(),
                hasAudience = { false },
            ).apply {
                graceRetryDelayMs = 10L
            }

            ctrl.startNextIfStopped()
            assertTrue(awaitCondition(timeoutMs = 1_500) { SourceUpstreamGuard.isOpen(sourceB, SourceOperationBucket.PLAYBACK) && !ctrl.isSkipInFlight })
            assertEquals(
                listOf("a-1", "b-1"),
                queue.userQueueSnapshot().map { it.id },
                "requeuing b-1 after skipping cooled a-1 must preserve original [a-1, b-1] FIFO order",
            )
        } finally {
            PluginManager.musicSources -= srcB
        }
    }

    @Test
    fun `PlaybackAudienceLeaseCoordinator reconciles concurrent release and acquire without mis-pausing`() {
        val (ctrl, _) = freshController()
        ctrl.play(SAMPLE_TRACK, RESOLVED_PLAYBACK)
        val coordinator = PlaybackAudienceLeaseCoordinator(ctrl)
        coordinator.beginSession()

        val lease1 = coordinator.acquire("client-1")
        val lease2 = coordinator.acquire("client-2")
        lease1.release()
        assertTrue(ctrl.currentContext?.state is PlaybackState.Playing)
        assertTrue(coordinator.hasAudience())

        lease2.release()
        assertTrue(ctrl.currentContext?.state is PlaybackState.Paused)
        assertTrue(ctrl.isAutoPaused)
        val lease3 = coordinator.acquire("client-3")
        assertTrue(ctrl.currentContext?.state is PlaybackState.Playing)
        assertFalse(ctrl.isAutoPaused)

        coordinator.clearSession()
        lease3.release()
        assertFalse(coordinator.hasAudience())
    }
}
