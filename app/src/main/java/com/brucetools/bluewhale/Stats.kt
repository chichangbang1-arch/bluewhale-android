package com.brucetools.bluewhale

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 匿名使用统计（同 Windows 3.3.27）：每台手机每天最多报一次「在用」。
 * 只发：随机安装编号（首次运行随机生成，和账号、设备、IP 无关）、软件名、版本、系统大类（Android 13 之类）。
 * 不发任何下载记录、链接、文件名。「更多」菜单里可以关掉。失败一律忽略。
 */
object Stats {
    private const val TAG = "BlueWhale-Stats"
    private const val ENDPOINT = "https://feedback.brucetools.com/v1/ping"
    private const val PREF = "stats"

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun enabled(c: Context) = prefs(c).getBoolean("enabled", true)
    fun setEnabled(c: Context, on: Boolean) = prefs(c).edit().putBoolean("enabled", on).apply()

    private fun installId(c: Context): String {
        val p = prefs(c)
        p.getString("id", null)?.takeIf { Regex("^[0-9a-f]{32}$").matches(it) }?.let { return it }
        val id = UUID.randomUUID().toString().replace("-", "")
        p.edit().putString("id", id).apply()
        return id
    }

    /** 在后台线程调用。今天还没报过且没关 → 报一次。 */
    private fun isEmulator(): Boolean {
        val f = (Build.FINGERPRINT ?: "").lowercase()
        return f.startsWith("generic") || "emulator" in f || "sdk_gphone" in f || "emu64" in f
    }

    fun maybePing(c: Context) {
        if (!enabled(c)) return
        if (isEmulator()) { Log.i(TAG, "emulator, skip"); return }   // 自动化测试不计入
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (prefs(c).getString("last", null) == today) return
        val body = JSONObject()
            .put("id", installId(c))
            .put("app", "downloader-android")
            .put("version", BuildConfigCompat.versionName(c).take(20))
            .put("os", "Android ${Build.VERSION.RELEASE}".take(30))
        try {
            val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true
                connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("Content-Type", "application/json")
            }
            try {
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                if (conn.responseCode in 200..299) prefs(c).edit().putString("last", today).apply()
                Log.i(TAG, "ping ${conn.responseCode}")
            } finally { conn.disconnect() }
        } catch (e: Exception) {
            Log.i(TAG, "ping failed: ${e.message}")
        }
    }
}
