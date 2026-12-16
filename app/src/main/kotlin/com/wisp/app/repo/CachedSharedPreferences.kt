package com.wisp.app.repo

import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers string reads from an EncryptedSharedPreferences file. Every
 * EncryptedSharedPreferences.getString decrypts the key and value, which costs
 * milliseconds; the feed reads the user's pubkey and wallet entry while it
 * composes, so uncached reads landed inside scroll frames.
 *
 * The cache is shared by file [name] across every instance in the process (the app
 * opens the same file from many repositories). Any write through any instance's
 * editor clears it. A generation counter stops a read that raced a write from
 * putting back the old value.
 */
class CachedSharedPreferences(
    private val name: String,
    private val delegate: SharedPreferences
) : SharedPreferences by delegate {

    private class FileCache {
        val values = ConcurrentHashMap<String, Any>()
        @Volatile var generation = 0L
    }

    private val cache: FileCache = caches.getOrPut(name) { FileCache() }

    override fun getString(key: String, defValue: String?): String? {
        val cached = cache.values[key]
        if (cached != null) return if (cached === NULL) defValue else cached as String
        val generation = cache.generation
        val value = delegate.getString(key, null)
        synchronized(cache) {
            if (cache.generation == generation) cache.values[key] = value ?: NULL
        }
        return value ?: defValue
    }

    override fun edit(): SharedPreferences.Editor = CachedEditor(delegate.edit())

    private fun invalidate() {
        synchronized(cache) {
            cache.generation++
            cache.values.clear()
        }
    }

    private inner class CachedEditor(
        private val editor: SharedPreferences.Editor
    ) : SharedPreferences.Editor by editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor { editor.putString(key, value); return this }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { editor.putStringSet(key, values); return this }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor { editor.putInt(key, value); return this }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor { editor.putLong(key, value); return this }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor { editor.putFloat(key, value); return this }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { editor.putBoolean(key, value); return this }
        override fun remove(key: String): SharedPreferences.Editor { editor.remove(key); return this }
        override fun clear(): SharedPreferences.Editor { editor.clear(); return this }

        override fun commit(): Boolean {
            val result = editor.commit()
            invalidate()
            return result
        }

        override fun apply() {
            editor.apply()
            invalidate()
        }
    }

    private companion object {
        val NULL = Any()
        val caches = ConcurrentHashMap<String, FileCache>()
    }
}
