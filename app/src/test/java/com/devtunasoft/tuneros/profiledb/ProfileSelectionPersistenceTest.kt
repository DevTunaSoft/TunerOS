package com.devtunasoft.tuneros.profiledb

import com.devtunasoft.tuneros.CurrentProfileStore
import com.devtunasoft.tuneros.Profile
import com.devtunasoft.tuneros.ProfileSelectionManager
import com.devtunasoft.tuneros.core.ProfilePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory [CurrentProfileStore.Storage]: no Android preferences, commit result is controllable. */
private class FakeSelectionStorage(var raw: String? = null) : CurrentProfileStore.Storage {
    var commitResult = true
    var writes = 0
        private set

    override fun read(): String? = raw

    override fun write(value: String): Boolean {
        writes++
        if (commitResult) raw = value
        return commitResult
    }

    override fun remove(): Boolean {
        val removed = raw != null
        raw = null
        return removed || commitResult
    }
}

/** In-memory profile rows with the same insert-conflict rule as ProfileStore (CONFLICT_IGNORE). */
private class FakeProfileRepository(
    val selection: CurrentProfileStore,
    initial: List<Profile> = emptyList(),
) : ProfileSelectionManager.Repository {
    val rows = LinkedHashMap<String, Profile>().apply { initial.forEach { put(it.id, it) } }
    var insertResult = true

    override fun storedCurrentId(): String? = selection.load()
    override fun saveCurrentId(profileId: String): Boolean = selection.save(profileId)
    override fun allProfiles(): List<Profile> = rows.values.toList()
    override fun insertProfile(profile: Profile): Boolean {
        if (!insertResult || profile.id in rows) return false
        rows[profile.id] = profile
        return true
    }
    override fun renameProfile(id: String, name: String): Boolean {
        val existing = rows[id] ?: return false
        rows[id] = existing.copy(name = name)
        return true
    }
}

/**
 * App-JVM coverage for the selection persistence the alpha UI executes: the
 * CurrentProfileStore round-trip and ProfileSelectionManager's ensure/select/create/
 * rename flow over fakes. The pure decision rules are pinned separately in
 * `ProfilePolicyTest` (:core:test); these tests prove the wiring applies them against
 * stored state, including across a simulated restart (fresh manager, same storage).
 */
class ProfileSelectionPersistenceTest {

    private fun manager(
        repo: FakeProfileRepository,
        clock: () -> Long = { 1_700_000_000L },
        ids: Iterator<String> = generateSequence(1) { it + 1 }.map { "p$it" }.iterator(),
    ) = ProfileSelectionManager(repo, nowEpochSeconds = clock) { ids.next() }

    @Test
    fun selectionRoundTripsThroughStorageVerbatim() {
        val storage = FakeSelectionStorage()
        val store = CurrentProfileStore(storage)
        assertNull(store.load())
        assertTrue(store.save("kids"))
        assertEquals("kids", store.load())
        assertTrue(store.save("default"))
        assertEquals("default", store.load())
        assertTrue(store.clear())
        assertNull(store.load())
    }

    @Test
    fun saveReportsFailedCommitWithoutChangingStoredValue() {
        val storage = FakeSelectionStorage(raw = "default")
        val store = CurrentProfileStore(storage)
        storage.commitResult = false
        assertFalse(store.save("kids"))
        assertEquals("default", store.load())
    }

    @Test
    fun firstRunCreatesDefaultProfileWithStableIdAndPersistsSelection() {
        val selection = CurrentProfileStore(FakeSelectionStorage())
        val repo = FakeProfileRepository(selection)
        val snapshot = manager(repo).ensureCurrentProfile()

        assertEquals(ProfilePolicy.DEFAULT_PROFILE_ID, snapshot.currentId)
        assertEquals(1, snapshot.profiles.size)
        assertEquals(ProfilePolicy.DEFAULT_PROFILE_NAME, snapshot.current?.name)
        assertEquals(1_700_000_000L, snapshot.current?.createdAtEpochSeconds)
        assertEquals("default", selection.load())
    }

    @Test
    fun restartAfterFirstRunNeitherDuplicatesNorResetsSelection() {
        val selection = CurrentProfileStore(FakeSelectionStorage())
        val repo = FakeProfileRepository(selection)
        manager(repo).ensureCurrentProfile()

        // Simulated restart: brand-new manager over the same stored state.
        val restarted = manager(repo).ensureCurrentProfile()
        assertEquals("default", restarted.currentId)
        assertEquals(1, repo.rows.size)
    }

