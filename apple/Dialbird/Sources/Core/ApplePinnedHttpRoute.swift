import DialbirdCore
import Foundation
import Network

struct ApplePinnedRouteCacheKey: Hashable {
    let host: String
    let port: UInt16
    let approvedIPv4: Set<Data>
    let approvedIPv6: Set<Data>
    let connectTimeoutMs: Int64
}

/// The URL loading system retains the origin URL and performs system TLS validation.
/// This proxy is limited to a single validated origin and connects only to numeric endpoints.
/// Routes are pooled by `(origin, approvedIpSet)` with bounded LRU, idle TTL, and `NWPathMonitor` invalidation.
final class ApplePinnedHttpProvider: NSObject, ApplePinnedHttpRouteProvider, @unchecked Sendable {
    static let shared = ApplePinnedHttpProvider()
    static let defaultMaxPooledRoutes = 16
    static let defaultIdleTtlSeconds: TimeInterval = 60.0
    static let defaultMaxConcurrentLeasesPerRoute = 8

    fileprivate final class PooledRouteEntry: @unchecked Sendable {
        let key: ApplePinnedRouteCacheKey
        let socketRoute: ApplePinnedHttpSocketRoute
        var activeLeases: Int = 0
        var lastUsedUptime: TimeInterval
        var lastUsedSeq: UInt64
        var retired: Bool

        init(
            key: ApplePinnedRouteCacheKey,
            socketRoute: ApplePinnedHttpSocketRoute,
            lastUsedUptime: TimeInterval,
            lastUsedSeq: UInt64,
            retired: Bool
        ) {
            self.key = key
            self.socketRoute = socketRoute
            self.lastUsedUptime = lastUsedUptime
            self.lastUsedSeq = lastUsedSeq
            self.retired = retired
        }
    }

    private final class WeakRouteEntryBox: @unchecked Sendable {
        private let lock = NSLock()
        private weak var value: PooledRouteEntry?

        func set(_ entry: PooledRouteEntry) {
            lock.lock()
            value = entry
            lock.unlock()
        }

        func get() -> PooledRouteEntry? {
            lock.lock()
            defer { lock.unlock() }
            return value
        }
    }

    private let maxPooledRoutes: Int
    private let idleTtlSeconds: TimeInterval
    private let maxConcurrentLeasesPerRoute: Int
    private let now: () -> TimeInterval
    private let lock = NSLock()
    private let pruneQueue = DispatchQueue(label: "com.dialbird.http.pinned-pool.prune", qos: .utility)
    private var pool: [ApplePinnedRouteCacheKey: PooledRouteEntry] = [:]
    private var generation: UInt64 = 0
    private var nextSeq: UInt64 = 0
    private var pruneScheduled = false
    private var pathObserverToken: UUID?

    override convenience init() {
        self.init(
            maxPooledRoutes: Self.defaultMaxPooledRoutes,
            idleTtlSeconds: Self.defaultIdleTtlSeconds,
            maxConcurrentLeasesPerRoute: Self.defaultMaxConcurrentLeasesPerRoute,
            observeNetworkPath: true
        )
    }

    init(
        maxPooledRoutes: Int,
        idleTtlSeconds: TimeInterval,
        maxConcurrentLeasesPerRoute: Int = ApplePinnedHttpProvider.defaultMaxConcurrentLeasesPerRoute,
        now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        observeNetworkPath: Bool = true
    ) {
        self.maxPooledRoutes = max(1, maxPooledRoutes)
        self.idleTtlSeconds = max(0, idleTtlSeconds)
        self.maxConcurrentLeasesPerRoute = max(1, maxConcurrentLeasesPerRoute)
        self.now = now
        super.init()
        if observeNetworkPath {
            self.pathObserverToken = AppleNetworkPathObserver.shared.addObserver { [weak self] in
                self?.invalidateAll()
            }
        }
    }

    deinit {
        if let pathObserverToken {
            AppleNetworkPathObserver.shared.removeObserver(pathObserverToken)
        }
        invalidateAll()
    }

    var pooledHosts: Set<String> {
        lock.lock()
        defer { lock.unlock() }
        return Set(pool.keys.map(\.host))
    }

