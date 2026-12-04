import Foundation
import CryptoKit
import CommonCrypto
import Security
import DialbirdCore

/// Native Apple CryptoKit (AES-256-GCM) and CommonCrypto (PBKDF2-HMAC-SHA256) bridge
/// registered into KMP `:core-model` (`AppleAesGcmBridge`) at app launch.
final class AppleCryptoBridge: NSObject, AppleAesGcmDelegate {
    static let shared = AppleCryptoBridge()

    private override init() {
        super.init()
    }

    func register() {
        AppleAesGcmBridge.shared.register(delegate: self)
    }

    func randomBytes(count: Int32) -> KotlinByteArray {
        let n = max(0, Int(count))
        var buf = [UInt8](repeating: 0, count: n)
        if n > 0 {
            let status = SecRandomCopyBytes(kSecRandomDefault, n, &buf)
            if status != errSecSuccess {
                for i in 0..<n {
                    buf[i] = UInt8.random(in: 0...UInt8.max)
                }
            }
        }
        return Data(buf).toKotlinByteArray()
    }

    func seal(keyBytes: KotlinByteArray, iv: KotlinByteArray, plaintext: KotlinByteArray) -> KotlinByteArray {
        let keyData = Data(kotlinByteArray: keyBytes)
        let ivData = Data(kotlinByteArray: iv)
        let plainData = Data(kotlinByteArray: plaintext)
        do {
            let key = SymmetricKey(data: keyData)
            let nonce = try AES.GCM.Nonce(data: ivData)
            let sealed = try AES.GCM.seal(plainData, using: key, nonce: nonce)
            var combined = Data()
            combined.reserveCapacity(sealed.ciphertext.count + sealed.tag.count)
            combined.append(sealed.ciphertext)
            combined.append(sealed.tag)
            return combined.toKotlinByteArray()
        } catch {
            return Data().toKotlinByteArray()
        }
    }

    func open(keyBytes: KotlinByteArray, iv: KotlinByteArray, ciphertextWithTag: KotlinByteArray) -> KotlinByteArray {
        let keyData = Data(kotlinByteArray: keyBytes)
        let ivData = Data(kotlinByteArray: iv)
        let body = Data(kotlinByteArray: ciphertextWithTag)
        guard body.count >= 16 else { return Data().toKotlinByteArray() }
        do {
            let key = SymmetricKey(data: keyData)
            let nonce = try AES.GCM.Nonce(data: ivData)
            let tagStart = body.count - 16
            let cipher = body.subdata(in: 0..<tagStart)
            let tag = body.subdata(in: tagStart..<body.count)
            let box = try AES.GCM.SealedBox(nonce: nonce, ciphertext: cipher, tag: tag)
            let opened = try AES.GCM.open(box, using: key)
            return opened.toKotlinByteArray()
        } catch {
            return Data().toKotlinByteArray()
        }
    }

    func pbkdf2HmacSha256(
        password: String,
        salt: KotlinByteArray,
        iterations: Int32,
        keyBitLen: Int32
    ) -> KotlinByteArray? {
        let byteLen = max(1, Int(keyBitLen) / 8)
        let saltData = Data(kotlinByteArray: salt)
        guard let passwordData = password.data(using: .utf8) else { return nil }
        var derived = [UInt8](repeating: 0, count: byteLen)
        let status = derived.withUnsafeMutableBytes { derivedRaw in
            saltData.withUnsafeBytes { saltRaw in
                passwordData.withUnsafeBytes { passRaw in
                    CCKeyDerivationPBKDF(
                        CCPBKDFAlgorithm(kCCPBKDF2),
                        passRaw.bindMemory(to: Int8.self).baseAddress,
                        passwordData.count,
                        saltRaw.bindMemory(to: UInt8.self).baseAddress,
                        saltData.count,
                        CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256),
                        UInt32(max(1, Int(iterations))),
                        derivedRaw.bindMemory(to: UInt8.self).baseAddress,
                        byteLen
                    )
                }
            }
        }
        guard status == kCCSuccess else { return nil }
        return Data(derived).toKotlinByteArray()
    }
}
