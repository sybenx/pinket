package com.wisp.app.ui.component

import android.app.Application
import com.wisp.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ParsedContentCacheTest {

    private fun note(content: String, tags: List<List<String>> = emptyList()) = NostrEvent(
        id = UUID.randomUUID().toString().replace("-", "").repeat(2),
        pubkey = "a".repeat(64),
        created_at = 1_700_000_000,
        kind = 1,
        tags = tags,
        content = content,
        sig = "b".repeat(128)
    )

    @Test
    fun prewarmedPostIsWhatTheScreenReads() {
        val event = note(
            "look :wave: https://example.com/cat.jpg\n\n",
            listOf(
                listOf("emoji", "wave", "https://example.com/wave.png"),
                listOf("imeta", "url https://example.com/cat.jpg", "m image/jpeg", "dim 800x600")
            )
        )
        ParsedContentCache.prewarm(event)

        // What PostCard and RichContent ask for when the post shows
        val maps = ParsedContentCache.tagMaps(event)
        val shown = ParsedContentCache.segments(event.content, maps.emoji, maps.imeta, plainLinks = false)
        ParsedContentCache.prewarm(event)
        assertSame(shown, ParsedContentCache.segments(event.content, maps.emoji, maps.imeta, plainLinks = false))

        // Same result as parsing on the spot
        val fresh = parseContent(event.content.trimEnd('\n', '\r'), maps.emoji, maps.imeta, trimBlankLines = true)
        assertEquals(fresh, shown)
    }

    @Test
    fun differentInputsAreParsedSeparately() {
        val event = note("hello https://example.com")
        val maps = ParsedContentCache.tagMaps(event)
        val styled = ParsedContentCache.segments(event.content, maps.emoji, maps.imeta, plainLinks = false)
        val plain = ParsedContentCache.segments(event.content, maps.emoji, maps.imeta, plainLinks = true)
        assertNotSame(styled, plain)
        assertEquals(
            parseContent(event.content, maps.emoji, maps.imeta, trimBlankLines = false),
            plain
        )
    }
}
