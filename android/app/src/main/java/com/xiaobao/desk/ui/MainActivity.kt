package com.xiaobao.desk.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.xiaobao.desk.R
import com.xiaobao.desk.core.ConnectionConfig
import com.xiaobao.desk.core.ConnectionPath
import com.xiaobao.desk.core.ConnectionState
import com.xiaobao.desk.core.PublicRelayShellClient
import com.xiaobao.desk.core.XbConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

class MainActivity : AppCompatActivity() {

    lateinit var connectionManager: XbConnectionManager
        private set

    lateinit var publicShellClient: PublicRelayShellClient
        private set

    var activeConfig: ConnectionConfig = ConnectionConfig()
        private set

    var activeProfileId: String? = null
        private set

    private lateinit var bottomNav: BottomNavigationView
    private lateinit var tvStatusBadge: TextView
    private lateinit var viewStatusDot: View
    private lateinit var topBar: LinearLayout

    private var isStreaming = false
    private var isTerminalFullscreen = false
    var pendingTerminalFullscreen = false
    var pendingPublicFallbackShell = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        connectionManager = XbConnectionManager(applicationContext)
        publicShellClient = PublicRelayShellClient(applicationContext)

        bottomNav = findViewById(R.id.bottomNav)
        tvStatusBadge = findViewById(R.id.tvConnectionBadge)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        topBar = tvStatusBadge.parent as LinearLayout
        val appVer = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "2.0.10"
        findViewById<TextView>(R.id.tvAppTitle).text = "XiaobaoDesk v$appVer"

        if (savedInstanceState == null) {
            showTabFragment(ConnectionFragment())
        }

        bottomNav.setOnItemSelectedListener { item ->
            if (isTerminalFullscreen && item.itemId != R.id.nav_terminal) {
                setTerminalFullscreen(false)
            }
            when (item.itemId) {
                R.id.nav_connect -> showTabFragment(ConnectionFragment())
                R.id.nav_terminal -> showTabFragment(TerminalFragment())
                R.id.nav_settings -> showTabFragment(SettingsFragment())
                else -> return@setOnItemSelectedListener false
            }
            true
        }

        lifecycleScope.launch {
            connectionManager.connectionState.collectLatest { state ->
                updateStatusBadge(state, connectionManager.connectionPath.value)
            }
        }
        lifecycleScope.launch {
            connectionManager.connectionPath.collectLatest { path ->
                updateStatusBadge(connectionManager.connectionState.value, path)
            }
        }

        handleImportIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleImportIntent(intent)
    }

    private fun handleImportIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "xiaobaodesk" || uri.host != "import") return
        intent.data = null

        val inlineData = uri.getQueryParameter("data")?.trim().orEmpty()
        if (inlineData.isNotEmpty()) {
            try {
                val profile = ConnectionProfile.fromImportDataParam(inlineData)
                ConnectionProfileStore(applicationContext).upsert(profile)
                Toast.makeText(this, "已离线导入配置: ${profile.name}", Toast.LENGTH_LONG).show()
                if (isStreaming) {
                    exitStreaming()
                }
                bottomNav.selectedItemId = R.id.nav_connect
                showTabFragment(ConnectionFragment())
                supportFragmentManager.executePendingTransactions()
                val frag = supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? ConnectionFragment
                frag?.reloadProfileOnly(profile)
            } catch (e: Exception) {
                Toast.makeText(this, "离线配置解析失败: ${e.message ?: "格式错误"}", Toast.LENGTH_LONG).show()
            }
            return
        }

        val claimUrl = uri.getQueryParameter("claim")?.trim().orEmpty()
        if (!claimUrl.startsWith("https://")) {
            Toast.makeText(this, "无效的导入链接", Toast.LENGTH_SHORT).show()
            return
        }

        Toast.makeText(this, "正在获取一次性配置...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val conn = (URL(claimUrl).openConnection() as HttpsURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    useCaches = false
                }
                val code = conn.responseCode
                if (code == 410) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "该一次性导入链接已失效（已被使用）", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                if (code != 200) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "导入失败: HTTP $code", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()

                val profile = ConnectionProfile.parseAndValidateImportJson(body)
                ConnectionProfileStore(applicationContext).upsert(profile)

                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "配置已自动导入！点击连接按钮即可开始远控", Toast.LENGTH_LONG).show()
                    if (isStreaming) {
                        exitStreaming()
                    }
                    bottomNav.selectedItemId = R.id.nav_connect
                    showTabFragment(ConnectionFragment())
                    supportFragmentManager.executePendingTransactions()
                    val frag = supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? ConnectionFragment
                    frag?.reloadProfileOnly(profile)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "导入出错: ${e.message ?: "网络异常"}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun updateStatusBadge(state: ConnectionState, path: ConnectionPath) {
        val pathTag = when (path) {
            ConnectionPath.DIRECT_IPV6 -> " [IPv6]"
            ConnectionPath.DIRECT_LAN -> " [LAN]"
            ConnectionPath.RELAY_HUB -> " [Relay]"
            ConnectionPath.NONE -> ""
        }
        when (state) {
            ConnectionState.DISCONNECTED -> {
                tvStatusBadge.text = getString(R.string.status_disconnected)
                viewStatusDot.background.setTint(getColor(R.color.xb_text_muted))
            }
            ConnectionState.CONNECTING, ConnectionState.AUTHENTICATING -> {
                tvStatusBadge.text = getString(R.string.status_connecting)
                viewStatusDot.background.setTint(getColor(R.color.xb_warning))
            }
            ConnectionState.CONNECTED -> {
                tvStatusBadge.text = getString(R.string.status_connected) + pathTag
                viewStatusDot.background.setTint(getColor(R.color.xb_success))
            }
            ConnectionState.ERROR -> {
                tvStatusBadge.text = "Error"
                viewStatusDot.background.setTint(getColor(R.color.xb_error))
            }
        }
    }

    private fun showTabFragment(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }

    fun setTerminalFullscreen(enable: Boolean) {
        isTerminalFullscreen = enable
        if (isStreaming) return
        topBar.visibility = if (enable) View.GONE else View.VISIBLE
        bottomNav.visibility = if (enable) View.GONE else View.VISIBLE
        setFullscreen(enable)
    }

    fun connectTerminalFallback(forceRelay: Boolean = false): Boolean {
        if (forceRelay) {
            return openPublicFallbackShell(autoFullscreen = true)
        }
        val store = ConnectionProfileStore(applicationContext)
        val profiles = store.loadAll()
        val p = activeProfileId?.let { id -> profiles.firstOrNull { it.id == id } } ?: profiles.firstOrNull()
        if (p == null || (p.hubAddress.isBlank() && p.directAddress.isBlank())) {
            Toast.makeText(this, "请先在连接页添加或配对一台电脑", Toast.LENGTH_SHORT).show()
            return false
        }
        val parsedHub = XbConnectionManager.parseHostPort(p.hubAddress.trim(), 21116)
        val hubHost = parsedHub?.first ?: ""
        val hubPort = parsedHub?.second ?: 21116
        val fp = p.certFingerprint.trim()
        val hostFp = p.hostCertFingerprint.trim().let {
            if (it.isNotEmpty() || hubHost.isNotEmpty()) it else fp
        }
        val prevCfg = connectionManager.getCurrentConfig()
        val cfg = ConnectionConfig(
            hubHost = hubHost,
            hubPort = hubPort,
            hubCertSha256 = fp.ifEmpty { hostFp },
            hubSecret = p.hubSecret,
            hostId = p.hostId.trim().ifEmpty { "default-host" },
            hostCertSha256 = hostFp,
            password = p.password,
            totpCode = prevCfg?.totpCode ?: activeConfig.totpCode,
            directHostOverride = p.directAddress.trim(),
            width = 1280,
            height = 720,
            fps = 30,
            bitrateKbps = 2000,
            codec = p.codec,
            superScreen = false,
            migrateWindows = false,
            startStreamOnConnect = false,
            allowRelay = false,
            preferRelayOnly = false
        )
        activeProfileId = p.id
        activeConfig = cfg
        connectionManager.connect(cfg)
        return true
    }

    fun openPublicFallbackShell(autoFullscreen: Boolean = true): Boolean {
        val store = ConnectionProfileStore(applicationContext)
        val profiles = store.loadAll()
        val p = activeProfileId?.let { id -> profiles.firstOrNull { it.id == id } } ?: profiles.firstOrNull()
        if (p == null) {
            Toast.makeText(this, "请先在连接页添加或配对一台电脑", Toast.LENGTH_SHORT).show()
            return false
        }
        val hostFp = p.hostCertFingerprint.trim().ifEmpty { p.certFingerprint.trim() }
        if (hostFp.isBlank() || p.password.isBlank()) {
            Toast.makeText(this, "该设备缺少主机指纹或密码，无法启用公共端到端加密通道", Toast.LENGTH_LONG).show()
            return false
        }
        activeProfileId = p.id
        if (connectionManager.connectionState.value != ConnectionState.CONNECTED || connectionManager.isConnectionStale()) {
            connectionManager.disconnect()
        }
        pendingPublicFallbackShell = true
        if (isStreaming) {
            exitStreaming()
        }
        if (bottomNav.selectedItemId == R.id.nav_terminal) {
            val termFrag = supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? TerminalFragment
            if (termFrag != null) {
                pendingPublicFallbackShell = false
                if (autoFullscreen) {
                    termFrag.enterFullscreenMode()
                }
                termFrag.startPublicFallbackShell()
                return true
            }
        }
        openTerminalTab(autoFullscreen = autoFullscreen)
        return true
    }

    fun switchStreamingToFallbackShell(forceRelay: Boolean) {
        val alive = !forceRelay &&
            connectionManager.connectionState.value == ConnectionState.CONNECTED &&
            !connectionManager.isConnectionStale()
        if (alive) {
            connectionManager.sendStreamEnable(false)
            openTerminalTab(autoFullscreen = true)
        } else {
            if (isStreaming) {
                exitStreaming()
            }
            openPublicFallbackShell(autoFullscreen = true)
        }
    }

    fun openTerminalTab(autoFullscreen: Boolean = false) {
        if (isStreaming) {
            exitStreaming()
        }
        pendingTerminalFullscreen = autoFullscreen
        if (bottomNav.selectedItemId == R.id.nav_terminal) {
            val termFrag = supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? TerminalFragment
            if (autoFullscreen && termFrag != null) {
                pendingTerminalFullscreen = false
                termFrag.enterFullscreenMode()
            }
        } else {
            bottomNav.selectedItemId = R.id.nav_terminal
        }
    }

    fun startStreaming(config: ConnectionConfig, profileId: String? = activeProfileId) {
        activeConfig = config
        activeProfileId = profileId
        isStreaming = true
        topBar.visibility = View.GONE
        bottomNav.visibility = View.GONE
        setFullscreen(true)

        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, StreamingFragment(), "STREAMING")
            .addToBackStack("STREAMING")
            .commit()
    }

    fun updateActiveConfig(config: ConnectionConfig) {
        activeConfig = config
    }

    fun exitStreaming() {
        if (!isStreaming) return
        isStreaming = false
        setFullscreen(false)
        topBar.visibility = View.VISIBLE
        bottomNav.visibility = View.VISIBLE
        if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStack()
        }
    }

    private fun setFullscreen(enable: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enable) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val streamFrag = supportFragmentManager.findFragmentByTag("STREAMING") as? StreamingFragment
        if (isStreaming && streamFrag != null && streamFrag.handleHardwareKeyEvent(event)) {
            return true
        }
        val termFrag = supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? TerminalFragment
        if (!isStreaming && termFrag != null && termFrag.handleHardwareKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val streamFrag = supportFragmentManager.findFragmentByTag("STREAMING") as? StreamingFragment
        if (isStreaming && streamFrag != null && streamFrag.handleGenericMotion(ev)) {
            return true
        }
        val termFrag = supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? TerminalFragment
        if (!isStreaming && termFrag != null && termFrag.handleGenericMotion(ev)) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && (isStreaming || isTerminalFullscreen)) {
            setFullscreen(true)
        }
        val streaming = supportFragmentManager.findFragmentByTag("STREAMING") as? StreamingFragment
        streaming?.onHostWindowFocusChanged(hasFocus)
    }

    override fun onBackPressed() {
        if (isStreaming) {
            val streamFrag = supportFragmentManager.findFragmentByTag("STREAMING") as? StreamingFragment
            if (streamFrag != null && streamFrag.handleBackPressed()) {
                return
            }
            exitStreaming()
            return
        }
        if (isTerminalFullscreen) {
            val termFrag = supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? TerminalFragment
            if (termFrag != null) {
                termFrag.exitFullscreenMode()
                return
            }
            setTerminalFullscreen(false)
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            publicShellClient.release()
            connectionManager.release()
        }
    }
}
