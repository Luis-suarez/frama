import CryptoKit
import Foundation
import Security

public struct MasterKeyMaterial: Sendable, Equatable {
    public let hexKey: String
    public let keyRotated: Bool
    public let expectSealed: Bool

    public init(hexKey: String, keyRotated: Bool, expectSealed: Bool) {
        self.hexKey = hexKey
        self.keyRotated = keyRotated
        self.expectSealed = expectSealed
    }
}

public enum KeychainProviderError: Error, LocalizedError, Sendable {
    case transientAccessFailure(OSStatus)
    case randomGenerationFailed(OSStatus)
    case invalidKeyEncoding

    public var errorDescription: String? {
        switch self {
        case .transientAccessFailure(let status):
            return "系统钥匙串暂时不可访问（OSStatus=\(status)），为保护已加密凭据未执行重置"
        case .randomGenerationFailed(let status):
            return "安全随机密钥生成失败（OSStatus=\(status)）"
        case .invalidKeyEncoding:
            return "系统钥匙串主密钥格式损坏"
        }
    }
}

public protocol CredentialMasterKeyProviding: Sendable {
    func loadOrCreateMasterKey(dataDirectory: URL) throws -> MasterKeyMaterial
    func confirmDatabaseSealed(dataDirectory: URL)
}

/// Production Keychain-backed 32-byte (64-hex-char) SQLite master key provider.
/// - Stores the master key with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` so device backups
///   never export raw database encryption keys.
/// - Maintains a local `.db_sealed_v1` marker in `dataDirectory` to enforce `expectSealed = true`
///   against downgrade attacks and distinguish permanent Keychain loss from first install.
public final class AppleKeychainMasterKeyProvider: CredentialMasterKeyProviding, Sendable {
    private let service: String
    private let account: String

    public init(
        service: String = "io.github.luissuarez.frama.db-master-key",
        account: String = "sqlite-master-key-v1"
    ) {
        self.service = service
        self.account = account
    }

    public func loadOrCreateMasterKey(dataDirectory: URL) throws -> MasterKeyMaterial {
        try loadOrCreateMasterKey(dataDirectory: dataDirectory, retryCount: 0)
    }

    private func loadOrCreateMasterKey(dataDirectory: URL, retryCount: Int) throws -> MasterKeyMaterial {
        try FileManager.default.createDirectory(at: dataDirectory, withIntermediateDirectories: true)
        let sealMarkerURL = dataDirectory.appendingPathComponent(".db_sealed_v1")
        let hadSealMarker = FileManager.default.fileExists(atPath: sealMarkerURL.path)

        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]

        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecSuccess {
            guard let data = item as? Data,
                  let hex = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  Self.isValid64Hex(hex)
            else {
                throw KeychainProviderError.invalidKeyEncoding
            }
            return MasterKeyMaterial(hexKey: hex, keyRotated: false, expectSealed: hadSealMarker)
        }

        // Distinguish permanent missing item from transient locked/IO errors (never rotate on transient error).
        guard status == errSecItemNotFound else {
            throw KeychainProviderError.transientAccessFailure(status)
        }

        let newHex = try Self.generateRandom32ByteHex()
        guard let encoded = newHex.data(using: .utf8) else {
            throw KeychainProviderError.invalidKeyEncoding
        }

        let addQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecValueData as String: encoded,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
        if addStatus == errSecDuplicateItem {
            // Bounded single retry prevents unbounded recursion on pathological Keychain ACL conflicts (`[C9-P3-01]`).
            guard retryCount < 1 else {
                throw KeychainProviderError.transientAccessFailure(addStatus)
            }
            return try loadOrCreateMasterKey(dataDirectory: dataDirectory, retryCount: retryCount + 1)
        }
        guard addStatus == errSecSuccess else {
            throw KeychainProviderError.transientAccessFailure(addStatus)
        }

