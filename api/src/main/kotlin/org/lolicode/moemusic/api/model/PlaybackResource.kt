package org.lolicode.moemusic.api.model

import org.lolicode.moemusic.api.MusicSource

/**
 * Concrete client-playable resource produced by [MusicSource.resolve] immediately before playback.
 *
 * This is transport-focused state: [url] must be directly fetchable by the client, and [headers]
 * carries any per-request HTTP headers the upstream service requires. Contrast with
 * [TrackInfo.id], which is the stable source-local identifier passed to [MusicSource.resolve]
 * on the server and never sent to clients as a playable URL.
 *
 * Sources that return signed or expiring URLs should set [expiresAtEpochMs] so core only
 * re-resolves the track when the resource approaches expiry (and can safely reuse it across
 * late joins, seeks, resumes, or short-term replays). Sources whose URLs do not expire (e.g.
 * static direct HTTP URLs) may set [neverExpires] to `true` to opt out of periodic refreshes.
 *
 * Construct one with the [PlaybackResource] factory / builder DSL — do **not** implement this
 * interface; it is sealed with a single internal implementation:
 * ```
 * val res = PlaybackResource("https://cdn/audio.mp3") {
 *     headers = mapOf("Referer" to "…")
 *     expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L
 * }
 * ```
 */
public sealed interface PlaybackResource {
    public val url: String
    public val headers: Map<String, String> get() = emptyMap()

    /**
     * Optional Unix epoch timestamp in milliseconds after which [url] should be considered expired.
     *
     * `null` indicates unknown expiry (core falls back to its default refresh cooldown unless
     * [neverExpires] is `true`).
     */
    public val expiresAtEpochMs: Long? get() = null

    /**
     * `true` when [url] does not expire and does not need periodic re-resolution on reopen paths.
     */
    public val neverExpires: Boolean get() = false

    /** Returns a builder seeded with this resource's values. */
    public fun toBuilder(): PlaybackResourceBuilder
}

/** Mutable builder for [PlaybackResource]. */
public class PlaybackResourceBuilder internal constructor(
    public var url: String,
) {
    public var headers: Map<String, String> = emptyMap()
    public var expiresAtEpochMs: Long? = null
    public var neverExpires: Boolean = false

    public fun build(): PlaybackResource = PlaybackResourceImpl(
        url = url,
        headers = headers,
        expiresAtEpochMs = if (neverExpires) null else expiresAtEpochMs?.takeIf { it > 0L },
        neverExpires = neverExpires,
    )
}

/**
 * Build a [PlaybackResource] from its [url] plus an optional [configure] block.
 *
 * The signature is frozen; future optional fields are set inside [configure] via
 * [PlaybackResourceBuilder].
 */
public fun PlaybackResource(
    url: String,
    configure: PlaybackResourceBuilder.() -> Unit = {},
): PlaybackResource = PlaybackResourceBuilder(url).apply(configure).build()

/** Returns a copy of this resource with [configure] applied to a seeded builder. */
public fun PlaybackResource.copy(configure: PlaybackResourceBuilder.() -> Unit): PlaybackResource =
    toBuilder().apply(configure).build()

internal data class PlaybackResourceImpl(
    override val url: String,
    override val headers: Map<String, String>,
    override val expiresAtEpochMs: Long?,
    override val neverExpires: Boolean,
) : PlaybackResource {
    override fun toBuilder(): PlaybackResourceBuilder = PlaybackResourceBuilder(url).also {
        it.headers = headers
        it.expiresAtEpochMs = expiresAtEpochMs
        it.neverExpires = neverExpires
    }
}
