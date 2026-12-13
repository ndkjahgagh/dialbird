import DialbirdCore
import Foundation
import Network

/// The URL loading system retains the origin URL and performs system TLS validation.
/// This proxy is limited to a single validated origin and connects only to numeric endpoints.
final class ApplePinnedHttpProvider: NSObject, ApplePinnedHttpRouteProvider, @unchecked Sendable {
    static let shared = ApplePinnedHttpProvider()

    func createRoute(host: String, port: Int32, approvedAddressLiterals: [String]) -> ApplePinnedHttpRoute? {
        guard let policy = ApplePinnedHttpPolicy(
            host: host,
            port: Int(port),
            approvedAddressLiterals: approvedAddressLiterals
        ) else { return nil }
        return ApplePinnedHttpSocketRoute(policy: policy)
    }
}

struct ApplePinnedHttpPolicy {
    let host: String
    let port: NWEndpoint.Port
    let endpoints: [NWEndpoint.Host]
    private let approvedIPv4: Set<Data>
    private let approvedIPv6: Set<Data>

    init?(host: String, port: Int, approvedAddressLiterals: [String]) {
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
        self.host = host.lowercased()
        self.port = endpointPort
        self.endpoints = endpoints
        approvedIPv4 = ipv4
        approvedIPv6 = ipv6
    }

    /// SOCKS can encode the origin as a DNS name or a numeric address. It cannot
    /// select a different port, name, or address outside the approved route.
    func permits(addressType: UInt8, address: Data, portNumber: UInt16) -> Bool {
        guard portNumber == port.rawValue else { return false }
        switch addressType {
        case 1:
            return approvedIPv4.contains(address)
        case 3:
            return String(bytes: address, encoding: .ascii)?.lowercased() == host
        case 4:
            return approvedIPv6.contains(address)
        default:
            return false
        }
    }
}

private final class ApplePinnedHttpSocketRoute: NSObject, ApplePinnedHttpRoute, @unchecked Sendable {
    private let listener: NWListener
    private let listenerPort: NWEndpoint.Port
    private let queue: DispatchQueue
    private let username: String
    private let password: String
    private var flows: [UUID: ApplePinnedHttpSocketFlow] = [:]
    private var closed = false

    init?(policy: ApplePinnedHttpPolicy) {
        let queue = DispatchQueue(label: "com.dialbird.http.pinned-route")
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        guard let listener = try? NWListener(using: parameters) else { return nil }
        let ready = DispatchSemaphore(value: 0)
        let readyStateBox = LockedBox<Bool>(false)
        let signaledBox = LockedBox<Bool>(false)
        listener.stateUpdateHandler = { state in
            switch state {
            case .ready:
                readyStateBox.set(true)
                if signaledBox.get() != true {
                    signaledBox.set(true)
                    ready.signal()
                }
            case .failed, .cancelled:
                readyStateBox.set(false)
                if signaledBox.get() != true {
                    signaledBox.set(true)
                    ready.signal()
                }
            default:
                break
            }
        }
        // Deny any client until the route has installed the authenticated handler.
        listener.newConnectionHandler = { $0.cancel() }
        listener.start(queue: queue)
        guard ready.wait(timeout: .now() + 2) == .success,
              readyStateBox.get() == true,
              let listenerPort = listener.port else {
            listener.cancel()
            return nil
        }

        self.queue = queue
        self.listener = listener
        self.listenerPort = listenerPort
        username = UUID().uuidString
        password = UUID().uuidString
        super.init()
        // Install the authenticated handler synchronously on the listener's own serial queue
        // so there is no cross-thread data race with NWListener dispatch.
        queue.sync {
            listener.stateUpdateHandler = nil
            listener.newConnectionHandler = { [weak self] connection in
                guard let self, !self.closed, self.flows.count < 4 else {
                    connection.cancel()
                    return
                }
                let id = UUID()
                let flow = ApplePinnedHttpSocketFlow(
                    local: connection,
                    policy: policy,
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
        }
    }

    func configure(configuration: URLSessionConfiguration) -> Bool {
        var proxy = ProxyConfiguration(socksv5Proxy: .hostPort(host: .ipv4(.loopback), port: listenerPort))
        proxy.applyCredential(username: username, password: password)
        proxy.allowFailover = false
        configuration.proxyConfigurations = [proxy]
        return true
    }

    func close() {
        queue.async { [self] in
            guard !closed else { return }
            closed = true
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
        username: Data,
        password: Data,
        queue: DispatchQueue,
        didClose: @escaping () -> Void
    ) {
        self.local = local
        self.policy = policy
        self.username = username
        self.password = password
        self.queue = queue
        self.didClose = didClose
    }

    func start() {
        local.start(queue: queue)
        // Deadline covers SOCKS negotiation plus full multi-IP failover (5s per endpoint + 4s margin).
        let handshakeBudgetSec = TimeInterval(max(22, policy.endpoints.count * 5 + 4))
        queue.asyncAfter(deadline: .now() + handshakeBudgetSec) { [weak self] in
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
                        guard Data(suppliedUser) == self.username, Data(suppliedPassword) == self.password else {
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
        guard index < policy.endpoints.count else { reject(4); return }
        let connection = NWConnection(host: policy.endpoints[index], port: policy.port, using: .tcp)
        remote = connection
        let timeout = DispatchWorkItem { [weak self, weak connection] in
            guard let self, let connection, self.remote === connection, !self.closed else { return }
            self.retryEndpoint(connection, at: index + 1)
        }
        connectTimer = timeout
        queue.asyncAfter(deadline: .now() + 5, execute: timeout)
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
