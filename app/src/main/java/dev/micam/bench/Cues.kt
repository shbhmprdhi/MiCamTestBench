package dev.micam.bench

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

/** Short platform UI sounds routed through the phone's media volume. */
object Cues {
    private val handler=Handler(Looper.getMainLooper())
    private var player:ToneGenerator?=null
    fun start()=play(ToneGenerator.TONE_PROP_BEEP)
    fun action()=play(ToneGenerator.TONE_PROP_BEEP2)
    fun finish()=play(ToneGenerator.TONE_PROP_ACK)
    private fun play(tone:Int) {
        handler.post {
            runCatching {
                player?.release()
                player=null
                val audio=ToneGenerator(AudioManager.STREAM_MUSIC,65)
                player=audio
                handler.postDelayed({
                    if(player===audio) {
                        player=null
                        audio.release()
                    }
                },900)
                check(audio.startTone(tone,550))
            }.onFailure { Live.line("Phone audio cue unavailable · ${it.javaClass.simpleName}") }
        }
    }
}
