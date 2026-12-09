package org.lolicode.moemusic.core.playback

import org.lolicode.moemusic.api.model.TrackInfo
import org.lolicode.moemusic.api.model.UserTrackMetrics
import org.lolicode.moemusic.api.model.copy
import org.lolicode.moemusic.api.model.matchesQueueIdentity
import java.util.UUID

/**
 * Dual-queue track source.
 *
 * The **user queue** holds tracks explicitly submitted by users and always takes priority.
 * When empty, [autoplaySupplier] is invoked to obtain the next autoplay track.
 *
 * Thread-safe for single-consumer use (server thread calls [nextTrack]; any thread may enqueue).
 *
 * @property autoplaySupplier Optional callback installed by [org.lolicode.moemusic.core.playback.autoplay.AutoplayManager].
 *   Called when the user queue is empty; must return the next autoplay track or null if none
 *   is currently available (e.g. while a refetch is in progress).
 */
class TrackQueue {

    data class NextTrack(
        val track: TrackInfo,
        val source: Source,
        val enqueuedBy: UUID? = null,
        val originalUserQueueIndex: Int = 0,
    ) {
        enum class Source {
            USER_QUEUE,
            AUTOPLAY,
        }
    }

    enum class UserQueueRemovalResult {
        REMOVED,
        NOT_FOUND,
        FORBIDDEN,
    }

    data class UserQueueRemovalDetails(
        val result: UserQueueRemovalResult,
        val removedTrack: TrackInfo? = null,
    )

    private data class QueuedTrack(
        val track: TrackInfo,
        val enqueuedBy: UUID?,
        val queueEntryId: String,
    )

    private val userQueue: ArrayDeque<QueuedTrack> = ArrayDeque()
    private val queueLock = Any()

    /**
     * Supplier for autoplay tracks.  Set by [org.lolicode.moemusic.core.playback.autoplay.AutoplayManager]
     * during server initialization.  Null means no autoplay is configured.
     */
    @Volatile
    var autoplaySupplier: (() -> TrackInfo?)? = null

    /**
     * Optional probe installed by [org.lolicode.moemusic.core.playback.autoplay.AutoplayManager]
     * reporting the shortest delay (in ms) until an autoplay retry/refetch can be attempted,
     * or `null` when autoplay is disabled, currently refetching, or has no autoplay-capable sources.
     */
    @Volatile
    internal var nextAutoplayRetryDelayMs: (() -> Long?)? = null

    /** Add a track to the user-submitted queue (highest priority). */
    fun enqueueUser(track: TrackInfo, enqueuedBy: UUID? = null) {
        synchronized(queueLock) {
            val entryId = UUID.randomUUID().toString()
            val stamped = track.copy { queueEntryId = entryId }
            userQueue.addLast(QueuedTrack(stamped, enqueuedBy, entryId))
        }
    }

    /** Reinsert a previously dequeued user track at the front of the queue. */
    fun requeueUserFront(track: TrackInfo, enqueuedBy: UUID? = null) {
        requeueUserAt(track, enqueuedBy, index = 0)
    }

    /**
     * Reinsert a previously dequeued user track at [index] (clamped to queue bounds) to preserve
     * relative FIFO ordering when earlier tracks from other sources were skipped in-place.
     */
    internal fun requeueUserAt(track: TrackInfo, enqueuedBy: UUID? = null, index: Int) {
        synchronized(queueLock) {
            val entryId = track.queueEntryId ?: UUID.randomUUID().toString()
            val stamped = if (track.queueEntryId == null) track.copy { queueEntryId = entryId } else track
            val targetIndex = index.coerceIn(0, userQueue.size)
            userQueue.add(targetIndex, QueuedTrack(stamped, enqueuedBy, entryId))
        }
    }

