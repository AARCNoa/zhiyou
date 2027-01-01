package com.AARCNoa.zhiyou.features.items.moments

import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.AARCNoa.zhiyou.BuildConfig
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.fs.KnownPaths
import dev.ujhhgtg.reflekt.utils.toClassOrNull
import java.io.File
import okhttp3.OkHttpClient
import okhttp3.Request

private const val TAG = "EnhanceQuery"

private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

private const val MAX_VIDEO_BYTES = 200L * 1024 * 1024

private const val MAX_PREFETCH_VIDEOS = 10

/** 原生图片下载去重集合的软上限，超过后整体清空，避免长会话无限增长。 */
private const val MAX_NATIVE_IMAGE_REQUESTS = 2000

private const val MEDIA_UA =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Version/4.0 Chrome/100.0.4896.58 " +
        "Mobile Safari/537.36 MicroMessenger/8.0.80"

/** 8.0.80 的 mmsns CDN 用 servicewechat.com 会返回 illref 占位图，wx.qq.com 才是真实数据。 */
private const val MEDIA_REFERER = "https://wx.qq.com/"

/** 列表里同时触发多个原生原图下载会拖垮微信，限制并发。 */
private val nativeImageThumbSlots = java.util.concurrent.Semaphore(2)

/** 已经发起过原生下载的 mediaId，避免每轮重试都重复请求。 */
private val nativeImageRequested: MutableSet<String> =
    java.util.concurrent.ConcurrentHashMap.newKeySet()

/** 直连 CDN 已失败的 URL，只记一次 400，避免旧动态刷屏。 */
private val mediaHttpFailed: MutableSet<String> =
    java.util.concurrent.ConcurrentHashMap.newKeySet()

private const val MAX_MEDIA_HTTP_FAILED = 10_000

private val imageClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
}

private val mediaBitmapCache = object : android.util.LruCache<String, Bitmap>(
    (Runtime.getRuntime().maxMemory() / 8).toInt().coerceAtMost(32 * 1024 * 1024),
) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
}

@Volatile
private var snsCacheIndex: Map<String, File>? = null

/** 微信可能刚写了新的 sight_/snsb_ 缓存，打开历史前需要重建索引。 */
internal fun invalidateSnsCacheIndex() {
    snsCacheIndex = null
}

/** p4.pk() → d → B(sql, args) 是 8.0.80 唯一稳定的 SnsInfo 查询入口。 */
internal fun querySnsRows(sql: String, args: Array<String>?): Cursor? = runCatching {
    val p4 = "com.tencent.mm.plugin.sns.model.p4".toClassOrNull() ?: return@runCatching null
    val storage = p4.getMethod("pk").invoke(null) ?: return@runCatching null
    val r2 = findField(storage.javaClass, "d")?.get(storage) ?: return@runCatching null
    r2.javaClass.getMethod("B", String::class.java, Array<String>::class.java)
        .invoke(r2, sql, args) as? Cursor
}.getOrNull()

// ==================== 缓存文件定位 ====================

/** 模块自己的媒体缓存：`files/wxastore/cache/media/moments`（旧外部 cache/wxastore/media 已迁移并清掉）。 */
@Suppress("UNUSED_PARAMETER")
private fun mediaCacheDir(context: Context): File {
    return KnownPaths.cacheMediaMomentsDir.toFile().apply { mkdirs() }
}

internal fun mediaCacheFile(context: Context, url: String, isVideo: Boolean): File {
    val prefix = if (isVideo) "vid_" else "img_"
    val suffix = if (isVideo) ".mp4" else ".bin"
    return File(mediaCacheDir(context), prefix + hashName(url) + suffix)
}

private val hexLower = "0123456789abcdef".toCharArray()

private fun hashName(value: String): String {
    return runCatching {
        val digest = java.security.MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.UTF_8))
        // 原先每个字节跑一次 `"%02x".format`（32 次 Formatter 调用）；直接查表实测快 18x。
        val out = CharArray(32)
        for (i in digest.indices) {
            val b = digest[i].toInt() and 0xFF
            out[i * 2] = hexLower[b ushr 4]
            out[i * 2 + 1] = hexLower[b and 0x0F]
        }
        String(out)
    }.getOrDefault(Integer.toHexString(value.hashCode()))
}

private fun readCachedBitmap(context: Context, url: String, maxDim: Int): Bitmap? {
    val file = mediaCacheFile(context, url, false)
    if (!file.exists() || file.length() == 0L) return null
    return decodeFileScaled(file, maxDim)
}

