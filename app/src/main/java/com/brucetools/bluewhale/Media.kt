package com.brucetools.bluewhale

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 压缩 / 转 MP4 / 提取音频 / 裁剪（0.1.3）。
 *
 * 用下载内核里自带的 ffmpeg（libffmpeg.so，含 libx264、libmp3lame、aac），手机上只有软件编码。
 * 输入先复制到 App 缓存，处理结果核对过才存进「下载/BlueWhale」，原文件不动；
 * 取消或失败只删缓存里的半成品；压缩后没变小就不保存并提示。
 */
object Media {
    const val TAG = "BlueWhale-Media"
    const val WECHAT_LIMIT = 25_000_000L
    private const val WECHAT_TARGET = 23_000_000L

    enum class Op(val title: String) { COMPRESS("压缩视频"), CONVERT("转 MP4"), AUDIO("提取音频"), TRIM("裁剪片段") }
    enum class Preset(val title: String, val desc: String) {
        WECHAT("发微信", "25 MB 以内"), QUALITY("清晰优先", "最高 1080p"), SMALL("最小体积", "720p，最小")
    }

    data class Info(
        val duration: Double, val width: Int, val height: Int, val vcodec: String, val pix: String,
        val acodec: String, val size: Long,
    ) {
        val hasVideo get() = vcodec.isNotEmpty()
        val hasAudio get() = acodec.isNotEmpty()
        fun describe(): String = buildString {
            if (hasVideo) append("${width}×${height} · ") else append("纯音频 · ")
            append(clock(duration)); append(" · "); append(mb(size))
        }
    }

    data class Result(
        val ok: Boolean, val message: String, val uri: Uri? = null, val mime: String = "",
        val name: String = "", val outSize: Long = 0, val duration: Double = 0.0, val reencoded: Boolean = true,
        val status: String = if (ok) "ok" else "error",
    )

    class MediaError(msg: String) : Exception(msg)

