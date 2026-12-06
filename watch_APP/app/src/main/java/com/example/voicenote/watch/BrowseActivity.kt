package com.example.voicenote.watch

import android.app.AlertDialog
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.example.voicenote.watch.data.RecordingCategory
import com.example.voicenote.watch.data.UploadStatus
import com.example.voicenote.watch.data.WatchRecording
import com.example.voicenote.watch.data.WatchRecordingRepository
import com.example.voicenote.watch.databinding.ActivityBrowseBinding
import com.example.voicenote.watch.oss.OssClient
import com.example.voicenote.watch.sync.WatchSyncManager
import com.example.voicenote.watch.util.Formats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 浏览并播放本地录音库。打开页面时与云端做一次增量同步，
 * 支持按时间正序 / 倒序排列，长按可删除。
 */
class BrowseActivity : ComponentActivity() {

    private lateinit var binding: ActivityBrowseBinding
    private var category = RecordingCategory.CODING
    private var sortDescending = false
    private var recordings: List<WatchRecording> = emptyList()
    private var adapter: BrowseAdapter? = null
    private var syncJob: Job? = null
    private var player: MediaPlayer? = null
    private var playingId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        category = RecordingCategory.fromStorage(
            intent.getStringExtra(EXTRA_CATEGORY)
        )
        sortDescending = savedInstanceState?.getBoolean(KEY_SORT_DESC) ?: false
        binding = ActivityBrowseBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.titleText.text = getString(category.labelRes)

        binding.sortButton.setOnClickListener { toggleSort() }
        binding.listView.setOnItemClickListener { _, _, position, _ ->
            itemAt(position)?.let(::play)
        }
        binding.listView.setOnItemLongClickListener { _, _, position, _ ->
            val item = itemAt(position) ?: return@setOnItemLongClickListener false
            confirmDelete(item)
            true
        }

