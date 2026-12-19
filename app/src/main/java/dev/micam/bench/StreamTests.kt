package dev.micam.bench

import bridge.Bridge
import bridge.Session
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

fun Runner.verified(n: Int): Long {
    val row=j.snapshot()["T07.$n.2k"]
    check(row?.state=="PASS") { "No measured 2K subtype for camera $n. Repeat T07." }
    return JSONObject(row!!.payload).getLong("quality")
}
fun Runner.quality(n: Int) = runCatching { verified(n) }.getOrDefault(0L)
fun Session.metrics() = JSONObject(stats())
fun Session.request(op: Long, body: String="", response: Long=op+1): JSONObject =
    JSONObject(command(op,body,response))
fun Runner.control(s: Session, op: Long, body: String=""): JSONObject {
    val r=s.request(op,body)
    trace(r)
    val code=r.optJSONObject("reply")?.optInt("ret",0) ?: 0
    check(code==0) { "MISS ${op.toString(16)} returned $code" }
    return r
}

fun Runner.dropped() {
    readyAfter=System.currentTimeMillis()+cfg.cool*1000L
    v.put("cooldown",obj("until" to readyAfter))
}
fun Runner.open(n: Int, transport: String="udp", reuse: JSONObject?=null, ignoreWait: Boolean=false): Session {
    val d=camera(n)
    val delay=(readyAfter-System.currentTimeMillis()).coerceAtMost(cfg.cool*1000L)
    if (!ignoreWait && delay>0) {
        countdown(((delay+999)/1000).toInt(),"Camera recycle wait","Override wait")
        readyAfter=0
        v.clear("cooldown")
    }
    val t=reuse ?: freshTicket(d)
    val (cidr,ip)=resolve(d)
    check(t.getString("did")==d.did)
    val s=Bridge.open(cidr,ip,transport,t.toString())
    trace(s.metrics())
    return s
}
fun Runner.close(s: Session, abrupt: Boolean=false) {
    try {
        if (abrupt) dropped() else trace(s.request(0x103,"",0))
    } catch (e: Exception) { dropped(); trace(problem(e)); throw e }
    finally { s.close() }
}
fun Runner.withStream(n: Int,transport: String="udp",block: (Session)->JSONObject): JSONObject {
    val s=open(n,transport)
    try { return block(s) } finally {
        if(key.startsWith("T16.")) s.close()
        else runCatching { close(s) }.onFailure { trace(obj("teardown_warning" to it.message)) }
    }
}
fun Runner.frames(s: Session, q: Long, decode: Boolean=false, timeout: Long=8500): JSONObject {
    try { s.start(q,decode) } catch (e:Exception) {
        if(key.startsWith("T12.") || key.startsWith("T14.") || key.startsWith("T15.") ||
            !e.message.orEmpty().contains("ACK")) throw e
        trace(problem(e).put("phase","video start"))
        pause(650)
        if(s.metrics().optInt("frames")==0) {
            ensure()
            s.start(q,decode)
        }
    }
    val end=tick()+timeout
    while(tick()<end) {
        pause(140)
        val m=s.metrics()
        check(m.optString("error").isBlank()) { m.optString("error") }
        if (m.optInt("frames")>=2) return m
    }
    trace(s.metrics())
    error("No HEVC pictures at subtype $q in ${timeout}ms")
}

private fun Runner.subtype(n: Int, q: Int) = withStream(n) { s ->
    frames(s,q.toLong())
    val deadline=tick()+8500
    var m=s.metrics()
    while (tick()<deadline && (m.optInt("gop_frames")==0 || m.optInt("frames")<45)) {
        pause(250)
        m=s.metrics()
    }
    val missing=listOf("vps","sps","pps","idr_seen").filterNot { m.optBoolean(it) } +
        listOf("gop_frames","gop_ms","fps","kbps","profile_idc","level_idc").filter { m.optDouble(it,0.0)<=0 }
    if (missing.isNotEmpty() || m.optLong("age_ms")>2000 || m.optString("error").isNotEmpty())
        m.flag(FAIL,"Incomplete or stalled HEVC sample $missing","Repeat this subtype after session cooldown and check keyframe cadence.")
    m.put("quality",q)
}

