package org.lolicode.moemusic.core.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.UserFacingException
import org.lolicode.moemusic.api.debugString
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

internal enum class SourceOperationBucket {
    SEARCH,
    PLAYBACK,
}

/**
 * Reactive per-(source, operation bucket) circuit breaker for upstream rate limits.
 *
 * Keeps search and playback/metadata failures isolated so a search rate-limit (for example
 * Bilibili `-412` captcha triggers on search) cools down searches for that source without
 * interrupting active playback or autoplay from the same source.
 *
 * Requires [tripThreshold] consecutive rate-limit hits within [strikeWindowMs] before opening
 * the breaker from a healthy state, reducing false-positive interruptions (such as sporadic
 * anti-bot glitches) on single-source servers. Once open, failed half-open probes after cooldown
 * expiry immediately re-open with exponential backoff up to [maxCooldownMs].
 */
internal class SourceUpstreamGuard(
    @Volatile
    internal var clockNanos: () -> Long = System::nanoTime,
    @Volatile
    internal var baseCooldownMs: Long = DEFAULT_BASE_COOLDOWN_MS,
    @Volatile
    internal var maxCooldownMs: Long = DEFAULT_MAX_COOLDOWN_MS,
    @Volatile
    internal var tripThreshold: Int = DEFAULT_TRIP_THRESHOLD,
    @Volatile
    internal var strikeWindowMs: Long = DEFAULT_STRIKE_WINDOW_MS,
) {
    private val logger = LoggerFactory.getLogger(SourceUpstreamGuard::class.java)

    private data class BreakerKey(
        val sourceId: String,
        val bucket: SourceOperationBucket,
    )

    private data class BreakerState(
        val strikesInWindow: Int,
        val lastStrikeNanos: Long,
        val openStreak: Int,
        val openUntilNanos: Long,
        val lastReason: String?,
    )

    private enum class RecordOutcome {
        GRACE_STRIKE,
        OPENED,
        ALREADY_OPEN,
    }

    private val breakers = ConcurrentHashMap<BreakerKey, BreakerState>()

    fun isOpen(
        sourceId: String,
        bucket: SourceOperationBucket,
        nowNanos: Long = clockNanos(),
    ): Boolean {
        val state = breakers[BreakerKey(sourceId, bucket)] ?: return false
        return state.openStreak > 0 && state.openUntilNanos - nowNanos > 0L
    }

    fun remainingCooldownMs(
        sourceId: String,
        bucket: SourceOperationBucket,
        nowNanos: Long = clockNanos(),
    ): Long {
        val state = breakers[BreakerKey(sourceId, bucket)] ?: return 0L
        if (state.openStreak <= 0) return 0L
        val remainingNanos = state.openUntilNanos - nowNanos
        return if (remainingNanos > 0L) (remainingNanos + 999_999L) / 1_000_000L else 0L
    }

    /**
     * Returns the smallest positive cooldown remaining among [sourceIds] in [bucket], or `null`
     * when none of them is currently open.
     */
    fun minRemainingCooldownMs(
        sourceIds: Iterable<String>,
        bucket: SourceOperationBucket,
        nowNanos: Long = clockNanos(),
    ): Long? {
        var minMs: Long? = null
        for (sourceId in sourceIds) {
            val remaining = remainingCooldownMs(sourceId, bucket, nowNanos)
            if (remaining > 0L && (minMs == null || remaining < minMs)) {
                minMs = remaining
            }
        }
        return minMs
    }

    /**
     * Records an upstream rate-limit rejection for [sourceId] in [bucket].
     *
     * From a healthy state, the first `tripThreshold - 1` hits inside [strikeWindowMs] are
     * recorded as grace strikes without opening the breaker (returning `0L`). Once [tripThreshold]
     * hits accumulate within the window, the breaker opens for [baseCooldownMs].
     *
     * Concurrent in-flight failures arriving while the breaker is already open do not
     * escalate the backoff count; only a failed half-open probe after cooldown expiry
     * doubles the backoff duration up to [maxCooldownMs].
     */
    fun recordRateLimit(
        sourceId: String,
        bucket: SourceOperationBucket,
        operation: String = "unknown",
        reason: String? = null,
        nowNanos: Long = clockNanos(),
    ): Long {
        val key = BreakerKey(sourceId, bucket)
        val effectiveThreshold = tripThreshold.coerceAtLeast(1)
        val windowMs = strikeWindowMs.coerceAtLeast(0L)
        val strikeWindowNanos = windowMs * 1_000_000L
        val staleHalfOpenNanos = maxOf(maxCooldownMs.coerceAtLeast(0L), windowMs) * 1_000_000L
        val normalizedReason = reason?.trim()?.takeIf { it.isNotEmpty() }
            ?: "no diagnostic detail provided by source"

        var appliedCooldownMs = 0L
        var outcome = RecordOutcome.GRACE_STRIKE
        var newStreak = 0
        var newStrikes = 0

        breakers.compute(key) { _, existing ->
            if (existing != null && existing.openStreak > 0 && existing.openUntilNanos - nowNanos > 0L) {
                appliedCooldownMs = ((existing.openUntilNanos - nowNanos) + 999_999L) / 1_000_000L
                newStreak = existing.openStreak
                newStrikes = existing.strikesInWindow
                outcome = RecordOutcome.ALREADY_OPEN
                return@compute existing.copy(lastReason = normalizedReason)
            }

            if (existing != null && existing.openStreak > 0) {
                val elapsedSinceExpiryNanos = nowNanos - existing.openUntilNanos
                if (elapsedSinceExpiryNanos in 0L..staleHalfOpenNanos) {
                    val nextStreak = existing.openStreak + 1
                    val cooldownMs = computeBackoffMs(nextStreak)
                    appliedCooldownMs = cooldownMs
                    newStreak = nextStreak
                    newStrikes = effectiveThreshold
                    outcome = RecordOutcome.OPENED
                    return@compute BreakerState(
                        strikesInWindow = effectiveThreshold,
                        lastStrikeNanos = nowNanos,
                        openStreak = nextStreak,
                        openUntilNanos = nowNanos + cooldownMs * 1_000_000L,
                        lastReason = normalizedReason,
                    )
                }
            }

            val priorStrikes = if (
                existing != null &&
                existing.openStreak == 0 &&
                (nowNanos - existing.lastStrikeNanos) in 0L..strikeWindowNanos
            ) {
                existing.strikesInWindow
            } else {
                0
            }
            val nextStrikes = priorStrikes + 1
            newStrikes = nextStrikes
            if (nextStrikes >= effectiveThreshold) {
                val cooldownMs = computeBackoffMs(1)
                appliedCooldownMs = cooldownMs
                newStreak = 1
                outcome = RecordOutcome.OPENED
                BreakerState(
                    strikesInWindow = nextStrikes,
                    lastStrikeNanos = nowNanos,
                    openStreak = 1,
                    openUntilNanos = nowNanos + cooldownMs * 1_000_000L,
                    lastReason = normalizedReason,
                )
            } else {
                appliedCooldownMs = 0L
                newStreak = 0
                outcome = RecordOutcome.GRACE_STRIKE
                BreakerState(
                    strikesInWindow = nextStrikes,
                    lastStrikeNanos = nowNanos,
                    openStreak = 0,
                    openUntilNanos = 0L,
                    lastReason = normalizedReason,
                )
            }
        }

        when (outcome) {
            RecordOutcome.OPENED -> logger.warn(
                "Upstream rate-limit circuit breaker opened: source='{}' bucket={} op={} streak={} cooldownMs={} reason={}",
                sourceId,
                bucket,
                operation,
                newStreak,
                appliedCooldownMs,
                normalizedReason,
            )

            RecordOutcome.GRACE_STRIKE -> logger.warn(
                "Upstream rate-limit hit (grace strike {}/{}, breaker still closed): source='{}' bucket={} op={} windowMs={} reason={}",
                newStrikes,
                effectiveThreshold,
                sourceId,
                bucket,
                operation,
                windowMs,
                normalizedReason,
            )

            RecordOutcome.ALREADY_OPEN -> logger.debug(
                "Upstream rate-limit hit while circuit breaker already open: source='{}' bucket={} op={} remainingMs={} reason={}",
                sourceId,
                bucket,
                operation,
                appliedCooldownMs,
                normalizedReason,
            )
        }
        return appliedCooldownMs
    }

    fun recordSuccess(sourceId: String, bucket: SourceOperationBucket) {
        val removed = breakers.remove(BreakerKey(sourceId, bucket))
        if (removed != null) {
            if (removed.openStreak > 0) {
                logger.info(
                    "Upstream rate-limit circuit breaker closed after probe success: source='{}' bucket={}",
                    sourceId,
                    bucket,
                )
            } else {
                logger.debug(
                    "Upstream rate-limit grace strike cleared after success: source='{}' bucket={} previousStrikes={}",
                    sourceId,
                    bucket,
                    removed.strikesInWindow,
                )
            }
        }
    }

    fun clearSource(sourceId: String) {
        for (bucket in SourceOperationBucket.entries) {
            breakers.remove(BreakerKey(sourceId, bucket))
        }
    }

    fun clear() {
        breakers.clear()
    }

    internal fun resetForTests() {
        breakers.clear()
        clockNanos = System::nanoTime
        baseCooldownMs = DEFAULT_BASE_COOLDOWN_MS
        maxCooldownMs = DEFAULT_MAX_COOLDOWN_MS
        tripThreshold = DEFAULT_TRIP_THRESHOLD
        strikeWindowMs = DEFAULT_STRIKE_WINDOW_MS
    }

    private fun computeBackoffMs(consecutive: Int): Long {
        val base = baseCooldownMs.coerceAtLeast(0L)
        val max = maxCooldownMs.coerceAtLeast(base)
        if (base == 0L) return 0L
        val shift = (consecutive - 1).coerceIn(0, 20)
        val factor = 1L shl shift
        val scaled = if (base > Long.MAX_VALUE / factor) Long.MAX_VALUE else base * factor
        return scaled.coerceAtMost(max)
    }

    companion object {
        internal const val RATE_LIMIT_ERROR_KEY: String = "error.moemusic.source.rate_limit"
        internal const val COOLDOWN_ERROR_KEY: String = "error.moemusic.source.cooldown"
        internal const val DEFAULT_BASE_COOLDOWN_MS: Long = 15_000L
        internal const val DEFAULT_MAX_COOLDOWN_MS: Long = 300_000L
        internal const val DEFAULT_TRIP_THRESHOLD: Int = 2
        internal const val DEFAULT_STRIKE_WINDOW_MS: Long = 30_000L

        internal val shared: SourceUpstreamGuard = SourceUpstreamGuard()

        internal var clockNanos: () -> Long
            get() = shared.clockNanos
            set(value) {
                shared.clockNanos = value
            }

        internal var baseCooldownMs: Long
            get() = shared.baseCooldownMs
            set(value) {
                shared.baseCooldownMs = value
            }

        internal var maxCooldownMs: Long
            get() = shared.maxCooldownMs
            set(value) {
                shared.maxCooldownMs = value
            }

        internal var tripThreshold: Int
            get() = shared.tripThreshold
            set(value) {
                shared.tripThreshold = value
            }

        internal var strikeWindowMs: Long
            get() = shared.strikeWindowMs
            set(value) {
                shared.strikeWindowMs = value
            }

        fun rateLimitMessage(): LocalizedText = LocalizedText.key(RATE_LIMIT_ERROR_KEY)

        fun cooldownSeconds(remainingMs: Long): Long =
            ((remainingMs.coerceAtLeast(1L) + 999L) / 1_000L).coerceAtLeast(1L)

        fun cooldownMessage(remainingMs: Long): LocalizedText =
            LocalizedText.key(COOLDOWN_ERROR_KEY, cooldownSeconds(remainingMs))

        fun isRateLimitFailure(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any { it is SourceRateLimitException }

        fun isRateLimitMessage(message: LocalizedText?): Boolean =
            message is LocalizedText.Key && message.key == RATE_LIMIT_ERROR_KEY

        fun isCooldownMessage(message: LocalizedText?): Boolean =
            message is LocalizedText.Key && message.key == COOLDOWN_ERROR_KEY

        fun isRateLimitOrCooldownMessage(message: LocalizedText?): Boolean =
            isRateLimitMessage(message) || isCooldownMessage(message)

        /**
         * Builds an operator-facing diagnostic summary from [error], filtering out redundant
         * localization-key-only messages from [UserFacingException] so server logs highlight the
         * actual upstream HTTP status, API business code, or root cause.
         */
        fun describeFailure(error: Throwable, context: String? = null): String {
            val details = mutableListOf<String>()
            val seen = HashSet<Throwable>()
            var current: Throwable? = error
            while (current != null && seen.add(current)) {
                val rawMessage = current.message?.trim().orEmpty()
                val isOpaqueKeyOnly = current is UserFacingException && rawMessage == current.userMessage.debugString()
                when {
                    rawMessage.isNotEmpty() && !isOpaqueKeyOnly ->
                        details += "${current.javaClass.simpleName}: $rawMessage"

                    current !is UserFacingException ->
                        details += current.javaClass.simpleName
                }
                current = current.cause
            }
            if (details.isEmpty()) {
                details += "${error.javaClass.simpleName} (no upstream cause/detail attached by source plugin)"
            }
            return if (!context.isNullOrBlank()) {
                "$context | ${details.joinToString(" <- ")}"
            } else {
                details.joinToString(" <- ")
            }
        }

        fun isOpen(
            sourceId: String,
            bucket: SourceOperationBucket,
            nowNanos: Long = shared.clockNanos(),
        ): Boolean = shared.isOpen(sourceId, bucket, nowNanos)

        fun remainingCooldownMs(
            sourceId: String,
            bucket: SourceOperationBucket,
            nowNanos: Long = shared.clockNanos(),
        ): Long = shared.remainingCooldownMs(sourceId, bucket, nowNanos)

        fun minRemainingCooldownMs(
            sourceIds: Iterable<String>,
            bucket: SourceOperationBucket,
            nowNanos: Long = shared.clockNanos(),
        ): Long? = shared.minRemainingCooldownMs(sourceIds, bucket, nowNanos)

        fun recordRateLimit(
            sourceId: String,
            bucket: SourceOperationBucket,
            operation: String = "unknown",
            reason: String? = null,
            nowNanos: Long = shared.clockNanos(),
        ): Long = shared.recordRateLimit(sourceId, bucket, operation, reason, nowNanos)

        fun recordSuccess(sourceId: String, bucket: SourceOperationBucket) =
            shared.recordSuccess(sourceId, bucket)

        fun clearSource(sourceId: String) = shared.clearSource(sourceId)

        fun clear() = shared.clear()

        internal fun resetForTests() = shared.resetForTests()
    }
}

/**
 * Coalesces concurrent identical suspending calls keyed by [K] into a single in-flight execution.
 */
internal class Singleflight<K : Any, V> {
    private val inFlight = ConcurrentHashMap<K, CompletableDeferred<V>>()

    suspend fun execute(key: K, block: suspend () -> V): V {
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                return try {
                    existing.await()
                } catch (e: CancellationException) {
                    if (currentCoroutineContext().isActive) {
                        // The leader coroutine was cancelled, not this caller; retry and take over.
                        continue
                    }
                    throw e
                }
            }
            val created = CompletableDeferred<V>()
            if (inFlight.putIfAbsent(key, created) != null) continue
            return try {
                val value = block()
                created.complete(value)
                value
            } catch (t: Throwable) {
                // Remove before failing so cancelled-leader followers immediately create a fresh flight
                // instead of spinning on the already-cancelled deferred.
                inFlight.remove(key, created)
                created.completeExceptionally(t)
                throw t
            } finally {
                inFlight.remove(key, created)
            }
        }
    }

    fun clear() {
        inFlight.clear()
    }
}