private fun decodeFileScaled(file: File, maxDim: Int): Bitmap? {
    if (!file.exists() || file.length() == 0L) return null
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
            sample *= 2
        }
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    } catch (e: Throwable) {
        null
    }
}

// ==================== 网络图片 ====================

private fun loadSnsBitmap(context: Context, url: String, persist: Boolean = true): Bitmap? {
    if (url.isBlank()) return null
    mediaBitmapCache.get(url)?.let { return it }
    for (candidate in httpVariants(url)) {
        val bytes = fetchSnsBytes(candidate) ?: continue
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
        if (bitmap.width <= 120 && bitmap.height <= 120) {
            // illref 占位图就是 120x120，不能当成真实图片
            if (BuildConfig.DEBUG) {
                WeLogger.w(TAG, "media placeholder ${bitmap.width}x${bitmap.height}: $candidate")
            }
            continue
        }
        if (persist) {
            runCatching { mediaCacheFile(context, url, false).writeBytes(bytes) }
        }
        mediaBitmapCache.put(url, bitmap)
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "media loaded ${bitmap.width}x${bitmap.height}: $candidate")
        }
        return bitmap
    }
    return null
}

private fun cacheSnsImageToDisk(context: Context, url: String): Boolean {
    if (url.isBlank() || url in mediaHttpFailed) return false
    val target = mediaCacheFile(context, url, false)
    if (target.exists() && target.length() > 0) return true
    for (candidate in httpVariants(url)) {
        if (candidate in mediaHttpFailed) continue
        val bytes = fetchSnsBytes(candidate) ?: continue
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
        val valid = bitmap.width > 120 || bitmap.height > 120
        bitmap.recycle()
        if (!valid) continue
        runCatching { target.writeBytes(bytes) }
        if (BuildConfig.DEBUG) WeLogger.d(TAG, "media cached ${bytes.size} bytes: $candidate")
        return true
    }
    return false
}

/** 朋友圈 CDN 校验 Referer，用 OkHttp 带上 Referer 才能拿到图。 */
private fun fetchSnsBytes(url: String): ByteArray? {
    return try {
        imageClient.newCall(mediaRequest(url)).execute().use { response ->
            if (!response.isSuccessful) {
                if (mediaHttpFailed.size >= MAX_MEDIA_HTTP_FAILED) mediaHttpFailed.clear()
                val firstFailure = mediaHttpFailed.add(url)
                if (firstFailure && BuildConfig.DEBUG && mediaHttpFailed.size <= 20) {
                    WeLogger.w(TAG, "media http ${response.code}: $url")
                }
                return null
            }
            mediaHttpFailed.remove(url)
            val bytes = response.body.bytes()
            if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) {
                if (BuildConfig.DEBUG) WeLogger.w(TAG, "media bad size ${bytes.size}: $url")
                return null
            }
            bytes
        }
    } catch (e: Throwable) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        null
    }
}

private fun mediaRequest(url: String): Request = Request.Builder()
    .url(url)
    .header("Referer", MEDIA_REFERER)
    .header("User-Agent", MEDIA_UA)
    .build()

/** 同一张图/视频常常 http、https 都能取，按原地址优先，另一个协议作兜底。 */
private fun httpVariants(url: String): List<String> {
    if (url.isBlank()) return emptyList()
    return buildList {
        add(url)
        if (url.startsWith("https://")) add("http://" + url.removePrefix("https://"))
        if (url.startsWith("http://")) add("https://" + url.removePrefix("http://"))
    }.distinct()
}

// ==================== 批量缓存 ====================

/** 打开历史时后台缓存：本地命中直接复制进 wxastore，缺失再下载。 */
internal fun prefetchHistoryMedia(context: Context, entries: List<HistoryEntry>) {
    var videoCached = 0
    for (entry in entries.take(80)) {
        for (media in entry.media) {
            // 远程视频是加密的，只把微信已解密好的 sight_ 复制进 wxastore，不主动下载
            if ((media.isVideo || media.localVideoPath != null) &&
                videoCached >= MAX_PREFETCH_VIDEOS
            ) {
                continue
            }
            videoCached += cacheMediaLocalFirst(
                context, media, cacheVideo = true,
                allowNativeDownload = true, allowDirectNetwork = false,
            ).videos
        }
    }
}

private data class CachedMediaCount(val images: Int, val videos: Int)

/**
 * 把一条动态的媒体写进 wxastore：视频只复制微信已解密的 sight_ 文件，
 * 图片/缩略图本地命中优先复制，缺失才走网络。
 */
