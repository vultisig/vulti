"""Every user action as an edge of a state graph, happy and bad.

A node is (state, context). The states are what the user sees on the device:

  start     Vulti not installed
  fresh     installed, no vault: Create or Join
  locked    the locked home (Get, Add, Unlock)
  unlocked  the vault's list
  decoy     a decoy vault open (another valid name, the same unlock steps)
  gone      the vault cannot be opened again (terminal; an expected outcome)

The context is a few facts the next actions depend on (how many devices the
vault has, whether a backup exists, ...). Each action says where it starts,
what it needs, where it ends, what it changes, which platforms offer it
(docs/APP-UI.md "Where each feature exists"), what the user should see, and
the checks that exercise it (platforms.CHECKS).

A *bad* action is anything that goes wrong or is refused: a mistake, a
cancel, a missing device, a hostile page. Its `expect` is the safe outcome.
"""
from platforms import ALL, APPS, BROWSERS, DESKTOP, PHONES

STATES = ("start", "fresh", "locked", "unlocked", "decoy", "gone")
INITIAL_CONTEXT = {"setup": 0, "items": 0, "ext": 0, "backup": 0, "emkey": 0,
                   "lost": 0, "shared": 0, "vaults": 0, "agent": 0, "decoy": 0, "pending": 0}

NO_WINDOWS_LINUX = ("mac", "iphone", "android")
EXT_POPUP = ("chrome-ext", "safari-ext-mac", "safari-ext-iphone")  # popup surfaces
FILL_SURFACES = BROWSERS  # fill/save exist on all of them (android-browser via autofill)

ACTIONS = []

def A(id, label, frm, to, kind, on, needs=(), sets=None, expect="", checks=(), sets_from=None):
    ACTIONS.append({
        "id": id, "label": label, "from": (frm,) if isinstance(frm, str) else tuple(frm),
        "to": to, "kind": kind, "on": tuple(on), "needs": tuple(needs), "sets": sets or {},
        "expect": expect, "checks": tuple(checks),
        # sets_from: extra changes when the action starts in that state (a save while locked is pending).
        "sets_from": sets_from or {}})

SAME = None  # `to`: stay in the state the action started from

# ------------------------------------------------------------------ install and onboarding

A("install", "Install and open Vulti", "start", "fresh", "happy", APPS,
  expect="Create a vault / Join a vault", checks=("manual.mac_ui", "manual.iphone_sim", "manual.android_ui", "manual.win", "manual.linux"))
A("install_no_biometrics", "Open on a device with no passcode / Hello / biometrics", "start", "start", "bad", APPS,
  expect="Says a device lock is needed; nothing is created",
  checks=("manual.win", "manual.linux", "manual.iphone_sim"))
A("create_one_device", "Create a vault on this device alone", "fresh", "locked", "happy", APPS,
  needs=("vaults==0",), sets={"setup": 1, "vaults": 1, "emkey": 1},
  expect="Picture key and QR code (with passphrase) shown to keep; locked home",
  checks=("apple.one_device", "android.one", "android.picture", "desktop.one_device"))
A("create_two_device", "Create a vault with a second device", "fresh", "locked", "happy", APPS,
  needs=("devices>=2", "vaults==0"), sets={"setup": 2, "vaults": 1, "emkey": 1},
  expect="Both devices joined; emergency key made",
  checks=("apple.two_device", "android.two", "desktop.two_device", "apple.join_steps"))
A("create_three_device", "Create a vault with two other devices", "fresh", "locked", "happy", APPS,
  needs=("devices>=3", "vaults==0"), sets={"setup": 3, "vaults": 1},
  expect="Three devices joined; any two unlock",
  checks=("apple.full", "android.link", "desktop.loopback"))
A("join_vault", "Join a vault another device is creating", "fresh", "locked", "happy", APPS,
  needs=("devices>=2",), sets={"vaults": 1},
  expect="The code is scanned; this device joins",
  checks=("apple.join_steps", "android.link", "desktop.loopback"))
A("create_cancel_auth", "Cancel the device check while creating", "fresh", "fresh", "bad", APPS,
  expect="Back to Create; no half-made vault left",
  checks=("apple.full", "manual.win", "manual.linux"))