    // ------------------------------------------------------------------ ffmpeg
    private fun ffmpeg(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    private fun env(ctx: Context): Map<String, String> {
        val p = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        return mapOf(
            "LD_LIBRARY_PATH" to listOf("python", "ffmpeg", "aria2c").joinToString(":") { "${p.absolutePath}/$it/usr/lib" },
            "HOME" to ctx.cacheDir.absolutePath, "TMPDIR" to ctx.cacheDir.absolutePath,
        )
    }

    /** 跑一次 ffmpeg。onTime 收到已处理的秒数。返回 (退出码, stderr 末尾)。 */
    private fun exec(ctx: Context, args: List<String>, job: Job?, onTime: ((Double) -> Unit)? = null): Pair<Int, String> {
        val cmd = listOf(ffmpeg(ctx).absolutePath, "-hide_banner", "-nostdin", "-y") + args
        val pb = ProcessBuilder(cmd)
        pb.environment().putAll(env(ctx))
        val proc = try { pb.start() } catch (e: Exception) { throw MediaError("视频处理组件启动失败，请在「更多」里点「更新下载内核」后重试") }
        job?.attach(proc)
        val tail = ArrayDeque<String>()
        val errThread = Thread {
            proc.errorStream.bufferedReader().forEachLine { synchronized(tail) { tail.addLast(it); while (tail.size > 40) tail.removeFirst() } }
        }.apply { start() }
        proc.inputStream.bufferedReader().forEachLine { line ->
            if (onTime != null && (line.startsWith("out_time_us=") || line.startsWith("out_time_ms="))) {
                line.substringAfter('=').toLongOrNull()?.let { onTime(it / 1e6) }
            }
        }
        val code = proc.waitFor()
        errThread.join(3000)
        job?.attach(null)
        return code to synchronized(tail) { tail.joinToString("\n") }
    }

    /** 用 `ffmpeg -i` 的输出读信息（不依赖 ffprobe）。 */
    fun probe(ctx: Context, f: File): Info {
        if (!f.isFile) throw MediaError("找不到这个文件")
        val (_, err) = exec(ctx, listOf("-i", f.absolutePath), null)
        val dur = Regex("""Duration: (\d+):(\d+):(\d+(?:\.\d+)?)""").find(err)?.destructured?.let { (h, m, s) ->
            h.toDouble() * 3600 + m.toDouble() * 60 + s.toDouble()
        } ?: 0.0
        val video = err.lineSequence().firstOrNull { "Video:" in it && "attached pic" !in it }
        val audio = err.lineSequence().firstOrNull { "Audio:" in it }
        if (video == null && audio == null) throw MediaError("这个文件打不开：可能已损坏，或者不是视频/音频文件")
        val vcodec = video?.substringAfter("Video: ")?.substringBefore(' ')?.trimEnd(',') ?: ""
        val wh = video?.let { Regex("""(\d{2,5})x(\d{2,5})""").find(it) }
        val pix = video?.let { Regex("""\b(yuvj?\d{3}p\w*|nv12|rgb\w*|bgr\w*|gray\w*)""").find(it)?.value } ?: ""
        val acodec = audio?.substringAfter("Audio: ")?.substringBefore(' ')?.trimEnd(',') ?: ""
        return Info(dur, wh?.groupValues?.get(1)?.toInt() ?: 0, wh?.groupValues?.get(2)?.toInt() ?: 0,
            vcodec, pix, acodec, f.length())
    }

    fun hasEncoders(ctx: Context): String {
        val p = ProcessBuilder(listOf(ffmpeg(ctx).absolutePath, "-hide_banner", "-encoders"))
        p.environment().putAll(env(ctx)); p.redirectErrorStream(true)
        val out = runCatching { p.start().inputStream.bufferedReader().readText() }.getOrDefault("")
        return listOf("libx264", "libmp3lame", "aac", "libvpx-vp9", "libopus").joinToString(" ") { e ->
            e + "=" + (if (Regex("""\s$e\s""").containsMatchIn(out)) "yes" else "no")
        }
    }

    private fun scale(cap: Int?): String =
        if (cap == null) "scale=trunc(iw/2)*2:trunc(ih/2)*2"
        else "scale='if(gte(iw,ih),-2,trunc(min($cap,iw)/2)*2)':'if(gte(iw,ih),trunc(min($cap,ih)/2)*2,-2)'"

    private fun x264(crf: Int? = null, kbps: Int? = null): List<String> {
        val a = listOf("-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-profile:v", "high")
        return if (kbps != null) a + listOf("-b:v", "${kbps}k", "-maxrate", "${(kbps * 1.4).toInt()}k", "-bufsize", "${kbps * 2}k")
        else a + listOf("-crf", "$crf")
    }

    fun friendly(err: String): String {
        val s = err.lowercase()
        return when {
            "no space left" in s -> "手机存储空间不够了，清理一下再试"
            "permission denied" in s -> "没有权限读写这个文件"
            "invalid data found" in s || "moov atom not found" in s -> "这个视频文件不完整或已损坏"
            "matches no streams" in s || "does not contain any stream" in s -> "这个文件里没有需要的画面或声音"
            "unknown encoder" in s || "encoder not found" in s -> "视频处理组件不完整，请在「更多」里点「更新下载内核」"
            else -> "处理失败了，这个视频的格式可能比较特殊"
        }
    }

    fun parseTime(text: String): Double? {
        val t = text.trim().replace('：', ':').replace('，', '.').replace(',', '.')
        if (t.isEmpty()) return null
        if (!Regex("""\d+(:\d+){0,2}(\.\d+)?""").matches(t)) throw MediaError("时间格式不对：「$text」，请写成 00:10 或 1:02:30")
        return t.split(':').fold(0.0) { acc, p -> acc * 60 + p.toDouble() }
    }

    fun clock(sec: Double): String {
        val s = sec.roundToInt(); val h = s / 3600; val m = s % 3600 / 60; val r = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, r) else "%d:%02d".format(m, r)
    }

    fun mb(n: Long) = if (n >= 1048576) "%.1f MB".format(n / 1048576.0) else "%.0f KB".format(n / 1024.0)

