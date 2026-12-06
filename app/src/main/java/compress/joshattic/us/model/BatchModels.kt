package compress.joshattic.us.model

import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import compress.joshattic.us.utils.formatFileSize

/** Lifecycle of a single video inside a batch. */
enum class BatchItemStatus {
    PENDING,
    PREPARING,
    COMPRESSING,
    SAVING,
    DONE,
    FAILED,
    CANCELLED;

    val isFinished: Boolean
        get() = this == DONE || this == FAILED || this == CANCELLED

    val isRunning: Boolean
        get() = this == PREPARING || this == COMPRESSING || this == SAVING
}

/**
 * One queued video. Everything the UI needs is precomputed here so the list can
 * be rendered without touching the ContentResolver.
 */
data class BatchItem(
    val uri: Uri,
    val displayName: String,
    val originalSize: Long = 0L,
    val status: BatchItemStatus = BatchItemStatus.PENDING,
    val resultSize: Long = 0L,
    val error: String? = null,
    /**
     * 导出成功但保存失败时，成品仍留在 cacheDir 的路径。
     *
     * 汇总页据此提供「重试保存」，退出队列时也会把这个文件移到
     * `filesDir/unsaved_batch/`，避免数小时编码随 `clearCache()` 一起消失。
     */
    val pendingOutputPath: String? = null,
    /** 本次导出使用的目标文件名与源显示名，重试保存时复用，避免依赖已被重置的 UI 状态。 */
    val outputName: String? = null,
    val sourceName: String? = null,
    val sourceUriString: String? = null,
    /**
     * 源视频对应的真实 MediaStore 行（照片选择器 URI 解析后的行）。
     *
     * 保存时优先用它判断源目录：photo picker 的 URI 查不到 `RELATIVE_PATH`，
     * MediaSaver 会保守地认为「无法确认源位置」而永远改用唯一名。
     */
    val sourceOriginalUriString: String? = null,
    /** 实际落盘名；与 [outputName] 不同说明因同名保护/静默改名用了唯一名。 */
    val savedName: String? = null,
    /** 实际落盘成品的 URI，汇总页据此「播放成品」（A5）。 */
    val savedUri: String? = null,
    /** 成品所在目录的 URI，汇总页据此「打开所在目录」（A5）。 */
    val savedLocationUri: String? = null,
    /** 实际落点的可读标签（相册 / 自定义目录名），逐条显示用（B5）。 */
    val savedLocationLabel: String? = null,
    /**
     * 配置了自定义输出目录、但该目录不可写而回退保存到相册时的失败原因。
     *
     * 非空表示这一条**其实保存成功了**，只是落点与配置不同：汇总页必须如实说明
     * 「自定义目录不可写，已保存到相册」，不能继续显示「已保存到 <自定义目录>」。
     */
    val saveFallbackReason: String? = null,
    /**
     * 本条目导出期间的警告（音频自检重试、音轨仍缺失、质量回退等）。
     *
     * 单条导出把这些警告显示在结果页；批量以前只有全局状态、下一项就被覆盖，
     * 汇总页也从不渲染，用户完全看不到。
     */
    val warnings: List<String> = emptyList()
) {
    val savedBytes: Long
        get() = if (originalSize > 0L && resultSize > 0L) {
            (originalSize - resultSize).coerceAtLeast(0L)
        } else {
            0L
        }

    val formattedOriginalSize: String get() = formatFileSize(originalSize)
    val formattedResultSize: String get() = formatFileSize(resultSize)
    val formattedSavedBytes: String get() = formatFileSize(savedBytes)
}

/** 保存成功、但实际落点是被回退的相册（而非配置的自定义目录）的条目。 */
fun List<BatchItem>.galleryFallbackSaves(): List<BatchItem> =
    filter { it.status == BatchItemStatus.DONE && it.saveFallbackReason != null }

/** Final tally shown on the batch summary screen. */
data class BatchSummary(
    val total: Int,
    val succeeded: Int,
    val failed: Int,
    val cancelled: Boolean,
    val originalBytes: Long,
    val resultBytes: Long
) {
    val savedBytes: Long get() = (originalBytes - resultBytes).coerceAtLeast(0L)
    val formattedSavedBytes: String get() = formatFileSize(savedBytes)
    val formattedOriginalBytes: String get() = formatFileSize(originalBytes)
    val formattedResultBytes: String get() = formatFileSize(resultBytes)
    val allSucceeded: Boolean get() = failed == 0 && succeeded > 0

    /**
     * Recomputes the tally after a failed save was retried.
     *
     * The counts and byte totals follow the current item states; the `cancelled`
     * note survives only while the queue still contains an item that was never
     * processed. Otherwise a cancelled batch whose failed item was retried
     * successfully kept showing 「已取消」 next to a fully successful summary.
     */
    fun recomputedFor(items: List<BatchItem>): BatchSummary {
        val completed = items.filter { it.status == BatchItemStatus.DONE }
        return copy(
            total = items.size,
            succeeded = completed.size,
            failed = items.count { it.status == BatchItemStatus.FAILED },
            cancelled = cancelled && items.any { it.status == BatchItemStatus.CANCELLED },
            originalBytes = completed.sumOf { it.originalSize },
            resultBytes = completed.sumOf { it.resultSize }
        )
    }
}

/**
 * Hard limits for a batch, kept in one place so UI and engine agree.
 *
 * 队列**不限条数**（1.9.0 起，历史上是 50）。去掉上限是安全的：一条队列项只保存
 * 「Uri + 显示名 + 两个 Long」，一万条也只有几百 KB；真正的资源瓶颈是编码器，
 * 而队列本来就是**顺序**执行的（一次只开一路）。
 *
 * 但各选择器自己的上限**不能**跟着放开 —— 那是平台强制的，见 [pickerMaxItems]。
 */
object BatchLimits {
    /** Safety timeout per item (6 hours) — a hung codec must not block the queue. */
    const val ITEM_TIMEOUT_MS = 6 * 60 * 60 * 1000L

    /**
     * 一次唤醒锁的持有时长。队列不限条数后不能再用
     * 「单条超时 × 队列条数」去算（会整型溢出成负数）。
     * 改为固定 6 小时，并在**每条开始时续期**，见 `runBatch`。
     */
    const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L

    /**
     * 系统照片选择器（`PickMultipleVisualMedia`）能接受的最大条数。
     *
     * AndroidX 在构造函数里 `require(maxItems <= MediaStore.getPickImagesMaxLimit())`，
     * 传大了会在**组合期**直接抛 `IllegalArgumentException` 崩掉界面，
     * 所以这里必须取平台真实上限，不能跟着队列一起设成无限。
     *
     * Android 13 以下没有系统照片选择器，走的是 `ACTION_GET_CONTENT` 兼容路径，
     * AndroidX 不做上限校验，给一个保守值即可。
     */
    fun pickerMaxItems(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            platformPickerMaxItems(MediaStore.getPickImagesMaxLimit())
        } else {
            LEGACY_PICKER_MAX_ITEMS
        }

    /** Android 13 以下（无系统照片选择器）使用的保守上限。 */
    const val LEGACY_PICKER_MAX_ITEMS = 100

    /**
     * 纯函数，便于单测：把平台上限收敛到「至少 2」。
     * 低于 2 会让 AndroidX 的 `require(maxItems > 1)` 抛异常。
     */
    fun platformPickerMaxItems(platformLimit: Int): Int = platformLimit.coerceAtLeast(2)
}
