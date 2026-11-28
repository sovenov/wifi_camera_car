package local.videowifi.viewer

import java.io.ByteArrayOutputStream
import kotlin.math.max

internal const val MAX_FRAME_BYTES = 3 * 1024 * 1024
private val START_CODE = byteArrayOf(0, 0, 0, 1)

internal data class VideoSize(val width: Int, val height: Int)

internal enum class VideoCodec(val mime: String) {
    AVC("video/avc"),
    HEVC("video/hevc"),
}

internal class VideoConfig(
    val codec: VideoCodec,
    val size: VideoSize,
    val parameterSets: List<ByteArray>,
) {
    fun codecSpecificData(): List<ByteArray> {
        if (codec == VideoCodec.AVC) return parameterSets.map { START_CODE + it }
        val data = ByteArrayOutputStream()
        parameterSets.forEach {
            data.write(START_CODE)
            data.write(it)
        }
        return listOf(data.toByteArray())
    }
}

internal data class Frame(
    val data: ByteArray,
    val timeUs: Long,
    val config: VideoConfig? = null,
    val key: Boolean = true,
)

internal fun monotonicUs(): Long = System.nanoTime() / 1000L

internal class FrameBytes(initialCapacity: Int = 8192, private val limit: Int = MAX_FRAME_BYTES) {
    private var bytes = ByteArray(initialCapacity)
    var size = 0
        private set

    fun add(value: Int): Boolean {
        if (!reserve(1)) return false
        bytes[size++] = value.toByte()
        return true
    }

    fun add(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Boolean {
        if (!reserve(length)) return false
        data.copyInto(bytes, size, offset, offset + length)
        size += length
        return true
    }

    fun copy() = bytes.copyOf(size)

    fun clear() {
        size = 0
    }

    private fun reserve(length: Int): Boolean {
        val needed = size + length
        if (needed > limit) return false
        if (needed > bytes.size) bytes = bytes.copyOf(max(needed, bytes.size * 2).coerceAtMost(limit))
        return true
    }
}

internal class AnnexBReader(private val onNal: (ByteArray) -> Unit) {
    private val nal = FrameBytes()
    private var started = false
    private var zeros = 0

    fun feed(bytes: ByteArray, length: Int) {
        for (index in 0 until length) {
            val byte = bytes[index].toInt() and 255
            if (byte == 0) {
                zeros = (zeros + 1).coerceAtMost(MAX_FRAME_BYTES)
                continue
            }
            if (byte == 1 && zeros >= 2) {
                if (started && nal.size > 0) onNal(nal.copy())
                nal.clear()
                started = true
            } else if (started) {
                if (nal.size + zeros >= MAX_FRAME_BYTES) {
                    nal.clear()
                    started = false
                } else {
                    repeat(zeros) { nal.add(0) }
                    nal.add(byte)
                }
            }
            zeros = 0
        }
    }
}

internal class AccessUnits(private val codec: VideoCodec, private val onFrame: (Frame) -> Unit) {
    private val unit = FrameBytes()
    private val parameters = arrayOfNulls<ByteArray>(if (codec == VideoCodec.AVC) 2 else 3)
    private var config: VideoConfig? = null
    private var hasSlice = false
    private var isKey = false
    private var skipping = false
    private var pts = 0L
    private var lastPts = -1L

    fun nal(bytes: ByteArray, timeUs: Long) {
        if (bytes.isEmpty() || (bytes[0].toInt() and 0x80) != 0) return
        if (codec == VideoCodec.AVC) {
            val type = bytes[0].toInt() and 31
            when (type) {
                7, 8 -> parameter(type - 7, bytes)
                9, 10, 11 -> flush()
                6 -> prefix(bytes)
                1, 2, 5 -> slice(bytes, timeUs, firstMacroblock(bytes) == 0, type == 5)
            }
        } else if (bytes.size >= 3) {
            val type = (bytes[0].toInt() ushr 1) and 63
            when (type) {
                32, 33, 34 -> parameter(type - 32, bytes)
                35, 36, 37 -> flush()
                39 -> prefix(bytes)
                40 -> if (hasSlice) append(bytes)
                in 0..31 -> slice(bytes, timeUs, bytes[2].toInt() and 0x80 != 0, type in 16..21)
            }
        }
    }

    private fun parameter(index: Int, bytes: ByteArray) {
        if (hasSlice) flush()
        if (bytes.size > 65536 || parameters[index]?.contentEquals(bytes) == true) return
        parameters[index] = bytes
        val sets = parameters.filterNotNull()
        if (sets.size == parameters.size) {
            val dimensions = if (codec == VideoCodec.AVC) readAvcSize(sets[0]) else readHevcSize(sets[1])
            config = dimensions?.let { VideoConfig(codec, it, sets) }
        }
    }

    private fun slice(bytes: ByteArray, timeUs: Long, first: Boolean, key: Boolean) {
        if (hasSlice && first) flush()
        if (!hasSlice) pts = timeUs
        hasSlice = true
        isKey = isKey || key
        append(bytes)
    }

    private fun prefix(bytes: ByteArray) {
        if (hasSlice) flush()
        append(bytes)
    }

