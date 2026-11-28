package local.videowifi.viewer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamAssemblyTest {
    private val sps = hex("6742c016da0280bfe5c0440000030004000003007a3c58ba80")
    private val pps = hex("68ce0fc8")
    private val idr = hex("65809632")
    private val predictive = hex("41803b")
    private val jpeg = hex("ffd8ffe00006ffd8ffd9ffc00008080168028003ffda0002abff0001ffd9")

    @Test fun tcpJpegSkipsThumbnailMarkersInsideMetadataAndHandlesSplitBoundaries() {
        val frames = ArrayList<ByteArray>()
        val reader = JpegReader(frames::add)
        (hex("41ff42") + jpeg + jpeg).forEach { reader.feed(byteArrayOf(it)) }
        assertEquals(2, frames.size)
        assertArrayEquals(jpeg, frames[0])
        assertArrayEquals(jpeg, frames[1])
        assertEquals(VideoSize(640, 360), jpegSize(frames[0]))
    }

    @Test fun indexedUdpReordersFragmentsAndIgnoresACompletedFrame() {
        val frames = ArrayList<ByteArray>()
        val reader = UdpJpegs(JpegPacking.INDEXED, frames::add)
        fun packet(id: Int, index: Int, from: Int, until: Int) {
            val bytes = byteArrayOf(id.toByte(), (id shr 8).toByte(), 3, index.toByte(), 0, 0, 0, 0) +
                jpeg.copyOfRange(from, until)
            reader.packet(bytes, bytes.size, index.toLong())
        }
        packet(0x6080, 2, 14, jpeg.size)
        packet(0x6080, 0, 0, 7)
        packet(0x6080, 2, 14, jpeg.size)
        assertTrue(frames.isEmpty())
        packet(0x6080, 1, 7, 14)
        packet(0x6080, 0, 0, 7)
        assertEquals(1, frames.size)
        assertArrayEquals(jpeg, frames.single())
    }

    @Test fun rtpStyleJpegReordersAcrossSequenceWrap() {
        val frames = ArrayList<ByteArray>()
        val reader = UdpJpegs(JpegPacking.RTP, frames::add)
        val last = rtp(0, true, 1, jpeg.copyOfRange(9, jpeg.size), 8, 26)
        val first = rtp(65535, false, 1, jpeg.copyOfRange(0, 9), 8, 26)
        reader.packet(last, last.size, 0)
        reader.packet(first, first.size, 1)
        assertEquals(1, frames.size)
        assertArrayEquals(jpeg, frames.single())
    }

    @Test fun tcpAvcGroupsSlicesAndReadsCroppedDimensions() {
        val frames = ArrayList<Frame>()
        val access = AccessUnits(VideoCodec.AVC, frames::add)
        val reader = AnnexBReader { access.nal(it, 1) }
        val prefix = hex("00000001")
        val aud = hex("09f0")
        val input = listOf(sps, pps, idr, hex("654012"), predictive, aud, aud)
        input.flatMap { (prefix + it).asIterable() }.forEach { reader.feed(byteArrayOf(it), 1) }
        assertEquals(2, frames.size)
        assertEquals(VideoSize(640, 360), frames[0].config?.size)
        assertTrue(frames[0].key)
        assertFalse(frames[1].key)
        assertArrayEquals(prefix + idr + prefix + hex("654012"), frames[0].data)
        assertTrue(frames[0].timeUs < frames[1].timeUs)
    }

    @Test fun fragmentedRtpAvcWaitsForNextIdrAfterLoss() {
        val frames = ArrayList<Frame>()
        val assembler = RtpAvc(96, frames::add)
        assembler.parameter(sps)
        assembler.parameter(pps)
        assembler.packet(rtp(95, false, 1, hex("7c858096")))
        assembler.packet(rtp(96, true, 1, hex("7c4532")))
        assertArrayEquals(hex("00000001") + idr, frames.single().data)
        assembler.packet(rtp(97, false, 2, hex("7c81801e")))
        assembler.packet(rtp(99, true, 2, hex("7c4102")))
        assembler.packet(rtp(100, true, 3, predictive))
        assertEquals(1, frames.size)
        assembler.packet(rtp(101, true, 4, idr))
        assertEquals(2, frames.size)
        assertTrue(frames.last().key)
    }

    @Test fun hevcReadsVpsSpsPpsAndBuildsTwoAccessUnits() {
        val vps = hex("40010c01ffff01600000030090000003000003003fba0240")
        val sps = hex("42010101600000030090000003000003003fa005020171f2e5ba4a4c2f0168080000030008000003007840")
        val pps = hex("4401c0718312")
        val frames = ArrayList<Frame>()
        val reader = AccessUnits(VideoCodec.HEVC, frames::add)
        val key = hex("26018061")
        val secondSlice = hex("26014062")
        val nextPicture = hex("02018063")
        listOf(vps, sps, pps, key, secondSlice, nextPicture).forEach { reader.nal(it, 1) }
        reader.flush()
        val prefix = hex("00000001")
        assertEquals(2, frames.size)
        val config = requireNotNull(frames.first().config)
        assertEquals(VideoCodec.HEVC, config.codec)
        assertEquals(VideoSize(640, 360), config.size)
        assertArrayEquals(prefix + vps + prefix + sps + prefix + pps, config.codecSpecificData().single())
        assertArrayEquals(prefix + key + prefix + secondSlice, frames.first().data)
        assertTrue(frames.first().key)
        assertFalse(frames.last().key)
    }

    @Test fun previewDropsMostOfABurstEvenWhenTcpArrivalTimesMatch() {
        val newest = FrameStamp(50, 1_000_000, 950_000)
        assertFalse(isFresh(FrameStamp(30, 1_000_000, 950_000), newest, 1_020_000))
        assertTrue(isFresh(FrameStamp(49, 1_000_000, 930_000), newest, 1_020_000))
        assertFalse(isFresh(newest, newest, 1_300_000))
        assertFalse(isFresh(newest, null, 1_020_000))
    }

    @Test fun tcpKeepsSlowPartialDeliveryAndExpiresWhenPacketsStop() {
        val progress = StreamProgress(tcp = true, startedUs = 0)
        assertFalse(progress.expired(4_000_000))
        progress.payload(40_000)
        progress.frame(40_000)
        assertFalse(progress.expired(840_000))
        progress.payload(840_000)
        assertFalse(progress.expired(1_620_000))
        progress.payload(1_620_000)
        assertTrue(progress.expired(1_850_000))

        val stalled = StreamProgress(tcp = true, startedUs = 0)
        stalled.payload(30_000)
        stalled.frame(30_000)
        assertTrue(stalled.expired(890_000))
    }

    private fun rtp(
        sequence: Int, marker: Boolean, stamp: Int, payload: ByteArray,
        extra: Int = 0, type: Int = 96,
    ): ByteArray {
        val header = ByteArray(12 + extra)
        header[0] = 0x80.toByte()
        header[1] = (type or if (marker) 0x80 else 0).toByte()
        header[2] = (sequence ushr 8).toByte()
        header[3] = sequence.toByte()
        header[7] = stamp.toByte()
        return header + payload
    }

    private fun hex(input: String) = input.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
