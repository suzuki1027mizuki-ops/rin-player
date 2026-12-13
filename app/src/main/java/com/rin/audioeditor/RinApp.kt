package com.rin.audioeditor

import android.app.Application
import com.rin.audioeditor.player.Eq
import com.rin.audioeditor.player.Library
import com.rin.audioeditor.player.Loudness
import com.rin.audioeditor.player.Lyrics
import com.rin.audioeditor.player.PlaybackOptions
import com.rin.audioeditor.player.LoopPlay
import com.rin.audioeditor.player.Playlists
import com.rin.audioeditor.player.Queues
import com.rin.audioeditor.player.Stats

class RinApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Queues.init(this)
        Playlists.init(this)
        Library.init(this)
        LoopPlay.init(this)
        Stats.init(this)
        Loudness.init(this)
        Lyrics.init(this)
        PlaybackOptions.init(this)
        Eq.init(this)
    }
}
