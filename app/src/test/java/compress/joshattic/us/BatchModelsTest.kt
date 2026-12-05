package compress.joshattic.us

import compress.joshattic.us.model.BatchItem
import compress.joshattic.us.model.BatchItemStatus
import compress.joshattic.us.model.BatchLimits
import compress.joshattic.us.model.BatchSummary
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
    fun wakeLockTimeoutStaysSaneAfterTheQueueLimitWasRemoved() {
        // 队列不限条数后，唤醒锁时长不能再由「条数 × 单条超时」推导（会溢出成负数），
        // 必须是固定正数，且不短于单条超时。
        assertTrue(BatchLimits.WAKE_LOCK_TIMEOUT_MS > 0)
        assertTrue(BatchLimits.WAKE_LOCK_TIMEOUT_MS >= BatchLimits.ITEM_TIMEOUT_MS)
    }

    @Test
    fun pickerCeilingIsPositiveAndNotTiedToTheQueueLimit() {
        // 系统照片选择器的上限由平台决定，必须始终 ≥ 2，否则 AndroidX 的
        // require(maxItems > 1) 会在组合期抛异常。
        assertTrue(BatchLimits.pickerMaxItems() >= 2)
        // 平台返回 0 / 1（异常值）时也要被收敛到 2。
        assertEquals(2, BatchLimits.platformPickerMaxItems(0))
        assertEquals(2, BatchLimits.platformPickerMaxItems(1))
        assertEquals(150, BatchLimits.platformPickerMaxItems(150))
    }
}
