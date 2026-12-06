package compress.joshattic.us.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compress.joshattic.us.R
import compress.joshattic.us.model.CompressorUiState
import compress.joshattic.us.storage.ExportHistoryEntry
import compress.joshattic.us.storage.UnsavedOutputRecord
import compress.joshattic.us.utils.formatFileSize
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 成品记录页（A1/A5）：上面列出「编码完成但保存失败」的可恢复成品，下面列出最近
 * 的保存历史。两者都来自应用私有目录里的索引文件，离开 ResultScreen/汇总页后
 * 仍能再次保存、分享、播放或定位。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordsScreen(
    state: CompressorUiState,
    onBack: () -> Unit,
    onRetryUnsaved: (String) -> Unit,
    onDeleteUnsaved: (String) -> Unit,
    onShareFile: (String) -> Unit,
    onPlayUri: (String) -> Unit,
    onOpenLocation: (String) -> Unit,
    onRemoveHistory: (String) -> Unit,
    onClearHistory: () -> Unit,
    onClearMessage: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    val timeFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    var pendingDelete by remember { mutableStateOf<UnsavedOutputRecord?>(null) }

    // 重试保存/文件丢失等结果通过一次性 Toast 反馈，不长期占用列表空间。
    LaunchedEffect(state.recordsMessage) {
        val message = state.recordsMessage ?: return@LaunchedEffect
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        onClearMessage()
    }

    if (pendingDelete != null) {
        val record = pendingDelete!!
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            icon = { Icon(Icons.Outlined.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text(stringResource(R.string.records_unsaved_delete_title), fontWeight = FontWeight.Bold) },
            text = {
                Text(stringResource(R.string.records_unsaved_delete_message, record.displayName))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptics.performHapticFeedback(
                            androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                        )
                        pendingDelete = null
                        onDeleteUnsaved(record.id)
                    }
                ) {
                    Text(stringResource(R.string.delete_action), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.cancel), fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.records_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        haptics.performHapticFeedback(
                            androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                        )
                        onBack()
                    }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back)
                        )
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            SectionTitle(
                title = stringResource(R.string.records_unsaved_section),
                count = state.unsavedOutputs.size
            )
            if (state.unsavedOutputs.isEmpty()) {
                EmptyHint(stringResource(R.string.records_unsaved_empty))
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Column {
                        state.unsavedOutputs.forEachIndexed { index, record ->
                            UnsavedRow(
                                record = record,
                                timeLabel = timeFormat.format(Date(record.createdAt)),
                                onRetry = {
                                    haptics.performHapticFeedback(
                                        androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                                    )
                                    onRetryUnsaved(record.id)
                                },
                                onShare = { onShareFile(record.filePath) },
                                onDelete = { pendingDelete = record }
                            )
                            if (index < state.unsavedOutputs.size - 1) {
                                androidx.compose.material3.HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SectionTitle(
                    title = stringResource(R.string.records_history_section),
                    count = state.exportHistory.size,
                    modifier = Modifier.weight(1f)
                )
                if (state.exportHistory.isNotEmpty()) {
                    TextButton(onClick = {
                        haptics.performHapticFeedback(
                            androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                        )
                        onClearHistory()
                    }) {
                        Text(stringResource(R.string.records_history_clear))
                    }
                }
            }
            if (state.exportHistory.isEmpty()) {
                EmptyHint(stringResource(R.string.records_history_empty))
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Column {
                        state.exportHistory.forEachIndexed { index, entry ->
                            HistoryRow(
                                entry = entry,
                                timeLabel = timeFormat.format(Date(entry.savedAt)),
                                onPlay = { entry.uriString?.let(onPlayUri) },
                                onOpenLocation = { entry.locationUriString?.let(onOpenLocation) },
                                onRemove = { onRemoveHistory(entry.id) }
                            )
                            if (index < state.exportHistory.size - 1) {
                                androidx.compose.material3.HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun SectionTitle(title: String, count: Int, modifier: Modifier = Modifier) {
    Text(
        text = if (count > 0) "$title ($count)" else title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.padding(vertical = 8.dp)
    )
}

@Composable
private fun EmptyHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp)
    )
}

@Composable
private fun UnsavedRow(
    record: UnsavedOutputRecord,
    timeLabel: String,
    onRetry: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            text = record.displayName,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = stringResource(R.string.records_unsaved_meta, formatFileSize(record.sizeBytes), timeLabel),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        record.sourceName?.takeIf { it.isNotBlank() }?.let { sourceName ->
            Text(
                text = stringResource(R.string.records_source, sourceName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        record.lastError?.takeIf { it.isNotBlank() }?.let { error ->
            Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.records_unsaved_retry), fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = onShare) {
                Text(stringResource(R.string.share))
            }
            TextButton(onClick = onDelete) {
                Text(
                    text = stringResource(R.string.records_unsaved_delete),
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun HistoryRow(
    entry: ExportHistoryEntry,
    timeLabel: String,
    onPlay: () -> Unit,
    onOpenLocation: () -> Unit,
    onRemove: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = if (entry.succeeded) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (entry.succeeded) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.fileName ?: stringResource(R.string.records_history_unnamed),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(
                            stringResource(
                                if (entry.succeeded) {
                                    R.string.records_history_status_saved
                                } else {
                                    R.string.records_history_status_failed
                                }
                            )
                        )
                        append(" · ")
                        append(formatFileSize(entry.sizeBytes))
                        append(" · ")
                        append(timeLabel)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                entry.locationLabel?.takeIf { it.isNotBlank() }?.let { location ->
                    Text(
                        text = stringResource(R.string.records_history_location, location),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                entry.error?.takeIf { it.isNotBlank() && !entry.succeeded }?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.records_history_remove),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (entry.succeeded && (entry.uriString != null || entry.locationUriString != null)) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (entry.uriString != null) {
                    TextButton(onClick = onPlay) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.records_play))
                    }
                }
                if (entry.locationUriString != null) {
                    TextButton(onClick = onOpenLocation) {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.records_open_folder))
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}
