package com.brucetools.bluewhale

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 前台服务：按顺序一个一个下载队列里的任务，切到后台也不会被系统停掉。 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null
    private val app get() = application as BlueWhaleApp

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification("准备下载…", 0, true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        if (worker?.isActive != true) worker = scope.launch { loop() }
        return START_NOT_STICKY
    }

    private suspend fun loop() {
        // 第一次打开 App 时内核要解压，等它就绪
        val state = app.engine.first { it !is EngineState.Starting }
        if (state is EngineState.Failed) {
            app.tasks.tasks.value.filter { it.status == TaskStatus.QUEUED }.forEach { t ->
                app.tasks.update(t.id) { it.copy(status = TaskStatus.FAILED, error = "下载内核启动失败：${state.message}") }
            }
            stopSelf(); return
        }
        var doneThisRun = 0
        while (true) {
            val task = app.tasks.nextQueued() ?: break
            app.tasks.update(task.id) { it.copy(status = TaskStatus.RUNNING, progress = 0f, error = "") }
            var lastPush = 0L
            try {
                val (uri, name, mime) = Downloader.run(this, task) { p, line ->
                    val now = System.currentTimeMillis()
                    if (now - lastPush > 400) {
                        lastPush = now
                        app.tasks.update(task.id, persist = false) { it.copy(progress = p, line = line) }
                        notify(notification(task.title.ifEmpty { task.url }, p.toInt(), false))
                    }
                }
                doneThisRun++
                app.tasks.update(task.id) {
                    it.copy(status = TaskStatus.DONE, progress = 100f, title = name, fileUri = uri.toString(), mime = mime, line = "")
                }
            } catch (e: Downloader.Canceled) {
                app.tasks.update(task.id) { it.copy(status = TaskStatus.CANCELED, line = "") }
            } catch (e: YoutubeDL.CanceledException) {
                app.tasks.update(task.id) { it.copy(status = TaskStatus.CANCELED, line = "") }
            } catch (e: Exception) {
                app.tasks.update(task.id) { it.copy(status = TaskStatus.FAILED, error = e.message ?: "下载失败", line = "") }
            }
            delay(200)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (doneThisRun > 0) notify(notification("下载完成，文件在“下载/BlueWhale”", 100, false, ongoing = false), id = NOTIF_DONE)
        stopSelf()
    }

    private fun notification(text: String, progress: Int, indeterminate: Boolean, ongoing: Boolean = true): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, BlueWhaleApp.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("蓝鲸下载")
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .apply { if (ongoing) setProgress(100, progress, indeterminate) }
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun notify(n: Notification, id: Int = NOTIF_ID) {
        runCatching { NotificationManagerCompat.from(this).notify(id, n) }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 1
        private const val NOTIF_DONE = 2
        fun kick(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
        }
    }
}
