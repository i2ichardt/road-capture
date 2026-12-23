package com.roadcapture.app.record

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.roadcapture.core.jsonDouble
import com.roadcapture.core.jsonInt
import com.roadcapture.core.jsonString
import java.io.File
import java.io.IOException

data class DriveSummary(
    val name: String,
    val dir: File,
    val bytes: Long,
    val frameCount: Int?,
    val droppedFrames: Int?,
    val gpsPoints: Int?,
    val imuRateHz: Double?,
    val status: String?,
)

object DriveRepository {
    fun root(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "drives").apply { mkdirs() }
    }

    fun list(context: Context): List<DriveSummary> {
        val root = root(context)
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: emptyList()
        return dirs.sortedByDescending { it.name }.map { dir ->
            val report = File(dir, "report.json").takeIf { it.isFile }?.readText()
            val meta = File(dir, "metadata.json").takeIf { it.isFile }?.readText()
            DriveSummary(
                name = dir.name,
                dir = dir,
                bytes = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L,
                frameCount = report?.let { jsonInt(it, "frameCount") },
                droppedFrames = report?.let { jsonInt(it, "droppedFrames") },
                gpsPoints = report?.let { jsonInt(it, "gpsPoints") },
                imuRateHz = report?.let { jsonDouble(it, "imuRateHz") },
                status = meta?.let { jsonString(it, "status") },
            )
        }
    }

    fun export(context: Context, dir: File, treeUri: Uri): Int {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("The chosen folder could not be opened")
        try {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: SecurityException) {
            // The one-shot tree grant is enough to copy this drive.
        }
        val existing = root.findFile(dir.name)
        val dest = if (existing != null && existing.isDirectory) {
            existing
        } else {
            root.createDirectory(dir.name) ?: throw IOException("Could not create ${dir.name}")
        }
        var count = 0
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        for (file in files) {
            val mime = when (file.extension.lowercase()) {
                "mp4" -> "video/mp4"
                "csv" -> "text/csv"
                "json" -> "application/json"
                else -> "application/octet-stream"
            }
            dest.findFile(file.name)?.delete()
            val outDoc = dest.createFile(mime, file.name)
                ?: throw IOException("Could not create ${file.name}")
            context.contentResolver.openOutputStream(outDoc.uri)?.use { output ->
                file.inputStream().use { input -> input.copyTo(output, 1024 * 1024) }
            } ?: throw IOException("Could not write ${file.name}")
            count++
        }
        return count
    }
}

fun writeAtomic(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, "${file.name}.tmp")
    tmp.writeText(text)
    try {
        tmp.outputStream().use { it.fd.sync() }
    } catch (_: IOException) {
    }
    if (!tmp.renameTo(file)) {
        file.writeText(text)
        tmp.delete()
    }
}
