package com.devtunasoft.tuneros.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Deterministic regression coverage for the remaining [SourceDownloader] seams named by the
 * handoff gap: multi-hop redirect policy (downgrade on a later hop, the exact five-redirect
 * bound across every redirect status code, relative/scheme-relative resolution), gzip
 * trigger discrimination (magic bytes vs Content-Encoding vs .gz suffix, truncated bodies),
 * decompressed-cap boundaries, and the single-byte / zero-length zero-read paths.
 * CoreTest, SourceDownloaderRedirectRegressionTest and SourceSniffBoundaryRegressionTest
 * already cover single-hop downgrade, the repeating-location loop bound, bulk-read stalls,
 * and one/two-byte probe bodies; those cases are not repeated here. Every fixture is
 * synthetic; no provider URL or credential is used.
 */
class SourceDownloaderRedirectGzipRegressionTest {
    private class Response(
        val status: Int = HttpURLConnection.HTTP_OK,
        val location: String? = null,
        val body: ByteArray = byteArrayOf(),
        val encoding: String? = null,
        val stream: () -> InputStream = { ByteArrayInputStream(body) },
    )

    private class FakeConnection(url: URL, private val response: Response) : HttpURLConnection(url) {
        var disconnected = false
            private set

        override fun connect() {}
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = response.status
        override fun getInputStream(): InputStream = response.stream()
        override fun getHeaderField(name: String?): String? = if (name == "Location") response.location else null
        override fun getContentEncoding(): String? = response.encoding
    }

    private class Harness(responses: List<Response>) {
        val connections = mutableListOf<FakeConnection>()
        val urls = mutableListOf<String>()
        val downloader = SourceDownloader { url ->
            urls += url.toString()
            val response = responses[minOf(connections.size, responses.lastIndex)]
            FakeConnection(url, response).also { connections += it }
        }
    }

