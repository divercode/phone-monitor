package com.phonemonitor.monitor.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.phonemonitor.monitor.scope.ScopeAnalyzer
import com.phonemonitor.monitor.scope.ScopeData
import com.phonemonitor.monitor.settings.MonitorSettings
import kotlin.math.sqrt

/**
 * 波形示波器：横轴 = 画面水平位置，纵轴 = 亮度（0~100 IRE），亮点越亮表示该处像素越多。
 *
 * 模式：亮度 / RGB 分量并排（Parade）/ RGB 叠加。
 * 统计网格 [ScopeAnalyzer.WAVE_LEVELS] 级 × 256 列，先画进 Bitmap 再缩放上屏。
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var mode: Int = MonitorSettings.WAVEFORM_LUMA
        set(value) {
            field = value
            invalidate()
        }

    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)

    private val bgPaint = Paint().apply { color = Color.argb(160, 0, 0, 0) }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val guidePaint = Paint().apply {
        color = Color.argb(70, 255, 255, 255)
        strokeWidth = 1f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        textSize = 9f * resources.displayMetrics.density
    }
    private val src = Rect()
    private val dst = RectF()

    fun setData(scope: ScopeData) {
        val luma = scope.waveLuma ?: return
        val cols = scope.columns
        val levels = ScopeAnalyzer.WAVE_LEVELS
        val outW = cols
        if (pixels.size != outW * levels) pixels = IntArray(outW * levels)
        val bmp = bitmap?.takeIf { it.width == outW && it.height == levels }
            ?: Bitmap.createBitmap(outW, levels, Bitmap.Config.ARGB_8888).also { bitmap = it }

        when (mode) {
            MonitorSettings.WAVEFORM_PARADE -> renderParade(scope, cols, levels)
            MonitorSettings.WAVEFORM_RGB_OVERLAY -> renderOverlay(scope, cols, levels)
            else -> renderLuma(luma, cols, levels)
        }
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, levels)
        postInvalidateOnAnimation()
    }

    /** 计数 → 亮度（开方压缩，让稀疏的点也看得见） */
    private fun intensity(count: Int, scale: Float): Int {
        if (count <= 0) return 0
        return (sqrt(count * scale) * 255f).toInt().coerceIn(40, 255)
    }

    private fun scaleFor(grid: IntArray): Float {
        // 用平均非零计数估算标定，避免单个极亮点把整体压暗
        var sum = 0L
        var n = 0
        for (v in grid) if (v > 0) {
            sum += v
            n++
        }
        val avg = if (n > 0) sum.toFloat() / n else 1f
        return 1f / (avg * 4f)
    }

    private fun renderLuma(grid: IntArray, cols: Int, levels: Int) {
        val scale = scaleFor(grid)
        for (level in 0 until levels) {
            val row = (levels - 1 - level) * cols // level 0 在底部
            for (x in 0 until cols) {
                val v = intensity(grid[level * cols + x], scale)
                pixels[row + x] = if (v == 0) 0 else Color.argb(v, 210, 255, 210)
            }
        }
    }

    private fun renderOverlay(scope: ScopeData, cols: Int, levels: Int) {
        val r = scope.waveRed ?: return
        val g = scope.waveGreen ?: return
        val b = scope.waveBlue ?: return
        val scale = scaleFor(g)
        for (level in 0 until levels) {
            val row = (levels - 1 - level) * cols
            for (x in 0 until cols) {
                val i = level * cols + x
                val vr = intensity(r[i], scale)
                val vg = intensity(g[i], scale)
                val vb = intensity(b[i], scale)
                val a = maxOf(vr, vg, vb)
                pixels[row + x] = if (a == 0) 0 else Color.argb(a, vr, vg, vb)
            }
        }
    }

    /** R/G/B 各占三分之一宽度，每个通道把 256 列压缩成 1/3 */
    private fun renderParade(scope: ScopeData, cols: Int, levels: Int) {
        val grids = listOf(scope.waveRed ?: return, scope.waveGreen ?: return, scope.waveBlue ?: return)
        val colors = intArrayOf(Color.rgb(255, 70, 70), Color.rgb(80, 255, 100), Color.rgb(90, 140, 255))
        val scale = scaleFor(grids[1]) / 3f
        pixels.fill(0)
        val third = cols / 3
        for ((c, grid) in grids.withIndex()) {
            val base = colors[c]
            for (level in 0 until levels) {
                val row = (levels - 1 - level) * cols
                for (ox in 0 until third) {
                    // 每个输出列合并原始的 3 列
                    var count = 0
                    val start = ox * cols / third
                    val end = ((ox + 1) * cols / third).coerceAtMost(cols)
                    for (x in start until end) count += grid[level * cols + x]
                    val v = intensity(count, scale)
                    if (v > 0) {
                        pixels[row + c * third + ox] =
                            Color.argb(v, Color.red(base), Color.green(base), Color.blue(base))
                    }
                }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val pad = paddingLeft.toFloat()
        dst.set(pad, paddingTop.toFloat(), w - paddingRight, h - paddingBottom)
        bitmap?.let {
            src.set(0, 0, it.width, it.height)
            canvas.drawBitmap(it, src, dst, bitmapPaint)
        }
        // 0 / 25 / 50 / 75 / 100 IRE 刻度线
        for (ire in intArrayOf(0, 25, 50, 75, 100)) {
            val y = dst.bottom - ire / 100f * dst.height()
            canvas.drawLine(dst.left, y, dst.right, y, guidePaint)
            if (ire == 50 || ire == 100) canvas.drawText("$ire", dst.left + 2f, y - 2f, labelPaint)
        }
        if (mode == MonitorSettings.WAVEFORM_PARADE) {
            for (i in 1..2) {
                val x = dst.left + i / 3f * dst.width()
                canvas.drawLine(x, dst.top, x, dst.bottom, guidePaint)
            }
        }
    }
}
