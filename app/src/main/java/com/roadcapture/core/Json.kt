package com.roadcapture.core

fun json(value: Any?): String = buildString { writeJson(value, 0) }

fun jsonInt(json: String, key: String): Int? {
    return Regex(""""${Regex.escape(key)}"\s*:\s*(-?\d+)""").find(json)?.groupValues?.get(1)?.toIntOrNull()
}

fun jsonDouble(json: String, key: String): Double? {
    return Regex(""""${Regex.escape(key)}"\s*:\s*(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)""")
        .find(json)?.groupValues?.get(1)?.toDoubleOrNull()
}

fun jsonString(json: String, key: String): String? {
    return Regex(""""${Regex.escape(key)}"\s*:\s*"((?:\\.|[^"\\])*)"""")
        .find(json)?.groupValues?.get(1)?.let { unescape(it) }
}

private fun unescape(s: String): String = buildString {
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c == '\\' && i + 1 < s.length) {
            when (val n = s[i + 1]) {
                '\\', '"' -> { append(n); i += 2 }
                'n' -> { append('\n'); i += 2 }
                'r' -> { append('\r'); i += 2 }
                't' -> { append('\t'); i += 2 }
                else -> { append(n); i += 2 }
            }
        } else {
            append(c)
            i++
        }
    }
}

private fun StringBuilder.writeJson(value: Any?, indent: Int) {
    when (value) {
        null -> append("null")
        is String -> {
            append('"')
            append(escapeJson(value))
            append('"')
        }
        is Boolean -> append(if (value) "true" else "false")
        is Int, is Long -> append(value.toString())
        is Float -> append(if (value.isFinite()) value.toString() else "null")
        is Double -> append(if (value.isFinite()) value.toString() else "null")
        is Map<*, *> -> writeObject(value, indent)
        is List<*> -> writeArray(value, indent)
        is Array<*> -> writeArray(value.toList(), indent)
        else -> {
            append('"')
            append(escapeJson(value.toString()))
            append('"')
        }
    }
}

private fun StringBuilder.writeObject(map: Map<*, *>, indent: Int) {
    if (map.isEmpty()) {
        append("{}")
        return
    }
    append("{\n")
    val entries = map.entries.toList()
    entries.forEachIndexed { index, entry ->
        repeat(indent + 1) { append("  ") }
        append('"')
        append(escapeJson(entry.key.toString()))
        append("\": ")
        writeJson(entry.value, indent + 1)
        if (index != entries.lastIndex) append(',')
        append('\n')
    }
    repeat(indent) { append("  ") }
    append('}')
}

private fun StringBuilder.writeArray(list: List<*>, indent: Int) {
    if (list.isEmpty()) {
        append("[]")
        return
    }
    val scalar = list.all { it == null || it is String || it is Number || it is Boolean }
    if (scalar) {
        append('[')
        list.forEachIndexed { index, item ->
            if (index > 0) append(", ")
            writeJson(item, indent)
        }
        append(']')
        return
    }
    append("[\n")
    list.forEachIndexed { index, item ->
        repeat(indent + 1) { append("  ") }
        writeJson(item, indent + 1)
        if (index != list.lastIndex) append(',')
        append('\n')
    }
    repeat(indent) { append("  ") }
    append(']')
}

fun escapeJson(s: String): String = buildString {
    for (c in s) {
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }
}

fun floats(values: FloatArray?): List<Double>? {
    if (values == null) return null
    return values.map { it.toString().toDouble() }
}
