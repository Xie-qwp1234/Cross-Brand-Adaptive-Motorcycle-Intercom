package org.rideintercom.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.URI

@Suppress("DEPRECATION")
internal fun signalingClient(context: Context, endpoint: Endpoint, client: OkHttpClient): OkHttpClient {
    if (!endpoint.local) return client
    val address = InetAddress.getByName(URI(endpoint.address).host)
    if (address.isLoopbackAddress) return client
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val wifi = manager.allNetworks.firstOrNull { network ->
        val capabilities = manager.getNetworkCapabilities(network) ?: return@firstOrNull false
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@firstOrNull false
        manager.getLinkProperties(network)?.routes?.any { route ->
            route.destination.prefixLength > 0 && route.destination.contains(address)
        } == true
    } ?: return client
    return client.newBuilder().socketFactory(wifi.socketFactory).build()
}
