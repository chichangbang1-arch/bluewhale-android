package com.brucetools.bluewhale

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/**
 * 抖音：yt-dlp 的抖音解析现在要“新鲜 cookie”才能用，基本都会失败。
 * 这里改为在后台 WebView 里打开抖音的公开分享页（和用手机浏览器打开分享链接一样），
 * 读出页面自己正在播放的视频地址，再直接下载这个文件。
 */
object Douyin {
    private const val TAG = "BlueWhale-Douyin"

    fun isDouyin(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "douyin.com" || host.endsWith(".douyin.com") || host.endsWith("iesdouyin.com")
    }

    class Resolved(val title: String, val videoUrl: String, val id: String, val userAgent: String)

    /** 抖音链接 → 视频 id（短链 v.douyin.com 会先跟随跳转）。 */
    private fun videoId(url: String, ua: String): String? {
        fun pick(u: String) = Regex("""(?:/video/|/note/|modal_id=|item_ids=|/share/video/)(\d{8,})""").find(u)?.groupValues?.get(1)
        pick(url)?.let { return it }
        var cur = url
        repeat(6) {
            val c = (URL(cur).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15000; readTimeout = 15000
                setRequestProperty("User-Agent", ua)
            }
            try {
                val loc = c.getHeaderField("Location") ?: return pick(cur)
                cur = URL(URL(cur), loc).toString()
                pick(cur)?.let { return it }
            } finally { c.disconnect() }
        }
        return null
    }

    /**
     * 旧版 WebView 关不掉 X-Requested-With：抖音相关域名的 GET 请求由我们自己发（不带这个头），
     * cookie 与 WebView 共用。视频/非 GET/其他域名照旧交给 WebView。
     */
    private fun proxyWithoutXrw(req: WebResourceRequest, ua: String): WebResourceResponse? {
        val uri = req.url
        val host = uri.host?.lowercase() ?: return null
        if (req.method != "GET" || (uri.scheme != "https" && uri.scheme != "http")) return null
        if (!(host.endsWith("douyin.com") || host.endsWith("iesdouyin.com") || host.endsWith("zijieapi.com") ||
              host.endsWith("douyinstatic.com") || host.endsWith("bytedance.com") || host.endsWith("snssdk.com"))) return null
        if ("/aweme/v1/play" in uri.path.orEmpty()) return null
        val cm = android.webkit.CookieManager.getInstance()
        return runCatching {
            val c = (URL(uri.toString()).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15000; readTimeout = 20000
                for ((k, v) in req.requestHeaders) {
                    if (!k.equals("X-Requested-With", true) && !k.equals("Accept-Encoding", true)) setRequestProperty(k, v)
                }
                setRequestProperty("User-Agent", ua)
                cm.getCookie(uri.toString())?.let { setRequestProperty("Cookie", it) }
            }
            val code = c.responseCode
            c.headerFields["Set-Cookie"]?.forEach { cm.setCookie(c.url.toString(), it) }
            if (code in 300..399) { c.disconnect(); return null }
            val ct = c.contentType ?: "application/octet-stream"
            val mime = ct.substringBefore(';').trim()
            val charset = Regex("""charset=([\w-]+)""", RegexOption.IGNORE_CASE).find(ct)?.groupValues?.get(1)
            val headers = mutableMapOf<String, String>()
            for ((k, v) in c.headerFields) {
                if (k == null || v.isNullOrEmpty()) continue
                if (k.equals("Content-Encoding", true) || k.equals("Content-Length", true) ||
                    k.equals("Transfer-Encoding", true) || k.equals("Set-Cookie", true)) continue
                headers[k] = v.joinToString(", ")
            }
            val body = if (code >= 400) (c.errorStream ?: java.io.ByteArrayInputStream(ByteArray(0))) else c.inputStream
            WebResourceResponse(mime, charset, code, c.responseMessage?.ifBlank { null } ?: "OK", headers, body)
        }.onFailure { Log.w(TAG, "proxy failed $uri: $it") }.getOrNull()
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun resolve(context: Context, url: String): Resolved {
        val ua = withContext(Dispatchers.Main) {
            // 去掉 WebView 特有的标记，让抖音按普通手机浏览器处理
            WebSettings.getDefaultUserAgent(context).replace("; wv", "").replace("Version/4.0 ", "")
        }
        val id = withContext(Dispatchers.IO) { runCatching { videoId(url, ua) }.getOrNull() }
            ?: throw Exception("没能从链接里找到抖音视频编号，请在抖音里点「分享 → 复制链接」再粘贴")
        val page = "https://www.iesdouyin.com/share/video/$id/"

        var title = ""
        var src = ""
        var diag = ""
        withContext(Dispatchers.Main) {
            val web = WebView(context.applicationContext)
            var intercepted = ""
            try {
                web.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = true
                    userAgentString = ua
                }
                android.webkit.CookieManager.getInstance().apply {
                    setAcceptCookie(true); setAcceptThirdPartyCookies(web, true)
                }
                // 关键：WebView 默认给每个请求加 X-Requested-With: <包名>，抖音看到这个头就显示「抱歉出错了」。
                // 新版 WebView 可以直接关掉；旧版 WebView 关不掉的，由下面 shouldInterceptRequest 代发请求去掉它。
                val canDisableXrw = runCatching {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                        WebSettingsCompat.setRequestedWithHeaderOriginAllowList(web.settings, emptySet()); true
                    } else false
                }.getOrDefault(false)
                Log.i(TAG, "X-Requested-With disabled by WebView API: $canDisableXrw")
                web.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        Log.i(TAG, "page finished $url")
                    }

                    // 分享页会自动尝试唤起抖音 App（snssdk1128:// 等），WebView 打不开就会显示错误页，这里直接拦掉
                    override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                        val scheme = req.url.scheme?.lowercase()
                        return scheme != "http" && scheme != "https"
                    }

