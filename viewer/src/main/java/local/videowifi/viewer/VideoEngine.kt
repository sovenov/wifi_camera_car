package local.videowifi.viewer

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface

internal enum class Recording { IDLE, WAITING, ACTIVE }

internal class VideoEngine(
    private val resolver: ContentResolver,
    private val reportSize: (Long, VideoSize) -> Unit,
    private val reportPreview: (Long, Surface, Boolean) -> Unit,
    private val reportPreviewError: (Long, String) -> Unit,
    private val reportRecording: (Recording, String?) -> Unit,
) {
    private val thread = HandlerThread("Camera video").apply { start() }
    private val worker = Handler(thread.looper)
    private val queueLock = Any()
    private val queue = ArrayDeque<LiveFrame>()
    private var queueBytes = 0
    private var scheduled = false
    private var streamGap = false
    private var frameNumber = 0L
    @Volatile private var requestedEpoch = Long.MIN_VALUE
    @Volatile private var closed = false
    @Volatile private var newestFrame: FrameStamp? = null

    private var epoch = Long.MIN_VALUE
    private var surface: Surface? = null
    private var viewport: VideoSize? = null
    private var errorReported = false
    private var frameReported = false
    private var lastDrawnUs = 0L
    private val previewRate = PreviewFrameRate()
    private var size: VideoSize? = null
    private var videoConfig: VideoConfig? = null
    private val gop = ArrayDeque<LiveFrame>()
    private var gopBytes = 0
    private var lastJpeg: LiveFrame? = null
    private var jpegBitmap: Bitmap? = null
    private val jpegOptions = BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    private val jpegPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val jpegDestination = Rect()
    private var decoder: VideoDecoder? = null
    private var retryDecoderAt = 0L

    private var recording = Recording.IDLE
    private var encodedWriter: EncodedRecording? = null
    private var jpegWriter: JpegRecording? = null
    private val recordingDeadline = Runnable {
        if (recording == Recording.WAITING) finishRecording("Камера не дала кадр для начала записи")
    }
    private val previewDeadline = object : Runnable {
        override fun run() {
            val target = surface ?: return
            if (!frameReported || closed) return
            // At low FPS, keep the last picture while new frames are arriving and waiting for their turn.
            val lastInputUs = newestFrame?.receivedUs ?: lastDrawnUs
            val lastActiveUs = lastInputUs.coerceIn(lastDrawnUs, lastDrawnUs + previewRate.intervalUs)
            val remaining = 500_000 - (monotonicUs() - lastActiveUs)
            if (remaining > 0) {
                worker.postDelayed(this, (remaining / 1_000).coerceAtLeast(1))
            } else {
                frameReported = false
                reportPreview(epoch, target, false)
            }
        }
    }

    fun begin(epoch: Long) {
        synchronized(queueLock) {
            if (closed || epoch <= requestedEpoch) return
            requestedEpoch = epoch
            queue.clear()
            queueBytes = 0
            streamGap = false
            newestFrame = null
            worker.post {
                if (epoch == requestedEpoch) {
                    resetStream()
                    this.epoch = epoch
                    synchronized(queueLock) { scheduleLocked() }
                }
            }
        }
    }

    fun offer(epoch: Long, frame: Frame) {
        synchronized(queueLock) {
            if (closed || epoch != requestedEpoch) return
            if (frame.config == null) {
                queue.clear()
                queueBytes = 0
            } else if (queue.size >= 70 || queueBytes + frame.data.size > 4 * 1024 * 1024) {
                queue.clear()
                queueBytes = 0
                streamGap = true
            }
            val stamp = FrameStamp(++frameNumber, monotonicUs(), frame.timeUs)
            queue.addLast(LiveFrame(frame, stamp))
            newestFrame = stamp
            queueBytes += frame.data.size
            scheduleLocked()
        }
    }

    fun preview(target: Surface?) {
        worker.post {
            if (closed || surface === target) return@post
            releaseDecoder()
            surface = target
            previewRate.reset()
            worker.removeCallbacks(previewDeadline)
            frameReported = false
            errorReported = false
            retryDecoderAt = 0L
            if (target == null) {
                if (recording == Recording.IDLE) releaseJpeg()
                return@post
            }
            lastJpeg?.let { renderJpeg(it, false) }
            videoConfig?.let { config ->
                if (gop.isNotEmpty()) {
                    ensureDecoder(config)
                    gop.forEach { decoder?.offer(it) }
                }
            }
        }
    }

    fun toggleRecording() {
        worker.post {
            if (closed) return@post
            if (recording != Recording.IDLE) {
                finishRecording()
            } else if (size != null && epoch == requestedEpoch) {
                setRecording(Recording.WAITING, null)
                worker.postDelayed(recordingDeadline, 5_000)
            } else {
                reportRecording(Recording.IDLE, "Поток камеры пока недоступен")
            }
        }
    }

    fun previewSize(width: Int, height: Int) {
        worker.post { viewport = VideoSize(width, height) }
    }

    fun setPreviewFps(fps: Int?) {
        worker.post { previewRate.setLimit(fps) }
    }

    fun releasePreview(target: Surface, texture: SurfaceTexture) {
        // The TextureView transfers ownership so the decoder can detach before the buffers are freed.
        val release = {
            if (surface === target) {
                releaseDecoder()
                surface = null
            }
            target.release()
            texture.release()
        }
        if (!worker.post(release)) {
            target.release()
            texture.release()
        }
    }

    fun close() {
        synchronized(queueLock) {
            if (closed) return
            closed = true
            queue.clear()
            queueBytes = 0
            newestFrame = null
            worker.post {
                resetStream()
                thread.quitSafely()
            }
        }
    }

    private fun scheduleLocked() {
        if (!scheduled && queue.isNotEmpty()) {
            scheduled = true
            worker.post(::drain)
        }
    }

    private fun drain() {
        repeat(5) {
            val gap: Boolean
            val current = synchronized(queueLock) {
                if (closed || epoch != requestedEpoch || queue.isEmpty()) {
                    scheduled = false
                    return
                }
                gap = streamGap
                streamGap = false
                queue.removeFirst().also { queueBytes -= it.frame.data.size }
            }
            if (gap) {
                clearGop()
                releaseDecoder()
                finishRecording("Поток прервался")
            }
            val config = current.frame.config
            if (config == null) handleJpeg(current) else handleEncoded(current, config)
        }
        synchronized(queueLock) {
            scheduled = false
            scheduleLocked()
        }
    }

    private fun handleEncoded(current: LiveFrame, config: VideoConfig) {
        val frame = current.frame
        if (videoConfig !== config) {
            if (encodedWriter != null) finishRecording("Формат камеры изменился")
            videoConfig = config
            clearGop()
            releaseDecoder()
            retryDecoderAt = 0L
            changeSize(config.size)
        }
        if (frame.key) clearGop()
        if (frame.key || gop.isNotEmpty()) {
            gop.addLast(current)
            gopBytes += frame.data.size
            if (gopBytes > 3 * 1024 * 1024 || gop.size > 90) clearGop()
        }
        if (decoder == null && frame.key && monotonicUs() >= retryDecoderAt) ensureDecoder(config)
        decoder?.offer(current)

        if (recording != Recording.IDLE) runCatching {
            if (frame.key && encodedWriter == null) {
                encodedWriter = EncodedRecording(resolver, config)
                setRecording(Recording.ACTIVE, null)
            }
            encodedWriter?.write(frame)
        }.onFailure(::recordingFailed)
    }

    private fun handleJpeg(current: LiveFrame) {
        val frame = current.frame
        val dimensions = jpegSize(frame.data) ?: return
        if (dimensions != size && jpegWriter != null) finishRecording("Формат камеры изменился")
        changeSize(dimensions)
        lastJpeg = current
        val record = recording != Recording.IDLE && jpegWriter?.wants(frame.timeUs) != false
        if (surface != null || record) renderJpeg(current, record)
    }

    private fun renderJpeg(current: LiveFrame, record: Boolean) {
        val nowUs = monotonicUs()
        val target = surface?.takeIf {
            it.isValid && isFresh(current.stamp, newestFrame, nowUs, 1) && previewRate.tryStart(nowUs)
        }
        if (target == null && !record) return
        val frame = current.frame
        val dimensions = size ?: return
        var sampleSize = 1
        while (dimensions.width.toLong() * dimensions.height / (sampleSize * sampleSize) > 1_600_000) {
            sampleSize *= 2
        }
        val output = viewport
        if (output != null && output.width > 0 && output.height > 0 && recording == Recording.IDLE) {
            while (dimensions.width / (sampleSize * 2) >= output.width
                && dimensions.height / (sampleSize * 2) >= output.height) {
                sampleSize *= 2
            }
        }
        jpegOptions.inSampleSize = sampleSize
        jpegOptions.inBitmap = jpegBitmap
        val image = try {
            BitmapFactory.decodeByteArray(frame.data, 0, frame.data.size, jpegOptions)
        } catch (_: IllegalArgumentException) {
            releaseJpeg()
            BitmapFactory.decodeByteArray(frame.data, 0, frame.data.size, jpegOptions)
        } finally {
            jpegOptions.inBitmap = null
        } ?: return
        if (jpegBitmap !== image) {
            releaseJpeg()
            jpegBitmap = image
        }
        if (target != null && target.isValid && isFresh(current.stamp, newestFrame, monotonicUs(), 1)) {
            runCatching {
                val canvas = target.lockCanvas(null)
                try {
                    jpegDestination.set(0, 0, canvas.width, canvas.height)
                    canvas.drawBitmap(image, null, jpegDestination, jpegPaint)
                } finally {
                    target.unlockCanvasAndPost(canvas)
                }
                visible(target)
            }.onFailure {
                if (target.isValid) previewFailed(it)
            }
        }
        if (record) runCatching {
            if (jpegWriter == null) {
                jpegWriter = JpegRecording(resolver, dimensions)
                setRecording(Recording.ACTIVE, null)
            }
            jpegWriter?.write(image, frame.timeUs)
        }.onFailure(::recordingFailed)
    }

    private fun ensureDecoder(config: VideoConfig) {
        val target = surface?.takeIf(Surface::isValid) ?: return
        runCatching {
            decoder = VideoDecoder(worker, target, config, { newestFrame }, previewRate::tryStart, { visible(target) }, { error ->
                releaseDecoder()
                retryDecoderAt = monotonicUs() + 1_000_000
                if (target.isValid) previewFailed(error)
            })
        }.onFailure {
            retryDecoderAt = monotonicUs() + 1_000_000
            if (target.isValid) previewFailed(it)
        }
    }

    private fun previewFailed(error: Throwable) {
        if (errorReported) return
        errorReported = true
        frameReported = false
        worker.removeCallbacks(previewDeadline)
        Log.w("WifiCamera", "Preview output", error)
        reportPreviewError(epoch, "Не удалось вывести видеопоток")
    }

    private fun visible(target: Surface) {
        lastDrawnUs = monotonicUs()
        if (!frameReported || errorReported) {
            frameReported = true
            errorReported = false
            reportPreview(epoch, target, true)
            worker.postDelayed(previewDeadline, 500)
        }
    }

    private fun changeSize(value: VideoSize) {
        if (size != value) {
            size = value
            reportSize(epoch, value)
        }
    }

    private fun resetStream() {
        finishRecording("Поток прервался")
        releaseDecoder()
        releaseJpeg()
        clearGop()
        videoConfig = null
        retryDecoderAt = 0L
        lastJpeg = null
        size = null
        previewRate.reset()
        worker.removeCallbacks(previewDeadline)
        frameReported = false
        errorReported = false
    }

    private fun releaseDecoder() {
        decoder?.close()
        decoder = null
    }

    private fun releaseJpeg() {
        jpegOptions.inBitmap = null
        jpegBitmap?.recycle()
        jpegBitmap = null
    }

    private fun clearGop() {
        gop.clear()
        gopBytes = 0
    }

    private fun setRecording(value: Recording, message: String?) {
        recording = value
        if (value != Recording.WAITING) worker.removeCallbacks(recordingDeadline)
        reportRecording(value, message)
    }

    private fun finishRecording(reason: String? = null) {
        if (recording == Recording.IDLE) return
        val result = runCatching { encodedWriter?.finish() ?: jpegWriter?.finish() ?: false }
        closeWriters()
        val message = when {
            result.isFailure -> "Не удалось сохранить видео"
            result.getOrThrow() -> if (reason == null) "Видео сохранено" else "$reason. Видео сохранено"
            reason != null -> reason
            else -> "Запись отменена"
        }
        setRecording(Recording.IDLE, message)
        if (surface == null) releaseJpeg()
    }

    private fun recordingFailed(error: Throwable) {
        Log.w("WifiCamera", "Recording failed", error)
        finishRecording("Ошибка записи")
    }

    private fun closeWriters() {
        runCatching { encodedWriter?.close() }
        runCatching { jpegWriter?.close() }
        encodedWriter = null
        jpegWriter = null
    }
}

