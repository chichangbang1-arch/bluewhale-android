package com.brucetools.bluewhale

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

/** 从分享文字里找出第一个网址（抖音/小红书分享会带一段中文和口令）。 */
fun extractUrl(text: String): String? =
    Regex("""https?://[^\s，。！？、"'<>）)】]+""").find(text)?.value?.trimEnd('.', ',', ';')

object Downloader {
    const val SUBDIR = "BlueWhale"

    /** 用户点了“取消”（抖音这类不走 yt-dlp 进程的下载用这个标记）。 */
    class Canceled : Exception("已取消")
    private val canceled = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun cancel(id: String) {
        canceled.add(id)
        runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
    }

    /** 下载一个任务；成功返回 (文件 Uri, 文件名, mime)，失败抛 Exception（message 是给用户看的中文）。 */
    suspend fun run(context: Context, task: DownloadTask, onProgress: (Float, String) -> Unit): Triple<Uri, String, String> {
        val work = File(context.cacheDir, "dl/${task.id}").apply { deleteRecursively(); mkdirs() }
        canceled.remove(task.id)
        if (Douyin.isDouyin(task.url) && task.kind == Kind.VIDEO) {
            try {
                onProgress(0f, "正在打开抖音页面…")
                val r = Douyin.resolve(context, task.url)
                if (task.id in canceled) throw Canceled()
                val f = Douyin.download(r, work, { task.id in canceled }, onProgress)
                return finish(context, work, f)
            } catch (e: Canceled) {
                work.deleteRecursively(); throw e
            } catch (e: Exception) {
                work.deleteRecursively()
                android.util.Log.w(BlueWhaleApp.TAG, "douyin failed for ${task.url}", e)
                throw Exception(e.message?.takeIf { it.any { ch -> ch.code > 127 } } ?: ("抖音下载失败：" + (e.message ?: e.javaClass.simpleName)))
            }
        }
        val bili = Bili.isBili(task.url)
        var biliCookie: String? = null
        if (bili) {
            if (Bili.needsCheck(context, task.url)) onProgress(0f, "正在通过 B站 验证（首次约 1 分钟）…")
            biliCookie = Bili.cookie(context, task.url)
        }
        fun request(cookie: String?) = YoutubeDLRequest(task.url).apply {
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--newline")
            addOption("--no-part")
            addOption("--retries", "3")
            addOption("--fragment-retries", "3")
            addOption("-o", work.absolutePath + "/%(title).80B [%(id)s].%(ext)s")
            if (task.kind == Kind.AUDIO) {
                addOption("-f", "ba[ext=m4a]/ba/b")
                addOption("-x")
                addOption("--audio-format", "m4a")
            } else {
                addOption("-f", "bv*[ext=mp4][vcodec^=avc]+ba[ext=m4a]/bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b")
                addOption("--merge-output-format", "mp4")
            }
            if (bili) {
                addOption("--http-chunk-size", "10M")   // 海外 CDN 整段请求 403，分块能下
                cookie?.let { addOption("--cookies", Bili.writeCookieFile(it, context.cacheDir.resolve("bili").apply { mkdirs() }).absolutePath) }
            }
        }
        fun exec(cookie: String?) = YoutubeDL.getInstance().execute(request(cookie), task.id) { progress, _, line ->
            onProgress(progress.coerceIn(0f, 100f), line)
        }
        try {
            try {
                exec(biliCookie)
            } catch (e: YoutubeDLException) {
                val m = (e.message ?: "").lowercase()
                if (!bili) throw e
                if ("http error 412" in m) {
                    // token 失效：重新过一次验证再试一次
                    onProgress(0f, "正在重新通过 B站 验证…")
                    Bili.forget(context)
                    exec(Bili.cookie(context, task.url, force = true))
                } else if ("http error 403" in m) {
                    kotlinx.coroutines.delay(2000)
                    exec(biliCookie)
                } else throw e
            }
        } catch (e: YoutubeDL.CanceledException) {
            work.deleteRecursively()
            throw e
        } catch (e: YoutubeDLException) {
            work.deleteRecursively()
            android.util.Log.w(BlueWhaleApp.TAG, "yt-dlp failed for ${task.url}: ${e.message}")
            throw Exception(friendlyError(e.message ?: ""))
        }
        val out = work.listFiles()
            ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
            ?.maxByOrNull { it.length() }
            ?: run { work.deleteRecursively(); throw Exception("下载结束但没有找到文件，请重试") }
        return finish(context, work, out)
    }

