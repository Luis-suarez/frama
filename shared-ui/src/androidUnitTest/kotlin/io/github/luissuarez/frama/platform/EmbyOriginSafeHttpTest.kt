package io.github.luissuarez.frama.platform

import com.sun.net.httpserver.HttpServer
import io.github.luissuarez.frama.domain.ServerAuthContext
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmbyOriginSafeHttpTest {

    @Test
    fun sameOriginGetsAuthHeaderAndCrossOriginRedirectStripsAuthWhilePreservingRange() {
        val cdnAuthHeader = AtomicReference<String?>("UNSET")
        val cdnEmbyAuthHeader = AtomicReference<String?>("UNSET")
        val cdnCookieHeader = AtomicReference<String?>("UNSET")
        val cdnRangeHeader = AtomicReference<String?>("UNSET")
        val embyAuthHeader = AtomicReference<String?>("UNSET")

        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/cdn/movie.mkv") { ex ->
                cdnAuthHeader.set(ex.requestHeaders.getFirst("Authorization"))
                cdnEmbyAuthHeader.set(ex.requestHeaders.getFirst("X-Emby-Authorization"))
                cdnCookieHeader.set(ex.requestHeaders.getFirst("Cookie"))
                cdnRangeHeader.set(ex.requestHeaders.getFirst("Range"))
                val body = "ok-stream".toByteArray()
                ex.sendResponseHeaders(206, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }

        val embyServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/Videos/m1/stream") { ex ->
                embyAuthHeader.set(ex.requestHeaders.getFirst("X-Emby-Authorization"))
                ex.responseHeaders.add(
                    "Location",
                    "http://127.0.0.1:${cdnServer.address.port}/cdn/movie.mkv?sig=cdn123",
                )
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }

        try {
            val authCtx = ServerAuthContext(
                serverId = "srv:1",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = embyServer.address.port,
                authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"SENTINEL_EMBY_TOK\"",
            )
            val client = EmbyOriginSafeHttp.createMediaClient { authCtx }
            val req = Request.Builder()
                .url("http://127.0.0.1:${embyServer.address.port}/Videos/m1/stream?Static=true")
                .header("Range", "bytes=1024-2047")
                .header("Cookie", "session=secret")
                .build()

            client.newCall(req).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("ok-stream", resp.body?.string())
            }

            assertTrue(embyAuthHeader.get().orEmpty().contains("SENTINEL_EMBY_TOK"))
            assertNull(cdnEmbyAuthHeader.get(), "Cross-origin CDN MUST NOT receive X-Emby-Authorization")
            assertNull(cdnAuthHeader.get(), "Cross-origin CDN MUST NOT receive Authorization")
            assertNull(cdnCookieHeader.get(), "Cross-origin CDN MUST NOT receive Cookie")
            assertEquals("bytes=1024-2047", cdnRangeHeader.get(), "Range header MUST survive CDN redirect")
        } finally {
            embyServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun redirectLoopIsRejectedAtLimit() {
        val loopServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/loop") { ex ->
                ex.responseHeaders.add("Location", "/loop")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }
        try {
            val client = EmbyOriginSafeHttp.createMediaClient { null }
            val req = Request.Builder()
                .url("http://127.0.0.1:${loopServer.address.port}/loop")
                .build()
            assertFailsWith<IOException> {
                client.newCall(req).execute().close()
            }
        } finally {
            loopServer.stop(0)
        }
    }

    @Test
    fun plexAndFnosHeadersAttachOnOriginAndStripOnCrossOriginRedirect() {
        val cdnPlexTok = AtomicReference<String?>("UNSET")
        val cdnAuth = AtomicReference<String?>("UNSET")
        val cdnTrimClient = AtomicReference<String?>("UNSET")
        val cdnTrimVer = AtomicReference<String?>("UNSET")
        val cdnAuthx = AtomicReference<String?>("UNSET")
        val originPlexTok = AtomicReference<String?>("UNSET")
        val originFnosAuth = AtomicReference<String?>("UNSET")
        val originFnosClient = AtomicReference<String?>("UNSET")
        val originFnosVer = AtomicReference<String?>("UNSET")
        val originFnosAuthx = AtomicReference<String?>("UNSET")

        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/cdn/stream.mkv") { ex ->
                cdnPlexTok.set(ex.requestHeaders.getFirst("X-Plex-Token"))
                cdnAuth.set(ex.requestHeaders.getFirst("Authorization"))
                cdnTrimClient.set(ex.requestHeaders.getFirst("X-Trim-Client"))
                cdnTrimVer.set(ex.requestHeaders.getFirst("X-Trim-Client-Version"))
                cdnAuthx.set(ex.requestHeaders.getFirst("authx"))
                val body = "cdn-ok".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }

        val originServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/plex/part") { ex ->
                originPlexTok.set(ex.requestHeaders.getFirst("X-Plex-Token"))
                ex.responseHeaders.add("Location", "http://127.0.0.1:${cdnServer.address.port}/cdn/stream.mkv")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            createContext("/fnos/range") { ex ->
                originFnosAuth.set(ex.requestHeaders.getFirst("Authorization"))
                originFnosClient.set(ex.requestHeaders.getFirst("X-Trim-Client"))
                originFnosVer.set(ex.requestHeaders.getFirst("X-Trim-Client-Version"))
                originFnosAuthx.set(ex.requestHeaders.getFirst("authx"))
                ex.responseHeaders.add("Location", "http://127.0.0.1:${cdnServer.address.port}/cdn/stream.mkv")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }

        try {
            // Plex origin -> 3rd-party CDN
            val plexCtx = ServerAuthContext(
                serverId = "plex:1",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = originServer.address.port,
                authHeaderName = "X-Plex-Token",
                authorizationHeader = "PLEX_SENTINEL_TOK",
            )
            val plexClient = EmbyOriginSafeHttp.createMediaClient { plexCtx }
            plexClient.newCall(
                Request.Builder().url("http://127.0.0.1:${originServer.address.port}/plex/part").build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("PLEX_SENTINEL_TOK", originPlexTok.get())
            assertNull(cdnPlexTok.get(), "Cross-origin CDN MUST NOT receive X-Plex-Token")

            // fnOS origin -> 3rd-party CDN (must attach dynamic authx + X-Trim-Client-Version on origin, strip on CDN)
            val fnosCtx = ServerAuthContext(
                serverId = "fnos:1",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = originServer.address.port,
                authHeaderName = "Authorization",
                authorizationHeader = "FNOS_SENTINEL_TOK",
                secondaryHeaderName = "X-Trim-Client",
                secondaryHeaderValue = "web",
                fnosSigningSecret = "FNOS_SIGN_SECRET",
            )
            val fnosClient = EmbyOriginSafeHttp.createMediaClient { fnosCtx }
            fnosClient.newCall(
                Request.Builder().url("http://127.0.0.1:${originServer.address.port}/fnos/range").build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("FNOS_SENTINEL_TOK", originFnosAuth.get())
            assertEquals("web", originFnosClient.get())
            assertEquals("640", originFnosVer.get())
            val authxHeader = originFnosAuthx.get().orEmpty()
            assertTrue(authxHeader.contains("sign="), "fnOS origin request MUST carry dynamic authx signature")
            val tsMatch = Regex("timestamp=(\\d+)").find(authxHeader)
            assertTrue(
                tsMatch != null && tsMatch.groupValues[1].length >= 13,
                "fnOS authx timestamp MUST be 13-digit epoch milliseconds to match Rust fnos.rs, got: $authxHeader",
            )
            assertNull(cdnAuth.get(), "Cross-origin CDN MUST NOT receive fnOS Authorization")
            assertNull(cdnTrimClient.get(), "Cross-origin CDN MUST NOT receive X-Trim-Client")
            assertNull(cdnTrimVer.get(), "Cross-origin CDN MUST NOT receive X-Trim-Client-Version")
            assertNull(cdnAuthx.get(), "Cross-origin CDN MUST NOT receive fnOS authx signature")

            // Deterministic cross-language vectors matching Rust core/crates/emby-api/src/fnos.rs test
            val deterministicEmpty = EmbyOriginSafeHttp.buildFnosAuthxHeader(
                encodedPath = "/v/api/v1/item/list",
                sortedQueryOrBody = "",
                nonce = "123456",
                timestampMs = 1700000000000L,
            )
            assertEquals(
                "nonce=123456&timestamp=1700000000000&sign=029eae79fa1754e7ea1bfa632589d219",
                deterministicEmpty,
            )
            val deterministicQuery = EmbyOriginSafeHttp.buildFnosAuthxHeader(
                encodedPath = "/v/api/v1/sys/img/ab.webp",
                sortedQueryOrBody = "w=360",
                nonce = "123456",
                timestampMs = 1700000000000L,
            )
            assertEquals(
                "nonce=123456&timestamp=1700000000000&sign=ae745f7ab54cf7873cbe91e4d5409eb4",
                deterministicQuery,
            )
        } finally {
            originServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun jellyfinOriginSendsStandardAuthorizationAndLegacyEmbyHeadersAndStripsAllCrossOrigin() {
        val originAuth = AtomicReference<String?>("UNSET")
        val originEmbyAuth = AtomicReference<String?>("UNSET")
        val originEmbyTok = AtomicReference<String?>("UNSET")
        val cdnAuth = AtomicReference<String?>("UNSET")
        val cdnEmbyAuth = AtomicReference<String?>("UNSET")
        val cdnEmbyTok = AtomicReference<String?>("UNSET")

        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/cdn/jf.mkv") { ex ->
                cdnAuth.set(ex.requestHeaders.getFirst("Authorization"))
                cdnEmbyAuth.set(ex.requestHeaders.getFirst("X-Emby-Authorization"))
                cdnEmbyTok.set(ex.requestHeaders.getFirst("X-Emby-Token"))
                val body = "jf-cdn-ok".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }

        val jfServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/Videos/ep1/stream") { ex ->
                originAuth.set(ex.requestHeaders.getFirst("Authorization"))
                originEmbyAuth.set(ex.requestHeaders.getFirst("X-Emby-Authorization"))
                originEmbyTok.set(ex.requestHeaders.getFirst("X-Emby-Token"))
                ex.responseHeaders.add("Location", "http://127.0.0.1:${cdnServer.address.port}/cdn/jf.mkv")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }

        try {
            val jfCtx = ServerAuthContext(
                serverId = "jf-12:u1",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = jfServer.address.port,
                authHeaderName = "Authorization",
                authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"JF12_TOK\"",
                secondaryHeaderName = "X-Emby-Token",
                secondaryHeaderValue = "JF12_TOK",
            )
            val client = EmbyOriginSafeHttp.createMediaClient { jfCtx }
            client.newCall(
                Request.Builder().url("http://127.0.0.1:${jfServer.address.port}/Videos/ep1/stream").build(),
            ).execute().use { assertEquals(200, it.code) }

            assertEquals("MediaBrowser Client=\"Frama\", Token=\"JF12_TOK\"", originAuth.get())
            assertEquals("MediaBrowser Client=\"Frama\", Token=\"JF12_TOK\"", originEmbyAuth.get())
            assertEquals("JF12_TOK", originEmbyTok.get())
            assertNull(cdnAuth.get(), "Cross-origin CDN MUST NOT receive Authorization")
            assertNull(cdnEmbyAuth.get(), "Cross-origin CDN MUST NOT receive X-Emby-Authorization")
            assertNull(cdnEmbyTok.get(), "Cross-origin CDN MUST NOT receive X-Emby-Token")
        } finally {
            jfServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun mediaRedirectTargetCacheAvoidsRepeatOriginHitsAndRefreshesOnExpiryOrCdnError() {
        var nowMs = 1_000_000L
        var originHits = 0
        var cdnHits = 0
        var failNextOldCdn = false
        val lastCdnAuth = AtomicReference<String?>("UNSET")
        val lastCdnRange = AtomicReference<String?>("UNSET")

        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/cdn/v1/video.mkv") { ex ->
                cdnHits += 1
                lastCdnAuth.set(ex.requestHeaders.getFirst("X-Emby-Authorization"))
                lastCdnRange.set(ex.requestHeaders.getFirst("Range"))
                if (failNextOldCdn) {
                    failNextOldCdn = false
                    ex.sendResponseHeaders(403, -1)
                    ex.close()
                    return@createContext
                }
                val body = "v1-chunk".toByteArray()
                ex.sendResponseHeaders(206, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/cdn/v2/video.mkv") { ex ->
                cdnHits += 1
                lastCdnAuth.set(ex.requestHeaders.getFirst("X-Emby-Authorization"))
                lastCdnRange.set(ex.requestHeaders.getFirst("Range"))
                val body = "v2-chunk".toByteArray()
                ex.sendResponseHeaders(206, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }

        val originServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/Videos/cache1/stream") { ex ->
                originHits += 1
                val targetPath = if (originHits == 1) "/cdn/v1/video.mkv" else "/cdn/v2/video.mkv"
                ex.responseHeaders.add(
                    "Location",
                    "http://127.0.0.1:${cdnServer.address.port}$targetPath?sig=$originHits",
                )
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }

        try {
            val authCtx = ServerAuthContext(
                serverId = "emby:cache",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = originServer.address.port,
                authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"CACHE_TOK\"",
            )
            val client = EmbyOriginSafeHttp.createMediaClient(
                authProvider = { authCtx },
                redirectCacheTtlMs = 60_000L,
                clockMs = { nowMs },
            )
            val streamUrl = "http://127.0.0.1:${originServer.address.port}/Videos/cache1/stream?Static=true"

            // Three consecutive seeks within TTL should hit origin 302 ONLY once.
            repeat(3) { idx ->
                val req = Request.Builder()
                    .url(streamUrl)
                    .header("Range", "bytes=${idx * 1024}-${idx * 1024 + 511}")
                    .build()
                client.newCall(req).execute().use { resp ->
                    assertEquals(206, resp.code)
                    assertEquals("v1-chunk", resp.body?.string())
                }
                assertNull(lastCdnAuth.get(), "Cached direct CDN seek MUST NOT attach origin auth header")
                assertEquals("bytes=${idx * 1024}-${idx * 1024 + 511}", lastCdnRange.get())
            }
            assertEquals(1, originHits, "Three seeks within TTL must trigger only 1 origin 302")
            assertEquals(3, cdnHits)

            // When cached CDN returns 403 (expired signed URL), client must evict & transparently re-resolve via origin.
            failNextOldCdn = true
            client.newCall(
                Request.Builder().url(streamUrl).header("Range", "bytes=4096-8191").build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("v2-chunk", resp.body?.string())
            }
            assertEquals(2, originHits, "403 on cached CDN URL must trigger origin refresh")
            assertNull(lastCdnAuth.get())

            // Advance past TTL -> next request refreshes via origin again.
            nowMs += 61_000L
            client.newCall(
                Request.Builder().url(streamUrl).header("Range", "bytes=8192-9000").build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("v2-chunk", resp.body?.string())
            }
            assertEquals(3, originHits, "Expired redirect cache TTL must refresh via origin")
        } finally {
            originServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun redirectCacheIsolatesDifferentAccountsOnSameOriginUrlAndDoesNotRetry429() {
        var nowMs = 5_000_000L
        var originHits = 0
        var return429OnUserA = false

        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/cdn/user-a.mkv") { ex ->
                if (return429OnUserA) {
                    ex.sendResponseHeaders(429, -1)
                    ex.close()
                    return@createContext
                }
                val body = "stream-user-a".toByteArray()
                ex.sendResponseHeaders(206, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/cdn/user-b.mkv") { ex ->
                val body = "stream-user-b".toByteArray()
                ex.sendResponseHeaders(206, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }

        val originServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/Videos/shared-item/stream") { ex ->
                originHits += 1
                val authHeader = ex.requestHeaders.getFirst("X-Emby-Authorization").orEmpty()
                when {
                    authHeader.contains("USER_A_TOK") -> {
                        ex.responseHeaders.add("Location", "http://127.0.0.1:${cdnServer.address.port}/cdn/user-a.mkv")
                        ex.sendResponseHeaders(302, -1)
                    }
                    authHeader.contains("USER_B_TOK") -> {
                        ex.responseHeaders.add("Location", "http://127.0.0.1:${cdnServer.address.port}/cdn/user-b.mkv")
                        ex.sendResponseHeaders(302, -1)
                    }
                    else -> {
                        ex.sendResponseHeaders(401, -1)
                    }
                }
                ex.close()
            }
            start()
        }

        try {
            val authA = ServerAuthContext(
                serverId = "emby:uA",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = originServer.address.port,
                authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"USER_A_TOK\"",
            )
            val authB = ServerAuthContext(
                serverId = "emby:uB",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = originServer.address.port,
                authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"USER_B_TOK\"",
            )
            val authRevoked = ServerAuthContext(
                serverId = "emby:uA",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = originServer.address.port,
                authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"REVOKED_TOK\"",
            )

            // Verify raw token NEVER appears in derived cache scope key.
            val scopeA = EmbyOriginSafeHttp.authScopeKey(authA)
            assertTrue(!scopeA.contains("USER_A_TOK"), "Cache scope key must hash tokens instead of storing plaintext")

            var activeAuth: ServerAuthContext? = authA
            val handle = EmbyOriginSafeHttp.createMediaClientHandle(
                authProvider = { activeAuth },
                redirectCacheTtlMs = 60_000L,
                clockMs = { nowMs },
            )
            val streamUrl = "http://127.0.0.1:${originServer.address.port}/Videos/shared-item/stream?Static=true"

            // User A populates cache.
            handle.client.newCall(Request.Builder().url(streamUrl).build()).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("stream-user-a", resp.body?.string())
            }
            assertEquals(1, originHits)

            // User B requesting the EXACT same source URL must NOT hit User A's cached CDN link.
            activeAuth = authB
            handle.client.newCall(Request.Builder().url(streamUrl).build()).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("stream-user-b", resp.body?.string())
            }
            assertEquals(2, originHits, "Different account on same URL must re-authorize at origin")

            // Rotated/revoked token under same serverId must NOT reuse User A's cached CDN link.
            activeAuth = authRevoked
            handle.client.newCall(Request.Builder().url(streamUrl).build()).execute().use { resp ->
                assertEquals(401, resp.code)
            }
            assertEquals(3, originHits, "Revoked token must hit origin and receive 401")

            // HTTP 429 on cached CDN link must surface 429 directly without re-hitting origin.
            activeAuth = authA
            return429OnUserA = true
            handle.client.newCall(Request.Builder().url(streamUrl).build()).execute().use { resp ->
                assertEquals(429, resp.code)
            }
            assertEquals(3, originHits, "CDN 429 rate-limit must NOT trigger retry storm against origin")

            // Explicit clearRedirectCache() forces fresh origin hit.
            return429OnUserA = false
            handle.clearRedirectCache()
            handle.client.newCall(Request.Builder().url(streamUrl).build()).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("stream-user-a", resp.body?.string())
            }
            assertEquals(4, originHits, "Clearing redirect cache must force fresh origin resolution")
        } finally {
            originServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun sessionMediaClientPermanentlyFreezesBoundAuthSnapshotAcrossConcurrentSessions() {
        val seenTokens = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/Videos/m1/stream") { ex ->
                seenTokens += ex.requestHeaders.getFirst("X-Emby-Authorization").orEmpty()
                val body = "ok".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }

        try {
            val authA = ServerAuthContext(
                serverId = "emby:uA",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = server.address.port,
                authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"FROZEN_A\"",
            )
            val authB = ServerAuthContext(
                serverId = "emby:uB",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = server.address.port,
                authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"FROZEN_B\"",
            )

            // Two sessions on the same origin permanently freeze their own immutable auth snapshots (P1-03).
            val sessionA = EmbyOriginSafeHttp.createSessionMediaClientHandle(boundAuth = authA)
            val sessionB = EmbyOriginSafeHttp.createSessionMediaClientHandle(boundAuth = authB)
            val url = "http://127.0.0.1:${server.address.port}/Videos/m1/stream"

            sessionB.client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(200, it.code) }
            sessionA.client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(200, it.code) }

            assertEquals(2, seenTokens.size)
            assertTrue(seenTokens[0].contains("FROZEN_B"))
            assertTrue(seenTokens[1].contains("FROZEN_A"), "Session A request must stay permanently bound to authA")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun fnosHlsRouteAttachesTrimCookieOnOriginAndStripsOnCrossOriginRedirect() {
        val originCookie = AtomicReference<String?>("UNSET")
        val originAuthx = AtomicReference<String?>("UNSET")
        val cdnCookie = AtomicReference<String?>("UNSET")
        val cdnAuth = AtomicReference<String?>("UNSET")
        val cdnAuthx = AtomicReference<String?>("UNSET")

        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/cdn/seg001.ts") { ex ->
                cdnCookie.set(ex.requestHeaders.getFirst("Cookie"))
                cdnAuth.set(ex.requestHeaders.getFirst("Authorization"))
                cdnAuthx.set(ex.requestHeaders.getFirst("authx"))
                val body = "ts-segment".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }

        val fnosServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v/media/mg-iso/preset.m3u8") { ex ->
                originCookie.set(ex.requestHeaders.getFirst("Cookie"))
                originAuthx.set(ex.requestHeaders.getFirst("authx"))
                ex.responseHeaders.add("Location", "http://127.0.0.1:${cdnServer.address.port}/cdn/seg001.ts")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }

        try {
            val fnosCtx = ServerAuthContext(
                serverId = "fnos:hls",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = fnosServer.address.port,
                authHeaderName = "Authorization",
                authorizationHeader = "FNOS_HLS_TOKEN_123",
                secondaryHeaderName = "X-Trim-Client",
                secondaryHeaderValue = "web",
                fnosSigningSecret = "FNOS_SIGN_SECRET",
            )
            val client = EmbyOriginSafeHttp.createMediaClient { fnosCtx }
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${fnosServer.address.port}/v/media/mg-iso/preset.m3u8")
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("ts-segment", resp.body?.string())
            }

            assertEquals("Trim-MC-token=FNOS_HLS_TOKEN_123", originCookie.get())
            assertTrue(originAuthx.get().orEmpty().contains("sign="))
            assertNull(cdnCookie.get(), "Cross-origin CDN MUST NOT receive fnOS Trim-MC-token Cookie")
            assertNull(cdnAuth.get(), "Cross-origin CDN MUST NOT receive fnOS Authorization")
            assertNull(cdnAuthx.get(), "Cross-origin CDN MUST NOT receive fnOS authx")
        } finally {
            fnosServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun imageCallFactoryFreezesAuthAndProxyPerRequestWithoutCrossAccountLeakAndFailsClosedOnDeadProxy() {
        val proxyHits = AtomicInteger(0)
        val directHits = AtomicInteger(0)
        val proxySeenOriginToken = AtomicReference<String?>(null)
        val proxySeenCdnAuth = AtomicReference<String?>(null)
        val directSeenToken = AtomicReference<String?>(null)

        // Minimal local HTTP proxy handling absolute URIs for virtual host `uhd.proxy.invalid`
        // and cross-origin `cdn.proxy.invalid`.
        val proxySocket = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val proxyThread = Thread {
            while (!proxySocket.isClosed) {
                val client = try {
                    proxySocket.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    client.use { sock ->
                        val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val requestLine = reader.readLine() ?: return@Thread
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                            }
                        }
                        proxyHits.incrementAndGet()
                        val out = sock.getOutputStream()
                        val response = when {
                            requestLine.contains("http://alpha.proxy.invalid/Items/1/Images/Primary") -> {
                                proxySeenOriginToken.set(headers["x-emby-token"])
                                "HTTP/1.1 302 Found\r\nLocation: http://cdn.proxy.invalid/poster.jpg\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            }
                            requestLine.contains("http://cdn.proxy.invalid/poster.jpg") -> {
                                proxySeenCdnAuth.set(headers["x-emby-token"] ?: headers["authorization"])
                                "HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nIMG_PROXID"
                            }
                            else -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        }
                        out.write(response.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }.start()
            }
        }.apply { isDaemon = true; start() }

        val directServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/Items/2/Images/Primary") { ex ->
                directHits.incrementAndGet()
                directSeenToken.set(ex.requestHeaders.getFirst("X-Emby-Token"))
                val body = "IMG_DIRECT".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }

        try {
            val proxyUrl = "http://127.0.0.1:${proxySocket.localPort}"
            val proxiedAuth = ServerAuthContext(
                serverId = "srv:alpha",
                originScheme = "http",
                originHost = "alpha.proxy.invalid",
                originPort = 80,
                authorizationHeader = "MediaBrowser Token=\"ALPHA_TOK\"",
                secondaryHeaderName = "X-Emby-Token",
                secondaryHeaderValue = "ALPHA_TOK",
                proxyUrl = proxyUrl,
            )
            val directAuth = ServerAuthContext(
                serverId = "srv:beta",
                originScheme = "http",
                originHost = "127.0.0.1",
                originPort = directServer.address.port,
                authorizationHeader = "MediaBrowser Token=\"BETA_TOK\"",
                secondaryHeaderName = "X-Emby-Token",
                secondaryHeaderValue = "BETA_TOK",
                proxyUrl = null,
            )

            val activeAuth = AtomicReference<ServerAuthContext?>(proxiedAuth)
            val callFactory = EmbyOriginSafeHttp.createImageCallFactory { activeAuth.get() }

            // 1. Freeze request #1 while activeAuth == proxiedAuth, THEN immediately switch activeAuth to directAuth
            //    BEFORE executing call1 (simulating mid-flight account switch race P1-2).
            val call1 = callFactory.newCall(
                Request.Builder().url("http://alpha.proxy.invalid/Items/1/Images/Primary").build(),
            )
            activeAuth.set(directAuth)
            call1.execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("IMG_PROXID", resp.body?.string())
            }
            assertEquals("ALPHA_TOK", proxySeenOriginToken.get())
            assertNull(proxySeenCdnAuth.get(), "Cross-origin 302 through proxy MUST still strip auth headers")
            assertEquals(2, proxyHits.get())
            assertEquals(0, directHits.get())

            // 2. Subsequent call under directAuth goes strictly direct with BETA_TOK (0 extra proxy hits).
            val call2 = callFactory.newCall(
                Request.Builder().url("http://127.0.0.1:${directServer.address.port}/Items/2/Images/Primary").build(),
            )
            call2.execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("IMG_DIRECT", resp.body?.string())
            }
            assertEquals("BETA_TOK", directSeenToken.get())
            assertEquals(1, directHits.get())
            assertEquals(2, proxyHits.get())

            // 3. Dead proxy MUST fail closed with IOException and NEVER fall back to direct!
            val deadSock = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
            val deadPort = deadSock.localPort
            deadSock.close()
            activeAuth.set(proxiedAuth.copy(proxyUrl = "http://127.0.0.1:$deadPort"))
            val deadCall = callFactory.newCall(
                Request.Builder().url("http://alpha.proxy.invalid/Items/1/Images/Primary").build(),
            )
            var threwIo = false
            try {
                deadCall.execute().close()
            } catch (_: IOException) {
                threwIo = true
            }
            assertTrue(threwIo, "Unreachable proxy must fail closed with IOException")

            // 4. Changing proxyUrl alters authScopeKey so cached redirects never carry across proxy changes.
            assertNotEquals(
                EmbyOriginSafeHttp.authScopeKey(proxiedAuth),
                EmbyOriginSafeHttp.authScopeKey(proxiedAuth.copy(proxyUrl = null)),
            )

            // 5. Session media handle bound to a proxy still routes non-loopback via proxy AND bypasses
            //    proxy for 127.0.0.1 loopback relay handles.
            val proxiedMediaHandle = EmbyOriginSafeHttp.createSessionMediaClientHandle(proxiedAuth)
            proxiedMediaHandle.client.newCall(
                Request.Builder().url("http://alpha.proxy.invalid/Items/1/Images/Primary").build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("IMG_PROXID", resp.body?.string())
            }
            proxiedMediaHandle.client.newCall(
                Request.Builder().url("http://127.0.0.1:${directServer.address.port}/Items/2/Images/Primary").build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("IMG_DIRECT", resp.body?.string())
            }
            assertEquals(2, directHits.get(), "127.0.0.1 loopback must bypass external proxy")
        } finally {
            proxySocket.close()
            proxyThread.interrupt()
            directServer.stop(0)
        }
    }
}
