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

class Decode(private val session: Session, private val motion: Boolean) : Closeable {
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
    private val worker = thread(name = "hevc-drain") {
        try { decode() } catch (e: Exception) { if (active) failure = e.stackTraceToString().take(1800) }
    }

    private fun decode() {
        val info = decoders().filter { it.isHardwareAccelerated &&
            it.getCapabilitiesForType(HEVC).videoCapabilities?.isSizeSupported(2304,1296) == true }
            .maxByOrNull { it.getCapabilitiesForType(HEVC).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) }
            ?: error("No 2K hardware HEVC decoder")
        lowLatency = info.getCapabilitiesForType(HEVC).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        codecName = info.name
        val format = MediaFormat.createVideoFormat(HEVC,2304,1296).apply {
            if (lowLatency) setInteger(MediaFormat.KEY_LOW_LATENCY,1)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,2*1024*1024)
        }
        val reader = ImageReader.newInstance(2304,1296,ImageFormat.YUV_420_888,4)
        val codec = MediaCodec.createByCodecName(info.name)
        try {
            codec.configure(format,reader.surface,null,0)
            codec.start()
            val meta = MediaCodec.BufferInfo()
            while (active) {
                val frame = session.video()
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
                    totalUs += (System.nanoTime()/1000 - meta.presentationTimeUs).coerceAtLeast(0)
                    rendered++
                    codec.releaseOutputBuffer(i,true)
                    drain(reader)
                }
                drain(reader)
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            reader.close()
        }
    }

    private fun drain(reader: ImageReader) {
        reader.acquireLatestImage()?.use { image ->
            images++
            if (!motion) return
            val y = image.planes[0]
            val data = y.buffer
            val grid = IntArray(96*54) { i ->
                data.get((i/96*image.height/54)*y.rowStride + (i%96*image.width/96)*y.pixelStride).toInt() and 255
            }
            observe(grid)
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
    fun stats() = obj("hardware_codec" to codecName,"low_latency" to lowLatency,"queued" to queued,
        "output" to rendered,"images" to images,"dropped" to dropped,
        "mean_decode_us" to if(rendered>0) totalUs/rendered else null,"error" to failure)
    override fun close() { active=false; worker.join(1500) }
}

private fun alaw(sample: Int): Byte {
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
