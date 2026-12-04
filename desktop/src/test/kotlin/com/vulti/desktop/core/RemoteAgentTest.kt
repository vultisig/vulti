// docs/REMOTE-AGENT.md over loopback: the owner's desktop shares two logins
// with vulti-agent; the agent joins with the share code, then Gets, Adds and
// Edits through its MCP tools; automatic sync brings the saves to the owner:
// the Add is taken in and shared, the Edit waits as a pending save.
package com.vulti.desktop.core

import com.vulti.desktop.agent.AgentMcp
import com.vulti.desktop.agent.AgentNet
import com.vulti.desktop.agent.RemoteAgent
import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import com.vulti.engine.Outcome
import uniffi.vulti_ffi.SaveResolution
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteAgentTest : LoopbackHarness() {
    private val agents = mutableListOf<RemoteAgent>()

    @kotlin.test.AfterTest fun closeAgents() = agents.forEach { it.close() }

    private fun agent() = RemoteAgent(Files.createTempDirectory("va"), "Grok bot",
        AgentNet(net.finder, net::advertiser, net.syncAdvertiser(), net.syncBrowser(), fast)).also { agents += it }

    private var nextId = 1
    @Suppress("UNCHECKED_CAST")
    private fun call(mcp: AgentMcp, tool: String, args: Map<String, Any?> = emptyMap()): Pair<String, Boolean> {
        val reply = Json.parseObject(mcp.handleLine(Json.write(mapOf("jsonrpc" to "2.0", "id" to nextId++, "method" to "tools/call",
            "params" to mapOf("name" to tool, "arguments" to args))))!!)
        val r = reply["result"] as JsonObject
        return ((r["content"] as List<JsonObject>).single()["text"] as String) to (r["isError"] as Boolean)
    }

    @Test fun ownerSharesAgentGetsAddsEdits() {
        val (d, _, _) = newVault()
        d.add("mail.example", "bot@mail.example", "old-pw", notes = "Recovery: the blue notebook")
        d.add("private.example", "me", "secret")
        val mail = login(d.state.entries, "mail.example")!!
        d.model.setShared(mail.id, true)
        d.await("shared") { mail.id in it.sharedIds }

        val agent = agent()
        val mcp = AgentMcp(agent)
        // Before joining: the tools say so.
        val (none, noneErr) = call(mcp, "vulti_get", mapOf("site" to "mail"))
        assertTrue(noneErr && none.startsWith("nothing shared yet"), none)

        // MCP basics.
        val init = Json.parseObject(mcp.handleLine("""{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")!!)
        assertEquals("2025-06-18", (init["result"] as JsonObject)["protocolVersion"])
        assertEquals(null, mcp.handleLine("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        @Suppress("UNCHECKED_CAST")
        val tools = ((Json.parseObject(mcp.handleLine("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")!!)["result"] as JsonObject)["tools"] as List<JsonObject>)
            .map { it["name"] }
        assertEquals(listOf("vulti_list", "vulti_get", "vulti_add", "vulti_edit", "vulti_retire", "vulti_label", "vulti_note", "vulti_generate_password", "vulti_need_code", "vulti_status", "vulti_cancel"), tools)

        // Join: the owner shows the share code (as text: Copy code), the agent answers it, the owner says Share.
        d.model.openSettings()
        d.screen<Screen.Settings>("settings")
        d.model.showShareCode()
        val code = d.screen<Screen.ShowCode>("share code") { it.title == "Scan with their device" }.qr
        val joined = LinkedBlockingQueue<Outcome>()
        thread(isDaemon = true) { joined.put(agent.join(code)) }
        assertEquals("Grok bot", d.screen<Screen.ShareAsk>("asked").name)
        d.model.answerShare(true)
        val o = joined.next()
        assertTrue(o is Outcome.SharedBy && o.from == "Test PC", "joined: $o")
        d.screen<Screen.Sharing>("shared with") { it.end == true && it.title == "Shared with Grok bot" }
        Thread.sleep(300)
        d.model.done()

        // Get: only what is shared, never a code.
        assertEquals("Shared sites (1):\nmail.example", call(mcp, "vulti_list").first)
        val got = call(mcp, "vulti_get", mapOf("site" to "mail")).first
        assertTrue("old-pw" in got && "bot@mail.example" in got, got)
        assertTrue("Recovery: the blue notebook" in got, "the owner's notes reach the agent: $got")
        assertTrue(call(mcp, "vulti_get", mapOf("site" to "private")).first.startsWith("No shared login"))
        assertTrue("2FA" in call(mcp, "vulti_need_code", mapOf("site" to "mail.example")).first)

        // Generate.
        val words = call(mcp, "vulti_generate_password").first
        assertTrue(words.length >= 12, words)
        val chars = call(mcp, "vulti_generate_password", mapOf("kind" to "characters", "length" to 24)).first
        assertEquals(24, chars.length)

        // Edit and Add, saved here first; Get gives the new password at once.
        val (edited, editErr) = call(mcp, "vulti_edit", mapOf("site" to "mail.example", "username" to "bot@mail.example", "password" to chars,
            "second_factor" to "email", "second_factor_detail" to "bot@mail.example"))
        assertFalse(editErr, edited)
        assertTrue(call(mcp, "vulti_edit", mapOf("site" to "mail.example", "username" to "bot@mail.example", "password" to chars,
            "second_factor" to "pigeon")).second, "an unknown second factor is refused")
        assertTrue(call(mcp, "vulti_get", mapOf("site" to "mail.example")).first.contains(chars))
        assertTrue(call(mcp, "vulti_edit", mapOf("site" to "mail.example", "username" to "nobody", "password" to "x")).second, "no such login")
        assertFalse(call(mcp, "vulti_add", mapOf("site" to "https://new.example/signup", "username" to "bot", "password" to "n3w-pw",
            "second_factor" to "sms", "second_factor_detail" to "+1 555 0100")).second)
        assertTrue(call(mcp, "vulti_add", mapOf("site" to "new.example", "username" to "bot", "password" to "again")).second, "already there: use edit")
        assertEquals(2, agent.unsynced())

        // Automatic sync: the saves reach the owner.
        agent.startSync()
        val taken = d.await("the add is taken in") { login(it.entries, "new.example") != null }
        assertTrue(login(taken.entries, "new.example")!!.id in taken.sharedIds, "and shared")
        assertEquals("sms", login(taken.entries, "new.example")!!.secondFactor?.method, "an added login keeps its second factor")
        val pending = d.await("the edit waits for the owner") { s -> s.pending.any { it.host == "mail.example" } }
            .pending.single { it.host == "mail.example" }
        assertEquals("bot@mail.example", pending.editOf)
        assertEquals("old-pw", login(d.state.entries, "mail.example")!!.password, "not changed until the owner keeps it")
        assertTrue(eventually { agent.unsynced() == 0 }, "delivered saves leave the agent")

        // The owner keeps it (Update): the old password goes to history, and the agent gets the update.
        d.model.resolve(pending, SaveResolution.Update(mail.id))
        val kept = d.await("updated") { login(it.entries, "mail.example")?.password == chars }
        assertEquals(uniffi.vulti_ffi.SecondFactor("email", "bot@mail.example"), login(kept.entries, "mail.example")!!.secondFactor,
            "a kept edit brings its second factor")
        assertTrue(eventually(20_000) { call(mcp, "vulti_list").first.contains("new.example") }, "the new login comes back in a package")
        assertTrue(call(mcp, "vulti_get", mapOf("site" to "mail.example")).first.contains(chars))
        assertTrue("Shared by Test PC" in call(mcp, "vulti_status").first)

        // Label (SPEC.md 6.29): applied by the owner's device at once, with nothing to review.
        assertTrue(call(mcp, "vulti_label", mapOf("site" to "mail.example", "username" to "bot@mail.example", "label" to "p".repeat(25))).second,
            "a label over 24 characters is refused")
        val (labelled, labelErr) = call(mcp, "vulti_label", mapOf("site" to "mail.example", "username" to "bot@mail.example", "label" to "work"))
        assertFalse(labelErr, labelled)
        val withLabel = d.await("labelled") { login(it.entries, "mail.example")?.label == "work" }
        assertTrue(withLabel.pending.none { it.host == "mail.example" }, "nothing to review")
        assertEquals(chars, login(withLabel.entries, "mail.example")!!.password, "nothing else changes")

        // A note: one line added under the owner's notes; nothing else changes. Replace needs the notes read.
        assertTrue(call(mcp, "vulti_get", mapOf("site" to "mail.example")).first.contains("\"notes\""), "get shows the notes")
        assertTrue(call(mcp, "vulti_note", mapOf("site" to "mail.example", "username" to "bot@mail.example", "replace" to "x")).second,
            "replace without was is refused")
        val before = login(d.state.entries, "mail.example")!!
        val (noted, noteErr) = call(mcp, "vulti_note", mapOf("site" to "mail.example", "username" to "bot@mail.example",
            "add" to "2FA by text\nmessage"))
        assertFalse(noteErr, noted)
        val note = d.await("the note waits for the owner") { st -> st.pending.any { it.host == "mail.example" } }
            .pending.single { it.host == "mail.example" }
        assertEquals(listOf("note_line"), note.changes)
        assertEquals(listOf("bot@mail.example", "Note added: 2FA by text message"), pendingChanges(note, d.state.entries))
        d.model.resolve(note, SaveResolution.Update(before.id))
        val withNote = d.await("noted") { st -> login(st.entries, "mail.example")?.notes?.endsWith("2FA by text message") == true }
        val after = login(withNote.entries, "mail.example")!!
        assertEquals(uniffi.vulti_ffi.withNoteLine(before.notes, "2FA by text message"), after.notes, "added under the notes")
        assertEquals(listOf(before.password, before.username, "work"), listOf(after.password, after.username, after.label),
            "nothing else changes")

        // Retire: asked here, it waits for the owner, who retires the login; nothing is deleted.
        assertTrue(call(mcp, "vulti_retire", mapOf("site" to "new.example", "username" to "nobody")).second, "no such login")
        val (asked, askErr) = call(mcp, "vulti_retire", mapOf("site" to "new.example", "username" to "bot"))
        assertFalse(askErr, asked)
        val retire = d.await("the retire waits for the owner") { s -> s.pending.any { it.host == "new.example" && it.retire } }
            .pending.single { it.host == "new.example" }
        assertEquals(listOf("bot", "Asked to retire: no longer used"), pendingChanges(retire, d.state.entries))
        val added = login(d.state.entries, "new.example")!!
        assertEquals(0uL, added.retiredAt, "not retired until the owner keeps it")
        d.model.resolve(retire, SaveResolution.Update(added.id))
        val retired = d.await("retired") { s -> s.entries.any { it.id == added.id && it.retiredAt != 0uL } }
        assertEquals("n3w-pw", retired.entries.single { it.id == added.id }.password, "nothing else changes")

        // A 2FA code: vulti_need_code asks the owner's devices; the owner's Send code answers it (SPEC.md 6.30).
        val otp = uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Otp", "bot")
        d.model.saveEntry(null, "otp.example", "bot", "otp-pw", "", true, otp)
        val withOtp = d.await("saved otp") { login(it.entries, "otp.example") != null }.let { login(it.entries, "otp.example")!! }
        d.model.setShared(withOtp.id, true)
        d.await("otp shared") { withOtp.id in it.sharedIds }
        var tries = 0
        while (!call(mcp, "vulti_get", mapOf("site" to "otp.example")).first.contains("otp-pw") && tries++ < 100) Thread.sleep(100)
        val answer = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { answer.put(call(mcp, "vulti_need_code", mapOf("site" to "otp.example")).first) }
        val codeAsked = d.await("the owner is asked") { it.memberAsk != null }.memberAsk!!
        assertEquals("Grok bot", codeAsked.ask.member)
        assertEquals("Grok bot", codeAsked.ask.agent)
        d.model.sendAskCode()
        d.await("sent") { it.memberAsk?.status == "Code sent to Grok bot." }
        val reply = answer.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
        val now = System.currentTimeMillis() / 1000
        val codes = listOf(now - 1, now, now + 1).map { uniffi.vulti_ffi.totpCode(otp, it.toULong()).code }
        assertTrue(codes.any { "\"code\":\"$it\"" in reply }, reply)
        d.model.dismissMemberAsk()

        val declined = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { declined.put(call(mcp, "vulti_need_code", mapOf("site" to "otp.example")).first) }
        d.await("asked again") { it.memberAsk?.status == null && it.memberAsk != null }
        d.model.declineAsk()
        val no = declined.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
        assertTrue("declined" in no, no)
    }

    /** The agent joins [d]'s vault with its share code; the owner says Share. */
    private fun join(d: Desk, agent: RemoteAgent) {
        d.model.openSettings()
        d.screen<Screen.Settings>("settings")
        d.model.showShareCode()
        val code = d.screen<Screen.ShowCode>("share code") { it.title == "Scan with their device" }.qr
        val joined = LinkedBlockingQueue<Outcome>()
        thread(isDaemon = true) { joined.put(agent.join(code)) }
        d.screen<Screen.ShareAsk>("asked")
        d.model.answerShare(true)
        assertTrue(joined.next() is Outcome.SharedBy)
        d.screen<Screen.Sharing>("shared with") { it.end == true }
        Thread.sleep(300)
        d.model.done()
    }

    @Suppress("UNCHECKED_CAST")
    private fun gotIds(json: String): List<String> = (Json.parse(json) as List<JsonObject>).map { it["id"] as String }

    /** Save ids in vulti_status, newest first, with their lines. */
    private fun statusSaves(mcp: AgentMcp): List<Pair<String, String>> =
        call(mcp, "vulti_status").first.lines().filter { it.startsWith("- ") }.map { it.removePrefix("- ").substringBefore(" · ") to it }

    @Test fun idsBatchLabelsStatusAndCancel() {
        val (d, _, _) = newVault()
        d.add("a.example", "alice-with-a-rather-long-name@a.example", "pw-a")
        d.add("b.example", "bob", "pw-b")
        d.add("c.example", "carol", "pw-c")
        val ids = listOf("a.example", "b.example", "c.example").map { login(d.state.entries, it)!!.id }
        ids.forEach { d.model.setShared(it, true) }
        d.await("shared") { s -> ids.all { it in s.sharedIds } }
        val agent = agent()
        val mcp = AgentMcp(agent, "9.9.9")
        join(d, agent)

        // Get gives each login's id, and finds a login by it.
        assertEquals(listOf(ids[0]), gotIds(call(mcp, "vulti_get", mapOf("site" to "a.example")).first))
        assertTrue("pw-b" in call(mcp, "vulti_get", mapOf("id" to ids[1])).first)
        assertTrue(call(mcp, "vulti_get", mapOf("id" to "nope")).second, "an unknown id is refused")

        // One call labels many: by id, by site and username, each with its own label or the call's.
        val (batch, batchErr) = call(mcp, "vulti_label", mapOf("label" to "finance", "logins" to listOf(
            ids[0], mapOf("id" to ids[1], "label" to "work"), mapOf("site" to "c.example", "username" to "carol"), "nope")))
        assertFalse(batchErr, batch)
        assertTrue(batch.startsWith("Labelled 3 of 4") && "id nope" in batch, batch)
        assertEquals(3, agent.unsynced())

        // An edit by id, then cancelled before delivery: Get gives the owner's password again.
        assertFalse(call(mcp, "vulti_edit", mapOf("id" to ids[1], "password" to "pw-b-new")).second)
        assertTrue("pw-b-new" in call(mcp, "vulti_get", mapOf("id" to ids[1])).first)
        val status = call(mcp, "vulti_status").first
        assertTrue(status.startsWith("vulti-agent 9.9.9."), status)
        val listed = statusSaves(mcp)
        assertEquals(4, listed.size, status)
        assertTrue(listed.all { "waiting to be delivered" in it.second }, status)
        assertTrue("new password" in listed[0].second && "label Finance" in listed[3].second, status)
        val (cancelled, cancelErr) = call(mcp, "vulti_cancel", mapOf("save" to listed[0].first))
        assertFalse(cancelErr, cancelled)
        assertTrue("pw-b\"" in call(mcp, "vulti_get", mapOf("id" to ids[1])).first, "the owner's password again")
        assertTrue(call(mcp, "vulti_cancel", mapOf("save" to listed[0].first)).second, "only once")
        assertEquals(3, agent.unsynced())

        // Delivered: the labels apply with nothing to review; then an edit the owner keeps shows as kept.
        agent.startSync()
        d.await("labelled") { s -> listOf("finance", "work", "finance").zip(ids).all { (l, id) -> s.entries.single { it.id == id }.label == l } }
        assertTrue(eventually { agent.unsynced() == 0 })
        assertTrue(statusSaves(mcp).all { "delivered" in it.second }, call(mcp, "vulti_status").first)
        assertFalse(call(mcp, "vulti_edit", mapOf("id" to ids[2], "password" to "pw-c-new")).second)
        val pending = d.await("the edit waits") { s -> s.pending.any { it.host == "c.example" } }.pending.single { it.host == "c.example" }
        d.model.resolve(pending, SaveResolution.Update(ids[2]))
        assertTrue(eventually(20_000) { statusSaves(mcp).firstOrNull()?.second?.endsWith(" · kept") == true }, call(mcp, "vulti_status").first)
    }
}
