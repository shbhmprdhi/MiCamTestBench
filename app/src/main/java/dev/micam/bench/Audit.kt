package dev.micam.bench

import android.graphics.Bitmap
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil

fun stableProfile(a:JSONObject,b:JSONObject):Boolean {
    fun close(k:String,tolerance:Double):Boolean {
        val v=a.optDouble(k,0.0)
        return v>0 && abs(b.optDouble(k,0.0)-v)<=v*tolerance
    }
    return b.optInt("frames")>a.optInt("frames") && b.optInt("frames")>=60 &&
        b.optInt("gop_frames")>0 && b.optInt("age_ms",9999)<350 &&
        b.optInt("stalls")==0 && b.optInt("sequence_gaps")==0 &&
        b.optString("error").isEmpty() && close("width",0.0) && close("height",0.0) &&
        close("fps",0.03) && close("kbps",0.05)
}

fun latency(values:List<Long>):JSONObject {
    val sorted=values.sorted()
    require(sorted.isNotEmpty())
    val mid=sorted.size/2
    return obj("samples_ms" to org.json.JSONArray(values),
        "median_ms" to (sorted[mid]+sorted[(sorted.size-1)/2])/2.0,
        "p95_ms" to sorted[ceil(sorted.size*0.95).toInt()-1])
}

// Compare smoothed luma blocks to tolerate compression noise and small shifts.
fun Bitmap.scene():IntArray {
    val scaled=Bitmap.createScaledBitmap(this,128,72,true)
    val pixels=IntArray(128*72)
    scaled.getPixels(pixels,0,128,0,0,128,72)
    if(scaled!==this) scaled.recycle()
    val grid=IntArray(32*18)
    pixels.forEachIndexed { i,p ->
        grid[i/512*32+i%128/4]+=((p shr 16 and 255)*77+(p shr 8 and 255)*150+(p and 255)*29)
    }
    return IntArray(grid.size) { grid[it]/4096 }
}

fun sceneDistance(a:IntArray,b:IntArray):Double {
    require(a.isNotEmpty() && a.size==b.size)
    return a.indices.sumOf { abs(a[it]-b[it]) }.toDouble()/a.size
}
