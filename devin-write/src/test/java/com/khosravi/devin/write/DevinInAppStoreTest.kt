package com.khosravi.devin.write

import android.content.Context
import android.content.pm.ProviderInfo
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.read.DevinUriHelper
import com.khosravi.devin.write.room.DevinDB
import com.khosravi.devin.write.testing.DevinTestFixture
import com.khosravi.devin.write.testing.DevinTestFixture.WRITE_TIMEOUT_MS
import com.khosravi.devin.write.testing.DevinTestFixture.onWorker
import com.khosravi.devin.write.testing.DevinTestFixture.toLogRows
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
class DevinInAppStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authority get() = "${context.packageName}.devin"

    @Before
    fun setUp() {
        resetAll()
        shadowOf(context.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = this@DevinInAppStoreTest.authority
            packageName = context.packageName
            name = DevinInAppContentProvider::class.java.name
            exported = false
        })
        Robolectric.setupContentProvider(DevinInAppContentProvider::class.java, authority)
        val reportInfo = ProviderInfo().apply {
            authority = "${context.packageName}.devin.reports"
            packageName = context.packageName
            name = DevinReportFileProvider::class.java.name
            exported = false
            grantUriPermissions = true
            metaData = android.os.Bundle().apply {
                putInt("android.support.FILE_PROVIDER_PATHS", R.xml.devin_report_paths)
            }
        }
        shadowOf(context.packageManager).addOrUpdateProvider(reportInfo)
        Robolectric.buildContentProvider(DevinReportFileProvider::class.java).create(reportInfo)
    }

    @After
    fun tearDown() = resetAll()

    private fun resetAll() {
        DevinTestFixture.resetSingletons()
        val field = DevinDB::class.java.getDeclaredField("inAppInstance").apply { isAccessible = true }
        (field.get(null) as DevinDB?)?.close()
        field.set(null, null)
    }

    private fun initLocalOnly() {
        onWorker {
            DevinTool.init(context, isEnable = true, inAppStore = InAppStoreConfig(mirrorToPresenter = false))
        }
    }

    private fun localLogs() = onWorker {
        val uri = DevinUriHelper.getLogListUri(context.packageName).buildUpon().authority(authority).build()
        context.contentResolver.query(uri, null, null, null, null)!!.use { it.toLogRows() }
    }

    private fun logAndFlush(tag: String, value: String) {
        val tool = DevinTool.get()!!
        onWorker { tool.logger!!.info(tag, value) }
        tool.connectPlugin { (it as LogCore).awaitPendingWrites(WRITE_TIMEOUT_MS) }
    }

    @Test
    fun `logs are stored in the app's own store without a presenter`() {
        initLocalOnly()

        logAndFlush("net", "hello")

        val rows = localLogs()
        assertEquals(listOf("hello"), rows.map { it.value })
        assertEquals("net", rows.single().tag)
        assertEquals(false, DevinTool.get()!!.isProviderInstalled())
    }

    @Test
    fun `init fails when the in-app provider is exported`() {
        shadowOf(context.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = this@DevinInAppStoreTest.authority
            packageName = context.packageName
            name = DevinInAppContentProvider::class.java.name
            exported = true
        })
        try {
            DevinTool.init(context, isEnable = true, inAppStore = InAppStoreConfig())
            fail("Expected the missing provider to be reported")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun `prepareLogReport builds a share chooser with a zip of the logs`() {
        initLocalOnly()
        logAndFlush("crash", "boom")
        logAndFlush("other", "ignored")

        val chooser = runBlocking { DevinTool.get()!!.prepareLogReport(LogReportPreset(setOf("crash"))) }

        assertNotNull(chooser)
        assertEquals(android.content.Intent.ACTION_CHOOSER, chooser!!.action)
        val send = chooser.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)!!
        assertEquals("application/zip", send.type)
        val uri = send.getParcelableExtra<android.net.Uri>(android.content.Intent.EXTRA_STREAM)!!
        val names = mutableListOf<String>()
        ZipInputStream(context.contentResolver.openInputStream(uri)!!).use { zip ->
            generateSequence { zip.nextEntry }.forEach { names.add(it.name) }
        }
        assertEquals(listOf("crash.json"), names)
    }

    @Test
    fun `init fails when the report file provider lacks paths metadata`() {
        shadowOf(context.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = DevinReportFileProvider.authority(context)
            packageName = context.packageName
            name = DevinReportFileProvider::class.java.name
            exported = false
            grantUriPermissions = true
            metaData = null
        })
        try {
            DevinTool.init(context, isEnable = true, inAppStore = InAppStoreConfig())
            fail("Expected the misconfigured report file provider to be reported")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun `prepareLogReport with upToDays and empty whitelist omits tags with only older logs`() {
        initLocalOnly()
        onWorker {
            val db = DevinDB.getInAppInstance(context)
            val now = System.currentTimeMillis()
            val threeDaysAgo = now - java.util.concurrent.TimeUnit.DAYS.toMillis(3)
            db.logDao().insert(
                com.khosravi.devin.write.room.LogTable(0, "old_tag", "stale", threeDaysAgo, null, context.packageName, null)
            )
            db.logDao().insert(
                com.khosravi.devin.write.room.LogTable(0, "fresh_tag", "recent", now, null, context.packageName, null)
            )
        }

        val chooser = runBlocking { DevinTool.get()!!.prepareLogReport(LogReportPreset(upToDays = 1)) }!!
        val send = chooser.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)!!
        val uri = send.getParcelableExtra<android.net.Uri>(android.content.Intent.EXTRA_STREAM)!!
        val names = mutableListOf<String>()
        ZipInputStream(context.contentResolver.openInputStream(uri)!!).use { zip ->
            generateSequence { zip.nextEntry }.forEach { names.add(it.name) }
        }
        assertEquals(listOf("fresh_tag.json", "index.json"), names)
    }

    @Test
    fun `prepareLogReport returns null when the in-app store is not enabled`() {
        DevinTestFixture.registerProvider()
        onWorker { DevinTool.init(context, true, null, emptyList()) }

        assertNull(runBlocking { DevinTool.get()!!.prepareLogReport(LogReportPreset()) })
    }
}
