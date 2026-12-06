package compress.joshattic.us.storage

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 一条队列项的持久化快照。
 *
 * 只存恢复队列必需的信息，不存临时产出路径：进程被杀后 cacheDir 里的临时文件
 * 可能已被清理，未保存的成品另由 [UnsavedOutputStore] 记录。
 */
data class BatchQueueItemSnapshot(
    val uriString: String,
    val displayName: String,
    val originalSize: Long = 0L,
    val statusName: String = "PENDING",
    val outputName: String? = null,
    val sourceName: String? = null,
    val sourceUriString: String? = null,
    val sourceOriginalUriString: String? = null,
    val savedName: String? = null,
    val resultSize: Long = 0L,
    /** 实际落盘成品的 URI / 目录 / 落点标签；恢复后汇总页仍能播放与定位（A5/B5）。 */
    val savedUri: String? = null,
    val savedLocationUri: String? = null,
    val savedLocationLabel: String? = null
)

/** 一次中断的批量任务：队列、当时处理到第几条、该条进度。 */
data class BatchQueueSnapshot(
    val items: List<BatchQueueItemSnapshot> = emptyList(),
    val currentIndex: Int = -1,
    val currentProgress: Float = 0f,
    val savedAt: Long = 0L
)

/**
 * 批量队列断点快照的编解码。
 *
 * 进程被系统回收时 ViewModel 不会收到任何回调，唯一能让「跑了几小时的长批量」
 * 重新出现的方式是周期性把队列写盘。这里沿用 [UnsavedOutputStore] 的
 * 逐行 TSV + URL 编码格式（纯 JVM、可单测、不依赖 Android JSON）。
 */
object BatchQueueStore {

    const val FILE_NAME = "batch_queue.tsv"

    private const val HEADER = "v2"
    private const val ITEM_FIELD_COUNT = 13

    fun file(filesDir: File): File = File(filesDir, FILE_NAME)

    fun read(filesDir: File): BatchQueueSnapshot? =
        decode(readText(file(filesDir)))

    fun write(filesDir: File, snapshot: BatchQueueSnapshot) {
        writeText(file(filesDir), encode(snapshot))
    }

    fun clear(filesDir: File) {
        runCatching { val file = file(filesDir); if (file.exists()) file.delete() }
    }

    fun encode(snapshot: BatchQueueSnapshot): String {
        val builder = StringBuilder(HEADER)
        builder.append('\t').append(snapshot.currentIndex)
        builder.append('\t').append(formatFloat(snapshot.currentProgress))
        builder.append('\t').append(snapshot.savedAt)
        snapshot.items.forEach { item ->
            builder.append('\n')
            builder.append(
                listOf(
                    item.uriString,
                    item.displayName,
                    item.originalSize.toString(),
                    item.statusName,
                    item.outputName,
                    item.sourceName,
                    item.sourceUriString,
                    item.sourceOriginalUriString,
                    item.savedName,
                    item.resultSize.toString(),
                    item.savedUri,
                    item.savedLocationUri,
                    item.savedLocationLabel
                ).joinToString("\t") { encodeField(it) }
            )
        }
        return builder.toString()
    }

    /** 队列为空/表头损坏时返回 null，调用方不得据此弹出「恢复」提示。 */
    fun decode(text: String): BatchQueueSnapshot? {
        if (text.isBlank()) return null
        val lines = text.split('\n').filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        val header = lines.first().split('\t')
        if (header.size < 4 || header[0].trim() != HEADER) return null
        val currentIndex = header[1].toIntOrNull() ?: -1
        val currentProgress = header[2].toFloatOrNull() ?: 0f
        val savedAt = header[3].toLongOrNull() ?: 0L
        val items = lines.drop(1).mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size != ITEM_FIELD_COUNT) return@mapNotNull null
            val values = fields.map(::decodeField)
            val uri = values[0].takeIf { it.isNotBlank() } ?: return@mapNotNull null
            BatchQueueItemSnapshot(
                uriString = uri,
                displayName = values[1].ifBlank { uri.substringAfterLast('/') },
                originalSize = values[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                statusName = values[3].ifBlank { "PENDING" },
                outputName = values[4].ifBlank { null },
                sourceName = values[5].ifBlank { null },
                sourceUriString = values[6].ifBlank { null },
                sourceOriginalUriString = values[7].ifBlank { null },
                savedName = values[8].ifBlank { null },
                resultSize = values[9].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                savedUri = values[10].ifBlank { null },
                savedLocationUri = values[11].ifBlank { null },
                savedLocationLabel = values[12].ifBlank { null }
            )
        }
        if (items.isEmpty()) return null
        return BatchQueueSnapshot(
            items = items,
            currentIndex = currentIndex.coerceIn(-1, items.size - 1),
            currentProgress = currentProgress.coerceIn(0f, 1f),
            savedAt = savedAt
        )
    }

    private fun formatFloat(value: Float): String =
        String.format(java.util.Locale.US, "%.3f", value.coerceIn(0f, 1f))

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
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
