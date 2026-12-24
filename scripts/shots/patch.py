def patch(path, pairs):
    s=open(path).read()
    for a,b in pairs:
        assert a in s, (path, a[:70])
        s=s.replace(a,b,1)
    open(path,'w').write(s)

# ---- Mac entry point
p='Mac/VultiMacApp.swift'
s=open(p).read()
a=s.index('        let b = BrowserService(model: model)'); b=s.index('        watchForLock(model)')+len('        watchForLock(model)')
s=s[:a]+'        model.runDemo()'+s[b:]
a=s.index('        activityMonitor = NSEvent.addLocalMonitorForEvents('); b=s.index('        model.runDemo()')
s=s[:a]+'        activityMonitor = 1\n'+s[b:]
a=s.index('    static var info: PlatformInfo {')
s=s[:a]+'''    static var info: PlatformInfo {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("vulti-shot-\\(UUID().uuidString)/mac")
        return PlatformInfo(isMac: true, deviceName: "MacBook Pro", homes: Homes(dir: dir, secrets: MemorySecrets()))
    }
}
'''
s=s.replace("                        model.lock()\n","                        _ = model\n",1)
open(p,'w').write(s)

# ---- Phone entry point
p='Phone/VultiPhoneApp.swift'
s=open(p).read()
assert ".background(ActivityWatcher { model.activity() })" in s
s=s.replace("                .background(ActivityWatcher { model.activity() })","                .background(ActivityWatcher { model.activity() })\n                .onAppear { model.runDemo() }",1)
assert "if p == .background { PhonePlatform.lockInBackground(model) }" in s
s=s.replace("            if p == .background { PhonePlatform.lockInBackground(model) }","            _ = p",1)
s=s.replace("            if p == .active { model.cameToForeground() }","",1)
a=s.index('    static var info: PlatformInfo {'); b=s.index('    /// Lock (sending `bye`)')
s=s[:a]+'''    static var info: PlatformInfo {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("vulti-shot-\\(UUID().uuidString)/phone")
        return PlatformInfo(isMac: false, deviceName: "iPhone", homes: Homes(dir: dir, secrets: MemorySecrets()))
    }

'''+s[b:]
open(p,'w').write(s)

# ---- model
patch('Shared/UI/AppModel.swift', [
 ('''        if Tailcat.isLinked || Iroh.isLinked, TailcatNode.shared == nil { TailcatNode.shared = TailcatNode(secrets: store.secrets) }
        startTailcat()
        let (loaded, quickKey) = await Task.detached {
            let loaded = await Self.loadIdentity(homes)
            #if os(iOS)
            IdentityLoader.share(store.secrets, to: store.quickSecrets)
            #endif
            let qk = QuickKeyLoader.load(store.quickSecrets, create: true)
            for h in homes.all { h.main.moveMembershipAside() }
            return (loaded, qk)
        }.value
        var idKind = KeyStorage.secureEnclave
        if case .ready(let id, let kind) = loaded { self.identity = id; idKind = kind } else { self.identity = nil }
        applyIdentityCheck(loaded)
        self.quickKey = quickKey''',
  '''        let identity: IdentityKeyProvider = SoftwareIdentity()
        let quickKey: QuickKey? = SoftwareQuickKey()
        self.identity = identity
        self.quickKey = quickKey'''),
 ("        keyStorage = idKind == .software || quickKey?.storage != .secureEnclave ? .software : .secureEnclave\n", "        keyStorage = .secureEnclave\n"),
 ("        screen = resting\n        startAutoSync()\n        remindAboutInbox()\n", "        screen = resting\n"),
 ("    func remindAboutInbox() {\n", "    func remindAboutInbox() {\n        if true { return }\n"),
 ("    @Published private(set) var homeColour: HomeColour = .gold\n", "    @Published var demoNav = \"\"\n    @Published private(set) var homeColour: HomeColour = .gold\n"),
 ("            let ok = path.status == .satisfied || !Tailnet.addresses().isEmpty\n", "            let ok = true\n"),
 ("            let ok = path.status == .satisfied\n", "            let ok = true\n"),
])
patch('Shared/UI/AutoSyncModel.swift', [("    func startAutoSync() {\n", "    func startAutoSync() {\n        if true { return }\n")])
patch('Shared/UI/HelpViews.swift', [("                guard !UserDefaults.standard.bool(forKey: key) else { return }\n", "                guard key.isEmpty else { return }\n")])
patch('Shared/UI/VaultViews.swift', [
 ('            .onChange(of: pill) { _, p in if p == .withMe && model.sharedSites == nil { model.loadSharedSites() } }\n',
  '''            .onChange(of: pill) { _, p in if p == .withMe && model.sharedSites == nil { model.loadSharedSites() } }
            .onChange(of: model.demoNav) { _, nav in
                if nav.hasPrefix("go:") { path = [String(nav.dropFirst(3))] }
                else if nav == "list" { path = []; mode = .passwords; folder = "" }
                else if nav == "files" { path = []; mode = .files; folder = "" }
                else if nav.hasPrefix("folder:") { mode = .files; folder = String(nav.dropFirst(7)) }
                else if nav == "settings" { settings = true }
                else if nav == "close" { settings = false; adding = false }
            }
'''),
])

