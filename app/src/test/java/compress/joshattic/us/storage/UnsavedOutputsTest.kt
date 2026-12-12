package compress.joshattic.us.storage

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** JVM 回归：保存失败成品的保留与清理策略（Y2）。 */
class UnsavedOutputsTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun preserveMovesFinishedExportIntoRecoveryFolder() {
        val cacheDir = temp.newFolder("cache")
        val filesDir = temp.newFolder("files")
        val source = File(cacheDir, "export.mp4").apply { writeText("encoded") }
        val dir = UnsavedOutputs.directory(filesDir)

        val preserved = UnsavedOutputs.preserve(source, dir, "My Video.mp4")

        assertTrue("成品应被保留", preserved != null && preserved.exists())
        assertEquals("My Video.mp4", preserved!!.name)
        assertEquals("encoded", preserved.readText())
        assertFalse("移入恢复目录后 cache 中的原文件不应残留", source.exists())
        assertEquals(dir, preserved.parentFile)
    }

    @Test
    fun preserveUsesUniqueNameInsteadOfOverwritingExistingRecoveryFile() {
        val cacheDir = temp.newFolder("cache")
        val filesDir = temp.newFolder("files")
        val dir = UnsavedOutputs.directory(filesDir).apply { mkdirs() }
        File(dir, "clip.mp4").writeText("old")
        val source = File(cacheDir, "clip.mp4").apply { writeText("new") }

        val preserved = UnsavedOutputs.preserve(source, dir, "clip.mp4")

        assertEquals("clip_2.mp4", preserved?.name)
        assertEquals("new", preserved?.readText())
        assertEquals("old", File(dir, "clip.mp4").readText())
    }

    @Test
    fun preserveReturnsFileThatIsAlreadyInTheRecoveryFolder() {
        val filesDir = temp.newFolder("files")
        val dir = UnsavedOutputs.directory(filesDir).apply { mkdirs() }
        val existing = File(dir, "kept.mp4").apply { writeText("data") }

        assertEquals(existing, UnsavedOutputs.preserve(existing, dir, "other.mp4"))
    }

    @Test
    fun preserveReturnsNullForMissingSource() {
        val filesDir = temp.newFolder("files")
        val dir = UnsavedOutputs.directory(filesDir)

        assertNull(UnsavedOutputs.preserve(File(filesDir, "gone.mp4"), dir, "gone.mp4"))
    }

    @Test
    fun pruneRemovesExportsOlderThanTheRetentionWindow() {
        val dir = temp.newFolder("recovery")
        val now = 1_700_000_000_000L
        val expired = File(dir, "expired.mp4").apply { writeText("old") }
        expired.setLastModified(now - UnsavedOutputs.MAX_AGE_MS - 60_000L)
        val fresh = File(dir, "fresh.mp4").apply { writeText("new") }
        fresh.setLastModified(now - 60_000L)

        val result = UnsavedOutputs.prune(
            dir,
            now = now,
            maxAgeMs = UnsavedOutputs.MAX_AGE_MS,
            maxBytes = Long.MAX_VALUE
        )

        assertEquals(listOf(expired), result.deleted)
        assertTrue("过期文件按保留期删除，不属于配额保留策略", result.keptBecauseLast.isEmpty())
        assertFalse(expired.exists())
        assertTrue("未过期的成品必须保留", fresh.exists())
    }

    @Test
    fun pruneEnforcesSizeCapOldestFirst() {
        val dir = temp.newFolder("recovery")
        val now = 1_700_000_000_000L
        val oldest = File(dir, "oldest.mp4").apply { writeText("a".repeat(100)) }
        oldest.setLastModified(now - 3_000L)
        val middle = File(dir, "middle.mp4").apply { writeText("b".repeat(100)) }
        middle.setLastModified(now - 2_000L)
        val newest = File(dir, "newest.mp4").apply { writeText("c".repeat(100)) }
        newest.setLastModified(now - 1_000L)

        // 300 字节 > 150 字节上限：按最旧优先删到不超标为止。
        val result = UnsavedOutputs.prune(
            dir,
            now = now,
            maxAgeMs = Long.MAX_VALUE,
            maxBytes = 150L
        )

        assertEquals(listOf(oldest, middle), result.deleted)
        assertTrue("删到不超标就不该触发保留策略", result.keptBecauseLast.isEmpty())
        assertFalse(oldest.exists())
        assertFalse(middle.exists())
        assertTrue("最新的成品应保留", newest.exists())
    }

    @Test
    fun pruneNeverDeletesTheNewestExportForQuotaReasons() {
        val dir = temp.newFolder("recovery")
        val now = 1_700_000_000_000L
        // 唯一一份成品、且单份就超过配额（真实场景：一条 4K 长视频 > 2 GB）。
        val only = File(dir, "huge.mp4").apply { writeText("x".repeat(500)) }
        only.setLastModified(now - 1_000L)

        val result = UnsavedOutputs.prune(
            dir,
            now = now,
            maxAgeMs = Long.MAX_VALUE,
            maxBytes = 100L
        )

        assertTrue("配额裁剪不得删除最后一份成品", only.exists())
        assertTrue("不该回传删除记录", result.deleted.isEmpty())
        assertEquals(
            "必须回传因保留策略而未清理的文件，供界面提示",
            listOf(only),
            result.keptBecauseLast
        )
    }

    @Test
    fun pruneStillExpiresTheNewestExportWhenItIsTooOld() {
        val dir = temp.newFolder("recovery")
        val now = 1_700_000_000_000L
        val only = File(dir, "huge.mp4").apply { writeText("x".repeat(500)) }
        only.setLastModified(now - UnsavedOutputs.MAX_AGE_MS - 60_000L)

        val result = UnsavedOutputs.prune(
            dir,
            now = now,
            maxAgeMs = UnsavedOutputs.MAX_AGE_MS,
            maxBytes = 100L
        )

        assertEquals(listOf(only), result.deleted)
        assertFalse("过期分支不受保留策略影响", only.exists())
        assertTrue(result.keptBecauseLast.isEmpty())
    }

    @Test
    fun pruneIgnoresMissingDirectory() {
        val missing = File(temp.root, "does-not-exist")
        assertTrue(UnsavedOutputs.prune(missing).deleted.isEmpty())
        assertTrue(UnsavedOutputs.prune(missing).keptBecauseLast.isEmpty())
    }
}
