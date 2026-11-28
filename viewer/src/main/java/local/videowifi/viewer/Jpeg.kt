package local.videowifi.viewer

internal fun ByteArray.u8(index: Int) = this[index].toInt() and 255
internal fun ByteArray.be16(index: Int) = (u8(index) shl 8) or u8(index + 1)
internal fun ByteArray.be32(index: Int): Long =
    (be16(index).toLong() shl 16) or be16(index + 2).toLong()

internal fun jpegSize(data: ByteArray): VideoSize? {
    if (data.size < 11 || data.be16(0) != 0xffd8) return null
    var index = 2
    while (index + 3 < data.size && data.u8(index++) == 255) {
        val marker = data.u8(index++)
        if (marker == 255) {
            index--
            continue
        }
        if (marker == 0xda || marker == 0xd9) return null
        val length = data.be16(index)
        if (length < 2 || index + length > data.size) return null
        if (marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc && length >= 8) {
            val height = data.be16(index + 3)
            val width = data.be16(index + 5)
            return if (width in 16..4096 && height in 16..4096) VideoSize(width, height) else null
        }
        index += length
    }
    return null
}

internal class JpegReader(private val onJpeg: (ByteArray) -> Unit) {
    private enum class State { START, MARKER, LENGTH_HIGH, LENGTH_LOW, SEGMENT, SCAN }

    private val frame = FrameBytes()
    private var state = State.START
    private var ff = false
    private var length = 0
    private var marker = 0

    fun feed(bytes: ByteArray, count: Int = bytes.size) {
        for (index in 0 until count) {
            val byte = bytes.u8(index)
            if (state == State.START) {
                if (ff && byte == 0xd8) begin()
                ff = byte == 255
                continue
            }
            if (!frame.add(byte)) {
                reset()
                continue
            }
            when (state) {
                State.MARKER, State.SCAN -> {
                    if (ff && byte != 255) {
                        when (byte) {
                            0xd8 -> begin()
                            0xd9 -> {
                                onJpeg(frame.copy())
                                reset()
                            }
                            0, 1, in 0xd0..0xd7 -> Unit
                            else -> {
                                marker = byte
                                state = State.LENGTH_HIGH
                            }
                        }
                    }
                    ff = byte == 255
                }
                State.LENGTH_HIGH -> {
                    length = byte shl 8
                    state = State.LENGTH_LOW
                }
                State.LENGTH_LOW -> {
                    length += byte - 2
                    if (length < 0) reset()
                    else if (length == 0) state = afterSegment()
                    else state = State.SEGMENT
                }
                State.SEGMENT -> if (--length == 0) state = afterSegment()
                State.START -> Unit
            }
        }
    }

    private fun afterSegment() = if (marker == 0xda) State.SCAN else State.MARKER

    private fun begin() {
        frame.clear()
        frame.add(255)
        frame.add(0xd8)
        state = State.MARKER
        ff = false
    }

    private fun reset() {
        frame.clear()
        state = State.START
        ff = false
    }
}

internal enum class JpegPacking { DETECT, RTP, INDEXED }

internal class UdpJpegs(private val format: JpegPacking = JpegPacking.DETECT, private val onJpeg: (ByteArray) -> Unit) {
    private class Group(val id: Long, val at: Long) {
        val parts = HashMap<Int, ByteArray>()
        var bytes = 0
        var first: Int? = null
        var last: Int? = null
    }

    private val indexed = ArrayDeque<Group>()
    private val rtp = ArrayDeque<Group>()
    private var completedId: Long? = null
    private var completedTimestamp: Long? = null

    fun packet(packet: ByteArray, length: Int, now: Long) {
        if (length < 9) return
        val payloadType = packet.u8(1) and 127
        val looksLikeRtp = packet.u8(0) == 0x80 && (payloadType == 26 || payloadType in 96..127)
        if (format == JpegPacking.RTP || (format == JpegPacking.DETECT && looksLikeRtp)) {
            if (length <= 20) return
            val timestamp = packet.be32(4)
            if (!newer(timestamp, completedTimestamp, 0xffffffffL)) return
            val sequence = packet.be16(2)
            val frame = group(rtp, timestamp, now)
            if (packet.u8(1) and 0x80 != 0) frame.last = sequence
            if (length >= 22 && packet.be16(20) == 0xffd8) frame.first = sequence
            if (add(frame, sequence, packet, 20, length) && complete(frame)) {
                completedTimestamp = timestamp
                rtp.remove(frame)
            }
        } else {
            val id = (packet.u8(0) or (packet.u8(1) shl 8)).toLong()
            if (!newer(id, completedId, 0xffffL)) return
            val count = packet.u8(2)
            val index = packet.u8(3)
            if (count == 0 || index >= count) return
            val frame = group(indexed, id, now)
            frame.first = 0
            frame.last = count - 1
            if (add(frame, index, packet, 8, length) && complete(frame)) {
                completedId = id
                indexed.remove(frame)
            }
        }
    }

    private fun newer(value: Long, last: Long?, mask: Long): Boolean =
        last == null || ((value - last) and mask) in 1..(mask / 2)

    private fun group(groups: ArrayDeque<Group>, id: Long, now: Long): Group {
        while (groups.isNotEmpty() && now - groups.first().at > 450_000) groups.removeFirst()
        groups.firstOrNull { it.id == id }?.let { return it }
        if (groups.size == 2) groups.removeFirst()
        return Group(id, now).also(groups::addLast)
    }

    private fun add(group: Group, index: Int, packet: ByteArray, from: Int, to: Int): Boolean {
        if (index in group.parts) return false
        val size = to - from
        if (size <= 0 || group.bytes + size > MAX_FRAME_BYTES || group.parts.size >= 2048) return false
        group.parts[index] = packet.copyOfRange(from, to)
        group.bytes += size
        return true
    }

    private fun complete(group: Group): Boolean {
        val first = group.first ?: return false
        val last = group.last ?: return false
        val expected = ((last - first) and 0xffff) + 1
        if (group.parts.size < expected) return false
        val reader = JpegReader(onJpeg)
        for (offset in 0 until expected) {
            val part = group.parts[(first + offset) and 0xffff] ?: return false
            reader.feed(part)
        }
        return true
    }
}
