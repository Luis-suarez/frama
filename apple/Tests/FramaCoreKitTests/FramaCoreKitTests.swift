#if canImport(XCTest)
import Foundation
import XCTest
@testable import FramaCoreKit

final class FramaCoreKitTests: XCTestCase {
    func testCoreClientActorProfileLifecycleAndCapabilities() async throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("frama-corekit-test-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let keyProvider = InMemoryMasterKeyProvider()
        let vault = InMemoryServerSecretVault()
        let client = try FramaCoreClient(
            dataDirectory: tempDir,
            keyProvider: keyProvider,
            secretVault: vault
        )

        XCTAssertFalse(client.version.isEmpty)
        XCTAssertEqual(client.keyRotatedOnBoot, false)

        let embyCaps = client.capabilities(for: .emby)
        let plexCaps = client.capabilities(for: .plex)
        let fnosCaps = client.capabilities(for: .fnOs)
        XCTAssertTrue(embyCaps.supportsRemoteSubtitleSearch)
        XCTAssertTrue(plexCaps.supportsPinAuth)
        XCTAssertFalse(plexCaps.supportsRemoteSubtitleSearch)
        XCTAssertFalse(fnosCaps.supportsRemoteSubtitleSearch)

        let initialProfiles = try await client.listProfiles()
        XCTAssertGreaterThanOrEqual(initialProfiles.count, 1)

        let kidsProfile = try await client.createProfile(name: "儿童模式")
        let switched = try await client.switchProfile(profileId: kidsProfile.id)
        XCTAssertEqual(switched.id, kidsProfile.id)
        XCTAssertTrue(switched.isActive)
    }

    func testArtworkScalingOriginIsolationCrossOrigin302StrippingAndFnOsAuthx() throws {
        // 1. Poster forces maxWidth=360 and strips embedded tokens
        let rawPoster = "https://cinema.home.example:8920/emby/Items/42/Images/Primary?api_key=leak_me&maxWidth=2000"
        let scaledPoster = try XCTUnwrap(
            OriginSafeImageLoader.enforceScaledArtworkURL(rawPoster, role: .poster)
        )
        XCTAssertFalse(scaledPoster.absoluteString.contains("leak_me"))
        XCTAssertTrue(scaledPoster.absoluteString.contains("maxWidth=360"))

        // 2. Backdrop forces maxWidth=1280
        let rawBackdrop = "https://cinema.home.example:8920/emby/Items/42/Images/Backdrop/0"
        let scaledBackdrop = try XCTUnwrap(
            OriginSafeImageLoader.enforceScaledArtworkURL(rawBackdrop, role: .backdrop)
        )
        XCTAssertTrue(scaledBackdrop.absoluteString.contains("maxWidth=1280"))

        // 3. Same-origin attaches headers; cross-origin omits headers; 302 strips headers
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
        XCTAssertEqual(sameReq.value(forHTTPHeaderField: "X-Emby-Token"), "topsecret")

        let cdnURL = try XCTUnwrap(URL(string: "https://cdn.storage.example/poster.jpg"))
        let crossReq = OriginSafeImageLoader.buildAuthenticatedRequest(url: cdnURL, authContext: ctx)
        XCTAssertNil(crossReq.value(forHTTPHeaderField: "X-Emby-Token"))
        XCTAssertNil(crossReq.value(forHTTPHeaderField: "X-Emby-Authorization"))

        var redirectCandidate = URLRequest(url: cdnURL)
        redirectCandidate.setValue("topsecret", forHTTPHeaderField: "X-Emby-Token")
        redirectCandidate.setValue("Bearer secret", forHTTPHeaderField: "Authorization")
        let sanitizedRedirect = try XCTUnwrap(
            OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                originalURL: scaledPoster,
                redirectRequest: redirectCandidate
            )
        )
        XCTAssertNil(sanitizedRedirect.value(forHTTPHeaderField: "X-Emby-Token"))
        XCTAssertNil(sanitizedRedirect.value(forHTTPHeaderField: "Authorization"))

