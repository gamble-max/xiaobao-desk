package com.xiaobao.desk.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.xiaobao.desk.R
import com.xiaobao.desk.core.ConnectionConfig
import com.xiaobao.desk.core.ConnectionState
import com.xiaobao.desk.core.DiscoveredHost
import com.xiaobao.desk.core.LanDiscoveryClient
import com.xiaobao.desk.core.XbConnectionManager
import com.xiaobao.desk.core.normalizeResolutionTier
import com.xiaobao.desk.core.resolutionTierDimensions
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID
import kotlin.math.roundToInt

class ConnectionFragment : Fragment() {

    private lateinit var profileStore: ConnectionProfileStore
    private lateinit var cardClipboardBanner: MaterialCardView
    private lateinit var btnImportFromBanner: MaterialButton
    private lateinit var llDiscoveredHosts: LinearLayout
    private lateinit var tvLanEmptyHint: TextView
    private lateinit var btnRefreshLan: MaterialButton
    private lateinit var llProfileCards: LinearLayout
    private lateinit var tvEmptyProfiles: TextView
    private lateinit var chipGroupResolution: ChipGroup
    private lateinit var chipGroupFps: ChipGroup
    private lateinit var chipGroupCodec: ChipGroup
    private lateinit var sliderBitrate: Slider
    private lateinit var tvBitrateValue: TextView
    private lateinit var btnConnect: MaterialButton
    private lateinit var btnDisconnect: MaterialButton
    private lateinit var btnFallbackRelayShell: MaterialButton
    private lateinit var tvLog: TextView
    private val connectHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val showRelayFallbackRunnable = Runnable {
        if (isAdded && ::btnFallbackRelayShell.isInitialized && (awaitingStreamLaunch || awaitingTerminalLaunch)) {
            btnFallbackRelayShell.visibility = View.VISIBLE
        }
    }

