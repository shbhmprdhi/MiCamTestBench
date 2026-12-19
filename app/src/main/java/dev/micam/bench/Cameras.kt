package dev.micam.bench

import bridge.Bridge
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

class Cameras(val vault: Vault) {
    fun auth() = vault.get("auth") ?: error("Sign in to Xiaomi India or import session JSON")
    fun all() = vault.get("devices")?.optJSONArray("list")?.objects().orEmpty()
    fun chosen() = all().filter { it.optBoolean("selected") }.take(2)
    fun select(list: List<JSONObject>) = vault.put("devices",obj("list" to JSONArray(list)))
    fun login(user: String, pass: String) {
        val next=JSONObject(Bridge.exchange(user,pass))
        if (vault.get("auth")?.optString("userId")!=user) select(emptyList())
        vault.put("auth",next)
        refresh()
    }
    fun importData(text: String) {
        require(text.length<=1_000_000) { "Import exceeds 1 MB" }
        val data=JSONTokener(text).nextValue()
        val root=data as? JSONObject ?: obj("devices" to (data as JSONArray))
        val account=root.optJSONObject("session") ?: root
        val imported = root.optJSONArray("devices") ?: root.optJSONArray("list") ?:
            root.optJSONObject("result")?.optJSONArray("list") ?:
            if (root.has("did")) JSONArray().put(root) else null
        if (account.has("userId")) {
            val uid=account.getString("userId")
            val old=vault.get("auth")
            if (old!=null && uid!=old.optString("userId")) select(emptyList())
            val keys=obj("userId" to uid)
            for (k in listOf("passToken","ssecurity","serviceToken","cUserId")) if (account.has(k)) keys.put(k,account.getString(k))
            vault.put("auth",keys)
        }
        if (imported!=null) {
            val items=imported.objects().filter { it.optString("did").matches(Regex("\\d{1,16}")) }
            require(items.isNotEmpty()) { "Device JSON requires numeric did" }
            val merged=(items + all()).distinctBy { it.getString("did") }
            save(merged)
        } else {
            require(account.has("userId")) { "Provide a session or devices array" }
            refresh()
        }
    }
    private fun save(items: List<JSONObject>) {
        val old=chosen().map { it.getString("did") }
        val priority=items.sortedBy { if (it.optString("model")=="chuangmi.camera.029b06") 0 else 1 }
        val preferred=priority.filter { it.getString("did") in old }.ifEmpty {
            priority.filter { it.optString("model")=="chuangmi.camera.029b06" }.ifEmpty { priority.takeIf { it.size<=2 }.orEmpty() }
        }.take(2)
        priority.forEach { it.put("selected",it in preferred) }
        select(priority)
    }
    fun refresh() {
        var session=auth()
        fun renew() {
            session=JSONObject(Bridge.exchange(session.getString("userId"),session.getString("passToken")))
            vault.put("auth",session)
        }
        if (!session.has("serviceToken") || !session.has("ssecurity")) renew()
        val response=try { Bridge.devices(session.toString()) } catch (e: Exception) {
            if (!session.has("passToken") || !Regex("401|421").containsMatchIn(e.message.orEmpty())) throw e
            renew()
            Bridge.devices(session.toString())
        }
        val old=all().associateBy { it.getString("did") }
        val items=JSONObject(response).getJSONArray("list").objects().filter {
            it.optString("model").contains(".camera.") && it.optString("did").matches(Regex("\\d{1,16}"))
        }
        require(items.isNotEmpty()) { "No cameras found on i2" }
        items.forEach { d ->
            val prev=old[d.getString("did")]
            if (d.optString("token").isBlank() && prev!=null) d.put("token",prev.optString("token"))
        }
        save(items)
    }
    fun ticket(d: JSONObject): JSONObject {
        val did=d.getString("did")
        val t=JSONObject(Bridge.ticket(auth().toString(),did))
        vault.put("ticket-$did",t)
        return t
    }
}

fun specification(d: JSONObject): JSONObject {
    val model=d.getString("model")
    val urn=d.optString("spec_type").ifBlank { d.optString("urn") }.ifBlank {
        require(model=="chuangmi.camera.029b06") { "Cloud supplied no spec URN for $model" }
        "urn:miot-spec-v2:device:camera:0000A01C:chuangmi-029b06:1"
    }
    require(urn.startsWith("urn:miot-spec-v2:device:camera:") && urn.contains(model.replace(".camera.","-")))
    val url="https://miot-spec.org/miot-spec-v2/instance?type="+URLEncoder.encode(urn,"UTF-8")
    val conn=URL(url).openConnection() as HttpsURLConnection
    conn.connectTimeout=8000
    conn.readTimeout=10000
    try {
        val spec=JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        require(spec.getString("type")==urn)
        val props=JSONArray()
        val actions=JSONArray()
        for (service in spec.getJSONArray("services").objects()) {
            val s=service.getString("type").split(':')[3]
            for (action in service.optJSONArray("actions")?.objects().orEmpty()) {
                val type=action.optString("type").split(':').getOrNull(3).orEmpty()
                if (!Regex("motor|pan-tilt|ptz|move-(left|right|up|down)").containsMatchIn("$s.$type")) continue
                val params=action.optJSONArray("in") ?: JSONArray()
                val input=service.optJSONArray("properties")?.objects()?.find { it.optInt("iid")==params.optInt(0,-1) }
                actions.put(obj("service" to s,"action" to type,"siid" to service.getInt("iid"),
                    "aiid" to action.getInt("iid"),"in" to params,"values" to input?.optJSONArray("value-list")))
            }
            for (property in service.optJSONArray("properties")?.objects().orEmpty()) {
                val p=property.getString("type").split(':')[3]
                val access=property.optJSONArray("access")?.toString().orEmpty()
                props.put(obj("property" to "$s.$p","siid" to service.getInt("iid"),"piid" to property.getInt("iid"),
                    "read" to access.contains("read"),"write" to access.contains("write"),"format" to property.optString("format")))
            }
        }
        return obj("urn" to urn, "actions" to actions,"properties" to props)
    } finally { conn.disconnect() }
}
