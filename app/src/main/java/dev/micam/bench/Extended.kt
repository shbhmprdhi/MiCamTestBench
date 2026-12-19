package dev.micam.bench

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

fun sirenFrames():List<ByteArray> {
    var phase=0.0
    val samples=DoubleArray(24000) { i ->
        val hz=1600-800*cos(2*PI*4*i/8000)
        phase+=2*PI*hz/8000
        val envelope=minOf(i,23999-i,80)/80.0
        sin(phase)*envelope
    }
    val gain=32767.0*10.0.pow(-1.0/20)/samples.maxOf { abs(it) }
    return List(150) { frame -> ByteArray(160) { alaw((gain*samples[frame*160+it]).roundToInt()) } }
}

private fun Runner.volume(d:JSONObject,value:Int?=null):Int {
    val prop=obj("did" to d.did,"siid" to 8,"piid" to 1)
    if(value!=null) prop.put("value",value)
    val response=miio(d,if(value==null) "get_properties" else "set_properties",JSONArray().put(prop))
        .getJSONObject("reply").getJSONArray("result").getJSONObject(0)
    check(response.optInt("code",-1)==0 && response.getInt("siid")==8 && response.getInt("piid")==1) { "Volume request rejected" }
    if(value==null) return response.getInt("value").also { require(it in 0..100) }
    Thread.sleep(350)
    check(volume(d)==value) { "Volume readback mismatch" }
    return value
}

fun Runner.restoreVolume(d:JSONObject) {
    val id="volume-${d.did}"
    val saved=v.get(id) ?: return
    val original=saved.getInt("original")
    if(volume(d)!=original) volume(d,original)
    v.clear(id)
    trace(obj("restored_volume" to original))
}

fun Runner.sirenCheck(n:Int):JSONObject {
    val d=camera(n)
    require(d.getString("model")=="chuangmi.camera.029b06")
    restoreVolume(d)
    val packets=sirenFrames()
    ask("Camera $n · Loud alarm at maximum volume for 3 seconds. Move people and pets away from the speaker. Only start when safe.", listOf("Play loud alarm"))
    val level=volume(d)
    val result=withStream(n) { s ->
        frames(s,quality(n))
        v.put("volume-${d.did}",obj("original" to level))
        try {
            if(level!=100) volume(d,100)
            ensure()
            val ack=try {
                val response=control(s,0x106)
                val start=tick()
                var next=start
                for(p in packets) {
                    pause(next-tick())
                    ensure()
                    val now=tick()
                    s.sendAudio(1027,p)
                    next=maxOf(next+20,now+19)
                }
                pause(next-tick())
                obj("speaker_ack" to response,"elapsed_ms" to tick()-start,"original_volume" to level,
                    "test_volume" to 100,"frames" to packets.size,"peak_dbfs" to -1,"codec" to "PCMA8")
            } finally { trace(s.request(0x108,"",0)) }
            ack
        } finally {
            try { restoreVolume(d) } catch(e:Exception) {
                throw IllegalStateException("Volume restoration unconfirmed. Reconnect and resume to restore $level.",e)
            }
        }
    }
    val rating=ask("Camera $n · How did the alarm sound?",listOf("Loud & Clear","Distorted","Quiet","Silent"))
    result.put("rating",rating).put("restored",true)
    if(rating!="Loud & Clear") result.flag(FW,"Alarm rated $rating","Compare volume readback and PCMA8 voice quality.")
    return result
}

fun Runner.sweep(n:Int):JSONObject {
    camera(n)
    val rows=JSONArray()
    val profiles=linkedMapOf<String,JSONObject>()
    fun add(label:String,m:JSONObject) {
        if(m.optInt("width")<=0 || m.optInt("height")<=0 || m.optDouble("fps",0.0)<=0 || !m.has("kbps")) return
        val dimensions="${m.getInt("width")}×${m.getInt("height")}"
        val fps=m.getDouble("fps").roundToInt()
        val kbps=m.getDouble("kbps").roundToInt()
        val p=profiles.getOrPut("$dimensions-$fps-$kbps") {
            obj("size" to dimensions,"fps" to fps,"kbps" to kbps,"requests" to JSONArray())
        }
        p.getJSONArray("requests").put(label)
    }
    for(q in 0..5) j.snapshot()["T07.$n.q$q"]?.let { add("baseline $q",JSONObject(it.payload)) }
    val variants=buildList {
        for(q in 6..10) add(obj("subtype" to q,"videoquality" to q))
        for(k in listOf("resolution","clarity","stream_type","profile"))
            for(q in 0..5) add(obj(k to q))
    }
    var missing=0
    for((i,params) in variants.withIndex()) {
        ensure()
        val label=params.toString()
        Live.message="Camera $n · Profile ${i+1} / ${variants.size} · $label"
        val id="$key.variant$i"
        val previous=j.snapshot()[id]
        val m=if(only.isEmpty() && previous?.state=="PASS") JSONObject(previous.payload) else try {
            withStream(n) { session ->
                val body=params.put("enableaudio",0)
                trace(obj("opcode" to 258,"request" to body))
                try { session.probeStart(body.toString()) } catch(e:Exception) {
                    trace(session.metrics().put("start_error",e.message))
                    throw e
                }
                val started=tick()
                val end=started+6500
                var sample=session.metrics()
                var stable=0
                while(tick()<end && sample.optString("error").isEmpty()) {
                    pause(minOf(300L,end-tick()))
                    val prior=sample
                    sample=session.metrics()
                    stable=if(stableProfile(prior,sample)) stable+1 else 0
                    if(tick()-started>=4500 && stable>=3) break
                }
                sample.put("request",body).put("window_ms",tick()-started)
            }
        } catch(e:Paused) {throw e} catch(e:Skipped) {throw e} catch(e:Exception) { problem(e).put("request",params) }
        val ok=m.optInt("width")>0 && m.optInt("height")>0 && m.optInt("frames")>1 &&
            m.optString("error").isEmpty() && m.optLong("age_ms")<2000
        if(!ok) missing++
        if(previous?.state!="PASS" || only.isNotEmpty()) j.record(id,if(ok) "PASS" else "TRACE",m)
        rows.put(m)
        if(ok) add(label,m) else trace(m)
    }
    val out=obj("observed_profiles" to JSONArray(profiles.values.toList()),"attempts" to rows,
        "unmeasured" to missing,"interpretation" to "Observed averages. Identical output may be firmware fallback.")
    if(missing>0) out.flag(FAIL,"$missing requests lacked a stable HEVC sample","Retry missing cases. Inspect start replies and SPS.")
    return out
}
