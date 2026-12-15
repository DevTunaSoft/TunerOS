package com.devtunasoft.tuneros.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Offline-snapshot codec and capture regressions. Synthetic fixture bytes only: no real
 * provider URL, credential or media content is used anywhere in this file.
 */
class SourceSnapshotCodecTest {

    /** Deterministic test cipher: XOR with a fixed keystream plus a 16-byte tag slot. */
    private class XorCipher : SourceSnapshotCodec.ChunkCipher {
        private val key = byteArrayOf(0x3C, 0x5A, 0x11, 0x7E, 0x22, 0x44, 0x66, 0x08)

        override fun encrypt(plaintext: ByteArray, offset: Int, length: Int): ByteArray {
            val out = ByteArray(length + 16)
            for (index in 0 until length) {
                out[index] = ((plaintext[offset + index].toInt() xor key[index % key.size].toInt()) and 0xFF).toByte()
            }
            // Tag slot: a hash-like rolling sum standing in for the GCM tag.
            var tag = 0
            for (index in 0 until length) tag = tag * 31 + out[index].toInt()
            for (index in 0 until 16) {
                out[length + index] = ((tag ushr (index % 4 * 8)) and 0xFF).toByte()
            }
            return out
        }

        override fun decrypt(blob: ByteArray, offset: Int, length: Int): ByteArray {
            require(length >= 16) { "blob too short" }
            val plainLength = length - 16
            val out = ByteArray(plainLength)
            for (index in 0 until plainLength) {
                out[index] = ((blob[offset + index].toInt() xor key[index % key.size].toInt()) and 0xFF).toByte()
            }
            return out
        }
    }

    private val cipher = XorCipher()

    private fun sample(size: Int): ByteArray = ByteArray(size) { index ->
        ((index * 37 + 11) and 0xFF).toByte()
    }

    @Test
    fun roundTripPreservesBytesAndKind() {
        for (size in listOf(1, 100, SourceSnapshotCodec.CHUNK_BYTES - 1,
            SourceSnapshotCodec.CHUNK_BYTES, SourceSnapshotCodec.CHUNK_BYTES + 5)) {
            val plain = sample(size)
            val encoded = SourceSnapshotCodec.encode(
                plain, SourceSnapshotCodec.KIND_GUIDE, cipher, 1_700_000_123_456L,
            )
            val (header, decoded) = SourceSnapshotCodec.decode(encoded, cipher)
            assertEquals(SourceSnapshotCodec.KIND_GUIDE, header.kind)
            assertEquals(1_700_000_123_456L, header.savedAtEpochMillis)
            assertTrue(plain.contentEquals(decoded), "round trip mismatch at size $size")
        }
    }

    @Test
    fun corruptedCiphertextIsRejected() {
        val encoded = SourceSnapshotCodec.encode(
            sample(500), SourceSnapshotCodec.KIND_PLAYLIST, cipher, 1L,
        )
        // Flip a byte inside the first ciphertext chunk.
        val damaged = encoded.copyOf()
        damaged[SourceSnapshotCodec.CHUNK_BYTES.coerceAtMost(40)] =
            (damaged[40].toInt() xor 0xFF).toByte()
        assertFailsWith<IOException> { SourceSnapshotCodec.decode(damaged, cipher) }
    }

    @Test
    fun truncatedFileIsRejected() {
        val encoded = SourceSnapshotCodec.encode(
            sample(2_000), SourceSnapshotCodec.KIND_GUIDE, cipher, 1L,
        )
        for (cut in listOf(0, 5, 14, 20, encoded.size / 2, encoded.size - 1, encoded.size - 33)) {
            assertFailsWith<IOException>("cut=$cut") {
                SourceSnapshotCodec.decode(encoded.copyOf(cut), cipher)
            }
        }
    }

