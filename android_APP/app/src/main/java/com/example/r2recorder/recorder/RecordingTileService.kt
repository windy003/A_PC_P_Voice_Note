package com.example.r2recorder.recorder

import android.Manifest
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.example.r2recorder.MainActivity
import com.example.r2recorder.R
import com.example.r2recorder.data.RecordingCategory
import com.example.r2recorder.util.Toasts

/**
 * 快捷设置磁贴：高亮时表示正在录音，点击高亮开始“代码录音”，再次点击取消高亮并停止录音。
 */
class RecordingTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        instance = this
        updateTile()
    }

    override fun onStopListening() {
        if (instance === this) instance = null
        super.onStopListening()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val action = { toggleRecording() }
        if (isLocked) {
            unlockAndRun(action)
        } else {
            action()
        }
    }

    private fun toggleRecording() {
        if (RecorderState.state.value.isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toasts.show(this, getString(R.string.record_permission_denied))
            openMainActivity()
            return
        }
        val intent = Intent(this, RecordingService::class.java)
            .setAction(RecordingService.ACTION_START)
            .putExtra(
                RecordingService.EXTRA_CATEGORY,
                RecordingCategory.CODING.storageValue
            )
        try {
            ContextCompat.startForegroundService(this, intent)
            // 立即高亮，服务真正开始录音后会再次刷新确认。
            updateTile(isRecording = true)
        } catch (e: Exception) {
            updateTile(isRecording = false)
            Toasts.show(
                this,
                getString(
                    R.string.record_start_failed,
                    e.message ?: getString(R.string.unknown_error)
                ),
                long = true
            )
            openMainActivity()
        }
    }

    private fun stopRecording() {
        try {
            startService(
                Intent(this, RecordingService::class.java)
                    .setAction(RecordingService.ACTION_STOP)
            )
            updateTile(isRecording = false)
        } catch (e: Exception) {
            Toasts.show(this, getString(R.string.record_save_failed))
        }
    }

    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile(isRecording: Boolean = RecorderState.state.value.isRecording) {
        val tile = qsTile ?: return
        tile.state = if (isRecording) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_mic)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(
                if (isRecording) R.string.tile_subtitle_recording
                else R.string.tile_subtitle_idle
            )
        }
        tile.contentDescription = getString(
            if (isRecording) R.string.tile_subtitle_recording
            else R.string.tile_label
        )
        tile.updateTile()
    }

    companion object {
        @Volatile
        private var instance: RecordingTileService? = null

        /** 录音状态变化时刷新磁贴。 */
        fun requestUpdate(context: Context) {
            val active = instance
            if (active != null) {
                // 磁贴正在监听（例如控制中心展开时）直接更新，
                // requestListeningState 在已监听状态下不会再次触发 onStartListening。
                Handler(Looper.getMainLooper()).post { active.updateTile() }
                return
            }
            try {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, RecordingTileService::class.java)
                )
            } catch (_: Exception) {
                // 磁贴未添加或系统不支持时忽略。
            }
        }
    }
}
