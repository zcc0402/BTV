package com.bililitetv.util

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Temporary read-only LAN HTTP server exposing CrashLogger contents for phone QR scanning.
 * Protected by a per-session random URL token and backed by a bounded worker pool.
 */
class LanLogServer {

    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    private var sessionToken: String = ""

    @Volatile
    private var running = false

    fun start(): String? {
        stop()
        val ip = getLocalIpv4() ?: return null
        return runCatching {
            val ss = try {
                ServerSocket(8989)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            val tokenBytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
            sessionToken = tokenBytes.joinToString("") { "%02x".format(it) }
            val pool = Executors.newFixedThreadPool(4) { r ->
                Thread(r, "LanLogWorker").apply { isDaemon = true }
            }
            serverSocket = ss
            workerPool = pool
            running = true
            val port = ss.localPort
            thread(isDaemon = true, name = "LanLogServer") {
                while (running) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    pool.execute { handleClient(client) }
                }
            }
            "http://$ip:$port/$sessionToken/log"
        }.getOrNull()
    }

    private fun handleClient(client: Socket) {
        runCatching {
            client.use { sock ->
                sock.soTimeout = 4000
                // Drain HTTP request line + headers before writing response so iOS Safari doesn't hit TCP RST.
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine().orEmpty()
                var headerLines = 0
                while (headerLines < 64) {
                    val line = reader.readLine()
                    if (line.isNullOrEmpty()) break
                    headerLines++
                }

                val path = requestLine.split(' ').getOrNull(1).orEmpty().substringBefore('?')
                val expectedPath = "/$sessionToken/log"
                val out = BufferedOutputStream(sock.getOutputStream())
                if (path != expectedPath) {
                    val notFound = "404 Not Found".toByteArray(Charsets.UTF_8)
                    val header = buildString {
                        append("HTTP/1.1 404 Not Found\r\n")
                        append("Content-Type: text/plain; charset=utf-8\r\n")
                        append("Content-Length: ${notFound.size}\r\n")
                        append("Connection: close\r\n\r\n")
                    }.toByteArray(Charsets.UTF_8)
                    out.write(header)
                    out.write(notFound)
                    out.flush()
                    return@use
                }

                val body = CrashLogger.readRecent(120_000).toByteArray(Charsets.UTF_8)
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: text/plain; charset=utf-8\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
                out.write(header)
                out.write(body)
                out.flush()
            }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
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
