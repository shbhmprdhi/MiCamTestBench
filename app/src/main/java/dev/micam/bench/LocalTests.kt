package dev.micam.bench

import bridge.Bridge
import org.json.JSONArray
import org.json.JSONObject

val JSONObject.did get()=getString("did")
fun Runner.freshTicket(d: JSONObject): JSONObject {
    val t=cams.ticket(d)
    trace(obj("vendor_reply" to t.getJSONObject("raw"),"issued_ms" to t.getLong("issued_ms")))
    return t
}
fun Runner.cached(d: JSONObject) = v.get("ticket-${d.did}") ?: error("No encrypted ticket for selected camera")

private fun sameUid(a: String,b: String) = a.isNotBlank() && a.replace("-","").equals(b.replace("-",""),true)

fun Runner.search(d: JSONObject, type: String, target: String="", timeout: Long=1100): JSONObject {
    check(hot.points.isNotEmpty()) { "SoftAP interface unavailable" }
    val uid=v.get("ticket-${d.did}")?.optString("p2p_id").orEmpty()
    var lastError: Exception?=null
    for (point in hot.points) {
        try {
            val packet=JSONObject(Bridge.discover(point.cidr,target,type,timeout))
            val matches=packet.getJSONArray("replies").objects().filter { r ->
                if (type=="miio") r.optString("did")==d.did else if (uid.isNotBlank()) sameUid(uid,r.optString("p2p_id"))
                else route[d.did]==(point.cidr to r.optString("ip"))
            }
            packet.put("replies",JSONArray(matches)).put("protocol",type)
            trace(packet)
            if (matches.isNotEmpty()) {
                val result=matches.first()
                route[d.did]=point.cidr to result.getString("ip")
                return result.put("source_cidr",point.cidr)
            }
        } catch (e: Exception) { lastError=e; trace(problem(e)) }
    }
    if (lastError!=null) throw lastError
    error("No matching $type reply within ${timeout}ms per interface")
}

fun Runner.resolve(d: JSONObject): Pair<String,String> {
    if (changed.getAndSet(false)) route.clear()
    route[d.did]?.let { if (hot.points.any { point -> point.cidr==it.first }) return it }
    runCatching { search(d,"miio") }.onFailure { search(d,"cs2") }
    return route.getValue(d.did)
}

fun Runner.miio(d: JSONObject, method: String, params: Any=JSONArray()): JSONObject {
    val (cidr,ip)=resolve(d)
    val result=JSONObject(Bridge.miio(cidr,ip,d.did,d.getString("token"),method,params.toString()))
    trace(result)
    val reply=result.getJSONObject("reply")
    check(!reply.has("error")) { "$method error ${reply.optJSONObject("error")?.optInt("code")}" }
    check(reply.has("result")) { "$method missing result" }
    return result
}

private fun Runner.properties(d: JSONObject) = v.get("spec-${d.did}")?.getJSONArray("properties")?.objects()
    ?: error("Missing model-specific property map from T03")
private fun query(p: JSONObject,d: JSONObject) = obj("did" to d.did,"siid" to p.getInt("siid"),"piid" to p.getInt("piid"))
private fun Runner.read(d: JSONObject, p: JSONObject): JSONObject {
    val a=miio(d,"get_properties",JSONArray().put(query(p,d))).getJSONObject("reply").getJSONArray("result").getJSONObject(0)
    check(a.optInt("code",-1)==0 && !a.isNull("value") && a.getInt("siid")==p.getInt("siid") &&
        a.getInt("piid")==p.getInt("piid")) { "${p.optString("property")} code ${a.optInt("code",-1)}" }
    return a
}
private fun Runner.set(d: JSONObject,p: JSONObject,value: Boolean) {
    val a=miio(d,"set_properties",JSONArray().put(query(p,d).put("value",value))).getJSONObject("reply")
        .getJSONArray("result").getJSONObject(0)
    check(a.optInt("code",-1)==0) { "LED write code ${a.optInt("code",-1)}" }
    Thread.sleep(350)
    check(read(d,p).getBoolean("value")==value) { "LED readback did not match" }
}
fun Runner.restore(d: JSONObject) {
    val name="rollback-${d.did}"
    val pending=v.get(name) ?: return
    set(d,pending.getJSONObject("p"),pending.getBoolean("value"))
    v.clear(name)
    trace(obj("indicator_restored" to true))
}
fun Runner.led(d: JSONObject): JSONObject {
    restore(d)
    val p=properties(d).single { it.getString("property")=="indicator-light.on" }
    require(p.getBoolean("write") && p.getBoolean("read") && p.getString("format")=="bool")
    val before=read(d,p).getBoolean("value")
    v.put("rollback-${d.did}",obj("p" to p,"value" to before))
    try { set(d,p,!before) } finally {
        try { restore(d) } catch (e: Exception) {
            error("Indicator restoration unconfirmed. Reconnect and resume to retry · ${e.message}")
        }
    }
    return obj("original" to before,"toggle_verified" to true,"restored_verified" to true)
}

