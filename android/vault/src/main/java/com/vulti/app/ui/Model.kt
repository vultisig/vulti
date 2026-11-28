// What the screens show and what they can ask for. MainActivity fills these
// from Controller; the debug-only demo fills them from made-up data.
package com.vulti.app.ui

import androidx.compose.runtime.Immutable
import com.vulti.app.Controller
import com.vulti.app.Screen
import com.vulti.engine.Sort
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution

@Immutable
data class UiState(
    val screen: Screen,
    val entries: List<Entry> = emptyList(),
    val pending: List<PendingSave> = emptyList(),
    /** The unlocked vault has its first contents (false: still waiting for them). */
    val ready: Boolean = true,
    /** The linked device's name, or null when not linked. */
    val linkedTo: String? = null,
    val syncedAtMs: Long = 0,
    val onWifi: Boolean = true,
    val query: String = "",
    val sort: Sort = Sort.NAME,
    val autoLockMinutes: Int = 5,
    /** This phone has a main vault: the locked home offers Get and Add. */
    val hasMain: Boolean = false,
    /** The unlocked vault's name (Settings). Never saved: it is gone at lock. */
    val vaultName: String? = null,
    /** The unlocked vault is the main vault ("Use for Get and Add"). */
    val isMain: Boolean = false,
    val deviceId: Int? = null,
    /** "StrongBox" / "TEE" / "Software"; null until known. */
    val keyStorage: String? = null,
    /** A dialog or menu to show open from the start ("delete", "delete-vault", "sort"); demo screens only. */
    val openDialog: String? = null,
)

interface Actions {
    /** System back or a top-bar back arrow. False: nothing to go back to (the activity closes). */
    fun back(): Boolean
    fun home()
    fun cancel()

    fun startScan()
    /** Unlock (host): opens the "Vault name" screen. */
    fun startUnlock()
    /** Host: the typed vault name; then biometrics and the QR, or "No vault named <name>". */
    fun unlock(name: String, error: (String) -> Unit)

    fun get(site: String)
    fun openAddLocked(site: String)
    fun saveLocked(site: String, username: String, password: String, error: (String) -> Unit)

    fun openDetail(id: String)
    fun openEdit(id: String?)
    fun openPending()
    fun openSettings()
    fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, error: (String) -> Unit)
    fun delete(id: String)
    fun resolve(p: PendingSave, r: SaveResolution)
    fun lock()

    fun setQuery(q: String)
    fun setSort(s: Sort)
    fun setAutoLock(minutes: Int)
    fun setMain(on: Boolean)
    fun deleteVault()
    fun copy(text: String, secret: Boolean)
}

const val NO_WIFI = Controller.NO_WIFI

/** The pending-saves banner and page title (the same words as the iPhone). */
fun pendingTitle(n: Int): String = if (n == 1) "1 saved login to review" else "$n saved logins to review"
