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
