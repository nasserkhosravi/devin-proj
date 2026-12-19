package com.khosravi.devin.present.testing

import com.khosravi.devin.present.PresentApplication
import com.khosravi.devin.present.di.DaggerAppComponent

/**
 * The application of a Robolectric test that drives Devin's screens. A screen takes its settings
 * from the app's component, which it asks the application for, so this app builds that component
 * and nothing else: the observers, the crash reporter and the update check that the real app
 * starts belong to a running app, not to a test.
 *
 * A test chooses it with `@Config(application = ScreenTestApplication::class)`. The default
 * application of this module's tests is a plain `Application`.
 */
class ScreenTestApplication : PresentApplication() {

    override fun onCreate() {
        appComponent = DaggerAppComponent.builder().context(this).application(this).build()
    }
}
