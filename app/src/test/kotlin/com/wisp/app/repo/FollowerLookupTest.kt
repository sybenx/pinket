package com.wisp.app.repo

import com.wisp.app.nostr.NostrEvent
import com.wisp.app.nostr.RelayMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowerLookupTest {
    private val me = "a".repeat(64)
    private fun profile(c: Char, name: String) =
        NostrEvent("$c".repeat(64), "$c".repeat(64), 1L, 0, emptyList(), """{"name":"$name"}""", "")
    private fun stats(json: String) =
        (FollowerLookup.parse("""["EVENT","stats",{"kind":10000105,"content":${kotlinx.serialization.json.JsonPrimitive(json)}}]""") as RelayMessage.EventMsg).event

    @Test fun keepsServerOrderWithoutRepeatsOrThePersonThemself() {
        val r = FollowerLookup.result(me, listOf(profile('b', "Bea"), profile('a', "Me"), profile('c', "Cy"), profile('b', "Bea")), emptyList())
        assertEquals(listOf("Bea", "Cy"), r.profiles.map { it.name })
        assertNull(r.total)
    }

    @Test fun totalComesFromTheUnsignedStatsReply() {
        assertEquals(276236, FollowerLookup.result(me, listOf(profile('b', "Bea")), listOf(stats("""{"followers_count":276236}"""))).total)
    }

    @Test fun totalIsNeverLessThanTheRowsShown() {
        val rows = listOf(profile('b', "Bea"), profile('c', "Cy"))
        assertEquals(2, FollowerLookup.result(me, rows, listOf(stats("""{"followers_count":1}"""))).total)
    }

    @Test fun countingAsksOnlyForTheStats() {
        val r = FollowerLookup.requests(me, people = false)
        assertEquals(1, r.size); assertTrue("user_profile" in r[0])
        assertEquals(2, FollowerLookup.requests(me).size)
    }

    @Test fun nobodyFollowsIsAnAnswer() {
        val r = FollowerLookup.result(me, emptyList(), listOf(stats("""{"followers_count":0}""")))
        assertTrue(r.profiles.isEmpty()); assertEquals(0, r.total)
    }
}
