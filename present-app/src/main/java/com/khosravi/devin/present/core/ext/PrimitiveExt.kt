package com.khosravi.devin.present.core.ext

import com.khosravi.devin.present.tool.NotEmptyString

fun Int.withPadding(): String {
    if (this < 10) {
        return "0$this"
    }
    return this.toString()
}

fun String.itsNotEmpty() = NotEmptyString(this)
