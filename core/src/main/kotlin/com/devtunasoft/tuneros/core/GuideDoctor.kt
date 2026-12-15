package com.devtunasoft.tuneros.core

import java.time.Instant

/**
 * Guide Doctor. Finds channels with no schedule in the loaded guide, applies the user's saved guide mappings, and
 * suggests the guide channel a channel most likely is. A suggestion is never a guide channel without a schedule.
 */
object GuideDoctor {
    data class Suggestion(val guideId: String, val displayName: String, val score: Int)

    /**
     * Counts for the Guide Doctor summary. Channel counts are taken after saved mappings are applied, so
     * [withoutSchedule] equals the size of [channelsWithoutSchedule] for the same inputs. [mappingsForMissingChannels]
     * are saved mappings whose key is not in the playlist. [mappingsToUnscheduled] are saved mappings whose guide
     * channel has no schedule. [staleChannels] are scheduled channels whose programmes all ended by the time given to
     * [diagnose], and [guideEndsAtEpochSeconds] is the latest programme end in the whole guide.
     * [programmesWithoutTimezone] counts programmes whose XMLTV timestamps carried no offset, so the parser assumed
     * [assumedTimezone] (UTC unless the parser was given another fallback zone); it is null when no programme lacked
     * an offset or the assumed zone was not one the parser can emit.
     */
    data class Diagnosis(
        val channels: Int,
        val scheduled: Int,
        val noGuideId: Int,
        val guideIdNotDeclared: Int,
        val noProgrammes: Int,
        val savedMappings: Int,
        val mappingsForMissingChannels: Int,
        val mappingsToUnscheduled: Int,
        val staleChannels: Int,
        val guideEndsAtEpochSeconds: Long?,
        val programmesWithoutTimezone: Int = 0,
        val assumedTimezone: String? = null,
    ) {
        val withoutSchedule: Int get() = noGuideId + guideIdNotDeclared + noProgrammes
    }

    private enum class Status { SCHEDULED, NO_GUIDE_ID, GUIDE_ID_NOT_DECLARED, NO_PROGRAMMES }

    private val separator = Regex("[^\\p{L}\\p{N}]+")
    private val qualityWords = setOf("hd", "sd", "fhd", "uhd", "4k", "tv", "channel", "the", "and")
    // Same credential test as a backup value: a shareable warning must not carry a token or password even when it
    // has no URL for the URL filter to catch. Requiring '=' or ':' keeps ordinary warning text shareable.
    private val credentialLike = Regex("(?i)(pass(word|wd)?|token|secret|api[_-]?key|authorization)\\s*[=:]")

    // Only the guide parser's fixed numeric warning templates are shareable. Any other text is dropped,
    // so a warning carrying a URL, credential, PIN or payload cannot reach the summary.
    private val safeWarning = Regex(
        "^\\d+ (?:programmes omitted: limit \\d+|channel names omitted: limit \\d+|" +
            "programmes lacked timezone: assumed (?:UTC|Z|[A-Za-z]+/[A-Za-z_+/-]+|[+-]\\d{2}:\\d{2}|GMT[+-]\\d{1,2}(?::\\d{2})?)|" +
            "programmes had invalid timestamps|programme titles shortened to \\d+ characters|" +
            "channel names shortened to \\d+ characters|descriptions shortened to \\d+ characters)$",
    )
    private const val MAX_WARNINGS = 8
    private const val MAX_SUMMARY_CHARS = 2_000

    // The parser's sole offset-less warning template, with the count captured. GuideParser emits exactly this text
    // (and no other warning) when timestamps lack offsets, so matching it whole proves the count and zone are the
    // parser's own numbers, never text a hostile warning supplied.
    private val timezoneCount = Regex(
        "^(\\d+) programmes lacked timezone: assumed " +
            "(?:UTC|Z|[A-Za-z]+/[A-Za-z_+/-]+|[+-]\\d{2}:\\d{2}|GMT[+-]\\d{1,2}(?::\\d{2})?)$",
    )

    // A fallback-zone id the parser can emit: UTC, a fixed offset (+05:30), GMT-offset, or a region id
    // (America/New_York). Anything else is not carried into a diagnosis or the export.
    private val safeZoneId = Regex(
        "^(?:UTC|Z|[A-Za-z]+/[A-Za-z_+/-]+|[+-]\\d{2}:\\d{2}|GMT[+-]\\d{1,2}(?::\\d{2})?)$",
    )

