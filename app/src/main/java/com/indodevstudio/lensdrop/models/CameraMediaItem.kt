package com.indodevstudio.lensdrop.models

data class CameraMediaItem(
    val id: String,
    val fileName: String,
    val extension: String,
    val mediaType: String, // "Image" atau "Video"
    val fileSizeBytes: Long,
    val dateTakenMillis: Long = System.currentTimeMillis(),
    var isSelected: Boolean = true,
    var localCachedPath: String? = null,
    var editSettings: PhotoEditSettings? = null,
    var status: String = "Siap Export"
) {
    val isEditableImage: Boolean
        get() = extension.lowercase() in listOf(".jpg", ".jpeg", ".png")

    val hasPendingEdits: Boolean
        get() = editSettings?.hasEdits == true

    val formattedSize: String
        get() = when {
            fileSizeBytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(fileSizeBytes / (1024.0 * 1024.0 * 1024.0))
            fileSizeBytes >= 1024L * 1024L -> "%.1f MB".format(fileSizeBytes / (1024.0 * 1024.0))
            else -> "%.0f KB".format(fileSizeBytes / 1024.0)
        }
}