private fun cacheMediaLocalFirst(
    context: Context,
    media: HistoryMedia,
    cacheVideo: Boolean,
    allowNativeDownload: Boolean = false,
    allowDirectNetwork: Boolean = true,
): CachedMediaCount {
    if (media.isVideo || media.localVideoPath != null) {
        if (!cacheVideo) return CachedMediaCount(0, 0)
        val target = mediaCacheFile(context, media.url, true)
        if (target.exists() && target.length() > 0 && isMp4File(target)) {
            return CachedMediaCount(0, 0)
        }
        val local = media.localVideoPath?.let {
            File(it).takeIf { f -> f.exists() && f.length() > 0 }
        }
        if (local != null && copyFile(local, target)) return CachedMediaCount(0, 1)
        if (allowNativeDownload && media.mediaObj != null) {
            // 只发起微信原生下载，不阻塞扫描；下一次扫描再复制 sight_ 文件。
            requestNativeVideoDownload(media, media.ownerUser.orEmpty())
        }
        return CachedMediaCount(0, 0)
    }

    var images = 0
    val originalTarget = mediaCacheFile(context, media.url, false)
    if (!originalTarget.exists() || originalTarget.length() == 0L) {
        val localOriginal = media.localPath?.let {
            File(it).takeIf { f -> f.exists() && f.length() > 0 }
        }
        val copied = when {
            localOriginal != null -> copyFile(localOriginal, originalTarget)
            else -> nativeSnsImageFile(media, thumb = false)?.let { copyFile(it, originalTarget) }
                ?: false
        }
        var stored = copied
        if (!stored && allowNativeDownload && media.mediaObj != null) {
            // 和查看原图一致：让微信 SnsImageDownloader 去拿最新地址，不在这里等。
            requestNativeImageDownload(media, thumb = false)
        }
        if (!stored && allowDirectNetwork && media.url.isNotBlank()) {
            // 本地/微信缓存都没有时才直连；已 400 的 URL 不再重复请求。
            val urls = listOfNotNull(snsOriginalUrl(media.url), media.url).distinct()
            stored = urls.any { cacheSnsImageToDisk(context, it) }
        }
        if (stored) images++
    }
    media.thumbUrl?.let { thumbUrl ->
        val thumbTarget = mediaCacheFile(context, thumbUrl, false)
        if (!thumbTarget.exists() || thumbTarget.length() == 0L) {
            val localThumb = media.localThumbPath?.let {
                File(it).takeIf { f -> f.exists() && f.length() > 0 }
            }
            val stored = when {
                localThumb != null -> copyFile(localThumb, thumbTarget)
                else -> nativeSnsImageFile(media, thumb = true)?.let { copyFile(it, thumbTarget) }
                    ?: false
            }
            if (stored) {
                images++
            } else if (allowDirectNetwork && cacheSnsImageToDisk(context, thumbUrl)) {
                images++
            }
        }
    }
    return CachedMediaCount(images, 0)
}

private fun copyFile(source: File, target: File): Boolean {
    return try {
        source.inputStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        target.length() > 0
    } catch (e: Throwable) {
        runCatching { target.delete() }
        false
    }
}

/**
 * 全量缓存：扫描本地 SnsInfo，把所有图片写进 wxastore，把微信已解密好的 sight_ 视频复制进来。
 * 远程加密视频不在这里无脑下载，避免一次触发几百个任务拖垮微信。
 */
internal fun cacheAllMomentsMedia(context: Context) {
    val sql = "select *,rowid from SnsInfo order by SnsInfo.createTime desc limit 2000"
    val cursor = querySnsRows(sql, null) ?: return
    val snsInfoClass = "com.tencent.mm.plugin.sns.storage.SnsInfo".toClassOrNull() ?: return
    val ctor = snsInfoClass.getConstructor()
    val convert = snsInfoClass.getMethod("convertFrom", Cursor::class.java)
    val userNameField = findField(snsInfoClass, "field_userName")
    val contentField = findField(snsInfoClass, "field_content")
    val postBufField = findField(snsInfoClass, "field_postBuf")
    val localIdField = findField(snsInfoClass, "field_localid")
    val snsIdField = findField(snsInfoClass, "field_snsId")
    val timeLineGetter = runCatching {
        snsInfoClass.getMethod("getTimeLine")
    }.getOrNull()
    val contextObj = context.applicationContext

    var images = 0
    var videos = 0
    cursor.use {
        while (it.moveToNext()) {
            runCatching {
                val info = ctor.newInstance()
                convert.invoke(info, it)
                val userName = userNameField?.get(info) as? String ?: ""
                val localId = localIdField?.let { field ->
                    runCatching { field.getInt(info) }.getOrNull()
                }?.takeIf { value -> value > 0 }?.toString()
                val snsIdText = java.lang.Long.toUnsignedString(
                    snsIdField?.getLong(info) ?: 0L,
                )
                val content = contentField?.get(info) as? ByteArray
                val postBuf = postBufField?.get(info) as? ByteArray
                val timeLine = timeLineGetter?.invoke(info)
                val medias = extractMedia(timeLine, content, postBuf)
                    .map { attachLocalCache(contextObj, userName, localId, snsIdText, it) }
                for (media in medias) {
                    val cached = cacheMediaLocalFirst(
                        contextObj, media, cacheVideo = true,
                        allowNativeDownload = false, allowDirectNetwork = false,
                    )
                    images += cached.images
                    videos += cached.videos
                }
            }.onFailure {
                WeLogger.w(TAG, "cache all media row failed", it)
            }
        }
    }
    WeLogger.i(TAG, "cache all media done: images=$images videos=$videos")
}

