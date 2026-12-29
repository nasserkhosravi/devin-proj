package com.khosravi.devin.present.session

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.khosravi.devin.present.getParcelableExtraSupport
import com.khosravi.devin.present.session.SessionContract.EXTRA_SESSION_ID

/**
 * Records the screen of one session to a private MP4 file. It is a foreground service of type
 * `mediaProjection`, started only after the tester approved Android's capture prompt.
 *
 * The order matters, and Android 14 enforces it: the service is in the foreground before the
 * projection is created, and Android's capture permission is used once. The system never
 * restarts the service by itself (`START_NOT_STICKY`), so a recording never resumes on its own.
 */
class RecordingService : Service() {

    private var recorder: ScreenRecorder? = null
    private var activeSessionId: String? = null

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // A dark or locked screen shows nothing of the app, so the session ends there.
            activeSessionId?.let {
                SessionController.get(application as android.app.Application).requestStop(it, StopReason.SCREEN_OFF)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (exception: IllegalArgumentException) {
            // Not registered: nothing to undo.
        }
        // The system destroyed the service while recording. The file is closed as incomplete.
        recorder?.shutdown()
        recorder = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = SessionController.get(application as android.app.Application)
        val sessionId = intent?.getStringExtra(EXTRA_SESSION_ID)
        val captureData = try {
            intent?.getParcelableExtraSupport(EXTRA_CAPTURE_DATA, Intent::class.java)
        } catch (exception: Exception) {
            null
        }
        if (intent?.action != ACTION_START || sessionId == null || captureData == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val record = controller.session(sessionId)
        if (record?.state != SessionState.RECORDING) {
            stopSelf()
            return START_NOT_STICKY
        }

        // 1. Foreground first, with the notification that carries the Stop action.
        try {
            val notification = controller.recordingNotification(record)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (exception: Exception) {
            Log.e(TAG, "The recording service could not enter the foreground", exception)
            controller.onRecordingFailedToStart(sessionId, "The recording service could not start: ${exception.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        // 2. Then the screen.
        val projection = try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            manager.getMediaProjection(intent.getIntExtra(EXTRA_RESULT_CODE, 0), captureData)
                ?: throw IllegalStateException("Android gave no screen capture for this permission")
        } catch (exception: Exception) {
            Log.e(TAG, "Android did not allow the screen capture", exception)
            controller.onRecordingFailedToStart(sessionId, "Android did not allow the screen capture: ${exception.message}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val newRecorder = screenRecorderOf(
            service = this,
            controller = controller,
            videoFile = controller.videoFile(sessionId),
            projection = projection,
            record = record,
            onEnded = ::onRecordingEnded,
        )
        recorder = newRecorder
        activeSessionId = sessionId
        controller.onRecorderAttached(newRecorder)
        newRecorder.start()
        return START_NOT_STICKY
    }

    /** Called on the recorder thread after the video file is closed. */
    fun onRecordingEnded() {
        activeSessionId = null
        recorder = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "RecordingService"
        private const val ACTION_START = "com.khosravi.devin.present.session.action.START"
        private const val EXTRA_RESULT_CODE = "capture_result_code"
        private const val EXTRA_CAPTURE_DATA = "capture_data"
        private const val NOTIFICATION_ID = 7302

        /** Starts recording an approved session. [captureData] is Android's one-time capture permission. */
        fun start(context: Context, record: SessionRecord, resultCode: Int, captureData: Intent) {
            val intent = Intent(context, RecordingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_SESSION_ID, record.sessionId)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_CAPTURE_DATA, captureData)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
