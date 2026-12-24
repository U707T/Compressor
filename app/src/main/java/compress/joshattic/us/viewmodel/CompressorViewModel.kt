package compress.joshattic.us.viewmodel

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.SharedPreferences
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import androidx.annotation.OptIn
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import compress.joshattic.us.BuildConfig
import compress.joshattic.us.codec.CodecCapabilities
import compress.joshattic.us.codec.Media3AudioProbe
import compress.joshattic.us.R
import compress.joshattic.us.model.BatchItem
import compress.joshattic.us.model.BatchItemStatus
import compress.joshattic.us.model.BatchLimits
import compress.joshattic.us.model.BatchSummary
import compress.joshattic.us.model.CompressorUiState
import compress.joshattic.us.model.FilenameSegment
import compress.joshattic.us.model.DefaultAudioConfig
import compress.joshattic.us.model.DefaultVideoConfig
import compress.joshattic.us.model.QualityPreset
import compress.joshattic.us.model.QualityPresetConfig
import compress.joshattic.us.model.SaveTargetPreview
import compress.joshattic.us.model.TargetSizePreset
import compress.joshattic.us.model.VideoPickerMode
import compress.joshattic.us.storage.BatchQueueItemSnapshot
import compress.joshattic.us.storage.BatchQueueSnapshot
import compress.joshattic.us.storage.BatchQueueStore
import compress.joshattic.us.storage.ExportHistoryEntry
import compress.joshattic.us.storage.ExportHistoryStore
import compress.joshattic.us.storage.MediaSaver
import compress.joshattic.us.storage.UnsavedOutputRecord
import compress.joshattic.us.storage.UnsavedOutputStore
import compress.joshattic.us.storage.UnsavedOutputs
import compress.joshattic.us.service.CompressionForegroundService
import compress.joshattic.us.utils.DeleteMediaResult
import compress.joshattic.us.utils.DeviceProfile
import compress.joshattic.us.utils.DiskSpaceEstimate
import compress.joshattic.us.utils.DiskSpacePurpose
import compress.joshattic.us.utils.DiskSpaceWarning
import compress.joshattic.us.utils.EncoderTuning
import compress.joshattic.us.utils.HardwareUtils
import compress.joshattic.us.utils.PerformanceMode
import compress.joshattic.us.utils.PerformanceTuning
import compress.joshattic.us.utils.VolumeAudioProcessor
import compress.joshattic.us.utils.deleteMediaUri
import compress.joshattic.us.utils.queryFileName
import compress.joshattic.us.utils.queryFileSize
import compress.joshattic.us.utils.resolveOriginalMediaStore
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

@OptIn(UnstableApi::class)
class CompressorViewModel(application: Application) : AndroidViewModel(application) {
    private data class VideoTrackInfo(
        val mimeType: String?,
        val width: Int,
        val height: Int,
        val frameRate: Float
    )

    private data class CompressionPlan(
        val outputVideoMimeType: String,
        val outputHeight: Int,
        val outputFps: Int,
        val warnings: List<String>,
        val blockingError: String?
    )

    private val _uiState = MutableStateFlow(CompressorUiState())
    val uiState = _uiState.asStateFlow()
    
    private val prefs: SharedPreferences by lazy {
        getApplication<Application>().getSharedPreferences("compressor_prefs", Context.MODE_PRIVATE)
    }

    private class TrackProbe(
        val video: VideoTrackInfo?,
        val audioMime: String?,
        val audioBitrate: Int,
        val aacProfile: Int,
        /**
         * 探测本身是否成功（能打开并遍历轨道）。
         *
         * 与「成功探测、但没有音轨」是两件事：前者说明我们**不知道**有没有音频，
         * 此时绝不能据此移除音频，否则偶发的探测失败会让成品莫名其妙没声音。
         */
        val probeSucceeded: Boolean = true
    ) {
        val hasAudio: Boolean get() = audioMime != null

        /**
         * 是否应当把音频带进导出。
         *
         * 只有在**确定没有音轨**时才返回 false；探测失败一律按「有音频」处理，
         * 让 Media3 自己去处理 —— 它读不到音轨时会直接忽略，不会让视频出错。
         */
        val shouldCarryAudio: Boolean get() = audioMime != null || !probeSucceeded
    }

    companion object {
        private const val LOG_TAG = "Compressor"
        private const val COPY_BUFFER_BYTES = 1024 * 1024
        private const val PREF_EXTRA_SIZE_CUSHION = "extra_size_cushion"
        private const val PREF_CUSTOM_OUTPUT_TREE_URI = "custom_output_tree_uri"
        private const val PREF_CUSTOM_OUTPUT_FOLDER_NAME = "custom_output_folder_name"
        private const val PREF_DEFAULT_PRESET = "default_quality_preset"
        private const val PREF_SAVED_VERSION_CODE = "saved_app_version_code"
        private const val PREF_VIDEO_PICKER_MODE = "video_picker_mode"
        private const val PREF_FILENAME_SEGMENTS = "filename_segments_v2"
        private const val PREF_PERFORMANCE_MODE = "performance_mode"
        private const val DEFAULT_FILENAME_SEGMENTS = "token:original_name|token:compressed"
        private val CURRENT_VERSION_CODE = BuildConfig.VERSION_CODE
        private const val PERSIST_URI_FLAGS =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }

    init {
        val saved = prefs.getLong("total_saved_bytes", 0L)
        val showBitrate = prefs.getBoolean("show_bitrate", false)
        val useMbps = prefs.getBoolean("use_mbps", false)
        val showStorageSaved = prefs.getBoolean("show_storage_saved", true)
        val showTargetSizePreset = prefs.getBoolean("show_target_size_preset", true)
        val extraSizeCushion = prefs.getBoolean(PREF_EXTRA_SIZE_CUSHION, false)
        val autoSaveSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val autoSaveToPhotos = autoSaveSupported && prefs.getBoolean("auto_save_photos", true)
        val customOutputTreeUri = prefs.getString(PREF_CUSTOM_OUTPUT_TREE_URI, null)
        val customOutputFolderName = prefs.getString(PREF_CUSTOM_OUTPUT_FOLDER_NAME, null)
        val defaultPreset = prefs.getString(PREF_DEFAULT_PRESET, null)
            ?.let { stored -> runCatching { QualityPreset.valueOf(stored) }.getOrNull() }
            ?: QualityPreset.CUSTOM
        val videoPickerMode = prefs.getString(PREF_VIDEO_PICKER_MODE, null)
            ?.let { stored -> runCatching { VideoPickerMode.valueOf(stored) }.getOrNull() }
            // Default to the in-app browser: on HyperOS the system photo picker
            // and the SAF flow force the "secure access" dialog for every folder.
            ?: VideoPickerMode.FILE_BROWSER
        val highConfig = loadQualityPresetConfig("preset_high", QualityPresetConfig(resolutionShortSide = 0, targetFps = 0, sizeRatio = 0.7f, audioBitrate = 320_000))
        val mediumConfig = loadQualityPresetConfig("preset_medium", QualityPresetConfig(resolutionShortSide = 1080, targetFps = 30, sizeRatio = 0.4f, audioBitrate = 192_000))
        val lowConfig = loadQualityPresetConfig("preset_low", QualityPresetConfig(resolutionShortSide = 720, targetFps = 30, sizeRatio = 0.2f, audioBitrate = 128_000))
        val sizePresetsList = loadTargetSizePresets()
        val defaultVideo = loadDefaultVideoConfig()
        val defaultAudio = loadDefaultAudioConfig()
        val filenameSegments = deserializeSegments(
            prefs.getString(PREF_FILENAME_SEGMENTS, DEFAULT_FILENAME_SEGMENTS) ?: DEFAULT_FILENAME_SEGMENTS
        )
        val performanceMode = PerformanceMode.fromName(prefs.getString(PREF_PERFORMANCE_MODE, null))

        val savedVersionCode = prefs.getInt(PREF_SAVED_VERSION_CODE, -1)
        val showWhatsNew = savedVersionCode == -1 || CURRENT_VERSION_CODE > savedVersionCode

        _uiState.update { it.copy(
            totalSavedBytes = saved, 
            showBitrate = showBitrate, 
            useMbps = useMbps,
            showStorageSaved = showStorageSaved,
            showTargetSizePreset = showTargetSizePreset,
            videoPickerMode = videoPickerMode,
            extraSizeCushion = extraSizeCushion,
            autoSaveToPhotos = autoSaveToPhotos,
            customOutputTreeUri = customOutputTreeUri,
            customOutputFolderName = customOutputFolderName,
            defaultPreset = defaultPreset,
            highPresetConfig = highConfig,
            mediumPresetConfig = mediumConfig,
            lowPresetConfig = lowConfig,
            targetSizePresets = sizePresetsList,
            defaultVideoConfig = defaultVideo,
            defaultAudioConfig = defaultAudio,
            filenameSegments = filenameSegments,
            performanceMode = performanceMode,
            showWhatsNewDialog = showWhatsNew
        ) }
        checkSupportedCodecs()
        clearCache()
        refreshUnsavedOutputs(prune = true)
        loadExportHistory()
        loadInterruptedBatch()
        loadDeviceProfile()
    }