    @Test
    fun extendedAndTamperedTrailerIsRejected() {
        val encoded = SourceSnapshotCodec.encode(
            sample(300), SourceSnapshotCodec.KIND_GUIDE, cipher, 9L,
        )
        assertFailsWith<IOException> {
            SourceSnapshotCodec.decode(encoded + byteArrayOf(1), cipher)
        }
        val tamperedDigest = encoded.copyOf()
        tamperedDigest[tamperedDigest.size - 1] =
            (tamperedDigest[tamperedDigest.size - 1].toInt() xor 0x01).toByte()
        assertFailsWith<IOException> { SourceSnapshotCodec.decode(tamperedDigest, cipher) }
        val tamperedLength = encoded.copyOf()
        // Declared total lives in the trailer, 32 bytes before EOF (8 savedAt + 8 length + 32 digest => offset size-48+8).
        val lengthOffset = tamperedLength.size - 48 + 8
        tamperedLength[lengthOffset + 7] =
            (tamperedLength[lengthOffset + 7].toInt() xor 0x01).toByte()
        assertFailsWith<IOException> { SourceSnapshotCodec.decode(tamperedLength, cipher) }
    }

    @Test
    fun wrongVersionMagicAndKindAreRejected() {
        val encoded = SourceSnapshotCodec.encode(
            sample(64), SourceSnapshotCodec.KIND_PLAYLIST, cipher, 1L,
        )
        val badMagic = encoded.copyOf().also { it[0] = 0x58 }
        assertFailsWith<IOException> { SourceSnapshotCodec.decode(badMagic, cipher) }
        val badVersion = encoded.copyOf().also { it[8] = 9 }
        assertFailsWith<IOException> { SourceSnapshotCodec.decode(badVersion, cipher) }
        val badKind = encoded.copyOf().also { it[9] = 77 }
        assertFailsWith<IOException> { SourceSnapshotCodec.decode(badKind, cipher) }
    }

    @Test
    fun wrongCipherFailsAuthentication() {
        val encoded = SourceSnapshotCodec.encode(
            sample(120), SourceSnapshotCodec.KIND_GUIDE, cipher, 1L,
        )
        val other = object : SourceSnapshotCodec.ChunkCipher {
            override fun encrypt(plaintext: ByteArray, offset: Int, length: Int): ByteArray =
                cipher.encrypt(plaintext, offset, length)

            override fun decrypt(blob: ByteArray, offset: Int, length: Int): ByteArray =
                ByteArray(length - 16) { index -> (blob[offset + index].toInt() xor 0xAA).toByte() }
        }
        // Decryption "succeeds" but yields wrong plaintext, so the trailer digest rejects it.
        assertFailsWith<IOException> { SourceSnapshotCodec.decode(encoded, other) }
    }

    @Test
    fun emptyAndOversizedPlaintextAreRefused() {
        assertFailsWith<IllegalArgumentException> {
            SourceSnapshotCodec.encode(ByteArray(0), SourceSnapshotCodec.KIND_GUIDE, cipher, 1L)
        }
        assertFailsWith<IllegalArgumentException> {
            SourceSnapshotCodec.encode(
                ByteArray((SourceSnapshotCodec.MAX_SNAPSHOT_BYTES + 1).toInt()),
                SourceSnapshotCodec.KIND_GUIDE, cipher, 1L,
            )
        }
    }

    @Test
    fun noSecretMaterialInHeader() {
        val plain = "#EXTM3U\n#EXTINF:-1,Fixture\nhttps://fixture.invalid/x.m3u8\n"
            .toByteArray(Charsets.UTF_8)
        val encoded = SourceSnapshotCodec.encode(
            plain, SourceSnapshotCodec.KIND_PLAYLIST, cipher, 42L,
        )
        val asText = String(encoded, Charsets.ISO_8859_1)
        assertFalse(asText.contains("fixture.invalid"), "source URL leaked into snapshot bytes")
        assertFalse(asText.contains("EXTM3U"), "plaintext playlist leaked into snapshot bytes")
    }
}

class TeeCaptureTest {