        return MasterKeyMaterial(
            hexKey: newHex,
            keyRotated: hadSealMarker,
            expectSealed: false
        )
    }

    public func confirmDatabaseSealed(dataDirectory: URL) {
        let sealMarkerURL = dataDirectory.appendingPathComponent(".db_sealed_v1")
        Self.persistSealMarker(at: sealMarkerURL)
    }

    public static func generateRandom32ByteHex() throws -> String {
        var bytes = [UInt8](repeating: 0, count: 32)
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        guard status == errSecSuccess else {
            throw KeychainProviderError.randomGenerationFailed(status)
        }
        return bytes.map { String(format: "%02x", $0) }.joined()
    }

    public static func isValid64Hex(_ value: String) -> Bool {
        guard value.utf8.count == 64 else { return false }
        return value.unicodeScalars.allSatisfy { scalar in
            (scalar.value >= 48 && scalar.value <= 57)
                || (scalar.value >= 65 && scalar.value <= 70)
                || (scalar.value >= 97 && scalar.value <= 102)
        }
    }

    private static func persistSealMarker(at url: URL) {
        if !FileManager.default.fileExists(atPath: url.path) {
            try? Data("sealed:v1".utf8).write(to: url, options: .atomic)
        }
    }
}

/// Deterministic / isolated key provider for headless unit tests (prevents macOS Keychain GUI prompts).
public final class InMemoryMasterKeyProvider: CredentialMasterKeyProviding, @unchecked Sendable {
    private let lock = NSLock()
    private var currentHex: String
    private var rotated: Bool

    public init(initialHex: String? = nil, rotated: Bool = false) {
        if let initialHex, AppleKeychainMasterKeyProvider.isValid64Hex(initialHex) {
            self.currentHex = initialHex
        } else {
            self.currentHex = (try? AppleKeychainMasterKeyProvider.generateRandom32ByteHex())
                ?? String(repeating: "a5", count: 32)
        }
        self.rotated = rotated
    }

    public func simulatePermanentKeyLossRotation() throws {
        lock.lock()
        defer { lock.unlock() }
        currentHex = try AppleKeychainMasterKeyProvider.generateRandom32ByteHex()
        rotated = true
    }

    public func loadOrCreateMasterKey(dataDirectory: URL) throws -> MasterKeyMaterial {
        try loadOrCreateMasterKey(dataDirectory: dataDirectory, retryCount: 0)
    }

    private func loadOrCreateMasterKey(dataDirectory: URL, retryCount: Int) throws -> MasterKeyMaterial {
        try FileManager.default.createDirectory(at: dataDirectory, withIntermediateDirectories: true)
        let sealURL = dataDirectory.appendingPathComponent(".db_sealed_v1")
        let hadSeal = FileManager.default.fileExists(atPath: sealURL.path)
        lock.lock()
        let key = currentHex
        let isRotated = rotated
        rotated = false
        lock.unlock()
        return MasterKeyMaterial(
            hexKey: key,
            keyRotated: isRotated,
            expectSealed: hadSeal && !isRotated
        )
    }

    public func confirmDatabaseSealed(dataDirectory: URL) {
        let sealURL = dataDirectory.appendingPathComponent(".db_sealed_v1")
        if !FileManager.default.fileExists(atPath: sealURL.path) {
            try? Data("sealed:v1".utf8).write(to: sealURL, options: .atomic)
        }
    }
}

/// Keychain-backed secret vault for optional "Push Server to Living Room Android TV" credential handoff.
/// Never logs or exposes raw secrets in `CustomStringConvertible`.
public protocol ServerSecretVaultProviding: Sendable {
    func storeSecret(_ secret: String, forServerID serverID: String)
    func retrieveSecret(forServerID serverID: String) -> String?
    func removeSecret(forServerID serverID: String)
}

public final class AppleKeychainServerSecretVault: ServerSecretVaultProviding, Sendable {
    private let service: String

    public init(service: String = "io.github.luissuarez.frama.server-vault") {
        self.service = service
    }

