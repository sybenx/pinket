package com.wisp.app.repo

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class CachedSharedPreferencesTest {

    /** In-memory stand-in for an EncryptedSharedPreferences file; counts reads. */
    private class MapPrefs(val values: MutableMap<String, Any?> = mutableMapOf()) : SharedPreferences {
        var stringReads = 0
        override fun getString(key: String, defValue: String?): String? {
            stringReads++
            return values[key] as String? ?: defValue
        }
        override fun getAll(): MutableMap<String, *> = values
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int) = defValue
        override fun getLong(key: String, defValue: Long) = defValue
        override fun getFloat(key: String, defValue: Float) = defValue
        override fun getBoolean(key: String, defValue: Boolean) = defValue
        override fun contains(key: String) = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val pending = mutableMapOf<String, Any?>()
            var clear = false
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = this
            override fun putInt(key: String, value: Int) = this
            override fun putLong(key: String, value: Long) = this
            override fun putFloat(key: String, value: Float) = this
            override fun putBoolean(key: String, value: Boolean) = this
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { clear = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clear) values.clear()
                pending.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
            }
        }
    }

    private fun fileName() = "test_" + UUID.randomUUID()

    @Test
    fun repeatReadsDoNotHitTheStore() {
        val store = MapPrefs(mutableMapOf("pubkey" to "abc"))
        val prefs = CachedSharedPreferences(fileName(), store)
        repeat(5) { assertEquals("abc", prefs.getString("pubkey", null)) }
        assertEquals(1, store.stringReads)
    }

    @Test
    fun missingValueIsRememberedAndDefaultStillApplies() {
        val store = MapPrefs()
        val prefs = CachedSharedPreferences(fileName(), store)
        assertNull(prefs.getString("nwc_uri", null))
        assertEquals("fallback", prefs.getString("nwc_uri", "fallback"))
        assertEquals(1, store.stringReads)
    }

    @Test
    fun writeThroughAnotherInstanceOfTheSameFileIsSeen() {
        val name = fileName()
        val store = MapPrefs(mutableMapOf("pubkey" to "old"))
        val reader = CachedSharedPreferences(name, store)
        val writer = CachedSharedPreferences(name, store)
        assertEquals("old", reader.getString("pubkey", null))

        writer.edit().putString("pubkey", "new").apply()
        assertEquals("new", reader.getString("pubkey", null))

        writer.edit().remove("pubkey").commit()
        assertNull(reader.getString("pubkey", null))

        writer.edit().putString("pubkey", "again").apply()
        writer.edit().clear().apply()
        assertNull(reader.getString("pubkey", null))
    }

    @Test
    fun differentFilesDoNotShareValues() {
        val a = CachedSharedPreferences(fileName(), MapPrefs(mutableMapOf("nwc_uri" to "a")))
        val b = CachedSharedPreferences(fileName(), MapPrefs(mutableMapOf("nwc_uri" to "b")))
        assertEquals("a", a.getString("nwc_uri", null))
        assertEquals("b", b.getString("nwc_uri", null))
    }
}
