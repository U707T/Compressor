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
    val sourceUriString: String? = null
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
