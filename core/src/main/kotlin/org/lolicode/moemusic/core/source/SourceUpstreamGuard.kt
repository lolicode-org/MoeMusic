package org.lolicode.moemusic.core.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.SourceRateLimitException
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
 */
internal class SourceUpstreamGuard(
    @Volatile
    internal var clockNanos: () -> Long = System::nanoTime,
    @Volatile
    internal var baseCooldownMs: Long = DEFAULT_BASE_COOLDOWN_MS,
    @Volatile
    internal var maxCooldownMs: Long = DEFAULT_MAX_COOLDOWN_MS,
) {
    private val logger = LoggerFactory.getLogger(SourceUpstreamGuard::class.java)

    private data class BreakerKey(
        val sourceId: String,
        val bucket: SourceOperationBucket,
    )

    private data class BreakerState(
        val consecutiveRateLimits: Int,
        val openUntilNanos: Long,
    )

    private val breakers = ConcurrentHashMap<BreakerKey, BreakerState>()

    fun isOpen(
        sourceId: String,
        bucket: SourceOperationBucket,
        nowNanos: Long = clockNanos(),
    ): Boolean {
        val state = breakers[BreakerKey(sourceId, bucket)] ?: return false
        return state.openUntilNanos - nowNanos > 0L
    }

    fun remainingCooldownMs(
        sourceId: String,
        bucket: SourceOperationBucket,
        nowNanos: Long = clockNanos(),
    ): Long {
        val state = breakers[BreakerKey(sourceId, bucket)] ?: return 0L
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
     * Concurrent in-flight failures arriving while the breaker is already open do not
     * escalate the backoff count; only a failed half-open probe after cooldown expiry
     * doubles the backoff duration up to [maxCooldownMs].
     */
    fun recordRateLimit(
        sourceId: String,
        bucket: SourceOperationBucket,
        nowNanos: Long = clockNanos(),
    ): Long {
        val key = BreakerKey(sourceId, bucket)
        var appliedCooldownMs = 0L
        var newlyTripped = false
        var newConsecutive = 0

        breakers.compute(key) { _, existing ->
            if (existing != null && existing.openUntilNanos - nowNanos > 0L) {
                appliedCooldownMs = ((existing.openUntilNanos - nowNanos) + 999_999L) / 1_000_000L
                newConsecutive = existing.consecutiveRateLimits
                return@compute existing
            }
            val nextConsecutive = (existing?.consecutiveRateLimits ?: 0) + 1
            val cooldownMs = computeBackoffMs(nextConsecutive)
            appliedCooldownMs = cooldownMs
            newConsecutive = nextConsecutive
            newlyTripped = true
            BreakerState(
                consecutiveRateLimits = nextConsecutive,
                openUntilNanos = nowNanos + cooldownMs * 1_000_000L,
            )
        }

        if (newlyTripped) {
            logger.warn(
                "Upstream rate-limit circuit breaker opened: source='{}' bucket={} streak={} cooldownMs={}",
                sourceId,
                bucket,
                newConsecutive,
                appliedCooldownMs,
            )
        }
        return appliedCooldownMs
    }

    fun recordSuccess(sourceId: String, bucket: SourceOperationBucket) {
        val removed = breakers.remove(BreakerKey(sourceId, bucket))
        if (removed != null) {
            logger.info(
                "Upstream rate-limit circuit breaker closed after probe success: source='{}' bucket={}",
                sourceId,
                bucket,
            )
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
        internal const val DEFAULT_BASE_COOLDOWN_MS: Long = 60_000L
        internal const val DEFAULT_MAX_COOLDOWN_MS: Long = 600_000L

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

        fun rateLimitMessage(): LocalizedText = LocalizedText.key(RATE_LIMIT_ERROR_KEY)

        fun isRateLimitFailure(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any { it is SourceRateLimitException }

        fun isRateLimitMessage(message: LocalizedText?): Boolean =
            message is LocalizedText.Key && message.key == RATE_LIMIT_ERROR_KEY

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
            nowNanos: Long = shared.clockNanos(),
        ): Long = shared.recordRateLimit(sourceId, bucket, nowNanos)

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
