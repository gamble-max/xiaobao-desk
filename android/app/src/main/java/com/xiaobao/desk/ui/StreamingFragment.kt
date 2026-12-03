package com.xiaobao.desk.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.xiaobao.desk.R
import com.xiaobao.desk.core.ConnectionPath
import com.xiaobao.desk.core.ConnectionState
import com.xiaobao.desk.core.HostDisplayState
import com.xiaobao.desk.core.TouchPointer
import com.xiaobao.desk.core.XbConnectionManager
import com.xiaobao.desk.core.normalizeResolutionTier
import com.xiaobao.desk.core.normalizeTouchMode
import com.xiaobao.desk.core.resolutionTierDimensions
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign

class StreamingFragment : Fragment(), SurfaceHolder.Callback, InputManager.InputDeviceListener {

    private lateinit var conn: XbConnectionManager
    private lateinit var settings: AppSettings
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var streamRoot: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var virtualCursorView: VirtualCursorView
    private lateinit var llVirtualMouseBar: LinearLayout
    private lateinit var etHiddenImeInput: EditText
    private lateinit var virtualKeyboardView: View
    private lateinit var tvStreamStats: TextView
    private lateinit var tvPeripheralStatus: TextView
    private lateinit var btnToggleInputMode: Button
    private lateinit var floatingControlPill: LinearLayout
    private lateinit var btnMiniExpandPill: Button

    private var currentVideoW = 1280
    private var currentVideoH = 720
    private var touchMode: String = "native_touch"
    private val isVirtualMouseMode: Boolean get() = touchMode == "trackpad"
    private var currentResolution: String = "720p"
    private var currentFps: Int = 30
    private var suppressQuickChipCallbacks = false
    private var suppressDisplayChipCallbacks = false
    private lateinit var cgQuickTouchMode: ChipGroup
    private lateinit var cgQuickResolution: ChipGroup
    private lateinit var cgQuickFps: ChipGroup
    private lateinit var chipQuickRes1080p: Chip
    private lateinit var chipQuickRes2k: Chip
    private lateinit var chipQuickFps90: Chip
    private lateinit var chipQuickFps144: Chip
    private lateinit var chipQuickFps200: Chip
    private lateinit var sliderQuickMouseSensitivity: Slider
    private lateinit var tvQuickMouseSensitivity: TextView
    private lateinit var tvHostDisplayCurrent: TextView
    private lateinit var btnMatchTabletAspect: Button
    private lateinit var btnRestoreHostDisplay: Button
    private lateinit var cgHostResolutions: ChipGroup
    private lateinit var cgHostDpiScales: ChipGroup
    private lateinit var btnOverlayUnlock: Button
    private lateinit var tvUnlockBanner: TextView
    private var privacyScreenOn = false
    private var isHostLocked = false
    private var btnLockHostNow: Button? = null
    private var smoothedRttMs = -1.0
    private var currentGatingTier = 0
    private var poorTierStreak = 0
    private var goodTierStreak = 0
    private var userExiting = false
    private var wasReconnecting = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var touchSlop = 14f
    private var cursorX = 0.5f
    private var cursorY = 0.5f
    private var relMouseRemX = 0f
    private var relMouseRemY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var downNormX = 0.5f
    private var downNormY = 0.5f
    private var movedBeyondSlop = false
    private var longPressFired = false
    private var multiTouchActive = false
    private var twoFingerMoved = false
    private var lastTwoFingerX = 0f
    private var lastTwoFingerY = 0f
    private var scrollOriginNormX = 0.5f
    private var scrollOriginNormY = 0.5f
    private var scrollRemX = 0f
    private var scrollRemY = 0f
    private var scrollVelX = 0f
    private var scrollVelY = 0f
    private var lastScrollMoveTimeMs = 0L
    private var flingVelX = 0f
    private var flingVelY = 0f
    private var flingWithCoords = false
    private var flingActive = false
    private var vMouseLeftHeld = false
    private var activeTouchPointerId = 0
    private var lastTapUpTimeMs = 0L
    private var lastTapNormX = 0.5f
    private var lastTapNormY = 0.5f
    private var lastTapScreenX = 0f
    private var lastTapScreenY = 0f
    private var unifiedNativeTouchActive = false
    private var longPressTextDragActive = false
    private var extMouseBtnMask = 0

    private val autoHidePillRunnable = Runnable {
        if (!isAdded || !settings.autoHideToolbar) return@Runnable
        if (::drawerLayout.isInitialized && drawerLayout.isDrawerOpen(GravityCompat.END)) {
            schedulePillAutoHide()
            return@Runnable
        }
        floatingControlPill.visibility = View.GONE
        btnMiniExpandPill.visibility = View.VISIBLE
    }

    private val hideUnlockBannerRunnable = Runnable {
        if (isAdded && ::tvUnlockBanner.isInitialized) {
            tvUnlockBanner.visibility = View.GONE
        }
    }

    private val scrollFlingRunnable = object : Runnable {
        override fun run() {
            if (!isAdded || !flingActive) return
            flingVelX *= 0.82f
            flingVelY *= 0.82f
            if (abs(flingVelX) < 2.0f && abs(flingVelY) < 2.0f) {
                flingActive = false
                flingVelX = 0f
                flingVelY = 0f
                return
            }
            val dx = flingVelX.roundToInt()
            val dy = flingVelY.roundToInt()
            if (dx != 0 || dy != 0) {
                if (flingWithCoords) {
                    conn.sendMouseWheel(dx, dy, scrollOriginNormX, scrollOriginNormY)
                } else {
                    conn.sendMouseWheel(dx, dy)
                }
            }
            mainHandler.postDelayed(this, 16L)
        }
    }

    private fun stopScrollInertia() {
        flingActive = false
        flingVelX = 0f
        flingVelY = 0f
        mainHandler.removeCallbacks(scrollFlingRunnable)
    }

    private val longPressRunnable = Runnable {
        if (!multiTouchActive && !movedBeyondSlop) {
            longPressFired = true
            longPressTextDragActive = false
            surfaceView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    private var inputManager: InputManager? = null
    private var hasExternalKeyboard = false
    private var hasExternalMouse = false
    private var hasExternalGamepad = false

    private var clipboardManager: ClipboardManager? = null
    private var lastClipText: String = ""
    private var resettingImeText = false
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!::settings.isInitialized || !settings.clipboardSync) return@OnPrimaryClipChangedListener
        val text = readLocalClipboard()
        if (text.isNotEmpty() && text != lastClipText && text.length <= 32768) {
            lastClipText = text
            conn.sendClipboard(text)
        }
    }

