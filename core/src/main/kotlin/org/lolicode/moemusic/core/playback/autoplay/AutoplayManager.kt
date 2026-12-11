package org.lolicode.moemusic.core.playback.autoplay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.lolicode.moemusic.api.service.FilterVerdict
import org.lolicode.moemusic.api.MusicSource
import org.lolicode.moemusic.api.model.TrackInfo
import org.lolicode.moemusic.core.config.AutoplayConfig
import org.lolicode.moemusic.core.contentfilter.ContentFilterRuntime
import org.lolicode.moemusic.core.error.UserFacingErrors
import org.lolicode.moemusic.core.playback.TrackQueue
import org.lolicode.moemusic.core.source.SourceOperationBucket
import org.lolicode.moemusic.core.source.SourceUpstreamGuard
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages server-side autoplay.
 *
 * On [initialize]:
 * 1. A background coroutine fetches autoplay tracks from **every** registered [MusicSource]
 *    by calling [MusicSource.getAutoplayTracks].
 * 2. Results are combined and shuffled into a non-repeating "deck".
 * 3. [TrackQueue.autoplaySupplier] is set to a supplier that pops from the deck one at a time.
 * 4. When the deck is exhausted another background fetch is automatically triggered.
 *
 * Thread-safety: the deck is protected by `synchronized(deck)` so that calls from the
 * server thread ([TrackQueue.autoplaySupplier] side) and from IO coroutines (refetch side) are safe.
 */
