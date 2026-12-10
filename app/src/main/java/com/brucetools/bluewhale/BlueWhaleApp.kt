package com.brucetools.bluewhale

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 下载内核（Python + yt-dlp + FFmpeg）初始化状态。 */
sealed interface EngineState {
    data object Starting : EngineState
    data object Ready : EngineState
    data class Failed(val message: String) : EngineState
}

class BlueWhaleApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _engine = MutableStateFlow<EngineState>(EngineState.Starting)
    val engine: StateFlow<EngineState> = _engine
    lateinit var tasks: TaskStore
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        tasks = TaskStore(this)
        createChannel()
        appScope.launch(Dispatchers.IO) { Stats.maybePing(this@BlueWhaleApp) }
        appScope.launch(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().init(this@BlueWhaleApp)
                FFmpeg.getInstance().init(this@BlueWhaleApp)
                _engine.value = EngineState.Ready
            } catch (e: Throwable) {
                Log.e(TAG, "engine init failed", e)
                _engine.value = EngineState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "下载进度", NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        const val TAG = "BlueWhale"
        const val CHANNEL_ID = "downloads"
        lateinit var instance: BlueWhaleApp
            private set
    }
}
