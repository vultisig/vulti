// A bot's ask for logins on a locked phone, before the user check
// (docs/APP-UI.md "A bot asking for logins"; SPEC.md 6.33).
package com.vulti.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.app.Screen
import com.vulti.engine.LoginAskWords
import com.vulti.engine.tr

/**
 * That a bot asks, and nothing of who or what: anyone holding the phone sees
 * this. Review is one user check, and opens the ask itself. Nothing it asks
 * for in quick access: Unlock in its place.
 */
@Composable
internal fun LockedLoginAskScreen(s: Screen.LockedLoginAsk, a: Actions) {
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(LoginAskWords.lockedTitle, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                Text(if (s.needsUnlock) LoginAskWords.needsUnlock else LoginAskWords.lockedLine, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (s.needsUnlock) Primary(tr("Unlock"), { a.closeLoginAsk(); a.startUnlock() })
                else Primary(tr("Review"), { a.reviewLoginAsk() }, enabled = !s.checking)
                Secondary(tr("Not now"), { a.closeLoginAsk() }, enabled = !s.checking)
            }
        }
    }
}
