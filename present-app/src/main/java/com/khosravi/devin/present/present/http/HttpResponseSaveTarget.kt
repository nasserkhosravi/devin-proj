package com.khosravi.devin.present.present.http

internal data class HttpResponseSaveTarget(val mimeType: String, val extension: String)

private val FALLBACK_TARGET = HttpResponseSaveTarget("text/plain", "txt")

internal fun httpResponseSaveTarget(mimeType: String?): HttpResponseSaveTarget {
    val baseType = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    return when (baseType) {
        "application/json" -> HttpResponseSaveTarget(baseType, "json")
        "text/html" -> HttpResponseSaveTarget(baseType, "html")
        "text/plain" -> HttpResponseSaveTarget(baseType, "txt")
        "application/xml", "text/xml" -> HttpResponseSaveTarget(baseType, "xml")
        "image/jpeg" -> HttpResponseSaveTarget(baseType, "jpg")
        "image/png" -> HttpResponseSaveTarget(baseType, "png")
        "image/webp" -> HttpResponseSaveTarget(baseType, "webp")
        "image/svg+xml" -> HttpResponseSaveTarget(baseType, "svg")
        "application/pdf" -> HttpResponseSaveTarget(baseType, "pdf")
        else -> FALLBACK_TARGET
    }
}
