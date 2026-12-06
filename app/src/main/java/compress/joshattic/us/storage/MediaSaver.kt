package compress.joshattic.us.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import compress.joshattic.us.R
import compress.joshattic.us.model.SaveTargetPreview
import java.io.File
import java.util.Locale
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
     * Result of a save operation. The source is protected from same-name
     * collisions; [overwroteSource] remains explicit so the UI can suppress
     * deletion only if a future destination intentionally replaces the source.
     *
     * @param error null means success; otherwise a human-readable failure reason.
     * @param overwroteSource true only when this operation actually replaced the selected source.
     * @param savedName the name the destination actually accepted (may differ from the requested one).
     * @param replacedBytes bytes of an existing output that this save removed; null when
     *   nothing was replaced or the size could not be determined. Used for savings accounting.
     * @param fallbackReason set by the caller when the configured custom folder was
     *   unwritable and the file was saved to the gallery instead. Non-null on a
     *   successful result means "saved, but not where the user configured".
     * @param savedUri the finished video's own URI (MediaStore row, SAF document or
     *   `file://`), used by the result/summary screens to play it (A5).
     * @param locationUri a URI identifying the containing folder, used by
     *   "open containing folder" (A5). May be a media collection URI where the
     *   platform has no openable folder document.
     * @param locationLabel human readable landing spot ("Movies/Compressor" or the
     *   custom folder name) for summaries and export history.
     */
    data class SaveResult(
        val error: String? = null,
        val overwroteSource: Boolean = false,
        val savedName: String? = null,
        val replacedBytes: Long? = null,
        val fallbackReason: String? = null,
        val savedUri: Uri? = null,
        val locationUri: Uri? = null,
        val locationLabel: String? = null
    ) {
        val isSuccess: Boolean get() = error == null
    }

    /**
     * User-picked destination via `CreateDocument`.
     *
     * Returns the name the provider actually accepted plus the target URI so the
     * result screen and export history can show what was saved instead of the
     * template name. A target that resolves to the selected source document is
     * rejected before anything is written (see [isSameDocument]).
     */
    suspend fun copyToUri(
        context: Context,
        targetUri: Uri,
        file: File,
        sourceUri: Uri? = null
    ): SaveResult = withContext(Dispatchers.IO) {
        if (isSameDocument(context, targetUri, sourceUri)) {
            return@withContext SaveResult(context.getString(R.string.error_save_target_is_source))
        }
        try {
            context.contentResolver.openOutputStream(targetUri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
            } ?: return@withContext SaveResult("No output stream")
            SaveResult(
                savedName = sourceDisplayName(context, targetUri) ?: file.name,
                savedUri = targetUri,
                locationLabel = context.getString(R.string.output_location_selected)
            )
        } catch (e: Exception) {
            SaveResult(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * True when [targetUri] and [sourceUri] identify the same document or file.
     *
     * `CreateDocument` lets the user pick an existing file — including the source
     * video itself — as the save target. Writing there would destroy the original
     * while the result screen still offered "delete original video".
     */
    internal fun isSameDocument(context: Context, targetUri: Uri, sourceUri: Uri?): Boolean {
        if (sourceUri == null) return false
        if (targetUri == sourceUri) return true
        val targetPath = resolvableFilePath(context, targetUri)
        val sourcePath = resolvableFilePath(context, sourceUri)
        if (targetPath != null && sourcePath != null) {
            return runCatching {
                targetPath.canonicalPath == sourcePath.canonicalPath
            }.getOrDefault(false)
        }
        // Fallbacks for locations that cannot be mapped to a local path.
        val targetDocId = runCatching { DocumentsContract.getDocumentId(targetUri) }.getOrNull()
        val sourceDocId = runCatching { DocumentsContract.getDocumentId(sourceUri) }.getOrNull()
        if (targetDocId != null && targetDocId == sourceDocId) return true
        // Only compare MediaStore row ids between two real MediaStore URIs: ids
        // from different providers are unrelated and could collide by accident.
        val mediaAuthority = MediaStore.AUTHORITY
        if (targetUri.authority != mediaAuthority || sourceUri.authority != mediaAuthority) return false
        val targetId = runCatching { ContentUris.parseId(targetUri) }.getOrNull()
        val sourceId = runCatching { ContentUris.parseId(sourceUri) }.getOrNull()
        return targetId != null && targetId == sourceId
    }

    /**
     * Best-effort local file behind a `file://` or `content://` URI.
     *
     * A `CreateDocument` target is a SAF document URI; comparing its document id
     * with a `file://` or MediaStore source id alone never matches, so both sides
     * are mapped to their real path when possible.
     */
    private fun resolvableFilePath(context: Context, uri: Uri): File? {
        return try {
            when (uri.scheme?.lowercase(Locale.US)) {
                "file" -> uri.path?.let(::File)
                "content" -> {
                    val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                    val fromDocument = documentId?.let(::documentIdToFile)
                    if (fromDocument != null) {
                        fromDocument
                    } else {
                        val relativePath = queryRelativePath(context, uri)
                        val name = sourceDisplayName(context, uri)
                        if (relativePath == null || name == null) {
                            null
                        } else {
                            File(File(Environment.getExternalStorageDirectory(), relativePath), name)
                        }
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * User-picked SAF folder. An existing output may be replaced only after the
     * complete temporary copy has been written. If the target could be the source
     * video, or the name belongs to another video still queued for compression,
     * the output is kept under a unique name instead of deleting anything.
     */
    suspend fun copyToTree(
        context: Context,
        treeUri: Uri,
        file: File,
        targetName: String,
        sourceName: String? = null,
        sourceUri: Uri? = null,
        protectedSourceNames: Set<String> = emptySet()
    ): SaveResult = withContext(Dispatchers.IO) {
        try {
            val tree = DocumentFile.fromTreeUri(context, treeUri)
            if (tree == null || !tree.canWrite()) {
                return@withContext SaveResult("Folder not writable")
            }
            val treeLabel = tree.name?.takeIf { it.isNotBlank() }

            // Protect the source only when the destination is its own directory;
            // for unknown provider paths, conservatively treat a same-name hit as
            // the source rather than risking data loss.
            val effectiveSourceName = sourceName?.takeIf { it.isNotBlank() } ?: sourceDisplayName(context, sourceUri)
            val sameName = effectiveSourceName != null && targetName.equals(effectiveSourceName, ignoreCase = true)
            val normalizedProtected = protectedSourceNames
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotEmpty() }
                .toSet()
            val reservedInputName = targetName.lowercase(Locale.US) in normalizedProtected
            val sourceDir = sourceParentPath(context, sourceUri)
            val treeDir = treeDirectoryPath(treeUri)
            val sourceInTree = sourceDir != null && treeDir != null &&
                sourceDir.canonicalPath == treeDir.canonicalPath
            val protectSource = sameName && (sourceInTree || sourceDir == null || treeDir == null)

            val existing = tree.findFile(targetName)?.takeIf { it.isFile }
            // Size of the output this save may replace. Only reported when the old
            // file was actually removed, so savings accounting stays truthful (L3).
            val existingSize = existing?.length()?.takeIf { it > 0L }
            // Another queued video may live in this output folder; replacing it
            // would encode the wrong data for that item and delete the user's file.
            val protectQueuedInput = reservedInputName && existing != null
            // The source itself is only at risk when it lives in this tree (see
            // protectSource). When both directories resolve and differ, a file with
            // the target name here cannot be the source, so replacing it is the
            // intended "same name replaces the previous output" behaviour. Treating
            // every content:// source as unidentifiable made this path never
            // overwrite while the gallery/legacy paths did (1.10.1).
            val mustAvoidOverwrite = protectSource || protectQueuedInput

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

            if (mustAvoidOverwrite) {
                // Never delete a source or another queued input: keep the finished
                // encode under a clearly different name.
                val fallbackName = uniqueName(tree, targetName)
                if (tmp.renameTo(fallbackName) && tree.findFile(fallbackName)?.isFile == true) {
                    return@withContext SaveResult(
                        savedName = fallbackName,
                        savedUri = tree.findFile(fallbackName)?.uri,
                        locationUri = treeUri,
                        locationLabel = treeLabel
                    )
                }
                runCatching { tmp.delete() }
                return@withContext SaveResult("Rename failed; output was not saved")
            }

            // Provider rename semantics vary: some create a numbered duplicate
            // rather than replacing an existing destination. Avoid deleting the
            // old entry until this output is safely named.
            if (existing == null) {
                if (tmp.renameTo(targetName) && tree.findFile(targetName)?.isFile == true) {
                    return@withContext SaveResult(
                        savedName = targetName,
                        savedUri = tree.findFile(targetName)?.uri,
                        locationUri = treeUri,
                        locationLabel = treeLabel
                    )
                }
                val fallbackName = uniqueName(tree, targetName)
                if (tmp.renameTo(fallbackName)) {
                    return@withContext SaveResult(
                        savedName = fallbackName,
                        savedUri = tree.findFile(fallbackName)?.uri,
                        locationUri = treeUri,
                        locationLabel = treeLabel
                    )
                }
                runCatching { tmp.delete() }
                return@withContext SaveResult("Rename failed; output was not saved")
            }

            // Replace transactionally using a rollback name. Never delete the
            // previous complete file until the new temp has reached targetName.
            val rollbackName = uniqueName(tree, "${targetName.substringBeforeLast('.', targetName)}_previous.${targetName.substringAfterLast('.', "mp4")}")
            if (!existing.renameTo(rollbackName)) {
                runCatching { tmp.delete() }
                return@withContext SaveResult("Could not stage the existing ${targetName}; it was left untouched")
            }
            val stagedOld = tree.findFile(rollbackName)
            val installed = tmp.renameTo(targetName) && tree.findFile(targetName)?.isFile == true
            if (installed) {
                val removedOld = stagedOld?.let {
                    runCatching { it.delete() }.getOrDefault(false)
                } ?: true
                return@withContext SaveResult(
                    savedName = targetName,
                    replacedBytes = if (removedOld) existingSize else null,
                    savedUri = tree.findFile(targetName)?.uri,
                    locationUri = treeUri,
                    locationLabel = treeLabel
                )
            }

            // Roll back the previous file if the replacement could not be named.
            if (stagedOld?.renameTo(targetName) == true) {
                return@withContext SaveResult("Could not install new output; previous file was restored")
            }
            val fallbackName = uniqueName(tree, targetName)
            if (tmp.renameTo(fallbackName)) {
                return@withContext SaveResult(
                    savedName = fallbackName,
                    savedUri = tree.findFile(fallbackName)?.uri,
                    locationUri = treeUri,
                    locationLabel = treeLabel
                )
            }
            SaveResult("Replacement failed; previous file kept as $rollbackName")
        } catch (e: Exception) {
            SaveResult(e.message ?: e.javaClass.simpleName)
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
     * MediaStore (Movies/Compressor) on Android 10+, app-specific folder below
     * that on older releases. New bytes are written to a pending row first;
     * an existing output is removed only after the new row is fully written.
     * A possible source row is never replaced.
     */
    suspend fun copyToGallery(
        context: Context,
        file: File,
        targetName: String,
        sourceName: String? = null,
        sourceUri: Uri? = null,
        protectedSourceNames: Set<String> = emptySet()
    ): SaveResult = withContext(Dispatchers.IO) {
        val normalizedProtected = protectedSourceNames
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .toSet()
        val reservedInputName = targetName.lowercase(Locale.US) in normalizedProtected
        val effectiveSourceName = sourceName?.takeIf { it.isNotBlank() } ?: sourceDisplayName(context, sourceUri)
        val sameName = effectiveSourceName != null && targetName.equals(effectiveSourceName, ignoreCase = true)

        // Pre-Q MediaStore inserts need WRITE_EXTERNAL_STORAGE, which this app
        // deliberately does not request. Use the app-specific Movies folder instead.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val legacyDir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Compressor")
            val sourceDir = sourceParentPath(context, sourceUri)
            val protectSource = sameName && (sourceDir == null || runCatching {
                sourceDir.canonicalPath == legacyDir.canonicalPath
            }.getOrDefault(true))
            val targetExists = File(legacyDir, targetName).exists()
            val safeName = if (protectSource || (reservedInputName && targetExists)) {
                uniqueLegacyName(legacyDir, targetName)
            } else {
                targetName
            }
            // Only the old file that copyToLegacyMovies actually replaces counts.
            val existingTarget = File(legacyDir, safeName)
            val replacedBytes = existingTarget
                .takeIf { it.exists() }
                ?.length()
                ?.takeIf { it > 0L }
            val error = copyToLegacyMovies(context, file, safeName)
            return@withContext SaveResult(
                error = error,
                savedName = if (error == null) safeName else null,
                replacedBytes = if (error == null) replacedBytes else null,
                savedUri = if (error == null) Uri.fromFile(File(legacyDir, safeName)) else null,
                locationUri = Uri.fromFile(legacyDir),
                locationLabel = context.getString(R.string.output_location_legacy)
            )
        }

        val relativePath = Environment.DIRECTORY_MOVIES + "/Compressor"
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val galleryDir = File(Environment.getExternalStorageDirectory(), relativePath)
        val sourceDir = sourceParentPath(context, sourceUri)
        val sourceInGallery = sameName && sourceDir != null &&
            sourceDir.canonicalPath == galleryDir.canonicalPath

        // 先找同名旧条目。命中且不是源视频时才允许替换；如果它就是源视频，
        // 或源位置无法判断，宁可新建一个不冲突的名字，绝不原地截断源文件。
        val existing = findGalleryEntry(context, collection, relativePath, targetName)
        val existingIsSource = existing != null && isSameMediaEntry(existing, sourceUri)
        val existingExists = existing != null
        val mustKeepDistinctName = mustKeepDistinctGalleryName(
            sameName = sameName,
            sourceDirKnown = sourceDir != null,
            sourceInGallery = sourceInGallery,
            existingIsSource = existingIsSource,
            reservedInputName = reservedInputName,
            existingExists = existingExists
        )
        val nameToWrite = if (mustKeepDistinctName) {
            uniqueGalleryName(context, collection, relativePath, targetName)
        } else {
            targetName
        }
        val entryToReplace = if (!mustKeepDistinctName) existing else null
        return@withContext insertGalleryCopy(
            context = context,
            collection = collection,
            relativePath = relativePath,
            file = file,
            targetName = nameToWrite,
            replace = entryToReplace,
            replacedBytes = entryToReplace?.let { queryEntrySize(context, it) },
            finalName = if (entryToReplace != null) targetName else nameToWrite,
            locationLabel = context.getString(R.string.output_location_default)
        )
    }

    /** Inserts a pending MediaStore row and replaces an old output after copying. */
    private fun insertGalleryCopy(
        context: Context,
        collection: Uri,
        relativePath: String,
        file: File,
        targetName: String,
        replace: Uri?,
        finalName: String,
        locationLabel: String? = null,
        replacedBytes: Long? = null
    ): SaveResult {
        var itemUri: Uri? = null
        var stagedOldUri: Uri? = null
        var stagedOldName: String? = null
        var reclaimedOldBytes: Long? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, targetName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
                put(MediaStore.Video.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000)
                put(MediaStore.Video.Media.IS_PENDING, 1)
                put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            }
            val newUri = context.contentResolver.insert(collection, values)
                ?: return SaveResult(context.getString(R.string.error_gallery_entry))
            itemUri = newUri

            val stream = context.contentResolver.openOutputStream(newUri, "wt")
                ?: run {
                    runCatching { context.contentResolver.delete(newUri, null, null) }
                    return SaveResult("No output stream")
                }
            stream.use { out ->
                file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
            }

            // The new file is complete. Only now is it safe to remove the old one.
            // Keep the row pending while replacing the previous output, allowing
            // rollback if final publication fails.
            if (replace != null) {
                val backupName = uniqueGalleryName(context, collection, relativePath, "${finalName.substringBeforeLast('.', finalName)}_previous.${finalName.substringAfterLast('.', "mp4")}")
                val staged = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, backupName)
                }
                val stagedCount = context.contentResolver.update(replace, staged, null, null)
                if (stagedCount <= 0) throw IllegalStateException("Could not stage previous gallery output")
                stagedOldUri = replace
                stagedOldName = finalName

                val rename = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, finalName)
                }
                val renamedCount = context.contentResolver.update(newUri, rename, null, null)
                if (renamedCount <= 0) {
                    context.contentResolver.update(
                        replace,
                        ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, finalName) },
                        null,
                        null
                    )
                    throw IllegalStateException("Could not name new gallery output")
                }
                val done = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                    put(MediaStore.Video.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000)
                }
                val published = context.contentResolver.update(newUri, done, null, null)
                if (published <= 0) {
                    context.contentResolver.update(
                        replace,
                        ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, finalName) },
                        null,
                        null
                    )
                    throw IllegalStateException("Could not publish new gallery output")
                }
                val removedRows = context.contentResolver.delete(replace, null, null)
                stagedOldUri = null
                stagedOldName = null
                // The old output's bytes only count as reclaimed when the delete succeeded.
                reclaimedOldBytes = if (removedRows > 0) replacedBytes else null
            } else {
                if (finalName != targetName) {
                    val rename = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, finalName)
                    }
                    val renamedCount = context.contentResolver.update(newUri, rename, null, null)
                    if (renamedCount <= 0) throw IllegalStateException("Could not name new gallery output")
                }
                val done = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                    put(MediaStore.Video.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000)
                }
                val published = context.contentResolver.update(newUri, done, null, null)
                if (published <= 0) throw IllegalStateException("Could not publish new gallery output")
            }
            return SaveResult(
                savedName = finalName,
                replacedBytes = reclaimedOldBytes,
                savedUri = itemUri,
                locationUri = collection,
                locationLabel = locationLabel
            )
        } catch (e: Exception) {
            // Never leave a half-written pending row behind. If the old output
            // was staged, restore its original display name before returning.
            if (itemUri != null) {
                runCatching { context.contentResolver.delete(itemUri, null, null) }
            }
            if (stagedOldUri != null && stagedOldName != null) {
                runCatching {
                    context.contentResolver.update(
                        stagedOldUri!!,
                        ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, stagedOldName) },
                        null,
                        null
                    )
                }
            }
            return SaveResult(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 保存前预检：算出预计落盘名、落点标签与同名冲突（A4）。
     *
     * 与真正的保存**各自独立判断**（保存时仍会重新计算保护规则），这里只是把
     * 「会覆盖旧成品 / 会另存为唯一名 / 源视频不会被覆盖」提前告诉用户。任何一
     * 步失败都退化成「按模板名保存到默认落点」，绝不因此挡住保存。
     */
    suspend fun previewTarget(
        context: Context,
        targetName: String,
        sourceName: String?,
        sourceUri: Uri?,
        treeUri: String?,
        protectedSourceNames: Set<String> = emptySet()
    ): SaveTargetPreview = withContext(Dispatchers.IO) {
        val normalizedProtected = protectedSourceNames
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .toSet()
        val reservedInputName = targetName.lowercase(Locale.US) in normalizedProtected
        val effectiveSourceName = sourceName?.takeIf { it.isNotBlank() }
            ?: sourceDisplayName(context, sourceUri)
        val sameName = effectiveSourceName != null &&
            targetName.equals(effectiveSourceName, ignoreCase = true)
        runCatching {
            val treeString = treeUri
            // A configured but unwritable folder falls back to the gallery on the
            // real save; the preview must say so instead of promising the folder.
            val fallbackToGallery = !treeString.isNullOrBlank()
            if (!treeString.isNullOrBlank()) {
                val tree = DocumentFile.fromTreeUri(context, Uri.parse(treeString))
                if (tree != null && tree.canWrite()) {
                    val label = tree.name?.takeIf { it.isNotBlank() }
                    val existing = tree.findFile(targetName)?.takeIf { it.isFile }
                    val sourceDir = sourceParentPath(context, sourceUri)
                    val treeDir = treeDirectoryPath(Uri.parse(treeString))
                    val sourceInTree = sourceDir != null && treeDir != null &&
                        sourceDir.canonicalPath == treeDir.canonicalPath
                    val protectSource = sameName &&
                        (sourceInTree || sourceDir == null || treeDir == null)
                    val protectQueued = reservedInputName && existing != null
                    val fileName = if (protectSource || protectQueued) {
                        uniqueName(tree, targetName)
                    } else {
                        targetName
                    }
                    return@runCatching SaveTargetPreview(
                        fileName = fileName,
                        destinationLabel = label ?: context.getString(R.string.output_location_default),
                        existingOutput = existing != null && !protectSource,
                        willUseUniqueName = fileName != targetName,
                        protectsSource = protectSource
                    )
                }
            }
            val relativePath = Environment.DIRECTORY_MOVIES + "/Compressor"
            val galleryLabel = context.getString(R.string.output_location_default)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                val legacyDir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Compressor")
                val sourceDir = sourceParentPath(context, sourceUri)
                val protectSource = sameName && (sourceDir == null || runCatching {
                    sourceDir.canonicalPath == legacyDir.canonicalPath
                }.getOrDefault(true))
                val existing = File(legacyDir, targetName).exists()
                val protectQueued = reservedInputName && existing
                val fileName = if (protectSource || protectQueued) {
                    uniqueLegacyName(legacyDir, targetName)
                } else {
                    targetName
                }
                return@runCatching SaveTargetPreview(
                    fileName = fileName,
                    destinationLabel = context.getString(R.string.output_location_legacy),
                    existingOutput = existing && !protectSource,
                    willUseUniqueName = fileName != targetName,
                    protectsSource = protectSource,
                    willFallbackToGallery = fallbackToGallery
                )
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val sourceDir = sourceParentPath(context, sourceUri)
            val existing = findGalleryEntry(context, collection, relativePath, targetName)
            val sourceInGallery = sameName && sourceDir != null && runCatching {
                sourceDir.canonicalPath ==
                    File(Environment.getExternalStorageDirectory(), relativePath).canonicalPath
            }.getOrDefault(false)
            val existingIsSource = existing != null && isSameMediaEntry(existing, sourceUri)
            val protectSource = (sameName && (sourceInGallery || sourceDir == null)) || existingIsSource
            val protectQueued = reservedInputName && existing != null
            val fileName = if (protectSource || protectQueued) {
                uniqueGalleryName(context, collection, relativePath, targetName)
            } else {
                targetName
            }
            SaveTargetPreview(
                fileName = fileName,
                destinationLabel = galleryLabel,
                existingOutput = existing != null && !protectSource,
                willUseUniqueName = fileName != targetName,
                protectsSource = protectSource,
                willFallbackToGallery = fallbackToGallery
            )
        }.getOrElse {
            SaveTargetPreview(
                fileName = targetName,
                destinationLabel = context.getString(R.string.output_location_default)
            )
        }
    }

    /**
     * 源视频所在目录的可读标签（`DCIM/Camera` 之类），用于删除原视频的确认框（B4）。
     *
     * 解析不出来时返回 null，调用方退回显示 URI 摘要；确认框绝不能空白。
     */
    fun describeSourceLocation(context: Context, uri: Uri?): String? {
        if (uri == null) return null
        return try {
            when (uri.scheme?.lowercase(Locale.US)) {
                "file" -> File(uri.path ?: return null).parentFile?.absolutePath
                "content" -> {
                    queryRelativePath(context, uri)?.trimEnd('/')?.takeIf { it.isNotBlank() }
                        ?: runCatching {
                            DocumentsContract.getDocumentId(uri)
                        }.getOrNull()?.let(::documentIdToFile)?.parentFile?.absolutePath
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** True when [entry] is the same MediaStore row as [sourceUri]. */
    private fun isSameMediaEntry(entry: Uri, sourceUri: Uri?): Boolean {
        if (sourceUri == null) return false
        if (entry == sourceUri) return true
        val entryId = runCatching { ContentUris.parseId(entry) }.getOrNull() ?: return false
        val sourceId = runCatching { ContentUris.parseId(sourceUri) }.getOrNull()
        return entryId == sourceId
    }

    /** Finds a MediaStore display name that does not collide in [relativePath]. */
    private fun uniqueGalleryName(
        context: Context,
        collection: Uri,
        relativePath: String,
        targetName: String
    ): String {
        var candidate = targetName
        var counter = 2
        while (findGalleryEntry(context, collection, relativePath, candidate) != null) {
            val stem = targetName.substringBeforeLast('.', targetName)
            val ext = if (targetName.contains('.')) ".${targetName.substringAfterLast('.')}" else ""
            candidate = "${stem}$SUFFIX_FALLBACK$counter$ext"
            counter++
        }
        return candidate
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

        // Second pass handles provider differences in casing and trailing slash,
        // but still requires the full directory path to match. Comparing only the
        // last folder name could select and overwrite a source in DCIM/Compressor.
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
                    if (relativePathsMatch(relativePath, storedPath)) {
                        return ContentUris.withAppendedId(collection, cursor.getLong(idIndex))
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Full-path comparison tolerant of case, slash style, repeated, and trailing slashes. */
    internal fun relativePathsMatch(expected: String, actual: String?): Boolean {
        if (actual.isNullOrBlank()) return false
        fun normalize(path: String): String = path
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() }
            .joinToString("/") { it.lowercase(Locale.US) }
        return normalize(expected) == normalize(actual)
    }

    /**
     * Decides whether a gallery save must use a unique name instead of replacing
     * a same-name entry. Extracted as a pure function so it can be unit tested
     * without a `ContentResolver` (Robolectric shadows/finals make the resolver's
     * `query` overloads un-mockable).
     *
     * Replace only when the target is certainly not the source: the source's
     * directory is known, it is outside Movies/Compressor, the existing row is a
     * different MediaStore row, and no other queued input owns that name.
     */
    internal fun mustKeepDistinctGalleryName(
        sameName: Boolean,
        sourceDirKnown: Boolean,
        sourceInGallery: Boolean,
        existingIsSource: Boolean,
        reservedInputName: Boolean,
        existingExists: Boolean
    ): Boolean =
        existingIsSource ||
            (sameName && (sourceInGallery || !sourceDirKnown)) ||
            (reservedInputName && existingExists)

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

    /** Returns the size of one MediaStore row, or null when it cannot be determined. */
    private fun queryEntrySize(context: Context, uri: Uri): Long? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                if (index == -1 || cursor.isNull(index)) null
                else cursor.getLong(index).takeIf { it > 0L }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Resolve the source's filename when the caller could not provide one. */
    private fun sourceDisplayName(context: Context, sourceUri: Uri?): String? {
        if (sourceUri == null) return null
        return try {
            if (sourceUri.scheme.equals("file", ignoreCase = true)) {
                File(sourceUri.path ?: return null).name
            } else {
                context.contentResolver.query(
                    sourceUri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) return null
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index == -1 || cursor.isNull(index)) null else cursor.getString(index)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves the parent directory of a source URI.
     *
     * Handles file URIs, SAF document URIs (`primary:DCIM/Camera/foo.mp4`) and
     * MediaStore URIs (via `RELATIVE_PATH`). Returns null when the location
     * cannot be determined, which callers treat conservatively as "may be the
     * source".
     */
    private fun sourceParentPath(context: Context, sourceUri: Uri?): File? {
        if (sourceUri == null) return null
        return try {
            when (sourceUri.scheme?.lowercase(Locale.US)) {
                "file" -> File(sourceUri.path ?: return null).parentFile?.canonicalFile
                "content" -> {
                    val documentId = runCatching {
                        DocumentsContract.getDocumentId(sourceUri)
                    }.getOrNull()
                    val documentFile = documentId?.let(::documentIdToFile)
                    if (documentFile != null) {
                        documentFile.parentFile?.canonicalFile
                    } else {
                        queryRelativePath(context, sourceUri)
                            ?.let { File(Environment.getExternalStorageDirectory(), it).canonicalFile }
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Resolves the directory represented by an `OpenDocumentTree` URI. */
    private fun treeDirectoryPath(treeUri: Uri): File? {
        return try {
            documentIdToFile(DocumentsContract.getTreeDocumentId(treeUri))?.canonicalFile
        } catch (_: Exception) {
            null
        }
    }

    /** `primary:DCIM/Camera` -> `/storage/emulated/0/DCIM/Camera`; other volumes return null. */
    private fun documentIdToFile(documentId: String): File? {
        val volume = documentId.substringBefore(':', "")
        val path = documentId.substringAfter(':', "")
        if (volume != "primary" || path.isBlank()) return null
        return File(Environment.getExternalStorageDirectory(), path)
    }

    private fun queryRelativePath(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                if (index == -1 || cursor.isNull(index)) null else cursor.getString(index)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Returns a free filename in a legacy output directory. */
    private fun uniqueLegacyName(dir: File, name: String): String {
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) ".${name.substringAfterLast('.')}" else ""
        var candidate = name
        var counter = 2
        while (File(dir, candidate).exists()) {
            candidate = "${stem}_$counter$ext"
            counter++
        }
        return candidate
    }

    /** Android 10 以下的兜底：写到应用专属 Movies 目录。 */
    private fun copyToLegacyMovies(context: Context, file: File, targetName: String): String? {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Compressor")
        val target = File(dir, targetName)
        val tmp = File(dir, ".${target.name}.${System.nanoTime()}.part")
        var committed = false
        try {
            if (!dir.exists() && !dir.mkdirs()) return "Cannot create ${dir.absolutePath}"
            file.inputStream().use { input ->
                tmp.outputStream().use { out -> input.copyTo(out, COPY_BUFFER_BYTES) }
            }

            val backup = if (target.exists()) {
                val backupName = uniqueLegacyName(dir, "${target.nameWithoutExtension}_previous.${target.extension.ifBlank { "mp4" }}")
                File(dir, backupName).also {
                    if (!target.renameTo(it)) {
                        return "Could not stage previous output ${target.name}"
                    }
                }
            } else {
                null
            }

            if (!tmp.renameTo(target)) {
                val restored = backup == null || backup.renameTo(target)
                return if (restored) {
                    "Could not finalise ${target.name}; previous output was restored"
                } else {
                    "Could not finalise ${target.name}; previous output remains at ${backup?.name}"
                }
            }
            committed = true
            if (backup != null && !backup.delete()) {
                // New output is complete and correctly named; a stale backup is
                // harmless and safer than reporting the successful save as failed.
            }
            return null
        } catch (e: Exception) {
            return e.message ?: e.javaClass.simpleName
        } finally {
            // A uniquely named partial left behind after ENOSPC/provider failure
            // would accumulate across retries and consume the space needed to fix it.
            if (!committed) runCatching { tmp.delete() }
        }
    }
}