    /**
     * Reloads the «finished but not saved» index and reconciles it with the files
     * that actually exist in `files/unsaved_batch/` (A1).
     *
     * Pruning only runs once per process start; afterwards the index is refreshed
     * after every preserve/retry/delete so the list cannot show a file the system
     * or the user already removed.
     */
    private fun refreshUnsavedOutputs(prune: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val filesDir = app.filesDir
            runCatching {
                val recoveryDir = UnsavedOutputs.directory(filesDir)
                val pruned = if (prune) {
                    UnsavedOutputs.prune(recoveryDir)
                } else {
                    UnsavedOutputs.PruneResult()
                }
                val stored = UnsavedOutputStore.read(filesDir)
                val existing = UnsavedOutputStore.reconcile(stored) { path ->
                    runCatching { File(path).isFile }.getOrDefault(false)
                }
                // 1.9.6 及更早版本只把成品移进 unsaved_batch、没有索引文件；升级后
                // 这些成品也必须出现在恢复列表里，否则「数小时的编码」就只剩目录里
                // 一个用户看不到的文件。这里把索引之外的真实文件补登记。
                val knownPaths = existing.mapTo(mutableSetOf<String>()) { record ->
                    runCatching { File(record.filePath).canonicalPath }
                        .getOrDefault(record.filePath)
                }
                val adopted = recoveryDir.listFiles()
                    ?.filter { it.isFile }
                    ?.sortedByDescending { it.lastModified() }
                    ?.filter { file ->
                        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                            .let { it !in knownPaths }
                    }
                    ?.map { file ->
                        UnsavedOutputRecord(
                            id = UUID.randomUUID().toString(),
                            filePath = file.absolutePath,
                            displayName = file.name,
                            sizeBytes = file.length(),
                            createdAt = file.lastModified()
                        )
                    }
                    ?: emptyList()
                val merged = (existing + adopted)
                    .sortedByDescending { it.createdAt }
                    .take(UnsavedOutputStore.MAX_RECORDS)
                if (adopted.isNotEmpty() || existing.size != stored.size) {
                    runCatching { UnsavedOutputStore.write(filesDir, merged) }
                }
                _uiState.update { it.copy(unsavedOutputs = merged) }

                // 配额裁剪故意不删最新一份（它可能是数小时编码的唯一副本），因此目录
                // 可能临时超过 2 GB。以前这个结果被直接丢弃，用户只看到「成品记录」变空；
                // 现在把「因保留策略没有清理」回传到记录页，用一次性 Toast + logcat 说明。
                if (pruned.keptBecauseLast.isNotEmpty()) {
                    val keptName = pruned.keptBecauseLast.first().name
                    Log.w(
                        LOG_TAG,
                        "unsaved_batch 超过配额但保留最新成品 kept=$keptName " +
                            "deleted=${pruned.deleted.size}"
                    )
                    _uiState.update {
                        it.copy(
                            recordsMessage = app.getString(
                                R.string.records_unsaved_over_quota,
                                keptName
                            )
                        )
                    }
                }
            }
        }
    }

    private fun exportHistoryFile() = getApplication<Application>().filesDir

    private fun loadExportHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            val entries = runCatching { ExportHistoryStore.read(exportHistoryFile()) }
                .getOrDefault(emptyList())
            _uiState.update { it.copy(exportHistory = entries) }
        }
    }

    /**
     * Restores the «batch was interrupted» prompt (A2).
     *
     * The queue snapshot is written on every meaningful batch transition; if the
     * process dies the last write is what the user gets to resume. Nothing is
     * applied here — the UI asks first, and [resumeInterruptedBatch] is explicit.
     */
    private fun loadInterruptedBatch() {
        viewModelScope.launch(Dispatchers.IO) {
            val snapshot = runCatching { BatchQueueStore.read(getApplication<Application>().filesDir) }
                .getOrNull() ?: return@launch
            if (snapshot.items.isEmpty()) return@launch
            pendingBatchSnapshot = snapshot
            _uiState.update {
                // Never offer a stale queue on top of one that is already loaded.
                if (it.batchItems.isNotEmpty() || it.batchActive) it
                else it.copy(hasInterruptedBatch = true)
            }
        }
    }

    /** The snapshot behind [CompressorUiState.hasInterruptedBatch]. */
    private var pendingBatchSnapshot: BatchQueueSnapshot? = null

    /** Rebuilds the queue from the last persisted snapshot (A2). */
    fun resumeInterruptedBatch() {
        val snapshot = pendingBatchSnapshot ?: return
        pendingBatchSnapshot = null
        val items = snapshot.items.map { item ->
            BatchItem(
                uri = Uri.parse(item.uriString),
                displayName = item.displayName,
                originalSize = item.originalSize,
                // Anything that was mid-flight when the process died becomes
                // pending again; completed saves stay DONE.
                status = runCatching { BatchItemStatus.valueOf(item.statusName) }
                    .getOrDefault(BatchItemStatus.PENDING)
                    .let { if (it == BatchItemStatus.DONE) it else BatchItemStatus.PENDING },
                resultSize = item.resultSize,
                outputName = item.outputName,
                sourceName = item.sourceName,
                sourceUriString = item.sourceUriString,
                sourceOriginalUriString = item.sourceOriginalUriString,
                savedName = item.savedName,
                savedUri = item.savedUri,
                savedLocationUri = item.savedLocationUri,
                savedLocationLabel = item.savedLocationLabel
            )
        }
        _uiState.update {
            it.copy(
                hasInterruptedBatch = false,
                batchItems = items,
                batchActive = false,
                batchIndex = -1,
                batchSummary = null,
                batchOverallProgress = 0f,
                selectedUri = null,
                compressedUri = null,
                compressedSize = 0L,
                currentOutputSize = 0L,
                isCompressing = false,
                progress = 0f,
                error = null,
                errorLog = null
            )
        }
        persistBatchQueue()
    }

    /** Drops the persisted snapshot without restoring it (A2). */
    fun discardInterruptedBatch() {
        pendingBatchSnapshot = null
        _uiState.update { it.copy(hasInterruptedBatch = false) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { BatchQueueStore.clear(getApplication<Application>().filesDir) }
        }
    }

    /**
     * Writes the current queue to disk (A2).
     *
     * Called at every item transition instead of on every progress tick: the
     * progress value itself is cheap to lose (a restored item re-encodes from the
     * start anyway), the queue and its completed items are what matters.
     */
    private fun persistBatchQueue() {
        val state = _uiState.value
        val items = state.batchItems
        if (items.isEmpty() || state.batchSummary != null) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { BatchQueueStore.clear(getApplication<Application>().filesDir) }
            }
            return
        }
        val snapshot = BatchQueueSnapshot(
            items = items.map { item ->
                BatchQueueItemSnapshot(
                    uriString = item.uri.toString(),
                    displayName = item.displayName,
                    originalSize = item.originalSize,
                    statusName = item.status.name,
                    outputName = item.outputName,
                    sourceName = item.sourceName,
                    sourceUriString = item.sourceUriString,
                    sourceOriginalUriString = item.sourceOriginalUriString,
                    savedName = item.savedName,
                    resultSize = item.resultSize,
                    savedUri = item.savedUri,
                    savedLocationUri = item.savedLocationUri,
                    savedLocationLabel = item.savedLocationLabel
                )
            },
            currentIndex = state.batchCurrentItemIndex.takeIf { it >= 0 } ?: state.batchIndex,
            currentProgress = state.progress.coerceIn(0f, 1f),
            savedAt = System.currentTimeMillis()
        )
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { BatchQueueStore.write(getApplication<Application>().filesDir, snapshot) }
        }
    }

    /** Detects the SoC/GPU profile off the main thread and publishes it to the UI. */
    private fun loadDeviceProfile() {
        viewModelScope.launch(Dispatchers.IO) {
            val profile = runCatching {
                HardwareUtils.detectDeviceProfile(getApplication())
            }.getOrNull() ?: DeviceProfile()
            _uiState.update { it.copy(deviceProfile = profile) }
        }
    }

    fun dismissWhatsNewDialog() {
        prefs.edit().putInt(PREF_SAVED_VERSION_CODE, CURRENT_VERSION_CODE).apply()
        _uiState.update { it.copy(showWhatsNewDialog = false) }
    }

    fun showWhatsNewDialog() {
        _uiState.update { it.copy(showWhatsNewDialog = true) }
    }
    
    internal fun checkSupportedCodecs() {
        val allCodecsEnabled = prefs.getBoolean("all_codecs_enabled", false)
        val allCodecsUnlocked = prefs.getBoolean("all_codecs_unlocked", false)
        val supported = mutableListOf<String>()

        if (allCodecsEnabled) {
            supported.addAll(getDeviceEncoders())
        } else {
            supported.add(MimeTypes.VIDEO_H264)
            if (hasEncoder(MimeTypes.VIDEO_H265)) {
                supported.add(MimeTypes.VIDEO_H265)
            }
            if (hasEncoder(MimeTypes.VIDEO_AV1)) {
                supported.add(MimeTypes.VIDEO_AV1)
            }
        }
        
        _uiState.update { 
            var newCodec = it.videoCodec
            if (!supported.contains(newCodec)) {
                newCodec = when {
                    supported.contains(MimeTypes.VIDEO_H265) -> MimeTypes.VIDEO_H265
                    supported.contains(MimeTypes.VIDEO_H264) -> MimeTypes.VIDEO_H264
                    supported.isNotEmpty() -> supported.first()
                    else -> MimeTypes.VIDEO_H264
                }
            }
            it.copy(
                supportedCodecs = supported, 
                videoCodec = newCodec, 
                useH265 = newCodec == MimeTypes.VIDEO_H265,
                allCodecsEnabled = allCodecsEnabled,
                allCodecsUnlocked = allCodecsUnlocked
            ) 
        }
    }

    internal fun getDeviceEncoders(): List<String> = CodecCapabilities.deviceEncoders()

    fun isSoftwareCodec(mimeType: String): Boolean = CodecCapabilities.isSoftwareCodec(mimeType)

    internal fun hasEncoder(mimeType: String): Boolean = CodecCapabilities.hasEncoder(mimeType)

    fun enableAllCodecsFeature() {
        prefs.edit {
            putBoolean("all_codecs_enabled", true)
            putBoolean("all_codecs_unlocked", true)
        }
        checkSupportedCodecs()
    }

    fun disableAllCodecsFeature() {
        prefs.edit {
            putBoolean("all_codecs_enabled", false)
            putBoolean("all_codecs_unlocked", false)
        }
        checkSupportedCodecs()
    }

    private var compressionJob: Job? = null
    private var exportSetupJob: Job? = null
    /** Incremented by every cancel; stale setup coroutines must not start an export. */
    @Volatile private var exportToken = 0
    private var activeTransformer: Transformer? = null
    private val probeCache = object : LinkedHashMap<Uri, TrackProbe>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uri, TrackProbe>?): Boolean =
            size > 4
    }
    private var pendingCompletion: CompletableDeferred<Boolean>? = null
    private var batchJob: Job? = null
    @Volatile private var batchCancelled = false
    private var batchWakeLock: PowerManager.WakeLock? = null
    /** Incremented whenever a batch starts or is cancelled; stale runners must not write state. */
    @Volatile private var batchGeneration = 0
    /** Output names already used by successful saves in the current batch. */
    private val batchOutputNames = mutableSetOf<String>()
    /** In-flight recovery retries, keyed by unsaved-output record id. */
    private val retryingUnsavedIds =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private suspend fun probeTracksCached(context: Context, uri: Uri): TrackProbe =
        withContext(Dispatchers.IO) {
            synchronized(probeCache) { probeCache[uri] } ?: run {
                val fresh = probeTracks(context, uri)
                // 探测失败的结果不缓存：一次偶发的 IO 失败不该永久毒化这条视频，
                // 否则重试或再压一次仍然会「没有音轨」。
                if (fresh.probeSucceeded) {
                    synchronized(probeCache) { probeCache[uri] = fresh }
                }
                fresh
            }
        }

    /**
     * Drops one cached probe.
     *
     * The cache is keyed by Uri, and the built-in browser selects files by path:
     * a file replaced externally at the same path must not keep its old track
     * info (which could wrongly say "no audio track").
     */
    private fun invalidateProbe(uri: Uri) {
        synchronized(probeCache) { probeCache.remove(uri) }
    }

    fun updateSelectedUri(context: Context, uri: Uri) {
        // 导出/批量进行中又收到新的选择（分享进来、从文件管理器"打开方式"打开另一条）：
        // 直接 loadSelection 会把 selectedUri/originalName 换成新视频，而旧 Transformer
        // 仍在编码 → 成品按"当前状态"命名保存、结果页「删除原视频」删的是新视频。
        // 这里先取消并拒绝，宁可让用户重选，也不能错配/删错。
        val state = _uiState.value
        if (state.batchActive || batchJob?.isActive == true) {
            _uiState.update {
                it.copy(error = getApplication<Application>().getString(R.string.error_busy_batch))
            }
            return
        }
        if (state.isSaving) {
            // 保存期间拒绝换片属于「拒绝」而不是「失败」：此时结果页正在展示刚压好的
            // 成品，把提示写进 error 会让顶层路由切到「压缩失败」页（compressedUri 非空
            // 也照样被 error 盖掉），用户在那里点重试还会删掉正在写的成品。改用 Toast，
            // 成品与结果页都不受影响；与 startCompression 拒绝连点时的提示方式一致。
            Toast.makeText(
                context,
                getApplication<Application>().getString(R.string.error_busy_saving),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (state.isCompressing) {
            cancelCompression()
            _uiState.update {
                it.copy(error = getApplication<Application>().getString(R.string.error_busy_switch_video))
            }
            return
        }
        invalidateProbe(uri)
        viewModelScope.launch(Dispatchers.IO) { loadSelection(context, uri) }
    }

    /**
     * Probes [uri] and resets the single-item configuration state. Suspending so
     * the batch engine can load items one after another without racing itself.
     */
    private suspend fun loadSelection(context: Context, uri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            var size = 0L
            var width = 0
            var height = 0
            var bitrate = 0
            var audioBitrate = 0
            var fps = 30f
            var videoMime: String? = null
            var duration = 0L
            var originalName: String? = null
            var originalMediaUri: Uri? = null

            try {
                val probe = probeTracksCached(context, uri)
                if (probe.video == null) {
                    _uiState.update {
                        it.copy(error = getApplication<Application>().getString(R.string.error_video_track_unreadable))
                    }
                    return@withContext false
                }
                audioBitrate = probe.audioBitrate
                videoMime = probe.video?.mimeType
                val videoInfo = probe.video

                val resolvedMedia = resolveOriginalMediaStore(context, uri)
                originalMediaUri = resolvedMedia?.first
                originalName = resolvedMedia?.second ?: queryFileName(context, uri)
                if (!originalName.isNullOrBlank() && !originalName.contains(".")) {
                    val ext = videoMime?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "mp4"
                    originalName = "$originalName.$ext"
                }

                // use{} 收口：cursor 以前只在 moveToFirst() 为 true 时才 close()，
                // 空游标或中途抛异常都会漏，provider 的窗口被占住（长批量尤其明显）。
                context.contentResolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (cursor.moveToFirst() && sizeIndex != -1 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
                if (size <= 0L) {
                    try {
                        context.contentResolver.openFileDescriptor(uri, "r")?.use {
                            size = it.statSize
                        }
                    } catch (_: Exception) {
                    }
                }
                if (size <= 0L && uri.scheme == "file") {
                    size = File(uri.path ?: "").length()
                }

                // try/finally：MediaMetadataRetriever 持有 native 解码资源，以前
                // release() 只在正常路径执行，任何一次 extractMetadata 抛异常都会漏，
                // 一批失败条目累积下来就是「压到第 N 条开始报 decoder 初始化失败」。
                val retriever = android.media.MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)

                    width = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    height = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0

                    val rotation = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (rotation == 90 || rotation == 270) {
                        val temp = width
                        width = height
                        height = temp
                    }

                    bitrate = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
                    duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L

                    val fpsStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                    fps = fpsStr?.toFloatOrNull() ?: 0f
                } finally {
                    runCatching { retriever.release() }
                }
                if (fps <= 0f && videoInfo != null && videoInfo.frameRate > 0f) {
                    fps = videoInfo.frameRate
                }
                // VFR sources (social media downloads, screen recordings) can report 0,
                // NaN or absurd values. Normalise before it reaches Media3.
                fps = if (fps.isNaN() || fps < 1f || fps > 240f) 30f else fps
            } catch (e: Exception) {
                e.printStackTrace()
            }

            val current = _uiState.value
            val videoConfig = current.defaultVideoConfig
            val audioConfig = current.defaultAudioConfig

            val defaultTargetMb = if (size > 0) (size / (1024.0 * 1024.0) * videoConfig.defaultSizeRatio).toFloat().coerceAtLeast(0.1f) else 10f

            val preferredCodec = if (current.supportedCodecs.contains(videoConfig.defaultVideoCodec)) videoConfig.defaultVideoCodec
                                 else if (current.supportedCodecs.contains(MimeTypes.VIDEO_H265)) MimeTypes.VIDEO_H265
                                 else MimeTypes.VIDEO_H264

            // Reuse the shared portrait-aware conversion instead of a local copy.
            val probeState = _uiState.value.copy(originalWidth = width, originalHeight = height)
            val targetHeight = if (videoConfig.defaultTargetResolutionHeight > 0) {
                probeState.heightForShortSide(videoConfig.defaultTargetResolutionHeight)
            } else {
                height
            }
            val targetFpsVal = if (videoConfig.defaultTargetFps > 0 && fps >= videoConfig.defaultTargetFps) videoConfig.defaultTargetFps else 0

            _uiState.update { state ->
                state.copy(
                    selectedUri = uri,
                    originalMediaUri = originalMediaUri,
                    originalSize = size,
                    originalWidth = width,
                    originalHeight = height,
                    originalBitrate = bitrate,
                    originalAudioBitrate = audioBitrate,
                    originalFps = fps,
                    originalVideoMime = videoMime,
                    durationMs = duration,
                    originalName = originalName,
                    targetSizeMb = defaultTargetMb,
                    targetResolutionHeight = targetHeight,
                    targetFps = targetFpsVal,
                     videoCodec = preferredCodec,
                     useH265 = preferredCodec == MimeTypes.VIDEO_H265,
                     activePreset = QualityPreset.CUSTOM,
                     audioBitrate = if (audioConfig.defaultAudioBitrate > 0 && audioBitrate > 0) {
                         minOf(audioConfig.defaultAudioBitrate, audioBitrate)
                     } else {
                         audioConfig.defaultAudioBitrate
                     },
                     audioBitrateLocked = false,
                     targetResolutionLocked = false,
                     targetFpsLocked = false,
                     removeAudio = audioConfig.defaultRemoveAudio,
                    audioVolume = audioConfig.defaultAudioVolume,
                    isCompressing = false,
                    progress = 0f,
                    compressedUri = null,
                    compressedSize = 0L,
                    currentOutputSize = 0L,
                    error = null,
                    errorLog = null,
                    saveSuccess = false,
                    saveFallbackReason = null,
                    savedAsName = null,
                    unsavedOutputPath = null,
                    outputOverwroteSource = false,
                    saveError = null,
                    isSaving = false,
                    isOriginalDeleted = false,
                    isDeletingOriginal = false,
                    deleteOriginalError = null,
                    hasShared = false,
                    // 删除原视频确认框要能显示「删的是哪个文件、在哪个目录」（B4）。
                    sourceLocationLabel = MediaSaver.describeSourceLocation(
                        context,
                        originalMediaUri ?: uri
                    ),
                    saveTargetPreview = null,
                    saveRequestedName = null,
                    diskSpaceWarning = null,
                    savedOutputUri = null,
                    savedOutputLocationUri = null
                ).autoAdjust(defaultTargetMb)
            }

            val defaultPreset = _uiState.value.defaultPreset
            if (defaultPreset != QualityPreset.CUSTOM) {
                applyPreset(defaultPreset)
            }
            true
        }

    fun markAsShared() {
        _uiState.update { it.copy(hasShared = true) }
    }
    
    fun applyPreset(preset: QualityPreset) {
        if (preset == QualityPreset.CUSTOM) {
             _uiState.update { it.copy(activePreset = QualityPreset.CUSTOM) }
             return
        }
        
        val current = _uiState.value

        val config = when(preset) {
            QualityPreset.HIGH -> current.highPresetConfig
            QualityPreset.MEDIUM -> current.mediumPresetConfig
            QualityPreset.LOW -> current.lowPresetConfig
            else -> null
        }

        if (config != null) {
            val targetHeight = if (config.resolutionShortSide > 0) {
                current.heightForShortSide(config.resolutionShortSide)
            } else {
                current.originalHeight
            }
            val targetFpsVal = if (config.targetFps > 0 && current.originalFps >= config.targetFps) config.targetFps else 0
            val targetMb = (current.originalSize / (1024.0 * 1024.0) * config.sizeRatio).toFloat().coerceAtLeast(0.1f)
            // A preset cannot add audio detail the source does not have. Keep the
            // configured rate only when it is at or below the source rate.
            val presetAudioBitrate = if (config.audioBitrate > 0 && current.originalAudioBitrate > 0) {
                minOf(config.audioBitrate, current.originalAudioBitrate)
            } else {
                config.audioBitrate
            }

            _uiState.update { 
                it.copy(
                    activePreset = preset,
                    targetResolutionHeight = targetHeight,
                    targetFps = targetFpsVal,
                    targetSizeMb = targetMb,
                    audioBitrate = presetAudioBitrate,
                    audioBitrateLocked = true,
                    targetResolutionLocked = true,
                    targetFpsLocked = true
                ).autoAdjust(targetMb, lockAudioBitrate = true, allowUpward = false)
            }
        }
    }

    fun setDefaultPreset(preset: QualityPreset) {
        prefs.edit { putString(PREF_DEFAULT_PRESET, preset.name) }
        _uiState.update { it.copy(defaultPreset = preset) }
    }

    fun updateHighPresetConfig(config: QualityPresetConfig) {
        _uiState.update { it.copy(highPresetConfig = config) }
        saveQualityPresetConfig("preset_high", config)
    }

    fun updateMediumPresetConfig(config: QualityPresetConfig) {
        _uiState.update { it.copy(mediumPresetConfig = config) }
        saveQualityPresetConfig("preset_medium", config)
    }

    fun updateLowPresetConfig(config: QualityPresetConfig) {
        _uiState.update { it.copy(lowPresetConfig = config) }
        saveQualityPresetConfig("preset_low", config)
    }

    fun resetQualityPresets() {
        val defaultConfigHigh = QualityPresetConfig(resolutionShortSide = 0, targetFps = 0, sizeRatio = 0.7f, audioBitrate = 320_000)
        val defaultConfigMedium = QualityPresetConfig(resolutionShortSide = 1080, targetFps = 30, sizeRatio = 0.4f, audioBitrate = 192_000)
        val defaultConfigLow = QualityPresetConfig(resolutionShortSide = 720, targetFps = 30, sizeRatio = 0.2f, audioBitrate = 128_000)
        _uiState.update { it.copy(
            highPresetConfig = defaultConfigHigh,
            mediumPresetConfig = defaultConfigMedium,
            lowPresetConfig = defaultConfigLow
        ) }
        prefs.edit().remove("preset_high").remove("preset_medium").remove("preset_low").apply()
    }

    fun addTargetSizePreset(label: String, sizeMb: Float) {
        val newPreset = compress.joshattic.us.model.TargetSizePreset(
            id = "custom_" + System.currentTimeMillis(),
            sizeMb = sizeMb,
            label = label,
            isCustom = true
        )
        val newList = (_uiState.value.targetSizePresets + newPreset).sortedBy { it.sizeMb }
        _uiState.update { it.copy(targetSizePresets = newList) }
        saveTargetSizePresets(newList)
    }

    fun updateTargetSizePreset(id: String, label: String, sizeMb: Float) {
        val newList = _uiState.value.targetSizePresets.map { preset ->
            if (preset.id == id) preset.copy(label = label, sizeMb = sizeMb)
            else preset
        }.sortedBy { it.sizeMb }
        _uiState.update { it.copy(targetSizePresets = newList) }
        saveTargetSizePresets(newList)
    }

    fun deleteTargetSizePreset(id: String) {
        val newList = _uiState.value.targetSizePresets.filterNot { it.id == id }.sortedBy { it.sizeMb }
        _uiState.update { it.copy(targetSizePresets = newList) }
        saveTargetSizePresets(newList)
    }

    fun resetTargetSizePresets() {
        val newList = compress.joshattic.us.model.defaultTargetSizePresets.sortedBy { it.sizeMb }
        _uiState.update { it.copy(targetSizePresets = newList) }
        prefs.edit().remove("target_size_presets").apply()
    }

    fun updateDefaultVideoConfig(config: DefaultVideoConfig) {
        _uiState.update { it.copy(defaultVideoConfig = config) }
        saveDefaultVideoConfig(config)
    }

    fun resetDefaultVideoConfig() {
        val defaultConfig = DefaultVideoConfig()
        _uiState.update { it.copy(defaultVideoConfig = defaultConfig) }
        prefs.edit().remove("default_video_config").apply()
    }

    fun updateDefaultAudioConfig(config: DefaultAudioConfig) {
        _uiState.update { it.copy(defaultAudioConfig = config) }
        saveDefaultAudioConfig(config)
    }

    fun resetDefaultAudioConfig() {
        val defaultConfig = DefaultAudioConfig()
        _uiState.update { it.copy(defaultAudioConfig = defaultConfig) }
        prefs.edit().remove("default_audio_config").apply()
    }

    internal fun normalizeSegments(segments: List<FilenameSegment>): List<FilenameSegment> {
        val result = mutableListOf<FilenameSegment>()
        var currentText = ""
        for (seg in segments) {
            when (seg) {
                is FilenameSegment.Text -> {
                    currentText += seg.value
                }
                is FilenameSegment.Token -> {
                    result.add(FilenameSegment.Text(currentText))
                    currentText = ""
                    result.add(seg)
                }
            }
        }
        result.add(FilenameSegment.Text(currentText))
        return result
    }

    fun updateFilenameSegments(segments: List<FilenameSegment>) {
        val normalized = normalizeSegments(segments)
        _uiState.update { it.copy(filenameSegments = normalized) }
        prefs.edit().putString(PREF_FILENAME_SEGMENTS, serializeSegments(normalized)).apply()
    }

    fun insertFilenameTokenAt(index: Int, tokenKey: String) {
        val current = _uiState.value.filenameSegments
        // Each token can only be added once
        if (current.any { it is FilenameSegment.Token && it.key == tokenKey }) return
        val newList = current.toMutableList()
        val clampedIndex = index.coerceIn(0, newList.size)
        newList.add(clampedIndex, FilenameSegment.Token(tokenKey))
        updateFilenameSegments(newList)
    }

    fun removeFilenameSegmentAt(index: Int) {
        val current = _uiState.value.filenameSegments.toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            updateFilenameSegments(current)
        }
    }

    fun moveFilenameSegment(fromIndex: Int, toIndex: Int) {
        val current = _uiState.value.filenameSegments.toMutableList()
        if (fromIndex in current.indices && toIndex in current.indices) {
            val item = current.removeAt(fromIndex)
            current.add(toIndex, item)
            updateFilenameSegments(current)
        }
    }

    fun resetFilenamePattern() {
        val defaultSegments = listOf(
            FilenameSegment.Token("original_name"),
            FilenameSegment.Token("compressed")
        )
        updateFilenameSegments(defaultSegments)
    }

    internal fun serializeSegments(segments: List<FilenameSegment>): String {
        return segments
            .filter { it !is FilenameSegment.Text || it.value.isNotEmpty() }
            .joinToString("|") { seg ->
                when (seg) {
                    is FilenameSegment.Text -> "text:${seg.value}"
                    is FilenameSegment.Token -> "token:${seg.key}"
                }
            }
    }

    internal fun deserializeSegments(raw: String): List<FilenameSegment> {
        if (raw.isBlank()) return normalizeSegments(emptyList())
        val parsed = raw.split("|").mapNotNull { part ->
            when {
                part.startsWith("text:") -> {
                    val value = part.removePrefix("text:")
                    if (value.isNotEmpty()) FilenameSegment.Text(value) else null
                }
                part.startsWith("token:") -> {
                    val key = part.removePrefix("token:")
                    if (key.isNotEmpty()) FilenameSegment.Token(key) else null
                }
                else -> null
            }
        }
        return normalizeSegments(parsed)
    }

    fun generatePreviewFileName(state: CompressorUiState): String {
        return compressedOutputFileName(state)
    }

    internal fun compressedOutputFileName(state: CompressorUiState): String {
        val dateStr by lazy { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) }
        val timeStr by lazy { SimpleDateFormat("HH-mm-ss", Locale.US).format(Date()) }
        val randomStr by lazy { String.format(Locale.US, "%06d", (0..999999).random()) }

        val resStr by lazy {
            val h = if (state.targetResolutionHeight > 0) state.targetResolutionHeight else state.originalHeight
            if (h > 0) "${h}p" else "1080p"
        }

        val fpsStr by lazy {
            val fps = if (state.targetFps > 0) state.targetFps else state.originalFps.toInt()
            if (fps > 0) "${fps}fps" else "30fps"
        }

        val videoBitrateStr by lazy {
            val calcBitrate = state.targetBitrate
            if (calcBitrate > 0) {
                if (state.useMbps) {
                    val mbps = calcBitrate / 1_000_000f
                    String.format(Locale.US, "Video_%.1fMbps", mbps)
                } else {
                    val kbps = calcBitrate / 1000
                    "Video_${kbps}kbps"
                }
            } else {
                "Video_5Mbps"
            }
        }

        val audioBitrateStr by lazy {
            if (state.removeAudio) {
                "NoAudio"
            } else {
                val kbps = if (state.audioBitrate > 0) state.audioBitrate / 1000 else 128
                "Audio_${kbps}kbps"
            }
        }

        val encodingStr by lazy {
            when (state.videoCodec) {
                MimeTypes.VIDEO_H265 -> "H265"
                MimeTypes.VIDEO_H264 -> "H264"
                MimeTypes.VIDEO_AV1 -> "AV1"
                MimeTypes.VIDEO_VP9 -> "VP9"
                else -> state.videoCodec.substringAfterLast("/").uppercase(Locale.US)
            }
        }

        val audioStatusStr by lazy {
            if (state.removeAudio) "NoAudio" else "WithAudio"
        }

        val presetStr by lazy {
            when (state.activePreset) {
                QualityPreset.HIGH -> "High"
                QualityPreset.MEDIUM -> "Medium"
                QualityPreset.LOW -> "Low"
                QualityPreset.CUSTOM -> "Custom"
            }
        }

        val originalNameStr by lazy {
            state.originalName?.substringBeforeLast(".")?.takeIf { it.isNotBlank() } ?: "Compressed"
        }

        val parts = mutableListOf<String>()
        for (segment in state.filenameSegments) {
            val evaluated = when (segment) {
                is FilenameSegment.Text -> segment.value.trim()
                is FilenameSegment.Token -> when (segment.key) {
                    "original_name" -> originalNameStr
                    "compressed" -> "Compressed"
                    "date" -> dateStr
                    "time" -> timeStr
                    "random" -> randomStr
                    "resolution" -> resStr
                    "framerate", "fps" -> fpsStr
                    "bitrate" -> videoBitrateStr
                    "audio_bitrate" -> audioBitrateStr
                    "encoding", "codec" -> encodingStr
                    "audio_status" -> audioStatusStr
                    "preset" -> presetStr
                    else -> segment.key
                }
            }
            if (evaluated.isNotBlank()) {
                parts.add(evaluated)
            }
        }

        val rawName = parts.joinToString("_")
        val sanitized = rawName
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')

        val finalStem = if (sanitized.isBlank()) "Compressed_${System.currentTimeMillis()}" else sanitized
        return "$finalStem.mp4"
    }

    private fun saveDefaultVideoConfig(config: DefaultVideoConfig) {
        val obj = JSONObject().apply {
            put("defaultVideoCodec", config.defaultVideoCodec)
            put("defaultTargetResolutionHeight", config.defaultTargetResolutionHeight)
            put("defaultTargetFps", config.defaultTargetFps)
            put("defaultSizeRatio", config.defaultSizeRatio.toDouble())
        }
        prefs.edit().putString("default_video_config", obj.toString()).apply()
    }

    private fun loadDefaultVideoConfig(): DefaultVideoConfig {
        val str = prefs.getString("default_video_config", null) ?: return DefaultVideoConfig()
        return try {
            val obj = JSONObject(str)
            DefaultVideoConfig(
                defaultVideoCodec = obj.optString("defaultVideoCodec", MimeTypes.VIDEO_H265),
                defaultTargetResolutionHeight = obj.optInt("defaultTargetResolutionHeight", 0),
                defaultTargetFps = obj.optInt("defaultTargetFps", 0),
                defaultSizeRatio = obj.optDouble("defaultSizeRatio", 0.7).toFloat()
            )
        } catch (e: Exception) {
            DefaultVideoConfig()
        }
    }

    private fun saveDefaultAudioConfig(config: DefaultAudioConfig) {
        val obj = JSONObject().apply {
            put("defaultAudioBitrate", config.defaultAudioBitrate)
            put("defaultRemoveAudio", config.defaultRemoveAudio)
            put("defaultAudioVolume", config.defaultAudioVolume.toDouble())
        }
        prefs.edit().putString("default_audio_config", obj.toString()).apply()
    }

    private fun loadDefaultAudioConfig(): DefaultAudioConfig {
        val str = prefs.getString("default_audio_config", null) ?: return DefaultAudioConfig()
        return try {
            val obj = JSONObject(str)
            DefaultAudioConfig(
                defaultAudioBitrate = obj.optInt("defaultAudioBitrate", 128_000),
                defaultRemoveAudio = obj.optBoolean("defaultRemoveAudio", false),
                defaultAudioVolume = obj.optDouble("defaultAudioVolume", 1.0).toFloat()
            )
        } catch (e: Exception) {
            DefaultAudioConfig()
        }
    }

    private fun saveQualityPresetConfig(key: String, config: QualityPresetConfig) {
        val obj = JSONObject().apply {
            put("resolutionShortSide", config.resolutionShortSide)
            put("targetFps", config.targetFps)
            put("sizeRatio", config.sizeRatio.toDouble())
            put("audioBitrate", config.audioBitrate)
            if (config.label != null) put("label", config.label) else put("label", JSONObject.NULL)
        }
        prefs.edit().putString(key, obj.toString()).apply()
    }

    private fun loadQualityPresetConfig(key: String, default: QualityPresetConfig): QualityPresetConfig {
        val str = prefs.getString(key, null) ?: return default
        return try {
            val obj = JSONObject(str)
            QualityPresetConfig(
                resolutionShortSide = obj.getInt("resolutionShortSide"),
                targetFps = obj.getInt("targetFps"),
                sizeRatio = obj.getDouble("sizeRatio").toFloat(),
                audioBitrate = obj.getInt("audioBitrate"),
                label = when {
                    !obj.has("label") || obj.isNull("label") -> null
                    else -> obj.optString("label", "").takeIf { it.isNotBlank() }
                }
            )
        } catch (e: Exception) {
            try {
                val parts = str.split(",")
                QualityPresetConfig(
                    resolutionShortSide = parts[0].toInt(),
                    targetFps = parts[1].toInt(),
                    sizeRatio = parts[2].toFloat(),
                    audioBitrate = parts[3].toInt(),
                    label = null
                )
            } catch (ex: Exception) {
                default
            }
        }
    }

    private fun saveTargetSizePresets(list: List<compress.joshattic.us.model.TargetSizePreset>) {
        val array = JSONArray()
        for (preset in list) {
            val obj = JSONObject().apply {
                put("id", preset.id)
                put("sizeMb", preset.sizeMb.toDouble())
                put("label", preset.label)
                put("isCustom", preset.isCustom)
            }
            array.put(obj)
        }
        prefs.edit().putString("target_size_presets", array.toString()).apply()
    }

    private fun loadTargetSizePresets(): List<compress.joshattic.us.model.TargetSizePreset> {
        val str = prefs.getString("target_size_presets", null) ?: return compress.joshattic.us.model.defaultTargetSizePresets.sortedBy { it.sizeMb }
        return try {
            val parsedList = if (str.startsWith("[")) {
                val array = JSONArray(str)
                val list = mutableListOf<compress.joshattic.us.model.TargetSizePreset>()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    list.add(
                        compress.joshattic.us.model.TargetSizePreset(
                            id = obj.getString("id"),
                            sizeMb = obj.getDouble("sizeMb").toFloat(),
                            label = obj.getString("label"),
                            isCustom = obj.optBoolean("isCustom", false)
                        )
                    )
                }
                list
            } else {
                // Legacy split parser fallback
                str.split(";\n", ";").mapNotNull { itemStr ->
                    val parts = itemStr.trim().split("|")
                    if (parts.size >= 4) {
                        compress.joshattic.us.model.TargetSizePreset(
                            id = parts[0],
                            sizeMb = parts[1].toFloat(),
                            label = parts[2],
                            isCustom = parts[3].trim().toBoolean()
                        )
                    } else null
                }
            }

            if (parsedList.isEmpty()) {
                compress.joshattic.us.model.defaultTargetSizePresets.sortedBy { it.sizeMb }
            } else {
                var needsSave = false
                val migrated = parsedList.map { preset ->
                    if (preset.id == "discord" && !preset.isCustom && preset.sizeMb == 10f) {
                        needsSave = true
                        preset.copy(sizeMb = 20f, label = "Discord")
                    } else {
                        preset
                    }
                }.toMutableList()

                if (migrated.none { it.id == "github" }) {
                    migrated.add(compress.joshattic.us.model.TargetSizePreset("github", 10f, "GitHub", isCustom = false))
                    needsSave = true
                }

                // Fix duplicate GitHub: discord was previously not renamable, so any
                // stored custom label for discord that equals "GitHub" is likely an
                // accidental rename that was previously invisible and now shows as duplicate.
                // Reset such cases to default.
                for (i in migrated.indices) {
                    val p = migrated[i]
                    if (p.id == "discord" && !p.isCustom) {
                        val labelLower = p.label.trim().lowercase()
                        if (labelLower == "github" || (labelLower.contains("github") && labelLower.contains("discord"))) {
                            migrated[i] = p.copy(label = "Discord")
                            needsSave = true
                        }
                    }
                }

                // Deduplicate by id (keep first occurrence)
                val seenIds = mutableSetOf<String>()
                val dedupedById = mutableListOf<compress.joshattic.us.model.TargetSizePreset>()
                for (preset in migrated) {
                    if (seenIds.add(preset.id)) {
                        dedupedById.add(preset)
                    } else {
                        needsSave = true
                    }
                }

                // Remove custom presets that duplicate a default preset's size+label
                // e.g., user previously added a custom 10MB "GitHub" before the default existed
                val defaultKeys = compress.joshattic.us.model.defaultTargetSizePresets
                    .associateBy { it.sizeMb to it.label.lowercase() }
                val nonCustomKeys = dedupedById.filter { !it.isCustom }
                    .associateBy { it.sizeMb to it.label.lowercase() }
                val finalList = mutableListOf<compress.joshattic.us.model.TargetSizePreset>()
                for (preset in dedupedById) {
                    if (preset.isCustom) {
                        val key = preset.sizeMb to preset.label.trim().lowercase()
                        if (key in nonCustomKeys || key in defaultKeys) {
                            needsSave = true
                            continue
                        }
                    }
                    finalList.add(preset)
                }

                val result = finalList.sortedBy { it.sizeMb }
                if (needsSave || result.size != migrated.size) {
                    saveTargetSizePresets(result)
                }
                result
            }
        } catch (e: Exception) {
            compress.joshattic.us.model.defaultTargetSizePresets.sortedBy { it.sizeMb }
        }
    }

    fun setTargetSizePreview(mb: Float) {
        _uiState.update { current ->
            val fromPreset = current.activePreset != QualityPreset.CUSTOM
            val state = current.copy(
                targetSizeMb = mb,
                activePreset = QualityPreset.CUSTOM,
                targetResolutionLocked = if (fromPreset) false else current.targetResolutionLocked,
                targetFpsLocked = if (fromPreset) false else current.targetFpsLocked,
                audioBitrateLocked = if (fromPreset) false else current.audioBitrateLocked
            )
            state.autoAdjust(mb)
        }
    }

    fun setTargetSize(mb: Float) {
        _uiState.update { current ->
            val fromPreset = current.activePreset != QualityPreset.CUSTOM
            val state = current.copy(
                targetSizeMb = mb,
                activePreset = QualityPreset.CUSTOM,
                targetResolutionLocked = if (fromPreset) false else current.targetResolutionLocked,
                targetFpsLocked = if (fromPreset) false else current.targetFpsLocked,
                audioBitrateLocked = if (fromPreset) false else current.audioBitrateLocked
            )
            state.autoAdjust(mb)
        }
    }

    fun selectTargetSizePreset(mb: Float) {
        _uiState.update { current ->
            current.copy(
                targetSizeMb = mb,
                activePreset = QualityPreset.CUSTOM,
                targetResolutionLocked = false,
                targetFpsLocked = false,
                audioBitrateLocked = false
            ).autoAdjust(mb)
        }
    }

    fun setVideoCodec(codec: String) {
        _uiState.update { 
            val temp = it.copy(
                videoCodec = codec, 
                useH265 = codec == MimeTypes.VIDEO_H265, 
                activePreset = QualityPreset.CUSTOM
            )
            temp.autoAdjust(temp.targetSizeMb)
        }
    }

    fun toggleShowBitrate() {
        _uiState.update { 
            val newValue = !it.showBitrate
            prefs.edit { putBoolean("show_bitrate", newValue) }
            it.copy(showBitrate = newValue)
        }
    }

    fun toggleBitrateUnit() {
        _uiState.update { 
            val newValue = !it.useMbps
            prefs.edit { putBoolean("use_mbps", newValue) }
            it.copy(useMbps = newValue)
        }
    }

    fun toggleShowStorageSaved() {
        _uiState.update { 
            val newValue = !it.showStorageSaved
            prefs.edit { putBoolean("show_storage_saved", newValue) }
            it.copy(showStorageSaved = newValue)
        }
    }

    fun toggleShowTargetSizePreset() {
        _uiState.update { 
            val newValue = !it.showTargetSizePreset
            prefs.edit { putBoolean("show_target_size_preset", newValue) }
            it.copy(showTargetSizePreset = newValue)
        }
    }

    fun setVideoPickerMode(mode: VideoPickerMode) {
        prefs.edit { putString(PREF_VIDEO_PICKER_MODE, mode.name) }
        _uiState.update { it.copy(videoPickerMode = mode) }
    }

    fun toggleAutoSaveToPhotos() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        _uiState.update { 
            val newValue = !it.autoSaveToPhotos
            prefs.edit { putBoolean("auto_save_photos", newValue) }
            it.copy(autoSaveToPhotos = newValue)
        }
    }

    fun toggleExtraSizeCushion() {
        _uiState.update { current ->
            val newValue = !current.extraSizeCushion
            prefs.edit { putBoolean(PREF_EXTRA_SIZE_CUSHION, newValue) }
            val updated = current.copy(extraSizeCushion = newValue)
            if (updated.durationMs > 0) {
                updated.autoAdjust(updated.targetSizeMb)
            } else {
                updated
            }
        }
    }

    fun setCustomOutputFolder(context: Context, treeUri: Uri): Boolean {
        return try {
            releasePersistedTreeUri(context, _uiState.value.customOutputTreeUri)
            context.contentResolver.takePersistableUriPermission(treeUri, PERSIST_URI_FLAGS)
            val folderName = resolveFolderDisplayName(context, treeUri)
            prefs.edit {
                putString(PREF_CUSTOM_OUTPUT_TREE_URI, treeUri.toString())
                putString(PREF_CUSTOM_OUTPUT_FOLDER_NAME, folderName)
            }
            _uiState.update {
                it.copy(
                    customOutputTreeUri = treeUri.toString(),
                    customOutputFolderName = folderName
                )
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun clearCustomOutputFolder(context: Context) {
        releasePersistedTreeUri(context, _uiState.value.customOutputTreeUri)
        prefs.edit {
            remove(PREF_CUSTOM_OUTPUT_TREE_URI)
            remove(PREF_CUSTOM_OUTPUT_FOLDER_NAME)
        }
        _uiState.update {
            it.copy(customOutputTreeUri = null, customOutputFolderName = null)
        }
    }

    private fun releasePersistedTreeUri(context: Context, uriString: String?) {
        if (uriString.isNullOrBlank()) return
        try {
            val uri = Uri.parse(uriString)
            val stillHeld = context.contentResolver.persistedUriPermissions.any { it.uri == uri }
            if (stillHeld) {
                context.contentResolver.releasePersistableUriPermission(uri, PERSIST_URI_FLAGS)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun resolveFolderDisplayName(context: Context, treeUri: Uri): String {
        DocumentFile.fromTreeUri(context, treeUri)?.name?.takeIf { it.isNotBlank() }?.let { return it }
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val path = docId.substringAfter(':', missingDelimiterValue = docId)
            path.substringAfterLast('/').ifBlank { path }.ifBlank {
                getApplication<Application>().getString(R.string.output_location_default)
            }
        } catch (_: Exception) {
            getApplication<Application>().getString(R.string.output_location_default)
        }
    }

    /**
     * Save pre-flight (A3/A4): resolves the expected target name first, asks for
     * confirmation only when something is actually replaced or renamed, then
     * checks the destination's free space before writing anything.
     */
    fun prepareSingleSave(context: Context) {
        val state = _uiState.value
        if (state.isSaving || state.compressedUri == null) return
        // Resolve the template name once: `time`/`random` tokens would otherwise
        // produce a different name when the save actually runs.
        val requestedName = compressedOutputFileName(state)
        _uiState.update { it.copy(saveRequestedName = requestedName) }
        viewModelScope.launch {
            val preview = runCatching {
                MediaSaver.previewTarget(
                    context = context,
                    targetName = requestedName,
                    sourceName = state.originalName,
                    sourceUri = saveSourceUri(state),
                    treeUri = state.customOutputTreeUri
                )
            }.getOrNull()
            if (preview == null || !requiresSaveConfirmation(preview)) {
                // 没有冲突/改名就不弹框，保持一次点击完成保存（A4 只把隐含行为
                // 变成可见确认，不能给正常保存加一步）。
                continueSingleSave(context)
                return@launch
            }
            _uiState.update { it.copy(saveTargetPreview = preview) }
        }
    }

    private fun requiresSaveConfirmation(preview: SaveTargetPreview): Boolean =
        preview.existingOutput || preview.willUseUniqueName ||
            preview.protectsSource || preview.willFallbackToGallery

    /** User confirmed «will replace / save as» (A4). */
    fun confirmSingleSave(context: Context) {
        _uiState.update { it.copy(saveTargetPreview = null) }
        continueSingleSave(context)
    }

    fun dismissSaveTargetPreview() {
        _uiState.update { it.copy(saveTargetPreview = null) }
    }

    /** Free-space check right before the copy; a missing reading never blocks (A3). */
    private fun continueSingleSave(context: Context) {
        val state = _uiState.value
        val outputFile = state.compressedUri?.path?.let(::File)
        if (outputFile == null || !outputFile.exists()) {
            performSingleSave(context)
            return
        }
        val required = DiskSpaceEstimate.saveRequiredBytes(outputFile.length())
        val free = freeBytesForDestination(context, state.customOutputTreeUri)
        if (DiskSpaceEstimate.isInsufficient(free, required)) {
            _uiState.update {
                it.copy(
                    diskSpaceWarning = DiskSpaceWarning(
                        purpose = DiskSpacePurpose.SINGLE_SAVE,
                        requiredBytes = required,
                        freeBytes = free,
                        targetLabel = destinationLabel(state.customOutputTreeUri)
                    )
                )
            }
            return
        }
        performSingleSave(context)
    }

    /** User chose «save anyway» after the capacity warning (A3). */
    fun confirmSingleSaveDespiteLowSpace(context: Context) {
        _uiState.update { it.copy(diskSpaceWarning = null) }
        performSingleSave(context)
    }

    fun dismissDiskSpaceWarning() {
        _uiState.update { it.copy(diskSpaceWarning = null) }
    }

    /** Saves using the configured location: custom SAF folder, or default Photos gallery. */
    private fun performSingleSave(context: Context) {
        val treeUri = _uiState.value.customOutputTreeUri
        if (!treeUri.isNullOrBlank()) {
            saveToCustomTree(context, Uri.parse(treeUri))
        } else {
            saveToGallery(context)
        }
    }

    /** Available bytes on the destination volume, or -1 when it cannot be read. */
    private fun freeBytesForDestination(context: Context, treeUri: String?): Long {
        val directory = destinationDirectory(context, treeUri) ?: return -1L
        return runCatching { StatFs(directory.absolutePath).availableBytes }.getOrDefault(-1L)
    }

    private fun destinationDirectory(context: Context, treeUri: String?): File? {
        if (treeUri.isNullOrBlank()) {
            return Environment.getExternalStorageDirectory()
        }
        return runCatching {
            val documentId = DocumentsContract.getTreeDocumentId(Uri.parse(treeUri))
            val volume = documentId.substringBefore(':', "")
            val path = documentId.substringAfter(':', "")
            if (volume == "primary" && path.isNotBlank()) {
                File(Environment.getExternalStorageDirectory(), path)
            } else {
                null
            }
        }.getOrNull()
    }

    /** Readable label for the configured destination ("Photos (…)" or folder name). */
    internal fun destinationLabel(treeUri: String?): String {
        if (treeUri.isNullOrBlank()) {
            // API 24-28 saves go to the app-specific Movies folder, not the gallery.
            val fallback = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                R.string.output_location_legacy
            } else {
                R.string.output_location_default
            }
            return getApplication<Application>().getString(fallback)
        }
        return _uiState.value.customOutputFolderName?.takeIf { it.isNotBlank() } ?: treeUri
    }

    fun toggleRemoveAudio() {
        _uiState.update { 
            val temp = it.copy(removeAudio = !it.removeAudio, activePreset = QualityPreset.CUSTOM)
            if (temp.removeAudio) {
                 temp
            } else {
                 temp.autoAdjust(temp.targetSizeMb)    
            }
        }
    }

    fun setAudioBitrate(bitrate: Int) {
        _uiState.update {
            val temp = it.copy(
                audioBitrate = bitrate,
                audioBitrateLocked = true,
                activePreset = QualityPreset.CUSTOM
            )
            temp.autoAdjust(temp.targetSizeMb, lockAudioBitrate = true)
        }
    }

    fun setAudioVolume(volume: Float) {
        _uiState.update { it.copy(audioVolume = volume, activePreset = QualityPreset.CUSTOM) }
    }

    fun setResolution(height: Int) {
        _uiState.update {
            val isVertical = it.originalHeight > it.originalWidth
            val rawMappedHeight = if (
                isVertical &&
                it.originalWidth > 0 &&
                it.originalHeight > 0 &&
                height > 0
            ) {
                (height.toLong() * it.originalHeight / it.originalWidth).toInt()
            } else {
                height
            }
            val mappedHeight = if (it.originalHeight > 0) {
                rawMappedHeight.coerceAtMost(it.originalHeight)
            } else {
                rawMappedHeight
            }
            it.copy(
                targetResolutionHeight = mappedHeight,
                targetResolutionLocked = true,
                activePreset = QualityPreset.CUSTOM
            )
        }
    }

    fun setFps(fps: Int) {
        _uiState.update {
            it.copy(targetFps = fps, targetFpsLocked = true, activePreset = QualityPreset.CUSTOM)
        }
    }

    fun acceptSuggestedResolution() {
        _uiState.update { state ->
            val suggestion = state.suggestedForTarget()
            state.copy(
                targetResolutionHeight = suggestion.targetResolutionHeight,
                targetResolutionLocked = true,
                activePreset = QualityPreset.CUSTOM
            )
        }
    }

    fun acceptSuggestedFps() {
        _uiState.update { state ->
            val suggestion = state.suggestedForTarget()
            state.copy(
                targetFps = suggestion.targetFps,
                targetFpsLocked = true,
                activePreset = QualityPreset.CUSTOM
            )
        }
    }

    fun acceptSuggestedAudioBitrate() {
        _uiState.update { state ->
            val suggestion = state.suggestedForTarget()
            state.copy(
                audioBitrate = suggestion.audioBitrate,
                audioBitrateLocked = true,
                activePreset = QualityPreset.CUSTOM
            )
        }
    }

    fun acceptAllSuggestions() {
        _uiState.update { state ->
            val suggestion = state.suggestedForTarget()
            state.copy(
                audioBitrate = suggestion.audioBitrate,
                targetResolutionHeight = suggestion.targetResolutionHeight,
                targetFps = suggestion.targetFps,
                audioBitrateLocked = true,
                targetResolutionLocked = true,
                targetFpsLocked = true,
                activePreset = QualityPreset.CUSTOM
            )
        }
    }

    fun deleteOriginalVideo(
        context: Context,
        onRequiresIntentSender: (IntentSender) -> Unit
    ) {
        val state = _uiState.value
        val uri = state.originalMediaUri
            ?: resolveOriginalMediaStore(context, state.selectedUri ?: return)?.first
            ?: state.selectedUri
            ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isDeletingOriginal = true, deleteOriginalError = null) }
            when (val result = deleteMediaUri(context, uri)) {
                is DeleteMediaResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isOriginalDeleted = true,
                            isDeletingOriginal = false,
                            deleteOriginalError = null
                        )
                    }
                }
                is DeleteMediaResult.RequiresUserConsent -> {
                    withContext(Dispatchers.Main) {
                        _uiState.update { it.copy(isDeletingOriginal = false) }
                        onRequiresIntentSender(result.intentSender)
                    }
                }
                is DeleteMediaResult.Failed -> {
                    _uiState.update {
                        it.copy(
                            isDeletingOriginal = false,
                            deleteOriginalError = result.error
                        )
                    }
                }
            }
        }
    }

    fun onOriginalDeleted() {
        _uiState.update {
            it.copy(
                isOriginalDeleted = true,
                isDeletingOriginal = false,
                deleteOriginalError = null
            )
        }
    }

    fun onDeleteConsentFailed(error: String? = null) {
        _uiState.update {
            it.copy(
                isDeletingOriginal = false,
                deleteOriginalError = error
            )
        }
    }

    fun clearDeleteOriginalError() {
        _uiState.update { it.copy(deleteOriginalError = null) }
    }

    /** 清掉空页上的错误提示（读不到视频轨 / 导出中被新选择打断）。 */
    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    /**
     * 失败页「重试」：回到配置页，保留已选视频与上次的全部参数（B1）。
     *
     * 以前这里直接 `reset()`，把选择、分辨率、预设全清空，用户失败一次要重新
     * 选视频再配一遍。只清这一次导出的产物/错误字段，不动批量队列，也不把
     * 单条模式带进批量（批量有自己的恢复入口 A2）。
     */
    fun retryWithSameSettings() {
        // 保存仍在从 cacheDir 复制成品：这里删掉它会中断写盘并丢掉成品。
        // 与 reset() 的守卫一致，等保存结束再让用户重试。
        if (_uiState.value.isSaving) {
            // 拒绝而不是失败：不能把提示写进 error（会把结果页顶成失败页），
            // 也不能静默返回让「重试」看起来没反应。
            Toast.makeText(
                getApplication<Application>(),
                getApplication<Application>().getString(R.string.error_busy_saving),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        deleteCurrentTempOutput()
        _uiState.update {
            it.copy(
                error = null,
                errorLog = null,
                isCompressing = false,
                progress = 0f,
                compressedUri = null,
                compressedSize = 0L,
                currentOutputSize = 0L,
                saveSuccess = false,
                saveError = null,
                saveFallbackReason = null,
                savedAsName = null,
                unsavedOutputPath = null,
                outputOverwroteSource = false,
                isSaving = false,
                savedOutputUri = null,
                savedOutputLocationUri = null,
                warnings = emptyList()
            )
        }
    }
    
    fun cancelCompression() {
        // Invalidate the in-flight export so a setup coroutine that is still
        // probing or planning cannot start a Transformer afterwards.
        exportToken++
        exportSetupJob?.cancel()
        exportSetupJob = null
        activeTransformer?.cancel()
        activeTransformer = null
        compressionJob?.cancel()
        pendingCompletion?.complete(false)
        pendingCompletion = null
        _uiState.update { it.copy(isCompressing = false, progress = 0f) }
        if (!_uiState.value.batchActive) stopSingleExportProtection()
    }

    /**
     * 本次导出的回调是否仍然有效。
     *
     * 取消导出时 `exportToken` 会自增，`done` 也会被完成；此后 Media3 仍可能
     * 送来完成/失败回调（`Transformer.cancel()` 触发的 `onError` 尤其常见）。
     * 这些迟到回调绝不能写回共享 UI 状态：否则用户点了取消会被路由到「压缩失败」
     * 页，批量里还会在下一条正在编码时把 `isCompressing` 置 false、打断进度轮询。
     */
    internal fun isCurrentExport(token: Int, done: CompletableDeferred<Boolean>): Boolean =
        token == exportToken && !done.isCompleted

    /** Releases the wake lock / FGS only when no batch owns them. */
    private fun stopSingleExportProtection() {
        if (_uiState.value.batchActive) return
        releaseBatchWakeLock()
        CompressionForegroundService.stop(getApplication())
    }

    /** Resolves the encoder tuning for the current device and export plan. */
    private fun resolveTuning(
        state: CompressorUiState = _uiState.value,
        plan: CompressionPlan? = null
    ): EncoderTuning {
        val profile = state.deviceProfile ?: DeviceProfile()
        val fps = when {
            plan != null && plan.outputFps > 0 -> plan.outputFps
            state.targetFps > 0 -> state.targetFps
            state.originalFps > 0f -> state.originalFps.toInt()
            else -> 30
        }
        return PerformanceTuning.resolve(profile, state.performanceMode, fps)
    }

    private fun CompressorUiState.computeBatchProgress(currentProgress: Float = 0f): Float {
        if (batchItems.isEmpty()) return 0f
        val finished = batchItems.count { it.status.isFinished }
        val running = if (batchItems.any { it.status.isRunning }) currentProgress.coerceIn(0f, 1f) else 0f
        return ((finished + running) / batchItems.size.toFloat()).coerceIn(0f, 1f)
    }
    
    private fun clearCache() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val context = getApplication<Application>()
                val outputDir = File(context.cacheDir, "compressed_videos")
                if (outputDir.exists()) {
                    outputDir.listFiles()?.forEach {
                        try { it.delete() } catch(e: Exception) {}
                    }
                }
            } catch(e: Exception) {
                 e.printStackTrace()
            }
        }
    }

    fun reset() {
        // A save (auto-save included) may still be copying the finished file out
        // of cacheDir; clearing the cache here would delete its source mid-copy.
        if (_uiState.value.isSaving) return
        clearCache()

        val defaultCodec = if (_uiState.value.supportedCodecs.contains(MimeTypes.VIDEO_H265)) {
            MimeTypes.VIDEO_H265
        } else {
            MimeTypes.VIDEO_H264
        }
        val useH265 = defaultCodec == MimeTypes.VIDEO_H265
        
        _uiState.update {
            it.copy(
                selectedUri = null,
                originalMediaUri = null,
                originalSize = 0L,
                originalWidth = 0,
                originalHeight = 0,
                originalBitrate = 0,
                originalAudioBitrate = 0,
                originalFps = 30f,
                originalVideoMime = null,
                durationMs = 0L,
                originalName = null,
                isCompressing = false,
                progress = 0f,
                compressedUri = null,
                compressedSize = 0L,
                currentOutputSize = 0L,
                error = null,
                errorLog = null,
                saveSuccess = false,
                saveFallbackReason = null,
                savedAsName = null,
                unsavedOutputPath = null,
                outputOverwroteSource = false,
                isSaving = false,
                isOriginalDeleted = false,
                isDeletingOriginal = false,
                deleteOriginalError = null,
                activePreset = QualityPreset.CUSTOM,
                targetSizeMb = 10f,
                videoCodec = defaultCodec,
                useH265 = useH265,
                targetResolutionHeight = 0,
                targetFps = 0,
                audioBitrateLocked = false,
                targetResolutionLocked = false,
                targetFpsLocked = false,
                removeAudio = false,
                audioBitrate = 128_000,
                audioVolume = 1.0f,
                warnings = emptyList(),
                hasShared = false,
                saveTargetPreview = null,
                saveRequestedName = null,
                diskSpaceWarning = null,
                savedOutputUri = null,
                savedOutputLocationUri = null,
                sourceLocationLabel = null
            )
        }
    }

    // ------------------------------------------------------------ batch engine

    /** Builds the queue from a multi-select picker result (no compression yet). */
    /**
     * 准备批量队列。
     *
     * [append] = true 时把新选择追加到已有队列（「继续添加视频」按钮的语义），
     * 默认 false 是替换（新的一次分享/多选）。
     */
    fun prepareBatch(context: Context, uris: List<Uri>, append: Boolean = false) {
        if (uris.isEmpty()) return
        // A new multi-share must not replace the queue while the old runner is
        // still alive: runBatch reads the shared UI state, so replacing the list
        // would make the old loop encode/save into the new queue. Reject with a
        // visible message instead; the user can cancel the current batch first.
        if (_uiState.value.batchActive || batchJob?.isActive == true) {
            _uiState.update {
                it.copy(error = getApplication<Application>().getString(R.string.error_busy_batch))
            }
            return
        }
        // A share intent can arrive while a single export is still running; the
        // encoder must not be shared between the two pipelines.
        if (_uiState.value.isSaving) {
            // 同 updateSelectedUri：保存中拒绝新队列只是「拒绝」，不能占用 error
            // 把结果页顶成失败页。批量入口同理，用 Toast 提示即可。
            Toast.makeText(
                context,
                getApplication<Application>().getString(R.string.error_busy_saving),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (_uiState.value.isCompressing) {
            cancelCompression()
            _uiState.update {
                it.copy(error = getApplication<Application>().getString(R.string.error_busy_switch_video))
            }
            return
        }
        val preparationGeneration = ++batchGeneration
        viewModelScope.launch(Dispatchers.IO) {
            val picked = uris.distinct()
                .onEach { invalidateProbe(it) }
                .map { uri ->
                    BatchItem(
                        uri = uri,
                        displayName = queryFileName(context, uri) ?: "video",
                        originalSize = queryFileSize(context, uri)
                    )
                }
            val items = if (append) {
                // 追加：保留原队列顺序，按 uri 去重。队列不限条数，这里不截断。
                (_uiState.value.batchItems + picked).distinctBy { it.uri }
            } else {
                picked
            }
            withContext(Dispatchers.Main) {
                if (preparationGeneration != batchGeneration || _uiState.value.batchActive) return@withContext
                _uiState.update {
                    it.copy(
                        batchItems = items,
                        batchActive = false,
                        batchIndex = -1,
                        batchSummary = null,
                        batchOverallProgress = 0f,
                        // The batch screen replaces the single-item flow, so drop any
                        // stale result from a previous compression.
                        selectedUri = null,
                        compressedUri = null,
                        compressedSize = 0L,
                        currentOutputSize = 0L,
                        isCompressing = false,
                        progress = 0f,
                        saveSuccess = false,
                        saveFallbackReason = null,
                        savedAsName = null,
                        unsavedOutputPath = null,
                        outputOverwroteSource = false,
                        saveError = null,
                        isSaving = false,
                        error = null,
                        errorLog = null,
                        saveTargetPreview = null,
                        saveRequestedName = null,
                        diskSpaceWarning = null,
                        savedOutputUri = null,
                        savedOutputLocationUri = null,
                        sourceLocationLabel = null
                    )
                }
                // 队列一建好就落盘：进程在点「开始」前被杀也能恢复（A2）。
                persistBatchQueue()
            }
        }
    }

    /** Drops a queued item. Only allowed while the batch is idle. */
    fun removeBatchItem(index: Int) {
        if (_uiState.value.batchActive) return
        _uiState.update { state ->
            if (index !in state.batchItems.indices) return@update state
            val items = state.batchItems.toMutableList()
            items.removeAt(index)
            state.copy(batchItems = items)
        }
        // 队列内容变了，断点快照必须跟着变（A2）；否则恢复时会多出已删除的条目。
        persistBatchQueue()
    }

    /**
     * Starts the queue after the save-space pre-flight (A3).
     *
     * Target size is an estimate, so only a *clear* shortage blocks; the dialog
     * offers «change folder» / «start anyway». A missing free-space reading never
     * blocks anything.
     */
    fun startBatchCompression(context: Context) {
        if (batchJob?.isActive == true) return
        if (_uiState.value.isCompressing) cancelCompression()
        val state = _uiState.value
        if (state.batchActive || state.batchItems.isEmpty()) return
        if (state.batchItems.all { it.status == BatchItemStatus.DONE }) return
        val pendingCount = state.batchItems.count { it.status != BatchItemStatus.DONE }
        val required = DiskSpaceEstimate.batchRequiredBytes(pendingCount, state.targetSizeMb)
        val free = freeBytesForDestination(context, state.customOutputTreeUri)
        if (DiskSpaceEstimate.isInsufficient(free, required)) {
            _uiState.update {
                it.copy(
                    diskSpaceWarning = DiskSpaceWarning(
                        purpose = DiskSpacePurpose.BATCH_START,
                        requiredBytes = required,
                        freeBytes = free,
                        targetLabel = destinationLabel(state.customOutputTreeUri)
                    )
                )
            }
            return
        }
        startBatchCompressionNow(context)
    }

    /** Continues a batch start the capacity pre-check flagged (A3). */
    fun confirmBatchStartDespiteLowSpace(context: Context) {
        _uiState.update { it.copy(diskSpaceWarning = null) }
        startBatchCompressionNow(context)
    }

    private fun startBatchCompressionNow(context: Context) {
        if (batchJob?.isActive == true) return
        if (_uiState.value.isCompressing) cancelCompression()
        val state = _uiState.value
        if (state.batchActive || state.batchItems.isEmpty()) return
        if (state.batchItems.all { it.status == BatchItemStatus.DONE }) return

        batchCancelled = false
        batchOutputNames.clear()
        // Reserve both the requested and the actually-written name of finished
        // items: a restored queue may otherwise generate a name equal to an output
        // that was already saved in the interrupted run and replace it (1.10.1).
        state.batchItems
            .filter { it.status == BatchItemStatus.DONE }
            .flatMap { listOfNotNull(it.outputName, it.savedName) }
            .forEach { batchOutputNames.add(it.lowercase(Locale.US)) }
        val generation = ++batchGeneration
        val tuning = resolveTuning(state)
        _uiState.update {
            it.copy(
                batchActive = true,
                batchSummary = null,
                batchIndex = 0,
                batchOverallProgress = 0f,
                batchItems = it.batchItems.map { item ->
                    if (item.status == BatchItemStatus.DONE) item
                    else item.copy(status = BatchItemStatus.PENDING, error = null, resultSize = 0L)
                },
                error = null,
                errorLog = null
            )
        }
        acquireBatchWakeLock(tuning)
        if (tuning.useForegroundService) {
            CompressionForegroundService.start(getApplication(), state.batchItems.size)
        }
        persistBatchQueue()
        batchJob = viewModelScope.launch { runBatch(context, generation) }
    }

    /** Sequential queue runner: one hardware encoder session at a time. */
    private suspend fun runBatch(activityContext: Context, generation: Int) {
        // Never keep the Activity alive for a multi-hour queue.
        val context = getApplication<Application>()
        val tuning = resolveTuning()
        // Snapshot the queue. The old runner must never read a queue that a later
        // share replaced; generation checks below also stop it from writing back.
        val queue = _uiState.value.batchItems
        val total = queue.size
        var cancelled = false

        for (index in 0 until total) {
            if (generation != batchGeneration) return
            if (batchCancelled) {
                cancelled = true
                break
            }
            val item = queue.getOrNull(index) ?: break
            if (item.status == BatchItemStatus.DONE || item.status == BatchItemStatus.CANCELLED) continue

            _uiState.update { it.copy(batchIndex = index) }
            // 队列不设条数上限后，单次唤醒锁的时长（6 小时）可能在队列跑完前到期。
            // 每条开始时续期一次：release + acquire 很便宜，且能保证长队列期间
            // CPU 不会被系统挂起。acquireBatchWakeLock 内部先 release 再 acquire，
            // 所以重复调用不会叠加持有。
            acquireBatchWakeLock(tuning)
            updateBatchItem(index, generation) {
                it.copy(status = BatchItemStatus.PREPARING, error = null, resultSize = 0L)
            }
            // 每条开始时把队列（含上一条的最终状态）落盘；进程死亡后从这里恢复（A2）。
            persistBatchQueue()
            CompressionForegroundService.update(
                context = context,
                title = item.displayName,
                done = index,
                total = total
            )

            try {
                // loadSelection 失败（读不到视频轨）时必须把这条标 FAILED 并 continue：
                // 旧实现不看返回值继续 startCompression，而 startCompression 用的是
                // 上一条的 selectedUri → 用上一条视频再压一遍、这条标 DONE、相册多一份重复成品。
                if (!loadSelection(context, item.uri)) {
                    val message = _uiState.value.error
                        ?: context.getString(R.string.error_video_track_unreadable)
                    updateBatchItem(index, generation) {
                        it.copy(status = BatchItemStatus.FAILED, error = message)
                    }
                    continue
                }
                val loaded = _uiState.value
                updateBatchItem(index, generation) {
                    it.copy(
                        displayName = loaded.originalName ?: it.displayName,
                        originalSize = if (loaded.originalSize > 0L) loaded.originalSize else it.originalSize,
                        status = BatchItemStatus.COMPRESSING
                    )
                }

                // Warm the next item while this one is encoding.
                if (tuning.prefetchNextItem) prefetchBatchItem(context, index + 1)

                val done = CompletableDeferred<Boolean>()
                startCompression(context, completion = done)
                val outcome = withTimeoutOrNull(BatchLimits.ITEM_TIMEOUT_MS) { done.await() }

                if (outcome != true) {
                    // A timed-out export keeps the encoder busy; cancel it before moving on.
                    if (outcome == null) cancelCompression()
                    val message = _uiState.value.error
                        ?: context.getString(R.string.batch_error_unknown)
                    val failedOutput = _uiState.value.compressedUri?.path?.let(::File)
                    val failedState = _uiState.value
                    val failedOutputName = compressedOutputFileName(failedState)
                    val recoverablePath = failedOutput
                        ?.takeIf { it.exists() }
                        ?.let { withContext(Dispatchers.IO) { preserveUnsavedOutput(it, failedOutputName) } }
                        ?.absolutePath
                    registerUnsavedOutput(
                        preserved = recoverablePath?.let(::File),
                        displayName = failedOutputName,
                        sourceName = failedState.originalName,
                        sourceUri = failedState.selectedUri,
                        sourceOriginalUri = failedState.originalMediaUri,
                        originalBytes = failedState.originalSize,
                        lastError = message
                    )
                    updateBatchItem(index, generation) {
                        it.copy(
                            status = BatchItemStatus.FAILED,
                            error = message,
                            warnings = failedState.warnings,
                            pendingOutputPath = recoverablePath,
                            outputName = failedOutputName.takeIf { recoverablePath != null },
                            sourceName = failedState.originalName,
                            sourceUriString = failedState.selectedUri?.toString(),
                            sourceOriginalUriString = failedState.originalMediaUri?.toString()
                        )
                    }
                    continue
                }

                val resultSize = _uiState.value.compressedSize
                val tempPath = _uiState.value.compressedUri?.path
                val sourceName = _uiState.value.originalName
                val outputName = nextBatchOutputName(compressedOutputFileName(_uiState.value))
                // Park the finished encode in files/unsaved_batch/ *before* the
                // cancellable copy. A process death during saving then leaves a
                // recoverable file instead of one that init/clearCache deletes.
                val parkedOutput = tempPath?.let { path ->
                    withContext(Dispatchers.IO) { preserveUnsavedOutput(File(path), outputName) }
                }
                val savePath = parkedOutput?.absolutePath ?: tempPath
                val itemWarnings = _uiState.value.warnings
                updateBatchItem(index, generation) {
                    it.copy(
                        status = BatchItemStatus.SAVING,
                        resultSize = resultSize,
                        outputName = outputName,
                        sourceName = sourceName,
                        warnings = itemWarnings,
                        // Registered before the copy so a cancel during saving still
                        // leaves a recoverable reference.
                        pendingOutputPath = savePath
                    )
                }
                val selectedUri = _uiState.value.selectedUri
                val originalMediaUri = _uiState.value.originalMediaUri
                val sourceOriginalSize = _uiState.value.originalSize
                // 照片选择器 URI 解析不出源目录，MediaSaver 会保守地永久改用唯一名；
                // 优先传解析出的真实 MediaStore 行，才能正确判断「同名目标是否就是源」
                // 并恢复按原名替换旧成品（N2）。
                val saveSourceUri = originalMediaUri ?: selectedUri
                val outputFile = savePath?.let(::File)
                // Every *other* queued video is a potential input in the destination
                // folder; replacing one would destroy data. The current item's own
                // source name is deliberately excluded: MediaSaver protects it via
                // the source-name check, and including it made batches never replace
                // their own previous output while single saves did.
                val protectedSourceNames = _uiState.value.batchItems
                    .filterIndexed { idx, _ -> idx != index }
                    .flatMap { listOf(it.displayName, it.sourceName) }
                    .filterNotNull()
                    .map { it.trim().lowercase(Locale.US) }
                    .filter { it.isNotEmpty() }
                    .toSet()
                val saveResult = if (outputFile == null) {
                    MediaSaver.SaveResult(getApplication<Application>().getString(R.string.error_file_lost))
                } else {
                    persistBatchOutput(context, outputFile, outputName, sourceName, saveSourceUri, protectedSourceNames)
                }
                saveResult.savedName?.let { batchOutputNames.add(it.lowercase(Locale.US)) }
                val saveError = saveResult.error
                val recoverablePath = when {
                    saveError == null -> null
                    parkedOutput != null -> parkedOutput.absolutePath
                    tempPath != null -> withContext(Dispatchers.IO) {
                        preserveUnsavedOutput(File(tempPath), outputName)?.absolutePath ?: tempPath
                    }
                    else -> null
                }
                if (saveError != null) {
                    registerUnsavedOutput(
                        preserved = recoverablePath?.let(::File)?.takeIf { it.isFile },
                        displayName = outputName,
                        sourceName = sourceName,
                        sourceUri = selectedUri,
                        sourceOriginalUri = originalMediaUri,
                        originalBytes = sourceOriginalSize,
                        lastError = describeSaveError(saveResult)
                    )
                }
                updateBatchItem(index, generation) {
                    it.copy(
                        status = if (saveError == null) BatchItemStatus.DONE else BatchItemStatus.FAILED,
                        error = describeSaveError(saveResult),
                        saveFallbackReason = if (saveError == null) saveResult.fallbackReason else null,
                        savedName = if (saveError == null) saveResult.savedName else null,
                        savedUri = if (saveError == null) saveResult.savedUri?.toString() else null,
                        savedLocationUri = if (saveError == null) saveResult.locationUri?.toString() else null,
                        savedLocationLabel = if (saveError == null) saveResult.locationLabel else null,
                        resultSize = resultSize,
                        warnings = itemWarnings,
                        pendingOutputPath = recoverablePath,
                        outputName = outputName,
                        sourceName = sourceName,
                        sourceUriString = selectedUri?.toString(),
                        sourceOriginalUriString = originalMediaUri?.toString()
                    )
                }
                // 只有真正落盘成功才累计节省；同名替换只计与被删旧成品的差值（L3）。
                if (saveError == null) {
                    recordSavedBytes(
                        originalBytes = sourceOriginalSize,
                        resultBytes = resultSize,
                        replacedBytes = saveResult.replacedBytes
                    )
                    // The saved copy is authoritative; drop the parked duplicate.
                    parkedOutput?.let { runCatching { it.delete() } }
                }
                recordExportHistory(
                    result = saveResult,
                    requestedName = outputName,
                    sizeBytes = resultSize,
                    originalBytes = sourceOriginalSize,
                    sourceName = sourceName
                )
                persistBatchQueue()
                // Only drop the temp file when it is safely persisted; failed output
                // is moved out of cache so init/clearCache cannot delete it.
                if (saveError == null) deleteCurrentTempOutput()
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                updateBatchItem(index, generation) {
                    it.copy(
                        status = BatchItemStatus.FAILED,
                        error = e.message ?: context.getString(R.string.batch_error_unknown)
                    )
                }
            } finally {
                if (generation == batchGeneration && !batchCancelled) {
                    _uiState.update {
                        val updated = it.copy(isCompressing = false, progress = 0f)
                        updated.copy(batchOverallProgress = updated.computeBatchProgress())
                    }
                    CompressionForegroundService.update(
                        context = context,
                        title = item.displayName,
                        done = index + 1,
                        total = total
                    )
                }
            }
        }

        if (cancelled) {
            _uiState.update { state ->
                state.copy(
                    batchItems = state.batchItems.map {
                        if (it.status.isFinished) it else it.copy(status = BatchItemStatus.CANCELLED)
                    }
                )
            }
        }
        finishBatch(cancelled)
    }

    private fun prefetchBatchItem(context: Context, index: Int) {
        val item = _uiState.value.batchItems.getOrNull(index) ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { probeTracksCached(context, item.uri) }
        }
    }

    fun cancelBatch() {
        batchCancelled = true
        batchGeneration++
        cancelCompression()
        batchJob?.cancel()
        _uiState.update { state ->
            state.copy(
                batchItems = state.batchItems.map {
                    if (it.status.isFinished) it else it.copy(status = BatchItemStatus.CANCELLED)
                },
                batchActive = false,
                batchIndex = -1,
                isCompressing = false,
                progress = 0f
            )
        }
        finishBatch(cancelled = true)
    }

    /** Leaves the batch screens and clears the queue. */
    fun clearBatch() {
        val state = _uiState.value
        if (state.batchActive || state.batchItems.any { it.status == BatchItemStatus.SAVING }) return
        val pending = state.batchItems.mapNotNull { item ->
            item.pendingOutputPath?.let { path -> item to path }
        }
        if (pending.isNotEmpty()) {
            // Preserve the unsaved outputs. Do not clear the shared cache here:
            // another failed single export may also still be awaiting a retry.
            preserveUnsavedBatchOutputs(pending)
        }
        _uiState.update {
            it.copy(
                batchItems = emptyList(),
                batchActive = false,
                batchIndex = -1,
                batchSummary = null,
                batchOverallProgress = 0f,
                batchDestinationLabel = null,
                selectedUri = null,
                originalMediaUri = null,
                originalName = null,
                originalSize = 0L,
                originalWidth = 0,
                originalHeight = 0,
                originalBitrate = 0,
                originalAudioBitrate = 0,
                originalFps = 30f,
                originalVideoMime = null,
                durationMs = 0L,
                compressedUri = null,
                compressedSize = 0L,
                currentOutputSize = 0L,
                sourceLocationLabel = null
            )
        }
        // 队列被用户明确清空：删除断点快照，下次启动不再提示恢复（A2）。
        persistBatchQueue()
    }

    /**
     * Move unsaved batch outputs out of `cacheDir` before the queue is cleared.
     *
     * They cannot be re-opened from the UI yet, but they are no longer deleted by
     * the next app start, so a stuck save can still be recovered manually (or by
     * a future retry screen) instead of losing the encode.
     */
    private fun preserveUnsavedBatchOutputs(items: List<Pair<BatchItem, String>>) {
        items.forEach { (item, path) ->
            val preserved = preserveUnsavedOutput(File(path), item.outputName)
            registerUnsavedOutput(
                preserved = preserved,
                displayName = item.outputName ?: preserved?.name,
                sourceName = item.sourceName ?: item.displayName,
                sourceUri = item.sourceUriString?.let(Uri::parse) ?: item.uri,
                sourceOriginalUri = item.sourceOriginalUriString?.let(Uri::parse),
                originalBytes = item.originalSize,
                lastError = item.error
            )
        }
    }

    /** Moves/copies one unsaved export to durable app-private files for retry or recovery. */
    private fun preserveUnsavedOutput(source: File, preferredName: String?): File? =
        UnsavedOutputs.preserve(
            source,
            UnsavedOutputs.directory(getApplication<Application>().filesDir),
            preferredName
        )

    /**
     * Adds one finished export to the «unsaved» index (A1).
     *
     * The file itself is parked in `files/unsaved_batch/`; this only records the
     * metadata needed to retry the save later. Both the index and the list are
     * updated off the main thread, and a missing file later gets reconciled away.
     */
    private fun registerUnsavedOutput(
        preserved: File?,
        displayName: String?,
        sourceName: String?,
        sourceUri: Uri?,
        sourceOriginalUri: Uri?,
        originalBytes: Long,
        lastError: String?
    ) {
        if (preserved == null || !preserved.isFile) return
        val record = UnsavedOutputRecord(
            id = UUID.randomUUID().toString(),
            filePath = preserved.absolutePath,
            displayName = displayName?.takeIf { it.isNotBlank() } ?: preserved.name,
            sourceName = sourceName,
            sourceUriString = sourceUri?.toString(),
            sourceOriginalUriString = sourceOriginalUri?.toString(),
            treeUriString = _uiState.value.customOutputTreeUri,
            sizeBytes = preserved.length(),
            originalBytes = originalBytes.coerceAtLeast(0L),
            createdAt = System.currentTimeMillis(),
            lastError = lastError
        )
        viewModelScope.launch(Dispatchers.IO) {
            val dir = getApplication<Application>().filesDir
            val current = runCatching { UnsavedOutputStore.read(dir) }
                .getOrDefault(_uiState.value.unsavedOutputs)
            val updated = UnsavedOutputStore.upsert(current, record)
            runCatching { UnsavedOutputStore.write(dir, updated) }
            _uiState.update { it.copy(unsavedOutputs = updated) }
        }
    }

    /**
     * Removes one recovered-export record once its file has been saved for real.
     *
     * The parked file itself is left in place: `compressedUri` may still point at
     * it for share/play fallback, and the normal 7-day / 2 GB cleanup removes it.
     */
    private fun forgetUnsavedOutput(filePath: String?) {
        if (filePath.isNullOrBlank()) return
        val current = _uiState.value.unsavedOutputs
        val record = current.firstOrNull { it.filePath == filePath } ?: return
        val updated = UnsavedOutputStore.remove(current, record.id)
        _uiState.update { it.copy(unsavedOutputs = updated) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                UnsavedOutputStore.write(getApplication<Application>().filesDir, updated)
            }
        }
    }

    /** Appends one save attempt (success or failure) to the export history (A5). */
    private fun recordExportHistory(
        result: MediaSaver.SaveResult,
        requestedName: String?,
        sizeBytes: Long,
        originalBytes: Long,
        sourceName: String?
    ) {
        val entry = ExportHistoryEntry(
            id = UUID.randomUUID().toString(),
            savedAt = System.currentTimeMillis(),
            fileName = result.savedName?.takeIf { it.isNotBlank() } ?: requestedName,
            locationLabel = result.locationLabel
                ?: destinationLabel(_uiState.value.customOutputTreeUri),
            sizeBytes = sizeBytes.coerceAtLeast(0L),
            originalBytes = originalBytes.coerceAtLeast(0L),
            status = if (result.isSuccess) ExportHistoryStore.STATUS_SAVED else ExportHistoryStore.STATUS_FAILED,
            uriString = result.savedUri?.toString(),
            locationUriString = result.locationUri?.toString(),
            sourceName = sourceName,
            error = describeSaveError(result)
        )
        viewModelScope.launch(Dispatchers.IO) {
            val dir = exportHistoryFile()
            val current = runCatching { ExportHistoryStore.read(dir) }
                .getOrDefault(_uiState.value.exportHistory)
            val updated = ExportHistoryStore.prepend(current, entry)
            runCatching { ExportHistoryStore.write(dir, updated) }
            _uiState.update { it.copy(exportHistory = updated) }
        }
    }

    // ---------------------------------------------------------- recovery (A1)

    /** Deletes one recovered export and its index record (A1). */
    fun deleteUnsavedOutput(id: String) {
        val record = _uiState.value.unsavedOutputs.firstOrNull { it.id == id } ?: return
        val updated = UnsavedOutputStore.remove(_uiState.value.unsavedOutputs, id)
        _uiState.update {
            it.copy(
                unsavedOutputs = updated,
                recordsMessage = getApplication<Application>().getString(R.string.records_unsaved_deleted)
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { File(record.filePath).delete() }
            val dir = getApplication<Application>().filesDir
            runCatching { UnsavedOutputStore.write(dir, updated) }
        }
    }

    /**
     * Retries saving a recovered export with its original name/source (A1).
     *
     * Uses the metadata captured at failure time, so a retry cannot save under
     * another video's name; on success the recovered copy is removed and the save
     * is counted/historised exactly like a normal save (L3/A5).
     */
    fun retryUnsavedOutput(context: Context, id: String) {
        val record = _uiState.value.unsavedOutputs.firstOrNull { it.id == id } ?: return
        val file = File(record.filePath)
        if (!file.isFile) {
            _uiState.update {
                it.copy(
                    unsavedOutputs = UnsavedOutputStore.remove(it.unsavedOutputs, id),
                    recordsMessage = getApplication<Application>().getString(R.string.records_unsaved_missing)
                )
            }
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    val dir = getApplication<Application>().filesDir
                    UnsavedOutputStore.write(dir, _uiState.value.unsavedOutputs)
                }
            }
            return
        }
        val treeUri = record.treeUriString ?: _uiState.value.customOutputTreeUri
        // A save of a multi-gigabyte file takes seconds; a second tap must not
        // start a second copy of the same record.
        if (!retryingUnsavedIds.add(id)) return
        viewModelScope.launch(Dispatchers.IO) {
          try {
            val sourceUri = record.sourceOriginalUriString?.let(Uri::parse)
                ?: record.sourceUriString?.let(Uri::parse)
            val result = persistOutput(
                context,
                file,
                record.displayName,
                record.sourceName,
                sourceUri,
                treeUri = treeUri
            )
            if (result.isSuccess) {
                runCatching { file.delete() }
                recordSavedBytes(record.originalBytes, record.sizeBytes, result.replacedBytes)
            }
            recordExportHistory(
                result = result,
                requestedName = record.displayName,
                sizeBytes = if (result.isSuccess) record.sizeBytes else file.length(),
                originalBytes = record.originalBytes,
                sourceName = record.sourceName
            )
            val dir = getApplication<Application>().filesDir
            val current = _uiState.value.unsavedOutputs
            val updated = if (result.isSuccess) {
                UnsavedOutputStore.remove(current, id)
            } else {
                UnsavedOutputStore.upsert(
                    current,
                    record.copy(lastError = describeSaveError(result), sizeBytes = file.length())
                )
            }
            runCatching { UnsavedOutputStore.write(dir, updated) }
            _uiState.update {
                it.copy(
                    unsavedOutputs = updated,
                    recordsMessage = if (result.isSuccess) {
                        getApplication<Application>().getString(
                            R.string.records_unsaved_retry_success,
                            result.locationLabel ?: destinationLabel(treeUri)
                        )
                    } else {
                        getApplication<Application>().getString(
                            R.string.records_unsaved_retry_failed,
                            describeSaveError(result) ?: getApplication<Application>()
                                .getString(R.string.error_unknown)
                        )
                    }
                )
            }
          } finally {
            retryingUnsavedIds.remove(id)
          }
        }
    }

    fun clearRecordsMessage() {
        _uiState.update { it.copy(recordsMessage = null) }
    }

    /** Removes one row from the export history (the file itself is untouched). */
    fun removeExportHistoryEntry(id: String) {
        val updated = ExportHistoryStore.remove(_uiState.value.exportHistory, id)
        _uiState.update { it.copy(exportHistory = updated) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { ExportHistoryStore.write(exportHistoryFile(), updated) }
        }
    }

    fun clearExportHistory() {
        _uiState.update { it.copy(exportHistory = emptyList()) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { ExportHistoryStore.write(exportHistoryFile(), emptyList()) }
        }
    }

    private fun finishBatch(cancelled: Boolean) {
        val state = _uiState.value
        if (!state.batchActive && state.batchSummary != null) return

        releaseBatchWakeLock()
        CompressionForegroundService.stop(getApplication())

        val items = state.batchItems
        val completed = items.filter { it.status == BatchItemStatus.DONE }
        val summary = BatchSummary(
            total = items.size,
            succeeded = completed.size,
            failed = items.count { it.status == BatchItemStatus.FAILED },
            cancelled = cancelled,
            originalBytes = completed.sumOf { it.originalSize },
            resultBytes = completed.sumOf { it.resultSize }
        )
        _uiState.update {
            it.copy(
                batchActive = false,
                batchIndex = -1,
                batchSummary = summary,
                batchOverallProgress = it.computeBatchProgress(),
                isCompressing = false,
                progress = 0f,
                // Batch leaves a "last loaded item" in the single-item fields;
                // clearing them prevents Done from opening that item's config page.
                selectedUri = null,
                originalMediaUri = null,
                originalName = null,
                originalSize = 0L,
                originalWidth = 0,
                originalHeight = 0,
                originalBitrate = 0,
                originalAudioBitrate = 0,
                originalFps = 30f,
                originalVideoMime = null,
                durationMs = 0L,
                compressedUri = null,
                compressedSize = 0L,
                currentOutputSize = 0L,
                error = null,
                // 批量结束不再保留「中断恢复」快照：队列已经跑完/被取消（A2）。
                sourceLocationLabel = null
            )
        }
        persistBatchQueue()
    }

    private fun updateBatchItem(
        index: Int,
        generation: Int,
        transform: (BatchItem) -> BatchItem
    ) {
        _uiState.update { state ->
            // Check ownership inside the atomic StateFlow update so a stale runner
            // cannot mutate a later queue after cancellation or replacement.
            if (generation != batchGeneration || index !in state.batchItems.indices) return@update state
            val items = state.batchItems.toMutableList()
            items[index] = transform(items[index])
            val updated = state.copy(batchItems = items)
            updated.copy(batchOverallProgress = updated.computeBatchProgress(state.progress))
        }
    }

    /**
     * Returns a name that is unique within the current batch.
     *
     * Overwriting an old file with the same name is intentional, but two videos
     * in one batch can resolve to the same template name (different folders,
     * both named `VID_0001.mp4`). Without this reservation the second save would
     * delete the first result and the summary would still claim two successes.
     */
    private fun nextBatchOutputName(preferred: String): String {
        var candidate = preferred
        var counter = 2
        while (!batchOutputNames.add(candidate.lowercase(Locale.US))) {
            val stem = preferred.substringBeforeLast('.', preferred)
            val ext = if (preferred.contains('.')) ".${preferred.substringAfterLast('.')}" else ""
            candidate = "${stem}_$counter$ext"
            counter++
        }
        return candidate
    }

    private fun deleteCurrentTempOutput() {
        val uri = _uiState.value.compressedUri ?: return
        runCatching {
            val file = File(uri.path ?: return@runCatching)
            if (file.exists()) file.delete()
        }
        _uiState.update { it.copy(compressedUri = null) }
    }

    private fun acquireBatchWakeLock(tuning: EncoderTuning) {
        if (!tuning.holdWakeLock) return
        releaseBatchWakeLock()
        try {
            val powerManager = getApplication<Application>()
                .getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "Compressor:batchCompression"
            )
            lock.setReferenceCounted(false)
            lock.acquire(BatchLimits.WAKE_LOCK_TIMEOUT_MS)
            batchWakeLock = lock
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun releaseBatchWakeLock() {
        try {
            batchWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        batchWakeLock = null
    }

    fun setPerformanceMode(mode: PerformanceMode) {
        prefs.edit { putString(PREF_PERFORMANCE_MODE, mode.name) }
        _uiState.update { it.copy(performanceMode = mode) }
    }

    override fun onCleared() {
        // 任务被划掉时 viewModelScope 只会停进度轮询；Transformer 仍在编码并写 cacheDir，
        // 既无通知也无 UI，还会与新会话抢编码器。这里显式取消。
        runCatching { activeTransformer?.cancel() }
        releaseBatchWakeLock()
        CompressionForegroundService.stop(getApplication())
        super.onCleared()
    }

    fun startCompression(
        context: Context,
        forcedOutputMimeType: String? = null,
        additionalWarnings: List<String> = emptyList(),
        allowHevcMuxerFallback: Boolean = true,
        completion: CompletableDeferred<Boolean>? = null,
        /**
         * Compatibility retry: no effects, no encoder hints, no frame-rate change and
         * audio passthrough. Used when the normal pipeline hits a runtime error.
         */
        safeMode: Boolean = false,
        allowSafeModeRetry: Boolean = true,
        /**
         * 已经因为「成品丢音频」重试过一次。防止音轨确实无法编码时无限重试。
         */
        allowAudioRetry: Boolean = false,
        /**
         * 音频编码器拒绝当前配置（多声道/极端码率等）时的兜底：不跑音量处理，
         * 直接复制源音轨，避免本来能出片的导出只得到错误页。
         */
        forceAudioPassthrough: Boolean = false,
        /**
         * 同一次逻辑导出（含自动重试）共用同一个 token；0 表示新开一次导出。
         */
        operationToken: Int = 0
    ): Job = viewModelScope.launch(Dispatchers.Main) {
        // 连点/双指同帧点击会把第二次调用排进同一个主线程队列。第一次此时可能已经
        // 走到 transformer.start()，正往同一个 cacheDir/<源名>_Compressed.mp4 写；
        // 两路编码器交错写同一个文件会得到一个打不开的成品，界面却报「压缩完成」。
        // 只拒绝「新开一次导出」（operationToken == 0）：自动重试（音频自检 / 兼容
        // 模式 / H.264 回退）与批量下一条都带各自的 token，且都在上一路已置
        // isCompressing = false 之后才启动。
        if (operationToken == 0 && _uiState.value.isCompressing) {
            Toast.makeText(
                context,
                getApplication<Application>().getString(R.string.error_already_compressing),
                Toast.LENGTH_SHORT
            ).show()
            completion?.complete(false)
            return@launch
        }
        // 自动重试（音频自检 / 兼容模式 / H.264 回退）会复用同一个 token，但会新建
        // 一个 Transformer。旧 Transformer 的进度轮询必须在这里停掉：它只检查
        // isCompressing，而重试开始时该值又会被置回 true，旧轮询于是继续把旧实例
        // 的进度（通常已到 100%）写进 progress / currentOutputSize，整段重试期间
        // 进度条和「当前大小」来回跳。新开一次导出时同理：compressionJob 复用前
        // 先取消，绝不让上一次的轮询跟着新实例跑。
        compressionJob?.cancel()
        compressionJob = null
        // Publish the busy state before the first suspension so a second export,
        // batch replacement or share cannot slip in while this one is probing.
        _uiState.update { it.copy(isCompressing = true, progress = 0f) }
        val done = completion ?: CompletableDeferred()
        val token = if (operationToken != 0) operationToken else ++this@CompressorViewModel.exportToken
        pendingCompletion = done
        val currentState = _uiState.value
        val inputUri = currentState.selectedUri ?: run {
            done.complete(false)
            _uiState.update { it.copy(isCompressing = false) }
            stopSingleExportProtection()
            return@launch
        }

        if (token != this@CompressorViewModel.exportToken) {
            done.complete(false)
            return@launch
        }

        val probe = probeTracksCached(context, inputUri)
        val plan = withContext(Dispatchers.IO) { buildCompressionPlan(probe, currentState) }
        if (plan.blockingError != null) {
            _uiState.update { it.copy(error = plan.blockingError, errorLog = null, isCompressing = false) }
            stopSingleExportProtection()
            done.complete(false)
            return@launch
        }

        _uiState.update {
            it.copy(
                isCompressing = true,
                progress = 0f,
                currentOutputSize = 0L,
                error = null,
                errorLog = null,
                compressedUri = null,
                saveSuccess = false,
                saveFallbackReason = null,
                savedAsName = null,
                unsavedOutputPath = null,
                outputOverwroteSource = false,
                isSaving = false,
                warnings = plan.warnings + additionalWarnings
            )
        }

        val outputDir = File(context.cacheDir, "compressed_videos")
        outputDir.mkdirs()
        val baseName = currentState.originalName?.substringBeforeLast(".") ?: "Compressed_${System.currentTimeMillis()}"
        val outputFile = File(outputDir, "${baseName}_Compressed.mp4")
        if (outputFile.exists()) {
            outputFile.delete()
        }
        val outputPath = outputFile.absolutePath

        val targetBitrate = currentState.targetBitrate.toLong()

        val sourceAudioBitrate = probe.audioBitrate
        val requestedAudioBitrate = when {
            currentState.audioBitrate == 0 && sourceAudioBitrate > 0 -> sourceAudioBitrate
            currentState.audioBitrate == 0 && currentState.originalAudioBitrate > 0 -> currentState.originalAudioBitrate
            currentState.audioBitrate == 0 -> 128_000
            else -> currentState.audioBitrate
        }
        // Never re-encode at a higher rate than the source: it wastes the size
        // budget and can push the video bitrate/resolution down for no gain.
        val audioBitrateToUse = if (sourceAudioBitrate > 0) {
            minOf(requestedAudioBitrate, sourceAudioBitrate)
        } else {
            requestedAudioBitrate
        }

        val videoMimeType = forcedOutputMimeType ?: plan.outputVideoMimeType

        val aacCompatible = probe.hasAudio &&
            probe.audioMime == MimeTypes.AUDIO_AAC &&
            (probe.aacProfile == -1 ||
                probe.aacProfile == android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC) &&
            sourceAudioBitrate > 0

        val audioPassthrough = if (forceAudioPassthrough) {
            // The audio encoder rejected the requested settings (multi-channel or
            // out-of-range bitrate). Copying the source track keeps the audio even
            // though it costs the user's volume change.
            aacCompatible && !currentState.removeAudio
        } else {
            aacCompatible &&
                !currentState.removeAudio &&
                // 音频自检失败后的重试：强制走编码路径，不再依赖 passthrough。
                // passthrough 一旦判定偏差就会静默丢音频，重试必须绕开它。
                !allowAudioRetry &&
                (if (safeMode) {
                    // 兼容模式：放弃音量处理，但**音频本身必须保留**。
                    // 旧注释写的是 "Skip the audio pipeline entirely"，实现上却只是走
                    // 直通（不跑 VolumeAudioProcessor），并没有移除音轨；保留直通即可。
                    true
                } else {
                    currentState.audioVolume == 1f &&
                        (currentState.audioBitrate == 0 || audioBitrateToUse == sourceAudioBitrate)
                })
        }

        // 探测失败不等于没有音轨：probe.shouldCarryAudio 在「确实无音轨」时才为
        // false，探测异常时按有音频处理，避免偶发失败让成品静默丢声。
        val shouldIncludeAudio = !currentState.removeAudio && probe.shouldCarryAudio

        // Safe mode deliberately drops every optional hint.
        val tuning = if (safeMode) EncoderTuning(useForegroundService = true) else resolveTuning(currentState, plan)

        // Single-item exports deserve the same process protection as a batch:
        // long 4K exports on HyperOS are frozen just as easily when the user
        // switches apps. The batch engine owns its own service/wake lock.
        val singleExport = !_uiState.value.batchActive

        val decoderFactory = DefaultDecoderFactory.Builder(context)
            .setEnableDecoderFallback(true)
            .build()

        // Encoder settings are rebuilt per request so the performance hints can be
        // dropped on retry when an OEM encoder rejects them.
        fun buildEncoderFactory(bitrateMode: Int, withHints: Boolean): DefaultEncoderFactory {
            val videoSettings = VideoEncoderSettings.Builder()
                .setBitrate(targetBitrate.toInt())
                .setBitrateMode(bitrateMode)
                .apply {
                    if (withHints && tuning.operatingRateHint > 0) {
                        setEncoderPerformanceParameters(
                            tuning.operatingRateHint,
                            if (tuning.realtimePriority) 0 else VideoEncoderSettings.NO_VALUE
                        )
                    }
                }
                .build()
            return DefaultEncoderFactory.Builder(context)
                .setEnableFallback(true)
                .setEnableCodecDbLite(tuning.useCodecDbLite)
                .setRequestedVideoEncoderSettings(videoSettings)
                .setRequestedAudioEncoderSettings(
                    AudioEncoderSettings.Builder()
                        .setBitrate(audioBitrateToUse)
                        .build()
                )
                .build()
        }

        val supportsCbr = CodecCapabilities.isBitrateModeSupported(videoMimeType, android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        val isMediaTek = CodecCapabilities.isMediaTekDeviceOrEncoder(videoMimeType)
        val shouldUseCbr = tuning.preferCbr && supportsCbr && !isMediaTek
        val bitrateMode = if (shouldUseCbr) {
            android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        } else {
            android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        }

        val primaryEncoderFactory = buildEncoderFactory(bitrateMode, withHints = !safeMode)
        val hintFreeEncoderFactory = buildEncoderFactory(bitrateMode, withHints = false)
        val fallbackEncoderFactory = buildEncoderFactory(
            android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            withHints = false
        )
            
        val encoderFactory = object : androidx.media3.transformer.Codec.EncoderFactory {
            @Throws(androidx.media3.transformer.ExportException::class)
            override fun createForAudioEncoding(format: androidx.media3.common.Format, logSessionId: android.media.metrics.LogSessionId?): androidx.media3.transformer.Codec {
                return primaryEncoderFactory.createForAudioEncoding(format, logSessionId)
            }

            @Throws(androidx.media3.transformer.ExportException::class)
            override fun createForVideoEncoding(format: androidx.media3.common.Format, logSessionId: android.media.metrics.LogSessionId?): androidx.media3.transformer.Codec {
                val targetFps = if (plan.outputFps > 0) plan.outputFps.toFloat() else currentState.originalFps
                var modifiedFormatBuilder = format.buildUpon()
                if (targetFps > 0f) {
                    modifiedFormatBuilder.setFrameRate(targetFps)
                }
                modifiedFormatBuilder.setAverageBitrate(targetBitrate.toInt())
                if (format.colorInfo == null || !androidx.media3.common.ColorInfo.isTransferHdr(format.colorInfo)) {
                     modifiedFormatBuilder.setColorInfo(null)
                }
                val modifiedFormat = modifiedFormatBuilder.build()

                return try {
                    primaryEncoderFactory.createForVideoEncoding(modifiedFormat, logSessionId)
                } catch (e: Exception) {
                    try {
                        // Some MediaTek / HyperOS encoders reject the operating-rate or
                        // priority hints; retry once with a plain configuration.
                        hintFreeEncoderFactory.createForVideoEncoding(modifiedFormat, logSessionId)
                    } catch (e2: Exception) {
                        fallbackEncoderFactory.createForVideoEncoding(modifiedFormat, logSessionId)
                    }
                }
            }

            override fun audioNeedsEncoding(): Boolean =
                !audioPassthrough && primaryEncoderFactory.audioNeedsEncoding()
            override fun videoNeedsEncoding(): Boolean = primaryEncoderFactory.videoNeedsEncoding()
        }

        val transformerBuilder = Transformer.Builder(context)
            .setVideoMimeType(videoMimeType)
            .setMaxDelayBetweenMuxerSamplesMs(30_000)
            .apply {
                // 只要这条导出应当带音频，就显式声明输出音频 MIME。
                // 旧实现只在「非 passthrough」时设置，一旦 passthrough 判定与实际
                // 源不符（探测偏差、非 AAC 源被误判成可直通），音频就会被静默丢掉，
                // 成品能播但没有声音 —— 这正是「有些视频丢声」的来源。
                if (shouldIncludeAudio) {
                    setAudioMimeType(MimeTypes.AUDIO_AAC)
                }
            }
            .setAssetLoaderFactory(androidx.media3.transformer.DefaultAssetLoaderFactory(context, decoderFactory, androidx.media3.common.util.Clock.DEFAULT, null))
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                     // A cancelled export must not publish its result into the UI.
                     if (!isCurrentExport(token, done)) return
                     val finalSize = outputFile.length()

                     // 节省统计不在这里累加：此时成品还没保存，失败或被同名替换时
                     // 会计入并不存在的空间。改在保存成功后按实际落点累计（L3）。

                     // 兜底自检：源视频明明有音轨，成品却没有 —— 说明这条导出的音频
                     // 被某条分支静默丢弃了（探测偏差 / passthrough 误判 / OEM 编码器）。
                     // 与其交给用户发现「怎么没声音」，不如在这里重试一次强制编码音频。
                     if (shouldIncludeAudio && !outputHasAudio(context, outputFile)) {
                         if (!allowAudioRetry) {
                             activeTransformer = null
                             _uiState.update { it.copy(isCompressing = false) }
                             startCompression(
                                 context = context,
                                 forcedOutputMimeType = videoMimeType,
                                 additionalWarnings = additionalWarnings +
                                     getApplication<Application>().getString(R.string.warning_audio_retry),
                                 allowHevcMuxerFallback = allowHevcMuxerFallback,
                                 completion = done,
                                 safeMode = safeMode,
                                 allowSafeModeRetry = allowSafeModeRetry,
                                 allowAudioRetry = true,
                                 forceAudioPassthrough = forceAudioPassthrough,
                                 operationToken = token
                             )
                             return@onCompleted
                         }
                         // The forced-audio retry also came back without a track.
                         // Reporting a clean success here would be exactly the silent
                         // "no sound" outcome the self-check exists to prevent.
                         _uiState.update {
                             it.copy(
                                 warnings = it.warnings + getApplication<Application>()
                                     .getString(R.string.warning_audio_missing)
                             )
                         }
                     }

                     _uiState.update { 
                         it.copy(
                             isCompressing = false, 
                             progress = 1f, 
                             compressedUri = Uri.fromFile(outputFile),
                             compressedSize = finalSize
                         ) 
                     }
                     stopSingleExportProtection()
                     done.complete(true)
                     if (pendingCompletion === done) pendingCompletion = null
                     // Batch mode saves each item itself, with per-item error handling.
                     if (!_uiState.value.batchActive &&
                         Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                         _uiState.value.autoSaveToPhotos
                     ) {
                         // 自动保存是后台行为，不能停在 A4 确认框或 A3 容量警告上；
                         // 直接走保存路径（与 performSingleSave 相同的落点选择）。
                         val autoSaveTree = _uiState.value.customOutputTreeUri
                         if (!autoSaveTree.isNullOrBlank()) {
                             saveToCustomTree(getApplication(), Uri.parse(autoSaveTree))
                         } else {
                             saveToGallery(getApplication())
                         }
                     }
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    // 与 onCompleted 同样的令牌守卫：取消后 Transformer.cancel() 仍可能
                    // 回调 onError。没有这道检查时，用户点取消会被写成「压缩失败」，
                    // 批量超时取消后晚到的错误还会污染下一条正在编码的状态。
                    if (!isCurrentExport(token, done)) return
                    val app = getApplication<Application>()
                    val errorLog = exportException.stackTraceToString()
                    val isHevcCsdMuxerFailure = videoMimeType == MimeTypes.VIDEO_H265 &&
                        errorLog.contains("csd-0", ignoreCase = true) &&
                        errorLog.contains("hvcC", ignoreCase = true)

                    // ExportException.createForUnexpected() uses ERROR_CODE_FAILED_RUNTIME_CHECK
                    // (1001) with the message "Unexpected runtime error".
                    val isUnexpectedRuntimeError =
                        exportException.errorCode == ExportException.ERROR_CODE_FAILED_RUNTIME_CHECK

                    // The video encoder rejected the plan but the source audio is
                    // AAC: the audio encoder settings are the likely culprit (5.1
                    // source, out-of-range bitrate). Falling back to audio
                    // passthrough keeps a playable export instead of failing it.
                    val audioEncoderRejectedSettings = aacCompatible &&
                        !currentState.removeAudio &&
                        !forceAudioPassthrough &&
                        exportException.errorCode == ExportException.ERROR_CODE_ENCODER_INIT_FAILED

                    if (audioEncoderRejectedSettings && !done.isCompleted) {
                        activeTransformer = null
                        viewModelScope.launch(Dispatchers.Main) {
                            _uiState.update { it.copy(isCompressing = false) }
                            startCompression(
                                context = context,
                                forcedOutputMimeType = videoMimeType,
                                additionalWarnings = additionalWarnings +
                                    app.getString(R.string.warning_audio_passthrough_fallback),
                                allowHevcMuxerFallback = allowHevcMuxerFallback,
                                completion = done,
                                safeMode = safeMode,
                                allowSafeModeRetry = allowSafeModeRetry,
                                allowAudioRetry = true,
                                forceAudioPassthrough = true,
                                operationToken = token
                            )
                        }
                        return
                    }

                    if (allowSafeModeRetry && isUnexpectedRuntimeError && !done.isCompleted) {
                        // e.g. Media3 1.11.0's frame-rate check on VFR sources, or an OEM
                        // pipeline rejecting the current configuration. Retry once with
                        // the simplest possible export.
                        activeTransformer = null
                        viewModelScope.launch(Dispatchers.Main) {
                            _uiState.update { it.copy(isCompressing = false) }
                            startCompression(
                                context = context,
                                forcedOutputMimeType = MimeTypes.VIDEO_H264,
                                additionalWarnings = additionalWarnings +
                                    app.getString(R.string.warning_safe_mode_retry),
                                allowHevcMuxerFallback = false,
                                completion = done,
                                safeMode = true,
                                allowSafeModeRetry = false,
                                // Keep the retry budget so a later audio self-check
                                // cannot restart the whole chain (max 4 encodes).
                                allowAudioRetry = allowAudioRetry,
                                forceAudioPassthrough = forceAudioPassthrough,
                                operationToken = token
                            )
                        }
                        return
                    }

                    if (allowHevcMuxerFallback && isHevcCsdMuxerFailure && !done.isCompleted) {
                        activeTransformer = null
                        viewModelScope.launch(Dispatchers.Main) {
                            _uiState.update { it.copy(isCompressing = false) }
                            startCompression(
                                context = context,
                                forcedOutputMimeType = MimeTypes.VIDEO_H264,
                                additionalWarnings = additionalWarnings + app.getString(R.string.warning_codec_fallback_h264),
                                allowHevcMuxerFallback = false,
                                completion = done,
                                allowAudioRetry = allowAudioRetry,
                                forceAudioPassthrough = forceAudioPassthrough,
                                operationToken = token
                            )
                        }
                        return
                    }

                    _uiState.update { 
                        val isCodecError = exportException.errorCode == ExportException.ERROR_CODE_DECODER_INIT_FAILED ||
                                           exportException.errorCode == ExportException.ERROR_CODE_ENCODER_INIT_FAILED
                        val isDecoderInitError = exportException.errorCode == ExportException.ERROR_CODE_DECODER_INIT_FAILED
                        val isEncoderInitError = exportException.errorCode == ExportException.ERROR_CODE_ENCODER_INIT_FAILED
                        val isMuxerError = exportException.errorCode == ExportException.ERROR_CODE_MUXING_FAILED
                        val isHuawei = android.os.Build.MANUFACTURER.equals("HUAWEI", ignoreCase = true)

                        val errorMsg = when {
                            isMuxerError && isHuawei -> app.getString(R.string.error_huawei_muxer)
                            isDecoderInitError -> app.getString(R.string.error_decoder_config_unsupported)
                            isEncoderInitError -> app.getString(R.string.error_encoder_config_unsupported)
                            isCodecError -> app.getString(R.string.error_codec_unsupported)
                            else -> exportException.localizedMessage ?: app.getString(R.string.error_unknown)
                        }

                        it.copy(
                            isCompressing = false, 
                            error = errorMsg,
                            errorLog = errorLog
                        ) 
                    }
                    stopSingleExportProtection()
                    done.complete(false)
                    if (pendingCompletion === done) pendingCompletion = null
                }
            })

        val transformer = transformerBuilder.build()
        
        activeTransformer = transformer
            
        val effectsList = mutableListOf<Effect>()

           if (!safeMode && plan.outputHeight > 0 && plan.outputHeight != currentState.originalHeight) {
             val aspectRatio = if (currentState.originalHeight > 0) currentState.originalWidth.toFloat() / currentState.originalHeight else 16f/9f
                var width = (plan.outputHeight * aspectRatio).toInt()
                var height = plan.outputHeight

              if (width % 2 != 0) width -= 1
              if (height % 2 != 0) height -= 1

              if (width > 0 && height > 0) {
                  effectsList.add(Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT))
              }
        }

        val mediaItem = MediaItem.fromUri(inputUri)
        val audioProcessors: List<androidx.media3.common.audio.AudioProcessor> = if (shouldIncludeAudio && !audioPassthrough) {
            listOf(VolumeAudioProcessor().apply { setVolume(currentState.audioVolume) })
        } else {
            emptyList()
        }
        val editedMediaItemBuilder = EditedMediaItem.Builder(mediaItem)
            .setEffects(Effects(audioProcessors, effectsList))
            .setRemoveAudio(!shouldIncludeAudio)
        if (!safeMode && plan.outputFps > 0) {
            editedMediaItemBuilder.setFrameRate(plan.outputFps)
        }
        val editedMediaItem = editedMediaItemBuilder.build()

        var hdrMode = Composition.HDR_MODE_KEEP_HDR
        if (videoMimeType == MimeTypes.VIDEO_H265 || videoMimeType == MimeTypes.VIDEO_H264) {
            val inputIsHdr = withContext(Dispatchers.IO) { isHdr(context, inputUri) }
            val isPixel10 = Build.MANUFACTURER.equals("Google", ignoreCase = true) && Build.MODEL.contains("Pixel 10")
            if (PerformanceTuning.shouldToneMap(tuning, inputIsHdr, videoMimeType, isPixel10)) {
                hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                val warningMsg = getApplication<Application>().getString(R.string.warning_hdr_tone_mapped)
                _uiState.update { it.copy(warnings = it.warnings + warningMsg) }
            }
        }

        val sequence = createMediaItemSequence(editedMediaItem, shouldIncludeAudio)

        val composition = Composition.Builder(
            listOf(sequence)
        )
        .setHdrMode(hdrMode)
        .build()

        // The export was cancelled while the pipeline was being prepared: do not
        // start an encoder session after the UI has already moved on.
        if (token != this@CompressorViewModel.exportToken) {
            done.complete(false)
            return@launch
        }

        try {
            if (singleExport) {
                if (tuning.useForegroundService) {
                    CompressionForegroundService.start(context, 0)
                }
                acquireBatchWakeLock(tuning)
            }
            transformer.start(composition, outputPath)
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    isCompressing = false,
                    error = e.localizedMessage ?: getApplication<Application>().getString(R.string.error_unknown),
                    errorLog = e.stackTraceToString()
                )
            }
            stopSingleExportProtection()
            done.complete(false)
            return@launch
        }
        
        compressionJob = viewModelScope.launch {
            val progressHolder = androidx.media3.transformer.ProgressHolder()
            while (_uiState.value.isCompressing) {
                val state = transformer.getProgress(progressHolder)
                if (state != Transformer.PROGRESS_STATE_NOT_STARTED) {
                    val currentSize = outputFile.length()
                    _uiState.update {
                        val progress = progressHolder.progress / 100f
                        it.copy(
                            progress = progress,
                            currentOutputSize = currentSize,
                            batchOverallProgress = if (it.batchActive) {
                                it.computeBatchProgress(progress)
                            } else {
                                it.batchOverallProgress
                            }
                        )
                    }
                }
                kotlinx.coroutines.delay(200)
            }
        }
    }.also { exportSetupJob = it }

    internal fun createMediaItemSequence(
        editedMediaItem: EditedMediaItem,
        shouldIncludeAudio: Boolean
    ): EditedMediaItemSequence {
        return if (shouldIncludeAudio) {
            EditedMediaItemSequence.withAudioAndVideoFrom(listOf(editedMediaItem))
        } else {
            EditedMediaItemSequence.withVideoFrom(listOf(editedMediaItem))
        }
    }

    /**
     * 成品里到底有没有音频轨。
     *
     * 用于导出完成后的自检：`MediaExtractor` 打不开或抛异常时返回 **true**
     * （按「有音频」处理），宁可少重试一次，也不要因为自检本身失败而误判、
     * 让用户白等一次完整重编码。
     */
    private fun outputHasAudio(context: Context, file: File): Boolean {
        if (!file.exists() || file.length() <= 0L) return true
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            (0 until extractor.trackCount).any { index ->
                extractor.getTrackFormat(index)
                    .getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            }
        } catch (e: Exception) {
            true
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun probeTracks(context: Context, uri: Uri): TrackProbe {        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var video: VideoTrackInfo? = null
            var audioMime: String? = null
            var audioBitrate = 0
            var aacProfile = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    video == null && mime.startsWith("video/") -> {
                        val width = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
                        val height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
                        var frameRate = 0f
                        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            try {
                                frameRate = format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                            } catch (e: Exception) {
                                try {
                                    frameRate = format.getFloat(MediaFormat.KEY_FRAME_RATE)
                                } catch (ignored: Exception) {}
                            }
                        }
                        video = VideoTrackInfo(mime, width, height, frameRate)
                    }
                    audioMime == null && mime.startsWith("audio/") -> {
                        audioMime = mime
                        if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            audioBitrate = format.getInteger(MediaFormat.KEY_BIT_RATE)
                        }
                        if (format.containsKey("aac-profile")) {
                            aacProfile = format.getInteger("aac-profile")
                        }
                    }
                }
                if (video != null && audioMime != null) break
            }
            val platformProbe = TrackProbe(video, audioMime, audioBitrate, aacProfile, probeSucceeded = true)
            if (platformProbe.hasAudio) return platformProbe
            // 平台解析器有时描述不了容器里的音轨（例如 MP4 里以 ipcm 条目存放的
            // 未压缩 PCM）。导出用的是 Media3 解析器，它能读这类音轨；这里用同一套
            // 解析器复核一次，避免把真实存在的音轨当成「源本来无声」而静默剥掉。
            val fallbackAudio = runCatching {
                Media3AudioProbe.findAudioFormat(context, uri)
            }.getOrNull()
            val fallbackMime = fallbackAudio?.sampleMimeType
            if (fallbackMime != null) {
                return TrackProbe(
                    video = video,
                    audioMime = fallbackMime,
                    audioBitrate = fallbackAudio.bitrate.takeIf { it > 0 } ?: 0,
                    aacProfile = -1,
                    probeSucceeded = true
                )
            }
            return platformProbe
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            extractor.release()
        }
        // 探测失败：不能当成「没有音轨」，否则成品会静默丢声。
        return TrackProbe(null, null, 0, -1, probeSucceeded = false)
    }

    private fun buildCompressionPlan(probe: TrackProbe, state: CompressorUiState): CompressionPlan {
        var outputMime = state.videoCodec
        var outputHeight = state.targetResolutionHeight
        var outputFps = state.targetFps
        val warnings = mutableListOf<String>()

        val sourceInfo = probe.video
        val sourceMime = sourceInfo?.mimeType ?: state.originalVideoMime
        val sourceWidth = sourceInfo?.width ?: 0
        val sourceHeight = sourceInfo?.height ?: 0
        val sourceFps = if ((sourceInfo?.frameRate ?: 0f) > 0f) sourceInfo!!.frameRate else state.originalFps

        // Dolby Vision may have an HEVC-compatible base layer even when the device
        // advertises no video/dolby-vision decoder. Let Media3 inspect the actual
        // profile and select a compatible decoder; an exact MIME check here would
        // reject the file before DefaultDecoderFactory can try that fallback.
        // Keep the original format intact so Media3 can validate compatibility.
        if (!sourceMime.isNullOrBlank() && sourceWidth > 0 && sourceHeight > 0 &&
            sourceMime != MimeTypes.VIDEO_DOLBY_VISION
        ) {
            val decoderSupported = CodecCapabilities.isConfigurationSupported(
                mimeType = sourceMime,
                width = sourceWidth,
                height = sourceHeight,
                fps = sourceFps,
                encoder = false
            )
            if (!decoderSupported) {
                return CompressionPlan(
                    outputVideoMimeType = outputMime,
                    outputHeight = outputHeight,
                    outputFps = outputFps,
                    warnings = warnings,
                    blockingError = getApplication<Application>().getString(
                        R.string.error_decoder_config_unsupported_details,
                        sourceWidth,
                        sourceHeight,
                        sourceFps,
                        sourceMime.substringAfter("/")
                    )
                )
            }
        }

        val attemptedConfigs = mutableListOf<Triple<String, Int, Int>>()
        fun isCurrentOutputSupported(mime: String, height: Int, fps: Int): Boolean {
            val safeHeight = if (height > 0) height else state.originalHeight
            val safeFps = if (fps > 0) fps else state.originalFps.toInt()
            val aspectRatio = if (state.originalHeight > 0) state.originalWidth.toFloat() / state.originalHeight else 16f / 9f
            var outputWidth = (safeHeight * aspectRatio).toInt().coerceAtLeast(2)
            var outputActualHeight = safeHeight.coerceAtLeast(2)
            if (outputWidth % 2 != 0) outputWidth -= 1
            if (outputActualHeight % 2 != 0) outputActualHeight -= 1
            attemptedConfigs.add(Triple(mime, outputActualHeight, safeFps))
            return CodecCapabilities.isConfigurationSupported(
                mimeType = mime,
                width = outputWidth,
                height = outputActualHeight,
                fps = safeFps.toFloat(),
                encoder = true
            )
        }

        if (!isCurrentOutputSupported(outputMime, outputHeight, outputFps)) {
            if (outputMime != MimeTypes.VIDEO_H264 && isCurrentOutputSupported(MimeTypes.VIDEO_H264, outputHeight, outputFps)) {
                outputMime = MimeTypes.VIDEO_H264
                warnings.add(getApplication<Application>().getString(R.string.warning_codec_fallback_h264))
            } else {
                val fallbackHeights = listOf(1080, 720, 540, 480)
                    .filter { it in 2..state.originalHeight }
                    .ifEmpty { listOf(state.originalHeight.coerceAtLeast(2)) }
                val fallbackFps = listOf(30, 24)
                var supported = false

                for (heightCandidate in fallbackHeights) {
                    for (fpsCandidate in fallbackFps) {
                        if (isCurrentOutputSupported(MimeTypes.VIDEO_H264, heightCandidate, fpsCandidate)) {
                            outputMime = MimeTypes.VIDEO_H264
                            outputHeight = heightCandidate
                            outputFps = fpsCandidate
                            warnings.add(
                                getApplication<Application>().getString(
                                    R.string.warning_quality_fallback,
                                    outputHeight,
                                    outputFps
                                )
                            )
                            supported = true
                            break
                        }
                    }
                    if (supported) break
                }

                if (!supported) {
                    val attempted = attemptedConfigs
                        .joinToString(separator = ", ") { "${it.first.substringAfter("/")} ${it.second}p@${it.third}fps" }
                    return CompressionPlan(
                        outputVideoMimeType = outputMime,
                        outputHeight = outputHeight,
                        outputFps = outputFps,
                        warnings = warnings,
                        blockingError = getApplication<Application>().getString(
                            R.string.error_encoder_config_unsupported_details,
                            attempted
                        )
                    )
                }
            }
        }

        return CompressionPlan(
            outputVideoMimeType = outputMime,
            outputHeight = outputHeight,
            outputFps = outputFps,
            warnings = warnings,
            blockingError = null
        )
    }

    private fun isHdr(context: Context, uri: Uri): Boolean {
        val retriever = android.media.MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= 30) {
               val transfer = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)
               return transfer == "6" || transfer == "7"
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try { retriever.release() } catch(e: Exception) {}
        }
        return false
    }

    // ---------------------------------------------------------------- saving

    /**
     * Persists the finished export. The result carries the actual filename that
     * the destination accepted, so the batch engine can reserve it.
     */
    private suspend fun persistBatchOutput(
        context: Context,
        file: File,
        name: String,
        sourceName: String?,
        sourceUri: Uri?,
        protectedSourceNames: Set<String>
    ): MediaSaver.SaveResult {
        if (!file.exists()) {
            return MediaSaver.SaveResult(getApplication<Application>().getString(R.string.error_file_lost))
        }
        return persistOutput(
            context, file, name, sourceName, sourceUri,
            treeUri = _uiState.value.customOutputTreeUri,
            protectedSourceNames = protectedSourceNames
        )
    }

    /**
     * Writes an already-encoded file to the configured destination.
     *
     * Kept separate from [persistBatchOutput] so the batch summary can retry a
     * failed save later without depending on the (by then reset) single-item UI
     * state.
     *
     * [treeUri] is the configured custom SAF folder; null means "gallery". If the
     * folder cannot be written the export still falls back to the gallery, but the
     * SAF failure is returned in [MediaSaver.SaveResult.fallbackReason] so callers
     * can report where the file *actually* went instead of claiming the custom
     * folder (Y1).
     */
    private suspend fun persistOutput(
        context: Context,
        file: File,
        name: String,
        sourceName: String?,
        sourceUri: Uri?,
        treeUri: String?,
        protectedSourceNames: Set<String> = emptySet()
    ): MediaSaver.SaveResult {
        if (!treeUri.isNullOrBlank()) {
            val result = MediaSaver.copyToTree(
                context,
                Uri.parse(treeUri),
                file,
                name,
                sourceName = sourceName,
                sourceUri = sourceUri,
                protectedSourceNames = protectedSourceNames
            )
            if (result.isSuccess) return result
            // A broken SAF folder must not lose a finished export: fall back to the
            // gallery, but keep the SAF failure so the UI reports the real location.
            return MediaSaver.copyToGallery(
                context, file, name,
                sourceName = sourceName,
                sourceUri = sourceUri,
                protectedSourceNames = protectedSourceNames
            ).copy(fallbackReason = result.error)
        }
        return MediaSaver.copyToGallery(
            context, file, name,
            sourceName = sourceName,
            sourceUri = sourceUri,
            protectedSourceNames = protectedSourceNames
        )
    }

    /**
     * Combines the gallery/custom-folder error with the fallback error for display.
     *
     * When the configured custom folder was unwritable and the gallery save failed
     * too, the raw gallery error alone would hide the primary reason.
     */
    internal fun describeSaveError(result: MediaSaver.SaveResult): String? {
        val error = result.error ?: return null
        val primary = result.fallbackReason
        return if (primary.isNullOrBlank() || primary == error) error else "$error ($primary)"
    }

    /**
     * URI that MediaSaver should use to reason about the source.
     *
     * Prefer the real MediaStore row resolved during selection: photo-picker URIs
     * cannot report `RELATIVE_PATH`, so MediaSaver conservatively treats a same-name
     * destination as "might be the source" and saves every re-compression under a
     * new `_2`/`_3` name instead of replacing the previous output (N2). Falls back
     * to the selected URI for file/SAF sources that have no MediaStore row.
     */
    internal fun saveSourceUri(state: CompressorUiState): Uri? =
        state.originalMediaUri ?: state.selectedUri

    /**
     * Credits storage saved by one save that actually completed.
     *
     * Callers only invoke this after a confirmed save; [replacedBytes] is the size
     * of an old output that was removed by this save, so a same-name replacement
     * only credits the difference and cannot count the same source twice (L3).
     */
    internal fun recordSavedBytes(originalBytes: Long, resultBytes: Long, replacedBytes: Long? = null) {
        val delta = savingsDeltaFor(originalBytes, resultBytes, replacedBytes)
        if (delta <= 0L) return
        var newTotal = 0L
        _uiState.update { state ->
            newTotal = state.totalSavedBytes + delta
            state.copy(totalSavedBytes = newTotal)
        }
        prefs.edit { putLong("total_saved_bytes", newTotal) }
    }

    /**
     * Retries a batch item whose encode succeeded but whose save failed.
     *
     * Uses the name/source captured at save time, not the mutable single-item
     * state, so the retry cannot save under another video's name.
     */
    fun retryBatchSave(context: Context, index: Int) {
        val state = _uiState.value
        if (state.batchActive) return
        val item = state.batchItems.getOrNull(index) ?: return
        if (item.status != BatchItemStatus.FAILED) return
        val generation = batchGeneration
        val path = item.pendingOutputPath ?: return
        val file = File(path)
        if (!file.exists()) {
            updateBatchItem(index, generation) {
                it.copy(
                    error = getApplication<Application>().getString(R.string.error_file_lost),
                    pendingOutputPath = null
                )
            }
            return
        }
        val name = item.outputName ?: compressedOutputFileName(state)
        // Exclude the retried item itself; MediaSaver already protects its source.
        val protectedSourceNames = state.batchItems
            .filterIndexed { idx, _ -> idx != index }
            .flatMap { listOf(it.displayName, it.sourceName) }
            .filterNotNull()
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .toSet()
        updateBatchItem(index, generation) {
            it.copy(status = BatchItemStatus.SAVING, error = null)
        }
        viewModelScope.launch(Dispatchers.IO) {
            // Prefer the resolved MediaStore row over the picker URI (N2); the
            // picker URI has no RELATIVE_PATH, so MediaSaver would keep choosing a
            // unique name instead of replacing the previous output.
            val sourceUri = item.sourceOriginalUriString?.let(Uri::parse)
                ?: item.sourceUriString?.let(Uri::parse)
                ?: item.uri
            val saveResult = persistOutput(
                context, file, name, item.sourceName, sourceUri,
                treeUri = _uiState.value.customOutputTreeUri,
                protectedSourceNames = protectedSourceNames
            )
            if (saveResult.isSuccess) {
                runCatching { file.delete() }
                forgetUnsavedOutput(file.absolutePath)
            }
            saveResult.savedName?.let { batchOutputNames.add(it.lowercase(Locale.US)) }
            // 重试保存成功才计入节省；被替换的旧成品大小已在 SaveResult 里（L3）。
            if (saveResult.isSuccess) {
                recordSavedBytes(
                    originalBytes = item.originalSize,
                    resultBytes = item.resultSize,
                    replacedBytes = saveResult.replacedBytes
                )
            }
            val preserved = if (saveResult.isSuccess) null else {
                preserveUnsavedOutput(file, name)
            }
            if (!saveResult.isSuccess) {
                registerUnsavedOutput(
                    preserved = preserved,
                    displayName = name,
                    sourceName = item.sourceName,
                    sourceUri = item.sourceUriString?.let(Uri::parse),
                    sourceOriginalUri = item.sourceOriginalUriString?.let(Uri::parse),
                    originalBytes = item.originalSize,
                    lastError = describeSaveError(saveResult)
                )
            }
            recordExportHistory(
                result = saveResult,
                requestedName = name,
                sizeBytes = item.resultSize,
                originalBytes = item.originalSize,
                sourceName = item.sourceName
            )
            updateBatchItem(index, generation) {
                it.copy(
                    status = if (saveResult.isSuccess) BatchItemStatus.DONE else BatchItemStatus.FAILED,
                    error = describeSaveError(saveResult),
                    saveFallbackReason = if (saveResult.isSuccess) saveResult.fallbackReason else null,
                    savedName = if (saveResult.isSuccess) saveResult.savedName else null,
                    savedUri = if (saveResult.isSuccess) saveResult.savedUri?.toString() else null,
                    savedLocationUri = if (saveResult.isSuccess) saveResult.locationUri?.toString() else null,
                    savedLocationLabel = if (saveResult.isSuccess) saveResult.locationLabel else null,
                    pendingOutputPath = if (saveResult.isSuccess) null else {
                        preserved?.absolutePath ?: path
                    }
                )
            }
            persistBatchQueue()
            if (generation == batchGeneration && saveResult.isSuccess) refreshBatchSummaryAfterRetry()
        }
    }

    private fun refreshBatchSummaryAfterRetry() {
        _uiState.update { state ->
            val summary = state.batchSummary ?: return@update state
            state.copy(batchSummary = summary.recomputedFor(state.batchItems))
        }
    }

    /**
     * 保存成品。返回结果里带「是否顶掉了源视频」的标记。
     *
     * SAF 自定义目录与相册两条出口都按原名覆盖；`CreateDocument` 是用户当场
     * 指定的新文件，不涉及覆盖。
     */
    private fun runSave(block: suspend (File, String) -> MediaSaver.SaveResult) {
        val currentState = _uiState.value
        if (currentState.isSaving) return
        val compressedUri = currentState.compressedUri ?: return

        _uiState.update {
            it.copy(
                isSaving = true,
                saveError = null,
                saveFallbackReason = null,
                savedAsName = null,
                unsavedOutputPath = null,
                saveRequestedName = null
            )
        }

        viewModelScope.launch {
            val path = compressedUri.path
            val file = if (path != null) File(path) else null
            // Reuse the name resolved by the pre-flight when there was one, so the
            // confirmation dialog and the actual file agree.
            val requestedName = currentState.saveRequestedName
                ?: compressedOutputFileName(currentState)
            val result = if (file == null || !file.exists()) {
                MediaSaver.SaveResult(
                    getApplication<Application>().getString(R.string.error_file_lost)
                )
            } else {
                block(file, requestedName)
            }
            // 保存失败时把成品移出 cacheDir：否则用户离开结果页或下次启动时
            // clearCache() 会删掉数小时的编码。移到 files/unsaved_batch/ 后
            // 结果页仍能重试保存/分享，reset() 也不会再删它（Y2）。
            // Capture the size before the file is moved: afterwards the original
            // path no longer exists and the history would show 0 B.
            val encodedSize = file?.takeIf { it.exists() }?.length() ?: 0L
            val preservedPath = if (!result.isSuccess && file != null && file.exists()) {
                withContext(Dispatchers.IO) {
                    UnsavedOutputs.preserve(
                        file,
                        UnsavedOutputs.directory(getApplication<Application>().filesDir),
                        requestedName
                    )?.absolutePath
                }
            } else {
                null
            }
            val recoverableUri = preservedPath?.let { Uri.fromFile(File(it)) }
            // 节省统计只在保存成功后累计（失败/覆盖不再虚增）；被替换的旧成品
            // 大小由 MediaSaver 带回，只计差值（L3）。
            if (result.isSuccess && file != null) {
                recordSavedBytes(
                    originalBytes = currentState.originalSize,
                    resultBytes = file.length(),
                    replacedBytes = result.replacedBytes
                )
                // Retrying a parked recovery file: it is now saved for real.
                forgetUnsavedOutput(file.absolutePath)
            }
            // 单条保存失败同样要进「未保存成品」索引与历史，否则 A1 的恢复列表
            // 只能看到批量失败，单条数小时的编码仍要靠用户记住。
            if (!result.isSuccess) {
                registerUnsavedOutput(
                    preserved = preservedPath?.let(::File)?.takeIf { it.isFile },
                    displayName = requestedName,
                    sourceName = currentState.originalName,
                    sourceUri = currentState.selectedUri,
                    sourceOriginalUri = currentState.originalMediaUri,
                    originalBytes = currentState.originalSize,
                    lastError = describeSaveError(result)
                )
            }
            recordExportHistory(
                result = result,
                requestedName = requestedName,
                sizeBytes = encodedSize,
                originalBytes = currentState.originalSize,
                sourceName = currentState.originalName
            )
            // A failed save must not look like a failed compression: the finished
            // file is still available and the user can retry or share it.
            _uiState.update {
                it.copy(
                    isSaving = false,
                    saveSuccess = result.isSuccess,
                    outputOverwroteSource = result.overwroteSource,
                    savedOutputUri = if (result.isSuccess) result.savedUri?.toString() else null,
                    savedOutputLocationUri =
                        if (result.isSuccess) result.locationUri?.toString() else null,
                    // Only report the fallback when the save actually succeeded;
                    // otherwise saveError already carries both failure reasons.
                    saveFallbackReason = if (result.isSuccess) result.fallbackReason else null,
                    // 实际落盘名与模板名不同（同名保护/唯一后缀）时提示用户，
                    // 避免在相册里看到 _2/_3 副本却不知道原因（N2）。
                    savedAsName = if (result.isSuccess) {
                        result.savedName?.takeIf { it != requestedName }
                    } else {
                        null
                    },
                    unsavedOutputPath = preservedPath,
                    compressedUri = recoverableUri ?: it.compressedUri,
                    saveError = describeSaveError(result)?.let { message ->
                        getApplication<Application>().getString(R.string.error_save_failed, message)
                    }
                )
            }
        }
    }

    fun saveToUri(context: Context, targetUri: Uri) {
        // CreateDocument 的目标是用户当场指定的新文件；源文档身份由 MediaSaver
        // 校验，避免用户选中源视频本体作为保存目标（旧系统默认路径）。
        val sourceUri = saveSourceUri(_uiState.value)
        runSave { file, _ -> MediaSaver.copyToUri(context, targetUri, file, sourceUri) }
    }

    private fun saveToCustomTree(context: Context, treeUri: Uri) {
        val currentState = _uiState.value
        val sourceName = currentState.originalName
        val sourceUri = saveSourceUri(currentState)
        // Explicit tree (not the persisted pref) so a just-changed output folder is
        // honoured on the first save; an unwritable folder still falls back to the
        // gallery and reports that in the result.
        runSave { file, name ->
            persistOutput(
                context, file, name, sourceName, sourceUri,
                treeUri = treeUri.toString()
            )
        }
    }

    fun saveToGallery(context: Context) {
        // 相册路径同样按原名覆盖：先查同名条目再原地重写，不再生成「名称 (1).mp4」。
        val currentState = _uiState.value
        val sourceName = currentState.originalName
        val sourceUri = saveSourceUri(currentState)
        runSave { file, name ->
            persistOutput(
                context, file, name, sourceName, sourceUri,
                treeUri = null
            )
        }
    }
}

/**
 * Bytes newly reclaimed by one successful save.
 *
 * When the destination replaced an existing output, only the difference to that
 * old file counts: the source→output saving was already credited when the old
 * output was first saved, and counting it again would inflate the total on every
 * re-compress of the same video. Never negative, and nothing is credited when the
 * output is larger than the baseline.
 */
internal fun savingsDeltaFor(originalBytes: Long, resultBytes: Long, replacedBytes: Long?): Long {
    if (resultBytes <= 0L) return 0L
    val replaced = replacedBytes?.takeIf { it > 0L }
    val baseline = replaced ?: originalBytes
    if (baseline <= 0L) return 0L
    return (baseline - resultBytes).coerceAtLeast(0L)
}
