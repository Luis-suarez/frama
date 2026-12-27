import Foundation
import Network

public struct DiscoveredLanMediaServer: Identifiable, Equatable, Sendable {
    public let id: String
    public let name: String
    public let serverKind: ServerKind
    public let baseURL: String
    public let latencyMs: Int?
    public let discoveryHint: String

    public init(
        id: String,
        name: String,
        serverKind: ServerKind,
        baseURL: String,
        latencyMs: Int? = nil,
        discoveryHint: String = "Bonjour 局域网发现"
    ) {
        self.id = id
        self.name = name
        self.serverKind = serverKind
        self.baseURL = baseURL
        self.latencyMs = latencyMs
        self.discoveryHint = discoveryHint
    }
}

public struct ParsedClipboardServerDraft: Equatable, Sendable {
    public let serverKind: ServerKind
    public let displayName: String
    public let serverURL: String
    public let username: String

    public init(serverKind: ServerKind, displayName: String, serverURL: String, username: String) {
        self.serverKind = serverKind
        self.displayName = displayName
        self.serverURL = serverURL
        self.username = username
    }
}

public enum ClipboardParseError: Error, LocalizedError, Sendable, Equatable {
    case emptyClipboard
    case missingValidHTTPURL
    case invalidEndpoint(String)

    public var errorDescription: String? {
        switch self {
        case .emptyClipboard:
            return "剪贴板中没有可识别的文本内容"
        case .missingValidHTTPURL:
            return "未在剪贴板文本中识别到有效的 http:// 或 https:// 服务器地址"
        case .invalidEndpoint(let reason):
            return reason
        }
    }
}