        loadLocal()
        syncFromCloud()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_SORT_DESC, sortDescending)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        stopPlayback()
        super.onStop()
    }

    override fun onDestroy() {
        syncJob?.cancel()
        super.onDestroy()
    }

    private fun itemAt(position: Int): WatchRecording? {
        val current = adapter ?: return null
        return if (position in 0 until current.count) {
            current.getItem(position)
        } else {
            null
        }
    }

    // ------------------------------------------------------------------ 列表
    private fun loadLocal() {
        recordings = WatchRecordingRepository.get(this)
            .snapshot()
            .filter { it.category == category }
        renderList()
    }

    private fun syncFromCloud() {
        val config = WatchConfig.oss
        if (!config.isComplete) {
            binding.statusText.setText(R.string.browse_no_config)
            return
        }
        binding.statusText.setText(R.string.browse_syncing)
        syncJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { WatchSyncManager.sync(this@BrowseActivity) }
            }
            if (isFinishing || isDestroyed) return@launch
            UploadScheduler.enqueuePending(this@BrowseActivity)
            loadLocal()
            result.onSuccess { syncResult ->
                binding.statusText.text = when {
                    syncResult.error != null -> getString(
                        R.string.browse_sync_failed, syncResult.error
                    )
                    syncResult.downloaded > 0 -> getString(
                        R.string.browse_synced_downloaded,
                        syncResult.downloaded
                    )
                    else -> getString(R.string.browse_synced)
                }
            }.onFailure {
                binding.statusText.text = getString(
                    R.string.browse_sync_failed,
                    it.message ?: getString(R.string.err_upload_network)
                )
            }
        }
    }

    private fun sortedRecordings(): List<WatchRecording> {
        val comparator: Comparator<WatchRecording> = if (sortDescending) {
            compareByDescending { it.createdAt }
        } else {
            compareBy { it.createdAt }
        }
        return recordings.sortedWith(comparator)
    }

    private fun renderList() {
        val items = sortedRecordings()
        binding.titleText.text = getString(
            R.string.browse_title_count,
            getString(category.labelRes),
            items.size
        )
        binding.sortButton.setText(
            if (sortDescending) R.string.browse_sort_desc
            else R.string.browse_sort_asc
        )
        binding.emptyText.isVisible = items.isEmpty()
        binding.listView.isVisible = items.isNotEmpty()
        adapter = BrowseAdapter(items)
        binding.listView.adapter = adapter
        if (items.isNotEmpty() && playingId == null) {
            binding.statusText.setText(R.string.browse_tap_play)
        }
    }

    private fun toggleSort() {
        sortDescending = !sortDescending
        renderList()
    }

    private fun statusLabel(status: UploadStatus): String = getString(
        when (status) {
            UploadStatus.LOCAL -> R.string.upload_status_local
            UploadStatus.UPLOADING -> R.string.upload_status_uploading
            UploadStatus.UPLOADED -> R.string.upload_status_uploaded
        }
    )

    private inner class BrowseAdapter(
        private val items: List<WatchRecording>
    ) : BaseAdapter() {
        override fun getCount(): Int = items.size

        override fun getItem(position: Int): WatchRecording = items[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(
            position: Int,
            convertView: View?,
            parent: ViewGroup
        ): View {
            val view = convertView ?: layoutInflater.inflate(
                R.layout.item_browse_recording, parent, false
            )
            val item = items[position]
            val playing = item.id == playingId
            val title = view.findViewById<TextView>(R.id.rowTitle)
            title.text = (if (playing) "▶ " else "") + Formats.dateTime(item.createdAt)
            title.setTextColor(
                getColor(
                    if (playing) R.color.status_ok else R.color.watch_text_primary
                )
            )
            view.findViewById<TextView>(R.id.rowSubtitle).text = getString(
                R.string.browse_row_subtitle,
                Formats.size(item.sizeBytes),
                statusLabel(item.status)
            )
            return view
        }
    }

    // ------------------------------------------------------------------ 删除
    private fun confirmDelete(item: WatchRecording) {
        AlertDialog.Builder(this)
            .setTitle(R.string.browse_delete_title)
            .setMessage(
                getString(
                    R.string.browse_delete_message,
                    Formats.dateTime(item.createdAt)
                )
            )
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.browse_delete_confirm) { _, _ ->
                deleteRecording(item)
            }
            .show()
    }

    private fun deleteRecording(item: WatchRecording) {
        if (playingId == item.id) {
            stopPlayback()
        }
        // 取消可能还在进行中的上传任务。
        UploadScheduler.cancel(this, item.id)
        binding.statusText.setText(R.string.browse_deleting)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (!item.objectKey.isNullOrBlank()) {
                        val config = WatchConfig.oss
                        check(config.isComplete) { "未配置 OSS" }
                        OssClient.deleteObject(config, item.objectKey)
                    }
                    item.localFile(this@BrowseActivity).delete()
                    WatchRecordingRepository.get(this@BrowseActivity)
                        .delete(item.id)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess {
                loadLocal()
                binding.statusText.setText(R.string.browse_deleted)
            }.onFailure {
                binding.statusText.text = getString(
                    R.string.browse_delete_failed,
                    it.message ?: getString(R.string.err_upload_network)
                )
            }
        }
    }

    // ------------------------------------------------------------------ 播放
    private fun play(item: WatchRecording) {
        if (playingId == item.id) {
            stopPlayback()
            binding.statusText.setText(R.string.browse_tap_play)
            return
        }
        stopPlayback()

        val file = item.localFile(this)
        if (file.isFile) {
            startPlayback(item, file)
            return
        }
        // 本地文件缺失但已上传过：按对象键补下载一次。
        val objectKey = item.objectKey
        val config = WatchConfig.oss
        if (objectKey.isNullOrBlank() || !config.isComplete) {
            binding.statusText.setText(R.string.browse_play_failed)
            return
        }
        binding.statusText.setText(R.string.browse_downloading)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { OssClient.download(config, objectKey, file) }
            }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess { startPlayback(item, file) }
                .onFailure {
                    binding.statusText.setText(R.string.browse_play_failed)
                }
        }
    }

    private fun startPlayback(item: WatchRecording, file: java.io.File) {
        val mediaPlayer = MediaPlayer()
        try {
            mediaPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mediaPlayer.setDataSource(file.absolutePath)
            mediaPlayer.setOnCompletionListener {
                stopPlayback()
                binding.statusText.setText(R.string.browse_tap_play)
            }
            mediaPlayer.setOnErrorListener { _, _, _ ->
                stopPlayback()
                binding.statusText.setText(R.string.browse_play_failed)
                true
            }
            mediaPlayer.prepare()
            mediaPlayer.start()
            player = mediaPlayer
            playingId = item.id
            binding.statusText.setText(R.string.browse_playing)
            adapter?.notifyDataSetChanged()
        } catch (_: Exception) {
            mediaPlayer.release()
            binding.statusText.setText(R.string.browse_play_failed)
        }
    }

    private fun stopPlayback() {
        try {
            player?.stop()
        } catch (_: Exception) {
            // 可能还没真正开始播放。
        }
        player?.release()
        player = null
        playingId = null
        adapter?.notifyDataSetChanged()
    }

    companion object {
        const val EXTRA_CATEGORY = "extra_category"
        private const val KEY_SORT_DESC = "sort_desc"
    }
}
