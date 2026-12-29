package com.khosravi.devin.present.testing

import android.content.Context
import com.khosravi.devin.present.session.SessionCallerResolver
import com.khosravi.devin.present.session.SessionController
import com.khosravi.devin.present.session.SessionRecord
import com.khosravi.devin.present.session.SessionSource
import com.khosravi.devin.present.session.SessionState
import com.khosravi.devin.present.session.StopReason

/** Shared helpers for the tests of Devin's QA session recording. */
object SessionFixture {

    const val CLIENT = "cab.snapp.passenger"
    const val CLIENT_UID = 10_123
    const val OTHER_CLIENT = "com.khosravi.sample.devin"
    const val OTHER_UID = 10_124
    const val UNKNOWN_UID = 10_999

    /** The moment the recording of a test's session started. */
    const val RECORDING_STARTED_AT_UTC_MS = 1_762_000_000_000L

    /** S, the first frame, ten seconds after the recording started. */
    val FIRST_FRAME_UTC_MS: Long = RECORDING_STARTED_AT_UTC_MS + 10_000L

    /** E, the moment the screen capture stopped, twenty seconds after the first frame. */
    val CAPTURE_STOPPED_AT_UTC_MS: Long = RECORDING_STARTED_AT_UTC_MS + 30_000L

    fun at(seconds: Long): Long = RECORDING_STARTED_AT_UTC_MS + seconds * 1_000L

    /**
     * A session that recorded frames and was stopped by the tester, as its recorder leaves it:
     * the video file is closed and the moment of the capture stop is known, unless it is `null`.
     */
    fun recorded(
        sessionId: String = "session-1",
        captureStoppedAtUtcMs: Long? = CAPTURE_STOPPED_AT_UTC_MS,
        stopRequestedAtUtcMs: Long? = captureStoppedAtUtcMs?.minus(40L),
        stopReason: StopReason = StopReason.USER,
        state: SessionState = SessionState.FINALIZING,
    ) = SessionRecord(
        sessionId = sessionId,
        source = SessionSource.SHAKE,
        clientPackage = CLIENT,
        requestedAtUtcMs = RECORDING_STARTED_AT_UTC_MS,
        requestedAtElapsedMs = 1_000L,
        requestId = SessionRequestFixture.REQUEST_ID,
        hostRunId = "run-42",
        hostVersionName = "15.1.0",
        hostVersionCode = 1_234L,
        hostBuildLabel = "DevCloudQA",
        sdkVersion = "0.1.0",
        recordingStartedAtUtcMs = RECORDING_STARTED_AT_UTC_MS,
        recordingStartedNanos = 5_000_000_000L,
        firstFrameUtcMs = FIRST_FRAME_UTC_MS,
        // Presented 10 seconds after the recording started on the monotonic clock too, so that the
        // first frame's presentation maps to FIRST_FRAME_UTC_MS: the video and the report agree.
        firstFramePtsUs = 15_000_000L,
        captureStoppedAtUtcMs = captureStoppedAtUtcMs,
        captureStoppedNanos = captureStoppedAtUtcMs?.let { 5_000_000_000L + (it - RECORDING_STARTED_AT_UTC_MS) * 1_000L },
        lastFrameUtcMs = at(20),
        lastFramePtsUs = 35_000_000L,
        frameCount = 300,
        videoSizeBytes = 4_096L,
        videoClosed = true,
        stopRequestedAtUtcMs = stopRequestedAtUtcMs,
        stopReason = stopReason,
        state = state,
    )

    /**
     * Forgets the one controller that Devin's screens share. Robolectric gives each test a new app
     * folder, so a controller of an earlier test would look in the wrong place.
     */
    fun forgetSharedController() {
        val field = SessionController::class.java.getDeclaredField("instance").apply { isAccessible = true }
        field.set(null, null)
    }

    /**
     * Calls [condition] until it returns a value and gives it back. Work on the report thread, or
     * on a coroutine, does not follow Robolectric's clock, so a test waits for it here.
     */
    fun <T : Any> await(timeoutMs: Long = 5_000L, condition: () -> T?): T {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            condition()?.let { return it }
            Thread.sleep(20L)
        }
        throw AssertionError("Nothing happened within $timeoutMs ms")
    }
}

/**
 * Names the app behind each UID without asking the package manager. A UID is accepted only when
 * its package is a registered client, as in Devin's own resolver.
 */
internal class MappedCallers(context: Context, vararg callers: Pair<Int, String>) : SessionCallerResolver(context) {

    private val packages = callers.toMap()

    override fun resolve(callingUid: Int, registeredClients: Set<String>): String? =
        packages[callingUid]?.takeIf { it in registeredClients }
}