                    override fun onReceivedError(view: WebView, req: WebResourceRequest, err: android.webkit.WebResourceError) {
                        if (req.isForMainFrame) Log.w(TAG, "load error ${err.errorCode} ${err.description} for ${req.url}")
                    }

                    override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                        val u = req.url.toString()
                        if (intercepted.isEmpty() && "/aweme/v1/play" in u) intercepted = u
                        val p = req.url.path.orEmpty()
                        val isApi = "/api/" in p || "/aweme/" in p
                        if (isApi && req.method != "GET") Log.i(TAG, "page ${req.method} ${req.url.host}$p (not proxied)")
                        // 不完全信任开关结果（实测 WebView 109 报告支持但页面仍报错），抖音域名的 GET 一律代发
                        val r = proxyWithoutXrw(req, ua)
                        if (isApi) Log.i(TAG, "page ${req.method} ${req.url.host}$p -> ${r?.statusCode ?: "webview"}")
                        return r
                    }
                }
                web.loadUrl(page)
                withTimeoutOrNull(45_000) {
                    while (true) {
                        delay(700)
                        val raw = suspendCancellableCoroutine<String> { cont ->
                            web.evaluateJavascript(
                                """(function(){var v=document.querySelector('video');
                                  var r=(performance.getEntriesByType('resource')||[]).map(function(e){return e.name});
                                  var p=r.filter(function(n){return n.indexOf('/aweme/v1/play')>=0})[0]||'';
                                  return JSON.stringify({t:document.title||'',s:v?(v.currentSrc||v.src||''):p,
                                    d:document.readyState+' url='+location.href+' res='+r.length+' api='+r.filter(function(n){return n.indexOf('/api/')>=0||n.indexOf('/aweme/')>=0}).map(function(n){return n.split('?')[0]}).join(',')+' body='+((document.body&&document.body.innerText)||'').slice(0,160).replace(/\s+/g,' ')});})()"""
                            ) { cont.resume(it ?: "") }
                        }
                        val o = runCatching { JSONObject(JSONObject("{\"x\":$raw}").getString("x")) }.getOrNull()
                        title = o?.optString("t").orEmpty()
                        diag = o?.optString("d").orEmpty()
                        src = o?.optString("s").orEmpty().ifEmpty { intercepted }
                        if (src.startsWith("http")) break
                    }
                }
            } finally {
                web.stopLoading(); web.destroy()
            }
        }
        if (!src.startsWith("http")) {
            Log.w(TAG, "no video src for $page, title=$title diag=$diag")
            throw Exception("抖音页面里没有找到视频（可能是图文、已删除或仅自己可见）")
        }
        title = title.removeSuffix(" - 抖音").trim().ifEmpty { "抖音视频" }
        Log.i(TAG, "resolved $id -> $src")
        return Resolved(title, src, id, ua)
    }

    /** 优先无水印地址，不行就用页面里的地址。返回能拿到视频的那个地址。 */
    private fun pickPlayable(r: Resolved): String {
        val vid = Uri.parse(r.videoUrl).getQueryParameter("video_id")
        val candidates = buildList {
            if (vid != null) add("https://aweme.snssdk.com/aweme/v1/play/?video_id=$vid&ratio=1080p&line=0")
            if (vid != null) add("https://aweme.snssdk.com/aweme/v1/play/?video_id=$vid&ratio=720p&line=0")
            add(r.videoUrl)
        }
        for (u in candidates) {
            val ok = runCatching {
                val c = open(u, r.userAgent).apply { setRequestProperty("Range", "bytes=0-1") }
                try { c.responseCode in 200..299 && (c.contentType ?: "").startsWith("video") } finally { c.disconnect() }
            }.getOrDefault(false)
            if (ok) return u
        }
        return r.videoUrl
    }

    private fun open(u: String, ua: String) = (URL(u).openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = true
        connectTimeout = 20000; readTimeout = 30000
        setRequestProperty("User-Agent", ua)
        setRequestProperty("Referer", "https://www.douyin.com/")
    }

    /** 下载到 dir，返回文件。isCanceled 为 true 时抛 Downloader.Canceled。 */
    fun download(r: Resolved, dir: File, isCanceled: () -> Boolean, onProgress: (Float, String) -> Unit): File {
        val url = pickPlayable(r)
        val safe = r.title.replace(Regex("""[\\/:*?"<>|\r\n\t]"""), "_").take(80).trim().ifEmpty { "douyin" }
        val out = File(dir, "$safe [${r.id}].mp4")
        val c = open(url, r.userAgent)
        try {
            if (c.responseCode !in 200..299) throw Exception("抖音视频地址打不开（HTTP ${c.responseCode}），请稍后再试")
            val total = c.contentLengthLong
            var done = 0L
            val buf = ByteArray(1 shl 16)
            c.inputStream.use { input ->
                out.outputStream().use { o ->
                    while (true) {
                        if (isCanceled()) throw Downloader.Canceled()
                        val n = input.read(buf); if (n < 0) break
                        o.write(buf, 0, n); done += n
                        val p = if (total > 0) done * 100f / total else 0f
                        onProgress(p, "抖音 ${done / 1024 / 1024}MB")
                    }
                }
            }
        } finally { c.disconnect() }
        if (out.length() == 0L) throw Exception("抖音视频下载结果为空，请重试")
        return out
    }
}
