package com.yuybox.app.sub

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import okhttp3.Dns
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import javax.net.SocketFactory

/** The network is chosen again after disconnects; no path ever falls back to the VPN/default network. */
internal class UnderlyingNetworkHttp(context: Context) {
    private val manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private fun network(): Network {
        val eligible = manager.allNetworks.mapNotNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            network to caps
        }
        val active = manager.activeNetwork
        return eligible.maxWithOrNull(compareBy<Pair<Network, NetworkCapabilities>> { it.first == active }
            .thenBy { it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
            .thenBy { it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.second.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) })
            ?.first ?: throw IOException("直连更新不可用：没有非 VPN 底层网络（不会改走隧道）")
    }

    val dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            try {
                return network().getAllByName(hostname).toList()
            } catch (failure: IOException) {
                throw UnknownHostException("Underlying network DNS unavailable").apply { initCause(failure) }
            }
        }
    }
    val socketFactory: SocketFactory = DirectNetworkSocketFactory { network().socketFactory }
}

/** Shared by production and JVM tests; every socket overload must use the physical network factory. */
internal class DirectNetworkSocketFactory(private val select: () -> SocketFactory) : SocketFactory() {
    override fun createSocket(): Socket = select().createSocket()
    override fun createSocket(host: String, port: Int): Socket = select().createSocket(host, port)
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        select().createSocket(host, port, local, localPort)
    override fun createSocket(host: InetAddress, port: Int): Socket = select().createSocket(host, port)
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        select().createSocket(host, port, local, localPort)
}
