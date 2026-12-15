package com.AARCNoa.zhiyou.features.items.moments

import java.lang.reflect.Field
import java.util.Locale

/** 一条可展示的朋友圈媒体：原始地址、缩略图，以及微信本地缓存的命中结果。 */
internal data class HistoryMedia(
    val url: String,
    val thumbUrl: String?,
    val isVideo: Boolean,
    val id: String? = null,
    val altIds: List<String> = emptyList(),
    val localPath: String? = null,
    val localThumbPath: String? = null,
    val localVideoPath: String? = null,
    val mediaObj: Any? = null,
    val ownerUser: String? = null,
    val snsLocalId: String? = null,
    val snsIdText: String? = null,
)

/** 历史列表/万年历共用的一条动态。 */
internal data class HistoryEntry(
    val snsId: Long,
    val userName: String,
    val createTime: Int,
    val text: String,
    val media: List<HistoryMedia>,
)

/** 从 TimeLineObject 里解析出的原始媒体项，字段名对应 8.0.80 的 le5.ds4。 */
private data class RawMedia(
    val urls: List<String>,
    val type: Int,
    val id: String?,
    val ids: List<String>,
    val obj: Any,
    /** le5.ds4.g = url（原图/视频地址） */
    val url: String? = null,
    /** le5.ds4.i = thumb（缩略图地址） */
    val thumb: String? = null,
    /** le5.ds4.p1 = uhd（超清原图） */
    val uhd: String? = null,
    /** le5.ds4.L1 = hd（高清图） */
    val hd: String? = null,
)

// ==================== 媒体解析 ====================

internal fun extractMedia(
    timeLine: Any?,
    content: ByteArray?,
    postBuf: ByteArray?,
): List<HistoryMedia> {
    // ContentObj 是微信信息流/查看器实际使用的数据，字段最全；
    // content XML 可能是简化/旧格式，<url> 不一定是最新的原图地址。
    parseMediaFromContentObj(timeLine).takeIf { it.isNotEmpty() }?.let { return it }
    parseMediaFromXml(content).takeIf { it.isNotEmpty() }?.let { return it }
    parseMediaFromBuf(postBuf).takeIf { it.isNotEmpty() }?.let { return it }
    val img = extractFirstImage(content) ?: return emptyList()
    return listOf(HistoryMedia(normalizeUrl(img), null, false))
}

/** SnsInfo.content 本身是 XML，优先从 <mediaList><media> 里解析原图/视频。 */
private fun parseMediaFromXml(content: ByteArray?): List<HistoryMedia> {
    if (content == null || content.isEmpty()) return emptyList()
    val xml = runCatching { String(content, Charsets.UTF_8) }.getOrDefault("")
    val result = ArrayList<HistoryMedia>()
    Regex("<media>(.*?)</media>", RegexOption.DOT_MATCHES_ALL)
        .findAll(xml)
        .forEach { match ->
            val body = match.groupValues[1]
            val type = xmlTagInt(body, "type")
            val duration = xmlTagInt(body, "videoDuration", "videoduration", "duration")
            val url = normalizeUrl(xmlTag(body, "url"))
            val thumb = normalizeUrl(xmlTag(body, "thumb", "thumbUrl", "thumburl"))
            val realUrl = url.ifBlank { thumb }
            if (realUrl.isBlank() || !isLoadableMediaUrl(realUrl)) return@forEach
            result.add(
                HistoryMedia(
                    url = realUrl,
                    thumbUrl = if (thumb.isBlank() || thumb == realUrl) null else thumb,
                    isVideo = duration > 0 || looksLikeVideoDownload(realUrl) ||
                        (type == 2 && isVideoUrl(realUrl)),
                ),
            )
        }
    if (result.isEmpty()) {
        Regex("<img[^>]+src=\"([^\"]+)\"", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)
            .forEach { match ->
                val url = normalizeUrl(match.groupValues[1])
                if (url.startsWith("http") && isLoadableMediaUrl(url)) {
                    result.add(HistoryMedia(url, null, false))
                }
            }
    }
    return result.distinctBy { it.url }.take(9)
}

