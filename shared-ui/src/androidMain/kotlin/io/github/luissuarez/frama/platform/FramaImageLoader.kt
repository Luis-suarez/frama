package io.github.luissuarez.frama.platform

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.session.CacheBitmapLoader
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.toBitmap
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import io.github.luissuarez.frama.domain.ServerAuthContext
import io.github.luissuarez.frama.player.resolveImageMemoryCacheBytes
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-scoped Coil 3 ImageLoader tuned for low-RAM TVs (Sony 75X9500H 3GB / TCL 85T7K 4GB):
 * - Memory cache capped at 12% / max 32 MB (32-bit/low-RAM) or 15% / max 48 MB (64-bit), preventing
 *   poster cache expansion when `android:largeHeap="true"` is enabled for 4K video buffering
 * - RGB_565 decoding enabled on 32-bit/low-RAM devices to halve bitmap heap pressure
 * - Disk cache capped at 150 MB
 * - Origin-safe OkHttp client (<= 6 concurrent per host, cross-origin redirect strips auth headers)
 * - Cache key scoped by active serverId to avoid cross-account cache pollution
 */
object FramaImageLoader {
    private const val DISK_CACHE_MAX_BYTES = 150L * 1024L * 1024L

    private val activeAuthRef = AtomicReference<ServerAuthContext?>(null)

    @Volatile
    private var singleton: ImageLoader? = null

    private val mediaSessionBitmapLoaders = ConcurrentHashMap<Boolean, BitmapLoader>()
    private val mediaArtCacheExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "frama-media-art-cache").apply { isDaemon = true }
    }

    fun updateActiveAuthContext(auth: ServerAuthContext?) {
        activeAuthRef.set(auth)
    }

    fun currentAuthContext(): ServerAuthContext? = activeAuthRef.get()

    /**
     * MediaSession artwork loader backed by Coil's 150 MB disk/memory cache (for offline lockscreen
     * artwork) + [EmbyOriginSafeHttp] (for online authenticated fetches with same-origin headers
     * `X-Emby-Token`, `X-Plex-Token`, fnOS `authx`, zero local `file://`/`content://` exposure).
     */
    @OptIn(UnstableApi::class)
    fun createAuthenticatedMediaSessionBitmapLoader(
        context: Context,
        followSystemProxy: Boolean = false,
    ): BitmapLoader {
        val appContext = context.applicationContext
        return mediaSessionBitmapLoaders.computeIfAbsent(followSystemProxy) { followProxy ->
            val imageCallFactory = EmbyOriginSafeHttp.createImageCallFactory(
                followSystemProxy = followProxy,
            ) { activeAuthRef.get() }
            val upstreamFactory = OkHttpDataSource.Factory(imageCallFactory)
            val executor = requireNotNull(DataSourceBitmapLoader.DEFAULT_EXECUTOR_SERVICE.get())
            val networkDelegate = CacheBitmapLoader(DataSourceBitmapLoader(executor, upstreamFactory))
            object : BitmapLoader {
                override fun supportsMimeType(mimeType: String): Boolean =
                    networkDelegate.supportsMimeType(mimeType)

                override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
                    networkDelegate.decodeBitmap(data)

                override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
                    val scheme = uri.scheme
                    if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
                        return SettableFuture.create<Bitmap>().apply {
                            setException(IllegalArgumentException("Unsupported MediaSession artwork URI scheme"))
                        }
                    }
                    val resultFuture = SettableFuture.create<Bitmap>()
                    mediaArtCacheExecutor.execute {
                        val cachedBitmap = runCatching {
                            val loader = getOrCreate(appContext, followProxy)
                            val req = ImageRequest.Builder(appContext)
                                .data(uri.toString())
                                .networkCachePolicy(CachePolicy.DISABLED)
                                .build()
                            val res = runBlocking { loader.execute(req) }
                            (res as? SuccessResult)?.image?.toBitmap()
                        }.getOrNull()
                        if (cachedBitmap != null) {
                            resultFuture.set(cachedBitmap)
                        } else {
                            resultFuture.setFuture(networkDelegate.loadBitmap(uri))
                        }
                    }
                    return resultFuture
                }
            }
        }
    }

    fun install(context: Context, followSystemProxy: Boolean = false) {
        val appContext = context.applicationContext
        SingletonImageLoader.setSafe { getOrCreate(appContext, followSystemProxy) }
    }

    fun getOrCreate(context: Context, followSystemProxy: Boolean = false): ImageLoader {
        singleton?.let { return it }
        return synchronized(this) {
            singleton?.let { return it }
            val appContext = context.applicationContext
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val lowRamMode = (am?.isLowRamDevice == true) || !Process.is64Bit()
            val maxMemoryCacheBytes = resolveImageMemoryCacheBytes(
                maxHeapBytes = Runtime.getRuntime().maxMemory(),
                lowRamMode = lowRamMode,
            )
            val imageCallFactory = EmbyOriginSafeHttp.createImageCallFactory(
                followSystemProxy = followSystemProxy,
            ) { activeAuthRef.get() }
            ImageLoader.Builder(appContext)
                .components {
                    add(OkHttpNetworkFetcherFactory(callFactory = { imageCallFactory }))
                    add(ServerScopedUrlKeyer { activeAuthRef.get() })
                }
                .memoryCache {
                    MemoryCache.Builder()
                        .maxSizeBytes(maxMemoryCacheBytes)
                        .build()
                }
                .diskCache {
                    DiskCache.Builder()
                        .directory(appContext.cacheDir.resolve("frama_image_cache"))
                        .maxSizeBytes(DISK_CACHE_MAX_BYTES)
                        .build()
                }
                .allowRgb565(lowRamMode)
                .crossfade(false)
                .build()
                .also { singleton = it }
        }
    }

    private class ServerScopedUrlKeyer(
        private val authProvider: () -> ServerAuthContext?,
    ) : Keyer<String> {
        override fun key(data: String, options: Options): String {
            val auth = authProvider()
            val serverId = auth?.serverId ?: "anon"
            val proxyScope = auth?.proxyUrl ?: "direct"
            return "$serverId::$proxyScope::$data"
        }
    }
}
