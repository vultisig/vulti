// Made-up vault contents and states for the screenshots and the UI tests,
// and the harness that draws the real screens on them. Every name, password
// and code here is an obvious fake.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vulti.desktop.core.AccountRow
import com.vulti.desktop.core.BrowserRow
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.DeviceRow
import com.vulti.desktop.core.Found
import com.vulti.desktop.core.GenStyle
import com.vulti.desktop.core.Help
import com.vulti.engine.ImportPlan
import com.vulti.desktop.core.ImportSheet
import com.vulti.desktop.core.Pill
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.ShareStatus
import com.vulti.desktop.core.SharedFolder
import com.vulti.desktop.core.SharedRow
import com.vulti.desktop.core.UiState
import com.vulti.engine.Kind
import com.vulti.engine.Sort
import com.vulti.engine.visibleEntries
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FileRef
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.TotpAlgorithm
import java.nio.file.Path

object Fixtures {
    /** 2026-11-28 10:30 UTC: the screenshots' "now". */
    const val NOW = 1_795_861_800_000L
    private val day = 86_400UL

    /** RFC 6238's well-known example secret: not anyone's. */
    val code = Totp("JBSWY3DPEHPK3PXP", "Example Bank", "alex@example.com", 6u, 30u, TotpAlgorithm.SHA1)

    private fun login(id: String, host: String, user: String, pass: String = "fake-password-$id", notes: String = "",
                      totp: Totp? = null, ageDays: ULong = 10u) =
        Entry(id, host, user, pass, notes, true, (NOW / 1000).toULong() - ageDays * day, (NOW / 1000).toULong() - ageDays * day / 2u, false, null, totp)

    val entries = listOf(
        login("a1", "bank.example", "alex@example.com", notes = "Example notes, nothing real.", totp = code, ageDays = 40u),
        login("a2", "mail.example", "alex@example.com", ageDays = 30u),
        login("a3", "shop.example", "alex.shopper", ageDays = 20u),
        login("a4", "news.example", "alex", ageDays = 5u),
        login("a5", "forum.example", "alex_on_forum", ageDays = 2u),
        login("a6", "", "", "", totp = Totp("GEZDGNBVGY3TQOJQ", "Example Cloud", "alex", 6u, 30u, TotpAlgorithm.SHA1)).copy(host = "cloud.example"),
        Entry("f1", "", "", "", "Scanned copy, example only.", false, (NOW / 1000).toULong() - 3u * day, (NOW / 1000).toULong() - 3u * day, false,
            FileRef("Example passport scan", "passport-example.pdf", "application/pdf", 1_250_000u, "blob1", "key1"), null),
        Entry("f2", "", "", "", "", false, (NOW / 1000).toULong() - 1u * day, (NOW / 1000).toULong() - day, false,
            FileRef("Example lease", "lease.docx", "", 48_000u, "blob2", "key2", folder = "Home"), null),
    )

    val pending = listOf(
        PendingSave("p1", "shop.example", "alex.shopper", "fake-new-password", "", "a3", null, false, (NOW / 1000).toULong(), listOf("a3")),
        PendingSave("p2", "garden.example", "alex@example.com", "fake-password-p2", "", null, null, false, (NOW / 1000).toULong(), emptyList()),
    )

    val members = listOf(
        SharedRow("m1", "Sam's phone (example)", "Device", ShareStatus.UP_TO_DATE, NOW - 2 * 3_600_000),
        SharedRow("m2", "Robin Example", "Account here", ShareStatus.UPDATE_WAITING, NOW - 3 * 86_400_000L),
        SharedRow("m3", "Kim's phone (example)", "Device", ShareStatus.NOTHING_YET, 0),
    )

    private fun counts(list: List<Entry>) = Kind.entries.associateWith { k -> list.count(k::matches) }

    /** What the Sharing pane and every "Shared" control read, as the model makes it: [ids] marked one by one, [kinds] switched on whole ("login": Logins). */
    fun sharing(ids: Collection<String>, kinds: List<String> = emptyList()): com.vulti.engine.Sharing.View =
        com.vulti.engine.Sharing.view(uniffi.vulti_ffi.SharedState("login" in kinds, ids.toList(), emptyList(), 0u, 0u, kinds = kinds - "login"), entries)

    /** [state] with [kinds] switched on in Settings, Sharing. */
    fun withKinds(state: UiState, kinds: List<String>): UiState =
        sharing(setOf("a1", "a2"), kinds).let { state.copy(sharing = it, sharedIds = it.shared) }

