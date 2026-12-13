package com.rin.audioeditor.audio

import de.sciss.jump3r.mp3.BRHist
import de.sciss.jump3r.mp3.BitStream
import de.sciss.jump3r.mp3.GainAnalysis
import de.sciss.jump3r.mp3.GetAudio
import de.sciss.jump3r.mp3.ID3Tag
import de.sciss.jump3r.mp3.Lame
import de.sciss.jump3r.mp3.LameGlobalFlags
import de.sciss.jump3r.mp3.MPEGMode
import de.sciss.jump3r.mp3.Parse
import de.sciss.jump3r.mp3.Presets
import de.sciss.jump3r.mp3.Quantize
import de.sciss.jump3r.mp3.QuantizePVT
import de.sciss.jump3r.mp3.Reservoir
import de.sciss.jump3r.mp3.Takehiro
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mp3.VbrMode
import de.sciss.jump3r.mp3.Version
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import java.io.RandomAccessFile

/**
 * jump3r（LAME の Java 移植）で MP3 を作る。jump3r の LameEncoder は Android にない javax.sound に依存するため、
 * その中でやっている部品の組み立てをここで直接行う。ID3 タグは書かない。
 */
class Mp3Encoder(sampleRate: Int, val channels: Int, bitrateKbps: Int, quality: Int = 5) {
    private val lame = Lame()
    private val vbr = VBRTag()
    private val gfp: LameGlobalFlags

    init {
        val gaud = GetAudio()
        val ga = GainAnalysis()
        val bs = BitStream()
        val p = Presets()
        val qupvt = QuantizePVT()
        val qu = Quantize()
        val ver = Version()
        val id3 = ID3Tag()
        val rv = Reservoir()
        val tak = Takehiro()
        val parse = Parse()
        @Suppress("UNUSED_VARIABLE") val hist = BRHist()
        val mpg = MPGLib()
        val intf = Interface()
        val common = Common()
        lame.setModules(ga, bs, p, qupvt, qu, vbr, ver, id3, mpg)
        bs.setModules(ga, mpg, ver, vbr)
        id3.setModules(bs, ver)
        p.setModules(lame)
        qu.setModules(bs, rv, qupvt, tak)
        qupvt.setModules(tak, rv, lame.enc.psy)
        rv.setModules(bs)
        tak.setModules(qupvt)
        vbr.setModules(lame, bs, ver)
        gaud.setModules(parse, mpg)
        parse.setModules(ver, id3, p)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)

        gfp = lame.lame_init()
        gfp.num_channels = channels
        gfp.in_samplerate = sampleRate
        gfp.out_samplerate = validRate(sampleRate)
        gfp.mode = if (channels == 1) MPEGMode.MONO else MPEGMode.JOINT_STEREO
        gfp.VBR = VbrMode.vbr_off
        gfp.brate = bitrateKbps
        gfp.quality = quality
        id3.id3tag_init(gfp)
        gfp.write_id3tag_automatic = false
        gfp.findReplayGain = false
        gfp.bWriteVbrTag = true
        val r = lame.lame_init_params(gfp)
        check(r >= 0) { "MP3 エンコーダの初期化に失敗しました ($r)" }
    }

    /** 1回に渡すフレーム数 n に対して必要な出力バッファの大きさ。 */
    fun outBufferSize(n: Int) = (1.25 * n).toInt() + 7200

    /** left/right は 16bit 値を 16bit 左シフトしたもの（mono なら right は left と同じでよい）。 */
    fun encode(left: IntArray, right: IntArray, n: Int, out: ByteArray): Int =
        lame.lame_encode_buffer_int(gfp, left, right, n, out, 0, out.size)

    fun flush(out: ByteArray): Int = lame.lame_encode_flush(gfp, out, 0, out.size)

    /** 先頭の情報フレーム（曲の長さ・エンコーダ遅延。タグではない）を書き込む。 */
    fun writeInfoFrame(raf: RandomAccessFile) {
        vbr.putVbrTag(gfp, raf)
    }

    fun close() {
        lame.lame_close(gfp)
    }

    companion object {
        private val RATES = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
        private val BITRATES = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)

        fun validRate(sr: Int): Int = if (sr in RATES) sr else RATES.filter { it <= sr }.maxOrNull() ?: 8000

        /** bps を MP3 の標準的なビットレート（kbps）に丸める。 */
        fun nearestBitrate(bps: Int): Int {
            if (bps <= 0) return 192
            val k = bps / 1000.0
            return BITRATES.minByOrNull { kotlin.math.abs(it - k) }!!
        }
    }
}
