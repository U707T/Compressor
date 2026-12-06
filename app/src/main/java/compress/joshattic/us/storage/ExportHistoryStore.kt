package compress.joshattic.us.storage

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 一次保存尝试的历史记录。
 *
 * 结果页/汇总页只能看到「本次」成品；相册或自定义目录里到底哪个文件是刚压的，
 * 用户离开结果页后就无从查起。这里记录最近 [ExportHistoryStore.MAX_RECORDS] 次
 * 保存尝试（成功与失败都记），设置页据此提供「再次分享/定位」。
 *
 * URI 会失效（用户删除、系统清理、授权撤销），历史因此只读展示；打开失败时
 * 由 UI 提示，而不是假装还能用。
 */
data class ExportHistoryEntry(
    val id: String,
    val savedAt: Long,
    val fileName: String?,
    /** 展示用落点标签（相册 / 自定义目录名）。 */
    val locationLabel: String? = null,
    val sizeBytes: Long = 0L,
    val originalBytes: Long = 0L,
    /** [ExportHistoryStore.STATUS_SAVED] 或 [ExportHistoryStore.STATUS_FAILED]。 */
    val status: String = ExportHistoryStore.STATUS_SAVED,
    /** 成品文件 URI（相册 MediaStore 行、SAF 文档或 file://）。 */
    val uriString: String? = null,
    /** 所在目录 URI（SAF tree 或相册文件夹），用于「打开所在目录」。 */
    val locationUriString: String? = null,
    val sourceName: String? = null,
    val error: String? = null
) {
    val succeeded: Boolean get() = status == ExportHistoryStore.STATUS_SAVED
}

/** 导出历史的编解码与追加/裁剪，和 [UnsavedOutputStore] 一样不依赖 Android。 */
object ExportHistoryStore {

    const val FILE_NAME = "export_history.tsv"

    /** 设置页列表上限；只保最近若干条，避免越积越长。 */
    const val MAX_RECORDS = 30

    const val STATUS_SAVED = "saved"
    const val STATUS_FAILED = "failed"

    private const val HEADER = "v1"
    private const val FIELD_COUNT = 11

    fun file(filesDir: File): File = File(filesDir, FILE_NAME)

    fun read(filesDir: File): List<ExportHistoryEntry> =
        decode(readText(file(filesDir)))

    fun write(filesDir: File, entries: List<ExportHistoryEntry>) {
        writeText(file(filesDir), encode(entries))
    }

    fun encode(entries: List<ExportHistoryEntry>): String {
        val builder = StringBuilder(HEADER)
        entries.forEach { entry ->
            builder.append('\n')
            builder.append(
                listOf(
                    entry.id,
                    entry.savedAt.toString(),
                    entry.fileName,
                    entry.locationLabel,
                    entry.sizeBytes.toString(),
                    entry.originalBytes.toString(),
                    entry.status,
                    entry.uriString,
                    entry.locationUriString,
                    entry.sourceName,
                    entry.error
                ).joinToString("\t") { encodeField(it) }
            )
        }
        return builder.toString()
    }

    fun decode(text: String): List<ExportHistoryEntry> {
        if (text.isBlank()) return emptyList()
        val lines = text.split('\n').filter { it.isNotBlank() }
        if (lines.isEmpty() || lines.first().trim() != HEADER) return emptyList()
        return lines.drop(1).mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size != FIELD_COUNT) return@mapNotNull null
            val values = fields.map(::decodeField)
            val id = values[0].takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val status = values[6].takeIf {
                it == STATUS_SAVED || it == STATUS_FAILED
            } ?: STATUS_SAVED
            ExportHistoryEntry(
                id = id,
                savedAt = values[1].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                fileName = values[2].ifBlank { null },
                locationLabel = values[3].ifBlank { null },
                sizeBytes = values[4].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                originalBytes = values[5].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                status = status,
                uriString = values[7].ifBlank { null },
                locationUriString = values[8].ifBlank { null },
                sourceName = values[9].ifBlank { null },
                error = values[10].ifBlank { null }
            )
        }
    }

    /** 最新记录置顶并裁剪到 [maxRecords]。 */
    fun prepend(
        entries: List<ExportHistoryEntry>,
        entry: ExportHistoryEntry,
        maxRecords: Int = MAX_RECORDS
    ): List<ExportHistoryEntry> {
        val merged = listOf(entry) + entries.filterNot { it.id == entry.id }
        return if (maxRecords > 0) merged.take(maxRecords) else merged
    }

    fun remove(entries: List<ExportHistoryEntry>, id: String): List<ExportHistoryEntry> =
        entries.filterNot { it.id == id }

    fun clear(): List<ExportHistoryEntry> = emptyList()

    private fun encodeField(value: String?): String {
        if (value == null || value.isEmpty()) return ""
        return runCatching { URLEncoder.encode(value, "UTF-8") }.getOrDefault("")
    }

    private fun decodeField(value: String): String {
        if (value.isEmpty()) return ""
        return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault("")
    }

    private fun readText(file: File): String = runCatching {
        if (file.isFile) file.readText(Charsets.UTF_8) else ""
    }.getOrDefault("")

    private fun writeText(file: File, text: String) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(text, Charsets.UTF_8)
        }
    }
}
