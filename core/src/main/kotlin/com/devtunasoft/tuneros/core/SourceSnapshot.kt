package com.devtunasoft.tuneros.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Bounded wire codec for the last-good playlist/guide snapshots persisted by the app layer.
 *
 * A snapshot is the exact, already decompressed bytes a validated import consumed, framed in
 * [CHUNK_BYTES] chunks. Chunking keeps encryption streaming and lets a reader bound its work
 * by [MAX_SNAPSHOT_BYTES] without ever trusting a file length, so a truncated or hand-grown
 * file cannot force an unbounded allocation.
 *
 * Frames, all binary with no text encoding and no secret material in the header:
 *
 *     magic "TUNESNAP" (8 bytes)
 *     version: 1 byte (= 1)
 *     kind: 1 byte (1 = playlist, 2 = guide)
 *     chunk count: u32 big-endian
 *     for each chunk:
 *         chunk length: u32 big-endian (plaintext length, 1..[CHUNK_BYTES])
 *         ciphertext length: u32 big-endian (chunk length + 16-byte GCM tag)
 *         ciphertext (+ tag)
 *     trailer:
 *         saved-at epoch millis: u64 big-endian
 *         total plaintext length: u64 big-endian
 *         SHA-256 of the plaintext: 32 bytes
 *
 * The trailer is the integrity anchor: a file is readable only when the decoded byte count
 * equals the declared plaintext length and the SHA-256 of the decoded bytes equals the
 * stored digest. Any mismatch throws [IOException]; callers fall back to the previous
 * generation or to no snapshot, never to a partially decoded one. Per-chunk AES-GCM
 * authentication failure is reported the same way.
 *
 * Encryption is injected by the caller ([ChunkCipher]) so this object stays Android-free and
 * the key choice stays in the app layer next to the secure source store. No URLs, credentials
 * or diagnostic text are ever written into a snapshot header, log line or exception message.
 */
object SourceSnapshotCodec {
    const val VERSION = 1
    const val KIND_PLAYLIST = 1
    const val KIND_GUIDE = 2

    /** Plaintext bytes per chunk. Bounds the working set while streaming a large feed. */
    const val CHUNK_BYTES = 64 * 1024

    /** Hard cap on the plaintext of one snapshot (the guide import cap is 64 MiB). */
    const val MAX_SNAPSHOT_BYTES = 64L * 1024 * 1024

    /** Hard cap on chunk count, so a hostile header cannot declare an unbounded frame list. */
    const val MAX_CHUNKS = (MAX_SNAPSHOT_BYTES / CHUNK_BYTES).toInt() + 1

    private val MAGIC = byteArrayOf(0x54, 0x55, 0x4E, 0x45, 0x53, 0x4E, 0x41, 0x50) // TUNESNAP
    private const val GCM_TAG_BYTES = 16
    private const val HEADER_BYTES = 8 + 1 + 1 + 4
    private const val TRAILER_BYTES = 8 + 8 + 32
    private const val MAX_EMPTY_READS = 16

    /** AES-GCM (or equivalent) per-chunk transform; the nonce/tag layout is the caller's. */
    interface ChunkCipher {
        /** Encrypts [length] bytes of [plaintext] at [offset] into a self-contained chunk blob. */
        fun encrypt(plaintext: ByteArray, offset: Int, length: Int): ByteArray

        /** Decrypts one blob produced by [encrypt]; must throw on any authentication failure. */
        fun decrypt(blob: ByteArray, offset: Int, length: Int): ByteArray
    }

    data class Header(val kind: Int, val chunkCount: Int, val savedAtEpochMillis: Long)

    /**
     * Writes [plaintext] (at most [MAX_SNAPSHOT_BYTES] bytes) to [out] as one snapshot of
     * [kind], streaming chunk by chunk. An empty or oversized input throws [IOException]
     * rather than being silently truncated, because a truncated snapshot would restore a
     * guide nobody validated.
     */
    fun write(
        plaintext: ByteArray,
        out: OutputStream,
        kind: Int,
        cipher: ChunkCipher,
        savedAtEpochMillis: Long,
    ) {
        require(kind == KIND_PLAYLIST || kind == KIND_GUIDE) { "unknown snapshot kind" }
        require(savedAtEpochMillis >= 0L) { "snapshot timestamp is negative" }
        require(plaintext.isNotEmpty()) { "snapshot plaintext is empty" }
        require(plaintext.size.toLong() <= MAX_SNAPSHOT_BYTES) { "snapshot exceeds the size cap" }
        val chunkCount = (plaintext.size + CHUNK_BYTES - 1) / CHUNK_BYTES
        require(chunkCount in 1..MAX_CHUNKS) { "snapshot chunk count is out of range" }

        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(plaintext)

        val head = ByteArray(HEADER_BYTES)
        MAGIC.copyInto(head)
        head[8] = VERSION.toByte()
        head[9] = kind.toByte()
        putU32(head, 10, chunkCount)
        out.write(head)

        var offset = 0
        while (offset < plaintext.size) {
            val length = minOf(CHUNK_BYTES, plaintext.size - offset)
            val blob = cipher.encrypt(plaintext, offset, length)
            require(blob.size == length + GCM_TAG_BYTES) { "cipher returned a malformed chunk" }
            val lengths = ByteArray(8)
            putU32(lengths, 0, length)
            putU32(lengths, 4, blob.size)
            out.write(lengths)
            out.write(blob)
            offset += length
        }

        val trailer = ByteArray(TRAILER_BYTES)
        putU64(trailer, 0, savedAtEpochMillis)
        putU64(trailer, 8, plaintext.size.toLong())
        digest.digest().copyInto(trailer, 16)
        out.write(trailer)
        out.flush()
    }

