package com.xiaobao.desk.ui

import android.content.Context
import android.util.Base64
import com.xiaobao.desk.core.XbConnectionManager
import com.xiaobao.desk.core.normalizeResolutionTier
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ConnectionProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val hubAddress: String = "",
    val directAddress: String = "",
    val hostId: String = "default-host",
    val certFingerprint: String,
    val hostCertFingerprint: String = "",
    val password: String = "",
    val hubSecret: String = "",
    val superScreen: Boolean = false,
    val resolution: String = "720p",
    val fps: Int = 30,
    val codec: String = "h264",
    val bitrateMbps: Int = 6
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("hubAddress", hubAddress)
        put("directAddress", directAddress)
        put("hostId", hostId)
        put("certFingerprint", certFingerprint)
        put("hostCertFingerprint", hostCertFingerprint)
        put("password", password)
        put("hubSecret", hubSecret)
        put("superScreen", superScreen)
        put("resolution", normalizeResolutionTier(resolution))
        put("fps", fps.coerceIn(30, 200))
        put("codec", codec)
        put("bitrateMbps", bitrateMbps.coerceIn(2, 32))
    }

    companion object {
        const val MAX_IMPORT_PAYLOAD_BYTES = 16 * 1024
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        fun normalizeFingerprint(raw: String): String =
            raw.replace(":", "").replace(" ", "").trim().lowercase()

        fun isValidSha256Fingerprint(raw: String): Boolean =
            normalizeFingerprint(raw).matches(SHA256_HEX_REGEX)

        fun fromImportDataParam(encodedData: String): ConnectionProfile {
            val trimmed = encodedData.trim()
            require(trimmed.isNotEmpty()) { "缺少导入数据 (data)" }
            require(trimmed.length <= MAX_IMPORT_PAYLOAD_BYTES * 2) {
                "导入配置数据过大（超过 16KB 限制）"
            }
            val rawBytes = Base64.decode(
                trimmed,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            require(rawBytes.size <= MAX_IMPORT_PAYLOAD_BYTES) {
                "导入配置数据过大（超过 16KB 限制）"
            }
            return parseAndValidateImportJson(String(rawBytes, Charsets.UTF_8))
        }

        fun parseAndValidateImportJson(rawJson: String): ConnectionProfile {
            require(rawJson.toByteArray(Charsets.UTF_8).size <= MAX_IMPORT_PAYLOAD_BYTES) {
                "导入配置数据过大（超过 16KB 限制）"
            }
            val obj = JSONObject(rawJson)
            val hubAddress = obj.optString("hubAddress", obj.optString("serverAddress", "")).trim()
            val directAddress = obj.optString("directAddress", "").trim()
            require(hubAddress.isNotEmpty() || directAddress.isNotEmpty()) { "缺少 hubAddress 或 directAddress" }
            if (hubAddress.isNotEmpty()) {
                val parsedEndpoint = XbConnectionManager.parseHostPort(hubAddress, 21116)
                require(parsedEndpoint != null && parsedEndpoint.first.isNotBlank() && parsedEndpoint.second in 1..65535) {
                    "服务端地址格式无效: $hubAddress"
                }
            }
            if (directAddress.isNotEmpty()) {
                val firstToken = directAddress.split(',', ';', ' ').firstOrNull { it.isNotBlank() }.orEmpty()
                val parsedDirect = XbConnectionManager.parseHostPort(firstToken, 21118)
                require(parsedDirect != null && parsedDirect.first.isNotBlank() && parsedDirect.second in 1..65535) {
                    "直连地址格式无效: $directAddress"
                }
            }

            val normalizedFp = normalizeFingerprint(obj.optString("certFingerprint", ""))
            val normalizedHostFp = normalizeFingerprint(obj.optString("hostCertFingerprint", ""))
            require(normalizedFp.matches(SHA256_HEX_REGEX) || normalizedHostFp.matches(SHA256_HEX_REGEX)) {
                "证书指纹 (certFingerprint) 格式无效，需为 64 位十六进制 SHA-256"
            }

            val rawCodec = obj.optString("codec", "h264").trim().lowercase()
            val validCodec = if (rawCodec == "hevc") "hevc" else "h264"

            return ConnectionProfile(
                id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() },
                name = obj.optString("name", "My PC").trim().ifEmpty { "My PC" },
                hubAddress = hubAddress,
                directAddress = directAddress,
                hostId = obj.optString("hostId", "default-host").trim().ifEmpty { "default-host" },
                certFingerprint = normalizedFp.ifEmpty { normalizedHostFp },
                hostCertFingerprint = normalizedHostFp,
                password = obj.optString("password", ""),
                hubSecret = obj.optString("hubSecret", ""),
                superScreen = false,
                resolution = normalizeResolutionTier(obj.optString("resolution", "720p")),
                fps = obj.optInt("fps", 30).coerceIn(30, 200),
                codec = validCodec,
                bitrateMbps = obj.optInt("bitrateMbps", 6).coerceIn(2, 32)
            )
        }

        fun fromJson(obj: JSONObject): ConnectionProfile = ConnectionProfile(
            id = obj.optString("id", UUID.randomUUID().toString()),
            name = obj.optString("name", "My PC"),
            hubAddress = obj.optString("hubAddress", obj.optString("serverAddress", "")),
            directAddress = obj.optString("directAddress", ""),
            hostId = obj.optString("hostId", "default-host").ifEmpty { "default-host" },
            certFingerprint = obj.optString("certFingerprint", ""),
            hostCertFingerprint = obj.optString("hostCertFingerprint", ""),
            password = obj.optString("password", ""),
            hubSecret = obj.optString("hubSecret", ""),
            superScreen = false,
            resolution = normalizeResolutionTier(obj.optString("resolution", "720p")),
            fps = obj.optInt("fps", 30).coerceIn(30, 200),
            codec = if (obj.optString("codec", "h264").lowercase() == "hevc") "hevc" else "h264",
            bitrateMbps = obj.optInt("bitrateMbps", 6).coerceIn(2, 32)
        )
    }
}

class ConnectionProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("xb_profiles", Context.MODE_PRIVATE)

    fun loadAll(): MutableList<ConnectionProfile> {
        val raw = prefs.getString("profiles_json", null) ?: return mutableListOf()
        val list = mutableListOf<ConnectionProfile>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                list.add(ConnectionProfile.fromJson(arr.getJSONObject(i)))
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun saveAll(profiles: List<ConnectionProfile>) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("profiles_json", arr.toString()).apply()
    }

    fun upsert(profile: ConnectionProfile): List<ConnectionProfile> {
        val list = loadAll()
        val pHostFp = ConnectionProfile.normalizeFingerprint(profile.hostCertFingerprint)
        val pHubFp = ConnectionProfile.normalizeFingerprint(profile.certFingerprint)
        val idx = list.indexOfFirst { cur ->
            val cHostFp = ConnectionProfile.normalizeFingerprint(cur.hostCertFingerprint)
            val cHubFp = ConnectionProfile.normalizeFingerprint(cur.certFingerprint)
            cur.id == profile.id ||
                (pHostFp.isNotEmpty() && cHostFp.isNotEmpty() && pHostFp == cHostFp) ||
                (pHubFp.isNotEmpty() && cHubFp.isNotEmpty() && pHubFp == cHubFp && cur.name == profile.name) ||
                (profile.hostId.isNotBlank() && profile.hostId != "default-host" && cur.hostId == profile.hostId) ||
                (cur.name == profile.name && cur.hubAddress == profile.hubAddress && cur.directAddress == profile.directAddress)
        }
        if (idx >= 0) {
            list[idx] = profile.copy(id = list[idx].id)
        } else {
            list.add(profile)
        }
        saveAll(list)
        return list
    }

    fun deleteById(id: String): List<ConnectionProfile> {
        val list = loadAll().filterNot { it.id == id }
        saveAll(list)
        return list
    }

    fun syncStreamDefaultsToAll(resolution: String, fps: Int, codec: String, bitrateMbps: Int) {
        val normRes = normalizeResolutionTier(resolution)
        val clampedFps = fps.coerceIn(30, 200)
        val validCodec = if (codec.trim().lowercase() == "hevc") "hevc" else "h264"
        val clampedBitrate = bitrateMbps.coerceIn(2, 32)
        val updated = loadAll().map { p ->
            p.copy(
                resolution = normRes,
                fps = clampedFps,
                codec = validCodec,
                bitrateMbps = clampedBitrate
            )
        }
        saveAll(updated)
    }
}