    public func storeSecret(_ secret: String, forServerID serverID: String) {
        guard !secret.isEmpty, !serverID.isEmpty, let data = secret.data(using: .utf8) else { return }
        let baseQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: serverID,
        ]
        let attributesToUpdate: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let updateStatus = SecItemUpdate(baseQuery as CFDictionary, attributesToUpdate as CFDictionary)
        if updateStatus == errSecSuccess {
            return
        }
        if updateStatus == errSecItemNotFound {
            var addQuery = baseQuery
            addQuery.merge(attributesToUpdate) { _, new in new }
            let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
            if addStatus == errSecDuplicateItem {
                _ = SecItemUpdate(baseQuery as CFDictionary, attributesToUpdate as CFDictionary)
            } else if addStatus != errSecSuccess {
                FramaLog.warning(FramaLog.core, "Keychain secret add failed with OSStatus=\(addStatus)")
            }
        } else {
            FramaLog.warning(FramaLog.core, "Keychain secret update failed with OSStatus=\(updateStatus)")
        }
    }

    public func retrieveSecret(forServerID serverID: String) -> String? {
        guard !serverID.isEmpty else { return nil }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: serverID,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var out: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &out) == errSecSuccess,
              let data = out as? Data
        else {
            return nil
        }
        return String(data: data, encoding: .utf8)
    }

    public func removeSecret(forServerID serverID: String) {
        guard !serverID.isEmpty else { return }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: serverID,
        ]
        SecItemDelete(query as CFDictionary)
    }
}

public final class InMemoryServerSecretVault: ServerSecretVaultProviding, @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [String: String] = [:]

    public init() {}

    public func storeSecret(_ secret: String, forServerID serverID: String) {
        guard !secret.isEmpty, !serverID.isEmpty else { return }
        lock.lock()
        storage[serverID] = secret
        lock.unlock()
    }

    public func retrieveSecret(forServerID serverID: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return storage[serverID]
    }

    public func removeSecret(forServerID serverID: String) {
        lock.lock()
        storage.removeValue(forKey: serverID)
        lock.unlock()
    }
}

// MARK: - Iterated Salted SHA-256 Parental Control PIN Vault (Zero Weak PINs, Persisted Lockout & Fail-Closed Reboot Lock)

public enum KeychainLookupState: Equatable, Sendable {
    case found(String)
    case notFound
    case unavailable(OSStatus)
}

public protocol ParentalPinVaultProviding: Sendable {
    func hasConfiguredPin() -> Bool
    @discardableResult
    func configureInitialPin(_ pin: String) -> Bool
    func verifyPin(_ candidate: String) -> Bool
    func verifyPinAsync(_ candidate: String) async -> Bool
    func updatePin(currentPin: String, newPin: String) -> Bool
    func resetPinAfterDeviceOwnerAuth(_ newPin: String) -> Bool
    func isKidsModeLocked() -> Bool
    @discardableResult
    func setKidsModeLocked(_ locked: Bool) -> Bool
    func lockoutRemainingSeconds() -> Int
}

public extension ParentalPinVaultProviding {
    func verifyPinAsync(_ candidate: String) async -> Bool {
        await Task.detached(priority: .userInitiated) {
            self.verifyPin(candidate)
        }.value
    }
}

public enum ParentalPinHasher {
    private static let pbkdfIterations: Int = 100_000
    public static let forbiddenWeakPins: Set<String> = [
        "0000", "1111", "2222", "3333", "4444", "5555", "6666", "7777", "8888", "9999",
        "1234", "4321", "12345", "123456", "000000", "111111",
    ]

    public static func isValidPinFormat(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (4...8).contains(trimmed.count) else { return false }
        guard !forbiddenWeakPins.contains(trimmed) else { return false }
        return trimmed.unicodeScalars.allSatisfy { $0.value >= 48 && $0.value <= 57 }
    }

    public static func sealPin(_ rawPin: String) -> String? {
        let pin = rawPin.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidPinFormat(pin) else { return nil }
        var saltBytes = [UInt8](repeating: 0, count: 16)
        guard SecRandomCopyBytes(kSecRandomDefault, saltBytes.count, &saltBytes) == errSecSuccess else {
            return nil
        }
        let saltHex = saltBytes.map { String(format: "%02x", $0) }.joined()
        let digestHex = computeIteratedDigestHex(saltHex: saltHex, pin: pin, iterations: pbkdfIterations)
        return "v2:\(pbkdfIterations):\(saltHex):\(digestHex)"
    }