    /** The unlocked list as the model would publish it. */
    fun unlocked(pill: Pill = Pill.ALL, query: String = "", kind: Kind = Kind.ALL, screen: Screen = Screen.VaultList): UiState {
        val view = sharing(setOf("a1", "a2"))
        val shared = view.shared
        val decoy = setOf("a2", "a4")
        val only = when (pill) { Pill.ALL -> null; Pill.SHARED -> shared; Pill.DECOY -> decoy }
        // Files are on the Files side: the Passwords side's rows, counts and filter leave them out.
        val logins = entries.filter { it.file == null }
        val inPill = if (only == null) logins else logins.filter { it.id in only }
        return UiState(
            screen = screen, hasMain = true, unlocked = true, entries = entries,
            visible = visibleEntries(logins, query, Sort.NAME, kind, only), pending = pending, fileFolders = setOf("Home"),
            linkedTo = "Example-Phone", syncedAtMs = NOW - 120_000, query = query, kind = kind, kindCounts = counts(inPill),
            hasFiles = true, pill = pill, sharedIds = shared, sharing = view, decoyIds = decoy, members = members,
            shareAccounts = listOf(AccountRow(1002, "Jordan Example")), accountSharing = true, accountLabel = "Share with a Windows account",
            devices = listOf(
                DeviceRow(1, "EXAMPLE-PC", NOW - 60_000, true),
                DeviceRow(2, "Example-Phone", NOW - 120_000, false),
                DeviceRow(3, "Other Example Phone", null, false),
            ),
            held = setOf("blob1"), vaultName = "example", deviceId = 1, keyStorage = "TPM",
            browsers = listOf(BrowserRow("Chrome", true), BrowserRow("Edge", true), BrowserRow("Brave", false), BrowserRow("Chromium", false), BrowserRow("Firefox", true)),
        )
    }

    val found = Found("bank", listOf(
        FoundLogin("bank.example", "alex@example.com", "fake-password-a1", code, null, "Example notes, nothing real."),
        FoundLogin("Example passport scan", "", "", null, "passport-example.pdf", ""),
    ))

    val locked = UiState(screen = Screen.Home(), hasMain = true, keyStorage = "TPM")

    /** A bot on Ask first (SPEC.md 6.33): it gets a1, a2 and a3; a2 is always available. */
    val bot = SharedRow("b1", "Example Bot", "Bot", ShareStatus.UP_TO_DATE, NOW - 600_000, bot = true, askFirst = true, openIds = listOf("a2"))

    /** A grant running for [bot]: a1 and a3 until 11:30. */
    val grant = com.vulti.engine.RunningGrant("g1", "b1", "Example Bot", listOf("a1", "a3"), NOW / 1000 + 3600, "use")

    /** The bot's page, as the model would publish it. */
    fun botPage(screen: Screen = Screen.SharingMember("b1")): UiState {
        val s = unlocked(screen = screen)
        return s.copy(members = s.members + bot, memberSharing = s.sharing, loginGrants = listOf(grant),
            botLogins = listOf("a1", "a2", "a3").map { id -> entries.first { it.id == id }.let { com.vulti.engine.BotLogin(it.id, it.host, it.username) } })
    }

    /** The bot asks for logins: to use two ([change]: to change them, with their health). */
    fun loginAsk(change: Boolean = false): com.vulti.desktop.core.LoginAskState {
        val health = if (change) uniffi.vulti_ffi.AskHealth(listOf("reused", "weak"), 2u, 1u, "Too short", 0u) else null
        val logins = listOf("a1", "a3").map { id -> entries.first { it.id == id }.let { uniffi.vulti_ffi.AskFirstLogin(it.id, it.host, it.username, id == "a1", health) } }
        return com.vulti.desktop.core.LoginAskState(com.vulti.engine.LoginAsk("ask1", "b1", "Example Bot", "", if (change) "change" else "use",
            "pay the example bill", logins, NOW))
    }

    fun lockedHome() = UiState(screen = Screen.Home(), hasMain = true, keyStorage = "TPM")

    /** The same on a locked computer, before its user check. */
    fun lockedAsk(needsUnlock: Boolean = false) = com.vulti.desktop.core.LockedLoginAskState(
        com.vulti.engine.LockedLoginAsk("ask1", "b1", listOf("a1", "a3"), "use", "pay the example bill", NOW), needsUnlock = needsUnlock)
    /** The bot asks for one login, on a subdomain, in a vault beside another. */
    fun loginAskOne() = com.vulti.desktop.core.LoginAskState(com.vulti.engine.LoginAsk("ask2", "b1", "Example Bot", "", "use",
        "sign in to the example console", listOf(uniffi.vulti_ffi.AskFirstLogin("s1", "www.accounts.example.com", "alex@example.com", true, null)), NOW))

    val importSheet = ImportSheet("passwords-example.csv", ImportPlan(entries.take(4), duplicates = 2, unusable = 1),
        file = Path.of("passwords-example.csv"))

