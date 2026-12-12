package com.khosravi.devin.present.core.ext

import android.content.ClipData
import android.content.Context
import android.widget.Toast
import com.khosravi.devin.present.R

fun Context.setClipboard(text: String) {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    val clip = ClipData.newPlainText("Copied Text", text)
    clipboard.setPrimaryClip(clip)
}

fun Context.setClipboardSafe(text: String): Boolean {
    return try {
        setClipboard(text)
        true
    } catch (e: Exception) {
        Toast.makeText(this, getString(R.string.msg_failed_to_copy), Toast.LENGTH_SHORT).show()
        false
    }
}
