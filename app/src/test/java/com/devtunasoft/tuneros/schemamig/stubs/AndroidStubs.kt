// Schema-migration deterministic JVM stubs for RecordingCatalog.
// Synthetic scratch data only.
package android.database.sqlite

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import java.util.concurrent.ConcurrentHashMap

object SchemaMigFakeSqlite {
    val rows = LinkedHashMap<String, MutableList<MutableMap<String, Any?>>>()
    val versions = ConcurrentHashMap<String, Int>()
    var createCalls = 0
        private set
    var upgradeCalls = 0
        private set
    var lastUpgrade: Pair<Int, Int>? = null
        private set

    fun reset() {
        rows.clear()
        versions.clear()
        createCalls = 0
        upgradeCalls = 0
        lastUpgrade = null
    }

    fun table(name: String): MutableList<MutableMap<String, Any?>> =
        rows.getOrPut(name) { ArrayList() }

    fun noteCreate() { createCalls++ }
    fun noteUpgrade(old: Int, new: Int) {
        upgradeCalls++
        lastUpgrade = old to new
    }

    fun markStoredVersion(name: String, version: Int) { versions[name] = version }
}

open class SQLiteDatabase internal constructor(private val qaName: String) : AutoCloseable {
    companion object { const val CONFLICT_IGNORE = 4 }

    private val table get() = SchemaMigFakeSqlite.table("recordings")

    fun execSQL(sql: String) {
        if (sql.contains("CREATE", ignoreCase = true)) SchemaMigFakeSqlite.noteCreate()
    }

    fun insertWithOnConflict(table: String, nullColumnHack: String?, values: ContentValues, conflict: Int): Long {
        check(table == "recordings")
        val row = LinkedHashMap(values.snapshot())
        val id = row["id"]?.toString() ?: error("no id")
        if (this.table.any { it["id"] == id }) return -1L
        this.table += row
        return this.table.size.toLong()
    }

    fun update(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?): Int {
        check(table == "recordings")
        var changed = 0
        for (row in this.table) {
            if (matches(row, whereClause, whereArgs)) {
                row.putAll(values.snapshot())
                changed++
            }
        }
        return changed
    }

    fun delete(table: String, whereClause: String?, whereArgs: Array<String>?): Int {
        check(table == "recordings")
        val before = this.table.size
        this.table.removeAll { matches(it, whereClause, whereArgs) }
        return before - this.table.size
    }

    fun query(
        table: String,
        columns: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        groupBy: String?,
        having: String?,
        orderBy: String?,
        limit: String?,
    ): Cursor {
        check(table == "recordings")
        var selected = this.table.filter { matches(it, selection, selectionArgs) }.toMutableList()
        if (orderBy?.contains("started_epoch", ignoreCase = true) == true && orderBy.contains("DESC", ignoreCase = true)) {
            selected.sortWith(compareByDescending<MutableMap<String, Any?>> { num(it["started_epoch"]) })
        }
        val capped = if (limit == null) selected else selected.take(limit.toInt())
        val names = columns?.toList() ?: this.table.firstOrNull()?.keys?.toList() ?: emptyList()
        return SchemaMigCursor(names, capped.map { row -> names.map { row[it] } })
    }

    private fun matches(row: Map<String, Any?>, where: String?, args: Array<String>?): Boolean {
        if (where.isNullOrBlank()) return true
        return when (where) {
            "id=?" -> row["id"] == args?.get(0)
            "id=? AND state='RECORDING'" -> row["id"] == args?.get(0) && row["state"] == "RECORDING"
            "state=?" -> row["state"] == args?.get(0)
            else -> throw IllegalArgumentException("schema-mig stub does not model: $where")
        }
    }

    private fun num(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: 0L
        null -> 0L
        else -> 0L
    }

    override fun close() = Unit
}

abstract class SQLiteOpenHelper(
    context: Context,
    databaseName: String?,
    factory: SQLiteDatabase.CursorFactory?,
    private val qaVersion: Int,
) : AutoCloseable {
    private val qaName = databaseName ?: "recordings-default.db"
    private val db = SQLiteDatabase(qaName)

    val writableDatabase: SQLiteDatabase get() = db
    val readableDatabase: SQLiteDatabase get() = db

    init {
        val stored = SchemaMigFakeSqlite.versions[qaName]
        if (stored == null) {
            onCreate(db)
            SchemaMigFakeSqlite.versions[qaName] = qaVersion
        } else if (stored != qaVersion) {
            onUpgrade(db, stored, qaVersion)
            SchemaMigFakeSqlite.noteUpgrade(stored, qaVersion)
            SchemaMigFakeSqlite.versions[qaName] = qaVersion
        }
    }

    open fun onCreate(db: SQLiteDatabase) = Unit
    open fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    override fun close() = db.close()
}

class ContentValues {
    private val values = LinkedHashMap<String, Any?>()
    fun put(key: String, value: String?) { values[key] = value }
    fun put(key: String, value: Long?) { values[key] = value }
    fun put(key: String, value: Int?) { values[key] = value }
    fun putNull(key: String) { values[key] = null }
    internal fun snapshot(): Map<String, Any?> = LinkedHashMap(values)
}

class SchemaMigCursor(private val names: List<String>, private val data: List<List<Any?>>) : Cursor {
    private var position = -1
    override val count: Int get() = data.size
    override fun moveToFirst(): Boolean { position = 0; return data.isNotEmpty() }
    override fun moveToNext(): Boolean { position++; return position < data.size }
    override fun isNull(index: Int): Boolean = data[position][index] == null
    override fun getString(index: Int): String = data[position][index]?.toString().orEmpty()
    override fun getLong(index: Int): Long = when (val v = data[position][index]) {
        is Number -> v.toLong(); is String -> v.toLong(); else -> 0L
    }
    override fun getInt(index: Int): Int = when (val v = data[position][index]) {
        is Number -> v.toInt(); is String -> v.toInt(); else -> 0
    }
    override fun getColumnIndexOrThrow(name: String): Int {
        val idx = names.indexOf(name)
        if (idx < 0) throw IllegalArgumentException(name)
        return idx
    }
    override fun close() = Unit
}