    /**
     * Add a track to the user-submitted queue only if the same logical track is not already
     * pending in the queue.
     *
     * @return `true` when the track was enqueued, `false` when a duplicate was already present.
     */
    fun enqueueUserIfAbsent(track: TrackInfo, enqueuedBy: UUID? = null): Boolean = synchronized(queueLock) {
        if (userQueue.any { it.track.matchesQueueIdentity(track) }) return@synchronized false
        val entryId = UUID.randomUUID().toString()
        val stamped = track.copy { queueEntryId = entryId }
        userQueue.addLast(QueuedTrack(stamped, enqueuedBy, entryId))
        true
    }

    /**
     * Returns the next track to play, or `null` if all queues are empty.
     *
     * Priority: user queue → [autoplaySupplier].
     */
    fun nextTrack(onPopped: ((NextTrack) -> Unit)? = null): NextTrack? =
        nextTrackWhere(canPickUserTrack = { true }, onPopped = onPopped)

    /**
     * Atomically selects and removes the first pending user track matching [canPickUserTrack]
     * without disturbing skipped entries.
     *
     * When the user queue has pending entries but none satisfy [canPickUserTrack]:
     * - if [fallbackToAutoplayWhenUserTracksDeferred] is `false`, returns `null` (preserving strict user-queue priority);
     * - if `true`, falls back to [autoplaySupplier] while keeping all deferred user tracks intact in FIFO order.
     *
     * Locking note: [canPickUserTrack] runs under [queueLock] and must only inspect leaf locks/state
     * (never call back into [TrackQueue]).
     */
    internal fun nextTrackWhere(
        canPickUserTrack: (TrackInfo) -> Boolean,
        fallbackToAutoplayWhenUserTracksDeferred: Boolean = false,
        onPopped: ((NextTrack) -> Unit)? = null,
    ): NextTrack? {
        var userQueueEmpty = false
        synchronized(queueLock) {
            userQueueEmpty = userQueue.isEmpty()
            if (!userQueueEmpty) {
                val iterator = userQueue.iterator()
                var index = 0
                while (iterator.hasNext()) {
                    val queued = iterator.next()
                    if (canPickUserTrack(queued.track)) {
                        iterator.remove()
                        val next = NextTrack(
                            track = queued.track,
                            source = NextTrack.Source.USER_QUEUE,
                            enqueuedBy = queued.enqueuedBy,
                            originalUserQueueIndex = index,
                        )
                        onPopped?.invoke(next)
                        return next
                    }
                    index += 1
                }
            }
        }
        if (!userQueueEmpty && !fallbackToAutoplayWhenUserTracksDeferred) {
            return null
        }
        val autoplayTrack = autoplaySupplier?.invoke() ?: return null
        val next = NextTrack(
            track = autoplayTrack,
            source = NextTrack.Source.AUTOPLAY,
        )
        onPopped?.invoke(next)
        return next
    }

    /** True when the user queue contains at least one entry matching [predicate]. */
    internal fun hasMatchingUserTrack(predicate: (TrackInfo) -> Boolean): Boolean = synchronized(queueLock) {
        userQueue.any { predicate(it.track) }
    }

    /** True when a user-queue entry with [queueEntryId] is currently pending. */
    internal fun containsQueueEntryId(queueEntryId: String): Boolean = synchronized(queueLock) {
        userQueue.any { it.queueEntryId == queueEntryId }
    }

    /** True if the user queue has at least one pending track. */
    fun hasUserTrack(): Boolean = synchronized(queueLock) { userQueue.isNotEmpty() }

    /** Total number of tracks in the user queue. */
    fun userQueueSize(): Int = synchronized(queueLock) { userQueue.size }

    /** Snapshot of the user queue for display purposes (ordered, not live). */
    fun userQueueSnapshot(): List<TrackInfo> = synchronized(queueLock) { userQueue.map { it.track } }

