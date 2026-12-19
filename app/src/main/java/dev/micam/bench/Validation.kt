package dev.micam.bench

import android.media.MediaExtractor
import android.media.MediaFormat
import bridge.ClipSink
import bridge.Session
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs

fun verifiedBoot(before:Long,after:Long,elapsed:Long)=after>=0 && after<before && after<=elapsed+5

// Only retry startup, never repeat motor, speaker or property commands.
fun Runner.startReliable(n:Int,q:Long,decode:Boolean,ticket:JSONObject?=null):Session {
    var cause:Exception?=null
    for((index,transport) in listOf("tcp","udp","tcp").withIndex()) {
        ensure()
        var s:Session?=null
        try {
            s=open(n,transport,ticket,ignoreWait=ticket!=null)
            frames(s,q,decode)
            trace(obj("attempt" to index+1,"camera" to n,"transport" to transport,"started" to true))
            return s
        } catch(e:Exception) {
            s?.close()
            if(e is Paused || e is Skipped) throw e
            trace(problem(e).put("attempt",index+1).put("transport",transport))
            cause=e
            route.remove(camera(n).did)
            if(index<2) pause(900L*(index+1))
        }
    }
    throw checkNotNull(cause)
}

fun Runner.preview(count:Int):JSONObject {
    val sessions=mutableListOf<Session>()
    val decoders=mutableListOf<Decode>()
    Live.previewCount=count
    try {
        val deadline=tick()+30000
        while((1..count).any { Live.surfaces[it]?.isValid!=true }) {
            check(tick()<deadline) { "Open the test screen for preview" }
            pause(150)
        }
        for(n in 1..count) {
            val s=startReliable(n,quality(n),true)
            sessions+=s
            decoders+=Decode(s,false,checkNotNull(Live.surfaces[n]))
        }
        val end=tick()+20000
        while(tick()<end) {
            ensure()
            Live.meters=decoders.mapIndexed { index,d -> "Camera ${index+1} · ${d.rendered} frames" }.joinToString("\n")
            if(decoders.all { it.rendered>15 || it.stats().optString("error").isNotBlank() }) break
            pause(250)
        }
        val answer=ask("Check the preview above. Is each picture moving smoothly?",listOf("Clear","Frozen or blank"))
        val result=obj("display" to answer,"decoders" to JSONArray(decoders.map { it.stats() }),
            "streams" to JSONArray(sessions.map { it.metrics() }))
        if(answer!="Clear" || decoders.any { it.rendered<2 || it.stats().optString("error").isNotBlank() })
            result.flag(OS,"Visible decode incomplete","Inspect codec diagnostics and surface state.")
        return result
    } finally {
        decoders.forEach { it.close() }
        sessions.forEach { runCatching { close(it) }.onFailure { trace(obj("close_error" to it.message)) } }
        Live.previewCount=0
    }
}

fun Runner.recoverLocal():JSONObject {
    check(hot.offline()) { "Turn off upstream internet and keep hotspot on for cached startup" }
    val ticket=cached(camera(1))
    val q=quality(1)
    val first=startReliable(1,q,false,ticket)
    try { pause(2500);trace(first.metrics()) } finally { first.close() }
    val start=tick()
    val again=startReliable(1,q,false,ticket)
    try {
        val delay=tick()-start
        pause(5000)
        val second=again.metrics()
        check(hot.offline() && second.optLong("age_ms")<2000 && second.optString("error").isBlank())
        return obj("recovery_ms" to delay,"local_only" to true,"reconnected" to second)
    } finally { runCatching { close(again) }.onFailure { trace(obj("close_error" to it.message)) } }
}

