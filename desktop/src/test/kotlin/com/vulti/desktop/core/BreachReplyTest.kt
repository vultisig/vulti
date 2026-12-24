// The breach check's real request (engine Health.kt), to a server on this
// computer, never the network: what it says, and which replies are refused.
package com.vulti.desktop.core

import com.sun.net.httpserver.HttpServer
import com.vulti.engine.BreachCheck
import com.vulti.engine.Health
import com.vulti.engine.PasswordImport
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BreachReplyTest {
    private val asked = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x ->
            asked += "${x.requestURI} ${x.requestHeaders.getFirst("Add-Padding")}"
            val max = BreachCheck.MAX_REPLY
            try {
                when (x.requestURI.path) {
                    "/full" -> { x.sendResponseHeaders(200, max.toLong()); x.responseBody.write(ByteArray(max) { 65 }) }
                    "/long" -> { x.sendResponseHeaders(200, 0); x.responseBody.write(ByteArray(max + 1) { 65 }) }
                    "/away" -> { x.responseHeaders.add("Location", "http://localhost:${address.port}/full"); x.sendResponseHeaders(302, -1) }
                    else -> x.sendResponseHeaders(503, -1)
                }
            } catch (_: IOException) {} // the reader stopped, as it should
            x.close()
        }
        start()
    }
    @AfterTest fun stop() = server.stop(0)
    private fun get(path: String) = BreachCheck.get(URL("http://127.0.0.1:${server.address.port}/$path"))

    @Test fun aReplyIsReadUpToOneMebibyte() {
        assertEquals(BreachCheck.MAX_REPLY, get("full").length)
        assertEquals(listOf("/full true"), asked)
        assertFailsWith<IOException> { get("long") }
        assertFailsWith<IOException> { get("busy") }
    }

    @Test fun aRedirectIsNotFollowed() {
        assertFailsWith<IOException> { get("away") }
        assertEquals(1, asked.size)
    }

    /** Not "not breached": the check says it is incomplete, and asks again. */
    @Test fun anOverLongReplyIsAFailedCheck() {
        val health = Health(fetch = { get("long") })
        val logins = listOf(PasswordImport.newEntry("example.com", "ann", "Summer2024!"))
        assertTrue(health.check(logins)); assertTrue(health.incomplete); assertEquals(0, health.held)
        health.check(logins)
        assertEquals(2, asked.size)
    }
}
