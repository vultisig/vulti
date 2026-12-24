import Foundation

/// A value delivered once, awaited by one task. Cancelling the waiting task
/// fails the wait with `ProtocolError.cancelled`.
final class OneShot<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var result: Result<T, Error>?
    private var continuation: CheckedContinuation<T, Error>?

    init() {}

    func resolve(_ value: T) { complete(.success(value)) }

    /// The value, if it was delivered; does not wait.
    var value: T? {
        lock.lock(); defer { lock.unlock() }
        if case .success(let v) = result { return v }
        return nil
    }
    func fail(_ error: Error) { complete(.failure(error)) }

    func complete(_ r: Result<T, Error>) {
        lock.lock()
        guard result == nil else { lock.unlock(); return }
        result = r
        let c = continuation
        continuation = nil
        lock.unlock()
        c?.resume(with: r)
    }

    func wait() async throws -> T {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (c: CheckedContinuation<T, Error>) in
                lock.lock()
                if let r = result {
                    lock.unlock()
                    c.resume(with: r)
                } else {
                    continuation = c
                    lock.unlock()
                }
            }
        } onCancel: {
            fail(ProtocolError.cancelled)
        }
    }
}

/// Incoming inner messages of one connection. Messages are taken by
/// predicate, so a side that receives frames slightly earlier than it needs
/// them (e.g. a relayed peer message) keeps them until asked. An `error`
/// message, a closed connection or a decryption failure fails every waiter.
final class Mailbox: @unchecked Sendable {
    private struct Waiter {
        let id: UUID
        let match: (JSON) -> Bool
        let continuation: CheckedContinuation<JSON, Error>
    }

    private let lock = NSLock()
    private var queue: [JSON] = []
    private var waiters: [Waiter] = []
    private var failure: Error?
    /// Called once, on the first failure.
    var onFail: ((Error) -> Void)? {
        get { lock.lock(); defer { lock.unlock() }; return failHandler }
        set { lock.lock(); failHandler = newValue; lock.unlock() }
    }
    private var failHandler: ((Error) -> Void)?

    /// Messages received and not yet taken.
    var queued: Int { lock.withLock { queue.count } }

    func push(_ message: JSON) {
        if message.t == "error" {
            fail(ProtocolError.remote(message["reason"] as? String ?? "error"))
            return
        }
        lock.lock()
        if let i = waiters.firstIndex(where: { $0.match(message) }) {
            let w = waiters.remove(at: i)
            lock.unlock()
            w.continuation.resume(returning: message)
        } else {
            queue.append(message)
            lock.unlock()
        }
    }

    func fail(_ error: Error) {
        lock.lock()
        let first = failure == nil
        if first { failure = error }
        let ws = waiters
        waiters = []
        let e = failure!
        let handler = first ? failHandler : nil
        if first { Log.net("mailbox failed: \(error)") }
        failHandler = nil
        lock.unlock()
        ws.forEach { $0.continuation.resume(throwing: e) }
        handler?(e)
    }

    var failed: Error? {
        lock.lock(); defer { lock.unlock() }
        return failure
    }

    /// Every message already here that `match` takes, in order, without waiting.
    func takeAll(_ match: (JSON) -> Bool) -> [JSON] {
        lock.lock(); defer { lock.unlock() }
        let taken = queue.filter(match)
        queue.removeAll(where: match)
        return taken
    }