// Emulate a preset using measured feedback. Never invent an absolute opcode.
fun Runner.presetTrial(n:Int):JSONObject {
    camera(n)
    ask("Camera $n · Measure relative return to a recorded coordinate. Clear the motor path for up to five small horizontal movements.",listOf("Test return"))
    return withStream(n) { s ->
        frames(s,quality(n))
        val history=JSONArray()
        fun move(direction:Int):JSONObject {
            checkMotor()
            val p=control(s,0x112,obj("operation" to direction).toString()).getJSONObject("reply")
            history.put(p)
            pause(3200)
            return p
        }
        val target=move(1)
        val away=move(2)
        val goal=target.getInt("angle")
        val sign=away.getInt("angle").compareTo(goal)
        var last=away
        var error=abs(last.getInt("angle")-goal)
        if(sign!=0) for(i in 1..3) {
            if(error==0) break
            last=move(if(last.getInt("angle").compareTo(goal)==sign) 1 else 2)
            val delta=abs(last.getInt("angle")-goal)
            if(delta>=error) {error=delta;break}
            error=delta
        }
        val out=obj("history" to history,"angle_error" to error,"relative_return" to (error==0 && sign!=0 &&
            last.getInt("elevation")==target.getInt("elevation")),"absolute_verified" to false)
        out.flag(APP,"Relative return measured. Absolute targeting is unverified.","Confirm a model-specific coordinate setter before enabling absolute moves.")
    }
}

fun Runner.clipTrial(n:Int):JSONObject {
    camera(n)
    ask("Camera $n · Retrieve one recording for local playback? The temporary video is deleted after review. The report contains only metadata.",listOf("Download and review"))
    if(!hot.online()) ask("Restore internet to authorize this recording read.",detect={hot.online()})
    val file=File.createTempFile("check-", ".mp4",c.cacheDir)
    try {
        val index=withStream(n) { JSONObject(it.probeRDT(6,"")) }
        check(index.getInt("status")==0)
        val start=index.getLong("first_start_le")
        val session=open(n,"tcp")
        val data=try {
            file.outputStream().buffered().use { out ->
                JSONObject(session.downloadClip(start,ClipSink { bytes ->
                    if(Live.stop || Live.stepId.take(3) in Live.skippedTests) false
                    else runCatching { out.write(bytes);true }.getOrDefault(false)
                }))
            }
        } finally { session.close();ensure() }
        val sha=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf=ByteArray(65536)
            while(true) {
                val size=input.read(buf)
                if(size<0) break
                sha.update(buf,0,size)
            }
        }
        check(file.length()==data.getLong("bytes") && data.getString("sha256")==sha.digest().joinToString("") { "%02x".format(it) })
        data.put("length_and_hash_verified",true)
        trace(data)
        val extractor=MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val formats=(0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            val types=formats.map { it.getString(MediaFormat.KEY_MIME).orEmpty() }
            data.put("tracks",JSONArray(types))
            val video=types.indexOfFirst { it.startsWith("video/") }
            check(video>=0) { "No video track" }
            extractor.selectTrack(video)
            val duration=formats[video].getLong(MediaFormat.KEY_DURATION,0L)
            data.put("duration_us",duration)
            extractor.seekTo(if(duration>0) duration/2 else 15000000,MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            data.put("seek_us",extractor.sampleTime)
        } finally { extractor.release() }
        Live.clip=file
        val answer=ask("Play the downloaded clip above and test the seek bar.",listOf("Plays and seeks","Playback failed"))
        data.put("playback",answer)
        if(answer!="Plays and seeks" || data.optLong("seek_us")<=0)
            data.flag(APP,"Playback or seek incomplete","Review recording container and track support.")
        return data
    } finally { Live.clip=null;file.delete() }
}

