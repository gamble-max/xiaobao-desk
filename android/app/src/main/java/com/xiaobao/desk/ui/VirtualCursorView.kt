package com.xiaobao.desk.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.xiaobao.desk.core.CursorShapeState

class VirtualCursorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var normX = 0.5f
    private var normY = 0.5f
    private var cursorVisible = true
    private var cursorBitmap: Bitmap? = null
    private var hotX = 0
    private var hotY = 0
    private var hostDesktopW = 1920
    private var hostDesktopH = 1080
    private val dstRect = RectF()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    fun setCursorPosition(nx: Float, ny: Float) {
        normX = nx.coerceIn(0f, 1f)
        normY = ny.coerceIn(0f, 1f)
        invalidate()
    }

    fun setCursorVisible(visible: Boolean) {
        if (cursorVisible != visible) {
            cursorVisible = visible
            invalidate()
        }
    }

    fun setHostDesktopSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            hostDesktopW = w
            hostDesktopH = h
            invalidate()
        }
    }

    fun setCursorShape(shape: CursorShapeState) {
        cursorVisible = shape.visible
        if (shape.bitmap != null) {
            cursorBitmap = shape.bitmap
            hotX = shape.hotX
            hotY = shape.hotY
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!cursorVisible || width <= 0 || height <= 0) return
        val x = normX * width
        val y = normY * height
        val bmp = cursorBitmap
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            val scale = if (width > 0) {
                (width.toFloat() / hostDesktopW.coerceAtLeast(640).toFloat()).coerceIn(0.45f, 2.2f)
            } else {
                resources.displayMetrics.density * 0.55f
            }
            val left = x - hotX * scale
            val top = y - hotY * scale
            dstRect.set(left, top, left + bmp.width * scale, top + bmp.height * scale)
            canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
            return
        }

        val s = resources.displayMetrics.density * 1.15f
        path.reset()
        path.moveTo(x, y)
        path.lineTo(x, y + 18f * s)
        path.lineTo(x + 4.5f * s, y + 13.5f * s)
        path.lineTo(x + 8.5f * s, y + 20f * s)
        path.lineTo(x + 11.5f * s, y + 18.5f * s)
        path.lineTo(x + 7.5f * s, y + 12f * s)
        path.lineTo(x + 13.5f * s, y + 12f * s)
        path.close()

        canvas.drawPath(path, strokePaint)
        canvas.drawPath(path, fillPaint)
    }
}
