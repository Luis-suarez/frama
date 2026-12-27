import CryptoKit
import Darwin
import Foundation

public enum FramaHostSecurityZone: Sendable, Equatable {
    case loopbackOrBlocked   // 127.0.0.0/8, ::1, ::ffff:127.0.0.1, 169.254.0.0/16, fe80::/10, 0.0.0.0, ::, multicast
    case privateLan          // 10/8, 172.16/12, 192.168/16, 100.64/10 (Tailscale), fc00::/7, *.local, *.lan
    case publicOrDomainHost  // Public IPv4/IPv6 or regular DNS domain
}

public enum FramaImageScaleRole: Sendable, Equatable {
    case poster      // Enforces maxWidth=360
    case backdrop    // Enforces maxWidth=1280
    case avatar      // Enforces maxWidth=240

    public var maxWidth: Int {
        switch self {
        case .poster: return 360
        case .backdrop: return 1280
        case .avatar: return 240
        }
    }
}

/// Origin-bound image & artwork HTTP loader enforcing Frama's anti-ban and credential-isolation rules:
/// 1. Forces `maxWidth` scaling on every poster/backdrop URL (never downloads raw multi-MB artwork).
/// 2. Caps per-origin concurrency to 5 simultaneous requests to respect Emby rate-limiting.
/// 3. Injects `ServerAuthContext` headers (including fnOS dynamic 13-digit MD5 `authx`) ONLY on exact
///    same-origin requests and strips all credential headers on cross-origin 302 redirects.
/// 4. Dual-quota memory (`NSCache`, 64 MB) + disk (`Caches/FramaArtwork`, 256 MB LRU, SHA-256 keys with
///    zero raw URL/token material on disk) cache to prevent OOM on long poster walls.
public actor OriginSafeImageLoader {
    public static let shared = OriginSafeImageLoader()

    private let memoryCache: NSCache<NSString, NSData>
    private let diskDirectory: URL
    private let maxDiskBytes: Int
    private let maxConcurrentPerOrigin: Int
    private let session: URLSession
    private let redirectDelegate: OriginSafeRedirectDelegate

    private struct OriginSlotWaiter {
        let id: UUID
        let continuation: CheckedContinuation<Bool, Never>
    }

    private struct InFlightArtworkTask {
        let token: UUID
        let task: Task<Data?, Never>
    }

    private var activePerOrigin: [String: Int] = [:]
    private var waitersPerOrigin: [String: [OriginSlotWaiter]] = [:]
    private var inFlightTasks: [String: InFlightArtworkTask] = [:]
    private var inFlightSubscribers: [String: Set<UUID>] = [:]
    private var trackedDiskBytes: Int?
    private var coreArtworkFetcher: (@Sendable (String, UInt32, String?) async throws -> Data)?
    private var enforceCoreFetcherOnly: Bool = true

    deinit {
        session.invalidateAndCancel()
    }

    public func shutdown() {
        for entry in inFlightTasks.values {
            entry.task.cancel()
        }
        inFlightTasks.removeAll()
        inFlightSubscribers.removeAll()
        for queue in waitersPerOrigin.values {
            for waiter in queue {
                waiter.continuation.resume(returning: false)
            }
        }
        waitersPerOrigin.removeAll()
        activePerOrigin.removeAll()
        session.invalidateAndCancel()
    }

    public func setCoreArtworkFetcher(
        _ fetcher: (@Sendable (String, UInt32, String?) async throws -> Data)?,
        enforceFailClosed: Bool = true
    ) {
        self.coreArtworkFetcher = fetcher
        self.enforceCoreFetcherOnly = enforceFailClosed
    }

    public init(
        cacheDirectory: URL? = nil,
        memoryLimitBytes: Int = 64 * 1024 * 1024,
        diskLimitBytes: Int = 256 * 1024 * 1024,
        maxConcurrentPerOrigin: Int = 5
    ) {
        let mem = NSCache<NSString, NSData>()
        mem.totalCostLimit = memoryLimitBytes
        mem.countLimit = 480
        self.memoryCache = mem
        self.maxDiskBytes = diskLimitBytes
        self.maxConcurrentPerOrigin = max(1, min(6, maxConcurrentPerOrigin))

        let baseCaches = cacheDirectory
            ?? FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let dir = baseCaches.appendingPathComponent("FramaArtworkCache", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        self.diskDirectory = dir

        let delegate = OriginSafeRedirectDelegate()
        self.redirectDelegate = delegate
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 15
        config.timeoutIntervalForResource = 25
        config.httpMaximumConnectionsPerHost = self.maxConcurrentPerOrigin
        config.urlCache = nil
        config.httpCookieAcceptPolicy = .never
        config.httpShouldSetCookies = false
        self.session = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
    }

    /// Guarantee `maxWidth` is present and bounded on same-origin media server artwork URLs,
    /// while preserving cross-origin pre-signed CDN / S3 / OSS query signatures untouched!
    public nonisolated static func enforceScaledArtworkURL(
        _ rawURL: String,
        role: FramaImageScaleRole,
        authContext: ServerAuthContext? = nil
    ) -> URL? {
        let trimmed = rawURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, var components = URLComponents(string: trimmed) else {
            return nil
        }
        guard let scheme = components.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = components.host, !host.isEmpty
        else {
            return nil
        }
        // Reject or strip any embedded userinfo
        components.user = nil
        components.password = nil

        if let initialURL = components.url {
            let presignedKeys: Set<String> = [
                "x-amz-signature", "x-amz-credential", "ossaccesskeyid", "signature", "sig", "sign", "policy",
            ]
            let hasPresignedQuery = (components.queryItems ?? []).contains {
                presignedKeys.contains($0.name.lowercased())
            }
            if let ctx = authContext, !isExactSameOrigin(url: initialURL, context: ctx) {
                return initialURL
            }
            if authContext == nil && hasPresignedQuery {
                return initialURL
            }
        }

        let forbiddenKeys: Set<String> = [
            "api_key", "apikey", "access_token", "accesstoken", "x-emby-token", "x-plex-token",
            "trim-mc-token", "authx", "token", "password", "pw", "secret", "u",
        ]
        var items = (components.queryItems ?? []).filter { item in
            !forbiddenKeys.contains(item.name.lowercased())
        }

        let targetWidth = role.maxWidth
        if components.path.contains("/photo/:/transcode") {
            let existingW = items.first(where: { $0.name.lowercased() == "width" })
                .flatMap { Int($0.value ?? "") }
            if existingW == nil || existingW! > targetWidth {
                items.removeAll { $0.name.lowercased() == "width" || $0.name.lowercased() == "maxwidth" }
                items.append(URLQueryItem(name: "width", value: String(targetWidth)))
            }
        } else if components.path.contains("/sys/img/") {
            let existingW = items.first(where: { $0.name.lowercased() == "w" })
                .flatMap { Int($0.value ?? "") }
            items.removeAll { $0.name.lowercased() == "maxwidth" }
            if existingW == nil || existingW! > targetWidth {
                items.removeAll { $0.name.lowercased() == "w" }
                items.append(URLQueryItem(name: "w", value: String(targetWidth)))
            }
        } else {
            let existingMax = items.first(where: { $0.name.lowercased() == "maxwidth" })
                .flatMap { Int($0.value ?? "") }
            if existingMax == nil || existingMax! > targetWidth {
                items.removeAll { $0.name.lowercased() == "maxwidth" }
                items.append(URLQueryItem(name: "maxWidth", value: String(targetWidth)))
            }
        }
        components.queryItems = items.isEmpty ? nil : items
        return components.url
    }

    /// Canonicalize IPv4 & IPv6 literals (including `[::ffff:127.0.0.1]`, `[::ffff:7f00:1]`, `[0::1]`)
    /// via POSIX `inet_pton` so non-canonical IPv6 spellings can NEVER bypass SSRF filters.
    public nonisolated static func classifyHostSecurityZone(_ rawHost: String) -> FramaHostSecurityZone {
        let host = rawHost
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
            .lowercased()
        if host.isEmpty || host == "localhost" || host.hasSuffix(".localhost") {
            return .loopbackOrBlocked
        }
        if host.hasSuffix(".local") || host.hasSuffix(".lan") {
            return .privateLan
        }

        var v4 = in_addr()
        if host.withCString({ Darwin.inet_pton(AF_INET, $0, &v4) }) == 1 {
            let addr = UInt32(bigEndian: v4.s_addr)
            return classifyIPv4UInt32(addr)
        }

        // Strip optional IPv6 zone index (`fe80::1%en0`) before `inet_pton(AF_INET6)`
        let cleanV6 = host.split(separator: "%", maxSplits: 1).first.map(String.init) ?? host
        var v6 = in6_addr()
        if cleanV6.withCString({ Darwin.inet_pton(AF_INET6, $0, &v6) }) == 1 {
            let bytes: [UInt8] = withUnsafeBytes(of: &v6) { Array($0) }
            // All-zeros `::` or loopback `::1`
            if bytes[0..<15].allSatisfy({ $0 == 0 }) && (bytes[15] == 0 || bytes[15] == 1) {
                return .loopbackOrBlocked
            }
            // IPv4-mapped IPv6 `::ffff:a.b.c.d`, deprecated IPv4-compatible `::a.b.c.d`, or NAT64 `64:ff9b::/96`
            let isV4Mapped = bytes[0..<10].allSatisfy({ $0 == 0 }) && bytes[10] == 0xff && bytes[11] == 0xff
            let isV4Compatible = bytes[0..<12].allSatisfy({ $0 == 0 })
            let isNAT64WellKnown = bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xff && bytes[3] == 0x9b
                && bytes[4..<12].allSatisfy({ $0 == 0 })
            if isV4Mapped || isV4Compatible || isNAT64WellKnown {
                let mappedV4 = (UInt32(bytes[12]) << 24)
                    | (UInt32(bytes[13]) << 16)
                    | (UInt32(bytes[14]) << 8)
                    | UInt32(bytes[15])
                return classifyIPv4UInt32(mappedV4)
            }
            // RFC 8215 / RFC 6052 §2.2 Local-Use NAT64 `64:ff9b:1::/48`: check all valid prefix
            // lengths (`/96` incl. non-zero subnets, `/48`, `/56`, `/64`) and fail closed whenever
            // any valid embedded IPv4 candidate falls in loopback/0.0.0.0/8/link-local/multicast/reserved.
            if bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xff && bytes[3] == 0x9b
                && bytes[4] == 0x00 && bytes[5] == 0x01
            {
                let zeroUpper = bytes[6..<12].allSatisfy { $0 == 0 }
                if zeroUpper {
                    let v4_96 = (UInt32(bytes[12]) << 24)
                        | (UInt32(bytes[13]) << 16)
                        | (UInt32(bytes[14]) << 8)
                        | UInt32(bytes[15])
                    return classifyIPv4UInt32(v4_96) == .loopbackOrBlocked ? .loopbackOrBlocked : .privateLan
                }

                let tailLow3NonZero = (bytes[13] | bytes[14] | bytes[15]) != 0
                let tailAll4NonZero = tailLow3NonZero || bytes[12] != 0
                if tailLow3NonZero || (bytes[8] != 0 && tailAll4NonZero) {
                    let v4_96 = (UInt32(bytes[12]) << 24)
                        | (UInt32(bytes[13]) << 16)
                        | (UInt32(bytes[14]) << 8)
                        | UInt32(bytes[15])
                    if classifyIPv4UInt32(v4_96) == .loopbackOrBlocked {
                        return .loopbackOrBlocked
                    }
                }

                if bytes[8] == 0 {
                    let matches48 = bytes[11] == 0 && bytes[12] == 0 && bytes[13] == 0 && bytes[14] == 0 && bytes[15] == 0
                        && (bytes[6] | bytes[7] | bytes[9] | bytes[10]) != 0
                    let matches56 = bytes[12] == 0 && bytes[13] == 0 && bytes[14] == 0 && bytes[15] == 0
                        && (bytes[7] | bytes[9] | bytes[10] | bytes[11]) != 0
                    let matches64 = bytes[13] == 0 && bytes[14] == 0 && bytes[15] == 0
                        && (bytes[9] | bytes[10] | bytes[11] | bytes[12]) != 0

                    let isNonZeroBlocked: (UInt32) -> Bool = { addr in
                        let a = (addr >> 24) & 0xff
                        return a != 0 && classifyIPv4UInt32(addr) == .loopbackOrBlocked
                    }

                    if matches48 {
                        let v4_48 = (UInt32(bytes[6]) << 24)
                            | (UInt32(bytes[7]) << 16)
                            | (UInt32(bytes[9]) << 8)
                            | UInt32(bytes[10])
                        if classifyIPv4UInt32(v4_48) == .loopbackOrBlocked {
                            return .loopbackOrBlocked
                        }
                    }
                    if matches56 {
                        let v4_56 = (UInt32(bytes[7]) << 24)
                            | (UInt32(bytes[9]) << 16)
                            | (UInt32(bytes[10]) << 8)
                            | UInt32(bytes[11])
                        if isNonZeroBlocked(v4_56) || (!matches48 && ((v4_56 >> 24) & 0xff) == 0) {
                            return .loopbackOrBlocked
                        }
                    }
                    if matches64 {
                        let v4_64 = (UInt32(bytes[9]) << 24)
                            | (UInt32(bytes[10]) << 16)
                            | (UInt32(bytes[11]) << 8)
                            | UInt32(bytes[12])
                        if isNonZeroBlocked(v4_64) || (!matches48 && !matches56 && ((v4_64 >> 24) & 0xff) == 0) {
                            return .loopbackOrBlocked
                        }
                    }
                }
                return .privateLan
            }
            // Multicast `ff00::/8` or Link-Local `fe80::/10`
            if bytes[0] == 0xff || (bytes[0] == 0xfe && (bytes[1] & 0xc0) == 0x80) {
                return .loopbackOrBlocked
            }
            // Unique Local `fc00::/7`
            if (bytes[0] & 0xfe) == 0xfc {
                return .privateLan
            }
            return .publicOrDomainHost
        }

        return .publicOrDomainHost
    }

    /// Returns `true` ONLY for literal loopback hosts (`localhost`, `127.0.0.0/8`, `::1`, or mapped/NAT64 `127.0.0.0/8`) —
    /// NEVER matches `0.0.0.0/8`, link-local `169.254.0.0/16` / `fe80::/10`, multicast, reserved `240/4`, or RFC 5737 docs (`[C-P2-02]`).
    public nonisolated static func isStrictlyLoopbackHost(_ rawHost: String) -> Bool {
        let host = rawHost
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
            .lowercased()
        if host == "localhost" || host.hasSuffix(".localhost") {
            return true
        }
        var v4 = in_addr()
        if host.withCString({ Darwin.inet_pton(AF_INET, $0, &v4) }) == 1 {
            let addr = UInt32(bigEndian: v4.s_addr)
            return ((addr >> 24) & 0xff) == 127
        }
        let cleanV6 = host.split(separator: "%", maxSplits: 1).first.map(String.init) ?? host
        var v6 = in6_addr()
        if cleanV6.withCString({ Darwin.inet_pton(AF_INET6, $0, &v6) }) == 1 {
            let bytes: [UInt8] = withUnsafeBytes(of: &v6) { Array($0) }
            if bytes[0..<15].allSatisfy({ $0 == 0 }) && bytes[15] == 1 {
                return true
            }
            let isV4Mapped = bytes[0..<10].allSatisfy({ $0 == 0 }) && bytes[10] == 0xff && bytes[11] == 0xff
            let isV4Compatible = bytes[0..<12].allSatisfy({ $0 == 0 }) && !(bytes[12] == 0 && bytes[13] == 0 && bytes[14] == 0 && bytes[15] == 0)
            let isNAT64WellKnown = bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xff && bytes[3] == 0x9b
                && bytes[4..<12].allSatisfy({ $0 == 0 })
            if isV4Mapped || isV4Compatible || isNAT64WellKnown {
                return bytes[12] == 127
            }
        }
        return false
    }

    private nonisolated static func classifyIPv4UInt32(_ addr: UInt32) -> FramaHostSecurityZone {
        let a = (addr >> 24) & 0xff
        let b = (addr >> 16) & 0xff
        let c = (addr >> 8) & 0xff
        // 0.0.0.0/8, 127.0.0.0/8, 169.254.0.0/16 (Link-Local), >= 224.0.0.0 (Multicast/Broadcast/Reserved 240/4),
        // and RFC 5737 documentation blocks (192.0.2/24, 198.51.100/24, 203.0.113/24) matching Rust `net_guard.rs` (`[C-P2-02]`)
        let isRFC5737Doc = (a == 192 && b == 0 && c == 2)
            || (a == 198 && b == 51 && c == 100)
            || (a == 203 && b == 0 && c == 113)
        if a == 0 || a == 127 || (a == 169 && b == 254) || a >= 224 || isRFC5737Doc {
            return .loopbackOrBlocked
        }
        // RFC1918 + Tailscale CGNAT 100.64.0.0/10
        if a == 10
            || (a == 172 && (16...31).contains(b))
            || (a == 192 && b == 168)
            || (a == 100 && (64...127).contains(b))
        {
            return .privateLan
        }
        return .publicOrDomainHost
    }

    public nonisolated static func isInitialOrCrossOriginTargetAllowed(
        targetURL: URL,
        authContext: ServerAuthContext?
    ) -> Bool {
        guard let scheme = targetURL.scheme?.lowercased(),
              (scheme == "http" || scheme == "https"),
              let host = targetURL.host, !host.isEmpty,
              targetURL.user == nil, targetURL.password == nil
        else {
            return false
        }
        if let ctx = authContext, isExactSameOrigin(url: targetURL, context: ctx) {
            return true
        }
        let targetZone = classifyHostSecurityZone(host)
        let originZone = authContext.map { classifyHostSecurityZone($0.originHost) } ?? .publicOrDomainHost
        let originIsStrictLoopback = authContext.map { isStrictlyLoopbackHost($0.originHost) } ?? false
        switch targetZone {
        case .loopbackOrBlocked:
            // Only allow cross-origin loopback when BOTH origin and target are strictly loopback (`127/8` or `::1`);
            // `0/8`, `169.254/16`, `fe80::/10`, `224/4`, `240/4`, RFC 5737 & NAT64-mapped blocked ranges ALWAYS fail closed!
            return originIsStrictLoopback && isStrictlyLoopbackHost(host)
        case .privateLan:
            return originZone == .privateLan || originIsStrictLoopback
        case .publicOrDomainHost:
            return true
        }
    }

    /// Build an exact origin-bound `URLRequest`, attaching server authentication headers ONLY when
    /// `url` matches `(originScheme, originHost, originPort)` of `authContext`.
    public nonisolated static func buildAuthenticatedRequest(
        url: URL,
        authContext: ServerAuthContext?
    ) -> URLRequest {
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue("image/webp,image/avif,image/jpeg,image/png,*/*;q=0.8", forHTTPHeaderField: "Accept")

        guard let ctx = authContext, isExactSameOrigin(url: url, context: ctx) else {
            return request
        }

        if !ctx.authHeaderName.isEmpty && !ctx.authorizationHeader.isEmpty {
            request.setValue(ctx.authorizationHeader, forHTTPHeaderField: ctx.authHeaderName)
        }
        if let secName = ctx.secondaryHeaderName,
           let secVal = ctx.secondaryHeaderValue,
           !secName.isEmpty, !secVal.isEmpty
        {
            request.setValue(secVal, forHTTPHeaderField: secName)
        }
        if let fnosSecret = ctx.fnosSigningSecret, !fnosSecret.isEmpty {
            let authx = Self.computeFnOsAuthxHeader(url: url, signingSecret: fnosSecret)
            request.setValue(authx, forHTTPHeaderField: "authx")
            request.setValue("640", forHTTPHeaderField: "X-Trim-Client-Version")
        }
        return request
    }

    public nonisolated static func isExactSameOrigin(url: URL, context: ServerAuthContext) -> Bool {
        guard let scheme = url.scheme?.lowercased(),
              let host = url.host?.lowercased()
        else {
            return false
        }
        let port: UInt16
        if let explicitPort = url.port {
            port = UInt16(clamping: explicitPort)
        } else {
            port = (scheme == "https") ? 443 : 80
        }
        return scheme == context.originScheme.lowercased()
            && host == context.originHost.lowercased()
            && port == context.originPort
    }

    /// Byte-identical to Rust Core `emby_api::fnos_build_authx_header` + `fnos_sorted_query_material`
    /// by invoking the Rust FFI export directly (`buildFnosAuthxForGetUrl`).
    public nonisolated static func computeFnOsAuthxHeader(
        url: URL,
        signingSecret: String,
        timestampMs: UInt64? = nil,
        nonceOverride: String? = nil
    ) -> String {
        let ts = timestampMs ?? UInt64(Date().timeIntervalSince1970 * 1000.0)
        let nonce: String
        if let nonceOverride, nonceOverride.count == 6 {
            nonce = nonceOverride
        } else {
            nonce = String(format: "%06d", Int.random(in: 0...999_999))
        }
        if let header = try? buildFnosAuthxForGetUrl(
            rawUrl: url.absoluteString,
            signingSecret: signingSecret,
            nonce: nonce,
            timestampMs: ts
        ) {
            return header
        }
        return "nonce=\(nonce)&timestamp=\(ts)&sign="
    }

    public nonisolated static func cacheKey(for url: URL, serverID: String?) -> String {
        let material = "\(serverID ?? "anon")|\(url.absoluteString)"
        let digest = SHA256.hash(data: Data(material.utf8))
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    public func purgeMemoryCache() {
        memoryCache.removeAllObjects()
    }

    public func purgeAllCaches() {
        memoryCache.removeAllObjects()
        trackedDiskBytes = 0
        try? FileManager.default.removeItem(at: diskDirectory)
        try? FileManager.default.createDirectory(at: diskDirectory, withIntermediateDirectories: true)
    }

    public func loadImageData(
        rawURL: String,
        role: FramaImageScaleRole,
        authContext: ServerAuthContext?,
        expectedServerID explicitServerID: String? = nil
    ) async -> Data? {
        let resolvedServerID: String? = {
            if let explicit = explicitServerID?.trimmingCharacters(in: .whitespacesAndNewlines), !explicit.isEmpty {
                return explicit
            }
            return authContext?.serverId
        }()
        // Never leak `authContext` from Server B onto an item/download belonging to Server A (`D-P1-2`)!
        let matchingAuth: ServerAuthContext? = {
            guard let ctx = authContext else { return nil }
            if let targetSrv = resolvedServerID, ctx.serverId != targetSrv {
                return nil
            }
            return ctx
        }()
        guard let scaledURL = Self.enforceScaledArtworkURL(rawURL, role: role, authContext: matchingAuth),
              Self.isInitialOrCrossOriginTargetAllowed(targetURL: scaledURL, authContext: matchingAuth)
        else {
            return nil
        }
        let key = Self.cacheKey(for: scaledURL, serverID: resolvedServerID)
        if let cached = memoryCache.object(forKey: key as NSString) {
            return Data(referencing: cached)
        }
        let diskFile = diskDirectory.appendingPathComponent(key)
        if let diskData = try? Data(contentsOf: diskFile), !diskData.isEmpty {
            memoryCache.setObject(diskData as NSData, forKey: key as NSString, cost: diskData.count)
            try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: diskFile.path)
            return diskData
        }

        let subscriberID = UUID()
        if let existingEntry = inFlightTasks[key] {
            let joinedToken = existingEntry.token
            inFlightSubscribers[key, default: []].insert(subscriberID)
            return await withTaskCancellationHandler {
                let result = await existingEntry.task.value
                self.removeSubscriber(subscriberID, forKey: key, expectedToken: joinedToken, cancelIfLast: false)
                return result
            } onCancel: {
                Task { await self.removeSubscriber(subscriberID, forKey: key, expectedToken: joinedToken, cancelIfLast: true) }
            }
        }

        let capturedCoreFetcher = self.coreArtworkFetcher
        let failClosedOnly = self.enforceCoreFetcherOnly
        let originKey = "\(scaledURL.scheme ?? "https")://\(scaledURL.host ?? "unknown"):\(scaledURL.port ?? 0)"
        let taskToken = UUID()
        let task = Task<Data?, Never> { [weak self] in
            guard let self else { return nil }
            let acquired = await self.acquireOriginSlot(originKey)
            guard acquired else {
                await self.clearFinishedTaskEntry(cacheKey: key, token: taskToken)
                return nil
            }
            defer {
                Task { await self.releaseOriginSlot(originKey, cacheKey: key, token: taskToken) }
            }
            if Task.isCancelled { return nil }

            // Primary zero-trust path: delegate to Rust Core `fetchArtworkBytes` (server-bound DNS Pinning + scaling!)
            if let capturedCoreFetcher {
                if let rustBytes = try? await capturedCoreFetcher(rawURL, UInt32(role.maxWidth), resolvedServerID),
                   !Task.isCancelled,
                   !rustBytes.isEmpty,
                   rustBytes.count <= 16 * 1024 * 1024
                {
                    await self.storeCachedData(rustBytes, forKey: key)
                    return rustBytes
                }
                return nil
            }
            if failClosedOnly {
                return nil
            }

            let request = Self.buildAuthenticatedRequest(url: scaledURL, authContext: matchingAuth)
            do {
                let (data, response) = try await self.session.data(for: request)
                guard !Task.isCancelled,
                      let http = response as? HTTPURLResponse,
                      (200...299).contains(http.statusCode),
                      http.expectedContentLength <= 16 * 1024 * 1024,
                      !data.isEmpty,
                      data.count <= 16 * 1024 * 1024
                else {
                    return nil
                }
                await self.storeCachedData(data, forKey: key)
                return data
            } catch {
                return nil
            }
        }
        inFlightTasks[key] = InFlightArtworkTask(token: taskToken, task: task)
        inFlightSubscribers[key] = [subscriberID]
        return await withTaskCancellationHandler {
            let result = await task.value
            self.removeSubscriber(subscriberID, forKey: key, expectedToken: taskToken, cancelIfLast: false)
            return result
        } onCancel: {
            Task { await self.removeSubscriber(subscriberID, forKey: key, expectedToken: taskToken, cancelIfLast: true) }
        }
    }

    private func removeSubscriber(_ subscriberID: UUID, forKey key: String, expectedToken: UUID, cancelIfLast: Bool) {
        guard inFlightTasks[key]?.token == expectedToken,
              var subs = inFlightSubscribers[key]
        else { return }
        subs.remove(subscriberID)
        if subs.isEmpty {
            inFlightSubscribers.removeValue(forKey: key)
            if cancelIfLast, let removed = inFlightTasks.removeValue(forKey: key) {
                removed.task.cancel()
            }
        } else {
            inFlightSubscribers[key] = subs
        }
    }

    private func clearFinishedTaskEntry(cacheKey: String, token: UUID) {
        guard inFlightTasks[cacheKey]?.token == token else { return }
        inFlightTasks.removeValue(forKey: cacheKey)
        inFlightSubscribers.removeValue(forKey: cacheKey)
    }

    private func storeCachedData(_ data: Data, forKey key: String) {
        memoryCache.setObject(data as NSData, forKey: key as NSString, cost: data.count)
        let diskFile = diskDirectory.appendingPathComponent(key)
        let priorSize = ((try? FileManager.default.attributesOfItem(atPath: diskFile.path))?[.size] as? NSNumber)?.intValue ?? 0
        try? data.write(to: diskFile, options: .atomic)
        if let tracked = trackedDiskBytes {
            let updated = max(0, tracked - priorSize + data.count)
            trackedDiskBytes = updated
            if updated > maxDiskBytes {
                trimDiskCacheIfNeeded()
            }
        } else {
            trimDiskCacheIfNeeded()
        }
    }

    private func trimDiskCacheIfNeeded() {
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey]
        guard let urls = try? FileManager.default.contentsOfDirectory(
            at: diskDirectory,
            includingPropertiesForKeys: keys,
            options: [.skipsHiddenFiles]
        ) else { return }

        var entries: [(url: URL, size: Int, mtime: Date)] = []
        var total = 0
        for fileURL in urls {
            guard let vals = try? fileURL.resourceValues(forKeys: Set(keys)) else { continue }
            let sz = vals.fileSize ?? 0
            let dt = vals.contentModificationDate ?? .distantPast
            total += sz
            entries.append((fileURL, sz, dt))
        }
        trackedDiskBytes = total
        guard total > maxDiskBytes else { return }
        entries.sort { $0.mtime < $1.mtime }
        let target = Int(Double(maxDiskBytes) * 0.8)
        for entry in entries where total > target {
            try? FileManager.default.removeItem(at: entry.url)
            total -= entry.size
        }
        trackedDiskBytes = max(0, total)
    }

    private func acquireOriginSlot(_ origin: String) async -> Bool {
        if Task.isCancelled {
            return false
        }
        let current = activePerOrigin[origin, default: 0]
        if current < maxConcurrentPerOrigin {
            activePerOrigin[origin] = current + 1
            return true
        }
        let waiterID = UUID()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
                if Task.isCancelled {
                    cont.resume(returning: false)
                    return
                }
                waitersPerOrigin[origin, default: []].append(
                    OriginSlotWaiter(id: waiterID, continuation: cont)
                )
            }
        } onCancel: {
            Task { await self.cancelQueuedOriginWaiter(waiterID, origin: origin) }
        }
    }

    private func cancelQueuedOriginWaiter(_ waiterID: UUID, origin: String) {
        guard var queue = waitersPerOrigin[origin],
              let idx = queue.firstIndex(where: { $0.id == waiterID })
        else {
            return
        }
        let removed = queue.remove(at: idx)
        waitersPerOrigin[origin] = queue
        removed.continuation.resume(returning: false)
    }

    private func releaseOriginSlot(_ origin: String, cacheKey: String, token: UUID) {
        if inFlightTasks[cacheKey]?.token == token {
            inFlightTasks.removeValue(forKey: cacheKey)
            inFlightSubscribers.removeValue(forKey: cacheKey)
        }
        if var queue = waitersPerOrigin[origin], !queue.isEmpty {
            let next = queue.removeFirst()
            waitersPerOrigin[origin] = queue
            next.continuation.resume(returning: true)
        } else {
            let current = activePerOrigin[origin, default: 1]
            activePerOrigin[origin] = max(0, current - 1)
        }
    }
}