s=open('Shared/UI/AppModel.swift').read()
s='#if os(macOS)\nimport AppKit\n#else\nimport UIKit\n#endif\nimport Network\n'+s
s+='''

// MARK: screenshots (throwaway copy only)

enum DemoShot {
    static let dir = URL(fileURLWithPath: ProcessInfo.processInfo.environment["VULTI_SHOTS"] ?? "/tmp/vulti-shots")
    static func log(_ s: String) { FileHandle.standardError.write((s + "\\n").data(using: .utf8)!) }
    #if os(macOS)
    /// A window grabbed before it has drawn is one flat colour.
    static func blank(_ img: CGImage) -> Bool {
        let r = NSBitmapImageRep(cgImage: img)
        let w = r.pixelsWide, h = r.pixelsHigh
        var first: NSColor?
        for y in stride(from: h / 8, to: h * 7 / 8, by: 6) {
            for x in stride(from: w / 8, to: w * 7 / 8, by: 6) {
                let c = r.colorAt(x: x, y: y)
                if first == nil { first = c } else if c != first { return false }
            }
        }
        return true
    }
    /// False when the main window came out blank: the caller waits and asks again.
    @MainActor static func capture(_ name: String) -> Bool {
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let wins = NSApp.windows.filter { $0.isVisible && $0.frame.width > 200 }
        for (i, w) in wins.enumerated() {
            let kind = w.sheetParent != nil ? "sheet" : "win"
            let url = dir.appendingPathComponent("\\(name)-\\(kind)\\(i).png")
            typealias Fn = @convention(c) (CGRect, UInt32, UInt32, UInt32) -> Unmanaged<CGImage>?
            if let sym = dlsym(UnsafeMutableRawPointer(bitPattern: -2), "CGWindowListCreateImage"),
               let img = unsafeBitCast(sym, to: Fn.self)(.null, 1 << 3, UInt32(w.windowNumber), 1 | (1 << 3))?.takeRetainedValue() {
                if kind == "win", blank(img) { w.contentView?.needsDisplay = true; return false }
                try? NSBitmapImageRep(cgImage: img).representation(using: .png, properties: [:])?.write(to: url)
            }
        }
        return true
    }
    #endif
}

extension AppModel {
    func runDemo() {
        guard demoNav.isEmpty else { return }
        demoNav = "start"
        Task { await demo() }
    }

    private func pause(_ s: Double) async { try? await Task.sleep(nanoseconds: UInt64(s * 1_000_000_000)) }

    private func snap(_ name: String) async {
        #if os(macOS)
        for (mode, look) in [("light", NSAppearance.Name.aqua), ("dark", .darkAqua)] {
            NSApp.appearance = NSAppearance(named: look)
            await pause(1.2)
            var tries = 0
            while !DemoShot.capture("\\(name)-\\(mode)") {
                tries += 1
                if tries == 20 { DemoShot.log("the window stayed blank at \\(name)-\\(mode)"); exit(1) }
                await pause(0.5)
            }
        }
        #else
        let fm = FileManager.default
        try? fm.createDirectory(at: DemoShot.dir, withIntermediateDirectories: true)
        await pause(1.0)
        fm.createFile(atPath: DemoShot.dir.appendingPathComponent("ready-\\(name)").path, contents: Data())
        while !fm.fileExists(atPath: DemoShot.dir.appendingPathComponent("go-\\(name)").path) { await pause(0.2) }
        #endif
    }

    private func demo() async {
        for t in [HelpTopic.howItWorks, .unlocking, .whileLocked, .autofill, .chrome, .importing, .newDevice, .vault, .decoy, .sharing] { UserDefaults.standard.set(true, forKey: "help.done.\\(t.rawValue)"); UserDefaults.standard.set(true, forKey: "help.seen.\\(t.rawValue)") }
        while screen == .loading { await pause(0.1) }
        await pause(0.5)
        #if os(macOS)
        if let w = NSApp.windows.first(where: { $0.isVisible }) {
            w.setFrame(NSRect(x: 80, y: 80, width: 520, height: 720), display: true)
        }
        #endif
        // VULTI_SHOT_COLOUR=violet: the vault's colour, to look over a second vault's screens.
        if let c = ProcessInfo.processInfo.environment["VULTI_SHOT_COLOUR"].flatMap(HomeColour.init(rawValue:)) { setColour(c) }
        await snap("home-novault")
        do {
            let name = "atlas"
            guard let identity, let key = quickKey else { return }
            askCreate()
            await snap("add-setup")
            let id = begin()
            let store = self.store
            let grant = AuthGrant(context: nil)
            let found = try store.find(name: name, key: key.provider(grant))
            let server = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: nil)
            let port = try await server.start()
            let locator = FixedHosts(hosts: [("loop", .hostPort(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: port)!))])
            let scannedQR = OneShot<String>()
            var hooks = SetupHostHooks()
            hooks.progress = joinHook(id)
            hooks.showQR = { slot, qr in
                Task { @MainActor in
                    self.show(.showQR(title: "Scan with your other device", qr: qr), id)
                    await self.snap("setup-qr")
                    scannedQR.resolve(qr)
                }
            }
            hooks.paired = { _ in
                Task { @MainActor in self.show(.working(title: "Creating vault", hint: nil, done: false), id) }
            }
            let other = isMac ? "iPhone" : "MacBook Pro"
            let guest = Task.detached {
                let dir = FileManager.default.temporaryDirectory.appendingPathComponent("vulti-shot-\\(UUID().uuidString)")
                let gstore = VaultStore(dir: dir, secrets: MemorySecrets())
                let gkey = SoftwareQuickKey()
                let scanned = try splitQr(text: try await scannedQR.wait())
                let f = try gstore.find(name: scanned.vaultName, key: gkey.provider(AuthGrant(context: nil)))
                let r = try await SetupGuest.run(qr: scanned.qr, name: scanned.vaultName, slot: f.slot,
                                                 decoySlot: f.decoySlot, deviceName: other,
                                                 identity: SoftwareIdentity(), locator: locator, hooks: SetupGuestHooks())
                try gstore.saveSetup(r.stored, decoy: r.decoy)
            }
            let r = try await SetupHost.run(server: server, identity: identity, store: store, name: name, slot: found.slot,
                                            decoySlot: found.decoySlot, deviceName: platform.deviceName, devices: 2, hooks: hooks)
            try await guest.value
            adoptFirstVault(r.stored, in: store)
            server.stop()
            try await enterUnlocked(r.stored, r.unlocked, outcome: nil, grant: grant, id)
            DemoShot.log("unlocked")
            if let k = r.emergency {
                setupKey = k
                setupPicture = r.picture
                checkStored = r.stored
                screen = .emergencyForm(setup: true)
                await snap("key-form")
                makeSetupKey(.picture)
                for _ in 0..<50 where screen != .emergencyPicture { await pause(0.2) }
                guard screen == .emergencyPicture else { DemoShot.log("demo failed: no picture key screen"); exit(1) }
                await snap("key-picture")
                hideInGallery(0)
                for _ in 0..<150 where keyPicture == nil { await pause(0.2) }
                guard keyPicture != nil else { DemoShot.log("demo failed: no picture made"); exit(1) }
                await snap("key-made")
                keySavedElsewhere()
            }
            guard let device else { return }
            let day: UInt64 = 86_400
            let now = VaultOps.now()
            let unit: UInt64 = now > 100_000_000_000 ? 1000 : 1
            func ago(_ days: UInt64) -> UInt64 { now - days * day * unit }
            func totp(_ issuer: String) throws -> Totp { try totpFromSecret(secret: "JBSWY3DPEHPK3PXP", issuer: issuer, account: "alex") }
            let bank = EntryList.new(site: "northfieldbank.example", username: "alex.morgan", password: "RibbonWalnutCobalt271!", totp: try totp("Northfield Bank"), now: ago(40))
            let logins = [
                EntryList.new(site: "airbnb.com", username: "alex@morgan.example", password: "JuniperSaddlePrism604?", now: ago(200)),
                EntryList.new(site: "amazon.com", username: "alex@morgan.example", password: "TunnelOrchidPepper118#", totp: try totp("Amazon"), now: ago(90)),
                EntryList.new(site: "amazon.com", username: "family@morgan.example", password: "MeadowCopperSignal530!", now: ago(60)),
                EntryList.new(site: "apple.com", username: "alex@morgan.example", password: "GlacierEmberQuartz907&", totp: try totp("Apple"), now: ago(120)),
                EntryList.new(site: "booking.com", username: "alex@morgan.example", password: "summer2019", now: ago(900)),
                EntryList.new(site: "dropbox.com", username: "alex@morgan.example", password: "WalrusTimberOpal352*", now: ago(300)),
                EntryList.new(site: "fastmail.com", username: "alex@morgan.example", password: "CometVelvetMarble846!", totp: try totp("Fastmail"), now: ago(30)),
                EntryList.new(site: "github.com", username: "alexmorgan", password: "HarborVioletAnchor725@", totp: try totp("GitHub"), now: ago(15)),
                EntryList.new(site: "hmrc.example", username: "alex.morgan", password: "LanternPebbleCrane463%", now: ago(500)),
                EntryList.new(site: "linkedin.com", username: "alex@morgan.example", password: "morgan1987", now: ago(700)),
                EntryList.new(site: "netflix.com", username: "family@morgan.example", password: "CopperMeadowSignal219!", now: ago(250)),
                bank,
                EntryList.new(site: "paypal.com", username: "alex@morgan.example", password: "OrchardFalconDelta638$", totp: try totp("PayPal"), now: ago(75)),
                EntryList.new(site: "proton.me", username: "alex.morgan", password: "FableEmberGlacier194?", now: ago(10)),
                EntryList.new(site: "spotify.com", username: "family@morgan.example", password: "VelvetMarbleComet582!", now: ago(410)),
                EntryList.new(site: "steampowered.com", username: "amorgan", password: "morgan1987", now: ago(650)),
                EntryList.new(site: "trainline.example", username: "alex@morgan.example", password: "PrismSaddleJuniper377&", now: ago(20)),
                EntryList.new(site: "wikipedia.org", username: "AlexMorgan", password: "QuartzRidgeTimber841#", now: ago(5)),
            ]
            let k = Items.kinds.map(\\.kind)
            let card = Items.new(kind: k[0], title: "Northfield debit", fields: ["cardholder": "ALEX MORGAN", "number": "4000 1234 5678 9010", "expiry": "08/29", "cvv": "123"], notes: "")
            let items = [
                card,
                Items.new(kind: k[1], title: "Passport", fields: ["document": "Passport", "name": "Alex Morgan", "number": "X1234567", "issuer": "United Kingdom", "expires": "2033-05-14"], notes: ""),
                Items.new(kind: k[2], title: "Home Wi-Fi", fields: ["ssid": "Morgan-5G", "password": "MapleHarborLantern55"], notes: ""),
                Items.new(kind: k[3], title: "Alarm code", fields: [:], notes: "Front panel: 4 digits, then Away."),
            ]
            try await device.saveAll(logins + items)
            for e in logins where ["netflix.com", "spotify.com", "wikipedia.org"].contains(e.host) { try await device.setDecoy(e.id, true) }
            let pdf = Data("%PDF-1.4 sample".utf8) + Data(count: 240_000)
            try await device.addFile(pdf, name: "passport-scan.pdf", mime: "application/pdf", label: "Passport scan", notes: "", folder: "Travel")
            try await device.addFile(pdf + pdf, name: "insurance-2026.pdf", mime: "application/pdf", label: "Travel insurance", notes: "", folder: "Travel")
            try await device.addFile(pdf, name: "lease.pdf", mime: "application/pdf", label: "Lease agreement", notes: "", folder: "Home")
            try await device.addFile(pdf + pdf + pdf, name: "boiler-manual.pdf", mime: "application/pdf", label: "Boiler manual", notes: "", folder: "Home")
            try await device.addFile(Data(count: 96_000), name: "tax-return-2025.pdf", mime: "application/pdf", label: "Tax return 2025", notes: "", folder: "Tax")
            try await device.addFile(Data(count: 4_200), name: "recovery-codes.txt", mime: "text/plain", label: "Recovery codes", notes: "")
            DemoShot.log("saved")
            await pause(2.0)
            await snap("list")
            demoNav = "go:" + bank.id
            await snap("detail")
            demoNav = "go:" + card.id
            await snap("card")
            demoNav = "go:site:amazon.com"
            await snap("site")
            demoNav = "go:" + HealthPage.route
            await snap("health")
            demoNav = "files"
            await snap("files")
            demoNav = "folder:Travel"
            await snap("folder")
            demoNav = "list"
            await pause(0.8)
            demoNav = "settings"
            await snap("settings")
            demoNav = "close"
            await pause(1.0)
            lock()
            await pause(1.0)
            await snap("locked")
            let gh = Totp(secret: "JBSWY3DPEHPK3PXP", issuer: "GitHub", account: "alexmorgan", digits: 6, period: 30, algorithm: .sha1, piece: 0, alone: true, fixed: false)
            codeAsk = CodeAsk(id: UUID(), host: "github.com", username: "alexmorgan", theirs: gh, at: Date())
            await pause(1.0)
            codeAsk?.code = gh
            await snap("code")
            codeAsk = nil
            await pause(1.0)
            askUnlock()
            await snap("vault-name")
        } catch {
            DemoShot.log("demo failed: \\(error)")
        }
        DemoShot.log("demo done")
        #if os(macOS)
        NSApp.terminate(nil)
        #else
        FileManager.default.createFile(atPath: DemoShot.dir.appendingPathComponent("done").path, contents: Data())
        #endif
    }
}
'''
open('Shared/UI/AppModel.swift','w').write(s)

patch('Shared/UI/VaultViews.swift', [("                if Iroh.isLinked {\n", "                if false && Iroh.isLinked {\n")])