private fun mediaObjString(item: Any, fieldName: String): String? =
    findField(item.javaClass, fieldName)?.let {
        runCatching { it.get(item) as? String }.getOrNull()
    }?.takeIf { it.isNotBlank() }

/** TimeLineObject 里的 MediaList（8.0.80 为 le5.na0.h，元素 le5.ds4）。 */
private fun parseMediaFromContentObj(timeLine: Any?): List<HistoryMedia> {
    if (timeLine == null) return emptyList()
    val mediaList = findMediaListIn(timeLine, 0, identitySet()) ?: return emptyList()
    val raws = ArrayList<RawMedia>()
    for (item in mediaList) {
        // 8.0.80 的 MediaObj 字段：g=url（原图/视频） i=thumb（缩略图）
        // p1=uhd（超清） L1=hd（高清）
        val explicitUrl = mediaObjString(item, "g")
        val explicitThumb = mediaObjString(item, "i")
        val explicitUhd = mediaObjString(item, "p1")
        val explicitHd = mediaObjString(item, "L1")
        val urls = (
            collectHttpUrls(item) +
                listOfNotNull(explicitUrl, explicitThumb, explicitUhd, explicitHd)
            )
            .map { normalizeUrl(it) }
            .filter { isLoadableMediaUrl(it) }
            .distinct()
        if (urls.isEmpty()) continue
        val type = findField(item.javaClass, "e")?.let {
            runCatching { it.getInt(item) }.getOrNull()
        } ?: 0
        // le5.ds4.d 是 MediaObj.Id，本地缓存文件名就是 snsb_<id> / snst_<id> / sight_<id>
        val ids = collectMediaIds(item)
        val id = findField(item.javaClass, "d")?.let {
            runCatching { it.get(item) as? String }.getOrNull()
        }?.takeIf { it.isNotBlank() } ?: ids.firstOrNull()
        raws.add(
            RawMedia(
                urls, type, id, ids, item,
                explicitUrl, explicitThumb, explicitUhd, explicitHd,
            ),
        )
    }
    if (raws.isEmpty()) return emptyList()

    val allUrls = raws.flatMap { it.urls }.distinct()
    val videoUrls = allUrls.filter { looksLikeVideoDownload(it) }
    val imageUrls = allUrls.filterNot { looksLikeVideoDownload(it) }
    val result = ArrayList<HistoryMedia>()

    if (videoUrls.isNotEmpty()) {
        // 视频的朋友圈 MediaList 常常是「封面图 + 视频文件」两项，合并成一张视频卡片
        val videoRaw = raws.firstOrNull { raw -> raw.urls.any { looksLikeVideoDownload(it) } }
        val videoUrl = listOfNotNull(videoRaw?.url, videoRaw?.uhd, videoRaw?.hd)
            .firstOrNull { looksLikeVideoDownload(it) }
            ?: videoUrls.first()
        val thumb = raws.asSequence().mapNotNull { it.thumb }.firstOrNull()
            ?: imageUrls.firstOrNull()
        result.add(
            HistoryMedia(
                videoUrl, thumb, true,
                id = videoRaw?.id, altIds = videoRaw?.ids.orEmpty(),
                mediaObj = videoRaw?.obj,
            ),
        )
        videoUrls.drop(1).take(2).forEach {
            result.add(
                HistoryMedia(
                    it, null, true,
                    id = videoRaw?.id, altIds = videoRaw?.ids.orEmpty(),
                    mediaObj = videoRaw?.obj,
                ),
            )
        }
    } else {
        // 纯图片：缩略图用 i，原图优先 g，其次 uhd/hd/缩略图
        for (raw in raws) {
            val candidates = listOfNotNull(raw.url, raw.uhd, raw.hd, raw.thumb)
            val picked = candidates.firstOrNull { isSnsImageCdn(it) }
                ?: candidates.firstOrNull()
                ?: raw.urls.firstOrNull()
                ?: continue
            // i/thumb 常见是 .../150，原图要换成 .../0
            val original = snsOriginalUrl(picked) ?: picked
            val thumb = raw.thumb?.takeIf { it != original }
                ?: raw.urls.firstOrNull {
                    it != original && it != raw.url && it != raw.uhd && it != raw.hd
                }
            result.add(
                HistoryMedia(
                    original, thumb, false,
                    id = raw.id, altIds = raw.ids, mediaObj = raw.obj,
                ),
            )
        }
    }
    return result.distinctBy { it.url }.take(9)
}

