package local.videowifi.viewer

import android.net.LinkProperties
import android.net.Network
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import kotlin.concurrent.thread

internal enum class CameraMode(val label: String, val port: Int) {
    AUTO("Автоматически по Wi-Fi", 0),
    RTSP("RTSP", 554),
    AVC_TCP("H.264 · TCP", 8080),
    HEVC_TCP("H.265 · TCP", 8080),
    JPEG_TCP("MJPEG · TCP", 8080),
    JPEG_UDP("MJPEG · UDP", 10900),
}

internal data class CameraRequest(val mode: CameraMode, val address: String) {
    fun valid() = mode == CameraMode.AUTO || address.isBlank() || manualAddress() != null

    private fun manualAddress(): URI? = runCatching {
        val uri = URI(if (mode == CameraMode.RTSP) address else "camera://$address")
        require(uri.scheme == (if (mode == CameraMode.RTSP) "rtsp" else "camera"))
        require(uri.userInfo == null && uri.fragment == null && uri.port in -1..65535 && uri.port != 0)
        require(numericAddress(uri.host) != null)
        require(mode == CameraMode.RTSP || (uri.path.isNullOrEmpty() && uri.query == null))
        uri
    }.getOrNull()

    fun onNetwork(network: Network, properties: LinkProperties): CameraEndpoint? {
        val address4 = properties.linkAddresses.mapNotNull { numericAddress(it.address.hostAddress) }
        val known = address4.firstOrNull { it.startsWith("192.168.") && it.split('.')[2].toInt() in 25..35 }
        val subnet = known?.split('.')?.get(2)?.toInt()
        val knownHost = subnet?.let { "192.168.$it.1" }
        if (mode == CameraMode.AUTO) {
            val host = knownHost ?: return null
            val detected = when (subnet) {
                27 -> CameraMode.RTSP
                26, 28, 29, 33 -> CameraMode.JPEG_UDP
                30, 32, 34 -> CameraMode.AVC_TCP
                31 -> CameraMode.JPEG_TCP
                35 -> CameraMode.HEVC_TCP
                else -> return null
            }
            val uri = if (detected == CameraMode.RTSP) URI("rtsp://$host:8080/?action=stream") else null
            return CameraEndpoint(network, host, uri?.port ?: detected.port, detected, uri)
        }

        val custom = if (address.isBlank()) null else manualAddress() ?: return null
        val gateway = properties.routes.firstOrNull { it.isDefaultRoute && numericAddress(it.gateway?.hostAddress) != null }
        val host = custom?.host ?: knownHost ?: gateway?.gateway?.hostAddress ?: return null
        if (address4.isEmpty()) return null
        val remote = InetAddress.getByAddress(parseIpv4(host) ?: return null)
        if (custom != null && properties.linkAddresses.none {
                android.net.IpPrefix(it.address, it.prefixLength).contains(remote)
            } && properties.routes.none { it.destination.prefixLength > 0 && it.matches(remote) }
        ) return null
        val rtsp = if (mode != CameraMode.RTSP) null else custom ?: if (subnet == 27) {
            URI("rtsp://$host:8080/?action=stream")
        } else URI("rtsp://$host/")
        val port = (custom?.port ?: rtsp?.port ?: -1).takeIf { it > 0 } ?: mode.port
        return CameraEndpoint(network, host, port, mode, rtsp)
    }
}

private fun numericAddress(host: String?) = host?.takeIf { parseIpv4(it) != null }

private fun parseIpv4(host: String): ByteArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    return ByteArray(4) { index ->
        val number = parts[index].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        number.toByte()
    }
}

internal data class CameraEndpoint(
    val network: Network,
    val host: String,
    val port: Int,
    val mode: CameraMode,
    val rtsp: URI?,
) {
    val vendor = host.matches(Regex("192\\.168\\.(2[5-9]|3[0-5])\\.1"))
}