    /** A card and a Wi-Fi network, made up. */
    val items = listOf(
        Entry("i1", "", "", "", "", false, (NOW / 1000).toULong() - 4u * day, (NOW / 1000).toULong() - 4u * day, false,
            item = uniffi.vulti_ffi.Item("card", "Example Visa", mapOf("cardholder" to "Alex Example", "number" to "4111111111111111",
                "expiry" to "12/29", "cvv" to "123"))),
        Entry("i2", "", "", "", "Router in the hall (example).", false, (NOW / 1000).toULong() - 6u * day, (NOW / 1000).toULong() - 6u * day, false,
            item = uniffi.vulti_ffi.Item("wifi", "Home", mapOf("ssid" to "Example-Home-5G", "password" to "fake-wifi-password"))),
    )

    /** The list with the items too. */
    fun withItems(screen: Screen = Screen.VaultList): UiState {
        val s = unlocked(screen = screen)
        val all = s.entries + items
        return s.copy(entries = all, visible = visibleEntries(all.filter { it.file == null }, "", Sort.NAME, Kind.ALL, null))
    }

    /** Two of five logins need a new password: one breached and reused, one weak and reused. */
    val health = uniffi.vulti_ffi.PasswordHealth(
        logins = listOf(
            uniffi.vulti_ffi.LoginHealth("a2", 2u, null, true, false, 3uL, 0u, 0uL),
            uniffi.vulti_ffi.LoginHealth("a3", 2u, "Too short.", true, true, 0uL, 0u, 0uL),
            uniffi.vulti_ffi.LoginHealth("a1", 0u, null, false, false, 0uL, 0u, 0uL),
        ),
        reused = 2u, weak = 1u, noTotp = 2u, old = 1u, breached = 1u, checked = 5u, atRisk = 2u, unused = 0u,
    )

    val activity = listOf(
        com.vulti.desktop.core.ActivityRow("e1", "Unlocked", "EXAMPLE-PC", NOW - 5 * 60_000),
        com.vulti.desktop.core.ActivityRow("e2", "Got bank.example", "Example-Phone", NOW - 3 * 3_600_000),
        com.vulti.desktop.core.ActivityRow("e3", "Added shop.example while locked", "Example-Phone", NOW - 26 * 3_600_000),
    )