/** 兜底：postBuf 是 protobuf 二进制，直接扫其中的 http 链接。 */
private fun parseMediaFromBuf(buf: ByteArray?): List<HistoryMedia> {
    val urls = collectBufUrls(buf)
        .map { normalizeUrl(it) }
        .filter { isLoadableMediaUrl(it) }
    if (urls.isEmpty()) return emptyList()
    val videos = urls.filter { looksLikeVideoDownload(it) }
    val images = urls.filterNot { looksLikeVideoDownload(it) }
    val result = ArrayList<HistoryMedia>()
    if (videos.isNotEmpty()) {
        videos.take(2).forEachIndexed { index, video ->
            result.add(HistoryMedia(video, if (index == 0) images.firstOrNull() else null, true))
        }
    } else {
        images.take(3).forEach { result.add(HistoryMedia(it, null, false)) }
    }
    return result
}

/** 深度遍历 TimeLineObject，找到第一份「元素带图片/视频地址」的列表。 */
private fun findMediaListIn(node: Any?, depth: Int, seen: MutableSet<Any>): List<Any>? {
    if (node == null || depth > 5 || !seen.add(node)) return null
    if (node is String || node is Number || node is Boolean || node is Collection<*>) return null
    val cls = node.javaClass
    if (cls.isPrimitive || cls.name.startsWith("java.") || cls.name.startsWith("kotlin.")) return null
    var clazz: Class<*>? = cls
    while (clazz != null && clazz != Any::class.java) {
        // 8.0.80 里 MediaList 固定是 le5.na0.h，优先它，避免先撞上评论/广告等列表
        val fields = clazz.declaredFields.sortedBy { if (it.name == "h") 0 else 1 }
        for (field in fields) {
            if (field.isSynthetic) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(node)
            }.getOrNull() ?: continue
            if (value is List<*>) {
                val items = value.filterNotNull()
                if (items.isEmpty()) continue
                val first = items.first()
                val elemName = first.javaClass.name
                val looksMedia = elemName.contains("Media", ignoreCase = true) ||
                    elemName.contains("Img", ignoreCase = true) ||
                    (
                        !elemName.contains("Comment", ignoreCase = true) &&
                            !elemName.contains("User", ignoreCase = true) &&
                            collectHttpUrls(first).isNotEmpty()
                        )
                if (looksMedia) return items
            } else if (!field.type.isPrimitive &&
                !field.type.name.startsWith("java.") &&
                !field.type.name.startsWith("android.") &&
                !field.type.name.startsWith("kotlin.")
            ) {
                findMediaListIn(value, depth + 1, seen)?.let { return it }
            }
        }
        clazz = clazz.superclass
    }
    return null
}

// ==================== 反射与文本工具 ====================

/** 沿父类链找字段，避免微信不同版本的字段落在不同层级。 */
internal fun findField(clazz: Class<*>, name: String): Field? {
    var current: Class<*>? = clazz
    while (current != null) {
        val cls = current
        runCatching {
            cls.getDeclaredField(name).apply { isAccessible = true }
        }.getOrNull()?.let { return it }
        current = cls.superclass
    }
    return null
}

/** 在 ContentObj 里找正文：先取已知字段，再扫描所有 String 字段挑最长的一段正文。 */
internal fun extractContentObjText(contentObj: Any?): String {
    if (contentObj == null) return ""
    val candidates = ArrayList<String>()
    for (name in listOf("description", "Description", "title", "Title", "content", "Content")) {
        val value = findField(contentObj.javaClass, name)?.get(contentObj) as? String
        if (!value.isNullOrBlank()) candidates.add(value)
    }
    var clazz: Class<*>? = contentObj.javaClass
    while (clazz != null && clazz != Any::class.java) {
        for (field in clazz.declaredFields) {
            if (field.type != String::class.java) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(contentObj) as? String
            }.getOrNull() ?: continue
            candidates.add(value)
        }
        clazz = clazz.superclass
    }
    return candidates
        .map { it.trim() }
        .filter {
            it.isNotBlank() &&
                !it.startsWith("http") &&
                !it.startsWith("<?xml") &&
                !it.startsWith("<")
        }
        .maxByOrNull { it.length }
        .orEmpty()
}