    private fun finish(context: Context, work: File, out: File): Triple<Uri, String, String> {
        val mime = when (out.extension.lowercase()) {
            "mp4" -> "video/mp4"; "m4a" -> "audio/mp4"; "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"; "mkv" -> "video/x-matroska"; else -> "application/octet-stream"
        }
        val uri = saveToDownloads(context, out, mime)
        val name = out.name
        work.deleteRecursively()
        return Triple(uri, name, mime)
    }

    /** 复制到 下载/BlueWhale（Android 10+ 的 MediaStore，不需要存储权限）。 */
    /**
     * 把 IS_PENDING 置 0（文件改成正式名字）。如果媒体库里残留了同路径的旧记录
     * （比如文件被别的工具直接删掉），会报 UNIQUE constraint failed，这时换个名字再试。
     */
    private fun publish(resolver: android.content.ContentResolver, uri: Uri, name: String) {
        val base = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "")
        for (i in 0..5) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
                if (i > 0) {
                    val alt = if (i < 5) "$base ($i)" else "$base (${System.currentTimeMillis()})"
                    put(MediaStore.Downloads.DISPLAY_NAME, if (ext.isEmpty()) alt else "$alt.$ext")
                }
            }
            try { resolver.update(uri, v, null, null); return }
            catch (e: Exception) {
                if ("UNIQUE" !in (e.message ?: "")) throw e
                android.util.Log.w(BlueWhaleApp.TAG, "name clash for $name (try $i): ${e.message}")
            }
        }
        throw Exception("文件名冲突，换了几个名字都没保存成功")
    }

    /** 「下载/BlueWhale」里本 App 存的文件数（压缩/转换自测用）。 */
    fun countSaved(context: Context): Int = runCatching {
        context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID),
            MediaStore.Downloads.RELATIVE_PATH + " LIKE ?", arrayOf("Download/$SUBDIR%"), null)?.use { it.count } ?: 0
    }.getOrDefault(-1)

    fun saveToDownloads(context: Context, src: File, mime: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, src.name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/$SUBDIR")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw Exception("无法写入“下载”文件夹")
        try {
            resolver.openOutputStream(uri)!!.use { o -> src.inputStream().use { it.copyTo(o, 1 shl 16) } }
            publish(resolver, uri, src.name)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw Exception("保存到“下载”文件夹失败：${e.message}")
        }
        return uri
    }

    fun friendlyError(raw: String): String {
        val t = raw.lowercase()
        return when {
            "unsupported url" in t -> "暂不支持这个链接"
            "fresh cookies" in t -> "抖音拒绝了这次请求，请重试；如果一直失败，请用抖音 App「分享 → 复制链接」后再粘贴"
            "geo-restricted" in t || "geo restricted" in t || "not available in your country" in t ||
                "your country" in t -> "这个视频在当前地区看不了（地区限制），或已被删除"
            "sign in to confirm" in t || "not a bot" in t -> "YouTube 要求验证，请稍后再试或换个网络"
            "http error 403" in t || "http error 412" in t -> "网站拒绝了请求（风控），请稍后再试"
            "http error 404" in t || "video unavailable" in t || "not available" in t -> "视频不存在或已删除"
            "private" in t -> "这是私密视频，无法下载"
            "login" in t || "cookies" in t -> "这个视频需要登录才能看，手机版暂不支持登录"
            "unable to download webpage" in t || "timed out" in t || "connection" in t -> "网络连接失败，请检查网络后重试"
            else -> raw.lineSequence().lastOrNull { it.contains("ERROR") }?.substringAfter("ERROR:")?.trim()?.take(200)
                ?: raw.trim().take(200).ifEmpty { "下载失败" }
        }
    }
}
