// The desktop app's entry point: one instance per account (a second launch
// hands over its arguments and brings this window forward), the platform for
// this system, and the model. The window here is a stand-in: the Compose
// screens draw DesktopModel.state and call its DesktopActions.
package com.vulti.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.vulti.desktop.core.DesktopModel
import com.vulti.desktop.core.SingleInstance
import com.vulti.desktop.platform.Platform
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val platform = Platform.current()
    val single = SingleInstance(platform.dataDir)
    // Another Vulti is running: it has our arguments now.
    if (!single.acquire(args.toList())) exitProcess(0)

    val model = DesktopModel(platform)
    single.onRaise = { model.raise(it) }
    model.start()
    args.firstOrNull { it.lowercase().startsWith("otpauth://") }?.let(model::receiveOtpauth)
    Runtime.getRuntime().addShutdownHook(Thread { model.close(); single.close() })

    application {
        val state by model.state.collectAsState()
        val windowState = rememberWindowState()
        Window(
            onCloseRequest = { model.close(); single.close(); exitApplication() },
            title = "Vulti",
            state = windowState,
        ) {
            LaunchedEffect(Unit) { platform.userCheck.attachWindow(window) }
            LaunchedEffect(state.raise) {
                if (state.raise > 0) {
                    windowState.isMinimized = false
                    window.toFront()
                    window.requestFocus()
                }
            }
            MaterialTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Vulti · ${state.screen::class.simpleName}")
                }
            }
        }
    }
}
