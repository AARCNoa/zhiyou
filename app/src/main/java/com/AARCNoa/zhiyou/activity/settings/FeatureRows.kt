package com.AARCNoa.zhiyou.activity.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.AARCNoa.zhiyou.constants.Preferences
import com.AARCNoa.zhiyou.features.core.BaseFeature
import com.AARCNoa.zhiyou.features.core.ClickableFeature
import com.AARCNoa.zhiyou.features.core.FeatureKind
import com.AARCNoa.zhiyou.features.core.FeatureMeta
import com.AARCNoa.zhiyou.features.core.FeatureRuntime
import com.AARCNoa.zhiyou.features.core.FeaturesProvider
import com.AARCNoa.zhiyou.features.core.OverlayFeature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.ui.icons.OutlinedIcons
import com.AARCNoa.zhiyou.ui.style.WxPalette
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.android.showToast
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text

/**
 * 打开覆盖层类配置界面的入口，由 `MainPagerScreen` 提供。
 *
 * 不能把弹窗挂在功能行自己的 `remember` 上：行在 LazyColumn 里，键盘一弹行可能被回收，
 * 弹窗会跟着消失（表现为「点文本框点不了」）。
 */
internal val LocalFeatureOverlayHost = staticCompositionLocalOf<((OverlayFeature) -> Unit)?> { null }

// ---------------------------------------------------------------------------
//  功能清单的两行：分类行（CategoryRow）与功能开关行（CatRow）
//
//  主页搜索结果、分类半屏、已启用半屏共用这两个组件，保证同一个功能在哪里都长得一样。
// ---------------------------------------------------------------------------

/**
 * 当前版本仍需实例化才能判断可用性的功能名。
 *
 * 目前只有「禁用『转发截图』提示」覆盖了 unavailableReason；其余功能只看元数据即可。
 * 新增版本门槛功能时加到这里，避免把版本逻辑复制进元数据。
 */
private val VERSION_GATED_NAMES = setOf("禁用「转发截图」提示")

private fun isAvailableInCurrentHost(meta: FeatureMeta): Boolean {
    if (meta.name !in VERSION_GATED_NAMES) return true
    val feature = runCatching { FeatureRuntime.instanceOf(meta) }.getOrNull() as? SwitchFeature
    return feature?.unavailableReason == null
}

/**
 * 设置页用户可见的元数据清单，也是所有计数与清单的唯一口径。
 *
 * 三类条目不进 UI：
 * - [FeatureKind.API]：模块内部能力层（消息发送、数据库、菜单注册等），只被功能代码调用，
 *   没有开关、也不属于任何分类。
 * - 当前微信版本用不上（例如只在 8.0.80+ 生效的崩溃防御）：由 [isAvailableInCurrentHost] 判断。
 * - 主题商城：已有「设置 → 微信主题」专用入口，不在功能清单重复展示。
 *
 * 这里只读构建期档案，不创建功能对象；行进入组合区后才通过 [featureFor] 取实例。
 */
internal val visibleFeatureMetas: List<FeatureMeta> =
    FeaturesProvider.ALL_META.filter { meta ->
        meta.kind != FeatureKind.API &&
            !meta.hidden &&
            meta.name != "主题商城" &&
            isAvailableInCurrentHost(meta)
    }

/** 带开关的元数据；统计与清单只看期望状态，不读实例。 */
internal val toggleableMetas: List<FeatureMeta> =
    visibleFeatureMetas.filter {
        it.kind == FeatureKind.SWITCH || it.kind == FeatureKind.CLICKABLE
    }

/** 只取被点到的功能实例；未交互的功能不创建。 */
internal fun featureFor(meta: FeatureMeta): BaseFeature =
    FeatureRuntime.instanceOf(meta)

/**
 * 需要「实例」的页面（自检 / 诊断）用的清单：**身份与顺序都来自 [visibleFeatureMetas]**。
 *
 * 原来这里是第二套判据（`ALL_HOOK_ITEMS.filter { !is ApiFeature && !hidden && unavailableReason == null … }`），
 * 与元数据口径各写一遍 `hidden` / API / 主题商城 / 版本门槛，改一处漏一处；
 * 而且 `ALL_HOOK_ITEMS` 一读就实例化全部约 290 个功能。现在只有一套过滤，实例按需取。
 */
internal val userVisibleFeatures: List<BaseFeature> by lazy {
    visibleFeatureMetas.map { FeatureRuntime.instanceOf(it) }
}