private fun Runner.audio(n: Int) = withStream(n) { s ->
    frames(s,quality(n))
    val reported=try { control(s,0x10B) } catch (e: Exception) { problem(e).also { trace(it) } }
    pause(3500)
    val m=s.metrics()
    val codec=m.optString("audio")
    val format=reported.optJSONObject("reply")?.toString()?.lowercase().orEmpty()
    val advertised=when {
        "opus" in format -> "Opus"
        "711a" in format || "pcma" in format -> "PCMA"
        else -> ""
    }
    m.put("format_response",reported)
    if(codec=="opus_40ms") m.put("spec_hint","Opus 16 kHz mono · model specification, not measured PCM rate")
    if (codec=="unknown" || (advertised.isBlank() && reported.optString("format_hex").isBlank())) m.flag(FAIL,"Could not compare a format reply with measured codec",
        "Repeat T08 with a stable stream, then inspect packet size and the 0x10C response.")
    else if(advertised.isNotEmpty()) m.put("mismatch",!codec.startsWith(advertised,true))
    else m.put("advertised","binary · compare raw 0x10C with observed frames")
    m
}

private fun Runner.talk(n: Int): JSONObject {
    val codec=j.snapshot()["T08.$n.format"]?.let { JSONObject(it.payload).optString("audio") }.orEmpty()
    val options=listOf("PCMA8","PCMA16","Opus20")
    ask("Check both directions on camera $n.\n1. Stand a comfortable distance from its speaker.\n2. Tap Done for a 1.5 second 1 kHz tone.\n3. Listen for clipping or silence. The bench keeps incoming video and audio open.")
    return withStream(n) { s ->
        frames(s,quality(n))
        val trials=JSONArray()
        var clean=false
        var full=false
        val order=(listOf(if(codec=="opus_40ms") "PCMA8" else codec).filter { it in options } + options).distinct()
        for ((index,mode) in order.withIndex()) {
            if (index>0 && ask("Camera $n · Try the next codec $mode for the same short tone?",listOf("Play","End sweep"))=="End sweep") break
            val packets=try { tone(mode) } catch (e: Exception) {
                trials.put(problem(e).put("mode",mode)); trace(problem(e)); continue
            }
            val before=s.metrics()
            val ack: JSONObject
            val during: JSONObject
            try {
                ack=control(s,0x106)
                val start=tick()
                for ((i,p) in packets.withIndex()) {
                    pause(start+20*i-tick())
                    ensure()
                    s.sendAudio(if (mode=="Opus20") 1032L else 1027L,p)
                }
                during=s.metrics()
            } finally { trace(s.request(0x108,"",0)) }
            pause(950)
            val after=s.metrics()
            val verdict=ask("Camera $n · How did the $mode tone sound? Check that it stopped.",listOf("Clean","Crackling","Distorted","Silent","Still playing"))
            clean=verdict=="Clean"
            full=during.getInt("frames")>before.getInt("frames") && during.getInt("audio_frames")>before.getInt("audio_frames") &&
                after.getInt("audio_frames")>during.getInt("audio_frames")
            val event=obj("codec" to mode,"speaker_ack" to ack,"verdict" to verdict,"full_duplex" to full,
                "before" to before,"during" to during,"after" to after)
            trials.put(event);trace(event)
            if (verdict=="Still playing") { trace(s.request(0x108,"",0)); break }
            if (clean) break
        }
        val out=obj("detected" to codec,"trials" to trials,"clean" to clean,"full_duplex" to full)
        if (!clean || !full || codec=="unknown")
            out.flag(FW,"Incomplete duplex or codec confirmation","Inspect individual speaker attempts and repeat with a verified T08 format.")
        out
    }
}

