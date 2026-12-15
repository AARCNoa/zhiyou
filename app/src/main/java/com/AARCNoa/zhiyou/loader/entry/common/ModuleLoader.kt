package com.AARCNoa.zhiyou.loader.entry.common

import com.AARCNoa.zhiyou.features.core.FeaturesProvider
import com.AARCNoa.zhiyou.loader.abc.IHookBridge
import com.AARCNoa.zhiyou.loader.abc.ILoaderService
import com.AARCNoa.zhiyou.loader.startup.UnifiedEntryPoint
import com.AARCNoa.zhiyou.loader.utils.NativeLoader
import com.AARCNoa.zhiyou.utils.WeLogger

object ModuleLoader {

    private const val TAG = "ModuleLoader"
    private var isInitialized = false

    /** 仅用于热重载日志（说明当前是哪个入口在重载）。 */
    private lateinit var loaderService: ILoaderService

    @Suppress("unused")
    @JvmStatic
    fun init(
        initialClassLoader: ClassLoader,
        service: ILoaderService,
        hookBridge: IHookBridge?,
        modulePath: String
    ) {
        if (isInitialized) return
        isInitialized = true

        loaderService = service

        // 进程级信息统一由 WeLauncher 的启动横幅输出，这里不重复刷一行。
        WeLogger.d(TAG, "loading in entry point ${service.entryPointName}")

        runCatching {
            UnifiedEntryPoint.entry(service, hookBridge, initialClassLoader, modulePath)
        }.onFailure { WeLogger.e(TAG, "UnifiedEntryPoint failed", it) }

        // 在 Application.attachBaseContext/onCreate 之前加载 native 库：
        // native_init 会立刻安装防检测钩子，覆盖 WeChat 的第一次扫描。
        // 放在 UnifiedEntryPoint 之后，确保 HybridClassLoader 已就绪，
        // JNI_OnLoad 的 RegisterNatives 能找到模块类。
        runCatching { NativeLoader.loadLibraries() }
            .onFailure { WeLogger.w(TAG, "early native load failed", it) }
    }

    /**
     * 热重载：先关掉所有已生效的功能，再按当前偏好重新启动。
     *
     * 只在「框架支持 API102+ 热重载」且「入口实现了 `onHotReloaded` 回调」时被调用。
     * 当前 fork 的 libxposed 入口（`standard/lxp/LxpHookEntry`）没有接热重载回调，
     * 所以这条路径目前不会触发；保留它是为了入口补齐回调时不必再改这里
     * （原来 KDoc 指向的 `entry/lsp10x/Lsp10xUnifiedHookEntry` 是未被任何
     * `META-INF/xposed/java_init.list` 引用的旧副本，已删除）。
     */
    fun hotReload() {
        WeLogger.i(TAG, "hot-reloading in entry point ${loaderService.entryPointName}")

        val allFeatures = FeaturesProvider.ALL_HOOK_ITEMS
        WeLogger.i(TAG, "disabling ${allFeatures.count { it.isActive }} active features for hot-reload")

        allFeatures.forEach { feature ->
            if (feature.isActive) {
                runCatching {
                    feature.disable()
                }.onFailure { e ->
                    WeLogger.e(TAG, "failed to disable feature ${feature.displayName} during hot-reload", e)
                }
            }
        }

        WeLogger.i(TAG, "re-enabling features with current settings")
        allFeatures.forEach { feature ->
            runCatching {
                feature.startup()
            }.onFailure { e ->
                WeLogger.e(TAG, "failed to startup feature ${feature.displayName} during hot-reload", e)
            }
        }

        WeLogger.i(TAG, "hot-reload complete: ${allFeatures.count { it.isActive }} features active")
    }
}