    /** Everything the screenshots draw: a file name and the state. */
    fun all(): List<Pair<String, UiState>> = listOf(
        "01-home-first-run" to UiState(screen = Screen.Home()),
        "02-home" to locked,
        "02b-home-unsynced" to locked.copy(unsynced = 3),
        "02c-inbox" to locked.copy(unsynced = 3, sharedBy = "Sam", screen = Screen.Inbox(com.vulti.engine.NewsList(emptyList(), emptyList(), 0), com.vulti.engine.UnsyncedList(listOf(
            com.vulti.engine.UnsyncedChange("shop.example.com", "sam.rivera@example.com", "add", NOW - 5 * 60_000, false),
            com.vulti.engine.UnsyncedChange("github.com", "sam.rivera", "edit", NOW - 3 * 3_600_000, false),
            com.vulti.engine.UnsyncedChange("bank.example", "sam", "passkey", NOW - 26 * 3_600_000, true)), 0), locked = true)),
        "03-home-found" to locked.copy(screen = Screen.Home(found = found)),
        "04-home-none-found" to locked.copy(screen = Screen.Home(notFound = "bank")),
        "05-home-too-many-tries" to locked.copy(screen = Screen.Home(note = "Too many tries. Wait 10 minutes.")),
        "06-home-member" to locked.copy(sharedBy = "Robin Example", sharedUpdatedMs = NOW - 3 * 60_000, screen = Screen.Home(note = "Saved. Robin Example gets it at their next unlock.")),
        "07-home-offer" to UiState(screen = Screen.Home(), offers = listOf(SharedFolder.Offer(1001, "Robin Example", "00ff"))),
        "08-home-no-device-key" to UiState(screen = Screen.Home(), hasMain = true, keyProblem = "Vulti needs a TPM or a system keyring (GNOME Keyring, KWallet)"),
        "09-help-intro" to locked.copy(help = Help.INTRO),
        "10-vault-name" to UiState(screen = Screen.VaultName),
        "11-vault-name-error" to UiState(screen = Screen.VaultName, formError = "Not a vault name"),
        "12-user-check" to UiState(screen = Screen.Busy(), asking = "Unlock vault"),
        "13-no-vault" to UiState(screen = Screen.NoVault),
        "14-scan-camera" to UiState(screen = Screen.Scan(camera = true)),
        "15-scan-no-camera" to UiState(screen = Screen.Scan(camera = false), formError = "No code in that picture"),
        "16-code-setup" to UiState(screen = Screen.ShowCode("Scan with your second device", "VULTI1:EXAMPLE-ONLY-NOT-A-REAL-CODE")),
        "17-code-unlock" to UiState(screen = Screen.ShowCode("Scan with your other device", "VULTI1:EXAMPLE-ONLY-UNLOCK")),
        "18-code-add-device" to UiState(screen = Screen.ShowCode("Now scan with the new device", "VULTI1:EXAMPLE-ONLY-ADD")),
        "19-code-share" to unlocked(screen = Screen.ShowCode("Scan with their device", "VULTI1:EXAMPLE-ONLY-SHARE", "Only the first time. After that it updates on its own while both have Vulti open", copyable = true)),
        "20-share-ask" to unlocked(screen = Screen.ShareAsk("Kim's phone (example)")),
        "21-busy" to UiState(screen = Screen.Busy("Finding Example-Phone")),
        "22-busy-paired" to UiState(screen = Screen.Busy("Paired", "Now scan with your third device", done = true)),
        "23-result-ok" to UiState(screen = Screen.Result(true, "Device added", "Your lost device can no longer unlock the vault")),
        "24-result-failed" to UiState(screen = Screen.Result(false, "Not found. Same Wi-Fi? Vulti open?")),
        "25-add-locked" to locked.copy(screen = Screen.AddLocked(site = "bank.com")),
        "26-edit-locked" to locked.copy(screen = Screen.AddLocked("bank.example", "alex@example.com", "fake-password-a1", edit = true, notes = "Example notes")),
        "27-list" to unlocked(),
        "28-list-shared" to unlocked(Pill.SHARED),
        "29-list-decoy" to unlocked(Pill.DECOY),
        "30-list-search" to unlocked(query = "mail"),
        "31-list-2fa" to unlocked(kind = Kind.CODES),
        "32-list-empty" to unlocked().copy(entries = emptyList(), visible = emptyList(), pending = emptyList(), hasFiles = false),
        "33-list-waiting" to unlocked().copy(ready = false, entries = emptyList(), visible = emptyList()),
        "34-help-decoy" to unlocked().copy(help = Help.DECOY),
        "35-detail-login" to unlocked(screen = Screen.Detail("a1")),
        "36-detail-file" to unlocked(screen = Screen.Detail("f1")),
        "37-detail-file-missing" to unlocked(screen = Screen.Detail("f2", note = "No preview. Use Export")),
        "38-new-login" to unlocked(screen = Screen.Edit(null)),
        "39-edit-login" to unlocked(screen = Screen.Edit("a1")),
        "40-browser-save" to unlocked(screen = Screen.Edit(null, "shop.example", "alex.shopper", "fake-browser-password", fromBrowser = true)),
        "41-add-file" to unlocked(screen = Screen.AddFile("tax-return-example.pdf", 2_400_000)),
        "42-add-file-too-large" to unlocked(screen = Screen.AddFile("video-example.mp4", 80_000_000, tooLarge = true)),
        "43-preview-text" to unlocked(screen = Screen.Preview("f2")).copy(preview = com.vulti.desktop.core.FilePreview.Text("Example text file.\nNothing real in it.\n")),
        "44-pending" to unlocked(screen = Screen.Pending),
        "45-settings" to unlocked(screen = Screen.Settings),
        "46-rename" to unlocked(screen = Screen.Rename),
        "47-add-code" to unlocked(screen = Screen.AddCode(Totp("JBSWY3DPEHPK3PXP", "Example Mail", "alex@example.com", 6u, 30u, TotpAlgorithm.SHA1))),
        "48-import" to unlocked().copy(importSheet = importSheet),
        "49-import-done" to unlocked().copy(importSheet = importSheet.copy(imported = 4)),
        "50-error" to unlocked().copy(error = "That CSV has no URL, Username or Password column."),
        "51-help-browsers" to unlocked(screen = Screen.Settings).copy(help = Help.BROWSERS),
        "52-help-replacing" to unlocked(screen = Screen.Settings).copy(help = Help.REPLACING),
        "53-help-unlocking" to locked.copy(help = Help.UNLOCKING),
        "54-help-locked" to locked.copy(help = Help.LOCKED),
        "55-help-import" to unlocked().copy(help = Help.IMPORT),
        "56-sharing-logins-on" to withKinds(unlocked(screen = Screen.SharingPane), listOf("login")).copy(
            members = emptyList(), shareAccounts = emptyList(), keyStorage = "Software (system keyring)", accountLabel = "Share with a Linux account"),
        "56b-sharing" to unlocked(screen = Screen.SharingPane),
        "56d-sharing-bot" to botPage(),
        "56e-bot-always-available" to botPage(screen = Screen.BotAlways("b1")),
        "56f-login-ask" to unlocked().copy(loginAsk = loginAsk()),
        "56g-login-ask-change" to unlocked().copy(loginAsk = loginAsk(change = true)),
        "56n-locked-ask" to lockedHome().copy(lockedAsk = lockedAsk()),
        "56o-locked-ask-reviewed" to lockedHome().copy(loginAsk = loginAsk().copy(locked = true, needUnlock = 1)),
        "56i-login-ask-many" to unlocked().copy(loginAsk = loginAsk().let { s ->
            s.copy(ask = s.ask.copy(logins = (1..9).map { uniffi.vulti_ffi.AskFirstLogin("m$it", "service$it.example.com", "alex@example.com", it == 1, null) })) }),
        "56j-code-ask" to locked.copy(codeAsk = com.vulti.desktop.core.CodeAskState("bank.example", "alex@example.com")),
        "56k-code-ask-share" to locked.copy(codeAsk = com.vulti.desktop.core.CodeAskState("bank.example", "alex@example.com", back = true)),
        "56l-member-ask" to locked.copy(memberAsk = com.vulti.desktop.core.MemberAskState(
            com.vulti.engine.MemberAsk("c1", "bank.example", "alex@example.com", "Example Bot", "Example Bot", NOW))),
        "56m-agent-access" to unlocked().copy(agentAsk = com.vulti.desktop.core.AgentAsk("change the weak passwords", (1..6).map {
            com.vulti.desktop.core.AgentLogin("g$it", "service$it.example.com", "alex@example.com", 900, it == 1, it == 2, it == 3, "") }, setOf("g1", "g2"))),
        "56h-login-ask-one" to unlocked().copy(loginAsk = loginAskOne()),
        "56c-sharing-kind" to withKinds(unlocked(screen = Screen.SharingKind("login")), listOf("login")),
        "57-settings-reminder-off" to unlocked(screen = Screen.Settings).copy(remindUnsynced = false),
        "58-key-form" to emptyTwoDevices(Screen.KeyForm),
        "59-key-form-error" to emptyTwoDevices(Screen.KeyForm).copy(formError = "Use something other than the vault's name"),
        "60-key-qr" to emptyTwoDevices(Screen.KeyShown("VULTIK1:EXAMPLE-ONLY-NOT-A-REAL-KEY", null, 0)),
        "61-key-picture" to emptyTwoDevices(Screen.KeyShown(null, examplePicture, 64, 48)),
        "62-check-key" to emptyTwoDevices(Screen.CheckKey()).copy(formError = "That isn't this vault's key"),
        "63-check-key-passphrase" to emptyTwoDevices(Screen.CheckKey(askPassphrase = true)),
        "64-key-checked" to emptyTwoDevices(Screen.Result(true, "Emergency key checked", "Your vault is ready")),
        "65-list-key-not-saved" to unlocked().copy(keyNotSaved = true, devices = twoDevices),
        "66-list-empty-key-not-saved" to emptyTwoDevices(Screen.VaultList).copy(keyNotSaved = true),
        "67-settings-two-devices" to unlocked(screen = Screen.Settings).copy(devices = twoDevices),
        "68-help-vault" to unlocked().copy(help = Help.VAULT),
        "69-help-sharing" to unlocked(pill = Pill.SHARED).copy(help = Help.SHARING),
        "70-check-key-scan" to emptyTwoDevices(Screen.Scan(camera = false, forKey = true)),
        "71-rename-two-devices" to unlocked(screen = Screen.Rename).copy(devices = twoDevices),
        "72-list-health" to unlocked().copy(health = health, breachCheck = true),
        "73-health" to unlocked(screen = Screen.Health).copy(health = health, breachCheck = true),
        "74-detail-login-health" to unlocked(screen = Screen.Detail("a2")).copy(health = health,
            entries = entries.map { if (it.id == "a2") it.copy(loginUrl = "https://mail.example/signin") else it }),
        "75-settings-health" to unlocked(screen = Screen.Settings).copy(breachCheck = true),
        "76-activity" to unlocked(screen = Screen.Activity).copy(activity = activity),
        "77-backup" to unlocked(screen = Screen.Backup).copy(backupFiles = 2 to 1_298_000L, exportNote = "Backup saved as Vulti backup 2026-11-28.vultibackup."),
        "78-csv-saved" to unlocked(screen = Screen.Backup).copy(csvSaved = Path.of("Vulti passwords 2026-11-28.csv")),
        "79-export-key" to emptyTwoDevices(Screen.ExportKey),
        "80-open-with-key" to locked.copy(screen = Screen.OpenKey(passphrase = true)),
        "81-list-opened-with-key" to unlocked().copy(openedWithKey = true, linkedTo = null, devices = twoDevices),
        "82-list-items" to withItems(),
        "83-new-card" to withItems(Screen.Edit(null, kind = "card")),
        "85-key-choose-picture" to emptyTwoDevices(Screen.ChoosePicture(back = true)),
        "86-key-picture-cant-hold" to emptyTwoDevices(Screen.ChoosePicture(error = com.vulti.desktop.core.PICTURE_CANT_HOLD)),
        "87-key-hiding-picture" to emptyTwoDevices(Screen.ChoosePicture(hiding = true)),
        "84-detail-wifi" to withItems(Screen.Detail("i2")),
    )

