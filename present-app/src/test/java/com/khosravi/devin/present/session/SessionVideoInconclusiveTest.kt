package com.khosravi.devin.present.session

import android.app.Application
import android.media.MediaFormat
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.session.SessionContract.KEY_SESSION_ID
import com.khosravi.devin.present.session.SessionContract.KEY_STATUS
import com.khosravi.devin.present.session.SessionContract.STATUS_OK
import com.khosravi.devin.present.testing.DevinDbFixture
import com.khosravi.devin.present.testing.FakeLogSource
import com.khosravi.devin.present.testing.MappedCallers
import com.khosravi.devin.present.testing.ProviderFixture
import com.khosravi.devin.present.testing.SessionFixture
import com.khosravi.devin.present.testing.SessionFixture.CLIENT
import com.khosravi.devin.present.testing.SessionFixture.CLIENT_UID
import com.khosravi.devin.present.testing.SessionFixture.await
import com.khosravi.devin.present.testing.SessionRequestFixture
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

/**
 * APP-07: video validation is tri-state (`Valid`, `Invalid`, `Inconclusive`).
 *
 * A timeout, temporary I/O failure, or resource limit must never delete a recording, zero its
 * byte or frame metadata, export a wrong ZIP, or post a "report ready" notification. The
 * session stays recoverable (non-stuck), with both bounded automatic and explicit retry paths.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ControllableMediaExtractorShadow::class])
class SessionVideoInconclusiveTest {

    private lateinit var app: Application
    private lateinit var store: SessionStore
    private lateinit var source: FakeLogSource

    /** Holds scheduled tasks so automatic retries only run when the test steps them. */
    private class StepScheduler : ScheduledExecutorService by java.util.concurrent.Executors.newSingleThreadScheduledExecutor() {
        private val queue = ArrayList<Runnable>()
        val pendingCount: Int get() = synchronized(queue) { queue.size }

        override fun execute(command: Runnable) = command.run()

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            synchronized(queue) { queue.add(command) }
            return StubFuture()
        }

        fun runAll() {
            while (true) {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: break
                next.run()
            }
        }

        fun clear() = synchronized(queue) { queue.clear() }
    }

    private class StubFuture : ScheduledFuture<Any?> {
        override fun get() = null
        override fun get(timeout: Long, unit: TimeUnit) = null
        override fun cancel(mayInterruptIfRunning: Boolean) = true
        override fun isCancelled() = false
        override fun isDone() = false
        override fun compareTo(other: java.util.concurrent.Delayed) = 0
        override fun getDelay(unit: TimeUnit) = 0L
    }

    private lateinit var scheduler: StepScheduler
    private val outcomeRef = AtomicReference<VideoValidationResult>(VideoValidationResult.Valid)
    private val outcomeCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SessionFixture.forgetSharedController()
        ProviderFixture.register()
        DevinDbFixture.useInMemory(app)
        ProviderFixture.putClient(app, CLIENT)
        store = SessionStore(app.filesDir.resolve("sessions"))
        source = FakeLogSource()
        scheduler = StepScheduler()
        outcomeRef.set(VideoValidationResult.Valid)
        outcomeCalls.set(0)
        ControllableMediaExtractorShadow.reset()
    }

    @After
    fun tearDown() {
        scheduler.clear()
        DevinDbFixture.resetSingleton()
    }

    private val notificationMap = java.util.WeakHashMap<SessionController, CountingNotifications>()

    private fun newController(
        useInjectedOutcome: Boolean = true,
        delayMs: Long = 0L,
    ): SessionController {
        val sink = CountingNotifications(app)
        val controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            reportDelayMs = delayMs,
            reportLogSource = source,
            store = store,
            unsavedRetryMs = 50L,
            fileExecutorOverride = scheduler,
            notificationSink = sink,
            videoOutcomeValidator = if (useInjectedOutcome) {
                { _, _, _ -> outcomeCalls.incrementAndGet(); outcomeRef.get() }
            } else {
                null
            },
        )
        notificationMap[controller] = sink
        return controller
    }

    private class CountingNotifications(private val context: Application) : SessionNotifications(context) {
        constructor() : this(ApplicationProvider.getApplicationContext())
        val reportNotifications = ArrayList<String>()

        override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
            reportNotifications.add(record.sessionId)
        }

        override fun areNotificationsEnabled(): Boolean = true

    }

    private fun notificationsOf(controller: SessionController): CountingNotifications = notificationMap[controller]!!

    /** Starts and stops a real recording session, with the given outcome for its video check. */
    private fun finishWithOutcome(outcome: VideoValidationResult, useInjectedOutcome: Boolean = true): Triple<SessionController, String, ByteArray> {
        outcomeRef.set(outcome)
        val controller = newController(useInjectedOutcome = useInjectedOutcome)
        val started = controller.startFromRequest(SessionRequestFixture.request(), CLIENT_UID)
        assertEquals(STATUS_OK, started.getString(KEY_STATUS))
        val sessionId = started.getString(KEY_SESSION_ID)!!
        controller.onConsentGranted(controller.takeForConsent(requestId = null, sessionId = sessionId)!!.sessionId)
        val bytes = ByteArray(128) { (it + 1).toByte() }
        controller.videoFile(sessionId).writeBytes(bytes)
        store.save(store.load(sessionId)!!.copy(stopReason = StopReason.USER, stopRequestedAtUtcMs = System.currentTimeMillis()))
        val now = System.currentTimeMillis()
        outcomeCalls.set(0)
        controller.onRecordingFinished(
            sessionId,
            RecordingResult(30, 1_000_000L, 21_000_000L, now - 20_000L, now - 1_000L, now, System.nanoTime()),
            failure = null,
        )
        return Triple(controller, sessionId, bytes)
    }

    private fun settleUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return true
            Thread.sleep(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return condition()
    }

    // --- Tri-state classification in VideoValidation itself ---

    @Test
    fun `timeout after a readable first sample is inconclusive and releases the extractor`() {
        val file = File(app.cacheDir, "timeout-video.mp4").apply { writeBytes(ByteArray(1024) { 1 }) }
        ControllableMediaExtractorShadow.tracks = listOf(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280))
        val sampleIndex = AtomicInteger(0)
        val baseElapsed = SystemClock.elapsedRealtime()
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            buffer.put(ByteArray(256))
            256
        }
        ControllableMediaExtractorShadow.advanceBehavior = {
            val next = sampleIndex.incrementAndGet()
            if (next >= 1) {
                // Simulate a slow device where the scan passes its 15-second wall budget after sample 1.
                ShadowSystemClock.advanceBy(Duration.ofMillis(16_000L))
            }
            true
        }
        ControllableMediaExtractorShadow.sampleTimeSupplier = { sampleIndex.get() * 33_333L }

        try {
            val result = VideoValidation.validate(file, expectedSizeBytes = 1024L, expectedFrameCount = 10)
            assertTrue("Timeout must be Inconclusive, was $result", result is VideoValidationResult.Inconclusive)
            assertFalse("Boolean availability helper stays false on Inconclusive", VideoValidation.hasVideoTrack(file, 1024L, 10))
            assertTrue("Extractor must be released", ControllableMediaExtractorShadow.released.get() >= 1)
            assertTrue("Time must have advanced past budget", SystemClock.elapsedRealtime() - baseElapsed >= 15_000L)
        } finally {
            ControllableMediaExtractorShadow.advanceBehavior = { false }
            ShadowSystemClock.reset()
        }
    }

    @Test
    fun `temporary io failure and resource limit are inconclusive while premature eof and bad size are invalid`() {
        val file = File(app.cacheDir, "tri-state-video.mp4").apply { writeBytes(ByteArray(1024) { 1 }) }
        ControllableMediaExtractorShadow.tracks = listOf(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280))

        // 1. Temporary I/O failure on a later sample.
        ControllableMediaExtractorShadow.sampleBehavior = { throw IOException("Temporary disk read error") }
        assertTrue(VideoValidation.validate(file, 1024L, 10) is VideoValidationResult.Inconclusive)

        // 2. Resource limit (OutOfMemoryError) during sample read.
        ControllableMediaExtractorShadow.sampleBehavior = { throw OutOfMemoryError("simulated limit") }
        assertTrue(VideoValidation.validate(file, 1024L, 10) is VideoValidationResult.Inconclusive)

        // 3. Ambiguous extractor IllegalStateException.
        ControllableMediaExtractorShadow.sampleBehavior = { throw IllegalStateException("extractor state lost") }
        assertTrue(VideoValidation.validate(file, 1024L, 10) is VideoValidationResult.Inconclusive)

        // 4. Conclusive premature EOF (0 or -1 sample bytes).
        ControllableMediaExtractorShadow.sampleBehavior = { -1 }
        assertTrue(VideoValidation.validate(file, 1024L, 10) is VideoValidationResult.Invalid)

        // 5. Conclusive size mismatch.
        assertTrue(VideoValidation.validate(file, 4096L, 10) is VideoValidationResult.Invalid)

        // 6. Valid short media (1 sample matching expectedFrameCount = 1 and clean EOF).
        val cursor = AtomicInteger(0)
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            buffer.put(ByteArray(64))
            64
        }
        ControllableMediaExtractorShadow.advanceBehavior = { cursor.incrementAndGet() < 1 }
        ControllableMediaExtractorShadow.sampleTimeSupplier = { if (cursor.get() <= 1) 0L else -1L }
        // reachedCleanEnd makes sampleTime -1 after advance returns false.
        assertEquals(VideoValidationResult.Valid, VideoValidation.validate(file, 1024L, 1))

        // 7. Legacy unknown size & frame count.
        assertEquals(VideoValidationResult.Valid, VideoValidation.validate(file, 0L, 0))
        assertEquals(
            "Every opened extractor must be released",
            ControllableMediaExtractorShadow.opened.get(),
            ControllableMediaExtractorShadow.released.get(),
        )
    }

    // --- Finalization path: inconclusive check never deletes or zeroes metadata ---

    @Test
    fun `inconclusive validation at close preserves bytes and metadata and blocks partial export until retry succeeds`() {
        val (controller, sessionId, bytes) = finishWithOutcome(VideoValidationResult.Inconclusive("simulated timeout"))

        assertTrue(
            "Video bytes must survive byte-for-byte",
            store.videoFile(sessionId).isFile && store.videoFile(sessionId).readBytes().contentEquals(bytes),
        )
        val held = store.load(sessionId)!!
        assertEquals("Metadata byte count must not be zeroed", bytes.size.toLong(), held.videoSizeBytes)
        assertEquals("Frame count must not be zeroed", 30, held.frameCount)
        assertFalse("Session must not stay stuck in an active state", held.state.isActive)
        assertEquals(SessionState.INCOMPLETE, held.state)
        assertEquals(SessionController.VIDEO_CHECK_INCONCLUSIVE_DETAIL, held.reportFailure)
        assertNotNull("A recoverable reason must be recorded", held.reportFailure)
        assertTrue("Retry must have been scheduled", scheduler.pendingCount > 0)

        // Explicit Share before recovery: throws, does not delete video, does not create a complete ZIP.
        var exportError: SessionExportException? = null
        try {
            controller.sharePackage(held)
            fail("Export must not succeed while video validation is inconclusive")
        } catch (exception: SessionExportException) {
            exportError = exception
        }
        assertNotNull(exportError)
        assertTrue(store.videoFile(sessionId).readBytes().contentEquals(bytes))
        assertFalse("No complete ZIP may be produced for an unchecked video", store.tmpZipExists(sessionId))

        // Recovery: video becomes readable; the explicit retry path (Build report / controller retry) completes it.
        outcomeRef.set(VideoValidationResult.Valid)
        controller.buildReport(sessionId)
        scheduler.runAll()
        assertTrue(
            "Session must complete normally after a later successful check",
            settleUntil { store.load(sessionId)?.state == SessionState.READY && store.load(sessionId)?.reportFailure == null },
        )
        assertTrue(store.videoFile(sessionId).readBytes().contentEquals(bytes))
        assertTrue("Report JSON must exist once recovered", store.reportFile(sessionId).isFile)
        val report = JSONObject(store.reportFile(sessionId).readText())
        assertEquals("READY", report.getJSONObject("session").getString("state"))
        assertEquals("screen.mp4", report.getJSONObject("files").getString("video"))

        val zipFile = controller.sharePackage(store.load(sessionId)!!)
        assertTrue(zipFile.isFile)
        ZipFile(zipFile).use { zip ->
            assertEquals(
                setOf("network.har", "report.json", "screen.mp4"),
                zip.entries().asSequence().map { it.name }.toSet(),
            )
            assertArrayEquals(bytes, zip.getInputStream(zip.getEntry("screen.mp4")).readBytes())
        }
        assertEquals("Notifications must fire only once the recovered session is truly ready", listOf(sessionId), notificationsOf(controller).reportNotifications)
    }

    @Test
    fun `bounded automatic retries eventually recover without explicit user action`() {
        val (controller, sessionId, bytes) = finishWithOutcome(VideoValidationResult.Inconclusive("slow scan"))
        assertEquals(SessionState.INCOMPLETE, store.load(sessionId)!!.state)
        assertTrue(notificationsOf(controller).reportNotifications.isEmpty())

        // Turn valid and let scheduled automatic retries run.
        outcomeRef.set(VideoValidationResult.Valid)
        scheduler.runAll()

        assertTrue(
            "Automatic retry must recover the session to READY",
            settleUntil { store.load(sessionId)?.state == SessionState.READY && store.load(sessionId)?.reportFailure == null },
        )
        assertTrue(store.videoFile(sessionId).readBytes().contentEquals(bytes))
        val zipFile = controller.sharePackage(store.load(sessionId)!!)
        ZipFile(zipFile).use { zip ->
            assertNotNull(zip.getEntry("screen.mp4"))
        }
    }

    // --- Startup recovery path: restart with an inconclusive marker ---

    @Test
    fun `startup recovery preserves inconclusive video across process restarts and recovers later`() {
        // First process closes the session while the check is inconclusive.
        val (first, sessionId, bytes) = finishWithOutcome(VideoValidationResult.Inconclusive("startup timeout"))
        assertTrue(store.videoFile(sessionId).readBytes().contentEquals(bytes))
        scheduler.clear()

        // Process restart: the new controller re-reads disk during startup while the video is still Inconclusive.
        outcomeRef.set(VideoValidationResult.Inconclusive("still slow after restart"))
        val restarted = newController(useInjectedOutcome = true)
        restarted.recoverInterruptedSessions()

        assertTrue(
            "Startup check must finish without crashing",
            settleUntil { outcomeCalls.get() >= 1 && scheduler.pendingCount >= 0 && store.load(sessionId)?.state != SessionState.FINALIZING },
        )
        assertTrue("Startup must never delete a video whose check is inconclusive", store.videoFile(sessionId).isFile)
        assertTrue(store.videoFile(sessionId).readBytes().contentEquals(bytes))
        val afterStartup = store.load(sessionId)!!
        assertEquals(bytes.size.toLong(), afterStartup.videoSizeBytes)
        assertEquals(30, afterStartup.frameCount)
        assertFalse("Session must not be left in an active/stuck state after restart", afterStartup.state.isActive)
        assertTrue(notificationsOf(restarted).reportNotifications.isEmpty())
        assertFalse(store.tmpZipExists(sessionId))

        // Export during the inconclusive window also refuses non-destructively.
        var threw = false
        try {
            restarted.sharePackage(afterStartup)
        } catch (exception: SessionExportException) {
            threw = true
        }
        assertTrue("Export must fail cleanly while inconclusive", threw)
        assertTrue(store.videoFile(sessionId).readBytes().contentEquals(bytes))

        // Later successful check via explicit retry on the restarted controller.
        outcomeRef.set(VideoValidationResult.Valid)
        scheduler.clear()
        restarted.buildReport(sessionId)
        scheduler.runAll()
        assertTrue(
            "Session recovers to READY after restart",
            settleUntil { store.load(sessionId)?.let { it.state == SessionState.READY && it.reportFailure == null } == true },
        )
        ZipFile(restarted.sharePackage(store.load(sessionId)!!)).use { zip ->
            assertEquals(setOf("network.har", "report.json", "screen.mp4"), zip.entries().asSequence().map { it.name }.toSet())
        }
    }

    // --- Genuinely truncated media (Invalid) still reconciles to degraded INCOMPLETE without partial ZIP ---

    @Test
    fun `conclusively invalid video is still degraded to incomplete and exported without video`() {
        val (controller, sessionId, _) = finishWithOutcome(VideoValidationResult.Invalid("conclusive truncation"))

        assertFalse("Conclusively broken video must be deleted", store.videoFile(sessionId).exists())
        assertTrue(
            "Session must settle to an exportable INCOMPLETE record",
            settleUntil {
                val record = store.load(sessionId)
                record != null && record.state == SessionState.INCOMPLETE && record.reportFailure == null &&
                    store.reportFile(sessionId).isFile
            },
        )
        val stored = store.load(sessionId)!!
        assertEquals(0L, stored.videoSizeBytes)
        val zipFile = controller.sharePackage(stored)
        ZipFile(zipFile).use { zip ->
            assertEquals(setOf("network.har", "report.json"), zip.entries().asSequence().map { it.name }.toSet())
        }
    }

    // --- Non-destructive export and single-scan-per-operation checks ---

    @Test
    fun `inconclusive during export of a stored ready session never deletes media or returns a zip`() {
        val (controller, sessionId, bytes) = finishWithOutcome(VideoValidationResult.Valid)
        assertEquals(SessionState.READY, await { store.load(sessionId)?.takeIf { it.state == SessionState.READY } }?.state)
        outcomeCalls.set(0)
        outcomeRef.set(VideoValidationResult.Inconclusive("export-time I/O hiccup"))

        val staleHandle = store.load(sessionId)!!
        var threw = false
        try {
            controller.sharePackage(staleHandle)
        } catch (exception: SessionExportException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue("Ready video must survive a failed export", store.videoFile(sessionId).readBytes().contentEquals(bytes))

        // Once validation succeeds, export works normally again with a single video scan.
        outcomeRef.set(VideoValidationResult.Valid)
        outcomeCalls.set(0)
        controller.buildReport(sessionId)
        scheduler.runAll()
        val recovered = await { store.load(sessionId)?.takeIf { it.state == SessionState.READY && it.reportFailure == null } }
        outcomeCalls.set(0)
        val zipFile = controller.sharePackage(recovered)
        assertEquals("Export must scan the video once, not repeatedly", 1, outcomeCalls.get())
        assertTrue(zipFile.isFile)
    }

    @Test
    fun `max sample buffer exhaustion during export preserves bytes and metadata until retry succeeds`() {
        val cursor = AtomicInteger(0)
        var lastOpened = -1
        fun resetCursorIfNewExtractor() {
            val currentOpened = ControllableMediaExtractorShadow.opened.get()
            if (currentOpened != lastOpened) {
                lastOpened = currentOpened
                cursor.set(0)
            }
        }
        ControllableMediaExtractorShadow.tracks = listOf(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1080, 1920),
        )
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            resetCursorIfNewExtractor()
            buffer.put(ByteArray(64))
            64
        }
        ControllableMediaExtractorShadow.advanceBehavior = {
            cursor.incrementAndGet() < 30
        }
        ControllableMediaExtractorShadow.sampleTimeSupplier = {
            if (cursor.get() < 30) cursor.get() * 33_333L else -1L
        }

        val (controller, sessionId, bytes) = finishWithOutcome(VideoValidationResult.Valid, useInjectedOutcome = false)
        val ready = await { store.load(sessionId)?.takeIf { it.state == SessionState.READY } }
        assertEquals(SessionState.READY, ready.state)

        // Simulate hitting the 16 MiB sample buffer ceiling after resizing during a destructive export call.
        val seenCapacities = ArrayList<Int>()
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            seenCapacities.add(buffer.capacity())
            throw IllegalArgumentException("Sample exceeds buffer capacity ${buffer.capacity()}")
        }
        var exportError: SessionExportException? = null
        try {
            controller.sharePackage(ready)
        } catch (exception: SessionExportException) {
            exportError = exception
        }
        assertNotNull("Export must fail when sample buffer ceiling is exhausted", exportError)
        assertEquals(listOf(4 * 1024 * 1024, 16 * 1024 * 1024), seenCapacities)
        assertTrue("Video bytes must be preserved on buffer exhaustion", store.videoFile(sessionId).isFile && store.videoFile(sessionId).readBytes().contentEquals(bytes))
        val afterFailedExport = store.load(sessionId)!!
        assertEquals("Metadata byte count must not be zeroed", bytes.size.toLong(), afterFailedExport.videoSizeBytes)
        assertEquals("Frame count must not be zeroed", 30, afterFailedExport.frameCount)
        assertFalse("No ZIP may be produced when validation is inconclusive", store.tmpZipExists(sessionId))

        // Later successful retry allows sharing the complete package with screen.mp4.
        lastOpened = -1
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            resetCursorIfNewExtractor()
            buffer.put(ByteArray(64))
            64
        }
        controller.buildReport(sessionId)
        scheduler.runAll()
        val recovered = await { store.load(sessionId)?.takeIf { it.state == SessionState.READY && it.reportFailure == null } }
        val zipFile = controller.sharePackage(recovered)
        ZipFile(zipFile).use { zip ->
            assertEquals(setOf("network.har", "report.json", "screen.mp4"), zip.entries().asSequence().map { it.name }.toSet())
            assertArrayEquals(bytes, zip.getInputStream(zip.getEntry("screen.mp4")).readBytes())
        }
    }

    private fun SessionStore.tmpZipExists(sessionId: String): Boolean {
        val tmpDir = app.cacheDir
        return tmpDir.listFiles().orEmpty().any { it.name.contains(sessionId) && it.name.endsWith(".zip") }
    }
}
