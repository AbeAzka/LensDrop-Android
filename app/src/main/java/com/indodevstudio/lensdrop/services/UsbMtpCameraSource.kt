package com.indodevstudio.lensdrop.services

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.mtp.MtpConstants
import android.mtp.MtpDevice
import com.indodevstudio.lensdrop.models.CameraMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File


class UsbMtpCameraSource(
    private val context: Context,
    private val usbDevice: UsbDevice
) : ICameraSource {

    private var mtpDevice: MtpDevice? = null
    private val imageExts = setOf(".jpg", ".jpeg", ".png", ".cr2", ".cr3", ".arw", ".nef", ".raf")
    private val videoExts = setOf(".mp4", ".mov", ".mxf", ".avi")

    override val displayName: String
        get() = "${usbDevice.productName ?: "Kamera USB"} (OTG)"
    override val connectionType: String = "USB"

    private fun ensureConnected(): MtpDevice {
        mtpDevice?.let { return it }
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val connection = usbManager.openDevice(usbDevice)
            ?: throw IllegalStateException("Izin USB OTG belum diberikan untuk perangkat ini.")
        val device = MtpDevice(usbDevice)
        if (!device.open(connection)) {
            connection.close()
            throw IllegalStateException("Gagal membuka sesi MTP kamera.")
        }
        mtpDevice = device
        return device
    }

    override suspend fun scanMedia(): List<CameraMediaItem> = withContext(Dispatchers.IO) {
        val device = ensureConnected()
        val items = mutableListOf<CameraMediaItem>()
        val storageIds = device.storageIds ?: return@withContext items

        for (storageId in storageIds) {
            val handles = device.getObjectHandles(storageId, 0, 0) ?: continue
            for (handle in handles) {
                val info = device.getObjectInfo(handle) ?: continue
                if (info.format == MtpConstants.FORMAT_ASSOCIATION) continue

                val name = info.name ?: continue
                val ext = ".${name.substringAfterLast('.', "").lowercase()}"
                val isImg = ext in imageExts
                val isVid = ext in videoExts
                if (!isImg && !isVid) continue

                items.add(
                    CameraMediaItem(
                        id = handle.toString(),
                        fileName = name,
                        extension = ext.uppercase(),
                        mediaType = if (isImg) "Image" else "Video",
                        fileSizeBytes = info.compressedSizeLong,
                        dateTakenMillis = info.dateCreated.takeIf { it > 0 } ?: System.currentTimeMillis()
                    )
                )
            }
        }
        items
    }

    override suspend fun downloadFile(item: CameraMediaItem, stagingDir: File): File = withContext(Dispatchers.IO) {
        val device = ensureConnected()
        stagingDir.mkdirs()
        val outFile = File(stagingDir, item.fileName)
        val success = device.importFile(item.id.toInt(), outFile.absolutePath)
        if (!success) throw IllegalStateException("Gagal mengunduh ${item.fileName} dari kamera.")
        outFile
    }

    override fun disconnect() {
        try {
            mtpDevice?.close()
        } catch (_: Exception) {
        } finally {
            mtpDevice = null
        }
    }
}