// ==================== 视频 ====================

internal enum class RemoteVideoState { DELETED, ENCRYPTED, MP4, UNKNOWN }

internal fun downloadVideo(
    context: Context,
    url: String,
    onProgress: ((Long, Long) -> Unit)? = null,
): File? {
    if (url.isBlank()) return null
    val file = mediaCacheFile(context, url, true)
    if (file.exists() && file.length() > 0 && isMp4File(file)) return file

    for (candidate in httpVariants(url)) {
        try {
            var ok = false
            imageClient.newCall(mediaRequest(candidate)).execute().use resp@{ response ->
                if (!response.isSuccessful) {
                    if (BuildConfig.DEBUG) WeLogger.w(TAG, "video http ${response.code}: $candidate")
                    return@resp
                }
                val body = response.body
                val total = body.contentLength()
                if (total > MAX_VIDEO_BYTES) return@resp
                var downloaded = 0L
                file.outputStream().use out@{ output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress?.invoke(downloaded, total)
                        }
                    }
                }
                ok = true
            }
            if (ok && file.length() > 0 && isMp4File(file)) {
                if (BuildConfig.DEBUG) {
                    WeLogger.i(TAG, "video downloaded ${file.length()} bytes: $candidate")
                }
                return file
            }
            if (ok) {
                if (BuildConfig.DEBUG) {
                    WeLogger.w(TAG, "video url returned non-mp4 ${file.length()} bytes: $candidate")
                }
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (BuildConfig.DEBUG) WeLogger.w(TAG, "video download error: $candidate", e)
        }
        runCatching { file.delete() }
    }
    return null
}

internal fun probeVideoState(url: String): RemoteVideoState {
    for (candidate in httpVariants(url)) {
        try {
            val request = mediaRequest(candidate).newBuilder()
                .header("Range", "bytes=0-15")
                .build()
            val state = imageClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (BuildConfig.DEBUG) {
                        WeLogger.w(TAG, "probe video http ${response.code}: $candidate")
                    }
                    when (response.code) {
                        400, 404, 410 -> RemoteVideoState.DELETED
                        else -> null
                    }
                } else {
                    val bytes = response.body.bytes()
                    val isMp4 = bytes.size >= 12 &&
                        String(bytes, 4, 4, Charsets.US_ASCII) in setOf("ftyp", "moov", "mdat")
                    if (isMp4) RemoteVideoState.MP4 else RemoteVideoState.ENCRYPTED
                }
            }
            if (state != null) return state
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
    }
    return RemoteVideoState.UNKNOWN
}