    private val twoDevices = listOf(DeviceRow(1, "EXAMPLE-PC", NOW - 60_000, true), DeviceRow(2, "Example-Phone", NOW - 120_000, false))

    /** Right after a two-device setup: the vault is empty, unlocked, not linked. */
    private fun emptyTwoDevices(screen: Screen) = unlocked(screen = screen).copy(entries = emptyList(), visible = emptyList(), pending = emptyList(),
        hasFiles = false, linkedTo = null, syncedAtMs = 0, members = emptyList(), devices = twoDevices)

    /** A made-up 64 x 64 RGBA pattern standing in for the key picture (not a key). */
    private val examplePicture: ByteArray = ByteArray(64 * 64 * 4) { i ->
        val p = i / 4; val x = p % 64; val y = p / 64
        when (i % 4) { 0 -> (if ((x / 8 + y / 8) % 2 == 0) 0xD4 else 0x22).toByte(); 1 -> (x * 4).toByte(); 2 -> (y * 4).toByte(); else -> 0xff.toByte() }
    }
}

/**
 * Actions that change a state the way the model would, for the few the UI
 * tests drive, and note every call.
 */
class FakeActions(initial: UiState) : DesktopActions {
    init { HelpDone.useMemory() }
    var state by mutableStateOf(initial)
    val calls = mutableListOf<String>()
    private fun note(s: String) { calls += s }
    /** The decrypted bytes [photoBytes] hands out, by entry id: a photo's thumbnail, a file's preview. */
    var fileBytes: Map<String, ByteArray> = emptyMap()
    override fun photoBytes(id: String, done: (ByteArray?) -> Unit) = done(fileBytes[id])
    private fun relist(query: String = state.query, pill: Pill = state.pill, kind: Kind = state.kind) {
        val only = when (pill) { Pill.ALL -> null; Pill.SHARED -> state.sharedIds; Pill.DECOY -> state.decoyIds }
        state = state.copy(query = query, pill = pill, kind = kind,
            visible = visibleEntries(state.entries.filter { it.file == null }, query, state.sort, kind, only))
    }

