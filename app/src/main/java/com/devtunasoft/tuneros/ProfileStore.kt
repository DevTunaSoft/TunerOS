package com.devtunasoft.tuneros

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * A minimal, migration-safe store for user profiles.
 *
 * Only non-secret profile metadata is persisted (id, display name, creation time and an
 * optional theme label). Sensitive data such as provider keys, PINs and recordings are
 * never stored here, so a profile row cannot leak them.
 */
internal data class Profile(
    val id: String,
    val name: String,
    val createdAtEpochSeconds: Long,
    /** Optional theme label. Added in schema version 2; null on rows created by version 1. */
    val theme: String? = null,
)

internal class ProfileStore(
    context: Context,
    databaseName: String = qaDatabaseName ?: "profiles.db",
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, DB_VERSION) {

    companion object {
        /** QA runs point this at a scratch database. Production leaves it unset. */
        @Volatile
        var qaDatabaseName: String? = null

        /** Current schema version. Bump and add an ALTER in [onUpgrade] for every change. */
        const val DB_VERSION = 2
    }

    override fun onCreate(db: SQLiteDatabase) {
        // IF NOT EXISTS keeps a concurrent second helper from failing on a fresh database.
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS profiles(
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_epoch INTEGER NOT NULL,
                theme TEXT
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS profiles_name_idx ON profiles(name)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Migration-safe: only additive changes, never drop or rewrite the table.
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE profiles ADD COLUMN theme TEXT")
        }
    }

    /** Inserts [profile]. Returns false when the id already exists. */
    fun insert(profile: Profile): Boolean {
        val values = ContentValues().apply {
            put("id", profile.id)
            put("name", profile.name)
            put("created_epoch", profile.createdAtEpochSeconds)
            if (profile.theme == null) putNull("theme") else put("theme", profile.theme)
        }
        return writableDatabase.insertWithOnConflict(
            "profiles", null, values, SQLiteDatabase.CONFLICT_IGNORE,
        ) != -1L
    }

    /** Returns the profile with [id], or null when it is not stored. */
    fun get(id: String): Profile? =
        readableDatabase.query(
            "profiles",
            arrayOf("id", "name", "created_epoch", "theme"),
            "id=?",
            arrayOf(id),
            null, null, null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.toProfile()
        }

    /** Every profile, oldest first. */
    fun all(): List<Profile> =
        readableDatabase.query(
            "profiles",
            arrayOf("id", "name", "created_epoch", "theme"),
            null, null, null, null,
            "created_epoch, id",
        ).use { cursor ->
            val out = ArrayList<Profile>(cursor.count.coerceAtLeast(0))
            while (cursor.moveToNext()) out += cursor.toProfile()
            out
        }

    /** Renames the profile with [id]. Returns false when no row matched. */
    fun rename(id: String, name: String): Boolean {
        val values = ContentValues().apply { put("name", name) }
        return writableDatabase.update("profiles", values, "id=?", arrayOf(id)) == 1
    }

    /** Deletes the profile with [id]. Returns false when no row matched. */
    fun delete(id: String): Boolean =
        writableDatabase.delete("profiles", "id=?", arrayOf(id)) > 0

    /** Number of stored profiles. */
    fun count(): Long =
        android.database.DatabaseUtils.queryNumEntries(readableDatabase, "profiles")

    private fun android.database.Cursor.toProfile(): Profile {
        val themeIndex = getColumnIndexOrThrow("theme")
        val theme = if (isNull(themeIndex)) null else getString(themeIndex)
        return Profile(
            id = getString(getColumnIndexOrThrow("id")),
            name = getString(getColumnIndexOrThrow("name")),
            createdAtEpochSeconds = getLong(getColumnIndexOrThrow("created_epoch")),
            theme = theme,
        )
    }
}

// Compatibility aliases for callers that use the plural or "database" wording.
internal typealias ProfilesStore = ProfileStore
internal typealias ProfileDatabase = ProfileStore
internal typealias ProfilesDatabase = ProfileStore
internal typealias ProfilesDb = ProfileStore
