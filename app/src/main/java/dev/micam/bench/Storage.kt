package dev.micam.bench

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.room.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

fun obj(vararg pairs: Pair<String, Any?>) = JSONObject().apply {
    pairs.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) }
}
fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

class Vault(private val context: Context) {
    private val alias = "micam-private-v1"
    private fun file(name: String): AtomicFile {
        require(name.matches(Regex("[a-zA-Z0-9_.-]+")))
        return AtomicFile(File(context.noBackupFilesDir, "secret-$name"))
    }
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
            generateKey()
        }
    }
    fun put(name: String, value: JSONObject) = synchronized(lock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray())
        Redact.remember(value)
        val blob = cipher.iv + cipher.doFinal(value.toString().toByteArray())
        val dest = file(name)
        val stream = dest.startWrite()
        try { stream.write(blob); dest.finishWrite(stream) }
        catch (e: Exception) { dest.failWrite(stream); throw e }
    }
    fun get(name: String): JSONObject? = synchronized(lock) {
        val f = file(name)
        if (!f.baseFile.exists()) return@synchronized null
        val b = f.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        cipher.updateAAD(name.toByteArray())
        JSONObject(String(cipher.doFinal(b, 12, b.size - 12), Charsets.UTF_8)).also(Redact::remember)
    }
    fun clear(name: String) = synchronized(lock) { file(name).delete() }
    companion object { private val lock = Any() }
}

object Redact {
    private val sensitive = Regex("(?i)(.*token.*|.*secret.*|.*password.*|.*security.*|.*userid.*|uid|owner|email|.*phone.*|mobile|.*private.*|sign|signature|cookie|authorization|ssid|bssid|mac|.*account.*|name|nickname|address|location|latitude|longitude|ticket|accesskey|bindkey|.*password.*|didtoken|wifi.*key)")
    private val known = CopyOnWriteArraySet<String>()
    fun remember(value: Any) {
        when (value) {
            is JSONArray -> for (i in 0 until value.length()) remember(value.get(i))
            is JSONObject -> value.keys().forEach {
                val field=value.get(it)
                if (field is JSONObject || field is JSONArray) remember(field)
                else if (it.lowercase() in setOf("sign","passtoken","servicetoken","ssecurity","client_private","userid","token","email","phone","password") &&
                    field.toString().length>=6) known.add(field.toString())
            }
        }
    }
    private val personal = Regex("""(?i)[\w.+-]+@[\w.-]+\.\w+|(?<!\d)\+?\d(?:[ ()-]?\d){9,13}(?!\d)|(?<![0-9a-f])[0-9a-f]{32}(?![0-9a-f])|(?:[0-9a-f]{2}:){5}[0-9a-f]{2}""")
    private val embedded = Regex("""(?i)(pass[_-]?token|ssecurity|service[_-]?token|user[_-]?id|client[_-]?private|signature|sign|token|password|cookie|email|phone)["'\s]*[:=]\s*["']?([^"'\s,};&]+)""")
    private fun mask(s: String) = "<REDACTED_${s.toByteArray().size}B>"
    fun text(s: String): String {
        val safe = known.fold(s) { result, secret -> result.replace(secret,mask(secret)) }
        return personal.replace(embedded.replace(safe) {
        it.groupValues[1] + "=" + mask(it.groupValues[2])
        }) { mask(it.value) }
    }
    fun clean(v: Any, key: String = ""): Any {
        val k = key.replace(Regex("[^A-Za-z0-9]"), "")
        if (sensitive.matches(k) && v != JSONObject.NULL) return mask(v.toString())
        return when (v) {
            is JSONArray -> JSONArray().apply { for (i in 0 until v.length()) put(clean(v.get(i))) }
            is JSONObject -> JSONObject().apply { v.keys().forEach { put(text(it), clean(v.get(it), it)) } }
            is String -> if (key in setOf("preview_hex","format_hex","header_hex") && v.matches(Regex("[0-9a-f]{1,1024}"))) v else if (v !in known && key in setOf("did","header","rx","tx","p2p_id","commit_sha","rx_header","tx_header")
                && v.matches(Regex("[A-Za-z0-9-]+"))) v else text(v)
            else -> v
        }
    }
}

