package com.phonemonitor.monitor.ptp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SonyLiveViewTest {

    private val jpeg = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        1, 2, 3, 4,
        0xFF.toByte(), 0xD9.toByte(),
    )

    private fun le32(value: Int) = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte(),
    )

    @Test
    fun headerOffsetAndSizeAreUsed() {
        val padding = ByteArray(128)
        val trailer = ByteArray(40) { 0x55 }
        val offset = 8 + padding.size
        val data = le32(offset) + le32(jpeg.size) + padding + jpeg + trailer
        val range = SonyLiveView.locateJpeg(data)
        assertNotNull(range)
        assertEquals(offset, range!!.offset)
        assertEquals(jpeg.size, range.length)
    }

    @Test
    fun fallsBackToScanWhenHeaderIsWrong() {
        val data = le32(0x7FFFFFF0) + le32(99) + ByteArray(16) + jpeg + ByteArray(5)
        val range = SonyLiveView.locateJpeg(data)
        assertNotNull(range)
        assertEquals(8 + 16, range!!.offset)
        assertEquals(jpeg.size, range.length)
    }

    @Test
    fun scanWithoutEoiRunsToEnd() {
        val body = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDB.toByte(), 9, 9)
        val data = ByteArray(8) + body
        val range = SonyLiveView.locateJpeg(data)
        assertNotNull(range)
        assertEquals(8, range!!.offset)
        assertEquals(body.size, range.length)
    }

    @Test
    fun returnsNullWithoutJpeg() {
        assertNull(SonyLiveView.locateJpeg(ByteArray(0)))
        assertNull(SonyLiveView.locateJpeg(ByteArray(64)))
    }
}
