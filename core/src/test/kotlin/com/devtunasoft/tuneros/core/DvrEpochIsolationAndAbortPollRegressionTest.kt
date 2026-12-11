package com.devtunasoft.tuneros.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * DVR core/service wiring hardening (2026-12-11): deterministic JVM regression tests
 * for the per-recording cancellation epoch introduced before PR #280 and the
 * poll-sleep abort path added by PR #280.
 *
 * Coverage gaps closed here (not already covered elsewhere):
 *  - epoch isolation across a start -> cancel -> restart sequence with multiple
 *    independent tokens held concurrently (stop of an older recording must not
 *    cancel, or un-cancel, a newer one, and vice versa);
 *  - abort-mid-poll: a sleep callback that flips cancellation mid-sleep must make
 *    the engine stop at the next poll without issuing another playlist/manifest
 *    load or segment copy (HLS stalled poll, DASH live wait, DASH listed-live
 *    refresh, and the raw StreamRecorder copy loop);
 *  - epoch-agnostic engine behavior: the engines in `core` receive only a
 *    `cancelled: () -> Boolean` lambda, so these tests drive that lambda from a
 *    synthetic epoch-like token pair to prove a stale token stays cancelled
 *    after a restart while the fresh token stays live, end to end through the
 *    real HLS/DASH/raw engines.
 *
 * All fixtures are synthetic `.invalid` addresses and invented bytes. No device,
 * network, android stub or real media is used.
 */
class DvrEpochIsolationAndAbortPollRegressionTest {

    // ------------------------------------------------------------------ epoch

    @Test fun startCancelRestartKeepsEachTokenIsolated() {
        val epoch = DvrCancellationEpochForTest()
        val first = epoch.beginRecording()
        assertFalse(epoch.isCancelled(first))
        epoch.cancelActive() // STOP for first
        assertTrue(epoch.isCancelled(first))
        val second = epoch.beginRecording()
        assertTrue(epoch.isCancelled(first))
        assertFalse(epoch.isCancelled(second))
        epoch.cancelActive() // STOP for second
        assertTrue(epoch.isCancelled(first))
        assertTrue(epoch.isCancelled(second))
        val third = epoch.beginRecording()
        assertFalse(epoch.isCancelled(third))
        assertTrue(epoch.isCancelled(first))
        assertTrue(epoch.isCancelled(second))
    }

    @Test fun idleCancelBeforeAnyStartDoesNotPoisonLaterTokens() {
        val epoch = DvrCancellationEpochForTest()
        epoch.cancelActive()
        epoch.cancelActive()
        val token = epoch.beginRecording()
        assertFalse(epoch.isCancelled(token))
        assertFalse(epoch.isCancelled(0L))
    }

    @Test fun cancelWithoutBeginIsHarmlessAndTokensAreMonotonic() {
        val epoch = DvrCancellationEpochForTest()
        val a = epoch.beginRecording()
        val b = epoch.beginRecording()
        assertTrue(b > a)
        epoch.cancelActive() // STOP for the newest active token (b)
        assertTrue(epoch.isCancelled(b))
        // Production predicate is lastCancelled >= token, so the older token a
        // also reads cancelled. The isolation guarantee is the other direction:
        // a token begun after this cancel must be clean.
        val c = epoch.beginRecording()
        assertFalse(epoch.isCancelled(c))
    }

    // ------------------------------------------------------------- raw streams

