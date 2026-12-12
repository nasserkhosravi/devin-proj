package com.khosravi.devin.present.core.ext

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Parcelable

const val KEY_DATA = "key_data"
const val MIME_APP_JSON = "application/json"
const val MIME_APP_ZIP = "application/zip"

fun sendOrShareFileIntent(fileUri: Uri, type: String): Intent {
    return Intent(Intent.ACTION_SEND).apply {
        this.type = type
        clipData = ClipData.newRawUri("", fileUri)
        putExtra(Intent.EXTRA_STREAM, fileUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

fun writeOrSaveFileIntent(fileName: String, type: String): Intent {
    return Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        this.type = type
        addCategory(Intent.CATEGORY_OPENABLE)
        putExtra(Intent.EXTRA_TITLE, fileName)
    }
}

fun requestJsonFileUriToSave(fileName: String): Intent {
    return writeOrSaveFileIntent(fileName, MIME_APP_JSON)
}

fun requestZipFileUriToSave(fileName: String): Intent {
    return writeOrSaveFileIntent(fileName, MIME_APP_ZIP)
}

fun Intent.getLongExtraOrFail(name: String): Long {
    return if (hasExtra(name)) {
        getLongExtra(name, -1)
    } else {
        throw IllegalStateException()
    }
}

fun <T : Parcelable> Intent.getParcelableExtraSupport(key: String, clazz: Class<T>): T? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        this.getParcelableExtra(key, clazz)!!
    } else this.getParcelableExtra(key) as? T
}
