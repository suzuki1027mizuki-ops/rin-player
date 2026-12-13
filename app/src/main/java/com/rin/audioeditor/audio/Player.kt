package com.rin.audioeditor.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import com.rin.audioeditor.edit.Clip
import com.rin.audioeditor.edit.EditOps

/** タイムラインを AudioTrack で再生する。 */
class PlaybackEngine(private val pcm: PcmFile) {
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var startFrame = 0L
    @Volatile private var endFrame = 0L

    val isPlaying: Boolean get() = running

    @Volatile private var startedAt = 0L
    private val ts = AudioTimestamp()

    /**
     * 現在「聞こえている」位置（タイムラインのフレーム）。
     * playbackHeadPosition は出力の遅れ（Bluetooth だと 0.2 秒以上）を含まないので、取れるときはタイムスタンプを使う。
     */
    fun position(): Double {
        val t = track ?: return startFrame.toDouble()
        val head = runCatching { t.playbackHeadPosition.toLong() and 0xffffffffL }.getOrDefault(0L)
        val now = System.nanoTime()
        val played = if (runCatching { t.getTimestamp(ts) }.getOrDefault(false) && ts.framePosition > 0) {
            val f = ts.framePosition + (now - ts.nanoTime) * pcm.sampleRate / 1_000_000_000L
            f.coerceIn(0L, head)
        } else if (now - startedAt > 1_000_000_000L) head else 0L
        return minOf(endFrame, startFrame + played).toDouble()
    }

    fun play(from: Long, clips: List<Clip>, onEnd: () -> Unit) {
        stop()
        val end = EditOps.length(clips)
        if (from >= end) return
        startedAt = System.nanoTime()
        startFrame = from
        endFrame = end
        val ch = pcm.channels
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(pcm.sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(pcm.sampleRate)
                    .setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 8192 * ch * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        running = true
        val snapshot = clips.toList()
        thread = Thread {
            val chunk = 2048
            val acc = FloatArray(chunk * ch)
            val out = ShortArray(chunk * ch)
            var pos = from
            var written = 0L
            try {
                t.play()
                while (running && pos < end) {
                    val n = minOf(chunk.toLong(), end - pos).toInt()
                    Renderer.render(pcm, snapshot, pos, n, acc, out)
                    var off = 0
                    while (off < n * ch && running) {
                        val w = t.write(out, off, n * ch - off)
                        if (w < 0) break
                        off += w
                    }
                    pos += n
                    written += n
                }
                // 書き込んだ分を鳴らし切るまで待つ
                while (running && (t.playbackHeadPosition.toLong() and 0xffffffffL) < written) {
                    Thread.sleep(10)
                }
            } catch (_: Throwable) {
            } finally {
                val natural = running
                running = false
                runCatching { t.pause(); t.flush(); t.stop() }
                if (natural) {
                    startFrame = end
                    onEnd()
                }
            }
        }.also { it.start() }
    }

    fun stop() {
        val keep = position()
        running = false
        thread?.join(500)
        thread = null
        track?.let { runCatching { it.release() } }
        track = null
        startFrame = keep.toLong()
    }

    fun release() = stop()
}
