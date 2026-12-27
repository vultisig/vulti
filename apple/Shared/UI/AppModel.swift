// UI state for the whole app, the same on Mac and iPhone (docs/APP-UI.md).
// Protocol and vault work runs in the UI-free engines in Shared/Core, off
// the main thread; every published property changes on the main actor.
import Combine
import Foundation
import Network
import UniformTypeIdentifiers
#if os(iOS)
import UIKit
#endif

/// What the app knows about the platform it runs on.
struct PlatformInfo {
    let isMac: Bool
    /// Sent to the other device as `name`.
    let deviceName: String
    /// The device's homes (docs/SPEC.md 6.37): one or two, each with its store.
    let homes: Homes
    /// iPhone: its paired watch.
    var watch: WatchPort? = nil
}

/// A login to put into the Add form (from "None found", or from the browser).
struct AddDraft: Identifiable, Equatable {
    let id = UUID()
    var site: String
    var username = ""
    var password = ""
    /// A one-time code from an otpauth:// setup link, for a new login; for a
    /// locked Edit, the login's own code, kept as it is.
    var totp: Totp?
    /// Locked Edit of a found login: username, password and notes can change.
    var editing = false
    /// A locked Edit's current notes.
    var notes = ""
    /// A locked Edit of a login from the shared logins: it goes to their owner.
    var shared = false
    /// The page the browser saved on, for the form's Login page field.
    var loginPage = ""
}

/// An otpauth:// setup link, waiting for the person to pick the login it
/// belongs to (or make a new one).
struct CodeDraft: Identifiable {
    let id = UUID()
    let totp: Totp
}

/// A password CSV or an app's export, planned and waiting for Import on
/// the sheet.
struct ImportDraft: Identifiable {
    let id = UUID()
    /// The CSV, to be trashed after the import; nil for an app exchange.
    let file: URL?
    /// "Passwords.csv" or the exporting app's name.
    let source: String
    let plan: ImportPlan
}

/// A picked file waiting in the add form (docs/APP-UI.md "Files").
struct FileDraft: Identifiable {
    let id = UUID()
    let name: String
    let mime: String
    let data: Data
    /// From a dropped folder: where it sat under it ("Taxes/2025"); "" otherwise.
    var folder: String = ""
}

enum GetOutcome: Equatable {
    case found([FoundLogin])
    case none
}

@MainActor
final class AppModel: ObservableObject {
    enum Screen: Equatable {
        case loading
        /// The vault-name field: for an unlock, or for Add vault (a device
        /// with no vault; the name typed twice).
        case vaultName(create: Bool)
        /// Unlock found no vault under the typed name on this device.
        case noSuchVault(name: String)
        /// Setup QR for guest slot 2 or 3.
        case setupQR(slot: UInt8, qr: String)
        /// A QR with what to scan it with (Add device).
        case showQR(title: String, qr: String)
        /// A spinner (or a tick when `done`), a title and an optional hint.
        case working(title: String, hint: String?, done: Bool)
        /// The camera.
        case scanning
        /// A one-device vault's unlock: choose the picture key (SPEC.md
        /// 6.27). Its code is the backup, behind "Lost your key?".
        case keyOpen
        /// This device shows the unlock QR.
        case hosting(qr: String)
        /// Guest: "Unlock with <name>?" while biometrics run.
        case approve(name: String)
        /// A cross with one line saying why, and Done.
        case failed(String)
        /// A tick with a title and one line, and Done (after a rename).
        case finished(title: String, hint: String)
        /// Owner: the share QR, "Scan with their phone".
        case sharing(qr: String)
        /// Owner: a phone that is not a member scanned: "Share with <name>?".
        case shareAsk(name: String)
        /// A scanned device's key changed: "<name> will refresh its key",
        /// Continue / Cancel.
        case refreshAsk(name: String)
        /// Add device, with a watch paired: a phone or computer, or the watch.
        case addDeviceChoice
        /// Setup with a watch: it is not added yet, and why not.
        case addWatch(why: String?)
        /// Setup with a watch: a spare picture key, for a lost phone.
        case spareKey
        /// A one-device vault that needs its code: the watch did not answer
        /// (`name`: ask it again), or this can only be done with the code.
        case codeOpen(title: String, hint: String, name: String?)
        /// The emergency key just made (EmergencyModel.swift).
        case emergencyKey(qr: String)
        /// The emergency key just made, as a picture (`keyPicture`).
        case emergencyPicture
        /// Another device made the picture key first: "Picture key made on
        /// <device>", with Done or Check key (`PictureKeyLink`).
        case pictureMadeOn(String)
        /// A guest's connection closed before any picture was made here: "No
        /// picture was made here" and where to make it, with Done.
        case noPictureHere(hint: String)
        /// A scanned emergency key: its passphrase and the vault name. Nil:
        /// a chosen picture (`pictureKey`), only the vault name.
        case emergencyOpen(text: String?)
        /// Picture or QR code (and its passphrase). `setup`: Save your
        /// emergency key after a two-device setup (Make key); otherwise
        /// Export emergency key from the list's banner.
        case emergencyForm(setup: Bool)
        /// Check your emergency key (two-device vaults). `text`: a scanned
        /// QR code, waiting for its passphrase.
        case checkKey(text: String?)
        /// The camera, for the check.
        case checkScan
        /// One-device setup, after the keys: Back up your vault.
        case keepBackup
        /// One-device setup, last: Add a second device.
        case secondDevice
        /// A key opened on a device with no vault of that name: restore it
        /// from a backup and the other key (`restoring`).
        case restoreOffer
        case locked
        case unlocked
    }

