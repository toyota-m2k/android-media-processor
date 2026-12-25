package io.github.toyota32k.media.lib.processor.track

/**
 * コーデックから反応がない状態が続いていないかを監視するクラス
 *
 * コーデックは非同期に動作するので、一時的に入出力バッファが取り出せないだけでは終了と判断できない。
 * EOS が出てくるまで待つ必要があるが、不具合などで反応がなくなったときに永久に待ち続けないよう、上限を設ける。
 *
 * アプリが一時停止されていた時間を数えないよう、経過時刻ではなく、実際に待った時間の合計で判断する。
 */
internal class StallGuard(private val limitMs: Long = LIMIT_MS) {
    companion object {
        const val LIMIT_MS = 10_000L
        private const val WAIT_MS = 1L
    }
    private var waitedMs = 0L

    /**
     * 処理が進んだときに呼ぶ。
     */
    fun reset() {
        waitedMs = 0L
    }

    /**
     * 処理が進まなかったときに呼ぶ。少しだけ待つ。
     * @return true: 上限を超えた / false: まだ待ってよい
     */
    fun waitForProgress(limitMs: Long = this.limitMs): Boolean {
        Thread.sleep(WAIT_MS)
        waitedMs += WAIT_MS
        return waitedMs >= limitMs
    }
}