/** 分类行：圆角图标 + 分类名 + 启用概况 + 小进度条 + 右箭头（主页分类半屏卡片复用）。 */
@Composable
internal fun CategoryRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color = WxPalette.Primary,
    progress: Float = 0f,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(19.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = WxPalette.textPrimary(),
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = WxPalette.textSecondary(),
            )
        }
        if (progress > 0f) {
            // 小进度条：不用读数字也能看出这个分类开了多少
            Box(
                modifier = Modifier
                    .width(46.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(WxPalette.cardBorder()),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(tint),
                )
            }
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = "\u203A",
            fontSize = 20.sp,
            color = WxPalette.textTertiary(),
        )
    }
}

/**
 * 功能开关行（自绘，替代 miuix BasicComponent/SwitchPreference 的高行）：
 * 标题 + 描述两行内完成，开关右贴齐；带配置面板的功能显示齿轮图标。
 *
 * 主页搜索结果与半屏分类清单共用它，保证同一个开关在哪里都长得一样。
 */
@Composable
internal fun CatRow(
    item: BaseFeature,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalComponentActivity.current
    val configKey = item.name

    // 非 SwitchFeature：纯信息行（API 服务/常驻项），无开关
    if (item !is SwitchFeature) {
        Column(modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp)) {
            Text(
                text = item.name,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = WxPalette.textPrimary(),
            )
            if (item.description.isNotBlank()) {
                Text(
                    text = item.description,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = WxPalette.textSecondary(),
                )
            }
        }
        return
    }

    DisposableEffect(configKey) {
        item.setToggleCompletionCallback { onCheckedChange(item.isEnabled) }
        // 功能是单例，页面销毁时必须摘掉回调，否则会一直持有这个 Composable 的 lambda。
        onDispose { item.setToggleCompletionCallback(null) }
    }

    val openOverlay = LocalFeatureOverlayHost.current
    fun toggle(requested: Boolean) {
        val unavailable = if (requested) item.unavailableReason else null
        if (unavailable != null) {
            WeLogger.w("CatRow", "拒绝开启 ${item.name}：$unavailable")
            showToast(unavailable)
            return
        }
        if (item.onBeforeToggle(requested, context)) {
            // 密友总开关默认关闭：用户单独打开某个隐藏面时，把总闸一并补开，
            // 否则 surfaceOn() 仍会因为总闸关闭而返回 false（开关看着开、实际不生效）。
            if (requested &&
                SwitchFeature.CATEGORY_WITH_MASTER_SWITCH in item.categories &&
                !Preferences.hiddenContactsMasterEnabled
            ) {
                Preferences.hiddenContactsMasterEnabled = true
                // 总闸从关变开时，其它已经显式开启的面也一起启动，不必等下次冷启动。
                // 只创建本分类的功能，不为了这一下把 288 个实例全拉起来。
                val failed = mutableListOf<String>()
                toggleableMetas
                    .filter {
                        it.name != item.name &&
                            SwitchFeature.CATEGORY_WITH_MASTER_SWITCH in it.categories
                    }
                    .forEach { meta ->
                        // 原来这里是裸 `runCatching { startup() }`：某个面启动失败，
                        // 用户看到的是「总闸开了、那个面还是不生效」，日志里却没有任何痕迹。
                        runCatching { featureFor(meta).startup() }
                            .onFailure {
                                WeLogger.e("CatRow", "补开总闸时启动失败: ${meta.name}", it)
                                failed += meta.name
                            }
                    }
                if (failed.isNotEmpty()) {
                    showToast("${failed.size} 个功能启动失败，详见日志")
                }
            }
            WePrefs.putBool(configKey, requested)
            item.isEnabled = requested
            onCheckedChange(requested)
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable {
                when {
                    item is OverlayFeature -> openOverlay?.invoke(item)
                    item is ClickableFeature -> runCatching { item.onClick(context) }
                        .onFailure { WeLogger.e("CatRow", "onClick failed: ${item.name}", it) }
                }
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = WxPalette.textPrimary(),
                )
                // OverlayFeature 点击行会打开配置面板，也要给齿轮提示
                if (item is ClickableFeature || item is OverlayFeature) {
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = OutlinedIcons.Settings,
                        contentDescription = "可配置",
                        modifier = Modifier.size(15.dp),
                        tint = WxPalette.textSecondary(),
                    )
                }
            }
            if (item.description.isNotBlank()) {
                Text(
                    text = item.description,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = WxPalette.textSecondary(),
                )
            }
        }
        if (!(item is ClickableFeature && item.noSwitchWidget)) {
            Spacer(Modifier.width(10.dp))
            Switch(checked = checked, onCheckedChange = { toggle(it) })
        }
    }
}
