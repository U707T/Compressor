package compress.joshattic.us.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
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
}
