"""The surfaces a user meets Vulti on, and the checks that can drive each.

A *platform* here is where a user acts: an app (mac, iphone, android, windows,
linux) or a browser surface (an extension, or Android's autofill service,
since Chrome on Android has no extensions; docs/SPEC.md 8.5).

A *check* is one runnable thing that exercises an action: a section of an
existing harness, a desktop test class, an extension case, or a manual
checklist step. `covers` says which platforms a check stands for and at what
level:

  engine  the platform's real engine/protocol code, in-process (loopback)
  logic   the surface's own code with its host faked (extension worker)
  browser the surface's page scripts in a real browser, on fake sites (flows/sites)
  ui      the platform's real UI code, headless
  device  on the real OS / hardware / browser (manual unless driven by an agent)
"""

APPS = ("mac", "iphone", "android", "windows", "linux")
DESKTOP = ("mac", "windows", "linux")
PHONES = ("iphone", "android")
KOTLIN_DESKTOP = ("windows", "linux")
BROWSERS = ("chrome-ext", "safari-ext-mac", "safari-ext-iphone", "android-browser")
ALL = APPS + BROWSERS

PLATFORMS = {
    "mac": {"name": "Mac app", "kind": "app", "status": "built",
            "note": "SwiftUI; engine shared with iPhone (apple/Shared)"},
    "iphone": {"name": "iPhone app", "kind": "app", "status": "built",
               "note": "SwiftUI + AutoFill and share extensions"},
    "android": {"name": "Android app", "kind": "app", "status": "built",
                "note": "Kotlin engine (android/vault), shared with desktop"},
    "windows": {"name": "Windows app", "kind": "app", "status": "built-unverified",
                "note": "desktop/ Compose; native calls not yet run on Windows (desktop/PLATFORM-TESTING.md)"},
    "linux": {"name": "Linux app", "kind": "app", "status": "built-unverified",
              "note": "desktop/ Compose; native calls not yet run on Linux (desktop/PLATFORM-TESTING.md)"},
    "chrome-ext": {"name": "Chromium extension (Mac, Windows, Linux)", "kind": "browser", "status": "built",
                   "host": DESKTOP, "note": "extension/ + native messaging (Mac helper, vulti-relay)"},
    "safari-ext-mac": {"name": "Safari extension (Mac)", "kind": "browser", "status": "built-unverified",
                       "host": ("mac",), "note": "same background.js wrapped as VultiSafari.appex; not yet run in Safari"},
    "safari-ext-iphone": {"name": "Safari extension (iPhone)", "kind": "browser", "status": "not-built",
                          "host": ("iphone",), "note": "not built (SPEC.md 8.5); iPhone Safari uses system AutoFill today"},
    "android-browser": {"name": "Chrome on Android", "kind": "browser", "status": "built",
                        "host": ("android",), "note": "no extensions on Chrome Android: the Android autofill service is the route"},
}

# ---------------------------------------------------------------------------
# Checks. id -> driver, args, covers {platform: level}, cost.
# cost: "section" (seconds to a minute), "full" (the whole harness; only with
# --allow-full), "net" (needs the internet), "manual" (a person or an agent
# driving the real device).

def _apple(flag, covers=("mac", "iphone"), cost="section", extra=()):
    return {"driver": "apple", "args": [flag, *extra], "covers": {p: "engine" for p in covers}, "cost": cost}

def _android(mode, covers=("android", "windows", "linux"), cost="section"):
    return {"driver": "android", "args": [mode] if mode else [], "covers": {p: "engine" for p in covers}, "cost": cost}

def _desktop(cls, level="engine"):
    return {"driver": "desktop", "args": [cls], "covers": {p: level for p in KOTLIN_DESKTOP}, "cost": "section"}

def _ext(case, covers=("chrome-ext", "safari-ext-mac")):
    return {"driver": "extension", "args": [case], "covers": {p: "logic" for p in covers}, "cost": "section"}

def _manual(ref, covers, how):
    return {"driver": "manual", "args": [ref], "covers": {p: "device" for p in covers}, "cost": "manual", "how": how}

