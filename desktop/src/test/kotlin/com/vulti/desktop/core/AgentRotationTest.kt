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
        // A step where no password went in leaves it armed for the next step.
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to fill["rotation"],
            "filled" to mapOf("current_password" to false, "new_password_fields" to 0L)), d.model.browserActions)
        assertEquals("armed", tool(d, "vulti_rotation_status", mapOf("rotation_id" to rot["rotation_id"]))["state"])
        assertNotNull(BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "shop.example"), d.model.browserActions, fromBrowser = true)["fill"], "the next step gets the fill")
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to fill["rotation"],
            "filled" to mapOf("current_password" to true, "new_password_fields" to 2L)), d.model.browserActions)
        val status = tool(d, "vulti_rotation_status", mapOf("rotation_id" to rot["rotation_id"]))
        assertEquals("filled", status["state"])
        assertEquals(2L, (status["filled"] as Map<*, *>)["new_password_fields"])

        // The login's alternate site (the user's: a Get used there) is its site too.
        tool(d, "vulti_arm_fill", mapOf("rotation_id" to rot["rotation_id"], "form" to "change"))
        assertNull(BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "account.shop-id.example"), d.model.browserActions, fromBrowser = true)["fill"], "not an alternate site yet")
        assertEquals(true, BrowserRequests.handle(mapOf("type" to "used", "host" to "shop.example", "username" to "me", "on" to "account.shop-id.example"), d.model.browserActions)["added"])
        assertNull(BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "shop-id.example.evil.com"), d.model.browserActions, fromBrowser = true)["fill"], "a lookalike gets nothing")
        // The status names the sites that asked while armed and are not the login's.
        assertEquals(listOf("account.shop-id.example", "shop-id.example.evil.com"), tool(d, "vulti_rotation_status", mapOf("rotation_id" to rot["rotation_id"]))["other_sites_asked"])
        @Suppress("UNCHECKED_CAST")
        val onAlt = BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "account.shop-id.example"), d.model.browserActions, fromBrowser = true)["fill"] as JsonObject
        assertEquals(pending.password, onAlt["new"])
        // Nothing filled, with the reason (one Vulti knows; any other word is dropped): armed again.
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to onAlt["rotation"],
            "filled" to mapOf("current_password" to false, "new_password_fields" to 0L, "reason" to "sign_up_form")), d.model.browserActions)
        val why = tool(d, "vulti_rotation_status", mapOf("rotation_id" to rot["rotation_id"]))
        assertEquals("armed" to "sign_up_form", why["state"] to (why["filled"] as Map<*, *>)["reason"])
        @Suppress("UNCHECKED_CAST")
        val again = BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "shop.example"), d.model.browserActions, fromBrowser = true)["fill"] as JsonObject
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to again["rotation"],
            "filled" to mapOf("current_password" to true, "new_password_fields" to 2L, "reason" to "anything else")), d.model.browserActions)
        assertNull((tool(d, "vulti_rotation_status", mapOf("rotation_id" to rot["rotation_id"]))["filled"] as Map<*, *>)["reason"])
        // Once the form is sent: what the page did.
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to again["rotation"],
            "filled" to mapOf("current_password" to true, "new_password_fields" to 2L, "after_submit" to mapOf("left_form" to true, "asks_code" to true))), d.model.browserActions)
        val sent = tool(d, "vulti_rotation_status", mapOf("rotation_id" to rot["rotation_id"]))
        assertEquals("filled", sent["state"])
        assertEquals(mapOf("left_form" to true, "error_shown" to false, "asks_code" to true), (sent["filled"] as Map<*, *>)["after_submit"])

        // Commit: the login has the new password; the old one is in its history.
        assertEquals("committed", tool(d, "vulti_commit_rotation", mapOf("rotation_id" to rot["rotation_id"]))["state"])
        val e = d.await("new password") { s -> login(s.entries, "shop.example")?.password == pending.password }.let { login(it.entries, "shop.example")!! }
        assertEquals(listOf("password1"), e.passwordHistory.map { it.password })
        assertTrue(d.await("settled") { it.pending.isEmpty() }.pending.isEmpty())

        // A login it was not given is refused.
        val bank = login(d.state.entries, "bank.example")!!
        assertTrue(toolError(d, "vulti_start_rotation", mapOf("login_id" to bank.id)).startsWith("That login is not one"))

        // While it holds, idle time does not lock (SPEC.md 6.22).
        d.now.addAndGet(AUTO_LOCK_MS + 1_000)
        d.model.idleCheckNow()
        Thread.sleep(200)
        assertTrue(d.state.unlocked, "no idle lock while an agent has access")

        // A lock pauses it: the agent is told Vulti is locked, and the next
        // unlock of the same vault carries it on.
        d.lock()
        assertEquals(AgentRotations.LOCKED, toolError(d, "vulti_list_logins"))
        assertNotNull(d.state.agentGrant, "the grant waits for the next unlock")
        unlockHosted(d, a)
        assertTrue(tool(d, "vulti_list_logins").toString().contains("shop.example"), "carried on after the unlock")

        // Its time runs out: idle time locks again.
        d.now.addAndGet(31 * 60_000)
        d.model.idleCheckNow()
        assertNull(d.await("banner gone") { it.agentGrant == null }.agentGrant)
        d.model.touch()
        d.now.addAndGet(AUTO_LOCK_MS + 1_000)
        d.model.idleCheckNow()
        d.screen<Screen.Home>("auto-locked")
        assertTrue(toolError(d, "vulti_list_logins").startsWith("No access yet"))
        unlockHosted(d, a)
        lockBoth(d, a)
    }

    @Test fun anAgentMakesACodeAWalletEntryAndClearsAPasswordUsername() {
        val (d, _, _) = newVault()
        d.add("twofa.example", "jo", "pw-twofa-1")
        d.add("wallet.example", "", "wallet-pass-9")
        d.add("pwuser.example", "Tiger!", "pw-user-2")
        mcp(d, "initialize", mapOf("protocolVersion" to "2025-06-18"))
        requestAccess(d) { ask -> ask.logins.map { it.id }.toSet() }
        val twofa = login(d.state.entries, "twofa.example")!!
        val wallet = login(d.state.entries, "wallet.example")!!
        val pwUser = login(d.state.entries, "pwuser.example")!!
        tool(d, "vulti_note", mapOf("login_id" to twofa.id, "add" to "recovery: ask support"))
        tool(d, "vulti_note", mapOf("login_id" to twofa.id, "add" to "2FA: JBSW Y3DP EHPK 3PXP"))
        tool(d, "vulti_note", mapOf("login_id" to wallet.id, "add" to "words in the safe"))

        // A setup key in the notes becomes the login's code.
        assertTrue(toolError(d, "vulti_move_secret", mapOf("login_id" to twofa.id, "type" to "Code", "part" to "recovery: ask support"))
            .startsWith("That is not a 2FA setup key"))
        val coded = tool(d, "vulti_move_secret", mapOf("login_id" to twofa.id, "type" to "Code", "part" to "JBSW Y3DP EHPK 3PXP"))
        assertFalse(Json.write(coded).contains("JBSW"), "no value reaches the agent")
        val t = d.await("coded") { st -> st.entries.any { it.id == twofa.id && it.totp != null } }.entries.first { it.id == twofa.id }
        val want = uniffi.vulti_ffi.totpCode(uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "", ""), 59uL).code
        assertEquals(want, uniffi.vulti_ffi.totpCode(t.totp!!, 59uL).code)
        assertFalse("JBSW" in t.notes, "the key leaves the notes: ${t.notes.length}")
        assertTrue("recovery: ask support" in t.notes)
        assertTrue(toolError(d, "vulti_move_secret", mapOf("login_id" to twofa.id, "type" to "Code", "part" to "recovery: ask support"))
            .startsWith("The login has a code already"))

        // A wallet's password saved as a login: a private key, the login retired.
        val converted = tool(d, "vulti_convert", mapOf("login_id" to wallet.id, "type" to "Private key"))
        assertFalse(Json.write(converted).contains("wallet-pass"), "no value reaches the agent")
        val st = d.await("converted") { s -> s.entries.any { it.id == converted["entry_id"] } && s.entries.any { it.id == wallet.id && it.retiredAt != 0uL } }
        val key = st.entries.first { it.id == converted["entry_id"] }
        assertEquals("wallet-pass-9", key.item?.fields?.get("secret"))
        assertEquals("Private key", key.item?.fields?.get("type"))
        assertEquals("wallet.example", key.item?.title)
        assertEquals("Site: wallet.example\n\nwords in the safe", key.notes)

        // A password saved as the username: a secure note, the username cleared.
        val cleared = tool(d, "vulti_move_secret", mapOf("login_id" to pwUser.id, "type" to "Secure note", "from" to "username"))
        assertEquals(true, cleared["username_cleared"])
        val pu = d.await("cleared") { s -> s.entries.any { it.id == pwUser.id && it.username.isEmpty() } }
        assertEquals("Tiger!", pu.entries.first { it.id == cleared["entry_id"] }.notes)
        assertEquals("pw-user-2", pu.entries.first { it.id == pwUser.id }.password)
        assertEquals(0uL, pu.entries.first { it.id == pwUser.id }.retiredAt)
    }

    @Test fun anAgentMovesSecretsOutOfALoginWithoutTheirValues() {
        val (d, a, _) = newVault()
        d.add("weak.example", "me", "password1")
        d.add("bank.example", "me", "Correct-Horse-Battery-Staple-9")
        mcp(d, "initialize", mapOf("protocolVersion" to "2025-06-18"))
        @Suppress("UNCHECKED_CAST")
        val tools = mcp(d, "tools/list")["tools"] as List<JsonObject>
        assertTrue(tools.any { it["name"] == "vulti_move_secret" } && tools.any { it["name"] == "vulti_add_secret" })
        requestAccess(d) { ask -> setOf(ask.logins.first { it.site == "weak.example" }.id) }
        val weak = login(d.state.entries, "weak.example")!!
        val bank = login(d.state.entries, "bank.example")!!
        tool(d, "vulti_note", mapOf("login_id" to weak.id, "add" to "seed: alpha beta gamma"))
        tool(d, "vulti_note", mapOf("login_id" to weak.id, "add" to "api key: K-123"))

        assertTrue(toolError(d, "vulti_move_secret", mapOf("login_id" to bank.id, "type" to "Private key")).startsWith("That login is not one"))
        assertTrue(toolError(d, "vulti_move_secret", mapOf("login_id" to weak.id, "type" to "Password")).startsWith("type is one of"))
        assertTrue("part is not in" in toolError(d, "vulti_move_secret", mapOf("login_id" to weak.id, "type" to "Private key", "part" to "not there")))

        // A site that moved and a username fixed: old and new back.
        assertTrue(toolError(d, "vulti_set_site", mapOf("login_id" to bank.id, "url" to "x.com")).startsWith("That login is not one"))
        assertTrue(toolError(d, "vulti_set_site", mapOf("login_id" to weak.id, "url" to "not a site")).startsWith("url is not a site"))
        val site = tool(d, "vulti_set_site", mapOf("login_id" to weak.id, "url" to "https://login.weak-new.example/signin?x=1"))
        assertEquals("https://weak.example/", site["old"])
        assertEquals("https://login.weak-new.example/signin", site["new"])
        val m = d.await("moved") { st -> st.entries.any { it.id == weak.id && it.host == "login.weak-new.example" } }.entries.first { it.id == weak.id }
        assertEquals("https://login.weak-new.example/signin", m.loginUrl)
        assertEquals("password1", m.password)
        val user = tool(d, "vulti_set_username", mapOf("login_id" to weak.id, "username" to " me@hotmail.com "))
        assertEquals("me", user["old"]); assertEquals("me@hotmail.com", user["new"])
        tool(d, "vulti_set_site", mapOf("login_id" to weak.id, "url" to "weak.example"))
        tool(d, "vulti_set_username", mapOf("login_id" to weak.id, "username" to "me"))
        val back = d.await("back") { st -> st.entries.any { it.id == weak.id && it.host == "weak.example" && it.username == "me" } }.entries.first { it.id == weak.id }
        assertNull(back.loginUrl, "just a domain leaves no login page")
        val forum = tool(d, "vulti_set_site", mapOf("login_id" to weak.id, "url" to "https://weak.example/index.php?action=login&sid=9f8e7d6c5b"))
        assertEquals("https://weak.example/index.php?action=login", forum["new"], "a query naming the page stays, a session id does not")
        tool(d, "vulti_set_site", mapOf("login_id" to weak.id, "url" to "weak.example"))
        d.await("back again") { st -> st.entries.any { it.id == weak.id && it.loginUrl == null } }

        // One secret of several: a secret key of its type; the answer has no value.
        val moved = tool(d, "vulti_move_secret", mapOf("login_id" to weak.id, "type" to "Private key",
            "part" to "seed: alpha beta gamma", "title" to "Wallet seed (weak.example)"))
        assertFalse(Json.write(moved).contains("alpha"), "no value reaches the agent")
        val seed = d.await("the seed") { s -> s.entries.any { it.id == moved["entry_id"] } }.entries.first { it.id == moved["entry_id"] }
        assertEquals("secret", seed.item?.kind)
        assertEquals("Private key", seed.item?.fields?.get("type"))
        assertEquals("seed: alpha beta gamma", seed.item?.fields?.get("secret"))
        assertEquals("Wallet seed (weak.example)", seed.item?.title)
        assertEquals("api key: K-123", d.await("notes") { s -> login(s.entries, "weak.example")?.notes == "api key: K-123" }.let { login(it.entries, "weak.example")!!.notes })

        // The rest by default, titled by site and username; retire retires the login.
        val rest = tool(d, "vulti_move_secret", mapOf("login_id" to weak.id, "type" to "API key", "retire" to true))
        assertEquals("weak.example · me", rest["title"])
        assertEquals(true, rest["retired"])
        val s = d.await("retired") { st -> st.entries.any { it.id == weak.id && it.retiredAt != 0uL } }
        assertEquals("", s.entries.first { it.id == weak.id }.notes)
        assertEquals("API key", s.entries.first { it.id == rest["entry_id"] }.item?.fields?.get("type"))

        // A new one, from the agent's own text: a secure note too.
        val added = tool(d, "vulti_add_secret", mapOf("type" to "Secure note", "title" to "Thornode API keys", "text" to "infura: x"))
        assertEquals("note", d.await("added") { st -> st.entries.any { it.id == added["entry_id"] } }.entries.first { it.id == added["entry_id"] }.item?.kind)
        assertEquals("It needs a title.", toolError(d, "vulti_add_secret", mapOf("type" to "API key", "title" to " ", "text" to "x")))
        lockBoth(d, a)
    }

    @Test fun aRotationFromAnEarlierPasswordRepairsAKeptOneTheSiteNeverGot() {
        val (d, _, _) = newVault()
        d.add("shop.example", "me", "password1")
        requestAccess(d) { ask -> ask.logins.map { it.id }.toSet() }
        val id = login(d.state.entries, "shop.example")!!.id
        fun fill(): JsonObject {
            @Suppress("UNCHECKED_CAST")
            return BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "shop.example"), d.model.browserActions, fromBrowser = true)["fill"] as JsonObject
        }
        fun changed(rot: Map<*, *>) {
            tool(d, "vulti_arm_fill", mapOf("rotation_id" to rot["rotation_id"], "form" to "change"))
            val f = fill()
            BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to f["rotation"],
                "filled" to mapOf("current_password" to true, "new_password_fields" to 2L)), d.model.browserActions)
        }
        // A new password kept in Vulti (the site never got it): password1 is in its history.
        val first = tool(d, "vulti_start_rotation", mapOf("login_id" to id))
        changed(first)
        tool(d, "vulti_commit_rotation", mapOf("rotation_id" to first["rotation_id"]))
        val kept = d.await("kept") { s -> login(s.entries, "shop.example")?.password != "password1" }.let { login(it.entries, "shop.example")!!.password }
        // password_index 1: the sign-in and the change form get password1.
        val rep = tool(d, "vulti_start_rotation", mapOf("login_id" to id, "password_index" to 1L))
        tool(d, "vulti_arm_fill", mapOf("rotation_id" to rep["rotation_id"], "form" to "login"))
        assertEquals("password1", fill()["current"])
        tool(d, "vulti_abort_rotation", mapOf("rotation_id" to rep["rotation_id"]))
        assertEquals(kept, d.await("as it was") { it.pending.isEmpty() }.let { login(it.entries, "shop.example")!!.password })
        val rep2 = tool(d, "vulti_start_rotation", mapOf("login_id" to id, "password_index" to 1L))
        tool(d, "vulti_arm_fill", mapOf("rotation_id" to rep2["rotation_id"], "form" to "change"))
        val f = fill()
        assertEquals("password1", f["current"])
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to f["rotation"],
            "filled" to mapOf("current_password" to true, "new_password_fields" to 2L)), d.model.browserActions)
        assertEquals("committed", tool(d, "vulti_commit_rotation", mapOf("rotation_id" to rep2["rotation_id"]))["state"])
        d.await("repaired") { s -> login(s.entries, "shop.example")?.password == f["new"] }
        // Aborted after the change form had it: kept in Review, flagged; the login unchanged.
        val late = tool(d, "vulti_start_rotation", mapOf("login_id" to id))
        tool(d, "vulti_arm_fill", mapOf("rotation_id" to late["rotation_id"], "form" to "change"))
        val lf = fill()
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to lf["rotation"],
            "filled" to mapOf("current_password" to true, "new_password_fields" to 2L)), d.model.browserActions)
        val ab = tool(d, "vulti_abort_rotation", mapOf("rotation_id" to late["rotation_id"]))
        assertEquals("aborted", ab["state"]); assertNotNull(ab["kept_for_review"])
        val st = d.await("kept for review") { s -> s.pending.any { it.password == lf["new"] } }
        assertTrue(st.pending.single { it.password == lf["new"] }.agentChange)
        assertEquals(f["new"], login(st.entries, "shop.example")!!.password)
        assertTrue(toolError(d, "vulti_start_rotation", mapOf("login_id" to id, "password_index" to 5L)).startsWith("password_index is 0 to 4"))
    }

    @Test fun anAgentChecksASignInListsSettlesAndRetiresWhatItMade() {
        val (d, _, _) = newVault()
        d.add("shop.example", "me", "password1")
        d.add("wallet.example", "", "seed-pass")
        requestAccess(d) { ask -> ask.logins.map { it.id }.toSet() }
        val id = login(d.state.entries, "shop.example")!!.id
        fun fill(): JsonObject {
            @Suppress("UNCHECKED_CAST")
            return BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to "shop.example"), d.model.browserActions, fromBrowser = true)["fill"] as JsonObject
        }
        fun filled(f: JsonObject, current: Boolean, new: Long) = BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to f["rotation"],
            "filled" to mapOf("current_password" to current, "new_password_fields" to new)), d.model.browserActions)
        // A reset page's new boxes under a "login" arm, reported late: abort keeps it in Review.
        val rot = tool(d, "vulti_start_rotation", mapOf("login_id" to id))
        tool(d, "vulti_arm_fill", mapOf("rotation_id" to rot["rotation_id"], "form" to "login"))
        val f = fill()
        tool(d, "vulti_arm_fill", mapOf("rotation_id" to rot["rotation_id"], "form" to "login"))
        filled(f, current = false, new = 2L)
        val ab = tool(d, "vulti_abort_rotation", mapOf("rotation_id" to rot["rotation_id"]))
        assertEquals("kept in Review for the user", ab["new_password"])
        // Listed (no password), kept only with site_took_it.
        @Suppress("UNCHECKED_CAST")
        val list = d.await("listed") { it.pending.isNotEmpty() }.let { tool(d, "vulti_list_pending")["pending"] as List<JsonObject> }
        val p = list.single()
        assertEquals(true, p["agent_change"]); assertNull(p["password"]); assertTrue((p["source"] as String).startsWith("rotation "))
        assertTrue(toolError(d, "vulti_settle_pending", mapOf("pending_id" to p["pending_id"], "action" to "keep")).startsWith("An agent's new password: keep it only once"))
        // A sign-in check with the pending password: one login fill, no new one, done once a password went in.
        val chk = tool(d, "vulti_check_signin", mapOf("login_id" to id, "pending" to true))
        assertEquals("sign-in check", chk["kind"])
        val cf = fill()
        assertEquals(f["new"], cf["current"]); assertEquals("", cf["new"])
        filled(cf, current = true, new = 0L)
        assertEquals("done", tool(d, "vulti_rotation_status", mapOf("rotation_id" to chk["rotation_id"]))["state"])
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to cf["rotation"],
            "filled" to mapOf("current_password" to true, "new_password_fields" to 0L, "after_submit" to mapOf("error_shown" to true))), d.model.browserActions)
        assertEquals(true, ((tool(d, "vulti_rotation_status", mapOf("rotation_id" to chk["rotation_id"]))["filled"] as Map<*, *>)["after_submit"] as Map<*, *>)["error_shown"])
        tool(d, "vulti_settle_pending", mapOf("pending_id" to p["pending_id"], "action" to "keep", "site_took_it" to true))
        assertEquals(f["new"], d.await("kept") { s -> login(s.entries, "shop.example")?.password == f["new"] }.let { login(it.entries, "shop.example")!!.password })
        // The earlier password, by index.
        tool(d, "vulti_check_signin", mapOf("login_id" to id, "password_index" to 1L))
        assertEquals("password1", fill()["current"])
        // An entry it made by mistake is retired by its id; another is not.
        val wallet = login(d.state.entries, "wallet.example")!!.id
        val made = tool(d, "vulti_convert", mapOf("login_id" to wallet, "type" to "Private key"))
        assertEquals(true, tool(d, "vulti_retire", mapOf("entry_id" to made["entry_id"]))["retired"])
        assertTrue(toolError(d, "vulti_retire", mapOf("entry_id" to id)).startsWith("Only an entry you made"))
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
        // An open rotation's save is flagged: Review offers no Update for it, on every device.
        val held = tool(d, "vulti_start_rotation", mapOf("login_id" to id))
        val record = d.await("pending") { st -> st.pending.isNotEmpty() }.pending.single()
        assertTrue(record.agentChange, "flagged as an agent's, on every device")
        // Commit is refused until the change form had the new password.
        assertTrue(toolError(d, "vulti_commit_rotation", mapOf("rotation_id" to held["rotation_id"])).startsWith("The site's change form was never filled"))
        assertTrue(toolError(d, "vulti_start_rotation", mapOf("login_id" to id, "password_index" to 1L)).startsWith("This login has no password at that index"))
        // Kept by the user anyway, then aborted: said plainly.
        d.model.resolve(record, uniffi.vulti_ffi.SaveResolution.Update(id))
        d.await("kept") { it.pending.isEmpty() }
        assertTrue(toolError(d, "vulti_abort_rotation", mapOf("rotation_id" to held["rotation_id"])).startsWith("Not aborted cleanly: the user kept this new password"))
        assertEquals("aborted", tool(d, "vulti_rotation_status", mapOf("rotation_id" to held["rotation_id"]))["state"])
        // Left 15 minutes with no change form filled: dropped.
        tool(d, "vulti_start_rotation", mapOf("login_id" to id))
        d.await("pending") { it.pending.isNotEmpty() }
        d.now.addAndGet(AgentRotations.ABANDON_MS + 1)
        tool(d, "vulti_list_logins")
        assertTrue(d.await("dropped") { it.pending.isEmpty() }.pending.isEmpty())
        // End: one with no change form filled is dropped.
        tool(d, "vulti_start_rotation", mapOf("login_id" to id))
        d.await("pending again") { it.pending.isNotEmpty() }
        d.model.endAgent()
        assertNull(d.await("ended") { it.agentGrant == null }.agentGrant)
        assertTrue(d.await("dropped at end") { it.pending.isEmpty() }.pending.isEmpty())
        lockBoth(d, a)
    }

    /** A password a page was given may be on the site before the extension says so: however the change ends, it stays for the user. */
    @Test fun aPasswordTheSiteMayHaveIsNeverDropped() {
        val (d, a, _) = newVault()
        val sites = listOf("end.example", "asked.example", "abort.example", "again.example", "check.example", "empty.example")
        for (site in sites) d.add(site, "me", "password-$site")
        fun id(site: String) = login(d.state.entries, site)!!.id
        fun fill(host: String) = BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to host), d.model.browserActions, fromBrowser = true)["fill"]
        fun say(rotation: String, new: Long) = BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to rotation,
            "filled" to mapOf("current_password" to (new > 0), "new_password_fields" to new)), d.model.browserActions)
        fun start(site: String) = tool(d, "vulti_start_rotation", mapOf("login_id" to id(site)))["rotation_id"] as String
        fun arm(rotation: String, form: String = "change") = tool(d, "vulti_arm_fill", mapOf("rotation_id" to rotation, "form" to form))
        fun given(site: String) = start(site).also { arm(it); assertNotNull(fill(site), site) }
        fun kept() = d.state.pending.map { it.host }.toSet()
        requestAccess(d) { ask -> ask.logins.map { it.id }.toSet() }

        // Aborted before the extension's report.
        val aborted = tool(d, "vulti_abort_rotation", mapOf("rotation_id" to given("abort.example")))
        assertEquals("kept in Review for the user", aborted["new_password"])
        // Armed again with no report, then a new change of the same login.
        val again = given("again.example")
        arm(again, "login")
        assertTrue(toolError(d, "vulti_start_rotation", mapOf("login_id" to id("again.example"))).contains("has filled a form"))
        // In the change form, then armed to check the sign-in: the same.
        val check = given("check.example")
        say(check, 2)
        arm(check, "login")
        assertTrue(toolError(d, "vulti_start_rotation", mapOf("login_id" to id("check.example"))).contains("has filled a form"))
        // The extension found no box for it: the site can't have it.
        val empty = given("empty.example")
        say(empty, 0)
        assertEquals("dropped", tool(d, "vulti_abort_rotation", mapOf("rotation_id" to empty))["new_password"])
        // Left out by a new answer, and at the end of access, before the report.
        given("asked.example")
        requestAccess(d) { sites.map(::id).toSet() - id("asked.example") }
        given("end.example")
        d.model.endAgent()
        d.await("ended") { it.agentGrant == null }
        d.await("the empty one dropped") { s -> s.pending.none { it.host == "empty.example" } }
        assertEquals(sites.toSet() - "empty.example", kept())
        lockBoth(d, a)
    }

    /** Access given again without a login: its open change can't be filled or finished any more. */
    @Test fun aNewAnswerEndsTheChangesItLeavesOut() {
        val (d, a, _) = newVault()
        d.add("shop.example", "me", "password1")
        d.add("bank.example", "me", "password2")
        d.add("mail.example", "me", "password3")
        fun id(site: String) = login(d.state.entries, site)!!.id
        fun fill(host: String) = BrowserRequests.handle(mapOf("type" to "agent-fill", "host" to host), d.model.browserActions, fromBrowser = true)["fill"]
        fun start(site: String) = tool(d, "vulti_start_rotation", mapOf("login_id" to id(site)))["rotation_id"] as String
        fun arm(rotation: String) = tool(d, "vulti_arm_fill", mapOf("rotation_id" to rotation, "form" to "change"))
        requestAccess(d) { ask -> ask.logins.map { it.id }.toSet() }
        val shop = start("shop.example"); val bank = start("bank.example"); val mail = start("mail.example")
        // The mail site's change form got its new password; the shop's is armed.
        arm(mail)
        assertNotNull(fill("mail.example"))
        BrowserRequests.handle(mapOf("type" to "agent-filled", "rotation" to mail,
            "filled" to mapOf("current_password" to true, "new_password_fields" to 2L)), d.model.browserActions)
        arm(shop)
        d.await("three new passwords") { it.pending.size == 3 }

        requestAccess(d) { setOf(id("bank.example")) }
        assertNull(fill("shop.example"), "a login left out is not filled")
        for (gone in listOf(shop, mail)) for (t in listOf("vulti_rotation_status", "vulti_commit_rotation", "vulti_abort_rotation"))
            assertEquals("No such rotation.", toolError(d, t, mapOf("rotation_id" to gone)), t)
        // Never in a form: dropped. In a change form: the user settles it. Still allowed: goes on.
        assertEquals(setOf("bank.example", "mail.example"), d.await("the shop's dropped") { it.pending.size == 2 }.pending.map { it.host }.toSet())
        arm(bank)
        assertNotNull(fill("bank.example"), "a login still allowed goes on")
        assertEquals("password1", login(d.state.entries, "shop.example")!!.password)
        lockBoth(d, a)
    }

    /** Two vaults on this computer (SPEC.md 6.37): an agent's access is for the open one, never the other, whatever their names and logins. */
    @Test fun anAgentsAccessIsForTheOpenVaultNotTheOtherOne() {
        val (d, a, _) = newVault()
        d.add("shop.example", "me", "password1")
        val first = d.await("the first vault's login") { s -> s.entries.any { it.host == "shop.example" } }.entries.first { it.host == "shop.example" }
        d.lock()
        // A second vault with the same name and the same login.
        d.await("(+)") { it.homes.canAdd }
        d.model.addAnotherVault(false)
        d.await("its colour first") { it.homes.picking }
        d.model.colourPicked()
        d.screen<Screen.VaultName>("the new vault's name")
        val c = phone("Phone C"); val e = phone("Phone D")
        setup(d, c, e)
        d.await("two vaults") { it.homes.two && !it.homes.picking }
        d.add("shop.example", "me", "password2")
        val second = d.await("the second vault's login") { s -> s.entries.any { it.host == "shop.example" } }.entries.first { it.host == "shop.example" }
        assertTrue(first.id != second.id)

        @Suppress("UNCHECKED_CAST")
        val r = requestAccess(d) { ask ->
            assertEquals(listOf(second.id), ask.logins.map { it.id }, "only the open vault's logins are offered")
            ask.logins.map { it.id }.toSet()
        }["structuredContent"] as JsonObject
        @Suppress("UNCHECKED_CAST")
        assertEquals(listOf<Any?>(second.id), (r["logins"] as List<JsonObject>).map { it["login_id"] })
        // The other vault's login, by its id: refused, and nothing is begun on the same site and username here.
        val refused = toolError(d, "vulti_start_rotation", mapOf("login_id" to first.id))
        assertTrue(refused.startsWith("That login is not one the user allowed.") && refused.contains("another vault on this device"), refused)
        assertTrue(d.state.pending.isEmpty(), "no rotation was started on the open vault's login")
        assertFalse(tool(d, "vulti_list_logins").toString().contains(first.id))

        // The other vault brought to the front and opened: the access ends; it is not carried to a vault of the same name.
        // (From the list: the other vault comes to the front only from where a flow starts, never from under a login's page.)
        d.model.back()
        d.await("the list") { it.screen == Screen.VaultList }
        d.model.switchHome()
        d.await("the first vault in front, locked") { !it.unlocked && it.screen is Screen.Home && it.homes.front == 0 }
        assertTrue(eventually { c.link?.linked != true })
        c.lock()
        unlockHosted(d, a)
        assertEquals("Access ended: another vault is open. Ask again.", toolError(d, "vulti_start_rotation", mapOf("login_id" to second.id)))
        assertTrue(toolError(d, "vulti_start_rotation", mapOf("login_id" to first.id)).startsWith("No access yet"))
        assertTrue(d.state.pending.isEmpty())
        assertNull(d.await("the banner is gone") { it.agentGrant == null }.agentGrant)
        lockBoth(d, a)
    }
}
