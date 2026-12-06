package compress.joshattic.us.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import compress.joshattic.us.R
import compress.joshattic.us.model.CompressorUiState
import compress.joshattic.us.utils.canDeleteSelectedVideo
import compress.joshattic.us.utils.scaleOnPress

@Composable
fun ResultScreen(
    state: CompressorUiState, 
    onShare: () -> Unit,
    onSave: () -> Unit,
    onPlay: () -> Unit,
    onOpenLocation: () -> Unit,
    onDeleteOriginal: () -> Unit,
    onCompressAnother: () -> Unit,
    onBack: () -> Unit
) {
    val uriHandler = LocalUriHandler.current
    val haptics = LocalHapticFeedback.current
    val context = androidx.compose.ui.platform.LocalContext.current

    LaunchedEffect(Unit) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    LaunchedEffect(state.isOriginalDeleted) {
        if (state.isOriginalDeleted) {
            android.widget.Toast.makeText(
                context,
                context.getString(R.string.delete_original_success),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    LaunchedEffect(state.deleteOriginalError) {
        if (state.deleteOriginalError != null) {
            android.widget.Toast.makeText(
                context,
                context.getString(R.string.delete_original_failed),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(
        modifier = Modifier
            .widthIn(max = 600.dp)
            .fillMaxSize()
            .padding(24.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        var visible by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { visible = true }
        
        AnimatedVisibility(
            visible = visible,
            enter = scaleIn(initialScale = 0.5f, animationSpec = spring(dampingRatio = 0.6f)) + fadeIn()
        ) {
            Icon(
                Icons.Outlined.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(120.dp),
                tint = MaterialTheme.colorScheme.primary
            )
        }
        
        Spacer(modifier = Modifier.height(24.dp))
        Text(
            stringResource(R.string.compression_complete),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            "${state.formattedOriginalSize} → ${state.formattedCompressedSize}",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        
        val reduction = if (state.originalSize > 0) ((state.originalSize - state.compressedSize).toFloat() / state.originalSize * 100).toInt() else 0
        if (reduction > 0) {
            Text(
                "(-$reduction%)",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
        }

        if (state.warnings.isNotEmpty()) {
            Spacer(modifier = Modifier.height(16.dp))
            var showWarningDialog by remember { mutableStateOf(false) }
            
            OutlinedButton(
                onClick = { showWarningDialog = true },
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                shape = RoundedCornerShape(24.dp)
            ) {
                 Icon(Icons.Outlined.Warning, contentDescription = null)
                 Spacer(modifier = Modifier.width(8.dp))
                 Text(stringResource(R.string.warnings_tap_details, state.warnings.size), fontWeight = FontWeight.Bold)
            }
            
            if (showWarningDialog) {
                AlertDialog(
                    onDismissRequest = { showWarningDialog = false },
                    icon = { Icon(Icons.Outlined.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                    title = { Text(stringResource(R.string.warning_details), fontWeight = FontWeight.Bold) },
                    text = {
                        Column {
                            state.warnings.forEach { warning ->
                                Text("• $warning", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Spacer(modifier = Modifier.height(8.dp))
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                showWarningDialog = false
                            }
                        ) {
                            Text(stringResource(R.string.dismiss), fontWeight = FontWeight.Bold)
                        }
                    }
                )
            }
        }
        
        Spacer(modifier = Modifier.height(48.dp))
        
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onShare,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp).scaleOnPress(onShare),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                shape = RoundedCornerShape(24.dp)
            ) {
                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    stringResource(R.string.share),
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1
                )
            }
            
            FilledTonalButton(
                onClick = onSave,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp).scaleOnPress(onSave),
                enabled = !state.saveSuccess && !state.isSaving,
                colors = if (state.isSaving) {
                    ButtonDefaults.filledTonalButtonColors(
                        disabledContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        disabledContentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                } else {
                    ButtonDefaults.filledTonalButtonColors()
                },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp),
                shape = RoundedCornerShape(24.dp)
            ) {
                if (state.isSaving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        stringResource(R.string.saving),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.5.sp,
                        maxLines = 1
                    )
                } else if (state.saveSuccess) {
                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        stringResource(R.string.saved),
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        maxLines = 1
                    )
                } else {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        stringResource(
                            if (state.customOutputTreeUri.isNullOrBlank()) {
                                R.string.save_to_photos
                            } else {
                                R.string.save_to_folder
                            }
                        ),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.5.sp,
                        maxLines = 1
                    )
                }
            }
        }

        if (state.saveError != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.save_error_banner, state.saveError),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // 保存失败但成品已移入 files/unsaved_batch/：明确告诉用户编码没丢，
        // 还能用上面的「分享」或再点一次保存（Y2）。
        if (state.saveError != null && state.unsavedOutputPath != null) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.save_output_preserved),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // 配置的自定义目录不可写时成品回退到了相册：必须告诉用户真实落点，
        // 不能只显示「已保存」让人去自定义目录里找（Y1）。
        val saveFallbackReason = state.saveFallbackReason
        if (state.saveSuccess && saveFallbackReason != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.save_fallback_to_gallery, saveFallbackReason),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // 同名保护/唯一后缀导致实际落盘名与模板名不同：告诉用户在相册里找哪个名字（N2）。
        val savedAsName = state.savedAsName
        if (state.saveSuccess && savedAsName != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.saved_as_unique_name, savedAsName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // A5：保存成功后给「播放成品」「打开所在目录」，不用让用户自己去相册里找。
        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(onClick = onPlay, modifier = Modifier.weight(1f)) {
                Icon(
                    Icons.Outlined.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    stringResource(
                        if (state.saveSuccess) R.string.records_play else R.string.result_play_preview
                    )
                )
            }
            if (state.saveSuccess && state.savedOutputLocationUri != null) {
                TextButton(onClick = onOpenLocation, modifier = Modifier.weight(1f)) {
                    Icon(
                        Icons.Outlined.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.records_open_folder))
                }
            }
        }

        // Output may have replaced the source video itself (custom folder + a
        // filename template without an extra suffix). Deleting the original then
        // deletes the file just saved, so the button must stay hidden.
        // Sharing alone is NOT proof that a copy exists: the share sheet can be
        // cancelled or the target app can refuse, while the finished file still
        // lives only in cacheDir (and is cleared when the user leaves).
        val outputReplacedSource = state.outputOverwroteSource
        val canShowDelete = !outputReplacedSource &&
                state.saveSuccess &&
                state.selectedUri != null &&
                canDeleteSelectedVideo(context, state.selectedUri)
        var showDeleteConfirmDialog by remember { mutableStateOf(false) }
        // 删除不可逆，确认框必须能核对「删的是哪个文件」：照片选择器场景是按文件
        // 大小反查出对象的，只给通用文案用户无法确认（B4）。解析不到时退回 URI 摘要。
        val deleteTargetName = state.originalName?.takeIf { it.isNotBlank() }
            ?: state.selectedUri?.toString()
            ?: "-"
        val deleteTargetLocation = state.sourceLocationLabel?.takeIf { it.isNotBlank() }
            ?: state.selectedUri?.toString()

        AnimatedVisibility(
            visible = canShowDelete,
            enter = fadeIn(animationSpec = spring(dampingRatio = 0.8f, stiffness = 350f)) +
                    expandVertically(animationSpec = spring(dampingRatio = 0.8f, stiffness = 350f)),
            exit = fadeOut(animationSpec = spring(dampingRatio = 0.8f, stiffness = 350f)) +
                   shrinkVertically(animationSpec = spring(dampingRatio = 0.8f, stiffness = 350f))
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        showDeleteConfirmDialog = true
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                    enabled = !state.isOriginalDeleted && !state.isDeletingOriginal && state.selectedUri != null,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (state.isOriginalDeleted) MaterialTheme.colorScheme.outlineVariant
                        else MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                    ),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    if (state.isDeletingOriginal) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.deleting_original),
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    } else if (state.isOriginalDeleted) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.original_deleted),
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Icon(
                            Icons.Outlined.Delete,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.delete_original),
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }

        if (showDeleteConfirmDialog) {
            AlertDialog(
                onDismissRequest = { showDeleteConfirmDialog = false },
                icon = {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error
                    )
                },
                title = {
                    Text(
                        stringResource(R.string.delete_confirm_title),
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column {
                        Text(
                            stringResource(
                                if (state.saveSuccess) {
                                    R.string.delete_original_confirm_message
                                } else {
                                    R.string.delete_original_confirm_unsaved_message
                                }
                            )
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = stringResource(R.string.delete_confirm_target, deleteTargetName),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!deleteTargetLocation.isNullOrBlank()) {
                            Text(
                                text = stringResource(
                                    R.string.delete_confirm_location,
                                    deleteTargetLocation
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            showDeleteConfirmDialog = false
                            onDeleteOriginal()
                        },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Text(stringResource(R.string.delete_action), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            showDeleteConfirmDialog = false
                        }
                    ) {
                        Text(stringResource(R.string.cancel), fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
        
        Spacer(modifier = Modifier.height(16.dp))

        TextButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onCompressAnother()
            },
            enabled = !state.isSaving
        ) {
            Text(stringResource(R.string.compress_another_video), fontWeight = FontWeight.Bold)
        }
        
        Spacer(modifier = Modifier.height(24.dp))
        
        TextButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                uriHandler.openUri("https://buymeacoffee.com/joshatticus")
            }
        ) {
             Text(
                stringResource(R.string.buy_coffee),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.tertiary
            )
        }
    }
    }
}
