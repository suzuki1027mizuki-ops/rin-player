package com.rin.audioeditor.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/** start から n フレームを out（チャンネル交互の 16bit）に書く。 */
typealias RenderFn = (start: Long, n: Int, out: ShortArray) -> Unit

object Mp3Writer {
    fun write(
        file: File,
        sampleRate: Int,
        channels: Int,
        bitrateKbps: Int,
        totalFrames: Long,
        render: RenderFn,
        progress: (Float) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ) {
        val enc = Mp3Encoder(sampleRate, channels, bitrateKbps)
        val chunk = 4608
        val pcm = ShortArray(chunk * channels)
        val left = IntArray(chunk)
        val right = IntArray(chunk)
        val outBuf = ByteArray(enc.outBufferSize(chunk))
        try {
            BufferedOutputStream(FileOutputStream(file), 1 shl 16).use { os ->
                var pos = 0L
                while (pos < totalFrames) {
                    if (cancelled()) throw InterruptedException()
                    val n = minOf(chunk.toLong(), totalFrames - pos).toInt()
                    render(pos, n, pcm)
                    if (channels == 1) {
                        for (i in 0 until n) {
                            val v = pcm[i].toInt() shl 16
                            left[i] = v; right[i] = v
                        }
                    } else {
                        for (i in 0 until n) {
                            left[i] = pcm[2 * i].toInt() shl 16
                            right[i] = pcm[2 * i + 1].toInt() shl 16
                        }
                    }
                    val w = enc.encode(left, right, n, outBuf)
                    check(w >= 0) { "MP3 エンコードに失敗しました ($w)" }
                    os.write(outBuf, 0, w)
                    pos += n
                    progress(pos.toFloat() / totalFrames)
                }
                val w = enc.flush(outBuf)
                if (w > 0) os.write(outBuf, 0, w)
            }
            runCatching { RandomAccessFile(file, "rw").use { enc.writeInfoFrame(it) } }
        } finally {
            enc.close()
        }
    }
}