    /**
     * Channels with no guide ID, or whose guide ID has no schedule. Every channel is listed when no guide is loaded.
     */
    fun channelsWithoutSchedule(channels: List<Channel>, guide: GuideSnapshot?): List<Channel> =
        channels.filter { channel ->
            val guideId = channel.guideId
            guide == null || guideId.isNullOrBlank() || !guide.hasSchedule(guideId)
        }

    /**
     * Explains [channelsWithoutSchedule] and the saved [mappings]. A guide ID is not declared when the loaded guide has
     * no channel entry with a display name for it. A declared guide channel with no programmes has no schedule. A
     * scheduled channel is stale when every programme of its guide channel ended at or before [nowEpochSeconds].
     * Memory grows with the number of saved mappings, not with the playlist size.
     */
    fun diagnose(
        channels: List<Channel>,
        mappings: Map<String, String>,
        guide: GuideSnapshot,
        nowEpochSeconds: Long,
    ): Diagnosis {
        var scheduled = 0
        var noGuideId = 0
        var notDeclared = 0
        var noProgrammes = 0
        var stale = 0
        val unmatched = HashSet(mappings.keys)
        for (channel in channels) {
            unmatched.remove(channel.storageKey)
            val guideId = mappings[channel.storageKey] ?: channel.guideId
            when (statusOf(guideId, guide)) {
                Status.SCHEDULED -> {
                    scheduled++
                    val end = guideId?.let { guide.latestEnd(it) }
                    if (end != null && end <= nowEpochSeconds) stale++
                }
                Status.NO_GUIDE_ID -> noGuideId++
                Status.GUIDE_ID_NOT_DECLARED -> notDeclared++
                Status.NO_PROGRAMMES -> noProgrammes++
            }
        }
        val unscheduled = mappings.values.count { !guide.hasSchedule(it) }
        // The parser counts offset-less programmes in its only timezone warning; recover the count and the assumed
        // zone from that fixed template (see GuideParser) so the diagnosis and the export carry them structurally.
        // A zone the parser cannot emit is dropped here, never carried into the summary.
        val rawTimezoneWarning = guide.warnings.firstOrNull { timezoneCount.matches(it) }
        val withoutTimezone = rawTimezoneWarning?.let { warning ->
            timezoneCount.matchEntire(warning)?.groupValues?.get(1)?.toIntOrNull()
        } ?: 0
        val assumedZone = rawTimezoneWarning?.substringAfterLast("assumed ")?.takeIf { safeZoneId.matches(it) }
        return Diagnosis(
            channels = channels.size,
            scheduled = scheduled,
            noGuideId = noGuideId,
            guideIdNotDeclared = notDeclared,
            noProgrammes = noProgrammes,
            savedMappings = mappings.size,
            mappingsForMissingChannels = unmatched.size,
            mappingsToUnscheduled = unscheduled,
            staleChannels = stale,
            guideEndsAtEpochSeconds = guide.programs.maxOfOrNull { it.endEpochSeconds },
            programmesWithoutTimezone = withoutTimezone,
            assumedTimezone = assumedZone,
        )
    }

    private fun statusOf(guideId: String?, guide: GuideSnapshot): Status = when {
        guideId.isNullOrBlank() -> Status.NO_GUIDE_ID
        guide.hasSchedule(guideId) -> Status.SCHEDULED
        guideId in guide.channelNames -> Status.NO_PROGRAMMES
        else -> Status.GUIDE_ID_NOT_DECLARED
    }

    /**
     * Returns [channels] itself when [mappings] is empty. Otherwise a mapped channel takes its mapped guide ID, and
     * every other channel is returned unchanged.
     */
    fun applyMappings(channels: List<Channel>, mappings: Map<String, String>): List<Channel> {
        if (mappings.isEmpty()) return channels
        return channels.map { channel ->
            val mapped = mappings[channel.storageKey]
            if (mapped == null || mapped == channel.guideId) channel else channel.copy(guideId = mapped)
        }
    }

    /**
     * Ranks guide channels that have a schedule for [channel] by name. Names are compared without case,
     * punctuation or quality words such as HD. An exact match scores 100, one name containing the other scores 60,
     * and a shared word of three or more letters scores 30. Ties are ordered by name and then by ID.
     */
    fun suggestions(
        channel: Channel,
        guideNames: Map<String, String>,
        hasSchedule: (String) -> Boolean,
        limit: Int = 5,
    ): List<Suggestion> {
        val wanted = key(channel.name)
        if (wanted.isEmpty() || limit <= 0) return emptyList()
        val wantedWords = sharedWords(channel.name)
        val found = ArrayList<Suggestion>()
        for ((guideId, displayName) in guideNames) {
            if (!hasSchedule(guideId)) continue
            val candidate = key(displayName)
            val score = when {
                candidate == wanted || key(guideId) == wanted -> 100
                candidate.length >= 3 && wanted.length >= 3 &&
                    (candidate.contains(wanted) || wanted.contains(candidate)) -> 60
                wantedWords.isNotEmpty() && sharedWords(displayName).any { it in wantedWords } -> 30
                else -> 0
            }
            if (score > 0) found += Suggestion(guideId, displayName, score)
        }
        return found
            .sortedWith(compareByDescending<Suggestion> { it.score }.thenBy { it.displayName }.thenBy { it.guideId })
            .take(limit)
    }

