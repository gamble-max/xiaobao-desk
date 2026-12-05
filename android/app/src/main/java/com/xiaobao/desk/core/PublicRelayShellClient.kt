package com.xiaobao.desk.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class PublicShellState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

class PublicRelayShellClient(context: Context) {

    private val tag = "PublicRelayShell"
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val random = SecureRandom()

    private val brokers = listOf(
        Triple("broker.emqx.io", 8883, "公共加密 · EMQX"),
        Triple("broker.hivemq.com", 8883, "公共加密 · HiveMQ")
    )

    private val _state = MutableStateFlow(PublicShellState.DISCONNECTED)
    val state: StateFlow<PublicShellState> = _state.asStateFlow()

    private val _textFlow = MutableSharedFlow<String>(extraBufferCapacity = 128)
    val textFlow: SharedFlow<String> = _textFlow.asSharedFlow()

    private val _brokerLabel = MutableStateFlow("")
    val brokerLabel: StateFlow<String> = _brokerLabel.asStateFlow()

    private val _rttMs = MutableStateFlow(0L)
    val rttMs: StateFlow<Long> = _rttMs.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val writeLock = Any()
    private val sessionGen = AtomicLong(0L)
    private val clientSeq = AtomicLong(0L)

    @Volatile
    private var activeSocket: SSLSocket? = null
    @Volatile
    private var activeOut: OutputStream? = null
    @Volatile
    private var connectJob: Job? = null

    @Volatile
    private var activeSid: String = ""
    @Volatile
    private var activeC2hTopic: String = ""
    @Volatile
    private var activeH2cTopic: String = ""
    @Volatile
    private var activeKeySpec: SecretKeySpec? = null
    @Volatile
    private var openedConfirmed = false

    fun isActive(): Boolean {
        val s = _state.value
        return s == PublicShellState.CONNECTING || s == PublicShellState.CONNECTED
    }

