package com.khosravi.devin.shake

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs shake detection for [DevinShake]. Everything it does runs on its own handler thread,
 * except starting the Devin consent screen, which must run on the main thread. No call to the
 * Devin App and no listener call is ever made on the main thread.
 *
 * A shake sends one request to the Devin App. From then on, and until Devin reports that the
 * session it started is over, or stops answering, shakes are ignored.
 */
internal class ShakeController(
    private val app: Application,
    private val config: DevinShakeConfig,
) {
    private val thread = HandlerThread("DevinShake").also { it.start() }
    private val handler = Handler(thread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sensorManager = app.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val verifier = DevinVerifier(app.packageManager)
    private val detector = ShakeDetector(THRESHOLD_G, MIN_SHAKE_INTERVAL_MS, ::onShake)
    private val lifecycle = HostLifecycle()
    private val syncRunnable = Runnable { sync() }

    /** The callbacks [start] registers with the app. The tests of this module call them by hand. */
    internal val lifecycleCallbacks: Application.ActivityLifecycleCallbacks get() = lifecycle

    /** Changed on the main thread, read from every thread. */
    private val resumedActivityCount = AtomicInteger(0)
    private var resumedActivity: WeakReference<Activity>? = null

    /** `started` is read and written by the thread that calls [start] and [stop]. */
    @Volatile
    private var started = false

    /** The fields below belong to the handler thread. */
    private var sensorRegistered = false
    private var sensorMissingReported = false

    /** `false` from a shake until Devin reports that the session it started is over. */
    private var armed = true

    /** The request of the last accepted shake, which is followed with `getSessionState`. */
    private var followedRequestId: String? = null

    /** When Devin first left the question about the followed session unanswered, or `null` while it answers. */
    private var unansweredSinceElapsedMs: Long? = null
    private var hostRunId: String? = null

    /** Does nothing outside the main process: a shake needs a resumed Activity of this app. */
    fun start() {
        if (started || !isMainProcess(app)) return
        started = true
        app.registerActivityLifecycleCallbacks(lifecycle)
    }

    fun stop() {
        if (!started) return
        started = false
        app.unregisterActivityLifecycleCallbacks(lifecycle)
        handler.post {
            handler.removeCallbacksAndMessages(null)
            unregisterSensor()
        }
        thread.quitSafely()
    }

    private fun onHostResumed() {
        registerSensor()
        // Coming back from Devin: ask at once whether the session is over.
        if (followedRequestId != null) {
            handler.removeCallbacks(syncRunnable)
            sync()
        }
    }

    private fun onHostPaused() {
        if (resumedActivityCount.get() == 0) {
            handler.removeCallbacks(syncRunnable)
            unregisterSensor()
        }
    }

    private fun registerSensor() {
        if (sensorRegistered) return
        // A device without an accelerometer stays usable; it only never reports a shake.
        val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (accelerometer == null) {
            if (!sensorMissingReported) {
                sensorMissingReported = true
                emit(DevinShakeEvent.Failed(DevinShakeEvent.REASON_NO_ACCELEROMETER))
            }
            return
        }
        sensorRegistered = sensorManager.registerListener(detector, accelerometer, SensorManager.SENSOR_DELAY_UI, handler)
    }

    private fun unregisterSensor() {
        if (!sensorRegistered) return
        sensorManager.unregisterListener(detector)
        sensorRegistered = false
    }

    /** Called by [ShakeDetector] on the handler thread. */
    internal fun onShake() {
        if (!armed || resumedActivityCount.get() == 0) return
        armed = false
        emit(DevinShakeEvent.ShakeDetected())

        // Nothing is sent to an app that cannot take a session request.
        verifier.unavailableReason()?.let { reason ->
            fail(reason)
            return
        }

        val requestId = UUID.randomUUID().toString()
        val response = try {
            app.contentResolver.call(
                SessionContract.SESSION_URI,
                SessionContract.METHOD_START,
                null,
                buildRequest(requestId),
            )
        } catch (exception: Exception) {
            Log.w(TAG, "The session request could not be sent", exception)
            fail(DevinShakeEvent.REASON_REQUEST_FAILED)
            return
        }

        // No answer, or one without a status, is not a protocol status: the request failed.
        val status = response?.getString(SessionContract.KEY_STATUS)
        if (status == null) {
            Log.w(TAG, "Devin gave no status for session request $requestId")
            fail(DevinShakeEvent.REASON_REQUEST_FAILED)
            return
        }
        val detail = response?.getString(SessionContract.KEY_DETAIL)
        when (status) {
            SessionContract.STATUS_OK -> onAccepted(requestId, response?.getString(SessionContract.KEY_SESSION_ID))
            SessionContract.STATUS_DUPLICATE -> {
                // Devin did not record this request, so there is nothing to follow. Another
                // request or session is active; a later shake asks again.
                emit(DevinShakeEvent.RequestRejected(status, detail))
                rearmLater(RETRY_INTERVAL_MS)
            }
            // `EXPIRED`, `OUTDATED`, `UNAUTHORIZED`, `INVALID_REQUEST`, or any other status.
            else -> {
                emit(DevinShakeEvent.RequestRejected(status, detail))
                rearmLater(COOLDOWN_MS)
            }
        }
    }

    private fun onAccepted(requestId: String, sessionId: String?) {
        followedRequestId = requestId
        unansweredSinceElapsedMs = null
        mainHandler.post {
            // The host lost the foreground on the way, or is losing it now: Devin must not show
            // its consent screen. A finishing or destroyed Activity is no longer in the foreground.
            val activity = resumedActivity?.get()
            if (resumedActivityCount.get() == 0 || activity == null || activity.isFinishing || activity.isDestroyed) {
                handler.post { abandon(requestId, DevinShakeEvent.REASON_HOST_NOT_IN_FOREGROUND) }
                return@post
            }
            val reason = try {
                activity.startActivity(Intent().apply {
                    component = SessionContract.SESSION_COMPONENT
                    putExtra(SessionContract.KEY_REQUEST_ID, requestId)
                    // Devin's screen has no task affinity, so it opens in a task of its own and
                    // leaves this app's task unchanged.
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                null
            } catch (exception: ActivityNotFoundException) {
                DevinShakeEvent.REASON_DEVIN_ACTIVITY_MISSING
            } catch (exception: SecurityException) {
                // The consent screen exists, but Android does not let this app start it: it is not
                // exported, it is protected by a permission, or a device policy forbids it.
                Log.w(TAG, "The Devin consent screen is closed to this app", exception)
                DevinShakeEvent.REASON_DEVIN_ACTIVITY_RESTRICTED
            } catch (exception: RuntimeException) {
                // A consent screen that fails to open for any other reason must not crash the host
                // or leave the module disarmed. The screen exists and no permission stopped it, so
                // it is the screen that refused to open.
                Log.w(TAG, "The Devin consent screen did not open", exception)
                DevinShakeEvent.REASON_DEVIN_ACTIVITY_RESTRICTED
            }
            if (reason != null) {
                handler.post { abandon(requestId, reason) }
                return@post
            }
            handler.post {
                emit(DevinShakeEvent.SessionLaunched(requestId, sessionId))
                scheduleSync()
            }
        }
    }

    /**
     * [requestId] was accepted but must not become a session. Runs on the handler thread, so that
     * the call to Devin keeps off the main thread.
     */
    private fun abandon(requestId: String, reason: String) {
        followedRequestId = null
        cancel(requestId)
        fail(reason)
    }

    /** Asks Devin about the last started session. Re-arms once Devin reports it is over. */
    private fun sync() {
        val requestId = followedRequestId ?: return
        verifier.unavailableForSessionCall()?.let { reason ->
            // Devin was removed or replaced by a build without the session provider while followed.
            followedRequestId = null
            fail(reason)
            return
        }
        val answer = queryState(requestId)
        // An answer, a session state or a rejection, ends a stretch of unanswered polls, so the
        // next stretch is counted from its own first poll.
        if (answer != null) unansweredSinceElapsedMs = null
        when (answer) {
            // Devin cannot be reached now. Ask again later, and stay disarmed meanwhile, but not
            // forever: once Devin has left the question unanswered for SYNC_GIVE_UP_MS in a row,
            // a new shake may ask again.
            null -> {
                val now = SystemClock.elapsedRealtime()
                val unansweredSince = unansweredSinceElapsedMs ?: now
                unansweredSinceElapsedMs = unansweredSince
                if (now - unansweredSince >= SYNC_GIVE_UP_MS) {
                    followedRequestId = null
                    fail(DevinShakeEvent.REASON_SESSION_STATE_UNAVAILABLE)
                } else {
                    scheduleSync()
                }
            }
            // A protocol answer, such as `OUTDATED`, or `NOT_FOUND` when Devin has no record of the
            // request. There is no session to follow.
            is Answer.Rejected -> {
                followedRequestId = null
                armed = true
                emit(DevinShakeEvent.RequestRejected(answer.status, answer.detail))
            }
            // A session state. It ends the follow unless Devin still owns the session.
            is Answer.State -> if (answer.name in SessionContract.ACTIVE_STATES) {
                scheduleSync()
            } else {
                followedRequestId = null
                armed = true
                emit(DevinShakeEvent.SessionState(answer.name))
            }
        }
    }

    private sealed interface Answer {
        class State(val name: String) : Answer
        class Rejected(val status: String, val detail: String?) : Answer
    }

    private fun scheduleSync() {
        handler.removeCallbacks(syncRunnable)
        handler.postDelayed(syncRunnable, SYNC_INTERVAL_MS)
    }

    /** Devin's answer about [requestId]: a session state, a protocol status, or `null` when Devin did not answer. */
    private fun queryState(requestId: String): Answer? {
        val response = try {
            app.contentResolver.call(
                SessionContract.SESSION_URI,
                SessionContract.METHOD_STATE,
                null,
                Bundle().apply {
                    putInt(SessionContract.KEY_PROTOCOL_VERSION, SessionContract.PROTOCOL_VERSION)
                    putString(SessionContract.KEY_REQUEST_ID, requestId)
                    putString(SessionContract.KEY_HOST_RUN_ID, hostRunId)
                },
            )
        } catch (exception: Exception) {
            Log.w(TAG, "The session state could not be read", exception)
            null
        } ?: return null
        val status = response.getString(SessionContract.KEY_STATUS) ?: return null
        return when (status) {
            SessionContract.STATUS_OK -> response.getString(SessionContract.KEY_SESSION_STATE)?.let { Answer.State(it) }
            else -> Answer.Rejected(status, response.getString(SessionContract.KEY_DETAIL))
        }
    }

    /** Tells Devin to drop [requestId]. Fails silently: an unconsumed request expires by itself. */
    private fun cancel(requestId: String) {
        if (verifier.unavailableForSessionCall() != null) return
        try {
            app.contentResolver.call(
                SessionContract.SESSION_URI,
                SessionContract.METHOD_CANCEL,
                null,
                Bundle().apply {
                    putInt(SessionContract.KEY_PROTOCOL_VERSION, SessionContract.PROTOCOL_VERSION)
                    putString(SessionContract.KEY_REQUEST_ID, requestId)
                },
            )
        } catch (exception: Exception) {
            Log.w(TAG, "The session request could not be cancelled", exception)
        }
    }

    private fun fail(reason: String, detail: String? = null) {
        emit(DevinShakeEvent.Failed(reason, detail))
        rearmLater(COOLDOWN_MS)
    }

    private fun rearmLater(delayMs: Long) {
        handler.postDelayed({ armed = true }, delayMs)
    }

    private fun buildRequest(requestId: String): Bundle = Bundle().apply {
        val runId = hostRunId ?: UUID.randomUUID().toString().also { hostRunId = it }
        putInt(SessionContract.KEY_PROTOCOL_VERSION, SessionContract.PROTOCOL_VERSION)
        putString(SessionContract.KEY_REQUEST_ID, requestId)
        putString(SessionContract.KEY_HOST_RUN_ID, runId)
        putLong(SessionContract.KEY_CREATED_AT_UTC_MS, System.currentTimeMillis())
        putLong(SessionContract.KEY_CREATED_AT_ELAPSED_MS, SystemClock.elapsedRealtime())
        putString(SessionContract.KEY_HOST_PACKAGE, app.packageName)
        putLong(SessionContract.KEY_HOST_VERSION_CODE, hostVersionCode())
        putString(SessionContract.KEY_HOST_VERSION_NAME, hostVersionName())
        putString(SessionContract.KEY_HOST_BUILD_LABEL, config.hostBuildLabel)
        putString(SessionContract.KEY_SDK_VERSION, BuildConfig.DEVIN_SHAKE_VERSION)
    }

    private fun hostVersionCode(): Long {
        val info = hostPackageInfo()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun hostVersionName(): String = hostPackageInfo().versionName.orEmpty()

    @Suppress("DEPRECATION")
    private fun hostPackageInfo(): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            app.packageManager.getPackageInfo(app.packageName, 0)
        }

    private fun emit(event: DevinShakeEvent) {
        val listener = config.listener ?: return
        try {
            listener.onEvent(event)
        } catch (exception: Exception) {
            Log.w(TAG, "The DevinShake listener failed", exception)
        }
    }

    /** Runs [block] on the controller's thread, where its state lives. Used by the tests of this module. */
    internal fun runOnThread(block: () -> Unit) = handler.post(block)

    private inner class HostLifecycle : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            resumedActivityCount.incrementAndGet()
            resumedActivity = WeakReference(activity)
            handler.post { onHostResumed() }
        }

        override fun onActivityPaused(activity: Activity) {
            resumedActivityCount.decrementAndGet()
            if (resumedActivity?.get() === activity) resumedActivity = null
            handler.post { onHostPaused() }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private companion object {
        private const val TAG = "DevinShake"

        /** Gravity multiple above which an accelerometer sample counts as fast. */
        private const val THRESHOLD_G = 2.7f

        /** Minimum time between two shakes reported by the detector. */
        private const val MIN_SHAKE_INTERVAL_MS = 1_000L

        /** Time to wait before another shake may send a request, after a failure or a rejection. */
        private const val COOLDOWN_MS = 1_500L

        /** Time to wait before another shake may send a request after Devin reported a duplicate. */
        private const val RETRY_INTERVAL_MS = 3_000L

        /** Time to wait before asking Devin again whether the session is over. */
        private const val SYNC_INTERVAL_MS = 3_000L

        /** How long Devin may leave the question about a session unanswered in a row before the follow ends. */
        private const val SYNC_GIVE_UP_MS = 30_000L
    }
}

/** The name of the current process, as Android sees it. */
private fun processName(): String? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Application.getProcessName()
    } else {
        try {
            java.io.BufferedReader(java.io.FileReader("/proc/self/cmdline")).readLine()?.trimEnd('\u0000')
        } catch (exception: Exception) {
            null
        }
    }

private fun isMainProcess(app: Application): Boolean = processName() == app.packageName
