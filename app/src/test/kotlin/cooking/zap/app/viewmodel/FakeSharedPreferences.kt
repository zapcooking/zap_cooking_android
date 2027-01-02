package cooking.zap.app.viewmodel

import android.content.SharedPreferences

/** A preferences file in memory. [edits] counts writes, so a read can be shown to write nothing. */
internal class FakeSharedPreferences(
    /** As Android's encrypted ones do: an entry that is given null stays, without a value. */
    private val keepsNulls: Boolean = false,
) : SharedPreferences {
    val values = HashMap<String, Any?>()
    var edits = 0

    override fun getAll(): MutableMap<String, *> = HashMap(values)
    override fun getString(key: String, defValue: String?): String? = values[key] as String? ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?) = (values[key] as Set<String>?)?.toMutableSet() ?: defValues
    override fun getInt(key: String, defValue: Int): Int = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long): Long = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
    override fun contains(key: String): Boolean = key in values
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, Any?>()
        private val removed = HashSet<String>()
        private var clear = false
        private fun put(key: String, value: Any?) = apply { removed -= key; changes[key] = value }
        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, values: MutableSet<String>?) = put(key, values)
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun remove(key: String) = apply { changes -= key; removed += key }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean {
            edits++
            if (clear) values.clear()
            values -= removed
            for ((k, v) in changes) if (v == null && !keepsNulls) values.remove(k) else values[k] = v
            return true
        }
        override fun apply() { commit() }
    }
}
