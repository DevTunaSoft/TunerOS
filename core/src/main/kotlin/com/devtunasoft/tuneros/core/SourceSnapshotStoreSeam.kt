package com.devtunasoft.tuneros.core

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream

/**
 * File/cipher seam behind the app-layer snapshot store so the rotation and fallback rules
 * run in plain JVM tests with a temp directory and a stand-in cipher. The production store
 * (app module) passes files under `filesDir/source-snapshots` and an AES-GCM cipher whose
 * key never leaves the Android Keystore.
 *
 * Writes are atomic from the reader's point of view: bytes land in a `*.tmp` file in the
 * same directory, are fsynced, then renamed over the current generation after the previous
 * current file has been rotated to `*.prev`. Rotation keeps exactly one older generation
 * so a corrupt or truncated current file falls back instead of losing the guide. A failed
 * or superseded import never reaches [save]; the commit gate lives in
 * [SourceRecoveryPolicy.mayPersistSnapshot] at the call site. Every failure returns
 * null/false rather than throwing into the import path.
 */
open class SourceSnapshotStoreSeam(
    protected val directory: File,
    private val cipherFactory: () -> SourceSnapshotCodec.ChunkCipher,
) {
    init {
        // Best-effort: save() re-checks isDirectory, and load() of a missing file is null.
        if (!directory.isDirectory) directory.mkdirs()
    }

    /** One decoded snapshot generation, ready to re-parse. */
    data class Loaded(val kind: Int, val savedAtEpochMillis: Long, val plaintext: ByteArray)

    /**
     * Encrypts and atomically replaces the current generation for [kind]. Returns true only
     * when the new file is in place. Oversized or empty input is refused (returns false)
     * and the previous last-good snapshot is left untouched.
     */
    fun save(kind: Int, plaintext: ByteArray, savedAtEpochMillis: Long = System.currentTimeMillis()): Boolean {
        if (kind != SourceSnapshotCodec.KIND_PLAYLIST && kind != SourceSnapshotCodec.KIND_GUIDE) return false
        if (plaintext.isEmpty() || plaintext.size.toLong() > SourceSnapshotCodec.MAX_SNAPSHOT_BYTES) return false
        return runCatching {
            val cipher = cipherFactory()
            if (!directory.isDirectory) return false
            val current = currentFile(kind)
            val previous = previousFile(kind)
            val temporary = File(directory, name(kind) + ".tmp")
            FileOutputStream(temporary).use { out ->
                SourceSnapshotCodec.write(plaintext, out, kind, cipher, savedAtEpochMillis)
                out.flush()
                out.fd.sync()
            }
            // Rotate first so a kill between the two renames still leaves a readable file:
            // after this point either `current` (old) or `previous` (old) validates.
            if (current.exists()) {
                if (!current.renameTo(previous)) {
                    temporary.delete()
                    return false
                }
            }
            if (!temporary.renameTo(current)) {
                // Roll the previous generation back so the last-good snapshot survives.
                if (previous.exists() && !current.exists()) {
                    previous.renameTo(current)
                }
                temporary.delete()
                return false
            }
            syncDirectory()
            true
        }.getOrDefault(false)
    }

    /**
     * Loads and decrypts the current generation for [kind]. On any corruption, truncation
     * or authentication failure, falls back to the previous generation when one validates;
     * otherwise returns null. Never returns a partially decoded snapshot.
     */
    fun load(kind: Int): Loaded? {
        return load(kind, ::currentFile, ::previousFile, ::loadFileBytes, cipherFactory)
    }

    fun load(
        kind: Int,
        current: (Int) -> File,
        previous: (Int) -> File,
        readBytes: (File) -> ByteArray?,
        cipher: () -> SourceSnapshotCodec.ChunkCipher,
    ): Loaded? {
        if (kind != SourceSnapshotCodec.KIND_PLAYLIST && kind != SourceSnapshotCodec.KIND_GUIDE) return null
        decodeGeneration(current(kind), readBytes, cipher)?.let { return it }
        val previousBytes = runCatching {
            val file = previous(kind)
            if (file.exists()) file.length() else 0L
        }.getOrDefault(0L)
        if (!SourceRecoveryPolicy.shouldFallBackToPrevious(previousBytes)) return null
        return decodeGeneration(previous(kind), readBytes, cipher)
    }

    private fun decodeGeneration(
        file: File,
        readBytes: (File) -> ByteArray?,
        cipher: () -> SourceSnapshotCodec.ChunkCipher,
    ): Loaded? = runCatching {
        val bytes = readBytes(file) ?: return null
        if (bytes.isEmpty()) return null
        val (header, plaintext) = SourceSnapshotCodec.decode(
            ByteArrayInputStream(bytes), cipher(),
        )
        if (plaintext.isEmpty()) return null
        Loaded(header.kind, header.savedAtEpochMillis, plaintext)
    }.getOrNull()

    private fun loadFileBytes(file: File): ByteArray? {
        if (!file.isFile) return null
        val length = file.length()
        // A snapshot larger than the plaintext cap plus framing cannot be one of ours.
        val maxFileBytes = SourceSnapshotCodec.MAX_SNAPSHOT_BYTES +
            SourceSnapshotCodec.MAX_CHUNKS * (8L + SourceSnapshotCodec.CHUNK_BYTES + 16L) + 1024L
        if (length <= 0L || length > maxFileBytes) return null
        return file.readBytes()
    }

    /** Deletes both generations for [kind]. Used when the user clears a saved source. */
    fun clear(kind: Int): Boolean {
        if (kind != SourceSnapshotCodec.KIND_PLAYLIST && kind != SourceSnapshotCodec.KIND_GUIDE) return false
        return runCatching {
            val currentOk = !currentFile(kind).exists() || currentFile(kind).delete()
            val previousOk = !previousFile(kind).exists() || previousFile(kind).delete()
            val tempOk = !temporaryFile(kind).exists() || temporaryFile(kind).delete()
            currentOk && previousOk && tempOk
        }.getOrDefault(false)
    }

    private fun syncDirectory() {
        // Best-effort directory fsync so the rename itself survives power loss. Opening a
        // directory stream is not supported everywhere (notably some OEM builds); failure
        // here only weakens durability, never correctness of the visible file.
        runCatching {
            java.io.RandomAccessFile(directory, "r").use { it.fd.sync() }
        }
    }

    private fun name(kind: Int): String = when (kind) {
        SourceSnapshotCodec.KIND_PLAYLIST -> "playlist.snap"
        else -> "guide.snap"
    }

    private fun currentFile(kind: Int): File = File(directory, name(kind))

    private fun previousFile(kind: Int): File = File(directory, name(kind) + ".prev")

    private fun temporaryFile(kind: Int): File = File(directory, name(kind) + ".tmp")

    companion object {
        const val SNAPSHOT_DIR = "source-snapshots"

        /** File names are fixed (never derived from a URL) so the directory stays enumerable. */
        val FILE_NAMES = listOf("playlist.snap", "guide.snap")
    }
}
