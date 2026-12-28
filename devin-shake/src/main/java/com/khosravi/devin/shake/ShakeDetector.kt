package com.khosravi.devin.shake

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.sqrt

/**
 * Reports a shake when most of the last [SAMPLE_WINDOW] accelerometer samples were faster than
 * [thresholdG] times the gravity. The values are the ones of the widely used Square "Seismic"
 * detector, kept fixed for the first tests.
 *
 * A shake is reported at most once per [minShakeIntervalMs], so the same movement is not
 * reported twice.
 */
internal class ShakeDetector(
    private val thresholdG: Float,
    private val minShakeIntervalMs: Long,
    private val onShake: () -> Unit,
) : SensorEventListener {

    private val window = BooleanArray(SAMPLE_WINDOW)
    private var nextIndex = 0
    private var lastShakeAt = 0L

    override fun onSensorChanged(event: SensorEvent) {
        val (x, y, z) = event.values
        val gForce = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
        window[nextIndex] = gForce > thresholdG
        nextIndex = (nextIndex + 1) % SAMPLE_WINDOW

        if (window.count { it } >= MIN_ACCELERATING_SAMPLES) {
            window.fill(false)
            val now = SystemClock.elapsedRealtime()
            if (now - lastShakeAt >= minShakeIntervalMs) {
                lastShakeAt = now
                onShake()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    private companion object {
        private const val SAMPLE_WINDOW = 12
        private const val MIN_ACCELERATING_SAMPLES = SAMPLE_WINDOW * 3 / 4
    }
}
