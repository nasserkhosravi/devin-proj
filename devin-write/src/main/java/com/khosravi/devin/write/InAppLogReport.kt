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
        val (suffix, mimeType) = when {
            preset.separateTagFiles -> ".zip" to "application/zip"
            preset.format == LogReportFormat.JSONL -> ".jsonl" to "text/plain"
            else -> ".json" to "application/json"
        }
        val file = File.createTempFile("devin-report-", suffix, dir)
        try {
            val db = DevinDB.getInAppInstance(context).openHelper.readableDatabase
            val appId = context.packageName
            val tags = preset.tagWhitelist.toSet()
            val from = preset.upToDays?.let { now - TimeUnit.DAYS.toMillis(it.toLong()) }
            val config = JSONObject()
                .put("id", "report_problem")
                .put("tagWhitelist", tags.toString())
                .put("withSeparationTagFiles", preset.separateTagFiles)
                .put("upToDaysNumber", preset.upToDays ?: JSONObject.NULL)
                .put("format", preset.format.name.lowercase())
            val versionName = context.packageManager.getPackageInfo(appId, 0).versionName.orEmpty()
            if (preset.separateTagFiles) {
                val query: (String?) -> android.database.Cursor? = { tag ->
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
                }
                val exportTags = tags.ifEmpty { readTags(db, appId, from) }
                val includeIndex = tags.isEmpty()
                if (preset.format == LogReportFormat.JSONL) {
                    LogArchive.writeJsonlZip(file, exportTags, includeIndex, appId, query)
                } else {
                    LogArchive.write(file, exportTags, includeIndex, appId, versionName, config, query)
                }
            } else {
                val args = mutableListOf<Any>(appId)
                val conditions = buildList {
                    add("${LogTable.COLUMN_CLIENT_ID} = ?")
                    from?.let { add("${LogTable.COLUMN_DATE} >= ?"); args.add(it) }
                    if (tags.isNotEmpty()) {
                        val placeholders = tags.joinToString(",") { "?" }
                        add("${LogTable.COLUMN_TAG} IN ($placeholders)")
                        args.addAll(tags)
                    }
                }
                val cursor = db.query(
                    "SELECT * FROM ${LogTable.TABLE_NAME} WHERE ${conditions.joinToString(" AND ")} " +
                        "ORDER BY ${LogTable.COLUMN_DATE} DESC, ${LogTable.COLUMN_ID} DESC",
                    args.toTypedArray(),
                )
                cursor.use {
                    if (preset.format == LogReportFormat.JSONL) {
                        LogArchive.writeJsonl(file, appId, it)
                    } else {
                        LogArchive.writeSingleJson(file, appId, versionName, config, it)
                    }
                }
            }
            val uri = FileProvider.getUriForFile(context, DevinReportFileProvider.authority(context), file)
            return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = mimeType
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
