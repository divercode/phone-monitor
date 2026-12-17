package com.phonemonitor.monitor.scope

import kotlin.math.log10
import kotlin.math.ln
import kotlin.math.pow

/**
 * 伪色（False Color）：按曝光把画面分段染色，其余区域显示灰度。
 *
 * 两种刻度：
 * - [Scale.IRE]：按显示画面亮度（套 LUT 后）的 IRE 百分比分段，适合任何输入。
 * - [Scale.SLOG3_STOPS]：按原始 S-Log3 信号换算成「相对 18% 中灰的档位」分段，
 *   只在相机输出 S-Log3 时有意义，不受 LUT 影响。
 *
 * 渲染时把刻度烘焙成 256×1 的查找表纹理（[buildTable]），着色器按输入值取色，
 * alpha = 0 的位置显示灰度。纯 JVM 代码，有单测。
 */
object FalseColor {

    enum class Scale { IRE, SLOG3_STOPS }

    /** 一个色带：输入值落在 [lo, hi) 时染成 [argb] */
    class Band(val lo: Float, val hi: Float, val argb: Int, val label: String)

    /** 表格尺寸：输入值 0..1 量化成 256 级 */
    const val TABLE_SIZE = 256

    // 色带颜色（ARGB）
    private const val PURPLE = 0xFF8E3CCB.toInt()
    private const val BLUE = 0xFF2F6BFF.toInt()
    private const val GREEN = 0xFF3FD15A.toInt()
    private const val PINK = 0xFFFF8FC8.toInt()
    private const val YELLOW = 0xFFFFE03A.toInt()
    private const val RED = 0xFFFF2A2A.toInt()

    /** IRE 刻度（显示画面亮度，0..1 = 0..100 IRE） */
    val IRE_BANDS: List<Band> = listOf(
        Band(0.00f, 0.02f, PURPLE, "< 2 IRE 死黑"),
        Band(0.02f, 0.08f, BLUE, "2~8 IRE 暗部"),
        Band(0.38f, 0.46f, GREEN, "38~46 IRE 中灰"),
        Band(0.52f, 0.60f, PINK, "52~60 IRE 亮肤色"),
        Band(0.90f, 0.98f, YELLOW, "90~98 IRE 接近过曝"),
        Band(0.98f, 1.01f, RED, "≥ 98 IRE 过曝"),
    )

    /** S-Log3 档位刻度（以 18% 中灰为 0 档）；最后一段按信号值判断削波 */
    val SLOG3_BANDS: List<Band> = listOf(
        Band(-99f, -6f, PURPLE, "< -6 档 死黑"),
        Band(-6f, -4f, BLUE, "-6~-4 档 暗部"),
        Band(-0.33f, 0.33f, GREEN, "0 档 中灰（±⅓）"),
        Band(0.67f, 1.33f, PINK, "+1 档 亮肤色"),
        Band(4f, 99f, YELLOW, "+4 档以上 高光"),
    )

    /** S-Log3 信号 ≥ 这个值（约 92 IRE，A7M4 S-Log3 削波点附近）视为过曝 */
    const val SLOG3_CLIP_SIGNAL = 0.92f
    const val SLOG3_CLIP_LABEL = "≥ 92 IRE 削波"

    fun bands(scale: Scale): List<Band> = when (scale) {
        Scale.IRE -> IRE_BANDS
        Scale.SLOG3_STOPS -> SLOG3_BANDS
    }

    /**
     * S-Log3 信号（0..1 视频电平，0 = 黑电平 64、1 = 白电平 940，即 IRE/100）
     * → 线性反射率（18% 中灰 = 0.18）。按索尼 S-Log3 技术白皮书公式。
     */
    fun slog3ToLinear(signal: Float): Double {
        val code = 64.0 + signal * 876.0 // 10bit 码值
        return if (code >= 171.2102946929) {
            10.0.pow((code - 420.0) / 261.5) * (0.18 + 0.01) - 0.01
        } else {
            (code - 95.0) * 0.01125 / (171.2102946929 - 95.0)
        }
    }

    /** S-Log3 信号 → 相对 18% 中灰的档位（线性值 ≤ 0 时返回很小的数） */
    fun slog3ToStops(signal: Float): Double {
        val lin = slog3ToLinear(signal)
        if (lin <= 1e-6) return -20.0
        return ln(lin / 0.18) / ln(2.0)
    }

    /** 档位 → S-Log3 信号（用于单测与图例） */
    fun stopsToSlog3(stops: Double): Float {
        val lin = 0.18 * 2.0.pow(stops)
        val code = if (lin >= 0.01125) {
            420.0 + log10((lin + 0.01) / (0.18 + 0.01)) * 261.5
        } else {
            lin * (171.2102946929 - 95.0) / 0.01125 + 95.0
        }
        return ((code - 64.0) / 876.0).toFloat()
    }

    /** 输入值（0..1）对应的颜色；0 表示不染色（显示灰度） */
    fun colorFor(scale: Scale, value: Float): Int = when (scale) {
        Scale.IRE -> IRE_BANDS.firstOrNull { value >= it.lo && value < it.hi }?.argb ?: 0
        Scale.SLOG3_STOPS -> {
            if (value >= SLOG3_CLIP_SIGNAL) {
                RED
            } else {
                val stops = slog3ToStops(value).toFloat()
                SLOG3_BANDS.firstOrNull { stops >= it.lo && stops < it.hi }?.argb ?: 0
            }
        }
    }

    /** 图例：(颜色, 文字) */
    fun legend(scale: Scale): List<Pair<Int, String>> {
        val list = bands(scale).map { it.argb to it.label }.toMutableList()
        if (scale == Scale.SLOG3_STOPS) list.add(RED to SLOG3_CLIP_LABEL)
        return list
    }

    /**
     * 256×1 RGBA 查找表：第 i 个像素对应输入值 i/255。
     * alpha = 255 表示染色，alpha = 0 表示显示灰度。
     */
    fun buildTable(scale: Scale): ByteArray {
        val out = ByteArray(TABLE_SIZE * 4)
        for (i in 0 until TABLE_SIZE) {
            val argb = colorFor(scale, i / (TABLE_SIZE - 1f))
            out[i * 4] = (argb shr 16 and 0xFF).toByte()
            out[i * 4 + 1] = (argb shr 8 and 0xFF).toByte()
            out[i * 4 + 2] = (argb and 0xFF).toByte()
            out[i * 4 + 3] = if (argb == 0) 0 else 0xFF.toByte()
        }
        return out
    }
}
