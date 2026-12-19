package dev.micam.bench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import bridge.ClipSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date

data class RdtClip(val file: File,val start: Long,val sha256: String)

// Private, bounded to the current run. No images or recordings enter the report.
class RdtReviewState(cache:File) {
    init {
        // Recover only our own abandoned temporary files after process death.
        cache.listFiles()?.filter { it.name.startsWith("rdt-check-") || it.name.startsWith("rdt-frame-") }
            ?.forEach { it.delete() }
    }
    val downloads=IntArray(3)
    val thumbnailRequests=IntArray(3)
    val clipHits=IntArray(3)
    val imageHits=IntArray(3)
    val samples=mutableMapOf<Int,List<Long>>()
    val clips=mutableMapOf<Int,RdtClip>()
    val images=mutableMapOf<Int,Pair<Long,Bitmap>>()
    fun close() {
        clips.values.forEach { it.file.delete() }
        clips.clear()
        images.clear()
        samples.clear()
    }
}

fun JSONObject.sampleTimes():List<Long> {
    val a=optJSONArray("sample_start_ts") ?: return emptyList()
    val times=(0 until a.length()).map { a.optLong(it) }
    return times.takeIf { it.size==2 && it[0]>0 && it[1]-it[0]>=60 } ?: emptyList()
}

private fun Runner.samples(n:Int):List<Long> {
    rdtReview.samples[n]?.let { return it }
    online()
    val index=withStream(n) { JSONObject(it.probeRDT(6,"")) }
    check(index.optInt("status",-1)==0) { "RDT 6 returned an error" }
    val times=index.sampleTimes()
    check(times.size==2 && times[1]-times[0]>=60) { "Two distinct historical index entries are unavailable" }
    trace(obj("index_bytes" to index.optInt("bytes"),"candidate_starts" to JSONArray(times)))
    rdtReview.samples[n]=times
    return times
}

private fun labelTime(stamp:Long)=DateFormat.getDateTimeInstance(DateFormat.MEDIUM,DateFormat.MEDIUM).format(Date(stamp*1000))

fun Runner.clipTrial(n:Int):JSONObject {
    camera(n)
    val start=samples(n).last()
    ask("Camera $n · Download one historical recording (${labelTime(start)}) for playback and the local frame benchmark? The private temporary file is deleted when this run ends.",listOf("Download and review"))
    online()
    rdtReview.clips.remove(n)?.file?.delete()
    check(c.cacheDir.usableSpace >= 80L*1024*1024) { "At least 80 MiB free space is required for the temporary clip" }
    val file=File.createTempFile("rdt-check-", ".mp4",c.cacheDir)
    var retained=false
    try {
        val session=open(n,"tcp")
        val data=try {
            file.outputStream().buffered().use { out ->
                rdtReview.downloads[n]++
                JSONObject(session.downloadClip(start,ClipSink { bytes ->
                    if(Live.stop || "T16" in Live.skippedTests) false
                    else runCatching { out.write(bytes);true }.getOrDefault(false)
                }))
            }
        } finally { session.close() }
        ensure()
        val sha=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf=ByteArray(65536)
            while(true) {
                val size=input.read(buf)
                if(size<0) break
                sha.update(buf,0,size)
            }
        }
        val digest=sha.digest().joinToString("") { "%02x".format(it) }
        check(file.length()==data.getLong("bytes") && data.getString("sha256")==digest) { "Recording integrity mismatch" }
        rdtReview.clips[n]=RdtClip(file,start,digest)
        retained=true
        data.put("start_ts",start).put("length_and_hash_verified",true)
        trace(data)
        val extractor=android.media.MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val formats=(0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            val types=formats.map { it.getString(android.media.MediaFormat.KEY_MIME).orEmpty() }
            data.put("tracks",JSONArray(types))
            val video=types.indexOfFirst { it.startsWith("video/") }
            check(video>=0) { "No video track" }
            extractor.selectTrack(video)
            val duration=formats[video].getLong(android.media.MediaFormat.KEY_DURATION,0L)
            data.put("duration_us",duration)
            extractor.seekTo(if(duration>0) duration/2 else 15000000,android.media.MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            data.put("seek_us",extractor.sampleTime)
        } finally { extractor.release() }
        Live.clip=file
        val answer=try { ask("Play the downloaded clip above and test the seek bar.",listOf("Plays and seeks","Playback failed")) }
            finally { Live.clip=null }
        data.put("playback",answer)
        if(answer!="Plays and seeks" || data.optLong("seek_us")<=0)
            data.flag(APP,"Playback or seek incomplete","Review recording container and track support.")
        return data
    } finally {
        Live.clip=null
        if(!retained) file.delete()
    }
}

