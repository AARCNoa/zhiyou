package com.AARCNoa.zhiyou.features.items.contacts.hidecontacts

import com.AARCNoa.zhiyou.constants.Preferences
import com.AARCNoa.zhiyou.features.api.core.WeConversationApi
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.features.items.contacts.HideContacts
import com.AARCNoa.zhiyou.preferences.WePrefs

/**
 * 隐藏联系人的各个「隐藏面」。
 *
 * 每个面是一个独立开关（[SwitchFeature]），开关状态就是面是否生效的唯一依据；真正的 Hook
 * 由 [HideContacts] 统一安装一次，各 Hook 内部用 [HideContacts.surfaceOn] 按面判断——
 * 这样多个开关共用一份 Hook，不会出现「同一个 Hook 被装两遍」的问题。
 *
 * 默认全部关闭：新用户安装后不应有任何功能自动生效。
 * 从旧版本升级、且已有隐藏名单的用户，由 [HiddenContactSurfaceMigration] 一次性写回旧默认值，
 * 保持升级前后的隐藏行为不变。
 */

// ── 主页会话 ────────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_CONVERSATIONS,
    categories = ["密友功能"],
    description = "名单内联系人的会话不出现在主页聊天列表；对方发来新消息也保持隐藏（聊天记录不删）",
)
object HideConversationSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 通讯录 ──────────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_CONTACTS,
    categories = ["密友功能"],
    description = "名单内联系人不出现在通讯录、新的朋友、标签成员与联系人计数里",
)
object HideContactListSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 群成员 / @ 选择器 ───────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_GROUP_MEMBERS,
    categories = ["密友功能"],
    description = "群成员列表与 @ 选择器里不再出现名单内联系人",
)
object HideGroupMemberSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 收藏 ────────────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_FAVORITES,
    categories = ["密友功能"],
    description = "收藏列表里由名单内联系人发送的内容不再显示",
)
object HideFavoriteSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 视频号互动 ──────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_FINDER_LIKE,
    categories = ["密友功能"],
    description = "视频号的点赞/评论列表里不再出现名单内联系人",
)
object HideFinderLikeSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 搜索 ────────────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_SEARCH,
    categories = ["密友功能"],
    description = "全局搜索、群成员搜索、共同群聊建议里不再命中名单内联系人",
)
object HideSearchSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 朋友圈 ──────────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_MOMENTS,
    categories = ["密友功能"],
    description = "名单内联系人的朋友圈内容、红点与在朋友圈的可见性一起隐藏",
)
object HideMomentsSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

@Feature(
    name = HideContacts.SURFACE_MOMENTS_INLINE,
    categories = ["密友功能"],
    description = "别人朋友圈里由名单内联系人产生的点赞/评论条目不再显示",
)
object HideMomentsInlineSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 音视频通话 ──────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_VOIP,
    categories = ["密友功能"],
    description = "名单内联系人的语音/视频来电不弹出，通话记录里也不显示",
)
object HideVoipSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 禁止进入聊天 / 禁止查看资料 ─────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_BLOCK_CHAT,
    categories = ["密友功能"],
    description = "点开名单内联系人的聊天页会立即退出；临时显示期间放行",
)
object BlockHiddenChatSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

@Feature(
    name = HideContacts.SURFACE_BLOCK_PROFILE,
    categories = ["密友功能"],
    description = "点开名单内联系人的资料页会立即退出；临时显示期间放行",
)
object BlockHiddenProfileSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 自动免打扰 ──────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_MUTE,
    categories = ["密友功能"],
    description = "新加入名单的联系人自动设为消息免打扰（已隐藏的不重复设置）",
)
object MuteHiddenSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}


// ── 新的朋友 / 未读角标 ─────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_NEW_FRIENDS,
    categories = ["密友功能"],
    description = "通讯录「新的朋友」里名单内联系人的好友申请、头像条与红点都不显示",
)
object HideNewFriendsSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

@Feature(
    name = HideContacts.SURFACE_UNREAD,
    categories = ["密友功能"],
    description = "名单内联系人的未读消息不计入主页角标与底部 Tab 数字",
)
object HideUnreadSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

// ── 自动拒接 ────────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_AUTO_REJECT_VOIP,
    categories = ["密友功能"],
    description = "名单内联系人打来时立即向对方拒接（关闭则仅隐藏来电，对方会响到超时）",
)
object AutoRejectVoipSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}


