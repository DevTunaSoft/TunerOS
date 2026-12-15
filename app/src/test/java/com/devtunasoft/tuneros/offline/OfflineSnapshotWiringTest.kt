package com.devtunasoft.tuneros.offline

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-contract checks for the offline-snapshot wiring in MainActivity and the snapshot
 * store. Pure text scans over the production sources (the repo's established pattern for
 * wiring that only exists in the Android layer): no Android classes, no fixture secrets.
 * These fail if a later edit drops the persist gate, restores the snapshot on the UI thread,
 * logs a URL, or lets a user import overwrite the last-good snapshot.
 */
class OfflineSnapshotWiringTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (true) {
            if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile ?: error("Cannot locate app module")
        }
    }

    private fun mainActivity(): String =
        File(repoRoot(), "app/src/main/java/com/devtunasoft/tuneros/MainActivity.kt").readText()

    private fun store(): String =
        File(repoRoot(), "app/src/main/java/com/devtunasoft/tuneros/SourceSnapshotStore.kt").readText()

    private fun compact(text: String): String = text.replace(Regex("\\s+"), " ")

    @Test
    fun importsCaptureValidatedBytesAndPersistBehindPolicyGate() {
        val text = compact(mainActivity())
        assertTrue(text.contains("TeeCaptureInputStream(raw"))
        assertTrue(text.contains("SourceRecoveryPolicy.mayPersistSnapshot("))
        assertTrue(text.contains("sourceSnapshots.save(SourceSnapshotCodec.KIND_PLAYLIST"))
        assertTrue(text.contains("sourceSnapshots.save(SourceSnapshotCodec.KIND_GUIDE"))
    }

    @Test
    fun coldStartFallsBackToSnapshotOnlyAfterRecoveryDownloadFails() {
        val text = compact(mainActivity())
        assertTrue(text.contains("onFailureRestore"))
        assertTrue(text.contains("restorePlaylistSnapshotIfAvailable()"))
        assertTrue(text.contains("restoreGuideSnapshotIfAvailable()"))
        // Recovery-QA launches must stay on the URL path so CI still proves URL reload.
        assertTrue(text.contains("val snapshotFallback = qaRecoveryMode() == null"))
    }

    @Test
    fun snapshotRestoreRunsOnWorkerAndNeverOnUiThread() {
        val text = mainActivity()
        val playlistFn = text.substringAfter("private fun restorePlaylistSnapshotIfAvailable()")
            .substringBefore("private fun restoreGuideSnapshotIfAvailable()")
        val guideFn = playlistFn.substringBefore("\n    /** Long press").let {
            text.substringAfter("private fun restoreGuideSnapshotIfAvailable()")
                .substringBefore("private fun toggleFavorite")
        }
        assertTrue(playlistFn.contains("worker.execute"))
        assertTrue(guideFn.contains("worker.execute"))
        assertTrue(playlistFn.contains("runOnUiThread"))
        assertTrue(guideFn.contains("runOnUiThread"))
        // Parsing happens before the UI-thread commit block in both functions.
        assertTrue(playlistFn.indexOf("PlaylistParser.parseReport") < playlistFn.indexOf("runOnUiThread"))
        assertTrue(guideFn.indexOf("GuideParser.parse") < guideFn.indexOf("runOnUiThread"))
    }

    @Test
    fun snapshotMessagesNeverContainAUrl() {
        val text = mainActivity()
        val offlineLines = text.lines().filter { line ->
            line.contains("Offline:") || line.contains("saved copy")
        }
        assertTrue(offlineLines.isNotEmpty())
        for (line in offlineLines) {
            assertFalse("status line leaks a URL: $line", line.contains("http"))
            assertFalse("status line interpolates a URL: $line", line.contains("\$url"))
        }
    }

    @Test
    fun storeEncryptsAndAtomicallyRotates() {
        val text = compact(store())
        assertTrue(text.contains("AES/GCM/NoPadding"))
        assertTrue(text.contains("AndroidKeyStore"))
        assertTrue(text.contains("tuneros_snapshots_v1"))
        assertTrue(text.contains("out.fd.sync()"))
        assertTrue(text.contains("renameTo(previous)"))
        assertTrue(text.contains("renameTo(current)"))
        assertTrue(text.contains("shouldFallBackToPrevious"))
    }

    @Test
    fun storeRejectsEmptyOversizedAndUnknownKinds() {
        val text = compact(store())
        assertTrue(text.contains("plaintext.isEmpty()"))
        assertTrue(text.contains("MAX_SNAPSHOT_BYTES"))
        assertTrue(text.contains("KIND_PLAYLIST"))
        assertTrue(text.contains("KIND_GUIDE"))
    }

    @Test
    fun noSnapshotCodeLogsUrlsOrSecrets() {
        for (source in listOf(mainActivity(), store())) {
            for (line in source.lines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("//") || trimmed.startsWith("*")) continue
                assertFalse("log call in snapshot path: $line", trimmed.startsWith("Log."))
                assertFalse("print in snapshot path: $line", trimmed.startsWith("println("))
            }
        }
    }
}