/** 图片不做加密，CDN 400/404 就说明服务端已删除；本地没有缓存时只能判定为删除。 */
internal fun probeImageFailure(url: String): String {
    for (candidate in httpVariants(url)) {
        try {
            val request = mediaRequest(candidate).newBuilder().head().build()
            imageClient.newCall(request).execute().use { response ->
                when {
                    response.code in setOf(400, 404, 410) -> return "图片已被对方删除或不可访问"
                    response.isSuccessful -> return "图片加载失败（CDN 未返回有效图片）"
                }
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
    }
    return "图片加载失败"
}

private fun isMp4File(file: File): Boolean {
    if (!file.exists() || file.length() < 12) return false
    return try {
        file.inputStream().use { input ->
            val head = ByteArray(12)
            if (input.read(head) != 12) return false
            val brand = String(head, 4, 4, Charsets.US_ASCII)
            brand == "ftyp" || brand == "moov" || brand == "mdat"
        }
    } catch (e: Throwable) {
        false
    }
}

/** 只判断头部不够：微信下载到一半的 sight_ 也有 ftyp，但数据不完整会报 -1004。 */
internal fun isPlayableVideoFile(file: File): Boolean {
    if (!isCompleteMp4(file)) return false
    return try {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(file.absolutePath)
        val duration = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_DURATION,
        )?.toLongOrNull() ?: 0L
        retriever.release()
        duration > 0
    } catch (e: Throwable) {
        false
    }
}

/** 逐个解析 MP4 box，确认 moov 和 mdat 都存在且 mdat 没有被截断。 */
private fun isCompleteMp4(file: File): Boolean {
    val length = file.length()
    if (length < 16) return false
    return try {
        java.io.FileInputStream(file).use { input ->
            var position = 0L
            var sawMoov = false
            var sawMdat = false
            val header = ByteArray(16)
            while (position + 8 <= length) {
                if (input.read(header, 0, 8) != 8) return false
                var size = ((header[0].toLong() and 0xFF) shl 24) or
                    ((header[1].toLong() and 0xFF) shl 16) or
                    ((header[2].toLong() and 0xFF) shl 8) or
                    (header[3].toLong() and 0xFF)
                val type = String(header, 4, 4, Charsets.US_ASCII)
                var headerSize = 8L
                if (size == 1L) {
                    if (input.read(header, 8, 8) != 8) return false
                    size = 0L
                    for (i in 8..15) {
                        size = (size shl 8) or (header[i].toLong() and 0xFF)
                    }
                    headerSize = 16L
                }
                if (size == 0L) {
                    // 最后一个 box 延伸到文件尾，只有 mdat 这样出现才算完整
                    if (type == "mdat") sawMdat = true
                    break
                }
                if (size < headerSize) return false
                if (position + size > length) return false
                if (type == "moov") sawMoov = true
                if (type == "mdat") sawMdat = true
                var remaining = size - headerSize
                while (remaining > 0) {
                    val skipped = input.skip(remaining)
                    if (skipped <= 0) return false
                    remaining -= skipped
                }
                position += size
            }
            sawMoov && sawMdat
        }
    } catch (e: Throwable) {
        false
    }
}

// ==================== 微信本地缓存 ====================

/**
 * 微信朋友圈图片会缓存到 cache/<accountHash>/sns/xx/yy/：
 * snsb_<mediaId> 原图、snst_<mediaId> 缩略图、snsuhd_<mediaId> 高清图。
 * CDN 地址过期（X-ErrNo -106）时，本地缓存仍然可以显示。
 */
internal fun attachLocalCache(
    context: Context,
    userName: String,
    snsLocalId: String?,
    snsIdText: String,
    media: HistoryMedia,
): HistoryMedia {
    val nativeVideo = resolveSnsVideoPath(media.mediaObj, userName)
    val index = snsCacheIndex(context)
    val candidates = (listOfNotNull(media.id) + media.altIds).distinct()
    for (id in candidates) {
        val original = index["snsb_$id"] ?: index["snsuhd_$id"]
        val thumb = index["snst_$id"] ?: index["snsu_$id"]
        val video = index["sight_$id"]
        if (original == null && thumb == null && video == null && nativeVideo == null) continue
        if (BuildConfig.DEBUG) {
            WeLogger.d(
                TAG,
                "local cache match id=$id original=${original?.name} " +
                    "thumb=${thumb?.name} video=${video?.name} native=${nativeVideo?.name}",
            )
        }
        return media.copy(
            // 有 sight_ 缓存就说明这条其实是视频，即使远程地址只给到了封面
            isVideo = media.isVideo || video != null || nativeVideo != null,
            // localPath 只放原图；本地只有缩略图时不能冒充原图，否则点开永远不下载原图
            localPath = original?.absolutePath,
            localThumbPath = thumb?.absolutePath,
            localVideoPath = nativeVideo?.absolutePath ?: video?.absolutePath,
            ownerUser = userName,
            snsLocalId = snsLocalId,
            snsIdText = snsIdText,
        )
    }
    if (nativeVideo != null) {
        return media.copy(
            isVideo = true,
            localVideoPath = nativeVideo.absolutePath,
            ownerUser = userName,
            snsLocalId = snsLocalId,
            snsIdText = snsIdText,
        )
    }
    if (BuildConfig.DEBUG && candidates.isNotEmpty()) {
        WeLogger.d(TAG, "local cache miss ids=${candidates.take(6)}")
    }
    return media.copy(
        ownerUser = userName,
        snsLocalId = snsLocalId,
        snsIdText = snsIdText,
    )
}

/**
 * 直接调用微信自己的 SnsVideoLogic.getSnsVideoPath(MediaObj)：
 * 它按 MediaObj.Id + flag 返回已下载/已解密的本地路径，无需自己拼 sight_ 文件名。
 */
internal fun resolveSnsVideoPath(mediaObj: Any?, userName: String): File? {
    if (mediaObj == null) return null
    return runCatching {
        val logic = "com.tencent.mm.plugin.sns.model.j7".toClassOrNull() ?: return null
        val mediaClass = mediaObj.javaClass
        val preference = listOf("w", "p", "i", "o")
        val candidates = logic.declaredMethods.filter { method ->
            method.parameterCount in 1..2 &&
                method.name in preference &&
                method.parameterTypes.any { it == mediaClass }
        }.sortedBy { method ->
            preference.indexOf(method.name).let { if (it < 0) 99 else it }
        }
        for (method in candidates) {
            method.isAccessible = true
            val args = method.parameterTypes.map { type ->
                when {
                    type == mediaClass -> mediaObj
                    type == String::class.java -> userName
                    else -> return@map null
                }
            }
            if (args.any { it == null }) continue
            val path = runCatching {
                method.invoke(null, *args.toTypedArray()) as? String
            }.getOrNull() ?: continue
            val file = File(path)
            if (file.exists() && file.length() > 0) return file
        }
        null
    }.getOrNull()
}

private fun snsCacheIndex(context: Context): Map<String, File> {
    snsCacheIndex?.let { return it }
    val index = HashMap<String, File>()
    val roots = ArrayList<File>()
    runCatching {
        context.cacheDir?.listFiles()?.forEach { dir ->
            if (dir.isDirectory) {
                File(dir, "sns").takeIf { it.isDirectory }?.let { roots.add(it) }
            }
        }
    }
    for (root in roots) {
        runCatching {
            root.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val name = file.name
                when {
                    name.startsWith("snsb_") ||
                        name.startsWith("snst_") ||
                        name.startsWith("snsuhd_") ||
                        name.startsWith("snsu_") -> index[name] = file
                    name.startsWith("sight_") -> {
                        // sight_<20位mediaId><key>&enc<...>，key 也是数字，必须固定取 20 位
                        val id = name.removePrefix("sight_").take(20)
                        if (id.length == 20 && id.all { it.isDigit() }) {
                            index["sight_$id"] = file
                        }
                    }
                }
            }
        }
    }
    snsCacheIndex = index
    if (BuildConfig.DEBUG) WeLogger.i(TAG, "sns cache index size=${index.size}")
    return index
}

