package android.content

interface SharedPreferences {
    fun getString(key: String?, defValue: String?): String?
    fun getBoolean(key: String?, defValue: Boolean): Boolean
    fun getInt(key: String?, defValue: Int): Int
    fun getLong(key: String?, defValue: Long): Long
    fun getFloat(key: String?, defValue: Float): Float
    fun getStringSet(key: String?, defValues: Set<String>?): Set<String>?
    fun getAll(): Map<String, Any?>
    fun contains(key: String?): Boolean
    fun edit(): Editor
    fun registerOnSharedPreferenceChangeListener(listener: OnSharedPreferenceChangeListener?)
    fun unregisterOnSharedPreferenceChangeListener(listener: OnSharedPreferenceChangeListener?)

    interface Editor {
        fun putString(key: String?, value: String?): Editor
        fun putBoolean(key: String?, value: Boolean): Editor
        fun putInt(key: String?, value: Int): Editor
        fun putLong(key: String?, value: Long): Editor
        fun putFloat(key: String?, value: Float): Editor
        fun putStringSet(key: String?, values: Set<String>?): Editor
        fun remove(key: String?): Editor
        fun clear(): Editor
        fun commit(): Boolean
        fun apply()
    }

    interface OnSharedPreferenceChangeListener {
        fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?)
    }
}
