package com.brucetools.bluewhale

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class TaskStatus { QUEUED, RUNNING, DONE, FAILED, CANCELED }
enum class Kind { VIDEO, AUDIO }

data class DownloadTask(
    val id: String = UUID.randomUUID().toString().take(12),
    val url: String,
    val kind: Kind = Kind.VIDEO,
    val status: TaskStatus = TaskStatus.QUEUED,
    val title: String = "",
    val progress: Float = 0f,
    val line: String = "",
    val error: String = "",
    val fileUri: String = "",
    val mime: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("url", url); put("kind", kind.name); put("status", status.name)
        put("title", title); put("progress", progress.toDouble()); put("error", error)
        put("fileUri", fileUri); put("mime", mime); put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(o: JSONObject): DownloadTask {
            var status = runCatching { TaskStatus.valueOf(o.getString("status")) }.getOrDefault(TaskStatus.FAILED)
            // 被系统杀掉时正在下的任务，重启后标成失败，让用户点重试
            if (status == TaskStatus.RUNNING || status == TaskStatus.QUEUED) status = TaskStatus.FAILED
            return DownloadTask(
                id = o.getString("id"), url = o.getString("url"),
                kind = runCatching { Kind.valueOf(o.optString("kind")) }.getOrDefault(Kind.VIDEO),
                status = status, title = o.optString("title"),
                progress = o.optDouble("progress", 0.0).toFloat(),
                error = o.optString("error").ifEmpty { if (status == TaskStatus.FAILED) "下载被中断，请重试" else "" },
                fileUri = o.optString("fileUri"), mime = o.optString("mime"),
                createdAt = o.optLong("createdAt"),
            )
        }
    }
}

/** 下载任务列表：内存里一份 StateFlow，改动时写回 files/tasks.json。 */
class TaskStore(context: Context) {
    private val file = File(context.filesDir, "tasks.json")
    private val _tasks = MutableStateFlow(load())
    val tasks: StateFlow<List<DownloadTask>> = _tasks

    private fun load(): List<DownloadTask> = runCatching {
        val arr = JSONArray(file.readText())
        List(arr.length()) { DownloadTask.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun save(list: List<DownloadTask>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        val tmp = File(file.parentFile, "tasks.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file)
    }

    fun add(task: DownloadTask) {
        _tasks.update { listOf(task) + it }
        save(_tasks.value)
    }

    fun update(id: String, persist: Boolean = true, change: (DownloadTask) -> DownloadTask) {
        _tasks.update { list -> list.map { if (it.id == id) change(it) else it } }
        if (persist) save(_tasks.value)
    }

    fun remove(id: String) {
        _tasks.update { list -> list.filterNot { it.id == id } }
        save(_tasks.value)
    }

    fun clearFinished() {
        _tasks.update { list -> list.filter { it.status == TaskStatus.QUEUED || it.status == TaskStatus.RUNNING } }
        save(_tasks.value)
    }

    fun get(id: String) = _tasks.value.firstOrNull { it.id == id }
    fun nextQueued() = _tasks.value.lastOrNull { it.status == TaskStatus.QUEUED }
}
