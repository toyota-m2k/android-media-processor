package io.github.toyota32k.media.lib

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.toyota32k.media.lib.processor.ConcatOptions
import io.github.toyota32k.media.lib.processor.ConvertOptions
import io.github.toyota32k.media.lib.processor.Processor
import io.github.toyota32k.media.lib.processor.contract.IProcessorOptions
import io.github.toyota32k.media.lib.strategy.PresetAudioStrategies
import io.github.toyota32k.media.lib.strategy.PresetVideoStrategies
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 再エンコードしたとき、コーデックに残っている末尾のデータが捨てられず、最後まで出力されることを確認する。
 *
 * 素材は 30fps / 4秒 (120フレーム)。
 * エミュレーターの H.264 デコーダーは失敗することがあるので、mpeg4 の動画を使う。
 */
@RunWith(AndroidJUnit4::class)
class EndOfStreamTest {
    private companion object {
        const val AV = "av_4s.mp4"                      // 映像 4秒 + 音声 4秒 (48kHz stereo)
        const val VIDEO_ONLY = "video_only_4s.mp4"      // 映像 4秒
        const val SHORT_AUDIO = "short_audio_4s.mp4"    // 映像 4秒 + 音声 2秒 (44.1kHz mono)
        const val B_FRAMES = "bframes_4s.mp4"           // 映像 4秒 (H.264, Bフレームあり, open GOP) + 音声 4秒
        const val FRAME_US = 1_000_000L / 30
        const val SEC = 1_000_000L
        const val AUDIO_TOLERANCE_US = 100_000L
        const val TIMEOUT_MS = 60_000L
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class Track(val times: List<Long>) {
        val count get() = times.size
        val last get() = times.max()
        val maxGap get() = times.sorted().zipWithNext { a, b -> b - a }.maxOrNull() ?: 0L
        val minGap get() = times.sorted().zipWithNext { a, b -> b - a }.minOrNull() ?: 0L
        override fun toString() = if (times.isEmpty()) "none" else "count=$count last=$last gap=$minGap..$maxGap"
    }

    private fun readTrack(file: File, type: String): Track {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(type) == true
            } ?: return Track(emptyList())
            extractor.selectTrack(index)
            return Track(buildList {
                while (extractor.sampleTrackIndex >= 0) {     // 音声の先頭は負の時刻になることがあるので、sampleTime では判断しない
                    add(extractor.sampleTime)
                    extractor.advance()
                }
            })
        } finally {
            extractor.release()
        }
    }

    private fun asset(name: String): File {
        val file = File(context.cacheDir, name)
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { src ->
            file.outputStream().use { src.copyTo(it) }
        }
        return file
    }

    private fun output(name: String) = File(context.cacheDir, "out_$name.mp4").apply { delete() }

    private fun process(name: String, output: File, options: IProcessorOptions): Pair<Track, Track> {
        val result = runBlocking { withTimeout(TIMEOUT_MS) { Processor().process(options, null) } }
        assertTrue("$name: ${result.exception}", result.succeeded)
        val video = readTrack(output, "video/")
        val audio = readTrack(output, "audio/")
        Log.i("EndOfStreamTest", "$name: video=[$video] audio=[$audio]")
        return video to audio
    }

    private fun convert(name: String, input: String, customize: ConvertOptions.Builder.() -> Unit = {}): Pair<Track, Track> {
        val output = output(name)
        return process(name, output, ConvertOptions.Builder()
            .input(asset(input))
            .output(output)
            .videoStrategy(PresetVideoStrategies.AVC720Profile)
            .audioStrategy(PresetAudioStrategies.AACDefault)
            .apply(customize)
            .build())
    }

    private fun concat(name: String, vararg inputs: String): Pair<Track, Track> {
        val output = output(name)
        return process(name, output, ConcatOptions.Builder()
            .apply { inputs.forEach { addInput(asset(it)) } }
            .output(output)
            .videoStrategy(PresetVideoStrategies.AVC720Profile)
            .audioStrategy(PresetAudioStrategies.AACDefault)
            .build())
    }

    private fun assertVideo(expectedFrames: Int, video: Track) {
        assertEquals("frame count", expectedFrames, video.count)
        assertEquals("last frame", (expectedFrames - 1) * FRAME_US.toDouble(), video.last.toDouble(), FRAME_US * 1.5)
        assertTrue("no gap at the joint: ${video.maxGap}", video.maxGap <= FRAME_US * 2.5)
    }

    private fun assertAudio(expectedUs: Long, audio: Track) {
        assertEquals("audio duration", expectedUs.toDouble(), audio.last.toDouble(), AUDIO_TOLERANCE_US.toDouble())
        assertTrue("no gap at the joint: ${audio.maxGap}", audio.maxGap <= AUDIO_TOLERANCE_US)
    }


    @Test
    fun wholeFile() {
        val (video, audio) = convert("whole", AV)
        assertVideo(120, video)
        assertAudio(4 * SEC, audio)
    }

    @Test
    fun videoOnly() {
        val (video, audio) = convert("videoOnly", VIDEO_ONLY)
        assertVideo(120, video)
        assertEquals(0, audio.count)
    }

    @Test
    fun audioIsShorterThanVideo() {
        val (video, audio) = convert("shortAudio", SHORT_AUDIO)
        assertVideo(120, video)
        assertAudio(2 * SEC, audio)
    }

    @Test
    fun noAudioInRange() {
        // 音声が終わった後の範囲だけを切り出す
        val (video, _) = convert("noAudioInRange", SHORT_AUDIO) {
            clipStartUs(3 * SEC)
        }
        assertVideo(30, video)
    }

    @Test
    fun trailingRange() {
        val (video, audio) = convert("trailing", AV) {
            clipStartUs(1 * SEC)
        }
        assertVideo(90, video)
        assertAudio(3 * SEC, audio)
    }

    @Test
    fun multipleRanges() {
        val (video, audio) = convert("multi", AV) {
            trimming {
                addRangeMs(0, 1000)
                addRangeMs(1500, 2500)
                addRangeMs(3000, 4000)
            }
        }
        assertVideo(90, video)
        assertAudio(3 * SEC, audio)
    }

    @Test
    fun limitDuration() {
        val (video, _) = convert("limit", AV) {
            limitDuration(2000L)
        }
        assertVideo(60, video)
    }

    @Test
    fun concatSameSources() {
        val (video, audio) = concat("concat", AV, AV)
        assertVideo(240, video)
        assertAudio(8 * SEC, audio)
    }

    @Test
    fun concatWithSilentSource() {
        val (video, audio) = concat("concatSilent", AV, VIDEO_ONLY, AV)
        assertVideo(360, video)
        assertAudio(12 * SEC, audio)
    }

    @Test
    fun concatWithShortAudio() {
        val (video, _) = concat("concatShort", SHORT_AUDIO, AV)
        assertVideo(240, video)
    }

    @Test
    fun rangeWithoutFrames() {
        // 同じキーフレームに寄せられて、範囲の中にフレームがない場合も、待ち続けずに次の範囲に進む
        val (video, _) = convert("rangeWithoutFrames", AV) {
            trimming {
                addRangeMs(400, 450)
                addRangeMs(1000, 2000)
            }
        }
        assertVideo(30, video)
    }

    @Test
    fun manyShortRanges() {
        // つなぎ目が多くても、時刻が逆戻りしない
        val (video, audio) = convert("manyShortRanges", AV) {
            trimming {
                for (i in 0 until 7) addRangeMs(i * 500L, i * 500L + 300L)
            }
        }
        assertVideo(63, video)
        assertAudio(7 * SEC * 3 / 10, audio)
    }

    // region 再エンコードなし

    private fun passThrough(name: String, input: String, customize: ConvertOptions.Builder.() -> Unit = {}): Pair<Track, Track> {
        return convert(name, input) {
            videoStrategy(PresetVideoStrategies.InvalidStrategy)
            audioStrategy(PresetAudioStrategies.InvalidStrategy)
            customize()
        }
    }

    /** サンプルの並び（デコード順）と、先頭からの相対時刻が一致することを確認する。 */
    private fun assertSameTimes(expected: List<Long>, actual: Track) {
        assertEquals("sample count", expected.size, actual.count)
        expected.zip(actual.times).forEachIndexed { i, (e, a) ->
            assertEquals("sample #$i", (e - expected.first()).toDouble(), (a - actual.times.first()).toDouble(), 100.0)
        }
    }

    @Test
    fun passThroughWholeFile() {
        for (input in listOf(AV, B_FRAMES)) {
            val (video, audio) = passThrough("pass_$input", input)
            assertSameTimes(readTrack(asset(input), "video/").times, video)
            // 負の時刻のサンプル（エンコーダーの遅延による無音部分）は、範囲の先頭 (0) より前なので出力されない
            assertSameTimes(readTrack(asset(input), "audio/").times.filter { it >= 0 }, audio)
        }
    }

    @Test
    fun passThroughMultipleRanges() {
        val (video, audio) = passThrough("passMulti", AV) {
            trimming {
                addRangeMs(0, 1000)
                addRangeMs(1500, 2500)
                addRangeMs(3000, 4000)
            }
        }
        assertVideo(90, video)
        assertTrue("no overlap at the joint: ${video.minGap}", video.minGap >= FRAME_US / 2)
        assertAudio(3 * SEC, audio)
    }

    @Test
    fun passThroughMultipleRangesWithBFrames() {
        val (video, audio) = passThrough("passMultiB", B_FRAMES) {
            trimming {
                addRangeMs(0, 1000)
                addRangeMs(2000, 4000)
            }
        }
        // キーフレームの直後にある、それより前に表示されるBフレームも、読み飛ばさずに出力する（読み飛ばすと、後続のフレームが崩れる）
        assertVideo(90, video)
        assertTrue("no overlap at the joint: ${video.minGap}", video.minGap >= FRAME_US / 2)
        assertAudio(3 * SEC, audio)
    }

    @Test
    fun passThroughLimitDuration() {
        val (video, _) = passThrough("passLimit", AV) {
            limitDuration(2000L)
        }
        assertVideo(60, video)
    }

    // endregion
}
