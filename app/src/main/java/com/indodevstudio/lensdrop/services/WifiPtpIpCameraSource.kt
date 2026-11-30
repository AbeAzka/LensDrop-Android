package com.indodevstudio.lensdrop.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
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
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WifiPtpIpCameraSource(
    private val context: Context,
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
        private const val PKT_PROBE_REQUEST = 0x0000000D
        private const val PKT_PROBE_RESPONSE = 0x0000000E

        // Standard PTP Operation Codes
        private const val OP_OPEN_SESSION = 0x1002
        private const val OP_CLOSE_SESSION = 0x1003
        private const val OP_GET_STORAGE_IDS = 0x1004
        private const val OP_GET_OBJECT_HANDLES = 0x1007
        private const val OP_GET_OBJECT_INFO = 0x1008
        private const val OP_GET_OBJECT = 0x1009
        private const val OP_GET_THUMB = 0x100A
        private const val OP_SET_DEVICE_PROP_VALUE = 0x1016

        // Canon Vendor PTP Extension Codes
        private const val OP_CANON_GET_STORAGE_IDS = 0x9101
        private const val OP_CANON_GET_PARTIAL_OBJECT = 0x9107
        private const val OP_CANON_GET_OBJECT_INFO_EX = 0x9109
        private const val OP_CANON_GET_THUMB_EX = 0x910A
        private const val OP_CANON_SET_REMOTE_MODE = 0x9114
        private const val OP_CANON_SET_EVENT_MODE = 0x9115
        private const val OP_CANON_GET_EVENT_DATA = 0x9116

        // Standard PTP Device Property Codes
        private const val PROP_FRIENDLY_NAME = 0xD402

        private val STATIC_CLIENT_GUID = byteArrayOf(
            0x4C, 0x65, 0x6E, 0x73, 0x44, 0x72, 0x6F, 0x70,
            0x41, 0x6E, 0x64, 0x72, 0x6F, 0x69, 0x64, 0x01
        )

        fun resolveWifiNetwork(context: Context, timeoutMs: Long = 2000L): Network? {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return net
                }
            }

            var foundNetwork: Network? = null
            val latch = CountDownLatch(1)
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    foundNetwork = network
                    latch.countDown()
                }
            }

            return try {
                cm.requestNetwork(request, callback)
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                foundNetwork
            } catch (_: Exception) {
                null
            } finally {
                try {
                    cm.unregisterNetworkCallback(callback)
                } catch (_: Exception) {
                }
            }
        }

        suspend fun discoverCamerasOnWifi(context: Context, timeoutMs: Int = 2500): List<String> =
            withContext(Dispatchers.IO) {
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val multicastLock = wifiManager?.createMulticastLock("LensDrop_Discover_SSDP")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }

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
                    val wifiNet = resolveWifiNetwork(context, 1500L)
                    socket = DatagramSocket().apply {
                        soTimeout = timeoutMs
                        broadcast = true
                    }
                    wifiNet?.bindSocket(socket)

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
                    try { socket?.close() } catch (_: Exception) {}
                    try {
                        if (multicastLock?.isHeld == true) multicastLock.release()
                    } catch (_: Exception) {}
                }
                foundIps.toList()
            }
    }

    private var cmdSocket: Socket? = null
    private var eventSocket: Socket? = null
    private var cmdIn: DataInputStream? = null
    private var cmdOut: DataOutputStream? = null
    private var transactionId = 0
    private val commandLock = Any()

    private val imageExts = setOf(".jpg", ".jpeg", ".png", ".cr2", ".cr3", ".arw", ".nef", ".raf")
    private val videoExts = setOf(".mp4", ".mov", ".mxf", ".avi")

    override val displayName: String = "Kamera Wi-Fi ($cameraIp)"
    override val connectionType: String = "Wi-Fi"

    private fun nextTransactionId(): Int = ++transactionId

    private fun createWifiBoundSocket(): Socket {
        val wifiNetwork = resolveWifiNetwork(context)
        return wifiNetwork?.socketFactory?.createSocket() ?: Socket()
    }

    private fun ensureConnected() {
        if (cmdSocket?.isConnected == true && cmdSocket?.isClosed == false) return

        var lastError: Exception? = null
        for (attempt in 1..15) {
            try {
                openPtpIpChannelsAndSession()
                return
            } catch (e: Exception) {
                lastError = e
                closeSocketsQuietly()
                Thread.sleep(1000L)
            }
        }
        val reason = lastError?.let {
            "${it.javaClass.simpleName}: ${it.message ?: "Koneksi terputus oleh kamera"}"
        } ?: "Timeout menunggu konfirmasi OK di kamera"
        throw IllegalStateException(reason, lastError)
    }

    private fun acknowledgeUpnpDiscoveryIfPresent() {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifiManager?.createMulticastLock("LensDrop_Canon_SSDP")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        var udp: DatagramSocket? = null
        try {
            val wifiNet = resolveWifiNetwork(context, 1000L)
            val mSearch = (
                    "M-SEARCH * HTTP/1.1\r\n" +
                            "HOST: 239.255.255.250:1900\r\n" +
                            "MAN: \"ssdp:discover\"\r\n" +
                            "MX: 1\r\n" +
                            "ST: urn:schemas-canon-com:service:ICPO-SmartPhoneEOSSystemService:1\r\n\r\n"
                    ).toByteArray(StandardCharsets.UTF_8)

            udp = DatagramSocket().apply {
                reuseAddress = true
                soTimeout = 350
            }
            wifiNet?.bindSocket(udp)

            val targetGroup = InetAddress.getByName("239.255.255.250")
            repeat(2) {
                udp.send(DatagramPacket(mSearch, mSearch.size, targetGroup, 1900))
                Thread.sleep(80L)
            }

            var cameraLocationUrl: String? = null
            val buf = ByteArray(2048)
            val deadline = System.currentTimeMillis() + 1400L

            while (System.currentTimeMillis() < deadline) {
                try {
                    val resp = DatagramPacket(buf, buf.size)
                    udp.receive(resp)
                    if (resp.address.hostAddress != cameraIp) continue

                    val text = String(resp.data, 0, resp.length, StandardCharsets.UTF_8)
                    val loc = text.lines()
                        .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                        ?.substringAfter(':')
                        ?.trim()

                    if (!loc.isNullOrBlank()) {
                        cameraLocationUrl = loc
                        break
                    }
                } catch (_: Exception) {
                }
            }

            if (!cameraLocationUrl.isNullOrBlank()) {
                val url = URL(cameraLocationUrl)
                val upnpPort = url.port.takeIf { it > 0 } ?: 80
                val xmlBody = httpGetOverWifi(url.host, upnpPort, url.file.ifEmpty { "/" })

                val servicePath = Regex("<controlURL>([^<]+)</controlURL>", RegexOption.IGNORE_CASE)
                    .find(xmlBody)?.groupValues?.getOrNull(1)?.trim()
                    ?: Regex("<SCPDURL>([^<]+)</SCPDURL>", RegexOption.IGNORE_CASE)
                        .find(xmlBody)?.groupValues?.getOrNull(1)?.trim()

                if (!servicePath.isNullOrBlank()) {
                    val normalizedPath = if (servicePath.startsWith("/")) servicePath else "/$servicePath"
                    httpGetOverWifi(url.host, upnpPort, normalizedPath)
                }
            }
        } catch (_: Exception) {
        } finally {
            try { udp?.close() } catch (_: Exception) {}
            try {
                if (multicastLock?.isHeld == true) multicastLock.release()
            } catch (_: Exception) {}
        }
    }

    private fun httpGetOverWifi(host: String, targetPort: Int, path: String): String {
        val tcp = createWifiBoundSocket()
        return try {
            tcp.connect(InetSocketAddress(host, targetPort), 1500)
            tcp.soTimeout = 1500
            val req = "GET $path HTTP/1.1\r\n" +
                    "Host: $host:$targetPort\r\n" +
                    "User-Agent: CanonCameraConnect/3.0 Android\r\n" +
                    "Connection: close\r\n\r\n"
            tcp.getOutputStream().write(req.toByteArray(StandardCharsets.UTF_8))
            tcp.getOutputStream().flush()
            String(tcp.getInputStream().readBytes(), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            ""
        } finally {
            try { tcp.close() } catch (_: Exception) {}
        }
    }

    private fun sendFriendlyNameDeviceProp() {
        try {
            val out = cmdOut ?: return
            val input = cmdIn ?: return
            val txId = nextTransactionId()

            val reqBuf = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(1)
                .putShort(OP_SET_DEVICE_PROP_VALUE.toShort())
                .putInt(txId)
                .putInt(PROP_FRIENDLY_NAME)
                .array()
            sendPacket(out, PKT_OPERATION_REQUEST, reqBuf)

            val chars = clientFriendlyName + "\u0000"
            val strBytes = chars.toByteArray(StandardCharsets.UTF_16LE)
            val dataLen = 1 + strBytes.size

            val startPayload = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(txId)
                .putLong(dataLen.toLong())
                .array()
            sendPacket(out, PKT_START_DATA_PACKET, startPayload)

            val endPayload = ByteBuffer.allocate(4 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(txId)
                .put(chars.length.toByte())
                .put(strBytes)
                .array()
            sendPacket(out, PKT_END_DATA_PACKET, endPayload)

            while (true) {
                val (pktType, _) = readPacket(input)
                if (pktType == PKT_OPERATION_RESPONSE) break
            }
        } catch (_: Exception) {
        }
    }

    private fun openPtpIpChannelsAndSession() {
        acknowledgeUpnpDiscoveryIfPresent()

        val cSock = createWifiBoundSocket()
        cSock.connect(InetSocketAddress(cameraIp, port), 5000)
        cSock.soTimeout = 30000
        val outStream = DataOutputStream(cSock.getOutputStream())
        val inStream = DataInputStream(cSock.getInputStream())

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
            throw IllegalStateException("Kamera menolak koneksi PTP/IP (Type: 0x${ackType.toString(16)})")
        }

        val connectionNumber = ByteBuffer.wrap(ackPayload, 0, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int

        val eSock = createWifiBoundSocket()
        eSock.connect(InetSocketAddress(cameraIp, port), 5000)
        eSock.soTimeout = 0
        val eOut = DataOutputStream(eSock.getOutputStream())
        val eIn = DataInputStream(eSock.getInputStream())

        val eventInit = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(connectionNumber).array()
        sendPacket(eOut, PKT_INIT_EVENT_REQUEST, eventInit)
        val (eAckType, _) = readPacket(eIn)
        if (eAckType != PKT_INIT_EVENT_ACK) {
            cSock.close()
            eSock.close()
            throw IllegalStateException("Gagal inisialisasi Event Channel PTP/IP")
        }

        // Event Channel: baca event & balas PKT_PROBE_REQUEST (0x0D -> 0x0E)
        Thread {
            try {
                while (!eSock.isClosed) {
                    val (pktType, _) = readPacket(eIn)
                    if (pktType == PKT_PROBE_REQUEST) {
                        synchronized(eOut) {
                            sendPacket(eOut, PKT_PROBE_RESPONSE, ByteArray(0))
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()

        cmdSocket = cSock
        eventSocket = eSock
        cmdOut = outStream
        cmdIn = inStream
        transactionId = 0

        // 1. Buka Sesi PTP (Session ID = 1)
        executeOperation(OP_OPEN_SESSION, intArrayOf(1))

        // 1b. Daftarkan FriendlyName client (0xD402) ke kamera Canon
        synchronized(commandLock) {
            sendFriendlyNameDeviceProp()
        }

        // 2. Aktifkan mode remote/event Canon & kuras seluruh antrean event startup (0x9116)
        try {
            executeOperation(OP_CANON_SET_REMOTE_MODE, intArrayOf(1))
            executeOperation(OP_CANON_SET_EVENT_MODE, intArrayOf(1))
            repeat(5) {
                val (_, evData) = executeOperation(OP_CANON_GET_EVENT_DATA)
                if (evData.size <= 4) return@repeat
            }
        } catch (_: Exception) {
        }

        // 3. Polling ringan Canon GetEventData tiap 5 detik untuk menjaga sesi aktif
        Thread {
            try {
                while (!cSock.isClosed) {
                    Thread.sleep(5000L)
                    if (cSock.isClosed) break
                    try {
                        executeOperation(OP_CANON_GET_EVENT_DATA)
                    } catch (_: Exception) {
                        break
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
    }

    override suspend fun scanMedia(): List<CameraMediaItem> = withContext(Dispatchers.IO) {
        try {
            ensureConnected()
            val items = mutableListOf<CameraMediaItem>()
            val thumbCacheDir = File(context.cacheDir, "wifi_camera_thumbs").apply { mkdirs() }

            val storageIds = try {
                val (_, storageData) = executeOperation(OP_GET_STORAGE_IDS)
                parseUInt32Array(storageData)
            } catch (_: Exception) {
                val (_, canonStorageData) = executeOperation(OP_CANON_GET_STORAGE_IDS)
                parseUInt32Array(canonStorageData)
            }

            for (storageId in storageIds) {
                var handles = try {
                    val (_, hData) = executeOperation(
                        OP_GET_OBJECT_HANDLES,
                        intArrayOf(storageId, 0x00000000, 0x00000000)
                    )
                    parseUInt32Array(hData)
                } catch (_: Exception) {
                    intArrayOf()
                }

                if (handles.isEmpty()) {
                    val (_, hDataRoot) = executeOperation(
                        OP_GET_OBJECT_HANDLES,
                        intArrayOf(storageId, 0x00000000, 0xFFFFFFFF.toInt())
                    )
                    handles = parseUInt32Array(hDataRoot)
                }

                for (handle in handles) {
                    val parsed = fetchObjectMetadata(handle) ?: continue

                    val safeName = parsed.fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val thumbFile = File(thumbCacheDir, "thumb_${handle}_$safeName.jpg")

                    if (!thumbFile.exists() || thumbFile.length() == 0L) {
                        val thumbBytes = fetchObjectThumbnail(handle)
                        if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                            FileOutputStream(thumbFile).use { it.write(thumbBytes) }
                        }
                    }

                    if (thumbFile.exists() && thumbFile.length() > 0L) {
                        parsed.localCachedPath = thumbFile.absolutePath
                    }

                    items.add(parsed)
                }
            }
            items
        } catch (e: Exception) {
            closeSocketsQuietly()
            throw Exception(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName, e)
        }
    }

    private fun fetchObjectThumbnail(handle: Int): ByteArray? {
        try {
            val (_, data) = executeOperation(OP_GET_THUMB, intArrayOf(handle))
            if (data.isNotEmpty()) return data
        } catch (_: Exception) {
        }

        return try {
            val (_, canonData) = executeOperation(OP_CANON_GET_THUMB_EX, intArrayOf(handle))
            if (canonData.isNotEmpty()) canonData else null
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchObjectMetadata(handle: Int): CameraMediaItem? {
        try {
            val (_, infoData) = executeOperation(OP_GET_OBJECT_INFO, intArrayOf(handle))
            parseObjectInfo(handle, infoData)?.let { return it }
        } catch (_: Exception) {
        }

        return try {
            val (_, canonInfoData) = executeOperation(OP_CANON_GET_OBJECT_INFO_EX, intArrayOf(handle))
            parseCanonObjectInfoEx(handle, canonInfoData)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseCanonObjectInfoEx(handle: Int, data: ByteArray): CameraMediaItem? {
        if (data.size < 68) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val format = buf.getShort(4).toInt() and 0xFFFF
        if (format == 0x3001) return null

        val sizeBytes = buf.getInt(8).toLong() and 0xFFFFFFFFL

        val asUtf16 = String(data, 64, data.size - 64, StandardCharsets.UTF_16LE)
            .substringBefore('\u0000')
            .trim()
        val rawName = if (asUtf16.contains('.')) {
            asUtf16
        } else {
            String(data, 64, data.size - 64, StandardCharsets.UTF_8)
                .substringBefore('\u0000')
                .trim()
        }

        val ext = ".${rawName.substringAfterLast('.', "").lowercase()}"
        val isImg = ext in imageExts
        val isVid = ext in videoExts
        if (!isImg && !isVid) return null

        return CameraMediaItem(
            id = handle.toString(),
            fileName = rawName,
            extension = ext.uppercase(),
            mediaType = if (isImg) "Image" else "Video",
            fileSizeBytes = sizeBytes
        )
    }

    override suspend fun downloadFile(item: CameraMediaItem, stagingDir: File): File =
        withContext(Dispatchers.IO) {
            try {
                ensureConnected()
                stagingDir.mkdirs()
                val handle = item.id.toInt()
                val outFile = File(stagingDir, item.fileName)

                try {
                    val (_, fileBytes) = executeOperation(OP_GET_OBJECT, intArrayOf(handle))
                    if (fileBytes.isNotEmpty()) {
                        FileOutputStream(outFile).use { it.write(fileBytes) }
                        return@withContext outFile
                    }
                } catch (_: Exception) {
                }

                val chunkSize = 512 * 1024
                var offset = 0
                FileOutputStream(outFile).use { fos ->
                    while (true) {
                        val (_, chunk) = executeOperation(
                            OP_CANON_GET_PARTIAL_OBJECT,
                            intArrayOf(handle, offset, chunkSize)
                        )
                        if (chunk.isEmpty()) break
                        fos.write(chunk)
                        offset += chunk.size
                        if (chunk.size < chunkSize) break
                    }
                }
                outFile
            } catch (e: Exception) {
                closeSocketsQuietly()
                throw Exception(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName, e)
            }
        }

    private fun executeOperation(opCode: Int, params: IntArray = intArrayOf()): Pair<Int, ByteArray> =
        synchronized(commandLock) {
            val out = cmdOut ?: throw IllegalStateException("Socket belum terhubung.")
            val input = cmdIn ?: throw IllegalStateException("Socket belum terhubung.")
            val txId = nextTransactionId()

            val buf = ByteBuffer.allocate(10 + params.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(1)
            buf.putShort(opCode.toShort())
            buf.putInt(txId)
            params.forEach { buf.putInt(it) }

            sendPacket(out, PKT_OPERATION_REQUEST, buf.array())

            val dataCollector = ByteArrayOutputStream()
            while (true) {
                val (pktType, payload) = readPacket(input)
                when (pktType) {
                    PKT_START_DATA_PACKET -> {
                    }
                    PKT_DATA_PACKET, PKT_END_DATA_PACKET -> {
                        if (payload.size > 4) {
                            dataCollector.write(payload, 4, payload.size - 4)
                        }
                    }
                    PKT_OPERATION_RESPONSE -> {
                        val respCode = ByteBuffer.wrap(payload, 0, 2)
                            .order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                        if (respCode != 0x2001 && respCode != 0x201E) {
                            throw IllegalStateException(
                                "PTP Operation 0x${opCode.toString(16)} gagal: 0x${respCode.toString(16)}"
                            )
                        }
                        return@synchronized Pair(respCode, dataCollector.toByteArray())
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            Pair(0, ByteArray(0))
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
        if (data.size < 54) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val format = buf.getShort(4).toInt() and 0xFFFF
        if (format == 0x3001) return null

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

    private fun closeSocketsQuietly() {
        try { cmdSocket?.close() } catch (_: Exception) {}
        try { eventSocket?.close() } catch (_: Exception) {}
        cmdSocket = null
        eventSocket = null
        cmdIn = null
        cmdOut = null
    }

    override fun disconnect() {
        Thread {
            try {
                executeOperation(OP_CLOSE_SESSION)
            } catch (_: Exception) {
            } finally {
                closeSocketsQuietly()
            }
        }.start()
    }
}