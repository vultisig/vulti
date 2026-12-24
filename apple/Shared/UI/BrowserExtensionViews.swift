// Settings, AutoFill on the Mac (docs/APP-UI.md "Browser extension"): the
// Vulti browser extension, from inside the app with no download. Safari's
// ships in Vulti.app (VultiSafari.appex) and is turned on in Safari's
// settings; Chrome, Edge, Brave, Arc, Vivaldi and Firefox load the folder
// the app writes (Mac/ExtensionInstall.swift). Each browser's Add opens a
// sheet with its steps and the buttons that do the parts the app can.
import SwiftUI
#if os(macOS)
import AppKit
import SafariServices
#endif

/// A browser that runs the Vulti extension (Mac). Its extensions page opens
/// only when handed to that browser, not as a web link.
struct ExtensionBrowser: Identifiable {
    enum Kind { case chromium, firefox, safari }
    let name: String
    let bundleId: String
    let page: String
    var kind: Kind = .chromium
    var id: String { bundleId }

    static let safari = ExtensionBrowser(name: "Safari", bundleId: "com.apple.Safari", page: "", kind: .safari)

    static let all = [
        ExtensionBrowser(name: "Chrome", bundleId: "com.google.Chrome", page: "chrome://extensions"),
        ExtensionBrowser(name: "Brave", bundleId: "com.brave.Browser", page: "brave://extensions"),
        ExtensionBrowser(name: "Edge", bundleId: "com.microsoft.edgemac", page: "edge://extensions"),
        ExtensionBrowser(name: "Arc", bundleId: "company.thebrowser.Browser", page: "arc://extensions"),
        ExtensionBrowser(name: "Vivaldi", bundleId: "com.vivaldi.Vivaldi", page: "vivaldi://extensions"),
        ExtensionBrowser(name: "Chromium", bundleId: "org.chromium.Chromium", page: "chrome://extensions"),
        ExtensionBrowser(name: "Firefox", bundleId: "org.mozilla.firefox", page: "about:debugging#/runtime/this-firefox",
                         kind: .firefox),
    ]

    /// Those on this Mac, Safari not included (it has its own row).
    static var installed: [ExtensionBrowser] {
        #if os(macOS)
        all.filter { NSWorkspace.shared.urlForApplication(withBundleIdentifier: $0.bundleId) != nil }
        #else
        []
        #endif
    }

    /// The browser's extensions page; Safari's settings, Extensions.
    func openExtensions() {
        #if os(macOS)
        if kind == .safari {
            SFSafariApplication.showPreferencesForExtension(withIdentifier: Self.safariExtensionId) { _ in }
            return
        }
        guard let app = NSWorkspace.shared.urlForApplication(withBundleIdentifier: bundleId),
              let url = URL(string: page) else { return }
        NSWorkspace.shared.open([url], withApplicationAt: app, configuration: NSWorkspace.OpenConfiguration())
        #endif
    }

    /// Must match the VultiSafari target's bundle id (BrowserService.safariIdentifier).
    static let safariExtensionId = "org.vulti.app.safari"

    /// Whether Vulti is turned on in Safari; nil: unknown.
    static func safariEnabled() async -> Bool? {
        #if os(macOS)
        await withCheckedContinuation { c in
            SFSafariExtensionManager.getStateOfSafariExtension(withIdentifier: safariExtensionId) { state, _ in
                c.resume(returning: state?.isEnabled)
            }
        }
        #else
        nil
        #endif
    }
}

/// The two Mac rows under Settings, AutoFill: Safari, then the other browsers.
struct BrowserExtensionRows: View {
    @State private var showing: ExtensionBrowser?
    @State private var safariOn: Bool?

    var body: some View {
        HStack {
            Label {
                SettingText(title: tr("Safari extension"),
                            detail: safariOn == true
                                ? tr("On. Click Vulti in Safari's toolbar on a login page.")
                                : tr("Get, Search and Save from Safari's toolbar. Nothing to download."))
            } icon: { Image(systemName: "safari") }
            Spacer()
            Button(safariOn == true ? tr("Settings") : tr("Add")) { showing = .safari }.vultiLink()
        }
        .task { safariOn = await ExtensionBrowser.safariEnabled() }
        HStack {
            Label {
                SettingText(title: tr("Chrome, Edge, Brave, Arc and Firefox"),
                            detail: tr("Add the Vulti extension from this Mac, nothing to download. Each fill asks for {0}.", Bio.name))
            } icon: { Image(systemName: "puzzlepiece.extension") }
            Spacer()
            // One Add per browser on this Mac: its steps, in a sheet.
            ForEach(ExtensionBrowser.installed) { b in
                Button(b.name) { showing = b }.vultiLink()
            }
            HelpButton(topic: .chrome)
        }
        .sheet(item: $showing, onDismiss: {
            Task { safariOn = await ExtensionBrowser.safariEnabled() }
        }) { b in
            ExtensionSteps(browser: b)
        }
    }
}

