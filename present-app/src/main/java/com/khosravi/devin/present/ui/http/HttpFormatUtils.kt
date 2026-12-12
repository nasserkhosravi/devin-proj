package com.khosravi.devin.present.ui.http

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import androidx.core.text.HtmlCompat
import com.khosravi.devin.present.R
import com.khosravi.devin.present.core.json.HttpFormatUtils.formatBody
import com.khosravi.lib.har.HarHeader

internal object HttpFormatUtils {
    fun formatHeaders(
        context: Context,
        httpHeaders: List<HarHeader>?,
    ): Spanned {
        if (httpHeaders.isNullOrEmpty()) {
            return SpannableStringBuilder.valueOf(context.getString(R.string.msg_header_empty))
        }
        return httpHeaders.joinToString(separator = "") { header ->
            "<b> ${header.name}: </b>${header.value} <br />"
        }.let {
            HtmlCompat.fromHtml(it, HtmlCompat.FROM_HTML_MODE_LEGACY)
        }
    }

    /**
     * This method creates [android.text.SpannableString] from body
     * and add [android.text.style.ForegroundColorSpan] to text with different colors for better contrast between
     * keys and values and etc in the body.
     *
     * This method just works with json content-type yet, and calls [formatBody]
     * for other content-type until parser function will be developed for other content-types.
     */
    fun spanBody(
        configColor: JsonConfigColor,
        body: CharSequence,
        contentType: String?,
        context: Context?,
    ): CharSequence {
        return when {
            // TODO Implement Other Content Types
            contentType.isNullOrBlank() -> body
            contentType.contains("json", ignoreCase = true) && context != null -> {
                JsonSpanTextUtil(configColor).spanJson(body)
            }

            else -> formatBody(body.toString(), contentType)
        }
    }
}
