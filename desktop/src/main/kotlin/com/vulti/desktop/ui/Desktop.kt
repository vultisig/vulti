// What the window needs from Windows and Linux that the Platform seam does
// not carry: the file dialogs, the system's light or dark setting, keeping
// secret screens out of screen capture, and the app's icon. Each reads
// os.name and does nothing it cannot do on this system.
package com.vulti.desktop.ui

import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import com.vulti.engine.tr

private val os = System.getProperty("os.name").orEmpty().lowercase()
private val isWindows = os.startsWith("windows")
private val isLinux = os.startsWith("linux")
private val isMac = os.startsWith("mac") || os.startsWith("darwin")
private val log = Logger.getLogger("vulti")

/** The system's own open and "save as" dialogs (AWT's FileDialog: the native one on Windows, GTK's on Linux). */
class DesktopEnv(private val owner: () -> Frame?, override val cameraFrames: kotlinx.coroutines.flow.StateFlow<java.awt.image.BufferedImage?>) : UiEnv {
    override fun openFile(title: String, csv: Boolean, picture: Boolean): Path? {
        val d = FileDialog(owner(), title, FileDialog.LOAD)
        when {
            csv -> { d.setFilenameFilter { _, n -> n.lowercase().endsWith(".csv") }; if (isWindows) d.file = "*.csv" }
            picture -> {
                val ext = listOf(".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp")
                d.setFilenameFilter { _, n -> ext.any { n.lowercase().endsWith(it) } }
                if (isWindows) d.file = "*.png;*.jpg;*.jpeg;*.gif;*.bmp;*.webp"
            }
        }
        d.isMultipleMode = false
        d.isVisible = true
        val name = d.file ?: return null
        val dir = d.directory ?: return null
        return Path.of(dir, name)
    }

    override fun saveFile(title: String, name: String): Path? {
        val d = FileDialog(owner(), title, FileDialog.SAVE)
        d.file = name
        d.isVisible = true
        val chosen = d.file ?: return null
        val dir = d.directory ?: return null
        return Path.of(dir, chosen)
    }

    /** A folder. AWT's FileDialog chooses files only on Windows and Linux, so Swing's chooser there. */
    override fun chooseFolder(title: String): Path? {
        if (isMac) {
            // macOS (development): the system's own panel, told to take folders.
            System.setProperty("apple.awt.fileDialogForDirectories", "true")
            try {
                val d = FileDialog(owner(), title, FileDialog.LOAD)
                d.isVisible = true
                val name = d.file ?: return null
                val dir = d.directory ?: return null
                return Path.of(dir, name)
            } finally { System.setProperty("apple.awt.fileDialogForDirectories", "false") }
        }
        val c = javax.swing.JFileChooser()
        c.dialogTitle = title
        c.fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
        c.isMultiSelectionEnabled = false
        return if (c.showDialog(owner(), tr("Choose")) == javax.swing.JFileChooser.APPROVE_OPTION) c.selectedFile?.toPath() else null
    }
}

/**
 * The system's light or dark setting. Windows: the registry's
 * AppsUseLightTheme (0: dark). Linux: GNOME's color-scheme
 * ("prefer-dark"), else a GTK theme named "-dark". macOS (development):
 * AppleInterfaceStyle. VULTI_THEME=light|dark overrides it. Light when
 * nothing says.
 */
object SystemTheme {
    fun isDark(): Boolean {
        when (System.getenv("VULTI_THEME")?.lowercase()) {
            "dark" -> return true
            "light" -> return false
        }
        return try {
            when {
                isWindows -> com.sun.jna.platform.win32.Advapi32Util.registryGetIntValue(
                    com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER,
                    "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "AppsUseLightTheme") == 0
                isLinux -> {
                    val scheme = run("gsettings", "get", "org.gnome.desktop.interface", "color-scheme")
                    if (scheme != null && "dark" in scheme) true
                    else run("gsettings", "get", "org.gnome.desktop.interface", "gtk-theme")?.lowercase()?.contains("dark") == true
                }
                isMac -> run("defaults", "read", "-g", "AppleInterfaceStyle")?.contains("Dark") == true
                else -> false
            }
        } catch (e: Throwable) {
            false
        }
    }

    private fun run(vararg cmd: String): String? = try {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        if (!p.waitFor(2, TimeUnit.SECONDS)) { p.destroyForcibly(); null }
        else p.inputStream.bufferedReader().readText().trim().takeIf { p.exitValue() == 0 }
    } catch (e: Exception) {
        null
    }
}

/**
 * Keeps the window out of screenshots, screen recording and screen sharing
 * while it shows something secret. Windows 10 2004+: SetWindowDisplayAffinity
 * WDA_EXCLUDEFROMCAPTURE (the window is left out); older Windows:
 * WDA_MONITOR (it captures black). Linux has no such call (X11 and Wayland
 * let the compositor or any client capture), so there it does nothing.
 */
object CaptureGuard {
    private interface User32 : StdCallLibrary {
        fun SetWindowDisplayAffinity(hWnd: Pointer, dwAffinity: Int): Boolean
    }

    private const val WDA_NONE = 0
    private const val WDA_MONITOR = 1
    private const val WDA_EXCLUDEFROMCAPTURE = 0x11

    private val user32: User32? by lazy {
        if (!isWindows) null else try { Native.load("user32", User32::class.java, W32APIOptions.DEFAULT_OPTIONS) } catch (e: Throwable) { null }
    }
    @Volatile private var applied: Boolean? = null

    /** Whether the window may be captured now: not while anything from a vault, a code or a name field is on it. */
    fun secret(state: UiState): Boolean = when (val s = state.screen) {
        Screen.Loading, is Screen.Busy, is Screen.Result, is Screen.Scan, is Screen.ShareAsk, is Screen.RootLossAsk -> state.unlocked
        is Screen.Home -> s.found != null || state.importSheet != null
        // The site's pages: nothing of the vault.
        is Screen.Docs -> state.importSheet != null
        else -> true
    }

    fun apply(window: java.awt.Window, secret: Boolean) {
        if (applied == secret) return
        val u = user32 ?: return
        val hwnd = try { Native.getWindowPointer(window) } catch (e: Throwable) { null } ?: return
        val ok = if (secret) u.SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE) || u.SetWindowDisplayAffinity(hwnd, WDA_MONITOR)
        else u.SetWindowDisplayAffinity(hwnd, WDA_NONE)
        if (ok) applied = secret else log.warning("display affinity: not set")
    }
}

/** The app's icon (packaging/linux/vulti.png, also on the classpath as icon/vulti.png). */
fun appIcon(): Painter? = try {
    Thread.currentThread().contextClassLoader.getResourceAsStream("icon/vulti.png")?.use { s ->
        BitmapPainter(javax.imageio.ImageIO.read(s).toComposeImageBitmap())
    }
} catch (e: Exception) {
    null
}
