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
import com.vulti.engine.newEntryId
import uniffi.vulti_ffi.Entry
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

    /** [bot] false: joins as a member from before Ask first, which gets every shared password. */
    private fun agent(bot: Boolean = false, dir: java.nio.file.Path = Files.createTempDirectory("va")) = RemoteAgent(dir, "Grok bot",
        AgentNet(net.finder, net::advertiser, net.syncAdvertiser(), net.syncBrowser(), fast), asBot = bot).also { agents += it }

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
        assertEquals(listOf("vulti_list", "vulti_get", "vulti_need_logins", "vulti_add", "vulti_edit", "vulti_set_second_factor", "vulti_retire", "vulti_label", "vulti_note", "vulti_generate_password", "vulti_need_code", "vulti_status", "vulti_cancel"), tools)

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
        assertEquals("always (1):\nmail.example", call(mcp, "vulti_list").first)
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
        // The package that shows the add may be one sealed before the owner kept the edit: wait for the next.
        assertTrue(eventually(20_000) { call(mcp, "vulti_get", mapOf("site" to "mail.example")).first.contains(chars) },
            "the kept edit comes back in a package")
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

        // Where its 2FA goes, on its own: an edit that keeps the password; the owner keeps it.
        assertTrue(call(mcp, "vulti_set_second_factor", mapOf("site" to "mail.example", "username" to "bot@mail.example")).second,
            "a second factor is needed")
        val (set, setErr) = call(mcp, "vulti_set_second_factor", mapOf("site" to "mail.example", "username" to "bot@mail.example",
            "second_factor" to "sms", "second_factor_detail" to "+1 555 0199"))
        assertFalse(setErr, set)
        val sf = d.await("the second factor waits for the owner") { st -> st.pending.any { it.host == "mail.example" } }
            .pending.single { it.host == "mail.example" }
        assertEquals(listOf("second_factor"), sf.changes)
        d.model.resolve(sf, SaveResolution.Update(after.id))
        val withSf = d.await("second factor set") { st -> login(st.entries, "mail.example")?.secondFactor?.detail == "+1 555 0199" }
        val sfAfter = login(withSf.entries, "mail.example")!!
        assertEquals(listOf(after.password, after.notes, "sms"), listOf(sfAfter.password, sfAfter.notes, sfAfter.secondFactor?.method),
            "only the second factor changes")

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

        // A 2FA code: vulti_need_code asks the owner's devices; the owner's Share answers it and closes the ask (SPEC.md 6.30).
        val otp = uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Otp", "bot")
        d.model.saveEntry(null, "otp.example", "bot", "otp-pw", "", true, otp)
        val withOtp = d.await("saved otp") { login(it.entries, "otp.example") != null }.let { login(it.entries, "otp.example")!! }
        d.model.setShared(withOtp.id, true)
        d.await("otp shared") { withOtp.id in it.sharedIds }
        var tries = 0
        while (!call(mcp, "vulti_get", mapOf("site" to "otp.example")).first.contains("otp-pw") && tries++ < 100) Thread.sleep(100)
        val answer = LinkedBlockingQueue<String>()
        val raised = d.state.raise
        thread(isDaemon = true) { answer.put(call(mcp, "vulti_need_code", mapOf("site" to "otp.example")).first) }
        val codeAsked = d.await("the owner is asked") { it.memberAsk != null }.memberAsk!!
        assertEquals(raised + 1, d.state.raise, "the window comes to the front, once")
        assertEquals("Grok bot", codeAsked.ask.member)
        assertEquals("Grok bot", codeAsked.ask.agent)
        d.model.sendAskCode()
        d.await("sent and closed") { it.memberAsk == null }
        val reply = answer.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
        val now = System.currentTimeMillis() / 1000
        val codes = listOf(now - 1, now, now + 1).map { uniffi.vulti_ffi.totpCode(otp, it.toULong()).code }
        assertTrue(codes.any { "\"code\":\"$it\"" in reply }, reply)

        val declined = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { declined.put(call(mcp, "vulti_need_code", mapOf("site" to "otp.example")).first) }
        d.await("asked again") { it.memberAsk?.status == null && it.memberAsk != null }
        d.model.declineAsk()
        val no = declined.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
        assertTrue("declined" in no, no)

        // One username on two subdomains of a site: the code of the one asked for (SPEC.md 6.30).
        val subs = listOf("accounts.subs.example" to "JBSWY3DPEHPK3PXP", "admin.subs.example" to "GEZDGNBVGY3TQOJQ")
        subs.forEach { (host, secret) ->
            d.model.saveEntry(null, host, "bot", "pw-$host", "", true, uniffi.vulti_ffi.totpFromSecret(secret, "Sub", "bot"))
            val e = login(d.await("saved $host") { login(it.entries, host) != null }.entries, host)!!
            d.model.setShared(e.id, true)
            d.await("$host shared") { e.id in it.sharedIds }
        }
        subs.reversed().forEach { (host, secret) ->
            val code = LinkedBlockingQueue<String>()
            assertTrue(eventually(20_000) { "pw-$host" in call(mcp, "vulti_get", mapOf("site" to host)).first }, "the bot has $host")
            thread(isDaemon = true) { code.put(call(mcp, "vulti_need_code", mapOf("site" to host)).first) }
            assertEquals(host, d.await("asked about $host") { it.memberAsk != null }.memberAsk!!.ask.host)
            d.model.sendAskCode()
            val got = code.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
            val sec = System.currentTimeMillis() / 1000
            val t = uniffi.vulti_ffi.totpFromSecret(secret, "Sub", "bot")
            assertTrue((sec - 1..sec + 1).any { "\"code\":\"${uniffi.vulti_ffi.totpCode(t, it.toULong()).code}\"" in got }, got)
            d.await("closed") { it.memberAsk == null }
        }
        val (either, eitherErr) = call(mcp, "vulti_need_code", mapOf("site" to "subs.example"))
        assertTrue(eitherErr && subs.all { it.first in either }, "the site alone could be either: $either")
        assertTrue("No shared login" in call(mcp, "vulti_need_code", mapOf("site" to "mail.subs.example")).first, "another subdomain is not either of them")

        // Answered while no call waits: the next call tells the answer, and nothing pops up again.
        fun need() = call(mcp, "vulti_need_code", mapOf("site" to "otp.example", "wait_seconds" to 0)).first
        assertTrue("Still waiting" in need())
        d.await("asked with no call waiting") { it.memberAsk?.status == null && it.memberAsk != null }
        d.model.declineAsk()
        assertTrue(eventually(20_000) { agent.pendingCodeAsk() == null }, "the decline reaches the bot")
        val later = need()
        assertTrue(later.startsWith("The owner declined"), later)
        Thread.sleep(1_000)
        assertEquals(null, d.state.memberAsk, "nothing pops up again")
        assertTrue("Still waiting" in need(), "a call after that asks anew")
        d.await("a new ask") { it.memberAsk?.status == null && it.memberAsk != null }
        d.model.sendAskCode()
        assertTrue(eventually(20_000) { agent.pendingCodeAsk() == null }, "the code reaches the bot")
        val sent = need()
        assertTrue("\"code\":" in sent, sent)
    }

    /**
     * A shared secret key reaches a bot as ask first, on Always available too:
     * listed by id, title and type, its secret only while allowed (SPEC.md 6.33).
     */
    @Test fun secretKeyIsAskFirstForABot() {
        val (d, _, _) = newVault()
        d.add("open.example", "bot", "open-pw")
        val open = login(d.state.entries, "open.example")!!
        val secret = "sk-test-Zq81mVa4"
        d.model.saveItem(null, "secret", "OpenAI", mapOf("type" to "API key", "secret" to secret, "passphrase" to "pp-77"), "")
        d.await("key saved") { s -> s.entries.any { it.item?.kind == "secret" } }
        val key = d.state.entries.first { it.item?.kind == "secret" }
        listOf(open, key).forEach { d.model.setShared(it.id, true) }
        d.await("shared") { s -> open.id in s.sharedIds && key.id in s.sharedIds }
        val agent = agent(bot = true)
        val mcp = AgentMcp(agent)
        join(d, agent)
        val v = d.model.unlockedVault!!
        val member = v.sharedState().members.single()
        v.setAskFirst(member.id, false)
        agent.startSync()
        assertTrue(eventually(20_000) { "open-pw" in call(mcp, "vulti_get", mapOf("site" to "open.example")).first }, "Always available: logins whole")
        assertTrue(eventually(20_000) { "OpenAI" in call(mcp, "vulti_list").first }, "the key is listed")
        val listed = call(mcp, "vulti_list").first
        assertTrue("${key.id} · OpenAI (API key)" in listed && secret !in listed, listed)
        val before = call(mcp, "vulti_get", mapOf("id" to key.id)).first
        assertTrue("\"ask\":true" in before && secret !in before && "pp-77" !in before, before)
        val onDisk = Files.walk(agent.dir).use { w -> w.filter { Files.isRegularFile(it) }.toList() }
            .filter { f -> contains(Files.readAllBytes(f), secret.toByteArray()) }
        assertEquals(emptyList(), onDisk, "no file under the agent's folder holds the key")

        val answer = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { answer.put(call(mcp, "vulti_need_logins", mapOf("logins" to listOf(key.id),
            "purpose" to "use", "reason" to "Call the OpenAI API")).first) }
        assertTrue(eventually(20_000) { d.model.auto.loginAsks().isNotEmpty() }, "the owner's device has the ask")
        val ask = d.model.auto.loginAsks().single()
        assertEquals("Grok bot wants 1 secret key", com.vulti.engine.LoginAskWords.title(ask))
        assertEquals("OpenAI", com.vulti.engine.LoginAskWords.rowTitle(ask.logins.single()))
        assertEquals("API key", com.vulti.engine.LoginAskWords.rowDetail(ask.logins.single()))
        val g = d.model.auto.allowLogins(ask.id, listOf(key.id), 1_440)
        assertEquals(1, g?.keys)
        assertEquals("Using 1 secret key until 15:40", com.vulti.engine.LoginAskWords.grantLine(g!!, "15:40"))
        val reply = answer.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
        assertTrue(reply.startsWith("Allowed until"), reply)
        val now = call(mcp, "vulti_get", mapOf("id" to key.id)).first
        assertTrue(secret in now && "pp-77" in now && "allowed_until" in now, now)
        assertTrue(agent.grants().single().logins.all { it.password.isEmpty() && it.passphrase.isEmpty() }, "status carries no secret")
        assertTrue(eventually(20_000) { v.contents.activity.any { it.kind == "login_used" && it.site == "OpenAI" } }, "the use is in the owner's log")
        assertTrue(d.model.auto.endLoginAccess(ask.id))
        assertTrue(eventually(20_000) { call(mcp, "vulti_get", mapOf("id" to key.id)).first.let { "\"ask\":true" in it && secret !in it } },
            "End access takes the key away")
    }

    /**
     * An ask for logins shows while the vault it is of is open, and on its
     * locked home, where it names no one. The bot says what to tell the
     * owner in the same words for a locked vault, another vault open on that
     * device and no device at all: they would tell of a second vault.
     */
    @Test fun anAskNobodySeesTellsTheBotToHaveVultiOpened() {
        val (d, a, _) = newVault()
        d.add("bank.example", "bot", "b4nk-pw")
        val bank = login(d.state.entries, "bank.example")!!
        d.model.setShared(bank.id, true)
        d.await("shared") { bank.id in it.sharedIds }
        val agent = agent(bot = true)
        val mcp = AgentMcp(agent)
        join(d, agent)
        agent.startSync()
        val args = mapOf("logins" to listOf(bank.id), "purpose" to "use", "reason" to "Pay the bill", "wait_seconds" to 0)
        fun need() = call(mcp, "vulti_need_logins", args).first.replace(Regex("ask [0-9a-f-]{36}"), "ask ID")
        // vulti_status of the same bot, just started again.
        fun restarted(): String {
            val again = agent(bot = true, dir = agent.dir)
            again.startSync()
            Thread.sleep(1_500)
            return call(AgentMcp(again), "vulti_status").first.also { again.close() }
        }

        assertTrue(eventually(20_000) { agent.ownerUnlocked })
        assertTrue("Last reached the owner's Vulti open and unlocked: " in restarted())
        need()
        d.await("shown") { it.loginAsk != null }
        assertTrue("the ask is on their device" in need(), need())

        lockBoth(d, a)
        assertTrue(eventually(20_000) { !agent.ownerUnlocked })
        val locked = need()
        assertTrue("has not seen this yet" in locked && "Please open Vulti" in locked && "If my request doesn't show, unlock Vulti" in locked && "use 1 login" in locked, locked)
        assertTrue("Please open Vulti" in call(mcp, "vulti_status").first)
        assertEquals(null, d.state.loginAsk)
        d.await("the locked home says that a bot asks") { it.lockedAsk != null }
        assertEquals(locked, need(), "the bot is not told that it shows there")
        val lockedStatus = restarted()
        assertTrue("has not been reached open and unlocked since this started" in lockedStatus, lockedStatus)

        // Another vault open on that computer.
        d.await("(+) is offered") { it.homes.canAdd }
        d.model.addAnotherVault(false)
        d.await("the picker") { it.homes.picking }
        d.model.colourPicked()
        d.screen<Screen.VaultName>("the new vault's name")
        setup(d, phone("Phone C"), phone("Phone D"), "second")
        d.await("the second vault open") { it.homes.front == 1 && it.unlocked }
        Thread.sleep(1_000)
        assertEquals(locked, need(), "the other vault open: the same words")
        assertEquals(lockedStatus, restarted(), "the other vault open: the same status")
        assertEquals(null, d.state.loginAsk)
        assertEquals(null, d.state.lockedAsk)
        d.lock()
        Thread.sleep(500)
        assertEquals(null, d.state.lockedAsk, "the vault in front has no ask: nothing says that another has")
        assertEquals(locked, need(), "both locked: the same words")

        // Its vault opened while the ask waits: it shows.
        d.model.switchHome()
        d.await("the first vault in front, with its ask") { it.homes.front == 0 && it.lockedAsk != null }
        unlockHosted(d, a)
        assertEquals(null, d.state.lockedAsk)
        assertEquals(listOf(bank.id), d.await("the ask shows") { it.loginAsk != null }.loginAsk!!.ask.logins.map { it.id })
        assertTrue(eventually { "the ask is on their device" in need() }, need())

        d.close()
        assertTrue(eventually(20_000) { !agent.ownerUnlocked })
        assertEquals(locked, need(), "no device at all: the same words")
        assertEquals(lockedStatus, restarted(), "no device at all: the same status")
    }

    /**
     * A bot's ask answered on a locked computer (SPEC.md 6.33): the locked
     * home says only that a bot asks; Review, one user check, opens who and
     * what, with the logins in quick access; Allow gives them with no
     * unlock. One not in quick access needs an unlock.
     */
    @Test fun anAskIsAnsweredWithTheVaultLocked() {
        val (d, a, _) = newVault()
        d.model.saveEntry(null, "bank.example", "bot", "b4nk-pw", "", true, null)
        d.await("saved") { login(it.entries, "bank.example") != null }
        d.model.saveEntry(null, "mail.example", "bot", "m4il-pw", "", false, null)
        d.await("saved") { login(it.entries, "mail.example") != null }
        val bank = login(d.state.entries, "bank.example")!!
        val mail = login(d.state.entries, "mail.example")!!
        listOf(bank, mail).forEach { d.model.setShared(it.id, true) }
        d.await("shared") { bank.id in it.sharedIds && mail.id in it.sharedIds }
        val agent = agent(bot = true)
        val mcp = AgentMcp(agent)
        join(d, agent)
        agent.startSync()
        assertTrue(eventually(20_000) { agent.ownerUnlocked })
        assertTrue(eventually(20_000) { listOf("bank", "mail").all { it in call(mcp, "vulti_list").first } }, "the bot has its list")
        lockBoth(d, a)
        assertTrue(eventually(20_000) { !agent.ownerUnlocked })
        fun ask(ids: List<String>) = call(mcp, "vulti_need_logins", mapOf("logins" to ids, "purpose" to "use", "reason" to "Pay the bill", "wait_seconds" to 0))

        ask(listOf(bank.id, mail.id))
        val shown = d.await("that a bot asks") { it.lockedAsk != null }
        assertEquals(null, shown.loginAsk)
        d.model.reviewLoginAsk()
        val open = d.await("who, and for what") { it.loginAsk != null }.loginAsk!!
        assertEquals(listOf(bank.id), open.ask.logins.map { it.id })
        assertTrue(open.locked)
        assertEquals(1, open.needUnlock)
        d.model.allowLoginAsk(setOf(bank.id), 1_440)
        assertTrue(eventually(20_000) { "b4nk-pw" in call(mcp, "vulti_get", mapOf("id" to bank.id)).first }, "the bot has it")
        assertTrue("m4il-pw" !in call(mcp, "vulti_get", mapOf("id" to mail.id)).first)
        d.await("the ask is gone") { it.loginAsk == null && it.lockedAsk == null }
        assertTrue(!d.state.unlocked)
        val allowedBy = System.currentTimeMillis()
        val told = ask(listOf(bank.id, mail.id)).first
        assertTrue("Allowed until" in told && "Not given: ${mail.id}. The owner chose not to, or has to unlock Vulti for that" in told, told)

        Thread.sleep(2_000)
        ask(listOf(mail.id))
        d.await("the next ask") { it.lockedAsk != null }
        d.model.reviewLoginAsk()
        d.await("it needs an unlock") { it.lockedAsk?.needsUnlock == true }
        assertEquals(null, d.state.loginAsk)
        unlockHosted(d, a)
        assertEquals(listOf(mail.id), d.await("unlocked, it shows") { it.loginAsk != null }.loginAsk!!.ask.logins.map { it.id })
        assertTrue(eventually { d.state.loginGrants.any { it.ids == listOf(bank.id) } }, "the grant given while locked is in the vault")
        val v = d.model.unlockedVault!!
        assertTrue(eventually(20_000) { v.contents.activity.any { it.kind == "login_allowed" } }, "the Allow is in the activity log")
        assertTrue(v.contents.activity.first { it.kind == "login_allowed" }.at.toLong() * 1_000 <= allowedBy, "at the time it was given, not of the unlock")
    }

    /**
     * Ask first (SPEC.md 6.33): a bot joins on Ask first; an ask-first login
     * comes without password until vulti_need_logins is allowed on the owner's
     * device, then with it until End access; a Decline says so.
     */
    @Test fun askFirstNeedLoginsAndGet() {
        val (d, _, _) = newVault()
        val otp = uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Bank", "bot")
        d.model.saveEntry(null, "bank.example", "bot", "b4nk-pw", "PIN in the safe", true, otp)
        d.await("saved") { login(it.entries, "bank.example") != null }
        d.add("open.example", "bot", "open-pw")
        val bank = login(d.state.entries, "bank.example")!!
        val open = login(d.state.entries, "open.example")!!
        listOf(bank, open).forEach { d.model.setShared(it.id, true) }
        d.await("shared") { s -> bank.id in s.sharedIds && open.id in s.sharedIds }
        val agent = agent(bot = true)
        val mcp = AgentMcp(agent)
        join(d, agent)
        val v = d.model.unlockedVault!!
        val member = v.sharedState().members.single()
        assertTrue(member.agent && member.ask, "a bot joins on Ask first")
        assertTrue(v.setAlwaysAvailable(member.id, open.id, true))
        agent.startSync()
        assertTrue(eventually(20_000) { "open-pw" in call(mcp, "vulti_get", mapOf("site" to "open.example")).first }, "always available: whole")
        val got = call(mcp, "vulti_get", mapOf("site" to "bank.example")).first
        assertTrue("\"ask\":true" in got && "b4nk-pw" !in got && "PIN" !in got && bank.id in got, got)
        val listed = call(mcp, "vulti_list").first
        assertTrue("open.example" in listed && "ask (1)" in listed && "bot on bank.example" in listed, listed)
        assertTrue(bank.id !in listed, "unfiltered list omits ids: $listed")
        val withId = call(mcp, "vulti_list", mapOf("query" to "bank.example")).first
        assertTrue("${bank.id} · bot on bank.example" in withId, withId)
        val (refused, refusedErr) = call(mcp, "vulti_edit", mapOf("id" to bank.id, "password" to "x"))
        assertTrue(refusedErr && "vulti_need_logins" in refused, refused)

        // Ask; the owner's device shows it and allows it for a day.
        val answer = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { answer.put(call(mcp, "vulti_need_logins", mapOf("logins" to listOf(mapOf("site" to "bank.example", "username" to "bot")),
            "purpose" to "use", "reason" to "Pay the electricity bill")).first) }
        assertTrue(eventually(20_000) { d.model.auto.loginAsks().isNotEmpty() }, "the owner's device has the ask")
        val ask = d.model.auto.loginAsks().single()
        assertEquals("Pay the electricity bill", ask.reason)
        assertEquals("Grok bot", ask.member)
        assertEquals(listOf(bank.id), ask.logins.map { it.id })
        assertTrue(d.model.auto.allowLogins(ask.id, listOf(bank.id), 1_440) != null)
        val reply = answer.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
        assertTrue(reply.startsWith("Allowed until"), reply)
        // The 2FA code came with the Allow: vulti_need_code gives it at once, and the owner is not asked again.
        // (The grant's values can come a moment before the message with the codes.)
        Thread.sleep(1_000)
        val coded = call(mcp, "vulti_need_code", mapOf("site" to "bank.example")).first
        val sec = System.currentTimeMillis() / 1000
        assertTrue(listOf(sec - 1, sec, sec + 1).any { "\"code\":\"${uniffi.vulti_ffi.totpCode(otp, it.toULong()).code}\"" in coded }, coded)
        assertTrue(d.state.memberAsk == null && agent.pendingCodeAsk() == null, "no second ask")
        val now = call(mcp, "vulti_get", mapOf("id" to bank.id)).first
        assertTrue("b4nk-pw" in now && "PIN in the safe" in now && "allowed_until" in now, now)
        assertTrue(eventually(20_000) { v.contents.activity.any { it.kind == "login_used" && it.site == "bank.example" && it.name == "Grok bot" } },
            "the Get is reported to the owner's activity log")
        val allowed = v.contents.activity.first { it.kind == "login_allowed" }
        assertEquals("1 login allowed for Grok bot for 1 day", com.vulti.engine.activityText(allowed))
        assertTrue(agent.grants().single().logins.all { it.password.isEmpty() }, "grants for status carry no password")

        // End access: the password goes again.
        assertTrue(d.model.auto.endLoginAccess(ask.id))
        assertTrue(eventually(20_000) { "\"ask\":true" in call(mcp, "vulti_get", mapOf("id" to bank.id)).first }, "End access reaches the bot")

        // An allowed change: the bot's new password and note reach the owner sealed; its disk never holds them readable,
        // and Get gives them from memory while the grant lasts.
        val changeAnswer = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { changeAnswer.put(call(mcp, "vulti_need_logins", mapOf("logins" to listOf(bank.id), "purpose" to "change",
            "reason" to "Change the bank password")).first) }
        assertTrue(eventually(20_000) { d.model.auto.loginAsks().any { it.purpose == "change" } })
        assertTrue(d.model.auto.allowLogins(d.model.auto.loginAsks().single().id, listOf(bank.id), 1_440) != null)
        assertTrue((changeAnswer.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")).startsWith("Allowed until"))
        val newPw = "N3w-Secret-Bank-Pw-91x"
        val line = "Changed by the bot zq7"
        assertFalse(call(mcp, "vulti_edit", mapOf("id" to bank.id, "password" to newPw)).second)
        assertFalse(call(mcp, "vulti_note", mapOf("id" to bank.id, "add" to line)).second)
        val changed = call(mcp, "vulti_get", mapOf("id" to bank.id)).first
        assertTrue(newPw in changed && line in changed && "\"pending_change\":true" in changed, changed)
        val onDisk = Files.walk(agent.dir).use { w -> w.filter { Files.isRegularFile(it) }.toList() }
            .filter { f -> Files.readAllBytes(f).let { b -> contains(b, newPw.toByteArray()) || contains(b, line.toByteArray()) } }
        assertEquals(emptyList(), onDisk, "no file under the agent's folder holds the new password or note in the clear")
        assertTrue(eventually(20_000) { d.state.pending.any { it.host == "bank.example" } }, "the edit reaches the owner as a pending save")
        val changeGrant = d.model.auto.loginGrants().single().id
        assertTrue(d.model.auto.endLoginAccess(changeGrant))
        assertTrue(eventually(20_000) { call(mcp, "vulti_get", mapOf("id" to bank.id)).first.let { "\"ask\":true" in it && newPw !in it } },
            "the change kept in memory goes with the grant")

        // Decline.
        val declined = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { declined.put(call(mcp, "vulti_need_logins", mapOf("logins" to listOf(bank.id), "purpose" to "change",
            "reason" to "Rotate it")).first) }
        assertTrue(eventually(20_000) { d.model.auto.loginAsks().any { it.purpose == "change" } })
        assertTrue(d.model.auto.declineLoginAsk(d.model.auto.loginAsks().single().id))
        val no = declined.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
        assertTrue("declined" in no, no)
        assertTrue(call(mcp, "vulti_need_logins", mapOf("logins" to listOf(open.id), "purpose" to "use", "reason" to "x")).let { (t, e) -> e && "always available" in t })
    }

    /**
     * The owner answers while no vulti_need_logins call waits: the next call
     * with the same arguments, as the bot is told to make, says what they
     * answered and asks nothing. Only a call after that is a new ask.
     */
    @Test fun anAnswerGivenBetweenCallsIsToldNotAskedAgain() {
        val (d, _, _) = newVault()
        d.add("bank.example", "bot", "b4nk-pw")
        val bank = login(d.state.entries, "bank.example")!!
        d.model.setShared(bank.id, true)
        d.await("shared") { bank.id in it.sharedIds }
        val agent = agent(bot = true)
        val mcp = AgentMcp(agent)
        join(d, agent)
        agent.startSync()
        assertTrue(eventually(20_000) { agent.ownerUnlocked })
        fun need(reason: String = "Pay  the bill") = call(mcp, "vulti_need_logins",
            mapOf("logins" to listOf(bank.id), "purpose" to "use", "reason" to reason, "wait_seconds" to 0)).first
        fun asked() = d.unlockedAsks("login_ask")

        assertTrue("Still waiting" in need())
        d.await("shown") { it.loginAsk != null }
        d.model.declineLoginAsk()
        assertTrue(eventually(20_000) { agent.pendingLoginAsk() == null }, "the decline reaches the bot")
        val status = call(mcp, "vulti_status").first
        assertTrue("The owner declined" in status, status)
        val told = need()
        assertTrue(told.startsWith("The owner declined"), told)
        Thread.sleep(1_000)
        assertEquals(null, d.state.loginAsk, "nothing pops up again")
        assertEquals(1, asked())
        assertFalse("The owner declined" in call(mcp, "vulti_status").first, "told once")

        // Asked again after that (the owner told it to): a new ask.
        assertTrue("Still waiting" in need())
        d.await("a new ask") { it.loginAsk != null }
        assertEquals(2, asked())
        // Allowed between calls: the same.
        assertTrue(d.model.auto.allowLogins(d.state.loginAsk!!.ask.id, listOf(bank.id), 1_440) != null)
        assertTrue(eventually(20_000) { agent.grants().isNotEmpty() })
        assertTrue(need().startsWith("Allowed until"))
        assertEquals(2, asked())

        // Another job is another ask, whatever was answered before.
        need("Close the account")
        d.await("another job") { it.loginAsk?.ask?.reason == "Close the account" }
        d.model.declineLoginAsk()
        assertTrue(eventually(20_000) { agent.pendingLoginAsk() == null })
        assertTrue("Still waiting" in need("Check the balance"))
    }

    /** How many entries of [kind] the owner's activity log holds. */
    private fun Desk.unlockedAsks(kind: String): Int = model.unlockedVault!!.contents.activity.count { it.kind == kind }

    /**
     * A grant for a year (SPEC.md 6.33): the bot restarts and still has it,
     * its disk never has it readable, a password the owner changes reaches
     * it, and End access while it is away ends it when it comes back.
     */
    @Test fun aLongGrantOutlastsARestart() {
        val (d, _, _) = newVault()
        d.add("bank.example", "bot", "b4nk-pw-first", notes = "PIN in the safe")
        val bank = login(d.state.entries, "bank.example")!!
        d.model.setShared(bank.id, true)
        d.await("shared") { s -> bank.id in s.sharedIds }
        val agent = agent(bot = true)
        join(d, agent)
        val v = d.model.unlockedVault!!
        agent.startSync()
        val mcp = AgentMcp(agent)
        assertTrue(eventually(20_000) { "\"ask\":true" in call(mcp, "vulti_get", mapOf("id" to bank.id)).first })
        val answer = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { answer.put(call(mcp, "vulti_need_logins", mapOf("logins" to listOf(bank.id), "purpose" to "use", "reason" to "Backups")).first) }
        assertTrue(eventually(20_000) { d.model.auto.loginAsks().isNotEmpty() })
        val ask = d.model.auto.loginAsks().single()
        assertTrue(d.model.auto.allowLogins(ask.id, listOf(bank.id), 525_600) != null)
        assertTrue((answer.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")).startsWith("Allowed until"))
        assertTrue("b4nk-pw-first" in call(mcp, "vulti_get", mapOf("id" to bank.id)).first)

        // The owner changes the password: the bot gets the new one, with no new ask.
        val e = v.contents.entries.first { it.id == bank.id }
        v.edit(e, e.host, e.username, "b4nk-pw-second", e.notes, true)
        assertTrue(eventually(20_000) { "b4nk-pw-second" in call(mcp, "vulti_get", mapOf("id" to bank.id)).first }, "the new password reaches the bot")
        val readable = Files.walk(agent.dir).use { w -> w.filter { Files.isRegularFile(it) }.toList() }
            .filter { f -> Files.readAllBytes(f).let { b -> listOf("b4nk-pw-first", "b4nk-pw-second", "PIN in the safe").any { contains(b, it.toByteArray()) } } }
        assertEquals(emptyList(), readable, "no file under the agent's folder has the password or notes in the clear")
        assertTrue(Files.exists(agent.dir.resolve("grants.json")))

        // Restarted, before any contact with the owner.
        agent.close()
        val again = agent(bot = true, dir = agent.dir)
        val mcp2 = AgentMcp(again)
        assertTrue("b4nk-pw-second" in call(mcp2, "vulti_get", mapOf("id" to bank.id)).first, "the restarted bot still has it")

        // Ended while the bot is away: it hears when it is back, and its file goes.
        assertTrue(d.model.auto.endLoginAccess(ask.id))
        assertTrue(v.sharedState().members.single().grants.single().ended)
        again.startSync()
        assertTrue(eventually(20_000) { "\"ask\":true" in call(mcp2, "vulti_get", mapOf("id" to bank.id)).first }, "End access reaches it")
        assertFalse(Files.exists(agent.dir.resolve("grants.json")), "nothing left on its disk")
    }

    /** Large vaults: vulti_list pages and filters so a reply stays small (issue 7). */
    @Test fun listPagesFiltersAndCaps() {
        val (d, _, _) = newVault()
        // One save for the 60 logins (as an import) and one to share them (the Logins switch).
        // Saved and shared one by one, each reconciles and saves the whole vault: 120 of those
        // on the debug core ran past the wait on slow CI runners.
        val now = (System.currentTimeMillis() / 1000).toULong()
        val logins = (1..60).map { i ->
            Entry(newEntryId(), "site$i.example", "user$i", "pw-$i", "", true, now, now, false)
        }
        val ids = logins.map { it.id }
        d.model.unlockedVault!!.addAll(logins)
        d.model.setShareKind("login", true)
        d.await("shared") { s -> ids.all { it in s.sharedIds } }
        val agent = agent(bot = true)
        val mcp = AgentMcp(agent)
        join(d, agent)
        agent.startSync()
        assertTrue(eventually(20_000) { agent.askFirst().size == 60 }, "all 60 logins are ask first")

        val first = call(mcp, "vulti_list").first
        assertTrue("ask (50/60)" in first && "next_offset 50" in first && "total 60" in first, first)
        assertEquals(50, first.lines().count { it.startsWith("- ") }, first)
        assertTrue(ids.none { it in first }, "unfiltered page omits 32-char ids: $first")
        assertTrue(first.length < 8_000, "compact default page stays small: ${first.length}")

        val second = call(mcp, "vulti_list", mapOf("offset" to 50, "limit" to 50)).first
        assertEquals(10, second.lines().count { it.startsWith("- ") }, second)
        assertTrue("next_offset" !in second, second)

        val one = call(mcp, "vulti_list", mapOf("query" to "site7.example")).first
        assertTrue("site7.example" in one && "user7" in one && "site8.example" !in one, one)
        assertTrue(ids.any { it in one }, "a query includes the id: $one")

        val asked = call(mcp, "vulti_list", mapOf("filter" to "ask_first", "limit" to 5)).first
        assertEquals(5, asked.lines().count { it.startsWith("- ") }, asked)
        assertTrue(call(mcp, "vulti_list", mapOf("filter" to "nope")).second, "an unknown filter is refused")
        assertTrue("No shared login matches" in call(mcp, "vulti_list", mapOf("query" to "no-such-site")).first)
    }

    /** Retired logins stay off the agent's package, list and Get (issue 7). */
    @Test fun retiredLoginsAreLeftOutOfSharesAndList() {
        val (d, _, _) = newVault()
        d.add("keep.example", "bot", "keep-pw")
        d.add("gone.example", "bot", "gone-pw")
        val keep = login(d.state.entries, "keep.example")!!
        val gone = login(d.state.entries, "gone.example")!!
        listOf(keep, gone).forEach { d.model.setShared(it.id, true) }
        d.await("shared") { s -> keep.id in s.sharedIds && gone.id in s.sharedIds }
        d.model.setRetired(gone.id, true)
        d.await("retired") { s -> s.entries.any { it.id == gone.id && it.retiredAt != 0uL } }

        val agent = agent(bot = true)
        val mcp = AgentMcp(agent)
        join(d, agent)
        agent.startSync()
        assertTrue(eventually(20_000) { agent.askFirst().any { it.login.id == keep.id } }, "the live login is ask first")
        assertTrue(agent.askFirst().none { it.login.id == gone.id }, "retired login is not in the package")
        val listed = call(mcp, "vulti_list", mapOf("query" to "example")).first
        assertTrue("keep.example" in listed && "gone.example" !in listed && gone.id !in listed, listed)
        assertTrue(call(mcp, "vulti_get", mapOf("site" to "gone.example")).first.startsWith("No shared login"))
        assertTrue(call(mcp, "vulti_get", mapOf("id" to gone.id)).second, "Get by the retired id is refused")
        assertTrue(keep.id in call(mcp, "vulti_get", mapOf("site" to "keep.example")).first, "the live login is still there")
    }

    /**
     * Share carries every owner device's contact ticket the host knows, not
     * only the sharing device's (issue 8). Asks then dial every kept address.
     */
    @Test fun sharePutsEveryOwnerTicketOnTheMember() {
        val (d, a, b) = newVault()
        d.add("mail.example", "bot", "pw")
        val mail = login(d.state.entries, "mail.example")!!
        d.model.setShared(mail.id, true)
        d.await("shared") { mail.id in it.sharedIds }
        val slot = d.model.unlockedVault!!.slot
        slot.hearTcs(mapOf(2 to "tcPhoneAexampleTicket", 3 to "tcPhoneBexampleTicket"), mapOf(2 to 100L, 3 to 200L))
        assertEquals(mapOf(2 to "tcPhoneAexampleTicket", 3 to "tcPhoneBexampleTicket"), slot.state!!.tcs)

        val agent = agent(bot = true)
        join(d, agent)
        val m = agent.vaults.membership()!!
        assertEquals(setOf(1, 2, 3), m.roster.keys, "roster names every owner device")
        assertEquals("tcPhoneAexampleTicket", m.tcs[2], "share_package carried phone A's ticket")
        assertEquals("tcPhoneBexampleTicket", m.tcs[3], "share_package carried phone B's ticket")
        assertEquals(100L, m.tcsAt[2])
        assertEquals(200L, m.tcsAt[3])
        // The other owner devices stay reachable from the tickets alone: AutoSync dials membership tcs.
        assertTrue(m.tcs.keys.containsAll(listOf(2, 3)))
        assertEquals(a.name, d.state.devices.first { it.id == 2 }.name)
        assertEquals(b.name, d.state.devices.first { it.id == 3 }.name)
    }

    /**
     * A wait for the owner does not block other MCP calls, ends before a
     * typical 60 s client timeout, leaves the ask pending, and honours cancel
     * (issue 9).
     */
    @Test fun mcpWaitIsBoundedConcurrentAndCancellable() {
        val (d, _, _) = newVault()
        d.add("bank.example", "bot", "b4nk-pw")
        val bank = login(d.state.entries, "bank.example")!!
        d.model.setShared(bank.id, true)
        d.await("shared") { bank.id in it.sharedIds }
        val agent = agent(bot = true)
        val mcp = AgentMcp(agent)
        join(d, agent)
        agent.startSync()
        assertTrue(eventually(20_000) { agent.askFirst().any { it.login.id == bank.id } })

        val started = System.currentTimeMillis()
        val pending = LinkedBlockingQueue<String>()
        thread(isDaemon = true) {
            pending.put(call(mcp, "vulti_need_logins", mapOf(
                "logins" to listOf(bank.id), "purpose" to "use", "reason" to "Pay a bill", "wait_seconds" to 2)).first)
        }
        Thread.sleep(200)
        val statusAt = System.currentTimeMillis()
        val status = call(mcp, "vulti_status").first
        assertTrue(System.currentTimeMillis() - statusAt < 5_000, "status is not blocked by the wait: $status")
        val reply = pending.poll(10, java.util.concurrent.TimeUnit.SECONDS) ?: error("no pending reply")
        assertTrue(reply.startsWith("Still waiting"), reply)
        assertTrue(System.currentTimeMillis() - started < 15_000, "wait_seconds 2 ends well under 60 s")
        assertTrue("Waiting for the owner" in call(mcp, "vulti_status").first, call(mcp, "vulti_status").first)

        // Same ask again: still pending, not a second ask.
        val again = call(mcp, "vulti_need_logins", mapOf(
            "logins" to listOf(bank.id), "purpose" to "use", "reason" to "Pay a bill", "wait_seconds" to 0)).first
        assertTrue(again.startsWith("Still waiting"), again)

        // Concurrent stdio: status answers while need_logins is in flight; cancel ends the wait.
        val toServer = java.io.PipedOutputStream()
        val fromClient = java.io.PipedInputStream(toServer, 64 * 1024)
        val toClient = java.io.PipedOutputStream()
        val fromServer = java.io.PipedInputStream(toClient, 64 * 1024)
        val loop = thread(isDaemon = true) { mcp.serve(fromClient.bufferedReader(Charsets.UTF_8), toClient) }
        fun send(s: String) { toServer.write((s + "\n").toByteArray(Charsets.UTF_8)); toServer.flush() }
        val inbox = java.io.BufferedReader(java.io.InputStreamReader(fromServer, Charsets.UTF_8))
        send("""{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"vulti_need_logins","arguments":{"logins":["${bank.id}"],"purpose":"use","reason":"Pay a bill","wait_seconds":20}}}""")
        Thread.sleep(300)
        send("""{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"vulti_status","arguments":{}}}""")
        val statusLine = inbox.readLine() ?: error("no status reply")
        assertTrue("\"id\":12" in statusLine && "Waiting for the owner" in statusLine, statusLine)
        send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":11}}""")
        send("""{"jsonrpc":"2.0","id":13,"method":"ping"}""")
        val ping = inbox.readLine() ?: error("no ping")
        assertTrue("\"id\":13" in ping, ping)
        toServer.close()
        loop.join(5_000)
        assertTrue("Waiting for the owner" in call(mcp, "vulti_status").first, "cancel leaves the ask pending")

        // A one-shot client: one request, then stdin closes. The request still gets its reply.
        val oneShot = java.io.ByteArrayOutputStream()
        mcp.serve(java.io.BufferedReader(java.io.StringReader(
            """{"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"vulti_need_logins","arguments":{"logins":["${bank.id}"],"purpose":"use","reason":"Pay a bill","wait_seconds":1}}}""" + "\n")),
            oneShot)
        val shot = oneShot.toString(Charsets.UTF_8)
        assertTrue("\"id\":21" in shot && "Still waiting" in shot, "a request read before EOF is answered: $shot")
    }

    private fun contains(hay: ByteArray, needle: ByteArray): Boolean =
        (0..hay.size - needle.size).any { i -> needle.indices.all { hay[i + it] == needle[it] } }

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
