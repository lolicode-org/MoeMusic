package org.lolicode.moemusic.core.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.SourceException
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.TrackUnavailableException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceUpstreamGuardTest {

    @BeforeEach
    fun setUp() {
        SourceUpstreamGuard.resetForTests()
    }

    @AfterEach
    fun tearDown() {
        SourceUpstreamGuard.resetForTests()
    }

    @Test
    fun `search and playback buckets stay isolated per source`() {
        val now = AtomicLong(1_000_000_000L)
        SourceUpstreamGuard.clockNanos = { now.get() }

        val cooldown = SourceUpstreamGuard.recordRateLimit(
            sourceId = "bilibili",
            bucket = SourceOperationBucket.SEARCH,
            operation = "search",
            reason = "HTTP 412",
        )

        assertEquals(SourceUpstreamGuard.DEFAULT_BASE_COOLDOWN_MS, cooldown)
        assertTrue(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.SEARCH))
        assertFalse(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.PLAYBACK))
        assertFalse(SourceUpstreamGuard.isOpen("netease", SourceOperationBucket.SEARCH))
    }

    @Test
    fun `exponential backoff escalates on half-open failures and ignores concurrent in-flight bursts`() {
        val now = AtomicLong(1_000_000_000L)
        SourceUpstreamGuard.clockNanos = { now.get() }

        assertEquals(15_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        // Concurrent in-flight failure during the same open window must not double the streak.
        now.addAndGet(5_000L * 1_000_000L)
        val remaining = SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK)
        assertEquals(10_000L, remaining)

        // Advance past first cooldown (15s) -> next probe failure doubles to 30s.
        now.addAndGet(10_000L * 1_000_000L)
        assertFalse(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.PLAYBACK))
        assertEquals(30_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        // 60s -> 120s -> 240s -> capped at 300s.
        now.addAndGet(30_000L * 1_000_000L)
        assertEquals(60_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        now.addAndGet(60_000L * 1_000_000L)
        assertEquals(120_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        now.addAndGet(120_000L * 1_000_000L)
        assertEquals(240_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        now.addAndGet(240_000L * 1_000_000L)
        assertEquals(300_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        // Half-open probe success resets streak back to 15s.
        now.addAndGet(300_000L * 1_000_000L)
        SourceUpstreamGuard.recordSuccess("bilibili", SourceOperationBucket.PLAYBACK)
        assertFalse(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.PLAYBACK))
        assertEquals(15_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))
    }

    @Test
    fun `stale half-open state resets streak back to base cooldown after prolonged idle`() {
        val now = AtomicLong(1_000_000_000L)
        SourceUpstreamGuard.clockNanos = { now.get() }

        assertEquals(15_000L, SourceUpstreamGuard.recordRateLimit("ncm", SourceOperationBucket.PLAYBACK))

        // Advance well beyond cooldown + maxCooldownMs (idle server).
        now.addAndGet((15_000L + SourceUpstreamGuard.DEFAULT_MAX_COOLDOWN_MS + 10_000L) * 1_000_000L)
        assertEquals(15_000L, SourceUpstreamGuard.recordRateLimit("ncm", SourceOperationBucket.PLAYBACK))
    }

    @Test
    fun `cooldown message and failure diagnostics format cleanly`() {
        assertEquals(LocalizedText.key("error.moemusic.source.cooldown", 1L), SourceUpstreamGuard.cooldownMessage(1L))
        assertEquals(LocalizedText.key("error.moemusic.source.cooldown", 15L), SourceUpstreamGuard.cooldownMessage(14_100L))
        assertTrue(SourceUpstreamGuard.isCooldownMessage(SourceUpstreamGuard.cooldownMessage(5_000L)))
        assertFalse(SourceUpstreamGuard.isRateLimitMessage(SourceUpstreamGuard.cooldownMessage(5_000L)))
        assertTrue(SourceUpstreamGuard.isRateLimitOrCooldownMessage(SourceUpstreamGuard.cooldownMessage(5_000L)))
        assertTrue(SourceUpstreamGuard.isRateLimitOrCooldownMessage(SourceUpstreamGuard.rateLimitMessage()))

        val withCause = SourceRateLimitException(IllegalStateException("NCM code=-460: cheating"))
        val described = SourceUpstreamGuard.describeFailure(withCause, "track='Test' (id=1)")
        assertTrue(described.contains("track='Test' (id=1)"))
        assertTrue(described.contains("NCM code=-460: cheating"))
        assertFalse(described.contains("error.moemusic.source.rate_limit"))

        val bare = SourceRateLimitException()
        val describedBare = SourceUpstreamGuard.describeFailure(bare)
        assertTrue(describedBare.contains("no upstream cause/detail attached"))

        val unavailable = TrackUnavailableException(LocalizedText.key("error.moemusic.ncm.resolve.vip_required"))
        val describedUnavailable = SourceUpstreamGuard.describeFailure(unavailable)
        assertTrue(
            describedUnavailable.contains("error.moemusic.ncm.resolve.vip_required"),
            "standalone UserFacingException without cause must retain its message, got: $describedUnavailable",
        )

        val plainSourceError = SourceException(LocalizedText.plain("custom unavailable detail"))
        val describedPlain = SourceUpstreamGuard.describeFailure(plainSourceError)
        assertTrue(
            describedPlain.contains("custom unavailable detail"),
            "plain UserFacingException without cause must retain its message, got: $describedPlain",
        )

        val wrappedSourceError = SourceException(
            LocalizedText.key("error.moemusic.ncm.request_failed", 500),
            IllegalStateException("NCM HTTP 500"),
        )
        val describedWrapped = SourceUpstreamGuard.describeFailure(wrappedSourceError)
        assertTrue(describedWrapped.contains("NCM HTTP 500"))
        assertFalse(describedWrapped.contains("error.moemusic.ncm.request_failed"))
    }

    @Test
    fun `singleflight coalesces concurrent identical requests`() = runBlocking {
        val singleflight = Singleflight<String, String>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val enteredCallers = AtomicInteger(0)
        val executions = AtomicInteger(0)

        // Use runBlocking's deterministic single-threaded event loop so all followers deterministically
        // attach to the leader's in-flight deferred before `release` completes (even on 2-core CI runners).
        val jobs = (1..5).map {
            async {
                enteredCallers.incrementAndGet()
                singleflight.execute("same-key") {
                    executions.incrementAndGet()
                    started.complete(Unit)
                    release.await()
                    "shared-result"
                }
            }
        }
        started.await()
        while (enteredCallers.get() < 5) {
            yield()
        }
        yield()
        assertEquals(1, executions.get())
        release.complete(Unit)

        val results = jobs.awaitAll()
        assertEquals(1, executions.get())
        assertEquals(List(5) { "shared-result" }, results)
    }

    @Test
    fun `singleflight lets follower take over when leader is cancelled`() = runBlocking {
        val singleflight = Singleflight<String, String>()
        val leaderStarted = CompletableDeferred<Unit>()
        val leaderGate = CompletableDeferred<Unit>()
        val followerEntered = CompletableDeferred<Unit>()
        val executions = AtomicInteger(0)

        val leader = launch {
            singleflight.execute("handover") {
                executions.incrementAndGet()
                leaderStarted.complete(Unit)
                leaderGate.await()
                "from-leader"
            }
        }
        leaderStarted.await()

        val follower = async {
            followerEntered.complete(Unit)
            singleflight.execute("handover") {
                executions.incrementAndGet()
                "from-follower"
            }
        }
        followerEntered.await()
        yield()
        // Cancel leader while follower is awaiting it; follower should retry and execute.
        leader.cancelAndJoin()

        assertEquals("from-follower", follower.await())
        assertEquals(2, executions.get())
    }

    @Test
    fun `separate SourceUpstreamGuard instances stay isolated and compute minRemainingCooldownMs`() {
        val now = AtomicLong(5_000_000_000L)
        val guardA = SourceUpstreamGuard(clockNanos = { now.get() }, baseCooldownMs = 10_000L, maxCooldownMs = 60_000L)
        val guardB = SourceUpstreamGuard(clockNanos = { now.get() }, baseCooldownMs = 30_000L, maxCooldownMs = 60_000L)

        guardA.recordRateLimit("bili", SourceOperationBucket.PLAYBACK)
        now.addAndGet(4_000_000_000L)
        guardA.recordRateLimit("ncm", SourceOperationBucket.PLAYBACK)

        assertTrue(guardA.isOpen("bili", SourceOperationBucket.PLAYBACK))
        assertFalse(guardB.isOpen("bili", SourceOperationBucket.PLAYBACK))
        assertEquals(
            6_000L,
            guardA.minRemainingCooldownMs(listOf("bili", "ncm", "healthy"), SourceOperationBucket.PLAYBACK),
        )
    }
}
