package com.khosravi.devin.present.session

import org.json.JSONObject

/** How the session was started: by a shake in the client app, or from Devin itself (notification or screen). */
enum class SessionSource { SHAKE, NOTIFICATION }

/**
 * Where a session is. It moves from [PENDING_CONSENT] to [RECORDING], then [FINALIZING], and
 * ends as [READY] or [INCOMPLETE]. A request that never recorded a frame ends as [CANCELLED].
 */
enum class SessionState {
    PENDING_CONSENT,
    RECORDING,
    FINALIZING,
    READY,
    INCOMPLETE,
    CANCELLED;

    /** A session in one of these states still owns Devin's single recording slot. */
    val isActive: Boolean
        get() = this == PENDING_CONSENT || this == RECORDING || this == FINALIZING

    val isOver: Boolean
        get() = this == READY || this == INCOMPLETE || this == CANCELLED

    /** The name sent to the SDK. */
    val wireName: String
        get() = name.lowercase()
}

/** Why a recording stopped, or why a request never recorded. */
enum class StopReason {
    /** Stop asked by the tester: the notification action, Devin's screen, or the client's cancel before consent. */
    USER,

    /** The client app cancelled its own request before Devin asked for consent. */
    HOST_CANCELLED,

    /** The tester declined the system capture prompt. */
    CONSENT_DENIED,

    /** The consent screen was never shown, or was left without an answer. */
    EXPIRED,

    /** The system stopped sharing the screen. */
    SYSTEM_REVOKED,

    /** The screen turned off or was locked, so nothing of the app was visible any more. */
    SCREEN_OFF,

    /** The recording reached Devin's maximum length. */
    MAX_DURATION,

    /** Devin's process ended while the session was unfinished. */
    PROCESS_DEATH,

    /** Any other failure. [SessionRecord.detail] says which. */
    ERROR,
}

/**
 * One session recording. Each time is stored separately, because they answer different
 * questions and are measured with different accuracy:
 *
 * - `requested*` and `stopRequestedAtUtcMs` are the moments Devin handled the request and the
 *   stop. They are exact for Devin, and the request time is the host's own statement of it.
 * - `recordingStarted*` is the clock reference of the recording: [recordingStartedAtUtcMs] is the
 *   wall clock and [recordingStartedNanos] the monotonic clock, read together when capture
 *   starts. A frame's `*PtsUs` is on the same monotonic clock.
 * - `firstFrame*` is S, the first frame the encoder wrote. It opens the report window. It is
 *   later than the moment the frame was on screen, by the encoder's delay.
 * - `captureStopped*` is E, the moment the screen capture stopped. It closes the report window:
 *   a line logged at E or later is not in the report. It is `null` when Devin's process ended
 *   before the capture stopped.
 * - `lastFrame*` is the last frame the encoder wrote. A screen that does not change produces no
 *   frames, so it can be long before E. It gives the length of the video and is not an end.
 * - `videoClosed` says that the video file was closed and checked. A session that recorded
 *   frames stays open until then; the report of a session is built only after it.
 * - `reportFailure` says why an ended session has no report: its build failed, or did not
 *   finish in time. It is cleared when a checked report exists. It is kept apart from
 *   [detail], which says what happened to the recording itself.
 */
