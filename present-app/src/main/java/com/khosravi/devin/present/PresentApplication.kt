package com.khosravi.devin.present

import android.app.Application
import com.khosravi.devin.present.crash.CrashReporting
import com.khosravi.devin.present.di.AppComponent
import com.khosravi.devin.present.di.DaggerAppComponent
import com.khosravi.devin.present.notification.LatestLogNotificationObserver
import com.khosravi.devin.present.session.SessionController

open class PresentApplication : Application() {
    lateinit var appComponent: AppComponent
        internal set

    private lateinit var latestLogNotificationObserver: LatestLogNotificationObserver

    override fun onCreate() {
        super.onCreate()
        CrashReporting.init(this)
        appComponent = DaggerAppComponent.builder()
            .context(this)
            .application(this)
            .build()

        latestLogNotificationObserver = LatestLogNotificationObserver(this).apply {
            register()
        }
        appComponent.retentionObserver().register()

        // A recording that was running when Devin was last stopped is closed as incomplete; it never resumes.
        SessionController.get(this).recoverInterruptedSessions()

        appComponent.updateChecker().checkInBackgroundIfDue()
    }

}
