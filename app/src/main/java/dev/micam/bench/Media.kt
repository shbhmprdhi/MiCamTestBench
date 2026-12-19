package dev.micam.bench

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.*
import android.os.Process
import bridge.Session
import dev.micam.network.Hotspot
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.*

fun tick() = SystemClock.elapsedRealtime()
private const val HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC
private fun decoders() = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter {
    !it.isEncoder && !it.isAlias && it.supportedTypes.contains(HEVC)
}
fun environment(h: Hotspot): JSONObject {
    val codecs = decoders().map {
        val caps = it.getCapabilitiesForType(HEVC)
        obj("codec" to it.name, "hardware" to it.isHardwareAccelerated,
            "low_latency" to caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency),
            "instances" to caps.maxSupportedInstances, "2k" to caps.videoCapabilities?.isSizeSupported(2304,1296))
    }
    return obj("build" to Build.DISPLAY,"device" to Build.MODEL,"api" to Build.VERSION.SDK_INT,
        "version" to BuildConfig.VERSION_NAME,"commit_sha" to BuildConfig.COMMIT_SHA,
        "softap" to JSONArray(h.points.map { obj("interface" to it.name,"gateway" to it.gateway,
            "prefix" to it.prefix,"mask" to it.mask,"broadcast" to it.broadcast) }),
        "decoders" to JSONArray(codecs),"aec" to AcousticEchoCanceler.isAvailable(),
        "noise_suppressor" to NoiseSuppressor.isAvailable())
}
fun resources(c: Context): JSONObject {
    val mem = ActivityManager.MemoryInfo()
    c.getSystemService(ActivityManager::class.java)!!.getMemoryInfo(mem)
    return obj("elapsed_ms" to tick(),"process_cpu_ms" to Process.getElapsedCpuTime(),
        "available_mb" to mem.availMem / 1048576, "pss_kb" to Debug.getPss(),
        "thermal" to c.getSystemService(PowerManager::class.java)!!.currentThermalStatus)
}

class Decode(private val session: Session, private val motion: Boolean, private val surface:android.view.Surface?=null) : Closeable {
    @Volatile private var active = true
    @Volatile private var failure = ""
    @Volatile private var codecName = ""
    @Volatile private var lowLatency = false
    @Volatile private var queued = 0
    @Volatile var rendered = 0
    @Volatile private var dropped = 0
    @Volatile private var images = 0
    @Volatile private var totalUs = 0L
    private var last: IntArray? = null
    private var base: IntArray? = null
    private var issued = 0L
    private var first = 0L
    private var moved = 0L
    @Volatile var hardware=false
    @Volatile private var stage="prepare"
    private val attempts=java.util.concurrent.CopyOnWriteArrayList<String>()
    private val worker = thread(name = "hevc-drain") {
        try { decode() } catch (e: Exception) { if (active) failure = e.stackTraceToString().take(1800) }
    }

    private fun decode() {
        val parameters=mutableMapOf<Int,ByteArray>()
        val deadline=tick()+16000
        var idr:ByteArray?=null
        while(active && tick()<deadline && idr==null) {
            val frame=session.video() ?: continue
            for ((type,nal) in annex(frame)) {
                if(type in 32..34) parameters[type]=nal
                if(type in 19..20 && parameters.size==3) idr=frame
            }
        }
        val keyframe=idr ?: error("Missing HEVC VPS/SPS/PPS or IDR after 16 seconds")
        val csd=parameters.getValue(32)+parameters.getValue(33)+parameters.getValue(34)
        val candidates=decoders().filter { (it.isHardwareAccelerated || it.isSoftwareOnly) &&
            it.getCapabilitiesForType(HEVC).videoCapabilities?.isSizeSupported(2304,1296)==true &&
            !it.name.endsWith(".secure") }.sortedBy {
                when(it.name) {
                    "c2.qti.hevc.decoder.low_latency" -> 0
                    "c2.qti.hevc.decoder" -> 1
                    else -> if(it.isHardwareAccelerated) 2 else 3
                }
            }
        for (info in candidates) {
            val low=info.getCapabilitiesForType(HEVC).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            for (fast in listOf(low,false).distinct()) {
                if(!active) return
                try { pump(info,fast,csd,keyframe); return }
                catch(e:Exception) {
                    val diag=(e as? MediaCodec.CodecException)?.let {
                        "${it.diagnosticInfo} code=${it.errorCode} recoverable=${it.isRecoverable} transient=${it.isTransient}"
                    }.orEmpty()
                    attempts.add("${info.name} low=$fast · $stage $diag ${e.javaClass.simpleName} ${e.message}")
                    if(images>0) throw e
                }
            }
        }
        error("No working 2K decoder · $attempts")
    }

