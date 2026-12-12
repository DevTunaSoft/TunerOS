package com.devtunasoft.tuneros.core


import com.devtunasoft.tuneros.core.SourceSnapshotCodec
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural regressions for the persisted last-good snapshot store, exercised through its
 * file/cipher seam in a temp directory with a deterministic stand-in cipher. The production
 * cipher is AES-GCM under the Android Keystore; these tests prove the rotation,
 * corruption-fallback, truncation-fallback and refusal rules that wrap it. Synthetic
 * fixture bytes only: no real provider URL, credential or media content.
 */
class SourceSnapshotStoreSeamTest {

    private class XorCipher : SourceSnapshotCodec.ChunkCipher {
        private val key = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x18)

        override fun encrypt(plaintext: ByteArray, offset: Int, length: Int): ByteArray {
            val out = ByteArray(length + 16)
            for (index in 0 until length) {
                out[index] = ((plaintext[offset + index].toInt() xor key[index % key.size].toInt()) and 0xFF).toByte()
            }
            return out
        }

        override fun decrypt(blob: ByteArray, offset: Int, length: Int): ByteArray {
            val plainLength = length - 16
            val out = ByteArray(plainLength)
            for (index in 0 until plainLength) {
                out[index] = ((blob[offset + index].toInt() xor key[index % key.size].toInt()) and 0xFF).toByte()
            }
            return out
        }
    }

    private val cipher = XorCipher()

    private fun newStore(): Pair<SourceSnapshotStoreSeam, File> {
        val dir = Files.createTempDirectory("snapshot-store-test").toFile()
        return SourceSnapshotStoreSeam(dir) { cipher } to dir
    }

    @Test
    fun saveThenLoadRoundTrips() {
        val (store, dir) = newStore()
        try {
            val playlist = "#EXTM3U\n#EXTINF:-1,Fixture\nhttps://fixture.invalid/one.m3u8\n"
                .toByteArray(Charsets.UTF_8)
            assertTrue(store.save(SourceSnapshotCodec.KIND_PLAYLIST, playlist, 1_700L))
            val loaded = store.load(SourceSnapshotCodec.KIND_PLAYLIST)
            assertNotNull(loaded)
            assertEquals(SourceSnapshotCodec.KIND_PLAYLIST, loaded!!.kind)
            assertEquals(1_700L, loaded.savedAtEpochMillis)
            assertArrayEquals(playlist, loaded.plaintext)
            assertTrue(File(dir, "playlist.snap").isFile)
            // No plaintext playlist text on disk: only framed ciphertext.
            val onDisk = String(File(dir, "playlist.snap").readBytes(), Charsets.ISO_8859_1)
            assertFalse(onDisk.contains("fixture.invalid"))
            assertFalse(onDisk.contains("EXTM3U"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun secondSaveRotatesPreviousGeneration() {
        val (store, dir) = newStore()
        try {
            val first = "first-guide-bytes".toByteArray(Charsets.UTF_8)
            val second = "second-guide-bytes-longer".toByteArray(Charsets.UTF_8)
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, first, 100L))
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, second, 200L))
            val current = store.load(SourceSnapshotCodec.KIND_GUIDE)
            assertNotNull(current)
            assertArrayEquals(second, current!!.plaintext)
            assertTrue(File(dir, "guide.snap.prev").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptedCurrentFallsBackToPreviousGeneration() {
        val (store, dir) = newStore()
        try {
            val older = "older-valid-guide-snapshot-bytes".toByteArray(Charsets.UTF_8)
            val newer = "newer-guide-snapshot-bytes-here".toByteArray(Charsets.UTF_8)
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, older, 100L))
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, newer, 200L))
            // Damage the current generation's ciphertext.
            val current = File(dir, "guide.snap")
            val damaged = current.readBytes().also { bytes ->
                bytes[32] = (bytes[32].toInt() xor 0xFF).toByte()
            }
            current.writeBytes(damaged)
            val loaded = store.load(SourceSnapshotCodec.KIND_GUIDE)
            assertNotNull(loaded)
            assertEquals(100L, loaded!!.savedAtEpochMillis)
            assertArrayEquals(older, loaded.plaintext)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun truncatedCurrentFallsBackToPreviousGeneration() {
        val (store, dir) = newStore()
        try {
            val older = "previous-generation-guide".toByteArray(Charsets.UTF_8)
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, older, 100L))
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, older.copyOf(29), 200L))
            val current = File(dir, "guide.snap")
            current.writeBytes(current.readBytes().copyOf(24))
            val loaded = store.load(SourceSnapshotCodec.KIND_GUIDE)
            assertNotNull(loaded)
            assertArrayEquals(older, loaded!!.plaintext)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bothGenerationsCorruptRestoresNothing() {
        val (store, dir) = newStore()
        try {
            val bytes = "some-guide-bytes-for-test".toByteArray(Charsets.UTF_8)
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, bytes, 1L))
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, bytes, 2L))
            for (name in listOf("guide.snap", "guide.snap.prev")) {
                val file = File(dir, name)
                val damaged = file.readBytes().also { it[40] = (it[40].toInt() xor 0x55).toByte() }
                file.writeBytes(damaged)
            }
            assertNull(store.load(SourceSnapshotCodec.KIND_GUIDE))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingAndEmptyGenerationsRestoreNothing() {
        val (store, dir) = newStore()
        try {
            assertNull(store.load(SourceSnapshotCodec.KIND_GUIDE))
            File(dir, "guide.snap").writeBytes(ByteArray(0))
            assertNull(store.load(SourceSnapshotCodec.KIND_GUIDE))
            File(dir, "guide.snap").writeBytes(byteArrayOf(1, 2, 3))
            assertNull(store.load(SourceSnapshotCodec.KIND_GUIDE))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptyAndOversizedSavesAreRefusedWithoutTouchingLastGood() {
        val (store, dir) = newStore()
        try {
            val good = "last-good-guide-bytes".toByteArray(Charsets.UTF_8)
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, good, 42L))
            assertFalse(store.save(SourceSnapshotCodec.KIND_GUIDE, ByteArray(0), 43L))
            assertFalse(store.save(99, good, 44L))
            val loaded = store.load(SourceSnapshotCodec.KIND_GUIDE)
            assertNotNull(loaded)
            assertArrayEquals(good, loaded!!.plaintext)
            assertEquals(42L, loaded.savedAtEpochMillis)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun clearRemovesBothGenerations() {
        val (store, dir) = newStore()
        try {
            val bytes = "guide-to-clear".toByteArray(Charsets.UTF_8)
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, bytes, 1L))
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, bytes, 2L))
            assertTrue(store.clear(SourceSnapshotCodec.KIND_GUIDE))
            assertFalse(File(dir, "guide.snap").exists())
            assertFalse(File(dir, "guide.snap.prev").exists())
            assertNull(store.load(SourceSnapshotCodec.KIND_GUIDE))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun kindsAreIndependent() {
        val (store, dir) = newStore()
        try {
            val playlist = "playlist-fixture".toByteArray(Charsets.UTF_8)
            val guide = "guide-fixture".toByteArray(Charsets.UTF_8)
            assertTrue(store.save(SourceSnapshotCodec.KIND_PLAYLIST, playlist, 1L))
            assertTrue(store.save(SourceSnapshotCodec.KIND_GUIDE, guide, 2L))
            assertArrayEquals(playlist, store.load(SourceSnapshotCodec.KIND_PLAYLIST)!!.plaintext)
            assertArrayEquals(guide, store.load(SourceSnapshotCodec.KIND_GUIDE)!!.plaintext)
            assertTrue(store.clear(SourceSnapshotCodec.KIND_PLAYLIST))
            assertArrayEquals(guide, store.load(SourceSnapshotCodec.KIND_GUIDE)!!.plaintext)
        } finally {
            dir.deleteRecursively()
        }
    }
}
