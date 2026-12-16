package com.AARCNoa.zhiyou.features.items.moments

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.HostInfo
import com.AARCNoa.zhiyou.utils.WeLogger
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.ujhhgtg.reflekt.utils.toClass

/**
 * 朋友圈相关的「入口 / 分组」隐藏。
 *
 * 两个页面在 8.0.79 都是 **Preference 列表**（发现页 `FindMoreFriendsUI` 继承
 * `AbstractTabChildPreference`，分组页 `SnsTagDetailUI` 继承 `MMPreference`），
 * 但它们的 Preference 适配器是微信内部实现（混淆名每版都变），直接 hook 适配器不稳。
 *
 * 这里换一条更稳的路：在 `onResume` 之后遍历页面的已渲染列表行，按显示文字命中后
 * 把整行 `GONE`。列表都很短（十来项、不滚动），一次遍历就够，而且：
 * - 不改任何数据或适配器，关掉开关重进页面即恢复原样；
 * - 匹配不到就什么都不做，最坏情况是「没隐藏」，不会把页面搞坏。
 */

private const val TAG = "MomentsHider"

// ── 发现页「朋友圈」入口 ─────────────────────────────────────────────────────

@Feature(
    name = "发现页朋友圈入口隐藏",
    categories = ["朋友圈"],
    description = "「发现」页里的「朋友圈」一行不再显示（不影响朋友圈本身的数据与其它入口）",
)
object HideDiscoverMomentsEntry : SwitchFeature() {

    override fun onEnable() {
        hookListFilter(this, "com.tencent.mm.ui.FindMoreFriendsUI") { label ->
            label == "朋友圈"
        }
    }
}

// ── 朋友圈「谁可以看」分组 ───────────────────────────────────────────────────

@Feature(
    name = "朋友圈分组图标隐藏",
    categories = ["朋友圈"],
    description = "朋友圈「谁可以看 / 部分可见」里的分组（标签）项不再显示",
)
object HideMomentsGroupTag : SwitchFeature() {

    /** 8.0.80 设置 → 隐私页里「朋友圈分组」这一项；f8() 是它的显示判定。 */
    private const val SETTINGS_ITEM_CLASS =
        "com.tencent.mm.plugin.setting.ui.setting_new.settings.friend_privacy.privacy_sns." +
            "SettingActivityItemEditTimelineGroup"

    private val PAGES = listOf(
        "com.tencent.mm.plugin.sns.ui.SnsTagDetailUI",
        "com.tencent.mm.plugin.sns.ui.SnsTagPartlyUI",
        // 8.0.80 新隐私页：从「谁可以看 / 部分可见」进入的分组/联系人选择页。
        "com.tencent.mm.ui.contact.privacy.SnsTagDetailUI",
    )

    override fun onEnable() {
        hookSettingsItem()
        hookTimelineFooter()
        hookTimelineRecycler()
        hookTimeText()
        PAGES.forEach { page ->
            hookListFilter(this, page) { label -> label.contains("分组") }
        }
    }

