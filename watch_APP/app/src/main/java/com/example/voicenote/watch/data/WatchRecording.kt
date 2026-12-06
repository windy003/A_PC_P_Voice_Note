package com.example.voicenote.watch.data

import android.content.Context
import com.example.voicenote.watch.util.Recordings
import org.json.JSONObject
import java.io.File

enum class UploadStatus {
    LOCAL,
    UPLOADING,
    UPLOADED
}

/** 手表本地录音库中的一条录音（与手机 / PC 的记录结构保持一致）。 */
data class WatchRecording(
    val id: String,
    val fileName: String,
    val createdAt: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val category: RecordingCategory,
    val status: UploadStatus,
    val objectKey: String? = null,
    val error: String? = null,
    val remoteBucket: String? = null,
    val remotePrefix: String? = null,
    val remoteEndpoint: String? = null
) {
    fun localFile(context: Context): File = File(Recordings.dir(context), fileName)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("fileName", fileName)
        put("createdAt", createdAt)
        put("durationMs", durationMs)
        put("sizeBytes", sizeBytes)
        put("category", category.storageValue)
        put("status", status.name)
        put("objectKey", objectKey ?: JSONObject.NULL)
        put("error", error ?: JSONObject.NULL)
        put("remoteBucket", remoteBucket ?: JSONObject.NULL)
        put("remotePrefix", remotePrefix ?: JSONObject.NULL)
        put("remoteEndpoint", remoteEndpoint ?: JSONObject.NULL)
    }

    companion object {
        fun fromJson(json: JSONObject): WatchRecording? {
            return try {
                WatchRecording(
                    id = json.getString("id"),
                    fileName = json.getString("fileName"),
                    createdAt = json.optLong("createdAt"),
                    durationMs = json.optLong("durationMs"),
                    sizeBytes = json.optLong("sizeBytes"),
                    category = RecordingCategory.fromStorage(
                        json.optStringOrNull("category")
                    ),
                    status = runCatching {
                        UploadStatus.valueOf(json.optString("status"))
                    }.getOrDefault(UploadStatus.LOCAL),
                    objectKey = json.optStringOrNull("objectKey"),
                    error = json.optStringOrNull("error"),
                    remoteBucket = json.optStringOrNull("remoteBucket"),
                    remotePrefix = json.optStringOrNull("remotePrefix"),
                    remoteEndpoint = json.optStringOrNull("remoteEndpoint")
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun JSONObject.optStringOrNull(name: String): String? =
            if (has(name) && !isNull(name)) getString(name) else null
    }
}
