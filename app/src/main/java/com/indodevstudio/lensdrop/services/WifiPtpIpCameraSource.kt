package com.indodevstudio.lensdrop.services

import com.indodevstudio.lensdrop.models.CameraMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class WifiPtpIpCameraSource(
    private val cameraIp: String,
    private val port: Int = 15740,
    private val clientFriendlyName: String = "LensDrop Android"
) : ICameraSource {

    companion object {
        // Packet Types PTP/IP
        private const val PKT_INIT_COMMAND_REQUEST = 0x00000001
        private const val PKT_INIT_COMMAND_ACK = 0x00000002
        private const val PKT_INIT_EVENT_REQUEST = 0x00000003
        private const val PKT_INIT_EVENT_ACK = 0x00000004
        private const val PKT_OPERATION_REQUEST = 0x00000006
        private const val PKT_OPERATION_RESPONSE = 0x00000007
        private const val PKT_START_DATA_PACKET = 0x00000009
        private const val PKT_DATA_PACKET = 0x0000000A
        private const val PKT_END_DATA_PACKET = 0x0000000C

        // PTP Operation Codes
        private const val OP_OPEN_SESSION = 0x1002
        private const val OP_CLOSE_SESSION = 0x1003
        private const val OP_GET_STORAGE_IDS = 0x1004
        private const val OP_GET_OBJECT_HANDLES = 0x1007
        private const val OP_GET_OBJECT_INFO = 0x1008
        private const val OP_GET_OBJECT = 0x1009

        // GUID Statis 16-byte agar kamera mengenali perangkat setelah pairing pertama
        private val STATIC_CLIENT_GUID = byteArrayOf(
            0x4C, 0x65, 0x6E, 0x73, 0x44, 0x72, 0x6F, 0x70,
            0x41, 0x6E, 0x64, 0x72, 0x6F, 0x69, 0x64, 0x01
        )

        /**
         * Penemuan otomatis IP Kamera di Wi-Fi / Hotspot lewat SSDP M-SEARCH
         */
        suspend fun discoverCamerasOnWifi(timeoutMs: Int = 2500): List<String> =
            withContext(Dispatchers.IO) {
                val foundIps = linkedSetOf<String>()
                val mSearch = (
                        "M-SEARCH * HTTP/1.1\r\n" +
                                "HOST: 239.255.255.250:1900\r\n" +
                                "MAN: \"ssdp:discover\"\r\n" +
                                "MX: 2\r\n" +
                                "ST: ssdp:all\r\n\r\n"
                        ).toByteArray(StandardCharsets.UTF_8)

                var socket: DatagramSocket? = null
                try {
                    socket = DatagramSocket().apply {
                        soTimeout = timeoutMs
                        broadcast = true
                    }
                    val packet = DatagramPacket(
                        mSearch,
                        mSearch.size,
                        InetAddress.getByName("239.255.255.250"),
                        1900
                    )
                    socket.send(packet)

                    val buf = ByteArray(2048)
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val resp = DatagramPacket(buf, buf.size)
                            socket.receive(resp)
                            val payload = String(resp.data, 0, resp.length, StandardCharsets.UTF_8)
                            if (payload.contains("DigitalStillCamera", ignoreCase = true) ||
                                payload.contains("Canon", ignoreCase = true) ||
                                payload.contains("Sony", ignoreCase = true) ||
                                payload.contains("Nikon", ignoreCase = true) ||
                                payload.contains("PTP", ignoreCase = true)
                            ) {
                                resp.address.hostAddress?.let { foundIps.add(it) }
                            }
                        } catch (_: Exception) {
                            break
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    socket?.close()
                }
                foundIps.toList()
            }
    }

    private var cmdSocket: Socket? = null
    private var eventSocket: Socket? = null
    private var cmdIn: DataInputStream? = null
    private var cmdOut: DataOutputStream? = null
    private var transactionId = 0

    private val imageExts = setOf(".jpg", ".jpeg", ".png", ".cr2", ".cr3", ".arw", ".nef", ".raf")
    private val videoExts = setOf(".mp4", ".mov", ".mxf", ".avi")

    override val displayName: String = "Kamera Wi-Fi ($cameraIp)"
    override val connectionType: String = "Wi-Fi"

    private fun nextTransactionId(): Int = ++transactionId

    private fun ensureConnected() {
        if (cmdSocket?.isConnected == true && cmdSocket?.isClosed == false) return

        // 1. Buka Command Channel
        val cSock = Socket()
        cSock.connect(InetSocketAddress(cameraIp, port), 5000)
        cSock.soTimeout = 15000
        val outStream = DataOutputStream(cSock.getOutputStream())
        val inStream = DataInputStream(cSock.getInputStream())

        // Kirim Init Command Request (GUID + UTF-16LE Friendly Name + Protocol Version 1.0)
        val nameBytes = (clientFriendlyName + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
        val initPayload = ByteBuffer.allocate(16 + nameBytes.size + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(STATIC_CLIENT_GUID)
            .put(nameBytes)
            .putInt(0x00010000)
            .array()

        sendPacket(outStream, PKT_INIT_COMMAND_REQUEST, initPayload)
        val (ackType, ackPayload) = readPacket(inStream)
        if (ackType != PKT_INIT_COMMAND_ACK || ackPayload.size < 4) {
            cSock.close()
            throw IllegalStateException("Kamera menolak koneksi PTP/IP (Type: $ackType).")
        }

        val connectionNumber = ByteBuffer.wrap(ackPayload, 0, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int

        // 2. Buka Event Channel dengan Connection Number yang sama
        val eSock = Socket()
        eSock.connect(InetSocketAddress(cameraIp, port), 5000)
        val eOut = DataOutputStream(eSock.getOutputStream())
        val eIn = DataInputStream(eSock.getInputStream())

        val eventInit = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(connectionNumber).array()
        sendPacket(eOut, PKT_INIT_EVENT_REQUEST, eventInit)
        val (eAckType, _) = readPacket(eIn)
        if (eAckType != PKT_INIT_EVENT_ACK) {
            cSock.close()
            eSock.close()
            throw IllegalStateException("Gagal inisialisasi Event Channel PTP/IP.")
        }

        cmdSocket = cSock
        eventSocket = eSock
        cmdOut = outStream
        cmdIn = inStream
        transactionId = 0

        // 3. Buka Sesi PTP (Session ID = 1)
        executeOperation(OP_OPEN_SESSION, intArrayOf(1))
    }

    override suspend fun scanMedia(): List<CameraMediaItem> = withContext(Dispatchers.IO) {
        ensureConnected()
        val items = mutableListOf<CameraMediaItem>()

        val (_, storageData) = executeOperation(OP_GET_STORAGE_IDS)
        val storageIds = parseUInt32Array(storageData)

        for (storageId in storageIds) {
            val (_, handlesData) = executeOperation(
                OP_GET_OBJECT_HANDLES,
                intArrayOf(storageId, 0x00000000, 0xFFFFFFFF.toInt())
            )
            val handles = parseUInt32Array(handlesData)

            for (handle in handles) {
                val (_, infoData) = executeOperation(OP_GET_OBJECT_INFO, intArrayOf(handle))
                val parsed = parseObjectInfo(handle, infoData) ?: continue
                items.add(parsed)
            }
        }
        items
    }

    override suspend fun downloadFile(item: CameraMediaItem, stagingDir: File): File =
        withContext(Dispatchers.IO) {
            ensureConnected()
            stagingDir.mkdirs()
            val handle = item.id.toInt()
            val (_, fileBytes) = executeOperation(OP_GET_OBJECT, intArrayOf(handle))

            val outFile = File(stagingDir, item.fileName)
            FileOutputStream(outFile).use { it.write(fileBytes) }
            outFile
        }

    private fun executeOperation(opCode: Int, params: IntArray = intArrayOf()): Pair<Int, ByteArray> {
        val out = cmdOut ?: throw IllegalStateException("Socket belum terhubung.")
        val input = cmdIn ?: throw IllegalStateException("Socket belum terhubung.")
        val txId = nextTransactionId()

        // DataPhaseInfo (4) + OpCode (2) + TransactionId (4) + Params (4 * N)
        val buf = ByteBuffer.allocate(10 + params.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(1) // No Data / Unknown Data Phase
        buf.putShort(opCode.toShort())
        buf.putInt(txId)
        params.forEach { buf.putInt(it) }

        sendPacket(out, PKT_OPERATION_REQUEST, buf.array())

        val dataCollector = ByteArrayOutputStream()
        while (true) {
            val (pktType, payload) = readPacket(input)
            when (pktType) {
                PKT_START_DATA_PACKET -> {
                    // 4 byte pertama = TransactionId, 8 byte berikutnya = TotalDataLength
                }
                PKT_DATA_PACKET, PKT_END_DATA_PACKET -> {
                    if (payload.size > 4) {
                        dataCollector.write(payload, 4, payload.size - 4)
                    }
                }
                PKT_OPERATION_RESPONSE -> {
                    val respCode = ByteBuffer.wrap(payload, 0, 2)
                        .order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                    if (respCode != 0x2001 && respCode != 0x201E) { // 0x2001 = OK, 0x201E = SessionAlreadyOpen
                        throw IllegalStateException("PTP Operation 0x${opCode.toString(16)} gagal: 0x${respCode.toString(16)}")
                    }
                    return Pair(respCode, dataCollector.toByteArray())
                }
            }
        }
    }

    private fun sendPacket(out: DataOutputStream, type: Int, payload: ByteArray) {
        val totalLen = 8 + payload.size
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(totalLen)
            .putInt(type)
            .array()
        out.write(header)
        out.write(payload)
        out.flush()
    }

    private fun readPacket(input: DataInputStream): Pair<Int, ByteArray> {
        val headerBytes = ByteArray(8)
        input.readFully(headerBytes)
        val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val length = header.int
        val type = header.int
        val payloadLen = (length - 8).coerceAtLeast(0)
        val payload = ByteArray(payloadLen)
        if (payloadLen > 0) input.readFully(payload)
        return Pair(type, payload)
    }

    private fun parseUInt32Array(data: ByteArray): IntArray {
        if (data.size < 4) return intArrayOf()
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int.coerceAtMost((data.size - 4) / 4)
        return IntArray(count) { buf.int }
    }

    private fun parseObjectInfo(handle: Int, data: ByteArray): CameraMediaItem? {
        // Offset standar PTP ObjectInfo:
        // 0: StorageID(4), 4: ObjectFormat(2), 6: Protection(2), 8: CompressedSize(4)
        // 52: Filename String Length (1 byte jumlah karakter UTF-16LE)
        if (data.size < 54) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val format = buf.getShort(4).toInt() and 0xFFFF
        if (format == 0x3001) return null // Folder / Association

        val compressedSize = buf.getInt(8).toLong() and 0xFFFFFFFFL
        val strChars = data[52].toInt() and 0xFF
        if (strChars <= 1 || 53 + strChars * 2 > data.size) return null

        val rawName = String(data, 53, (strChars - 1) * 2, StandardCharsets.UTF_16LE)
        val ext = ".${rawName.substringAfterLast('.', "").lowercase()}"
        val isImg = ext in imageExts
        val isVid = ext in videoExts
        if (!isImg && !isVid) return null

        return CameraMediaItem(
            id = handle.toString(),
            fileName = rawName,
            extension = ext.uppercase(),
            mediaType = if (isImg) "Image" else "Video",
            fileSizeBytes = compressedSize
        )
    }

    override fun disconnect() {
        try {
            executeOperation(OP_CLOSE_SESSION)
        } catch (_: Exception) {
        }
        try { cmdSocket?.close() } catch (_: Exception) {}
        try { eventSocket?.close() } catch (_: Exception) {}
        cmdSocket = null
        eventSocket = null
    }
}