package org.lolicode.moemusic.core.playback.audience

import org.lolicode.moemusic.api.plugin.PlaybackAudienceLease
import org.lolicode.moemusic.core.playback.ServerPlaybackController
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates session-scoped audience leases from native MoeMusic clients and compatibility
 * plugins that proxy playback to other client implementations.
 *
 * Thread-safe: internal lease state is guarded by [lock], while controller callbacks run outside
 * [lock] to avoid lock-ordering cycles.
 */
internal class PlaybackAudienceLeaseCoordinator(
    private val playbackController: ServerPlaybackController,
    private val onFirstAudience: (() -> Unit)? = null,
) {

    private val lock = Any()
    private var sessionGeneration: Long = 0L
    private var sessionActive: Boolean = false
    private var nextToken: Long = 1L
    private val heldLeases: LinkedHashMap<Long, String> = linkedMapOf()

    fun beginSession() {
        synchronized(lock) {
            sessionGeneration += 1
            sessionActive = true
            heldLeases.clear()
        }
    }

    fun clearSession() {
        synchronized(lock) {
            sessionActive = false
            heldLeases.clear()
        }
    }

    fun hasAudience(): Boolean = synchronized(lock) { heldLeases.isNotEmpty() }

    fun acquire(owner: String): PlaybackAudienceLease {
        assert(owner.isNotBlank()) { "Lease owner must be a non-blank string." }
        val (token, generation, firstAudience) = synchronized(lock) {
            check(sessionActive) {
                "Playback audience leases are only available during an active server session."
            }
            val assignedToken = nextToken++
            val currentGeneration = sessionGeneration
            val wasEmpty = heldLeases.isEmpty()
            heldLeases[assignedToken] = owner
            Triple(assignedToken, currentGeneration, wasEmpty)
        }
        if (firstAudience) {
            onFirstAudience?.invoke()
            playbackController.autoResume()
            playbackController.startNextIfStopped()
        }
        return LeaseImpl(token, generation)
    }

    private fun release(token: Long, generation: Long) {
        val becameEmpty = synchronized(lock) {
            if (!sessionActive || generation != sessionGeneration) return
            if (heldLeases.remove(token) == null) return
            heldLeases.isEmpty()
        }
        if (becameEmpty) {
            playbackController.autoPause()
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