    /**
     * 直接盯住「时间文字」的 TextView：朋友圈自己的动态会设置 `5小时前` 这类文案，
     * 设置后同一父容器若还有两个 ImageView（分组图标、删除图标），隐藏第一个。
     * 不依赖适配器类名/页面类名，兼容各种混淆实现。
     */
    private fun hookTimeText() {
        val methods = listOfNotNull(
            runCatching { TextView::class.java.getMethod("setText", CharSequence::class.java) }.getOrNull(),
            runCatching {
                TextView::class.java.getMethod(
                    "setText", CharSequence::class.java, TextView.BufferType::class.java
                )
            }.getOrNull(),
        )
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!isEnabled) return
                val tv = param.thisObject as? TextView ?: return
                val text = tv.text?.toString() ?: return
                if (!looksLikeSnsTime(text)) return
                val activity = unwrapActivity(tv.context) ?: return
                if (!activity.javaClass.name.contains("Sns")) return
                runCatching { hideSiblingGroupIcon(tv) }
            }
        }
        methods.forEach { m ->
            runCatching { XposedBridge.hookMethod(m, hook) }
                .onFailure { WeLogger.w(TAG, "hook TextView.setText(${m.parameterCount}) 失败", it) }
        }
    }

    private fun hideSiblingGroupIcon(tv: TextView) {
        val parent = tv.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(tv)
        var imageCount = 0
        for (i in index + 1 until parent.childCount) {
            if (parent.getChildAt(i) is ImageView) imageCount++
        }
        if (imageCount < 2) return
        for (i in index + 1 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (child is ImageView) {
                if (child.visibility != View.GONE) {
                    child.visibility = View.GONE
                    WeLogger.d(TAG, "hidden group icon after time text: ${tv.text}")
                }
                return
            }
        }
    }

    /**
     * 朋友圈时间线是 RecyclerView；所有适配器绑定都会经过 RecyclerView.Adapter.bindViewHolder，
     * 绑定完成后只对 Sns 页面里的 itemView 做一次扫描，找到「时间文字 + 分组图标 + 删除按钮」这一行。
     */
    private fun hookTimelineRecycler() {
        val adapterClass = runCatching {
            Class.forName(
                "androidx.recyclerview.widget.RecyclerView\$Adapter",
                false,
                HostInfo.application?.classLoader,
            )
        }.getOrNull() ?: return
        val bind = adapterClass.declaredMethods.firstOrNull {
            it.name == "bindViewHolder" && it.parameterTypes.size == 2
        } ?: return
        runCatching {
            XposedBridge.hookMethod(bind, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!isEnabled) return
                    // 先按适配器类名快速排除其它 RecyclerView，避免每次绑定都反射取 itemView。
                    if (!param.thisObject.javaClass.name.contains("Sns")) return
                    val holder = param.args.getOrNull(0) ?: return
                    val itemView = runCatching {
                        holder.javaClass.getField("itemView").get(holder) as? View
                    }.getOrNull() ?: return
                    if (itemView !is ViewGroup) return
                    val activity = unwrapActivity(itemView.context) ?: return
                    if (!activity.javaClass.name.contains("Sns")) return
                    runCatching { hideGroupIconInFooter(itemView) }
                }
            })
        }.onFailure { WeLogger.w(TAG, "hook RecyclerView bindViewHolder 失败", it) }
    }

    private fun unwrapActivity(context: Context?): Activity? {
        var c = context
        var depth = 0
        while (c != null && depth++ < 12) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }

    /**
     * 8.0.80 朋友圈时间线每条动态底部由 ImproveItemFooter 绑定：
     * 自己的动态在「N小时前」后面会依次摆「分组可见图标」「删除图标」两个 ImageView。
     * 绑定完成后把紧跟时间文字后的第一个 ImageView 隐藏，即隐藏「分组图标」，保留删除按钮。
     */
    private fun hookTimelineFooter() {
        val footerClass = runCatching {
            "com.tencent.mm.plugin.sns.ui.improve.item.header.ImproveItemFooter".toClass()
        }.getOrNull() ?: return
        val bind = footerClass.declaredMethods.firstOrNull {
            it.name == "j" && it.parameterTypes.size == 4
        } ?: run {
            WeLogger.w(TAG, "ImproveItemFooter.j 未找到，跳过")
            return
        }
        runCatching {
            XposedBridge.hookMethod(bind, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!isEnabled) return
                    val footer = param.thisObject as? ViewGroup ?: return
                    runCatching { hideGroupIconInFooter(footer) }
                }
            })
        }.onFailure { WeLogger.w(TAG, "hook ImproveItemFooter.j 失败", it) }
    }

    private fun hookSettingsItem() {
        val clazz = runCatching { SETTINGS_ITEM_CLASS.toClass() }.getOrElse { ex ->
            WeLogger.w(TAG, "$SETTINGS_ITEM_CLASS 未找到，跳过", ex)
            return
        }
        val visible = runCatching { clazz.getDeclaredMethod("f8") }.getOrElse { ex ->
            WeLogger.w(TAG, "$SETTINGS_ITEM_CLASS.f8 不存在，跳过", ex)
            return
        }
        runCatching {
            XposedBridge.hookMethod(visible, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (isEnabled) param.result = false
                }
            })
            WeLogger.d(TAG, "已 hook 朋友圈分组设置项显示判定 f8()")
        }.onFailure { WeLogger.w(TAG, "hook $SETTINGS_ITEM_CLASS.f8 失败", it) }
    }
}

// ── 公共实现 ────────────────────────────────────────────────────────────────

/**
 * 在 [className] 的 `onResume` 之后按显示文字隐藏列表行。
 *
 * 开关状态在每次回调里实时读（[SwitchFeature.isEnabled]），所以关掉开关后重新进入页面立即恢复，
 * 不需要重启，也不需要卸载 Hook。
 */