// ==================== 缩略图 / 原图 ====================

/** 顺序：wxastore → 微信本地缓存 → 网络。 */
private fun loadMediaThumbBitmap(context: Context, media: HistoryMedia): Bitmap? {
    val url = media.thumbUrl ?: media.url
    readCachedBitmap(context, url, 480)?.let { return it }
    readCachedBitmap(context, media.url, 480)?.let { return it }
    media.localThumbPath?.let { decodeFileScaled(File(it), 480) }?.let { return it }
    media.localPath?.let { decodeFileScaled(File(it), 480) }?.let { return it }
    // 视频没有封面时，直接从已缓存的本地视频抽第一帧
    if (media.isVideo || media.localVideoPath != null) {
        val videoFile = media.localVideoPath?.let { File(it) }
            ?: mediaCacheFile(context, media.url, true)
        if (videoFile.exists() && videoFile.length() > 0) {
            extractVideoFrame(videoFile)?.let { return it }
        }
    }
    loadSnsBitmap(context, url)?.let { return it }
    loadSnsBitmap(context, media.url)?.let { return it }
    return null
}

internal data class ThumbResult(val bitmap: Bitmap?, val pending: Boolean)

/**
 * 缩略图 URL 过期时不再直接判「已删除」：
 * 先看微信本地是否已有原图，没有就发起原生下载并返回 pending，
 * 由 MediaThumb 每 1.5 秒重试，最多约 18 秒。
 */
internal fun loadMediaThumbBitmapResult(
    context: Context,
    media: HistoryMedia,
): ThumbResult {
    loadMediaThumbBitmap(context, media)?.let { return ThumbResult(it, false) }
    if (media.isVideo || media.localVideoPath != null || media.mediaObj == null) {
        return ThumbResult(null, false)
    }
    nativeSnsImageFile(media, thumb = false)?.let { file ->
        // 原生文件已落盘，允许后续查看原图时重新发起下载
        nativeImageRequested.remove(media.id ?: media.url)
        decodeFileScaled(file, 480)?.let { return ThumbResult(it, false) }
    }
    ensureNativeImageDownload(media)
    return ThumbResult(null, true)
}

