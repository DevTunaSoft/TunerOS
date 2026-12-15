package com.devtunasoft.tuneros.core

/**
 * Platform-neutral DVR contracts. Android services/schedulers persist and execute these records;
 * the core model intentionally contains no Activity, player, or in-memory media state.
 */
enum class RecordingState { SCHEDULED, RECORDING, COMPLETED, PARTIAL, FAILED, CANCELLED }

/** Padding moves a capture window outwards; leaving Long range saturates so it stays ordered and never drops a conflict. */
private fun paddedStart(epochSeconds: Long, paddingSeconds: Int): Long =
    if (epochSeconds < Long.MIN_VALUE + paddingSeconds) Long.MIN_VALUE else epochSeconds - paddingSeconds

private fun paddedEnd(epochSeconds: Long, paddingSeconds: Int): Long =
    if (epochSeconds > Long.MAX_VALUE - paddingSeconds) Long.MAX_VALUE else epochSeconds + paddingSeconds

data class RecordingRequest(
    val id: String,
    val channelId: String,
    val title: String,
    val streamUrl: String,
    val startEpochSeconds: Long,
    val endEpochSeconds: Long,
    val startPaddingSeconds: Int = 0,
    val endPaddingSeconds: Int = 0,
) {
    init {
        require(id.isNotBlank())
        require(channelId.isNotBlank())
        require(title.isNotBlank())
        require(streamUrl.startsWith("http://") || streamUrl.startsWith("https://"))
        require(endEpochSeconds > startEpochSeconds)
        require(startPaddingSeconds >= 0)
        require(endPaddingSeconds >= 0)
    }

    val captureStartEpochSeconds: Long get() = paddedStart(startEpochSeconds, startPaddingSeconds)
    val captureEndEpochSeconds: Long get() = paddedEnd(endEpochSeconds, endPaddingSeconds)
}

/**
 * The guide Record action's admission decision for one focused programme.
 *
 * [Admit] hands the channel URL to the recording service unchanged — including
 * DASH (.mpd), HLS (.m3u8) and raw/progressive URLs. [Refuse] is used only when
 * the URL could never be recorded (blank, non-http(s), or http(s) without a
 * host); its [reason] is a fixed string that never echoes the URL or any
 * credential in it.
 */
sealed class RecordingGuideDecision {
    object Admit : RecordingGuideDecision()
    data class Refuse(val reason: String) : RecordingGuideDecision()
}

data class RecordingProgress(
    val requestId: String,
    val state: RecordingState,
    val bytesWritten: Long = 0,
    val startedEpochSeconds: Long? = null,
    val stoppedEpochSeconds: Long? = null,
    val failureReason: String? = null,
) {
    init { require(bytesWritten >= 0) }
}

object RecordingPolicy {
    const val COPY_BUFFER_BYTES = 64 * 1024
    const val DEFAULT_MIN_FREE_BYTES = 512L * 1024 * 1024

    /** Fixed guide refusal for a channel URL the recorder could never accept. */
    const val GUIDE_UNRECORDABLE_REASON = "This channel has no recordable stream address"

    /**
     * The guide Record gate: admit every http(s) URL with a host — DASH (.mpd)
     * included — and let the recording service/core planner decide fail-closed
     * whether the manifest behind it is actually recordable. Refuse only a URL
     * the service would reject outright (blank, non-http(s), or no host).
     *
     * This is the explicit replacement for the former implicit rule documented
     * in FEATURE_STATUS as a UI refusal ("DASH recording is not enabled yet"):
     * no such refusal existed in source, and the guide already forwarded DASH
     * URLs to the device-verified service path. Pinning the decision here keeps
     * any future format-based UI refusal from silently returning.
     */
    fun guideRecordDecision(channel: Channel, program: GuideProgram): RecordingGuideDecision {
        if (program.endEpochSeconds <= program.startEpochSeconds) {
            return RecordingGuideDecision.Refuse(GUIDE_UNRECORDABLE_REASON)
        }
        val url = channel.streamUrl.trim()
        if (url.isEmpty()) return RecordingGuideDecision.Refuse(GUIDE_UNRECORDABLE_REASON)
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return RecordingGuideDecision.Refuse(GUIDE_UNRECORDABLE_REASON)
        }
        // Host is the text between the scheme and the first path/query/fragment
        // delimiter, minus any user-info. An empty host can never be recorded.
        val afterScheme = url.substringAfter("://")
        val authority = afterScheme.takeWhile { it != '/' && it != '?' && it != '#' }
        val host = authority.substringAfterLast('@')
        if (host.isBlank()) return RecordingGuideDecision.Refuse(GUIDE_UNRECORDABLE_REASON)
        return RecordingGuideDecision.Admit
    }

    /**
     * A document belongs to a removable/shared-storage root only at a path
     * boundary. A naïve startsWith(root) can select the wrong drive's capacity
     * ("1234" must not match "12345"). No allocations or I/O.
     */
    fun isDocumentOnRoot(documentId: String, rootDocumentId: String): Boolean {
        if (rootDocumentId.isEmpty()) return false
        if (documentId == rootDocumentId) return true
        return if (rootDocumentId.endsWith(':') || rootDocumentId.endsWith('/')) {
            documentId.startsWith(rootDocumentId)
        } else {
            documentId.startsWith(rootDocumentId, 0) &&
                documentId.length > rootDocumentId.length &&
                (documentId[rootDocumentId.length] == ':' ||
                    documentId[rootDocumentId.length] == '/')
        }
    }

    /** Missing, invalid or exhausted provider capacity fails closed. */
    fun remainingFreeBytes(reportedAvailable: Long?, writtenSinceReport: Long): Long {
        require(writtenSinceReport >= 0)
        if (reportedAvailable == null || reportedAvailable <= 0) return 0L
        return if (writtenSinceReport >= reportedAvailable) 0L
            else reportedAvailable - writtenSinceReport
    }

    fun fromProgram(
        channel: Channel,
        program: GuideProgram,
        id: String,
        startPaddingSeconds: Int = 0,
        endPaddingSeconds: Int = 0,
    ): RecordingRequest = RecordingRequest(
        id = id,
        channelId = channel.id,
        title = program.title,
        streamUrl = channel.streamUrl,
        startEpochSeconds = program.startEpochSeconds,
        endEpochSeconds = program.endEpochSeconds,
        startPaddingSeconds = startPaddingSeconds,
        endPaddingSeconds = endPaddingSeconds,
    )

    fun conflicts(left: RecordingRequest, right: RecordingRequest): Boolean =
        left.captureStartEpochSeconds < right.captureEndEpochSeconds &&
            right.captureStartEpochSeconds < left.captureEndEpochSeconds

    /**
     * A capture that reached its stop without writing a byte is a failure, never COMPLETED.
     * A COMPLETED entry with an empty file would be offered for playback.
     */
    fun finalState(requested: RecordingState, bytesWritten: Long): RecordingState {
        require(bytesWritten >= 0)
        return if (requested == RecordingState.COMPLETED && bytesWritten == 0L) {
            RecordingState.FAILED
        } else {
            requested
        }
    }
}
