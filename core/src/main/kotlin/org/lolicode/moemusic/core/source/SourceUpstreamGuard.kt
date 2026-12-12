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
 * Opens immediately on an upstream rate-limit rejection with a short base cooldown
 * ([DEFAULT_BASE_COOLDOWN_MS] = 15s) and doubles on failed half-open probes up to
 * [DEFAULT_MAX_COOLDOWN_MS] (5m). Platform-specific single retries (for example sporadic
 * anti-bot glitches) belong inside each source plugin, not in core.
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
     * doubles the backoff duration up to [maxCooldownMs]. Prolonged idle periods beyond
     * [maxCooldownMs] after cooldown expiry reset the streak back to 1.
     */
    fun recordRateLimit(
        sourceId: String,
        bucket: SourceOperationBucket,
        operation: String = "unknown",
        reason: String? = null,
        nowNanos: Long = clockNanos(),
    ): Long {
        val key = BreakerKey(sourceId, bucket)
        val staleHalfOpenNanos = maxCooldownMs.coerceAtLeast(baseCooldownMs.coerceAtLeast(0L)) * 1_000_000L
        val normalizedReason = reason?.trim()?.takeIf { it.isNotEmpty() }
            ?: "no diagnostic detail provided by source"

        var appliedCooldownMs = 0L
        var newlyTripped = false
        var newConsecutive = 0

        breakers.compute(key) { _, existing ->
            if (existing != null && existing.openUntilNanos - nowNanos > 0L) {
                appliedCooldownMs = ((existing.openUntilNanos - nowNanos) + 999_999L) / 1_000_000L
                newConsecutive = existing.consecutiveRateLimits
                return@compute existing
            }
            val nextConsecutive = if (
                existing != null &&
                (nowNanos - existing.openUntilNanos) in 0L..staleHalfOpenNanos
            ) {
                existing.consecutiveRateLimits + 1
            } else {
                1
            }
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
                "Upstream rate-limit circuit breaker opened: source='{}' bucket={} op={} streak={} cooldownMs={} reason={}",
                sourceId,
                bucket,
                operation,
                newConsecutive,
                appliedCooldownMs,
                normalizedReason,
            )
        } else {
            logger.debug(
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
        internal const val COOLDOWN_ERROR_KEY: String = "error.moemusic.source.cooldown"
        internal const val DEFAULT_BASE_COOLDOWN_MS: Long = 15_000L
        internal const val DEFAULT_MAX_COOLDOWN_MS: Long = 300_000L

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
         * Builds an operator-facing diagnostic summary from [error], omitting redundant outer
         * localization-key messages when a deeper `cause` is present (or for generic
         * [SourceRateLimitException]) while preserving standalone [UserFacingException] messages
         * such as VIP / unavailable track reasons.
         */
        fun describeFailure(error: Throwable, context: String? = null): String {
            val details = mutableListOf<String>()
            val seen = HashSet<Throwable>()
            var current: Throwable? = error
            while (current != null && seen.add(current)) {
                val rawMessage = current.message?.trim().orEmpty()
                val isRedundantKeyOnly = current is UserFacingException &&
                    rawMessage == current.userMessage.debugString() &&
                    (current is SourceRateLimitException || current.cause != null)
                when {
                    rawMessage.isNotEmpty() && !isRedundantKeyOnly ->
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
