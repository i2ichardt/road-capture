package com.roadcapture.core

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * CSV writer that flushes often and fsyncs about once a second so a crash loses little.
 * Thread-safe. Locale.US is used for every number so files do not depend on the phone language.
 */
class CsvSink(file: File, header: String) : Closeable {
    private val lock = Any()
    private val stream = FileOutputStream(file, false)
    private val writer = OutputStreamWriter(stream, StandardCharsets.UTF_8)
    private var closed = false
    private var rowsSinceSync = 0
    private var lastSyncNs = System.nanoTime()

    init {
        file.parentFile?.mkdirs()
        synchronized(lock) {
            writer.append(header)
            writer.append('\n')
            writer.flush()
            syncQuietly()
        }
    }

    fun row(values: List<String>) {
        synchronized(lock) {
            if (closed) return
            values.forEachIndexed { index, value ->
                if (index > 0) writer.append(',')
                writer.append(escapeCsv(value))
            }
            writer.append('\n')
            rowsSinceSync++
            val now = System.nanoTime()
            val due = rowsSinceSync >= 40 || now - lastSyncNs >= 200_000_000L
            if (due) {
                writer.flush()
                if (now - lastSyncNs >= 1_000_000_000L) {
                    syncQuietly()
                    lastSyncNs = now
                    rowsSinceSync = 0
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            writer.flush()
            syncQuietly()
            writer.close()
        }
    }

    private fun syncQuietly() {
        try {
            stream.fd.sync()
        } catch (_: IOException) {
            // A device that cannot fsync still has the flush in the page cache.
        }
    }
}

fun escapeCsv(value: String): String {
    val needsQuote = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
    if (!needsQuote) return value
    return "\"" + value.replace("\"", "\"\"") + "\""
}

fun fmtFixed(value: Double?, digits: Int): String {
    if (value == null || value.isNaN() || value.isInfinite()) return ""
    return String.format(Locale.US, "%.${digits}f", value)
}

fun fmtFloat(value: Float?): String {
    if (value == null || value.isNaN() || value.isInfinite()) return ""
    return String.format(Locale.US, "%.7f", value)
}

fun fmtLong(value: Long?): String = value?.toString() ?: ""

fun fmtInt(value: Int?): String = value?.toString() ?: ""