A("create_peer_drops", "The other device leaves in the middle of setup", "fresh", "fresh", "bad", APPS,
  needs=("devices>=2",), expect="Setup fails on both; neither keeps a share",
  checks=("apple.full", "android.setupfail"))
A("create_bad_name", "Type an invalid vault name", "fresh", "fresh", "bad", APPS,
  expect="Name refused with one line saying why",
  checks=("apple.rename", "android.rename"))
A("join_unreachable", "Join when the other device cannot be reached", "fresh", "fresh", "bad", APPS,
  needs=("devices>=2",), expect="Waits, then says the other device was not found; Try again",
  checks=("apple.tailcat", "android.setupfail"))

# ------------------------------------------------------------------ unlocking

A("unlock_pair", "Unlock with another device", "locked", "unlocked", "happy", APPS,
  needs=("setup>=2", "!lost|setup==3"), expect="The other device approves; the list opens on both",
  checks=("apple.full", "android.two", "desktop.two_device", "apple.fetch", "android.fetch"))
A("unlock_picture_key", "Unlock with the picture key", "locked", "unlocked", "happy", APPS,
  needs=("setup==1",), expect="Pick the picture; the list opens",
  checks=("apple.one_device", "android.picture", "desktop.one_device"))
A("unlock_qr", "Unlock with the QR code and its passphrase", "locked", "unlocked", "happy", APPS,
  needs=("setup==1",), expect="Scan, type the passphrase; the list opens",
  checks=("apple.one_device", "android.one", "desktop.one_device"))
A("unlock_emergency", "Open with the emergency key", "locked", "unlocked", "happy", APPS,
  needs=("emkey", "setup<=2"), expect="One device and the emergency key open the vault",
  checks=("apple.emergency", "android.emergency"))
A("unlock_decoy", "Unlock with another valid name (the decoy)", "locked", "decoy", "happy", APPS,
  needs=("setup>=1",), sets={"decoy": 1}, expect="A believable vault opens after the same steps",
  checks=("apple.full", "apple.decoy_retired", "android.retireddecoy", "desktop.decoy_ui"))
A("unlock_peer_offline", "Unlock while the other device is off or away", "locked", "locked", "bad", APPS,
  needs=("setup>=2",), expect="Waits for the other device; Cancel leaves it locked; nothing leaks",
  checks=("apple.full", "android.full"))
A("unlock_peer_denies", "The other device says No", "locked", "locked", "bad", APPS,
  needs=("setup>=2",), expect="Stays locked; says the other device declined",
  checks=("apple.full", "android.full"))
A("unlock_cancel_auth", "Cancel Face ID / Touch ID / Hello", "locked", "locked", "bad", APPS,
  expect="Stays locked; no error beyond the cancel",
  checks=("apple.full", "manual.win", "manual.linux"))
A("unlock_wrong_picture", "Pick the wrong picture key", "locked", "locked", "bad", APPS,
  needs=("setup==1",), expect="Does not open; no hint which part was wrong",
  checks=("apple.one_device", "android.picture"))
A("unlock_wrong_passphrase", "Type the wrong QR passphrase", "locked", "locked", "bad", APPS,
  needs=("setup==1",), expect="Does not open; may try again",
  checks=("apple.one_device", "android.one"))
A("unlock_wrong_emergency", "Scan a different vault's emergency key", "locked", "locked", "bad", APPS,
  needs=("emkey",), expect="Refused; this device's share is unchanged",
  checks=("apple.emergency", "android.emergency"))
A("unlock_typo_name", "Mistype the vault name (not a valid name)", "locked", "locked", "bad", APPS,
  needs=("setup>=1",), expect="Nothing opens; no hint whether a vault exists",
  checks=("apple.full", "android.full"))

# ------------------------------------------------------------------ locked home

A("locked_get", "Get a login while locked", "locked", SAME, "happy", APPS,
  needs=("items",), expect="One approval; the site's logins from the quick store",
  checks=("apple.records", "android.records", "desktop.features"))
A("locked_get_none", "Get for a site with no login", "locked", SAME, "bad", APPS,
  expect="Says none; offers Add",
  checks=("apple.records", "android.records"))
