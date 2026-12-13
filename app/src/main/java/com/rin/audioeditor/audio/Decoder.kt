package com.rin.audioeditor.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DecodeResult(
    val sampleRate: Int,
    val channels: Int,
    val frames: Long,
    val mime: String,
    val bitrate: Int,
    val isVideo: Boolean,
    val peakMin: ShortArray,
    val peakMax: ShortArray,
    /** 音声の最初のサンプルの時刻（µs）。動画では映像と音声の始まりがずれていることがある。 */
    val startUs: Long = 0,
)

/** 動画・音声ファイルの音声トラックを 16bit PCM に展開し、同時に波形用ピークを作る。 */
object Decoder {

    fun decode(
        ctx: Context,
        uri: Uri,
        out: File,
        progress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ): DecodeResult {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        try {
            var audioIdx = -1
            var hasVideo = false
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/") && audioIdx < 0) audioIdx = i
                if (mime.startsWith("video/")) hasVideo = true
            }
            require(audioIdx >= 0) { "音声トラックが見つかりません" }
            ex.selectTrack(audioIdx)
            val fmt = ex.getTrackFormat(audioIdx)
            val startUs = ex.sampleTime.takeIf { it in -2_000_000L..2_000_000L } ?: 0L
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
            var bitrate = if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) fmt.getInteger(MediaFormat.KEY_BIT_RATE) else 0
            if (bitrate <= 0 && !hasVideo && durationUs > 0) {
                val size = runCatching {
                    ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
                }.getOrDefault(0L)
                if (size > 0) bitrate = (size * 8 * 1_000_000L / durationUs).toInt()
            }

            var sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var inCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var enc = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            var outCh = if (inCh == 1) 1 else 2
            var started = false

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(fmt, null, null, 0)
            codec.start()

            val os = BufferedOutputStream(FileOutputStream(out), 1 shl 16)
            val peaks = PeakBuilder()
            var frames = 0L
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var scratch = ByteArray(0)
            var fedCount = 0
            try {
                while (!outputDone) {
                    if (cancelled()) throw InterruptedException()
                    var fed = false
                    if (!inputDone) {
                        val idx = codec.dequeueInputBuffer(0)
                        if (idx >= 0) {
                            val buf = codec.getInputBuffer(idx)!!
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(idx, 0, n, ex.sampleTime, 0)
                                if (durationUs > 0 && ++fedCount % 32 == 0) {
                                    progress((ex.sampleTime.toDouble() / durationUs).toFloat().coerceIn(0f, 1f))
                                }
                                ex.advance()
                            }
                            fed = true
                        }
                    }
                    // 入力を渡せたときは待たずに出力を見る（毎回待つと実時間の数倍程度しか速度が出ない）
                    val oi = codec.dequeueOutputBuffer(info, if (fed) 0 else 5_000)
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = codec.outputFormat
                        if (!started) {
                            sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            inCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            outCh = if (inCh == 1) 1 else 2
                        }
                        if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) enc = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else if (oi >= 0) {
                        if (info.size > 0) {
                            started = true
                            val bb = codec.getOutputBuffer(oi)!!
                            bb.position(info.offset)
                            bb.limit(info.offset + info.size)
                            val src = bb.slice().order(ByteOrder.LITTLE_ENDIAN)
                            val bytesPerSample = when (enc) {
                                AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                AudioFormat.ENCODING_PCM_8BIT -> 1
                                else -> 2
                            }
                            val nFrames = info.size / (bytesPerSample * inCh)
                            val need = nFrames * outCh * 2
                            if (scratch.size < need) scratch = ByteArray(need)
                            var o = 0
                            for (f in 0 until nFrames) {
                                val base = f * inCh * bytesPerSample
                                for (c in 0 until outCh) {
                                    val v = readSample(src, base + c * bytesPerSample, enc)
                                    scratch[o++] = (v and 0xff).toByte()
                                    scratch[o++] = ((v shr 8) and 0xff).toByte()
                                    peaks.add(v)
                                }
                                peaks.endFrame()
                            }
                            os.write(scratch, 0, need)
                            frames += nFrames
                        }
                        codec.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            } finally {
                os.close()
                runCatching { codec.stop() }
                codec.release()
            }
            peaks.finish()
            return DecodeResult(sampleRate, outCh, frames, mime, bitrate, hasVideo, peaks.mins(), peaks.maxs(), startUs)
        } finally {
            ex.release()
        }
    }

    private fun readSample(b: ByteBuffer, pos: Int, enc: Int): Int = when (enc) {
        AudioFormat.ENCODING_PCM_FLOAT -> (b.getFloat(pos).coerceIn(-1f, 1f) * 32767f).toInt()
        AudioFormat.ENCODING_PCM_32BIT -> b.getInt(pos) shr 16
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            val v = (b.get(pos).toInt() and 0xff) or ((b.get(pos + 1).toInt() and 0xff) shl 8) or (b.get(pos + 2).toInt() shl 16)
            v shr 8
        }
        AudioFormat.ENCODING_PCM_8BIT -> ((b.get(pos).toInt() and 0xff) - 128) shl 8
        else -> b.getShort(pos).toInt()
    }
}

/** 256 フレームごとの最小・最大を集める。 */
class PeakBuilder {
    private var mins = ShortArray(4096)
    private var maxs = ShortArray(4096)
    private var n = 0
    private var curMin = Int.MAX_VALUE
    private var curMax = Int.MIN_VALUE
    private var inBlock = 0

    fun add(v: Int) {
        if (v < curMin) curMin = v
        if (v > curMax) curMax = v
    }

    fun endFrame() {
        inBlock++
        if (inBlock == com.rin.audioeditor.edit.Peaks.BLOCK) flush()
    }

    private fun flush() {
        if (inBlock == 0) return
        if (n == mins.size) {
            mins = mins.copyOf(n * 2); maxs = maxs.copyOf(n * 2)
        }
        mins[n] = curMin.coerceIn(-32768, 32767).toShort()
        maxs[n] = curMax.coerceIn(-32768, 32767).toShort()
        n++
        curMin = Int.MAX_VALUE; curMax = Int.MIN_VALUE; inBlock = 0
    }

    fun finish() = flush()
    fun mins(): ShortArray = mins.copyOf(n)
    fun maxs(): ShortArray = maxs.copyOf(n)
}
