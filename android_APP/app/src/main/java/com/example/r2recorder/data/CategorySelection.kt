package com.example.r2recorder.data

/**
 * 当前选中的子标签分类。
 * 提示里的“共 N 条”只统计当前分类，而不是全部分类。
 */
object CategorySelection {
    @Volatile
    var active: RecordingCategory = RecordingCategory.CODING
}
