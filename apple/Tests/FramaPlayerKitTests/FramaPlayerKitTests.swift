#if canImport(XCTest)
import Foundation
import XCTest
@testable import FramaPlayerKit

final class FramaPlayerKitTests: XCTestCase {
    func testLinkedFFmpegAndMPVKitAreStrictlyLGPLWithZeroGPLFlags() {
        let audit = MpvMetalPlayerEngine.verifyLGPLCompliance()
        let gplFlag = "--" + "enable-gpl"
        let nonfreeFlag = "--" + "enable-nonfree"
        XCTAssertTrue(
            audit.isClean,
            "Apple App Store redline violated: linked FFmpeg build contains forbidden flags: \(audit.buildConfiguration)"
        )
        XCTAssertFalse(audit.buildConfiguration.contains(gplFlag))
        XCTAssertFalse(audit.buildConfiguration.contains(nonfreeFlag))
        #if os(macOS)
        XCTAssertTrue(audit.buildConfiguration.contains("--enable-libass"))
        XCTAssertTrue(audit.buildConfiguration.contains("--enable-libplacebo"))
        XCTAssertTrue(audit.buildConfiguration.contains("--enable-decoder=truehd"))
        XCTAssertTrue(audit.buildConfiguration.contains("--enable-decoder=dca"))
        #elseif os(iOS)
        // Strict iOS App Store FairPlay compliance: pure LGPL-2.1, ZERO LGPL-3.0, ZERO external TLS/crypto
        XCTAssertTrue(audit.buildConfiguration.contains("--disable-gpl"))
        XCTAssertTrue(audit.buildConfiguration.contains("--disable-version3"))
        XCTAssertTrue(audit.buildConfiguration.contains("--enable-videotoolbox"))
        XCTAssertTrue(audit.buildConfiguration.contains("--enable-audiotoolbox"))
        XCTAssertFalse(audit.buildConfiguration.contains("--enable-version3"))
        XCTAssertFalse(audit.buildConfiguration.contains("--enable-gnutls"))
        XCTAssertFalse(audit.buildConfiguration.contains("--enable-openssl"))
        XCTAssertFalse(audit.buildConfiguration.contains("--enable-gmp"))
        #endif
    }

    @MainActor
    func testDisplaySleepAssertionAcquiresOnPlayAndReleasesImmediatelyOnPauseOrShutdown() {
        let preventer = DisplaySleepPreventer()
        XCTAssertFalse(preventer.hasActiveAssertion)

        preventer.update(for: .playing)
        #if os(macOS)
        XCTAssertTrue(preventer.hasActiveAssertion)
        #endif

        preventer.update(for: .paused)
        XCTAssertFalse(preventer.hasActiveAssertion)

        preventer.update(for: .playing)
        preventer.releaseAssertion()
        XCTAssertFalse(preventer.hasActiveAssertion)
    }

