package com.rin.audioeditor.player

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * イコライザーの設定。音の加工はアプリ自身で行う（EqProcessor）。
 * 端末の Equalizer は機種やほかの音響効果によって効かなかったり、オンにしても戻されたりするので使わない。
 */
object Eq {
    /** 選べる帯域の数 */
    val BAND_CHOICES = listOf(5, 10, 15, 31)
    /** 帯域ごとの上げ下げの幅（dB） */
    const val MAX_DB = 12f
    const val PREAMP_DB = 12f

    class Config(
        val enabled: Boolean,
        val freqs: FloatArray,
        val gains: FloatArray,
        val q: Double,
        val preampDb: Float,
    )

    class Preset(val name: String, private val db10: FloatArray) {
        /** n 帯域に直した値 */
        fun gains(n: Int): FloatArray = resample(freqs(10), db10, freqs(n))
    }

    val presets = listOf(
        Preset("低音を強く", floatArrayOf(6f, 5f, 4f, 2.5f, 1f, 0f, 0f, 0f, 0f, 0f)),
        Preset("低音を弱く", floatArrayOf(-6f, -5f, -4f, -2.5f, -1f, 0f, 0f, 0f, 0f, 0f)),
        Preset("高音を強く", floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1.5f, 3f, 4.5f, 5.5f)),
        Preset("高音を弱く", floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, -1.5f, -3f, -4.5f, -5.5f)),
        Preset("ボーカル", floatArrayOf(-2f, -2f, -1f, 1f, 3f, 3.5f, 3f, 1.5f, 0f, -1f)),
        Preset("ロック", floatArrayOf(4.5f, 3.5f, 2f, -0.5f, -1.5f, -0.5f, 1.5f, 3f, 4f, 4.5f)),
        Preset("ポップ", floatArrayOf(-1f, 0.5f, 2f, 3f, 3f, 1.5f, 0f, -0.5f, -1f, -1f)),
        Preset("ダンス", floatArrayOf(5f, 4.5f, 2.5f, 0f, 0f, -1f, -1f, 0f, 2f, 3f)),
        Preset("ジャズ", floatArrayOf(3f, 2f, 1f, 1.5f, -1f, -1f, 0f, 1f, 2f, 3f)),
        Preset("クラシック", floatArrayOf(3.5f, 2.5f, 1.5f, 1f, -1f, -1f, 0f, 1.5f, 2.5f, 3f)),
        Preset("アコースティック", floatArrayOf(3f, 2.5f, 1.5f, 0.5f, 1f, 1f, 2f, 2.5f, 2f, 1f)),
        Preset("小さな音量向け", floatArrayOf(5f, 4f, 2f, 0f, -1f, -1f, 0f, 1.5f, 3f, 4f)),
    )

    fun freqs(n: Int): FloatArray = when (n) {
        5 -> floatArrayOf(60f, 250f, 1000f, 4000f, 14000f)
        10 -> floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
        15 -> floatArrayOf(25f, 40f, 63f, 100f, 160f, 250f, 400f, 630f, 1000f, 1600f, 2500f, 4000f, 6300f, 10000f, 16000f)
        else -> floatArrayOf(
            20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f, 200f, 250f, 315f, 400f, 500f, 630f,
            800f, 1000f, 1250f, 1600f, 2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f,
        )
    }

    /** 帯域の幅。隣の帯域とほどよく重なるよう、帯域の間隔（オクターブ）から決める。 */
    fun q(n: Int): Double {
        val oct = when (n) { 5 -> 2.0; 10 -> 1.0; 15 -> 2.0 / 3; else -> 1.0 / 3 }
        val p = 2.0.pow(oct)
        return sqrt(p) / (p - 1)
    }

    /** 周波数の対数で直線補間して、別の帯域の並びに直す。 */
    fun resample(from: FloatArray, gains: FloatArray, to: FloatArray): FloatArray = FloatArray(to.size) { i ->
        val f = to[i]
        when {
            f <= from.first() -> gains.first()
            f >= from.last() -> gains.last()
            else -> {
                val k = from.indexOfFirst { it >= f }
                val f0 = from[k - 1]; val f1 = from[k]
                val t = (ln(f / f0) / ln(f1 / f0))
                gains[k - 1] + (gains[k] - gains[k - 1]) * t
            }
        }
    }

    private var sp: SharedPreferences? = null

    /** 再生スレッドからも読む */
    @Volatile var config: Config = Config(false, freqs(10), FloatArray(10), q(10), 0f)
        private set

    /** 画面の更新用。設定を変えるたびに増える。 */
    var version by mutableIntStateOf(0)
        private set
    private val _enabled = MutableStateFlow(false)
    val enabledFlow: StateFlow<Boolean> = _enabled

    /** 選んだプリセットの名前（自分で動かしたら null） */
    var presetName by mutableStateOf<String?>(null)
        private set

    fun init(ctx: Context) {
        val p = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
        sp = p
        var n = p.getInt("eq2Bands", 0)
        var gains: FloatArray? = null
        var enabled = p.getBoolean("eq2Enabled", false)
        if (n in BAND_CHOICES) {
            gains = p.getString("eq2Gains", "")!!.split(',').mapNotNull { it.toFloatOrNull() }.toFloatArray().takeIf { it.size == n }
        } else {
            // 前のバージョン（端末のイコライザー・5帯域・ミリベル）の設定を引き継ぐ
            n = 10
            val old = p.getString("eqLevels", "")!!.split(',').mapNotNull { it.toIntOrNull() }
            if (old.size == 5) {
                n = 5
                gains = FloatArray(5) { (old[it] / 100f).coerceIn(-MAX_DB, MAX_DB) }
            }
            enabled = p.getBoolean("eqEnabled", false)
        }
        presetName = p.getString("eq2Preset", null)
        config = Config(enabled, freqs(n), gains ?: FloatArray(n), q(n), p.getFloat("eq2Preamp", 0f).coerceIn(-PREAMP_DB, PREAMP_DB))
        _enabled.value = enabled
        version++
    }

    val enabled: Boolean get() = config.enabled
    val bands: Int get() = config.gains.size
    fun gain(i: Int): Float = config.gains.getOrElse(i) { 0f }
    val preamp: Float get() = config.preampDb

    private fun set(c: Config, save: Boolean = true) {
        config = c
        _enabled.value = c.enabled
        version++
        if (save) save()
    }

    fun setEnabled(v: Boolean) {
        val c = config
        set(Config(v, c.freqs, c.gains, c.q, c.preampDb))
    }

    /** save = false はスライダーを動かしている途中（指を離したら save() を呼ぶ）。 */
    fun setGain(i: Int, db: Float, save: Boolean = true) {
        val c = config
        if (i !in c.gains.indices) return
        val g = c.gains.copyOf().also { it[i] = db.coerceIn(-MAX_DB, MAX_DB) }
        presetName = null
        set(Config(c.enabled, c.freqs, g, c.q, c.preampDb), save)
    }

    fun setPreamp(db: Float, save: Boolean = true) {
        val c = config
        set(Config(c.enabled, c.freqs, c.gains, c.q, db.coerceIn(-PREAMP_DB, PREAMP_DB)), save)
    }

    /** 帯域の数を変える（今のカーブはなるべく保つ）。 */
    fun setBands(n: Int) {
        val c = config
        if (n == c.gains.size || n !in BAND_CHOICES) return
        val to = freqs(n)
        val g = presets.firstOrNull { it.name == presetName }?.gains(n) ?: resample(c.freqs, c.gains, to)
        set(Config(c.enabled, to, FloatArray(n) { (Math.round(g[it] * 2) / 2f).coerceIn(-MAX_DB, MAX_DB) }, q(n), c.preampDb))
    }

    fun usePreset(p: Preset) {
        val c = config
        presetName = p.name
        set(Config(c.enabled, c.freqs, p.gains(c.freqs.size), c.q, c.preampDb))
    }

    fun flat() {
        val c = config
        presetName = null
        set(Config(c.enabled, c.freqs, FloatArray(c.freqs.size), c.q, 0f))
    }

    fun save() {
        val c = config
        sp?.edit()
            ?.putBoolean("eq2Enabled", c.enabled)
            ?.putInt("eq2Bands", c.gains.size)
            ?.putString("eq2Gains", c.gains.joinToString(",") { String.format(Locale.US, "%.1f", it) })
            ?.putFloat("eq2Preamp", c.preampDb)
            ?.putString("eq2Preset", presetName)
            ?.apply()
    }

    /** ピーキングフィルター（RBJ）の係数 [b0, b1, b2, a1, a2]（a0 で割ったもの）。 */
    fun peaking(freq: Double, gainDb: Double, q: Double, sampleRate: Int): DoubleArray {
        val a = 10.0.pow(gainDb / 40)
        val w0 = 2 * PI * freq / sampleRate
        val alpha = sin(w0) / (2 * q)
        val cw = cos(w0)
        val a0 = 1 + alpha / a
        return doubleArrayOf((1 + alpha * a) / a0, -2 * cw / a0, (1 - alpha * a) / a0, -2 * cw / a0, (1 - alpha / a) / a0)
    }
}

