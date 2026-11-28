package local.videowifi.viewer

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

internal fun savePicture(resolver: ContentResolver, bitmap: Bitmap, mirrorX: Boolean, mirrorY: Boolean) {
    val image = if (mirrorX || mirrorY) {
        val matrix = Matrix().apply { setScale(if (mirrorX) -1f else 1f, if (mirrorY) -1f else 1f) }
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    } else bitmap
    try {
        PendingMedia(resolver, true).use { file ->
            resolver.openOutputStream(file.uri)?.use {
                if (!image.compress(Bitmap.CompressFormat.JPEG, 94, it)) throw IOException("JPEG write failed")
            } ?: throw IOException("Could not open picture")
            file.publish()
        }
    } finally {
        if (image !== bitmap) image.recycle()
    }
}

private class PendingMedia(private val resolver: ContentResolver, photo: Boolean) : Closeable {
    val uri: Uri
    private var published = false

    init {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val directory = if (photo) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES
        val collection = if (photo) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val extension = if (photo) "jpg" else "mp4"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "WifiCamera_$time.$extension")
            put(MediaStore.MediaColumns.MIME_TYPE, if (photo) "image/jpeg" else "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/WiFi Camera")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        uri = resolver.insert(collection, values) ?: throw IOException("Could not create media file")
    }

    fun publish() {
        val visible = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (resolver.update(uri, visible, null, null) != 1) throw IOException("Could not publish media")
        published = true
    }

    override fun close() {
        if (!published) runCatching { resolver.delete(uri, null, null) }
    }
}

private class Mp4File(resolver: ContentResolver) : Closeable {
    private val file = PendingMedia(resolver, false)
    private val muxer = try {
        resolver.openFileDescriptor(file.uri, "rw")?.use {
            MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } ?: throw IOException("Could not open video file")
    } catch (e: Exception) {
        file.close()
        throw e
    }
    private var track = -1
    private var samples = 0
    private var closed = false

    fun format(format: MediaFormat) {
        check(track < 0)
        track = muxer.addTrack(format)
        muxer.start()
    }

    fun sample(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        check(track >= 0)
        muxer.writeSampleData(track, buffer, info)
        samples++
    }

    fun finish(): Boolean {
        if (closed) return false
        closed = true
        try {
            try {
                if (samples > 0) muxer.stop()
            } finally {
                muxer.release()
            }
            if (samples > 0) file.publish()
            return samples > 0
        } finally {
            file.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { muxer.release() }
        file.close()
    }
}

internal fun encodedFormat(config: VideoConfig): MediaFormat =
    MediaFormat.createVideoFormat(config.codec.mime, config.size.width, config.size.height).apply {
        config.codecSpecificData().forEachIndexed { index, data -> setByteBuffer("csd-$index", ByteBuffer.wrap(data)) }
    }

internal class EncodedRecording(resolver: ContentResolver, config: VideoConfig) : Closeable {
    private val file = Mp4File(resolver)
    private val info = MediaCodec.BufferInfo()
    private var origin: Long? = null
    private var previousPts = -1L

    init {
        try {
            file.format(encodedFormat(config))
        } catch (e: Exception) {
            file.close()
            throw e
        }
    }

    fun write(frame: Frame) {
        val base = origin ?: frame.timeUs.also { origin = it }
        previousPts = (frame.timeUs - base).coerceAtLeast(previousPts + 1)
        info.set(0, frame.data.size, previousPts, if (frame.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        file.sample(ByteBuffer.wrap(frame.data), info)
    }

    fun finish() = file.finish()
    override fun close() = file.close()
}

internal class JpegRecording(resolver: ContentResolver, source: VideoSize) : Closeable {
    private val size = recordingSize(source)
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val file = try {
        Mp4File(resolver)
    } catch (e: Exception) {
        codec.release()
        throw e
    }
    private val info = MediaCodec.BufferInfo()
    private val input: EncoderSurface
    private var firstPts: Long? = null
    private var lastPts = -1L
    private var closed = false

    init {
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_BIT_RATE, (size.width * size.height * 4).coerceAtLeast(380_000))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            input = EncoderSurface(codec.createInputSurface(), size)
            try {
                codec.start()
            } catch (e: Exception) {
                input.close()
                throw e
            }
        } catch (e: Exception) {
            runCatching { codec.release() }
            file.close()
            throw e
        }
    }

    fun wants(timeUs: Long) = lastPts < 0 || timeUs - lastPts >= 64_000L

    fun write(bitmap: Bitmap, timeUs: Long) {
        val base = firstPts ?: timeUs.also { firstPts = it }
        drain(false)
        input.draw(bitmap, (timeUs - base) * 1000)
        lastPts = timeUs
        drain(false)
    }

    private fun drain(end: Boolean) {
        val deadline = monotonicUs() + 1_500_000L
        do {
            when (val index = codec.dequeueOutputBuffer(info, if (end) 20_000L else 0L)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end) return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> file.format(codec.outputFormat)
                else -> if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val data = checkNotNull(codec.getOutputBuffer(index))
                            file.sample(data, info)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        } while (monotonicUs() < deadline)
    }

    fun finish(): Boolean {
        if (closed) return false
        return try {
            codec.signalEndOfInputStream()
            drain(true)
            file.finish()
        } finally {
            close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { input.close() }
        runCatching { codec.stop() }
        runCatching { codec.release() }
        file.close()
    }

    private fun recordingSize(source: VideoSize): VideoSize {
        val longEdge = maxOf(source.width, source.height)
        val shortEdge = minOf(source.width, source.height)
        val scale = min(1.0, min(960.0 / longEdge, 540.0 / shortEdge))
        fun align(value: Int) = (value * scale).toInt().coerceAtLeast(16) and -2
        return VideoSize(align(source.width), align(source.height))
    }
}
