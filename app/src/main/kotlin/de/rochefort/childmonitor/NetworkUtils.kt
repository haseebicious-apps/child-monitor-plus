/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Added reliable IPv4/broadcast network enumeration utilities
 * replacing deprecated ConnectivityManager APIs.
 *
 * Child Monitor is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Child Monitor is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Child Monitor. If not, see <http://www.gnu.org/licenses/>.
 */
package de.rochefort.childmonitor

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetworkUtils {
    private const val TAG = "NetworkUtils"

    data class LocalAddress(val hostAddress: String, val interfaceName: String, val isIpv4: Boolean)

    fun getLocalAddresses(): List<LocalAddress> {
        val result = ArrayList<LocalAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                    val host = addr.hostAddress?.substringBefore('%') ?: continue
                    result.add(LocalAddress(host, iface.name, addr is Inet4Address))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enumerate network interfaces", e)
        }
        val sorted = result.sortedWith(
            compareByDescending<LocalAddress> { it.isIpv4 }
                .thenByDescending { it.interfaceName.startsWith("wlan") }
                .thenBy { it.interfaceName }
        )
        // Hide cellular carrier interfaces (rmnet*/ccmni*) when Wi-Fi, Ethernet, or VPN is available
        val nonCellular = sorted.filterNot {
            it.interfaceName.startsWith("rmnet") || it.interfaceName.startsWith("ccmni")
        }
        return if (nonCellular.isNotEmpty()) nonCellular else sorted
    }

    fun getBroadcastAddresses(): List<InetAddress> {
        val addresses = LinkedHashSet<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    for (ifaceAddr in iface.interfaceAddresses) {
                        val bcast = ifaceAddr.broadcast
                        if (bcast != null && bcast is Inet4Address) {
                            addresses.add(bcast)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enumerate broadcast addresses", e)
        }
        try {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return addresses.toList()
    }

    fun pickBestAddress(addresses: List<InetAddress>): String? {
        val valid = addresses.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isMulticastAddress }
        val ipv4 = valid.firstOrNull { it is Inet4Address }
        val chosen = ipv4 ?: valid.firstOrNull() ?: return null
        return chosen.hostAddress?.substringBefore('%')
    }

    /**
     * Returns the current active network's IPv4 default gateway (router) address, if available.
     */
    fun getDefaultGateway(context: Context): InetAddress? {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return null
            val linkProps = cm.getLinkProperties(network) ?: return null
            val ipv4Route = linkProps.routes.firstOrNull {
                it.isDefaultRoute && it.gateway is Inet4Address && !it.gateway!!.isAnyLocalAddress
            }
            ipv4Route?.gateway
        } catch (e: Exception) {
            Log.d(TAG, "Failed to resolve default gateway: ${e.message}")
            null
        }
    }
}