private fun Runner.localProps(d: JSONObject): JSONObject {
    val desired=listOf("camera-control.on","night-shot","wdr-mode","glimmer-full-color","image-rollover",
        "indicator-light.on","speaker.volume","ai-detection","human-tracking","p2p-stream")
    val values=obj()
    val missing=mutableListOf<String>()
    for (k in desired) {
        val list=properties(d).filter { p ->
            val name=p.getString("property")
            p.getBoolean("read") && (name==k || name.endsWith(".$k") || name.startsWith("$k."))
        }
        if (list.isEmpty()) missing+=k
        for (p in list) {
            ensure()
            val prop=p.getString("property")
            try { values.put(prop,read(d,p)) }
            catch(e: Exception) { missing+=prop; trace(problem(e)) }
        }
    }
    if (missing.isNotEmpty()) values.flag(FW,"Absent or unreadable properties. See per-property events.",
        "Compare the latest model URN and local response codes before enabling these controls.",missing.joinToString())
    return values
}

fun Runner.info(d: JSONObject): JSONObject {
    val result=miio(d,"miIO.info")
    val b=result.getJSONObject("reply").optJSONObject("result")
    val missing=mutableListOf<String>()
    for (k in listOf("hw_ver","fw_ver","mcu_version")) if (b?.has(k)!=true) missing+=k
    if (b?.optJSONObject("ap")?.has("rssi")!=true && b?.has("rssi")!=true) missing+="RSSI"
    if (missing.isNotEmpty()) result.flag(FW,"miIO.info omitted expected fields","Check the 0x110 response or SD diagnosis log.",missing.joinToString())
    return result
}

fun Runner.identityAndLan() {
    val fetch=(1..2).any { needed("T03.$it.identity") }
    val refreshed=if (fetch) runCatching { cams.refresh() } else Result.success(Unit)
    for (n in 1..2) {
        step("T03.$n.identity") {
            val d=camera(n)
            val online=cams.all().firstOrNull { it.did==d.did }
            if (online!=null && refreshed.isSuccess) cameras[n-1]=online
            val source=online ?: d
            val fw=source.optString("fw_version").ifBlank { source.optJSONObject("extra")?.optString("fw_version").orEmpty() }
            val o=obj("did" to d.did,"mac" to source.optString("mac"),"model" to source.optString("model"),
                "fw_version" to fw,"localip" to source.optString("localip"),"expected_model" to (source.optString("model")=="chuangmi.camera.029b06"))
            val missing=listOf("mac","model","fw_version","localip").filter { o.optString(it).isBlank() }
            if (refreshed.isFailure||online==null||missing.isNotEmpty()) {
                refreshed.exceptionOrNull()?.let { trace(obj("stack" to it.stackTraceToString().take(2500))) }
                o.flag(FAIL,refreshed.exceptionOrNull()?.message ?: "Cloud entry or fields missing $missing",
                    "Refresh i2 credentials and compare miIO.info with the cloud identity.")
            }
            o
        }
        step("T03.$n.spec") {
            val d=camera(n)
            val spec=specification(cams.all().firstOrNull { it.did==d.did } ?: d)
            check(spec.getJSONArray("properties").length()>0)
            v.put("spec-${d.did}",spec)
            spec
        }
        step("T03.$n.ticket") {
            val t=freshTicket(camera(n))
            val missing=listOf("p2p_id","device_public","sign").filter { t.optString(it).isBlank() }
            if (missing.isNotEmpty()||t.optString("vendor")!="cs2")
                t.flag(FW,"Vendor ${t.optString("vendor")} · incomplete fields $missing","Check pairing, region and vendor response after online boot.")
            t
        }
    }
    for (n in 1..2) for (kind in listOf("miio","cs2")) {
        step("T04.$n.$kind.broadcast") { search(camera(n),kind) }
        step("T04.$n.$kind.unicast") {
            val d=camera(n)
            val ip=route[d.did]?.second ?: d.optString("localip").ifBlank { resolve(d).second }
            try { search(d,kind,ip) } catch(e: Exception) {
                trace(problem(e))
                obj("ip" to ip,"reply" to false).flag(FAIL,e.message.orEmpty(),
                    "Compare directed broadcast and retry unicast with the verified address.")
            }
        }
    }
    for (n in 1..2) {
        step("T05.$n.info") { info(camera(n)) }
        step("T05.$n.properties") { localProps(camera(n)) }
        step("T05.$n.write") { led(camera(n)) }
    }
}
