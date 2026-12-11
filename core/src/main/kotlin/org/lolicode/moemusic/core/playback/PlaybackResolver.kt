package org.lolicode.moemusic.core.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.debugString
import org.lolicode.moemusic.api.model.PlaybackResolution
import org.lolicode.moemusic.api.model.PlaybackResource
import org.lolicode.moemusic.api.model.ResolvedTrackPatch
import org.lolicode.moemusic.api.model.TrackContext
import org.lolicode.moemusic.api.model.TrackInfo
import org.lolicode.moemusic.api.model.copy
import org.lolicode.moemusic.api.model.isAvailable
import org.lolicode.moemusic.api.model.mergePreservingRuntimeMetadata
import org.lolicode.moemusic.api.model.mergedWith
import org.lolicode.moemusic.api.model.unavailabilityMessage
import org.lolicode.moemusic.core.error.UserFacingErrors
import org.lolicode.moemusic.core.media.MediaPolicyProfiles
import org.lolicode.moemusic.core.media.MediaUrlAccessPolicy
import org.lolicode.moemusic.core.media.MediaUrlPolicy
import org.lolicode.moemusic.core.media.MediaUrlPolicyResult
import org.lolicode.moemusic.core.plugin.PluginManager
import org.lolicode.moemusic.core.source.Singleflight
import org.lolicode.moemusic.core.source.SourceOperationBucket
import org.lolicode.moemusic.core.source.SourceUpstreamGuard
import org.slf4j.LoggerFactory

internal sealed interface RefreshDeadline {
    data object None : RefreshDeadline
    data object NeverExpires : RefreshDeadline
    data class At(
        val notBeforeNanos: Long,
        val consecutiveFailures: Int = 0,
    ) : RefreshDeadline
}

internal data class ResolvedPlayback(
    val track: TrackInfo,
    val playback: PlaybackResource,
)

internal data class RefreshCandidate(
    val trackSessionId: Long,
    val context: TrackContext,
    val deadline: RefreshDeadline,
)

internal sealed interface RefreshApplyOutcome {
    data class Updated(
        val track: TrackInfo,
        val playback: PlaybackResource,
    ) : RefreshApplyOutcome

    data class Failed(
        val rateLimited: Boolean,
        val sourceId: String,
    ) : RefreshApplyOutcome
}

/**
 * Owns playback URL resolution, bounded TTL caching, singleflight coalescing, upstream
 * circuit-breaker integration, and serialized play-time URL refresh policy.
 *
 * Locking invariants:
 * - [cacheLock] is a leaf lock and must never invoke [TrackQueue] or [ServerPlaybackController] locks.
 * - [refreshMutex] may call back into controller `stateLock` via `readCandidate` / `onApplied`,
 *   but must NEVER trigger publication drains or acquire `publishLock` while held.
 */
