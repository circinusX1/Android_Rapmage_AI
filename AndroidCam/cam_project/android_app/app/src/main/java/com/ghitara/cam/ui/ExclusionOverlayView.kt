package com.ghitara.cam.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

class ExclusionOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val borderPaint = Paint().apply {
        color = Color.RED
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val fillPaint = Paint().apply {
        color = Color.argb(70, 255, 0, 0)
        style = Paint.Style.FILL
    }

    private var startX = 0f
    private var startY = 0f
    private var endX = 0f
    private var endY = 0f
    var hasExclusion = false
        private set

    var onExclusionChanged: ((RectF?) -> Unit)? = null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x.coerceIn(0f, width.toFloat())
                startY = event.y.coerceIn(0f, height.toFloat())
                endX = startX
                endY = startY
                hasExclusion = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                endX = event.x.coerceIn(0f, width.toFloat())
                endY = event.y.coerceIn(0f, height.toFloat())
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                endX = event.x.coerceIn(0f, width.toFloat())
                endY = event.y.coerceIn(0f, height.toFloat())
                invalidate()
                onExclusionChanged?.invoke(getNormalizedExclusionRect())
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasExclusion) return
        val rect = RectF(
            min(startX, endX), min(startY, endY),
            max(startX, endX), max(startY, endY)
        )
        canvas.drawRect(rect, fillPaint)
        canvas.drawRect(rect, borderPaint)
    }

    fun clearExclusion() {
        hasExclusion = false
        invalidate()
        onExclusionChanged?.invoke(null)
    }

    fun getNormalizedExclusionRect(): RectF? {
        if (!hasExclusion || width == 0 || height == 0) return null
        return RectF(
            min(startX, endX) / width,
            min(startY, endY) / height,
            max(startX, endX) / width,
            max(startY, endY) / height
        )
    }
}
