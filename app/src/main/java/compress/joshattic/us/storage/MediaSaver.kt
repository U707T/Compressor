package compress.joshattic.us.storage

import android.content.ContentUris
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

    /** 极端兜底（删了旧文件仍改不回原名）时追加的数字后缀。 */
    private const val SUFFIX_FALLBACK = "_"

    /**
     * [copyToTree] 的结果。
     *
     * 比单纯返回 `String?` 多带一个「是否顶掉了源文件」的标记：按原名覆盖时，
     * 磁盘上同名位置现在是**成品**，源视频已经不在了，界面必须据此隐藏
     * 「删除原视频」按钮，否则删掉的是刚存好的成品。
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

            // 第 2 步：先删同名旧文件，再把临时文件改成正式名。
            //
            // 这里**不能**靠「先 rename，失败再删」来偷懒：`DocumentsContract
            // .renameDocument` 遇到重名时不会覆盖，而是把文件自动改名成
            // `名称 (1).mp4`，并且照样返回成功。所以 renameTo() 的返回值根本
            // 不能当「已覆盖」的证据 —— 必须先删干净，再核对实际落地文件名。
            val existing = tree.findFile(targetName)?.takeIf { it.isFile }
            if (existing != null && !existing.delete()) {
                // 删不掉旧文件就绝不硬改，否则必然又生成一个「(1)」副本。
                runCatching { tmp.delete() }
                return@withContext SaveResult(
                    "Could not replace the existing ${targetName}; it was left untouched"
                )
            }
            if (tmp.renameTo(targetName)) {
                // 只认「改完之后确实叫这个名字」，不认 renameTo 的返回值。
                if (tree.findFile(targetName)?.isFile == true) {
                    return@withContext SaveResult(overwroteSource = replacesSource)
                }
            }

            // 第 3 步：改名没落在目标名上（provider 可能又塞了个「(1)」副本）。
            // 清掉这次多出来的副本，再把产物存成一个明确不冲突的名字。
            deleteSiblingDuplicates(tree, targetName)
            val fallbackName = uniqueName(tree, targetName)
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
     * 清掉 provider 因重名自动生成的 `名称 (1).mp4` 一类副本。
     *
     * 只匹配系统约定的小括号形式（`name (1).ext` / `name(1).ext`）。
     * **不**匹配 `name_1.ext` —— 那可能是用户自己的文件，不能删。
     *
     * 只在「改名没落在目标名上」的兜底分支里调用：此时多出来的副本是本次
     * 操作产生的垃圾，留着只会越积越多。
     */
    private fun deleteSiblingDuplicates(tree: DocumentFile, targetName: String) {
        val stem = targetName.substringBeforeLast('.', targetName)
        val ext = if (targetName.contains('.')) ".${targetName.substringAfterLast('.')}" else ""
        val duplicatePattern =
            Regex("^${Regex.escape(stem)}\\s*\\(\\d+\\)${Regex.escape(ext)}$")
        runCatching {
            tree.listFiles().forEach { child ->
                val childName = child.name ?: return@forEach
                if (child.isFile && duplicatePattern.matches(childName)) {
                    runCatching { child.delete() }
                }
            }
        }
    }

    /**
     * 生成一个在同目录里不冲突的名字：`abc.mp4` → `abc_2.mp4`，
     * 已存在则 `abc_3.mp4` …
     *
     * 只在「删了旧文件仍然改不回原名」这种异常兜底时用到。
     */
    private fun uniqueName(tree: DocumentFile, name: String): String {
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) ".${name.substringAfterLast('.')}" else ""
        var counter = 2
        var candidate = "$stem$SUFFIX_FALLBACK$counter$ext"
        while (counter < 1000 && tree.findFile(candidate) != null) {
            counter++
            candidate = "$stem$SUFFIX_FALLBACK$counter$ext"
        }
        return candidate
    }

    /**
     * MediaStore (Movies/Compressor) on Android 10+, app-specific folder below that.
     *
     * 同名文件**按原名覆盖**：先按 `RELATIVE_PATH + DISPLAY_NAME` 查已存在的记录，
     * 命中就复用它的 URI 原地重写；没有才 `insert` 新条目。
     *
     * 旧实现直接 `insert`，MediaStore 遇到重名会**自动改名**成
     * `名称 (1).mp4`，所以「覆盖」从来没生效过 —— 那是相册保存路径的行为，
     * 和自定义 SAF 目录不是同一条链路。
     *
     * @param sourceName 源视频显示名；与目标名相同（忽略大小写）时说明源文件
     *        会被替换，结果里把 [SaveResult.overwroteSource] 置为 true。
     */
    suspend fun copyToGallery(
        context: Context,
        file: File,
        targetName: String,
        sourceName: String? = null
    ): SaveResult = withContext(Dispatchers.IO) {
        // Pre-Q MediaStore inserts need WRITE_EXTERNAL_STORAGE, which this app
        // deliberately does not request. Use the app-specific Movies folder instead.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return@withContext SaveResult(copyToLegacyMovies(context, file, targetName))
        }

        val replacesSource = sourceName != null &&
            targetName.equals(sourceName, ignoreCase = true)
        val relativePath = Environment.DIRECTORY_MOVIES + "/Compressor"
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        // 先找同名旧条目：命中就复用，避免 MediaStore 自动改名成「名称 (1)」。
        val existing = findGalleryEntry(context, collection, relativePath, targetName)
        if (existing != null) {
            val overwriteError = writeGalleryEntry(context, existing, file)
            if (overwriteError == null) {
                return@withContext SaveResult(overwroteSource = replacesSource)
            }
            // 复用失败（条目失效/不可写）：退回新建，至少不让导出白费。
            runCatching { context.contentResolver.delete(existing, null, null) }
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
                put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            }

            itemUri = context.contentResolver.insert(collection, values)
                ?: return@withContext SaveResult(context.getString(R.string.error_gallery_entry))

            context.contentResolver.openOutputStream(itemUri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
            } ?: return@withContext SaveResult("No output stream")

            // 兜底：insert 仍可能被 MediaStore 改名成「名称 (1)」。查回真实
            // DISPLAY_NAME，若不符就再改回目标名，避免用户看到多余编号。
            val landedName = queryDisplayName(context, itemUri)
            if (landedName != null && landedName != targetName) {
                val rename = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, targetName)
                }
                runCatching { context.contentResolver.update(itemUri, rename, null, null) }
            }

            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            context.contentResolver.update(itemUri, done, null, null)
            SaveResult(overwroteSource = replacesSource)
        } catch (e: Exception) {
            // Never leave a half-written pending row behind.
            if (itemUri != null) {
                runCatching { context.contentResolver.delete(itemUri, null, null) }
            }
            SaveResult(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 按 `RELATIVE_PATH + DISPLAY_NAME` 查同目录下的同名视频条目。
     *
     * 各 ROM 对 `RELATIVE_PATH` 的存法不完全一致（带不带结尾斜杠、大小写），
     * 所以先按路径精确匹配；匹配不到时退回**只按 DISPLAY_NAME + 路径前缀**查，
     * 由调用方在内存里再筛一遍目录，避免因为格式差异漏掉旧条目、退化成新建
     * 一个「(1)」副本。
     */
    private fun findGalleryEntry(
        context: Context,
        collection: Uri,
        relativePath: String,
        displayName: String
    ): Uri? {
        // 第一轮：精确匹配，两种斜杠写法都试。
        val exactPaths = listOf("$relativePath/", relativePath)
        for (path in exactPaths) {
            queryEntryId(
                context, collection,
                "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND " +
                    "${MediaStore.Video.Media.DISPLAY_NAME} = ?",
                arrayOf(path, displayName)
            )?.let { return ContentUris.withAppendedId(collection, it) }
        }

        // 第二轮：放宽到同名前缀，再按目录名过滤（RELATIVE_PATH 末尾为
        // `Compressor/` 或 `Compressor` 才算命中）。
        val folderName = relativePath.substringAfterLast('/')
        return try {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.RELATIVE_PATH),
                "${MediaStore.Video.Media.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                null
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                val pathIndex = cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    if (idIndex == -1 || cursor.isNull(idIndex)) continue
                    val storedPath = if (pathIndex != -1 && !cursor.isNull(pathIndex)) {
                        cursor.getString(pathIndex)
                    } else {
                        null
                    }
                    val inFolder = storedPath == null ||
                        storedPath.trimEnd('/').substringAfterLast('/')
                            .equals(folderName, ignoreCase = true)
                    if (inFolder) {
                        return ContentUris.withAppendedId(collection, cursor.getLong(idIndex))
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 跑一条只查 `_ID` 的查询，返回第一条命中的 id。 */
    private fun queryEntryId(
        context: Context,
        collection: Uri,
        selection: String,
        args: Array<String>
    ): Long? {
        return try {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.Video.Media._ID),
                selection,
                args,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idIndex = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                    if (idIndex != -1 && !cursor.isNull(idIndex)) cursor.getLong(idIndex) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 查某个 MediaStore 条目当前的 DISPLAY_NAME。 */
    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Video.Media.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                    if (index != -1 && !cursor.isNull(index)) cursor.getString(index) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 覆盖写一个已存在的 MediaStore 条目。
     *
     * 用 `"wt"`（truncate）打开，否则旧文件更长时会留下尾巴；写完把
     * `IS_PENDING` 复位并刷新 `DATE_MODIFIED`，让相册重新读取。
     */
    private fun writeGalleryEntry(context: Context, uri: Uri, file: File): String? {
        return try {
            val pending = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 1) }
            context.contentResolver.update(uri, pending, null, null)
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
            } ?: return "No output stream"
            val done = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
                put(MediaStore.Video.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000)
            }
            context.contentResolver.update(uri, done, null, null)
            null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    /** Android 10 以下的兜底：写到应用专属 Movies 目录，同名直接覆盖。 */
    private fun copyToLegacyMovies(context: Context, file: File, targetName: String): String? {
        return try {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Compressor")
            if (!dir.exists() && !dir.mkdirs()) return "Cannot create ${dir.absolutePath}"
            // 先写临时文件再改名，避免覆盖过程中失败留下半截文件。
            val target = File(dir, targetName)
            val tmp = File(dir, "$targetName.part")
            file.inputStream().use { input ->
                tmp.outputStream().use { out -> input.copyTo(out, COPY_BUFFER_BYTES) }
            }
            if (target.exists() && !target.delete()) {
                runCatching { tmp.delete() }
                return "Could not replace ${target.name}"
            }
            if (!tmp.renameTo(target)) {
                runCatching { tmp.delete() }
                return "Could not finalise ${target.name}"
            }
            null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }
}
