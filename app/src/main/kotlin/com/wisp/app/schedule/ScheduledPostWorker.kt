package com.wisp.app.schedule

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.wisp.app.nostr.ClientMessage
import com.wisp.app.nostr.NostrEvent
import com.wisp.app.nostr.RelayMessage
import com.wisp.app.nostr.toHex
import com.wisp.app.relay.HttpClientFactory
import com.wisp.app.repo.KeyRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Sends one scheduled post. It stays saved, and is tried again later, until at least one relay has taken it. */
class ScheduledPostWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getString(ScheduledPosts.KEY_ID) ?: return Result.success()
        val post = ScheduledPosts.get(applicationContext, id) ?: return Result.success() // sent or called off
        if (post.event.created_at > System.currentTimeMillis() / 1000 + CLOCK_SLACK_SECS) return Result.retry()
        // Some relays ask who is sending first; only the account that is signed in here can answer.
        val key = try { KeyRepository(applicationContext).getKeypair() } catch (_: Exception) { null }
            ?.takeIf { it.pubkey.toHex() == post.event.pubkey }
        val accepted = coroutineScope {
            post.relays.map { url -> async { deliver(url, post.event, key?.privkey, key?.pubkey) } }.awaitAll()
        }.count { it }
        Log.i(TAG, "sent to $accepted of ${post.relays.size} relays")
        if (accepted == 0) return Result.retry()
        ScheduledPosts.remove(applicationContext, id)
        return Result.success()
    }

    companion object {
        private const val TAG = "ScheduledPosts"
        private const val RELAY_TIMEOUT_MS = 15_000L
        private const val CLOCK_SLACK_SECS = 5

        /** True once the relay says it has the post. */
        internal suspend fun deliver(url: String, event: NostrEvent, privkey: ByteArray?, pubkey: ByteArray?): Boolean {
            val send = ClientMessage.event(event)
            val inbox = Channel<RelayMessage?>(Channel.UNLIMITED)
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(send) }
                override fun onMessage(webSocket: WebSocket, text: String) { RelayMessage.parse(text)?.let { inbox.trySend(it) } }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { inbox.trySend(null) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { inbox.trySend(null) }
            }
            val request = try { Request.Builder().url(url).build() } catch (_: IllegalArgumentException) { return false }
            val ws = HttpClientFactory.getGeneralClient().newWebSocket(request, listener)
            var authId: String? = null
            try {
                return withTimeoutOrNull(RELAY_TIMEOUT_MS) {
                    while (true) {
                        when (val msg = inbox.receive() ?: return@withTimeoutOrNull false) {
                            is RelayMessage.Auth -> if (privkey != null && pubkey != null) {
                                val auth = NostrEvent.create(
                                    privkey, pubkey, 22242, "",
                                    listOf(listOf("relay", url), listOf("challenge", msg.challenge))
                                )
                                authId = auth.id
                                ws.send(ClientMessage.auth(auth))
                            }
                            is RelayMessage.Ok -> when (msg.eventId) {
                                event.id -> when {
                                    msg.accepted || msg.message.startsWith("duplicate") -> return@withTimeoutOrNull true
                                    // Refused until signed in: the sign-in answer below sends the post again.
                                    privkey != null && msg.message.startsWith("auth-required") -> {}
                                    else -> return@withTimeoutOrNull false
                                }
                                authId -> if (msg.accepted) ws.send(send) else return@withTimeoutOrNull false
                            }
                            else -> {}
                        }
                    }
                    @Suppress("UNREACHABLE_CODE") false
                } ?: false
            } finally {
                ws.close(1000, null)
            }
        }
    }
}