    private fun gzipped(payload: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(payload) }
    }.toByteArray()

    private fun gzipped(text: String): ByteArray = gzipped(text.toByteArray(Charsets.UTF_8))

    // ---------- Redirect chains ----------

    @Test fun httpsDowngradeOnSecondHopIsRefusedWithoutFetchingTheHttpTarget() {
        val marker = "SYNTHETIC-CANARY-9001"
        val harness = Harness(
            listOf(
                Response(status = 302, location = "https://edge.invalid/feed"),
                Response(status = 302, location = "http://edge.invalid/$marker"),
            ),
        )
        val failure = assertFailsWith<IllegalArgumentException> {
            harness.downloader.open("https://origin.invalid/feed", 100)
        }
        assertEquals("HTTPS source redirected to insecure HTTP", failure.message)
        assertFalse(failure.message!!.contains(marker))
        assertEquals(
            listOf("https://origin.invalid/feed", "https://edge.invalid/feed"),
            harness.urls,
            "The insecure target must never be fetched",
        )
        assertEquals(2, harness.connections.size)
        assertTrue(harness.connections.all { it.disconnected })
    }

    @Test fun upgradeThenDowngradeAcrossHopsIsRefused() {
        val harness = Harness(
            listOf(
                Response(status = 301, location = "https://edge.invalid/feed"),
                Response(status = 302, location = "http://edge.invalid/feed"),
                Response(body = "must-not-be-fetched".toByteArray(Charsets.UTF_8)),
            ),
        )
        val failure = assertFailsWith<IllegalArgumentException> {
            harness.downloader.open("http://origin.invalid/feed", 100)
        }
        assertEquals("HTTPS source redirected to insecure HTTP", failure.message)
        assertEquals(
            listOf("http://origin.invalid/feed", "https://edge.invalid/feed"),
            harness.urls,
        )
        assertEquals(2, harness.connections.size)
        assertTrue(harness.connections.all { it.disconnected })
    }

    @Test fun exactlyFiveRedirectsAcrossAllStatusCodesThenSuccessIsAccepted() {
        val codes = listOf(301, 302, 303, 307, 308)
        val responses = codes.mapIndexed { index, code -> Response(status = code, location = "/r${index + 1}") } +
            Response(body = "done".toByteArray(Charsets.UTF_8))
        val harness = Harness(responses)
        val stream = harness.downloader.open("https://origin.invalid/feed", 100)
        assertEquals("done", stream.readBytes().toString(Charsets.UTF_8))
        assertEquals(SourceDownloader.MAX_REDIRECTS + 1, harness.connections.size)
        assertFalse(
            harness.connections.last().disconnected,
            "The final connection must stay open until the caller closes the stream",
        )
        stream.close()
        assertTrue(harness.connections.all { it.disconnected })
        assertEquals(
            listOf(
                "https://origin.invalid/feed", "https://origin.invalid/r1", "https://origin.invalid/r2",
                "https://origin.invalid/r3", "https://origin.invalid/r4", "https://origin.invalid/r5",
            ),
            harness.urls,
        )
    }

    @Test fun acyclicChainLongerThanFiveRedirectsIsRefusedAtTheBound() {
        val responses = (1..6).map { Response(status = 302, location = "/hop$it") }
        val harness = Harness(responses)
        val failure = assertFailsWith<IllegalArgumentException> {
            harness.downloader.open("https://origin.invalid/feed", 100)
        }
        assertEquals("Too many redirects", failure.message)
        assertEquals(SourceDownloader.MAX_REDIRECTS + 1, harness.connections.size)
        assertEquals(
            listOf(
                "https://origin.invalid/feed", "https://origin.invalid/hop1", "https://origin.invalid/hop2",
                "https://origin.invalid/hop3", "https://origin.invalid/hop4", "https://origin.invalid/hop5",
            ),
            harness.urls,
        )
        assertTrue(harness.connections.all { it.disconnected })
    }

    @Test fun relativeAndSchemeRelativeLocationsResolveAgainstTheCurrentUrl() {
        val harness = Harness(
            listOf(
                Response(status = 302, location = "next/feed"),
                Response(status = 302, location = "//edge.invalid/feed"),
                Response(body = "ok".toByteArray(Charsets.UTF_8)),
            ),
        )
        val text = harness.downloader.open("https://origin.invalid/a/feed", 100)
            .bufferedReader().use { it.readText() }
        assertEquals("ok", text)
        assertEquals(
            listOf(
                "https://origin.invalid/a/feed",
                "https://origin.invalid/a/next/feed",
                "https://edge.invalid/feed",
            ),
            harness.urls,
        )
    }

    @Test fun httpToHttpRedirectChainIsAllowed() {
        val harness = Harness(
            listOf(
                Response(status = 302, location = "http://edge.invalid/feed"),
                Response(body = "ok".toByteArray(Charsets.UTF_8)),
            ),
        )
        val text = harness.downloader.open("http://origin.invalid/feed", 100)
            .bufferedReader().use { it.readText() }
        assertEquals("ok", text)
        assertEquals(
            listOf("http://origin.invalid/feed", "http://edge.invalid/feed"),
            harness.urls,
        )
    }

    // ---------- Gzip trigger discrimination ----------

    @Test fun plainBodyWithOnlyTheFirstGzipMagicBytePassesThroughUndecoded() {
        val body = byteArrayOf(0x1f, 0x41, 0x42, 0x43)
        val harness = Harness(listOf(Response(body = body)))
        val read = harness.downloader.open("https://fixture.invalid/feed", 64).use { it.readBytes() }
        assertTrue(body.contentEquals(read), "A lone 0x1f prefix must not engage gzip decoding")
    }

    @Test fun plainBodyWithOnlyTheSecondGzipMagicBytePassesThroughUndecoded() {
        val body = byteArrayOf(0x41, 0x8b.toByte(), 0x42, 0x43)
        val harness = Harness(listOf(Response(body = body)))
        val read = harness.downloader.open("https://fixture.invalid/feed", 64).use { it.readBytes() }
        assertTrue(body.contentEquals(read), "A lone 0x8b second byte must not engage gzip decoding")
    }

    @Test fun contentEncodingGzipWithPlainBodyFailsClosedInsteadOfPassingThrough() {
        val harness = Harness(
            listOf(Response(body = "plain-guide".toByteArray(Charsets.UTF_8), encoding = "gzip")),
        )
        assertFailsWith<IOException> {
            harness.downloader.open("https://fixture.invalid/feed", 64)
        }
        assertTrue(harness.connections.single().disconnected)
    }

    @Test fun contentEncodingGzipWithEmptyBodyFailsClosed() {
        val harness = Harness(listOf(Response(body = byteArrayOf(), encoding = "gzip")))
        assertFailsWith<IOException> {
            harness.downloader.open("https://fixture.invalid/feed", 64)
        }
        assertTrue(harness.connections.single().disconnected)
    }

    @Test fun gzUrlSuffixTriggersGzipDecodingRegardlessOfCase() {
        val compressed = gzipped("guide")
        val lower = Harness(listOf(Response(body = compressed)))
        val lowerText = lower.downloader.open("https://fixture.invalid/feed.gz", 64)
            .bufferedReader().use { it.readText() }
        assertEquals("guide", lowerText)

        // The suffix trigger alone must engage decoding: a plain body under a .gz
        // (either case) URL is rejected, never returned as if it were decoded text.
        for (name in listOf("feed.gz", "feed.GZ")) {
            val harness = Harness(listOf(Response(body = "plain".toByteArray(Charsets.UTF_8))))
            assertFailsWith<IOException> {
                harness.downloader.open("https://fixture.invalid/$name", 64)
            }
            assertTrue(harness.connections.single().disconnected, "Suffix-triggered refusal must disconnect: $name")
        }
    }

    @Test fun truncatedGzipSurfacesIOExceptionWhileReadingAndDisconnects() {
        val full = gzipped("hello guide, hello world")
        // Drop the 8-byte CRC/ISIZE trailer, then separately cut mid-deflate.
        for (truncated in listOf(full.copyOf(full.size - 8), full.copyOf(full.size * 3 / 5))) {
            val harness = Harness(listOf(Response(body = truncated)))
            assertFailsWith<IOException> {
                harness.downloader.open("https://fixture.invalid/feed", 4096).use { it.readBytes() }
            }
            assertTrue(harness.connections.single().disconnected)
        }
    }

    @Test fun emptyPlainBodyReturnsAnEmptyStream() {
        val harness = Harness(listOf(Response(body = byteArrayOf())))
        harness.downloader.open("https://fixture.invalid/feed", 1).use { stream ->
            assertEquals(-1, stream.read())
            assertEquals(0, stream.readBytes().size)
        }
        assertTrue(harness.connections.single().disconnected)
    }

    @Test fun validGzipOfAnEmptyPayloadReturnsAnEmptyStream() {
        val harness = Harness(listOf(Response(body = gzipped(byteArrayOf()))))
        harness.downloader.open("https://fixture.invalid/feed", 8).use { stream ->
            assertEquals(0, stream.readBytes().size)
            assertEquals(-1, stream.read())
        }
        assertTrue(harness.connections.single().disconnected)
    }

    // ---------- Decompressed size cap boundaries ----------

    @Test fun decompressedSizeExactlyAtTheLimitIsAccepted() {
        val harness = Harness(listOf(Response(body = gzipped("A".repeat(10)))))
        val read = harness.downloader.open("https://fixture.invalid/feed", 10).use { it.readBytes() }
        assertEquals(10, read.size)
        assertTrue(read.all { it == 'A'.code.toByte() })
    }

    @Test fun decompressedSizeOneOverTheLimitIsRefused() {
        val harness = Harness(listOf(Response(body = gzipped("A".repeat(11)))))
        val failure = assertFailsWith<IllegalArgumentException> {
            harness.downloader.open("https://fixture.invalid/feed", 10).use { it.readBytes() }
        }
        assertEquals("Source exceeds decompressed size limit", failure.message)
        assertTrue(harness.connections.single().disconnected)
    }

    @Test fun skipCountsGzipBytesTowardTheCap() {
        val harness = Harness(listOf(Response(body = gzipped("A".repeat(100)))))
        val failure = assertFailsWith<IllegalArgumentException> {
            harness.downloader.open("https://fixture.invalid/feed", 10).use { it.skip(20) }
        }
        assertEquals("Source exceeds decompressed size limit", failure.message)
        assertTrue(harness.connections.single().disconnected)
    }

    @Test fun singleByteReadsEnforceTheGzipCapAtTheBoundary() {
        val harness = Harness(listOf(Response(body = gzipped("A".repeat(11)))))
        harness.downloader.open("https://fixture.invalid/feed", 10).use { stream ->
            repeat(10) { assertEquals('A'.code, stream.read()) }
            val failure = assertFailsWith<IllegalArgumentException> { stream.read() }
            assertEquals("Source exceeds decompressed size limit", failure.message)
        }
        assertTrue(harness.connections.single().disconnected)
    }

    // ---------- Zero-read streams ----------

    /** Sniff serves 'a','b'; every later single-byte read returns 0 without progress. */
    private class SingleByteZeroStream : InputStream() {
        private var sniffReads = 0
        var zeroReads = 0
            private set

        override fun read(): Int = when (sniffReads++) {
            0 -> 'a'.code
            1 -> 'b'.code
            else -> {
                zeroReads++
                0
            }
        }
    }

    @Test fun singleByteZeroReadsAreBoundedByTheNoProgressCap() {
        val stalled = SingleByteZeroStream()
        val harness = Harness(listOf(Response(stream = { stalled })))
        harness.downloader.open("https://fixture.invalid/feed", 100).use { stream ->
            assertEquals('a'.code, stream.read())
            assertEquals('b'.code, stream.read())
            val failure = assertFailsWith<IOException> { stream.read() }
            assertEquals("Source made no progress", failure.message)
        }
        assertEquals(16, stalled.zeroReads, "Single-byte reads must hit the same 16-read cap as bulk reads")
    }

    /** Sniff serves 'a','b' via read(); every bulk read returns 0 without progress. */
    private class BulkZeroStream : InputStream() {
        private var sniffReads = 0
        var bulkZeroReads = 0
            private set

        override fun read(): Int = when (sniffReads++) {
            0 -> 'a'.code
            1 -> 'b'.code
            else -> -1
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            bulkZeroReads++
            return 0
        }
    }

    @Test fun zeroLengthBulkReadReturnsZeroImmediatelyOnAStalledStream() {
        val stalled = BulkZeroStream()
        val harness = Harness(listOf(Response(stream = { stalled })))
        harness.downloader.open("https://fixture.invalid/feed", 100).use { stream ->
            val buffer = ByteArray(32)
            // A zero-length request is a legitimate no-op per the InputStream contract:
            // it must return 0 at once, not engage the no-progress watchdog loop.
            assertEquals(0, stream.read(buffer, 0, 0))
            // The sniffed pair is served from the pushback buffer first.
            assertEquals(2, stream.read(buffer, 0, buffer.size))
            assertEquals('a'.code.toByte(), buffer[0])
            assertEquals('b'.code.toByte(), buffer[1])
            // A real bulk read against the stalled stream still fails closed at the cap.
            val failure = assertFailsWith<IOException> { stream.read(buffer, 0, buffer.size) }
            assertEquals("Source made no progress", failure.message)
        }
        assertTrue(stalled.bulkZeroReads in 16..17, "bulkZeroReads=${stalled.bulkZeroReads}")
    }
}
