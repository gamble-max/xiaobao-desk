package com.xiaobao.desk.ui

import android.content.Context
import com.xiaobao.desk.core.normalizeResolutionTier
import com.xiaobao.desk.core.normalizeTouchMode

data class AppSettings(
    val defaultSuperScreen: Boolean = false,
    val defaultVirtualMouse: Boolean = false,
    val defaultTouchMode: String = "native_touch",
    val defaultResolution: String = "720p",
    val localDynamicCursor: Boolean = false,
    val defaultFps: Int = 30,
    val defaultCodec: String = "h264",
    val defaultBitrateMbps: Int = 6,
    val mouseSensitivity: Float = 1.2f,
    val secondaryScale: Float = 1.20f,
    val preserveHostCursor: Boolean = false,
    val migrateWindowsOnExtended: Boolean = false,
    val autoHideToolbar: Boolean = true,
    val muteHostOnStream: Boolean = true,
    val playStreamAudio: Boolean = true,
    val privacyScreenOnStream: Boolean = true,
    val autoLockOnDisconnect: Boolean = true,
    val autoConnectPeripherals: Boolean = true,
    val autoShowIme: Boolean = true,
    val clipboardSync: Boolean = true,
    val unlockConfigured: Boolean = false,
    val unlockPassword: String = ""
)

class AppSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("xb_app_settings", Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val savedTouchMode = prefs.getString("v6_defaultTouchMode", null)
        val touchMode = if (savedTouchMode != null) {
            normalizeTouchMode(savedTouchMode)
        } else {
            "native_touch"
        }
        return AppSettings(
            defaultSuperScreen = false,
            defaultVirtualMouse = touchMode == "trackpad",
            defaultTouchMode = touchMode,
            defaultResolution = normalizeResolutionTier(prefs.getString("v6_defaultResolution", "720p") ?: "720p"),
            localDynamicCursor = prefs.getBoolean("v8_localDynamicCursor", false),
            defaultFps = prefs.getInt("v6_defaultFps", 30).coerceIn(30, 200),
            defaultCodec = prefs.getString("v3_defaultCodec", "h264") ?: "h264",
            defaultBitrateMbps = prefs.getInt("v3_defaultBitrateMbps", 6).coerceIn(2, 32),
            mouseSensitivity = prefs.getFloat("v5_mouseSensitivity", 1.2f).coerceIn(0.5f, 3.0f),
            secondaryScale = 1.20f,
            preserveHostCursor = false,
            migrateWindowsOnExtended = false,
            autoHideToolbar = prefs.getBoolean("autoHideToolbar", true),
            muteHostOnStream = prefs.getBoolean("v6_muteHostOnStream", true),
            playStreamAudio = prefs.getBoolean("v3_playStreamAudio", true),
            privacyScreenOnStream = prefs.getBoolean("v6_privacyScreenOnStream", true),
            autoLockOnDisconnect = prefs.getBoolean("v6_autoLockOnDisconnect", true),
            autoConnectPeripherals = prefs.getBoolean("autoConnectPeripherals", true),
            autoShowIme = prefs.getBoolean("autoShowIme", true),
            clipboardSync = prefs.getBoolean("clipboardSync", true),
            unlockConfigured = prefs.getBoolean("v3_unlockConfigured", false),
            unlockPassword = prefs.getString("v3_unlockPassword", "") ?: ""
        )
    }

    fun save(s: AppSettings) {
        val touchMode = normalizeTouchMode(s.defaultTouchMode)
        val resolution = normalizeResolutionTier(s.defaultResolution)
        prefs.edit()
            .putBoolean("defaultVirtualMouse", touchMode == "trackpad")
            .putString("v6_defaultTouchMode", touchMode)
            .putString("v6_defaultResolution", resolution)
            .putBoolean("v8_localDynamicCursor", s.localDynamicCursor)
            .putInt("v6_defaultFps", s.defaultFps.coerceIn(30, 200))
            .putString("v3_defaultCodec", s.defaultCodec)
            .putInt("v3_defaultBitrateMbps", s.defaultBitrateMbps.coerceIn(2, 32))
            .putFloat("v5_mouseSensitivity", s.mouseSensitivity.coerceIn(0.5f, 3.0f))
            .putBoolean("autoHideToolbar", s.autoHideToolbar)
            .putBoolean("v6_muteHostOnStream", s.muteHostOnStream)
            .putBoolean("v3_playStreamAudio", s.playStreamAudio)
            .putBoolean("v6_privacyScreenOnStream", s.privacyScreenOnStream)
            .putBoolean("v6_autoLockOnDisconnect", s.autoLockOnDisconnect)
            .putBoolean("autoConnectPeripherals", s.autoConnectPeripherals)
            .putBoolean("autoShowIme", s.autoShowIme)
            .putBoolean("clipboardSync", s.clipboardSync)
            .putBoolean("v3_unlockConfigured", s.unlockConfigured)
            .putString("v3_unlockPassword", s.unlockPassword)
            .apply()
    }
}
