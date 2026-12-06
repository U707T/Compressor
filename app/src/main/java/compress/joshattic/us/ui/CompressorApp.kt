package compress.joshattic.us.ui

import compress.joshattic.us.ui.components.WhatsNewDialog
import compress.joshattic.us.model.VideoPickerMode
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import compress.joshattic.us.utils.hasVideoPermission
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import compress.joshattic.us.R
import compress.joshattic.us.model.BatchLimits
import compress.joshattic.us.ui.components.MediaOpenActions
import compress.joshattic.us.ui.screens.BatchScreen
import compress.joshattic.us.ui.screens.FileBrowserScreen
import compress.joshattic.us.ui.screens.CompressionFailedScreen
import compress.joshattic.us.ui.screens.CompressingScreen
import compress.joshattic.us.ui.screens.ConfigScreen
import compress.joshattic.us.ui.screens.EmptyScreen
import compress.joshattic.us.ui.screens.ResultScreen
import compress.joshattic.us.ui.screens.settings.AboutScreen
import compress.joshattic.us.ui.screens.settings.DisplaySettingsScreen
import compress.joshattic.us.ui.screens.settings.LicensesScreen
import compress.joshattic.us.ui.screens.settings.PerformanceScreen
import compress.joshattic.us.ui.screens.settings.RecordsScreen
import compress.joshattic.us.ui.screens.settings.SettingsScreen
import compress.joshattic.us.utils.DiskSpacePurpose
import compress.joshattic.us.utils.ExpressiveSpatialSpring
import compress.joshattic.us.utils.formatFileSize
import compress.joshattic.us.viewmodel.CompressorViewModel
import java.io.File
import kotlinx.coroutines.CancellationException

enum class SettingsDestination {
    MAIN, ABOUT, DISPLAY, PRESETS, VIDEO, AUDIO, PERFORMANCE, LICENSES, RECORDS
}

