package com.example.voicenote.watch.sync

import android.content.Context
import android.media.MediaMetadataRetriever
import com.example.voicenote.watch.WatchConfig
import com.example.voicenote.watch.data.OssConfig
import com.example.voicenote.watch.data.UploadStatus
import com.example.voicenote.watch.data.WatchRecording
import com.example.voicenote.watch.data.WatchRecordingRepository
import com.example.voicenote.watch.oss.OssClient
import com.example.voicenote.watch.util.Formats
import com.example.voicenote.watch.util.Recordings
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

data class SyncResult(
    val downloaded: Int = 0,
    val deletedLocal: Int = 0,
    val downloadFailed: Int = 0,
    val error: String? = null
)

/**
 * 云端 -> 本地的增量同步，规则与手机 / PC 一致：
 * 云端有、本地没有 -> 下载；本地已上传、云端没有 -> 删除本地。
 */
object WatchSyncManager {

    private val AUDIO_SUFFIXES =
        setOf("m4a", "mp4", "aac", "wav", "mp3", "flac", "ogg")
    private val INVALID_NAME_REGEX = Regex("[\\\\/:*?\"<>|\\x00-\\x1f]")

    @Synchronized
    fun sync(context: Context): SyncResult {
        val config = WatchConfig.oss
        if (!config.isComplete) {
            return SyncResult(error = "未配置 OSS")
        }
        val repository = WatchRecordingRepository.get(context)
        val local = repository.snapshot()

        val objects = try {
            // 代码录音与生活录音分别位于两个前缀，合并去重。
            val merged = LinkedHashMap<String, OssClient.RemoteObject>()
            for (prefix in listOf(
                config.normalizedPrefix,
                config.nonCodingPrefix
            )) {
                OssClient.listObjects(config, prefix).forEach {
                    merged.putIfAbsent(it.key, it)
                }
            }
            merged.values
        } catch (e: Exception) {
            return SyncResult(error = e.message ?: "网络错误")
        }
        val remote = objects
            .filter { isAudio(it.key) }
            .associateBy { it.key }

        // 拉取列表前记录本地状态，避免上传中途完成的文件被误删。
        val knownKeys = mutableSetOf<String>()
        for (recording in local) {
            knownKeys.add(
                recording.objectKey
                    ?: (config.prefixFor(recording.category) + recording.fileName)
            )
        }

        var downloaded = 0
        var downloadFailed = 0
        for ((key, remoteObject) in remote) {
            if (key in knownKeys) continue
            try {
                downloadOne(context, config, repository, key, remoteObject)
                knownKeys.add(key)
                downloaded++
            } catch (_: Exception) {
                downloadFailed++
            }
        }

        var deletedLocal = 0
        for (recording in local) {
            if (recording.status != UploadStatus.UPLOADED) continue
            val key = recording.objectKey
                ?: (config.prefixFor(recording.category) + recording.fileName)
            if (key in remote) continue
            if (!config.isKnownPrefix(recording.remotePrefix, recording.category)) {
                // 属于另一套存储配置，不能因为当前前缀看不到就删本地。
                continue
            }
            recording.localFile(context).delete()
            repository.delete(recording.id)
            deletedLocal++
        }

        return SyncResult(
            downloaded = downloaded,
            deletedLocal = deletedLocal,
            downloadFailed = downloadFailed
        )
    }

    private fun downloadOne(
        context: Context,
        config: OssConfig,
        repository: WatchRecordingRepository,
        key: String,
        remoteObject: OssClient.RemoteObject
    ) {
        val desired = safeFileName(key.substringAfterLast('/'))
        val file = uniqueFile(context, repository, desired, key)
        OssClient.download(config, key, file)

        val category = config.categoryFor(key)
        var id = "sync-" + sha256Hex(key).take(16)
        if (repository.get(id) != null) {
            id = UUID.randomUUID().toString()
        }
        val record = WatchRecording(
            id = id,
            fileName = file.name,
            createdAt = Formats.keyTimeMs(key)
                ?: remoteObject.lastModifiedMs.takeIf { it > 0 }
                ?: System.currentTimeMillis(),
            durationMs = probeDurationMs(file),
            sizeBytes = file.length(),
            category = category,
            status = UploadStatus.UPLOADED,
            objectKey = key,
            error = null,
            remoteBucket = config.bucket,
            remotePrefix = config.remotePrefixFor(key),
            remoteEndpoint = config.endpointHost
        )
        repository.add(record)
    }

    private fun uniqueFile(
        context: Context,
        repository: WatchRecordingRepository,
        desired: String,
        key: String
    ): File {
        val directory = Recordings.dir(context)
        val names = repository.snapshot().mapTo(mutableSetOf()) { it.fileName }
        if (desired !in names && !File(directory, desired).exists()) {
            return File(directory, desired)
        }
        val dot = desired.lastIndexOf('.')
        val stem = if (dot > 0) desired.substring(0, dot) else desired
        val extension = if (dot > 0) desired.substring(dot) else ""
        val token = sha256Hex(key).take(6)
        var candidate = "$stem-$token$extension"
        var index = 2
        while (candidate in names || File(directory, candidate).exists()) {
            candidate = "$stem-$token-$index$extension"
            index++
        }
        return File(directory, candidate)
    }

    private fun probeDurationMs(file: File): Long {
        var retriever: MediaMetadataRetriever? = null
        return try {
            retriever = MediaMetadataRetriever()
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            try {
                retriever?.release()
            } catch (_: Exception) {
                // 忽略释放失败。
            }
        }
    }

    private fun isAudio(key: String): Boolean {
        val name = key.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val extension = if (dot >= 0) {
            name.substring(dot + 1).lowercase(Locale.US)
        } else {
            ""
        }
        return extension in AUDIO_SUFFIXES
    }

    private fun safeFileName(name: String): String {
        val cleaned = name.replace(INVALID_NAME_REGEX, "_").trim().trimEnd('.')
        return cleaned.ifEmpty { "recording" }
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                append(String.format(Locale.US, "%02x", byte.toInt() and 0xFF))
            }
        }
    }
}
