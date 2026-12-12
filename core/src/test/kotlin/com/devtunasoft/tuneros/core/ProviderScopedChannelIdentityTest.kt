package com.devtunasoft.tuneros.core

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Provider-scoped channel identity (HANDOFF known gap): two playlist sources whose feeds share a `tvg-id`
 * must never collide in the keys user data is stored under — favorites and saved guide mappings both use
 * [Channel.storageKey]. Stream IDs ([Channel.id]) already include the source ID; the stable key must too.
 *
 * Migration contract for keys stored before provider scoping: a stored legacy key is 24 lowercase hex chars
 * and cannot name its source, so it can only be matched against the default source ("default", the source ID
 * the app has always parsed with). [ProviderScopedIdentity.legacyCandidates] enumerates that legacy key plus
 * the new provider-scoped key for every candidate source, and no other derivation, so an upgrade can resolve
 * an old key deterministically instead of losing the favorite or mapping.
 */
class ProviderScopedChannelIdentityTest {
    private companion object {
        /** Separator byte as a char, so this file stays plain text while hashes keep the real NUL separator. */
        const val NUL: Char = 0.toChar()
    }

    private val feed = "#EXTM3U\n" +
        "#EXTINF:-1 tvg-id=\"news.us\",News US\n" +
        "https://example.org/news-us.m3u8\n" +
        "#EXTINF:-1 tvg-id=\"news.us\",News US Alt\n" +
        "https://example.org/news-us-alt.m3u8\n" +
        "#EXTINF:-1,Local News\n" +
        "https://example.org/local.m3u8\n"

    private fun parse(sourceId: String) = PlaylistParser.parseReport(feed.reader(), sourceId = sourceId).channels

    private fun legacyStorageKey(base: String, occurrence: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(base.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        digest.update(occurrence.toString().toByteArray(Charsets.UTF_8))
        return digest.digest().take(12).joinToString("") { "%02x".format(it) }
    }

    /** Legacy keyed bases, exactly as the pre-scoping parser built them. */
    private fun legacyGuideBase(guideId: String): String = "g" + NUL.toString() + guideId
    private fun legacyNameBase(name: String): String = "n" + NUL.toString() + name.trim().lowercase()

    @Test fun sameTvgIdFromTwoSourcesGetsDistinctStorageKeys() {
        val first = parse("provider-a")
        val second = parse("provider-b")
        assertEquals(3, first.size)
        assertEquals(3, second.size)
        // Stream IDs were already source-scoped; the storage keys must be too.
        assertNotEquals(first.map { it.id }, second.map { it.id })
        assertNotEquals(
            first.map { it.storageKey },
            second.map { it.storageKey },
            "provider-a and provider-b channels with identical tvg-ids must not share favorites/mapping keys",
        )
        // Six channels, but the guide-ID occurrences repeat across sources by design; the scoped
        // keys must still all be distinct within the combined set except that no two sources share.
        val aKeys = first.map { it.storageKey }.toSet()
        val bKeys = second.map { it.storageKey }.toSet()
        assertEquals(3, aKeys.size)
        assertEquals(3, bKeys.size)
        assertTrue(aKeys.intersect(bKeys).isEmpty(), "no storageKey may be shared across sources")
    }

    @Test fun favoriteAndMappingForOneSourceNeverApplyToTheSameTvgIdFromAnother() {
        val fromA = parse("provider-a").first()
        val fromB = parse("provider-b").first()
        assertEquals("news.us", fromA.guideId)
        assertEquals(fromA.guideId, fromB.guideId)

        val favorites = FavoriteChannels.toggle(emptySet(), fromA.storageKey)
        assertTrue(fromA.storageKey in favorites)
        assertTrue(fromB.storageKey !in favorites)
        assertEquals(listOf(fromA), FavoriteChannels.filter(parse("provider-a"), favorites, favoritesOnly = true))
        assertTrue(FavoriteChannels.filter(parse("provider-b"), favorites, favoritesOnly = true).isEmpty())

        val mapped = GuideDoctor.applyMappings(parse("provider-b"), mapOf(fromA.storageKey to "guide.other"))
        assertEquals("news.us", mapped.first().guideId, "a mapping saved under provider-a must not rewrite provider-b")
    }

    @Test fun tokenRotationKeepsTheProviderScopedKeyWithinOneSource() {
        val before = PlaylistParser.parseReport(feed.reader(), sourceId = "provider-a").channels
        val after = PlaylistParser.parseReport(
            feed.replace("news-us.m3u8", "news-us.m3u8?token=rotated").reader(),
            sourceId = "provider-a",
        ).channels
        assertNotEquals(before[0].id, after[0].id)
        assertEquals(before.map { it.storageKey }, after.map { it.storageKey })
    }

    @Test fun defaultSourceKeysStayByteIdenticalToLegacyKeys() {
        // The app has only ever parsed with sourceId "default": scoping must not churn its stored keys.
        val legacy = listOf(
            legacyStorageKey(legacyGuideBase("news.us"), 0),
            legacyStorageKey(legacyGuideBase("news.us"), 1),
            legacyStorageKey(legacyNameBase("Local News"), 0),
        )
        assertEquals(legacy, parse("default").map { it.storageKey })
        assertEquals(legacy, parse("default").map { it.stableKey })
    }

    @Test fun legacyCandidatesCoverTheDefaultSourceLegacyKeyAndNewKeysForKnownSources() {
        val channel = parse("provider-a").first()
        val candidates = ProviderScopedIdentity.legacyCandidates(channel, occurrence = 0, listOf("provider-a", "provider-b"))
        assertTrue(channel.storageKey in candidates)
        assertTrue(legacyStorageKey(legacyGuideBase("news.us"), 0) in candidates)
        assertTrue(candidates.containsAll(parse("provider-b").map { it.storageKey }.take(1)))
        // No stored key is invented beyond the legacy derivation and the candidate sources' new keys.
        val expected = setOf(
            legacyStorageKey(legacyGuideBase("news.us"), 0),
            parse("provider-a").first().storageKey,
            parse("provider-b").first().storageKey,
        )
        assertEquals(expected, candidates)
        assertEquals(
            channel.storageKey,
            ProviderScopedIdentity.resolveStoredKey(candidates, channel.storageKey, channel.storageKey),
        )
        assertEquals(
            channel.storageKey,
            ProviderScopedIdentity.resolveStoredKeyFor(
                channel, occurrence = 0, storedKey = legacyStorageKey(legacyGuideBase("news.us"), 0),
                sourceIds = listOf("provider-a", "provider-b"),
            ),
        )
        assertEquals(null, ProviderScopedIdentity.resolveStoredKey(candidates, "f".repeat(24), channel.storageKey))
    }
}
