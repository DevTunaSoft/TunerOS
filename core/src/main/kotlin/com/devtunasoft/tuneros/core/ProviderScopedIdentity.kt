package com.devtunasoft.tuneros.core

import java.security.MessageDigest

/**
 * Provider-scoped channel identity and the migration seam for keys stored before it.
 *
 * Before provider scoping, [Channel.storageKey] hashed only the keyed base (guide ID, or the
 * lower-case name) plus an occurrence number, so two sources sharing a guide ID produced identical
 * favorites and guide-mapping keys. [PlaylistParser] now folds the source ID into that hash for
 * every source except [DEFAULT_SOURCE_ID], whose keys stay byte-identical to the legacy derivation:
 * the app has only ever parsed with that source ID, so existing stored keys keep resolving with no
 * migration at all.
 *
 * [legacyCandidates] makes the remaining ambiguity explicit and bounded for the day a second
 * source exists: it returns exactly the legacy derivation plus the scoped key under each candidate
 * source, and [resolveStoredKey] returns the channel's current key when a stored value matches one
 * of them — so a caller can re-key a stored favorite or mapping on first use instead of losing it,
 * and can never apply it to a channel it does not name under any known derivation.
 */
object ProviderScopedIdentity {
    /** The source ID the app has always parsed with; its stable keys are unchanged by scoping. */
    const val DEFAULT_SOURCE_ID: String = "default"

    private val hexDigits = "0123456789abcdef".toCharArray()

    /**
     * The stable key for ([sourceId], [keyBase], [occurrence]): the same SHA-256 hex as
     * [PlaylistParser]'s stream IDs. For [DEFAULT_SOURCE_ID] this is exactly the legacy key;
     * every other source gets its own namespace, so equal guide IDs across providers cannot
     * collide in favorites or guide mappings. Never uses the stream URL, so token rotation
     * in a provider URL cannot change a user's stored key.
     */
    fun scopedStableKey(sourceId: String, keyBase: String, occurrence: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        if (sourceId != DEFAULT_SOURCE_ID) {
            digest.update(sourceId.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
        }
        digest.update(keyBase.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        digest.update(occurrence.toString().toByteArray(Charsets.UTF_8))
        val hash = digest.digest()
        val chars = CharArray(24)
        for (index in 0 until 12) {
            val byte = hash[index].toInt() and 0xff
            chars[index * 2] = hexDigits[byte ushr 4]
            chars[index * 2 + 1] = hexDigits[byte and 0x0f]
        }
        return String(chars)
    }

    /** The keyed base [PlaylistParser] derives for a channel: trimmed guide ID, else lower-case name. */
    fun keyBaseOf(channel: Channel): String? {
        val guideKey = channel.guideId?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            guideKey != null -> "g" + 0.toChar() + guideKey
            channel.stableKey.isNotEmpty() -> "n" + 0.toChar() + channel.name.trim().lowercase()
            // Manually built channels use their id as the storage key and have no parser base.
            else -> null
        }
    }

    /**
     * Every stored key that could refer to this channel's identity: its current key, the legacy
     * (unscoped) key for its keyed base at [occurrence], and its scoped key under each of
     * [sourceIds]. Duplicates collapse. Nothing beyond these derivations is invented, so a stored
     * key matching none of them does not belong to this channel under any known source.
     */
    fun legacyCandidates(channel: Channel, occurrence: Int, sourceIds: Collection<String>): Set<String> {
        val base = keyBaseOf(channel) ?: return setOf(channel.storageKey)
        val candidates = LinkedHashSet<String>(sourceIds.size + 2)
        candidates += channel.storageKey
        candidates += scopedStableKey(DEFAULT_SOURCE_ID, base, occurrence)
        for (sourceId in sourceIds) {
            if (sourceId != DEFAULT_SOURCE_ID) candidates += scopedStableKey(sourceId, base, occurrence)
        }
        return candidates
    }

    /**
     * Returns [currentKey] when [storedKey] is present in [candidates] (the stored value named
     * this channel under the legacy derivation or a known source), else null. Returning the
     * channel's current key lets the caller rewrite the stored value into the provider-scoped
     * form on first use, instead of losing the favorite or mapping.
     */
    fun resolveStoredKey(candidates: Set<String>, storedKey: String, currentKey: String): String? =
        if (storedKey in candidates) currentKey else null

    /** Convenience form of [resolveStoredKey] against a channel and its occurrence number. */
    fun resolveStoredKeyFor(
        channel: Channel,
        occurrence: Int,
        storedKey: String,
        sourceIds: Collection<String>,
    ): String? = resolveStoredKey(legacyCandidates(channel, occurrence, sourceIds), storedKey, channel.storageKey)
}