    var pooledRouteCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return pool.count
    }

    func createRoute(
        host: String, port: Int32, approvedAddressLiterals: [String], connectTimeoutMs: Int64 = 22_000
    ) -> ApplePinnedHttpRoute? {
        guard let policy = ApplePinnedHttpPolicy(
            host: host,
            port: Int(port),
            approvedAddressLiterals: approvedAddressLiterals,
            connectTimeoutMs: connectTimeoutMs
        ) else { return nil }
        let key = policy.cacheKey
        let current = now()
        var toClose: [ApplePinnedHttpSocketRoute] = []
        var useOverflow = false
        let expectedGen: UInt64

        lock.lock()
        pruneIdleLocked(nowUptime: current, into: &toClose)
        if let existing = pool[key], !existing.retired, existing.socketRoute.isUsable {
            if existing.activeLeases < maxConcurrentLeasesPerRoute {
                existing.activeLeases += 1
                nextSeq &+= 1
                existing.lastUsedSeq = nextSeq
                existing.lastUsedUptime = current
                lock.unlock()
                toClose.forEach { $0.close() }
                return ApplePinnedHttpRouteLease(provider: self, entry: existing)
            }
            useOverflow = true
        }
        expectedGen = generation
        lock.unlock()
        toClose.forEach { $0.close() }

        let entryBox = WeakRouteEntryBox()
        guard let socketRoute = ApplePinnedHttpSocketRoute(policy: policy, onInvalidated: { [weak self, entryBox] in
            guard let self, let entry = entryBox.get() else { return }
            self.retireEntry(entry)
        }) else {
            return nil
        }
        let createdNow = now()
        let newEntry = PooledRouteEntry(
            key: key,
            socketRoute: socketRoute,
            lastUsedUptime: createdNow,
            lastUsedSeq: 0,
            retired: useOverflow
        )
        entryBox.set(newEntry)

        var postCreateClose: [ApplePinnedHttpSocketRoute] = []
        lock.lock()
        guard socketRoute.isUsable else {
            lock.unlock()
            socketRoute.close()
            return nil
        }
        if useOverflow || generation != expectedGen || idleTtlSeconds <= 0 {
            newEntry.retired = true
            newEntry.activeLeases = 1
            lock.unlock()
            return ApplePinnedHttpRouteLease(provider: self, entry: newEntry)
        }
        if let raced = pool[key], !raced.retired, raced.socketRoute.isUsable,
           raced.activeLeases < maxConcurrentLeasesPerRoute {
            raced.activeLeases += 1
            nextSeq &+= 1
            raced.lastUsedSeq = nextSeq
            raced.lastUsedUptime = createdNow
            lock.unlock()
            socketRoute.close()
            return ApplePinnedHttpRouteLease(provider: self, entry: raced)
        }
        if let displaced = pool.removeValue(forKey: key) {
            displaced.retired = true
            if displaced.activeLeases == 0 {
                postCreateClose.append(displaced.socketRoute)
            }
        }
        pruneIdleLocked(nowUptime: createdNow, into: &postCreateClose)
        while pool.count >= maxPooledRoutes {
            guard let victimKey = pool.min(by: { lhs, rhs in
                let lhsIdle = (lhs.value.activeLeases == 0)
                let rhsIdle = (rhs.value.activeLeases == 0)
                if lhsIdle != rhsIdle { return lhsIdle }
                return lhs.value.lastUsedSeq < rhs.value.lastUsedSeq
            })?.key, let victim = pool.removeValue(forKey: victimKey) else {
                break
            }
            victim.retired = true
            if victim.activeLeases == 0 {
                postCreateClose.append(victim.socketRoute)
            }
        }
        nextSeq &+= 1
        newEntry.activeLeases = 1
        newEntry.lastUsedSeq = nextSeq
        newEntry.lastUsedUptime = createdNow
        pool[key] = newEntry
        schedulePruneLocked(delay: idleTtlSeconds)
        lock.unlock()
        postCreateClose.forEach { $0.close() }
        return ApplePinnedHttpRouteLease(provider: self, entry: newEntry)
    }

    func invalidateAll() {
        var toClose: [ApplePinnedHttpSocketRoute] = []
        lock.lock()
        generation &+= 1
        for entry in pool.values {
            entry.retired = true
            if entry.activeLeases == 0 {
                toClose.append(entry.socketRoute)
            }
        }
        pool.removeAll()
        lock.unlock()
        toClose.forEach { $0.close() }
    }

    fileprivate func releaseLease(_ entry: PooledRouteEntry) {
        let current = now()
        var toClose: [ApplePinnedHttpSocketRoute] = []
        lock.lock()
        entry.activeLeases = max(0, entry.activeLeases - 1)
        nextSeq &+= 1
        entry.lastUsedSeq = nextSeq
        entry.lastUsedUptime = current
        if entry.activeLeases == 0 && (entry.retired || !entry.socketRoute.isUsable) {
            if pool[entry.key] === entry {
                pool.removeValue(forKey: entry.key)
            }
            toClose.append(entry.socketRoute)
        }
        pruneIdleLocked(nowUptime: current, into: &toClose)
        if !pool.isEmpty && idleTtlSeconds > 0 {
            schedulePruneLocked(delay: idleTtlSeconds)
        }
        lock.unlock()
        toClose.forEach { $0.close() }
    }

    private func retireEntry(_ entry: PooledRouteEntry) {
        var shouldClose = false
        lock.lock()
        entry.retired = true
        if pool[entry.key] === entry {
            pool.removeValue(forKey: entry.key)
        }
        if entry.activeLeases == 0 {
            shouldClose = true
        }
        lock.unlock()
        if shouldClose {
            entry.socketRoute.close()
        }
    }

    /// Caller must hold `lock`.
    private func pruneIdleLocked(nowUptime: TimeInterval, into toClose: inout [ApplePinnedHttpSocketRoute]) {
        guard !pool.isEmpty else { return }
        var expiredKeys: [ApplePinnedRouteCacheKey] = []
        for (key, entry) in pool where entry.activeLeases == 0 {
            if entry.retired || !entry.socketRoute.isUsable || (nowUptime - entry.lastUsedUptime) >= idleTtlSeconds {
                expiredKeys.append(key)
            }
        }
        for key in expiredKeys {
            if let removed = pool.removeValue(forKey: key) {
                removed.retired = true
                toClose.append(removed.socketRoute)
            }
        }
    }

    /// Caller must hold `lock`.
    private func schedulePruneLocked(delay: TimeInterval) {
        guard !pruneScheduled, idleTtlSeconds > 0 else { return }
        pruneScheduled = true
        let clampedDelay = max(1.0, delay)
        pruneQueue.asyncAfter(deadline: .now() + clampedDelay) { [weak self] in
            self?.runScheduledPrune()
        }
    }

    private func runScheduledPrune() {
        let current = now()
        var toClose: [ApplePinnedHttpSocketRoute] = []
        lock.lock()
        pruneScheduled = false
        pruneIdleLocked(nowUptime: current, into: &toClose)
        if !pool.isEmpty && idleTtlSeconds > 0 {
            let nextIdleRemaining = pool.values
                .filter { $0.activeLeases == 0 }
                .map { idleTtlSeconds - (current - $0.lastUsedUptime) }
                .min() ?? idleTtlSeconds
            schedulePruneLocked(delay: nextIdleRemaining)
        }
        lock.unlock()
        toClose.forEach { $0.close() }
    }
}

