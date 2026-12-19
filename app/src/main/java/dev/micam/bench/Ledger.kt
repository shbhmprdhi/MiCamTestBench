package dev.micam.bench

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val OS = "ANDROID_OS_LIMITATION"
const val APP = "APP_TESTBENCH_LIMITATION"
const val FW = "CAMERA_OR_FIRMWARE_LIMITATION"
const val FAIL = "TEST_FAILED_OR_TIMED_OUT"
const val SKIP = "USER_SKIPPED_OR_INCOMPLETE"
const val EXT = "EXTERNAL_MANUAL_CHECK_REQUIRED"
val tests = listOf("Device environment", "Clear existing session", "Cloud identity", "LAN discovery",
    "Local miIO", "Transport matrix", "HEVC subtypes", "Audio format", "Two-way audio",
    "Pan and tilt", "Dual hardware decode", "Session limits", "Warm offline", "Offline ticket reuse",
    "Offline cold boot", "Device info and RDT")
fun tid(i: Int) = "T" + i.toString().padStart(2, '0')
val impacts = listOf("Decoder, audio and interface selection", "Session handoff delay", "Model and cloud routing",
    "Discovery and port binding", "Offline controls", "LAN transport preference", "Stream quality and GOP cache",
    "Audio decoder selection", "Talkback format", "Closed-loop PTZ calibration", "Concurrent decoder budget",
    "Reconnect policy", "Offline continuity", "Ticket refresh policy", "Cold-start fallback", "Storage browser design")

data class Need(val id: String, val label: String, val path: String = "Repeat this measurement on both paired units. Inspect the last event for the step before choosing a production default.")
fun inScope(id:String, camera:Int):Boolean {
    val match=Regex("""T09\.(1|2)\.(talk|voice)""").matchEntire(id) ?: return true
    return camera==0 || match.groupValues[1].toInt()==camera
}
fun activeNeeds(checks:List<Int>,camera:Int)=requirements(checks).filter { inScope(it.id,camera) }

fun requirements(checks: List<Int>) = buildList {
    fun need(id: String, label: String) { add(Need(id, label)) }
    need("T16.plugin","Official 029b06 plugin command evidence")
    need("T01.env","SoftAP route, HEVC decoders, low latency, AEC and NS")
    need("T02.clear","Xiaomi Home stopped and recycle wait acknowledged")
    for (n in 1..2) {
        fun cam(i: Int, sub: String, label: String) = need("${tid(i)}.$n.$sub", "Camera $n · $label")
        cam(3,"identity","Exact cloud model, firmware, DID, MAC and last IP")
        cam(3,"spec","Model-specific MIoT services and property identifiers")
        cam(3,"ticket","Vendor, P2P identifier and signed ticket shape")
        for (kind in listOf("miio","cs2")) for (mode in listOf("broadcast","unicast"))
            cam(4,"$kind.$mode","$kind $mode reply, source port, RTT and header")
        cam(5,"info","miIO.info hardware, firmware, MCU and RSSI")
        cam(5,"properties","Camera, image, light, speaker, AI, tracking and P2P values")
        cam(5,"write","Verified indicator toggle and restoration")
        for (p in listOf("udp","tcp")) cam(6,p,"Direct CS2 $p handshake, latency and media continuity")
        for (q in 0..5) cam(7,"q$q","Subtype $q dimensions, profile, level, FPS, bitrate, GOP and TTFF")
        cam(7,"resolutions","Extended 0x102 profile and bitrate sweep")
        cam(7,"2k","Verified 2304 × 1296 subtype")
        cam(8,"format","Advertised audio compared with measured frame rate, size and codec")
        cam(9,"siren","Three-second alarm clarity and volume restoration")
        cam(9,"voice","Live PCMA8 voice and camera listening")
        cam(9,"talk","Full duplex, speaker quality, fallback sweep and audio after stop")
        cam(10,"idle","miIO motor object, array and available MIoT actions with CS2 closed")
        cam(10,"miio","miIO motor object, array and available MIoT actions while streaming")
        for (p in listOf("miss")) cam(10,p,"$p paired axis motion, coordinates, ACK, start/stop and asymmetry")
        cam(16,"device","Full 0x110 device response")
        cam(16,"read11","RDT 11 event query status and length")
        cam(16,"rdt","Encrypted RDT channel readiness and response framing")
    }
    for(n in 1..2) {
        need("T10.$n.preset","Camera $n · coordinate feedback and bounded preset return")
        need("T16.$n.clip","Camera $n · complete recording, integrity and playback")
        need("T16.$n.thumbnail_history","Camera $n · two historical RDT 5 JPEGs and operator comparison")
        need("T16.$n.frame_fallback","Camera $n · local Android sync frame, JPEG size and comparison")
    }
    need("T11.single","Visible single-camera preview")
    need("T11.preview","Visible simultaneous camera preview")
    need("T13.recovery","Cached local startup and forced disconnect recovery")
    need("T11.dual","Simultaneous 2K hardware decoding, queue, stalls, CPU, RAM and thermal changes")
    for (k in listOf("clean","hard","second")) need("T12.$k","Session behavior · $k")
    need("T13.warm","Two online 2K streams across internet loss and reboot indicators")
    checks.forEach { need("T14.$it","Offline ticket reconnect at $it seconds after close") }
    for (k in listOf("rejoin","info","motor","write","search","cached"))
        need("T15.$k","Camera 1 after offline power cycle · $k")
}

