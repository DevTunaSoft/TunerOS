package com.devtunasoft.tuneros.core

import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * A pass-through stream that captures every byte the parser consumes, up to [capBytes].
 *
 * The import pipeline downloads, decompresses and parses in one streaming pass today; this
 * capture rides along on that same pass so a validated import can persist the exact bytes
 * it validated without a second download or a second parse. Capture is best-effort by
 * design: once the cap is exceeded, or a read fails mid-stream, the capture is marked
 * incomplete and simply never persisted — the import itself is unaffected.
 *
 * The buffer is hard-capped at [capBytes] and no larger allocation is ever made from stream
 * input. [bytes] is meaningful only when [complete] is true.
 */
class TeeCaptureInputStream(
    private val delegate: InputStream,
    private val capBytes: Long,
) : FilterInputStream(delegate) {

    init {
        require(capBytes in 1..SourceSnapshotCodec.MAX_SNAPSHOT_BYTES) { "capture cap is out of range" }
    }

    private val captured = ByteArrayOutputStream()
    private var exceeded = false
    private var failed = false
    private var finished = false

    /** True only after the delegate reached a clean end-of-stream within the cap. */
    val complete: Boolean get() = finished && !exceeded && !failed

    val size: Long get() = captured.size().toLong()

    /** The captured bytes, or null when capture is incomplete or empty. */
    fun bytes(): ByteArray? {
        if (!complete || captured.size() == 0) return null
        return captured.toByteArray()
    }

    override fun read(): Int {
        val value = try {
            super.read()
        } catch (failure: IOException) {
            failed = true
            throw failure
        }
        record(value)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = try {
            super.read(buffer, offset, length)
        } catch (failure: IOException) {
            failed = true
            throw failure
        }
        if (read > 0) record(buffer, offset, read) else if (read == -1) recordEnd()
        return read
    }

    override fun skip(count: Long): Long {
        // Route skipped bytes through the bulk read path so they are captured (and capped)
        // exactly like bytes the parser actually consumes.
        if (count <= 0L) return 0L
        val scratch = ByteArray(minOf(count, SCRATCH_BYTES.toLong()).toInt())
        var remaining = count
        while (remaining > 0L) {
            val read = read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (read == -1) break
            remaining -= read
        }
        return count - remaining
    }

    private fun record(value: Int) {
        if (value == -1) {
            recordEnd()
            return
        }
        if (exceeded || failed) return
        if (captured.size().toLong() + 1L > capBytes) {
            exceeded = true
            return
        }
        captured.write(value)
    }

    private fun record(buffer: ByteArray, offset: Int, length: Int) {
        if (exceeded || failed) return
        if (captured.size().toLong() + length > capBytes) {
            exceeded = true
            return
        }
        captured.write(buffer, offset, length)
    }

    private fun recordEnd() {
        finished = true
    }

    private companion object {
        const val SCRATCH_BYTES = 8 * 1024
    }
}