A("locked_add", "Add a login while locked", "locked", SAME, "happy", APPS,
  sets={"items": 1, "pending": 1}, expect="Saved as an encrypted addition; shown as not yet in the vault",
  checks=("apple.locked_inbox", "android.carry", "desktop.pending", "android.item"))
A("locked_drop_file", "Share a file into Vulti while locked", "locked", SAME, "happy", PHONES,
  sets={"pending": 1}, expect="Kept for the next unlock",
  checks=("apple.locked_drop", "android.drop", "desktop.dropped_files"))
A("locked_sync_other_device", "Another device's change arrives while locked", "locked", SAME, "happy", APPS,
  needs=("setup>=2",), expect="Locked home shows it is up to date; Get finds the change",
  checks=("apple.records", "apple.relay", "android.relay", "apple.auto", "android.auto"))
A("lose_device", "A device of the vault is lost or broken", ("locked", "unlocked"), "locked", "bad", APPS,
  needs=("setup>=1", "!lost"), sets={"lost": 1},
  expect="The remaining devices still work as the setup allows",
  checks=("apple.full", "android.add"))
A("lose_everything_two_device", "Both devices of a two-device vault are lost", "locked", "gone", "bad", APPS,
  needs=("setup==2", "lost"), expect="Not recoverable with the emergency key and a backup alone (README)",
  checks=("apple.emergency", "android.emergency"))
A("lose_only_device", "The only device of a one-device vault is lost; set up a new phone", ("locked", "unlocked"), "fresh", "bad", APPS,
  needs=("setup==1", "!lost"), sets={"lost": 1, "vaults": 0, "items": 0, "ext": 0, "pending": 0},
  expect="The new device starts empty; the old one's data is useless without the keys",
  checks=("apple.backup", "android.backup"))
A("restore_one_device_without_device", "Restore a one-device vault on a new device", "fresh", "unlocked", "happy", APPS,
  needs=("backup", "setup==1", "lost"), sets={"lost": 0, "vaults": 1, "items": 1},
  expect="Backup + picture key + QR + passphrase recover it",
  checks=("apple.backup", "android.backup"))

# ------------------------------------------------------------------ unlocked: items

A("add_login", "Add a login", "unlocked", SAME, "happy", APPS, sets={"items": 1},
  expect="Appears in the list on every device after sync",
  checks=("apple.list", "android.list", "desktop.features", "desktop.ui_flow"))
A("edit_login", "Edit a login's password", "unlocked", SAME, "happy", APPS, needs=("items",),
  expect="New password everywhere; old one kept in history",
  checks=("apple.records", "android.history", "desktop.features"))
A("retire_login", "Delete (retire) a login", "unlocked", SAME, "happy", APPS, needs=("items",),
  expect="Moves to Retired; can be restored",
  checks=("apple.decoy_retired", "android.history"))
A("restore_retired", "Restore a retired login", "unlocked", SAME, "happy", APPS, needs=("items",),
  expect="Back in the list", checks=("android.history",))
A("search_list", "Search the list", "unlocked", SAME, "happy", APPS, needs=("items",),
  expect="Matches by site, username, notes", checks=("apple.list", "android.list", "apple.long_list", "desktop.long_list"))
A("copy_password", "Copy a password", "unlocked", SAME, "happy", APPS, needs=("items",),
  expect="Copied; clipboard cleared later; marked used (Recent)",
  checks=("android.recent", "desktop.loopback", "manual.mac_ui", "manual.iphone_sim"))
A("add_otp", "Add a one-time code (scan or otpauth:// link)", "unlocked", SAME, "happy", APPS, needs=("items",),
  expect="Code shows and counts down", checks=("apple.codes", "android.codes"))
A("add_bad_otp", "Scan a QR that is not a valid otpauth code", "unlocked", SAME, "bad", APPS,
  expect="Refused with one line; nothing saved", checks=("apple.codes", "android.codes"))
A("add_card_scan", "Add a card by scanning it", "unlocked", SAME, "happy", APPS,
  sets={"items": 1}, expect="Number and expiry read from the camera",
  checks=("apple.card_scan", "apple.items", "android.item"))
A("add_id_scan", "Add an ID by scanning it", "unlocked", SAME, "happy", APPS, sets={"items": 1},
  expect="Fields read from the ID; photos kept", checks=("apple.id_scan", "desktop.id_scan_ui"))
