package org.lolicode.moemusic.core.playback

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.lolicode.moemusic.api.AlreadyQueuedException
import org.lolicode.moemusic.api.service.IPlaybackController
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.MoeMusicUser
import org.lolicode.moemusic.api.service.QueueClearOutcome
import org.lolicode.moemusic.api.service.QueueRemoveResult
import org.lolicode.moemusic.api.TrackUnavailableException
import org.lolicode.moemusic.api.UserFacingException
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.debugString
import org.lolicode.moemusic.api.event.*
import org.lolicode.moemusic.api.model.*
import org.lolicode.moemusic.core.error.UserFacingErrors
import org.lolicode.moemusic.core.event.CoreEvents
import org.lolicode.moemusic.core.transport.NetworkChannel
import org.lolicode.moemusic.core.protocol.PacketId
import org.lolicode.moemusic.core.protocol.PacketIds
import org.lolicode.moemusic.core.protocol.proto.*
import org.lolicode.moemusic.core.plugin.PluginManager
import org.lolicode.moemusic.core.media.MediaUrlAccessPolicy
import org.lolicode.moemusic.core.media.MediaPolicyProfiles
import org.lolicode.moemusic.core.media.MediaUrlPolicy
import org.lolicode.moemusic.core.media.MediaUrlPolicyResult
import org.lolicode.moemusic.core.source.Singleflight
import org.lolicode.moemusic.core.source.SourceOperationBucket
import org.lolicode.moemusic.core.source.SourceUpstreamGuard
import org.slf4j.LoggerFactory
import java.util.*
import kotlin.time.Duration.Companion.milliseconds

/**
 * Server-side playback state machine.
 *
 * All methods are intended to be called from the server thread (or synchronized externally).
 * Broadcasts proto-encoded packets via [channel] and fires `:api` events via the injected
 * [eventBus] (defaulting to the shared [CoreEvents.bus] singleton).
 *
 * @param channel    Network abstraction for broadcasting to clients.
 * @param queue      Source of the next track to play.
 * @param eventBus   Event bus; default = [CoreEvents.bus].
 * @param onUserQueueTrackSkipped Optional platform callback for localized user-queue failure notices.
 * @param onTrackSubmitted Optional platform callback fired after a user track is accepted with its final add result.
 */
