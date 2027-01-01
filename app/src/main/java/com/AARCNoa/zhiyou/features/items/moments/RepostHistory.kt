package com.AARCNoa.zhiyou.features.items.moments

import android.os.SystemClock
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.utils.WeLogger

/**
 * 朋友圈转发去重记录：手动「一键转发」与「自动转发」共用一份。
 *
 * 同一条源动态只该产生一条转发 —— 两条路径互不知情时会各发一次（用户看到的就是「发了两次」）；
 * 同一条路径被多个菜单锚点触发、或连点，也会重复。
 * 身份用源动态的 snsTableId：commit 返回的 localId 每次都新生成，不能当身份。
 *
 * 落盘键沿用自动转发原来的键，升级后已记录的动态继续有效；上限 1000 条，超出丢最旧的。
 */
object RepostHistory {

    private const val TAG = "RepostHistory"
    private const val MAX_RECORDS = 1000

    /** 短窗去重：同一条源动态的连续触发（多锚点 / 连点 / 重试）只放行一次。 */
    private const val RECENT_WINDOW_MS = 30_000L

    private var forwardedIds by WePrefs.prefOption("moments_auto_forward_forwarded_ids", emptySet())

    private val recentLock = Any()
    private val recentAt = HashMap<String, Long>()

    /** 这条源动态是否已经转发过（手动或自动）。 */
    fun contains(snsTableId: String): Boolean = snsTableId.isNotEmpty() && snsTableId in forwardedIds

    @Synchronized
    fun mark(snsTableId: String) {
        if (snsTableId.isEmpty() || snsTableId in forwardedIds) return
        val updated = LinkedHashSet(forwardedIds)
        updated.add(snsTableId)
        val iterator = updated.iterator()
        while (updated.size > MAX_RECORDS && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
        forwardedIds = updated
    }

    /**
     * 占位：同一条源动态在 [windowMs] 内只放行一次。
     * 返回 false 表示这次触发是重复的，调用方应直接跳过（按「已发送」处理）。
     */
    fun claim(snsTableId: String, windowMs: Long = RECENT_WINDOW_MS): Boolean {
        if (snsTableId.isEmpty()) return true
        val now = SystemClock.uptimeMillis()
        val duplicate = synchronized(recentLock) {
            val last = recentAt[snsTableId]
            val dup = last != null && now - last in 0 until windowMs
            if (!dup) {
                recentAt[snsTableId] = now
                if (recentAt.size > 200) {
                    recentAt.entries.minByOrNull { it.value }?.let { recentAt.remove(it.key) }
                }
            }
            dup
        }
        if (duplicate) WeLogger.d(TAG, "duplicate repost trigger ignored, sns=$snsTableId")
        return !duplicate
    }
}