/// Strips all sensitive authentication headers whenever an image/media request 302-redirects across origins,
/// while latching `crossedOrigin`, `enteredPublic`, and `sawHTTPS` across multi-hop redirect chains!
public final class OriginSafeRedirectDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private struct RedirectChainLatch {
        var crossedOrigin: Bool = false
        var enteredPublic: Bool = false
        var sawHTTPS: Bool = false
    }

    private let stateLock = NSLock()
    private var latchesByTaskID: [Int: RedirectChainLatch] = [:]

    public static let sensitiveHeaderNames: [String] = [
        "Authorization",
        "X-Emby-Authorization",
        "X-Emby-Token",
        "X-Plex-Token",
        "authx",
        "X-Trim-Client-Version",
        "Cookie",
    ]

    public static func sanitizeRedirectRequest(
        originalURL: URL?,
        previousHopURL: URL? = nil,
        priorCrossedOrigin: Bool = false,
        priorEnteredPublic: Bool = false,
        priorSawHTTPS: Bool = false,
        redirectRequest: URLRequest
    ) -> URLRequest? {
        guard let originalURL,
              let origScheme = originalURL.scheme?.lowercased(),
              let origHost = originalURL.host?.lowercased(),
              !origHost.isEmpty,
              let nextURL = redirectRequest.url,
              let nextScheme = nextURL.scheme?.lowercased(),
              (nextScheme == "http" || nextScheme == "https"),
              let nextHost = nextURL.host?.lowercased(),
              !nextHost.isEmpty,
              nextURL.user == nil,
              nextURL.password == nil
        else {
            return nil
        }

        let prevScheme = previousHopURL?.scheme?.lowercased() ?? origScheme
        let prevHost = previousHopURL?.host?.lowercased() ?? origHost
        let origPort = originalURL.port ?? (origScheme == "https" ? 443 : 80)
        let nextPort = nextURL.port ?? (nextScheme == "https" ? 443 : 80)

        let sawHTTPS = priorSawHTTPS || origScheme == "https" || prevScheme == "https"
        if sawHTTPS && nextScheme == "http" {
            return nil
        }

        let stillSameOrigin = !priorCrossedOrigin
            && origScheme == nextScheme
            && origHost == nextHost
            && origPort == nextPort
        if stillSameOrigin {
            return redirectRequest
        }

        let origZone = OriginSafeImageLoader.classifyHostSecurityZone(origHost)
        let prevZone = OriginSafeImageLoader.classifyHostSecurityZone(prevHost)
        let nextZone = OriginSafeImageLoader.classifyHostSecurityZone(nextHost)
        let enteredPublic = priorEnteredPublic || origZone == .publicOrDomainHost || prevZone == .publicOrDomainHost

        let origIsStrictLoopback = OriginSafeImageLoader.isStrictlyLoopbackHost(origHost)
        switch nextZone {
        case .loopbackOrBlocked:
            if enteredPublic || !origIsStrictLoopback || !OriginSafeImageLoader.isStrictlyLoopbackHost(nextHost) {
                return nil
            }
        case .privateLan:
            if enteredPublic {
                return nil
            }
        case .publicOrDomainHost:
            break
        }

        var stripped = redirectRequest
        for header in sensitiveHeaderNames {
            stripped.setValue(nil, forHTTPHeaderField: header)
        }
        if let existingHeaders = stripped.allHTTPHeaderFields {
            for key in existingHeaders.keys {
                let lower = key.lowercased()
                if lower.contains("token") || lower.contains("auth") || lower.contains("cookie") {
                    stripped.setValue(nil, forHTTPHeaderField: key)
                }
            }
        }
        return stripped
    }

    public func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        let origURL = task.originalRequest?.url
        let prevURL = response.url ?? origURL

        stateLock.lock()
        var latch = latchesByTaskID[task.taskIdentifier] ?? RedirectChainLatch()
        if origURL?.scheme?.lowercased() == "https" || prevURL?.scheme?.lowercased() == "https" {
            latch.sawHTTPS = true
        }
        if let prevHost = prevURL?.host, OriginSafeImageLoader.classifyHostSecurityZone(prevHost) == .publicOrDomainHost {
            latch.enteredPublic = true
        }
        let currentCrossed = latch.crossedOrigin
        let currentPublic = latch.enteredPublic
        let currentHTTPS = latch.sawHTTPS
        stateLock.unlock()

        let safeRequest = Self.sanitizeRedirectRequest(
            originalURL: origURL,
            previousHopURL: prevURL,
            priorCrossedOrigin: currentCrossed,
            priorEnteredPublic: currentPublic,
            priorSawHTTPS: currentHTTPS,
            redirectRequest: request
        )

        if let safeURL = safeRequest?.url {
            stateLock.lock()
            var updated = latchesByTaskID[task.taskIdentifier] ?? latch
            if safeURL.scheme?.lowercased() == "https" {
                updated.sawHTTPS = true
            }
            if let orig = origURL {
                let oPort = orig.port ?? (orig.scheme?.lowercased() == "https" ? 443 : 80)
                let nPort = safeURL.port ?? (safeURL.scheme?.lowercased() == "https" ? 443 : 80)
                if orig.scheme?.lowercased() != safeURL.scheme?.lowercased()
                    || orig.host?.lowercased() != safeURL.host?.lowercased()
                    || oPort != nPort
                {
                    updated.crossedOrigin = true
                }
            }
            if let nextHost = safeURL.host,
               updated.crossedOrigin,
               OriginSafeImageLoader.classifyHostSecurityZone(nextHost) == .publicOrDomainHost
            {
                updated.enteredPublic = true
            }
            latchesByTaskID[task.taskIdentifier] = updated
            stateLock.unlock()
        }
        completionHandler(safeRequest)
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        stateLock.lock()
        latchesByTaskID.removeValue(forKey: task.taskIdentifier)
        stateLock.unlock()
    }
}