@Entity(tableName = "timeline", indices = [Index("run")])
data class Event(@PrimaryKey(autoGenerate = true) val seq: Long = 0, val run: String, val stamp: Long,
                 val key: String, val state: String, val payload: String) {
    fun json() = obj("seq" to seq, "time_ms" to stamp, "run" to run, "step" to key,
        "state" to state, "data" to JSONObject(payload))
}

@Dao interface Events {
    @Insert fun add(e: Event): Long
    @Query("SELECT * FROM timeline WHERE run=:run AND seq>:after ORDER BY seq")
    fun list(run: String, after: Long): List<Event>
    @Query("SELECT run FROM timeline ORDER BY seq DESC LIMIT 1") fun current(): String?
}
@Database(entities = [Event::class], version = 1, exportSchema = false)
abstract class BenchDb : RoomDatabase() { abstract fun events(): Events }

// A Room row is the durable outbox. Every append is fsynced. Reopening replays any
// committed rows absent from the JSONL tail, including a torn final line.
class Journal private constructor(context: Context) {
    private val db = Room.databaseBuilder(context.applicationContext, BenchDb::class.java, "bench.db").build()
    private val dao = db.events()
    private val dir = context.filesDir
    var run = dao.current() ?: UUID.randomUUID().toString()
        private set
    val log get() = File(dir, "$run.jsonl")
    val last = linkedMapOf<String, Event>()
    var since = System.currentTimeMillis()
    private var written = 0L
    init {
        val rows = dao.list(run, 0)
        since = rows.firstOrNull()?.stamp ?: since
        rows.forEach { index(it) }
        RandomAccessFile(log, "rw").use { f ->
            var end = f.length()
            while (end > 0) {
                f.seek(end - 1)
                if (f.read() == 10) break
                end--
            }
            f.setLength(end)
            if (end > 0) {
                var start = end - 1
                while (start > 0) {
                    f.seek(start - 1)
                    if (f.read() == 10) break
                    start--
                }
                f.seek(start)
                written = JSONObject(f.readLine()!!).getLong("seq")
            }
        }
        rows.filter { it.seq > written }.forEach { append(it) }
    }
    private fun index(e: Event) {
        if (e.state in setOf("TRACE","INFO")) return
        // Split v0.1.1 combined tone and microphone evidence without rewriting history.
        if(e.key.endsWith(".talk") && e.state=="PARTIAL") {
            val data=JSONObject(e.payload)
            if(data.has("voice_verified") && data.optBoolean("clean") && data.optBoolean("full_duplex")) {
                listOf("cause","reason","path").forEach { data.remove(it) }
                last[e.key]=e.copy(state="PASS",payload=data.put("legacy_combined_trial",true).toString())
                return
            }
        }
        if(e.state in setOf("PASS","PARTIAL")) {
            val best="best/${e.key}"
            if(e.state=="PASS" || last[best]?.state!="PASS") last[best]=e
        }
        last[e.key]=e
    }
    @Synchronized fun fresh() {
        run = UUID.randomUUID().toString()
        last.clear()
        since = System.currentTimeMillis()
        written = 0
        record("run","INFO",obj("started" to since))
    }
    private fun append(e: Event) {
        FileOutputStream(log, true).use { it.write((e.json().toString() + "\n").toByteArray()); it.fd.sync() }
        written = e.seq
    }
    @Synchronized fun record(key: String, state: String, data: JSONObject = obj()) {
        val row = Event(run = run, stamp = System.currentTimeMillis(), key = key, state = state,
            payload = (Redact.clean(data) as JSONObject).put("_build",obj(
                "version" to BuildConfig.VERSION_NAME,"code" to BuildConfig.VERSION_CODE,
                "commit_sha" to BuildConfig.COMMIT_SHA)).toString())
        val e = row.copy(seq = dao.add(row))
        index(e)
        append(e)
    }
    @Synchronized fun snapshot() = last.toMap()
    companion object {
        private var instance: Journal? = null
        @Synchronized fun open(c: Context) = instance ?: Journal(c).also { instance = it }
    }
}
