package com.khosravi.devin.present.ui.http

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.app.ShareCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.khosravi.devin.present.core.ext.MIME_APP_JSON
import com.khosravi.devin.present.R
import com.khosravi.devin.present.analytics.Analytics
import com.khosravi.devin.present.arch.applyEdgeToEdge
import com.khosravi.devin.present.core.ext.createCacheShareFile
import com.khosravi.devin.present.core.ext.createFlowForExportFileIntentResult
import com.khosravi.devin.present.core.ext.createJsonFileNameForExport
import com.khosravi.devin.present.data.LogId
import com.khosravi.devin.present.data.http.HttpLogDetailData
import com.khosravi.devin.present.date.CalendarProxy
import com.khosravi.devin.present.di.ViewModelFactory
import com.khosravi.devin.present.di.getAppComponent
import com.khosravi.devin.present.formatter.HttpCurlBuilder
import com.khosravi.devin.present.formatter.InterAppJsonConverter
import com.khosravi.devin.present.formatter.TextualReport
import com.khosravi.devin.present.core.ext.getLongExtraOrFail
import com.khosravi.devin.present.core.ext.sendOrShareFileIntent
import com.khosravi.devin.present.core.ext.setClipboardSafe
import com.khosravi.devin.present.uikit.layout.DevinScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okio.Source
import okio.buffer
import javax.inject.Inject


class HttpLogDetailActivity : AppCompatActivity() {

    @Inject
    lateinit var vmFactory: ViewModelFactory

    @Inject
    lateinit var calendar: CalendarProxy

    private val viewModel by lazy {
        ViewModelProvider(this, vmFactory)[HttpDetailViewModel::class.java]
    }

    // Registered unconditionally in onCreate so the result is delivered after a recreation too.
    private lateinit var saveIntentLauncher: ActivityResultLauncher<Intent>

    private var pendingSave: HttpDetailAction? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyEdgeToEdge()
        getAppComponent().inject(this)

        pendingSave = savedInstanceState?.getString(KEY_PENDING_SAVE)
            ?.let { name -> HttpDetailAction.entries.firstOrNull { it.name == name } }

        val logId = LogId(intent.getLongExtraOrFail(KEY_LOG_ID))

        saveIntentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            onSaveFileIntentResult(it)
        }

        setContent {
            DevinScreen {
                val data by viewModel.detailData.collectAsState()
                val isLoadFailed by viewModel.isLoadFailed.collectAsState()
                HttpLogDetailScreen(
                    data = data,
                    isLoadFailed = isLoadFailed,
                    calendar = calendar,
                    onAction = ::onAction,
                    onCopyText = ::copyTextToClipboard,
                )
            }
        }
        // No-op after a configuration change: the ViewModel keeps the already loaded detail.
        if (viewModel.detailData.value == null) {
            viewModel.fetchHttpLogDetail(this, logId)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_SAVE, pendingSave?.name)
    }

    private fun requestSaveFile(action: HttpDetailAction, title: String) {
        val detailData = viewModel.detailData.value ?: return
        if (action == HttpDetailAction.SaveResponseContent && detailData.responseBody == null) {
            Toast.makeText(this, getString(R.string.msg_response_null), Toast.LENGTH_SHORT).show()
            return
        }
        pendingSave = action
        val intent = when (action) {
            HttpDetailAction.SaveResponseContent -> viewModel.createIntentForResponseBodySave(detailData)
            else -> viewModel.createIntentForSave()
        }
        saveIntentLauncher.launch(Intent.createChooser(intent, title))
    }

    private fun buildCURL(data: HttpLogDetailData): Flow<String> {
        fun Source.toUtf8Content() =
            this.buffer()
                .use(okio.BufferedSource::readUtf8)

        return flowOf(data).flowOn(Dispatchers.Default).map {
            HttpCurlBuilder.toBuffer(data.harRequest).toUtf8Content()
        }
    }

    private fun buildAndShareCURL(data: HttpLogDetailData) {
        lifecycleScope.launch {
            buildCURL(data).flowOn(Dispatchers.Main).collect { content ->
                val intent = ShareCompat.IntentBuilder(this@HttpLogDetailActivity)
                    .setType("text/plain")
                    .setChooserTitle(getString(R.string.share_curl_command))
                    .setText(content)
                    .createChooserIntent()
                startActivity(intent)
            }
        }
    }

    private fun buildAndCopyCURL(data: HttpLogDetailData) {
        lifecycleScope.launch {
            buildCURL(data).flowOn(Dispatchers.Main).collect { content -> copyTextToClipboard(content) }
        }
    }

    private fun shareHarAsJsonFile(data: HttpLogDetailData) {
        lifecycleScope.launch {
            toSharableContent(data)
                .flowOn(Dispatchers.Main)
                .map {
                    val fileName = createJsonFileNameForExport(calendar.getFormattedCurrentDateTime())
                    val textualReport = TextualReport(fileName, it)
                    createCacheShareFile(textualReport)
                }
                .map { sendOrShareFileIntent(it, MIME_APP_JSON) }
                .collect {
                    startActivity(Intent.createChooser(it, getString(R.string.title_of_share)))
                }
        }
    }

    private fun copyHarToClipboard(data: HttpLogDetailData) {
        lifecycleScope.launch {
            toSharableContent(data)
                .flowOn(Dispatchers.Main)
                .collect { content -> copyTextToClipboard(content) }
        }
    }

    private fun toSharableContent(data: HttpLogDetailData): Flow<String> {
        return flow {
            val harEntryJson = data.getHarEntryAsGsonJsonObject()
            emit(InterAppJsonConverter.exportHARContent(harEntryJson, viewModel.getSelectedClientId()!!))
        }.flowOn(Dispatchers.Default)
    }

    private fun onSaveFileIntentResult(activityResult: ActivityResult) {
        val data = viewModel.detailData.value ?: return
        when (pendingSave) {
            HttpDetailAction.SaveResponseContent -> {
                val body = data.responseBody ?: return
                lifecycleScope.launch { createFlowForExportFileIntentResult(body, activityResult).collect {} }
            }
            else -> lifecycleScope.launch {
                toSharableContent(data).flatMapConcat { createFlowForExportFileIntentResult(it, activityResult) }.collect {}
            }
        }
        pendingSave = null
    }

    private fun onAction(action: HttpDetailAction) {
        val detailData = viewModel.detailData.value ?: return
        Analytics.httpDetailAction(actionName(action))
        when (action) {
            HttpDetailAction.ShareHarJson -> shareHarAsJsonFile(detailData)
            HttpDetailAction.ShareCurl -> buildAndShareCURL(detailData)
            HttpDetailAction.CopyHar -> copyHarToClipboard(detailData)
            HttpDetailAction.CopyCurl -> buildAndCopyCURL(detailData)
            HttpDetailAction.CopyResponseContent -> copyBodyToClipboard(detailData.responseBody)
            HttpDetailAction.CopyRequestContent -> copyBodyToClipboard(detailData.requestBody)
            HttpDetailAction.SaveHarJson -> requestSaveFile(action, getString(R.string.menu_http_save_har_as_json))
            HttpDetailAction.SaveResponseContent -> requestSaveFile(action, getString(R.string.menu_http_save_response_content))
        }
    }

    private fun actionName(action: HttpDetailAction): String = when (action) {
        HttpDetailAction.ShareHarJson -> "share_har"
        HttpDetailAction.ShareCurl -> "share_curl"
        HttpDetailAction.CopyHar -> "copy_har"
        HttpDetailAction.CopyCurl -> "copy_curl"
        HttpDetailAction.CopyResponseContent -> "copy_response_body"
        HttpDetailAction.CopyRequestContent -> "copy_request_body"
        HttpDetailAction.SaveHarJson -> "save_har"
        HttpDetailAction.SaveResponseContent -> "save_response_body"
    }

    private fun copyBodyToClipboard(text: String?) {
        if (text == null) {
            Toast.makeText(this, getString(R.string.msg_response_null), Toast.LENGTH_SHORT).show()
        } else {
            copyTextToClipboard(text)
        }
    }

    private fun copyTextToClipboard(text: String) {
        if (setClipboardSafe(text)) {
            Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val KEY_LOG_ID = "log_id"
        private const val KEY_PENDING_SAVE = "pending_save"

        fun startActivity(context: Context, logId: LogId) {
            val intent = Intent(context, HttpLogDetailActivity::class.java).apply {
                putExtra(KEY_LOG_ID, logId.rawId)
            }
            context.startActivity(intent)
        }
    }
}