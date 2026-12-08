package com.AARCNoa.zhiyou.constants

import com.AARCNoa.zhiyou.preferences.WePrefs.Companion.prefOption

object Preferences {

    const val VERBOSE_LOG = "verbose_log"
    const val NO_DEX_RESOLVE = "no_dex_resolve"
    const val SHOW_STARTUP_TOAST = "toast_startup"
    const val RESET_DEX_ON_HOT_UPDATE = "reset_dex_on_hot_upd"
    const val MATCH_GENERIC_WXID_EXP = "match_generic_wxid"

    /** 「密友功能」分类总开关：关闭时该分类下所有功能都不加载（各功能自身开关状态保留）。 */
    const val HIDDEN_CONTACTS_MASTER_ENABLED = "hidden_contacts_master_enabled"

    // Settings UI theming
    const val THEME_MODE = "settings_theme_mode"
    const val THEME_CUSTOM_COLOR = "settings_theme_custom_color"
    const val THEME_DYNAMIC_WALLPAPER = "settings_theme_dynamic_wallpaper"
    const val THEME_PALETTE_STYLE = "settings_theme_palette_style"
    const val THEME_COLOR_SPEC = "settings_theme_color_spec"
    const val THEME_SEED_COLOR = "settings_theme_seed_color"
    const val THEME_APPLY_TO_WECHAT = "settings_theme_apply_to_wechat"

    /**
     * 「激活框架」显示串（如 `LSPosed · Xposed API 82`），跨进程共享：
     * 微信进程在模块加载时写，模块 App 进程用服务自报的名字覆盖。见 [com.AARCNoa.zhiyou.utils.HostFramework]。
     */
    const val CACHED_FRAMEWORK = "cached_framework"

    /**
     * 更新检查的缓存。
     *
     * 存清单原文而不是解析后的字段：清单会加字段，存原文以后不用改存储结构。
     * 两个页面（主页提示、设置页检查）读同一份，谁先查到谁能用。
     */
    const val UPDATE_MANIFEST = "update_manifest"
    const val UPDATE_CHECKED_AT = "update_checked_at"

    var verboseLog by prefOption(VERBOSE_LOG, false)
    var noDexResolve by prefOption(NO_DEX_RESOLVE, false)
    var showStartupToast by prefOption(SHOW_STARTUP_TOAST, false)
    var resetDexCacheOnHotUpdate by prefOption(RESET_DEX_ON_HOT_UPDATE, false)

    // ALWAYS check whether sender is group chat!!!
    var matchGenericWxIdExp by prefOption(MATCH_GENERIC_WXID_EXP, true)

    // 「密友功能」分类总开关（新安装默认关闭；旧版本已有隐藏名单的用户由迁移写回 true）
    var hiddenContactsMasterEnabled by prefOption(HIDDEN_CONTACTS_MASTER_ENABLED, false)

}
