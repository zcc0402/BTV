package com.bililitetv.util

import java.io.BufferedOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Temporary read-only LAN HTTP server exposing CrashLogger contents for phone QR scanning.
 * Only active while the diagnostic modal is open on screen.
 */
class LanLogServer {

    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    fun start(): String? {
        val ip = getLocalIpv4() ?: return null
        return runCatching {
            val ss = try {
                ServerSocket(8989)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            serverSocket = ss
            running = true
            val port = ss.localPort
            thread(isDaemon = true, name = "LanLogServer") {
                while (running) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    runCatching {
                        client.use { sock ->
                            val body = CrashLogger.readRecent(120_000).toByteArray(Charsets.UTF_8)
                            val header = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: text/plain; charset=utf-8\r\n")
                                append("Content-Length: ${body.size}\r\n")
                                append("Connection: close\r\n\r\n")
                            }.toByteArray(Charsets.UTF_8)
                            val out = BufferedOutputStream(sock.getOutputStream())
                            out.write(header)
                            out.write(body)
                            out.flush()
                        }
                    }
                }
            }
            "http://$ip:$port/log"
        }.getOrNull()
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun getLocalIpv4(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return@runCatching addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }
}
