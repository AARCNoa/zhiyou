package com.AARCNoa.zhiyou.update

import kotlinx.serialization.Serializable

/**
 * 更新清单，对应仓库根目录的 `update.json`。
 *
 * 只描述「最新版本是什么、从哪下」：要不要更新只看 [versionCode]，
 * 说明文字是给人看的，写错也不影响判断。
 */
@Serializable
data class UpdateManifest(
    val versionCode: Int = 0,
    val versionName: String = "",
    /** ISO 时间，弹窗里显示前 10 位（日期）；格式不对就当没有。 */
    val publishedAt: String = "",
    val changelog: String = "",
    val assets: List<UpdateAsset> = emptyList(),
)

/**
 * 落盘的更新缓存（`mm_prefs` 的 `update_manifest`）。
 *
 * 不存下载地址：清单里的 `urls` 是 GitHub 仓库直链，写进微信进程的偏好文件等于把模块身份
 * 留在盘上。这里只留版本信息和「这台设备有没有匹配入口/ABI 的安装包」这一个结论，
 * 弹窗需要下载线路时由 [UpdateChecker] 现拉清单补上。
 *
 * [schema] 是存储格式标记：旧版本把完整清单原文（含 assets/urls）直接存了进来，没有这个字段；
 * 读到旧值会迁移成本摘要。
 */
@Serializable
internal data class CachedUpdate(
    val schema: Int = 0,
    val versionCode: Int = 0,
    val versionName: String = "",
    val publishedAt: String = "",
    val changelog: String = "",
    /** 拉取清单时，这台设备有匹配当前入口（flavor）与 ABI 的安装包；只存结论，不存地址。 */
    val downloadable: Boolean = false,
) {
    fun toManifest(): UpdateManifest = UpdateManifest(
        versionCode = versionCode,
        versionName = versionName,
        publishedAt = publishedAt,
        changelog = changelog,
    )
}

/**
 * 一个可下载的包。
 *
 * [urls] 是同一个文件的几条线路（直连 + 加速），**顺序不代表优先级**：
 * 谁快用谁，由 [UpdateChecker.pickFastestUrl] 实测决定。
 */
@Serializable
data class UpdateAsset(
    val flavor: String = "",
    val abi: String = "",
    val urls: List<String> = emptyList(),
)

/**
 * 选与当前安装包匹配的资产。
 *
 * 先按入口（standard / legacy）筛，再按设备 ABI 顺序找第一个对得上的；
 * 同入口下一个 ABI 都没有时用第一条 —— arm64 设备装 v7a 能跑，反过来装不上。
 *
 * 入口对不上直接返回 null：换错入口等于换了模块的加载方式，宁可不更新。
 */
fun UpdateManifest.pickAsset(flavor: String, abis: List<String>): UpdateAsset? {
    val sameFlavor = assets.filter { it.urls.isNotEmpty() && it.flavor.equals(flavor, true) }
    if (sameFlavor.isEmpty()) return null
    abis.forEach { abi ->
        sameFlavor.firstOrNull { it.abi.equals(abi, true) }?.let { return it }
    }
    return sameFlavor.first()
}