    override fun back() = note("back")
    override fun done() = note("done")
    override fun touch() {}
    override fun startUnlock() = note("startUnlock")
    override fun unlock(typed: String) = note("unlock:$typed")
    override fun matchesTypedName(again: String) = again == "example"
    override fun createVault(again: String, twoDevices: Boolean, oneDevice: Boolean) = note(if (oneDevice) "createVault:one" else "createVault:$twoDevices")
    override fun startScan() = note("startScan")
    override fun switchHome() = note("switchHome")
    override fun retryStorage() = note("retryStorage")
    override fun addAnotherVault(scan: Boolean) = note("addAnotherVault:$scan")
    override fun setColour(colour: String) { note("setColour:$colour"); state = state.copy(homes = state.homes.copy(colour = colour)) }
    override fun colourPicked() { note("colourPicked"); state = state.copy(homes = state.homes.copy(picking = false)) }
    override fun backupNotNow() = note("backupNotNow")
    override fun scanned(text: String) = note("scanned")
    override fun scanImage(file: Path) = note("scanImage")
    override fun scanClipboard() = note("scanClipboard")
    override fun get(site: String, decoy: Boolean) = note(if (decoy) "get-decoy:$site" else "get:$site")
    override fun openAddLocked(site: String) = note("openAddLocked:$site")
    override fun editLocked(login: FoundLogin) = note("editLocked")
    override fun saveLocked(site: String, username: String, password: String, notes: String, toShared: Boolean?, loginPage: String) =
        note("saveLocked:$site:$loginPage")
    override fun useOffer(offer: SharedFolder.Offer) = note("useOffer")
    override fun putOffOffer(offer: SharedFolder.Offer) = note("putOffOffer")
    override fun leaveSharing() = note("leaveSharing")
    override fun cameToFront() {}
    override fun openDetail(id: String) = note("openDetail:$id")
    override fun openSitePage(host: String) { note("openSitePage:$host"); state = state.copy(screen = Screen.Site(host)) }
    override fun openEdit(id: String?) = note("openEdit:$id")
    override fun openPending() = note("openPending")
    override fun openSettings() = note("openSettings")
    override fun openRename() = note("openRename")
    override fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, totp: Totp?,
                           loginPage: String, secondFactor: uniffi.vulti_ffi.SecondFactor?, label: String?, altSites: String?) =
        note("saveEntry:$site" + (if (loginPage.isEmpty()) "" else ":$loginPage") + (if (label.isNullOrEmpty()) "" else ":label=$label") +
            (if (altSites.isNullOrEmpty()) "" else ":alt=$altSites"))
    override fun setLabel(id: String, label: String) = note("setLabel:$id:$label")
    override fun openAddItem(kind: String, preset: Map<String, String>) = note("openAddItem:$kind")
    override fun openAddItemLocked(kind: String, preset: Map<String, String>) = note("openAddItemLocked:$kind")
    override fun saveLockedItem(kind: String, title: String, fields: Map<String, String>, notes: String, photos: List<ByteArray>) =
        note("saveLockedItem:$kind:$title:${fields.toSortedMap()}" + (if (notes.isEmpty()) "" else ":$notes") +
            if (photos.isEmpty()) "" else ":photos=${photos.size}")
    override fun saveItem(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String) =
        note("saveItem:$id:$kind:$title:${fields.toSortedMap()}")
    override fun saveItemPhotos(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String,
                                kept: List<String>, added: List<ByteArray>) {
        saveItem(id, kind, title, fields, notes)
        note("photos:$kept:${added.size}")
    }
    override fun openSite(url: String) = note("openSite:$url")
    override fun openHealth() { note("openHealth"); state = state.copy(screen = Screen.Health) }
    override fun setBreachCheck(on: Boolean) { note("setBreachCheck:$on"); state = state.copy(breachCheck = on) }
    override fun retryBreachCheck() { note("retryBreachCheck") }
    override fun openActivity() { note("openActivity"); state = state.copy(screen = Screen.Activity) }
    override fun openDocs(kind: com.vulti.engine.HelpPages.Kind, topic: String?) {
        note("openDocs:$kind:$topic"); state = state.copy(screen = Screen.Docs(kind, topic))
    }
    override fun reloadDocs() = note("reloadDocs")
    override fun openBackup() { note("openBackup"); state = state.copy(screen = Screen.Backup) }
    override fun saveBackup(target: Path, withFiles: Boolean) = note("saveBackup:${target.fileName}:$withFiles")
    override fun restoreBackup(file: Path) = note("restoreBackup:${file.fileName}")
    override fun exportCsv(target: Path) { note("exportCsv:${target.fileName}"); state = state.copy(csvSaved = target) }
    override fun doneWithCsv(delete: Boolean) { note("doneWithCsv:$delete"); state = state.copy(csvSaved = null) }
    override fun openExportKey() { note("openExportKey"); state = state.copy(screen = Screen.ExportKey) }
    override fun openWithKey(passphrase: String, vaultName: String) = note("openWithKey:$passphrase:$vaultName")
    override fun filePicked(file: Path) = note("filePicked")
    override fun filesDropped(files: List<Path>) = note("filesDropped")
    override fun saveFile(id: String?, label: String, notes: String) = note("saveFile")
    override fun openFile(id: String) = note("openFile")
    override fun exportFile(id: String, target: Path) = note("exportFile")
    override fun delete(id: String) = note("delete:$id")
    override fun resolve(p: PendingSave, r: SaveResolution) = note("resolve")
    override fun lock() = note("lock")
    override fun setQuery(q: String) { note("setQuery:$q"); relist(query = q) }
    override fun setSort(s: Sort) = note("setSort")
    override fun setKind(k: Kind) { note("setKind:$k"); relist(kind = k) }
    override fun setPill(p: Pill) { note("setPill:$p"); relist(pill = p) }
    override fun setInDecoy(id: String, on: Boolean) = note("setInDecoy:$id:$on")
    override fun setFilesMode(on: Boolean) { note("setFilesMode:$on"); state = state.copy(filesMode = on) }
    override fun openFolder(path: String) { note("openFolder:$path"); state = state.copy(fileFolder = path) }
    override fun newFolder(path: String) = note("newFolder:$path")
    override fun renameFolder(from: String, to: String) = note("renameFolder:$from:$to")
    override fun deleteFolder(path: String) = note("deleteFolder:$path")
    override fun moveFile(id: String, folder: String) = note("moveFile:$id:$folder")
    override fun setShared(id: String, on: Boolean) = note("setShared:$id:$on")
    override fun setShareKind(kind: String, on: Boolean) = note("setShareKind:$kind:$on")
    override fun setShareEverything(on: Boolean) = note("setShareEverything:$on")
    override fun openSharing() = note("openSharing")
    override fun openSharingKind(kind: String) = note("openSharingKind:$kind")
    override fun openSharingMember(member: String) = note("openSharingMember:$member")
    override fun openMemberKind(member: String, kind: String) = note("openMemberKind:$member:$kind")
    override fun setOwnChoice(member: String, same: Boolean) = note("setOwnChoice:$member:$same")
    override fun setMemberShareKind(member: String, kind: String?, on: Boolean) = note("setMemberShareKind:$member:$kind:$on")
    override fun setMemberShared(member: String, id: String, on: Boolean) = note("setMemberShared:$member:$id:$on")
    override fun sharedFileHere(ref: uniffi.vulti_ffi.FileRef): Boolean = ref.blob in sharedFilesHere
    /** Blob ids of the shared files that have arrived. */
    var sharedFilesHere: Set<String> = emptySet()
    override fun openSharedFile(ref: uniffi.vulti_ffi.FileRef) = note("openSharedFile:${ref.blob}")
    override fun exportSharedFile(ref: uniffi.vulti_ffi.FileRef, target: Path) = note("exportSharedFile:${ref.blob}")
    override fun setDecoyRetired(on: Boolean) = note("setDecoyRetired:$on")
    override fun removeMember(id: String) = note("removeMember:$id")
    override fun setAskFirst(member: String, on: Boolean) = note("setAskFirst:$member:$on")
    override fun openBotAlways(member: String) = note("openBotAlways:$member")
    override fun setAlwaysAvailable(member: String, id: String, on: Boolean) = note("setAlwaysAvailable:$member:$id:$on")
    override fun openGrant(member: String, grant: String) = note("openGrant:$member:$grant")
    override fun endLoginAccess(grant: String) = note("endLoginAccess:$grant")
    override fun allowLoginAsk(ids: Set<String>, minutes: Int) = note("allowLoginAsk:${ids.sorted().joinToString(",")}:$minutes")
    override fun declineAsk() { note("declineAsk"); state = state.copy(memberAsk = null) }
    override fun declineLoginAsk() { note("declineLoginAsk"); state = state.copy(loginAsk = null) }
    override fun closeLoginAsk() { note("closeLoginAsk"); state = state.copy(loginAsk = null, lockedAsk = null) }
    override fun reviewLoginAsk() { note("reviewLoginAsk") }
    override fun shareWithAccount(uid: Long) = note("shareWithAccount")
    override fun showShareCode() = note("showShareCode")
    override fun showLinkCode() = note("showLinkCode")
    override fun answerShare(share: Boolean) = note("answerShare:$share")
    override fun generatePassword() = "Example-Fake-Password-42!"
    override fun setGenStyle(style: GenStyle) { note("setGenStyle:${style.words}"); state = state.copy(genStyle = style) }
    override fun receiveOtpauth(uri: String) = note("receiveOtpauth")
    override fun addCode(id: String, totp: Totp) = note("addCode")
    override fun newLoginWithCode(totp: Totp) = note("newLoginWithCode")
    override fun importPicked(file: Path) = note("importPicked")
    override fun confirmImport() = note("confirmImport")
    override fun discardImportFile() = note("discardImportFile")
    override fun closeImport() = note("closeImport")
    override fun makeEmergencyKey(picture: Boolean, passphrase: String, again: String) = note("makeEmergencyKey:$picture")
    override fun keySavedElsewhere() = note("keySavedElsewhere")
    override fun chooseAnotherPicture() = note("chooseAnotherPicture")
    override fun hideInPicture(file: Path) = note("hideInPicture")
    override fun hideInGallery(index: Int) = note("hideInGallery:$index")
    override fun saveKeyImage(target: Path) = note("saveKeyImage")
    override fun checkEmergencyKey() = note("checkEmergencyKey")
    override fun scanForCheck() = note("scanForCheck")
    override fun keyImage(file: Path) = note("keyImage")
    override fun keyPassphrase(passphrase: String) = note("keyPassphrase")
    override fun setRemindUnsynced(on: Boolean) { note("setRemindUnsynced:$on"); state = state.copy(remindUnsynced = on) }
    override fun renameVault(typed: String, again: String) = note("renameVault")
    override fun addDevice() = note("addDevice")
    override fun deleteVault(confirm: String) = note("deleteVault:$confirm")
    override fun copy(text: String, secret: Boolean) = note("copy:$secret")
    override fun sendCode(code: String) = note("sendCode:$code")
    override fun showHelp(h: Help) { note("showHelp:$h"); state = state.copy(help = h) }
    override fun closeHelp() { note("closeHelp"); state = state.copy(help = null) }
    override fun dismissError() = note("dismissError")
    override fun showCode() = note("showCode")
    /** What Show code or Show CVV on the other device sent. */
    var there: com.vulti.engine.ShownThere? = null
    override fun shownThere(piece: uniffi.vulti_ffi.Totp) = there
    override fun shareCode() = note("shareCode")
    override fun dismissCode() = note("dismissCode")
    override fun denyCode() = note("denyCode")
}

/** The screenshots' desktop: no dialogs, a fixed clock. */
object FixedEnv : UiEnv {
    override fun now() = Fixtures.NOW
}

/**
 * [block] on the real window content drawn from [state] on [FakeActions],
 * [width] x [height] pixels at [scale] (null: the test's own density), the
 * clock stepped by hand and already past the first screen's animation.
 */
@Suppress("DEPRECATION") // runDesktopComposeUiTest v2 queues coroutines differently; the tests step the clock themselves.
fun uiTest(state: UiState, env: UiEnv = FixedEnv, width: Int = 700, height: Int = 900, scale: Float? = null, dark: Boolean = false,
           block: DesktopComposeUiTest.(FakeActions) -> Unit) = runDesktopComposeUiTest(width, height) {
    val fake = FakeActions(state)
    mainClock.autoAdvance = false
    setContent {
        if (scale == null) VultiApp(fake.state, fake, env, dark = dark)
        else CompositionLocalProvider(LocalDensity provides Density(scale)) { VultiApp(fake.state, fake, env, dark = dark) }
    }
    mainClock.advanceTimeBy(600)
    block(fake)
}