A("add_wifi", "Add a Wi-Fi network (Scan)", "unlocked", SAME, "happy", APPS, sets={"items": 1},
  expect="Network saved; QR to share it", checks=("apple.wifi_scan", "apple.items", "desktop.wifi_scan_ui"))
A("add_note", "Add a secure note", "unlocked", SAME, "happy", APPS, sets={"items": 1},
  expect="Saved; edits merge across devices", checks=("apple.items", "android.item"))
A("add_file", "Add a file or photo", "unlocked", SAME, "happy", APPS, sets={"items": 1},
  expect="Stored encrypted; opens on every device", checks=("apple.files", "desktop.dropped_files", "android.full"))
A("add_file_too_big", "Add a file over the size limit", "unlocked", SAME, "bad", APPS,
  expect="Refused before anything is written", checks=("apple.files", "android.full"))
A("add_passkey", "Save a passkey on a site", "unlocked", SAME, "happy", ("mac", "iphone", "android"),
  sets={"items": 1}, expect="Passkey saved; sign-in works on other devices",
  checks=("apple.full", "android.full"))
A("import_passwords", "Import passwords from another manager (CSV)", "unlocked", SAME, "happy", APPS,
  sets={"items": 1}, expect="Counts shown; duplicates skipped", checks=("apple.import", "desktop.loopback", "desktop.password_import"))
A("import_bad_file", "Import a file that is not a password export", "unlocked", SAME, "bad", APPS,
  expect="Says nothing could be read; vault unchanged", checks=("apple.import", "desktop.password_import"))
A("import_codes", "Import one-time codes (migration QR)", "unlocked", SAME, "happy", APPS,
  expect="Codes attached to their logins", checks=("apple.codes", "android.codes"))
A("health_review", "Open Password health", "unlocked", SAME, "happy", APPS, needs=("items",),
  expect="Reused / weak / old listed; each opens its login", checks=("apple.health", "android.health", "desktop.features", "desktop.ui_flow"))

# ------------------------------------------------------------------ unlocked: vaults, devices, sharing

A("lock", "Lock", ("unlocked", "decoy"), "locked", "happy", APPS,
  expect="Locked home; the secret is wiped from memory", checks=("apple.full", "android.two", "desktop.ui_flow"))
A("auto_lock", "Leave it; it locks itself (timeout, screen lock, sleep)", ("unlocked", "decoy"), "locked", "happy", APPS,
  expect="Locked on time; nothing readable afterwards", checks=("manual.win", "manual.linux", "manual.iphone_sim", "apple.full", "desktop.loopback"))
A("unlock_merges_pending", "Unlock with additions made while locked", "locked", "unlocked", "happy", APPS,
  needs=("pending", "setup>=1"), sets={"pending": 0}, expect="Locked additions join the vault; nothing duplicated",
  checks=("apple.locked_inbox", "android.carry", "apple.locked_drop", "android.drop", "desktop.pending"))
A("rename_vault", "Rename the vault", "unlocked", SAME, "happy", APPS,
  expect="Every device ends unlocked under the new name", checks=("apple.rename", "android.rename"))
A("rename_peer_offline", "Rename while another device is away", "unlocked", SAME, "bad", APPS,
  needs=("setup>=2",), expect="Waits or says which device must be present; old name still works",
  checks=("apple.rename", "android.rename"))
A("add_second_vault", "Add a second vault", "unlocked", SAME, "happy", APPS, needs=("vaults==1",),
  sets={"vaults": 2}, expect="Two vaults; one is main", checks=("apple.full",))
A("switch_main_vault", "Make another vault the main one", "unlocked", SAME, "happy", APPS, needs=("vaults>=2",),
  expect="Get and Add use the new main vault", checks=("apple.full", "android.quickrace"))
A("add_device", "Add a device to the vault", "unlocked", SAME, "happy", APPS,
  needs=("devices>=2", "setup<3"), sets={"setup": "+1"},
  expect="The new device ends unlocked with the vault's records",
  checks=("apple.add_device", "android.add"))
A("replace_lost_device", "Replace the lost device", "unlocked", SAME, "happy", APPS,
  needs=("lost",), sets={"lost": 0}, expect="Shares refreshed; the lost device's share no longer works",
  checks=("apple.key_change", "android.prev", "android.add"))
