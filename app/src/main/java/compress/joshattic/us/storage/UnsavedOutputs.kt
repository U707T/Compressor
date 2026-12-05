package compress.joshattic.us.storage

import java.io.File

/**
 * Durable parking place for finished exports whose save failed.
 *
 * A successful encode can take hours; keeping it only in `cacheDir` means
 * `init()`/`reset()` silently deletes it. Files are moved to the app-private
 * `files/unsaved_batch/` folder, which is already exposed through FileProvider so
 * the result screen can retry the save or share the finished file.
 *
 * The folder has no UI entry point yet, so [prune] keeps it bounded: recovered
 * exports older than [MAX_AGE_MS] are removed first, then the oldest files until
 * the folder fits into [MAX_TOTAL_BYTES]. Pruning runs once per app start, the only
 * moment no queue/session can reference these files.
 */
object UnsavedOutputs {

    const val DIRECTORY_NAME = "unsaved_batch"

    /** How long a recovered export is kept so the user can fix storage and retry. */
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /** Hard cap for the recovery folder; 2 GB covers a couple of finished 4K exports. */
    const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024

    fun directory(filesDir: File): File = File(filesDir, DIRECTORY_NAME)

    /**
     * Moves [source] into [directory] under [preferredName], adding `_2`/`_3` when
     * that name is taken. A source already inside [directory] is returned unchanged.
     *
     * Returns null when the move fails; callers then keep the original path so the
     * export is still reachable while the app is running.
     */
    fun preserve(source: File, directory: File, preferredName: String?): File? {
        if (!source.exists()) return null
        if (!directory.exists() && !directory.mkdirs()) return null
        if (runCatching { source.canonicalFile.parentFile == directory.canonicalFile }
                .getOrDefault(false)
        ) {
            return source
        }
        val safeName = sanitizeName(preferredName) ?: source.name
        var target = File(directory, safeName)
        var counter = 2
        while (target.exists()) {
            val stem = safeName.substringBeforeLast('.', safeName)
            val ext = if (safeName.contains('.')) ".${safeName.substringAfterLast('.')}" else ""
            target = File(directory, "${stem}_$counter$ext")
            counter++
        }
        // cacheDir and filesDir normally share a filesystem, so rename is fast and
        // avoids copying multi-gigabyte exports. Fall back to copy only when the
        // filesystem refuses the move.
        if (source.renameTo(target)) return target
        val copied = runCatching {
            source.copyTo(target, overwrite = false)
            true
        }.getOrDefault(false)
        if (!copied) {
            runCatching { target.delete() }
            return null
        }
        runCatching { source.delete() }
        return target
    }

    /**
     * Deletes recovered exports older than [maxAgeMs], then the oldest remaining
     * files until the folder totals at most [maxBytes]. Returns the deleted files.
     *
     * Only regular files directly inside [directory] are considered; an unreadable
     * directory yields an empty result instead of throwing.
     */
    fun prune(
        directory: File,
        now: Long = System.currentTimeMillis(),
        maxAgeMs: Long = MAX_AGE_MS,
        maxBytes: Long = MAX_TOTAL_BYTES
    ): List<File> {
        val files = directory.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.lastModified() }
            ?: return emptyList()
        val deleted = mutableListOf<File>()

        val remaining = mutableListOf<File>()
        files.forEach { file ->
            val age = now - file.lastModified()
            if (maxAgeMs > 0 && age > maxAgeMs) {
                if (runCatching { file.delete() }.getOrDefault(false)) deleted.add(file)
            } else {
                remaining.add(file)
            }
        }

        var totalBytes = remaining.sumOf { it.length().coerceAtLeast(0L) }
        if (maxBytes <= 0) return deleted
        var index = 0
        while (totalBytes > maxBytes && index < remaining.size) {
            val file = remaining[index++]
            val size = file.length().coerceAtLeast(0L)
            if (runCatching { file.delete() }.getOrDefault(false)) {
                deleted.add(file)
                totalBytes -= size
            }
        }
        return deleted
    }

    private fun sanitizeName(preferredName: String?): String? =
        preferredName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.replace(INVALID_FILENAME_CHARS, "_")
            ?.takeIf { it.isNotEmpty() }

    private val INVALID_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|]")
}