fun hasJpegBoundaries(bytes:ByteArray):Boolean =
    bytes.size in 4..(2*1024*1024) &&
        (bytes[0].toInt() and 255)==0xff && (bytes[1].toInt() and 255)==0xd8 &&
        (bytes[bytes.size-2].toInt() and 255)==0xff && (bytes.last().toInt() and 255)==0xd9

private fun jpegImage(bytes:ByteArray):Bitmap {
    require(hasJpegBoundaries(bytes)) { "Invalid JPEG boundaries" }
    val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
    BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
    require(bounds.outWidth==640 && bounds.outHeight==360 && bounds.outMimeType=="image/jpeg") { "Expected a 640 × 360 JPEG" }
    return BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: error("JPEG decode failed")
}

fun Runner.thumbnailHistory(n:Int):JSONObject {
    camera(n)
    val times=samples(n)
    val results=JSONArray()
    var verified=0
    var older:IntArray?=null
    var firstHash=""
    var suspect=false
    val timings=mutableListOf<Long>()
    for((position,start) in times.withIndex()) {
        ensure()
        val result=obj("start_ts" to start,"sample" to if(position==0) "older" else "recent")
        try {
            val buffer=ByteArrayOutputStream()
            val session=open(n,"tcp")
            val stats=try {
                rdtReview.thumbnailRequests[n]++
                JSONObject(session.thumbnail(start,ClipSink { bytes ->
                    if(Live.stop || "T16" in Live.skippedTests || buffer.size()+bytes.size>2*1024*1024) false
                    else { buffer.write(bytes);true }
                }))
            } finally { session.close() }
            ensure()
            val bytes=buffer.toByteArray()
            result.put("bytes",bytes.size).put("total_ms",stats.getLong("total_us")/1000.0)
                .put("first_chunk_ms",stats.getLong("first_chunk_us")/1000.0)
            timings+=stats.getLong("total_us")
            val hash=stats.getString("sha256")
            result.put("sha256",hash)
            val image=jpegImage(bytes)
            if(position==0) {
                older=image.scene()
                firstHash=hash
            } else older?.let {
                val distance=sceneDistance(it,image.scene())
                suspect=hash==firstHash || distance<=1.0
                result.put("same_bytes",hash==firstHash).put("luma_mae",distance)
                    .put("possible_duplicate",suspect)
            }
            result.put("width",image.width).put("height",image.height).put("jpeg_valid",true)
            if(position==1) rdtReview.images[n]=start to image
            Live.thumbnailStamp=start
            Live.thumbnail=image
            val reference=rdtReview.clips[n]?.takeIf { it.start==start && it.file.isFile }
            Live.clip=reference?.file
            val warning=if(suspect) "Images look identical. Check for a static scene or stale frame. " else ""
            val guidance=if(reference!=null) "Play the matching local clip below."
                else "Compare with the recording at this time in Xiaomi Home. Close Xiaomi Home before continuing."
            val rating=try {
                ask("Camera $n · ${labelTime(start)} · start_ts $start. $warning$guidance",
                    listOf("Matches historical clip","Stale or live frame","Corrupted","Cannot verify"))
            } finally { Live.thumbnail=null;Live.thumbnailStamp=0;Live.clip=null }
            result.put("visual",rating)
            if(rating=="Matches historical clip") verified++
        } catch(e:Paused) { throw e } catch(e:Skipped) { throw e }
        catch(e:Exception) { result.put("error",Redact.text(e.message ?: e.javaClass.simpleName)) }
        results.put(result)
        trace(result)
    }
    val out=obj("samples" to results,"matched" to verified)
    out.put("thumbnail_requests",rdtReview.thumbnailRequests[n])
    if(timings.isNotEmpty()) out.put("transfer_latency",latency(timings.map { (it+500)/1000 }))
    if(suspect) out.flag(APP,"Possible duplicate across timestamps. Static scenes can also match.",
        "Repeat after a visible change in the scene.")
    if(verified!=2) out.flag(APP,"Historical identity was not confirmed for both thumbnails.",
        "Compare each timestamp against the corresponding recording before relying on RDT 5.")
    return out
}

