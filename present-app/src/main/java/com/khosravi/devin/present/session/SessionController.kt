package com.khosravi.devin.present.session

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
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
import com.khosravi.devin.present.session.SessionContract.META_HOST_BUILD_LABEL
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
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
 * [firstFrameUtcMs] is the wall clock at the moment the encoder gave the first frame out. It is a
 * little after the frame was presented, which is when the video starts; the report window opens
 * at the presentation, see [SessionRecord.firstFramePresentedUtcMs]. [captureStoppedAtUtcMs] is
 * E, the moment the screen capture stopped; it is `null` when the capture never stopped in the
 * process that recorded, which happens when Devin's process ends first.
 */
data class RecordingResult(
    val frameCount: Int,
    val firstFramePtsUs: Long?,
    val lastFramePtsUs: Long?,
    val firstFrameUtcMs: Long?,
    val lastFrameUtcMs: Long?,
    val captureStoppedAtUtcMs: Long?,
    val captureStoppedNanos: Long?,
    val encoderLag: EncoderLag? = null,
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
            encoderLag = record.encoderLag,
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
    /** How long to wait before saving again what the store could not take. */
    private val unsavedRetryMs: Long = UNSAVED_RETRY_MS,
    /** Keeps the session records. Devin's own writes them next to the videos; a test passes one that can refuse a write. */
    private val store: SessionStore = SessionStore(app.filesDir.resolve(SESSIONS_DIR)),
    /** The apps allowed to ask for a session. Devin's own reads its client list; a test decides without a store. */
    private val registeredClients: () -> Set<String> = { ClientContentProvider.getClientList(app).mapTo(HashSet()) { it.packageId } },
    /** Bounded fallback timeout when a caller invokes [startFromDevin] on the main thread. */
    private val clientReadTimeoutMs: Long = MAIN_THREAD_CLIENT_READ_TIMEOUT_MS,
) {

    private val appPref = AppPref(app)
    private val notifications = SessionNotifications(app)
    private val reportBuilder = SessionReportBuilder(
        app,
        store,
        ::onReportBuilt,
        ::onReportFailed,
        reportLogSource ?: StoreLogSource(app),
        videoValidator,
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val storeReader = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DevinSessionStoreRead").apply { isDaemon = true }
    }
    /** Checks and closes video files that no recorder reports on, off the thread that asked for it, and saves again what the store refused. */
    private val fileExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "DevinSessionFiles").apply { isDaemon = true }
    }

    /** A stop that was asked for while the store could not be written, by session. */
    private val unsavedStops = HashMap<String, UnsavedStop>()

    /** An end of a video that the recorder reported while the store could not be written, by session. */
    private val unsavedCloses = HashMap<String, UnsavedClose>()

    /** Sessions whose complete artifact set is valid on disk, waiting only for their terminal record write to succeed. */
    private val unsavedCompletions = HashSet<String>()

    /** Terminal INCOMPLETE or CANCELLED records that could not be persisted yet due to storage errors. */
    private val unsavedTerminalOverlays = HashMap<String, SessionRecord>()

    /** Monotonic timestamp when a session entered report finalization, immune to wall-clock adjustments. */
    private val finalizingSinceElapsedMs = HashMap<String, Long>()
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
            try {
                store.save(record)
            } catch (exception: Exception) {
                // The store could not be written, as when its storage is full. The client is told
                // that its request was not taken, so that it does not wait for a session.
                Log.e(TAG, "Session request ${request.requestId} could not be saved, so it was not accepted", exception)
                return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, "Devin could not store the session: ${exception.message}")
            }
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

    /**
     * The registered clients for a call that may come from Devin's main thread. Devin's screens
     * start a session there, and Devin's database refuses that thread: a local provider runs on
     * the thread that asks. So the short read of the client list is made on another thread, and
     * the main thread waits only for it.
     */
    private fun registeredClientsOffTheMainThread(): Set<String>? {
        if (Looper.myLooper() != Looper.getMainLooper()) return registeredClients()
        val read = FutureTask<Set<String>> { registeredClients() }
        return try {
            storeReader.execute(read)
            read.get(clientReadTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (exception: TimeoutException) {
            read.cancel(true)
            Log.w(TAG, "Reading the client list timed out after $clientReadTimeoutMs ms on the main thread", exception)
            null
        } catch (exception: InterruptedException) {
            read.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (exception: ExecutionException) {
            // The read failed as it would have on the calling thread.
            throw exception.cause ?: exception
        }
    }

    // --- Starts from Devin itself: its notification and its screen. ---

    internal sealed interface StartConsentResult {
        class Taken(val record: SessionRecord) : StartConsentResult
        object AlreadyActiveOrNotClient : StartConsentResult
        object Unavailable : StartConsentResult
    }

    /**
     * Starts and claims a session from Devin's start screen off the main thread, posting the
     * outcome back to the main looper so UI startup never blocks on provider or storage I/O.
     */
    internal fun startAndTakeFromDevinAsync(clientPackage: String, onResult: (StartConsentResult) -> Unit) {
        storeReader.execute {
            val outcome = try {
                val created = startFromDevin(clientPackage)
                if (created == null) {
                    StartConsentResult.AlreadyActiveOrNotClient
                } else {
                    val taken = takeForConsent(requestId = null, sessionId = created.sessionId)
                    if (taken != null) StartConsentResult.Taken(taken) else StartConsentResult.Unavailable
                }
            } catch (exception: Exception) {
                Log.e(TAG, "A session for $clientPackage could not be started asynchronously", exception)
                StartConsentResult.Unavailable
            }
            mainHandler.post { onResult(outcome) }
        }
    }

    /**
     * Starts a session from Devin itself for [clientPackage], the app the tester picked in
     * Devin. The app must be a registered client, because its logs are what a report is made
     * of. Returns `null` while another session is active, or when the app is no client.
     *
     * A request from a client app carries the app's own version and build label. Here Devin reads
     * the version of the installed package, and the build label it declares in its manifest. Which
     * run of the app it is stays unknown, and a build that declares no label has an unknown one.
     */
    fun startFromDevin(clientPackage: String): SessionRecord? {
        // Both the client list and package metadata are read before the controller's lock is taken.
        val clients = registeredClientsOffTheMainThread() ?: return null
        if (clientPackage !in clients) return null
        val installed = installedVersionOf(clientPackage)
        val buildLabel = installedBuildLabelOf(clientPackage)
        return synchronized(lock) {
            expireStaleSessions()
            if (activeSession() != null) return null
            val record = SessionRecord(
                sessionId = UUID.randomUUID().toString(),
                source = SessionSource.NOTIFICATION,
                clientPackage = clientPackage,
                requestedAtUtcMs = System.currentTimeMillis(),
                requestedAtElapsedMs = SystemClock.elapsedRealtime(),
                hostVersionName = installed?.versionName?.takeIf { it.isNotEmpty() },
                hostVersionCode = installed?.let { versionCodeOf(it) },
                hostBuildLabel = buildLabel,
            )
            try {
                store.save(record)
            } catch (exception: Exception) {
                // The store could not be written, as when its storage is full. No session was started,
                // and nothing is left for a later start to trip over.
                Log.e(TAG, "A session for $clientPackage could not be saved, so it was not started", exception)
                return null
            }
            notifyChanged()
            record
        }
    }

    private fun installedVersionOf(packageName: String): PackageInfo? = try {
        app.packageManager.getPackageInfo(packageName, 0)
    } catch (exception: android.content.pm.PackageManager.NameNotFoundException) {
        null
    }

    /**
     * The build label the installed app declares in its manifest, read from the package that is
     * installed now: two builds of the app with the same id are told apart by it. `null` when the
     * app is not installed, declares no label, as an older build does not, or declares one of
     * another type.
     */
    private fun installedBuildLabelOf(packageName: String): String? = try {
        app.packageManager
            .getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            .metaData
            ?.getString(META_HOST_BUILD_LABEL)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    } catch (exception: Exception) {
        // android.content.pm.PackageManager.NameNotFoundException, or a label that is not text.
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
        val record = if (sessionId != null) effectiveRecordLocked(sessionId) else if (wantedRequestId != null) loadAllEffectiveLocked().firstOrNull { it.requestId == wantedRequestId } else null
        if (record == null || record.state != SessionState.PENDING_CONSENT || record.consentShownAtUtcMs != null) {
            return null
        }
        record.copy(consentShownAtUtcMs = System.currentTimeMillis()).also {
            try {
                store.save(it)
            } catch (exception: Exception) {
                Log.e(TAG, "Consent timestamp of session ${it.sessionId} could not be saved", exception)
                return null
            }
            notifyChanged()
        }
    }

    /** Android's capture prompt was approved. The caller then starts [RecordingService]. */
    fun onConsentGranted(sessionId: String): SessionRecord? = synchronized(lock) {
        val record = effectiveRecordLocked(sessionId) ?: return null
        // The prompt was answered after the session ended (it expired, or was cancelled): nothing starts.
        if (record.state != SessionState.PENDING_CONSENT) return null
        val nanos = System.nanoTime()
        record.copy(
            state = SessionState.RECORDING,
            recordingStartedAtUtcMs = System.currentTimeMillis(),
            recordingStartedNanos = nanos,
        ).also {
            try {
                store.save(it)
            } catch (exception: Exception) {
                Log.e(TAG, "Recording start of session $sessionId could not be saved", exception)
                return null
            }
            notifyChanged()
        }
    }

    /** Android's capture prompt was declined, or closed without an answer. */
    fun onConsentDenied(sessionId: String, declined: Boolean) = synchronized(lock) {
        val record = effectiveRecordLocked(sessionId) ?: return
        if (record.state != SessionState.PENDING_CONSENT) return
        end(record, SessionState.CANCELLED, if (declined) StopReason.CONSENT_DENIED else StopReason.EXPIRED)
    }

    /** The recording could not start after consent was given. */
    fun onRecordingFailedToStart(sessionId: String, detail: String) = synchronized(lock) {
        val record = effectiveRecordLocked(sessionId) ?: return
        if (!record.state.isActive) return
        end(record, SessionState.CANCELLED, StopReason.ERROR, detail)
    }

    // --- Stops: every path ends in closeVideo, or in a cancelled session without a frame. ---

    /**
     * Stops [sessionId], whatever its state. Asking again while it is already stopping changes
     * nothing, so the video is finalized once.
     */
    fun requestStop(sessionId: String, reason: StopReason, detail: String? = null) = synchronized(lock) {
        val record = effectiveRecordLocked(sessionId) ?: return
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
                try {
                    store.save(stopping)
                } catch (exception: Exception) {
                    // The store could not be written, as when its storage is full. The screen stops
                    // being captured whatever happens to the store: the stop is saved when it can be.
                    Log.e(TAG, "The stop of session $sessionId could not be saved. It is saved when the store takes writes again.", exception)
                    unsavedStops[sessionId] = UnsavedStop(now, reason, detail ?: record.detail)
                    scheduleUnsavedRetry()
                }
                notifyChanged()
                val activeRecorder = recorder
                if (activeRecorder?.sessionId == sessionId) {
                    // The recorder closes the file on its own thread and reports back.
                    activeRecorder.requestStop()
                } else {
                    // No recorder is running, so nothing will report: what was saved of the recording is all there is.
                    // The file is checked and closed off this thread, which may be Devin's main thread.
                    closeFromSaved(sessionId, failure = null, reasonIfNeverStopped = reason)
                }
            }
            // Already stopping, or already over.
            else -> Unit
        }
    }

    /**
     * Called by the recorder on its own thread once the video file is closed.
     *
     * The file is checked without the controller's lock, so that a stop, or one of Devin's
     * screens, is not kept waiting while storage is slow.
     */
    fun onRecordingFinished(sessionId: String, result: RecordingResult, failure: String?) =
        finishVideo(sessionId, result, failure, reasonIfNeverStopped = StopReason.ERROR)

    /**
     * Checks the closed video file of [sessionId] and ends the recording with what [result]
     * says. A recording that was never stopped, and whose recorder did not report as intended,
     * gets [reasonIfNeverStopped].
     */
    private fun finishVideo(sessionId: String, result: RecordingResult, failure: String?, reasonIfNeverStopped: StopReason) {
        // `RECORDING` as well as `FINALIZING`: the recorder can also close the file by itself, after an error.
        if (synchronized(lock) { effectiveRecordLocked(sessionId)?.state?.isActive } != true) return
        val readability = readabilityOf(sessionId, result)
        synchronized(lock) {
            // The session may have changed while its file was checked. A stop that could not be
            // saved is applied now, so that the session ends with the reason the tester asked for.
            val record = store.load(sessionId)?.takeIf { it.state.isActive }?.let(::withUnsavedStop) ?: return
            try {
                closeVideo(record, result, failure, reasonIfNeverStopped, readability)
                unsavedStops.remove(sessionId)
                unsavedCloses.remove(sessionId)
            } catch (exception: Exception) {
                // The store could not be written, as when its storage is full. The session stays
                // open, as unfinished, and its end is saved when the store takes writes again.
                Log.e(TAG, "The end of session $sessionId could not be saved. It is saved when the store takes writes again.", exception)
                val nowElapsed = SystemClock.elapsedRealtime()
                finalizingSinceElapsedMs.putIfAbsent(sessionId, nowElapsed)
                unsavedCloses[sessionId] = UnsavedClose(result, failure, reasonIfNeverStopped, readability, System.currentTimeMillis(), nowElapsed)
                armStaleCheck()
                scheduleUnsavedRetry()
            }
        }
    }

    /** A stop that was asked for but not saved: when, why, and what is known of it. */
    private class UnsavedStop(val stopRequestedAtUtcMs: Long, val reason: StopReason, val detail: String?)

    /** An end of a video that the recorder reported, kept until it can be saved. */
    private class UnsavedClose(
        val result: RecordingResult,
        val failure: String?,
        val reasonIfNeverStopped: StopReason,
        val readability: VideoReadability,
        val closedAtUtcMs: Long,
        val closedAtElapsedMs: Long,
    )

    /** A recording with the stop that could not be saved for it applied, or the recording itself when there is none. */
    private fun withUnsavedStop(record: SessionRecord): SessionRecord {
        val stop = unsavedStops[record.sessionId] ?: return record
        if (record.state != SessionState.RECORDING) return record
        return record.copy(state = SessionState.FINALIZING, stopRequestedAtUtcMs = stop.stopRequestedAtUtcMs, stopReason = stop.reason, detail = stop.detail)
    }

    /** Saves again what the store could not take, until it takes writes. Runs off the main thread. */
    private fun retryUnsaved() {
        val pendingCompletions = synchronized(lock) {
            unsavedStops.entries.toList().forEach { (sessionId, _) ->
                try {
                    // Only a session that is still recording gets the stop: one that moved on saved it another way.
                    val record = store.load(sessionId)?.takeIf { it.state == SessionState.RECORDING }
                    if (record != null) store.save(withUnsavedStop(record))
                    unsavedStops.remove(sessionId)
                } catch (exception: Exception) {
                    Log.w(TAG, "The stop of session $sessionId could still not be saved", exception)
                }
            }
            unsavedCloses.entries.toList().forEach { (sessionId, close) ->
                try {
                    val record = store.load(sessionId)?.takeIf { it.state.isActive && !it.isVideoClosed }?.let(::withUnsavedStop)
                    if (record != null) closeVideo(record, close.result, close.failure, close.reasonIfNeverStopped, close.readability)
                    unsavedCloses.remove(sessionId)
                    unsavedStops.remove(sessionId)
                    unsavedTerminalOverlays.remove(sessionId)
                } catch (exception: Exception) {
                    Log.w(TAG, "The end of session $sessionId could still not be saved", exception)
                }
            }
            unsavedCompletions.toList()
        }

        // Complete sessions whose report/companions are already valid on disk, validating outside the controller lock.
        pendingCompletions.forEach { sessionId ->
            completeSession(sessionId)
        }

        val needsMoreRetries = synchronized(lock) {
            unsavedTerminalOverlays.entries.toList().forEach { (sessionId, overlay) ->
                if (sessionId in unsavedCompletions) return@forEach
                try {
                    store.save(overlay)
                    unsavedTerminalOverlays.remove(sessionId)
                } catch (exception: Exception) {
                    Log.w(TAG, "The terminal state of session $sessionId could still not be saved", exception)
                }
            }
            unsavedStops.isNotEmpty() || unsavedCloses.isNotEmpty() || unsavedCompletions.isNotEmpty() || unsavedTerminalOverlays.isNotEmpty()
        }
        if (needsMoreRetries) scheduleUnsavedRetry()
    }

    private fun scheduleUnsavedRetry() {
        fileExecutor.schedule(
            {
                retryUnsaved()
                notifyChanged()
            },
            unsavedRetryMs,
            TimeUnit.MILLISECONDS,
        )
    }

    /**
     * Closes the video of a session that no recorder will report on, from what was saved of the
     * recording. [failure] is what kept the recorder from reporting, or `null` when the tester
     * stopped a session whose recorder was already gone; a recording that was never stopped then
     * ends with [reasonIfNeverStopped]. Returns at once; the file is closed on another thread.
     */
    private fun closeFromSaved(sessionId: String, failure: String?, reasonIfNeverStopped: StopReason = StopReason.ERROR) = fileExecutor.execute {
        val record = synchronized(lock) { store.load(sessionId)?.takeIf { it.state.isActive && !it.isVideoClosed } } ?: return@execute
        finishVideo(sessionId, RecordingResult.savedProgress(record), failure, reasonIfNeverStopped)
    }

    /** What the checker found when it looked at a closed video file. */
    private class VideoReadability(val writtenBytes: Long, val readable: Boolean)

    /**
     * Whether the closed video file of [sessionId] can be offered to the tester: it holds frames,
     * has bytes, and Android can read it. Reads the file, so it runs without the lock and off the
     * main thread.
     */
    private fun readabilityOf(sessionId: String, result: RecordingResult): VideoReadability {
        val videoFile = store.videoFile(sessionId)
        val writtenBytes = videoFile.takeIf { it.isFile }?.length() ?: 0L
        val readable = result.frameCount > 0 && writtenBytes > 0L && runCatching { videoValidator(videoFile) }
            .onFailure { Log.w(TAG, "The video file of session $sessionId could not be checked", it) }
            .getOrDefault(false)
        return VideoReadability(writtenBytes, readable)
    }

    /**
     * The video file is closed. This is the one path by which a recording becomes final: the
     * recorder reports into it, a stop without a recorder goes straight to it, and a session
     * found unfinished when Devin starts is closed through it as well.
     *
     * A file that Android cannot read is removed, since nothing can play it. With no frame
     * recorded the session is cancelled and nothing is kept. With frames recorded, the session
     * stays open as `FINALIZING` until its report is written and checked.
     *
     * [readability] is what [readabilityOf] found when it looked at the file, before the lock was
     * taken: nothing here reads the video.
     */
    private fun closeVideo(record: SessionRecord, result: RecordingResult, failure: String?, reasonIfNeverStopped: StopReason, readability: VideoReadability) {
        // A file is closed once. A second report about it, from a path that lost the race, changes nothing.
        if (record.isVideoClosed) return
        val videoFile = store.videoFile(record.sessionId)
        val readable = readability.readable
        val closed = record.copy(
            frameCount = result.frameCount,
            firstFramePtsUs = result.firstFramePtsUs,
            firstFrameUtcMs = result.firstFrameUtcMs,
            lastFramePtsUs = result.lastFramePtsUs,
            lastFrameUtcMs = result.lastFrameUtcMs,
            captureStoppedAtUtcMs = result.captureStoppedAtUtcMs ?: record.captureStoppedAtUtcMs,
            captureStoppedNanos = result.captureStoppedNanos ?: record.captureStoppedNanos,
            encoderLag = result.encoderLag ?: record.encoderLag,
            videoSizeBytes = if (readable) readability.writtenBytes else 0L,
            videoClosed = true,
        )
        val ended = when {
            failure != null -> closed.copy(stopReason = closed.stopReason ?: reasonIfNeverStopped, detail = failure)
            !readable && result.frameCount > 0 -> closed.copy(detail = UNREADABLE_VIDEO_DETAIL)
            else -> closed
        }
        if (!readable) store.deleteVideo(record.sessionId)
        if (ended.frameCount == 0) {
            // Nothing of the screen was recorded. There is no video, so there is no report to make either.
            finalizingSinceElapsedMs.remove(ended.sessionId)
            store.save(ended.copy(state = SessionState.CANCELLED, detail = ended.detail ?: NO_FRAME_DETAIL))
        } else {
            // `FINALIZING` whatever the state was: the recorder can close the file by itself, after an error.
            finalizingSinceElapsedMs.putIfAbsent(ended.sessionId, SystemClock.elapsedRealtime())
            store.save(ended.copy(state = SessionState.FINALIZING, stopReason = ended.stopReason ?: reasonIfNeverStopped))
            // The report waits for the lines that are still on their way to Devin.
            reportBuilder.buildLater(ended.sessionId, reportDelayMs)
            armStaleCheck()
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
     * Ends a session as `READY` or `INCOMPLETE`, now that a complete artifact set describes it.
     * `READY` is published only when the report, companion HAR and playable video are all valid
     * AND the terminal record has been durably saved.
     *
     * File and companion validation runs outside [lock] so slow storage never blocks other calls;
     * state is rechecked under [lock] before committing.
     */
    private fun completeSession(sessionId: String): SessionRecord? {
        val candidate = synchronized(lock) {
            val disk = store.load(sessionId)?.let(::withUnsavedStop) ?: return null
            if ((!disk.waitsOnlyForReport && sessionId !in unsavedCompletions) || !disk.isVideoClosed) return null
            disk
        }
        val expectedEnded = candidate.asEnded()
        if (!reportBuilder.hasValidArtifacts(candidate, expectedState = expectedEnded.state)) return null
        return synchronized(lock) {
            val currentDisk = store.load(sessionId)?.let(::withUnsavedStop) ?: return null
            if ((!currentDisk.waitsOnlyForReport && sessionId !in unsavedCompletions) || !currentDisk.isVideoClosed) return null
            val ended = currentDisk.asEnded()
            if (ended != expectedEnded) return null
            try {
                store.save(ended)
                unsavedCompletions.remove(sessionId)
                unsavedTerminalOverlays.remove(sessionId)
                finalizingSinceElapsedMs.remove(sessionId)
                mainHandler.removeCallbacks(staleCheckRunnable)
                ended
            } catch (exception: Exception) {
                Log.e(TAG, "The completed state of session $sessionId could not be saved; retrying when storage is writable", exception)
                unsavedCompletions.add(sessionId)
                finalizingSinceElapsedMs.putIfAbsent(sessionId, SystemClock.elapsedRealtime())
                armStaleCheck()
                scheduleUnsavedRetry()
                null
            }
        }
    }

    /**
     * Brings a session whose video is closed in line with its report and companions without
     * holding [lock] across file reads. Companion HAR and video files are revalidated: unreadable
     * video is removed and reflected as `INCOMPLETE`, and missing or mismatched companions are
     * rebuilt.
     */
    private fun settleReportOf(sessionId: String) {
        val snapshot = synchronized(lock) {
            store.load(sessionId)?.let(::withUnsavedStop)
        } ?: return
        if (snapshot.state == SessionState.CANCELLED || !snapshot.isVideoClosed) return

        if (snapshot.videoSizeBytes > 0L && snapshot.waitsOnlyForReport) {
            val videoCheck = readabilityOf(sessionId, RecordingResult.savedProgress(snapshot))
            if (!videoCheck.readable) {
                val degraded = synchronized(lock) {
                    val current = store.load(sessionId)?.let(::withUnsavedStop) ?: return
                    if (current.state == SessionState.CANCELLED || !current.isVideoClosed || !current.waitsOnlyForReport) return
                    store.deleteVideo(sessionId)
                    val withoutBadVideo = current.copy(
                        videoSizeBytes = 0L,
                        detail = current.detail ?: UNREADABLE_VIDEO_DETAIL,
                    )
                    saveOrOverlayLocked(withoutBadVideo)
                    withoutBadVideo
                }
                reportBuilder.buildLater(sessionId, remainingDeliveryWindowMs(degraded))
                armStaleCheck()
                return
            }
        }

        val validOrAligned = reportBuilder.hasValidArtifacts(snapshot, expectedState = snapshot.asEnded().state) ||
            reportBuilder.alignReportWith(snapshot)
        if (validOrAligned) {
            completeSession(sessionId)
        } else {
            val current = synchronized(lock) {
                store.load(sessionId)?.let(::withUnsavedStop)
                    ?.takeIf { it.state != SessionState.CANCELLED && it.isVideoClosed }
                    ?.also {
                        if (it.waitsOnlyForReport) {
                            finalizingSinceElapsedMs.putIfAbsent(sessionId, SystemClock.elapsedRealtime())
                        }
                    }
            } ?: return
            reportBuilder.buildLater(sessionId, remainingDeliveryWindowMs(current))
            armStaleCheck()
        }
    }

    /**
     * How much of the time late lines are given is left for a session whose capture stopped when
     * [record] says. Nothing is left when the capture stopped a long time ago, or when its moment
     * is not known.
     */
    private fun remainingDeliveryWindowMs(record: SessionRecord): Long {
        val stoppedAtUtcMs = record.captureStoppedAtUtcMs ?: return 0L
        return (reportDelayMs - (System.currentTimeMillis() - stoppedAtUtcMs)).coerceIn(0L, reportDelayMs)
    }

    /** Checks again, in time, that no session stays in `FINALIZING` for good. */
    private fun armStaleCheck() {
        mainHandler.removeCallbacks(staleCheckRunnable)
        mainHandler.postDelayed(staleCheckRunnable, FINALIZING_TIMEOUT_MS + reportDelayMs)
    }

    /** The report of a session could not be written. Called on the report thread. */
    private fun onReportFailed(sessionId: String, error: String) = synchronized(lock) {
        val record = store.load(sessionId)?.let(::withUnsavedStop) ?: return
        Log.e(TAG, "The report of session $sessionId could not be built: $error")
        if (!record.waitsOnlyForReport || !record.isVideoClosed) return
        // The video is kept. The session ends as incomplete and says why it has no report.
        // Everything the report needs stays with the video, so building it again is possible.
        unsavedCompletions.remove(sessionId)
        finalizingSinceElapsedMs.remove(sessionId)
        val failed = record.copy(state = SessionState.INCOMPLETE, reportFailure = "The report could not be built: $error")
        saveOrOverlayLocked(failed)
        mainHandler.removeCallbacks(staleCheckRunnable)
        notifyChanged()
    }

    /**
     * Called when Devin starts. A session that was active when the previous process ended
     * cannot continue: recording never resumes by itself. Its file is checked like any other,
     * and the session ends as incomplete, or cancelled when it had no frame, so the tester sees
     * it and can remove it.
     *
     * A session whose video was closed is brought in line with its report: it is completed when
     * a report describes it, as when the report was written but Devin was stopped before the
     * session could be marked as ended, and its report is built otherwise.
     *
     * What is to be done is decided at once. The files are read and written on another thread,
     * since Devin calls this on its main thread when it starts; until a recording is closed it
     * still counts as active, for the moment that takes.
     */
    fun recoverInterruptedSessions() {
        val unfinished = synchronized(lock) {
            sessions().filter { record ->
                when {
                    record.state == SessionState.PENDING_CONSENT -> {
                        // Android's prompt is gone with the previous process, so no answer can come.
                        end(record, SessionState.CANCELLED, StopReason.EXPIRED, PROCESS_DEATH_DETAIL)
                        false
                    }
                    // A cancelled session has nothing left to close or to report on.
                    record.state != SessionState.CANCELLED -> true
                    else -> false
                }
            }
        }
        unfinished.forEach { record ->
            if (record.isVideoClosed) {
                settleReportOffThisThread(record.sessionId)
            } else {
                closeFromSaved(record.sessionId, failure = PROCESS_DEATH_DETAIL, reasonIfNeverStopped = StopReason.PROCESS_DEATH)
            }
        }
    }

    /** Settles the report of a session on the thread that reads the files, then tells Devin's screens. */
    private fun settleReportOffThisThread(sessionId: String) = fileExecutor.execute {
        settleReportOf(sessionId)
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
        loadAllEffectiveLocked().forEach { record ->
            if (record.state == SessionState.PENDING_CONSENT) {
                val expired = if (record.consentShownAtUtcMs == null) {
                    // A shake request must reach the consent screen within its validity window.
                    val limit = if (record.source == SessionSource.SHAKE) SessionContract.REQUEST_VALIDITY_MS else UNCONSUMED_TIMEOUT_MS
                    nowElapsed - record.requestedAtElapsedMs > limit
                } else {
                    nowUtc - record.consentShownAtUtcMs > CONSENT_ANSWER_TIMEOUT_MS
                }
                if (expired) end(record, SessionState.CANCELLED, StopReason.EXPIRED)
            } else if (record.state == SessionState.FINALIZING && (record.isVideoClosed || record.sessionId != liveRecorderSessionId)) {
                val sinceUtcMs = record.captureStoppedAtUtcMs ?: record.stopRequestedAtUtcMs ?: record.requestedAtUtcMs
                val sinceElapsedMs = finalizingSinceElapsedMs[record.sessionId]
                val elapsedTimedOut = sinceElapsedMs != null && nowElapsed - sinceElapsedMs >= FINALIZING_TIMEOUT_MS
                val wallTimedOut = nowUtc - sinceUtcMs > FINALIZING_TIMEOUT_MS
                if (!elapsedTimedOut && !wallTimedOut) {
                    armStaleCheck()
                    return@forEach
                }
                finalizingSinceElapsedMs.remove(record.sessionId)
                if (record.isVideoClosed) {
                    // It ends now, so that it cannot block the next session. Its report is still
                    // made, or reconciled when storage becomes writable again, on another thread.
                    val timedOut = record.copy(state = SessionState.INCOMPLETE, reportFailure = REPORT_TIMEOUT_DETAIL)
                    saveOrOverlayLocked(timedOut)
                    settleReportOffThisThread(record.sessionId)
                } else {
                    // The recorder is gone, so nothing will report: the file is closed from what was saved, off this thread.
                    closeFromSaved(record.sessionId, failure = RECORDER_TIMEOUT_DETAIL)
                }
                notifyChanged()
            } else if (record.state == SessionState.RECORDING && record.sessionId != liveRecorderSessionId) {
                val pendingClose = unsavedCloses[record.sessionId]
                if (pendingClose != null &&
                    (nowElapsed - pendingClose.closedAtElapsedMs >= FINALIZING_TIMEOUT_MS || nowUtc - pendingClose.closedAtUtcMs > FINALIZING_TIMEOUT_MS)
                ) {
                    finalizingSinceElapsedMs.remove(record.sessionId)
                    val timedOut = withUnsavedStop(record).copy(
                        state = SessionState.INCOMPLETE,
                        stopReason = record.stopReason ?: pendingClose.reasonIfNeverStopped,
                        detail = pendingClose.failure ?: record.detail,
                        reportFailure = REPORT_TIMEOUT_DETAIL,
                    )
                    saveOrOverlayLocked(timedOut)
                    notifyChanged()
                }
            }
        }
    }

    private fun end(record: SessionRecord, state: SessionState, reason: StopReason, detail: String? = null) {
        val ended = record.copy(state = state, stopReason = reason, stopRequestedAtUtcMs = record.stopRequestedAtUtcMs ?: System.currentTimeMillis(), detail = detail ?: record.detail)
        if (state == SessionState.CANCELLED) store.deleteVideo(record.sessionId)
        unsavedCompletions.remove(record.sessionId)
        finalizingSinceElapsedMs.remove(record.sessionId)
        saveOrOverlayLocked(ended)
        notifyChanged()
    }

    private fun saveOrOverlayLocked(record: SessionRecord) {
        try {
            store.save(record)
            unsavedTerminalOverlays.remove(record.sessionId)
        } catch (exception: Exception) {
            Log.e(TAG, "The state ${record.state} of session ${record.sessionId} could not be saved; keeping in-memory terminal state and retrying", exception)
            unsavedTerminalOverlays[record.sessionId] = record
            scheduleUnsavedRetry()
        }
    }

    private fun effectiveRecordLocked(sessionId: String): SessionRecord? =
        unsavedTerminalOverlays[sessionId] ?: store.load(sessionId)

    private fun loadAllEffectiveLocked(): List<SessionRecord> {
        val byId = LinkedHashMap<String, SessionRecord>()
        store.loadAll().forEach { byId[it.sessionId] = unsavedTerminalOverlays[it.sessionId] ?: it }
        unsavedTerminalOverlays.forEach { (id, overlay) -> byId.putIfAbsent(id, overlay) }
        return byId.values.sortedByDescending { it.requestedAtUtcMs }
    }

    // --- Reading and managing, for Devin's screens. ---

    fun sessions(): List<SessionRecord> = synchronized(lock) { loadAllEffectiveLocked() }

    fun session(sessionId: String): SessionRecord? = synchronized(lock) { effectiveRecordLocked(sessionId) }

    /** The one session that is waiting for consent, recording or finalizing. */
    fun activeSession(): SessionRecord? = sessions().firstOrNull { it.state.isActive }

    /** Deletes a session and its files. An active session is not deleted: returns `false`. */
    fun delete(sessionId: String): Boolean = synchronized(lock) {
        if (loadAllEffectiveLocked().any { it.sessionId == sessionId && it.state.isActive }) return false
        store.delete(sessionId)
        unsavedStops.remove(sessionId)
        unsavedCloses.remove(sessionId)
        unsavedCompletions.remove(sessionId)
        unsavedTerminalOverlays.remove(sessionId)
        finalizingSinceElapsedMs.remove(sessionId)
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
     * Whether the files a tester would share are all on disk: the report, the HAR and, when the
     * session has a video, the video. Only an ended session has them. Whether they can be read is
     * checked when the session is shared. Looks at the file system, so call off the main thread.
     */
    fun canShare(record: SessionRecord): Boolean = reportBuilder.hasFilesOf(record)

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

    /**
     * One ZIP with the report, the HAR and the video of [record], in Devin's cache folder. The
     * files are checked first, so that a session is never shared without its report, its HAR or
     * its video. Call off the main thread.
     *
     * @throws SessionExportException when the session cannot be shared; the message says which file is missing
     */
    fun sharePackage(record: SessionRecord): File = reportBuilder.export(record.sessionId)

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
        try {
            store.save(record)
        } catch (exception: Exception) {
            // The frames are counted in the recorder until they can be saved: a store that cannot
            // be written must not stop the recording.
            Log.w(TAG, "The progress of session ${record.sessionId} could not be saved", exception)
            return
        }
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

        /** How long to wait before saving again a stop or an end of a video that the store could not take. */
        private const val UNSAVED_RETRY_MS = 5_000L

        /** Upper bound for main-thread client-list lookup fallback; UI entry points use [startAndTakeFromDevinAsync]. */
        private const val MAIN_THREAD_CLIENT_READ_TIMEOUT_MS = 1_500L

        @Volatile
        private var instance: SessionController? = null

        fun get(app: Application): SessionController = instance ?: synchronized(this) {
            instance ?: SessionController(app).also { instance = it }
        }
    }
}
