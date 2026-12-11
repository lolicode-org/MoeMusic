package org.lolicode.moemusic.core.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.lolicode.moemusic.api.AlreadyQueuedException
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.MoeMusicUser
import org.lolicode.moemusic.api.TrackUnavailableException
import org.lolicode.moemusic.api.UserFacingException
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.debugString
import org.lolicode.moemusic.api.event.EventBus
import org.lolicode.moemusic.api.event.OnPlaybackPaused
import org.lolicode.moemusic.api.event.OnPlaybackResumed
import org.lolicode.moemusic.api.event.OnPlaybackSeeked
import org.lolicode.moemusic.api.event.OnPlaybackStartFailed
import org.lolicode.moemusic.api.event.OnPlaybackStarted
import org.lolicode.moemusic.api.event.OnPlaybackStopped
import org.lolicode.moemusic.api.event.OnQueueCleared
import org.lolicode.moemusic.api.event.OnQueueTrackRemoved
import org.lolicode.moemusic.api.model.ArtistInfo
import org.lolicode.moemusic.api.model.LoudnessInfo
import org.lolicode.moemusic.api.model.PeakInfo
import org.lolicode.moemusic.api.model.PeakKind
import org.lolicode.moemusic.api.model.PlaybackResource
import org.lolicode.moemusic.api.model.PlaybackState
import org.lolicode.moemusic.api.model.SelectionEntry
import org.lolicode.moemusic.api.model.SelectionEntryKind
import org.lolicode.moemusic.api.model.TrackAddMode
import org.lolicode.moemusic.api.model.TrackAddResult
import org.lolicode.moemusic.api.model.TrackContext
import org.lolicode.moemusic.api.model.TrackInfo
import org.lolicode.moemusic.api.model.UserTrackMetrics
import org.lolicode.moemusic.api.model.copy
import org.lolicode.moemusic.api.model.isAvailable
import org.lolicode.moemusic.api.model.matchesQueueIdentity
import org.lolicode.moemusic.api.model.normalizedOrNull
import org.lolicode.moemusic.api.model.unavailabilityMessage
import org.lolicode.moemusic.api.service.IPlaybackController
import org.lolicode.moemusic.api.service.QueueClearOutcome
import org.lolicode.moemusic.api.service.QueueRemoveResult
import org.lolicode.moemusic.core.event.CoreEvents
import org.lolicode.moemusic.core.media.MediaUrlPolicyResult
import org.lolicode.moemusic.core.protocol.PacketId
import org.lolicode.moemusic.core.protocol.PacketIds
import org.lolicode.moemusic.core.protocol.proto.ArtistInfoProto
import org.lolicode.moemusic.core.protocol.proto.LoudnessInfoProto
import org.lolicode.moemusic.core.protocol.proto.PeakInfoProto
import org.lolicode.moemusic.core.protocol.proto.PeakKindProto
import org.lolicode.moemusic.core.protocol.proto.PlaybackResourceProto
import org.lolicode.moemusic.core.protocol.proto.PlaybackSnapshot
import org.lolicode.moemusic.core.protocol.proto.PlaybackSnapshotPush
import org.lolicode.moemusic.core.protocol.proto.PlaybackSnapshotPushReason
import org.lolicode.moemusic.core.protocol.proto.PlaybackStateProto
import org.lolicode.moemusic.core.protocol.proto.SelectionEntryKindProto
import org.lolicode.moemusic.core.protocol.proto.SelectionEntryProto
import org.lolicode.moemusic.core.protocol.proto.StateUpdate
import org.lolicode.moemusic.core.protocol.proto.TrackInfoProto
import org.lolicode.moemusic.core.source.SourceOperationBucket
import org.lolicode.moemusic.core.source.SourceUpstreamGuard
import org.lolicode.moemusic.core.transport.NetworkChannel
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

/**
 * Server-side playback state machine.
 *
 * Locking invariants (acyclic DAG):
 * - [stateLock] protects all mutable playback state, scheduled jobs, and [pendingPublications].
 * - [publishLock] serializes FIFO packet broadcasts and synchronous [EventBus] delivery outside [stateLock]
 *   (`publishLock -> stateLock`). Re-entrant calls from [EventBus] listeners are safe.
 * - [PlaybackResolver.refreshSerialized] holds `refreshMutex` (`refreshMutex -> stateLock`) and NEVER
 *   acquires [publishLock] or calls [drainPublications] while `refreshMutex` is held.
 * - [TrackQueue.nextTrackWhere] may read [PlaybackResolver.peekCached] (`queueLock -> cacheLock`).
 */
