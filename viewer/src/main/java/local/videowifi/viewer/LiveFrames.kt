package local.videowifi.viewer

internal data class FrameStamp(val number: Long, val receivedUs: Long, val mediaUs: Long)

internal data class LiveFrame(val frame: Frame, val stamp: FrameStamp)

internal fun isFresh(
    candidate: FrameStamp,
    newest: FrameStamp?,
    nowUs: Long,
    framesBehind: Long = 2,
): Boolean = newest != null &&
    newest.number - candidate.number in 0..framesBehind &&
    nowUs - candidate.receivedUs <= 240_000 &&
    newest.mediaUs - candidate.mediaUs <= 220_000

internal class PreviewFrameRate {
    var intervalUs = 0L
        private set
    private var nextFrameUs = Long.MIN_VALUE

    fun setLimit(fps: Int?) {
        val interval = if (fps == null) 0L else (1_000_000L + fps - 1) / fps
        if (interval == intervalUs) return
        intervalUs = interval
        reset()
    }

    fun tryStart(nowUs: Long): Boolean {
        if (intervalUs == 0L) return true
        if (nowUs < nextFrameUs) return false
        val firstOrLate = nextFrameUs == Long.MIN_VALUE || nowUs - nextFrameUs >= intervalUs
        // Compensate for small arrival delays without catching up after a stream gap.
        val startUs = if (firstOrLate) nowUs else maxOf(nextFrameUs, nowUs - minOf(intervalUs / 2, 40_000L))
        nextFrameUs = startUs + intervalUs
        return true
    }

    fun reset() {
        nextFrameUs = Long.MIN_VALUE
    }
}

internal const val TCP_IDLE_TIMEOUT_MS = 850

internal class StreamProgress(private val tcp: Boolean, startedUs: Long) {
    private var lastPayloadUs = startedUs
    private var lastFrameUs = startedUs
    private var seenFrame = false

    fun payload(nowUs: Long) {
        lastPayloadUs = nowUs
    }

    fun frame(nowUs: Long) {
        seenFrame = true
        lastFrameUs = nowUs
    }

    fun expired(nowUs: Long): Boolean {
        val frameGap = nowUs - lastFrameUs
        if (!seenFrame) return frameGap > 4_500_000
        return if (tcp) {
            nowUs - lastPayloadUs > TCP_IDLE_TIMEOUT_MS * 1_000L || frameGap > 1_800_000
        } else frameGap > 2_500_000
    }
}
