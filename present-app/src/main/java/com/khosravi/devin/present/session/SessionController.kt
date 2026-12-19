package com.khosravi.devin.present.session

import android.app.Application
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.khosravi.devin.present.data.AppPref
import com.khosravi.devin.present.data.ClientContentProvider
import com.khosravi.devin.present.session.SessionContract.KEY_CREATED_AT_ELAPSED_MS
import com.khosravi.devin.present.session.SessionContract.KEY_CREATED_AT_UTC_MS
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_BUILD_LABEL
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_PACKAGE
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_RUN_ID
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_VERSION_CODE
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_VERSION_NAME
import com.khosravi.devin.present.session.SessionContract.KEY_PROTOCOL_VERSION
import com.khosravi.devin.present.session.SessionContract.KEY_REQUEST_ID
import com.khosravi.devin.present.session.SessionContract.KEY_SDK_VERSION
import com.khosravi.devin.present.tmpFileForCache
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/** A session request as a client app sent it. Nothing in it is trusted as identity. */
internal data class SessionRequest(
    val protocolVersion: Int,
    val requestId: String,
    val hostRunId: String,
    val createdAtUtcMs: Long,
    val createdAtElapsedMs: Long,
    val hostPackage: String,
    val hostVersionCode: Long,
    val hostVersionName: String,
    val hostBuildLabel: String,
    val sdkVersion: String,
) {
    companion object {
        /**
         * Reads every field with its exact type. A missing field or a wrong type makes the
         * request invalid.
         */
        fun parse(extras: Bundle?): SessionRequest {
            if (extras == null) throw IllegalArgumentException("The request is empty")
            val reader = RequestFields(extras)
            val request = SessionRequest(
                protocolVersion = reader.int(KEY_PROTOCOL_VERSION),
                requestId = reader.string(KEY_REQUEST_ID),
                hostRunId = reader.string(KEY_HOST_RUN_ID),
                createdAtUtcMs = reader.long(KEY_CREATED_AT_UTC_MS),
                createdAtElapsedMs = reader.long(KEY_CREATED_AT_ELAPSED_MS),
                hostPackage = reader.string(KEY_HOST_PACKAGE),
                hostVersionCode = reader.long(KEY_HOST_VERSION_CODE),
                hostVersionName = reader.string(KEY_HOST_VERSION_NAME),
                hostBuildLabel = reader.string(KEY_HOST_BUILD_LABEL),
                sdkVersion = reader.string(KEY_SDK_VERSION),
            )
            val unreadable = reader.unreadable
            if (unreadable.isNotEmpty()) {
                throw IllegalArgumentException("These fields are missing or have the wrong type: ${unreadable.joinToString()}")
            }
            return request
        }
    }
}

/**
 * Android's typed getters answer the given default both for a key that is absent and for a key
 * whose value has another type, so each default is a value that no request holds. A field read
 * as that default is collected in [unreadable].
 */
private class RequestFields(private val extras: Bundle) {
    val unreadable = ArrayList<String>()

    fun int(key: String): Int = extras.getInt(key, UNSET_INT).also { if (it == UNSET_INT) unreadable += key }

    fun long(key: String): Long = extras.getLong(key, UNSET_LONG).also { if (it == UNSET_LONG) unreadable += key }

    fun string(key: String): String = extras.getString(key, UNSET_STRING).orEmpty().also { if (it == UNSET_STRING) unreadable += key }

    private companion object {
        const val UNSET_INT = Int.MIN_VALUE
        const val UNSET_LONG = Long.MIN_VALUE
        const val UNSET_STRING = "\u0000unset"
    }
}

/**
 * What the recorder measured, handed to the controller once the video file is closed.
 *
 * [firstFrameUtcMs] is S, the first frame the encoder wrote. [captureStoppedAtUtcMs] is E, the
 * moment the screen capture stopped; it is `null` when the capture never stopped in the process
 * that recorded, which happens when Devin's process ends first.
 */
