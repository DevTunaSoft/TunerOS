package com.devtunasoft.tuneros.core

/**
 * Pure decision rules for restoring previously validated sources after an
 * Android process restart. No URLs are logged, stored or fetched here.
 *
 * An active import or unsaved user edit always wins over background recovery.
 */
object SourceRecoveryPolicy {
    fun shouldRestore(
        savedUrl: String?,
        displayedUrl: String,
        hasLoadedData: Boolean,
        hasActiveImport: Boolean,
    ): Boolean =
        !savedUrl.isNullOrBlank() && savedUrl == displayedUrl &&
            !hasLoadedData && !hasActiveImport

    /** Ignore a result once a newer import request has superseded it. */
    fun mayCommit(validResult: Boolean, requestEpoch: Int, latestEpoch: Int): Boolean =
        validResult && requestEpoch == latestEpoch

    /**
     * Whether freshly downloaded bytes may replace the persisted last-good snapshot. The
     * same gate as [mayCommit] plus a non-empty validated payload: a failed, empty or
     * superseded import never overwrites the snapshot a cold start depends on.
     */
    fun mayPersistSnapshot(
        validResult: Boolean,
        requestEpoch: Int,
        latestEpoch: Int,
        capturedBytes: Long,
        capturedComplete: Boolean,
    ): Boolean =
        mayCommit(validResult, requestEpoch, latestEpoch) &&
            capturedComplete && capturedBytes > 0L

    /**
     * Whether a corrupted current snapshot should fall back to the previous generation.
     * Only a complete, non-empty previous generation counts; an absent one restores nothing.
     */
    fun shouldFallBackToPrevious(previousPlaintextBytes: Long): Boolean =
        previousPlaintextBytes > 0L

    /**
     * Whether the persisted snapshot may stand in for a failed startup-recovery download.
     * A user-initiated import that is already running or has loaded data always wins, which
     * keeps this fallback from ever replacing fresher state.
     */
    fun shouldRestoreSnapshot(
        hasSnapshot: Boolean,
        hasLoadedData: Boolean,
        hasActiveImport: Boolean,
    ): Boolean = hasSnapshot && !hasLoadedData && !hasActiveImport
}
