package com.wisp.app.ui.component

import android.util.LruCache
import com.wisp.app.nostr.Nip30
import com.wisp.app.nostr.NostrEvent

/**
 * Parsed post bodies, shared between the background and the screen.
 *
 * Working out a post's links, pictures, mentions and emoji used to happen on the
 * main thread as each post scrolled into view, and again every time it scrolled
 * back in. [prewarm] does that work on a background thread as posts reach the feed;
 * a post on screen then reads the result instead of parsing. Anything not prewarmed
 * (a quoted note, a translation) is parsed on the spot as before and remembered.
 *
 * Both sides go through the same functions with the same arguments, so a prewarmed
 * result is exactly what the screen would have computed.
 */
object ParsedContentCache {

    class TagMaps(val emoji: Map<String, String>, val imeta: Map<String, MediaMeta>)

    private data class SegmentsKey(
        val content: String,
        val plainLinks: Boolean,
        val emoji: Map<String, String>,
        val imeta: Map<String, MediaMeta>
    )

    private val tagMaps = LruCache<String, TagMaps>(1500)
    private val segments = LruCache<SegmentsKey, List<ContentSegment>>(1000)

    /** The emoji and media tags of [event], parsed once per event. */
    fun tagMaps(event: NostrEvent): TagMaps {
        tagMaps.get(event.id)?.let { return it }
        val maps = TagMaps(Nip30.parseEmojiTags(event), parseImetaTags(event.tags))
        tagMaps.put(event.id, maps)
        return maps
    }

    /** What RichContent shows for [content]: the cached parse, or a fresh one that is then cached. */
    internal fun segments(
        content: String,
        emojiMap: Map<String, String>,
        imetaMap: Map<String, MediaMeta>,
        plainLinks: Boolean
    ): List<ContentSegment> {
        val key = SegmentsKey(content, plainLinks, emojiMap, imetaMap)
        segments.get(key)?.let { return it }
        val parsed = parseContent(content.trimEnd('\n', '\r'), emojiMap, imetaMap, trimBlankLines = !plainLinks)
        segments.put(key, parsed)
        return parsed
    }

    /** Parse a feed post's body ahead of time, as PostCard will ask for it. Call off the main thread. */
    fun prewarm(event: NostrEvent) {
        val maps = tagMaps(event)
        segments(event.content, maps.emoji, maps.imeta, plainLinks = false)
    }
}
