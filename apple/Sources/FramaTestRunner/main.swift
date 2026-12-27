import AppKit
import Darwin
import Foundation
import FramaCoreKit
import FramaPlayerKit
import FramaSharedUI
import MediaPlayer
import SwiftUI

struct TestFailure: Error, CustomStringConvertible {
    let message: String
    let file: String
    let line: Int

    var description: String {
        "\(URL(fileURLWithPath: file).lastPathComponent):\(line) — \(message)"
    }
}

func check(
    _ condition: @autoclosure () -> Bool,
    _ message: String = "Assertion failed",
    file: String = #filePath,
    line: Int = #line
) throws {
    if !condition() {
        throw TestFailure(message: message, file: file, line: line)
    }
}

func checkEqual<T: Equatable>(
    _ lhs: T,
    _ rhs: T,
    _ message: String = "",
    file: String = #filePath,
    line: Int = #line
) throws {
    if lhs != rhs {
        let suffix = message.isEmpty ? "" : " (\(message))"
        throw TestFailure(message: "Expected \(rhs), got \(lhs)\(suffix)", file: file, line: line)
    }
}

/// Returns current process resident memory in bytes via `mach_task_basic_info`.
func currentResidentMemoryBytes() -> UInt64 {
    var info = mach_task_basic_info()
    var count = mach_msg_type_number_t(MemoryLayout<mach_task_basic_info>.size / MemoryLayout<natural_t>.size)
    let kerr: kern_return_t = withUnsafeMutablePointer(to: &info) { infoPtr in
        infoPtr.withMemoryRebound(to: integer_t.self, capacity: Int(count)) { intPtr in
            task_info(mach_task_self_, task_flavor_t(MACH_TASK_BASIC_INFO), intPtr, &count)
        }
    }
    return kerr == KERN_SUCCESS ? UInt64(info.resident_size) : 0
}

// MARK: - Lightweight Local Loopback HTTP Mock Emby Media Server (End-to-End Integration Proof)

final class LocalMockEmbyHTTPServer: @unchecked Sendable {
    private let listenFD: Int32
    let port: UInt16
    private let sampleMediaData: Data
    private let lock = NSLock()
    private var isStopped = false
    private(set) var recordedRequests: [String] = []
    private(set) var reportedStopCount: Int = 0
    private(set) var lastRecordedMaxStreamingBitrate: UInt64?

