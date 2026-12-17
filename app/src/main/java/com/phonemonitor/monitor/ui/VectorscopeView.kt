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
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 矢量示波器：显示色度（Cb/Cr）分布。离中心越远饱和度越高，角度表示色相。
 * 刻度：外圈 = 100% 色度、六个 75% 彩条色靶（R/Mg/B/Cy/G/Yl）和肤色线。
 */
class VectorscopeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val size = ScopeAnalyzer.VECTOR_SIZE
    private val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(size * size)
    private var hasData = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(160, 0, 0, 0) }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(80, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val skinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 255, 190, 140)
        strokeWidth = 1.2f
    }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        textSize = 8f * resources.displayMetrics.density
    }
    private val src = Rect(0, 0, size, size)
    private val dst = RectF()

    /** 75% 彩条：(R, G, B, 标签, 颜色) */
    private val targets = listOf(
        Target(0.75f, 0f, 0f, "R", Color.rgb(255, 80, 80)),
        Target(0.75f, 0f, 0.75f, "Mg", Color.rgb(255, 90, 255)),
        Target(0f, 0f, 0.75f, "B", Color.rgb(100, 140, 255)),
        Target(0f, 0.75f, 0.75f, "Cy", Color.rgb(80, 255, 255)),
        Target(0f, 0.75f, 0f, "G", Color.rgb(90, 255, 110)),
        Target(0.75f, 0.75f, 0f, "Yl", Color.rgb(255, 240, 80)),
    )

    private class Target(val r: Float, val g: Float, val b: Float, val label: String, val color: Int)

    fun setData(scope: ScopeData) {
        val grid = scope.vector ?: return
        var sum = 0L
        var n = 0
        for (v in grid) if (v > 0) {
            sum += v
            n++
        }
        val scale = 1f / ((if (n > 0) sum.toFloat() / n else 1f) * 4f)
        for (i in grid.indices) {
            val c = grid[i]
            pixels[i] = if (c <= 0) {
                0
            } else {
                // 用该位置本身的色相上色，亮度表示像素数量
                val x = (i % size - size / 2f) / (ScopeAnalyzer.VECTOR_RADIUS * 2f)
                val y = -(i / size - size / 2f) / (ScopeAnalyzer.VECTOR_RADIUS * 2f)
                val a = (sqrt(c * scale) * 255f).toInt().coerceIn(60, 255)
                Color.argb(a, chan(1.5748f * y), chan(-0.1873f * x - 0.4681f * y), chan(1.8556f * x))
            }
        }
        bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
        hasData = true
        postInvalidateOnAnimation()
    }

    /** 以 0.6 灰为底加色差，得到一个看得清的色相 */
    private fun chan(delta: Float): Int = ((0.6f + delta) * 255f).toInt().coerceIn(40, 255)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = minOf(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom).toFloat()
        val left = paddingLeft + (width - paddingLeft - paddingRight - side) / 2f
        val top = paddingTop + (height - paddingTop - paddingBottom - side) / 2f
        dst.set(left, top, left + side, top + side)
        val cx = dst.centerX()
        val cy = dst.centerY()
        val unit = side / size // 每个统计格子对应的屏幕像素
        val radius = ScopeAnalyzer.VECTOR_RADIUS * unit

        canvas.drawCircle(cx, cy, side / 2f, bgPaint)
        if (hasData) canvas.drawBitmap(bitmap, src, dst, bitmapPaint)

        canvas.drawCircle(cx, cy, radius, gridPaint)
        canvas.drawCircle(cx, cy, radius * 0.5f, gridPaint)
        canvas.drawLine(cx - radius, cy, cx + radius, cy, gridPaint)
        canvas.drawLine(cx, cy - radius, cx, cy + radius, gridPaint)

        // 肤色线（I 轴，约 123°，位于红与黄之间）
        val angle = Math.toRadians(123.0)
        canvas.drawLine(
            cx, cy,
            cx + (cos(angle) * radius).toFloat(),
            cy - (sin(angle) * radius).toFloat(),
            skinPaint,
        )

        val box = 3.5f * resources.displayMetrics.density
        for (t in targets) {
            val (px, py) = ScopeAnalyzer.vectorPosition(t.r, t.g, t.b)
            val x = dst.left + px * unit
            val y = dst.top + py * unit
            targetPaint.color = t.color
            canvas.drawRect(x - box, y - box, x + box, y + box, targetPaint)
            canvas.drawText(t.label, x + box + 1f, y - box, labelPaint)
        }
    }
}