    private var activeProfile: ConnectionProfile? = null
    private var totpCode: String = ""
    private var awaitingStreamLaunch = false
    private var awaitingTerminalLaunch = false
    private var bindingStreamUi = false
    private val backStackListener = androidx.fragment.app.FragmentManager.OnBackStackChangedListener {
        if (isAdded && view != null && parentFragmentManager.backStackEntryCount == 0) {
            refreshSyncedState()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_connection, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        profileStore = ConnectionProfileStore(requireContext())

        cardClipboardBanner = view.findViewById(R.id.cardClipboardImportBanner)
        btnImportFromBanner = view.findViewById(R.id.btnImportFromBanner)
        llDiscoveredHosts = view.findViewById(R.id.llDiscoveredHosts)
        tvLanEmptyHint = view.findViewById(R.id.tvLanEmptyHint)
        btnRefreshLan = view.findViewById(R.id.btnRefreshLan)
        llProfileCards = view.findViewById(R.id.llProfileCards)
        tvEmptyProfiles = view.findViewById(R.id.tvEmptyProfiles)
        chipGroupResolution = view.findViewById(R.id.chipGroupResolution)
        chipGroupFps = view.findViewById(R.id.chipGroupFps)
        chipGroupCodec = view.findViewById(R.id.chipGroupCodec)
        sliderBitrate = view.findViewById(R.id.sliderBitrate)
        tvBitrateValue = view.findViewById(R.id.tvBitrateValue)
        btnConnect = view.findViewById(R.id.btnConnect)
        btnDisconnect = view.findViewById(R.id.btnDisconnect)
        btnFallbackRelayShell = view.findViewById(R.id.btnFallbackRelayShell)
        tvLog = view.findViewById(R.id.tvConnectionLog)
        btnFallbackRelayShell.setOnClickListener {
            awaitingStreamLaunch = false
            awaitingTerminalLaunch = false
            connectHandler.removeCallbacks(showRelayFallbackRunnable)
            val main = requireActivity() as MainActivity
            main.openPublicFallbackShell(autoFullscreen = true)
        }

        sliderBitrate.addOnChangeListener { _, value, _ ->
            tvBitrateValue.text = "${value.toInt()} Mbps"
            persistStreamSelectionToStores()
        }
        chipGroupResolution.setOnCheckedStateChangeListener { _, _ -> persistStreamSelectionToStores() }
        chipGroupFps.setOnCheckedStateChangeListener { _, _ -> persistStreamSelectionToStores() }
        chipGroupCodec.setOnCheckedStateChangeListener { _, _ -> persistStreamSelectionToStores() }

        btnImportFromBanner.setOnClickListener {
            pastePairingCodeFromClipboard()
            cardClipboardBanner.visibility = View.GONE
        }
        btnRefreshLan.setOnClickListener {
            scanLanHosts()
        }
        view.findViewById<MaterialButton>(R.id.btnScanLan).setOnClickListener {
            pastePairingCodeFromClipboard()
        }
        view.findViewById<MaterialButton>(R.id.btnAddProfile).setOnClickListener {
            showProfileDialog(null)
        }
        btnConnect.setOnClickListener { startConnect(true) }
        btnDisconnect.setOnClickListener {
            val main = requireActivity() as MainActivity
            val state = main.connectionManager.connectionState.value
            if (state == ConnectionState.DISCONNECTED || state == ConnectionState.ERROR) {
                startConnect(false)
            } else {
                awaitingStreamLaunch = false
                awaitingTerminalLaunch = false
                main.connectionManager.disconnect()
            }
        }

        val appDefaults = AppSettingsStore(requireContext()).load()
        val allProfiles = profileStore.loadAll()
        if (activeProfile == null && allProfiles.isNotEmpty()) {
            applyProfile(allProfiles.first())
        } else {
            bindingStreamUi = true
            checkResolutionChip(appDefaults.defaultResolution)
            checkFpsChip(appDefaults.defaultFps)
            chipGroupCodec.check(if (appDefaults.defaultCodec == "hevc") R.id.chipCodecHevc else R.id.chipCodecH264)
            sliderBitrate.value = appDefaults.defaultBitrateMbps.toFloat().coerceIn(2f, 32f)
            tvBitrateValue.text = "${sliderBitrate.value.toInt()} Mbps"
            bindingStreamUi = false
            renderProfiles(allProfiles)
        }
        parentFragmentManager.addOnBackStackChangedListener(backStackListener)
        observeConnection()
        scanLanHosts()
        checkClipboardImportBanner()
    }

    override fun onDestroyView() {
        connectHandler.removeCallbacks(showRelayFallbackRunnable)
        parentFragmentManager.removeOnBackStackChangedListener(backStackListener)
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        refreshSyncedState()
        checkClipboardImportBanner()
    }

    private fun refreshSyncedState() {
        if (!isAdded || !::profileStore.isInitialized) return
        val appDefaults = AppSettingsStore(requireContext()).load()
        val allProfiles = profileStore.loadAll()
        val matched = activeProfile?.let { cur -> allProfiles.firstOrNull { it.id == cur.id } } ?: allProfiles.firstOrNull()
        bindingStreamUi = true
        if (matched != null) {
            activeProfile = matched
            checkResolutionChip(matched.resolution)
            checkFpsChip(matched.fps)
            chipGroupCodec.check(if (matched.codec == "hevc") R.id.chipCodecHevc else R.id.chipCodecH264)
            sliderBitrate.value = matched.bitrateMbps.toFloat().coerceIn(2f, 32f)
            tvBitrateValue.text = "${sliderBitrate.value.toInt()} Mbps"
        } else {
            checkResolutionChip(appDefaults.defaultResolution)
            checkFpsChip(appDefaults.defaultFps)
            chipGroupCodec.check(if (appDefaults.defaultCodec == "hevc") R.id.chipCodecHevc else R.id.chipCodecH264)
            sliderBitrate.value = appDefaults.defaultBitrateMbps.toFloat().coerceIn(2f, 32f)
            tvBitrateValue.text = "${sliderBitrate.value.toInt()} Mbps"
        }
        bindingStreamUi = false
        renderProfiles(allProfiles)
    }

    private fun persistStreamSelectionToStores() {
        if (bindingStreamUi || !isAdded) return
        val res = selectedResolution()
        val fps = selectedFps()
        val codec = selectedCodec()
        val bitrate = sliderBitrate.value.toInt().coerceIn(2, 32)
        val settingsStore = AppSettingsStore(requireContext())
        val prev = settingsStore.load()
        settingsStore.save(
            prev.copy(
                defaultResolution = res,
                defaultFps = fps,
                defaultCodec = codec,
                defaultBitrateMbps = bitrate
            )
        )
        activeProfile?.let { cur ->
            val updated = cur.copy(
                resolution = res,
                fps = fps,
                codec = codec,
                bitrateMbps = bitrate
            )
            activeProfile = updated
            profileStore.upsert(updated)
        }
    }

    private fun checkClipboardImportBanner() {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val raw = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(requireContext())?.toString()?.trim().orEmpty()
        cardClipboardBanner.visibility = if (raw.contains("xiaobaodesk://import")) View.VISIBLE else View.GONE
    }

    private fun scanLanHosts() {
        val main = activity as? MainActivity ?: return
        btnRefreshLan.isEnabled = false
        tvLanEmptyHint.visibility = View.VISIBLE
        tvLanEmptyHint.text = "正在扫描同一 Wi-Fi 下的 XiaobaoDesk 电脑..."
        viewLifecycleOwner.lifecycleScope.launch {
            val lanNet = main.connectionManager.findBestLanPhysicalNetwork()
            val hosts = LanDiscoveryClient().discover(lanNet, 750L)
            if (!isAdded) return@launch
            btnRefreshLan.isEnabled = true
            renderDiscoveredHosts(hosts)
        }
    }

    private fun renderDiscoveredHosts(hosts: List<DiscoveredHost>) {
        llDiscoveredHosts.removeAllViews()
        if (hosts.isEmpty()) {
            tvLanEmptyHint.visibility = View.VISIBLE
            tvLanEmptyHint.text = "未发现局域网电脑，请确认电脑端已启动或点击「刷新附近电脑」重试。"
            return
        }
        tvLanEmptyHint.visibility = View.GONE
        val ctx = requireContext()
        val density = resources.displayMetrics.density

        for (h in hosts) {
            val card = MaterialCardView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
                radius = 12 * density
                setCardBackgroundColor(ctx.getColor(R.color.xb_bg_primary))
                strokeWidth = density.toInt().coerceAtLeast(1)
                strokeColor = ctx.getColor(R.color.xb_border_subtle)
                setOnClickListener { promptPasswordAndConnectDiscovered(h) }
            }

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                val pad = (12 * density).toInt()
                setPadding(pad, pad, pad, pad)
            }

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvName = TextView(ctx).apply {
                text = h.name
                textSize = 14f
                setTextColor(ctx.getColor(R.color.xb_text_primary))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val tvAddr = TextView(ctx).apply {
                text = "${h.ip}:${h.port}  •  ${h.certSha256.take(12)}…"
                textSize = 11f
                setTextColor(ctx.getColor(R.color.xb_text_muted))
            }
            textCol.addView(tvName)
            textCol.addView(tvAddr)

            val btnQuick = MaterialButton(ctx).apply {
                text = "直连"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                setOnClickListener { promptPasswordAndConnectDiscovered(h) }
            }

            row.addView(textCol)
            row.addView(btnQuick)
            card.addView(row)
            llDiscoveredHosts.addView(card)
        }
    }

