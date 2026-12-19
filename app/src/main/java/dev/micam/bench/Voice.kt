package dev.micam.bench

import android.annotation.SuppressLint
import android.media.*
import bridge.Session
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

// Capture is initiated by a visible activity and stops on leaving that activity.
class Voice(private val s: Session) : AutoCloseable {
    @Volatile var listening=false
    @Volatile var recording=false
    @Volatile var played=0
    @Volatile var sent=0
    @Volatile var error=""
    @Volatile private var closed=false
    private var player: Thread?=null
    private var speaker: Thread?=null
    @Synchronized fun listen() {
        if (closed || player?.isAlive==true) return
        listening=true
        player=thread {
            var decoder:MediaCodec?=null
            var track:AudioTrack?=null
            try {
                val f=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS,48000,1)
                val header=ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                header.put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(16000).putShort(0).put(0).flip()
                f.setByteBuffer("csd-0",header)
                f.setByteBuffer("csd-1",ByteBuffer.allocate(8))
                f.setByteBuffer("csd-2",ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0,80000000L))
                val codec=MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                decoder=codec
                codec.configure(f,null,null,0)
                codec.start()
                val out=AudioTrack.Builder().setAudioFormat(AudioFormat.Builder().setSampleRate(48000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(19200,AudioTrack.getMinBufferSize(48000,4,2))).build()
                track=out
                out.play()
                s.listen(true)
                val info=MediaCodec.BufferInfo()
                while(listening && !closed) {
                    val p=s.audioPacket() ?: continue
                    check(ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN).int==1032) { "Listening requires Opus" }
                    val i=codec.dequeueInputBuffer(12000)
                    if(i>=0) {
                        codec.getInputBuffer(i)!!.apply { clear(); put(p,4,p.size-4) }
                        codec.queueInputBuffer(i,0,p.size-4,System.nanoTime()/1000,0)
                    }
                    val j=codec.dequeueOutputBuffer(info,15000)
                    if(j>=0) {
                        if(out.write(codec.getOutputBuffer(j)!!,info.size,AudioTrack.WRITE_BLOCKING)>0) played++
                        codec.releaseOutputBuffer(j,false)
                    }
                }
            } catch(e:Exception) { error=e.message ?: "Playback failed" }
            finally { listening=false; s.listen(false); track?.release(); decoder?.release() }
        }
    }
    @SuppressLint("MissingPermission")
    @Synchronized fun talk() {
        if(closed || speaker?.isAlive==true) return
        recording=true
        speaker=thread {
            var mic:AudioRecord?=null
            try {
                val input=AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,8000,AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,maxOf(6400,AudioRecord.getMinBufferSize(8000,16,2)))
                mic=input
                check((s.request(0x106).optJSONObject("reply")?.optInt("ret",0) ?: 0) == 0)
                if(!recording || closed) return@thread
                input.startRecording()
                val end=tick()+5000
                val pcm=ShortArray(160)
                while(recording && !closed && tick()<end) {
                    val got=input.read(pcm,0,160)
                    check(got==160) { "Microphone read $got" }
                    if(recording && !closed) {
                        s.sendAudio(1027,ByteArray(160) { alaw(pcm[it].toInt()) })
                        sent++
                    }
                }
            } catch(e:Exception) { error=e.message ?: "Microphone failed" }
            finally {
                mic?.release()
                runCatching { s.request(0x108,"",0) }.onFailure { error="Speaker stop unconfirmed" }
                recording=false
            }
        }
    }
    fun stop() { recording=false; listening=false }
    override fun close() { closed=true; stop(); player?.join(1200); speaker?.join(8000) }
}
