package com.cloudstreampc.dex

import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/** In-memory SharedPreferences for plugins (settings last until the server restarts). */
object DexPrefs {
    private val all = ConcurrentHashMap<String, MemoryPrefs>()
    fun get(name: String): SharedPreferences = all.getOrPut(name) { MemoryPrefs() }
}

class MemoryPrefs : SharedPreferences {
    private val map = ConcurrentHashMap<String, Any>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getString(key: String?, defValue: String?): String? = if (key == null) defValue else (map[key] as? String) ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = if (key == null) defValue else (map[key] as? Boolean) ?: defValue
    override fun getInt(key: String?, defValue: Int): Int = if (key == null) defValue else (map[key] as? Int) ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = if (key == null) defValue else (map[key] as? Long) ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = if (key == null) defValue else (map[key] as? Float) ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? = if (key == null) defValues else (map[key] as? Set<String>) ?: defValues
    override fun getAll(): Map<String, Any?> = HashMap(map)
    override fun contains(key: String?) = key != null && map.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) { if (listener != null) listeners += listener }
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) { listeners -= listener }

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val puts = HashMap<String, Any?>()
        private var clear = false
        private fun put(k: String?, v: Any?) = apply { if (k != null) puts[k] = v }
        override fun putString(key: String?, value: String?) = put(key, value)
        override fun putBoolean(key: String?, value: Boolean) = put(key, value)
        override fun putInt(key: String?, value: Int) = put(key, value)
        override fun putLong(key: String?, value: Long) = put(key, value)
        override fun putFloat(key: String?, value: Float) = put(key, value)
        override fun putStringSet(key: String?, values: Set<String>?) = put(key, values)
        override fun remove(key: String?) = put(key, null)
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean {
            if (clear) map.clear()
            puts.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            puts.keys.forEach { k -> listeners.forEach { runCatching { it.onSharedPreferenceChanged(this@MemoryPrefs, k) } } }
            return true
        }
        override fun apply() { commit() }
    }
}
