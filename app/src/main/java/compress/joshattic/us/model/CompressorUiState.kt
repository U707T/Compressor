package compress.joshattic.us.model

import android.net.Uri
import androidx.media3.common.MimeTypes
import compress.joshattic.us.BuildConfig
import compress.joshattic.us.storage.ExportHistoryEntry
import compress.joshattic.us.storage.UnsavedOutputRecord
import compress.joshattic.us.utils.DeviceProfile
import compress.joshattic.us.utils.DiskSpaceWarning
import compress.joshattic.us.utils.PerformanceMode
import compress.joshattic.us.utils.formatFileSize
import java.util.Locale

sealed class FilenameSegment {
    data class Text(val value: String) : FilenameSegment()
    data class Token(val key: String) : FilenameSegment()
}

val defaultTargetSizePresets = listOf(
    TargetSizePreset("github", 10f, "GitHub"),
    TargetSizePreset("discord", 20f, "Discord"),
    TargetSizePreset("email", 25f, "Email"),
    TargetSizePreset("stories", 50f, "Stories • Nitro Basic"),
    TargetSizePreset("messenger", 100f, "Messenger • BlueSky"),
    TargetSizePreset("nitro", 500f, "Nitro • Reels"),
    TargetSizePreset("twitter", 512f, "Twitter/X"),
    TargetSizePreset("whatsapp", 2048f, "WhatsApp • Telegram"),
    TargetSizePreset("tg_premium", 4096f, "TG Premium • Feed"),
    TargetSizePreset("x_premium", 8192f, "X Premium")
)