/**
 * イコライザーの処理（再生中の音に直接かける）。設定は Eq.config をそのつど見る。
 * オン・オフや設定の変更でプツッと鳴らないよう、切り替えは少しずつ行う。
 */
@UnstableApi
class EqProcessor : BaseAudioProcessor() {
    private var cfg: Eq.Config? = null
    private var sampleRate = 44100
    private var channels = 2
    /** 帯域ごとの係数（5個ずつ） */
    private var coef = DoubleArray(0)
    /** 帯域 × チャンネルごとの状態（2個ずつ） */
    private var state = DoubleArray(0)
    /** 実際に動かす帯域（0 dB の帯域は飛ばす） */
    private var active = IntArray(0)
    private var mix = 0f
    private var pre = 1f
    private var preTarget = 1f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioFormat.NOT_SET
        // オフでも有効にしておく（途中でオンにしたとき、すぐ効くように）
        return inputAudioFormat
    }

    override fun onFlush() {
        sampleRate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount
        cfg = null
        state.fill(0.0)
        mix = if (Eq.config.enabled) 1f else 0f
        pre = preTarget
    }

    override fun onReset() {
        cfg = null
        coef = DoubleArray(0); state = DoubleArray(0); active = IntArray(0)
        mix = 0f; pre = 1f; preTarget = 1f
    }

    private fun rebuild(c: Eq.Config) {
        val n = c.gains.size
        val old = cfg
        val sameBands = old != null && old.freqs.contentEquals(c.freqs) && state.size == n * channels * 2
        if (!sameBands) {
            coef = DoubleArray(n * 5)
            state = DoubleArray(n * channels * 2)
        }
        val wasActive = active.toSet()
        val list = ArrayList<Int>()
        for (b in 0 until n) {
            val g = c.gains[b]
            if (abs(g) < 0.05f || c.freqs[b] >= sampleRate * 0.45f) continue
            Eq.peaking(c.freqs[b].toDouble(), g.toDouble(), c.q, sampleRate).copyInto(coef, b * 5)
            // 止めていた帯域を動かし始めるときは、古い状態を残さない
            if (b !in wasActive || !sameBands) for (k in 0 until channels * 2) state[(b * channels) * 2 + k] = 0.0
            list += b
        }
        active = list.toIntArray()
        preTarget = 10f.pow(c.preampDb / 20f)
        cfg = c
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes == 0) return
        val c = Eq.config
        if (c !== cfg) rebuild(c)
        val target = if (c.enabled) 1f else 0f
        val out = replaceOutputBuffer(bytes)
        if (target == 0f && mix == 0f) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        val ch = channels
        // 約 30ms でオン・オフを切り替える
        val step = 1f / (sampleRate * 0.03f)
        val preCoef = 1f / (sampleRate * 0.05f)
        val act = active
        val cf = coef
        val st = state
        while (inputBuffer.remaining() >= 2 * ch) {
            if (mix != target) mix = if (target > mix) minOf(target, mix + step) else maxOf(target, mix - step)
            pre += (preTarget - pre) * preCoef
            for (k in 0 until ch) {
                val x = inputBuffer.getShort().toDouble()
                var y = x * pre
                for (b in act) {
                    val o = b * 5
                    val s = (b * ch + k) * 2
                    // 転置直接形 II
                    val r = cf[o] * y + st[s]
                    st[s] = cf[o + 1] * y - cf[o + 3] * r + st[s + 1]
                    st[s + 1] = cf[o + 2] * y - cf[o + 4] * r
                    y = r
                }
                out.putShort(soft(x + (y - x) * mix))
            }
        }
        // 半端なバイトはそのまま
        while (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
        if (mix == 0f) st.fill(0.0)
        out.flip()
    }

    internal companion object {
        /** これを超える大きさだけ柔らかく抑える（上げすぎて音が割れないように） */
        private const val KNEE = 30000.0

        fun soft(v: Double): Short {
            val a = abs(v)
            if (a <= KNEE) return Math.round(v).toInt().toShort()
            val r = 32767.0 - KNEE
            val y = KNEE + r * tanh((a - KNEE) / r)
            return (if (v < 0) -y else y).toInt().toShort()
        }
    }
}

