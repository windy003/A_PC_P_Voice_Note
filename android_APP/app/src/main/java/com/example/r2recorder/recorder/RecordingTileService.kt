package com.example.r2recorder.recorder

import android.Manifest
import android.app.Dialog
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

    private var startAttempt = 0

    /** 用于在 dialog.show() 之后跳过后面的收起通知面板逻辑。 */
    private class ShadeKeptException : RuntimeException()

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ 禁止在后台启动麦克风前台服务（磁贴点击不算前台）。
            // 先尝试借助磁贴对话框窗口让应用短暂回到前台，这样不会收起通知面板；
            // 若系统不认可，再退回透明中转页（会收起面板）。
            if (startRecordingViaDialog()) {
                updateTile(isRecording = true)
                scheduleTrampolineFallback()
            } else {
                launchTrampoline()
            }
            return
        }
        try {
            startRecordingService(fromDialog = false)
            // 立即高亮，服务真正开始录音后会再次刷新确认。
            updateTile(isRecording = true)
        } catch (e: Exception) {
            showStartErrorAndOpenApp(e)
        }
    }

    /**
     * 借助 TileService.showDialog 的对话框窗口让应用短暂处于前台，
     * 在对话框显示回调里启动前台服务。Dialog.show() 之后 TileService 会通知系统收起面板，
     * 这里抛出异常跳过那一步，通知面板保持展开。
     */
    private fun startRecordingViaDialog(): Boolean {
        var shown = false
        val dialog = object : Dialog(this) {
            override fun show() {
                super.show()
                shown = true
                throw ShadeKeptException()
            }
        }
        dialog.setOnShowListener {
            dialog.cancel()
            startRecordingService(fromDialog = true)
        }
        return try {
            showDialog(dialog)
            shown
        } catch (_: ShadeKeptException) {
            shown
        } catch (_: Exception) {
            false
        }
    }

    private fun startRecordingService(fromDialog: Boolean) {
        val intent = Intent(this, RecordingService::class.java)
            .setAction(RecordingService.ACTION_START)
            .putExtra(
                RecordingService.EXTRA_CATEGORY,
                RecordingCategory.CODING.storageValue
            )
            .putExtra(RecordingService.EXTRA_FROM_TILE, true)
            .putExtra(RecordingService.EXTRA_SUPPRESS_START_ERROR, fromDialog)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            if (!fromDialog) throw e
        }
    }

    private fun scheduleTrampolineFallback() {
        val attempt = ++startAttempt
        Handler(Looper.getMainLooper()).postDelayed({
            if (attempt != startAttempt) return@postDelayed
            if (RecorderState.state.value.isRecording) return@postDelayed
            launchTrampoline()
        }, 500)
    }

    private fun launchTrampoline() {
        try {
            launchTileStartActivity()
            updateTile(isRecording = true)
        } catch (e: Exception) {
            showStartErrorAndOpenApp(e)
        }
    }

    private fun showStartErrorAndOpenApp(e: Exception) {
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

    private fun stopRecording() {
        startAttempt++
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

    private fun launchTileStartActivity() {
        val intent = Intent(this, TileStartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(
                RecordingService.EXTRA_CATEGORY,
                RecordingCategory.CODING.storageValue
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                3,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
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
