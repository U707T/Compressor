package compress.joshattic.us.storage

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 一条「导出成功、但保存失败」的成品记录。
 *
 * 文件本体由 [UnsavedOutputs] 移入应用私有的 `files/unsaved_batch/`，本记录只保存
 * 重新保存所需的元数据（实际文件名、源名、源 URI、当时配置的自定义目录）。
 * 记录与文件分开存放：索引在 `files/unsaved_outputs.tsv`，成品在
 * `files/unsaved_batch/`，后者随时可能被系统/用户清理，所以恢复列表必须与真实
 * 文件对账（[UnsavedOutputStore.reconcile]）。
 */
data class UnsavedOutputRecord(
    val id: String,
    val filePath: String,
    val displayName: String,
    val sourceName: String? = null,
    val sourceUriString: String? = null,
    /** 照片选择器 URI 解析出的真实 MediaStore 行，重试保存时优先用它判断源目录。 */
    val sourceOriginalUriString: String? = null,
    /** 保存失败时配置的自定义 SAF 目录；null 表示目标是相册。 */
    val treeUriString: String? = null,
    val sizeBytes: Long = 0L,
    val originalBytes: Long = 0L,
    val createdAt: Long = 0L,
    /** 最近一次重试保存失败的原因，用于列表里解释为什么还没恢复。 */
    val lastError: String? = null
) {
    val fileName: String
        get() = filePath.substringAfterLast('/').substringAfterLast('\\')
}

/**
 * 「未保存成品」索引的编解码与增删。
 *
 * 用简单的逐行 TSV + URL 编码，而不是 JSON：目录里可能同时有中英文/表情文件名，
 * URL 编码能保证换行、制表符、反斜杠都不会破坏格式；同时不依赖 Android 的
 * `org.json`，因此这部分逻辑可以在纯 JVM 单测里直接验证。
 */
object UnsavedOutputStore {

    const val FILE_NAME = "unsaved_outputs.tsv"

    /** 列表上限：成品体积大，索引再长也没有意义，保留最近 N 条即可。 */
    const val MAX_RECORDS = 20

    private const val HEADER = "v1"
    private const val FIELD_COUNT = 11

    fun file(filesDir: File): File = File(filesDir, FILE_NAME)

    fun read(filesDir: File): List<UnsavedOutputRecord> =
        decode(readText(file(filesDir)))

    fun write(filesDir: File, records: List<UnsavedOutputRecord>) {
        writeText(file(filesDir), encode(records))
    }

    /** 编码为一行一条记录；空列表也会写出表头，便于区分「没有」和「文件损坏」。 */
    fun encode(records: List<UnsavedOutputRecord>): String {
        val builder = StringBuilder(HEADER)
        records.forEach { record ->
            builder.append('\n')
            builder.append(
                listOf(
                    record.id,
                    record.filePath,
                    record.displayName,
                    record.sourceName,
                    record.sourceUriString,
                    record.sourceOriginalUriString,
                    record.treeUriString,
                    record.sizeBytes.toString(),
                    record.originalBytes.toString(),
                    record.createdAt.toString(),
                    record.lastError
                ).joinToString("\t") { encodeField(it) }
            )
        }
        return builder.toString()
    }

    /** 容忍损坏/半截写入：解析不了的行直接跳过，绝不让一条坏记录挡住整个列表。 */
    fun decode(text: String): List<UnsavedOutputRecord> {
        if (text.isBlank()) return emptyList()
        val lines = text.split('\n').filter { it.isNotBlank() }
        if (lines.isEmpty() || lines.first().trim() != HEADER) return emptyList()
        return lines.drop(1).mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size != FIELD_COUNT) return@mapNotNull null
            val values = fields.map(::decodeField)
            val id = values[0].takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val path = values[1].takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = values[2].takeIf { it.isNotBlank() } ?: path.substringAfterLast('/')
            UnsavedOutputRecord(
                id = id,
                filePath = path,
                displayName = name,
                sourceName = values[3].ifBlank { null },
                sourceUriString = values[4].ifBlank { null },
                sourceOriginalUriString = values[5].ifBlank { null },
                treeUriString = values[6].ifBlank { null },
                sizeBytes = values[7].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                originalBytes = values[8].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                createdAt = values[9].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                lastError = values[10].ifBlank { null }
            )
        }
    }

    /**
     * 只保留成品仍在磁盘上的记录。
     *
     * 系统可能清理应用私有目录、用户也可能在文件管理器里删掉；列表不能继续展示
     * 点了必然失败的条目。条件用谓词注入，方便单测不碰真实文件系统。
     */
    fun reconcile(
        records: List<UnsavedOutputRecord>,
        exists: (String) -> Boolean
    ): List<UnsavedOutputRecord> = records.filter { exists(it.filePath) }

    /** 新记录置顶；同一文件或同一 id 的旧记录会被替换，超出上限的旧记录丢弃。 */
    fun upsert(
        records: List<UnsavedOutputRecord>,
        record: UnsavedOutputRecord,
        maxRecords: Int = MAX_RECORDS
    ): List<UnsavedOutputRecord> {
        val merged = records.filterNot {
            it.id == record.id || (it.filePath == record.filePath && record.filePath.isNotBlank())
        }
        val updated = listOf(record) + merged
        return if (maxRecords > 0) updated.take(maxRecords) else updated
    }

    fun remove(records: List<UnsavedOutputRecord>, id: String): List<UnsavedOutputRecord> =
        records.filterNot { it.id == id }

    fun find(records: List<UnsavedOutputRecord>, id: String): UnsavedOutputRecord? =
        records.firstOrNull { it.id == id }

    private fun encodeField(value: String?): String {
        if (value == null || value.isEmpty()) return ""
        return runCatching { URLEncoder.encode(value, "UTF-8") }.getOrDefault("")
    }

    private fun decodeField(value: String): String {
        if (value.isEmpty()) return ""
        return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault("")
    }

    internal fun readText(file: File): String = runCatching {
        if (file.isFile) file.readText(Charsets.UTF_8) else ""
    }.getOrDefault("")

    internal fun writeText(file: File, text: String) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(text, Charsets.UTF_8)
        }
    }
}
