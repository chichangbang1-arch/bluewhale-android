package com.brucetools.bluewhale

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * B站：没有 Cookie X-BILI-SEC-TOKEN 的请求一律 HTTP 412（2026-12 起）。
 * 做法（同 Windows 3.3.26）：后台用一个不显示的 WebView 打开视频页；页面先显示「出错啦」，
 * 前端校验跑完会自动重载成正常视频页——只有重载之后拿到的 token 才有效。
 * 拿到后写成 cookies.txt 交给 yt-dlp；token 缓存 20 分钟。海外 CDN 整段请求会 403，另加分块下载。
 */
object Bili {
    private const val TAG = "BlueWhale-Bili"
    private const val TOKEN = "X-BILI-SEC-TOKEN"
    private const val TTL_MS = 20 * 60 * 1000L
    private const val FETCH_TIMEOUT_MS = 75_000L
    private const val PREF = "bili"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    fun isBili(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "bilibili.com" || host.endsWith(".bilibili.com") || host == "b23.tv"
    }

    fun titleReady(title: String?): Boolean {
        val t = (title ?: "").trim()
        if (t.isEmpty() || t.lowercase().startsWith("loading") || "出错啦" in t) return false
        return "bilibili" in t.lowercase() || "哔哩哔哩" in t
    }

    /** 这次解析要不要先过一次验证（没有可用缓存）。 */
    fun needsCheck(context: Context, url: String): Boolean = isBili(url) && cached(context) == null

    private fun cached(context: Context): String? {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val v = p.getString("cookie", null) ?: return null
        return if (p.getLong("expires", 0) > System.currentTimeMillis() + 60_000) v else null
    }

    fun forget(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** 返回 Cookie 头（"a=b; c=d"），拿不到返回 null（调用方照常不带 Cookie 继续）。 */
    suspend fun cookie(context: Context, url: String, force: Boolean = false): String? {
        if (!force) cached(context)?.let { Log.i(TAG, "cache hit"); return it }
        val t0 = System.currentTimeMillis()
        val got = runCatching { fetch(context, url) }.onFailure { Log.w(TAG, "fetch failed", it) }.getOrNull()
        Log.i(TAG, "fetched ready=${got?.second} in ${System.currentTimeMillis() - t0}ms")
        val (cookie, ready) = got ?: return null
        if (TOKEN !in cookie) return null
        if (ready) {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString("cookie", cookie).putLong("expires", System.currentTimeMillis() + TTL_MS).apply()
        }
        return cookie   // 没过校验的 token 只试这一次，不进缓存
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetch(context: Context, url: String): Pair<String, Boolean>? = withContext(Dispatchers.Main) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        // 清掉旧的 B站 Cookie，免得读到上一次过期的 token
        for (name in (cm.getCookie("https://www.bilibili.com") ?: "").split(';').map { it.substringBefore('=').trim() }.filter { it.isNotEmpty() }) {
            cm.setCookie("https://www.bilibili.com", "$name=; Max-Age=0; Domain=.bilibili.com; Path=/")
        }
        cm.flush()
        val web = WebView(context.applicationContext)
        try {
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            web.settings.userAgentString = UA
            web.webViewClient = WebViewClient()
            cm.setAcceptThirdPartyCookies(web, true)
            web.loadUrl(url)
            var last: String? = null
            val ok = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                while (true) {
                    val c = cm.getCookie("https://www.bilibili.com") ?: ""
                    last = c
                    if (TOKEN in c && titleReady(web.title)) {
                        delay(1500)
                        last = cm.getCookie("https://www.bilibili.com") ?: c
                        return@withTimeoutOrNull true
                    }
                    delay(500)
                }
                @Suppress("UNREACHABLE_CODE") false
            } ?: false
            Log.i(TAG, "title=${web.title} ready=$ok")
            last?.let { it to ok }
        } finally {
            web.stopLoading()
            web.destroy()
        }
    }

    /** 把 Cookie 头写成 yt-dlp 能读的 Netscape cookies.txt。 */
    fun writeCookieFile(cookie: String, dir: File): File {
        val lines = mutableListOf("# Netscape HTTP Cookie File")
        val expiry = System.currentTimeMillis() / 1000 + 3600
        for (part in cookie.split(';')) {
            val name = part.substringBefore('=').trim()
            val value = part.substringAfter('=', "").trim()
            if (name.isEmpty()) continue
            lines += listOf(".bilibili.com", "TRUE", "/", "FALSE", expiry.toString(), name, value).joinToString("\t")
        }
        return File(dir, "bili_cookies.txt").apply { writeText(lines.joinToString("\n") + "\n") }
    }
}
