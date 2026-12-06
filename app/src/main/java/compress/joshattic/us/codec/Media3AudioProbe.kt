package compress.joshattic.us.codec

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataReader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor

/**
 * 「第二条腿」的音轨探测：用 Media3 自己的解析器再看一遍文件。
 *
 * 正常探测走 [android.media.MediaExtractor]（平台解析器），但有些容器里的音轨
 * 平台解析器描述不了 —— 例如 MP4 里以 `ipcm` 条目存放的未压缩 PCM。导出管线用的
 * 是 Media3 的解析器（`Mp4Extractor` 支持 `ipcm`/`fpcm`），所以「探测说没有音轨」
 * 与「导出能不能读到音轨」可能不一致：平台探测判无音轨时，本类的结论用于兜底，
 * 避免把一条真实存在的音轨当成「源本来无声」而静默剥掉。
 *
 * 只处理本地 `file://` / `content://`，解析失败一律返回 null（调用方维持原判断）。
 */
@UnstableApi
object Media3AudioProbe {

    /** 轨道信息已收集完成，提前结束解析。 */
    private class StopParsing : RuntimeException()

    private class Collector : ExtractorOutput {
        var audioFormat: Format? = null
        private val outputs = mutableMapOf<Int, TrackOutput>()

        override fun track(id: Int, type: Int): TrackOutput =
            outputs.getOrPut(id) {
                object : TrackOutput {
                    override fun format(format: Format) {
                        if (type == C.TRACK_TYPE_AUDIO && audioFormat == null) {
                            audioFormat = format
                        }
                    }

                    override fun sampleData(
                        input: DataReader,
                        length: Int,
                        allowEndOfInput: Boolean,
                        sampleDataPart: Int
                    ): Int {
                        // Discard rather than buffer: the probe never needs samples.
                        var remaining = length
                        var total = 0
                        val buffer = ByteArray(minOf(length, 8192).coerceAtLeast(1))
                        while (remaining > 0) {
                            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                            if (read == C.RESULT_END_OF_INPUT) break
                            total += read
                            remaining -= read
                        }
                        return total
                    }

                    override fun sampleData(
                        data: ParsableByteArray,
                        length: Int,
                        sampleDataPart: Int
                    ) {
                        // endTracks() stops the parse before any sample is read;
                        // this is only a defensive no-op.
                        runCatching { data.skipBytes(length) }
                    }

                    override fun sampleMetadata(
                        timeUs: Long,
                        flags: Int,
                        size: Int,
                        offset: Int,
                        cryptoData: TrackOutput.CryptoData?
                    ) {
                    }
                }
            }

        override fun endTracks() {
            // The movie header is parsed: track formats are known, samples are not
            // needed. Throwing is the documented way to stop an extractor early.
            throw StopParsing()
        }

        override fun seekMap(seekMap: SeekMap) {}
    }

    /** Returns the audio [Format] Media3 would read from [uri], or null. */
    fun findAudioFormat(context: Context, uri: Uri): Format? {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "file" && scheme != "content") return null
        val dataSource = DefaultDataSource.Factory(context).createDataSource()
        return try {
            var length = open(dataSource, uri, 0L)
            var input: ExtractorInput = DefaultExtractorInput(dataSource, 0L, length)
            val extractor = Mp4Extractor()
            if (!extractor.sniff(input)) {
                return null
            }
            // sniff() consumed part of the stream; reopen from the start.
            dataSource.close()
            length = open(dataSource, uri, 0L)
            input = DefaultExtractorInput(dataSource, 0L, length)
            val collector = Collector()
            extractor.init(collector)
            val position = PositionHolder()
            try {
                while (true) {
                    val result = extractor.read(input, position)
                    if (result == Extractor.RESULT_END_OF_INPUT) break
                    if (result == Extractor.RESULT_SEEK) {
                        // moov is stored after mdat: reopen at the requested offset.
                        dataSource.close()
                        length = open(dataSource, uri, position.position)
                        input = DefaultExtractorInput(dataSource, position.position, length)
                    }
                }
            } catch (_: StopParsing) {
                // All track formats have been reported.
            } catch (_: Exception) {
                // Track formats are reported before samples, so a later parse
                // error must not discard an already discovered audio track.
            }
            collector.audioFormat
        } catch (_: Exception) {
            null
        } finally {
            runCatching { dataSource.close() }
        }
    }

    private fun open(dataSource: DataSource, uri: Uri, position: Long): Long {
        val remaining = dataSource.open(DataSpec(uri, position, C.LENGTH_UNSET.toLong()))
        return if (remaining == C.LENGTH_UNSET.toLong()) 0L else remaining
    }
}