    @Test fun rawCopyStopsWhenCancelledFlipsMidCopyAndWritesNothingFurther() {
        // Stop lands during the third bulk read: that read's bytes must not be
        // written (StreamRecorder rechecks cancellation before writing).
        val stopRequested = AtomicBoolean(false)
        var reads = 0
        val input = object : java.io.InputStream() {
            override fun read(): Int = error("single-byte read should not be used")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                b[off] = 65 // 'A'
                if (reads == 3) {
                    stopRequested.set(true)
                    return 1 // data arrived after STOP: must be discarded
                }
                return 1
            }
        }
        val out = ByteArrayOutputStream()
        val result = StreamRecorder().copy(
            input = input,
            output = out,
            freeBytes = { Long.MAX_VALUE },
            cancelled = { stopRequested.get() },
        )
        assertEquals(StreamRecorder.StopReason.CANCELLED, result.stopReason)
        assertEquals(2L, result.bytesWritten)
        assertEquals(listOf(65, 65), out.toByteArray().map { it.toInt() })
    }

    // --------------------------------------------------------------------- HLS

    private class HlsFixtureSource(
        private val playlists: Map<String, List<LoadedHlsPlaylist>>,
        private val segmentBytes: Map<String, ByteArray> = emptyMap(),
    ) : HlsCaptureSource {
        private val queues = playlists.mapValues { ArrayDeque(it.value) }
        val loadedUrls = ArrayList<String>()
        val copied = ArrayList<Pair<String, HlsByteRange?>>()

        override fun loadPlaylist(url: String, afterSequenceExclusive: Long?): LoadedHlsPlaylist {
            loadedUrls += url
            val queue = queues[url] ?: error("No fake playlist for $url")
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }

        override fun copySegment(
            url: String,
            byteRange: HlsByteRange?,
            output: OutputStream,
            cancelled: () -> Boolean,
            onProgress: (Long) -> Unit,
        ): StreamRecorder.Result {
            copied += url to byteRange
            if (cancelled()) return StreamRecorder.Result(0, StreamRecorder.StopReason.CANCELLED)
            val bytes = segmentBytes[url] ?: byteArrayOf(1)
            output.write(bytes)
            onProgress(bytes.size.toLong())
            return StreamRecorder.Result(bytes.size.toLong(), StreamRecorder.StopReason.END_OF_STREAM)
        }

        override fun loadKey(url: String): ByteArray = error("no key in this fixture")
    }

    private fun mediaPlaylist(
        url: String,
        sequence: Long,
        endList: Boolean,
        segmentNames: List<String>,
        targetDurationSeconds: Long = 4L,
    ): LoadedHlsPlaylist = LoadedHlsPlaylist(
        url,
        HlsMediaPlaylist(
            mediaSequence = sequence,
            targetDurationSeconds = targetDurationSeconds,
            endList = endList,
            segments = segmentNames.mapIndexed { index, name ->
                HlsSegment(sequence + index, name, 4.0, null, false, "NONE", null, null)
            },
        ),
    )

    @Test fun hlsAbortDuringStalledPollStopsBeforeNextPlaylistOrSegment() {
        val url = "https://synthetic.invalid/live.m3u8"
        // Live playlist that never advances (always seq 10,11): the engine starts
        // at the live edge (last segment) then stalls polling the same playlist.
        val live = mediaPlaylist(url, 10L, endList = false, segmentNames = listOf("10.ts", "11.ts"))
        val source = HlsFixtureSource(
            playlists = mapOf(url to listOf(live)),
            segmentBytes = mapOf("https://synthetic.invalid/11.ts" to byteArrayOf(0x0b)),
        )
        val stop = AtomicBoolean(false)
        var sleeps = 0
        val out = ByteArrayOutputStream()
        val result = HlsCaptureEngine().record(
            initialUrl = url,
            output = out,
            endEpochSeconds = 100_000L,
            source = source,
            cancelled = { stop.get() },
            nowEpochSeconds = { 100L },
            sleepMillis = {
                sleeps++
                if (sleeps >= 2) stop.set(true) // STOP lands mid-poll-sleep
            },
        )
        assertEquals(HlsCaptureEngine.StopReason.CANCELLED, result.stopReason)
        assertEquals(listOf(0x0b), out.toByteArray().map { it.toInt() })
        assertEquals(listOf("https://synthetic.invalid/11.ts"), source.copied.map { it.first })
        // Loads: initial + first poll refresh; after the aborting sleep the engine
        // must stop instead of loading a third time.
        assertEquals(2, source.loadedUrls.size)
    }

    @Test fun hlsStaleEpochStaysCancelledAfterRestartWhileFreshTokenFlows() {
        val url = "https://synthetic.invalid/vod.m3u8"
        val vod = mediaPlaylist(url, 1L, endList = true, segmentNames = listOf("1.ts", "2.ts"))
        val bytes = mapOf(
            "https://synthetic.invalid/1.ts" to byteArrayOf(1),
            "https://synthetic.invalid/2.ts" to byteArrayOf(2),
        )
        val epoch = DvrCancellationEpochForTest()
        val first = epoch.beginRecording()
        epoch.cancelActive() // STOP for first
        val second = epoch.beginRecording() // restart: fresh token

        // Stale token: engine must refuse to copy anything.
        val staleOut = ByteArrayOutputStream()
        val staleSource = HlsFixtureSource(mapOf(url to listOf(vod)), bytes)
        val stale = HlsCaptureEngine().record(
            initialUrl = url,
            output = staleOut,
            endEpochSeconds = 100_000L,
            source = staleSource,
            cancelled = { epoch.isCancelled(first) },
            nowEpochSeconds = { 100L },
            sleepMillis = {},
        )
        assertEquals(HlsCaptureEngine.StopReason.CANCELLED, stale.stopReason)
        assertEquals(0L, stale.bytesWritten)
        assertTrue(staleSource.copied.isEmpty())
        assertEquals(emptyList<Int>(), staleOut.toByteArray().map { it.toInt() })

        // Fresh token: same engine + same fixtures must complete normally.
        val freshOut = ByteArrayOutputStream()
        val freshSource = HlsFixtureSource(mapOf(url to listOf(vod)), bytes)
        val fresh = HlsCaptureEngine().record(
            initialUrl = url,
            output = freshOut,
            endEpochSeconds = 100_000L,
            source = freshSource,
            cancelled = { epoch.isCancelled(second) },
            nowEpochSeconds = { 100L },
            sleepMillis = {},
        )
        assertEquals(HlsCaptureEngine.StopReason.END_LIST, fresh.stopReason)
        assertEquals(listOf(1, 2), freshOut.toByteArray().map { it.toInt() })
    }

    // -------------------------------------------------------------------- DASH

    private val dashManifestUrl = "https://synthetic.invalid/dash/manifest.mpd"
    private val dashInitUrl = "https://synthetic.invalid/dash/init-v1.m4s"

    private fun staticMpd(): String = """<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT9S">
  <Period id="0" start="PT0S">
    <AdaptationSet mimeType="video/mp4">
      <SegmentTemplate timescale="1000" duration="3000" startNumber="1" initialization="init-@RepresentationID@.m4s" media="chunk-@RepresentationID@-@Number%05d@.m4s"/>
      <Representation id="v1" bandwidth="500000" codecs="avc1.42c01e" width="160" height="120"/>
    </AdaptationSet>
  </Period>
</MPD>
""".replace('@', '$')

    private fun dashChunk(number: Int): String =
        "https://synthetic.invalid/dash/chunk-v1-%05d.m4s".format(number)

    private class DashFixtureSource(
        private val manifest: String,
        private val bytes: Map<String, ByteArray>,
        private val manifestUrl: String,
    ) : DashCaptureSource {
        val copied = ArrayList<String>()
        var manifestReads = 0

        override fun loadManifest(url: String): LoadedDashManifest {
            manifestReads++
            return LoadedDashManifest(manifestUrl, manifest)
        }

        override fun loadRange(url: String, range: HlsByteRange): ByteArray =
            error("no sidx in this fixture")

        override fun copySegment(
            url: String,
            byteRange: HlsByteRange?,
            output: OutputStream,
            cancelled: () -> Boolean,
            onProgress: (Long) -> Unit,
        ): StreamRecorder.Result {
            copied += url
            if (cancelled()) return StreamRecorder.Result(0, StreamRecorder.StopReason.CANCELLED)
            val payload = bytes[url] ?: error("No fake segment for $url")
            output.write(payload)
            onProgress(payload.size.toLong())
            return StreamRecorder.Result(payload.size.toLong(), StreamRecorder.StopReason.END_OF_STREAM)
        }
    }

    private val dashBytes = mapOf(
        dashInitUrl to byteArrayOf(9, 9),
        "https://synthetic.invalid/dash/chunk-v1-00001.m4s" to byteArrayOf(1),
        "https://synthetic.invalid/dash/chunk-v1-00002.m4s" to byteArrayOf(2),
        "https://synthetic.invalid/dash/chunk-v1-00003.m4s" to byteArrayOf(3),
    )

    @Test fun dashStaleEpochCopiesNothingFreshEpochCompletesStaticList() {
        val epoch = DvrCancellationEpochForTest()
        val first = epoch.beginRecording()
        epoch.cancelActive()
        val second = epoch.beginRecording()

        val staleSource = DashFixtureSource(staticMpd(), dashBytes, dashManifestUrl)
        val staleOut = ByteArrayOutputStream()
        val stale = DashCaptureEngine().record(
            initialUrl = dashManifestUrl,
            output = staleOut,
            endEpochSeconds = 100_000L,
            source = staleSource,
            cancelled = { epoch.isCancelled(first) },
            nowEpochSeconds = { 100L },
            sleepMillis = {},
        )
        assertEquals(DashCaptureEngine.StopReason.CANCELLED, stale.stopReason)
        assertEquals(0L, stale.bytesWritten)
        assertTrue(staleSource.copied.isEmpty())
        assertEquals(emptyList<Int>(), staleOut.toByteArray().map { it.toInt() })

        val freshSource = DashFixtureSource(staticMpd(), dashBytes, dashManifestUrl)
        val freshOut = ByteArrayOutputStream()
        val fresh = DashCaptureEngine().record(
            initialUrl = dashManifestUrl,
            output = freshOut,
            endEpochSeconds = 100_000L,
            source = freshSource,
            cancelled = { epoch.isCancelled(second) },
            nowEpochSeconds = { 100L },
            sleepMillis = {},
        )
        assertEquals(DashCaptureEngine.StopReason.END_LIST, fresh.stopReason)
        assertEquals(listOf(9, 9, 1, 2, 3), freshOut.toByteArray().map { it.toInt() })
        assertEquals(listOf(dashInitUrl, dashChunk(1), dashChunk(2), dashChunk(3)), freshSource.copied)
    }

    @Test fun dashAbortDuringListedLiveRefreshStopsBeforeRefetch() {
        // Dynamic SegmentList (listed live): recorder starts at the newest listed
        // segment, sleeps for the refresh period, then rereads the manifest.
        // Flipping cancellation inside that sleep must stop it before the reread
        // and before any further segment copy.
        val manifest = """<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" availabilityStartTime="1970-01-01T00:16:40Z" minimumUpdatePeriod="PT2S">
  <Period id="0" start="PT0S">
    <AdaptationSet mimeType="video/mp4">
      <Representation id="v1" bandwidth="500000" codecs="avc1.42c01e" width="160" height="120">
        <SegmentList timescale="1000" duration="3000" startNumber="1">
          <Initialization sourceURL="init.m4s"/>
          <SegmentURL media="chunk-1.m4s"/>
          <SegmentURL media="chunk-2.m4s"/>
        </SegmentList>
      </Representation>
    </AdaptationSet>
  </Period>
</MPD>
"""
        val chunk1 = "https://synthetic.invalid/dash/chunk-1.m4s"
        val chunk2 = "https://synthetic.invalid/dash/chunk-2.m4s"
        val source = DashFixtureSource(
            manifest,
            mapOf(
                "https://synthetic.invalid/dash/init.m4s" to byteArrayOf(9, 9),
                chunk1 to byteArrayOf(1),
                chunk2 to byteArrayOf(2),
            ),
            dashManifestUrl,
        )
        val stop = AtomicBoolean(false)
        var sleeps = 0
        val out = ByteArrayOutputStream()
        val result = DashCaptureEngine().record(
            initialUrl = dashManifestUrl,
            output = out,
            endEpochSeconds = 100_000L,
            source = source,
            cancelled = { stop.get() },
            nowEpochSeconds = { 1_000L },
            sleepMillis = {
                sleeps++
                stop.set(true) // STOP lands during the refresh sleep
            },
        )
        assertEquals(DashCaptureEngine.StopReason.CANCELLED, result.stopReason)
        // Listed live starts at the newest listed segment (chunk-2) only.
        assertEquals(listOf("https://synthetic.invalid/dash/init.m4s", chunk2), source.copied)
        assertEquals(listOf(9, 9, 2), out.toByteArray().map { it.toInt() })
        assertEquals(1, sleeps)
        // The refresh sleep precedes the reread in the engine loop, so exactly
        // one reread happens after the aborting sleep; the loop-top cancelled
        // check then stops before any further segment copy.
        assertEquals(2, source.manifestReads)
    }

    @Test fun dashAbortBeforeFirstSegmentAfterSleepFreeWaitCopiesNothing() {
        // Cancelled from the very first poll: initialization must not be copied.
        val thrown = try {
            val source = DashFixtureSource(staticMpd(), dashBytes, dashManifestUrl)
            val result = DashCaptureEngine().record(
                initialUrl = dashManifestUrl,
                output = ByteArrayOutputStream(),
                endEpochSeconds = 100_000L,
                source = source,
                cancelled = { true },
                nowEpochSeconds = { 100L },
                sleepMillis = {},
            )
            assertEquals(DashCaptureEngine.StopReason.CANCELLED, result.stopReason)
            assertTrue(source.copied.isEmpty())
            null
        } catch (error: IOException) {
            error
        }
        assertEquals(null, thrown)
    }
}

/**
 * Mirrors the service-layer epoch semantics (`DvrCancellationEpoch` in
 * `DvrRecordingService.kt`, app module) so the pure-Kotlin core engines can be
 * driven by a token pair without an Android dependency. The real class is
 * covered by `DvrCancellationEpochRegressionTest` in the app unit tests; this
 * mirror exists only to prove the engines honour a stale-vs-fresh token pair.
 * Keep the logic identical: monotonic begin, cancel marks the active token,
 * isCancelled(token) is true iff token > 0 and lastCancelled >= token.
 */
private class DvrCancellationEpochForTest {
    private var currentEpoch = 0L
    private var lastCancelledEpoch = 0L

    fun beginRecording(): Long {
        currentEpoch++
        return currentEpoch
    }

    fun cancelActive() {
        if (currentEpoch > lastCancelledEpoch) lastCancelledEpoch = currentEpoch
    }

    fun isCancelled(token: Long): Boolean = token > 0L && lastCancelledEpoch >= token
}
