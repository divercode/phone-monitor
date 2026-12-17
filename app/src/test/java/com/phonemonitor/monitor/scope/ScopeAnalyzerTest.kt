package com.phonemonitor.monitor.scope

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopeAnalyzerTest {

    private fun frame(w: Int, h: Int, color: (x: Int, y: Int) -> Int): ByteArray {
        val out = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val c = color(x, y)
            val i = (y * w + x) * 4
            out[i] = (c shr 16 and 0xFF).toByte()
            out[i + 1] = (c shr 8 and 0xFF).toByte()
            out[i + 2] = (c and 0xFF).toByte()
            out[i + 3] = 0xFF.toByte()
        }
        return out
    }

    private val all = ScopeOptions(histogram = true, waveform = true, vectorscope = true)

    @Test
    fun onlyRequestedScopesAreComputed() {
        val data = ScopeAnalyzer.analyze(frame(4, 4) { _, _ -> 0x808080 }, 4, 4, ScopeOptions(histogram = true))
        assertTrue(data.lumaHist != null)
        assertNull(data.waveLuma)
        assertNull(data.vector)
    }

    @Test
    fun histogramCountsEveryPixel() {
        val w = 16
        val h = 8
        val data = ScopeAnalyzer.analyze(frame(w, h) { x, _ -> if (x < 8) 0x000000 else 0xFFFFFF }, w, h, all)
        assertEquals(w * h / 2, data.lumaHist!![0])
        assertEquals(w * h / 2, data.lumaHist!![255])
        assertEquals(w * h / 2, data.redHist!![255])
        assertEquals(w * h, data.greenHist!!.sum())
    }

    @Test
    fun waveformPutsBrightColumnsHigh() {
        val w = 8
        val h = 4
        val data = ScopeAnalyzer.analyze(frame(w, h) { x, _ -> if (x == 7) 0xFFFFFF else 0x000000 }, w, h, all)
        val wave = data.waveLuma!!
        val top = ScopeAnalyzer.WAVE_LEVELS - 1
        assertEquals(h, wave[top * w + 7])
        assertEquals(h, wave[0 * w + 0])
        assertEquals(0, wave[top * w + 0])
        // 纯红：R 分量在顶部，G/B 在底部
        val red = ScopeAnalyzer.analyze(frame(w, h) { _, _ -> 0xFF0000 }, w, h, all)
        assertEquals(h, red.waveRed!![top * w + 3])
        assertEquals(h, red.waveGreen!![3])
    }

    @Test
    fun grayLandsInVectorCenterAndRedUpperLeft() {
        val gray = ScopeAnalyzer.analyze(frame(4, 4) { _, _ -> 0x808080 }, 4, 4, all)
        val c = ScopeAnalyzer.VECTOR_SIZE / 2
        assertEquals(16, gray.vector!![c * ScopeAnalyzer.VECTOR_SIZE + c])

        val red = ScopeAnalyzer.analyze(frame(4, 4) { _, _ -> 0xFF0000 }, 4, 4, all)
        val index = red.vector!!.indexOfFirst { it > 0 }
        val x = index % ScopeAnalyzer.VECTOR_SIZE
        val y = index / ScopeAnalyzer.VECTOR_SIZE
        assertTrue("红色应在中心左侧（Cb<0）", x < c)
        assertTrue("红色应在中心上方（Cr>0）", y < c)
    }

    @Test
    fun vectorTargetsStayInsideGraticule() {
        for ((r, g, b) in listOf(
            Triple(0.75f, 0f, 0f),
            Triple(0f, 0.75f, 0f),
            Triple(0f, 0f, 0.75f),
            Triple(0.75f, 0.75f, 0f),
        )) {
            val (x, y) = ScopeAnalyzer.vectorPosition(r, g, b)
            val dx = x - ScopeAnalyzer.VECTOR_SIZE / 2f
            val dy = y - ScopeAnalyzer.VECTOR_SIZE / 2f
            assertTrue(dx * dx + dy * dy <= ScopeAnalyzer.VECTOR_RADIUS * ScopeAnalyzer.VECTOR_RADIUS)
        }
    }
}
