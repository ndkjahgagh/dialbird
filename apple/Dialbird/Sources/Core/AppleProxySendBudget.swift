import Foundation

/// Limits URLSession data retained by a loopback proxy. The transport can
/// deliver callbacks already in flight after suspend, so admission also
/// enforces a hard cap. Suspension and resumption are ordered under one lock.
final class AppleProxySendBudget {
    private let lock = NSLock()
    private let lowWater: Int
    private let highWater: Int
    private let capacity: Int
    private var pending = 0
    private var suspended = false
    private var stopped = false

    init(lowWater: Int = 512 * 1024, highWater: Int = 2 * 1024 * 1024, capacity: Int = 4 * 1024 * 1024) {
        precondition(0 <= lowWater && lowWater < highWater && highWater <= capacity)
        self.lowWater = lowWater
        self.highWater = highWater
        self.capacity = capacity
    }

    func admit(_ count: Int, suspend: () -> Void) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard !stopped, count >= 0 else { return false }
        guard count <= capacity - pending else {
            stopped = true
            return false
        }
        pending += count
        if !suspended && pending >= highWater {
            suspended = true
            suspend()
        }
        return true
    }

    func complete(_ count: Int, resume: () -> Void) {
        lock.lock()
        defer { lock.unlock() }
        guard !stopped, count >= 0 else { return }
        pending = max(0, pending - count)
        if suspended && pending <= lowWater {
            suspended = false
            resume()
        }
    }

    func stop() {
        lock.lock()
        stopped = true
        lock.unlock()
    }
}