    @MainActor
    func testHeadless4KHDR10MKVPlaybackTrackSwitchSpeedOffsetsAndZeroLeakTeardown() async throws {
        // Synthesize a real 4K HDR10 (BT.2020 PQ HEVC Main10) + Dual Audio (EAC3 + AAC) + Styled ASS MKV sample
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("frama-player-hdr-test-\(UUID().uuidString)", isDirectory: true)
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
        Dialogue: 0,0:00:00.00,0:00:03.00,Default,,0,0,0,,{\\pos(960,980)}高光雪景与落日极限测试 · 双层暗投影清晰可读\\NExtreme Sunset & Snowfield HDR Readability Probe
        """
        try Data(assContent.utf8).write(to: assURL)

        let repoBundledMKV = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // FramaPlayerKitTests
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // apple
            .appendingPathComponent("Sources/FramaSharedUI/Resources/showcase-hdr10-probe.mkv")
        let repoBundledMP4 = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("Sources/FramaSharedUI/Resources/showcase-hdr10-probe.mp4")
        XCTAssertTrue(
            FileManager.default.fileExists(atPath: repoBundledMKV.path),
            "Bundled deterministic 4K HDR10 probe MKV must exist at \(repoBundledMKV.path) without requiring external Homebrew FFmpeg"
        )
        XCTAssertTrue(
            FileManager.default.fileExists(atPath: repoBundledMP4.path),
            "Bundled deterministic 4K HDR10 hvc1 MP4 must exist at \(repoBundledMP4.path) for iOS/iPadOS AVPlayer & PiP"
        )

        // Verify strict HDR transfer-function check does NOT misclassify BT.2020 + BT.1886 SDR as HDR (`[C7-P1-02]`)
        let sdrWideGamut = FramaRealtimeDiagnostics(colorPrimaries: "bt.2020", transferGamma: "bt.1886")
        XCTAssertFalse(sdrWideGamut.isHDRContent)
        let pqHDR = FramaRealtimeDiagnostics(colorPrimaries: "bt.2020", transferGamma: "pq")
        XCTAssertTrue(pqHDR.isHDRContent)

        // Verify two-segment WebVTT timestamps (`MM:SS.mmm`) and concurrent bilingual ASS dialogue merging (`[A7-P1-03]`)
        let vttAndDualAssSample = """
        WEBVTT

        01:05.250 --> 01:09.500
        北极光穿透海雾

        [Events]
        Dialogue: 0,0:00:01.00,0:00:04.00,CN,,0,0,0,,第一行中文台词
        Dialogue: 0,0:00:01.00,0:00:04.00,EN,,0,0,0,,Second line concurrent English
        """
        let parsedCues = MpvMetalPlayerEngine.parseSubtitleCues(fromText: vttAndDualAssSample)
        XCTAssertEqual(parsedCues.count, 3)
        XCTAssertEqual(parsedCues[0].start, 65.25, accuracy: 0.01)

        // Verify Windows CRLF (`\r\n`) SRT & WebVTT cues are NEVER dropped (`[C8-P2-06]`)!
        let crlfSrt = "1\r\n00:00:02,000 --> 00:00:05,500\r\n第一行中文对白\r\nSecond line English cue\r\n\r\n2\r\n00:00:06,000 --> 00:00:09,000\r\n第二段台词\r\n"
        let crlfCues = MpvMetalPlayerEngine.parseSubtitleCues(fromText: crlfSrt)
        XCTAssertEqual(crlfCues.count, 2, "Windows CRLF subtitle cues must never be dropped")
        XCTAssertTrue(crlfCues[0].text.contains("第一行中文对白") && crlfCues[0].text.contains("Second line English cue"))

        // Verify canonical language family matcher across ISO-639 & BCP-47 (`[A8-P1-03]`)
        XCTAssertTrue(FramaLanguageMatcher.matches(trackLanguage: "zh-Hans", trackTitle: "Simplified", preferredCode: "chi"))
        XCTAssertFalse(FramaLanguageMatcher.matches(trackLanguage: "zh-Hant", trackTitle: "繁体", preferredCode: "chi"))
        XCTAssertTrue(FramaLanguageMatcher.matches(trackLanguage: "zh-Hant", trackTitle: "Traditional", preferredCode: "zht"))
        XCTAssertTrue(FramaLanguageMatcher.matches(trackLanguage: "ja-JP", trackTitle: "Japanese", preferredCode: "jpn"))
        XCTAssertTrue(FramaLanguageMatcher.matches(trackLanguage: "en-US", trackTitle: "English", preferredCode: "eng"))

        XCTAssertEqual(MpvMetalPlayerEngine.liveHandleCount, 0)

        let extSrtURL = tempDir.appendingPathComponent("request_external.srt")
        try Data("1\r\n00:00:00,000 --> 00:00:04,500\r\n外挂请求字幕在 FILE_LOADED 后稳定挂载\r\n".utf8).write(to: extSrtURL)

        // Stress loop: 5 rapid playback -> externalSubtitles async mount -> EDR/SDR roundtrip -> speed hold -> teardown cycles
        for cycle in 0..<5 {
            let engine = MpvMetalPlayerEngine(headless: true)
            if cycle == 0 {
                // Verify raising volume auto-unmutes, then explicit mute + volume 42 both propagate to new mpv_handle (`[C8-P2-10]`)
                engine.setMuted(true)
                engine.setVolume(42)
                XCTAssertFalse(engine.isMuted, "Adjusting volume > 0 must automatically unmute")
                engine.setMuted(true)
                engine.setSpeed(1.5)
            }
            try engine.load(
                FramaMediaLoadRequest(
                    streamURL: repoBundledMKV,
                    startPositionSec: 0.1,
                    externalSubtitles: [(label: "初始外挂简中 SRT", language: "chi", url: extSrtURL)],
                    toneMappingMode: .edr,
                    aspectMode: .fit,
                    enableAssLibass: true
                )
            )
            // Allow event loop to process MPV_EVENT_FILE_LOADED, mount pendingExternalSubtitles & populate track-list
            for _ in 0..<15 {
                try await Task.sleep(nanoseconds: 40_000_000)
                engine.refreshTrackLists()
                engine.refreshRealtimeDiagnostics()
                if engine.audioTracks.count >= 2 && engine.subtitleTracks.count >= 2 && !engine.diagnostics.transferGamma.isEmpty {
                    break
                }
            }

            if cycle == 0 {
                XCTAssertEqual(engine.state, .playing)
                XCTAssertTrue(engine.isMuted)
                #if os(macOS)
                XCTAssertEqual(engine.volumePercent, 42, accuracy: 0.5)
                #endif
                XCTAssertEqual(engine.playbackSpeed, 1.5, accuracy: 0.01)
                XCTAssertGreaterThanOrEqual(engine.audioTracks.count, 2)
                // Embedded ASS + `request.externalSubtitles` (`extSrtURL`) MUST both be mounted (`>= 2`) (`[C7-P1-01]`)!
                XCTAssertGreaterThanOrEqual(
                    engine.subtitleTracks.count,
                    2,
                    "request.externalSubtitles must be mounted alongside embedded MKV subtitles"
                )
                XCTAssertTrue(
                    engine.diagnostics.isHDRContent,
                    "Bundled PQ HDR10 sample must report true HDR transferGamma, got primaries=\(engine.diagnostics.colorPrimaries) gamma=\(engine.diagnostics.transferGamma)"
                )

                // Verify EDR -> SDR -> EDR Metal layer & tone-mapping roundtrip (`[C7-P1-02]`)
                XCTAssertTrue(engine.renderMetalLayer.wantsExtendedDynamicRangeContent)
                engine.setToneMappingMode(.sdr)
                XCTAssertFalse(engine.renderMetalLayer.wantsExtendedDynamicRangeContent)
                XCTAssertEqual(engine.renderMetalLayer.pixelFormat, .bgra8Unorm)
                engine.setToneMappingMode(.edr)
                XCTAssertTrue(engine.renderMetalLayer.wantsExtendedDynamicRangeContent)
                XCTAssertEqual(engine.renderMetalLayer.pixelFormat, .rgba16Float)
            }

            // Switch audio track, temporary 2.0x speed hold, dynamic HUD subtitle margin, offsets, and local ASS drag-mount
            if let secondAudio = engine.audioTracks.last {
                engine.selectAudioTrack(secondAudio.mpvTrackID)
            }
            engine.setControlsOverlayVisible(true)
            engine.setControlsOverlayVisible(false)
            engine.setSpeed(1.25)
            engine.beginTemporarySpeedHold(2.0)
            XCTAssertEqual(engine.playbackSpeed, 2.0)
            XCTAssertTrue(engine.isTemporaryHold2x)
            engine.endTemporarySpeedHold()
            XCTAssertEqual(engine.playbackSpeed, 1.25)
            XCTAssertFalse(engine.isTemporaryHold2x)

            engine.setAudioDelay(milliseconds: -50)
            engine.setSubtitleDelay(seconds: 0.5)
            _ = try engine.mountLocalSubtitle(fileURL: assURL)
            engine.seek(to: 0.6)

            await engine.shutdownAsync()
            XCTAssertEqual(engine.sleepPreventer.hasActiveAssertion, false)
        }

        XCTAssertEqual(
            MpvMetalPlayerEngine.liveHandleCount,
            0,
            "All native decoder handle instances must be deterministically destroyed with zero leaks"
        )
    }

    #if os(iOS)
    @MainActor
    func testIOSLiveSampleBufferPipelineDecodes4KHDR10MKVWithoutRendererFailure() async throws {
        let repoBundledMKV = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("Sources/FramaSharedUI/Resources/showcase-hdr10-probe.mkv")
        XCTAssertTrue(FileManager.default.fileExists(atPath: repoBundledMKV.path))

        XCTAssertEqual(MpvMetalPlayerEngine.liveHandleCount, 0)
        let engine = MpvMetalPlayerEngine(headless: false)
        try engine.load(
            FramaMediaLoadRequest(
                streamURL: repoBundledMKV,
                startPositionSec: 0.0,
                toneMappingMode: .edr,
                aspectMode: .fit,
                enableAssLibass: true
            )
        )

        var observedPlaying = false
        var observedClockAdvance = false
        for _ in 0..<45 {
            try await Task.sleep(nanoseconds: 60_000_000)
            if engine.state == .playing {
                observedPlaying = true
            }
            if engine.currentTimeSec > 0.05 {
                observedClockAdvance = true
            }
            if observedPlaying && observedClockAdvance && engine.bufferedTimeSec > 0.2 {
                break
            }
        }

        XCTAssertTrue(observedPlaying, "Live iOS FFmpeg+AVSampleBuffer pipeline must reach .playing, got \(engine.state)")
        XCTAssertNotEqual(
            engine.sampleBufferDisplayLayer.status,
            .failed,
            "AVSampleBufferDisplayLayer failed: \(String(describing: engine.sampleBufferDisplayLayer.error))"
        )
        XCTAssertGreaterThan(engine.diagnostics.videoWidth, 0)
        XCTAssertGreaterThan(engine.diagnostics.videoHeight, 0)
        XCTAssertGreaterThanOrEqual(
            engine.iosDecodedVideoFrameCountForTesting,
            5,
            "Zero-copy VideoToolbox pipeline must enqueue real decoded 4K HDR10 video frames (zero black screen)"
        )
        XCTAssertTrue(
            engine.diagnostics.hardwareDecoder.contains("VideoToolbox"),
            "Expected VideoToolbox hardware path, got \(engine.diagnostics.hardwareDecoder)"
        )
        XCTAssertGreaterThan(engine.bufferedTimeSec, 0.1, "Demuxer must enqueue real video/audio CMSampleBuffers")
        XCTAssertTrue(observedClockAdvance, "AVSampleBufferRenderSynchronizer clock must advance during live MKV playback")

        // Verify live seek, speed, pause/resume, audio track switch without renderer failure
        engine.setSpeed(1.5)
        engine.seek(to: 0.4)
        try await Task.sleep(nanoseconds: 220_000_000)
        XCTAssertNotEqual(engine.sampleBufferDisplayLayer.status, .failed)
        if let secondAudio = engine.audioTracks.last, engine.audioTracks.count >= 2 {
            engine.selectAudioTrack(secondAudio.mpvTrackID)
            try await Task.sleep(nanoseconds: 180_000_000)
        }
        engine.pause()
        XCTAssertEqual(engine.state, .paused)
        engine.play()
        try await Task.sleep(nanoseconds: 100_000_000)

        await engine.shutdownAsync()
        XCTAssertEqual(MpvMetalPlayerEngine.liveHandleCount, 0)
    }

    @MainActor
    func testIOSNonStandardCodecsHigh10MonochromeAndMPEG2DecodeWithoutBlackScreen() async throws {
        let fixturesDir = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .appendingPathComponent("Fixtures")
        let cases: [(file: String, label: String)] = [
            ("probe-h264-high10-bpyramid.mkv", "H.264 High 10-bit + B-pyramid (P010 software path)"),
            ("probe-h264-monochrome-gray8.mkv", "Full-Range yuvj420p H.264 (direct NV12 full-range software path)"),
            ("probe-true-gray8.mkv", "True Monochrome 4:0:0 Gray8 (Gray8->NV12 black & white path)"),
            ("probe-mpeg2-ac3.mkv", "MPEG-2 + AC3 classic Blu-ray/DVD path"),
        ]

        XCTAssertEqual(MpvMetalPlayerEngine.liveHandleCount, 0)
        let engine = MpvMetalPlayerEngine(headless: false)
        for item in cases {
            let url = fixturesDir.appendingPathComponent(item.file)
            XCTAssertTrue(FileManager.default.fileExists(atPath: url.path), "Missing fixture \(item.file)")
            try engine.load(
                FramaMediaLoadRequest(
                    streamURL: url,
                    startPositionSec: 0.0,
                    toneMappingMode: .edr,
                    aspectMode: .fit
                )
            )
            var reachedPlaying = false
            for _ in 0..<50 {
                try await Task.sleep(nanoseconds: 60_000_000)
                if engine.state == .playing && engine.iosDecodedVideoFrameCountForTesting >= 6 {
                    reachedPlaying = true
                    break
                }
                if case .failed(let msg) = engine.state {
                    XCTFail("\(item.label) failed unexpectedly: \(msg)")
                    break
                }
            }
            XCTAssertTrue(
                reachedPlaying,
                "\(item.label) must reach .playing with real decoded frames (frames=\(engine.iosDecodedVideoFrameCountForTesting), state=\(engine.state))"
            )
            XCTAssertGreaterThanOrEqual(
                engine.iosDecodedVideoFrameCountForTesting,
                6,
                "\(item.label) produced too few video frames (black screen regression)"
            )
            XCTAssertNotEqual(
                engine.sampleBufferDisplayLayer.status,
                .failed,
                "\(item.label) tripped AVSampleBufferDisplayLayer failure: \(String(describing: engine.sampleBufferDisplayLayer.error))"
            )
            XCTAssertEqual(
                engine.diagnostics.hardwareDecoder,
                "FFmpeg Multi-Core CPU",
                "\(item.label) must bypass unsupported iOS VT hardware directly into multi-core CPU decode"
            )
        }
        await engine.shutdownAsync()
        XCTAssertEqual(MpvMetalPlayerEngine.liveHandleCount, 0)
    }

    @MainActor
    func testIOSLiveSampleBufferPipelineStreamsOpaqueLoopbackHTTPMKV() async throws {
        let repoBundledMKV = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("Sources/FramaSharedUI/Resources/showcase-hdr10-probe.mkv")
        let mkvData = try Data(contentsOf: repoBundledMKV)
        XCTAssertGreaterThan(mkvData.count, 1024)

        // Minimal local loopback HTTP/1.1 Range server emulating frama-proxy opaque `/r/{32hex}` handle (no .mkv suffix!)
        let server = try LoopbackRangeTestServer(payload: mkvData)
        defer { server.stop() }

        let relayURL = URL(string: "http://127.0.0.1:\(server.port)/r/0123456789abcdef0123456789abcdef")!
        let engine = MpvMetalPlayerEngine(headless: false)
        try engine.load(
            FramaMediaLoadRequest(
                streamURL: relayURL,
                startPositionSec: 0.0,
                containerHint: "mkv",
                toneMappingMode: .edr,
                aspectMode: .fit
            )
        )

        var reachedPlaying = false
        for _ in 0..<50 {
            try await Task.sleep(nanoseconds: 60_000_000)
            if engine.state == .playing {
                reachedPlaying = true
                break
            }
            if case .failed(let msg) = engine.state {
                XCTFail("Loopback HTTP MKV failed unexpectedly: \(msg)")
                break
            }
        }
        XCTAssertTrue(reachedPlaying, "FFmpegSampleBufferBackend must open opaque /r/{token} loopback HTTP MKV, got \(engine.state)")
        XCTAssertGreaterThan(engine.diagnostics.videoWidth, 0)
        XCTAssertNotEqual(engine.sampleBufferDisplayLayer.status, .failed)

        await engine.shutdownAsync()
        XCTAssertEqual(MpvMetalPlayerEngine.liveHandleCount, 0)
    }
    #endif
}

#if os(iOS)
import Darwin

private final class LoopbackRangeTestServer: @unchecked Sendable {
    let port: UInt16
    private let listenFD: Int32
    private let payload: Data
    private let queue = DispatchQueue(label: "test.loopback.mkv.server", attributes: .concurrent)
    private var stopped = false

    init(payload: Data) throws {
        self.payload = payload
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { throw NSError(domain: "LoopbackTest", code: 1) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr = in_addr(s_addr: inet_addr("127.0.0.1"))
        let bindRes = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindRes == 0, listen(fd, 8) == 0 else {
            close(fd)
            throw NSError(domain: "LoopbackTest", code: 2)
        }
        var bound = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &bound) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getsockname(fd, $0, &len)
            }
        }
        self.port = UInt16(bigEndian: bound.sin_port)
        self.listenFD = fd
        self.queue.async { [weak self] in self?.acceptLoop() }
    }

    func stop() {
        stopped = true
        close(listenFD)
    }

    private func acceptLoop() {
        while !stopped {
            let client = accept(listenFD, nil, nil)
            if client < 0 { break }
            queue.async { [payload] in
                Self.handleClient(client, payload: payload)
            }
        }
    }

    private static func handleClient(_ fd: Int32, payload: Data) {
        defer { close(fd) }
        var buf = [UInt8](repeating: 0, count: 4096)
        let n = recv(fd, &buf, buf.count, 0)
        guard n > 0, let req = String(bytes: buf[0..<n], encoding: .utf8) else { return }

        var start = 0
        var end = payload.count - 1
        var isRange = false
        for line in req.components(separatedBy: "\r\n") {
            let lower = line.lowercased()
            if lower.hasPrefix("range: bytes=") {
                let spec = lower.replacingOccurrences(of: "range: bytes=", with: "")
                let parts = spec.split(separator: "-", omittingEmptySubsequences: false)
                if let s = Int(parts[0]) {
                    start = max(0, min(payload.count - 1, s))
                    isRange = true
                    if parts.count > 1, let e = Int(parts[1]), e >= start {
                        end = min(payload.count - 1, e)
                    }
                }
            }
        }
        let slice = payload[start...end]
        let header: String
        if isRange {
            header = "HTTP/1.1 206 Partial Content\r\nContent-Type: video/x-matroska\r\nAccept-Ranges: bytes\r\nContent-Range: bytes \(start)-\(end)/\(payload.count)\r\nContent-Length: \(slice.count)\r\nConnection: close\r\n\r\n"
        } else {
            header = "HTTP/1.1 200 OK\r\nContent-Type: video/x-matroska\r\nAccept-Ranges: bytes\r\nContent-Length: \(slice.count)\r\nConnection: close\r\n\r\n"
        }
        var out = Data(header.utf8)
        out.append(slice)
        out.withUnsafeBytes { raw in
            guard let ptr = raw.baseAddress else { return }
            var sent = 0
            while sent < out.count {
                let w = send(fd, ptr.advanced(by: sent), out.count - sent, 0)
                if w <= 0 { break }
                sent += w
            }
        }
    }
}
#endif
#endif
