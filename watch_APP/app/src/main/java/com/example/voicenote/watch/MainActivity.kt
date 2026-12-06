package com.example.voicenote.watch

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.voicenote.watch.data.RecordingCategory
import com.example.voicenote.watch.data.WatchRecordingRepository
import com.example.voicenote.watch.databinding.ActivityMainBinding
import com.example.voicenote.watch.sync.WatchSyncManager
import com.example.voicenote.watch.util.Formats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * 手表端唯一界面：左右两个录音按钮（代码录音 / 生活录音）。
 * 默认选中代码录音；上滑选中生活录音，下滑切回代码录音。
 */
class MainActivity : ComponentActivity() {

    private lateinit var binding: ActivityMainBinding
    private val handler = Handler(Looper.getMainLooper())
    private var keepScreenOn = false
    private var selectedCategory = RecordingCategory.CODING
    private var browsePanelVisible = false
    private var syncJob: Job? = null
    private val swipeDetector by lazy { buildSwipeDetector() }

    private val ticker = object : Runnable {
        override fun run() {
            render(WatchState.state.value)
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedCategory = RecordingCategory.fromStorage(
            savedInstanceState?.getString(KEY_CATEGORY)
        )
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnCoding.setOnClickListener {
            onCategoryClick(RecordingCategory.CODING)
        }
        binding.btnLife.setOnClickListener {
            onCategoryClick(RecordingCategory.NON_CODING)
        }
        binding.btnBrowseLife.setOnClickListener {
            openBrowse(RecordingCategory.NON_CODING)
        }
        binding.btnBrowseCoding.setOnClickListener {
            openBrowse(RecordingCategory.CODING)
        }
        binding.browsePanel.setOnClickListener { hideBrowsePanel() }
        browsePanelVisible =
            savedInstanceState?.getBoolean(KEY_BROWSE_PANEL) ?: false
        binding.browsePanel.isVisible = browsePanelVisible

        if (!WatchConfig.isReady) {
            WatchState.setMessage(getString(R.string.hint_no_config))
        }
        ensurePermissions()
        UploadScheduler.enqueuePending(this)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WatchState.state.collect { render(it) }
            }
        }
        render(WatchState.state.value)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_CATEGORY, selectedCategory.storageValue)
        outState.putBoolean(KEY_BROWSE_PANEL, browsePanelVisible)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        // 与手机 / PC 一致：打开应用时做一次云端 -> 本地同步并上传待上传录音。
        refreshLibrary()
    }

    override fun onStart() {
        super.onStart()
        handler.post(ticker)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        setKeepScreenOn(false)
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        syncJob?.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) {
            render(WatchState.state.value)
        }
    }

    private fun onCategoryClick(category: RecordingCategory) {
        val state = WatchState.state.value
        if (state.recording || state.starting) {
            stopRecording()
            return
        }
        selectedCategory = category
        render(state)
        toggleRecording()
    }

    private fun toggleRecording() {
        val state = WatchState.state.value
        if (state.recording || state.starting) {
            stopRecording()
            return
        }

        if (!hasRecordPermission()) {
            ensurePermissions()
            return
        }
        if (!WatchConfig.isReady) {
            WatchState.setMessage(getString(R.string.hint_no_config))
            return
        }

        WatchState.starting(selectedCategory)
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_START)
                .putExtra(
                    RecordingService.EXTRA_CATEGORY,
                    selectedCategory.storageValue
                )
        )
    }

    private fun stopRecording() {
        startService(
            Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_STOP)
        )
    }

    /** 记录滑动事件但不消费，左右按钮点击与系统手势保持原样。 */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        swipeDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun buildSwipeDetector(): GestureDetector {
        val minDistance = 36f * resources.displayMetrics.density
        return GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                if (abs(dy) < minDistance) return false
                if (abs(dy) <= abs(dx) * 1.5f) return false
                val state = WatchState.state.value
                if (state.recording || state.starting) return false
                if (dy < 0) {
                    // 上滑：显示浏览入口。
                    if (!binding.browsePanel.isVisible) {
                        showBrowsePanel()
                        return true
                    }
                } else if (binding.browsePanel.isVisible) {
                    // 下滑：关闭浏览入口。
                    hideBrowsePanel()
                    return true
                }
                return false
            }
        })
    }

    private fun showBrowsePanel() {
        if (WatchState.state.value.recording ||
            WatchState.state.value.starting
        ) {
            return
        }
        browsePanelVisible = true
        binding.browsePanel.isVisible = true
        refreshLibrary()
    }

    private fun hideBrowsePanel() {
        browsePanelVisible = false
        binding.browsePanel.isVisible = false
    }

    /** 本地库同步 + 更新两个文件夹的条目数。 */
    private fun refreshLibrary() {
        loadBrowseCounts()
        if (!WatchConfig.isReady) return
        if (syncJob?.isActive == true) return
        syncJob = lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { WatchSyncManager.sync(this@MainActivity) }
            }
            if (isFinishing || isDestroyed) return@launch
            UploadScheduler.enqueuePending(this@MainActivity)
            loadBrowseCounts()
        }
    }

    /** 统计两个文件夹的本地录音总数并显示在按钮标题后面。 */
    private fun loadBrowseCounts() {
        val records = WatchRecordingRepository.get(this).snapshot()
        updateBrowseLabels(
            mapOf(
                RecordingCategory.CODING to records.count {
                    it.category == RecordingCategory.CODING
                },
                RecordingCategory.NON_CODING to records.count {
                    it.category == RecordingCategory.NON_CODING
                }
            )
        )
    }

    private fun updateBrowseLabels(
        counts: Map<RecordingCategory, Int>?,
        loading: Boolean = false
    ) {
        val life = getString(R.string.browse_life)
        val coding = getString(R.string.browse_coding)
        binding.btnBrowseLife.text = when {
            counts != null -> getString(
                R.string.browse_category_count,
                life,
                counts[RecordingCategory.NON_CODING] ?: 0
            )
            loading -> getString(R.string.browse_category_count_loading, life)
            else -> life
        }
        binding.btnBrowseCoding.text = when {
            counts != null -> getString(
                R.string.browse_category_count,
                coding,
                counts[RecordingCategory.CODING] ?: 0
            )
            loading -> getString(R.string.browse_category_count_loading, coding)
            else -> coding
        }
    }

    private fun openBrowse(category: RecordingCategory) {
        // 保留浏览面板：从浏览页右滑返回时仍停留在两个文件夹的选择页。
        startActivity(
            Intent(this, BrowseActivity::class.java)
                .putExtra(
                    BrowseActivity.EXTRA_CATEGORY,
                    category.storageValue
                )
        )
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (binding.browsePanel.isVisible) {
            hideBrowsePanel()
            return
        }
        super.onBackPressed()
    }

    private fun render(state: WatchState.State) {
        val shownCategory =
            if (state.recording || state.starting) state.category else selectedCategory
        binding.btnCoding.isSelected = shownCategory == RecordingCategory.CODING
        binding.btnLife.isSelected = shownCategory == RecordingCategory.NON_CODING

        if (state.recording) {
            binding.statusText.text = getString(
                R.string.status_recording_category,
                getString(state.category.labelRes)
            )
            binding.statusText.setTextColor(getColor(R.color.status_error))
            val elapsed = (SystemClock.elapsedRealtime() - state.startedAtElapsed)
                .coerceAtLeast(0L)
            binding.detailText.text = Formats.duration(elapsed)
            binding.detailText.setTextColor(getColor(R.color.watch_text_primary))
            binding.bottomHint.setText(R.string.hint_stop_any)
            setKeepScreenOn(true)
            return
        }

        setKeepScreenOn(false)
        binding.bottomHint.setText(R.string.hint_browse)

        when {
            state.starting -> showStatus(
                R.string.status_starting,
                R.string.hint_ready,
                R.color.watch_text_secondary
            )

            !hasRecordPermission() -> showStatus(
                R.string.status_permission,
                R.string.hint_permission,
                R.color.status_error
            )

            !WatchConfig.isReady -> showStatus(
                R.string.status_no_config,
                R.string.hint_no_config,
                R.color.status_error
            )

            state.upload == WatchState.UploadPhase.UPLOADING -> showStatus(
                R.string.status_uploading,
                R.string.hint_uploading,
                R.color.status_pending
            )

            state.upload == WatchState.UploadPhase.WAITING -> showStatus(
                R.string.status_upload_waiting,
                R.string.hint_upload_waiting,
                R.color.status_pending
            )

            state.upload == WatchState.UploadPhase.DONE -> showStatus(
                R.string.status_upload_done,
                R.string.hint_upload_done,
                R.color.status_ok
            )

            state.upload == WatchState.UploadPhase.FAILED -> {
                binding.statusText.setText(R.string.status_upload_failed)
                binding.statusText.setTextColor(getColor(R.color.status_error))
                binding.detailText.text = state.message
                    .ifBlank { getString(R.string.err_upload_network) }
                binding.detailText.setTextColor(getColor(R.color.watch_text_tertiary))
            }

            else -> {
                binding.statusText.setText(R.string.status_ready)
                binding.statusText.setTextColor(getColor(R.color.watch_text_secondary))
                binding.detailText.text = state.message
                    .ifBlank { getString(R.string.hint_tap_to_start) }
                binding.detailText.setTextColor(getColor(R.color.watch_text_tertiary))
            }
        }
    }

    private fun showStatus(statusRes: Int, detailRes: Int, colorRes: Int) {
        binding.statusText.setText(statusRes)
        binding.statusText.setTextColor(getColor(colorRes))
        binding.detailText.setText(detailRes)
        binding.detailText.setTextColor(getColor(R.color.watch_text_tertiary))
    }

    private fun setKeepScreenOn(on: Boolean) {
        if (on == keepScreenOn) return
        keepScreenOn = on
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun ensurePermissions() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requiredPermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 100
        private const val KEY_CATEGORY = "selected_category"
        private const val KEY_BROWSE_PANEL = "browse_panel"
    }
}
