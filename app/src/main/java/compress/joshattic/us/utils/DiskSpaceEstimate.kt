package compress.joshattic.us.utils

/** 容量预检是为哪一步做的：单条保存，还是批量开始。 */
enum class DiskSpacePurpose { SINGLE_SAVE, BATCH_START }

/**
 * 保存前容量预检的结论。
 *
 * [requiredBytes] 是**估算值**（按目标大小/成品大小推算），文案必须写明「估算」；
 * [freeBytes] 为 -1 表示无法读取目标卷剩余空间，此时不应拦截用户。
 */
data class DiskSpaceWarning(
    val purpose: DiskSpacePurpose,
    val requiredBytes: Long,
    val freeBytes: Long,
    val targetLabel: String? = null
)

/**
 * 保存前容量预检的纯计算部分。
 *
 * 目标大小只是编码前的估算（硬件编码器会有偏差），所以这里只做「明显不够」的
 * 粗判：估算需求 + 固定余量，避免把用户正常保存挡在门外。
 */
object DiskSpaceEstimate {

    /** 单条保存的余量：新副本写盘期间还需要缓冲区/元数据。 */
    const val SAVE_MARGIN_BYTES = 32L * 1024 * 1024

    /** 批量的固定余量：临时文件、缩略图、目录项等。 */
    const val BATCH_MARGIN_BYTES = 64L * 1024 * 1024

    private const val MIN_TARGET_MB = 0.1f
    private const val MAX_TARGET_MB = 1_000_000f
    private const val MAX_ITEM_COUNT = 100_000

    fun perItemBytes(targetSizeMb: Float): Long {
        val safeMb = targetSizeMb.takeIf { it.isFinite() }?.coerceIn(MIN_TARGET_MB, MAX_TARGET_MB)
            ?: MIN_TARGET_MB
        val bytes = safeMb.toDouble() * 1024.0 * 1024.0
        return bytes.toLong().coerceAtLeast(1L)
    }

    /**
     * 单条保存：成品已经编码完成，只按实际成品大小 + 余量估算目标卷需求。
     * （临时文件在 cacheDir，正常情况下与外部存储同属一块模拟存储，这里一并按
     * 目标卷的可用空间做保守判断。）
     */
    fun saveRequiredBytes(outputBytes: Long): Long =
        outputBytes.coerceAtLeast(0L) + SAVE_MARGIN_BYTES

    /**
     * 批量：`targetSizeMb × 待保存条数 + 余量`，再额外加一条的在途临时成品。
     * 目标大小是估算值，不是承诺。
     */
    fun batchRequiredBytes(itemCount: Int, targetSizeMb: Float): Long {
        val count = itemCount.coerceIn(1, MAX_ITEM_COUNT)
        val perItem = perItemBytes(targetSizeMb)
        val total = perItem.toDouble() * count.toDouble()
        if (total >= Long.MAX_VALUE.toDouble() / 2) return Long.MAX_VALUE
        return total.toLong() + perItem + BATCH_MARGIN_BYTES
    }

    /** 读不到剩余空间（-1）时不做判断；只有明确不足才返回 true。 */
    fun isInsufficient(freeBytes: Long, requiredBytes: Long): Boolean =
        freeBytes >= 0L && requiredBytes > 0L && freeBytes < requiredBytes
}
