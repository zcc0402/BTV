package com.bililitetv.network

import com.bililitetv.data.AuthStorage
import okhttp3.Dns
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Configurable DNS strategy to work around broken home-router IPv6 routes.
 * 0 = system default, 1 = prefer IPv4, 2 = IPv4 only (fallback to system if none).
 */
class IpPreferenceDns(private val authStorage: AuthStorage) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        return when (authStorage.ipPreference) {
            1 -> addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
            2 -> addresses.filterIsInstance<Inet4Address>().ifEmpty { addresses }
            else -> addresses
        }
    }
}