        // 3b. Cross-origin redirect from public host to loopback/private LAN OR IPv4-mapped IPv6 MUST fail closed (nil)
        let loopbackRedirect = URLRequest(url: try XCTUnwrap(URL(string: "http://127.0.0.1:8096/admin")))
        XCTAssertNil(
            OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                originalURL: scaledPoster,
                redirectRequest: loopbackRedirect
            )
        )
        let ipv6MappedRedirect = URLRequest(url: try XCTUnwrap(URL(string: "http://[::ffff:127.0.0.1]:8096/admin")))
        XCTAssertNil(
            OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                originalURL: scaledPoster,
                redirectRequest: ipv6MappedRedirect
            )
        )
        let lanOriginURL = try XCTUnwrap(URL(string: "http://192.168.1.50:8096/emby/Items/1/Images/Primary"))
        XCTAssertNil(
            OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                originalURL: lanOriginURL,
                redirectRequest: loopbackRedirect
            ),
            "LAN origin MUST NOT be allowed to redirect to 127.0.0.1 loopback"
        )
        let fnosImg = try XCTUnwrap(
            OriginSafeImageLoader.enforceScaledArtworkURL(
                "http://192.168.1.20:5666/v/api/v1/sys/img/poster.jpg",
                role: .poster
            )
        )
        XCTAssertTrue(fnosImg.absoluteString.contains("w=360"))
        XCTAssertFalse(fnosImg.absoluteString.contains("maxWidth="))
        let badSchemeRedirect = URLRequest(url: try XCTUnwrap(URL(string: "file:///etc/passwd")))
        XCTAssertNil(
            OriginSafeRedirectDelegate.sanitizeRedirectRequest(
                originalURL: scaledPoster,
                redirectRequest: badSchemeRedirect
            )
        )

        // 4. Deterministic fnOS authx signature vector via Rust Core FFI
        let fnosURL = try XCTUnwrap(URL(string: "http://nas.home.example:5666/v/api/v1/sys/version?b=2&a=1"))
        let authx1 = OriginSafeImageLoader.computeFnOsAuthxHeader(
            url: fnosURL,
            signingSecret: "trimemedia-web",
            timestampMs: 1_735_000_000_000,
            nonceOverride: "123456"
        )
        XCTAssertTrue(authx1.hasPrefix("nonce=123456&timestamp=1735000000000&sign="))
        XCTAssertEqual(authx1.count, "nonce=123456&timestamp=1735000000000&sign=".count + 32)
    }

    func testSmartClipboardParserAndRedactor() {
        let clip = "家里飞牛地址 http://fnos-bedroom.lan.example:5666  账号: cinema_fan 欢迎测试"
        let parsed = ServerAddressExtractor.parseClipboard(clip)
        switch parsed {
        case .success(let draft):
            XCTAssertEqual(draft.serverKind, .fnOs)
            XCTAssertEqual(draft.serverURL, "http://fnos-bedroom.lan.example:5666")
            XCTAssertEqual(draft.username, "cinema_fan")
        case .failure(let err):
            XCTFail("Unexpected parse failure: \(err)")
        }

        // Reject embedded credentials in URL; auto-infer http:// for private LAN and https:// for public domains
        if case .success = ServerAddressExtractor.validateEndpoint("https://user:pass@cinema.home.example:8920") {
            XCTFail("Embedded URL credentials must be rejected")
        }
        XCTAssertEqual(try? ServerAddressExtractor.validateEndpoint("192.168.31.10:8096").get(), "http://192.168.31.10:8096")
        XCTAssertEqual(try? ServerAddressExtractor.validateEndpoint("fnos-nas.local:5666").get(), "http://fnos-nas.local:5666")
        XCTAssertEqual(try? ServerAddressExtractor.validateEndpoint("cinema.home.example:8920").get(), "https://cinema.home.example:8920")

        let redacted = FramaRedactor.redactText(
            "Error fetching https://cinema.home.example:8920/Items?api_key=my_secret_api_key&X-Plex-Token=plex_tok_9 Header X-Emby-Token: hdr_secret_77 Cookie Trim-MC-token=fnos_cookie_88"
        )
        XCTAssertFalse(redacted.contains("my_secret_api_key"))
        XCTAssertFalse(redacted.contains("plex_tok_9"))
        XCTAssertFalse(redacted.contains("hdr_secret_77"))
        XCTAssertFalse(redacted.contains("fnos_cookie_88"))

        // Salted 100k-iteration SHA-256 Parental PIN vault verification (zero plaintext, rejects weak PINs, persists Kids lock)
        let pinVault = InMemoryParentalPinVault()
        XCTAssertFalse(pinVault.hasConfiguredPin())
        XCTAssertFalse(pinVault.verifyPin("0000"))
        XCTAssertFalse(pinVault.configureInitialPin("0000"))
        XCTAssertFalse(pinVault.configureInitialPin("1234"))
        XCTAssertTrue(pinVault.configureInitialPin("2580"))
        XCTAssertTrue(pinVault.hasConfiguredPin())
        XCTAssertFalse(pinVault.verifyPin("0000"))
        XCTAssertTrue(pinVault.verifyPin("2580"))
        pinVault.setKidsModeLocked(true)
        XCTAssertTrue(pinVault.isKidsModeLocked())
        XCTAssertTrue(pinVault.updatePin(currentPin: "2580", newPin: "8642"))
        XCTAssertFalse(pinVault.verifyPin("2580"))
        XCTAssertTrue(pinVault.verifyPin("8642"))
    }

    func testNAT64AllPrefixLengthsAndZeroSlash8BlockSSRFWithoutFalsePositives() {
        let blockedHosts = [
            "0.0.0.1",
            "::ffff:0.0.0.1",
            "64:ff9b::0.0.0.1",
            "240.0.0.1",
            "64:ff9b:1:7f00:0000:0100::",      // /48 -> 127.0.0.1
            "64:ff9b:1:a9fe:00a9:fe00::",      // /48 -> 169.254.169.254
            "64:ff9b:1:017f:0000:0001::",      // /56 -> 127.0.0.1
            "64:ff9b:1:0001:00a9:fea9:fe00::", // /64 -> 169.254.169.254
            "64:ff9b:1:1::7f00:1",             // non-zero subnet /96 -> 127.0.0.1
            "64:ff9b:1:1::1",                  // non-zero subnet /96 -> 0.0.0.1
        ]
        for host in blockedHosts {
            XCTAssertEqual(
                OriginSafeImageLoader.classifyHostSecurityZone(host),
                .loopbackOrBlocked,
                "Expected \(host) to classify as loopbackOrBlocked"
            )
        }

        let benignLocalNat64Hosts = [
            "64:ff9b:1:1::8.8.8.8",
            "64:ff9b:1:0808:0008:0800::",
            "64:ff9b:1::10.0.0.1",
            "64:ff9b:1:0001:000a:0000:0100::",
        ]
        for host in benignLocalNat64Hosts {
            XCTAssertEqual(
                OriginSafeImageLoader.classifyHostSecurityZone(host),
                .privateLan,
                "Expected benign local-use NAT64 \(host) to classify as privateLan"
            )
        }
    }

    func testStrictLoopbackSeparationAndRFC5737SSRFGuard() throws {
        // Loopback origin must NEVER be allowed to pivot into link-local/metadata/multicast/RFC5737 ranges
        let loopbackOrigin = ServerAuthContext(
            serverId: "srv-loopback",
            originScheme: "http",
            originHost: "127.0.0.1",
            originPort: 8096,
            authHeaderName: "X-Emby-Token",
            authorizationHeader: "tok",
            secondaryHeaderName: nil,
            secondaryHeaderValue: nil,
            fnosSigningSecret: nil,
            proxyUrl: nil
        )
        let forbiddenFromLoopback = [
            "http://169.254.169.254/latest/meta-data/",
            "http://0.0.0.1:8080/poster.jpg",
            "http://224.0.0.1/poster.jpg",
            "http://240.0.0.1/poster.jpg",
            "http://192.0.2.10/poster.jpg",
            "http://198.51.100.20/poster.jpg",
            "http://203.0.113.30/poster.jpg",
            "http://[fe80::1]/poster.jpg",
            "http://[::ffff:169.254.169.254]/poster.jpg",
        ]
        for raw in forbiddenFromLoopback {
            let url = try XCTUnwrap(URL(string: raw))
            XCTAssertFalse(
                OriginSafeImageLoader.isInitialOrCrossOriginTargetAllowed(
                    targetURL: url,
                    authContext: loopbackOrigin
                ),
                "Loopback origin must NOT access \(raw)"
            )
        }

        // Strict loopback -> strict loopback cross-port remains allowed for local development proxies
        let localSibling = try XCTUnwrap(URL(string: "http://127.0.0.1:8097/img.jpg"))
        XCTAssertTrue(
            OriginSafeImageLoader.isInitialOrCrossOriginTargetAllowed(
                targetURL: localSibling,
                authContext: loopbackOrigin
            )
        )
    }
}
#endif
