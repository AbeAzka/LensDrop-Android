package com.indodevstudio.lensdrop.services

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.indodevstudio.lensdrop.models.CameraMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class LocalFolderSource(
    private val context: Context,
    private val treeUri: Uri,
    private val includeSubfolders: Boolean = false
) : ICameraSource {

    private val rootDoc: DocumentFile? = DocumentFile.fromTreeUri(context, treeUri)
    private val imageExts = setOf(".jpg", ".jpeg", ".png", ".cr2", ".cr3", ".arw", ".nef", ".raf")
    private val videoExts = setOf(".mp4", ".mov", ".mxf", ".avi")

    override val displayName: String
        get() = "Folder: ${rootDoc?.name ?: "Lokal"}"

    override val connectionType: String = "Local"

    override suspend fun scanMedia(): List<CameraMediaItem> = withContext(Dispatchers.IO) {
        val root = rootDoc ?: return@withContext emptyList()
        val results = mutableListOf<CameraMediaItem>()
        scanRecursive(root, results)
        results.sortedByDescending { it.dateTakenMillis }
    }

    private fun scanRecursive(dir: DocumentFile, outList: MutableList<CameraMediaItem>) {
        for (doc in dir.listFiles()) {
            if (doc.isDirectory) {
                if (includeSubfolders) scanRecursive(doc, outList)
                continue
            }

            val name = doc.name ?: continue
            val ext = ".${name.substringAfterLast('.', "").lowercase()}"
            val isImg = ext in imageExts
            val isVid = ext in videoExts
            if (!isImg && !isVid) continue

            outList.add(
                CameraMediaItem(
                    id = doc.uri.toString(),
                    fileName = name,
                    extension = ext.uppercase(),
                    mediaType = if (isImg) "Image" else "Video",
                    fileSizeBytes = doc.length(),
                    dateTakenMillis = doc.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis()
                )
            )
        }
    }

    override suspend fun downloadFile(item: CameraMediaItem, stagingDir: File): File =
        withContext(Dispatchers.IO) {
            stagingDir.mkdirs()
            val outFile = File(stagingDir, item.fileName)
            val uri = Uri.parse(item.id)

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            } ?: throw IllegalStateException("Gagal membaca file lokal: ${item.fileName}")

            outFile
        }

    override fun disconnect() {
        // Tidak ada koneksi hardware yang perlu ditutup
    }
}