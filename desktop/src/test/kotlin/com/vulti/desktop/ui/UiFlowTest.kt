// A few flows through the real screens, on FakeActions: what is typed and
// clicked reaches the actions, and the screens follow the state.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTextInput
import com.vulti.desktop.core.Help
import com.vulti.desktop.core.Pill
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UiFlowTest {
    @Test
    fun searchFiltersTheList() = uiTest(Fixtures.unlocked(), height = 1600) { fake -> // tall: the letter headers take room
        onNodeWithTag("row-a3").assertExists()
        onNodeWithTag("search").performTextInput("mail")
        mainClock.advanceTimeBy(300)
        assertTrue("setQuery:mail" in fake.calls)
        onNodeWithTag("row-a2").assertExists()
        onNodeWithTag("row-a3").assertDoesNotExist()
        onNodeWithTag("row-f1").assertDoesNotExist()
    }

    @Test
    fun pillShowsOnlyTheDecoy() = uiTest(Fixtures.unlocked()) { fake ->
        onNodeWithTag("pill-DECOY").performClick()
        mainClock.advanceTimeBy(300)
        assertEquals(Pill.DECOY, fake.state.pill)
        onNodeWithTag("row-a4").assertExists()
        onNodeWithTag("row-a1").assertDoesNotExist()
    }

    @Test
    fun vaultNameIsMasked() = uiTest(UiState(screen = Screen.VaultName)) { fake ->
        onNodeWithTag("vaultName").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        onNodeWithTag("vaultName").performTextInput("example-name")
        mainClock.advanceTimeBy(300)
        // Dots on the screen, never the name.
        onNodeWithTag("vaultName").assert(SemanticsMatcher("shows dots only") { n ->
            n.config[SemanticsProperties.EditableText].text.let { it.length == 12 && it.all { c -> c == '•' } }
        })
        onNodeWithText("Unlock").performClick()
        assertTrue("unlock:example-name" in fake.calls, fake.calls.toString())
    }

    @Test
    fun lockedHomeAsksForAWindowsHelloPin() = uiTest(
        Fixtures.locked.copy(userCheckProblem = "Set up a Windows Hello PIN to use Vulti. Open Settings, then Accounts, then Sign-in options.")
    ) { _ ->
        onNodeWithText("Set up a Windows Hello PIN to use Vulti. Open Settings, then Accounts, then Sign-in options.").assertExists()
        onNodeWithText("Unlock").assertExists()
    }

    @Test
    fun getIsForTheTypedSite() = uiTest(Fixtures.locked) { fake ->
        onNodeWithText("Get").assertIsNotEnabled()
        onNodeWithTag("get").performTextInput("bank")
        mainClock.advanceTimeBy(300)
        onNodeWithText("Get").assertIsEnabled().performClick()
        assertTrue("get:bank" in fake.calls)
        assertFalse("get-decoy:bank" in fake.calls)
    }

    @Test
    fun holdingGetSearchesTheDecoy() = uiTest(Fixtures.locked) { fake ->
        onNodeWithTag("get").performTextInput("bank")
        mainClock.advanceTimeBy(300)
        onNodeWithTag("getButton").performTouchInput { down(center) }
        mainClock.advanceTimeBy(1000)
        onNodeWithTag("getButton").performTouchInput { up() }
        mainClock.advanceTimeBy(300)
        assertTrue("get-decoy:bank" in fake.calls, fake.calls.toString())
        // Its release is not a Get too.
        assertFalse("get:bank" in fake.calls, fake.calls.toString())
    }

    @Test
    fun theDecoyPillSaysHowToGetIt() = uiTest(Fixtures.unlocked()) { fake ->
        onNodeWithText("Hold Get while locked to find only what the decoy shows.").assertDoesNotExist()
        onNodeWithTag("pill-DECOY").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Hold Get while locked to find only what the decoy shows.").assertExists()
    }

    @Test
    fun gotItOnHowVultiWorksHidesTheLineUnderTheLogo() = uiTest(Fixtures.locked) { fake ->
        HelpDone.useMemory()
        onNodeWithText("A private vault for passwords, files and 2FA codes").assertExists()
        HelpDone.set(Help.INTRO)
        mainClock.advanceTimeBy(300)
        onNodeWithText("A private vault for passwords, files and 2FA codes").assertDoesNotExist()
        HelpDone.useMemory()
    }

    @Test
    fun helpOpensAndCloses() = uiTest(Fixtures.locked) { fake ->
        onNodeWithText("How Vulti works").assertDoesNotExist()
        fake.showHelp(Help.INTRO)
        mainClock.advanceTimeBy(300)
        onNodeWithText("How Vulti works").assertExists()
        onNodeWithText("Got it").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("closeHelp" in fake.calls)
        onNodeWithText("How Vulti works").assertDoesNotExist()
    }

    @Test
    fun gotItHidesTheQuestionMark() = uiTest(Fixtures.locked) { fake ->
        onNodeWithContentDescription("Help: How Vulti works").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Got it").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("closeHelp" in fake.calls)
        onNodeWithContentDescription("Help: How Vulti works").assertDoesNotExist()
    }

    @Test
    fun deleteAsksFirst() = uiTest(Fixtures.unlocked(screen = Screen.Detail("a2"))) { fake ->
        onNodeWithText("Delete").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Delete mail.example?").assertExists()
        assertTrue(fake.calls.none { it.startsWith("delete:") })
        onAllNodesWithText("Delete")[1].performClick()
        assertTrue("delete:a2" in fake.calls, fake.calls.toString())
    }

    @Test
    fun detailLabelIsPickedAndSavedAtOnce() = uiTest(Fixtures.unlocked(screen = Screen.Detail("a2"))) { fake ->
        onNodeWithText("No label").assertExists()
        onNodeWithTag("labelRow").performScrollTo().performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("label-work").performClick()
        assertTrue("setLabel:a2:work" in fake.calls, fake.calls.toString())
    }

    @Test
    fun editFormSavesTheLabel() = uiTest(Fixtures.unlocked(screen = Screen.Edit("a2")), height = 1600) { fake ->
        onNodeWithTag("labelField").performScrollTo().performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("label-finance").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("labelField").assert(hasText("Finance", substring = true))
        onNodeWithTag("save").performClick()
        assertTrue(fake.calls.any { it.startsWith("saveEntry:") && it.endsWith(":label=finance") }, fake.calls.toString())
    }

    @Test
    fun sortLabelGroupsTheList() {
        val base = Fixtures.unlocked()
        val entries = base.entries.map { e -> when (e.id) { "a1" -> e.copy(label = "finance"); "a3" -> e.copy(label = "shopping"); else -> e } }
        val state = base.copy(entries = entries, sort = com.vulti.engine.Sort.LABEL,
            visible = com.vulti.engine.visibleEntries(entries.filter { it.file == null }, "", com.vulti.engine.Sort.LABEL))
        uiTest(state, height = 1600) { _ ->
            fun top(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
            onNodeWithTag("group-label-finance").assert(hasText("Finance"))
            onNodeWithTag("group-label-none").assert(hasText("No label"))
            onNodeWithTag("group-label-work").assertDoesNotExist()
            onNodeWithTag("group-all").assertDoesNotExist()
            val order = listOf("group-label-finance", "row-a1", "group-label-shopping", "row-a3", "group-label-none", "row-a2").map(::top)
            assertEquals(order.sorted(), order, "Finance, its login, Shopping, its login, then No label")
            // A group folds from its header, and opens again.
            onNodeWithTag("group-label-finance").performClick()
            mainClock.advanceTimeBy(300)
            onNodeWithTag("row-a1").assertDoesNotExist()
            onNodeWithTag("row-a3").assertExists()
            onNodeWithTag("group-label-finance").performClick()
            mainClock.advanceTimeBy(300)
            onNodeWithTag("row-a1").assertExists()
        }
    }

    @Test
    fun sortUsernameGroupsTheList() {
        val base = Fixtures.unlocked()
        val logins = base.entries.filter { it.file == null }
        val state = base.copy(sort = com.vulti.engine.Sort.USERNAME,
            visible = com.vulti.engine.visibleEntries(logins, "", com.vulti.engine.Sort.USERNAME))
        uiTest(state, height = 1600) { _ ->
            fun top(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
            onNodeWithTag("group-label-user:alex@example.com").assert(hasText("alex@example.com"))
            onNodeWithTag("group-label-user:alex.shopper").assert(hasText("alex.shopper"))
            onNodeWithTag("group-all").assertDoesNotExist()
            val order = listOf("group-label-user:alex.shopper", "row-a3", "group-label-user:alex@example.com", "row-a1", "row-a2").map(::top)
            assertEquals(order.sorted(), order, "each username's group A to Z, its logins under it")
            // A group folds from its header.
            onNodeWithTag("group-label-user:alex@example.com").performClick()
            mainClock.advanceTimeBy(300)
            onNodeWithTag("row-a1").assertDoesNotExist()
            onNodeWithTag("row-a3").assertExists()
        }
    }

    @Test
    fun sortRetiredGroupsAndLabelsThem() {
        val base = Fixtures.unlocked()
        val entries = base.entries.map { e -> if (e.id == "a2") e.copy(retiredAt = 1_700_000_000u) else e }
        val logins = entries.filter { it.file == null }
        uiTest(base.copy(entries = entries, visible = com.vulti.engine.visibleEntries(logins, "", com.vulti.engine.Sort.NAME))) { _ ->
            onNodeWithTag("row-a2").assertDoesNotExist()
            onNodeWithTag("group-retired").assertDoesNotExist()
        }
        uiTest(base.copy(entries = entries, sort = com.vulti.engine.Sort.RETIRED,
            visible = com.vulti.engine.visibleEntries(logins, "", com.vulti.engine.Sort.RETIRED))) { _ ->
            onNodeWithTag("group-retired").assert(hasText("Retired"))
            onNodeWithTag("row-a2").assertExists()
            onNodeWithTag("retired-a2", useUnmergedTree = true).assertExists()
            onNodeWithTag("row-a2").assert(hasText("retired ", substring = true))
            onNodeWithTag("row-a1").assertDoesNotExist()
            onNodeWithTag("group-recent").assertDoesNotExist()
        }
    }

    @Test
    fun sharedSwitchIsOffWhileItsKindIsOn() = uiTest(Fixtures.withKinds(Fixtures.unlocked(screen = Screen.Detail("a3")), listOf("login"))) { fake ->
        onNodeWithTag("shared").assertIsSelected().assertIsNotEnabled()
        onNodeWithTag("shared").performClick()
        onNodeWithTag("decoy").performClick()
        assertTrue(fake.calls.none { it.startsWith("setShared") }, fake.calls.toString())
        assertTrue("setInDecoy:a3:true" in fake.calls, fake.calls.toString())
    }

    /** A file has the "Shared" switch too; a login with only a one-time code cannot be shared and has none. */
    @Test
    fun sharedSwitchOnAFileAndNoneOnACodeOnlyLogin() {
        uiTest(Fixtures.unlocked(screen = Screen.Detail("f1"))) { fake ->
            onNodeWithTag("shared").assertIsNotSelected().performClick()
            assertTrue("setShared:f1:true" in fake.calls, fake.calls.toString())
        }
        uiTest(Fixtures.unlocked(screen = Screen.Detail("a6"))) { _ ->
            onAllNodesWithTag("shared").assertCountEquals(0)
            onNodeWithTag("decoy").assertExists()
        }
    }

    /** Settings has one Sharing row with its line; it opens the pane. */
    @Test
    fun settingsSharingRowOpensThePane() = uiTest(Fixtures.unlocked(screen = Screen.Settings), height = 2400) { fake ->
        onNodeWithTag("sharing").assert(hasText("3 people · 2 shared", substring = true))
        onAllNodesWithTag("shareAll").assertCountEquals(0)
        onNodeWithTag("sharing").performClick()
        assertTrue("openSharing" in fake.calls, fake.calls.toString())
    }

    /** The Sharing pane: Everything, a row per kind with its count and switch; the row opens the kind's list. */
    @Test
    fun sharingPaneSwitches() {
        uiTest(Fixtures.unlocked(screen = Screen.SharingPane), height = 2400) { fake ->
            onNodeWithText("What they get").assertExists()
            onNodeWithTag("shareEverything").assertIsNotSelected()
            // Five logins can be shared (a6 has only a one-time code), two are; both files can, none is.
            onNodeWithTag("shareKind-login").assert(hasText("Logins")).assert(hasText("2 of 5 shared"))
            onNodeWithTag("shareKind-file").assert(hasText("Files")).assert(hasText("0 of 2 shared"))
            onNodeWithTag("shareKind-card").assert(hasText("Cards")).assert(hasText("None yet"))
            for (k in listOf("login", "note", "card", "identity", "wifi", "ssh", "file")) onNodeWithTag("shareSwitch-$k", useUnmergedTree = true).assertIsOff()
            onNodeWithTag("shareSwitch-file", useUnmergedTree = true).performClick()
            onNodeWithTag("shareKind-login").performClick()
            onNodeWithTag("shareEverything").performClick()
            assertEquals(listOf("setShareKind:file:true", "openSharingKind:login", "setShareEverything:true"), fake.calls)
            com.vulti.desktop.core.SHARING_LINES.forEach { onNodeWithText(it).assertExists() }
        }
        // Logins on: its switch shows on, every login that can be shared counts, Everything stays off.
        uiTest(Fixtures.withKinds(Fixtures.unlocked(screen = Screen.SharingPane), listOf("login")), height = 2400) { _ ->
            onNodeWithTag("shareSwitch-login", useUnmergedTree = true).assertIsOn()
            onNodeWithTag("shareKind-login").assert(hasText("5 of 5 shared"))
            onNodeWithTag("shareEverything").assertIsNotSelected()
        }
        uiTest(Fixtures.withKinds(Fixtures.unlocked(screen = Screen.SharingPane), com.vulti.engine.Sharing.KINDS.map { it.kind }), height = 2400) { fake ->
            onNodeWithTag("shareEverything").assertIsSelected().performClick()
            assertEquals(listOf("setShareEverything:false"), fake.calls)
        }
    }

    /** A member's row opens its page: Same as everyone else on, nothing more; off, its own "What <name> gets". */
    @Test
    fun aMemberGetsTheDefaultOrItsOwnChoice() {
        uiTest(Fixtures.unlocked(screen = Screen.SharingPane), height = 2400) { fake ->
            onNodeWithTag("member-m1").performClick()
            assertEquals(listOf("openSharingMember:m1"), fake.calls)
        }
        val base = Fixtures.unlocked(screen = Screen.SharingMember("m1"))
        // On the default: what it gets, greyed out; Remove is here, not on the pane's rows.
        uiTest(base.copy(memberSharing = base.sharing), height = 2400) { fake ->
            onNodeWithTag("shareEverything").assertIsNotEnabled()
            onNodeWithTag("shareSwitch-file", useUnmergedTree = true).assertIsNotEnabled()
            onNodeWithTag("sameAsEveryone").assertIsSelected().performClick()
            onNodeWithTag("removeMember").performClick(); mainClock.advanceTimeBy(300)
            onAllNodesWithText("Remove", useUnmergedTree = true).filterToOne(!hasAnyAncestor(hasTestTag("removeMember"))).performClick()
            assertEquals(listOf("setOwnChoice:m1:false", "removeMember:m1", "back"), fake.calls)
        }
        uiTest(Fixtures.unlocked(screen = Screen.SharingPane), height = 2400) { _ ->
            onAllNodesWithText("Remove").assertCountEquals(0)
        }
        val own = base.copy(members = base.members.map { if (it.id == "m1") it.copy(own = true) else it }, memberSharing = base.sharing)
        uiTest(own, height = 2400) { fake ->
            onNodeWithTag("sameAsEveryone").assertIsNotSelected()
            onNodeWithTag("shareEverything").assertIsEnabled()
            onNodeWithText("What Sam's phone (example) gets").assertExists()
            onNodeWithTag("shareSwitch-file", useUnmergedTree = true).performClick()
            onNodeWithTag("shareKind-login").performClick()
            assertEquals(listOf("setMemberShareKind:m1:file:true", "openMemberKind:m1:login"), fake.calls)
        }
        uiTest(own.copy(screen = Screen.SharingPane), height = 2400) { _ ->
            onNodeWithText("What they get by default").assertExists()
            onNodeWithTag("member-m1").assert(hasText("Own choice", substring = true))
        }
    }

    /** A bot's page (SPEC.md 6.33): Logins, Ask first or Always available; Always available's list; a grant with End access. */
    @Test
    fun aBotsLogins() {
        uiTest(Fixtures.botPage(screen = Screen.SharingPane), height = 2400) { _ ->
            onNodeWithTag("member-b1").assert(hasText("Bot · ", substring = true))
        }
        uiTest(Fixtures.botPage(), height = 2400) { fake ->
            onNodeWithTag("botLogins-1").performScrollTo().assertIsSelected()
            onNodeWithText("Example Bot sees its logins, and asks before it gets a password.").assertExists()
            onNodeWithTag("botAlways").assert(hasText("1 login", substring = true)).performClick()
            onNodeWithTag("grant-g1").assert(hasText("Using 2 logins until", substring = true)).performClick()
            onNodeWithTag("endAccess-g1", useUnmergedTree = true).performClick()
            onNodeWithTag("botLogins-2").performClick()
            assertEquals(listOf("openBotAlways:b1", "openGrant:b1:g1", "endLoginAccess:g1", "setAskFirst:b1:false"), fake.calls)
        }
        // Always available: no Always available row, the other line; no grant, no row.
        val open = Fixtures.botPage().let { s -> s.copy(members = s.members.map { if (it.id == "b1") it.copy(askFirst = false) else it }, loginGrants = emptyList()) }
        uiTest(open, height = 2400) { fake ->
            onNodeWithTag("botLogins-2").performScrollTo().assertIsSelected()
            onNodeWithText("Example Bot holds the passwords of the logins it gets.").assertExists()
            onAllNodesWithTag("botAlways").assertCountEquals(0)
            onAllNodesWithTag("grant-g1").assertCountEquals(0)
            onNodeWithTag("botLogins-1").performClick()
            assertEquals(listOf("setAskFirst:b1:true"), fake.calls)
        }
        // Not a bot: no Logins choice.
        uiTest(Fixtures.botPage(screen = Screen.SharingMember("m1")), height = 2400) { _ ->
            onAllNodesWithTag("botLogins-1").assertCountEquals(0)
        }
        uiTest(Fixtures.botPage(screen = Screen.BotAlways("b1"))) { fake ->
            onNodeWithTag("always-a2").assertIsSelected()
            onNodeWithTag("always-a1").assertIsNotSelected().performClick()
            onNodeWithTag("always-a2").performClick()
            onNodeWithText("For jobs that run with nobody to approve them.").assertExists()
            assertEquals(listOf("setAlwaysAvailable:b1:a1:true", "setAlwaysAvailable:b1:a2:false"), fake.calls)
        }
        uiTest(Fixtures.botPage(screen = Screen.GrantLogins("b1", "g1"))) { fake ->
            onNodeWithText("alex.shopper").assertExists()
            onAllNodesWithText("mail.example").assertCountEquals(0)
            onNodeWithTag("endAccess").performClick()
            assertEquals(listOf("endLoginAccess:g1", "back"), fake.calls)
        }
    }

    /** A bot asks for logins: all ticked, 1 day; untick one and pick 1 month, Allow; Decline; a change ask's health and footer; Allowed. */
    @Test
    fun aBotAsksForLogins() {
        uiTest(Fixtures.unlocked().copy(loginAsk = Fixtures.loginAsk())) { fake ->
            onNodeWithText("Example Bot wants 2 logins").assertExists()
            onNodeWithText("\u201Cpay the example bill\u201D").assertExists()
            onNodeWithTag("loginTick-a1").assertIsOn()
            onNodeWithTag("loginFor-1").assertIsSelected()
            onNodeWithText("Includes 2FA codes for the next 5 minutes.").assertExists()
            onNodeWithTag("loginTick-a1").performClick(); mainClock.advanceTimeBy(100)
            onAllNodesWithTag("loginCodes").assertCountEquals(0)
            onNodeWithTag("loginTick-a1").performClick(); mainClock.advanceTimeBy(100)
            onNodeWithTag("loginTick-a3").performClick(); mainClock.advanceTimeBy(100)
            onNodeWithTag("loginTick-a3").assertIsOff()
            onNodeWithTag("loginFor-3").performClick(); mainClock.advanceTimeBy(100)
            onNodeWithTag("loginAllow").performClick()
            assertEquals(listOf("allowLoginAsk:a1:43200"), fake.calls)
        }
        uiTest(Fixtures.unlocked().copy(loginAsk = Fixtures.loginAsk())) { fake ->
            onNodeWithTag("loginDecline").performClick()
            mainClock.advanceTimeBy(300)
            assertEquals(listOf("declineLoginAsk"), fake.calls)
            onAllNodesWithTag("loginAsk").assertCountEquals(0)
        }
        uiTest(Fixtures.unlocked().copy(loginAsk = Fixtures.loginAsk(change = true))) { _ ->
            onNodeWithText("Example Bot wants 2 logins").assertExists()
            onAllNodesWithText("Reused on 3 logins · Weak. Too short").assertCountEquals(0)
            onNodeWithText("Includes 2FA codes for the next 8 hours.").assertExists()
        }
        // On a locked computer: that a bot asks, never who or what; then Review, or Unlock when nothing is in quick access.
        uiTest(Fixtures.lockedHome().copy(lockedAsk = Fixtures.lockedAsk())) { fake ->
            onNodeWithText("A bot is asking for logins").assertExists()
            onAllNodesWithText("Example Bot", substring = true).assertCountEquals(0)
            onAllNodesWithText("example bill", substring = true).assertCountEquals(0)
            onNodeWithTag("askReview").performClick()
            assertEquals(listOf("reviewLoginAsk"), fake.calls)
        }
        uiTest(Fixtures.lockedHome().copy(lockedAsk = Fixtures.lockedAsk(needsUnlock = true))) { _ ->
            onAllNodesWithTag("askReview").assertCountEquals(0)
            onNodeWithTag("askUnlock").assertExists()
            onNodeWithTag("askNotNow").performClick()
            mainClock.advanceTimeBy(300)
            onAllNodesWithTag("lockedAsk").assertCountEquals(0)
        }
        uiTest(Fixtures.lockedHome().copy(loginAsk = Fixtures.loginAsk().copy(locked = true, needUnlock = 1))) { _ ->
            onNodeWithText("Unlock to answer for 1 more.").assertExists()
        }
        // One login: its whole site, and no tick box; Allow is for it.
        uiTest(Fixtures.unlocked().copy(loginAsk = Fixtures.loginAskOne())) { fake ->
            onNodeWithText("accounts.example.com").assertExists()
            onNodeWithTag("loginTick-s1", useUnmergedTree = true).performClick(); mainClock.advanceTimeBy(100)
            onNodeWithText("Includes 2FA codes for the next 5 minutes.").assertExists()
            onNodeWithTag("loginAllow").performClick()
            assertEquals(listOf("allowLoginAsk:s1:1440"), fake.calls)
        }
        // After an open code ask.
        val code = com.vulti.engine.MemberAsk("c1", "bank.example", "alex@example.com", "Example Phone", "", Fixtures.NOW)
        uiTest(Fixtures.unlocked().copy(loginAsk = Fixtures.loginAsk(), memberAsk = com.vulti.desktop.core.MemberAskState(code))) { _ ->
            onAllNodesWithTag("loginAsk").assertCountEquals(0)
        }
        // Its Decline, as closing it does.
        uiTest(Fixtures.unlocked().copy(memberAsk = com.vulti.desktop.core.MemberAskState(code))) { fake ->
            onNodeWithText("bank.example · alex@example.com").assertExists()
            onNodeWithText("Decline").performClick()
            assertEquals(listOf("declineAsk"), fake.calls)
        }
    }

    /** A kind's list: a switch per entry, the entry's own "Shared"; all on and disabled while the kind is on. */
    @Test
    fun sharingKindList() {
        uiTest(Fixtures.unlocked(screen = Screen.SharingKind("login"))) { fake ->
            onNodeWithText("Logins").assertExists()
            onNodeWithTag("shareOne-a1").assertIsSelected()
            onNodeWithTag("shareOne-a3").assertIsNotSelected().performClick()
            onAllNodesWithTag("shareOne-a6").assertCountEquals(0)
            onAllNodesWithTag("shareOne-f1").assertCountEquals(0)
            assertEquals(listOf("setShared:a3:true"), fake.calls)
        }
        uiTest(Fixtures.withKinds(Fixtures.unlocked(screen = Screen.SharingKind("login")), listOf("login"))) { fake ->
            onNodeWithText("Turn off Logins to choose one by one").assertExists()
            onNodeWithTag("shareOne-a3").assertIsSelected().assertIsNotEnabled()
            onNodeWithTag("shareOne-a3").performClick()
            assertTrue(fake.calls.isEmpty(), fake.calls.toString())
        }
        uiTest(Fixtures.unlocked(screen = Screen.SharingKind("card"))) { _ -> onNodeWithText("None yet").assertExists() }
    }

    @Test
    fun noShare2faCodesSwitch() = uiTest(Fixtures.unlocked(screen = Screen.Settings)) { _ ->
        onAllNodesWithTag("shareCodes").assertCountEquals(0)
    }

    @Test
    fun generatorShowsStrength() = uiTest(Fixtures.unlocked(screen = Screen.Edit(null))) { _ ->
        onNodeWithTag("strength").assertDoesNotExist()
        onNodeWithTag("generate").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("strength").assertExists()
        onNodeWithText("Generate another").assertExists()
    }

    @Test
    fun reminderSwitchInSettings() = uiTest(Fixtures.unlocked(screen = Screen.Settings)) { fake ->
        onNodeWithText("Remind me about unsynced passwords").assertExists()
        onNodeWithTag("remindUnsynced").assertIsSelected()
        onNodeWithTag("remindUnsynced").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("setRemindUnsynced:false" in fake.calls, fake.calls.toString())
        onNodeWithTag("remindUnsynced").assertIsNotSelected()
    }

    @Test
    fun memberShowsWhenItWasUpdated() = uiTest(Fixtures.locked.copy(sharedBy = "Robin Example", sharedUpdatedMs = Fixtures.NOW - 3 * 60_000)) { _ ->
        val text = onNodeWithTag("sharedBy", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text }
        assertTrue(text.startsWith("Shared by Robin Example · Updated "), text)
    }

    @Test
    fun createVaultChoosesASetupThenTheName() = uiTest(UiState(screen = Screen.NoVault)) { fake ->
        // The setups alone: no name field yet, and no watch (it pairs with a phone).
        onNodeWithTag("vaultNameAgain").assertDoesNotExist()
        onNodeWithTag("setup-0").assertDoesNotExist()
        // 1 device: this computer with a QR code and a picture key (SPEC.md 6.27).
        for ((devices, call) in listOf(3 to "createVault:false", 2 to "createVault:true", 1 to "createVault:one")) {
            onNodeWithTag("setup-$devices").performClick()
            mainClock.advanceTimeBy(300)
            onNodeWithTag("setup-$devices").assertDoesNotExist()
            onNodeWithTag("vaultNameAgain").performTextInput("example")
            mainClock.advanceTimeBy(300)
            onNodeWithText("Create vault").performClick()
            mainClock.advanceTimeBy(300)
            assertTrue(call in fake.calls, "${fake.calls}")
            onNodeWithText("Back").performClick()
            mainClock.advanceTimeBy(300)
        }
        onNodeWithTag("setup-3").assertExists()
    }

    @Test
    fun aOneDeviceVaultOpensWithItsKey() = uiTest(UiState(screen = Screen.KeyOpen, hasMain = true, mainOneDevice = true)) { fake ->
        onNodeWithText("Open with your key").assertExists()
        onNodeWithText(com.vulti.desktop.core.OPEN_WITH_KEY_LINE).assertExists()
        onNodeWithTag("chooseKey").assertExists()
        onNodeWithTag("useCode").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("startScan" in fake.calls, "${fake.calls}")
    }

    @Test
    fun aOneDeviceVaultsKeyScreensSayCodeAndKey() = uiTest(Fixtures.unlocked(screen = Screen.KeyForm).copy(oneStep = com.vulti.desktop.core.OneStep.QR)) { _ ->
        onNodeWithText("Your QR code").assertExists()
        onNodeWithText(com.vulti.desktop.core.ONE_QR_LINE).assertExists()
        // Always a QR code: no Picture / QR choice, and no "Saved on my other device".
        onNodeWithTag("keyForm-1").assertDoesNotExist()
        onNodeWithText("Saved on my other device").assertDoesNotExist()
        // A QR is a code, never a key.
        onNodeWithText("Make code").assertExists()
        onNodeWithText(com.vulti.desktop.core.KEY_PASSPHRASE_WARNING).assertExists()
        onAllNodesWithText("key", substring = true, ignoreCase = true).assertCountEquals(0)
    }

    @Test
    fun aOneDeviceVaultsListAsksForABackup() = uiTest(Fixtures.unlocked().copy(oneDevice = true, openedWithKey = true, backupDue = true,
        devices = Fixtures.unlocked().devices.take(1))) { fake ->
        onNodeWithTag("backupDue").assertExists()
        onNodeWithText(com.vulti.desktop.core.NO_BACKUP_YET).assertExists()
        onNodeWithText("Not now").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("backupNotNow" in fake.calls, "${fake.calls}")
    }

    @Test
    fun keyFormPictureFirstThenQrNeedsItsPassphrase() = uiTest(Fixtures.unlocked(screen = Screen.KeyForm)) { fake ->
        onNodeWithTag("keyForm-1").assertIsSelected()
        onNodeWithText("Make key").assertIsEnabled()
        onNodeWithTag("keyForm-2").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Make key").assertDoesNotExist()
        onNodeWithText("Make code").assertIsNotEnabled()
        onNodeWithTag("passphrase").performTextInput("a long passphrase")
        onNodeWithTag("passphraseAgain").performTextInput("a long passphrase")
        mainClock.advanceTimeBy(300)
        onNodeWithText("Make code").assertIsEnabled().performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("makeEmergencyKey:false" in fake.calls, "${fake.calls}")
    }

    @Test
    fun keyFormSavedOnMyOtherDevice() = uiTest(Fixtures.unlocked(screen = Screen.KeyForm)) { fake ->
        // Under Make key, with no Not now: the key must be saved (here or on the other device).
        onNodeWithText("Make key").assertExists()
        onNodeWithText("Not now").assertDoesNotExist()
        onNodeWithText("Saved on my other device").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("keySavedElsewhere" in fake.calls, "${fake.calls}")
    }

    @Test
    fun settingsShowOneRowPerDeviceAndCountThem() = uiTest(Fixtures.unlocked(screen = Screen.Settings)) { _ ->
        onAllNodesWithText("Device 1 of", substring = true).assertCountEquals(0)
        onNodeWithText("EXAMPLE-PC").assertExists()
        onNodeWithText("Other Example Phone").assertExists()
        onNodeWithText(com.vulti.desktop.core.ADD_DEVICE_LINE).assertExists()
        onNodeWithText(com.vulti.desktop.core.DELETE_LINE).assertExists()
    }

    @Test
    fun aTwoDeviceVaultSaysSo() {
        val two = Fixtures.unlocked(screen = Screen.Settings).let { it.copy(devices = it.devices.take(2)) }
        uiTest(two) { _ ->
            onNodeWithText("Other Example Phone").assertDoesNotExist()
            onNodeWithText(com.vulti.desktop.core.ADD_DEVICE_LINE_TWO).assertExists()
            onNodeWithText(com.vulti.desktop.core.DELETE_LINE_TWO).assertExists()
        }
        uiTest(two.copy(screen = Screen.Rename)) { _ -> onNodeWithText("Needs your other device").assertExists() }
        uiTest(Fixtures.unlocked(screen = Screen.Rename)) { _ -> onNodeWithText("Needs both other devices").assertExists() }
    }

    @Test
    fun helpFollowsThePill() = uiTest(Fixtures.unlocked()) { fake ->
        onNodeWithContentDescription("Help: Your vault").performClick()
        mainClock.advanceTimeBy(300)
        assertEquals(Help.VAULT, fake.state.help)
        onNodeWithText("Changes sync with your other device while both are open.").assertExists()
        fake.closeHelp()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("pill-SHARED").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithContentDescription("Help: Sharing").performClick()
        mainClock.advanceTimeBy(300)
        assertEquals(Help.SHARING, fake.state.help)
        fake.closeHelp()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("pill-DECOY").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithContentDescription("Help: The decoy vault").assertExists()
    }

    @Test
    fun keyScreensSaveToFilesAndScan() = uiTest(Fixtures.unlocked(screen = Screen.KeyShown("VULTIK1:EXAMPLE-ONLY", null, 0))) { fake ->
        onNodeWithText("Save to Files").assertExists()
        onNodeWithText("Check code").assertExists()
        onNodeWithText("Not now").assertDoesNotExist()
        // The QR clicked: alone over the window; a click closes it.
        onNodeWithTag("keyFullScreen").assertDoesNotExist()
        onNodeWithTag("keyQr").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("keyFullScreen").assertExists()
        onNodeWithTag("keyFullScreen").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("keyFullScreen").assertDoesNotExist()
        onNodeWithText("Check code").assertExists()
        fake.state = fake.state.copy(screen = Screen.CheckKey(picture = false))
        mainClock.advanceTimeBy(300)
        onNodeWithText(com.vulti.desktop.core.CHECK_QR_LINE).assertExists()
        // Nothing under Scan and Choose image.
        onNodeWithText("Show key").assertDoesNotExist()
        onNodeWithText("Not now").assertDoesNotExist()
        onNodeWithText("Scan").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("scanForCheck" in fake.calls, "${fake.calls}")
    }

    @Test
    fun keyPictureFullScreenAndChooseAnother() = uiTest(Fixtures.unlocked(screen = Screen.KeyShown(null, ByteArray(16 * 12 * 4) { -1 }, 16, 12))) { fake ->
        onNodeWithTag("keyPicture").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("keyFullScreen").assertExists().performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("keyFullScreen").assertDoesNotExist()
        onNodeWithText("Another").assertDoesNotExist()
        onNodeWithText("Choose another picture").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("chooseAnotherPicture" in fake.calls, "${fake.calls}")
    }

    /** The picture key's picture: Upload a picture, or one of the gallery's; a refusal's line; the wait while it is hidden. */
    @Test
    fun choosingThePictureForTheKey() = uiTest(Fixtures.unlocked(screen = Screen.ChoosePicture(check = true)), PictureEnv, height = 1200) { fake ->
        onNodeWithText(com.vulti.desktop.core.CHOOSE_PICTURE_LINE).assertExists()
        onNodeWithText("Back").assertDoesNotExist()
        onNodeWithText("Cancel").assertDoesNotExist()
        val count = uniffi.vulti_ffi.emergencyGalleryCount().toInt()
        assertTrue(count > 1, "a gallery to pick from")
        for (i in 0 until count) onNodeWithTag("gallery-$i").assertExists()
        onNodeWithTag("gallery-1").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("hideInGallery:1" in fake.calls, "${fake.calls}")
        onNodeWithTag("uploadPicture").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("hideInPicture" in fake.calls, "${fake.calls}")
        fake.state = fake.state.copy(screen = Screen.ChoosePicture(check = true, back = true, error = com.vulti.desktop.core.PICTURE_CANT_HOLD))
        mainClock.advanceTimeBy(300)
        onNodeWithTag("pictureError").assertExists()
        onNodeWithText(com.vulti.desktop.core.PICTURE_CANT_HOLD).assertExists()
        onNodeWithText("Back").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        mainClock.advanceTimeBy(300)
        assertTrue("back" in fake.calls, "${fake.calls}")
        fake.state = fake.state.copy(screen = Screen.ChoosePicture(hiding = true))
        mainClock.advanceTimeBy(300)
        onNodeWithText(com.vulti.desktop.core.HIDING_PICTURE).assertExists()
        onNodeWithTag("uploadPicture").assertDoesNotExist()
        onNodeWithTag("gallery-1").assertDoesNotExist()
    }

    /**
     * The picture made on another device: "Picture key made on <device>"
     * with Check key where the run ends with the check, else Done; and the
     * guest's line when its connection closed with no picture made.
     */
    @Test
    fun pictureMadeOnAnotherDevice() = uiTest(Fixtures.unlocked(screen = Screen.PictureMade("Pixel", check = true))) { fake ->
        onNodeWithText("Picture key made on Pixel").assertExists()
        onNodeWithText("Done").assertDoesNotExist()
        onNodeWithText("Choose another picture").assertDoesNotExist()
        onNodeWithText("Check key").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("checkEmergencyKey" in fake.calls, "${fake.calls}")
        fake.state = fake.state.copy(screen = Screen.PictureMade("Pixel", check = false))
        mainClock.advanceTimeBy(300)
        onNodeWithText("Check key").assertDoesNotExist()
        onNodeWithText("Done").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("done" in fake.calls, "${fake.calls}")
        fake.state = fake.state.copy(screen = Screen.Result(false, com.vulti.desktop.core.NO_PICTURE_MADE,
            com.vulti.desktop.core.makeItOn("Pixel")))
        mainClock.advanceTimeBy(300)
        onNodeWithText("No picture was made here").assertExists()
        onNodeWithText("Make it on Pixel, or export the emergency key again").assertExists()
        onNodeWithText("Done").assertExists()
        assertEquals("Make it on your other device", com.vulti.desktop.core.makeItOn(null))
    }

    /** A picture key shown after the connection closed: no Choose another picture (the picture key is gone). */
    @Test
    fun keyPictureWithoutAnother() = uiTest(Fixtures.unlocked(screen = Screen.KeyShown(null, ByteArray(16 * 12 * 4) { -1 }, 16, 12,
        check = false, another = false))) { _ ->
        onNodeWithText("Save to Files").assertExists()
        onNodeWithText("Choose another picture").assertDoesNotExist()
        onNodeWithText("Done").assertExists()
    }

    /**
     * The picture another device made and sent here (APP-PROTOCOL.md "The
     * picture on every device"): first "Picture key made on Pixel" /
     * "Receiving the picture"; then the picture as the key, "Made on Pixel",
     * Save to Files and Check key (or Done), never Choose another picture;
     * the line alone once nothing more can come.
     */
    @Test
    fun receivedPictureKey() = uiTest(Fixtures.unlocked(screen = Screen.PictureMade("Pixel", check = true, receiving = true))) { fake ->
        onNodeWithText("Picture key made on Pixel").assertExists()
        onNodeWithText("Receiving the picture").assertExists()
        // No way on until the picture is here.
        onNodeWithText("Check key").assertDoesNotExist()
        onNodeWithText("Done").assertDoesNotExist()
        // The picture came, whole and checked. Even with `another` left on, a picture made elsewhere has no other.
        fake.state = fake.state.copy(screen = Screen.KeyShown(null, ByteArray(16 * 12 * 4) { -1 }, 16, 12, check = true,
            png = byteArrayOf(1), madeOn = "Pixel"))
        mainClock.advanceTimeBy(300)
        onNodeWithText("Your emergency key").assertExists()
        onNodeWithText("Made on Pixel").assertExists()
        onNodeWithTag("keyPicture").assertExists()
        onNodeWithText(com.vulti.desktop.core.SAME_KEY_WARNING).assertExists()
        onNodeWithText("Receiving the picture").assertDoesNotExist()
        onNodeWithText("Save to Files").assertExists()
        onNodeWithText("Choose another picture").assertDoesNotExist()
        // Until every device has it: no Check key, the waiting line.
        fake.state = fake.state.copy(keyWaiting = true)
        mainClock.advanceTimeBy(300)
        onNodeWithText("Check key").assertDoesNotExist()
        onNodeWithText(com.vulti.desktop.core.WAITING_FOR_DEVICES).assertExists()
        fake.state = fake.state.copy(keyWaiting = false)
        mainClock.advanceTimeBy(300)
        onNodeWithText(com.vulti.desktop.core.WAITING_FOR_DEVICES).assertDoesNotExist()
        onNodeWithText("Check key").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        mainClock.advanceTimeBy(300)
        assertTrue("checkEmergencyKey" in fake.calls, "${fake.calls}")
        // An export's guest: Done.
        fake.state = fake.state.copy(screen = Screen.KeyShown(null, ByteArray(16 * 12 * 4) { -1 }, 16, 12, check = false,
            another = false, madeOn = "Pixel"))
        mainClock.advanceTimeBy(300)
        onNodeWithText("Made on Pixel").assertExists()
        onNodeWithText("Done").assertExists()
        onNodeWithText("Choose another picture").assertDoesNotExist()
        // Nothing more can come: the line alone.
        fake.state = fake.state.copy(screen = Screen.PictureMade("Pixel", check = false))
        mainClock.advanceTimeBy(300)
        onNodeWithText("Picture key made on Pixel").assertExists()
        onNodeWithText("Receiving the picture").assertDoesNotExist()
        onNodeWithText("Done").assertExists()
    }

    /** Upload a picture's dialog, answered with a made-up image file. */
    private object PictureEnv : UiEnv {
        override fun now() = Fixtures.NOW
        override fun openFile(title: String, csv: Boolean, picture: Boolean): java.nio.file.Path? =
            if (picture) java.nio.file.Path.of("example.png") else null
    }

    @Test
    fun listSaysTheKeyIsNotSavedAndExportsIt() = uiTest(Fixtures.unlocked().copy(keyNotSaved = true, devices = Fixtures.unlocked().devices.take(2))) { fake ->
        onNodeWithTag("keyNotSaved").assertExists()
        onNodeWithText(com.vulti.desktop.core.KEY_NOT_SAVED).assertExists()
        onNodeWithTag("exportKey").performClick()
        mainClock.advanceTimeBy(400)
        assertTrue("openExportKey" in fake.calls, "${fake.calls}")
        // Export emergency key: the same form as setup's, with Export and Cancel.
        onNodeWithText("Export emergency key").assertExists()
        onNodeWithText(com.vulti.desktop.core.exportKeyHint(true)).assertExists()
        onNodeWithText("Saved on my other device").assertDoesNotExist()
        onNodeWithTag("makeKey").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("makeEmergencyKey:true" in fake.calls, "${fake.calls}")
        onNodeWithText("Cancel").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("back" in fake.calls, "${fake.calls}")
    }

    @Test
    fun openedWithTheKeySaysSoAndAddsADevice() = uiTest(Fixtures.unlocked().copy(openedWithKey = true, keyNotSaved = true, linkedTo = null)) { fake ->
        onNodeWithTag("openedWithKey").assertExists()
        onNodeWithText(com.vulti.desktop.core.OPENED_WITH_KEY).assertExists()
        onNodeWithText("Not linked").assertDoesNotExist()
        // No "not saved" line while the key itself is what opened the vault.
        onNodeWithTag("keyNotSaved").assertDoesNotExist()
        onNodeWithText("Add device").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("addDevice" in fake.calls, "${fake.calls}")
    }

    @Test
    fun openWithTheKeyAsksPassphraseAndName() = uiTest(Fixtures.locked.copy(screen = Screen.OpenKey(passphrase = true))) { fake ->
        onNodeWithText("Its passphrase, and your vault name").assertExists()
        onNodeWithTag("openWithKey").assertIsNotEnabled()
        onNodeWithTag("openPassphrase").performTextInput("example passphrase")
        onNodeWithTag("openName").performTextInput("example")
        mainClock.advanceTimeBy(300)
        onNodeWithTag("openName").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        onNodeWithTag("openWithKey").assertIsEnabled().performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("openWithKey:example passphrase:example" in fake.calls, "${fake.calls}")
    }

    @Test
    fun scanSaysAPictureKeyIsChosenNotScanned() = uiTest(UiState(screen = Screen.Scan(camera = true))) { _ ->
        onNodeWithTag("pictureKeyHint").assertDoesNotExist()
        mainClock.advanceTimeBy(4_200)
        onNodeWithText(com.vulti.desktop.core.PICTURE_KEY_HINT).assertExists()
    }

    @Test
    fun openWithAKeyPictureAsksOnlyTheName() = uiTest(Fixtures.locked.copy(screen = Screen.OpenKey(passphrase = false))) { fake ->
        onNodeWithText("Your vault name").assertExists()
        onNodeWithTag("openPassphrase").assertDoesNotExist()
        onNodeWithTag("openName").performTextInput("example")
        mainClock.advanceTimeBy(300)
        onNodeWithTag("openWithKey").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("openWithKey::example" in fake.calls, "${fake.calls}")
    }

    @Test
    fun healthRowOpensTheHealthPage() = uiTest(Fixtures.unlocked().copy(health = Fixtures.health)) { fake ->
        onNodeWithTag("health").assertExists().performClick()
        mainClock.advanceTimeBy(400)
        assertTrue("openHealth" in fake.calls, "${fake.calls}")
        onNodeWithText("2 of 5 logins need a new password.").assertExists()
        onNodeWithText(HealthWords.TURN_ON).assertExists()
        onNodeWithText("Breached (1)").assertExists()
        onNodeWithText("Reused (2)").assertExists()
        onNodeWithText("Weak (1)").assertExists()
        onAllNodesWithText(HealthWords.CHANGE)[0].performClick()
        mainClock.advanceTimeBy(300)
        assertTrue(fake.calls.any { it.startsWith("openSite:https://mail.example") }, "${fake.calls}")
    }

    @Test
    fun anIncompleteBreachCheckSaysSoWithTryAgain() = uiTest(Fixtures.unlocked(screen = Screen.Health)
        .copy(health = Fixtures.health, breachCheck = true, breachIncomplete = true)) { fake ->
        onNodeWithText(HealthWords.TURN_ON).assertDoesNotExist()
        onNodeWithText(HealthWords.BREACH_INCOMPLETE).assertExists()
        onNodeWithText("Try again").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("retryBreachCheck" in fake.calls, "${fake.calls}")
    }

    @Test
    fun healthRowIsOnTheWholeVaultOnly() = uiTest(Fixtures.unlocked(Pill.DECOY).copy(health = Fixtures.health)) { _ ->
        onNodeWithTag("health").assertDoesNotExist()
    }

    @Test
    fun loginDetailShowsHealthAndOpensTheLoginPage() = uiTest(Fixtures.unlocked(screen = Screen.Detail("a2")).copy(health = Fixtures.health,
        entries = Fixtures.entries.map { if (it.id == "a2") it.copy(loginUrl = "https://mail.example/signin") else it }), height = 1400) { fake ->
        onNodeWithText("Seen 3 times in leaked password lists").assertExists()
        onNodeWithText("Also used on 1 other login").assertExists()
        onNodeWithText(HealthWords.AFTER_CHANGE).assertExists()
        onNodeWithText("Login page").assertExists()
        onNodeWithText("https://mail.example/signin").assertExists()
        onNodeWithTag("openSite").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("openSite:https://mail.example/signin" in fake.calls, "${fake.calls}")
    }

    @Test
    fun breachCheckIsASetting() = uiTest(Fixtures.unlocked(screen = Screen.Settings), height = 2400) { fake ->
        onNodeWithText(HealthWords.BREACH_FOOTER).assertExists()
        onNodeWithTag("breachCheck").assertIsNotSelected().performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("setBreachCheck:true" in fake.calls, "${fake.calls}")
        onNodeWithTag("breachCheck").assertIsSelected()
    }

    @Test
    fun activityListsWhatHappened() = uiTest(Fixtures.unlocked(screen = Screen.Settings), height = 2400) { fake ->
        onNodeWithText(com.vulti.desktop.core.ACTIVITY_LINE).assertExists()
        onNodeWithTag("activity").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("openActivity" in fake.calls, "${fake.calls}")
        onNodeWithText("Nothing yet").assertExists()
        fake.state = fake.state.copy(activity = Fixtures.activity)
        mainClock.advanceTimeBy(300)
        onNodeWithText("Got bank.example").assertExists()
        onNodeWithText("Nothing yet").assertDoesNotExist()
    }

    /** The system's dialogs, answered with made-up names. */
    private object PickEnv : UiEnv {
        override fun now() = Fixtures.NOW
        override fun saveFile(title: String, name: String): java.nio.file.Path? = java.nio.file.Path.of(name)
        override fun openFile(title: String, csv: Boolean, picture: Boolean): java.nio.file.Path? = java.nio.file.Path.of("example.vultibackup")
    }

    @Test
    fun backupSavesAndRestores() = uiTest(Fixtures.unlocked(screen = Screen.Backup).copy(backupFiles = 2 to 1_298_000L), PickEnv) { fake ->
        onNodeWithText(com.vulti.desktop.core.BACKUP_FOOTER).assertExists()
        onNodeWithTag("saveBackup").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue(fake.calls.any { it.startsWith("saveBackup:Vulti backup ") && it.endsWith(".vultibackup:true") }, "${fake.calls}")
        onNodeWithTag("includeFiles").performClick()
        onNodeWithTag("saveBackup").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue(fake.calls.last().endsWith(":false"), "${fake.calls}")
        onNodeWithTag("restoreBackup").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("restoreBackup:example.vultibackup" in fake.calls, "${fake.calls}")
        fake.state = fake.state.copy(exportBusy = true)
        mainClock.advanceTimeBy(300)
        onNodeWithText("Working…").assertExists()
    }

    @Test
    fun csvExportIsBehindAWarning() = uiTest(Fixtures.unlocked(screen = Screen.Backup), PickEnv) { fake ->
        onNodeWithTag("exportCsv").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText(com.vulti.desktop.core.CSV_CONFIRM_TITLE).assertExists()
        assertTrue(fake.calls.none { it.startsWith("exportCsv") }, "${fake.calls}")
        onNodeWithText("Export CSV").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue(fake.calls.any { it.startsWith("exportCsv:Vulti passwords ") }, "${fake.calls}")
        // Saved: the file's name, and Move CSV to Trash or Keep.
        onNodeWithText("CSV saved").assertExists()
        onNodeWithText("Move CSV to Trash").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("doneWithCsv:true" in fake.calls, "${fake.calls}")
        onNodeWithText("CSV saved").assertDoesNotExist()
    }

    @Test
    fun backupPageExportsTheEmergencyKey() = uiTest(Fixtures.unlocked(screen = Screen.Backup)) { fake ->
        onNodeWithText(com.vulti.desktop.core.exportKeyLine(false)).assertExists()
        onNodeWithTag("exportKey").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("openExportKey" in fake.calls, "${fake.calls}")
    }

    @Test
    fun theFullLoginAddressInSiteIsSavedAsTheLoginPage() = uiTest(Fixtures.unlocked(screen = Screen.Edit(null))) { fake ->
        // No separate Login page field: Site takes the full sign-in address.
        onNodeWithTag("loginPage").assertDoesNotExist()
        onNodeWithTag("site").performTextInput("https://accounts.example.com/signin")
        onNodeWithTag("save").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("saveEntry:https://accounts.example.com/signin:https://accounts.example.com/signin" in fake.calls, "${fake.calls}")
    }

    @Test
    fun plusAddsItemKinds() = uiTest(Fixtures.unlocked()) { fake ->
        onNodeWithTag("add").performClick()
        mainClock.advanceTimeBy(300)
        for (name in listOf("Card", "ID", "Wi-Fi", "Secret key")) onNodeWithText(name).assertExists()
        // SSH key is a tab of Secret key's form, not its own item here.
        onNodeWithText("SSH key").assertDoesNotExist()
        // Notes are added on the Files side (New Note).
        onNodeWithText("Secure note").assertDoesNotExist()
        // So are files and photos.
        onNodeWithTag("add-file").assertDoesNotExist()
        onNodeWithTag("takePhoto").assertDoesNotExist()
        onNodeWithTag("add-card").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("openAddItem:card" in fake.calls, "${fake.calls}")
    }

    @Test
    fun lockedPlusAddsEveryKind() = uiTest(Fixtures.locked.copy(hasOwnVault = true)) { fake ->
        onNodeWithTag("lockedAdd").performClick()
        mainClock.advanceTimeBy(300)
        // The likeliest first.
        val names = listOf("Login", "Secure note", "Card", "File", "ID", "Wi-Fi", "Secret key")
        assertEquals(names, names.sortedBy { onNodeWithText(it).fetchSemanticsNode().positionInRoot.y })
        onNodeWithTag("lockedAdd-card").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("openAddItemLocked:card" in fake.calls, "${fake.calls}")
    }

    @Test
    fun lockedPlusWithOnlySharedLoginsHasLogin() = uiTest(Fixtures.locked) { fake ->
        onNodeWithTag("lockedAdd").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("lockedAdd-login").assertExists()
        onNodeWithTag("lockedAdd-card").assertDoesNotExist()
        onNodeWithTag("lockedAdd-file").assertDoesNotExist()
    }

    @Test
    fun lockedCardIsSavedIntoTheInbox() = uiTest(Fixtures.locked.copy(hasOwnVault = true, screen = Screen.AddItemLocked("card")), height = 1200) { fake ->
        onNodeWithText("Card").assertExists()
        onNodeWithTag("title").assertDoesNotExist()
        onNodeWithTag("field-cvv").performTextInput("123")
        mainClock.advanceTimeBy(300)
        onNodeWithTag("save").assertIsEnabled().performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("saveLockedItem:card::{cvv=123}" in fake.calls, "${fake.calls}")
        assertTrue(fake.calls.none { it.startsWith("saveItem:") }, "${fake.calls}")
    }

    @Test
    fun lockedNoteHasTheFormattingBar() = uiTest(Fixtures.locked.copy(hasOwnVault = true, screen = Screen.AddItemLocked("note")), height = 1200) { fake ->
        onNodeWithTag("title").performTextInput("Gate")
        // The note's own formatting bar, without Picture (a locked save carries no files).
        onNodeWithTag("noteBar").assertExists()
        onNodeWithText("Picture").assertDoesNotExist()
        onNode(hasText("B") and hasAnyAncestor(hasTestTag("noteBar"))).performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("notes").performTextInput("code")
        mainClock.advanceTimeBy(300)
        onNodeWithTag("save").assertIsEnabled().performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("saveLockedItem:note:Gate:{}:**code**" in fake.calls, "${fake.calls}")
    }

    @Test
    fun newCardIsSaved() = uiTest(Fixtures.withItems(Screen.Edit(null, kind = "card")), height = 1200) { fake ->
        onNodeWithText("Card").assertExists()
        onNodeWithTag("save").assertIsNotEnabled()
        // No name to type: the row is named from the bank, network and number.
        onNodeWithTag("title").assertDoesNotExist()
        onNodeWithText("Bank or issuer").assertExists()
        onNodeWithText("Network").assertExists()
        onNodeWithTag("field-number").performTextInput("4111")
        mainClock.advanceTimeBy(300)
        // The number is a secret: dots until revealed.
        onNodeWithTag("field-number").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        onNodeWithTag("save").assertIsEnabled().performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("saveItem:null:card::{number=4111}" in fake.calls, "${fake.calls}")
    }

    @Test
    fun editedWifiHasNoSecurityChoice() = uiTest(Fixtures.withItems(Screen.Edit("i2")), height = 1200) { fake ->
        onNodeWithText("Edit").assertExists()
        onNodeWithText("Security").assertDoesNotExist()
        onNodeWithTag("save").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue(fake.calls.any { it.startsWith("saveItem:i2:wifi::") && "security" !in it && "ssid=Example-Home-5G" in it }, "${fake.calls}")
    }

    @Test
    fun itemsShowInTheListAndTheirDetail() = uiTest(Fixtures.withItems(), height = 1600) { fake ->
        onNodeWithTag("row-i1").assertExists()
        onNodeWithText("Example Visa").assertExists()
        fake.state = Fixtures.withItems(Screen.Detail("i2"))
        mainClock.advanceTimeBy(400)
        onNodeWithText("Network name").assertExists()
        onNodeWithText("Example-Home-5G").assertExists()
        onNodeWithText("fake-wifi-password").assertDoesNotExist()
        onNodeWithText("Shared").assertDoesNotExist()
        onNodeWithText("Show QR").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Scan with the camera to join").assertExists()
    }

    /** The fixtures' vault with a second login of mail.example, and shop.example opened before. */
    private fun longList(): com.vulti.desktop.core.UiState {
        val base = Fixtures.unlocked()
        val extra = uniffi.vulti_ffi.Entry("a7", "mail.example", "work@example.com", "fake-password-a7", "", true, 1u, 1u, false)
        val entries = base.entries + extra
        return base.copy(entries = entries, visible = com.vulti.engine.visibleEntries(entries, "", com.vulti.engine.Sort.NAME),
            recent = mapOf("a3" to 100L))
    }

    @Test
    fun longListHasSectionsUntilSearching() = uiTest(longList(), height = 1600) { fake ->
        onNodeWithTag("header-recent").assertExists()
        onNodeWithTag("section-B").assertExists()
        onNodeWithTag("section-M").assertExists()
        // mail.example's two logins are one row.
        onNodeWithTag("site-mail.example").assertExists()
        onNodeWithText("2 accounts").assertExists()
        onNodeWithTag("row-a2").assertDoesNotExist()
        onNodeWithTag("search").performTextInput("mail")
        mainClock.advanceTimeBy(300)
        assertTrue("setQuery:mail" in fake.calls)
        onNodeWithTag("header-recent").assertDoesNotExist()
        onNodeWithTag("section-M").assertDoesNotExist()
        onNodeWithTag("site-mail.example").assertDoesNotExist()
        onNodeWithTag("row-a2").assertExists()
        onNodeWithTag("row-a7").assertExists()
    }

    @Test
    fun searchPutsRecentFirstWithTheClock() {
        val base = Fixtures.unlocked()
        val state = base.copy(query = "alex", visible = com.vulti.engine.visibleEntries(base.entries.filter { it.file == null }, "alex", com.vulti.engine.Sort.NAME),
            recent = mapOf("a4" to 100L))
        uiTest(state, height = 1600) { _ ->
            val recentTop = onNodeWithTag("row-a4").fetchSemanticsNode().boundsInRoot.top
            val firstByName = onNodeWithTag("row-a1").fetchSemanticsNode().boundsInRoot.top
            assertTrue(recentTop < firstByName)
            onAllNodesWithContentDescription("Recent").assertCountEquals(1)
            onNodeWithTag("header-recent").assertDoesNotExist()
        }
    }

    /** The fixtures' vault with 45 more logins, b0 to b44: long enough for the letter tiles. */
    private fun longerList(): com.vulti.desktop.core.UiState {
        val base = Fixtures.unlocked()
        val extra = (0 until 45).map { uniffi.vulti_ffi.Entry("b$it", "zz$it.example", "u$it", "fake-password-b$it", "", true, 1u, 1u, false) }
        val entries = base.entries + extra
        // As the model publishes it: the files are on the Files side.
        return base.copy(entries = entries, visible = com.vulti.engine.visibleEntries(entries.filter { it.file == null }, "", com.vulti.engine.Sort.NAME))
    }

    @Test
    fun longListShowsLetterTilesAndOpensOne() = uiTest(longerList(), height = 1600) { _ ->
        OpenLetter.letter = null
        mainClock.advanceTimeBy(100)
        onNodeWithTag("letter-tiles").assertExists()
        onNodeWithTag("section-Z").assertDoesNotExist()
        onNodeWithTag("row-b1").assertDoesNotExist()
        onNodeWithTag("tile-Z").assertIsNotSelected().performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("tile-Z").assertIsSelected()
        onNodeWithTag("section-Z").assertExists()
        onNodeWithTag("section-B").assertDoesNotExist()
        onNodeWithTag("row-b1").assertExists()
        onNodeWithTag("tile-Z").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("section-Z").assertDoesNotExist()
        OpenLetter.letter = null
    }

    @Test
    fun allTileOpensEverySection() = uiTest(longerList(), height = 1600) { _ ->
        OpenLetter.letter = null
        mainClock.advanceTimeBy(100)
        // "All" first, with every row in the sections (51 logins; the 2 files are on the Files side).
        onNodeWithTag("tile-All").assertIsNotSelected()
        onNodeWithText("51").assertExists()
        onNodeWithTag("section-B").assertDoesNotExist()
        onNodeWithTag("tile-All").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("tile-All").assertIsSelected()
        // Rows from two letters at once.
        onNodeWithTag("section-B").assertExists()
        onNodeWithTag("section-C").assertExists()
        onNodeWithTag("row-a1").assertExists()
        onNodeWithTag("row-a6").assertExists()
        onNodeWithTag("tile-All").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("tile-All").assertIsNotSelected()
        onNodeWithTag("section-B").assertDoesNotExist()
        OpenLetter.letter = null
    }

    @Test
    fun noSectionsOnTheDecoyPill() = uiTest(longList(), height = 1600) { fake ->
        onNodeWithTag("section-B").assertExists()
        fake.setPill(Pill.DECOY)
        mainClock.advanceTimeBy(300)
        onNodeWithTag("section-N").assertDoesNotExist()
        onNodeWithTag("row-a4").assertExists()
    }

    @Test
    fun siteRowOpensItsLogins() = uiTest(longList(), height = 1600) { fake ->
        onNodeWithTag("site-mail.example").performClick()
        mainClock.advanceTimeBy(600)
        assertTrue("openSitePage:mail.example" in fake.calls, fake.calls.toString())
        onNodeWithText("work@example.com").assertExists()
        onNodeWithTag("login-a2").assertExists()
        onNodeWithTag("login-a7").performClick()
        assertTrue("openDetail:a7" in fake.calls, fake.calls.toString())
    }

    @Test
    fun aFilesDetailShowsAPreviewAndAClickOpensIt() = uiTest(Fixtures.unlocked(), height = 1200) { fake ->
        val pdf = org.apache.pdfbox.pdmodel.PDDocument().use { d ->
            d.addPage(org.apache.pdfbox.pdmodel.PDPage())
            java.io.ByteArrayOutputStream().also { d.save(it) }.toByteArray()
        }
        fake.fileBytes = mapOf("f1" to pdf)
        fake.state = Fixtures.unlocked(screen = Screen.Detail("f1"))
        val end = System.currentTimeMillis() + 10_000
        while (onAllNodesWithTag("filePeek").fetchSemanticsNodes().isEmpty()) {
            check(System.currentTimeMillis() < end) { "no preview" }
            mainClock.advanceTimeBy(100)
            Thread.sleep(20)
        }
        onNodeWithText("Click to open", useUnmergedTree = true).assertExists()
        onNodeWithTag("filePeek").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("openFile" in fake.calls, "${fake.calls}")
        // Not on this computer (f2): no preview.
        fake.state = Fixtures.unlocked(screen = Screen.Detail("f2"))
        mainClock.advanceTimeBy(600)
        onAllNodesWithTag("filePeek").assertCountEquals(0)
    }

    @Test
    fun filesSideOpensAFolderAndGoesBack() = uiTest(Fixtures.unlocked()) { fake ->
        // Files are not on the Passwords side.
        onNodeWithTag("row-f1").assertDoesNotExist()
        // One top row: the switch is at its right end, found by what it says.
        onNodeWithContentDescription("Passwords").assertIsSelected()
        onNodeWithContentDescription("Files").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("setFilesMode:true" in fake.calls, fake.calls.toString())
        onNodeWithContentDescription("Files").assertIsSelected()
        onNodeWithText("Files").assertExists() // where it is: the top
        // The top: the folder, then the file right in it; the lease is inside "Home".
        onNodeWithTag("folder-Home").assertExists()
        onNodeWithText("1 item").assertExists()
        onNodeWithTag("row-f1").assertExists()
        onNodeWithTag("row-f2").assertDoesNotExist()
        onNodeWithTag("folder-Home").performClick()
        mainClock.advanceTimeBy(300)
        assertEquals("Home", fake.state.fileFolder)
        // The top row now says where it is: "‹" back and the folder's name.
        onNodeWithText("Home").assertExists()
        onNodeWithText("Files").assertDoesNotExist()
        onNodeWithTag("row-f2").assertExists()
        onNodeWithTag("row-f1").assertDoesNotExist()
        onNodeWithContentDescription("Back to Files").performClick()
        mainClock.advanceTimeBy(300)
        assertEquals("", fake.state.fileFolder)
        onNodeWithTag("row-f1").assertExists()
        // The + offers this side's own, the likeliest first; no Login.
        onNodeWithTag("add").performClick()
        mainClock.advanceTimeBy(300)
        val names = listOf("New Note", "File", "Take Photo", "New Folder")
        assertEquals(names, names.sortedBy { onNodeWithText(it).fetchSemanticsNode().positionInRoot.y })
        onNodeWithTag("add-file").assertExists()
        onNodeWithTag("takePhoto").assertExists()
        onNodeWithText("Login").assertDoesNotExist()
    }

    /** Get found 12 logins of one made-up site, each with its own made-up account. */
    private fun manyFound() = com.vulti.desktop.core.Found("shop.example", (1..12).map {
        uniffi.vulti_ffi.FoundLogin("shop$it.example", "account$it@example.com", "fake-password-$it", null, null, "")
    })

    @Test
    fun getResultsScrollUnderTheField() = uiTest(Fixtures.locked.copy(screen = Screen.Home(found = manyFound())), height = 700) { _ ->
        mainClock.advanceTimeBy(300)
        // The last row is below the window until the list scrolls; the field stays.
        onNodeWithText("account12@example.com").assertIsNotDisplayed()
        // Scrolling waits for idle: let the clock run while it does.
        mainClock.autoAdvance = true
        onNodeWithTag("found").performScrollToNode(hasText("account12@example.com"))
        mainClock.advanceTimeBy(300)
        onNodeWithText("account12@example.com").assertIsDisplayed()
        onNodeWithTag("get").assertIsDisplayed()
    }

    /** Several found: usernames only; a click opens that login's card, and back returns to the list. */
    @Test
    fun severalFoundListUsernamesThenOne() = uiTest(Fixtures.locked.copy(screen = Screen.Home(found = manyFound()))) { _ ->
        mainClock.autoAdvance = true
        onNodeWithText("Password").assertDoesNotExist()
        onNodeWithText("account3@example.com").performClick()
        onNodeWithText("Password").assertExists()
        onNodeWithText("account4@example.com").assertDoesNotExist()
        onNodeWithText("12 logins").performClick()
        onNodeWithText("Password").assertDoesNotExist()
        onNodeWithText("account4@example.com").assertExists()
    }

    /** A login shared with this computer that has a 2FA code: the card and the list say a code is needed, never a code. */
    @Test
    fun aSharedLoginSaysTheOwnerHasTheCode() {
        fun shared(user: String) = uniffi.vulti_ffi.FoundLogin("bank.example", user, "fake-password", null, null, "",
            shared = true, ownerCode = true)
        uiTest(Fixtures.locked.copy(screen = Screen.Home(found = com.vulti.desktop.core.Found("bank.example",
            listOf(shared("me@example.com")))))) { _ ->
            mainClock.autoAdvance = true
            onNodeWithText("Needed. Only the owner has it").assertExists()
        }
    }

    @Test
    fun aSharedLoginInAListSaysTheOwnerHasTheCode() = uiTest(Fixtures.locked.copy(screen = Screen.Home(
        found = com.vulti.desktop.core.Found("bank.example", listOf("a@example.com", "b@example.com").map {
            uniffi.vulti_ffi.FoundLogin("bank.example", it, "fake-password", null, null, "", shared = true, ownerCode = true)
        })))) { _ ->
        mainClock.autoAdvance = true
        onAllNodesWithText("Needs a 2FA code from the owner").assertCountEquals(2)
    }

    /** Locked: the Inbox tray counts what waits (saved here, changed there); no line on the home screen. */
    @Test
    fun theLockedHomeCountsWhatWaitsOnTheInboxTray() {
        uiTest(Fixtures.locked.copy(unsynced = 1, news = 2)) {
            onNodeWithContentDescription("Inbox, 3 waiting").assertExists()
            onNodeWithText("2 changes from your other devices").assertDoesNotExist()
            onNodeWithText("1 unsynced change").assertDoesNotExist()
        }
        // Only logins used there: nothing waits.
        uiTest(Fixtures.locked.copy(news = -1)) {
            onNodeWithContentDescription("Inbox").assertExists()
        }
    }

    /** The version and build at the foot of the locked home, gone while Get is in use. */
    @Test
    fun theLockedHomeShowsTheVersion() = uiTest(Fixtures.locked) {
        assertEquals("26.5 (5)", versionLabel("26.5"))
        assertEquals("26.5 (5)", versionLabel("26.5+dev"))
        assertTrue(appVersion.isNotEmpty())
        onNodeWithText(appVersion).assertExists()
        onNodeWithTag("get").performTextInput("bank")
        mainClock.advanceTimeBy(300)
        onNodeWithText(appVersion).assertDoesNotExist()
    }

    /** The Inbox: what changed on the other devices, what was used there, and the unlock. */
    @Test
    fun theChangesFromTheOtherDevicesAreListed() {
        val at = System.currentTimeMillis() - 60_000
        val news = com.vulti.engine.NewsList(
            listOf(com.vulti.engine.UnsyncedChange("bank.example", "ann", "add", at, false),
                com.vulti.engine.UnsyncedChange("shop.example", "ann", "edit", at, false)),
            listOf(com.vulti.engine.UnsyncedChange("mail.example", "ann", "used", at, false, by = "Kitchen Mac")), 3)
        uiTest(Fixtures.locked.copy(news = 5, screen = Screen.Inbox(news, com.vulti.engine.UnsyncedList(emptyList(), 0), locked = true))) {
            onNodeWithText("Recent Activity").assertExists()
            onNodeWithText("Pending Items").assertExists()
            onNodeWithText("Used on Kitchen Mac").assertExists()
            onNodeWithText("bank.example").assertExists()
            onNodeWithText("Added").assertExists()
            onNodeWithText("Edited").assertExists()
            onNodeWithText("mail.example").assertExists()
            onNodeWithText("and 3 more").assertExists()
            onNodeWithText("Unlock").assertExists()
        }
    }

    /** A 2FA code shown on the other device shows in this Get too, with its seconds, until it runs out. */
    @Test
    fun aCodeShownOnTheOtherDeviceShowsInTheGetToo() {
        val piece = uniffi.vulti_ffi.Totp("GEZDG", "", "", 6u, 30u, uniffi.vulti_ffi.TotpAlgorithm.SHA1, 1u, false, fixed = false)
        val login = uniffi.vulti_ffi.FoundLogin("otp.example", "jo", "pw", piece, null, "")
        uiTest(Fixtures.locked.copy(screen = Screen.Home(found = com.vulti.desktop.core.Found("otp.example", listOf(login))))) { fake ->
            mainClock.autoAdvance = true
            onNodeWithText("On your other device: open Vulti there").assertExists()
            fake.there = com.vulti.engine.ShownThere("123456", 21, 30)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("123 456").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("21").assertExists()
            onNodeWithText("from your other device").assertExists()
            fake.there = null
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("On your other device: open Vulti there").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    /** Get finds a card: holder, number (masked) and expiry, and its CVV once Show CVV is pressed on the other device. */
    @Test
    fun aCardInGetShowsItsDetailsAndTheCvvIsOnTheOtherDevice() {
        val piece = uniffi.vulti_ffi.Totp("GEZDG", "", "", 6u, 30u, uniffi.vulti_ffi.TotpAlgorithm.SHA1, 1u, false, fixed = true)
        val card = uniffi.vulti_ffi.FoundLogin("Visa Gold", "JO SMITH", "", piece, null, "",
            card = uniffi.vulti_ffi.FoundCard("JO SMITH", "4111 1111 1111 1111", "04/29"))
        uiTest(Fixtures.locked.copy(screen = Screen.Home(found = com.vulti.desktop.core.Found("visa gold", listOf(card))))) { fake ->
            mainClock.autoAdvance = true
            onNodeWithText("Visa Gold").assertExists()
            onNodeWithText("JO SMITH").assertExists()
            onNodeWithText("04/29").assertExists()
            onNodeWithText("4111 1111 1111 1111").assertDoesNotExist()
            onNodeWithText("CVV").assertExists()
            onNodeWithText("On your other device: open Vulti there").assertExists()
            fake.there = com.vulti.engine.ShownThere("123", null, 30)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("123").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("from your other device").assertExists()
            onNodeWithText("On your other device: open Vulti there").assertDoesNotExist()
            // A new Get of it starts without it.
            fake.there = null
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("123").fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test
    fun gridHidesWhileAResultShows() = uiTest(Fixtures.locked) { fake ->
        onNodeWithTag("lattice", useUnmergedTree = true).assertExists()
        fake.state = fake.state.copy(screen = Screen.Home(found = Fixtures.found))
        mainClock.advanceTimeBy(400)
        onNodeWithTag("lattice", useUnmergedTree = true).assertDoesNotExist()
        // The result goes: the grid comes back.
        fake.state = fake.state.copy(screen = Screen.Home())
        mainClock.advanceTimeBy(400)
        onNodeWithTag("lattice", useUnmergedTree = true).assertExists()
    }

    /** Drags the node tagged [from] onto the middle of the node tagged [to], in a few steps. */
    private fun androidx.compose.ui.test.DesktopComposeUiTest.dragOnto(from: String, to: String) {
        val a = onNodeWithTag(from, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center
        val b = onNodeWithTag(to, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center
        onNodeWithTag(from, useUnmergedTree = true).performTouchInput {
            down(center)
            for (k in 1..5) moveTo(center + (b - a) * (k / 5f))
            up()
        }
    }

    @Test
    fun dragAFileOntoAFolder() = uiTest(Fixtures.unlocked().copy(filesMode = true)) { fake ->
        // Gestures wait for idle: let the clock run.
        mainClock.autoAdvance = true
        // A click still opens the file.
        onNodeWithTag("row-f1").performClick()
        assertTrue("openDetail:f1" in fake.calls, fake.calls.toString())
        // Dragged onto the folder: it moves in, as Move to would.
        dragOnto("row-f1", "folder-Home")
        assertTrue("moveFile:f1:Home" in fake.calls, fake.calls.toString())
        assertTrue(fake.calls.count { it == "openDetail:f1" } == 1, fake.calls.toString())
        // Inside the folder, onto "‹": up one level.
        fake.openFolder("Home")
        dragOnto("row-f2", "folder-back")
        assertTrue("moveFile:f2:" in fake.calls, fake.calls.toString())
        // Let go anywhere else: nothing moves.
        val before = fake.calls.count { it.startsWith("moveFile") }
        onNodeWithTag("row-f2", useUnmergedTree = true).performTouchInput { down(center); moveBy(androidx.compose.ui.geometry.Offset(0f, 200f)); up() }
        assertEquals(before, fake.calls.count { it.startsWith("moveFile") }, fake.calls.toString())
    }
}