CHECKS = {
    # apple/Harness sections (main.swift): the Mac and iPhone engines in one process.
    "apple.join_steps": _apple("--join-steps"),
    "apple.two_device": _apple("--two-device"),
    "apple.one_device": _apple("--one-device"),
    "apple.emergency": _apple("--emergency"),
    "apple.key_change": _apple("--key-change"),
    "apple.add_device": _apple("--add-device"),
    "apple.rename": _apple("--rename"),
    "apple.backup": _apple("--backup"),
    "apple.import": _apple("--import"),
    "apple.items": _apple("--items"),
    "apple.files": _apple("--files"),
    "apple.list": _apple("--list"),
    "apple.long_list": _apple("--long-list"),
    "apple.share": _apple("--share"),
    "apple.auto": _apple("--auto"),
    "apple.locked_drop": _apple("--locked-drop"),
    "apple.locked_inbox": _apple("--locked-inbox"),
    "apple.records": _apple("--records"),
    "apple.relay": _apple("--relay"),
    "apple.fetch": _apple("--fetch"),
    "apple.decoy_retired": _apple("--decoy-retired"),
    "apple.health": _apple("--health"),
    "apple.fill": _apple("--fill"),
    "apple.codes": _apple("--codes"),
    "apple.card_scan": _apple("--card-scan"),
    "apple.id_scan": _apple("--id-scan"),
    "apple.wifi_scan": _apple("--wifi-scan"),
    "apple.agent": _apple("--agent", covers=("mac",)),
    "apple.ssh": _apple("--ssh", covers=("mac",)),
    "apple.browser_relay": {"driver": "apple", "args": ["--relay", "@native-host"],
                            "covers": {"mac": "engine", "chrome-ext": "engine", "safari-ext-mac": "engine"}, "cost": "section"},
    # Unlock, decoy, activity and setup failure run only in the full run.
    "apple.full": _apple(None, cost="full"),
    "apple.tailcat": _apple("--tailcat", cost="net"),

    # android/engine-test (LoopbackTest.kt): the Kotlin engine, also the desktop's.
    "android.two": _android("two"),
    "android.one": _android("one"),
    "android.picture": _android("picture"),
    "android.emergency": _android("emergency"),
    "android.prev": _android("prev"),
    "android.add": _android("add"),
    "android.rename": _android("rename"),
    "android.backup": _android("backup"),
    "android.fetch": _android("fetch"),
    "android.link": _android("link"),
    "android.codes": _android("codes"),
    "android.share": _android("share"),
    "android.records": _android("records"),
    "android.relay": _android("relay"),
    "android.drop": _android("drop"),
    "android.item": _android("item"),
    "android.recent": _android("recent"),
    "android.history": _android("history"),
    "android.retireddecoy": _android("retireddecoy"),
    "android.carry": _android("carry"),
    "android.auto": _android("auto"),
    "android.list": _android("list"),
    "android.pq": _android("pq"),
    "android.quickrace": _android("quickrace"),
    "android.health": _android("health"),
    "android.setupfail": _android("setupfail"),
    "android.full": _android(None, cost="full"),

    # desktop/ gradle tests (Windows and Linux app code, run on any OS with the dev platform).
    "desktop.loopback": _desktop("DesktopLoopbackTest"),
    "desktop.two_device": _desktop("TwoDeviceTest"),
    "desktop.one_device": _desktop("OneDeviceTest"),
    "desktop.features": _desktop("VaultFeaturesTest"),
    "desktop.browser_bridge": {"driver": "desktop", "args": ["BrowserBridgeTest"],
                               "covers": {"windows": "engine", "linux": "engine", "chrome-ext": "engine"}, "cost": "section"},
    "desktop.agent_rotation": _desktop("AgentRotationTest"),
    "desktop.remote_agent": _desktop("RemoteAgentTest"),
    "desktop.dropped_files": _desktop("DroppedFilesTest"),
    # The engine's own PasswordImport, which the Android app calls too.
    "desktop.password_import": {"driver": "desktop", "args": ["PasswordImportTest"],
                                "covers": {p: "engine" for p in ("android",) + KOTLIN_DESKTOP}, "cost": "section"},
    "desktop.pending": _desktop("PendingChangesTest"),
    "desktop.long_list": _desktop("LongListTest"),
    "desktop.ui_flow": _desktop("UiFlowTest", "ui"),
    "desktop.decoy_ui": _desktop("DecoyRetiredUiTest", "ui"),
    "desktop.share_code_ui": _desktop("ShareCodeUiTest", "ui"),
    "desktop.wifi_scan_ui": _desktop("WifiScanTest", "ui"),
    "desktop.id_scan_ui": _desktop("IdScanTest", "ui"),
    "desktop.native_host": _desktop("NativeHostTest"),

    # flows/agent_mcp.py: vulti-agent mcp over real stdio. Live runs are
    # opt-in (VULTI_AGENT_LIVE=1) and report issues #7-#9 as known gaps
    # until those production fixes land. Unit tests of the harness always run.
    "agent.mcp_scale": {"driver": "agent-mcp", "args": ["scale"],
                        "covers": {p: "engine" for p in DESKTOP}, "cost": "section"},
    "agent.mcp_stdio": {"driver": "agent-mcp", "args": ["stdio"],
                        "covers": {p: "engine" for p in DESKTOP}, "cost": "section"},
    "agent.offline_fallback": {"driver": "agent-mcp", "args": ["offline"],
                               "covers": {p: "device" for p in APPS}, "cost": "section"},

    # flows/drivers/extension.mjs: the extension worker against a fake app.
    **{f"ext.{c}": _ext(c) for c in (
        "get_single", "get_many_then_choose", "choice_timeout", "code_ran_out", "get_none",
        "http_page", "app_missing", "tab_moved", "page_cannot_ask", "save_captured",
        "save_after_fill_suppressed", "dismiss_save", "save_expires", "search",
        "generate_and_save_new", "change_password", "fill_card", "shortcut_single",
        "shortcut_many_opens_popup", "agent_fill", "code_ask_owner",
        "tab_moved_under_popup", "frame_sites", "frame_cards", "frame_sites_old_app", "agent_frame_sites", "save_across_hosts")},

    # flows/drivers/sites.mjs: the extension loaded in a real Chromium (worker,
    # popup pressed like a user, chrome.scripting, content.js in every frame)
    # with a fake app and a second device that sends or declines codes, on
    # the fake sites (flows/sites): 132 sign-in, 2FA, sign-up, change, reset,
    # 2FA-setup and checkout pages.
    **{f"sites.{k}": {"driver": "sites", "args": [k], "covers": {"chrome-ext": "browser"}, "cost": "section"}
       for k in ("login", "2fa", "device", "agent", "signup", "change", "reset", "otp-setup", "checkout", "rules")},

    # flows/drivers/android-sites.mjs: Chromium on an Android emulator, the
    # Vulti debug build as its autofill service, on the same fake sites: the
    # suggestion, the app's check (PIN) and the login tapped like a person.
    **{f"android_sites.{k}": {"driver": "android-sites", "args": [k], "covers": {"android-browser": "device"}, "cost": "section"}
       for k in ("login", "2fa")},

    # Manual / agent-driven device checks.
    "manual.win": _manual("desktop/PLATFORM-TESTING.md W1-W11", ("windows",), "a real Windows 11 machine"),
    "manual.win_browser": _manual("desktop/PLATFORM-TESTING.md W6", ("windows", "chrome-ext"), "a real Windows machine with Chrome"),
    "manual.linux": _manual("desktop/PLATFORM-TESTING.md L0-L11", ("linux",), "a real Linux machine"),
    "manual.linux_browser": _manual("desktop/PLATFORM-TESTING.md L7", ("linux", "chrome-ext"), "a real Linux machine with Chrome"),
    "manual.iphone_sim": _manual("iOS Simulator: drive the screen in docs/APP-UI.md", ("iphone",),
                                 "the iOS Simulator (Claude's simulator tool) or a phone"),
    "manual.mac_ui": _manual("Mac app: drive the screen in docs/APP-UI.md", ("mac",), "the Mac app (computer use)"),
    "manual.android_ui": _manual("Android: drive the screen in docs/APP-UI.md", ("android",), "an emulator or the Pixel"),
    "manual.safari_mac": _manual("Safari: Settings > Extensions > Vulti, then the extension cases by hand", ("safari-ext-mac",),
                                 "Safari on the Mac"),
    "manual.android_autofill": _manual("Chrome on Android: sign-in page, autofill suggestion, save prompt", ("android-browser",),
                                       "an Android phone with Vulti as the autofill service"),
}