    public static func verifySealedRecord(_ record: String, candidatePin: String) -> Bool {
        let pin = candidatePin.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidPinFormat(pin) else { return false }
        let parts = record.split(separator: ":", omittingEmptySubsequences: false)
        let expectedHex: String
        let actualHex: String
        if parts.count == 4, parts[0] == "v2", let rounds = Int(parts[1]), rounds >= 10_000 {
            let saltHex = String(parts[2])
            expectedHex = String(parts[3])
            actualHex = computeIteratedDigestHex(saltHex: saltHex, pin: pin, iterations: rounds)
        } else if parts.count == 3, parts[0] == "v1" {
            let saltHex = String(parts[1])
            expectedHex = String(parts[2])
            actualHex = computeIteratedDigestHex(saltHex: saltHex, pin: pin, iterations: 1)
        } else {
            return false
        }
        let a = Array(expectedHex.utf8)
        let b = Array(actualHex.utf8)
        guard a.count == b.count && !a.isEmpty else { return false }
        var diff: UInt8 = 0
        for i in 0..<a.count {
            diff |= (a[i] ^ b[i])
        }
        return diff == 0
    }

    private static func computeIteratedDigestHex(saltHex: String, pin: String, iterations: Int) -> String {
        let seed = Data("frama-parental-pin-v2:\(saltHex):\(pin)".utf8)
        var block = Data(SHA256.hash(data: seed))
        if iterations > 1 {
            let saltData = Data(saltHex.utf8)
            for round in 1..<iterations {
                var hasher = SHA256()
                hasher.update(data: block)
                hasher.update(data: saltData)
                var leRound = UInt32(truncatingIfNeeded: round).littleEndian
                withUnsafeBytes(of: &leRound) { hasher.update(bufferPointer: $0) }
                block = Data(hasher.finalize())
            }
        }
        return block.map { String(format: "%02x", $0) }.joined()
    }
}

public final class AppleKeychainParentalPinVault: ParentalPinVaultProviding, @unchecked Sendable {
    private let service: String
    private let account: String
    private let lockStateAccount: String
    private let lockoutAccount: String
    private let lock = NSLock()
    private var consecutiveFailures: Int = 0
    private var lockoutUntil: Date?
    private var didHydratePersistedLockout = false

    public init(
        service: String = "io.github.luissuarez.frama.parental-pin",
        account: String = "kids-mode-pin-v1"
    ) {
        self.service = service
        self.account = account
        self.lockStateAccount = "\(account).locked-state"
        self.lockoutAccount = "\(account).lockout-state"
    }

    public func hasConfiguredPin() -> Bool {
        switch lookupRecord(accountName: account) {
        case .found:
            return true
        case .unavailable:
            // Fail-closed when Keychain is temporarily locked before first unlock: assume PIN exists
            return true
        case .notFound:
            return false
        }
    }

    private func hydrateLockoutIfNeededLocked() {
        guard !didHydratePersistedLockout else { return }
        if case .found(let raw) = lookupRecord(accountName: lockoutAccount) {
            let parts = raw.split(separator: ":")
            if parts.count == 2,
               let fails = Int(parts[0]),
               let untilEpoch = Double(parts[1])
            {
                consecutiveFailures = max(0, fails)
                if untilEpoch > Date().timeIntervalSince1970 {
                    lockoutUntil = Date(timeIntervalSince1970: untilEpoch)
                } else {
                    lockoutUntil = nil
                }
            }
            didHydratePersistedLockout = true
        } else if case .notFound = lookupRecord(accountName: lockoutAccount) {
            didHydratePersistedLockout = true
        }
    }

    private func persistLockoutStateLocked() {
        let untilEpoch = lockoutUntil?.timeIntervalSince1970 ?? 0
        let payload = "\(consecutiveFailures):\(String(format: "%.0f", untilEpoch))"
        _ = writeRecord(payload, accountName: lockoutAccount)
    }

