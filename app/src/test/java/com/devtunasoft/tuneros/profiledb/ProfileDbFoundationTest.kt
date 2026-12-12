package com.devtunasoft.tuneros.profiledb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Deterministic JVM regression coverage for the profiles database foundation.
 *
 * These checks read the store source instead of opening a device database, so they
 * run in the normal unit-test JVM without Android SQLite. They pin the schema and
 * migration contract that later profile work builds on.
 */
class ProfileDbFoundationTest {
    private fun storeSource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val current = dir ?: return@repeat
            val candidate = File(current, "app/src/main/java/com/devtunasoft/tuneros/ProfileStore.kt")
            if (candidate.isFile) return candidate.readText()
            val moduleCandidate = File(current, "src/main/java/com/devtunasoft/tuneros/ProfileStore.kt")
            if (moduleCandidate.isFile) return moduleCandidate.readText()
            dir = current.parentFile
        }
        error("Cannot locate ProfileStore.kt")
    }

    @Test
    fun schemaCreatesProfilesTableWithIfNotExists() {
        val source = storeSource()
        assertTrue("profiles table must be created", source.contains("CREATE TABLE IF NOT EXISTS profiles"))
        assertTrue("primary key id required", source.contains("id TEXT PRIMARY KEY"))
        assertTrue("name column required", source.contains("name TEXT NOT NULL"))
        assertTrue("created_epoch column required", source.contains("created_epoch INTEGER NOT NULL"))
    }

    @Test
    fun migrationIsAdditive() {
        val source = storeSource()
        assertTrue("schema version must be at least 2", source.contains("DB_VERSION = 2"))
        assertTrue("migration must add the version-2 column", source.contains("ALTER TABLE profiles ADD COLUMN theme TEXT"))
        assertFalse("migration must not drop the table", source.contains("DROP TABLE", ignoreCase = true))
        assertFalse("migration must not delete rows", source.contains("DELETE FROM", ignoreCase = true))
    }

    @Test
    fun noCredentialColumnsOrLeakyDiagnostics() {
        // Pinning the contract, not prose: the KDoc legitimately says "never stored
        // here" next to the word "secret", so forbidden terms are checked where they
        // would actually persist or leak — column definitions and log calls.
        val source = storeSource().lowercase()
        for (forbidden in listOf("password", "token", "api_key", "apikey", "authorization", "credential")) {
            assertFalse(
                "profile schema must not define a $forbidden column",
                Regex("\\b$forbidden\\s+(text|integer|blob|real)").containsMatchIn(source),
            )
        }
        for (forbiddenCall in listOf("log.", "println")) {
            assertFalse(
                "profile store must not emit diagnostics ($forbiddenCall)",
                source.contains(forbiddenCall),
            )
        }
    }

    @Test
    fun qaScratchDatabaseHookPresent() {
        val source = storeSource()
        assertTrue("QA scratch hook required", source.contains("qaDatabaseName"))
    }
}