fun Runner.nudge(d: JSONObject, op: Int): JSONObject {
    checkMotor()
    val result=miio(d,"set_motor",obj("operation" to op))
    return result
}
private fun Runner.ptz(n: Int, path: String): JSONObject {
    val d=camera(n)
    val session=try { open(n) } catch (e: Exception) {
        if (path=="miss") throw e
        trace(problem(e)); null
    }
    var decoder: Decode?=null
    try {
        if (session!=null) {
            try {
                frames(session,quality(n),true)
                decoder=Decode(session,true)
                val deadline=tick()+14000
                while(decoder.rendered<4 && decoder.stats().optString("error").isBlank() && tick()<deadline) pause(150)
                pause(550)
            } catch (e: Paused) { throw e } catch (e: Exception) { trace(problem(e)) }
        }
        val moves=JSONArray()
        val shifts=mutableListOf<Int>()
        var coords=true
        for (op in 1..4) {
            ensure()
            if (path=="miss") checkMotor()
            decoder?.arm()
            val result=if(path=="miss") control(session!!,0x112,obj("operation" to op).toString()) else nudge(d,op)
            val reply=result.optJSONObject("reply")
            val position=reply?.optJSONObject("params") ?: reply
            if (position?.has("angle")!=true || !position.has("elevation")) coords=false
            pause(3400)
            val dimensions=session?.metrics()
            val motion=if (dimensions?.optInt("width")==2304 && dimensions.optInt("height")==1296)
                decoder?.displacement(op<=2) else null
            if (motion!=null) shifts+=abs(motion.getInt("signed_px"))
            if (motion!=null) motion.put("start_after_ack_ms",motion.getLong("start_ms")-result.optLong("rtt_us")/1000)
            val m=obj("operation" to op,"ack" to result,"motion" to motion)
            trace(m);moves.put(m)
        }
        val out=obj("moves" to moves,"coordinates" to coords,"decoder" to decoder?.stats())
        if (shifts.size==4) {
            out.put("horizontal_asymmetry_px",shifts[0]-shifts[1]).put("vertical_asymmetry_px",shifts[2]-shifts[3])
        } else {
            out.put("visual",ask("Camera $n · $path motion timing was inconclusive. Did you see left, right, up and down movement?",listOf("All four","Some motion","None","Unsure")))
            out.flag(APP,"Missing reliable frame differences or hardware decode","Repeat with a high-contrast static scene and verified 2K quality.")
        }
        if (!coords) out.flag(if(shifts.size==4) FW else APP,"Coordinates absent. Measured ${shifts.size}/4 displacements.",
            "Use image-based alignment and repeat with a static scene. Avoid open-loop presets.")
        return out
    } finally { decoder?.close(); session?.let { close(it) } }
}

fun Runner.pair(decode: Boolean, block: (List<Session>,List<Decode>)->JSONObject): JSONObject {
    val streams=mutableListOf<Session>()
    val decoders=mutableListOf<Decode>()
    try {
        for (n in 1..2) {
            val q=verified(n)
            val s=startReliable(n,q,decode)
            streams+=s
            if (decode) decoders+=Decode(s,false)
        }
        return block(streams,decoders)
    } finally {
        decoders.forEach { it.close() }
        streams.forEachIndexed { i,s ->
            runCatching { close(s) }.onFailure { error ->
                trace(obj("camera" to i+1,"teardown_warning" to error.message,"phase" to "after measurement"))
            }
        }
    }
}

