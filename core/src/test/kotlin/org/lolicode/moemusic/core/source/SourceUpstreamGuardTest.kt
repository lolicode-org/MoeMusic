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

        val cooldown = SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.SEARCH)

        assertEquals(SourceUpstreamGuard.DEFAULT_BASE_COOLDOWN_MS, cooldown)
        assertTrue(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.SEARCH))
        assertFalse(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.PLAYBACK))
        assertFalse(SourceUpstreamGuard.isOpen("netease", SourceOperationBucket.SEARCH))
    }

    @Test
    fun `exponential backoff escalates on half-open failures and ignores concurrent in-flight bursts`() {
        val now = AtomicLong(1_000_000_000L)
        SourceUpstreamGuard.clockNanos = { now.get() }

        assertEquals(60_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))
        // Concurrent in-flight failure during the same open window must not double the streak.
        now.addAndGet(5_000L * 1_000_000L)
        val remaining = SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK)
        assertEquals(55_000L, remaining)

        // Advance past first cooldown (60s) -> next probe failure doubles to 120s.
        now.addAndGet(55_000L * 1_000_000L)
        assertFalse(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.PLAYBACK))
        assertEquals(120_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        // 240s -> 480s -> capped at 600s.
        now.addAndGet(120_000L * 1_000_000L)
        assertEquals(240_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        now.addAndGet(240_000L * 1_000_000L)
        assertEquals(480_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        now.addAndGet(480_000L * 1_000_000L)
        assertEquals(600_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))

        // Half-open probe success resets streak back to 60s.
        now.addAndGet(600_000L * 1_000_000L)
        SourceUpstreamGuard.recordSuccess("bilibili", SourceOperationBucket.PLAYBACK)
        assertFalse(SourceUpstreamGuard.isOpen("bilibili", SourceOperationBucket.PLAYBACK))
        assertEquals(60_000L, SourceUpstreamGuard.recordRateLimit("bilibili", SourceOperationBucket.PLAYBACK))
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
