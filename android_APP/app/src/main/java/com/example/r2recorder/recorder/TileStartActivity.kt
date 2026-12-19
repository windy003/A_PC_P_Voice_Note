package com.example.r2recorder.recorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.r2recorder.MainActivity
import com.example.r2recorder.R
import com.example.r2recorder.data.RecordingCategory
import com.example.r2recorder.util.Toasts

/**
 * 磁贴点击后的透明中转页：Android 14+ 不允许应用在后台启动麦克风前台服务，
 * 先由磁贴拉起本页让应用回到前台，再由本页启动 RecordingService。
 */
class TileStartActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val category = RecordingCategory.fromStorage(
            intent?.getStringExtra(RecordingService.EXTRA_CATEGORY)
        )

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toasts.show(this, getString(R.string.record_permission_denied))
            openMainActivity()
            finish()
            return
        }

        if (RecorderState.state.value.isRecording) {
            finish()
            return
        }

        try {
            val serviceIntent = Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_START)
                .putExtra(
                    RecordingService.EXTRA_CATEGORY,
                    category.storageValue
                )
                .putExtra(RecordingService.EXTRA_FROM_TILE, true)
            ContextCompat.startForegroundService(this, serviceIntent)
        } catch (e: Exception) {
            Toasts.show(
                this,
                getString(
                    R.string.record_start_failed,
                    e.message ?: getString(R.string.unknown_error)
                ),
                long = true
            )
            finish()
            return
        }

        // 等前台服务完成 startForeground 后再关闭自身，确保启动时应用处于前台。
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1000)
    }

    private fun openMainActivity() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }
}
