package com.khosravi.devin.present.core.json

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject

fun JsonObject.opt(key: String): JsonElement? {
    if (has(key)) {
        return get(key)
    }
    return null
}

fun JsonObject.optInt(key: String): Int? {
    return get(key).notNullOrReturnNull()?.asInt
}

fun JsonObject.getInt(key: String): Int {
    return get(key).asInt
}

fun JsonObject.getString(key: String): String {
    return get(key).asString
}

fun JsonObject.optString(key: String): String? {
    return get(key).notNullOrReturnNull()?.asString
}

private fun JsonElement?.notNullOrReturnNull(): JsonElement? {
    if (this != null && this !is JsonNull) {
        return try {
            this
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
    return null
}
