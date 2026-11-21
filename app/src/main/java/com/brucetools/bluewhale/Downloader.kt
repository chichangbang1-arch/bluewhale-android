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

    /** 下载一个任务；成功返回 (文件 Uri, 文件名, mime)，失败抛 Exception（message 是给用户看的中文）。 */
    fun run(context: Context, task: DownloadTask, onProgress: (Float, String) -> Unit): Triple<Uri, String, String> {
        val work = File(context.cacheDir, "dl/${task.id}").apply { deleteRecursively(); mkdirs() }
        val req = YoutubeDLRequest(task.url).apply {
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
        }
        try {
            YoutubeDL.getInstance().execute(req, task.id) { progress, _, line ->
                onProgress(progress.coerceIn(0f, 100f), line)
            }
        } catch (e: YoutubeDL.CanceledException) {
            work.deleteRecursively()
            throw e
        } catch (e: YoutubeDLException) {
            work.deleteRecursively()
            throw Exception(friendlyError(e.message ?: ""))
        }
        val out = work.listFiles()
            ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
            ?.maxByOrNull { it.length() }
            ?: run { work.deleteRecursively(); throw Exception("下载结束但没有找到文件，请重试") }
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
    private fun saveToDownloads(context: Context, src: File, mime: String): Uri {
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
            values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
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
