package dev.micam.bench

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.view.*
import android.webkit.*
import android.widget.*
import androidx.core.content.FileProvider
import bridge.Bridge
import dev.micam.network.Hotspot
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val blue=Color.rgb(25,67,148)
    private val ink=Color.rgb(20,40,62)
    private val teal=Color.rgb(0,106,96)
    private val muted=Color.rgb(82,102,125)
    private val pale=Color.rgb(232,240,250)
    private val handler=Handler(Looper.getMainLooper())
    private val vault by lazy { Vault(this) }
    private val cameras by lazy { Cameras(vault) }
    private val perms=arrayOf(Manifest.permission.POST_NOTIFICATIONS,Manifest.permission.NEARBY_WIFI_DEVICES)
    private lateinit var page: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var access: TextView
    private lateinit var net: TextView
    private lateinit var tally: TextView
    private lateinit var summary: TextView
    private lateinit var devices: LinearLayout
    private lateinit var manual: LinearLayout
    private lateinit var console: TextView
    private lateinit var progress: ProgressBar
    private lateinit var skipWait: Button
    private lateinit var setup: LinearLayout
    private lateinit var controls: LinearLayout
    private lateinit var stop: Button
    private lateinit var update: Button
    private lateinit var downloadBar: ProgressBar
    private var pendingZip: File?=null
    private var pendingApk: File?=null
    private var questionId=-1L
    private var lastRun=false
    private var refreshing=false
    private var lastNetwork=0L
    private var reviewed: Map<String,Event>?=null
    private val dp get() = resources.displayMetrics.density
    private fun Int.px()=(this*dp).toInt()
    private fun shape(color: Int, radius: Int=16)=GradientDrawable().apply {
        setColor(color);cornerRadius=radius.px().toFloat()
    }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun LinearLayout.add(v: View, height: Int=ViewGroup.LayoutParams.WRAP_CONTENT, margin: Int=4) {
        addView(v,LinearLayout.LayoutParams(-1,height).apply { topMargin=margin.px() })
    }
    private fun LinearLayout.label(s: String, size: Int=15, color: Int=ink, bold: Boolean=false): TextView {
        val t=TextView(this@MainActivity).apply {
            text=s;textSize=size.toFloat();setTextColor(color)
            if (bold) setTypeface(Typeface.DEFAULT,Typeface.BOLD)
            setLineSpacing(2.px().toFloat(),1f)
        }
        add(t)
        return t
    }
    private fun LinearLayout.action(s: String, primary: Boolean=false, f: ()->Unit): Button {
        val b=Button(this@MainActivity).apply {
            text=s;isAllCaps=false;textSize=15f
            background=shape(if(primary) blue else pale,12)
            setTextColor(if(primary) Color.WHITE else blue)
            setOnClickListener { try { f() } catch (e: Exception) { fail(e) } }
        }
        add(b,margin=8)
        return b
    }
    private fun card(title: String): LinearLayout {
        val v=column().apply {
            setPadding(17.px(),13.px(),17.px(),16.px())
            background=shape(Color.WHITE)
            label(title,18,ink,true)
        }
        page.add(v,margin=14)
        return v
    }
    private fun LinearLayout.field(label: String, value: String="", secret: Boolean=false): EditText {
        label(label,13,muted,true)
        val t=EditText(this@MainActivity).apply {
            textSize=15f
            setText(value)
            isSaveEnabled=false
            if (secret) {
                inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
        }
        add(t)
        return t
    }
    private fun fail(e: Exception) {
        val safe=if (e is org.json.JSONException || e is ClassCastException) "Check the JSON structure and required fields."
            else Redact.text(e.message ?: e.javaClass.simpleName).take(280)
        Toast.makeText(this,safe,Toast.LENGTH_LONG).show()
    }
    private fun work(f: ()->Unit) {
        thread {
            try { f() } catch (e: Exception) { runOnUiThread { if (!isDestroyed) fail(e) } }
        }
    }
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        page=column().apply { setPadding(18.px(),18.px(),18.px(),30.px()) }
        scroll=ScrollView(this).apply {
            setBackgroundColor(Color.rgb(241,245,250))
            addView(page)
            setOnApplyWindowInsetsListener { v,insets ->
                val b=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(b.left,b.top,b.right,b.bottom)
                insets
            }
        }
        setContentView(scroll)
        page.label("CAMERA LAB    /    INDIA   i2",12,teal,true)
        page.label("MiCamTestBench",27,ink,true)
        page.label("Android ${Build.VERSION.RELEASE}   ·   ${BuildConfig.VERSION_NAME}  #${BuildConfig.VERSION_CODE}   ·   arm64",13,muted)
        net=page.label("Finding hotspot…",14,teal,true)
        val live=card("Test session")
        status=live.label("",16,blue,true)
        progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=16 }
        live.add(progress,12.px(),12)
        tally=live.label("",14,muted)
        manual=column()
        live.add(manual)
        skipWait=live.action("End wait") { Live.endWait=true }
        stop=live.action("Pause after current operation") { Live.stop=true; Live.message="Pausing safely…" }
        controls=column()
        live.add(controls)
        controls.action("Start Tests & Benchmarks",true) { begin("fresh") }
        controls.action("Resume failed or remaining tests") { begin("resume") }
        controls.action("Re-run one test") {
            AlertDialog.Builder(this).setTitle("Select the test to repeat").setItems(tests.mapIndexed { i,s ->
                "${tid(i+1)}  $s"
            }.toTypedArray()) { _,i -> begin("resume",tid(i+1)) }.show()
        }
        setup=card("01   /   Prepare the phone")
        access=setup.label("",14,muted)
        setup.label("Notifications show progress. Nearby devices permits local probes on restricted Android 16 builds. The service holds a partial wake lock during testing.",14)
        setup.action("Grant notifications and nearby access") {
            requestPermissions(perms.filter { checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED }.toTypedArray(),10)
        }
        setup.action("Battery and background access") {
            val exempt=getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(packageName)
            startActivity(Intent(if (exempt) Settings.ACTION_APPLICATION_DETAILS_SETTINGS else Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,Uri.parse("package:$packageName")))
        }
        val auth=card("02   /   Connect cameras")
        auth.label("Enable the 2.4 GHz hotspot and mobile data. Keep both cameras paired. Select up to two cameras below.",14,muted)
        devices=column()
        auth.add(devices)
        auth.action("Sign in with Xiaomi",true) { idle(); login() }
        auth.action("Refresh i2 cameras") { idle(); work { cameras.refresh(); showCameras() } }
        auth.action("Paste or import JSON") { idle(); importDialog() }
        auth.action("Timing and RDT options") { idle(); options() }
        val review=card("03   /   Evidence")
        summary=review.label("",15,teal,true)
        review.action("Review gaps and limitations") {
            val j=Live.journal ?: return@action
            val ledger=Ledger(Live.needs,j.snapshot())
            val t=TextView(this).apply { text=ledger.markdown(); setPadding(34,24,34,24);setTextIsSelectable(true) }
            AlertDialog.Builder(this).setTitle("Flagged items · ${ledger.gaps.size}").setView(ScrollView(this).apply { addView(t) })
                .setPositiveButton("Close",null).show()
        }
        review.action("Export results as ZIP",true) { export(false) }
        review.action("Share report") { export(true) }
        review.action("Show or hide live telemetry") {
            console.visibility=if (console.visibility==View.VISIBLE) View.GONE else View.VISIBLE
        }
        console=review.label("",12,muted).apply { typeface=Typeface.MONOSPACE; visibility=View.GONE; setTextIsSelectable(true) }
        val tools=card("Release channel")
        tools.label(BuildConfig.GITHUB_REPOSITORY,14,muted)
        update=tools.action("Check for updates") { idle(); checkUpdate() }
        downloadBar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { visibility=View.GONE }
        tools.add(downloadBar)
        tools.label("Reports retain camera IDs, build details and local IPs. Review them before sharing.",13,muted)
        work {
            Live.journal=Journal.open(this)
            Live.needs=requirements(SettingsData.read(vault).checkpoints)
            showCameras()
        }
    }

    private fun idle() { check(!Live.running.get()) { "Pause the run first" } }
    private fun begin(action: String,only: String="") {
        idle()
        if (action=="resume" && vault.get("run_config")==null) { fail(IllegalStateException("Start a new run first"));return }
        if (cameras.chosen().isEmpty()) { scroll.smoothScrollTo(0,setup.top);fail(IllegalStateException("Select the paired cameras below"));return }
        if (perms.any { checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED }) {
            scroll.smoothScrollTo(0,setup.top)
            requestPermissions(perms,10)
            return
        }
        fun launch() {
            scroll.smoothScrollTo(0,0)
            startForegroundService(Intent(this,BenchService::class.java).setAction(action).putExtra("only",only))
        }
        if (action=="fresh" && Live.journal?.snapshot()?.isNotEmpty()==true)
            AlertDialog.Builder(this).setTitle("Start a new report?").setMessage("Export your current run first if you want to keep a shareable copy.")
                .setNegativeButton("Cancel",null).setPositiveButton("Start") { _,_ -> launch() }.show()
        else launch()
    }
    private fun showCameras() {
        val list=cameras.all()
        runOnUiThread {
            devices.removeAllViews()
            if (list.isEmpty()) devices.label("No cameras selected",14,muted)
            for (d in list) devices.add(CheckBox(this).apply {
                isChecked=d.optBoolean("selected")
                text="${d.optString("model","Imported camera")} · …${d.did.takeLast(5)}"
                setOnClickListener {
                    if (Live.running.get() || (isChecked && list.count { it.optBoolean("selected") }>=2)) {
                        isChecked=!isChecked
                    } else { d.put("selected",isChecked); cameras.select(list) }
                }
            })
        }
    }
    private fun refresh() {
        if (isFinishing||isDestroyed) return
        val running=Live.running.get()
        if (running!=lastRun) { lastRun=running; if (!running) work { showCameras() } }
        controls.visibility=if (running) View.GONE else View.VISIBLE
        stop.visibility=if (running) View.VISIBLE else View.GONE
        status.text=Live.message
        skipWait.visibility=if (running && Live.waitLabel.isNotEmpty()) View.VISIBLE else View.GONE
        skipWait.text=Live.waitLabel
        val q=Live.question
        val qid=q?.id ?: if (running) 1L else 0L
        if (qid!=questionId) {
            manual.removeAllViews()
            questionId=qid
            if (q!=null) {
                manual.label(q.text,16,ink,true)
                q.answers.forEachIndexed { i,choice ->
                    manual.action(choice,i==0) { Live.answers.offer(q.id to choice) }
                }
                scroll.post { scroll.smoothScrollTo(0,0) }
            } else if (running) manual.label("No user action required",15,teal,true)
        }
        val j=Live.journal
        if (j!=null) {
            val rows=j.snapshot()
            val needs=Live.needs
            val groups=needs.groupBy { it.id.take(3) }.values.map { g -> g.map { rows[it.id]?.state } }
            val done=groups.count { g -> g.all { it in listOf("PASS","FAILED","PARTIAL","SKIP") } }
            val failed=groups.count { g -> g.any { it=="FAILED"||it=="PARTIAL" } }
            val skipped=groups.count { g -> "SKIP" in g }
            progress.progress=done
            val end=if (running) System.currentTimeMillis() else rows.values.maxOfOrNull { it.stamp } ?: j.since
            val elapsed=(end-j.since).coerceAtLeast(0)/1000
            tally.text="$done / 16 complete  ·  ${16-done} remaining  ·  %02d:%02d:%02d\n$failed with failures  ·  $skipped with skips".format(elapsed/3600,elapsed/60%60,elapsed%60)
            if (reviewed!=rows) {
                reviewed=rows
                val ledger=Ledger(needs,rows)
                summary.text="${ledger.resolved} resolved   ·   ${ledger.gaps.size} flagged"
            }
        }
        if (console.visibility==View.VISIBLE) console.text=Live.console().takeLast(18000)
        if (tick()-lastNetwork>1600) {
            lastNetwork=tick()
            val a=Hotspot.scan().joinToString { "${it.name}   ${it.cidr}" }
            val caps=getSystemService(android.net.ConnectivityManager::class.java)!!
            val internet=caps.getNetworkCapabilities(caps.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true
            net.text="${a.ifBlank { "Hotspot not detected" }}   ·   ${if (internet) "Online" else "No validated internet"}"
            fun grant(perm: String)=if (checkSelfPermission(perm)==0) "granted" else "needed"
            val power=getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(packageName)
            val restricted=getSystemService(ActivityManager::class.java)!!.isBackgroundRestricted
            access.text="Notifications ${grant(perms[0])}  ·  Nearby ${grant(perms[1])}\nBattery ${if(power) "exempt" else "optimised"}  ·  Background ${if(restricted) "restricted" else "allowed"}\nWake lock ${grant(Manifest.permission.WAKE_LOCK)}"
        }
        handler.postDelayed({ refresh() },600)
    }
    override fun onResume() { super.onResume(); handler.removeCallbacksAndMessages(null); refresh() }
    override fun onPause() { handler.removeCallbacksAndMessages(null); super.onPause() }

    @SuppressLint("SetJavaScriptEnabled")
    private fun login() {
        val box=column()
        val view=WebView(this)
        val cookie=CookieManager.getInstance()
        val url="https://account.xiaomi.com/pass/serviceLogin?sid=xiaomiio"
        val dialog=Dialog(this)
        var submitted=false
        fun complete(manual: Boolean) {
            if (submitted) return
            val cookies=cookie.getCookie("https://account.xiaomi.com").orEmpty().split(";").associate {
                it.trim().substringBefore("=") to it.substringAfter("=","")
            }
            val user=cookies["userId"]
            val pass=cookies["passToken"]
            if (!user.isNullOrBlank() && !pass.isNullOrBlank()) {
                submitted=true
                dialog.dismiss()
                work { cameras.login(user,pass); showCameras() }
            } else if (manual) Toast.makeText(this,"Complete Xiaomi verification or import a service session.",Toast.LENGTH_LONG).show()
        }
        box.action("Finish Xiaomi sign-in") { complete(true) }
        box.addView(view,LinearLayout.LayoutParams(-1,0,1f))
        dialog.setContentView(box)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            view.stopLoading(); view.destroy()
            cookie.removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
        }
        view.settings.apply {
            javaScriptEnabled=true; domStorageEnabled=true
            allowFileAccess=false; allowContentAccess=false
            cacheMode=WebSettings.LOAD_NO_CACHE
            mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        view.webViewClient=object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView,request: WebResourceRequest): Boolean {
                val u=request.url
                return u.scheme!="https" || listOf(".xiaomi.com",".mi.com",".xiaomi.net").none { u.host?.endsWith(it)==true }
            }
            override fun onPageFinished(v: WebView,uri: String) { if(dialog.isShowing) complete(false) }
        }
        dialog.show()
        dialog.window?.setLayout(-1,-1)
        cookie.removeAllCookies { if (dialog.isShowing) view.loadUrl(url) }
    }
    private fun importDialog() {
        val box=column().apply { setPadding(36,16,36,0) }
        val text=box.field("Session JSON or devices array. Saved encrypted on this phone.",secret=true)
        AlertDialog.Builder(this).setTitle("Import credentials").setView(box)
            .setPositiveButton("Import") { _,_ ->
                val raw=text.text.toString(); text.text.clear()
                work { cameras.importData(raw);showCameras() }
            }.setNeutralButton("Choose file") { _,_ -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),21) }
            .setNegativeButton("Cancel",null).show()
    }
    private fun options() {
        val current=SettingsData.read(vault,false)
        val box=column().apply { setPadding(36,16,36,0) }
        val cool=box.field("Recycle wait (seconds)",current.cool.toString())
        val dual=box.field("Dual decode (seconds)",current.dual.toString())
        val warm=box.field("Offline soak (seconds)",current.warm.toString())
        val ttl=box.field("Ticket checkpoints in seconds, comma-separated",current.checkpoints.joinToString(","))
        val rdt=box.field("Optional RDT read query, e.g. {\"command\":6}",current.rdt)
        AlertDialog.Builder(this).setTitle("Options for the next new run").setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Cancel",null).setPositiveButton("Save") { _,_ ->
                try {
                    val times=ttl.text.split(',').map { it.trim().toInt() }.distinct().sorted()
                    require(times.size in 1..16 && times.all { it in 1..7200 })
                    val s=SettingsData(cool.text.toString().toInt(),dual.text.toString().toInt(),warm.text.toString().toInt(),times,rdt.text.toString())
                    require(s.cool in 0..300 && s.dual in 5..3600 && s.warm in 5..7200)
                    if (s.rdt.isNotBlank()) require(JSONObject(s.rdt).getInt("command") in listOf(6,11))
                    vault.put("config",s.json())
                } catch (_: Exception) { Toast.makeText(this,"Invalid duration or query. Settings unchanged.",Toast.LENGTH_LONG).show() }
            }.show()
    }

    private fun uri(file: File)=FileProvider.getUriForFile(this,"$packageName.files",file)
    private fun export(share: Boolean) = work {
        val f=exportZip(this,Journal.open(this),Live.needs)
        runOnUiThread {
            if (share) startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                .putExtra(Intent.EXTRA_STREAM,uri(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"Share report"))
            else {
                pendingZip=f
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip")
                    .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,f.name),22)
            }
        }
    }
    private fun checkUpdate() {
        if (refreshing) return
        refreshing=true
        update.text="Checking GitHub…"
        work {
            try {
                val updater=Updater(this)
                val release=updater.latest()
                runOnUiThread {
                    if (release==null) Toast.makeText(this,"Already up to date",Toast.LENGTH_SHORT).show()
                    else AlertDialog.Builder(this).setTitle("MiCamTestBench ${release.tag}").setMessage(release.notes.take(4000))
                        .setNegativeButton("Later",null).setPositiveButton("Download") { _,_ ->
                            downloadBar.visibility=View.VISIBLE
                            update.isEnabled=false
                            work {
                                try {
                                    val file=updater.download(release) { p -> runOnUiThread { downloadBar.progress=p } }
                                    runOnUiThread { pendingApk=file;install() }
                                } finally { runOnUiThread { update.isEnabled=true; downloadBar.visibility=View.GONE } }
                            }
                        }.show()
                }
            } finally { runOnUiThread { refreshing=false; update.text="Check for updates" } }
        }
    }
    private fun install() {
        val file=pendingApk ?: return
        if (!packageManager.canRequestPackageInstalls()) {
            startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:$packageName")),23)
            return
        }
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri(file),"application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if (requestCode==10) work {
            val denied=perms.filter { checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED }
            val j=Journal.open(this)
            if (denied.isNotEmpty()) {
                j.record("T01.permissions","FAILED",obj("cause" to OS,
                    "missing" to "LAN and foreground progress permission readiness",
                    "reason" to "Setup grants declined · ${denied.joinToString()}"))
            } else if (j.snapshot().containsKey("T01.permissions")) j.record("T01.permissions","PASS")
        }
    }
    @Deprecated("Activity result callback")
    override fun onActivityResult(requestCode: Int,resultCode: Int,data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode==23 && packageManager.canRequestPackageInstalls()) { install(); return }
        if (resultCode!=RESULT_OK) return
        val target=data?.data ?: return
        when(requestCode) {
            21 -> work {
                val raw=contentResolver.openInputStream(target)!!.use { String(it.readNBytes(1_000_001)) }
                cameras.importData(raw);showCameras()
            }
            22 -> pendingZip?.let { f -> work {
                contentResolver.openOutputStream(target)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                runOnUiThread { Toast.makeText(this,"Report saved",Toast.LENGTH_SHORT).show() }
            } }
        }
    }
}
