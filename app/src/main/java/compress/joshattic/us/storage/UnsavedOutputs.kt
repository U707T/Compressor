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
 * the folder fits into [MAX_TOTAL_BYTES] — never the newest one, which may be the
 * only copy of a multi-gigabyte encode. Pruning runs once per app start, the only
 * moment no queue/session can reference these files.
 */
object UnsavedOutputs {

    const val DIRECTORY_NAME = "unsaved_batch"

    /** How long a recovered export is kept so the user can fix storage and retry. */
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * Hard cap for the recovery folder.
     *
     * It is a budget, not a guarantee: a single long 4K export can exceed it, and
     * [prune] never drops the newest file for quota reasons (see [PruneResult]).
     */
    const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024

    /**
     * Outcome of one [prune] pass.
     *
     * [keptBecauseLast] is non-empty only when the newest surviving export is itself
     * larger than [MAX_TOTAL_BYTES] — i.e. the folder is over quota *because of that
     * file*, not because some older file refused to be deleted. Callers should make
     * that visible instead of silently leaving an over-quota folder behind.
     */
    data class PruneResult(
        val deleted: List<File> = emptyList(),
        val keptBecauseLast: List<File> = emptyList()
    )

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
     * files until the folder totals at most [maxBytes].
     *
     * Age expiry wins: an expired export is always removed. The quota branch never
     * deletes the newest surviving file, because a single export can be larger than
     * the whole quota and dropping it would destroy the only copy of an encode that
     * may have taken hours. An over-quota folder is reported through
     * [PruneResult.keptBecauseLast] instead.
     *
     * Only regular files directly inside [directory] are considered; an unreadable
     * directory yields an empty result instead of throwing.
     */
    fun prune(
        directory: File,
        now: Long = System.currentTimeMillis(),
        maxAgeMs: Long = MAX_AGE_MS,
        maxBytes: Long = MAX_TOTAL_BYTES
    ): PruneResult {
        val files = directory.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.lastModified() }
            ?: return PruneResult()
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
        if (maxBytes <= 0) return PruneResult(deleted)
        var index = 0
        // `remaining` is sorted oldest-first, so its last element is the newest
        // export and must survive the quota branch.
        val newestIndex = remaining.lastIndex
        while (totalBytes > maxBytes && index < newestIndex) {
            val file = remaining[index++]
            val size = file.length().coerceAtLeast(0L)
            if (runCatching { file.delete() }.getOrDefault(false)) {
                deleted.add(file)
                totalBytes -= size
            }
        }
        // 只有「最新一份自己就超过配额」才算配额保留策略的功劳：若循环里某个旧文件的
        // delete() 返回 false，越额责任在那个文件，不能把它也记到最新一份头上。
        val newest = remaining.getOrNull(newestIndex)
        val keptBecauseLast = if (newest != null &&
            totalBytes > maxBytes &&
            newest.length().coerceAtLeast(0L) > maxBytes
        ) {
            listOf(newest)
        } else {
            emptyList()
        }
        return PruneResult(deleted = deleted, keptBecauseLast = keptBecauseLast)
    }

    private fun sanitizeName(preferredName: String?): String? =
        preferredName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.replace(INVALID_FILENAME_CHARS, "_")
            ?.takeIf { it.isNotEmpty() }

    private val INVALID_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|]")
}