object AacWriter {
    private val RATES = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)

    fun write(
        file: File,
        sampleRate: Int,
        channels: Int,
        bitrate: Int,
        totalFrames: Long,
        render: RenderFn,
        progress: (Float) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ) {
        // AAC エンコーダが対応しないサンプルレート（96kHz など）のときだけ 48kHz 以下に変換する
        val outRate = if (sampleRate in RATES) sampleRate else RATES.filter { it <= sampleRate }.maxOrNull() ?: 48000
        val src: RenderFn
        val outFrames: Long
        if (outRate == sampleRate) {
            src = render; outFrames = totalFrames
        } else {
            val rs = LinearResampler(sampleRate, outRate, channels, render)
            src = rs::read; outFrames = totalFrames * outRate / sampleRate
        }

        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, outRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 16)
        }
        // 先頭に入る遅れ（エンコーダ遅延）が決まっている、Android 標準のソフトウェアエンコーダを使う
        val sw = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { it.isEncoder && it.name == SW_ENCODER }
        }.getOrDefault(false)
        val codec = if (sw) MediaCodec.createByCodecName(SW_ENCODER) else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var muxStarted = false
        val info = MediaCodec.BufferInfo()
        val maxChunk = 4096
        val pcm = ShortArray(maxChunk * channels)
        var pos = 0L
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone) {
                if (cancelled()) throw InterruptedException()
                var fed = false
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(0)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!
                        buf.clear()
                        if (pos >= outFrames) {
                            codec.queueInputBuffer(idx, 0, 0, pos * 1_000_000L / outRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val cap = buf.capacity() / (2 * channels)
                            val n = minOf(minOf(cap, maxChunk).toLong(), outFrames - pos).toInt()
                            src(pos, n, pcm)
                            buf.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, 0, n * channels)
                            codec.queueInputBuffer(idx, 0, n * channels * 2, pos * 1_000_000L / outRate, 0)
                            pos += n
                            progress(pos.toFloat() / outFrames)
                        }
                        fed = true
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, if (fed) 0 else 5_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxStarted = true
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && muxStarted) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        muxer.writeSampleData(track, ob, info)
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            if (muxStarted) runCatching { muxer.stop() }
            muxer.release()
        }
        stripMp4Metadata(file)
        // 先頭の遅れと末尾の詰め物を、再生時に飛ばすよう書き込む（ないと頭に約 43ms の無音が入り、ループの継ぎ目に隙間ができる）
        // （ほかのエンコーダは遅れの量がわからないので書かない）
        if (sw) runCatching { addEditList(file, ENCODER_DELAY.toLong(), outFrames, outRate) }
    }

    /** AAC-LC のエンコーダ遅延（サンプル）。c2.android.aac.encoder で実測。 */
    const val ENCODER_DELAY = 2048
    private const val SW_ENCODER = "c2.android.aac.encoder"

    private class Box(val type: String, val start: Int, val size: Int, val header: Int)

    private fun children(b: java.nio.ByteBuffer, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var p = from
        while (p + 8 <= to) {
            var size = b.getInt(p).toLong() and 0xffffffffL
            val type = String(ByteArray(4) { b.get(p + 4 + it) }, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                size = b.getLong(p + 8); header = 16
            } else if (size == 0L) size = (to - p).toLong()
            if (size < header || p + size > to) break
            out += Box(type, p, size.toInt(), header)
            p += size.toInt()
        }
        return out
    }

    /**
     * 音声トラックに編集リスト（edts/elst）を加え、先頭 delay サンプルを飛ばして frames サンプルだけ再生させる。
     * moov がファイルの最後にあるとき（MediaMuxer の出力）だけ行う。音声データの位置は変わらない。
     */
    fun addEditList(file: File, delay: Long, frames: Long, sampleRate: Int): Boolean {
        RandomAccessFile(file, "rw").use { raf ->
            val len = raf.length()
            // 最上位の箱をたどって moov を探す
            var pos = 0L
            var moovPos = -1L
            var moovSize = 0L
            while (pos + 8 <= len) {
                raf.seek(pos)
                var size = raf.readInt().toLong() and 0xffffffffL
                val type = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.ISO_8859_1)
                if (size == 1L) size = raf.readLong() else if (size == 0L) size = len - pos
                if (size < 8) return false
                if (type == "moov") {
                    moovPos = pos; moovSize = size
                }
                pos += size
            }
            if (moovPos < 0 || moovPos + moovSize != len || moovSize > 16 shl 20) return false
            val bytes = ByteArray(moovSize.toInt())
            raf.seek(moovPos)
            raf.readFully(bytes)
            val b = java.nio.ByteBuffer.wrap(bytes)
            val moov = children(b, 0, bytes.size).singleOrNull { it.type == "moov" } ?: return false
            val top = children(b, moov.start + moov.header, moov.start + moov.size)
            val mvhd = top.firstOrNull { it.type == "mvhd" } ?: return false
            val traks = top.filter { it.type == "trak" }
            if (traks.size != 1) return false
            val trak = traks[0]
            val inTrak = children(b, trak.start + trak.header, trak.start + trak.size)
            if (inTrak.any { it.type == "edts" }) return false
            val tkhd = inTrak.firstOrNull { it.type == "tkhd" } ?: return false
            val mdia = inTrak.firstOrNull { it.type == "mdia" } ?: return false
            val mdhd = children(b, mdia.start + mdia.header, mdia.start + mdia.size).firstOrNull { it.type == "mdhd" } ?: return false

            fun timescale(box: Box): Long {
                val v = b.get(box.start + box.header).toInt()
                return b.getInt(box.start + box.header + if (v == 1) 20 else 12).toLong() and 0xffffffffL
            }
            fun setDuration(box: Box, at0: Int, at1: Int, d: Long) {
                val v = b.get(box.start + box.header).toInt()
                if (v == 1) b.putLong(box.start + box.header + at1, d) else b.putInt(box.start + box.header + at0, d.coerceAtMost(0xffffffffL).toInt())
            }
            val movieTs = timescale(mvhd)
            val mediaTs = timescale(mdhd)
            if (movieTs <= 0 || mediaTs <= 0) return false
            val segment = frames * movieTs / sampleRate
            val mediaTime = delay * mediaTs / sampleRate
            // 曲の長さの表示も、飛ばした後の長さにそろえる
            setDuration(mvhd, 16, 24, segment)
            setDuration(tkhd, 20, 28, segment)

            val v1 = segment > 0xffffffffL
            val elstBody = java.nio.ByteBuffer.allocate(if (v1) 28 else 20)
            elstBody.putInt(if (v1) 1 shl 24 else 0).putInt(1)
            if (v1) elstBody.putLong(segment).putLong(mediaTime) else elstBody.putInt(segment.toInt()).putInt(mediaTime.toInt())
            elstBody.putInt(0x00010000) // 再生速度 1.0
            val elst = java.nio.ByteBuffer.allocate(8 + elstBody.capacity()).putInt(8 + elstBody.capacity()).put("elst".toByteArray(Charsets.ISO_8859_1)).put(elstBody.array()).array()
            val edts = java.nio.ByteBuffer.allocate(8 + elst.size).putInt(8 + elst.size).put("edts".toByteArray(Charsets.ISO_8859_1)).put(elst).array()

            // trak の中の tkhd の直後に入れる。箱の大きさは 32bit の形のものだけ扱う
            if (moov.header != 8 || trak.header != 8) return false
            val out = java.io.ByteArrayOutputStream(bytes.size + edts.size)
            val insertAt = tkhd.start + tkhd.size
            out.write(bytes, 0, insertAt)
            out.write(edts)
            out.write(bytes, insertAt, bytes.size - insertAt)
            val nb = java.nio.ByteBuffer.wrap(out.toByteArray())
            nb.putInt(moov.start, moov.size + edts.size)
            nb.putInt(trak.start, trak.size + edts.size)
            raf.seek(moovPos)
            raf.write(nb.array())
            return true
        }
    }

    /**
     * MediaMuxer が自動で入れるメタデータ（moov 直下の meta / udta。中身は com.android.version など）を
     * 同じ大きさの free ボックスに変えて無効にする（ファイル内の位置がずれないので安全）。
     */
    fun stripMp4Metadata(file: File) {
        RandomAccessFile(file, "rw").use { raf ->
            val len = raf.length()
            var pos = 0L
            while (pos + 8 <= len) {
                raf.seek(pos)
                var size = raf.readInt().toLong() and 0xffffffffL
                val type = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.ISO_8859_1)
                var header = 8L
                if (size == 1L) {
                    size = raf.readLong(); header = 16
                } else if (size == 0L) size = len - pos
                if (size < header) return
                if (type == "moov") {
                    var c = pos + header
                    val end = pos + size
                    while (c + 8 <= end) {
                        raf.seek(c)
                        val cs = raf.readInt().toLong() and 0xffffffffL
                        val ct = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.ISO_8859_1)
                        if (cs < 8) break
                        if (ct == "meta" || ct == "udta") {
                            raf.seek(c + 4)
                            raf.write("free".toByteArray(Charsets.ISO_8859_1))
                            raf.write(ByteArray((cs - 8).toInt()))
                        }
                        c += cs
                    }
                }
                pos += size
            }
        }
    }
}

