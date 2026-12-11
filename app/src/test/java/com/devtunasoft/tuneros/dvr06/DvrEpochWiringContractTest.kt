package com.devtunasoft.tuneros.dvr06

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DVR core/service wiring hardening (2026-12-11): source contracts proving the
 * per-recording cancellation epoch actually reaches every capture path in
 * `DvrRecordingService` after PR #280, including the abort-mid-poll sleep.
 *
 * PR #280 added `recordingEpoch` parameters to `captureRaw`/`captureHls`/
 * `captureDash` cancelled lambdas and to `sleepRecordingPoll`, but left two
 * decision points reading only the shared `cancelled` flag:
 *   - `captureRaw`: `deadlineReached = now >= end && !cancelled.get()`
 *   - `captureDash` CANCELLED branch: `if (reachedStop && !cancelled.get())`
 * After a start -> cancel -> restart, the shared flag is reset by the new
 * START, so the old recording reaching its deadline could be promoted to
 * COMPLETED. These contracts require both sites to consult the epoch.
 *
 * Source text only; no android.* stub, device, URL, credential or media.
 */
class DvrEpochWiringContractTest {

    private val source: String get() = Dvr06Sources.service()

    private fun body(signature: String): String = Dvr06Sources.member(source, signature)

    private fun compact(text: String): String = Dvr06Sources.compact(text)

    // ---------------------------------------------------------- capture paths

    @Test
    fun rawCaptureCancelledLambdaConsultsTheEpoch() {
        val body = compact(body("private fun captureRaw("))
        assertTrue(
            "raw copy must stop on its own epoch, not only the shared flag",
            body.contains("cancellationEpoch.isCancelled(recordingEpoch)"),
        )
    }

    @Test
    fun hlsCaptureCancelledLambdaConsultsTheEpoch() {
        val body = compact(body("private fun captureHls("))
        assertTrue(
            "HLS poll/copy must stop on its own epoch",
            body.contains("cancellationEpoch.isCancelled(recordingEpoch)"),
        )
    }

    @Test
    fun dashCaptureCancelledLambdaConsultsTheEpoch() {
        val body = compact(body("private fun captureDash("))
        assertTrue(
            "DASH poll/copy must stop on its own epoch",
            body.contains("cancellationEpoch.isCancelled(recordingEpoch)"),
        )
    }

    // ------------------------------------------- deadline/promotion decisions

    @Test
    fun rawDeadlineDecisionConsultsTheEpochNotOnlyTheSharedFlag() {
        val body = compact(body("private fun captureRaw("))
        assertTrue(
            "a STOP for this recording must block the deadline->COMPLETED promotion " +
                "even after a restart reset the shared flag",
            body.contains("deadlineReached") &&
                body.contains("cancellationEpoch.isCancelled(recordingEpoch)"),
        )
        // The exact defective assignment must be gone (anchored to the
        // declaration + following statement so the cancelled-lambda line and
        // the fixed `&& epoch` continuation cannot false-match).
        assertFalse(
            "deadlineReached must not ignore the epoch",
            body.contains("val deadlineReached = nowSeconds() >= endEpochSeconds && !cancelled.get() return"),
        )
    }

    @Test
    fun dashCancelledPromotionConsultsTheEpochNotOnlyTheSharedFlag() {
        val body = compact(body("private fun captureDash("))
        assertFalse(
            "DASH CANCELLED must not promote on reachedStop using only the shared flag",
            body.contains("reachedStop && !cancelled.get())"),
        )
        assertTrue(
            "DASH promotion guard must consult the recording epoch",
            body.contains("cancellationEpoch.isCancelled(recordingEpoch)"),
        )
    }

    // ------------------------------------------------------- abort-mid-poll

    @Test
    fun pollSleepAbortsOnTheActiveEpoch() {
        val body = compact(body("private fun sleepRecordingPoll("))
        assertTrue(
            "sleepRecordingPoll must wake promptly when the active epoch is cancelled",
            body.contains("cancellationEpoch.isCancelled(currentRecordingEpoch.get())"),
        )
        assertTrue(body.contains("cancelled.get()"))
    }

    @Test
    fun capturePublishesItsEpochBeforeAnyPollOrCopy() {
        val body = compact(body("private fun capture("))
        val publish = body.indexOf("currentRecordingEpoch.set(recordingEpoch)")
        assertTrue("capture must publish the active epoch for the poll sleep", publish >= 0)
        val firstDispatch = minOf(
            body.indexOf("captureHls(").takeIf { it >= 0 } ?: Int.MAX_VALUE,
            body.indexOf("captureDash(").takeIf { it >= 0 } ?: Int.MAX_VALUE,
            body.indexOf("captureRaw(").takeIf { it >= 0 } ?: Int.MAX_VALUE,
        )
        assertTrue(
            "epoch publication must precede the first capture dispatch",
            publish < firstDispatch,
        )
    }

    // ------------------------------------------------------ entry-point wiring

    @Test
    fun everyServiceEntryPointOpensACleanEpochState() {
        val compactSource = compact(source)
        // Programmatic START (guide Record, scheduled alarm, QA harness) all
        // funnel through startRecording, which must reset the shared flag AND
        // open a fresh epoch before handing the token to the worker.
        assertTrue(
            compactSource.contains("val recordingEpoch = cancellationEpoch.beginRecording()"),
        )
        assertTrue(
            compactSource.contains(
                "capture(id, url, endEpochSeconds, userAgent, referer, recordingEpoch)",
            ),
        )
        // STOP and onDestroy must both mark the epoch (not only the shared flag).
        assertTrue(
            compactSource.contains("ACTION_STOP -> { cancellationEpoch.cancelActive()"),
        )
        val destroy = compact(body("override fun onDestroy()"))
        assertTrue(destroy.contains("cancellationEpoch.cancelActive()"))
    }

    @Test
    fun epochTokensAreMonotonicAndIsolatedAcrossRestart() {
        // Behavioural contract on the real production class via reflection,
        // complementing DvrCancellationEpochRegressionTest with a three-token
        // start->cancel->restart sequence.
        val epoch = try {
            Class.forName("com.devtunasoft.tuneros.DvrCancellationEpoch")
                .declaredConstructors.first().apply { isAccessible = true }.newInstance()
        } catch (error: Throwable) {
            throw AssertionError("Missing DvrCancellationEpoch: ${error.javaClass.simpleName}")
        }
        fun call(name: String, vararg args: Any?): Any? =
            epoch.javaClass.methods.first { it.name == name }
                .apply { isAccessible = true }.invoke(epoch, *args)

        val first = call("beginRecording") as Long
        call("cancelActive")
        val second = call("beginRecording") as Long
        assertEquals(first + 1, second)
        assertTrue("first STOP stays terminal", call("isCancelled", first) as Boolean)
        assertFalse("restart token is clean", call("isCancelled", second) as Boolean)
        call("cancelActive") // STOP for second
        val third = call("beginRecording") as Long
        assertEquals(second + 1, third)
        assertTrue(call("isCancelled", first) as Boolean)
        assertTrue(call("isCancelled", second) as Boolean)
        assertFalse(call("isCancelled", third) as Boolean)
        assertFalse(call("isCancelled", 0L) as Boolean)
    }
}
