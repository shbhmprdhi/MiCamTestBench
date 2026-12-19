package dev.micam.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class AccessPoint(val name: String, val gateway: String, val prefix: Int, val broadcast: String) {
    // Pass the whole CIDR to the binding, so the native dialer can reject off-subnet peers.
    val cidr get() = "$gateway/$prefix"
    val mask get() = (3 downTo 0).joinToString(".") { (((-1 shl (32 - prefix)) ushr (it * 8)) and 255).toString() }
}

class Hotspot(context: Context, private val changed: () -> Unit = {}) : Closeable {
    private val cm = context.getSystemService(ConnectivityManager::class.java)!!
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val observer = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
    }

    @Volatile var points = scan()
        private set
    @Volatile private var state = ""
    fun online(): Boolean = cm.getNetworkCapabilities(cm.activeNetwork)
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    fun offline(): Boolean = cm.allNetworks.none { net ->
        val cap = cm.getNetworkCapabilities(net)
        cap != null && (cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
            (cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)))
    } && points.isNotEmpty()

    init {
        cm.registerDefaultNetworkCallback(observer)
        // Tethering can change without changing the default internet network.
        worker.scheduleWithFixedDelay({ runCatching { refresh() } }, 0, 2, TimeUnit.SECONDS)
    }

    @Synchronized private fun refresh() {
        val now = scan()
        val key = "$now/${online()}"
        if (key != state) {
            state = key
            points = now
            changed()
        }
    }

    override fun close() {
        cm.unregisterNetworkCallback(observer)
        worker.shutdownNow()
    }

    companion object {
        fun scan(): List<AccessPoint> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter {
                it.isUp && !it.isLoopback && it.name.matches(Regex("(?:ap|softap|swlan|wlan|wifi|bridge|br_ap)\\d+"))
            }.flatMap { nic ->
                nic.interfaceAddresses.mapNotNull {
                    val a = it.address as? Inet4Address ?: return@mapNotNull null
                    val b = it.broadcast?.hostAddress ?: return@mapNotNull null
                    val address = a.hostAddress ?: return@mapNotNull null
                    if (!a.isSiteLocalAddress || it.networkPrefixLength.toInt() !in 8..30 ||
                        nic.name == "wlan0" && !address.endsWith(".1")) return@mapNotNull null
                    AccessPoint(nic.name, address, it.networkPrefixLength.toInt(), b)
                }
            }.sortedBy { it.name == "wlan0" }
        }.getOrDefault(emptyList())
    }
}
