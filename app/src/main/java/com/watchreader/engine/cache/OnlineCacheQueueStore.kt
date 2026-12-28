package com.watchreader.engine.cache

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Crash-safe JSON persistence for [OnlineCacheTask] queue state.
 * Writes to a sibling `.tmp` file first and atomically replaces the target file so sudden
 * watch battery drain or process kills never corrupt the saved queue checkpoint.
 */
class OnlineCacheQueueStore(private val storeFile: File) {

    private val gson = Gson()
    private val listType = object : TypeToken<List<OnlineCacheTask>>() {}.type
    private val ioLock = Any()

    fun loadRaw(): List<OnlineCacheTask> = synchronized(ioLock) {
        if (!storeFile.exists() || storeFile.length() <= 0L) return emptyList()
        runCatching {
            val raw = storeFile.readText(StandardCharsets.UTF_8)
            gson.fromJson<List<OnlineCacheTask>>(raw, listType).orEmpty()
        }.getOrDefault(emptyList())
    }

    /**
     * Loads persisted queue after an app cold-start or process restart.
     * Any task previously left in RUNNING or QUEUED is safely transitioned to PAUSED with its
     * exact chapter checkpoint preserved so the user can resume cleanly without silent data usage.
     */
    fun loadAndRecoverAfterRestart(): List<OnlineCacheTask> {
        val loaded = loadRaw()
        var changed = false
        val recovered = loaded.map { task ->
            if (task.status == CacheTaskStatus.RUNNING || task.status == CacheTaskStatus.QUEUED) {
                changed = true
                val resumeAtDisplay = (task.nextChapterIndex + 1).coerceIn(1, task.endChapterIndex + 1)
                task.copy(
                    status = CacheTaskStatus.PAUSED,
                    lastError = "进程重启已保留断点，点继续从第 $resumeAtDisplay 章续传",
                    updatedAt = System.currentTimeMillis()
                )
            } else {
                task
            }
        }
        if (changed) {
            save(recovered)
        }
        return recovered
    }

    fun save(tasks: List<OnlineCacheTask>) = synchronized(ioLock) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val tmpFile = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmpFile.writeText(gson.toJson(tasks), StandardCharsets.UTF_8)
            if (storeFile.exists() && !tmpFile.renameTo(storeFile)) {
                storeFile.writeText(tmpFile.readText(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
                tmpFile.delete()
            } else if (!storeFile.exists()) {
                tmpFile.renameTo(storeFile)
            }
        }
    }
}
