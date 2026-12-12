package com.khosravi.devin.present.core.ext

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.appcompat.app.AppCompatActivity
import com.khosravi.devin.present.R
import com.khosravi.devin.present.formatter.TextualReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

fun Context.createCacheShareFile(textualReport: TextualReport): Uri {
    val file = tmpFileForCache(textualReport.fileName)
    file.printWriter().use { out ->
        out.print(textualReport.content)
    }
    return toUriByFileProvider(file)
}

fun AppCompatActivity.createFlowForExportFileIntentResult(content: String, activityResult: ActivityResult): Flow<Unit> {
    val returnedIntent = activityResult.data
    val uriData = returnedIntent?.data
    if (activityResult.resultCode == AppCompatActivity.RESULT_OK && returnedIntent != null && uriData != null) {
        return flowOf(uriData)
            .flowOn(Dispatchers.Default)
            .map { contentResolver.writeTextToUri(uriData, content) }
            .flowOn(Dispatchers.Main)
            .onEach { uriWriteResult ->
                val msg = if (uriWriteResult) getString(R.string.msg_save_done)
                else getString(R.string.error_msg_something_went_wrong)
                Toast.makeText(this@createFlowForExportFileIntentResult, msg, Toast.LENGTH_LONG).show()
            }.map { Unit }
    }
    return emptyFlow()
}

fun createZipFileNameForExport(dateData: String) = "Devin_${dateData}.zip"

fun createJsonFileNameForExport(dateData: String) = "Devin_${dateData}.json"