private fun hookListFilter(
    feature: SwitchFeature,
    className: String,
    predicate: (label: String) -> Boolean,
) {
    val clazz = runCatching { className.toClass() }.getOrElse { ex ->
        WeLogger.w(TAG, "$className 未找到，跳过", ex)
        return
    }
    // 类可能不自己声明 onResume，沿父类链找（避免「类在但方法没声明」直接跳过）。
    var c: Class<*>? = clazz
    var onResume: java.lang.reflect.Method? = null
    var depth = 0
    while (c != null && c != Any::class.java && depth++ < 8 && onResume == null) {
        onResume = runCatching { c!!.getDeclaredMethod("onResume") }.getOrNull()
        c = c.superclass
    }
    if (onResume == null) {
        WeLogger.w(TAG, "$className.onResume 不存在，跳过")
        return
    }
    runCatching {
        XposedBridge.hookMethod(onResume, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!feature.isEnabled) return
                val activity = param.thisObject as? Activity ?: return
                runCatching { hideListRows(activity, predicate) }
                    .onFailure { WeLogger.w(TAG, "隐藏列表行失败（$className）", it) }
                // 列表数据/行往往是异步绑定出来的：onResume 当帧可能还没行，补几次延迟扫。
                val decor = activity.window?.decorView
                for (delay in longArrayOf(120L, 400L, 900L, 1600L)) {
                    decor?.postDelayed({
                        if (feature.isEnabled && !activity.isFinishing && !activity.isDestroyed) {
                            runCatching { hideListRows(activity, predicate) }
                        }
                    }, delay)
                }
            }
        })
    }.onFailure { WeLogger.w(TAG, "hook $className.onResume 失败", it) }
}

/** 遍历页面里实际的 ListView / RecyclerView，按整行文字命中 [predicate] 后设为 GONE。 */
private fun hideListRows(activity: Activity, predicate: (String) -> Boolean) {
    val decor = activity.window?.decorView as? ViewGroup ?: return
    var visited = 0
    fun walk(v: View, depth: Int) {
        if (visited++ > 5000 || depth > 40) return
        if (v is ViewGroup && isListLike(v)) {
            for (index in 0 until v.childCount) {
                val row = v.getChildAt(index) ?: continue
                val label = rowText(row) ?: continue
                if (label.isNotEmpty() && predicate(label) && row.visibility != View.GONE) {
                    row.visibility = View.GONE
                    WeLogger.d(TAG, "hidden row: $label")
                }
            }
        }
        if (v is ViewGroup) {
            for (index in 0 until v.childCount) walk(v.getChildAt(index), depth + 1)
        }
    }
    walk(decor, 0)
}

private fun isListLike(v: ViewGroup): Boolean {
    var clazz: Class<*>? = v.javaClass
    var depth = 0
    while (clazz != null && clazz != Any::class.java && depth++ < 8) {
        val name = clazz.name
        if (name == "android.widget.ListView" ||
            name.endsWith("ListView") ||
            name.contains("RecyclerView")
        ) return true
        clazz = clazz.superclass
    }
    return false
}

/** 汇总一行里所有 TextView 的文字（行内可能拆成多个 TextView）。 */
private fun rowText(row: View): String? {
    val sb = StringBuilder()
    fun collect(v: View, depth: Int) {
        if (depth > 8 || sb.length > 160) return
        if (v is TextView) {
            val text = v.text?.toString()?.trim()
            if (!text.isNullOrEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(text)
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collect(v.getChildAt(i), depth + 1)
        }
    }
    collect(row, 0)
    return sb.toString().ifEmpty { null }
}

/** 朋友圈动态时间文案：5小时前 / 昨天 12:30 / 3月2日 / 2024年... 等。 */
private fun looksLikeSnsTime(text: String): Boolean {
    val t = text.trim()
    if (t.isEmpty()) return false
    if (t.endsWith("前")) return true
    if (t.startsWith("昨天") || t.startsWith("前天") || t.startsWith("今天")) return true
    if (Regex("^\\d{1,2}:\\d{2}$").matches(t)) return true
    if (Regex("^\\d{1,2}月\\d{1,2}日.*$").matches(t)) return true
    if (Regex("^\\d{4}年\\d{1,2}月\\d{1,2}日.*$").matches(t)) return true
    return false
}

/**
 * 在 ImproveItemFooter 里找时间 TextView；若其后（同一父容器、按布局顺序）还有至少两个
 * ImageView，则第一个是分组可见图标、最后一个是删除按钮，隐藏第一个。
 */
private fun hideGroupIconInFooter(root: ViewGroup) {
    var visited = 0
    fun walk(v: View) {
        if (visited++ > 2000) return
        if (v is TextView && looksLikeSnsTime(v.text?.toString() ?: "")) {
            val parent = v.parent as? ViewGroup
            if (parent != null) {
                val index = parent.indexOfChild(v)
                var imageViewAfter = 0
                for (i in index + 1 until parent.childCount) {
                    if (parent.getChildAt(i) is ImageView) imageViewAfter++
                }
                if (imageViewAfter >= 2) {
                    for (i in index + 1 until parent.childCount) {
                        val child = parent.getChildAt(i)
                        if (child is ImageView) {
                            if (child.visibility != View.GONE) {
                                child.visibility = View.GONE
                                WeLogger.d(TAG, "hidden group icon in timeline footer")
                            }
                            return
                        }
                    }
                }
            }
        }
        if (v is ViewGroup) {
            val count = v.childCount
            for (i in 0 until count) walk(v.getChildAt(i))
        }
    }
    walk(root)
}
