package com.rin.audioeditor.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tanh

/** 音量をそろえる・クロスフェードの設定。画面とサービスの両方から見る。 */
object PlaybackOptions {
    private lateinit var ctx: Context
    private val _normalize = MutableStateFlow(false)
    val normalize: StateFlow<Boolean> = _normalize
    private val _crossfadeSec = MutableStateFlow(0)
    val crossfadeSec: StateFlow<Int> = _crossfadeSec
    /** 一覧から曲を再生したとき、一覧ごとに別のキューを使う（false = 再生中のキューを置き換える） */
    private val _separateQueues = MutableStateFlow(true)
    val separateQueues: StateFlow<Boolean> = _separateQueues

    private fun sp() = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)

    fun init(c: Context) {
        ctx = c.applicationContext
        _normalize.value = sp().getBoolean("normalize", false)
        _crossfadeSec.value = sp().getInt("crossfade", 0)
        _separateQueues.value = sp().getBoolean("separateQueues", true)
    }

    fun setSeparateQueues(v: Boolean) {
        _separateQueues.value = v
        sp().edit().putBoolean("separateQueues", v).apply()
    }

    fun setNormalize(v: Boolean) {
        _normalize.value = v
        sp().edit().putBoolean("normalize", v).apply()
    }

    fun setCrossfade(sec: Int) {
        _crossfadeSec.value = sec.coerceIn(0, 12)
        sp().edit().putInt("crossfade", _crossfadeSec.value).apply()
    }
}

/**
 * 曲ごとの音の大きさ（再生しながら測ったもの）。
 * 一度最後近くまで聞いた曲は、次からは最初からちょうどいい音量で鳴る。
 */
object Loudness {
    /** db = ゲートをかけた平均の大きさ（dBFS）、peak = 最大振幅（0〜1）、sec = 測った長さ */
    class Entry(val db: Float, val peak: Float, val sec: Int)

    private var file: File? = null
    private val map = ConcurrentHashMap<Long, Entry>()
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val saveTask = Runnable { save() }

    fun init(ctx: Context) {
        val f = File(ctx.filesDir, "player/loudness.json")
        file = f
        runCatching {
            if (!f.exists()) return
            val arr = JSONObject(f.readText()).getJSONArray("l")
            for (i in 0 until arr.length()) {
                val a = arr.getJSONArray(i)
                map[a.getLong(0)] = Entry(a.getDouble(1).toFloat(), a.getDouble(2).toFloat(), a.getInt(3))
            }
        }
    }

    fun get(id: Long): Entry? = map[id]

    /** 測り終えた値を入れる。前より長く測れたときだけ置き換える。どのスレッドからでも呼べる。 */
    fun put(id: Long, e: Entry) {
        val old = map[id]
        if (old != null && old.sec >= e.sec) return
        map[id] = e
        main.removeCallbacks(saveTask)
        main.postDelayed(saveTask, 15_000)
    }

    fun clear() {
        map.clear()
        save()
    }

    private fun save() {
        val f = file ?: return
        val snap = HashMap(map)
        io.execute {
            val arr = JSONArray()
            snap.forEach { (id, e) -> arr.put(JSONArray().put(id).put(e.db.toDouble()).put(e.peak.toDouble()).put(e.sec)) }
            atomicWrite(f, JSONObject().put("l", arr).toString())
        }
    }
}

/**
 * 再生中の音の大きさを測り、曲どうしの音量差をそろえる。
 * 測るのは 0.1 秒ごとの平均の大きさで、ほぼ無音の部分は数えない。
 * 一度測った曲は保存した値を使い、初めての曲は聞きながら少しずつ合わせる。
 * 上げすぎて割れないよう、大きな音は柔らかく抑える。
 */
@UnstableApi
class Normalizer : BaseAudioProcessor() {
    /** 今流れている曲の ID（メインスレッドから書く）。 */
    @Volatile var songId = -1L
    @Volatile var enabled = false

    private var curSong = Long.MIN_VALUE
    private var lastEnabled = false
    private var gain = 1f
    private var targetGain = 1f
    private var adaptive = false

