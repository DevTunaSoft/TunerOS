package com.devtunasoft.tuneros.profiledb

import com.devtunasoft.tuneros.FavoriteChannelStore
import com.devtunasoft.tuneros.core.FavoritesNamespace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * In-memory [FavoriteChannelStore.Storage]: one map standing in for one preference
 * file. [migrate]* applies copy+remove together only when the commit is allowed to
 * succeed, mirroring a single SharedPreferences editor commit.
 */
private class FakeFavoritesStorage(var failMigrate: Boolean = false) : FavoriteChannelStore.Storage {
    val values = LinkedHashMap<String, Set<String>>()
    var migrateCalls = 0
        private set

    override fun read(key: String): Set<String>? = values[key]?.toSet()

    override fun write(key: String, ids: Set<String>): Boolean {
        values[key] = ids.toSet()
        return true
    }

    override fun remove(key: String): Boolean = values.remove(key) != null

    override fun migrate(defaultKey: String, copy: Set<String>?, removeLegacy: Boolean): Boolean {
        migrateCalls++
        if (failMigrate) return false
        if (copy != null) values[defaultKey] = copy.toSet()
        if (removeLegacy) values.remove(FavoritesNamespace.LEGACY_KEY)
        return true
    }
}

/**
 * App-JVM coverage for the per-profile favorites store over a fake preference
 * storage seam — the same isolated-harness pattern as `ProfileSelectionPersistenceTest`
 * (compiles only the favorites sources; run via `run_w2prof_jvm_tests.sh`).
 *
 * The migration contract under test: the legacy global set lands in the default
 * profile exactly once, repeated loads never duplicate or resurrect it, switching
 * profiles switches the visible set, and malformed profile ids fall back to the
 * default profile's set without crashing.
 */
class FavoriteChannelStoreTest {
    private fun store(storage: FakeFavoritesStorage, profileId: String? = null) =
        FavoriteChannelStore(storage, profileId)

    @Test fun legacySetMigratesIntoDefaultProfileOnFirstLoad() {
        val storage = FakeFavoritesStorage()
        storage.values[FavoritesNamespace.LEGACY_KEY] = setOf("a", "b")

        assertEquals(setOf("a", "b"), store(storage).load())
        assertEquals(setOf("a", "b"), storage.values["favorite_channel_ids:default"])
        assertNull("legacy key must be removed after migration", storage.values[FavoritesNamespace.LEGACY_KEY])
    }

    @Test fun migrationIsIdempotentAcrossRepeatedLoadsAndRestarts() {
        val storage = FakeFavoritesStorage()
        storage.values[FavoritesNamespace.LEGACY_KEY] = setOf("a", "b")

        val first = store(storage).load()
        // Simulated restarts: fresh store instances over the same stored state.
        val second = store(storage).load()
        val third = store(storage).load()

        assertEquals(setOf("a", "b"), first)
        assertEquals(first, second)
        assertEquals(first, third)
        assertEquals(1, storage.migrateCalls)
        assertEquals(setOf("a", "b"), storage.values["favorite_channel_ids:default"])
    }

    @Test fun nonDefaultProfileLoadDoesNotTriggerMigration() {
        val storage = FakeFavoritesStorage()
        storage.values[FavoritesNamespace.LEGACY_KEY] = setOf("a", "b")

        // The migration is scoped to the default profile's first load; a kid
        // profile opened first must see its own (empty) set, not steal the legacy set.
        assertTrue(store(storage, "kids").load().isEmpty())
        assertEquals(0, storage.migrateCalls)
        assertEquals(setOf("a", "b"), storage.values[FavoritesNamespace.LEGACY_KEY])

        // ... and the default profile still receives it afterwards, exactly once.
        assertEquals(setOf("a", "b"), store(storage).load())
        assertEquals(1, storage.migrateCalls)
    }

    @Test fun existingDefaultSetWinsOverSurvivingLegacyKey() {
        val storage = FakeFavoritesStorage()
        storage.values[FavoritesNamespace.LEGACY_KEY] = setOf("old")
        storage.values["favorite_channel_ids:default"] = setOf("new")

        assertEquals(setOf("new"), store(storage).load())
        assertEquals(setOf("new"), storage.values["favorite_channel_ids:default"])
        assertNull(storage.values[FavoritesNamespace.LEGACY_KEY])
    }