/// Smart clipboard & URL validator aligned with `DESIGN_SYSTEM.md` & `shared-data.js`
/// (`validateServerEndpoint` / `parseClipboardServerText`).
public enum ServerAddressExtractor {
    public static func validateEndpoint(_ raw: String) -> Result<String, ClipboardParseError> {
        if raw.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) {
            return .failure(.invalidEndpoint("服务器地址不能包含换行符或控制字符"))
        }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            return .failure(.invalidEndpoint("请输入媒体服务器地址，例如 https://cinema.home.example:8920"))
        }
        if trimmed.contains(where: { $0.isWhitespace }) {
            return .failure(.invalidEndpoint("服务器地址中不能包含空格"))
        }
        let candidate: String
        if trimmed.contains("://") {
            candidate = trimmed
        } else {
            let defaultScheme = inferredDefaultScheme(forSchemeLessInput: trimmed)
            candidate = "\(defaultScheme)://\(trimmed)"
        }
        guard var components = URLComponents(string: candidate),
              let scheme = components.scheme?.lowercased(),
              scheme == "http" || scheme == "https"
        else {
            return .failure(.invalidEndpoint("仅支持 http:// 或 https:// 媒体服务器地址"))
        }
        if (components.user != nil && !components.user!.isEmpty) || components.password != nil {
            return .failure(.invalidEndpoint("请勿将账号或密码拼接在地址中，请在下方表单单独填写"))
        }
        guard let host = components.host, !host.isEmpty else {
            return .failure(.invalidEndpoint("服务器主机名不能为空"))
        }
        components.query = nil
        components.fragment = nil
        if components.path == "/" {
            components.path = ""
        } else if components.path.count > 1 {
            while components.path.hasSuffix("/") {
                components.path.removeLast()
            }
        }
        guard let normalized = components.url?.absoluteString else {
            return .failure(.invalidEndpoint("服务器地址格式无效"))
        }
        return .success(normalized.hasSuffix("/") ? String(normalized.dropLast()) : normalized)
    }

    private static func inferredDefaultScheme(forSchemeLessInput raw: String) -> String {
        guard let probe = URLComponents(string: "http://\(raw)"),
              let rawHost = probe.host?.trimmingCharacters(in: CharacterSet(charactersIn: "[]")).lowercased(),
              !rawHost.isEmpty
        else {
            return "https"
        }
        if rawHost == "localhost"
            || rawHost.hasSuffix(".localhost")
            || rawHost == "local"
            || rawHost.hasSuffix(".local")
            || rawHost.hasSuffix(".lan")
        {
            return "http"
        }
        var addr4 = in_addr()
        if rawHost.withCString({ inet_pton(AF_INET, $0, &addr4) }) == 1 {
            let hostOrder = UInt32(bigEndian: addr4.s_addr)
            let a = (hostOrder >> 24) & 0xFF
            let b = (hostOrder >> 16) & 0xFF
            let isLoopback = (a == 127)
            let isRfc1918 = (a == 10) || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168)
            let isCgnatOrTailscale = (a == 100 && (64...127).contains(b))
            if isLoopback || isRfc1918 || isCgnatOrTailscale {
                return "http"
            }
        }
        var addr6 = in6_addr()
        if rawHost.withCString({ inet_pton(AF_INET6, $0, &addr6) }) == 1 {
            let bytes = withUnsafeBytes(of: &addr6) { Array($0) }
            if bytes.count == 16 {
                let isLoopbackV6 = bytes.dropLast().allSatisfy({ $0 == 0 }) && bytes.last == 1
                let isUlaV6 = (bytes[0] & 0xFE) == 0xFC
                if isLoopbackV6 || isUlaV6 {
                    return "http"
                }
            }
        }
        return "https"
    }

    private static let trailingClipboardPunctuation = CharacterSet(
        charactersIn: ",.;:!?)]}'\"，。；：！？、】）》」』"
    )

    private static func trimClipboardCandidate(_ raw: String) -> String {
        var result = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while let last = result.unicodeScalars.last,
              trailingClipboardPunctuation.contains(last)
        {
            // Preserve closing IPv6 bracket when no port follows (e.g. `http://[fd00::1]`)
            if last == "]" && result.contains("[") && !result.hasSuffix("])") {
                break
            }
            result.unicodeScalars.removeLast()
        }
        return result
    }

    public static func parseClipboard(_ rawText: String) -> Result<ParsedClipboardServerDraft, ClipboardParseError> {
        let text = rawText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else {
            return .failure(.emptyClipboard)
        }
        let rawMatchedCandidate: String
        // Strictly match RFC 3986 ASCII URL characters so Chinese punctuation (`，账号：alice`) is never swallowed!
        if let urlRange = text.range(of: #"https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+"#, options: .regularExpression) {
            rawMatchedCandidate = String(text[urlRange])
        } else if let bracketedIPv6 = text.range(of: #"\[[0-9A-Fa-f:]+\]:\d{2,5}(?:/[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]*)?"#, options: .regularExpression) {
            rawMatchedCandidate = String(text[bracketedIPv6])
        } else if let hostPortRange = text.range(
            of: #"(?:(?:\d{1,3}\.){3}\d{1,3}|localhost|[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+):\d{2,5}(?:/[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]*)?"#,
            options: .regularExpression
        ) {
            rawMatchedCandidate = String(text[hostPortRange])
        } else if let bareDomainRange = text.range(
            of: #"^(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,24}(?:/[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]*)?$"#,
            options: .regularExpression
        ) {
            rawMatchedCandidate = String(text[bareDomainRange])
        } else {
            return .failure(.missingValidHTTPURL)
        }
        let matchedCandidate = trimClipboardCandidate(rawMatchedCandidate)
        let normalizedURL: String
        switch validateEndpoint(matchedCandidate) {
        case .success(let clean):
            normalizedURL = clean
        case .failure(let err):
            return .failure(err)
        }

        let lowerText = text.lowercased()
        let lowerURL = normalizedURL.lowercased()
        let kind: ServerKind
        if lowerText.contains("jellyfin") {
            kind = .jellyfin
        } else if lowerText.contains("plex") || lowerURL.contains(":32400") {
            kind = .plex
        } else if lowerText.contains("fnos") || lowerText.contains("飞牛") || lowerURL.contains(":5666") {
            kind = .fnOs
        } else {
            kind = .emby
        }

        var extractedUser = ""
        if let userRegex = try? NSRegularExpression(
            pattern: #"(?:账号|用户名|user(?:name)?)\s*[:=：]\s*([A-Za-z0-9._-]{2,32})"#,
            options: [.caseInsensitive]
        ) {
            let nsRange = NSRange(text.startIndex..<text.endIndex, in: text)
            if let match = userRegex.firstMatch(in: text, options: [], range: nsRange),
               match.numberOfRanges > 1,
               let r = Range(match.range(at: 1), in: text)
            {
                extractedUser = String(text[r])
            }
        }

        let hostPrefix = URL(string: normalizedURL)?.host?.split(separator: ".").first.map(String.init) ?? "Media"
        let kindLabel: String
        switch kind {
        case .emby: kindLabel = "Emby"
        case .jellyfin: kindLabel = "Jellyfin"
        case .plex: kindLabel = "Plex"
        case .fnOs: kindLabel = "fnOS"
        }
        let name = "\(hostPrefix.uppercased()) · \(kindLabel)"
        return .success(
            ParsedClipboardServerDraft(
                serverKind: kind,
                displayName: name,
                serverURL: normalizedURL,
                username: extractedUser
            )
        )
    }
}