    @Test
    fun selectionSurvivesRestartOnceRepaired() {
        val selection = CurrentProfileStore(FakeSelectionStorage(raw = "gone"))
        val repo = FakeProfileRepository(
            selection,
            listOf(Profile("default", "Default", 1L), Profile("kids", "Kids", 2L)),
        )
        val first = manager(repo).ensureCurrentProfile()
        assertEquals("default", first.currentId)
        assertEquals("default", selection.load()) // repair persisted

        val restarted = manager(repo).ensureCurrentProfile()
        assertEquals("default", restarted.currentId)
    }

    @Test
    fun selectPersistsAcrossRestart() {
        val selection = CurrentProfileStore(FakeSelectionStorage())
        val repo = FakeProfileRepository(
            selection,
            listOf(Profile("default", "Default", 1L), Profile("kids", "Kids", 2L)),
        )
        val picked = manager(repo).select("kids")
        assertNotNull(picked)
        assertEquals("kids", picked!!.currentId)

        val restarted = manager(repo).ensureCurrentProfile()
        assertEquals("kids", restarted.currentId)
        assertEquals("Kids", restarted.current?.name)
    }

    @Test
    fun selectUnknownOrMalformedIdChangesNothing() {
        val selection = CurrentProfileStore(FakeSelectionStorage(raw = "default"))
        val repo = FakeProfileRepository(selection, listOf(Profile("default", "Default", 1L)))
        assertNull(manager(repo).select("missing"))
        assertNull(manager(repo).select("bad id"))
        assertEquals("default", selection.load())
    }

    @Test
    fun createNormalizesNameSelectsItAndPersists() {
        val selection = CurrentProfileStore(FakeSelectionStorage())
        val repo = FakeProfileRepository(selection, listOf(Profile("default", "Default", 1L)))
        val created = manager(repo).create("  Living   Room ")
        assertNotNull(created)
        assertEquals("Living Room", created!!.current?.name)
        assertEquals(created.currentId, selection.load())

        val restarted = manager(repo).ensureCurrentProfile()
        assertEquals(created.currentId, restarted.currentId)
    }

    @Test
    fun createRefusesBlankNamesAndProfileBound() {
        val selection = CurrentProfileStore(FakeSelectionStorage(raw = "default"))
        val repo = FakeProfileRepository(selection, listOf(Profile("default", "Default", 1L)))
        assertNull(manager(repo).create("   "))
        assertNull(manager(repo).create(null))
        assertEquals(1, repo.rows.size)

        val full = FakeProfileRepository(
            CurrentProfileStore(FakeSelectionStorage(raw = "default")),
            (0 until ProfilePolicy.MAX_PROFILES).map { Profile("p$it", "P$it", it.toLong()) },
        )
        assertNull(manager(full).create("One too many"))
        assertEquals(ProfilePolicy.MAX_PROFILES, full.rows.size)
    }

    @Test
    fun createFailsClosedWhenInsertConflicts() {
        val selection = CurrentProfileStore(FakeSelectionStorage(raw = "default"))
        val repo = FakeProfileRepository(selection, listOf(Profile("default", "Default", 1L)))
        repo.insertResult = false
        assertNull(manager(repo).create("Kids"))
        assertEquals("default", selection.load())
        assertEquals(1, repo.rows.size)
    }

    @Test
    fun renameUpdatesTheRowAndKeepsSelection() {
        val selection = CurrentProfileStore(FakeSelectionStorage(raw = "kids"))
        val repo = FakeProfileRepository(
            selection,
            listOf(Profile("default", "Default", 1L), Profile("kids", "Kids", 2L)),
        )
        val renamed = manager(repo).rename("kids", "  Teens ")
        assertNotNull(renamed)
        assertEquals("Teens", renamed!!.current?.name)
        assertEquals("kids", renamed.currentId)
        assertEquals("Teens", repo.rows["kids"]?.name)
    }

    @Test
    fun renameRefusesUnknownProfileAndBadNames() {
        val selection = CurrentProfileStore(FakeSelectionStorage(raw = "default"))
        val repo = FakeProfileRepository(selection, listOf(Profile("default", "Default", 1L)))
        assertNull(manager(repo).rename("missing", "New"))
        assertNull(manager(repo).rename("default", "   "))
        assertEquals("Default", repo.rows["default"]?.name)
    }
}
