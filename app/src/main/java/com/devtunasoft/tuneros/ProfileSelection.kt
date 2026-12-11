package com.devtunasoft.tuneros

import com.devtunasoft.tuneros.core.ProfilePolicy

/**
 * Executes the profile-selection rules against real storage.
 *
 * [ProfilePolicy] decides; this class applies. [Repository] is the seam over
 * [ProfileStore] (SQLite) and [CurrentProfileStore] (preferences) so the whole
 * ensure-default → resolve → persist flow can be exercised by plain JVM unit tests
 * with fakes — the same seam pattern [GuideMappingStore] uses. Every method returns
 * the reconciled state instead of throwing on storage failure: a failed write is
 * reported to the caller (status line) and the in-memory selection still advances,
 * because blocking playback on a preferences commit would be worse than a selection
 * that simply does not survive the restart.
 *
 * Favorites are intentionally not touched here: they stay in the single global
 * [FavoriteChannelStore] set. Scoping them per profile is an explicit follow-up
 * (see `docs/FEATURE_STATUS.md`).
 */
internal class ProfileSelectionManager(
    private val repository: Repository,
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val newProfileId: () -> String = { "p" + System.nanoTime().toString(36) },
) {
    /** Everything the UI needs to render the current profile without touching storage itself. */
    data class Snapshot(
        val profiles: List<Profile>,
        val currentId: String,
    ) {
        val current: Profile? get() = profiles.firstOrNull { it.id == currentId }
    }

    internal interface Repository {
        fun storedCurrentId(): String?
        fun saveCurrentId(profileId: String): Boolean
        fun allProfiles(): List<Profile>
        fun insertProfile(profile: Profile): Boolean
        fun renameProfile(id: String, name: String): Boolean
    }

    /**
     * First-run and restart path: creates the default profile when no usable profile
     * exists, reconciles the stored selection against what is stored, persists any
     * repair, and returns the snapshot. Storage exceptions propagate to the caller,
     * which owns the failure status.
     */
    fun ensureCurrentProfile(): Snapshot {
        val resolution = ProfilePolicy.resolve(
            repository.allProfiles().map { it.id },
            repository.storedCurrentId(),
        )
        if (resolution.needsDefaultProfile) {
            repository.insertProfile(
                Profile(
                    id = ProfilePolicy.DEFAULT_PROFILE_ID,
                    name = ProfilePolicy.DEFAULT_PROFILE_NAME,
                    createdAtEpochSeconds = nowEpochSeconds(),
                ),
            )
        }
        if (resolution.repairStoredSelection) {
            repository.saveCurrentId(resolution.currentId)
        }
        return snapshotNow(resolution.currentId)
    }

    /** Switches the current profile and persists the choice. Unknown ids change nothing. */
    fun select(profileId: String): Snapshot? {
        if (!ProfilePolicy.isValidId(profileId)) return null
        val profiles = repository.allProfiles()
        if (profiles.none { it.id == profileId }) return null
        repository.saveCurrentId(profileId)
        return Snapshot(profiles, profileId)
    }

    /**
     * Creates a profile with a normalized name and a fresh id, then selects it.
     * Returns null — changing nothing — when the name is unusable or the profile
     * bound is reached. A collision with an existing id (clock-derived ids should
     * never collide) fails closed to null instead of overwriting a row.
     */
    fun create(name: String?): Snapshot? {
        val normalized = ProfilePolicy.normalizeName(name) ?: return null
        val existing = repository.allProfiles()
        if (!ProfilePolicy.canCreate(existing.size)) return null
        val profile = Profile(
            id = newProfileId(),
            name = normalized,
            createdAtEpochSeconds = nowEpochSeconds(),
        )
        if (!ProfilePolicy.isValidId(profile.id)) return null
        if (!repository.insertProfile(profile)) return null
        repository.saveCurrentId(profile.id)
        return snapshotNow(profile.id)
    }

    /** Renames a profile. Returns the refreshed snapshot, or null when renames is refused. */
    fun rename(profileId: String, name: String?): Snapshot? {
        val normalized = ProfilePolicy.normalizeName(name) ?: return null
        if (!ProfilePolicy.isValidId(profileId)) return null
        if (!repository.renameProfile(profileId, normalized)) return null
        return snapshotNow(profileId)
    }

    private fun snapshotNow(currentId: String): Snapshot =
        Snapshot(repository.allProfiles(), currentId)
}

/** Production [ProfileSelectionManager.Repository]: ProfileStore rows + preference selection. */
internal class ProfileSelectionRepository(
    private val profiles: ProfileStore,
    private val selection: CurrentProfileStore,
) : ProfileSelectionManager.Repository {
    constructor(context: android.content.Context) : this(ProfileStore(context), CurrentProfileStore(context))

    override fun storedCurrentId(): String? = selection.load()

    override fun saveCurrentId(profileId: String): Boolean = selection.save(profileId)

    override fun allProfiles(): List<Profile> = profiles.all()

    override fun insertProfile(profile: Profile): Boolean = profiles.insert(profile)

    override fun renameProfile(id: String, name: String): Boolean = profiles.rename(id, name)
}
