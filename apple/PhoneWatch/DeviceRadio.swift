// This device's radios for the nearby check (docs/SPEC.md 6.35 "The nearby
// check"): UWB by Nearby Interaction, and Bluetooth LE where either device
// has no UWB. A watch cannot advertise, so the phone does and the watch
// listens. Built into the iPhone app and the watch app.
@preconcurrency import CoreBluetooth
import Foundation
import NearbyInteraction

#if targetEnvironment(simulator)
/// The simulators have no radios. Only a simulator build has this one.
final class DeviceRadio: NearRadio, @unchecked Sendable {
    func ranging() async -> NearRanging? { nil }
    func hears(_ token: Data, within seconds: Double) async -> Bool { true }
    func advertise(_ token: Data, for seconds: Double) async -> Bool { true }
}
#else
final class DeviceRadio: NearRadio, @unchecked Sendable {
    private let lock = NSLock()
    private var ble: BluetoothNear?

    func ranging() async -> NearRanging? {
        guard NISession.deviceCapabilities.supportsPreciseDistanceMeasurement, !UWBRanging.refused else { return nil }
        return UWBRanging()
    }

    func hears(_ token: Data, within seconds: Double) async -> Bool {
        await bluetooth().hears(CBUUID(data: token), within: seconds)
    }

    func advertise(_ token: Data, for seconds: Double) async -> Bool {
        #if os(iOS)
        return await bluetooth().advertise(CBUUID(data: token), for: seconds)
        #else
        return false
        #endif
    }

    /// Made at its first use: that is when the system asks for Bluetooth.
    private func bluetooth() -> BluetoothNear {
        lock.withLock {
            if let b = ble { return b }
            let b = BluetoothNear()
            ble = b
            return b
        }
    }
}

/// One Nearby Interaction session.
private final class UWBRanging: NSObject, NearRanging, NISessionDelegate, @unchecked Sendable {
    /// The user said no to Nearby Interactions on this device: Bluetooth is left.
    private static let refusedLock = NSLock()
    nonisolated(unsafe) private static var _refused = false
    static var refused: Bool { refusedLock.withLock { _refused } }

    let token: Data
    private let session = NISession()
    private let lock = NSLock()
    private var limit = 0.0
    private var peer: NIDiscoveryToken?
    private let done = OneShot<Bool>()

    override init() {
        token = session.discoveryToken.flatMap {
            try? NSKeyedArchiver.archivedData(withRootObject: $0, requiringSecureCoding: true)
        } ?? Data()
        super.init()
        session.delegateQueue = DispatchQueue(label: "vulti.near.uwb")
        session.delegate = self
    }

    func comes(within metres: Double, of peer: Data, for seconds: Double) async -> Bool {
        defer { session.invalidate() }
        guard let t = try? NSKeyedUnarchiver.unarchivedObject(ofClass: NIDiscoveryToken.self, from: peer) else { return false }
        lock.withLock { limit = metres; self.peer = t }
        session.run(NINearbyPeerConfiguration(peerToken: t))
        return (try? await withTimeout(seconds) { [done] in try await done.wait() }) ?? false
    }

    func session(_ session: NISession, didUpdate nearbyObjects: [NINearbyObject]) {
        let (limit, peer) = lock.withLock { (self.limit, self.peer) }
        guard let o = nearbyObjects.first(where: { $0.discoveryToken == peer }), let d = o.distance else { return }
        Log.net("near: \(d) m by UWB")
        if Double(d) <= limit { done.resolve(true) }
    }

    func session(_ session: NISession, didRemove nearbyObjects: [NINearbyObject], reason: NINearbyObject.RemovalReason) {
        // Lost for a moment: ranging starts again while the check lasts.
        if reason == .timeout, let c = session.configuration { session.run(c) }
    }

    func session(_ session: NISession, didInvalidateWith error: Error) {
        Log.net("near: UWB ended: \(error)")
        if (error as? NIError)?.code == .userDidNotAllow { Self.refusedLock.withLock { Self._refused = true } }
        done.resolve(false)
    }
}

/// Bluetooth LE: a token as the one service of an advertisement, no connection.
private final class BluetoothNear: NSObject, CBCentralManagerDelegate, CBPeripheralManagerDelegate, @unchecked Sendable {
    /// About 3 m between a phone in the hand and a watch on the other wrist.
    /// Not measured on every model (docs/SPEC.md 6.35): each check logs what it heard.
    private static let nearest = -65
    private let queue = DispatchQueue(label: "vulti.near.ble")
    private var central: CBCentralManager?
    #if os(iOS)
    private var peripheral: CBPeripheralManager?
    private var advertising = 0
    #endif
    private var wanted: (uuid: CBUUID, done: OneShot<Bool>)?

    func hears(_ uuid: CBUUID, within seconds: Double) async -> Bool {
        let done = OneShot<Bool>()
        queue.async { [self] in
            wanted = (uuid, done)
            if central == nil { central = CBCentralManager(delegate: self, queue: queue) } else { scan() }
        }
        let ok = (try? await withTimeout(seconds) { try await done.wait() }) ?? false
        queue.async { [self] in
            guard wanted?.done === done else { return }
            wanted = nil
            if central?.state == .poweredOn { central?.stopScan() }
        }
        return ok
    }

    private func scan() {
        guard let wanted, let central else { return }
        switch central.state {
        case .poweredOn:
            central.scanForPeripherals(withServices: [wanted.uuid], options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
        case .unknown, .resetting: break
        default: wanted.done.resolve(false)
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) { scan() }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi: NSNumber) {
        guard let wanted, (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID])?.contains(wanted.uuid) == true else { return }
        let r = rssi.intValue
        Log.net("near: token at \(r) dBm")
        // 127: not measured.
        if r != 127, r >= Self.nearest { wanted.done.resolve(true) }
    }

    #if os(iOS)
    private var onAir: CBUUID?

    func advertise(_ uuid: CBUUID, for seconds: Double) async -> Bool {
        let n: Int = await withCheckedContinuation { c in
            queue.async { [self] in
                advertising += 1
                onAir = uuid
                if peripheral == nil { peripheral = CBPeripheralManager(delegate: self, queue: queue) } else { startAdvertising() }
                c.resume(returning: advertising)
            }
        }
        try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
        return await withCheckedContinuation { c in
            queue.async { [self] in
                let ok = peripheral?.state == .poweredOn
                // A later check's token stays on the air.
                if n == advertising, ok { peripheral?.stopAdvertising(); onAir = nil }
                c.resume(returning: ok)
            }
        }
    }

    private func startAdvertising() {
        guard let onAir, let peripheral, peripheral.state == .poweredOn else { return }
        peripheral.stopAdvertising()
        peripheral.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [onAir]])
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) { startAdvertising() }
    #else
    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {}
    #endif
}
#endif
