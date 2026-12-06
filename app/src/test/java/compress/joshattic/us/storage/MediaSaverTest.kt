package compress.joshattic.us.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import compress.joshattic.us.R
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaSaverTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun relativePathMatching_requiresTheWholeDirectoryNotJustTheFolderName() {
        assertTrue(MediaSaver.relativePathsMatch("Movies/Compressor", "Movies/Compressor/"))
        assertTrue(MediaSaver.relativePathsMatch("Movies/Compressor", "movies/compressor"))
        assertTrue(MediaSaver.relativePathsMatch("Movies/Compressor", "Movies//Compressor"))
        // Same folder name in a different tree must never be treated as the
        // gallery output folder: replacing it would delete a user's source video.
        assertFalse(MediaSaver.relativePathsMatch("Movies/Compressor", "DCIM/Compressor"))
        assertFalse(MediaSaver.relativePathsMatch("Movies/Compressor", "Movies/Compressor2"))
        assertFalse(MediaSaver.relativePathsMatch("Movies/Compressor", null))
    }

    /**
     * 1.10.1 回归：旧系统默认保存（CreateDocument）允许用户把源视频本体选为
     * 保存目标。必须在写盘前识别出来并拒绝，否则源视频会被成品覆盖。
     */
    @Test
    fun isSameDocument_detectsFileSourceChosenAsCreateDocumentTarget() {
        val source = File(context.cacheDir, "source-video.mp4")
        assertTrue(MediaSaver.isSameDocument(context, Uri.fromFile(source), Uri.fromFile(source)))
        assertFalse(
            MediaSaver.isSameDocument(
                context,
                Uri.fromFile(File(context.cacheDir, "other.mp4")),
                Uri.fromFile(source)
            )
        )
        assertFalse(MediaSaver.isSameDocument(context, Uri.fromFile(source), null))
    }

    /**
     * CreateDocument 的目标是 SAF document URI，而源通常是 file:// 或 MediaStore
     * 行；两边必须映射到同一物理路径才能拦住「以源视频为保存目标」。
     */
    @Test
    fun isSameDocument_mapsCreateDocumentTargetToItsRealFile() {
        val external = Environment.getExternalStorageDirectory()
        val sourceFile = File(File(external, "Movies"), "source-video.mp4")
        val documentUri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Movies/source-video.mp4"
        )
        assertTrue(
            "同一个物理文件（SAF 目标 vs file 源）必须识别为同一文档",
            MediaSaver.isSameDocument(context, documentUri, Uri.fromFile(sourceFile))
        )
        val otherUri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Movies/other.mp4"
        )
        assertFalse(MediaSaver.isSameDocument(context, otherUri, Uri.fromFile(sourceFile)))
    }

    @Test
    fun copyToGallery_nullOutputStream_cleansPendingEntryAndKeepsSource() {
        val resolver = mock<ContentResolver>()
        val context = mock<Context>()
        org.mockito.kotlin.doReturn(resolver).whenever(context).contentResolver
        org.mockito.kotlin.doReturn("gallery error").whenever(context).getString(R.string.error_gallery_entry)
        val source = File.createTempFile(
            "media-saver",
            ".mp4",
            ApplicationProvider.getApplicationContext<Context>().cacheDir
        ).apply {
            writeText("encoded")
        }
        val pending = Uri.parse("content://media/external/video/media/123")
        whenever(resolver.query(any(), any(), any(), any(), any())).thenReturn(null)
        whenever(resolver.insert(any(), any())).thenReturn(pending)
        whenever(resolver.openOutputStream(eq(pending), eq("wt"))).thenReturn(null)
        whenever(resolver.delete(eq(pending), anyOrNull(), anyOrNull())).thenReturn(1)

        val result = kotlinx.coroutines.runBlocking {
            MediaSaver.copyToGallery(context, source, "encoded.mp4", sourceName = "source.mp4")
        }

        assertFalse(result.isSuccess)
        assertEquals("No output stream", result.error)
        assertTrue(source.exists())
        org.mockito.kotlin.verify(resolver).delete(eq(pending), anyOrNull(), anyOrNull())
        source.delete()
    }

    /**
     * N2 决策：只有确认目标不可能是源视频时才替换同名旧成品。
     *
     * 判定抽成纯函数是因为 Robolectric 下 `ContentResolver.query` 的重载无法被
     * Mockito 拦截（终态方法 + 影子实现），基于 resolver mock 的端到端用例从一开始
     * 就不可能通过；这里直接钉住判定表。
     */
    @Test
    fun gallerySameNameDecision_onlyReplacesWhenTargetCannotBeTheSource() {
        // 源是真实 MediaStore 行、位于 DCIM/Camera，旧成品在 Movies/Compressor。
        assertFalse(
            MediaSaver.mustKeepDistinctGalleryName(
                sameName = true, sourceDirKnown = true, sourceInGallery = false,
                existingIsSource = false, reservedInputName = false, existingExists = true
            )
        )
        // 照片选择器 URI 查不到源目录：同名目标可能就是源视频本身。
        assertTrue(
            MediaSaver.mustKeepDistinctGalleryName(
                sameName = true, sourceDirKnown = false, sourceInGallery = false,
                existingIsSource = false, reservedInputName = false, existingExists = true
            )
        )
        // 源就在 Movies/Compressor 里。
        assertTrue(
            MediaSaver.mustKeepDistinctGalleryName(
                sameName = true, sourceDirKnown = true, sourceInGallery = true,
                existingIsSource = false, reservedInputName = false, existingExists = true
            )
        )
        // 同名条目就是源视频本身（同一 MediaStore 行）。
        assertTrue(
            MediaSaver.mustKeepDistinctGalleryName(
                sameName = false, sourceDirKnown = true, sourceInGallery = false,
                existingIsSource = true, reservedInputName = false, existingExists = true
            )
        )
        // 同名条目是队列里另一个待压缩输入。
        assertTrue(
            MediaSaver.mustKeepDistinctGalleryName(
                sameName = false, sourceDirKnown = true, sourceInGallery = false,
                existingIsSource = false, reservedInputName = true, existingExists = true
            )
        )
        // 没有同名条目：保留模板名。
        assertFalse(
            MediaSaver.mustKeepDistinctGalleryName(
                sameName = false, sourceDirKnown = true, sourceInGallery = false,
                existingIsSource = false, reservedInputName = false, existingExists = false
            )
        )
    }
}
