package io.github.toyota32k.media.lib.processor.track

import android.media.MediaCodec
import android.media.MediaFormat
import io.github.toyota32k.media.lib.io.IInputMediaFile
import io.github.toyota32k.media.lib.format.MetaData
import io.github.toyota32k.media.lib.format.mime
import io.github.toyota32k.media.lib.processor.contract.IBufferSource
import io.github.toyota32k.media.lib.report.Report
import io.github.toyota32k.media.lib.strategy.IVideoStrategy
import io.github.toyota32k.media.lib.internals.surface.InputSurface
import io.github.toyota32k.media.lib.internals.surface.OutputSurface
import io.github.toyota32k.media.lib.internals.surface.RenderOption
import io.github.toyota32k.media.lib.misc.MediaConstants

class EncodeVideoTrack(inPath:IInputMediaFile, inputMetaData: MetaData, maxDurationUs:Long, bufferSource: IBufferSource, report: Report, val strategy: IVideoStrategy, val renderOption: RenderOption,
                       /**
                        * 出力フォーマットを固定する場合に指定（結合(concat)用）。
                        * null なら従来通り、strategy.createOutputFormat() で入力フォーマットから導出する。
                        */
                       private val fixedOutputFormat: MediaFormat? = null)
    : AbstractEncodeTrack(inPath, inputMetaData, maxDurationUs, bufferSource, report, video=true) {
    private var mOutputSurface:OutputSurface? = null    // for Decoder （in/outがややこしいので注意... decoder/encoderの気持ちになって in/out）
    private var mInputSurface:InputSurface? = null      // for Encoder

    override fun startRange(startFromUS: Long): Long {
        if (!isAvailable) return 0L

        logger.assertStrongly(mOutputSurface == null, "already opened")

        // 入力の Rotation をリセットする。
        // デコード、エンコードは、Rotation されていない状態（正位置）に対して実行し、Muxerで Rotationを設定する。
        // そうしないと、回転した状態で再エンコードされ、Width/Heightが入れ替わって画像が歪んでしまう。
        // （旧Converterでも、同様の実装があり、Processorへの移植漏れだった。）
        if (inputTrackMediaFormat.containsKey(MediaConstants.KEY_ROTATION_DEGREES)) { // Decoded video is rotated automatically in Android 5.0 lollipop.
            // Turn off here because we don't want to encode rotated one.
            // refer: https://android.googlesource.com/platform/frameworks/av/+blame/lollipop-release/media/libstagefright/Utils.cpp
            inputTrackMediaFormat.setInteger(MediaConstants.KEY_ROTATION_DEGREES, 0)
        }

        // ハマりポイントｗｗｗ
        // 必ず、Encoder-->Decoder の順に初期化＆開始する。そうしないと、Decoder側の inputSurfaceの初期化に失敗する。
        mEncoder = strategy.createEncoder().apply {
            outputTrackMediaFormat = fixedOutputFormat ?: strategy.createOutputFormat(inputTrackMediaFormat, inputMetaData, this, renderOption)
            configure(outputTrackMediaFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            mInputSurface = InputSurface(this.createInputSurface()).apply { makeCurrent() }
            start()
            report.updateVideoEncoder(this)
        }

        mOutputSurface = OutputSurface(renderOption).also { outputSurface ->
            mDecoder = MediaCodec.createDecoderByType(inputTrackMediaFormat.mime ?: extractor.getTrackFormat(trackIndex).mime!!)
                .apply {
                    configure(inputTrackMediaFormat, outputSurface.surface, null, 0)
                    start()
                    report.updateVideoDecoder(this)
                }
        }
        return super.startRange(startFromUS)
    }

    override fun endRange() {
        mDecoder?.apply {
            stop()
            release()
        }
        mDecoder = null
        mEncoder?.apply {
            stop()
            release()
        }
        mEncoder = null
        mOutputSurface?.release()
        mOutputSurface = null
        mInputSurface?.release()
        mInputSurface = null
    }

    override fun onDecoderOutputFormatChanged(formatFromDecoder: MediaFormat) {
        logger.verbose()
    }

    override fun transformAndTransfer(index: Int, bufferInfo: MediaCodec.BufferInfo, eos: Boolean) {
        val decoder = mDecoder ?: throw IllegalStateException("decoder is already closed.")
        val outputSurface = mOutputSurface ?: throw IllegalStateException("outputSurface is already closed.")
        val inputSurface = mInputSurface ?: throw IllegalStateException("inputSurface is already closed.")

        val render = bufferInfo.size>0
        decoder.releaseOutputBuffer(index, render)
        if (render) {
            outputSurface.awaitNewImage()
            outputSurface.drawImage()
            inputSurface.setPresentationTime(bufferInfo.presentationTimeUs * 1000)
            inputSurface.swapBuffers()
        }
        if (eos) {
            // すべてのフレームを描画し終えたので、エンコーダーに EOS を通知し、内部に残っているデータを出力させる。
            logger.debug("found eos")
            mEncoder?.signalEndOfInputStream() ?: throw IllegalStateException("encoder is already closed.")
            eosDecoder = true
        }
    }
    override fun finalize() {
        super.finalize()
        report.videoExtractedDurationUs = presentationTimeUs
    }
}