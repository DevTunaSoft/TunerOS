package com.devtunasoft.tuneros.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure namespace rules for per-profile favorites (`FavoritesNamespace`).
 *
 * The store-level migration/isolation behavior is pinned in the app-JVM
 * `FavoriteChannelStoreTest` (isolated harness); this suite pins the decidable
 * rules themselves — key shape, legacy-migration plan, malformed-id fallback.
 */
class FavoritesNamespaceTest {
    @Test fun keyIsNamespacedByResolvedProfile() {
        assertEquals("favorite_channel_ids:default", FavoritesNamespace.keyFor("default"))
        assertEquals("favorite_channel_ids:kids-2", FavoritesNamespace.keyFor("kids-2"))
    }

    @Test fun validIdsPassThroughUnchanged() {
        for (id in listOf("default", "p1", "kids-2", "a.b_c", "A".repeat(64))) {
            assertTrue(FavoritesNamespace.isValidId(id), "expected valid: $id")
            assertEquals(id, FavoritesNamespace.resolve(id))
        }
    }

    @Test fun malformedIdsResolveToDefaultAndNeverCrash() {
        val bad = listOf<String?>(
            null, "", "   ", "bad id", "bad/id", "bad:id", "bad;id", "bad\nid",
            "A".repeat(65),
        )
        for (id in bad) {
            assertFalse(FavoritesNamespace.isValidId(id), "expected invalid: $id")
            assertEquals("default", FavoritesNamespace.resolve(id))
            assertEquals("favorite_channel_ids:default", FavoritesNamespace.keyFor(id ?: ""))
        }
    }

    @Test fun legacyMigratesIntoDefaultOnlyWhenDefaultAbsent() {
        val plan = FavoritesNamespace.planMigration(setOf("a", "b"), null)
        assertEquals(setOf("a", "b"), plan.migrated)
        assertTrue(plan.copyLegacy)
        assertTrue(plan.removeLegacy)
    }

    @Test fun existingDefaultSetWinsAndLegacyIsOnlyCleanedUp() {
        val plan = FavoritesNamespace.planMigration(setOf("a"), setOf("x", "y"))
        assertEquals(setOf("x", "y"), plan.migrated)
        assertFalse(plan.copyLegacy)
        assertTrue(plan.removeLegacy)
    }

    @Test fun noLegacyKeyMeansNoMigrationWork() {
        val absent = FavoritesNamespace.planMigration(null, null)
        assertEquals(emptySet<String>(), absent.migrated)
        assertFalse(absent.copyLegacy)
        assertFalse(absent.removeLegacy)

        val present = FavoritesNamespace.planMigration(null, setOf("x"))
        assertEquals(setOf("x"), present.migrated)
        assertFalse(present.copyLegacy)
        assertFalse(present.removeLegacy)
    }

    @Test fun emptyLegacySetStillMigratesSoItCannotResurrectLater() {
        // An explicitly stored empty set is not "contains()" false: removing the
        // legacy key matters even when there is nothing to copy.
        val plan = FavoritesNamespace.planMigration(emptySet(), null)
        assertEquals(emptySet<String>(), plan.migrated)
        assertTrue(plan.copyLegacy)
        assertTrue(plan.removeLegacy)
    }
}
