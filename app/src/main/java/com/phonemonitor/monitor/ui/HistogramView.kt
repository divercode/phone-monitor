package com.phonemonitor.monitor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.util.AttributeSet
import android.view.View
import com.phonemonitor.monitor.scope.ScopeData

/**
 * 直方图叠层：亮度模式画白色柱状；RGB 模式把三个通道半透明叠加（重叠处混成白/青/品/黄）。
 * 数据由 [com.phonemonitor.monitor.scope.ScopeProcessor] 在后台统计后回调到主线程。
 */
class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var data: ScopeData? = null

    /** true = R/G/B 三通道；false = 亮度 */
    var rgb: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val bgPaint = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val lumaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 235, 235, 235)
        style = Paint.Style.FILL
    }
    private val channelPaints = listOf(
        Color.argb(170, 255, 60, 60),
        Color.argb(170, 60, 255, 90),
        Color.argb(170, 70, 120, 255),
    ).map { c ->
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = c
            style = Paint.Style.FILL
            xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        }
    }
    private val guidePaint = Paint().apply {
        color = Color.argb(70, 255, 255, 255)
        strokeWidth = 1f
    }
    private val path = Path()

    fun setData(scope: ScopeData) {
        data = scope
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val scope = data
        if (scope != null) {
            if (rgb) {
                val channels = listOfNotNull(scope.redHist, scope.greenHist, scope.blueHist)
                val max = channels.maxOfOrNull { smoothedMax(it) } ?: 1
                // 离屏图层里做加色混合，避免 ADD 混到背后的视频画面
                val layer = canvas.saveLayer(0f, 0f, w, h, null)
                channels.forEachIndexed { i, hist -> drawCurve(canvas, hist, max, w, h, channelPaints[i]) }
                canvas.restoreToCount(layer)
            } else {
                scope.lumaHist?.let { drawCurve(canvas, it, smoothedMax(it), w, h, lumaPaint) }
            }
        }

        // 25% / 50% / 75% 参考线
        for (q in 1..3) {
            val x = q / 4f * w
            canvas.drawLine(x, 0f, x, h, guidePaint)
        }
    }

    private fun drawCurve(canvas: Canvas, hist: IntArray, max: Int, w: Float, h: Float, paint: Paint) {
        path.reset()
        path.moveTo(0f, h)
        for (i in 0 until 256) {
            val x = i / 255f * w
            val y = h - (hist[i].toFloat() / max).coerceAtMost(1f) * (h - 3f)
            path.lineTo(x, y)
        }
        path.lineTo(w, h)
        path.close()
        canvas.drawPath(path, paint)
    }

    /**
     * 纯黑/纯白这种单一桶的尖峰会把其他部分压扁：取第二大的值放大 1.5 倍作为上限。
     */
    private fun smoothedMax(hist: IntArray): Int {
        var first = 0
        var second = 0
        for (v in hist) {
            if (v > first) {
                second = first
                first = v
            } else if (v > second) {
                second = v
            }
        }
        return (second * 3 / 2).coerceAtLeast(1).coerceAtMost(first.coerceAtLeast(1))
    }
}
