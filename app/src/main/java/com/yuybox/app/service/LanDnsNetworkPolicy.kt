package com.yuybox.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.InetAddress

/** Read only the selected physical network's private DNS; never borrow a VPN resolver. */
internal object LanDnsNetworkPolicy {
    data class Candidate(
        val active: Boolean,
        val vpn: Boolean,
        val internet: Boolean,
        val validated: Boolean,
        val localTransport: Boolean,
        val servers: List<InetAddress>,
    )

    fun select(candidates: List<Candidate>): List<String> {
        val network = candidates.filter { !it.vpn && it.internet }
            .maxWithOrNull(compareBy<Candidate> { it.active }.thenBy { it.validated }.thenBy { it.localTransport })
            ?: return emptyList()
        return network.servers.filter(::isPrivateResolver).mapNotNull { it.hostAddress }.distinct()
    }

    private fun isPrivateResolver(address: InetAddress): Boolean {
        val bytes = address.address
        val first = bytes[0].toInt() and 255
        if (bytes.size == 16) return first and 0xfe == 0xfc
        if (bytes.size != 4) return false
        val second = bytes[1].toInt() and 255
        return first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)
    }

    fun read(context: Context): List<String> = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching emptyList()
        val active = manager.activeNetwork
        select(manager.allNetworks.mapNotNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            val properties = manager.getLinkProperties(network) ?: return@mapNotNull null
            Candidate(
                active = network == active,
                vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                localTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                servers = properties.dnsServers,
            )
        })
    }.getOrDefault(emptyList())
}
