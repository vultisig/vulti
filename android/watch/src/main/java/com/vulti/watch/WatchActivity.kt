// The watch's one screen, and the question over it (docs/APP-UI.md
// "Co-signers"). The counterpart of apple/Watch/WatchHome.swift.
package com.vulti.watch

import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vulti.engine.shownDevice
import com.vulti.engine.tr

private val Gold = Color(0xFFE9C088)
private val OnGold = Color(0xFF563B0F)
private val Ink = Color(0xFFF3E3D1)
private val Soft = Color(0xFFB7A998)
private val Raised = Color(0xFF2D2419)
private val Bad = Color(0xFFF97758)

class WatchActivity : ComponentActivity() {
    private lateinit var model: WatchModel
    private val nearby = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { model.setFront(true) }

    override fun onCreate(state: Bundle?) {
        // Before any text is read: the languages from Settings, best first.
        com.vulti.engine.Words.preferred = { android.os.LocaleList.getDefault().let { l -> List(l.size()) { l[it] } } }
        super.onCreate(state)
        model = WatchModel.get(this)
        model.feel = { f ->
            window.decorView.performHapticFeedback(when (f) {
                WatchModel.Feel.ASK -> HapticFeedbackConstants.LONG_PRESS
                WatchModel.Feel.YES -> HapticFeedbackConstants.CONFIRM
                WatchModel.Feel.NO -> HapticFeedbackConstants.REJECT
            })
        }
        setContent {
            // With the phone there, or being answered, it stays in front: that is what lets it help.
            val stay = model.connected || model.joining != null
            LaunchedEffect(stay) {
                if (stay) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            WatchScreen(model) { nearby.launch(WatchModel.NEARBY) }
        }
        if (state == null && WatchModel.NEARBY.any { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED })
            nearby.launch(WatchModel.NEARBY)
    }

    override fun onStart() { super.onStart(); model.setFront(true) }
    override fun onStop() { super.onStop(); model.setFront(false) }
}

/**
 * One sign and one line, in the middle of every size and shape. Nothing
 * scrolls, so nothing is ever half off the screen.
 */
@Composable
private fun WatchScreen(model: WatchModel, allow: () -> Unit) {
    var stopping by remember { mutableStateOf(false) }
    MaterialTheme(colorScheme = darkColorScheme(primary = Gold, onPrimary = OnGold, background = Color.Black, onBackground = Ink, error = Bad)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            when (val j = model.joining) {
                is WatchModel.Joining.Ask -> Question(tr("Help {0} unlock?", shownDevice(j.phone)), R.drawable.ic_yes, tr("Be a co-signer"), Gold, OnGold,
                    no = { model.answer(null) }) { model.answer(model.ownName) }
                WatchModel.Joining.Adding -> Middle { CircularProgressIndicator(Modifier.size(40.dp), color = Gold) }
                is WatchModel.Joining.Done -> Middle { Mark(R.drawable.ic_check, Gold); Line(tr("Added")) }
                is WatchModel.Joining.Failed -> Box(Modifier.fillMaxSize().clickable { model.joining = null }) {
                    Middle { Mark(R.drawable.ic_cross, Bad); Line(j.why) }
                }
                null -> if (stopping && model.helps.isNotEmpty())
                    Question(model.phone?.let { tr("Stop helping {0}?", it) } ?: tr("Stop helping your phone?"), R.drawable.ic_stop, tr("Stop"), Bad, Color.Black,
                        no = { stopping = false }) { stopping = false; model.helps.forEach(model::stop) }
                else Home(model, allow) { stopping = true }
            }
        }
    }
}

@Composable
private fun BoxScope.Home(model: WatchModel, allow: () -> Unit, stop: () -> Unit) {
    Middle {
        if (model.ready) Mark(R.drawable.ic_check, Gold)
        else Mark(R.drawable.ic_launcher_monochrome, if (model.helps.isEmpty()) Gold else Soft)
        Line(model.status)
        // The version and build, as on the other apps' home screens: the build without the billion Play needs (build.gradle.kts).
        val version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE % 1_000_000_000})"
        Text(version, Modifier.semantics { contentDescription = tr("Version {0}", version) }, color = Soft, fontSize = 10.sp, lineHeight = 12.sp)
        if (!model.allowed) Round(R.drawable.ic_yes, tr("Allow"), Gold, OnGold, onClick = allow)
    }
    if (model.helps.isNotEmpty() && model.allowed) IconButton(stop, Modifier.align(Alignment.BottomCenter).size(48.dp)) {
        Icon(painterResource(R.drawable.ic_more), tr("Stop being a co-signer"), Modifier.size(24.dp), tint = Soft)
    }
}

@Composable
private fun BoxScope.Question(line: String, sign: Int, yes: String, back: Color, front: Color, no: () -> Unit, act: () -> Unit) {
    BackHandler(onBack = no)
    Middle {
        Line(line)
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Round(R.drawable.ic_no, tr("Cancel"), Raised, Ink, onClick = no)
            Round(sign, yes, back, front, onClick = act)
        }
    }
}

/** Clear of a round screen's rim. */
@Composable
private fun BoxScope.Middle(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = 26.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally, content = content)

/** The page's sign; the line under it says what it means. */
@Composable
private fun Mark(sign: Int, color: Color) = Box(Modifier.size(44.dp), Alignment.Center) {
    // The launcher's shield is drawn with the wide margin launchers ask for.
    Icon(painterResource(sign), null, Modifier.requiredSize(if (sign == R.drawable.ic_launcher_monochrome) 108.dp else 44.dp), tint = color)
}

@Composable
private fun Line(line: String) = Text(line, color = Ink, fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold,
    textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis, style = LocalTextStyle.current.copy(lineBreak = LineBreak.Heading))

@Composable
private fun Round(sign: Int, label: String, back: Color, front: Color, onClick: () -> Unit) =
    FilledIconButton(onClick, Modifier.size(56.dp), colors = IconButtonDefaults.filledIconButtonColors(containerColor = back, contentColor = front)) {
        Icon(painterResource(sign), label, Modifier.size(26.dp))
    }
