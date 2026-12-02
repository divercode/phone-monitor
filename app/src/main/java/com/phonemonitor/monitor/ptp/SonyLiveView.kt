package com.phonemonitor.monitor.ptp

/**
 * 索尼实时取景对象（GetObject 句柄 0xFFFFC002）的解析。纯 JVM 逻辑，便于单测。
 *
 * 对象布局：8 字节头（JPEG 偏移 u32 + JPEG 大小 u32，小端）+ 填充/附加信息 + JPEG。
 * 协议 v3.00 机身会在 JPEG 之后追加对焦框信息，所以不能假定 JPEG 一直到对象末尾。
 */
object SonyLiveView {

    /** JPEG 在对象字节数组中的位置 */
    class JpegRange(val offset: Int, val length: Int)

    /** [length] 是有效字节数（[data] 可能是更大的复用缓冲区） */
    fun locateJpeg(data: ByteArray, length: Int = data.size): JpegRange? {
        val n = length.coerceIn(0, data.size)
        // 首选：按头部给出的偏移/大小，并校验 SOI（FFD8）
        if (n >= 8) {
            val offset = le32(data, 0)
            val size = le32(data, 4)
            if (offset >= 8L && size > 2L && offset + size <= n.toLong() &&
                isSoi(data, offset.toInt(), n)
            ) {
                return JpegRange(offset.toInt(), size.toInt())
            }
        }
        // 兜底：头部对不上（固件差异）时，直接扫 SOI … 最后一个 EOI
        var start = -1
        for (i in 0 until n - 2) {
            if (isSoi(data, i, n) && (data[i + 2].toInt() and 0xFF) == 0xFF) {
                start = i
                break
            }
        }
        if (start < 0) return null
        var end = n
        for (i in n - 2 downTo start + 2) {
            if ((data[i].toInt() and 0xFF) == 0xFF && (data[i + 1].toInt() and 0xFF) == 0xD9) {
                end = i + 2
                break
            }
        }
        return JpegRange(start, end - start)
    }

    private fun isSoi(data: ByteArray, i: Int, n: Int): Boolean =
        i >= 0 && i + 1 < n &&
            (data[i].toInt() and 0xFF) == 0xFF && (data[i + 1].toInt() and 0xFF) == 0xD8

    private fun le32(data: ByteArray, at: Int): Long =
        (data[at].toLong() and 0xFF) or
            ((data[at + 1].toLong() and 0xFF) shl 8) or
            ((data[at + 2].toLong() and 0xFF) shl 16) or
            ((data[at + 3].toLong() and 0xFF) shl 24)
}
