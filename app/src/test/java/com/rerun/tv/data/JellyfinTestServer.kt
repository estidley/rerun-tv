package com.rerun.tv.data

import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList

internal class JellyfinTestServer(private val handle: (Request) -> Reply) : AutoCloseable {
    data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)
    data class Reply(val body: String = "{}", val code: Int = 200, val headers: Map<String, String> = emptyMap())
    private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val base = "http://127.0.0.1:${listener.localPort}"
    val requests = CopyOnWriteArrayList<Request>()
    private val thread = Thread {
        while (!listener.isClosed) try {
            listener.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                val first = reader.readLine()?.split(' ') ?: return@use
                val headers = linkedMapOf<String, String>()
                while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break; headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim() }
                val length = headers["content-length"]?.toInt() ?: 0
                val chars = CharArray(length)
                var read = 0
                while (read < length) { val n = reader.read(chars, read, length - read); if (n < 0) break; read += n }
                val request = Request(first[0], first[1], headers, String(chars, 0, read))
                requests += request
                val reply = handle(request)
                val data = reply.body.toByteArray(Charsets.UTF_8)
                val responseHeaders = reply.headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 ${reply.code} Result\r\nContent-Type: application/json\r\nContent-Length: ${data.size}\r\nConnection: close\r\n$responseHeaders\r\n".toByteArray())
                    write(data); flush()
                }
            }
        } catch (_: SocketException) { if (!listener.isClosed) throw IllegalStateException("Test socket failed") }
    }.apply { isDaemon = true; start() }
    override fun close() { listener.close(); thread.join(1000) }
}
