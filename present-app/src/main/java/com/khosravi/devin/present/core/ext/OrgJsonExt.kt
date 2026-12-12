package com.khosravi.devin.present.core.ext

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

fun JSONArray?.isNullOrEmpty() = this == null || isEmpty()

fun JSONArray.isEmpty() = length() == 0

fun JSONArray.isNotEmpty() = length() > 0

inline fun JSONObject.forEach(action: (key: String, value: Any) -> Unit) {
    keys().forEach {
        action(it as String, get(it))
    }
}

inline fun JSONArray.forEach(action: (Any) -> Unit) {
    val size = length()
    for (i in 0 until size) {
        action(get(i))
    }
}

inline fun <R> JSONArray.map(transform: (Any) -> R): List<R> {
    val size = length()
    if (size == 0) {
        return emptyList()
    }
    val result = ArrayList<R>(size)
    for (index in 0 until size) {
        val data = get(index)
        result.add(transform(data))
    }
    return result
}

inline fun <R> JSONArray.mapNotNull(transform: (Any) -> R?): List<R> {
    val size = length()
    if (size == 0) {
        return emptyList()
    }
    val result = ArrayList<R>(size)
    for (index in 0 until size) {
        val data = opt(index)
        if (data != null) {
            val element = transform(data)
            if (element != null) {
                result.add(element)
            }
        }
    }
    return result
}

fun JSONObject?.isNullOrEmpty(): Boolean {
    if (this == null || length() == 0) {
        return true
    }
    return false
}

fun JSONObject?.isNotNullOrEmpty() = this?.isNullOrEmpty() == false

fun JSONArray.toList(): List<Any> {
    val length = length()
    if (length == 0) {
        return emptyList()
    }
    val result = ArrayList<Any>(length)
    forEach {
        result.add(it)
    }
    return result
}

fun JSONObject.flatPut(from: JSONObject?): JSONObject {
    from ?: return this
    from.keys().forEach {
        put(it, from.get(it))
    }
    return this
}

fun String.toSafeJSONObject(onException: ((JSONException) -> Unit)? = null): JSONObject? {
    if (!isNullOrEmpty()) {
        try {
            return JSONObject(this)
        } catch (e: JSONException) {
            onException?.invoke(e)
        }
    }
    return null
}
