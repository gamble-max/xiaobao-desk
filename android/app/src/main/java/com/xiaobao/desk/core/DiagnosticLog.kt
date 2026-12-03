package com.xiaobao.desk.core

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.xiaobao.desk.ui.AppSettingsStore
import com.xiaobao.desk.ui.ConnectionProfileStore
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DiagnosticLog {
    private const val MAX_LINES = 1500
    private const val MAX_FILE_BYTES = 512L * 1024L

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileTimeFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    @Volatile
    private var logFile: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (logFile == null) {
                val f = File(context.applicationContext.filesDir, "xiaobaodesk-diag.log")
                logFile = f
                if (f.exists() && f.length() > MAX_FILE_BYTES) {
                    runCatching {
                        val tail = f.readLines(Charsets.UTF_8).takeLast(600)
                        f.writeText(tail.joinToString("\n") + "\n", Charsets.UTF_8)
                    }
                }
                if (buffer.isEmpty() && f.exists()) {
                    runCatching {
                        f.readLines(Charsets.UTF_8).takeLast(MAX_LINES).forEach { line ->
                            buffer.addLast(line)
                        }
                    }
                }
            }
        }
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        record("I", tag, msg, null)
    }

    fun w(tag: String, msg: String, err: Throwable? = null) {
        if (err != null) Log.w(tag, msg, err) else Log.w(tag, msg)
        record("W", tag, msg, err)
    }

    fun e(tag: String, msg: String, err: Throwable? = null) {
        if (err != null) Log.e(tag, msg, err) else Log.e(tag, msg)
        record("E", tag, msg, err)
    }

    private fun record(level: String, tag: String, msg: String, err: Throwable?) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val errSuffix = if (err != null) " | ex=${err.javaClass.simpleName}: ${err.message}" else ""
        val line = "$ts $level/$tag: $msg$errSuffix"
        synchronized(lock) {
            while (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            val f = logFile
            if (f != null) {
                runCatching {
                    f.appendText(line + "\n", Charsets.UTF_8)
                }
            }
        }
    }

    fun buildFullReport(context: Context): String {
        val ctx = context.applicationContext
        init(ctx)
        val sb = StringBuilder(16 * 1024)
        val pkgInfo = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
        val verName = pkgInfo?.versionName ?: "2.0.1"
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }

        sb.appendLine("===== XiaobaoDesk Android Diagnostic Report =====")
        sb.appendLine("GeneratedAt: $ts")
        sb.appendLine("AppVersion: $verName")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        sb.appendLine()

        sb.appendLine("--- Active Network & Interfaces ---")
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val active = cm?.activeNetwork
            val caps = if (active != null) cm.getNetworkCapabilities(active) else null
            val transports = buildList {
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("CELLULAR")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ETHERNET")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
            }
            sb.appendLine("ActiveNetworkHandle=${active?.networkHandle ?: "none"} transports=${transports.joinToString("+").ifEmpty { "none" }}")
        }
        runCatching {
            val nis = NetworkInterface.getNetworkInterfaces()
            while (nis != null && nis.hasMoreElements()) {
                val ni = nis.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses.toList().mapNotNull { addr ->
                    val s = addr.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                    if (addr is Inet4Address) "v4:$s" else "v6:$s"
                }
                if (addrs.isNotEmpty()) {
                    sb.appendLine("  ${ni.name}: ${addrs.joinToString(", ")}")
                }
            }
        }.onFailure {
            sb.appendLine("  NetworkInterface enumeration failed: ${it.message}")
        }
        sb.appendLine()

        sb.appendLine("--- Saved Connection Profiles (Secrets Redacted) ---")
        runCatching {
            val profiles = ConnectionProfileStore(ctx).loadAll()
            if (profiles.isEmpty()) {
                sb.appendLine("  (none)")
            } else {
                profiles.forEachIndexed { idx, p ->
                    val hubFp = if (p.certFingerprint.length > 12) p.certFingerprint.take(12) + "..." else p.certFingerprint
                    val hostFp = if (p.hostCertFingerprint.length > 12) p.hostCertFingerprint.take(12) + "..." else p.hostCertFingerprint
                    sb.appendLine(
                        "  [$idx] name=${p.name} hostId=${p.hostId} hub=${p.hubAddress.ifBlank { "(empty)" }} " +
                            "direct=${p.directAddress.ifBlank { "(empty)" }} res=${p.resolution}@${p.fps} codec=${p.codec} " +
                            "br=${p.bitrateMbps}M pwdSet=${p.password.isNotEmpty()} hubSecretSet=${p.hubSecret.isNotEmpty()} " +
                            "hubFp=$hubFp hostFp=$hostFp"
                    )
                }
            }
        }
        sb.appendLine()

        sb.appendLine("--- App Settings ---")
        runCatching {
            val s = AppSettingsStore(ctx).load()
            sb.appendLine(
                "touchMode=${s.defaultTouchMode} res=${s.defaultResolution} fps=${s.defaultFps} codec=${s.defaultCodec} " +
                    "br=${s.defaultBitrateMbps}M sens=${s.mouseSensitivity} privacy=${s.privacyScreenOnStream} " +
                    "autoLock=${s.autoLockOnDisconnect} muteHost=${s.muteHostOnStream} peripherals=${s.autoConnectPeripherals}"
            )
        }
        sb.appendLine()

        sb.appendLine("--- In-App Diagnostic Timeline (${synchronized(lock) { buffer.size }} lines) ---")
        val snapshot = synchronized(lock) { buffer.toList() }
        if (snapshot.isEmpty()) {
            sb.appendLine("(no entries yet — tap Connect first to capture trace)")
        } else {
            snapshot.forEach { sb.appendLine(it) }
        }
        sb.appendLine()

        sb.appendLine("--- Recent Own-Process Logcat ---")
        runCatching {
            val pid = android.os.Process.myPid()
            val proc = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "200", "--pid=$pid")
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            proc.waitFor()
            if (out.isNotBlank()) {
                sb.appendLine(out.trimEnd())
            } else {
                sb.appendLine("(empty)")
            }
        }.onFailure {
            sb.appendLine("(logcat unavailable: ${it.message})")
        }
        return sb.toString()
    }

    fun saveReportToDownloads(context: Context): Pair<String, File> {
        val ctx = context.applicationContext
        val report = buildFullReport(ctx)
        val fileName = synchronized(fileTimeFmt) {
            "XiaobaoDesk-log-${fileTimeFmt.format(Date())}.txt"
        }

        val cacheDir = File(ctx.cacheDir, "logs").apply { mkdirs() }
        cacheDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }
        val shareFile = File(cacheDir, fileName)
        shareFile.writeText(report, Charsets.UTF_8)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(report.toByteArray(Charsets.UTF_8))
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return "Download/$fileName" to shareFile
            }
        }

        val dlDir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: cacheDir
        dlDir.mkdirs()
        val extFile = File(dlDir, fileName)
        extFile.writeText(report, Charsets.UTF_8)
        return extFile.absolutePath to shareFile
    }
}
