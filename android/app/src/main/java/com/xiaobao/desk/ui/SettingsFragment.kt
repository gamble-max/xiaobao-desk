package com.xiaobao.desk.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.xiaobao.desk.R
import com.xiaobao.desk.core.DiagnosticLog
import com.xiaobao.desk.core.normalizeResolutionTier
import com.xiaobao.desk.core.normalizeTouchMode

class SettingsFragment : Fragment() {

    private lateinit var store: AppSettingsStore
    private lateinit var cgTouchMode: ChipGroup
    private lateinit var swLocalCursor: MaterialSwitch
    private lateinit var swAutoHideToolbar: MaterialSwitch
    private lateinit var sliderMouseSens: Slider
    private lateinit var tvMouseSens: TextView
    private lateinit var cgResolution: ChipGroup
    private lateinit var cgFps: ChipGroup
    private lateinit var cgCodec: ChipGroup
    private lateinit var sliderBitrate: Slider
    private lateinit var tvBitrate: TextView
    private lateinit var swMute: MaterialSwitch
    private lateinit var swPeripherals: MaterialSwitch
    private lateinit var swIme: MaterialSwitch
    private lateinit var swClip: MaterialSwitch
    private lateinit var swPrivacy: MaterialSwitch
    private lateinit var swAutoLock: MaterialSwitch
    private var bindingUi = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        store = AppSettingsStore(requireContext())

        cgTouchMode = view.findViewById(R.id.cgSettingsTouchMode)
        swLocalCursor = view.findViewById(R.id.swSettingsLocalCursor)
        swAutoHideToolbar = view.findViewById(R.id.swAutoHideToolbar)
        sliderMouseSens = view.findViewById(R.id.sliderSettingsMouseSensitivity)
        tvMouseSens = view.findViewById(R.id.tvSettingsMouseSensitivity)
        cgResolution = view.findViewById(R.id.cgSettingsResolution)
        cgFps = view.findViewById(R.id.cgSettingsFps)
        cgCodec = view.findViewById(R.id.cgSettingsCodec)
        sliderBitrate = view.findViewById(R.id.sliderSettingsBitrate)
        tvBitrate = view.findViewById(R.id.tvSettingsBitrate)
        swMute = view.findViewById(R.id.swMuteHostOnStream)
        swPeripherals = view.findViewById(R.id.swAutoPeripherals)
        swIme = view.findViewById(R.id.swAutoIme)
        swClip = view.findViewById(R.id.swClipboardSync)
        swPrivacy = view.findViewById(R.id.swPrivacyScreenOnStream)
        swAutoLock = view.findViewById(R.id.swAutoLockOnDisconnect)

        bindFromStore()

        val verName = runCatching {
            requireContext().packageManager.getPackageInfo(requireContext().packageName, 0).versionName
        }.getOrNull() ?: "2.0.10"
        view.findViewById<TextView>(R.id.tvAppVersionInfo).text = "当前版本: XiaobaoDesk v$verName"

        fun persist() {
            if (bindingUi) return
            val touchMode = if (cgTouchMode.checkedChipId == R.id.chipSetModeTrackpad) {
                "trackpad"
            } else {
                "native_touch"
            }
            val resolution = when (cgResolution.checkedChipId) {
                R.id.chipSetResNative -> "native"
                R.id.chipSetRes480p -> "480p"
                R.id.chipSetRes720p -> "720p"
                R.id.chipSetRes2k -> "2k"
                else -> "1080p"
            }
            val fps = when (cgFps.checkedChipId) {
                R.id.chipSetFps30 -> 30
                R.id.chipSetFps90 -> 90
                R.id.chipSetFps144 -> 144
                R.id.chipSetFps200 -> 200
                else -> 60
            }
            val codec = if (cgCodec.checkedChipId == R.id.chipSetHevc) "hevc" else "h264"
            val bitrateMbps = sliderBitrate.value.toInt().coerceIn(2, 32)
            val prev = store.load()
            store.save(
                prev.copy(
                    defaultVirtualMouse = touchMode != "native_touch",
                    defaultTouchMode = touchMode,
                    defaultResolution = resolution,
                    localDynamicCursor = swLocalCursor.isChecked,
                    defaultFps = fps,
                    defaultCodec = codec,
                    defaultBitrateMbps = bitrateMbps,
                    mouseSensitivity = sliderMouseSens.value.coerceIn(0.5f, 3.0f),
                    autoHideToolbar = swAutoHideToolbar.isChecked,
                    muteHostOnStream = swMute.isChecked,
                    autoConnectPeripherals = swPeripherals.isChecked,
                    autoShowIme = swIme.isChecked,
                    clipboardSync = swClip.isChecked,
                    privacyScreenOnStream = swPrivacy.isChecked,
                    autoLockOnDisconnect = swAutoLock.isChecked
                )
            )
            ConnectionProfileStore(requireContext()).syncStreamDefaultsToAll(
                resolution = resolution,
                fps = fps,
                codec = codec,
                bitrateMbps = bitrateMbps
            )
        }

