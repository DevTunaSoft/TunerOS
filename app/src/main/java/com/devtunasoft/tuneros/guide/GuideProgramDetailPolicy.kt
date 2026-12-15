package com.devtunasoft.tuneros.guide

import com.devtunasoft.tuneros.core.GuideParser
import com.devtunasoft.tuneros.core.GuideProgram

/**
 * Bounded text for the focused programme's detail surfaces.
 *
 * Descriptions are retained by [GuideParser] only up to its existing 2,048-character cap, but
 * retention does not mean the UI must hand a full description to every View on every focus move.
 * This policy collapses whitespace, trims, and caps what a single status/accessibility/detail
 * surface receives. Null, empty and whitespace-only descriptions render as no description.
 *
 * No Android dependency: the rule is asserted on the JVM. Callers format times and own the Views.
 */
object GuideProgramDetailPolicy {
    /** Cap for a description on the single-line status surface. */
    const val MAX_STATUS_DESCRIPTION_CHARS = 256

    /** Cap for a description in the programme-info dialog. */
    const val MAX_DIALOG_DESCRIPTION_CHARS = 1024

    /** Cap for names/titles joined into one detail string. Parser already bounds these to 256. */
    const val MAX_HEADLINE_CHARS = 512

    /**
     * The description text worth showing, or null when there is none. Whitespace is collapsed so a
     * provider synopsis cannot inject line breaks or padding into the status line, and the result
     * is capped at [maxChars]. A description the parser retained is never longer than
     * [GuideParser.MAX_DESCRIPTION_CHARS]; a hand-built or future longer value is still capped here.
     */
    fun displayDescription(description: String?, maxChars: Int): String? {
        require(maxChars > 0) { "maxChars must be positive" }
        val collapsed = description?.trim()?.replace(WHITESPACE, " ") ?: return null
        if (collapsed.isEmpty()) return null
        return if (collapsed.length <= maxChars) collapsed else collapsed.take(maxChars).trimEnd()
            .ifEmpty { null }
    }

    /** One-line headline for the status line: channel, then title when present. */
    fun headline(channelName: String, title: String?): String {
        val name = channelName.trim().replace(WHITESPACE, " ")
        val heading = when {
            name.isEmpty() && title.isNullOrBlank() -> ""
            name.isEmpty() -> title.orEmpty()
            title.isNullOrBlank() -> name
            else -> name + " · " + title.trim().replace(WHITESPACE, " ")
        }
        return heading.take(MAX_HEADLINE_CHARS).trimEnd()
    }

    /**
     * Headline for the timeline's accessibility label: "channel, title". The comma form is the
     * established label `GuideFocusChecks` compares against, so it must not change with the
     * status-line separator. Whitespace is collapsed and the result capped.
     */
    fun timelineLabel(channelName: String, title: String?): String {
        val name = channelName.trim().replace(WHITESPACE, " ")
        val heading = when {
            name.isEmpty() && title.isNullOrBlank() -> ""
            name.isEmpty() -> title.orEmpty().trim().replace(WHITESPACE, " ")
            title.isNullOrBlank() -> name
            else -> name + ", " + title.trim().replace(WHITESPACE, " ")
        }
        return heading.take(MAX_HEADLINE_CHARS).trimEnd()
    }

    /**
     * Status-line text for the focused programme. With a description: headline, then the bounded
     * description after an em dash separator. Without one, this is exactly the headline the guide
     * showed before descriptions were displayed, so existing status checks are unchanged.
     */
    fun statusText(channelName: String, program: GuideProgram?): String {
        val heading = headline(channelName, program?.title)
        val description = displayDescription(program?.description, MAX_STATUS_DESCRIPTION_CHARS)
            ?: return heading
        return if (heading.isEmpty()) description else heading + " — " + description
    }

    /**
     * Programme-info dialog text. [timeRange] is caller-formatted (the Activity owns the zone and
     * formatter). The description is bounded by [MAX_DIALOG_DESCRIPTION_CHARS]; a missing
     * description is omitted rather than shown as a blank or placeholder line.
     */
    fun detailText(channelName: String, program: GuideProgram, timeRange: String): String {
        val lines = ArrayList<String>(4)
        val heading = headline(channelName, program.title)
        if (heading.isNotEmpty()) lines += heading
        val range = timeRange.trim().replace(WHITESPACE, " ")
        if (range.isNotEmpty()) lines += range
        displayDescription(program.description, MAX_DIALOG_DESCRIPTION_CHARS)?.let { lines += it }
        return lines.joinToString("\n")
    }

    private val WHITESPACE = Regex("\\s+")
}