    private var gamepadButtons = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.activity_streaming, container, false)

    @SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val main = requireActivity() as MainActivity
        main.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        conn = main.connectionManager
        settings = AppSettingsStore(requireContext()).load()
        privacyScreenOn = settings.privacyScreenOnStream
        touchSlop = ViewConfiguration.get(requireContext()).scaledTouchSlop.toFloat().coerceAtLeast(10f)

        drawerLayout = view.findViewById(R.id.drawerLayout)
        drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)
        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED)
                updatePointerCaptureState()
            }

            override fun onDrawerClosed(drawerView: View) {
                drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)
                updatePointerCaptureState()
            }
        })
        streamRoot = view.findViewById(R.id.streamRoot)
        surfaceView = view.findViewById(R.id.streamSurfaceView)
        virtualCursorView = view.findViewById(R.id.virtualCursorView)
        llVirtualMouseBar = view.findViewById(R.id.llVirtualMouseBar)
        etHiddenImeInput = view.findViewById(R.id.etHiddenImeInput)
        virtualKeyboardView = view.findViewById(R.id.virtualKeyboardInclude)
        tvStreamStats = view.findViewById(R.id.tvStreamStats)
        tvPeripheralStatus = view.findViewById(R.id.tvPeripheralStatus)
        btnToggleInputMode = view.findViewById(R.id.btnToggleInputMode)
        floatingControlPill = view.findViewById(R.id.floatingControlPill)
        btnMiniExpandPill = view.findViewById(R.id.btnMiniExpandPill)
        btnOverlayUnlock = view.findViewById(R.id.btnOverlayUnlock)
        tvUnlockBanner = view.findViewById(R.id.tvUnlockBanner)
        btnOverlayUnlock.setOnClickListener {
            triggerUnlockFromUi(closeDrawer = false)
        }
        btnOverlayUnlock.setOnLongClickListener {
            showUnlockPasswordDialog(sendImmediately = false)
            true
        }

        touchMode = normalizeTouchMode(settings.defaultTouchMode)
        currentResolution = resolutionTierFromDimensions(main.activeConfig.width, main.activeConfig.height, settings.defaultResolution)
        currentFps = main.activeConfig.fps.coerceIn(30, 200)
        applyTouchModeUi()

        streamRoot.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateSurfaceAspectRatio()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            conn.videoDecoder.videoSizeFlow.collectLatest { (vw, vh) ->
                if (vw > 0 && vh > 0) {
                    currentVideoW = vw
                    currentVideoH = vh
                    updateSurfaceAspectRatio()
                }
            }
        }

        surfaceView.isFocusable = true
        surfaceView.isFocusableInTouchMode = true
        surfaceView.holder.addCallback(this)
        surfaceView.setOnTouchListener { _, event -> handleSurfaceTouch(event) }
        surfaceView.setOnHoverListener { _, event ->
            if (settings.autoConnectPeripherals &&
                (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE ||
                    event.isFromSource(InputDevice.SOURCE_MOUSE))
            ) {
                if (!hasExternalMouse) {
                    hasExternalMouse = true
                }
                updatePointerCaptureState()
                true
            } else {
                false
            }
        }
        surfaceView.setOnCapturedPointerListener { _, event -> handleCapturedPointer(event) }
        surfaceView.post { updatePointerCaptureState() }

        setupHiddenImeInput()
        setupVirtualMouseBar(view)

        VirtualKeyboardController(
            root = virtualKeyboardView,
            targetSurface = etHiddenImeInput,
            onShowIme = { showSoftIme() }
        ) { vk, scan, down, ext ->
            conn.sendKey(vk, scan, down, ext)
        }

        btnToggleInputMode.setOnClickListener {
            val nextMode = if (touchMode == "trackpad") "native_touch" else "trackpad"
            setTouchMode(nextMode)
            schedulePillAutoHide()
        }

        view.findViewById<ImageButton>(R.id.btnToggleKeyboard).setOnClickListener {
            val show = virtualKeyboardView.visibility != View.VISIBLE
            virtualKeyboardView.visibility = if (show) View.VISIBLE else View.GONE
            if (show && settings.autoShowIme && !hasExternalKeyboard) {
                showSoftIme()
            }
            schedulePillAutoHide()
        }

        view.findViewById<ImageButton>(R.id.btnOpenQuickDrawer).setOnClickListener {
            drawerLayout.openDrawer(GravityCompat.END)
            schedulePillAutoHide()
        }

        view.findViewById<Button>(R.id.btnCollapsePill).setOnClickListener {
            mainHandler.removeCallbacks(autoHidePillRunnable)
            floatingControlPill.visibility = View.GONE
            btnMiniExpandPill.visibility = View.VISIBLE
        }

        btnMiniExpandPill.setOnClickListener {
            expandFloatingPill()
        }

        schedulePillAutoHide()
        setupQuickDrawer(view)
        setupPeripheralsAndClipboard()
        observeStatsAndEvents()
    }

    private fun schedulePillAutoHide() {
        mainHandler.removeCallbacks(autoHidePillRunnable)
        if (::settings.isInitialized && settings.autoHideToolbar && floatingControlPill.visibility == View.VISIBLE) {
            mainHandler.postDelayed(autoHidePillRunnable, 8000L)
        }
    }

    private fun expandFloatingPill() {
        btnMiniExpandPill.visibility = View.GONE
        floatingControlPill.visibility = View.VISIBLE
        schedulePillAutoHide()
    }

    private fun resolutionTierFromDimensions(w: Int, h: Int, fallback: String): String = when {
        w <= 0 || h <= 0 -> normalizeResolutionTier(fallback)
        h <= 540 -> "480p"
        h <= 800 -> "720p"
        h <= 1200 -> "1080p"
        else -> "2k"
    }

    private fun setTouchMode(mode: String) {
        val normalized = normalizeTouchMode(mode)
        if (touchMode == normalized) return
        touchMode = normalized
        settings = settings.copy(
            defaultTouchMode = normalized,
            defaultVirtualMouse = normalized == "trackpad"
        )
        AppSettingsStore(requireContext()).save(settings)
        applyTouchModeUi()
        syncClientCursorMode()
        if (::cgQuickTouchMode.isInitialized) {
            suppressQuickChipCallbacks = true
            cgQuickTouchMode.check(
                if (normalized == "trackpad") R.id.chipQuickModeTrackpad else R.id.chipQuickModeNativeTouch
            )
            suppressQuickChipCallbacks = false
        }
    }

    private fun sendRelativeMouseDelta(rawDx: Float, rawDy: Float) {
        relMouseRemX += rawDx
        relMouseRemY += rawDy
        val dx = relMouseRemX.toInt()
        val dy = relMouseRemY.toInt()
        relMouseRemX -= dx
        relMouseRemY -= dy
        if (dx != 0 || dy != 0) {
            conn.sendMouseRel(dx, dy)
        }
    }

    private fun clickAtCurrentCursor(button: String) {
        conn.sendMouseButton(button, true)
        mainHandler.postDelayed({
            if (::conn.isInitialized) conn.sendMouseButton(button, false)
        }, 16L)
    }

    private fun syncClientCursorMode() {
        if (!::conn.isInitialized || !::settings.isInitialized) return
        conn.sendClientCursorMode(false)
    }

    private fun applyTouchModeUi() {
        btnToggleInputMode.text = if (touchMode == "trackpad") "精准鼠标" else "触控模式"
        virtualCursorView.visibility = View.GONE
        llVirtualMouseBar.visibility = if (isVirtualMouseMode) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupVirtualMouseBar(root: View) {
        val btnLeft = root.findViewById<Button>(R.id.btnVMouseLeft)
        btnLeft.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    vMouseLeftHeld = true
                    conn.sendMouseButton("left", true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    vMouseLeftHeld = false
                    conn.sendMouseButton("left", false)
                    true
                }
                else -> false
            }
        }
        root.findViewById<Button>(R.id.btnVMouseWheelUp).setOnClickListener {
            conn.sendMouseWheel(0, 120)
        }
        root.findViewById<Button>(R.id.btnVMouseWheelDown).setOnClickListener {
            conn.sendMouseWheel(0, -120)
        }
        root.findViewById<Button>(R.id.btnVMouseRight).setOnClickListener {
            clickAtCurrentCursor("right")
        }
    }

    private fun setupHiddenImeInput() {
        resettingImeText = true
        etHiddenImeInput.setText(" ")
        etHiddenImeInput.setSelection(1)
        resettingImeText = false

        etHiddenImeInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (resettingImeText) return
                val str = s?.toString() ?: ""
                if (str.isEmpty()) {
                    conn.sendKey(0x08, 0x0E, true, false)
                    conn.sendKey(0x08, 0x0E, false, false)
                } else {
                    val committed = if (str.startsWith(" ")) str.substring(1) else str
                    if (committed.isNotEmpty()) {
                        conn.sendText(committed)
                    }
                }
                resettingImeText = true
                etHiddenImeInput.setText(" ")
                etHiddenImeInput.setSelection(1)
                resettingImeText = false
            }
        })

        etHiddenImeInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_GO) {
                conn.sendKey(0x0D, 0x1C, true, false)
                conn.sendKey(0x0D, 0x1C, false, false)
                true
            } else false
        }
    }

    private fun showSoftIme() {
        etHiddenImeInput.requestFocus()
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(etHiddenImeInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun setupPeripheralsAndClipboard() {
        inputManager = requireContext().getSystemService(Context.INPUT_SERVICE) as? InputManager
        inputManager?.registerInputDeviceListener(this, mainHandler)
        scanExternalPeripherals(showToast = true)

        clipboardManager = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipListener)
        if (settings.clipboardSync) {
            val initial = readLocalClipboard()
            if (initial.isNotEmpty() && initial.length <= 32768) {
                lastClipText = initial
                conn.sendClipboard(initial)
            }
        }
    }

    private fun readLocalClipboard(): String {
        val cm = clipboardManager ?: return ""
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        return clip.getItemAt(0).coerceToText(requireContext())?.toString().orEmpty()
    }

    private fun scanExternalPeripherals(showToast: Boolean) {
        if (!settings.autoConnectPeripherals) {
            if (::tvPeripheralStatus.isInitialized) {
                tvPeripheralStatus.text = "外设直通：已在设置中关闭"
            }
            return
        }
        val im = inputManager ?: return
        var kb = false
        var mouse = false
        var pad = false
        for (id in im.inputDeviceIds) {
            val dev = im.getInputDevice(id) ?: continue
            if (dev.isVirtual) continue
            val src = dev.sources
            val isMouseLike = (src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                (src and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE ||
                (src and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
            if (isMouseLike) {
                mouse = true
            }
            val isExt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) dev.isExternal else true
            if (!isExt) continue
            if ((src and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
            ) {
                kb = true
            }
            if ((src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            ) {
                pad = true
            }
        }
        hasExternalKeyboard = kb
        val mouseChanged = hasExternalMouse != mouse
        hasExternalMouse = mouse
        hasExternalGamepad = pad
        if (mouseChanged) {
            applyTouchModeUi()
            syncClientCursorMode()
        }
        val list = mutableListOf<String>()
        if (kb) list.add("外接键盘")
        if (mouse) list.add("外接鼠标")
        if (pad) list.add("手柄")
        if (::tvPeripheralStatus.isInitialized) {
            tvPeripheralStatus.text = if (list.isEmpty()) {
                "外设直通：未检测到外接键鼠/手柄"
            } else {
                "外设直通已接入：${list.joinToString(" / ")}"
            }
        }
        if (showToast && list.isNotEmpty()) {
            Toast.makeText(requireContext(), "已自动接入${list.joinToString(" / ")}", Toast.LENGTH_SHORT).show()
        }
        if (::surfaceView.isInitialized) {
            updatePointerCaptureState()
        }
    }

    fun onHostWindowFocusChanged(hasFocus: Boolean) {
        if (!isAdded || !::surfaceView.isInitialized) return
        if (hasFocus) {
            updatePointerCaptureState()
        } else if (surfaceView.hasPointerCapture()) {
            surfaceView.releasePointerCapture()
        }
    }

    private fun updatePointerCaptureState() {
        if (!isAdded || !::surfaceView.isInitialized || !::drawerLayout.isInitialized) return
        val shouldCapture = hasExternalMouse &&
            settings.autoConnectPeripherals &&
            !drawerLayout.isDrawerOpen(GravityCompat.END) &&
            (activity?.hasWindowFocus() == true)
        if (shouldCapture) {
            if (!surfaceView.hasFocus()) {
                surfaceView.requestFocus()
            }
            if (!surfaceView.hasPointerCapture()) {
                surfaceView.requestPointerCapture()
            }
        } else if (surfaceView.hasPointerCapture()) {
            relMouseRemX = 0f
            relMouseRemY = 0f
            surfaceView.releasePointerCapture()
        }
    }

    private fun handleCapturedPointer(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE -> {
                if (event.x != 0f || event.y != 0f) {
                    val sens = settings.mouseSensitivity.coerceIn(0.5f, 3.0f)
                    sendRelativeMouseDelta(event.x * sens, event.y * sens)
                }
                syncExternalMouseButtons(event.buttonState)
            }
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                syncExternalMouseButtons(event.buttonState)
            }
            MotionEvent.ACTION_SCROLL -> {
                val v = (event.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120f).roundToInt()
                val h = (event.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120f).roundToInt()
                if (h != 0 || v != 0) {
                    conn.sendMouseWheel(h, v)
                }
            }
        }
        return true
    }

    override fun onInputDeviceAdded(deviceId: Int) {
        if (isAdded) scanExternalPeripherals(showToast = true)
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        if (isAdded) scanExternalPeripherals(showToast = false)
    }

    override fun onInputDeviceChanged(deviceId: Int) {
        if (isAdded) scanExternalPeripherals(showToast = false)
    }

    private fun setupQuickDrawer(root: View) {
        val main = requireActivity() as MainActivity
        val switchViewOnly = root.findViewById<MaterialSwitch>(R.id.switchViewOnly)
        val switchStreamAudio = root.findViewById<MaterialSwitch>(R.id.switchStreamAudio)
        cgQuickTouchMode = root.findViewById(R.id.cgQuickTouchMode)
        cgQuickResolution = root.findViewById(R.id.cgQuickResolution)
        cgQuickFps = root.findViewById(R.id.cgQuickFps)
        chipQuickRes1080p = root.findViewById(R.id.chipQuickRes1080p)
        chipQuickRes2k = root.findViewById(R.id.chipQuickRes2k)
        chipQuickFps90 = root.findViewById(R.id.chipQuickFps90)
        chipQuickFps144 = root.findViewById(R.id.chipQuickFps144)
        chipQuickFps200 = root.findViewById(R.id.chipQuickFps200)
        sliderQuickMouseSensitivity = root.findViewById(R.id.sliderQuickMouseSensitivity)
        tvQuickMouseSensitivity = root.findViewById(R.id.tvQuickMouseSensitivity)
        tvHostDisplayCurrent = root.findViewById(R.id.tvHostDisplayCurrent)
        btnMatchTabletAspect = root.findViewById(R.id.btnMatchTabletAspect)
        btnRestoreHostDisplay = root.findViewById(R.id.btnRestoreHostDisplay)
        cgHostResolutions = root.findViewById(R.id.cgHostResolutions)
        cgHostDpiScales = root.findViewById(R.id.cgHostDpiScales)

        val snappedSens = ((settings.mouseSensitivity.coerceIn(0.5f, 3.0f) * 10f).toInt() / 10f)
        sliderQuickMouseSensitivity.value = snappedSens
        tvQuickMouseSensitivity.text = String.format(java.util.Locale.US, "%.1fx", snappedSens)
        sliderQuickMouseSensitivity.addOnChangeListener { _, v, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val clean = v.coerceIn(0.5f, 3.0f)
            tvQuickMouseSensitivity.text = String.format(java.util.Locale.US, "%.1fx", clean)
            settings = settings.copy(mouseSensitivity = clean)
            AppSettingsStore(requireContext()).save(settings)
        }

        btnMatchTabletAspect.setOnClickListener {
            val (tw, th) = getNativeDisplayMode()
            val aspect = tw.toDouble() / th.coerceAtLeast(1).toDouble()
            conn.setHostDisplay(matchAspect = true, aspect = aspect)
            Toast.makeText(requireContext(), "正在匹配平板屏幕比例...", Toast.LENGTH_SHORT).show()
        }
        btnRestoreHostDisplay.setOnClickListener {
            conn.restoreHostDisplay()
            Toast.makeText(requireContext(), "正在还原电脑原始分辨率与缩放...", Toast.LENGTH_SHORT).show()
        }

        suppressQuickChipCallbacks = true
        cgQuickTouchMode.check(
            if (touchMode == "trackpad") R.id.chipQuickModeTrackpad else R.id.chipQuickModeNativeTouch
        )
        checkQuickResolutionChip(currentResolution)
        checkQuickFpsChip(currentFps)
        suppressQuickChipCallbacks = false

        cgQuickTouchMode.setOnCheckedStateChangeListener { _, _ ->
            if (suppressQuickChipCallbacks) return@setOnCheckedStateChangeListener
            val mode = if (cgQuickTouchMode.checkedChipId == R.id.chipQuickModeTrackpad) {
                "trackpad"
            } else {
                "native_touch"
            }
            setTouchMode(mode)
        }

        cgQuickResolution.setOnCheckedStateChangeListener { _, _ ->
            if (suppressQuickChipCallbacks) return@setOnCheckedStateChangeListener
            val res = when (cgQuickResolution.checkedChipId) {
                R.id.chipQuickRes480p -> "480p"
                R.id.chipQuickRes720p -> "720p"
                R.id.chipQuickRes2k -> "2k"
                else -> "1080p"
            }
            applyResolutionAndFps(res, currentFps, sendToHost = true)
        }

        cgQuickFps.setOnCheckedStateChangeListener { _, _ ->
            if (suppressQuickChipCallbacks) return@setOnCheckedStateChangeListener
            val fps = when (cgQuickFps.checkedChipId) {
                R.id.chipQuickFps30 -> 30
                R.id.chipQuickFps90 -> 90
                R.id.chipQuickFps144 -> 144
                R.id.chipQuickFps200 -> 200
                else -> 60
            }
            applyResolutionAndFps(currentResolution, fps, sendToHost = true)
        }

        switchStreamAudio.isChecked = settings.playStreamAudio
        conn.audioPlayer.muted = !settings.playStreamAudio
        conn.setViewOnly(false)
        conn.sendPreserveCursor(false)
        conn.setMuteHost(settings.muteHostOnStream)

        switchViewOnly.setOnCheckedChangeListener { _, checked -> conn.setViewOnly(checked) }
        switchStreamAudio.setOnCheckedChangeListener { _, checked ->
            conn.audioPlayer.muted = !checked
            settings = settings.copy(playStreamAudio = checked)
            AppSettingsStore(requireContext()).save(settings)
        }

        root.findViewById<Button>(R.id.btnShowDesktop).setOnClickListener {
            conn.sendHostAction("show_desktop")
            drawerLayout.closeDrawer(GravityCompat.END)
        }
        root.findViewById<Button>(R.id.btnSwitchMonitor).setOnClickListener {
            conn.sendHostAction("switch_monitor")
            drawerLayout.closeDrawer(GravityCompat.END)
        }
        val lockBtn = root.findViewById<Button>(R.id.btnLockHostNow)
        btnLockHostNow = lockBtn
        updateLockStateUi(isHostLocked)
        lockBtn.setOnClickListener {
            if (!isHostLocked) {
                conn.sendHostAction("lock")
                updateLockStateUi(true)
                Toast.makeText(requireContext(), "已锁屏，可点击一键解锁", Toast.LENGTH_SHORT).show()
            } else {
                triggerUnlockFromUi(closeDrawer = true)
            }
        }
        lockBtn.setOnLongClickListener {
            showUnlockPasswordDialog(sendImmediately = false)
            true
        }
        val btnPrivacyScreen = root.findViewById<Button>(R.id.btnPrivacyScreen)
        btnPrivacyScreen.text = if (privacyScreenOn) "关闭黑屏" else "隐私黑屏"
        btnPrivacyScreen.setOnClickListener {
            privacyScreenOn = !privacyScreenOn
            conn.sendPrivacyScreen(privacyScreenOn)
            btnPrivacyScreen.text = if (privacyScreenOn) "关闭黑屏" else "隐私黑屏"
        }
        root.findViewById<Button>(R.id.btnSwitchToTerminal).setOnClickListener {
            userExiting = true
            drawerLayout.closeDrawer(GravityCompat.END)
            if (privacyScreenOn) {
                privacyScreenOn = false
                conn.sendPrivacyScreen(false)
            }
            conn.setMuteHost(false)
            conn.sendStreamEnable(false)
            main.openTerminalTab()
        }
        root.findViewById<Button>(R.id.btnExitStream).setOnClickListener {
            userExiting = true
            drawerLayout.closeDrawer(GravityCompat.END)
            if (privacyScreenOn) {
                privacyScreenOn = false
                conn.sendPrivacyScreen(false)
            }
            if (settings.autoLockOnDisconnect) {
                conn.sendHostAction("lock")
            }
            conn.setMuteHost(false)
            conn.sendStreamEnable(false)
            main.exitStreaming()
        }
    }

    private fun updateSurfaceAspectRatio() {
        val rootW = streamRoot.width
        val rootH = streamRoot.height
        if (rootW <= 0 || rootH <= 0 || currentVideoW <= 0 || currentVideoH <= 0) return

        val videoAspect = currentVideoW.toFloat() / currentVideoH.toFloat()
        val rootAspect = rootW.toFloat() / rootH.toFloat()
        val targetW: Int
        val targetH: Int
        if (rootAspect > videoAspect) {
            targetH = rootH
            targetW = (rootH * videoAspect).roundToInt().coerceAtLeast(1)
        } else {
            targetW = rootW
            targetH = (rootW / videoAspect).roundToInt().coerceAtLeast(1)
        }

        val lp = surfaceView.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != targetW || lp.height != targetH || lp.gravity != Gravity.CENTER) {
            surfaceView.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
            virtualCursorView.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        }
    }

    private fun getNativeDisplayMode(): Pair<Int, Int> {
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        return maxOf(w, h) to minOf(w, h)
    }

    private fun checkQuickResolutionChip(res: String) {
        when (normalizeResolutionTier(res)) {
            "480p" -> cgQuickResolution.check(R.id.chipQuickRes480p)
            "720p" -> cgQuickResolution.check(R.id.chipQuickRes720p)
            "2k" -> cgQuickResolution.check(R.id.chipQuickRes2k)
            else -> cgQuickResolution.check(R.id.chipQuickRes1080p)
        }
    }

    private fun checkQuickFpsChip(fps: Int) {
        when {
            fps <= 30 -> cgQuickFps.check(R.id.chipQuickFps30)
            fps <= 60 -> cgQuickFps.check(R.id.chipQuickFps60)
            fps <= 90 -> cgQuickFps.check(R.id.chipQuickFps90)
            fps <= 144 -> cgQuickFps.check(R.id.chipQuickFps144)
            else -> cgQuickFps.check(R.id.chipQuickFps200)
        }
    }

    private fun applyResolutionAndFps(res: String, fps: Int, sendToHost: Boolean, persistDefaults: Boolean = true) {
        val normRes = normalizeResolutionTier(res)
        val clampedFps = fps.coerceIn(30, 200)
        currentResolution = normRes
        currentFps = clampedFps

        val (w, h) = resolutionTierDimensions(normRes)
        val main = activity as? MainActivity
        if (main != null) {
            val updatedCfg = main.activeConfig.copy(width = w, height = h, fps = clampedFps)
            main.updateActiveConfig(updatedCfg)
            if (sendToHost) {
                conn.setEncoder(w, h, clampedFps, updatedCfg.bitrateKbps, updatedCfg.codec)
                conn.requestKeyframe()
            }
            if (persistDefaults) {
                val pid = main.activeProfileId
                if (!pid.isNullOrBlank()) {
                    val pStore = ConnectionProfileStore(requireContext())
                    val existing = pStore.loadAll().firstOrNull { it.id == pid }
                    if (existing != null) {
                        pStore.upsert(existing.copy(resolution = normRes, fps = clampedFps))
                    }
                }
            }
        }
        if (persistDefaults) {
            settings = settings.copy(defaultResolution = normRes, defaultFps = clampedFps)
            AppSettingsStore(requireContext()).save(settings)
        }
    }

    private fun updateLockStateUi(locked: Boolean) {
        isHostLocked = locked
        btnLockHostNow?.text = if (locked) "一键解锁" else "锁屏电脑"
        if (::btnOverlayUnlock.isInitialized) {
            btnOverlayUnlock.visibility = if (locked) View.VISIBLE else View.GONE
        }
    }

    private fun showUnlockHintBanner(
        msg: String = "正在尝试解锁，长按解锁按钮可修改密码",
        durationMs: Long = 3800L
    ) {
        if (!::tvUnlockBanner.isInitialized) return
        mainHandler.removeCallbacks(hideUnlockBannerRunnable)
        tvUnlockBanner.text = msg
        tvUnlockBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(hideUnlockBannerRunnable, durationMs)
    }

    private fun triggerUnlockFromUi(closeDrawer: Boolean) {
        if (settings.unlockConfigured || settings.unlockPassword.isNotEmpty()) {
            conn.sendUnlockHost(settings.unlockPassword)
            if (closeDrawer && ::drawerLayout.isInitialized) {
                drawerLayout.closeDrawer(GravityCompat.END)
            }
            showUnlockHintBanner()
        } else {
            showUnlockPasswordDialog(sendImmediately = true)
        }
    }

    private fun renderHostDisplayState(st: HostDisplayState) {
        if (!::cgHostResolutions.isInitialized || !::cgHostDpiScales.isInitialized) return
        val statusSuffix = if (st.modified) "（已调整，断开还原）" else ""
        tvHostDisplayCurrent.text = if (st.width > 0 && st.height > 0) {
            "当前电脑：${st.width}×${st.height} @${st.hz}Hz · ${st.scale}%$statusSuffix"
        } else {
            "电脑屏幕：读取中..."
        }
        btnRestoreHostDisplay.isEnabled = st.modified
        btnRestoreHostDisplay.alpha = if (st.modified) 1f else 0.45f

        suppressDisplayChipCallbacks = true
        cgHostResolutions.removeAllViews()
        for (m in st.modes) {
            val chip = Chip(
                requireContext(),
                null,
                com.google.android.material.R.attr.chipStyle
            ).apply {
                text = "${m.width}×${m.height}"
                textSize = 11f
                isCheckable = true
                isChecked = (m.width == st.width && m.height == st.height)
                setEnsureMinTouchTargetSize(false)
                setOnClickListener {
                    if (suppressDisplayChipCallbacks) return@setOnClickListener
                    conn.setHostDisplay(width = m.width, height = m.height)
                }
            }
            cgHostResolutions.addView(chip)
        }

        cgHostDpiScales.removeAllViews()
        for (sc in st.scales) {
            val chip = Chip(
                requireContext(),
                null,
                com.google.android.material.R.attr.chipStyle
            ).apply {
                text = "${sc}%"
                textSize = 11f
                isCheckable = true
                isChecked = (sc == st.scale)
                setEnsureMinTouchTargetSize(false)
                setOnClickListener {
                    if (suppressDisplayChipCallbacks) return@setOnClickListener
                    conn.setHostDisplay(scale = sc)
                }
            }
            cgHostDpiScales.addView(chip)
        }
        suppressDisplayChipCallbacks = false
    }

    private fun setChipAllowed(chip: Chip, allowed: Boolean) {
        chip.isEnabled = allowed
        chip.alpha = if (allowed) 1f else 0.38f
    }

    private fun updateNetworkGating(path: ConnectionPath, rttMs: Long) {
        if (!::cgQuickResolution.isInitialized || !::cgQuickFps.isInitialized) return
        val isRelay = path == ConnectionPath.RELAY_HUB
        val effectiveRtt = if (rttMs <= 0L) 10L else rttMs

        var tierSteppedWorse = false
        if (isRelay) {
            currentGatingTier = if (effectiveRtt <= 85L) 2 else 3
            poorTierStreak = 0
            goodTierStreak = 0
        } else {
            smoothedRttMs = if (smoothedRttMs < 0.0) {
                effectiveRtt.toDouble()
            } else {
                smoothedRttMs * 0.78 + effectiveRtt.toDouble() * 0.22
            }
            val avg = smoothedRttMs
            val targetTier = when {
                avg > 95.0 -> 3
                avg > 52.0 -> 2
                avg > 26.0 -> 1
                avg <= 18.0 -> 0
                avg <= 40.0 -> minOf(currentGatingTier, 1)
                avg <= 78.0 -> minOf(currentGatingTier, 2)
                else -> currentGatingTier
            }
            if (targetTier > currentGatingTier) {
                poorTierStreak++
                goodTierStreak = 0
                if (poorTierStreak >= 6) {
                    currentGatingTier = minOf(3, currentGatingTier + 1)
                    poorTierStreak = 0
                    tierSteppedWorse = true
                }
            } else if (targetTier < currentGatingTier) {
                goodTierStreak++
                poorTierStreak = 0
                if (goodTierStreak >= 2) {
                    currentGatingTier = maxOf(0, currentGatingTier - 1)
                    goodTierStreak = 0
                }
            } else {
                poorTierStreak = 0
                goodTierStreak = 0
            }
        }

        val allow2k = !isRelay && currentGatingTier <= 1
        val allow1080p = currentGatingTier <= 2
        val allow90 = !isRelay && currentGatingTier <= 2
        val allow144 = !isRelay && currentGatingTier <= 1
        val allow200 = !isRelay && currentGatingTier == 0

        setChipAllowed(chipQuickRes2k, allow2k)
        setChipAllowed(chipQuickRes1080p, allow1080p)
        setChipAllowed(chipQuickFps90, allow90)
        setChipAllowed(chipQuickFps144, allow144)
        setChipAllowed(chipQuickFps200, allow200)

        if (isRelay || tierSteppedWorse) {
            var targetRes = currentResolution
            if (targetRes == "2k" && !allow2k) {
                targetRes = if (allow1080p) "1080p" else "720p"
            } else if (targetRes == "1080p" && !allow1080p) {
                targetRes = "720p"
            }

            var targetFps = currentFps
            if (targetFps > 144 && !allow200) targetFps = 144
            if (targetFps > 90 && !allow144) targetFps = 90
            if (targetFps > 60 && !allow90) targetFps = 60

            if (targetRes != currentResolution || targetFps != currentFps) {
                suppressQuickChipCallbacks = true
                checkQuickResolutionChip(targetRes)
                checkQuickFpsChip(targetFps)
                suppressQuickChipCallbacks = false
                applyResolutionAndFps(targetRes, targetFps, sendToHost = true, persistDefaults = false)
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val main = requireActivity() as MainActivity
        val cfg = main.activeConfig
        val (nativeW, nativeH) = getNativeDisplayMode()
        conn.videoDecoder.attachSurface(holder.surface, nativeW, nativeH)
        conn.sendStreamEnable(true)
        if (privacyScreenOn) {
            conn.sendPrivacyScreen(true)
        }
        conn.setViewOnly(false)
        conn.sendPreserveCursor(false)
        conn.setAutoLockOnDisconnect(settings.autoLockOnDisconnect)
        syncClientCursorMode()
        conn.setEncoder(cfg.width, cfg.height, cfg.fps, cfg.bitrateKbps, cfg.codec)
        conn.requestKeyframe()
        conn.queryHostDisplay()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        conn.videoDecoder.attachSurface(holder.surface, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        conn.videoDecoder.detachSurface()
    }

    private fun syncExternalMouseButtons(newMask: Int) {
        val changed = extMouseBtnMask xor newMask
        if ((changed and MotionEvent.BUTTON_PRIMARY) != 0) {
            conn.sendMouseButton("left", (newMask and MotionEvent.BUTTON_PRIMARY) != 0)
        }
        if ((changed and MotionEvent.BUTTON_SECONDARY) != 0) {
            conn.sendMouseButton("right", (newMask and MotionEvent.BUTTON_SECONDARY) != 0)
        }
        if ((changed and MotionEvent.BUTTON_TERTIARY) != 0) {
            conn.sendMouseButton("middle", (newMask and MotionEvent.BUTTON_TERTIARY) != 0)
        }
        extMouseBtnMask = newMask
    }

    private fun handleSurfaceTouch(event: MotionEvent): Boolean {
        val w = surfaceView.width.toFloat().coerceAtLeast(1f)
        val h = surfaceView.height.toFloat().coerceAtLeast(1f)
        val nx = (event.x / w).coerceIn(0f, 1f)
        val ny = (event.y / h).coerceIn(0f, 1f)

        // External Bluetooth/USB Mouse direct passthrough
        if (settings.autoConnectPeripherals && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
            if (!hasExternalMouse) {
                hasExternalMouse = true
                applyTouchModeUi()
                syncClientCursorMode()
            }
            updatePointerCaptureState()
            cursorX = nx
            cursorY = ny
            conn.sendMouseMove(nx, ny)
            syncExternalMouseButtons(event.buttonState)
            return true
        }

        // Stylus passthrough
        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
            conn.sendMouseMove(nx, ny)
            val isSecondary = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> conn.sendMouseButton(if (isSecondary) "right" else "left", true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    conn.sendMouseButton("left", false)
                    conn.sendMouseButton("right", false)
                }
            }
            return true
        }

        if (touchMode == "trackpad") {
            return handleVirtualMouseTouch(event, w, h, nx, ny)
        }
        return handleUnifiedTouch(event, w, h, nx, ny)
    }

    private fun resetTwoFingerScroll(avgX: Float, avgY: Float, w: Float, h: Float) {
        stopScrollInertia()
        lastTwoFingerX = avgX
        lastTwoFingerY = avgY
        scrollOriginNormX = (avgX / w).coerceIn(0f, 1f)
        scrollOriginNormY = (avgY / h).coerceIn(0f, 1f)
        scrollRemX = 0f
        scrollRemY = 0f
        scrollVelX = 0f
        scrollVelY = 0f
        lastScrollMoveTimeMs = SystemClock.uptimeMillis()
    }

    private fun handleTwoFingerScrollMove(avgX: Float, avgY: Float, sendWithOrigin: Boolean) {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val dxPx = avgX - lastTwoFingerX
        val dyPx = avgY - lastTwoFingerY
        if (dxPx == 0f && dyPx == 0f) return

        val dxDp = dxPx / density
        val dyDp = dyPx / density
        val now = SystemClock.uptimeMillis()
        val dtSec = ((now - lastScrollMoveTimeMs).coerceIn(4L, 120L)) / 1000f

        val instVx = dxDp / dtSec
        val instVy = dyDp / dtSec
        scrollVelX = scrollVelX * 0.6f + instVx * 0.4f
        scrollVelY = scrollVelY * 0.6f + instVy * 0.4f

        val speedDp = hypot(scrollVelX, scrollVelY)
        val gain = when {
            speedDp <= 180f -> 0.78f
            speedDp >= 750f -> 1.60f
            else -> 0.78f + (speedDp - 180f) / (750f - 180f) * (1.45f - 0.78f)
        }

        scrollRemX += dxDp * gain * 0.85f
        scrollRemY += dyDp * gain

        val emitDx = if (abs(scrollRemX) >= 4f) scrollRemX.roundToInt() else 0
        val emitDy = if (abs(scrollRemY) >= 4f) scrollRemY.roundToInt() else 0
        if (emitDx != 0) scrollRemX -= emitDx
        if (emitDy != 0) scrollRemY -= emitDy

        if (emitDx != 0 || emitDy != 0) {
            if (sendWithOrigin) {
                conn.sendMouseWheel(emitDx, emitDy, scrollOriginNormX, scrollOriginNormY)
            } else {
                conn.sendMouseWheel(emitDx, emitDy)
            }
        }
        lastTwoFingerX = avgX
        lastTwoFingerY = avgY
        lastScrollMoveTimeMs = now
    }

    private fun maybeStartScrollInertia(sendWithOrigin: Boolean) {
        val ageMs = SystemClock.uptimeMillis() - lastScrollMoveTimeMs
        if (ageMs >= 70L) return
        val speedDp = hypot(scrollVelX, scrollVelY)
        if (speedDp <= 340f) return

        flingVelX = (scrollVelX * 0.016f * 0.65f).coerceIn(-38f, 38f)
        flingVelY = (scrollVelY * 0.016f * 0.78f).coerceIn(-46f, 46f)
        if (abs(flingVelX) >= 2.0f || abs(flingVelY) >= 2.0f) {
            flingWithCoords = sendWithOrigin
            flingActive = true
            mainHandler.removeCallbacks(scrollFlingRunnable)
            mainHandler.postDelayed(scrollFlingRunnable, 16L)
        }
    }

    private fun emitSnappedLeftClick(screenX: Float, screenY: Float, nx: Float, ny: Float) {
        val now = SystemClock.uptimeMillis()
        val maxMultiTapDistPx = 32f * resources.displayMetrics.density.coerceAtLeast(1f)
        val isChainTap = (now - lastTapUpTimeMs) in 1L..360L &&
            hypot(screenX - lastTapScreenX, screenY - lastTapScreenY) <= maxMultiTapDistPx
        val clickX = if (isChainTap) lastTapNormX else nx
        val clickY = if (isChainTap) lastTapNormY else ny
        conn.sendMouseClick(clickX, clickY, "left")
        lastTapUpTimeMs = now
        if (!isChainTap) {
            lastTapNormX = nx
            lastTapNormY = ny
            lastTapScreenX = screenX
            lastTapScreenY = screenY
        }
    }

    private fun handleUnifiedTouch(event: MotionEvent, w: Float, h: Float, nx: Float, ny: Float): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopScrollInertia()
                mainHandler.removeCallbacks(longPressRunnable)
                virtualCursorView.visibility = View.GONE
                multiTouchActive = false
                twoFingerMoved = false
                movedBeyondSlop = false
                longPressFired = false
                longPressTextDragActive = false
                unifiedNativeTouchActive = false
                downTouchX = event.x
                downTouchY = event.y
                downNormX = nx
                downNormY = ny
                activeTouchPointerId = event.getPointerId(0)
                mainHandler.postDelayed(longPressRunnable, 380L)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                stopScrollInertia()
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressTextDragActive) {
                    conn.sendMouseButton("left", false, nx, ny)
                    longPressTextDragActive = false
                }
                if (unifiedNativeTouchActive) {
                    conn.sendTouch(listOf(TouchPointer(activeTouchPointerId, "cancel", nx, ny)))
                    unifiedNativeTouchActive = false
                }
                multiTouchActive = true
                twoFingerMoved = false
                lastTapUpTimeMs = 0L
                if (event.pointerCount >= 2) {
                    val avgX = (event.getX(0) + event.getX(1)) / 2f
                    val avgY = (event.getY(0) + event.getY(1)) / 2f
                    resetTwoFingerScroll(avgX, avgY, w, h)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val avgX = (event.getX(0) + event.getX(1)) / 2f
                    val avgY = (event.getY(0) + event.getY(1)) / 2f
                    if (!twoFingerMoved && hypot(avgX - lastTwoFingerX, avgY - lastTwoFingerY) > touchSlop * 0.6f) {
                        twoFingerMoved = true
                    }
                    handleTwoFingerScrollMove(avgX, avgY, sendWithOrigin = true)
                } else if (event.pointerCount == 1 && !multiTouchActive) {
                    if (longPressFired) {
                        if (!longPressTextDragActive && hypot(event.x - downTouchX, event.y - downTouchY) > touchSlop * 0.5f) {
                            longPressTextDragActive = true
                            lastTapUpTimeMs = 0L
                            conn.sendMouseButton("left", true, downNormX, downNormY)
                            cursorX = nx
                            cursorY = ny
                            conn.sendMouseMove(nx, ny)
                        } else if (longPressTextDragActive) {
                            cursorX = nx
                            cursorY = ny
                            conn.sendMouseMove(nx, ny)
                        }
                    } else {
                        if (!movedBeyondSlop && hypot(event.x - downTouchX, event.y - downTouchY) > touchSlop) {
                            movedBeyondSlop = true
                            lastTapUpTimeMs = 0L
                            mainHandler.removeCallbacks(longPressRunnable)
                            unifiedNativeTouchActive = true
                            conn.sendTouch(listOf(TouchPointer(activeTouchPointerId, "down", downNormX, downNormY)))
                            conn.sendTouch(listOf(TouchPointer(activeTouchPointerId, "move", nx, ny)))
                        } else if (unifiedNativeTouchActive) {
                            conn.sendTouch(listOf(TouchPointer(activeTouchPointerId, "move", nx, ny)))
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 2 && multiTouchActive) {
                    if (!twoFingerMoved) {
                        conn.sendMouseClick(scrollOriginNormX, scrollOriginNormY, "right")
                    } else {
                        maybeStartScrollInertia(sendWithOrigin = true)
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressTextDragActive) {
                    conn.sendMouseButton("left", false, nx, ny)
                    longPressTextDragActive = false
                    lastTapUpTimeMs = 0L
                    val dxNorm = nx - downNormX
                    val menuX = if (abs(dxNorm) > 0.004f) {
                        (nx - sign(dxNorm) * 0.003f).coerceIn(0f, 1f)
                    } else {
                        nx
                    }
                    val menuY = ny
                    mainHandler.postDelayed({
                        if (isAdded && ::conn.isInitialized) {
                            conn.sendMouseClick(menuX, menuY, "right")
                        }
                    }, 45L)
                } else if (longPressFired && !multiTouchActive) {
                    conn.sendMouseClick(downNormX, downNormY, "right")
                    lastTapUpTimeMs = 0L
                } else if (unifiedNativeTouchActive) {
                    conn.sendTouch(listOf(TouchPointer(activeTouchPointerId, "up", nx, ny)))
                    unifiedNativeTouchActive = false
                } else if (!multiTouchActive && !movedBeyondSlop) {
                    emitSnappedLeftClick(event.x, event.y, nx, ny)
                }
                multiTouchActive = false
                longPressFired = false
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressTextDragActive) {
                    conn.sendMouseButton("left", false, nx, ny)
                    longPressTextDragActive = false
                }
                if (unifiedNativeTouchActive) {
                    conn.sendTouch(listOf(TouchPointer(activeTouchPointerId, "cancel", nx, ny)))
                    unifiedNativeTouchActive = false
                }
                multiTouchActive = false
                longPressFired = false
            }
        }
        return true
    }

    private fun handleVirtualMouseTouch(event: MotionEvent, w: Float, h: Float, nx: Float, ny: Float): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopScrollInertia()
                mainHandler.removeCallbacks(longPressRunnable)
                lastTouchX = event.x
                lastTouchY = event.y
                downTouchX = event.x
                downTouchY = event.y
                downNormX = nx
                downNormY = ny
                movedBeyondSlop = false
                longPressFired = false
                longPressTextDragActive = false
                multiTouchActive = false
                twoFingerMoved = false
                val now = SystemClock.uptimeMillis()
                val maxMultiTapDistPx = 32f * resources.displayMetrics.density.coerceAtLeast(1f)
                val isChainDown = !vMouseLeftHeld &&
                    (now - lastTapUpTimeMs) in 1L..360L &&
                    hypot(event.x - lastTapScreenX, event.y - lastTapScreenY) <= maxMultiTapDistPx
                val moveX = if (isChainDown) lastTapNormX else nx
                val moveY = if (isChainDown) lastTapNormY else ny
                cursorX = moveX
                cursorY = moveY
                conn.sendMouseMove(moveX, moveY)
                if (!vMouseLeftHeld) {
                    mainHandler.postDelayed(longPressRunnable, 380L)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                stopScrollInertia()
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressTextDragActive) {
                    conn.sendMouseButton("left", false, nx, ny)
                    longPressTextDragActive = false
                }
                multiTouchActive = true
                twoFingerMoved = false
                lastTapUpTimeMs = 0L
                if (event.pointerCount >= 2) {
                    val avgX = (event.getX(0) + event.getX(1)) / 2f
                    val avgY = (event.getY(0) + event.getY(1)) / 2f
                    resetTwoFingerScroll(avgX, avgY, w, h)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val avgX = (event.getX(0) + event.getX(1)) / 2f
                    val avgY = (event.getY(0) + event.getY(1)) / 2f
                    if (!twoFingerMoved && hypot(avgX - lastTwoFingerX, avgY - lastTwoFingerY) > touchSlop * 0.6f) {
                        twoFingerMoved = true
                    }
                    handleTwoFingerScrollMove(avgX, avgY, sendWithOrigin = false)
                } else if (event.pointerCount == 1 && !multiTouchActive) {
                    if (longPressFired) {
                        if (!longPressTextDragActive && hypot(event.x - downTouchX, event.y - downTouchY) > touchSlop * 0.5f) {
                            longPressTextDragActive = true
                            lastTapUpTimeMs = 0L
                            conn.sendMouseButton("left", true, downNormX, downNormY)
                            cursorX = nx
                            cursorY = ny
                            conn.sendMouseMove(nx, ny)
                        } else if (longPressTextDragActive) {
                            cursorX = nx
                            cursorY = ny
                            conn.sendMouseMove(nx, ny)
                        }
                    } else {
                        if (!movedBeyondSlop && hypot(event.x - downTouchX, event.y - downTouchY) > touchSlop) {
                            movedBeyondSlop = true
                            lastTapUpTimeMs = 0L
                            mainHandler.removeCallbacks(longPressRunnable)
                        }
                        if (movedBeyondSlop || vMouseLeftHeld) {
                            cursorX = nx
                            cursorY = ny
                            conn.sendMouseMove(nx, ny)
                        }
                    }
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 2 && multiTouchActive) {
                    if (!twoFingerMoved) {
                        clickAtCurrentCursor("right")
                    } else {
                        maybeStartScrollInertia(sendWithOrigin = false)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressTextDragActive) {
                    conn.sendMouseButton("left", false, nx, ny)
                    longPressTextDragActive = false
                    lastTapUpTimeMs = 0L
                } else if (event.actionMasked == MotionEvent.ACTION_UP && longPressFired && !vMouseLeftHeld && !multiTouchActive) {
                    conn.sendMouseClick(downNormX, downNormY, "right")
                    lastTapUpTimeMs = 0L
                } else if (event.actionMasked == MotionEvent.ACTION_UP &&
                    !vMouseLeftHeld && !multiTouchActive && !movedBeyondSlop
                ) {
                    emitSnappedLeftClick(event.x, event.y, nx, ny)
                }
                multiTouchActive = false
                longPressFired = false
            }
        }
        return true
    }

    fun handleHardwareKeyEvent(event: KeyEvent): Boolean {
        if (!settings.autoConnectPeripherals) return false
        val isGamepad = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

        if (isGamepad) {
            val mask = gamepadButtonMask(event.keyCode)
            if (mask != 0) {
                gamepadButtons = if (event.action == KeyEvent.ACTION_DOWN) {
                    gamepadButtons or mask
                } else {
                    gamepadButtons and mask.inv()
                }
                conn.sendGamepad(gamepadButtons, 0, 0, 0, 0, 0, 0)
                return true
            }
        }

        val mapping = KeyCodeMapper.fromAndroidKeyCode(event.keyCode) ?: return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            conn.sendKey(mapping.vk, mapping.scan, down, mapping.ext)
            return true
        }
        return false
    }

    fun handleGenericMotion(event: MotionEvent): Boolean {
        if (!settings.autoConnectPeripherals) return false
        if ((event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
            val w = surfaceView.width.toFloat().coerceAtLeast(1f)
            val h = surfaceView.height.toFloat().coerceAtLeast(1f)
            val loc = IntArray(2)
            surfaceView.getLocationOnScreen(loc)
            val nx = ((event.rawX - loc[0]) / w).coerceIn(0f, 1f)
            val ny = ((event.rawY - loc[1]) / h).coerceIn(0f, 1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_MOVE -> {
                    cursorX = nx
                    cursorY = ny
                    conn.sendMouseMove(nx, ny)
                    return true
                }
                MotionEvent.ACTION_SCROLL -> {
                    val vScroll = (event.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120f).roundToInt()
                    val hScroll = (event.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120f).roundToInt()
                    if (vScroll != 0 || hScroll != 0) {
                        conn.sendMouseWheel(hScroll, vScroll)
                    }
                    return true
                }
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                    conn.sendMouseMove(nx, ny)
                    syncExternalMouseButtons(event.buttonState)
                    return true
                }
            }
        }

        if ((event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
            event.action == MotionEvent.ACTION_MOVE
        ) {
            val lx = (event.getAxisValue(MotionEvent.AXIS_X) * 32767f).roundToInt().coerceIn(-32768, 32767)
            val ly = (event.getAxisValue(MotionEvent.AXIS_Y) * -32767f).roundToInt().coerceIn(-32768, 32767)
            val rx = (event.getAxisValue(MotionEvent.AXIS_Z) * 32767f).roundToInt().coerceIn(-32768, 32767)
            val ry = (event.getAxisValue(MotionEvent.AXIS_RZ) * -32767f).roundToInt().coerceIn(-32768, 32767)
            val lt = (event.getAxisValue(MotionEvent.AXIS_LTRIGGER) * 255f).roundToInt().coerceIn(0, 255)
            val rt = (event.getAxisValue(MotionEvent.AXIS_RTRIGGER) * 255f).roundToInt().coerceIn(0, 255)
            conn.sendGamepad(gamepadButtons, lx, ly, rx, ry, lt, rt)
            return true
        }
        return false
    }

    private fun gamepadButtonMask(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> 0x1000
        KeyEvent.KEYCODE_BUTTON_B -> 0x2000
        KeyEvent.KEYCODE_BUTTON_X -> 0x4000
        KeyEvent.KEYCODE_BUTTON_Y -> 0x8000
        KeyEvent.KEYCODE_BUTTON_L1 -> 0x0100
        KeyEvent.KEYCODE_BUTTON_R1 -> 0x0200
        KeyEvent.KEYCODE_BUTTON_START -> 0x0010
        KeyEvent.KEYCODE_BUTTON_SELECT -> 0x0020
        KeyEvent.KEYCODE_BUTTON_THUMBL -> 0x0040
        KeyEvent.KEYCODE_BUTTON_THUMBR -> 0x0080
        else -> 0
    }

    private fun observeStatsAndEvents() {
        val main = requireActivity() as MainActivity
        viewLifecycleOwner.lifecycleScope.launch {
            conn.stats.collectLatest { st ->
                if (st != null) {
                    val shortPath = when (st.path) {
                        ConnectionPath.DIRECT_LAN -> "LAN"
                        ConnectionPath.DIRECT_IPV6 -> "IPv6"
                        ConnectionPath.RELAY_HUB -> "Relay"
                        ConnectionPath.NONE -> "--"
                    }
                    tvStreamStats.text = "${st.fps} FPS | ${st.rttMs}ms | $shortPath | ${st.codec.uppercase()}"
                    val colorRes = when {
                        st.rttMs < 40L -> R.color.xb_success
                        st.rttMs <= 100L -> R.color.xb_warning
                        else -> R.color.xb_error
                    }
                    tvStreamStats.setTextColor(requireContext().getColor(colorRes))
                    updateNetworkGating(st.path, st.rttMs)
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            conn.clipboardEvents.collect { remoteText ->
                if (settings.clipboardSync && remoteText.isNotEmpty() && remoteText != lastClipText) {
                    lastClipText = remoteText
                    clipboardManager?.setPrimaryClip(ClipData.newPlainText("XiaobaoDesk", remoteText))
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            conn.imeHintEvents.collect { editing ->
                if (editing && settings.autoShowIme && !hasExternalKeyboard) {
                    showSoftIme()
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            conn.noticeEvents.collect { msg ->
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            conn.hostLocked.collectLatest { locked ->
                updateLockStateUi(locked)
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            conn.hostDisplayState.collectLatest { st ->
                if (st != null) {
                    renderHostDisplayState(st)
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            conn.connectionState.collectLatest { state ->
                when (state) {
                    ConnectionState.CONNECTED -> {
                        if (wasReconnecting) {
                            wasReconnecting = false
                            val cfg = main.activeConfig
                            conn.sendStreamEnable(true)
                            if (privacyScreenOn) {
                                conn.sendPrivacyScreen(true)
                            }
                            conn.setViewOnly(false)
                            conn.sendPreserveCursor(false)
                            conn.setAutoLockOnDisconnect(settings.autoLockOnDisconnect)
                            syncClientCursorMode()
                            conn.setEncoder(cfg.width, cfg.height, cfg.fps, cfg.bitrateKbps, cfg.codec)
                            conn.requestKeyframe()
                            conn.queryHostDisplay()
                        }
                    }
                    ConnectionState.CONNECTING, ConnectionState.AUTHENTICATING -> {
                        if (!userExiting) {
                            wasReconnecting = true
                            tvStreamStats.text = "自动重连中..."
                            tvStreamStats.setTextColor(requireContext().getColor(R.color.xb_warning))
                        }
                    }
                    ConnectionState.ERROR -> {
                        if (!userExiting) {
                            wasReconnecting = true
                            tvStreamStats.text = "连接断开"
                            tvStreamStats.setTextColor(requireContext().getColor(R.color.xb_error))
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    private fun showUnlockPasswordDialog(sendImmediately: Boolean) {
        val ctx = requireContext()
        val pad = (18 * resources.displayMetrics.density).roundToInt()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val etPw = EditText(ctx).apply {
            hint = "输入开机 PIN/密码（无密码请直接留空）"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(settings.unlockPassword)
            setSelection(text.length)
        }
        val cbSave = android.widget.CheckBox(ctx).apply {
            text = "保存设置以便下次一键解锁"
            isChecked = true
        }
        container.addView(etPw)
        container.addView(cbSave)

        android.app.AlertDialog.Builder(ctx)
            .setTitle(if (sendImmediately) "输入解锁密码" else "设置一键解锁密码")
            .setView(container)
            .setPositiveButton(if (sendImmediately) "解锁" else "保存") { _, _ ->
                val pw = etPw.text.toString()
                if (cbSave.isChecked) {
                    settings = settings.copy(unlockConfigured = true, unlockPassword = pw)
                    AppSettingsStore(ctx).save(settings)
                }
                if (sendImmediately || isHostLocked) {
                    conn.sendUnlockHost(pw)
                    drawerLayout.closeDrawer(GravityCompat.END)
                    showUnlockHintBanner()
                } else {
                    Toast.makeText(ctx, if (pw.isEmpty()) "已保存为无密码一键解锁" else "解锁密码已保存", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("清除设置") { _, _ ->
                settings = settings.copy(unlockConfigured = false, unlockPassword = "")
                AppSettingsStore(ctx).save(settings)
                Toast.makeText(ctx, "已清除一键解锁设置", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onDestroyView() {
        stopScrollInertia()
        mainHandler.removeCallbacks(autoHidePillRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        mainHandler.removeCallbacks(hideUnlockBannerRunnable)
        if (::surfaceView.isInitialized && surfaceView.hasPointerCapture()) {
            surfaceView.releasePointerCapture()
        }
        inputManager?.unregisterInputDeviceListener(this)
        clipboardManager?.removePrimaryClipChangedListener(clipListener)
        if (privacyScreenOn) {
            privacyScreenOn = false
            conn.sendPrivacyScreen(false)
        }
        conn.setMuteHost(false)
        conn.restoreHostDisplay()
        conn.sendStreamEnable(false)
        super.onDestroyView()
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
}
