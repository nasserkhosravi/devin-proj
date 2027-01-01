package com.khosravi.sample.devin

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import coil.load
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.google.android.material.snackbar.Snackbar
import com.khosravi.devin.api.DevinLogger
import com.khosravi.devin.write.DevinTool
import com.khosravi.devin.write.InAppStoreConfig
import com.khosravi.devin.write.LogReportPreset
import com.khosravi.devin.write.api.DevinLogCore
import com.khosravi.sample.devin.databinding.ActivitySampleBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SampleActivity : AppCompatActivity(), CoroutineScope by MainScope() {

    private var pendingReportUri: Uri? = null

    private val saveReportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { destUri ->
        val sourceUri = pendingReportUri
        pendingReportUri = null
        if (destUri == null || sourceUri == null) return@registerForActivityResult
        launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(sourceUri)?.use { input ->
                        contentResolver.openOutputStream(destUri)?.use { output ->
                            input.copyTo(output)
                        }
                    } != null
                }.getOrDefault(false)
            }
            val message = if (saved) "Saved in-app logs" else "Failed to save in-app logs"
            Toast.makeText(this@SampleActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivitySampleBinding.inflate(LayoutInflater.from(this))
        setContentView(binding.root)

        DevinTool.init(
            this,
            presenterConfig = DevinTool.PresenterConfigBuilder()
                .logPassword("12346")
                .putNotificationWhitelistGroup("Errors", DevinLogCore.getUncaughtExceptionTag(), color = "#CC0000")
                .setNotificationUncategorizedGroup("Others")
                .build(),
            inAppStore = InAppStoreConfig(),
        )

        val devinTool: DevinTool? = DevinTool.get()
        val logger = devinTool?.logger
        if (logger == null) {
            Snackbar.make(binding.root, "Devin is not available", Snackbar.LENGTH_INDEFINITE).show()
            return
        }
        binding.tvProviderStatus.text = "Provider installed: ${devinTool.isProviderInstalled() ?: "unknown"}"
        setupSpinnerAdapter(binding)

        logger.logSessionStart(this)

        binding.btnSend.setOnClickListener {
            sendLog(binding, logger)
        }

        binding.btnSendLogs.setOnClickListener {
            binding.edLogCount.text.toString().toIntOrNull()?.let {
                sendLogs(binding, logger, it)
            } ?: Toast.makeText(this, "Error in getting number", Toast.LENGTH_SHORT).show()
        }

        binding.btnCauseCrash.setOnClickListener {
            throw IllegalStateException("My message from exception that appears in UncaughtExceptionHandler")
        }

        //you can have your UncaughtExceptionHandler here without conflict to devin general exception handler.
//        Thread.setDefaultUncaughtExceptionHandler { paramThread, paramThrowable ->
//            paramThread
//        }
        //this line enable logging uncaught exceptions
        logger.generalUncaughtExceptionLogging(true)

        logger.logCallerFunc()

        logger.doIfEnable {
            //You can do your heavy operation here like json validation or any custom execution must happen in debug
        }

        binding.btnFetchImage.setOnClickListener {
            val urlString = binding.edUrlImage.text.toString()
            if (urlString.isEmpty()) {
                return@setOnClickListener
            }
            try {
                //test if [urlString] is a valid url
                urlString.toUri()

                binding.img.load(urlString) {
                    listener(CoilCompositeListener().apply {
                        addDevinImageLogger(urlString, devinTool)
                        addListener(onStart = {
                            Toast.makeText(this@SampleActivity, "start", Toast.LENGTH_SHORT).show()
                        }, onError = { _, r ->
                            r.throwable.printStackTrace()
                            Toast.makeText(this@SampleActivity, "failed", Toast.LENGTH_SHORT).show()
                            binding.img.setImageDrawable(null)
                        }, onSuccess = { a, r ->
                            binding.img.setImageDrawable(r.drawable)
                            Toast.makeText(this@SampleActivity, "succeed", Toast.LENGTH_SHORT).show()
                        })
                    })
                }
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, "Exception, maybe not a valid URL", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSaveInAppLogs.setOnClickListener {
            binding.btnSaveInAppLogs.isEnabled = false
            launch {
                try {
                    // Empty tagWhitelist includes all tags and the index.
                    val preset = LogReportPreset(upToDays = 1)
                    val chooser = devinTool.prepareLogReport(preset)
                    val sendIntent = chooser?.let {
                        IntentCompat.getParcelableExtra(it, Intent.EXTRA_INTENT, Intent::class.java)
                    }
                    val reportUri = sendIntent?.let {
                        IntentCompat.getParcelableExtra(it, Intent.EXTRA_STREAM, Uri::class.java)
                    }
                    if (reportUri != null && !isFinishing && !isDestroyed) {
                        pendingReportUri = reportUri
                        saveReportLauncher.launch("devin-in-app-logs-${System.currentTimeMillis()}.jsonl")
                    } else if (chooser == null) {
                        Toast.makeText(this@SampleActivity, "Log report is not available", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Log.e("SampleActivity", "Failed to prepare log report", e)
                    Toast.makeText(this@SampleActivity, "Failed to prepare log report", Toast.LENGTH_SHORT).show()
                } finally {
                    binding.btnSaveInAppLogs.isEnabled = true
                }
            }
        }

        binding.btnGoToHttpSample.setOnClickListener {
            startActivity(Intent(this, OkHttpSampleActivity::class.java))
        }

        binding.btnGenerateLogs.setOnClickListener {
            val tags = List(10) { i ->
                "a${i}"
            }
            tags.forEach {
                val text = generateRandomStringKB(2)
                logger.debug(it,text)
            }
            Toast.makeText(this,"done", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendLog(binding: ActivitySampleBinding, logger: DevinLogger) {
        getLogInputParams(binding) { tag, message, logLevel, throwable ->
            sendLog(logger, tag, logLevel, message, throwable)
        }
    }


    private fun sendLogs(binding: ActivitySampleBinding, logger: DevinLogger, count: Int) {
        getLogInputParams(binding) { tag, message, logLevel, throwable ->
            for (i in 0 until count) {
                val fMessage = message.plus(" ${i + 1}")
                sendLog(logger, tag, logLevel, fMessage, throwable)
            }
        }

    }

    private fun getLogInputParams(
        binding: ActivitySampleBinding,
        action: (
            tag: String,
            message: String,
            logLevel: Int, throwable: Throwable?
        ) -> Unit
    ) {
        val tag = binding.edTag.text.toString()
        val message = binding.edMessage.text.toString()
        val selectedItemPosition = binding.spLogLevel.selectedItemPosition
        val throwable = if (binding.cbWithException.isChecked) Throwable("Something went wrong") else null
        action(tag, message, selectedItemPosition, throwable)
    }

    private fun sendLog(
        logger: DevinLogger,
        tag: String,
        itemPosition: Int,
        message: String,
        throwable: Throwable?
    ) {
        val logLevel = when (itemPosition) {
            0 -> Log.VERBOSE
            1 -> Log.DEBUG
            2 -> Log.INFO
            3 -> Log.WARN
            4 -> Log.ERROR
            else -> 1
        }
        logger.send(logLevel, tag, message, null, throwable)
    }

    private fun setupSpinnerAdapter(binding: ActivitySampleBinding) {
        ArrayAdapter.createFromResource(
            this,
            R.array.log_level_array,
            android.R.layout.simple_spinner_item
        ).also { adapter ->
            // Specify the layout to use when the list of choices appears.
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            // Apply the adapter to the spinner.
            binding.spLogLevel.adapter = adapter
        }
    }

    private fun CoilCompositeListener.addDevinImageLogger(url: String, devinTool: DevinTool) {
        addListener(onStart = {
            devinTool.imageLogger?.downloading(url = url)
        }, onError = { _: ImageRequest, errorResult: ErrorResult ->
            devinTool.imageLogger?.failed(url = url, throwable = errorResult.throwable)
            errorResult.throwable.printStackTrace()
        }, onSuccess = { _: ImageRequest, _: SuccessResult ->
            devinTool.imageLogger?.succeed(url = url)
        })
    }

    private fun List<String>.formatForAnalytic(): String {
        val builder = StringBuilder()
        val lastIndex = lastIndex
        forEachIndexed { index, s ->
            if (index != lastIndex) {
                builder.append(s.plus("->"))
            } else {
                builder.append(s)
            }
        }
        return builder.toString()
    }
}