    @Test
    fun capturesExactlyWhatWasRead() {
        val data = ByteArray(10_000) { (it % 251).toByte() }
        val tee = TeeCaptureInputStream(ByteArrayInputStream(data), 64 * 1024)
        val buffer = ByteArray(3_000)
        var read = 0
        while (true) {
            val n = tee.read(buffer)
            if (n == -1) break
            read += n
        }
        assertEquals(data.size, read)
        assertTrue(tee.complete)
        assertTrue(data.contentEquals(tee.bytes() ?: ByteArray(0)))
    }

    @Test
    fun singleByteReadsAreCaptured() {
        val data = "abc123".toByteArray(Charsets.UTF_8)
        val tee = TeeCaptureInputStream(ByteArrayInputStream(data), 1024)
        while (tee.read() != -1) {
            // drain
        }
        assertTrue(tee.complete)
        assertTrue(data.contentEquals(tee.bytes() ?: ByteArray(0)))
    }

    @Test
    fun exceedingCapMarksIncompleteButStreamStillWorks() {
        val data = ByteArray(5_000) { 0x41 }
        val tee = TeeCaptureInputStream(ByteArrayInputStream(data), 1_000)
        val sink = ByteArray(1_500)
        var consumed = 0L
        while (true) {
            val n = tee.read(sink)
            if (n == -1) break
            consumed += n
        }
        assertEquals(5_000L, consumed)
        assertFalse(tee.complete)
        assertEquals(null, tee.bytes())
    }

    @Test
    fun failingStreamMarksIncomplete() {
        val failing = object : InputStream() {
            private var served = false

            override fun read(): Int {
                if (!served) {
                    served = true
                    return 0x41
                }
                throw IOException("fixture failure")
            }
        }
        val tee = TeeCaptureInputStream(failing, 1024)
        assertFailsWith<IOException> {
            while (true) {
                tee.read()
            }
        }
        assertFalse(tee.complete)
        assertEquals(null, tee.bytes())
    }

    @Test
    fun partialReadIsNotComplete() {
        val tee = TeeCaptureInputStream(ByteArrayInputStream(ByteArray(100)), 1024)
        assertEquals(1, tee.read(ByteArray(1)))
        assertFalse(tee.complete)
        assertEquals(null, tee.bytes())
    }
}

class SourceSnapshotPolicyTest {

    @Test
    fun failedOrSupersededImportsNeverPersist() {
        assertFalse(
            SourceRecoveryPolicy.mayPersistSnapshot(false, 3, 3, 100L, true),
        )
        assertFalse(
            SourceRecoveryPolicy.mayPersistSnapshot(true, 3, 4, 100L, true),
        )
        assertFalse(
            SourceRecoveryPolicy.mayPersistSnapshot(true, 3, 3, 0L, true),
        )
        assertFalse(
            SourceRecoveryPolicy.mayPersistSnapshot(true, 3, 3, 100L, false),
        )
        assertTrue(
            SourceRecoveryPolicy.mayPersistSnapshot(true, 3, 3, 100L, true),
        )
    }

    @Test
    fun previousGenerationFallbackRequiresContent() {
        assertFalse(SourceRecoveryPolicy.shouldFallBackToPrevious(0L))
        assertFalse(SourceRecoveryPolicy.shouldFallBackToPrevious(-1L))
        assertTrue(SourceRecoveryPolicy.shouldFallBackToPrevious(1L))
    }

    @Test
    fun snapshotRestoreLosesToActiveOrLoadedState() {
        assertTrue(SourceRecoveryPolicy.shouldRestoreSnapshot(true, false, false))
        assertFalse(SourceRecoveryPolicy.shouldRestoreSnapshot(false, false, false))
        assertFalse(SourceRecoveryPolicy.shouldRestoreSnapshot(true, true, false))
        assertFalse(SourceRecoveryPolicy.shouldRestoreSnapshot(true, false, true))
    }
}