class AutoplayManager(
    private val config: AutoplayConfig,
    private val scope: CoroutineScope,
    private val minimumRefetchIntervalMs: Long = DEFAULT_MINIMUM_REFETCH_INTERVAL_MS,
    private val deferInitialFetch: Boolean = false,
) {
    private val logger = LoggerFactory.getLogger(AutoplayManager::class.java)

    internal var upstreamGuard: SourceUpstreamGuard = SourceUpstreamGuard.shared
    internal var nanoClock: () -> Long = System::nanoTime

    private val deck: ArrayDeque<TrackInfo> = ArrayDeque()
    @Volatile private var closed: Boolean = false

    /** True while an async refetch is in progress — prevents stacking parallel fetches. */
    private val refetchInProgress = AtomicBoolean(false)

    /** Timestamp of the most recent completed refetch, used to throttle empty/all-fail loops. */
    @Volatile private var lastRefetchCompletedAtNanos: Long = 0L

    @Volatile private var consecutiveEmptyRefetches: Int = 0

    @Volatile private var configuredSources: List<MusicSource> = emptyList()

    @Volatile private var initialFetchTriggered: Boolean = false

    @Volatile private var onTracksAvailableCallback: (() -> Unit)? = null

    @Volatile private var onRefetchEmptyCallback: (() -> Unit)? = null

    /**
     * Attaches this manager to [queue] and optionally triggers the initial autoplay-track fetch.
     *
     * When [deferInitialFetch] is `true`, the initial upstream fetch is postponed until
     * [ensureInitialFetchTriggered] is called (e.g. when the first active audience joins),
     * preventing idle servers from calling upstream APIs on startup.
     *
     * [sources] is captured as a snapshot at call time so that newly registered sources
     * added after initialization are not included in subsequent refreshes.  Re-initialize
     * if you need to pick up new sources.
     *
     * No-op (no supplier set, no fetch) when [AutoplayConfig.enabled] is false.
     */
    fun initialize(
        queue: TrackQueue,
        sources: List<MusicSource>,
        onTracksAvailable: (() -> Unit)? = null,
    ) {
        initialize(
            queue = queue,
            sources = sources,
            onTracksAvailable = onTracksAvailable,
            onRefetchEmpty = null,
        )
    }

    internal fun initialize(
        queue: TrackQueue,
        sources: List<MusicSource>,
        onTracksAvailable: (() -> Unit)? = null,
        onRefetchEmpty: (() -> Unit)? = null,
    ) {
        if (closed) return
        if (!config.enabled) {
            queue.autoplaySupplier = null
            queue.nextAutoplayRetryDelayMs = null
            onTracksAvailableCallback = null
            onRefetchEmptyCallback = null
            configuredSources = emptyList()
            initialFetchTriggered = false
            logger.debug("AutoplayManager: disabled by config.")
            return
        }

        val snapshot = sources.toList()
        configuredSources = snapshot
        initialFetchTriggered = false
        onTracksAvailableCallback = onTracksAvailable
        onRefetchEmptyCallback = onRefetchEmpty
        queue.autoplaySupplier = { nextAutoplayTrack(snapshot) }
        queue.nextAutoplayRetryDelayMs = { nextRetryDelayMs() }
        if (!deferInitialFetch) {
            ensureInitialFetchTriggered()
        }
        logger.debug("AutoplayManager: initialized with {} source(s) (deferred={}).", snapshot.size, deferInitialFetch)
    }

    /**
     * Triggers the initial autoplay fetch once an active audience is present.
     * No-op if autoplay is disabled, closed, or the initial fetch has already been started.
     */
    fun ensureInitialFetchTriggered() {
        if (closed || !config.enabled) return
        val sources = configuredSources
        if (sources.isEmpty() || !hasAnyAvailableSource(sources)) return
        synchronized(deck) {
            if (initialFetchTriggered) return
            initialFetchTriggered = true
        }
        triggerRefetch(sources, bypassThrottle = true)
    }

    fun close() {
        closed = true
        onTracksAvailableCallback = null
        onRefetchEmptyCallback = null
        configuredSources = emptyList()
        initialFetchTriggered = false
        synchronized(deck) {
            deck.clear()
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /**
     * Called by [TrackQueue] (server thread) every time the user queue is empty.
     * Returns the next autoplay track, or null if the deck is currently empty (fetching) or
     * every remaining track belongs to a rate-limited source.
     */
    private fun nextAutoplayTrack(sources: List<MusicSource>): TrackInfo? {
        if (closed) return null
        synchronized(deck) {
            if (deck.isEmpty()) {
                if (hasAnyAvailableSource(sources)) {
                    initialFetchTriggered = true
                    triggerRefetch(sources)
                }
                return null
            }

            // Skip tracks whose source is currently in rate-limit cooldown without dropping them
            // or hammering refetches while all sources are cooled down.
            var selected: TrackInfo? = null
            val initialSize = deck.size
            for (i in 0 until initialSize) {
                val candidate = deck.removeFirst()
                val sourceId = candidate.sourceId
                if (sourceId == null || !upstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) {
                    selected = candidate
                    break
                }
                deck.addLast(candidate)
            }

            if (selected == null) {
                // Every track in the deck belongs to a cooled-down source; only refetch if another
                // non-cooled-down autoplay-capable source is available to supply fallback tracks.
                val deckSourceIds = deck.mapNotNullTo(HashSet()) { it.sourceId }
                val hasOtherAvailableSource = sources.any { source ->
                    source.supportsAutoplay &&
                        source.id !in deckSourceIds &&
                        !upstreamGuard.isOpen(source.id, SourceOperationBucket.PLAYBACK)
                }
                if (hasOtherAvailableSource) {
                    triggerRefetch(sources)
                }
                return null
            }

            // Pre-emptively start refresh when the deck runs low (< 3 remaining).
            if (deck.size < 3 && hasAnyAvailableSource(sources)) {
                triggerRefetch(sources)
            }
            return selected
        }
    }

    /**
     * Triggers an immediate refetch when a live plugin config change fixes or enables an autoplay
     * source while the deck is empty (resetting any prior empty-refetch backoff).
     */
    internal fun onSourceConfigChanged() {
        if (closed || !config.enabled) return
        val sources = configuredSources
        if (sources.isEmpty() || !hasAnyAvailableSource(sources)) return
        val shouldFetch = synchronized(deck) {
            if (deck.isNotEmpty()) {
                false
            } else {
                initialFetchTriggered = true
                true
            }
        }
        if (!shouldFetch) return
        consecutiveEmptyRefetches = 0
        lastRefetchCompletedAtNanos = 0L
        triggerRefetch(sources, bypassThrottle = true)
    }

    /**
     * Returns the shortest delay in milliseconds until autoplay can attempt recovery (either when
     * the shortest playback circuit-breaker cooldown expires or when the empty-refetch throttle
     * elapses), or `null` when autoplay is disabled, refetching, has no autoplay-capable sources,
     * or has no bounded backoff to wait on.
     */
    internal fun nextRetryDelayMs(nowNanos: Long = nanoClock()): Long? {
        if (closed || !config.enabled || refetchInProgress.get()) return null
        val autoplaySources = configuredSources.filter { it.supportsAutoplay }
        if (autoplaySources.isEmpty()) return null

        val hasNonCooledDeckTrack = synchronized(deck) {
            deck.any { track ->
                val sid = track.sourceId
                sid == null || !upstreamGuard.isOpen(sid, SourceOperationBucket.PLAYBACK, nowNanos)
            }
        }
        if (hasNonCooledDeckTrack) return null

        val cooledSourceIds = autoplaySources
            .map { it.id }
            .filter { upstreamGuard.isOpen(it, SourceOperationBucket.PLAYBACK, nowNanos) }
        val minCooldownMs = upstreamGuard.minRemainingCooldownMs(
            sourceIds = cooledSourceIds,
            bucket = SourceOperationBucket.PLAYBACK,
            nowNanos = nowNanos,
        )

        val anyAvailableSource = autoplaySources.any { source ->
            !upstreamGuard.isOpen(source.id, SourceOperationBucket.PLAYBACK, nowNanos)
        }
        if (!anyAvailableSource) {
            return minCooldownMs
        }

        val throttleRemainingMs = remainingRefetchThrottleMs(nowNanos)
        return when {
            throttleRemainingMs != null && minCooldownMs != null -> minOf(throttleRemainingMs, minCooldownMs)
            throttleRemainingMs != null -> throttleRemainingMs
            else -> minCooldownMs
        }
    }

    private fun hasAnyAvailableSource(sources: List<MusicSource>): Boolean =
        sources.any { source ->
            source.supportsAutoplay && !upstreamGuard.isOpen(source.id, SourceOperationBucket.PLAYBACK)
        }

    private fun triggerRefetch(sources: List<MusicSource>, bypassThrottle: Boolean = false) {
        if (closed) return
        if (!hasAnyAvailableSource(sources)) return
        if (!bypassThrottle && isRefetchThrottled()) return
        if (!refetchInProgress.compareAndSet(false, true)) return
        try {
            val job = scope.launch(Dispatchers.IO) { refetch(sources) }
            if (job.isCancelled) {
                refetchInProgress.set(false)
            }
        } catch (t: Throwable) {
            refetchInProgress.set(false)
            throw t
        }
    }

    /** Fetches autoplay tracks from all [sources], shuffles them, and replaces the deck. */
    private suspend fun refetch(sources: List<MusicSource>) {
        if (closed) {
            refetchInProgress.set(false)
            return
        }
        var collectedAny = false
        try {
            val maxPerSource = config.maxTracksPerSource
            val collected = mutableListOf<TrackInfo>()
            for (source in sources) {
                if (!source.supportsAutoplay) continue
                if (upstreamGuard.isOpen(source.id, SourceOperationBucket.PLAYBACK)) {
                    logger.debug(
                        "AutoplayManager: skipping source '{}' during refetch because playback circuit breaker is open.",
                        source.id,
                    )
                    continue
                }
                val tracks = try {
                    val fetched = source.getAutoplayTracks()
                    if (fetched.isNotEmpty()) {
                        upstreamGuard.recordSuccess(source.id, SourceOperationBucket.PLAYBACK)
                    }
                    fetched
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (SourceUpstreamGuard.isRateLimitFailure(e)) {
                        upstreamGuard.recordRateLimit(
                            sourceId = source.id,
                            bucket = SourceOperationBucket.PLAYBACK,
                            operation = "getAutoplayTracks",
                            reason = SourceUpstreamGuard.describeFailure(e),
                        )
                    } else if (UserFacingErrors.isExpected(e)) {
                        logger.warn(
                            "AutoplayManager: source '{}' failed during getAutoplayTracks(): {}",
                            source.id,
                            SourceUpstreamGuard.describeFailure(e),
                        )
                    } else {
                        logger.warn(
                            "AutoplayManager: source '{}' threw during getAutoplayTracks(): {}",
                            source.id,
                            e.message,
                            e,
                        )
                    }
                    emptyList()
                }
                collected += tracks
                    .take(maxPerSource)
                    .filter { ContentFilterRuntime.trackFilterVerdict(it) is FilterVerdict.Allow }
            }

            if (collected.isEmpty()) {
                consecutiveEmptyRefetches = (consecutiveEmptyRefetches + 1).coerceAtMost(8)
                logger.warn("AutoplayManager: no autoplay tracks from any source; autoplay will be silent.")
            } else {
                consecutiveEmptyRefetches = 0
                collectedAny = true
                collected.shuffle()
                logger.info(
                    "AutoplayManager: refreshed deck with {} track(s) from {} source(s).",
                    collected.size, sources.size,
                )
            }

            synchronized(deck) {
                if (!closed && collected.isNotEmpty()) {
                    deck.clear()
                    deck.addAll(collected)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            consecutiveEmptyRefetches = (consecutiveEmptyRefetches + 1).coerceAtMost(8)
            logger.error("AutoplayManager: refetch failed: {}", e.message, e)
        } finally {
            lastRefetchCompletedAtNanos = nanoClock()
            refetchInProgress.set(false)
        }
        if (closed) return
        if (collectedAny) {
            onTracksAvailableCallback?.invoke()
        } else {
            onRefetchEmptyCallback?.invoke()
        }
    }

    private fun effectiveRefetchIntervalMs(): Long =
        if (consecutiveEmptyRefetches > 0) {
            val shift = (consecutiveEmptyRefetches - 1).coerceIn(0, 4)
            val base = minimumRefetchIntervalMs.coerceAtLeast(0L)
            val max = maxOf(base, DEFAULT_MAX_EMPTY_REFETCH_INTERVAL_MS)
            (base * (1L shl shift)).coerceAtMost(max)
        } else {
            minimumRefetchIntervalMs.coerceAtLeast(0L)
        }

    private fun remainingRefetchThrottleMs(nowNanos: Long): Long? {
        val lastCompleted = lastRefetchCompletedAtNanos
        if (lastCompleted == 0L) return null
        val intervalMs = effectiveRefetchIntervalMs()
        if (intervalMs <= 0L) return null
        val elapsedNanos = (nowNanos - lastCompleted).coerceAtLeast(0L)
        val remainingNanos = intervalMs * 1_000_000L - elapsedNanos
        return if (remainingNanos > 0L) (remainingNanos + 999_999L) / 1_000_000L else null
    }

    private fun isRefetchThrottled(nowNanos: Long = nanoClock()): Boolean {
        val lastCompleted = lastRefetchCompletedAtNanos
        if (lastCompleted == 0L) return false
        return nowNanos - lastCompleted < effectiveRefetchIntervalMs() * 1_000_000L
    }

    private companion object {
        const val DEFAULT_MINIMUM_REFETCH_INTERVAL_MS = 30_000L
        const val DEFAULT_MAX_EMPTY_REFETCH_INTERVAL_MS = 300_000L
    }
}