    fun connectAndOpen(hostCertSha256: String, hostPassword: String, cols: Int, rows: Int) {
        val normFp = hostCertSha256.trim().replace(":", "").lowercase()
        if (normFp.isEmpty() || hostPassword.isEmpty()) {
            _lastError.value = "缺少主机指纹或密码，无法派生端到端密钥"
            _state.value = PublicShellState.ERROR
            return
        }

        disconnectInternal(sendClose = true)
        val gen = sessionGen.incrementAndGet()
        clientSeq.set(0L)
        openedConfirmed = false
        _lastError.value = null
        _rttMs.value = 0L
        _brokerLabel.value = "公共加密节点"
        _state.value = PublicShellState.CONNECTING

        val (topicId, keySpec) = deriveChannel(normFp, hostPassword)
        val c2h = "xbd1/$topicId/c2h"
        val h2c = "xbd1/$topicId/h2c"
        val sid = UUID.randomUUID().toString().replace("-", "").take(16)

        activeSid = sid
        activeC2hTopic = c2h
        activeH2cTopic = h2c
        activeKeySpec = keySpec

        connectJob = scope.launch {
            var connectedOnce = false
            var lastFailure: String? = null

            for ((host, port, label) in brokers) {
                if (sessionGen.get() != gen || !isActive) return@launch
                _brokerLabel.value = label
                var sock: SSLSocket? = null
                try {
                    DiagnosticLog.i(tag, "Dialing public MQTTS broker $host:$port")
                    sock = connectTlsSocket(host, port)
                    val input = DataInputStream(BufferedInputStream(sock.inputStream, 32768))
                    val out = sock.outputStream

                    synchronized(writeLock) {
                        activeSocket = sock
                        activeOut = out
                    }

                    // 1. MQTT CONNECT + CONNACK
                    val clientId = "xbd-a-" + UUID.randomUUID().toString().replace("-", "").take(10)
                    writePacket(out, buildConnectPacket(clientId, 45))
                    sock.soTimeout = 8000
                    val connack = readMqttPacket(input)
                    if ((connack.first.toInt() ushr 4) != 2 || connack.second.size < 2 || connack.second[1].toInt() != 0) {
                        throw IllegalStateException("MQTT CONNACK rejected")
                    }

                    // 2. MQTT SUBSCRIBE + SUBACK
                    writePacket(out, buildSubscribePacket(1, h2c))
                    var gotSuback = false
                    val subDeadline = SystemClock.elapsedRealtime() + 8000L
                    while (!gotSuback && SystemClock.elapsedRealtime() < subDeadline) {
                        val pkt = readMqttPacket(input)
                        val pt = (pkt.first.toInt() ushr 4) and 0x0F
                        if (pt == 9) {
                            gotSuback = true
                        } else if (pt == 3) {
                            handlePublishPacket(pkt.first, pkt.second, keySpec, h2c, sid)
                        }
                    }
                    if (!gotSuback) {
                        throw IllegalStateException("MQTT SUBACK timeout")
                    }

                    // 3. Send encrypted open command + wait up to 5s for host opened confirmation
                    sock.soTimeout = 95000
                    val readerJob = launch {
                        try {
                            while (sessionGen.get() == gen && isActive) {
                                val pkt = readMqttPacket(input)
                                val pt = (pkt.first.toInt() ushr 4) and 0x0F
                                if (pt == 3) {
                                    handlePublishPacket(pkt.first, pkt.second, keySpec, h2c, sid)
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }

                    sendOpenPacket(cols, rows)
                    val openDeadline = SystemClock.elapsedRealtime() + 5500L
                    var retriedOpen = false
                    while (!openedConfirmed && sessionGen.get() == gen && readerJob.isActive &&
                        SystemClock.elapsedRealtime() < openDeadline
                    ) {
                        if (!retriedOpen && SystemClock.elapsedRealtime() >= openDeadline - 3000L) {
                            retriedOpen = true
                            sendOpenPacket(cols, rows)
                        }
                        delay(80L)
                    }

                    if (!openedConfirmed) {
                        readerJob.cancel()
                        runCatching { sock.close() }
                        synchronized(writeLock) {
                            if (activeSocket === sock) {
                                activeSocket = null
                                activeOut = null
                            }
                        }
                        lastFailure = "$label 未收到电脑端响应（请确认电脑端 XiaobaoDesk 已启动且开启远程终端）"
                        continue
                    }

                    connectedOnce = true
                    _state.value = PublicShellState.CONNECTED
                    _lastError.value = null

                    val pingJob = launch {
                        while (sessionGen.get() == gen && isActive && readerJob.isActive) {
                            delay(25000L)
                            if (sessionGen.get() != gen) break
                            runCatching {
                                synchronized(writeLock) {
                                    activeOut?.let { o ->
                                        o.write(byteArrayOf((12 shl 4).toByte(), 0))
                                        o.flush()
                                    }
                                }
                            }
                            sendEncryptedEnvelope(
                                JSONObject().apply {
                                    put("op", "ping")
                                    put("sid", sid)
                                    put("t", System.currentTimeMillis())
                                }
                            )
                        }
                    }

                    // Initial RTT ping
                    sendEncryptedEnvelope(
                        JSONObject().apply {
                            put("op", "ping")
                            put("sid", sid)
                            put("t", System.currentTimeMillis())
                        }
                    )

                    readerJob.join()
                    pingJob.cancel()
                    break
                } catch (e: Exception) {
                    DiagnosticLog.w(tag, "Broker $host failed: ${e.message}")
                    lastFailure = "$label 连接失败: ${e.message ?: "网络异常"}"
                    runCatching { sock?.close() }
                    synchronized(writeLock) {
                        if (activeSocket === sock) {
                            activeSocket = null
                            activeOut = null
                        }
                    }
                }
            }

            if (sessionGen.get() == gen) {
                if (!connectedOnce) {
                    _lastError.value = lastFailure ?: "公共通道连接失败，请检查手机和电脑网络"
                    _state.value = PublicShellState.ERROR
                } else if (_state.value == PublicShellState.CONNECTED) {
                    _lastError.value = "公共加密会话已断开"
                    _state.value = PublicShellState.DISCONNECTED
                }
            }
        }
    }

    fun sendStdin(bytes: ByteArray) {
        if (bytes.isEmpty() || _state.value != PublicShellState.CONNECTED) return
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val env = JSONObject().apply {
            put("op", "in")
            put("sid", activeSid)
            put("d", b64)
            put("seq", clientSeq.incrementAndGet())
        }
        writeScope.launch {
            sendEncryptedEnvelope(env)
        }
    }

    fun resize(cols: Int, rows: Int) {
        if (_state.value != PublicShellState.CONNECTED) return
        val env = JSONObject().apply {
            put("op", "resize")
            put("sid", activeSid)
            put("cols", cols.coerceIn(20, 400))
            put("rows", rows.coerceIn(6, 150))
            put("seq", clientSeq.incrementAndGet())
        }
        writeScope.launch {
            sendEncryptedEnvelope(env)
        }
    }

    fun disconnect() {
        disconnectInternal(sendClose = true)
    }

    fun release() {
        disconnectInternal(sendClose = true)
        scope.coroutineContext.cancelChildren()
        writeScope.coroutineContext.cancelChildren()
    }

    private fun disconnectInternal(sendClose: Boolean) {
        sessionGen.incrementAndGet()
        if (sendClose && activeSid.isNotEmpty() && activeOut != null && activeKeySpec != null) {
            val closeSid = activeSid
            val closeTopic = activeC2hTopic
            val closeKey = activeKeySpec
            val outSnapshot = activeOut
            writeScope.launch {
                runCatching {
                    val plain = JSONObject().apply {
                        put("op", "close")
                        put("sid", closeSid)
                        put("seq", clientSeq.incrementAndGet())
                    }.toString().toByteArray(Charsets.UTF_8)
                    val sealed = sealJson(closeKey!!, closeTopic, plain)
                    val pkt = buildPublishPacket(closeTopic, sealed)
                    synchronized(writeLock) {
                        outSnapshot?.write(pkt)
                        outSnapshot?.write(byteArrayOf((14 shl 4).toByte(), 0))
                        outSnapshot?.flush()
                    }
                }
            }
        }
        connectJob?.cancel()
        connectJob = null
        synchronized(writeLock) {
            runCatching { activeSocket?.close() }
            activeSocket = null
            activeOut = null
        }
        activeSid = ""
        openedConfirmed = false
        _state.value = PublicShellState.DISCONNECTED
    }

    private fun sendOpenPacket(cols: Int, rows: Int) {
        val env = JSONObject().apply {
            put("op", "open")
            put("sid", activeSid)
            put("cols", cols.coerceIn(20, 400))
            put("rows", rows.coerceIn(6, 150))
            put("ts", System.currentTimeMillis() / 1000L)
            put("seq", clientSeq.incrementAndGet())
        }
        sendEncryptedEnvelope(env)
    }

    private fun sendEncryptedEnvelope(json: JSONObject) {
        val key = activeKeySpec ?: return
        val topic = activeC2hTopic
        if (topic.isEmpty()) return
        val sealed = sealJson(key, topic, json.toString().toByteArray(Charsets.UTF_8))
        val pkt = buildPublishPacket(topic, sealed)
        synchronized(writeLock) {
            val out = activeOut ?: return
            try {
                writePacket(out, pkt)
            } catch (e: Exception) {
                Log.w(tag, "publish failed: ${e.message}")
            }
        }
    }

    private fun handlePublishPacket(
        headerByte: Byte,
        body: ByteArray,
        keySpec: SecretKeySpec,
        expectedTopic: String,
        expectedSid: String
    ) {
        if (body.size < 2) return
        val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        var idx = 2 + topicLen
        if (idx > body.size) return
        val topic = String(body, 2, topicLen, Charsets.UTF_8)
        if (topic != expectedTopic) return
        val qos = (headerByte.toInt() ushr 1) and 0x03
        if (qos > 0) {
            if (idx + 2 > body.size) return
            idx += 2
        }
        if (body.size - idx < 28) return
        val cipherBytes = body.copyOfRange(idx, body.size)
        val plain = runCatching { openJson(keySpec, topic, cipherBytes) }.getOrNull() ?: return
        val obj = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull() ?: return
        val sid = obj.optString("sid", "")
        if (sid.isNotEmpty() && sid != expectedSid) return

        when (obj.optString("op", "")) {
            "opened" -> {
                openedConfirmed = true
                val hostName = obj.optString("host", "Windows PC")
                _textFlow.tryEmit("\r\n\u001B[32m[公共加密通道已就绪 · $hostName · ${_brokerLabel.value}]\u001B[0m\r\n")
            }
            "out" -> {
                val b64 = obj.optString("d", "")
                if (b64.isNotEmpty()) {
                    val decoded = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                    if (decoded != null && decoded.isNotEmpty()) {
                        _textFlow.tryEmit(String(decoded, Charsets.UTF_8))
                    }
                }
            }
            "pong" -> {
                val t = obj.optLong("t", 0L)
                if (t > 0L) {
                    val rtt = (System.currentTimeMillis() - t).coerceIn(1L, 30000L)
                    _rttMs.value = rtt
                }
            }
            "err" -> {
                val msg = obj.optString("msg", "远端错误")
                _lastError.value = msg
                _textFlow.tryEmit("\r\n\u001B[31m[远端错误] $msg\u001B[0m\r\n")
            }
            "closed" -> {
                val msg = obj.optString("msg", "会话结束")
                _textFlow.tryEmit("\r\n\u001B[33m[终端已关闭] $msg\u001B[0m\r\n")
            }
        }
    }

    private fun connectTlsSocket(host: String, port: Int): SSLSocket {
        val tlsFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(host, port), 5000)
            raw.tcpNoDelay = true
            val ssl = tlsFactory.createSocket(raw, host, port, true) as SSLSocket
            ssl.soTimeout = 8000
            ssl.startHandshake()
            return ssl
        } catch (primaryErr: Exception) {
            runCatching { raw.close() }
            val net = findPhysicalInternetNetwork() ?: throw primaryErr
            val boundSock = net.socketFactory.createSocket()
            try {
                boundSock.connect(InetSocketAddress(host, port), 5000)
                boundSock.tcpNoDelay = true
                val ssl = tlsFactory.createSocket(boundSock, host, port, true) as SSLSocket
                ssl.soTimeout = 8000
                ssl.startHandshake()
                return ssl
            } catch (e: Exception) {
                runCatching { boundSock.close() }
                throw primaryErr
            }
        }
    }

    private fun findPhysicalInternetNetwork(): android.net.Network? {
        val cm = connectivityManager ?: return null
        return runCatching {
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        }.getOrNull()
    }

    private fun deriveChannel(normFp: String, password: String): Pair<String, SecretKeySpec> {
        val md = MessageDigest.getInstance("SHA-256")
        val topicDigest = md.digest("xbdesk-pubshell-topic-v1:$normFp:$password".toByteArray(Charsets.UTF_8))
        val topicId = topicDigest.take(16).joinToString("") { "%02x".format(it) }
        md.reset()
        val keyBytes = md.digest("xbdesk-pubshell-e2e-v1:$normFp:$password".toByteArray(Charsets.UTF_8))
        return topicId to SecretKeySpec(keyBytes, "AES")
    }

    private fun sealJson(keySpec: SecretKeySpec, topic: String, plain: ByteArray): ByteArray {
        val iv = ByteArray(12)
        random.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        cipher.updateAAD(topic.toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(plain)
        return ByteArray(iv.size + ct.size).apply {
            System.arraycopy(iv, 0, this, 0, iv.size)
            System.arraycopy(ct, 0, this, iv.size, ct.size)
        }
    }

    private fun openJson(keySpec: SecretKeySpec, topic: String, raw: ByteArray): ByteArray {
        require(raw.size >= 28) { "payload too short" }
        val iv = raw.copyOfRange(0, 12)
        val ct = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        cipher.updateAAD(topic.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ct)
    }

    private fun writePacket(out: OutputStream, pkt: ByteArray) {
        out.write(pkt)
        out.flush()
    }

    private fun buildConnectPacket(clientId: String, keepAliveSec: Int): ByteArray {
        val body = ByteArrayOutputStream(64)
        writeUtf8(body, "MQTT")
        body.write(0x04) // 3.1.1
        body.write(0x02) // clean session
        body.write((keepAliveSec ushr 8) and 0xFF)
        body.write(keepAliveSec and 0xFF)
        writeUtf8(body, clientId)
        return frameMqttPacket(1 shl 4, body.toByteArray())
    }

    private fun buildSubscribePacket(packetId: Int, topic: String): ByteArray {
        val body = ByteArrayOutputStream(64)
        body.write((packetId ushr 8) and 0xFF)
        body.write(packetId and 0xFF)
        writeUtf8(body, topic)
        body.write(0x00)
        return frameMqttPacket((8 shl 4) or 0x02, body.toByteArray())
    }

    private fun buildPublishPacket(topic: String, payload: ByteArray): ByteArray {
        val topicBytes = topic.toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream(2 + topicBytes.size + payload.size)
        body.write((topicBytes.size ushr 8) and 0xFF)
        body.write(topicBytes.size and 0xFF)
        body.write(topicBytes)
        body.write(payload)
        return frameMqttPacket(3 shl 4, body.toByteArray())
    }

    private fun writeUtf8(out: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun frameMqttPacket(header: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(5 + body.size)
        out.write(header)
        var x = body.size
        do {
            var b = x % 128
            x /= 128
            if (x > 0) b = b or 0x80
            out.write(b)
        } while (x > 0)
        out.write(body)
        return out.toByteArray()
    }

    private fun readMqttPacket(input: DataInputStream): Pair<Byte, ByteArray> {
        val h = input.readByte()
        var mult = 1
        var len = 0
        var count = 0
        while (true) {
            val b = input.readUnsignedByte()
            len += (b and 0x7F) * mult
            if (len > 262144) throw EOFException("MQTT packet too large: $len")
            if ((b and 0x80) == 0) break
            mult *= 128
            count++
            if (count >= 4) throw EOFException("Malformed MQTT remaining length")
        }
        val body = ByteArray(len)
        if (len > 0) {
            input.readFully(body)
        }
        return h to body
    }
}