    /**
     * Full-file decode of one snapshot. The result holds at most [MAX_SNAPSHOT_BYTES]
     * plaintext bytes; any excess, truncation, wrong version or digest mismatch throws
     * [IOException] and no plaintext is returned.
     */
    fun decode(input: InputStream, cipher: ChunkCipher): Pair<Header, ByteArray> {
        val head = readExact(input, HEADER_BYTES)
        for (index in MAGIC.indices) {
            if (head[index] != MAGIC[index]) throw IOException("not a TunerOS snapshot")
        }
        if (head[8].toInt() != VERSION) throw IOException("unsupported snapshot version")
        val kind = head[9].toInt()
        if (kind != KIND_PLAYLIST && kind != KIND_GUIDE) throw IOException("unknown snapshot kind")
        val chunks = getU32(head, 10)
        if (chunks !in 1..MAX_CHUNKS) throw IOException("snapshot chunk count is out of range")

        val plain = ByteArrayOutputStream()
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        repeat(chunks) {
            val lengths = readExact(input, 8)
            val plainLength = getU32(lengths, 0)
            val blobLength = getU32(lengths, 4)
            if (plainLength !in 1..CHUNK_BYTES) throw IOException("snapshot chunk length is out of range")
            if (blobLength != plainLength + GCM_TAG_BYTES) {
                throw IOException("snapshot chunk length is inconsistent")
            }
            val blob = readExact(input, blobLength)
            val chunk = runCatching { cipher.decrypt(blob, 0, blobLength) }.getOrElse {
                throw IOException("snapshot chunk could not be decrypted")
            }
            if (chunk.size != plainLength) throw IOException("snapshot chunk decrypted to the wrong size")
            digest.update(chunk)
            plain.write(chunk)
            total += chunk.size
            if (total > MAX_SNAPSHOT_BYTES) throw IOException("snapshot exceeds the size cap")
        }

        val trailer = readExact(input, TRAILER_BYTES)
        val savedAt = getU64(trailer, 0)
        val declaredTotal = getU64(trailer, 8)
        if (declaredTotal != total) throw IOException("snapshot length does not match its trailer")
        val storedDigest = trailer.copyOfRange(16, TRAILER_BYTES)
        if (!storedDigest.contentEquals(digest.digest())) {
            throw IOException("snapshot digest does not match its trailer")
        }
        if (input.read() != -1) throw IOException("snapshot has trailing bytes")
        return Header(kind, chunks, savedAt) to plain.toByteArray()
    }

    /** Encodes [plaintext] in memory; throws [IllegalArgumentException] for empty/oversized input. */
    fun encode(plaintext: ByteArray, kind: Int, cipher: ChunkCipher, savedAtEpochMillis: Long): ByteArray {
        val out = ByteArrayOutputStream()
        write(plaintext, out, kind, cipher, savedAtEpochMillis)
        return out.toByteArray()
    }

    /** Convenience decode from memory for callers holding a bounded byte array. */
    fun decode(bytes: ByteArray, cipher: ChunkCipher): Pair<Header, ByteArray> =
        decode(ByteArrayInputStream(bytes), cipher)

    private fun readExact(input: InputStream, count: Int): ByteArray {
        require(count > 0) { "read length must be positive" }
        val bytes = ByteArray(count)
        var offset = 0
        var emptyReads = 0
        while (offset < count) {
            val read = input.read(bytes, offset, count - offset)
            if (read == -1) throw IOException("snapshot is truncated")
            if (read == 0) {
                if (++emptyReads >= MAX_EMPTY_READS) throw IOException("snapshot source made no progress")
                continue
            }
            emptyReads = 0
            offset += read
        }
        return bytes
    }

    private fun putU32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun putU64(target: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 8) {
            target[offset + index] = (value ushr (56 - index * 8)).toByte()
        }
    }

    private fun getU32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun getU64(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (bytes[offset + index].toLong() and 0xFF)
        }
        return value
    }
}
