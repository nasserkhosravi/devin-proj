package com.khosravi.devin.write

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.sqlite.db.SupportSQLiteDatabase
import com.khosravi.devin.write.room.DevinDB
import com.khosravi.devin.write.room.LogTable
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

internal object InAppLogReport {
    fun prepare(context: Context, preset: LogReportPreset): Intent {
        val dir = File(context.cacheDir, "devin-reports")
        check(dir.isDirectory || dir.mkdirs() || dir.isDirectory)
        val now = System.currentTimeMillis()
        val staleBefore = now - TimeUnit.DAYS.toMillis(1)
        dir.listFiles()?.filter { it.lastModified() < staleBefore }?.forEach { it.delete() }
        val file = File.createTempFile("devin-report-", ".zip", dir)
        try {
            val db = DevinDB.getInAppInstance(context).openHelper.readableDatabase
            val appId = context.packageName
            val tags = preset.tagWhitelist.toSet()
            val from = preset.upToDays?.let { now - TimeUnit.DAYS.toMillis(it.toLong()) }
            val config = JSONObject()
                .put("id", "report_problem")
                .put("tagWhitelist", tags.toString())
                .put("withSeparationTagFiles", true)
                .put("upToDaysNumber", preset.upToDays ?: JSONObject.NULL)
            LogArchive.write(
                file, tags.ifEmpty { readTags(db, appId, from) }, tags.isEmpty(),
                appId, context.packageManager.getPackageInfo(appId, 0).versionName.orEmpty(),
                config, query = { tag ->
                    val args = mutableListOf<Any>(appId)
                    val conditions = buildList {
                        add("${LogTable.COLUMN_CLIENT_ID} = ?")
                        from?.let { add("${LogTable.COLUMN_DATE} >= ?"); args.add(it) }
                        tag?.let { add("${LogTable.COLUMN_TAG} = ?"); args.add(it) }
                    }
                    db.query(
                        "SELECT * FROM ${LogTable.TABLE_NAME} WHERE ${conditions.joinToString(" AND ")} " +
                            "ORDER BY ${LogTable.COLUMN_DATE} DESC, ${LogTable.COLUMN_ID} DESC",
                        args.toTypedArray(),
                    )
                },
            )
            val uri = FileProvider.getUriForFile(context, DevinReportFileProvider.authority(context), file)
            return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("Devin report", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, null)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    private fun readTags(db: SupportSQLiteDatabase, appId: String, from: Long?): Set<String> {
        val args = mutableListOf<Any>(appId)
        val where = buildString {
            append("${LogTable.COLUMN_CLIENT_ID} = ?")
            from?.let {
                append(" AND ${LogTable.COLUMN_DATE} >= ?")
                args.add(it)
            }
        }
        return db.query(
            "SELECT DISTINCT ${LogTable.COLUMN_TAG} FROM ${LogTable.TABLE_NAME} " +
                "WHERE $where ORDER BY ${LogTable.COLUMN_TAG}",
            args.toTypedArray(),
        ).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
    }
}
