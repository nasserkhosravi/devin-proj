package com.khosravi.devin.shake

import android.hardware.Sensor
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** A shake needs most of the recent samples to be fast, and two shakes are spaced apart. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShakeDetectorTest {

    private var shakes = 0
    private val detector = ShakeDetector(thresholdG = 2.7f, minShakeIntervalMs = 1_000L) { shakes++ }
    private val accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)

    @Before
    fun setUp() {
        // The detector spaces shakes by the time since boot, so the clock must be past one interval.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
    }

    @Test
    fun `a device at rest reports nothing`() {
        repeat(50) { sample(1f) }
        assertEquals(0, shakes)
    }

    @Test
    fun `one hard bump reports nothing`() {
        repeat(50) {
            sample(5f)
            sample(1f)
        }
        assertEquals(0, shakes)
    }

    @Test
    fun `a sustained shake reports one shake, not one per sample`() {
        repeat(100) { sample(5f) }
        assertEquals(1, shakes)
    }

    @Test
    fun `a shake is reported again only after the interval`() {
        repeat(12) { sample(5f) }
        assertEquals(1, shakes)

        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
        repeat(12) { sample(5f) }
        assertEquals("the same movement is not reported twice", 1, shakes)

        ShadowSystemClock.advanceBy(Duration.ofMillis(600))
        repeat(12) { sample(5f) }
        assertEquals(2, shakes)
    }

    private fun sample(gForce: Float) {
        val value = gForce * 9.80665f
        val event = SensorEventBuilder.newBuilder().setSensor(accelerometer).setValues(floatArrayOf(value, 0f, 0f)).build()
        detector.onSensorChanged(event)
    }
}
