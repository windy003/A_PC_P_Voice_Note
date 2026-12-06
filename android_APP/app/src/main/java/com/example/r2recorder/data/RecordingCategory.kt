package com.example.r2recorder.data

import androidx.annotation.StringRes
import com.example.r2recorder.R

/** 录音分类：代码相关 / 生活（非代码）相关。 */
enum class RecordingCategory(
    val storageValue: String,
    @StringRes val labelRes: Int
) {
    CODING("coding", R.string.category_coding),
    NON_CODING("non-coding", R.string.category_non_coding);

    companion object {
        fun fromStorage(value: String?): RecordingCategory {
            val text = value?.trim().orEmpty()
            return values().firstOrNull {
                it.storageValue.equals(text, ignoreCase = true) || it.name.equals(text, ignoreCase = true)
            } ?: CODING
        }
    }
}
