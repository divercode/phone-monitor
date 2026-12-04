package com.phonemonitor.monitor.scope

import kotlin.math.roundToInt

/** 示波器需要计算哪些数据 */
data class ScopeOptions(
    val histogram: Boolean = false,
    val waveform: Boolean = false,
    val vectorscope: Boolean = false,
)

/**
 * 一帧的示波器统计结果（不需要的部分为 null）。
 *
 * - 直方图：亮度与 R/G/B 各 256 级
 * - 波形：每列 [WAVE_LEVELS] 级的计数网格，按 `level * columns + x` 存放（level 0 = 最暗）；
 *   亮度一张，RGB 分量各一张
 * - 矢量示波器：[VECTOR_SIZE]² 的 Cb/Cr 分布计数，按 `y * size + x` 存放（y 向下）
 */
class ScopeData(
    val columns: Int,
    val lumaHist: IntArray?,
    val redHist: IntArray?,
    val greenHist: IntArray?,
    val blueHist: IntArray?,
    val waveLuma: IntArray?,
    val waveRed: IntArray?,
    val waveGreen: IntArray?,
    val waveBlue: IntArray?,
    val vector: IntArray?,
)

/**
 * 示波器统计（纯 JVM，有单测）。
 *
 * 输入是渲染器从小尺寸离屏缓冲 glReadPixels 读回的 RGBA 像素（行序不影响结果：
 * 直方图/矢量与行无关，波形只按列统计）。
 */
object ScopeAnalyzer {

    const val WAVE_LEVELS = 128
    const val VECTOR_SIZE = 128

    /** 矢量图里 Cb/Cr = ±0.5 对应离中心的像素半径 */
    const val VECTOR_RADIUS = 60f

    fun analyze(rgba: ByteArray, width: Int, height: Int, options: ScopeOptions): ScopeData {
        val pixels = width * height
        require(rgba.size >= pixels * 4) { "像素缓冲太小：${rgba.size} < ${pixels * 4}" }

        val lumaHist = if (options.histogram) IntArray(256) else null
        val redHist = if (options.histogram) IntArray(256) else null
        val greenHist = if (options.histogram) IntArray(256) else null
        val blueHist = if (options.histogram) IntArray(256) else null
        val waveCells = width * WAVE_LEVELS
        val waveLuma = if (options.waveform) IntArray(waveCells) else null
        val waveRed = if (options.waveform) IntArray(waveCells) else null
        val waveGreen = if (options.waveform) IntArray(waveCells) else null
        val waveBlue = if (options.waveform) IntArray(waveCells) else null
        val vector = if (options.vectorscope) IntArray(VECTOR_SIZE * VECTOR_SIZE) else null

        val levelScale = (WAVE_LEVELS - 1) / 255f
        val center = VECTOR_SIZE / 2f
        val gain = VECTOR_RADIUS * 2f / 255f

        for (i in 0 until pixels) {
            val r = rgba[i * 4].toInt() and 0xFF
            val g = rgba[i * 4 + 1].toInt() and 0xFF
            val b = rgba[i * 4 + 2].toInt() and 0xFF
            val l = luma8(r, g, b)

            if (lumaHist != null) {
                lumaHist[l]++
                redHist!![r]++
                greenHist!![g]++
                blueHist!![b]++
            }
            if (waveLuma != null) {
                val x = i % width
                waveLuma[(l * levelScale).toInt() * width + x]++
                waveRed!![(r * levelScale).toInt() * width + x]++
                waveGreen!![(g * levelScale).toInt() * width + x]++
                waveBlue!![(b * levelScale).toInt() * width + x]++
            }
            if (vector != null) {
                // 与 chroma() 同一公式，内联避免每像素分配 Pair
                val cb = -0.1146f * r - 0.3854f * g + 0.5f * b
                val cr = 0.5f * r - 0.4542f * g - 0.0458f * b
                val vx = (center + cb * gain).roundToInt().coerceIn(0, VECTOR_SIZE - 1)
                val vy = (center - cr * gain).roundToInt().coerceIn(0, VECTOR_SIZE - 1)
                vector[vy * VECTOR_SIZE + vx]++
            }
        }

        return ScopeData(
            columns = width,
            lumaHist = lumaHist,
            redHist = redHist,
            greenHist = greenHist,
            blueHist = blueHist,
            waveLuma = waveLuma,
            waveRed = waveRed,
            waveGreen = waveGreen,
            waveBlue = waveBlue,
            vector = vector,
        )
    }

    /** Rec.709 亮度，0..255 整数 */
    fun luma8(r: Int, g: Int, b: Int): Int = (r * 54 + g * 183 + b * 19) shr 8

    /** Rec.709 色差（输入与输出同一量纲，例如 0..255 → ±127.5） */
    fun chroma(r: Float, g: Float, b: Float): Pair<Float, Float> {
        val cb = -0.1146f * r - 0.3854f * g + 0.5f * b
        val cr = 0.5f * r - 0.4542f * g - 0.0458f * b
        return cb to cr
    }

    /**
     * 颜色（0..1）在矢量图上的位置（像素，0..[VECTOR_SIZE]，y 向下），
     * 用于画 75% 色靶。
     */
    fun vectorPosition(r: Float, g: Float, b: Float): Pair<Float, Float> {
        val (cb, cr) = chroma(r, g, b)
        val center = VECTOR_SIZE / 2f
        return (center + cb * VECTOR_RADIUS * 2f) to (center - cr * VECTOR_RADIUS * 2f)
    }
}
