package com.devtunasoft.tuneros.guide

import com.devtunasoft.tuneros.core.GuideParser
import com.devtunasoft.tuneros.core.GuideProgram
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * XMLTV description display: descriptions are retained by the parser within its existing
 * 2,048-character cap, and the guide's detail surfaces must show a bounded, whitespace-collapsed
 * form. Null/empty/blank descriptions add nothing; nothing unbounded reaches a View.
 */
class GuideProgramDetailPolicyTest {
    private fun program(description: String?, title: String = "News") =
        GuideProgram("c", title, 0L, 3600L, description)

    @Test
    fun nullEmptyAndBlankDescriptionsRenderAsNone() {
        assertNull(GuideProgramDetailPolicy.displayDescription(null, 256))
        assertNull(GuideProgramDetailPolicy.displayDescription("", 256))
        assertNull(GuideProgramDetailPolicy.displayDescription("   \n\t  ", 256))
        // No description line is invented on either surface.
        assertEquals("Alpha · News", GuideProgramDetailPolicy.statusText("Alpha", program(null)))
        assertEquals("Alpha · News", GuideProgramDetailPolicy.statusText("Alpha", program("")))
        assertEquals("Alpha · News", GuideProgramDetailPolicy.statusText("Alpha", program("   ")))
        assertEquals(
            "Alpha · News\n1 Jan 10:00 – 11:00",
            GuideProgramDetailPolicy.detailText("Alpha", program(null), "1 Jan 10:00 – 11:00"),
        )
    }

    @Test
    fun anAbsentProgrammeKeepsThePreviousStatusLine() {
        assertEquals("Alpha", GuideProgramDetailPolicy.statusText("Alpha", null))
        // Channel focus (program == null) never gains a description.
        assertEquals("Alpha", GuideProgramDetailPolicy.statusText("Alpha", program(null, title = "")))
    }

    @Test
    fun aDescriptionIsTrimmedAndWhitespaceCollapsed() {
        assertEquals(
            "Detailed synopsis here",
            GuideProgramDetailPolicy.displayDescription("  Detailed\n synopsis\t here  ", 256),
        )
        val status = GuideProgramDetailPolicy.statusText("Alpha", program("  Detailed\n synopsis  "))
        assertEquals("Alpha · News — Detailed synopsis", status)
        assertFalse(status.contains("\n"))
    }

    @Test
    fun aDescriptionIsCappedAtTheSurfaceBound() {
        val long = "d".repeat(GuideParser.MAX_DESCRIPTION_CHARS) // parser-retained maximum
        val statusDescription = GuideProgramDetailPolicy.displayDescription(
            long, GuideProgramDetailPolicy.MAX_STATUS_DESCRIPTION_CHARS,
        )
        assertEquals(GuideProgramDetailPolicy.MAX_STATUS_DESCRIPTION_CHARS, statusDescription!!.length)
        val dialogDescription = GuideProgramDetailPolicy.displayDescription(
            long, GuideProgramDetailPolicy.MAX_DIALOG_DESCRIPTION_CHARS,
        )
        assertEquals(GuideProgramDetailPolicy.MAX_DIALOG_DESCRIPTION_CHARS, dialogDescription!!.length)
        // Even a hand-built value longer than the parser cap is capped by the policy.
        val overlong = "x".repeat(10_000)
        assertEquals(
            256,
            GuideProgramDetailPolicy.displayDescription(overlong, 256)!!.length,
        )
        // Truncation never leaves trailing whitespace.
        val padded = "a ".repeat(300)
        val shown = GuideProgramDetailPolicy.displayDescription(padded, 255)!!
        assertFalse(shown.endsWith(" "))
        assertTrue(shown.length <= 255)
    }

