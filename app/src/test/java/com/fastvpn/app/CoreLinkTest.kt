package com.fastvpn.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// The kept-alive link to the core's API, against a small HTTP/1.1 server
// that answers the way Go's net/http does (Content-Length or chunked).
class CoreLinkTest {
    private class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private val server = ServerSocket(0)
    private val connections = AtomicInteger()
    private val requests = AtomicInteger()

    // Answers each request; returns false to close the connection after it.
    @Volatile
    private var handler: (Request, OutputStream, Int) -> Boolean = { r, out, _ ->
        respond(out, 200, "{\"path\":\"${r.path}\",\"body\":${r.body.ifEmpty { "null" }}}")
        true
    }

    init {
        Thread {
            while (!server.isClosed) {
                val s = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                connections.incrementAndGet()
                Thread { serve(s) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serve(s: Socket) {
        s.use {
            val r = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
            val out = s.getOutputStream()
            while (true) {
                val line = r.readLine() ?: return
                if (line.isEmpty()) continue
                val (method, path) = line.split(' ').let { it[0] to it[1] }
                val headers = HashMap<String, String>()
                while (true) {
                    val h = r.readLine() ?: return
                    if (h.isEmpty()) break
                    headers[h.substringBefore(':').trim().lowercase()] = h.substringAfter(':').trim()
                }
                val n = headers["content-length"]?.toInt() ?: 0
                val buf = CharArray(n)
                var off = 0
                while (off < n) {
                    val k = r.read(buf, off, n - off)
                    if (k < 0) return
                    off += k
                }
                val keep = handler(Request(method, path, headers, String(buf)), out, requests.incrementAndGet())
                out.flush()
                if (!keep) return
            }
        }
    }

    private fun respond(out: OutputStream, code: Int, body: String, extra: String = "") {
        val b = body.toByteArray()
        out.write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\n$extra\r\n".toByteArray())
        out.write(b)
    }

    private val link = CoreLink("127.0.0.1", server.localPort)

    @After
    fun close() {
        link.close()
        server.close()
    }

    @Test
    fun keepsOneConnectionForManyQuestions() {
        repeat(5) { i ->
            val r = link.tryRequest("GET", "/api/mobile/status?$i", "tok", null, 5_000)!!
            assertEquals(200, r.code)
            assertEquals("{\"path\":\"/api/mobile/status?$i\",\"body\":null}", r.body)
        }
        val r = link.tryRequest("POST", "/api/x", "tok", "{\"a\":1}", 5_000)!!
        assertEquals("{\"path\":\"/api/x\",\"body\":{\"a\":1}}", r.body)
        assertEquals(1, connections.get())
        assertEquals(6, requests.get())
    }

    @Test
    fun sendsTheTokenAndLength() {
        var seen: Request? = null
        handler = { r, out, _ ->
            seen = r
            respond(out, 200, "{}")
            true
        }
        link.tryRequest("PUT", "/api/settings", "secret-token", "{\"k\":\"ü\"}", 5_000)
        assertEquals("secret-token", seen!!.headers["x-local-token"])
        assertEquals("{\"k\":\"ü\"}".toByteArray().size.toString(), seen!!.headers["content-length"])
        assertEquals("application/json", seen!!.headers["content-type"])
    }

    @Test
    fun readsChunkedAnswersAndErrors() {
        handler = { _, out, n ->
            if (n == 1) {
                out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n7;x=y\r\n, world\r\n0\r\n\r\n".toByteArray())
            } else {
                respond(out, 409, "{\"error\":\"the VPN is off\"}")
            }
            true
        }
        assertEquals("hello, world", link.tryRequest("GET", "/a", "t", null, 5_000)!!.body)
        val e = link.tryRequest("GET", "/b", "t", null, 5_000)!!
        assertEquals(409, e.code)
        assertTrue(e.body.contains("the VPN is off"))
        assertEquals(1, connections.get())
    }

    @Test
    fun opensAgainAfterConnectionClose() {
        handler = { _, out, _ ->
            respond(out, 200, "{}", "Connection: close\r\n")
            false
        }
        link.tryRequest("GET", "/a", "t", null, 5_000)
        link.tryRequest("GET", "/b", "t", null, 5_000)
        assertEquals(2, connections.get())
    }

    // The core closed the kept connection without saying so (its idle
    // timeout): the next question is asked again on a new one.
    @Test
    fun retriesOnceOnAStaleConnection() {
        handler = { _, out, _ ->
            respond(out, 200, "{}")
            false
        }
        assertEquals(200, link.tryRequest("GET", "/a", "t", null, 5_000)!!.code)
        Thread.sleep(100)
        assertEquals(200, link.tryRequest("GET", "/b", "t", null, 5_000)!!.code)
        assertEquals(2, connections.get())
        assertEquals(2, requests.get())
    }

    // A question while another is on the link is not queued behind it.
    @Test
    fun busyLinkAnswersNull() {
        val inHandler = CountDownLatch(1)
        val release = CountDownLatch(1)
        handler = { _, out, n ->
            if (n == 1) {
                inHandler.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            respond(out, 200, "{}")
            true
        }
        val t = Thread { link.tryRequest("GET", "/slow", "t", null, 10_000) }
        t.start()
        assertTrue(inHandler.await(5, TimeUnit.SECONDS))
        assertNull(link.tryRequest("GET", "/fast", "t", null, 5_000))
        release.countDown()
        t.join(5_000)
        assertEquals(200, link.tryRequest("GET", "/after", "t", null, 5_000)!!.code)
    }

    // A cancelled caller ends its question; the link works on afterwards.
    @Test
    fun abortEndsTheQuestion() {
        val inHandler = CountDownLatch(1)
        handler = { _, out, n ->
            if (n == 1) {
                inHandler.countDown()
                Thread.sleep(3_000)
            }
            respond(out, 200, "{}")
            true
        }
        val tag = Any()
        var failed: Throwable? = null
        val t = Thread {
            try {
                link.tryRequest("GET", "/slow", "t", null, 10_000, tag)
            } catch (e: IOException) {
                failed = e
            }
        }
        t.start()
        assertTrue(inHandler.await(5, TimeUnit.SECONDS))
        link.abort(Any()) // not its tag: nothing happens
        Thread.sleep(50)
        assertTrue(t.isAlive)
        link.abort(tag)
        t.join(2_000)
        if (t.isAlive) fail("the question was not ended")
        assertTrue(failed is IOException)
        assertEquals(200, link.tryRequest("GET", "/after", "t", null, 5_000)!!.code)
    }

    @Test(expected = IOException::class)
    fun closedLinkRefuses() {
        link.close()
        link.tryRequest("GET", "/a", "t", null, 5_000)
    }
}
