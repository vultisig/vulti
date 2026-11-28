// Native-messaging registration data for `com.vulti.host` (SPEC.md 8.4), and
// the rule for what `Platform.open` may hand to the system. Pure, tested in
// NativeHostTest.
package com.vulti.desktop.platform.common

import java.nio.file.Path

object NativeHost {
    /** Chrome's name for the host (extension/background.js NATIVE_HOST). */
    const val NAME = "com.vulti.host"

    /** A Chrome extension id: 32 letters a-p. Anything else is refused (it goes into JSON and a file). */
    fun validExtensionId(id: String) = id.length == 32 && id.all { it in 'a'..'p' }

    /** The manifest, keys sorted like the Mac's (`JSONSerialization` .sortedKeys). */
    fun manifest(relayPath: String, extensionId: String): String {
        require(validExtensionId(extensionId)) { "bad extension id" }
        return buildString {
            append("{\n")
            append("  \"allowed_origins\" : [\n    ").append(jsonString("chrome-extension://$extensionId/")).append("\n  ],\n")
            append("  \"description\" : \"Vulti\",\n")
            append("  \"name\" : ").append(jsonString(NAME)).append(",\n")
            append("  \"path\" : ").append(jsonString(relayPath)).append(",\n")
            append("  \"type\" : \"stdio\"\n")
            append("}\n")
        }
    }

    fun jsonString(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    // ---- Windows: HKCU\<key>\com.vulti.host = <manifest path>; installed = its User Data folder exists ----

    data class WindowsBrowser(val name: String, val registryKey: String, val userData: String)

    /** [userData] is relative to %LOCALAPPDATA%. */
    val windowsBrowsers = listOf(
        WindowsBrowser("Chrome", "Software\\Google\\Chrome\\NativeMessagingHosts\\$NAME", "Google\\Chrome\\User Data"),
        WindowsBrowser("Edge", "Software\\Microsoft\\Edge\\NativeMessagingHosts\\$NAME", "Microsoft\\Edge\\User Data"),
        WindowsBrowser("Brave", "Software\\BraveSoftware\\Brave-Browser\\NativeMessagingHosts\\$NAME", "BraveSoftware\\Brave-Browser\\User Data"),
        WindowsBrowser("Chromium", "Software\\Chromium\\NativeMessagingHosts\\$NAME", "Chromium\\User Data"),
    )

    // ---- Linux ----

    /**
     * One place a Linux browser reads per-user host manifests from.
     * [configDir] existing means "installed" (the browser has run once).
     * [flatpakId] is set for a Flatpak browser: it runs sandboxed and cannot
     * start a host binary directly, so its manifest points at a wrapper that
     * runs the relay through `flatpak-spawn --host`, which works only once
     * the user grants that browser `--talk-name=org.freedesktop.Flatpak`
     * (PLATFORM-TESTING.md). Snap browsers (Ubuntu's chromium snap) cannot
     * run host executables at all under strict confinement and are not
     * registered.
     */
    data class LinuxLocation(val name: String, val configDir: Path, val flatpakId: String? = null) {
        val manifestDir: Path get() = configDir.resolve("NativeMessagingHosts")
    }

    /** [configHome] is $XDG_CONFIG_HOME (default ~/.config). */
    fun linuxLocations(home: Path, configHome: Path): List<LinuxLocation> {
        val native = listOf(
            "Chrome" to "google-chrome",
            "Chromium" to "chromium",
            "Brave" to "BraveSoftware/Brave-Browser",
            "Edge" to "microsoft-edge",
        ).map { (n, d) -> LinuxLocation(n, configHome.resolve(d)) }
        // Flatpak apps get XDG_CONFIG_HOME=~/.var/app/<id>/config.
        val flatpak = listOf(
            Triple("Chrome (Flatpak)", "com.google.Chrome", "google-chrome"),
            Triple("Chromium (Flatpak)", "org.chromium.Chromium", "chromium"),
            Triple("Brave (Flatpak)", "com.brave.Browser", "BraveSoftware/Brave-Browser"),
            Triple("Edge (Flatpak)", "com.microsoft.Edge", "microsoft-edge"),
        ).map { (n, id, d) -> LinuxLocation(n, home.resolve(".var/app/$id/config/$d"), id) }
        return native + flatpak
    }

    /** The wrapper a Flatpak browser starts; [relay] is the host path of vulti-relay. */
    fun flatpakWrapper(relay: String): String =
        "#!/bin/sh\n# Written by Vulti: runs the relay outside the browser's Flatpak sandbox.\n" +
            "exec flatpak-spawn --host " + shellQuote(relay) + " \"\$@\"\n"

    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}

/** What `Platform.open` accepts: web and mail links, and existing files that are not programs. */
object OpenTarget {
    private val schemes = setOf("http", "https", "mailto")

    /**
     * Extensions the shell would run rather than open. Opening a file from a
     * vault (an attachment the user saved) must never execute it.
     */
    private val runnable = setOf(
        "exe", "com", "bat", "cmd", "scr", "pif", "msi", "msp", "msc", "cpl", "hta", "jar", "js", "jse",
        "vbs", "vbe", "wsf", "wsh", "ps1", "psm1", "lnk", "url", "reg", "inf", "scf", "appref-ms", "application",
        "gadget", "chm", "desktop", "sh", "bash", "zsh", "run", "bin", "appimage", "py", "pl", "rb", "command",
        "app", "deb", "rpm", "flatpakref", "snap",
    )

    /** Null if [target] may be opened, else why not. [isFile] tells whether a path names an existing regular file or folder. */
    fun refuse(target: String, isFile: (String) -> Boolean): String? {
        if (target.isEmpty() || target.length > 8192) return "empty or too long"
        if (target.any { it < ' ' }) return "control characters"
        if (target.startsWith("-")) return "starts with '-'"
        val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(target)?.groupValues?.get(1)?.lowercase()
        // "C:\..." is a Windows path, not a scheme.
        if (scheme != null && scheme.length > 1) {
            return if (scheme in schemes) null else "scheme $scheme"
        }
        if (!isFile(target)) return "not an existing file"
        val ext = target.substringAfterLast('/').substringAfterLast('\\').substringAfterLast('.', "").lowercase()
        return if (ext in runnable) "runnable file type" else null
    }
}