    @Test fun failedMigrationCommitKeepsLegacyKeyForNextLoad() {
        val storage = FakeFavoritesStorage(failMigrate = true)
        storage.values[FavoritesNamespace.LEGACY_KEY] = setOf("a")

        // The planned set is still returned, but nothing was persisted, so the
        // legacy key survives for a retry instead of being lost.
        assertEquals(setOf("a"), store(storage).load())
        assertEquals(setOf("a"), storage.values[FavoritesNamespace.LEGACY_KEY])
        assertNull(storage.values["favorite_channel_ids:default"])

        storage.failMigrate = false
        assertEquals(setOf("a"), store(storage).load())
        assertEquals(setOf("a"), storage.values["favorite_channel_ids:default"])
        assertNull(storage.values[FavoritesNamespace.LEGACY_KEY])
    }

    @Test fun switchingProfilesSwitchesTheVisibleSet() {
        val storage = FakeFavoritesStorage()
        val default = store(storage)
        val kids = store(storage, "kids")

        assertTrue(default.save(setOf("a")))
        assertTrue(kids.save(setOf("x", "y")))

        assertEquals(setOf("a"), default.load())
        assertEquals(setOf("x", "y"), kids.load())
        assertEquals(setOf("a"), storage.values["favorite_channel_ids:default"])
        assertEquals(setOf("x", "y"), storage.values["favorite_channel_ids:kids"])
    }

    @Test fun savesAreIsolatedBetweenProfiles() {
        val storage = FakeFavoritesStorage()
        val default = store(storage)
        val kids = store(storage, "kids")

        assertTrue(default.save(setOf("enews")))
        assertTrue(kids.save(setOf("kidshow")))
        // Toggling in one profile must not leak into the other.
        assertTrue(kids.save(setOf("kidshow", "cartoon")))
        assertEquals(setOf("enews"), default.load())
        assertEquals(setOf("kidshow", "cartoon"), kids.load())
    }

    @Test fun clearRemovesOnlyTheResolvedProfilesKey() {
        val storage = FakeFavoritesStorage()
        storage.values[FavoritesNamespace.LEGACY_KEY] = setOf("legacy")
        storage.values["favorite_channel_ids:default"] = setOf("a")
        storage.values["favorite_channel_ids:kids"] = setOf("x")

        assertTrue(store(storage, "kids").clear())

        assertNull(storage.values["favorite_channel_ids:kids"])
        assertEquals(setOf("a"), storage.values["favorite_channel_ids:default"])
        assertEquals(setOf("legacy"), storage.values[FavoritesNamespace.LEGACY_KEY])
    }

    @Test fun malformedProfileIdsFallBackToDefaultProfileSet() {
        val storage = FakeFavoritesStorage()
        storage.values["favorite_channel_ids:default"] = setOf("home")
        val bad = listOf<String?>(null, "", "   ", "bad id", "bad/id", "bad:id", "A".repeat(65))

        for (id in bad) {
            val fallback = store(storage, id)
            assertEquals("default", fallback.resolvedProfileId)
            assertEquals(setOf("home"), fallback.load())
        }
        // Writes through a malformed id land in the default profile's key, never a broken one.
        assertTrue(store(storage, "bad id").save(setOf("home", "extra")))
        assertEquals(setOf("home", "extra"), storage.values["favorite_channel_ids:default"])
        assertFalse(storage.values.keys.any { it.contains("bad") })
    }

    @Test fun noLegacyKeyLoadIsUnchangedDefaultBehavior() {
        val storage = FakeFavoritesStorage()

        assertTrue(store(storage).load().isEmpty())
        assertEquals(0, storage.migrateCalls)
        assertTrue(store(storage).save(setOf("a")))
        assertEquals(setOf("a"), store(storage).load())
        assertEquals(0, storage.migrateCalls)
    }

    @Test fun emptyLegacySetMigratesAndIsRemoved() {
        val storage = FakeFavoritesStorage()
        storage.values[FavoritesNamespace.LEGACY_KEY] = emptySet()

        assertTrue(store(storage).load().isEmpty())
        assertEquals(emptySet<String>(), storage.values["favorite_channel_ids:default"])
        assertNull(storage.values[FavoritesNamespace.LEGACY_KEY])
        assertEquals(1, storage.migrateCalls)
        // A later load must not re-run the migration.
        store(storage).load()
        assertEquals(1, storage.migrateCalls)
    }
}
