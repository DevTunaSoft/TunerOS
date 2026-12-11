package com.devtunasoft.tuneros.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecordingWorkerLifecycleConcurrencyRegressionTest {
    @Test fun concurrentTerminalCallbacksQueueCleanupExactlyOnce() {
        val worker = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cleanups = AtomicInteger(0)
        val done = CountDownLatch(1)
        try {
            worker.execute {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val callbacks = (0 until 8).map {
                Thread {
                    RecordingWorkerLifecycle.shutdownAfterPendingWork(worker) {
                        cleanups.incrementAndGet()
                        done.countDown()
                    }
                }
            }
            callbacks.forEach { it.start() }
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            callbacks.forEach { it.join(5_000) }
            assertEquals(1, cleanups.get())
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}