package com.devtunasoft.tuneros.core

/**
 * Pure per-profile favorites namespace rules.
 *
 * Favorites stay in plain preferences (ids are hashes derived from the source — no
 * provider URL, credential or other secret is ever stored, matching the pre-existing
 * `FavoriteChannelStore` rationale): one string-set key per profile,
 * `favorite_channel_ids:<profileId>`. The pre-profile global key
 * `favorite_channel_ids` migrates into the default profile's key exactly once.
 *
 * Id validity mirrors the profile-selection rules that own profile ids
 * (`ProfilePolicy.isValidId`: bounded length, slug charset `A-Z a-z 0-9 - _ .`) but
 * is deliberately re-implemented here rather than calling it, so this file stays
 * self-contained and its rules remain pinned by its own tests even before the
 * profile-selection wiring (`CurrentProfileStore`/`ProfilePolicy`, PR #287) merges.
 * The default id and the length bound must match `ProfilePolicy.DEFAULT_PROFILE_ID`
 * / `MAX_ID_LENGTH`; `FavoritesNamespaceTest` pins that equivalence when both exist.
 *
 * Unknown or malformed ids resolve to the default profile. That fallback is the
 * contract: a corrupt stored profile id can never crash favorites access or hide
 * the default profile's set — at worst the user sees the default profile's
 * favorites until the selection repairs itself.
 */
object FavoritesNamespace {
    /** Legacy single-set key written before profiles existed. Removed once migrated. */
    const val LEGACY_KEY = "favorite_channel_ids"

    /** Stable id of the profile that owns the migrated legacy set. */
    const val DEFAULT_PROFILE_ID = "default"

    const val MAX_ID_LENGTH = 64

    /** Preference key holding [profileId]'s favorite set once resolved. */
    fun keyFor(profileId: String): String = "favorite_channel_ids:" + resolve(profileId)

    /** A usable profile id: bounded length and a slug charset (`A-Z a-z 0-9 - _ .`). */
    fun isValidId(id: String?): Boolean {
        if (id.isNullOrEmpty() || id.length > MAX_ID_LENGTH) return false
        return id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }
    }

    /** [profileId] when valid, else the default profile id. Never null, never throws. */
    fun resolve(profileId: String?): String = if (isValidId(profileId)) profileId!! else DEFAULT_PROFILE_ID

    /**
     * The one-time legacy migration plan; the caller applies it as one atomic
     * preference commit (write the default key, remove the legacy key).
     *
     * [migration] is true only when the legacy set exists AND the default profile
     * has no namespaced set yet — so a repeated load can never re-copy or duplicate
     * the migrated set, and a default set written by the profile-aware store always
     * wins over a surviving legacy key (which is then just cleaned up). When the
     * default key already exists, [migrated] is the default set unchanged.
     */
    data class Migration(
        /** The favorites the default profile should hold after migration. */
        val migrated: Set<String>,
        /** True when the legacy set must be copied into the default key. */
        val copyLegacy: Boolean,
        /** True when the legacy key must be removed (copied now, or superseded). */
        val removeLegacy: Boolean,
    )

    fun planMigration(legacy: Set<String>?, defaultSet: Set<String>?): Migration {
        if (legacy == null) {
            return Migration(defaultSet ?: emptySet(), copyLegacy = false, removeLegacy = false)
        }
        return if (defaultSet == null) {
            Migration(legacy.toSet(), copyLegacy = true, removeLegacy = true)
        } else {
            Migration(defaultSet.toSet(), copyLegacy = false, removeLegacy = true)
        }
    }
}
