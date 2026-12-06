package compress.joshattic.us.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import compress.joshattic.us.R
import java.io.ByteArrayOutputStream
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
     * N2 回归：源 URI 是真实 MediaStore 行（能查到 RELATIVE_PATH，且不在
     * Movies/Compressor）时，同名目标应视为旧成品并被替换，而不是永远另存 _2。
     */
    @Test
    fun gallerySaveWithResolvedMediaStoreSourceReplacesSameNameOutput() {
        val sourceMedia = Uri.parse("content://media/external/video/media/42")
        val inserted = mutableListOf<ContentValues>()
        val (context, _) = galleryContext(sourceMedia, "DCIM/Camera/", "source.mp4", inserted)
        val source = encodedFile()

        val result = kotlinx.coroutines.runBlocking {
            MediaSaver.copyToGallery(
                context, source, "source.mp4",
                sourceName = "source.mp4",
                sourceUri = sourceMedia
            )
        }

        assertTrue("保存应成功: ${result.error}", result.isSuccess)
        assertEquals("source.mp4", result.savedName)
        assertEquals(
            "同名目标应直接替换旧成品，不能退化为唯一名",
            "source.mp4",
            inserted.single().getAsString(MediaStore.Video.Media.DISPLAY_NAME)
        )
        assertEquals("被替换旧成品的大小应带回给统计逻辑", 500L, result.replacedBytes)
        source.delete()
    }

    /**
     * N2 回归（对照）：照片选择器 URI 查不到 RELATIVE_PATH，源位置无法确认时
     * 仍保守改用唯一名，绝不冒险覆盖可能是源视频的文件。
     */
    @Test
    fun gallerySaveWithUnresolvedPickerSourceKeepsUniqueName() {
        val pickerUri = Uri.parse("content://com.android.providers.media.photopicker/media/1000000001")
        val inserted = mutableListOf<ContentValues>()
        val (context, _) = galleryContext(pickerUri, null, "source.mp4", inserted)
        val source = encodedFile()

        val result = kotlinx.coroutines.runBlocking {
            MediaSaver.copyToGallery(
                context, source, "source.mp4",
                sourceName = "source.mp4",
                sourceUri = pickerUri
            )
        }

        assertTrue("保存应成功: ${result.error}", result.isSuccess)
        assertEquals("source_2.mp4", result.savedName)
        assertEquals(
            "源位置无法确认时必须改用唯一名",
            "source_2.mp4",
            inserted.single().getAsString(MediaStore.Video.Media.DISPLAY_NAME)
        )
        assertEquals("没有替换旧成品时不应报告释放字节", null, result.replacedBytes)
        source.delete()
    }

    private fun encodedFile(): File = File.createTempFile(
        "media-saver",
        ".mp4",
        ApplicationProvider.getApplicationContext<Context>().cacheDir
    ).apply { writeText("encoded") }

    /**
     * Builds a mocked Context/ContentResolver for a gallery save.
     *
     * [sourceUri] answers the RELATIVE_PATH lookup with [sourceRelativePath]
     * (null simulates a photo-picker URI that cannot report its directory);
     * [existingName] is the old output row found in Movies/Compressor.
     */
    private fun galleryContext(
        sourceUri: Uri,
        sourceRelativePath: String?,
        existingName: String,
        insertedValues: MutableList<ContentValues>
    ): Pair<Context, ContentResolver> {
        val resolver = mock<ContentResolver>()
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val pendingUri = collection.buildUpon().appendPath("900").build()
        val existingUri = collection.buildUpon().appendPath("77").build()

        whenever(resolver.query(any(), any(), any(), any(), any())).thenAnswer { invocation ->
            val queriedUri = invocation.arguments[0] as Uri
            val projection = invocation.arguments[1] as? Array<*>
            val selection = invocation.arguments[2] as? String
            val selectionArgs = invocation.arguments[3] as? Array<*>
            when {
                queriedUri == sourceUri -> sourceRelativePath?.let { path ->
                    MatrixCursor(arrayOf(MediaStore.MediaColumns.RELATIVE_PATH)).apply {
                        addRow(arrayOf<Any?>(path))
                    }
                }
                // 旧成品大小查询（L3 replacedBytes）
                queriedUri == existingUri && projection?.contains(MediaStore.MediaColumns.SIZE) == true ->
                    MatrixCursor(arrayOf(MediaStore.MediaColumns.SIZE)).apply {
                        addRow(arrayOf<Any?>(500L))
                    }
                selection == null -> null
                selection.contains(MediaStore.Video.Media.DISPLAY_NAME) -> {
                    val displayName = if (selection.contains(MediaStore.Video.Media.RELATIVE_PATH)) {
                        selectionArgs?.getOrNull(1) as? String
                    } else {
                        selectionArgs?.getOrNull(0) as? String
                    }
                    if (displayName == existingName) {
                        // A fresh cursor per query: MediaSaver closes every cursor it reads.
                        MatrixCursor(arrayOf(MediaStore.Video.Media._ID)).apply {
                            addRow(arrayOf<Any?>(77L))
                        }
                    } else {
                        null
                    }
                }
                else -> null
            }
        }
        whenever(resolver.insert(any(), any())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            insertedValues.add(invocation.arguments[1] as ContentValues)
            pendingUri
        }
        whenever(resolver.openOutputStream(eq(pendingUri), eq("wt")))
            .thenReturn(ByteArrayOutputStream())
        whenever(resolver.update(any(), any(), anyOrNull(), anyOrNull())).thenReturn(1)
        whenever(resolver.delete(any(), anyOrNull(), anyOrNull())).thenReturn(1)

        val context = mock<Context>()
        doReturn(resolver).whenever(context).contentResolver
        return context to resolver
    }
}
