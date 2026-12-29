package io.github.luissuarez.frama.platform

import io.github.luissuarez.frama.domain.ServerAuthContext
import io.github.luissuarez.frama.domain.parsePasswordlessHttpProxyUrl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Origin-bound OkHttp factory for Media3 streaming and Coil 3 image fetching across
 * Emby, Jellyfin, Plex, and fnOS (飞牛影视) servers.
 *
 * Security guarantees:
 * 1. Attaches active server auth headers ONLY when the request matches the exact active origin
 *    (scheme + host + port).
 * 2. Handles 301/302/303/307/308 redirects explicitly so cross-origin redirects to 3rd-party CDNs
 *    or cloud-drive direct links ALWAYS strip `X-Emby-Authorization`, `X-Emby-Token`, `X-Plex-Token`,
 *    `Authorization`, `authx`, `X-Trim-Client`, and `Cookie` while preserving `Range` headers for seeking.
 * 3. Allows controlled HTTPS -> HTTP downgrade ONLY for media streaming when enabled.
 */
object EmbyOriginSafeHttp {
    private const val MAX_REDIRECTS = 5
    internal const val DEFAULT_REDIRECT_CACHE_TTL_MS = 300_000L
    private const val DEFAULT_REDIRECT_CACHE_MAX_ENTRIES = 32
    // Standard fnOS web-client (`trimemedia-web`) protocol signing salt shared across open-source clients (not user credentials).
    private const val FNOS_CLIENT_VERSION = "640"
    private const val FNOS_AUTHX_PREFIX = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh"
    private const val FNOS_AUTHX_API_KEY = "16CCEB3D-AB42-077D-36A1-F355324E4237"
    private val SECURE_RANDOM = SecureRandom()
    private val SENSITIVE_HEADERS = listOf(
        "X-Emby-Authorization",
        "X-Emby-Token",
        "X-Plex-Token",
        "X-Plex-Client-Identifier",
        "Authorization",
        "authx",
        "X-Trim-Client",
        "X-Trim-Client-Version",
        "Cookie",
    )