class Ledger(val needs: List<Need>, val rows: Map<String,Event>) {
    val gaps = mutableListOf<JSONObject>()
    val results = JSONObject()
    var resolved = 0
    private fun gap(id: String, test: String, category: String, missing: String, why: String, impact: String, path: String, status: String = "UNRESOLVED") {
        gaps += obj("gap_id" to id, "related_test_id" to test, "classification" to category, "status" to status,
            "missing_information" to missing, "reason_and_evidence" to why, "main_project_impact" to impact,
            "recommended_resolution_path" to path)
    }
    init {
        for (i in 1..16) {
            val id = tid(i)
            val group = needs.filter { it.id.startsWith("$id.") }
            val detail = JSONObject()
            var good = 0
            for (need in group) {
                val row = rows[need.id]
                val data = JSONObject(row?.payload ?: "{}")
                val status = when (row?.state) {
                    "PASS" -> "RESOLVED"
                    "PARTIAL" -> "PARTIALLY_RESOLVED"
                    else -> "UNRESOLVED"
                }
                detail.put(need.id, obj("requirement" to need.label,"status" to status,
                    "state" to (row?.state ?: "PENDING"),
                    "measured_build" to (data.optJSONObject("_build") ?: if(row==null) "pending" else "legacy_unknown"),
                    "evidence" to data))
                if (status == "RESOLVED") { good++; resolved++; continue }
                val reason = data.optString("reason",row?.state ?: "No observation recorded")
                gap(need.id,id,data.optString("cause",SKIP),data.optString("missing",need.label),
                    "$reason · ${row?.seq?.let { "event $it" } ?: "pending"}",impacts[i-1],data.optString("path",need.path),status)
            }
            val state = when {
                good == group.size -> "RESOLVED"
                good > 0 || group.any { rows[it.id]?.state == "PARTIAL" } -> "PARTIALLY_RESOLVED"
                else -> "UNRESOLVED"
            }
            results.put(id,obj("name" to tests[i-1],"status" to state,"measurements" to detail))
        }
        gap("EXT_SD","T15",EXT,"Diagnosis log, kernel/board, MP4 vs 128 MiB BIN layout, clip codec and bitrate",
            "The camera owns the microSD filesystem.","Storage parser and recording budget",
            "Power down, mount the card read-only via PC or OTG, inspect /log/diagnosis.txt and /MIJIA_RECORD_VIDEO/YYYYMMDDHH/ and analyse a clip.")
        gap("RDT_IDS","T16",APP,"RDT 2–4, 7–10 and additional model-specific operations",
            "Disabled. Empty requests cannot establish semantics or safety.","Safe SD access",
            "Use static firmware or official-client evidence before considering any future command.")
        gap("EXT_RDT","T16",APP,"Exact 029b06 calendar, thumbnail, seek and 1x/4x/16x JSON keys",
            "A channel response cannot establish the model-specific schema.","SD playback protocol",
            "Validate the matching MIoT plugin command definitions against your camera and a known recording.")
        gap("EXT_ISOLATION","T04",EXT,"PixelOS client-to-client isolation","The phone only measures its own path.",
            "Direct TV and desktop connections","Check the recorded camera addresses from a second hotspot client. Use the phone as hub if isolated.")
        gap("OS_SMB","T01",OS,"Stock SMBv1 hosting on TCP 445","Privileged port hosting is unavailable to this unrooted test configuration.",
            "NAS archive destination","Use an isolated NAS or record local streams on the phone.")
        gap("EXT_PCB","T03",EXT,"T31x vs SSC3xx, SPI NOR, Wi-Fi IC, MJA1 presence and UART pads",
            "Network identifiers cannot prove board components.","Custom firmware feasibility",
            "Consult verified board documentation or obtain a qualified physical inspection if required.")
        if (rows["T13.warm"]?.state=="PASS") {
            gap("WARM_BOOT_CAUSE","T13",EXT,"Internal watchdog and reboot history",
                "Local frame continuity and camera clocks detect interruptions but cannot establish internal reboot causes.",
                "Offline watchdog mitigation","Compare the soak timeline with the camera boot and diagnostic log.","PARTIALLY_RESOLVED")
        }
        if (rows["T11.dual"]?.state=="PASS") {
            gap("RADIO_LOSS","T11",OS,"Exact over-the-air packet loss before transport recovery",
                "CS2 reports reorder, discard and sequence gaps. Retransmitted packets can conceal radio loss.",
                "Adaptive buffering thresholds","Use application-level gap measurements or a controlled access point with radio counters.","PARTIALLY_RESOLVED")
        }
        rows.filter { (k,e) -> !k.startsWith("best/") && !Regex("""T16\.[12]\.(matrix|thumbnail|read1)""").matches(k) && !Regex("""T09\.[12]\.(talk|voice)""").matches(k) && needs.none { it.id==k } && e.state in setOf("FAILED","PARTIAL","SKIP","RUNNING","WAIT") }
            .forEach { (k,e) ->
                val data = JSONObject(e.payload)
                gap(k,k.take(3),data.optString("cause",SKIP),data.optString("missing",k),
                    data.optString("reason",e.state)+" · event ${e.seq}", "Run completeness","Resolve the recorded condition and resume the affected test.")
            }
    }
    private fun coverage()=JSONArray(listOf(1,5,6,11).map { cmd ->
        val key=mapOf(1 to "clip",5 to "thumbnail_history",6 to "rdt",11 to "read11").getValue(cmd)
        obj("command" to cmd,"operation" to key,
            "cameras" to JSONArray((1..2).map { n ->
                val row=rows["T16.$n.$key"]
                obj("camera" to n,"state" to (row?.state ?: "PENDING"),
                    "evidence" to row?.let { JSONObject(it.payload) },
                    "header_sample" to if(cmd==1) rows["T16.$n.read1"]?.let { JSONObject(it.payload) } else null)
            }))
    })
    fun summary() = obj("tests" to results,"rdt_command_coverage" to coverage(),
        "rdt_disabled_commands" to JSONArray(listOf(2,3,4,7,8,9,10)),
        "legacy_rdt_evidence" to JSONArray(rows.filter { (k,_) -> Regex("""T16\.[12]\.(matrix|thumbnail|read1)""").matches(k) }.values.map { it.json() }),
        "best_previous_evidence" to JSONArray(rows.filter { it.key.startsWith("best/") && rows[it.value.key]?.seq!=it.value.seq }.values.map { it.json() }),
        "talkback_scope" to JSONArray(needs.filter { it.id.endsWith(".voice") }.map { it.id }),
        "operator_feedback" to JSONArray(rows.values.filter { it.state=="NOTE" }.map { it.json() }), "unresolved_gaps_and_limitations" to JSONArray(gaps),
        "main_project_readiness" to obj("resolved_requirements" to resolved,"baseline_requirements" to needs.size,
            "flagged" to gaps.size,"review_required" to gaps.isNotEmpty(),"status" to if (resolved==needs.size) "EXTERNAL_CHECKS_PENDING" else "INCOMPLETE"))
    fun markdown() = buildString {
        appendLine("# Gaps and limitations\n")
        gaps.groupBy { it.getString("classification") }.forEach { (category, entries) ->
            appendLine("## $category\n")
            for (g in entries) {
                appendLine("### ${g.getString("gap_id")} · ${g.getString("related_test_id")} · ${g.getString("status")}\n")
                for (k in listOf("missing_information","reason_and_evidence","main_project_impact","recommended_resolution_path"))
                    appendLine("- **${k.replace('_',' ')}** — ${g.getString(k).replace('\n',' ')}")
                appendLine()
            }
        }
    }
}

