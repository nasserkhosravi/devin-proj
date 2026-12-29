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
    private val videoValidator: ((File, Long, Int) -> Boolean)? = null,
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
    /** Test seam for a controllable scheduler; production uses the dedicated daemon executor. */
    private val fileExecutorOverride: ScheduledExecutorService? = null,
    /** Notifications for session state changes; tests can pass a subclass to count report notifications. */
    private val notificationSink: SessionNotifications = SessionNotifications(app),
    /** Optional tri-state video validator; when omitted, a supplied [videoValidator] is used or Android's real extractor. */
    private val videoOutcomeValidator: ((File, Long, Int) -> VideoValidationResult)? = null,
    /** Test seam called after a new request is saved and locally owned, before the creator finishes returning. */
    private val afterSessionSaved: (String) -> Unit = {},
) {

    private val appPref = AppPref(app)
    private val notifications = notificationSink
    private val reportBuilder = SessionReportBuilder(
        app,
        store,
        ::onReportBuilt,
        ::onReportFailed,
        reportLogSource ?: StoreLogSource(app),
        videoValidator,
        ::onVideoReconciled,
        onVideoInconclusive = ::onVideoCheckInconclusive,
        videoOutcomeValidator = videoOutcomeValidator,
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val storeReader = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DevinSessionStoreRead").apply { isDaemon = true }
    }
    /** Checks and closes video files that no recorder reports on, off the thread that asked for it, and saves again what the store refused. */
    private val fileExecutor: ScheduledExecutorService = fileExecutorOverride ?: Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "DevinSessionFiles").apply { isDaemon = true }
    }

    /** Bounded retries of an inconclusive video validation, by session; guarded by [lock]. */
    private val videoCheckRetries = HashMap<String, Int>()

    /** A stop that was asked for while the store could not be written, by session. */
    private val unsavedStops = HashMap<String, UnsavedStop>()

    /** An end of a video that the recorder reported while the store could not be written, by session. */
    private val unsavedCloses = HashMap<String, UnsavedClose>()

    /** Sessions whose complete artifact set is valid on disk, waiting only for their terminal record write to succeed. */
    private val unsavedCompletions = HashSet<String>()

    /** The `reportFailure` value current when the latest report build/export was requested, guarded by [lock]. */
    private val reportBuildRequestedForFailure = HashMap<String, String?>()

    /**
     * `reportFailure` values recorded by a failed report build that has not since been rebuilt in this
     * process, guarded by [lock]. An older `report.json` still on disk does not cover such a failure even
     * when its `INCOMPLETE` state matches. Cleared when a new build reports completion, or on
     * [completeSession] success, [end], or [delete]. Startup recovery on a fresh controller reconciles
     * persisted failures from durable artifacts instead.
     */
    private val unbuiltReportFailures = HashMap<String, String>()

    /** Terminal INCOMPLETE or CANCELLED records that could not be persisted yet due to storage errors. */
    private val unsavedTerminalOverlays = HashMap<String, SessionRecord>()

    /** Monotonic timestamp when a session entered report finalization, immune to wall-clock adjustments. */
    private val finalizingSinceElapsedMs = HashMap<String, Long>()

    /** Session ids created or claimed in this process: startup recovery must never treat them as process death. */
    private val locallyOwnedSessionIds = HashSet<String>()

    /** Session ids deleted in this process, so a late worker never resurrects them. */
    private val deletedSessionIds = HashSet<String>()

    /** Sessions for which the report-ready notification was already posted in this process. */
    private val notifiedReportSessions = HashSet<String>()

    /** Single-owner coalescing state for unsaved retries: at most one retry is outstanding at a time. */
    private var retryScheduled: Boolean = false
    private var retryRunning: Boolean = false

    private val listeners = ArrayList<Listener>()
    private val lock = Any()

    /** Serializes creating a session so two concurrent starts cannot both claim the single active slot. */
    private val startLock = Any()

    /**
     * Per-session locks that serialize read-modify-write cycles on one session's files without
     * holding [lock] across disk I/O. Lock order is always: startLock -> sessionIoLock -> lock.
     */
    private val sessionIoLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private fun sessionIoLock(sessionId: String): Any = sessionIoLocks.computeIfAbsent(sessionId) { Any() }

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
    private val staleCheckRunnable = Runnable {
        expireStaleSessions()
        notifyChanged()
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
        return synchronized(startLock) {
            expireStaleSessions()
            val existing = loadAllEffective()
            existing.firstOrNull { it.state.isActive }?.let { active ->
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
            if (existing.any { it.requestId == request.requestId }) {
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
            synchronized(sessionIoLock(record.sessionId)) {
                try {
                    store.save(record)
                } catch (exception: Exception) {
                    // The store could not be written, as when its storage is full. The client is told
                    // that its request was not taken, so that it does not wait for a session.
                    Log.e(TAG, "Session request ${request.requestId} could not be saved, so it was not accepted", exception)
                    return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, "Devin could not store the session: ${exception.message}")
                }
                // Ownership is registered under the same per-session I/O lock as persistence, so
                // startup recovery can never observe the saved request before its owner is known.
                synchronized(lock) {
                    locallyOwnedSessionIds.add(record.sessionId)
                    deletedSessionIds.remove(record.sessionId)
                }
            }
            afterSessionSaved(record.sessionId)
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
        expireStaleSessions()
        // Another app's request gets the same answer as an unknown one.
        val record = sessions().firstOrNull { it.requestId == requestId && it.clientPackage == caller }
            ?: return SessionContract.response(SessionContract.STATUS_NOT_FOUND, "No session has this request")
        return SessionContract.sessionResponse(record.sessionId, record.state)
    }

    /** `cancelSession`: the client app gives its request back. Asking twice is not an error. */
    fun cancelRequest(extras: Bundle?, callingUid: Int): Bundle {
        val caller = callerResolver.resolve(callingUid, registeredClients())
            ?: return SessionContract.response(SessionContract.STATUS_UNAUTHORIZED, "Caller is not a registered client")
        val (protocolVersion, requestId) = readReference(extras)
            ?: return SessionContract.response(SessionContract.STATUS_INVALID_REQUEST, "protocol_version and request_id are needed")
        if (protocolVersion != SessionContract.PROTOCOL_VERSION) return outdated()
        expireStaleSessions()
        val record = sessions().firstOrNull { it.requestId == requestId && it.clientPackage == caller }
            ?: return SessionContract.response(SessionContract.STATUS_NOT_FOUND, "No session has this request")
        if (record.state.isActive) requestStop(record.sessionId, StopReason.HOST_CANCELLED)
        return SessionContract.response(SessionContract.STATUS_OK)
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
        return synchronized(startLock) {
            expireStaleSessions()
            if (loadAllEffective().any { it.state.isActive }) return null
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
            synchronized(sessionIoLock(record.sessionId)) {
                try {
                    store.save(record)
                } catch (exception: Exception) {
                    // The store could not be written, as when its storage is full. No session was started,
                    // and nothing is left for a later start to trip over.
                    Log.e(TAG, "A session for $clientPackage could not be saved, so it was not started", exception)
                    return null
                }
                synchronized(lock) {
                    locallyOwnedSessionIds.add(record.sessionId)
                    deletedSessionIds.remove(record.sessionId)
                }
            }
            afterSessionSaved(record.sessionId)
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

    /** Outcome of a consent lookup that also checked whether a new intent should keep or replace the current session. */
    internal sealed class ConsentIntentDecision {
        data class KeepCurrent(val current: SessionRecord) : ConsentIntentDecision()
        data class Replace(val intent: android.content.Intent) : ConsentIntentDecision()
    }

    /**
     * Runs [work] on [storeReader] and delivers its result on [mainHandler]. Neither storage scans
     * nor state persistence run on the main thread, and callers are never blocked on a future.
     */
    internal fun runStoreWorkAsync(work: () -> Unit) {
        storeReader.execute(work)
    }

    internal fun postToMain(action: () -> Unit) {
        mainHandler.post(action)
    }

    internal fun takeForConsentAsync(requestId: String?, sessionId: String?, onResult: (SessionRecord?) -> Unit) {
        storeReader.execute {
            val taken = try {
                takeForConsent(requestId = requestId, sessionId = sessionId)
            } catch (exception: Exception) {
                Log.e(TAG, "Consent acquisition failed asynchronously", exception)
                null
            }
            mainHandler.post { onResult(taken) }
        }
    }

    internal fun isPendingConsentAsync(sessionId: String, onResult: (SessionRecord?) -> Unit) {
        storeReader.execute {
            val current = try {
                expireStaleSessions()
                readEffectiveRecord(sessionId)
            } catch (exception: Exception) {
                Log.e(TAG, "Could not read session $sessionId asynchronously", exception)
                null
            }
            mainHandler.post { onResult(current?.takeIf { it.state == SessionState.PENDING_CONSENT }) }
        }
    }

    /** Cancels a session on [storeReader] only if it is still waiting for consent; never touches an active or finished recording. */
    internal fun cancelPendingConsentAsync(sessionId: String, onDone: () -> Unit = {}) {
        storeReader.execute {
            try {
                onConsentDenied(sessionId, declined = false)
            } catch (exception: Exception) {
                Log.e(TAG, "Could not release pending consent of session $sessionId", exception)
            }
            mainHandler.post(onDone)
        }
    }

    internal fun evaluateNewIntentAsync(currentSessionId: String?, intent: android.content.Intent, onResult: (ConsentIntentDecision) -> Unit) {
        storeReader.execute {
            val current = currentSessionId?.let { id ->
                try {
                    readEffectiveRecord(id)
                } catch (exception: Exception) {
                    Log.e(TAG, "Could not read session $id for onNewIntent", exception)
                    null
                }
            }
            val decision = if (current?.state == SessionState.PENDING_CONSENT) {
                ConsentIntentDecision.KeepCurrent(current)
            } else {
                ConsentIntentDecision.Replace(intent)
            }
            mainHandler.post { onResult(decision) }
        }
    }

    /**
     * The consent screen takes a request, or [sessionId] for a session Devin started. A request
     * can be taken once and only within its validity window, so a second launch of the consent
     * screen shows nothing. Returns `null` when there is nothing left to ask consent for.
     */
    fun takeForConsent(requestId: String?, sessionId: String?): SessionRecord? {
        expireStaleSessions()
        val wantedRequestId = requestId?.takeIf { it.isNotBlank() }
        val targetId = if (sessionId != null) {
            sessionId
        } else if (wantedRequestId != null) {
            // A request is found by its id only: an empty id must not match a session that has none.
            loadAllEffective().firstOrNull { it.requestId == wantedRequestId }?.sessionId
        } else {
            null
        } ?: return null

        val saved = synchronized(sessionIoLock(targetId)) {
            val record = readEffectiveRecord(targetId) ?: return null
            if (record.state != SessionState.PENDING_CONSENT || record.consentShownAtUtcMs != null) return null
            val updated = record.copy(consentShownAtUtcMs = System.currentTimeMillis())
            try {
                store.save(updated)
            } catch (exception: Exception) {
                Log.e(TAG, "Consent timestamp of session $targetId could not be saved", exception)
                return null
            }
            updated.also {
                synchronized(lock) {
                    locallyOwnedSessionIds.add(it.sessionId)
                    deletedSessionIds.remove(it.sessionId)
                }
            }
        }
        notifyChanged()
        return saved
    }

    /** Android's capture prompt was approved. The caller then starts [RecordingService]. */
    fun onConsentGranted(sessionId: String): SessionRecord? {
        val saved = synchronized(sessionIoLock(sessionId)) {
            val record = readEffectiveRecord(sessionId) ?: return null
            // The prompt was answered after the session ended (it expired, or was cancelled): nothing starts.
            if (record.state != SessionState.PENDING_CONSENT) return null
            val updated = record.copy(
                state = SessionState.RECORDING,
                recordingStartedAtUtcMs = System.currentTimeMillis(),
                recordingStartedNanos = System.nanoTime(),
            )
            try {
                store.save(updated)
            } catch (exception: Exception) {
                Log.e(TAG, "Recording start of session $sessionId could not be saved", exception)
                return null
            }
            updated.also {
                synchronized(lock) {
                    locallyOwnedSessionIds.add(it.sessionId)
                    deletedSessionIds.remove(it.sessionId)
                }
            }
        }
        notifyChanged()
        return saved
    }

    /** Android's capture prompt was declined, or closed without an answer. */
    fun onConsentDenied(sessionId: String, declined: Boolean) {
        synchronized(sessionIoLock(sessionId)) {
            val record = readEffectiveRecord(sessionId) ?: return
            if (record.state != SessionState.PENDING_CONSENT) return
            end(record, SessionState.CANCELLED, if (declined) StopReason.CONSENT_DENIED else StopReason.EXPIRED)
        }
    }

    internal fun onConsentGrantedAsync(sessionId: String, onResult: (SessionRecord?) -> Unit) {
        storeReader.execute {
            val granted = try {
                onConsentGranted(sessionId)
            } catch (exception: Exception) {
                Log.e(TAG, "Could not grant consent for session $sessionId asynchronously", exception)
                null
            }
            mainHandler.post { onResult(granted) }
        }
    }

    internal fun onConsentDeniedAsync(sessionId: String, declined: Boolean, onDone: () -> Unit = {}) {
        storeReader.execute {
            try {
                onConsentDenied(sessionId, declined)
            } catch (exception: Exception) {
                Log.e(TAG, "Could not record consent denial for session $sessionId asynchronously", exception)
            }
            mainHandler.post(onDone)
        }
    }

    internal fun requestStopAsync(sessionId: String, reason: StopReason, detail: String? = null) {
        storeReader.execute {
            try {
                requestStop(sessionId, reason, detail)
            } catch (exception: Exception) {
                Log.e(TAG, "Could not stop session $sessionId asynchronously", exception)
            }
        }
    }

    /** The recording could not start after consent was given. */
    fun onRecordingFailedToStart(sessionId: String, detail: String) {
        synchronized(sessionIoLock(sessionId)) {
            val record = readEffectiveRecord(sessionId) ?: return
            if (!record.state.isActive) return
            end(record, SessionState.CANCELLED, StopReason.ERROR, detail)
        }
    }

    // --- Stops: every path ends in closeVideo, or in a cancelled session without a frame. ---

    /**
     * Stops [sessionId], whatever its state. Asking again while it is already stopping changes
     * nothing, so the video is finalized once.
     */
    fun requestStop(sessionId: String, reason: StopReason, detail: String? = null) {
        var stopRecorder = false
        var closeWithoutRecorder = false
        synchronized(sessionIoLock(sessionId)) {
            val record = readEffectiveRecord(sessionId) ?: return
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
                        synchronized(lock) { unsavedStops[sessionId] = UnsavedStop(now, reason, detail ?: record.detail) }
                        scheduleUnsavedRetry()
                    }
                    if (recorder?.sessionId == sessionId) {
                        stopRecorder = true
                    } else {
                        closeWithoutRecorder = true
                    }
                }
                // Already stopping, or already over.
                else -> Unit
            }
        }
        notifyChanged()
        if (stopRecorder) {
            recorder?.takeIf { it.sessionId == sessionId }?.requestStop()
        } else if (closeWithoutRecorder) {
            // No recorder is running, so nothing will report: what was saved of the recording is all there is.
            // The file is checked and closed off this thread, which may be Devin's main thread.
            closeFromSaved(sessionId, failure = null, reasonIfNeverStopped = reason)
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
        if (readEffectiveRecord(sessionId)?.state?.isActive != true) return
        val readability = readabilityOf(sessionId, result)
        synchronized(sessionIoLock(sessionId)) {
            val loaded = store.load(sessionId)?.takeIf { it.state.isActive } ?: return
            val record = withUnsavedStop(loaded)
            try {
                closeVideo(record, result, failure, reasonIfNeverStopped, readability)
                synchronized(lock) {
                    unsavedStops.remove(sessionId)
                    unsavedCloses.remove(sessionId)
                }
            } catch (exception: Exception) {
                // The store could not be written, as when its storage is full. The session stays
                // open, as unfinished, and its end is saved when the store takes writes again.
                Log.e(TAG, "The end of session $sessionId could not be saved. It is saved when the store takes writes again.", exception)
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowUtc = System.currentTimeMillis()
                synchronized(lock) {
                    finalizingSinceElapsedMs.putIfAbsent(sessionId, nowElapsed)
                    unsavedCloses[sessionId] = UnsavedClose(result, failure, reasonIfNeverStopped, readability, nowUtc, nowElapsed)
                }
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
        val stop = synchronized(lock) { unsavedStops[record.sessionId] } ?: return record
        if (record.state != SessionState.RECORDING) return record
        return record.copy(state = SessionState.FINALIZING, stopRequestedAtUtcMs = stop.stopRequestedAtUtcMs, stopReason = stop.reason, detail = stop.detail)
    }

    /**
     * Saves again what the store could not take, until it takes writes. Runs on [fileExecutor] under
     * the single-owner retry slot. Snapshots are taken under [lock] and applied per session under
     * its I/O lock, removing entries conditionally so work that arrives mid-retry is never lost.
     */
    private fun retryUnsavedBody() {
        val stopsSnapshot = synchronized(lock) { unsavedStops.entries.map { it.key to it.value } }
        for ((sessionId, stop) in stopsSnapshot) {
            try {
                synchronized(sessionIoLock(sessionId)) {
                    val current = synchronized(lock) {
                        when {
                            sessionId in deletedSessionIds || sessionId in unsavedTerminalOverlays -> {
                                unsavedStops.remove(sessionId, stop)
                                false
                            }
                            unsavedStops[sessionId] != stop -> false
                            else -> true
                        }
                    }
                    if (current) {
                        val record = store.load(sessionId)?.takeIf { it.state == SessionState.RECORDING }
                        if (record != null) {
                            store.save(
                                record.copy(
                                    state = SessionState.FINALIZING,
                                    stopRequestedAtUtcMs = stop.stopRequestedAtUtcMs,
                                    stopReason = stop.reason,
                                    detail = stop.detail,
                                ),
                            )
                        }
                        synchronized(lock) { unsavedStops.remove(sessionId, stop) }
                    }
                }
            } catch (exception: Exception) {
                Log.w(TAG, "The stop of session $sessionId could still not be saved", exception)
            }
        }

        val closesSnapshot = synchronized(lock) { unsavedCloses.entries.map { it.key to it.value } }
        for ((sessionId, close) in closesSnapshot) {
            try {
                synchronized(sessionIoLock(sessionId)) {
                    val current = synchronized(lock) {
                        when {
                            sessionId in deletedSessionIds || sessionId in unsavedTerminalOverlays -> {
                                unsavedCloses.remove(sessionId, close)
                                false
                            }
                            unsavedCloses[sessionId] != close -> false
                            else -> true
                        }
                    }
                    if (current) {
                        val record = store.load(sessionId)?.takeIf { it.state.isActive && !it.isVideoClosed }?.let(::withUnsavedStop)
                        if (record != null) {
                            closeVideo(record, close.result, close.failure, close.reasonIfNeverStopped, close.readability)
                            synchronized(lock) { unsavedCloses.remove(sessionId, close) }
                        } else {
                            // The record is already terminal or closed on disk: this close is superseded.
                            synchronized(lock) { unsavedCloses.remove(sessionId, close) }
                        }
                    }
                }
            } catch (exception: Exception) {
                Log.w(TAG, "The end of session $sessionId could still not be saved", exception)
            }
        }

        val pendingCompletions = synchronized(lock) { unsavedCompletions.toList() }
        pendingCompletions.forEach { sessionId ->
            if (!isDeleted(sessionId)) completeSession(sessionId)
        }

        val overlaysSnapshot = synchronized(lock) {
            unsavedTerminalOverlays.entries.filter { (id, _) -> id !in unsavedCompletions }.map { it.key to it.value }
        }
        for ((sessionId, overlay) in overlaysSnapshot) {
            try {
                synchronized(sessionIoLock(sessionId)) {
                    val deleted = synchronized(lock) { sessionId in deletedSessionIds }
                    val current = synchronized(lock) {
                        sessionId !in unsavedCompletions && unsavedTerminalOverlays[sessionId] == overlay
                    }
                    when {
                        deleted -> synchronized(lock) {
                            unsavedTerminalOverlays.remove(sessionId, overlay)
                            if (unsavedTerminalOverlays[sessionId] == null) finalizingSinceElapsedMs.remove(sessionId)
                        }
                        current -> {
                            store.save(overlay)
                            synchronized(lock) {
                                unsavedTerminalOverlays.remove(sessionId, overlay)
                                if (unsavedTerminalOverlays[sessionId] == null) finalizingSinceElapsedMs.remove(sessionId)
                            }
                            if (overlay.reportFailure == VIDEO_CHECK_INCONCLUSIVE_DETAIL) {
                                scheduleInconclusiveVideoRetry(sessionId)
                            }
                        }
                    }
                }
            } catch (exception: Exception) {
                Log.w(TAG, "The terminal state of session $sessionId could still not be saved", exception)
            }
        }
    }

    private fun hasUnsavedWorkLocked(): Boolean =
        unsavedStops.isNotEmpty() || unsavedCloses.isNotEmpty() || unsavedCompletions.isNotEmpty() || unsavedTerminalOverlays.isNotEmpty()

    /**
     * Coalescing retry scheduler: at most one retry is queued or running at a time. A follow-up
     * retry is scheduled only if unsaved work remains once the running attempt finishes.
     */
    private fun scheduleUnsavedRetry() {
        val shouldSchedule = synchronized(lock) {
            if (retryScheduled || retryRunning) {
                false
            } else {
                retryScheduled = true
                true
            }
        }
        if (!shouldSchedule) return
        try {
            fileExecutor.schedule(
                {
                    synchronized(lock) {
                        retryScheduled = false
                        retryRunning = true
                    }
                    try {
                        retryUnsavedBody()
                    } finally {
                        val needsMore = synchronized(lock) {
                            retryRunning = false
                            hasUnsavedWorkLocked()
                        }
                        if (needsMore) scheduleUnsavedRetry()
                    }
                    notifyChanged()
                },
                unsavedRetryMs,
                TimeUnit.MILLISECONDS,
            )
        } catch (exception: Exception) {
            synchronized(lock) { retryScheduled = false }
            throw exception
        }
    }

    /**
     * Closes the video of a session that no recorder will report on, from what was saved of the
     * recording. Returns at once; the file is closed on another thread.
     */
    private fun closeFromSaved(sessionId: String, failure: String?, reasonIfNeverStopped: StopReason = StopReason.ERROR) = fileExecutor.execute {
        if (isDeleted(sessionId)) return@execute
        val record = store.load(sessionId)?.takeIf { it.state.isActive && !it.isVideoClosed } ?: return@execute
        finishVideo(sessionId, RecordingResult.savedProgress(record), failure, reasonIfNeverStopped)
    }

    /** What the checker found when it looked at a closed video file. */
    private class VideoReadability(val writtenBytes: Long, val outcome: VideoValidationResult) {
        val readable: Boolean get() = outcome is VideoValidationResult.Valid
    }

    /**
     * Whether the closed video file of [sessionId] can be offered to the tester. Reads the file,
     * so it runs without [lock] and off the main thread. Pass [expectedSizeBytes] for an already
     * closed video so truncation or growth relative to its closed byte count is caught.
     */
    private fun readabilityOf(sessionId: String, result: RecordingResult, expectedSizeBytes: Long = 0L): VideoReadability {
        val videoFile = store.videoFile(sessionId)
        val writtenBytes = videoFile.takeIf { it.isFile }?.length() ?: 0L
        val sizeMatches = expectedSizeBytes <= 0L || writtenBytes == expectedSizeBytes
        val outcome = when {
            result.frameCount <= 0 -> VideoValidationResult.Invalid("No frames were recorded.")
            writtenBytes <= 0L -> VideoValidationResult.Invalid("The video file is missing or empty.")
            !sizeMatches -> VideoValidationResult.Invalid("The video size differs from its expected closed size.")
            else -> evaluateVideoFile(videoFile, expectedSizeBytes, result.frameCount)
        }
        return VideoReadability(writtenBytes, outcome)
    }

    private fun evaluateVideoFile(file: File, expectedSizeBytes: Long, expectedFrameCount: Int): VideoValidationResult =
        SessionReportBuilder.evaluateVideo(file, expectedSizeBytes, expectedFrameCount, videoValidator, videoOutcomeValidator)

    private fun expectsVideo(record: SessionRecord): Boolean = record.frameCount > 0 && (record.videoSizeBytes > 0L || record.hasVideo)

    /**
     * The video file is closed. Runs under [sessionIoLock] of [record.sessionId] without holding
     * [lock] across storage writes. [readability] was computed before acquiring the lock.
     */
    private fun closeVideo(record: SessionRecord, result: RecordingResult, failure: String?, reasonIfNeverStopped: StopReason, readability: VideoReadability) {
        if (record.isVideoClosed || isDeleted(record.sessionId)) return
        val outcome = readability.outcome
        val resolved = outcome is VideoValidationResult.Valid || outcome is VideoValidationResult.Invalid
        val closed = record.copy(
            frameCount = result.frameCount,
            firstFramePtsUs = result.firstFramePtsUs,
            firstFrameUtcMs = result.firstFrameUtcMs,
            lastFramePtsUs = result.lastFramePtsUs,
            lastFrameUtcMs = result.lastFrameUtcMs,
            captureStoppedAtUtcMs = result.captureStoppedAtUtcMs ?: record.captureStoppedAtUtcMs,
            captureStoppedNanos = result.captureStoppedNanos ?: record.captureStoppedNanos,
            encoderLag = result.encoderLag ?: record.encoderLag,
            // An inconclusive check never zeroes byte/frame metadata and never deletes the media.
            videoSizeBytes = if (outcome !is VideoValidationResult.Invalid) readability.writtenBytes else 0L,
            videoClosed = true,
        )
        val ended = when {
            outcome is VideoValidationResult.Inconclusive -> closed.copy(
                state = SessionState.INCOMPLETE,
                stopReason = closed.stopReason ?: reasonIfNeverStopped,
                detail = failure ?: closed.detail,
                reportFailure = VIDEO_CHECK_INCONCLUSIVE_DETAIL,
            )
            failure != null -> closed.copy(stopReason = closed.stopReason ?: reasonIfNeverStopped, detail = failure)
            outcome is VideoValidationResult.Invalid && result.frameCount > 0 -> closed.copy(detail = UNREADABLE_VIDEO_DETAIL)
            else -> closed
        }
        if (outcome is VideoValidationResult.Invalid) store.deleteVideo(record.sessionId)
        when {
            ended.frameCount == 0 -> {
                // Nothing of the screen was recorded. There is no video, so there is no report to make either.
                store.save(ended.copy(state = SessionState.CANCELLED, detail = ended.detail ?: NO_FRAME_DETAIL))
                synchronized(lock) {
                    unsavedCompletions.remove(ended.sessionId)
                    unsavedTerminalOverlays.remove(ended.sessionId, ended)
                    finalizingSinceElapsedMs.remove(ended.sessionId)
                    videoCheckRetries.remove(ended.sessionId)
                }
            }
            outcome is VideoValidationResult.Inconclusive -> {
                saveOrOverlay(ended)
                synchronized(lock) { finalizingSinceElapsedMs.remove(ended.sessionId) }
                scheduleInconclusiveVideoRetry(record.sessionId)
            }
            else -> {
                store.save(ended.copy(state = SessionState.FINALIZING, stopReason = ended.stopReason ?: reasonIfNeverStopped))
                synchronized(lock) {
                    unsavedCompletions.remove(ended.sessionId)
                    unsavedTerminalOverlays.remove(ended.sessionId)
                    finalizingSinceElapsedMs.putIfAbsent(ended.sessionId, SystemClock.elapsedRealtime())
                    videoCheckRetries.remove(ended.sessionId)
                }
                // The report waits for the lines that are still on their way to Devin.
                reportBuilder.buildLater(ended.sessionId, reportDelayMs)
                armStaleCheck()
            }
        }
        notifyChanged()
    }

    // --- Report completion and reconciliation (no [lock] held across disk I/O) ---

    private fun onReportBuilt(sessionId: String) {
        synchronized(lock) { unbuiltReportFailures.remove(sessionId) }
        completeSession(sessionId)
        notifyChanged()
    }

    private fun onVideoReconciled(sessionId: String) {
        synchronized(lock) {
            unsavedCompletions.remove(sessionId)
            unsavedTerminalOverlays.remove(sessionId)
        }
    }

    private fun endedRecordFor(record: SessionRecord): SessionRecord =
        if (record.state == SessionState.INCOMPLETE && record.reportFailure == null) record else record.asEnded()

    /**
     * The terminal record [completeSession] may persist for [record], or `null` when a newer report failure
     * has superseded any report currently on disk and no rebuild was requested for it.
     */
    private fun completionTargetFor(
        record: SessionRecord,
        inCompletionRetry: Boolean,
        knownVideoOutcome: VideoValidationResult?,
    ): SessionRecord? {
        if (record.state != SessionState.INCOMPLETE || record.reportFailure == null ||
            record.reportFailure == VIDEO_CHECK_INCONCLUSIVE_DETAIL
        ) {
            return endedRecordFor(record)
        }
        val buildCoversFailure = synchronized(lock) { reportBuildRequestedForFailure[record.sessionId] == record.reportFailure }
        val unbuiltFailure = synchronized(lock) { unbuiltReportFailures[record.sessionId] == record.reportFailure }
        return when {
            buildCoversFailure || inCompletionRetry -> endedRecordFor(record)
            !unbuiltFailure &&
                reportBuilder.hasValidArtifacts(record, expectedState = SessionState.INCOMPLETE, knownVideoOutcome = knownVideoOutcome) &&
                existingReportCoversRecord(record) ->
                record.copy(reportFailure = null)
            else -> null
        }
    }

    /** Whether `report.json` on disk describes [record]'s own ending (`detail` and `stopReason`), not an older failure. */
    private fun existingReportCoversRecord(record: SessionRecord): Boolean {
        val file = store.reportFile(record.sessionId)
        if (!file.isFile) return false
        return try {
            val sessionJson = org.json.JSONObject(file.readText()).optJSONObject("session") ?: return false
            if (sessionJson.optString("state") != SessionState.INCOMPLETE.name) return false
            val reported = SessionRecord.fromJson(sessionJson) ?: return false
            reported.detail == record.detail && reported.stopReason == record.stopReason &&
                sessionJson.optString("report_failure").isEmpty()
        } catch (exception: Exception) {
            false
        }
    }

    private fun clearedVideoCheckMarker(record: SessionRecord): SessionRecord =
        if (record.reportFailure == VIDEO_CHECK_INCONCLUSIVE_DETAIL) record.copy(reportFailure = null) else record

    /**
     * Ends a session as `READY` or `INCOMPLETE`, now that a complete artifact set describes it,
     * and posts its "report ready" notification at most once per process, after the terminal
     * record has been durably saved. Retry-completed sessions notify too.
     */
    private fun completeSession(sessionId: String, knownVideoOutcome: VideoValidationResult? = null): SessionRecord? {
        if (isDeleted(sessionId)) return null
        val ended: SessionRecord
        var newlyCompleted = false
        synchronized(sessionIoLock(sessionId)) {
            val candidateDisk = store.load(sessionId)?.let(::withUnsavedStop) ?: return null
            val inUnsaved = synchronized(lock) { sessionId in unsavedCompletions }
            if ((!candidateDisk.waitsOnlyForReport && !inUnsaved) || !candidateDisk.isVideoClosed) return null
            val expectedTarget = completionTargetFor(candidateDisk, inUnsaved, knownVideoOutcome) ?: return null
            if (!reportBuilder.hasValidArtifacts(candidateDisk, expectedState = expectedTarget.state, knownVideoOutcome = knownVideoOutcome)) return null

            val currentDisk = store.load(sessionId)?.let(::withUnsavedStop) ?: return null
            val stillInUnsaved = synchronized(lock) { sessionId in unsavedCompletions }
            val pendingOverlay = synchronized(lock) { unsavedTerminalOverlays[sessionId] }
            // A newer unsaved terminal overlay (e.g. report failure or timeout) supersedes this disk-derived
            // completion: never write a stale target over its pending state or drop it from memory. Retire
            // only the superseded completion marker so the overlay retry is not filtered out of retryUnsaved.
            if (pendingOverlay != null) {
                synchronized(lock) {
                    unsavedCompletions.remove(sessionId)
                }
                return null
            }
            if ((!currentDisk.waitsOnlyForReport && !stillInUnsaved) || !currentDisk.isVideoClosed) return null
            if (isDeleted(sessionId)) return null
            val target = completionTargetFor(currentDisk, stillInUnsaved, knownVideoOutcome) ?: return null
            if (target != expectedTarget) return null
            try {
                store.save(target)
            } catch (exception: Exception) {
                Log.e(TAG, "The completed state of session $sessionId could not be saved; retrying when storage is writable", exception)
                synchronized(lock) {
                    unsavedCompletions.add(sessionId)
                    finalizingSinceElapsedMs.putIfAbsent(sessionId, SystemClock.elapsedRealtime())
                }
                armStaleCheck()
                scheduleUnsavedRetry()
                return null
            }
            ended = target
            synchronized(lock) {
                unsavedCompletions.remove(sessionId)
                unsavedTerminalOverlays.remove(sessionId)
                videoCheckRetries.remove(sessionId)
                reportBuildRequestedForFailure.remove(sessionId)
                unbuiltReportFailures.remove(sessionId)
                finalizingSinceElapsedMs.remove(sessionId)
                newlyCompleted = notifiedReportSessions.add(sessionId)
            }
        }
        mainHandler.removeCallbacks(staleCheckRunnable)
        if (newlyCompleted) {
            val summary = reportBuilder.summary(sessionId)
            if (summary != null && notifications.areNotificationsEnabled()) notifications.showReport(ended, summary)
        }
        return ended
    }

    /**
     * Brings a session whose video is closed in line with its report and companions. Video
     * readability and byte parity are checked for every video-bearing non-CANCELLED record
     * (including persisted `READY`): an unreadable or missing video is removed and the session
     * persisted `INCOMPLETE` with a reason and its report rebuilt before export.
     */
    private fun settleReportOf(sessionId: String, retryExplicitly: Boolean = false) {
        val initial = readEffectiveRecord(sessionId) ?: return
        if (initial.state == SessionState.CANCELLED || !initial.isVideoClosed || isDeleted(sessionId)) return
        val snapshot = clearedVideoCheckMarker(initial)
        val outcome = if (expectsVideo(snapshot)) {
            readabilityOf(sessionId, RecordingResult.savedProgress(snapshot), snapshot.videoSizeBytes).outcome
        } else {
            VideoValidationResult.Valid
        }

        when (outcome) {
            is VideoValidationResult.Inconclusive -> {
                holdInconclusiveVideo(sessionId, snapshot)
                return
            }
            is VideoValidationResult.Invalid -> {
                synchronized(lock) { videoCheckRetries.remove(sessionId) }
                val degraded = degradeBrokenVideo(sessionId) ?: return
                if (!isDeleted(sessionId)) {
                    reportBuilder.buildLater(sessionId, remainingDeliveryWindowMs(degraded))
                    armStaleCheck()
                }
                return
            }
            is VideoValidationResult.Valid -> {
                synchronized(lock) { videoCheckRetries.remove(sessionId) }
            }
        }

        if (isDeleted(sessionId)) return
        val targetState = reportBuilder.targetEndedStateOf(snapshot)
        val validOrAligned = reportBuilder.hasValidArtifacts(snapshot, expectedState = targetState, knownVideoOutcome = outcome) ||
            reportBuilder.alignReportWith(snapshot)
        val reportCoversRecord = validOrAligned && (
            snapshot.state != SessionState.INCOMPLETE ||
                snapshot.reportFailure == null ||
                existingReportCoversRecord(snapshot)
            )
        if (reportCoversRecord) {
            completeSession(sessionId, knownVideoOutcome = outcome)
            if (retryExplicitly) notifyChanged()
        } else {
            val toBuild = synchronized(sessionIoLock(sessionId)) {
                val effective = readEffectiveRecord(sessionId) ?: return
                val current = withUnsavedStop(effective)
                    .takeIf { it.state != SessionState.CANCELLED && it.isVideoClosed && !isDeleted(sessionId) }
                    ?: return
                val candidate = clearedVideoCheckMarker(current).copy(state = SessionState.FINALIZING)
                var savedCandidate = false
                if (candidate != current) {
                    try {
                        store.save(candidate)
                        savedCandidate = true
                    } catch (exception: Exception) {
                        Log.w(TAG, "Could not persist FINALIZING state of session $sessionId before report build", exception)
                    }
                }
                synchronized(lock) {
                    if (sessionId in deletedSessionIds) return
                    // Retire only the exact overlay superseded by this persisted FINALIZING write.
                    if (savedCandidate) {
                        unsavedTerminalOverlays.remove(sessionId, effective)
                    }
                    if (candidate.waitsOnlyForReport) {
                        finalizingSinceElapsedMs.putIfAbsent(sessionId, SystemClock.elapsedRealtime())
                    }
                }
                candidate
            }
            if (isDeleted(sessionId)) return
            synchronized(lock) { reportBuildRequestedForFailure[sessionId] = toBuild.reportFailure }
            reportBuilder.buildLater(sessionId, remainingDeliveryWindowMs(toBuild))
            armStaleCheck()
        }
    }

    /**
     * Keeps the video and its metadata when validation could not reach a conclusion. The session
     * sits in a non-active `INCOMPLETE` state with a `reportFailure` explaining that the video
     * check is inconclusive: the recording slot is free, bounded automatic retries run, and the
     * tester can retry explicitly via Build report or Share.
     */
    private fun holdInconclusiveVideo(sessionId: String, snapshot: SessionRecord) {
        val toSave = if (snapshot.reportFailure == VIDEO_CHECK_INCONCLUSIVE_DETAIL && snapshot.state == SessionState.INCOMPLETE) {
            snapshot
        } else {
            snapshot.copy(state = SessionState.INCOMPLETE, reportFailure = VIDEO_CHECK_INCONCLUSIVE_DETAIL)
        }
        synchronized(sessionIoLock(sessionId)) {
            if (isDeleted(sessionId)) return
            saveOrOverlay(toSave)
        }
        synchronized(lock) {
            unsavedCompletions.remove(sessionId)
            finalizingSinceElapsedMs.remove(sessionId)
        }
        mainHandler.removeCallbacks(staleCheckRunnable)
        scheduleInconclusiveVideoRetry(sessionId)
        notifyChanged()
    }

    private fun scheduleInconclusiveVideoRetry(sessionId: String) {
        val attempt = synchronized(lock) {
            val next = (videoCheckRetries[sessionId] ?: 0) + 1
            if (next > MAX_INCONCLUSIVE_VIDEO_RETRIES) null else {
                videoCheckRetries[sessionId] = next
                next
            }
        } ?: return
        fileExecutor.schedule({
            if (!isDeleted(sessionId)) settleReportOf(sessionId)
        }, unsavedRetryMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun onVideoCheckInconclusive(sessionId: String) {
        val snapshot = readEffectiveRecord(sessionId) ?: return
        if (snapshot.state == SessionState.CANCELLED || !snapshot.isVideoClosed || isDeleted(sessionId)) return
        if (expectsVideo(snapshot) && !snapshot.state.isActive) {
            holdInconclusiveVideo(sessionId, snapshot)
        }
    }

    /** Persists `INCOMPLETE` without the broken video; returns the degraded record, or null if deleted/cancelled. */
    private fun degradeBrokenVideo(sessionId: String): SessionRecord? {
        var failedSave = false
        val degraded = synchronized(sessionIoLock(sessionId)) {
            val current = readEffectiveRecord(sessionId) ?: return null
            if (current.state == SessionState.CANCELLED || !current.isVideoClosed || isDeleted(sessionId)) return null
            store.deleteVideo(sessionId)
            val updated = current.copy(
                state = SessionState.INCOMPLETE,
                videoSizeBytes = 0L,
                detail = current.detail ?: UNREADABLE_VIDEO_DETAIL,
                reportFailure = null,
            )
            try {
                store.save(updated)
                updated
            } catch (exception: Exception) {
                Log.e(TAG, "Could not persist degraded INCOMPLETE state of session $sessionId", exception)
                failedSave = true
                synchronized(lock) {
                    unsavedTerminalOverlays[sessionId] = updated
                    finalizingSinceElapsedMs.putIfAbsent(sessionId, SystemClock.elapsedRealtime())
                }
                updated
            }
        }
        if (failedSave) {
            scheduleUnsavedRetry()
            // Rebuild report for the overlay state so a later export once saved is consistent.
        }
        notifyChanged()
        return degraded

    }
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
    private fun onReportFailed(sessionId: String, error: String) {
        Log.e(TAG, "The report of session $sessionId could not be built: $error")
        var failedSaved = false
        synchronized(sessionIoLock(sessionId)) {
            val record = store.load(sessionId)?.let(::withUnsavedStop) ?: return
            if (!record.waitsOnlyForReport || !record.isVideoClosed || isDeleted(sessionId)) return
            val failureMessage = "The report could not be built: $error"
            synchronized(lock) {
                unsavedCompletions.remove(sessionId)
                finalizingSinceElapsedMs.remove(sessionId)
                reportBuildRequestedForFailure.remove(sessionId)
                unbuiltReportFailures[sessionId] = failureMessage
            }
            val failed = record.copy(state = SessionState.INCOMPLETE, reportFailure = failureMessage)
            saveOrOverlay(failed)
            failedSaved = true
        }
        if (failedSaved) mainHandler.removeCallbacks(staleCheckRunnable)
        notifyChanged()
    }

    /**
     * Called when Devin starts. Schedules reconciliation on a background worker and returns
     * immediately without enumerating storage on the calling (often main) thread. Only sessions
     * not created or claimed in this process are treated as belonging to an ended process.
     */
    fun recoverInterruptedSessions() {
        storeReader.execute {
            try {
                recoverInterruptedSnapshot()
            } catch (exception: Exception) {
                Log.e(TAG, "Startup session recovery failed", exception)
            }
        }
    }

    private fun recoverInterruptedSnapshot() {
        val snapshot = store.loadAll()
        for (candidate in snapshot) {
            if (isDeleted(candidate.sessionId)) continue
            if (candidate.state == SessionState.CANCELLED) continue
            // A session that is over (e.g. READY needing video revalidation or a missing report) is never
            // treated as an interrupted live recording, even if this process created it.
            if (!candidate.isVideoClosed && candidate.state != SessionState.FINALIZING && isLocallyOwned(candidate.sessionId)) continue
            when {
                candidate.state == SessionState.PENDING_CONSENT -> {
                    val cancelled = synchronized(sessionIoLock(candidate.sessionId)) {
                        if (isDeleted(candidate.sessionId) || isLocallyOwned(candidate.sessionId)) {
                            false
                        } else {
                            val fresh = store.load(candidate.sessionId)
                            if (fresh != null && fresh.state == SessionState.PENDING_CONSENT && fresh.requestedAtUtcMs == candidate.requestedAtUtcMs) {
                                end(fresh, SessionState.CANCELLED, StopReason.EXPIRED, PROCESS_DEATH_DETAIL)
                                true
                            } else {
                                false
                            }
                        }
                    }
                    if (cancelled) continue
                }
                candidate.isVideoClosed -> settleReportOffThisThread(candidate.sessionId)
                else -> {
                    if (!isLocallyOwned(candidate.sessionId) && !isDeleted(candidate.sessionId)) {
                        closeFromSavedUnlessClaimed(candidate.sessionId)
                    }
                }
            }
        }
    }

    /** Closes an interrupted recording from before this process started, re-checking under its I/O lock that it was not claimed meanwhile. */
    private fun closeFromSavedUnlessClaimed(sessionId: String) = fileExecutor.execute {
        synchronized(sessionIoLock(sessionId)) {
            if (isDeleted(sessionId) || isLocallyOwned(sessionId)) return@execute
            val record = store.load(sessionId)?.takeIf { it.state.isActive && !it.isVideoClosed } ?: return@execute
            val result = RecordingResult.savedProgress(record)
            val readability = readabilityOf(sessionId, result)
            try {
                closeVideo(record, result, PROCESS_DEATH_DETAIL, StopReason.PROCESS_DEATH, readability)
            } catch (exception: Exception) {
                Log.e(TAG, "The interrupted end of session $sessionId could not be saved", exception)
                val nowElapsed = SystemClock.elapsedRealtime()
                synchronized(lock) {
                    finalizingSinceElapsedMs.putIfAbsent(sessionId, nowElapsed)
                    unsavedCloses[sessionId] = UnsavedClose(result, PROCESS_DEATH_DETAIL, StopReason.PROCESS_DEATH, readability, System.currentTimeMillis(), nowElapsed)
                }
                armStaleCheck()
                scheduleUnsavedRetry()
            }
        }
    }

    /** Settles the report of a session on the thread that reads the files, then tells Devin's screens. */
    private fun settleReportOffThisThread(sessionId: String, retryExplicitly: Boolean = false) = fileExecutor.execute {
        settleReportOf(sessionId, retryExplicitly = retryExplicitly)
        notifyChanged()
    }

    /**
     * Ends sessions that cannot move on by themselves, so that they never block the next one.
     * Reads and writes run without [lock], serialized per session under its I/O lock.
     */
    private fun expireStaleSessions() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowUtc = System.currentTimeMillis()
        val liveRecorderSessionId = recorder?.sessionId
        loadAllEffective().forEach { record ->
            when {
                record.state == SessionState.PENDING_CONSENT -> {
                    val expired = if (record.consentShownAtUtcMs == null) {
                        val limit = if (record.source == SessionSource.SHAKE) SessionContract.REQUEST_VALIDITY_MS else UNCONSUMED_TIMEOUT_MS
                        nowElapsed - record.requestedAtElapsedMs > limit
                    } else {
                        nowUtc - record.consentShownAtUtcMs > CONSENT_ANSWER_TIMEOUT_MS
                    }
                    if (expired) {
                        synchronized(sessionIoLock(record.sessionId)) {
                            val fresh = readEffectiveRecord(record.sessionId) ?: return@forEach
                            if (fresh.state == SessionState.PENDING_CONSENT) end(fresh, SessionState.CANCELLED, StopReason.EXPIRED)
                        }
                    }
                }
                record.state == SessionState.FINALIZING && (record.isVideoClosed || record.sessionId != liveRecorderSessionId) -> {
                    val sinceUtcMs = record.captureStoppedAtUtcMs ?: record.stopRequestedAtUtcMs ?: record.requestedAtUtcMs
                    val sinceElapsedMs = synchronized(lock) { finalizingSinceElapsedMs[record.sessionId] }
                    val elapsedTimedOut = sinceElapsedMs != null && nowElapsed - sinceElapsedMs >= FINALIZING_TIMEOUT_MS
                    val wallTimedOut = nowUtc - sinceUtcMs > FINALIZING_TIMEOUT_MS
                    if (!elapsedTimedOut && !wallTimedOut) {
                        armStaleCheck()
                        return@forEach
                    }
                    var timedOutVideoClosed = false
                    var handled = false
                    synchronized(sessionIoLock(record.sessionId)) {
                        val fresh = readEffectiveRecord(record.sessionId)?.takeIf { it.state == SessionState.FINALIZING } ?: return@forEach
                        synchronized(lock) { finalizingSinceElapsedMs.remove(record.sessionId) }
                        if (fresh.isVideoClosed) {
                            if (fresh.reportFailure == VIDEO_CHECK_INCONCLUSIVE_DETAIL) {
                                settleReportOf(record.sessionId)
                                return@forEach
                            }
                            val timedOut = fresh.copy(state = SessionState.INCOMPLETE, reportFailure = REPORT_TIMEOUT_DETAIL)
                            saveOrOverlay(timedOut)
                            timedOutVideoClosed = true
                        } else {
                            closeFromSaved(record.sessionId, failure = RECORDER_TIMEOUT_DETAIL)
                        }
                        handled = true
                    }
                    if (handled) {
                        if (timedOutVideoClosed) settleReportOffThisThread(record.sessionId)
                        notifyChanged()
                    }
                }
                record.state == SessionState.RECORDING && record.sessionId != liveRecorderSessionId -> {
                    val pendingClose = synchronized(lock) { unsavedCloses[record.sessionId] }
                    if (pendingClose != null &&
                        (nowElapsed - pendingClose.closedAtElapsedMs >= FINALIZING_TIMEOUT_MS || nowUtc - pendingClose.closedAtUtcMs > FINALIZING_TIMEOUT_MS)
                    ) {
                        var savedTimeout = false
                        synchronized(sessionIoLock(record.sessionId)) {
                            val fresh = readEffectiveRecord(record.sessionId) ?: return@forEach
                            if (fresh.state != SessionState.RECORDING) return@forEach
                            val stoppedFresh = withUnsavedStop(fresh)
                            // Timeout takes ownership of this close only while it still owns unsavedCloses.
                            // Retire the exact superseded close and stop before saving INCOMPLETE so no
                            // queued retry can run closeVideo or write FINALIZING.
                            val retired = synchronized(lock) {
                                if (!unsavedCloses.remove(record.sessionId, pendingClose)) {
                                    false
                                } else {
                                    unsavedStops.remove(record.sessionId)
                                    finalizingSinceElapsedMs.remove(record.sessionId)
                                    true
                                }
                            }
                            if (!retired) return@forEach
                            val timedOut = stoppedFresh.copy(
                                state = SessionState.INCOMPLETE,
                                stopReason = stoppedFresh.stopReason ?: pendingClose.reasonIfNeverStopped,
                                detail = pendingClose.failure ?: stoppedFresh.detail,
                                reportFailure = REPORT_TIMEOUT_DETAIL,
                            )
                            saveOrOverlay(timedOut)
                            savedTimeout = true
                        }
                        if (savedTimeout) notifyChanged()
                    }
                }
            }
        }
    }

    private fun end(record: SessionRecord, state: SessionState, reason: StopReason, detail: String? = null) {
        val ended = record.copy(state = state, stopReason = reason, stopRequestedAtUtcMs = record.stopRequestedAtUtcMs ?: System.currentTimeMillis(), detail = detail ?: record.detail)
        if (state == SessionState.CANCELLED) store.deleteVideo(record.sessionId)
        synchronized(lock) {
            unsavedCompletions.remove(record.sessionId)
            finalizingSinceElapsedMs.remove(record.sessionId)
            reportBuildRequestedForFailure.remove(record.sessionId)
            unbuiltReportFailures.remove(record.sessionId)
        }
        saveOrOverlay(ended)
        notifyChanged()
    }

    /** Saves [record], or keeps it as an in-memory overlay and schedules a coalesced retry on failure. */
    private fun saveOrOverlay(record: SessionRecord) {
        if (isDeleted(record.sessionId)) return
        try {
            store.save(record)
            synchronized(lock) { unsavedTerminalOverlays.remove(record.sessionId, record) }
        } catch (exception: Exception) {
            Log.e(TAG, "The state ${record.state} of session ${record.sessionId} could not be saved; keeping in-memory terminal state and retrying", exception)
            synchronized(lock) { unsavedTerminalOverlays[record.sessionId] = record }
            scheduleUnsavedRetry()
        }
    }

    private fun isDeleted(sessionId: String): Boolean = synchronized(lock) { sessionId in deletedSessionIds }

    private fun isLocallyOwned(sessionId: String): Boolean = synchronized(lock) { sessionId in locallyOwnedSessionIds }

    /** Reads a session without holding [lock] across disk I/O, merging any unsaved terminal overlay. */
    private fun readEffectiveRecord(sessionId: String): SessionRecord? {
        synchronized(lock) {
            if (sessionId in deletedSessionIds) return null
            unsavedTerminalOverlays[sessionId]?.let { return it }
        }
        val disk = store.load(sessionId)
        return synchronized(lock) {
            if (sessionId in deletedSessionIds) null else unsavedTerminalOverlays[sessionId] ?: disk
        }
    }

    private fun mergeEffectiveLocked(disk: List<SessionRecord>): List<SessionRecord> {
        val byId = LinkedHashMap<String, SessionRecord>()
        disk.forEach { record ->
            if (record.sessionId !in deletedSessionIds) {
                byId[record.sessionId] = unsavedTerminalOverlays[record.sessionId] ?: record
            }
        }
        unsavedTerminalOverlays.forEach { (id, overlay) ->
            if (id !in deletedSessionIds) byId.putIfAbsent(id, overlay)
        }
        return byId.values.sortedByDescending { it.requestedAtUtcMs }
    }

    private fun loadAllEffective(): List<SessionRecord> {
        val disk = store.loadAll()
        return synchronized(lock) { mergeEffectiveLocked(disk) }
    }

    // --- Reading and managing, for Devin's screens. ---

    fun sessions(): List<SessionRecord> = loadAllEffective()

    fun session(sessionId: String): SessionRecord? = readEffectiveRecord(sessionId)

    /** The one session that is waiting for consent, recording or finalizing. */
    fun activeSession(): SessionRecord? = sessions().firstOrNull { it.state.isActive }

    /** Deletes a session and its files. An active session is not deleted: returns `false`. */
    fun delete(sessionId: String): Boolean {
        synchronized(sessionIoLock(sessionId)) {
            if (readEffectiveRecord(sessionId)?.state?.isActive == true) return false
            // Mark deleted before touching disk so a late startup/report worker never writes it back.
            synchronized(lock) {
                deletedSessionIds.add(sessionId)
                locallyOwnedSessionIds.remove(sessionId)
                unsavedStops.remove(sessionId)
                unsavedCloses.remove(sessionId)
                unsavedCompletions.remove(sessionId)
                unsavedTerminalOverlays.remove(sessionId)
                videoCheckRetries.remove(sessionId)
                reportBuildRequestedForFailure.remove(sessionId)
                unbuiltReportFailures.remove(sessionId)
                finalizingSinceElapsedMs.remove(sessionId)
                notifiedReportSessions.remove(sessionId)
            }
            store.delete(sessionId)
        }
        // The copies that were handed to other apps go too.
        reportBuilder.deleteSharedCopy(sessionId)
        app.tmpFileForCache(SHARED_VIDEO_PREFIX + sessionId + ".mp4").delete()
        notifications.cancelReport()
        notifyChanged()
        return true
    }

    // --- The report, for Devin's screen. ---

    /** What the report of [sessionId] holds, or `null` when it has not been written. */
    fun reportSummary(sessionId: String): SessionReportSummary? = reportBuilder.summary(sessionId)

    /**
     * Whether the files a tester would share are all on disk: the report, the HAR and, when the
     * session has a video, a readable video matching its closed size. Call off the main thread.
     */
    fun canShare(record: SessionRecord): Boolean = reportBuilder.hasFilesOf(record)

    /**
     * Builds the missing report of a session that ended without one, because its build failed or
     * it ended while an earlier Devin was installed. Returns at once.
     */
    fun buildReport(sessionId: String) {
        val record = session(sessionId) ?: return
        if (!record.state.isOver || !record.isVideoClosed) return
        if (reportBuilder.summary(sessionId) != null) return
        if (record.reportFailure == VIDEO_CHECK_INCONCLUSIVE_DETAIL) {
            synchronized(lock) { videoCheckRetries.remove(sessionId) }
            settleReportOffThisThread(sessionId, retryExplicitly = true)
            return
        }
        synchronized(lock) { reportBuildRequestedForFailure[sessionId] = record.reportFailure }
        reportBuilder.buildNow(sessionId)
    }

    /**
     * One ZIP with the report, the HAR and the video of [record], in Devin's cache folder. Before
     * packaging, a stored video that is missing, truncated or unreadable is reconciled into a
     * persisted `INCOMPLETE` record with a matching `INCOMPLETE` report, so a broken `READY` ZIP
     * is never handed out. Call off the main thread.
     *
     * @throws SessionExportException when the session cannot be shared; the message says which file is missing
     */
    fun sharePackage(record: SessionRecord): File {
        val current = session(record.sessionId)
        if (current != null && current.reportFailure == VIDEO_CHECK_INCONCLUSIVE_DETAIL && !current.state.isActive) {
            val probe = current.copy(reportFailure = null)
            val outcome = if (expectsVideo(probe)) {
                readabilityOf(current.sessionId, RecordingResult.savedProgress(probe), probe.videoSizeBytes).outcome
            } else {
                VideoValidationResult.Valid
            }
            when (outcome) {
                is VideoValidationResult.Inconclusive ->
                    throw SessionExportException(SessionReportBuilder.INCONCLUSIVE_VIDEO_EXPORT_MESSAGE)
                is VideoValidationResult.Invalid -> {
                    val degraded = degradeBrokenVideo(current.sessionId)
                    if (degraded != null) reportBuilder.buildLater(current.sessionId, 0L)
                    return exportWithRecordFailure(current.sessionId)
                }
                is VideoValidationResult.Valid -> {
                    settleReportOf(current.sessionId, retryExplicitly = true)
                    return exportWithRecordFailure(current.sessionId)
                }
            }
        }
        return exportWithRecordFailure(record.sessionId)
    }

    /** Runs [export][SessionReportBuilder.export] recording which `reportFailure` it settles, if any. */
    private fun exportWithRecordFailure(sessionId: String): File {
        synchronized(sessionIoLock(sessionId)) {
            val f = readEffectiveRecord(sessionId)?.reportFailure
            synchronized(lock) { reportBuildRequestedForFailure[sessionId] = f }
        }
        return reportBuilder.export(sessionId, reconcileVideo = true)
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

    /**
     * Saves the frame counters while recording, so a process death still leaves what was
     * measured. The first frame is saved at once: it opens the report window, and the requests
     * of the app that are in progress at that moment are noted next to it.
     */
    fun saveProgress(record: SessionRecord) {
        if (isDeleted(record.sessionId)) return
        val snapshotFirstFrame = synchronized(sessionIoLock(record.sessionId)) {
            val current = store.load(record.sessionId)
            if (current?.state != SessionState.RECORDING) return
            try {
                store.save(record)
                record.firstFrameUtcMs != null && current.firstFrameUtcMs == null
            } catch (exception: Exception) {
                Log.w(TAG, "The progress of session ${record.sessionId} could not be saved", exception)
                return
            }
        }
        if (snapshotFirstFrame) reportBuilder.snapshotLater(record)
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
        internal const val VIDEO_CHECK_INCONCLUSIVE_DETAIL = "The video could not be fully checked yet. The file is kept; tap Build report or Share to check it again."
        private const val MAX_INCONCLUSIVE_VIDEO_RETRIES = 3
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