internal class PlaybackResolver(
    private val upstreamGuard: SourceUpstreamGuard = SourceUpstreamGuard.shared,
    private val mediaPolicyProvider: () -> MediaUrlAccessPolicy = MediaPolicyProfiles::sharedMediaFirewall,
    @Volatile
    internal var playbackRefreshCooldownNanos: Long = DEFAULT_PLAYBACK_REFRESH_COOLDOWN_MS * 1_000_000L,
    @Volatile
    internal var playbackRefreshFailureBackoffNanos: Long = DEFAULT_PLAYBACK_REFRESH_FAILURE_BACKOFF_MS * 1_000_000L,
    @Volatile
    internal var playbackRefreshPreExpiryMarginMs: Long = DEFAULT_PRE_EXPIRY_MARGIN_MS,
    @Volatile
    internal var epochMillisClock: () -> Long = System::currentTimeMillis,
    @Volatile
    internal var nanoClock: () -> Long = System::nanoTime,
) {
    private val logger = LoggerFactory.getLogger(PlaybackResolver::class.java)

    private val refreshMutex = Mutex()
    private val resolveSingleflight = Singleflight<PlaybackCacheKey, UserResult<PlaybackResolution>>()
    private val cacheLock = Any()

    @Volatile
    private var cacheGeneration: Long = 0L

    private val resolutionCache =
        object : LinkedHashMap<PlaybackCacheKey, CachedPlaybackResolution>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<PlaybackCacheKey, CachedPlaybackResolution>?,
            ): Boolean = size > MAX_PLAYBACK_CACHE_ENTRIES
        }

    fun clearCache() {
        synchronized(cacheLock) {
            cacheGeneration += 1L
            resolutionCache.clear()
        }
        resolveSingleflight.clear()
    }

    /**
     * Checks whether [track] has a fresh cached [PlaybackResolution] without mutating upstream state.
     * Safe to invoke from [TrackQueue.nextTrackWhere] (lock order: `queueLock -> cacheLock`).
     */
    fun peekCached(track: TrackInfo): PlaybackResolution? {
        val sourceId = track.sourceId ?: return null
        val trackId = track.id.takeIf(String::isNotBlank) ?: return null
        return lookupCachedResolution(PlaybackCacheKey(sourceId, trackId))
    }

    fun canRefresh(ctx: TrackContext): Boolean =
        !ctx.playback.neverExpires && ctx.track.sourceId != null && ctx.track.id.isNotBlank()

    fun isBeforeRefreshDeadline(deadline: RefreshDeadline, nowNanos: Long = nanoClock()): Boolean = when (deadline) {
        RefreshDeadline.NeverExpires -> true
        RefreshDeadline.None -> false
        is RefreshDeadline.At -> deadline.notBeforeNanos - nowNanos > 0L
    }

    fun isRefreshDue(
        ctx: TrackContext,
        deadline: RefreshDeadline,
        nowNanos: Long = nanoClock(),
    ): Boolean {
        if (!canRefresh(ctx)) return false
        val sourceId = ctx.track.sourceId ?: return false
        if (upstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK, nowNanos)) return false
        return !isBeforeRefreshDeadline(deadline, nowNanos)
    }

    fun deadlineForFresh(
        playback: PlaybackResource,
        nowNanos: Long = nanoClock(),
        nowEpochMs: Long = epochMillisClock(),
    ): RefreshDeadline {
        if (playback.neverExpires) {
            return RefreshDeadline.NeverExpires
        }
        val notBeforeNanos = when (val expiresAtEpochMs = playback.expiresAtEpochMs) {
            null -> addClampedDeltaNanos(nowNanos, playbackRefreshCooldownNanos)
            else -> {
                val remainingMs = (expiresAtEpochMs - nowEpochMs).coerceAtLeast(0L)
                val freshForMs = (remainingMs - computePreExpiryMarginMs(remainingMs)).coerceAtLeast(0L)
                addClampedNanos(nowNanos, freshForMs)
            }
        }
        return RefreshDeadline.At(notBeforeNanos = notBeforeNanos, consecutiveFailures = 0)
    }

    fun deadlineForFailure(
        previousDeadline: RefreshDeadline,
        rateLimited: Boolean,
        sourceId: String?,
        nowNanos: Long = nanoClock(),
    ): RefreshDeadline {
        val previousFailures = (previousDeadline as? RefreshDeadline.At)?.consecutiveFailures ?: 0
        val nextFailures = (previousFailures + 1).coerceAtMost(10)
        val backoffNanos = if (rateLimited && sourceId != null) {
            val breakerNanos = upstreamGuard.remainingCooldownMs(
                sourceId = sourceId,
                bucket = SourceOperationBucket.PLAYBACK,
                nowNanos = nowNanos,
            ) * 1_000_000L
            maxOf(breakerNanos, playbackRefreshFailureBackoffNanos)
        } else {
            val shift = (nextFailures - 1).coerceIn(0, 4)
            val base = playbackRefreshFailureBackoffNanos.coerceAtLeast(0L)
            val max = maxOf(base, DEFAULT_PLAYBACK_REFRESH_MAX_FAILURE_BACKOFF_MS * 1_000_000L)
            val scaled = if (base > Long.MAX_VALUE / (1L shl shift)) Long.MAX_VALUE else base * (1L shl shift)
            scaled.coerceAtMost(max)
        }
        return RefreshDeadline.At(
            notBeforeNanos = addClampedDeltaNanos(nowNanos, backoffNanos),
            consecutiveFailures = nextFailures,
        )
    }

    /**
     * Serializes active-track playback URL refreshes so concurrent callers coalesce onto one
     * upstream request. [onApplied] runs under controller `stateLock` and must NOT publish packets.
     */
    suspend fun refreshSerialized(
        reason: String,
        readCandidate: () -> RefreshCandidate?,
        onApplied: (expectedSessionId: Long, outcome: RefreshApplyOutcome) -> TrackContext?,
    ): TrackContext? {
        val initial = readCandidate() ?: return null
        if (!isRefreshDue(initial.context, initial.deadline)) return initial.context

        return refreshMutex.withLock {
            val latest = readCandidate() ?: return@withLock null
            if (!isRefreshDue(latest.context, latest.deadline)) return@withLock latest.context
            val sourceId = latest.context.track.sourceId ?: return@withLock latest.context

            val refreshed = resolve(
                track = latest.context.track,
                refreshMetadata = false,
                allowPlaybackCache = false,
            )
            val outcome = when (refreshed) {
                is UserResult.Success -> {
                    val refreshedTrack = sanitizeTrackForClient(refreshed.value.track)
                    val playback = refreshed.value.playback
                    when (val verdict = evaluateMediaUrl(playback.url)) {
                        MediaUrlPolicyResult.Allow -> {
                            logger.debug("Refreshed playback resource for '{}' due to {}.", refreshedTrack.title, reason)
                            RefreshApplyOutcome.Updated(refreshedTrack, playback)
                        }

                        is MediaUrlPolicyResult.Reject -> {
                            logger.warn(
                                "Keeping existing playback for '{}' because refreshed resource was blocked by server media policy: {}",
                                latest.context.track.title,
                                verdict.reason.debugString(),
                            )
                            RefreshApplyOutcome.Failed(rateLimited = false, sourceId = sourceId)
                        }
                    }
                }

                is UserResult.Error -> {
                    logger.debug(
                        "Keeping existing playback for '{}' after {} refresh failed: {}",
                        latest.context.track.title,
                        reason,
                        refreshed.message.debugString(),
                    )
                    RefreshApplyOutcome.Failed(
                        rateLimited = SourceUpstreamGuard.isRateLimitOrCooldownMessage(refreshed.message),
                        sourceId = sourceId,
                    )
                }
            }
            onApplied(latest.trackSessionId, outcome)
        }
    }

    suspend fun resolve(
        track: TrackInfo,
        refreshMetadata: Boolean = true,
        allowPlaybackCache: Boolean = true,
    ): UserResult<ResolvedPlayback> {
        if (!track.isAvailable) {
            logger.info(
                "Refusing to resolve unavailable track '{}': {}",
                track.title,
                track.unavailabilityMessage().debugString(),
            )
            return UserResult.Error(track.unavailabilityMessage())
        }
        val sourceId = track.sourceId
        if (sourceId == null) {
            logger.error(
                "Refusing to play '{}' because it has no sourceId; all queued tracks must be associated with a source.",
                track.title,
            )
            return UserResult.Error(LocalizedText.key("error.moemusic.internal"))
        }

        val source = PluginManager.musicSourceSnapshot().firstOrNull { it.id == sourceId }
        if (source == null) {
            logger.error(
                "Refusing to play '{}' because source '{}' is not registered.",
                track.title,
                sourceId,
            )
            return UserResult.Error(LocalizedText.key("error.moemusic.internal"))
        }

        val cacheKey = track.id.takeIf(String::isNotBlank)?.let { PlaybackCacheKey(sourceId, it) }
        val cachedResolution = if (allowPlaybackCache && cacheKey != null) {
            lookupCachedResolution(cacheKey)
        } else {
            null
        }

        val resolution = if (cachedResolution != null) {
            logger.debug("Reusing cached playback resource for '{}' (source='{}').", track.title, sourceId)
            cachedResolution
        } else {
            val remainingCooldownMs = upstreamGuard.remainingCooldownMs(sourceId, SourceOperationBucket.PLAYBACK)
            if (remainingCooldownMs > 0L) {
                logger.debug(
                    "Skipping upstream resolve for '{}' (source='{}') while playback circuit breaker is open ({}ms remaining).",
                    track.title,
                    sourceId,
                    remainingCooldownMs,
                )
                return UserResult.Error(SourceUpstreamGuard.cooldownMessage(remainingCooldownMs))
            }

            val resolveAction: suspend () -> UserResult<PlaybackResolution> = {
                val expectedGeneration = cacheGeneration
                try {
                    val resolved = source.resolve(track)
                    upstreamGuard.recordSuccess(sourceId, SourceOperationBucket.PLAYBACK)
                    if (cacheKey != null) {
                        cacheResolutionIfEligible(cacheKey, resolved, expectedGeneration)
                    }
                    UserResult.Success(resolved)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val trackContext = "track='${track.title}' (id=${track.id})"
                    if (SourceUpstreamGuard.isRateLimitFailure(e)) {
                        val detail = SourceUpstreamGuard.describeFailure(e, trackContext)
                        upstreamGuard.recordRateLimit(
                            sourceId = sourceId,
                            bucket = SourceOperationBucket.PLAYBACK,
                            operation = "resolve",
                            reason = detail,
                        )
                        logger.debug(
                            "Playback resolution rate-limited for '{}' (source='{}', id='{}'): {}",
                            track.title,
                            sourceId,
                            track.id,
                            detail,
                        )
                    } else if (UserFacingErrors.isExpected(e)) {
                        logger.warn(
                            "Failed to resolve playback resource for '{}' (source='{}', id='{}'): {}",
                            track.title,
                            sourceId,
                            track.id,
                            SourceUpstreamGuard.describeFailure(e),
                        )
                    } else {
                        logger.error(
                            "Unexpected error resolving playback resource for '{}' (source='{}', id='{}'): {}",
                            track.title,
                            sourceId,
                            track.id,
                            e.message,
                            e,
                        )
                    }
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
                sourceId,
            )
            return UserResult.Error(LocalizedText.key("error.moemusic.internal"))
        }

        val resolvedTrack = resolution.trackPatch?.let { patch -> track.applyResolvedTrackPatch(patch) } ?: track
        val needsDeferredMetadata = refreshMetadata &&
            resolvedTrack.id.isNotBlank() &&
            (resolvedTrack.durationMs <= 0L || (source.supportsDeferredMetadataRefresh && !resolvedTrack.lyricsFetched))

        val metadataTrack = if (needsDeferredMetadata) {
            if (upstreamGuard.isOpen(sourceId, SourceOperationBucket.PLAYBACK)) {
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
                    val trackContext = "track='${track.title}' (id=${resolvedTrack.id})"
                    if (SourceUpstreamGuard.isRateLimitFailure(e)) {
                        upstreamGuard.recordRateLimit(
                            sourceId = sourceId,
                            bucket = SourceOperationBucket.PLAYBACK,
                            operation = "getTrackInfo(deferred)",
                            reason = SourceUpstreamGuard.describeFailure(e, trackContext),
                        )
                    } else {
                        logger.warn(
                            "Ignoring metadata refresh exception for '{}' (source='{}', id='{}'): {}",
                            track.title,
                            sourceId,
                            resolvedTrack.id,
                            SourceUpstreamGuard.describeFailure(e),
                        )
                    }
                    UserResult.Error(UserFacingErrors.classify(e))
                }
                when (metadata) {
                    is UserResult.Success -> {
                        upstreamGuard.recordSuccess(sourceId, SourceOperationBucket.PLAYBACK)
                        metadata.value?.let { refreshed -> resolvedTrack.mergePreservingResolveMetadata(refreshed) }
                            ?: resolvedTrack.copy { lyricsFetched = true }
                    }

                    is UserResult.Error -> {
                        if (SourceUpstreamGuard.isRateLimitMessage(metadata.message)) {
                            upstreamGuard.recordRateLimit(
                                sourceId = sourceId,
                                bucket = SourceOperationBucket.PLAYBACK,
                                operation = "getTrackInfo(deferred)",
                                reason = "track='${track.title}' (id=${resolvedTrack.id}) | source returned error.moemusic.source.rate_limit",
                            )
                        } else {
                            logger.warn(
                                "Ignoring metadata refresh failure for '{}' (source='{}', id='{}'): {}",
                                track.title,
                                sourceId,
                                resolvedTrack.id,
                                metadata.message.debugString(),
                            )
                        }
                        resolvedTrack.copy { lyricsFetched = true }
                    }
                }
            }
        } else {
            resolvedTrack
        }

        return UserResult.Success(ResolvedPlayback(metadataTrack, resolvedPlayback))
    }

    fun evaluateMediaUrl(url: String): MediaUrlPolicyResult =
        MediaUrlPolicy.evaluate(url, mediaPolicyProvider())

    fun sanitizeTrackForClient(track: TrackInfo): TrackInfo =
        track.copy { coverUrl = sanitizeCoverUrl(track.coverUrl) }

    private fun sanitizeCoverUrl(coverUrl: String?): String? {
        val url = coverUrl?.takeIf { it.isNotBlank() } ?: return null
        return when (evaluateMediaUrl(url)) {
            MediaUrlPolicyResult.Allow -> url
            is MediaUrlPolicyResult.Reject -> {
                logger.debug("Dropping cover URL blocked by server media policy: {}", url)
                null
            }
        }
    }

    private fun lookupCachedResolution(key: PlaybackCacheKey): PlaybackResolution? {
        val nowEpochMs = epochMillisClock()
        synchronized(cacheLock) {
            val cached = resolutionCache[key] ?: return null
            if (nowEpochMs < cached.refreshAtEpochMs) {
                return cached.resolution
            }
            resolutionCache.remove(key)
            return null
        }
    }

    private fun cacheResolutionIfEligible(
        key: PlaybackCacheKey,
        resolution: PlaybackResolution,
        expectedGeneration: Long,
    ) {
        val url = resolution.playback.url
        if (url.isBlank()) return
        if (evaluateMediaUrl(url) !is MediaUrlPolicyResult.Allow) return
        val expiresAtEpochMs = resolution.playback.expiresAtEpochMs ?: return
        val nowEpochMs = epochMillisClock()
        val remainingMs = expiresAtEpochMs - nowEpochMs
        if (remainingMs <= 0L) return
        val marginMs = computePreExpiryMarginMs(remainingMs)
        val refreshAtEpochMs = expiresAtEpochMs - marginMs
        if (refreshAtEpochMs <= nowEpochMs) return
        synchronized(cacheLock) {
            // Drop stale in-flight resolutions that started before a config reload invalidated the cache.
            if (cacheGeneration != expectedGeneration) return
            resolutionCache[key] = CachedPlaybackResolution(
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

    private fun addClampedNanos(nowNanos: Long, deltaMs: Long): Long {
        val clampedMs = deltaMs.coerceIn(0L, MAX_DEADLINE_SPAN_MS)
        return nowNanos + clampedMs * 1_000_000L
    }

    private fun addClampedDeltaNanos(nowNanos: Long, deltaNanos: Long): Long {
        val clamped = deltaNanos.coerceIn(0L, MAX_DEADLINE_SPAN_NANOS)
        return nowNanos + clamped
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

    private data class PlaybackCacheKey(
        val sourceId: String,
        val trackId: String,
    )

    private data class CachedPlaybackResolution(
        val resolution: PlaybackResolution,
        val refreshAtEpochMs: Long,
    )

    internal companion object {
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
