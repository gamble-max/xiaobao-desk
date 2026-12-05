package com.xiaobao.desk.core

import kotlin.math.max
import kotlin.math.min

class TerminalEmulator(
    initialCols: Int = 120,
    initialRows: Int = 36,
    private val maxScrollback: Int = 2000
) {
    companion object {
        const val DEFAULT_FG: Int = 0xFFE2E8F0.toInt()
        const val DEFAULT_BG: Int = 0xFF070B12.toInt()

        const val FLAG_BOLD: Int = 1 shl 0
        const val FLAG_DIM: Int = 1 shl 1
        const val FLAG_UNDERLINE: Int = 1 shl 2
        const val FLAG_INVERSE: Int = 1 shl 3
        const val FLAG_WIDE_TRAIL: Int = 1 shl 4

        private val ANSI_16 = intArrayOf(
            0xFF1E293B.toInt(), // 0 Black
            0xFFF87171.toInt(), // 1 Red
            0xFF4ADE80.toInt(), // 2 Green
            0xFFFACC15.toInt(), // 3 Yellow
            0xFF60A5FA.toInt(), // 4 Blue
            0xFFC084FC.toInt(), // 5 Magenta
            0xFF38BDF8.toInt(), // 6 Cyan
            0xFFCBD5E1.toInt(), // 7 White
            0xFF64748B.toInt(), // 8 Bright Black
            0xFFFCA5A5.toInt(), // 9 Bright Red
            0xFF86EFAC.toInt(), // 10 Bright Green
            0xFFFDE047.toInt(), // 11 Bright Yellow
            0xFF93C5FD.toInt(), // 12 Bright Blue
            0xFFD8B4FE.toInt(), // 13 Bright Magenta
            0xFF7DD3FC.toInt(), // 14 Bright Cyan
            0xFFF8FAFC.toInt()  // 15 Bright White
        )

        fun isWideChar(ch: Char): Boolean {
            val code = ch.code
            if (code < 0x1100) return false
            return (code in 0x1100..0x115F) ||
                (code in 0x2E80..0xA4CF && code != 0x303F) ||
                (code in 0xAC00..0xD7A3) ||
                (code in 0xF900..0xFAFF) ||
                (code in 0xFE10..0xFE19) ||
                (code in 0xFE30..0xFE6F) ||
                (code in 0xFF00..0xFF60) ||
                (code in 0xFFE0..0xFFE6)
        }

        private fun xterm256Color(index: Int): Int {
            val i = index.coerceIn(0, 255)
            if (i < 16) return ANSI_16[i]
            if (i < 232) {
                val c = i - 16
                val r = c / 36
                val g = (c / 6) % 6
                val b = c % 6
                val rr = if (r == 0) 0 else 55 + r * 40
                val gg = if (g == 0) 0 else 55 + g * 40
                val bb = if (b == 0) 0 else 55 + b * 40
                return (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
            val gray = 8 + (i - 232) * 10
            return (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
    }

    class TermRow(cols: Int) {
        var chars = CharArray(cols) { ' ' }
        var fg = IntArray(cols) { DEFAULT_FG }
        var bg = IntArray(cols) { DEFAULT_BG }
        var flags = ByteArray(cols) { 0 }

        fun clear(fgColor: Int = DEFAULT_FG, bgColor: Int = DEFAULT_BG) {
            chars.fill(' ')
            fg.fill(fgColor)
            bg.fill(bgColor)
            flags.fill(0)
        }

        fun clearRange(from: Int, toExclusive: Int, fgColor: Int = DEFAULT_FG, bgColor: Int = DEFAULT_BG) {
            val s = from.coerceIn(0, chars.size)
            val e = toExclusive.coerceIn(s, chars.size)
            for (i in s until e) {
                chars[i] = ' '
                fg[i] = fgColor
                bg[i] = bgColor
                flags[i] = 0
            }
        }

        fun copyFrom(): TermRow {
            val r = TermRow(chars.size)
            System.arraycopy(chars, 0, r.chars, 0, chars.size)
            System.arraycopy(fg, 0, r.fg, 0, fg.size)
            System.arraycopy(bg, 0, r.bg, 0, bg.size)
            System.arraycopy(flags, 0, r.flags, 0, flags.size)
            return r
        }

        fun resized(newCols: Int): TermRow {
            if (newCols == chars.size) return copyFrom()
            val r = TermRow(newCols)
            val copyLen = min(chars.size, newCols)
            System.arraycopy(chars, 0, r.chars, 0, copyLen)
            System.arraycopy(fg, 0, r.fg, 0, copyLen)
            System.arraycopy(bg, 0, r.bg, 0, copyLen)
            System.arraycopy(flags, 0, r.flags, 0, copyLen)
            if (copyLen > 0 && copyLen < chars.size &&
                (flags[copyLen - 1].toInt() and FLAG_WIDE_TRAIL) == 0 &&
                isWideChar(chars[copyLen - 1])
            ) {
                // Wide character truncated at right margin -> clear leftover half
                r.chars[copyLen - 1] = ' '
                r.flags[copyLen - 1] = 0
            }
            return r
        }

        fun toTrimmedText(): String {
            val sb = StringBuilder(chars.size)
            for (i in chars.indices) {
                if ((flags[i].toInt() and FLAG_WIDE_TRAIL) != 0) continue
                sb.append(chars[i])
            }
            var end = sb.length
            while (end > 0 && sb[end - 1] == ' ') end--
            return sb.substring(0, end)
        }
    }

    data class Snapshot(
        val cols: Int,
        val rows: Int,
        val cursorCol: Int,
        val cursorRow: Int,
        val cursorVisible: Boolean,
        val scrollbackCount: Int,
        val lines: List<TermRow>,
        val title: String
    )

    private enum class ParseState {
        NORMAL,
        ESC,
        CSI,
        OSC,
        OSC_ESC,
        CHARSET
    }

    private val lock = Any()
    private var cols = initialCols.coerceIn(20, 400)
    private var rows = initialRows.coerceIn(6, 150)

    private var screen = Array(rows) { TermRow(cols) }
    private val scrollback = ArrayDeque<TermRow>()

    private var altScreenActive = false
    private var savedMainScreen: Array<TermRow>? = null
    private var savedMainCursorCol = 0
    private var savedMainCursorRow = 0

    private var cursorCol = 0
    private var cursorRow = 0
    private var wrapPending = false
    private var savedCursorCol = 0
    private var savedCursorRow = 0
    private var cursorVisible = true

    private var scrollTop = 0
    private var scrollBottom = rows - 1

    private var curFg = DEFAULT_FG
    private var curBg = DEFAULT_BG
    private var curFlags = 0

    private var parseState = ParseState.NORMAL
    private val csiBuf = StringBuilder(64)
    private val oscBuf = StringBuilder(128)
    private var windowTitle = "PowerShell"

    fun getCols(): Int = synchronized(lock) { cols }
    fun getRows(): Int = synchronized(lock) { rows }
    fun getScrollbackSize(): Int = synchronized(lock) { if (altScreenActive) 0 else scrollback.size }
    fun getTitle(): String = synchronized(lock) { windowTitle }

    fun clearAll() {
        synchronized(lock) {
            scrollback.clear()
            for (r in screen) {
                r.clear(DEFAULT_FG, DEFAULT_BG)
            }
            cursorCol = 0
            cursorRow = 0
            wrapPending = false
            scrollTop = 0
            scrollBottom = rows - 1
        }
    }

    fun resize(newCols: Int, newRows: Int) {
        val tc = newCols.coerceIn(20, 400)
        val tr = newRows.coerceIn(6, 150)
        synchronized(lock) {
            if (tc == cols && tr == rows) return

            if (!altScreenActive) {
                val resizedScrollback = ArrayList<TermRow>(scrollback.size)
                for (r in scrollback) {
                    resizedScrollback.add(r.resized(tc))
                }
                scrollback.clear()
                scrollback.addAll(resizedScrollback)
            } else {
                savedMainScreen = savedMainScreen?.let { old ->
                    Array(tr) { idx ->
                        if (idx < old.size) old[idx].resized(tc) else TermRow(tc)
                    }
                }
                savedMainCursorCol = savedMainCursorCol.coerceIn(0, tc - 1)
                savedMainCursorRow = savedMainCursorRow.coerceIn(0, tr - 1)
            }

            val nextScreen = ArrayList<TermRow>(tr)
            if (tr < rows && !altScreenActive && cursorRow >= tr) {
                val pushCount = cursorRow - tr + 1
                for (i in 0 until pushCount) {
                    pushScrollback(screen[i].resized(tc))
                }
                for (i in pushCount until rows) {
                    if (nextScreen.size < tr) {
                        nextScreen.add(screen[i].resized(tc))
                    }
                }
                cursorRow = tr - 1
            } else {
                val copyRows = min(rows, tr)
                for (i in 0 until copyRows) {
                    nextScreen.add(screen[i].resized(tc))
                }
            }
            while (nextScreen.size < tr) {
                nextScreen.add(TermRow(tc))
            }

            screen = nextScreen.toTypedArray()
            cols = tc
            rows = tr
            scrollTop = 0
            scrollBottom = rows - 1
            cursorCol = cursorCol.coerceIn(0, cols - 1)
            cursorRow = cursorRow.coerceIn(0, rows - 1)
            wrapPending = false
        }
    }

    fun feed(text: String) {
        if (text.isEmpty()) return
        synchronized(lock) {
            for (i in text.indices) {
                processChar(text[i])
            }
        }
    }

    fun snapshot(scrollOffsetFromBottom: Int = 0): Snapshot {
        synchronized(lock) {
            val totalScrollback = if (altScreenActive) 0 else scrollback.size
            val clampedScroll = scrollOffsetFromBottom.coerceIn(0, totalScrollback)
            val viewRows = ArrayList<TermRow>(rows)
            val startGlobal = totalScrollback - clampedScroll
            for (r in 0 until rows) {
                val gIdx = startGlobal + r
                val rowObj = if (gIdx < totalScrollback) {
                    scrollback[gIdx]
                } else {
                    val sIdx = gIdx - totalScrollback
                    if (sIdx in screen.indices) screen[sIdx] else TermRow(cols)
                }
                viewRows.add(rowObj.copyFrom())
            }
            return Snapshot(
                cols = cols,
                rows = rows,
                cursorCol = cursorCol,
                cursorRow = cursorRow,
                cursorVisible = cursorVisible && clampedScroll == 0,
                scrollbackCount = totalScrollback,
                lines = viewRows,
                title = windowTitle
            )
        }
    }

    fun getPlainText(maxLines: Int = 500): String {
        synchronized(lock) {
            val out = ArrayList<String>()
            if (!altScreenActive) {
                val startIdx = max(0, scrollback.size - maxLines)
                for (i in startIdx until scrollback.size) {
                    out.add(scrollback[i].toTrimmedText())
                }
            }
            for (r in screen) {
                out.add(r.toTrimmedText())
            }
            while (out.isNotEmpty() && out.last().isEmpty()) {
                out.removeAt(out.lastIndex)
            }
            return out.joinToString("\n")
        }
    }

    fun getVisibleText(): String {
        synchronized(lock) {
            val out = ArrayList<String>(rows)
            for (r in screen) {
                out.add(r.toTrimmedText())
            }
            while (out.isNotEmpty() && out.last().isEmpty()) {
                out.removeAt(out.lastIndex)
            }
            return out.joinToString("\n")
        }
    }

    private fun processChar(ch: Char) {
        when (parseState) {
            ParseState.NORMAL -> processNormalChar(ch)
            ParseState.ESC -> processEscChar(ch)
            ParseState.CSI -> processCsiChar(ch)
            ParseState.OSC -> processOscChar(ch)
            ParseState.OSC_ESC -> processOscEscChar(ch)
            ParseState.CHARSET -> {
                parseState = ParseState.NORMAL
            }
        }
    }

    private fun processNormalChar(ch: Char) {
        when (ch) {
            '\u001B' -> {
                parseState = ParseState.ESC
            }
            '\r' -> {
                cursorCol = 0
                wrapPending = false
            }
            '\n', '\u000B', '\u000C' -> {
                lineFeed()
                wrapPending = false
            }
            '\b' -> {
                if (cursorCol > 0) {
                    cursorCol--
                }
                wrapPending = false
            }
            '\t' -> {
                val nextStop = ((cursorCol / 8) + 1) * 8
                cursorCol = min(cols - 1, nextStop)
                wrapPending = false
            }
            '\u0007' -> {
                // BEL ignored cleanly
            }
            else -> {
                if (ch.code < 0x20 || ch.code == 0x7F) return
                putPrintableChar(ch)
            }
        }
    }

    private fun processEscChar(ch: Char) {
        when (ch) {
            '[' -> {
                csiBuf.setLength(0)
                parseState = ParseState.CSI
            }
            ']' -> {
                oscBuf.setLength(0)
                parseState = ParseState.OSC
            }
            '(', ')', '*', '+' -> {
                parseState = ParseState.CHARSET
            }
            '7' -> {
                savedCursorCol = cursorCol
                savedCursorRow = cursorRow
                parseState = ParseState.NORMAL
            }
            '8' -> {
                cursorCol = savedCursorCol.coerceIn(0, cols - 1)
                cursorRow = savedCursorRow.coerceIn(0, rows - 1)
                wrapPending = false
                parseState = ParseState.NORMAL
            }
            'D' -> {
                lineFeed()
                parseState = ParseState.NORMAL
            }
            'E' -> {
                cursorCol = 0
                lineFeed()
                parseState = ParseState.NORMAL
            }
            'M' -> {
                reverseLineFeed()
                parseState = ParseState.NORMAL
            }
            'c' -> {
                curFg = DEFAULT_FG
                curBg = DEFAULT_BG
                curFlags = 0
                clearAll()
                parseState = ParseState.NORMAL
            }
            else -> {
                parseState = ParseState.NORMAL
            }
        }
    }

    private fun processCsiChar(ch: Char) {
        val code = ch.code
        if (code in 0x40..0x7E) {
            val raw = csiBuf.toString()
            parseState = ParseState.NORMAL
            executeCsi(raw, ch)
        } else if (csiBuf.length < 128) {
            if (code >= 0x20) {
                csiBuf.append(ch)
            }
        } else {
            parseState = ParseState.NORMAL
        }
    }

    private fun processOscChar(ch: Char) {
        when (ch) {
            '\u0007' -> {
                handleOsc(oscBuf.toString())
                parseState = ParseState.NORMAL
            }
            '\u001B' -> {
                parseState = ParseState.OSC_ESC
            }
            else -> {
                if (oscBuf.length < 512) {
                    oscBuf.append(ch)
                }
            }
        }
    }

    private fun processOscEscChar(ch: Char) {
        if (ch == '\\') {
            handleOsc(oscBuf.toString())
            parseState = ParseState.NORMAL
        } else {
            if (oscBuf.length < 512) {
                oscBuf.append('\u001B').append(ch)
            }
            parseState = ParseState.OSC
        }
    }

    private fun handleOsc(raw: String) {
        val sep = raw.indexOf(';')
        if (sep <= 0) return
        val cmd = raw.substring(0, sep)
        val payload = raw.substring(sep + 1)
        if (cmd == "0" || cmd == "2") {
            val clean = payload.trim()
            if (clean.isNotEmpty()) {
                windowTitle = clean
            }
        }
    }

    private fun parseCsiParams(raw: String): Pair<Boolean, IntArray> {
        var isPrivate = false
        var clean = raw
        if (clean.startsWith("?")) {
            isPrivate = true
            clean = clean.substring(1)
        } else if (clean.startsWith(">") || clean.startsWith("!") || clean.startsWith("=")) {
            clean = clean.substring(1)
        }
        // Strip intermediate bytes if any before final byte
        val cleanedDigits = StringBuilder(clean.length)
        for (c in clean) {
            if (c in '0'..'9' || c == ';' || c == ':') {
                cleanedDigits.append(if (c == ':') ';' else c)
            }
        }
        val s = cleanedDigits.toString()
        if (s.isEmpty()) return isPrivate to IntArray(0)
        val parts = s.split(';')
        val out = IntArray(parts.size)
        for (i in parts.indices) {
            out[i] = parts[i].toIntOrNull() ?: 0
        }
        return isPrivate to out
    }

    private fun executeCsi(raw: String, finalCh: Char) {
        val (isPrivate, params) = parseCsiParams(raw)
        fun p(idx: Int, defaultVal: Int): Int {
            if (idx >= params.size) return defaultVal
            return if (params[idx] == 0) defaultVal else params[idx]
        }

        if (isPrivate) {
            when (finalCh) {
                'h', 'l' -> {
                    val set = (finalCh == 'h')
                    for (code in params) {
                        when (code) {
                            25 -> cursorVisible = set
                            1049, 47, 1047 -> switchAltScreen(set)
                        }
                    }
                }
            }
            return
        }

        when (finalCh) {
            'm' -> applySgr(params)
            'A' -> {
                cursorRow = max(scrollTop, cursorRow - p(0, 1))
                wrapPending = false
            }
            'B', 'e' -> {
                cursorRow = min(scrollBottom, cursorRow + p(0, 1))
                wrapPending = false
            }
            'C', 'a' -> {
                cursorCol = min(cols - 1, cursorCol + p(0, 1))
                wrapPending = false
            }
            'D' -> {
                cursorCol = max(0, cursorCol - p(0, 1))
                wrapPending = false
            }
            'E' -> {
                cursorRow = min(scrollBottom, cursorRow + p(0, 1))
                cursorCol = 0
                wrapPending = false
            }
            'F' -> {
                cursorRow = max(scrollTop, cursorRow - p(0, 1))
                cursorCol = 0
                wrapPending = false
            }
            'G', '`' -> {
                cursorCol = (p(0, 1) - 1).coerceIn(0, cols - 1)
                wrapPending = false
            }
            'H', 'f' -> {
                val r = (p(0, 1) - 1).coerceIn(0, rows - 1)
                val c = (p(1, 1) - 1).coerceIn(0, cols - 1)
                cursorRow = r
                cursorCol = c
                wrapPending = false
            }
            'd' -> {
                cursorRow = (p(0, 1) - 1).coerceIn(0, rows - 1)
                wrapPending = false
            }
            'J' -> eraseDisplay(if (params.isEmpty()) 0 else params[0])
            'K' -> eraseLine(if (params.isEmpty()) 0 else params[0])
            'X' -> {
                val count = p(0, 1)
                screen[cursorRow].clearRange(cursorCol, min(cols, cursorCol + count), curFg, curBg)
            }
            'P' -> deleteChars(p(0, 1))
            '@' -> insertChars(p(0, 1))
            'L' -> insertLines(p(0, 1))
            'M' -> deleteLines(p(0, 1))
            'S' -> scrollUpRegion(scrollTop, scrollBottom, p(0, 1), pushToHistory = !altScreenActive && scrollTop == 0)
            'T' -> scrollDownRegion(scrollTop, scrollBottom, p(0, 1))
            'r' -> {
                val top = (p(0, 1) - 1).coerceIn(0, rows - 1)
                val bot = (p(1, rows) - 1).coerceIn(0, rows - 1)
                if (top < bot) {
                    scrollTop = top
                    scrollBottom = bot
                } else {
                    scrollTop = 0
                    scrollBottom = rows - 1
                }
                cursorCol = 0
                cursorRow = 0
                wrapPending = false
            }
            's' -> {
                savedCursorCol = cursorCol
                savedCursorRow = cursorRow
            }
            'u' -> {
                cursorCol = savedCursorCol.coerceIn(0, cols - 1)
                cursorRow = savedCursorRow.coerceIn(0, rows - 1)
                wrapPending = false
            }
        }
    }

    private fun applySgr(params: IntArray) {
        if (params.isEmpty()) {
            curFg = DEFAULT_FG
            curBg = DEFAULT_BG
            curFlags = 0
            return
        }
        var i = 0
        while (i < params.size) {
            when (val code = params[i]) {
                0 -> {
                    curFg = DEFAULT_FG
                    curBg = DEFAULT_BG
                    curFlags = 0
                }
                1 -> curFlags = curFlags or FLAG_BOLD
                2 -> curFlags = curFlags or FLAG_DIM
                4 -> curFlags = curFlags or FLAG_UNDERLINE
                7 -> curFlags = curFlags or FLAG_INVERSE
                22 -> curFlags = curFlags and (FLAG_BOLD or FLAG_DIM).inv()
                24 -> curFlags = curFlags and FLAG_UNDERLINE.inv()
                27 -> curFlags = curFlags and FLAG_INVERSE.inv()
                in 30..37 -> curFg = ANSI_16[code - 30]
                39 -> curFg = DEFAULT_FG
                in 40..47 -> curBg = ANSI_16[code - 40]
                49 -> curBg = DEFAULT_BG
                in 90..97 -> curFg = ANSI_16[8 + (code - 90)]
                in 100..107 -> curBg = ANSI_16[8 + (code - 100)]
                38, 48 -> {
                    val isFg = (code == 38)
                    if (i + 1 < params.size && params[i + 1] == 5 && i + 2 < params.size) {
                        val color = xterm256Color(params[i + 2])
                        if (isFg) curFg = color else curBg = color
                        i += 2
                    } else if (i + 1 < params.size && params[i + 1] == 2 && i + 4 < params.size) {
                        val r = params[i + 2].coerceIn(0, 255)
                        val g = params[i + 3].coerceIn(0, 255)
                        val b = params[i + 4].coerceIn(0, 255)
                        val color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        if (isFg) curFg = color else curBg = color
                        i += 4
                    }
                }
            }
            i++
        }
    }

    private fun switchAltScreen(enable: Boolean) {
        if (enable == altScreenActive) return
        if (enable) {
            savedMainScreen = Array(rows) { idx -> screen[idx].copyFrom() }
            savedMainCursorCol = cursorCol
            savedMainCursorRow = cursorRow
            screen = Array(rows) { TermRow(cols) }
            cursorCol = 0
            cursorRow = 0
            scrollTop = 0
            scrollBottom = rows - 1
            altScreenActive = true
        } else {
            val prev = savedMainScreen
            screen = if (prev != null) {
                Array(rows) { idx -> if (idx < prev.size) prev[idx].resized(cols) else TermRow(cols) }
            } else {
                Array(rows) { TermRow(cols) }
            }
            savedMainScreen = null
            cursorCol = savedMainCursorCol.coerceIn(0, cols - 1)
            cursorRow = savedMainCursorRow.coerceIn(0, rows - 1)
            scrollTop = 0
            scrollBottom = rows - 1
            altScreenActive = false
        }
        wrapPending = false
    }

    private fun putPrintableChar(ch: Char) {
        val wide = isWideChar(ch)
        val width = if (wide && cols >= 2) 2 else 1
        if (wrapPending || (wide && cursorCol == cols - 1 && cols >= 2)) {
            if (wide && cursorCol == cols - 1) {
                screen[cursorRow].clearRange(cursorCol, cols, curFg, curBg)
            }
            cursorCol = 0
            lineFeed()
            wrapPending = false
        }

        val row = screen[cursorRow]
        if (cursorCol in 0 until cols) {
            if ((row.flags[cursorCol].toInt() and FLAG_WIDE_TRAIL) != 0 && cursorCol > 0) {
                row.chars[cursorCol - 1] = ' '
                row.flags[cursorCol - 1] = 0
            }
            row.chars[cursorCol] = ch
            row.fg[cursorCol] = curFg
            row.bg[cursorCol] = curBg
            row.flags[cursorCol] = (curFlags and FLAG_WIDE_TRAIL.inv()).toByte()

            if (width == 2 && cursorCol + 1 < cols) {
                row.chars[cursorCol + 1] = ' '
                row.fg[cursorCol + 1] = curFg
                row.bg[cursorCol + 1] = curBg
                row.flags[cursorCol + 1] = (curFlags or FLAG_WIDE_TRAIL).toByte()
            } else if (cursorCol + 1 < cols && (row.flags[cursorCol + 1].toInt() and FLAG_WIDE_TRAIL) != 0) {
                row.chars[cursorCol + 1] = ' '
                row.flags[cursorCol + 1] = 0
            }
        }

        if (cursorCol + width >= cols) {
            cursorCol = cols - 1
            wrapPending = true
        } else {
            cursorCol += width
        }
    }

    private fun lineFeed() {
        if (cursorRow == scrollBottom) {
            scrollUpRegion(scrollTop, scrollBottom, 1, pushToHistory = !altScreenActive && scrollTop == 0)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    private fun reverseLineFeed() {
        if (cursorRow == scrollTop) {
            scrollDownRegion(scrollTop, scrollBottom, 1)
        } else if (cursorRow > 0) {
            cursorRow--
        }
    }

    private fun pushScrollback(row: TermRow) {
        if (maxScrollback <= 0) return
        if (scrollback.size >= maxScrollback) {
            scrollback.removeFirst()
        }
        scrollback.addLast(row)
    }

    private fun scrollUpRegion(top: Int, bottom: Int, count: Int, pushToHistory: Boolean) {
        val t = top.coerceIn(0, rows - 1)
        val b = bottom.coerceIn(t, rows - 1)
        val n = count.coerceAtLeast(1)
        val span = b - t + 1
        if (n >= span) {
            if (pushToHistory) {
                for (i in t..b) pushScrollback(screen[i])
            }
            for (i in t..b) screen[i] = TermRow(cols)
            return
        }
        if (pushToHistory) {
            for (i in 0 until n) pushScrollback(screen[t + i])
        }
        for (i in t..(b - n)) {
            screen[i] = screen[i + n]
        }
        for (i in (b - n + 1)..b) {
            screen[i] = TermRow(cols)
        }
    }

    private fun scrollDownRegion(top: Int, bottom: Int, count: Int) {
        val t = top.coerceIn(0, rows - 1)
        val b = bottom.coerceIn(t, rows - 1)
        val n = count.coerceAtLeast(1)
        val span = b - t + 1
        if (n >= span) {
            for (i in t..b) screen[i] = TermRow(cols)
            return
        }
        for (i in b downTo (t + n)) {
            screen[i] = screen[i - n]
        }
        for (i in t until (t + n)) {
            screen[i] = TermRow(cols)
        }
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                screen[cursorRow].clearRange(cursorCol, cols, DEFAULT_FG, curBg)
                for (r in (cursorRow + 1) until rows) {
                    screen[r].clear(DEFAULT_FG, curBg)
                }
            }
            1 -> {
                for (r in 0 until cursorRow) {
                    screen[r].clear(DEFAULT_FG, curBg)
                }
                screen[cursorRow].clearRange(0, cursorCol + 1, DEFAULT_FG, curBg)
            }
            2, 3 -> {
                if (mode == 2 && !altScreenActive) {
                    var lastNonEmpty = -1
                    for (r in (rows - 1) downTo 0) {
                        if (screen[r].toTrimmedText().isNotEmpty()) {
                            lastNonEmpty = r
                            break
                        }
                    }
                    for (r in 0..lastNonEmpty) {
                        pushScrollback(screen[r].copyFrom())
                    }
                } else if (mode == 3 && !altScreenActive) {
                    scrollback.clear()
                }
                for (r in 0 until rows) {
                    screen[r].clear(DEFAULT_FG, curBg)
                }
            }
        }
        wrapPending = false
    }

    private fun eraseLine(mode: Int) {
        val row = screen[cursorRow]
        when (mode) {
            0 -> row.clearRange(cursorCol, cols, DEFAULT_FG, curBg)
            1 -> row.clearRange(0, cursorCol + 1, DEFAULT_FG, curBg)
            2 -> row.clear(DEFAULT_FG, curBg)
        }
        wrapPending = false
    }

    private fun deleteChars(count: Int) {
        val row = screen[cursorRow]
        val n = count.coerceIn(1, cols - cursorCol)
        for (c in cursorCol until (cols - n)) {
            row.chars[c] = row.chars[c + n]
            row.fg[c] = row.fg[c + n]
            row.bg[c] = row.bg[c + n]
            row.flags[c] = row.flags[c + n]
        }
        row.clearRange(cols - n, cols, DEFAULT_FG, curBg)
    }

    private fun insertChars(count: Int) {
        val row = screen[cursorRow]
        val n = count.coerceIn(1, cols - cursorCol)
        for (c in (cols - 1) downTo (cursorCol + n)) {
            row.chars[c] = row.chars[c - n]
            row.fg[c] = row.fg[c - n]
            row.bg[c] = row.bg[c - n]
            row.flags[c] = row.flags[c - n]
        }
        row.clearRange(cursorCol, min(cols, cursorCol + n), DEFAULT_FG, curBg)
    }

    private fun insertLines(count: Int) {
        if (cursorRow in scrollTop..scrollBottom) {
            scrollDownRegion(cursorRow, scrollBottom, count)
        }
    }

    private fun deleteLines(count: Int) {
        if (cursorRow in scrollTop..scrollBottom) {
            scrollUpRegion(cursorRow, scrollBottom, count, pushToHistory = false)
        }
    }
}