private fun identitySet(): MutableSet<Any> =
    java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())

private fun collectHttpUrls(item: Any): List<String> {
    val seen = identitySet()
    return collectHttpUrls(item, 3, seen)
}

private fun collectHttpUrls(obj: Any, depth: Int, seen: MutableSet<Any>): List<String> {
    if (depth < 0 || !seen.add(obj)) return emptyList()
    val out = ArrayList<String>()
    var clazz: Class<*>? = obj.javaClass
    while (clazz != null && clazz != Any::class.java) {
        for (field in clazz.declaredFields) {
            if (field.isSynthetic) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(obj)
            }.getOrNull() ?: continue
            when {
                value is String -> if (value.startsWith("http")) out.add(decodeXml(value))
                value is List<*> -> {
                    for (element in value) {
                        if (element is String && element.startsWith("http")) {
                            out.add(decodeXml(element))
                        }
                    }
                }
                depth > 0 &&
                    !field.type.isPrimitive &&
                    !field.type.name.startsWith("java.") &&
                    !field.type.name.startsWith("android.") &&
                    !field.type.name.startsWith("kotlin.") ->
                    out.addAll(collectHttpUrls(value, depth - 1, seen))
            }
        }
        clazz = clazz.superclass
    }
    return out
}

/** MediaObj 里可能是 Id 的纯数字字符串；不同版本字段名会变，全部收下逐个匹配缓存。 */
private fun collectMediaIds(item: Any): List<String> {
    val out = LinkedHashSet<String>()
    collectMediaIds(item, 2, identitySet(), out)
    return out.toList()
}

/** 15~25 位纯数字。原先每个字符串字段都 `matches(Regex("\\d{15,25}"))`（每次编译 + 匹配），实测 12x。 */
private fun isNumericMediaId(value: String): Boolean {
    if (value.length !in 15..25) return false
    for (i in value.indices) {
        val c = value[i]
        if (c < '0' || c > '9') return false
    }
    return true
}

private fun collectMediaIds(
    obj: Any,
    depth: Int,
    seen: MutableSet<Any>,
    out: MutableSet<String>,
) {
    if (depth < 0 || !seen.add(obj)) return
    if (obj is String || obj is Number || obj is Boolean || obj is Collection<*>) return
    val clazz = obj.javaClass
    if (clazz.isPrimitive || clazz.name.startsWith("java.") || clazz.name.startsWith("kotlin.")) return
    var current: Class<*>? = clazz
    while (current != null && current != Any::class.java) {
        for (field in current.declaredFields) {
            if (field.isSynthetic) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(obj)
            }.getOrNull() ?: continue
            when {
                value is String -> if (isNumericMediaId(value)) out.add(value)
                depth > 0 &&
                    !field.type.isPrimitive &&
                    !field.type.name.startsWith("java.") &&
                    !field.type.name.startsWith("android.") &&
                    !field.type.name.startsWith("kotlin.") ->
                    collectMediaIds(value, depth - 1, seen, out)
            }
        }
        current = current.superclass
    }
}

private fun collectBufUrls(buf: ByteArray?): List<String> {
    if (buf == null || buf.isEmpty()) return emptyList()
    val raw = runCatching { String(buf, Charsets.UTF_8) }.getOrDefault("")
    return Regex("https?://[A-Za-z0-9./_\\-?=&%:]+")
        .findAll(raw)
        .map { it.value.replace("\\/", "/") }
        .distinct()
        .filter { it.length > 12 }
        .toList()
}

private fun isVideoUrl(url: String): Boolean {
    val lower = url.lowercase(Locale.ROOT)
    return lower.contains(".mp4") ||
        lower.contains("wx_fmt=mp4") ||
        lower.contains("/video/") ||
        lower.contains("snsvideodownload") ||
        lower.contains("sight") ||
        lower.contains("videoplay") ||
        lower.contains("video_")
}