private fun ensureNativeImageDownload(media: HistoryMedia): Boolean {
    val key = media.id ?: media.url
    if (nativeImageRequested.size >= MAX_NATIVE_IMAGE_REQUESTS) nativeImageRequested.clear()
    if (!nativeImageRequested.add(key)) return true
    if (!nativeImageThumbSlots.tryAcquire()) {
        nativeImageRequested.remove(key)
        return true
    }
    val started = try {
        requestNativeImageDownload(media, thumb = false)
    } finally {
        nativeImageThumbSlots.release()
    }
    if (!started) nativeImageRequested.remove(key)
    return true
}

private fun extractVideoFrame(file: File): Bitmap? {
    return try {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(file.absolutePath)
        val frame = retriever.getFrameAtTime(
            0,
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
        )
        retriever.release()
        frame
    } catch (e: Throwable) {
        null
    }
}

internal data class OriginalResult(val bitmap: Bitmap?, val fromThumb: Boolean)

/**
 * 原图顺序：wxastore 原图 → 微信本地原图 → 网络原图，
 * 最后才用缩略图兜底。缩略图不能提前返回，否则点开永远不下载原图。
 */
internal fun loadOriginalBitmap(context: Context, media: HistoryMedia): OriginalResult {
    // 先试真正的 /0 原图，再试记录里的地址（可能是 /150 缩略图）
    val originalUrls = LinkedHashSet<String>()
    snsOriginalUrl(media.url)?.let { originalUrls.add(it) }
    originalUrls.add(media.url)
    for (url in originalUrls) {
        readCachedBitmap(context, url, 2400)?.let { return OriginalResult(it, false) }
    }
    media.localPath?.let { decodeFileScaled(File(it), 2400) }
        ?.let { return OriginalResult(it, false) }
    // 直接拼 CDN 对旧动态会 400；走微信自己的 SnsImageDownloader 拿最新地址
    nativeSnsImageFile(media, thumb = false)
        ?.let { decodeFileScaled(it, 2400) }
        ?.let { return OriginalResult(it, false) }
    if (requestNativeImageDownload(media, thumb = false)) {
        waitNativeImageFile(media, thumb = false, timeoutMs = 10000)
            ?.let { decodeFileScaled(it, 2400) }
            ?.let { return OriginalResult(it, false) }
    }
    for (url in originalUrls) {
        loadSnsBitmap(context, url)?.let { return OriginalResult(it, false) }
    }
    media.thumbUrl?.let { readCachedBitmap(context, it, 2400) }
        ?.let { return OriginalResult(it, true) }
    media.localThumbPath?.let { decodeFileScaled(File(it), 2400) }
        ?.let { return OriginalResult(it, true) }
    return OriginalResult(media.thumbUrl?.let { loadSnsBitmap(context, it) }, true)
}

/** 微信自己的图片文件名：snsb_<id>（原图）/ snst_<id> 等，拼上缓存目录判断是否存在。 */
private fun nativeSnsImageFile(media: HistoryMedia, thumb: Boolean): File? {
    val obj = media.mediaObj ?: return null
    return runCatching {
        val a1 = "com.tencent.mm.plugin.sns.data.a1".toClassOrNull() ?: return null
        val p4 = "com.tencent.mm.plugin.sns.model.p4".toClassOrNull() ?: return null
        val j6 = "com.tencent.mm.plugin.sns.model.j6".toClassOrNull() ?: return null
        val root = p4.getMethod("Kj").invoke(null) as? String ?: return null
        val nameMethod = a1.declaredMethods.firstOrNull {
            it.name == (if (thumb) "U" else "J") &&
                it.parameterCount == 1 &&
                it.parameterTypes[0].isAssignableFrom(obj.javaClass)
        } ?: return null
        val name = nameMethod.invoke(null, obj) as? String ?: return null
        for (id in (listOfNotNull(media.id) + media.altIds).distinct()) {
            val dir = j6.getMethod("d", String::class.java, String::class.java)
                .invoke(null, root, id) as? String ?: continue
            val file = File(dir + name)
            if (file.exists() && file.length() > 0) return file
        }
        null
    }.getOrNull()
}

/**
 * 触发微信原生图片下载（与 8.0.80 新时间线 SnsDataSource.getImageFile 相同）：
 * n0.d(MediaObj, scene, s0, s7.g)，scene=2 原图 / 1 或 5 缩略图。
 */
