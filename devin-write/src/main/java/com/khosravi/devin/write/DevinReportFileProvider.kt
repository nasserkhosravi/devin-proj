package com.khosravi.devin.write

import androidx.core.content.FileProvider

/** Declare with authority `${applicationId}.devin.reports` and grant URI permissions. */
class DevinReportFileProvider : FileProvider(R.xml.devin_report_paths)
