package compress.joshattic.us.viewmodel

import android.app.Application
import android.media.MediaCodecList
import androidx.media3.common.MimeTypes
import androidx.test.core.app.ApplicationProvider
import compress.joshattic.us.model.CompressorUiState
import compress.joshattic.us.model.DefaultAudioConfig
import compress.joshattic.us.model.DefaultVideoConfig
import compress.joshattic.us.model.FilenameSegment
import compress.joshattic.us.model.QualityPreset
import compress.joshattic.us.model.QualityPresetConfig
import compress.joshattic.us.model.VideoPickerMode
import compress.joshattic.us.storage.MediaSaver
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CompressorViewModelTest {

    private lateinit var viewModel: CompressorViewModel
    private val application: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setup() {
        viewModel = CompressorViewModel(application)
    }

    @Test
    fun staleExportCallbacksAreRejectedAfterCancel() {
        // 回归（N1）：取消导出后 Media3 仍可能回调 onError/onCompleted。回调必须
        // 先过令牌守卫，否则取消会被写成「压缩失败」，批量里还会污染下一条的状态。
        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val tokenField = CompressorViewModel::class.java
            .getDeclaredField("exportToken").apply { isAccessible = true }
        val token = tokenField.getInt(viewModel)
        assertTrue(viewModel.isCurrentExport(token, done))

        viewModel.cancelCompression()
        assertFalse("取消后旧回调必须被忽略", viewModel.isCurrentExport(token, done))

        val currentToken = tokenField.getInt(viewModel)
        assertTrue("当前导出仍应接收回调", viewModel.isCurrentExport(currentToken, done))

        done.complete(true)
        assertFalse("已完成的导出不再接收迟到回调", viewModel.isCurrentExport(currentToken, done))
    }

    @Test
    fun savingsDeltaOnlyCountsConfirmedSaveAndReplacedOutputDelta() {
        // L3 回归：新成品按源大小计；覆盖同名旧成品只计「旧成品 → 新成品」差值，
        // 避免同一源视频每重压一次就把源→成品的节省重复累加。
        assertEquals(60L, savingsDeltaFor(originalBytes = 100L, resultBytes = 40L, replacedBytes = null))
        assertEquals(40L, savingsDeltaFor(originalBytes = 100L, resultBytes = 40L, replacedBytes = 80L))
        assertEquals(0L, savingsDeltaFor(originalBytes = 100L, resultBytes = 120L, replacedBytes = null))
        assertEquals(0L, savingsDeltaFor(originalBytes = 100L, resultBytes = 90L, replacedBytes = 40L))
        assertEquals(0L, savingsDeltaFor(originalBytes = 100L, resultBytes = 0L, replacedBytes = null))
        // 源大小未知但知道被删旧成品大小时，以旧成品为基线。
        assertEquals(40L, savingsDeltaFor(originalBytes = 0L, resultBytes = 40L, replacedBytes = 80L))
    }

    @Test
    fun recordSavedBytesUpdatesUiStateAndPreferences() {
        val before = viewModel.uiState.value.totalSavedBytes

        viewModel.recordSavedBytes(originalBytes = 100L, resultBytes = 40L, replacedBytes = null)
        assertEquals(before + 60L, viewModel.uiState.value.totalSavedBytes)
        val prefs = application.getSharedPreferences("compressor_prefs", android.content.Context.MODE_PRIVATE)
        assertEquals(before + 60L, prefs.getLong("total_saved_bytes", 0L))

        // 成品比基线大（压完反而更大）时不计入节省。
        viewModel.recordSavedBytes(originalBytes = 100L, resultBytes = 120L, replacedBytes = null)
        assertEquals(before + 60L, viewModel.uiState.value.totalSavedBytes)
    }

    @Test
    fun savePrefersResolvedMediaStoreRowOverPickerUri() {
        // N2 回归：照片选择器 URI 查不到 RELATIVE_PATH，必须优先把解析出的真实
        // MediaStore 行交给 MediaSaver，否则同名成品会永远另存为 _2/_3。
        val pickerUri = android.net.Uri.parse(
            "content://com.android.providers.media.photopicker/media/1000000001"
        )
        val mediaStoreUri = android.net.Uri.parse("content://media/external/video/media/42")

        assertEquals(
            mediaStoreUri,
            viewModel.saveSourceUri(
                CompressorUiState(selectedUri = pickerUri, originalMediaUri = mediaStoreUri)
            )
        )
        assertEquals(
            "解析不到 MediaStore 行时退回当前选择",
            pickerUri,
            viewModel.saveSourceUri(CompressorUiState(selectedUri = pickerUri))
        )
    }

    @Test
    fun saveErrorMentionsCustomFolderWhenTheFallbackAlsoFailed() {
        // Y1：自定义目录不可写 + 相册也失败时，不能只显示相册的错误原因。
        assertNull(viewModel.describeSaveError(MediaSaver.SaveResult(error = "No output stream")))
        assertEquals(
            "No output stream (Folder not writable)",
            viewModel.describeSaveError(
                MediaSaver.SaveResult(error = "No output stream", fallbackReason = "Folder not writable")
            )
        )
        assertEquals(
            "No output stream",
            viewModel.describeSaveError(
                MediaSaver.SaveResult(error = "No output stream", fallbackReason = "No output stream")
            )
        )
    }

    @Test
    fun testSerializeSegments() {
        val segments = listOf(
            FilenameSegment.Token("original_name"),
            FilenameSegment.Text("_"),
            FilenameSegment.Token("compressed")
        )
        val serialized = viewModel.serializeSegments(segments)
        assertEquals("token:original_name|text:_|token:compressed", serialized)
    }

    @Test
    fun testDeserializeSegments() {
        val raw = "token:original_name|text:_|token:compressed"
        val segments = viewModel.deserializeSegments(raw)
        
        // deserializeSegments calls normalizeSegments, which adds empty Text segments if needed
        // Based on the code, it adds Text segments around tokens if they are not there.
        // Actually, normalizeSegments in the code:
        // result.add(FilenameSegment.Text(currentText))
        // result.add(seg)
        // ...
        // result.add(FilenameSegment.Text(currentText))
        
        assertTrue(segments.any { it is FilenameSegment.Token && it.key == "original_name" })
        assertTrue(segments.any { it is FilenameSegment.Text && it.value == "_" })
        assertTrue(segments.any { it is FilenameSegment.Token && it.key == "compressed" })
    }

    @Test
    fun testNormalizeSegments() {
        val input = listOf(
            FilenameSegment.Text("a"),
            FilenameSegment.Text("b"),
            FilenameSegment.Token("t1"),
            FilenameSegment.Text("c")
        )
        val normalized = viewModel.normalizeSegments(input)
        
        // Expected: Text("ab"), Token("t1"), Text("c")
        assertEquals(3, normalized.size)
        assertEquals("ab", (normalized[0] as FilenameSegment.Text).value)
        assertEquals("t1", (normalized[1] as FilenameSegment.Token).key)
        assertEquals("c", (normalized[2] as FilenameSegment.Text).value)
    }

    @Test
    fun testApplyPreset_High() {
        viewModel.applyPreset(QualityPreset.HIGH)
        val state = viewModel.uiState.value
        assertEquals(QualityPreset.HIGH, state.activePreset)
        assertTrue(state.targetResolutionLocked)
        assertTrue(state.targetFpsLocked)
        assertTrue(state.audioBitrateLocked)
    }

    @Test
    fun testApplyPreset_Medium() {
        viewModel.applyPreset(QualityPreset.MEDIUM)
        val state = viewModel.uiState.value
        assertEquals(QualityPreset.MEDIUM, state.activePreset)
    }

    @Test
    fun testApplyPreset_Low() {
        viewModel.applyPreset(QualityPreset.LOW)
        val state = viewModel.uiState.value
        assertEquals(QualityPreset.LOW, state.activePreset)
    }

    @Test
    fun testDefaultPresetDefaultsToCustom() {
        assertEquals(QualityPreset.CUSTOM, viewModel.uiState.value.defaultPreset)
    }

    @Test
    fun testSetDefaultPresetPersists() {
        viewModel.setDefaultPreset(QualityPreset.MEDIUM)
        assertEquals(QualityPreset.MEDIUM, viewModel.uiState.value.defaultPreset)

        val reloaded = CompressorViewModel(application)
        assertEquals(QualityPreset.MEDIUM, reloaded.uiState.value.defaultPreset)
    }

    @Test
    fun testResetKeepsDefaultPreset() {
        viewModel.setDefaultPreset(QualityPreset.LOW)
        viewModel.reset()
        assertEquals(QualityPreset.LOW, viewModel.uiState.value.defaultPreset)
    }

    @Test
    fun testResetKeepsFilenamePattern() {
        val pattern = listOf(
            FilenameSegment.Token("original_name"),
            FilenameSegment.Text("-final"),
            FilenameSegment.Token("date")
        )
        viewModel.updateFilenameSegments(pattern)
        val normalizedPattern = viewModel.uiState.value.filenameSegments

        viewModel.reset()

        assertEquals(normalizedPattern, viewModel.uiState.value.filenameSegments)
    }

    @Test
    fun testResetKeepsExtraSizeCushion() {
        if (!viewModel.uiState.value.extraSizeCushion) {
            viewModel.toggleExtraSizeCushion()
        }

        viewModel.reset()

        assertTrue(viewModel.uiState.value.extraSizeCushion)
    }

    @Test
    fun testResetKeepsAllPersistentSettings() {
        viewModel.toggleShowBitrate()
        viewModel.toggleBitrateUnit()
        viewModel.toggleShowStorageSaved()
        viewModel.toggleShowTargetSizePreset()
        viewModel.toggleAutoSaveToPhotos()
        viewModel.toggleExtraSizeCushion()
        viewModel.setDefaultPreset(QualityPreset.HIGH)
        viewModel.updateHighPresetConfig(
            QualityPresetConfig(
                resolutionShortSide = 1440,
                targetFps = 60,
                sizeRatio = 0.65f,
                audioBitrate = 256_000,
                label = "Custom High"
            )
        )
        viewModel.updateMediumPresetConfig(
            QualityPresetConfig(
                resolutionShortSide = 900,
                targetFps = 24,
                sizeRatio = 0.35f,
                audioBitrate = 160_000,
                label = "Custom Medium"
            )
        )
        viewModel.updateLowPresetConfig(
            QualityPresetConfig(
                resolutionShortSide = 540,
                targetFps = 24,
                sizeRatio = 0.18f,
                audioBitrate = 96_000,
                label = "Custom Low"
            )
        )
        viewModel.updateDefaultVideoConfig(
            DefaultVideoConfig(
                defaultVideoCodec = MimeTypes.VIDEO_H264,
                defaultTargetResolutionHeight = 720,
                defaultTargetFps = 30,
                defaultSizeRatio = 0.5f
            )
        )
        viewModel.updateDefaultAudioConfig(
            DefaultAudioConfig(
                defaultAudioBitrate = 96_000,
                defaultRemoveAudio = true,
                defaultAudioVolume = 0.75f
            )
        )
        viewModel.updateFilenameSegments(
            listOf(
                FilenameSegment.Token("original_name"),
                FilenameSegment.Text("-saved"),
                FilenameSegment.Token("date")
            )
        )
        val customTargetPresetLabel = "Custom test preset"
        viewModel.addTargetSizePreset(customTargetPresetLabel, 17f)

        val beforeReset = viewModel.uiState.value
        viewModel.reset()
        val afterReset = viewModel.uiState.value

        assertEquals(beforeReset.totalSavedBytes, afterReset.totalSavedBytes)
        assertEquals(beforeReset.showBitrate, afterReset.showBitrate)
        assertEquals(beforeReset.useMbps, afterReset.useMbps)
        assertEquals(beforeReset.showStorageSaved, afterReset.showStorageSaved)
        assertEquals(beforeReset.showTargetSizePreset, afterReset.showTargetSizePreset)
        assertEquals(beforeReset.extraSizeCushion, afterReset.extraSizeCushion)
        assertEquals(beforeReset.autoSaveToPhotos, afterReset.autoSaveToPhotos)
        assertEquals(beforeReset.customOutputTreeUri, afterReset.customOutputTreeUri)
        assertEquals(beforeReset.customOutputFolderName, afterReset.customOutputFolderName)
        assertEquals(beforeReset.defaultPreset, afterReset.defaultPreset)
        assertEquals(beforeReset.highPresetConfig, afterReset.highPresetConfig)
        assertEquals(beforeReset.mediumPresetConfig, afterReset.mediumPresetConfig)
        assertEquals(beforeReset.lowPresetConfig, afterReset.lowPresetConfig)
        assertEquals(beforeReset.targetSizePresets, afterReset.targetSizePresets)
        assertEquals(beforeReset.defaultVideoConfig, afterReset.defaultVideoConfig)
        assertEquals(beforeReset.defaultAudioConfig, afterReset.defaultAudioConfig)
        assertEquals(beforeReset.filenameSegments, afterReset.filenameSegments)
        assertEquals(beforeReset.allCodecsEnabled, afterReset.allCodecsEnabled)
        assertEquals(beforeReset.allCodecsUnlocked, afterReset.allCodecsUnlocked)
    }

    @Test
    fun testSetTargetSize() {
        viewModel.setTargetSize(25f)
        assertEquals(25f, viewModel.uiState.value.targetSizeMb, 0.01f)
        assertEquals(QualityPreset.CUSTOM, viewModel.uiState.value.activePreset)
    }

    @Test
    fun testSelectTargetSizePreset_clearsPresetLocks() {
        viewModel.applyPreset(QualityPreset.HIGH)
        assertTrue(viewModel.uiState.value.targetResolutionLocked)
        assertTrue(viewModel.uiState.value.targetFpsLocked)
        assertTrue(viewModel.uiState.value.audioBitrateLocked)

        viewModel.selectTargetSizePreset(20f)
        val state = viewModel.uiState.value
        assertEquals(20f, state.targetSizeMb, 0.01f)
        assertEquals(QualityPreset.CUSTOM, state.activePreset)
        assertFalse(state.targetResolutionLocked)
        assertFalse(state.targetFpsLocked)
        assertFalse(state.audioBitrateLocked)
    }

    @Test
    fun testSetTargetSize_clearsPresetLocksWhenComingFromPreset() {
        viewModel.applyPreset(QualityPreset.HIGH)
        assertTrue(viewModel.uiState.value.targetResolutionLocked)

        viewModel.setTargetSize(15f)
        val state = viewModel.uiState.value
        assertEquals(15f, state.targetSizeMb, 0.01f)
        assertEquals(QualityPreset.CUSTOM, state.activePreset)
        assertFalse(state.targetResolutionLocked)
    }

    @Test
    fun testSetTargetSizePreview_updatesTargetSizeAndRunsAutoAdjust() {
        viewModel.applyPreset(QualityPreset.HIGH)
        assertTrue(viewModel.uiState.value.targetResolutionLocked)

        viewModel.setTargetSizePreview(10f)
        val state = viewModel.uiState.value
        assertEquals(10f, state.targetSizeMb, 0.01f)
        assertEquals(QualityPreset.CUSTOM, state.activePreset)
        assertFalse(state.targetResolutionLocked)
    }

    @Test
    fun testSetVideoCodec() {
        viewModel.setVideoCodec(MimeTypes.VIDEO_H264)
        assertEquals(MimeTypes.VIDEO_H264, viewModel.uiState.value.videoCodec)
        assertFalse(viewModel.uiState.value.useH265)
        assertEquals(QualityPreset.CUSTOM, viewModel.uiState.value.activePreset)
    }

    @Test
    fun dolbyVisionWithoutAdvertisedDecoderReachesOutputPlanning() {
        val error = planWithNoAdvertisedCodecs(MimeTypes.VIDEO_DOLBY_VISION)
        assertTrue(error.startsWith("This device can't encode"))
    }

    @Test
    fun unsupportedHevcStillReportsDecoderFailure() {
        val error = planWithNoAdvertisedCodecs(MimeTypes.VIDEO_H265)
        assertEquals(
            application.getString(
                compress.joshattic.us.R.string.error_decoder_config_unsupported_details,
                3840, 2160, 60f, "hevc"
            ),
            error
        )
    }

    private fun planWithNoAdvertisedCodecs(sourceMime: String): String {
        // With no advertised decoders, Dolby Vision should still reach output
        // planning so Media3 can later validate the profile and try HEVC fallback.
        assertTrue(MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.isEmpty())
        val videoInfoClass = CompressorViewModel::class.java.declaredClasses
            .single { it.simpleName == "VideoTrackInfo" }
        val videoInfo = videoInfoClass.getDeclaredConstructor(
            String::class.java, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Float::class.javaPrimitiveType
        ).apply { isAccessible = true }.newInstance(sourceMime, 3840, 2160, 60f)
        val probeClass = CompressorViewModel::class.java.declaredClasses
            .single { it.simpleName == "TrackProbe" }
        // TrackProbe 现在多一个 probeSucceeded 参数（区分「探测失败」与「确实无音轨」），
        // 反射必须按完整签名构造。
        val probe = probeClass.getDeclaredConstructor(
            videoInfoClass, String::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }.newInstance(videoInfo, null, 0, -1, true)
        val method = CompressorViewModel::class.java.getDeclaredMethod(
            "buildCompressionPlan", probeClass, CompressorUiState::class.java
        ).apply { isAccessible = true }
        val state = CompressorUiState(
            originalVideoMime = sourceMime, originalWidth = 3840,
            originalHeight = 2160, originalFps = 60f,
            targetResolutionHeight = 2160, targetFps = 0
        )
        val plan = method.invoke(viewModel, probe, state)
        return plan.javaClass.getDeclaredMethod("getBlockingError")
            .apply { isAccessible = true }.invoke(plan) as String
    }

    @Test
    fun testProbeFailureDoesNotDropAudio() {
        // 回归：探测失败曾被当成「确实没有音轨」，导出因此 setRemoveAudio(true)，
        // 成品能播但没有声音 —— 用户看到的就是「随机丢声」。
        val probeClass = CompressorViewModel::class.java.declaredClasses
            .single { it.simpleName == "TrackProbe" }
        val ctor = probeClass.getDeclaredConstructor(
            CompressorViewModel::class.java.declaredClasses
                .single { it.simpleName == "VideoTrackInfo" },
            String::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }

        // 探测失败（没有 video / audio，probeSucceeded=false）→ 必须按「可能有音频」处理。
        val failed = ctor.newInstance(null, null, 0, -1, false)
        val shouldCarry = probeClass.getDeclaredMethod("getShouldCarryAudio")
            .apply { isAccessible = true }.invoke(failed) as Boolean
        assertTrue("探测失败时必须保留音频", shouldCarry)

        // 探测成功且确实没有音轨 → 才允许移除音频。
        val noAudio = ctor.newInstance(null, null, 0, -1, true)
        val shouldCarry2 = probeClass.getDeclaredMethod("getShouldCarryAudio")
            .apply { isAccessible = true }.invoke(noAudio) as Boolean
        assertFalse("确认无音轨时才可移除音频", shouldCarry2)
    }

    @Test
    fun testCompressedOutputFileName() {        val state = CompressorUiState(
            originalName = "myvideo.mp4",
            targetResolutionHeight = 720,
            targetFps = 30,
            videoCodec = MimeTypes.VIDEO_H264,
            filenameSegments = listOf(
                FilenameSegment.Token("original_name"),
                FilenameSegment.Text("_"),
                FilenameSegment.Token("resolution"),
                FilenameSegment.Text("_"),
                FilenameSegment.Token("compressed")
            )
        )
        val fileName = viewModel.compressedOutputFileName(state)
        assertEquals("myvideo_720p_Compressed.mp4", fileName)
    }

    @Test
    fun testCreateMediaItemSequence_withAudio() {
        val mediaItem = androidx.media3.common.MediaItem.fromUri("file:///test.mp4")
        val editedMediaItem = androidx.media3.transformer.EditedMediaItem.Builder(mediaItem).build()
        val sequence = viewModel.createMediaItemSequence(editedMediaItem, shouldIncludeAudio = true)
        assertNotNull(sequence)
        assertEquals(1, sequence.editedMediaItems.size)
    }

    @Test
    fun testCreateMediaItemSequence_withoutAudio() {
        val mediaItem = androidx.media3.common.MediaItem.fromUri("file:///test.mp4")
        val editedMediaItem = androidx.media3.transformer.EditedMediaItem.Builder(mediaItem)
            .setRemoveAudio(true)
            .build()
        val sequence = viewModel.createMediaItemSequence(editedMediaItem, shouldIncludeAudio = false)
        assertNotNull(sequence)
        assertEquals(1, sequence.editedMediaItems.size)
    }
    @Test
    fun testToggleExtraSizeCushion() {
        assertFalse(viewModel.uiState.value.extraSizeCushion)
        viewModel.toggleExtraSizeCushion()
        assertTrue(viewModel.uiState.value.extraSizeCushion)

        val prefs = application.getSharedPreferences("compressor_prefs", android.content.Context.MODE_PRIVATE)
        assertTrue(prefs.getBoolean("extra_size_cushion", false))

        viewModel.toggleExtraSizeCushion()
        assertFalse(viewModel.uiState.value.extraSizeCushion)
        assertFalse(prefs.getBoolean("extra_size_cushion", false))
    }

    @Test
    fun testDeleteOriginalVideoState() {
        assertFalse(viewModel.uiState.value.isOriginalDeleted)
        assertFalse(viewModel.uiState.value.isDeletingOriginal)
        assertNull(viewModel.uiState.value.deleteOriginalError)

        viewModel.onOriginalDeleted()
        assertTrue(viewModel.uiState.value.isOriginalDeleted)
        assertFalse(viewModel.uiState.value.isDeletingOriginal)

        viewModel.onDeleteConsentFailed("User denied")
        assertEquals("User denied", viewModel.uiState.value.deleteOriginalError)
        assertFalse(viewModel.uiState.value.isDeletingOriginal)

        viewModel.clearDeleteOriginalError()
        assertNull(viewModel.uiState.value.deleteOriginalError)

        viewModel.reset()
        assertFalse(viewModel.uiState.value.isOriginalDeleted)
        assertFalse(viewModel.uiState.value.isDeletingOriginal)
        assertNull(viewModel.uiState.value.deleteOriginalError)
    }

    @Test
    fun applyPreset_keepsDefaultMuteAndClampsSourceAudioRate() {
        val initial = viewModel.uiState.value.copy(
            originalWidth = 720,
            originalHeight = 1280,
            originalSize = 20L * 1024 * 1024,
            originalAudioBitrate = 96_000,
            audioBitrate = 128_000,
            removeAudio = true
        )
        val stateField = CompressorViewModel::class.java.getDeclaredField("_uiState").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val stateFlow = stateField.get(viewModel) as kotlinx.coroutines.flow.MutableStateFlow<CompressorUiState>
        stateFlow.value = initial

        viewModel.applyPreset(QualityPreset.HIGH)
        val result = viewModel.uiState.value

        assertTrue("Quality presets must not override the user's mute choice", result.removeAudio)
        assertEquals(96_000, result.audioBitrate)
        assertEquals(1280, result.targetResolutionHeight)
    }

    @Test
    fun testVideoPickerMode() {
        // Default is the built-in browser (no system picker / HyperOS secure access).
        assertEquals(VideoPickerMode.FILE_BROWSER, viewModel.uiState.value.videoPickerMode)
        viewModel.setVideoPickerMode(VideoPickerMode.PHOTO_PICKER)
        assertEquals(VideoPickerMode.PHOTO_PICKER, viewModel.uiState.value.videoPickerMode)

        val prefs = application.getSharedPreferences("compressor_prefs", android.content.Context.MODE_PRIVATE)
        assertEquals("PHOTO_PICKER", prefs.getString("video_picker_mode", null))

        // Create new ViewModel instance to test loading from preferences
        val newViewModel = CompressorViewModel(application)
        assertEquals(VideoPickerMode.PHOTO_PICKER, newViewModel.uiState.value.videoPickerMode)
    }
}