    private fun append(bytes: ByteArray) {
        if (!skipping && (!unit.add(START_CODE) || !unit.add(bytes))) skipping = true
    }

    fun flush() {
        val parameters = config
        if (!skipping && hasSlice && parameters != null) {
            lastPts = max(pts, lastPts + 1)
            onFrame(Frame(unit.copy(), lastPts, parameters, isKey))
        }
        unit.clear()
        hasSlice = false
        isKey = false
        skipping = false
    }
}

private fun readAvcSize(nal: ByteArray): VideoSize? = runCatching {
    val bits = NalBits(nal)
    val profile = bits.read(8)
    bits.read(16)
    bits.ue()
    var chroma = 1
    if (profile in intArrayOf(44, 83, 86, 100, 110, 118, 122, 128, 134, 135, 138, 139, 144, 244)) {
        chroma = bits.ue()
        require(chroma in 0..3)
        val separateColourPlane = chroma == 3 && bits.flag()
        bits.ue()
        bits.ue()
        bits.flag()
        if (bits.flag()) {
            repeat(if (chroma == 3) 12 else 8) { index ->
                if (bits.flag()) {
                    var last = 8
                    var next = 8
                    repeat(if (index < 6) 16 else 64) {
                        if (next != 0) next = (last + bits.se()) and 255
                        if (next != 0) last = next
                    }
                }
            }
        }
        if (separateColourPlane) chroma = 0
    }
    bits.ue()
    when (bits.ue()) {
        0 -> bits.ue()
        1 -> {
            bits.flag()
            bits.se()
            bits.se()
            repeat(bits.ue().also { require(it <= 255) }) { bits.se() }
        }
    }
    bits.ue()
    bits.flag()
    val widthInBlocks = bits.ue() + 1
    val heightInBlocks = bits.ue() + 1
    require(widthInBlocks in 1..256 && heightInBlocks in 1..256)
    val frameFactor = if (bits.flag()) 1 else 2
    if (frameFactor == 2) bits.flag()
    bits.flag()
    var width = 16 * widthInBlocks
    var height = 16 * heightInBlocks * frameFactor
    if (bits.flag()) {
        val cropX = if (chroma == 1 || chroma == 2) 2 else 1
        val cropY = frameFactor * if (chroma == 1) 2 else 1
        width -= cropX * (bits.ue() + bits.ue())
        height -= cropY * (bits.ue() + bits.ue())
    }
    require(width in 16..4096 && height in 16..4096)
    VideoSize(width, height)
}.getOrNull()

private fun readHevcSize(nal: ByteArray): VideoSize? = runCatching {
    val bits = NalBits(nal, headerBytes = 2)
    bits.skip(4)
    val subLayers = bits.read(3)
    bits.skip(1 + 96)
    val profiles = BooleanArray(subLayers)
    val levels = BooleanArray(subLayers)
    for (index in 0 until subLayers) {
        profiles[index] = bits.flag()
        levels[index] = bits.flag()
    }
    if (subLayers > 0) bits.skip((8 - subLayers) * 2)
    for (index in 0 until subLayers) {
        if (profiles[index]) bits.skip(88)
        if (levels[index]) bits.skip(8)
    }
    bits.ue()
    val chroma = bits.ue()
    require(chroma in 0..3)
    if (chroma == 3) bits.flag()
    var width = bits.ue()
    var height = bits.ue()
    if (bits.flag()) {
        val cropX = if (chroma == 1 || chroma == 2) 2 else 1
        val cropY = if (chroma == 1) 2 else 1
        width -= cropX * (bits.ue() + bits.ue())
        height -= cropY * (bits.ue() + bits.ue())
    }
    require(width in 16..4096 && height in 16..4096)
    VideoSize(width, height)
}.getOrNull()

private fun firstMacroblock(nal: ByteArray): Int =
    runCatching { NalBits(nal, 16).ue() }.getOrDefault(-1)

private class NalBits(nal: ByteArray, maxBytes: Int = nal.size, headerBytes: Int = 1) {
    private val bytes = ByteArrayOutputStream(minOf(maxBytes, nal.size)).apply {
        var zeros = 0
        for (i in headerBytes until minOf(nal.size, maxBytes)) {
            val value = nal[i].toInt() and 255
            if (zeros >= 2 && value == 3) {
                zeros = 0
                continue
            }
            write(value)
            zeros = if (value == 0) zeros + 1 else 0
        }
    }.toByteArray()
    private var offset = 0

    fun skip(count: Int) {
        require(offset + count <= bytes.size * 8)
        offset += count
    }

    fun read(count: Int): Int {
        require(offset + count <= bytes.size * 8)
        var value = 0
        repeat(count) {
            value = (value shl 1) or ((bytes[offset / 8].toInt() shr (7 - offset % 8)) and 1)
            offset++
        }
        return value
    }

    fun flag() = read(1) != 0

    fun ue(): Int {
        var zeros = 0
        while (!flag()) require(++zeros <= 24)
        return (1 shl zeros) - 1 + read(zeros)
    }

    fun se(): Int {
        val value = ue()
        return if (value % 2 == 1) (value + 1) / 2 else -value / 2
    }
}
