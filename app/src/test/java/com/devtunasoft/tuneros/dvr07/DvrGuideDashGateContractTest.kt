package com.devtunasoft.tuneros.dvr07

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DVR-07 source contracts: the guide Record gate must admit DASH programs to the
 * verified recording service path. Before this contract the admission was implicit
 * (FEATURE_STATUS claimed a UI refusal that did not exist in source); now both the
 * immediate Record action and the scheduled/series reservation consult the pure-core
 * `RecordingPolicy.guideRecordDecision`, and the fail-closed refusals for unsupported
 * manifests stay in the service/core planner.
 *
 * Source text only; no android.* stub, device, URL, credential or media.
 */
class DvrGuideDashGateContractTest {

    private val mainActivity: String get() = Dvr07Sources.mainActivity()
    private val recordingModels: String get() = Dvr07Sources.recordingModels()
    private val service: String get() = Dvr07Sources.service()

    private fun body(signature: String): String = Dvr07Sources.member(mainActivity, signature)

    /** Drops // line comments so prose mentioning a format cannot trip format checks. */
    private fun stripComments(code: String): String =
        code.lineSequence().joinToString("\n") { line ->
            if (line.trimStart().startsWith("*") || line.trimStart().startsWith("/*")) ""
            else line.substringBefore("//")
        }

    @Test
    fun immediateRecordConsultsTheGuideGateBeforeStarting() {
        val body = Dvr07Sources.compact(body("private fun recordFocusedProgram()"))
        val gate = body.indexOf("RecordingPolicy.guideRecordDecision(channel, program)")
        val ended = body.indexOf("\"That program has already ended\"")
        val start = body.indexOf("startRecordingWithNotificationPermission(intent)")
        assertTrue("immediate Record must consult the guide gate", gate >= 0)
        assertTrue("gate must run before the ended-programme refusal", gate < ended)
        assertTrue("gate must run before the service start", gate < start)
        assertTrue(
            "a guide refusal must be shown and must not start the service",
            body.contains("is RecordingGuideDecision.Refuse") &&
                body.contains("showStatus(decision.reason)"),
        )
    }

    @Test
    fun scheduledAndSeriesReservationConsultsTheSameGuideGate() {
        val body = Dvr07Sources.compact(body("private fun reserveRecording("))
        val gate = body.indexOf("RecordingPolicy.guideRecordDecision(channel, program)")
        val insert = body.indexOf("insertIfAbsent(entry)")
        assertTrue("scheduled reservation must consult the same guide gate", gate >= 0)
        assertTrue("gate must refuse before any schedule row is written", gate >= 0 && gate < insert)
        assertTrue(
            "a guide refusal must not reserve the programme",
            body.contains("Reservation.Refused(decision.reason)"),
        )
    }

    @Test
    fun guideRefusalIsReportedOnTheStatusLine() {
        val body = Dvr07Sources.compact(body("private fun statusFor("))
        assertTrue(
            "the refused reservation must surface its fixed reason",
            body.contains("is Reservation.Refused -> outcome.reason"),
        )
    }

    @Test
    fun noDashFormatRefusalRemainsInTheGuide() {
        // The stale refusal string must never return to the guide, and no path-based
        // format check may gate the Record button (comments excluded).
        for ((label, source) in listOf("MainActivity" to mainActivity, "RecordingModels" to recordingModels)) {
            assertFalse(
                "$label must not refuse DASH recording in the UI",
                stripComments(source).contains("DASH recording is not enabled yet"),
            )
        }
        val recordBody = stripComments(Dvr07Sources.compact(body("private fun recordFocusedProgram()")))
        assertFalse(
            "the Record button must not branch on the URL extension",
            recordBody.contains(".mpd") || recordBody.contains(".m3u8"),
        )
        val reserveBody = stripComments(Dvr07Sources.compact(body("private fun reserveRecording(")))
        assertFalse(
            "scheduled reservation must not branch on the URL extension",
            reserveBody.contains(".mpd") || reserveBody.contains(".m3u8"),
        )
    }

    @Test
    fun coreGateAdmitsDashAndRefusesOnlyUnrecordableUrls() {
        val models = Dvr07Sources.compact(stripComments(recordingModels))
        assertTrue(
            "core gate must exist",
            models.contains("fun guideRecordDecision(channel: Channel, program: GuideProgram): RecordingGuideDecision"),
        )
        assertTrue(
            "core gate must admit the DASH service path by default",
            models.contains("return RecordingGuideDecision.Admit"),
        )
        assertTrue(
            "core gate refusal reason must be a fixed string",
            models.contains("GUIDE_UNRECORDABLE_REASON = \"This channel has no recordable stream address\""),
        )
    }

    @Test
    fun serviceStillRefusesUnsupportedDashFailClosed() {
        val dash = Dvr07Sources.compact(Dvr07Sources.member(service, "private fun captureDash("))
        assertTrue(
            "unsupported DASH must still fail closed at the service boundary",
            dash.contains("DashCaptureEngine.StopReason.UNSUPPORTED") &&
                dash.contains("\"DASH recording is not supported\""),
        )
        val capture = Dvr07Sources.compact(Dvr07Sources.member(service, "private fun capture("))
        assertTrue(
            "the service must still route detected DASH manifests to captureDash",
            capture.contains("manifestType == \"DASH\"") && capture.contains("captureDash("),
        )
    }
}
