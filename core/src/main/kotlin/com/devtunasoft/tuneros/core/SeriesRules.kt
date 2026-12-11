package com.devtunasoft.tuneros.core

/**
 * A series rule records every programme whose title matches, on one channel or on any channel. A title matches exactly
 * after normalisation: letters and digits in lower case, and every other run of characters as one space. The id is the
 * normalised title and the channel, so the same rule added twice is one rule.
 */
data class SeriesRule(val titleKey: String, val channelId: String?) {
    init {
        require(titleKey.isNotEmpty())
        require(channelId == null || channelId.isNotEmpty())
    }

    /** The storage key: the normalised title, a separator that titles cannot contain, then the channel or `*`. */
    val id: String get() = "$titleKey|${channelId ?: "*"}"
}

object SeriesRules {
    /** The most rules the planner accepts, so one guide is matched within a fixed budget. */
    const val MAX_RULES = 50

    /** The normalised title of [title], or null when it has no letters or digits to match on. */
    fun titleKeyOf(title: String): String? {
        val out = StringBuilder(title.length)
        var pendingSpace = false
        var offset = 0
        while (offset < title.length) {
            val codePoint = title.codePointAt(offset)
            offset += Character.charCount(codePoint)
            if (Character.isLetterOrDigit(codePoint)) {
                if (pendingSpace && out.isNotEmpty()) out.append(' ')
                appendLower(out, codePoint)
                pendingSpace = false
            } else {
                pendingSpace = true
            }
        }
        return if (out.isEmpty()) null else out.toString()
    }

    /** A rule for [title] on [channelId], or null when the title has nothing to match on. */
    fun ruleFor(title: String, channelId: String?): SeriesRule? {
        val key = titleKeyOf(title) ?: return null
        return SeriesRule(key, channelId?.takeIf { it.isNotEmpty() })
    }

    /** Whether [program] is one [rule] names: the same title after normalisation, on the rule's channel if it has one. */
    fun matches(rule: SeriesRule, program: GuideProgram): Boolean =
        (rule.channelId == null || rule.channelId == program.channelId) && titleMatches(rule.titleKey, program.title)

    /**
     * The programmes to record for [rules]: each programme that starts after [nowEpochSeconds] and matches at least one
     * rule, once, in guide order: a repeated entry collapses, distinct programmes sharing a start are kept. Titles
     * are compared without allocating, so a large guide is matched within a bounded budget; only the planned
     * programmes are kept.
     */
    fun plan(rules: List<SeriesRule>, programs: List<GuideProgram>, nowEpochSeconds: Long): List<GuideProgram> {
        require(rules.size <= MAX_RULES)
        if (rules.isEmpty()) return emptyList()
        val planned = ArrayList<GuideProgram>()
        val seen = HashSet<Triple<String, Long, String>>()
        for (program in programs) {
            if (program.startEpochSeconds <= nowEpochSeconds) continue
            if (rules.none { matches(it, program) }) continue
            val key = Triple(program.channelId, program.startEpochSeconds, titleKeyOf(program.title) ?: program.title)
            if (seen.add(key)) planned += program
        }
        return planned
    }

    /** Whether [title] normalises to [key], walked without allocating. [key] is already normalised. */
    private fun titleMatches(key: String, title: String): Boolean {
        var position = 0
        var pendingSpace = false
        var started = false
        var offset = 0
        while (offset < title.length) {
            val codePoint = title.codePointAt(offset)
            offset += Character.charCount(codePoint)
            if (Character.isLetterOrDigit(codePoint)) {
                if (pendingSpace && started) {
                    if (position >= key.length || key[position] != ' ') return false
                    position++
                }
                position = matchLower(key, position, codePoint)
                if (position < 0) return false
                started = true
                pendingSpace = false
            } else {
                pendingSpace = true
            }
        }
        return position == key.length
    }

    private fun appendLower(out: StringBuilder, codePoint: Int) {
        val lower = Character.toLowerCase(codePoint)
        if (lower <= Char.MAX_VALUE.code) {
            out.append(lower.toChar())
        } else {
            val value = lower - Character.MIN_SUPPLEMENTARY_CODE_POINT
            out.append(('\uD800'.code + (value ushr 10)).toChar())
            out.append(('\uDC00'.code + (value and 0x3FF)).toChar())
        }
    }

    /** The next key position after a lower-cased code point, or -1 when it does not match. */
    private fun matchLower(key: String, position: Int, codePoint: Int): Int {
        val lower = Character.toLowerCase(codePoint)
        if (lower <= Char.MAX_VALUE.code) {
            if (position >= key.length || key[position] != lower.toChar()) return -1
            return position + 1
        }
        if (position + 1 >= key.length) return -1
        val value = lower - Character.MIN_SUPPLEMENTARY_CODE_POINT
        if (key[position] != ('\uD800'.code + (value ushr 10)).toChar() ||
            key[position + 1] != ('\uDC00'.code + (value and 0x3FF)).toChar()
        ) return -1
        return position + 2
    }
}
