package id.nookwatch.camera.host

import android.content.res.AssetManager
import java.net.Inet4Address
import java.net.NetworkInterface

/** Finds the phone's active local Wi-Fi IPv4 address for LAN QR pairing URLs. */
object LanAddress {
    fun currentIpv4(): String? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return null
        val candidates = mutableListOf<Pair<Int, String>>()
        for (iface in interfaces) {
            if (!runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)) continue
            val name = iface.name.lowercase()
            val priority = when {
                name.startsWith("wlan") || name.startsWith("swlan") -> 0
                name.startsWith("eth") || name.startsWith("en") -> 1
                name.startsWith("ap") -> 2
                name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("ccmni") -> 9
                else -> 5
            }
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress && addr.isSiteLocalAddress) {
                    val host = addr.hostAddress ?: continue
                    candidates += priority to host
                }
            }
        }
        return candidates.minByOrNull { it.first }?.second
    }

    fun origin(port: Int): String? {
        if (port <= 0) return null
        val ip = currentIpv4() ?: return null
        return "http://$ip:$port"
    }
}

/** Serves the bundled viewer PWA build packaged under assets/web/. */
class AndroidStaticAssets(private val assets: AssetManager, private val root: String = "web") : StaticAssets {
    override fun open(relativePath: String): StaticAssets.Asset? {
        val full = "$root/$relativePath"
        return runCatching {
            assets.open(full).use { it.readBytes() }
        }.getOrNull()?.let { bytes ->
            StaticAssets.Asset(bytes, LocalHttpServer.contentTypeFor(relativePath))
        }
    }
}
