package io.github.toyota32k.media.lib.processor.track

import android.media.MediaExtractor
import android.media.MediaFormat
import io.github.toyota32k.logger.UtLog
import io.github.toyota32k.media.lib.format.MetaData
import io.github.toyota32k.media.lib.io.IInputMediaFile
import io.github.toyota32k.media.lib.processor.Processor
import io.github.toyota32k.media.lib.processor.contract.IBufferSource
import io.github.toyota32k.media.lib.processor.contract.ITrack
import io.github.toyota32k.media.lib.report.Report
import io.github.toyota32k.media.lib.types.RangeUs.Companion.formatAsUs
import kotlin.math.max
import kotlin.math.min

/**
 * ITrack の共通・基底実装
 */
abstract class AbstractBaseTrack(val inPath:IInputMediaFile, val inputMetaData: MetaData, val maxDurationUs:Long, val bufferSource: IBufferSource, val report: Report, val video:Boolean) : ITrack {
    private companion object {
        const val DEFAULT_VIDEO_INTERVAL_US = 1_000_000L / 30           // 30fps
        const val DEFAULT_AUDIO_INTERVAL_US = 1_000_000L * 1024 / 48000 // AAC 1フレーム (48kHz)
        const val MAX_LEADING_SAMPLES = 32
    }
    private val rawExtractor = inPath.openExtractor()
    override var presentationTimeUs:Long = 0L
    override var currentRangeStartPresentationTimeUs: Long = 0L
    protected var currentRangeStartTimeUs: Long = 0L                        // startRange()でシークした入力動画上の再生位置
    protected var sampleCountInRange: Int = 0                               // 現在のRangeで読み込んだサンプル数
        private set


    protected val buffer get() = bufferSource.buffer
    protected val bufferInfo get() = bufferSource.bufferInfo
    val extractor = rawExtractor.obj
    val trackIndex:Int = findTrackIdx(video)
    val inputTrackMediaFormat: MediaFormat = if (trackIndex>=0) extractor.getTrackFormat(trackIndex) else MediaFormat() // ダミー
    open val outputTrackMediaFormat: MediaFormat = inputTrackMediaFormat

    override val isAvailable: Boolean get() = trackIndex>=0
    lateinit var muxer: SyncMuxer
    val logger = UtLog("T(${if(video) "V" else "A"})", Processor.logger, this::class.java)

    init {
        logger.info("available = $isAvailable")
        if (isAvailable) {
            extractor.selectTrack(trackIndex)
        }
    }

    protected fun findTrackIdx(video: Boolean): Int {
        val type = if (video) "video/" else "audio/"
        for (idx in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(idx)
            val mime = format.getString(MediaFormat.KEY_MIME)
            if (mime?.startsWith(type) == true) {
                return idx
            }
        }
        return -1
    }

    override fun setup(muxer: SyncMuxer) {
        if (isAvailable) {
            logger.debug()
            this.muxer = muxer
        }
    }

    /**
     * 出力PTSの開始オフセットを設定する（結合用）。
     * startRange() が currentRangeStartPresentationTimeUs = presentationTimeUs とすることで、
     * 以降の出力PTSは baseUs から連続する。
     */
    override fun setBasePresentationTimeUs(baseUs: Long) {
        logger.info("base presentation time = ${baseUs.formatAsUs()}")
        presentationTimeUs = baseUs
        currentRangeStartPresentationTimeUs = baseUs
    }

    override fun startRange(startFromUS:Long):Long {
        return if (isAvailable) {
            logger.info("Seek To ${startFromUS.formatAsUs()}")
            // presentationTimeUs は前のRangeの最後のサンプルの時刻なので、次のRangeは、その１サンプル分後ろから始める。
            presentationTimeUs += averageSampleIntervalUs()
            sampleCountInRange = 0
            currentRangeStartPresentationTimeUs = presentationTimeUs
//            currentRangeStartPresentationTimeUs = durationEstimator.estimatedDurationUs
//            logger.debug("startTimeUs = ${currentRangeStartPresentationTimeUs.formatAsUs()} / estimated=${durationEstimator.estimatedDurationUs.formatAsUs()} (diff=${(currentRangeStartPresentationTimeUs - durationEstimator.estimatedDurationUs).formatAsUs()}")
            extractor.seekTo(startFromUS, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            findEarliestSampleTimeUs().apply {
                currentRangeStartTimeUs = this
            }
        } else -1
    }

    /**
     * 現在のRangeの平均サンプル間隔（サンプルがなければ 0）
     */
    private fun averageSampleIntervalUs(): Long {
        return when {
            sampleCountInRange == 0 -> 0L
            sampleCountInRange == 1 -> if (video) DEFAULT_VIDEO_INTERVAL_US else DEFAULT_AUDIO_INTERVAL_US
            else -> (presentationTimeUs - currentRangeStartPresentationTimeUs) / (sampleCountInRange - 1)
        }
    }

    /**
     * 入力動画上の時刻を、出力動画上の時刻に変換する。
     */
    protected fun toPresentationTimeUs(sampleTimeUs: Long): Long {
        return currentRangeStartPresentationTimeUs + sampleTimeUs - currentRangeStartTimeUs
    }

    /**
     * サンプルを読み込んだときに呼び出し、処理済みの時刻を更新する。
     * Bフレームを含む動画では、サンプルが時刻順に並んでいないので、最大値を採用する。
     */
    protected fun onSampleRead(timeUs: Long) {
        presentationTimeUs = max(presentationTimeUs, timeUs)
        sampleCountInRange++
    }

    /**
     * 現在位置（シークしたキーフレーム）から始まるサンプルのうち、最も早い時刻を返す。
     *
     * open GOP の動画では、キーフレームの直後に、それより前に表示されるBフレームが並んでいることがある。
     * これらを読み飛ばすと、後続のフレームが正しくデコードできなくなるので、残さなければならない。
     * キーフレームの時刻を先頭とすると、これらの時刻が前のRangeと重なる（または負になる）ので、最も早い時刻をRangeの先頭とする。
     */
    private fun findEarliestSampleTimeUs(): Long {
        val syncTimeUs = extractor.sampleTime
        if (!video || syncTimeUs <= 0L) return syncTimeUs
        var earliestUs = syncTimeUs
        for (i in 0 until MAX_LEADING_SAMPLES) {
            if (!extractor.advance() || extractor.sampleTime !in 0 until syncTimeUs) break
            earliestUs = min(earliestUs, extractor.sampleTime)
        }
        extractor.seekTo(syncTimeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        return earliestUs
    }

    override fun endRange() {
    }

    override fun finalize() {
        if (isAvailable) {
            report.updateInputSummary(inputTrackMediaFormat, inputMetaData)
            report.updateOutputSummary(outputTrackMediaFormat)
            report.updateInputFileInfo(inPath.getLength(), inputMetaData.duration ?: -1)
        }
    }

    override fun close() {
        logger.debug()
        rawExtractor.close()
    }
}