/** 線形補間による簡易サンプルレート変換（AAC が対応しないレートのときだけ使う）。 */
class LinearResampler(
    private val inRate: Int,
    private val outRate: Int,
    private val channels: Int,
    private val render: RenderFn,
) {
    private var buf = ShortArray(0)
    private var bufStart = -1L
    private var bufLen = 0

    private fun ensure(from: Long, n: Int) {
        if (bufStart >= 0 && from >= bufStart && from + n <= bufStart + bufLen) return
        if (buf.size < n * channels) buf = ShortArray(n * channels)
        render(from, n, buf)
        bufStart = from
        bufLen = n
    }

    fun read(start: Long, n: Int, out: ShortArray) {
        val ratio = inRate.toDouble() / outRate
        val first = (start * ratio).toLong()
        val last = ((start + n) * ratio).toLong() + 2
        ensure(first, (last - first).toInt())
        for (i in 0 until n) {
            val p = (start + i) * ratio
            val ip = p.toLong()
            val fr = (p - ip).toFloat()
            val a = ((ip - bufStart) * channels).toInt()
            for (c in 0 until channels) {
                val s0 = buf[a + c].toInt()
                val s1 = if (a + channels + c < bufLen * channels) buf[a + channels + c].toInt() else s0
                out[i * channels + c] = (s0 + (s1 - s0) * fr).toInt().toShort()
            }
        }
    }
}
