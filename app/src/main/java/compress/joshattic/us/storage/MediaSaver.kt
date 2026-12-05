package compress.joshattic.us.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import compress.joshattic.us.R
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Writes a finished export to one of the three supported destinations.
 *
 * Every function returns `null` on success or a human readable reason on
 * failure, so callers can decide between retrying, falling back or surfacing an
 * error without catching exceptions.
 */
object MediaSaver {

    private const val COPY_BUFFER_BYTES = 1024 * 1024

    /** 极端兜底（删了旧文件仍改不回原名）时追加的数字后缀前缀。 */
    private const val SUFFIX_FALLBACK = "_"

    /**
     * [copyToTree] 的结果。
     *
     * 比单纯返回 `String?` 多带一个「是否顶掉了源文件」的标记：
     * 按原名覆盖时，磁盘上同名位置现在是**成品**，源视频已经不在了，
     * 界面必须据此隐藏「删除原视频」按钮，否则删的是刚存好的成品。
     *
     * @param error null 表示成功，否则是人类可读的失败原因。
     * @param overwroteSource 目标名与源视频同名、且确实替换掉了它。
     */
    data class SaveResult(
        val error: String? = null,
        val overwroteSource: Boolean = false
    ) {
        val isSuccess: Boolean get() = error == null
    }

    /** User-picked destination via `CreateDocument`. */
    suspend fun copyToUri(context: Context, targetUri: Uri, file: File): String? =
        withContext(Dispatchers.IO) {
            try {
                context.contentResolver.openOutputStream(targetUri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
                } ?: return@withContext "No output stream"
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
        }

    /**
     * User-picked SAF folder.
     *
     * 同名文件**按原名覆盖**（包括目标名恰好等于源视频名的情况）。
     *
     * 覆盖是串行的、失败安全的，顺序固定为：
     *
     * 1. 先把完整内容写进 `.part` 临时文件 —— 这一步失败只丢临时文件，
     *    目标位置上的旧文件原封不动。
     * 2. 先尝试直接 `rename` 到目标名。很多 provider 支持「改名即覆盖」，
     *    这样连删除都不需要，风险最低。
     * 3. 只有当 provider 拒绝覆盖式改名时，才删掉同名旧文件再改名。
     * 4. 若删除后改名仍然失败，把 `.part` 改成一个不冲突的名字保留下来，
     *    并返回错误 —— 数据仍在，只是名字不同，绝不静默丢成品。
     *
     * 也就是说，任何时刻磁盘上都至少有一份**完整**的文件，不存在
     * 「删了旧的、新的还没写完」的空窗。
     *
     * @param sourceName 源视频显示名。目标名与它相同（忽略大小写）时，
     *        覆盖意味着源视频被替换，结果里会把 [SaveResult.overwroteSource]
     *        置为 true，让界面隐藏「删除原视频」。
     */
    suspend fun copyToTree(
        context: Context,
        treeUri: Uri,
        file: File,
        targetName: String,
        sourceName: String? = null
    ): SaveResult = withContext(Dispatchers.IO) {
        // 目标名与源视频同名 → 覆盖成功后源文件就不存在了，要通知上层。
        val replacesSource = sourceName != null &&
            targetName.equals(sourceName, ignoreCase = true)
        try {
            val tree = DocumentFile.fromTreeUri(context, treeUri)
            if (tree == null || !tree.canWrite()) {
                return@withContext SaveResult("Folder not writable")
            }

            // 临时名加进程内唯一后缀，避免和用户自己叫 xxx.part 的文件撞名被误删。
            val tmpName = "${targetName.substringBeforeLast('.')}.${System.nanoTime()}.part"
            val tmp = tree.createFile("video/mp4", tmpName)
                ?: return@withContext SaveResult(context.getString(R.string.error_gallery_entry))
            val writeError: String? = try {
                val out = context.contentResolver.openOutputStream(tmp.uri)
                if (out == null) {
                    "No output stream"
                } else {
                    out.use { o ->
                        file.inputStream().use { input -> input.copyTo(o, COPY_BUFFER_BYTES) }
                    }
                    null
                }
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            if (writeError != null) {
                // 写入失败：清掉半截临时文件，目标位置上的旧文件保持不动
                runCatching { tmp.delete() }
                return@withContext SaveResult(writeError)
            }

            // 第 2 步：优先「改名即覆盖」，不需要先删任何东西。
            if (tmp.renameTo(targetName)) {
                return@withContext SaveResult(overwroteSource = replacesSource)
            }

            // 第 3 步：provider 不支持覆盖式改名 —— 此时才删同名旧文件，然后重试。
            val existing = tree.findFile(targetName)?.takeIf { it.isFile }
            if (existing != null) runCatching { existing.delete() }
            if (tmp.renameTo(targetName)) {
                return@withContext SaveResult(overwroteSource = replacesSource)
            }

            // 第 4 步：删了也改不回去，保留完整产物，别让用户白等一场导出。
            val fallbackName = uniqueName(tree, targetName, SUFFIX_FALLBACK)
            if (tmp.renameTo(fallbackName)) {
                return@withContext SaveResult("Rename failed; output saved as $fallbackName")
            }
            runCatching { tmp.delete() }
            SaveResult("Rename failed; output was not saved")
        } catch (e: Exception) {
            SaveResult(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 生成一个在同目录里不冲突的名字：`abc.mp4` + `_2`
     * → `abc_2.mp4`；若已存在则 `abc_3.mp4` …
     *
     * 只在「删了旧文件仍然改不回原名」这种异常兜底时用到。
     */
    private fun uniqueName(tree: DocumentFile, name: String, suffix: String): String {
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) ".${name.substringAfterLast('.')}" else ""
        var counter = 2
        var candidate = "$stem$suffix$counter$ext"
        // 上限只是防御：正常情况一两次就命中空位。
        while (counter < 1000 && tree.findFile(candidate) != null) {
            counter++
            candidate = "$stem$suffix$counter$ext"
        }
        return candidate
    }

    /** MediaStore (Movies/Compressor) on Android 10+, app-specific folder below that. */
    suspend fun copyToGallery(
        context: Context,
        file: File,
        targetName: String
    ): String? = withContext(Dispatchers.IO) {
        // Pre-Q MediaStore inserts need WRITE_EXTERNAL_STORAGE, which this app
        // deliberately does not request. Use the app-specific Movies folder instead.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return@withContext copyToLegacyMovies(context, file, targetName)
        }

        var itemUri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, targetName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
                if (!containsKey(MediaStore.Video.Media.DATE_MODIFIED)) {
                    put(MediaStore.Video.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000)
                }
                put(MediaStore.Video.Media.IS_PENDING, 1)
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/Compressor"
                )
            }

            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            itemUri = context.contentResolver.insert(collection, values)
                ?: return@withContext context.getString(R.string.error_gallery_entry)

            context.contentResolver.openOutputStream(itemUri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
            } ?: return@withContext "No output stream"

            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            context.contentResolver.update(itemUri, done, null, null)
            null
        } catch (e: Exception) {
            // Never leave a half-written pending row behind.
            if (itemUri != null) {
                runCatching { context.contentResolver.delete(itemUri, null, null) }
            }
            e.message ?: e.javaClass.simpleName
        }
    }

    private fun copyToLegacyMovies(context: Context, file: File, targetName: String): String? {
        return try {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Compressor")
            if (!dir.exists() && !dir.mkdirs()) return "Cannot create ${dir.absolutePath}"
            val target = File(dir, targetName)
            file.inputStream().use { input ->
                target.outputStream().use { out -> input.copyTo(out, COPY_BUFFER_BYTES) }
            }
            null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }
}
