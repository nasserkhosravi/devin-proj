package com.khosravi.devin.present.session

import android.app.Application
import android.content.Intent
import android.media.MediaFormat
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.session.SessionContract.EXTRA_SESSION_ID
import com.khosravi.devin.present.testing.DevinDbFixture
import com.khosravi.devin.present.testing.ProviderFixture
import com.khosravi.devin.present.testing.ScreenTestApplication
import com.khosravi.devin.present.testing.SessionFixture
import com.khosravi.devin.present.testing.SessionFixture.CLIENT
import com.khosravi.devin.present.testing.SessionFixture.await
import com.khosravi.devin.present.testing.SessionFixture.recorded
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Devin's session screen with its sessions in real files. The screen shows the reports that
 * exist; it makes none, unless the tester asks for the report of a session that ended without
 * one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenTestApplication::class, shadows = [ControllableMediaExtractorShadow::class])
class SessionActivityTest {

    private lateinit var app: Application
    private lateinit var controller: SessionController
    private lateinit var store: SessionStore

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SessionFixture.forgetSharedController()
        ProviderFixture.register()
        DevinDbFixture.useInMemory(app)
        ProviderFixture.putClient(app, CLIENT)
        ControllableMediaExtractorShadow.reset()
        ControllableMediaExtractorShadow.tracks = listOf(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280),
        )
        // A readable clip with `frameCount` samples (matching `recorded()`), then clean end of stream.
        var sampleIndex = 0
        ControllableMediaExtractorShadow.sampleTimeSupplier = { (sampleIndex * 33_333L).coerceAtMost(10_000_000L) }
        ControllableMediaExtractorShadow.advanceBehavior = {
            sampleIndex++
            sampleIndex < 300
        }
        ControllableMediaExtractorShadow.stalledTimeUs = null
        store = SessionStore(app.filesDir.resolve("sessions"))
        controller = SessionController.get(app)
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
    }

    /** Opens the screen, for [sessionId] or for the list, and lets what it posts run. */
    private fun openScreen(sessionId: String? = null): ActivityController<SessionActivity> =
        Robolectric.buildActivity(
            SessionActivity::class.java,
            Intent(app, SessionActivity::class.java).apply { putExtra(EXTRA_SESSION_ID, sessionId) },
        ).setup().also { settle() }

    /** Lets the work the screen does off the main thread come back to the main thread. */
    private fun settle() {
        val main = shadowOf(Looper.getMainLooper())
        repeat(20) {
            main.idle()
            Thread.sleep(15)
        }
        main.idle()
    }

    /** A session that ended while its report could not be made: it keeps its video and the reason. */
    private fun sessionWithoutReport(): SessionRecord {
        val session = recorded(sessionId = "session-incomplete", state = SessionState.INCOMPLETE)
            .copy(reportFailure = "The report could not be built: database is locked")
        store.save(session)
        store.videoFile(session.sessionId).writeBytes(ByteArray(session.videoSizeBytes.toInt()))
        return session
    }

    @Test
    fun `the screen builds no report of a session that ended without one`() {
        val session = sessionWithoutReport()

        val screen = openScreen(session.sessionId)
        // A change arrives while the screen is open, as when another session starts.
        assertNotNull(controller.startFromDevin(CLIENT))
        settle()

        assertFalse("The screen built a report on its own", store.reportFile(session.sessionId).exists())
        assertNull(controller.reportSummary(session.sessionId))
        assertEquals("The report could not be built: database is locked", controller.session(session.sessionId)!!.reportFailure)
        assertFalse(screen.get().isFinishing)
    }

    @Test
    fun `the report of a session without one is built when the tester asks for it`() {
        val session = sessionWithoutReport()
        val screen = openScreen(session.sessionId)

        // The button of the failed report asks the controller, which builds it once.
        controller.buildReport(session.sessionId)
        val ready = await { controller.session(session.sessionId)?.takeIf { it.reportFailure == null } }
        settle()

        assertEquals(SessionState.READY, ready.state)
        assertNotNull(controller.reportSummary(session.sessionId))
        assertTrue(store.reportFile(session.sessionId).exists())
        // The screen took the change of the open session and stays open.
        assertFalse(screen.get().isFinishing)
    }

    @Test
    fun `the screen opens to its list when it was opened for a session that is gone`() {
        val screen = openScreen("no-such-session")
        settle()

        assertFalse(screen.get().isFinishing)
        assertTrue(controller.sessions().isEmpty())
    }
}