    /**
     * The timezone warning for [diagnosis], or null when every programme carried an offset (or the assumed zone was
     * not one the parser can emit). The zone is the parser's fallback zone, UTC unless one was supplied; the text is
     * built only from the validated count and zone, so no guide warning text is echoed here.
     *
     * The parser counts offset-less programmes in its own warning, and [diagnose] recovers that count and zone into
     * the [Diagnosis]; when a diagnosis is built by hand the caller states them directly. Either way the warning is
     * present only when [Diagnosis.programmesWithoutTimezone] is positive and [Diagnosis.assumedTimezone] is a zone
     * the parser can emit.
     */
    fun timezoneWarning(diagnosis: Diagnosis): String? {
        val count = diagnosis.programmesWithoutTimezone
        val zone = diagnosis.assumedTimezone
        if (count <= 0 || zone == null || !safeZoneId.matches(zone)) return null
        return "$count programmes lacked timezone: assumed $zone"
    }

    /**
     * A plain-text summary of [diagnosis] that the user can share on request. It holds counts, the guide's end time in
     * UTC, the check time, the timezone warning (when the guide's timestamps lacked offsets) and the guide's own
     * warnings. It never holds channel names, guide IDs, playlist or guide URLs, or credentials. Only the parser's
     * fixed safe warning templates are included; other text is dropped. A warning that contains a URL or a credential
     * assignment is also left out, at most 8 warnings are listed and each is cut to 200 characters, and the whole
     * summary is cut to 2,000 characters. Times java.time cannot represent are reported as "unavailable".
     */
    fun summaryText(diagnosis: Diagnosis, guideWarnings: List<String>, nowEpochSeconds: Long): String = buildString {
        appendLine("TunerOS Guide Doctor summary")
        appendLine("checked at: ${formatEpoch(nowEpochSeconds)}")
        appendLine("channels: ${diagnosis.channels}")
        appendLine("scheduled: ${diagnosis.scheduled}")
        appendLine(
            "without a schedule: ${diagnosis.withoutSchedule} (no guide ID ${diagnosis.noGuideId}, " +
                "guide ID not in the guide ${diagnosis.guideIdNotDeclared}, no programmes ${diagnosis.noProgrammes})",
        )
        appendLine("scheduled but ended: ${diagnosis.staleChannels}")
        timezoneWarning(diagnosis)?.let { appendLine("timezone: $it") }
        appendLine(
            "saved mappings: ${diagnosis.savedMappings} (for channels not in the playlist " +
                "${diagnosis.mappingsForMissingChannels}, to guide channels without a schedule ${diagnosis.mappingsToUnscheduled})",
        )
        val endsAt = diagnosis.guideEndsAtEpochSeconds
        appendLine("guide ends: " + (endsAt?.let { formatEpoch(it) } ?: "no programmes"))
        var listed = 0
        var header = false
        for (warning in guideWarnings) {
            if (listed == MAX_WARNINGS) break
            if (!safeWarning.matches(warning) || warning.contains("http", ignoreCase = true) || warning.contains("://") || credentialLike.containsMatchIn(warning)) continue
            if (!header) {
                appendLine("guide warnings:")
                header = true
            }
            appendLine("- ${warning.take(200)}")
            listed++
        }
    }.take(MAX_SUMMARY_CHARS)

    /** An unrepresentable epoch is reported as fixed text, never echoed as a number or thrown across the seam. */
    private fun formatEpoch(epochSeconds: Long): String =
        runCatching { Instant.ofEpochSecond(epochSeconds).toString() }.getOrDefault("unavailable")

    /** Lower-case words without punctuation or quality words, for example "BBC One HD" becomes [bbc, one]. */
    private fun tokens(name: String): List<String> =
        name.lowercase().split(separator).filter { it.isNotEmpty() && it !in qualityWords }

    private fun key(name: String): String = tokens(name).joinToString("")

    private fun sharedWords(name: String): Set<String> = tokens(name).filter { it.length >= 3 }.toSet()
}
