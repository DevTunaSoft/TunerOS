// Schema-migration deterministic JVM stubs for RecordingCatalog and RecordingScheduleStore.
// Synthetic scratch data only.
package android.database.sqlite

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import java.util.concurrent.ConcurrentHashMap

object SchemaMigFakeSqlite {
    val rows = LinkedHashMap<String, MutableList<MutableMap<String, Any?>>>()
    val versions = ConcurrentHashMap<String, Int>()

    /** Column names per table, in declaration order. Seeded by CREATE TABLE / ALTER TABLE ADD COLUMN. */
    val columns = LinkedHashMap<String, MutableList<String>>()
    var createCalls = 0
        private set
    var upgradeCalls = 0
        private set
    var lastUpgrade: Pair<Int, Int>? = null
        private set
    var alterAddColumnCalls = 0
        private set

    fun reset() {
        rows.clear()
        versions.clear()
        columns.clear()
        createCalls = 0
        upgradeCalls = 0
        lastUpgrade = null
        alterAddColumnCalls = 0
    }

    fun table(name: String): MutableList<MutableMap<String, Any?>> =
        rows.getOrPut(name) { ArrayList() }

    fun noteCreate() { createCalls++ }
    fun noteUpgrade(old: Int, new: Int) {
        upgradeCalls++
        lastUpgrade = old to new
    }

    fun markStoredVersion(name: String, version: Int) { versions[name] = version }

    /** Record a CREATE TABLE's columns (first token of each interior line) if not already known. */
    fun noteTableSchema(sql: String) {
        val tableMatch = Regex("""CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([A-Za-z_][A-Za-z0-9_]*)""", RegexOption.IGNORE_CASE)
            .find(sql) ?: return
        val table = tableMatch.groupValues[1]
        if (columns.containsKey(table)) return
        val body = sql.substringAfter('(', sql).substringBeforeLast(')')
        val cols = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
            .map { it.substringBefore(' ').substringBefore('(').trim().trim('"', '`', '[', ']') }
            .filter { it.isNotEmpty() }
        if (cols.isNotEmpty()) columns[table] = cols.toMutableList()
    }

    /**
     * Model `ALTER TABLE <t> ADD COLUMN <c> ...`: fails exactly like SQLite when the
     * column already exists ("duplicate column name"), unless the caller guarded it.
     * On success every existing row gains the new column as null, preserving all data.
     */
    fun noteAlterAddColumn(sql: String) {
        val m = Regex("""ALTER\s+TABLE\s+([A-Za-z_][A-Za-z0-9_]*)\s+ADD\s+COLUMN\s+([A-Za-z_][A-Za-z0-9_]*)""", RegexOption.IGNORE_CASE)
            .find(sql) ?: return
        alterAddColumnCalls++
        val table = m.groupValues[1]
        val column = m.groupValues[2]
        val cols = columns.getOrPut(table) { mutableListOf() }
        check(column !in cols) { "duplicate column name: $column" }
        cols += column
        for (row in table(table)) {
            if (column !in row) row[column] = null
        }
    }
}

open class SQLiteDatabase internal constructor(private val qaName: String) : AutoCloseable {
    companion object { const val CONFLICT_IGNORE = 4 }

    /** Platform shape used by SQLiteOpenHelper's constructor signature. */
    open class CursorFactory

