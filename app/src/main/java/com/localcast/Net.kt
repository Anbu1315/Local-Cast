package com.localcast

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object Net {
    private fun ifaces(): List<NetworkInterface> =
        try { NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList() } catch (e: Exception) { emptyList() }

    /** LAN addresses of this device (works for Wi-Fi client, hotspot host and Ethernet). */
    fun localIps(): List<String> {
        val all = ArrayList<Inet4Address>()
        try {
            for (ni in ifaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.interfaceAddresses) {
                    val ad = a.address
                    if (ad is Inet4Address) all.add(ad)
                }
            }
        } catch (_: Exception) {}
        val lan = all.filter { it.isSiteLocalAddress }
        return (if (lan.isNotEmpty()) lan else all).mapNotNull { it.hostAddress }
    }

    /** Directed broadcast address of every interface, so discovery also works on a hotspot interface. */
    fun broadcasts(): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        try {
            for (ni in ifaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.interfaceAddresses) a.broadcast?.let { out.add(it) }
            }
            out.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {}
        return out
    }
}
