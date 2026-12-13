package com.devtunasoft.tuneros

import android.content.Context
import android.content.SharedPreferences

/**
 * The persisted current-profile selection: one profile id in preferences.
 *
 * The id is not a secret, so plain preferences are enough, and [Storage] is the same
 * internal seam [GuideMappingStore] uses so the persistence rules can be exercised by
 * plain JVM unit tests without Android. What the id *means* (which existing profile
 * wins, when the default must be created) is [com.devtunasoft.tuneros.core.ProfilePolicy]'s
 * job; this class only round-trips the raw value faithfully, including malformed
 * values, so the policy repair path stays observable and testable.
 */
internal class CurrentProfileStore(
    private val storage: Storage,
) {
    constructor(context: Context, prefsName: String = PREFS_NAME) : this(
        SharedPrefsStorage(context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)),
    )

    internal interface Storage {
        fun read(): String?
        fun write(value: String): Boolean
        fun remove(): Boolean
    }

    private class SharedPrefsStorage(private val prefs: SharedPreferences) : Storage {
        override fun read(): String? = prefs.getString(KEY, null)
        override fun write(value: String): Boolean = prefs.edit().putString(KEY, value).commit()
        override fun remove(): Boolean = prefs.edit().remove(KEY).commit()

        private companion object {
            const val KEY = "current_profile_id"
        }
    }

    /** The raw stored selection, or null when unset. Never rewritten here. */
    fun load(): String? = storage.read()

    /** Commits synchronously: a profile switch is a deliberate user action and the value is tiny. */
    fun save(profileId: String): Boolean = storage.write(profileId)

    fun clear(): Boolean = storage.remove()

    companion object {
        const val PREFS_NAME = "tuneros_alpha"
        private const val KEY = "current_profile_id"
    }
}
