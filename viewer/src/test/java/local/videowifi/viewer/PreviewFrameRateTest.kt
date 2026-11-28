package local.videowifi.viewer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewFrameRateTest {
    @Test fun selectingTwelveFpsOnAThirtyFpsStreamKeepsTheRequestedCadence() {
        val rate = PreviewFrameRate().apply { setLimit(12) }
        val accepted = (0 until 300).count { rate.tryStart(it * 1_000_000L / 30) }
        assertTrue("Expected about 120 frames but got $accepted", accepted in 119..121)
    }

    @Test fun oneFpsAndAStreamGapKeepTheNextOutputPaced() {
        val rate = PreviewFrameRate().apply { setLimit(1) }
        assertTrue(rate.tryStart(0))
        assertFalse(rate.tryStart(500_000))
        assertTrue(rate.tryStart(1_000_000))
        assertTrue(rate.tryStart(5_500_000))
        assertFalse(rate.tryStart(5_501_000))
        assertFalse(rate.tryStart(6_499_999))
        assertTrue(rate.tryStart(6_500_000))
    }

    @Test fun disablingTheLimitLetsAllFramesThroughImmediately() {
        val rate = PreviewFrameRate().apply { setLimit(1) }
        assertTrue(rate.tryStart(0))
        assertFalse(rate.tryStart(1))
        rate.setLimit(null)
        assertTrue(rate.tryStart(2))
        assertTrue(rate.tryStart(3))
    }
}
