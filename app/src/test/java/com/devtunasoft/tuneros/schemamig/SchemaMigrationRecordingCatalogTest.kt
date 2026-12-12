package com.devtunasoft.tuneros.schemamig

import android.content.Context
import android.database.sqlite.SchemaMigFakeSqlite
import com.devtunasoft.tuneros.RecordingCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural migration coverage for [RecordingCatalog] (database v3).
 * Synthetic scratch data only: ids, titles and paths below are invented
 * fixtures mirroring the on-device leg-A2 repro seed
 * (`seed_old_dbs.py` in evidence/schema-migration-install), not real
 * recordings.
 *
 * Old shapes seeded here recreate exactly what a v1/v2 database held:
 *  - v2 = the v2 table from onUpgrade (id..failure_reason incl. file_path);
 *  - v1-with-file_path = v2 shape, user_version 1;
 *  - v1-without-file_path = v1 shape with no file_path column at all (the
 *    leg-A2 crash shape: the old INSERT..SELECT named file_path and died).
 */
class SchemaMigrationRecordingCatalogTest {
    companion object {
        private const val DB = "schema-mig-recordings.db"
        private const val TABLE = "recordings"

        private val V2_COLUMNS = listOf(
            "id", "title", "channel_id", "state", "started_epoch", "stopped_epoch",
            "bytes_written", "file_path", "failure_reason",
        )
        private val V1_NO_FILE_PATH_COLUMNS = listOf(
            "id", "title", "channel_id", "state", "started_epoch", "stopped_epoch",
            "bytes_written", "failure_reason",
        )
    }

    private fun v2Row(
        id: String,
        title: String,
        channelId: String,
        state: String,
        started: Long?,
        stopped: Long?,
        bytes: Long,
        filePath: String?,
        failureReason: String?,
    ): Map<String, Any?> = linkedMapOf(
        "id" to id, "title" to title, "channel_id" to channelId, "state" to state,
        "started_epoch" to started, "stopped_epoch" to stopped,
        "bytes_written" to bytes, "file_path" to filePath,
        "failure_reason" to failureReason,
    )

    private fun seedV2Row(row: Map<String, Any?>) {
        SchemaMigFakeSqlite.columns[TABLE] = V2_COLUMNS.toMutableList()
        SchemaMigFakeSqlite.table(TABLE) += LinkedHashMap(row)
    }

    private fun seedV1NoFilePathRow(row: Map<String, Any?>) {
        SchemaMigFakeSqlite.columns[TABLE] = V1_NO_FILE_PATH_COLUMNS.toMutableList()
        SchemaMigFakeSqlite.table(TABLE) += LinkedHashMap(row)
    }

