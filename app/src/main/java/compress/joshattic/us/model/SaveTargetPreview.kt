package compress.joshattic.us.model

/**
 * 保存前对目标目录的预检结果。
 *
 * 1.9.6 起保存默认「按原名替换同名成品」、遇到源视频同名则改用唯一名，这些
 * 行为以前只在保存后才从结果页文案里看到。这里在真正写盘前先算一遍：
 * - [fileName] 预计落盘名（可能已是因为保护源而加的唯一后缀）；
 * - [existingOutput] 目标目录里已有同名成品，确认后会被替换；
 * - [willUseUniqueName] 实际名与模板名不同（保护源视频/队列输入）；
 * - [protectsSource] 同名目标是源视频，源视频绝不会被覆盖；
 * - [willFallbackToGallery] 配置的自定义目录不可写，实际会回退到相册。
 */
data class SaveTargetPreview(
    val fileName: String,
    val destinationLabel: String,
    val existingOutput: Boolean = false,
    val willUseUniqueName: Boolean = false,
    val protectsSource: Boolean = false,
    val willFallbackToGallery: Boolean = false
)