    // 測定
    private var skipSamples = 0L
    private var blockSum = 0.0
    private var blockN = 0
    private var blockSize = 4410
    private var keptSum = 0.0
    private var keptN = 0
    private var peak = 0

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioFormat.NOT_SET
        blockSize = (inputAudioFormat.sampleRate * inputAudioFormat.channelCount / 10).coerceAtLeast(1)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining()
        if (n == 0) return
        val out = replaceOutputBuffer(n)
        val sid = songId
        val on = enabled
        if (sid != curSong) changeSong(sid, on)
        else if (on != lastEnabled) { lastEnabled = on; retarget() }

        if (!on && abs(gain - 1f) < 0.001f) {
            gain = 1f
            out.put(inputBuffer)
            out.flip()
            return
        }
        val fmt = inputAudioFormat
        // 保存済みの値なら 0.3 秒、聞きながら合わせるときは 4 秒くらいかけて変える
        val coef = 1f / (fmt.sampleRate * fmt.channelCount * if (adaptive) 4f else 0.3f)
        while (inputBuffer.remaining() >= 2) {
            val s = inputBuffer.getShort().toInt()
            if (on) measure(s)
            gain += (targetGain - gain) * coef
            out.putShort(limit(s * gain))
        }
        out.flip()
    }

    private fun measure(s: Int) {
        if (skipSamples > 0) { skipSamples--; return }
        blockSum += (s * s).toDouble()
        val a = abs(s)
        if (a > peak) peak = a
        if (++blockN >= blockSize) {
            val e = blockSum / (blockN * 32768.0 * 32768.0)
            blockSum = 0.0
            blockN = 0
            if (e > 1e-5) { // -50 dB より大きい部分だけ数える
                keptSum += e
                keptN++
                if (adaptive && keptN >= 30 && keptN % 10 == 0) targetGain = gainFor(currentDb(), peak / 32768f)
            }
        }
    }

    private fun currentDb(): Float = (10 * log10(keptSum / keptN)).toFloat()

    private fun changeSong(sid: Long, on: Boolean) {
        // 前の曲の測定結果を残す（20 秒以上測れたとき）
        if (curSong >= 0 && keptN >= 200) Loudness.put(curSong, Loudness.Entry(currentDb(), peak / 32768f, keptN / 10))
        curSong = sid
        lastEnabled = on
        keptSum = 0.0; keptN = 0; peak = 0; blockSum = 0.0; blockN = 0
        // 曲の変わり目は前の曲の残りが混ざるので、最初の 1.5 秒は測らない
        skipSamples = (inputAudioFormat.sampleRate * inputAudioFormat.channelCount * 1.5).toLong()
        retarget()
    }

    private fun retarget() {
        val e = if (curSong >= 0) Loudness.get(curSong) else null
        adaptive = lastEnabled && e == null
        targetGain = when {
            !lastEnabled -> 1f
            e != null -> gainFor(e.db, e.peak)
            else -> 1f
        }
    }

    override fun onFlush() {
        // シークしたときは音量をすぐ合わせる
        gain = targetGain
    }

    override fun onReset() {
        curSong = Long.MIN_VALUE
        gain = 1f
        targetGain = 1f
    }

    companion object {
        private const val TARGET_DB = -14f

        fun gainFor(db: Float, peak: Float): Float {
            var g = (TARGET_DB - db).coerceIn(-12f, 8f)
            if (peak > 0f) g = min(g, -20 * log10(peak) + 3f) // 割れそうなほどは上げない
            return 10f.pow(g / 20f)
        }

        private const val KNEE = 29000f

        /** 29000 を超える部分を柔らかく抑えて 16bit に戻す。 */
        fun limit(v: Float): Short {
            val a = abs(v)
            if (a <= KNEE) return v.toInt().toShort()
            val r = 32767f - KNEE
            val y = KNEE + r * tanh((a - KNEE) / r)
            return (if (v < 0) -y else y).toInt().toShort()
        }
    }
}
