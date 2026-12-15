package com.devtunasoft.tuneros

import android.content.Context
import com.devtunasoft.tuneros.core.FavoritesNamespace

/**
 * Per-profile favorite channel IDs in preference string sets.
 *
 * One key per profile (`favorite_channel_ids:<profileId>`; see
 * [FavoritesNamespace.keyFor]) in the same preference file as before, so the store
 * stays synchronous and small exactly like the original global store: the IDs are
 * hashes derived from the source, not URLs or secrets, and a save commits
 * synchronously because a long press is a deliberate user action.
 *
 * Migration is lazy and exactly-once: the first profile-aware load for the default
 * profile copies the legacy global set (`favorite_channel_ids`) into the default
 * profile's key and removes the legacy key in the same atomic commit. A default
 * key that already exists (written by this store, or by a scratch-QA caller) always
 * wins; the legacy key is then only cleaned up. Repeated loads never re-copy.
 *
 * [profileId] is resolved through [FavoritesNamespace.resolve]: a null, malformed
 * or overlong id reads and writes the default profile's set instead of creating a
 * broken namespace. Existence of the profile is the profile-selection layer's
 * concern (PR #287's `ProfilePolicy.resolve`); this store only guarantees that a
 * bad id can never crash favorites access or strand the user's set.
 *
 * The no-arg constructor and [load]/[save] keep the original global-store call
 * shape on purpose: they operate on the default profile. Callers that know the
 * current profile (MainActivity once PR #287 lands) pass it explicitly; QA that
 * passes a scratch preference name keeps its isolated legacy behavior, because a
 * scratch file's legacy key is inside that file and migrates into that file's own
 * default-profile key.
 */
internal class FavoriteChannelStore(
    private val storage: Storage,
    private val profileId: String? = null,
) {
    constructor(context: Context, prefsName: String = PREFS_NAME, profileId: String? = null) : this(
        SharedPrefsStorage(context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)),
        profileId,
    )

    /** The profile whose set this store reads and writes. Resolved, so never malformed. */
    val resolvedProfileId: String get() = FavoritesNamespace.resolve(profileId)

    /**
     * Seam over one preference file's string-set entries, keyed by the namespaced
     * keys in [FavoritesNamespace]. [read] returns null when the key is absent —
     * the distinction the exactly-once migration depends on. [write] and [remove]
     * are single-key commits; [migrate] applies the copy-plus-remove atomically.
     */
    internal interface Storage {
        fun read(key: String): Set<String>?
        fun write(key: String, ids: Set<String>): Boolean
        fun remove(key: String): Boolean
        fun migrate(defaultKey: String, copy: Set<String>?, removeLegacy: Boolean): Boolean
    }

    private class SharedPrefsStorage(
        private val prefs: android.content.SharedPreferences,
    ) : Storage {
        override fun read(key: String): Set<String>? =
            prefs.getStringSet(key, null)?.toSet()

        override fun write(key: String, ids: Set<String>): Boolean =
            prefs.edit().putStringSet(key, HashSet(ids)).commit()

        override fun remove(key: String): Boolean =
            prefs.edit().remove(key).commit()

        override fun migrate(defaultKey: String, copy: Set<String>?, removeLegacy: Boolean): Boolean {
            val editor = prefs.edit()
            if (copy != null) editor.putStringSet(defaultKey, HashSet(copy))
            if (removeLegacy) editor.remove(FavoritesNamespace.LEGACY_KEY)
            return editor.commit()
        }
    }

    /**
     * The resolved profile's favorites. Reading the default profile first applies
     * the pending legacy migration (copy-if-absent + remove-legacy in one commit),
     * so the legacy set is preserved exactly once and never duplicated on repeated
     * loads. A failed migration commit leaves the legacy key in place for the next
     * load to retry; the returned set still prefers the default key when present.
     */
    fun load(): Set<String> {
        val key = FavoritesNamespace.keyFor(resolvedProfileId)
        if (resolvedProfileId == FavoritesNamespace.DEFAULT_PROFILE_ID) {
            val legacy = storage.read(FavoritesNamespace.LEGACY_KEY)
            if (legacy != null) {
                val plan = FavoritesNamespace.planMigration(legacy, storage.read(key))
                storage.migrate(
                    key,
                    copy = if (plan.copyLegacy) plan.migrated else null,
                    removeLegacy = plan.removeLegacy,
                )
                return plan.migrated
            }
        }
        return storage.read(key) ?: emptySet()
    }

    /** Commits [ids] to the resolved profile's key only. Other profiles are untouched. */
    fun save(ids: Set<String>): Boolean =
        storage.write(FavoritesNamespace.keyFor(resolvedProfileId), ids)

    /** Removes only the resolved profile's key. The legacy key and other profiles stay. */
    fun clear(): Boolean = storage.remove(FavoritesNamespace.keyFor(resolvedProfileId))

    companion object {
        const val PREFS_NAME = "tuneros_alpha"
    }
}
