// A bot's ask for logins on a locked phone, before the user check
// (docs/APP-UI.md "A bot asking for logins"; SPEC.md 6.33).
package com.vulti.app.ui

import androidx.compose.runtime.Composable
import com.vulti.app.Screen
import com.vulti.engine.LoginAskWords
import com.vulti.engine.tr

/**
 * That a bot asks, and nothing of who or what: anyone holding the phone sees
 * this. Review is one user check, and opens the ask itself. Nothing it asks
 * for in quick access: Unlock in its place.
 */
@Composable
internal fun LockedLoginAskScreen(s: Screen.LockedLoginAsk, a: Actions) =
    RequestPage(LoginAskWords.lockedTitle, notes = listOf(if (s.needsUnlock) LoginAskWords.needsUnlock else LoginAskWords.lockedLine), home = s.ask.home) {
        if (s.needsUnlock) Primary(tr("Unlock"), { a.closeLoginAsk(); a.startUnlock() })
        else Primary(tr("Review"), { a.reviewLoginAsk() }, enabled = !s.checking)
        Secondary(tr("Not now"), { a.closeLoginAsk() }, enabled = !s.checking)
    }