    @Test
    fun aNonPositiveCapIsRejected() {
        try {
            GuideProgramDetailPolicy.displayDescription("x", 0)
            fail("a zero cap must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun theStatusLineIsBoundedEvenWithLongNames() {
        val status = GuideProgramDetailPolicy.statusText(
            "C".repeat(600),
            program("d".repeat(GuideParser.MAX_DESCRIPTION_CHARS), title = "T".repeat(400)),
        )
        assertTrue(
            "status length ${status.length} exceeds headline + status-description budget",
            status.length <= GuideProgramDetailPolicy.MAX_HEADLINE_CHARS + 3 +
                GuideProgramDetailPolicy.MAX_STATUS_DESCRIPTION_CHARS,
        )
    }

    @Test
    fun theDetailDialogShowsHeadlineTimeAndBoundedDescription() {
        val text = GuideProgramDetailPolicy.detailText(
            "Alpha",
            program("A detailed synopsis."),
            "1 Jan 10:00 – 11:00",
        )
        assertEquals("Alpha · News\n1 Jan 10:00 – 11:00\nA detailed synopsis.", text)
        // A long retained description is shown bounded, never whole.
        val longText = GuideProgramDetailPolicy.detailText(
            "Alpha",
            program("d".repeat(GuideParser.MAX_DESCRIPTION_CHARS)),
            "1 Jan 10:00 – 11:00",
        )
        assertTrue(
            longText.length <= "Alpha · News\n1 Jan 10:00 – 11:00\n".length +
                GuideProgramDetailPolicy.MAX_DIALOG_DESCRIPTION_CHARS,
        )
    }

    @Test
    fun parserRetainedDescriptionsFlowIntoTheDisplayPolicy() {
        // End to end on the JVM: parser cap (2,048) -> display cap. Overlong XMLTV text is
        // retained shortened by the parser, then shown shortened again by the surface bound.
        val xml = """<tv><programme channel="c" start="20261108100000 +0000" stop="20261108110000 +0000">""" +
            "<title>News</title><desc>" + "d".repeat(3_000) + "</desc></programme></tv>"
        val guide = GuideParser.parse(ByteArrayInputStream(xml.toByteArray()))
        val retained = guide.programs.single().description!!
        assertEquals(GuideParser.MAX_DESCRIPTION_CHARS, retained.length)
        assertTrue(guide.warnings.any { it.contains("descriptions shortened") })
        val shown = GuideProgramDetailPolicy.displayDescription(
            retained, GuideProgramDetailPolicy.MAX_STATUS_DESCRIPTION_CHARS,
        )!!
        assertEquals(GuideProgramDetailPolicy.MAX_STATUS_DESCRIPTION_CHARS, shown.length)
        assertEquals("Alpha · News", GuideProgramDetailPolicy.statusText("Alpha", program(null)))
    }

    @Test
    fun theTimelineLabelKeepsItsEstablishedCommaForm() {
        // GuideFocusChecks compares view contentDescription strings and the TV layout script
        // greps the uiautomator dump for content-desc="QA One, ...". The comma form must not
        // drift under the status-line headline separator.
        assertEquals("Alpha, News", GuideProgramDetailPolicy.timelineLabel("Alpha", "News"))
        assertEquals("Alpha", GuideProgramDetailPolicy.timelineLabel("Alpha", null))
        assertEquals("Alpha", GuideProgramDetailPolicy.timelineLabel("Alpha", ""))
        assertEquals("Alpha, News", GuideProgramDetailPolicy.timelineLabel("Alpha", "  News  "))
        assertTrue(
            GuideProgramDetailPolicy.timelineLabel("Alpha", "News")
                .startsWith("Alpha, "),
        )
    }

    @Test
    fun emptyXmltvDescriptionElementsYieldNoDisplayText() {
        val xml = """<tv><programme channel="c" start="20261108100000 +0000" stop="20261108110000 +0000">""" +
            "<title>News</title><desc>   </desc></programme>" +
            """<programme channel="c" start="20261108110000 +0000" stop="20261108120000 +0000">""" +
            "<title>Later</title></programme></tv>"
        val guide = GuideParser.parse(ByteArrayInputStream(xml.toByteArray()))
        assertEquals("", guide.programs[0].description)
        assertNull(guide.programs[1].description)
        assertNull(
            GuideProgramDetailPolicy.displayDescription(
                guide.programs[0].description, GuideProgramDetailPolicy.MAX_STATUS_DESCRIPTION_CHARS,
            ),
        )
        assertEquals(
            "Alpha · News",
            GuideProgramDetailPolicy.statusText("Alpha", guide.programs[0]),
        )
        assertEquals(
            "Alpha · Later",
            GuideProgramDetailPolicy.statusText("Alpha", guide.programs[1]),
        )
    }
}