    public func lockoutRemainingSeconds() -> Int {
        lock.lock()
        defer { lock.unlock() }
        hydrateLockoutIfNeededLocked()
        guard let until = lockoutUntil else { return 0 }
        let rem = Int(ceil(until.timeIntervalSinceNow))
        if rem <= 0 {
            lockoutUntil = nil
            persistLockoutStateLocked()
            return 0
        }
        return rem
    }

    @discardableResult
    public func configureInitialPin(_ pin: String) -> Bool {
        // Strictly allow initial PIN setup ONLY when definitively `.notFound` (never overwrite on transient `.unavailable`!)
        guard case .notFound = lookupRecord(accountName: account),
              let sealed = ParentalPinHasher.sealPin(pin)
        else {
            return false
        }
        return writeRecord(sealed, accountName: account)
    }

    private let verifyLock = NSLock()

    public func verifyPin(_ candidate: String) -> Bool {
        // Serialize PIN verification attempts on a dedicated lock so concurrent submissions can NEVER bypass
        // the 5-attempt lockout ceiling, while keeping `lock` free for instant `lockoutRemainingSeconds()` reads (`[C9-P2-05]`)!
        verifyLock.lock()
        defer { verifyLock.unlock() }

        lock.lock()
        hydrateLockoutIfNeededLocked()
        if let until = lockoutUntil {
            if until.timeIntervalSinceNow > 0 {
                lock.unlock()
                return false
            }
            lockoutUntil = nil
            persistLockoutStateLocked()
        }
        let lookup = lookupRecord(accountName: account)
        lock.unlock()

        guard case .found(let record) = lookup else { return false }
        let ok = ParentalPinHasher.verifySealedRecord(record, candidatePin: candidate)

        lock.lock()
        defer { lock.unlock() }
        if ok {
            consecutiveFailures = 0
            lockoutUntil = nil
        } else {
            consecutiveFailures += 1
            if consecutiveFailures % 5 == 0 {
                let tier = consecutiveFailures / 5
                let cooldownSec: TimeInterval = tier == 1 ? 30 : (tier == 2 ? 120 : 300)
                lockoutUntil = Date().addingTimeInterval(cooldownSec)
            }
        }
        persistLockoutStateLocked()
        return ok
    }

    public func updatePin(currentPin: String, newPin: String) -> Bool {
        guard verifyPin(currentPin), let sealed = ParentalPinHasher.sealPin(newPin) else {
            return false
        }
        return writeRecord(sealed, accountName: account)
    }

    public func resetPinAfterDeviceOwnerAuth(_ newPin: String) -> Bool {
        guard let sealed = ParentalPinHasher.sealPin(newPin) else { return false }
        let wrote = writeRecord(sealed, accountName: account)
        if wrote {
            lock.lock()
            consecutiveFailures = 0
            lockoutUntil = nil
            persistLockoutStateLocked()
            lock.unlock()
        }
        return wrote
    }

    public func isKidsModeLocked() -> Bool {
        switch lookupRecord(accountName: lockStateAccount) {
        case .found(let str):
            return str == "locked:1"
        case .unavailable:
            // Fail-closed: if Keychain is temporarily inaccessible at boot, keep Kids protection active!
            return true
        case .notFound:
            return false
        }
    }

    @discardableResult
    public func setKidsModeLocked(_ locked: Bool) -> Bool {
        writeRecord(locked ? "locked:1" : "locked:0", accountName: lockStateAccount)
    }