data class RecordingResult(
    val frameCount: Int,
    val firstFramePtsUs: Long?,
    val lastFramePtsUs: Long?,
    val firstFrameUtcMs: Long?,
    val lastFrameUtcMs: Long?,
    val captureStoppedAtUtcMs: Long?,
    val captureStoppedNanos: Long?,
) {
    companion object {
        /** What is known of a recording from its saved record, for a file that no recorder will report on. */
        fun savedProgress(record: SessionRecord) = RecordingResult(
            frameCount = record.frameCount,
            firstFramePtsUs = record.firstFramePtsUs,
            lastFramePtsUs = record.lastFramePtsUs,
            firstFrameUtcMs = record.firstFrameUtcMs,
            lastFrameUtcMs = record.lastFrameUtcMs,
            captureStoppedAtUtcMs = record.captureStoppedAtUtcMs,
            captureStoppedNanos = record.captureStoppedNanos,
        )
    }
}

/** The recorder of the active session. [requestStop] returns at once; the file closes later. */
interface SessionRecorder {
    val sessionId: String
    fun requestStop()
}

/**
 * The one place that decides what happens to a session. Every start (an accepted request from a
 * client app, or Devin's own notification and screen) and every stop (the notification action,
 * Devin's screen, the system, the client's cancel) pass through here, and only one session is
 * active at a time.
 *
 * A session is over in one of three ways. With no frame recorded it is cancelled and nothing is
 * kept. With frames recorded, its video file is closed and checked in [closeVideo], then its
 * report is written and checked; only then does the session become `READY`, when the tester
 * stopped it and nothing went wrong, or `INCOMPLETE`. The session stays active, as
 * `FINALIZING`, until then, so no other session starts while its report is still being made.
 *
 * The methods are synchronized and only read or write small files, so the provider, the
 * recording service and the screens can call them from any thread.
 */
