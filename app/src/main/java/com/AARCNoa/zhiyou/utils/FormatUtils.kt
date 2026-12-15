@file:Suppress("NOTHING_TO_INLINE")

package com.AARCNoa.zhiyou.utils

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.log10
import kotlin.math.pow

fun formatBytesSize(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB")
    val digitGroups = (log10(bytes.toDouble()) / log10(1024.0)).toInt()

    // Format to 2 decimal places
    val value = bytes / 1024.0.pow(digitGroups.toDouble())
    return "%.2f %s".format(value, units[digitGroups])
}

inline fun formatEpoch(epochMs: Long, includeDate: Boolean = false): String {
    return formatEpoch(epochMs, if (includeDate) "yyyy/MM/dd HH:mm:ss" else "HH:mm:ss")
}

/**
 * `DateTimeFormatter` 缓存：`ofPattern` 每次都要编译 pattern（实测约 0.9µs/次），
 * 而消息时间、朋友圈时间等渲染路径每秒会调用数十次。pattern 都是调用点的常量，
 * 条目数有界，无需失效策略。
 */
private val formatterCache = ConcurrentHashMap<String, DateTimeFormatter>()

private fun formatterFor(pattern: String): DateTimeFormatter =
    formatterCache.computeIfAbsent(pattern) {
        DateTimeFormatter.ofPattern(it)
            .withZone(ZoneId.of("Asia/Shanghai"))
            .withLocale(Locale.CHINA)
    }

fun formatEpoch(epochMs: Long, pattern: String): String =
    formatterFor(pattern).format(Instant.ofEpochMilli(epochMs))
