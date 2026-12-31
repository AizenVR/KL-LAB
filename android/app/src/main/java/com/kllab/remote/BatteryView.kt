package com.kllab.remote

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** Ícone de bateria desenhado: contorno, terminal e carga proporcional. */
class BatteryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var level = 0
    private var charging = false

    fun setLevel(percent: Int, isCharging: Boolean) {
        level = percent.coerceIn(0, 100)
        charging = isCharging
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val stroke = 1.4f * resources.displayMetrics.density
        val bodyWidth = w - stroke * 3f
        val radius = h * 0.22f
        val body = RectF(stroke, stroke, stroke + bodyWidth, h - stroke)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.color = context.getColor(R.color.muted)
        canvas.drawRoundRect(body, radius, radius, paint)

        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(
            RectF(body.right + stroke * 0.4f, h * 0.34f, w, h * 0.66f),
            stroke * 0.5f, stroke * 0.5f, paint
        )

        if (level > 0) {
            val inset = stroke * 2f
            val fillWidth = (bodyWidth - inset * 2f) * level / 100f
            paint.color = when {
                charging -> context.getColor(R.color.accent)
                level <= 15 -> context.getColor(R.color.red)
                level <= 40 -> context.getColor(R.color.amber)
                else -> context.getColor(R.color.green)
            }
            if (fillWidth > 0f) {
                canvas.drawRoundRect(
                    RectF(body.left + inset, body.top + inset, body.left + inset + fillWidth, body.bottom - inset),
                    radius, radius, paint
                )
            }
        }
    }
}
