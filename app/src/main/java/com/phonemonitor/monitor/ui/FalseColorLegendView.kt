package com.phonemonitor.monitor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.phonemonitor.monitor.scope.FalseColor

/** 伪色图例：每行一个色块 + 含义，随刻度（IRE / S-Log3 档位）切换 */
class FalseColorLegendView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var scale: FalseColor.Scale = FalseColor.Scale.IRE
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val rowHeight = 15f * density
    private val swatch = 10f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
    private val swatchPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 240, 240, 240)
        textSize = 10f * density
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rows = FalseColor.legend(scale)
        val textW = rows.maxOfOrNull { textPaint.measureText(it.second) } ?: 0f
        val w = (paddingLeft + paddingRight + swatch + 6f * density + textW).toInt() + 1
        val h = (paddingTop + paddingBottom + rows.size * rowHeight).toInt() + 1
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        var y = paddingTop.toFloat()
        for ((color, label) in FalseColor.legend(scale)) {
            val top = y + (rowHeight - swatch) / 2f
            swatchPaint.color = color
            canvas.drawRect(paddingLeft.toFloat(), top, paddingLeft + swatch, top + swatch, swatchPaint)
            val baseline = y + rowHeight / 2f - (textPaint.ascent() + textPaint.descent()) / 2f
            canvas.drawText(label, paddingLeft + swatch + 6f * density, baseline, textPaint)
            y += rowHeight
        }
    }
}
