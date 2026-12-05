package compress.joshattic.us

import compress.joshattic.us.model.BatchItem
import compress.joshattic.us.model.BatchItemStatus
import compress.joshattic.us.model.BatchLimits
import compress.joshattic.us.model.BatchSummary
import compress.joshattic.us.model.galleryFallbackSaves
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

class BatchModelsTest {

    private val uri = mock<android.net.Uri>()

    @Test
    fun statusFlagsCoverTheWholeLifecycle() {
        assertFalse(BatchItemStatus.PENDING.isFinished)
        assertTrue(BatchItemStatus.PREPARING.isRunning)
        assertTrue(BatchItemStatus.COMPRESSING.isRunning)
        assertTrue(BatchItemStatus.SAVING.isRunning)
        assertTrue(BatchItemStatus.DONE.isFinished)
        assertTrue(BatchItemStatus.FAILED.isFinished)
        assertTrue(BatchItemStatus.CANCELLED.isFinished)
        assertFalse(BatchItemStatus.DONE.isRunning)
    }

    @Test
    fun savedBytesNeverGoNegative() {
        val item = BatchItem(uri = uri, displayName = "clip.mp4", originalSize = 100L, resultSize = 40L)
        assertEquals(60L, item.savedBytes)

        val grown = item.copy(resultSize = 140L)
        assertEquals(0L, grown.savedBytes)

        val unknown = item.copy(originalSize = 0L)
        assertEquals(0L, unknown.savedBytes)
    }

    @Test
    fun summaryTotalsOnlyCountWhatWasProduced() {
        val summary = BatchSummary(
            total = 3,
            succeeded = 2,
            failed = 1,
            cancelled = false,
            originalBytes = 30L * 1024 * 1024,
            resultBytes = 12L * 1024 * 1024
        )

        assertEquals(18L * 1024 * 1024, summary.savedBytes)
        assertEquals("18.0 MB", summary.formattedSavedBytes)
        assertFalse(summary.allSucceeded)
    }

    @Test
    fun summaryWithoutSuccessIsNotAllSucceeded() {
        val summary = BatchSummary(
            total = 2,
            succeeded = 0,
            failed = 2,
            cancelled = true,
            originalBytes = 0L,
            resultBytes = 0L
        )

        assertFalse(summary.allSucceeded)
        assertTrue(summary.cancelled)
    }

    @Test
    fun retryRecomputeUpdatesTotalsAndDropsStaleCancelFlag() {
        // L2 回归：保存失败重试成功后，汇总必须按条目现状重算；
        // 已没有 CANCELLED 条目时不能再显示「已取消」。
        val retriedDone = BatchItem(
            uri = uri, displayName = "retried.mp4", status = BatchItemStatus.DONE,
            originalSize = 100L, resultSize = 40L
        )
        val stillQueuedCancelled = BatchItem(
            uri = uri, displayName = "left.mp4", status = BatchItemStatus.CANCELLED
        )
        val failed = BatchItem(
            uri = uri, displayName = "failed.mp4", status = BatchItemStatus.FAILED
        )
        val summary = BatchSummary(
            total = 3, succeeded = 1, failed = 1, cancelled = true,
            originalBytes = 100L, resultBytes = 40L
        )

        val withCancelledItem = summary.recomputedFor(listOf(retriedDone, failed, stillQueuedCancelled))
        assertTrue("队列里还有未处理的条目时保留「已取消」", withCancelledItem.cancelled)

        val allDone = summary.recomputedFor(
            listOf(
                retriedDone,
                retriedDone.copy(displayName = "second.mp4", originalSize = 60L, resultSize = 20L)
            )
        )
        assertEquals(2, allDone.succeeded)
        assertEquals(0, allDone.failed)
        assertFalse("所有条目都已完成后不应残留「已取消」", allDone.cancelled)
        assertEquals(160L, allDone.originalBytes)
        assertEquals(60L, allDone.resultBytes)
        assertEquals(100L, allDone.savedBytes)
    }

    @Test
    fun galleryFallbackSavesOnlyListsSuccessfulFallbackItems() {
        // Y1 回归：自定义目录不可写而改存相册的条目是 DONE（不是 FAILED），
        // 汇总页需要单独识别它们并显示真实落点。
        val fallback = BatchItem(
            uri = uri, displayName = "fallback.mp4", status = BatchItemStatus.DONE,
            saveFallbackReason = "Folder not writable"
        )
        val plainDone = BatchItem(uri = uri, displayName = "plain.mp4", status = BatchItemStatus.DONE)
        val failed = BatchItem(
            uri = uri, displayName = "failed.mp4", status = BatchItemStatus.FAILED,
            saveFallbackReason = "Folder not writable"
        )

        assertEquals(listOf(fallback), listOf(fallback, plainDone, failed).galleryFallbackSaves())
        assertTrue(emptyList<BatchItem>().galleryFallbackSaves().isEmpty())
    }

    @Test
    fun wakeLockTimeoutStaysSaneAfterTheQueueLimitWasRemoved() {
        // 队列不限条数后，唤醒锁时长不能再由「条数 × 单条超时」推导（会溢出成负数），
        // 必须是固定正数，且不短于单条超时。
        assertTrue(BatchLimits.WAKE_LOCK_TIMEOUT_MS > 0)
        assertTrue(BatchLimits.WAKE_LOCK_TIMEOUT_MS >= BatchLimits.ITEM_TIMEOUT_MS)
    }

    @Test
    fun pickerCeilingIsPositiveAndNotTiedToTheQueueLimit() {
        // 只测纯函数：pickerMaxItems() 会读 Build.VERSION / MediaStore，
        // 在 JVM 单测里属于「not mocked」的平台调用，不适合在这里断言。
        // 平台返回 0 / 1（异常值）时必须收敛到 2，否则 AndroidX 的
        // require(maxItems > 1) 会在组合期抛异常。
        assertEquals(2, BatchLimits.platformPickerMaxItems(0))
        assertEquals(2, BatchLimits.platformPickerMaxItems(1))
        assertEquals(2, BatchLimits.platformPickerMaxItems(2))
        assertEquals(150, BatchLimits.platformPickerMaxItems(150))
        assertTrue(BatchLimits.LEGACY_PICKER_MAX_ITEMS >= 2)
    }
}