/** スリープタイマー。時間が来たら再生を止める。 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object SleepTimer {
    private val handler = Handler(Looper.getMainLooper())
    /** 止める時刻（elapsedRealtime）。0 = 設定なし。 */
    var endAt by mutableLongStateOf(0L)
        private set

    private val fire = Runnable { check() }

    /**
     * Handler の時計は端末が眠っている間は進まないので、実際の時刻（elapsedRealtime）で確かめる。
     * まだなら残りの時間で置き直す。大きく遅れて動いたときは、止める時刻に再生していなかった
     * （再生中は端末が眠らない）ということなので、止めずに解除だけする（あとで再生し直した曲を止めないように）。
     */
    private fun check() {
        if (endAt == 0L) return
        val late = SystemClock.elapsedRealtime() - endAt
        when {
            late < -500 -> handler.postDelayed(fire, -late)
            late > 60_000 -> endAt = 0L
            else -> { endAt = 0L; PlaybackService.pauseNow() }
        }
    }

    fun set(minutes: Int) {
        handler.removeCallbacks(fire)
        endAt = SystemClock.elapsedRealtime() + minutes * 60_000L
        handler.postDelayed(fire, minutes * 60_000L)
    }

    fun cancel() {
        handler.removeCallbacks(fire)
        endAt = 0L
    }

    fun remainingMs(): Long = if (endAt == 0L) 0 else (endAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)
}