fun Runner.thumbnailTrial(n:Int):JSONObject {
    camera(n)
    ask("Camera $n · Experimental command 5. The recording timestamp format is a hypothesis for this firmware. Try a single thumbnail read?",listOf("Try thumbnail"))
    if(!hot.online()) ask("Restore internet for a fresh ticket.",detect={hot.online()})
    val index=withStream(n) { JSONObject(it.probeRDT(6,"")) }
    check(index.getInt("status")==0)
    val buffer=java.io.ByteArrayOutputStream()
    val session=open(n,"tcp")
    val started=tick()
    val result=try {
        JSONObject(session.thumbnail(index.getLong("first_start_le"),ClipSink { data ->
            if(Live.stop || "T16" in Live.skippedTests) false else { buffer.write(data); true }
        }))
    } catch(e:Exception) {
        trace(problem(e).put("elapsed_ms",tick()-started))
        throw e
    } finally {session.close();ensure()}
    trace(result)
    val data=buffer.toByteArray()
    val options=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
    val start=tick()
    android.graphics.BitmapFactory.decodeByteArray(data,0,data.size,options)
    result.put("width",options.outWidth).put("height",options.outHeight).put("mime",options.outMimeType)
    if(options.outWidth !in 1..8192 || options.outHeight !in 1..8192)
        return result.flag(APP,"No recognized image header","Verify command 5 timestamp and response framing.")
    options.inJustDecodeBounds=false
    while(maxOf(options.outWidth,options.outHeight)/options.inSampleSize.coerceAtLeast(1)>640)
        options.inSampleSize=options.inSampleSize.coerceAtLeast(1)*2
    val image=android.graphics.BitmapFactory.decodeByteArray(data,0,data.size,options) ?: error("Image decode failed")
    result.put("decode_ms",tick()-start)
    Live.thumbnail=image
    try {
        val answer=ask("Camera $n · Does this look like a valid camera thumbnail?",listOf("Valid image","Wrong or corrupt"))
        result.put("visual",answer)
        if(answer!="Valid image") result.flag(FAIL,"Thumbnail unconfirmed","Compare with the matching camera recording.")
    } finally { Live.thumbnail=null }
    return result
}

fun Runner.monitored(id:String,block:()->JSONObject):JSONObject {
    val history=JSONArray()
    val done=java.util.concurrent.atomic.AtomicBoolean(false)
    val interrupted=java.util.concurrent.atomic.AtomicBoolean(false)
    val monitor=kotlin.concurrent.thread {
        var last=""
        var next=0L
        var offlineSeen=false
        while(!done.get()) {
            try {
                val active=hot.offline()
                if(active) offlineSeen=true
                if(offlineSeen && !active && !id.startsWith("T14.")) interrupted.set(true)
                val status=hot.snapshot().put("offline",active)
                val key=status.toString()
                if(last!=key || tick()>next) {
                    status.put("elapsed_realtime_ms",tick())
                    history.put(status)
                    j.record(id,"TRACE",obj("network" to status))
                    next=tick()+30000
                    last=key
                }
                Thread.sleep(750)
            } catch(_:InterruptedException) { break }
            catch(_:Exception) { interrupted.set(true);break }
        }
    }
    val result=try {block()} finally { done.set(true);monitor.interrupt();monitor.join() }
    result.put("network_history",history)
    if(interrupted.get() && !result.has("cause")) result.flag(FAIL,"Offline network changed during observation","Repeat with a stable offline hotspot.")
    return result
}

fun Runner.matrixTrial(n:Int):JSONObject {
    camera(n)
    ask("Camera $n · RDT IDs 2, 3, 4, 7, 8, 9, 10 have unknown effects. Even an empty request might change state or delete recordings. Back up the SD card first. Each ID is sent once on a separate connection. Skip if unsure.",listOf("I accept the risk · Test these IDs"))
    val probes=JSONArray()
    for(cmd in listOf(2,3,4,7,8,9,10)) {
        ensure()
        Live.message="Camera $n · RDT $cmd · Empty request"
        val started=tick()
        val response=try {
            val s=open(n,"tcp")
            try { JSONObject(s.inspectRDT(cmd.toLong())) } finally { s.close() }
        } catch(e:Paused) {throw e} catch(e:Skipped) {throw e}
        catch(e:Exception) { problem(e).put("command",cmd).put("state","session or request error") }
        response.put("including_setup_ms",tick()-started)
        trace(response)
        probes.put(response)
        pause(400)
    }
    val out=obj("probes" to probes)
    if(probes.objects().any { it.optString("state")!="complete" || it.optLong("status",-1)!=0L })
        out.flag(APP,"Some requests timed out or returned an error. Command schemas remain unknown.","Compare response timings with plugin documentation.")
    return out
}