/// Native Apple Bonjour/mDNS local-network media server browser with real SRV hostname & port resolution
/// and automatic 8-second scan convergence (never spins indefinitely, never requests generic `_http._tcp`).
public final class BonjourServerDiscovery: NSObject, NetServiceBrowserDelegate, NetServiceDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var scanGeneration: UInt64 = 0
    private var browsers: [NetServiceBrowser] = []
    private var resolvingServices: [NetService] = []
    private var collected: [String: DiscoveredLanMediaServer] = [:]
    private var onUpdateHandler: (@Sendable ([DiscoveredLanMediaServer]) -> Void)?
    private var onFinishedHandler: (@Sendable () -> Void)?
    private var timeoutWorkItem: DispatchWorkItem?

    public override init() {
        super.init()
    }

    deinit {
        stop()
    }

    public func start(
        timeoutSeconds: TimeInterval = 8.0,
        onUpdate: @escaping @Sendable ([DiscoveredLanMediaServer]) -> Void,
        onFinished: (@Sendable () -> Void)? = nil
    ) {
        stop()
        lock.lock()
        scanGeneration &+= 1
        let expectedGen = scanGeneration
        onUpdateHandler = onUpdate
        onFinishedHandler = onFinished
        collected.removeAll()
        lock.unlock()

        let serviceTypes = ["_emby._tcp.", "_jellyfin._tcp.", "_plexmediasvr._tcp."]

        // Parallel standard Emby / Jellyfin UDP 7359 LAN broadcast discovery (`who is EmbyServer?` / `who is JellyfinServer?`)
        // so Docker / NAS hosts without Avahi mDNS still auto-discover within <300ms (`[A8-P2-08]`)!
        launchUdp7359BroadcastProbe(expectedGen: expectedGen, timeoutSeconds: min(3.0, max(1.5, timeoutSeconds * 0.5)))

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.lock.lock()
            let stillCurrent = (self.scanGeneration == expectedGen)
            self.lock.unlock()
            guard stillCurrent else { return }

            var created: [NetServiceBrowser] = []
            for type in serviceTypes {
                let browser = NetServiceBrowser()
                browser.delegate = self
                browser.searchForServices(ofType: type, inDomain: "local.")
                created.append(browser)
            }
            let work = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.lock.lock()
                guard self.scanGeneration == expectedGen else {
                    self.lock.unlock()
                    return
                }
                let finishCb = self.onFinishedHandler
                self.lock.unlock()
                self.stopBrowsersOnly()
                finishCb?()
            }
            self.lock.lock()
            guard self.scanGeneration == expectedGen else {
                self.lock.unlock()
                for b in created {
                    b.stop()
                    b.delegate = nil
                }
                return
            }
            self.browsers = created
            self.timeoutWorkItem = work
            self.lock.unlock()
            DispatchQueue.main.asyncAfter(deadline: .now() + max(2.0, timeoutSeconds), execute: work)
        }
    }

    public func stop() {
        lock.lock()
        scanGeneration &+= 1
        let work = timeoutWorkItem
        timeoutWorkItem = nil
        onUpdateHandler = nil
        onFinishedHandler = nil
        lock.unlock()
        work?.cancel()
        stopBrowsersOnly()
    }

    private func stopBrowsersOnly() {
        lock.lock()
        let currentBrowsers = browsers
        let currentServices = resolvingServices
        browsers.removeAll()
        resolvingServices.removeAll()
        lock.unlock()

        DispatchQueue.main.async {
            for b in currentBrowsers {
                b.stop()
                b.delegate = nil
            }
            for s in currentServices {
                s.stop()
                s.delegate = nil
            }
        }
    }

    public func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        lock.lock()
        let isActiveBrowser = browsers.contains(where: { $0 === browser })
        if isActiveBrowser {
            resolvingServices.append(service)
        }
        lock.unlock()
        guard isActiveBrowser else { return }
        service.delegate = self
        service.resolve(withTimeout: 5.0)
    }

    public func netServiceDidResolveAddress(_ sender: NetService) {
        lock.lock()
        let isActiveService = resolvingServices.contains(where: { $0 === sender })
        lock.unlock()
        guard isActiveService else { return }
        guard let rawHost = sender.hostName?.trimmingCharacters(in: CharacterSet(charactersIn: ".")),
              !rawHost.isEmpty,
              sender.port > 0
        else {
            return
        }
        let typeLower = sender.type.lowercased()
        let kind: ServerKind
        let hint: String
        if typeLower.contains("jellyfin") {
            kind = .jellyfin
            hint = "Bonjour · Jellyfin"
        } else if typeLower.contains("plex") {
            kind = .plex
            hint = "Bonjour · Plex"
        } else {
            kind = .emby
            hint = "Bonjour · Emby"
        }
        let formattedHost = (rawHost.contains(":") && !rawHost.hasPrefix("[")) ? "[\(rawHost)]" : rawHost
        let candidateURL = "http://\(formattedHost):\(sender.port)"
        guard case .success(let resolvedURL) = ServerAddressExtractor.validateEndpoint(candidateURL),
              let parsedHost = URL(string: resolvedURL)?.host,
              OriginSafeImageLoader.classifyHostSecurityZone(parsedHost) == .privateLan,
              Self.areAllSockaddrPayloadsPrivateLan(sender.addresses)
        else {
            return
        }
        let cleanName = Self.sanitizeBoundedDiscoveryField(sender.name, maxLength: 128)
        let finalName = cleanName.isEmpty ? "\(parsedHost) · Bonjour" : cleanName
        let id = "\(sender.type):\(resolvedURL.lowercased())"
        let entry = DiscoveredLanMediaServer(
            id: id,
            name: finalName,
            serverKind: kind,
            baseURL: resolvedURL,
            latencyMs: nil,
            discoveryHint: hint
        )

        lock.lock()
        guard collected[id] != nil || collected.count < Self.maxDiscoveredServersCount else {
            lock.unlock()
            return
        }
        collected[id] = entry
        let snapshot = collected.values.sorted { $0.name < $1.name }
        let cb = onUpdateHandler
        lock.unlock()
        cb?(snapshot)
    }

    public static func areAllSockaddrPayloadsPrivateLan(_ rawAddresses: [Data]?) -> Bool {
        guard let rawAddresses, !rawAddresses.isEmpty else {
            return false
        }
        var validatedCount = 0
        for data in rawAddresses {
            guard data.count >= MemoryLayout<sockaddr>.size else { return false }
            let ipString: String? = data.withUnsafeBytes { rawBuf in
                guard let base = rawBuf.baseAddress else { return nil }
                let family = Int32(base.assumingMemoryBound(to: sockaddr.self).pointee.sa_family)
                if family == AF_INET, data.count >= MemoryLayout<sockaddr_in>.size {
                    var addr = base.assumingMemoryBound(to: sockaddr_in.self).pointee.sin_addr
                    var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                    return buf.withUnsafeMutableBufferPointer { cBuf in
                        guard let dst = cBuf.baseAddress,
                              Darwin.inet_ntop(AF_INET, &addr, dst, socklen_t(INET_ADDRSTRLEN)) != nil
                        else { return nil }
                        return String(cString: dst)
                    }
                } else if family == AF_INET6, data.count >= MemoryLayout<sockaddr_in6>.size {
                    var addr6 = base.assumingMemoryBound(to: sockaddr_in6.self).pointee.sin6_addr
                    var buf = [CChar](repeating: 0, count: Int(INET6_ADDRSTRLEN))
                    return buf.withUnsafeMutableBufferPointer { cBuf in
                        guard let dst = cBuf.baseAddress,
                              Darwin.inet_ntop(AF_INET6, &addr6, dst, socklen_t(INET6_ADDRSTRLEN)) != nil
                        else { return nil }
                        return String(cString: dst)
                    }
                }
                return nil
            }
            guard let ip = ipString else { continue }
            // Allow link-local IPv6 (`fe80::`) alongside `.privateLan` ONLY as a secondary interface record when accompanied by a private LAN IP,
            // or require `.privateLan` directly (rejecting any `.publicOrDomainHost` or `127.0.0.1` loopback A/AAAA poisoning `[D12-P2-02]`)!
            let zone = OriginSafeImageLoader.classifyHostSecurityZone(ip)
            if zone == .publicOrDomainHost {
                return false
            }
            if zone == .privateLan {
                validatedCount += 1
            } else if !ip.lowercased().hasPrefix("fe80:") {
                return false
            }
        }
        return validatedCount > 0
    }

    // MARK: - Emby & Jellyfin Standard UDP 7359 LAN Broadcast Discovery

    private struct Udp7359ResponseDTO: Decodable {
        let Address: String?
        let Id: String?
        let Name: String?
    }

    public static let maxDiscoveredServersCount = 32

    private static func sanitizeBoundedDiscoveryField(_ raw: String?, maxLength: Int = 128) -> String {
        guard let raw else { return "" }
        let stripped = raw.unicodeScalars.filter { scalar in
            !CharacterSet.controlCharacters.contains(scalar)
        }
        let clean = String(String.UnicodeScalarView(stripped))
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return String(clean.prefix(maxLength))
    }

    public static func parseUdp7359DiscoveryPayload(
        _ data: Data,
        fallbackHost: String? = nil,
        queryKind: ServerKind
    ) -> DiscoveredLanMediaServer? {
        guard data.count <= 8192,
              let dto = try? JSONDecoder().decode(Udp7359ResponseDTO.self, from: data)
        else {
            return nil
        }
        let cleanSenderIP = (fallbackHost ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        var rawCandidate = (dto.Address ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if rawCandidate.isEmpty, !cleanSenderIP.isEmpty {
            rawCandidate = "http://\(cleanSenderIP):8096"
        }
        guard case .success(var normalizedURL) = ServerAddressExtractor.validateEndpoint(rawCandidate),
              var parsed = URL(string: normalizedURL),
              var host = parsed.host
        else {
            return nil
        }
        // Prevent cross-subnet / domain phishing over unauthenticated UDP 7359 broadcast (`[D10-P2-01]`):
        // when real packet `senderIP` is present, `dto.Address` host MUST match `senderIP`; otherwise discard spoofed host!
        if !cleanSenderIP.isEmpty && host.caseInsensitiveCompare(cleanSenderIP) != .orderedSame {
            let safePort = (1...65535).contains(parsed.port ?? 8096) ? (parsed.port ?? 8096) : 8096
            let safeScheme = (parsed.scheme?.lowercased() == "https") ? "https" : "http"
            let reboundCandidate = "\(safeScheme)://\(cleanSenderIP):\(safePort)"
            guard case .success(let reboundNormalized) = ServerAddressExtractor.validateEndpoint(reboundCandidate),
                  let reboundParsed = URL(string: reboundNormalized),
                  let reboundHost = reboundParsed.host
            else {
                return nil
            }
            normalizedURL = reboundNormalized
            parsed = reboundParsed
            host = reboundHost
        }
        // Only accept private / link-local LAN addresses from unauthenticated UDP broadcast replies
        let zone = OriginSafeImageLoader.classifyHostSecurityZone(host)
        guard zone == .privateLan else { return nil }

        let serverID = sanitizeBoundedDiscoveryField(dto.Id, maxLength: 128)
        let displayName = sanitizeBoundedDiscoveryField(dto.Name, maxLength: 128)
        let kindLabel = queryKind == .jellyfin ? "Jellyfin" : "Emby"
        let finalName = displayName.isEmpty ? "\(host) · \(kindLabel)" : displayName
        let dedupID = "udp7359:\(queryKind):\(normalizedURL.lowercased())\(serverID.isEmpty ? "" : ":\(serverID)")"
        return DiscoveredLanMediaServer(
            id: dedupID,
            name: finalName,
            serverKind: queryKind,
            baseURL: normalizedURL,
            latencyMs: nil,
            discoveryHint: "局域网广播 · \(kindLabel)"
        )
    }

    private func launchUdp7359BroadcastProbe(expectedGen: UInt64, timeoutSeconds: TimeInterval) {
        DispatchQueue.global(qos: .utility).async { [weak self] in
            let queries: [(payload: String, kind: ServerKind)] = [
                ("who is EmbyServer?", .emby),
                ("who is JellyfinServer?", .jellyfin),
            ]
            for item in queries {
                guard let self else { return }
                self.lock.lock()
                let isCurrent = (self.scanGeneration == expectedGen)
                self.lock.unlock()
                guard isCurrent else { return }
                self.runSingleUdp7359Probe(
                    message: item.payload,
                    kind: item.kind,
                    expectedGen: expectedGen,
                    windowSeconds: max(0.7, timeoutSeconds * 0.5)
                )
            }
        }
    }

    private func runSingleUdp7359Probe(
        message: String,
        kind: ServerKind,
        expectedGen: UInt64,
        windowSeconds: TimeInterval
    ) {
        let fd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else { return }
        defer { Darwin.close(fd) }

        var broadcastEnable: Int32 = 1
        _ = Darwin.setsockopt(
            fd,
            SOL_SOCKET,
            SO_BROADCAST,
            &broadcastEnable,
            socklen_t(MemoryLayout<Int32>.size)
        )
        let flags = Darwin.fcntl(fd, F_GETFL, 0)
        if flags >= 0 {
            _ = Darwin.fcntl(fd, F_SETFL, flags | O_NONBLOCK)
        }

        var broadcastAddr = sockaddr_in()
        broadcastAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        broadcastAddr.sin_family = sa_family_t(AF_INET)
        broadcastAddr.sin_port = UInt16(7359).bigEndian
        broadcastAddr.sin_addr = in_addr(s_addr: INADDR_BROADCAST.bigEndian)

        let msgBytes = Array(message.utf8)
        let sent = withUnsafePointer(to: &broadcastAddr) { ptr -> Int in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                msgBytes.withUnsafeBytes { rawBuf in
                    guard let base = rawBuf.baseAddress else { return -1 }
                    return Darwin.sendto(
                        fd,
                        base,
                        rawBuf.count,
                        0,
                        saPtr,
                        socklen_t(MemoryLayout<sockaddr_in>.size)
                    )
                }
            }
        }
        guard sent >= 0 else {
            FramaLog.info(
                FramaLog.core,
                "LAN UDP 7359 broadcast probe unavailable (errno=\(errno)); continuing with Bonjour mDNS discovery"
            )
            return
        }

        let deadline = Date().addingTimeInterval(windowSeconds)
        var recvBuffer = [UInt8](repeating: 0, count: 4096)

        while Date() < deadline {
            lock.lock()
            let stillCurrent = (scanGeneration == expectedGen)
            lock.unlock()
            guard stillCurrent else { return }

            var pfd = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
            let ready = Darwin.poll(&pfd, 1, 80)
            if ready <= 0 { continue }

            var senderAddr = sockaddr_in()
            var senderLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let n = withUnsafeMutablePointer(to: &senderAddr) { ptr -> Int in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                    recvBuffer.withUnsafeMutableBytes { buf in
                        guard let base = buf.baseAddress else { return -1 }
                        return Darwin.recvfrom(fd, base, buf.count, 0, saPtr, &senderLen)
                    }
                }
            }
            guard n > 0 else { continue }
            var ipBuf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            var addrCopy = senderAddr.sin_addr
            let senderIP: String? = ipBuf.withUnsafeMutableBufferPointer { cBuf in
                guard let base = cBuf.baseAddress,
                      Darwin.inet_ntop(AF_INET, &addrCopy, base, socklen_t(INET_ADDRSTRLEN)) != nil
                else {
                    return nil
                }
                return String(cString: base)
            }
            let payloadData = Data(recvBuffer.prefix(n))
            if let entry = Self.parseUdp7359DiscoveryPayload(
                payloadData,
                fallbackHost: senderIP,
                queryKind: kind
            ) {
                lock.lock()
                if scanGeneration == expectedGen {
                    // Deduplicate by normalized baseURL across Bonjour & UDP 7359
                    let existsSameOrigin = collected.values.contains {
                        $0.baseURL.caseInsensitiveCompare(entry.baseURL) == .orderedSame
                            && $0.serverKind == entry.serverKind
                    }
                    if !existsSameOrigin && (collected[entry.id] != nil || collected.count < Self.maxDiscoveredServersCount) {
                        collected[entry.id] = entry
                        let snapshot = collected.values.sorted { $0.name < $1.name }
                        let cb = onUpdateHandler
                        lock.unlock()
                        cb?(snapshot)
                    } else {
                        lock.unlock()
                    }
                } else {
                    lock.unlock()
                }
            }
        }
    }
}