    /**
     * Compute the count and total duration in milliseconds of pending tracks submitted by the user in this queue.
     */
    fun userTrackMetrics(userId: UUID?, userName: String?): UserTrackMetrics = synchronized(queueLock) {
        if (userId == null && userName.isNullOrBlank()) {
            return@synchronized UserTrackMetrics(0, 0L)
        }
        val trimmedName = userName?.trim()
        var count = 0
        var totalDurationMs = 0L
        for ((track, enqueuedBy) in userQueue) {
            val matches = (userId != null && enqueuedBy == userId) ||
                (!trimmedName.isNullOrEmpty() && track.submittedByUserName?.trim().equals(trimmedName, ignoreCase = true))
            if (matches) {
                count++
                val duration = track.durationMs
                if (duration > 0L) {
                    totalDurationMs += duration
                }
            }
        }
        UserTrackMetrics(count, totalDurationMs)
    }

    /** Returns the distinct submitter user names in the user queue without snapshotting tracks. */
    fun distinctSubmitterNames(): Set<String> = synchronized(queueLock) {
        val names = LinkedHashSet<String>()
        for ((track) in userQueue) {
            val name = track.submittedByUserName?.trim()
            if (!name.isNullOrBlank()) {
                names.add(name)
            }
        }
        names
    }

    /** Returns the track at the specified index in the user queue, or null if out of bounds. */
    fun getQueuedTrack(index: Int): TrackInfo? = synchronized(queueLock) {
        if (index < 0 || index >= userQueue.size) return null
        for ((currentIndex, item) in userQueue.withIndex()) {
            if (currentIndex == index) return item.track
        }
        null
    }

    data class QueueSliceResult(
        val tracks: List<TrackInfo>,
        val totalSize: Int
    )

    fun userQueueSliceWithTotal(offset: Int, limit: Int): QueueSliceResult = synchronized(queueLock) {
        val total = userQueue.size
        val normalizedOffset = offset.coerceIn(0, total)
        val effectiveLimit = limit.coerceAtLeast(0)
        val toIndex = (normalizedOffset + effectiveLimit).coerceAtMost(total)
        if (normalizedOffset >= total || effectiveLimit <= 0) return QueueSliceResult(emptyList(), total)
        val result = ArrayList<TrackInfo>(toIndex - normalizedOffset)
        var currentIndex = 0
        for (queued in userQueue) {
            if (currentIndex in normalizedOffset until toIndex) {
                result.add(queued.track)
            }
            currentIndex++
            if (currentIndex >= toIndex) break
        }
        return QueueSliceResult(result, total)
    }

    /** Returns a paginated slice of user-queue tracks. */
    fun userQueueSlice(offset: Int, limit: Int): List<TrackInfo> = synchronized(queueLock) {
        val total = userQueue.size
        val normalizedOffset = offset.coerceIn(0, total)
        val effectiveLimit = limit.coerceAtLeast(0)
        val toIndex = (normalizedOffset + effectiveLimit).coerceAtMost(total)
        if (normalizedOffset >= total || effectiveLimit <= 0) return emptyList()
        val result = ArrayList<TrackInfo>(toIndex - normalizedOffset)
        var currentIndex = 0
        for (queued in userQueue) {
            if (currentIndex in normalizedOffset until toIndex) {
                result.add(queued.track)
            }
            currentIndex++
            if (currentIndex >= toIndex) break
        }
        result
    }

    /** True when the same logical track is already pending in the user queue. */
    fun containsUserTrack(track: TrackInfo): Boolean = synchronized(queueLock) {
        userQueue.any { it.track.matchesQueueIdentity(track) }
    }