    @Test
    fun sameVersionOpenPreservesRows() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        RecordingCatalog(ctx, DB).use { store ->
            assertTrue(store.tryInsertStart("rec-1", "Title 1", "ch-1", 100L))
        }
        // same version: reopen must not upgrade or drop rows
        SchemaMigFakeSqlite.markStoredVersion(DB, 3)
        val reopened = RecordingCatalog(ctx, DB)
        assertEquals(1, reopened.recent().size)
        assertEquals("rec-1", reopened.recent().first().id)
        assertEquals(0, SchemaMigFakeSqlite.upgradeCalls)
    }

    @Test
    fun upgradeFromVersionOnePreservesRows() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        RecordingCatalog(ctx, DB).use { store ->
            assertTrue(store.tryInsertStart("rec-2", "Title 2", "ch-2", 200L))
        }
        SchemaMigFakeSqlite.markStoredVersion(DB, 1)
        val reopened = RecordingCatalog(ctx, DB)
        assertEquals(1, reopened.recent().size)
        assertEquals("rec-2", reopened.recent().first().id)
        assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
    }

    /** The leg-A2 crash shape: v1 table without file_path must migrate, rows intact, file_path NULL. */
    @Test
    fun upgradeFromV1WithoutFilePathPreservesRowsWithNullPath() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        seedV1NoFilePathRow(
            linkedMapOf(
                "id" to "rec-mig-1", "title" to "Mig Show Alpha", "channel_id" to "ch-mig-1",
                "state" to "COMPLETED", "started_epoch" to 1796000000L,
                "stopped_epoch" to 1796001800L, "bytes_written" to 1048576L,
                "failure_reason" to null,
            ),
        )
        seedV1NoFilePathRow(
            linkedMapOf(
                "id" to "rec-mig-2", "title" to "Mig Show Bravo", "channel_id" to "ch-mig-2",
                "state" to "PARTIAL", "started_epoch" to 1796002000L,
                "stopped_epoch" to null, "bytes_written" to 2097152L,
                "failure_reason" to "Recorder process interrupted",
            ),
        )
        seedV1NoFilePathRow(
            linkedMapOf(
                "id" to "rec-mig-3", "title" to "Mig Show Charlie", "channel_id" to "ch-mig-3",
                "state" to "FAILED", "started_epoch" to null,
                "stopped_epoch" to 1796003000L, "bytes_written" to 0L,
                "failure_reason" to "No signal",
            ),
        )
        SchemaMigFakeSqlite.markStoredVersion(DB, 1)

        RecordingCatalog(ctx, DB).use { store ->
            assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
            assertEquals(1 to 3, SchemaMigFakeSqlite.lastUpgrade)
            val items = store.recent(100).associateBy { it.id }
            assertEquals(3, items.size)

            val alpha = items.getValue("rec-mig-1")
            assertEquals("Mig Show Alpha", alpha.title)
            assertEquals("ch-mig-1", alpha.channelId)
            assertEquals("COMPLETED", alpha.state)
            assertEquals(1796000000L, alpha.startedEpochSeconds)
            assertEquals(1796001800L, alpha.stoppedEpochSeconds)
            assertEquals(1048576L, alpha.bytesWritten)
            assertNull("absent file_path must migrate as NULL", alpha.storageLocation)
            assertNull(alpha.failureReason)
            assertTrue(!alpha.isProtected)

            val bravo = items.getValue("rec-mig-2")
            assertEquals("PARTIAL", bravo.state)
            assertEquals(2097152L, bravo.bytesWritten)
            assertNull(bravo.storageLocation)
            assertEquals("Recorder process interrupted", bravo.failureReason)

            val charlie = items.getValue("rec-mig-3")
            assertEquals("FAILED", charlie.state)
            assertNull(charlie.startedEpochSeconds)
            assertEquals("No signal", charlie.failureReason)
        }
        assertEquals(3, SchemaMigFakeSqlite.versions[DB])
        assertTrue(SchemaMigFakeSqlite.columns[TABLE]!!.contains("file_path"))
        assertTrue(SchemaMigFakeSqlite.columns[TABLE]!!.contains("protected"))
    }

    /** v1 WITH file_path (the other possible shipped shape): every value survives byte-identical. */
    @Test
    fun upgradeFromV1WithFilePathPreservesValuesExactly() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        val path = "/data/user/0/com.devtunasoft.tuneros/files/rec-mig1-1.ts"
        seedV2Row(
            v2Row(
                id = "rec-mig1-1", title = "Mig1 Show Alpha", channelId = "ch-mig1-1",
                state = "COMPLETED", started = 1796000000L, stopped = 1796001800L,
                bytes = 1048576L, filePath = path, failureReason = null,
            ),
        )
        seedV2Row(
            v2Row(
                id = "rec-mig1-2", title = "Mig1 Show Bravo", channelId = "ch-mig1-2",
                state = "FAILED", started = null, stopped = 1796003000L,
                bytes = 0L, filePath = null, failureReason = "No signal",
            ),
        )
        SchemaMigFakeSqlite.markStoredVersion(DB, 1)

        RecordingCatalog(ctx, DB).use { store ->
            assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
            assertEquals(1 to 3, SchemaMigFakeSqlite.lastUpgrade)
            val items = store.recent(100).associateBy { it.id }
            assertEquals(2, items.size)
            val one = items.getValue("rec-mig1-1")
            assertEquals("Mig1 Show Alpha", one.title)
            assertEquals("COMPLETED", one.state)
            assertEquals(path, one.storageLocation)
            assertNull(one.failureReason)
            assertTrue(!one.isProtected)
            val two = items.getValue("rec-mig1-2")
            assertNull(two.storageLocation)
            assertEquals("No signal", two.failureReason)
        }
        assertEquals(3, SchemaMigFakeSqlite.versions[DB])
    }

    /** v2 -> v3 leg must stay exactly as before: only `protected` is added (DEFAULT 0). */
    @Test
    fun upgradeFromV2PreservesValuesExactly() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        val path = "/data/user/0/com.devtunasoft.tuneros/files/rec-mig2-1.ts"
        seedV2Row(
            v2Row(
                id = "rec-mig2-1", title = "Mig2 Show Alpha", channelId = "ch-mig2-1",
                state = "COMPLETED", started = 1796010000L, stopped = 1796011800L,
                bytes = 3145728L, filePath = path, failureReason = null,
            ),
        )
        SchemaMigFakeSqlite.markStoredVersion(DB, 2)

        RecordingCatalog(ctx, DB).use { store ->
            assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
            assertEquals(2 to 3, SchemaMigFakeSqlite.lastUpgrade)
            // v2->v3 is a single ADD COLUMN; no table rebuild may run.
            assertEquals(1, SchemaMigFakeSqlite.alterAddColumnCalls)
            val only = store.recent(100).single()
            assertEquals("rec-mig2-1", only.id)
            assertEquals("Mig2 Show Alpha", only.title)
            assertEquals("ch-mig2-1", only.channelId)
            assertEquals("COMPLETED", only.state)
            assertEquals(1796010000L, only.startedEpochSeconds)
            assertEquals(1796011800L, only.stoppedEpochSeconds)
            assertEquals(3145728L, only.bytesWritten)
            assertEquals(path, only.storageLocation)
            assertNull(only.failureReason)
            assertTrue(!only.isProtected)
        }
        assertEquals(3, SchemaMigFakeSqlite.versions[DB])
    }

    /** Reopening an already-migrated v1-origin database must never re-run or corrupt the upgrade. */
    @Test
    fun repeatedUpgradeIsIdempotent() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        seedV1NoFilePathRow(
            linkedMapOf(
                "id" to "rec-mig-1", "title" to "Mig Show Alpha", "channel_id" to "ch-mig-1",
                "state" to "COMPLETED", "started_epoch" to 1796000000L,
                "stopped_epoch" to 1796001800L, "bytes_written" to 1048576L,
                "failure_reason" to null,
            ),
        )
        SchemaMigFakeSqlite.markStoredVersion(DB, 1)

        RecordingCatalog(ctx, DB).use { store ->
            assertEquals(1, store.recent(100).size)
        }
        assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
        assertEquals(3, SchemaMigFakeSqlite.versions[DB])

        // Second open at the stored v3: no upgrade, data intact.
        RecordingCatalog(ctx, DB).use { reopened ->
            assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
            val only = reopened.recent(100).single()
            assertEquals("rec-mig-1", only.id)
            assertNull(only.storageLocation)
            assertTrue(!only.isProtected)
        }
        assertEquals(1, SchemaMigFakeSqlite.table(TABLE).size)
        assertEquals(1, SchemaMigFakeSqlite.columns[TABLE]!!.count { it == "protected" })
        assertEquals(1, SchemaMigFakeSqlite.columns[TABLE]!!.count { it == "file_path" })
    }

    /** Fresh v3 create unchanged: full column set, insert/read round-trip, no upgrade. */
    @Test
    fun freshV3CreateUnchanged() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        RecordingCatalog(ctx, DB).use { store ->
            val columns = SchemaMigFakeSqlite.columns[TABLE]!!
            assertEquals(
                listOf(
                    "id", "title", "channel_id", "state", "started_epoch",
                    "stopped_epoch", "bytes_written", "file_path",
                    "failure_reason", "protected",
                ),
                columns,
            )
            assertTrue(store.tryInsertStart("rec-fresh-1", "Fresh Title", "ch-fresh-1", 300L))
            assertTrue(store.setProtected("rec-fresh-1", true) == 1)
            val got = store.recent(100).single()
            assertEquals("rec-fresh-1", got.id)
            assertEquals("Fresh Title", got.title)
            assertEquals("ch-fresh-1", got.channelId)
            assertEquals("RECORDING", got.state)
            assertEquals(300L, got.startedEpochSeconds)
            assertTrue(got.isProtected)
        }
        assertEquals(3, SchemaMigFakeSqlite.versions[DB])
        assertEquals(0, SchemaMigFakeSqlite.upgradeCalls)
        assertEquals(0, SchemaMigFakeSqlite.alterAddColumnCalls)
    }
}
