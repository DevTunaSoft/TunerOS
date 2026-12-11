package com.devtunasoft.tuneros.core

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

/**
 * Finish accepted recording work before closing its persistence resources.
 * Uses the existing single-thread executor; never waits on Android's main thread.
 *
 * Only call from the service's terminal lifecycle path, after stopping new submissions.
 */
object RecordingWorkerLifecycle {
    fun shutdownAfterPendingWork(worker: ExecutorService, cleanup: () -> Unit) {
        // Terminal lifecycle callbacks can arrive more than once for the same worker
        // (for example onStop then onDestroy), and may race. Serialise per worker so
        // the isShutdown check and the shutdown() call stay atomic: only the first
        // caller queues the cleanup, and a worker that is already shutting down is
        // never given a second cleanup.
        synchronized(worker) {
            if (worker.isShutdown) return
            try {
                worker.execute(cleanup)
                worker.shutdown()
            } catch (rejected: RejectedExecutionException) {
                // The worker was shut down between the check and the submission.
                // Leave it as-is; the cleanup is either already queued or has run.
            }
        }
    }
}
