package com.example.voicenote.watch

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.example.voicenote.watch.data.UploadStatus
import com.example.voicenote.watch.data.WatchRecordingRepository
import com.example.voicenote.watch.oss.OssClient
import java.io.IOException

/** 上传单条录音，成功后保留本地文件并记录已上传状态（与手机端一致）。 */
class UploadWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val id = inputData.getString(KEY_RECORDING_ID)
            ?: return Result.failure()
        val repository = WatchRecordingRepository.get(applicationContext)
        val recording = repository.get(id) ?: return Result.success()
        if (recording.status == UploadStatus.UPLOADED) {
            return Result.success()
        }

        val file = recording.localFile(applicationContext)
        if (!file.isFile) {
            repository.update(id) {
                it.copy(
                    status = UploadStatus.LOCAL,
                    error = applicationContext.getString(
                        R.string.err_upload_file_missing
                    )
                )
            }
            WatchState.uploadFailed(
                applicationContext.getString(R.string.err_upload_file_missing)
            )
            return Result.failure()
        }

        val config = WatchConfig.oss
        if (!config.isComplete) {
            val message = applicationContext.getString(
                R.string.err_upload_no_config
            )
            repository.update(id) {
                it.copy(status = UploadStatus.LOCAL, error = message)
            }
            WatchState.uploadFailed(message)
            return Result.failure()
        }

        repository.update(id) {
            it.copy(status = UploadStatus.UPLOADING, error = null)
        }
        val objectKey = config.objectKeyFor(recording.fileName, recording.category)
        WatchState.uploading()
        return try {
            OssClient.upload(config, file, objectKey)
            if (repository.get(id) == null) {
                // 上传过程中这条录音被删除了，把刚上传的对象再删掉。
                runCatching { OssClient.deleteObject(config, objectKey) }
                return Result.success()
            }
            repository.update(id) {
                it.copy(
                    status = UploadStatus.UPLOADED,
                    objectKey = objectKey,
                    error = null,
                    remoteBucket = config.bucket,
                    remotePrefix = config.prefixFor(recording.category),
                    remoteEndpoint = config.endpointHost
                )
            }
            WatchState.uploaded()
            Result.success()
        } catch (e: OssClient.OssException) {
            if (e.retryable) {
                repository.update(id) {
                    it.copy(
                        status = UploadStatus.LOCAL,
                        error = applicationContext.getString(
                            R.string.err_upload_network
                        )
                    )
                }
                WatchState.uploadWaiting(
                    applicationContext.getString(R.string.err_upload_network)
                )
                Result.retry()
            } else {
                val message = e.message ?: e.detail
                repository.update(id) {
                    it.copy(status = UploadStatus.LOCAL, error = message)
                }
                WatchState.uploadFailed(message)
                Result.failure()
            }
        } catch (e: IOException) {
            repository.update(id) {
                it.copy(
                    status = UploadStatus.LOCAL,
                    error = applicationContext.getString(
                        R.string.err_upload_network
                    )
                )
            }
            WatchState.uploadWaiting(
                applicationContext.getString(R.string.err_upload_network)
            )
            Result.retry()
        } catch (e: Exception) {
            val message = e.message
                ?: applicationContext.getString(R.string.status_upload_failed)
            repository.update(id) {
                it.copy(status = UploadStatus.LOCAL, error = message)
            }
            WatchState.uploadFailed(message)
            Result.failure()
        }
    }

    companion object {
        const val KEY_RECORDING_ID = "recording_id"
    }
}