// ── 密友消息震动 ────────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_VIBRATE,
    categories = ["密友功能"],
    description = "名单内联系人来消息时（通知被隐藏）补一次短震动提醒",
)
object VibrateHiddenSurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}


// ── 微信团队汇总提醒 ────────────────────────────────────────────────────────

@Feature(
    name = HideContacts.SURFACE_TEAM_SUMMARY,
    categories = ["密友功能"],
    description = "名单内联系人的通知被隐藏后，改发一条「微信团队」聚合提醒（显示未读条数）",
)
object TeamSummarySurface : SwitchFeature() {
    override val defaultEnabled: Boolean = false
    override fun onEnable() = HideContacts.onSurfaceChanged()
    override fun onDisable() = HideContacts.onSurfaceChanged()
}

/**
 * 各面开关变化后的统一收尾：刷新一次会话列表让结果立刻可见。
 *
 * Hook 是按面动态判断的，所以不需要装卸 Hook —— 开关一变，下一次查询就生效。
 */
internal fun HideContacts.onSurfaceChanged() {
    runCatching { WeConversationApi.reloadConversations() }
}

/**
 * 一次性迁移：旧版本这些面是默认开启的，升级后 `defaultEnabled` 改成 false 会把已有名单
 * 用户的隐藏行为静默关掉。这里只对「已有隐藏名单」的用户把旧默认值写回显式 true。
 *
 * 新安装用户名单为空，不会写入任何开关，保持全关。
 */
internal object HiddenContactSurfaceMigration {

    /**
     * 迁移标记改中性短键：旧键名带「hidden_surface」语义，留在 mm_prefs 里等于告诉别人这个
     * 模块有「隐藏面」功能。旧键读到就搬到新键并删掉，升级用户不会重跑迁移。
     */
    private const val MARKER = "m3"
    private const val LEGACY_MARKER = "hidden_surface_defaults_v1"

    /** 迁移是否已经做过（兼容旧键，并顺手把旧键清掉）。 */
    private fun markerDone(): Boolean {
        if (WePrefs.getBoolOrDef(MARKER, false)) {
            // 新键已就绪但旧键还在（上次升级写到一半中断）：顺手清理。
            if (WePrefs.containsKey(LEGACY_MARKER)) WePrefs.remove(LEGACY_MARKER)
            return true
        }
        if (WePrefs.getBoolOrDef(LEGACY_MARKER, false)) {
            WePrefs.putBool(MARKER, true)
            WePrefs.remove(LEGACY_MARKER)
            return true
        }
        return false
    }

    /** 旧版本 `defaultEnabled = true` 的 12 个面。 */
    private val LEGACY_DEFAULT_ON = listOf(
        HideContacts.SURFACE_CONVERSATIONS,
        HideContacts.SURFACE_CONTACTS,
        HideContacts.SURFACE_GROUP_MEMBERS,
        HideContacts.SURFACE_FAVORITES,
        HideContacts.SURFACE_FINDER_LIKE,
        HideContacts.SURFACE_SEARCH,
        HideContacts.SURFACE_MOMENTS,
        HideContacts.SURFACE_MOMENTS_INLINE,
        HideContacts.SURFACE_VOIP,
        HideContacts.SURFACE_MUTE,
        HideContacts.SURFACE_NEW_FRIENDS,
        HideContacts.SURFACE_UNREAD,
    )

    fun migrateLegacyDefaults() {
        val hasHiddenContacts =
            WePrefs.getStringSetOrDef(HideContacts.KEY_CONTACTS, emptySet()).isNotEmpty()
        // 总开关从「默认开」改为「默认关」：旧版本有名单且用户从未显式设过总开关的，
        // 补一条 true，否则升级后整类隐藏会突然失效。用户显式关过的（key 存在且为 false）不动。
        if (hasHiddenContacts && !WePrefs.containsKey(Preferences.HIDDEN_CONTACTS_MASTER_ENABLED)) {
            Preferences.hiddenContactsMasterEnabled = true
        }
        if (markerDone()) return
        if (hasHiddenContacts) {
            LEGACY_DEFAULT_ON.forEach { surface ->
                if (!WePrefs.containsKey(surface)) WePrefs.putBool(surface, true)
            }
        }
        WePrefs.putBool(MARKER, true)
        // 旧键不管是 true 还是残留的 false，都不再留：它的键名本身就暴露功能语义。
        if (WePrefs.containsKey(LEGACY_MARKER)) WePrefs.remove(LEGACY_MARKER)
    }
}
