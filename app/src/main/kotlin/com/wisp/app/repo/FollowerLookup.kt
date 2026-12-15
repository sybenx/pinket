package com.wisp.app.repo

import com.wisp.app.nostr.NostrEvent
import com.wisp.app.nostr.ProfileData
import com.wisp.app.nostr.RelayMessage
import com.wisp.app.relay.HttpClientFactory
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Who follows someone. Primal's cache answers with ready-made profiles plus the full count, in well under 1 MB.
 * Asking ordinary relays for the follow lists themselves costs 3-4 MB per 100 followers, so that is not done.
 */
object FollowerLookup {
    /** [total] is everyone who follows them; [profiles] are the ones worth listing. */
    data class Result(val profiles: List<ProfileData>, val total: Int?)

    private val SERVERS = listOf("wss://cache2.primal.net/v1", "wss://cache1.primal.net/v1")
    private const val LIMIT = 200
    private const val TIMEOUT_MS = 12_000L
    private const val KIND_USER_STATS = 10000105
    private val HEX = Regex("[0-9a-f]{64}")

    /** Null when no server answered, which is not the same as having no followers. */
    suspend fun fetch(pubkey: String): Result? {
        if (!HEX.matches(pubkey)) return null
        for (server in SERVERS) ask(server, pubkey, people = true)?.let { return it }
        return null
    }

    /** Just how many people follow them: a few hundred bytes, cheap enough for every profile opened. */
    suspend fun count(pubkey: String): Int? {
        if (!HEX.matches(pubkey)) return null
        for (server in SERVERS) ask(server, pubkey, people = false)?.let { return it.total }
        return null
    }

    internal fun requests(pubkey: String, people: Boolean = true): List<String> = listOfNotNull(
        if (people) """["REQ","followers",{"cache":["user_followers",{"pubkey":"$pubkey","limit":$LIMIT}]}]""" else null,
        """["REQ","stats",{"cache":["user_profile",{"pubkey":"$pubkey"}]}]"""
    )

    /** Followers in the order the server ranked them, one row per person, without the person themself. */
    internal fun result(pubkey: String, followers: List<NostrEvent>, stats: List<NostrEvent>): Result {
        val profiles = followers.filter { it.kind == 0 && it.pubkey != pubkey }
            .distinctBy { it.pubkey }
            .mapNotNull(ProfileData::fromEvent)
        val total = stats.firstOrNull { it.kind == KIND_USER_STATS }?.let { e ->
            try {
                Json.parseToJsonElement(e.content).jsonObject["followers_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            } catch (_: Exception) {
                null
            }
        }
        return Result(profiles, total?.coerceAtLeast(profiles.size))
    }

    private suspend fun ask(server: String, pubkey: String, people: Boolean): Result? {
        val inbox = Channel<RelayMessage?>(Channel.UNLIMITED)
        val ws = HttpClientFactory.getGeneralClient().newWebSocket(
            Request.Builder().url(server).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { requests(pubkey, people).forEach(webSocket::send) }
                override fun onMessage(webSocket: WebSocket, text: String) { inbox.trySend(parse(text) ?: return) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { inbox.trySend(null) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { inbox.trySend(null) }
            }
        )
        val followers = mutableListOf<NostrEvent>()
        val stats = mutableListOf<NostrEvent>()
        var gotFollowers = false
        var gotStats = false
        try {
            withTimeoutOrNull(TIMEOUT_MS) {
                val waiting = if (people) mutableSetOf("followers", "stats") else mutableSetOf("stats")
                while (waiting.isNotEmpty()) {
                    when (val msg = inbox.receive() ?: break) {
                        is RelayMessage.EventMsg -> if (msg.subscriptionId == "followers") followers += msg.event else stats += msg.event
                        is RelayMessage.Eose -> {
                            if (msg.subscriptionId == "followers") gotFollowers = true else gotStats = true
                            waiting -= msg.subscriptionId
                        }
                        is RelayMessage.Closed -> waiting -= msg.subscriptionId
                        else -> {}
                    }
                }
            }
        } finally {
            ws.cancel()
        }
        return when {
            people -> if (gotFollowers) result(pubkey, followers, stats) else null
            else -> if (gotStats) result(pubkey, emptyList(), stats) else null
        }
    }

    /** The stats reply is unsigned and has no id, which [RelayMessage.parse] may refuse, so it is read here. */
    internal fun parse(text: String): RelayMessage? = RelayMessage.parse(text) ?: try {
        val a = Json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonArray
        val o = a?.getOrNull(2) as? kotlinx.serialization.json.JsonObject
        val kind = o?.get("kind")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (a?.get(0)?.jsonPrimitive?.contentOrNull != "EVENT" || kind != KIND_USER_STATS) null
        else RelayMessage.EventMsg(
            a[1].jsonPrimitive.content,
            NostrEvent("", "", 0L, kind, emptyList(), o["content"]?.jsonPrimitive?.contentOrNull.orEmpty(), "")
        )
    } catch (_: Exception) {
        null
    }
}