    /** Remove the first pending user-queue entry matching [track]. */
    fun removeMatchingUserTrack(track: TrackInfo): Boolean = synchronized(queueLock) {
        val iterator = userQueue.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.track.matchesQueueIdentity(track)) {
                iterator.remove()
                return@synchronized true
            }
        }
        false
    }

    /** Remove the first pending user-queue entry matching [sourceId] and [trackId]. */
    fun removeUserTrack(sourceId: String, trackId: String): Boolean =
        removeUserTrackDetailed(sourceId, trackId, queueEntryId = null, requesterId = null, bypassOwnership = true).result == UserQueueRemovalResult.REMOVED

    /**
     * Remove the first pending user-queue entry matching [sourceId] and [trackId] only if
     * [requesterId] queued it or [bypassOwnership] is true.
     *
     * Used by packet-driven and command-driven queue deletion so the original enqueuer can
     * always remove their own track even without the general queue-removal permission.
     */
    fun removeUserTrack(
        sourceId: String,
        trackId: String,
        requesterId: UUID?,
        bypassOwnership: Boolean,
    ): UserQueueRemovalResult =
        removeUserTrackDetailed(sourceId, trackId, queueEntryId = null, requesterId = requesterId, bypassOwnership = bypassOwnership).result

    fun removeUserTrack(
        sourceId: String,
        trackId: String,
        queueEntryId: String?,
        requesterId: UUID?,
        bypassOwnership: Boolean,
    ): UserQueueRemovalResult =
        removeUserTrackDetailed(sourceId, trackId, queueEntryId = queueEntryId, requesterId = requesterId, bypassOwnership = bypassOwnership).result

    fun removeUserTrackDetailed(
        sourceId: String,
        trackId: String,
        queueEntryId: String? = null,
        requesterId: UUID? = null,
        bypassOwnership: Boolean = false,
    ): UserQueueRemovalDetails {
        synchronized(queueLock) {
            val targetEntry = (if (!queueEntryId.isNullOrBlank()) {
                userQueue.firstOrNull { it.queueEntryId == queueEntryId }
            } else if (!bypassOwnership && requesterId != null) {
                val own = userQueue.firstOrNull {
                    it.track.sourceId == sourceId && it.track.id == trackId && it.enqueuedBy == requesterId
                }
                own ?: userQueue.firstOrNull {
                    it.track.sourceId == sourceId && it.track.id == trackId
                }
            } else {
                userQueue.firstOrNull {
                    it.track.sourceId == sourceId && it.track.id == trackId
                }
            }) ?: return UserQueueRemovalDetails(UserQueueRemovalResult.NOT_FOUND)

            if (!bypassOwnership && (requesterId == null || targetEntry.enqueuedBy != requesterId)) {
                return UserQueueRemovalDetails(UserQueueRemovalResult.FORBIDDEN)
            }
            val iterator = userQueue.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item === targetEntry) {
                    iterator.remove()
                    break
                }
            }
            return UserQueueRemovalDetails(
                result = UserQueueRemovalResult.REMOVED,
                removedTrack = targetEntry.track,
            )
        }
    }

    /**
     * Clear tracks from the user queue matching the specified target criteria.
     *
     * @param targetUserId Optional user UUID filter.
     * @param targetUserName Optional user display name filter.
     * @param requesterId User ID of the caller.
     * @param bypassOwnership If true, removes all matching tracks regardless of ownership.
     */
    fun clearUserQueue(
        targetUserId: UUID? = null,
        targetUserName: String? = null,
        requesterId: UUID? = null,
        bypassOwnership: Boolean = false,
    ): UserQueueClearDetails {
        synchronized(queueLock) {
            if (targetUserId == null && targetUserName != null && targetUserName.isBlank()) {
                return UserQueueClearDetails(emptyList())
            }
            if (targetUserId == null && targetUserName == null && !bypassOwnership) {
                return UserQueueClearDetails(emptyList())
            }
            val removed = ArrayList<TrackInfo>()
            val trimmedTargetName = targetUserName?.trim()
            val iterator = userQueue.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                val matchesTarget = when {
                    targetUserId != null -> item.enqueuedBy == targetUserId
                    trimmedTargetName != null -> item.track.submittedByUserName.equals(trimmedTargetName, ignoreCase = true)
                    else -> true
                }
                if (matchesTarget) {
                    if (bypassOwnership || (requesterId != null && item.enqueuedBy == requesterId)) {
                        iterator.remove()
                        removed.add(item.track)
                    }
                }
            }
            return UserQueueClearDetails(removed)
        }
    }
}

data class UserQueueClearDetails(
    val removedTracks: List<TrackInfo>,
) {
    val removedCount: Int get() = removedTracks.size
}