private class VideoDecoder(
    private val worker: Handler,
    private val surface: Surface,
    config: VideoConfig,
    private val newestFrame: () -> FrameStamp?,
    private val shouldRender: (Long) -> Boolean,
    private val onVisible: () -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private val codec = openVideoDecoder(config, surface)
    private val info = MediaCodec.BufferInfo()
    private val pending = ArrayDeque<LiveFrame>()
    private val submitted = arrayOfNulls<FrameStamp>(128)
    private var pendingBytes = 0
    private var expectingKey = true
    private var lastShown = Long.MIN_VALUE
    private var remainingPolls = 0
    private var scheduled = false
    private val pump = Runnable { pump() }

    fun offer(current: LiveFrame) {
        val frame = current.frame
        if ((frame.key && pending.size > 2) || pending.size >= 95
            || pendingBytes + frame.data.size > 4 * 1024 * 1024) {
            pending.clear()
            pendingBytes = 0
            expectingKey = true
        }
        if (expectingKey && !frame.key) return
        expectingKey = false
        pending.addLast(current)
        pendingBytes += frame.data.size
        remainingPolls = 8
        schedule(0)
    }

    private fun schedule(delay: Long) {
        if (!scheduled) {
            scheduled = true
            worker.postDelayed(pump, delay)
        }
    }

    private fun pump() {
        scheduled = false
        if (!surface.isValid) return
        try {
            for (i in 0 until 8) {
                val current = pending.firstOrNull() ?: break
                val frame = current.frame
                val index = codec.dequeueInputBuffer(0)
                if (index < 0) break
                val input = checkNotNull(codec.getInputBuffer(index)).apply { clear() }
                check(input.remaining() >= frame.data.size) { "Encoded frame exceeds decoder buffer" }
                input.put(frame.data)
                val mark = current.stamp
                submitted[(mark.number % submitted.size).toInt()] = mark
                codec.queueInputBuffer(index, 0, frame.data.size, mark.number * 1_000,
                    if (frame.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                pending.removeFirst()
                pendingBytes -= frame.data.size
            }
            var selectedIndex = -1
            var selectedFrame: FrameStamp? = null
            for (i in 0 until 16) {
                val index = codec.dequeueOutputBuffer(info, 0)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (index >= 0) {
                    val number = info.presentationTimeUs / 1_000
                    val slot = (number % submitted.size).toInt()
                    val mark = submitted.getOrNull(slot)?.takeIf { it.number == number }
                    if (mark != null) submitted[slot] = null
                    if (mark != null && mark.number > (selectedFrame?.number ?: lastShown)
                        && isFresh(mark, newestFrame(), monotonicUs())) {
                        if (selectedIndex >= 0) codec.releaseOutputBuffer(selectedIndex, false)
                        selectedIndex = index
                        selectedFrame = mark
                    } else codec.releaseOutputBuffer(index, false)
                }
            }
            val selected = selectedFrame
            if (selected != null) {
                val nowUs = monotonicUs()
                if (isFresh(selected, newestFrame(), nowUs) && shouldRender(nowUs)) {
                    codec.releaseOutputBuffer(selectedIndex, System.nanoTime())
                    lastShown = selected.number
                    onVisible()
                } else codec.releaseOutputBuffer(selectedIndex, false)
            }
            if (pending.isNotEmpty() || --remainingPolls > 0) schedule(8)
        } catch (e: Exception) {
            onError(e)
        }
    }

    fun close() {
        worker.removeCallbacks(pump)
        pending.clear()
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}

private val videoDecoders by lazy {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { !it.isEncoder && !it.isAlias }
        .sortedByDescending { it.isHardwareAccelerated }
}

private fun openVideoDecoder(config: VideoConfig, surface: Surface): MediaCodec {
    val mime = config.codec.mime
    val format = encodedFormat(config)
    val candidates: List<Pair<String?, Boolean>> = videoDecoders.mapNotNull { info ->
        if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) return@mapNotNull null
        runCatching {
            val capabilities = info.getCapabilitiesForType(mime)
            if (capabilities.isFormatSupported(format)) {
                info.name to capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            } else null
        }.getOrNull()
    }

    var failure: Exception? = null
    for ((name, supportsLowLatency) in candidates.ifEmpty { listOf(null to false) }) {
        for (lowLatency in if (supportsLowLatency) listOf(true, false) else listOf(false)) {
            if (!surface.isValid) throw IllegalStateException("Camera surface was released")
            if (lowLatency) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            else format.removeKey(MediaFormat.KEY_LOW_LATENCY)
            var candidate: MediaCodec? = null
            try {
                val codec = if (name == null) MediaCodec.createDecoderByType(mime)
                    else MediaCodec.createByCodecName(name)
                candidate = codec
                codec.configure(format, surface, null, 0)
                codec.start()
                Log.i("WifiCamera", "Video decoder: " + codec.name + ", low latency: " + lowLatency)
                return codec
            } catch (e: Exception) {
                failure = e
                runCatching { candidate?.release() }
            }
        }
    }
    throw failure ?: IllegalStateException("No decoder for $mime")
}