    private fun pump(info:MediaCodecInfo,fast:Boolean,csd:ByteArray,keyframe:ByteArray) {
        lowLatency=fast
        hardware=info.isHardwareAccelerated
        stage="create"
        codecName = info.name
        val format=MediaFormat.createVideoFormat(HEVC,2304,1296).apply {
            if(surface==null) setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setByteBuffer("csd-0",java.nio.ByteBuffer.wrap(csd))
            if(fast) setInteger(MediaFormat.KEY_LOW_LATENCY,1)
        }
        val codec=MediaCodec.createByCodecName(info.name)
        try {
            stage="configure"
            codec.configure(format,surface,null,0)
            stage="start"
            codec.start()
            stage="drain"
            var firstFrame:ByteArray?=keyframe
            val deadline=tick()+4500
            val meta = MediaCodec.BufferInfo()
            while (active) {
                if(images==0 && tick()>deadline) error("No decoded image")
                val frame = firstFrame ?: session.video()
                firstFrame=null
                if (frame != null) {
                    val index = codec.dequeueInputBuffer(8000)
                    if (index >= 0) {
                        codec.getInputBuffer(index)!!.apply { clear(); put(frame) }
                        codec.queueInputBuffer(index,0,frame.size,System.nanoTime()/1000,0)
                        queued++
                    } else dropped++
                }
                while (active) {
                    val i = codec.dequeueOutputBuffer(meta,1000)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (i < 0) break
                    if(meta.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG!=0 || meta.size==0) {
                        codec.releaseOutputBuffer(i,false)
                        continue
                    }
                    totalUs += (System.nanoTime()/1000 - meta.presentationTimeUs).coerceAtLeast(0)
                    rendered++
                    try {
                        if(surface==null) readLuma(codec,i,meta) else images++
                    } finally { codec.releaseOutputBuffer(i,surface!=null) }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun readLuma(codec: MediaCodec,index:Int,meta:MediaCodec.BufferInfo) {
        fun sample(data:java.nio.ByteBuffer,offset:Int,stride:Int,pixel:Int,w:Int,h:Int) {
            require(w>0 && h>0 && offset>=0 && offset+(h-1)*stride+(w-1)*pixel<data.limit())
            if(motion) observe(IntArray(96*54) { i ->
                data.get(offset+(i/96*h/54)*stride+(i%96*w/96)*pixel).toInt() and 255
            })
            images++
        }
        val image=try { codec.getOutputImage(index) } catch (_:UnsupportedOperationException) { null }
        if(image!=null) {
            image.use {
                val y=it.planes.first()
                val crop=it.cropRect
                sample(y.buffer,y.buffer.position()+crop.top*y.rowStride+crop.left*y.pixelStride,
                    y.rowStride,y.pixelStride,crop.width(),crop.height())
            }
        } else {
            val f=codec.getOutputFormat(index)
            val w=f.getInteger(MediaFormat.KEY_WIDTH)
            val h=f.getInteger(MediaFormat.KEY_HEIGHT)
            val stride=f.getInteger(MediaFormat.KEY_STRIDE,w).coerceAtLeast(w)
            val data=codec.getOutputBuffer(index) ?: error("No accessible Y plane")
            sample(data,meta.offset,stride,1,w,h)
        }
    }

    @Synchronized private fun observe(image: IntArray) {
        last?.let { prev ->
            val delta = image.indices.sumOf { abs(image[it]-prev[it]) }.toDouble()/image.size
            if (issued>0 && delta>7.0) {
                if (first==0L) first=tick()
                moved=tick()
            }
        }
        last=image
    }
    @Synchronized fun arm() {
        base=last
        issued=tick()
        first=0
        moved=0
    }
    @Synchronized fun displacement(horizontal: Boolean): JSONObject? {
        val a = base ?: return null
        val b = last ?: return null
        if (first==0L || tick()-moved<350) return null
        fun cost(offset: Int): Long {
            var sum=0L
            val d=offset*(if (horizontal) 1 else 96)
            for (y in 16..37) for (x in 16..79) {
                val i=y*96+x
                sum+=abs(a[i]-b[i+d])
            }
            return sum
        }
        val shift = (-15..15).minBy { cost(it) }
        if (shift==0 || abs(shift)==15 || cost(shift)>cost(0)*0.95) return null
        return obj("start_ms" to first-issued,"stop_ms" to moved-issued,
            "signed_px" to shift*24,"grid_spacing_px" to 24,"method" to "luma SAD, 350 ms settle")
    }
    fun stats() = obj("hardware" to hardware,"output_mode" to if(surface==null) "ByteBuffer" else "SurfaceView","attempts" to JSONArray(attempts.toList()),"hardware_codec" to codecName,"low_latency" to lowLatency,"queued" to queued,
        "output" to rendered,"images" to images,"dropped" to dropped,
        "mean_decode_us" to if(rendered>0) totalUs/rendered else null,"error" to failure)
    override fun close() { active=false; worker.join(1500) }
}

fun alaw(sample: Int): Byte {
    val sign = if (sample >= 0) 0xD5 else 0x55
    val x = (if (sample < 0) -sample-1 else sample).coerceAtMost(32767)
    val exp = (24-Integer.numberOfLeadingZeros(x)).coerceAtLeast(0)
    return (sign xor (exp shl 4) xor ((x shr max(4,exp+3)) and 15)).toByte()
}

// Diagnostic sine at low amplitude. The encoder is prepared before enabling the speaker.
fun tone(codec: String): List<ByteArray> {
    val rate = when (codec) { "PCMA8" -> 8000; "PCMA16" -> 16000; "Opus20" -> 48000; else -> error("Unsupported tone format") }
    val count = rate/50
    fun sample(i: Int) = (3000*sin(2*PI*1000*i/rate)).roundToInt()
    if (codec!="Opus20") return List(75) { ByteArray(count) { alaw(sample(it)) } }
    val encoder=MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    val frames=mutableListOf<ByteArray>()
    try {
        val format=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS,rate,1)
        format.setInteger(MediaFormat.KEY_BIT_RATE,24000)
        encoder.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val info=MediaCodec.BufferInfo()
        var sent=0
        val end=tick()+4000
        while (frames.size<75 && tick()<end) {
            val idx=if (sent<80) encoder.dequeueInputBuffer(5000) else -1
            if (idx>=0) {
                val b=encoder.getInputBuffer(idx)!!.apply { clear(); order(ByteOrder.LITTLE_ENDIAN) }
                repeat(count) { b.putShort(sample(it).toShort()) }
                encoder.queueInputBuffer(idx,0,count*2,20000L*sent++,0)
            }
            val i=encoder.dequeueOutputBuffer(info,5000)
            if (i>=0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0 && info.size>0) {
                    val p=ByteArray(info.size)
                    encoder.getOutputBuffer(i)!!.get(p)
                    frames+=p
                }
                encoder.releaseOutputBuffer(i,false)
            }
        }
        check(frames.size==75) { "Insufficient Opus packets" }
        return frames
    } finally { encoder.release() }
}

fun annex(data:ByteArray):List<Pair<Int,ByteArray>> {
    val starts=mutableListOf<Int>()
    var i=0
    while(i+3<data.size) {
        if(data[i]==0.toByte() && data[i+1]==0.toByte() && data[i+2]==1.toByte()) {
            starts+=i+3
            i+=3
        } else i++
    }
    return starts.mapIndexed { index,start ->
        var end=starts.getOrNull(index+1)?.minus(3) ?: data.size
        while(end>start && data[end-1]==0.toByte()) end--
        ((data[start].toInt() shr 1) and 63) to (byteArrayOf(0,0,0,1)+data.copyOfRange(start,end))
    }
}
