package android.database

interface Cursor : AutoCloseable {
    val count: Int
    fun moveToFirst(): Boolean
    fun moveToNext(): Boolean
    fun isNull(index: Int): Boolean
    fun getString(index: Int): String
    fun getLong(index: Int): Long
    fun getInt(index: Int): Int
    fun getColumnIndexOrThrow(name: String): Int
    override fun close()
}
