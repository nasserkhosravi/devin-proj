package com.khosravi.devin.write

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.write.room.ClientTable
import com.khosravi.devin.write.room.DevinDB
import com.khosravi.devin.write.room.LogTable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class RetentionCleanerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var db: DevinDB
    private lateinit var filesDir: File
    private val now = 10L * 24 * 60 * 60 * 1000
    private val day = TimeUnit.DAYS.toMillis(1)

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), DevinDB::class.java)
            .allowMainThreadQueries()
            .build()
        filesDir = folder.newFolder()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun cleaner() = RetentionCleaner(db.openHelper.writableDatabase, filesDir) { now }

    private fun log(clientId: String, date: Long) =
        db.logDao().insert(LogTable(0, "tag", "v", date, null, clientId, null))

    private fun dates(clientId: String): List<Long> = db.openHelper.readableDatabase.query(
        "SELECT ${LogTable.COLUMN_DATE} FROM ${LogTable.TABLE_NAME} WHERE ${LogTable.COLUMN_CLIENT_ID} = ? ORDER BY ${LogTable.COLUMN_DATE}",
        arrayOf<Any>(clientId),
    ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }

    @Test
    fun `deletes logs older than the max age and keeps newer ones`() {
        log("a", now - 3 * day)
        log("a", now - day - 1)
        log("a", now - day + 1)
        log("a", now)

        val result = cleaner().trim(maxAgeDays = 1, maxCountPerClient = null, lastVacuumAt = now)

        assertEquals(2, result.deletedRows)
        assertEquals(listOf(now - day + 1, now), dates("a"))
    }

    @Test
    fun `count cap keeps the newest logs per client`() {
        listOf(1L, 2L, 3L, 4L).forEach { log("a", now - it) }
        log("b", now - 1)

        val result = cleaner().trim(maxAgeDays = 5, maxCountPerClient = 2, lastVacuumAt = now)

        assertEquals(2, result.deletedRows)
        assertEquals(listOf(now - 2, now - 1), dates("a"))
        assertEquals(1, dates("b").size)
    }

    @Test
    fun `nothing is deleted when logs are within limits`() {
        log("a", now)

        val result = cleaner().trim(maxAgeDays = 1, maxCountPerClient = 10, lastVacuumAt = now)

        assertEquals(0, result.deletedRows)
        assertEquals(0, result.deletedContentDirs)
        assertFalse(result.vacuumed)
    }

    @Test
    fun `sweeps content dirs of deleted logs only`() {
        db.clientDao().put(ClientTable("a", null))
        val keptId = log("a", now)
        val deletedId = log("a", now - 3 * day)
        val kept = File(filesDir, "a/$keptId").apply { mkdirs() }
        val gone = File(filesDir, "a/$deletedId").apply { mkdirs(); File(this, "content").writeText("x") }

        val result = cleaner().trim(maxAgeDays = 1, maxCountPerClient = null, lastVacuumAt = now)

        assertEquals(1, result.deletedContentDirs)
        assertTrue(kept.exists())
        assertFalse(gone.exists())
    }
}
