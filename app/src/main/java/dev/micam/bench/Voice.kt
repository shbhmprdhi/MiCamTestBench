package dev.micam.bench

import android.annotation.SuppressLint
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.AudioEffect
import android.os.SystemClock
import java.util.concurrent.locks.LockSupport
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
    @Volatile var useAec=true
    @Volatile var useNs=true
    @Volatile var wide=false
    @Volatile var loopback=false
    val trials=java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
    @Volatile var muted=false
    @Volatile var aec=false
    @Volatile var ns=false
    @Volatile var livePackets=0
    @Volatile var pttPackets=0
    @Volatile var activeNs=0L
    @Volatile var peak=0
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
                        if(!muted && out.write(codec.getOutputBuffer(j)!!,info.size,AudioTrack.WRITE_BLOCKING)>0) played++
                        codec.releaseOutputBuffer(j,false)
                    }
                }
            } catch(e:Exception) { error=e.message ?: "Playback failed" }
            finally { listening=false; s.listen(false); track?.release(); decoder?.release() }
        }
    }
    @SuppressLint("MissingPermission")
    @Synchronized fun talk(ptt:Boolean,local:Boolean=false) {
        if(closed || speaker?.isAlive==true) return
        val rate=if(wide) 16000 else 8000
        val baseline=sent
        loopback=local
        muted=ptt || local
        recording=true
        error=""
        speaker=thread {
            var mic:AudioRecord?=null
            val effects=mutableListOf<AudioEffect>()
            var started=0L
            var requested=false
            try {
                val channel=AudioFormat.CHANNEL_IN_MONO
                val encoding=AudioFormat.ENCODING_PCM_16BIT
                val input=AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,rate,channel,
                    encoding,maxOf(3200,AudioRecord.getMinBufferSize(rate,channel,encoding)))
                mic=input
                check(input.state==AudioRecord.STATE_INITIALIZED && input.sampleRate==rate &&
                    input.channelCount==1 && input.audioFormat==encoding) { "Requested mono PCM unavailable" }
                fun attach(create:()->AudioEffect?):Boolean = runCatching {
                    val effect=create() ?: return@runCatching false
                    effects.add(effect)
                    effect.enabled=true
                    effect.enabled
                }.getOrDefault(false)
                aec=useAec && attach { AcousticEchoCanceler.create(input.audioSessionId) }
                ns=useNs && attach { NoiseSuppressor.create(input.audioSessionId) }
                if(!recording || closed) return@thread
                if(local) {
                    val sample=ShortArray(rate*3)
                    input.startRecording()
                    var pos=0
                    while(pos<sample.size && recording && !closed) {
                        val len=input.read(sample,pos,minOf(rate/50,sample.size-pos))
                        check(len>0)
                        pos+=len
                    }
                    input.stop()
                    if(recording && !closed) {
                        val track=AudioTrack.Builder().setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(encoding).build())
                            .setBufferSizeInBytes(maxOf(rate,AudioTrack.getMinBufferSize(rate,4,encoding))).build()
                        try {
                            track.play()
                            var offset=0
                            while(recording && !closed && offset<pos) {
                                val n=track.write(sample,offset,minOf(rate/50,pos-offset))
                                check(n>0)
                                offset+=n
                            }
                            val until=tick()+900
                            while(recording && !closed && track.playbackHeadPosition<pos && tick()<until) Thread.sleep(10)
                        } finally { track.release() }
                    }
                    sample.fill(0)
                    return@thread
                }
                requested=true
                check((s.request(0x106).optJSONObject("reply")?.optInt("ret",0) ?: 0)==0)
                if(!recording || closed) return@thread
                input.startRecording()
                started=SystemClock.elapsedRealtimeNanos()
                var next=started+20_000_000L
                val pcm=ShortArray(rate/50)
                while(recording && !closed) {
                    var offset=0
                    while(offset<pcm.size && recording) {
                        val count=input.read(pcm,offset,pcm.size-offset)
                        check(count>0) { "Microphone read $count" }
                        offset+=count
                    }
                    while(recording && SystemClock.elapsedRealtimeNanos()<next)
                        LockSupport.parkNanos(next-SystemClock.elapsedRealtimeNanos())
                    if(!recording || closed) break
                    val frame=ByteArray(pcm.size) {
                        val value=pcm[it].toInt()
                        peak=maxOf(peak,kotlin.math.abs(value))
                        alaw(value)
                    }
                    val now=SystemClock.elapsedRealtimeNanos()
                    s.sendAudio(1027,frame)
                    next=maxOf(next+20_000_000L,now+19_000_000L)
                    sent++
                    if(ptt) pttPackets++ else livePackets++
                }
            } catch(e:Exception) { error=e.message ?: "Microphone failed" }
            finally {
                if(started!=0L) activeNs+=SystemClock.elapsedRealtimeNanos()-started
                effects.forEach { runCatching { it.release() } }
                mic?.release()
                if(requested) runCatching { s.request(0x108,"",0) }.onFailure { error="Speaker stop unconfirmed" }
                trials.add(obj("local_loopback" to local,"rate" to rate,"frame_bytes" to rate/50,
                    "aec" to aec,"noise_suppression" to ns,"ptt" to ptt,"sent" to sent-baseline,"error" to error))
                loopback=false
                recording=false
                muted=false
            }
        }
    }
    fun stop() { recording=false; listening=false }
    override fun close() { closed=true; stop(); player?.join(1200); speaker?.join(10000) }
}

fun Runner.voiceCheck(n:Int)=withStream(n) { session ->
    frames(session,quality(n))
    ask("Voice call · Camera $n\nUse headphones for two-way audio. Hold-to-talk mutes the phone speaker while you speak. Audio is never saved.",listOf("Open call"))
    val voice=Voice(session)
    Live.voice=voice
    try {
        ask("Camera $n · Voice call",listOf("End call"))
    } finally {
        Live.voice=null
        voice.close()
    }
    val data=obj("sent" to voice.sent,"played" to voice.played,"codec" to "PCMA","trials" to org.json.JSONArray(voice.trials.toList()),
        "packets_per_second" to if(voice.activeNs>0) voice.sent*1e9/voice.activeNs else 0,
        "aec" to voice.aec,"ns" to voice.ns,"pcm_peak" to voice.peak,"ptt_frames" to voice.pttPackets,
        "live_frames" to voice.livePackets,"error" to voice.error)
    trace(data)
    val verdict=ask("Camera $n · Could you hear speech clearly on both ends?",listOf("Both clear","Noise or echo","One-way or silent"))
    data.put("verdict",verdict)
    if(verdict!="Both clear" || voice.sent<10 || voice.played==0 || voice.peak==0 || voice.error.isNotBlank())
        data.flag(APP,"Voice not verified on both ends","Check microphone access, try headphones and compare hold-to-talk.")
    data
}
