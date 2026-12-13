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

    func seal(keyBytes: KotlinByteArray, iv: KotlinByteArray, plaintext: KotlinByteArray) -> KotlinByteArray? {
        let keyData = Data(kotlinByteArray: keyBytes)
        let ivData = Data(kotlinByteArray: iv)
        guard keyData.count == 32, ivData.count == 12 else { return nil }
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
            return nil
        }
    }

    func open(keyBytes: KotlinByteArray, iv: KotlinByteArray, ciphertextWithTag: KotlinByteArray) -> KotlinByteArray? {
        let keyData = Data(kotlinByteArray: keyBytes)
        let ivData = Data(kotlinByteArray: iv)
        guard keyData.count == 32, ivData.count == 12 else { return nil }
        let body = Data(kotlinByteArray: ciphertextWithTag)
        guard body.count >= 16 else { return nil }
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
            return nil
        }
    }

    func pbkdf2HmacSha256(
        password: String,
        salt: KotlinByteArray,
        iterations: Int32,
        keyBitLen: Int32
    ) -> KotlinByteArray? {
        guard keyBitLen > 0, keyBitLen % 8 == 0, iterations > 0,
              let iterCount = UInt32(exactly: iterations) else {
            return nil
        }
        let byteLen = Int(keyBitLen) / 8
        guard byteLen > 0 else { return nil }
        let saltData = Data(kotlinByteArray: salt)
        guard let passwordData = password.data(using: .utf8) else { return nil }

        var derived = [UInt8](repeating: 0, count: byteLen)
        let dummyPass: Int8 = 0
        let dummySalt: UInt8 = 0

        let status: CCCryptorStatus = derived.withUnsafeMutableBytes { derivedRaw in
            guard let derivedPtr = derivedRaw.bindMemory(to: UInt8.self).baseAddress else {
                return CCCryptorStatus(kCCParamError)
            }
            return withUnsafePointer(to: dummyPass) { dummyPassPtr in
                withUnsafePointer(to: dummySalt) { dummySaltPtr in
                    saltData.withUnsafeBytes { saltRaw in
                        passwordData.withUnsafeBytes { passRaw in
                            let passPtr = passwordData.isEmpty
                                ? dummyPassPtr
                                : (passRaw.bindMemory(to: Int8.self).baseAddress ?? dummyPassPtr)
                            let saltPtr = saltData.isEmpty
                                ? dummySaltPtr
                                : (saltRaw.bindMemory(to: UInt8.self).baseAddress ?? dummySaltPtr)
                            return CCKeyDerivationPBKDF(
                                CCPBKDFAlgorithm(kCCPBKDF2),
                                passPtr,
                                passwordData.count,
                                saltPtr,
                                saltData.count,
                                CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256),
                                iterCount,
                                derivedPtr,
                                byteLen
                            )
                        }
                    }
                }
            }
        }
        guard status == kCCSuccess else { return nil }
        return Data(derived).toKotlinByteArray()
    }
}
