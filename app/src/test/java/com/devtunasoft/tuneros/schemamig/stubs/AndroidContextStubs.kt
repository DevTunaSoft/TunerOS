package android.content

open class Context {
    open val applicationContext: Context get() = this
}

class ContentValues {
    private val values = LinkedHashMap<String, Any?>()
    fun put(key: String, value: String?) { values[key] = value }
    fun put(key: String, value: Long?) { values[key] = value }
    fun put(key: String, value: Int?) { values[key] = value }
    fun putNull(key: String) { values[key] = null }
    internal fun snapshot(): Map<String, Any?> = LinkedHashMap(values)
}
