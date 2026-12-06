package compress.joshattic.us.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 保存前容量预检的纯 JVM 测试。 */
class DiskSpaceEstimateTest {

    @Test
    fun saveRequiredBytesEqualsOutputPlusMargin() {
        assertEquals(
            DiskSpaceEstimate.SAVE_MARGIN_BYTES,
            DiskSpaceEstimate.saveRequiredBytes(0L)
        )
        assertEquals(
            100_000_000L + DiskSpaceEstimate.SAVE_MARGIN_BYTES,
            DiskSpaceEstimate.saveRequiredBytes(100_000_000L)
        )
        assertEquals(
            DiskSpaceEstimate.SAVE_MARGIN_BYTES,
            DiskSpaceEstimate.saveRequiredBytes(-5L)
        )
    }

    @Test
    fun batchRequiredBytesScalesWithItemCountAndAddsMargin() {
        val oneItem = DiskSpaceEstimate.batchRequiredBytes(1, 100f)
        val tenItems = DiskSpaceEstimate.batchRequiredBytes(10, 100f)
        val perItem = DiskSpaceEstimate.perItemBytes(100f)

        // 10 条 = 10 × 每条 + 一条在途临时成品 + 固定余量
        assertEquals(
            10 * perItem + perItem + DiskSpaceEstimate.BATCH_MARGIN_BYTES,
            tenItems
        )
        assertEquals(perItem + perItem + DiskSpaceEstimate.BATCH_MARGIN_BYTES, oneItem)
        assertTrue(tenItems > oneItem)
    }

    @Test
    fun batchRequiredBytesCoercesSillyInputs() {
        assertEquals(
            DiskSpaceEstimate.batchRequiredBytes(1, 0.1f),
            DiskSpaceEstimate.batchRequiredBytes(0, 0.1f)
        )
        val huge = DiskSpaceEstimate.batchRequiredBytes(100_000, 1_000_000f)
        assertTrue(huge > 0L)
        val nan = DiskSpaceEstimate.batchRequiredBytes(3, Float.NaN)
        assertTrue(nan > 0L)
        assertTrue(DiskSpaceEstimate.perItemBytes(Float.POSITIVE_INFINITY) > 0L)
    }

    @Test
    fun isInsufficientOnlyWhenFreeIsKnownAndTooSmall() {
        assertTrue(DiskSpaceEstimate.isInsufficient(100L, 200L))
        assertFalse(DiskSpaceEstimate.isInsufficient(200L, 200L))
        assertFalse(DiskSpaceEstimate.isInsufficient(300L, 200L))
        // -1 / 负数表示无法读取剩余空间，不能据此拦截用户
        assertFalse(DiskSpaceEstimate.isInsufficient(-1L, 200L))
        assertFalse(DiskSpaceEstimate.isInsufficient(100L, 0L))
    }
}