    // ------------------------------------------------------------------ 任务
    class Job(
        private val ctx: Context, private val input: File, private val displayName: String,
        val op: Op, val preset: Preset = Preset.WECHAT, val audioFmt: String = "mp3",
        val start: String = "", val end: String = "",
    ) {
        @Volatile var cancelled = false; private set
        @Volatile private var proc: Process? = null
        private val work = File(ctx.cacheDir, "media_work").apply { mkdirs() }
        private val stem = displayName.substringBeforeLast('.').ifEmpty { "视频" }
        private val srcExt = displayName.substringAfterLast('.', "mp4").lowercase()

        fun attach(p: Process?) { proc = p; if (p != null && cancelled) p.destroyForcibly() }
        fun cancel() { cancelled = true; proc?.destroyForcibly() }

        fun run(progress: (Int, String) -> Unit): Result {
            return try {
                val info = probe(ctx, input)
                if (cancelled) return cancelledResult()
                when (op) {
                    Op.COMPRESS -> compress(info, progress)
                    Op.CONVERT -> convert(info, progress)
                    Op.AUDIO -> audio(info, progress)
                    Op.TRIM -> trim(info, progress)
                }
            } catch (e: MediaError) {
                if (cancelled) cancelledResult() else Result(false, e.message ?: "处理失败")
            } catch (e: Exception) {
                Log.e(TAG, "media job failed", e)
                if (cancelled) cancelledResult() else Result(false, "处理失败了，请重试")
            } finally {
                work.listFiles()?.forEach { it.delete() }   // 半成品一律删掉
            }
        }

        private fun cancelledResult() = Result(false, "已取消，没有保存任何文件", status = "cancelled")

        /** 跑一次，成功（输出存在且时长对）返回文件，否则 null。 */
        private fun attempt(args: List<String>, ext: String, dur: Double, progress: (Int, String) -> Unit,
                            label: String, checkDuration: Boolean = true): File? {
            if (cancelled) return null
            val out = File(work, "out_${System.nanoTime()}.$ext")
            progress(0, label)
            val (code, err) = exec(ctx, listOf("-loglevel", "error", "-progress", "pipe:1", "-nostats") + args + out.absolutePath, this) { t ->
                if (dur > 0) progress(min(99, (t / dur * 100).toInt()), label)
            }
            lastErr = err
            if (cancelled || code != 0 || !out.isFile || out.length() == 0L) { out.delete(); return null }
            if (checkDuration && dur > 0) {
                val got = runCatching { probe(ctx, out).duration }.getOrDefault(0.0)
                if (abs(got - dur) > max(1.0, dur * 0.02)) { Log.w(TAG, "duration mismatch $got vs $dur"); out.delete(); return null }
            }
            return out
        }

        private var lastErr = ""

        private fun fail(): Nothing = throw MediaError(if (cancelled) "已取消" else friendly(lastErr).also { Log.w(TAG, "ffmpeg: $lastErr") })

        private fun save(f: File, name: String, mime: String, msg: String, reencoded: Boolean = true): Result {
            val named = File(work, name)
            if (!f.renameTo(named)) f.copyTo(named, true)
            val size = named.length()
            val dur = runCatching { probe(ctx, named).duration }.getOrDefault(0.0)
            val uri = Downloader.saveToDownloads(ctx, named, mime)
            return Result(true, msg, uri, mime, name, size, dur, reencoded)
        }

        private fun videoArgs(vf: String, venc: List<String>, abr: Int, info: Info) =
            listOf("-i", input.absolutePath, "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn", "-vf", vf) + venc +
                (if (info.hasAudio) listOf("-c:a", "aac", "-b:a", "${abr}k", "-ac", "2") else emptyList()) +
                listOf("-movflags", "+faststart")

        private fun compress(info: Info, progress: (Int, String) -> Unit): Result {
            if (!info.hasVideo) throw MediaError("这是纯音频文件，不能压缩视频。可以用「提取音频」")
            val name = "${stem}_压缩.mp4"
            if (preset == Preset.WECHAT) {
                if (info.size <= WECHAT_LIMIT) return Result(false, "这个视频只有 ${mb(info.size)}，本来就在 25 MB 以内，可以直接发微信", status = "already_small")
                if (info.duration <= 0) throw MediaError("读不出视频时长，没法算压缩码率")
                val abr = if (!info.hasAudio) 0 else if (info.duration <= 600) 96 else 64
                var vk = ((WECHAT_TARGET * 8 / info.duration / 1000 - abr) * 0.97).toInt()
                if (vk < 120) throw MediaError("视频太长（${clock(info.duration)}），压到 25 MB 以内会糊得没法看。建议先「裁剪片段」")
                val short = min(info.width, info.height).takeIf { it > 0 } ?: 1080
                repeat(3) { round ->
                    val cap = min(short, if (vk >= 2000) 1080 else if (vk >= 700) 720 else if (vk >= 300) 480 else 360)
                    val out = attempt(videoArgs(scale(cap), x264(kbps = vk), abr, info), "mp4", info.duration, progress,
                        if (round == 0) "压缩中" else "体积略超，再压一次") ?: fail()
                    if (out.length() <= WECHAT_LIMIT) return finishCompress(info, out, name, "，在 25 MB 以内，可以直接发微信")
                    vk = (vk * WECHAT_LIMIT * 0.9 / out.length()).toInt()
                    out.delete()
                    if (vk < 120) return@repeat
                }
                throw MediaError("这个视频怎么压都超过 25 MB，建议先「裁剪片段」截短一点")
            }
            val (cap, crf, abr) = if (preset == Preset.QUALITY) Triple(1080, 23, 128) else Triple(720, 28, 96)
            val out = attempt(videoArgs(scale(cap), x264(crf = crf), abr, info), "mp4", info.duration, progress, "压缩中") ?: fail()
            return finishCompress(info, out, name, "")
        }

        private fun finishCompress(info: Info, out: File, name: String, extra: String): Result {
            val n = out.length()
            if (n >= info.size) {
                out.delete()
                return Result(false, "压缩后没有变小（原视频已经压得很好了，${mb(info.size)}），没有保存新文件", status = "not_smaller")
            }
            val saved = 100 - n * 100 / info.size
            return save(out, name, "video/mp4", "压缩完成：${mb(info.size)} → ${mb(n)}（小了 $saved%）$extra")
        }

        private fun convert(info: Info, progress: (Int, String) -> Unit): Result {
            if (!info.hasVideo) throw MediaError("这是纯音频文件，请用「提取音频」")
            val name = if (srcExt == "mp4") "${stem}_转换.mp4" else "$stem.mp4"
            val copyable = info.vcodec == "h264" && info.pix.startsWith("yuv420p") || info.vcodec == "h264" && info.pix.startsWith("yuvj420p")
            if (copyable && (info.acodec == "aac" || !info.hasAudio)) {
                attempt(listOf("-i", input.absolutePath, "-map", "0:v:0", "-map", "0:a:0?", "-c", "copy", "-sn", "-dn",
                    "-movflags", "+faststart"), "mp4", info.duration, progress, "转封装")?.let {
                    return save(it, name, "video/mp4", "已转成 MP4（${mb(it.length())}，没有重新编码）", reencoded = false)
                }
            }
            val out = attempt(videoArgs(scale(null), x264(crf = 20), 192, info), "mp4", info.duration, progress, "转换中") ?: fail()
            return save(out, name, "video/mp4", "已转成 MP4（H.264 + AAC，${mb(out.length())}）")
        }

        private fun audio(info: Info, progress: (Int, String) -> Unit): Result {
            if (!info.hasAudio) throw MediaError("这个视频没有声音，提取不出音频")
            val mp3 = audioFmt == "mp3"
            val name = if (srcExt == audioFmt) "${stem}_音频.$audioFmt" else "$stem.$audioFmt"
            val codec = when {
                mp3 -> listOf("-c:a", "libmp3lame", "-q:a", "2")
                info.acodec == "aac" -> listOf("-c:a", "copy")
                else -> listOf("-c:a", "aac", "-b:a", "192k")
            }
            val out = attempt(listOf("-i", input.absolutePath, "-map", "0:a:0", "-vn", "-sn", "-dn") + codec,
                audioFmt, info.duration, progress, "提取音频") ?: fail()
            return save(out, name, if (mp3) "audio/mpeg" else "audio/mp4", "音频已保存（${audioFmt.uppercase()}，${mb(out.length())}）")
        }

        private fun trim(info: Info, progress: (Int, String) -> Unit): Result {
            val s = parseTime(start) ?: 0.0
            var e = parseTime(end)
            if (info.duration > 0 && s >= info.duration) throw MediaError("开始时间超过了视频长度（一共 ${clock(info.duration)}）")
            if (e == null || (info.duration > 0 && e > info.duration)) e = info.duration
            if (e <= s) throw MediaError("结束时间要晚于开始时间")
            val len = e - s
            val ext = srcExt.takeIf { it in setOf("mp4", "mov", "mkv", "webm", "m4v", "mp3", "m4a") } ?: "mp4"
            val copy = attempt(listOf("-ss", "%.3f".format(s), "-i", input.absolutePath, "-t", "%.3f".format(len),
                "-map", "0:v:0?", "-map", "0:a:0?", "-c", "copy", "-sn", "-dn", "-avoid_negative_ts", "make_zero"),
                ext, len, progress, "裁剪中", checkDuration = false)
            if (copy != null) {
                val got = runCatching { probe(ctx, copy).duration }.getOrDefault(0.0)
                if (abs(got - len) <= 1.5) return save(copy, "${stem}_片段.$ext", mimeFor(ext),
                    "片段已保存：${clock(got)}（没有重新编码，画质不变）", reencoded = false)
                copy.delete()
            }
            if (cancelled) throw MediaError("已取消")
            val out = if (info.hasVideo) attempt(listOf("-ss", "%.3f".format(s), "-i", input.absolutePath, "-t", "%.3f".format(len),
                "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn", "-vf", scale(null)) + x264(crf = 20) +
                listOf("-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart"), "mp4", len, progress, "精确裁剪", checkDuration = false)
            else attempt(listOf("-ss", "%.3f".format(s), "-i", input.absolutePath, "-t", "%.3f".format(len),
                "-map", "0:a:0", "-vn", "-c:a", "aac", "-b:a", "192k"), "m4a", len, progress, "精确裁剪", checkDuration = false)
            out ?: fail()
            val e2 = if (info.hasVideo) "mp4" else "m4a"
            return save(out, "${stem}_片段.$e2", mimeFor(e2), "片段已保存（${clock(len)}）")
        }
    }

