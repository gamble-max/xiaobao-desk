package com.xiaobao.desk.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.OverScroller
import com.xiaobao.desk.core.TerminalEmulator
import kotlin.math.max
import kotlin.math.roundToInt

class TerminalCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    val emulator = TerminalEmulator()

    var onTerminalSizeChanged: ((cols: Int, rows: Int) -> Unit)? = null
    var onTapTerminal: (() -> Unit)? = null
    var onLongPressTerminal: (() -> Unit)? = null
    var onImeCommitText: ((String) -> Unit)? = null
    var onImeBackspace: (() -> Unit)? = null
    var onImeKeyEvent: ((KeyEvent) -> Boolean)? = null

    private var fontSizeSp = 13f
    private var charWidth = 16f
    private var lineHeight = 32f
    private var fontAscent = 24f
    private var padX = 0f
    private var padY = 0f

    private var scrollOffsetLines = 0
    private var scrollAccumPx = 0f
    private var cursorBlinkOn = true
    private var attached = false
    private val scroller = OverScroller(context)

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = TerminalEmulator.DEFAULT_FG
    }
    private val bgPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val cursorPaint = Paint().apply {
        style = Paint.Style.FILL
        color = 0xCC38BDF8.toInt()
    }
    private val scrollbarPaint = Paint().apply {
        style = Paint.Style.FILL
        color = 0x8038BDF8.toInt()
    }
    private val charBuf = CharArray(2)

    private val blinkRunnable = object : Runnable {
        override fun run() {
            if (!attached) return
            cursorBlinkOn = !cursorBlinkOn
            invalidate()
            postDelayed(this, 550L)
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setFontSizeSp((fontSizeSp * detector.scaleFactor).coerceIn(9f, 24f))
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scroller.forceFinished(true)
                scrollAccumPx = 0f
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTapTerminal?.invoke()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                onLongPressTerminal?.invoke()
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                scrollAccumPx += distanceY
                val lh = lineHeight.coerceAtLeast(1f)
                val step = (scrollAccumPx / lh).toInt()
                if (step != 0) {
                    scrollAccumPx -= step * lh
                    scrollOffsetLines = (scrollOffsetLines - step).coerceIn(0, emulator.getScrollbackSize())
                    invalidate()
                }
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                val maxPx = (emulator.getScrollbackSize() * lineHeight).toInt()
                if (maxPx <= 0) return false
                val startY = (scrollOffsetLines * lineHeight).toInt()
                // Downward swipe (positive velocityY) increases scrollOffsetLines toward older history.
                scroller.fling(0, startY, 0, velocityY.toInt(), 0, 0, 0, maxPx)
                postInvalidateOnAnimation()
                return true
            }
        }
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        padX = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8f, resources.displayMetrics)
        padY = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6f, resources.displayMetrics)
        recomputeMetrics()
    }

    fun getFontSizeSp(): Float = fontSizeSp

    fun setFontSizeSp(sp: Float) {
        val clamped = sp.coerceIn(9f, 24f)
        if (kotlin.math.abs(clamped - fontSizeSp) < 0.1f && textPaint.textSize > 0f) return
        fontSizeSp = clamped
        recomputeMetrics()
        recalcGrid(notify = true)
        invalidate()
    }

    fun appendRemoteText(text: String) {
        val wasAtBottom = (scrollOffsetLines == 0)
        val prevSb = emulator.getScrollbackSize()
        emulator.feed(text)
        val newSb = emulator.getScrollbackSize()
        if (wasAtBottom) {
            scrollOffsetLines = 0
        } else {
            val delta = (newSb - prevSb).coerceAtLeast(0)
            scrollOffsetLines = (scrollOffsetLines + delta).coerceIn(0, newSb)
        }
        cursorBlinkOn = true
        invalidate()
    }

    fun scrollByLines(deltaUp: Int) {
        scroller.forceFinished(true)
        scrollAccumPx = 0f
        scrollOffsetLines = (scrollOffsetLines + deltaUp).coerceIn(0, emulator.getScrollbackSize())
        invalidate()
    }

    fun scrollPage(up: Boolean) {
        val step = (emulator.getRows() - 2).coerceAtLeast(3)
        scrollByLines(if (up) step else -step)
    }

    fun scrollToBottom() {
        scroller.forceFinished(true)
        scrollOffsetLines = 0
        scrollAccumPx = 0f
        cursorBlinkOn = true
        invalidate()
    }

    fun clearScreen() {
        emulator.clearAll()
        scrollOffsetLines = 0
        scrollAccumPx = 0f
        invalidate()
    }

    private fun recomputeMetrics() {
        textPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            fontSizeSp,
            resources.displayMetrics
        )
        charWidth = textPaint.measureText("M").coerceAtLeast(6f)
        val fm = textPaint.fontMetrics
        fontAscent = -fm.ascent
        lineHeight = (fm.descent - fm.ascent + fm.leading + 2f).coerceAtLeast(12f)
    }

    private fun recalcGrid(notify: Boolean) {
        val availW = (width - padX * 2f).toInt()
        val availH = (height - padY * 2f).toInt()
        if (availW <= 0 || availH <= 0) return
        val newCols = max(20, (availW / charWidth).toInt()).coerceIn(20, 400)
        val newRows = max(6, (availH / lineHeight).toInt()).coerceIn(6, 150)
        val changed = newCols != emulator.getCols() || newRows != emulator.getRows()
        if (changed) {
            emulator.resize(newCols, newRows)
            scrollOffsetLines = scrollOffsetLines.coerceIn(0, emulator.getScrollbackSize())
            if (notify) {
                onTerminalSizeChanged?.invoke(newCols, newRows)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        removeCallbacks(blinkRunnable)
        postDelayed(blinkRunnable, 550L)
    }

    override fun onDetachedFromWindow() {
        attached = false
        removeCallbacks(blinkRunnable)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recalcGrid(notify = true)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val lh = lineHeight.coerceAtLeast(1f)
            scrollOffsetLines = (scroller.currY / lh).roundToInt().coerceIn(0, emulator.getScrollbackSize())
            postInvalidateOnAnimation()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions =
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            private fun flushEditable() {
                val ed: Editable = editable ?: return
                if (ed.isEmpty()) return
                val out = ed.toString()
                ed.clear()
                Selection.setSelection(ed, 0)
                if (out.isNotEmpty()) {
                    onImeCommitText?.invoke(out)
                }
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val ok = super.commitText(text, newCursorPosition)
                flushEditable()
                return ok
            }

            override fun finishComposingText(): Boolean {
                val ok = super.finishComposingText()
                flushEditable()
                return ok
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val ed = editable
                if (ed == null || ed.isEmpty()) {
                    val count = beforeLength.coerceIn(1, 32)
                    repeat(count) { onImeBackspace?.invoke() }
                    return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                val ed = editable
                if (ed == null || ed.isEmpty()) {
                    val count = beforeLength.coerceIn(1, 32)
                    repeat(count) { onImeBackspace?.invoke() }
                    return true
                }
                return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                finishComposingText()
                onImeCommitText?.invoke("\r")
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val ed = editable
                    if (ed != null && ed.isNotEmpty() &&
                        (event.keyCode == KeyEvent.KEYCODE_ENTER ||
                            event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                            event.keyCode == KeyEvent.KEYCODE_TAB)
                    ) {
                        finishComposingText()
                    }
                }
                if (onImeKeyEvent?.invoke(event) == true) {
                    return true
                }
                return super.sendKeyEvent(event)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) {
            gestureDetector.onTouchEvent(event)
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (v != 0f) {
                scrollByLines((v * 3f).roundToInt().let { if (it == 0) (if (v > 0) 1 else -1) else it })
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(TerminalEmulator.DEFAULT_BG)
        val snap = emulator.snapshot(scrollOffsetLines)
        val rows = snap.lines.size
        val cols = snap.cols

        for (r in 0 until rows) {
            val rowObj = snap.lines[r]
            val topY = padY + r * lineHeight
            val baseY = topY + fontAscent
            var c = 0
            while (c < cols) {
                val flags = rowObj.flags[c].toInt()
                if ((flags and TerminalEmulator.FLAG_WIDE_TRAIL) != 0) {
                    c++
                    continue
                }
                val isWide = (c + 1 < cols) && ((rowObj.flags[c + 1].toInt() and TerminalEmulator.FLAG_WIDE_TRAIL) != 0)
                val cellSpan = if (isWide) 2 else 1
                var fg = rowObj.fg[c]
                var bg = rowObj.bg[c]
                if ((flags and TerminalEmulator.FLAG_INVERSE) != 0) {
                    val tmp = fg
                    fg = bg
                    bg = tmp
                }
                if ((flags and TerminalEmulator.FLAG_DIM) != 0) {
                    val a = (((fg ushr 24) and 0xFF) * 2 / 3)
                    fg = (fg and 0x00FFFFFF) or (a shl 24)
                }

                val leftX = padX + c * charWidth
                if (bg != TerminalEmulator.DEFAULT_BG) {
                    bgPaint.color = bg
                    canvas.drawRect(leftX, topY, leftX + charWidth * cellSpan, topY + lineHeight, bgPaint)
                }

                val ch = rowObj.chars[c]
                if (ch != ' ') {
                    textPaint.color = fg
                    textPaint.isFakeBoldText = (flags and TerminalEmulator.FLAG_BOLD) != 0
                    textPaint.isUnderlineText = (flags and TerminalEmulator.FLAG_UNDERLINE) != 0
                    charBuf[0] = ch
                    canvas.drawText(charBuf, 0, 1, leftX, baseY, textPaint)
                }
                c += cellSpan
            }
        }

        if (snap.cursorVisible && cursorBlinkOn) {
            val cx = padX + snap.cursorCol * charWidth
            val cy = padY + snap.cursorRow * lineHeight
            canvas.drawRect(cx, cy + 1f, cx + charWidth, cy + lineHeight - 1f, cursorPaint)
        }

        if (scrollOffsetLines > 0 && snap.scrollbackCount > 0) {
            val barW = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4f, resources.displayMetrics)
            val totalLines = snap.scrollbackCount + rows
            val viewH = height.toFloat()
            val thumbH = max(24f, viewH * rows.toFloat() / totalLines.toFloat())
            val ratio = (snap.scrollbackCount - scrollOffsetLines).toFloat() / snap.scrollbackCount.toFloat()
            val thumbY = ratio * (viewH - thumbH)
            canvas.drawRect(width - barW - 2f, thumbY, width - 2f, thumbY + thumbH, scrollbarPaint)
        }
    }
}