/**
 * snsvideodownload 地址不一定是视频：dotrans=0 / 无 dur 的会返回 jpg 封面。
 * 只有带 dur= 或 dotrans=10 的才是可播放的 mp4。
 */
private fun looksLikeVideoDownload(url: String): Boolean {
    if (!isVideoUrl(url)) return false
    val lower = url.lowercase(Locale.ROOT)
    return lower.contains("dur=") || lower.contains("dotrans=10") || lower.contains(".mp4")
}

/** 朋友圈图片/视频都走 mmsns CDN；g 字段对链接类动态可能是网页地址，不能当图片。 */
private fun isSnsImageCdn(url: String): Boolean =
    url.contains("qpic.cn") || url.contains("/mmsns/")

/**
 * mmsns CDN 的缩略图是 .../<hash>/150，原图是 .../<hash>/0。
 * 很多旧动态 g 为空、i 只有 /150，微信查看器会把末尾尺寸换成 /0 再请求。
 */
internal fun snsOriginalUrl(url: String): String? {
    if (!isSnsImageCdn(url)) return null
    val match = Regex("^(.*/)(\\d{2,4})(\\?.*)?$").find(url) ?: return null
    if (match.groupValues[2] == "0") return null
    return match.groupValues[1] + "0" + match.groupValues[3]
}

private fun isLoadableMediaUrl(url: String): Boolean {
    val lower = url.lowercase(Locale.ROOT)
    if (lower.contains("headimg") || lower.contains("qlogo") || lower.contains("avatar")) {
        return false
    }
    if (lower.contains("wxappthumb")) return false
    return true
}

private fun normalizeUrl(url: String): String {
    var value = decodeXml(url)
    if (value.startsWith("//")) value = "https:$value"
    if (value.startsWith("http://")) value = "https://" + value.removePrefix("http://")
    return value
}

private fun xmlTag(body: String, vararg names: String): String {
    for (name in names) {
        val match = Regex(
            "<$name[^>]*>(.*?)</$name>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        ).find(body) ?: continue
        val value = decodeXml(match.groupValues[1])
        if (value.isNotEmpty()) return value
    }
    return ""
}

private fun xmlTagInt(body: String, vararg names: String): Int =
    xmlTag(body, *names).toIntOrNull() ?: 0

private fun decodeXml(raw: String): String = raw
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&apos;", "'")
    .replace("&amp;", "&")
    .replace("\\/", "/")
    .trim()

internal fun extractText(content: ByteArray?): String {
    if (content == null || content.isEmpty()) return ""
    val xml = runCatching { String(content, Charsets.UTF_8) }.getOrDefault("")
    val raw = Regex("<contentDesc>(.*?)</contentDesc>", RegexOption.DOT_MATCHES_ALL)
        .find(xml)?.groupValues?.getOrNull(1)
        ?: Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.getOrNull(1)
        ?: return ""
    return raw
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .trim()
}

private fun extractFirstImage(content: ByteArray?): String? {
    if (content == null || content.isEmpty()) return null
    val xml = runCatching { String(content, Charsets.UTF_8) }.getOrDefault("")
    return Regex("<img[^>]+src=\"([^\"]+)\"", RegexOption.DOT_MATCHES_ALL)
        .find(xml)?.groupValues?.getOrNull(1)
        ?.replace("&amp;", "&")
}

/** postBuf 是二进制 protobuf，直接按 UTF-8 切出可打印片段，取最长的一段作为正文兜底。 */
internal fun extractBufText(buf: ByteArray?): String {
    if (buf == null || buf.isEmpty()) return ""
    val raw = runCatching { String(buf, Charsets.UTF_8) }.getOrDefault("")
    return raw
        .split(Regex("[\\x00-\\x1F\\x7F]+"))
        .map { it.trim() }
        .filter {
            it.length >= 2 &&
                it.any { ch -> ch.code in 0x4E00..0x9FFF || ch.isLetter() } &&
                !it.startsWith("http") &&
                !it.startsWith("<?xml") &&
                !it.startsWith("<")
        }
        .maxByOrNull { it.length }
        .orEmpty()
}