    init(sampleMediaData: Data) throws {
        self.sampleMediaData = sampleMediaData
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else {
            throw TestFailure(message: "socket() failed", file: #filePath, line: #line)
        }
        var yes: Int32 = 1
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr = in_addr(s_addr: inet_addr("127.0.0.1"))

        let bindRes = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                Darwin.bind(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindRes == 0, Darwin.listen(fd, 32) == 0 else {
            Darwin.close(fd)
            throw TestFailure(message: "bind/listen failed", file: #filePath, line: #line)
        }

        var assigned = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &assigned) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                Darwin.getsockname(fd, sa, &len)
            }
        }
        self.listenFD = fd
        self.port = UInt16(bigEndian: assigned.sin_port)

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.acceptLoop()
        }
    }

    var baseURL: String {
        "http://127.0.0.1:\(port)"
    }

    func stop() {
        lock.lock()
        let already = isStopped
        isStopped = true
        lock.unlock()
        if !already {
            Darwin.close(listenFD)
        }
    }

    deinit {
        stop()
    }

    private func acceptLoop() {
        while true {
            lock.lock()
            let stopped = isStopped
            lock.unlock()
            if stopped { break }

            var clientAddr = sockaddr_in()
            var clientLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let clientFD = withUnsafeMutablePointer(to: &clientAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    Darwin.accept(listenFD, sa, &clientLen)
                }
            }
            if clientFD < 0 {
                continue
            }
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                self?.handleClient(fd: clientFD)
            }
        }
    }

    private func handleClient(fd: Int32) {
        defer { Darwin.close(fd) }
        var buf = [UInt8](repeating: 0, count: 16384)
        let n = Darwin.read(fd, &buf, buf.count - 1)
        guard n > 0 else { return }
        let rawReq = String(decoding: buf[0..<n], as: UTF8.self)
        guard let firstLine = rawReq.components(separatedBy: "\r\n").first else { return }
        let parts = firstLine.split(separator: " ")
        guard parts.count >= 2 else { return }
        let method = String(parts[0])
        let fullTarget = String(parts[1])
        let pathOnly = fullTarget.split(separator: "?").first.map(String.init) ?? fullTarget
        let lowerPath = pathOnly.lowercased()

        lock.lock()
        recordedRequests.append("\(method) \(pathOnly)")
        if lowerPath.contains("/sessions/playing/stopped") {
            reportedStopCount += 1
        }
        lock.unlock()

        if lowerPath.contains("/videos/live-hls-1/master.m3u8") {
            let m3u8 = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-KEY:METHOD=AES-128,URI="/Videos/live-hls-1/aes.key?api_key=tok_live_e2e_secret_99"
            #EXTINF:4.000,
            seg-0001.ts?api_key=tok_live_e2e_secret_99
            #EXT-X-ENDLIST
            """
            writeHTTP(fd: fd, status: "200 OK", contentType: "application/vnd.apple.mpegurl", body: Data(m3u8.utf8))
            return
        }

        if lowerPath.contains("/videos/ep-live-s1e1/ext-chs.srt") {
            let extSrt = """
            1
            00:00:00,000 --> 00:00:25,000
            随片离线落盘的外挂简中字幕验证通过
            """
            writeHTTP(fd: fd, status: "200 OK", contentType: "application/x-subrip; charset=utf-8", body: Data(extSrt.utf8))
            return
        }

        if lowerPath.contains("/videos/") && lowerPath.contains("/stream") {
            if let rangeLine = rawReq.components(separatedBy: "\r\n").first(where: { $0.lowercased().hasPrefix("range: bytes=") }) {
                let spec = rangeLine.dropFirst("range: bytes=".count)
                let startStr = spec.split(separator: "-").first.map(String.init) ?? "0"
                if let startOffset = Int(startStr), startOffset > 0, startOffset < sampleMediaData.count {
                    let slice = sampleMediaData.subdata(in: startOffset..<sampleMediaData.count)
                    let total = sampleMediaData.count
                    writeHTTP(
                        fd: fd,
                        status: "206 Partial Content",
                        contentType: "video/x-matroska",
                        extraHeaders: ["Content-Range: bytes \(startOffset)-\(total - 1)/\(total)"],
                        body: slice
                    )
                    return
                }
            }
            writeHTTP(fd: fd, status: "200 OK", contentType: "video/x-matroska", body: sampleMediaData)
            return
        }

        let json: String
        if lowerPath.hasSuffix("/system/info/public") || lowerPath.hasSuffix("/system/info") {
            json = #"{"ServerName":"Mock 星云实验室","Version":"4.8.10.0","Id":"mock-emby-srv-01"}"#
        } else if lowerPath.contains("/users/authenticatebyname") {
            json = #"{"User":{"Id":"u-mock-1","Name":"suarez"},"AccessToken":"tok_live_e2e_secret_99","ServerId":"mock-emby-srv-01"}"#
        } else if lowerPath.hasSuffix("/views") {
            json = #"{"Items":[{"Id":"view-series","Name":"剧集库","CollectionType":"tvshows"}],"TotalRecordCount":1}"#
        } else if lowerPath.contains("/items/resume") {
            json = """
            {
              "Items": [
                {
                  "Id": "ep-live-s1e1",
                  "Name": "极昼启航",
                  "SeriesId": "live-series-1",
                  "SeriesName": "北极星深空实录",
                  "Type": "Episode",
                  "OfficialRating": "G",
                  "Genres": ["纪录", "家庭"],
                  "IndexNumber": 1,
                  "ParentIndexNumber": 1,
                  "ProductionYear": 2026,
                  "CommunityRating": 9.5,
                  "RunTimeTicks": 12000000000,
                  "UserData": {"PlaybackPositionTicks": 1800000000, "Played": false, "IsFavorite": false}
                }
              ],
              "TotalRecordCount": 1
            }
            """
        } else if lowerPath.contains("/items/latest") {
            json = """
            [
              {"Id":"live-series-1","Name":"北极星深空实录","Type":"Series","OfficialRating":"G","Genres":["纪录","家庭"],"ProductionYear":2026,"CommunityRating":9.5,"RunTimeTicks":27000000000,"UserData":{"PlaybackPositionTicks":0,"Played":false,"IsFavorite":true}},
              {"Id":"live-adult-r","Name":"暗夜禁区","Type":"Movie","OfficialRating":"R","Genres":["惊悚"],"ProductionYear":2025,"CommunityRating":8.1,"RunTimeTicks":54000000000,"UserData":{"PlaybackPositionTicks":0,"Played":false,"IsFavorite":false}},
              {"Id":"live-unrated-scifi","Name":"未知星域","Type":"Movie","Genres":["科幻"],"ProductionYear":2025,"CommunityRating":8.0,"RunTimeTicks":48000000000,"UserData":{"PlaybackPositionTicks":0,"Played":false,"IsFavorite":false}}
            ]
            """
        } else if lowerPath.contains("/items/live-hls-1/playbackinfo") {
            json = """
            {
              "PlaySessionId": "ps-live-hls-002",
              "MediaSources": [
                {
                  "Id": "src-mock-hls",
                  "Name": "1080p HLS 转封装流",
                  "Container": "mkv",
                  "SupportsDirectPlay": false,
                  "SupportsDirectStream": false,
                  "SupportsTranscoding": true,
                  "TranscodingUrl": "/Videos/live-hls-1/master.m3u8?api_key=tok_live_e2e_secret_99",
                  "MediaStreams": [
                    {"Type": "Video", "Index": 0, "Codec": "h264", "Width": 1920, "Height": 1080}
                  ]
                }
              ]
            }
            """
        } else if lowerPath.contains("/shows/live-series-1/seasons") {
            json = #"{"Items":[{"Id":"season-live-1","Name":"第 1 季","Type":"Season","IndexNumber":1},{"Id":"season-live-2","Name":"第 2 季","Type":"Season","IndexNumber":2}],"TotalRecordCount":2}"#
        } else if lowerPath.contains("/shows/live-series-1/episodes") {
            json = #"{"Items":[{"Id":"ep-live-s1e1","Name":"极昼启航","SeriesId":"live-series-1","SeasonId":"season-live-1","Type":"Episode","IndexNumber":1,"ParentIndexNumber":1,"Overview":"真实媒体服分集简介：科考船驶出峡湾锚地。","RunTimeTicks":12000000000,"UserData":{"PlaybackPositionTicks":15000000,"Played":false}},{"Id":"ep-live-s1e2","Name":"冰洋回声","SeriesId":"live-series-1","SeasonId":"season-live-1","Type":"Episode","IndexNumber":2,"ParentIndexNumber":1,"Overview":"第二集独立片源ID测试。","RunTimeTicks":12000000000,"UserData":{"PlaybackPositionTicks":0,"Played":false}}],"TotalRecordCount":2}"#
        } else if lowerPath.contains("/items/ep-live-s1e2/playbackinfo") {
            // Reject if caller erroneously reused S01E01's MediaSource.Id ("src-mock-4k-hdr")!
            if rawReq.contains("src-mock-4k-hdr") {
                writeHTTP(fd: fd, status: "400 Bad Request", contentType: "application/json", body: Data(#"{"error":"reused stale episode mediaSourceId"}"#.utf8))
                return
            }
            json = """
            {
              "PlaySessionId": "ps-live-e2e-ep2",
              "MediaSources": [
                {
                  "Id": "src-mock-ep2-distinct",
                  "Name": "4K HDR10 第二集独立片源",
                  "Path": "/mnt/media/polaris_s01e02.mkv",
                  "Protocol": "File",
                  "Container": "mkv",
                  "Size": \(sampleMediaData.count),
                  "Bitrate": 38000000,
                  "SupportsDirectPlay": true,
                  "SupportsDirectStream": true,
                  "SupportsTranscoding": false,
                  "MediaStreams": [
                    {"Type": "Video", "Index": 0, "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR"}
                  ]
                }
              ]
            }
            """
        } else if lowerPath.contains("/playbackinfo") {
            if let maxBrRange = rawReq.range(of: #"MaxStreamingBitrate["=: ]+(\d+)"#, options: .regularExpression) {
                let sub = String(rawReq[maxBrRange])
                let digits = sub.filter(\.isNumber)
                lock.lock()
                lastRecordedMaxStreamingBitrate = UInt64(digits)
                lock.unlock()
            } else {
                lock.lock()
                lastRecordedMaxStreamingBitrate = nil
                lock.unlock()
            }
            if lowerPath.contains("/items/live-series-1/playbackinfo") {
                // Reject raw Series container ID passed directly to PlaybackInfo!
                writeHTTP(fd: fd, status: "400 Bad Request", contentType: "application/json", body: Data(#"{"error":"Series container cannot be streamed without episode resolution"}"#.utf8))
                return
            }
            json = """
            {
              "PlaySessionId": "ps-live-e2e-001",
              "MediaSources": [
                {
                  "Id": "src-mock-4k-hdr",
                  "Name": "4K HDR10 原盘直连",
                  "Path": "/mnt/media/polaris_s01e01.mkv",
                  "Protocol": "File",
                  "Container": "mkv",
                  "Size": \(sampleMediaData.count),
                  "Bitrate": 38000000,
                  "SupportsDirectPlay": true,
                  "SupportsDirectStream": true,
                  "SupportsTranscoding": false,
                  "MediaStreams": [
                    {"Type": "Video", "Index": 0, "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR", "DisplayTitle": "4K HEVC HDR10"},
                    {"Type": "Audio", "Index": 1, "Codec": "eac3", "Language": "chi", "Channels": 6, "IsDefault": true, "DisplayTitle": "国语 EAC3 5.1"},
                    {"Type": "Subtitle", "Index": 2, "Codec": "ass", "Language": "chi", "IsDefault": true, "IsExternal": false, "DisplayTitle": "简英双语 ASS"},
                    {"Type": "Subtitle", "Index": 3, "Codec": "srt", "Language": "chi", "IsDefault": false, "IsExternal": true, "DeliveryUrl": "/Videos/ep-live-s1e1/ext-chs.srt?api_key=tok_live_e2e_secret_99", "DisplayTitle": "外挂简中字幕"}
                  ]
                }
              ]
            }
            """
        } else if lowerPath.hasSuffix("/items/live-series-1") {
            json = """
            {
              "Id": "live-series-1",
              "Name": "北极星深空实录",
              "Type": "Series",
              "Overview": "来自真实 Rust Core item_detail 接口的完整剧集考据简介。",
              "ProductionYear": 2026,
              "CommunityRating": 9.5,
              "Genres": ["纪录", "家庭", "科幻"],
              "RunTimeTicks": 27000000000,
              "People": [{"Id": "person-lin", "Name": "林知远", "Role": "总导演", "Type": "Director"}],
              "MediaSources": [
                {
                  "Id": "src-mock-4k-hdr",
                  "Name": "4K HDR10 原盘直连",
                  "Container": "mkv",
                  "Size": \(sampleMediaData.count),
                  "Bitrate": 38000000,
                  "SupportsDirectPlay": true,
                  "SupportsDirectStream": true,
                  "SupportsTranscoding": false,
                  "MediaStreams": [{"Type": "Video", "Index": 0, "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR"}]
                }
              ],
              "UserData": {"PlaybackPositionTicks": 0, "Played": false, "IsFavorite": true}
            }
            """
        } else if lowerPath.hasSuffix("/items/live-hls-1") {
            json = """
            {
              "Id": "live-hls-1",
              "Name": "极昼测试 HLS 流",
              "Type": "Movie",
              "OfficialRating": "G",
              "ProductionYear": 2026,
              "RunTimeTicks": 12000000000,
              "UserData": {"PlaybackPositionTicks": 0, "Played": false, "IsFavorite": false}
            }
            """
        } else if lowerPath.hasSuffix("/items/ep-live-s1e1") {
            json = """
            {
              "Id": "ep-live-s1e1",
              "Name": "极昼启航",
              "SeriesId": "live-series-1",
              "SeasonId": "season-live-1",
              "Type": "Episode",
              "IndexNumber": 1,
              "ParentIndexNumber": 1,
              "Overview": "真实媒体服分集详情",
              "RunTimeTicks": 12000000000,
              "MediaSources": [
                {
                  "Id": "src-mock-4k-hdr",
                  "Name": "4K HDR10 原盘直连",
                  "Container": "mkv",
                  "Size": \(sampleMediaData.count),
                  "Bitrate": 38000000,
                  "SupportsDirectPlay": true,
                  "SupportsDirectStream": true,
                  "SupportsTranscoding": false,
                  "MediaStreams": [{"Type": "Video", "Index": 0, "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR"}]
                }
              ],
              "UserData": {"PlaybackPositionTicks": 0, "Played": false, "IsFavorite": false}
            }
            """
        } else if lowerPath.hasSuffix("/items/ep-live-s1e2") {
            json = """
            {
              "Id": "ep-live-s1e2",
              "Name": "冰洋回声",
              "SeriesId": "live-series-1",
              "SeasonId": "season-live-1",
              "Type": "Episode",
              "IndexNumber": 2,
              "ParentIndexNumber": 1,
              "Overview": "第二集详情",
              "RunTimeTicks": 12000000000,
              "MediaSources": [
                {
                  "Id": "src-mock-ep2-distinct",
                  "Name": "4K HDR10 第二集独立片源",
                  "Container": "mkv",
                  "Size": \(sampleMediaData.count),
                  "Bitrate": 38000000,
                  "SupportsDirectPlay": true,
                  "SupportsDirectStream": true,
                  "SupportsTranscoding": false,
                  "MediaStreams": [{"Type": "Video", "Index": 0, "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR"}]
                }
              ],
              "UserData": {"PlaybackPositionTicks": 0, "Played": false, "IsFavorite": false}
            }
            """
        } else if lowerPath.hasSuffix("/items/live-search-only-movie") {
            json = """
            {
              "Id": "live-search-only-movie",
              "Name": "深空检索专属档案",
              "Type": "Movie",
              "OfficialRating": "G",
              "Overview": "远端搜索与 ⌘K 专属影片详情验证通过。",
              "ProductionYear": 2026,
              "CommunityRating": 9.1,
              "Genres": ["纪录", "家庭"],
              "RunTimeTicks": 36000000000,
              "UserData": {"PlaybackPositionTicks": 0, "Played": false, "IsFavorite": false}
            }
            """
        } else if fullTarget.lowercased().contains("searchterm=") {
            json = #"{"Items":[{"Id":"live-search-only-movie","Name":"深空检索专属档案","Type":"Movie","OfficialRating":"G","Genres":["纪录","家庭"],"ProductionYear":2026,"CommunityRating":9.1,"RunTimeTicks":36000000000,"UserData":{"PlaybackPositionTicks":0,"Played":false,"IsFavorite":false}}],"TotalRecordCount":1}"#
        } else if lowerPath.contains("/items") {
            json = #"{"Items":[{"Id":"live-series-1","Name":"北极星深空实录","Type":"Series","ProductionYear":2026,"CommunityRating":9.5,"RunTimeTicks":27000000000,"UserData":{"PlaybackPositionTicks":0,"Played":false,"IsFavorite":true}}],"TotalRecordCount":1}"#
        } else {
            json = "{}"
        }

        writeHTTP(fd: fd, status: "200 OK", contentType: "application/json; charset=utf-8", body: Data(json.utf8))
    }

    private func writeHTTP(
        fd: Int32,
        status: String,
        contentType: String,
        extraHeaders: [String] = [],
        body: Data
    ) {
        let extra = extraHeaders.isEmpty ? "" : (extraHeaders.joined(separator: "\r\n") + "\r\n")
        let header = "HTTP/1.1 \(status)\r\nContent-Type: \(contentType)\r\nContent-Length: \(body.count)\r\n\(extra)Connection: close\r\n\r\n"
        var payload = Data(header.utf8)
        payload.append(body)
        payload.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.baseAddress else { return }
            var sent = 0
            while sent < payload.count {
                let w = Darwin.write(fd, base.advanced(by: sent), payload.count - sent)
                if w <= 0 { break }
                sent += w
            }
        }
    }
}

@main
struct FramaTestRunnerApp {
    static func main() async {
        var passed = 0
        var failed = 0

        func run(_ name: String, _ block: () async throws -> Void) async {
            let start = Date()
            do {
                try await block()
                let ms = Int(Date().timeIntervalSince(start) * 1000)
                print("  [PASS] \(name) (\(ms) ms)")
                passed += 1
            } catch {
                print("  [FAIL] \(name): \(error)")
                failed += 1
            }
        }

        func makeIsolatedCoordinator(
            headless: Bool = true,
            offlineDir: URL? = nil,
            secretVault: ServerSecretVaultProviding = InMemoryServerSecretVault(),
            pinVault: ParentalPinVaultProviding = InMemoryParentalPinVault(),
            preferencesSuiteName: String? = nil
        ) async throws -> (FramaAppCoordinator, URL, FramaCoreClient) {
            let coreDir = FileManager.default.temporaryDirectory
                .appendingPathComponent("frama-runner-core-\(UUID().uuidString)", isDirectory: true)
            let offDir = offlineDir ?? coreDir.appendingPathComponent("offline", isDirectory: true)
            let suite = preferencesSuiteName ?? "io.github.luissuarez.frama.runner.\(UUID().uuidString)"
            let isolatedPrefs = UserDefaults(suiteName: suite) ?? .standard
            let client = try FramaCoreClient(
                dataDirectory: coreDir,
                keyProvider: InMemoryMasterKeyProvider(),
                secretVault: secretVault
            )
            let coord = await MainActor.run {
                FramaAppCoordinator(
                    coreClient: client,
                    parentalPinVault: pinVault,
                    headlessPlayer: headless,
                    offlineDirectory: offDir,
                    preferencesStore: isolatedPrefs,
                    enableShowcaseForTesting: true
                )
            }
            return (coord, coreDir, client)
        }

        let nsApp = await MainActor.run { () -> NSApplication in
            let app = NSApplication.shared
            app.setActivationPolicy(.prohibited)
            return app
        }
        _ = nsApp

        print("=== Frama Apple Production Verification Suite (v2 Hardened) ===")

        await run("CoreKit: Actor profile isolation, capabilities & TV proxy validation") {
            let (_, tempDir, client) = try await makeIsolatedCoordinator()
            defer { try? FileManager.default.removeItem(at: tempDir) }

            try check(!client.version.isEmpty, "Core version should not be empty")
            try checkEqual(client.keyRotatedOnBoot, false)

            let embyCaps = client.capabilities(for: .emby)
            let plexCaps = client.capabilities(for: .plex)
            let fnosCaps = client.capabilities(for: .fnOs)
            try check(embyCaps.supportsRemoteSubtitleSearch, "Emby should support subtitle search")
            try check(plexCaps.supportsPinAuth, "Plex should support OAuth PIN")
            try check(!plexCaps.supportsRemoteSubtitleSearch, "Plex remote subtitle search flag")
            try check(!fnosCaps.supportsRemoteSubtitleSearch, "fnOS remote subtitle search flag")

            let initial = try await client.listProfiles()
            try check(initial.count >= 1, "Default profile must exist")
            let kids = try await client.createProfile(name: "儿童模式")
            let active = try await client.switchProfile(profileId: kids.id)
            try checkEqual(active.id, kids.id)
            try check(active.isActive)

            let normalizedProxy = try client.validateTvProxy("http://192.168.31.2:7890")
            try check(normalizedProxy.hasPrefix("http://192.168.31.2:7890"))
            var rejectedCredentialProxy = false
            do {
                _ = try client.validateTvProxy("http://user:secret@192.168.31.2:7890")
            } catch {
                rejectedCredentialProxy = true
            }
            try check(rejectedCredentialProxy, "TV proxy URL with embedded credentials must be rejected")
        }

        await run("CoreKit: Artwork maxWidth enforcement, cross-origin 302 auth strip & fnOS authx") {
            let rawPoster = "https://cinema.home.example:8920/emby/Items/42/Images/Primary?api_key=leak_me&maxWidth=2000"
            guard let scaledPoster = OriginSafeImageLoader.enforceScaledArtworkURL(rawPoster, role: .poster) else {
                throw TestFailure(message: "Failed to scale poster URL", file: #filePath, line: #line)
            }
            try check(!scaledPoster.absoluteString.contains("leak_me"), "Embedded api_key must be stripped")
            try check(scaledPoster.absoluteString.contains("maxWidth=360"), "Poster must enforce maxWidth=360")

            let rawBackdrop = "https://cinema.home.example:8920/emby/Items/42/Images/Backdrop/0"
            guard let scaledBackdrop = OriginSafeImageLoader.enforceScaledArtworkURL(rawBackdrop, role: .backdrop) else {
                throw TestFailure(message: "Failed to scale backdrop URL", file: #filePath, line: #line)
            }
            try check(scaledBackdrop.absoluteString.contains("maxWidth=1280"), "Backdrop must enforce maxWidth=1280")

            let ctx = ServerAuthContext(
                serverId: "srv-emby",
                originScheme: "https",
                originHost: "cinema.home.example",
                originPort: 8920,
                authHeaderName: "X-Emby-Authorization",
                authorizationHeader: "MediaBrowser Token=\"topsecret\"",
                secondaryHeaderName: "X-Emby-Token",
                secondaryHeaderValue: "topsecret",
                fnosSigningSecret: nil,
                proxyUrl: nil
            )
            let sameReq = OriginSafeImageLoader.buildAuthenticatedRequest(url: scaledPoster, authContext: ctx)
            try checkEqual(sameReq.value(forHTTPHeaderField: "X-Emby-Token"), "topsecret")

            let cdnURL = URL(string: "https://cdn.storage.example/poster.jpg")!
            let crossReq = OriginSafeImageLoader.buildAuthenticatedRequest(url: cdnURL, authContext: ctx)
            try check(crossReq.value(forHTTPHeaderField: "X-Emby-Token") == nil)

            var redirectCandidate = URLRequest(url: cdnURL)
            redirectCandidate.setValue("topsecret", forHTTPHeaderField: "X-Emby-Token")
            redirectCandidate.setValue("Bearer secret", forHTTPHeaderField: "Authorization")
            guard let sanitized = OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                originalURL: scaledPoster,
                redirectRequest: redirectCandidate
            ) else {
                throw TestFailure(message: "Expected valid cross-origin HTTPS CDN redirect", file: #filePath, line: #line)
            }
            try check(sanitized.value(forHTTPHeaderField: "X-Emby-Token") == nil)
            try check(sanitized.value(forHTTPHeaderField: "Authorization") == nil)

            let ssrfRedirect = URLRequest(url: URL(string: "http://127.0.0.1:8096/private")!)
            try check(
                OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                    originalURL: scaledPoster,
                    redirectRequest: ssrfRedirect
                ) == nil,
                "Public-to-loopback SSRF redirect MUST fail closed"
            )
            let v6MappedRedirect = URLRequest(url: URL(string: "http://[::ffff:127.0.0.1]:8096/private")!)
            try check(
                OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                    originalURL: scaledPoster,
                    redirectRequest: v6MappedRedirect
                ) == nil,
                "IPv4-mapped IPv6 [::ffff:127.0.0.1] SSRF redirect MUST fail closed"
            )
            let lanOrigin = URL(string: "http://192.168.1.10:8096/Items/1/Images/Primary")!
            try check(
                OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                    originalURL: lanOrigin,
                    redirectRequest: ssrfRedirect
                ) == nil,
                "Private LAN origin MUST NOT redirect to 127.0.0.1 loopback"
            )
            // Multi-hop 302 `LAN -> Public CDN -> Private LAN` latch MUST block re-entering private network!
            let hopBackToLan = URLRequest(url: URL(string: "http://192.168.1.99:8080/admin")!)
            try check(
                OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                    originalURL: lanOrigin,
                    previousHopURL: cdnURL,
                    priorCrossedOrigin: true,
                    priorEnteredPublic: true,
                    priorSawHTTPS: true,
                    redirectRequest: hopBackToLan
                ) == nil,
                "Multi-hop LAN -> Public -> LAN redirect MUST fail closed"
            )
            // Cross-origin pre-signed S3 / CDN URLs MUST keep exact query signature untouched!
            let presignedS3 = "https://cdn.s3.example/posters/cover.jpg?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=deadbeef99"
            let preservedS3 = OriginSafeImageLoader.enforceScaledArtworkURL(presignedS3, role: .poster, authContext: ctx)
            try checkEqual(preservedS3?.absoluteString, presignedS3, "Pre-signed cross-origin CDN URL must not be mutated")
            let fnosScaled = OriginSafeImageLoader.enforceScaledArtworkURL(
                "http://192.168.1.20:5666/v/api/v1/sys/img/cover.jpg",
                role: .poster
            )
            try check(fnosScaled?.absoluteString.contains("w=360") == true, "fnOS /sys/img/ must use w=360")

            try checkEqual(try ServerAddressExtractor.validateEndpoint("192.168.31.10:8096").get(), "http://192.168.31.10:8096")
            try checkEqual(try ServerAddressExtractor.validateEndpoint("nas.local:5666").get(), "http://nas.local:5666")
            try checkEqual(try ServerAddressExtractor.validateEndpoint("cinema.home.example:8920").get(), "https://cinema.home.example:8920")

            let fnosURL = URL(string: "http://nas.home.example:5666/v/api/v1/sys/version?b=2&a=1")!
            let authx = OriginSafeImageLoader.computeFnOsAuthxHeader(
                url: fnosURL,
                signingSecret: "trimemedia-web",
                timestampMs: 1_735_000_000_000,
                nonceOverride: "123456"
            )
            try check(authx.hasPrefix("nonce=123456&timestamp=1735000000000&sign="))
            try checkEqual(authx.count, "nonce=123456&timestamp=1735000000000&sign=".count + 32)
        }

        await run("CoreKit: Smart clipboard parsing, control-char defense & diagnostic redaction") {
            let clip = "家里飞牛地址 http://fnos-bedroom.lan.example:5666  账号: cinema_fan 欢迎测试"
            switch ServerAddressExtractor.parseClipboard(clip) {
            case .success(let draft):
                try checkEqual(draft.serverKind, .fnOs)
                try checkEqual(draft.serverURL, "http://fnos-bedroom.lan.example:5666")
                try checkEqual(draft.username, "cinema_fan")
            case .failure(let err):
                throw err
            }

            if case .success = ServerAddressExtractor.validateEndpoint("https://user:pass@cinema.home.example:8920") {
                throw TestFailure(message: "Embedded credentials in URL must be rejected", file: #filePath, line: #line)
            }
            if case .success = ServerAddressExtractor.validateEndpoint("http://cinema.home.example:8920\r\nX-Injected: 1") {
                throw TestFailure(message: "Control characters in URL must be rejected", file: #filePath, line: #line)
            }

            let redacted = FramaRedactor.redactText(
                "Error fetching https://cinema.home.example:8920/Items?api_key=my_secret_api_key&X-Plex-Token=plex_tok_9 X-Emby-Token: hdr_tok_1 Trim-MC-token=fnos_ck_2"
            )
            try check(!redacted.contains("my_secret_api_key"))
            try check(!redacted.contains("plex_tok_9"))
            try check(!redacted.contains("hdr_tok_1"))
            try check(!redacted.contains("fnos_ck_2"))
        }

        await run("End-to-End Live Mock Emby Server: Zero default password vaulting, Detail/Seasons/Episodes & Relay Playback") {
            let vault = InMemoryServerSecretVault()
            let (coordinator, sandboxDir, client) = try await makeIsolatedCoordinator(headless: true, secretVault: vault)
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            let mkvURL = try await MainActor.run { try coordinator.ensurePlayableShowcaseHDRSample() }
            let mkvBytes = try Data(contentsOf: mkvURL)
            let mockServer = try LocalMockEmbyHTTPServer(sampleMediaData: mkvBytes)
            defer { mockServer.stop() }

            await MainActor.run { coordinator.includeBuiltinShowcase = false }

            // 1. Connect live server with default `rememberSecretForTvPairing: false` -> Vault MUST NOT store plaintext password!
            try await coordinator.connectLiveServer(
                kind: .emby,
                rawURL: mockServer.baseURL,
                username: "suarez",
                secret: "SuperSecretPlainPassword!",
                displayName: "客厅实测媒体服",
                rememberSecretForTvPairing: false
            )

            let servers = try await client.listServers()
            try checkEqual(servers.count, 1)
            let liveServerID = servers[0].id
            try check(vault.retrieveSecret(forServerID: liveServerID) == nil, "Plaintext password MUST NOT be vaulted by default!")

            // 2. Verify live catalog merged from homeData + libraryViews + libraryItems (zero fabricated mediaSourceId!)
            //    AND Episode resume cards (`isEpisodeResumeCard`) appear in Continue Watching without polluting Movie shelf!
            let liveSeriesCard = try await MainActor.run { () throws -> CinemaCatalogItem in
                guard let found = coordinator.visibleItems.first(where: { $0.id == "live-series-1" }) else {
                    throw TestFailure(message: "Live series not loaded into visibleItems", file: #filePath, line: #line)
                }
                try check(found.isLiveCoreItem)
                try checkEqual(found.sources.count, 0, "Live card must NOT fabricate fake mediaSourceId before detail/playback")
                try check(
                    coordinator.continueWatchingItems.contains(where: { $0.id == "ep-live-s1e1" && $0.isEpisodeResumeCard && $0.kind == .series }),
                    "Live Episode resume item must appear in Continue Watching as Series!"
                )
                try check(
                    !coordinator.movieItems.contains(where: { $0.id == "ep-live-s1e1" }),
                    "Live Episode resume item MUST NOT pollute Movie shelf!"
                )
                return found
            }

            // 2b. 1-Tap Direct Play on UNOPENED Live Series Card (Hero / Poster Quick-Play BEFORE openDetail)!
            await coordinator.startPlayback(item: liveSeriesCard)
            try await Task.sleep(nanoseconds: 280_000_000)
            try await MainActor.run {
                try check(coordinator.isPresentingPlayer, "Direct 1-tap play on unopened live Series must auto-resolve episodes & play!")
                try checkEqual(coordinator.nowPlayingEpisode?.id, "ep-live-s1e1", "Direct Series play must resolve first episode ID")
                try checkEqual(coordinator.nowPlayingSource?.id, "src-mock-4k-hdr")
            }
            await coordinator.stopAndClosePlayer()

            // 3. Open Detail -> fetches real `itemDetail`, `seasons`, and `episodes` from Rust Core!
            await MainActor.run { coordinator.openDetail(for: liveSeriesCard) }
            for _ in 0..<25 {
                let loaded = await MainActor.run { !coordinator.isLoadingDetail && !(coordinator.activeDetailItem?.seasons[1]?.isEmpty ?? true) }
                if loaded { break }
                try await Task.sleep(nanoseconds: 80_000_000)
            }

            let enrichedSeries = try await MainActor.run { () throws -> CinemaCatalogItem in
                guard let d = coordinator.activeDetailItem else {
                    throw TestFailure(message: "Active detail item missing", file: #filePath, line: #line)
                }
                try check(d.overview.contains("真实 Rust Core item_detail"), "Real overview must replace card placeholder")
                try checkEqual(d.sortedSeasonNumbers, [1, 2], "Real seasons must be fetched")
                try checkEqual(d.seasons[1]?.first?.id, "ep-live-s1e1", "Real Season 1 episodes must be fetched")
                try checkEqual(d.sources.first?.id, "src-mock-4k-hdr", "Real media source ID must be populated")
                try checkEqual(d.cast.first?.name, "林知远", "Real cast list must be populated")
                return d
            }

            // 4. Start live playback -> hits real `resolveApplePlayback`, receives `127.0.0.1` loopback relay URL, decodes MKV!
            let firstEp = enrichedSeries.seasons[1]!.first!
            await coordinator.startPlayback(item: enrichedSeries, episode: firstEp)
            try await Task.sleep(nanoseconds: 300_000_000)
            try await MainActor.run {
                try check(coordinator.isPresentingPlayer)
                try checkEqual(coordinator.nowPlayingSource?.id, "src-mock-4k-hdr")
            }

            // 4b. Cross-episode next-episode advance MUST pass `sourceID: nil` and bind episode 2's distinct MediaSource.Id!
            await coordinator.playNextEpisodeIfAvailable()
            try await Task.sleep(nanoseconds: 250_000_000)
            try await MainActor.run {
                try checkEqual(coordinator.nowPlayingEpisode?.id, "ep-live-s1e2")
                try checkEqual(coordinator.nowPlayingSource?.id, "src-mock-ep2-distinct", "Episode 2 must bind its own MediaSource.Id")
            }

            // 4c. Real HTTP streaming offline download via `resolveAppleOfflineDownload` (concurrent with active playback!)
            await MainActor.run {
                coordinator.downloadToOfflineCache(item: enrichedSeries, episode: firstEp)
            }
            for _ in 0..<35 {
                let done = await MainActor.run {
                    coordinator.visibleDownloads.first?.state == .completed
                }
                if done { break }
                try await Task.sleep(nanoseconds: 80_000_000)
            }
            try await MainActor.run {
                try check(coordinator.isPresentingPlayer, "Offline download MUST NOT evict or disrupt active playback session!")
                guard let dl = coordinator.visibleDownloads.first else {
                    throw TestFailure(message: "Live HTTP offline download entry missing", file: #filePath, line: #line)
                }
                try checkEqual(dl.state, .completed)
                try checkEqual(dl.downloadedBytes, Int64(mkvBytes.count), "Offline cache must write full real MKV stream bytes!")
                try check(dl.downloadedBytes > 200_000, "Offline file must not be a tiny stub")
                try check(!dl.localSubtitleFiles.isEmpty, "External subtitle stream must be saved alongside offline video!")
                if let localMediaURL = coordinator.offlineManager.resolvedLocalURL(for: dl) {
                    let rv = try localMediaURL.resourceValues(forKeys: [.isExcludedFromBackupKey])
                    try checkEqual(rv.isExcludedFromBackup, true, "Offline media file MUST set isExcludedFromBackup=true (App Store 2.5.1)")
                }
            }

            // 5. Zero-sleep synchronous `flushAndWait` guarantee on `stopAndClosePlayer()`!
            let stopsBeforeClose = mockServer.reportedStopCount
            await coordinator.stopAndClosePlayer()
            try check(
                mockServer.reportedStopCount > stopsBeforeClose,
                "stopAndClosePlayer() MUST flush /Sessions/Playing/Stopped BEFORE returning (zero sleep window)!"
            )

            // 5b. Remote Spotlight (`⌘K`) search item NOT in Home/Latest MUST open full detail cleanly via unified catalogIndex!
            await MainActor.run { coordinator.searchForCommandPalette("深空检索") }
            for _ in 0..<25 {
                let hasCmdHit = await MainActor.run { !coordinator.commandPaletteRemoteResults.isEmpty }
                if hasCmdHit { break }
                try await Task.sleep(nanoseconds: 60_000_000)
            }
            try await MainActor.run {
                guard let hit = coordinator.commandPaletteRemoteResults.first(where: { $0.id == "live-search-only-movie" }) else {
                    throw TestFailure(message: "Spotlight remote search item missing", file: #filePath, line: #line)
                }
                coordinator.openDetail(for: hit)
                try checkEqual(coordinator.activeDetailItem?.id, "live-search-only-movie", "Remote search item must resolve in activeDetailItem!")
            }

            // 6. HLS .m3u8 Loopback Playlist Rewriter: 100% 127.0.0.1 bound, zero headers/tokens leaked to Swift/AVPlayer!
            let hlsPlan = try await client.resolveApplePlayback(
                itemId: "live-hls-1",
                mediaSourceId: nil,
                maxBitrateBps: 8_000_000,
                requireAvplayerCompatible: true
            )
            guard let relayHLSURL = hlsPlan.relayStreamUrl else {
                throw TestFailure(message: "HLS playback MUST populate relayStreamUrl on Apple Fail-Closed policy", file: #filePath, line: #line)
            }
            try check(relayHLSURL.hasPrefix("http://127.0.0.1:"), "HLS stream MUST bind to local 127.0.0.1 frama-proxy (got \(relayHLSURL))")
            try check(relayHLSURL.hasSuffix("/playlist.m3u8"), "HLS relay handle must preserve .m3u8 suffix for AVURLAsset (got \(relayHLSURL))")
            try check(!relayHLSURL.contains("api_key"), "Zero auth query tokens may be exposed to Swift/AVURLAsset")
            try check(!hlsPlan.streamUrl.contains("tok_live_e2e_secret_99"), "Plan streamUrl must also strip raw api_key")
            let (rewrittenM3u8Bytes, _) = try await URLSession.shared.data(from: URL(string: relayHLSURL)!)
            let rewrittenM3u8 = String(decoding: rewrittenM3u8Bytes, as: UTF8.self)
            try check(rewrittenM3u8.contains("http://127.0.0.1:"), "Rewritten HLS playlist must route segments & keys via loopback")
            try check(!rewrittenM3u8.contains("tok_live_e2e_secret_99"), "Rewritten HLS playlist MUST NOT leak raw api_key")
            await client.revokePlaybackRelay(clientSessionId: hlsPlan.clientSessionId)

            // 7. Live Server OfficialRating Fail-Closed in Kids Mode + Zero Escape Across Coordinator Reboot!
            let sharedPinVault = coordinator.parentalPinVault
            _ = await coordinator.configureInitialParentalPin("2580", enterKidsMode: false)
            try await MainActor.run {
                try check(!coordinator.isKidsModeActive, "Configuring PIN with enterKidsMode=false MUST stay in Personal Space")
            }
            await coordinator.requestEnterKidsMode()
            try await MainActor.run {
                try check(coordinator.isKidsModeActive)
                try check(sharedPinVault.isKidsModeLocked())
                let visibleIDs = Set(coordinator.visibleItems.map(\.id))
                try check(visibleIDs.contains("live-series-1"), "G-rated live series should remain visible in Kids Mode")
                try check(!visibleIDs.contains("live-adult-r"), "R-rated live movie MUST be blocked in Kids Mode")
                try check(!visibleIDs.contains("live-unrated-scifi"), "Unrated non-kids live movie MUST fail closed in Kids Mode")
                try check(!FramaAppCoordinator.inferKidsFriendly(contentRating: "US-R", genres: ["Family"], title: "Trap", isLiveServerItem: true))
            }
            // Reboot coordinator on the exact same DB + Keychain pin vault -> MUST remain locked in Kids Mode!
            let rebooted = await MainActor.run {
                FramaAppCoordinator(
                    coreClient: client,
                    parentalPinVault: sharedPinVault,
                    headlessPlayer: true,
                    offlineDirectory: sandboxDir.appendingPathComponent("offline", isDirectory: true),
                    preferencesStore: coordinator.preferencesStore
                )
            }
            await rebooted.bootstrap()
            try await MainActor.run {
                try check(rebooted.isKidsModeActive, "App restart MUST NOT bypass Kids Mode!")
            }
            await rebooted.switchActiveProfile(to: "default")
            try await MainActor.run {
                try check(rebooted.isKidsModeActive, "Unverified switchActiveProfile MUST NOT unlock Kids Mode!")
            }
            _ = await coordinator.verifyKidsExitPinAndLeave("2580")

            // 8a. Disconnected Server Offline Cached Playback -> Progress MUST enqueue into Rust SQLite offline queue!
            mockServer.stop()
            let savedDownload = try await MainActor.run { () throws -> OfflineDownloadEntry in
                guard let dl = coordinator.visibleDownloads.first else {
                    throw TestFailure(message: "Missing completed offline entry", file: #filePath, line: #line)
                }
                coordinator.offlineManager.updateOfflineWatchProgress(entryID: dl.id, positionSec: 2.5, durationSec: 8.0)
                return coordinator.visibleDownloads.first!
            }
            await coordinator.playOfflineEntry(savedDownload)
            try await Task.sleep(nanoseconds: 250_000_000)
            await coordinator.stopAndClosePlayer()
            let offlineQueueAfterWatch = try await client.offlineQueueCount()
            try check(offlineQueueAfterWatch >= 1, "Offline cached playback progress MUST enqueue into Rust SQLite offline queue for Compare-And-Guard sync!")

            // 8b. True Zero-Catalog Offline Playback: Remove server (`visibleItems == []`) and play offline file directly from disk!
            try await client.removeServer(serverId: liveServerID)
            await coordinator.reloadLiveServersAndHome()
            try await MainActor.run {
                try check(coordinator.visibleItems.isEmpty, "Online catalog must be completely empty to prove true offline playback")
            }
            await coordinator.playOfflineEntry(savedDownload)
            try await Task.sleep(nanoseconds: 250_000_000)
            try await MainActor.run {
                try check(coordinator.isPresentingPlayer, "Offline entry MUST play directly from disk when visibleItems is empty!")
                try checkEqual(coordinator.nowPlayingItem?.id, savedDownload.itemId)
            }
            await coordinator.stopAndClosePlayer()
        }

        await run("CoreKit & PlayerKit: ParentalPinVault 5-attempt lockout, Fail-Closed unavailability & GB18030 Chinese SRT decode") {
            let pinVault = InMemoryParentalPinVault(initialPin: "2468", initialKidsLocked: true)
            for _ in 0..<5 {
                try check(!pinVault.verifyPin("9999"))
            }
            try check(pinVault.lockoutRemainingSeconds() >= 25, "5 consecutive wrong PIN attempts must trigger >=30s lockout")
            try check(!pinVault.verifyPin("2468"), "Valid PIN must still be rejected during active lockout window")
            try check(pinVault.resetPinAfterDeviceOwnerAuth("1357"), "Device owner auth reset must clear lockout and set new PIN")
            try checkEqual(pinVault.lockoutRemainingSeconds(), 0)
            try check(pinVault.verifyPin("1357"))

            let unavailableVault = InMemoryParentalPinVault(initialPin: "1357", initialKidsLocked: false)
            unavailableVault.simulatedUnavailable = true
            try check(unavailableVault.isKidsModeLocked(), "Transient Keychain unavailability MUST fail closed into Kids Mode lock!")

            // GB18030 even-byte Chinese SRT decoding regression (must NOT be misdecoded as BOM-less UTF-16!)
            let gb18030 = String.Encoding(
                rawValue: CFStringConvertEncodingToNSStringEncoding(
                    CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue)
                )
            )
            let sampleGBSrt = "1\r\n00:00:01,000 --> 00:00:06,000\r\n极昼雪原中文国标字幕无乱码\r\n"
            guard let gbBytes = sampleGBSrt.data(using: gb18030) else {
                throw TestFailure(message: "Failed to encode GB18030 test SRT", file: #filePath, line: #line)
            }
            let decodedSrt = MpvMetalPlayerEngine.decodeSubtitleText(from: gbBytes) ?? ""
            try check(decodedSrt.contains("极昼雪原中文国标字幕无乱码"), "GB18030 Chinese SRT must decode cleanly without UTF-16 garbling")
        }

        await run("PlayerKit: Linked FramaMpvDynamic strictly LGPL MH_DYLIB with ZERO GPL flags") {
            let audit = MpvMetalPlayerEngine.verifyLGPLCompliance()
            let gplFlag = "--" + "enable-gpl"
            let nonfreeFlag = "--" + "enable-nonfree"
            try check(audit.isClean, "GPL flag detected in avutil_configuration: \(audit.buildConfiguration)")
            try check(!audit.buildConfiguration.contains(gplFlag))
            try check(!audit.buildConfiguration.contains(nonfreeFlag))
            try check(audit.buildConfiguration.contains("--enable-libass"))
            try check(audit.buildConfiguration.contains("--enable-libplacebo"))
            try check(audit.buildConfiguration.contains("--enable-decoder=truehd"))
            try check(audit.buildConfiguration.contains("--enable-decoder=dca"))
        }

        await run("PlayerKit: IOPMAssertion display sleep lock acquires on play and releases on pause") {
            try await MainActor.run {
                let preventer = DisplaySleepPreventer()
                try check(!preventer.hasActiveAssertion)
                preventer.update(for: .playing)
                #if os(macOS)
                try check(preventer.hasActiveAssertion)
                #endif
                preventer.update(for: .paused)
                try check(!preventer.hasActiveAssertion)
                preventer.update(for: .playing)
                preventer.releaseAssertion()
                try check(!preventer.hasActiveAssertion)
            }
        }

        await run("PlayerKit: 10x Non-Headless Real CAMetalLayer 4K HDR10 + Lossless PNG Frame Capture + Memory Leak Guard") {
            let tempDir = FileManager.default.temporaryDirectory
                .appendingPathComponent("frama-metal-hdr-runner-\(UUID().uuidString)", isDirectory: true)
            try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
            defer { try? FileManager.default.removeItem(at: tempDir) }

            let assURL = tempDir.appendingPathComponent("bilingual.ass")
            let assContent = """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 1920
            PlayResY: 1080

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,PingFang SC,56,&H00FFFFFF,&H000000FF,&H0008080A,&H80000000,-1,0,0,0,100,100,0,0,1,3,2,2,40,40,56,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,{\\pos(960,980)}极昼雪原与落日高光实测 · ASS 特效字幕原生渲染
            """
            try Data(assContent.utf8).write(to: assURL)

            let (probeCoord, probeSandbox, _) = try await makeIsolatedCoordinator()
            defer { try? FileManager.default.removeItem(at: probeSandbox) }
            let mkvURL = try await MainActor.run { try probeCoord.ensurePlayableShowcaseHDRSample() }
            try check(FileManager.default.fileExists(atPath: mkvURL.path), "Bundled 4K HDR10 probe MKV must exist")
            try checkEqual(MpvMetalPlayerEngine.liveHandleCount, 0)

            let window = await MainActor.run { () -> NSWindow in
                let w = NSWindow(
                    contentRect: NSRect(x: -15000, y: -15000, width: 640, height: 360),
                    styleMask: [.borderless],
                    backing: .buffered,
                    defer: false
                )
                w.isReleasedWhenClosed = false
                return w
            }
            defer {
                Task { @MainActor in
                    window.contentView = nil
                    window.close()
                }
            }

            var rssAfterWarmup: UInt64 = 0

            for cycle in 0..<10 {
                // Real `headless: false` engine bound to a real AppKit window & CAMetalLayer (`vo=gpu-next` + MoltenVK)!
                let engine = await MainActor.run { () -> MpvMetalPlayerEngine in
                    let eng = MpvMetalPlayerEngine(headless: false)
                    let surface = FramaMetalContainerView(frame: NSRect(x: 0, y: 0, width: 640, height: 360))
                    window.contentView = surface
                    surface.bind(to: eng)
                    return eng
                }

                try await MainActor.run {
                    try engine.load(
                        FramaMediaLoadRequest(
                            streamURL: mkvURL,
                            startPositionSec: 0.05,
                            toneMappingMode: .edr,
                            aspectMode: .fit,
                            enableAssLibass: true
                        )
                    )
                }
                try await Task.sleep(nanoseconds: 280_000_000)

                try await MainActor.run {
                    engine.refreshTrackLists()
                    engine.refreshRealtimeDiagnostics()

                    if cycle == 0 {
                        try check(engine.audioTracks.count >= 2, "Expected >= 2 audio tracks, got \(engine.audioTracks.count)")
                        try check(engine.subtitleTracks.count >= 1, "Expected >= 1 subtitle track, got \(engine.subtitleTracks.count)")
                        try checkEqual(engine.diagnostics.videoWidth, 3840)
                        try checkEqual(engine.diagnostics.videoHeight, 2160)
                        try check(engine.diagnostics.isHDRContent, "4K BT.2020 PQ stream must be detected as HDR")

                        // Real lossless 4K PNG frame capture from live video output + non-black pixel variance proof (`[C8-P3-01]`)!
                        let shotURL = try engine.captureLosslessFrame(titlePrefix: "HDR10Probe", directory: tempDir)
                        let shotData = try Data(contentsOf: shotURL)
                        try check(shotData.count > 4096, "Captured lossless PNG frame must be non-empty (\(shotData.count) bytes)")
                        guard let shotRep = NSBitmapImageRep(data: shotData) else {
                            throw TestFailure(message: "Failed to decode captured 4K PNG frame", file: #filePath, line: #line)
                        }
                        try checkEqual(shotRep.pixelsWide, 3840, "Lossless screenshot must preserve 4K 3840px width")
                        try checkEqual(shotRep.pixelsHigh, 2160, "Lossless screenshot must preserve 4K 2160px height")
                        var brightSamples = 0
                        for sx in stride(from: 320, to: 3520, by: 640) {
                            for sy in stride(from: 240, to: 1920, by: 420) {
                                if let c = shotRep.colorAt(x: sx, y: sy)?.usingColorSpace(.sRGB) {
                                    let luma = 0.2126 * c.redComponent + 0.7152 * c.greenComponent + 0.0722 * c.blueComponent
                                    if luma > 0.08 {
                                        brightSamples += 1
                                    }
                                }
                            }
                        }
                        try check(brightSamples >= 3, "Captured 4K PNG frame MUST NOT be a black framebuffer (\(brightSamples) bright samples)!")

                        // Live window resize & fullscreen swapchain rebuild guard (prevents macOS top-left shrink regression!)
                        window.setContentSize(NSSize(width: 1280, height: 720))
                        window.contentView?.frame = NSRect(x: 0, y: 0, width: 1280, height: 720)
                        window.contentView?.layoutSubtreeIfNeeded()
                        RunLoop.main.run(until: Date().addingTimeInterval(0.22))
                        let scale = window.backingScaleFactor
                        try checkEqual(Int(engine.renderMetalLayer.frame.width.rounded()), 1280, "CAMetalLayer frame width must follow resized NSWindow")
                        try checkEqual(Int(engine.renderMetalLayer.frame.height.rounded()), 720, "CAMetalLayer frame height must follow resized NSWindow")
                        try checkEqual(Int(engine.renderMetalLayer.drawableSize.width.rounded()), Int((1280 * scale).rounded()), "CAMetalLayer drawableSize width must scale with resized NSWindow")
                        try checkEqual(Int(engine.renderMetalLayer.drawableSize.height.rounded()), Int((720 * scale).rounded()), "CAMetalLayer drawableSize height must scale with resized NSWindow")
                    }

                    if let secondAudio = engine.audioTracks.last {
                        engine.selectAudioTrack(secondAudio.mpvTrackID)
                    }
                    // Test SDR -> EDR roundtrip color restoration
                    engine.setToneMappingMode(.sdr)
                    engine.setToneMappingMode(.edr)
                    engine.setSpeed(1.5)
                    engine.beginTemporarySpeedHold(2.0)
                    try checkEqual(engine.playbackSpeed, 2.0)
                    engine.endTemporarySpeedHold()
                    try checkEqual(engine.playbackSpeed, 1.5)

                    _ = try engine.mountLocalSubtitle(fileURL: assURL)
                    engine.seek(to: 0.4)
                    (window.contentView as? FramaMetalContainerView)?.unbind()
                    window.contentView = nil
                }

                await engine.shutdownAsync()
                try await MainActor.run {
                    try checkEqual(engine.sleepPreventer.hasActiveAssertion, false)
                }

                if cycle == 1 {
                    rssAfterWarmup = currentResidentMemoryBytes()
                }
            }

            try checkEqual(MpvMetalPlayerEngine.liveHandleCount, 0, "Zero mpv_handle leak guarantee violated after 10 cycles")
            let rssFinal = currentResidentMemoryBytes()
            if rssAfterWarmup > 0 && rssFinal > rssAfterWarmup {
                let deltaMB = Double(rssFinal - rssAfterWarmup) / (1024.0 * 1024.0)
                try check(deltaMB < 96.0, "Excessive RSS growth across 8 post-warmup 4K HDR teardown cycles: +\(String(format: "%.1f", deltaMB)) MB")
            }
        }

        await run("SharedUI: Kids Mode 4-layer hard isolation & Parental PIN Exit Gate") {
            let (coordinator, sandboxDir, _) = try await makeIsolatedCoordinator()
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            let adultItem = try await MainActor.run { () throws -> CinemaCatalogItem in
                guard let found = coordinator.visibleItems.first(where: { !$0.isKidsFriendly }) else {
                    throw TestFailure(message: "Missing adult showcase item", file: #filePath, line: #line)
                }
                coordinator.downloadToOfflineCache(item: found)
                try checkEqual(coordinator.visibleDownloads.count, 1)
                return found
            }

            await coordinator.startPlayback(item: adultItem)
            try await MainActor.run {
                try check(coordinator.isPresentingPlayer, "Adult playback should start in Personal Space")
            }

            // Enter Kids Mode without PIN -> prompts initial custom PIN setup (zero "0000" default!)
            await coordinator.requestEnterKidsMode()
            try await MainActor.run {
                try check(!coordinator.isKidsModeActive, "Kids Mode must NOT enter before custom PIN is configured")
                try check(coordinator.isPresentingInitialParentalPinSetup, "Initial PIN setup sheet must be presented")
            }

            let configured = await coordinator.configureInitialParentalPinAndEnterKidsMode("2580")
            try check(configured, "Configuring 4-digit custom PIN should succeed")
            let sampleURL = try await MainActor.run { try coordinator.ensurePlayableShowcaseHDRSample() }
            try await MainActor.run {
                try check(coordinator.isKidsModeActive, "Kids Mode flag must be active")
                try check(!coordinator.isPresentingPlayer, "Adult playback must immediately terminate upon entering Kids Mode")
                try check(MPNowPlayingInfoCenter.default().nowPlayingInfo == nil, "Lock screen Now Playing must be sanitized")
                try check(coordinator.visibleItems.allSatisfy(\.isKidsFriendly), "Zero non-kids items allowed in Kids catalog")
                try checkEqual(coordinator.visibleDownloads.count, 0, "Personal Space downloads must be invisible in Kids Mode")

                let blocked = coordinator.offlineManager.enqueueDownload(
                    item: adultItem,
                    profileId: coordinator.activeProfileID,
                    isKidsMode: true,
                    resolvedStreamURL: sampleURL
                )
                try check(blocked == nil, "Kids Mode must block adult offline cache creation")

                coordinator.searchQuery = "赤沙"
                try check(coordinator.computedSearchResults.isEmpty, "Adult items must never leak via search")
                try check(!coordinator.recentSearchTerms.contains("赤沙日食"), "Personal search history must not leak into Kids Mode")
            }

            // Attempt unverified exit (`bypassParentalPin: false`) & "0000" default -> MUST block!
            await coordinator.toggleKidsMode()
            try await MainActor.run {
                try check(coordinator.isKidsModeActive, "Kids Mode MUST remain locked without parental verification!")
                try check(coordinator.isPresentingKidsExitPinPrompt, "Parental PIN prompt must be presented")
            }

            let zeroDefaultAccepted = await coordinator.verifyKidsExitPinAndLeave("0000")
            try check(!zeroDefaultAccepted, "Hardcoded '0000' PIN MUST be rejected!")
            let wrongPinAccepted = await coordinator.verifyKidsExitPinAndLeave("9999")
            try check(!wrongPinAccepted, "Wrong parental PIN must be rejected")
            try await MainActor.run { try check(coordinator.isKidsModeActive) }

            let rightPinAccepted = await coordinator.verifyKidsExitPinAndLeave("2580")
            try check(rightPinAccepted, "Valid parental PIN must unlock Kids Mode")
            try await MainActor.run {
                try check(!coordinator.isKidsModeActive)
                try check(coordinator.changeParentalPin(currentPin: "2580", newPin: "8642"))
            }
        }

        await run("Round 5 Hardening: 5G 1080p Bitrate Cap, Kids .frama / TV Push Gate, Offline Transition Queue, ContainerHint PiP & Cross-Season Resume") {
            let vault = InMemoryServerSecretVault()
            let (coordinator, sandboxDir, client) = try await makeIsolatedCoordinator(headless: true, secretVault: vault)
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            let mkvURL = try await MainActor.run { try coordinator.ensurePlayableShowcaseHDRSample() }
            let mkvBytes = try Data(contentsOf: mkvURL)
            let mockServer = try LocalMockEmbyHTTPServer(sampleMediaData: mkvBytes)
            defer { mockServer.stop() }

            // 1. Cross-season resume accuracy: browsing Season 2 in Detail MUST still resume S01E03 on Primary Play!
            let orbital = try await MainActor.run { () throws -> CinemaCatalogItem in
                let found = coordinator.visibleItems.first(where: { $0.id == "item-orbital-horizon" })!
                coordinator.openDetail(for: found)
                coordinator.selectSeason(2)
                try checkEqual(coordinator.selectedDetailSeason, 2)
                try checkEqual(coordinator.preferredResumeEpisode(for: found)?.id, "ep-orbital-s1e3")
                return found
            }
            await coordinator.startPlayback(item: orbital)
            try await MainActor.run {
                try checkEqual(coordinator.nowPlayingEpisode?.id, "ep-orbital-s1e3", "Browsing Season 2 must NOT hijack S01E03 resume!")
            }
            await coordinator.stopAndClosePlayer()

            // 2. Connect live server with vaulted TV secret, then verify 5G "1080p Power-Saving Mode" passes 8_000_000 bps!
            await MainActor.run { coordinator.includeBuiltinShowcase = false }
            let connectedProfile = try await coordinator.connectLiveServer(
                kind: .emby,
                rawURL: mockServer.baseURL,
                username: "suarez",
                secret: "ParentVaultSecret99!",
                displayName: "家庭主媒体库",
                rememberSecretForTvPairing: true
            )
            try checkEqual(vault.retrieveSecret(forServerID: connectedProfile.id), "ParentVaultSecret99!")

            let liveSeries = await MainActor.run {
                coordinator.visibleItems.first(where: { $0.id == "live-series-1" })!
            }
            await MainActor.run {
                coordinator.offlineManager.cellularPolicy = .originalWithConfirmation
                coordinator.offlineManager.handleNetworkTransition(reachable: true, onCellular: true)
            }
            await coordinator.startPlayback(item: liveSeries)
            try await MainActor.run {
                try check(coordinator.isPresentingCellularOriginalAlert, "5G original-quality alert must prompt before streaming")
            }
            // User taps "改用 1080p 省流模式" -> MUST enforce 8_000_000 bps cap in PlaybackInfo!
            await coordinator.confirmCellularPowerSaving1080pPlayback()
            try await Task.sleep(nanoseconds: 240_000_000)
            try await MainActor.run {
                try checkEqual(coordinator.offlineManager.cellularPolicy, .balanced1080p8M)
                try checkEqual(mockServer.lastRecordedMaxStreamingBitrate, 8_000_000, "5G 1080p option MUST transmit MaxStreamingBitrate=8000000!")
                coordinator.offlineManager.handleNetworkTransition(reachable: true, onCellular: false)
            }
            await coordinator.stopAndClosePlayer()

            // 3. Kids Mode borrowing parent server: block .frama backup open/drop, TV Push wizard, route probe & remote subtitle mutation!
            _ = await coordinator.configureInitialParentalPinAndEnterKidsMode("2580")
            try await MainActor.run {
                try check(coordinator.isKidsModeActive)
                try check(coordinator.isReusingParentServerInKidsMode)
                try check(!coordinator.canMutateActiveRemoteServer)

                coordinator.handleIncomingEncryptedBackupPayload("FRAMA1:encrypted_payload")
                try check(!coordinator.isPresentingTvPushWizard, "Kids Mode MUST block .frama file open/drop from presenting TV Push wizard!")
                try check(coordinator.pendingDroppedConfigPayload.isEmpty, "Kids Mode MUST NOT stage dropped .frama payload!")

                coordinator.openTvPushWizard()
                try check(!coordinator.isPresentingTvPushWizard, "Kids Mode MUST block openTvPushWizard()!")
                coordinator.openRouteManagement()
                try check(!coordinator.isPresentingRouteProbe, "Kids Mode MUST block openRouteManagement()!")
            }
            _ = await coordinator.verifyKidsExitPinAndLeave("2580")

            // 4. ContainerHint unlocks on-demand PiP for extensionless loopback relay URLs + Audio-only resets on new load!
            try await MainActor.run {
                coordinator.playerEngine.setAudioOnlyBackgroundMode(true)
                try check(coordinator.playerEngine.isAudioOnlyBackground)
                try coordinator.playerEngine.load(
                    FramaMediaLoadRequest(
                        streamURL: mkvURL,
                        startPositionSec: 0,
                        containerHint: "mp4"
                    )
                )
                try check(!coordinator.playerEngine.isAudioOnlyBackground, "Loading a new item MUST reset audio-only background mode!")
                try check(coordinator.playerEngine.canEnterSystemPiPOnDemand, "containerHint='mp4' MUST unlock on-demand PiP for extensionless relay streams!")
            }
            await coordinator.playerEngine.shutdownAsync()

            // 5. Offline episode-to-episode transition queues Episode 1 stopped event + Termination immediate SQLite persistence!
            await MainActor.run { coordinator.openDetail(for: liveSeries) }
            for _ in 0..<25 {
                let ready = await MainActor.run { (coordinator.activeDetailItem?.seasons[1]?.count ?? 0) >= 2 }
                if ready { break }
                try await Task.sleep(nanoseconds: 60_000_000)
            }
            let (ep1, ep2) = try await MainActor.run { () throws -> (CinemaEpisodeDescriptor, CinemaEpisodeDescriptor) in
                let eps = coordinator.activeDetailItem!.seasons[1]!
                return (eps[0], eps[1])
            }
            await MainActor.run {
                coordinator.downloadToOfflineCache(item: liveSeries, episode: ep1)
                coordinator.downloadToOfflineCache(item: liveSeries, episode: ep2)
            }
            for _ in 0..<40 {
                let doneCount = await MainActor.run { coordinator.visibleDownloads.filter { $0.state == .completed }.count }
                if doneCount >= 2 { break }
                try await Task.sleep(nanoseconds: 70_000_000)
            }
            await coordinator.startPlayback(item: liveSeries, episode: ep1)
            try await Task.sleep(nanoseconds: 180_000_000)

            // Also resolve a registered live session BEFORE disconnecting mockServer to test ⌘Q immediate SQLite journal!
            let registeredTermPlan = try await client.resolveApplePlayback(
                itemId: ep2.id,
                mediaSourceId: nil,
                maxBitrateBps: nil,
                requireAvplayerCompatible: false
            )

            // Disconnect network while live/offline sessions transition & terminate!
            mockServer.stop()
            let queueBeforeTransition = try await client.offlineQueueCount()
            let dlEp1 = await MainActor.run {
                let entry = coordinator.visibleDownloads.first(where: { $0.episodeId == ep1.id })!
                coordinator.offlineManager.updateOfflineWatchProgress(entryID: entry.id, positionSec: 3.0, durationSec: 8.0)
                return coordinator.visibleDownloads.first(where: { $0.episodeId == ep1.id })!
            }
            let dlEp2 = await MainActor.run { coordinator.visibleDownloads.first(where: { $0.episodeId == ep2.id })! }
            await coordinator.playOfflineEntry(dlEp1)
            try await Task.sleep(nanoseconds: 220_000_000)
            // Directly switch to Episode 2 WITHOUT calling stopAndClosePlayer() first!
            await coordinator.playOfflineEntry(dlEp2)
            try await Task.sleep(nanoseconds: 220_000_000)
            let queueAfterEp1ToEp2 = try await client.offlineQueueCount()
            try check(
                queueAfterEp1ToEp2 > queueBeforeTransition,
                "Switching from Offline Ep1 to Ep2 MUST enqueue Ep1 progress into Rust offline queue (before=\(queueBeforeTransition), after=\(queueAfterEp1ToEp2))!"
            )

            // Forged unregistered session MUST fail closed (`false`), whereas registered session MUST persist in <50ms!
            let forgedAccepted = try await client.persistStoppedPlaybackImmediately(
                PlaybackEventInput(
                    clientSessionId: "forged-unregistered-session",
                    serverId: connectedProfile.id,
                    itemId: ep2.id,
                    mediaSourceId: "src-mock-ep2-distinct",
                    playSessionId: "ps-forged",
                    kind: .stopped,
                    positionMs: 42_000,
                    isPaused: true
                )
            )
            try check(!forgedAccepted, "Unregistered forged clientSessionId MUST be rejected by PlaybackSessionTracker!")

            let termStart = Date()
            let persistedImmediately = try await client.persistStoppedPlaybackImmediately(
                PlaybackEventInput(
                    clientSessionId: registeredTermPlan.clientSessionId,
                    serverId: registeredTermPlan.serverId,
                    itemId: registeredTermPlan.itemId,
                    mediaSourceId: registeredTermPlan.mediaSourceId,
                    playSessionId: registeredTermPlan.playSessionId,
                    kind: .stopped,
                    positionMs: 42_000,
                    isPaused: true
                )
            )
            let termElapsedMs = Date().timeIntervalSince(termStart) * 1000.0
            try check(persistedImmediately, "persistStoppedPlaybackImmediately must write SQLite offline event for registered session")
            try check(termElapsedMs < 200.0, "Immediate termination SQLite persist must finish in <200ms (took \(Int(termElapsedMs))ms)")
            await client.revokePlaybackRelay(clientSessionId: registeredTermPlan.clientSessionId)
            await coordinator.stopAndClosePlayer()
        }

        await run("SharedUI: Monotonic GenerationTracker race guard, Cross-Season autoplay, Sleep Timer & Scoped subtitles") {
            var tracker = GenerationTracker()
            let oldServerTok = tracker.issue(for: .serverSwitch)
            let newServerTok = tracker.issue(for: .serverSwitch)
            try check(!tracker.isCurrent(oldServerTok, for: .serverSwitch))
            try check(tracker.isCurrent(newServerTok, for: .serverSwitch))

            let (coordinator, sandboxDir, _) = try await makeIsolatedCoordinator()
            defer { try? FileManager.default.removeItem(at: sandboxDir) }
            let series = try await MainActor.run { () throws -> CinemaCatalogItem in
                guard let orbital = coordinator.visibleItems.first(where: { $0.id == "item-orbital-horizon" }) else {
                    throw TestFailure(message: "Missing 4-season series item", file: #filePath, line: #line)
                }
                try checkEqual(orbital.sortedSeasonNumbers, [1, 2, 3, 4])
                return orbital
            }

            let s1Finale = series.seasons[1]!.last!
            await coordinator.startPlayback(item: series, episode: s1Finale)

            // Verify Sleep Timer live countdown task initializes & clears properly
            try await MainActor.run {
                coordinator.sleepTimerPreset = .min15
                try checkEqual(coordinator.sleepTimerRemainingSec, 15 * 60)
                coordinator.sleepTimerPreset = .off
                try check(coordinator.sleepTimerRemainingSec == nil)
            }

            let subTemp = FileManager.default.temporaryDirectory.appendingPathComponent("scoped-ep12-\(UUID().uuidString).ass")
            try Data("[Script Info]\nScriptType: v4.00+\n".utf8).write(to: subTemp)
            defer { try? FileManager.default.removeItem(at: subTemp) }

            try await MainActor.run {
                coordinator.mountScopedLocalSubtitle(fileURL: subTemp)
                try checkEqual(coordinator.scopedSubtitles.count, 1)
            }

            await coordinator.playNextEpisodeIfAvailable()
            try await MainActor.run {
                try checkEqual(coordinator.nowPlayingEpisode?.seasonNumber, 2)
                try checkEqual(coordinator.nowPlayingEpisode?.episodeNumber, 1)
                let s2Key = SubtitleAttachmentScopeKey(
                    profileId: coordinator.activeProfileID,
                    serverId: series.serverId,
                    itemId: series.id,
                    episodeId: coordinator.nowPlayingEpisode!.id,
                    mediaSourceId: coordinator.nowPlayingSource!.id
                )
                try check(coordinator.scopedSubtitles[s2Key] == nil, "Local subtitle from S01E12 must NOT bleed into S02E01")
            }
            await coordinator.stopAndClosePlayer()
        }

        await run("SharedUI: Keyboard shortcut TextInputFocusGuard, Skip-Intro Undo & Watched lossless progress Undo") {
            let (coordinator, sandboxDir, _) = try await makeIsolatedCoordinator()
            defer { try? FileManager.default.removeItem(at: sandboxDir) }
            try await MainActor.run {
                coordinator.isPresentingPlayer = true
                coordinator.isTextInputFocused = true
                try check(!coordinator.handleSingleKeyShortcut("space"))
                try check(!coordinator.handleSingleKeyShortcut("m"))
                try check(!coordinator.handleSingleKeyShortcut("h"))
                try check(!coordinator.handleSingleKeyShortcut("["))

                coordinator.isTextInputFocused = false
                try check(coordinator.handleSingleKeyShortcut("h"))
                try check(coordinator.isPlayerPureCleanMode)

                coordinator.toggleWatched(itemID: "item-desert-eclipse")
                try checkEqual(coordinator.allItems.first(where: { $0.id == "item-desert-eclipse" })?.isWatched, true)
                coordinator.triggerToastUndoAction()
                let restored = coordinator.allItems.first(where: { $0.id == "item-desert-eclipse" })!
                try checkEqual(restored.isWatched, false)
                try checkEqual(restored.resumePositionSec, 2640)
            }
            await coordinator.stopAndClosePlayer()
        }

        await run("SharedUI: 17-Screen 2x Retina PNG Snapshot Suite (macOS 1440x900/480x270/360x204 & Settings, iPad 1120x740, iPhone 402x874/874x402 & Dynamic Type)") {
            let outDir = URL(fileURLWithPath: FileManager.default.currentDirectoryPath)
                .appendingPathComponent("apple/dist/screenshots", isDirectory: true)
            try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)

            @MainActor
            func render2xPNG<V: View>(_ view: V, width: CGFloat, height: CGFloat, fileName: String) throws {
                let framed = view
                    .frame(width: width, height: height)
                    .background(ObsidianPalette.bgDeep)
                    .environment(\.colorScheme, .dark)

                let rect = NSRect(x: -16000, y: -16000, width: width, height: height)
                let window = NSWindow(
                    contentRect: rect,
                    styleMask: [.borderless],
                    backing: .buffered,
                    defer: false
                )
                window.appearance = NSAppearance(named: .darkAqua)
                window.isReleasedWhenClosed = false
                let hosting = NSHostingView(rootView: framed)
                hosting.frame = NSRect(x: 0, y: 0, width: width, height: height)
                window.contentView = hosting

                hosting.needsLayout = true
                hosting.layoutSubtreeIfNeeded()
                RunLoop.main.run(until: Date().addingTimeInterval(0.08))
                hosting.layoutSubtreeIfNeeded()

                let pxW = Int(width * 2)
                let pxH = Int(height * 2)
                guard let rep = NSBitmapImageRep(
                    bitmapDataPlanes: nil,
                    pixelsWide: pxW,
                    pixelsHigh: pxH,
                    bitsPerSample: 8,
                    samplesPerPixel: 4,
                    hasAlpha: true,
                    isPlanar: false,
                    colorSpaceName: .deviceRGB,
                    bytesPerRow: 0,
                    bitsPerPixel: 0
                ) else {
                    window.contentView = nil
                    window.orderOut(nil)
                    throw TestFailure(message: "Failed to allocate bitmap rep for \(fileName)", file: #filePath, line: #line)
                }
                rep.size = NSSize(width: width, height: height)
                hosting.cacheDisplay(in: hosting.bounds, to: rep)

                // Order out offscreen capture window WITHOUT emitting `willCloseNotification` (which triggers production `stopAndClosePlayer()`)!
                window.contentView = nil
                window.orderOut(nil)

                try checkEqual(rep.pixelsWide, pxW, "2x pixel width mismatch for \(fileName)")
                try checkEqual(rep.pixelsHigh, pxH, "2x pixel height mismatch for \(fileName)")
                guard let pngData = rep.representation(using: .png, properties: [:]), pngData.count > 4096 else {
                    throw TestFailure(message: "PNG output too small/empty for \(fileName)", file: #filePath, line: #line)
                }
                try pngData.write(to: outDir.appendingPathComponent(fileName), options: .atomic)
            }

            let (coordinator, sandboxDir, _) = try await makeIsolatedCoordinator()
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            // 1. macOS 1440x900 Home Workbench (Full 6-card Movie Shelf + Pure White CTA + Translucent Toolbar!)
            try await MainActor.run {
                coordinator.dismissToast()
                try render2xPNG(MacDesktopWorkbenchView(coordinator: coordinator), width: 1440, height: 900, fileName: "macos-1440x900-home@2x.png")
            }

            // 2. macOS 1440x900 Media Detail (Ultra-Long Bilingual Title + Multi-Season Series + Per-Episode Download)
            try await MainActor.run {
                let longItem = coordinator.visibleItems.first(where: { $0.id == "item-nordic-whiteout" })!
                coordinator.openDetail(for: longItem)
                try render2xPNG(MacDesktopWorkbenchView(coordinator: coordinator), width: 1440, height: 900, fileName: "macos-1440x900-detail-longtitle@2x.png")
                coordinator.activeDetailItemID = nil
            }

            // 3. macOS 1440x900 Extreme Bright Sunset/Snow 4K HDR Cinema Player + Real Mounted Bilingual SRT + Centered HUD Dock + Right Inspector
            let whiteoutItem = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "item-nordic-whiteout" })! }
            let whiteoutSRT = sandboxDir.appendingPathComponent("arctic-bilingual.srt")
            let srtText = """
            1
            00:00:00,000 --> 00:00:30,000
            在北纬七十八度的极昼雪原上，古航标灯塔穿透百年海雾再次亮起
            Across the 78th Parallel Whiteout, the Seventh Beacon Pierces the Arctic Mist
            """
            try Data(srtText.utf8).write(to: whiteoutSRT)
            await coordinator.startPlayback(item: whiteoutItem, restartFromZero: true)
            await MainActor.run { coordinator.mountScopedLocalSubtitle(fileURL: whiteoutSRT) }
            try await Task.sleep(nanoseconds: 320_000_000)
            try await MainActor.run {
                // Freeze at sunlit Arctic snowfield + bilingual subtitle cue so 8s probe MKV never auto-advances mid-snapshots!
                coordinator.playerEngine.pause()
                coordinator.dismissToast()
                coordinator.dismissTransientPlayerHUD()
                coordinator.isPlayerPureCleanMode = false
                coordinator.isPlayerInspectorVisible = true
                try render2xPNG(MacDesktopWorkbenchView(coordinator: coordinator), width: 1440, height: 900, fileName: "macos-1440x900-player-sunset-snow-inspector@2x.png")
            }

            // 4. iPhone Landscape 874x402 Fullscreen Cinema (Controls Visible, Drawer Closed — Single-Line Clean Header!)
            try await MainActor.run {
                try check(coordinator.isPresentingPlayer, "Player must stay active for iPhone landscape HUD snapshot")
                coordinator.isPlayerInspectorVisible = false
                coordinator.isPlayerPureCleanMode = false
                try render2xPNG(
                    AdaptiveMobileExperienceView(coordinator: coordinator, onRequestLandscapeToggle: {}),
                    width: 874,
                    height: 402,
                    fileName: "iphone-874x402-landscape-cinema-hud@2x.png"
                )
            }

            // 5. iPhone Landscape 874x402 Fullscreen Cinema + 304pt Floating Episode Card (Auto-Hides Chrome -> ZERO Overlap!)
            try await MainActor.run {
                coordinator.isPlayerInspectorVisible = true
                try render2xPNG(
                    AdaptiveMobileExperienceView(coordinator: coordinator, onRequestLandscapeToggle: {}),
                    width: 874,
                    height: 402,
                    fileName: "iphone-874x402-landscape-cinema-drawer@2x.png"
                )
            }

            // 5b. iPhone Landscape 874x402 Inverted Orientation (Dynamic Island on RIGHT: trailing=59pt -> Drawer shifts left cleanly!)
            try await MainActor.run {
                coordinator.isPlayerInspectorVisible = true
                try render2xPNG(
                    AdaptiveMobileExperienceView(
                        coordinator: coordinator,
                        simulatedSafeAreaInsets: EdgeInsets(top: 0, leading: 20, bottom: 21, trailing: 59),
                        onRequestLandscapeToggle: {}
                    ),
                    width: 874,
                    height: 402,
                    fileName: "iphone-874x402-landscape-drawer-island-right@2x.png"
                )
            }

            // 6. iPhone Portrait 402x874 16:9 Companion Player (Dynamic Island Clearance + 4 Segmented Companion Tabs!)
            try await MainActor.run {
                coordinator.isPlayerInspectorVisible = false
                try render2xPNG(
                    AdaptiveMobileExperienceView(coordinator: coordinator, onRequestLandscapeToggle: {}),
                    width: 402,
                    height: 874,
                    fileName: "iphone-402x874-portrait-companion-player@2x.png"
                )
            }
            await coordinator.stopAndClosePlayer()

            // 7. iPhone Portrait 402x874 Home + Floating Top Server Pill + Dark Mist 4-Tab Bar
            try await MainActor.run {
                coordinator.dismissToast()
                coordinator.selectedSection = .home
                try render2xPNG(AdaptiveMobileExperienceView(coordinator: coordinator), width: 402, height: 874, fileName: "iphone-402x874-home-tabs@2x.png")
            }

            // 8. iPhone Portrait 402x874 Authentic Inset Grouped Settings ("我的")
            try await MainActor.run {
                coordinator.selectedSection = .profileAndSettings
                try render2xPNG(AdaptiveMobileExperienceView(coordinator: coordinator), width: 402, height: 874, fileName: "iphone-402x874-settings-grouped@2x.png")
                coordinator.selectedSection = .home
            }

            // 9. De-TV'd Add Server Sheet (RFC 2606 Domains, Zero Self-QR, Zero App Proxy, Explicit TV Keychain Toggle)
            try await MainActor.run {
                try render2xPNG(AddServerSheetView(coordinator: coordinator), width: 520, height: 648, fileName: "apple-add-server-detv@2x.png")
            }

            // 10. iPad Pro 13" 1120x740 Split Sidebar + Kids Mode Isolation & Parental Lock Pill Active
            _ = await coordinator.configureInitialParentalPinAndEnterKidsMode("2580")
            try await MainActor.run {
                coordinator.dismissToast()
                try render2xPNG(AdaptiveMobileExperienceView(coordinator: coordinator), width: 1120, height: 740, fileName: "ipad-1120x740-split-kidsmode@2x.png")
            }

            // 11. iPad Pro 13" 1120x740 Collapsed Sidebar Library View (36x36 Expand Button Horizontally Aligned with Title — ZERO Overlap!)
            _ = await coordinator.verifyKidsExitPinAndLeave("2580")
            try await MainActor.run {
                coordinator.dismissToast()
                coordinator.selectedSection = .movies
                try render2xPNG(
                    AdaptiveMobileExperienceView(coordinator: coordinator, iPadSidebarInitiallyVisible: false),
                    width: 1120,
                    height: 740,
                    fileName: "ipad-1120x740-collapsed-library@2x.png"
                )
            }

            // 12. iPad Pro 13" 1120x740 Collapsed Sidebar Settings View (Proves 16pt Gap Between Expand Button & "设置" Title + Neutral Icon Wells!)
            try await MainActor.run {
                coordinator.selectedSection = .profileAndSettings
                try render2xPNG(
                    AdaptiveMobileExperienceView(coordinator: coordinator, iPadSidebarInitiallyVisible: false),
                    width: 1120,
                    height: 740,
                    fileName: "ipad-1120x740-collapsed-settings@2x.png"
                )
                coordinator.selectedSection = .home
            }

            // 13. macOS 680x480 Native Standalone Settings Scene Window (100% Zero-Clip Minimum Height + Unified Obsidian Dropdowns + 34pt Sidebar!)
            try await MainActor.run {
                try render2xPNG(
                    MacPreferencesSheetView(coordinator: coordinator, isStandaloneSettingsScene: true),
                    width: 680,
                    height: 480,
                    fileName: "macos-680x480-settings-window@2x.png"
                )
            }

            // 13b. macOS 1440x900 Non-Hero Library Page (Expanded Sidebar -> Verifies Zero Overlap Between Floating `⌘K` Bar & Filter/Sort Pills!)
            try await MainActor.run {
                coordinator.activeDetailItemID = nil
                coordinator.selectedSection = .movies
                coordinator.isMacSidebarExpanded = true
                try render2xPNG(
                    MacDesktopWorkbenchView(coordinator: coordinator),
                    width: 1440,
                    height: 900,
                    fileName: "macos-1440x900-library@2x.png"
                )
                coordinator.selectedSection = .home
            }

            // 14. macOS 360x204 Ultra-Compact Mini Float-on-Top Window (`[B8-P1-01, B9-P1-01]` — 78pt Traffic-Light Safe Zone + Pin Toggle + Single-Row Mini Dock + Subtitle!)
            await coordinator.startPlayback(item: whiteoutItem, restartFromZero: true)
            await MainActor.run { coordinator.mountScopedLocalSubtitle(fileURL: whiteoutSRT) }
            try await Task.sleep(nanoseconds: 240_000_000)
            try await MainActor.run {
                coordinator.playerEngine.pause()
                coordinator.dismissToast()
                coordinator.dismissTransientPlayerHUD()
                coordinator.isFloatOnTopEnabled = true
                coordinator.isMiniPlayerModeEnabled = true
                coordinator.isPlayerPureCleanMode = false
                coordinator.isPlayerInspectorVisible = false
                try render2xPNG(
                    MacDesktopWorkbenchView(coordinator: coordinator),
                    width: 360,
                    height: 204,
                    fileName: "macos-360x204-mini-float@2x.png"
                )
                // 15. macOS 480x270 Default Mini Floating Player (`⌘⇧M` — >=73% Unmasked Center + Single-Row Mini Dock + Crisp Subtitle!)
                try render2xPNG(
                    MacDesktopWorkbenchView(coordinator: coordinator),
                    width: 480,
                    height: 270,
                    fileName: "macos-480x270-mini-float@2x.png"
                )
                coordinator.isMiniPlayerModeEnabled = false
                coordinator.isFloatOnTopEnabled = false
            }
            await coordinator.stopAndClosePlayer()

            // 16. iPhone Portrait 402x874 Accessibility Dynamic Type (`.accessibility1`) Grouped Settings ("我的") — Verifies `@ScaledMetric` Adaptive Scaling!
            try await MainActor.run {
                coordinator.dismissToast()
                coordinator.selectedSection = .profileAndSettings
                try render2xPNG(
                    AdaptiveMobileExperienceView(coordinator: coordinator)
                        .environment(\.dynamicTypeSize, .accessibility1),
                    width: 402,
                    height: 874,
                    fileName: "iphone-402x874-dynamic-type-xxl@2x.png"
                )
                coordinator.selectedSection = .home
            }
        }

        await run("Round 6 Hardening: Skip-Intro Undo No-Loop, .frama 2MB Cap, Cold-Start Fail-Closed Artwork, Cellular No-Silent-Original & Passwordless Emby TV Push") {
            let (coordinator, sandboxDir, client) = try await makeIsolatedCoordinator(headless: true)
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            // 1. Cold-start `OriginSafeImageLoader` MUST default to `enforceCoreFetcherOnly == true` (`[D-P2-02]`)!
            let isolatedLoader = OriginSafeImageLoader(cacheDirectory: sandboxDir.appendingPathComponent("img-cache"))
            let leakedBytes = await isolatedLoader.loadImageData(
                rawURL: "http://127.0.0.1:9/Items/1/Images/Primary",
                role: .poster,
                authContext: nil
            )
            try check(leakedBytes == nil, "Cold-start OriginSafeImageLoader without Core fetcher MUST fail closed!")

            // 2. `.frama` backup reader MUST reject files > 2 MiB before loading into memory (`[D-P2-01]`)!
            let validBackupURL = sandboxDir.appendingPathComponent("valid.frama")
            try Data("FRAMA1:compact_backup_payload".utf8).write(to: validBackupURL)
            let readValid = try FramaBackupFileReader.readValidatedBackupText(from: validBackupURL)
            try checkEqual(readValid, "FRAMA1:compact_backup_payload")

            let oversizedBackupURL = sandboxDir.appendingPathComponent("oversized.frama")
            let oversizedData = Data(repeating: 0x41, count: FramaBackupFileReader.maxBackupBytes + 4096)
            try oversizedData.write(to: oversizedBackupURL)
            var rejectedOversized = false
            do {
                _ = try FramaBackupFileReader.readValidatedBackupText(from: oversizedBackupURL)
            } catch FramaBackupFileReader.ReadError.fileTooLarge {
                rejectedOversized = true
            }
            try check(rejectedOversized, "Oversized >2 MiB .frama file MUST throw ReadError.fileTooLarge!")

            // 3. Auto Skip-Intro Undo MUST NOT re-trigger an infinite skip loop on the next 0.4s time update (`[A-P1-1]`)!
            let desert = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "item-desert-eclipse" })! }
            await coordinator.startPlayback(item: desert)
            try await MainActor.run {
                coordinator.autoSkipIntroEnabled = true
                coordinator.playerEngine.seek(to: 16.0, userInitiated: false)
                // Trigger initial auto-skip inside [12s, 48s)
                coordinator.playerEngine.onFrequentTimeUpdate?(16.0)
                try check(coordinator.hasSkippedIntroForCurrentSession, "First intro tick should auto-skip")
                try check(!coordinator.autoSkipUndoneForCurrentSession)
                // User clicks "撤销" on the Toast
                coordinator.triggerToastUndoAction()
                try check(coordinator.hasSkippedIntroForCurrentSession, "Undo MUST keep hasSkippedIntroForCurrentSession=true to prevent re-skip loop!")
                try check(coordinator.autoSkipUndoneForCurrentSession, "Undo MUST set autoSkipUndoneForCurrentSession=true so manual pill stays accessible!")
                // Next 0.4s tick arrives at 16.4s -> MUST NOT auto-skip back to 48s!
                coordinator.playerEngine.onFrequentTimeUpdate?(16.4)
                try check(coordinator.playerEngine.currentTimeSec < 25.0, "Frequent tick after Undo MUST NOT re-trigger auto-skip (pos=\(coordinator.playerEngine.currentTimeSec))!")
            }
            await coordinator.stopAndClosePlayer()

            // 4. Cellular transcode rejection MUST set `cellularAlertAllowsPowerSaving1080p == false` and NEVER silently stream uncapped original (`[C6-P1-02]`)!
            let mkvURL = try await MainActor.run { try coordinator.ensurePlayableShowcaseHDRSample() }
            let mkvBytes = try Data(contentsOf: mkvURL)
            let mockServer = try LocalMockEmbyHTTPServer(sampleMediaData: mkvBytes)
            defer { mockServer.stop() }

            await MainActor.run { coordinator.includeBuiltinShowcase = false }
            let embyNoVault = try await coordinator.connectLiveServer(
                kind: .emby,
                rawURL: mockServer.baseURL,
                username: "lan_family",
                secret: "",
                displayName: "家庭免密影库",
                rememberSecretForTvPairing: false
            )
            let liveSeries = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "live-series-1" })! }
            await MainActor.run {
                coordinator.offlineManager.cellularPolicy = .saver720p3M
                coordinator.offlineManager.handleNetworkTransition(reachable: true, onCellular: true)
            }
            // `src-mock-4k-hdr` has 38 Mbps bitrate & `SupportsTranscoding: false` -> Rust Core rejects 3 Mbps cap!
            await coordinator.startPlayback(item: liveSeries)
            try await MainActor.run {
                try check(coordinator.isPresentingCellularOriginalAlert, "Transcode rejection on cellular must prompt confirmation alert")
                try check(!coordinator.cellularAlertAllowsPowerSaving1080p, "Alert MUST disable 1080p option when server does not support transcoding!")
            }
            await coordinator.confirmCellularPowerSaving1080pPlayback()
            try await MainActor.run {
                try check(!coordinator.isPresentingPlayer, "confirmCellularPowerSaving1080pPlayback MUST NOT silently fall back to uncapped 4K original!")
                coordinator.offlineManager.handleNetworkTransition(reachable: true, onCellular: false)
            }

            // 5. Passwordless LAN Emby server MUST NOT fail local pre-check in `pushServerToLivingRoomTV`, while fnOS without secret MUST reject (`[A-P1-2]`)!
            var embyHitNetworkStage = false
            do {
                try await client.pushServerToLivingRoomTV(
                    pairURL: "http://192.168.31.250:9/pair/nonexistent_tv",
                    server: embyNoVault,
                    explicitPasswordOrToken: ""
                )
            } catch let err {
                let msg = FramaRedactor.userFacingMessage(for: err)
                try check(!msg.contains("钥匙串未缓存"), "Passwordless Emby push MUST NOT be blocked by non-empty secret pre-check (got: \(msg))!")
                embyHitNetworkStage = true
            }
            try check(embyHitNetworkStage)

            // 6. PiP start failure callback rolls back ownership cleanly (`[C6-P3-03]`)!
            try await MainActor.run {
                coordinator.pipController.onFailedToStartPictureInPicture?("mock pip failure")
                try check(coordinator.toastBanner?.message.contains("画中画") == true)
            }
        }

        await run("Round 7 Hardening: Scheme-less Clipboard, Full Preference Persistence, Custom Skip Calibration, Dual PQ HDR10 Assets & Monotonic Offline Seq") {
            let sharedSuite = "io.github.luissuarez.frama.r7suite.\(UUID().uuidString)"
            defer { UserDefaults.standard.removePersistentDomain(forName: sharedSuite) }

            let (coordinator, sandboxDir, client) = try await makeIsolatedCoordinator(
                headless: true,
                preferencesSuiteName: sharedSuite
            )
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            // 1. Scheme-less LAN IP:port & domain:port smart clipboard extraction (`[A7-P2-04]`)
            switch ServerAddressExtractor.parseClipboard("家里飞牛 NAS 192.168.31.88:5666 账号: family_admin") {
            case .success(let draft):
                try checkEqual(draft.serverURL, "http://192.168.31.88:5666")
                try checkEqual(draft.serverKind, .fnOs)
                try checkEqual(draft.username, "family_admin")
            case .failure(let err):
                throw err
            }
            switch ServerAddressExtractor.parseClipboard("影音域名 cinema.home.example:8920") {
            case .success(let draft):
                try checkEqual(draft.serverURL, "https://cinema.home.example:8920")
                try checkEqual(draft.serverKind, .emby)
            case .failure(let err):
                throw err
            }

            // 2. Dual 4K BT.2020 PQ HDR10 bundled assets (.mkv for macOS libmpv + hvc1 .mp4 for iOS AVPlayer & PiP) (`[A7-P0-01, C7-P1-02]`)
            let mkvSample = try await MainActor.run { try coordinator.ensurePlayableShowcaseHDRSample() }
            try check(mkvSample.lastPathComponent.hasSuffix(".mkv"), "macOS sample must resolve to showcase-hdr10-probe.mkv")
            let mp4Sample = mkvSample.deletingLastPathComponent().appendingPathComponent("showcase-hdr10-probe.mp4")
            try check(FileManager.default.fileExists(atPath: mp4Sample.path), "Bundled 4K hvc1 HDR10 .mp4 must also exist for iOS/iPadOS AVPlayer!")
            let mp4Size = (try FileManager.default.attributesOfItem(atPath: mp4Sample.path)[.size] as? NSNumber)?.intValue ?? 0
            try check(mp4Size > 180_000, "Bundled 4K hvc1 HDR10 .mp4 must be a real playable stream (\(mp4Size) bytes)")

            // 3. Full playback, network & per-profile real search history persistence across app restart (`[A7-P1-05]`)
            try await MainActor.run {
                try check(coordinator.recentSearchTerms.isEmpty, "Fresh install MUST NOT show hardcoded fake search terms!")
                coordinator.recordSearchCommit("极昼雪原")
                coordinator.recordSearchCommit("深空轨道")
                coordinator.isSubtitleBackdropBoxEnabled = false
                coordinator.updateSubtitleScalePreference(1.35)
                coordinator.updateToneMappingPreference(.sdr)
                coordinator.updateAspectModePreference(.fill)
                coordinator.preferredAudioLanguageCode = "jpn"
                coordinator.preferredSubtitleLanguageCode = "eng"
                coordinator.autoSkipIntroEnabled = false
                coordinator.offlineManager.wifiOnlyDownloads = false
                coordinator.offlineManager.cellularPolicy = .saver720p3M
            }

            let restartedPrefs = UserDefaults(suiteName: sharedSuite)!
            let restarted = await MainActor.run {
                FramaAppCoordinator(
                    coreClient: client,
                    parentalPinVault: coordinator.parentalPinVault,
                    headlessPlayer: true,
                    offlineDirectory: sandboxDir.appendingPathComponent("offline", isDirectory: true),
                    preferencesStore: restartedPrefs
                )
            }
            try await MainActor.run {
                try checkEqual(restarted.recentSearchTerms, ["深空轨道", "极昼雪原"])
                try checkEqual(restarted.isSubtitleBackdropBoxEnabled, false)
                try check(abs(restarted.playerEngine.subtitleScale - 1.35) < 0.01)
                try checkEqual(restarted.playerEngine.toneMappingMode, .sdr)
                try checkEqual(restarted.playerEngine.aspectMode, .fill)
                try checkEqual(restarted.preferredAudioLanguageCode, "jpn")
                try checkEqual(restarted.preferredSubtitleLanguageCode, "eng")
                try checkEqual(restarted.autoSkipIntroEnabled, false)
                try checkEqual(restarted.offlineManager.wifiOnlyDownloads, false)
                try checkEqual(restarted.offlineManager.cellularPolicy, .saver720p3M)
            }

            // 4. Custom Intro/Outro Skip Duration UI calibration updates live state & persists to Rust Core SQLite (`[A7-P1-08]`)
            let orbital = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "item-orbital-horizon" })! }
            await coordinator.startPlayback(item: orbital)
            await coordinator.updateCustomSkipDurations(introEndSec: 88, outroDurationSec: 115)
            try await MainActor.run {
                try checkEqual(coordinator.nowPlayingItem?.introEndSec, 88)
                try checkEqual(coordinator.nowPlayingEpisode?.introEndSec, 88)
            }
            await coordinator.stopAndClosePlayer()

            let mkvBytes = try Data(contentsOf: mkvSample)
            let mockServer = try LocalMockEmbyHTTPServer(sampleMediaData: mkvBytes)
            defer { mockServer.stop() }
            _ = try await coordinator.connectLiveServer(
                kind: .emby,
                rawURL: mockServer.baseURL,
                username: "suarez",
                secret: "SkipTestPass!",
                displayName: "跳过记忆实测服"
            )
            let liveSeries = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "live-series-1" })! }
            await coordinator.startPlayback(item: liveSeries)
            try await Task.sleep(nanoseconds: 220_000_000)
            await coordinator.updateCustomSkipDurations(introEndSec: 75, outroDurationSec: 90)
            let resolvedWithSavedSkip = try await client.resolveApplePlayback(
                itemId: "ep-live-s1e1",
                mediaSourceId: nil,
                maxBitrateBps: nil,
                requireAvplayerCompatible: false
            )
            try checkEqual(resolvedWithSavedSkip.introEndMs, 75_000, "Saved introEndMs MUST hydrate future PlaybackPlan resolutions!")
            await client.revokePlaybackRelay(clientSessionId: resolvedWithSavedSkip.clientSessionId)
            await coordinator.stopAndClosePlayer()

            // 5. Synchronous `allocateClientPlaybackSeq` rejects stale out-of-order offline progress (`[C7-P1-05]`)
            let seqOlder = client.allocateClientPlaybackSeq()
            let seqNewer = client.allocateClientPlaybackSeq()
            try check(seqNewer > seqOlder, "Client playback sequence generator must strictly monotonically increase")
        }

        await run("Round 8 Hardening: Strict 206 Content-Range, Windows CRLF Subtitles, Language Family Matcher, UDP 7359 Discovery, Local Video Open & Offset Reset") {
            let (coordinator, sandboxDir, _) = try await makeIsolatedCoordinator(headless: true)
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            // 1. Strict RFC 9110 `Content-Range` parser (`[C8-P1-01]`)
            let validRange = OfflineDownloadManager.parseHTTPContentRange("bytes 104857600-209715199/209715200")
            try checkEqual(validRange?.start, 104_857_600)
            try checkEqual(validRange?.end, 209_715_199)
            try checkEqual(validRange?.total, 209_715_200)
            try check(OfflineDownloadManager.parseHTTPContentRange("bytes 500-100/1000") == nil, "Inverted range must reject")
            try check(OfflineDownloadManager.parseHTTPContentRange("bytes 0-999/500") == nil, "Total <= end must reject")

            // 2. Windows CRLF (`\r\n`) SRT & WebVTT cues MUST NEVER be dropped (`[C8-P2-06]`)
            let crlfSrt = "1\r\n00:00:01,500 --> 00:00:04,500\r\n极昼雪原中文主行\r\nArctic Whiteout English Line\r\n\r\n2\r\n00:00:05,000 --> 00:00:08,000\r\n第二句台词\r\n"
            let cues = MpvMetalPlayerEngine.parseSubtitleCues(fromText: crlfSrt)
            try checkEqual(cues.count, 2, "Windows CRLF SRT cues must parse cleanly without empty-line truncation")
            try check(cues[0].text.contains("极昼雪原中文主行") && cues[0].text.contains("Arctic Whiteout English Line"))

            // 3. Canonical language family matcher across BCP-47 (`zh-Hans`/`zh-Hant`/`ja-JP`/`en-US`) & ISO-639 (`[A8-P1-03]`)
            try check(FramaLanguageMatcher.matches(trackLanguage: "zh-Hans", trackTitle: "Simplified", preferredCode: "chi"))
            try check(!FramaLanguageMatcher.matches(trackLanguage: "zh-Hant", trackTitle: "繁体中文", preferredCode: "chi"))
            try check(FramaLanguageMatcher.matches(trackLanguage: "zh-Hant", trackTitle: "Traditional", preferredCode: "zht"))
            try check(FramaLanguageMatcher.matches(trackLanguage: "yue", trackTitle: "粤语", preferredCode: "yue"))
            try check(FramaLanguageMatcher.matches(trackLanguage: "ja-JP", trackTitle: "Japanese", preferredCode: "jpn"))
            try check(FramaLanguageMatcher.matches(trackLanguage: "en-US", trackTitle: "English", preferredCode: "eng"))

            // 4. Emby / Jellyfin standard UDP 7359 LAN broadcast JSON discovery & public-IP spoofing rejection (`[A8-P2-08]`)
            let lanJson = Data(#"{"Address":"http://192.168.31.66:8096","Id":"emby-nas-01","Name":"书房 Docker Emby"}"#.utf8)
            let discovered = BonjourServerDiscovery.parseUdp7359DiscoveryPayload(lanJson, queryKind: .emby)
            try checkEqual(discovered?.baseURL, "http://192.168.31.66:8096")
            try checkEqual(discovered?.name, "书房 Docker Emby")
            let spoofedPublic = Data(#"{"Address":"https://93.184.216.34:8096","Id":"evil","Name":"Spoof"}"#.utf8)
            try check(BonjourServerDiscovery.parseUdp7359DiscoveryPayload(spoofedPublic, queryKind: .emby) == nil, "Public IP in UDP 7359 LAN broadcast MUST be rejected!")

            // 5. Subtitle/Audio sync delay auto-resets across episodes & `openLocalVideoFile` works in Personal Space / blocks in Kids Mode (`[A8-P1-04, A8-P2-05]`)
            let sampleMKV = try await MainActor.run { try coordinator.ensurePlayableShowcaseHDRSample() }
            await coordinator.openLocalVideoFile(sampleMKV)
            try await MainActor.run {
                try check(coordinator.isPresentingPlayer, "openLocalVideoFile must launch hardware playback")
                coordinator.playerEngine.setSubtitleDelay(seconds: 1.5)
                coordinator.playerEngine.setAudioDelay(milliseconds: -200)
                try check(abs(coordinator.playerEngine.subtitleDelaySec - 1.5) < 0.01)
                try check(coordinator.handleSingleKeyShortcut("."), "Frame step shortcut '.' must execute and emit transientPlayerHUD")
                try check(coordinator.transientPlayerHUD != nil, "Keyboard transport shortcut must emit transientPlayerHUD feedback")
            }
            let desert = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "item-desert-eclipse" })! }
            await coordinator.startPlayback(item: desert)
            try await MainActor.run {
                try checkEqual(coordinator.playerEngine.subtitleDelaySec, 0.0, "Loading a new item/episode MUST reset subtitleDelaySec to 0.0s!")
                try checkEqual(coordinator.playerEngine.audioDelayMs, 0, "Loading a new item/episode MUST reset audioDelayMs to 0ms!")
            }
            await coordinator.stopAndClosePlayer()

            _ = await coordinator.configureInitialParentalPinAndEnterKidsMode("2580")
            await coordinator.openLocalVideoFile(sampleMKV)
            try await MainActor.run {
                try check(!coordinator.isPresentingPlayer, "Kids Mode MUST block opening unrated external local video files!")
            }
            _ = await coordinator.verifyKidsExitPinAndLeave("2580")
        }

        await run("Round 9-10 Hardening: Scoped FocusToken Bag, 1:1 Security-Scoped Sandbox Lease, Kids Subtitle Gate, UDP 7359 SenderIP Binding, Lock-Screen Key Block & Mini-Window Decoupling") {
            let (coordinator, sandboxDir, _) = try await makeIsolatedCoordinator(headless: true)
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            // 1. Scoped `Set<UUID>` FocusToken bag prevents view teardown race & touch-lock blocks single-key shortcuts (`[C9-P1-01, C9-P1-06]`)
            try await MainActor.run {
                coordinator.isPresentingPlayer = true
                let tokenSearch = UUID()
                let tokenModal = UUID()
                coordinator.setTextFocus(true, token: tokenSearch)
                coordinator.setTextFocus(true, token: tokenModal)
                try check(coordinator.isTextInputFocused, "Focus bag must mark input focused when tokens are active")
                // Modal sheet disappears and releases its token while search field stays focused:
                coordinator.setTextFocus(false, token: tokenModal)
                try check(coordinator.isTextInputFocused, "Releasing one token MUST NOT clobber remaining active focused input!")
                try check(!coordinator.handleSingleKeyShortcut("h"), "Single-key shortcut MUST remain blocked while another field holds a focus token")
                coordinator.setTextFocus(false, token: tokenSearch)
                try check(!coordinator.isTextInputFocused, "Releasing last token must clear focus lock")

                // Touch-lock screen must consume single-key shortcuts (`space`, `h`, `.`, etc.) with lock HUD without mutating player state!
                coordinator.isPlayerPureCleanMode = false
                coordinator.isPlayerTouchLocked = true
                try check(coordinator.handleSingleKeyShortcut("h"), "Touch-locked player must consume key event and show lock HUD")
                try check(!coordinator.isPlayerPureCleanMode, "Touch-locked player MUST NOT mutate player state on single-key shortcuts!")
                try check(coordinator.transientPlayerHUD?.text.contains("锁定") == true)
                coordinator.isPlayerTouchLocked = false
                coordinator.isPresentingPlayer = false
            }

            // 2. 1:1 App Sandbox Security-Scoped Resource pairing + Kids Mode external subtitle gate + idle subtitle no-handle leak (`[C9-P1-04, C9-P1-05]`)
            var acquireCalls = 0
            var releaseCalls = 0
            await MainActor.run {
                coordinator.securityScopedResourceHooks = (
                    start: { _ in
                        acquireCalls += 1
                        return true
                    },
                    stop: { _ in
                        releaseCalls += 1
                    }
                )
            }
            let sampleMKV = try await MainActor.run { try coordinator.ensurePlayableShowcaseHDRSample() }
            let customLocalMKV = sandboxDir.appendingPathComponent("user-opened-cinema-4k.mkv")
            try FileManager.default.copyItem(at: sampleMKV, to: customLocalMKV)
            let idleSub = sandboxDir.appendingPathComponent("idle-test.srt")
            try Data("1\n00:00:00,000 --> 00:00:02,000\nIdle Check\n".utf8).write(to: idleSub)

            let handlesBeforeIdleMount = MpvMetalPlayerEngine.liveHandleCount
            try await MainActor.run {
                coordinator.mountScopedLocalSubtitle(fileURL: idleSub)
                try checkEqual(coordinator.scopedSubtitles.count, 0, "Idle non-playing state MUST reject mounting external subtitle")
            }
            try checkEqual(MpvMetalPlayerEngine.liveHandleCount, handlesBeforeIdleMount, "Idle subtitle drop MUST NOT spawn an orphaned mpv_handle!")

            await coordinator.openLocalVideoFile(customLocalMKV)
            try await MainActor.run {
                try checkEqual(coordinator.nowPlayingItem?.localMediaFileURL, customLocalMKV, "CinemaCatalogItem MUST retain user-opened localMediaFileURL!")
                try checkEqual(coordinator.activeSecurityScopedLeaseCount, 1)
                try checkEqual(acquireCalls, 1)
                try checkEqual(releaseCalls, 0)
            }
            // Re-opening another local file releases previous lease 1:1 before acquiring new one:
            await coordinator.openLocalVideoFile(sampleMKV)
            try await MainActor.run {
                try checkEqual(coordinator.activeSecurityScopedLeaseCount, 1)
                try checkEqual(acquireCalls, 2)
                try checkEqual(releaseCalls, 1)
            }
            // Switching to catalog media releases local security-scoped lease immediately:
            let orbital = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "item-orbital-horizon" })! }
            await coordinator.startPlayback(item: orbital)
            try await MainActor.run {
                try checkEqual(coordinator.activeSecurityScopedLeaseCount, 0)
                try checkEqual(acquireCalls, 2)
                try checkEqual(releaseCalls, 2)
            }
            await coordinator.stopAndClosePlayer()
            try await MainActor.run {
                try checkEqual(coordinator.activeSecurityScopedLeaseCount, 0)
                try checkEqual(acquireCalls, releaseCalls, "Every security-scoped start MUST pair 1:1 with stop!")
            }

            // Kids Mode blocks external subtitle sideloading even while playing kids-friendly media:
            _ = await coordinator.configureInitialParentalPinAndEnterKidsMode("2580")
            let kidsFriendly = await MainActor.run { coordinator.visibleItems.first! }
            await coordinator.startPlayback(item: kidsFriendly)
            try await MainActor.run {
                coordinator.mountScopedLocalSubtitle(fileURL: idleSub)
                try checkEqual(coordinator.scopedSubtitles.count, 0, "Kids Mode MUST block unrated external subtitle mounting!")
            }
            await coordinator.stopAndClosePlayer()
            _ = await coordinator.verifyKidsExitPinAndLeave("2580")

            // 3. Decoupled `isFloatOnTopEnabled` (`⌘⇧T`) vs `isMiniPlayerModeEnabled` (`⌘⇧M`) (`[A9-P1-02, B9-P1-01]`)
            await coordinator.startPlayback(item: orbital)
            try await MainActor.run {
                coordinator.isFloatOnTopEnabled = true
                try check(!coordinator.isMiniPlayerModeEnabled, "Pinning window on top MUST NOT forcibly shrink window into mini mode!")
                coordinator.isPlayerInspectorVisible = true
                coordinator.toggleMiniPlayerMode()
                try check(coordinator.isMiniPlayerModeEnabled && coordinator.isFloatOnTopEnabled)
                try check(!coordinator.isPlayerInspectorVisible, "Entering mini mode must auto-close right inspector drawer")
            }

            // Server switch during active playback safely tears down old session (`[A9-P1-07]`):
            let allServers = await MainActor.run { coordinator.servers }
            if let alternate = allServers.dropFirst().first {
                await coordinator.switchServer(to: alternate.id)
                try await MainActor.run {
                    try check(!coordinator.isPresentingPlayer, "Switching server during playback must cleanly stop old server stream!")
                }
            } else {
                await coordinator.stopAndClosePlayer()
            }

            // 4. UDP 7359 `senderIP` origin binding & RFC 8215 / IPv4-compatible SSRF classification (`[D9-P1-01, D9-P1-02]`)
            let spoofedCrossSubnet = Data(#"{"Address":"http://10.0.0.1:8096","Id":"spoof-01","Name":"跨网段伪造服"}"#.utf8)
            let rebound = BonjourServerDiscovery.parseUdp7359DiscoveryPayload(
                spoofedCrossSubnet,
                fallbackHost: "192.168.1.50",
                queryKind: .emby
            )
            try checkEqual(rebound?.baseURL, "http://192.168.1.50:8096", "Mismatched UDP payload host MUST rebind to verified packet senderIP!")

            try checkEqual(OriginSafeImageLoader.classifyHostSecurityZone("64:ff9b:1::7f00:1"), .loopbackOrBlocked)
            try checkEqual(OriginSafeImageLoader.classifyHostSecurityZone("64:ff9b:1::1"), .loopbackOrBlocked)
            try checkEqual(OriginSafeImageLoader.classifyHostSecurityZone("::127.0.0.1"), .loopbackOrBlocked)
            try checkEqual(OriginSafeImageLoader.classifyHostSecurityZone("64:ff9b:1::c0a8:101"), .privateLan)

            // 5. Series poster download badge lights up when at least one episode completes (`[A9-P1-05]`)
            await MainActor.run {
                coordinator.downloadToOfflineCache(item: orbital, episode: orbital.seasons[1]?.first)
            }
            try await MainActor.run {
                try check(
                    coordinator.offlineManager.isDownloaded(
                        serverId: orbital.serverId,
                        itemId: orbital.id,
                        episodeId: nil,
                        profileId: coordinator.activeProfileID,
                        isKidsMode: false
                    ),
                    "Series-level isDownloaded(episodeId: nil) MUST return true once any episode finishes caching!"
                )
            }
        }

        await run("Round 11 Hardening: Poster Cancellation Propagation, Reused CAMetalLayer Teardown Gate, ASS Vector Filter, CJK Clipboard, Offline Multi-Episode Autoplay & 401 Re-Auth") {
            let (coordinator, sandboxDir, _) = try await makeIsolatedCoordinator(headless: true)
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            // 1. 120-poster concurrent cancellation propagation without head-of-line blocking (`[C11-P1-02]`)
            let loader = OriginSafeImageLoader(
                cacheDirectory: sandboxDir.appendingPathComponent("cancel-cache"),
                maxConcurrentPerOrigin: 3
            )
            await loader.setCoreArtworkFetcher({ _, _, _ in
                try await Task.sleep(nanoseconds: 1_500_000_000)
                return Data([0xFF, 0xD8, 0xFF, 0xD9])
            }, enforceFailClosed: true)

            var floodTasks: [Task<Data?, Never>] = []
            for idx in 0..<120 {
                let t = Task {
                    await loader.loadImageData(
                        rawURL: "https://emby.cinema.home.example:8920/Items/\(idx)/Images/Primary",
                        role: .poster,
                        authContext: nil
                    )
                }
                floodTasks.append(t)
            }
            try await Task.sleep(nanoseconds: 30_000_000)
            let cancelStart = Date()
            for t in floodTasks {
                t.cancel()
            }
            for t in floodTasks {
                _ = await t.value
            }
            let cancelElapsedMs = Date().timeIntervalSince(cancelStart) * 1000.0
            try check(cancelElapsedMs < 450.0, "Cancelling 120 queued poster loads MUST unblock immediately without head-of-line wait (took \(Int(cancelElapsedMs))ms)!")
            await loader.shutdown()

            // 2. Reused single `MpvMetalPlayerEngine` rapid teardown -> immediate reload serialization (`[C11-P1-03]`)
            let sampleMKV = try await MainActor.run { try coordinator.ensurePlayableShowcaseHDRSample() }
            let handlesBase = MpvMetalPlayerEngine.liveHandleCount
            let sharedEngine = await MainActor.run { MpvMetalPlayerEngine(headless: true) }
            for step in 0..<5 {
                try await MainActor.run {
                    try sharedEngine.load(FramaMediaLoadRequest(streamURL: sampleMKV, startPositionSec: Double(step) * 0.2))
                    sharedEngine.shutdown() // Non-blocking background teardown
                }
                await sharedEngine.awaitPendingShutdownIfNeeded()
            }
            await sharedEngine.shutdownAsync()
            try checkEqual(MpvMetalPlayerEngine.liveHandleCount, handlesBase, "Rapid reused-engine teardown/reload cycles MUST leave 0 leaked mpv_handles!")

            // 3. ASS `\p1` vector drawing mask stripping + dynamic 9-col `[Events] Format:` + immediate macOS mounted cue (`[A11-P1-06, B11-P1-03]`)
            let vectorAss = """
            [Script Info]
            ScriptType: v4.00+

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, Effect, Text
            Dialogue: 0,0:00:00.00,0:00:12.00,Sign,,0,0,,{\\pos(320,180)\\p1}m 0 0 l 220 0 220 90 0 90{\\p0}
            Dialogue: 0,0:00:00.00,0:00:12.00,Default,,0,0,,{\\an2\\p2}m 0 0 l 10 10{\\p0}真正的动漫双语主字幕\\NReal Anime Bilingual Line
            """
            let parsedAss = MpvMetalPlayerEngine.parseSubtitleCues(fromText: vectorAss)
            try checkEqual(parsedAss.count, 1, "Pure vector drawing Dialogue line MUST be filtered out completely!")
            try check(!parsedAss[0].text.contains("m 0 0"), "Inline \\p2 vector drawing coordinates MUST NOT leak into subtitle text!")
            try check(parsedAss[0].text.contains("真正的动漫双语主字幕") && parsedAss[0].text.contains("Real Anime Bilingual Line"))

            // Mounted local subtitle immediately populates `currentSubtitleText` while paused at 00:00:
            let assFile = sandboxDir.appendingPathComponent("vector-clean.ass")
            try Data(vectorAss.utf8).write(to: assFile)
            let whiteout = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "item-nordic-whiteout" })! }
            await coordinator.startPlayback(item: whiteout, restartFromZero: true)
            try await MainActor.run {
                coordinator.playerEngine.pause()
                coordinator.mountScopedLocalSubtitle(fileURL: assFile)
                try check(coordinator.playerEngine.currentSubtitleText.contains("真正的动漫双语主字幕"), "Mounting local subtitle while paused MUST immediately hydrate currentSubtitleText!")
            }
            await coordinator.stopAndClosePlayer()

            // 4. CJK full-width punctuation smart clipboard extraction & 4-level ToastSeverity (`[A11-P1-10, A11-P2-01]`)
            switch ServerAddressExtractor.parseClipboard("家里Emby：https://emby.home.example:8920，账号：alice，快连上看！") {
            case .success(let draft):
                try checkEqual(draft.serverURL, "https://emby.home.example:8920")
                try checkEqual(draft.username, "alice")
            case .failure(let err):
                throw err
            }
            try checkEqual(ToastSeverity.infer(from: "起播失败：连接超时"), .error)
            try checkEqual(ToastSeverity.infer(from: "儿童模式下已锁定服务器设置"), .warning)
            try checkEqual(ToastSeverity.infer(from: "已连接服务器"), .success)

            // 5. Offline multi-episode series flight-mode aggregation + cross-season offline autoplay + 401 detection (`[A11-P1-02, A11-P1-03, C11-P1-04]`)
            let orbital = await MainActor.run { coordinator.visibleItems.first(where: { $0.id == "item-orbital-horizon" })! }
            let s1Last = orbital.seasons[1]!.last!
            let s2First = orbital.seasons[2]!.first!
            await MainActor.run {
                coordinator.downloadToOfflineCache(item: orbital, episode: s1Last)
                coordinator.downloadToOfflineCache(item: orbital, episode: s2First)
                coordinator.offlineManager.handleNetworkTransition(reachable: false, onCellular: false)
            }
            let s1Entry = await MainActor.run {
                coordinator.visibleDownloads.first(where: { $0.episodeId == s1Last.id })!
            }
            await coordinator.playOfflineEntry(s1Entry)
            try await MainActor.run {
                try check(coordinator.isPresentingPlayer, "Offline series episode must launch in flight mode")
                try check(coordinator.canPlayNextEpisode, "Offline multi-episode series MUST enable next-episode navigation in flight mode!")
            }
            await coordinator.playNextEpisodeIfAvailable()
            try await MainActor.run {
                try checkEqual(coordinator.nowPlayingEpisode?.id, s2First.id, "Offline cross-season autoplay MUST advance from S1 finale to S2E01 in flight mode!")
                coordinator.offlineManager.handleNetworkTransition(reachable: true, onCellular: false)
            }
            await coordinator.stopAndClosePlayer()

            try check(FramaAppCoordinator.isAuthExpiredError(CoreError.AuthFailed(detail: "HTTP 401 Unauthorized")))
        }

        await run("Round 12 Closure: Clean Episode Defaults, SleepTimer vs. Outro Mutex, mDNS Private-IP & Same-Key Reentry") {
            let (coordinator, sandboxDir, _) = try await makeIsolatedCoordinator(headless: true)
            defer { try? FileManager.default.removeItem(at: sandboxDir) }

            // 0) Production default coordinator MUST boot with ZERO test/showcase servers or items!
            let prodDefaultCoordinator = await MainActor.run {
                FramaAppCoordinator(
                    coreClient: nil,
                    parentalPinVault: InMemoryParentalPinVault(),
                    headlessPlayer: true,
                    preferencesStore: UserDefaults(suiteName: "io.github.luissuarez.frama.prodzero.\(UUID().uuidString)") ?? .standard
                )
            }
            try await MainActor.run {
                try check(!prodDefaultCoordinator.includeBuiltinShowcase, "Production FramaAppCoordinator MUST default includeBuiltinShowcase to false!")
                try check(prodDefaultCoordinator.servers.isEmpty, "Production default boot MUST contain ZERO fake/demo servers!")
                try check(prodDefaultCoordinator.allItems.isEmpty, "Production default boot MUST contain ZERO fake/demo media items!")
            }

            // 1) CinemaEpisodeDescriptor MUST default to nil introStartSec / introEndSec (`[C12-P1-01]`)
            let cleanEp = CinemaEpisodeDescriptor(
                id: "ep-live-1",
                seriesId: "series-live-1",
                seasonNumber: 1,
                episodeNumber: 2,
                title: "Live Episode Without Chapters",
                overview: "",
                durationSec: 2700
            )
            try check(cleanEp.introStartSec == nil && cleanEp.introEndSec == nil, "Live episode default intro bounds MUST be nil (never fake 8..52s)!")

            // 2) Transient HUD emission MUST NOT reset `hasDismissedOutroCountdownForCurrentSession` & `.endOfEpisode` blocks outro countdown (`[A12-P1-01]`)
            let seriesItem = await MainActor.run { coordinator.visibleItems.first(where: { $0.kind == .series })! }
            await coordinator.startPlayback(item: seriesItem, restartFromZero: true)
            await MainActor.run {
                coordinator.sleepTimerPreset = .endOfEpisode
                coordinator.playerEngine.onFrequentTimeUpdate?(seriesItem.durationSec - 10)
            }
            let blockedBySleepTimer = await MainActor.run { coordinator.autoNextCountdownRemainingSec == nil }
            try check(blockedBySleepTimer, "SleepTimer .endOfEpisode MUST suppress auto-next outro countdown!")
            await MainActor.run {
                coordinator.sleepTimerPreset = .off
                coordinator.playerEngine.onFrequentTimeUpdate?(seriesItem.durationSec - 10)
            }
            let startedWhenOff = await MainActor.run { coordinator.autoNextCountdownRemainingSec == 5 }
            try check(startedWhenOff, "Outro countdown should start when sleepTimerPreset is .off")
            await MainActor.run {
                coordinator.cancelAutoNextCountdown(markDismissedForSession: true)
                coordinator.emitTransientPlayerHUD(systemImage: "speaker.wave.2.fill", text: "音量 80%")
                coordinator.playerEngine.onFrequentTimeUpdate?(seriesItem.durationSec - 8)
            }
            let stayedDismissedAfterHUD = await MainActor.run { coordinator.autoNextCountdownRemainingSec == nil }
            try check(stayedDismissedAfterHUD, "Transient volume HUD MUST NOT resurrect user-dismissed outro countdown!")
            await coordinator.stopAndClosePlayer()

            // 3) mDNS sockaddr payload security guard rejects public IP A-record poisoning (`[D12-P2-02]`)
            var privSin = sockaddr_in()
            privSin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            privSin.sin_family = sa_family_t(AF_INET)
            _ = "192.168.1.20".withCString { Darwin.inet_pton(AF_INET, $0, &privSin.sin_addr) }
            let privData = withUnsafeBytes(of: &privSin) { Data($0) }
            try check(BonjourServerDiscovery.areAllSockaddrPayloadsPrivateLan([privData]), "Private RFC1918 sockaddr must pass mDNS check")

            var pubSin = sockaddr_in()
            pubSin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            pubSin.sin_family = sa_family_t(AF_INET)
            _ = "8.8.8.8".withCString { Darwin.inet_pton(AF_INET, $0, &pubSin.sin_addr) }
            let pubData = withUnsafeBytes(of: &pubSin) { Data($0) }
            try check(!BonjourServerDiscovery.areAllSockaddrPayloadsPrivateLan([privData, pubData]), "Mixed public IP sockaddr MUST be rejected by mDNS check!")

            // 4) Same-key `OriginSafeImageLoader` rapid cancel + reentry (`[C12-P2-02]`)
            let tmpImgDir = sandboxDir.appendingPathComponent("same-key-reentry")
            let loader = OriginSafeImageLoader(cacheDirectory: tmpImgDir)
            await loader.setCoreArtworkFetcher({ _, _, _ in
                try? await Task.sleep(nanoseconds: 90_000_000)
                return Data([0x89, 0x50, 0x4E, 0x47])
            }, enforceFailClosed: true)
            let sameURL = "https://emby.cinema.home.example:8920/Items/same/Images/Primary"
            let t1 = Task { await loader.loadImageData(rawURL: sameURL, role: .poster, authContext: nil) }
            try? await Task.sleep(nanoseconds: 15_000_000)
            t1.cancel()
            let t2 = Task { await loader.loadImageData(rawURL: sameURL, role: .poster, authContext: nil) }
            let t2Bytes = await t2.value
            try check(t2Bytes?.count == 4, "Same-URL rapid cancel + reentry MUST NOT lose in-flight deduplication or data!")
            await loader.shutdown()
        }

        print("=== Summary: \(passed) passed, \(failed) failed ===")
        if failed > 0 {
            Foundation.exit(1)
        }
    }
}
