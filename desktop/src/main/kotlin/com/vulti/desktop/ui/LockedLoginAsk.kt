// A bot's ask for logins on a locked computer, before the user check
// (docs/APP-UI.md "A bot asking for logins"; SPEC.md 6.33).
package com.vulti.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.testTag
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.LockedLoginAskState
import com.vulti.engine.LoginAskWords
import com.vulti.engine.tr

/**
 * That a bot asks, and nothing of who or what: anyone at the computer sees
 * this. Review is one user check, and opens the ask itself. Nothing it asks
 * for in quick access: Unlock in its place.
 */
@Composable
fun LockedLoginAskOverlay(s: LockedLoginAskState, a: DesktopActions) =
    RequestOverlay({}, LoginAskWords.lockedTitle, notes = listOf(if (s.needsUnlock) LoginAskWords.needsUnlock else LoginAskWords.lockedLine),
        home = s.ask.home, tag = "lockedAsk") {
        if (s.needsUnlock) Primary(tr("Unlock"), { a.closeLoginAsk(); a.startUnlock() }, RequestButton.testTag("askUnlock"))
        else Primary(tr("Review"), { a.reviewLoginAsk() }, RequestButton.testTag("askReview"), enabled = !s.checking)
        Secondary(tr("Not now"), { a.closeLoginAsk() }, RequestButton.testTag("askNotNow"), enabled = !s.checking)
    }
