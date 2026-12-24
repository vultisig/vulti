// How DesktopModel reaches the network and how long things last, and the
// one line a failed run shows.
package com.vulti.desktop.core

import com.vulti.engine.tr
import com.vulti.engine.say
import com.vulti.engine.Advertiser
import com.vulti.engine.EngineConfig
import com.vulti.engine.HubFinder
import com.vulti.engine.SyncAdvertiser
import com.vulti.engine.SyncBrowser
import uniffi.vulti_ffi.VultiException
import java.nio.file.Files
import java.nio.file.Path

/** How the model reaches the network and how long things last. The app uses the defaults; tests shorten and localise them. */
/** Idle this long, an unlocked vault locks: the same on every device, with no setting. */
const val AUTO_LOCK_MS = com.vulti.engine.AutoLock.AFTER_MS

class ModelConfig(
    /** Finds the device that showed a scanned code. */
    val finder: HubFinder = JmdnsHubFinder(),
    /** A new advertiser for each run that shows a code. */
    val advertiser: () -> Advertiser = { JmdnsAdvertiser() },
    /** Timeouts, ping and the listening address for every run (the engine's and the setup and rename hosts'). */
    val engine: EngineConfig = EngineConfig(),
    /** How long the device key works after a user check (DeviceKey.authorize). */
    val keyWindowMs: Long = 15_000,
    /** A copied password or code is cleared after this long. */
    val clipboardClearMs: Long = 60_000,
    /** How often the idle time is checked against the auto-lock time. */
    val idleCheckMs: Long = 10_000,
    /** Without an initial delta from the linked device, the list shows this long after the unlock anyway. */
    val firstContentsMs: Long = 5_000,
    /** Automatic backup: how long after a change the backup is written (a run of changes makes one). */
    val autoBackupMs: Long = 3_000,
    /** Serve the browser relay's socket (Platform.browserSocket). */
    val browserBridge: Boolean = true,
    /** Register the native-messaging host with the installed browsers at start. */
    val registerBrowsers: Boolean = true,
    /** The bundled vulti-relay: what browsers start, and on Linux the only program the socket answers. Tests that talk to the socket themselves pass none. */
    val relay: () -> Path? = { DesktopModel.bundledRelay() },
    /** Milliseconds now, for the idle time. */
    val clock: () -> Long = System::currentTimeMillis,
    /** Move CSV to Trash: true when the file is gone. */
    val trash: (Path) -> Boolean = ::moveToTrash,
    /** Automatic sync: one advertiser (auto=1) and one browser for the app's life. */
    val syncAdvertiser: () -> SyncAdvertiser = { JmdnsSyncAdvertiser() },
    val syncBrowser: () -> SyncBrowser = { JmdnsSyncBrowser() },
    /** How often the daily reminder is looked at (it fires at 10:00, so a minute is close enough, and survives sleep and clock changes). */
    val reminderCheckMs: Long = 60_000,
    /** The breach check's one fetch per prefix (Have I Been Pwned's range API; docs/SPEC.md 6.14). */
    val breachFetch: (String) -> String = com.vulti.engine.BreachCheck::hibp,
    /** Open site, Change password on site: the address in the default browser. Null: `Platform.open`. */
    val openUrl: ((String) -> Unit)? = null,
)

/** The system's trash where it has one (Desktop.moveToTrash), otherwise deleted. */
private fun moveToTrash(file: Path): Boolean {
    val d = if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop() else null
    if (d != null && d.isSupported(java.awt.Desktop.Action.MOVE_TO_TRASH) && d.moveToTrash(file.toFile())) return true
    Files.deleteIfExists(file)
    return true
}

/** The engine's reason for [e], as [failureLine] reads it. */
internal fun reasonOf(e: Throwable): String = when (e) {
    is VultiException.UnknownDevice -> "unknown device"
    is VultiException.DeviceKey -> "not approved"
    is VultiException.StaleShare -> com.vulti.engine.STALE_SHARE
    is com.vulti.engine.RemoteError -> e.reason
    is com.vulti.engine.ProtocolException -> e.message ?: "failed"
    is java.io.IOException -> "connection closed"
    else -> "failed"
}

/** The one line a failed run shows. */
internal fun failureLine(reason: String): String = when (reason) {
    "no hub found" -> tr("Not found. Same Wi-Fi? Vulti open?")
    "no vault" -> tr("No vault on this device")
    "name in use", "not a vault name" -> tr("Not renamed")
    "unknown device" -> tr("Not one of this vault's devices")
    "same phone twice", "scan with your other device" -> tr("Scan with your other device")
    "challenge does not match this vault" -> tr("A different vault")
    "hub did not answer" -> tr("No answer")
    "connection closed" -> tr("Connection lost")
    "not approved" -> tr("Not approved")
    "not a Vulti code", "not an unlock code", "wrong code type" -> tr("Not a Vulti code")
    "own vault" -> OWN_VAULT
    "not a member" -> tr("Not shared")
    "device already paired" -> tr("Device already paired")
    "failed" -> tr("Failed")
    "member", "already set up" -> tr("Already set up")
    else -> if (reason.startsWith("network")) tr("Connection lost") else com.vulti.engine.reasonText(reason)
}
