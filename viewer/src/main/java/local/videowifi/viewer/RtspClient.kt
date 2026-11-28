package local.videowifi.viewer

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.Locale

internal class RtspException(message: String) : IOException(message)

internal class RtspClient(
    private val socket: Socket,
    private val uri: URI,
    private val onFrame: (Frame) -> Unit,
    private val checkVideo: () -> Unit,
    private val receivedPayload: () -> Unit,
) {
    private val input = BufferedInputStream(socket.getInputStream(), 32 * 1024)
    private val output = socket.getOutputStream()
    private val interleavedPacket = ByteArray(65535)
    private var sequence = 0
    private var session: String? = null
    private var mediaChannel = 0
    private var onPacket: ((ByteArray, Int) -> Unit)? = null

    fun stream() {
        val target = uri.toASCIIString()
        request("OPTIONS", target)
        val sdp = request("DESCRIBE", target, "Accept: application/sdp\r\n").success()
        val track = trackFrom(sdp.body)
        val assembler = RtpAvc(track.payloadType, onFrame)
        track.parameters.forEach(assembler::parameter)
        val base = sdp.headers["content-base"] ?: sdp.headers["content-location"] ?: target
        val mediaUrl = resolveTrack(base, track.control)
        val setup = request("SETUP", mediaUrl, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n").success()
        val fullSession = setup.headers["session"] ?: throw RtspException("RTSP: камера не открыла сессию")
        session = fullSession.substringBefore(';').trim()
        val transport = setup.headers["transport"].orEmpty()
        val interleaved = Regex("interleaved=(\\d+)-\\d+", RegexOption.IGNORE_CASE).find(transport)
        if (!transport.contains("TCP", true) && interleaved == null) {
            throw RtspException("RTSP: камера не согласовала передачу по TCP")
        }
        mediaChannel = interleaved?.groupValues?.get(1)?.toIntOrNull() ?: 0
        onPacket = assembler::packet
        request("PLAY", resolveTrack(base, track.aggregateControl, target), "Range: npt=0.000-\r\n").success()
        socket.soTimeout = TCP_IDLE_TIMEOUT_MS

        val timeout = Regex("timeout=(\\d+)", RegexOption.IGNORE_CASE).find(fullSession)
            ?.groupValues?.get(1)?.toIntOrNull()?.div(2)?.coerceIn(3, 25) ?: 15
        val interval = timeout * 1_000_000L
        var renewAt = monotonicUs() + interval
        while (!Thread.currentThread().isInterrupted) {
            readMessage()
            checkVideo()
            val now = monotonicUs()
            if (now >= renewAt) {
                send("OPTIONS", target)
                renewAt = now + interval
            }
        }
    }

    private fun request(method: String, target: String, headers: String = ""): Reply {
        val requestSequence = send(method, target, headers)
        val deadline = monotonicUs() + 3_000_000L
        while (monotonicUs() < deadline) {
            val reply = readMessage()
            if (reply != null && (reply.headers["cseq"]?.toIntOrNull() ?: requestSequence) == requestSequence) {
                return reply
            }
        }
        throw RtspException("RTSP: камера не ответила на $method")
    }

    private fun send(method: String, target: String, headers: String = ""): Int {
        val requestSequence = ++sequence
        val request = buildString {
            append("$method $target RTSP/1.0\r\nCSeq: $requestSequence\r\n")
            append("User-Agent: WifiCamera/1.0\r\n")
            session?.let { append("Session: $it\r\n") }
            append(headers)
            append("\r\n")
        }
        output.write(request.toByteArray(Charsets.US_ASCII))
        output.flush()
        return requestSequence
    }

    private fun readMessage(): Reply? {
        val first = readByte()
        if (first == '$'.code) {
            val channel = readByte()
            val length = (readByte() shl 8) or readByte()
            var count = 0
            while (count < length) {
                val read = input.read(interleavedPacket, count, length - count)
                if (read == -1) throw EOFException()
                count += read
            }
            if (channel == mediaChannel) {
                receivedPayload()
                onPacket?.invoke(interleavedPacket, length)
            }
            return null
        }
        val start = line(first)
        if (start.isBlank()) return null
        val headers = HashMap<String, String>()
        var ended = false
        repeat(64) {
            if (!ended) {
                val header = line(readByte())
                if (header.isEmpty()) ended = true
                else {
                    val colon = header.indexOf(':')
                    if (colon > 0) headers[header.substring(0, colon).lowercase(Locale.ROOT)] =
                        header.substring(colon + 1).trim()
                }
            }
        }
        if (!ended) throw RtspException("RTSP: слишком длинный ответ")
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 0..96_000) throw RtspException("RTSP: некорректный размер ответа")
        val body = input.readNBytes(length)
        if (body.size != length) throw EOFException()
        if (!start.startsWith("RTSP/")) {
            val cseq = headers["cseq"]?.toIntOrNull() ?: return null
            output.write("RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            return null
        }
        val status = start.split(' ', limit = 3).getOrNull(1)?.toIntOrNull()
            ?: throw RtspException("RTSP: неизвестный ответ камеры")
        return Reply(status, headers, body.toString(Charsets.UTF_8))
    }

    private fun readByte(): Int = input.read().also { if (it == -1) throw EOFException() }

    private fun line(first: Int): String {
        val text = StringBuilder()
        var byte = first
        while (byte != '\n'.code) {
            if (text.length >= 4096) throw RtspException("RTSP: слишком длинная строка")
            if (byte != '\r'.code) text.append(byte.toChar())
            byte = readByte()
        }
        return text.toString()
    }

    private data class Reply(val status: Int, val headers: Map<String, String>, val body: String) {
        fun success(): Reply {
            if (status == 401) throw RtspException("RTSP: камера требует авторизацию")
            if (status !in 200..299) throw RtspException("RTSP: камера вернула $status")
            return this
        }
    }

    private data class Track(
        val payloadType: Int,
        val control: String?,
        val aggregateControl: String?,
        val parameters: List<ByteArray>,
    )

    private fun trackFrom(sdp: String): Track {
        var aggregate: String? = null
        var inMedia = false
        var isVideo = false
        var control: String? = null
        var payload: Int? = null
        val fmtp = HashMap<Int, String>()
        for (line in sdp.lineSequence().map(String::trim)) {
            if (line.startsWith("m=")) {
                if (payload != null) break
                inMedia = true
                isVideo = line.startsWith("m=video ")
                control = null
                fmtp.clear()
            } else if (line.startsWith("a=control:")) {
                if (!inMedia) aggregate = line.substringAfter(':')
                if (isVideo) control = line.substringAfter(':')
            } else if (isVideo && line.startsWith("a=rtpmap:")) {
                val map = line.substringAfter(':')
                if (map.substringAfter(' ').startsWith("H264/", true)) {
                    payload = map.substringBefore(' ').toIntOrNull()
                }
            } else if (isVideo && line.startsWith("a=fmtp:")) {
                val type = line.substringAfter(':').substringBefore(' ').toIntOrNull() ?: continue
                fmtp[type] = line.substringAfter(' ')
            }
        }
        val type = payload?.takeIf { it in 0..127 } ?: throw RtspException("RTSP: нужен видеопоток H.264")
        val parameters = fmtp[type]?.split(';')
            ?.firstOrNull { it.trim().startsWith("sprop-parameter-sets=") }
            ?.substringAfter('=')?.split(',')
            ?.mapNotNull { runCatching { Base64.getDecoder().decode(it.trim()) }.getOrNull() }
            .orEmpty()
        return Track(type, control, aggregate, parameters)
    }

    private fun resolveTrack(base: String, control: String?, fallback: String = base): String {
        if (control == null || control == "*") return fallback
        return runCatching {
            val track = URI(control)
            val sessionUri = URI(base)
            val root = URI(sessionUri.scheme, sessionUri.authority,
                sessionUri.path.orEmpty().trimEnd('/') + "/", null, null)
            val resolved = root.resolve(track)
            require(resolved.scheme == "rtsp" && resolved.host == uri.host)
            resolved.toASCIIString()
        }.getOrElse { throw RtspException("RTSP: неверный адрес видеоканала") }
    }
}

internal class RtpAvc(private val payloadType: Int, onFrame: (Frame) -> Unit) {
    private val units = AccessUnits(VideoCodec.AVC, onFrame)
    private val fragment = FrameBytes()
    private val nals = ArrayList<ByteArray>()
    private var bytes = 0
    private var timestamp: Long? = null
    private var clockOrigin: Long? = null
    private var generationStart = 0L
    private var expectedSequence: Int? = null
    private var dropped = false
    private var requiresKey = true

    fun parameter(nal: ByteArray) = units.nal(nal, 0)

    fun packet(packet: ByteArray, length: Int = packet.size) {
        if (length < 13 || packet.u8(0) ushr 6 != 2 || packet.u8(1) and 127 != payloadType) return
        var offset = 12 + 4 * (packet.u8(0) and 15)
        if (packet.u8(0) and 0x10 != 0) {
            if (offset + 4 > length) return
            offset += 4 + 4 * packet.be16(offset + 2)
        }
        val end = length - if (packet.u8(0) and 0x20 == 0) 0 else packet.u8(length - 1)
        if (offset >= end) return
        val stamp = packet.be32(4)
        val sequence = packet.be16(2)
        val expected = expectedSequence
        if (timestamp != stamp) {
            if (dropped || fragment.size > 0 || nals.isNotEmpty()) requiresKey = true
            reset()
            timestamp = stamp
        }
        if (expected != null && sequence != expected) dropped = true
        expectedSequence = (sequence + 1) and 0xffff
        if (!dropped) {
            val nalType = packet.u8(offset) and 31
            when (nalType) {
                in 1..23 -> add(packet, offset, end)
                24 -> {
                    var next = offset + 1
                    while (next + 2 <= end && !dropped) {
                        val length = packet.be16(next)
                        if (length == 0 || next + 2 + length > end) {
                            dropped = true
                            break
                        }
                        next += 2
                        add(packet, next, next + length)
                        next += length
                    }
                }
                28 -> fu(packet, offset, end)
                else -> dropped = true
            }
        }
        if (packet.u8(1) and 0x80 == 0) return
        if (dropped || fragment.size != 0) requiresKey = true
        if (!dropped && fragment.size == 0 && nals.isNotEmpty()) {
            if (clockOrigin == null || ((stamp - clockOrigin!!) and 0xffffffffL) > 0x7fffffffL) {
                clockOrigin = stamp
                generationStart = monotonicUs()
            }
            val time = generationStart + ((stamp - clockOrigin!!) and 0xffffffffL) * 1_000_000 / 90_000
            if (requiresKey && nals.any { it.u8(0) and 31 == 5 }) requiresKey = false
            nals.forEach {
                if (!requiresKey || it.u8(0) and 31 in 7..8) units.nal(it, time)
            }
            units.flush()
        }
        reset()
    }

    private fun fu(packet: ByteArray, offset: Int, end: Int) {
        if (end <= offset + 2) {
            dropped = true
            return
        }
        val header = packet.u8(offset + 1)
        if (header and 0x80 != 0) {
            fragment.clear()
            fragment.add((packet.u8(offset) and 0xe0) or (header and 31))
        }
        if (fragment.size == 0 || !fragment.add(packet, offset + 2, end - offset - 2)) {
            dropped = true
            return
        }
        if (header and 0x40 != 0) {
            val nal = fragment.copy()
            add(nal, 0, nal.size)
            fragment.clear()
        }
    }

    private fun add(packet: ByteArray, from: Int, to: Int) {
        val length = to - from
        if (bytes + length > MAX_FRAME_BYTES || nals.size >= 256) dropped = true
        else {
            nals += packet.copyOfRange(from, to)
            bytes += length
        }
    }

    private fun reset() {
        fragment.clear()
        nals.clear()
        bytes = 0
        dropped = false
    }
}
