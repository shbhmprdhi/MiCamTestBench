package dev.micam.bench

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import dev.micam.network.Hotspot
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class SettingsData(val cool: Int = 65, val dual: Int = 300, val warm: Int = 900,
                        val checkpoints: List<Int> = listOf(10,70,300,1800)) {
    fun json() = obj("cool" to cool,"dual" to dual,"warm" to warm,
        "times" to checkpoints.joinToString(","))
    companion object {
        fun read(v: Vault, current: Boolean = true): SettingsData {
            val a = (if (current) v.get("run_config") else null) ?: v.get("config") ?: return SettingsData()
            return SettingsData(a.getInt("cool"),a.getInt("dual"),a.getInt("warm"),
                a.getString("times").split(',').map { it.toInt() })
        }
    }
}

data class Question(val text: String, val answers: List<String>, val id: Long = System.nanoTime())
object Live {
    val skippedTests=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile var previewCount=0
    val surfaces=java.util.concurrent.ConcurrentHashMap<Int,android.view.Surface>()
    @Volatile var thumbnail:android.graphics.Bitmap?=null
    @Volatile var thumbnailStamp:Long=0
    @Volatile var fallbackThumbnail:android.graphics.Bitmap?=null
    @Volatile var clip:java.io.File?=null
    @Volatile var feedbackKey=""
    @Volatile var talkCamera=1
    fun skipTest(test:String) {
        if(test.length==3 && running.get() && stepId.take(3)==test) {
            skippedTests.add(test)
            voice?.stop()
        }
    }
    @Volatile var stepId=""
    @Volatile var meters=""
    @Volatile var voice: Voice?=null
    val running = AtomicBoolean(false)
    @Volatile var stop = false
    @Volatile var endWait = false
    @Volatile var waitLabel = ""
    @Volatile var message = "Ready for setup"
    @Volatile var question: Question? = null
    @Volatile var journal: Journal? = null
    @Volatile var needs = requirements(SettingsData().checkpoints)
    val answers = LinkedBlockingQueue<Pair<Long,String>>()
    private val lines = ArrayDeque<String>()
    @Synchronized fun line(s: String) {
        if (lines.size>=120) lines.removeFirst()
        lines.addLast(Redact.text(s).take(1200))
    }
    @Synchronized fun console() = lines.joinToString("\n")
}