    public func lookupRecord(accountName: String) -> KeychainLookupState {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: accountName,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var out: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &out)
        if status == errSecItemNotFound {
            return .notFound
        }
        guard status == errSecSuccess else {
            return .unavailable(status)
        }
        // Fail-Closed (`[C7-P2-04]`): if Keychain returned an existing item whose bytes are corrupted/truncated,
        // treat it as `.unavailable(errSecDecode)` rather than `.notFound` so Kids Mode cannot be bypassed!
        guard let data = out as? Data,
              let str = String(data: data, encoding: .utf8),
              !str.isEmpty
        else {
            return .unavailable(errSecDecode)
        }
        if accountName == account && !(str.hasPrefix("v1:") || str.hasPrefix("v2:")) {
            return .unavailable(errSecDecode)
        }
        return .found(str)
    }

    private func writeRecord(_ record: String, accountName: String) -> Bool {
        guard let data = record.data(using: .utf8) else { return false }
        let baseQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: accountName,
        ]
        let attrs: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let status = SecItemUpdate(baseQuery as CFDictionary, attrs as CFDictionary)
        if status == errSecSuccess {
            return true
        }
        if status == errSecItemNotFound {
            var addQuery = baseQuery
            addQuery.merge(attrs) { _, new in new }
            let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
            if addStatus == errSecDuplicateItem {
                return SecItemUpdate(baseQuery as CFDictionary, attrs as CFDictionary) == errSecSuccess
            }
            return addStatus == errSecSuccess
        }
        return false
    }
}

public final class InMemoryParentalPinVault: ParentalPinVaultProviding, @unchecked Sendable {
    private let lock = NSLock()
    private var sealedRecord: String?
    private var kidsModeLockedFlag: Bool = false
    private var consecutiveFailures: Int = 0
    private var lockoutUntil: Date?
    public var simulatedUnavailable = false
    public var simulatedWriteFailure = false

    public init(initialPin: String? = nil, initialKidsLocked: Bool = false) {
        if let initialPin, let sealed = ParentalPinHasher.sealPin(initialPin) {
            self.sealedRecord = sealed
        }
        self.kidsModeLockedFlag = initialKidsLocked
    }

    public func hasConfiguredPin() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if simulatedUnavailable { return true }
        return sealedRecord != nil
    }

    public func lockoutRemainingSeconds() -> Int {
        lock.lock()
        defer { lock.unlock() }
        guard let until = lockoutUntil else { return 0 }
        let rem = Int(ceil(until.timeIntervalSinceNow))
        if rem <= 0 {
            lockoutUntil = nil
            return 0
        }
        return rem
    }

    @discardableResult
    public func configureInitialPin(_ pin: String) -> Bool {
        guard let sealed = ParentalPinHasher.sealPin(pin) else { return false }
        lock.lock()
        defer { lock.unlock() }
        if simulatedUnavailable || simulatedWriteFailure { return false }
        guard sealedRecord == nil else { return false }
        sealedRecord = sealed
        return true
    }

    public func verifyPin(_ candidate: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if let until = lockoutUntil {
            if until.timeIntervalSinceNow > 0 {
                return false
            }
            lockoutUntil = nil
        }
        if simulatedUnavailable {
            return false
        }
        guard let record = sealedRecord else { return false }
        let ok = ParentalPinHasher.verifySealedRecord(record, candidatePin: candidate)
        if ok {
            consecutiveFailures = 0
            lockoutUntil = nil
        } else {
            consecutiveFailures += 1
            if consecutiveFailures % 5 == 0 {
                let tier = consecutiveFailures / 5
                let cooldownSec: TimeInterval = tier == 1 ? 30 : (tier == 2 ? 120 : 300)
                lockoutUntil = Date().addingTimeInterval(cooldownSec)
            }
        }
        return ok
    }

    public func updatePin(currentPin: String, newPin: String) -> Bool {
        guard verifyPin(currentPin), let nextSealed = ParentalPinHasher.sealPin(newPin) else {
            return false
        }
        lock.lock()
        defer { lock.unlock() }
        if simulatedWriteFailure { return false }
        sealedRecord = nextSealed
        return true
    }

    public func resetPinAfterDeviceOwnerAuth(_ newPin: String) -> Bool {
        guard let nextSealed = ParentalPinHasher.sealPin(newPin) else { return false }
        lock.lock()
        defer { lock.unlock() }
        if simulatedWriteFailure { return false }
        sealedRecord = nextSealed
        consecutiveFailures = 0
        lockoutUntil = nil
        return true
    }

    public func isKidsModeLocked() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if simulatedUnavailable { return true }
        return kidsModeLockedFlag
    }

    @discardableResult
    public func setKidsModeLocked(_ locked: Bool) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if simulatedWriteFailure { return false }
        kidsModeLockedFlag = locked
        return true
    }
}
