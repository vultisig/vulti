// The daily unsynced reminder as an AWT tray icon's message: Platform's
// default (macOS in development) and Windows' choice. On Windows 10 and 11
// TrayIcon.displayMessage is shown as a system toast and kept in the
// notification centre; the icon stays in the tray while the reminder stands
// (until the inbox is empty or the app quits), and a click on it or on the
// message opens Vulti. Nothing here runs where AWT has no system tray
// (headless, some Linux desktops): there the reminder is not shown.
package com.vulti.desktop.platform.common

import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage

object TrayReminder {
    private var icon: TrayIcon? = null

    /** True if this system can show it at all. */
    fun available(): Boolean = try { !GraphicsEnvironment.isHeadless() && SystemTray.isSupported() } catch (_: Throwable) { false }

    @Synchronized
    fun show(title: String, text: String, onOpen: () -> Unit) {
        if (!available()) return
        try {
            val tray = SystemTray.getSystemTray()
            val t = icon ?: TrayIcon(image(), "Vulti").also { t ->
                t.isImageAutoSize = true
                tray.add(t)
                icon = t
            }
            t.actionListeners.forEach { t.removeActionListener(it) }
            t.addActionListener { try { onOpen() } catch (_: Exception) {} }
            t.displayMessage(title, text, TrayIcon.MessageType.INFO)
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun clear() {
        val t = icon ?: return
        icon = null
        try { SystemTray.getSystemTray().remove(t) } catch (_: Throwable) {}
    }

    private fun image(): java.awt.Image = try {
        Thread.currentThread().contextClassLoader.getResourceAsStream("icon/vulti.png")?.use { javax.imageio.ImageIO.read(it) }
    } catch (_: Exception) {
        null
    } ?: BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
}
