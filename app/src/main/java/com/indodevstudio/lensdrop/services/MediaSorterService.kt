package com.indodevstudio.lensdrop.services

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.*

data class SortOutputResult(
    val savedFile: File,
    val relativeDriveHierarchy: String,
    val relativeLocalPath: String,
    val savedUri: Uri? = null
)

class MediaSorterService(private val context: Context) {

    fun sortAndSaveToGallery(
        sourceFile: File,
        mediaType: String,
        separateType: Boolean,
        groupDate: Boolean,
        groupModel: Boolean,
        customEvent: String,
        renameTimestamp: Boolean
    ): SortOutputResult {
        val (cameraModel, dateTaken) = readExif(sourceFile)
        val parts = mutableListOf<String>()

        if (customEvent.isNotBlank()) parts.add(sanitize(customEvent))
        if (separateType) parts.add(if (mediaType == "Image") "Images" else "Videos")
        if (groupDate) parts.add(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(dateTaken))
        if (groupModel && !cameraModel.isNullOrBlank()) parts.add(sanitize(cameraModel))

        val relativeSubPath = parts.joinToString("/")
        val prefix = if (renameTimestamp) {
            SimpleDateFormat("yyyyMMdd_HHmmss_", Locale.US).format(dateTaken)
        } else ""
        val finalName = "$prefix${sourceFile.name}"

        val fullRelPath = if (relativeSubPath.isEmpty()) {
            "${Environment.DIRECTORY_PICTURES}/LensDrop"
        } else {
            "${Environment.DIRECTORY_PICTURES}/LensDrop/$relativeSubPath"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (mediaType == "Image") {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
                put(MediaStore.MediaColumns.RELATIVE_PATH, fullRelPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val itemUri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Gagal membuat entri MediaStore untuk $finalName")

            context.contentResolver.openOutputStream(itemUri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            }

            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            context.contentResolver.update(itemUri, values, null, null)

            return SortOutputResult(sourceFile, relativeSubPath, fullRelPath, itemUri)
        } else {
            val baseDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "LensDrop"
            )
            val targetDir = if (relativeSubPath.isEmpty()) baseDir else File(baseDir, relativeSubPath)
            targetDir.mkdirs()

            val destFile = File(targetDir, finalName)
            sourceFile.copyTo(destFile, overwrite = true)
            return SortOutputResult(destFile, relativeSubPath, fullRelPath, Uri.fromFile(destFile))
        }
    }

    private fun readExif(file: File): Pair<String?, Date> {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val model = exif.getAttribute(ExifInterface.TAG_MODEL)
            val dateStr = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            val parsedDate = if (!dateStr.isNullOrBlank()) {
                SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(dateStr)
            } else null
            Pair(model, parsedDate ?: Date(file.lastModified()))
        } catch (_: Exception) {
            Pair(null, Date(file.lastModified()))
        }
    }

    private fun sanitize(input: String): String =
        input.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
}