private final class ApplePinnedHttpRouteLease: NSObject, ApplePinnedHttpRoute, @unchecked Sendable {
    private let provider: ApplePinnedHttpProvider
    private let entry: ApplePinnedHttpProvider.PooledRouteEntry
    private let lock = NSLock()
    private var closed = false

    init(provider: ApplePinnedHttpProvider, entry: ApplePinnedHttpProvider.PooledRouteEntry) {
        self.provider = provider
        self.entry = entry
        super.init()
    }

    deinit {
        close()
    }

    func configure(configuration: URLSessionConfiguration) -> Bool {
        lock.lock()
        let isClosed = closed
        lock.unlock()
        guard !isClosed, entry.socketRoute.isUsable else { return false }
        return entry.socketRoute.configure(configuration: configuration)
    }

    func close() {
        lock.lock()
        guard !closed else {
            lock.unlock()
            return
        }
        closed = true
        lock.unlock()
        provider.releaseLease(entry)
    }
}

struct ApplePinnedHttpPolicy {
    let host: String
    let port: NWEndpoint.Port
    let connectTimeoutMs: Int64
    let endpoints: [NWEndpoint.Host]
    private let approvedIPv4: Set<Data>
    private let approvedIPv6: Set<Data>

    init?(host: String, port: Int, approvedAddressLiterals: [String], connectTimeoutMs: Int64 = 22_000) {
        guard connectTimeoutMs > 0 else { return nil }
        self.connectTimeoutMs = min(240_000, connectTimeoutMs)
        guard !host.isEmpty, let portNumber = UInt16(exactly: port), portNumber != 0,
              let endpointPort = NWEndpoint.Port(rawValue: portNumber)
        else { return nil }

        var endpoints: [NWEndpoint.Host] = []
        var ipv4 = Set<Data>()
        var ipv6 = Set<Data>()
        for literal in approvedAddressLiterals {
            guard !literal.contains("%") else { return nil }
            if let address = IPv4Address(literal) {
                if ipv4.insert(address.rawValue).inserted {
                    endpoints.append(.ipv4(address))
                }
            } else if let address = IPv6Address(literal) {
                if ipv6.insert(address.rawValue).inserted {
                    endpoints.append(.ipv6(address))
                }
            } else {
                return nil
            }
        }
        guard !endpoints.isEmpty else { return nil }
        let normalizedHost = host.lowercased()
        self.host = normalizedHost.hasSuffix(".") ? String(normalizedHost.dropLast()) : normalizedHost
        guard !self.host.isEmpty else { return nil }
        self.port = endpointPort
        self.endpoints = endpoints
        approvedIPv4 = ipv4
        approvedIPv6 = ipv6
    }

