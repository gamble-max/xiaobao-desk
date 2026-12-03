package com.xiaobao.desk.core

import android.net.Network
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

data class DiscoveredHost(
    val hostId: String,
    val name: String,
    val ip: String,
    val port: Int,
    val certSha256: String
)

class LanDiscoveryClient {
    private val tag = "LanDiscoveryClient"

    suspend fun discover(
        physicalNetwork: Network? = null,
        timeoutMs: Long = 750L
    ): List<DiscoveredHost> = withContext(Dispatchers.IO) {
        val results = linkedMapOf<String, DiscoveredHost>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.broadcast = true
            socket.soTimeout = 150
            if (physicalNetwork != null) {
                try {
                    physicalNetwork.bindSocket(socket)
                } catch (e: Exception) {
                    Log.w(tag, "bindSocket to physical network failed, using default", e)
                }
            }

            val probeBytes = PROBE_MAGIC.toByteArray(Charsets.UTF_8)
            val targets = collectBroadcastAddresses()
            for (addr in targets) {
                try {
                    val pkt = DatagramPacket(probeBytes, probeBytes.size, addr, DISCOVERY_PORT)
                    socket.send(pkt)
                } catch (_: Exception) {
                }
            }

            val buf = ByteArray(2048)
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(pkt)
                    val jsonStr = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val obj = JSONObject(jsonStr)
                    if (obj.optString("type") != "xb_announce") continue
                    val hostId = obj.optString("host_id", "").trim()
                    val name = obj.optString("name", hostId.ifEmpty { "Windows PC" }).trim()
                    val port = obj.optInt("port", DISCOVERY_PORT).takeIf { it in 1..65535 } ?: DISCOVERY_PORT
                    val cert = obj.optString("cert_sha256", "")
                        .replace(":", "")
                        .replace(" ", "")
                        .trim()
                        .lowercase()
                    val ip = pkt.address?.hostAddress?.substringBefore('%').orEmpty()
                    if (ip.isBlank() || !SHA256_HEX_REGEX.matches(cert)) continue
                    val key = "${hostId.ifEmpty { ip }}:$port"
                    results[key] = DiscoveredHost(
                        hostId = hostId.ifEmpty { "default-host" },
                        name = name.ifEmpty { ip },
                        ip = ip,
                        port = port,
                        certSha256 = cert
                    )
                } catch (_: SocketTimeoutException) {
                    // Continue until overall deadline
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "LAN discovery failed", e)
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
        results.values.toList()
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val out = linkedSetOf<InetAddress>()
        runCatching { out.add(InetAddress.getByName("255.255.255.255")) }
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address
                    val bcast = ia.broadcast
                    if (addr is Inet4Address && bcast != null) {
                        out.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out.toList()
    }

    companion object {
        const val DISCOVERY_PORT = 21118
        private const val PROBE_MAGIC = "XB_DISCOVER_V1"
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
    }
}
