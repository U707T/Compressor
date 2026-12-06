package compress.joshattic.us.codec

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Media3AudioProbeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /**
     * 兜底探测只应在真的解析出音轨时返回 Format；非 MP4 数据必须安静地返回 null，
     * 不能抛异常，也不能把「解析失败」当成「有音轨」。
     */
    @Test
    fun nonMp4PayloadDoesNotReportAudio() {
        val file = File(context.cacheDir, "not-a-video.mp4").apply {
            writeText("definitely not an mp4 file")
        }
        assertNull(Media3AudioProbe.findAudioFormat(context, Uri.fromFile(file)))
        file.delete()
    }
}
