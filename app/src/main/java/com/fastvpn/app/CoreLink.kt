package com.fastvpn.app

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.locks.ReentrantLock

// One kept-alive HTTP/1.1 connection to the core's local API. Each short
// question (the status asked every second, settings, commands) used to open
// a connection of its own and close it after the answer; on a slow phone that
// is a handshake, two threads and a socket per question. Questions on the
// link go one at a time; one that finds it busy (rare: the poll and a tap at
// once) is answered null and takes a connection of its own, as before, so a
// slow question never holds up another.
//
// Plain sockets and no Android classes, so the JVM tests cover it.
class CoreLink(private val host: String, private val port: Int) {
    class Response(val code: Int, val body: String)

    private val lock = ReentrantLock()

    @Volatile
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    // When the connection last finished a question (nanoTime). The core
    // closes a connection idle for two minutes; one idle for long is not
    // trusted and opened again.
    private var idleSince = 0L

    @Volatile
    private var closed = false

    // Asks once; null when another question is on the link right now. An
    // IOException when the core could not be asked: a connection that was
    // kept from before and turns out closed is opened again once, but only
    // when the core cannot have read the question (nothing came back at all).
    // tag names the caller, for abort.
    fun tryRequest(method: String, path: String, token: String, body: String?, timeoutMs: Int, tag: Any? = null): Response? {
        if (closed) throw IOException("link closed")
        if (!lock.tryLock()) return null
        owner = tag
        try {
            val reused = socket != null && System.nanoTime() - idleSince < MAX_IDLE_NS
            if (!reused) drop()
            val first = try {
                exchange(method, path, token, body, timeoutMs)
            } catch (e: StaleException) {
                drop()
                if (!reused) throw IOException("the core closed the connection")
                null
            } catch (e: IOException) {
                drop()
                throw e
            }
            if (first != null) return first
            return try {
                exchange(method, path, token, body, timeoutMs)
            } catch (e: IOException) {
                drop()
                throw e
            }
        } finally {
            owner = null
            lock.unlock()
        }
    }

    @Volatile
    private var owner: Any? = null

    // Ends the question tag is asking on the link (its caller was
    // cancelled), and with it the connection; any other question is left.
    fun abort(tag: Any) {
        if (tag === owner) runCatching { socket?.close() }
    }

    fun close() {
        closed = true
        runCatching { socket?.close() }
    }

    private class StaleException : IOException("stale connection")

    private fun connect() {
        val s = Socket()
        s.tcpNoDelay = true
        s.keepAlive = false
        s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        socket = s
        input = BufferedInputStream(s.getInputStream(), 8192)
        output = s.getOutputStream()
    }

    private fun drop() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    private fun exchange(method: String, path: String, token: String, body: String?, timeoutMs: Int): Response {
        if (socket == null) connect()
        val s = socket ?: throw IOException("not connected")
        if (closed) throw IOException("link closed")
        s.soTimeout = timeoutMs
        val payload = body?.toByteArray(Charsets.UTF_8)
        val head = StringBuilder(160)
            .append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            .append("Host: ").append(host).append(':').append(port).append("\r\n")
            .append("X-Local-Token: ").append(token).append("\r\n")
            .append("Accept: application/json\r\n")
        if (payload != null) {
            head.append("Content-Type: application/json\r\n").append("Content-Length: ").append(payload.size).append("\r\n")
        } else if (method != "GET" && method != "HEAD") {
            head.append("Content-Length: 0\r\n")
        }
        head.append("\r\n")
        val out = output ?: throw IOException("not connected")
        try {
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (payload != null) out.write(payload)
            out.flush()
        } catch (e: IOException) {
            throw StaleException()
        }
        val inp = input ?: throw IOException("not connected")
        val status = readLine(inp, first = true)
        val parts = status.split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("HTTP/1.")) throw IOException("bad status line")
        val code = parts[1].toIntOrNull() ?: throw IOException("bad status line")
        var length = -1L
        var chunked = false
        var close = parts[0] == "HTTP/1.0"
        while (true) {
            val line = readLine(inp, first = false)
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i <= 0) continue
            val value = line.substring(i + 1).trim()
            when (line.substring(0, i).trim().lowercase()) {
                "content-length" -> length = value.toLongOrNull() ?: throw IOException("bad content length")
                "transfer-encoding" -> chunked = value.lowercase().contains("chunked")
                "connection" -> when (value.lowercase()) {
                    "close" -> close = true
                    "keep-alive" -> close = false
                }
            }
        }
        val bytes = when {
            method == "HEAD" || code == 204 || code == 304 || code / 100 == 1 -> ByteArray(0)
            chunked -> readChunked(inp)
            length >= 0 -> readFixed(inp, length)
            else -> {
                close = true
                readToEnd(inp)
            }
        }
        if (close) drop() else idleSince = System.nanoTime()
        return Response(code, bytes.toString(Charsets.UTF_8))
    }

    // A header line without its CRLF. The first byte of the status line
    // missing means the kept connection was closed before the question.
    private fun readLine(inp: InputStream, first: Boolean): String {
        val buf = ByteArrayOutputStream(64)
        while (true) {
            val b = inp.read()
            if (b < 0) {
                if (first && buf.size() == 0) throw StaleException()
                throw EOFException("the core closed the connection")
            }
            if (b == '\n'.code) break
            if (buf.size() >= MAX_LINE) throw IOException("header line too long")
            buf.write(b)
        }
        val s = buf.toString("ISO-8859-1")
        return if (s.endsWith('\r')) s.dropLast(1) else s
    }

    private fun readFixed(inp: InputStream, n: Long): ByteArray {
        if (n > MAX_BODY) throw IOException("answer too large")
        val out = ByteArray(n.toInt())
        var off = 0
        while (off < out.size) {
            val r = inp.read(out, off, out.size - off)
            if (r < 0) throw EOFException("the core closed the connection")
            off += r
        }
        return out
    }

    private fun readChunked(inp: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(inp, first = false).substringBefore(';').trim()
            val n = sizeLine.toLongOrNull(16) ?: throw IOException("bad chunk size")
            if (n == 0L) {
                // Trailers, up to the empty line.
                while (true) {
                    if (readLine(inp, first = false).isEmpty()) break
                }
                return out.toByteArray()
            }
            if (out.size() + n > MAX_BODY) throw IOException("answer too large")
            out.write(readFixed(inp, n))
            readLine(inp, first = false)
        }
    }

    private fun readToEnd(inp: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val r = inp.read(chunk)
            if (r < 0) return out.toByteArray()
            if (out.size() + r > MAX_BODY) throw IOException("answer too large")
            out.write(chunk, 0, r)
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val MAX_IDLE_NS = 60_000_000_000L
        private const val MAX_LINE = 16 * 1024
        private const val MAX_BODY = 16L * 1024 * 1024
    }
}