data class SessionRecord(
    val sessionId: String,
    val source: SessionSource,
    val clientPackage: String,
    val requestedAtUtcMs: Long,
    val requestedAtElapsedMs: Long,
    val requestId: String? = null,
    val hostRunId: String? = null,
    val hostVersionName: String? = null,
    val hostVersionCode: Long? = null,
    val hostBuildLabel: String? = null,
    val sdkVersion: String? = null,
    val consentShownAtUtcMs: Long? = null,
    val recordingStartedAtUtcMs: Long? = null,
    val recordingStartedNanos: Long? = null,
    val firstFrameUtcMs: Long? = null,
    val firstFramePtsUs: Long? = null,
    val captureStoppedAtUtcMs: Long? = null,
    val captureStoppedNanos: Long? = null,
    val lastFrameUtcMs: Long? = null,
    val lastFramePtsUs: Long? = null,
    val frameCount: Int = 0,
    val videoSizeBytes: Long = 0,
    val videoClosed: Boolean = false,
    val stopRequestedAtUtcMs: Long? = null,
    val stopReason: StopReason? = null,
    val state: SessionState = SessionState.PENDING_CONSENT,
    val detail: String? = null,
    val reportFailure: String? = null,
) {
    val isActive: Boolean
        get() = state.isActive

    /** Whether all that is missing from this session is its report. */
    val waitsOnlyForReport: Boolean
        get() = state == SessionState.FINALIZING || (state.isOver && state != SessionState.CANCELLED && reportFailure != null)

    /** Whether the video file holds frames and can be offered to the tester. */
    val hasVideo: Boolean
        get() = (state == SessionState.READY || state == SessionState.INCOMPLETE) && frameCount > 0 && videoSizeBytes > 0

    /**
     * Whether the video file was closed and checked. A session saved by an earlier Devin version,
     * which did not record this, is over and holds frames: its file counts as closed.
     */
    val isVideoClosed: Boolean
        get() = videoClosed || (state != SessionState.CANCELLED && frameCount > 0 && (state == SessionState.READY || state == SessionState.INCOMPLETE))

    /**
     * The session as it ends, now that its report exists. `READY` means that the tester stopped
     * it, that frames were recorded, that its video can be played and that nothing went wrong;
     * anything else ends as `INCOMPLETE`.
     *
     * The report is written with this record, and Devin's own record becomes it, so that the two
     * never disagree about how the session ended.
     */
    fun asEnded(): SessionRecord {
        val asIntended = stopReason == StopReason.USER && frameCount > 0 && videoSizeBytes > 0 && detail == null
        return copy(state = if (asIntended) SessionState.READY else SessionState.INCOMPLETE, reportFailure = null)
    }

    /** Video length as written in the file, from the first to the last frame. */
    val videoDurationMs: Long?
        get() = if (firstFramePtsUs != null && lastFramePtsUs != null) (lastFramePtsUs - firstFramePtsUs) / 1_000 else null

    /** Wall-clock estimate of a frame's display time, from the frame's presentation time. */
    fun frameUtcMs(ptsUs: Long): Long? {
        val startUtc = recordingStartedAtUtcMs ?: return null
        val startNanos = recordingStartedNanos ?: return null
        return startUtc + (ptsUs - startNanos / 1_000) / 1_000
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put(KEY_SESSION_ID, sessionId)
        put(KEY_SOURCE, source.name)
        put(KEY_CLIENT_PACKAGE, clientPackage)
        put(KEY_REQUEST_ID, requestId)
        put(KEY_HOST_RUN_ID, hostRunId)
        put(KEY_HOST_VERSION_NAME, hostVersionName)
        put(KEY_HOST_VERSION_CODE, hostVersionCode)
        put(KEY_HOST_BUILD_LABEL, hostBuildLabel)
        put(KEY_SDK_VERSION, sdkVersion)
        put(KEY_REQUESTED_AT_UTC_MS, requestedAtUtcMs)
        put(KEY_REQUESTED_AT_ELAPSED_MS, requestedAtElapsedMs)
        put(KEY_CONSENT_SHOWN_AT_UTC_MS, consentShownAtUtcMs)
        put(KEY_RECORDING_STARTED_AT_UTC_MS, recordingStartedAtUtcMs)
        put(KEY_RECORDING_STARTED_NANOS, recordingStartedNanos)
        put(KEY_FIRST_FRAME_UTC_MS, firstFrameUtcMs)
        put(KEY_FIRST_FRAME_PTS_US, firstFramePtsUs)
        put(KEY_CAPTURE_STOPPED_AT_UTC_MS, captureStoppedAtUtcMs)
        put(KEY_CAPTURE_STOPPED_NANOS, captureStoppedNanos)
        put(KEY_LAST_FRAME_UTC_MS, lastFrameUtcMs)
        put(KEY_LAST_FRAME_PTS_US, lastFramePtsUs)
        put(KEY_FRAME_COUNT, frameCount)
        put(KEY_VIDEO_SIZE_BYTES, videoSizeBytes)
        put(KEY_VIDEO_CLOSED, videoClosed)
        put(KEY_STOP_REQUESTED_AT_UTC_MS, stopRequestedAtUtcMs)
        put(KEY_STOP_REASON, stopReason?.name)
        put(KEY_STATE, state.name)
        put(KEY_DETAIL, detail)
        put(KEY_REPORT_FAILURE, reportFailure)
    }

    companion object {
        fun fromJson(json: JSONObject): SessionRecord? {
            val sessionId = json.optString(KEY_SESSION_ID).takeIf { it.isNotEmpty() } ?: return null
            return SessionRecord(
                sessionId = sessionId,
                source = enumValueOrDefault(json.optString(KEY_SOURCE), SessionSource.NOTIFICATION),
                clientPackage = json.optString(KEY_CLIENT_PACKAGE),
                requestedAtUtcMs = json.optLong(KEY_REQUESTED_AT_UTC_MS),
                requestedAtElapsedMs = json.optLong(KEY_REQUESTED_AT_ELAPSED_MS),
                requestId = json.optStringOrNull(KEY_REQUEST_ID),
                hostRunId = json.optStringOrNull(KEY_HOST_RUN_ID),
                hostVersionName = json.optStringOrNull(KEY_HOST_VERSION_NAME),
                hostVersionCode = json.optLongOrNull(KEY_HOST_VERSION_CODE),
                hostBuildLabel = json.optStringOrNull(KEY_HOST_BUILD_LABEL),
                sdkVersion = json.optStringOrNull(KEY_SDK_VERSION),
                consentShownAtUtcMs = json.optLongOrNull(KEY_CONSENT_SHOWN_AT_UTC_MS),
                recordingStartedAtUtcMs = json.optLongOrNull(KEY_RECORDING_STARTED_AT_UTC_MS),
                recordingStartedNanos = json.optLongOrNull(KEY_RECORDING_STARTED_NANOS),
                firstFrameUtcMs = json.optLongOrNull(KEY_FIRST_FRAME_UTC_MS),
                firstFramePtsUs = json.optLongOrNull(KEY_FIRST_FRAME_PTS_US),
                captureStoppedAtUtcMs = json.optLongOrNull(KEY_CAPTURE_STOPPED_AT_UTC_MS),
                captureStoppedNanos = json.optLongOrNull(KEY_CAPTURE_STOPPED_NANOS),
                lastFrameUtcMs = json.optLongOrNull(KEY_LAST_FRAME_UTC_MS),
                lastFramePtsUs = json.optLongOrNull(KEY_LAST_FRAME_PTS_US),
                frameCount = json.optInt(KEY_FRAME_COUNT),
                videoSizeBytes = json.optLong(KEY_VIDEO_SIZE_BYTES),
                videoClosed = json.optBoolean(KEY_VIDEO_CLOSED),
                stopRequestedAtUtcMs = json.optLongOrNull(KEY_STOP_REQUESTED_AT_UTC_MS),
                stopReason = json.optStringOrNull(KEY_STOP_REASON)?.let { reason ->
                    enumValueOrDefault(reason, StopReason.ERROR)
                },
                state = enumValueOrDefault(json.optString(KEY_STATE), SessionState.PENDING_CONSENT),
                detail = json.optStringOrNull(KEY_DETAIL),
                reportFailure = json.optStringOrNull(KEY_REPORT_FAILURE),
            )
        }

        private inline fun <reified T : Enum<T>> enumValueOrDefault(name: String, default: T): T =
            enumValues<T>().firstOrNull { it.name == name } ?: default

        private fun JSONObject.optStringOrNull(key: String): String? = optString(key)?.takeIf { it.isNotEmpty() }

        private fun JSONObject.optLongOrNull(key: String): Long? = if (isNull(key)) null else optLong(key)

        private const val KEY_SESSION_ID = "session_id"
        private const val KEY_SOURCE = "source"
        private const val KEY_CLIENT_PACKAGE = "client_package"
        private const val KEY_REQUEST_ID = "request_id"
        private const val KEY_HOST_RUN_ID = "host_run_id"
        private const val KEY_HOST_VERSION_NAME = "host_version_name"
        private const val KEY_HOST_VERSION_CODE = "host_version_code"
        private const val KEY_HOST_BUILD_LABEL = "host_build_label"
        private const val KEY_SDK_VERSION = "sdk_version"
        private const val KEY_REQUESTED_AT_UTC_MS = "requested_at_utc_ms"
        private const val KEY_REQUESTED_AT_ELAPSED_MS = "requested_at_elapsed_ms"
        private const val KEY_CONSENT_SHOWN_AT_UTC_MS = "consent_shown_at_utc_ms"
        private const val KEY_RECORDING_STARTED_AT_UTC_MS = "recording_started_at_utc_ms"
        private const val KEY_RECORDING_STARTED_NANOS = "recording_started_nanos"
        private const val KEY_FIRST_FRAME_UTC_MS = "first_frame_utc_ms"
        private const val KEY_FIRST_FRAME_PTS_US = "first_frame_pts_us"
        private const val KEY_CAPTURE_STOPPED_AT_UTC_MS = "capture_stopped_at_utc_ms"
        private const val KEY_CAPTURE_STOPPED_NANOS = "capture_stopped_nanos"
        private const val KEY_LAST_FRAME_UTC_MS = "last_frame_utc_ms"
        private const val KEY_LAST_FRAME_PTS_US = "last_frame_pts_us"
        private const val KEY_FRAME_COUNT = "frame_count"
        private const val KEY_VIDEO_SIZE_BYTES = "video_size_bytes"
        private const val KEY_VIDEO_CLOSED = "video_closed"
        private const val KEY_STOP_REQUESTED_AT_UTC_MS = "stop_requested_at_utc_ms"
        private const val KEY_STOP_REASON = "stop_reason"
        private const val KEY_STATE = "state"
        private const val KEY_DETAIL = "detail"
        private const val KEY_REPORT_FAILURE = "report_failure"
    }
}
