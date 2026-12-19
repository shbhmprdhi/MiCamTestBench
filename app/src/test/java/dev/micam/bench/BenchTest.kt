package dev.micam.bench

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BenchTest {
    private val needs = requirements(listOf(10,70,300,1800))

    @Test fun emptyRunIsExplicit() {
        val report=Ledger(needs,emptyMap())
        assertEquals(16,report.results.length())
        assertEquals(needs.size+6,report.gaps.size)
        assertEquals(needs.size,needs.distinctBy { it.id }.size)
        for (gap in report.gaps) {
            for (key in listOf("classification","gap_id","related_test_id","status","missing_information",
                    "reason_and_evidence","main_project_impact","recommended_resolution_path")) {
                assertTrue(gap.getString(key).isNotBlank())
            }
            assertTrue(report.markdown().contains(gap.getString("gap_id")))
        }
        assertTrue(report.summary().has("main_project_readiness"))
    }

    @Test fun partialCameraDoesNotResolveWholeTest() {
        val rows = needs.associate { it.id to Event(1,"fixture",1,it.id,"PASS","{}") }.toMutableMap()
        assertEquals(8,Ledger(needs,rows).gaps.size)
        val k="T07.2.q4"
        rows[k]=Event(2,"fixture",1,k,"PARTIAL",obj("cause" to FW,"reason" to "No IDR").toString())
        rows.remove("T15.info")
        val report=Ledger(needs,rows)
        assertEquals(10,report.gaps.size)
        assertEquals("PARTIALLY_RESOLVED",report.results.getJSONObject("T07").getString("status"))
        assertTrue(report.markdown().contains("No IDR"))
    }

    @Test fun nestedRedaction() {
        val tokens=listOf("userId","serviceToken","passToken","ssecurity","email","phone","token","sign","client_private","BSSID")
        val item=JSONObject()
        tokens.forEach { item.put(it,"sentinel-$it") }
        val raw=obj("reply" to JSONArray().put(item),"did" to "1234567890","error" to
            "passToken=abc123 email@example.com +91 1234567890 112233445566778899aabbccddeeff00")
        val json=Redact.clean(raw).toString()
        for (s in listOf("sentinel-","abc123","example.com","1122334455667788","+91")) assertFalse(json.contains(s))
        val clean=JSONObject(json)
        assertEquals("1234567890",clean.getString("did"))
        assertEquals("<REDACTED_13B>",clean.getJSONArray("reply").getJSONObject(0).getString("sign"))
    }

    @Test fun diagnosticPcmTiming() {
        for ((id,n) in listOf("PCMA8" to 160,"PCMA16" to 320)) {
            val frames=tone(id)
            assertEquals(75,frames.size)
            assertTrue(frames.all { it.size==n && it.toSet().size>=4 })
        }
    }

    @Test fun exportedArchiveHasMatchingGapsAndRedactedTimeline() {
        val dir=java.nio.file.Files.createTempDirectory("bench-report").toFile()
        try {
            val raw=obj("client_private" to "hidden-fixture-value","cause" to FAIL,"reason" to "Error hidden-fixture-value")
            Redact.remember(raw)
            val row=Event(1,"fixture",1,"T07.1.q1","FAILED",Redact.clean(raw).toString())
            val events=java.io.File(dir,"events.jsonl")
            events.writeText(row.json().toString()+"\n")
            val archive=java.io.File(dir,"sample.zip")
            writeArchive(archive,Ledger(needs,mapOf(row.key to row)),row.run,obj(),events)
            java.util.zip.ZipFile(archive).use { z ->
                val names=setOf("rdt_plugin_findings.txt","summary.json","GAPS_AND_LIMITATIONS.md","events.jsonl","device_env.json")
                assertEquals(names,z.entries().asSequence().map { it.name }.toSet())
                val contents=names.associateWith { z.getInputStream(z.getEntry(it)).bufferedReader().use { r -> r.readText() } }
                assertFalse(contents.values.any { it.contains("hidden-fixture-value") })
                val gaps=JSONObject(contents.getValue("summary.json")).getJSONArray("unresolved_gaps_and_limitations")
                gaps.objects().forEach { assertTrue(contents.getValue("GAPS_AND_LIMITATIONS.md").contains(it.getString("gap_id"))) }
                assertEquals(row.key,JSONObject(contents.getValue("events.jsonl")).getString("step"))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun mixedAnnexBStartCodes() {
        val data=byteArrayOf(0,0,0,1,64,1,0,0,1,66,1,0,0,1,68,1,0,0,0,1,38,1)
        val units=annex(data)
        assertEquals(listOf(32,33,34,19),units.map { it.first })
        assertTrue(units.all { it.second.size==6 })
    }

    @Test fun alawAndSiren() {
        val samples=listOf(-32768,-1000,-1,0,1000,32767)
        assertEquals(listOf(0x2a,0x7a,0x55,0xd5,0xfa,0xaa),samples.map { alaw(it).toInt() and 255 })
        val frames=sirenFrames()
        assertEquals(150,frames.size)
        assertTrue(frames.all { it.size==160 })
        assertEquals(0xd5,frames.first().first().toInt() and 255)
        assertEquals(0xd5,frames.last().last().toInt() and 255)
    }

    @Test fun previousRunKeepsPriorPasses() {
        val newKeys=needs.filter { it.id.endsWith(".voice") || it.id.endsWith(".siren") || it.id.endsWith(".resolutions") }
        assertEquals(6,newKeys.size)
        val previous=needs.minus(newKeys.toSet()).associate { it.id to Event(1,"old",1,it.id,"PASS","{}") }
        val report=Ledger(needs,previous)
        assertEquals(previous.size,report.resolved)
        assertTrue(newKeys.all { n -> report.gaps.any { it.getString("gap_id")==n.id } })
    }

    @Test fun scopedTalkAndFeedback() {
        val plan=activeNeeds(listOf(10),1)
        assertTrue(plan.any { it.id=="T09.1.voice" })
        assertFalse(plan.any { it.id=="T09.2.voice" || it.id=="T09.2.talk" })
        assertTrue(plan.any { it.id=="T09.2.siren" })
        assertTrue(inScope("T09.2.voice",0))
        assertFalse(inScope("T09.1.voice",2))
        val note=Event(2,"run",1,"T09.1.voice.feedback","NOTE",obj("note" to "echo").toString())
        val ledger=Ledger(plan,mapOf(note.key to note))
        assertEquals(0,ledger.resolved)
        assertTrue(ledger.summary().getJSONArray("operator_feedback").toString().contains("echo"))
    }

    @Test fun bootProofRequiresDecreasedRecentUptime() {
        assertFalse(verifiedBoot(29000,29706,10))
        assertFalse(verifiedBoot(29000,26000,30))
        assertTrue(verifiedBoot(29000,22,33))
        assertFalse(verifiedBoot(10,-1,30))
    }
    @Test fun jpegMarkersAreBounded() {
        assertTrue(hasJpegBoundaries(byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte(),0xd9.toByte())))
        assertFalse(hasJpegBoundaries(byteArrayOf(0xff.toByte(),0xd8.toByte())))
        assertFalse(hasJpegBoundaries(byteArrayOf(0xff.toByte(),0xd8.toByte(),0,0)))
        assertFalse(hasJpegBoundaries(ByteArray(2*1024*1024+1)))
    }
    @Test fun commandCoverageAndHistory() {
        val k="T16.1.matrix"
        val pass=Event(11,"sample",1,k,"PASS",obj("probes" to JSONArray().put(obj("command" to 2,"state" to "complete"))).toString())
        val current=Ledger(needs,mapOf(k to pass)).summary().getJSONArray("rdt_command_coverage")
        assertEquals(listOf(1,5,6,11),current.objects().map { it.getInt("command") })
        val legacy=Ledger(needs,mapOf(k to pass)).summary()
        assertEquals(listOf(2,3,4,7,8,9,10),legacy.getJSONArray("rdt_disabled_commands").let { a -> (0 until a.length()).map { a.getInt(it) } })
        assertEquals(k,legacy.getJSONArray("legacy_rdt_evidence").getJSONObject(0).getString("step"))
        assertTrue(current.objects().all { it.getJSONArray("cameras").getJSONObject(0).getString("state")=="PENDING" })
        val latest=pass.copy(seq=15,state="SKIP",payload="{}")
        val report=Ledger(needs,mapOf(k to latest,"best/$k" to pass)).summary()
        assertEquals(11L,report.getJSONArray("best_previous_evidence").getJSONObject(0).getLong("seq"))
        assertEquals(0,report.getJSONObject("main_project_readiness").getInt("resolved_requirements"))
    }

    @Test fun sceneAndLatencyChecks() {
        assertEquals(0.0,sceneDistance(intArrayOf(1,2),intArrayOf(1,2)),0.0)
        assertEquals(50.0,sceneDistance(intArrayOf(0,100),intArrayOf(0,0)),0.0)
        val l=latency(listOf(9L,1L,7L,3L,2L))
        assertEquals(3.0,l.getDouble("median_ms"),0.0)
        assertEquals(9L,l.getLong("p95_ms"))
        assertEquals(3.5,latency(listOf(3L,4L)).getDouble("median_ms"),0.0)
    }

    @Test fun requireDistinctStarts() {
        fun pair(second:Long)=obj("sample_start_ts" to JSONArray().put(100L).put(second)).sampleTimes()
        assertTrue(pair(159L).isEmpty())
        assertEquals(listOf(100L,160L),pair(160L))
    }

    @Test fun earlyFinishRequiresCleanGop() {
        val a=obj("width" to 640,"height" to 360,"frames" to 65,"fps" to 16,"kbps" to 400)
        val b=JSONObject(a.toString()).put("age_ms",50).put("frames",69)
        assertFalse(stableProfile(a,b))
        assertTrue(stableProfile(a,b.put("gop_frames",60)))
        assertFalse(stableProfile(a,b.put("kbps",300)))
        assertFalse(stableProfile(a,b.put("kbps",400).put("sequence_gaps",1)))
    }
}
