package dev.micam.bench

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

data class Release(val tag: String, val code: Long?, val notes: String, val apk: JSONObject, val sums: JSONObject?)

class Updater(private val context: Context) {
    private val repo=BuildConfig.GITHUB_REPOSITORY
    private val root="https://github.com/$repo/releases/download/"
    private fun <T> https(location: String, read: (HttpsURLConnection)->T): T {
        var url=URL(location)
        repeat(6) {
            require(url.protocol=="https" && url.userInfo==null && (url.host in setOf("api.github.com","github.com") ||
                url.host.endsWith(".githubusercontent.com"))) { "Unexpected update host" }
            val c=url.openConnection() as HttpsURLConnection
            try {
                c.instanceFollowRedirects=false
                c.connectTimeout=12000
                c.readTimeout=25000
                c.setRequestProperty("User-Agent","MiCamTestBench/${BuildConfig.VERSION_NAME}")
                when(c.responseCode) {
                    in 300..399 -> url=URL(url,c.getHeaderField("Location"))
                    200 -> return read(c)
                    404 -> error("No public release available")
                    else -> error("GitHub HTTP ${c.responseCode}")
                }
            } finally { c.disconnect() }
        }
        error("Redirect limit")
    }
    fun latest(): Release? {
        val data=https("https://api.github.com/repos/$repo/releases/latest") {
            JSONObject(it.inputStream.bufferedReader().use { r -> r.readText() })
        }
        val tag=data.getString("tag_name")
        require(tag.matches(Regex("""v\d+\.\d+\.\d+""")))
        val body=data.optString("body")
        val code=Regex("""versionCode=(\d+)""").find(body)?.groupValues?.get(1)?.toLong()
        val current=BuildConfig.VERSION_NAME.substringBefore("-").split('.').map { it.toIntOrNull() ?: 0 }
        val remote=tag.drop(1).split('.').map { it.toInt() }
        val delta=remote.zip(current).firstOrNull { it.first!=it.second }
        if (code!=null && code<=BuildConfig.VERSION_CODE) return null
        if (code==null && (delta==null || delta.first<delta.second)) return null
        val assets=data.getJSONArray("assets").objects()
        val apk=assets.single { it.getString("name")=="MiCamTestBench-$tag.apk" }
        return Release(tag,code,body,apk,assets.firstOrNull { it.getString("name")=="SHA256SUMS.txt" })
    }
    fun download(release: Release, progress: (Int)->Unit): File {
        fun asset(o: JSONObject) = o.getString("browser_download_url").also {
            require(it=="$root${release.tag}/${o.getString("name")}")
        }
        val apk=release.apk
        val hash=release.sums?.let { sums ->
            https(asset(sums)) { conn ->
                conn.inputStream.bufferedReader().useLines { lines ->
                    lines.take(100).map { it.trim().split(Regex("\\s+"),limit=2) }
                        .single { it.size==2 && it[1].removePrefix("*")==apk.getString("name") }.first()
                }
            }
        }
        val dest=File(context.cacheDir,"updates/${release.tag}.apk")
        dest.parentFile!!.mkdirs()
        val digest=MessageDigest.getInstance("SHA-256")
        val total=apk.getLong("size")
        require(total in 1..200_000_000L)
        try {
            https(asset(apk)) { conn ->
                conn.inputStream.use { source -> dest.outputStream().use { out ->
                    val buf=ByteArray(65536)
                    var read=0L
                    while (true) {
                        val n=source.read(buf)
                        if (n<0) break
                        read+=n
                        check(read<=total)
                        out.write(buf,0,n)
                        digest.update(buf,0,n)
                        progress((read*100/total).toInt())
                    }
                    check(read==total)
                } }
            }
            val actual=digest.digest().joinToString("") { "%02x".format(it) }
            check(hash==null || actual.equals(hash,true)) { "SHA-256 mismatch" }
            val pm=context.packageManager
            val flags=PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            val local=pm.getPackageInfo(context.packageName,flags)
            val file=pm.getPackageArchiveInfo(dest.absolutePath,flags) ?: error("Invalid package")
            check(file.packageName==context.packageName && file.longVersionCode>local.longVersionCode &&
                (release.code==null || release.code==file.longVersionCode) && file.versionName==release.tag.drop(1)) { "Package identity or version mismatch" }
            val trusted=local.signingInfo!!.apkContentsSigners.toSet()
            check(trusted.isNotEmpty() && trusted==file.signingInfo!!.apkContentsSigners.toSet()) { "Signing certificate changed" }
            return dest
        } catch (e: Exception) { dest.delete(); throw e }
    }
}
