package compress.joshattic.us.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 导出历史编解码与裁剪的纯 JVM 测试（无 Android 依赖）。 */
class ExportHistoryStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun savedEntry(id: String = "e1", savedAt: Long = 1L) = ExportHistoryEntry(
        id = id,
        savedAt = savedAt,
        fileName = "VID_成品 (2).mp4",
        locationLabel = "Movies/Compressor",
        sizeBytes = 10_000_000L,
        originalBytes = 20_000_000L,
        status = ExportHistoryStore.STATUS_SAVED,
        uriString = "content://media/external/video/media/7",
        locationUriString = "content://com.android.externalstorage.documents/document/primary%3AMovies%2FCompressor",
        sourceName = "源视频.mp4"
    )

    private fun failedEntry(id: String = "f1") = ExportHistoryEntry(
        id = id,
        savedAt = 2L,
        fileName = "失败 成品.mp4",
        locationLabel = null,
        sizeBytes = 0L,
        originalBytes = 123L,
        status = ExportHistoryStore.STATUS_FAILED,
        uriString = null,
        locationUriString = null,
        sourceName = "源 video.mp4",
        error = "No space left on device"
    )

    @Test
    fun encodeDecodeRoundTripsSavedAndFailedEntries() {
        val entries = listOf(savedEntry(), failedEntry())

        val decoded = ExportHistoryStore.decode(ExportHistoryStore.encode(entries))

        assertEquals(2, decoded.size)
        assertTrue(decoded[0].succeeded)
        assertEquals("VID_成品 (2).mp4", decoded[0].fileName)
        assertEquals("Movies/Compressor", decoded[0].locationLabel)
        assertEquals("content://media/external/video/media/7", decoded[0].uriString)
        assertEquals(10_000_000L, decoded[0].sizeBytes)
        assertFalse(decoded[1].succeeded)
        assertEquals(ExportHistoryStore.STATUS_FAILED, decoded[1].status)
        assertEquals("No space left on device", decoded[1].error)
        assertEquals(null, decoded[1].uriString)
    }

    @Test
    fun prependKeepsNewestFirstAndCapsTheList() {
        var entries = emptyList<ExportHistoryEntry>()
        (1..5).forEach { index ->
            entries = ExportHistoryStore.prepend(
                entries,
                savedEntry(id = "e$index", savedAt = index.toLong()),
                maxRecords = 3
            )
        }

        assertEquals(listOf("e5", "e4", "e3"), entries.map { it.id })
        assertEquals(5L, entries[0].savedAt)
    }

    @Test
    fun prependReplacesSameEntryId() {
        val existing = listOf(savedEntry(id = "same"), failedEntry(id = "other"))
        val updated = ExportHistoryStore.prepend(existing, savedEntry(id = "same"), maxRecords = 10)
        assertEquals(2, updated.size)
        assertEquals(listOf("same", "other"), updated.map { it.id })
    }

    @Test
    fun decodeSkipsMalformedLinesAndUnknownHeaders() {
        val text = ExportHistoryStore.encode(listOf(savedEntry())) + "\nbroken\tline"

        val decoded = ExportHistoryStore.decode(text)

        assertEquals(1, decoded.size)
        assertTrue(ExportHistoryStore.decode("garbage").isEmpty())
        assertTrue(ExportHistoryStore.decode("v9\nx").isEmpty())
        assertTrue(ExportHistoryStore.decode("").isEmpty())
    }

    @Test
    fun removeAndClear() {
        val entries = listOf(savedEntry(id = "a"), savedEntry(id = "b"))
        assertEquals(listOf("a"), ExportHistoryStore.remove(entries, "b").map { it.id })
        assertTrue(ExportHistoryStore.clear().isEmpty())
    }

    @Test
    fun fileRoundTrip() {
        val filesDir = temporaryFolder.newFolder("files")
        val entries = listOf(savedEntry(), failedEntry())

        ExportHistoryStore.write(filesDir, entries)
        val decoded = ExportHistoryStore.read(filesDir)

        assertEquals(2, decoded.size)
        assertEquals(entries[0].fileName, decoded[0].fileName)
        assertTrue(ExportHistoryStore.file(filesDir).isFile)
        assertTrue(ExportHistoryStore.read(temporaryFolder.newFolder("missing")).isEmpty())
    }
}
