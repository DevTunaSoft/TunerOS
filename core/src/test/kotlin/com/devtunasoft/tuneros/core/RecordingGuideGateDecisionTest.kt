package com.devtunasoft.tuneros.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * DVR-07 guide Record gate decision (2026-12-11): the guide's Record action must not
 * refuse a programme merely because its stream URL looks like DASH (.mpd), HLS (.m3u8)
 * or a raw/progressive URL. Whether the manifest behind the URL is actually recordable
 * (one period, one video track, unprotected, supported addressing) is decided fail-closed
 * by the recording service/core planner, never by the guide button. The guide refuses only
 * a URL the service could never accept: blank, non-http(s), or http(s) without a host.
 *
 * Before this contract the decision was implicit in [DvrRecordingService] only, and
 * FEATURE_STATUS claimed the guide refused DASH with "DASH recording is not enabled yet"
 * although no such gate existed in source. These tests pin the explicit pure-core decision
 * the guide now consults, so a future UI refusal for DASH would fail here.
 *
 * All URLs are synthetic `.invalid` canaries; nothing contacts a provider.
 */
class RecordingGuideGateDecisionTest {

    private fun channel(url: String) = Channel(
        id = "ch-gate",
        name = "Gate Channel",
        group = "synthetic",
        streamUrl = url,
    )

    private fun program() = GuideProgram(
        channelId = "ch-gate",
        title = "Gate Programme",
        startEpochSeconds = 1_700_000_000L,
        endEpochSeconds = 1_700_003_600L,
    )

    @Test
    fun dashMpdUrlIsAdmittedToTheVerifiedServicePath() {
        val decision = RecordingPolicy.guideRecordDecision(channel("https://example.invalid/live.mpd"), program())
        assertEquals(RecordingGuideDecision.Admit, decision)
    }

    @Test
    fun dashMpdUrlWithQueryIsAdmitted() {
        val decision = RecordingPolicy.guideRecordDecision(
            channel("https://example.invalid/live.mpd?token=CANARY_GATE_1"),
            program(),
        )
        assertEquals(RecordingGuideDecision.Admit, decision)
    }

    @Test
    fun hlsAndRawUrlsRemainAdmitted() {
        assertEquals(
            RecordingGuideDecision.Admit,
            RecordingPolicy.guideRecordDecision(channel("https://example.invalid/live.m3u8"), program()),
        )
        assertEquals(
            RecordingGuideDecision.Admit,
            RecordingPolicy.guideRecordDecision(channel("http://example.invalid/movie.mp4"), program()),
        )
    }

    @Test
    fun blankAndNonHttpUrlsAreRefusedByTheGuideGate() {
        assertTrue(
            RecordingPolicy.guideRecordDecision(channel(""), program()) is RecordingGuideDecision.Refuse,
        )
        assertTrue(
            RecordingPolicy.guideRecordDecision(channel("  "), program()) is RecordingGuideDecision.Refuse,
        )
        assertTrue(
            RecordingPolicy.guideRecordDecision(channel("file:///data/local/tmp/clip.ts"), program()) is RecordingGuideDecision.Refuse,
        )
        assertTrue(
            RecordingPolicy.guideRecordDecision(channel("rtsp://example.invalid/live"), program()) is RecordingGuideDecision.Refuse,
        )
    }

    @Test
    fun httpUrlWithoutAHostIsRefusedByTheGuideGate() {
        assertTrue(
            RecordingPolicy.guideRecordDecision(channel("https:///live.mpd"), program()) is RecordingGuideDecision.Refuse,
        )
        assertTrue(
            RecordingPolicy.guideRecordDecision(channel("not a url"), program()) is RecordingGuideDecision.Refuse,
        )
    }

    @Test
    fun refusalCarriesNoUrlOrCredentialText() {
        val canary = "CANARY_GATE_SECRET_1"
        val decision = RecordingPolicy.guideRecordDecision(
            channel("https://example.invalid/live.mpd?token=$canary"),
            program(),
        )
        // This URL is admissible, so no refusal text exists; assert the refusal shape
        // itself never echoes the source URL for the refused shapes.
        assertEquals(RecordingGuideDecision.Admit, decision)
        val refused = RecordingPolicy.guideRecordDecision(
            channel("https://:pass@$canary.invalid/live.mpd"),
            program(),
        )
        if (refused is RecordingGuideDecision.Refuse) {
            assertFalse(refused.reason.contains(canary), "refusal must not echo the source URL")
            assertFalse(refused.reason.contains("pass"), "refusal must not echo credentials")
        }
    }

    @Test
    fun refusedUrlStillFailsRecordingRequestConstruction() {
        // The core model stays fail-closed independently of the guide gate:
        // a non-http(s) URL can never become a RecordingRequest.
        assertFailsWith<IllegalArgumentException> {
            RecordingRequest("bad", "ch-gate", "Bad", "file:///tmp/clip.ts", 1L, 2L)
        }
        assertFailsWith<IllegalArgumentException> {
            RecordingRequest("bad", "ch-gate", "Bad", "rtsp://example.invalid/live", 1L, 2L)
        }
    }

    @Test
    fun protectedDashStillRefusesAtThePlannerNotTheGuide() {
        // The guide admits the .mpd URL; the fail-closed refusal for protected DASH
        // lives in DashManifest.plan (ContentProtection), which the service maps to
        // FAILED/PARTIAL with "DASH recording is not supported". Pin that split here.
        val protectedMpd = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S">
            <Period id="p1"><AdaptationSet contentType="video" mimeType="video/mp4">
            <ContentProtection schemeIdUri="urn:example:canary"/>
            <Representation id="v1" bandwidth="1000">
            <SegmentTemplate timescale="1000" duration="1000" startNumber="1"
              media="${'$'}Number${'$'}.m4s" initialization="init.m4s"/>
            </Representation></AdaptationSet></Period>
            </MPD>
        """.trimIndent()
        val planned = DashManifest.plan(protectedMpd)
        assertTrue(planned is DashPlanOutcome.Unsupported, "protected DASH must refuse at the planner, got $planned")
        assertEquals(
            RecordingGuideDecision.Admit,
            RecordingPolicy.guideRecordDecision(channel("https://example.invalid/live.mpd"), program()),
        )
    }
}
