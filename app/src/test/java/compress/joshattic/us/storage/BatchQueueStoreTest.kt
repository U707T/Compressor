package compress.joshattic.us.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 批量队列断点快照编解码的纯 JVM 测试。 */
class BatchQueueStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun sampleSnapshot() = BatchQueueSnapshot(
        items = listOf(
            BatchQueueItemSnapshot(
                uriString = "content://media/external/video/media/1",
                displayName = "第一 个.mp4",
                originalSize = 111L,
                statusName = "DONE",
                outputName = "第一 个_Compressed.mp4",
                sourceName = "第一 个.mp4",
                sourceUriString = "content://media/external/video/media/1",
                sourceOriginalUriString = "content://media/external/video/media/1",
                savedName = "第一 个_Compressed.mp4",
                resultSize = 55L,
                savedUri = "content://media/external/video/media/9",
                savedLocationUri = "content://media/external/video/media",
                savedLocationLabel = "Photos (Movies/Compressor)"
            ),
            BatchQueueItemSnapshot(
                uriString = "file:///storage/emulated/0/Movies/second.mp4",
                displayName = "second.mp4",
                originalSize = 222L,
                statusName = "COMPRESSING"
            )
        ),
        currentIndex = 1,
        currentProgress = 0.42f,
        savedAt = 1_700_000_000_000L
    )

    @Test
    fun encodeDecodeRoundTripsEverything() {
        val snapshot = sampleSnapshot()

        val decoded = BatchQueueStore.decode(BatchQueueStore.encode(snapshot))

        assertNotNull(decoded)
        decoded!!
        assertEquals(2, decoded.items.size)
        assertEquals(1, decoded.currentIndex)
        assertEquals(0.42f, decoded.currentProgress, 0.0005f)
        assertEquals(1_700_000_000_000L, decoded.savedAt)
        assertEquals("第一 个.mp4", decoded.items[0].displayName)
        assertEquals("DONE", decoded.items[0].statusName)
        assertEquals("第一 个_Compressed.mp4", decoded.items[0].savedName)
        assertEquals(55L, decoded.items[0].resultSize)
        // 恢复后汇总页的「播放/打开目录」依赖这些字段一起往返（A5/B5）。
        assertEquals(
            "content://media/external/video/media/9",
            decoded.items[0].savedUri
        )
        assertEquals(
            "content://media/external/video/media",
            decoded.items[0].savedLocationUri
        )
        assertEquals("Photos (Movies/Compressor)", decoded.items[0].savedLocationLabel)
        assertEquals("file:///storage/emulated/0/Movies/second.mp4", decoded.items[1].uriString)
        assertEquals("COMPRESSING", decoded.items[1].statusName)
    }

    @Test
    fun decodeReturnsNullForEmptyOrInvalidSnapshots() {
        assertNull(BatchQueueStore.decode(""))
        assertNull(BatchQueueStore.decode("v1\t0\t0.0\t1\t"))
        assertNull(BatchQueueStore.decode("v2\t0\t0.0\t1"))
        assertNull(BatchQueueStore.decode("no header at all"))
    }

    @Test
    fun decodeSkipsBrokenItemLines() {
        val text = buildString {
            append(BatchQueueStore.encode(sampleSnapshot()))
            append("\nbroken\tline")
        }
        val decoded = BatchQueueStore.decode(text)
        assertEquals(2, decoded!!.items.size)
    }

    @Test
    fun currentIndexIsClampedToItemRange() {
        val snapshot = sampleSnapshot().copy(currentIndex = 99)
        val decoded = BatchQueueStore.decode(BatchQueueStore.encode(snapshot))
        assertEquals(1, decoded!!.currentIndex)
    }

    @Test
    fun fileRoundTripAndClear() {
        val filesDir = temporaryFolder.newFolder("files")

        BatchQueueStore.write(filesDir, sampleSnapshot())
        assertTrue(BatchQueueStore.file(filesDir).isFile)
        val decoded = BatchQueueStore.read(filesDir)
        assertEquals(2, decoded!!.items.size)

        BatchQueueStore.clear(filesDir)
        assertNull(BatchQueueStore.read(filesDir))
    }
}
