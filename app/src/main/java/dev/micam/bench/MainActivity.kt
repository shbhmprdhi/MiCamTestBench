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
    private lateinit var viewer:LinearLayout
    private var previewSize=0
    private var playback:VideoView?=null
    private fun updateViewer() {
        val count=Live.previewCount
        if(count==previewSize) return
        previewSize=count
        viewer.removeAllViews()
        for(i in 1..count) {
            val surface=SurfaceView(this)
            surface.holder.addCallback(object:SurfaceHolder.Callback {
                override fun surfaceCreated(h:SurfaceHolder) {Live.surfaces[i]=h.surface}
                override fun surfaceDestroyed(h:SurfaceHolder) {Live.surfaces.remove(i,h.surface)}
                override fun surfaceChanged(h:SurfaceHolder,format:Int,w:Int,height:Int) {Live.surfaces[i]=h.surface}
            })
            viewer.add(surface,((resources.displayMetrics.widthPixels-72.px())*9/16).coerceAtLeast(100.px()))
        }
        if(count>0) scroll.smoothScrollTo(0,0)
    }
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
    private lateinit var live:LinearLayout
    private lateinit var auth:LinearLayout
    private lateinit var review:LinearLayout
    private lateinit var tools:LinearLayout
    private lateinit var telemetry:LinearLayout
    private lateinit var upstream:TextView
    private lateinit var gear:Button
    private lateinit var chip:Button
    private lateinit var hero:Button
    private lateinit var fresh:Button
    private lateinit var last:Button
    private lateinit var note:TextView
    private lateinit var meters:TextView
    private lateinit var stats:LinearLayout
    private var voiceLabel:TextView?=null
    private var sheet:Dialog?=null
    private var connected=false
    private var hasRun=false
    private var resume=false
    private var results=false
    private lateinit var skipTest:Button
    private lateinit var feedback:Button
    private lateinit var talkChoice:Button
    private val prefs by lazy { getSharedPreferences("bench_ui",0) }
    private val targets=arrayOf("Both cameras","Camera 1","Camera 2")
    private var wasRunning=false
    private fun feedbackDialog(id:String) {
        val journal=Live.journal ?: return
        val run=journal.run
        val key="$id.feedback"
        val saved=journal.snapshot()[key]?.let { JSONObject(it.payload).optString("note") }.orEmpty()
        val body=column().apply { setPadding(36,20,36,12) }
        body.label("Optional · Included in the report. Leave out sensitive details.",14,muted)
        val input=body.field("What did you see or hear?",saved).apply {
            setSingleLine(false)
            minLines=3
            maxLines=7
            gravity=Gravity.TOP
            filters=arrayOf(android.text.InputFilter.LengthFilter(1200))
        }
        AlertDialog.Builder(this).setTitle("Feedback · $id").setView(body)
            .setNegativeButton("Cancel",null).setPositiveButton("Save note") { _,_ ->
                val value=input.text.toString().trim()
                work {
                    synchronized(journal) {
                        check(run==journal.run) { "Run changed while editing" }
                        journal.record(key,"NOTE",obj("measurement" to id,"note" to value))
                    }
                    runOnUiThread { Toast.makeText(this,"Feedback saved",Toast.LENGTH_SHORT).show() }
                }
            }.show()
    }
    private var available=false
    private var checked=false
    private fun View.show(value:Boolean) { visibility=if(value) View.VISIBLE else View.GONE }
    private fun row()=column().apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
    private fun LinearLayout.cell(v:View) {
        addView(v,LinearLayout.LayoutParams(0,-2,1f).apply { marginEnd=4.px();marginStart=4.px() })
    }
    private fun pill(title:String,tint:Int,bg:Int)=TextView(this).apply {
        text=title; textSize=13f; setTextColor(tint); gravity=Gravity.CENTER
        setTypeface(Typeface.DEFAULT,Typeface.BOLD)
        setPadding(6.px(),12.px(),6.px(),12.px());background=shape(bg,14)
    }
    private fun settings() {
        if(sheet!=null) return
        val dialog=Dialog(this)
        sheet=dialog
        val body=column().apply { setPadding(14.px(),14.px(),14.px(),36.px());background=shape(Color.rgb(241,245,250),24) }
        val head=row()
        head.cell(pill("Setup & updates",ink,Color.TRANSPARENT))
        head.action("Close") { dialog.dismiss() }.layoutParams=LinearLayout.LayoutParams(95.px(),-2)
        body.add(head)
        val cards=listOf(setup,auth,tools)
        cards.forEach { page.removeView(it); body.add(it,margin=12);it.show(true) }
        dialog.setContentView(ScrollView(this).apply { addView(body) })
        dialog.window?.apply { setGravity(Gravity.BOTTOM);addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setBackgroundDrawableResource(android.R.color.transparent) }
        dialog.setOnDismissListener {
            cards.forEach { body.removeView(it);page.add(it,margin=12);it.show(false) }
            sheet=null
        }
        dialog.show()
        dialog.window?.setLayout(-1,(resources.displayMetrics.heightPixels*0.87).toInt())
    }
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
        window.insetsController?.setSystemBarsAppearance(
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        val top=row()
        val title=column()
        title.label("CAMERA LAB   /   INDIA i2     v${BuildConfig.VERSION_NAME}  #${BuildConfig.VERSION_CODE}",11,teal,true)
        title.label("MiCamTestBench",23,ink,true)
        top.cell(title)
        gear=top.action("⚙") { settings() }.apply {
            contentDescription="Setup and updates";textSize=24f
            layoutParams=LinearLayout.LayoutParams(64.px(),54.px())
        }
        page.add(top)
        val network=row()
        net=pill("Hotspot",teal,pale)
        upstream=pill("Mobile data",blue,pale)
        network.cell(net);network.cell(upstream)
        page.add(network,margin=16)
        chip=page.action("Checking cameras") { settings() }
        chip.background=shape(Color.WHITE,28)
        note=page.label("",14,muted).apply { gravity=Gravity.CENTER }
        live=card("Test progress")
        status=live.label("",16,blue,true)
        progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=16 }
        live.add(progress,12.px(),12)
        tally=live.label("",14,muted)
        viewer=column()
        live.add(viewer)
        manual=column()
        live.add(manual)
        skipWait=live.action("End wait") { Live.endWait=true }
        val actions=row()
        skipTest=actions.action("Skip test") { Live.skipTest(skipTest.tag as? String ?: "") }
        stop=actions.action("Pause") { Live.stop=true; Live.message="Pausing safely…" }
        actions.removeAllViews()
        actions.cell(skipTest)
        actions.cell(stop)
        live.add(actions,margin=10)
        feedback=live.action("Add feedback") { feedbackDialog(feedback.tag as String) }
        volumeControlStream=android.media.AudioManager.STREAM_MUSIC
        meters=live.label("",14,teal,true)
        controls=column().apply { gravity=Gravity.CENTER_HORIZONTAL }
        page.add(controls,margin=15)
        hero=controls.action("Start Tests & Benchmarks",true) { if(resume) begin("resume") else begin("fresh") }
        hero.apply {
            val size=minOf(226.px(),resources.displayMetrics.widthPixels-64.px())
            layoutParams=LinearLayout.LayoutParams(size,size).apply { topMargin=48.px();bottomMargin=44.px() }
            textSize=18f;setPadding(20.px(),8.px(),20.px(),8.px())
            background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(Color.rgb(35,91,198),blue)).apply { shape=GradientDrawable.OVAL }
            elevation=8.px().toFloat()
        }
        fresh=controls.action("Start Fresh") { begin("fresh") }
        last=controls.action("Export Last Report") { export(false) }
        controls.action("Review last run") { results=true }
        val single=controls.action("Re-run one test") {
            AlertDialog.Builder(this).setTitle("Select the test to repeat").setItems(tests.mapIndexed { i,s ->
                "${tid(i+1)}  $s"
            }.toTypedArray()) { _,i -> begin("resume",tid(i+1)) }.show()
        }
        controls.removeView(single)
        setup=card("01   /   Prepare the phone")
        access=setup.label("",14,muted)
        setup.label("Notifications show progress. Nearby devices permits local probes on restricted Android 16 builds. The service holds a partial wake lock during testing.",14)
        setup.action("Grant notifications and nearby access") {
            val needed=perms.filter { checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED }
            if(needed.isNotEmpty()) requestPermissions(needed.toTypedArray(),10)
            else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))
        }
        setup.action("Battery and background access") {
            val exempt=getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(packageName)
            startActivity(Intent(if (exempt) Settings.ACTION_APPLICATION_DETAILS_SETTINGS else Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,Uri.parse("package:$packageName")))
        }
        auth=card("02   /   Connect cameras")
        auth.label("Enable the 2.4 GHz hotspot and mobile data. Keep both cameras paired. Select up to two cameras below.",14,muted)
        devices=column()
        auth.add(devices)
        auth.action("Sign in with Xiaomi",true) { idle(); login() }
        auth.action("Refresh i2 cameras") { idle(); work { cameras.refresh(); showCameras() } }
        auth.action("Paste or import JSON") { idle(); importDialog() }
        auth.action("Timing and RDT options") { idle(); options() }
        review=card("Benchmark results")
        stats=row()
        review.add(stats,margin=12)
        summary=review.label("",15,teal,true)
        review.action("Review gaps and limitations") {
            val j=Live.journal ?: return@action
            val ledger=Ledger(Live.needs,j.snapshot())
            val t=TextView(this).apply { text=ledger.markdown(); setPadding(34,24,34,24);setTextIsSelectable(true) }
            AlertDialog.Builder(this).setTitle("Flagged items · ${ledger.gaps.size}").setView(ScrollView(this).apply { addView(t) })
                .setPositiveButton("Close",null).show()
        }
        review.action("Add or edit test feedback") {
            val rows=Live.journal?.snapshot().orEmpty()
            val steps=Live.needs.filter { it.id in rows }
            AlertDialog.Builder(this).setTitle("Choose a measurement")
                .setItems(steps.map { "${it.id} · ${it.label}" }.toTypedArray()) { _,i -> feedbackDialog(steps[i].id) }.show()
        }
        review.action("Export results as ZIP",true) { export(false) }
        review.action("Share report") { export(true) }
        review.action("Re-run Failed / Skipped Only") { begin("resume","failed") }
        review.action("Resume remaining & failed") { begin("resume") }
        review.action("Back to home") { results=false }
        telemetry=column()
        page.add(telemetry)
        telemetry.action("Live telemetry     ▾") {
            console.visibility=if (console.visibility==View.VISIBLE) View.GONE else View.VISIBLE
        }
        console=telemetry.label("",12,muted).apply { typeface=Typeface.MONOSPACE; visibility=View.GONE; setTextIsSelectable(true) }
        tools=card("Test controls & updates")
        talkChoice=tools.action("Two-way talk") {
            idle()
            AlertDialog.Builder(this).setTitle("Two-way talk · T09")
                .setSingleChoiceItems(targets,prefs.getInt("talk_camera",1)) { dialog,i ->
                    prefs.edit().putInt("talk_camera",i).apply()
                    dialog.dismiss()
                }.show()
        }
        tools.label("Affects tone and live voice on the next run or resume. The separate alarm is still individually confirmed.",13,muted)
        tools.action("Preview action chime") { Cues.action() }
        tools.label("Chimes use media volume and the active audio output.",13,muted)
        tools.add(single)
        tools.action("Local only · Recovery and cold boot") { idle();begin("resume","offline") }
        tools.action("RDT 1, 5, 6, 11 · Resume safe checks") { idle();begin("resume","rdt") }
        tools.label(BuildConfig.GITHUB_REPOSITORY,14,muted)
        update=tools.action("Check for updates") { idle(); checkUpdate() }
        downloadBar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { visibility=View.GONE }
        tools.add(downloadBar)
        tools.label("Reports retain camera IDs, build details and local IPs. Review them before sharing.",13,muted)
        work {
            Live.journal=Journal.open(this)
            if(!Live.running.get()) Live.needs=activeNeeds(SettingsData.read(vault).checkpoints,
                vault.get("run_config")?.optInt("talk_camera",0) ?: 1)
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
            sheet?.dismiss()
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
        val active=vault.get("auth")!=null || list.any { it.optString("token").isNotBlank() }
        val saved=vault.get("run_config")!=null
        runOnUiThread {
            hasRun=saved
            val selected=list.filter { it.optBoolean("selected") }
            connected=active && selected.isNotEmpty()
            chip.text="✓  ${selected.size}× ${selected.map { it.optString("model","camera") }.distinct().joinToString()} ready"
            devices.removeAllViews()
            if (list.isEmpty()) devices.label("No cameras selected",14,muted)
            for (d in list) devices.add(CheckBox(this).apply {
                isChecked=d.optBoolean("selected")
                text="${d.optString("model","Imported camera")} · …${d.did.takeLast(5)}"
                setOnClickListener {
                    if (Live.running.get() || (isChecked && list.count { it.optBoolean("selected") }>=2)) {
                        isChecked=!isChecked
                    } else { d.put("selected",isChecked); cameras.select(list);work { showCameras() } }
                }
            })
        }
    }
    private fun refresh() {
        if (isFinishing||isDestroyed) return
        val running=Live.running.get()
        if(running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val test=Live.stepId.take(3)
        skipTest.tag=test
        skipTest.isEnabled=test.length==3 && test !in Live.skippedTests
        skipTest.text=if(test in Live.skippedTests) "Skipping $test…" else "Skip test $test"
        val previous=Live.feedbackKey
        feedback.show(previous.isNotEmpty())
        feedback.tag=previous
        feedback.text="Add feedback · $previous"
        talkChoice.text="Two-way talk · ${targets[prefs.getInt("talk_camera",1)]}"
        talkChoice.isEnabled=!running
        if (running!=wasRunning) {
            wasRunning=running
            results=!running && Live.message.startsWith("Run finished")
            console.show(false)
            if (!running) work { showCameras() }
            scroll.smoothScrollTo(0,0)
        }
        val power=getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(packageName)
        val restricted=getSystemService(ActivityManager::class.java)!!.isBackgroundRestricted
        val prepared=power && !restricted && (perms.toList()+Manifest.permission.WAKE_LOCK).all { checkSelfPermission(it)==0 }
        val home=!running && prepared && connected
        live.show(running)
        updateViewer()
        chip.show(home && !results)
        controls.show(home && !results)
        telemetry.show(running || home && results)
        review.show(home && results)
        if(sheet==null) {
            setup.show(!running && !prepared)
            auth.show(!running && prepared && !connected)
            tools.show(false)
        }
        gear.text=if(available) "⚙•" else "⚙"
        note.show(!running && !results)
        note.text=when {
            !prepared -> "Step 1 of 2 · Prepare phone"
            !connected -> "Step 2 of 2 · Select cameras"
            Live.message.startsWith("Run finished") || Live.message=="Ready for setup" -> if(hasRun) "Previous session saved on this phone" else "16 tests · Setup available in ⚙"
            else -> Live.message
        }
        meters.text=Live.meters
        meters.show(Live.meters.isNotBlank())
        stop.visibility=if (running) View.VISIBLE else View.GONE
        status.text=Live.message
        skipWait.visibility=if (running && Live.waitLabel.isNotEmpty()) View.VISIBLE else View.GONE
        skipWait.text=Live.waitLabel
        val q=Live.question
        val qid=q?.id ?: if (running) 1L else 0L
        if (qid!=questionId) {
            live.background=shape(Color.WHITE).apply { if(q!=null) setStroke(2.px(),Color.rgb(239,179,66)) }
            playback?.stopPlayback();playback=null
            manual.removeAllViews()
            voiceLabel=null
            questionId=qid
            if (q!=null) {
                manual.label("ACTION REQUIRED    ·    ${Live.stepId}",13,Color.rgb(154,81,0),true)
                manual.label(q.text,16,ink,true)
                val thumbnail=Live.thumbnail
                val fallback=Live.fallbackThumbnail
                if(thumbnail!=null || fallback!=null) {
                    if(Live.thumbnailStamp>0) manual.label("Recording start · ${Live.thumbnailStamp}",13,muted,true)
                    fun picture(title:String,image:android.graphics.Bitmap?):LinearLayout = column().apply {
                        label(title,12,muted,true)
                        if(image!=null) add(ImageView(this@MainActivity).apply {
                            setImageBitmap(image);scaleType=ImageView.ScaleType.FIT_CENTER
                            contentDescription=title
                        },150.px())
                        else label("Unavailable",13,muted)
                    }
                    if(fallback!=null) {
                        val pair=row()
                        pair.cell(picture("RDT 5",thumbnail))
                        pair.cell(picture("Local sync frame",fallback))
                        manual.add(pair)
                    } else thumbnail?.let { manual.add(picture("RDT 5",it),190.px()) }
                }
                Live.clip?.let { file ->
                    val video=VideoView(this)
                    playback=video
                    manual.add(video,190.px())
                    video.setMediaController(MediaController(this).apply { setAnchorView(video) })
                    video.setVideoPath(file.absolutePath)
                    video.setOnPreparedListener { video.start() }
                }
                Live.voice?.let { v ->
                    voiceLabel=manual.label("",14,teal,true)
                    v.listen()
                    val mode=Switch(this).apply {
                        text="Hold to talk     "
                        isChecked=true
                        setTextColor(ink)
                        setPadding(8.px(),12.px(),8.px(),12.px())
                    }
                    manual.add(mode)
                    val tuning=column()
                    tuning.show(false)
                    manual.action("Microphone tests & effects ▾") { tuning.show(tuning.visibility!=View.VISIBLE) }
                    fun toggle(title:String,initial:Boolean,change:(Boolean)->Unit) {
                        tuning.add(CheckBox(this).apply {
                            text=title;isChecked=initial
                            setOnCheckedChangeListener { _,value -> change(value) }
                        })
                    }
                    tuning.label("Applies on the next press. PCM loopback plays locally only.",13,muted)
                    toggle("Echo cancellation",v.useAec) { v.useAec=it }
                    toggle("Noise suppression",v.useNs) { v.useNs=it }
                    toggle("PCMA 16 kHz instead of 8 kHz",v.wide) { v.wide=it }
                    val mic=manual.action("Hold to talk",true) {}
                    fun permitted():Boolean {
                        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==0) return true
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),40)
                        return false
                    }
                    tuning.action("Record 3 s & play locally") {
                        if(!v.recording && permitted()) v.talk(true,true)
                    }
                    mode.setOnCheckedChangeListener { _,ptt ->
                        v.recording=false
                        mic.text=if(ptt) "Hold to talk" else "Unmute microphone"
                    }
                    mic.setOnTouchListener { view,event ->
                        if(!mode.isChecked) false else {
                            when(event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> if(permitted()) {
                                    view.parent.requestDisallowInterceptTouchEvent(true)
                                    mic.text="Release to listen"
                                    v.talk(true)
                                }
                                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                                    v.recording=false
                                    mic.text="Hold to talk"
                                    view.parent.requestDisallowInterceptTouchEvent(false)
                                }
                            }
                            true
                        }
                    }
                    mic.setOnClickListener {
                        if(!mode.isChecked && permitted()) {
                            if(v.recording) v.recording=false else v.talk(false)
                            mic.text=if(v.recording) "Mute microphone" else "Unmute microphone"
                        }
                    }
                }
                val small=row()
                (if(Live.voice!=null) listOf("End call") else q.answers).forEachIndexed { i,choice ->
                    val b=manual.action(choice,i==0 && Live.voice==null) { Live.answers.offer(q.id to choice) }
                    if(choice=="Skip") b.text="Skip step"
                    if(choice in listOf("Retry","Skip")) { manual.removeView(b);small.cell(b) }
                }
                manual.add(small,margin=8)
                scroll.post { scroll.smoothScrollTo(0,0) }
            } else if (running) manual.add(pill("✓  No user action required",teal,Color.rgb(223,249,239)))
        }
        Live.voice?.let { v ->
            voiceLabel?.text=v.error.ifBlank { when {
                v.loopback -> "Local microphone check · Record and replay"
                v.muted -> "Speaking · Phone speaker muted"
                v.recording -> "Live two-way call"
                v.played>0 -> "Listening · Microphone muted"
                else -> "Connecting camera audio…"
            } }
        }
        val j=Live.journal
        if (j!=null) {
            val rows=j.snapshot()
            val needs=Live.needs
            val groups=needs.groupBy { it.id.take(3) }.values.map { g -> g.map { rows[it.id]?.state } }
            val states=groups.map { g -> when {
                g.any { it==null || it=="RUNNING" || it=="WAIT" } -> "Pending"
                "FAILED" in g -> "Failed"
                "PARTIAL" in g -> "Partial"
                "SKIP" in g -> "Skipped"
                else -> "Pass"
            } }
            resume=hasRun && states.any { it!="Pass" }
            hero.text=if(resume) "▶\nResume remaining\n& failed tests" else "▶\nStart Tests &\nBenchmarks"
            fresh.show(resume);last.show(hasRun);controls.getChildAt(3).show(hasRun)
            val done=groups.count { g -> g.all { it in listOf("PASS","FAILED","PARTIAL","SKIP") } }
            val failed=groups.count { g -> g.any { it=="FAILED"||it=="PARTIAL" } }
            val skipped=groups.count { g -> "SKIP" in g }
            progress.progress=done
            val end=if (running) System.currentTimeMillis() else rows.values.maxOfOrNull { it.stamp } ?: j.since
            val elapsed=(end-j.since).coerceAtLeast(0)/1000
            tally.text="$done / 16 complete  ·  ${16-done} remaining  ·  %02d:%02d:%02d\n$failed with failures  ·  $skipped with skips".format(elapsed/3600,elapsed/60%60,elapsed%60)
            if (reviewed!=rows) {
                stats.removeAllViews()
                listOf("Pass","Partial","Failed","Skipped").forEach { k ->
                    val color=when(k) { "Pass"->teal; "Failed"->Color.rgb(158,38,54); "Partial"->Color.rgb(135,79,0);else->muted }
                    stats.cell(pill("${states.count { it==k }}\n$k",color,pale))
                }
                reviewed=rows
                val ledger=Ledger(needs,rows)
                summary.text="${ledger.resolved} resolved   ·   ${ledger.gaps.size} flagged"
            }
        }
        if (console.visibility==View.VISIBLE) console.text=Live.console().takeLast(18000)
        if (tick()-lastNetwork>1600) {
            lastNetwork=tick()
            val ap=Hotspot.scan().firstOrNull()
            val links=Hotspot.upstream(getSystemService(android.net.ConnectivityManager::class.java)!!)
            val green=Color.rgb(223,249,239)
            val amber=Color.rgb(255,244,215)
            net.text=ap?.let { "Hotspot ON · ${it.name}\n${it.gateway}" } ?: "Hotspot OFF"
            net.background=shape(if(ap==null) amber else green)
            upstream.text=if(links.isEmpty()) "Mobile data OFF\nOffline" else "${links.joinToString(" + ")}\nOnline"
            upstream.background=shape(if(links.isEmpty()) amber else pale)
            upstream.setTextColor(if(links.isEmpty()) Color.rgb(134,75,0) else blue)
            if(!checked && !running && links.isNotEmpty()) {
                checked=true
                work { runCatching { Updater(this).latest() }.getOrNull()?.let { runOnUiThread { available=true } } }
            }
            fun grant(perm: String)=if (checkSelfPermission(perm)==0) "granted" else "needed"
            access.text="Notifications ${grant(perms[0])}  ·  Nearby ${grant(perms[1])}\nBattery ${if(power) "exempt" else "optimised"}  ·  Background ${if(restricted) "restricted" else "allowed"}\nWake lock ${grant(Manifest.permission.WAKE_LOCK)}"
        }
        handler.postDelayed({ refresh() },600)
    }
    override fun onResume() { super.onResume(); Live.voice?.listen(); handler.removeCallbacksAndMessages(null); refresh() }
    override fun onPause() { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); Live.voice?.stop(); handler.removeCallbacksAndMessages(null); super.onPause() }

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
        AlertDialog.Builder(this).setTitle("Options for the next new run").setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Cancel",null).setPositiveButton("Save") { _,_ ->
                try {
                    val times=ttl.text.split(',').map { it.trim().toInt() }.distinct().sorted()
                    require(times.size in 1..16 && times.all { it in 1..7200 })
                    val s=SettingsData(cool.text.toString().toInt(),dual.text.toString().toInt(),warm.text.toString().toInt(),times)
                    require(s.cool in 0..300 && s.dual in 5..3600 && s.warm in 5..7200)
                    vault.put("config",s.json())
                } catch (_: Exception) { Toast.makeText(this,"Invalid duration. Settings unchanged.",Toast.LENGTH_LONG).show() }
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
        if (requestCode==40 && grantResults.firstOrNull()==0) Toast.makeText(this,"Mic ready · Tap or hold to speak",Toast.LENGTH_SHORT).show()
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