    private val SHARED_MEDIA_BASE_CLIENT: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .proxySelector(FixedServerProxySelector(null))
            .build()
    }

    private data class FrozenRequestAuthTag(val auth: ServerAuthContext?)

    private fun isLocalLoopbackHost(host: String?): Boolean {
        val clean = host?.trim()?.trim('[', ']')?.lowercase(Locale.US) ?: return false
        return clean == "127.0.0.1" || clean == "localhost" || clean == "::1" || clean == "0:0:0:0:0:0:0:1"
    }

    /**
     * Immutable proxy selector bound to ONE fixed server proxy configuration:
     * - Local loopback (`127.0.0.1` / `localhost` / `::1`) ALWAYS bypasses proxy so local Rust
     *   media relay handles never loop back into an external proxy.
     * - `proxyUrl == null` ALWAYS returns `Proxy.NO_PROXY` (never reads system/env proxies).
     * - Non-null valid HTTP proxy ALWAYS returns `Proxy(HTTP, createUnresolved(host, port))` so
     *   target hostnames are resolved remotely by the trusted proxy.
     */
    private class FixedServerProxySelector(
        proxyUrl: String?,
        private val followSystemProxy: Boolean = false,
    ) : ProxySelector() {
        private val fixedProxy: Proxy? = if (proxyUrl.isNullOrBlank()) {
            if (followSystemProxy) null else Proxy.NO_PROXY
        } else {
            val parsed = parsePasswordlessHttpProxyUrl(proxyUrl)
                ?: throw IllegalArgumentException("Invalid Phase-1 passwordless HTTP proxy URL")
            Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(parsed.host, parsed.port))
        }

        override fun select(uri: URI?): MutableList<Proxy> {
            if (isLocalLoopbackHost(uri?.host)) {
                return mutableListOf(Proxy.NO_PROXY)
            }
            val fixed = fixedProxy
            if (fixed != null) {
                return mutableListOf(fixed)
            }
            val systemSelected = runCatching {
                ProxySelector.getDefault()?.select(uri)
            }.getOrNull()
            return if (!systemSelected.isNullOrEmpty()) {
                systemSelected.toMutableList()
            } else {
                mutableListOf(Proxy.NO_PROXY)
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    private class InvalidProxyFailClosedInterceptor(
        private val detail: String,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            throw IOException(detail)
        }
    }

    private class FailingCall(
        private val original: Request,
        private val failure: IOException,
    ) : Call {
        private val executed = AtomicBoolean(false)
        private val canceled = AtomicBoolean(false)

        override fun request(): Request = original
        override fun execute(): Response {
            check(executed.compareAndSet(false, true)) { "Already executed" }
            throw failure
        }

        override fun enqueue(responseCallback: Callback) {
            check(executed.compareAndSet(false, true)) { "Already executed" }
            responseCallback.onFailure(this, failure)
        }

        override fun cancel() {
            canceled.set(true)
        }

        override fun isExecuted(): Boolean = executed.get()
        override fun isCanceled(): Boolean = canceled.get()
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = FailingCall(original, failure)
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }

    internal fun monotonicClockMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * Derive a non-reversible cache isolation scope from [auth] so identical source URLs never share
     * cached 302 targets across different servers, profiles, users, or rotated tokens, without storing
     * raw tokens in cache keys.
     */
    internal fun authScopeKey(auth: ServerAuthContext?): String {
        if (auth == null) return "anon"
        val material = listOf(
            auth.serverId,
            auth.originScheme.lowercase(Locale.US),
            auth.originHost.lowercase(Locale.US),
            auth.originPort.toString(),
            auth.authHeaderName,
            auth.authorizationHeader,
            auth.secondaryHeaderName.orEmpty(),
            auth.secondaryHeaderValue.orEmpty(),
            auth.fnosSigningSecret.orEmpty(),
            auth.proxyUrl.orEmpty(),
        ).joinToString("\u0000")
        return "${auth.serverId}:${sha256Hex(material)}"
    }

    internal fun buildFnosAuthxHeader(
        encodedPath: String,
        sortedQueryOrBody: String = "",
        nonce: String = (100_000 + SECURE_RANDOM.nextInt(900_000)).toString(),
        timestampMs: Long = System.currentTimeMillis(),
    ): String {
        val payloadMd5 = md5Hex(sortedQueryOrBody)
        val raw = "${FNOS_AUTHX_PREFIX}_${encodedPath}_${nonce}_${timestampMs}_${payloadMd5}_$FNOS_AUTHX_API_KEY"
        val sign = md5Hex(raw)
        return "nonce=$nonce&timestamp=$timestampMs&sign=$sign"
    }

    internal fun buildSortedFnosQuery(url: HttpUrl): String {
        val names = url.queryParameterNames.sorted()
        if (names.isEmpty()) return ""
        val parts = mutableListOf<String>()
        for (name in names) {
            for (value in url.queryParameterValues(name)) {
                if (value != null && value != "undefined" && value != "null") {
                    parts += "$name=$value"
                }
            }
        }
        return parts.joinToString("&")
    }

    class MediaHttpClientHandle internal constructor(
        val client: OkHttpClient,
        private val redirectCache: RedirectTargetCache?,
    ) {
        fun clearRedirectCache() {
            redirectCache?.clear()
        }

        fun close() {
            redirectCache?.clear()
            runCatching { client.connectionPool.evictAll() }
        }
    }

    /**
     * Create a lightweight per-playback-session media client sharing the underlying OkHttp
     * ConnectionPool & Dispatcher while permanently binding an immutable [boundAuth] snapshot
     * and an isolated redirect cache to that session's MediaSource (P1-03).
     */
    fun createSessionMediaClientHandle(
        boundAuth: ServerAuthContext?,
        redirectCacheTtlMs: Long = DEFAULT_REDIRECT_CACHE_TTL_MS,
        clockMs: () -> Long = ::monotonicClockMs,
        followSystemProxy: Boolean = false,
    ): MediaHttpClientHandle {
        val redirectCache = if (redirectCacheTtlMs > 0L) {
            RedirectTargetCache(
                ttlMs = redirectCacheTtlMs,
                maxEntries = DEFAULT_REDIRECT_CACHE_MAX_ENTRIES,
                clockMs = clockMs,
            )
        } else {
            null
        }
        val rawProxy = if (followSystemProxy) null else boundAuth?.proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
        val parsedProxy = rawProxy?.let(::parsePasswordlessHttpProxyUrl)
        val builder = SHARED_MEDIA_BASE_CLIENT.newBuilder()
        if (rawProxy != null && parsedProxy == null) {
            // Strict proxy fail-closed: NEVER silently fall back to direct networking.
            builder
                .proxySelector(FixedServerProxySelector(null, followSystemProxy = false))
                .addInterceptor(InvalidProxyFailClosedInterceptor("无效的服务器 HTTP 代理配置，已中止直连"))
        } else {
            val normalizedProxy = parsedProxy?.normalizedUrl
            builder
                .proxySelector(FixedServerProxySelector(normalizedProxy, followSystemProxy = followSystemProxy))
                .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
                .addInterceptor(
                    OriginSafeRedirectInterceptor(
                        authProvider = { boundAuth },
                        allowCrossProtocolDowngrade = true,
                        redirectCache = redirectCache,
                    ),
                )
        }
        val client = builder.build()
        return MediaHttpClientHandle(client = client, redirectCache = redirectCache)
    }

    fun createMediaClient(
        authProvider: () -> ServerAuthContext?,
    ): OkHttpClient = createMediaClientHandle(
        authProvider = authProvider,
        redirectCacheTtlMs = DEFAULT_REDIRECT_CACHE_TTL_MS,
        clockMs = ::monotonicClockMs,
    ).client

    fun createMediaClientHandle(
        authProvider: () -> ServerAuthContext?,
    ): MediaHttpClientHandle = createMediaClientHandle(
        authProvider = authProvider,
        redirectCacheTtlMs = DEFAULT_REDIRECT_CACHE_TTL_MS,
        clockMs = ::monotonicClockMs,
    )

    internal fun createMediaClient(
        authProvider: () -> ServerAuthContext?,
        redirectCacheTtlMs: Long = DEFAULT_REDIRECT_CACHE_TTL_MS,
        clockMs: () -> Long = ::monotonicClockMs,
    ): OkHttpClient = createMediaClientHandle(
        authProvider = authProvider,
        redirectCacheTtlMs = redirectCacheTtlMs,
        clockMs = clockMs,
    ).client

    internal fun createMediaClientHandle(
        authProvider: () -> ServerAuthContext?,
        redirectCacheTtlMs: Long = DEFAULT_REDIRECT_CACHE_TTL_MS,
        clockMs: () -> Long = ::monotonicClockMs,
    ): MediaHttpClientHandle {
        val redirectCache = if (redirectCacheTtlMs > 0L) {
            RedirectTargetCache(
                ttlMs = redirectCacheTtlMs,
                maxEntries = DEFAULT_REDIRECT_CACHE_MAX_ENTRIES,
                clockMs = clockMs,
            )
        } else {
            null
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(
                OriginSafeRedirectInterceptor(
                    authProvider = authProvider,
                    allowCrossProtocolDowngrade = true,
                    redirectCache = redirectCache,
                ),
            )
            .build()
        return MediaHttpClientHandle(client = client, redirectCache = redirectCache)
    }

    /**
     * Create a Coil 3 `Call.Factory` that atomically freezes ONE immutable [ServerAuthContext]
     * snapshot per image request (P1-2):
     * - Reads `authProvider()` ONCE inside `newCall()`, capturing both auth headers and `proxyUrl`.
     * - Routes the request to an immutable, proxy-isolated `OkHttpClient` bucket (dedicated
     *   `ConnectionPool` + `FixedServerProxySelector`), tagging the exact frozen auth snapshot onto
     *   the `Request` so `OriginSafeRedirectInterceptor` NEVER re-reads mutable global state.
     * - Fails closed (never silently falls back to direct) when a server specifies an invalid proxy.
     */
    fun createImageCallFactory(
        followSystemProxy: Boolean = false,
        authProvider: () -> ServerAuthContext?,
    ): Call.Factory {
        val sharedDispatcher = Dispatcher().apply {
            // Respect Emby rate-limiting & protect low-RAM TVs (4-6 concurrent image requests per host).
            maxRequestsPerHost = 6
            maxRequests = 12
        }
        val clientsByProxy = object : LinkedHashMap<String, OkHttpClient>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OkHttpClient>?): Boolean =
                size > 8
        }
        val lock = Any()

        fun clientForProxy(normalizedProxy: String?): OkHttpClient {
            val key = normalizedProxy ?: if (followSystemProxy) "SYSTEM" else "DIRECT"
            synchronized(lock) {
                clientsByProxy[key]?.let { return it }
                val created = OkHttpClient.Builder()
                    .dispatcher(sharedDispatcher)
                    .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .proxySelector(FixedServerProxySelector(normalizedProxy, followSystemProxy = followSystemProxy))
                    .addInterceptor(
                        OriginSafeRedirectInterceptor(
                            authProvider = { null },
                            allowCrossProtocolDowngrade = false,
                        ),
                    )
                    .build()
                clientsByProxy[key] = created
                return created
            }
        }

        return Call.Factory { request ->
            val frozenAuth = authProvider()
            val rawProxy = if (followSystemProxy) null else frozenAuth?.proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
            val normalizedProxy = if (rawProxy != null) {
                parsePasswordlessHttpProxyUrl(rawProxy)?.normalizedUrl
                    ?: return@Factory FailingCall(
                        request,
                        IOException("无效的服务器 HTTP 代理配置，已中止图片直连"),
                    )
            } else {
                null
            }
            val taggedRequest = request.newBuilder()
                .tag(FrozenRequestAuthTag::class.java, FrozenRequestAuthTag(frozenAuth))
                .build()
            clientForProxy(normalizedProxy).newCall(taggedRequest)
        }
    }

    fun createImageClient(
        authProvider: () -> ServerAuthContext?,
    ): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            // Respect Emby rate-limiting & protect low-RAM TVs (4-6 concurrent image requests per host).
            maxRequestsPerHost = 6
            maxRequests = 12
        }
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .proxySelector(FixedServerProxySelector(null))
            .addInterceptor(
                OriginSafeRedirectInterceptor(
                    authProvider = authProvider,
                    allowCrossProtocolDowngrade = false,
                ),
            )
            .build()
    }

    internal fun matchesOrigin(url: HttpUrl, auth: ServerAuthContext): Boolean =
        url.scheme.equals(auth.originScheme, ignoreCase = true) &&
            url.host.equals(auth.originHost, ignoreCase = true) &&
            url.port == auth.originPort

    internal class RedirectTargetCache(
        private val ttlMs: Long,
        private val maxEntries: Int,
        private val clockMs: () -> Long,
    ) {
        private data class CacheKey(
            val authScope: String,
            val method: String,
            val normalizedUrl: String,
        )

        private data class Entry(
            val targetUrl: HttpUrl,
            val expiresAtMs: Long,
        )

        private val map = object : LinkedHashMap<CacheKey, Entry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, Entry>?): Boolean =
                size > maxEntries
        }

        @Synchronized
        fun get(authScope: String, method: String, sourceUrl: HttpUrl): HttpUrl? {
            val key = cacheKey(authScope, method, sourceUrl)
            val entry = map[key] ?: return null
            if (clockMs() >= entry.expiresAtMs) {
                map.remove(key)
                return null
            }
            return entry.targetUrl
        }

        @Synchronized
        fun put(authScope: String, method: String, sourceUrl: HttpUrl, targetUrl: HttpUrl) {
            val key = cacheKey(authScope, method, sourceUrl)
            map[key] = Entry(targetUrl = targetUrl, expiresAtMs = clockMs() + ttlMs)
        }

        @Synchronized
        fun invalidate(authScope: String, method: String, sourceUrl: HttpUrl) {
            map.remove(cacheKey(authScope, method, sourceUrl))
        }

        @Synchronized
        fun clear() {
            map.clear()
        }

        private fun cacheKey(authScope: String, method: String, url: HttpUrl): CacheKey =
            CacheKey(
                authScope = authScope,
                method = method.uppercase(Locale.US),
                normalizedUrl = url.newBuilder().fragment(null).build().toString(),
            )
    }

    private class OriginSafeRedirectInterceptor(
        private val authProvider: () -> ServerAuthContext?,
        private val allowCrossProtocolDowngrade: Boolean,
        private val redirectCache: RedirectTargetCache? = null,
    ) : Interceptor {

        override fun intercept(chain: Interceptor.Chain): Response {
            val originalRequest = chain.request()
            val frozenTag = originalRequest.tag(FrozenRequestAuthTag::class.java)
            val auth = if (frozenTag != null) frozenTag.auth else authProvider()
            val cacheEligible = redirectCache != null &&
                (originalRequest.method == "GET" || originalRequest.method == "HEAD")
            val authScope = if (cacheEligible) authScopeKey(auth) else ""

            if (cacheEligible) {
                val cachedTarget = redirectCache?.get(authScope, originalRequest.method, originalRequest.url)
                if (cachedTarget != null) {
                    val cachedAttempt = tryCachedTarget(chain, originalRequest, cachedTarget, auth)
                    if (cachedAttempt != null) {
                        return cachedAttempt
                    }
                    // Cached CDN link expired or failed; evict and fall through to fresh origin resolution.
                    redirectCache?.invalidate(authScope, originalRequest.method, originalRequest.url)
                }
            }

            return executeWithOriginSafeRedirects(
                chain = chain,
                initialRequest = originalRequest,
                auth = auth,
                cacheAuthScope = authScope,
                cacheMethod = originalRequest.method,
                cacheSourceUrl = if (cacheEligible) originalRequest.url else null,
            )
        }

        private fun tryCachedTarget(
            chain: Interceptor.Chain,
            originalRequest: Request,
            cachedTarget: HttpUrl,
            auth: ServerAuthContext?,
        ): Response? {
            val directBuilder = originalRequest.newBuilder().url(cachedTarget)
            if (auth == null || !matchesOrigin(cachedTarget, auth)) {
                SENSITIVE_HEADERS.forEach { directBuilder.removeHeader(it) }
            }
            val directRequest = applyOriginBoundAuth(directBuilder.build(), auth)
            val response = try {
                chain.proceed(directRequest)
            } catch (_: IOException) {
                return null
            }
            if (isCachedTargetInvalid(response.code)) {
                response.close()
                return null
            }
            return response
        }

        private fun executeWithOriginSafeRedirects(
            chain: Interceptor.Chain,
            initialRequest: Request,
            auth: ServerAuthContext?,
            cacheAuthScope: String,
            cacheMethod: String,
            cacheSourceUrl: HttpUrl?,
        ): Response {
            var currentRequest = applyOriginBoundAuth(initialRequest, auth)
            var response = chain.proceed(currentRequest)
            var redirectCount = 0

            while (isRedirectCode(response.code)) {
                val location = response.header("Location") ?: return response
                val nextUrl = currentRequest.url.resolve(location) ?: return response

                redirectCount += 1
                if (redirectCount > MAX_REDIRECTS) {
                    response.close()
                    throw IOException("Too many redirects (> $MAX_REDIRECTS)")
                }

                val isDowngrade = currentRequest.url.scheme.equals("https", ignoreCase = true) &&
                    nextUrl.scheme.equals("http", ignoreCase = true)
                if (isDowngrade && !allowCrossProtocolDowngrade) {
                    response.close()
                    throw IOException("Blocked HTTPS-to-HTTP redirect for non-media resource")
                }

                val sameAsCurrentOrigin =
                    currentRequest.url.scheme.equals(nextUrl.scheme, ignoreCase = true) &&
                        currentRequest.url.host.equals(nextUrl.host, ignoreCase = true) &&
                        currentRequest.url.port == nextUrl.port

                val nextBuilder = currentRequest.newBuilder().url(nextUrl)
                if (!sameAsCurrentOrigin) {
                    SENSITIVE_HEADERS.forEach { nextBuilder.removeHeader(it) }
                }
                if (response.code == 303 && currentRequest.method != "GET" && currentRequest.method != "HEAD") {
                    nextBuilder.method("GET", null)
                }

                response.close()
                currentRequest = applyOriginBoundAuth(nextBuilder.build(), auth)
                response = chain.proceed(currentRequest)
            }

            if (cacheSourceUrl != null && redirectCount > 0 && response.isSuccessful) {
                redirectCache?.put(cacheAuthScope, cacheMethod, cacheSourceUrl, currentRequest.url)
            }
            return response
        }

        // Deliberately exclude HTTP 429 (rate-limit) so CDN throttling never amplifies origin retries.
        private fun isCachedTargetInvalid(code: Int): Boolean =
            isRedirectCode(code) ||
                code == 400 ||
                code == 401 ||
                code == 403 ||
                code == 404 ||
                code == 410 ||
                code == 416 ||
                code >= 500

        private fun applyOriginBoundAuth(request: Request, auth: ServerAuthContext?): Request {
            val builder = request.newBuilder()
            if (auth != null && matchesOrigin(request.url, auth)) {
                val primaryName = auth.authHeaderName.trim().ifEmpty { "X-Emby-Authorization" }
                if (auth.authorizationHeader.isNotEmpty()) {
                    builder.header(primaryName, auth.authorizationHeader)
                    // Emby / Jellyfin MediaBrowser auth: send both Authorization (Jellyfin 12+)
                    // and X-Emby-Authorization (legacy Emby/Jellyfin proxies) on the same origin.
                    if (auth.authorizationHeader.startsWith("MediaBrowser ", ignoreCase = true)) {
                        if (!primaryName.equals("Authorization", ignoreCase = true)) {
                            builder.header("Authorization", auth.authorizationHeader)
                        }
                        if (!primaryName.equals("X-Emby-Authorization", ignoreCase = true)) {
                            builder.header("X-Emby-Authorization", auth.authorizationHeader)
                        }
                    }
                }
                val secName = auth.secondaryHeaderName?.trim().orEmpty()
                val secVal = auth.secondaryHeaderValue.orEmpty()
                if (secName.isNotEmpty() && secVal.isNotEmpty()) {
                    builder.header(secName, secVal)
                }
                val fnosSecret = auth.fnosSigningSecret?.takeIf { it.isNotEmpty() }
                if (fnosSecret != null) {
                    builder.header("X-Trim-Client-Version", FNOS_CLIENT_VERSION)
                    builder.header(
                        "authx",
                        buildFnosAuthxHeader(
                            encodedPath = request.url.encodedPath,
                            sortedQueryOrBody = buildSortedFnosQuery(request.url),
                        ),
                    )
                    // fnOS HLS transcode / remux routes (`/v/media/.../preset.m3u8`) often verify Trim-MC-token Cookie
                    // on the same origin; Cookie is strictly stripped in SENSITIVE_HEADERS on cross-origin redirects.
                    if (request.url.encodedPath.startsWith("/v/media/") && auth.authorizationHeader.isNotEmpty()) {
                        builder.header("Cookie", "Trim-MC-token=${auth.authorizationHeader}")
                    }
                }
                return builder.build()
            }
            SENSITIVE_HEADERS.filterNot { it == "Cookie" }.forEach { builder.removeHeader(it) }
            return builder.build()
        }

        private fun isRedirectCode(code: Int): Boolean =
            code == 301 || code == 302 || code == 303 || code == 307 || code == 308
    }
}