    fun execSQL(sql: String) {
        if (sql.contains("CREATE", ignoreCase = true)) SchemaMigFakeSqlite.noteCreate()
        if (sql.contains("CREATE TABLE", ignoreCase = true)) SchemaMigFakeSqlite.noteTableSchema(sql)
        if (sql.contains("ALTER TABLE", ignoreCase = true) &&
            sql.contains("ADD COLUMN", ignoreCase = true)
        ) {
            SchemaMigFakeSqlite.noteAlterAddColumn(sql)
        }
        // Legacy recordings v1->v2 rebuild: CREATE recordings_v2 (schema noted
        // above), INSERT INTO recordings_v2 ... SELECT ... FROM recordings,
        // DROP TABLE recordings, ALTER TABLE recordings_v2 RENAME TO recordings.
        // Model the net effect, with SQLite's real failure mode: any plain
        // column named in the SELECT list that the source table does not
        // declare (and is not supplied as `NULL AS <col>`) aborts the whole
        // statement ("no such column: <col>"), matching the device crash.
        if (sql.contains("INSERT INTO recordings_v2", ignoreCase = true)) {
            val sourceColumns = SchemaMigFakeSqlite.columns["recordings"] ?: emptyList()
            val selectTail = sql.substringAfter("SELECT", sql)
                .substringBefore("FROM recordings", sql)
            for (raw in selectTail.split(',')) {
                val expr = raw.trim()
                if (expr.isEmpty() || expr.startsWith("NULL", ignoreCase = true)) continue
                val column = expr.substringBefore(' ').trim().trim('"', '`', '[', ']')
                check(column in sourceColumns) { "no such column: $column" }
            }
            val src = SchemaMigFakeSqlite.table("recordings").map { LinkedHashMap(it) }
            // Absent nullable tail columns arrive as NULL AS <col>: the rebuilt
            // rows gain those keys with null values, exactly as SQLite fills them.
            val targetColumns = SchemaMigFakeSqlite.columns["recordings_v2"] ?: emptyList()
            for (row in src) {
                for (col in targetColumns) {
                    if (col !in row) row[col] = null
                }
            }
            SchemaMigFakeSqlite.rows["recordings_v2"] = src.toMutableList()
        }
        if (sql.contains("DROP TABLE recordings", ignoreCase = true)) {
            SchemaMigFakeSqlite.rows.remove("recordings")
            SchemaMigFakeSqlite.columns.remove("recordings")
        }
        if (sql.contains("RENAME TO recordings", ignoreCase = true)) {
            val moved = SchemaMigFakeSqlite.rows.remove("recordings_v2") ?: mutableListOf()
            SchemaMigFakeSqlite.rows["recordings"] = moved
            val v2cols = SchemaMigFakeSqlite.columns.remove("recordings_v2")
            if (v2cols != null) SchemaMigFakeSqlite.columns["recordings"] = v2cols
        }
        // CREATE INDEX statements are recorded above and otherwise no-ops here:
        // this fake models row maps, not SQL execution.
    }

    fun rawQuery(sql: String, selectionArgs: Array<String>?): Cursor {
        // pragma_table_probe forms used by guarded upgrades:
        //  - SELECT COUNT(*) FROM pragma_table_info(?) WHERE name=?
        //  - SELECT name FROM pragma_table_info(?)   (full column list)
        val probe = Regex("""pragma_table_info\(\?\)""", RegexOption.IGNORE_CASE).find(sql)
        if (probe != null) {
            val args = selectionArgs ?: emptyArray()
            val table = args.getOrNull(0) ?: ""
            val declared = SchemaMigFakeSqlite.columns[table] ?: emptyList()
            val columnArg = if (sql.contains("WHERE name=?", ignoreCase = true)) args.getOrNull(1) else null
            if (columnArg != null) {
                val exists = columnArg in declared
                return SchemaMigCursor(listOf("COUNT(*)"), listOf(listOf(if (exists) 1L else 0L)))
            }
            return SchemaMigCursor(listOf("name"), declared.map { listOf<Any?>(it) })
        }
        throw IllegalArgumentException("schema-mig stub does not model rawQuery: $sql")
    }

    fun insertWithOnConflict(table: String, nullColumnHack: String?, values: ContentValues, conflict: Int): Long {
        val rows = SchemaMigFakeSqlite.table(table)
        val row = LinkedHashMap(values.snapshot())
        val id = row["id"]?.toString() ?: error("no id")
        if (rows.any { it["id"] == id }) return -1L
        SchemaMigFakeSqlite.columns[table]?.forEach { col -> if (col !in row) row[col] = null }
        rows += row
        return rows.size.toLong()
    }

    fun update(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?): Int {
        val rows = SchemaMigFakeSqlite.table(table)
        var changed = 0
        for (row in rows) {
            if (matches(table, row, whereClause, whereArgs)) {
                row.putAll(values.snapshot())
                changed++
            }
        }
        return changed
    }

    fun delete(table: String, whereClause: String?, whereArgs: Array<String>?): Int {
        val rows = SchemaMigFakeSqlite.table(table)
        val before = rows.size
        rows.removeAll { matches(table, it, whereClause, whereArgs) }
        return before - rows.size
    }

