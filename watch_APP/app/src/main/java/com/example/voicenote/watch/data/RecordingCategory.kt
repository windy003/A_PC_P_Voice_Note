package com.example.voicenote.watch.data

import androidx.annotation.StringRes
import com.example.voicenote.watch.R

/** 录音分类：代码相关 / 生活（非代码）相关。 */
enum class RecordingCategory(
    val storageValue: String,
    @StringRes val labelRes: Int
) {
    CODING("coding", R.string.category_coding),
    NON_CODING("non-coding", R.string.category_non_coding);

    companion object {
        /** 生活录音的本地文件名会带上 -life 标记，便于崩溃后恢复上传分类。 */
        const val NON_CODING_FILE_MARK = "-life"

        fun fromStorage(value: String?): RecordingCategory {
            val text = value?.trim().orEmpty()
            return values().firstOrNull {
                it.storageValue.equals(text, ignoreCase = true) ||
                    it.name.equals(text, ignoreCase = true)
            } ?: CODING
        }

        fun fromFileName(fileName: String): RecordingCategory =
            if (fileName.contains(NON_CODING_FILE_MARK)) NON_CODING else CODING
    }
}
