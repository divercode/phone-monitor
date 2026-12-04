package com.phonemonitor.monitor.scope

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FalseColorTest {

    @Test
    fun slog3MiddleGrayIsZeroStops() {
        // S-Log3 18% 中灰 = 10bit 码值 420 ≈ 40.6 IRE
        val gray = (420f - 64f) / 876f
        assertEquals(0.0, FalseColor.slog3ToStops(gray), 0.01)
        assertEquals(gray, FalseColor.stopsToSlog3(0.0), 1e-4f)
    }

    @Test
    fun slog3StopsRoundTrip() {
        for (stops in listOf(-5.0, -2.0, 1.0, 3.0, 5.5)) {
            val signal = FalseColor.stopsToSlog3(stops)
            assertEquals(stops, FalseColor.slog3ToStops(signal), 0.02)
        }
    }

    @Test
    fun slog3StopsIncreaseMonotonically() {
        var last = Double.NEGATIVE_INFINITY
        for (i in 0..255) {
            val stops = FalseColor.slog3ToStops(i / 255f)
            assertTrue("码值 $i 档位不应下降", stops >= last)
            last = stops
        }
    }

    @Test
    fun ireBandsColorExpectedLevels() {
        val gray = FalseColor.colorFor(FalseColor.Scale.IRE, 0.42f)
        val clip = FalseColor.colorFor(FalseColor.Scale.IRE, 1.0f)
        assertNotEquals(0, gray)
        assertNotEquals(0, clip)
        assertNotEquals(gray, clip)
        // 中间调（25 IRE）不在任何色带里，显示灰度
        assertEquals(0, FalseColor.colorFor(FalseColor.Scale.IRE, 0.25f))
    }

    @Test
    fun slog3ScaleMarksGrayAndClip() {
        val gray = FalseColor.colorFor(FalseColor.Scale.SLOG3_STOPS, FalseColor.stopsToSlog3(0.0))
        val oneStop = FalseColor.colorFor(FalseColor.Scale.SLOG3_STOPS, FalseColor.stopsToSlog3(1.0))
        val clip = FalseColor.colorFor(FalseColor.Scale.SLOG3_STOPS, 0.95f)
        val twoStops = FalseColor.colorFor(FalseColor.Scale.SLOG3_STOPS, FalseColor.stopsToSlog3(2.5))
        assertNotEquals(0, gray)
        assertNotEquals(0, oneStop)
        assertNotEquals(gray, oneStop)
        assertNotEquals(0, clip)
        assertEquals(0, twoStops)
    }

    @Test
    fun tableMatchesColorFor() {
        for (scale in FalseColor.Scale.values()) {
            val table = FalseColor.buildTable(scale)
            assertEquals(FalseColor.TABLE_SIZE * 4, table.size)
            for (i in 0 until FalseColor.TABLE_SIZE) {
                val argb = FalseColor.colorFor(scale, i / 255f)
                val alpha = table[i * 4 + 3].toInt() and 0xFF
                assertEquals("$scale 第 $i 级 alpha", if (argb == 0) 0 else 255, alpha)
                if (argb != 0) {
                    assertEquals(argb shr 16 and 0xFF, table[i * 4].toInt() and 0xFF)
                    assertEquals(argb and 0xFF, table[i * 4 + 2].toInt() and 0xFF)
                }
            }
        }
    }

    @Test
    fun legendIncludesClipForSlog3() {
        assertEquals(FalseColor.SLOG3_BANDS.size + 1, FalseColor.legend(FalseColor.Scale.SLOG3_STOPS).size)
        assertEquals(FalseColor.IRE_BANDS.size, FalseColor.legend(FalseColor.Scale.IRE).size)
    }
}
