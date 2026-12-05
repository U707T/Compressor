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

    /** 目标名与源视频同名时的避让后缀。 */
    private const val SUFFIX_COMPRESSED = "_compressed"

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
     * 覆盖同名文件的完整安全策略（1.8.2 之后又补了第 3 条）：
     *
     * 1. **先写 `.part`，写完再改名**：写到一半失败（空间不足 / provider 断连 /
     *    SD 卡拔出）只丢临时文件，旧的成品原样保留。
     * 2. **改名成功后才删旧文件**：rename 不支持时改用带时间戳的新名字，
     *    两份都留着，绝不先删后写。
     * 3. **绝不覆盖源视频本身**：如果用户把输出目录设成了源视频所在目录，
     *    又把文件名模板里的 `compressed` 去掉，目标名就会和源视频同名 ——
     *    这时旧逻辑会把**用户的原始视频**当成「旧成品」删掉。所以这里一旦
     *    发现 `targetName` 与源视频同名，直接改用带时间戳的新名字，
     *    宁可多一个文件，也不能动源文件。
     *
     * @param sourceName 源视频的显示名（含扩展名）。为 null 表示未知，此时
     *        只做前两条保护。
     */
    suspend fun copyToTree(
        context: Context,
        treeUri: Uri,
        file: File,
        targetName: String,
        sourceName: String? = null
    ): String? = withContext(Dispatchers.IO) {
        try {
            val tree = DocumentFile.fromTreeUri(context, treeUri)
            if (tree == null || !tree.canWrite()) return@withContext "Folder not writable"

            // 目标名与源视频同名 → 该名字已经被源文件占用，绝不能覆盖。
            // 加 `_compressed` 后缀（而不是时间戳），一眼能看出这是压缩产物；
            // 该名字若也已存在，再退到 `_compressed_2`、`_3` …
            val safeName = if (sourceName != null && targetName.equals(sourceName, ignoreCase = true)) {
                uniqueName(tree, targetName, SUFFIX_COMPRESSED)
            } else {
                targetName
            }

            val existing = tree.findFile(safeName)?.takeIf { it.isFile }
            // 临时名加进程内唯一后缀，避免和用户自己叫 xxx.part 的文件撞名被误删。
            val tmpName = "${safeName.substringBeforeLast('.')}.${System.nanoTime()}.part"
            val tmp = tree.createFile("video/mp4", tmpName)
                ?: return@withContext context.getString(R.string.error_gallery_entry)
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
                // 写入失败：清掉半截临时文件，旧成品保持不动
                runCatching { tmp.delete() }
                return@withContext writeError
            }
            if (!tmp.renameTo(safeName)) {
                // 某些 provider 不支持 renameTo：不要先删旧成品。
                // 退回同目录一个不冲突的新名字（`_2`、`_3` …），两份都保留。
                val fallbackName = uniqueName(tree, safeName, SUFFIX_COMPRESSED)
                if (!tmp.renameTo(fallbackName)) {
                    runCatching { tmp.delete() }
                    return@withContext "Rename failed; existing output was preserved"
                }
                return@withContext null
            }
            // 临时文件已经成功改成正式名，现在再删旧成品；失败只会留下两份，不丢用户数据。
            if (existing != null) runCatching { existing.delete() }
            null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    /**
     * 生成一个在同目录里不冲突的名字：`abc.mp4` + `_compressed`
     * → `abc_compressed.mp4`；若已存在则 `abc_compressed_2.mp4`、`_3` …
     *
     * 比时间戳好认（用户能看出这是压缩产物），也不会因为连续两次导出
     * 落在同一毫秒而产生重名。
     */
    private fun uniqueName(tree: DocumentFile, name: String, suffix: String): String {
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) ".${name.substringAfterLast('.')}" else ""
        var candidate = "$stem$suffix$ext"
        var counter = 2
        // 上限只是防御：正常情况一两次就命中空位。
        while (counter < 1000 && tree.findFile(candidate) != null) {
            candidate = "$stem${suffix}_$counter$ext"
            counter++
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