class SessionController internal constructor(
    private val app: Application,
    /** Decides which app is calling. Devin's own reads the package manager; a test passes a stand-in. */
    private val callerResolver: SessionCallerResolver = SessionCallerResolver(app),
    /** Says whether a closed video file can be read. Devin's own asks Android; a test decides without a file. */
    private val videoValidator: (File) -> Boolean = VideoValidation::hasVideoTrack,
    /** How long a report waits after the capture stopped, for log lines still on their way to Devin. */
    private val reportDelayMs: Long = SessionReportBuilder.BUILD_DELAY_AFTER_STOP_MS,
    /** Where the report reads the rows of the client. Devin reads its log store; a test supplies rows. */
    reportLogSource: SessionLogSource? = null,
) {

    private val store = SessionStore(app.filesDir.resolve(SESSIONS_DIR))
    private val appPref = AppPref(app)
    private val notifications = SessionNotifications(app)
    private val reportBuilder = SessionReportBuilder(
        app,
        store,
        ::onReportBuilt,
        ::onReportFailed,
        reportLogSource ?: StoreLogSource(app),
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val storeReader = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DevinSessionStoreRead").apply { isDaemon = true }
    }
    private val listeners = ArrayList<Listener>()
    private val lock = Any()

    /** The recorder of the session being recorded, while the recording service runs. */
    @Volatile
    private var recorder: SessionRecorder? = null

    private val notifyRunnable = Runnable {
        synchronized(lock) { listeners.toList() }.forEach { it.onSessionsChanged() }
        // Devin's "Record session" notification gives way to an active session and returns afterwards,
        // so that the recording notification, with its Stop action, is the one the tester sees.
        updateStartNotification()
    }

    /** Ends a session whose report did not complete in time, so that it cannot block the next one. */
    private val staleCheckRunnable = Runnable { synchronized(lock) { expireStaleSessions() }; notifyChanged() }

    interface Listener {
        /** Called on the main thread after a session was added, changed or removed. */
        fun onSessionsChanged()
    }

    fun addListener(listener: Listener) = synchronized(lock) { listeners.add(listener) }

    fun removeListener(listener: Listener) = synchronized(lock) { listeners.remove(listener) }

    // --- The SDK contract. Called from SessionProvider with the caller's UID. ---

    /** `startSession`: a client app asks for a session. */
    fun startFromRequest(extras: Bundle?, callingUid: Int): Bundle {
        // The caller is known before its request is read, so an app that is no client learns
        // nothing about its request but that it is no client.
        val caller = callerResolver.resolve(callingUid, registeredClients())
            ?: return SessionContract.response(SessionContract.STATUS_UNAUTHORIZED, "Caller is not a registered client")
        val request = try {
            SessionRequest.parse(extras)
        } catch (exception: IllegalArgumentException) {
            return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, exception.message)
        }
        if (request.requestId.isBlank()) {
            return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, "request_id is missing")
        }
        if (request.protocolVersion != SessionContract.PROTOCOL_VERSION) return outdated()
        return synchronized(lock) {
            expireStaleSessions()
            activeSession()?.let { active ->
                return if (active.requestId == request.requestId) {
                    SessionContract.response(SessionContract.STATUS_DUPLICATE, "This request was already accepted")
                } else {
                    SessionContract.response(
                        SessionContract.STATUS_DUPLICATE,
                        "Session ${active.sessionId} is ${active.state.wireName}",
                    )
                }
            }
            val ageMs = SystemClock.elapsedRealtime() - request.createdAtElapsedMs
            if (ageMs > SessionContract.REQUEST_VALIDITY_MS || ageMs < -SessionContract.REQUEST_VALIDITY_MS) {
                return SessionContract.response(SessionContract.STATUS_EXPIRED, "The request is $ageMs ms old")
            }
            if (sessions().any { it.requestId == request.requestId }) {
                return SessionContract.response(SessionContract.STATUS_EXPIRED, "This request was already used")
            }
            // The report is made of the logs of the app that is calling, which the binder named.
            // The package the request claims is not used for that.
            val record = SessionRecord(
                sessionId = UUID.randomUUID().toString(),
                source = SessionSource.SHAKE,
                clientPackage = caller,
                requestedAtUtcMs = request.createdAtUtcMs,
                requestedAtElapsedMs = request.createdAtElapsedMs,
                requestId = request.requestId,
                hostRunId = request.hostRunId,
                hostVersionName = request.hostVersionName,
                hostVersionCode = request.hostVersionCode,
                hostBuildLabel = request.hostBuildLabel,
                sdkVersion = request.sdkVersion,
            )
            store.save(record)
            notifyChanged()
            SessionContract.sessionResponse(record.sessionId, record.state)
        }
    }

    /** `getSessionState`: the client app asks where its request went. */
    fun stateOfRequest(extras: Bundle?, callingUid: Int): Bundle {
        val caller = callerResolver.resolve(callingUid, registeredClients())
            ?: return SessionContract.response(SessionContract.STATUS_UNAUTHORIZED, "Caller is not a registered client")
        val (protocolVersion, requestId) = readReference(extras)
            ?: return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, "protocol_version and request_id are needed")
        if (protocolVersion != SessionContract.PROTOCOL_VERSION) return outdated()
        return synchronized(lock) {
            expireStaleSessions()
            // Another app's request gets the same answer as an unknown one.
            val record = sessions().firstOrNull { it.requestId == requestId && it.clientPackage == caller }
                ?: return SessionContract.response(SessionContract.STATUS_NOT_FOUND, "No session has this request")
            SessionContract.sessionResponse(record.sessionId, record.state)
        }
    }

    /** `cancelSession`: the client app gives its request back. Asking twice is not an error. */
    fun cancelRequest(extras: Bundle?, callingUid: Int): Bundle {
        val caller = callerResolver.resolve(callingUid, registeredClients())
            ?: return SessionContract.response(SessionContract.STATUS_UNAUTHORIZED, "Caller is not a registered client")
        val (protocolVersion, requestId) = readReference(extras)
            ?: return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, "protocol_version and request_id are needed")
        if (protocolVersion != SessionContract.PROTOCOL_VERSION) return outdated()
        return synchronized(lock) {
            expireStaleSessions()
            val record = sessions().firstOrNull { it.requestId == requestId && it.clientPackage == caller }
                ?: return SessionContract.response(SessionContract.STATUS_NOT_FOUND, "No session has this request")
            if (record.state.isActive) requestStop(record.sessionId, StopReason.HOST_CANCELLED)
            SessionContract.response(SessionContract.STATUS_OK)
        }
    }

    /** The `protocol_version` and `request_id` of a call, or `null` when either cannot be read. */
    private fun readReference(extras: Bundle?): Pair<Int, String>? {
        if (extras == null) return null
        val fields = RequestFields(extras)
        val reference = fields.int(KEY_PROTOCOL_VERSION) to fields.string(KEY_REQUEST_ID)
        return if (fields.unreadable.isNotEmpty()) null else reference
    }

    private fun outdated() = Bundle().apply {
        putString(SessionContract.KEY_STATUS, SessionContract.STATUS_OUTDATED)
        putString(SessionContract.KEY_DETAIL, "Devin accepts protocol version ${SessionContract.PROTOCOL_VERSION} only")
        putInt(SessionContract.KEY_MIN_PROTOCOL_VERSION, SessionContract.PROTOCOL_VERSION)
        putInt(SessionContract.KEY_MAX_PROTOCOL_VERSION, SessionContract.PROTOCOL_VERSION)
    }

    private fun registeredClients(): Set<String> =
        ClientContentProvider.getClientList(app).mapTo(HashSet()) { it.packageId }

    /**
     * The registered clients for a call that may come from Devin's main thread. Devin's screens
     * start a session there, and Devin's database refuses that thread: a local provider runs on
     * the thread that asks. So the short read of the client list is made on another thread, and
     * the main thread waits only for it.
     */
    private fun registeredClientsOffTheMainThread(): Set<String> {
        if (Looper.myLooper() != Looper.getMainLooper()) return registeredClients()
        val read = FutureTask<Set<String>> { registeredClients() }
        try {
            storeReader.execute(read)
            return read.get()
        } catch (exception: ExecutionException) {
            // The read failed as it would have on the calling thread.
            throw exception.cause ?: exception
        }
    }

    // --- Starts from Devin itself: its notification and its screen. ---

    /**
     * Starts a session from Devin itself for [clientPackage], the app the tester picked in
     * Devin. The app must be a registered client, because its logs are what a report is made
     * of. Returns `null` while another session is active, or when the app is no client.
     *
     * A request from a client app carries the app's own version. Here Devin reads the version of
     * the installed package instead. Which run of the app it is stays unknown.
     */
    fun startFromDevin(clientPackage: String): SessionRecord? = synchronized(lock) {
        expireStaleSessions()
        if (activeSession() != null || clientPackage !in registeredClientsOffTheMainThread()) return null
        val installed = installedVersionOf(clientPackage)
        val record = SessionRecord(
            sessionId = UUID.randomUUID().toString(),
            source = SessionSource.NOTIFICATION,
            clientPackage = clientPackage,
            requestedAtUtcMs = System.currentTimeMillis(),
            requestedAtElapsedMs = SystemClock.elapsedRealtime(),
            hostVersionName = installed?.versionName?.takeIf { it.isNotEmpty() },
            hostVersionCode = installed?.let { versionCodeOf(it) },
        )
        store.save(record)
        notifyChanged()
        record
    }

    private fun installedVersionOf(packageName: String): PackageInfo? = try {
        app.packageManager.getPackageInfo(packageName, 0)
    } catch (exception: android.content.pm.PackageManager.NameNotFoundException) {
        null
    }

    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()

    /**
     * The consent screen takes a request, or [sessionId] for a session Devin started. A request
     * can be taken once and only within its validity window, so a second launch of the consent
     * screen shows nothing. Returns `null` when there is nothing left to ask consent for.
     */
    fun takeForConsent(requestId: String?, sessionId: String?): SessionRecord? = synchronized(lock) {
        expireStaleSessions()
        // A request is found by its id only: an empty id must not match a session that has none.
        val wantedRequestId = requestId?.takeIf { it.isNotBlank() }
        val record = if (sessionId != null) store.load(sessionId) else if (wantedRequestId != null) sessions().firstOrNull { it.requestId == wantedRequestId } else null
        if (record == null || record.state != SessionState.PENDING_CONSENT || record.consentShownAtUtcMs != null) {
            return null
        }
        record.copy(consentShownAtUtcMs = System.currentTimeMillis()).also {
            store.save(it)
            notifyChanged()
        }
    }

    /** Android's capture prompt was approved. The caller then starts [RecordingService]. */
    fun onConsentGranted(sessionId: String): SessionRecord? = synchronized(lock) {
        val record = store.load(sessionId) ?: return null
        // The prompt was answered after the session ended (it expired, or was cancelled): nothing starts.
        if (record.state != SessionState.PENDING_CONSENT) return null
        val nanos = System.nanoTime()
        record.copy(
            state = SessionState.RECORDING,
            recordingStartedAtUtcMs = System.currentTimeMillis(),
            recordingStartedNanos = nanos,
        ).also {
            store.save(it)
            notifyChanged()
        }
    }

    /** Android's capture prompt was declined, or closed without an answer. */
    fun onConsentDenied(sessionId: String, declined: Boolean) = synchronized(lock) {
        val record = store.load(sessionId) ?: return
        if (record.state != SessionState.PENDING_CONSENT) return
        end(record, SessionState.CANCELLED, if (declined) StopReason.CONSENT_DENIED else StopReason.EXPIRED)
    }

    /** The recording could not start after consent was given. */
    fun onRecordingFailedToStart(sessionId: String, detail: String) = synchronized(lock) {
        val record = store.load(sessionId) ?: return
        if (!record.state.isActive) return
        end(record, SessionState.CANCELLED, StopReason.ERROR, detail)
    }

    // --- Stops: every path ends in closeVideo, or in a cancelled session without a frame. ---

    /**
     * Stops [sessionId], whatever its state. Asking again while it is already stopping changes
     * nothing, so the video is finalized once.
     */
    fun requestStop(sessionId: String, reason: StopReason, detail: String? = null) = synchronized(lock) {
        val record = store.load(sessionId) ?: return
        val now = System.currentTimeMillis()
        when (record.state) {
            SessionState.PENDING_CONSENT -> end(record, SessionState.CANCELLED, reason, detail)
            SessionState.RECORDING -> {
                val stopping = record.copy(
                    state = SessionState.FINALIZING,
                    stopRequestedAtUtcMs = now,
                    stopReason = reason,
                    detail = detail ?: record.detail,
                )
                store.save(stopping)
                notifyChanged()
                val activeRecorder = recorder
                if (activeRecorder?.sessionId == sessionId) {
                    // The recorder closes the file on its own thread and reports back.
                    activeRecorder.requestStop()
                } else {
                    // No recorder is running, so nothing will report: what was saved of the recording is all there is.
                    closeVideo(stopping, RecordingResult.savedProgress(stopping), null)
                }
            }
            // Already stopping, or already over.
            else -> Unit
        }
    }

    /** Called by the recorder on its own thread once the video file is closed. */
    fun onRecordingFinished(sessionId: String, result: RecordingResult, failure: String?) = synchronized(lock) {
        val record = store.load(sessionId) ?: return
        // `RECORDING` as well as `FINALIZING`: the recorder can also close the file by itself, after an error.
        if (!record.state.isActive) return
        closeVideo(record, result, failure)
    }

    /**
     * The video file is closed. This is the one path by which a recording becomes final: the
     * recorder reports into it, a stop without a recorder goes straight to it, and a session
     * found unfinished when Devin starts is closed through it as well.
     *
     * A file that Android cannot read is removed, since nothing can play it. With no frame
     * recorded the session is cancelled and nothing is kept. With frames recorded, the session
     * stays open as `FINALIZING` until its report is written and checked.
     */
    private fun closeVideo(record: SessionRecord, result: RecordingResult, failure: String?) {
        // A file is closed once. A second report about it, from a path that lost the race, changes nothing.
        if (record.isVideoClosed) return
        val videoFile = store.videoFile(record.sessionId)
        val writtenBytes = videoFile.takeIf { it.isFile }?.length() ?: 0L
        val readable = result.frameCount > 0 && writtenBytes > 0L && runCatching { videoValidator(videoFile) }
            .onFailure { Log.w(TAG, "The video file of session ${record.sessionId} could not be checked", it) }
            .getOrDefault(false)
        val closed = record.copy(
            frameCount = result.frameCount,
            firstFramePtsUs = result.firstFramePtsUs,
            firstFrameUtcMs = result.firstFrameUtcMs,
            lastFramePtsUs = result.lastFramePtsUs,
            lastFrameUtcMs = result.lastFrameUtcMs,
            captureStoppedAtUtcMs = result.captureStoppedAtUtcMs ?: record.captureStoppedAtUtcMs,
            captureStoppedNanos = result.captureStoppedNanos ?: record.captureStoppedNanos,
            videoSizeBytes = if (readable) writtenBytes else 0L,
            videoClosed = true,
        )
        val ended = when {
            failure != null -> closed.copy(stopReason = closed.stopReason ?: StopReason.ERROR, detail = failure)
            !readable && result.frameCount > 0 -> closed.copy(detail = UNREADABLE_VIDEO_DETAIL)
            else -> closed
        }
        if (!readable) store.deleteVideo(record.sessionId)
        if (ended.frameCount == 0) {
            // Nothing of the screen was recorded. There is no video, so there is no report to make either.
            store.save(ended.copy(state = SessionState.CANCELLED, detail = ended.detail ?: NO_FRAME_DETAIL))
        } else {
            // `FINALIZING` whatever the state was: the recorder can close the file by itself, after an error.
            store.save(ended.copy(state = SessionState.FINALIZING, stopReason = ended.stopReason ?: StopReason.ERROR))
            // The report waits for the lines that are still on their way to Devin.
            reportBuilder.buildLater(ended.sessionId, reportDelayMs)
            mainHandler.removeCallbacks(staleCheckRunnable)
            mainHandler.postDelayed(staleCheckRunnable, FINALIZING_TIMEOUT_MS + reportDelayMs)
        }
        notifyChanged()
    }

    /** The report of a session is written and checked: the session is complete. Called on the report thread. */
    private fun onReportBuilt(sessionId: String) {
        val record = completeSession(sessionId)
        notifyChanged()
        // The "report ready" notification is for a session that just became ready to share.
        val summary = reportBuilder.summary(sessionId)
        if (record != null && summary != null && notifications.areNotificationsEnabled()) notifications.showReport(record, summary)
    }

    /**
     * Ends a session as `READY` or `INCOMPLETE`, now that its report exists. `READY` means: the
     * tester stopped it, its video is playable, nothing went wrong, and its report was written.
     */
    private fun completeSession(sessionId: String): SessionRecord? = synchronized(lock) {
        val record = store.load(sessionId) ?: return null
        // A report built again for a session that is already over changes nothing but the report.
        // The session is still `FINALIZING`, or it ended without its report and has been built since.
        if (!record.waitsOnlyForReport || !record.isVideoClosed || reportBuilder.summary(sessionId) == null) return null
        val asIntended = record.stopReason == StopReason.USER && record.frameCount > 0 && record.videoSizeBytes > 0 && record.detail == null
        record.copy(state = if (asIntended) SessionState.READY else SessionState.INCOMPLETE, reportFailure = null).also {
            store.save(it)
            mainHandler.removeCallbacks(staleCheckRunnable)
        }
    }

    /** The report of a session could not be written. Called on the report thread. */
    private fun onReportFailed(sessionId: String, error: String) = synchronized(lock) {
        val record = store.load(sessionId) ?: return
        Log.e(TAG, "The report of session $sessionId could not be built: $error")
        if (!record.waitsOnlyForReport || !record.isVideoClosed) return
        // The video is kept. The session ends as incomplete and says why it has no report.
        // Everything the report needs stays with the video, so building it again is possible.
        store.save(record.copy(state = SessionState.INCOMPLETE, reportFailure = "The report could not be built: $error"))
        mainHandler.removeCallbacks(staleCheckRunnable)
        notifyChanged()
    }

    /**
     * Called when Devin starts. A session that was active when the previous process ended
     * cannot continue: recording never resumes by itself. Its file is checked like any other,
     * and the session ends as incomplete, or cancelled when it had no frame, so the tester sees
     * it and can remove it. A session whose video was closed but whose report never came gets
     * its report now.
     */
    fun recoverInterruptedSessions() = synchronized(lock) {
        sessions().forEach { record ->
            when {
                record.state == SessionState.PENDING_CONSENT ->
                    // Android's prompt is gone with the previous process, so no answer can come.
                    end(record, SessionState.CANCELLED, StopReason.EXPIRED, PROCESS_DEATH_DETAIL)
                record.state.isActive && !record.isVideoClosed ->
                    closeVideo(record.copy(stopReason = record.stopReason ?: StopReason.PROCESS_DEATH), RecordingResult.savedProgress(record), PROCESS_DEATH_DETAIL)
                record.state != SessionState.CANCELLED && record.isVideoClosed && reportBuilder.summary(record.sessionId) == null ->
                    // Its video is closed, so all that is missing is the report. The lines of the session arrived long ago, or never.
                    reportBuilder.buildLater(record.sessionId, 0)
            }
        }
        notifyChanged()
    }

    /**
     * Ends sessions that cannot move on by themselves, so that they never block the next one:
     * requests that were never answered, and sessions whose video or report did not complete in time.
     */
    private fun expireStaleSessions() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowUtc = System.currentTimeMillis()
        val liveRecorderSessionId = recorder?.sessionId
        sessions().forEach { record ->
            if (record.state == SessionState.PENDING_CONSENT) {
                val expired = if (record.consentShownAtUtcMs == null) {
                    // A shake request must reach the consent screen within its validity window.
                    val limit = if (record.source == SessionSource.SHAKE) SessionContract.REQUEST_VALIDITY_MS else UNCONSUMED_TIMEOUT_MS
                    nowElapsed - record.requestedAtElapsedMs > limit
                } else {
                    nowUtc - record.consentShownAtUtcMs > CONSENT_ANSWER_TIMEOUT_MS
                }
                if (expired) end(record, SessionState.CANCELLED, StopReason.EXPIRED)
            } else if (record.state == SessionState.FINALIZING && record.sessionId != liveRecorderSessionId) {
                val sinceUtcMs = record.captureStoppedAtUtcMs ?: record.stopRequestedAtUtcMs ?: record.requestedAtUtcMs
                if (nowUtc - sinceUtcMs <= FINALIZING_TIMEOUT_MS) return@forEach
                if (record.isVideoClosed) {
                    store.save(record.copy(state = SessionState.INCOMPLETE, reportFailure = REPORT_TIMEOUT_DETAIL))
                } else {
                    closeVideo(record, RecordingResult.savedProgress(record), RECORDER_TIMEOUT_DETAIL)
                }
                notifyChanged()
            }
        }
    }

    private fun end(record: SessionRecord, state: SessionState, reason: StopReason, detail: String? = null) {
        val ended = record.copy(state = state, stopReason = reason, stopRequestedAtUtcMs = record.stopRequestedAtUtcMs ?: System.currentTimeMillis(), detail = detail ?: record.detail)
        if (state == SessionState.CANCELLED) store.deleteVideo(record.sessionId)
        store.save(ended)
        notifyChanged()
    }

    // --- Reading and managing, for Devin's screens. ---

    fun sessions(): List<SessionRecord> = synchronized(lock) { store.loadAll() }

    fun session(sessionId: String): SessionRecord? = synchronized(lock) { store.load(sessionId) }

    /** The one session that is waiting for consent, recording or finalizing. */
    fun activeSession(): SessionRecord? = sessions().firstOrNull { it.state.isActive }

    /** Deletes a session and its files. An active session is not deleted: returns `false`. */
    fun delete(sessionId: String): Boolean = synchronized(lock) {
        if (sessions().any { it.sessionId == sessionId && it.state.isActive }) return false
        store.delete(sessionId)
        // The copies that were handed to other apps go too.
        reportBuilder.deleteSharedCopy(sessionId)
        app.tmpFileForCache(SHARED_VIDEO_PREFIX + sessionId + ".mp4").delete()
        notifications.cancelReport()
        notifyChanged()
        true
    }

    // --- The report, for Devin's screen. ---

    /** What the report of [sessionId] holds, or `null` when it has not been written. */
    fun reportSummary(sessionId: String): SessionReportSummary? = reportBuilder.summary(sessionId)

    /**
     * Builds the missing report of a session that ended without one, because its build failed or
     * it ended while an earlier Devin was installed. This is an explicit request from Devin's
     * screen: the report of a session is otherwise built once, after the capture stopped and
     * the late lines had time to arrive, and never before that. Returns at once.
     */
    fun buildReport(sessionId: String) {
        val record = session(sessionId) ?: return
        if (!record.state.isOver || !record.isVideoClosed || reportBuilder.summary(sessionId) != null) return
        reportBuilder.buildNow(sessionId)
    }

    /** One ZIP with the report and the video of [record], in Devin's cache folder. Call off the main thread. */
    fun sharePackage(record: SessionRecord): File = reportBuilder.zip(record)

    /** Shows, updates or removes Devin's "Record session" notification to match the settings. */
    fun updateStartNotification() {
        val clientId = appPref.sessionTestClientId
        if (appPref.sessionStartNotificationEnabled && clientId != null && !sessions().any { it.state.isActive }) {
            notifications.showStart(clientId)
        } else {
            notifications.cancelStart()
        }
    }

    // --- Used by RecordingService. ---

    /** The notification the recording service shows first, before it asks for the screen. */
    fun recordingNotification(record: SessionRecord) = notifications.buildRecording(record)

    /** Where the video of [sessionId] is written, in Devin's private storage. */
    fun videoFile(sessionId: String): File = store.videoFile(sessionId)

    fun onRecorderAttached(recorder: SessionRecorder) {
        this.recorder = recorder
    }

    fun onRecorderDetached(recorder: SessionRecorder) {
        if (this.recorder == recorder) this.recorder = null
    }

    fun onRecordingNotificationCancelled() = notifications.cancelRecording()

    /**
     * Saves the frame counters while recording, so a process death still leaves what was
     * measured. The first frame is saved at once: it opens the report window, and the requests
     * of the app that are in progress at that moment are noted next to it.
     */
    fun saveProgress(record: SessionRecord) = synchronized(lock) {
        val current = store.load(record.sessionId)
        if (current?.state != SessionState.RECORDING) return
        store.save(record)
        // The first frame opens the report window. The requests of the app that are open at that
        // moment are noted once, with it.
        if (record.firstFrameUtcMs != null && current.firstFrameUtcMs == null) reportBuilder.snapshotLater(record)
    }

    private fun notifyChanged() {
        mainHandler.removeCallbacks(notifyRunnable)
        mainHandler.post(notifyRunnable)
    }

    companion object {
        private const val TAG = "DevinSession"

        private const val SESSIONS_DIR = "sessions"

        /** Name of the copy of a session's video that Devin hands to a video player. */
        private const val SHARED_VIDEO_PREFIX = "session_"

        /** A request Devin started itself may wait this long before its consent screen opens. */
        private const val UNCONSUMED_TIMEOUT_MS = 10 * 60_000L

        /** The system capture prompt may stay open this long before the request is given up. */
        private const val CONSENT_ANSWER_TIMEOUT_MS = 5 * 60_000L

        /** How long a session may stay in `FINALIZING` after its capture stopped before it is ended as incomplete. */
        private const val FINALIZING_TIMEOUT_MS = 60_000L

        private const val PROCESS_DEATH_DETAIL = "Devin was stopped before the session ended."

        private const val NO_FRAME_DETAIL = "No frame was recorded"

        private const val UNREADABLE_VIDEO_DETAIL = "The video file could not be read, so it was removed. The report covers the log lines of the recording."

        private const val REPORT_TIMEOUT_DETAIL = "The report was not completed in time."
        private const val RECORDER_TIMEOUT_DETAIL = "The recorder stopped before the video file was closed."

        @Volatile
        private var instance: SessionController? = null

        fun get(app: Application): SessionController = instance ?: synchronized(this) {
            instance ?: SessionController(app).also { instance = it }
        }
    }
}
