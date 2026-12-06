package com.example.voicenote.watch.data

import android.content.Context
import com.example.voicenote.watch.util.Recordings
import org.json.JSONArray
import java.io.File
import java.util.UUID

/** 手表本地录音库，持久化到 files/recordings.json（与手机端一致）。 */
class WatchRecordingRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val metadataFile = File(appContext.filesDir, "recordings.json")
    private val lock = Any()
    private var current: List<WatchRecording> = emptyList()

    init {
        val loaded = readFromDisk()
        // 上次异常退出时残留的“上传中”恢复为待上传。
        var changed = false
        current = loaded.map {
            if (it.status == UploadStatus.UPLOADING) {
                changed = true
                it.copy(status = UploadStatus.LOCAL)
            } else {
                it
            }
        }
        if (importOrphanFilesLocked()) {
            changed = true
        }
        if (changed) {
            persistLocked()
        }
    }

    /** 把旧版本遗留、还没有元数据的录音文件补进本地库（待上传）。 */
    private fun importOrphanFilesLocked(): Boolean {
        val known = current.mapTo(mutableSetOf()) { it.fileName }
        val now = System.currentTimeMillis()
        val orphans = Recordings.dir(appContext).listFiles { file ->
            file.isFile &&
                file.extension.equals("m4a", ignoreCase = true) &&
                file.name !in known &&
                // 正在录制的文件可能还在写入，留一点缓冲。
                now - file.lastModified() > 2_000
        } ?: return false
        if (orphans.isEmpty()) return false
        for (file in orphans) {
            current = (current + WatchRecording(
                id = UUID.randomUUID().toString(),
                fileName = file.name,
                createdAt = file.lastModified().takeIf { it > 0 }
                    ?: now,
                durationMs = 0,
                sizeBytes = file.length(),
                category = RecordingCategory.fromFileName(file.name),
                status = UploadStatus.LOCAL
            )).sortedByDescending { it.createdAt }
        }
        return true
    }

    fun snapshot(): List<WatchRecording> = synchronized(lock) { current }

    fun get(id: String): WatchRecording? = synchronized(lock) {
        current.firstOrNull { it.id == id }
    }

    fun add(recording: WatchRecording) {
        synchronized(lock) {
            current = (listOf(recording) + current)
                .sortedByDescending { it.createdAt }
            persistLocked()
        }
    }

    fun update(id: String, transform: (WatchRecording) -> WatchRecording) {
        synchronized(lock) {
            var changed = false
            current = current.map {
                if (it.id == id) {
                    changed = true
                    transform(it)
                } else {
                    it
                }
            }
            if (changed) {
                persistLocked()
            }
        }
    }

    fun delete(id: String) {
        synchronized(lock) {
            val next = current.filterNot { it.id == id }
            if (next.size != current.size) {
                current = next
                persistLocked()
            }
        }
    }

    private fun readFromDisk(): List<WatchRecording> {
        if (!metadataFile.exists()) return emptyList()
        return try {
            val array = JSONArray(metadataFile.readText())
            (0 until array.length()).mapNotNull { index ->
                WatchRecording.fromJson(
                    array.optJSONObject(index) ?: return@mapNotNull null
                )
            }.sortedByDescending { it.createdAt }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persistLocked() {
        try {
            val array = JSONArray()
            current.forEach { array.put(it.toJson()) }
            val json = array.toString()
            val temp = File(appContext.filesDir, "recordings.json.tmp")
            temp.writeText(json)
            if (!temp.renameTo(metadataFile)) {
                metadataFile.writeText(json)
                temp.delete()
            }
        } catch (_: Exception) {
            // 写入失败时保留内存中的数据。
        }
    }

    companion object {
        @Volatile
        private var instance: WatchRecordingRepository? = null

        fun get(context: Context): WatchRecordingRepository {
            return instance ?: synchronized(this) {
                instance ?: WatchRecordingRepository(context).also {
                    instance = it
                }
            }
        }
    }
}
