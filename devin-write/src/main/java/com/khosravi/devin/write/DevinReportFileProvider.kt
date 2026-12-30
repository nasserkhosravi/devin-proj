package com.khosravi.devin.write

import android.content.Context
import androidx.core.content.FileProvider

/**
 * Declare with authority `${applicationId}.devin.reports`, grant URI permissions, and a
 * `android.support.FILE_PROVIDER_PATHS` meta-data pointing to `@xml/devin_report_paths`.
 * (The `FileProvider(int)` constructor is not honored by androidx.core 1.9.)
 */
class DevinReportFileProvider : FileProvider() {
    internal companion object {
        const val META_DATA_FILE_PROVIDER_PATHS = "android.support.FILE_PROVIDER_PATHS"

        fun authority(context: Context) = "${context.packageName}.devin.reports"
    }
}