        cgTouchMode.setOnCheckedStateChangeListener { _, _ -> persist() }
        swLocalCursor.setOnCheckedChangeListener { _, _ -> persist() }
        swAutoHideToolbar.setOnCheckedChangeListener { _, _ -> persist() }
        sliderMouseSens.addOnChangeListener { _, v, _ ->
            tvMouseSens.text = String.format(java.util.Locale.US, "%.1fx", v)
            persist()
        }
        cgResolution.setOnCheckedStateChangeListener { _, _ -> persist() }
        cgFps.setOnCheckedStateChangeListener { _, _ -> persist() }
        cgCodec.setOnCheckedStateChangeListener { _, _ -> persist() }
        sliderBitrate.addOnChangeListener { _, v, _ ->
            tvBitrate.text = "${v.toInt()} Mbps"
            persist()
        }
        swMute.setOnCheckedChangeListener { _, _ -> persist() }
        swPeripherals.setOnCheckedChangeListener { _, _ -> persist() }
        swIme.setOnCheckedChangeListener { _, _ -> persist() }
        swClip.setOnCheckedChangeListener { _, _ -> persist() }
        swPrivacy.setOnCheckedChangeListener { _, _ -> persist() }
        swAutoLock.setOnCheckedChangeListener { _, _ -> persist() }

        view.findViewById<Button>(R.id.btnExportLog).setOnClickListener {
            runCatching {
                val (displayPath, _) = DiagnosticLog.saveReportToDownloads(requireContext())
                Toast.makeText(requireContext(), "日志已保存至: $displayPath", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(requireContext(), "保存日志失败: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }

        view.findViewById<Button>(R.id.btnCopyLog).setOnClickListener {
            runCatching {
                val report = DiagnosticLog.buildFullReport(requireContext())
                val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("XiaobaoDesk-Log", report))
                Toast.makeText(requireContext(), "诊断日志已复制到剪贴板，可直接粘贴发给微信", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(requireContext(), "复制日志失败: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }

        view.findViewById<Button>(R.id.btnShareLog).setOnClickListener {
            runCatching {
                val ctx = requireContext()
                val (_, shareFile) = DiagnosticLog.saveReportToDownloads(ctx)
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", shareFile)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "XiaobaoDesk 诊断日志")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "分享诊断日志"))
            }.onFailure { err ->
                Toast.makeText(requireContext(), "分享日志失败: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::store.isInitialized && ::cgTouchMode.isInitialized) {
            bindFromStore()
        }
    }

    private fun bindFromStore() {
        bindingUi = true
        val s = store.load()
        cgTouchMode.check(
            if (normalizeTouchMode(s.defaultTouchMode) == "trackpad") {
                R.id.chipSetModeTrackpad
            } else {
                R.id.chipSetModeNativeTouch
            }
        )
        swLocalCursor.isChecked = s.localDynamicCursor
        swAutoHideToolbar.isChecked = s.autoHideToolbar
        val snappedSens = ((s.mouseSensitivity.coerceIn(0.5f, 3.0f) * 10f).toInt() / 10f)
        sliderMouseSens.value = snappedSens
        tvMouseSens.text = String.format(java.util.Locale.US, "%.1fx", snappedSens)
        when (normalizeResolutionTier(s.defaultResolution)) {
            "native" -> cgResolution.check(R.id.chipSetResNative)
            "480p" -> cgResolution.check(R.id.chipSetRes480p)
            "720p" -> cgResolution.check(R.id.chipSetRes720p)
            "2k" -> cgResolution.check(R.id.chipSetRes2k)
            else -> cgResolution.check(R.id.chipSetRes1080p)
        }
        when {
            s.defaultFps <= 30 -> cgFps.check(R.id.chipSetFps30)
            s.defaultFps <= 60 -> cgFps.check(R.id.chipSetFps60)
            s.defaultFps <= 90 -> cgFps.check(R.id.chipSetFps90)
            s.defaultFps <= 144 -> cgFps.check(R.id.chipSetFps144)
            else -> cgFps.check(R.id.chipSetFps200)
        }
        cgCodec.check(if (s.defaultCodec == "hevc") R.id.chipSetHevc else R.id.chipSetH264)
        sliderBitrate.value = s.defaultBitrateMbps.toFloat().coerceIn(2f, 32f)
        tvBitrate.text = "${sliderBitrate.value.toInt()} Mbps"
        swMute.isChecked = s.muteHostOnStream
        swPeripherals.isChecked = s.autoConnectPeripherals
        swIme.isChecked = s.autoShowIme
        swClip.isChecked = s.clipboardSync
        swPrivacy.isChecked = s.privacyScreenOnStream
        swAutoLock.isChecked = s.autoLockOnDisconnect
        bindingUi = false
    }
}
