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
        if (closed) return
        if (!config.enabled) {
            queue.autoplaySupplier = null
            queue.hasAvailableAutoplaySource = null
            onTracksAvailableCallback = null
            configuredSources = emptyList()
            initialFetchTriggered = false
            logger.debug("AutoplayManager: disabled by config.")
            return
        }

        val snapshot = sources.toList()
        configuredSources = snapshot
        initialFetchTriggered = false
        onTracksAvailableCallback = onTracksAvailable
        queue.autoplaySupplier = { nextAutoplayTrack(snapshot) }
        queue.hasAvailableAutoplaySource = { hasAvailableAutoplaySource() }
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
                if (sourceId == null || !SourceUpstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) {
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
                        !SourceUpstreamGuard.isOpen(source.id, SourceOperationBucket.PLAYBACK)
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

    internal fun hasAvailableAutoplaySource(): Boolean {
        if (closed || !config.enabled) return false
        return hasAnyAvailableSource(configuredSources)
    }

    private fun hasAnyAvailableSource(sources: List<MusicSource>): Boolean =
        sources.any { source ->
            source.supportsAutoplay && !SourceUpstreamGuard.isOpen(source.id, SourceOperationBucket.PLAYBACK)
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
                if (SourceUpstreamGuard.isOpen(source.id, SourceOperationBucket.PLAYBACK)) {
                    logger.debug(
                        "AutoplayManager: skipping source '{}' during refetch because playback circuit breaker is open.",
                        source.id,
                    )
                    continue
                }
                val tracks = try {
                    val fetched = source.getAutoplayTracks()
                    if (fetched.isNotEmpty()) {
                        SourceUpstreamGuard.recordSuccess(source.id, SourceOperationBucket.PLAYBACK)
                    }
                    fetched
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (SourceUpstreamGuard.isRateLimitFailure(e)) {
                        SourceUpstreamGuard.recordRateLimit(source.id, SourceOperationBucket.PLAYBACK)
                    }
                    logger.warn(
                        "AutoplayManager: source '{}' threw during getAutoplayTracks(): {}",
                        source.id, e.message,
                    )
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
            lastRefetchCompletedAtNanos = System.nanoTime()
            refetchInProgress.set(false)
        }
        if (collectedAny && !closed) {
            onTracksAvailableCallback?.invoke()
        }
    }

    private fun isRefetchThrottled(nowNanos: Long = System.nanoTime()): Boolean {
        val lastCompleted = lastRefetchCompletedAtNanos
        if (lastCompleted == 0L) return false
        val effectiveIntervalMs = if (consecutiveEmptyRefetches > 0) {
            val shift = (consecutiveEmptyRefetches - 1).coerceIn(0, 4)
            val base = minimumRefetchIntervalMs.coerceAtLeast(0L)
            val max = maxOf(base, DEFAULT_MAX_EMPTY_REFETCH_INTERVAL_MS)
            (base * (1L shl shift)).coerceAtMost(max)
        } else {
            minimumRefetchIntervalMs
        }
        return nowNanos - lastCompleted < effectiveIntervalMs * 1_000_000L
    }

    private companion object {
        const val DEFAULT_MINIMUM_REFETCH_INTERVAL_MS = 30_000L
        const val DEFAULT_MAX_EMPTY_REFETCH_INTERVAL_MS = 300_000L
    }
}
