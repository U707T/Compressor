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

    /** User-picked SAF folder. */
    suspend fun copyToTree(
        context: Context,
        treeUri: Uri,
        file: File,
        targetName: String
    ): String? = withContext(Dispatchers.IO) {
        try {
            val tree = DocumentFile.fromTreeUri(context, treeUri)
            if (tree == null || !tree.canWrite()) return@withContext "Folder not writable"
            // 先写临时名、写完再改名，最后才删旧文件：
            // 旧实现是「先删同名旧成品 → 再写新文件」，写到一半失败（空间不足、
            // provider 断连、SD 卡/USB 移除）就把上一次保存好的输出弄丢了。
            val existing = tree.findFile(targetName)?.takeIf { it.isFile }
            val tmpName = "$targetName.part"
            tree.findFile(tmpName)?.takeIf { it.isFile }?.delete()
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
            if (!tmp.renameTo(targetName)) {
                // 某些 provider 不支持 renameTo：不要先删旧成品。
                // 退回同目录一个不冲突的新名字，至少两份都保留，用户可手动清理旧版本。
                val fallbackName = targetName.substringBeforeLast('.', targetName) +
                    "_" + System.currentTimeMillis() +
                    if (targetName.contains('.')) ".${targetName.substringAfterLast('.')}" else ""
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
