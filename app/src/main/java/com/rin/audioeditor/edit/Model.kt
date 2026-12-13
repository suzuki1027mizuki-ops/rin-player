package com.rin.audioeditor.edit

/**
 * 直線フェード。位置はクリップ先頭からのフレーム数（クリップ外にはみ出してもよい）。
 * フェードイン: a で音量0 → b で音量1。フェードアウト: a で音量1 → b で音量0。
 */
data class Fade(val a: Double, val b: Double) {
    fun shifted(d: Double) = Fade(a + d, b + d)
}

/**
 * タイムライン上のクリップ。元音声の [srcStart, srcEnd) フレームを tlStart から配置する。
 */
data class Clip(
    val id: Long,
    val srcStart: Long,
    val srcEnd: Long,
    val tlStart: Long,
    val fadeIn: Fade? = null,
    val fadeOut: Fade? = null,
    /** クリップ全体の音量（倍率。1 = そのまま）。 */
    val gain: Double = 1.0,
) {
    val length: Long get() = srcEnd - srcStart
    val tlEnd: Long get() = tlStart + length

    /** クリップ先頭からの位置 local での音量（クリップの音量×フェード）。 */
    fun gainAt(local: Double): Double {
        var g = gain
        fadeIn?.let { f ->
            g *= if (local <= f.a) 0.0 else if (local >= f.b) 1.0 else (local - f.a) / (f.b - f.a)
        }
        fadeOut?.let { f ->
            g *= if (local <= f.a) 1.0 else if (local >= f.b) 0.0 else (f.b - local) / (f.b - f.a)
        }
        return g
    }

    /** 区間 [l0, l1) での最大音量（表示・無音判定用）。直線なので両端と境界だけ見れば足りる。 */
    fun maxGainIn(l0: Double, l1: Double): Double {
        if (fadeIn == null && fadeOut == null) return gain
        var m = maxOf(gainAt(l0), gainAt(l1))
        fadeIn?.let { if (it.b in l0..l1) m = maxOf(m, gainAt(it.b)) }
        fadeOut?.let { if (it.a in l0..l1) m = maxOf(m, gainAt(it.a)) }
        return m
    }

    /** 音量（dB）。無音なら -∞。 */
    val gainDb: Double get() = 20 * kotlin.math.log10(gain)

    /** 影響のなくなったフェードを取り除く。 */
    fun normalized(): Clip {
        val len = length.toDouble()
        val fi = fadeIn?.takeIf { it.b > 0.0 && it.b > it.a }
        val fo = fadeOut?.takeIf { it.a < len && it.b > it.a }
        return if (fi == fadeIn && fo == fadeOut) this else copy(fadeIn = fi, fadeOut = fo)
    }

    fun containsTl(pos: Double) = pos > tlStart && pos < tlEnd
}

/** 元音声の情報。 */
data class SourceInfo(
    val id: String,
    val uri: String,
    val displayName: String,
    val mime: String,
    val isVideo: Boolean,
    val sampleRate: Int,
    val channels: Int,
    val frames: Long,
    val bitrate: Int,
    /** 音声の始まりの、動画の時刻（µs）。映像を合わせるときに足す。 */
    val audioStartUs: Long = 0,
) {
    val isMp3: Boolean get() = mime == "audio/mpeg"
    val baseName: String get() = displayName.substringBeforeLast('.', displayName)
}

/**
 * 検出したループ（元音声の座標）。
 * start から period ごとに同じ内容が繰り返され、end まで一致が続く。count は end までに完了した周回数。
 * group が同じものは、外側のループの別の周に現れた同じ繰り返し。
 */
data class LoopInfo(
    val start: Double,
    val period: Double,
    val count: Int,
    val score: Double,
    val end: Double = start + count * period,
    val group: Int = 0,
) {
    /** 途中で終わった周があるか（例: 2.8周なら true）。 */
    fun hasPartial(sampleRate: Int) = end - (start + count * period) > PARTIAL_TOL * sampleRate

    companion object {
        /** これより短いずれは「ちょうど周回の終わり」とみなす（秒）。 */
        const val PARTIAL_TOL = 0.1

        fun fullCount(start: Double, period: Double, end: Double, sampleRate: Int): Int =
            kotlin.math.floor((end - start + PARTIAL_TOL * sampleRate) / period).toInt()
    }
}

data class Project(
    val id: String,
    val name: String,
    val sourceId: String,
    val created: Long,
    val updated: Long,
    val clips: List<Clip>,
    val cursor: Double,
    val samplesPerPx: Double,
)
