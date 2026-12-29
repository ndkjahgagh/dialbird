import Foundation
import CoreImage
import CoreGraphics
import DialbirdCore

/// Native Apple LAN onboarding & TV-to-TV Quick Clone bridge (`AppleLanBridgeDelegate`).
/// Provides local IPv4 discovery, QR matrix generation, UDP LAN broadcast probe (`49812`),
/// and fingerprint-pinned HTTPS clone pull (`POST /api/clone-export`).
final class AppleLanBridge: NSObject, AppleLanBridgeDelegate, @unchecked Sendable {
    static let shared = AppleLanBridge()
    private static let sharedCIContext = CIContext(options: [.useSoftwareRenderer: false])

    private override init() {
        super.init()
    }

    func resolveLocalLanIp() -> String {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else {
            return "127.0.0.1"
        }
        defer { freeifaddrs(ifaddr) }

        var fallbackIp: String?
        var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let current = ptr {
            defer { ptr = current.pointee.ifa_next }
            let flags = Int32(current.pointee.ifa_flags)
            guard (flags & (IFF_UP | IFF_RUNNING)) == (IFF_UP | IFF_RUNNING),
                  (flags & IFF_LOOPBACK) == 0,
                  let addr = current.pointee.ifa_addr,
                  addr.pointee.sa_family == UInt8(AF_INET) else {
                continue
            }
            var hostBuf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let result = getnameinfo(
                addr,
                socklen_t(addr.pointee.sa_len),
                &hostBuf,
                socklen_t(hostBuf.count),
                nil,
                0,
                NI_NUMERICHOST
            )
            guard result == 0 else { continue }
            let ip = String(cString: hostBuf)
            let name = String(cString: current.pointee.ifa_name)
            if name == "en0" || name == "en1" {
                return ip
            }
            if fallbackIp == nil {
                fallbackIp = ip
            }
        }
        return fallbackIp ?? "127.0.0.1"
    }

    func generateQrMatrix(url: String, sizePx: Int32) -> QrMatrix? {
        _ = sizePx
        guard !url.isEmpty,
              let filter = CIFilter(name: "CIQRCodeGenerator") else {
            return nil
        }
        filter.setValue(Data(url.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }

        let extent = output.extent.integral
        guard extent.width > 0 && extent.height > 0 else { return nil }

        let width = Int(extent.width)
        let height = Int(extent.height)
        guard let cgImage = Self.sharedCIContext.createCGImage(output, from: extent) else { return nil }

        var pixels = [UInt8](repeating: 255, count: width * height)
        let colorSpace = CGColorSpaceCreateDeviceGray()
        guard let bitmapCtx = CGContext(
            data: &pixels,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.none.rawValue
        ) else {
            return nil
        }
        bitmapCtx.interpolationQuality = .none
        bitmapCtx.draw(cgImage, in: CGRect(x: 0, y: 0, width: width, height: height))

        var bits = [Bool]()
        bits.reserveCapacity(width * height)
        for p in pixels {
            bits.append(p < 128)
        }
        return AppleModelBuilders.shared.makeQrMatrix(
            width: Int32(width),
            height: Int32(height),
            bits: toKotlinBooleanArray(bits)
        )
    }

    func readAssetText(assetName: String) -> String {
        let trimmed = assetName.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let lastComponent = (trimmed as NSString).lastPathComponent
        let url: URL?
        if let dotIdx = trimmed.lastIndex(of: ".") {
            let base = String(trimmed[..<dotIdx])
            let ext = String(trimmed[trimmed.index(after: dotIdx)...])
            let flatBase = (lastComponent as NSString).deletingPathExtension
            url = Bundle.main.url(forResource: base, withExtension: ext)
                ?? Bundle.main.url(forResource: flatBase, withExtension: ext, subdirectory: (base as NSString).deletingLastPathComponent)
                ?? Bundle.main.url(forResource: flatBase, withExtension: ext)
        } else {
            url = Bundle.main.url(forResource: trimmed, withExtension: nil)
                ?? Bundle.main.url(forResource: lastComponent, withExtension: nil)
        }
        guard let resolved = url, let content = try? String(contentsOf: resolved, encoding: .utf8) else {
            return ""
        }
        return content
    }

    func discoverSharingTvs() -> [DiscoveredCloneTv] {
        var found: [DiscoveredCompanionCloneKey: DiscoveredCloneTv] = [:]
        let sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard sock >= 0 else { return [] }
        defer { close(sock) }

        var broadcast: Int32 = 1
        setsockopt(sock, SOL_SOCKET, SO_BROADCAST, &broadcast, socklen_t(MemoryLayout<Int32>.size))

        var tv = timeval(tv_sec: 0, tv_usec: 600_000)
        setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var destAddr = sockaddr_in()
        destAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        destAddr.sin_family = sa_family_t(AF_INET)
        destAddr.sin_port = UInt16(LanTvCloneClient.shared.DISCOVERY_PORT).bigEndian
        destAddr.sin_addr.s_addr = INADDR_BROADCAST

        let probeBytes = Array(LanTvCloneClient.shared.DISCOVERY_QUERY.utf8)
        _ = probeBytes.withUnsafeBytes { raw in
            withUnsafePointer(to: &destAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                    sendto(sock, raw.baseAddress, probeBytes.count, 0, saPtr, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }

        let deadline = Date().addingTimeInterval(1.2)
        var buf = [UInt8](repeating: 0, count: 1024)
        while Date() < deadline {
            var sender = sockaddr_in()
            var senderLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let received = withUnsafeMutablePointer(to: &sender) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                    recvfrom(sock, &buf, buf.count, 0, saPtr, &senderLen)
                }
            }
            if received <= 0 { break }
            let payload = String(bytes: buf.prefix(received), encoding: .utf8) ?? ""
            var ipBuf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            inet_ntop(AF_INET, &sender.sin_addr, &ipBuf, socklen_t(INET_ADDRSTRLEN))
            let senderIp = String(cString: ipBuf)
            if let parsed = LanTvCloneClient.shared.parseDiscoveryReply(payload: payload, senderIp: senderIp) {
                found[DiscoveredCompanionCloneKey(host: parsed.hostIp, port: parsed.port)] = parsed
            }
        }
        return Array(found.values)
    }

    private static func failure(_ code: CloneClientErrorCode, status: Int = 0) -> AppleCloneResponse {
        AppleCloneResponse(value: nil, failure: code, status: Int32(status))
    }

    func probeServerCertificateFingerprint(host: String, port: Int32) -> AppleCloneResponse {
        guard let urlHost = LanDvrCompanionClient.validatedLanHostForUrl(host),
              port > 0 && port <= 65535,
              let url = URL(string: "https://\(urlHost):\(port)/api/clone-export") else { return Self.failure(.invalidHost) }
        let delegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: nil, allowTrustOnFirstUseProbe: true)
        let semaphore = DispatchSemaphore(value: 0)
        let session = URLSession(configuration: .ephemeral, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }

        var req = URLRequest(url: url, timeoutInterval: 5)
        req.httpMethod = "HEAD"
        let task = session.dataTask(with: req) { _, _, _ in
            semaphore.signal()
        }
        task.resume()
        guard semaphore.wait(timeout: .now() + 6) == .success, let fingerprint = delegate.observedFingerprintHex else {
            return Self.failure(.networkError)
        }
        return AppleCloneResponse(value: fingerprint, failure: nil, status: 0)
    }