    var cacheKey: ApplePinnedRouteCacheKey {
        ApplePinnedRouteCacheKey(
            host: host,
            port: port.rawValue,
            approvedIPv4: approvedIPv4,
            approvedIPv6: approvedIPv6,
            connectTimeoutMs: connectTimeoutMs
        )
    }

    /// SOCKS can encode the origin as a DNS name or a numeric address. It cannot
    /// select a different port, name, or address outside the approved route.
    func permits(addressType: UInt8, address: Data, portNumber: UInt16) -> Bool {
        guard portNumber == port.rawValue else { return false }
        switch addressType {
        case 1:
            return approvedIPv4.contains(address)
        case 3:
            guard let raw = String(bytes: address, encoding: .ascii)?.lowercased(), !raw.isEmpty else {
                return false
            }
            let candidate = raw.hasSuffix(".") ? String(raw.dropLast()) : raw
            return !candidate.isEmpty && candidate == host
        case 4:
            return approvedIPv6.contains(address)
        default:
            return false
        }
    }
}

/// A single waiter bridges NWListener's callback queue to the synchronous KMP provider.
/// Timeout and invalidation are terminal, including when a late ready callback is queued.
final class ApplePinnedListenerState: @unchecked Sendable {
    private let lock = NSLock()
    private let started = DispatchSemaphore(value: 0)
    private var boundPort: NWEndpoint.Port?
    private var stopped = false

    var port: NWEndpoint.Port? {
        lock.lock()
        defer { lock.unlock() }
        return boundPort
    }

    func ready(_ port: NWEndpoint.Port) {
        lock.lock()
        defer { lock.unlock() }
        guard !stopped, boundPort == nil, port.rawValue != 0 else { return }
        boundPort = port
        started.signal()
    }

    func stop() {
        lock.lock()
        defer { lock.unlock() }
        guard !stopped else { return }
        stopped = true
        if boundPort == nil { started.signal() }
        boundPort = nil
    }

    func waitForPort(until deadline: DispatchTime) -> Bool {
        guard started.wait(timeout: deadline) == .success else {
            stop()
            return false
        }
        return port != nil
    }
}

private final class ApplePinnedHttpSocketRoute: NSObject, ApplePinnedHttpRoute, @unchecked Sendable {
    private let listener: NWListener
    private let queue: DispatchQueue
    private let username: String
    private let password: String
    private let startup = ApplePinnedListenerState()
    private let onInvalidated: (() -> Void)?
    private var flows: [UUID: ApplePinnedHttpSocketFlow] = [:]
    private var closed = false

    var isUsable: Bool {
        startup.port != nil
    }

