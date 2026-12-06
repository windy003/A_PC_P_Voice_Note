package com.example.voicenote.watch.util

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Formats {
    fun duration(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun fileTimestamp(timestamp: Long): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(timestamp))

    fun dateTime(timestamp: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(timestamp))

    fun size(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(
            Locale.US, "%.1f MB", bytes.toDouble() / (1024 * 1024)
        )
        bytes >= 1024 -> String.format(
            Locale.US, "%.0f KB", bytes.toDouble() / 1024
        )
        else -> "$bytes B"
    }

    private val KEY_TIME_REGEX = Regex("rec-(\\d{8})-(\\d{6})")

    /** 从对象键中的 rec-YYYYMMDD-HHMMSS 提取录音时间。 */
    fun keyTimeMs(objectKey: String): Long? {
        val name = objectKey.substringAfterLast('/')
        val match = KEY_TIME_REGEX.find(name) ?: return null
        return try {
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
                .apply { isLenient = false }
                .parse(match.groupValues[1] + match.groupValues[2])
                ?.time
        } catch (_: Exception) {
            null
        }
    }
}

object Recordings {
    fun dir(context: android.content.Context): File =
        File(context.filesDir, "recordings").apply { mkdirs() }
}
