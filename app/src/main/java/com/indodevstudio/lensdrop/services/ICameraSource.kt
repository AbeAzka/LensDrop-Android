package com.indodevstudio.lensdrop.services

import com.indodevstudio.lensdrop.models.CameraMediaItem
import java.io.File


interface ICameraSource {
    val displayName: String
    val connectionType: String
    suspend fun scanMedia(): List<CameraMediaItem>
    suspend fun downloadFile(item: CameraMediaItem, stagingDir: File): File
    fun disconnect()
}