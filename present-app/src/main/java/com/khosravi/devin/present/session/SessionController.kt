package com.khosravi.devin.present.session

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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

/** What the recorder measured, handed to the controller when the video file is closed. */
data class RecordingResult(
    val frameCount: Int,
    val firstFramePtsUs: Long?,
    val lastFramePtsUs: Long?,
    val firstFrameUtcMs: Long?,
    val lastFrameUtcMs: Long?,
)

/** The recorder of the active session. [requestStop] returns at once; the file closes later. */
interface SessionRecorder {
    val sessionId: String
    fun requestStop()
}

/**
 * The one place that decides what happens to a session. Every start (a verified request from a
 * client app, or Devin's own notification and screen) and every stop (the notification action,
 * Devin's screen, the system, the client's cancel) pass through here, and only one session is
 * active at a time.
 *
 * The methods are synchronized and only read or write small files, so the provider, the
 * recording service and the screens can call them from any thread.
 */
class SessionController internal constructor(
    private val app: Application,
    /** Decides which app is calling. Devin's own reads the package manager; a test passes a stand-in. */
    private val callerResolver: SessionCallerResolver = SessionCallerResolver(app, AppPref(app)),
) {

    private val store = SessionStore(app.filesDir.resolve(SESSIONS_DIR))
    private val appPref = AppPref(app)
    private val notifications = SessionNotifications(app)
    private val reportBuilder = SessionReportBuilder(app, store, ::onReportBuilt)
    private val mainHandler = Handler(Looper.getMainLooper())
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

    interface Listener {
        /** Called on the main thread after a session was added, changed or removed. */
        fun onSessionsChanged()
    }

    fun addListener(listener: Listener) = synchronized(lock) { listeners.add(listener) }

    fun removeListener(listener: Listener) = synchronized(lock) { listeners.remove(listener) }

    // --- The SDK contract. Called from SessionProvider with the caller's UID. ---

    /** `startSession`: a client app asks for a session. */
    fun startFromRequest(extras: Bundle?, callingUid: Int): Bundle {
        // The caller is approved before its request is read, so an unknown app learns nothing
        // about its request but that the app is not approved.
        val caller = callerResolver.resolve(callingUid, registeredClients())
            ?: return SessionContract.response(SessionContract.STATUS_UNAUTHORIZED, "Caller is not an approved client")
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
            expireStaleRequests()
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
            ?: return SessionContract.response(SessionContract.STATUS_UNAUTHORIZED, "Caller is not an approved client")
        val (protocolVersion, requestId) = readReference(extras)
            ?: return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, "protocol_version and request_id are needed")
        if (protocolVersion != SessionContract.PROTOCOL_VERSION) return outdated()
        return synchronized(lock) {
            expireStaleRequests()
            // Another app's request gets the same answer as an unknown one.
            val record = sessions().firstOrNull { it.requestId == requestId && it.clientPackage == caller }
                ?: return SessionContract.response(SessionContract.STATUS_NOT_FOUND, "No session has this request")
            SessionContract.sessionResponse(record.sessionId, record.state)
        }
    }

    /** `cancelSession`: the client app gives its request back. Asking twice is not an error. */
    fun cancelRequest(extras: Bundle?, callingUid: Int): Bundle {
        val caller = callerResolver.resolve(callingUid, registeredClients())
            ?: return SessionContract.response(SessionContract.STATUS_UNAUTHORIZED, "Caller is not an approved client")
        val (protocolVersion, requestId) = readReference(extras)
            ?: return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, "protocol_version and request_id are needed")
        if (protocolVersion != SessionContract.PROTOCOL_VERSION) return outdated()
        return synchronized(lock) {
            expireStaleRequests()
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

    // --- Starts from Devin itself: its notification and its screen. ---

    /** Creates a session for [clientPackage], or returns `null` while another session is active. */
    fun startFromDevin(clientPackage: String): SessionRecord? = synchronized(lock) {
        expireStaleRequests()
        if (activeSession() != null) return null
        val record = SessionRecord(
            sessionId = UUID.randomUUID().toString(),
            source = SessionSource.NOTIFICATION,
            clientPackage = clientPackage,
            requestedAtUtcMs = System.currentTimeMillis(),
            requestedAtElapsedMs = SystemClock.elapsedRealtime(),
        )
        store.save(record)
        notifyChanged()
        record
    }

    /**
     * The consent screen takes a request, or [sessionId] for a session Devin started. A request
     * can be taken once and only within its validity window, so a second launch of the consent
     * screen shows nothing. Returns `null` when there is nothing left to ask consent for.
     */
    fun takeForConsent(requestId: String?, sessionId: String?): SessionRecord? = synchronized(lock) {
        expireStaleRequests()
        val record = if (sessionId != null) store.load(sessionId)
        else sessions().firstOrNull { it.requestId == requestId }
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

    // --- Stops: every path ends here. ---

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
                    activeRecorder.requestStop()
                } else {
                    // No recorder is running, so nothing will finalize the file.
                    finishRecording(stopping, RecordingResult(record.frameCount, record.firstFramePtsUs, record.lastFramePtsUs, record.firstFrameUtcMs, record.lastFrameUtcMs), null)
                }
            }
            // Already stopping, or already over.
            else -> Unit
        }
    }

    /** Called by the recorder on its own thread once the video file is closed. */
    fun onRecordingFinished(sessionId: String, result: RecordingResult, failure: String?) = synchronized(lock) {
        val record = store.load(sessionId) ?: return
        if (!record.state.isActive) return
        finishRecording(record.copy(frameCount = result.frameCount, firstFramePtsUs = result.firstFramePtsUs, lastFramePtsUs = result.lastFramePtsUs, firstFrameUtcMs = result.firstFrameUtcMs, lastFrameUtcMs = result.lastFrameUtcMs), result, failure)
    }

    private fun finishRecording(record: SessionRecord, result: RecordingResult, failure: String?) {
        val videoSize = store.videoSizeBytes(record.sessionId)
        val recorded = record.copy(
            frameCount = result.frameCount,
            firstFramePtsUs = result.firstFramePtsUs,
            lastFramePtsUs = result.lastFramePtsUs,
            firstFrameUtcMs = result.firstFrameUtcMs,
            lastFrameUtcMs = result.lastFrameUtcMs,
            videoSizeBytes = videoSize,
        )
        val final = when {
            failure != null -> recorded.copy(
                state = if (result.frameCount > 0) SessionState.INCOMPLETE else SessionState.CANCELLED,
                stopReason = StopReason.ERROR,
                detail = failure,
            )
            // An immediate stop, or a stop before the screen produced anything.
            result.frameCount == 0 || videoSize == 0L -> recorded.copy(state = SessionState.CANCELLED, detail = "No frame was recorded")
            record.stopReason == StopReason.USER -> recorded.copy(state = SessionState.READY)
            // Stopped for another reason: the video is valid, but the session did not end as the tester intended.
            else -> recorded.copy(state = SessionState.INCOMPLETE)
        }
        if (final.state == SessionState.CANCELLED) store.deleteVideo(final.sessionId)
        store.save(final)
        notifyChanged()
        // The report waits for the lines that are still on their way to Devin.
        if (final.state == SessionState.READY || final.state == SessionState.INCOMPLETE) {
            reportBuilder.buildLater(final.sessionId, SessionReportBuilder.LATE_GRACE_MS)
        }
    }

    /** The report of [record] is written: Devin's screen shows it and the notification leads to it. */
    private fun onReportBuilt(record: SessionRecord) {
        val summary = reportBuilder.summary(record.sessionId)
        if (summary != null && notifications.areNotificationsEnabled()) notifications.showReport(record, summary)
        notifyChanged()
    }

    /**
     * Called when Devin starts. A session that was active when the previous process ended can
     * not continue: recording never resumes by itself. It is kept as incomplete, or cancelled
     * when it had no frame, so the tester sees it and can remove it.
     */
    fun recoverInterruptedSessions() = synchronized(lock) {
        sessions().filter { it.state.isActive }.forEach { record ->
            val videoSize = store.videoSizeBytes(record.sessionId)
            val recorded = record.copy(videoSizeBytes = videoSize)
            if (record.state == SessionState.RECORDING && record.frameCount > 0 && videoSize > 0) {
                store.save(recorded.copy(state = SessionState.INCOMPLETE, stopReason = StopReason.PROCESS_DEATH, detail = PROCESS_DEATH_DETAIL))
                // The report is built now: the lines of that run have arrived long ago, or never.
                reportBuilder.buildLater(record.sessionId, 0)
            } else {
                store.deleteVideo(record.sessionId)
                store.save(recorded.copy(state = SessionState.CANCELLED, stopReason = StopReason.PROCESS_DEATH, detail = PROCESS_DEATH_DETAIL))
            }
        }
        // Devin is starting: bring back the "Record session" notification the tester asked for.
        notifyChanged()
    }

    /** Ends requests that were never answered, so they do not block the next session. */
    private fun expireStaleRequests() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowUtc = System.currentTimeMillis()
        sessions().filter { it.state == SessionState.PENDING_CONSENT }.forEach { record ->
            val expired = if (record.consentShownAtUtcMs == null) {
                // A shake request must reach the consent screen within its validity window.
                val limit = if (record.source == SessionSource.SHAKE) SessionContract.REQUEST_VALIDITY_MS else UNCONSUMED_TIMEOUT_MS
                nowElapsed - record.requestedAtElapsedMs > limit
            } else {
                nowUtc - record.consentShownAtUtcMs > CONSENT_ANSWER_TIMEOUT_MS
            }
            if (expired) end(record, SessionState.CANCELLED, StopReason.EXPIRED)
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

    /** What the report of [sessionId] holds, or `null` when it has not been built. */
    fun reportSummary(sessionId: String): SessionReportSummary? = reportBuilder.summary(sessionId)

    /**
     * Builds the report of an ended session that has none, for example one that ended while an
     * earlier Devin version was installed. Call off the main thread.
     */
    fun buildReport(sessionId: String) {
        val record = store.load(sessionId) ?: return
        if (!record.state.isOver || record.state == SessionState.CANCELLED || reportBuilder.summary(sessionId) != null) return
        reportBuilder.build(record)
        onReportBuilt(record)
    }

    /** One ZIP with the report and the video of [record], in Devin's cache folder. Call off the main thread. */
    fun sharePackage(record: SessionRecord): File = reportBuilder.zip(record)

    /** Whether [packageName] may start sessions: its signing certificate is approved, or it is Devin's own. */
    fun isCallerApproved(packageName: String): Boolean = callerResolver.isApproved(packageName)

    fun certificateDigestOf(packageName: String): String? = callerResolver.certificateDigestOf(packageName)

    fun setCallerApproved(packageName: String, approved: Boolean) {
        val digest = callerResolver.certificateDigestOf(packageName) ?: return
        appPref.setSessionCallerApproved(packageName, digest, approved)
        notifyChanged()
    }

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

    /** Saves the frame counters while recording, so a process death still leaves what was measured. */
    fun saveProgress(record: SessionRecord) = synchronized(lock) {
        if (store.load(record.sessionId)?.state == SessionState.RECORDING) store.save(record)
    }

    private fun notifyChanged() {
        mainHandler.removeCallbacks(notifyRunnable)
        mainHandler.post(notifyRunnable)
    }

    companion object {
        private const val SESSIONS_DIR = "sessions"

        /** Name of the copy of a session's video that Devin hands to a video player. */
        private const val SHARED_VIDEO_PREFIX = "session_"

        /** A request Devin started itself may wait this long before its consent screen opens. */
        private const val UNCONSUMED_TIMEOUT_MS = 10 * 60_000L

        /** The system capture prompt may stay open this long before the request is given up. */
        private const val CONSENT_ANSWER_TIMEOUT_MS = 5 * 60_000L

        private const val PROCESS_DEATH_DETAIL = "Devin was stopped before the session ended. The video may not play."

        @Volatile
        private var instance: SessionController? = null

        fun get(app: Application): SessionController = instance ?: synchronized(this) {
            instance ?: SessionController(app).also { instance = it }
        }
    }
}
