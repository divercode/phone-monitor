package com.phonemonitor.monitor.photo

import com.phonemonitor.monitor.lut.Lut3D
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class PhotoProcessingTest {

    private fun lut(size: Int, f: (Float, Float, Float) -> FloatArray): Lut3D {
        val data = FloatArray(size * size * size * 3)
        var i = 0
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            val m = (size - 1).toFloat()
            f(r / m, g / m, b / m).forEach { data[i++] = it }
        }
        return Lut3D(size, data)
    }

    private val samples = intArrayOf(
        0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF123456.toInt(), 0xFFFE01A0.toInt(), 0xFF80FF07.toInt(),
    )

    @Test
    fun identityLutKeepsEveryPixel() {
        val p = samples.copyOf()
        LutApplier(lut(33) { r, g, b -> floatArrayOf(r, g, b) }).apply(p)
        assertArrayEquals(samples, p)
    }

    @Test
    fun channelsAreNotMixedUp() {
        val p = samples.copyOf()
        LutApplier(lut(17) { r, g, b -> floatArrayOf(b, r, g) }).apply(p)
        val want = samples.map {
            (it and 0xFF000000.toInt()) or ((it and 0xFF) shl 16) or ((it ushr 8) and 0xFFFF)
        }.toIntArray()
        assertArrayEquals(want, p)
    }

    /** 小端 TIFF：IFD0 有一条方向标签，next 指向缩略图目录 */
    private val exif = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0, 0x49, 0x49, 42, 0, 8, 0, 0, 0) +
        byteArrayOf(1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0) + byteArrayOf(26, 0, 0, 0) + ByteArray(8)

    private fun jpeg(vararg segments: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        segments.forEach { out.write(it) }
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun segment(marker: Int, body: ByteArray) =
        byteArrayOf(0xFF.toByte(), marker.toByte(), 0, (body.size + 2).toByte()) + body

    @Test
    fun exifMovesToNewJpegWithoutThumbnail() {
        val source = jpeg(segment(0xE0, ByteArray(5)), segment(0xE1, exif))
        val read = JpegExif.read(ByteArrayInputStream(source))!!
        assertArrayEquals(exif, read)
        JpegExif.dropThumbnail(read)
        val want = exif.copyOf().also { it[28] = 0 }
        val out = ByteArrayOutputStream()
        JpegExif.copyWithExif(ByteArrayInputStream(jpeg()), read, out)
        assertArrayEquals(want, JpegExif.read(ByteArrayInputStream(out.toByteArray())))
        assertEquals(jpeg().size + exif.size + 4, out.size())
    }

    @Test
    fun missingExifIsFine() {
        assertNull(JpegExif.read(ByteArrayInputStream(jpeg())))
        assertNull(JpegExif.read(ByteArrayInputStream(byteArrayOf(1, 2, 3))))
        val out = ByteArrayOutputStream()
        JpegExif.copyWithExif(ByteArrayInputStream(jpeg()), null, out)
        assertArrayEquals(jpeg(), out.toByteArray())
    }
}