fun Runner.soak(streams: List<Session>, decoders: List<Decode>, seconds: Int, offline: Boolean): JSONObject {
    val start=resources(c)
    val started=tick()
    val deadline=started+seconds*1000L
    val initial=streams.map { it.metrics() }
    val firstGap=LongArray(streams.size) { -1L }
    var worst=0L
    var interrupted=false
    var lostInternetCondition=false
    Live.endWait=false
    Live.waitLabel="End soak early"
    var next=0L
    try {
        while(tick()<deadline) {
            pause(500)
            if (Live.endWait) { interrupted=true; break }
            if (offline && !hot.offline()) lostInternetCondition=true
            val now=streams.map { it.metrics() }
            Live.meters=now.mapIndexed { i,m -> "Camera ${i+1}   %.1f fps   %.0f kbps   ${decoders.getOrNull(i)?.rendered ?: m.optInt("frames")} frames".format(m.optDouble("fps",0.0),m.optDouble("kbps",0.0)) }.joinToString("\n")
            now.forEachIndexed { i,m ->
                if(firstGap[i]<0 && (m.optLong("age_ms")>2000 || m.optInt("stalls")>initial[i].optInt("stalls")))
                    firstGap[i]=(tick()-started-m.optLong("age_ms")).coerceAtLeast(0)
            }
            worst=maxOf(worst,now.maxOf { it.optLong("age_ms") })
            Live.message="$key · ${(deadline-tick())/1000}s left · ${now.joinToString(" / ") { "%.1f fps".format(it.optDouble("fps",0.0)) }}"
            if (tick()>=next) {
                trace(obj("samples" to JSONArray(now),"decode" to JSONArray(decoders.map { it.stats() }),"host" to resources(c)))
                next=tick()+10000
            }
            if (now.all { it.optLong("age_ms")>15000 }) break
        }
    } finally { Live.waitLabel="" }
    val end=resources(c)
    val diff=obj()
    start.keys().forEach { diff.put(it,end.getLong(it)-start.getLong(it)) }
    val final=streams.map { it.metrics() }
    val elapsed=tick()-started
    val survival=final.mapIndexed { i,m ->
        val frames=m.optInt("frames")-initial[i].optInt("frames")
        val endGap=m.optLong("age_ms")>2000
        obj("camera" to i+1,"frames" to frames,"stalls" to (m.optInt("stalls")-initial[i].optInt("stalls") + if(endGap) 1 else 0),
            "first_gap_ms" to firstGap[i].takeIf { it>=0 },
            "last_frame_ms" to if(frames>0) (elapsed-m.optLong("age_ms")).coerceAtLeast(0) else 0,
            "terminal_stall" to (m.optLong("age_ms")>2000))
    }
    val out=obj("elapsed_ms" to elapsed,"survival" to JSONArray(survival),"initial" to JSONArray(initial),"final" to JSONArray(final),"decode" to JSONArray(decoders.map { it.stats() }),
        "resource_delta" to diff,"max_frame_age_ms" to worst,"internet_returned" to lostInternetCondition,"early_stop" to interrupted)
    val invalid=final.any { it.optInt("width")!=2304 || it.optInt("height")!=1296 || it.optString("error").isNotEmpty() || it.optInt("stalls")>0 }
    val decodeFailed=decoders.any { it.stats().let { s -> !it.hardware || s.optInt("images")==0 || s.optString("error").isNotEmpty() } }
    if (interrupted || invalid || worst>2000 || lostInternetCondition || decodeFailed)
        out.flag(when { interrupted -> SKIP; decodeFailed -> OS; else -> FAIL },
            "Incomplete dual 2K run, stall, decoder limitation or network change. Inspect final counters.",
            "Repeat the full soak after checking both subtypes, decoder instances and mobile data state.")
    return out
}