A("key_change_interrupted", "A device change is cut short", "unlocked", SAME, "bad", APPS,
  needs=("setup>=2",), expect="The previous share still unlocks; rejoining with Add device works",
  checks=("apple.key_change", "android.prev"))
A("share_with_member", "Share logins with another person's vault", "unlocked", SAME, "happy", APPS,
  needs=("items",), sets={"shared": 1}, expect="The member sees the logins; their saves come back",
  checks=("apple.share", "android.share", "desktop.share_code_ui"))
A("share_revoke", "Stop sharing with a member", "unlocked", SAME, "happy", APPS, needs=("shared",),
  sets={"shared": 0}, expect="The member's copy goes at their next sync", checks=("apple.share", "android.share"))
A("share_wrong_code", "Enter a wrong share code", "unlocked", SAME, "bad", APPS,
  expect="Refused; nothing shared", checks=("apple.share", "desktop.share_code_ui"))
A("member_asks_code", "A member asks the owner for a login's 2FA code", "unlocked", SAME, "happy", APPS,
  needs=("shared",), expect="Owner's device asks; the code goes to the member once",
  checks=("apple.share", "android.share", "ext.code_ask_owner", "sites.rules", "sites.device"))
A("export_backup", "Export a backup", "unlocked", SAME, "happy", APPS, sets={"backup": 1},
  expect="A backup file; says it adds no share", checks=("apple.backup", "android.backup"))
A("restore_bad_backup", "Restore a damaged or other vault's backup", "unlocked", SAME, "bad", APPS,
  expect="Refused; the vault is unchanged", checks=("apple.backup", "android.backup"))
A("make_emergency_key", "Make the emergency key (picture or QR)", "unlocked", SAME, "happy", APPS,
  needs=("setup>=2",), sets={"emkey": 1}, expect="Shown once; tells the user where to keep it",
  checks=("apple.emergency", "android.emergency"))
A("decoy_from_retired", "Use retired logins as the decoy", "unlocked", SAME, "happy", APPS, needs=("items",),
  sets={"decoy": 1}, expect="The decoy shows old logins", checks=("apple.decoy_retired", "android.retireddecoy", "desktop.decoy_ui"))
A("decoy_browse", "Browse the decoy as if real", "decoy", SAME, "happy", APPS,
  expect="Nothing in the decoy reveals the real vault", checks=("apple.full", "android.retireddecoy"))

# ------------------------------------------------------------------ browser (extension / autofill)

A("ext_install", "Add the browser extension / turn on AutoFill", ("locked", "unlocked"), SAME, "happy", FILL_SURFACES,
  needs=("!ext",), sets={"ext": 1}, expect="Steps in Settings > AutoFill; the extension finds the app",
  checks=("desktop.native_host", "apple.browser_relay", "manual.win_browser", "manual.linux_browser",
          "manual.safari_mac", "manual.android_autofill"))
A("ext_app_missing", "Use the extension while the app is not installed / running", ("locked", "unlocked"), SAME, "bad",
  EXT_POPUP, needs=("ext",), expect="The popup says the app is missing; nothing filled",
  checks=("ext.app_missing",))
A("ext_fill_one", "Get on a sign-in page with one login", ("locked", "unlocked"), SAME, "happy", FILL_SURFACES,
  needs=("ext", "items"), expect="One approval; filled", checks=("ext.get_single", "ext.shortcut_single", "ext.frame_left_alone_says_so", "apple.browser_relay",
                                                               "desktop.browser_bridge", "apple.fill", "manual.android_autofill", "sites.login",
                                                               "android_sites.login"))
A("ext_fill_choose", "Get with several logins; pick one", ("locked", "unlocked"), SAME, "happy", FILL_SURFACES,
  needs=("ext", "items"), expect="Recent first; the pick fills with no second approval",
  checks=("ext.get_many_then_choose", "ext.shortcut_many_opens_popup", "manual.android_autofill", "sites.login"))
A("ext_choice_slow", "Pick a login more than a minute later", ("locked", "unlocked"), SAME, "bad", EXT_POPUP,
  needs=("ext", "items"), expect="Asks for Get again", checks=("ext.choice_timeout", "ext.code_ran_out"))
