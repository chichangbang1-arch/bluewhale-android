package com.brucetools.bluewhale

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val Navy = Color(0xFF061A33)
private val Card = Color(0xFF0B2A4F)
private val Cyan = Color(0xFF00B4FE)
private val Ink = Color(0xFFE8F2FF)
private val InkSoft = Color(0xFF9DB6CF)
private val Bad = Color(0xFFFF8A80)
private val Good = Color(0xFF7CE0A3)

class MainActivity : ComponentActivity() {
    private val app get() = application as BlueWhaleApp
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val updateRelease = mutableStateOf<Updater.Release?>(null)
    private val updateProgress = mutableStateOf<Int?>(null)   // null = 还没开始下载
    private val updateFile = mutableStateOf<File?>(null)
    private var installPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShare(intent)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Cyan, onPrimary = Navy, background = Navy, surface = Card,
                    onSurface = Ink, onBackground = Ink,
                )
            ) { Screen() }
        }
        handleUpdateIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // 从「安装未知应用」设置页回来：已允许就直接打开安装界面
        val f = updateFile.value
        if (installPending && f != null && packageManager.canRequestPackageInstalls()) {
            installPending = false
            Updater.install(this, f)
        }
    }

    /** 启动时自动检查（每天一次）；自动化测试可用本机地址覆盖清单并自动开始下载。 */
    private fun handleUpdateIntent(i: Intent?) {
        val override = Updater.allowedOverride(i?.getStringExtra("bw_update_url"))
        val auto = override != null && i?.getBooleanExtra("bw_update_auto", false) == true
        checkUpdate(manual = false, override = override, autoStart = auto)
    }

    fun checkUpdate(manual: Boolean, override: String? = null, autoStart: Boolean = false) {
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { Updater.check(this@MainActivity, auto = !manual, override = override) }
            if (r == null) {
                if (manual) Toast.makeText(this@MainActivity, "已是最新版本 v" + BuildConfigCompat.versionName(this@MainActivity), Toast.LENGTH_SHORT).show()
                return@launch
            }
            updateRelease.value = r
            if (autoStart) startUpdate(r)
        }
    }

    private fun startUpdate(r: Updater.Release) {
        updateProgress.value = 0
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) {
                    Updater.download(this@MainActivity, r) { p -> runOnUiThread { updateProgress.value = p } }
                }
                updateFile.value = f
                updateProgress.value = 100
                doInstall(f)
            } catch (e: Exception) {
                updateProgress.value = null
                Toast.makeText(this@MainActivity, e.message ?: "更新下载失败，请稍后重试", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun doInstall(f: File) {
        if (!Updater.install(this, f)) {
            installPending = true
            Toast.makeText(this, "请在打开的设置里允许「蓝鲸」安装应用，然后返回", Toast.LENGTH_LONG).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
        if (intent.hasExtra("bw_update_url")) handleUpdateIntent(intent)
    }

    /** 从别的 App 点“分享 → 蓝鲸下载”进来：直接加入下载。 */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = extractUrl(text)
        if (url == null) {
            Toast.makeText(this, "分享的内容里没有找到链接", Toast.LENGTH_LONG).show()
            return
        }
        enqueue(url, Kind.VIDEO)
        intent.action = null
    }

    fun enqueue(url: String, kind: Kind) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        app.tasks.add(DownloadTask(url = url, kind = kind))
        DownloadService.kick(this)
        Toast.makeText(this, "已加入下载", Toast.LENGTH_SHORT).show()
    }

    private fun openFile(t: DownloadTask, share: Boolean) {
        val uri = Uri.parse(t.fileUri)
        val i = if (share) Intent(Intent.ACTION_SEND).apply {
            type = t.mime.ifEmpty { "video/*" }; putExtra(Intent.EXTRA_STREAM, uri)
        } else Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, t.mime.ifEmpty { "video/*" }) }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(i, if (share) "分享到" else "打开方式")) }
            .onFailure { Toast.makeText(this, "没有能打开这个文件的应用", Toast.LENGTH_LONG).show() }
    }

    private fun updateEngine() {
        Toast.makeText(this, "正在更新下载内核…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                runCatching {
                    when (YoutubeDL.getInstance().updateYoutubeDL(this@MainActivity)) {
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "下载内核已是最新"
                        else -> "下载内核已更新到 " + (YoutubeDL.getInstance().versionName(this@MainActivity) ?: "")
                    }
                }.getOrElse { "更新失败：" + (it.message ?: "网络错误") }
            }
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen() {
        val tasks by app.tasks.tasks.collectAsState()
        val engine by app.engine.collectAsState()
        var url by remember { mutableStateOf("") }
        var kind by remember { mutableStateOf(Kind.VIDEO) }
        var menu by remember { mutableStateOf(false) }
        UpdateDialog()

        Column(
            Modifier.fillMaxSize().background(Navy).statusBarsPadding().navigationBarsPadding().imePadding()
                .padding(horizontal = 16.dp)
        ) {
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_whale), null, Modifier.size(40.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("蓝鲸视频下载器", color = Ink, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    Text(
                        when (val e = engine) {
                            EngineState.Starting -> "首次启动，正在准备下载内核…"
                            EngineState.Ready -> "Android 版 ${BuildConfigCompat.versionName(this@MainActivity)} · 免费"
                            is EngineState.Failed -> "下载内核启动失败：${e.message}"
                        },
                        color = if (engine is EngineState.Failed) Bad else InkSoft, fontSize = 12.sp
                    )
                }
                Box {
                    TextButton(onClick = { menu = true }) { Text("更多", color = Cyan) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("检查 App 更新") }, onClick = { menu = false; checkUpdate(manual = true) })
                        DropdownMenuItem(text = { Text("更新下载内核") }, onClick = { menu = false; updateEngine() })
                        DropdownMenuItem(text = { Text("清除已结束的记录") }, onClick = { menu = false; app.tasks.clearFinished() })
                        var stats by remember { mutableStateOf(Stats.enabled(this@MainActivity)) }
                        DropdownMenuItem(
                            text = { Text("匿名使用统计：" + if (stats) "开" else "关") },
                            onClick = {
                                stats = !stats; Stats.setEnabled(this@MainActivity, stats)
                                Toast.makeText(this@MainActivity,
                                    if (stats) "已开启匿名使用统计（只含随机编号、版本和系统，不含下载记录）" else "已关闭匿名使用统计",
                                    Toast.LENGTH_LONG).show()
                            })
                    }
                }
            }

            val focus = androidx.compose.ui.platform.LocalFocusManager.current
            val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
            Surface(color = Card, shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = url, onValueChange = { url = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("粘贴视频链接（抖音、B站、YouTube、TikTok、X…）", color = InkSoft, fontSize = 14.sp) },
                        singleLine = false, maxLines = 3,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = {
                            val cm = getSystemService(ClipboardManager::class.java)
                            url = cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
                        }) { Text("粘贴") }
                        FilterChip(selected = kind == Kind.VIDEO, onClick = { kind = Kind.VIDEO }, label = { Text("视频") })
                        FilterChip(selected = kind == Kind.AUDIO, onClick = { kind = Kind.AUDIO }, label = { Text("仅音频") })
                        Spacer(Modifier.weight(1f))
                        Button(onClick = {
                            val u = extractUrl(url)
                            if (u == null) Toast.makeText(this@MainActivity, "没有找到链接", Toast.LENGTH_SHORT).show()
                            else { enqueue(u, kind); url = ""; focus.clearFocus(); keyboard?.hide() }
                        }) { Text("下载", fontWeight = FontWeight.Bold) }
                    }
                    Text("也可以在抖音、B站等 App 里点「分享」→ 选「蓝鲸下载」。文件保存在手机的“下载/BlueWhale”文件夹。",
                        color = InkSoft, fontSize = 12.sp)
                }
            }

            Spacer(Modifier.height(14.dp))
            Text("下载任务（${tasks.size}）", color = Ink, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            if (tasks.isEmpty()) {
                Text("还没有任务。", color = InkSoft, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            }
            // 新任务加在最前面：任务数变多时自动滚回顶部，让用户马上看到刚加的任务
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            val newestId = tasks.firstOrNull()?.id
            LaunchedEffect(newestId) { if (newestId != null) listState.animateScrollToItem(0) }
            LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                items(tasks, key = { it.id }) { t -> TaskRow(t) }
            }
        }
    }

    @Composable
    private fun UpdateDialog() {
        val r = updateRelease.value ?: return
        val progress = updateProgress.value
        val file = updateFile.value
        AlertDialog(
            onDismissRequest = { if (progress == null || file != null) updateRelease.value = null },
            title = { Text("发现新版本 v${r.versionName}") },
            text = {
                Column {
                    if (r.notes.isNotBlank()) Text(r.notes, fontSize = 14.sp)
                    if (progress != null && file == null) {
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        Text("正在下载 $progress%（${r.size / 1048576} MB）", color = InkSoft, fontSize = 12.sp)
                    }
                    if (file != null) {
                        Spacer(Modifier.height(8.dp))
                        Text("已下载并核对，点「安装」完成升级（下载记录会保留）。", color = InkSoft, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = progress == null || file != null,
                    onClick = { if (file != null) doInstall(file) else startUpdate(r) }
                ) { Text(if (file != null) "安装" else "更新") }
            },
            dismissButton = {
                if (progress == null) TextButton(onClick = { updateRelease.value = null }) { Text("以后再说") }
            }
        )
    }

    @Composable
    private fun TaskRow(t: DownloadTask) {
        Surface(color = Card, shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(t.title.ifEmpty { t.url }, color = Ink, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                when (t.status) {
                    TaskStatus.QUEUED -> Text("排队中", color = InkSoft, fontSize = 12.sp)
                    TaskStatus.RUNNING -> {
                        LinearProgressIndicator(progress = { t.progress / 100f }, modifier = Modifier.fillMaxWidth(), color = Cyan)
                        Text(if (t.progress > 0f) "下载中 ${"%.0f".format(t.progress)}%" else if (t.line.startsWith("正在打开抖音")) t.line else "解析中…", color = InkSoft, fontSize = 12.sp)
                    }
                    TaskStatus.DONE -> Text("已完成 · ${if (t.kind == Kind.AUDIO) "音频" else "视频"}", color = Good, fontSize = 12.sp)
                    TaskStatus.FAILED -> Text("失败：${t.error}", color = Bad, fontSize = 12.sp)
                    TaskStatus.CANCELED -> Text("已取消", color = InkSoft, fontSize = 12.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (t.status) {
                        TaskStatus.DONE -> {
                            TextButton(onClick = { openFile(t, false) }) { Text("打开") }
                            TextButton(onClick = { openFile(t, true) }) { Text("分享") }
                        }
                        TaskStatus.RUNNING, TaskStatus.QUEUED -> TextButton(onClick = {
                            if (t.status == TaskStatus.RUNNING) Downloader.cancel(t.id)
                            else app.tasks.update(t.id) { it.copy(status = TaskStatus.CANCELED) }
                        }) { Text("取消") }
                        TaskStatus.FAILED, TaskStatus.CANCELED -> TextButton(onClick = {
                            app.tasks.update(t.id) { it.copy(status = TaskStatus.QUEUED, error = "", progress = 0f) }
                            DownloadService.kick(this@MainActivity)
                        }) { Text("重试") }
                    }
                    if (t.status != TaskStatus.RUNNING) TextButton(onClick = { app.tasks.remove(t.id) }) { Text("删除记录", color = InkSoft) }
                }
            }
        }
    }
}

object BuildConfigCompat {
    fun versionName(ctx: android.content.Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }.getOrDefault("")
}