fun exportZip(c: Context, j: Journal, needs: List<Need>): File = synchronized(j) {
    val ledger = Ledger(needs,j.snapshot())
    val env = j.last["T01.env"]?.let { JSONObject(it.payload) } ?: obj("status" to "T01 incomplete")
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val out = File(c.cacheDir,"reports/MiCamTestBench_Report_$stamp.zip")
    out.parentFile!!.mkdirs()
    writeArchive(out,ledger,j.run,env,j.log)
    out
}

fun writeArchive(out: File, ledger: Ledger, run: String, env: JSONObject, log: File) {
    ZipOutputStream(out.outputStream().buffered()).use { zip ->
        fun entry(name: String, s: String) {
            zip.putNextEntry(ZipEntry(name)); zip.write(s.toByteArray()); zip.closeEntry()
        }
        val plugin=ledger.rows["T16.plugin"]?.let { JSONObject(it.payload) }
        entry("rdt_plugin_findings.txt",plugin?.optJSONArray("snippets")?.let { lines ->
            (0 until lines.length()).joinToString("\n\n") { lines.getString(it) }
        } ?: plugin?.toString(2) ?: "T16.plugin pending")
        entry("summary.json",ledger.summary().put("run_id",run).toString(2))
        entry("GAPS_AND_LIMITATIONS.md",ledger.markdown())
        entry("device_env.json",env.put("version",BuildConfig.VERSION_NAME).put("commit_sha",BuildConfig.COMMIT_SHA).toString(2))
        zip.putNextEntry(ZipEntry("events.jsonl"))
        if (log.exists()) log.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }
}
