package com.bililitetv.network

import com.bililitetv.data.AuthStorage
import okhttp3.Dns
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Configurable DNS strategy to work around broken home-router IPv6 routes,
 * paired with a short-lived 60s in-memory LRU cache so parallel image/API/CDN
 * connections avoid repeated blocking netd/router lookups.
 * 0 = system default, 1 = prefer IPv4, 2 = IPv4 only (fallback to system if none).
 */
class IpPreferenceDns(private val authStorage: AuthStorage) : Dns {

    companion object {
        internal const val DNS_CACHE_TTL_MS = 60_000L
        internal const val MAX_CACHE_ENTRIES = 64

        internal fun isCacheFresh(
            cachedAtMs: Long,
            nowMs: Long,
            ttlMs: Long = DNS_CACHE_TTL_MS
        ): Boolean = nowMs >= cachedAtMs && (nowMs - cachedAtMs) < ttlMs

        internal fun applyIpPreference(addresses: List<InetAddress>, mode: Int): List<InetAddress> =
            when (mode) {
                1 -> addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
                2 -> addresses.filterIsInstance<Inet4Address>().ifEmpty { addresses }
                else -> addresses
            }
    }

    private data class DnsEntry(
        val addresses: List<InetAddress>,
        val cachedAtMs: Long
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, DnsEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DnsEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.lowercase()
        val now = System.currentTimeMillis()
        val cached = synchronized(lock) {
            val entry = cache[key]
            if (entry != null && isCacheFresh(entry.cachedAtMs, now)) {
                entry.addresses
            } else {
                if (entry != null) cache.remove(key)
                null
            }
        }
        val raw = cached ?: Dns.SYSTEM.lookup(hostname).also { resolved ->
            if (resolved.isNotEmpty()) {
                synchronized(lock) {
                    cache[key] = DnsEntry(resolved, System.currentTimeMillis())
                }
            }
        }
        return applyIpPreference(raw, authStorage.ipPreference)
    }
}
