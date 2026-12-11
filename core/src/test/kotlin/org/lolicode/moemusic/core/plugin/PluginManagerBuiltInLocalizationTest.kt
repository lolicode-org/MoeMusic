package org.lolicode.moemusic.core.plugin

import org.junit.jupiter.api.parallel.ResourceLock
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.core.i18n.Localization
import org.lolicode.moemusic.core.source.SourceUpstreamGuard
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@ResourceLock("PluginManager")
class PluginManagerBuiltInLocalizationTest {

    @BeforeTest
    fun resetStateBeforeTest() {
        resetPluginTestState()
    }

    @AfterTest
    fun resetStateAfterTest() {
        resetPluginTestState()
    }

    @Test
    fun `built in moemusic lang bundles load without any plugins`() {
        val tmpDir = Files.createTempDirectory("moemusic-plugin-manager-i18n-test")

        PluginManager.initialize(tmpDir)

        val english = Localization.render("en_us", LocalizedText.key("source.moemusic.http"))
        val chinese = Localization.render("zh_cn", LocalizedText.key("source.moemusic.http"))

        assertNotEquals("source.moemusic.http", english)
        assertNotEquals("source.moemusic.http", chinese)
        assertEquals("Direct Link", english)
        assertEquals("直链 URL", chinese)
        assertEquals(
            "该音源正处于限流冷却中，请约 15 秒后再试。",
            Localization.render("zh_cn", SourceUpstreamGuard.cooldownMessage(14_100L)),
        )
        assertEquals(
            "This music source is cooling down after rate limiting; please try again in about 15 seconds.",
            Localization.render("en_us", SourceUpstreamGuard.cooldownMessage(14_100L)),
        )
        assertEquals(
            "音源暂时限流，曲目“Test”已保留在队列中等待恢复（约 15 秒后重试）。",
            Localization.render(
                "zh_cn",
                LocalizedText.key(
                    "action.moemusic.playback.queue_track_deferred_reason",
                    "Test",
                    LocalizedText.key("action.moemusic.playback.retry_in_seconds", 15L),
                ),
            ),
        )
        assertEquals(
            "Source temporarily rate-limited; \"Test\" remains queued until recovery (retrying in ~15s).",
            Localization.render(
                "en_us",
                LocalizedText.key(
                    "action.moemusic.playback.queue_track_deferred_reason",
                    "Test",
                    LocalizedText.key("action.moemusic.playback.retry_in_seconds", 15L),
                ),
            ),
        )
    }
}
