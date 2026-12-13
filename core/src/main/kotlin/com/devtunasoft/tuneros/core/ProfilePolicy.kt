package com.devtunasoft.tuneros.core

/**
 * Pure selection rules for user profiles.
 *
 * A profile in this alpha is only a stable id plus a human display name. No provider
 * data, URL, PIN or recording is ever attached to it, and favorites are deliberately
 * NOT scoped per profile here (see `docs/FEATURE_STATUS.md` follow-up). This object
 * owns only the decidable rules — id/name shape, which stored selection wins, and
 * creation bounds — so `:core:test` can pin them without Android storage and the app
 * layer stays a thin executor of these decisions.
 */
object ProfilePolicy {
    /** Stable id of the profile created on first run. Never changes once rows exist. */
    const val DEFAULT_PROFILE_ID = "default"

    /** Display name suggested for the default profile and for new profiles. */
    const val DEFAULT_PROFILE_NAME = "Default"

    const val MAX_ID_LENGTH = 64
    const val MAX_NAME_LENGTH = 40

    /** Hard bound on stored profiles; creation past this is refused, never evicting rows. */
    const val MAX_PROFILES = 16

    /**
     * Reconciliation of the persisted selection with the profiles that actually exist.
     *
     * [currentId] is always a valid id to select now. [needsDefaultProfile] is true only
     * when no usable profile exists yet, so the caller must create the default row first.
     * [repairStoredSelection] is true when the persisted value is missing, malformed or
     * points at a deleted profile, so the caller should persist [currentId] back.
     */
    data class Resolution(
        val currentId: String,
        val needsDefaultProfile: Boolean,
        val repairStoredSelection: Boolean,
    )

    /** A usable profile id: bounded length and a slug charset (`A-Z a-z 0-9 - _ .`). */
    fun isValidId(id: String?): Boolean {
        if (id.isNullOrEmpty() || id.length > MAX_ID_LENGTH) return false
        return id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }
    }

    /**
     * Normalizes a typed display name, or returns null when it cannot be a name.
     * Surrounding whitespace is trimmed and interior runs (including tabs) collapse
     * to one space. Blank, overlong and non-whitespace control-character names are
     * refused rather than mangled.
     */
    fun normalizeName(raw: String?): String? {
        if (raw == null) return null
        if (raw.any { it.isISOControl() && !it.isWhitespace() }) return null
        val normalized = raw.trim().replace(WHITESPACE_RUNS, " ")
        if (normalized.isEmpty() || normalized.length > MAX_NAME_LENGTH) return null
        return normalized
    }

    /**
     * Picks the current profile. A valid stored id that still exists wins unchanged.
     * Otherwise the default profile wins when present, else the first usable id in
     * [existingIds] order (callers pass oldest-first, matching `ProfileStore.all()`),
     * else the default id with [Resolution.needsDefaultProfile] set. Malformed stored
     * ids and malformed existing ids are ignored, so a corrupt selection can never
     * strand the app without a current profile.
     */
    fun resolve(existingIds: List<String>, storedCurrentId: String?): Resolution {
        val usable = existingIds.filter { isValidId(it) }
        if (storedCurrentId != null && isValidId(storedCurrentId) && storedCurrentId in usable) {
            return Resolution(storedCurrentId, needsDefaultProfile = false, repairStoredSelection = false)
        }
        if (DEFAULT_PROFILE_ID in usable) {
            return Resolution(DEFAULT_PROFILE_ID, needsDefaultProfile = false, repairStoredSelection = true)
        }
        val first = usable.firstOrNull()
        return if (first != null) {
            Resolution(first, needsDefaultProfile = false, repairStoredSelection = true)
        } else {
            Resolution(DEFAULT_PROFILE_ID, needsDefaultProfile = true, repairStoredSelection = true)
        }
    }

    /** True while another profile may be created. Negative counts (corrupt callers) refuse. */
    fun canCreate(existingCount: Int): Boolean = existingCount >= 0 && existingCount < MAX_PROFILES

    /**
     * A free display name for a new profile: "Default", then "Default 2", "Default 3", …
     * Comparison is case-insensitive. Duplicate names are otherwise allowed — the id is
     * the identity, the name is only a label — so this is a suggestion, not a uniqueness rule.
     */
    fun suggestedName(existingNames: Collection<String>): String {
        val taken = HashSet<String>(existingNames.size)
        for (name in existingNames) taken += name.lowercase()
        if (DEFAULT_PROFILE_NAME.lowercase() !in taken) return DEFAULT_PROFILE_NAME
        var suffix = 2
        while (true) {
            val candidate = "$DEFAULT_PROFILE_NAME $suffix"
            if (candidate.lowercase() !in taken) return candidate
            suffix++
        }
    }

    private val WHITESPACE_RUNS = Regex("\\s+")
}
