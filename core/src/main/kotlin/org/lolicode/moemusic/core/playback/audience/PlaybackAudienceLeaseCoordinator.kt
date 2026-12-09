package org.lolicode.moemusic.core.playback.audience

import org.lolicode.moemusic.api.plugin.PlaybackAudienceLease
import org.lolicode.moemusic.core.playback.ServerPlaybackController
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates session-scoped audience leases from native MoeMusic clients and compatibility
 * plugins that proxy playback to other client implementations.
 *
 * Thread-safety & lock order (acyclic DAG):
 * - [callbackLock] serializes controller notifications (`callbackLock -> publishLock -> stateLock -> lock`).
 * - [lock] guards lease bookkeeping only and is never held while invoking controller methods.
 * - Callers (including external bridge plugins) must not synchronously invoke `acquire()`/`release()`
 *   from inside synchronous `EventBus` playback callbacks (which run under `publishLock`).
 * - Notifications reconcile the live `(sessionActive && heldLeases.isNotEmpty())` level against
 *   [lastAppliedActiveAudience], eliminating `0->1` / `1->0` and `clearSession()` callback reordering.
 */
internal class PlaybackAudienceLeaseCoordinator(
    private val playbackController: ServerPlaybackController,
    private val onFirstAudience: (() -> Unit)? = null,
) {

    private val lock = Any()
    private val callbackLock = Any()
    private var sessionGeneration: Long = 0L
    private var sessionActive: Boolean = false
    private var nextToken: Long = 1L
    private val heldLeases: LinkedHashMap<Long, String> = linkedMapOf()
    private var lastAppliedActiveAudience: Boolean = false

    fun beginSession() {
        synchronized(callbackLock) {
            synchronized(lock) {
                sessionGeneration += 1
                sessionActive = true
                heldLeases.clear()
            }
            lastAppliedActiveAudience = false
        }
    }

    fun clearSession() {
        synchronized(callbackLock) {
            synchronized(lock) {
                sessionActive = false
                heldLeases.clear()
            }
            lastAppliedActiveAudience = false
        }
    }

    fun hasAudience(): Boolean = synchronized(lock) { sessionActive && heldLeases.isNotEmpty() }

    fun acquire(owner: String): PlaybackAudienceLease {
        assert(owner.isNotBlank()) { "Lease owner must be a non-blank string." }
        val (token, generation) = synchronized(lock) {
            check(sessionActive) {
                "Playback audience leases are only available during an active server session."
            }
            val assignedToken = nextToken++
            val currentGeneration = sessionGeneration
            heldLeases[assignedToken] = owner
            assignedToken to currentGeneration
        }
        reconcileAudienceTransition()
        return LeaseImpl(token, generation)
    }

    private fun release(token: Long, generation: Long) {
        val removed = synchronized(lock) {
            if (!sessionActive || generation != sessionGeneration) return
            heldLeases.remove(token) != null
        }
        if (removed) {
            reconcileAudienceTransition()
        }
    }

    private fun reconcileAudienceTransition() {
        synchronized(callbackLock) {
            val shouldBeActive = synchronized(lock) { sessionActive && heldLeases.isNotEmpty() }
            if (shouldBeActive == lastAppliedActiveAudience) return
            lastAppliedActiveAudience = shouldBeActive
            if (shouldBeActive) {
                onFirstAudience?.invoke()
                playbackController.autoResume()
                playbackController.startNextIfStopped()
            } else {
                playbackController.autoPause()
            }
        }
    }

    private inner class LeaseImpl(
        private val token: Long,
        private val generation: Long,
    ) : PlaybackAudienceLease {

        private val released = AtomicBoolean(false)

        override fun release() {
            if (!released.compareAndSet(false, true)) return
            this@PlaybackAudienceLeaseCoordinator.release(token, generation)
        }
    }
}
