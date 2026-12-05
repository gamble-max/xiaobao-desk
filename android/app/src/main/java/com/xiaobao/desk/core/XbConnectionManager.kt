package com.xiaobao.desk.core

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.StandardProtocolFamily
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class RemoteCursorState(
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val visible: Boolean = false
)

data class HostDisplayMode(
    val width: Int,
    val height: Int,
    val hz: Int
)

data class HostDisplayState(
    val width: Int = 0,
    val height: Int = 0,
    val hz: Int = 0,
    val scale: Int = 100,
    val modified: Boolean = false,
    val origWidth: Int = 0,
    val origHeight: Int = 0,
    val origScale: Int = 100,
    val modes: List<HostDisplayMode> = emptyList(),
    val scales: List<Int> = emptyList()
)

class XbConnectionManager(context: Context) {
    private val tag = "XbConnectionManager"
    private val appContext = context.applicationContext

    init {
        DiagnosticLog.init(appContext)
    }

    private val prefs = appContext.getSharedPreferences("xiaobao_desk_core", Context.MODE_PRIVATE)
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    val deviceId: String by lazy {
        prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }
    }

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _connectionPath = MutableStateFlow(ConnectionPath.NONE)
    val connectionPath: StateFlow<ConnectionPath> = _connectionPath.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _stats = MutableStateFlow<StreamStats?>(null)
    val stats: StateFlow<StreamStats?> = _stats.asStateFlow()

    private val _clipboardEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val clipboardEvents: SharedFlow<String> = _clipboardEvents.asSharedFlow()

    private val _imeHintEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 16)
    val imeHintEvents: SharedFlow<Boolean> = _imeHintEvents.asSharedFlow()

    private val _noticeEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val noticeEvents: SharedFlow<String> = _noticeEvents.asSharedFlow()

    private val _hostLocked = MutableStateFlow(false)
    val hostLocked: StateFlow<Boolean> = _hostLocked.asStateFlow()

    private val _remoteCursor = MutableStateFlow(RemoteCursorState())
    val remoteCursor: StateFlow<RemoteCursorState> = _remoteCursor.asStateFlow()

    private val _cursorShape = MutableStateFlow(CursorShapeState())
    val cursorShape: StateFlow<CursorShapeState> = _cursorShape.asStateFlow()

    private val _hostDisplayState = MutableStateFlow<HostDisplayState?>(null)
    val hostDisplayState: StateFlow<HostDisplayState?> = _hostDisplayState.asStateFlow()

    val videoDecoder = HardwareVideoDecoder()
    val audioPlayer = LowLatencyAudioPlayer()
    val terminalClient = TerminalClient { ch, payload -> sendFrame(ch, payload) }
    val fileTransferClient = FileTransferClient { ch, payload -> sendFrame(ch, payload) }

    private val writeLock = Any()
    private var activeSocket: SSLSocket? = null
    private var activeOut: OutputStream? = null
    private var activeIn: DataInputStream? = null
    private var connectJob: Job? = null
    private var currentConfig: ConnectionConfig? = null
    private val connectGeneration = AtomicLong(0L)
    private val activeDialSockets = Collections.synchronizedSet(mutableSetOf<Socket>())

    @Volatile
    private var manualDisconnect = true
    @Volatile
    private var streamEnabledActive = true
    @Volatile
    private var lastFrameRxElapsedMs = 0L
    @Volatile
    private var latestRttMs = 0L
    @Volatile
    private var minRttMs = 0L
    @Volatile
    private var currentAbrBitrateKbps = 0
    @Volatile
    private var lastPhysicalNetHandle: Long? = null
    @Volatile
    private var activeNetworkHandle: Long? = null
    private var registeredNetCallback: ConnectivityManager.NetworkCallback? = null

    private val pendingMovePayload = AtomicReference<ByteArray?>(null)
    private val moveFlushScheduled = AtomicBoolean(false)
    private val pendingRelDx = AtomicInteger(0)
    private val pendingRelDy = AtomicInteger(0)
    private val relFlushScheduled = AtomicBoolean(false)

    @Volatile
    private var udpFastActive = false
    @Volatile
    private var udpChannel: DatagramChannel? = null
    private var udpTargetAddr: InetAddress? = null
    private var udpTargetPort: Int = 0
    @Volatile
    private var udpTargetSockAddr: InetSocketAddress? = null
    private var udpSidBytes: ByteArray? = null
    private var udpKeySpec: SecretKeySpec? = null
    private val udpSeq = AtomicLong(0L)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val udpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var udpCipher: Cipher? = null
    private val udpHeaderBuf = ByteArray(20)
    private val udpNonceBuf = ByteArray(12)
    private val udpPendingMove = AtomicReference<ByteArray?>(null)
    private val udpMoveScheduled = AtomicBoolean(false)
    private val udpPendingRelDx = AtomicInteger(0)
    private val udpPendingRelDy = AtomicInteger(0)
    private val udpRelScheduled = AtomicBoolean(false)

    fun getCurrentConfig(): ConnectionConfig? = currentConfig

    fun isTerminalOnlySession(): Boolean = !streamEnabledActive || currentConfig?.startStreamOnConnect == false

    fun isConnectionStale(): Boolean {
        if (_connectionState.value != ConnectionState.CONNECTED) return true
        val staleMs = if (isTerminalOnlySession()) 12000L else 2500L
        return SystemClock.elapsedRealtime() - lastFrameRxElapsedMs > staleMs
    }

    fun connect(config: ConnectionConfig) {
        disconnect()
        val gen = connectGeneration.incrementAndGet()
        manualDisconnect = false
        streamEnabledActive = config.startStreamOnConnect
        currentConfig = config
        _lastError.value = null
        _connectionPath.value = ConnectionPath.NONE
        _connectionState.value = ConnectionState.CONNECTING
        latestRttMs = 0L
        minRttMs = 0L
        lastFrameRxElapsedMs = 0L
        registerNetworkCallback()

        DiagnosticLog.i(
            tag,
            "connect() start hub=${config.hubHost.ifBlank { "(none)" }}:${config.hubPort} " +
                "direct=${config.directHostOverride.ifBlank { "(none)" }} " +
                "hostId=${config.hostId} allowRelay=${config.allowRelay} " +
                "enc=${config.width}x${config.height}@${config.fps} codec=${config.codec} " +
                "hubFpLen=${config.hubCertSha256.length} hostFpLen=${config.hostCertSha256.length} pwdSet=${config.password.isNotEmpty()}"
        )

        connectJob = scope.launch {
            var attempt = 0
            while (!manualDisconnect && isActive && connectGeneration.get() == gen) {
                val activeCfg = currentConfig ?: config
                try {
                    establishSession(activeCfg)
                    DiagnosticLog.i(tag, "establishSession returned cleanly (attempt=$attempt)")
                    if (manualDisconnect || connectGeneration.get() != gen) break
                } catch (e: Exception) {
                    if (manualDisconnect || connectGeneration.get() != gen) break
                    val friendlyErr = diagnoseConnectionFailure(activeCfg, e)
                    DiagnosticLog.w(tag, "Session ended/failed (attempt=$attempt) | hint=$friendlyErr", e)
                    _lastError.value = friendlyErr
                } finally {
                    if (connectGeneration.get() == gen) {
                        closeActiveSocket()
                    }
                }

                if (manualDisconnect || !isActive || connectGeneration.get() != gen) break
                val maxAttempts = if (isDeterministicUnreachableLan(activeCfg)) 1 else 12
                attempt++
                if (attempt > maxAttempts) {
                    DiagnosticLog.e(tag, "Max reconnect attempts reached (attempt=$attempt, max=$maxAttempts), giving up")
                    if (connectGeneration.get() == gen) {
                        _connectionPath.value = ConnectionPath.NONE
                        _connectionState.value = ConnectionState.ERROR
                    }
                    break
                }
                if (connectGeneration.get() != gen) break
                _connectionPath.value = ConnectionPath.NONE
                _connectionState.value = ConnectionState.CONNECTING
                val backoffMs = when (attempt) {
                    1 -> 300L
                    2 -> 600L
                    3 -> 1000L
                    else -> minOf(3000L, 1000L + (attempt - 3) * 400L)
                }
                DiagnosticLog.i(tag, "Scheduling reconnect attempt=$attempt after ${backoffMs}ms")
                delay(backoffMs)
                if (connectGeneration.get() != gen) break
            }
        }
    }

    fun disconnect() {
        connectGeneration.incrementAndGet()
        manualDisconnect = true
        unregisterNetworkCallback()
        connectJob?.cancel()
        connectJob = null
        pendingMovePayload.set(null)
        moveFlushScheduled.set(false)
        closeAllDialSockets()
        closeActiveSocket()
        _connectionState.value = ConnectionState.DISCONNECTED
        _connectionPath.value = ConnectionPath.NONE
        _hostLocked.value = false
        _remoteCursor.value = RemoteCursorState()
        _cursorShape.value = CursorShapeState()
    }

    private fun registerNetworkCallback() {
        val cm = connectivityManager ?: return
        unregisterNetworkCallback()
        lastPhysicalNetHandle = findBestPhysicalNetwork()?.networkHandle
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (manualDisconnect || currentConfig == null) return
                val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                val isHighPriorityNet = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (isHighPriorityNet &&
                    activeNetworkHandle != null &&
                    network.networkHandle != activeNetworkHandle &&
                    _connectionState.value == ConnectionState.CONNECTED) {
                    scope.launch {
                        delay(1200L)
                        if (manualDisconnect || _connectionState.value != ConnectionState.CONNECTED) return@launch
                        val best = findBestPhysicalNetwork()
                        if (best != null && best.networkHandle == network.networkHandle && activeNetworkHandle != best.networkHandle) {
                            Log.i(tag, "Higher-priority physical network stabilized ($activeNetworkHandle -> ${best.networkHandle}), handing off")
                            lastPhysicalNetHandle = best.networkHandle
                            closeActiveSocket()
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                if (manualDisconnect || currentConfig == null) return
                if (activeNetworkHandle != null && network.networkHandle == activeNetworkHandle) {
                    Log.i(tag, "Active physical network lost (${network.networkHandle}), triggering fast handoff")
                    lastPhysicalNetHandle = findBestPhysicalNetwork()?.networkHandle
                    val state = _connectionState.value
                    if (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING || state == ConnectionState.AUTHENTICATING) {
                        scope.launch {
                            closeActiveSocket()
                        }
                    }
                }
            }
        }
        try {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, cb)
            registeredNetCallback = cb
        } catch (e: Exception) {
            Log.w(tag, "registerNetworkCallback failed", e)
        }
    }

    private fun unregisterNetworkCallback() {
        val cm = connectivityManager ?: return
        val cb = registeredNetCallback ?: return
        registeredNetCallback = null
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun checkPhysicalNetworkChanged() {
        if (manualDisconnect || currentConfig == null) return
        val bestHandle = findBestPhysicalNetwork()?.networkHandle
        if (bestHandle != null && bestHandle != lastPhysicalNetHandle) {
            Log.i(tag, "Physical network changed: $lastPhysicalNetHandle -> $bestHandle, triggering fast handoff")
            lastPhysicalNetHandle = bestHandle
            val state = _connectionState.value
            if (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING || state == ConnectionState.AUTHENTICATING) {
                scope.launch {
                    closeActiveSocket()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun findBestLanPhysicalNetwork(): Network? {
        val cm = connectivityManager ?: return null
        val networks = try {
            cm.allNetworks
        } catch (_: Exception) {
            return null
        }
        var bestNet: Network? = null
        var bestScore = -1
        for (net in networks) {
            val caps = try {
                cm.getNetworkCapabilities(net)
            } catch (_: Exception) {
                null
            } ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val transportScore = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 3
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 2
                else -> continue
            }
            val validatedBonus = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 10 else 0
            val score = validatedBonus + transportScore
            if (score > bestScore) {
                bestScore = score
                bestNet = net
            }
        }
        return bestNet
    }

    @Suppress("DEPRECATION")
    fun findBestPhysicalNetwork(): Network? {
        val cm = connectivityManager ?: return null
        val networks = try {
            cm.allNetworks
        } catch (_: Exception) {
            return null
        }
        var bestNet: Network? = null
        var bestScore = -1
        for (net in networks) {
            val caps = try {
                cm.getNetworkCapabilities(net)
            } catch (_: Exception) {
                null
            } ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue

            val transportScore = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 3
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 2
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                else -> 0
            }
            val validatedBonus = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 10 else 0
            val score = validatedBonus + transportScore
            if (score > bestScore) {
                bestScore = score
                bestNet = net
            }
        }
        return bestNet
    }

    private fun isFakeIp(addr: InetAddress): Boolean {
        val b = addr.address
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            return b0 == 198 && (b1 == 18 || b1 == 19)
        }
        if (b.size == 16) {
            return b[0] == 0xfd.toByte() &&
                b[1] == 0xfe.toByte() &&
                b[2] == 0xdc.toByte() &&
                b[3] == 0xba.toByte()
        }
        return false
    }

    private fun isVirtualLanHost(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower.endsWith(".ts.net") || lower.endsWith(".tailscale") || lower.endsWith(".zt")) {
            return true
        }
        if (lower.startsWith("fd7a:115c:a1e0:")) return true
        val parts = lower.split('.')
        if (parts.size == 4) {
            val b0 = parts[0].toIntOrNull()
            val b1 = parts[1].toIntOrNull()
            if (b0 == 100 && b1 != null && b1 in 64..127) {
                return true
            }
        }
        return false
    }

    private fun trackDialSocket(s: Socket) {
        activeDialSockets.add(s)
    }

    private fun untrackDialSocket(s: Socket) {
        activeDialSockets.remove(s)
    }

    private fun closeAllDialSockets() {
        val copy = synchronized(activeDialSockets) {
            val list = activeDialSockets.toList()
            activeDialSockets.clear()
            list
        }
        for (s in copy) {
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun isPrivateLanIpv4(addr: InetAddress): Boolean {
        if (addr !is Inet4Address) return false
        val b = addr.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 10 ||
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 192 && b1 == 168)
    }

    private fun isHotspotOrTetherInterface(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("ap_br") ||
            n.startsWith("swlan") ||
            n.startsWith("softap") ||
            n.startsWith("wlan_ap") ||
            n.startsWith("rndis") ||
            n.startsWith("usb") ||
            n.startsWith("bt-pan")
    }

    private fun hasActiveVpn(): Boolean {
        val cm = connectivityManager ?: return false
        val activeCaps = runCatching { cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } }.getOrNull()
        if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
        val networks = runCatching { cm.allNetworks }.getOrNull() ?: return false
        return networks.any { net ->
            runCatching { cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }.getOrNull() == true
        }
    }

    private fun hasWifiOrEthernet(): Boolean {
        val cm = connectivityManager ?: return false
        val networks = runCatching { cm.allNetworks }.getOrNull() ?: return false
        return networks.any { net ->
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: return@any false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        }
    }

    private fun findLocalSubnetInterfaceAddress(target: InetAddress): Pair<String, InetAddress>? {
        val nis = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        while (nis.hasMoreElements()) {
            val ni = nis.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            val n = ni.name.lowercase()
            if (n.contains("tun") || n.contains("ppp")) continue
            for (ia in ni.interfaceAddresses) {
                val localAddr = ia.address ?: continue
                if (target is Inet4Address && localAddr is Inet4Address) {
                    val prefixLen = ia.networkPrefixLength.toInt()
                    if (prefixLen in 1..30) {
                        val mask = -1 shl (32 - prefixLen)
                        val localInt = ByteBuffer.wrap(localAddr.address).int
                        val targetInt = ByteBuffer.wrap(target.address).int
                        if ((localInt and mask) == (targetInt and mask)) {
                            return ni.name to localAddr
                        }
                    }
                } else if (target is Inet6Address && localAddr is Inet6Address &&
                    isHotspotOrTetherInterface(ni.name) &&
                    isGlobalUnicastIpv6(target) &&
                    isGlobalUnicastIpv6(localAddr)
                ) {
                    val lb = localAddr.address
                    val tb = target.address
                    if ((0 until 8).all { lb[it] == tb[it] }) {
                        return ni.name to localAddr
                    }
                }
            }
        }
        return null
    }

    private fun extractConfiguredTargetHosts(config: ConnectionConfig): List<String> {
        val out = mutableListOf<String>()
        if (config.hubHost.isNotBlank()) {
            out.add(config.hubHost.trim())
        }
        if (config.directHostOverride.isNotBlank()) {
            val tokens = config.directHostOverride.split(',', ';', ' ', '\n', '\t')
            for (tok in tokens) {
                val ep = parseHostPort(tok, config.directPort) ?: continue
                if (ep.first.isNotBlank()) {
                    out.add(ep.first)
                }
            }
        }
        return out.distinct()
    }

    private fun isDeterministicUnreachableLan(config: ConnectionConfig): Boolean {
        val hosts = extractConfiguredTargetHosts(config)
        if (hosts.isEmpty()) return false
        if (hasWifiOrEthernet()) return false
        for (h in hosts) {
            if (!h.matches(LITERAL_IPV4_REGEX)) return false
            val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
            if (!isPrivateLanIpv4(addr)) return false
            if (findLocalSubnetInterfaceAddress(addr) != null) return false
        }
        return true
    }

    private fun diagnoseConnectionFailure(config: ConnectionConfig, err: Throwable): String {
        if (isDeterministicUnreachableLan(config)) {
            val targets = extractConfiguredTargetHosts(config).joinToString()
            return "目标为局域网内网地址 ($targets)，但手机未连接同一 Wi-Fi（当前为蜂窝/VPN 网络）。" +
                "请将手机连至同一 Wi-Fi 并关闭 VPN；若电脑连了手机热点，请在电脑端点击「刷新地址」后重新扫码；" +
                "跨网直连请确保两端开启公网 IPv6 或配置自建服务端"
        }
        if (hasActiveVpn() && (err is SSLHandshakeException || err.cause is java.io.EOFException)) {
            return "TLS 握手被断开（检测到手机开启了 VPN/代理，可能拦截了连接或目标不可达）。请暂时关闭 VPN 或将 XiaobaoDesk 加入代理分流白名单后重试"
        }
        return err.message ?: "Connection failed"
    }

    private fun resolveHostAddresses(host: String, physNet: Network?): Array<InetAddress> {
        if (physNet != null && !isVirtualLanHost(host)) {
            val physAddrs = runCatching {
                physNet.getAllByName(host).filterNot { isFakeIp(it) }.toTypedArray()
            }.getOrNull()
            if (!physAddrs.isNullOrEmpty()) {
                return physAddrs
            }
        }
        return InetAddress.getAllByName(host)
    }

    private fun closeUdpFastPath() {
        udpFastActive = false
        val ch = udpChannel
        udpChannel = null
        udpTargetAddr = null
        udpTargetPort = 0
        udpTargetSockAddr = null
        udpSidBytes = null
        udpKeySpec = null
        udpSeq.set(0L)
        udpPendingMove.set(null)
        udpMoveScheduled.set(false)
        udpPendingRelDx.set(0)
        udpPendingRelDy.set(0)
        udpRelScheduled.set(false)
        udpScope.launch {
            udpCipher = null
        }
        if (ch != null) {
            try {
                ch.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun closeActiveSocket() {
        closeUdpFastPath()
        val sockToClose: SSLSocket?
        val outToFlush: OutputStream?
        synchronized(writeLock) {
            sockToClose = activeSocket
            outToFlush = activeOut
            activeSocket = null
            activeOut = null
            activeIn = null
        }
        if (sockToClose != null) {
            try {
                sockToClose.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun expandDirectCandidates(raw: String, defaultPort: Int): List<Pair<String, Int>> {
        if (raw.isBlank()) return emptyList()
        val physNet = findBestPhysicalNetwork()
        val out = mutableListOf<Pair<String, Int>>()
        val tokens = raw.split(',', ';', ' ', '\n', '\t')
        for (tok in tokens) {
            val ep = parseHostPort(tok, defaultPort) ?: continue
            val (host, port) = ep
            val resolved = runCatching { resolveHostAddresses(host, physNet) }.getOrNull()
            if (resolved != null && resolved.isNotEmpty()) {
                for (addr in resolved) {
                    val ip = addr.hostAddress?.substringBefore('%')
                    if (!ip.isNullOrBlank()) {
                        out.add(ip to port)
                    }
                }
            } else {
                out.add(host to port)
            }
        }
        return out.distinct()
    }

    private fun establishSession(config: ConnectionConfig) {
        val effectiveAllowRelay = config.allowRelay
        val hostAuthMode = if (!config.startStreamOnConnect) "terminal" else ""
        val directCandidates = if (config.preferRelayOnly) emptyList() else expandDirectCandidates(config.directHostOverride, config.directPort)
        DiagnosticLog.i(tag, "establishSession directCandidates=${directCandidates.joinToString { "${it.first}:${it.second}" }.ifEmpty { "(none)" }} preferRelay=${config.preferRelayOnly}")

        // 0. Fast-path forced TLS Relay when requested for weak/restricted networks
        if (config.preferRelayOnly && config.hubHost.isNotBlank()) {
            val hubAuthSecret = config.hubSecret.ifEmpty { config.password }
            var relaySock: SSLSocket? = null
            try {
                relaySock = openPinnedTlsSocket(config.hubHost, config.hubPort, config.hubCertSha256, 8000)
                relaySock.soTimeout = 15000
                val relayIn = DataInputStream(BufferedInputStream(relaySock.inputStream, 64 * 1024))
                val relayOut = BufferedOutputStream(relaySock.outputStream, 64 * 1024)
                _connectionState.value = ConnectionState.AUTHENTICATING
                performAuthHandshake(relayIn, relayOut, hubAuthSecret, config.totpCode)
                val bindPayload = JSONObject().apply {
                    put("type", "relay_bind")
                    put("host_id", config.hostId)
                }.toString().toByteArray(Charsets.UTF_8)
                Protocol.writeFrame(relayOut, Protocol.CHANNEL_CTRL, bindPayload)
                while (true) {
                    val (ch, payload) = Protocol.readFrame(relayIn)
                    if (ch == Protocol.CHANNEL_CTRL) {
                        val obj = JSONObject(String(payload, Charsets.UTF_8))
                        when (obj.optString("type")) {
                            "relay_ready" -> break
                            "relay_err", "auth_err", "error" ->
                                throw IllegalStateException(obj.optString("reason", obj.optString("error", "Relay failed")))
                        }
                    }
                }
                performAuthHandshake(relayIn, relayOut, config.password, config.totpCode, mode = hostAuthMode)
                attachAndRunReader(relaySock, relayIn, relayOut, ConnectionPath.RELAY_HUB, config)
                return
            } catch (e: Exception) {
                try {
                    relaySock?.close()
                } catch (_: Exception) {
                }
                throw e
            }
        }

        // 1. Serverless Direct Mode (LAN / IPv6 / DDNS) when Hub is blank
        if (config.hubHost.isBlank()) {
            if (directCandidates.isEmpty()) {
                throw IllegalStateException("无服务端直连模式下请填写电脑局域网 IP / 公网 IPv6 / 域名地址")
            }
            _connectionState.value = ConnectionState.AUTHENTICATING
            val directResult = raceDirectEndpoints(directCandidates, config, config.hostCertSha256)
            if (directResult != null) {
                val (sock, inp, out, path) = directResult
                DiagnosticLog.i(tag, "Serverless direct winner path=$path remote=${sock.remoteSocketAddress}")
                attachAndRunReader(sock, inp, out, path, config)
                return
            }
            DiagnosticLog.w(tag, "Serverless direct failed for all ${directCandidates.size} candidate(s)")
            throw IllegalStateException("直连失败，请确认电脑端已启动且防火墙放行 TCP 21118 及证书指纹/密码正确")
        }

        // 2. Self-Hosted Hub Mode (with automatic direct + bidirectional hole-punching before relay)
        val hubSocket: SSLSocket
        val hubIn: DataInputStream
        val hubOut: BufferedOutputStream
        val candidates = directCandidates.toMutableList()
        val punchTargets = mutableListOf<Pair<String, Int>>()
        var resolvedHostId = config.hostId
        var resolvedHostCertSha = config.hostCertSha256
        val physNet = findBestPhysicalNetwork()
        val hubAuthSecret = config.hubSecret.ifEmpty { config.password }
        val punchSetup = discoverClientPunchSetup(
            physNet = physNet,
            hubHost = config.hubHost,
            hubPort = config.hubPort,
            hubCertSha256 = config.hubCertSha256,
            hubAuthSecret = hubAuthSecret,
            totpCode = config.totpCode
        )
        DiagnosticLog.i(
            tag,
            "Hub mode physNet=${physNet?.networkHandle ?: "none"} localPunchEps=${punchSetup.endpoints.joinToString().ifEmpty { "(none)" }}"
        )

        try {
            hubSocket = openPinnedTlsSocket(config.hubHost, config.hubPort, config.hubCertSha256, 5000)
            hubSocket.soTimeout = 10000
            hubIn = DataInputStream(BufferedInputStream(hubSocket.inputStream, 64 * 1024))
            hubOut = BufferedOutputStream(hubSocket.outputStream, 64 * 1024)
            DiagnosticLog.i(tag, "Hub TLS connected to ${hubSocket.remoteSocketAddress}")

            _connectionState.value = ConnectionState.AUTHENTICATING
            performAuthHandshake(hubIn, hubOut, hubAuthSecret, config.totpCode)
            DiagnosticLog.i(tag, "Hub auth_ok")

            val queryPayload = JSONObject().apply {
                put("type", "peer_query")
                put("host_id", config.hostId)
            }.toString().toByteArray(Charsets.UTF_8)
            Protocol.writeFrame(hubOut, Protocol.CHANNEL_CTRL, queryPayload)

            var awaitingPunchAnswer = false
            if (punchSetup.endpoints.isNotEmpty()) {
                val punchOffer = JSONObject().apply {
                    put("type", "punch_offer")
                    put("punch_id", UUID.randomUUID().toString())
                    put("host_id", config.hostId)
                    put("endpoints", JSONArray(punchSetup.endpoints))
                }.toString().toByteArray(Charsets.UTF_8)
                Protocol.writeFrame(hubOut, Protocol.CHANNEL_CTRL, punchOffer)
                awaitingPunchAnswer = true
            }

            var gotPeerEndpoints = false
            var gotPunchAnswer = !awaitingPunchAnswer
            val deadline = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadline && (!gotPeerEndpoints || !gotPunchAnswer)) {
                val (ch, payload) = Protocol.readFrame(hubIn)
                if (ch != Protocol.CHANNEL_CTRL) continue
                val obj = JSONObject(String(payload, Charsets.UTF_8))
                when (obj.optString("type")) {
                    "peer_endpoints" -> {
                        gotPeerEndpoints = true
                        resolvedHostId = obj.optString("host_id", "").ifEmpty { config.hostId }
                        resolvedHostCertSha = obj.optString("cert_sha256", "").ifEmpty { config.hostCertSha256 }
                        val arr = obj.optJSONArray("endpoints") ?: JSONArray()
                        for (i in 0 until arr.length()) {
                            parseHostPort(arr.optString(i), config.directPort)?.let { candidates.add(it) }
                        }
                        val obsTcp = obj.optString("observed_tcp", "").trim()
                        if (obsTcp.isNotEmpty()) {
                            parseHostPort(obsTcp, config.directPort)?.let { ep ->
                                candidates.add(ep)
                                punchTargets.add(ep)
                            }
                        }
                        val hostObsTcp = obj.optString("host_observed_tcp", "").trim()
                        if (hostObsTcp.isNotEmpty()) {
                            parseHostPort(hostObsTcp, config.directPort)?.let { ep ->
                                candidates.add(ep)
                                punchTargets.add(ep)
                            }
                        }
                        val samePubIp = obj.optBoolean("same_public_ip", false)
                        if (samePubIp) {
                            val pubEp = parseHostPort(hostObsTcp.ifEmpty { obsTcp }, config.directPort)
                            if (pubEp != null && pubEp.second in 1..65534) {
                                punchTargets.add(pubEp.first to (pubEp.second + 1))
                            }
                        }
                        val obsUdp = obj.optString("observed_udp", "").trim()
                        if (obsUdp.isNotEmpty()) {
                            parseHostPort(obsUdp, config.directPort)?.let { ep ->
                                punchTargets.add(ep)
                            }
                        }
                        DiagnosticLog.i(
                            tag,
                            "peer_endpoints found=${obj.optBoolean("found", false)} hostId=$resolvedHostId eps=${arr.length()} obsTcp=$obsTcp hostObsTcp=$hostObsTcp samePubIp=$samePubIp obsUdp=$obsUdp"
                        )
                    }
                    "punch_answer" -> {
                        gotPunchAnswer = true
                        val found = obj.optBoolean("found", false)
                        val arr = obj.optJSONArray("endpoints") ?: JSONArray()
                        if (found) {
                            val hid = obj.optString("host_id", "")
                            if (hid.isNotEmpty()) resolvedHostId = hid
                            val sha = obj.optString("cert_sha256", "")
                            if (sha.isNotEmpty()) resolvedHostCertSha = sha
                            for (i in 0 until arr.length()) {
                                parseHostPort(arr.optString(i), config.directPort)?.let { ep ->
                                    punchTargets.add(ep)
                                    candidates.add(ep)
                                }
                            }
                            val hostObsTcp = obj.optString("host_observed_tcp", "").trim()
                            if (hostObsTcp.isNotEmpty()) {
                                parseHostPort(hostObsTcp, config.directPort)?.let { ep ->
                                    candidates.add(ep)
                                    punchTargets.add(ep)
                                }
                            }
                            if (obj.optBoolean("same_public_ip", false) && hostObsTcp.isNotEmpty()) {
                                parseHostPort(hostObsTcp, config.directPort)?.let { ep ->
                                    if (ep.second in 1..65534) {
                                        punchTargets.add(ep.first to (ep.second + 1))
                                    }
                                }
                            }
                        }
                        DiagnosticLog.i(tag, "punch_answer found=$found punchEps=${arr.length()}")
                    }
                }
            }
            if (!gotPeerEndpoints || !gotPunchAnswer) {
                DiagnosticLog.w(tag, "Hub signaling timeout: gotPeerEndpoints=$gotPeerEndpoints gotPunchAnswer=$gotPunchAnswer")
            }
        } catch (hubErr: Exception) {
            punchSetup.close()
            DiagnosticLog.w(tag, "Hub signaling failed", hubErr)
            if (directCandidates.isNotEmpty()) {
                _connectionState.value = ConnectionState.AUTHENTICATING
                val directResult = raceDirectEndpoints(directCandidates, config, config.hostCertSha256)
                if (directResult != null) {
                    val (sock, inp, out, path) = directResult
                    DiagnosticLog.i(tag, "Fallback direct winner after hub err: path=$path remote=${sock.remoteSocketAddress}")
                    attachAndRunReader(sock, inp, out, path, config)
                    return
                }
            }
            throw hubErr
        }

        // Race direct P2P endpoints + bidirectional simultaneous TCPv6 hole punching + passive reverse accept
        val distinctCandidates = candidates.distinct()
        val distinctPunch = punchTargets.distinct()
        DiagnosticLog.i(
            tag,
            "Racing P2P candidates=${distinctCandidates.joinToString { "${it.first}:${it.second}" }.ifEmpty { "(none)" }} " +
                "punchTargets=${distinctPunch.joinToString { "${it.first}:${it.second}" }.ifEmpty { "(none)" }}"
        )
        val directResult = try {
            raceDirectAndPunchedEndpoints(
                distinctCandidates,
                distinctPunch,
                punchSetup,
                physNet,
                config,
                resolvedHostCertSha
            )
        } finally {
            punchSetup.close()
        }
        if (directResult != null) {
            val (sock, inp, out, path) = directResult
            DiagnosticLog.i(tag, "P2P race winner path=$path remote=${sock.remoteSocketAddress}")
            try {
                hubSocket.close()
            } catch (_: Exception) {
            }
            attachAndRunReader(sock, inp, out, path, config)
            return
        }

        if (!effectiveAllowRelay) {
            DiagnosticLog.w(tag, "All P2P/punch candidates failed and allowRelay=false; aborting before relay")
            try {
                hubSocket.close()
            } catch (_: Exception) {
            }
            throw IllegalStateException("直连与跨网打洞未连通（当前未启用中继）。同 Wi-Fi 下若路由器开启了 AP 隔离，可开热点直连；跨网直连请确保两端开启公网 IPv6 或配置自建服务端")
        }

        DiagnosticLog.i(tag, "P2P failed, attempting relay_bind hostId=$resolvedHostId")

        // Fallback to authenticated xb-hub TLS relay
        hubSocket.soTimeout = 15000
        val bindPayload = JSONObject().apply {
            put("type", "relay_bind")
            put("host_id", resolvedHostId)
        }.toString().toByteArray(Charsets.UTF_8)
        Protocol.writeFrame(hubOut, Protocol.CHANNEL_CTRL, bindPayload)

        while (true) {
            val (ch, payload) = Protocol.readFrame(hubIn)
            if (ch == Protocol.CHANNEL_CTRL) {
                val obj = JSONObject(String(payload, Charsets.UTF_8))
                when (obj.optString("type")) {
                    "relay_ready" -> break
                    "relay_err", "auth_err", "error" ->
                        throw IllegalStateException(obj.optString("reason", obj.optString("error", "Relay failed")))
                }
            }
        }

        performAuthHandshake(hubIn, hubOut, config.password, config.totpCode, mode = hostAuthMode)
        attachAndRunReader(hubSocket, hubIn, hubOut, ConnectionPath.RELAY_HUB, config)
    }

    private data class DirectWinner(
        val socket: SSLSocket,
        val input: DataInputStream,
        val output: OutputStream,
        val path: ConnectionPath
    )

    private data class ClientPunchSetup(
        val localIp6: InetAddress?,
        val simPort6: Int,
        val revServer6: ServerSocket?,
        val revPort6: Int,
        val localIp4: InetAddress?,
        val simPort4: Int,
        val revServer4: ServerSocket?,
        val revPort4: Int,
        val endpoints: List<String>
    ) {
        fun close() {
            try {
                revServer6?.close()
            } catch (_: Exception) {
            }
            try {
                revServer4?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun isGlobalUnicastIpv6(addr: InetAddress): Boolean {
        if (addr !is Inet6Address) return false
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress) {
            return false
        }
        val b0 = addr.address[0].toInt() and 0xFF
        // Global unicast 2000::/3 (covers 2408/2409/240e cellular & 2001/240x campus/home IPv6), exclude fd/fc/fe80
        return (b0 and 0xE0) == 0x20
    }

    private fun discoverClientPunchSetup(
        physNet: Network?,
        hubHost: String,
        hubPort: Int,
        hubCertSha256: String,
        hubAuthSecret: String,
        totpCode: String
    ): ClientPunchSetup {
        var chosenIp6: InetAddress? = null
        var chosenIp4: InetAddress? = null
        val cm = connectivityManager
        if (physNet != null && cm != null) {
            val lp = runCatching { cm.getLinkProperties(physNet) }.getOrNull()
            if (lp != null) {
                val addrs = lp.linkAddresses.mapNotNull { it.address }
                chosenIp6 = addrs.firstOrNull { isGlobalUnicastIpv6(it) }
                chosenIp4 = addrs.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !isFakeIp(it) }
            }
        }
        if (chosenIp6 == null || chosenIp4 == null) {
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements() && (chosenIp6 == null || chosenIp4 == null)) {
                    val ni = ifaces.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    val n = ni.name.lowercase()
                    if (n.contains("tun") || n.contains("ppp") || n.contains("rmnet_r")) continue
                    val addrs = ni.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val a = addrs.nextElement()
                        if (chosenIp6 == null && isGlobalUnicastIpv6(a)) {
                            chosenIp6 = a
                        } else if (chosenIp4 == null && a is Inet4Address && !a.isLoopbackAddress && !isFakeIp(a)) {
                            chosenIp4 = a
                        }
                    }
                }
            }
        }

        val eps = mutableListOf<String>()
        var simPort6 = 0
        var revServer6: ServerSocket? = null
        var revPort6 = 0
        val ip6Str = chosenIp6?.hostAddress?.substringBefore('%')
        if (chosenIp6 != null && !ip6Str.isNullOrBlank()) {
            runCatching {
                val s = Socket()
                s.reuseAddress = true
                physNet?.bindSocket(s)
                s.bind(InetSocketAddress(chosenIp6, 0))
                simPort6 = s.localPort
                s.close()
            }
            if (simPort6 > 0) {
                eps.add("[$ip6Str]:$simPort6")
            }

            runCatching {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.soTimeout = 2800
                ss.bind(InetSocketAddress(chosenIp6, 0))
                revServer6 = ss
                revPort6 = ss.localPort
            }
            if (revPort6 > 0 && revPort6 != simPort6) {
                eps.add("[$ip6Str]:$revPort6")
            }
        }

        var simPort4 = 0
        var revServer4: ServerSocket? = null
        var revPort4 = 0
        val ip4Str = chosenIp4?.hostAddress
        if (chosenIp4 != null && !ip4Str.isNullOrBlank()) {
            runCatching {
                val s4 = Socket()
                s4.reuseAddress = true
                physNet?.bindSocket(s4)
                s4.bind(InetSocketAddress(chosenIp4, 0))
                simPort4 = s4.localPort
                s4.close()
            }
            if (simPort4 > 0) {
                eps.add("$ip4Str:$simPort4")
            }

            runCatching {
                val ss4 = ServerSocket()
                ss4.reuseAddress = true
                ss4.soTimeout = 2800
                ss4.bind(InetSocketAddress(chosenIp4, 0))
                revServer4 = ss4
                revPort4 = ss4.localPort
            }
            if (revPort4 > 0 && revPort4 != simPort4) {
                eps.add("$ip4Str:$revPort4")
            }
        }

        // TCP punch reflection to discover external IPv4/TCP mapping for same-public-IP NAT traversal
        val reflectedTcp = reflectTcpPunchEndpoint(
            physNet = physNet,
            chosenIp4 = chosenIp4,
            simPort4 = simPort4,
            hubHost = hubHost,
            hubPort = hubPort,
            hubCertSha256 = hubCertSha256,
            hubAuthSecret = hubAuthSecret,
            totpCode = totpCode
        )
        if (!reflectedTcp.isNullOrBlank() && !eps.contains(reflectedTcp)) {
            eps.add(reflectedTcp)
        }

        // UDP :21116 STUN-style reflection to discover external IPv4/UDP mapping
        if (hubHost.isNotBlank() && hubPort in 1..65535) {
            var stunSock: DatagramSocket? = null
            runCatching {
                val hubAddr = resolveHostAddresses(hubHost, physNet).firstOrNull()
                val physCaps = physNet?.let { runCatching { connectivityManager?.getNetworkCapabilities(it) }.getOrNull() }
                val isCellOnly = physCaps != null &&
                    physCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !physCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !physCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (hubAddr != null && !(isCellOnly && isPrivateLanIpv4(hubAddr))) {
                    val ds = DatagramSocket()
                    stunSock = ds
                    physNet?.bindSocket(ds)
                    ds.soTimeout = 450
                    val ping = JSONObject().apply {
                        put("type", "udp_ping")
                        put("ts", SystemClock.elapsedRealtime())
                    }.toString().toByteArray(Charsets.UTF_8)
                    ds.send(DatagramPacket(ping, ping.size, hubAddr, hubPort))
                    val rxBuf = ByteArray(1024)
                    val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
                    ds.receive(rxPkt)
                    val resp = JSONObject(String(rxPkt.data, 0, rxPkt.length, Charsets.UTF_8))
                    val observed = resp.optString("observed_addr", "").trim()
                    if (observed.isNotEmpty() && !eps.contains(observed)) {
                        eps.add(observed)
                    }
                }
            }
            try {
                stunSock?.close()
            } catch (_: Exception) {
            }
        }

        return ClientPunchSetup(chosenIp6, simPort6, revServer6, revPort6, chosenIp4, simPort4, revServer4, revPort4, eps)
    }

    private fun reflectTcpPunchEndpoint(
        physNet: Network?,
        chosenIp4: InetAddress?,
        simPort4: Int,
        hubHost: String,
        hubPort: Int,
        hubCertSha256: String,
        hubAuthSecret: String,
        totpCode: String
    ): String? {
        if (chosenIp4 == null || simPort4 <= 0 || hubHost.isBlank() || hubPort !in 1..65535 || hubCertSha256.isBlank()) {
            return null
        }
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            val hubAddr = resolveHostAddresses(hubHost, physNet).firstOrNull { it is Inet4Address } ?: return null
            val physCaps = physNet?.let { runCatching { connectivityManager?.getNetworkCapabilities(it) }.getOrNull() }
            val isCellOnly = physCaps != null &&
                physCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !physCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !physCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (isCellOnly && isPrivateLanIpv4(hubAddr)) return null

            raw = Socket()
            raw.reuseAddress = true
            physNet?.bindSocket(raw)
            raw.bind(InetSocketAddress(chosenIp4, simPort4))
            raw.connect(InetSocketAddress(hubAddr, hubPort), 850)
            raw.soTimeout = 850
            ssl = wrapPinnedTlsClient(raw, hubHost, hubPort, hubCertSha256)
            ssl.soTimeout = 850
            val inp = DataInputStream(BufferedInputStream(ssl.inputStream, 16 * 1024))
            val out = BufferedOutputStream(ssl.outputStream, 16 * 1024)
            val authOk = performAuthHandshake(inp, out, hubAuthSecret, totpCode)
            var observed = authOk.optString("observed_addr", "").trim()
            if (observed.isEmpty()) {
                val reflectReq = JSONObject().apply { put("type", "punch_reflect") }
                    .toString().toByteArray(Charsets.UTF_8)
                Protocol.writeFrame(out, Protocol.CHANNEL_CTRL, reflectReq)
                val (ch, payload) = Protocol.readFrame(inp)
                if (ch == Protocol.CHANNEL_CTRL) {
                    val obj = JSONObject(String(payload, Charsets.UTF_8))
                    if (obj.optString("type") == "punch_reflect") {
                        observed = obj.optString("observed_addr", "").trim()
                    }
                }
            }
            observed.ifEmpty { null }
        } catch (_: Exception) {
            null
        } finally {
            try {
                ssl?.close() ?: raw?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun raceDirectAndPunchedEndpoints(
        candidates: List<Pair<String, Int>>,
        punchTargets: List<Pair<String, Int>>,
        punchSetup: ClientPunchSetup,
        physNet: Network?,
        config: ConnectionConfig,
        hostCertSha256: String
    ): DirectWinner? {
        val v6PunchTargets = punchTargets.filter { (h, _) ->
            runCatching { InetAddress.getByName(h) is Inet6Address }.getOrDefault(false)
        }
        val v4PunchTargets = punchTargets.filter { (h, _) ->
            runCatching { InetAddress.getByName(h) is Inet4Address }.getOrDefault(false)
        }
        val workerCount = candidates.size +
            (if (punchSetup.localIp6 != null && punchSetup.simPort6 > 0) v6PunchTargets.size else 0) +
            (if (punchSetup.localIp4 != null && punchSetup.simPort4 > 0) v4PunchTargets.size else 0) +
            (if (punchSetup.revServer6 != null) 1 else 0) +
            (if (punchSetup.revServer4 != null) 1 else 0)
        if (workerCount == 0) return null

        val winner = AtomicReference<DirectWinner?>(null)
        val authClaimed = AtomicBoolean(false)
        val remaining = java.util.concurrent.atomic.AtomicInteger(workerCount)
        val doneLatch = CountDownLatch(1)

        // 1. Standard direct connect workers
        for ((host, port) in candidates) {
            Thread {
                var sock: SSLSocket? = null
                var claimed = false
                try {
                    sock = openPinnedTlsSocket(host, port, hostCertSha256, 2200)
                    if (!authClaimed.compareAndSet(false, true)) {
                        sock.close()
                        return@Thread
                    }
                    claimed = true
                    val inp = DataInputStream(BufferedInputStream(sock.inputStream, 64 * 1024))
                    val out = BufferedOutputStream(sock.outputStream, 64 * 1024)
                    val authMode = if (!config.startStreamOnConnect) "terminal" else ""
                    performAuthHandshake(inp, out, config.password, config.totpCode, mode = authMode)
                    val isIpv6 = sock.inetAddress is Inet6Address
                    val path = if (isIpv6) ConnectionPath.DIRECT_IPV6 else ConnectionPath.DIRECT_LAN
                    val candidate = DirectWinner(sock, inp, out, path)
                    if (winner.compareAndSet(null, candidate)) {
                        doneLatch.countDown()
                    } else {
                        sock.close()
                    }
                } catch (e: Exception) {
                    if (winner.get() == null) {
                        DiagnosticLog.w(tag, "Direct candidate $host:$port failed", e)
                    }
                    if (claimed) authClaimed.set(false)
                    try {
                        sock?.close()
                    } catch (_: Exception) {
                    }
                } finally {
                    if (remaining.decrementAndGet() <= 0) {
                        doneLatch.countDown()
                    }
                }
            }.start()
        }

        // 2. Simultaneous TCPv6 Open workers (crosses stateful campus/ISP firewalls)
        val myIp6 = punchSetup.localIp6
        if (myIp6 != null && punchSetup.simPort6 > 0) {
            for ((pcHost, pcPort) in v6PunchTargets) {
                Thread {
                    try {
                        val deadline = SystemClock.elapsedRealtime() + 2400L
                        while (winner.get() == null && !authClaimed.get() && SystemClock.elapsedRealtime() < deadline) {
                            var raw: Socket? = null
                            var ssl: SSLSocket? = null
                            var claimed = false
                            try {
                                raw = Socket()
                                raw.reuseAddress = true
                                physNet?.bindSocket(raw)
                                raw.bind(InetSocketAddress(myIp6, punchSetup.simPort6))
                                raw.connect(InetSocketAddress(InetAddress.getByName(pcHost), pcPort), 500)
                                ssl = wrapPinnedTlsClient(raw, pcHost, pcPort, hostCertSha256)
                                if (!authClaimed.compareAndSet(false, true)) {
                                    ssl.close()
                                    break
                                }
                                claimed = true
                                val inp = DataInputStream(BufferedInputStream(ssl.inputStream, 64 * 1024))
                                val out = BufferedOutputStream(ssl.outputStream, 64 * 1024)
                                performAuthHandshake(inp, out, config.password, config.totpCode)
                                val candidate = DirectWinner(ssl, inp, out, ConnectionPath.DIRECT_IPV6)
                                if (winner.compareAndSet(null, candidate)) {
                                    Log.i(tag, "Simultaneous TCPv6 punch succeeded to [$pcHost]:$pcPort")
                                    doneLatch.countDown()
                                    break
                                } else {
                                    ssl.close()
                                    break
                                }
                            } catch (_: Exception) {
                                if (claimed) authClaimed.set(false)
                                try {
                                    ssl?.close() ?: raw?.close()
                                } catch (_: Exception) {
                                }
                            }
                            Thread.sleep(140)
                        }
                    } finally {
                        if (remaining.decrementAndGet() <= 0) {
                            doneLatch.countDown()
                        }
                    }
                }.start()
            }
        }

        // 2b. Simultaneous TCPv4 Open workers
        val myIp4 = punchSetup.localIp4
        if (myIp4 != null && punchSetup.simPort4 > 0) {
            for ((pcHost, pcPort) in v4PunchTargets) {
                Thread {
                    try {
                        val deadline = SystemClock.elapsedRealtime() + 2400L
                        while (winner.get() == null && !authClaimed.get() && SystemClock.elapsedRealtime() < deadline) {
                            var raw: Socket? = null
                            var ssl: SSLSocket? = null
                            var claimed = false
                            try {
                                val rawSock = Socket()
                                raw = rawSock
                                rawSock.reuseAddress = true
                                physNet?.bindSocket(rawSock)
                                rawSock.bind(InetSocketAddress(myIp4, punchSetup.simPort4))
                                rawSock.connect(InetSocketAddress(InetAddress.getByName(pcHost), pcPort), 500)
                                val sslSock = wrapPinnedTlsClient(rawSock, pcHost, pcPort, hostCertSha256)
                                ssl = sslSock
                                if (!authClaimed.compareAndSet(false, true)) {
                                    sslSock.close()
                                    break
                                }
                                claimed = true
                                val inp = DataInputStream(BufferedInputStream(sslSock.inputStream, 64 * 1024))
                                val out = BufferedOutputStream(sslSock.outputStream, 64 * 1024)
                                performAuthHandshake(inp, out, config.password, config.totpCode)
                                val candidate = DirectWinner(sslSock, inp, out, ConnectionPath.DIRECT_LAN)
                                if (winner.compareAndSet(null, candidate)) {
                                    Log.i(tag, "Simultaneous TCPv4 punch succeeded to $pcHost:$pcPort")
                                    doneLatch.countDown()
                                    break
                                } else {
                                    sslSock.close()
                                    break
                                }
                            } catch (_: Exception) {
                                if (claimed) authClaimed.set(false)
                                try {
                                    ssl?.close() ?: raw?.close()
                                } catch (_: Exception) {
                                }
                            }
                            Thread.sleep(140)
                        }
                    } finally {
                        if (remaining.decrementAndGet() <= 0) {
                            doneLatch.countDown()
                        }
                    }
                }.start()
            }
        }

        // 3. Passive reverse-accept worker (catches PC outbound SYN -> Phone ServerSocket)
        val revServer = punchSetup.revServer6
        if (revServer != null) {
            Thread {
                var raw: Socket? = null
                var ssl: SSLSocket? = null
                var claimed = false
                try {
                    val acceptedRaw = revServer.accept()
                    raw = acceptedRaw
                    val pinnedSsl = wrapPinnedTlsClient(acceptedRaw, "xb-host", punchSetup.revPort6, hostCertSha256)
                    ssl = pinnedSsl
                    if (!authClaimed.compareAndSet(false, true)) {
                        pinnedSsl.close()
                        return@Thread
                    }
                    claimed = true
                    val inp = DataInputStream(BufferedInputStream(pinnedSsl.inputStream, 64 * 1024))
                    val out = BufferedOutputStream(pinnedSsl.outputStream, 64 * 1024)
                    performAuthHandshake(inp, out, config.password, config.totpCode)
                    val candidate = DirectWinner(pinnedSsl, inp, out, ConnectionPath.DIRECT_IPV6)
                    if (winner.compareAndSet(null, candidate)) {
                        Log.i(tag, "Reverse TCPv6 direct accept succeeded from ${acceptedRaw.remoteSocketAddress}")
                        doneLatch.countDown()
                    } else {
                        pinnedSsl.close()
                    }
                } catch (_: Exception) {
                    if (claimed) authClaimed.set(false)
                    try {
                        ssl?.close() ?: raw?.close()
                    } catch (_: Exception) {
                    }
                } finally {
                    if (remaining.decrementAndGet() <= 0) {
                        doneLatch.countDown()
                    }
                }
            }.start()
        }

        // 3b. Passive IPv4 reverse-accept worker (catches PC outbound SYN -> Phone ServerSocket)
        val revServer4 = punchSetup.revServer4
        if (revServer4 != null) {
            Thread {
                var raw: Socket? = null
                var ssl: SSLSocket? = null
                var claimed = false
                try {
                    val acceptedRaw = revServer4.accept()
                    raw = acceptedRaw
                    val pinnedSsl = wrapPinnedTlsClient(acceptedRaw, "xb-host", punchSetup.revPort4, hostCertSha256)
                    ssl = pinnedSsl
                    if (!authClaimed.compareAndSet(false, true)) {
                        pinnedSsl.close()
                        return@Thread
                    }
                    claimed = true
                    val inp = DataInputStream(BufferedInputStream(pinnedSsl.inputStream, 64 * 1024))
                    val out = BufferedOutputStream(pinnedSsl.outputStream, 64 * 1024)
                    performAuthHandshake(inp, out, config.password, config.totpCode)
                    val candidate = DirectWinner(pinnedSsl, inp, out, ConnectionPath.DIRECT_LAN)
                    if (winner.compareAndSet(null, candidate)) {
                        Log.i(tag, "Reverse TCPv4 direct accept succeeded from ${acceptedRaw.remoteSocketAddress}")
                        doneLatch.countDown()
                    } else {
                        pinnedSsl.close()
                    }
                } catch (_: Exception) {
                    if (claimed) authClaimed.set(false)
                    try {
                        ssl?.close() ?: raw?.close()
                    } catch (_: Exception) {
                    }
                } finally {
                    if (remaining.decrementAndGet() <= 0) {
                        doneLatch.countDown()
                    }
                }
            }.start()
        }

        doneLatch.await(2500L, TimeUnit.MILLISECONDS)
        return winner.get()
    }

    private fun raceDirectEndpoints(
        candidates: List<Pair<String, Int>>,
        config: ConnectionConfig,
        hostCertSha256: String
    ): DirectWinner? {
        if (candidates.isEmpty()) return null
        val winner = AtomicReference<DirectWinner?>(null)
        val authClaimed = AtomicBoolean(false)
        val remaining = java.util.concurrent.atomic.AtomicInteger(candidates.size)
        val doneLatch = CountDownLatch(1)

        for ((host, port) in candidates) {
            Thread {
                var sock: SSLSocket? = null
                var claimed = false
                try {
                    sock = openPinnedTlsSocket(host, port, hostCertSha256, 2400)
                    if (!authClaimed.compareAndSet(false, true)) {
                        sock.close()
                        return@Thread
                    }
                    claimed = true
                    val inp = DataInputStream(BufferedInputStream(sock.inputStream, 64 * 1024))
                    val out = BufferedOutputStream(sock.outputStream, 64 * 1024)
                    val authMode = if (!config.startStreamOnConnect) "terminal" else ""
                    performAuthHandshake(inp, out, config.password, config.totpCode, mode = authMode)
                    val isIpv6 = sock.inetAddress is Inet6Address
                    val path = if (isIpv6) ConnectionPath.DIRECT_IPV6 else ConnectionPath.DIRECT_LAN
                    val candidate = DirectWinner(sock, inp, out, path)
                    if (winner.compareAndSet(null, candidate)) {
                        doneLatch.countDown()
                    } else {
                        sock.close()
                    }
                } catch (e: Exception) {
                    if (winner.get() == null) {
                        DiagnosticLog.w(tag, "Direct candidate $host:$port failed", e)
                    }
                    if (claimed) authClaimed.set(false)
                    try {
                        sock?.close()
                    } catch (_: Exception) {
                    }
                } finally {
                    if (remaining.decrementAndGet() <= 0) {
                        doneLatch.countDown()
                    }
                }
            }.start()
        }

        doneLatch.await(2600L, TimeUnit.MILLISECONDS)
        return winner.get()
    }

    private fun attachAndRunReader(
        socket: SSLSocket,
        inp: DataInputStream,
        out: OutputStream,
        path: ConnectionPath,
        config: ConnectionConfig
    ) {
        synchronized(writeLock) {
            activeSocket = socket
            activeIn = inp
            activeOut = out
            activeNetworkHandle = findBestPhysicalNetwork()?.networkHandle
        }
        lastFrameRxElapsedMs = SystemClock.elapsedRealtime()
        val isRelay = path == ConnectionPath.RELAY_HUB
        val isTermOnly = !config.startStreamOnConnect
        runCatching { socket.soTimeout = if (isTermOnly) 28000 else 8000 }
        val effectiveFps = if (isRelay) minOf(config.fps, 60) else config.fps.coerceIn(30, 200)
        var abrBitrateKbps = if (isRelay) minOf(config.bitrateKbps, 3500) else config.bitrateKbps
        currentAbrBitrateKbps = abrBitrateKbps

        _connectionPath.value = path
        _connectionState.value = ConnectionState.CONNECTED

        // Send initial encoder configuration (pure mirror mode)
        if (config.startStreamOnConnect) {
            sendStreamEnable(true)
            setEncoder(config.width, config.height, effectiveFps, abrBitrateKbps, config.codec)
        } else {
            sendStreamEnable(false)
        }

        val keepaliveJob = scope.launch {
            while (!manualDisconnect && _connectionState.value == ConnectionState.CONNECTED && isActive) {
                val termMode = !streamEnabledActive
                delay(if (termMode) 3000L else 1000L)
                if (manualDisconnect || _connectionState.value != ConnectionState.CONNECTED) break
                sendCtrl(JSONObject().apply {
                    put("type", "ping")
                    put("ts", SystemClock.elapsedRealtime())
                })
                val curStaleMs = if (termMode || !streamEnabledActive) 24000L else 4500L
                if (SystemClock.elapsedRealtime() - lastFrameRxElapsedMs > curStaleMs) {
                    Log.w(tag, "Keepalive timeout (>${curStaleMs}ms without RX), closing stale socket")
                    closeActiveSocket()
                    break
                }
            }
        }

        val abrJob = if (config.startStreamOnConnect) {
            scope.launch {
                val maxBitrate = if (isRelay) 8000 else config.bitrateKbps.coerceAtLeast(4000)
                val minBitrate = 1500
                while (!manualDisconnect && _connectionState.value == ConnectionState.CONNECTED && isActive) {
                    delay(5000L)
                    if (!streamEnabledActive) continue
                    val rtt = latestRttMs
                    val baseRtt = minRttMs
                    if (rtt <= 0L || baseRtt <= 0L) continue
                    val spikeThreshold = baseRtt + maxOf(55L, baseRtt / 2L)
                    if (rtt > spikeThreshold) {
                        val nextBitrate = (abrBitrateKbps * 70 / 100).coerceAtLeast(minBitrate)
                        if (nextBitrate != abrBitrateKbps) {
                            abrBitrateKbps = nextBitrate
                            currentAbrBitrateKbps = abrBitrateKbps
                            setEncoder(-1, -1, effectiveFps, abrBitrateKbps, config.codec)
                        }
                    } else if (rtt <= baseRtt + 20L && abrBitrateKbps < maxBitrate) {
                        val nextBitrate = (abrBitrateKbps * 115 / 100).coerceAtMost(maxBitrate)
                        if (nextBitrate != abrBitrateKbps) {
                            abrBitrateKbps = nextBitrate
                            currentAbrBitrateKbps = abrBitrateKbps
                            setEncoder(-1, -1, effectiveFps, abrBitrateKbps, config.codec)
                        }
                    }
                }
            }
        } else null

        try {
            while (!manualDisconnect && _connectionState.value == ConnectionState.CONNECTED) {
                val (channel, payload) = Protocol.readFrame(inp)
                lastFrameRxElapsedMs = SystemClock.elapsedRealtime()
                dispatchFrame(channel, payload, path, config.codec)
            }
        } finally {
            keepaliveJob.cancel()
            abrJob?.cancel()
        }
    }

    private fun dispatchFrame(channel: Byte, payload: ByteArray, path: ConnectionPath, codec: String) {
        when (channel) {
            Protocol.CHANNEL_CTRL -> {
                val obj = JSONObject(String(payload, Charsets.UTF_8))
                when (obj.optString("type")) {
                    "stats" -> {
                        val effectiveRtt = if (latestRttMs > 0L) latestRttMs else obj.optLong("rtt_ms", 0L)
                        _stats.value = StreamStats(
                            fps = obj.optInt("fps", 0),
                            bitrateKbps = obj.optInt("bitrate_kbps", currentAbrBitrateKbps),
                            rttMs = effectiveRtt,
                            path = path,
                            codec = obj.optString("codec", codec)
                        )
                    }
                    "ping" -> {
                        sendCtrl(JSONObject().put("type", "pong").put("ts", obj.optLong("ts", 0L)))
                    }
                    "pong" -> {
                        val ts = obj.optLong("ts", 0L)
                        if (ts > 0L) {
                            val sampleRtt = (SystemClock.elapsedRealtime() - ts).coerceAtLeast(1L)
                            val updatedRtt = if (latestRttMs <= 0L) {
                                sampleRtt
                            } else {
                                ((latestRttMs * 3L + sampleRtt * 5L) / 8L).coerceAtLeast(1L)
                            }
                            latestRttMs = updatedRtt
                            if (minRttMs <= 0L || updatedRtt < minRttMs) {
                                minRttMs = updatedRtt
                            }
                            val prev = _stats.value
                            _stats.value = StreamStats(
                                fps = prev?.fps ?: 0,
                                bitrateKbps = prev?.bitrateKbps ?: currentAbrBitrateKbps,
                                rttMs = updatedRtt,
                                path = path,
                                codec = prev?.codec ?: codec
                            )
                        }
                    }
                    "video_config", "media_ready" -> {
                        val vw = obj.optInt("width", 0)
                        val vh = obj.optInt("height", 0)
                        if (vw > 0 && vh > 0) {
                            videoDecoder.notifyStreamDimensions(vw, vh)
                        }
                    }
                    "clipboard" -> {
                        val txt = obj.optString("text", "")
                        if (txt.isNotEmpty()) _clipboardEvents.tryEmit(txt)
                    }
                    "ime_hint" -> {
                        if (obj.optBoolean("editing", false)) _imeHintEvents.tryEmit(true)
                    }
                    "lock_state" -> {
                        _hostLocked.value = obj.optBoolean("locked", false)
                    }
                    "display_state" -> {
                        val modesArr = obj.optJSONArray("modes")
                        val modes = ArrayList<HostDisplayMode>()
                        if (modesArr != null) {
                            for (i in 0 until modesArr.length()) {
                                val m = modesArr.optJSONObject(i) ?: continue
                                val mw = m.optInt("w", 0)
                                val mh = m.optInt("h", 0)
                                val mhz = m.optInt("hz", 60)
                                if (mw > 0 && mh > 0) modes.add(HostDisplayMode(mw, mh, mhz))
                            }
                        }
                        val scalesArr = obj.optJSONArray("scales")
                        val scales = ArrayList<Int>()
                        if (scalesArr != null) {
                            for (i in 0 until scalesArr.length()) {
                                val sc = scalesArr.optInt(i, 0)
                                if (sc > 0) scales.add(sc)
                            }
                        }
                        _hostDisplayState.value = HostDisplayState(
                            width = obj.optInt("width", 0),
                            height = obj.optInt("height", 0),
                            hz = obj.optInt("hz", 0),
                            scale = obj.optInt("scale", 100),
                            modified = obj.optBoolean("modified", false),
                            origWidth = obj.optInt("orig_width", 0),
                            origHeight = obj.optInt("orig_height", 0),
                            origScale = obj.optInt("orig_scale", 100),
                            modes = modes,
                            scales = scales
                        )
                    }
                    "cursor" -> {
                        _remoteCursor.value = RemoteCursorState(
                            x = obj.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f),
                            y = obj.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f),
                            visible = obj.optBoolean("v", false)
                        )
                    }
                    "udp_ready" -> {
                        val uPort = obj.optInt("port", 0)
                        val sidHex = obj.optString("sid", "").trim()
                        val keyHex = obj.optString("key", "").trim()
                        val remoteAddr = activeSocket?.inetAddress
                        if (path != ConnectionPath.RELAY_HUB &&
                            uPort in 1..65535 &&
                            sidHex.length == 16 &&
                            keyHex.length == 64 &&
                            remoteAddr != null
                        ) {
                            setupUdpFastPath(remoteAddr, uPort, sidHex, keyHex)
                        }
                    }
                    "cursor_shape" -> {
                        val vis = obj.optBoolean("visible", true)
                        if (!vis) {
                            _cursorShape.value = _cursorShape.value.copy(visible = false)
                        } else {
                            val b64 = obj.optString("bgra", "")
                            val cw = obj.optInt("w", 0)
                            val chh = obj.optInt("h", 0)
                            val hx = obj.optInt("hotX", 0)
                            val hy = obj.optInt("hotY", 0)
                            if (b64.isNotEmpty() && cw in 1..256 && chh in 1..256) {
                                val raw = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                                if (raw != null && raw.size == cw * chh * 4) {
                                    val pixels = IntArray(cw * chh)
                                    var idx = 0
                                    for (i in pixels.indices) {
                                        val b = raw[idx].toInt() and 0xFF
                                        val g = raw[idx + 1].toInt() and 0xFF
                                        val r = raw[idx + 2].toInt() and 0xFF
                                        val a = raw[idx + 3].toInt() and 0xFF
                                        pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
                                        idx += 4
                                    }
                                    val bmp = Bitmap.createBitmap(pixels, cw, chh, Bitmap.Config.ARGB_8888)
                                    _cursorShape.value = CursorShapeState(
                                        visible = true,
                                        w = cw,
                                        h = chh,
                                        hotX = hx.coerceIn(0, cw - 1),
                                        hotY = hy.coerceIn(0, chh - 1),
                                        bitmap = bmp
                                    )
                                }
                            } else {
                                _cursorShape.value = _cursorShape.value.copy(visible = true)
                            }
                        }
                    }
                    "notice", "error" -> {
                        val msg = obj.optString("message", "")
                        if (msg.isNotEmpty()) _noticeEvents.tryEmit(msg)
                    }
                }
            }

            Protocol.CHANNEL_VIDEO -> {
                if (payload.size < 9) return
                val ptsUs = ByteBuffer.wrap(payload, 0, 8).order(ByteOrder.BIG_ENDIAN).long
                val flags = payload[8].toInt() and 0xFF
                val nal = payload.copyOfRange(9, payload.size)
                videoDecoder.onVideoFrame(ptsUs, flags, nal)
            }

            Protocol.CHANNEL_AUDIO -> {
                if (payload.size < 11) return
                val bb = ByteBuffer.wrap(payload, 0, 11).order(ByteOrder.BIG_ENDIAN)
                val ptsUs = bb.long
                val sampleRateDiv100 = bb.short.toInt() and 0xFFFF
                val channels = bb.get().toInt() and 0xFF
                val pcm = payload.copyOfRange(11, payload.size)
                audioPlayer.onAudioFrame(ptsUs, sampleRateDiv100 * 100, channels, pcm)
            }

            Protocol.CHANNEL_TERM -> {
                if (payload.isEmpty()) return
                val subcmd = payload[0]
                val body = if (payload.size > 1) payload.copyOfRange(1, payload.size) else ByteArray(0)
                terminalClient.onTermFrame(subcmd, body)
            }

            Protocol.CHANNEL_FILE -> {
                if (payload.isEmpty()) return
                val subcmd = payload[0]
                val body = if (payload.size > 1) payload.copyOfRange(1, payload.size) else ByteArray(0)
                fileTransferClient.onFileFrame(subcmd, body)
            }
        }
    }

    private fun performAuthHandshake(
        inp: DataInputStream,
        out: OutputStream,
        password: String,
        totpCode: String,
        mode: String = ""
    ): JSONObject {
        val hello = JSONObject().apply {
            put("type", "hello")
            put("device_id", deviceId)
            put("role", "client")
        }.toString().toByteArray(Charsets.UTF_8)
        Protocol.writeFrame(out, Protocol.CHANNEL_CTRL, hello)

        while (true) {
            val (ch, payload) = Protocol.readFrame(inp)
            if (ch != Protocol.CHANNEL_CTRL) continue
            val obj = JSONObject(String(payload, Charsets.UTF_8))
            when (obj.optString("type")) {
                "challenge" -> {
                    val nonce = obj.getString("nonce")
                    val hmac = hmacSha256Hex(nonce, password)
                    val auth = JSONObject().apply {
                        put("type", "auth")
                        put("device_id", deviceId)
                        put("role", "client")
                        put("hmac", hmac)
                        if (mode.isNotEmpty()) {
                            put("mode", mode)
                        }
                        if (totpCode.isNotBlank()) {
                            put("totp", totpCode.trim())
                        }
                    }.toString().toByteArray(Charsets.UTF_8)
                    Protocol.writeFrame(out, Protocol.CHANNEL_CTRL, auth)
                }
                "auth_ok" -> return obj
                "auth_err" -> throw IllegalStateException(obj.optString("reason", "Authentication failed"))
            }
        }
    }

    private fun openPinnedTlsSocket(
        host: String,
        port: Int,
        expectedSha256: String,
        timeoutMs: Int
    ): SSLSocket {
        val physNet = if (!isVirtualLanHost(host)) findBestPhysicalNetwork() else null
        val rawSocket = connectSocketWithBypass(host, port, timeoutMs, physNet)
        return wrapPinnedTlsClient(rawSocket, host, port, expectedSha256)
    }

    private fun wrapPinnedTlsClient(
        rawSocket: Socket,
        host: String,
        port: Int,
        expectedSha256: String
    ): SSLSocket {
        val normalizedPin = expectedSha256.replace(":", "").replace(" ", "").trim().lowercase()
        if (normalizedPin.isEmpty()) {
            try { rawSocket.close() } catch (_: Exception) {}
            throw CertificateException("Missing TLS certificate SHA-256 fingerprint (fail-closed)")
        }
        if (!normalizedPin.matches(SHA256_HEX_REGEX)) {
            try { rawSocket.close() } catch (_: Exception) {}
            throw CertificateException("Invalid TLS certificate SHA-256 fingerprint format (expected 64 hex chars)")
        }
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) throw CertificateException("Empty server certificate chain")
                if (!normalizedPin.matches(SHA256_HEX_REGEX)) {
                    throw CertificateException("Missing or invalid TLS certificate SHA-256 fingerprint (fail-closed)")
                }
                val digest = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                val actual = digest.joinToString("") { "%02x".format(it) }
                if (actual != normalizedPin) {
                    throw CertificateException("TLS certificate SHA-256 mismatch")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslCtx = SSLContext.getInstance("TLS")
        sslCtx.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        rawSocket.tcpNoDelay = true
        val socket = sslCtx.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
        val supported = socket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        if (supported.isNotEmpty()) {
            socket.enabledProtocols = supported
        }
        trackDialSocket(socket)
        try {
            socket.startHandshake()
        } finally {
            untrackDialSocket(socket)
        }
        rawSocket.soTimeout = 4500
        return socket
    }

    private fun connectSocketWithBypass(
        host: String,
        port: Int,
        timeoutMs: Int,
        physNet: Network?
    ): Socket {
        val literalIp = if (host.matches(LITERAL_IPV4_REGEX) || host.contains(':')) {
            runCatching { InetAddress.getByName(host) }.getOrNull()
        } else {
            null
        }

        // Priority 1: Direct local subnet bind for Hotspot / USB tether (e.g. ap_br_wlan2)
        if (literalIp != null) {
            val localMatch = findLocalSubnetInterfaceAddress(literalIp)
            if (localMatch != null && (isHotspotOrTetherInterface(localMatch.first) || physNet == null)) {
                var hotspotSock: Socket? = null
                try {
                    hotspotSock = Socket()
                    trackDialSocket(hotspotSock)
                    hotspotSock.bind(InetSocketAddress(localMatch.second, 0))
                    hotspotSock.connect(InetSocketAddress(literalIp, port), timeoutMs)
                    untrackDialSocket(hotspotSock)
                    return hotspotSock
                } catch (e: Exception) {
                    hotspotSock?.let {
                        untrackDialSocket(it)
                        try { it.close() } catch (_: Exception) {}
                    }
                    Log.w(tag, "Hotspot/local subnet bind failed on ${localMatch.first} for $host:$port: ${e.message}")
                }
            }
        }

        val physCaps = physNet?.let { runCatching { connectivityManager?.getNetworkCapabilities(it) }.getOrNull() }
        val isCellularOnly = physCaps != null &&
            physCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !physCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !physCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

        // Priority 2: Physical network bypass (skip binding private LAN IPv4 directly onto cellular)
        if (physNet != null && !(isCellularOnly && literalIp != null && isPrivateLanIpv4(literalIp))) {
            var boundSock: Socket? = null
            try {
                val addrs = resolveHostAddresses(host, physNet)
                val targetAddr = addrs.firstOrNull() ?: InetAddress.getByName(host)
                boundSock = Socket()
                trackDialSocket(boundSock)
                physNet.bindSocket(boundSock)
                boundSock.connect(InetSocketAddress(targetAddr, port), timeoutMs)
                untrackDialSocket(boundSock)
                return boundSock
            } catch (e: Exception) {
                boundSock?.let {
                    untrackDialSocket(it)
                    try { it.close() } catch (_: Exception) {}
                }
                Log.w(tag, "Physical network bind/connect failed for $host:$port, falling back to default socket: ${e.message}")
            }
        }

        // Priority 3: Default system socket fallback
        val fallbackTimeout = if (isCellularOnly && literalIp != null && isPrivateLanIpv4(literalIp)) {
            minOf(timeoutMs, 1500)
        } else {
            timeoutMs
        }
        val fallbackSock = Socket()
        trackDialSocket(fallbackSock)
        return try {
            fallbackSock.connect(InetSocketAddress(InetAddress.getByName(host), port), fallbackTimeout)
            untrackDialSocket(fallbackSock)
            fallbackSock
        } catch (e: Exception) {
            untrackDialSocket(fallbackSock)
            try { fallbackSock.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun hmacSha256Hex(nonce: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(nonce.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        private val LITERAL_IPV4_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")

        fun parseHostPort(endpoint: String, defaultPort: Int): Pair<String, Int>? {
            val trimmed = endpoint.trim()
            if (trimmed.isEmpty()) return null
            return if (trimmed.startsWith("[")) {
                val endBracket = trimmed.indexOf(']')
                if (endBracket < 0) return null
                val host = trimmed.substring(1, endBracket)
                val port = if (endBracket + 1 < trimmed.length && trimmed[endBracket + 1] == ':') {
                    trimmed.substring(endBracket + 2).toIntOrNull() ?: defaultPort
                } else defaultPort
                host to port
            } else {
                val firstColon = trimmed.indexOf(':')
                val lastColon = trimmed.lastIndexOf(':')
                if (firstColon > 0 && firstColon == lastColon) {
                    val host = trimmed.substring(0, lastColon)
                    val port = trimmed.substring(lastColon + 1).toIntOrNull() ?: defaultPort
                    host to port
                } else {
                    trimmed to defaultPort
                }
            }
        }
    }

    fun sendFrame(channel: Byte, payload: ByteArray) {
        writeScope.launch {
            synchronized(writeLock) {
                val out = activeOut ?: return@synchronized
                try {
                    if (channel == Protocol.CHANNEL_INPUT) {
                        val pendingMove = pendingMovePayload.getAndSet(null)
                        if (pendingMove != null) {
                            Protocol.writeFrame(out, Protocol.CHANNEL_INPUT, pendingMove)
                        }
                        val udpMove = udpPendingMove.getAndSet(null)
                        if (udpMove != null) {
                            Protocol.writeFrame(out, Protocol.CHANNEL_INPUT, udpMove)
                        }
                        val relDx = pendingRelDx.getAndSet(0) + udpPendingRelDx.getAndSet(0)
                        val relDy = pendingRelDy.getAndSet(0) + udpPendingRelDy.getAndSet(0)
                        if (relDx != 0 || relDy != 0) {
                            val relBytes = JSONObject().apply {
                                put("type", "mouse_rel")
                                put("dx", relDx)
                                put("dy", relDy)
                            }.toString().toByteArray(Charsets.UTF_8)
                            Protocol.writeFrame(out, Protocol.CHANNEL_INPUT, relBytes)
                        }
                    }
                    Protocol.writeFrame(out, channel, payload)
                } catch (e: Exception) {
                    Log.w(tag, "sendFrame failed", e)
                }
            }
        }
    }

    private fun sendConflatedInput(payload: ByteArray) {
        pendingMovePayload.set(payload)
        if (moveFlushScheduled.compareAndSet(false, true)) {
            writeScope.launch {
                moveFlushScheduled.set(false)
                val moveBytes = pendingMovePayload.getAndSet(null) ?: return@launch
                synchronized(writeLock) {
                    val out = activeOut ?: return@synchronized
                    try {
                        Protocol.writeFrame(out, Protocol.CHANNEL_INPUT, moveBytes)
                    } catch (e: Exception) {
                        Log.w(tag, "sendConflatedInput failed", e)
                    }
                }
            }
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun buildUdpPacket(
        sid: ByteArray,
        key: SecretKeySpec,
        seq: Long,
        payload: ByteArray,
        cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding"),
        header: ByteArray = ByteArray(20),
        nonce: ByteArray = ByteArray(12)
    ): ByteArray {
        header[0] = 'X'.code.toByte()
        header[1] = 'B'.code.toByte()
        header[2] = 'U'.code.toByte()
        header[3] = '1'.code.toByte()
        System.arraycopy(sid, 0, header, 4, 8)
        ByteBuffer.wrap(header, 12, 8).order(ByteOrder.BIG_ENDIAN).putLong(seq)

        nonce.fill(0, 0, 4)
        System.arraycopy(header, 12, nonce, 4, 8)

        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(header)
        val ct = cipher.doFinal(payload)

        val pkt = ByteArray(20 + ct.size)
        System.arraycopy(header, 0, pkt, 0, 20)
        System.arraycopy(ct, 0, pkt, 20, ct.size)
        return pkt
    }

    private fun setupUdpFastPath(addr: InetAddress, port: Int, sidHex: String, keyHex: String) {
        closeUdpFastPath()
        runCatching {
            val sid = hexToBytes(sidHex)
            val key = hexToBytes(keyHex)
            if (sid.size != 8 || key.size != 32) return
            val ch = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                DatagramChannel.open(
                    if (addr is Inet4Address) StandardProtocolFamily.INET else StandardProtocolFamily.INET6
                )
            } else {
                DatagramChannel.open()
            }
            val localMatch = findLocalSubnetInterfaceAddress(addr)
            if (localMatch != null && isHotspotOrTetherInterface(localMatch.first)) {
                ch.bind(InetSocketAddress(localMatch.second, 0))
            } else {
                val physNet = findBestPhysicalNetwork()
                val physCaps = physNet?.let { runCatching { connectivityManager?.getNetworkCapabilities(it) }.getOrNull() }
                val isCellOnly = physCaps != null &&
                    physCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !physCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !physCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (physNet != null && !(isCellOnly && isPrivateLanIpv4(addr))) {
                    runCatching { physNet.bindSocket(ch.socket()) }
                }
                ch.bind(null)
            }
            ch.configureBlocking(false)
            val targetSockAddr = InetSocketAddress(addr, port)
            val keySpec = SecretKeySpec(key, "AES")
            udpChannel = ch
            udpTargetAddr = addr
            udpTargetPort = port
            udpTargetSockAddr = targetSockAddr
            udpSidBytes = sid
            udpKeySpec = keySpec
            udpSeq.set(0L)
            udpFastActive = false

            scope.launch {
                var verified = false
                var selector: Selector? = null
                try {
                    val probeCipher = Cipher.getInstance("AES/GCM/NoPadding")
                    val probeHeader = ByteArray(20)
                    val probeNonce = ByteArray(12)
                    val probePayload = """{"type":"udp_probe"}""".toByteArray(Charsets.UTF_8)
                    val rxBuf = ByteBuffer.allocate(64)
                    selector = Selector.open()
                    ch.register(selector, SelectionKey.OP_READ)

                    for (attempt in 1..3) {
                        if (udpChannel !== ch) return@launch
                        val seq = udpSeq.incrementAndGet()
                        val pkt = buildUdpPacket(sid, keySpec, seq, probePayload, probeCipher, probeHeader, probeNonce)
                        ch.send(ByteBuffer.wrap(pkt), targetSockAddr)

                        val deadlineMs = SystemClock.elapsedRealtime() + 250L
                        while (udpChannel === ch) {
                            val remMs = deadlineMs - SystemClock.elapsedRealtime()
                            if (remMs <= 0L) break
                            val ready = selector.select(remMs)
                            if (ready <= 0) continue
                            selector.selectedKeys().clear()
                            rxBuf.clear()
                            ch.receive(rxBuf) ?: continue
                            rxBuf.flip()
                            if (rxBuf.remaining() >= 20 &&
                                rxBuf.get(0) == 'X'.code.toByte() &&
                                rxBuf.get(1) == 'B'.code.toByte() &&
                                rxBuf.get(2) == 'U'.code.toByte() &&
                                rxBuf.get(3) == 'A'.code.toByte()
                            ) {
                                var sidMatch = true
                                for (i in 0 until 8) {
                                    if (rxBuf.get(4 + i) != sid[i]) {
                                        sidMatch = false
                                        break
                                    }
                                }
                                if (sidMatch) {
                                    verified = true
                                    break
                                }
                            }
                        }
                        if (verified) break
                    }
                } catch (_: Exception) {
                } finally {
                    try {
                        selector?.close()
                    } catch (_: Exception) {
                    }
                }
                if (verified && udpChannel === ch) {
                    udpFastActive = true
                    DiagnosticLog.i(tag, "UDP fast-path verified & active -> ${addr.hostAddress}:$port")
                } else if (udpChannel === ch) {
                    DiagnosticLog.i(tag, "UDP fast-path probe timed out for ${addr.hostAddress}:$port; keeping TCP_NODELAY input")
                    closeUdpFastPath()
                }
            }
        }.onFailure {
            closeUdpFastPath()
        }
    }

    private fun sendUdpPayloadNow(payload: ByteArray) {
        if (!udpFastActive) return
        val ch = udpChannel ?: return
        val target = udpTargetSockAddr ?: return
        val sid = udpSidBytes ?: return
        val key = udpKeySpec ?: return
        if (sid.size != 8) return

        try {
            val cipher = udpCipher ?: Cipher.getInstance("AES/GCM/NoPadding").also { udpCipher = it }
            val seq = udpSeq.incrementAndGet()
            val pkt = buildUdpPacket(sid, key, seq, payload, cipher, udpHeaderBuf, udpNonceBuf)
            ch.send(ByteBuffer.wrap(pkt), target)
        } catch (e: Exception) {
            if (udpChannel === ch) {
                udpFastActive = false
            }
            Log.w(tag, "sendUdpFastInput failed: ${e.message}")
        }
    }

    private fun sendUdpConflatedMove(payload: ByteArray): Boolean {
        if (!udpFastActive || udpChannel == null || udpTargetSockAddr == null) return false
        udpPendingMove.set(payload)
        if (udpMoveScheduled.compareAndSet(false, true)) {
            udpScope.launch {
                udpMoveScheduled.set(false)
                val bytes = udpPendingMove.getAndSet(null) ?: return@launch
                sendUdpPayloadNow(bytes)
            }
        }
        return true
    }

    private fun sendUdpCoalescedRel(dx: Int, dy: Int): Boolean {
        if (!udpFastActive || udpChannel == null || udpTargetSockAddr == null) return false
        udpPendingRelDx.addAndGet(dx)
        udpPendingRelDy.addAndGet(dy)
        if (udpRelScheduled.compareAndSet(false, true)) {
            udpScope.launch {
                udpRelScheduled.set(false)
                val rdx = udpPendingRelDx.getAndSet(0)
                val rdy = udpPendingRelDy.getAndSet(0)
                if (rdx == 0 && rdy == 0) return@launch
                val relBytes = JSONObject().apply {
                    put("type", "mouse_rel")
                    put("dx", rdx)
                    put("dy", rdy)
                }.toString().toByteArray(Charsets.UTF_8)
                sendUdpPayloadNow(relBytes)
            }
        }
        return true
    }

    fun sendCtrl(json: JSONObject) {
        sendFrame(Protocol.CHANNEL_CTRL, json.toString().toByteArray(Charsets.UTF_8))
    }

    fun sendInput(json: JSONObject) {
        sendFrame(Protocol.CHANNEL_INPUT, json.toString().toByteArray(Charsets.UTF_8))
    }

    fun sendMouseMove(x: Float, y: Float) {
        val bytes = JSONObject().apply {
            put("type", "mouse_move")
            put("x", x.coerceIn(0f, 1f).toDouble())
            put("y", y.coerceIn(0f, 1f).toDouble())
        }.toString().toByteArray(Charsets.UTF_8)
        if (udpFastActive && sendUdpConflatedMove(bytes)) return
        sendConflatedInput(bytes)
    }

    fun sendMouseRel(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        if (udpFastActive && sendUdpCoalescedRel(dx, dy)) return
        pendingRelDx.addAndGet(dx)
        pendingRelDy.addAndGet(dy)
        if (relFlushScheduled.compareAndSet(false, true)) {
            writeScope.launch {
                relFlushScheduled.set(false)
                val rdx = pendingRelDx.getAndSet(0)
                val rdy = pendingRelDy.getAndSet(0)
                if (rdx == 0 && rdy == 0) return@launch
                val relBytes = JSONObject().apply {
                    put("type", "mouse_rel")
                    put("dx", rdx)
                    put("dy", rdy)
                }.toString().toByteArray(Charsets.UTF_8)
                synchronized(writeLock) {
                    val out = activeOut ?: return@synchronized
                    try {
                        Protocol.writeFrame(out, Protocol.CHANNEL_INPUT, relBytes)
                    } catch (e: Exception) {
                        Log.w(tag, "sendMouseRel failed", e)
                    }
                }
            }
        }
    }

    fun sendMouseButton(button: String, down: Boolean, x: Float? = null, y: Float? = null) {
        sendInput(JSONObject().apply {
            put("type", "mouse_btn")
            put("button", button)
            put("down", down)
            if (x != null && y != null) {
                put("x", x.coerceIn(0f, 1f).toDouble())
                put("y", y.coerceIn(0f, 1f).toDouble())
            }
        })
    }

    fun sendMouseClick(x: Float, y: Float, button: String = "left") {
        sendInput(JSONObject().apply {
            put("type", "mouse_click")
            put("x", x.coerceIn(0f, 1f).toDouble())
            put("y", y.coerceIn(0f, 1f).toDouble())
            put("button", button)
        })
    }

    fun sendMouseWheel(dx: Int, dy: Int, x: Float? = null, y: Float? = null) {
        sendInput(JSONObject().apply {
            put("type", "mouse_wheel")
            put("dx", dx)
            put("dy", dy)
            if (x != null && y != null) {
                put("x", x.coerceIn(0f, 1f).toDouble())
                put("y", y.coerceIn(0f, 1f).toDouble())
            }
        })
    }

    fun sendKey(vk: Int, scan: Int, down: Boolean, ext: Boolean = false) {
        sendInput(JSONObject().apply {
            put("type", "key")
            put("vk", vk)
            put("scan", scan)
            put("down", down)
            put("ext", ext)
        })
    }

    fun sendTouch(pointers: List<TouchPointer>) {
        val arr = JSONArray()
        var allMoves = pointers.isNotEmpty()
        for (p in pointers.take(10)) {
            if (p.action != "move") allMoves = false
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("action", p.action)
                put("x", p.x.coerceIn(0f, 1f).toDouble())
                put("y", p.y.coerceIn(0f, 1f).toDouble())
            })
        }
        val bytes = JSONObject().apply {
            put("type", "touch")
            put("pointers", arr)
        }.toString().toByteArray(Charsets.UTF_8)
        if (allMoves) {
            if (udpFastActive && sendUdpConflatedMove(bytes)) return
            sendConflatedInput(bytes)
        } else {
            sendFrame(Protocol.CHANNEL_INPUT, bytes)
        }
    }

    fun sendGamepad(buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int, lt: Int, rt: Int) {
        sendInput(JSONObject().apply {
            put("type", "gamepad")
            put("buttons", buttons)
            put("lx", lx)
            put("ly", ly)
            put("rx", rx)
            put("ry", ry)
            put("lt", lt)
            put("rt", rt)
        })
    }

    fun sendHostAction(cmd: String) {
        sendCtrl(JSONObject().apply {
            put("type", "desktop_action")
            put("cmd", cmd)
        })
    }

    fun sendUnlockHost(password: String) {
        sendCtrl(JSONObject().apply {
            put("type", "desktop_action")
            put("cmd", "unlock")
            put("password", password)
        })
    }

    fun sendStreamEnable(enable: Boolean) {
        streamEnabledActive = enable
        currentConfig = currentConfig?.copy(startStreamOnConnect = enable)
        synchronized(writeLock) {
            runCatching { activeSocket?.soTimeout = if (enable) 8000 else 28000 }
        }
        sendCtrl(JSONObject().apply {
            put("type", "stream_enable")
            put("enable", enable)
        })
    }

    fun sendPrivacyScreen(enable: Boolean) {
        sendCtrl(JSONObject().apply {
            put("type", "privacy_screen")
            put("enable", enable)
        })
    }

    fun sendClipboard(text: String) {
        sendCtrl(JSONObject().apply {
            put("type", "clipboard")
            put("text", text)
        })
    }

    fun sendText(text: String) {
        sendInput(JSONObject().apply {
            put("type", "text")
            put("text", text)
        })
    }

    fun setMuteHost(enable: Boolean) {
        sendCtrl(JSONObject().apply {
            put("type", "mute_host")
            put("enable", enable)
        })
    }

    fun setViewOnly(enable: Boolean) {
        sendCtrl(JSONObject().apply {
            put("type", "view_only")
            put("enable", enable)
        })
    }

    fun sendClientCursorMode(enable: Boolean) {
        sendCtrl(JSONObject().apply {
            put("type", "client_cursor")
            put("enable", enable)
        })
    }

    fun sendPreserveCursor(enable: Boolean) {
        sendCtrl(JSONObject().apply {
            put("type", "preserve_cursor")
            put("enable", enable)
        })
    }

    fun queryHostDisplay() {
        sendCtrl(JSONObject().apply {
            put("type", "display_config")
            put("action", "query")
        })
    }

    fun setHostDisplay(
        width: Int = 0,
        height: Int = 0,
        scale: Int = 0,
        matchAspect: Boolean = false,
        aspect: Double = 0.0
    ) {
        sendCtrl(JSONObject().apply {
            put("type", "display_config")
            put("action", "set")
            if (width > 0 && height > 0) {
                put("width", width)
                put("height", height)
            }
            if (scale > 0) {
                put("scale", scale)
            }
            if (matchAspect && aspect > 0.5) {
                put("match_aspect", true)
                put("aspect", aspect)
            }
        })
    }

    fun restoreHostDisplay() {
        sendCtrl(JSONObject().apply {
            put("type", "display_config")
            put("action", "restore")
        })
    }

    fun setHostRatioClarity(
        aspect: Double,
        targetHeight: Int,
        restoreOrigRatio: Boolean,
        fps: Int,
        bitrateKbps: Int,
        codec: String
    ) {
        val isRelay = _connectionPath.value == ConnectionPath.RELAY_HUB
        val clampedFps = if (isRelay) minOf(fps, 60) else fps.coerceIn(30, 200)
        val clampedBitrate = if (isRelay) minOf(bitrateKbps, 3500) else bitrateKbps
        sendCtrl(JSONObject().apply {
            put("type", "display_config")
            put("action", "set_ratio_clarity")
            put("aspect", aspect)
            put("target_height", targetHeight)
            put("restore_orig_ratio", restoreOrigRatio)
            put("fps", clampedFps)
            put("bitrate_kbps", clampedBitrate)
            put("codec", codec)
        })
    }

    fun setAutoLockOnDisconnect(enable: Boolean) {
        sendCtrl(JSONObject().apply {
            put("type", "auto_lock")
            put("enable", enable)
        })
    }

    fun setSuperScreen(width: Int, height: Int, hz: Int, enable: Boolean, migrateWindows: Boolean = true) {
        sendCtrl(JSONObject().apply {
            put("type", "set_superscreen")
            put("width", width)
            put("height", height)
            put("hz", hz)
            put("enable", enable)
            put("migrate_windows", migrateWindows)
        })
    }

    fun requestKeyframe() {
        sendCtrl(JSONObject().put("type", "request_keyframe"))
    }

    fun setEncoder(width: Int, height: Int, fps: Int, bitrateKbps: Int, codec: String) {
        val isRelay = _connectionPath.value == ConnectionPath.RELAY_HUB
        val clampedFps = if (isRelay) minOf(fps, 60) else fps.coerceIn(30, 200)
        val clampedBitrate = if (isRelay) minOf(bitrateKbps, 3500) else bitrateKbps
        sendCtrl(JSONObject().apply {
            put("type", "set_encoder")
            put("width", width)
            put("height", height)
            put("fps", clampedFps)
            put("bitrate_kbps", clampedBitrate)
            put("codec", codec)
        })
    }

    fun release() {
        disconnect()
        videoDecoder.release()
        audioPlayer.release()
        scope.coroutineContext.cancelChildren()
        writeScope.coroutineContext.cancelChildren()
        udpScope.coroutineContext.cancelChildren()
    }
}
