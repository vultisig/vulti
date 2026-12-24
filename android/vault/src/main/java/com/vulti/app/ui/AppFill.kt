// Fill in apps: the question before a login goes to an app its site has not
// vouched for (engine/AppLinks.kt), over the app's own screen.
package com.vulti.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.vulti.engine.AppCaller
import com.vulti.engine.AppLinks
import com.vulti.engine.tr

/** [answer] null: still asking [site]. LISTED never shows: it fills. */
@Composable
fun AppCheckDialog(app: AppCaller, site: String, answer: AppLinks.Answer?, onFill: () -> Unit, onDone: () -> Unit) {
    VultiTheme {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text(if (answer == null) tr("Checking {0}", app.label) else if (answer == AppLinks.Answer.OTHER_SIGNER) tr("This may be a fake app") else tr("Fill in {0}?", app.label)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (answer) {
                        null, AppLinks.Answer.LISTED -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(tr("Asking {0} if this is its app…", site))
                        }
                        AppLinks.Answer.OTHER_SIGNER ->
                            Text(tr("{0} has an app with this name, but this copy was signed by someone else. It could be made to steal your password.", site))
                        AppLinks.Answer.NOT_LISTED ->
                            Text(tr("{0} doesn't say this is its app. Many real apps are missing from their site's list. Fill only if you trust where you got the app.", site))
                        AppLinks.Answer.UNREACHABLE ->
                            Text(tr("{0} couldn't be reached to check that this is its app. Fill only if you trust where you got the app.", site))
                    }
                    Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { if (answer != null) TextButton(onClick = onFill) { Text(tr("Fill anyway")) } },
            dismissButton = { TextButton(onClick = onDone) { Text(tr("Cancel")) } },
        )
    }
}
