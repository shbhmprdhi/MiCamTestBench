package dev.micam.bench

import bridge.Session
import org.json.JSONArray
import org.json.JSONObject

fun Runner.sessionLimit(mode: String): JSONObject {
    val q=quality(1)
    val first=open(1)
    var closed=false
    try {
        frames(first,q)
        if (mode=="second") {
            val begin=tick()
            val start=first.metrics()
            val attempt = runCatching { open(1) }
            if (attempt.isFailure) {
                val error = attempt.exceptionOrNull()!!
                if (error is Paused) throw error
                val event = obj("concurrent" to false,"before" to start,"first_after" to first.metrics(),
                    "attempt_ms" to tick()-begin,"stack" to error.stackTraceToString().take(2500))
                return event.flag(FAIL,"Second login failed · ${error.message}. This alone cannot prove a one-client ceiling.",
                    "Repeat after a clean close with two fresh tickets and compare direct peer addresses.")
            }
            val second=attempt.getOrThrow()
            try {
                val joined=frames(second,q)
                pause(10000)
                val a=first.metrics()
                val b=second.metrics()
                val active=listOf(a,b).all { it.optLong("age_ms")<2000 && it.optString("error").isBlank() }
                val out=obj("before" to start,"first" to a,"second" to b,"concurrent" to active,
                    "join" to joined,"duration_ms" to tick()-begin)
                if (!active) out.flag(FW,"Two streams did not remain active for 10 seconds","Share one live session between clients.")
                return out
            } finally { close(second) }
        }
        val t=freshTicket(camera(1))
        closed=true
        close(first,mode=="hard")
        val start=tick()
        val attempts=JSONArray()
        val offsets=if(mode=="hard") listOf(0,cfg.cool) else listOf(0)
        for (offset in offsets.distinct()) {
            if (offset>0) countdown(((start+offset*1000-tick()).coerceAtLeast(0)/1000).toInt(),"Recycle lock measurement","Override wait")
            val attempt=tick()-start
            try {
                val next=open(1,reuse=t,ignoreWait=true)
                try {
                    val media=frames(next,q)
                    val delay=tick()-start
                    attempts.put(obj("attempt_ms" to attempt,"first_frame_ms" to delay,"stream" to media))
                    readyAfter=0
                    v.clear("cooldown")
                    val out=obj("attempts" to attempts,"reconnected_ms" to delay)
                    if (attempts.length()>1) out.flag(FW,"Immediate reconnect failed. Only a bound on recycle time was measured.",
                        "Use the successful interval as a conservative cooldown.")
                    return out
                } finally { close(next) }
            } catch(e: Paused) { throw e } catch(e: Exception) {
                val data=problem(e).put("attempt_ms",attempt)
                attempts.put(data);trace(data)
            }
        }
        return obj("attempts" to attempts).flag(FAIL,"No successful reconnect","Inspect session clearance and compare a fresh online ticket.")
    } finally { if (!closed) close(first) }
}

fun Runner.online() {
    if (!hot.online()) ask("A fresh cloud ticket is required.\n1. Keep the hotspot on.\n2. Restore mobile data and wait for internet validation.",detect={ hot.online() })
}
private fun Runner.goOffline() {
    val answer=ask("Measure operation without cloud access.\n1. Turn mobile data OFF. Leave the hotspot ON.\n2. Disable other internet connections. Do not use airplane mode.\n3. Keep both cameras powered.",choices=listOf("Mobile Data is OFF — Proceed Anyway"),detect={ hot.offline() })
    manualOffline=answer!="Detected"
    disputed=manualOffline && !hot.offline()
    trace(obj("network" to hot.snapshot(),"manual_override" to manualOffline))
}
private fun Runner.checkOffline() {
    if(manualOffline){ if(!hot.offline()) disputed=true; return }
    check(hot.offline()) { "Internet returned or the hotspot disappeared. Offline measurement invalid." }
}
private fun Runner.cachedTest(t: JSONObject): JSONObject {
    checkOffline()
    val s=open(1,reuse=t,ignoreWait=true)
    try {
        val data=frames(s,quality(1))
        checkOffline()
        return data.put("ticket_age_ms",System.currentTimeMillis()-t.getLong("issued_ms"))
    } finally { close(s) }
}