class ServerPlaybackController(
    val channel: NetworkChannel,
    val queue: TrackQueue,
    val eventBus: EventBus = CoreEvents.bus,
    private val onUserQueueTrackSkipped: ((TrackInfo, LocalizedText?) -> Unit)? = null,
    private val onTrackSubmitted: ((TrackInfo, TrackAddResult) -> Unit)? = null,
) : IPlaybackController {
    private val logger = LoggerFactory.getLogger(ServerPlaybackController::class.java)

    /** Coroutine scope for the auto-advance timer. SupervisorJob so a cancelled job doesn't kill others. */
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** Currently running auto-advance job, cancelled/rebuilt on track state changes. */
    private var advanceJob: Job? = null

    /** True when playback was paused automatically because all clients disconnected. */
    @Volatile
    var isAutoPaused: Boolean = false
        private set

    /** Current server-side playback snapshot. Null when nothing is loaded. */
    @Volatile
    override var currentContext: TrackContext? = null
        private set

    override fun userQueueSnapshot(): List<TrackInfo> =
        queue.userQueueSnapshot()

    fun userQueueSize(): Int =
        queue.userQueueSize()

    @Volatile
    private var autoStartPolicy: AutoStartPolicy = AutoStartPolicy.ALLOWED

    @Volatile
    private var startGeneration: Long = 0L

    @Volatile
    private var currentTrackSource: TrackQueue.NextTrack.Source? = null

    @Volatile
    private var currentTrackEnqueuedBy: UUID? = null

    @Volatile
    private var inFlightNextTrack: TrackQueue.NextTrack? = null

    /** Earliest monotonic time at which the current playback resource may be re-resolved again. */
    @Volatile
    private var currentPlaybackRefreshNotBeforeNanos: Long = 0L

    @Volatile
    private var hasPlaybackRefreshDeadline: Boolean = false

    @Volatile
    private var currentPlaybackNeverExpires: Boolean = false

    @Volatile
    private var consecutiveRefreshFailures: Int = 0

    internal var playbackRefreshCooldownNanos: Long = DEFAULT_PLAYBACK_REFRESH_COOLDOWN_MS * 1_000_000L
    internal var playbackRefreshFailureBackoffNanos: Long = DEFAULT_PLAYBACK_REFRESH_FAILURE_BACKOFF_MS * 1_000_000L
    internal var playbackRefreshPreExpiryMarginMs: Long = DEFAULT_PRE_EXPIRY_MARGIN_MS
    internal var epochMillisClock: () -> Long = System::currentTimeMillis
    internal var nanoClock: () -> Long = System::nanoTime

    private val playbackRefreshMutex = Mutex()
    private val resolveSingleflight = Singleflight<PlaybackCacheKey, UserResult<PlaybackResolution>>()
    private val playbackCacheLock = Any()
    @Volatile
    private var playbackCacheGeneration: Long = 0L
    private val playbackResolutionCache =
        object : LinkedHashMap<PlaybackCacheKey, CachedPlaybackResolution>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<PlaybackCacheKey, CachedPlaybackResolution>?,
            ): Boolean = size > MAX_PLAYBACK_CACHE_ENTRIES
        }

    private val playbackStateLock = Any()
    private val publishLock = Any()
    @Volatile
    private var statePublishVersion: Long = 0L
    private var autoResumeJob: Job? = null
    private var autoResumeGeneration: Long = 0L

    @Volatile
    private var advancingGeneration: Long? = null
    private val advanceLock = Any()

    override val isSkipInFlight: Boolean
        get() = advancingGeneration != null

    /**
     * Monotonic id for the currently loaded track session.
     *
     * Increments when a new track starts and stays stable across pause/resume/seek, so
     * platform-side features can safely key temporary per-track state to it.
     */
    val currentTrackSessionId: Long
        get() = if (currentContext == null) 0L else startGeneration

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Enqueue [track] in the user queue and immediately start playback if nothing is
     * currently playing.
     *
     * This is the single canonical entry-point for both command-driven and packet-driven
     * track requests — it replaces the duplicated enqueue+conditional-play logic that was
     * previously scattered across the packet handlers and command implementations.
     *
     * Playback resource resolution via [org.lolicode.moemusic.api.MusicSource.resolve] is performed just-in-time in a
     * coroutine so that URLs and required headers are always fresh at the moment playback begins.
     *
     * Rejects the submission when the same logical track is already pending in the user queue
     * or is the current playing track.
     */
    override fun enqueueAndPlay(track: TrackInfo) {
        enqueueAndPlay(track, requesterId = null)
    }

    fun enqueueAndPlay(track: TrackInfo, requesterId: UUID?, allowDuplicate: Boolean = false) {
        ensureTrackAvailable(track)
        if (!allowDuplicate) {
            if (isCurrentTrack(track)) {
                throw AlreadyQueuedException()
            }
            if (!queue.enqueueUserIfAbsent(track, requesterId)) {
                throw AlreadyQueuedException()
            }
        } else {
            queue.enqueueUser(track, requesterId)
        }
        startNextIfStopped()
    }

    suspend fun submitTrack(track: TrackInfo, requesterId: UUID?, mode: TrackAddMode, allowDuplicate: Boolean = false): TrackAddResult {
        ensureTrackAvailable(track)

        val result = when (mode) {
            TrackAddMode.NORMAL -> {
                enqueueAndPlay(track, requesterId, allowDuplicate)
                TrackAddResult.QUEUED
            }

            TrackAddMode.SKIP_AUTOPLAY -> {
                enqueueAndPlay(track, requesterId, allowDuplicate)
                if (currentTrackSource == TrackQueue.NextTrack.Source.AUTOPLAY) {
                    skip()
                    TrackAddResult.INTERRUPTING_AUTOPLAY
                } else {
                    TrackAddResult.QUEUED
                }
            }

            TrackAddMode.PLAY_NOW -> playNow(track, requesterId)
        }
        onTrackSubmitted?.invoke(track, result)
        return result
    }

    fun willAutoStartIfQueued(): Boolean =
        currentContext == null && advancingGeneration == null && autoStartPolicy == AutoStartPolicy.ALLOWED

    /**
     * Start the next queued track only when nothing is currently loaded.
     *
     * Used both by user-submitted enqueue flows and by the Autoplay bootstrap path:
     * the initial Autoplay fetch is asynchronous, so once tracks become available the Autoplay manager
     * needs a safe way to ask the controller to kick playback off.
     */
    fun startNextIfStopped() {
        if (!willAutoStartIfQueued()) return
        val generation: Long
        synchronized(advanceLock) {
            if (advancingGeneration != null || currentContext != null) {
                logger.debug("Advance already in flight or playback active, discarding redundant startNext.")
                return
            }
            generation = startGeneration
            advancingGeneration = generation
        }
        scope.launch {
            try {
                startNextPlayableTrack(
                    stopWhenExhausted = false,
                    generation = generation,
                    requireAutoStartPermission = true,
                )
            } finally {
                synchronized(advanceLock) {
                    if (advancingGeneration == generation) {
                        advancingGeneration = null
                    }
                }
            }
        }
    }

    /**
     * Start playing [track] with [playback].
     */
    override fun play(track: TrackInfo, playback: PlaybackResource) {
        currentTrackSource = null
        currentTrackEnqueuedBy = null
        playInternal(track, playback, fromAutoplay = false)
    }

    override fun removeQueuedTrack(
        sourceId: String,
        trackId: String,
        requester: MoeMusicUser?,
        bypassOwnership: Boolean,
    ): QueueRemoveResult = removeQueuedTrackInternal(sourceId, trackId, null, requester, bypassOwnership)

    override fun removeQueuedTrackByEntryId(
        sourceId: String,
        trackId: String,
        queueEntryId: String?,
        requester: MoeMusicUser?,
        bypassOwnership: Boolean,
    ): QueueRemoveResult = removeQueuedTrackInternal(sourceId, trackId, queueEntryId, requester, bypassOwnership)

    private fun removeQueuedTrackInternal(
        sourceId: String,
        trackId: String,
        queueEntryId: String?,
        requester: MoeMusicUser?,
        bypassOwnership: Boolean,
    ): QueueRemoveResult {
        val details = queue.removeUserTrackDetailed(
            sourceId = sourceId,
            trackId = trackId,
            queueEntryId = queueEntryId,
            requesterId = requester?.id,
            bypassOwnership = bypassOwnership,
        )
        if (details.result == TrackQueue.UserQueueRemovalResult.REMOVED) {
            eventBus.fire(
                OnQueueTrackRemoved(
                    track = requireNotNull(details.removedTrack),
                    requester = requester,
                    bypassOwnership = bypassOwnership,
                )
            )
        }
        logger.info(
            "Queue removal: requester={} bypass={} source={} trackId={} queueEntryId={} result={} title='{}'",
            requester?.displayName ?: "<server>",
            bypassOwnership,
            sourceId,
            trackId,
            queueEntryId.orEmpty(),
            details.result,
            details.removedTrack?.title.orEmpty(),
        )
        return when (details.result) {
            TrackQueue.UserQueueRemovalResult.REMOVED -> QueueRemoveResult.REMOVED
            TrackQueue.UserQueueRemovalResult.NOT_FOUND -> QueueRemoveResult.NOT_FOUND
            TrackQueue.UserQueueRemovalResult.FORBIDDEN -> QueueRemoveResult.FORBIDDEN
        }
    }

    override fun clearQueue(
        targetUserId: UUID?,
        targetUserName: String?,
        requester: MoeMusicUser?,
        bypassOwnership: Boolean,
    ): QueueClearOutcome {
        val details = queue.clearUserQueue(
            targetUserId = targetUserId,
            targetUserName = targetUserName,
            requesterId = requester?.id,
            bypassOwnership = bypassOwnership,
        )
        if (details.removedCount > 0) {
            eventBus.fire(
                OnQueueCleared(
                    removedTracks = details.removedTracks,
                    requester = requester,
                    targetUserId = targetUserId,
                    targetUserName = targetUserName,
                    bypassOwnership = bypassOwnership,
                )
            )
        }
        logger.info(
            "Queue clear: requester={} bypass={} targetUserId={} targetUserName={} removedCount={}",
            requester?.displayName ?: "<server>",
            bypassOwnership,
            targetUserId?.toString().orEmpty(),
            targetUserName.orEmpty(),
            details.removedCount,
        )
        return QueueClearOutcome(removedCount = details.removedCount)
    }

    private fun isCurrentTrackFromUser(ctx: TrackContext?, userId: UUID?, userName: String?): Boolean {
        if (ctx == null) return false
        if (ctx.state is PlaybackState.Stopped) return false
        if (currentTrackSource == TrackQueue.NextTrack.Source.AUTOPLAY) return false
        if (userId == null && userName.isNullOrBlank()) return false

        val trimmedName = userName?.trim()
        return (userId != null && currentTrackEnqueuedBy == userId) ||
            (!trimmedName.isNullOrEmpty() && ctx.track.submittedByUserName?.trim().equals(trimmedName, ignoreCase = true))
    }

    override fun isCurrentTrackFromUser(userId: UUID?, userName: String?): Boolean =
        isCurrentTrackFromUser(currentContext, userId, userName)

    override fun isCurrentTrackFromUser(user: MoeMusicUser?): Boolean =
        if (user == null) false else isCurrentTrackFromUser(user.id, user.displayName)

    private fun isInFlightTrackFromUser(inFlight: TrackQueue.NextTrack?, userId: UUID?, userName: String?): Boolean {
        if (inFlight == null) return false
        if (inFlight.source != TrackQueue.NextTrack.Source.USER_QUEUE) return false
        if (userId == null && userName.isNullOrBlank()) return false
        val trimmedName = userName?.trim()
        return (userId != null && inFlight.enqueuedBy == userId) ||
            (!trimmedName.isNullOrEmpty() && inFlight.track.submittedByUserName?.trim().equals(trimmedName, ignoreCase = true))
    }

    internal fun isInFlightTrackFromUser(userId: UUID?, userName: String?): Boolean =
        isInFlightTrackFromUser(inFlightNextTrack, userId, userName)

    override fun currentUserTrackMetrics(userId: UUID?, userName: String?): UserTrackMetrics {
        val queueMetrics = queue.userTrackMetrics(userId, userName)
        var count = queueMetrics.count
        var totalDurationMs = queueMetrics.totalDurationMs

        // Sample inFlightNextTrack before currentContext to prevent handover read-tears.
        // Handover sequence on the advancing thread sets currentContext first, then clears
        // inFlightNextTrack. Sampling in the opposite order guarantees that a track transitioning
        // from in-flight to current is observed in at least one of the snapshots.
        //
        // Above are from Gemini. For me, I think the track advance state machine got
        // unexpectedly messy and instead of patching on it, TODO: I may want to rewrite this some day...
        val inFlight = inFlightNextTrack
        val isInFlightFromUser = isInFlightTrackFromUser(inFlight, userId, userName)

        val current = currentContext
        val isCurrentFromUser = isCurrentTrackFromUser(current, userId, userName)

        if (inFlight != null && isInFlightFromUser) {
            val isCurrentSameAsInFlight = isCurrentFromUser &&
                current != null &&
                current.track.id == inFlight.track.id &&
                current.track.sourceId == inFlight.track.sourceId

            if (!isCurrentSameAsInFlight) {
                val inFlightDuration = inFlight.track.durationMs.takeIf { it > 0L } ?: 0L
                count += 1
                totalDurationMs += inFlightDuration
            }
        }

        if (isCurrentFromUser && current != null) {
            val currentDuration = current.track.durationMs.takeIf { it > 0L } ?: 0L
            count += 1
            totalDurationMs += currentDuration
        }

        return UserTrackMetrics(count, totalDurationMs)
    }

    override fun currentUserTrackMetrics(user: MoeMusicUser?): UserTrackMetrics =
        if (user == null) UserTrackMetrics(0, 0L) else currentUserTrackMetrics(user.id, user.displayName)

    private fun playInternal(
        track: TrackInfo,
        playback: PlaybackResource,
        fromAutoplay: Boolean,
    ): PlayInternalResult {
        if (!track.isAvailable) {
            val reason = track.unavailabilityMessage()
            logger.warn("Refusing to play unavailable track '{}': {}", track.title, reason)
            return playFailed(track, fromAutoplay, reason)
        }
        val finalTrack = sanitizeTrackForClient(track)
        if (playback.url.isBlank()) {
            logger.error("Refusing to play '{}' because the final playback resource URL is blank.", finalTrack.title)
            return playFailed(finalTrack, fromAutoplay, LocalizedText.key("error.moemusic.internal"))
        }
        when (val playbackVerdict = MediaUrlPolicy.evaluate(playback.url, serverOutboundPolicy())) {
            MediaUrlPolicyResult.Allow -> Unit
            is MediaUrlPolicyResult.Reject -> {
                logger.warn(
                    "Refusing to play '{}' because server media policy blocked {}",
                    finalTrack.title,
                    playback.url,
                )
                return playFailed(finalTrack, fromAutoplay, playbackVerdict.reason)
            }
        }
        val serverStartMonotonic = System.nanoTime() + BUFFER_NS
        val newContext = TrackContext(
            track = finalTrack,
            playback = playback,
            state = PlaybackState.Playing(0L),
            serverStartMonotonic = serverStartMonotonic,
            serverResumeMonotonic = serverStartMonotonic,
        )
        val publishVersion = synchronized(playbackStateLock) {
            cancelPendingAutoResumeLocked()
            cancelAdvanceJob()
            isAutoPaused = false  // explicit play clears any auto-pause state
            autoStartPolicy = AutoStartPolicy.ALLOWED
            startGeneration += 1
            currentContext = newContext
            markCurrentPlaybackFresh(playback)
            scheduleAdvance(finalTrack, positionMs = 0L, startDelayMs = BUFFER_NS / 1_000_000L)
            nextPublishVersionLocked()
        }
        val msg = PlaybackSnapshotPush(
            snapshot = finalTrack.playbackSnapshot(
                playback = playback,
                state = PlaybackState.Playing(0L),
                positionMs = 0L,
                anchorServerMonotonic = serverStartMonotonic,
            ),
            reason = PlaybackSnapshotPushReason.PLAYBACK_SNAPSHOT_PUSH_REASON_NEW_TRACK,
        )
        publishIfLatest(publishVersion) {
            broadcast(PacketIds.PLAYBACK_SNAPSHOT_PUSH, msg.encode())
            eventBus.fire(
                OnPlaybackStarted(
                    track = finalTrack,
                    playback = playback,
                    fromAutoplay = fromAutoplay,
                )
            )
        }
        logger.info(
            "Playback started: source={} id={} title='{}' autoplay={} durationMs={}",
            finalTrack.sourceId.orEmpty(),
            finalTrack.id,
            finalTrack.title,
            fromAutoplay,
            finalTrack.durationMs,
        )
        logger.debug("Playback resource for '{}' resolved to url='{}' headers={}", finalTrack.title, playback.url, playback.headers.keys)
        return PlayInternalResult.Started
    }

    private fun playFailed(
        track: TrackInfo,
        fromAutoplay: Boolean,
        reason: LocalizedText,
    ): PlayInternalResult {
        eventBus.fire(
            OnPlaybackStartFailed(
                track = track,
                fromAutoplay = fromAutoplay,
                reason = reason,
            )
        )
        return PlayInternalResult.Failed(reason)
    }

    /**
     * Pause playback. Computes current position from elapsed monotonic time and
     * broadcasts a [StateUpdate] with [PlaybackStateProto.PAUSED].
     */
    override fun pause() {
        pause(automatic = false)
    }

    private fun pause(automatic: Boolean) {
        val paused = synchronized(playbackStateLock) {
            cancelPendingAutoResumeLocked()
            if (!automatic) {
                isAutoPaused = false
            }
            val ctx = currentContext ?: return@synchronized null
            if (ctx.state !is PlaybackState.Playing) return@synchronized null
            if (automatic && isAutoPaused) return@synchronized null
            val positionMs = ((System.nanoTime() - ctx.serverStartMonotonic) / 1_000_000L).coerceAtLeast(0L)
            cancelAdvanceJob()
            currentContext = ctx.copy(state = PlaybackState.Paused(positionMs))
            if (automatic) {
                isAutoPaused = true
            }
            Triple(ctx, positionMs, nextPublishVersionLocked())
        } ?: return
        val (ctx, positionMs, publishVersion) = paused
        val msg = StateUpdate(
            state = PlaybackStateProto.PAUSED,
            position_ms = positionMs,
            position_anchor_server_monotonic = 0L,
        )
        publishIfLatest(publishVersion) {
            broadcast(PacketIds.STATE_UPDATE, msg.encode())
            eventBus.fire(
                OnPlaybackPaused(
                    track = ctx.track,
                    positionMs = positionMs,
                    automatic = automatic,
                )
            )
        }
        if (automatic) {
            logger.info(
                "Playback auto-paused (no active listeners): source={} id={} title='{}' positionMs={}",
                ctx.track.sourceId.orEmpty(),
                ctx.track.id,
                ctx.track.title,
                positionMs,
            )
        } else {
            logger.info(
                "Playback paused: source={} id={} title='{}' positionMs={}",
                ctx.track.sourceId.orEmpty(),
                ctx.track.id,
                ctx.track.title,
                positionMs,
            )
        }
    }

    /**
     * Automatically pause playback when all tracked clients have disconnected.
     *
     * The same pause path is used as a manual pause, so the auto-advance timer is also
     * cancelled here and rebuilt only when playback resumes.
     */
    fun autoPause() {
        pause(automatic = true)
    }

    /**
     * Resume playback after an [autoPause]. No-op if not currently auto-paused.
     *
     * When the paused track's URL needs an upstream refresh, the refresh runs asynchronously on
     * [scope] so caller threads (such as server packet handlers on first client join) do not block
     * on network I/O. If all listeners leave before the refresh completes, [autoPause] cancels the
     * pending auto-resume while preserving [isAutoPaused].
     */
    fun autoResume() {
        val immediate = synchronized(playbackStateLock) {
            if (!isAutoPaused) return
            val ctx = currentContext
            if (ctx == null) {
                cancelPendingAutoResumeLocked()
                isAutoPaused = false
                return
            }
            if (!needsPlaybackRefreshNow(allowWhenPaused = true)) {
                cancelPendingAutoResumeLocked()
                isAutoPaused = false
                commitResumeLocked(ctx)
            } else {
                val trackSessionId = currentTrackSessionId
                autoResumeJob?.cancel()
                autoResumeGeneration += 1
                val generation = autoResumeGeneration
                autoResumeJob = scope.launch {
                    val refreshed = refreshCurrentPlaybackIfDueSuspend("resume") ?: return@launch
                    val resumed = synchronized(playbackStateLock) {
                        if (!isAutoPaused ||
                            autoResumeGeneration != generation ||
                            currentTrackSessionId != trackSessionId
                        ) {
                            return@synchronized null
                        }
                        val latest = currentContext ?: return@synchronized null
                        isAutoPaused = false
                        autoResumeJob = null
                        commitResumeLocked(latest.copy(track = refreshed.track, playback = refreshed.playback))
                    } ?: return@launch
                    emitResumeBroadcastAndEvent(resumed, automatic = true)
                }
                null
            }
        }
        if (immediate != null) {
            emitResumeBroadcastAndEvent(immediate, automatic = true)
        }
    }

    /**
     * Resume from pause. Computes a fresh position anchor so clients can land at the correct position,
     * then broadcasts [StateUpdate].
     */
    override fun resume() {
        val trackSessionId = prepareManualResume() ?: run {
            startNextIfStopped()
            return
        }

        val refreshed = refreshCurrentPlaybackIfDue("resume") ?: return
        finishManualResume(trackSessionId, refreshed)
    }

    /**
     * Suspending counterpart to [resume] so coroutine-backed packet handlers can refresh an
     * expiring URL without blocking a worker thread in `runBlocking` and honor session cancellation.
     */
    internal suspend fun resumeAsync() {
        val trackSessionId = prepareManualResume() ?: run {
            startNextIfStopped()
            return
        }

        val refreshed = refreshCurrentPlaybackIfDueSuspend("resume") ?: return
        finishManualResume(trackSessionId, refreshed)
    }

    private fun prepareManualResume(): Long? = synchronized(playbackStateLock) {
        cancelPendingAutoResumeLocked()
        isAutoPaused = false
        if (currentContext == null) {
            allowAutoStartLocked()
            null
        } else {
            currentTrackSessionId
        }
    }

    private fun finishManualResume(trackSessionId: Long, refreshed: TrackContext) {
        val resumed = synchronized(playbackStateLock) {
            if (currentTrackSessionId != trackSessionId) return@synchronized null
            val latest = currentContext ?: return@synchronized null
            commitResumeLocked(latest.copy(track = refreshed.track, playback = refreshed.playback))
        } ?: return
        emitResumeBroadcastAndEvent(resumed, automatic = false)
    }

    private fun commitResumeLocked(refreshReadyContext: TrackContext): ResumedTransition? {
        val pausePos = (refreshReadyContext.state as? PlaybackState.Paused)?.positionMs ?: return null
        autoStartPolicy = AutoStartPolicy.ALLOWED
        val anchorServerMonotonic = System.nanoTime()
        val newStart = anchorServerMonotonic - pausePos * 1_000_000L
        currentContext = refreshReadyContext.copy(
            state = PlaybackState.Playing(pausePos),
            serverStartMonotonic = newStart,
            serverResumeMonotonic = anchorServerMonotonic,
        )
        scheduleAdvance(refreshReadyContext.track, positionMs = pausePos)
        return ResumedTransition(
            track = refreshReadyContext.track,
            playback = refreshReadyContext.playback,
            positionMs = pausePos,
            anchorServerMonotonic = anchorServerMonotonic,
            publishVersion = nextPublishVersionLocked(),
        )
    }

    private fun emitResumeBroadcastAndEvent(resumed: ResumedTransition, automatic: Boolean) {
        val msg = StateUpdate(
            state = PlaybackStateProto.PLAYING,
            position_ms = resumed.positionMs,
            position_anchor_server_monotonic = resumed.anchorServerMonotonic,
            playback = resumed.playback.toProto(),
        )
        publishIfLatest(resumed.publishVersion) {
            broadcast(PacketIds.STATE_UPDATE, msg.encode())
            eventBus.fire(
                OnPlaybackResumed(
                    track = resumed.track,
                    positionMs = resumed.positionMs,
                    automatic = automatic,
                )
            )
        }
        if (automatic) {
            logger.info(
                "Playback auto-resumed (active listener joined): source={} id={} title='{}' positionMs={}",
                resumed.track.sourceId.orEmpty(),
                resumed.track.id,
                resumed.track.title,
                resumed.positionMs,
            )
        } else {
            logger.info(
                "Playback resumed: source={} id={} title='{}' positionMs={}",
                resumed.track.sourceId.orEmpty(),
                resumed.track.id,
                resumed.track.title,
                resumed.positionMs,
            )
        }
    }

    /**
     * Seek to [positionMs]. Works whether playing or paused.
     * Broadcasts [StateUpdate] with an immediate position anchor when currently playing.
     */
    override fun seek(positionMs: Long) {
        val (trackSessionId, shouldRefresh) = prepareSeek() ?: return
        val refreshed = if (shouldRefresh) {
            refreshCurrentPlaybackIfDue("seek") ?: return
        } else {
            null
        }
        finishSeek(positionMs, trackSessionId, refreshed)
    }

    /**
     * Suspending counterpart to [seek] so coroutine-backed packet handlers honor session cancellation
     * when refreshing an expiring URL.
     */
    internal suspend fun seekAsync(positionMs: Long) {
        val (trackSessionId, shouldRefresh) = prepareSeek() ?: return
        val refreshed = if (shouldRefresh) {
            refreshCurrentPlaybackIfDueSuspend("seek") ?: return
        } else {
            null
        }
        finishSeek(positionMs, trackSessionId, refreshed)
    }

    private fun prepareSeek(): Pair<Long, Boolean>? = synchronized(playbackStateLock) {
        val initialContext = currentContext ?: return@synchronized null
        currentTrackSessionId to (initialContext.state is PlaybackState.Playing)
    }

    private fun finishSeek(positionMs: Long, trackSessionId: Long, refreshed: TrackContext?) {
        val transition = synchronized(playbackStateLock) {
            if (currentTrackSessionId != trackSessionId) return@synchronized null
            val live = currentContext ?: return@synchronized null
            val ctx = if (refreshed != null) {
                live.copy(track = refreshed.track, playback = refreshed.playback)
            } else {
                live
            }
            val normalizedPositionMs = normalizePosition(positionMs, ctx.track.durationMs)
            val isPlaying = ctx.state is PlaybackState.Playing
            val anchorServerMonotonic = if (isPlaying) System.nanoTime() else 0L
            val newStart = if (isPlaying) {
                anchorServerMonotonic - normalizedPositionMs * 1_000_000L
            } else {
                ctx.serverStartMonotonic
            }
            val newState =
                if (isPlaying) PlaybackState.Playing(normalizedPositionMs) else PlaybackState.Paused(normalizedPositionMs)
            currentContext = ctx.copy(
                state = newState,
                serverStartMonotonic = newStart,
                serverResumeMonotonic = if (isPlaying) anchorServerMonotonic else ctx.serverResumeMonotonic,
            )
            if (isPlaying) {
                scheduleAdvance(ctx.track, positionMs = normalizedPositionMs)
            } else {
                cancelAdvanceJob()
            }
            SeekTransition(
                track = ctx.track,
                playback = ctx.playback,
                normalizedPositionMs = normalizedPositionMs,
                isPlaying = isPlaying,
                anchorServerMonotonic = anchorServerMonotonic,
                publishVersion = nextPublishVersionLocked(),
            )
        } ?: return

        if (transition.normalizedPositionMs != positionMs) {
            logger.warn(
                "Playback seek position clamped: requestedMs={} normalizedMs={} source={} id={} title='{}'",
                positionMs,
                transition.normalizedPositionMs,
                transition.track.sourceId.orEmpty(),
                transition.track.id,
                transition.track.title,
            )
        }
        val protoState = if (transition.isPlaying) PlaybackStateProto.PLAYING else PlaybackStateProto.PAUSED
        val msg = StateUpdate(
            state = protoState,
            position_ms = transition.normalizedPositionMs,
            position_anchor_server_monotonic = transition.anchorServerMonotonic,
            playback = if (transition.isPlaying) transition.playback.toProto() else null,
        )
        publishIfLatest(transition.publishVersion) {
            broadcast(PacketIds.STATE_UPDATE, msg.encode())
            eventBus.fire(
                OnPlaybackSeeked(
                    track = transition.track,
                    positionMs = transition.normalizedPositionMs,
                    wasPlaying = transition.isPlaying,
                )
            )
        }
        logger.info(
            "Playback seeked: source={} id={} title='{}' positionMs={} wasPlaying={}",
            transition.track.sourceId.orEmpty(),
            transition.track.id,
            transition.track.title,
            transition.normalizedPositionMs,
            transition.isPlaying,
        )
    }

    /**
     * Skip the current track. Resolves the URL of the next track just-in-time then calls [play].
     * If the queue is empty, calls [stop] instead.
     */
    override fun skip() {
        val generation = startGeneration
        synchronized(advanceLock) {
            if (advancingGeneration == generation) {
                logger.debug("Skip already in flight for generation {}, discarding redundant skip.", generation)
                return
            }
            advancingGeneration = generation
        }
        scope.launch {
            try {
                startNextPlayableTrack(
                    stopWhenExhausted = true,
                    generation = generation,
                    requireAutoStartPermission = false,
                )
            } finally {
                synchronized(advanceLock) {
                    if (advancingGeneration == generation) {
                        advancingGeneration = null
                    }
                }
            }
        }
    }

    /**
     * Stop playback. Broadcasts [StateUpdate] with [PlaybackStateProto.STOPPED] and clears state.
     */
    override fun stop() {
        stop(manual = true)
    }

    /**
     * Returns true when the current playback context is eligible for an upstream URL refresh now.
     *
     * Packet handlers use this to keep the common fresh-cache path synchronous while offloading
     * actual network refreshes to a background coroutine.
     */
    fun needsPlaybackRefreshNow(allowWhenPaused: Boolean = false): Boolean {
        val ctx = currentContext ?: return false
        if (ctx.state is PlaybackState.Stopped) return false
        if (!allowWhenPaused && ctx.state is PlaybackState.Paused) return false
        if (!canRefreshCurrentPlayback(ctx)) return false
        val sourceId = ctx.track.sourceId ?: return false
        if (SourceUpstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) return false
        return !isBeforeRefreshDeadline(nanoClock())
    }

    /**
     * Build a [PlaybackSnapshot] for a newly active or late-joining client, reflecting the current playback position.
     * Returns null if nothing is playing.
     *
     * Paused tracks intentionally skip upstream refresh; clients do not pre-open streams while
     * paused and [resume] refreshes if needed before broadcasting `PLAYING`.
     */
    fun buildPlaybackSnapshot(): PlaybackSnapshot? {
        val ctx = currentContext ?: return null
        val effective = if (ctx.state is PlaybackState.Paused) {
            ctx
        } else {
            refreshCurrentPlaybackIfDue("playback_snapshot") ?: return null
        }
        return effective.toPlaybackSnapshot()
    }

    /**
     * Suspending counterpart to [buildPlaybackSnapshot] that refreshes an expiring playback URL
     * without blocking the calling thread.
     */
    suspend fun buildPlaybackSnapshotAsync(): PlaybackSnapshot? {
        val ctx = currentContext ?: return null
        val effective = if (ctx.state is PlaybackState.Paused) {
            ctx
        } else {
            refreshCurrentPlaybackIfDueSuspend("playback_snapshot") ?: return null
        }
        return effective.toPlaybackSnapshot()
    }

    /**
     * Emits the latest catch-up snapshot serialized with live playback broadcasts so an in-flight
     * async [autoResume] or [stop] cannot reorder `STATE_UPDATE` ahead of `PLAYBACK_SNAPSHOT_PUSH`.
     */
    internal fun publishCatchUpSnapshot(send: (PlaybackSnapshot) -> Unit) {
        synchronized(publishLock) {
            val snapshot = currentContext?.toPlaybackSnapshot() ?: return
            send(snapshot)
        }
    }

    internal suspend fun publishCatchUpSnapshotAsync(send: (PlaybackSnapshot) -> Unit) {
        val ctx = currentContext ?: return
        if (ctx.state !is PlaybackState.Paused) {
            refreshCurrentPlaybackIfDueSuspend("playback_snapshot") ?: return
        }
        synchronized(publishLock) {
            val snapshot = currentContext?.toPlaybackSnapshot() ?: return
            send(snapshot)
        }
    }

    fun clearPlaybackCache() {
        synchronized(playbackCacheLock) {
            playbackCacheGeneration += 1L
            playbackResolutionCache.clear()
        }
        resolveSingleflight.clear()
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /**
     * Resolve [track] to a directly playable client resource.
     *
     * All playable tracks must have a [TrackInfo.sourceId] so the correct
     * [org.lolicode.moemusic.api.MusicSource.resolve]
     * implementation is dispatched. The source receives the full [TrackInfo]; it uses [TrackInfo.id]
     * to locate and sign the audio stream.
     */
    private suspend fun resolveTrackForPlayback(
        track: TrackInfo,
        refreshMetadata: Boolean = true,
        allowPlaybackCache: Boolean = true,
    ): UserResult<ResolvedPlayback> {
        if (!track.isAvailable) {
            logger.info(
                "Refusing to resolve unavailable track '{}': {}",
                track.title,
                track.unavailabilityMessage().debugString()
            )
            return UserResult.Error(track.unavailabilityMessage())
        }
        val sourceId = track.sourceId
        if (sourceId == null) {
            logger.error(
                "Refusing to play '{}' because it has no sourceId; all queued tracks must be associated with a source.",
                track.title
            )
            return UserResult.Error(LocalizedText.key("error.moemusic.internal"))
        }

        val source = PluginManager.musicSourceSnapshot().firstOrNull { it.id == sourceId }
        if (source == null) {
            logger.error(
                "Refusing to play '{}' because source '{}' is not registered.",
                track.title, sourceId,
            )
            return UserResult.Error(LocalizedText.key("error.moemusic.internal"))
        }

        val cacheKey = track.id.takeIf(String::isNotBlank)?.let { PlaybackCacheKey(sourceId, it) }
        val cachedResolution = if (allowPlaybackCache && cacheKey != null) {
            lookupCachedPlaybackResolution(cacheKey)
        } else {
            null
        }

        val resolution = if (cachedResolution != null) {
            logger.debug("Reusing cached playback resource for '{}' (source='{}').", track.title, sourceId)
            cachedResolution
        } else {
            if (SourceUpstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) {
                logger.debug(
                    "Skipping upstream resolve for '{}' (source='{}') while playback circuit breaker is open.",
                    track.title,
                    sourceId,
                )
                return UserResult.Error(SourceUpstreamGuard.rateLimitMessage())
            }

            val resolveAction: suspend () -> UserResult<PlaybackResolution> = {
                val cacheGeneration = playbackCacheGeneration
                try {
                    val resolved = source.resolve(track)
                    SourceUpstreamGuard.recordSuccess(sourceId, SourceOperationBucket.PLAYBACK)
                    if (cacheKey != null) {
                        cachePlaybackResolutionIfEligible(cacheKey, resolved, cacheGeneration)
                    }
                    UserResult.Success(resolved)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (SourceUpstreamGuard.isRateLimitFailure(e)) {
                        SourceUpstreamGuard.recordRateLimit(sourceId, SourceOperationBucket.PLAYBACK)
                    }
                    logger.error(
                        "Failed to resolve playback resource for '{}' (source='{}'): {}",
                        track.title,
                        sourceId,
                        e.message,
                        e
                    )
                    UserResult.Error(UserFacingErrors.classify(e))
                }
            }

            val resolveResult = if (cacheKey != null) {
                resolveSingleflight.execute(cacheKey, resolveAction)
            } else {
                resolveAction()
            }
            when (resolveResult) {
                is UserResult.Success -> resolveResult.value
                is UserResult.Error -> return resolveResult
            }
        }

        val resolvedPlayback = resolution.playback
        if (resolvedPlayback.url.isBlank()) {
            logger.error(
                "Refusing to play '{}' because source '{}' returned a blank playback URL.",
                track.title,
                sourceId
            )
            return UserResult.Error(LocalizedText.key("error.moemusic.internal"))
        }

        val resolvedTrack = resolution.trackPatch?.let { patch -> track.applyResolvedTrackPatch(patch) } ?: track
        val needsDeferredMetadata = refreshMetadata &&
            resolvedTrack.id.isNotBlank() &&
            (resolvedTrack.durationMs <= 0L || (source.supportsDeferredMetadataRefresh && !resolvedTrack.lyricsFetched))

        val metadataTrack = if (needsDeferredMetadata) {
            if (SourceUpstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) {
                logger.debug(
                    "Skipping deferred metadata refresh for '{}' (source='{}') while playback circuit breaker is open.",
                    track.title,
                    sourceId,
                )
                resolvedTrack
            } else {
                val metadata = try {
                    source.getTrackInfo(resolvedTrack.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (SourceUpstreamGuard.isRateLimitFailure(e)) {
                        SourceUpstreamGuard.recordRateLimit(sourceId, SourceOperationBucket.PLAYBACK)
                    }
                    logger.warn(
                        "Ignoring metadata refresh exception for '{}' (source='{}'): {}",
                        track.title,
                        sourceId,
                        e.message,
                    )
                    UserResult.Error(UserFacingErrors.classify(e))
                }
                when (metadata) {
                    is UserResult.Success -> {
                        SourceUpstreamGuard.recordSuccess(sourceId, SourceOperationBucket.PLAYBACK)
                        metadata.value?.let { refreshed -> resolvedTrack.mergePreservingResolveMetadata(refreshed) }
                            ?: resolvedTrack.copy { lyricsFetched = true }
                    }

                    is UserResult.Error -> {
                        if (SourceUpstreamGuard.isRateLimitMessage(metadata.message)) {
                            SourceUpstreamGuard.recordRateLimit(sourceId, SourceOperationBucket.PLAYBACK)
                        }
                        logger.warn(
                            "Ignoring metadata refresh failure for '{}' (source='{}'): {}",
                            track.title,
                            sourceId,
                            metadata.message.debugString(),
                        )
                        resolvedTrack.copy { lyricsFetched = true }
                    }
                }
            }
        } else {
            resolvedTrack
        }

        return UserResult.Success(ResolvedPlayback(metadataTrack, resolvedPlayback))
    }

    private fun TrackInfo.applyResolvedTrackPatch(patch: ResolvedTrackPatch): TrackInfo =
        copy {
            coverUrl = patch.coverUrl ?: this@applyResolvedTrackPatch.coverUrl
            album = patch.album ?: this@applyResolvedTrackPatch.album
            lyricLrc = patch.lyricLrc ?: this@applyResolvedTrackPatch.lyricLrc
            secondaryLyricLrc = patch.secondaryLyricLrc ?: this@applyResolvedTrackPatch.secondaryLyricLrc
            patch.lyricsFetched?.let { lyricsFetched = it }
            loudness = this@applyResolvedTrackPatch.loudness.mergedWith(patch.loudness)
        }

    private fun TrackInfo.mergePreservingResolveMetadata(refreshed: TrackInfo): TrackInfo =
        mergePreservingRuntimeMetadata(refreshed).copy {
            sourceId = refreshed.sourceId ?: this@mergePreservingResolveMetadata.sourceId
            coverUrl = refreshed.coverUrl ?: this@mergePreservingResolveMetadata.coverUrl
            album = refreshed.album ?: this@mergePreservingResolveMetadata.album
            lyricLrc = refreshed.lyricLrc ?: this@mergePreservingResolveMetadata.lyricLrc
            secondaryLyricLrc =
                refreshed.secondaryLyricLrc ?: this@mergePreservingResolveMetadata.secondaryLyricLrc
            lyricsFetched = refreshed.lyricsFetched || this@mergePreservingResolveMetadata.lyricsFetched
        }

    private suspend fun playNow(track: TrackInfo, requesterId: UUID? = null): TrackAddResult {
        queue.removeMatchingUserTrack(track)
        val resolvedTrack = when (val result = resolveTrackForPlayback(track)) {
            is UserResult.Success -> result.value
            is UserResult.Error -> {
                playFailed(track, fromAutoplay = false, reason = result.message)
                throw UserFacingException(result.message)
            }
        }
        currentTrackSource = TrackQueue.NextTrack.Source.USER_QUEUE
        currentTrackEnqueuedBy = requesterId
        when (val playResult = playInternal(resolvedTrack.track, resolvedTrack.playback, fromAutoplay = false)) {
            PlayInternalResult.Started -> Unit
            is PlayInternalResult.Failed -> {
                currentTrackSource = null
                currentTrackEnqueuedBy = null
                throw UserFacingException(playResult.reason)
            }
        }
        return TrackAddResult.PLAYING_NOW
    }

    private suspend fun startNextPlayableTrack(
        stopWhenExhausted: Boolean,
        generation: Long,
        requireAutoStartPermission: Boolean,
    ) {
        val startingFromStopped = currentContext == null
        var encounteredRateLimit = false
        val deferredRateLimitedUserTracks = mutableListOf<TrackQueue.NextTrack>()
        try {
            repeat(MAX_START_ATTEMPTS) {
                if (!canContinueStart(generation, requireAutoStartPermission, startingFromStopped)) return

                val next = queue.nextTrack { inFlightNextTrack = it }
                if (next == null) {
                    if (stopWhenExhausted) stop(manual = false)
                    return
                }

                val nextSourceId = next.track.sourceId
                if (encounteredRateLimit &&
                    nextSourceId != null &&
                    SourceUpstreamGuard.isOpen(nextSourceId, SourceOperationBucket.PLAYBACK)
                ) {
                    inFlightNextTrack = null
                    if (next.source == TrackQueue.NextTrack.Source.USER_QUEUE) {
                        // Preserve remaining user-queued tracks for the rate-limited source instead of
                        // draining them; only keep scanning if another queued track is outside cooldown.
                        deferredRateLimitedUserTracks += next
                        if (!hasAnyQueuedUserTrackOutsideCooldown()) {
                            if (stopWhenExhausted) stop(manual = false)
                            return
                        }
                        return@repeat
                    }
                    if (!hasAnyAvailableAutoplayCandidate()) {
                        if (stopWhenExhausted) stop(manual = false)
                        return
                    }
                    return@repeat
                }

                val resolvedTrack = try {
                    when (val result = resolveTrackForPlayback(next.track)) {
                        is UserResult.Success -> result.value
                        is UserResult.Error -> {
                            inFlightNextTrack = null
                            val isRateLimited = SourceUpstreamGuard.isRateLimitMessage(result.message)
                            logger.warn(
                                "Skipping unplayable track '{}' while selecting the next track: {}",
                                next.track.title,
                                result.message.debugString(),
                            )
                            playFailed(
                                track = next.track,
                                fromAutoplay = next.source == TrackQueue.NextTrack.Source.AUTOPLAY,
                                reason = result.message,
                            )
                            notifyUserQueueTrackSkipped(next, result.message)
                            if (isRateLimited) {
                                encounteredRateLimit = true
                                // Stop immediately if no other non-cooled-down source can satisfy the next track,
                                // avoiding a 16-track burst against a rate-limited upstream.
                                if (!hasAnyPlayableCandidateOutsideCooldown()) {
                                    if (stopWhenExhausted) stop(manual = false)
                                    return
                                }
                            }
                            return@repeat
                        }
                    }
                } catch (t: Throwable) {
                    inFlightNextTrack = null
                    throw t
                }

                if (!canContinueStart(generation, requireAutoStartPermission, startingFromStopped)) {
                    inFlightNextTrack = null
                    requeueIfUserTrack(next)
                    return
                }

                currentTrackSource = next.source
                currentTrackEnqueuedBy = if (next.source == TrackQueue.NextTrack.Source.USER_QUEUE) next.enqueuedBy else null
                val playResult = try {
                    playInternal(
                        resolvedTrack.track,
                        resolvedTrack.playback,
                        fromAutoplay = next.source == TrackQueue.NextTrack.Source.AUTOPLAY,
                    )
                } finally {
                    inFlightNextTrack = null
                }
                when (playResult) {
                    PlayInternalResult.Started -> {
                        synchronized(advanceLock) {
                            if (advancingGeneration == generation) {
                                advancingGeneration = null
                            }
                        }
                        return
                    }
                    is PlayInternalResult.Failed -> {
                        currentTrackSource = null
                        currentTrackEnqueuedBy = null
                        notifyUserQueueTrackSkipped(next, playResult.reason)
                    }
                }
            }

            logger.warn("Failed to start a playable track after {} attempt(s).", MAX_START_ATTEMPTS)
            if (stopWhenExhausted) stop(manual = false)
        } finally {
            // Re-insert any deferred user tracks from cooled-down sources in original FIFO order.
            for (deferred in deferredRateLimitedUserTracks.asReversed()) {
                requeueIfUserTrack(deferred)
            }
        }
    }

    private fun ensureTrackAvailable(track: TrackInfo) {
        if (!track.isAvailable) {
            throw TrackUnavailableException(track.unavailabilityMessage())
        }
    }

    /**
     * Skip the current track only when its stable identity matches [sourceId] and [trackId].
     *
     * Used by exact-track moderation flows after queue removal has already been attempted.
     */
    fun skipIfCurrentTrackMatches(sourceId: String, trackId: String): Boolean {
        val current = currentContext?.track ?: return false
        if (current.sourceId != sourceId || current.id != trackId) return false
        skip()
        return true
    }

    private fun broadcast(packetId: PacketId, payload: ByteArray) {
        try {
            this.channel.sendToAllClients(packetId, payload)
        } catch (e: Exception) {
            logger.error("Failed to broadcast packet {}: {}", packetId, e.message, e)
        }
    }

    private fun stop(manual: Boolean) {
        val stopped = synchronized(playbackStateLock) {
            cancelPendingAutoResumeLocked()
            val track = currentContext?.track ?: return@synchronized null
            cancelAdvanceJob()
            isAutoPaused = false
            if (manual) {
                autoStartPolicy = AutoStartPolicy.BLOCKED_BY_MANUAL_STOP
                startGeneration += 1
                synchronized(advanceLock) {
                    advancingGeneration = null
                }
            } else {
                autoStartPolicy = AutoStartPolicy.ALLOWED
            }
            currentContext = null
            currentTrackSource = null
            currentTrackEnqueuedBy = null
            inFlightNextTrack = null
            clearCurrentPlaybackRefreshState()
            track to nextPublishVersionLocked()
        } ?: return
        val (stoppedTrack, publishVersion) = stopped
        val msg = StateUpdate(
            state = PlaybackStateProto.STOPPED,
            position_ms = 0L,
            position_anchor_server_monotonic = 0L,
        )
        publishIfLatest(publishVersion) {
            broadcast(PacketIds.STATE_UPDATE, msg.encode())
            eventBus.fire(OnPlaybackStopped(stoppedTrack, manual))
        }
        logger.info(
            "Playback stopped: source={} id={} title='{}' manual={}",
            stoppedTrack.sourceId.orEmpty(),
            stoppedTrack.id,
            stoppedTrack.title,
            manual,
        )
    }

    private fun allowAutoStart() {
        synchronized(playbackStateLock) {
            allowAutoStartLocked()
        }
    }

    private fun allowAutoStartLocked() {
        autoStartPolicy = AutoStartPolicy.ALLOWED
        startGeneration += 1
        synchronized(advanceLock) {
            advancingGeneration = null
        }
    }

    private fun canContinueStart(
        generation: Long,
        requireAutoStartPermission: Boolean,
        startingFromStopped: Boolean,
    ): Boolean =
        startGeneration == generation &&
                (!requireAutoStartPermission || autoStartPolicy == AutoStartPolicy.ALLOWED) &&
                (!startingFromStopped || currentContext == null)

    private fun requeueIfUserTrack(next: TrackQueue.NextTrack) {
        if (next.source != TrackQueue.NextTrack.Source.USER_QUEUE) return
        if (queue.containsUserTrack(next.track)) return
        queue.requeueUserFront(next.track, next.enqueuedBy)
    }

    private fun isCurrentTrack(track: TrackInfo): Boolean =
        currentContext?.track?.matchesQueueIdentity(track) == true

    private fun notifyUserQueueTrackSkipped(next: TrackQueue.NextTrack, reason: LocalizedText?) {
        if (next.source != TrackQueue.NextTrack.Source.USER_QUEUE) return
        onUserQueueTrackSkipped?.invoke(next.track, reason)
    }

    private fun scheduleAdvance(track: TrackInfo, positionMs: Long, startDelayMs: Long = 0L) {
        cancelAdvanceJob()
        if (track.durationMs <= 0L) return

        val remainingMs = (track.durationMs - positionMs).coerceAtLeast(0L) + startDelayMs
        advanceJob = scope.launch {
            delay(remainingMs.milliseconds)
            logger.debug(
                "Auto-advance: '{}' ended (remaining={}ms, startDelay={}ms), skipping to next.",
                track.title,
                remainingMs,
                startDelayMs,
            )
            skip()
        }
    }

    private fun cancelAdvanceJob() {
        advanceJob?.cancel()
        advanceJob = null
    }

    private fun cancelPendingAutoResumeLocked() {
        autoResumeGeneration += 1
        autoResumeJob?.cancel()
        autoResumeJob = null
    }

    private fun nextPublishVersionLocked(): Long {
        statePublishVersion += 1L
        return statePublishVersion
    }

    /**
     * Serializes packet broadcasts and EventBus delivery across threads while dropping stale
     * publications that were already superseded by a newer state transition under [playbackStateLock].
     */
    private inline fun publishIfLatest(expectedVersion: Long, block: () -> Unit) {
        synchronized(publishLock) {
            if (statePublishVersion != expectedVersion) return
            block()
        }
    }

    private fun refreshCurrentPlaybackIfDue(reason: String): TrackContext? {
        val ctx = currentContext ?: return null
        if (!canRefreshCurrentPlayback(ctx)) return ctx
        if (isBeforeRefreshDeadline(nanoClock())) return ctx
        val sourceId = ctx.track.sourceId ?: return ctx
        if (SourceUpstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) return ctx
        return runBlocking { refreshCurrentPlaybackIfDueSuspend(reason) }
    }

    private suspend fun refreshCurrentPlaybackIfDueSuspend(reason: String): TrackContext? {
        val ctx = currentContext ?: return null
        if (!canRefreshCurrentPlayback(ctx)) return ctx
        if (isBeforeRefreshDeadline(nanoClock())) return ctx
        val initialSourceId = ctx.track.sourceId ?: return ctx
        if (SourceUpstreamGuard.isOpen(initialSourceId, SourceOperationBucket.PLAYBACK)) return ctx

        return playbackRefreshMutex.withLock {
            val latest = currentContext ?: return@withLock null
            if (!canRefreshCurrentPlayback(latest)) return@withLock latest

            val now = nanoClock()
            if (isBeforeRefreshDeadline(now)) return@withLock latest
            val sourceId = latest.track.sourceId ?: return@withLock latest
            if (SourceUpstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) return@withLock latest

            val trackSessionId = currentTrackSessionId
            val refreshed = resolveTrackForPlayback(
                track = latest.track,
                refreshMetadata = false,
                allowPlaybackCache = false,
            )
            val current = currentContext ?: return@withLock null
            if (currentTrackSessionId != trackSessionId) {
                return@withLock current
            }

            when (refreshed) {
                is UserResult.Success -> {
                    val refreshedTrack = sanitizeTrackForClient(refreshed.value.track)
                    val playback = refreshed.value.playback
                    when (MediaUrlPolicy.evaluate(playback.url, serverOutboundPolicy())) {
                        MediaUrlPolicyResult.Allow -> {
                            val updated = synchronized(playbackStateLock) {
                                val live = currentContext ?: return@synchronized null
                                if (currentTrackSessionId != trackSessionId) return@synchronized live
                                val next = live.copy(track = refreshedTrack, playback = playback)
                                currentContext = next
                                markCurrentPlaybackFresh(playback)
                                next
                            } ?: return@withLock null
                            logger.debug("Refreshed playback resource for '{}' due to {}.", updated.track.title, reason)
                            updated
                        }

                        is MediaUrlPolicyResult.Reject -> {
                            markCurrentPlaybackRefreshFailed(rateLimited = false, sourceId = sourceId)
                            logger.warn(
                                "Keeping existing playback for '{}' because refreshed resource was blocked by server media policy: {}",
                                current.track.title,
                                playback.url,
                            )
                            current
                        }
                    }
                }

                is UserResult.Error -> {
                    markCurrentPlaybackRefreshFailed(
                        rateLimited = SourceUpstreamGuard.isRateLimitMessage(refreshed.message),
                        sourceId = sourceId,
                    )
                    logger.debug(
                        "Keeping existing playback for '{}' after {} refresh failed: {}",
                        current.track.title,
                        reason,
                        refreshed.message.debugString(),
                    )
                    current
                }
            }
        }
    }

    private fun hasAnyQueuedUserTrackOutsideCooldown(): Boolean =
        queue.userQueueSnapshot().any { track ->
            val sid = track.sourceId
            sid != null && !SourceUpstreamGuard.isOpen(sid, SourceOperationBucket.PLAYBACK)
        }

    private fun hasAnyPlayableCandidateOutsideCooldown(): Boolean {
        val queued = queue.userQueueSnapshot()
        if (queued.isNotEmpty()) {
            return queued.any { track ->
                val sid = track.sourceId
                sid != null && !SourceUpstreamGuard.isOpen(sid, SourceOperationBucket.PLAYBACK)
            }
        }
        return queue.autoplaySupplier != null && hasAnyAvailableAutoplayCandidate()
    }

    private fun hasAnyAvailableAutoplayCandidate(): Boolean =
        queue.hasAvailableAutoplaySource?.invoke()
            ?: PluginManager.musicSourceSnapshot().any { source ->
                source.supportsAutoplay && !SourceUpstreamGuard.isOpen(source.id, SourceOperationBucket.PLAYBACK)
            }

    private fun lookupCachedPlaybackResolution(key: PlaybackCacheKey): PlaybackResolution? {
        val nowEpochMs = epochMillisClock()
        synchronized(playbackCacheLock) {
            val cached = playbackResolutionCache[key] ?: return null
            if (nowEpochMs < cached.refreshAtEpochMs) {
                return cached.resolution
            }
            playbackResolutionCache.remove(key)
            return null
        }
    }

    private fun cachePlaybackResolutionIfEligible(
        key: PlaybackCacheKey,
        resolution: PlaybackResolution,
        expectedCacheGeneration: Long,
    ) {
        val url = resolution.playback.url
        if (url.isBlank()) return
        if (MediaUrlPolicy.evaluate(url, serverOutboundPolicy()) !is MediaUrlPolicyResult.Allow) return
        val expiresAtEpochMs = resolution.playback.expiresAtEpochMs ?: return
        val nowEpochMs = epochMillisClock()
        val remainingMs = expiresAtEpochMs - nowEpochMs
        if (remainingMs <= 0L) return
        val marginMs = computePreExpiryMarginMs(remainingMs)
        val refreshAtEpochMs = expiresAtEpochMs - marginMs
        if (refreshAtEpochMs <= nowEpochMs) return
        synchronized(playbackCacheLock) {
            // Drop stale in-flight resolutions that started before a config reload invalidated the cache.
            if (playbackCacheGeneration != expectedCacheGeneration) return
            playbackResolutionCache[key] = CachedPlaybackResolution(
                resolution = resolution,
                refreshAtEpochMs = refreshAtEpochMs,
            )
        }
    }

    private fun computePreExpiryMarginMs(remainingMs: Long): Long {
        if (remainingMs <= 0L) return 0L
        val configuredMargin = playbackRefreshPreExpiryMarginMs.coerceAtLeast(0L)
        return minOf(configuredMargin, remainingMs / 4L)
    }

    private fun canRefreshCurrentPlayback(ctx: TrackContext): Boolean =
        !ctx.playback.neverExpires && ctx.track.sourceId != null && ctx.track.id.isNotBlank()

    private fun isBeforeRefreshDeadline(nowNanos: Long): Boolean {
        if (currentPlaybackNeverExpires) return true
        if (!hasPlaybackRefreshDeadline) return false
        return currentPlaybackRefreshNotBeforeNanos - nowNanos > 0L
    }

    private fun markCurrentPlaybackFresh(
        playback: PlaybackResource,
        nowNanos: Long = nanoClock(),
        nowEpochMs: Long = epochMillisClock(),
    ) {
        consecutiveRefreshFailures = 0
        if (playback.neverExpires) {
            currentPlaybackNeverExpires = true
            hasPlaybackRefreshDeadline = false
            return
        }
        currentPlaybackNeverExpires = false
        currentPlaybackRefreshNotBeforeNanos = when {
            playback.expiresAtEpochMs != null -> {
                val remainingMs = (playback.expiresAtEpochMs!! - nowEpochMs).coerceAtLeast(0L)
                val freshForMs = (remainingMs - computePreExpiryMarginMs(remainingMs)).coerceAtLeast(0L)
                addClampedNanos(nowNanos, freshForMs)
            }
            else -> addClampedDeltaNanos(nowNanos, playbackRefreshCooldownNanos)
        }
        hasPlaybackRefreshDeadline = true
    }

    private fun addClampedNanos(nowNanos: Long, deltaMs: Long): Long {
        val clampedMs = deltaMs.coerceIn(0L, MAX_DEADLINE_SPAN_MS)
        return nowNanos + clampedMs * 1_000_000L
    }

    private fun addClampedDeltaNanos(nowNanos: Long, deltaNanos: Long): Long {
        val clamped = deltaNanos.coerceIn(0L, MAX_DEADLINE_SPAN_NANOS)
        return nowNanos + clamped
    }

    private fun markCurrentPlaybackRefreshFailed(
        rateLimited: Boolean,
        sourceId: String?,
        nowNanos: Long = nanoClock(),
    ) {
        consecutiveRefreshFailures = (consecutiveRefreshFailures + 1).coerceAtMost(10)
        val backoffNanos = if (rateLimited && sourceId != null) {
            val breakerNanos = SourceUpstreamGuard.remainingCooldownMs(sourceId, SourceOperationBucket.PLAYBACK, nowNanos) * 1_000_000L
            maxOf(breakerNanos, playbackRefreshFailureBackoffNanos)
        } else {
            val shift = (consecutiveRefreshFailures - 1).coerceIn(0, 4)
            val base = playbackRefreshFailureBackoffNanos.coerceAtLeast(0L)
            val max = maxOf(base, DEFAULT_PLAYBACK_REFRESH_MAX_FAILURE_BACKOFF_MS * 1_000_000L)
            val scaled = if (base > Long.MAX_VALUE / (1L shl shift)) Long.MAX_VALUE else base * (1L shl shift)
            scaled.coerceAtMost(max)
        }
        currentPlaybackNeverExpires = false
        currentPlaybackRefreshNotBeforeNanos = addClampedDeltaNanos(nowNanos, backoffNanos)
        hasPlaybackRefreshDeadline = true
    }

    private fun clearCurrentPlaybackRefreshState() {
        currentPlaybackRefreshNotBeforeNanos = 0L
        hasPlaybackRefreshDeadline = false
        currentPlaybackNeverExpires = false
        consecutiveRefreshFailures = 0
    }

    private fun normalizePosition(positionMs: Long, durationMs: Long): Long {
        val nonNegative = positionMs.coerceAtLeast(0L)
        if (durationMs <= 0L) return nonNegative
        return nonNegative.coerceAtMost(durationMs)
    }

    private fun TrackContext.toPlaybackSnapshot(): PlaybackSnapshot? {
        val now = System.nanoTime()
        return when (val playbackState = state) {
            is PlaybackState.Playing -> track.playbackSnapshot(
                playback = playback,
                state = playbackState,
                positionMs = normalizePosition(
                    (now - serverStartMonotonic) / 1_000_000L,
                    track.durationMs,
                ),
                anchorServerMonotonic = now,
            )

            is PlaybackState.Paused -> track.playbackSnapshot(
                playback = playback,
                state = playbackState,
                positionMs = normalizePosition(playbackState.positionMs, track.durationMs),
                anchorServerMonotonic = 0L,
            )

            PlaybackState.Stopped -> null
            else -> null
        }
    }

    private fun TrackInfo.playbackSnapshot(
        playback: PlaybackResource,
        state: PlaybackState,
        positionMs: Long,
        anchorServerMonotonic: Long,
    ): PlaybackSnapshot = PlaybackSnapshot(
        track = toProto(),
        playback = playback.toProto(),
        state = state.toProto(),
        position_ms = normalizePosition(positionMs, durationMs),
        position_anchor_server_monotonic = anchorServerMonotonic,
        lyric_lrc = lyricLrc.orEmpty(),
        secondary_lyric_lrc = secondaryLyricLrc.orEmpty(),
    )

    private fun PlaybackState.toProto(): PlaybackStateProto = when (this) {
        is PlaybackState.Playing -> PlaybackStateProto.PLAYING
        is PlaybackState.Paused -> PlaybackStateProto.PAUSED
        PlaybackState.Stopped -> PlaybackStateProto.STOPPED
        else -> PlaybackStateProto.STOPPED
    }

    private fun sanitizeTrackForClient(track: TrackInfo): TrackInfo =
        track.copy { coverUrl = sanitizeCoverUrl(track.coverUrl) }

    private fun sanitizeCoverUrl(coverUrl: String?): String? {
        val url = coverUrl?.takeIf { it.isNotBlank() } ?: return null
        return when (MediaUrlPolicy.evaluate(url, serverOutboundPolicy())) {
            MediaUrlPolicyResult.Allow -> url
            is MediaUrlPolicyResult.Reject -> {
                logger.debug("Dropping cover URL blocked by server media policy: {}", url)
                null
            }
        }
    }

    private fun serverOutboundPolicy(): MediaUrlAccessPolicy =
        MediaPolicyProfiles.sharedMediaFirewall()

    private enum class AutoStartPolicy {
        ALLOWED,
        BLOCKED_BY_MANUAL_STOP,
    }

    private sealed interface PlayInternalResult {
        data object Started : PlayInternalResult

        data class Failed(
            val reason: LocalizedText,
        ) : PlayInternalResult
    }

    private data class PlaybackCacheKey(
        val sourceId: String,
        val trackId: String,
    )

    private data class CachedPlaybackResolution(
        val resolution: PlaybackResolution,
        val refreshAtEpochMs: Long,
    )

    private data class ResolvedPlayback(
        val track: TrackInfo,
        val playback: PlaybackResource,
    )

    private data class ResumedTransition(
        val track: TrackInfo,
        val playback: PlaybackResource,
        val positionMs: Long,
        val anchorServerMonotonic: Long,
        val publishVersion: Long,
    )

    private data class SeekTransition(
        val track: TrackInfo,
        val playback: PlaybackResource,
        val normalizedPositionMs: Long,
        val isPlaying: Boolean,
        val anchorServerMonotonic: Long,
        val publishVersion: Long,
    )

    private companion object {
        /** Buffer time in nanoseconds before playback starts. Gives clients time to pre-buffer. */
        const val BUFFER_NS = 2_000_000_000L // 2 seconds
        const val MAX_START_ATTEMPTS = 16
        const val MAX_PLAYBACK_CACHE_ENTRIES = 256
        const val DEFAULT_PLAYBACK_REFRESH_COOLDOWN_MS = 600_000L
        const val DEFAULT_PLAYBACK_REFRESH_FAILURE_BACKOFF_MS = 30_000L
        const val DEFAULT_PLAYBACK_REFRESH_MAX_FAILURE_BACKOFF_MS = 300_000L
        const val DEFAULT_PRE_EXPIRY_MARGIN_MS = 120_000L
        /** Half of signed Long range (~146 years) so wrap-safe deadline subtraction stays positive. */
        const val MAX_DEADLINE_SPAN_NANOS = Long.MAX_VALUE / 2L
        const val MAX_DEADLINE_SPAN_MS = MAX_DEADLINE_SPAN_NANOS / 1_000_000L
    }
}

/** Convert API [TrackInfo] to proto [TrackInfoProto]. */
fun TrackInfo.toProto(): TrackInfoProto = TrackInfoProto(
    id = id,
    title = title,
    duration_ms = durationMs,
    cover_url = coverUrl.orEmpty(),
    source_id = sourceId.orEmpty(),
    album = album.orEmpty(),
    submitted_by_player_name = submittedByUserName.orEmpty(),
    loudness = loudness?.toProto(),
    artists = artists.map(ArtistInfo::toProto),
    // the server will block the track if it's unavailable, so toProto() will never be called for them
    // the only case is a response to a search request, which is always sent to a single client
    // In this case, localization is done by core network response mapping for the recipient.
    // So just omit it here for safe
    unavailable_reason = "",
    queue_entry_id = queueEntryId.orEmpty(),
)

/** Convert API [SelectionEntry] to proto [SelectionEntryProto]. */
fun SelectionEntry.toProto(): SelectionEntryProto = SelectionEntryProto(
    selection_id = selectionId,
    title = title,
    duration_ms = durationMs,
    source_id = sourceId.orEmpty(),
    album = album.orEmpty(),
    unavailable_reason = "",
    kind = kind.toProto(),
    artists = artists.map(ArtistInfo::toProto),
)

private fun ArtistInfo.toProto(): ArtistInfoProto = ArtistInfoProto(
    id = id,
    name = name,
)

/** Convert API [PlaybackResource] to proto [PlaybackResourceProto]. */
fun PlaybackResource.toProto(): PlaybackResourceProto = PlaybackResourceProto(
    url = url,
    headers = headers,
)

/** Convert proto [TrackInfoProto] to API [TrackInfo]. */
fun TrackInfoProto.toApi(): TrackInfo {
    val proto = this
    return TrackInfo(
        id = proto.id,
        title = proto.title,
        artists = proto.artists.map(ArtistInfoProto::toApi),
        durationMs = proto.duration_ms,
    ) {
        coverUrl = proto.cover_url.ifEmpty { null }
        sourceId = proto.source_id.ifEmpty { null }
        album = proto.album.ifEmpty { null }
        submittedByUserName = proto.submitted_by_player_name.ifEmpty { null }
        unavailableReason = proto.unavailable_reason.ifEmpty { null }?.let(LocalizedText::plain)
        lyricsFetched = false
        loudness = proto.loudness?.toApi()
        queueEntryId = proto.queue_entry_id.ifEmpty { null }
    }
}

private fun LoudnessInfo.toProto(): LoudnessInfoProto = LoudnessInfoProto(
    integrated_lufs = integratedLufs,
    peak = peak?.toProto(),
)

private fun PeakInfo.toProto(): PeakInfoProto = PeakInfoProto(
    amplitude_linear = amplitudeLinear,
    kind = kind.toProto(),
)

private fun PeakKind.toProto(): PeakKindProto = when (this) {
    PeakKind.UNKNOWN -> PeakKindProto.PEAK_KIND_UNKNOWN
    PeakKind.SAMPLE -> PeakKindProto.PEAK_KIND_SAMPLE
    PeakKind.TRUE -> PeakKindProto.PEAK_KIND_TRUE
}

private fun LoudnessInfoProto.toApi(): LoudnessInfo? = LoudnessInfo {
    integratedLufs = integrated_lufs
    peak = this@toApi.peak?.toApi()
}.normalizedOrNull()

private fun PeakInfoProto.toApi(): PeakInfo? = PeakInfo(amplitude_linear) {
    kind = this@toApi.kind.toApi()
}.normalizedOrNull()

private fun PeakKindProto.toApi(): PeakKind = when (this) {
    PeakKindProto.PEAK_KIND_UNKNOWN -> PeakKind.UNKNOWN
    PeakKindProto.PEAK_KIND_SAMPLE -> PeakKind.SAMPLE
    PeakKindProto.PEAK_KIND_TRUE -> PeakKind.TRUE
}

/** Convert proto [SelectionEntryProto] to API [SelectionEntry]. */
fun SelectionEntryProto.toApi(): SelectionEntry {
    val proto = this
    return SelectionEntry(
        selectionId = proto.selection_id,
        title = proto.title,
        artists = proto.artists.map(ArtistInfoProto::toApi),
        durationMs = proto.duration_ms,
    ) {
        sourceId = proto.source_id.ifEmpty { null }
        album = proto.album.ifEmpty { null }
        unavailableReason = proto.unavailable_reason.ifEmpty { null }?.let(LocalizedText::plain)
        kind = proto.kind.toApi()
    }
}

private fun ArtistInfoProto.toApi(): ArtistInfo = ArtistInfo(
    id = id,
    name = name,
)

/** Convert proto [PlaybackResourceProto] to API [PlaybackResource]. */
fun PlaybackResourceProto.toApi(): PlaybackResource {
    val proto = this
    return PlaybackResource(proto.url) { headers = proto.headers }
}

private fun SelectionEntryKind.toProto(): SelectionEntryKindProto = when (this) {
    SelectionEntryKind.TRACK -> SelectionEntryKindProto.SELECTION_ENTRY_KIND_TRACK
    SelectionEntryKind.CONTAINER -> SelectionEntryKindProto.SELECTION_ENTRY_KIND_CONTAINER
    SelectionEntryKind.UNKNOWN -> SelectionEntryKindProto.SELECTION_ENTRY_KIND_UNKNOWN
    else -> SelectionEntryKindProto.SELECTION_ENTRY_KIND_UNKNOWN
}

private fun SelectionEntryKindProto.toApi(): SelectionEntryKind = when (this) {
    SelectionEntryKindProto.SELECTION_ENTRY_KIND_TRACK -> SelectionEntryKind.TRACK
    SelectionEntryKindProto.SELECTION_ENTRY_KIND_CONTAINER -> SelectionEntryKind.CONTAINER
    SelectionEntryKindProto.SELECTION_ENTRY_KIND_UNKNOWN -> SelectionEntryKind.UNKNOWN
}
