package com.phonemonitor.monitor.photo

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * 把原 JPEG 的 EXIF 段原样搬到重新编码的 JPEG 里（机身、镜头、曝光、时间、方向都保留）。
 * 内嵌缩略图是套 LUT 前的画面，搬之前把它从目录里摘掉，免得相册显示旧颜色。
 */
object JpegExif {

    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0) // "Exif\0\0"

    /** 读出 EXIF 段内容（不含标记和长度）；没有或不是 JPEG 时返回 null */
    fun read(input: InputStream): ByteArray? {
        val d = DataInputStream(BufferedInputStream(input))
        try {
            if (d.readUnsignedShort() != 0xFFD8) return null
            while (true) {
                if (d.readUnsignedByte() != 0xFF) return null
                var marker = d.readUnsignedByte()
                while (marker == 0xFF) marker = d.readUnsignedByte()
                if (marker == 0xDA || marker == 0xD9) return null // 已到图像数据
                val body = ByteArray((d.readUnsignedShort() - 2).coerceAtLeast(0))
                d.readFully(body)
                if (marker == 0xE1 && body.size > EXIF_HEADER.size + 8 &&
                    EXIF_HEADER.indices.all { body[it] == EXIF_HEADER[it] }
                ) {
                    return body
                }
            }
        } catch (_: EOFException) {
            return null
        }
    }

    /** 把 IFD0 的「下一个目录」指针清零 = 去掉缩略图目录；结构不认识时原样不动 */
    fun dropThumbnail(exif: ByteArray) {
        val tiff = EXIF_HEADER.size
        val little = when (exif[tiff].toInt()) {
            0x49 -> true
            0x4D -> false
            else -> return
        }
        fun u8(at: Int) = exif[at].toLong() and 0xFF
        fun num(at: Int, n: Int): Long {
            var v = 0L
            for (i in 0 until n) v = v or (u8(at + i) shl (8 * if (little) i else n - 1 - i))
            return v
        }
        val ifd0 = tiff + num(tiff + 4, 4)
        if (ifd0 + 2 > exif.size) return
        val next = ifd0 + 2 + num(ifd0.toInt(), 2) * 12
        if (next + 4 > exif.size) return
        for (i in 0..3) exif[next.toInt() + i] = 0
    }

    /** 复制一份 JPEG，并在开头插入 EXIF 段 */
    fun copyWithExif(jpeg: InputStream, exif: ByteArray?, out: OutputStream) {
        val d = DataInputStream(jpeg)
        check(d.readUnsignedShort() == 0xFFD8) { "不是 JPEG" }
        out.write(0xFF)
        out.write(0xD8)
        if (exif != null && exif.size + 2 <= 0xFFFF) {
            out.write(0xFF)
            out.write(0xE1)
            out.write((exif.size + 2) shr 8)
            out.write((exif.size + 2) and 0xFF)
            out.write(exif)
        }
        d.copyTo(out)
    }
}