fun Runner.mediaTests() {
    for (n in 1..2) for (p in listOf("udp","tcp")) step("T06.$n.$p") {
        withStream(n,p) { s ->
            frames(s,0)
            pause(4500)
            val m=s.metrics()
            m.put("direct_lan",true)
            if (m.optLong("age_ms")>2000 || m.optInt("stalls")>0 || m.optString("error").isNotEmpty())
                m.flag(FAIL,"Stream stopped or stalled","Compare UDP and TCP on the same SoftAP.")
            m
        }
    }
    for(n in 1..2) {
        for(q in 0..5) step("T07.$n.q$q") { subtype(n,q) }
        step("T07.$n.2k") {
            val found=(0..5).filter { q ->
                val result=j.snapshot()["T07.$n.q$q"] ?: return@filter false
                val m=JSONObject(result.payload)
                m.optInt("width")==2304 && m.optInt("height")==1296 && m.optInt("frames")>1
            }
            check(found.isNotEmpty()) { "No confirmed 2304 × 1296 subtype" }
            obj("quality" to (found.firstOrNull { it!=0 } ?: found.first()),"all" to JSONArray(found))
        }
    }
    for(n in 1..2) step("T07.$n.resolutions") { sweep(n) }
    for(n in 1..2) step("T08.$n.format") { audio(n) }
    for(n in 1..2) {
        step("T09.$n.talk") { camera(n); talk(n) }
        step("T09.$n.voice") { voiceCheck(n) }
        step("T09.$n.siren") { sirenCheck(n) }
    }
    for(n in 1..2) {
        step("T10.$n.idle") { motorMatrix(n,false) }
        step("T10.$n.miss") { ptz(n,"miss") }
        step("T10.$n.miio") { withStream(n) { session ->
            frames(session,quality(n))
            val out=motorMatrix(n,true)
            val after=session.metrics()
            out.put("after",after)
            if(after.optLong("age_ms")>2000 || after.optString("error").isNotBlank())
                out.flag(FAIL,"Stream lost during motor probes","Repeat with a stable CS2 connection.")
            out
        } }
    }
    for(n in 1..2) step("T10.$n.preset") { presetTrial(n) }
    step("T11.single") { preview(1) }
    step("T11.preview") { preview(2) }
    step("T11.dual") { pair(true) { streams,decoders -> soak(streams,decoders,cfg.dual,false) } }
    for (kind in listOf("clean","hard","second")) step("T12.$kind") { sessionLimit(kind) }
}

private fun Runner.motorMatrix(n:Int,streaming:Boolean):JSONObject {
    val d=camera(n)
    val results=JSONArray()
    val map=runCatching {
        v.get("spec-${d.did}")?.optJSONArray("actions") ?: specification(d).also {
            v.put("spec-${d.did}",it)
        }.getJSONArray("actions")
    }
    val actions=map.getOrNull()?.objects().orEmpty()
    fun probe(method:String,params:Any) {
        ensure()
        checkMotor()
        val record=obj("method" to method,"params" to params,"streaming" to streaming)
        trace(record)
        val start=tick()
        try {
            val response=miio(d,method,params)
            val result=response.getJSONObject("reply").get("result")
            val ack=when(result) {
                is JSONObject -> result.optInt("code",result.optInt("ret",-1))==0
                is JSONArray -> result.optString(0) in listOf("ok","OK","0")
                else -> result.toString() in listOf("ok","OK","0")
            }
            record.put("response",response).put("ack",ack)
        } catch(e:Exception) { record.put("error",problem(e)) }
        record.put("elapsed_ms",tick()-start)
        results.put(record); trace(record)
        pause((3400-(tick()-start)).coerceAtLeast(0))
    }
    for (shape in listOf("object","array")) for (op in 1..2)
        probe("set_motor",if(shape=="object") obj("operation" to op) else JSONArray().put(op))
    var tested=0
    for (act in actions) {
        val inputs=act.getJSONArray("in")
        val type=act.getString("action")
        for(direction in listOf("left","right")) {
            val args=JSONArray()
            if(inputs.length()==0 && type=="move-$direction") Unit
            else if (inputs.length()==1 && type in listOf("move","motor-control","move-motor","ptz-control","motor","pan-tilt")) {
                val value=act.optJSONArray("values")?.objects()?.firstOrNull {
                    it.optString("description").lowercase() in listOf(direction,"move $direction")
                } ?: continue
                args.put(value.get("value"))
            } else continue
            probe("action",obj("did" to d.did,"siid" to act.getInt("siid"),"aiid" to act.getInt("aiid"),"in" to args))
            tested++
        }
    }
    val out=obj("streaming" to streaming,"attempts" to results,"motor_actions" to JSONArray(actions),
        "action_queries" to tested,"spec_error" to map.exceptionOrNull()?.message)
    if(map.isFailure || (actions.isNotEmpty() && tested==0) || results.objects().any { !it.optBoolean("ack") })
        out.flag(FAIL,"Motor probes incomplete or unacknowledged. A timeout does not prove lack of support.",
            "Compare the raw replies and observed motion with MISS 0x112. Verify any unmapped MIoT direction enum.")
    return out
}