    func pullBackupJson(host: String, port: Int32, pin: String, expectedFingerprintPrefix: String) -> AppleCloneResponse {
        let cleanPin = expectedFingerprintPrefix.filter { $0.isHexDigit }.uppercased()
        guard cleanPin.count == 64 else { return Self.failure(.invalidFingerprint) }
        guard let urlHost = LanDvrCompanionClient.validatedLanHostForUrl(host),
              port > 0 && port <= 65535,
              let url = URL(string: "https://\(urlHost):\(port)/api/clone-export") else { return Self.failure(.invalidHost) }
        let delegate = CloneResponseDelegate(pin: cleanPin, limit: Int(AppleCloneLimits.shared.responseBytes))

        let session = URLSession(configuration: .ephemeral, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }

        var req = URLRequest(url: url, timeoutInterval: 10)
        req.httpMethod = "POST"
        req.setValue(pin, forHTTPHeaderField: "x-setup-pin")
        let task = session.dataTask(with: req)
        task.resume()
        guard delegate.completed.wait(timeout: .now() + 12) == .success else { return Self.failure(.networkError) }
        if delegate.oversized { return Self.failure(.responseTooLarge) }
        if let observed = delegate.pinDelegate.observedFingerprintHex, observed.uppercased() != cleanPin {
            return Self.failure(.fingerprintMismatch)
        }
        guard let http = task.response as? HTTPURLResponse, task.error == nil else { return Self.failure(.networkError) }
        guard http.statusCode == 200 else {
            return Self.failure(http.statusCode == 401 ? .invalidPin : .serverRejected, status: http.statusCode)
        }
        guard let obj = try? JSONSerialization.jsonObject(with: delegate.bytes) as? [String: Any],
              let ok = obj["ok"] as? Bool, ok,
              let backup = obj["backupJson"] as? String, !backup.isEmpty else { return Self.failure(.emptyResponse) }
        guard backup.utf8.count <= Int(AppleCloneLimits.shared.backupBytes) else { return Self.failure(.responseTooLarge) }
        return AppleCloneResponse(value: backup, failure: nil, status: Int32(http.statusCode))
    }
}

/// One serial delegate queue per request. Only read bytes after the completion signal.
final class CloneResponseDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    let pinDelegate: CompanionPinnedSessionDelegate
    let completed = DispatchSemaphore(value: 0)
    let limit: Int
    private(set) var bytes = Data()
    private(set) var oversized = false

    init(pin: String, limit: Int) {
        self.pinDelegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: pin)
        self.limit = limit
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        pinDelegate.urlSession(session, didReceive: challenge, completionHandler: completionHandler)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !oversized && data.count <= limit - bytes.count else {
            oversized = true
            dataTask.cancel()
            return
        }
        bytes.append(data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        completed.signal()
    }
}
private struct DiscoveredCompanionCloneKey: Hashable {
    var host: String
    var port: Int32
}