data class CompressorUiState(
    val selectedUri: Uri? = null,
    val originalMediaUri: Uri? = null,
    val originalSize: Long = 0L,
    val originalWidth: Int = 0,
    val originalHeight: Int = 0,
    val originalBitrate: Int = 0,
    val originalAudioBitrate: Int = 0,
    val originalFps: Float = 30f,
    val originalVideoMime: String? = null,
    val durationMs: Long = 0L,
    val originalName: String? = null,
    
    val isCompressing: Boolean = false,
    val progress: Float = 0f,
    val compressedUri: Uri? = null,
    val compressedSize: Long = 0L,
    val currentOutputSize: Long = 0L,
    val error: String? = null,
    val errorLog: String? = null,
    val saveSuccess: Boolean = false,
    /**
     * 单条导出的保存回退原因：配置了自定义目录但目录不可写，成品实际存到了相册。
     *
     * 保存成功但该字段非空时，结果页必须显示实际落点，不能只用「已保存」。
     */
    val saveFallbackReason: String? = null,
    /**
     * 保存成功但实际落盘名与模板名不同（例如为保护源视频使用了唯一名）。
     *
     * 仅在与期望名不同时非空，用于结果页提示「已另存为 xxx」。
     */
    val savedAsName: String? = null,
    /**
     * 单条导出保存失败后，成品被移入 `files/unsaved_batch/` 的路径。
     *
     * 非空时 `compressedUri` 也指向这个持久文件：结果页的「分享」与「重试保存」
     * 仍然可用，且 `reset()`/下次启动的 cache 清理不会删掉数小时的编码。
     */
    val unsavedOutputPath: String? = null,
    val saveError: String? = null,
    val isSaving: Boolean = false,
    val isOriginalDeleted: Boolean = false,
    val isDeletingOriginal: Boolean = false,
    val deleteOriginalError: String? = null,
    
    // Configuration
    val activePreset: QualityPreset = QualityPreset.CUSTOM,
    val defaultPreset: QualityPreset = QualityPreset.CUSTOM,
    val targetSizeMb: Float = 10f,
    val useH265: Boolean = true,
    val videoCodec: String = MimeTypes.VIDEO_H265,
    val targetResolutionHeight: Int = 0, // 0 means original
    val targetFps: Int = 0, // 0 means original
    val audioBitrateLocked: Boolean = false,
    val targetResolutionLocked: Boolean = false,
    val targetFpsLocked: Boolean = false,
    val extraSizeCushion: Boolean = false,
    
    val totalSavedBytes: Long = 0L,
    
    val supportedCodecs: List<String> = emptyList(),
    val appInfoVersion: String = BuildConfig.VERSION_NAME,
    val showWhatsNewDialog: Boolean = false,
    val showBitrate: Boolean = false,
    val useMbps: Boolean = false,
    val showStorageSaved: Boolean = true,
    val showTargetSizePreset: Boolean = true,
    val videoPickerMode: VideoPickerMode = VideoPickerMode.GALLERY_APP,
    val autoSaveToPhotos: Boolean = false,
    val customOutputTreeUri: String? = null,
    val customOutputFolderName: String? = null,
    /**
     * 成品是否按原名覆盖了**源视频本身**。
     *
     * 为 true 时源文件已经不存在（位置被成品占用了），
     * 「删除原视频」按钮必须隐藏 —— 否则删掉的是刚存好的成品。
     */
    val outputOverwroteSource: Boolean = false,
    val hasShared: Boolean = false,
    val removeAudio: Boolean = false,
    val audioBitrate: Int = 128_000,
    val audioVolume: Float = 1.0f,
    val warnings: List<String> = emptyList(),
    val allCodecsEnabled: Boolean = false,
    val allCodecsUnlocked: Boolean = false,
    val highPresetConfig: QualityPresetConfig = QualityPresetConfig(resolutionShortSide = 0, targetFps = 0, sizeRatio = 0.7f, audioBitrate = 320_000),
    val mediumPresetConfig: QualityPresetConfig = QualityPresetConfig(resolutionShortSide = 1080, targetFps = 30, sizeRatio = 0.4f, audioBitrate = 192_000),
    val lowPresetConfig: QualityPresetConfig = QualityPresetConfig(resolutionShortSide = 720, targetFps = 30, sizeRatio = 0.2f, audioBitrate = 128_000),
    val targetSizePresets: List<TargetSizePreset> = defaultTargetSizePresets,
    val defaultVideoConfig: DefaultVideoConfig = DefaultVideoConfig(),
    val defaultAudioConfig: DefaultAudioConfig = DefaultAudioConfig(),
    val filenameSegments: List<FilenameSegment> = listOf(
        FilenameSegment.Text(""),
        FilenameSegment.Token("original_name"),
        FilenameSegment.Text(""),
        FilenameSegment.Token("compressed"),
        FilenameSegment.Text("")
    ),

    // Batch compression
    val batchItems: List<BatchItem> = emptyList(),
    val batchActive: Boolean = false,
    val batchIndex: Int = -1,
    val batchSummary: BatchSummary? = null,
    val batchOverallProgress: Float = 0f,
    val batchDestinationLabel: String? = null,
    /** 启动时发现上次进程中断留下的批量队列快照，界面提示恢复/丢弃（A2）。 */
    val hasInterruptedBatch: Boolean = false,

    // Save pre-flight (A3/A4)
    /** 保存前容量预检结论；非空时界面弹「空间可能不足」对话框。 */
    val diskSpaceWarning: DiskSpaceWarning? = null,
    /** 保存前目标名预检；需要确认（覆盖同名/另存唯一名）时界面弹确认框。 */
    val saveTargetPreview: SaveTargetPreview? = null,
    /**
     * 预检时解析出的目标名。
     *
     * 含 `time`/`random` token 的模板每次求值都不同，预检与真正保存必须用同一个
     * 名字，否则确认框里的「将保存为 X / 会覆盖 X」是错的。
     */
    val saveRequestedName: String? = null,
    /** 最近一次成功保存的成品/目录 URI，结果页据此提供播放与定位（A5）。 */
    val savedOutputUri: String? = null,
    val savedOutputLocationUri: String? = null,

    // Recovery / history (A1/A5)
    /** `files/unsaved_batch/` 中「编码完成但保存失败」的成品索引。 */
    val unsavedOutputs: List<UnsavedOutputRecord> = emptyList(),
    /** 最近若干次保存尝试（含失败），设置页展示并可再次打开/定位。 */
    val exportHistory: List<ExportHistoryEntry> = emptyList(),
    /** 成品记录页的一次性提示（重试保存结果、文件已丢失等）。 */
    val recordsMessage: String? = null,
    /** 删除原视频确认框里展示的源目录（B4），解析失败为 null。 */
    val sourceLocationLabel: String? = null,

    // Hardware / performance
    val performanceMode: PerformanceMode = PerformanceMode.AUTO,
    val deviceProfile: DeviceProfile? = null
) {
    val batchFinishedCount: Int
        get() = batchItems.count { it.status.isFinished }

    val batchHasPending: Boolean
        get() = batchItems.any { it.status == BatchItemStatus.PENDING || it.status == BatchItemStatus.FAILED }

    val batchIsRunning: Boolean
        get() = batchActive && batchItems.any { it.status.isRunning }

    /** Index of the item currently being processed, or -1. */
    val batchCurrentItemIndex: Int
        get() = batchItems.indexOfFirst { it.status.isRunning }

    val batchCurrentItem: BatchItem?
        get() = batchItems.getOrNull(batchCurrentItemIndex)
    /** Short side -> output height, honouring portrait sources and never upscaling. */
    fun heightForShortSide(shortSide: Int): Int {
        if (originalWidth <= 0 || originalHeight <= 0) return originalHeight
        // A target "short side" is a cap, not a request to enlarge. Without this
        // clamp a 720x1280 portrait video sent through the 1080p preset became
        // 1080x1920 (upscaled, slower and larger) instead of staying at 1280.
        val cappedShortSide = minOf(shortSide, minOf(originalWidth, originalHeight))
        return if (originalHeight > originalWidth) {
            ((cappedShortSide.toLong() * originalHeight + originalWidth - 1) / originalWidth).toInt()
        } else {
            cappedShortSide
        }
    }

    /** Output height -> short side, honouring portrait sources. */
    fun shortSideForHeight(height: Int): Int {
        if (originalWidth <= 0 || originalHeight <= 0) return height
        return if (originalHeight > originalWidth) {
            (height.toLong() * originalWidth / originalHeight).toInt()
        } else {
            height
        }
    }

    val targetSizeWarning: Boolean
        get() {
            val cushionRatio = if (extraSizeCushion) (0.88f / 0.96f) else 1.0f
            return durationMs > 0 && (targetSizeMb * cushionRatio) < minimumSizeMb
        }

    /** Returns the settings autoAdjust would choose if user locks were released. */
    fun suggestedForTarget(): CompressorUiState {
        var suggestion = copy(
            audioBitrateLocked = false,
            targetResolutionLocked = false,
            targetFpsLocked = false
        )

        // Dropping to 30fps often preserves more spatial detail than dropping
        // to the next resolution tier, especially for portrait video.
        val currentFps = if (suggestion.targetFps > 0) suggestion.targetFps else suggestion.originalFps.toInt()
        if (currentFps > 30) {
            suggestion = suggestion.copy(targetFps = 30)
        }

        return suggestion.autoAdjust(targetSizeMb, lockAudioBitrate = false, allowUpward = false)
    }

    val minBitrate: Long
        get() {
            val isVertical = originalHeight > originalWidth
            val h = if (targetResolutionHeight > 0) targetResolutionHeight else originalHeight
            val effectiveShortSide = if (isVertical && originalWidth > 0 && originalHeight > 0) {
                (h.toLong() * originalWidth / originalHeight).toInt()
            } else {
                h
            }
            var base = when {
                effectiveShortSide >= 2160 -> 4_000_000L
                effectiveShortSide >= 1440 -> 2_500_000L
                effectiveShortSide >= 1080 -> 1_500_000L
                effectiveShortSide >= 720 -> 1_000_000L
                effectiveShortSide >= 480 -> 500_000L
                effectiveShortSide >= 360 -> 350_000L
                else -> 200_000L
            }
            
            if (videoCodec == MimeTypes.VIDEO_H265) {
                base = (base * 0.7).toLong()
            } else if (videoCodec == MimeTypes.VIDEO_AV1) {
                base = (base * 0.6).toLong()
            }
            
            val fpsVal = if (targetFps > 0) targetFps.toFloat() else originalFps
            val multiplier = when {
                fpsVal > 45 -> 1.5f
                fpsVal in 1f..25f -> 0.85f
                else -> 1.0f
            }
            return (base * multiplier).toLong()
        }

    val minimumSizeMb: Float
        get() {
            if (durationMs <= 0) return 0.1f
            val seconds = durationMs / 1000f
            val audioBits = if (removeAudio) 0f else {
                val rate = if (audioBitrate == 0) 256_000f else audioBitrate.toFloat()
                rate * seconds
            }
            val minBits = minBitrate * seconds
            val totalBits = minBits + audioBits
            val minMb = (totalBits / 8f) / (1024f * 1024f)
            return minMb
        }

    val estimatedSize: String
        get() = String.format(Locale.US, "%.1f MB", targetSizeMb)
    
    val targetBitrate: Int
        get() {
             val durationSec = if (durationMs > 0) durationMs / 1000.0 else 0.0
             if (durationSec <= 0) return 2_000_000
             
             // Target 96% of requested size as a safety cushion against hardware encoder bitrate overshoot,
             // or 88% if extra size cushion is enabled
             val cushionFactor = if (extraSizeCushion) 0.88 else 0.96
             val targetBits = targetSizeMb * 8 * 1024 * 1024 * cushionFactor
             
             val audioBits = if (removeAudio) 0.0 else {
                 val rate = if (audioBitrate == 0) 256_000.0 else audioBitrate.toDouble()
                 rate * durationSec
             }
             
             val overheadBits = (targetBits * 0.02) + (50 * 1024 * 8)
             
             var availableVideoBits = targetBits - audioBits - overheadBits
             
             availableVideoBits = availableVideoBits.coerceAtLeast(targetBits * 0.1) 
             
             val calculated = (availableVideoBits / durationSec).toLong()
             
             val original = if (originalBitrate > 0) originalBitrate.toLong() else Long.MAX_VALUE
             val final = calculated.coerceAtLeast(100_000L).coerceAtMost(original)
             return final.toInt()
        }

    val formattedBitrate: String
        get() {
            if (!showBitrate) return ""
            return if (useMbps) {
                String.format(Locale.US, "%.1f Mbps", targetBitrate / 1_000_000f)
            } else {
                "${targetBitrate / 1000} kbps"
            }
        }

    val formattedOriginalBitrate: String
        get() {
            if (!showBitrate) return ""
            if (originalBitrate <= 0) return ""
            return if (useMbps) {
                String.format(Locale.US, "%.1f Mbps", originalBitrate / 1_000_000f)
            } else {
                "${originalBitrate / 1000} kbps"
            }
        }
        
    val formattedTotalSaved: String
        get() = formatFileSize(totalSavedBytes)

    val formattedOriginalSize: String
        get() = formatFileSize(originalSize)
        
    val formattedCompressedSize: String
        get() = formatFileSize(compressedSize)
        
    val formattedCurrentOutputSize: String
        get() = formatFileSize(currentOutputSize)

    fun autoAdjust(targetMb: Float, lockAudioBitrate: Boolean = false, allowUpward: Boolean = true): CompressorUiState {
        // A configured audio bitrate above the source can never improve quality.
        // Clamp before any size maths so the UI selection and the export agree.
        var state = if (originalAudioBitrate > 0 && audioBitrate > originalAudioBitrate) {
            copy(audioBitrate = originalAudioBitrate)
        } else {
            this
        }
        val audioLocked = lockAudioBitrate || audioBitrateLocked
        val incomingAudioBitrate = audioBitrate
        var attempts = 0
        val maxAttempts = 20

        val durationSec = if (durationMs > 0) durationMs / 1000.0 else 1.0
        val cushionFactor = if (state.extraSizeCushion) 0.88f else 0.96f
        val effectiveTargetMb = targetMb * (cushionFactor / 0.96f)
        val targetBits = targetMb * 8 * 1024 * 1024 * cushionFactor

        // Downward adjustment (Reduce quality to fit target)
        while (attempts < maxAttempts) {
            attempts++
            
            val audioTooHeavy = !audioLocked && !state.removeAudio && (state.audioBitrate * durationSec > targetBits * 0.35)
            val needsReduction = state.minimumSizeMb > effectiveTargetMb || audioTooHeavy
            if (!needsReduction) break
            
            if (!audioLocked) {
                // 1. Reduce Audio Bitrate to 128k
                if (state.audioBitrate > 128_000) {
                    state = state.copy(audioBitrate = 128_000)
                    continue
                }
            }

            // Prefer reducing framerate over spatial resolution.
            val effectiveFps = if (state.targetFps > 0) state.targetFps else state.originalFps.toInt()

            // 2. Reduce FPS to 30 if higher
            if (!targetFpsLocked && effectiveFps > 30) {
                state = state.copy(targetFps = 30)
                continue
            }

            // 3. Reduce Resolution
            val currentH = if (state.targetResolutionHeight > 0) state.targetResolutionHeight else state.originalHeight
            val currentShortSide = shortSideForHeight(currentH)
            val newShortSide = when {
                currentShortSide > 2160 -> 2160
                currentShortSide > 1440 -> 1440
                currentShortSide > 1080 -> 1080
                currentShortSide > 720 -> 720
                currentShortSide > 480 -> 480
                currentShortSide > 360 -> 360
                else -> 240
            }
            val newH = heightForShortSide(newShortSide)
            
            if (!targetResolutionLocked && newH < currentH) {
                state = state.copy(targetResolutionHeight = newH)
                continue
            }

            if (!audioLocked) {
                // 4. Reduce Audio Bitrate to 96k if really needed (big gap or audio taking too much)
                if (state.audioBitrate > 96_000 && (state.minimumSizeMb > effectiveTargetMb * 1.5 || state.audioBitrate * durationSec > targetBits * 0.30)) {
                    state = state.copy(audioBitrate = 96_000)
                    continue
                }
            }

            // 5. Reduce FPS to 24 only after reaching the lowest resolution.
            if (!targetFpsLocked && effectiveFps > 24) {
                 state = state.copy(targetFps = 24)
                 continue
            }
             
             break 
        }

        // Upward adjustment (Increase quality if we have headroom)
        if (allowUpward) {
            attempts = 0
            while (attempts < maxAttempts) {
                attempts++
                var changed = false
            
            // 1. Try to increase Resolution 
            val currentH = if (state.targetResolutionHeight > 0) state.targetResolutionHeight else state.originalHeight
            val currentShortSide = shortSideForHeight(currentH)
            val originalShortSide = shortSideForHeight(state.originalHeight)
            if (!state.targetResolutionLocked && currentShortSide < originalShortSide) {
                val nextShortSide = when {
                    currentShortSide < 360 -> 360
                    currentShortSide < 480 -> 480
                    currentShortSide < 720 -> 720
                    currentShortSide < 1080 -> 1080
                    currentShortSide < 1440 -> 1440
                    currentShortSide < 2160 -> 2160
                    else -> originalShortSide
                }.coerceAtMost(originalShortSide)
                val nextH = heightForShortSide(nextShortSide)

                val useOriginal = nextShortSide >= originalShortSide
                val testState = state.copy(targetResolutionHeight = if (useOriginal) 0 else nextH) 
                
                if (testState.minimumSizeMb <= effectiveTargetMb) {
                    state = testState
                    changed = true
                    continue
                }
            }
            
            // 2. Try to increase FPS (prefer preserving bits per frame unless resolution is restored)
            val currentShort = shortSideForHeight(if (state.targetResolutionHeight > 0) state.targetResolutionHeight else state.originalHeight)
            val origShort = shortSideForHeight(state.originalHeight)
            val maxAllowedFps = if (currentShort < origShort) minOf(30, state.originalFps.toInt()) else state.originalFps.toInt()
            val currentFps = if (state.targetFps > 0) state.targetFps else state.originalFps.toInt()
            if (!state.targetFpsLocked && currentFps < maxAllowedFps) {
                 val nextFps = if (currentFps < 30) minOf(30, maxAllowedFps) else maxAllowedFps
                 val useOriginal = nextFps >= state.originalFps.toInt()
                 val testState = state.copy(targetFps = if (useOriginal) 0 else nextFps)
                 
                 if (testState.minimumSizeMb <= effectiveTargetMb) {
                    state = testState
                    changed = true
                    continue
                 }
            }
            
             if (!audioLocked) {
                 // 3. Try to increase Audio Bitrate (never above the value entering this adjustment,
                 // and never above the source bitrate — re-encoding 96k audio at 320k only wastes
                 // the size budget and can push the video resolution down).
                 val maxAudio = when {
                     incomingAudioBitrate > 0 -> incomingAudioBitrate
                     state.originalAudioBitrate > 0 -> state.originalAudioBitrate
                     else -> 320_000
                 }.let { requested ->
                     if (state.originalAudioBitrate > 0) minOf(requested, state.originalAudioBitrate)
                     else requested
                 }
                 if (state.audioBitrate < maxAudio) {
                     val nextAudio = when {
                         state.audioBitrate < 96_000 -> 96_000
                         state.audioBitrate < 128_000 -> 128_000
                         state.audioBitrate < 192_000 -> 192_000
                         state.audioBitrate < 320_000 -> 320_000
                         else -> maxAudio
                     }.coerceAtMost(maxAudio)
                     
                     val testState = state.copy(audioBitrate = nextAudio)
                     if (testState.minimumSizeMb <= effectiveTargetMb) {
                         state = testState
                         changed = true
                         continue
                     }
                 }
             }

            if (!changed) break
            }
        }

        return state
    }
}
