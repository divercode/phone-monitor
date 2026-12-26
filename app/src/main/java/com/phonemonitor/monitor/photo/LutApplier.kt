package com.phonemonitor.monitor.photo

import com.phonemonitor.monitor.lut.Lut3D

/** 在 CPU 上给 ARGB 像素套 3D LUT（三线性插值，与预览着色器同一算法）。线程安全。 */
class LutApplier(lut: Lut3D) {

    private val size = lut.size
    private val data = lut.data

    // 8bit 输入只有 256 种取值，预先算好每种取值落在哪个格子、小数部分是多少
    private val cell = IntArray(256)
    private val frac = FloatArray(256)

    init {
        for (v in 0..255) {
            val x = v / 255f * (size - 1)
            val c = x.toInt().coerceAtMost(size - 2)
            cell[v] = c
            frac[v] = x - c
        }
    }

    fun apply(pixels: IntArray, count: Int = pixels.size) {
        val dg = size * 3
        val db = size * size * 3
        for (i in 0 until count) {
            val p = pixels[i]
            val r = p ushr 16 and 0xFF
            val g = p ushr 8 and 0xFF
            val b = p and 0xFF
            val fr = frac[r]
            val fg = frac[g]
            val fb = frac[b]
            val o = cell[b] * db + cell[g] * dg + cell[r] * 3
            var out = p and 0xFF000000.toInt()
            for (ch in 0..2) {
                val k = o + ch
                val c00 = data[k] + (data[k + 3] - data[k]) * fr
                val c10 = data[k + dg] + (data[k + dg + 3] - data[k + dg]) * fr
                val c01 = data[k + db] + (data[k + db + 3] - data[k + db]) * fr
                val c11 = data[k + db + dg] + (data[k + db + dg + 3] - data[k + db + dg]) * fr
                val c0 = c00 + (c10 - c00) * fg
                val c1 = c01 + (c11 - c01) * fg
                val v = ((c0 + (c1 - c0) * fb) * 255f + 0.5f).toInt().coerceIn(0, 255)
                out = out or (v shl (16 - 8 * ch))
            }
            pixels[i] = out
        }
    }
}