    @Published var screen: Screen = .loading {
        didSet {
            if screen == .locked || screen == .unlocked { join = nil; shareSend = nil }
            screenFelt(from: oldValue)
            // (+): the new home is kept with its vault, or goes when the run ends without one.
            if screen == .locked || screen == .unlocked, oldValue != screen { settleNewHome() }
        }
    }
    /// Setup and Add device: who has joined, for the three-dot picture.
    /// Each device that joins is felt; the run complete, more so.
    @Published var join: JoinProgress? {
        didSet {
            guard let join else { return }
            if join.complete && oldValue?.complete != true { Haptics.success() }
            else if join.joined.count > (oldValue?.joined.count ?? 0) { Haptics.tap() }
        }
    }
    /// Share with a phone: where that phone has got to, for the share picture.
    @Published var shareSend: ShareSending?
    @Published private(set) var contents = VaultContents(entries: [], pending: [], accepted: 0, dropped: 0) {
        // Once per change, not per list row: with a big vault each is a pass over every entry.
        didSet {
            idSets = (shared: ShareOps.ids(contents), decoy: Set(contents.decoy?.shown ?? []))
            shareable = shareableKinds(entries: contents.entries)
            folded = Self.fold(contents.entries)
            contentsVersion &+= 1
            autoBackupIfChanged()
            sendCosignPieces()
            adoptGrants()
        }
    }
    /// Counts changes of `contents`: what the list keys its sorted rows by.
    private(set) var contentsVersion = 0
    /// The shared and the decoy entry ids of `contents` (`sharedIds`, `decoyIds`).
    private(set) var idSets: (shared: Set<String>, decoy: Set<String>) = ([], [])
    /// Entry id -> its kind, for every entry of `contents` that can be
    /// shared (`shareableKinds`); one that is absent gets no Share control.
    private(set) var shareable: [String: String] = [:]
    /// Passkeys shown with their login (`passkeyFolds`): the ids of the
    /// passkey entries the lists leave out, and each login's passkey entries.
    private(set) var folded: (hidden: Set<String>, of: [String: [Entry]]) = ([], [:])
    /// The entries the lists show: all but a passkey shown with its login.
    var listed: [Entry] { folded.hidden.isEmpty ? contents.entries : contents.entries.filter { !folded.hidden.contains($0.id) } }
    private static func fold(_ entries: [Entry]) -> (hidden: Set<String>, of: [String: [Entry]]) {
        // Most vaults hold no passkey: nothing to ask the core then.
        guard entries.contains(where: { $0.passkey != nil && !$0.deleted }) else { return ([], [:]) }
        let folds = passkeyFolds(entries: entries)
        let byId = Dictionary(entries.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        var of: [String: [Entry]] = [:]
        for f in folds { if let e = byId[f.passkey] { of[f.login, default: []].append(e) } }
        return (Set(folds.map(\.passkey)), of)
    }
    /// Blob ids of files that have not reached this device yet.
    @Published private(set) var missingBlobs: Set<String> = []
    /// A quick-store rebuild has been running for over a second: the first
    /// one after an import asks the device key for every new site. The list
    /// shows a spinner meanwhile.
    @Published private(set) var quickBuilding = false
    private var quickBuildingSince: Date?
    /// A file to show the add form for.
    @Published var fileDraft: FileDraft?
    /// A password CSV to show the import sheet for.
    @Published var importDraft: ImportDraft?
    /// An app exchange that arrived while locked (its token only).
    private var pendingExchange: UUID?
    /// A token is good once; the system may deliver it twice.
    private var lastExchange: UUID?
    /// An otpauth:// setup link that arrived while locked. Memory only.
    private var pendingCode: Totp?
    /// Files opened with or dropped on Vulti while it was locked. Memory only.
    private var pendingFiles: [FileDraft] = []
    @Published var codeDraft: CodeDraft?
    @Published private(set) var linkedTo: String?
    /// Just unlocked with another device: the logins come with the first sync.
    @Published private(set) var loadingVault = false
    /// Getting the vault's records from the linked device: the progress bar.
    @Published private(set) var fetching: UnlockedDevice.Fetching?
    /// Records or files are going over a link (`UnlockedDevice.syncing`): looked at on every
    /// change of the device's state and every 10 s; holds the screen on and auto-lock off.
    @Published private(set) var syncing = false
    /// Share with a phone is running, from its code to its end.
    var hostingShare = false

    /// In the middle of something another device may be part of: a pair
    /// (unlock or setup code, Add device, a second device), a share, a code
    /// ask, or a sync moving data. Leaving the app (to paste a code in
    /// another one, say) neither locks nor cancels it, and auto-lock waits
    /// until it is over.
    var midFlow: Bool {
        if hostingShare || syncing || codeAsk != nil || memberAsk != nil { return true }
        switch screen {
        case .setupQR, .showQR, .working, .hosting, .approve, .sharing, .shareAsk, .refreshAsk, .secondDevice, .addWatch, .spareKey: return true
        default: return false
        }
    }
    @Published private(set) var lastSync: Date?
    @Published private(set) var keyStorage: KeyStorage = .secureEnclave
    @Published private(set) var deviceId: UInt8 = 0
    /// The unlocked vault's name.
    @Published private(set) var vaultName = ""
    /// This device has a main vault, so Get and Add work while locked.
    @Published var hasVault = false {
        didSet { mainOneDevice = hasVault && store.vaultIsOneDevice }
    }
    /// The main vault is on this device alone (docs/SPEC.md 6.27): Unlock
    /// reads its code or its key.
    @Published private(set) var mainOneDevice = false
    /// Known to hold no vault (`VaultStore.hasNoVault`): the locked home
    /// shows only Scan and Add vault.
    @Published var noVault = false
    /// Slots from before homes could not be moved in (`Homes.storageUnread`):
    /// the locked home says so and offers nothing else.
    @Published var storageUnread = false
    @Published private(set) var onWifi = true
    /// One line under the locked home after a locked Add.
    @Published var notice: String?
    /// The launch self-check (`applyIdentityCheck`): this device's key is
    /// gone, or is not the one its other devices pinned. Shown on every screen.
    @Published private(set) var identityProblem: String?
    /// The key is gone (`IdentityLoad.lost`): the line offers Make a new key.
    @Published private(set) var identityLost = false
    /// Saves made while locked that have not joined their vault yet: the
    /// locked home's label. A count only, read without any key.
    @Published private(set) var unsyncedCount = 0
    /// "2 changes from your other devices" on the locked home (SPEC.md 6.26): counted by an unlocked device; none while unlocked.
    @Published private(set) var newsCount = 0
    /// What those changes are, and what was used there: how many notes this device keeps for the list (no key).
    @Published private(set) var newsNotes = 0
    /// Records from the other devices wait here for the unlock (the inbox log), with no count or list for them.
    /// The Inbox, while its sheet is open (docs/APP-UI.md "Inbox"). Memory only.
    @Published var inboxList: InboxList?
    /// The devices and people a session is open with right now (`Connections`).
    @Published private(set) var connections: [Connections.Peer] = []
    /// The devices this one keeps trying and has no session with, and what became of the last try.
    @Published private(set) var connectionsWaiting: [Connections.Waiting] = []
    /// While the Inbox is open: the saves still waiting (no key), so rows go as they reach the vault;
    /// nil until the first look after it opened.
    @Published private(set) var inboxRefs: Set<String>?
    /// And how many notes from the other devices there were when it opened: more since are counted.
    private(set) var inboxNewsAtOpen = 0
    private var connectionsWatch: UUID?
    /// An Add form to show (prefilled).
    @Published var draft: AddDraft?
    @Published var error: String? {
        didSet { if error != nil && error != oldValue { Haptics.error() } }
    }
    // Sharing (SharingModel.swift).
    /// This device is a member: whose shared logins it holds.
    @Published var membership: Membership?
    /// The unlocked vault's "with me" list (`loadSharedSites`).
    @Published var sharedSites: [String]?
    /// There is no package to list: one taken before packages were kept.
    @Published var sharedSitesMissing = false
    /// Mac account, not a member: packages other accounts offer it.
    @Published var shareOffers: [SharedFolder.Offer] = []
    /// Mac owner: the other accounts that could be shared with.
    @Published var shareAccounts: [SharedFolder.Card] = []
    /// Mac: this account's side of the shared folder.
    var macMember: MacMember?
    /// The owner's answer to "Share with <name>?".
    var shareAnswer: OneShot<Bool>?
    var refreshAnswer: OneShot<Bool>?
    // Co-signers (CosignerModel.swift).
    /// iPhone: its watch as a co-signer; nil on a Mac.
    var cosign: CosignPhone?
    /// Counts what the Co-signers page shows changing.
    @Published var cosignVersion = 0
    /// The app is in front: the watch is asked only then (a message from it can wake this app in the background).
    var cosignFront = false
    /// The watch's 2FA pieces going out: one at a time, the newest contents last.
    var cosignPieces: Task<Void, Never>?
    /// The run that adds a co-signer, and whether it waits for the watch's answer.
    var cosignFlow: Int?
    var addingToWatch = false
    /// Setup on phone + watch + code, until its last step of its own.
    var setupWatch = false
    /// Its spare picture key, until it is made or passed over.
    var watchSpare: HiddenPicture?
    /// Offers answered with Not now (this run only).
    var offersPutOff: Set<String> = []
    /// Password health of the unlocked vault (HealthViews.swift). Never stored.
    lazy var health = HealthModel(model: self)
    /// Opened with the emergency key: its share, in memory until lock
    /// (EmergencyModel.swift).
    var emergencyShare: KeyShare?
    /// Export emergency key as a picture: the picture shown, the key just
    /// hidden in it. Nil while the picture is being chosen.
    @Published var keyPicture: KeyPicture?
    /// The picture key whose picture is being chosen or shown.
    @Published var pictureToHide: HiddenPicture?
    /// An export or a two-device setup with a picture key: the live link to
    /// the other devices, which holds `K` (docs/APP-PROTOCOL.md "The picture
    /// on every device"). Ended with the key screens.
    var pictureLink: PictureKeyLink?
    /// Not every device has the picture yet (APP-PROTOCOL.md "The picture
    /// on every device"): the key screen has no Done or Check key, since
    /// leaving closes the connections the picture is going over.
    var keyWaiting: Bool { pictureLink.map { !$0.settled } ?? false }
    /// Another device made the picture key first (this one dropped `K`): its
    /// name, for "Picture key made on" and the check, which reads a picture.
    @Published var pictureMadeOn: String?
    /// The picture shown (`keyPicture`) was made on this device and sent
    /// here: "Made on <device>", and no Choose another picture. Live only.
    @Published var pictureFrom: String?
    /// Waiting for that picture: "Receiving the picture".
    @Published var receivingPicture = false
    /// A two-device export's guest: the check its run ends with once the
    /// picture is made here.
    var checkIfMadeHere: EmergencyCheck?
    /// Hiding the key in the chosen picture (seconds), and why the last
    /// picture was refused.
    @Published var hidingPicture = false
    @Published var pictureError: String?
    /// A chosen picture that holds a key, waiting for the vault name.
    var pictureKey: EmergencyKey?
    @Published var openedWithEmergency = false
    /// Two-device setup: the emergency key's share, in memory until the key
    /// screens end or the vault locks. Never saved.
    var setupKey: KeyShare?
    /// The key screens end with the check (two-device vaults): what the key
    /// read back must match. Nil: they end with Done.
    @Published var keyCheck: EmergencyCheck?
    /// The vault whose "key not checked" flag a passing check clears.
    var checkStored: StoredVault?
    /// The QR code on screen, for Show key again.
    var shownKeyQR: String?
    /// An export a device did not confirm (`EmergencyMade.notConfirmedLine`):
    /// the line under the key's title, while its screens last.
    @Published var keyNotConfirmed: String?
    /// Why the last check failed, on the check screen.
    @Published var checkError: String?
    /// The unlocked vault's emergency key is not checked yet (the list's
    /// banner).
    @Published var keyUnsaved = false
    /// Recent (docs/APP-UI.md "Long lists"): entry id to when it was
    /// opened on this device, for the open vault.
    @Published var recentUsed: [String: UInt64] = [:]
    /// Each opened entry's last use before this open (0: none known), for
    /// the detail's "Last used" (docs/APP-UI.md "Entry detail").
    @Published var usedBefore: [String: UInt64] = [:]
    /// The unlocked vault has two devices (docs/SPEC.md 6.21).
    @Published private(set) var twoDeviceVault = false
    /// The unlocked vault is on this device alone, with a code and a key (6.27).
    @Published private(set) var oneDeviceVault = false
    /// Setup (one device, or two), Make a new code and key, a restore: the picture
    /// key, in memory until the key screens end or the vault locks. Never
    /// saved. One device: share 5 sealed under it, for the code.
    var setupPicture: HiddenPicture?
    var setupSealedSpare: Data?
    /// One-device setup: which of its key screens is on.
    @Published var oneStep: OneKeyStep?
    /// One-device setup: the vault made but not saved, until the code and the key are
    /// checked, and the user check that made it.
    var pendingAlone: (SetupHost.Alone, AuthGrant)?
    /// Make a new code and key (one-device vault): the vault and its new share (nil in
    /// the decoy vault), saved only once the new code and key are checked.
    var pendingKeys: (stored: StoredVault, share: KeyShare?)?
    /// Make a new code and key: the key's share that opens the vault again
    /// after the commit (docs/APP-PROTOCOL.md "Ending unlocked"): the new
    /// code's, or in the decoy vault the key it was opened with.
    var newKeysReopen: KeyShare?
    /// The co-signer those new keys leave out.
    var pendingRemoval: UInt8?
    /// What asked for the code (`needsCode`): it goes on once the code opens the vault.
    var afterCode: ((AppModel) -> Void)?
    /// Removed in the decoy vault, which saves nothing: not listed there again.
    var decoyRemoved: Set<UInt8> = []
    /// One-device key screens: what the keys read back must match, and in
    /// the decoy vault the epoch its code and key show (they hold shares of nothing).
    var oneCheck: EmergencyCheck?
    var oneDecoyEpoch: UInt32 = 0
    /// One-device vaults: Not now on the backup line, for this unlock (the
    /// open vault it was pressed in).
    @Published var backupNotNow: ObjectIdentifier?
    /// Automatic backup (`BackupViews`): the last write failed; the wait
    /// before a write; a write going on, and a change that came during it.
    @Published var autoBackupFailed = false
    var autoBackupWait: Task<Void, Never>?
    var autoBackupWriting = false
    var autoBackupAgain = false
    /// Restore on a new device: the name and first key, then the backup.
    @Published var restoring: RestoreRead?
    /// Replace device on a two-device vault's lost-device card: the lost
    /// device, while the emergency key is read (EmergencyModel.swift).
    @Published var replacing: ReplaceRead?
    /// Restore on a new device, read and resharing done: saved once both
    /// new keys are checked.
    var pendingRestore: (prepared: RestoreOnNewDevice.Prepared, grant: AuthGrant, backup: URL)?
    /// Idle this long, an unlocked vault locks: the same on every device, with no setting.
    static let autoLockAfter: TimeInterval = 15 * 60

    let platform: PlatformInfo
    var isMac: Bool { platform.isMac }
    var homes: Homes { platform.homes }
    /// The home in front (docs/APP-PROTOCOL.md "The home in front, and one
    /// open vault"): everything the model does is in it. During (+) it is
    /// the new home, before that one is kept.
    @Published private(set) var home: Home
    /// The colour of the home in front: the app's colour.
    @Published private(set) var homeColour: HomeColour = .gold
    /// The other home, as the locked home shows it: half hidden, in its
    /// colour, with its Inbox number. Nil with one home.
    struct OtherHome: Equatable {
        let number: Int
        let colour: HomeColour
        var inbox = 0
    }
    @Published private(set) var otherHome: OtherHome?
    /// "Pick a colour for this vault": the home just added.
    @Published var pickingColour = false
    var store: VaultStore { home.store }
    let auth = CountingAuthenticator(DeviceOwnerAuthenticator())
    /// Requests from outside the screen that wait on a user check now (the
    /// browser's, `BrowserModel`): each holds the home in front.
    var frontHolds = 0
    /// Something belongs to the home in front and is not over: a flow or a
    /// setup on screen, a user check, the colour picker, a new home not yet
    /// settled, a request from outside waiting on its check. The front does
    /// not change meanwhile: not by a tap on the other logo, not by a scan
    /// that names the other vault, not by the browser's `front` ("busy").
    var frontBusy: Bool {
        frontHolds > 0 || auth.inProgress || homes.heldOutside || pickingColour || afterColour != nil || addingHome
            || !(screen == .locked || screen == .unlocked) || checkingKey || hostingShare || fetching != nil
    }
    var identity: IdentityKeyProvider?
    /// The quick tier of the home in front; `quicks` has every home's.
    var quick: QuickTier?
    private(set) var quicks: [Int: QuickTier] = [:]
    var quickKey: QuickKey?
    /// The unlocked vault. Nothing about any vault is held while locked.
    var stored: StoredVault?
    var device: UnlockedDevice?


    #if os(macOS)
    // MARK: agent (docs/SPEC.md 6.22)

    /// The agent asks which logins it may change: the access sheet.
    @Published var agentAsk: AgentAsk?
    /// The sheet's answer, awaited by `askAgent`.
    private var agentAnswer: CheckedContinuation<AgentChoice?, Never>?
    /// While an agent may change passwords: the banner over the list.
    @Published var agentGrant: AgentGrantShown?
    /// The agent's rotations (AgentService). A lock pauses its grant.
    var agent: AgentRotations?

    struct AgentGrantShown: Equatable {
        let until: Date
        let count: Int
    }

    /// Shows the access sheet and waits for the user. One ask at a time;
    /// nil when locked, already asking, or cancelled.
    func askAgent(_ ask: AgentAsk) async -> AgentChoice? {
        guard isUnlocked, agentAsk == nil else { return nil }
        return await withCheckedContinuation { c in
            agentAnswer = c
            agentAsk = ask
        }
    }

    /// The sheet's Allow (a choice) or Cancel (nil).
    func answerAgent(_ choice: AgentChoice?) {
        agentAsk = nil
        let c = agentAnswer
        agentAnswer = nil
        c?.resume(returning: choice)
    }

    /// The unlocked vault the agent works on.
    func agentSession() -> VaultSession? { device?.session }

    /// The banner's End.
    func endAgent() {
        agentGrant = nil
        if let agent { Task { await agent.end() } }
    }
    #endif

    /// "site · username · 2FA": another device of the vault did a Get for a
    /// login whose code needs two devices; Show code here joins this
    /// device's piece with the one it sent (SPEC.md 6.23).
    struct CodeAsk: Identifiable, Equatable {
        let id: UUID
        let host: String
        let username: String
        let theirs: Totp
        let at: Date
        var code: Totp? = nil
        var failed = false
        /// The piece's id on the wire, and whether the device that sent it
        /// has a code field waiting: then Share sends the code made here
        /// back to it (`code_piece_code`).
        var wireId: String? = nil
        var back = false
        /// The mark of the vault it is of: its home's colour is the
        /// sheet's, and its home's piece makes the code. nil: not said.
        var mark: String? = nil
    }
    /// Shown, or set aside (Done, swiped away, replaced by another
    /// login's ask): the devices that sent it stop sending it.
    @Published var codeAsk: CodeAsk? {
        didSet {
            guard let old = oldValue else { return }
            if old.id == codeAsk?.id {
                if codeAsk?.code != nil && old.code == nil { Haptics.success() }
                if codeAsk?.failed == true && !old.failed { Haptics.error() }
            }
            let sameLogin = codeAsk.map { $0.host == old.host && $0.username == old.username } ?? false
            if !sameLogin || (codeAsk?.code != nil && old.code == nil) {
                CodePieces.shared.shown(host: old.host, username: old.username, mark: old.mark)
            }
        }
    }
    /// A login to open in the list (Save 2FA code from the browser): the
    /// vault view shows its detail and clears this.
    @Published var openEntry: String?

    /// "<member> asks for the 2FA code" (SPEC.md 6.30), on an owner device:
    /// the oldest ask waiting here, and where its Send code got to.
    struct MemberAsk: Identifiable, Equatable {
        enum Phase: Equatable { case waiting, sending, otherDevice, noCode }
        var ask: CodeAsks.Pending
        var phase: Phase = .waiting
        var id: String { ask.id }
    }
    @Published var memberAsk: MemberAsk?

    /// The screen stays on (iPhone; docs/APP-UI.md "Screen stays on"): from
    /// start to finish of anything where the user may be at another device
    /// (unlock, setup, Add device, sharing, emergency key, the two-device
    /// and member code asks). Never on the home, the list, Settings or a
    /// detail: there the phone sleeps as set.
    var keepsAwake: Bool {
        if codeAsk != nil || memberAsk != nil || loginAsk != nil || lockedAsk?.checking == true { return true }
        // Signing for another device: an allowance ends when the phone locks.
        if sshAsk != nil || !sshAllowances.isEmpty { return true }
        // A sync moving data, either way (a new device's first download, or this phone serving it):
        // the app going to the background locks, and the lock ends the sync.
        if syncing || fetching != nil { return true }
        switch screen {
        case .vaultName, .setupQR, .showQR, .working, .scanning, .hosting, .approve, .sharing, .shareAsk, .refreshAsk,
             .emergencyKey, .emergencyPicture, .pictureMadeOn, .emergencyForm, .checkKey, .checkScan, .secondDevice, .addDeviceChoice, .addWatch, .spareKey, .codeOpen:
            return true
        default:
            return false
        }
    }
    /// "<bot> wants 3 logins" (SPEC.md 6.33): the oldest ask waiting here,
    /// and where its Allow got to. On a locked device only once reviewed.
    struct LoginAskShown: Identifiable, Equatable {
        enum Phase: Equatable { case waiting, allowing }
        var ask: LoginAsks.Pending
        var phase: Phase = .waiting
        /// Opened by Review on a locked device: Allow needs no second check.
        var locked = false
        /// Locked: how many more it asks for that only an unlock gives.
        var needUnlock = 0
        var id: String { ask.id }
    }
    @Published var loginAsk: LoginAskShown?

    /// The same on a locked device, before the user check: that a bot asks,
    /// and no more. Review opens `loginAsk`.
    struct LockedAskShown: Identifiable, Equatable {
        var ask: LoginAsks.LockedAsk
        var checking = false
        /// Nothing it asks for is in quick access.
        var needsUnlock = false
        var id: String { ask.id }
    }
    @Published var lockedAsk: LockedAskShown?
    /// Over the locked home only: not in the middle of an unlock or a form.
    var lockedAskShown: LockedAskShown? { device == nil && screen == .locked ? lockedAsk : nil }
    /// Bots' grants changed (a member's page reads `LoginAsks.shared`).
    @Published var loginGrants = 0

    /// A member's own asks changed (the Get card's Ask for code reads `CodeAsks.shared`).
    @Published var memberAsks = 0
    /// Asks closed here after this device sent its piece: not shown again.
    private var setAsideAsks: Set<String> = []

    /// Over any screen. A new ask for another login replaces the one open.
    private func codeArrived(_ p: CodePieces.Piece) {
        if codeAsk.map({ $0.host != p.host || $0.username != p.username }) ?? true { Haptics.warning() }
        codeAsk = CodeAsk(id: p.id, host: p.host, username: p.username, theirs: p.totp, at: p.at,
                          wireId: p.wireId, back: p.back, mark: p.mark)
    }

    // MARK: asks, by vault (docs/APP-PROTOCOL.md "Sessions and asks, by vault")

    /// The home an ask of the vault with `mark` is shown for and answered
    /// from; an ask that names no vault is the home in front's.
    /// nil: the ask names a vault no home here holds. It is answered from
    /// none: never from the home in front in its place.
    func home(ofAsk mark: String?) -> Home? { (mark ?? "").isEmpty ? home : homes.home(mark: mark) }

    /// The colour an ask's sheet wears: its vault's.
    func colour(ofAsk mark: String?) -> HomeColour { homes.colour(of: home(ofAsk: mark) ?? home) }

    /// What is open here, when the ask is of the home in front (the open
    /// vault is always that home's; its decoy answers as it did with one
    /// vault: it has no code for the ask). nil: locked, or the ask is of
    /// the other home, which answers as a locked device does.
    private func openDevice(forAsk mark: String?) -> UnlockedDevice? {
        guard let device, let of = home(ofAsk: mark), of === home else { return nil }
        return device
    }

    /// Two vaults on this device: what a vault sends says which (its logo).
    var twoHomes: Bool { otherHome != nil }

    // MARK: asks to scan (`scan_ask`)

    /// This device's own ask to scan the code it shows (`scan_ask`), open
    /// while its run lasts: ended by `endScanAsk`, and by any end of the flow.
    var scanAskOut: String?
    /// The ask this device opened its scanner for, and in which flow.
    private var scanOpenedFor: (id: String, flow: Int)?
    /// The locked home has something in use (Get typed or showing, a form or
    /// picker from +): an ask to scan leaves it alone (`LockedHome`).
    var lockedHomeInUse = false
    /// The same for the vault list: an entry or page open, a search typed,
    /// a sheet, picker or dialog up (`VaultList`).
    var vaultListInUse = false

    /// This device starts showing a code another of the owner's devices
    /// scans (`what`: unlock, rename, add or export): those devices open
    /// their scanners. Once per run.
    func askScan(_ what: String) {
        guard scanAskOut == nil else { return }
        // Of the vault whose code it is: the open one's, else the home in front's.
        scanAskOut = CodePieces.shared.askScan(for: what, by: platform.deviceName, mark: home.mark)
    }

    /// The code is no longer shown: the devices that opened their scanners
    /// for it close them.
    func endScanAsk() {
        guard let id = scanAskOut else { return }
        scanAskOut = nil
        CodePieces.shared.endScanAsk(id)
    }

    /// Nothing the user is in the middle of: the locked home as it is when
    /// opened, or the vault list with nothing open over it (no entry,
    /// search, sheet, form, flow, ask or error), with the app active.
    private var atRestForScan: Bool {
        #if os(iOS)
        guard UIApplication.shared.applicationState == .active else { return false }
        #endif
        // A sync going on is no reason to wait (locking ends it); a flow of the user's is.
        guard !checkingKey, !hostingShare, fetching == nil else { return false }
        // Nor while anything holds the home in front: a request from outside on its user check, a check, the colour picker.
        guard frontHolds == 0, !auth.inProgress, !homes.heldOutside, !pickingColour, afterColour == nil, !addingHome else { return false }
        if draft != nil || fileDraft != nil || importDraft != nil || codeDraft != nil || codeAsk != nil
            || memberAsk != nil || sshAsk != nil || inboxList != nil || error != nil || openEntry != nil { return false }
        #if os(macOS)
        if agentAsk != nil || agentGrant != nil { return false }
        #endif
        switch screen {
        case .locked: return device == nil && !lockedHomeInUse
        case .unlocked: return device != nil && !vaultListInUse && sshAllowances.isEmpty
        default: return false
        }
    }

    /// Another device of the owner's shows a code to scan: at rest, the
    /// scanner opens as the locked home's Scan opens it; on the vault list,
    /// the vault locks first, as Lock does. Otherwise nothing.
    /// `home`: the vault the code is of (its mark, or the home that knows
    /// the sender); that home comes to the front for the scan.
    private func scanAsked(_ ask: CodePieces.ScanAsk, home asked: Home? = nil) {
        // The home was removed meanwhile: a later (+) may have made its number again.
        let target = asked.flatMap { a in homes.all.first { $0 === a } }
        // This device read a code since that one went up: the ask is over,
        // whether or not its end came (a vault just unlocked by that scan
        // is not locked again for it).
        let began = Date().addingTimeInterval(TimeInterval(ask.left) - CodePieces.scanAskLife)
        if let at = scannedAt, at > began.addingTimeInterval(-2) {
            Log.net("scan ask: a code was scanned here since; not opened")
            scanWaiting = nil
            return
        }
        guard atRestForScan else {
            // Busy now (just unlocked, a sheet up): it opens once this device is at rest, while the code is shown.
            Log.net("scan ask: not at rest (screen \(screen), unlocked \(device != nil)); waiting up to \(ask.left) s")
            scanWaiting = (ask, Date().addingTimeInterval(TimeInterval(ask.left)), target)
            watchScanWaiting()
            return
        }
        scanWaiting = nil
        // Opened since that code went up: that unlock was what it asked for,
        // and a copy that came late by a slower path does not lock it again.
        if device != nil, let at = openedAt, at > began.addingTimeInterval(-2) {
            Log.net("scan ask: the vault was opened here since; not locked for it")
            return
        }
        if device != nil { lock() }
        guard screen == .locked else { Log.net("scan ask: still not on the locked home after Lock (\(screen))"); return }
        // A camera ask for the home that is not in front brings it there.
        // (Refused while something holds the front: the ask waits, as when busy.)
        if let target, target !== home, !bringToFront(target) {
            scanWaiting = (ask, Date().addingTimeInterval(TimeInterval(ask.left)), target)
            watchScanWaiting()
            return
        }
        Log.net("scan ask: camera opened for \(ask.what)")
        scan()
        scanOpenedFor = (ask.id, flow)
    }

    /// An ask that came while this device was busy, and until when its code is shown.
    private var scanWaiting: (ask: CodePieces.ScanAsk, until: Date, home: Home?)?
    /// When this device's camera last read a code (`scanned`).
    private var scannedAt: Date?
    /// When the vault here was last opened.
    private var openedAt: Date?
    private var scanWatch: Task<Void, Never>?

    /// Looks every second whether this device is at rest for the waiting ask, until its code is gone.
    private func watchScanWaiting() {
        guard scanWatch == nil else { return }
        scanWatch = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard let self, let w = self.scanWaiting else { break }
                if Date() >= w.until { self.scanWaiting = nil; break }
                if self.atRestForScan {
                    self.scanWaiting = nil
                    self.scanAsked(CodePieces.ScanAsk(id: w.ask.id, what: w.ask.what, by: w.ask.by,
                                                      left: max(1, Int(w.until.timeIntervalSinceNow))), home: w.home)
                    break
                }
            }
            self?.scanWatch = nil
        }
    }

    /// That code is no longer shown: the scanner opened for it closes, if
    /// it is still up and nothing was scanned.
    private func scanAskEnded(_ id: String) {
        if scanWaiting?.ask.id == id { scanWaiting = nil }
        guard let opened = scanOpenedFor, opened.id == id else { return }
        scanOpenedFor = nil
        if screen == .scanning, flow == opened.flow { done() }
    }

    /// The pieces a fill in the AutoFill extension left (SPEC.md 6.23): to
    /// the vault's other devices, as after a Get here.
    func sendCodesOut() {
        // One notification for the device: every home is read when it fires.
        let all = homes.all, from = codesFrom
        Task.detached {
            for h in all {
                let out = h.main.takeCodesOut()
                guard !out.isEmpty else { continue }
                from.note(out.map(\.id), home: h)
                CodePieces.shared.send(out, mark: h.mark)
            }
        }
    }
    /// The home each piece the extension left came from: its code goes back there.
    private let codesFrom = CodesFrom()
    private var codesOutWatch: AnyObject?

    /// Show code: unlocked, the vault's own code; locked, one user check
    /// and this device's piece joined with the other's. The other device's
    /// piece is good for ten minutes after it came. With `share` (Share, on
    /// an ask whose device has a code field waiting) the code goes back
    /// there and the sheet closes; without, it shows here and there.
    func showCode(share: Bool = false) async {
        guard let ask = codeAsk else { return }
        guard Date().timeIntervalSince(ask.at) < CodePieces.keepFor else { codeAsk?.failed = true; return }
        // From the ask's own vault: the open one if it is that, else that home's kept piece.
        if let device = openDevice(forAsk: ask.mark) {
            if ask.theirs.fixed {
                // A card's CVV: the card titled `host` with that holder.
                let item = device.state.contents.entries.first {
                    guard !$0.deleted, let i = $0.item, i.kind == "card" else { return false }
                    let title = i.title.trimmingCharacters(in: .whitespaces)
                    return (title.isEmpty ? tr("Card") : title) == ask.host
                        && (i.fields["cardholder"] ?? "").trimmingCharacters(in: .whitespaces) == ask.username
                }?.item
                if let t = item?.fields["cvv"].flatMap({ totpFixedValue(value: $0) }) { showHere(ask, t) } else { codeAsk?.failed = true }
                return
            }
            let e = device.state.contents.entries.first {
                $0.isLive && $0.username == ask.username && $0.totp != nil && Sites.lookupHost($0.host) == ask.host
            }
            if let t = e?.totp, !t.isPiece { if share { sendCodeBack(ask, t) } else { showHere(ask, t) } } else { codeAsk?.failed = true }
            return
        }
        guard let quick = home(ofAsk: ask.mark).flatMap({ quick(of: $0) }) else { return }
        do {
            let t = try await quick.codeWith(site: ask.host, username: ask.username, theirs: ask.theirs)
            // The same piece may have come again during the check (a second Get there): the approval
            // still counts. Another login's, another vault's or a changed code's piece is not it.
            guard let now = codeAsk, now.host == ask.host, now.username == ask.username,
                  now.mark == ask.mark, now.theirs == ask.theirs else { return }
            if let t { if share { sendCodeBack(ask, t) } else { showHere(ask, t) } } else { codeAsk?.failed = true }
        } catch is AuthCancelled {
        } catch {
            self.error = FailureText.describe(error)
        }
    }

    /// Show code or Show CVV: it shows here, and on the device that asked
    /// (SPEC.md 6.23): in its Get, or filled into the code field waiting
    /// there. Sent first: showing it acknowledges the piece.
    private func showHere(_ ask: CodeAsk, _ t: Totp) {
        CodePieces.shared.showThere(t, theirs: ask.theirs)
        if ask.back, let id = ask.wireId, CodePieces.shared.giveBack(id: id, totp: t) {
            // It has the code: only Done is left, and closing declines nothing.
            // (Not for another field that waits there by now: nothing was sent to that one.)
            if codeAsk?.wireId == id { codeAsk?.back = false }
        }
        codeAsk?.code = t
    }

    /// Share: the other device has a code field waiting, so the code goes
    /// back to it and fills there (SPEC.md 6.23); the sheet closes.
    func shareCode() async {
        guard codeAsk?.back == true else { return }
        await showCode(share: true)
    }

    private func sendCodeBack(_ ask: CodeAsk, _ t: Totp) {
        guard ask.back, let id = ask.wireId else { return }
        if CodePieces.shared.giveBack(id: id, totp: t) {
            Haptics.success()
            // (Another field waits there by now: nothing was sent to that one, so its ask stays.)
            if codeAsk?.wireId == id { codeAsk = nil }
        } else {
            codeAsk?.code = t
        }
    }

    /// The 2FA ask's sheet closed: one whose device still waits for the
    /// code is declined (that device hears there is none).
    func closeCodeAsk() {
        if codeAsk?.back == true { denyCode() } else { codeAsk = nil }
    }

    /// Deny: the other device's waiting code field hears there is no code,
    /// and the ask is set aside here.
    func denyCode() {
        if let ask = codeAsk, ask.back, let id = ask.wireId { CodePieces.shared.denyBack(id: id) }
        codeAsk = nil
    }

    // MARK: a member asking for a code (SPEC.md 6.30)

    /// The owner's waiting asks or the member's own changed.
    private func codeAsksChanged() {
        memberAsks += 1
        let all = CodeAsks.shared.asks()
        setAsideAsks.formIntersection(all.map(\.id))
        // One set aside here comes back when another device's piece for it does.
        let waiting = all.filter { !setAsideAsks.contains($0.id) || $0.theirs != nil }
        if var cur = memberAsk {
            if let p = waiting.first(where: { $0.id == cur.ask.id }) {
                cur.ask = p
                memberAsk = cur
                return
            }
        }
        memberAsk = waiting.first.map { MemberAsk(ask: $0) }
    }

    /// Send code: one user check. Unlocked, the vault's code goes; locked,
    /// this device's piece goes to another device of the vault (or, with
    /// that device's piece here, or a code kept on one device, the code).
    func sendMemberCode() async {
        guard let cur = memberAsk, cur.phase == .waiting || cur.phase == .noCode else { return }
        let ask = cur.ask
        memberAsk?.phase = .sending
        do {
            // From the ask's own vault: the open one if it is that, else that home's kept piece.
            if let device = openDevice(forAsk: ask.mark), !device.isLocked {
                let grant = try await auth.authenticate(reason: tr("Send {0} the code for {1}", ask.member, ask.host))
                grant.invalidate()
                // That login's own: another subdomain of the site may have the same username.
                let e = CodeAsks.login(device.state.contents, host: ask.host, username: ask.username, member: ask.memberId)
                if let t = e?.totp, !t.isPiece, CodeAsks.shared.giveCode(ask.id, totp: t) != nil {
                    sharedMemberCode(ask.id)
                } else if memberAsk?.id == ask.id { memberAsk?.phase = .noCode }
                return
            }
            guard let quick = home(ofAsk: ask.mark).flatMap({ quick(of: $0) }) else { memberAsk?.phase = .waiting; return }
            let t = try await quick.codeForAsk(site: ask.host, username: ask.username, member: ask.member, theirs: ask.theirs)
            guard memberAsk?.id == ask.id else { return }
            guard let t else { memberAsk?.phase = .noCode; return }
            if t.isPiece {
                CodeAsks.shared.sendPiece(ask.id, piece: t)
                if memberAsk?.id == ask.id { memberAsk?.phase = .otherDevice }
            } else if CodeAsks.shared.giveCode(ask.id, totp: t) != nil {
                sharedMemberCode(ask.id)
            } else {
                memberAsk?.phase = .noCode
            }
        } catch is AuthCancelled {
            if memberAsk?.id == ask.id { memberAsk?.phase = .waiting }
        } catch {
            if memberAsk?.id == ask.id { memberAsk?.phase = .waiting }
            self.error = FailureText.describe(error)
        }
    }

    /// The member's ask sheet closed: declined, unless this device already
    /// sent its piece on (then the other device answers).
    func dismissMemberAsk() {
        if memberAsk?.phase == .otherDevice { closeMemberAsk() } else { declineMemberAsk() }
    }

    /// Shared: the sheet closes at once (the next waiting ask, if any).
    private func sharedMemberCode(_ id: String) {
        guard memberAsk?.id == id else { return }
        Haptics.success()
        closeMemberAsk()
    }

    func declineMemberAsk() {
        guard let cur = memberAsk else { return }
        CodeAsks.shared.decline(cur.ask.id)
        memberAsk = nil
        codeAsksChanged()
    }

    /// Done after "Code sent": the next waiting ask, if any.
    func closeMemberAsk() {
        if let cur = memberAsk { setAsideAsks.insert(cur.id) }
        memberAsk = nil
        codeAsksChanged()
    }

    // MARK: a bot asking for logins (SPEC.md 6.33)

    /// The asks waiting here, or the grants, changed.
    private func loginAsksChanged() {
        loginGrants += 1
        lockedAsksChanged()
        guard device != nil else { return }
        // Of the open vault only: an ask is taken on a session of the unlocked vault.
        let own = home.mark
        let asks = (device.map { $0.isLocked ? [] : LoginAsks.shared.asks() } ?? [])
            .filter { $0.mark == nil || own == nil || $0.mark == own }
        setAsideLoginAsks.formIntersection(asks.map(\.id))
        let all = asks.filter { !setAsideLoginAsks.contains($0.id) }
        if var cur = loginAsk {
            if let p = all.first(where: { $0.id == cur.ask.id }) {
                cur.ask = p
                loginAsk = cur
                return
            }
        }
        loginAsk = all.first.map { LoginAskShown(ask: $0) }
    }

    /// Allow: one user check, then the ticked logins go to the bot, sealed
    /// to its device key, for `minutes`. Nothing ticked is Decline.
    func allowLoginAsk(_ ids: Set<String>, minutes: Int) async {
        if loginAsk?.locked == true { allowLocked(ids, minutes: minutes); return }
        guard let cur = loginAsk, cur.phase == .waiting, let device = openDevice(forAsk: cur.ask.mark), !device.isLocked else { return }
        let ask = cur.ask
        let chosen = ids.intersection(ask.logins.map(\.id))
        guard !chosen.isEmpty else { declineLoginAsk(); return }
        loginAsk?.phase = .allowing
        do {
            let grant = try await auth.authenticate(reason: LoginAsks.allowReason(ask.member, ask.logins.filter { chosen.contains($0.id) }))
            grant.invalidate()
            let c = device.state.contents
            // Still a bot, and each login or key still ask-first for it: sharing may have changed while the ask waited.
            let still = Set(ShareOps.forMember(c, member: ask.memberId).askFirst.map(\.id))
            guard let m = ShareOps.state(c).members.first(where: { $0.id == ask.memberId && $0.agent }),
                  let given = try LoginAsks.shared.allow(ask.id, ids: chosen.intersection(still), minutes: minutes, entries: c.entries,
                                                         memberKey: m.key) else {
                if loginAsk?.id == ask.id { loginAsk = nil }
                loginAsksChanged()
                return
            }
            // Allowed: the sheet closes; the bot's page shows the grant and End access.
            if loginAsk?.id == ask.id { loginAsk = nil }
            loginAsksChanged()
            // Kept in the vault: End access stays after a restart, and on the other devices.
            do { try await device.saveGrant(m.id, given) } catch { self.error = FailureText.describe(error) }
        } catch is AuthCancelled {
            if loginAsk?.id == ask.id { loginAsk?.phase = .waiting }
        } catch {
            if loginAsk?.id == ask.id { loginAsk?.phase = .waiting }
            self.error = FailureText.describe(error)
        }
    }

    func declineLoginAsk() {
        guard let cur = loginAsk else { return }
        if cur.locked {
            guard cur.phase == .waiting else { return }
            LoginAsks.shared.declineLocked(cur.ask.id)
            closeReviewed()
            return
        }
        if cur.phase == .waiting { LoginAsks.shared.decline(cur.ask.id) }
        loginAsk = nil
        loginAsksChanged()
    }

    /// Asks closed here without an answer (the sheet swiped away): not
    /// shown again; another device may still answer them.
    private var setAsideLoginAsks: Set<String> = []

    /// The sheet closed unanswered: set aside here; the next waiting ask, if any.
    func closeLoginAsk() {
        if let cur = loginAsk, cur.locked {
            // Set aside while locked, it still shows once the vault is open.
            guard cur.phase == .waiting else { return }
            setAsideLockedAsks.insert(cur.id)
            closeReviewed()
            return
        }
        if let cur = loginAsk { setAsideLoginAsks.insert(cur.id) }
        loginAsk = nil
        loginAsksChanged()
    }

    // MARK: the same on a locked device: Review, one user check, then Allow or Decline

    private var setAsideLockedAsks: Set<String> = []
    /// What Review opened (passwords): only while its ask is on the screen.
    private var reviewedBots: [LockedBot] = []

    /// The oldest ask of the vault in front waiting on this locked device,
    /// not set aside; one answered elsewhere, or over, goes.
    private func lockedAsksChanged() {
        guard device == nil else {
            lockedAsk = nil
            reviewedBots = []
            if loginAsk?.locked == true { loginAsk = nil }
            return
        }
        // Only the vault in front: nothing on a locked screen says that another one's bot asks.
        // One of a member removed meanwhile is over.
        let kept = Set(home.main.keptMembers().map(\.id))
        let open = (home.mark.map { LoginAsks.shared.lockedAsks(mark: $0) } ?? []).filter { kept.contains($0.memberId) }
        let ids = Set(open.map(\.id))
        setAsideLockedAsks.formIntersection(ids)
        if let cur = loginAsk, !cur.locked || (cur.phase == .waiting && !ids.contains(cur.id)) {
            loginAsk = nil
            reviewedBots = []
        }
        if let cur = lockedAsk, !ids.contains(cur.id) { lockedAsk = nil }
        guard loginAsk == nil, lockedAsk == nil else { return }
        if let next = open.first(where: { !setAsideLockedAsks.contains($0.id) }) {
            Haptics.warning()
            lockedAsk = LockedAskShown(ask: next)
        }
    }

    /// What Review opened goes; the next ask waiting, or the same one behind a new check.
    private func closeReviewed() {
        if loginAsk?.locked == true { loginAsk = nil }
        reviewedBots = []
        lockedAsk = nil
        lockedAsksChanged()
    }

    /// Not now, or the prompt closed: set aside while locked.
    func closeLockedAsk() {
        guard let cur = lockedAsk, !cur.checking else { return }
        setAsideLockedAsks.insert(cur.id)
        closeReviewed()
    }

    /// Review: one user check opens who asks, and which of the logins it
    /// asks for are in quick access here.
    func reviewLoginAsk() async {
        guard let cur = lockedAsk, !cur.checking, device == nil, let of = self.home(ofAsk: cur.ask.mark), of === home,
              let quick = quick(of: of) else { return }
        let ask = cur.ask
        lockedAsk?.checking = true
        // Still the one on the screen, of the same vault, and still locked.
        let still = { [weak self] in self.map { $0.device == nil && $0.home === of && $0.lockedAsk?.id == ask.id } ?? false }
        do {
            let bots = try await quick.lockedBots(in: of.main)
            guard still() else { return }
            guard let list = ask.reviewed(bots) else { lockedAsk = LockedAskShown(ask: ask, needsUnlock: true); return }
            lockedAsk = nil
            reviewedBots = bots.filter { $0.id == ask.memberId }
            loginAsk = LoginAskShown(ask: list, locked: true, needUnlock: ask.needUnlock(bots))
            DispatchQueue.main.asyncAfter(deadline: .now() + LoginAsks.reviewed) { [weak self] in
                guard let self, self.loginAsk?.id == ask.id, self.loginAsk?.locked == true, self.loginAsk?.phase == .waiting else { return }
                self.closeReviewed()
            }
        } catch {
            if still() { lockedAsk?.checking = false }
            if !(error is AuthCancelled) { self.error = FailureText.describe(error) }
        }
    }

    /// Allow on the locked device: the check was Review's.
    private func allowLocked(_ ids: Set<String>, minutes: Int) {
        guard let cur = loginAsk, cur.locked, cur.phase == .waiting, device == nil else { return }
        let chosen = ids.intersection(cur.ask.logins.map(\.id))
        guard !chosen.isEmpty else { declineLoginAsk(); return }
        guard let of = home(ofAsk: cur.ask.mark) else { closeReviewed(); return }
        do {
            try LoginAsks.shared.allowLocked(cur.id, bots: reviewedBots, ids: chosen, minutes: minutes, main: of.main)
            closeReviewed()
        } catch { self.error = FailureText.describe(error) }
    }

    /// The grants given here while locked go into the open vault's sharing
    /// record, and its activity log, once each.
    private var keepingGrants: Set<String> = []
    private func keepLockedGrants(_ device: UnlockedDevice) {
        guard stored?.isDecoy != true else { return }
        let main = home.main
        for g in main.lockedGrants() where !keepingGrants.contains(g.id) {
            let name = ShareOps.state(contents).members.first { $0.id == g.memberId && $0.agent }?.name
            guard let name else {
                // Not a member (or the vault has no contents yet: then it waits).
                if g.until < Date() { main.dropLockedGrant(g.id) }
                continue
            }
            keepingGrants.insert(g.id)
            Task {
                do {
                    if g.until > Date() { try await device.saveGrant(g.memberId, g) }
                    LoginAsks.shared.recordAllowed(g, name: name)
                    main.dropLockedGrant(g.id)
                } catch {
                    Log.net("grant given while locked: \(error)")
                    keepingGrants.remove(g.id)
                }
            }
        }
    }

    /// End access, on a bot's page: its grant ends now, everywhere.
    func endLoginAccess(_ g: LoginAsks.Grant) {
        let name = sharedState.members.first { $0.id == g.memberId }?.name ?? ""
        LoginAsks.shared.end(g.id, name: name)
        guard let device, !device.isLocked else { return }
        Task { do { try await device.endGrant(g.id) } catch { self.error = FailureText.describe(error) } }
    }

    /// The vault's grants run here too; one ended here while it was locked is ended there.
    private func adoptGrants() {
        guard let device, !device.isLocked else { return }
        keepLockedGrants(device)
        // Of the vault that is open: they do not show, or count, for the device's other vault.
        let late = LoginAsks.shared.adopt(contents, mark: home.mark)
        if !late.isEmpty { Task { for id in late { try? await device.endGrant(id) } } }
    }

    /// The bot's asks, answers, ends and uses go in the activity log.
    private func noteLoginActivity(_ a: LoginAsks.Activity) {
        // In the log of the vault it happened in: the open one.
        guard let device = openDevice(forAsk: a.mark), !device.isLocked else { return }
        let session = device.session
        Task { await session.note(activityEvent(kind: a.kind, site: a.site, name: a.name, count: UInt32(max(0, a.count)),
                                                at: a.at.map { UInt64($0.timeIntervalSince1970) } ?? VaultOps.now())) }
    }

    /// The code went from this device: `code_given` in the activity log.
    /// In the log of the vault the ask was of (`mark`).
    private func noteCodeGiven(site: String, member: String, mark: String?) {
        if let device = openDevice(forAsk: mark), !device.isLocked {
            let session = device.session
            Task { await session.note(activityEvent(kind: "code_given", site: site, name: member, count: 0, at: VaultOps.now())) }
        } else {
            home(ofAsk: mark)?.main.recordActivity("code_given", site: site, name: member)
        }
    }

    /// Member: Ask for code on a shared login whose code the owner keeps.
    @discardableResult func askForCode(_ login: FoundLogin) -> String {
        CodeAsks.shared.ask(host: login.site, username: login.username, mark: membership?.mark)
    }

    /// An ask was made: every owner device this member knows, at once.
    private func dialOwners() {
        if autoSync.browser == nil { startAutoSync(); return }
        autoSync.browser?.again()
        for d in autoSync.dialers.values { d.round() }
    }

    var task: Task<Void, Never>?
    /// Bumped whenever a flow starts or stops; late results of an older
    /// flow are dropped.
    var flow = 0
    var server: HostServer? {
        // A QR session on screen comes first (docs/APP-PROTOCOL.md "Who
        // advertises, who connects").
        didSet { autoSync.qrShowing = server != nil }
    }
    /// Automatic sync (AutoSyncModel.swift).
    let autoSync = AutoSyncState()
    /// Locked owner device: when it last synced automatically ("Synced <time>").
    @Published var lockedSync: Date?
    /// And how that sync went: "local", "direct" or "relay".
    @Published var lockedSyncRoute: String?
    /// Member: when its shared logins were last brought up to date ("Updated <time>").
    @Published var memberUpdated: Date?
    /// The unlock host keeps listening (and advertising) while its link is
    /// open, so a second scanner gets "unknown session".
    private var linkServer: HostServer?
    /// Listeners of links made later from the open vault (Show code): kept
    /// for the life of those links, like `linkServer`.
    private var moreLinkServers: [HostServer] = []
    private var lastActivity = Date()
    private var idleTimer: Timer?
    private var draftAnswer: OneShot<Bool>?
    #if os(iOS)
    private let pathMonitor = NWPathMonitor(requiredInterfaceType: .wifi)
    /// Any network at all (mobile data too): enough over tailcat.
    private let anyPathMonitor = NWPathMonitor()
    private var wifiUp = true
    private var internetUp = true
    #endif

    init(platform: PlatformInfo) {
        self.platform = platform
        home = platform.homes.front
        // Where the list of the vault that is not the active one waits (`PasskeyList`).
        PasskeyList.parking = platform.homes.secrets
        // Another device's piece of a code, after its Get (SPEC.md 6.23).
        CodePieces.shared.onArrived { [weak self] p in Task { @MainActor in self?.codeArrived(p) } }
        // A piece or an ask to scan to send: the other devices are dialed at once.
        CodePieces.shared.onPosted { [weak self] in Task { @MainActor in self?.dialOwners() } }
        let homes = platform.homes, from = codesFrom
        // A code made on another device for this one's AutoFill code field: left for the extension, in the home its piece came from.
        CodePieces.shared.onCodeBack { c in
            // Of a piece not left here, or of a vault deleted since: no home's, and never the other vault's.
            guard let h = from.home(of: c.id, in: homes) else { return }
            h.main.addCodeIn(CodeIn(id: c.id, code: c.code, next: c.next, until: c.until, declined: c.declined))
        }
        // Each vault's own roster, by its mark; with none named, the home in front's.
        CodePieces.shared.useRosters { mark in
            // A mark no home here has is no vault's: never the front one's in its place.
            let h = (mark ?? "").isEmpty ? homes.front : homes.home(mark: mark)
            return h?.main.mainRoster().map { ($0.device, Set($0.roster.keys)) }
        }
        // Another device of the owner's shows a code to scan: the scanner opens here when at rest.
        CodePieces.shared.onScanAskOf({ [weak self] a, mark, peer in
            // An ask that names a vault no home here holds is not this device's: never the front home's.
            if let mark, !mark.isEmpty, homes.home(mark: mark) == nil { return }
            Task { @MainActor in self?.scanAsked(a, home: homes.home(mark: mark, peer: peer)) } },
                                    end: { [weak self] id in Task { @MainActor in self?.scanAskEnded(id) } })
        // A member asking for a code (SPEC.md 6.30): owner and member side.
        CodeAsks.shared.watch { [weak self] in Task { @MainActor in self?.codeAsksChanged() } }
        CodeAsks.shared.onAsk { [weak self] in Task { @MainActor in self?.dialOwners() } }
        // (Only while the app looks for devices at all: an ask left waiting starts nothing in the background.)
        CodeAsks.shared.onWait { [weak self] in Task { @MainActor in if self?.autoSync.browser != nil { self?.dialOwners() } } }
        CodeAsks.shared.onGiven { [weak self] site, member, mark in
            Task { @MainActor in self?.noteCodeGiven(site: site, member: member, mark: mark) }
        }
        // An ask another device of ours passed on: only for a login shared with a code, as the
        // unlocked vault last listed them beside the roster (kept current while unlocked too).
        // In the vault the ask names; with none named, in any home's.
        CodeAsks.shared.allowForwarded { h, u, mark in
            if let own = homes.home(mark: mark) { return CodeAsks.isKnown(own.main.codeLogins(), host: h, username: u) }
            return mark == nil && homes.all.contains { CodeAsks.isKnown($0.main.codeLogins(), host: h, username: u) }
        }
        // A bot asking for logins (SPEC.md 6.33): the owner side; a change grant answers its code asks.
        LoginAsks.shared.watch { [weak self] in Task { @MainActor in self?.loginAsksChanged() } }
        LoginAsks.shared.onActivity { [weak self] a in Task { @MainActor in self?.noteLoginActivity(a) } }
        CodeAsks.shared.answerAutomatically { m, h, u in LoginAsks.shared.codeForChange(member: m, host: h, username: u) }
        // Pieces left by the AutoFill extension: at launch, when it posts, and when the app comes to the front.
        codesOutWatch = SharedContainer.watchCodesOut { [weak self] in
            Task { @MainActor in self?.sendCodesOut() }
        }
        sendCodesOut()
        #if os(iOS)
        // Other devices are found over the local network or Tailscale, or
        // over tailcat from anywhere: mobile data alone is enough once this
        // device's tailcat server is up (docs/APP-PROTOCOL.md "Over tailcat").
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let ok = path.status == .satisfied || !Tailnet.addresses().isEmpty
            Task { @MainActor in self?.wifiUp = ok; self?.updateReachable() }
        }
        pathMonitor.start(queue: .global(qos: .utility))
        anyPathMonitor.pathUpdateHandler = { [weak self] path in
            let ok = path.status == .satisfied
            Task { @MainActor in self?.internetUp = ok; self?.updateReachable() }
        }
        anyPathMonitor.start(queue: .global(qos: .utility))
        #endif
        // Nothing decrypted outlives the run that made it.
        Self.clearPreviews()
        idleTimer = Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.checkIdle() }
        }
        Task { await load() }
    }

    /// The "No Wi-Fi" hint: off on Wi-Fi or Tailscale, and off on any
    /// network (mobile data) while this device's tailcat server is up.
    func updateReachable() {
        #if os(iOS)
        onWifi = wifiUp || (internetUp && TailcatNode.shared?.address != nil)
        #endif
    }

    /// This device's tailcat server: started at launch and again whenever
    /// automatic sync starts (a failed start is tried again then). Nothing
    /// waits for it; without it everything goes over the local network.
    func startTailcat() {
        guard let node = TailcatNode.shared else { return }
        node.networkChanged()
        Task.detached { [weak self] in
            await node.start()
            await MainActor.run { self?.updateReachable() }
        }
    }

    // MARK: loading

    private func load() async {
        let store = self.store
        let homes = self.homes
        if Tailcat.isLinked || Iroh.isLinked, TailcatNode.shared == nil { TailcatNode.shared = TailcatNode(secrets: store.secrets) }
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
        self.quickKey = quickKey
        // Asks to scan go over tailcat too, to the own devices' kept addresses (`ScanRelay`),
        // of the vault each ask is of.
        if let identity = self.identity {
            let state = autoSync
            CodePieces.shared.useScanRelay { mark in
                // A mark no home here has: no relay, never the front vault's devices.
                guard let h = (mark ?? "").isEmpty ? homes.front : homes.home(mark: mark) else { return nil }
                let main = h.main
                return ScanRelay(targets: { ScanRelay.targets(main: main, unlocked: state.unlocked(in: h.number)) },
                                 dial: { m, address in
                    guard let node = TailcatNode.shared,
                          let conn = try? await node.dial(address, port: Tailcat.syncPort) else { return false }
                    return await ScanDial.send(m, over: conn, identity: identity, pinned: ScanDial.peers(main, identity: identity))
                })
            }
        }
        ShareOps.ownNoteKey = try? quickKey?.publicKey()
        // So a login used while locked, here or in AutoFill, says which device used it.
        if quickKey != nil { store.main.noteOwnName(platform.deviceName) }
        setUpSshAsks()
        keyStorage = idKind == .software || quickKey?.storage != .secureEnclave ? .software : .secureEnclave
        adopt(home)
        screen = resting
        startAutoSync()
        remindAboutInbox()
    }

    // MARK: homes (docs/SPEC.md 6.37)

    /// The quick tier of `h`: one per home, made when first needed.
    func quick(of h: Home) -> QuickTier? {
        if let q = quicks[h.number] { return q }
        guard let quickKey else { return nil }
        let store = h.store
        let q = QuickTier(url: store.quickURL, sharedURL: store.member.quickURL, key: quickKey, auth: auth,
                          throttle: GetThrottle(secrets: store.quickSecrets), activity: store.main,
                          memberBlobs: store.memberBlobs)
        quicks[h.number] = q
        return q
    }

    /// The model works on `h` from now on: its quick tier, its locked
    /// home (Get, the unsynced count, the Inbox, "Synced <time>"), its
    /// colour. Nothing is written: `bringToFront` does that.
    private func adopt(_ h: Home) {
        home = h
        quick = quick(of: h)
        setUpCosigner()
        // The watch co-signs for the vault in front: that home's kept co-signers.
        cosign?.use(h.main)
        hasVault = h.store.hasVault
        noVault = h.store.hasNoVault
        storageUnread = homes.storageUnread
        setUpSharing()
        inboxList = nil
        lockedSync = nil
        lockedSyncRoute = nil
        lockedHomeInUse = false
        notice = nil
        memberUpdated = h.store.member.lastUpdated()
        refreshColours()
        refreshUnsynced()
    }

    /// The colours of the home in front and of the other one, as stored.
    func refreshColours() {
        let c = homes.colour(of: home)
        if c != homeColour { homeColour = c }
        Palette.use(c)
        let other = homes.other(than: home).flatMap { o in homes.isNew(o) ? nil : o }
        let shown = other.map { OtherHome(number: $0.number, colour: homes.colour(of: $0), inbox: otherHome?.inbox ?? 0) }
        if shown != otherHome { otherHome = shown }
    }

    /// Bringing the other home to the front (a tap on its logo, a swipe, a
    /// scan that chose it): an open vault locks first, as Lock does.
    /// Refused (false) while anything holds the home in front (`frontBusy`).
    @discardableResult func bringToFront(_ h: Home) -> Bool {
        guard h !== home, homes.all.contains(where: { $0 === h }), !frontBusy else { return false }
        // As Lock: no question, and a form still open goes with the vault it was for.
        if device != nil { lock() } else { cancelDraft(); fileDraft = nil; importDraft = nil; codeDraft = nil }
        stopFlow()
        setFront(h)
        screen = resting
        return true
    }

    /// The one place the front changes: the file, the system's passkey
    /// list, the model's home, the sync sessions. The callers decide
    /// whether it may (`bringToFront`; a scanned code's own flow).
    private func setFront(_ h: Home) {
        let old = home
        homes.bringToFront(h)
        // Outside the app only the active vault is listed: the system's list becomes this one's.
        PasskeyList.activate(h.main, leaving: old.main)
        adopt(h)
        // The ask shown was the other vault's; this one's shows.
        closeReviewed()
        // Its sessions are of the locked home in front now ("Synced <time>").
        if autoSync.browser != nil { startAutoSync() }
    }

    /// The tap or swipe on the other home's logo.
    func showOtherHome() {
        guard let o = homes.other(than: home), !homes.isNew(o) else { return }
        bringToFront(o)
    }

    /// The device was unlocked since, or Try again: the move into the
    /// home is tried again, and the home is read again if it went.
    func retryStorage() {
        guard storageUnread else { return }
        homes.moveInAgain()
        adopt(home)
    }

    /// The way out once the move has run and still left slots at the root
    /// (`Homes.setAside`): they are set aside, kept and never read, and the
    /// app goes on with what is in its homes.
    var canSetStorageAside: Bool { storageUnread && homes.canSetAside }
    func setStorageAside() {
        guard canSetStorageAside else { return }
        if !homes.setAside() { error = tr("Vulti could not set those files aside.") }
        adopt(home)
    }

    /// (+) on the locked home: there is room for a second vault here.
    var canAddHome: Bool { device == nil && hasVault && homes.count == 1 }

    /// Add another vault: makes home 1, empty, and runs in it what a device
    /// with no vault runs (`scan`: Scan; otherwise Add vault). It is kept
    /// only when a vault is saved in it (`settleNewHome`).
    func addAnotherVault(scan scanning: Bool) {
        // (It brings the new home to the front: not while anything holds the one that is there.)
        guard canAddHome else { return }
        guard !frontBusy else { error = tr("Finish what is open in Vulti first"); return }
        do {
            let new = try homes.addNew()
            adopt(new)
            // The colour is asked first; what was chosen runs when the picker closes.
            afterColour = { [weak self] in
                guard let self else { return }
                if scanning { self.scan() } else { self.askCreate() }
            }
            pickingColour = true
        } catch {
            self.error = FailureText.describe(error)
        }
    }

    /// What Add another vault goes on to once its colour is picked.
    private var afterColour: (() -> Void)?

    /// The colour picker closed: a vault being added goes on to its setup.
    func colourPicked() {
        guard let next = afterColour else { return }
        afterColour = nil
        next()
    }

    /// The model is in the home (+) made, and no vault is saved in it yet.
    var addingHome: Bool { homes.isNew(home) }

    /// After anything that may have saved a vault in the new home, and
    /// whenever the app is back at rest: a vault saved there keeps it (it
    /// comes to the front; its colour was asked first); back on the locked
    /// home without one, its folder goes and the first home is in front again.
    private func settleNewHome() {
        guard homes.isNew(home) else { return }
        // The rule a start uses (`Homes.newHoldsVault`): the vault's public
        // bytes are there, or its slot is. A slot written whose public bytes
        // were not (the write failed) is a vault: the home is never thrown
        // away. It is kept as a home now (no longer "being added", so the
        // first vault's logo answers again), and its next unlock writes the
        // bytes (`enterUnlocked`, `VaultStore.publishIfMissing`).
        if !home.store.hasVault, homes.newHoldsVault(home) {
            if error == nil { error = Homes.saveUnfinished }
            homes.keep(home)
            // It is the active vault now: the first vault's passkeys wait, as below.
            PasskeyList.activate(home.main, leaving: homes.other(than: home)?.main)
            refreshColours()
            return
        }
        if home.store.hasVault {
            homes.keep(home)
            // It is the active vault now: the system lists its passkeys, and the first vault's wait.
            PasskeyList.activate(home.main, leaving: homes.other(than: home)?.main)
            refreshColours()
            if autoSync.browser != nil || isMac { startAutoSync() }
        } else if screen == .locked, device == nil, afterColour == nil, !pickingColour {
            quicks[home.number] = nil
            homes.discardNew()
            adopt(homes.front)
        }
    }

    /// The colours to choose from for the home in front, and the one the
    /// other home has ("In use").
    var colourInUse: HomeColour? { homes.other(than: home).map { homes.colour(of: $0) } }

    /// The swatches' tap: shows at once, on this device only.
    func setColour(_ c: HomeColour) {
        guard homes.setColour(c, of: home) else { return }
        refreshColours()
    }

    /// The colour of home `n` (a sheet from that vault wears it).
    func colour(ofHome n: Int?) -> HomeColour {
        guard let n, let h = homes.home(n) else { return homeColour }
        return homes.colour(of: h)
    }

    /// The other home's Inbox number, for its badge.
    func refreshOtherInbox() {
        guard let o = homes.other(than: home), !homes.isNew(o) else { return }
        let store = o.store, n = o.number
        Task {
            let count = await Task.detached { store.unsyncedCount() + store.main.news }.value
            if otherHome?.number == n, otherHome?.inbox != count { otherHome?.inbox = count }
        }
    }

    /// This device's identity at launch (`IdentityLoader.loadOrCreate`),
    /// never made or replaced while a vault is here; then the launch log
    /// line with its fingerprints and its roster's. A launch on a locked
    /// device (the keychain cannot be read) waits for the unlock, and loads
    /// nothing, the quick key included, until then.
    nonisolated static func loadIdentity(_ homes: Homes) async -> IdentityLoad {
        var said = false
        let store = homes.front.store
        while true {
            let roster = store.main.mainRoster()
            // A vault in any home: the identity is never made or replaced.
            let vaultHere = homes.all.contains { h in
                !h.store.hasNoVault || h.main.mainRoster() != nil || h.main.member.membership() != nil
            }
            let loaded = IdentityLoader.loadOrCreate(store.secrets, vaultHere: vaultHere)
            if case .unavailable(let status) = loaded {
                if !said { Log.net("identity: keychain unavailable (\(status)); waiting for the unlock, nothing made"); said = true }
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                continue
            }
            IdentityCheck.log(loaded, roster: roster.map { ($0.device, $0.roster) },
                              createdAt: IdentityLoader.createdAt(store.secrets))
            return loaded
        }
    }

    /// The launch self-check: a key that is gone, or that is not this
    /// device's own roster entry, is said on every screen
    /// (`identityProblem`) instead of failing every pairing in silence.
    private func applyIdentityCheck(_ loaded: IdentityLoad) {
        switch loaded {
        case .unavailable:
            // Only from Make a new key: the keychain refused the write.
            identityProblem = tr("This device's keychain can't be written now. Unlock it and try again.")
        case .lost:
            identityLost = true
            identityProblem = IdentityCheck.lostMessage
        case .ready(let id, _):
            identityLost = false
            identityProblem = nil
            guard let own = try? ownIdentity(identity: id), let r = store.main.mainRoster() else { return }
            let result = IdentityCheck.compare(own: own, pinned: r.roster[r.device])
            identityProblem = IdentityCheck.message(result, changedAt: IdentityLoader.createdAt(store.secrets))
        }
    }

    /// After `.lost`, when the user asks: makes the missing parts of the
    /// identity (what is stored is kept); the check then says to add this
    /// device again with Add device.
    func makeNewIdentity() {
        let store = self.store
        Task {
            let made = await Task.detached { IdentityLoader.create(store.secrets) }.value
            if case .ready(let id, _) = made { self.identity = id }
            self.setUpCosigner()
            self.applyIdentityCheck(made)
        }
    }

    /// The daily reminder follows the inbox; a save made only in AutoFill
    /// gets its permission question here.
    func remindAboutInbox() {
        let main = store.main
        Task.detached {
            UnsyncedReminder.askOnce(main)
            UnsyncedReminder.reschedule(main)
        }
    }

    /// Settings: "Remind me about unsynced passwords" (this device only).
    var remindUnsynced: Bool {
        get { UnsyncedReminder.isOn(store.main) }
        set {
            objectWillChange.send()
            UnsyncedReminder.setOn(newValue, main: store.main)
            if newValue { remindAboutInbox() }
        }
    }

    /// One user check, then what `name` opens here: the vault with that
    /// name, or the decoy vault for any other name, or nothing on a device
    /// with no vault.
    /// In the home in front (a typed name; from (+), the new home).
    func open(_ name: String, reason: String) async throws -> (AuthGrant, VaultStore.Found) {
        guard let key = quickKey else { throw StorageError(message: "No device key") }
        // The home in front when it was asked, not whatever is there after the check.
        let store = self.store
        let grant = try await auth.authenticate(reason: reason)
        do {
            let found = try await Task.detached {
                (grant, try store.find(name: name, key: key.provider(grant)))
            }.value
            return found
        } catch {
            grant.invalidate()
            throw error
        }
    }

    /// A scanned code (docs/APP-PROTOCOL.md "Finding the vault"): one user
    /// check, then the name is looked up in the home in front and in the
    /// other. A home whose real slot holds a vault is the one. Otherwise
    /// the decoy that opens is that of a home whose roster has the showing
    /// device (`identity`): the one in front if it has it, else the other;
    /// and with none, what the home in front gives. From (+) only the new
    /// home is looked at. Choosing the home is only a lookup: the session
    /// checks the pin and the vault as always.
    func openScanned(_ name: String, identity shown: Data, reason: String) async throws -> (AuthGrant, VaultStore.Found, Home) {
        guard let key = quickKey else { throw StorageError(message: "No device key") }
        // The homes as they are when it was asked, not after the check.
        let front = home
        let all = addingHome ? [front] : [front] + homes.all.filter { $0 !== front && !homes.isNew($0) }
        let grant = try await auth.authenticate(reason: reason)
        do {
            return try await Task.detached {
                let (f, h) = try Homes.findScanned(name: name, key: key.provider(grant), among: all, shown: shown)
                return (grant, f, h)
            }.value
        } catch {
            grant.invalidate()
            throw error
        }
    }

    /// There is no "no vault" state: a device cannot know what it holds.
    var resting: Screen { device == nil ? .locked : .unlocked }

    /// Done on the cross, Cancel anywhere: back to the home screen.
    func done() {
        // Cancel while the watch is being added at setup: that step again, with its Not now.
        if setupWatch, device != nil, cosignFlow == flow { stopFlow(); screen = .addWatch(why: nil); return }
        afterCode = nil
        stopFlow()
        screen = resting
    }

    func stopFlow() {
        flow += 1
        endScanAsk()
        hostingShare = false
        join = nil
        shareSend = nil
        keyPicture = nil
        pictureToHide = nil
        pictureKey = nil
        replacing = nil
        keyNotConfirmed = nil
        endKeyCheck()
        shareAnswer?.fail(ProtocolError.cancelled)
        shareAnswer = nil
        refreshAnswer?.fail(ProtocolError.cancelled)
        refreshAnswer = nil
        task?.cancel()
        task = nil
        server?.stop()
        server = nil
    }

    /// A hook for the engines: who has joined, while flow `id` is current.
    nonisolated func joinHook(_ id: Int) -> @Sendable (JoinProgress) -> Void {
        { p in Task { @MainActor in if id == self.flow { self.join = p } } }
    }

    /// Starts a new flow; returns its id.
    func begin() -> Int {
        stopFlow()
        return flow
    }

    /// Shows `s` if flow `id` is still the current one.
    func show(_ s: Screen, _ id: Int) {
        if id == flow { screen = s }
    }

    func fail(_ e: Error, _ id: Int) {
        guard id == flow else { return }
        stopFlow()
        if e is CancellationError || e is AuthCancelled || (e as? ProtocolError) == .cancelled { screen = resting; return }
        screen = .failed(FailureText.describe(e))
    }

    // MARK: vault name

    /// Unlock (Mac and phone): asks which vault. Never prefilled.
    func askUnlock() {
        guard device == nil else { return }
        // A one-device vault opens with its key, the picture; its code is
        // the backup, from that screen.
        // With a watch, the watch opens it: the name first, as anywhere.
        if mainOneDevice, cosigners.isEmpty { _ = begin(); notice = nil; screen = .keyOpen; return }
        _ = begin()
        notice = nil
        screen = .vaultName(create: false)
    }

    /// Locked home of a device with no vault: Add vault (this device hosts
    /// the setup, docs/APP-UI.md "Adding a vault").
    func askCreate() {
        guard device == nil, !hasVault else { return }
        _ = begin()
        notice = nil
        screen = .vaultName(create: true)
    }

    /// The vault-name screen's button. False if `typed` is not a name.
    @discardableResult func submitVaultName(_ typed: String, create: Bool, devices: Int = 3) -> Bool {
        guard let name = try? normalizeVaultName(name: typed) else { return false }
        if create { createVault(name, devices: devices) } else { showCode(name) }
        return true
    }

    // MARK: setup

    /// Creates the vault called `name` with `devices` devices (1, 2 or 3),
    /// hosting setup as device 1, after an unlock found that this device
    /// has no vault. Any device can host.
    func createVault(_ name: String, devices: Int = 3) {
        guard let identity, device == nil else { return }
        // 0: this phone, its watch and a code.
        if devices < 2 { createAlone(name, identity: identity, watch: devices == 0); return }
        let two = devices == 2
        let id = begin()
        let store = self.store
        screen = .working(title: "", hint: nil, done: false) // until the first QR
        task = Task {
            var grant: AuthGrant?
            var link: PictureKeyLink?
            do {
                let (g, found) = try await self.open(name, reason: tr("Add vault"))
                grant = g
                guard found.vault == nil else { throw VaultNameError.taken }
                let server = try HostServer(bonjourName: self.platform.deviceName)
                self.server = server
                _ = try await server.start()
                var hooks = SetupHostHooks()
                hooks.progress = self.joinHook(id)
                hooks.showQR = { slot, qr in
                    Task { @MainActor in
                        self.show(two ? .showQR(title: tr("Scan with your other device"), qr: qr) : .setupQR(slot: slot, qr: qr), id)
                    }
                }
                hooks.paired = { slot in
                    if slot == 3 || two {
                        Task { @MainActor in self.show(.working(title: tr("Creating vault"), hint: nil, done: false), id) }
                    }
                }
                // Engines are nonisolated async: they run off the main actor,
                // and Cancel (task.cancel) reaches them.
                let r = try await SetupHost.run(server: server, identity: identity, store: store,
                                                name: name, slot: found.slot, decoySlot: found.decoySlot,
                                                deviceName: self.platform.deviceName, devices: devices, hooks: hooks)
                link = r.link
                // Saved: the vault exists now, whatever the UI does next.
                self.adoptFirstVault(r.stored, in: store)
                self.server?.stop()
                self.server = nil
                // Straight into the vault: this device just created it.
                try await self.enterUnlocked(r.stored, r.unlocked, outcome: nil, grant: grant, id)
                // Two devices: on to Save your emergency key, while unlocked.
                if let key = r.emergency, id == self.flow, self.device != nil {
                    self.setupKey = key
                    self.setupPicture = r.picture
                    self.checkStored = r.stored
                    self.screen = .emergencyForm(setup: true)
                    self.attachPictureLink(r.link)
                } else {
                    r.link?.end()
                }
            } catch {
                link?.end()
                grant?.invalidate()
                self.fail(error, id)
            }
        }
    }

    /// One device (docs/SPEC.md 6.27): no QR and no other device. The vault
    /// is made here, then the key screens: the QR code, the picture key, and
    /// their checks. It is saved, and opens, only when both checks pass;
    /// leaving before that leaves nothing behind.
    /// `watch`: the code alone, and its check; then the watch joins, and
    /// the picture key is a spare the user may pass over.
    private func createAlone(_ name: String, identity: IdentityKeyProvider, watch: Bool = false) {
        let id = begin()
        screen = .working(title: tr("Creating vault"), hint: nil, done: false)
        task = Task {
            do {
                let (g, found) = try await self.open(name, reason: tr("Add vault"))
                guard found.vault == nil else { g.invalidate(); throw VaultNameError.taken }
                let slot = found.slot, decoySlot = found.decoySlot
                let alone = try await Task.detached(priority: .userInitiated) {
                    try SetupHost.prepareAlone(identity: identity, name: name, slot: slot, decoySlot: decoySlot)
                }.value
                guard id == self.flow, let key = alone.result.emergency, let picture = alone.result.picture else {
                    g.invalidate(); return
                }
                self.pendingAlone = (alone, g)
                self.setupKey = key
                self.setupPicture = picture
                self.setupSealedSpare = alone.result.sealedSpare
                self.checkStored = alone.result.stored
                self.setupWatch = watch
                self.watchSpare = watch ? picture : nil
                self.oneStep = .qr
                self.screen = .emergencyForm(setup: true)
            } catch {
                self.fail(error, id)
            }
        }
    }

    /// Both keys of a one-device setup are checked: the vault is saved and
    /// opens here, with the QR code in memory (Add device needs a key), then
    /// Back up your vault.
    func commitAlone() {
        guard let (alone, grant) = pendingAlone, device == nil else { return }
        pendingAlone = nil
        let id = begin()
        let store = self.store
        screen = .working(title: tr("Creating vault"), hint: nil, done: false)
        task = Task {
            do {
                try SetupHost.commit(alone, store: store)
                self.adoptFirstVault(alone.result.stored, in: store)
                try await self.enterUnlocked(alone.result.stored, alone.result.unlocked, outcome: nil, grant: grant, id)
                guard id == self.flow, self.device != nil else { return }
                self.emergencyShare = alone.result.emergency
                self.openedWithEmergency = true
                if self.setupWatch { self.addCosigner(setup: true) } else { self.screen = .keepBackup }
            } catch {
                grant.invalidate()
                self.fail(error, id)
            }
        }
    }

    /// A vault was saved in the home in front (setup, Add device, restore):
    /// it is the home's vault, and a home (+) made is kept.
    /// `saved`: the store the flow saved it in, taken when the flow began.
    func adoptFirstVault(_ v: StoredVault, in saved: VaultStore) {
        // (Its public bytes, should their write have failed at the save: tried again before anything is decided.)
        saved.publishIfMissing(v)
        // (A flow that was cancelled, with another home in front since: what follows is of the home in front.)
        guard saved === store else { return }
        hasVault = store.hasVault; noVault = store.hasNoVault
        settleNewHome()
        startAutoSync()
    }

    /// Scan (the Mac with its camera).
    func scan() {
        guard !storageUnread else { return }
        _ = begin()
        notice = nil
        screen = .scanning
    }

    /// A Vulti code the Camera app opened Vulti with (a vulti.org/c link):
    /// taken as if Vulti's own scanner had read it.
    func openCode(_ text: String) {
        scan()
        scanned(text)
    }

    /// The camera read a QR. The QR names the vault; one user check finds
    /// this device's copy (unlock) or makes sure there is none (setup).
    func scanned(_ text: String) {
        guard screen == .scanning, let identity else { return }
        scannedAt = Date()
        scanWaiting = nil
        let id = begin()
        if isEmergencyKey(text: text) {
            screen = .emergencyOpen(text: text)
            return
        }
        // A share QR with the owner's tailcat address (under a fixed name, not the vault's).
        if let parts = try? splitQr(text: text), let info = try? readOffer(qr: parts.qr), info.purpose == .share {
            scannedShare(parts.qr, id, tailcat: parts.tailcat)
            return
        }
        // A share QR without one is the bare offer: `splitQr` fails on it.
        if (try? splitQr(text: text)) == nil, let info = try? readOffer(qr: text), info.purpose == .share {
            scannedShare(text, id)
            return
        }
        guard let parts = try? splitQr(text: text), let info = try? readOffer(qr: parts.qr),
              [.pair, .unlock, .reshare].contains(info.purpose) else { screen = .failed(tr("Not a Vulti code")); return }
        // Another device's code is answered only while locked: an unlock,
        // a rename, Add device or an export answered beside an open vault
        // would leave that vault holding the key share from before.
        guard device == nil else { screen = resting; return }
        let name = parts.vaultName
        let adding = info.purpose == .pair
        let joining = info.purpose == .reshare
        let question = adding ? tr("Add vault {0}?", name) : joining ? tr("Add this device to {0}?", name) : tr("Unlock {0}?", name)
        screen = .working(title: question, hint: nil, done: false)
        task = Task {
            var grant: AuthGrant?
            do {
                let (g, found, at) = try await self.openScanned(name, identity: info.identity, reason: question)
                grant = g
                try Task.checkCancellation()
                // The code says which vault it opens: that home comes to the front.
                // (Never under a request from outside that waits on its check for the home in front.)
                if at !== self.home {
                    // (This flow is the only one on screen; what else could hold the front is a
                    // request from the browser or a check outside the app's screens.)
                    guard self.frontHolds == 0, !self.homes.heldOutside else { throw StorageError(message: shown("Vulti is busy. Try again in a moment.")) }
                    self.setFront(at)
                }
                // From (+) nothing is said of the name, even one that opens the other home's vault: a refusal
                // would tell whoever holds this device that the name is a real vault's and not the decoy's.
                // That very vault is refused later, by its key (`heldElsewhere`).
                // Otherwise a home holds one vault: a code of another vault is for (+).
                if joining || adding, !self.addingHome, Homes.refusesAdd(in: at, found: found) {
                    throw VaultNameError.alreadySetUp
                }
                // (Cancelled during the waits above: what follows reads the home in front, which may be another by now.)
                guard id == self.flow else { throw CancellationError() }
                if joining {
                    // A device that holds this vault may rejoin it (a key
                    // change left it behind): `joinAsNewPhone`.
                    // Kept: Add device opens the vault here at the end; joinAsNewPhone lets it go otherwise.
                    grant = nil
                    try await self.joinAsNewPhone(parts.qr, name, parts.tailcat, found, identity, g, id)
                } else if adding {
                    guard found.vault == nil else { throw VaultNameError.alreadySetUp }
                    // Kept for a two-device setup, which opens the vault here
                    // at the end; join() lets it go otherwise.
                    try await self.join(parts.qr, name, parts.tailcat, found, identity, g, id)
                } else {
                    guard let stored = found.vault else { throw VaultNameError.missing }
                    try await self.unlockAsGuest(parts.qr, parts.tailcat, identity, stored, g, id)
                }
            } catch {
                grant?.invalidate()
                self.fail(error, id)
            }
        }
    }

    /// Where a guest dials over tailcat: `address` (from the QR, or kept
    /// for the device that showed it) through this device's node. With no
    /// address the node is still given, for this device's own `tc`.
    nonisolated func tailcatTarget(_ address: String?) -> TailcatTarget? {
        TailcatNode.shared.map { TailcatTarget(node: $0, address: address ?? "") }
    }

    private func join(_ qr: String, _ name: String, _ tailcat: String, _ found: VaultStore.Found, _ identity: IdentityKeyProvider,
                      _ grant: AuthGrant, _ id: Int) async throws {
        let store = self.store
        show(.working(title: tr("Finding other device"), hint: nil, done: false), id)
        var hooks = SetupGuestHooks()
        hooks.assigned = { me, devices in
            Task { @MainActor in
                self.show(me == 2 && devices == 3
                    ? .working(title: tr("Paired"), hint: tr("Now scan with your third device"), done: true)
                    : .working(title: tr("Creating vault"), hint: nil, done: false), id)
            }
        }
        hooks.creating = { Task { @MainActor in self.show(.working(title: tr("Creating vault"), hint: nil, done: false), id) } }
        hooks.progress = joinHook(id)
        let r = try await SetupGuest.run(qr: qr, name: name, slot: found.slot, decoySlot: found.decoySlot,
                                         deviceName: platform.deviceName,
                                         identity: identity, locator: BonjourHosts(tailcat: tailcatTarget(tailcat)), hooks: hooks)
        // The picture key's link lives only as long as the key screens here.
        var linkKept = false
        defer { if !linkKept { r.link?.end() } }
        try await Task.detached { try store.saveSetup(r.stored, decoy: r.decoy) }.value
        r.link?.clearFlag = PictureKeyLink.flagClearer(store: store, vault: r.stored)
        adoptFirstVault(r.stored, in: store)
        // Two devices: this device's share and the key's (in memory) open the
        // vault here, as the host's does, then Save your emergency key here too.
        if let key = r.emergency, id == flow {
            let challenge = try r.stored.vault.unlockChallenge()
            let unlocked = try r.stored.vault.unlock(publicShares: try r.stored.share.publicShares(),
                                                     partials: [try r.stored.share.partialUnlock(challenge: challenge),
                                                                try key.partialUnlock(challenge: challenge)])
            try await enterUnlocked(r.stored, unlocked, outcome: nil, grant: grant, id)
            if id == flow { task = nil }
            guard id == flow, device != nil else { return }
            setupKey = key
            setupPicture = r.picture
            checkStored = r.stored
            screen = .emergencyForm(setup: true)
            attachPictureLink(r.link)
            linkKept = true
            return
        }
        // Three devices: the host's partial and this device's open the vault
        // here too (no link), so it goes to its list as the host does. One
        // that doesn't open it, or none (an older host): left locked.
        if let hostPartial = r.hostPartial, id == flow,
           let unlocked = try? { () throws -> UnlockedVault in
               let challenge = try r.stored.vault.unlockChallenge()
               return try r.stored.vault.unlock(publicShares: try r.stored.share.publicShares(),
                                                partials: [try r.stored.share.partialUnlock(challenge: challenge), hostPartial])
           }() {
            try await enterUnlocked(r.stored, unlocked, outcome: nil, grant: grant, id)
            if id == flow { task = nil }
            return
        }
        grant.invalidate()
        if id == flow { task = nil }
        show(.finished(title: tr("Vault created"),
                       hint: r.stored.share.hasEmergencyKey() ? tr("Finish on your other device: save the emergency key") : ""), id)
    }

    /// The new device in Add device: the host's second QR.
    private func joinAsNewPhone(_ qr: String, _ name: String, _ tailcat: String, _ found: VaultStore.Found,
                                _ identity: IdentityKeyProvider, _ grant: AuthGrant, _ id: Int) async throws {
        let store = self.store
        show(.working(title: tr("Finding your device"), hint: nil, done: false), id)
        var hooks = AddDeviceGuest.NewPhoneHooks()
        hooks.progress = joinHook(id)
        hooks.assigned = { _ in
            Task { @MainActor in self.show(.working(title: tr("Adding this device"), hint: nil, done: false), id) }
        }
        // A one-device vault: its new emergency key, shown here too.
        let key = OneShot<KeyShare>()
        hooks.key = { key.resolve($0) }
        // The vault, opened here with the host's partial (docs/APP-PROTOCOL.md "Ending unlocked").
        let opened = OneShot<Reopened>()
        hooks.opened = { opened.resolve($0) }
        // Rejoin: the vault this device already holds under that name keeps
        // its data and takes a fresh share. The decoy vault, or another
        // vault of that name: "Already set up", at the same step.
        let stored: StoredVault
        do {
            stored = try await AddDeviceGuest.join(qr: qr, name: name, slot: found.slot, decoySlot: found.decoySlot,
                                                   store: store, identity: identity,
                                                   locator: BonjourHosts(tailcat: tailcatTarget(tailcat)),
                                                   deviceName: platform.deviceName,
                                                   existing: found.vault, hooks: hooks)
        } catch { grant.invalidate(); throw error }
        // A device that rejoined has its main vault already: nothing to adopt.
        adoptFirstVault(stored, in: store)
        // Opened: straight to the list, with its passwords; a one-device vault's new key first.
        if let o = opened.value, id == flow {
            try await enterUnlocked(o.stored, o.unlocked, outcome: nil, grant: grant, id)
            if id == flow { task = nil }
            guard id == flow, device != nil else { return }
            if let k = key.value {
                setupKey = k
                checkStored = o.stored
                screen = .emergencyForm(setup: true)
            }
            return
        }
        grant.invalidate()
        if id == flow { task = nil }
        // Save your emergency key, while still locked (as a two-device
        // setup's guest can): the vault's data comes over on the next unlock.
        if let k = key.value, id == flow {
            setupKey = k
            checkStored = stored
            screen = .emergencyForm(setup: true)
            return
        }
        show(.finished(title: tr("Device added"),
                       hint: tr("Unlock with one of your devices to bring your passwords over")), id)
    }

    // MARK: unlock

    /// Shows the unlock code for the vault called `name`, or says that
    /// this device has no such vault.
    private func showCode(_ name: String) {
        guard let identity, device == nil else { return }
        let store = self.store
        let id = begin()
        let deviceName = platform.deviceName
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            var grant: AuthGrant?
            do {
                let (g, found) = try await self.open(name, reason: tr("Unlock vault"))
                grant = g
                // Only a device with no vault at all says so; any name
                // opens something on a device that has one.
                guard let stored = found.vault else {
                    g.invalidate()
                    self.show(.noSuchVault(name: name), id)
                    return
                }
                try Task.checkCancellation()
                // The watch, when it is near and showing Vulti: no code to scan.
                if let opened = await self.unlockWithCosigner(stored, id) {
                    try await self.enterUnlocked(stored, opened, outcome: nil, grant: grant, id)
                    return
                }
                try Task.checkCancellation()
                // No other device to scan with: the code.
                if stored.isOneDevice {
                    g.invalidate()
                    self.show(.codeOpen(title: tr("Your watch didn't answer"), hint: tr("Open Vulti on your watch and hold it near, or scan your code"), name: name), id)
                    return
                }
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                let outcome = try await UnlockHost.run(
                    server: server, identity: identity, stored: stored, name: deviceName,
                    // A device of this vault whose key changed is pinned again once its share opens the vault.
                    refresh: store,
                    showQR: { qr in
                        Task { @MainActor in
                            self.show(.hosting(qr: qr), id)
                            // The other devices open their scanners (`scan_ask`).
                            if id == self.flow { self.askScan("unlock") }
                        }
                    },
                    accepted: {
                        Task { @MainActor in
                            if id == self.flow { self.endScanAsk() }
                            self.show(.working(title: tr("Approve on your other device"), hint: nil, done: false), id)
                        }
                    })
                try await self.enterUnlocked(outcome.refreshed ?? stored, outcome.unlocked, outcome: outcome, grant: grant, id)
                if outcome.refreshed != nil { self.recheckIdentity() }
            } catch {
                grant?.invalidate()
                self.fail(error, id)
            }
        }
    }

    /// "<name> will refresh its key": Continue / Cancel.
    private func askRefresh(_ name: String, _ id: Int) async throws -> Bool {
        let answer = OneShot<Bool>()
        guard id == flow else { throw ProtocolError.cancelled }
        refreshAnswer = answer
        screen = .refreshAsk(name: name)
        return try await answer.wait()
    }

    /// Continue / Cancel on "<name> will refresh its key".
    func answerRefresh(_ yes: Bool) {
        let a = refreshAnswer
        refreshAnswer = nil
        if yes { screen = .working(title: tr("Unlocking"), hint: nil, done: false) }
        a?.resolve(yes)
    }

    /// The launch check again, after a pin was refreshed.
    private func recheckIdentity() {
        if let identity { applyIdentityCheck(.ready(identity, keyStorage)) }
    }

    private func unlockAsGuest(_ qr: String, _ tailcat: String, _ identity: IdentityKeyProvider, _ stored: StoredVault,
                               _ grant: AuthGrant, _ id: Int) async throws {
        let hostId = try UnlockGuest.host(of: qr, stored: stored)
        let hostName = stored.names[hostId] ?? DeviceNames.fallback
        show(.working(title: tr("Finding {0}", DeviceNames.display(hostName)), hint: nil, done: false), id)
        // The Mac may be renaming the vault instead of unlocking it.
        guard let key = quickKey else { throw StorageError(message: "No device key") }
        let store = self.store
        let rename = UnlockGuest.Rename(
            store: store,
            slot: { try store.slot(name: $0, key: key.provider(grant)) },
            renaming: { new in
                Task { @MainActor in self.show(.working(title: tr("Renaming vault"), hint: tr("New name: {0}", new), done: false), id) }
            },
            joined: joinHook(id))
        // The user approved this unlock right after the scan; no second question.
        let answer = try await UnlockGuest.answer(qr: qr, identity: identity, stored: stored, name: platform.deviceName,
                                                  locator: BonjourHosts(also: Tailnet.hosts(stored.addrs[hostId], name: hostName),
                                                                        // The address in the code is the host's current one; the kept one is for a code without.
                                                                        tailcat: tailcatTarget(tailcat.isEmpty ? stored.tcs[hostId] : tailcat)),
                                                  approve: { host in
            await MainActor.run { self.show(.approve(name: host), id) }
            try Task.checkCancellation()
            return true
        }, rename: rename, add: AddDeviceGuest.Survivor(store: store, identity: identity, adding: { host in
            Task { @MainActor in
                self.show(.working(title: tr("Adding a device"), hint: tr("Now scan {0} with the new device", host), done: false), id)
            }
        }, name: platform.deviceName, progress: joinHook(id)), emergency: EmergencyGuest.Hooks(store: store, making: { _ in
            Task { @MainActor in self.show(.working(title: tr("Making an emergency key"), hint: nil, done: false), id) }
        }, joined: joinHook(id)), refresh: UnlockGuest.Refresh(store: store, refreshing: { host in
            try await self.askRefresh(host, id)
        }), cosign: { host in
            // Approved right after the scan, as for an unlock.
            await MainActor.run {
                self.show(.working(title: tr("Adding a co-signer"), hint: tr("Now answer on the co-signer"), done: false), id)
            }
            try Task.checkCancellation()
            return true
        })
        switch answer {
        case .cosignerAdded(let entry):
            // Kept beside the main vault and gossiped to the other devices.
            keepCosigner(entry)
            grant.invalidate()
            if id == flow { task = nil }
            show(.finished(title: tr("{0} is a co-signer", entry.name), hint: tr("It helps unlock when it is near and showing Vulti")), id)
        case .unlocked(let outcome):
            try await enterUnlocked(outcome.refreshed ?? stored, outcome.unlocked, outcome: outcome, grant: grant, id)
            if outcome.refreshed != nil { recheckIdentity() }
        case .renamed(let new, let opened):
            // Every device ends unlocked under the new name (docs/APP-PROTOCOL.md "Ending unlocked").
            if let opened {
                try await enterUnlocked(opened.stored, opened.unlocked, outcome: nil, grant: grant, id)
                return
            }
            grant.invalidate()
            if id == flow { task = nil }
            show(.finished(title: tr("Renamed"), hint: tr("Unlock with {0} from now on", new)), id)
        case .added(let opened):
            if let opened {
                try await enterUnlocked(opened.stored, opened.unlocked, outcome: nil, grant: grant, id)
                return
            }
            grant.invalidate()
            if id == flow { task = nil }
            show(.finished(title: tr("Device added"), hint: tr("Your lost device can no longer unlock the vault")), id)
        case .emergencyMade(let made):
            // Opened here at the end: the list behind the key screens, whose Done goes to it.
            if let opened = made?.opened {
                try await enterUnlocked(opened.stored, opened.unlocked, outcome: nil, grant: grant, id)
            } else {
                grant.invalidate()
            }
            // The key the host made, here too, with Done (the host runs a
            // two-device vault's check, and this device too if the picture
            // is made here). A host that sends none: the tick.
            if let made, id == flow {
                keyCheck = nil
                if try await showKey(made.key, id) {
                    attachPictureLink(made.link, checkIfMade: made.checkIfMade)
                    return
                }
            }
            made?.link?.end()
            if id == flow { task = nil }
            show(.finished(title: tr("Emergency key made"), hint: ""), id)
        }
    }

    func enterUnlocked(_ opened: StoredVault, _ unlocked: UnlockedVault, outcome: UnlockOutcome?,
                               grant: AuthGrant?, _ id: Int) async throws {
        // A flow that was cancelled opens nothing: the home in front may be another by now,
        // and everything below is read from the home in front.
        guard id == flow else {
            outcome?.channel.close()
            grant?.invalidate()
            return
        }
        // The home in front as this begins, its store and its quick tier together:
        // neither is read again after the waits below.
        let store = self.store, frontQuick = self.quick
        let stored = opened
        // The real vault opened from this home's own slot is the home's vault. Public bytes that
        // could not be written when it was saved here ("could not finish saving"), or that are not
        // its own (stale, damaged), are written by this unlock, as every real unlock did before homes.
        if !stored.isDecoy, store.holds(stored.slot) { store.takeOpened(stored) }
        // Only the home's vault feeds the quick store, and takes the saves
        // made while locked: always for the real vault, never for the decoy
        // (docs/APP-PROTOCOL.md "No main vault"). Nothing is marked here.
        let isMain = !stored.isDecoy && store.isVault(stored.vault)
        if isMain {
            // Its roster beside it for automatic sync; a device package
            // waiting is older than what this unlock gives.
            store.noteVault(stored)
            store.main.dropDevicePackage()
        }
        hasVault = store.hasVault; noVault = store.hasNoVault
        settleNewHome()
        // Every unlock, real or decoy, leaves the same trace in the files.
        let clock = Log.Clock("unlock")
        await Task.detached { store.level() }.value
        clock.lap("files levelled")
        let quick = isMain ? frontQuick : nil
        if isMain {
            await Task.detached {
                do { try store.main.importProposals(into: stored, store: store) } catch { Log.net("inbox: \(error)") }
            }.value
            clock.lap("inbox taken in")
            remindAboutInbox()
        }
        defer { clock.lap("device started") }
        let d = try await UnlockedDevice.start(stored: stored, unlocked: unlocked, store: store, outcome: outcome,
                                               quick: quick, grant: grant, ownName: platform.deviceName, sharing: shareContext,
                                               onState: { [weak self] _ in
            Task { @MainActor in self?.refresh() }
        })
        guard id == flow else {
            // Cancelled meanwhile: lock again straight away (sends `bye`).
            d.lock()
            return
        }
        task = nil
        // Hosting: keep the listener for the life of the link.
        linkServer = outcome == nil ? nil : server
        if outcome == nil { server?.stop() }
        server = nil
        device = d
        // A bot's change grant answers its code asks from the vault while it is open.
        LoginAsks.shared.useVault { [weak d] in
            guard let d, !d.isLocked else { return nil }
            return d.state.contents
        }
        // An ask this device took while locked is the open vault's to answer: the bot says it again.
        LoginAsks.shared.unlocked(mark: home.mark)
        loginAsksChanged()
        openedAt = Date()
        // As the session opened it.
        self.stored = d.session.stored
        recentUsed = mergedRecent(store.recent(stored))
        deviceId = stored.deviceId
        vaultName = stored.name
        keyUnsaved = stored.keyNotChecked || stored.spareNotChecked
        twoDeviceVault = stored.isTwoDevice
        oneDeviceVault = stored.isOneDevice
        notice = nil
        inboxList = nil
        refreshUnsynced()
        lastActivity = Date()
        refresh()
        screen = .unlocked
        Haptics.success()
        if let t = pendingExchange { fetchExchange(t) }
        if let t = pendingCode { pendingCode = nil; codeDraft = CodeDraft(totp: t) }
        if !pendingFiles.isEmpty { let f = pendingFiles; pendingFiles = []; Task { await offerFiles(f) } }
        refreshShareAccounts()
        unlockedForAutoSync(d, d.session.stored)
    }

    private func refresh() {
        guard let s = device?.state else { return }
        // Most states change the link, not the entries: an unchanged list is not drawn again.
        if s.contents != contents || s.usesTaken != usesTaken {
            contents = s.contents
            usesTaken = s.usesTaken
            // Recent of the other devices too: it came with the contents.
            // And logins copied from a locked Get, once taken in.
            if let stored {
                let mine = store.recent(stored)
                recentUsed = mergedRecent(mine)
                // An unlock, or uses another device wrote: this device's Recent into the vault where it has more.
                device?.shareRecent(mine)
            }
        }
        missingBlobs = s.missingBlobs
        linkedTo = s.linkedLine
        if loadingVault != s.loading { loadingVault = s.loading }
        if fetching != s.fetching { fetching = s.fetching }
        noteSyncing()
        lastSync = s.lastSync
        if s.linkedTo == nil { stopLinkServer() }
        showQuickBuilding(s.quickBuilding)
    }

    /// Only a rebuild still running after a second shows: most take a few
    /// milliseconds, and a spinner that flashes is worse than none.
    private func showQuickBuilding(_ running: Bool) {
        guard running else {
            quickBuildingSince = nil
            quickBuilding = false
            return
        }
        guard quickBuildingSince == nil else { return }
        let since = Date()
        quickBuildingSince = since
        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            guard let self, self.quickBuildingSince == since else { return }
            self.quickBuilding = true
        }
    }

    /// Lock: forget the vault key, `bye` to the linked device.
    func lock() {
        if let s = stored {
            let store = self.store
            Task.detached(priority: .utility) { store.saveRecent(s) }
        }
        recentUsed = [:]
        usedBefore = [:]
        usesTaken = 0
        emptyFolders = []
        fileFolder = ""
        afterCode = nil
        // "Allow for 15 minutes" ends with the session it was given in.
        SshAsks.shared.endAllowances()
        // A bot's ask still open comes back on the locked home, behind a user check.
        LoginAsks.shared.locked()
        loginAsk = nil
        #if os(macOS)
        // An ask waiting on the sheet is refused; a grant pauses, and the
        // next unlock of this vault carries it on (SPEC.md 6.22).
        answerAgent(nil)
        #endif
        stopFlow()
        lockedForAutoSync()
        showQuickBuilding(false)
        device?.lock()
        device = nil
        stored = nil
        vaultName = ""
        deviceId = 0
        stopLinkServer()
        contents = VaultContents(entries: [], pending: [], accepted: 0, dropped: 0)
        autoBackupWait?.cancel()
        autoBackupWait = nil
        autoBackupFailed = false
        sharedSites = nil
        missingBlobs = []
        fileDraft = nil
        importDraft = nil
        Self.clearPreviews()
        linkedTo = nil
        loadingVault = false
        fetching = nil
        syncing = false
        lastSync = nil
        cancelDraft()
        emergencyShare = nil
        openedWithEmergency = false
        inboxList = nil
        refreshUnsynced()
        keyUnsaved = false
        twoDeviceVault = false
        oneDeviceVault = false
        setupWatch = false
        watchSpare = nil
        screen = resting
    }

    /// An entry's detail opened: it goes to the top of Recent here at once,
    /// and into the vault for its other devices.
    func noteUsed(_ e: Entry) { noteUsed(id: e.id) }

    /// An entry added or changed here (unlocked): a use, as an open is, so it
    /// is on top of Recent here and on the vault's other devices.
    private func noteSaved(_ id: String) { noteUsed(id: id) }

    private func noteUsed(id: String) {
        guard let s = stored, let d = device else { return }
        // Coming back to the detail (from Edit, a minute later) keeps the use shown.
        let before = d.lastUsed(id)
        if usedBefore[id] == nil || (before ?? 0) + 60 < VaultOps.now() { usedBefore[id] = before ?? 0 }
        let mine = store.noteUsed(id, in: s)
        recentUsed = mergedRecent(mine)
        d.shareRecent(mine)
        d.recentChanged()
    }

    /// `UnlockedDevice.State.usesTaken` as last read.
    private var usesTaken = 0

    /// Copy on a locked Get result: a login of this device's own vault is
    /// noted for Recent at the next unlock (docs/APP-UI.md "Locked home").
    /// Shared logins are not this device's to order.
    func copiedLocked(_ c: FoundLogin) {
        guard !c.shared, hasVault, let quick else { return }
        Task { await quick.used(site: c.site, username: c.username) }
    }

    /// Recent: opened here (`mine`) or on any other device of the vault
    /// (`contents.recent`), the newest open of each.
    private func mergedRecent(_ mine: [String: UInt64]) -> [String: UInt64] {
        var m = mine
        for u in contents.recent where (m[u.id] ?? 0) < u.usedAt { m[u.id] = u.usedAt }
        return m
    }

    private func stopLinkServer() {
        linkServer?.stop()
        linkServer = nil
        moreLinkServers.forEach { $0.stop() }
        moreLinkServers = []
    }

    /// The open vault shows its unlock code again (a tap on the link status):
    /// another device of the vault scans it and opens too, linked to this
    /// one (docs/APP-UI.md "Link status"). This device stays unlocked.
    func showLinkCode() {
        guard let identity, let device, let stored else { return }
        let id = begin()
        let deviceName = platform.deviceName
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            do {
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                let outcome = try await UnlockHost.run(
                    server: server, identity: identity, stored: stored, name: deviceName,
                    showQR: { qr in
                        Task { @MainActor in
                            self.show(.hosting(qr: qr), id)
                            // The other devices open their scanners (`scan_ask`).
                            if id == self.flow { self.askScan("unlock") }
                        }
                    },
                    accepted: {
                        Task { @MainActor in
                            if id == self.flow { self.endScanAsk() }
                            self.show(.working(title: tr("Approve on your other device"), hint: nil, done: false), id)
                        }
                    })
                guard id == self.flow, self.device === device else {
                    outcome.channel.close()
                    return
                }
                // Unlocked at this device's own key change: the peer holds
                // it too, and leaves the previous share's waiting list.
                if !outcome.peerBehind {
                    let store = self.store
                    let (peer, epoch) = (outcome.peerId, stored.share.epoch())
                    await Task.detached { store.confirmed([peer], epoch: epoch, in: stored) }.value
                }
                device.attachLink(channel: outcome.channel, peerId: outcome.peerId, peerName: outcome.peerName)
                // The listener lives as long as the link.
                self.moreLinkServers.append(server)
                self.server = nil
                self.task = nil
                self.screen = self.resting
                self.refresh()
            } catch {
                self.fail(error, id)
            }
        }
    }

    var isUnlocked: Bool { device != nil }
    /// Something Get, Add, Fill or Save can use.
    var hasAnyVault: Bool { canGet || device != nil }
    /// Get and Add work while locked: a main vault, or shared logins.
    var canGet: Bool { hasVault || membership != nil }

    // MARK: activity

    func activity() { lastActivity = Date() }

    private func noteSyncing() {
        let now = device?.syncing == true
        if syncing != now { syncing = now }
        // Idle time counts from when the sync went quiet.
        if now { lastActivity = Date() }
    }

    private func checkIdle() {
        noteSyncing()
        #if os(macOS)
        // An agent's grant holds the idle lock off until it ends (SPEC.md
        // 6.22); a grant whose time ran out goes from the banner.
        if let g = agentGrant {
            if g.until > Date() { return }
            endAgent()
        }
        #endif
        if device != nil, !midFlow, Date().timeIntervalSince(lastActivity) > Self.autoLockAfter { lock() }
    }

    /// Phone: the app went to the background. Locks, and stops any flow
    /// (the network does not run in the background).
    func backgrounded() {
        if sshAsk != nil { answerSsh(.decline) }
        SshAsks.shared.endAllowances()
        inboxList = nil
        // What Review opened goes; the ask is there again, behind its check.
        if loginAsk?.locked == true { closeReviewed() }
        stopAutoSync()
        cosignFront = false
        watchReach()
        if midFlow { return }
        if device != nil { lock() }
        switch screen {
        case .scanning, .keyOpen, .codeOpen, .failed, .finished, .vaultName, .noSuchVault,
             .emergencyOpen, .emergencyForm, .checkKey, .checkScan: done()
        default: break
        }
    }

    // MARK: quick tier (locked home)

    /// What a change of screen feels like on the phone (`Haptics`):
    /// a run finished, success (the vault opening is felt in
    /// `enterUnlocked`); a device asking to join or to be shared with, a
    /// warning; failed, an error; locked, a tap.
    private func screenFelt(from old: Screen) {
        guard screen != old else { return }
        switch screen {
        case .finished: Haptics.success()
        case .failed: Haptics.error()
        case .approve, .shareAsk, .refreshAsk: Haptics.warning()
        case .locked: if old == .unlocked { Haptics.tap() }
        default: break
        }
    }

    /// Get: biometrics, then one quick-store lookup. `decoy`: Get held,
    /// which searches what the decoy vault shows (`QuickTier.findDecoy`).
    func get(_ site: String, decoy: Bool = false) async -> GetOutcome? {
        // The home in front now, taken once: the check below takes a while.
        let target = home
        guard let quick else { return GetOutcome.none }
        // Mac member account: removed, or a changed package to open first.
        if leftIfRemoved() { return nil }
        let refresh = memberRefresh
        do {
            let got = decoy ? try await quick.findDecoy(site: site) : try await quick.findWithFiles(site: site, refresh: refresh)
            // Another home came to the front meanwhile: nothing of this one is shown in it.
            guard home === target else { return nil }
            guard let found = got, !found.isEmpty else {
                Haptics.warning()
                return GetOutcome.none
            }
            Haptics.success()
            // Its piece of the code to the vault's devices that are here,
            // which show "site · username · 2FA" (SPEC.md 6.23): one login's
            // now; with several, the one opened from the list (FoundLogins).
            if found.count == 1 { CodePieces.shared.send(found, mark: target.mark) } else { CodePieces.shared.hold(found, mark: target.mark) }
            return .found(found)
        } catch is AuthCancelled {
            return nil
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// Counts the unsynced changes again: when the app comes to the front
    /// (an extension may have saved), after a locked save, and after
    /// anything that takes saves in or delivers them.
    func refreshUnsynced() {
        let store = self.store
        Task {
            // An open decoy vault says nothing of what waits for the real one.
            let decoy = device?.session.stored.isDecoy ?? false
            let n = await Task.detached { store.unsyncedCount(decoy: decoy) }.value
            // (Another home came to the front meanwhile: its own count is asked for; this one is not shown in it.)
            guard store === self.store else { return }
            if n != unsyncedCount { unsyncedCount = n }
            refreshOtherInbox()
            let news = device == nil ? await Task.detached { store.main.news }.value : 0
            // (Asked again after each wait: never one home's counts shown in the other.)
            guard store === self.store else { return }
            if news != newsCount { newsCount = news }
            let notes = device == nil ? await Task.detached { store.main.newsNotes().count + store.main.newsUses().count }.value : 0
            guard store === self.store else { return }
            if notes != newsNotes { newsNotes = notes }
            // An open Inbox follows: a save that reached the vault leaves its list, with no check asked again.
            if inboxList != nil {
                let refs = await Task.detached { store.unsyncedRefs(decoy: decoy) }.value
                if store === self.store, inboxList != nil, refs != inboxRefs { inboxRefs = refs }
            }
        }
    }

    /// A device the Inbox has no name for from a session: the vault's own name for it while unlocked.
    func deviceName(_ w: Connections.Waiting) -> String {
        if let name = w.name { return name }
        // Keys are (home, id): `AutoSyncDialer.homeKeys`.
        let key = w.key % AutoSyncDialer.homeKeys
        if key >= 1000 { return tr("Owner's device") }
        guard w.key / AutoSyncDialer.homeKeys == home.number else { return tr("Your other vault's device") }
        if let device, let id = UInt8(exactly: key) {
            let name = device.name(of: id)
            if name != DeviceNames.fallback { return name }
        }
        return tr("Device {0}", key)
    }

    /// What the tray counts: saves waiting for the vault, and changes that arrived from the other devices.
    var inboxCount: Int { unsyncedCount + newsCount }

    /// Keeps `connections` in step with the sessions open, from the first call on.
    func watchConnections() {
        guard connectionsWatch == nil else { return }
        connectionsWatch = Connections.shared.watch { [weak self] in
            Task { @MainActor in
                let now = Connections.shared.now
                if self?.connections != now { self?.connections = now }
                let waiting = Connections.shared.waiting
                if self?.connectionsWaiting != waiting { self?.connectionsWaiting = waiting }
                // A session opened or ended: what waits here may have gone with it.
                if self?.inboxList != nil { self?.refreshUnsynced() }
            }
        }
        connections = Connections.shared.now
        connectionsWaiting = Connections.shared.waiting
    }

    /// A tap on the tray or on either line of the locked home: the Inbox.
    /// Locked, one user check when there is a list to open; none to see
    /// only the connections, and none while a vault is open.
    func showInbox() {
        guard inboxList == nil else { return }
        watchConnections()
        inboxRefs = nil
        inboxNewsAtOpen = newsNotes
        // Unlocked: what the other devices used is read from the open vault.
        let usedThere = device?.usedElsewhere()
        if let device {
            guard let quick, unsyncedCount > 0 else {
                inboxList = InboxList(arrived: NewsList(changes: [], used: usedThere ?? [], more: 0), waiting: InboxList.empty.waiting)
                return
            }
            let main = store.main, decoy = device.session.stored.isDecoy
            Task {
                do {
                    let waiting = try await quick.waiting(main: main, session: device.grant, decoy: decoy)
                    // Not after a lock, or another unlock.
                    if self.device === device, screen == .unlocked {
                        inboxList = InboxList(arrived: NewsList(changes: [], used: usedThere ?? [], more: 0), waiting: waiting)
                    }
                } catch {
                    self.error = FailureText.describe(error)
                }
                refreshUnsynced()
            }
            return
        }
        guard let quick, unsyncedCount > 0 || newsNotes > 0 else {
            // A count with no list to open (records came before their list): said as a count.
            inboxList = InboxList(arrived: NewsList(changes: [], used: [], more: newsCount), waiting: InboxList.empty.waiting)
            return
        }
        let main = store.main, from = screen
        Task {
            do {
                let list = try await quick.inbox(main: main)
                // Only on the screen it was asked from, of the home it was asked in.
                if screen == from, store.main.dir == main.dir { inboxList = list }
            } catch is AuthCancelled {
            } catch {
                self.error = FailureText.describe(error)
            }
            refreshUnsynced()
        }
    }

    /// Locked Add, or a normal save when unlocked. Returns true when saved.
    func add(site: String, username: String, password: String, notes: String = "", quick isQuick: Bool = true,
             totp: Totp? = nil, editOf: String? = nil, toShared: Bool? = nil, loginPage: String = "",
             secondFactor: SecondFactor? = nil, keepsPassword: Bool = false, label: String = "",
             changes: [String] = []) async -> Bool {
        var entry = EntryList.new(site: site, username: username, password: password, notes: notes, quick: isQuick, totp: totp,
                                  loginPage: loginPage, label: label)
        entry.secondFactor = secondFactor
        if let device {
            do { try await device.save(entry); noteSaved(entry.id); Haptics.success(); return true } catch {
                self.error = FailureText.describe(error)
                return false
            }
        }
        guard let quick, hasVault || membership != nil else { return false }
        // A locked Edit names the login it changes (its username before).
        entry.editOf = editOf
        // An Edit that left the password alone: approving it keeps the login's own (this copy may be older).
        entry.keepsPassword = editOf != nil && keepsPassword
        // What it changes: approving it sets only those (SPEC.md 6.20). Never none, which reads as an edit from before.
        if editOf != nil { entry.changes = changes.isEmpty ? ["password"] : changes }
        // Into the shared logins (Add's "Save to", an Edit of a shared login, or no vault of its own): their owner gets it.
        let shared = membership != nil && (toShared ?? !hasVault)
        // The home in front now, taken once: the save goes where it was asked, and is said only there.
        let at = home
        do {
            try await quick.lockedAdd(entry, main: at.store.main, toShared: shared)
            guard home === at else { return true }
            notice = editOf != nil ? tr("Saved. Approve it at next unlock.") : tr("Saved. Joins the vault at next unlock.")
            if shared { memberSaved() }
            refreshUnsynced()
            Haptics.success()
            return true
        } catch is AuthCancelled {
            return false
        } catch {
            self.error = FailureText.describe(error)
            return false
        }
    }

    // MARK: unlocked edits

    func save(_ e: Entry) {
        guard let device else { return }
        Task {
            do { try await device.save(e); noteSaved(e.id) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// Retire `e`, or restore it (SPEC.md 6.28): it leaves the list, Get and
    /// AutoFill, and waits under Retired. Nothing else changes.
    func setRetired(_ e: Entry, _ retired: Bool) {
        var x = e
        let now = UInt64(Date().timeIntervalSince1970)
        x.retiredAt = retired ? now : 0
        x.updatedAt = max(now, e.updatedAt + 1)
        save(x)
    }

    /// Label `e` (SPEC.md 6.29): a built-in label or one of the user's own (cleaned), "" for No label. Nothing else changes.
    func setLabel(_ e: Entry, _ label: String) {
        // Built-in names to their key, spaces tidied; over 24 characters is not a label.
        guard let label = cleanLabel(text: label), e.label != label else { return }
        var x = e
        let now = UInt64(Date().timeIntervalSince1970)
        x.label = label
        x.updatedAt = max(now, e.updatedAt + 1)
        save(x)
    }

    /// Entry `id`'s uses and their line ("Used 23 times · mostly on iPhone"), for its detail; nil while locked.
    func usage(_ id: String) -> (EntryUsage, String?)? { device?.usage(id) }

    func delete(_ e: Entry) {
        guard let device else { return }
        Task {
            do { try await device.delete(e) } catch { self.error = FailureText.describe(error) }
        }
    }

    func resolve(_ p: PendingSave, _ r: SaveResolution) {
        guard let device else { return }
        Task {
            do { try await device.resolve(p, r) } catch { self.error = FailureText.describe(error) }
        }
    }

    // MARK: files

    /// The folder the file explorer shows: a file added now goes in it.
    /// "" on the passwords side and at the top.
    var fileFolder = ""

    /// Folders made since unlock that hold no file yet (docs/APP-UI.md
    /// "Files"). Kept in memory only and dropped at lock, so no folder name
    /// is written outside the vault or seen from the decoy: a folder is kept
    /// (and reaches the other devices) with its first file.
    @Published var emptyFolders: Set<String> = []

    /// Every folder the explorer shows; empty ones that now hold files are dropped.
    var fileFolders: Set<String> { FileTree.folders(contents.entries, extra: emptyFolders) }

    /// New folder `name` inside `parent`. Returns its path, or nil for a
    /// name that is empty or already taken there.
    @discardableResult func newFolder(_ name: String, in parent: String) -> String? {
        let path = FileTree.join(parent, name.replacingOccurrences(of: "/", with: "-"))
        guard !path.isEmpty, FileTree.parent(path) == parent, !fileFolders.contains(path) else { return nil }
        emptyFolders.insert(path)
        return path
    }

    /// Rename folder `path` to `name`, with what is inside it. Returns the
    /// new path, or nil when the name is empty or taken.
    @discardableResult func renameFolder(_ path: String, to name: String) -> String? {
        let parent = FileTree.parent(path)
        let new = FileTree.join(parent, name.replacingOccurrences(of: "/", with: "-"))
        guard !new.isEmpty, FileTree.parent(new) == parent else { return nil }
        if new == path { return path }
        guard !fileFolders.contains(new) else { return nil }
        moveFolder(path, to: new)
        return new
    }

    /// Delete folder `path`: its files and folders move up one level.
    func deleteFolder(_ path: String) {
        moveFolder(path, to: FileTree.parent(path))
    }

    private func moveFolder(_ from: String, to: String) {
        emptyFolders = Set(emptyFolders.map { FileTree.moved($0, from: from, to: to) }.filter { !$0.isEmpty })
        let changed = FileTree.movedFiles(contents.entries, from: from, to: to)
        guard let device, !changed.isEmpty else { return }
        Task {
            do { try await device.saveAll(changed) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// Move one file or note into `folder`.
    func moveFile(_ e: Entry, to folder: String) {
        guard let old = FileTree.folder(e), old != folder else { return }
        save(FileTree.placed(e, in: folder))
    }

    /// The folders a file may move to: the top, then every folder by path.
    var moveTargets: [String] {
        [""] + fileFolders.sorted { $0.localizedStandardCompare($1) == .orderedAscending }
    }

    /// The file picker's answer: read the file and show the add form, or
    /// say that it is too large. Locked (the locked home's + File, with a
    /// vault of its own): the locked file form, saved into the inbox.
    func pickedFile(_ result: Result<URL, Error>) {
        guard device != nil || hasVault, case .success(let url) = result else { return }
        // The home in front and what is open in it, as they are when the file was picked.
        let at = home, open = device
        Task {
            do {
                let draft = try await Task.detached { () -> FileDraft in
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    // Refused by its size before it is read into memory.
                    if let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize, UInt64(size) > maxFileSize() {
                        throw FileError.tooLarge
                    }
                    let data = try Data(contentsOf: url)
                    guard UInt64(data.count) <= maxFileSize() else { throw FileError.tooLarge }
                    let mime = UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? ""
                    return FileDraft(name: url.lastPathComponent, mime: mime, data: data)
                }.value
                // (Another home in front, or another vault open, since: the form is not shown in it.)
                guard self.home === at, self.device === open else { return }
                if self.device != nil || self.hasVault { self.fileDraft = draft }
            } catch {
                self.error = FailureText.describe(error)
            }
        }
    }

    /// Files from outside the app: Open With, the share sheet, a drop on
    /// the window or the Dock icon. A folder brings the files in it (at most
    /// `DroppedFiles.limit`), each in a vault folder of the same path. Each
    /// file is read when it is saved; a copy the system made inside Vulti's
    /// own folders (the iPhone's Inbox) is deleted at once.
    /// - Unlocked: one file on its own opens the file form; anything more is
    ///   saved file by file, into the folder the explorer shows.
    /// - Locked with a vault: one user check for the whole drop, then each
    ///   file is a locked save in the inbox (an unsynced change).
    /// - Locked with no vault of its own: held in memory until the next unlock.
    func receiveFiles(_ urls: [URL]) {
        let urls = urls.filter(\.isFileURL)
        guard !urls.isEmpty else { return }
        // The home in front and what is open in it, as they are when the files were dropped:
        // after each wait below, the drop goes on only while they are still that.
        let at = home, open = device
        Task {
            let (items, skipped) = await Task.detached { DroppedFiles.expand(urls) }.value
            guard self.home === at, self.device === open else { return }
            guard let first = items.first else { self.notice = tr("Nothing to add: the folder is empty."); return }
            let fromFolder = items.contains { !$0.folder.isEmpty }
            // One file on its own: the file form, locked (into the inbox) or not.
            if self.device != nil || self.hasVault, items.count == 1, !fromFolder {
                switch await Task.detached(operation: { Result { try AppModel.readDropped(first) } }).value {
                case .success(let d): if self.home === at, self.device === open { self.fileDraft = d }
                case .failure(let e): self.error = FailureText.describe(e)
                }
            } else if self.device != nil || (self.hasVault && self.quick != nil) {
                await self.saveDropped(items, skipped: skipped)
            } else {
                // No vault of its own to queue into: held until the next unlock.
                let read = await Task.detached { items.prefix(20).map { i in Result { try AppModel.readDropped(i) } } }.value
                guard self.home === at, self.device === open else { return }
                let drafts = read.compactMap { try? $0.get() }
                if drafts.isEmpty {
                    if case .failure(let e)? = read.first { self.error = FailureText.describe(e) }
                    return
                }
                self.pendingFiles = drafts
                self.notice = drafts.count == 1 ? tr("Unlock to add the file.") : tr("Unlock to add the files.")
            }
        }
    }

    /// One dropped file, read into memory (at most the file size limit).
    nonisolated static func readDropped(_ item: DroppedFiles.Item) throws -> FileDraft {
        let scoped = item.root.startAccessingSecurityScopedResource()
        defer {
            if scoped { item.root.stopAccessingSecurityScopedResource() }
            if item.folder.isEmpty { AppModel.dropOwnCopy(item.url) }
        }
        if let size = try item.url.resourceValues(forKeys: [.fileSizeKey]).fileSize, UInt64(size) > maxFileSize() {
            throw FileError.tooLarge
        }
        let data = try Data(contentsOf: item.url)
        guard UInt64(data.count) <= maxFileSize() else { throw FileError.tooLarge }
        let mime = UTType(filenameExtension: item.url.pathExtension)?.preferredMIMEType ?? ""
        return FileDraft(name: item.url.lastPathComponent, mime: mime, data: data, folder: item.folder)
    }

    /// Several files, or a folder: each read and saved in turn, so a big
    /// folder is never all in memory. Locked: one user check first, and
    /// each is a locked save.
    private func saveDropped(_ items: [DroppedFiles.Item], skipped: Int) async {
        let device = self.device
        let quick = self.quick, main = store.main, blobs = store.blobs, here = fileFolder
        if device == nil {
            guard let quick else { return }
            do { try await quick.fileDropCheck(count: items.count, first: items[0].url.lastPathComponent) }
            catch is AuthCancelled { return }
            catch { self.error = FailureText.describe(error); return }
        }
        var saved = 0, failed = 0
        var lastError: Error?
        for item in items {
            do {
                let d = try await Task.detached { try AppModel.readDropped(item) }.value
                if let device {
                    _ = try await device.addFile(d.data, name: d.name, mime: d.mime, label: "", notes: "",
                                                 folder: DroppedFiles.join(here, d.folder))
                } else if let quick {
                    try await quick.lockedAddFile(d.data, name: d.name, mime: d.mime, folder: d.folder, main: main, blobs: blobs)
                }
                saved += 1
            } catch {
                failed += 1
                lastError = error
            }
        }
        // (Another home in front, or the vault locked, since: said only where it was saved.)
        guard store.main.dir == main.dir, self.device === device else { return }
        if device == nil { refreshUnsynced() }
        var line = device != nil
            ? Words.sentence(trn(saved, "{0} files added"))
            : trn(saved, "{0} files saved. They join the vault at next unlock.")
        if skipped > 0 { line += " " + Words.sentence(trn(skipped, "{0} more left out: {1} at most at a time", DroppedFiles.limit)) }
        if saved > 0 { notice = line }
        if let lastError {
            self.error = trn(failed, "{0} files were not added") + ": " + FailureText.describe(lastError)
        }
    }

    private func offerFiles(_ drafts: [FileDraft]) async {
        guard let device else { return }
        if drafts.count == 1 && drafts[0].folder.isEmpty { fileDraft = drafts[0]; return }
        for d in drafts {
            do { _ = try await device.addFile(d.data, name: d.name, mime: d.mime, label: "", notes: "",
                                              folder: DroppedFiles.join(fileFolder, d.folder)) }
            catch { self.error = FailureText.describe(error) }
        }
    }

    /// A file the system copied into Vulti's own folders to open it
    /// (Documents/Inbox, tmp): it is in the vault now, so no plain copy stays.
    /// iPhone only: the Mac app is not sandboxed, so its "Documents" is the
    /// user's own, and a file dropped from there must stay where it was.
    nonisolated static func dropOwnCopy(_ url: URL) {
        #if os(iOS)
        let fm = FileManager.default
        let own = [fm.urls(for: .documentDirectory, in: .userDomainMask).first,
                   fm.temporaryDirectory]
            .compactMap { $0?.standardizedFileURL.path }
        let path = url.standardizedFileURL.path
        guard own.contains(where: { path.hasPrefix($0 + "/") }) else { return }
        try? fm.removeItem(at: url)
        #endif
    }

    // MARK: password import

    /// The CSV picker's answer: read and plan the import, then show it.
    func pickedImport(_ result: Result<URL, Error>) {
        guard let open = device, case .success(let url) = result else { return }
        let existing = contents.entries
        Task {
            do {
                let plan = try await Task.detached { () -> ImportPlan in
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    if let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size > 32 << 20 {
                        throw ImportError.tooLarge
                    }
                    return try PasswordImport.plan(try Data(contentsOf: url), existing: existing)
                }.value
                // (The plan was made against that vault's logins: shown only while it is still the one open.)
                if self.device === open { self.importDraft = ImportDraft(file: url, source: url.lastPathComponent, plan: plan) }
            } catch {
                self.error = FailureText.describe(error)
            }
        }
    }

    /// An app exchange (Passwords > Export to app) arrived. The token is
    /// held, never the passwords, until a vault is unlocked to import into.
    func receiveExchange(_ token: UUID) {
        guard token != lastExchange else { return }
        lastExchange = token
        guard device != nil else {
            pendingExchange = token
            notice = tr("Unlock to finish the import.")
            return
        }
        fetchExchange(token)
    }

    private func fetchExchange(_ token: UUID) {
        pendingExchange = nil
        guard #available(iOS 26.0, macOS 26.0, *) else { return }
        // The vault open when the import was asked for: it goes to that one, or nowhere.
        let open = device
        Task {
            do {
                let data = try await CredentialExchange.fetch(token)
                guard let now = self.device, now === open else { return }
                let plan = CredentialExchange.plan(data, existing: self.contents.entries)
                let name = data.exporterDisplayName.isEmpty ? tr("Another app") : data.exporterDisplayName
                self.importDraft = ImportDraft(file: nil, source: name, plan: plan)
            } catch {
                self.error = tr("The import did not arrive. Export again from the other app.")
            }
        }
    }

    /// Import on the sheet: every new entry in one save, skipping any that
    /// reached the vault since the sheet opened. The number saved, or nil.
    func importEntries(_ d: ImportDraft) async -> Int? {
        guard let device else { return nil }
        let fresh = PasswordImport.notIn(contents.entries, d.plan.entries)
        do { try await device.saveAll(fresh); return fresh.count } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    // MARK: importing one-time codes (Google Authenticator, Aegis, 2FAS, ...)

    /// Codes gathered to import, from scanned Google transfer QR codes
    /// (several in a row) or an authenticator app's export file.
    struct CodeImportState: Identifiable {
        let id = UUID()
        var source: String
        var codes: [Totp] = []
        var skipped: [SkippedCode] = []
        /// Google transfer batches seen, by batch id: the indexes in and the
        /// size, so the scanner knows when an export is complete.
        var batches: [UInt32: (have: Set<UInt32>, size: UInt32)] = [:]
        /// issuer\0account\0secret of every code held, to drop a re-scan.
        var seen: Set<String> = []
        /// A batch has been started but not every QR of it scanned yet.
        var batchIncomplete: Bool { batches.contains { $0.value.have.count < Int($0.value.size) } }
    }

    @Published var codeImport: CodeImportState?
    /// How many codes the last import added, for the done sheet.
    @Published var codeImportDone: Int?

    private static func codeKey(_ t: Totp) -> String {
        "\(t.issuer.lowercased())\u{0}\(t.account.lowercased())\u{0}\(t.secret.uppercased())"
    }

    /// Start gathering codes (Settings → Import codes).
    func beginCodeImport(source: String) {
        codeImportDone = nil
        codeImport = CodeImportState(source: source)
    }

    /// A scanned QR while importing codes: a Google transfer QR (one of
    /// several) or a single `otpauth://` link. Returns an error line for the
    /// scanner to show, or nil when it was taken.
    @discardableResult
    func addImportCode(_ text: String) -> String? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        var state = codeImport ?? CodeImportState(source: tr("Scan"))
        let fresh: [Totp]
        if isCodeTransfer(text: trimmed) {
            guard let batch = try? parseCodeTransfer(uri: trimmed) else { return tr("That transfer code can't be read.") }
            if batch.batchSize > 1 {
                var have = state.batches[batch.batchId]?.have ?? []
                have.insert(batch.batchIndex)
                state.batches[batch.batchId] = (have, batch.batchSize)
            }
            fresh = batch.codes
            state.skipped += batch.skipped
        } else if trimmed.lowercased().hasPrefix("otpauth://") {
            guard let t = try? parseOtpauth(uri: trimmed) else { return tr("That one-time-code link can't be read.") }
            fresh = [t]
        } else {
            return tr("That QR isn't a one-time code.")
        }
        for c in fresh where state.seen.insert(Self.codeKey(c)).inserted { state.codes.append(c) }
        codeImport = state
        return nil
    }

    /// An authenticator app's export file (Aegis, 2FAS, a text file of
    /// otpauth:// links). Replaces anything gathered so far.
    func importCodeFile(_ data: Data, source: String) {
        do {
            let got = try parseCodeExport(data: data)
            var state = CodeImportState(source: source)
            state.codes = got.codes
            state.skipped = got.skipped
            state.seen = Set(got.codes.map(Self.codeKey))
            codeImport = state
        } catch {
            self.error = FailureText.describe(error)
        }
    }

    /// Where each gathered code goes among the current logins.
    func codePlacements() -> [CodePlacement] {
        guard let codeImport else { return [] }
        return planCodeImport(entries: contents.entries, codes: codeImport.codes)
    }

    /// Save the gathered codes: attach each to its login, make a new login
    /// for one with none, and for the codes the user placed by hand
    /// (`choice`: code index → a login id, or "" for a new login) do as
    /// chosen. Returns how many were added, or nil on failure.
    func applyCodeImport(choice: [Int: String]) async -> Int? {
        guard let device, let state = codeImport else { return nil }
        let plan = planCodeImport(entries: contents.entries, codes: state.codes)
        var news: [Entry] = []
        var edits: [Entry] = []
        func attachOrNew(_ code: Totp, to id: String?) {
            if let id, let e = contents.entries.first(where: { $0.id == id }), e.totp == nil, !e.deleted {
                edits.append(EntryList.edited(e, site: e.host, username: e.username, password: e.password,
                                              notes: e.notes, quick: e.quick, totp: code))
                return
            }
            let site = CodeMatch.site(code.issuer)
            news.append(EntryList.new(site: site, username: code.account, password: "", quick: !site.isEmpty, totp: code))
        }
        for (i, code) in state.codes.enumerated() {
            switch plan[i] {
            case .alreadyThere: continue
            case .attach(let id): attachOrNew(code, to: id)
            case .newLogin: attachOrNew(code, to: nil)
            case .place:
                // Unresolved placements default to a new login, so nothing is lost.
                let chosen = choice[i]
                attachOrNew(code, to: (chosen?.isEmpty ?? true) ? nil : chosen)
            }
        }
        do {
            if !news.isEmpty { try await device.saveAll(news) }
            for e in edits { try await device.save(e) }
            return news.count + edits.count
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    // MARK: one-time-code setup links

    /// An otpauth:// link: a site's "set up two-factor" link or QR, sent
    /// here because Vulti is picked under "Set Up Codes In". The code is
    /// held in memory until a vault is unlocked to add it to.
    func receiveOtpauth(_ url: URL) {
        guard url.scheme?.lowercased() == "otpauth" else { return }
        guard let t = try? parseOtpauth(uri: url.absoluteString) else {
            error = tr("That link isn't a one-time-code setup link.")
            return
        }
        receiveSetupCode(t)
    }

    /// A setup code to put on a login: "Add code to" now, or after the
    /// next unlock (held in memory meanwhile).
    func receiveSetupCode(_ t: Totp) {
        guard device != nil else {
            pendingCode = t
            notice = tr("Unlock to finish adding the code.")
            return
        }
        codeDraft = CodeDraft(totp: t)
    }

    /// Puts the setup link's code on `e`, replacing any code it had.
    func addCode(_ t: Totp, to e: Entry) {
        save(EntryList.edited(e, site: e.host, username: e.username, password: e.password, notes: e.notes,
                              quick: e.quick, totp: t))
    }

    /// After an import: the plain-text CSV goes to the Trash (or, where
    /// there is none, is deleted). True when it is gone.
    func discardImportFile(_ url: URL) -> Bool {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        do {
            #if os(macOS)
            try FileManager.default.trashItem(at: url, resultingItemURL: nil)
            #else
            try FileManager.default.removeItem(at: url)
            #endif
            return true
        } catch {
            self.error = FailureText.describe(error)
            return false
        }
    }

    /// Save on the file form. Returns the new entry's id.
    func addFile(_ d: FileDraft, label: String, notes: String) async -> String? {
        guard let device else { return await addFileLocked(d, label: label, notes: notes) }
        do {
            return try await device.addFile(d.data, name: d.name, mime: d.mime, label: label, notes: notes, folder: fileFolder).id
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// The file form's Save while locked (a file dropped on the locked app):
    /// the user check, then a locked save in the inbox. Returns the new
    /// entry's id, or nil when it was not saved.
    private func addFileLocked(_ d: FileDraft, label: String, notes: String) async -> String? {
        guard hasVault, let quick else { return nil }
        // The home in front now, taken once: the save goes where it was asked.
        let main = store.main, blobs = store.blobs
        do {
            try await quick.fileDropCheck(count: 1, first: d.name)
            try await quick.lockedAddFile(d.data, name: d.name, mime: d.mime, label: label, notes: notes,
                                          main: main, blobs: blobs)
            // (Said only in the home it was saved in.)
            guard store.main.dir == main.dir else { return d.id.uuidString }
            notice = tr("Saved. Joins the vault at next unlock.")
            refreshUnsynced()
            return d.id.uuidString
        } catch is AuthCancelled {
            return nil
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// Photos from the camera, the photo library or Continuity Camera, as
    /// the picker gave them (in memory). Each is re-encoded without its
    /// metadata (`Photos.clean`). One photo opens the file form, like a
    /// picked file; several are each saved at once as their own file entry.
    func addPhotos(_ photos: [Data]) async {
        guard let device, !photos.isEmpty else { return }
        let when = Date()
        let cleaned: [(Int, Result<Data, Error>)] = await Task.detached {
            photos.enumerated().map { i, d in (i, Result { try Photos.clean(d) }) }
        }.value
        // (Locked, or another vault open, since: the photos are not put before another vault.)
        guard self.device === device else { return }
        let good = cleaned.compactMap { i, r in (try? r.get()).map { (i, $0) } }
        let failed = cleaned.count - good.count
        if photos.count == 1, let (_, data) = good.first {
            fileDraft = FileDraft(name: Photos.name(at: when), mime: Photos.mime, data: data)
            return
        }
        var added = 0
        for (i, data) in good {
            do {
                _ = try await device.addFile(data, name: Photos.name(at: when, index: i), mime: Photos.mime, label: "", notes: "", folder: fileFolder)
                added += 1
            } catch {
                self.error = FailureText.describe(error)
            }
        }
        if added > 0 { notice = trn(added, "{0} photos added") }
        if failed > 0 { error = trn(failed, "{0} photos could not be read") }
    }

    /// The decrypted image of a photo entry, for its detail. In memory only.
    func imageData(_ e: Entry) async -> Data? {
        guard let device, let f = e.file, Photos.isImage(f), isHere(e) else { return nil }
        return try? await device.fileData(e)
    }

    // MARK: SSH keys (docs/SPEC.md 6.31)

    /// Another device asks this one to sign with it: the sheet.
    @Published var sshAsk: SshAsks.Incoming?
    /// "Allow for 15 minutes" in force: the banner.
    @Published var sshAllowances: [SshAsks.Allowance] = []

    /// At launch: asks arrive over the sessions between this vault's devices.
    func setUpSshAsks() {
        let dir = store.deviceDir, homes = homes
        SshAsks.shared.useKeys { SshKeyList.load(dir) }
        // An ask is of the vault its key is in: that vault's mark on it, and the
        // share kept in that home answers. No unlock: the kept share, one user check.
        SshAsks.shared.useMarks { n in homes.home(n)?.mark }
        SshAsks.shared.useShares { [weak self] reason, n in
            guard let tier = await self?.sshTier(n) else { throw AuthCancelled() }
            return try await tier.sshShare(reason: reason)
        }
        SshAsks.shared.onAsk({ [weak self] ask in
            Task { @MainActor in
                guard let self, self.sshAsk == nil else { return }
                self.sshAsk = ask
                Haptics.tap()
            }
        }, gone: { [weak self] id in
            Task { @MainActor in if self?.sshAsk?.id == id { self?.sshAsk = nil } }
        })
        SshAsks.shared.onAllowances { [weak self] all in Task { @MainActor in self?.sshAllowances = all } }
    }

    /// The quick tier of home `n`, which keeps that vault's signing share.
    private func sshTier(_ n: Int) -> QuickTier? { homes.home(n).flatMap { quick(of: $0) } }

    /// The sheet's Sign once, Allow for 15 minutes or Decline (also its dismissal).
    func answerSsh(_ choice: SshAsks.Answer) {
        guard let ask = sshAsk else { return }
        sshAsk = nil
        // This device's id in the vault the key is in.
        // (The key's home went since: answered as declined, never from the home in front.)
        guard let of = homes.home(ask.home), let me = of.main.mainRoster()?.device else {
            Task { await SshAsks.shared.answer(ask.id, .decline, me: deviceId) }
            return
        }
        Task { await SshAsks.shared.answer(ask.id, choice, me: me) }
    }

    /// Whether this vault's devices can make keys that two of them sign with.
    var canCoSign: Bool { stored.map { $0.share.hasSigningRoot() && !$0.isOneDevice && !$0.isDecoy } ?? false }

    /// A vault from before the signing root: its next key change makes one.
    var needsKeyChangeToCoSign: Bool { stored.map { !$0.share.hasSigningRoot() && !$0.isOneDevice && !$0.isDecoy } ?? false }

    /// "New key for two devices": the item's fields. Needs no other device.
    func newSshCoSignedKey() -> [String: String]? {
        guard canCoSign, let share = stored?.share else { return nil }
        do {
            let key = try share.sshNewKey()
            // Never the vault's name: a public key's comment is public.
            let line = try sshAuthorizedKey(blob: key.publicKey, comment: "vulti")
            return ["public_key": line, sshSignerField(): sshSignerTwo(), sshKeyIdField(): key.keyId.hex]
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// "New key on this Mac": a signing key made in this device's hardware.
    /// Returns the item's fields, the public key and which device signs;
    /// the key itself stays in this device's keychain. nil: not made.
    func newSshDeviceKey() -> [String: String]? {
        guard deviceId != 0 else { return nil }
        do {
            let made = try SshDeviceKeys.create(store.secrets)
            let line = try sshAuthorizedKey(blob: made.blob, comment: platform.deviceName)
            return ["public_key": line, sshSignerField(): SshListedKey.deviceSigner(deviceId)]
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// Whether the SSH key item's key is in this device's hardware.
    func signsHere(_ fields: [String: String]) -> Bool {
        deviceId != 0 && fields[sshSignerField()] == SshListedKey.deviceSigner(deviceId)
    }

    /// The key of an SSH item made here is no longer wanted (its form was
    /// cancelled, or the item deleted): it leaves this device's keychain.
    func dropSshDeviceKey(_ fields: [String: String]) {
        guard signsHere(fields), let line = fields["public_key"], let blob = try? sshKeyBlob(line: line) else { return }
        SshDeviceKeys.delete(store.secrets, blob: blob)
    }

    // MARK: items

    /// Save on a new item's form (unlocked only). Returns the new entry's id.
    func addItem(kind: String, title: String, fields: [String: String], notes: String,
                 folder: String = "") async -> String? {
        guard let device else { return nil }
        let entry = Items.new(kind: kind, title: title, fields: fields, notes: notes, folder: folder)
        do {
            try await device.save(entry)
            noteSaved(entry.id)
            Haptics.success()
            return entry.id
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// Save on a card's or ID's form (add or edit, unlocked only) with the
    /// photos it took: each new photo is cleaned like any photo
    /// (`Photos.clean`) and saved as a photo file entry in "Scans" before the
    /// item, and the photos removed on the form are deleted. False: not saved.
    func saveItem(_ entry: Entry, photos: [Data], removing: [String]) async -> Bool {
        guard let device else { return false }
        let cleaned: [Data?] = await Task.detached { photos.map { try? Photos.clean($0) } }.value
        do {
            let saved = try await device.saveItem(entry, photos: cleaned.compactMap { $0 }, removing: removing)
            noteSaved(saved.id)
            Haptics.success()
        } catch {
            self.error = FailureText.describe(error)
            return false
        }
        let failed = cleaned.filter { $0 == nil }.count
        if failed > 0 { error = trn(failed, "{0} photos could not be read") }
        return true
    }

    /// Delete a card or ID with the photos it lists (any other item: as `delete`).
    func deleteItem(_ e: Entry) {
        guard let device else { return }
        Task {
            do { try await device.deleteItem(e) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// The locked item form's Save (a card, ID, Wi-Fi network, note or SSH
    /// key from the locked home's +): the same user check as a locked login
    /// Add, then the new item goes into this device's own vault's inbox with
    /// its unsynced note. It joins the vault at the next unlock or automatic
    /// sync. False: not saved (cancelled, or no vault of its own here).
    func addItemLocked(kind: String, title: String, fields: [String: String], notes: String, photos: [Data] = []) async -> Bool {
        guard device == nil else {
            let entry = Items.new(kind: kind, title: title, fields: fields, notes: notes)
            return photos.isEmpty ? await addItem(kind: kind, title: title, fields: fields, notes: notes) != nil
                : await saveItem(entry, photos: photos, removing: [])
        }
        guard let quick, hasVault else { return false }
        // The home in front now, taken once: the save goes where it was asked.
        let main = store.main, blobs = store.blobs
        let entry = Items.new(kind: kind, title: title, fields: fields, notes: notes)
        // Cleaned as an unlocked save's are; one that does not read is left out, and said so.
        let cleaned: [Data?] = await Task.detached { photos.map { try? Photos.clean($0) } }.value
        let failed = cleaned.filter { $0 == nil }.count
        do {
            try await quick.lockedAddItem(entry, photos: cleaned.compactMap { $0 }, main: main, blobs: blobs)
            // (Said only in the home it was saved in.)
            guard store.main.dir == main.dir else { return true }
            if failed > 0 { error = trn(failed, "{0} photos could not be read") }
            notice = tr("Saved. Joins the vault at next unlock.")
            refreshUnsynced()
            return true
        } catch is AuthCancelled {
            return false
        } catch {
            self.error = FailureText.describe(error)
            return false
        }
    }

    /// Save on a shared note's Edit (SPEC.md 6.11): the note as edited goes
    /// to its owner, who reviews it. Only what changed is named. False: not
    /// saved (cancelled, or nothing changed).
    func editSharedNoteLocked(_ found: FoundLogin, title: String, text: String) async -> Bool {
        guard let quick, !found.id.isEmpty else { return false }
        var changes: [String] = []
        if title.trimmingCharacters(in: .whitespaces) != found.site.trimmingCharacters(in: .whitespaces) { changes.append("title") }
        if text != found.notes { changes.append("notes") }
        guard !changes.isEmpty else { return true }
        var entry = Items.new(kind: "note", title: title, fields: [:], notes: text)
        entry.editOf = found.id
        entry.changes = changes
        do {
            try await quick.lockedNoteEdit(entry, main: store.main)
            memberSaved()
            refreshUnsynced()
            return true
        } catch is AuthCancelled {
            return false
        } catch {
            self.error = FailureText.describe(error)
            return false
        }
    }

    /// "On this device" (true) or "Not on this device yet".
    func isHere(_ e: Entry) -> Bool { e.file.map { !missingBlobs.contains($0.blob) } ?? true }

    /// The decrypted file, for Export.
    func fileData(_ e: Entry) async -> Data? {
        guard let device else { return nil }
        do { return try await device.fileData(e) } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    /// A file's bytes for its detail's preview; nil, with no error shown,
    /// when it is not on this device.
    func peekData(_ e: Entry) async -> Data? {
        guard let device, e.file != nil, isHere(e) else { return nil }
        return try? await device.fileData(e)
    }

    private nonisolated static var previewDir: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("vulti-preview", isDirectory: true)
    }

    /// Removes every decrypted copy made for a preview: when a preview
    /// closes, when the vault locks, when the Mac app quits and at app start.
    nonisolated static func clearPreviews() { try? FileManager.default.removeItem(at: previewDir) }

    /// Open: a decrypted copy in the app's temporary directory, for Quick Look.
    func preview(_ e: Entry) async -> URL? {
        let open = device
        guard let file = e.file, let data = await fileData(e), let url = await previewCopy(data, name: file.name) else { return nil }
        // Locked meanwhile: nothing decrypted stays behind.
        // (Or another vault opened since: never this one's file shown in it.)
        guard let now = device, now === open else { Self.clearPreviews(); return nil }
        return url
    }

    /// The decrypted copy Quick Look shows, gone when the preview closes.
    func previewCopy(_ data: Data, name: String) async -> URL? {
        let folder = Self.previewDir.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let url = folder.appendingPathComponent(VaultFiles.safeName(name))
        do {
            try await Task.detached {
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                try data.write(to: url, options: [.atomic, .completeFileProtection])
            }.value
            return url
        } catch {
            self.error = FailureText.describe(error)
            return nil
        }
    }

    // MARK: Add form requests (None found, browser Save)

    /// Shows the Add form; the answer says whether it was saved.
    func requestAdd(_ d: AddDraft) async -> Bool {
        cancelDraft()
        let answer = OneShot<Bool>()
        draftAnswer = answer
        draft = d
        return (try? await answer.wait()) ?? false
    }

    /// The Add form closed.
    func finishDraft(saved: Bool) {
        draftAnswer?.resolve(saved)
        draftAnswer = nil
        draft = nil
    }

    private func cancelDraft() {
        if draft != nil || draftAnswer != nil { finishDraft(saved: false) }
    }

    // MARK: decoy

    /// Ids of what the decoy vault shows: the entries marked "Show in decoy"
    /// and, with `decoyRetired`, every retired login.
    var decoyIds: Set<String> { idSets.decoy }

    /// Settings, "Use retired logins as decoy" (docs/APP-UI.md "Decoy vault").
    var decoyRetired: Bool { contents.decoy?.retired ?? false }

    /// A retired login while "Use retired logins as decoy" is on: its
    /// "Show in decoy" is on and disabled (Settings decides).
    func decoyFixed(_ e: Entry) -> Bool { decoyRetired && e.retiredAt != 0 }

    func setDecoyRetired(_ on: Bool) {
        guard let device else { return }
        Task {
            do { try await device.setDecoyRetired(on) } catch { self.error = FailureText.describe(error) }
        }
    }

    /// The vault's devices for Settings: name, and when each last synced
    /// (as it recorded in the vault; nil if it never has).
    struct DeviceRow: Identifiable {
        let id: UInt8
        let name: String
        let syncedAt: Date?
        let isThis: Bool
    }

    var devices: [DeviceRow] {
        let ids = stored.map { Array($0.roster.keys).sorted() } ?? [1, 2, 3]
        return ids.map { (id: UInt8) in
            let seen = contents.devices.first { $0.id == id }
            let name = seen?.name ?? stored?.names[id] ?? (id == deviceId ? platform.deviceName : tr("Device {0}", id))
            return DeviceRow(id: id, name: name, syncedAt: seen.map { Date(timeIntervalSince1970: TimeInterval($0.syncedAt)) },
                             isThis: id == deviceId)
        }
    }

    /// Settings, Activity: what happened, newest first, and on which device
    /// (docs/APP-UI.md "Activity"). The same in the decoy vault, on what it
    /// holds.
    struct ActivityRow: Identifiable {
        let id: String
        let text: String
        let device: String
        let at: Date
    }

    var activityRows: [ActivityRow] {
        let names = Dictionary(devices.map { ($0.id, $0.name) }, uniquingKeysWith: { a, _ in a })
        return contents.activity.map { e in
            ActivityRow(id: e.id, text: LoginAsks.activityText(e) ?? say(activityLine(event: e)), device: names[e.device] ?? tr("Device {0}", e.device),
                        at: Date(timeIntervalSince1970: TimeInterval(e.at)))
        }
    }

    /// The real vault decides what the decoy vault shows.
    func setDecoy(_ e: Entry, _ on: Bool) {
        guard let device, e.file == nil else { return }
        Task {
            do { try await device.setDecoy(e.id, on) } catch { self.error = FailureText.describe(error) }
        }
    }

    // MARK: rename

    /// Unlocked, on any device: Rename vault. Every other device scans in
    /// turn, as in setup, then all of them move the vault to the new name.
    /// This device locks when it is done. False if `typed` is not a name.
    @discardableResult func renameVault(_ typed: String) -> Bool {
        guard let identity, let stored, let key = quickKey, device != nil,
              let newName = try? normalizeVaultName(name: typed) else { return false }
        let id = begin()
        let store = self.store
        let deviceName = platform.deviceName
        let auth = self.auth
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            var grant: AuthGrant?
            do {
                let g = try await auth.authenticate(reason: tr("Rename vault"))
                grant = g
                let newSlot = try await Task.detached { try store.slot(name: newName, key: key.provider(g)) }.value
                g.invalidate()
                try RenameHost.checkFree(stored: stored, store: store, newSlot: newSlot, newName: newName)
                if stored.isOneDevice {
                    try RenameHost.alone(stored: stored, store: store, newSlot: newSlot)
                    guard id == self.flow else { return }
                    self.lock()
                    self.screen = .finished(title: tr("Renamed"), hint: tr("Unlock with {0} from now on", newName))
                    return
                }
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                let opened = try await RenameHost.run(
                    server: server, identity: identity, stored: stored, store: store,
                    newName: newName, newSlot: newSlot, name: deviceName,
                    showQR: { phone, qr in
                        Task { @MainActor in
                            self.show(.setupQR(slot: phone + 1, qr: qr), id)
                            // The other devices open their scanners (`scan_ask`), once for the run.
                            if id == self.flow { self.askScan("rename") }
                        }
                    },
                    committing: {
                        Task { @MainActor in
                            if id == self.flow { self.endScanAsk() }
                            self.show(.working(title: tr("Renaming vault"), hint: nil, done: false), id)
                        }
                    },
                    joined: self.joinHook(id))
                guard id == self.flow else { return }
                // The vault is under its new name now: lock, then open it again under that name with
                // another device's partial (docs/APP-PROTOCOL.md "Ending unlocked"); left locked, say so.
                self.lock()
                if let opened {
                    let next = self.flow
                    do { try await self.enterUnlocked(opened.stored, opened.unlocked, outcome: nil, grant: nil, next); return }
                    catch { Log.net("rename: reopen: \(error)") }
                }
                self.screen = .finished(title: tr("Renamed"), hint: tr("Unlock with {0} from now on", newName))
            } catch {
                grant?.invalidate()
                // Back to the vault list with a line saying why.
                if id == self.flow {
                    self.stopFlow()
                    self.screen = self.resting
                    if !(error is AuthCancelled || error is CancellationError || (error as? ProtocolError) == .cancelled) {
                        self.error = FailureText.describe(error)
                    }
                }
            }
        }
        return true
    }

    // MARK: add device

    /// Unlocked, on any device: Add device. A new device takes the place of
    /// a lost one: the other device that still has the vault scans, then
    /// the new device. This device locks first, as for Export emergency
    /// key: its open vault holds the key share and roster from before, and
    /// would save them over the new ones with its next edit or sync, also
    /// after a run that failed once this device had saved.
    func addDevice() {
        if emergencyShare != nil { addDeviceWithEmergencyKey(); return }
        if oneDeviceVault { needsCode(tr("Adding a device needs it")) { $0.addDevice() }; return }
        guard let identity, let stored, device != nil else { return }
        let store = self.store
        let deviceName = platform.deviceName
        let auth = self.auth
        let decoyVault = contents.decoy?.vault
        // A two-device vault gets its third device.
        let two = stored.isTwoDevice
        // The other device that still has the vault opens its scanner (`scan_ask`): sent
        // before the lock, which closes this device's links.
        let ask = CodePieces.shared.askScan(for: "add", by: deviceName, mark: home.mark)
        lock()
        let id = begin()
        scanAskOut = ask
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            do {
                let g = try await auth.authenticate(reason: tr("Add a device"))
                g.invalidate()
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                let added = try await AddDeviceHost.run(
                    server: server, identity: identity, stored: stored, store: store,
                    decoyVault: decoyVault, name: deviceName,
                    showQR: { step, qr in
                        let title = step == 1 ? tr("Scan with your other device") : tr("Now scan with the new device")
                        Task { @MainActor in
                            // The other device has scanned: the new device's turn.
                            if step != 1, id == self.flow { self.endScanAsk() }
                            self.show(.showQR(title: title, qr: qr), id)
                        }
                    },
                    working: { title in
                        Task { @MainActor in self.show(.working(title: title, hint: nil, done: false), id) }
                    },
                    progress: self.joinHook(id))
                guard id == self.flow else { return }
                // This device's key share changed (it locked before the run, so this lock only ends
                // the run: its task, its server). Then open it again with another device's partial
                // (docs/APP-PROTOCOL.md "Ending unlocked"); left locked, say so.
                let join = self.join
                self.lock()
                if let opened = added.opened {
                    let next = self.flow
                    do { try await self.enterUnlocked(opened.stored, opened.unlocked, outcome: nil, grant: nil, next); return }
                    catch { Log.net("add device: reopen: \(error)") }
                }
                self.join = join?.completed()
                self.screen = .finished(title: tr("Device added"),
                                        hint: two ? tr("The vault has three devices now. Any two open it; an emergency key is optional")
                                                  : tr("Your lost device can no longer unlock the vault"))
            } catch {
                self.fail(error, id)
            }
        }
    }

    // MARK: settings

    /// Delete vault, from the vault or its decoy: removes its home from
    /// this device (both slots, every file, its blobs). The other home, if
    /// any, stays where it is, under its number, and comes to the front.
    func deleteVault() {
        guard stored != nil else { return }
        let open = device
        lock()
        removeHome(open)
    }

    /// The locked home of a vault that a (+) join saved here and that was
    /// never opened here (`homes/<n>/unopened`) offers "Remove this vault":
    /// that home only, through the same removal as Delete vault.
    var canRemoveUnopened: Bool { device == nil && screen == .locked && home.store.isUnopened }
    func removeUnopened() {
        guard canRemoveUnopened, frontHolds == 0, !auth.inProgress else { return }
        stopFlow()
        removeHome(nil)
    }

    private func removeHome(_ open: UnlockedDevice?) {
        let homes = self.homes, gone = home
        screen = .loading
        stopAutoSync()
        // Nothing kept for the deleted home outlives it: its quick tier
        // names a folder that is going (no folder is renamed, and a later
        // (+) may make that number again), and a code that comes back is
        // for a home that is gone.
        let tiers = Array(quicks.values)
        quicks = [:]
        quick = nil
        codesFrom.clear()
        let goneMark = gone.mark
        Task {
            let two = homes.count > 1, number = gone.number
            // Nothing still writes for that home when its folder goes: a
            // store being rebuilt after a Get, the unlocked device's own
            // rebuild. (What is not waited for is stopped by the home's
            // gate, which every writer asks: `HomeGate`.)
            for t in tiers { await t.settled() }
            await open?.rebuildSettled()
            let whole = await Task.detached { homes.remove(gone) }.value
            // Its passkeys leave the system's list; the other vault's, now the active one, are listed.
            PasskeyList.clear(mark: goneMark, active: true)
            if two { PasskeyList.activate(homes.front.main, leaving: nil) }
            // And its SSH keys the agent's list. (The other home keeps its number.)
            SshKeyList.clear(home: number, dir: homes.dir)
            HeldLog.forget(mark: goneMark)
            FoldedLabels.clear(mark: goneMark)
            self.cosign?.vaultDeleted()
            // The homes were built again: nothing of the old ones is kept.
            self.quicks = [:]
            self.adopt(homes.front)
            self.screen = self.resting
            // A deleted vault that may be back is never passed over in silence.
            if !whole { self.notice = tr("Vulti could not clear the old vault. Restart Vulti and try again.") }
            self.startAutoSync()
        }
    }
}
