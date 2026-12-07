package org.rideintercom.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.URI

/** No direct-link proof means no cleartext socket, even for a syntactically private address. */
@Suppress("DEPRECATION")
internal fun localSignalingSocket(context: Context, endpoint: Endpoint): Socket {
    check(endpoint.local)
    val destination = InetAddress.getByName(URI(endpoint.address).host)
    if (destination.isLoopbackAddress) return Socket(Proxy.NO_PROXY)
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val wifi = manager.allNetworks.firstOrNull { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@firstOrNull false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstOrNull false
        manager.getLinkProperties(network)?.routes?.any { route ->
            !route.hasGateway() && route.destination.prefixLength > 0 && route.destination.contains(destination)
        } == true
    }
    if (wifi != null) return wifi.socketFactory.createSocket()

    // Some Android builds expose Wi-Fi Direct interfaces without a ConnectivityManager Network.
    val p2p = interfaceAddresses("p2p").firstOrNull { (source, prefix) ->
        samePrivateSubnet(source, destination, prefix)
    } ?: error("離線訊號端點沒有可驗證的 Wi-Fi 直連路由")
    val socket = Socket(Proxy.NO_PROXY)
    return try {
        socket.bind(InetSocketAddress(p2p.first, 0))
        socket
    } catch (error: Exception) {
        socket.close()
        throw error
    }
}

internal fun verifiedLocalRelayPeer(local: InetAddress, remote: InetAddress): Boolean {
    if (local.isLoopbackAddress || remote.isLoopbackAddress) return local.isLoopbackAddress && remote.isLoopbackAddress
    return runCatching {
        interfaceAddresses("p2p", "wlan", "swlan", "ap", "softap").any { (source, prefix) ->
            source == local && samePrivateSubnet(source, remote, prefix)
        }
    }.getOrDefault(false)
}

private fun interfaceAddresses(vararg prefixes: String): List<Pair<InetAddress, Int>> =
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { network -> network.isUp && prefixes.any(network.name::startsWith) }
        .flatMap { network -> network.interfaceAddresses.map { it.address to it.networkPrefixLength.toInt() } }

internal fun samePrivateSubnet(source: InetAddress, destination: InetAddress, prefix: Int): Boolean {
    if (source !is Inet4Address || destination !is Inet4Address || prefix !in 1..32 ||
        !(source.isSiteLocalAddress || source.isLinkLocalAddress) ||
        !(destination.isSiteLocalAddress || destination.isLinkLocalAddress)) return false
    val sourceBits = java.nio.ByteBuffer.wrap(source.address).int
    val destinationBits = java.nio.ByteBuffer.wrap(destination.address).int
    return ((sourceBits xor destinationBits) ushr (32 - prefix)) == 0
}
