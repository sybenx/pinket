package com.wisp.app.schedule

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.wisp.app.nostr.Keys
import com.wisp.app.nostr.NostrEvent
import com.wisp.app.nostr.toHex
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScheduledPostsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val key = Keys.generate()
    private val servers = mutableListOf<FakeRelay>()

    @Before fun setUp() {
        try {
            WorkManager.initialize(context, Configuration.Builder().setMinimumLoggingLevel(Log.ERROR).build())
        } catch (_: IllegalStateException) {
            // already set up by an earlier test
        }
    }

    @After fun tearDown() { servers.forEach { it.close() } }

    private fun post(inSeconds: Long, relays: List<String> = listOf("wss://relay.example"), text: String = "hi"): ScheduledPost {
        val at = System.currentTimeMillis() / 1000 + inSeconds
        return ScheduledPost(NostrEvent.create(key.privkey, key.pubkey, 1, text, createdAt = at), relays)
    }

    private fun alarms() = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
    private fun work(id: String) = WorkManager.getInstance(context).getWorkInfosForUniqueWork("scheduled-post-$id").get()

    @Test fun savedPostHasAnAlarmAtItsTimeAndABackupJob() {
        val p = post(3600)
        assertTrue(ScheduledPosts.add(context, p))
        assertEquals(p, ScheduledPosts.get(context, p.event.id))
        assertEquals(listOf(p.event.created_at * 1000), alarms().map { it.triggerAtMs })
        assertEquals(listOf(WorkInfo.State.ENQUEUED), work(p.event.id).map { it.state })
    }

    @Test fun twoPostsKeepSeparateAlarms() {
        ScheduledPosts.add(context, post(3600, text = "one"))
        ScheduledPosts.add(context, post(7200, text = "two"))
        assertEquals(2, alarms().size)
    }

    @Test fun cancelTakesAwayPostAlarmAndJob() {
        val p = post(3600)
        ScheduledPosts.add(context, p)
        ScheduledPosts.cancel(context, p.event.id)
        assertNull(ScheduledPosts.get(context, p.event.id))
        assertTrue(alarms().isEmpty())
        assertTrue(work(p.event.id).all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test fun startingTheAppSetsLostAlarmsAgain() {
        val p = post(3600)
        ScheduledPosts.add(context, p)
        alarms().clear()
        ScheduledPosts.resume(context)
        assertEquals(1, alarms().size)
        assertEquals(1, work(p.event.id).size)
    }

    @Test fun listIsPerAccountSoonestFirst() {
        val late = post(7200, text = "late"); val soon = post(3600, text = "soon")
        ScheduledPosts.add(context, late); ScheduledPosts.add(context, soon)
        assertEquals(listOf("soon", "late"), ScheduledPosts.list(context, key.pubkey.toHex()).map { it.event.content })
        assertTrue(ScheduledPosts.list(context, "f".repeat(64)).isEmpty())
    }

    @Test fun nowhereToSendIsRefused() { assertFalse(ScheduledPosts.add(context, post(3600, relays = emptyList()))) }

    private fun deliver(relay: FakeRelay, p: ScheduledPost, signedIn: Boolean = true) = runBlocking {
        ScheduledPostWorker.deliver(relay.url, p.event, key.privkey.takeIf { signedIn }, key.pubkey.takeIf { signedIn })
    }
    private fun relay(answer: (String) -> List<String>) = FakeRelay(answer).also { servers += it }

    @Test fun acceptedPostCounts() {
        val p = post(-1)
        val r = relay { listOf("""["OK","${p.event.id}",true,""]""") }
        assertTrue(deliver(r, p))
        assertTrue(r.received.single().contains(p.event.id))
    }

    @Test fun relayThatAlreadyHasItCounts() {
        val p = post(-1)
        assertTrue(deliver(relay { listOf("""["OK","${p.event.id}",false,"duplicate: have it"]""") }, p))
    }

    @Test fun refusalDoesNotCount() {
        val p = post(-1)
        assertFalse(deliver(relay { listOf("""["OK","${p.event.id}",false,"blocked: no"]""") }, p))
    }

    @Test fun signsInWhenAskedAndSendsAgain() {
        val p = post(-1)
        var signedIn = false
        val r = relay { msg ->
            if (msg.startsWith("""["AUTH"""")) {
                signedIn = true
                val id = Regex(""""id":"([0-9a-f]{64})"""").find(msg)!!.groupValues[1]
                listOf("""["OK","$id",true,""]""")
            } else if (signedIn) listOf("""["OK","${p.event.id}",true,""]""")
            else listOf("""["AUTH","abc"]""", """["OK","${p.event.id}",false,"auth-required: sign in"]""")
        }
        assertTrue(deliver(r, p))
        assertEquals(3, r.received.size)
    }

    @Test fun signInRelayIsGivenUpOnWhenTheAccountIsNotSignedInHere() {
        val p = post(-1)
        assertFalse(deliver(relay { listOf("""["AUTH","abc"]""", """["OK","${p.event.id}",false,"auth-required: x"]""") }, p, signedIn = false))
    }

    @Test fun deadServerDoesNotCount() {
        val p = post(-1)
        val r = relay { emptyList() }
        r.close()
        assertFalse(deliver(r, p))
    }
}

/** Just enough of a WebSocket server to answer one client at a time. */
private class FakeRelay(private val answer: (String) -> List<String>) {
    private val socket = ServerSocket(0)
    val url = "ws://127.0.0.1:${socket.localPort}/"
    val received = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true) {
            try {
                while (true) socket.accept().use { c ->
                    val input = DataInputStream(c.getInputStream()); val out = c.getOutputStream()
                    var accept = ""
                    while (true) {
                        val line = buildString { while (true) { val b = input.read(); if (b == 10 || b < 0) break; if (b != 13) append(b.toChar()) } }
                        if (line.isEmpty()) break
                        if (line.startsWith("Sec-WebSocket-Key:", true)) accept = line.substringAfter(':').trim()
                    }
                    val hash = MessageDigest.getInstance("SHA-1").digest((accept + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: ${Base64.getEncoder().encodeToString(hash)}\r\n\r\n").toByteArray())
                    while (true) {
                        val op = input.readUnsignedByte() and 15
                        var len = input.readUnsignedByte() and 127
                        if (len == 126) len = input.readUnsignedShort()
                        val mask = ByteArray(4).also(input::readFully)
                        val data = ByteArray(len).also(input::readFully)
                        for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                        if (op != 1) break
                        val text = String(data)
                        received += text
                        answer(text).forEach { send(out, it) }
                    }
                }
            } catch (_: Exception) {
                // closed
            }
        }
    }

    private fun send(out: OutputStream, text: String) {
        val b = text.toByteArray()
        out.write(0x81)
        if (b.size < 126) out.write(b.size) else { out.write(126); out.write(b.size shr 8); out.write(b.size and 255) }
        out.write(b); out.flush()
    }

    fun close() = socket.close()
}
