package com.vntrinhduyet.tv.tor

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local HTTP/HTTPS proxy server (127.0.0.1:<port>) that forwards all WebView traffic
 * to a Tor SOCKS5 proxy using ATYP=0x03 (remote DNS resolution via Tor).
 *
 * Supports:
 * - HTTPS/WSS tunneling via HTTP CONNECT
 * - Plain HTTP proxy requests (including .onion sites)
 */
class LocalHttpToSocksBridge {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptExecutor: ExecutorService? = null
    private var workerExecutor: ExecutorService? = null

    @Volatile
    private var socksHost: String = "127.0.0.1"

    @Volatile
    private var socksPort: Int = 9050

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    val isRunning: Boolean
        get() = running.get() && serverSocket != null && serverSocket?.isClosed == false

    @Synchronized
    fun start(targetSocksHost: String, targetSocksPort: Int): Int {
        socksHost = targetSocksHost
        socksPort = targetSocksPort
        if (isRunning) {
            return localPort
        }

        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = server
        running.set(true)

        acceptExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "TorHttpBridge-Accept").apply { isDaemon = true }
        }
        val threadId = AtomicInteger(1)
        // SynchronousQueue ensures bidirectional relay child tasks ALWAYS spawn immediately
        // (avoids ThreadPoolExecutor + bounded-queue starvation deadlock when >=8 sockets open!)
        workerExecutor = ThreadPoolExecutor(
            0,
            128,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { r -> Thread(r, "TorHttpBridge-W${threadId.getAndIncrement()}").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy()
        )

        acceptExecutor?.execute {
            while (running.get() && !server.isClosed) {
                try {
                    val client = server.accept()
                    client.tcpNoDelay = true
                    client.receiveBufferSize = 128 * 1024
                    client.sendBufferSize = 128 * 1024
                    client.soTimeout = 60_000
                    workerExecutor?.execute { handleClient(client) }
                } catch (_: IOException) {
                    // Server socket closed on stop()
                }
            }
        }

        return server.localPort
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { acceptExecutor?.shutdownNow() }
        acceptExecutor = null
        runCatching { workerExecutor?.shutdownNow() }
        workerExecutor = null
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            val clientIn = BufferedInputStream(client.getInputStream(), 16 * 1024)
            val clientOut = client.getOutputStream()

            val requestLine = readLine(clientIn) ?: return
            if (requestLine.isEmpty()) return

            val parts = requestLine.split(" ")
            if (parts.size < 3) {
                sendError(clientOut, 400, "Bad Request")
                return
            }

            val method = parts[0].uppercase()
            val target = parts[1]
            val httpVersion = parts[2]

            val headers = mutableListOf<String>()
            while (true) {
                val line = readLine(clientIn) ?: break
                if (line.isEmpty()) break
                headers.add(line)
            }

            if (method == "CONNECT") {
                val hostPort = parseHostPort(target, 443)
                if (hostPort == null) {
                    sendError(clientOut, 400, "Invalid CONNECT target")
                    return
                }
                upstream = connectViaSocks5(hostPort.first, hostPort.second)
                clientOut.write("$httpVersion 200 Connection Established\r\nProxy-Agent: VNTrinhDuyet-Tor\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                clientOut.flush()

                relayBidirectional(clientIn, clientOut, upstream.getInputStream(), upstream.getOutputStream())
            } else {
                // Plain HTTP request (e.g. GET http://example.com/path HTTP/1.1 or .onion)
                val uri = runCatching { URI(target) }.getOrNull()
                val hostHeader = headers.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
                    ?.substringAfter(":")?.trim()

                val host: String
                val port: Int
                val pathAndQuery: String

                if (uri != null && !uri.host.isNullOrEmpty()) {
                    host = uri.host
                    port = if (uri.port > 0) uri.port else 80
                    val rawPath = uri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
                    pathAndQuery = if (uri.rawQuery != null) "$rawPath?${uri.rawQuery}" else rawPath
                } else if (!hostHeader.isNullOrEmpty()) {
                    val hp = parseHostPort(hostHeader, 80) ?: run {
                        sendError(clientOut, 400, "Missing Host")
                        return
                    }
                    host = hp.first
                    port = hp.second
                    pathAndQuery = if (target.startsWith("/")) target else "/$target"
                } else {
                    sendError(clientOut, 400, "Invalid HTTP target")
                    return
                }

                upstream = connectViaSocks5(host, port)
                val upstreamOut = upstream.getOutputStream()

                val sb = StringBuilder()
                sb.append("$method $pathAndQuery $httpVersion\r\n")
                var hasHost = false
                for (h in headers) {
                    if (h.startsWith("Proxy-Connection:", ignoreCase = true)) continue
                    if (h.startsWith("Proxy-Authorization:", ignoreCase = true)) continue
                    if (h.startsWith("Host:", ignoreCase = true)) hasHost = true
                    sb.append(h).append("\r\n")
                }
                if (!hasHost) {
                    val hostVal = if (port == 80) host else "$host:$port"
                    sb.append("Host: $hostVal\r\n")
                }
                sb.append("\r\n")

                upstreamOut.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
                upstreamOut.flush()

                relayBidirectional(clientIn, clientOut, upstream.getInputStream(), upstreamOut)
            }
        } catch (e: Exception) {
            runCatching {
                sendError(client.getOutputStream(), 502, "Tor Proxy Error: ${e.message}")
            }
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    /**
     * Connects to destination host:port via Tor SOCKS5 using ATYP=0x03 (DOMAINNAME)
     * so DNS resolution happens remotely through Tor.
     */
    private fun connectViaSocks5(destHost: String, destPort: Int): Socket {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.receiveBufferSize = 128 * 1024
        socket.sendBufferSize = 128 * 1024
        socket.connect(InetSocketAddress(socksHost, socksPort), 15_000)
        socket.soTimeout = 60_000

        val out = socket.getOutputStream()
        val inp = socket.getInputStream()

        // 1. SOCKS5 greeting: VER=5, NMETHODS=1, METHOD=0 (No Auth)
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()

        val greetResp = ByteArray(2)
        readFully(inp, greetResp)
        if (greetResp[0] != 0x05.toByte() || greetResp[1] != 0x00.toByte()) {
            socket.close()
            throw IOException("SOCKS5 handshake rejected (${greetResp[0]}, ${greetResp[1]})")
        }

        // 2. SOCKS5 CONNECT with DOMAINNAME (ATYP=0x03)
        val hostBytes = destHost.toByteArray(StandardCharsets.UTF_8)
        if (hostBytes.size > 255) {
            socket.close()
            throw IOException("Hostname too long for SOCKS5")
        }
        val req = ByteArray(4 + 1 + hostBytes.size + 2)
        req[0] = 0x05 // VER
        req[1] = 0x01 // CMD = CONNECT
        req[2] = 0x00 // RSV
        req[3] = 0x03 // ATYP = DOMAINNAME
        req[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
        req[5 + hostBytes.size] = ((destPort shr 8) and 0xFF).toByte()
        req[6 + hostBytes.size] = (destPort and 0xFF).toByte()

        out.write(req)
        out.flush()

        // 3. Read SOCKS5 reply header
        val respHeader = ByteArray(4)
        readFully(inp, respHeader)
        if (respHeader[0] != 0x05.toByte() || respHeader[1] != 0x00.toByte()) {
            socket.close()
            throw IOException("SOCKS5 connect failed (code=${respHeader[1].toInt() and 0xFF}) for $destHost:$destPort")
        }

        // Consume bound address + port
        when (respHeader[3].toInt() and 0xFF) {
            0x01 -> readFully(inp, ByteArray(4 + 2)) // IPv4
            0x03 -> {
                val len = inp.read()
                if (len < 0) throw IOException("EOF reading SOCKS5 domain")
                readFully(inp, ByteArray(len + 2))
            }
            0x04 -> readFully(inp, ByteArray(16 + 2)) // IPv6
            else -> throw IOException("Unknown SOCKS5 ATYP: ${respHeader[3]}")
        }

        return socket
    }

    private fun relayBidirectional(
        clientIn: InputStream,
        clientOut: OutputStream,
        upstreamIn: InputStream,
        upstreamOut: OutputStream
    ) {
        val c2u = workerExecutor?.submit {
            copyStream(clientIn, upstreamOut)
        }
        copyStream(upstreamIn, clientOut)
        runCatching { c2u?.cancel(true) }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        try {
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                output.write(buffer, 0, n)
            }
            output.flush()
        } catch (_: IOException) {
            // Connection closed normally
        }
    }

    private fun readLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.ISO_8859_1)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n < 0) throw IOException("Unexpected EOF during SOCKS5 handshake")
            offset += n
        }
    }

    private fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("[")) {
            val endIdx = trimmed.indexOf(']')
            if (endIdx < 0) return null
            val host = trimmed.substring(1, endIdx)
            val rest = trimmed.substring(endIdx + 1)
            val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: defaultPort else defaultPort
            host to port
        } else {
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx > 0) {
                val host = trimmed.substring(0, colonIdx)
                val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: defaultPort
                host to port
            } else {
                trimmed to defaultPort
            }
        }
    }

    private fun sendError(out: OutputStream, code: Int, message: String) {
        val body = "<html><body><h3>$code $message</h3></body></html>"
        val resp = "HTTP/1.1 $code $message\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\n" +
            "Connection: close\r\n\r\n$body"
        out.write(resp.toByteArray(StandardCharsets.UTF_8))
        out.flush()
    }

    companion object {
        private const val TAG = "TorHttpBridge"
    }
}