    fun query(
        table: String,
        columns: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        groupBy: String?,
        having: String?,
        orderBy: String?,
        limit: String? = null,
    ): Cursor {
        val all = SchemaMigFakeSqlite.table(table)
        var selected = all.filter { matches(table, it, selection, selectionArgs) }.toMutableList()
        if (orderBy?.contains("started_epoch", ignoreCase = true) == true && orderBy.contains("DESC", ignoreCase = true)) {
            selected.sortWith(compareByDescending<MutableMap<String, Any?>> { num(it["started_epoch"]) })
        }
        if (orderBy != null && orderBy.contains("start_epoch", ignoreCase = true)) {
            selected.sortWith(compareBy<MutableMap<String, Any?>> { num(it["start_epoch"]) }.thenBy { it["id"]?.toString() ?: "" })
        }
        if (orderBy == "id" || orderBy == "id ASC") {
            selected.sortBy { it["id"]?.toString() ?: "" }
        }
        val capped = if (limit == null) selected else selected.take(limit.toInt())
        val names = columns?.toList()
            ?: SchemaMigFakeSqlite.columns[table]?.toList()
            ?: capped.firstOrNull()?.keys?.toList() ?: emptyList()
        return SchemaMigCursor(names, capped.map { row -> names.map { row[it] } })
    }

    private fun matches(table: String, row: Map<String, Any?>, where: String?, args: Array<String>?): Boolean {
        if (where.isNullOrBlank()) return true
        val a = args ?: emptyArray()
        return when (where) {
            "id=?" -> row["id"] == a[0]
            "id=? AND state='RECORDING'" -> row["id"] == a[0] && row["state"] == "RECORDING"
            "state=?" -> row["state"] == a[0]
            "id=? AND state=?" -> row["id"] == a[0] && row["state"] == a[1]
            "id=? AND secure_source_key=? AND state IN ('PREPARING','RECOVERING')" ->
                row["id"] == a[0] && row["secure_source_key"] == a[1] &&
                    (row["state"] == "PREPARING" || row["state"] == "RECOVERING")
            "id=? AND secure_source_key=? AND state='RECOVERING'" ->
                row["id"] == a[0] && row["secure_source_key"] == a[1] && row["state"] == "RECOVERING"
            "id=? AND state=? AND secure_source_key=?" ->
                row["id"] == a[0] && row["state"] == a[1] && row["secure_source_key"] == a[2]
            "state=? AND end_epoch>?" ->
                row["state"] == a[0] && num(row["end_epoch"]) > (a[1].toLongOrNull() ?: 0L)
            "state=? AND end_epoch>? AND (start_epoch>? OR (start_epoch=? AND id>?))" ->
                row["state"] == a[0] && num(row["end_epoch"]) > (a[1].toLongOrNull() ?: 0L) &&
                    (num(row["start_epoch"]) > (a[2].toLongOrNull() ?: 0L) ||
                        (num(row["start_epoch"]) == (a[3].toLongOrNull() ?: 0L) &&
                            (row["id"]?.toString() ?: "") > a[4]))
            "state IN ('PREPARING','RECOVERING')" ->
                row["state"] == "PREPARING" || row["state"] == "RECOVERING"
            "state IN ('PREPARING','RECOVERING') AND id>?" ->
                (row["state"] == "PREPARING" || row["state"] == "RECOVERING") &&
                    (row["id"]?.toString() ?: "") > a[0]
            "state IN ('PREPARING','RECOVERING','SCHEDULED','STARTED') AND id<>? AND start_epoch<? AND end_epoch>?" ->
                (row["state"] in setOf("PREPARING", "RECOVERING", "SCHEDULED", "STARTED")) &&
                    row["id"] != a[0] &&
                    num(row["start_epoch"]) < (a[1].toLongOrNull() ?: 0L) &&
                    num(row["end_epoch"]) > (a[2].toLongOrNull() ?: 0L)
            "series_rule_id=?" -> row["series_rule_id"] == a[0]
            else -> throw IllegalArgumentException("schema-mig stub does not model: $where (table=$table)")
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
