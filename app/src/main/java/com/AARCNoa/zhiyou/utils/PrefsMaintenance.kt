package com.AARCNoa.zhiyou.utils

import com.AARCNoa.zhiyou.constants.PackageNames
import com.AARCNoa.zhiyou.features.items.chat.ScheduledMessage
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.update.UpdateChecker
import com.AARCNoa.zhiyou.utils.fs.KnownPaths
import java.io.File

/**
 * 升级后一次性清理历史偏好痕迹（只在宿主主进程做）。
 *
 * - `update_manifest` 旧值里带仓库/GitHub URL：交给 UpdateChecker 改写成版本摘要；
 * - 旧迁移键（`anti_detection_upgrade_force_off_v2` / `hidden_surface_defaults_v1`）→ 中性键 `m2` / `m3`；
 * - 最后 `trimStorage()` 丢弃 MMKV 里已删除键留下的旧字节（否则 strings 仍能扫到旧明文）。
 * 幂等：完成后写标记 `m4`，之后不再重复 trim。
 */
internal object PrefsMaintenance {

    private const val TAG = "PrefsMaintenance"
    private const val DONE_MARKER = "m5"
    private const val LEGACY_FORCE_OFF = "anti_detection_upgrade_force_off_v2"
    private const val NEW_FORCE_OFF = "m2"
    private const val LEGACY_HIDDEN_SURFACE = "hidden_surface_defaults_v1"
    private const val NEW_HIDDEN_SURFACE = "m3"

    fun run() {
        if (!isHostMainProcess()) return
        val prefs = runCatching { WePrefs.default }.getOrNull() ?: return
        runCatching { UpdateChecker.migrateLegacyCache() }
            .onFailure { WeLogger.w(TAG, "legacy update cache migration failed", it) }
        migrateBool(prefs, LEGACY_FORCE_OFF, NEW_FORCE_OFF)
        migrateBool(prefs, LEGACY_HIDDEN_SURFACE, NEW_HIDDEN_SURFACE)
        // 旧 tmp/sched_* 附件已搬到 cache/tmp：同步定时发送偏好里的绝对路径（幂等）。
        runCatching {
            ScheduledMessage.migrateLegacyAttachmentRoots(
                KnownPaths.moduleData.resolve("tmp").toString(),
                KnownPaths.moduleCache.toString(),
            )
        }.onFailure { WeLogger.w(TAG, "scheduled attachment path migration failed", it) }
        if (!WePrefs.getBoolOrDef(DONE_MARKER, false)) {
            // MMKV 是追加式文件：删除键/覆盖值后，旧字节仍留在当前页里（strings 还能扫到），
            // trim() 只能回收尾部空页。彻底清除需要换文件（Phase 2 做 prefs 文件轮换 + 功能键
            // 改名时一起处理）；这里先保证逻辑值已是新格式，并对齐一次 trim。
            prefs.trimStorage()
            WePrefs.putBool(DONE_MARKER, true)
        }
    }

    private fun migrateBool(prefs: WePrefs, oldKey: String, newKey: String) {
        runCatching {
            if (!prefs.containsKey(oldKey)) return@runCatching
            if (prefs.getBoolOrFalse(oldKey) && !prefs.containsKey(newKey)) {
                WePrefs.putBool(newKey, true)
            }
            prefs.remove(oldKey)
        }.onFailure { WeLogger.w(TAG, "legacy pref key migration failed", it) }
    }

    private fun isHostMainProcess(): Boolean = runCatching {
        val cmdline = File("/proc/self/cmdline").readBytes()
            .toString(Charsets.UTF_8)
            .trim('\u0000', '\n', '\r', ' ')
        cmdline.isNotEmpty() && !cmdline.contains(':') && cmdline != PackageNames.MODULE
    }.getOrDefault(false)
}