    fun mimeFor(ext: String) = when (ext) {
        "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"; else -> "video/mp4"
    }

    // ------------------------------------------------------------------ 界面状态（跨 Activity 重建保留）
    data class Ui(
        val open: Boolean = false, val loading: Boolean = false, val name: String = "", val info: Info? = null,
        val error: String = "", val op: Op = Op.COMPRESS, val preset: Preset = Preset.WECHAT, val audioFmt: String = "mp3",
        val start: String = "", val end: String = "", val running: Boolean = false, val progress: Int = 0,
        val stage: String = "", val result: Result? = null,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui
    private var input: File? = null
    private var job: Job? = null

    fun set(f: (Ui) -> Ui) = _ui.update(f)

    fun close() { if (!_ui.value.running) _ui.value = Ui() }

    /** 打开一个文件：复制到缓存并读信息。 */
    fun load(app: BlueWhaleApp, uri: Uri, nameHint: String = "") {
        if (_ui.value.running) return
        val name = nameHint.ifEmpty { displayName(app, uri) }
        _ui.value = Ui(open = true, loading = true, name = name)
        app.appScope.launch(Dispatchers.IO) {
            try {
                if (app.engine.value !is EngineState.Ready) throw MediaError("下载内核还在准备，请稍等几秒再试")
                val dir = File(app.cacheDir, "media_in").apply { deleteRecursively(); mkdirs() }
                val ext = name.substringAfterLast('.', "mp4").take(5)
                val f = File(dir, "input.$ext")
                app.contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { i.copyTo(it, 1 shl 16) } }
                    ?: throw MediaError("读不了这个文件")
                input = f
                val info = probe(app, f)
                _ui.update { it.copy(loading = false, info = info, op = if (info.hasVideo) it.op else Op.AUDIO) }
            } catch (e: Exception) {
                _ui.update { it.copy(loading = false, error = (e as? MediaError)?.message ?: "读取文件失败") }
            }
        }
    }