    func next(_ match: @escaping (JSON) -> Bool) async throws -> JSON {
        let id = UUID()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (c: CheckedContinuation<JSON, Error>) in
                lock.lock()
                if let i = queue.firstIndex(where: match) {
                    let m = queue.remove(at: i)
                    lock.unlock()
                    c.resume(returning: m)
                } else if let e = failure {
                    lock.unlock()
                    c.resume(throwing: e)
                } else if Task.isCancelled {
                    // Cancelled before we registered: onCancel found nothing to resume.
                    lock.unlock()
                    c.resume(throwing: ProtocolError.cancelled)
                } else {
                    waiters.append(Waiter(id: id, match: match, continuation: c))
                    lock.unlock()
                }
            }
        } onCancel: {
            lock.lock()
            let w = waiters.firstIndex(where: { $0.id == id }).map { waiters.remove(at: $0) }
            lock.unlock()
            w?.continuation.resume(throwing: ProtocolError.cancelled)
        }
    }

    func next(_ type: String) async throws -> JSON {
        try await next { $0.t == type }
    }

    /// The next `type` message, waited for at most `seconds`: then
    /// `KeyChangeError.noAnswer`. For a key change past its commit
    /// (`KeyChangeWait`), so cancelling the waiting task does not end the
    /// wait: this device has saved. A message already here is taken
    /// whatever `seconds` is; a failed connection fails the wait at once.
    func next(_ type: String, within seconds: Double) async throws -> JSON {
        let id = UUID()
        return try await withCheckedThrowingContinuation { (c: CheckedContinuation<JSON, Error>) in
            lock.lock()
            if let i = queue.firstIndex(where: { $0.t == type }) {
                let m = queue.remove(at: i)
                lock.unlock()
                c.resume(returning: m)
            } else if let e = failure {
                lock.unlock()
                c.resume(throwing: e)
            } else {
                waiters.append(Waiter(id: id, match: { $0.t == type }, continuation: c))
                lock.unlock()
                DispatchQueue.global().asyncAfter(deadline: .now() + max(0, seconds)) { [self] in
                    lock.lock()
                    let w = waiters.firstIndex(where: { $0.id == id }).map { waiters.remove(at: $0) }
                    lock.unlock()
                    w?.continuation.resume(throwing: KeyChangeError.noAnswer)
                }
            }
        }
    }

    /// Returns a message taken with `next` to the front of the queue, for
    /// the next reader (a waiting reader that wants it gets it at once).
    func putBack(_ message: JSON) {
        lock.lock()
        if let i = waiters.firstIndex(where: { $0.match(message) }) {
            let w = waiters.remove(at: i)
            lock.unlock()
            w.continuation.resume(returning: message)
        } else {
            queue.insert(message, at: 0)
            lock.unlock()
        }
    }
}

/// A key change past its commit (Export emergency key, Add device), where
/// Cancel no longer ends the run (docs/APP-PROTOCOL.md "Exporting", "Adding
/// a device"): how long the host waits for the guests' `saved`, and a guest
/// for the host's `done`. A connection that is open but silent then counts
/// as one that closed. The same limits as Android's `savedTimeoutMs`.
enum KeyChangeWait {
    /// The host's wait for `saved`, in seconds: once for all the guests of
    /// an export. A variable for the harness, which does not wait 15 s.
    static var saved: Double = 15
    /// A guest's wait for `done`: twice the host's.
    static var done: Double { 2 * saved }
}

/// How a key change past its commit ends when a device does not answer.
enum KeyChangeError: Error, LocalizedError, Equatable {
    /// A guest that has saved: the host's `done` did not come in time.
    case noAnswer
    /// Add device, host: the other device that has the vault (named) did
    /// not say it saved. This device and the new one have.
    case survivorNotConfirmed(String)

    /// The host's line for `survivorNotConfirmed`, the same on every platform.
    static func survivorLine(_ device: String) -> String {
        tr("{0} did not confirm the key change. Bring it back with Add device", DeviceNames.display(device))
    }

    var errorDescription: String? {
        switch self {
        case .noAnswer: return tr("No answer")
        case .survivorNotConfirmed(let device): return Self.survivorLine(device)
        }
    }
}

/// Runs `body` with a deadline.
func withTimeout<T>(_ seconds: Double, _ body: @escaping @Sendable () async throws -> T) async throws -> T {
    try await withThrowingTaskGroup(of: T.self) { group in
        group.addTask { try await body() }
        group.addTask {
            try await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            throw ProtocolError.timeout
        }
        defer { group.cancelAll() }
        return try await group.next()!
    }
}