/// How to add the extension to one browser, with the buttons that open its
/// page and show the folder, then how to use it.
struct ExtensionSteps: View {
    let browser: ExtensionBrowser
    @Environment(\.dismiss) private var dismiss
    /// The app's copy changed since the browser loaded it (shown once).
    @State private var updated = false

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text(tr("Add Vulti to {0}", browser.name)).font(.title2.weight(.semibold))
            if updated {
                Text(tr("Vulti was updated. If {0} already has the extension, click its reload arrow on the extensions page (or restart {1}).", browser.name, browser.name))
                    .font(.callout)
                    .padding(10)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Palette.primary.opacity(0.12), in: RoundedRectangle(cornerRadius: 8))
            }
            VStack(alignment: .leading, spacing: 14) {
                ForEach(Array(steps.enumerated()), id: \.offset) { i, s in
                    HStack(alignment: .firstTextBaseline, spacing: 10) {
                        Text("\(i + 1).").font(.body.monospacedDigit().weight(.semibold)).frame(width: 22, alignment: .trailing)
                        VStack(alignment: .leading, spacing: 6) {
                            Text(s.text).fixedSize(horizontal: false, vertical: true)
                            if let b = s.button { Button(b.label, action: b.run).vultiLink() }
                        }
                    }
                }
            }
            Divider()
            VStack(alignment: .leading, spacing: 6) {
                Text(tr("Using it")).font(.headline)
                Text(tr("On a login page, click Vulti in the toolbar or press ⌘⇧L, then {0}: it fills that site's login. Search finds any login; after you sign in somewhere new, it offers to save the login to Vulti.", Bio.name))
                    .fixedSize(horizontal: false, vertical: true)
                    .foregroundStyle(.secondary)
            }
            HStack {
                Spacer()
                Button(tr("Done")) { dismiss() }.keyboardShortcut(.defaultAction)
            }
        }
        .padding(24)
        .frame(width: 520)
        .onAppear {
            #if os(macOS)
            if browser.kind != .safari, ExtensionInstall.updated {
                updated = true
                ExtensionInstall.updated = false
            }
            #endif
        }
    }

    private struct Step {
        let text: String
        var button: (label: String, run: () -> Void)?
    }

    private var steps: [Step] {
        let open = { browser.openExtensions() }
        switch browser.kind {
        case .safari:
            return [
                Step(text: tr("Open Safari's settings, Extensions."), button: (tr("Open Safari Settings"), open)),
                Step(text: tr("Tick Vulti.")),
                Step(text: tr("Allow it on every website: Edit Websites, then Allow for Other Websites. Otherwise Safari asks on each site.")),
                Step(text: tr("Optional: in Safari, choose View, Customize Toolbar to put Vulti where you want it.")),
            ]
        case .chromium:
            return [
                Step(text: tr("Open {0}'s extensions page.", browser.name), button: (tr("Open Extensions"), open)),
                Step(text: tr("Turn on Developer mode (top right of that page).")),
                Step(text: tr("Drag the Vulti Extension folder onto the page, or click Load unpacked and choose it."),
                     button: (tr("Show Folder"), { reveal(firefox: false) })),
                Step(text: tr("Pin Vulti: click the puzzle piece in the toolbar, then the pin beside Vulti.")),
            ]
        case .firefox:
            return [
                Step(text: tr("Open Firefox's This Firefox page."), button: (tr("Open in Firefox"), open)),
                Step(text: tr("Click Load Temporary Add-on, then choose manifest.json in the Vulti Extension (Firefox) folder."),
                     button: (tr("Show File"), { reveal(firefox: true) })),
                Step(text: tr("Firefox removes a temporary add-on when it quits: load it again after a restart.")),
            ]
        }
    }

    private func reveal(firefox: Bool) {
        #if os(macOS)
        ExtensionInstall.reveal(firefox: firefox)
        #endif
    }
}