class BenchService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    private fun notification(status: String): Notification {
        val pending = PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this,"bench")
            .setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("MiCamTestBench")
            .setContentText(status).setOnlyAlertOnce(true).setOngoing(true).setContentIntent(pending).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Live.running.compareAndSet(false,true)) return START_NOT_STICKY
        Live.skippedTests.clear()
        Live.stepId=""
        Live.feedbackKey=""
        Live.stop=false
        Live.message="Preparing camera checks"
        val nm=getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(NotificationChannel("bench","Test progress",NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(42,notification(Live.message),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            Live.running.set(false)
            Live.message="Foreground service blocked · ${e.javaClass.simpleName}"
            stopSelf()
            return START_NOT_STICKY
        }
        thread(name="bench") {
            val wake=getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"MiCam:Bench")
            try {
                wake.acquire(6*60*60*1000L)
                val j=Journal.open(this)
                Live.journal=j
                val v=Vault(this)
                val cameras=Cameras(v)
                val ids=cameras.chosen().joinToString(",") { it.getString("did") }
                if (intent?.action=="fresh") {
                    require(ids.isNotBlank()) { "Select the cameras first" }
                    j.fresh()
                    v.put("run_config",SettingsData.read(v,false).json().put("ids",ids))
                } else require(v.get("run_config")?.getString("ids")==ids) { "Restore the original camera selection or start a new run" }
                val cfg=SettingsData.read(v)
                Live.talkCamera=getSharedPreferences("bench_ui",0).getInt("talk_camera",1)
                Live.needs=activeNeeds(cfg.checkpoints,Live.talkCamera)
                v.put("run_config",v.get("run_config")!!.put("talk_camera",Live.talkCamera))
                Cues.start()
                val changed=AtomicBoolean(true)
                Hotspot(this) { changed.set(true) }.use { hot ->
                    val runner=Runner(this,j,cameras,hot,cfg,changed,intent?.getStringExtra("only").orEmpty()) {
                        nm.notify(42,notification(it))
                    }
                    runner.run()
                }
                Cues.finish()
                Live.message="Run finished · Review flagged gaps"
            } catch (_: Paused) { Live.message="Paused · Your checkpoints have been saved" }
            catch (e: Exception) {
                Live.message=Redact.text(e.message ?: e.javaClass.simpleName)
                runCatching { Live.journal?.record("run.error","FAILED",problem(e)) }
            } finally {
                Live.question=null
                Live.stepId=""
                Live.waitLabel=""
                if (wake.isHeld) wake.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                Live.running.set(false)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { Live.stop=true; super.onDestroy() }
}

class Paused : Exception()
class Skipped : Exception()
fun problem(e: Exception) = obj("cause" to when (e) {
    is SecurityException -> OS
    is UnsupportedOperationException -> APP
    else -> FAIL
}, "reason" to (e.message ?: e.javaClass.simpleName), "stack" to e.stackTraceToString().take(3500))

class Runner(val c: Context, val j: Journal, val cams: Cameras, val hot: Hotspot,
             val cfg: SettingsData, val changed: AtomicBoolean, val only: String,
             private val progress: (String)->Unit) {
    val v=cams.vault
    val cameras=cams.chosen().toMutableList()
    var key="T01.env"
    var readyAfter = v.get("cooldown")?.optLong("until") ?: 0L
    val route = mutableMapOf<String,Pair<String,String>>()
    val rdtReview=RdtReviewState(c.cacheDir)
    fun camera(n: Int) = cameras.getOrNull(n-1) ?: error("Camera $n has not been selected")
    var manualOffline=false
    var disputed=false
    private val initial=j.snapshot()
    fun needed(id: String):Boolean {
        if(!inScope(id,Live.talkCamera)) return false
        val row=initial[id]
        val rdtStep=Regex("""T16\.([12])\.(clip|rdt|read11|thumbnail_history|frame_fallback)""").matchEntire(id)
        if(rdtStep!=null) {
            val n=rdtStep.groupValues[1]
            val fallbackRow=initial["T16.$n.frame_fallback"]
            val fallback=fallbackRow?.state
            val auditMissing=fallbackRow==null || !JSONObject(fallbackRow.payload).has("similarity_audit_v1")
            if(only in listOf("", "rdt") && auditMissing &&
                rdtStep.groupValues[2] in setOf("clip","thumbnail_history","frame_fallback")) return true
            val fallbackNeeded=when(only) {
                "", "rdt" -> fallback!="PASS"
                "failed" -> fallback in setOf("FAILED","PARTIAL","SKIP")
                else -> false
            }
            // The prior release deleted temporary clips. Reacquire the single
            // RDT 1 source only when the new local comparison needs it.
            if(fallbackNeeded && rdtStep.groupValues[2] in setOf("clip","thumbnail_history")) return true
        }
        if(only=="rdt") return rdtStep!=null && row?.state!="PASS"
        if (only=="offline") return id.startsWith("T15.") || id=="T13.recovery"
        if (only.isEmpty() && id.endsWith(".rdt") && row!=null && !row.payload.contains("first_chunk_us")) return true
        if (only.isEmpty() && id.startsWith("T15.") && row?.state=="PASS" && !row.payload.contains("verified_reset")) return true
        return when(only) {
            "failed" -> row?.state in setOf("FAILED","PARTIAL","SKIP")
            "" -> row?.state!="PASS" || (id.endsWith(".rdt") && !row.payload.contains("preview_hex"))
            else -> id.startsWith("$only.")
        }
    }
    private var manual=false
    fun ensure() {
        if (Live.stop) throw Paused()
        if (key.take(3) in Live.skippedTests) throw Skipped()
    }
    fun trace(data: JSONObject) {
        j.record(key,"TRACE",data)
        Live.line("$key  ${Redact.clean(data)}")
    }
    fun pause(ms: Long) {
        val end=tick()+ms
        while(tick()<end) { ensure(); Thread.sleep((end-tick()).coerceIn(1,200)) }
    }
    fun countdown(seconds: Int, label: String, override: String = ""): Boolean {
        Live.endWait=false
        Live.waitLabel=override
        val end=tick()+seconds*1000L
        try {
            while (tick()<end) {
                Live.message="$key · $label · ${(end-tick()+999)/1000} s"
                if (override.isNotEmpty() && Live.endWait) { trace(obj("override" to label)); return false }
                pause(200)
            }
        } finally { Live.waitLabel="" }
        return true
    }
    fun ask(instructions: String, choices: List<String> = listOf("Done"), detect: (() -> Boolean)? = null): String {
        while (true) {
            ensure()
            manual=true
            val q=Question(instructions,choices+listOf("Retry","Skip"))
            j.record(key,"WAIT",obj("instructions" to instructions))
            Live.question=q
            if (detect==null || !detect()) Cues.action()
            progress("$key · Action needed")
            var reply=""
            try {
                while (reply.isEmpty()) {
                    ensure()
                    val a=Live.answers.poll(400,TimeUnit.MILLISECONDS)
                    if (a?.first==q.id) reply=a.second
                    if (detect!=null && reply.isEmpty() && detect()) reply="Detected"
                }
            } finally { Live.question=null }
            j.record(key,"RUNNING",obj("answer" to reply,"network" to hot.snapshot()))
            if (reply=="Skip") throw Skipped()
            if (reply!="Retry") progress("$key · Measuring")
            if (reply!="Retry") return reply
        }
    }
    fun step(id: String, block: () -> JSONObject) {
        if (!needed(id)) return
        if (Live.stop) throw Paused()
        key=id
        manual=false
        if (id.take(3) in Live.skippedTests) {
            j.record(id,"SKIP",obj("cause" to SKIP,"reason" to "Skipped remainder of ${id.take(3)}"))
            return
        }
        Live.stepId=id
        Live.meters=""
        if (!id.startsWith("T14.") && !id.startsWith("T15.")) { disputed=false; manualOffline=false }
        val label=Live.needs.find { it.id==id }?.label ?: id
        Live.message="$id · $label"
        progress(Live.message)
        j.record(key,"RUNNING",obj("measurement" to label))
        try {
            ensure()
            val result=if(id.startsWith("T13.") || id.startsWith("T14.") || id.startsWith("T15."))
                monitored(id,block) else block()
            ensure()
            if (disputed && !result.has("cause")) result.flag(SKIP,"Offline state was manually overridden with conflicting network evidence","Repeat with only the hotspot active.")
            val state=if(result.has("cause")) "PARTIAL" else "PASS"
            j.record(key,state,result)
            Live.line("$key  $state  ${Redact.clean(result)}")
        } catch (e: Paused) {
            j.record(key,"SKIP",obj("cause" to SKIP,"reason" to "Interrupted. Resume to repeat this measurement."))
            throw e
        } catch (_: Skipped) {
            j.record(key,"SKIP",obj("cause" to SKIP,"reason" to "Skipped by operator"))
        } catch (e: Exception) {
            j.record(key,"FAILED",problem(e))
            Live.line("$key  ${e.message}")
        } finally {
            if(manual) Live.feedbackKey=id
            Live.waitLabel=""
        }
    }
    private val nudges = ArrayDeque<Long>()
    fun checkMotor() {
        ensure()
        while (nudges.isNotEmpty() && tick()-nudges.first()>60000) nudges.removeFirst()
        if (nudges.size>=20) pause((60050L-(tick()-nudges.first())).coerceAtLeast(0))
        nudges.addLast(tick())
        while (nudges.size>20) nudges.removeFirst()
    }
    fun run() {
        try { runChecks() } finally {
            Live.thumbnail=null
            Live.fallbackThumbnail=null
            Live.thumbnailStamp=0
            Live.clip=null
            rdtReview.close()
        }
    }
    private fun runChecks() {
        j.record("run.error","PASS")
        step("T01.env") {
            val data=environment(hot)
            if (hot.points.isEmpty() || data.getJSONArray("decoders").length()==0)
                data.flag(OS,"Missing SoftAP interface or HEVC decoder","Enable the hotspot and check Nearby devices access.")
            data
        }
        step("T02.clear") {
            ask("Prevent a one-session conflict.\n1. Open Settings → Apps → Xiaomi Home.\n2. Tap Force stop and confirm.\n3. Return here with Hotspot on. Keep both lenses clear for paired movements. A short speaker tone will be announced.")
            // Discovery and authentication can run while the prior stream expires.
            readyAfter=maxOf(readyAfter,System.currentTimeMillis()+cfg.cool*1000L)
            v.put("cooldown",obj("until" to readyAfter))
            obj("confirmed" to true,"earliest_session_ms" to readyAfter)
        }
        if(only=="rdt") {
            val pending=cameras.any { v.get("volume-${it.did}")!=null || v.get("rollback-${it.did}")!=null }
            if(pending) ask("Pending LED or volume restoration will be deferred in read-only mode. Resume the normal suite to restore.",listOf("Continue read-only"))
            extras()
            return
        }
        for ((idx,d) in cameras.withIndex()) {
            if(v.get("volume-${d.did}")!=null) {
                key="T09.${idx+1}.restore"
                try { restoreVolume(d);j.record(key,"PASS") }
                catch(e:Exception) { j.record(key,"FAILED",problem(e)); Live.line("Speaker volume restoration pending") }
            }
            if (v.get("rollback-${d.did}") != null) {
                key = "T05.${idx+1}.restore"
                try { restore(d); j.record(key,"PASS") }
                catch (e: Exception) { j.record(key,"FAILED",problem(e)); Live.line("LED restoration pending for camera ${idx+1}") }
            }
        }

        if(only=="offline") {
            step("T13.recovery") { recoverLocal() }
            coldBoot()
            return
        }
        identityAndLan()
        mediaTests()
        offline()
        extras()
    }
}
fun JSONObject.flag(cause: String, why: String, path: String, missing: String? = null): JSONObject =
    put("cause",cause).put("reason",why).put("path",path).apply { if (missing!=null) put("missing",missing) }
