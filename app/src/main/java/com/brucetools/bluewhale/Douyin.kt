package com.brucetools.bluewhale

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 抖音：yt-dlp 的抖音解析要“新鲜 cookie”，基本都会失败。
 * 做法（2026-11 在模拟器上验证）：
 *  1. 向字节的游客接口申请一个匿名 cookie ttwid（不需要登录）；
 *  2. 带着 ttwid 请求公开分享页 www.iesdouyin.com/share/video/<id>/，
 *     页面里的 window._ROUTER_DATA 直接带有标题和视频地址；
 *  3. 优先下载无水印地址，不行再用页面给的地址。
 * 不带 ttwid 时分享页没有视频数据；用 WebView 打开还会因为 X-Requested-With 头被拒。
 */
object Douyin {
    private const val TAG = "BlueWhale-Douyin"
    private const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
    private const val PREF = "douyin"

    fun isDouyin(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "douyin.com" || host.endsWith(".douyin.com") || host.endsWith("iesdouyin.com")
    }

    class Resolved(val title: String, val videoUrl: String, val id: String, val userAgent: String)

    /** 抖音链接 → 作品 id（短链 v.douyin.com 会先跟随跳转）。 */
    private fun videoId(url: String): String? {
        fun pick(u: String) = Regex("""(?:/video/|/note/|/slides/|modal_id=|item_ids=|/share/video/|/share/note/)(\d{8,})""").find(u)?.groupValues?.get(1)
        pick(url)?.let { return it }
        var cur = url
        repeat(6) {
            val c = (URL(cur).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15000; readTimeout = 15000
                setRequestProperty("User-Agent", UA)
            }
            try {
                val loc = c.getHeaderField("Location") ?: return pick(cur)
                cur = URL(URL(cur), loc).toString()
                pick(cur)?.let { return it }
            } finally { c.disconnect() }
        }
        return null
    }

    /** 申请匿名游客 cookie ttwid。 */
    private fun registerTtwid(): String {
        val c = (URL("https://ttwid.bytedance.com/ttwid/union/register/").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true
            connectTimeout = 15000; readTimeout = 15000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            c.outputStream.use {
                it.write("""{"region":"cn","aid":1768,"needFid":false,"service":"www.ixigua.com","migrate_info":{"ticket":"","source":"node"},"cbUrlProtocol":"https","union":true}""".toByteArray())
            }
            c.responseCode
            val tt = c.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }.flatMap { it.value }
                .firstNotNullOfOrNull { Regex("""ttwid=([^;]+)""").find(it)?.groupValues?.get(1) }
            return tt ?: throw Exception("抖音游客身份申请失败（HTTP ${c.responseCode}），请稍后再试")
        } finally { c.disconnect() }
    }

    private fun fetchPage(id: String, ttwid: String): String {
        val c = (URL("https://www.iesdouyin.com/share/video/$id/").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000; readTimeout = 20000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Cookie", "ttwid=$ttwid")
        }
        try {
            if (c.responseCode !in 200..299) throw Exception("抖音分享页打不开（HTTP ${c.responseCode}）")
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    /** 从分享页里找出作品信息；找不到返回 null。 */
    private fun parseItem(html: String): JSONObject? {
        val raw = Regex("""window\._ROUTER_DATA\s*=\s*(\{.*?\})</script>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
            ?: return null
        val loader = runCatching { JSONObject(raw).getJSONObject("loaderData") }.getOrNull() ?: return null
        for (k in loader.keys()) {
            val list = loader.optJSONObject(k)?.optJSONObject("videoInfoRes")?.optJSONArray("item_list") ?: continue
            if (list.length() > 0) return list.getJSONObject(0)
        }
        return null
    }

    suspend fun resolve(context: Context, url: String): Resolved = withContext(Dispatchers.IO) {
        val id = runCatching { videoId(url) }.getOrNull()
            ?: throw Exception("没能从链接里找到抖音作品编号，请在抖音里点「分享 → 复制链接」再粘贴")
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        var item: JSONObject? = null
        for (attempt in 0..1) {
            val tt = prefs.getString("ttwid", null)?.takeIf { attempt == 0 }
                ?: registerTtwid().also { prefs.edit().putString("ttwid", it).apply() }
            item = parseItem(fetchPage(id, tt))
            if (item != null) break
            Log.w(TAG, "no item for $id (attempt $attempt), refreshing ttwid")
        }
        item ?: throw Exception("抖音没有返回这个作品（可能已删除、仅自己可见，或暂时被限制），请稍后再试")
        val images = item.optJSONArray("images")
        if (images != null && images.length() > 0) throw Exception("这是抖音图文作品，暂时只支持下载视频")
        val play = item.optJSONObject("video")?.optJSONObject("play_addr")?.optJSONArray("url_list")?.optString(0).orEmpty()
        if (!play.startsWith("http")) throw Exception("抖音页面里没有找到视频地址，请稍后再试")
        val title = item.optString("desc").trim().ifEmpty { "抖音视频" }
        Log.i(TAG, "resolved $id -> $play")
        Resolved(title, play, id, UA)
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
        Log.i(TAG, "download ${r.id} from ${if ("/playwm/" in url) "watermarked" else "no-watermark"} url: $url")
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
