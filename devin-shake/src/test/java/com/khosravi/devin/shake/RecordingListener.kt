package com.khosravi.devin.shake

import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/** A listener that keeps every event, with whether it was delivered on the main thread. */
internal class RecordingListener : DevinShakeConfig.Listener {

    class Delivered(val event: DevinShakeEvent, val onMainThread: Boolean)

    val events = CopyOnWriteArrayList<Delivered>()

    val all get() = events.map { it.event }
    val failures get() = all.filterIsInstance<DevinShakeEvent.Failed>()
    val launches get() = all.filterIsInstance<DevinShakeEvent.SessionLaunched>()
    val sessionStates get() = all.filterIsInstance<DevinShakeEvent.SessionState>()
    val rejections get() = all.filterIsInstance<DevinShakeEvent.RequestRejected>()

    override fun onEvent(event: DevinShakeEvent) {
        events += Delivered(event, Looper.myLooper() == Looper.getMainLooper())
    }
}