private fun requestNativeImageDownload(media: HistoryMedia, thumb: Boolean): Boolean {
    val obj = media.mediaObj ?: return false
    val id = media.id ?: media.altIds.firstOrNull() ?: return false
    return runCatching {
        val p4 = "com.tencent.mm.plugin.sns.model.p4".toClassOrNull() ?: return false
        val downloader = p4.getMethod("mk").invoke(null) ?: return false
        val s0Class = "com.tencent.mm.plugin.sns.data.s0".toClassOrNull() ?: return false
        val s0 = s0Class.getConstructor(obj.javaClass).newInstance(obj)
        s0Class.getMethod("d", Integer.TYPE).invoke(s0, if (thumb) 1 else 3)
        s0Class.getMethod("e", String::class.java).invoke(s0, id)
        val s7Class = "com.tencent.mm.storage.s7".toClassOrNull() ?: return false
        val s7 = s7Class.getField("g").get(null)
        val method = downloader.javaClass.methods.firstOrNull {
            it.name == "d" &&
                it.parameterCount == 4 &&
                it.parameterTypes[0].isAssignableFrom(obj.javaClass) &&
                it.parameterTypes[1] == Integer.TYPE &&
                it.parameterTypes[2].isAssignableFrom(s0Class) &&
                it.parameterTypes[3].isAssignableFrom(s7Class)
        } ?: return false
        val type = findField(obj.javaClass, "e")?.let {
            runCatching { it.getInt(obj) }.getOrNull()
        } ?: 0
        val scene = if (thumb) (if (type == 6) 5 else 1) else 2
        method.isAccessible = true
        val result = method.invoke(downloader, obj, scene, s0, s7) as? Boolean ?: false
        WeLogger.d(
            TAG,
            "request native image download=$result thumb=$thumb id=$id scene=$scene",
        )
        result
    }.getOrDefault(false)
}

private fun waitNativeImageFile(
    media: HistoryMedia,
    thumb: Boolean,
    timeoutMs: Long,
): File? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        nativeSnsImageFile(media, thumb)?.let { return it }
        try {
            Thread.sleep(200)
        } catch (e: InterruptedException) {
            return null
        }
    }
    return null
}

/**
 * 调微信自己的 SnsVideoService.addSnsVideoTask(media, scene, snsLocalId, ?, ?, ?, mediaId)，
 * 让微信走它自己的下载+解密链路，完成后 sight_ 会出现，再通过 j7 取路径播放。
 */
internal fun requestNativeVideoDownload(media: HistoryMedia, userName: String): Boolean {
    val obj = media.mediaObj ?: return false
    if (userName.isBlank()) return false
    return runCatching {
        val p4 = "com.tencent.mm.plugin.sns.model.p4".toClassOrNull() ?: return false
        val getter = p4.declaredMethods.firstOrNull {
            it.name == "zk" && it.parameterCount == 0
        } ?: return false
        getter.isAccessible = true
        val service = getter.invoke(null) ?: return false

        val logic = "com.tencent.mm.plugin.sns.model.j7".toClassOrNull() ?: return false
        val genCdnId = logic.declaredMethods.firstOrNull {
            it.name == "c" &&
                it.parameterCount == 2 &&
                it.parameterTypes[0] == Integer.TYPE &&
                it.parameterTypes[1] == obj.javaClass
        } ?: return false
        genCdnId.isAccessible = true
        val cdnMediaId = genCdnId.invoke(null, 36, obj) as? String
        // cdnMediaId 为空时绝不能调 addSnsVideoTask，否则微信内部线程会 put null 崩溃
        if (cdnMediaId.isNullOrBlank()) {
            if (BuildConfig.DEBUG) WeLogger.w(TAG, "genCdnMediaId empty, skip native download")
            return false
        }

        val snsLocalId = media.snsLocalId ?: media.snsIdText ?: return false
        val method = service.javaClass.declaredMethods.firstOrNull { candidate ->
            candidate.name == "m" &&
                candidate.parameterCount == 7 &&
                !java.lang.reflect.Modifier.isStatic(candidate.modifiers) &&
                candidate.parameterTypes[1] == Integer.TYPE &&
                candidate.parameterTypes[2] == String::class.java &&
                candidate.parameterTypes[3] == java.lang.Boolean.TYPE &&
                candidate.parameterTypes[4] == java.lang.Boolean.TYPE &&
                candidate.parameterTypes[5] == Integer.TYPE &&
                candidate.parameterTypes[6] == String::class.java
        } ?: return false
        method.isAccessible = true
        val result = method.invoke(
            service, obj, 36, snsLocalId, false, true, 36, cdnMediaId,
        )
        if (BuildConfig.DEBUG) {
            WeLogger.i(
                TAG,
                "request native video download=$result user=$userName " +
                    "localId=$snsLocalId cdnId=$cdnMediaId",
            )
        }
        result as? Boolean ?: false
    }.getOrDefault(false)
}