/** Which picker flow the built-in file browser was opened for. */
private enum class FileBrowserRequest { SINGLE, BATCH }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompressorApp(viewModel: CompressorViewModel) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val window = (context as? ComponentActivity)?.window

    var forceShowResult by remember { mutableStateOf(false) }
    var currentSettingsDestination by remember { mutableStateOf<SettingsDestination?>(null) }
    var fileBrowserRequest by remember { mutableStateOf<FileBrowserRequest?>(null) }
    // 下一次批量选择是「继续添加」还是「替换」：由 onAddMore 置位，选择器回调消费后复位。
    var appendNextBatchPick by remember { mutableStateOf(false) }
    
    // Reset forceShowResult when we leave the result screen
    LaunchedEffect(state.compressedUri) {
        if (state.compressedUri == null) {
            forceShowResult = false
        }
    }

    val shareVideoTitle = stringResource(R.string.share_video_title)
    val shareErrorTemplate = stringResource(R.string.share_error)

    DisposableEffect(Unit) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val isSettingsOpen = currentSettingsDestination != null
    val canHandleBack = fileBrowserRequest != null || isSettingsOpen ||
        state.selectedUri != null || state.batchItems.isNotEmpty()

    // Predictive back gesture progress (0f..1f) for in-app navigation previews.
    var backGestureProgress by remember { mutableFloatStateOf(0f) }
    var backGestureActive by remember { mutableStateOf(false) }
    var backSwipeEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    val predictiveBackProgress by animateFloatAsState(
        targetValue = backGestureProgress,
        animationSpec = if (backGestureActive) snap() else ExpressiveSpatialSpring,
        label = "predictiveBackProgress"
    )

    fun performBackNavigation() {
        if (fileBrowserRequest != null) {
            fileBrowserRequest = null
        } else if (isSettingsOpen) {
            if (currentSettingsDestination == SettingsDestination.MAIN) {
                currentSettingsDestination = null
            } else if (currentSettingsDestination == SettingsDestination.LICENSES) {
                currentSettingsDestination = SettingsDestination.ABOUT
            } else {
                currentSettingsDestination = SettingsDestination.MAIN
            }
        } else if (state.batchActive) {
            viewModel.cancelBatch()
        } else if (state.batchItems.isNotEmpty()) {
            viewModel.clearBatch()
        } else if (state.isCompressing) {
            viewModel.cancelCompression()
        } else {
            viewModel.reset()
        }
    }

    PredictiveBackHandler(enabled = canHandleBack) { progress ->
        backGestureActive = true
        try {
            progress.collect { backEvent ->
                backSwipeEdge = backEvent.swipeEdge
                backGestureProgress = backEvent.progress
            }
            // Gesture completed — commit navigation.
            backGestureProgress = 0f
            backGestureActive = false
            performBackNavigation()
        } catch (e: CancellationException) {
            // Gesture cancelled — spring back to the original state.
            backGestureActive = false
            backGestureProgress = 0f
            throw e
        }
    }
    
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            viewModel.updateSelectedUri(context, uri)
        }
    }

    // 系统照片选择器的条数上限由平台决定（AndroidX 会在组合期校验），
    // 队列本身不再限条数，两者不能混用同一个常量。
    val pickerMaxItems = remember { BatchLimits.pickerMaxItems() }
    val pickMultipleMedia = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(pickerMaxItems)
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.prepareBatch(context, uris, append = appendNextBatchPick)
            appendNextBatchPick = false
        }
    }

    val batchGalleryPickLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uris = mutableListOf<Uri>()
            result.data?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            }
            result.data?.data?.let { uris.add(it) }
            if (uris.isNotEmpty()) {
                viewModel.prepareBatch(context, uris, append = appendNextBatchPick)
                appendNextBatchPick = false
            }
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* The foreground service still runs without the notification. */ }

    fun launchBatchPicker() {
        when (state.videoPickerMode) {
            // Handled by the built-in browser; kept for exhaustiveness.
            VideoPickerMode.FILE_BROWSER -> Unit
            VideoPickerMode.PHOTO_PICKER -> pickMultipleMedia.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
            )
            VideoPickerMode.GALLERY_APP -> {
                val multiIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "video/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                try {
                    batchGalleryPickLauncher.launch(
                        Intent.createChooser(
                            multiIntent,
                            context.getString(R.string.select_gallery_app)
                        )
                    )
                } catch (_: Exception) {
                    pickMultipleMedia.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                    )
                }
            }
        }
    }

    fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val videoPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    val whatsNewPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Permission request from What's New dialog finished
    }

    val galleryPickLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data
        if (uri != null) {
            viewModel.updateSelectedUri(context, uri)
        }
    }

    val deleteIntentSenderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.onOriginalDeleted()
        } else {
            viewModel.onDeleteConsentFailed()
        }
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        if (uri != null) {
            viewModel.saveToUri(context, uri)
        }
    }

    val openDocumentTreeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val saved = viewModel.setCustomOutputFolder(context, uri)
            if (!saved) {
                Toast.makeText(
                    context,
                    context.getString(R.string.error_output_folder),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
    
    fun shareVideo(uri: Uri?): Boolean {
        if (uri == null) return false
        val path = uri.path ?: return false
        return try {
            val file = File(path)
            val contentUri = FileProvider.getUriForFile(context, context.packageName + ".provider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, shareVideoTitle))
            true
        } catch (e: Exception) {
            Toast.makeText(context, shareErrorTemplate.format(e.message), Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** 播放成品：优先真实落盘 URI，未保存时退回到结果页里的临时成品（A5）。 */
    fun playSavedVideo(uriString: String?) {
        if (!MediaOpenActions.playVideo(context, uriString)) {
            Toast.makeText(
                context,
                context.getString(R.string.records_play_failed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** 打开成品所在目录；部分 ROM 没有能处理目录 Intent 的应用，降级 Toast（A5）。 */
    fun openSavedLocation(uriString: String?) {
        if (!MediaOpenActions.openLocation(context, uriString)) {
            Toast.makeText(
                context,
                context.getString(R.string.records_open_failed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                val p = predictiveBackProgress
                if (p > 0f) {
                    val scale = 1f - (0.08f * p)
                    scaleX = scale
                    scaleY = scale
                    // Slide slightly away from the edge the user swiped from.
                    val direction = if (backSwipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
                    translationX = direction * size.width * 0.08f * p
                    alpha = 1f - (0.12f * p)
                    shadowElevation = 8f * p
                    shape = RoundedCornerShape(28.dp * p)
                    clip = p > 0.01f
                }
            }
    ) {
        AnimatedContent(
            targetState = when {
                fileBrowserRequest != null -> "browser"
                currentSettingsDestination != null -> "settings"
                state.batchItems.isNotEmpty() -> "batch"
                state.isCompressing -> "compressing"
                else -> "main"
            },
            transitionSpec = {
                if (targetState == "settings" || targetState == "compressing" ||
                    targetState == "batch" || targetState == "browser"
                ) {
                    slideInVertically { h -> h } + fadeIn() togetherWith fadeOut()
                } else {
                    fadeIn() togetherWith slideOutVertically { h -> h }
                }
            },
            label = "TopLevelContent"
        ) { destination ->
            when (destination) {
                "browser" -> {
                    FileBrowserScreen(
                        isBatch = fileBrowserRequest == FileBrowserRequest.BATCH,
                        onPicked = { files ->
                            val request = fileBrowserRequest
                            fileBrowserRequest = null
                            if (files.isNotEmpty()) {
                                if (request == FileBrowserRequest.BATCH) {
                                    viewModel.prepareBatch(
                                        context,
                                        files.map { Uri.fromFile(it) },
                                        append = appendNextBatchPick,
                                    )
                                    appendNextBatchPick = false
                                } else {
                                    viewModel.updateSelectedUri(context, Uri.fromFile(files.first()))
                                }
                            }
                        },
                        onCancel = { fileBrowserRequest = null }
                    )
                }
                "batch" -> {
                    BatchScreen(
                        state = state,
                        onStart = {
                            requestNotificationPermissionIfNeeded()
                            viewModel.startBatchCompression(context)
                        },
                        onCancel = { viewModel.cancelBatch() },
                        onDismiss = {
                            if (state.batchActive) viewModel.cancelBatch() else viewModel.clearBatch()
                        },
                        onRemoveItem = { viewModel.removeBatchItem(it) },
                        onAddMore = if (!state.batchActive && state.batchSummary == null) {
                            {
                                // 「继续添加视频」= 追加，不能替换已有队列
                                appendNextBatchPick = true
                                if (state.videoPickerMode == VideoPickerMode.FILE_BROWSER) {
                                    fileBrowserRequest = FileBrowserRequest.BATCH
                                } else {
                                    launchBatchPicker()
                                }
                            }
                        } else {
                            null
                        },
                        onRetryFailed = { viewModel.retryBatchSave(context, it) },
                        onShareFailed = { path -> shareVideo(Uri.fromFile(File(path))) },
                        onPlaySaved = { playSavedVideo(it) },
                        onOpenSavedFolder = { openSavedLocation(it) },
                        onDismissError = { viewModel.clearError() }
                    )
                }
                "compressing" -> {
                    CompressingScreen(state = state, onCancel = { viewModel.cancelCompression() })
                }
                "settings" -> {
                    AnimatedContent(
                        targetState = currentSettingsDestination,
                        transitionSpec = {
                            if (targetState != SettingsDestination.MAIN) {
                                slideInHorizontally { w -> w } + fadeIn() togetherWith slideOutHorizontally { w -> -w } + fadeOut()
                            } else {
                                slideInHorizontally { w -> -w } + fadeIn() togetherWith slideOutHorizontally { w -> w } + fadeOut()
                            }
                        },
                        label = "SettingsFlow"
                    ) { settingsDest ->
                        when (settingsDest) {
                            SettingsDestination.MAIN -> SettingsScreen(
                                state = state,
                                onBack = { currentSettingsDestination = null },
                                onNavigateToAbout = { currentSettingsDestination = SettingsDestination.ABOUT },
                                onNavigateToDisplay = { currentSettingsDestination = SettingsDestination.DISPLAY },
                                onNavigateToPresets = { currentSettingsDestination = SettingsDestination.PRESETS },
                                onNavigateToVideo = { currentSettingsDestination = SettingsDestination.VIDEO },
                                onNavigateToAudio = { currentSettingsDestination = SettingsDestination.AUDIO },
                                onNavigateToPerformance = { currentSettingsDestination = SettingsDestination.PERFORMANCE },
                                onNavigateToRecords = { currentSettingsDestination = SettingsDestination.RECORDS }
                            )
                            SettingsDestination.ABOUT -> AboutScreen(
                                state = state,
                                onBack = { currentSettingsDestination = SettingsDestination.MAIN },
                                onEnableAllCodecs = { viewModel.enableAllCodecsFeature() },
                                onDisableAllCodecs = { viewModel.disableAllCodecsFeature() },
                                isSoftwareCodec = { viewModel.isSoftwareCodec(it) },
                                onOpenLicenses = { currentSettingsDestination = SettingsDestination.LICENSES },
                                onShowWhatsNew = { viewModel.showWhatsNewDialog() }
                            )
                            SettingsDestination.PERFORMANCE -> PerformanceScreen(
                                state = state,
                                onBack = { currentSettingsDestination = SettingsDestination.MAIN },
                                onSelectMode = { viewModel.setPerformanceMode(it) }
                            )
                            SettingsDestination.LICENSES -> LicensesScreen(
                                onBack = { currentSettingsDestination = SettingsDestination.ABOUT }
                            )
                            SettingsDestination.DISPLAY -> DisplaySettingsScreen(
                                state = state,
                                onBack = { currentSettingsDestination = SettingsDestination.MAIN },
                                onToggleAutoSaveToPhotos = { viewModel.toggleAutoSaveToPhotos() },
                                onChangeOutputLocation = {
                                    val initial = state.customOutputTreeUri?.let { Uri.parse(it) }
                                    openDocumentTreeLauncher.launch(initial)
                                },
                                onResetOutputLocation = { viewModel.clearCustomOutputFolder(context) },
                                onToggleShowBitrate = { viewModel.toggleShowBitrate() },
                                onToggleBitrateUnit = { viewModel.toggleBitrateUnit() },
                                onToggleShowStorageSaved = { viewModel.toggleShowStorageSaved() },
                                onToggleShowTargetSizePreset = { viewModel.toggleShowTargetSizePreset() },
                                onSetVideoPickerMode = { viewModel.setVideoPickerMode(it) },
                                onUpdateFilenameSegments = { viewModel.updateFilenameSegments(it) },
                                onInsertFilenameTokenAt = { index, key -> viewModel.insertFilenameTokenAt(index, key) },
                                onRemoveFilenameSegmentAt = { viewModel.removeFilenameSegmentAt(it) },
                                onMoveFilenameSegment = { from, to -> viewModel.moveFilenameSegment(from, to) },
                                onResetFilenamePattern = { viewModel.resetFilenamePattern() },
                                previewFileName = viewModel.generatePreviewFileName(state)
                            )
                            SettingsDestination.PRESETS -> compress.joshattic.us.ui.screens.settings.PresetsSettingsScreen(
                                state = state,
                                onBack = { currentSettingsDestination = SettingsDestination.MAIN },
                                onSetDefaultPreset = { viewModel.setDefaultPreset(it) },
                                onUpdateHighPreset = { viewModel.updateHighPresetConfig(it) },
                                onUpdateMediumPreset = { viewModel.updateMediumPresetConfig(it) },
                                onUpdateLowPreset = { viewModel.updateLowPresetConfig(it) },
                                onResetQualityPresets = { viewModel.resetQualityPresets() },
                                onAddTargetSizePreset = { label, size -> viewModel.addTargetSizePreset(label, size) },
                                onUpdateTargetSizePreset = { id, label, size -> viewModel.updateTargetSizePreset(id, label, size) },
                                onDeleteTargetSizePreset = { id -> viewModel.deleteTargetSizePreset(id) },
                                onResetTargetSizePresets = { viewModel.resetTargetSizePresets() }
                            )
                            SettingsDestination.VIDEO -> compress.joshattic.us.ui.screens.settings.VideoSettingsScreen(
                                state = state,
                                onBack = { currentSettingsDestination = SettingsDestination.MAIN },
                                onUpdateVideoConfig = { viewModel.updateDefaultVideoConfig(it) },
                                onResetVideoConfig = { viewModel.resetDefaultVideoConfig() },
                                onToggleExtraSizeCushion = { viewModel.toggleExtraSizeCushion() }
                            )
                            SettingsDestination.AUDIO -> compress.joshattic.us.ui.screens.settings.AudioSettingsScreen(
                                state = state,
                                onBack = { currentSettingsDestination = SettingsDestination.MAIN },
                                onUpdateAudioConfig = { viewModel.updateDefaultAudioConfig(it) },
                                onResetAudioConfig = { viewModel.resetDefaultAudioConfig() }
                            )
                            SettingsDestination.RECORDS -> RecordsScreen(
                                state = state,
                                onBack = { currentSettingsDestination = SettingsDestination.MAIN },
                                onRetryUnsaved = { viewModel.retryUnsavedOutput(context, it) },
                                onDeleteUnsaved = { viewModel.deleteUnsavedOutput(it) },
                                onShareFile = { path -> shareVideo(Uri.fromFile(File(path))) },
                                onPlayUri = { playSavedVideo(it) },
                                onOpenLocation = { openSavedLocation(it) },
                                onRemoveHistory = { viewModel.removeExportHistoryEntry(it) },
                                onClearHistory = { viewModel.clearExportHistory() },
                                onClearMessage = { viewModel.clearRecordsMessage() }
                            )
                            null -> {}
                        }
                    }
                }
                else -> {
                    Scaffold(
                        topBar = {
                            CenterAlignedTopAppBar(
                                title = {
                                    Text(
                                        stringResource(R.string.title_compressor),
                                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                                    )
                                },
                                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                                    containerColor = MaterialTheme.colorScheme.background
                                ),
                                actions = {
                                    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
                                    IconButton(onClick = {
                                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                        currentSettingsDestination = SettingsDestination.MAIN
                                    }) {
                                        Icon(
                                            imageVector = Icons.Outlined.Settings,
                                            contentDescription = stringResource(R.string.settings_content_desc),
                                            tint = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            )
                        }
                    ) { innerPadding ->
                        Box(modifier = Modifier.padding(innerPadding)) {
                            AnimatedContent(
                                targetState = when {
                                    state.selectedUri == null -> 0
                                    state.compressedUri != null || state.error != null -> 2
                                    else -> 1
                                },
                                transitionSpec = {
                                    if (targetState > initialState) {
                                        slideInHorizontally { w -> w } + fadeIn() togetherWith slideOutHorizontally { w -> -w } + fadeOut()
                                    } else {
                                        slideInHorizontally { w -> -w } + fadeIn() togetherWith slideOutHorizontally { w -> w } + fadeOut()
                                    }
                                },
                                label = "FlowContent"
                            ) { index ->
                                when (index) {
                                    0 -> EmptyScreen(
                                        totalSaved = state.formattedTotalSaved,
                                        showStorageSaved = state.showStorageSaved,
                                        // 读不到视频轨 / 导出中被新选择打断：必须让用户看到原因，
                                        // 否则"点了没反应"。
                                        error = state.error,
                                        onDismissError = { viewModel.clearError() },
                                        onPickBatch = {
                                            if (state.videoPickerMode == VideoPickerMode.FILE_BROWSER) {
                                                fileBrowserRequest = FileBrowserRequest.BATCH
                                            } else {
                                                launchBatchPicker()
                                            }
                                        },
                                        onPick = {
                                            when (state.videoPickerMode) {
                                                VideoPickerMode.FILE_BROWSER -> {
                                                    fileBrowserRequest = FileBrowserRequest.SINGLE
                                                }
                                                VideoPickerMode.PHOTO_PICKER -> {
                                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                                                        !hasVideoPermission(context)
                                                    ) {
                                                        videoPermissionLauncher.launch(android.Manifest.permission.READ_MEDIA_VIDEO)
                                                    } else {
                                                        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                                                    }
                                                }
                                                VideoPickerMode.GALLERY_APP -> {
                                                    // ACTION_GET_CONTENT also lists file managers (MT Manager,
                                                    // Files, ...), while ACTION_PICK only shows gallery apps.
                                                    val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                                                        type = "video/*"
                                                        addCategory(Intent.CATEGORY_OPENABLE)
                                                    }
                                                    try {
                                                        galleryPickLauncher.launch(
                                                            Intent.createChooser(
                                                                contentIntent,
                                                                context.getString(R.string.select_gallery_app)
                                                            )
                                                        )
                                                    } catch (_: Exception) {
                                                        val galleryIntent = Intent(
                                                            Intent.ACTION_PICK,
                                                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                                                        ).apply { type = "video/*" }
                                                        try {
                                                            galleryPickLauncher.launch(galleryIntent)
                                                        } catch (_: Exception) {
                                                            pickMedia.launch(
                                                                PickVisualMediaRequest(
                                                                    ActivityResultContracts.PickVisualMedia.VideoOnly
                                                                )
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    )
                                    2 -> {
                                        if (state.error != null) {
                                            CompressionFailedScreen(
                                                state = state,
                                                // B1：重试回到配置页并保留已选视频/参数，不再 reset()。
                                                onBack = { viewModel.retryWithSameSettings() },
                                                onSaveAnyway = { /* No-op for actual errors */ }
                                            )
                                        } else if (state.compressedSize > state.originalSize && !forceShowResult) {
                                            CompressionFailedScreen(
                                                state = state,
                                                onBack = { viewModel.retryWithSameSettings() },
                                                onSaveAnyway = { forceShowResult = true }
                                            )
                                        } else {
                                            ResultScreen(
                                                state = state,
                                                onShare = {
                                                    // Only a share that actually opened counts:
                                                    // a cancelled/failed share must not unlock
                                                    // "delete original video".
                                                    if (shareVideo(state.compressedUri)) {
                                                        viewModel.markAsShared()
                                                    }
                                                },
                                                onSave = {
                                                    val hasCustomLocation = !state.customOutputTreeUri.isNullOrBlank()
                                                    if (hasCustomLocation ||
                                                        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                                                    ) {
                                                        // A3/A4：先做目标名预检与容量预检，再真正写盘。
                                                        viewModel.prepareSingleSave(context)
                                                    } else {
                                                        val fileName = state.compressedUri?.lastPathSegment
                                                            ?: "CompressedVideo.mp4"
                                                        createDocumentLauncher.launch(fileName)
                                                    }
                                                },
                                                onPlay = {
                                                    playSavedVideo(
                                                        state.savedOutputUri ?: state.compressedUri?.toString()
                                                    )
                                                },
                                                onOpenLocation = { openSavedLocation(state.savedOutputLocationUri) },
                                                onDeleteOriginal = {
                                                    viewModel.deleteOriginalVideo(context) { intentSender ->
                                                        deleteIntentSenderLauncher.launch(
                                                            IntentSenderRequest.Builder(intentSender).build()
                                                        )
                                                    }
                                                },
                                                onCompressAnother = { viewModel.reset() },
                                                onBack = { viewModel.reset() }
                                            )
                                        }
                                    }
                                    else -> ConfigScreen(state, viewModel, context)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (state.showWhatsNewDialog) {
        WhatsNewDialog(
            versionName = state.appInfoVersion,
            onRequestPermission = {
                viewModel.dismissWhatsNewDialog()
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    whatsNewPermissionLauncher.launch(android.Manifest.permission.READ_MEDIA_VIDEO)
                }
            },
            onDismiss = { viewModel.dismissWhatsNewDialog() }
        )
    }

    // A2：进程被杀后重启，上一次批量队列还在磁盘上。先问用户，恢复/丢弃都显式。
    if (state.hasInterruptedBatch) {
        AlertDialog(
            onDismissRequest = { /* 必须明确选择：恢复或丢弃 */ },
            title = {
                Text(
                    stringResource(R.string.batch_interrupted_title),
                    fontWeight = FontWeight.Bold
                )
            },
            text = { Text(stringResource(R.string.batch_interrupted_message)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.resumeInterruptedBatch()
                    Toast.makeText(
                        context,
                        context.getString(R.string.batch_interrupted_restored),
                        Toast.LENGTH_SHORT
                    ).show()
                }) {
                    Text(stringResource(R.string.batch_interrupted_restore), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.discardInterruptedBatch() }) {
                    Text(stringResource(R.string.batch_interrupted_discard), fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // A3：保存/开始批量前容量预检。仅在「明确不够」时出现，读不到剩余空间不拦截。
    state.diskSpaceWarning?.let { warning ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissDiskSpaceWarning() },
            title = {
                Text(stringResource(R.string.disk_space_title), fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        stringResource(
                            R.string.disk_space_message,
                            formatFileSize(warning.requiredBytes),
                            formatFileSize(warning.freeBytes),
                            warning.targetLabel
                                ?: stringResource(R.string.output_location_default)
                        )
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.disk_space_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (warning.purpose == DiskSpacePurpose.SINGLE_SAVE) {
                        viewModel.confirmSingleSaveDespiteLowSpace(context)
                    } else {
                        viewModel.confirmBatchStartDespiteLowSpace(context)
                    }
                }) {
                    Text(
                        stringResource(
                            if (warning.purpose == DiskSpacePurpose.SINGLE_SAVE) {
                                R.string.disk_space_continue_save
                            } else {
                                R.string.disk_space_continue_batch
                            }
                        ),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        viewModel.dismissDiskSpaceWarning()
                        openDocumentTreeLauncher.launch(
                            state.customOutputTreeUri?.let { Uri.parse(it) }
                        )
                    }) {
                        Text(stringResource(R.string.disk_space_change_folder))
                    }
                    TextButton(onClick = { viewModel.dismissDiskSpaceWarning() }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        )
    }

    // A4：保存前把「将覆盖旧成品 / 将另存为唯一名 / 源视频不会被覆盖」显式说清。
    state.saveTargetPreview?.let { preview ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissSaveTargetPreview() },
            title = {
                Text(stringResource(R.string.save_target_title), fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        when {
                            preview.protectsSource -> stringResource(
                                R.string.save_target_protect_source,
                                preview.fileName
                            )
                            preview.existingOutput -> stringResource(
                                R.string.save_target_overwrite,
                                preview.fileName,
                                preview.destinationLabel
                            )
                            else -> stringResource(R.string.save_target_unique, preview.fileName)
                        }
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.save_target_location, preview.destinationLabel),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (preview.willFallbackToGallery) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.save_target_fallback_gallery),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmSingleSave(context) }) {
                    Text(stringResource(R.string.save_target_confirm), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissSaveTargetPreview() }) {
                    Text(stringResource(R.string.cancel), fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}