class ServerPlaybackController internal constructor(
    val channel: NetworkChannel,
    val queue: TrackQueue,
    val eventBus: EventBus,
    private val onUserQueueTrackSkipped: ((TrackInfo, LocalizedText?) -> Unit)?,
    private val onTrackSubmitted: ((TrackInfo, TrackAddResult) -> Unit)?,
    private val onUserQueueTrackDeferred: ((TrackInfo, LocalizedText?) -> Unit)?,
    private val hasAudience: () -> Boolean,
    internal val upstreamGuard: SourceUpstreamGuard,
) : IPlaybackController {
    constructor(
        channel: NetworkChannel,
        queue: TrackQueue,
        eventBus: EventBus = CoreEvents.bus,
        onUserQueueTrackSkipped: ((TrackInfo, LocalizedText?) -> Unit)? = null,
        onTrackSubmitted: ((TrackInfo, TrackAddResult) -> Unit)? = null,
        onUserQueueTrackDeferred: ((TrackInfo, LocalizedText?) -> Unit)? = null,
        hasAudience: () -> Boolean = { true },
    ) : this(
        channel = channel,
        queue = queue,
        eventBus = eventBus,
        onUserQueueTrackSkipped = onUserQueueTrackSkipped,
        onTrackSubmitted = onTrackSubmitted,
        onUserQueueTrackDeferred = onUserQueueTrackDeferred,
        hasAudience = hasAudience,
        upstreamGuard = SourceUpstreamGuard.shared,
    )
    private val logger = LoggerFactory.getLogger(ServerPlaybackController::class.java)

    /** Coroutine scope for auto-advance, async auto-resume, and cooldown recovery timers. */
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val resolver = PlaybackResolver(upstreamGuard = upstreamGuard)

    private val stateLock = Any()
    private val publishLock = Any()
    private val pendingPublications = ArrayDeque<() -> Unit>()

    private var advanceJob: Job? = null
    private var advanceSelectionJob: Job? = null
    private var autoResumeJob: Job? = null
    private var autoResumeGeneration: Long = 0L
    private var recoveryJob: Job? = null
    private var recoveryGeneration: Long = 0L
    private var refreshDeadline: RefreshDeadline = RefreshDeadline.None

    /** True when playback was paused automatically because all clients disconnected. */
    @Volatile
    var isAutoPaused: Boolean = false
        private set

    /** Current server-side playback snapshot. Null when nothing is loaded. */
    @Volatile
    override var currentContext: TrackContext? = null
        private set

    @Volatile
    private var autoStartPolicy: AutoStartPolicy = AutoStartPolicy.ALLOWED

    @Volatile
    private var startGeneration: Long = 0L

    @Volatile
    private var advancingGeneration: Long? = null

    @Volatile
    private var currentTrackSource: TrackQueue.NextTrack.Source? = null

    @Volatile
    private var currentTrackEnqueuedBy: UUID? = null

    @Volatile
    private var inFlightNextTrack: TrackQueue.NextTrack? = null

    internal var playbackRefreshCooldownNanos: Long
        get() = resolver.playbackRefreshCooldownNanos
        set(value) {
            resolver.playbackRefreshCooldownNanos = value
        }

    internal var playbackRefreshFailureBackoffNanos: Long
        get() = resolver.playbackRefreshFailureBackoffNanos
        set(value) {
            resolver.playbackRefreshFailureBackoffNanos = value
        }

    internal var playbackRefreshPreExpiryMarginMs: Long
        get() = resolver.playbackRefreshPreExpiryMarginMs
        set(value) {
            resolver.playbackRefreshPreExpiryMarginMs = value
        }

    internal var epochMillisClock: () -> Long
        get() = resolver.epochMillisClock
        set(value) {
            resolver.epochMillisClock = value
        }

    internal var nanoClock: () -> Long
        get() = resolver.nanoClock
        set(value) {
            resolver.nanoClock = value
        }

    internal var minRecoveryDelayMs: Long = DEFAULT_MIN_RECOVERY_DELAY_MS
    internal var recoveryBufferMs: Long = DEFAULT_RECOVERY_BUFFER_MS
    internal var graceRetryDelayMs: Long = DEFAULT_GRACE_RETRY_DELAY_MS

    override val isSkipInFlight: Boolean
        get() = advancingGeneration != null

    /**
     * Monotonic id for the currently loaded track session.
     *
     * Increments when a new track starts and stays stable across pause/resume/seek, so
     * platform-side features can safely key temporary per-track state to it.
     */
    val currentTrackSessionId: Long
        get() = synchronized(stateLock) { currentTrackSessionIdLocked() }

    override fun userQueueSnapshot(): List<TrackInfo> =
        queue.userQueueSnapshot()

    fun userQueueSize(): Int =
        queue.userQueueSize()

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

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

    suspend fun submitTrack(
        track: TrackInfo,
        requesterId: UUID?,
        mode: TrackAddMode,
        allowDuplicate: Boolean = false,
    ): TrackAddResult {
        ensureTrackAvailable(track)

        val result = when (mode) {
            TrackAddMode.NORMAL -> {
                enqueueAndPlay(track, requesterId, allowDuplicate)
                TrackAddResult.QUEUED
            }

            TrackAddMode.SKIP_AUTOPLAY -> {
                enqueueAndPlay(track, requesterId, allowDuplicate)
                val canInterruptAutoplay = synchronized(stateLock) {
                    currentTrackSource == TrackQueue.NextTrack.Source.AUTOPLAY
                } && (canAttemptUserTrack(track) || queue.hasMatchingUserTrack(::canAttemptUserTrack))
                if (canInterruptAutoplay) {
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

    fun willAutoStartIfQueued(): Boolean = synchronized(stateLock) {
        currentContext == null && advancingGeneration == null && autoStartPolicy == AutoStartPolicy.ALLOWED
    }

    /**
     * Start the next queued track only when nothing is currently loaded.
     */
    fun startNextIfStopped() {
        val generation = synchronized(stateLock) {
            if (currentContext != null || advancingGeneration != null || autoStartPolicy != AutoStartPolicy.ALLOWED) {
                logger.debug("Advance already in flight or playback active/blocked, discarding redundant startNext.")
                return
            }
            cancelRecoveryJobLocked()
            val gen = startGeneration
            advancingGeneration = gen
            gen
        }
        launchAdvanceSelection(
            stopWhenExhausted = false,
            generation = generation,
            requireAutoStartPermission = true,
        )
    }

    /**
     * Start playing [track] with [playback].
     */
    override fun play(track: TrackInfo, playback: PlaybackResource) {
        playInternal(
            track = track,
            playback = playback,
            fromAutoplay = false,
            trackSource = null,
            enqueuedBy = null,
        )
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

    private fun isCurrentTrackFromUser(
        ctx: TrackContext?,
        source: TrackQueue.NextTrack.Source?,
        enqueuedBy: UUID?,
        userId: UUID?,
        userName: String?,
    ): Boolean {
        if (ctx == null) return false
        if (ctx.state is PlaybackState.Stopped) return false
        if (source == TrackQueue.NextTrack.Source.AUTOPLAY) return false
        if (userId == null && userName.isNullOrBlank()) return false

        val trimmedName = userName?.trim()
        return (userId != null && enqueuedBy == userId) ||
            (!trimmedName.isNullOrEmpty() && ctx.track.submittedByUserName?.trim().equals(trimmedName, ignoreCase = true))
    }

    override fun isCurrentTrackFromUser(userId: UUID?, userName: String?): Boolean {
        val snapshot = synchronized(stateLock) {
            Triple(currentContext, currentTrackSource, currentTrackEnqueuedBy)
        }
        return isCurrentTrackFromUser(snapshot.first, snapshot.second, snapshot.third, userId, userName)
    }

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
        isInFlightTrackFromUser(synchronized(stateLock) { inFlightNextTrack }, userId, userName)

    override fun currentUserTrackMetrics(userId: UUID?, userName: String?): UserTrackMetrics {
        val queueMetrics = queue.userTrackMetrics(userId, userName)
        var count = queueMetrics.count
        var totalDurationMs = queueMetrics.totalDurationMs

        val (inFlight, current, source, enqueuedBy) = synchronized(stateLock) {
            TrackOwnershipSnapshot(
                inFlight = inFlightNextTrack,
                current = currentContext,
                source = currentTrackSource,
                enqueuedBy = currentTrackEnqueuedBy,
            )
        }

        val isInFlightFromUser = isInFlightTrackFromUser(inFlight, userId, userName)
        val isCurrentFromUser = isCurrentTrackFromUser(current, source, enqueuedBy, userId, userName)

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

    override fun pause() {
        pause(automatic = false)
    }

    /**
     * Automatically pause playback when no active listeners remain.
     *
     * Cancels any pending async auto-resume or cooldown recovery even when playback is already
     * paused or stopped, so an idle server with zero listeners never wakes up in the background.
     */
    fun autoPause() {
        pause(automatic = true)
    }

    /**
     * Resume playback after an [autoPause]. No-op if not currently auto-paused.
     *
     * When the paused track's URL needs an upstream refresh, the refresh runs asynchronously on
     * [scope] so caller threads (such as packet handlers on first client join) do not block on
     * network I/O. If all listeners leave before the refresh completes, [autoPause] cancels the
     * pending auto-resume while preserving [isAutoPaused].
     */
    fun autoResume() {
        val shouldDrain = synchronized(stateLock) {
            if (!isAutoPaused) return
            val ctx = currentContext
            if (ctx == null) {
                cancelPendingAutoResumeLocked()
                cancelRecoveryJobLocked()
                isAutoPaused = false
                return
            }
            if (!needsPlaybackRefreshNowLocked(allowWhenPaused = true)) {
                cancelPendingAutoResumeLocked()
                cancelRecoveryJobLocked()
                isAutoPaused = false
                enqueueResumePublicationLocked(ctx, automatic = true)
            } else {
                val trackSessionId = currentTrackSessionIdLocked()
                autoResumeJob?.cancel()
                autoResumeGeneration += 1
                val generation = autoResumeGeneration
                autoResumeJob = scope.launch {
                    val refreshed = refreshCurrentPlaybackIfDueSuspend("resume") ?: return@launch
                    val queued = synchronized(stateLock) {
                        if (!isAutoPaused ||
                            autoResumeGeneration != generation ||
                            currentTrackSessionIdLocked() != trackSessionId
                        ) {
                            return@synchronized false
                        }
                        val latest = currentContext ?: return@synchronized false
                        isAutoPaused = false
                        autoResumeJob = null
                        cancelRecoveryJobLocked()
                        enqueueResumePublicationLocked(
                            latest.copy(track = refreshed.track, playback = refreshed.playback),
                            automatic = true,
                        )
                    }
                    if (queued) {
                        drainPublications()
                    }
                }
                false
            }
        }
        if (shouldDrain) {
            drainPublications()
        }
    }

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

    override fun skip() {
        val generation = synchronized(stateLock) {
            val gen = startGeneration
            if (advancingGeneration == gen) {
                logger.debug("Skip already in flight for generation {}, discarding redundant skip.", gen)
                return
            }
            cancelRecoveryJobLocked()
            advancingGeneration = gen
            gen
        }
        launchAdvanceSelection(
            stopWhenExhausted = true,
            generation = generation,
            requireAutoStartPermission = false,
        )
    }

    private fun launchAdvanceSelection(
        stopWhenExhausted: Boolean,
        generation: Long,
        requireAutoStartPermission: Boolean,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var started = false
            try {
                started = startNextPlayableTrack(
                    stopWhenExhausted = stopWhenExhausted,
                    generation = generation,
                    requireAutoStartPermission = requireAutoStartPermission,
                )
            } finally {
                synchronized(stateLock) {
                    if (advancingGeneration == generation) {
                        advancingGeneration = null
                        advanceSelectionJob = null
                    }
                }
            }
            if (!started) {
                scheduleRecoveryIfNeeded()
            }
        }
        val shouldStart = synchronized(stateLock) {
            if (advancingGeneration == generation) {
                advanceSelectionJob = job
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            job.start()
        } else {
            job.cancel()
        }
    }

    override fun stop() {
        stop(manual = true)
    }

    /**
     * Returns true when the current playback context is eligible for an upstream URL refresh now.
     */
    fun needsPlaybackRefreshNow(allowWhenPaused: Boolean = false): Boolean = synchronized(stateLock) {
        needsPlaybackRefreshNowLocked(allowWhenPaused)
    }

    /**
     * Build a [PlaybackSnapshot] for a newly active or late-joining client, reflecting the current playback position.
     * Returns null if nothing is playing.
     */
    fun buildPlaybackSnapshot(): PlaybackSnapshot? {
        val ctx = synchronized(stateLock) { currentContext } ?: return null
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
        val ctx = synchronized(stateLock) { currentContext } ?: return null
        val effective = if (ctx.state is PlaybackState.Paused) {
            ctx
        } else {
            refreshCurrentPlaybackIfDueSuspend("playback_snapshot") ?: return null
        }
        return effective.toPlaybackSnapshot()
    }

    /**
     * Emits the latest catch-up snapshot on the same FIFO publication queue as live broadcasts so
     * concurrent transitions cannot reorder `STATE_UPDATE` ahead of `PLAYBACK_SNAPSHOT_PUSH`.
     */
    internal fun publishCatchUpSnapshot(send: (PlaybackSnapshot) -> Unit) {
        commitAndPublish {
            val snapshot = currentContext?.toPlaybackSnapshot() ?: return@commitAndPublish null
            return@commitAndPublish { send(snapshot) }
        }
    }

    internal suspend fun publishCatchUpSnapshotAsync(send: (PlaybackSnapshot) -> Unit) {
        val ctx = synchronized(stateLock) { currentContext } ?: return
        if (ctx.state !is PlaybackState.Paused) {
            refreshCurrentPlaybackIfDueSuspend("playback_snapshot") ?: return
        }
        commitAndPublish {
            val snapshot = currentContext?.toPlaybackSnapshot() ?: return@commitAndPublish null
            return@commitAndPublish { send(snapshot) }
        }
    }

    fun clearPlaybackCache() {
        resolver.clearCache()
    }

    /**
     * Cancels scheduled background jobs (auto-advance, pending auto-resume, cooldown recovery)
     * during server session teardown or runtime shutdown.
     */
    internal fun cancelBackgroundJobs() {
        synchronized(stateLock) {
            cancelAdvanceJobLocked()
            cancelAdvanceSelectionJobLocked()
            cancelPendingAutoResumeLocked()
            cancelRecoveryJobLocked()
        }
    }

    /**
     * Schedules a single delayed recovery attempt when playback is stopped with an active audience
     * and either deferred user-queue tracks or autoplay have a bounded cooldown/backoff remaining.
     */
    internal fun scheduleRecoveryIfNeeded() {
        val eligible = synchronized(stateLock) {
            currentContext == null &&
                autoStartPolicy == AutoStartPolicy.ALLOWED &&
                advancingGeneration == null &&
                hasAudience()
        }
        if (!eligible) return

        val nowNanos = nanoClock()
        val queuedSourceIds = queue.userQueueSnapshot().mapNotNull { it.sourceId }.toSet()
        val userCooldownMs = upstreamGuard.minRemainingCooldownMs(
            sourceIds = queuedSourceIds,
            bucket = SourceOperationBucket.PLAYBACK,
            nowNanos = nowNanos,
        )
        val autoplayDelayMs = queue.nextAutoplayRetryDelayMs?.invoke()
        val rawDelayMs = when {
            userCooldownMs != null && autoplayDelayMs != null -> minOf(userCooldownMs, autoplayDelayMs)
            userCooldownMs != null -> userCooldownMs
            else -> autoplayDelayMs
        } ?: return

        val effectiveDelayMs = (rawDelayMs + recoveryBufferMs.coerceAtLeast(0L))
            .coerceAtLeast(minRecoveryDelayMs.coerceAtLeast(1L))

        synchronized(stateLock) {
            if (currentContext != null ||
                autoStartPolicy != AutoStartPolicy.ALLOWED ||
                advancingGeneration != null ||
                !hasAudience()
            ) {
                return
            }
            cancelRecoveryJobLocked()
            val generation = recoveryGeneration
            logger.debug("Scheduling playback cooldown recovery in {}ms.", effectiveDelayMs)
            recoveryJob = scope.launch {
                delay(effectiveDelayMs.milliseconds)
                val shouldTrigger = synchronized(stateLock) {
                    if (recoveryGeneration != generation) {
                        return@synchronized false
                    }
                    recoveryJob = null
                    hasAudience()
                }
                if (shouldTrigger) {
                    startNextIfStopped()
                }
            }
        }
    }

    /**
     * Skip the current track only when its stable identity matches [sourceId] and [trackId].
     */
    fun skipIfCurrentTrackMatches(sourceId: String, trackId: String): Boolean {
        val current = synchronized(stateLock) { currentContext?.track } ?: return false
        if (current.sourceId != sourceId || current.id != trackId) return false
        skip()
        return true
    }

    // -------------------------------------------------------------------------
    // Internal state transitions & publication queue
    // -------------------------------------------------------------------------

    private inline fun commitAndPublish(block: () -> (() -> Unit)?) {
        val queued = synchronized(stateLock) {
            val action = block() ?: return@synchronized false
            pendingPublications.addLast(action)
            true
        }
        if (queued) {
            drainPublications()
        }
    }

    private fun drainPublications() {
        synchronized(publishLock) {
            while (true) {
                val next = synchronized(stateLock) { pendingPublications.removeFirstOrNull() } ?: return
                try {
                    next()
                } catch (t: Throwable) {
                    logger.error("Unexpected failure while publishing playback update: {}", t.message, t)
                }
            }
        }
    }

    private fun playInternal(
        track: TrackInfo,
        playback: PlaybackResource,
        fromAutoplay: Boolean,
        trackSource: TrackQueue.NextTrack.Source?,
        enqueuedBy: UUID?,
        clearAdvancingGeneration: Long? = null,
        clearInFlight: Boolean = false,
        canCommitLocked: (() -> Boolean)? = null,
    ): PlayInternalResult {
        if (!track.isAvailable) {
            val reason = track.unavailabilityMessage()
            logger.warn("Refusing to play unavailable track '{}': {}", track.title, reason)
            return playFailed(track, fromAutoplay, reason)
        }
        val finalTrack = resolver.sanitizeTrackForClient(track)
        if (playback.url.isBlank()) {
            logger.error("Refusing to play '{}' because the final playback resource URL is blank.", finalTrack.title)
            return playFailed(finalTrack, fromAutoplay, LocalizedText.key("error.moemusic.internal"))
        }
        when (val playbackVerdict = resolver.evaluateMediaUrl(playback.url)) {
            MediaUrlPolicyResult.Allow -> Unit
            is MediaUrlPolicyResult.Reject -> {
                logger.warn(
                    "Refusing to play '{}' because its resolved playback resource was blocked by server media policy: {}",
                    finalTrack.title,
                    playbackVerdict.reason.debugString(),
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
        val msg = PlaybackSnapshotPush(
            snapshot = finalTrack.playbackSnapshot(
                playback = playback,
                state = PlaybackState.Playing(0L),
                positionMs = 0L,
                anchorServerMonotonic = serverStartMonotonic,
            ),
            reason = PlaybackSnapshotPushReason.PLAYBACK_SNAPSHOT_PUSH_REASON_NEW_TRACK,
        ).encode()

        var committed = false
        commitAndPublish {
            if (canCommitLocked != null && !canCommitLocked()) {
                return@commitAndPublish null
            }
            committed = true
            cancelPendingAutoResumeLocked()
            cancelAdvanceJobLocked()
            cancelRecoveryJobLocked()
            isAutoPaused = false
            autoStartPolicy = AutoStartPolicy.ALLOWED
            startGeneration += 1
            if (clearAdvancingGeneration != null && advancingGeneration == clearAdvancingGeneration) {
                advancingGeneration = null
                advanceSelectionJob = null
            }
            if (clearInFlight) {
                inFlightNextTrack = null
            }
            currentContext = newContext
            currentTrackSource = trackSource
            currentTrackEnqueuedBy = if (trackSource == TrackQueue.NextTrack.Source.USER_QUEUE) enqueuedBy else null
            refreshDeadline = resolver.deadlineForFresh(playback)
            scheduleAdvanceLocked(finalTrack, positionMs = 0L, startDelayMs = BUFFER_NS / 1_000_000L)
            return@commitAndPublish {
                broadcast(PacketIds.PLAYBACK_SNAPSHOT_PUSH, msg)
                eventBus.fire(
                    OnPlaybackStarted(
                        track = finalTrack,
                        playback = playback,
                        fromAutoplay = fromAutoplay,
                    )
                )
            }
        }
        if (!committed) {
            return PlayInternalResult.Aborted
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

    private fun pause(automatic: Boolean) {
        var pausedInfo: Pair<TrackInfo, Long>? = null
        commitAndPublish {
            cancelPendingAutoResumeLocked()
            cancelRecoveryJobLocked()
            if (!automatic) {
                isAutoPaused = false
            }
            val ctx = currentContext ?: return@commitAndPublish null
            if (ctx.state !is PlaybackState.Playing) return@commitAndPublish null
            if (automatic && isAutoPaused) return@commitAndPublish null
            val positionMs = ((System.nanoTime() - ctx.serverStartMonotonic) / 1_000_000L).coerceAtLeast(0L)
            cancelAdvanceJobLocked()
            currentContext = ctx.copy(state = PlaybackState.Paused(positionMs))
            if (automatic) {
                isAutoPaused = true
            }
            pausedInfo = ctx.track to positionMs
            val msg = StateUpdate(
                state = PlaybackStateProto.PAUSED,
                position_ms = positionMs,
                position_anchor_server_monotonic = 0L,
            ).encode()
            return@commitAndPublish {
                broadcast(PacketIds.STATE_UPDATE, msg)
                eventBus.fire(
                    OnPlaybackPaused(
                        track = ctx.track,
                        positionMs = positionMs,
                        automatic = automatic,
                    )
                )
            }
        }
        val (track, positionMs) = pausedInfo ?: return
        if (automatic) {
            logger.info(
                "Playback auto-paused (no active listeners): source={} id={} title='{}' positionMs={}",
                track.sourceId.orEmpty(),
                track.id,
                track.title,
                positionMs,
            )
        } else {
            logger.info(
                "Playback paused: source={} id={} title='{}' positionMs={}",
                track.sourceId.orEmpty(),
                track.id,
                track.title,
                positionMs,
            )
        }
    }

    private fun prepareManualResume(): Long? = synchronized(stateLock) {
        cancelPendingAutoResumeLocked()
        cancelRecoveryJobLocked()
        isAutoPaused = false
        if (currentContext == null) {
            allowAutoStartLocked()
            null
        } else {
            currentTrackSessionIdLocked()
        }
    }

    private fun finishManualResume(trackSessionId: Long, refreshed: TrackContext) {
        val queued = synchronized(stateLock) {
            if (currentTrackSessionIdLocked() != trackSessionId) return@synchronized false
            val latest = currentContext ?: return@synchronized false
            cancelRecoveryJobLocked()
            enqueueResumePublicationLocked(
                latest.copy(track = refreshed.track, playback = refreshed.playback),
                automatic = false,
            )
        }
        if (queued) {
            drainPublications()
        }
    }

    private fun enqueueResumePublicationLocked(
        refreshReadyContext: TrackContext,
        automatic: Boolean,
    ): Boolean {
        val pausePos = (refreshReadyContext.state as? PlaybackState.Paused)?.positionMs ?: return false
        autoStartPolicy = AutoStartPolicy.ALLOWED
        val anchorServerMonotonic = System.nanoTime()
        val newStart = anchorServerMonotonic - pausePos * 1_000_000L
        currentContext = refreshReadyContext.copy(
            state = PlaybackState.Playing(pausePos),
            serverStartMonotonic = newStart,
            serverResumeMonotonic = anchorServerMonotonic,
        )
        scheduleAdvanceLocked(refreshReadyContext.track, positionMs = pausePos)
        val msg = StateUpdate(
            state = PlaybackStateProto.PLAYING,
            position_ms = pausePos,
            position_anchor_server_monotonic = anchorServerMonotonic,
            playback = refreshReadyContext.playback.toProto(),
        ).encode()
        pendingPublications.addLast {
            broadcast(PacketIds.STATE_UPDATE, msg)
            eventBus.fire(
                OnPlaybackResumed(
                    track = refreshReadyContext.track,
                    positionMs = pausePos,
                    automatic = automatic,
                )
            )
            if (automatic) {
                logger.info(
                    "Playback auto-resumed (active listener joined): source={} id={} title='{}' positionMs={}",
                    refreshReadyContext.track.sourceId.orEmpty(),
                    refreshReadyContext.track.id,
                    refreshReadyContext.track.title,
                    pausePos,
                )
            } else {
                logger.info(
                    "Playback resumed: source={} id={} title='{}' positionMs={}",
                    refreshReadyContext.track.sourceId.orEmpty(),
                    refreshReadyContext.track.id,
                    refreshReadyContext.track.title,
                    pausePos,
                )
            }
        }
        return true
    }

    private fun prepareSeek(): Pair<Long, Boolean>? = synchronized(stateLock) {
        val initialContext = currentContext ?: return@synchronized null
        currentTrackSessionIdLocked() to (initialContext.state is PlaybackState.Playing)
    }

    private fun finishSeek(positionMs: Long, trackSessionId: Long, refreshed: TrackContext?) {
        var seekLog: SeekLogInfo? = null
        commitAndPublish {
            if (currentTrackSessionIdLocked() != trackSessionId) return@commitAndPublish null
            val live = currentContext ?: return@commitAndPublish null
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
                scheduleAdvanceLocked(ctx.track, positionMs = normalizedPositionMs)
            } else {
                cancelAdvanceJobLocked()
            }
            seekLog = SeekLogInfo(ctx.track, normalizedPositionMs, isPlaying)
            val protoState = if (isPlaying) PlaybackStateProto.PLAYING else PlaybackStateProto.PAUSED
            val msg = StateUpdate(
                state = protoState,
                position_ms = normalizedPositionMs,
                position_anchor_server_monotonic = anchorServerMonotonic,
                playback = if (isPlaying) ctx.playback.toProto() else null,
            ).encode()
            return@commitAndPublish {
                broadcast(PacketIds.STATE_UPDATE, msg)
                eventBus.fire(
                    OnPlaybackSeeked(
                        track = ctx.track,
                        positionMs = normalizedPositionMs,
                        wasPlaying = isPlaying,
                    )
                )
            }
        }
        val info = seekLog ?: return
        if (info.normalizedPositionMs != positionMs) {
            logger.warn(
                "Playback seek position clamped: requestedMs={} normalizedMs={} source={} id={} title='{}'",
                positionMs,
                info.normalizedPositionMs,
                info.track.sourceId.orEmpty(),
                info.track.id,
                info.track.title,
            )
        }
        logger.info(
            "Playback seeked: source={} id={} title='{}' positionMs={} wasPlaying={}",
            info.track.sourceId.orEmpty(),
            info.track.id,
            info.track.title,
            info.normalizedPositionMs,
            info.isPlaying,
        )
    }

    private suspend fun playNow(track: TrackInfo, requesterId: UUID? = null): TrackAddResult {
        queue.removeMatchingUserTrack(track)
        val resolvedTrack = when (val result = resolver.resolve(track)) {
            is UserResult.Success -> result.value
            is UserResult.Error -> {
                playFailed(track, fromAutoplay = false, reason = result.message)
                throw UserFacingException(result.message)
            }
        }
        when (
            val playResult = playInternal(
                track = resolvedTrack.track,
                playback = resolvedTrack.playback,
                fromAutoplay = false,
                trackSource = TrackQueue.NextTrack.Source.USER_QUEUE,
                enqueuedBy = requesterId,
            )
        ) {
            PlayInternalResult.Started, PlayInternalResult.Aborted -> Unit
            is PlayInternalResult.Failed -> throw UserFacingException(playResult.reason)
        }
        return TrackAddResult.PLAYING_NOW
    }

    private suspend fun startNextPlayableTrack(
        stopWhenExhausted: Boolean,
        generation: Long,
        requireAutoStartPermission: Boolean,
    ): Boolean {
        val startingFromStopped = synchronized(stateLock) { currentContext == null }
        val deferredSourcesThisPass = HashSet<String>()
        val graceRetriedSourcesThisPass = HashSet<String>()

        repeat(MAX_START_ATTEMPTS) {
            if (!canContinueStart(generation, requireAutoStartPermission, startingFromStopped)) return false

            val next = queue.nextTrackWhere(
                canPickUserTrack = { candidate -> canAttemptUserTrack(candidate, deferredSourcesThisPass) },
                fallbackToAutoplayWhenUserTracksDeferred = true,
                onPopped = { popped ->
                    synchronized(stateLock) {
                        inFlightNextTrack = popped
                    }
                },
            )
            if (next == null) {
                if (stopWhenExhausted) stop(manual = false)
                return false
            }

            val resolveOutcome = try {
                resolveWithGraceRetry(
                    next = next,
                    generation = generation,
                    requireAutoStartPermission = requireAutoStartPermission,
                    startingFromStopped = startingFromStopped,
                    graceRetriedSourcesThisPass = graceRetriedSourcesThisPass,
                )
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (inFlightNextTrack === next) {
                        inFlightNextTrack = null
                    }
                }
                requeueIfUserTrack(next)
                throw e
            } catch (t: Throwable) {
                synchronized(stateLock) {
                    if (inFlightNextTrack === next) {
                        inFlightNextTrack = null
                    }
                }
                throw t
            }

            val resolvedTrack = when (resolveOutcome) {
                ResolveAttemptOutcome.Aborted -> {
                    synchronized(stateLock) {
                        if (inFlightNextTrack === next) {
                            inFlightNextTrack = null
                        }
                    }
                    requeueIfUserTrack(next)
                    return false
                }

                is ResolveAttemptOutcome.Failed -> {
                    synchronized(stateLock) {
                        inFlightNextTrack = null
                    }
                    val failureMessage = resolveOutcome.message
                    val isRateLimited = SourceUpstreamGuard.isRateLimitOrCooldownMessage(failureMessage)
                    val sourceId = next.track.sourceId
                    val remainingCooldownMs = sourceId?.let {
                        upstreamGuard.remainingCooldownMs(it, SourceOperationBucket.PLAYBACK)
                    } ?: 0L
                    if (isRateLimited) {
                        logger.warn(
                            "Deferring track '{}' (source='{}', id='{}') due to upstream rate limit / cooldown (remainingCooldownMs={}).",
                            next.track.title,
                            sourceId.orEmpty(),
                            next.track.id,
                            remainingCooldownMs,
                        )
                    } else {
                        logger.warn(
                            "Skipping unplayable track '{}' (source='{}', id='{}') while selecting the next track: {}",
                            next.track.title,
                            sourceId.orEmpty(),
                            next.track.id,
                            failureMessage.debugString(),
                        )
                    }
                    playFailed(
                        track = next.track,
                        fromAutoplay = next.source == TrackQueue.NextTrack.Source.AUTOPLAY,
                        reason = failureMessage,
                    )
                    if (isRateLimited) {
                        sourceId?.let { deferredSourcesThisPass += it }
                        if (next.source == TrackQueue.NextTrack.Source.USER_QUEUE) {
                            // Preserve the rate-limited user track at the front of the queue so
                            // it plays automatically once cooldown expires.
                            requeueIfUserTrack(next)
                            notifyUserQueueTrackDeferred(next, deferredNoticeReason(failureMessage, remainingCooldownMs))
                        }
                    } else {
                        notifyUserQueueTrackSkipped(next, failureMessage)
                    }
                    return@repeat
                }

                is ResolveAttemptOutcome.Resolved -> resolveOutcome.value
            }

            if (!canContinueStart(generation, requireAutoStartPermission, startingFromStopped)) {
                synchronized(stateLock) {
                    if (inFlightNextTrack === next) {
                        inFlightNextTrack = null
                    }
                }
                requeueIfUserTrack(next)
                return false
            }

            val playResult = try {
                playInternal(
                    track = resolvedTrack.track,
                    playback = resolvedTrack.playback,
                    fromAutoplay = next.source == TrackQueue.NextTrack.Source.AUTOPLAY,
                    trackSource = next.source,
                    enqueuedBy = if (next.source == TrackQueue.NextTrack.Source.USER_QUEUE) next.enqueuedBy else null,
                    clearAdvancingGeneration = generation,
                    clearInFlight = true,
                    canCommitLocked = {
                        canContinueStartLocked(generation, requireAutoStartPermission, startingFromStopped)
                    },
                )
            } finally {
                synchronized(stateLock) {
                    if (inFlightNextTrack === next) {
                        inFlightNextTrack = null
                    }
                }
            }
            when (playResult) {
                PlayInternalResult.Started -> return true
                PlayInternalResult.Aborted -> {
                    requeueIfUserTrack(next)
                    return false
                }
                is PlayInternalResult.Failed -> notifyUserQueueTrackSkipped(next, playResult.reason)
            }
        }

        logger.warn("Failed to start a playable track after {} attempt(s).", MAX_START_ATTEMPTS)
        if (stopWhenExhausted) stop(manual = false)
        return false
    }

    private fun stop(manual: Boolean) {
        var stoppedTrack: TrackInfo? = null
        commitAndPublish {
            cancelPendingAutoResumeLocked()
            cancelRecoveryJobLocked()
            if (manual) {
                autoStartPolicy = AutoStartPolicy.BLOCKED_BY_MANUAL_STOP
                startGeneration += 1
                cancelAdvanceSelectionJobLocked()
            } else {
                autoStartPolicy = AutoStartPolicy.ALLOWED
            }
            val track = currentContext?.track ?: return@commitAndPublish null
            cancelAdvanceJobLocked()
            isAutoPaused = false
            currentContext = null
            currentTrackSource = null
            currentTrackEnqueuedBy = null
            inFlightNextTrack = null
            refreshDeadline = RefreshDeadline.None
            stoppedTrack = track
            val msg = StateUpdate(
                state = PlaybackStateProto.STOPPED,
                position_ms = 0L,
                position_anchor_server_monotonic = 0L,
            ).encode()
            return@commitAndPublish {
                broadcast(PacketIds.STATE_UPDATE, msg)
                eventBus.fire(OnPlaybackStopped(track, manual))
            }
        }
        val track = stoppedTrack ?: return
        logger.info(
            "Playback stopped: source={} id={} title='{}' manual={}",
            track.sourceId.orEmpty(),
            track.id,
            track.title,
            manual,
        )
    }

    private fun refreshCurrentPlaybackIfDue(reason: String): TrackContext? {
        val candidate = synchronized(stateLock) { currentRefreshCandidateLocked() } ?: return null
        if (!resolver.isRefreshDue(candidate.context, candidate.deadline)) return candidate.context
        return runBlocking { refreshCurrentPlaybackIfDueSuspend(reason) }
    }

    private suspend fun refreshCurrentPlaybackIfDueSuspend(reason: String): TrackContext? =
        resolver.refreshSerialized(
            reason = reason,
            readCandidate = { synchronized(stateLock) { currentRefreshCandidateLocked() } },
            onApplied = { expectedSessionId, outcome ->
                // Hard lock-ordering rule: never call drainPublications() or acquire publishLock here.
                synchronized(stateLock) {
                    val live = currentContext ?: return@synchronized null
                    if (currentTrackSessionIdLocked() != expectedSessionId) return@synchronized live
                    when (outcome) {
                        is RefreshApplyOutcome.Updated -> {
                            val updated = live.copy(track = outcome.track, playback = outcome.playback)
                            currentContext = updated
                            refreshDeadline = resolver.deadlineForFresh(outcome.playback)
                            updated
                        }

                        is RefreshApplyOutcome.Failed -> {
                            refreshDeadline = resolver.deadlineForFailure(
                                previousDeadline = refreshDeadline,
                                rateLimited = outcome.rateLimited,
                                sourceId = outcome.sourceId,
                            )
                            live
                        }
                    }
                }
            },
        )

    private fun currentRefreshCandidateLocked(): RefreshCandidate? {
        val ctx = currentContext ?: return null
        return RefreshCandidate(
            trackSessionId = currentTrackSessionIdLocked(),
            context = ctx,
            deadline = refreshDeadline,
        )
    }

    private fun needsPlaybackRefreshNowLocked(allowWhenPaused: Boolean): Boolean {
        val ctx = currentContext ?: return false
        if (ctx.state is PlaybackState.Stopped) return false
        if (!allowWhenPaused && ctx.state is PlaybackState.Paused) return false
        return resolver.isRefreshDue(ctx, refreshDeadline)
    }

    private fun canAttemptUserTrack(
        track: TrackInfo,
        deferredSourcesThisPass: Set<String> = emptySet(),
    ): Boolean {
        val sourceId = track.sourceId ?: return true
        if (sourceId in deferredSourcesThisPass) return false
        if (!upstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) return true
        return resolver.peekCached(track) != null
    }

    private fun currentTrackSessionIdLocked(): Long =
        if (currentContext == null) 0L else startGeneration

    private fun allowAutoStartLocked() {
        autoStartPolicy = AutoStartPolicy.ALLOWED
        startGeneration += 1
        advancingGeneration = null
    }

    private fun canContinueStart(
        generation: Long,
        requireAutoStartPermission: Boolean,
        startingFromStopped: Boolean,
    ): Boolean = synchronized(stateLock) {
        canContinueStartLocked(generation, requireAutoStartPermission, startingFromStopped)
    }

    private fun canContinueStartLocked(
        generation: Long,
        requireAutoStartPermission: Boolean,
        startingFromStopped: Boolean,
    ): Boolean =
        startGeneration == generation &&
            advancingGeneration == generation &&
            (!requireAutoStartPermission || autoStartPolicy == AutoStartPolicy.ALLOWED) &&
            (!startingFromStopped || currentContext == null)

    private fun requeueIfUserTrack(next: TrackQueue.NextTrack) {
        if (next.source != TrackQueue.NextTrack.Source.USER_QUEUE) return
        val entryId = next.track.queueEntryId
        if (entryId != null) {
            if (queue.containsQueueEntryId(entryId)) return
        } else if (queue.containsUserTrack(next.track)) {
            return
        }
        queue.requeueUserAt(next.track, next.enqueuedBy, next.originalUserQueueIndex)
    }

    private fun ensureTrackAvailable(track: TrackInfo) {
        if (!track.isAvailable) {
            throw TrackUnavailableException(track.unavailabilityMessage())
        }
    }

    private fun isCurrentTrack(track: TrackInfo): Boolean =
        synchronized(stateLock) { currentContext?.track?.matchesQueueIdentity(track) == true }

    private fun notifyUserQueueTrackSkipped(next: TrackQueue.NextTrack, reason: LocalizedText?) {
        if (next.source != TrackQueue.NextTrack.Source.USER_QUEUE) return
        onUserQueueTrackSkipped?.invoke(next.track, reason)
    }

    private suspend fun resolveWithGraceRetry(
        next: TrackQueue.NextTrack,
        generation: Long,
        requireAutoStartPermission: Boolean,
        startingFromStopped: Boolean,
        graceRetriedSourcesThisPass: MutableSet<String>,
    ): ResolveAttemptOutcome {
        while (true) {
            when (val result = resolver.resolve(next.track)) {
                is UserResult.Success -> return ResolveAttemptOutcome.Resolved(result.value)
                is UserResult.Error -> {
                    val sourceId = next.track.sourceId
                    val isUpstreamRateLimit = SourceUpstreamGuard.isRateLimitMessage(result.message)
                    // When the first upstream rate-limit hit only consumed a grace strike and did
                    // not open the circuit breaker yet, retry once after a short delay so sporadic
                    // false positives (e.g. anti-bot glitches) recover without interrupting playback.
                    val canGraceRetry = isUpstreamRateLimit &&
                        sourceId != null &&
                        !upstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK) &&
                        graceRetriedSourcesThisPass.add(sourceId)
                    if (!canGraceRetry) {
                        return ResolveAttemptOutcome.Failed(result.message)
                    }
                    val retryDelayMs = graceRetryDelayMs.coerceAtLeast(0L)
                    logger.info(
                        "Retrying track '{}' (source='{}', id='{}') once in {}ms after single upstream rate-limit hit (breaker still closed).",
                        next.track.title,
                        sourceId,
                        next.track.id,
                        retryDelayMs,
                    )
                    if (retryDelayMs > 0L) {
                        delay(retryDelayMs.milliseconds)
                    }
                    if (!canContinueStart(generation, requireAutoStartPermission, startingFromStopped)) {
                        return ResolveAttemptOutcome.Aborted
                    }
                }
            }
        }
    }

    private fun deferredNoticeReason(
        failureMessage: LocalizedText,
        remainingCooldownMs: Long,
    ): LocalizedText? = when {
        remainingCooldownMs > 0L -> LocalizedText.key(
            "action.moemusic.playback.retry_in_seconds",
            SourceUpstreamGuard.cooldownSeconds(remainingCooldownMs),
        )
        SourceUpstreamGuard.isRateLimitOrCooldownMessage(failureMessage) -> null
        else -> failureMessage
    }

    private fun notifyUserQueueTrackDeferred(next: TrackQueue.NextTrack, reason: LocalizedText?) {
        if (next.source != TrackQueue.NextTrack.Source.USER_QUEUE) return
        onUserQueueTrackDeferred?.invoke(next.track, reason)
    }

    private fun broadcast(packetId: PacketId, payload: ByteArray) {
        try {
            channel.sendToAllClients(packetId, payload)
        } catch (e: Exception) {
            logger.error("Failed to broadcast packet {}: {}", packetId, e.message, e)
        }
    }

    private fun scheduleAdvanceLocked(track: TrackInfo, positionMs: Long, startDelayMs: Long = 0L) {
        cancelAdvanceJobLocked()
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

    private fun cancelAdvanceJobLocked() {
        advanceJob?.cancel()
        advanceJob = null
    }

    private fun cancelAdvanceSelectionJobLocked() {
        advanceSelectionJob?.cancel()
        advanceSelectionJob = null
        advancingGeneration = null
    }

    private fun cancelPendingAutoResumeLocked() {
        autoResumeGeneration += 1
        autoResumeJob?.cancel()
        autoResumeJob = null
    }

    private fun cancelRecoveryJobLocked() {
        recoveryGeneration += 1
        recoveryJob?.cancel()
        recoveryJob = null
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

    private enum class AutoStartPolicy {
        ALLOWED,
        BLOCKED_BY_MANUAL_STOP,
    }

    private sealed interface ResolveAttemptOutcome {
        data class Resolved(
            val value: ResolvedPlayback,
        ) : ResolveAttemptOutcome

        data class Failed(
            val message: LocalizedText,
        ) : ResolveAttemptOutcome

        data object Aborted : ResolveAttemptOutcome
    }

    private sealed interface PlayInternalResult {
        data object Started : PlayInternalResult

        data object Aborted : PlayInternalResult

        data class Failed(
            val reason: LocalizedText,
        ) : PlayInternalResult
    }

    private data class TrackOwnershipSnapshot(
        val inFlight: TrackQueue.NextTrack?,
        val current: TrackContext?,
        val source: TrackQueue.NextTrack.Source?,
        val enqueuedBy: UUID?,
    )

    private data class SeekLogInfo(
        val track: TrackInfo,
        val normalizedPositionMs: Long,
        val isPlaying: Boolean,
    )

    private companion object {
        /** Buffer time in nanoseconds before playback starts. Gives clients time to pre-buffer. */
        const val BUFFER_NS = 2_000_000_000L // 2 seconds
        const val MAX_START_ATTEMPTS = 16
        const val DEFAULT_MIN_RECOVERY_DELAY_MS = 1_000L
        const val DEFAULT_RECOVERY_BUFFER_MS = 200L
        const val DEFAULT_GRACE_RETRY_DELAY_MS = 1_000L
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

/** Convert API [PlaybackResourceProto] to API [PlaybackResource]. */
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
