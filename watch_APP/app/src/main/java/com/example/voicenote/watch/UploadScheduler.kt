package com.example.voicenote.watch

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.voicenote.watch.data.UploadStatus
import com.example.voicenote.watch.data.WatchRecordingRepository
import java.util.concurrent.TimeUnit

/** 把录音排队交给 WorkManager 上传（等待网络、失败自动退避重试）。 */
object UploadScheduler {
    private const val WORK_PREFIX = "watch-upload-"
    private const val TAG = "oss-upload"

    fun enqueue(context: Context, recordingId: String) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setInputData(
                workDataOf(UploadWorker.KEY_RECORDING_ID to recordingId)
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_PREFIX + recordingId,
            ExistingWorkPolicy.KEEP,
            request
        )
        WatchState.uploadWaiting(context.getString(R.string.hint_upload_waiting))
    }

    fun cancel(context: Context, recordingId: String) {
        WorkManager.getInstance(context)
            .cancelUniqueWork(WORK_PREFIX + recordingId)
    }

    /** 把还没有上传成功的本地录音重新加入上传队列。 */
    fun enqueuePending(context: Context) {
        if (!WatchConfig.isReady) return
        val state = WatchState.state.value
        if (state.recording || state.starting) return

        val repository = WatchRecordingRepository.get(context)
        repository.snapshot().forEach { recording ->
            if (recording.status == UploadStatus.LOCAL &&
                recording.localFile(context).isFile
            ) {
                enqueue(context, recording.id)
            }
        }
    }
}
