package com.devtunasoft.tuneros.schemamig

import android.content.Context
import android.database.sqlite.SchemaMigFakeSqlite
import com.devtunasoft.tuneros.RecordingScheduleEntry
import com.devtunasoft.tuneros.RecordingScheduleStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural migration coverage for [RecordingScheduleStore] (database v2,
 * created by PR #281's fake-SQLite stub pattern). Synthetic scratch data only:
 * ids, titles and secure source keys below are invented fixtures, not real
 * credentials, URLs or recordings.
 *
 * A v1 `schedules` table is the v2 table minus `series_rule_id`; [seedV1Row]
 * recreates it exactly as a v1 database would have held it, then the store is
 * reopened at version 2 so the real `onUpgrade` runs against it.
 */
class SchemaMigrationRecordingScheduleTest {
    companion object {
        private const val DB = "schema-mig-schedules.db"
        private const val TABLE = "schedules"

        private val V1_COLUMNS = listOf(
            "id", "title", "channel_id", "secure_source_key", "start_epoch",
            "end_epoch", "state", "exact_alarm", "last_error",
        )
    }

    private fun entry(
        id: String = "sched-1",
        secureSourceKey: String = "fixture-secure-key-1",
        seriesRuleId: String? = null,
        state: String = "SCHEDULED",
    ) = RecordingScheduleEntry(
        id = id,
        title = "Fixture title $id",
        channelId = "ch-$id",
        secureSourceKey = secureSourceKey,
        startEpochSeconds = 1_000L,
        endEpochSeconds = 2_000L,
        state = state,
        exactAlarm = true,
        lastError = null,
        seriesRuleId = seriesRuleId,
    )

    /**
     * Seed a row exactly as a v1 database (no `series_rule_id` column) held it,
     * simulating an install that predates v2. The stored version is left at the
     * helper's current version so the next open replays the upgrade path.
     */
    private fun seedV1Row(row: Map<String, Any?>) {
        SchemaMigFakeSqlite.columns[TABLE] = V1_COLUMNS.toMutableList()
        SchemaMigFakeSqlite.table(TABLE) += LinkedHashMap(row)
    }

    private fun v1Row(id: String, secureSourceKey: String): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "title" to "Fixture title $id",
        "channel_id" to "ch-$id",
        "secure_source_key" to secureSourceKey,
        "start_epoch" to 1_000L,
        "end_epoch" to 2_000L,
        "state" to "SCHEDULED",
        "exact_alarm" to 1,
        "last_error" to null,
    )

    @Test
    fun freshV2CreateHasSeriesRuleIdColumn() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        RecordingScheduleStore(ctx, DB).use { store ->
            val columns = SchemaMigFakeSqlite.columns[TABLE]
            assertTrue("v2 create must declare series_rule_id", columns!!.contains("series_rule_id"))
            assertTrue(store.insertIfAbsent(entry()))
            val got = store.get("sched-1")
            assertEquals("fixture-secure-key-1", got!!.secureSourceKey)
            assertNull(got.seriesRuleId)
        }
        assertEquals(2, SchemaMigFakeSqlite.versions[DB])
        assertEquals(0, SchemaMigFakeSqlite.upgradeCalls)
        assertEquals(0, SchemaMigFakeSqlite.alterAddColumnCalls)
    }

    @Test
    fun upgradeFromV1PreservesRowsAndSecureSourceKeyBytes() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        // Two v1 rows with distinct, byte-sensitive secure keys (padding, case, symbols).
        val keyA = "fxA-+/=9zQ=="
        val keyB = "fxB-xyz_/890"
        seedV1Row(v1Row("sched-a", keyA))
        seedV1Row(v1Row("sched-b", keyB))
        SchemaMigFakeSqlite.markStoredVersion(DB, 1)

        RecordingScheduleStore(ctx, DB).use { store ->
            assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
            assertEquals(1 to 2, SchemaMigFakeSqlite.lastUpgrade)
            assertEquals(1, SchemaMigFakeSqlite.alterAddColumnCalls)

            val a = store.get("sched-a")!!
            val b = store.get("sched-b")!!
            assertEquals(keyA, a.secureSourceKey)
            assertEquals(keyB, b.secureSourceKey)
            assertEquals("Fixture title sched-a", a.title)
            assertEquals("ch-sched-a", a.channelId)
            assertEquals(1_000L, a.startEpochSeconds)
            assertEquals(2_000L, a.endEpochSeconds)
            assertEquals("SCHEDULED", a.state)
            assertTrue(a.exactAlarm)
            assertNull(a.lastError)
            // The added column starts null: v1 rows carry no series-rule tag.
            assertNull(a.seriesRuleId)
            assertNull(b.seriesRuleId)
            // Pending set still reads both rows after the upgrade.
            assertEquals(2, store.pendingAfter(0L).size)
        }
        assertEquals(2, SchemaMigFakeSqlite.versions[DB])
    }

    @Test
    fun sameVersionReopenIsNoOpPreservingData() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        RecordingScheduleStore(ctx, DB).use { store ->
            assertTrue(store.insertIfAbsent(entry(seriesRuleId = "rule-keep")))
        }
        // Stored version is already 2: reopening must neither upgrade nor touch rows.
        RecordingScheduleStore(ctx, DB).use { reopened ->
            val got = reopened.get("sched-1")!!
            assertEquals("fixture-secure-key-1", got.secureSourceKey)
            assertEquals("rule-keep", got.seriesRuleId)
            assertEquals(1, reopened.pendingAfter(0L).size)
        }
        assertEquals(0, SchemaMigFakeSqlite.upgradeCalls)
        assertEquals(0, SchemaMigFakeSqlite.alterAddColumnCalls)
        assertEquals(1, SchemaMigFakeSqlite.table(TABLE).size)
    }

    @Test
    fun repeatedUpgradeInvocationIsIdempotent() {
        SchemaMigFakeSqlite.reset()
        val ctx = Context()
        seedV1Row(v1Row("sched-1", "fixture-secure-key-1"))
        SchemaMigFakeSqlite.markStoredVersion(DB, 1)

        // The initial open runs the real v1->v2 upgrade exactly once.
        RecordingScheduleStore(ctx, DB).use { store ->
            assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
            assertEquals(1, SchemaMigFakeSqlite.alterAddColumnCalls)
            val got = store.get("sched-1")!!
            assertEquals("fixture-secure-key-1", got.secureSourceKey)
            assertNull(got.seriesRuleId)
        }
        // A subsequent normal reopen is a no-op: the stored version is already
        // 2, so onUpgrade does not fire again and the row is untouched.
        // (A raw onUpgrade(1, 2) replay against the unguarded schedules store
        // still throws 'duplicate column name' — that is PR #285's defect,
        // intentionally not claimed fixed here; see the recordings-fix
        // evidence note.)
        RecordingScheduleStore(ctx, DB).use { reopened ->
            assertEquals(1, SchemaMigFakeSqlite.upgradeCalls)
            assertEquals(1, SchemaMigFakeSqlite.alterAddColumnCalls)
            assertEquals("fixture-secure-key-1", reopened.get("sched-1")!!.secureSourceKey)
        }
        assertEquals(1, SchemaMigFakeSqlite.table(TABLE).size)
        assertEquals(1, SchemaMigFakeSqlite.columns[TABLE]!!.count { it == "series_rule_id" })
    }
}