    private fun promptPasswordAndConnectDiscovered(host: DiscoveredHost) {
        val existing = profileStore.loadAll().firstOrNull {
            it.hostId == host.hostId ||
                it.hostCertFingerprint.equals(host.certSha256, ignoreCase = true) ||
                it.certFingerprint.equals(host.certSha256, ignoreCase = true)
        }
        val input = TextInputEditText(requireContext()).apply {
            hint = "输入电脑连接密码"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(existing?.password.orEmpty())
        }
        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("直连 ${host.name}")
            .setMessage("${host.ip}:${host.port} (SHA-256 已自动校验)")
            .setView(container)
            .setPositiveButton("立即连接") { _, _ ->
                val pass = input.text?.toString().orEmpty()
                val profile = (existing?.copy(
                    name = host.name,
                    directAddress = "${host.ip}:${host.port}",
                    hostId = host.hostId,
                    hostCertFingerprint = host.certSha256,
                    certFingerprint = existing.certFingerprint.ifBlank { host.certSha256 },
                    password = pass,
                    superScreen = false,
                    resolution = selectedResolution(),
                    fps = selectedFps(),
                    codec = selectedCodec(),
                    bitrateMbps = sliderBitrate.value.toInt()
                ) ?: ConnectionProfile(
                    name = host.name,
                    directAddress = "${host.ip}:${host.port}",
                    hostId = host.hostId,
                    certFingerprint = host.certSha256,
                    hostCertFingerprint = host.certSha256,
                    password = pass,
                    superScreen = false,
                    resolution = selectedResolution(),
                    fps = selectedFps(),
                    codec = selectedCodec(),
                    bitrateMbps = sliderBitrate.value.toInt()
                ))
                profileStore.upsert(profile)
                reloadAndConnect(profile)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun reloadAndConnect(profile: ConnectionProfile) {
        if (!isAdded) return
        applyProfile(profile)
        startConnect(true)
    }

    fun reloadProfileOnly(profile: ConnectionProfile) {
        if (!isAdded) return
        applyProfile(profile)
    }

    private fun applyProfile(p: ConnectionProfile) {
        activeProfile = p
        bindingStreamUi = true
        checkResolutionChip(p.resolution)
        checkFpsChip(p.fps)
        if (p.codec == "hevc") {
            chipGroupCodec.check(R.id.chipCodecHevc)
        } else {
            chipGroupCodec.check(R.id.chipCodecH264)
        }
        sliderBitrate.value = p.bitrateMbps.toFloat().coerceIn(2f, 32f)
        tvBitrateValue.text = "${sliderBitrate.value.toInt()} Mbps"
        bindingStreamUi = false
        renderProfiles(profileStore.loadAll())
        val st = (activity as? MainActivity)?.connectionManager?.connectionState?.value
        if (::btnFallbackRelayShell.isInitialized &&
            (st == ConnectionState.DISCONNECTED || st == ConnectionState.ERROR)
        ) {
            btnFallbackRelayShell.visibility = if (canUsePublicFallback()) View.VISIBLE else View.GONE
        }
    }

    private fun renderProfiles(profiles: List<ConnectionProfile>) {
        llProfileCards.removeAllViews()
        tvEmptyProfiles.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
        val ctx = requireContext()
        val density = resources.displayMetrics.density

        for (p in profiles) {
            val isSelected = p.id == activeProfile?.id
            val card = MaterialCardView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
                radius = 12 * density
                setCardBackgroundColor(
                    if (isSelected) ctx.getColor(R.color.xb_bg_surface_elevated)
                    else ctx.getColor(R.color.xb_bg_primary)
                )
                strokeWidth = (if (isSelected) 2 else 1) * density.toInt()
                strokeColor = if (isSelected) ctx.getColor(R.color.xb_primary) else ctx.getColor(R.color.xb_border_subtle)
                setOnClickListener { applyProfile(p) }
            }

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                val pad = (12 * density).toInt()
                setPadding(pad, pad, pad, pad)
            }

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(ctx).apply {
                text = p.name
                textSize = 15f
                setTextColor(ctx.getColor(R.color.xb_text_primary))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val tvSub = TextView(ctx).apply {
                val summary = when {
                    p.directAddress.isNotBlank() && p.hubAddress.isNotBlank() ->
                        "直连: ${p.directAddress} | 中继: ${p.hubAddress}"
                    p.directAddress.isNotBlank() -> "直连: ${p.directAddress}"
                    p.hubAddress.isNotBlank() -> "服务端: ${p.hubAddress}"
                    else -> "未填写地址"
                }
                text = summary
                textSize = 12f
                setTextColor(if (isSelected) ctx.getColor(R.color.xb_primary) else ctx.getColor(R.color.xb_text_muted))
            }
            textCol.addView(tvTitle)
            textCol.addView(tvSub)

            val btnDetails = MaterialButton(
                ctx,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "详情"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                setOnClickListener { showProfileDialog(p) }
            }

            row.addView(textCol)
            row.addView(btnDetails)
            card.addView(row)
            llProfileCards.addView(card)
        }
    }

    private fun pastePairingCodeFromClipboard() {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val raw = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(requireContext())?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            Toast.makeText(requireContext(), "剪贴板为空，请先复制电脑端控制台的「手机一键配对码」", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val profile = when {
                raw.contains("xiaobaodesk://import") -> {
                    val idx = raw.indexOf("data=")
                    require(idx >= 0) { "缺少 data 参数" }
                    val tail = raw.substring(idx + 5).takeWhile { !it.isWhitespace() && it != '&' && it != '#' }
                    ConnectionProfile.fromImportDataParam(tail)
                }
                raw.startsWith("{") -> ConnectionProfile.parseAndValidateImportJson(raw)
                else -> ConnectionProfile.fromImportDataParam(raw)
            }
            profileStore.upsert(profile)
            applyProfile(profile)
            Toast.makeText(requireContext(), "已成功导入电脑配置：${profile.name}，点击下方按钮即可连接", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(requireContext(), "配对码校验失败: ${e.message ?: "请复制完整的 xiaobaodesk://import?data=... 配对码"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showProfileDialog(existing: ConnectionProfile?) {
        val dlgView = layoutInflater.inflate(R.layout.dialog_profile_edit, null)
        val etName = dlgView.findViewById<TextInputEditText>(R.id.etDlgProfileName)
        val etHub = dlgView.findViewById<TextInputEditText>(R.id.etDlgHubAddress)
        val etDirect = dlgView.findViewById<TextInputEditText>(R.id.etDlgDirectAddress)
        val etHostId = dlgView.findViewById<TextInputEditText>(R.id.etDlgHostId)
        val etFp = dlgView.findViewById<TextInputEditText>(R.id.etDlgCertFingerprint)
        val etHostFp = dlgView.findViewById<TextInputEditText>(R.id.etDlgHostCertFingerprint)
        val etPass = dlgView.findViewById<TextInputEditText>(R.id.etDlgPassword)
        val etTotp = dlgView.findViewById<TextInputEditText>(R.id.etDlgTotp)

        if (existing != null) {
            etName.setText(existing.name)
            etHub.setText(existing.hubAddress)
            etDirect.setText(existing.directAddress)
            etHostId.setText(existing.hostId)
            etFp.setText(existing.certFingerprint)
            etHostFp.setText(existing.hostCertFingerprint)
            etPass.setText(existing.password)
            if (existing.id == activeProfile?.id) {
                etTotp.setText(totpCode)
            }
        } else {
            etHostId.setText("default-host")
        }

        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (existing == null) "新增设备" else "设备连接详情")
            .setView(dlgView)
            .setPositiveButton("保存") { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty().ifEmpty { "My PC" }
                val saved = ConnectionProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = name,
                    hubAddress = etHub.text?.toString()?.trim().orEmpty(),
                    directAddress = etDirect.text?.toString()?.trim().orEmpty(),
                    hostId = etHostId.text?.toString()?.trim().orEmpty().ifEmpty { "default-host" },
                    certFingerprint = etFp.text?.toString()?.trim().orEmpty(),
                    hostCertFingerprint = etHostFp.text?.toString()?.trim().orEmpty(),
                    password = etPass.text?.toString().orEmpty(),
                    hubSecret = existing?.hubSecret.orEmpty(),
                    superScreen = false,
                    resolution = selectedResolution(),
                    fps = selectedFps(),
                    codec = selectedCodec(),
                    bitrateMbps = sliderBitrate.value.toInt()
                )
                totpCode = etTotp.text?.toString()?.trim().orEmpty()
                profileStore.upsert(saved)
                applyProfile(saved)
                Toast.makeText(requireContext(), "已保存设备: $name", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("取消", null)

        if (existing != null) {
            builder.setNegativeButton("删除") { _, _ ->
                val updated = profileStore.deleteById(existing.id)
                if (activeProfile?.id == existing.id) {
                    activeProfile = updated.firstOrNull()
                }
                val current = activeProfile
                if (current != null) {
                    applyProfile(current)
                } else {
                    renderProfiles(updated)
                }
                Toast.makeText(requireContext(), "已删除设备", Toast.LENGTH_SHORT).show()
            }
        }

        builder.show()
    }

    private fun checkResolutionChip(res: String) {
        when (normalizeResolutionTier(res)) {
            "native" -> chipGroupResolution.check(R.id.chipResNative)
            "480p" -> chipGroupResolution.check(R.id.chipRes480p)
            "720p" -> chipGroupResolution.check(R.id.chipRes720p)
            "2k" -> chipGroupResolution.check(R.id.chipRes2k)
            else -> chipGroupResolution.check(R.id.chipRes1080p)
        }
    }

    private fun checkFpsChip(fps: Int) {
        when {
            fps <= 30 -> chipGroupFps.check(R.id.chipFps30)
            fps <= 60 -> chipGroupFps.check(R.id.chipFps60)
            fps <= 90 -> chipGroupFps.check(R.id.chipFps90)
            fps <= 144 -> chipGroupFps.check(R.id.chipFps144)
            else -> chipGroupFps.check(R.id.chipFps200)
        }
    }

    private fun selectedResolution(): String = when (chipGroupResolution.checkedChipId) {
        R.id.chipResNative -> "native"
        R.id.chipRes480p -> "480p"
        R.id.chipRes720p -> "720p"
        R.id.chipRes2k -> "2k"
        else -> "1080p"
    }

    private fun selectedFps(): Int = when (chipGroupFps.checkedChipId) {
        R.id.chipFps30 -> 30
        R.id.chipFps90 -> 90
        R.id.chipFps144 -> 144
        R.id.chipFps200 -> 200
        else -> 60
    }

    private fun selectedCodec(): String =
        if (chipGroupCodec.checkedChipId == R.id.chipCodecHevc) "hevc" else "h264"

    private fun buildConfig(startStream: Boolean = true, forceRelay: Boolean = false): ConnectionConfig {
        val p = activeProfile ?: ConnectionProfile(
            name = "Default",
            hubAddress = "",
            hostId = "default-host",
            certFingerprint = ""
        )
        val parsedHub = XbConnectionManager.parseHostPort(p.hubAddress.trim(), 21116)
        val hubHost = parsedHub?.first ?: ""
        val hubPort = parsedHub?.second ?: 21116
        val fp = p.certFingerprint.trim()
        val hostFp = p.hostCertFingerprint.trim().let {
            if (it.isNotEmpty() || hubHost.isNotEmpty()) it else fp
        }
        val (encW, encH) = resolutionTierDimensions(selectedResolution())
        return ConnectionConfig(
            hubHost = hubHost,
            hubPort = hubPort,
            hubCertSha256 = fp.ifEmpty { hostFp },
            hubSecret = p.hubSecret,
            hostId = p.hostId.trim().ifEmpty { "default-host" },
            hostCertSha256 = hostFp,
            password = p.password,
            totpCode = totpCode,
            directHostOverride = p.directAddress.trim(),
            width = encW,
            height = encH,
            fps = selectedFps(),
            bitrateKbps = sliderBitrate.value.toInt() * 1000,
            codec = selectedCodec(),
            superScreen = false,
            migrateWindows = false,
            startStreamOnConnect = startStream,
            allowRelay = false,
            preferRelayOnly = false
        )
    }

    private fun canUsePublicFallback(): Boolean {
        val p = activeProfile ?: return false
        val fp = p.hostCertFingerprint.trim().ifEmpty { p.certFingerprint.trim() }
        return fp.isNotBlank() && p.password.isNotBlank()
    }

    private fun startConnect(startStream: Boolean, forceRelay: Boolean = false) {
        val p = activeProfile
        val hasAddr = p != null && (p.hubAddress.isNotBlank() || p.directAddress.isNotBlank())
        val hasCert = p != null && (p.certFingerprint.isNotBlank() || p.hostCertFingerprint.isNotBlank())
        if (p == null || !hasAddr || !hasCert) {
            Toast.makeText(requireContext(), "请先粘贴配对码、局域网直连或新增设备", Toast.LENGTH_SHORT).show()
            showProfileDialog(p)
            return
        }
        val main = requireActivity() as MainActivity
        val cfg = buildConfig(startStream, forceRelay)
        val cm = main.connectionManager
        if (!forceRelay && cm.connectionState.value == ConnectionState.CONNECTED && !cm.isConnectionStale()) {
            if (startStream) {
                cm.sendStreamEnable(true)
                main.startStreaming(cfg, p.id)
            } else {
                cm.sendStreamEnable(false)
                main.openTerminalTab(autoFullscreen = true)
            }
            return
        }
        awaitingStreamLaunch = startStream
        awaitingTerminalLaunch = !startStream
        connectHandler.removeCallbacks(showRelayFallbackRunnable)
        if (!forceRelay) {
            connectHandler.postDelayed(showRelayFallbackRunnable, 3500L)
        } else {
            btnFallbackRelayShell.visibility = View.GONE
        }
        tvLog.text = when {
            startStream -> "正在连接 ${p.name} 并开启串流..."
            else -> "正在连接 ${p.name} 远程终端 Shell（免画面）..."
        }
        cm.connect(cfg)
    }

    private fun observeConnection() {
        val main = requireActivity() as MainActivity
        viewLifecycleOwner.lifecycleScope.launch {
            main.connectionManager.connectionState.collectLatest { state ->
                btnDisconnect.isEnabled = true
                when (state) {
                    ConnectionState.DISCONNECTED -> {
                        connectHandler.removeCallbacks(showRelayFallbackRunnable)
                        btnFallbackRelayShell.visibility = if (canUsePublicFallback()) View.VISIBLE else View.GONE
                        btnConnect.text = getString(R.string.btn_connect)
                        btnDisconnect.text = "仅连接终端 Shell（免画面）"
                        tvLog.text = "未连接"
                    }
                    ConnectionState.CONNECTING -> {
                        btnConnect.text = getString(R.string.btn_connect)
                        btnDisconnect.text = getString(R.string.btn_disconnect)
                        tvLog.text = "正在并发探测局域网 / IPv6 直连打洞（零中继流量）..."
                    }
                    ConnectionState.AUTHENTICATING -> {
                        btnConnect.text = getString(R.string.btn_connect)
                        btnDisconnect.text = getString(R.string.btn_disconnect)
                        tvLog.text = "正在进行 TLS 1.3 安全认证..."
                    }
                    ConnectionState.CONNECTED -> {
                        connectHandler.removeCallbacks(showRelayFallbackRunnable)
                        btnFallbackRelayShell.visibility = View.GONE
                        val path = main.connectionManager.connectionPath.value
                        btnConnect.text = "进入远程画面"
                        btnDisconnect.text = getString(R.string.btn_disconnect)
                        tvLog.text = "已连接 ($path)"
                        if (awaitingStreamLaunch) {
                            awaitingStreamLaunch = false
                            awaitingTerminalLaunch = false
                            main.startStreaming(buildConfig(true), activeProfile?.id)
                        } else if (awaitingTerminalLaunch) {
                            awaitingTerminalLaunch = false
                            main.connectionManager.sendStreamEnable(false)
                            main.openTerminalTab(autoFullscreen = true)
                        }
                    }
                    ConnectionState.ERROR -> {
                        connectHandler.removeCallbacks(showRelayFallbackRunnable)
                        awaitingStreamLaunch = false
                        awaitingTerminalLaunch = false
                        btnConnect.text = getString(R.string.btn_connect)
                        btnDisconnect.text = "仅连接终端 Shell（免画面）"
                        tvLog.text = "连接失败: ${main.connectionManager.lastError.value ?: "Unknown"}"
                        btnFallbackRelayShell.visibility = if (canUsePublicFallback()) View.VISIBLE else View.GONE
                    }
                }
            }
        }
    }
}