A("ext_fill_none", "Get on a site with no login", ("locked", "unlocked"), SAME, "bad", FILL_SURFACES,
  needs=("ext",), expect="Says none; offers to add", checks=("ext.get_none",))
A("ext_http_page", "Get on an http (not https) page", ("locked", "unlocked"), SAME, "bad", EXT_POPUP,
  needs=("ext",), expect="Refused: https only; the app is not asked", checks=("ext.http_page", "sites.rules"))
A("ext_tab_moved", "The tab navigates to another site during approval", ("locked", "unlocked"), SAME, "bad", EXT_POPUP,
  needs=("ext", "items"), expect="Nothing filled", checks=("ext.tab_moved", "sites.rules"))
A("ext_hostile_page", "A page tries to ask the extension for logins", ("locked", "unlocked"), SAME, "bad", EXT_POPUP,
  needs=("ext",), expect="Ignored", checks=("ext.page_cannot_ask",))
A("ext_save_new", "Sign in with a new password; Save it", ("locked", "unlocked"), SAME, "happy", FILL_SURFACES,
  needs=("ext",), sets={"items": 1}, sets_from={"locked": {"pending": 1}},
  expect="Toolbar +; Save stores it for that site (while locked: an encrypted addition)",
  checks=("ext.save_captured", "ext.save_after_fill_suppressed", "apple.browser_relay", "manual.android_autofill", "sites.login", "sites.signup"))
A("ext_save_dismiss", "Say Not now to Save", ("locked", "unlocked"), SAME, "bad", FILL_SURFACES,
  needs=("ext",), expect="Offer goes; nothing saved", checks=("ext.dismiss_save", "ext.save_expires"))
A("ext_search", "Search all logins from the popup", ("locked", "unlocked"), SAME, "happy", EXT_POPUP,
  needs=("ext", "items"), expect="Found logins with Copy; never filled into the page", checks=("ext.search",))
A("ext_generate", "Generate a password on a sign-up form", ("locked", "unlocked"), SAME, "happy", EXT_POPUP,
  needs=("ext",), sets={"items": 1}, sets_from={"locked": {"pending": 1}},
  expect="Saved and put in the form; nothing submitted", checks=("ext.generate_and_save_new", "sites.signup"))
A("ext_change_password", "Change a password from the popup", "unlocked", SAME, "happy", EXT_POPUP,
  needs=("ext", "items"), expect="Saved; the change form filled", checks=("ext.change_password", "sites.change"))
A("ext_fill_card", "Fill a card on a checkout page", "unlocked", SAME, "happy", EXT_POPUP + ("android-browser",),
  needs=("ext", "items"), expect="Card fields filled after the app's check", checks=("ext.fill_card", "ext.frames_exact_host", "ext.frames_beside_each_other", "manual.android_autofill", "sites.checkout"))
A("ext_fill_card_locked", "Fill a card while locked", "locked", SAME, "bad", EXT_POPUP,
  needs=("ext", "items"), expect="No cards offered while locked", checks=("ext.fill_card",))

A("ext_fill_2fa", "Get fills the 2FA code on a site's code page", ("locked", "unlocked"), SAME, "happy", EXT_POPUP + ("android-browser",),
  needs=("ext", "items"), expect="The current code in the code box (one box, or one digit per box); an emailed or texted code is left to the user",
  checks=("sites.2fa", "ext.get_many_then_choose", "android_sites.2fa"))
A("ext_code_from_device", "Get on a login whose code needs two devices: Send code on the other device fills it", ("locked", "unlocked"), SAME, "happy", EXT_POPUP,
  needs=("ext", "items", "setup>=2"), expect="The popup says to press Send code on the other device; the code arrives and is filled where it was asked",
  checks=("sites.device",))
A("ext_code_declined", "Decline on the other device when this one asks for a code", ("locked", "unlocked"), SAME, "bad", EXT_POPUP,
  needs=("ext", "items", "setup>=2"), expect="Nothing filled; the popup says it was declined on the other device",
  checks=("sites.device",))
