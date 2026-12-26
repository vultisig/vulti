// A bot's ask for logins on a locked computer, before the user check
// (docs/APP-UI.md "A bot asking for logins"; SPEC.md 6.33).
package com.vulti.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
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
fun LockedLoginAskOverlay(s: LockedLoginAskState, a: DesktopActions) = Overlay({}, width = 400.dp) {
    Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp).testTag("lockedAsk"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(LoginAskWords.lockedTitle, style = MaterialTheme.typography.titleLarge)
        Text(if (s.needsUnlock) LoginAskWords.needsUnlock else LoginAskWords.lockedLine, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
        Small(tr("Not now"), { a.closeLoginAsk() }, Modifier.testTag("askNotNow"), enabled = !s.checking)
        if (s.needsUnlock) Small(tr("Unlock"), { a.closeLoginAsk(); a.startUnlock() }, Modifier.testTag("askUnlock"))
        else Small(tr("Review"), { a.reviewLoginAsk() }, Modifier.testTag("askReview"), enabled = !s.checking)
    }
}
