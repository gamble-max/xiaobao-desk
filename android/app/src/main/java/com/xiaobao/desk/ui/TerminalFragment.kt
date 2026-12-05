package com.xiaobao.desk.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.xiaobao.desk.R
import com.xiaobao.desk.core.ConnectionPath
import com.xiaobao.desk.core.ConnectionState
import com.xiaobao.desk.core.PublicRelayShellClient
import com.xiaobao.desk.core.PublicShellState
import com.xiaobao.desk.core.TerminalClient
import com.xiaobao.desk.core.XbConnectionManager
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class TerminalFragment : Fragment() {

    private lateinit var conn: XbConnectionManager
    private lateinit var publicShell: PublicRelayShellClient
    private lateinit var termRootContainer: View
    private lateinit var llTermMainColumn: LinearLayout
    private lateinit var llTermNormalTopBar: LinearLayout
    private lateinit var tvTermTitle: TextView
    private lateinit var tvNoticeBanner: TextView
    private lateinit var termCanvasView: TerminalCanvasView
    private lateinit var llTermQuickKeys: LinearLayout
    private lateinit var llTermQuickKeyRow: LinearLayout
    private lateinit var llTermFsHud: LinearLayout
    private lateinit var tvTermFsSize: TextView
    private lateinit var btnTermFsMiniExpand: Button
    private lateinit var btnTermShowQuickKeys: Button

    private var ctrlSticky = false
    private var altSticky = false
    private var btnQuickCtrl: Button? = null
    private var btnQuickAlt: Button? = null

    private var isFullscreen = false
    private var hudCollapsed = false
    private var quickKeysHidden = false
    private var shellOpened = false
    private var lastSentCols = 0
    private var lastSentRows = 0
    private var usingPublicFallback = false
    private var autoRelayAttempted = false
    private var sawDisconnectOrError = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val locTmp = IntArray(2)
    private val hideBannerRunnable = Runnable {
        if (isAdded && ::tvNoticeBanner.isInitialized) {
            tvNoticeBanner.visibility = View.GONE
        }
    }
    private val debouncedResizeRunnable = Runnable {
        if (!isAdded || !::conn.isInitialized || !::termCanvasView.isInitialized) return@Runnable
        val cols = termCanvasView.emulator.getCols()
        val rows = termCanvasView.emulator.getRows()
        if (usingPublicFallback) {
            if (publicShell.state.value == PublicShellState.CONNECTED && (cols != lastSentCols || rows != lastSentRows)) {
                lastSentCols = cols
                lastSentRows = rows
                publicShell.resize(cols, rows)
            }
            return@Runnable
        }
        if (conn.connectionState.value == ConnectionState.CONNECTED) {
            if (!shellOpened) {
                openShellWithCurrentGrid()
            } else if (cols != lastSentCols || rows != lastSentRows) {
                lastSentCols = cols
                lastSentRows = rows
                conn.terminalClient.resize(cols, rows)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_terminal, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val main = requireActivity() as MainActivity
        conn = main.connectionManager
        publicShell = main.publicShellClient
        usingPublicFallback = publicShell.isActive() && conn.connectionState.value != ConnectionState.CONNECTED

        termRootContainer = view.findViewById(R.id.termRootContainer)
        llTermMainColumn = view.findViewById(R.id.llTermMainColumn)
        llTermNormalTopBar = view.findViewById(R.id.llTermNormalTopBar)
        tvTermTitle = view.findViewById(R.id.tvTermTitle)
        tvNoticeBanner = view.findViewById(R.id.tvTermNoticeBanner)
        termCanvasView = view.findViewById(R.id.termCanvasView)
        llTermQuickKeys = view.findViewById(R.id.llTermQuickKeys)
        llTermQuickKeyRow = view.findViewById(R.id.llTermQuickKeyRow)
        llTermFsHud = view.findViewById(R.id.llTermFsHud)
        tvTermFsSize = view.findViewById(R.id.tvTermFsSize)
        btnTermFsMiniExpand = view.findViewById(R.id.btnTermFsMiniExpand)
        btnTermShowQuickKeys = view.findViewById(R.id.btnTermShowQuickKeys)

        ViewCompat.setOnApplyWindowInsetsListener(termRootContainer) { root, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            root.getLocationInWindow(locTmp)
            val rootBottom = locTmp[1] + root.height
            val decorH = root.rootView.height
            val occluded = if (decorH > 0 && rootBottom > 0) (decorH - rootBottom).coerceAtLeast(0) else 0
            val imePad = (ime.bottom - occluded).coerceAtLeast(0)
            if (llTermMainColumn.paddingBottom != imePad) {
                llTermMainColumn.setPadding(0, 0, 0, imePad)
            }
            insets
        }

        val prefs = requireContext().getSharedPreferences("xb_terminal_prefs", Context.MODE_PRIVATE)
        val savedFontSp = prefs.getFloat("font_size_sp", 13f).coerceIn(9f, 24f)
        termCanvasView.setFontSizeSp(savedFontSp)

        if (conn.terminalClient.getBufferEmpty()) {
            termCanvasView.appendRemoteText("\u001B[36mXiaobaoDesk Remote PowerShell\u001B[0m\r\n")
        }

        termCanvasView.onTerminalSizeChanged = { cols, rows ->
            updateSizeLabels(cols, rows)
            mainHandler.removeCallbacks(debouncedResizeRunnable)
            mainHandler.postDelayed(debouncedResizeRunnable, 120L)
        }
        termCanvasView.onTapTerminal = {
            showSoftKeyboard()
        }
        termCanvasView.onLongPressTerminal = {
            showTerminalContextMenu()
        }

        setupImeBridge()
        setupQuickKeyBar()
        bindButtons()

        termCanvasView.post {
            if (!isAdded) return@post
            termCanvasView.requestFocus()
            updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
            if (main.pendingPublicFallbackShell) {
                main.pendingPublicFallbackShell = false
                startPublicFallbackShell()
            } else if (conn.connectionState.value == ConnectionState.CONNECTED && !shellOpened && !usingPublicFallback) {
                openShellWithCurrentGrid()
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            conn.terminalClient.textFlow.collect { chunk ->
                if (chunk.contains("Terminal disabled by host configuration", ignoreCase = true)) {
                    showBanner("电脑没有开启远程终端，请在电脑客户端设置中开启")
                    return@collect
                }
                termCanvasView.appendRemoteText(chunk)
                if (::tvTermTitle.isInitialized) {
                    updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            publicShell.textFlow.collect { chunk ->
                termCanvasView.appendRemoteText(chunk)
                if (::tvTermTitle.isInitialized) {
                    updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            publicShell.state.collectLatest { st ->
                if (st == PublicShellState.ERROR) {
                    val err = publicShell.lastError.value ?: "公共加密通道连接失败"
                    showBanner(err)
                }
                updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            publicShell.brokerLabel.collectLatest {
                updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            publicShell.rttMs.collectLatest {
                updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            conn.connectionState.collectLatest { state ->
                when (state) {
                    ConnectionState.CONNECTED -> {
                        if (publicShell.isActive()) {
                            publicShell.disconnect()
                        }
                        usingPublicFallback = false
                        autoRelayAttempted = false
                        val needOpen = !shellOpened || sawDisconnectOrError
                        sawDisconnectOrError = false
                        if (needOpen) {
                            shellOpened = false
                            val pathLabel = formatPathTag(conn.connectionPath.value)
                            termCanvasView.appendRemoteText("\r\n\u001B[90m[已连接 · $pathLabel]\u001B[0m\r\n")
                            openShellWithCurrentGrid()
                        }
                        updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
                    }
                    ConnectionState.CONNECTING, ConnectionState.AUTHENTICATING -> {
                        shellOpened = false
                        sawDisconnectOrError = true
                        updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
                    }
                    ConnectionState.DISCONNECTED -> {
                        shellOpened = false
                        sawDisconnectOrError = true
                        updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
                    }
                    ConnectionState.ERROR -> {
                        shellOpened = false
                        sawDisconnectOrError = true
                        updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
                        if (!autoRelayAttempted && !usingPublicFallback) {
                            autoRelayAttempted = true
                            termCanvasView.appendRemoteText("\r\n\u001B[33m[直连受阻，正在自动切换至公共端到端加密通道...]\u001B[0m\r\n")
                            startPublicFallbackShell()
                        } else if (!usingPublicFallback) {
                            val errMsg = conn.lastError.value ?: "连接中断"
                            showBanner("连接异常：$errMsg（可点击「公共保底」或「重连」）")
                        }
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            conn.connectionPath.collectLatest {
                updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            conn.stats.collectLatest {
                updateSizeLabels(termCanvasView.emulator.getCols(), termCanvasView.emulator.getRows())
            }
        }

        if (main.pendingTerminalFullscreen) {
            main.pendingTerminalFullscreen = false
            enterFullscreenMode()
        } else {
            applyFullscreenUiState()
        }
    }

    private fun TerminalClient.getBufferEmpty(): Boolean =
        termCanvasView.emulator.getPlainText(5).isBlank()

    private fun formatPathTag(path: ConnectionPath): String = when (path) {
        ConnectionPath.DIRECT_LAN -> "LAN"
        ConnectionPath.DIRECT_IPV6 -> "IPv6"
        ConnectionPath.RELAY_HUB -> "中继保底"
        ConnectionPath.NONE -> "--"
    }

    private fun triggerRelayFallbackConnect() {
        startPublicFallbackShell()
    }

    fun startPublicFallbackShell() {
        if (!isAdded) return
        val main = activity as? MainActivity ?: return
        val profiles = ConnectionProfileStore(requireContext()).loadAll()
        val profile = main.activeProfileId?.let { id -> profiles.firstOrNull { it.id == id } } ?: profiles.firstOrNull()
        if (profile == null) {
            showBanner("尚未配置可用设备，请先在连接页添加或配对一台电脑")
            return
        }
        val hostFp = profile.hostCertFingerprint.trim().ifEmpty { profile.certFingerprint.trim() }
        if (hostFp.isBlank() || profile.password.isBlank()) {
            showBanner("当前设备缺少主机指纹或连接密码，无法建立公共端到端加密通道")
            return
        }
        autoRelayAttempted = true
        usingPublicFallback = true
        shellOpened = false
        if (conn.connectionState.value != ConnectionState.CONNECTED || conn.isConnectionStale()) {
            conn.disconnect()
        }
        val cols = termCanvasView.emulator.getCols()
        val rows = termCanvasView.emulator.getRows()
        lastSentCols = cols
        lastSentRows = rows
        termCanvasView.appendRemoteText("\r\n\u001B[36m[正在通过公共端到端加密通道 (EMQX / HiveMQ) 连接 ${profile.name}...]\u001B[0m\r\n")
        publicShell.connectAndOpen(hostFp, profile.password, cols, rows)
        updateSizeLabels(cols, rows)
    }

    private fun openShellWithCurrentGrid() {
        val cols = termCanvasView.emulator.getCols()
        val rows = termCanvasView.emulator.getRows()
        if (usingPublicFallback) {
            startPublicFallbackShell()
            return
        }
        if (conn.connectionState.value != ConnectionState.CONNECTED) {
            val main = activity as? MainActivity
            if (main != null && main.connectTerminalFallback(forceRelay = false)) {
                showBanner("正在尝试直连电脑终端（超时将自动切换公共保底通道）...")
            } else {
                showBanner("尚未连接到电脑，请先在连接页建立连接")
            }
            return
        }
        usingPublicFallback = false
        conn.sendStreamEnable(false)
        lastSentCols = cols
        lastSentRows = rows
        shellOpened = true
        conn.terminalClient.open(cols, rows)
    }

    private fun bindButtons() {
        view?.findViewById<Button>(R.id.btnTermOpen)?.setOnClickListener {
            openShellWithCurrentGrid()
        }
        view?.findViewById<Button>(R.id.btnTermRelayFallback)?.setOnClickListener {
            triggerRelayFallbackConnect()
        }
        view?.findViewById<Button>(R.id.btnTermClear)?.setOnClickListener {
            termCanvasView.clearScreen()
        }
        view?.findViewById<Button>(R.id.btnTermFontDown)?.setOnClickListener { adjustFontSize(-1f) }
        view?.findViewById<Button>(R.id.btnTermFontUp)?.setOnClickListener { adjustFontSize(1f) }
        view?.findViewById<Button>(R.id.btnTermFullscreen)?.setOnClickListener { enterFullscreenMode() }

        view?.findViewById<Button>(R.id.btnTermFsFontDown)?.setOnClickListener { adjustFontSize(-1f) }
        view?.findViewById<Button>(R.id.btnTermFsFontUp)?.setOnClickListener { adjustFontSize(1f) }
        view?.findViewById<Button>(R.id.btnTermFsReconnect)?.setOnClickListener { openShellWithCurrentGrid() }
        view?.findViewById<Button>(R.id.btnTermFsRelayFallback)?.setOnClickListener {
            triggerRelayFallbackConnect()
        }
        view?.findViewById<Button>(R.id.btnTermFsExit)?.setOnClickListener { exitFullscreenMode() }
        view?.findViewById<Button>(R.id.btnTermFsCollapse)?.setOnClickListener {
            hudCollapsed = true
            applyFullscreenUiState()
        }
        btnTermFsMiniExpand.setOnClickListener {
            hudCollapsed = false
            applyFullscreenUiState()
        }
        view?.findViewById<Button>(R.id.btnTermHideQuickKeys)?.setOnClickListener {
            quickKeysHidden = true
            applyQuickKeysUiState()
        }
        btnTermShowQuickKeys.setOnClickListener {
            quickKeysHidden = false
            applyQuickKeysUiState()
        }
    }

    private fun adjustFontSize(deltaSp: Float) {
        val next = (termCanvasView.getFontSizeSp() + deltaSp).coerceIn(9f, 24f)
        termCanvasView.setFontSizeSp(next)
        requireContext().getSharedPreferences("xb_terminal_prefs", Context.MODE_PRIVATE)
            .edit().putFloat("font_size_sp", next).apply()
    }

    private fun updateSizeLabels(cols: Int, rows: Int) {
        if (!isAdded || !::conn.isInitialized) return
        val sizeStr = "${cols}×${rows}"
        val statusSuffix = if (usingPublicFallback) {
            val label = publicShell.brokerLabel.value.ifBlank { "公共加密" }
            when (publicShell.state.value) {
                PublicShellState.CONNECTED -> {
                    val rtt = publicShell.rttMs.value
                    if (rtt > 0L) "$label ${rtt}ms" else label
                }
                PublicShellState.CONNECTING -> "$label 连接中..."
                PublicShellState.ERROR -> "$label 失败"
                PublicShellState.DISCONNECTED -> "$label 已断开"
            }
        } else {
            when (conn.connectionState.value) {
                ConnectionState.CONNECTED -> {
                    val p = formatPathTag(conn.connectionPath.value)
                    val rtt = conn.stats.value?.rttMs ?: 0L
                    if (rtt > 0L) "$p ${rtt}ms" else p
                }
                ConnectionState.CONNECTING, ConnectionState.AUTHENTICATING -> "连接中..."
                ConnectionState.ERROR -> "已断开"
                ConnectionState.DISCONNECTED -> "未连接"
            }
        }
        if (::tvTermTitle.isInitialized) {
            val title = termCanvasView.emulator.getTitle().ifBlank { "PowerShell" }
            tvTermTitle.text = "$title · $sizeStr · $statusSuffix"
        }
        if (::tvTermFsSize.isInitialized) {
            tvTermFsSize.text = "$sizeStr · $statusSuffix"
        }
    }

    fun enterFullscreenMode() {
        isFullscreen = true
        hudCollapsed = false
        (activity as? MainActivity)?.setTerminalFullscreen(true)
        applyFullscreenUiState()
    }

    fun exitFullscreenMode() {
        if (!isFullscreen) return
        isFullscreen = false
        hudCollapsed = false
        (activity as? MainActivity)?.setTerminalFullscreen(false)
        applyFullscreenUiState()
    }

    private fun applyFullscreenUiState() {
        if (!::llTermNormalTopBar.isInitialized) return
        llTermNormalTopBar.visibility = if (isFullscreen) View.GONE else View.VISIBLE
        if (isFullscreen) {
            llTermFsHud.visibility = if (hudCollapsed) View.GONE else View.VISIBLE
            btnTermFsMiniExpand.visibility = if (hudCollapsed) View.VISIBLE else View.GONE
        } else {
            llTermFsHud.visibility = View.GONE
            btnTermFsMiniExpand.visibility = View.GONE
        }
        applyQuickKeysUiState()
    }

    private fun applyQuickKeysUiState() {
        if (!::llTermQuickKeys.isInitialized) return
        llTermQuickKeys.visibility = if (quickKeysHidden) View.GONE else View.VISIBLE
        btnTermShowQuickKeys.visibility = if (quickKeysHidden) View.VISIBLE else View.GONE
    }

    private fun setupImeBridge() {
        termCanvasView.onImeCommitText = { committed ->
            for (ch in committed) {
                when (ch) {
                    '\n', '\r' -> sendBytesToHost(byteArrayOf('\r'.code.toByte()))
                    else -> sendCharWithStickyModifiers(ch)
                }
            }
        }
        termCanvasView.onImeBackspace = {
            sendBytesToHost(byteArrayOf(0x7F))
        }
        termCanvasView.onImeKeyEvent = { ev ->
            handleHardwareKeyEvent(ev)
        }
    }

    private fun showSoftKeyboard() {
        termCanvasView.requestFocus()
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(termCanvasView, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun sendBytesToHost(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        termCanvasView.scrollToBottom()
        if (usingPublicFallback) {
            if (publicShell.state.value == PublicShellState.CONNECTED) {
                publicShell.sendStdin(bytes)
            } else {
                showBanner("公共保底终端连接尚未就绪，正在重连...")
                startPublicFallbackShell()
            }
            return
        }
        if (conn.connectionState.value == ConnectionState.CONNECTED) {
            if (!shellOpened) {
                openShellWithCurrentGrid()
            }
            conn.terminalClient.sendStdin(bytes)
        } else {
            showBanner("终端连接已断开，请点击「重连」或「公共保底」")
        }
    }

    private fun sendStringToHost(s: String) {
        sendBytesToHost(s.toByteArray(Charsets.UTF_8))
    }

    private fun sendCharWithStickyModifiers(ch: Char) {
        var bytes: ByteArray? = null
        if (ctrlSticky) {
            val ctrlByte = mapCharToCtrlByte(ch)
            if (ctrlByte != null) {
                bytes = if (altSticky) byteArrayOf(0x1B, ctrlByte) else byteArrayOf(ctrlByte)
            }
        }
        if (bytes == null) {
            val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
            bytes = if (altSticky) byteArrayOf(0x1B) + utf8 else utf8
        }
        clearStickyModifiers()
        sendBytesToHost(bytes)
    }

    private fun mapCharToCtrlByte(ch: Char): Byte? {
        val up = ch.uppercaseChar()
        return when {
            up in 'A'..'Z' -> (up.code - 'A'.code + 1).toByte()
            ch == '[' -> 0x1B
            ch == '\\' -> 0x1C
            ch == ']' -> 0x1D
            ch == '^' || ch == '6' -> 0x1E
            ch == '_' || ch == '-' -> 0x1F
            ch == '@' || ch == ' ' -> 0x00
            else -> null
        }
    }

    private fun clearStickyModifiers() {
        if (ctrlSticky || altSticky) {
            ctrlSticky = false
            altSticky = false
            updateModifierVisuals()
        }
    }

    private fun updateModifierVisuals() {
        val activeBg = requireContext().getColor(R.color.xb_primary)
        val activeFg = requireContext().getColor(R.color.xb_on_primary)
        val normalFg = Color.parseColor("#E2E8F0")
        btnQuickCtrl?.let { b ->
            b.setBackgroundColor(if (ctrlSticky) activeBg else Color.TRANSPARENT)
            b.setTextColor(if (ctrlSticky) activeFg else normalFg)
        }
        btnQuickAlt?.let { b ->
            b.setBackgroundColor(if (altSticky) activeBg else Color.TRANSPARENT)
            b.setTextColor(if (altSticky) activeFg else normalFg)
        }
    }

    private fun setupQuickKeyBar() {
        llTermQuickKeyRow.removeAllViews()
        val items = listOf(
            "ESC" to { sendWithAlt(byteArrayOf(0x1B)) },
            "TAB" to {
                if (altSticky) {
                    clearStickyModifiers()
                    sendBytesToHost(byteArrayOf(0x1B, 0x09))
                } else {
                    sendBytesToHost(byteArrayOf(0x09))
                }
            },
            "CTRL" to {
                ctrlSticky = !ctrlSticky
                updateModifierVisuals()
            },
            "ALT" to {
                altSticky = !altSticky
                updateModifierVisuals()
            },
            "↑" to { sendStringToHost("\u001B[A") },
            "↓" to { sendStringToHost("\u001B[B") },
            "←" to { sendStringToHost("\u001B[D") },
            "→" to { sendStringToHost("\u001B[C") },
            "Home" to { sendStringToHost("\u001B[H") },
            "End" to { sendStringToHost("\u001B[F") },
            "PgUp" to { sendStringToHost("\u001B[5~") },
            "PgDn" to { sendStringToHost("\u001B[6~") },
            "|" to { sendStringToHost("|") },
            "/" to { sendStringToHost("/") },
            "\\" to { sendStringToHost("\\") },
            "~" to { sendStringToHost("~") },
            "-" to { sendStringToHost("-") },
            "Ctrl+C" to {
                clearStickyModifiers()
                sendBytesToHost(byteArrayOf(0x03))
            },
            "上翻" to { termCanvasView.scrollPage(true) },
            "下翻" to { termCanvasView.scrollPage(false) },
            "复制" to { showSelectableCopyDialog() },
            "粘贴" to { pasteClipboardToTerminal() },
            "键盘" to { showSoftKeyboard() }
        )

        val dp = resources.displayMetrics.density
        for ((label, action) in items) {
            val btn = Button(requireContext(), null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = label
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(Color.parseColor("#E2E8F0"))
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding((9 * dp).toInt(), (4 * dp).toInt(), (9 * dp).toInt(), (4 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (30 * dp).toInt()
                ).apply {
                    marginEnd = (2 * dp).toInt()
                }
                setOnClickListener { action() }
            }
            if (label == "CTRL") btnQuickCtrl = btn
            if (label == "ALT") btnQuickAlt = btn
            llTermQuickKeyRow.addView(btn)
        }
        updateModifierVisuals()
    }

    private fun sendWithAlt(bytes: ByteArray) {
        val payload = if (altSticky) byteArrayOf(0x1B) + bytes else bytes
        clearStickyModifiers()
        sendBytesToHost(payload)
    }

    fun handleGenericMotion(event: MotionEvent): Boolean {
        if (!isAdded || !::termCanvasView.isInitialized) return false
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            return termCanvasView.onGenericMotionEvent(event)
        }
        return false
    }

    fun handleHardwareKeyEvent(event: KeyEvent): Boolean {
        if (!isAdded) return false
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK ||
            code == KeyEvent.KEYCODE_VOLUME_UP ||
            code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return false
        }
        if (KeyEvent.isModifierKey(code)) {
            return false
        }
        if (event.action == KeyEvent.ACTION_UP) {
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false

        val ctrlDown = event.isCtrlPressed || ctrlSticky
        val altDown = event.isAltPressed || altSticky

        if (ctrlDown && !altDown && code == KeyEvent.KEYCODE_V) {
            clearStickyModifiers()
            pasteClipboardToTerminal()
            return true
        }
        if (ctrlDown && event.isShiftPressed && code == KeyEvent.KEYCODE_C) {
            clearStickyModifiers()
            showSelectableCopyDialog()
            return true
        }
        if (event.isShiftPressed && (code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_PAGE_DOWN)) {
            termCanvasView.scrollPage(up = (code == KeyEvent.KEYCODE_PAGE_UP))
            return true
        }

        val special: ByteArray? = when (code) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> byteArrayOf('\r'.code.toByte())
            KeyEvent.KEYCODE_DEL -> if (altDown) byteArrayOf(0x1B, 0x7F) else byteArrayOf(0x7F)
            KeyEvent.KEYCODE_FORWARD_DEL -> "\u001B[3~".toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_TAB -> if (event.isShiftPressed) "\u001B[Z".toByteArray(Charsets.UTF_8) else byteArrayOf(0x09)
            KeyEvent.KEYCODE_ESCAPE -> byteArrayOf(0x1B)
            KeyEvent.KEYCODE_DPAD_UP -> (if (ctrlDown) "\u001B[1;5A" else "\u001B[A").toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_DPAD_DOWN -> (if (ctrlDown) "\u001B[1;5B" else "\u001B[B").toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_DPAD_RIGHT -> (if (ctrlDown) "\u001B[1;5C" else "\u001B[C").toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_DPAD_LEFT -> (if (ctrlDown) "\u001B[1;5D" else "\u001B[D").toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_MOVE_HOME -> "\u001B[H".toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_MOVE_END -> "\u001B[F".toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_PAGE_UP -> "\u001B[5~".toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_PAGE_DOWN -> "\u001B[6~".toByteArray(Charsets.UTF_8)
            KeyEvent.KEYCODE_INSERT -> "\u001B[2~".toByteArray(Charsets.UTF_8)
            else -> null
        }
        if (special != null) {
            clearStickyModifiers()
            sendBytesToHost(special)
            return true
        }

        val uni = event.getUnicodeChar(event.metaState and KeyEvent.META_CTRL_MASK.inv())
        if (uni > 0) {
            val ch = uni.toChar()
            if (ctrlDown) {
                val cb = mapCharToCtrlByte(ch)
                if (cb != null) {
                    val out = if (altDown) byteArrayOf(0x1B, cb) else byteArrayOf(cb)
                    clearStickyModifiers()
                    sendBytesToHost(out)
                    return true
                }
            }
            val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
            val out = if (altDown) byteArrayOf(0x1B) + utf8 else utf8
            clearStickyModifiers()
            sendBytesToHost(out)
            return true
        }
        return false
    }

    private fun pasteClipboardToTerminal() {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(requireContext())?.toString().orEmpty()
        if (text.isNotEmpty()) {
            sendStringToHost(text.replace("\r\n", "\r").replace("\n", "\r"))
            Toast.makeText(requireContext(), "已粘贴 (${text.length} 字符)", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(requireContext(), "剪贴板为空", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyTextToClipboard(txt: String, label: String = "XiaobaoDesk-Term") {
        if (txt.isEmpty()) {
            Toast.makeText(requireContext(), "当前没有可复制的终端输出", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, txt))
        Toast.makeText(requireContext(), "已复制到剪贴板 (${txt.length} 字符)", Toast.LENGTH_SHORT).show()
    }

    private fun showSelectableCopyDialog() {
        val allText = termCanvasView.emulator.getPlainText(600).ifBlank { "(暂无终端输出)" }
        val dp = resources.displayMetrics.density
        val tv = TextView(requireContext()).apply {
            text = allText
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextIsSelectable(true)
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        val sv = ScrollView(requireContext()).apply {
            setBackgroundColor(Color.parseColor("#0B111C"))
            addView(tv)
            post { fullScroll(View.FOCUS_DOWN) }
        }
        AlertDialog.Builder(requireContext())
            .setTitle("长按或拖动自由选字复制")
            .setView(sv)
            .setPositiveButton("复制全部") { _, _ ->
                copyTextToClipboard(termCanvasView.emulator.getPlainText(600))
            }
            .setNeutralButton("复制当前屏") { _, _ ->
                copyTextToClipboard(termCanvasView.emulator.getVisibleText())
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showTerminalContextMenu() {
        val items = arrayOf("自由选字 / 复制历史输出", "直接复制当前屏", "粘贴剪贴板到终端", "清屏")
        AlertDialog.Builder(requireContext())
            .setTitle("终端操作")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSelectableCopyDialog()
                    1 -> copyTextToClipboard(termCanvasView.emulator.getVisibleText())
                    2 -> pasteClipboardToTerminal()
                    3 -> termCanvasView.clearScreen()
                }
            }
            .show()
    }

    private fun showBanner(msg: String) {
        if (!::tvNoticeBanner.isInitialized) return
        mainHandler.removeCallbacks(hideBannerRunnable)
        tvNoticeBanner.text = msg
        tvNoticeBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(hideBannerRunnable, 4500L)
    }

    override fun onDestroyView() {
        mainHandler.removeCallbacks(hideBannerRunnable)
        mainHandler.removeCallbacks(debouncedResizeRunnable)
        if (isFullscreen) {
            isFullscreen = false
            (activity as? MainActivity)?.setTerminalFullscreen(false)
        }
        super.onDestroyView()
    }
}