    fun start(app: BlueWhaleApp) {
        val u = _ui.value; val f = input ?: return
        if (u.running || u.info == null) return
        try { parseTime(u.start); parseTime(u.end) } catch (e: MediaError) { _ui.update { it.copy(error = e.message ?: "") }; return }
        val j = Job(app, f, u.name, u.op, u.preset, u.audioFmt, u.start, u.end)
        job = j
        _ui.update { it.copy(running = true, progress = 0, stage = "准备中", result = null, error = "") }
        app.appScope.launch(Dispatchers.IO) {
            val r = j.run { p, s -> _ui.update { it.copy(progress = p, stage = s) } }
            job = null
            Log.i(TAG, "result ${r.status}: ${r.message}")
            _ui.update { it.copy(running = false, progress = if (r.ok) 100 else 0, result = r) }
        }
    }

    fun cancel() { job?.cancel() }

    fun displayName(ctx: Context, uri: Uri): String =
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "视频.mp4"

    // ------------------------------------------------------------------ 自动化测试（CI 模拟器）
    /** 用自带 ffmpeg 现场生成样片，逐项跑一遍，结果写 logcat（MEDIA_* 行）。 */
    suspend fun selfTest(app: BlueWhaleApp) = withContext(Dispatchers.IO) {
        fun log(s: String) = Log.i(TAG, s)
        for (i in 0 until 120) { if (app.engine.value is EngineState.Ready) break; kotlinx.coroutines.delay(1000) }
        log("MEDIA_ENCODERS " + hasEncoders(app))
        val dir = File(app.cacheDir, "media_selftest").apply { deleteRecursively(); mkdirs() }
        fun gen(name: String, secs: Int, size: String, v: List<String>, a: List<String>): File {
            val f = File(dir, name)
            val (code, err) = exec(app, listOf("-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=s=$size:r=25:d=$secs",
                "-f", "lavfi", "-i", "sine=f=440:d=$secs") + v + a + listOf("-shortest", f.absolutePath), null)
            log("MEDIA_GEN $name code=$code size=${f.length()} ${err.take(200)}")
            return f
        }
        val mkv = gen("样片 测试 🐳.mkv", 20, "1280x720", listOf("-c:v", "libx264", "-preset", "ultrafast", "-crf", "12", "-pix_fmt", "yuv444p"), listOf("-c:a", "libmp3lame"))
        val webm = gen("网页 视频.webm", 8, "640x360", listOf("-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-b:v", "800k"), listOf("-c:a", "libopus"))
        val mp4 = gen("已是h264.mp4", 20, "1280x720", listOf("-c:v", "libx264", "-preset", "ultrafast", "-crf", "16", "-pix_fmt", "yuv420p"), listOf("-c:a", "aac"))
        fun run(tag: String, src: File, op: Op, preset: Preset = Preset.SMALL, fmt: String = "mp3", s: String = "", e: String = ""): Result {
            val t0 = System.currentTimeMillis()
            val r = Job(app, src, src.name, op, preset, fmt, s, e).run { _, _ -> }
            log("MEDIA_$tag ${if (r.ok) "OK" else "FAIL"} status=${r.status} name=${r.name} size=${r.outSize} dur=${"%.2f".format(r.duration)} reencoded=${r.reencoded} ms=${System.currentTimeMillis() - t0} msg=${r.message}")
            return r
        }
        run("COMPRESS_SMALL", mkv, Op.COMPRESS, Preset.SMALL)
        run("COMPRESS_QUALITY", mkv, Op.COMPRESS, Preset.QUALITY)
        run("WECHAT_SMALLFILE", webm, Op.COMPRESS, Preset.WECHAT)       // 应为 already_small
        run("CONVERT_MKV", mkv, Op.CONVERT)
        run("CONVERT_WEBM", webm, Op.CONVERT)
        run("CONVERT_COPY", mp4, Op.CONVERT)                           // 应 reencoded=false
        run("MP3", mkv, Op.AUDIO, fmt = "mp3")
        run("M4A", mp4, Op.AUDIO, fmt = "m4a")
        run("TRIM", mp4, Op.TRIM, s = "00:05", e = "00:15")
        // 取消：大一点的样片，进度过 3% 就取消，确认缓存里没有半成品、下载目录没新增
        val big = gen("取消测试.mp4", 60, "1920x1080", listOf("-c:v", "libx264", "-preset", "ultrafast", "-crf", "14", "-pix_fmt", "yuv420p"), listOf("-c:a", "aac"))
        val before = Downloader.countSaved(app)
        val j = Job(app, big, big.name, Op.COMPRESS, Preset.QUALITY)
        var pct = 0
        val th = Thread { val r = j.run { p, _ -> pct = p }; log("MEDIA_CANCEL_RESULT status=${r.status}") }.apply { start() }
        for (i in 0 until 600) { if (pct >= 3 || !th.isAlive) break; Thread.sleep(100) }
        val wasRunning = th.isAlive
        j.cancel(); th.join(30000)
        val leftovers = File(app.cacheDir, "media_work").listFiles()?.size ?: 0
        val after = Downloader.countSaved(app)
        log("MEDIA_CANCEL ${if (wasRunning && leftovers == 0 && after == before) "OK" else "FAIL"} running=$wasRunning pct=$pct leftovers=$leftovers saved_before=$before after=$after")
        dir.deleteRecursively()
        log("MEDIA_SELFTEST_DONE")
    }
}