A("ext_reset_password", "Reset a forgotten password with a generated one", ("locked", "unlocked"), SAME, "happy", EXT_POPUP,
  needs=("ext", "items"), sets_from={"locked": {"pending": 1}},
  expect="The new password in the reset form's boxes; an expired or used link is refused by the site",
  checks=("sites.reset",))
A("ext_add_code", "Save a site's 2FA code from its setup page", "unlocked", SAME, "happy", EXT_POPUP,
  needs=("ext", "items"), expect="The setup QR code is found on the page and the code attached to the login",
  checks=("sites.otp-setup", "apple.codes"))

# ------------------------------------------------------------------ agents and SSH (desktop only)

A("agent_allow", "Allow an AI agent to change passwords", "unlocked", SAME, "happy", DESKTOP,
  needs=("items",), sets={"agent": 1}, expect="The agent sees only the logins allowed",
  checks=("apple.agent", "desktop.agent_rotation", "desktop.remote_agent"))
A("agent_rotate", "An agent changes a password", ("locked", "unlocked"), SAME, "happy", DESKTOP + ("chrome-ext",),
  needs=("agent", "ext"), expect="Filled once by the extension; the agent never sees the password",
  checks=("apple.agent", "desktop.agent_rotation", "ext.agent_fill", "sites.agent"))
A("agent_rotation_refused", "The site refuses the agent's change", ("locked", "unlocked"), SAME, "bad", DESKTOP,
  needs=("agent",), expect="Aborted; the old password kept", checks=("apple.agent", "desktop.agent_rotation"))
A("agent_list_large_vault", "An agent lists a vault with 1,000+ ask-first logins", ("locked", "unlocked"), SAME, "happy", DESKTOP,
  needs=("agent",), expect="vulti_list stays within a safe MCP payload; the client does not see an empty drop",
  checks=("agent.mcp_scale",))
A("agent_need_logins_concurrent", "vulti_status while vulti_need_logins is waiting", ("locked", "unlocked"), SAME, "happy", DESKTOP,
  needs=("agent",), expect="vulti_status answers within the MCP client timeout; the pending ask does not wedge stdio",
  checks=("agent.mcp_stdio", "desktop.remote_agent"))
A("agent_need_logins_other_device", "Ask-first approval on a second owner device while the sharing device is offline",
  ("locked", "unlocked"), SAME, "happy", APPS,
  needs=("agent", "setup>=2"),
  expect="Device B receives vulti_need_logins / vulti_need_code and can approve; the share tickets cover every owner device",
  checks=("agent.offline_fallback", "manual.mac_ui", "manual.win", "manual.linux", "manual.android_ui"))
A("ssh_sign", "Use Vulti as the SSH agent (ssh, git)", ("locked", "unlocked"), SAME, "happy", ("mac",),
  needs=("setup>=1",), expect="Touch ID per sign; the key never leaves", checks=("apple.ssh",))
A("ssh_sign_denied", "Deny an SSH sign request", ("locked", "unlocked"), SAME, "bad", ("mac",),
  needs=("setup>=1",), expect="ssh fails cleanly; nothing signed", checks=("apple.ssh",))


ACTION_BY_ID = {a["id"]: a for a in ACTIONS}

# ------------------------------------------------------------------ evaluation

def _holds(term, ctx):
    if "|" in term:
        return any(_holds(t, ctx) for t in term.split("|"))
    if term.startswith("!"):
        return not ctx.get(term[1:], 0)
    for op in (">=", "<=", "==", "<", ">"):
        if op in term:
            k, v = term.split(op)
            a, b = ctx.get(k, 0), int(v)
            return {">=": a >= b, "<=": a <= b, "==": a == b, "<": a < b, ">": a > b}[op]
    return bool(ctx.get(term, 0))

def available(action, state, ctx, platforms):
    """Can a user on these platforms take this action here?"""
    return (state in action["from"]
            and any(p in platforms for p in action["on"])
            and all(_holds(t, ctx) for t in action["needs"]))

def apply(action, state, ctx):
    new = dict(ctx)
    for k, v in {**action["sets"], **action["sets_from"].get(state, {})}.items():
        new[k] = new.get(k, 0) + 1 if v == "+1" else v
    return (state if action["to"] is SAME else action["to"]), new

def key(state, ctx):
    return state + "|" + ",".join(f"{k}={ctx[k]}" for k in sorted(ctx))