private fun Runner.ttl() {
    val pending=cfg.checkpoints.filter { needed("T14.$it") }
    if (pending.isEmpty()) return
    manualOffline=false; disputed=false
    var t: JSONObject?=null
    var zero=0L
    var setupError: Exception?=null
    var previous=0
    for (at in pending) step("T14.$at") {
        if (setupError!=null) throw setupError!!
        if (t==null) {
            try {
                online()
                val fresh=freshTicket(camera(1))
                v.put("cold-${camera(1).did}",fresh)
                val session=open(1,reuse=fresh)
                try {
                    frames(session,quality(1))
                    goOffline()
                } finally { close(session) }
                zero=tick()
                t=fresh
                trace(obj("closed_at_ms" to zero,"ticket_issued_ms" to fresh.getLong("issued_ms")))
            } catch (e: Exception) { setupError=e; throw e }
        }
        while(tick()-zero<at*1000L) {
            checkOffline()
            Live.message="T14 · Offline ticket at ${at}s · ${at-(tick()-zero)/1000}s left"
            pause(350)
        }
        val actual=tick()-zero
        val event=obj("checkpoint_s" to at,"elapsed_ms" to actual,"previous_s" to previous)
        previous=at
        trace(event)
        try {
            event.put("reconnect",cachedTest(t!!))
            if (actual-at*1000L>2000) event.flag(FAIL,"Checkpoint more than two seconds late","Increase checkpoint spacing and rerun T14.")
            event
        } catch (e: Paused) { throw e } catch (e: Exception) {
            trace(problem(e))
            event.put("error",problem(e)).flag(FAIL,"Offline reconnect failed at ${actual}ms. Expiry is unproven.",
                "Compare a fresh online session and repeat after the recycle period.")
        }
    }
}
fun Runner.coldBoot() {
    val ids=listOf("rejoin","info","motor","write","search","cached")
    if (ids.none { needed("T15.$it") }) return
    var acknowledged=false
    var deadline=0L
    var reset:JSONObject?=null
    var declined=false
    for (id in ids) step("T15.$id") {
        if (declined) throw Skipped()
        val d=camera(1)
        if (!acknowledged) {
            declined=true
            if (!hot.offline() && !manualOffline) goOffline()
            fun uptime()=miio(d,"miIO.info").getJSONObject("reply").getJSONObject("result").getLong("uptime")
            val before=uptime()
            check(!disputed && hot.offline()) { "Verified boot needs an offline hotspot" }
            val started=tick()
            var onlineSeen=false
            val watcher=kotlin.concurrent.thread {
                while(!Thread.currentThread().isInterrupted) {
                    if(!hot.offline()) onlineSeen=true
                    try { Thread.sleep(750) } catch(_:InterruptedException){break}
                }
            }
            try {
            ask("Measure camera 1 after an offline boot.\n1. Confirm mobile data stays off and hotspot stays on.\n2. Unplug camera 1 (DID ${d.did.takeLast(4)}), wait 10 seconds, then reconnect power.\n3. Tap Done as power returns.")
            checkOffline()
            route.clear()
            val limit=tick()+180000
            while(tick()<limit) {
                ensure()
                if(onlineSeen) error("Upstream or hotspot changed during boot")
                val after=runCatching { uptime() }.getOrNull()
                if(after!=null) {
                    trace(obj("before" to before,"after" to after))
                    check(verifiedBoot(before,after,(tick()-started)/1000)) { "Uptime did not reset · $before → $after seconds" }
                    reset=obj("before" to before,"after" to after)
                    break
                }
                route.clear()
                pause(1500)
            }
            check(reset!=null) { "No verified reboot in three minutes" }
            } finally { watcher.interrupt();watcher.join() }
            check(!onlineSeen)
            acknowledged=true
            declined=false
            route.clear()
            deadline=tick()+180000
        }
        checkOffline()
        fun poll(type: String): JSONObject {
            var last: Exception?=null
            do {
                checkOffline()
                try { return search(d,type,"",1250).put("ms_after_confirmation",tick()-deadline+180000) }
                catch(e: Exception) { last=e }
                if (type=="miio" && id=="rejoin") {
                    try { return search(d,"cs2","",1250).put("ms_after_confirmation",tick()-deadline+180000) }
                    catch (_: Exception) { /* Retry both known discovery types until the deadline. */ }
                }
                Live.message="T15 · Waiting for camera 1 · ${((deadline-tick())/1000).coerceAtLeast(0)}s left"
                pause(1500)
            } while (tick()<deadline)
            throw last ?: IllegalStateException("No reply in 180 seconds")
        }
        val result=when(id) {
            "rejoin" -> poll("miio")
            "search" -> poll("cs2")
            "info" -> info(d)
            "motor" -> {
                val left=nudge(d,1)
                pause(3500)
                obj("left" to left,"right" to nudge(d,2))
            }
            "write" -> led(d)
            else -> cachedTest(v.get("cold-${d.did}") ?: cached(d))
        }
        checkOffline()
        result.put("verified_reset",reset)
    }
}
fun Runner.offline() {
    step("T13.warm") {
        online()
        pair(false) { sessions,_ ->
            fun uptime(d:JSONObject):Pair<Long,Long>? = try {
                val value=miio(d,"miIO.info").getJSONObject("reply").getJSONObject("result").getLong("uptime")
                tick() to value
            } catch(e:Exception) { trace(problem(e)); null }
            val before=cameras.map { uptime(it) }
            goOffline()
            val result=soak(sessions,emptyList(),cfg.warm,true)
            trace(result)
            val recovery=JSONArray()
            sessions.forEachIndexed { i,s ->
                if(s.metrics().optLong("age_ms")>15000 && hot.offline()) {
                    s.close()
                    val start=tick()
                    try {
                        val next=startReliable(i+1,quality(i+1),false,cached(camera(i+1)))
                        try { recovery.put(next.metrics().put("camera",i+1).put("delay_ms",tick()-start)) }
                        finally { next.close() }
                    } catch(e:Paused) {throw e} catch(e:Skipped) {throw e}
                    catch(e:Exception) { recovery.put(problem(e).put("camera",i+1)) }
                }
            }
            result.put("post_soak_recovery",recovery)
            val uptimeChecks=cameras.mapIndexed { i,d ->
                val a=before[i]
                val b=uptime(d)
                val delta=if(a!=null && b!=null) b.second-a.second else null
                val seconds=if(a!=null && b!=null) (b.first-a.first)/1000.0 else null
                obj("camera" to i+1,"before_s" to a?.second,"after_s" to b?.second,"delta_s" to delta,
                    "sample_interval_s" to seconds,"consistent" to
                        (delta!=null && seconds!=null && delta>=0 && kotlin.math.abs(delta-seconds)<=4))
            }
            result.put("miio_uptime",JSONArray(uptimeChecks))
            if(uptimeChecks.any { !it.getBoolean("consistent") }) {
                result.flag(FAIL,"${result.optString("reason","")} Uptime missing or discontinuous. A reboot cannot be ruled out.",
                    "Compare frame age, uptime and camera boot logs.")
            } else result.put("reboot_evidence","Both uptime counters advanced consistently across the offline run.")
            trace(result)
            result
        }
    }
    step("T13.recovery") { recoverLocal() }
    ttl()
    coldBoot()
}
fun Runner.extras() {
    step("T16.plugin") {
        online()
        val attempts=JSONArray()
        for (version in listOf(10070L,10100L,10120L)) for (india in listOf(true,false)) {
            ensure()
            val attempt=obj("api_version" to version,"region" to if (india) "IN" else "omitted")
            try {
                val findings=JSONObject(bridge.Bridge.plugin(cams.auth().toString(),version,india))
                trace(attempt)
                if (findings.optInt("hits")>0) return@step findings.put("request",attempt)
                attempt.put("files",findings.optInt("files"))
            } catch(e: Exception) { attempt.put("error",e.message) }
            trace(attempt); attempts.put(attempt)
        }
        obj("attempts" to attempts).flag(APP,"No readable matching plugin snippets","Verify the account, region, plugin version and packaging.")
    }
    for(n in 1..2) {
        step("T16.$n.device") {
            camera(n)
            online()
            withStream(n) { s ->
                val out=control(s,0x110)
                if (out.optJSONObject("reply")==null) out.flag(APP,"Device did not return JSON","Capture the firmware-specific response format.")
                out
            }
        }
        for(cmd in listOf(6,11)) step(if(cmd==6) "T16.$n.rdt" else "T16.$n.read$cmd") {
            camera(n)
            online()
            val body=when(cmd) {
                11 -> "{}"
                else -> ""
            }
            withStream(n) { session ->
                val r=JSONObject(session.probeRDT(cmd.toLong(),body))
                trace(r)
                if (r.getInt("status")!=0)
                    r.flag(FW,"RDT $cmd rejected the request (status ${r.optLong("status")})","Confirm model-specific RDT framing in plugin evidence.")
                if(cmd==6 && r.optInt("status",-1)==0) {
                    val times=r.sampleTimes()
                    if(times.isEmpty()) r.flag(APP,"No usable historical pair","Check the index layout and clock.")
                    else rdtReview.samples[n]=times
                }
                if(cmd==11) {
                    r.put("interpretation","Fixed empty-object event status query. Event semantics remain unverified.")
                    if(r.optInt("bytes")==0 && !r.has("cause")) r.flag(APP,"No event body returned",
                        "Compare a known historical event with the model-specific client schema.")
                }
                r
            }
        }
        step("T16.$n.clip") { clipTrial(n) }
        step("T16.$n.thumbnail_history") { thumbnailHistory(n) }
        step("T16.$n.frame_fallback") { frameFallback(n) }
    }
}
