package com.AARCNoa.zhiyou.features.items.system

import android.content.pm.PackageManager
import com.AARCNoa.zhiyou.constants.PackageNames
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.utils.HostInfo
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.fs.KnownPaths
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.writeText

/**
 * Native 层反检测：不再单独展示，由「统一防检测」开关驱动（默认开启）。
 *
 * 启动阶段由 [syncOnStartup] 直接落地，不等 DexKit 锚点解析。
 */
@Feature(
    name = "阻止 Native 检测",
    categories = ["系统与隐私"],
    description = "在 Native 层拦截 /proc/self/maps 扫描、链接库枚举、模块安装探测与反调试。由统一防检测开关控制"
)
object NativeAntiDetection : SwitchFeature() {

    /** 已并入「统一防检测」，不再单独展示。 */
    override val hidden: Boolean
        get() = true

    /** 旧开关的历史偏好不再自动生效，只能由统一开关拉起。 */
    override val shouldEnableOnStartup: Boolean
        get() = false

    private const val TAG = "NativeAntiDetection"
    private const val KEY_UPGRADE_FORCE_OFF = "m2"
    private const val LEGACY_KEY_UPGRADE_FORCE_OFF = "anti_detection_upgrade_force_off_v2"

    /** 旧版本及验证包写入的常驻标记；新版 native 不再读取它们。 */
    private val legacyFlagNames = KnownPaths.LEGACY_FLAG_NAMES

    /**
     * 兼容旧版本的磁盘标记；native_init 现在无条件安装钩子，标记只表示“曾启用”。
     *
     * 内容必须保持为空：模块 token 通过 [nativeEnable] 的 JNI 参数传入，不再把
     * 包名/APK/data 路径明文写进 WeChat 自己的缓存目录。路径固定为
     * `files/wxastore/state/n.flag`（见 [KnownPaths.flagFile]）。
     */
    private val flagFile by lazy { KnownPaths.flagFile }

    /** 立即安装 native 钩子（无需重启微信）；入参为换行分隔的隐藏 token。 */
    private external fun nativeEnable(tokens: String): Boolean

    /** 运行期关闭 native 钩子（替换函数保留但直接放行，等同未安装）。 */
    private external fun nativeDisable()

    /**
     * 覆盖安装后首次启动时清理旧版本遗留的标记与开关偏好。
     *
     * 防检测已经内置常开，当前 `n.flag` 和运行期门控都不再删除/关闭，
     * 否则会和紧随其后的 [syncOnStartup] 形成“删了再建”的无意义 IO。
     */
    fun resetAfterUpgradeIfNeeded() {
        migrateLegacyPrefKey()
        if (WePrefs.getBoolOrFalse(KEY_UPGRADE_FORCE_OFF)) return

        // 旧版本独立的两个开关已并入统一入口，清掉历史偏好，避免自检页误报。
        WePrefs.putBool(name, false)
        WePrefs.putBool(PreventXposedDetection.name, false)

        var flagsCleared = true
        legacyFlagNames.forEach { fileName ->
            runCatching {
                (KnownPaths.stateDir / fileName).deleteIfExists()
            }.onFailure {
                flagsCleared = false
                WeLogger.e(TAG, "清理旧防检测标记失败：$fileName", it)
            }
        }

        if (flagsCleared) WePrefs.putBool(KEY_UPGRADE_FORCE_OFF, true)
        WeLogger.i(TAG, "覆盖升级迁移：旧防检测标记已清理（flagsCleared=$flagsCleared）")
    }

    /** 旧键名带功能语义：读到后迁到中性键并删除旧键，避免 mm_prefs 里继续留痕。 */
    private fun migrateLegacyPrefKey() {
        runCatching {
            if (!WePrefs.containsKey(LEGACY_KEY_UPGRADE_FORCE_OFF)) return
            if (WePrefs.getBoolOrFalse(LEGACY_KEY_UPGRADE_FORCE_OFF)) {
                WePrefs.putBool(KEY_UPGRADE_FORCE_OFF, true)
            }
            WePrefs.remove(LEGACY_KEY_UPGRADE_FORCE_OFF)
        }
    }

    /**
     * 启动时由统一开关驱动：不依赖 DexKit / IResolveDex。
     *
     * `AntiDetectionGuard` 首次启动要等锚点解析，解析期间不会 enable；那段时间里
     * native_init 读不到 flag，钩子装不上。这里在 FeaturesLoader 的早期阶段直接
     * 写入/删除标记并尽力即时安装，保证 native 层的默认开启真正生效。
     */
    fun syncOnStartup(enabled: Boolean) {
        if (enabled) {
            // 走标准 enable()：顺带把 isActive 置真，统一开关稍后再拉起时不会重复安装。
            enable()
        } else {
            runCatching { flagFile.deleteIfExists() }
                .onFailure { WeLogger.e(TAG, "failed to remove anti-detection flag", it) }
            runCatching { nativeDisable() }
                .onFailure { WeLogger.w(TAG, "native hooks not disabled at startup: ${it.message}") }
        }
    }

    /** 写标记 + 立即安装。统一开关与启动同步都走这里，避免两条路径行为不一致。 */
    private fun bootstrap() {
        val payload = collectModuleTokens().joinToString("\n")
        // 只留下“已启用”的空标记；模块 token 通过 JNI 传给 native，
        // 不再把包名/APK/data 路径明文写进 WeChat 自己的缓存目录。
        runCatching { flagFile.writeText("") }
            .onFailure { WeLogger.e(TAG, "failed to write anti-detection flag", it) }
        // 首次安装/升级的那次启动，native_init（早于 Java）读不到 flag，
        // 这里直接调 JNI 当次安装，做到装完即生效。
        val immediate = runCatching { nativeEnable(payload) }
            .onFailure { WeLogger.w(TAG, "native hooks not installed immediately: ${it.message}") }
            .getOrDefault(false)
        WeLogger.i(TAG, "anti-detection enabled (flag written, nativeNow=$immediate)")
    }

    override fun onEnable() {
        bootstrap()
    }

    override fun onDisable() {
        runCatching { flagFile.deleteIfExists() }
            .onFailure { WeLogger.e(TAG, "failed to remove anti-detection flag", it) }
        runCatching { nativeDisable() }
            .onFailure { WeLogger.w(TAG, "native hooks not disabled immediately: ${it.message}") }
        WeLogger.i(TAG, "anti-detection disabled at runtime")
    }

    /**
     * Resolve every on-disk string that identifies this module so the native
     * hooks can hide them from WeChat. Always includes the package name;
     * augments with the APK source dir, data dir and native lib dir when the
     * host lets us query them.
     */
    internal fun collectModuleTokens(): List<String> {
        val tokens = linkedSetOf(PackageNames.MODULE)

        runCatching {
            val pm = HostInfo.application.packageManager
            val info = pm.getApplicationInfo(PackageNames.MODULE, 0)
            info.sourceDir?.let(tokens::add)
            info.publicSourceDir?.let(tokens::add)
            info.dataDir?.let(tokens::add)
            info.nativeLibraryDir?.let(tokens::add)
        }.onFailure {
            if (it is PackageManager.NameNotFoundException) {
                WeLogger.d(TAG, "module package not visible; hiding by name only")
            } else {
                WeLogger.w(TAG, "failed to resolve module paths", it)
            }
        }

        return tokens.filter { it.isNotEmpty() }
    }
}
