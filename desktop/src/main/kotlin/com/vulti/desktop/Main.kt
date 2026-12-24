// The desktop app's entry point: one instance per account (a second launch
// hands over its arguments and brings this window forward), the platform for
// this system, the model, and the window: the Compose screens (ui/) draw
// DesktopModel.state and call its DesktopActions.
//
// The window: a menu bar (File, Vault, Help) and the shortcuts Ctrl+F
// (search), Ctrl+N (new login), Ctrl+L (lock), Ctrl+, (settings), Escape
// (back); light or dark as the system is set; kept out of screen capture
// while it shows something secret (Windows); the system's user check owns
// it (UserCheck.attachWindow). Coming to the front looks at the shared
// folder again (cameToFront). Closing it quits, and quitting locks.
//
// `Vulti --remind` (the Linux systemd user timer, at 10:00): the daily
// unsynced reminder only, no window. A running app is told and looks itself;
// otherwise the check runs here once, and if it shows the notification this
// process waits for it to be clicked (then starts Vulti) or closed, at most
// an hour.
package com.vulti.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.input.key.KeyShortcut
import com.vulti.desktop.core.DesktopModel
import com.vulti.desktop.core.Help
import com.vulti.desktop.core.Reminder
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.SingleInstance
import com.vulti.desktop.platform.Platform
import com.vulti.desktop.ui.CaptureGuard
import com.vulti.engine.tr
import com.vulti.desktop.ui.DesktopEnv
import com.vulti.desktop.ui.SystemTheme
import com.vulti.desktop.ui.UiBus
import com.vulti.desktop.ui.VultiApp
import com.vulti.desktop.ui.appIcon
import com.vulti.desktop.ui.pickFileToAdd
import com.vulti.desktop.ui.pickPasswordsToImport
import com.vulti.desktop.ui.search
import com.vulti.desktop.ui.shortcut
import com.vulti.desktop.ui.title
import com.vulti.engine.HelpPages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val platform = Platform.current()
    if (DesktopModel.REMIND_ARG in args) { remindOnce(platform); exitProcess(0) }
    val single = SingleInstance(platform.dataDir)
    // Another Vulti is running: it has our arguments now.
    if (!single.acquire(args.toList())) exitProcess(0)

    val model = DesktopModel(platform)
    single.onRaise = { model.raise(it) }
    model.start()
    args.firstOrNull { it.lowercase().startsWith("otpauth://") }?.let(model::receiveOtpauth)
    Runtime.getRuntime().addShutdownHook(Thread { model.close(); single.close() })
    val icon = appIcon()

    application {
        val state by model.state.collectAsState()
        val windowState = rememberWindowState(size = DpSize(560.dp, 720.dp))
        val bus = remember { UiBus() }
        var dark by remember { mutableStateOf(SystemTheme.isDark()) }
        // The system's setting, read again now and then: it can change while Vulti is open.
        LaunchedEffect(Unit) {
            while (true) {
                delay(5_000)
                dark = withContext(Dispatchers.IO) { SystemTheme.isDark() }
            }
        }
        val quit = { model.close(); single.close(); exitApplication() }
        Window(
            onCloseRequest = quit,
            title = "Vulti",
            icon = icon,
            state = windowState,
            onPreviewKeyEvent = { model.touch(); false },
            onKeyEvent = { shortcut(it, model.state.value, model) },
        ) {
            val env = remember { DesktopEnv({ window }, model.cameraFrames) }
            LaunchedEffect(Unit) {
                window.minimumSize = Dimension(460, 560)
                platform.userCheck.attachWindow(window)
                window.addWindowFocusListener(object : WindowAdapter() {
                    override fun windowGainedFocus(e: WindowEvent?) = model.cameToFront()
                })
            }
            // A second launch or a browser's Save: to the front, even from another app.
            LaunchedEffect(state.raise) {
                if (state.raise > 0) {
                    windowState.isMinimized = false
                    window.isAlwaysOnTop = true
                    window.toFront()
                    window.requestFocus()
                    window.isAlwaysOnTop = false
                }
            }
            val secret = CaptureGuard.secret(state)
            LaunchedEffect(secret) { CaptureGuard.apply(window, secret) }

            val unlocked = state.unlocked
            val locked = !unlocked
            MenuBar {
                Menu(tr("File"), mnemonic = 'F') {
                    Item(tr("New login"), enabled = unlocked, shortcut = KeyShortcut(Key.N, ctrl = true), onClick = { model.openEdit(null) })
                    Item(tr("Add file…"), enabled = unlocked, onClick = { pickFileToAdd(env, model) })
                    Item(tr("Import passwords…"), enabled = unlocked, onClick = { pickPasswordsToImport(env, model) })
                    Separator()
                    Item(tr("Quit"), onClick = quit)
                }
                Menu(tr("Vault"), mnemonic = 'V') {
                    Item(tr("Unlock"), enabled = locked && state.screen is Screen.Home, onClick = { model.startUnlock() })
                    Item(tr("Scan"), enabled = locked && state.screen is Screen.Home, onClick = { model.startScan() })
                    Item(tr("Lock"), enabled = unlocked, shortcut = KeyShortcut(Key.L, ctrl = true), onClick = { model.lock() })
                    Separator()
                    Item(tr("Search"), enabled = unlocked, shortcut = KeyShortcut(Key.F, ctrl = true), onClick = { search(model.state.value, model, bus) })
                    Item(tr("Settings"), enabled = unlocked, shortcut = KeyShortcut(Key.Comma, ctrl = true), onClick = { model.openSettings() })
                }
                Menu(tr("Help"), mnemonic = 'H') {
                    Help.entries.forEach { h -> Item(h.title, onClick = { model.showHelp(h) }) }
                    // The site's pages (Settings, About), locked too; not over a flow or a form.
                    Separator()
                    val docsOk = docsFrom(state.screen)
                    Item(tr("Docs"), enabled = docsOk, onClick = { model.openDocs(HelpPages.Kind.DOCS) })
                    Item(tr("Privacy"), enabled = docsOk, onClick = { model.openDocs(HelpPages.Kind.PRIVACY) })
                    Item(tr("Terms"), enabled = docsOk, onClick = { model.openDocs(HelpPages.Kind.TERMS) })
                }
            }
            VultiApp(state, model, env, bus, dark)
        }
    }
}

/** Screens the Help menu's Docs, Privacy and Terms open over: back returns to them as they were. */
private fun docsFrom(s: Screen) = s is Screen.Home || s is Screen.Docs || s == Screen.VaultList || s == Screen.Settings ||
    s is Screen.Detail || s is Screen.Site || s == Screen.Pending || s == Screen.Health || s == Screen.Activity || s == Screen.Backup

/** `Vulti --remind`: see the header. */
private fun remindOnce(platform: Platform) {
    if (SingleInstance(platform.dataDir).tell(listOf(DesktopModel.REMIND_ARG))) return
    val done = java.util.concurrent.CountDownLatch(1)
    val shown = try {
        Reminder.once(platform.dataDir, System.currentTimeMillis()) { text ->
            platform.showReminder(text,
                onOpen = {
                    // This process holds no lock: the app starts as a first launch.
                    ProcessHandle.current().info().command().ifPresent { try { ProcessBuilder(it).start() } catch (_: Exception) {} }
                    platform.clearReminder()
                    done.countDown()
                },
                onClosed = { done.countDown() })
        }
    } catch (e: Exception) {
        false
    }
    if (shown) done.await(1, java.util.concurrent.TimeUnit.HOURS)
}