    init?(policy: ApplePinnedHttpPolicy, onInvalidated: (() -> Void)? = nil) {
        let startupDeadline = DispatchTime.now() + .milliseconds(Int(policy.connectTimeoutMs))
        let queue = DispatchQueue(label: "com.dialbird.http.pinned-route", qos: .userInitiated)
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        guard let listener = try? NWListener(using: parameters) else { return nil }
        self.queue = queue
        self.listener = listener
        self.onInvalidated = onInvalidated
        username = UUID().uuidString
        password = UUID().uuidString
        super.init()
        // Install both handlers before starting. Never lose a terminal event between
        // receiving readiness and publishing the authenticated listener to callers.
        listener.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                guard let port = self.listener.port, port.rawValue != 0 else {
                    self.handleListenerInvalidated()
                    return
                }
                self.startup.ready(port)
            case .failed, .cancelled:
                self.handleListenerInvalidated()
            default:
                break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            guard let self, self.isUsable, !self.closed, self.flows.count < 16 else {
                connection.cancel()
                return
            }
            let id = UUID()
            let flow = ApplePinnedHttpSocketFlow(
                local: connection,
                policy: policy,
                deadline: .now() + .milliseconds(Int(policy.connectTimeoutMs)),
                username: Data(self.username.utf8),
                password: Data(self.password.utf8),
                queue: queue,
                didClose: { [weak self] in
                    _ = self?.flows.removeValue(forKey: id)
                }
            )
            self.flows[id] = flow
            flow.start()
        }
        listener.start(queue: queue)
        // Cold network services can take several seconds on a busy simulator. Keep
        // the previous main-thread bound for synchronous callers, and fail closed.
        let budget: DispatchTimeInterval = .seconds(Thread.isMainThread ? 2 : 8)
        guard startup.waitForPort(until: min(startupDeadline, .now() + budget)) else {
            listener.cancel()
            return nil
        }
    }

    private func handleListenerInvalidated() {
        startup.stop()
        let shouldNotify = !closed
        if !closed {
            closed = true
            let active = Array(flows.values)
            flows.removeAll()
            active.forEach { $0.stop() }
        }
        if shouldNotify {
            onInvalidated?()
        }
    }

    func configure(configuration: URLSessionConfiguration) -> Bool {
        guard let listenerPort = startup.port else { return false }
        var proxy = ProxyConfiguration(socksv5Proxy: .hostPort(host: .ipv4(.loopback), port: listenerPort))
        proxy.applyCredential(username: username, password: password)
        proxy.allowFailover = false
        configuration.proxyConfigurations = [proxy]
        return true
    }

    func close() {
        startup.stop()
        queue.async { [self] in
            guard !closed else { return }
            closed = true
            listener.stateUpdateHandler = nil
            listener.cancel()
            let active = Array(flows.values)
            flows.removeAll()
            active.forEach { $0.stop() }
        }
    }

    deinit {
        listener.cancel()
        let activeFlows = Array(flows.values)
        if !activeFlows.isEmpty {
            queue.async {
                activeFlows.forEach { $0.stop() }
            }
        }
    }
}

// All state transitions and I/O completions run on the route's serial queue.
private final class ApplePinnedHttpSocketFlow: @unchecked Sendable {
    private let queue: DispatchQueue
    private let local: NWConnection
    private let policy: ApplePinnedHttpPolicy
    private let deadline: DispatchTime
    private let username: Data
    private let password: Data
    private let didClose: () -> Void
    private var remote: NWConnection?
    private var connectTimer: DispatchWorkItem?
    private var finishedDirections = 0
    private var closed = false

    init(
        local: NWConnection,
        policy: ApplePinnedHttpPolicy,
        deadline: DispatchTime,
        username: Data,
        password: Data,
        queue: DispatchQueue,
        didClose: @escaping () -> Void
    ) {
        self.local = local
        self.policy = policy
        self.deadline = deadline
        self.username = username
        self.password = password
        self.queue = queue
        self.didClose = didClose
    }

    func start() {
        local.start(queue: queue)
        // Share one deadline across SOCKS negotiation and all vetted endpoint retries.
        queue.asyncAfter(deadline: deadline) { [weak self] in
            guard let self, self.remote?.state != .ready else { return }
            self.stop()
        }
        read(2) { [weak self] greeting in
            guard let self else { return }
            guard greeting[0] == 5, greeting[1] > 0 else { self.stop(); return }
            self.read(Int(greeting[1])) { [weak self] methods in
                guard let self else { return }
                guard methods.contains(2) else {
                    self.send([5, 255]) { [weak self] in self?.stop() }
                    return
                }
                self.send([5, 2]) { [weak self] in self?.authenticate() }
            }
        }
    }

    private func authenticate() {
        read(2) { [weak self] header in
            guard let self else { return }
            guard header[0] == 1, Int(header[1]) == self.username.count else { self.stop(); return }
            self.read(self.username.count) { [weak self] suppliedUser in
                guard let self else { return }
                self.read(1) { [weak self] length in
                    guard let self else { return }
                    guard Int(length[0]) == self.password.count else { self.stop(); return }
                    self.read(self.password.count) { [weak self] suppliedPassword in
                        guard let self else { return }
                        guard AppleNetworkAddressPolicy.constantTimeEqual(Data(suppliedUser), self.username),
                              AppleNetworkAddressPolicy.constantTimeEqual(Data(suppliedPassword), self.password) else {
                            self.send([1, 1]) { [weak self] in self?.stop() }
                            return
                        }
                        self.send([1, 0]) { [weak self] in self?.readConnectRequest() }
                    }
                }
            }
        }
    }