fun Runner.frameFallback(n:Int):JSONObject {
    val clip=rdtReview.clips[n] ?: return obj().flag(SKIP,"No local RDT 1 source retained in this run",
        "Resume the safe RDT checks and allow the single RDT 1 download.")
    check(clip.file.isFile && clip.file.length()>0) { "Local recording is missing" }
    rdtReview.clipHits[n]++
    val before=rdtReview.downloads[n]
    val extracts=mutableListOf<Long>()
    val compressions=mutableListOf<Long>()
    val cpu=android.os.Process.getElapsedCpuTime()
    val heap=android.os.Debug.getNativeHeapAllocatedSize()
    val cache=File.createTempFile("rdt-frame-", ".jpg",c.cacheDir)
    try {
        repeat(5) {
            ensure()
            val started=tick()
            val image=MediaMetadataRetriever().use { reader ->
                reader.setDataSource(clip.file.absolutePath)
                reader.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,640,360)
                    ?: error("No sync frame could be decoded")
            }
            extracts+=tick()-started
            val compressStart=tick()
            try {
                cache.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG,85,it)) { "JPEG compression failed" } }
            } finally { image.recycle() }
            compressions+=tick()-compressStart
        }
        val cpuMs=android.os.Process.getElapsedCpuTime()-cpu
        val heapDelta=android.os.Debug.getNativeHeapAllocatedSize()-heap
        val preview=BitmapFactory.decodeFile(cache.absolutePath) ?: error("Cached JPEG decode failed")
        val out=obj("start_ts" to clip.start,"source_sha256" to clip.sha256,"extract_ms" to extracts.first(),
            "compress_ms" to compressions.first(),"cached_file_bytes" to cache.length(),
            "width" to preview.width,"height" to preview.height,"format" to "JPEG","sync_frame" to true,
            "extraction" to latency(extracts),"compression" to latency(compressions),
            "total_latency" to latency(extracts.zip(compressions) { a,b -> a+b }),
            "process_cpu_ms" to cpuMs,"native_heap_delta_bytes" to heapDelta,
            "clip_requests" to rdtReview.downloads[n],"clip_cache_hits" to rdtReview.clipHits[n],
            "additional_camera_downloads" to (rdtReview.downloads[n]-before))
        val cameraImage=rdtReview.images[n]?.takeIf { it.first==clip.start }?.second
        val distance=cameraImage?.let {
            rdtReview.imageHits[n]++
            sceneDistance(it.scene(),preview.scene())
        }
        val mismatch=distance!=null && distance>25.0
        out.put("similarity_audit_v1",obj("luma_mae" to distance,"possible_mismatch" to mismatch,
            "image_cache_hits" to rdtReview.imageHits[n]))
        trace(out)
        val hint=if(mismatch) "Large visual difference detected." else "Nearby frames can differ."
        Live.thumbnailStamp=clip.start
        Live.thumbnail=cameraImage
        Live.fallbackThumbnail=preview
        try {
            val rating=ask("Camera $n · ${labelTime(clip.start)} · start_ts ${clip.start}. Compare the RDT 5 image with the local sync frame. $hint",
                listOf("Similar scene","Different scene","Cannot compare"))
            out.put("comparison",rating)
            if(mismatch || cameraImage==null || rating!="Similar scene") out.flag(APP,"Thumbnail comparison is unconfirmed",
                "Review the RDT 5 timestamp and local recording. The closest sync frame can differ.")
        } finally { Live.thumbnail=null;Live.fallbackThumbnail=null;Live.thumbnailStamp=0 }
        if(preview.width!=640 || preview.height!=360)
            out.flag(OS,"Decoder returned ${preview.width} × ${preview.height}",
                "Inspect the source aspect ratio and device decoder behavior.")
        return out
    } finally { cache.delete() }
}
