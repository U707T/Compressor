package compress.joshattic.us.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 未保存成品索引的纯 JVM 测试。
 *
 * 这些格式直接决定恢复列表在进程重启后能否找到成品，而索引里可能出现任意
 * 文件名（中文、表情、制表符、换行），所以重点验证编解码的无损与坏行容错。
 */
class UnsavedOutputStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun sampleRecord(
        id: String = "rec-1",
        path: String = "/data/user/0/compress.joshattic.us/files/unsaved_batch/VID_20260101.mp4",
        name: String = "VID_20260101.mp4",
        createdAt: Long = 1_700_000_000_000L
    ) = UnsavedOutputRecord(
        id = id,
        filePath = path,
        displayName = name,
        sourceName = "源 视频\twith\ttabs.mp4",
        sourceUriString = "content://com.android.providers.media.documents/document/video%3A42",
        sourceOriginalUriString = "content://media/external/video/media/42",
        treeUriString = "content://com.android.externalstorage.documents/tree/primary%3AMovies%2FCompressor",
        sizeBytes = 123_456_789L,
        originalBytes = 987_654_321L,
        createdAt = createdAt,
        lastError = "No space left on device\n(again)"
    )

    @Test
    fun encodeDecodeRoundTripsSpecialCharacters() {
        val records = listOf(
            sampleRecord(),
            sampleRecord(
                id = "rec-2",
                path = "C:\\Users\\测试\\视频 成品.mp4",
                name = "视频 成品 🎬.mp4",
                createdAt = 1_700_000_100_000L
            )
        )

        val decoded = UnsavedOutputStore.decode(UnsavedOutputStore.encode(records))

        assertEquals(2, decoded.size)
        assertEquals(records[0].id, decoded[0].id)
        assertEquals(records[0].displayName, decoded[0].displayName)
        assertEquals(records[0].sourceName, decoded[0].sourceName)
        assertEquals(records[0].sourceUriString, decoded[0].sourceUriString)
        assertEquals(records[0].sourceOriginalUriString, decoded[0].sourceOriginalUriString)
        assertEquals(records[0].treeUriString, decoded[0].treeUriString)
        assertEquals(records[0].sizeBytes, decoded[0].sizeBytes)
        assertEquals(records[0].originalBytes, decoded[0].originalBytes)
        assertEquals(records[0].createdAt, decoded[0].createdAt)
        assertEquals(records[0].lastError, decoded[0].lastError)
        assertEquals("视频 成品 🎬.mp4", decoded[1].displayName)
        assertEquals("C:\\Users\\测试\\视频 成品.mp4", decoded[1].filePath)
    }

    @Test
    fun encodeOfEmptyListIsStillReadableHeader() {
        val decoded = UnsavedOutputStore.decode(UnsavedOutputStore.encode(emptyList()))
        assertTrue(decoded.isEmpty())
    }

    @Test
    fun decodeSkipsMalformedAndUnknownRecords() {
        val valid = sampleRecord()
        val text = buildString {
            append(UnsavedOutputStore.encode(listOf(valid)))
            append("\nnot-a-record")
            append("\nrec-broken\tonly\tthree")
        }

        val decoded = UnsavedOutputStore.decode(text)

        assertEquals(1, decoded.size)
        assertEquals(valid.id, decoded[0].id)
    }

    @Test
    fun decodeRejectsUnknownHeaderOrGarbage() {
        assertTrue(UnsavedOutputStore.decode("").isEmpty())
        assertTrue(UnsavedOutputStore.decode("v2\nsomething").isEmpty())
        assertTrue(UnsavedOutputStore.decode("just one line of garbage").isEmpty())
    }

    @Test
    fun upsertReplacesSameFileAndCapsTheList() {
        val existing = listOf(
            sampleRecord(id = "keep", path = "/x/keep.mp4"),
            sampleRecord(id = "replace", path = "/x/replace.mp4", createdAt = 1)
        )
        val replacement = sampleRecord(id = "replace", path = "/x/replace.mp4", createdAt = 99)

        val updated = UnsavedOutputStore.upsert(existing, replacement)

        assertEquals(listOf("replace", "keep"), updated.map { it.id })
        assertEquals(99L, updated[0].createdAt)

        val capped = (1..5).fold(emptyList<UnsavedOutputRecord>()) { acc, index ->
            UnsavedOutputStore.upsert(
                acc,
                sampleRecord(id = "r$index", path = "/x/$index.mp4"),
                maxRecords = 3
            )
        }
        assertEquals(3, capped.size)
        assertEquals("r5", capped[0].id)
    }

    @Test
    fun upsertReplacesSameIdEvenWhenPathChanged() {
        val existing = listOf(sampleRecord(id = "same", path = "/x/old.mp4"))
        val updated = UnsavedOutputStore.upsert(existing, sampleRecord(id = "same", path = "/x/new.mp4"))
        assertEquals(1, updated.size)
        assertEquals("/x/new.mp4", updated[0].filePath)
    }

    @Test
    fun reconcileDropsRecordsWhoseFilesAreGone() {
        val records = listOf(
            sampleRecord(id = "a", path = "/x/a.mp4"),
            sampleRecord(id = "b", path = "/x/b.mp4")
        )
        val kept = UnsavedOutputStore.reconcile(records) { it == "/x/b.mp4" }
        assertEquals(listOf("b"), kept.map { it.id })
    }

    @Test
    fun findAndRemoveWorkByRecordId() {
        val records = listOf(sampleRecord(id = "a"), sampleRecord(id = "b", path = "/x/b.mp4"))
        assertNotNull(UnsavedOutputStore.find(records, "b"))
        assertNull(UnsavedOutputStore.find(records, "missing"))
        assertEquals(listOf("a"), UnsavedOutputStore.remove(records, "b").map { it.id })
    }

    @Test
    fun fileRoundTripUsesFilesDir() {
        val filesDir = temporaryFolder.newFolder("files")
        val record = sampleRecord()

        UnsavedOutputStore.write(filesDir, listOf(record))
        val decoded = UnsavedOutputStore.read(filesDir)

        assertEquals(1, decoded.size)
        assertEquals(record.displayName, decoded[0].displayName)
        assertTrue(UnsavedOutputStore.file(filesDir).isFile)
        assertTrue(UnsavedOutputStore.read(temporaryFolder.newFolder("empty")).isEmpty())
    }

    @Test
    fun fileNameIsDerivedFromPath() {
        assertEquals("a.mp4", sampleRecord(path = "/x/y/a.mp4").fileName)
        assertEquals("b.mp4", sampleRecord(path = "C:\\x\\b.mp4").fileName)
    }
}
