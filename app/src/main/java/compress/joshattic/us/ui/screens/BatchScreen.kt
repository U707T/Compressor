package compress.joshattic.us.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compress.joshattic.us.R
import compress.joshattic.us.model.BatchItem
import compress.joshattic.us.model.BatchItemStatus
import compress.joshattic.us.model.CompressorUiState
import compress.joshattic.us.model.galleryFallbackSaves

/**
 * Queue, progress and summary for batch compression: one screen, three states,
 * driven entirely by [CompressorUiState].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatchScreen(
    state: CompressorUiState,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRemoveItem: (Int) -> Unit,
    onAddMore: (() -> Unit)? = null,
    onRetryFailed: (Int) -> Unit = {},
    onShareFailed: (String) -> Unit = {},
    onPlaySaved: (String) -> Unit = {},
    onOpenSavedFolder: (String) -> Unit = {},
    onDismissError: () -> Unit = {}
) {
    val haptics = LocalHapticFeedback.current
    val summary = state.batchSummary

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = stringResource(
                            if (summary != null) R.string.batch_result_title else R.string.batch_title
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    IconButton(
                        enabled = state.batchItems.none { it.status == BatchItemStatus.SAVING },
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onDismiss()
                        }
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.batch_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (summary != null) {
                BatchSummaryContent(
                    state = state,
                    onDone = onDismiss,
                    onRetryFailed = onRetryFailed,
                    onShareFailed = onShareFailed,
                    onPlaySaved = onPlaySaved,
                    onOpenSavedFolder = onOpenSavedFolder
                )
            } else {
                BatchQueueContent(
                    state = state,
                    onStart = onStart,
                    onCancel = onCancel,
                    onRemoveItem = onRemoveItem,
                    onAddMore = onAddMore,
                    onDismissError = onDismissError
                )
            }
        }
    }
}

@Composable
private fun BatchQueueContent(
    state: CompressorUiState,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onRemoveItem: (Int) -> Unit,
    onAddMore: (() -> Unit)?,
    onDismissError: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text(
                        text = stringResource(R.string.batch_subtitle, state.batchItems.size),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.batch_max_items),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // B2：批量页显式说明「所有条目套用当前设置」，与性能页同一句
                    // performance_batch_tip，用户在点开始前就能看到。
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.performance_batch_tip),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (state.batchActive) {
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.batch_overall_progress),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { state.batchOverallProgress },
                            modifier = Modifier.fillMaxWidth().height(6.dp),
                            strokeCap = StrokeCap.Round
                        )
                        Spacer(Modifier.height(8.dp))
                        val current = state.batchCurrentItemIndex
                        Text(
                            text = if (current >= 0) {
                                stringResource(
                                    R.string.batch_running,
                                    (current + 1).coerceAtMost(state.batchItems.size),
                                    state.batchItems.size
                                )
                            } else {
                                stringResource(R.string.batch_status_preparing)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.batch_keep_open),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        if (state.error != null) {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.errorContainer
            ) {
                Row(
                    modifier = Modifier.padding(start = 14.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = state.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismissError) {
                        Text(stringResource(R.string.dismiss))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(state.batchItems) { index, item ->
                BatchRow(
                    item = item,
                    isCurrent = state.batchActive && index == state.batchCurrentItemIndex,
                    progress = if (state.batchActive && index == state.batchCurrentItemIndex) state.progress else 0f,
                    removable = !state.batchActive,
                    onRemove = { onRemoveItem(index) }
                )
            }
        }

        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (state.batchActive) {
                Button(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onCancel()
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(26.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    )
                ) {
                    Text(stringResource(R.string.batch_cancel), fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onStart()
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(26.dp),
                    enabled = state.batchItems.isNotEmpty()
                ) {
                    Text(
                        text = if (state.batchFinishedCount > 0) {
                            stringResource(R.string.batch_resume)
                        } else {
                            stringResource(R.string.batch_start, state.batchItems.size)
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
                if (onAddMore != null) {
                    Spacer(Modifier.height(4.dp))
                    TextButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onAddMore()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.batch_add_more))
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchRow(
    item: BatchItem,
    isCurrent: Boolean,
    progress: Float,
    removable: Boolean,
    onRemove: () -> Unit
) {
    val container = if (isCurrent) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = container
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                when {
                    item.status.isRunning -> CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.dp
                    )
                    item.status == BatchItemStatus.DONE -> Icon(
                        Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    item.status == BatchItemStatus.FAILED -> Icon(
                        Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error
                    )
                    item.status == BatchItemStatus.CANCELLED -> Icon(
                        Icons.Default.Close,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    else -> Icon(
                        Icons.Outlined.Schedule,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.width(10.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = batchItemSubtitle(item),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (item.status == BatchItemStatus.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                // A4：批量不阻塞确认，但把「将保存为 xxx.mp4」提前显示在条目上。
                // 只对仍会用这个名字落盘的条目显示：DONE 有真实 savedName，CANCELLED 不会再保存；
                // FAILED 里只有「成品已保留、可重试保存」的条目（pendingOutputPath 非空）还会存为
                // outputName，其余失败条目继续显示「将保存为」与真实结果矛盾。
                val willSaveThisName = item.status != BatchItemStatus.DONE &&
                    item.status != BatchItemStatus.CANCELLED &&
                    (item.status != BatchItemStatus.FAILED || item.pendingOutputPath != null)
                if (item.outputName != null && willSaveThisName) {
                    Text(
                        text = stringResource(R.string.batch_will_save_as, item.outputName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (isCurrent) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth().height(4.dp),
                        strokeCap = StrokeCap.Round
                    )
                }
            }

            if (removable) {
                IconButton(onClick = onRemove) {
                    Icon(
                        Icons.Default.DeleteOutline,
                        contentDescription = stringResource(R.string.batch_remove_item),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun batchItemSubtitle(item: BatchItem): String {
    val status = when (item.status) {
        BatchItemStatus.PENDING -> stringResource(R.string.batch_status_pending)
        BatchItemStatus.PREPARING -> stringResource(R.string.batch_status_preparing)
        BatchItemStatus.COMPRESSING -> stringResource(R.string.batch_status_compressing)
        BatchItemStatus.SAVING -> stringResource(R.string.batch_status_saving)
        BatchItemStatus.DONE -> stringResource(R.string.batch_status_done)
        BatchItemStatus.FAILED -> stringResource(R.string.batch_status_failed)
        BatchItemStatus.CANCELLED -> stringResource(R.string.batch_status_cancelled)
    }
    return when {
        item.status == BatchItemStatus.FAILED && !item.error.isNullOrBlank() ->
            "$status · ${item.error}"
        item.status == BatchItemStatus.DONE ->
            "$status · " + stringResource(
                R.string.batch_item_saved,
                item.formattedOriginalSize,
                item.formattedResultSize
            )
        item.originalSize > 0L -> "$status · ${item.formattedOriginalSize}"
        else -> status
    }
}

@Composable
private fun BatchSummaryContent(
    state: CompressorUiState,
    onDone: () -> Unit,
    onRetryFailed: (Int) -> Unit,
    onShareFailed: (String) -> Unit,
    onPlaySaved: (String) -> Unit,
    onOpenSavedFolder: (String) -> Unit
) {
    val summary = state.batchSummary ?: return
    val haptics = LocalHapticFeedback.current
    val failedItems = state.batchItems.withIndex()
        .filter { it.value.status == BatchItemStatus.FAILED }
        .toList()
    // 自定义目录不可写时成品会回退到相册；这些条目是 DONE，不属于「失败」，
    // 但落点与汇总页文案必须如实反映（Y1）。
    val galleryFallbacks = state.batchItems.galleryFallbackSaves()
    // 实际落盘名与模板名不同的成品：同名保护用了唯一后缀，需要告诉用户
    // 为什么相册里出现了 _2/_3 副本（N2）。
    val renamedSaves = state.batchItems.filter { item ->
        item.status == BatchItemStatus.DONE &&
            item.savedName != null &&
            item.outputName != null &&
            item.savedName != item.outputName
    }
    // B5：逐条展示真实落点名/落点目录，并提供播放/打开目录（A5）。
    val savedItems = state.batchItems.filter { it.status == BatchItemStatus.DONE }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .background(color = MaterialTheme.colorScheme.primaryContainer, shape = CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (summary.allSucceeded) {
                            Icons.Outlined.CheckCircle
                        } else {
                            Icons.Outlined.ErrorOutline
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(34.dp)
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = if (summary.succeeded > 0) {
                        stringResource(
                            R.string.batch_result_saved,
                            summary.formattedSavedBytes,
                            summary.succeeded
                        )
                    } else {
                        stringResource(R.string.batch_result_none)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (summary.cancelled) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.batch_result_cancelled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (summary.failed > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.batch_result_failed, summary.failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(Modifier.height(16.dp))
                if (summary.succeeded > 0) {
                    val configuredFolder = state.customOutputFolderName ?: state.customOutputTreeUri
                    Text(
                        text = when {
                            configuredFolder == null -> stringResource(R.string.batch_saved_to_gallery)
                            galleryFallbacks.isEmpty() ->
                                stringResource(R.string.batch_saved_to_folder, configuredFolder)
                            galleryFallbacks.size == summary.succeeded ->
                                stringResource(R.string.batch_saved_to_gallery_fallback, configuredFolder)
                            else -> stringResource(
                                R.string.batch_saved_to_mixed,
                                configuredFolder,
                                galleryFallbacks.size
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (galleryFallbacks.isEmpty()) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                }
            }
        }

        if (savedItems.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.batch_saved_files_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (renamedSaves.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.batch_unique_names_title),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    savedItems.forEach { item ->
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text(
                                text = "${item.displayName} → ${
                                    item.savedName ?: item.outputName ?: item.displayName
                                }",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = buildString {
                                    append(
                                        item.savedLocationLabel
                                            ?: stringResource(R.string.batch_saved_to_gallery)
                                    )
                                    item.saveFallbackReason?.let { reason ->
                                        append(" · ")
                                        append(reason)
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (item.saveFallbackReason != null) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            // 音频自检重试/音轨仍缺失等警告以前只在单条结果页出现，
                            // 批量里完全不可见（1.10.1）。
                            if (item.warnings.isNotEmpty()) {
                                Text(
                                    text = item.warnings.joinToString("\n"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row {
                                item.savedUri?.let { savedUri ->
                                    TextButton(onClick = {
                                        haptics.performHapticFeedback(
                                            androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                                        )
                                        onPlaySaved(savedUri)
                                    }) {
                                        Icon(
                                            Icons.Outlined.PlayArrow,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.records_play))
                                    }
                                }
                                item.savedLocationUri?.let { locationUri ->
                                    TextButton(onClick = {
                                        haptics.performHapticFeedback(
                                            androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                                        )
                                        onOpenSavedFolder(locationUri)
                                    }) {
                                        Icon(
                                            Icons.Outlined.FolderOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.records_open_folder))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (failedItems.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.batch_result_failed, failedItems.size),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(Modifier.height(8.dp))
                    failedItems.forEach { (index, item) ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${item.displayName}: ${item.error ?: ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                // 失败条目的音频/质量警告同样要能看到（1.10.1）。
                                if (item.warnings.isNotEmpty()) {
                                    Text(
                                        text = item.warnings.joinToString("\n"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (item.pendingOutputPath != null) {
                                TextButton(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onRetryFailed(index)
                                    }
                                ) {
                                    Text(stringResource(R.string.batch_retry_save))
                                }
                                TextButton(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onShareFailed(item.pendingOutputPath)
                                    }
                                ) {
                                    Text(stringResource(R.string.batch_share_output))
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        Button(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onDone()
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(26.dp),
            enabled = state.batchItems.none { it.status == BatchItemStatus.SAVING }
        ) {
            Text(stringResource(R.string.batch_done), fontWeight = FontWeight.Bold)
        }

        Spacer(Modifier.height(24.dp))
    }
}