internal class CameraConnection(
    private val endpoint: CameraEndpoint,
    private val onAttempt: (String?) -> Unit,
    private val onFrame: (Frame) -> Unit,
) : Closeable {
    @Volatile private var closed = false
    private var sockets: Attempt? = null
    private lateinit var worker: Thread

    fun start() {
        worker = thread(name = "Camera Wi-Fi") { receive() }
    }

    override fun close() {
        synchronized(this) {
            closed = true
            sockets?.close()
        }
        if (::worker.isInitialized) worker.interrupt()
    }

    private fun receive() {
        var retryDelay = 180L
        if (!closed) onAttempt(null)
        while (!closed) {
            val attempt = synchronized(this) {
                if (closed) return
                Attempt(endpoint).also { sockets = it }
            }
            val startedUs = monotonicUs()
            val reason = try {
                attempt.use {
                    it.stream { frame ->
                        if (monotonicUs() - startedUs >= 2_500_000) retryDelay = 180
                        if (!closed) onFrame(frame)
                    }
                }
                "Поток камеры завершился"
            } catch (_: InterruptedException) {
                return
            } catch (e: IOException) {
                when (e) {
                    is SocketTimeoutException -> "Камера не присылает видео"
                    is RtspException -> e.message
                    else -> "Соединение с камерой потеряно"
                }
            } catch (_: SecurityException) {
                "Android ограничил доступ к сети камеры"
            } finally {
                synchronized(this) { sockets = null }
            }
            if (!closed) onAttempt(reason)
            try {
                if (!closed) Thread.sleep(retryDelay)
            } catch (_: InterruptedException) {
                return
            }
            retryDelay = (retryDelay * 2).coerceAtMost(2_000)
        }
    }

    private class Attempt(private val endpoint: CameraEndpoint) : Closeable {
        private val host = InetAddress.getByAddress(parseIpv4(endpoint.host)!!)
        private val sockets = ArrayList<Closeable>(3)
        private var closed = false
        private val progress = StreamProgress(endpoint.mode != CameraMode.JPEG_UDP, monotonicUs())

        fun stream(onFrame: (Frame) -> Unit) {
            val accept: (Frame) -> Unit = {
                val now = monotonicUs()
                checkVideo(now)
                progress.frame(now)
                onFrame(it)
            }
            when (endpoint.mode) {
                CameraMode.JPEG_UDP -> udp(accept)
                CameraMode.RTSP -> {
                    if (endpoint.vendor) datagram().use { startVendor(it) }
                    connect().use { socket ->
                        RtspClient(socket, checkNotNull(endpoint.rtsp), accept,
                            { checkVideo() }, ::receivedPayload).stream()
                    }
                }
                CameraMode.AVC_TCP, CameraMode.HEVC_TCP, CameraMode.JPEG_TCP -> tcp(accept)
                CameraMode.AUTO -> error("An endpoint must have a concrete protocol")
            }
        }

        private fun tcp(accept: (Frame) -> Unit) {
            if (endpoint.vendor) datagram().use { startVendor(it) }
            connect().use { socket ->
                val input = socket.getInputStream()
                val bytes = ByteArray(32 * 1024)
                val feed: (ByteArray, Int) -> Unit
                if (endpoint.mode == CameraMode.JPEG_TCP) {
                    val parser = JpegReader { accept(Frame(it, monotonicUs())) }
                    feed = parser::feed
                } else {
                    val codec = if (endpoint.mode == CameraMode.HEVC_TCP) VideoCodec.HEVC else VideoCodec.AVC
                    val units = AccessUnits(codec, accept)
                    val parser = AnnexBReader { units.nal(it, monotonicUs()) }
                    feed = parser::feed
                }
                while (!Thread.currentThread().isInterrupted) {
                    val length = try {
                        input.read(bytes)
                    } catch (_: SocketTimeoutException) {
                        checkVideo()
                        continue
                    }
                    if (length < 0) throw IOException("End of camera stream")
                    receivedPayload()
                    feed(bytes, length)
                }
            }
        }

        private fun udp(accept: (Frame) -> Unit) {
            datagram(endpoint.port).use { incoming ->
                datagram().use { command ->
                    if (endpoint.vendor) startVendor(command)
                    val packing = when (endpoint.host) {
                        "192.168.28.1" -> JpegPacking.RTP
                        "192.168.29.1", "192.168.33.1" -> JpegPacking.INDEXED
                        else -> JpegPacking.DETECT
                    }
                    val assembler = UdpJpegs(packing) { accept(Frame(it, monotonicUs())) }
                    val packet = DatagramPacket(ByteArray(4096), 4096)
                    var nextKeepalive = 0L
                    while (!Thread.currentThread().isInterrupted) {
                        val now = monotonicUs()
                        if (endpoint.vendor && now >= nextKeepalive) {
                            command.sendTo(20000, boardCommand(0xd0, 1))
                            nextKeepalive = now + 500_000L
                        }
                        try {
                            packet.length = packet.data.size
                            incoming.receive(packet)
                            if (packet.address == host) assembler.packet(packet.data, packet.length, monotonicUs())
                        } catch (_: SocketTimeoutException) {
                            // Keep the control channel running even while no media packets arrive.
                        }
                        checkVideo()
                    }
                }
            }
        }

        private fun startVendor(socket: DatagramSocket) {
            socket.sendTo(20001, byteArrayOf(70, 68, 87, 78, 1, 0, 1, 0, 1, 0, 0))
            if (endpoint.mode == CameraMode.JPEG_TCP) {
                repeat(3) {
                    socket.sendTo(20000, boardCommand(0xd0, 2))
                    Thread.sleep(30)
                }
            }
            socket.sendTo(20000, boardCommand(0x10, 0))
            Thread.sleep(25)
            val configure = boardCommand(0x20, 0)
            val rawVideo = endpoint.mode == CameraMode.AVC_TCP || endpoint.mode == CameraMode.HEVC_TCP
            socket.sendTo(20000, if (rawVideo) configure else configure.copyOf(11))
            Thread.sleep(25)
            repeat(2) {
                socket.sendTo(20000, boardCommand(0xd0, 1))
                Thread.sleep(25)
            }
        }

        private fun boardCommand(command: Int, argument: Int) =
            byteArrayOf(74, 72, 67, 77, 68, command.toByte(), argument.toByte())

        private fun DatagramSocket.sendTo(port: Int, bytes: ByteArray) {
            send(DatagramPacket(bytes, bytes.size, host, port))
        }

        private fun connect(): Socket = track(endpoint.network.socketFactory.createSocket()).apply {
            keepAlive = true
            tcpNoDelay = true
            soTimeout = if (endpoint.mode == CameraMode.RTSP) 2_700 else 200
            connect(InetSocketAddress(host, endpoint.port), 1_600)
        }

        private fun datagram(port: Int = 0): DatagramSocket = track(DatagramSocket(null)).apply {
            endpoint.network.bindSocket(this)
            if (port != 0) receiveBufferSize = 384 * 1024
            bind(InetSocketAddress(port))
            soTimeout = 220
        }

        private fun receivedPayload() {
            val now = monotonicUs()
            checkVideo(now)
            progress.payload(now)
        }

        private fun checkVideo(now: Long = monotonicUs()) {
            if (progress.expired(now)) throw SocketTimeoutException("No fresh video data")
        }

        @Synchronized private fun <T : Closeable> track(socket: T): T {
            if (closed) {
                socket.close()
                throw SocketException("Camera connection closed")
            }
            sockets += socket
            return socket
        }

        @Synchronized override fun close() {
            closed = true
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }
    }
}
