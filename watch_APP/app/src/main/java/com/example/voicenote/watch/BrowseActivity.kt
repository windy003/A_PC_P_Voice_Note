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
import com.example.voicenote.watch.databinding.ActivityBrowseBinding
import com.example.voicenote.watch.oss.OssClient
import com.example.voicenote.watch.util.Formats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 浏览并播放 OSS 上的录音。支持按时间正序 / 倒序排列。
 * 点击条目时临时下载到缓存目录，再交给 MediaPlayer 播放。
 */
class BrowseActivity : ComponentActivity() {

    private lateinit var binding: ActivityBrowseBinding
    private var category = RecordingCategory.CODING
    private var sortDescending = false
    private var recordings: List<RemoteRecording> = emptyList()
    private var adapter: BrowseAdapter? = null
    private var loadJob: Job? = null
    private var player: MediaPlayer? = null
    private var playingKey: String? = null

    private data class RemoteRecording(
        val key: String,
        val size: Long,
        val timeMs: Long
    )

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
            // 长按弹出删除确认。
            confirmDelete(item)
            true
        }
        loadRecordings()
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
        loadJob?.cancel()
        File(cacheDir, CACHE_DIR).deleteRecursively()
        super.onDestroy()
    }

    private fun itemAt(position: Int): RemoteRecording? {
        val current = adapter ?: return null
        return if (position in 0 until current.count) {
            current.getItem(position)
        } else {
            null
        }
    }

    // ------------------------------------------------------------------ 列表
    private fun loadRecordings() {
        val config = WatchConfig.oss
        if (!config.isComplete) {
            showError(getString(R.string.browse_no_config))
            return
        }
        binding.statusText.setText(R.string.browse_loading)
        loadJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val merged = LinkedHashMap<String, OssClient.RemoteObject>()
                    for (prefix in listOf(
                        config.normalizedPrefix,
                        config.nonCodingPrefix
                    )) {
                        OssClient.listObjects(config, prefix).forEach {
                            merged.putIfAbsent(it.key, it)
                        }
                    }
                    merged.values
                        .filter {
                            isAudio(it.key) &&
                                config.categoryFor(it.key) == category
                        }
                        .map {
                            RemoteRecording(
                                key = it.key,
                                size = it.size,
                                timeMs = Formats.keyTimeMs(it.key)
                                    ?: it.lastModifiedMs
                            )
                        }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess {
                recordings = it
                binding.statusText.text = ""
                renderList()
            }.onFailure {
                showError(
                    getString(
                        R.string.browse_load_failed,
                        it.message ?: getString(R.string.err_upload_network)
                    )
                )
            }
        }
    }

    private fun sortedRecordings(): List<RemoteRecording> {
        val comparator: Comparator<RemoteRecording> = if (sortDescending) {
            compareByDescending { it.timeMs }
        } else {
            compareBy { it.timeMs }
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
        if (items.isNotEmpty() && playingKey == null) {
            binding.statusText.setText(R.string.browse_tap_play)
        }
    }

    private fun toggleSort() {
        sortDescending = !sortDescending
        renderList()
    }

    private fun showError(message: String) {
        recordings = emptyList()
        binding.emptyText.isVisible = true
        binding.listView.isVisible = false
        binding.statusText.text = message
    }

    private inner class BrowseAdapter(
        private val items: List<RemoteRecording>
    ) : BaseAdapter() {
        override fun getCount(): Int = items.size

        override fun getItem(position: Int): RemoteRecording = items[position]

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
            val playing = item.key == playingKey
            val title = view.findViewById<TextView>(R.id.rowTitle)
            title.text = (if (playing) "▶ " else "") + Formats.dateTime(item.timeMs)
            title.setTextColor(
                getColor(
                    if (playing) R.color.status_ok else R.color.watch_text_primary
                )
            )
            view.findViewById<TextView>(R.id.rowSubtitle).text =
                getString(R.string.browse_row_subtitle, Formats.size(item.size))
            return view
        }
    }

    // ------------------------------------------------------------------ 删除
    private fun confirmDelete(item: RemoteRecording) {
        AlertDialog.Builder(this)
            .setTitle(R.string.browse_delete_title)
            .setMessage(
                getString(
                    R.string.browse_delete_message,
                    Formats.dateTime(item.timeMs)
                )
            )
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.browse_delete_confirm) { _, _ ->
                deleteRecording(item)
            }
            .show()
    }

    private fun deleteRecording(item: RemoteRecording) {
        val config = WatchConfig.oss
        if (!config.isComplete) {
            binding.statusText.setText(R.string.browse_no_config)
            return
        }
        if (playingKey == item.key) {
            stopPlayback()
        }
        binding.statusText.setText(R.string.browse_deleting)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    OssClient.deleteObject(config, item.key)
                    cacheFileFor(item.key).delete()
                }
            }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess {
                recordings = recordings.filterNot { it.key == item.key }
                renderList()
                binding.statusText.setText(R.string.browse_deleted)
            }.onFailure {
                binding.statusText.text = getString(
                    R.string.browse_delete_failed,
                    it.message ?: getString(R.string.err_upload_network)
                )
            }
        }
    }

    private fun cacheFileFor(key: String): File =
        File(
            File(cacheDir, CACHE_DIR),
            Integer.toHexString(key.hashCode()) + ".m4a"
        )

    // ------------------------------------------------------------------ 播放
    private fun play(item: RemoteRecording) {
        if (playingKey == item.key) {
            stopPlayback()
            binding.statusText.setText(R.string.browse_tap_play)
            return
        }
        stopPlayback()

        val config = WatchConfig.oss
        if (!config.isComplete) {
            binding.statusText.setText(R.string.browse_no_config)
            return
        }
        binding.statusText.setText(R.string.browse_downloading)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val directory = File(cacheDir, CACHE_DIR).apply { mkdirs() }
                    val file = cacheFileFor(item.key)
                    // 手表存储有限，只保留当前正在播放的缓存。
                    directory.listFiles()?.forEach {
                        if (it.absolutePath != file.absolutePath) it.delete()
                    }
                    if (!file.isFile || file.length() <= 0) {
                        OssClient.download(config, item.key, file)
                    }
                    file
                }
            }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess { startPlayback(item, it) }
                .onFailure {
                    binding.statusText.setText(R.string.browse_play_failed)
                }
        }
    }

    private fun startPlayback(item: RemoteRecording, file: File) {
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
            playingKey = item.key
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
        playingKey = null
        adapter?.notifyDataSetChanged()
    }

    private fun isAudio(key: String): Boolean {
        val extension = key.substringAfterLast('.', "").lowercase(Locale.US)
        return extension in AUDIO_SUFFIXES
    }

    companion object {
        const val EXTRA_CATEGORY = "extra_category"
        private const val KEY_SORT_DESC = "sort_desc"
        private const val CACHE_DIR = "browse"
        private val AUDIO_SUFFIXES = setOf(
            "m4a", "mp4", "aac", "wav", "mp3", "flac", "ogg"
        )
    }
}