    private func readConnectRequest() {
        read(4) { [weak self] request in
            guard let self else { return }
            guard request[0] == 5, request[1] == 1, request[2] == 0 else { self.reject(7); return }
            let type = request[3]
            switch type {
            case 1:
                self.readDestination(type: type, length: 4)
            case 3:
                self.read(1) { [weak self] length in
                    guard let self else { return }
                    guard length[0] > 0 else { self.reject(8); return }
                    self.readDestination(type: type, length: Int(length[0]))
                }
            case 4:
                self.readDestination(type: type, length: 16)
            default:
                self.reject(8)
            }
        }
    }

    private func readDestination(type: UInt8, length: Int) {
        read(length + 2) { [weak self] bytes in
            guard let self else { return }
            let port = UInt16(bytes[length]) << 8 | UInt16(bytes[length + 1])
            guard self.policy.permits(addressType: type, address: Data(bytes.prefix(length)), portNumber: port) else {
                self.reject(2)
                return
            }
            self.openEndpoint(at: 0)
        }
    }

    private func openEndpoint(at index: Int) {
        guard !closed else { return }
        guard index < policy.endpoints.count, DispatchTime.now() < deadline else { reject(4); return }
        let connection = NWConnection(host: policy.endpoints[index], port: policy.port, using: .tcp)
        remote = connection
        let timeout = DispatchWorkItem { [weak self, weak connection] in
            guard let self, let connection, self.remote === connection, !self.closed else { return }
            self.retryEndpoint(connection, at: index + 1)
        }
        connectTimer = timeout
        queue.asyncAfter(deadline: min(deadline, .now() + 5), execute: timeout)
        connection.stateUpdateHandler = { [weak self, weak connection] state in
            guard let self, let connection, self.remote === connection, !self.closed else { return }
            switch state {
            case .ready:
                self.connectTimer?.cancel()
                self.connectTimer = nil
                connection.stateUpdateHandler = nil
                self.send([5, 0, 0, 1, 0, 0, 0, 0, 0, 0]) { [weak self] in
                    guard let self else { return }
                    self.forward(from: self.local, to: connection)
                    self.forward(from: connection, to: self.local)
                }
            case .failed, .cancelled:
                self.retryEndpoint(connection, at: index + 1)
            default:
                break
            }
        }
        connection.start(queue: queue)
    }

    private func retryEndpoint(_ connection: NWConnection, at index: Int) {
        connectTimer?.cancel()
        connection.stateUpdateHandler = nil
        connection.cancel()
        openEndpoint(at: index)
    }

    private func read(_ count: Int, then: @escaping ([UInt8]) -> Void) {
        local.receive(minimumIncompleteLength: count, maximumLength: count) { [weak self] data, _, _, error in
            guard let self else { return }
            guard !self.closed, error == nil, let data, data.count == count else { self.stop(); return }
            then(Array(data))
        }
    }

    private func send(_ bytes: [UInt8], then: @escaping () -> Void) {
        local.send(content: Data(bytes), completion: .contentProcessed { [weak self] error in
            guard let self else { return }
            guard !self.closed, error == nil else { self.stop(); return }
            then()
        })
    }

    private func reject(_ code: UInt8) {
        send([5, code, 0, 1, 0, 0, 0, 0, 0, 0]) { [weak self] in self?.stop() }
    }

    /// The next read waits for downstream send completion, limiting each
    /// direction to one buffered chunk.
    private func forward(from source: NWConnection, to destination: NWConnection) {
        guard !closed else { return }
        source.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, end, error in
            guard let self else { return }
            guard !self.closed, error == nil else { self.stop(); return }
            if data == nil && !end {
                self.forward(from: source, to: destination)
                return
            }
            destination.send(
                content: data,
                contentContext: end ? .finalMessage : .defaultMessage,
                isComplete: true,
                completion: .contentProcessed { [weak self] error in
                    guard let self else { return }
                    guard !self.closed, error == nil else { self.stop(); return }
                    if end {
                        self.finishedDirections += 1
                        if self.finishedDirections == 2 { self.stop() }
                    } else {
                        self.forward(from: source, to: destination)
                    }
                }
            )
        }
    }

    func stop() {
        guard !closed else { return }
        closed = true
        connectTimer?.cancel()
        connectTimer = nil
        remote?.stateUpdateHandler = nil
        remote?.cancel()
        local.cancel()
        didClose()
    }
}
