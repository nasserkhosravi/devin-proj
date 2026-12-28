package com.khosravi.devin.shake

import android.app.Application
import android.util.Log

/**
 * Starts a QA session recording in the Devin App when the user shakes this app.
 *
 * The module only detects the shake, asks the Devin App for a session and opens the Devin
 * consent screen. The Devin App owns the consent prompt, the recording, its notification and
 * the report. The host adds no recording code and no permission.
 *
 * Detection runs in the main process only, and only while an Activity of this app is resumed.
 * While a request is on its way, or until Devin reports that the session it started is over,
 * shakes are ignored, so repeated shakes never ask for a second session.
 */
object DevinShake {

    private const val TAG = "DevinShake"

    private var controller: ShakeController? = null

    /**
     * Starts shake detection. The first call wins: later calls do nothing, like `DevinTool.init`.
     * Call it from `Application.onCreate`.
     */
    @Synchronized
    fun init(application: Application, config: DevinShakeConfig) {
        if (controller != null) return
        try {
            controller = ShakeController(application, config).also { it.start() }
        } catch (exception: Exception) {
            // A host must stay usable when the module cannot start.
            Log.e(TAG, "Shake detection did not start", exception)
        }
    }

    /** Stops shake detection and releases the sensor listener. A later [init] starts it again. */
    @Synchronized
    fun release() {
        controller?.stop()
        controller = null
    }
}
