package com.devtunasoft.tuneros.schemamig

import android.content.Context
import android.database.sqlite.SchemaMigFakeSqlite
import com.devtunasoft.tuneros.RecordingCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SchemaMigrationRecordingCatalogTest {
    companion object {
        private const val DB = "schema-mig-recordings.db"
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
}
