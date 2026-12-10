package com.brucetools.bluewhale

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App 内更新（不走应用商店）：读 latest-android.json → 有新版就提示 → App 内下载对应 CPU 的 APK →
 * 核对大小和 SHA-256 → 打开系统安装界面（安卓规定这一步必须用户点「安装」）。
 * 安卓本身要求新版与旧版签名相同，加上 SHA-256 核对，被替换的包装不上去。
 */
object Updater {
    private const val TAG = "BlueWhale-Update"
    val MANIFEST_URLS = listOf(
        "https://brucetools.com/bluewhale/latest-android.json",
        "https://github.com/chichangbang1-arch/bluewhale-android/releases/latest/download/latest-android.json",
    )
    private const val PREF = "update"

    data class Release(val versionName: String, val versionCode: Long, val notes: String,
                       val abi: String, val url: String, val sha256: String, val size: Long)

    fun currentCode(c: Context): Long = runCatching {
        val pi = c.packageManager.getPackageInfo(c.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }.getOrDefault(0L)

    /** 本机测试地址才允许覆盖（模拟器自动化测试用）。 */
    fun allowedOverride(url: String?): String? {
        val u = url ?: return null
        val host = runCatching { Uri.parse(u).host }.getOrNull() ?: return null
        return if (host == "127.0.0.1" || host == "10.0.2.2") u else null
    }

    private fun httpGet(url: String, timeout: Int = 10000): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeout; readTimeout = timeout; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "BlueWhale-Android")
        }

    fun parse(json: String, c: Context): Release? {
        val o = JSONObject(json)
        val apks = o.getJSONObject("apks")
        val abi = Build.SUPPORTED_ABIS.firstOrNull { apks.has(it) } ?: "universal".takeIf { apks.has(it) } ?: return null
        val a = apks.getJSONObject(abi)
        val url = a.getString("url")
        val host = Uri.parse(url).host ?: ""
        val okHost = url.startsWith("https://") && (host == "download.brucetools.com" || host == "github.com" || host.endsWith(".githubusercontent.com"))
        if (!okHost && allowedOverride(url) == null) { Log.w(TAG, "refuse url $url"); return null }
        return Release(o.getString("version"), o.getLong("versionCode"), o.optString("notes_zh"),
            abi, url, a.getString("sha256").lowercase(), a.getLong("size"))
    }

    /** 在后台线程调用。返回比当前新的版本；没有新版/失败返回 null。auto=true 时每天最多查一次。 */
    fun check(c: Context, auto: Boolean, override: String? = null): Release? {
        val p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (auto && override == null && p.getString("last_check", null) == today) return null
        val urls = allowedOverride(override)?.let { listOf(it) } ?: MANIFEST_URLS
        for (u in urls) {
            try {
                val conn = httpGet(u)
                try {
                    if (conn.responseCode !in 200..299) { Log.i(TAG, "manifest $u -> ${conn.responseCode}"); continue }
                    val r = parse(conn.inputStream.bufferedReader().readText(), c) ?: continue
                    p.edit().putString("last_check", today).apply()
                    val cur = currentCode(c)
                    Log.i(TAG, "latest=${r.versionName}(${r.versionCode}) current=$cur abi=${r.abi}")
                    if (auto && p.getLong("skipped", -1) == r.versionCode) return null
                    return if (r.versionCode > cur) r else null
                } finally { conn.disconnect() }
            } catch (e: Exception) { Log.i(TAG, "manifest $u failed: ${e.message}") }
        }
        return null
    }

    fun skip(c: Context, r: Release) =
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putLong("skipped", r.versionCode).apply()

    /** 下载并核对；onProgress(0..100)。成功返回本地 APK。失败抛异常（消息是给用户看的中文）。 */
    fun download(c: Context, r: Release, onProgress: (Int) -> Unit): File {
        val dir = File(c.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "BlueWhale_${r.versionName}_${r.abi}.apk")
        val md = MessageDigest.getInstance("SHA-256")
        val conn = httpGet(r.url, 30000)
        try {
            if (conn.responseCode !in 200..299) throw Exception("下载失败（HTTP ${conn.responseCode}）")
            var done = 0L
            conn.inputStream.use { ins ->
                out.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    var last = -1
                    while (true) {
                        val n = ins.read(buf); if (n < 0) break
                        os.write(buf, 0, n); md.update(buf, 0, n); done += n
                        val pct = if (r.size > 0) (done * 100 / r.size).toInt().coerceIn(0, 100) else 0
                        if (pct != last) { last = pct; onProgress(pct) }
                    }
                }
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (done != r.size || sha != r.sha256) {
                out.delete()
                Log.w(TAG, "verify failed size=$done sha=$sha")
                throw Exception("下载的安装包校验不通过，已删除，请稍后重试")
            }
            Log.i(TAG, "VERIFIED ${out.name} $done $sha")
            return out
        } finally { conn.disconnect() }
    }

    /** 能直接装就打开系统安装界面返回 true；还没允许「安装未知应用」就打开设置页返回 false。 */
    fun install(c: Context, apk: File): Boolean {
        if (!c.packageManager.canRequestPackageInstalls()) {
            Log.i(TAG, "need unknown-sources permission")
            c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return false
        }
        val uri = FileProvider.getUriForFile(c, c.packageName + ".update", apk)
        c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        Log.i(TAG, "installer opened")
        return true
    }
}
