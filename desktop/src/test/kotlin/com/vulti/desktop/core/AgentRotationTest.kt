// Agent password rotation on the desktop (docs/SPEC.md 6.22), on the real
// model: the MCP tools as `vulti-relay mcp` would send them, the access
// sheet answered in the app, the extension's agent-fill through the browser
// bridge's requests, and commit keeping the old password in history.
package com.vulti.desktop.core

import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentRotationTest : LoopbackHarness() {
    private var nextId = 1

    /** One MCP request, as a frame from the relay; the reply's result. */
    private fun mcp(d: Desk, method: String, params: JsonObject = emptyMap()): JsonObject {
        val req = mapOf("jsonrpc" to "2.0", "id" to nextId++, "method" to method, "params" to params)
        val reply = Json.parseObject(String(AgentMcpLocal.handleFrame(Json.write(req).toByteArray(), d.model.agent)))
        @Suppress("UNCHECKED_CAST")
        return reply["result"] as JsonObject
    }

    /** A tool's structured answer; fails the test on a tool error. */
    @Suppress("UNCHECKED_CAST")
    private fun tool(d: Desk, name: String, args: JsonObject = emptyMap()): JsonObject {
        val r = mcp(d, "tools/call", mapOf("name" to name, "arguments" to args))
        assertEquals(false, r["isError"], "$name: ${r["content"]}")
        return r["structuredContent"] as JsonObject
    }

    private fun toolError(d: Desk, name: String, args: JsonObject = emptyMap()): String {
        val r = mcp(d, "tools/call", mapOf("name" to name, "arguments" to args))
        assertEquals(true, r["isError"])
        @Suppress("UNCHECKED_CAST")
        return ((r["content"] as List<JsonObject>).first()["text"]) as String
    }

    /** vulti_request_access on its own thread (it waits for the sheet), answered with [allow]. */
    private fun requestAccess(d: Desk, allow: (AgentAsk) -> Set<String>?): JsonObject {
        val reply = java.util.concurrent.CompletableFuture<JsonObject>()
        Thread { reply.complete(mcp(d, "tools/call", mapOf("name" to "vulti_request_access", "arguments" to mapOf("reason" to "Change weak passwords")))) }.start()
        val ask = d.await("the access sheet") { it.agentAsk != null }.agentAsk!!
        assertEquals("Change weak passwords", ask.reason)
        val ids = allow(ask)
        if (ids == null) d.model.declineAgent() else d.model.answerAgent(ids, 30)
        return reply.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    @Test fun anAgentChangesAPasswordItNeverSees() {
        val (d, a, _) = newVault()
        d.add("shop.example", "me", "password1")
        d.add("bank.example", "me", "Correct-Horse-Battery-Staple-9")
        val init = mcp(d, "initialize", mapOf("protocolVersion" to "2025-06-18"))
        assertEquals("vulti", (init["serverInfo"] as Map<*, *>)["name"])
        assertTrue(toolError(d, "vulti_list_logins").startsWith("No access yet"))

        // Declined: no access.
        val no = requestAccess(d) { null }
        assertEquals(true, no["isError"])
        assertNull(d.state.agentGrant)

        // Allowed, the weak one picked for it; no password in what the agent gets.
        @Suppress("UNCHECKED_CAST")
        val r = requestAccess(d) { ask ->
            val weak = ask.logins.first { it.site == "shop.example" }
            assertTrue(weak.id in ask.suggested, "a weak password is picked to start with")
            setOf(weak.id)
        }["structuredContent"] as JsonObject
        assertFalse(Json.write(r).contains("password1"), "no password reaches the agent")
        @Suppress("UNCHECKED_CAST")
        val login = (r["logins"] as List<JsonObject>).single()
        assertEquals("shop.example", login["site"])
        assertEquals(true, login["weak"])
        val g = d.await("the banner") { it.agentGrant != null }.agentGrant!!
        assertEquals(1, g.logins)

        // Start: the new password is a pending save at once.
        val rot = tool(d, "vulti_start_rotation", mapOf("login_id" to login["login_id"], "kind" to "characters", "length" to 16L))
        assertEquals("started", rot["state"])
        val pending = d.await("pending save") { it.pending.isNotEmpty() }.pending.single()
        assertEquals("shop.example", pending.host)
        assertEquals(16, pending.password.length)

        // Not armed: the extension gets nothing.
        assertNull(BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "shop.example"), d.model.browserActions, fromBrowser = true)["fill"])
        tool(d, "vulti_arm_fill", mapOf("rotation_id" to rot["rotation_id"], "form" to "change"))
        // Another site's page gets nothing; the login's own site gets the fill, once.
        assertNull(BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "evil.example"), d.model.browserActions, fromBrowser = true)["fill"])
        // A relay that no browser started gets nothing, and the change stays armed for the browser.
        assertNull(BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "www.shop.example"), d.model.browserActions)["fill"])
        @Suppress("UNCHECKED_CAST")
        val fill = BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "www.shop.example"), d.model.browserActions, fromBrowser = true)["fill"] as JsonObject
        assertEquals("password1", fill["current"])
        assertEquals(pending.password, fill["new"])
        assertNull(BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "shop.example"), d.model.browserActions, fromBrowser = true)["fill"], "once per arm")
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to fill["rotation"],
            "filled" to mapOf("current_password" to true, "new_password_fields" to 2L)), d.model.browserActions)
        val status = tool(d, "vulti_rotation_status", mapOf("rotation_id" to rot["rotation_id"]))
        assertEquals("filled", status["state"])
        assertEquals(2L, (status["filled"] as Map<*, *>)["new_password_fields"])

        // Commit: the login has the new password; the old one is in its history.
        assertEquals("committed", tool(d, "vulti_commit_rotation", mapOf("rotation_id" to rot["rotation_id"]))["state"])
        val e = d.await("new password") { s -> login(s.entries, "shop.example")?.password == pending.password }.let { login(it.entries, "shop.example")!! }
        assertEquals(listOf("password1"), e.passwordHistory.map { it.password })
        assertTrue(d.await("settled") { it.pending.isEmpty() }.pending.isEmpty())

        // A login it was not given is refused; locking ends the access.
        val bank = login(d.state.entries, "bank.example")!!
        assertTrue(toolError(d, "vulti_start_rotation", mapOf("login_id" to bank.id)).startsWith("That login is not one"))
        d.lock()
        assertNull(d.await("banner gone") { it.agentGrant == null }.agentGrant)
        assertTrue(toolError(d, "vulti_list_logins").startsWith("No access yet"))
        unlockHosted(d, a)
        lockBoth(d, a)
    }

    @Test fun endAndAbortLeaveTheOldPassword() {
        val (d, a, _) = newVault()
        d.add("shop.example", "me", "password1")
        requestAccess(d) { ask -> ask.logins.map { it.id }.toSet() }
        val id = login(d.state.entries, "shop.example")!!.id
        val rot = tool(d, "vulti_start_rotation", mapOf("login_id" to id))
        assertEquals("aborted", tool(d, "vulti_abort_rotation", mapOf("rotation_id" to rot["rotation_id"]))["state"])
        assertTrue(d.await("rejected") { it.pending.isEmpty() }.pending.isEmpty())
        assertEquals("password1", login(d.state.entries, "shop.example")!!.password)
        // An open rotation stays a pending save when the agent's access ends.
        tool(d, "vulti_start_rotation", mapOf("login_id" to id))
        d.model.endAgent()
        assertNull(d.await("ended") { it.agentGrant == null }.agentGrant)
        assertNotNull(d.await("still pending") { it.pending.isNotEmpty() }.pending.single())
        lockBoth(d, a)
    }
}
