package com.AARCNoa.zhiyou.features.core

import com.AARCNoa.zhiyou.BuildConfig
import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.AARCNoa.zhiyou.constants.Preferences
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.cache.DexCacheManager
import com.AARCNoa.zhiyou.dexkit.resolution.resolveAllDex
import com.AARCNoa.zhiyou.features.api.ui.WeSettingsInjector
import com.AARCNoa.zhiyou.features.items.contacts.hidecontacts.HiddenContactSurfaceMigration
import com.AARCNoa.zhiyou.features.items.system.AntiDetectionGuard
import com.AARCNoa.zhiyou.features.items.system.NativeAntiDetection
import com.AARCNoa.zhiyou.features.items.system.PreventXposedDetection
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.utils.HostInfo
import com.AARCNoa.zhiyou.utils.TargetProcesses
import com.AARCNoa.zhiyou.utils.VersionCompat
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.ui.RecyclerViewGuard
import com.AARCNoa.zhiyou.utils.android.showToast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.AARCNoa.zhiyou.utils.reflection.DexKit
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.measureTime

object FeaturesLoader {

    private const val TAG = "FeaturesLoader"

    /**
     * 惰性启动的 API 服务（全限定类名）。
     *
     * 这些服务要么没有 `onEnable`（纯工具调用，委托第一次被访问时按需读缓存即可），
     * 要么其 hook 只在有依赖方注册监听/菜单时才需要——注册入口已经调用
     * [ApiFeature.ensureStarted]。启动阶段不再创建它们，也不读它们的 dex 缓存。
     *
     * 未列入这里的 API 仍然同步启动（默认安全）：新加 API 时如果拿不准，不要加进来。
     */
    private val LAZY_API_CLASSES: Set<String> = setOf(
        // 无 onEnable 的工具型服务
        "com.AARCNoa.zhiyou.features.api.core.WeAppMsgApi",
        "com.AARCNoa.zhiyou.features.api.core.WeAuthApi",
        "com.AARCNoa.zhiyou.features.api.core.WeContactApi",
        "com.AARCNoa.zhiyou.features.api.core.WeContactLabelApi",
        "com.AARCNoa.zhiyou.features.api.core.WeConversationApi",
        "com.AARCNoa.zhiyou.features.api.core.WeGroupApi",
        "com.AARCNoa.zhiyou.features.api.core.WePaymentApi",
        "com.AARCNoa.zhiyou.features.api.core.WeServiceApi",
        "com.AARCNoa.zhiyou.features.api.core.WeTextStatusApi",
        "com.AARCNoa.zhiyou.features.api.net.WeNetSceneApi",
        // 注册/监听入口会 ensureStarted 的 hook 宿主
        "com.AARCNoa.zhiyou.features.api.core.WeDatabaseListenerApi",
        "com.AARCNoa.zhiyou.features.api.core.WeXmlParserApi",
        "com.AARCNoa.zhiyou.features.api.net.WeTransferApi",
        "com.AARCNoa.zhiyou.features.api.net.listener.WePacketDispatcher",
        "com.AARCNoa.zhiyou.features.api.ui.WeChatInputBarApi",
        "com.AARCNoa.zhiyou.features.api.ui.WeChatMessageContextMenuApi",
        "com.AARCNoa.zhiyou.features.api.ui.WeContactHeaderApi",
        "com.AARCNoa.zhiyou.features.api.ui.WeContactPrefsScreenApi",
        "com.AARCNoa.zhiyou.features.api.ui.WeConversationContextMenuApi",
        "com.AARCNoa.zhiyou.features.api.ui.WeHomeScreenPopupMenuApi",
        "com.AARCNoa.zhiyou.features.api.ui.WeMomentsContextMenuApi",
        "com.AARCNoa.zhiyou.features.api.ui.WeShortVideosShareMenuApi",
        "com.AARCNoa.zhiyou.features.api.ui.WeStartActivityApi",
    )

    private fun isLazyApi(feature: BaseFeature): Boolean =
        feature is ApiFeature && feature.javaClass.name in LAZY_API_CLASSES

    /**
     * 后台重扫期间被跳过的功能。它们此时没有可用的 DexKit 锚点，
     * [BaseFeature.enable] 会拒绝启动，等解析完成后再统一补启动。
     */
    private val resolutionPending: MutableSet<BaseFeature> =
        Collections.newSetFromMap(ConcurrentHashMap<BaseFeature, Boolean>())
    @Volatile
    private var resolutionRunning = false
    @Volatile
    private var resolutionTotal = 0

    /**
     * 锚点已从缓存恢复（或已解析）的功能。
     *
     * 惰性启动后，被关闭的功能不会在启动阶段读缓存；用户打开开关时，
     * [BaseFeature.enable] 会先经过 [prepareDexFor] 把缓存补上，避免「开关开了但 hook
     * 用的是占位符」这种静默失效。集合里存的是单例对象本身，线程安全即可。
     */
    private val preparedItems: MutableSet<IResolveDex> =
        Collections.newSetFromMap(ConcurrentHashMap<IResolveDex, Boolean>())

    /**
     * 尝试过加载/解析的功能。
     *
     * 诊断页需要区分「从未启用、根本没读过缓存」与「读了但锚点确实失效」：
     * 前者不能报红，后者必须报红。preparedItems 只代表成功，失败项记在这里。
     */
    private val attemptedItems: MutableSet<IResolveDex> =
        Collections.newSetFromMap(ConcurrentHashMap<IResolveDex, Boolean>())

    /**
     * 正在解析的功能。
     *
     * `resolveDex` 内部经常通过属性 getter 读取本功能的其它委托；getValue 会再次进入
     * [onDelegateAccess]。没有这个集合时，按需解析会无限递归。解析期间一律短路。
     */
    private val resolvingItems: MutableSet<IResolveDex> =
        Collections.newSetFromMap(ConcurrentHashMap<IResolveDex, Boolean>())

    /**
     * 本次进程内已经解析失败的功能。
     *
     * 只用于委托热路径短路：失败后每次 getValue 都重读缓存/重跑 DexKit 会把主线程拖死。
     * 用户主动开关、后台适配重试时仍会重新解析（[prepareDexFor] 不读这个集合）。
     */
    private val resolveFailedItems: MutableSet<IResolveDex> =
        Collections.newSetFromMap(ConcurrentHashMap<IResolveDex, Boolean>())

    /**
     * 适配期间被注册入口碰到、但还没来得及启动的惰性 API。
     *
     * 适配结束后统一解析缓存并补启动，避免「菜单项已注册、hook 没装」。
     */
    private val deferredLazyApis: MutableSet<ApiFeature> =
        Collections.newSetFromMap(ConcurrentHashMap<ApiFeature, Boolean>())

    /** 因依赖功能未就绪而推迟启动的功能（不只 API）。 */
    private val deferredEnableFeatures: MutableSet<BaseFeature> =
        Collections.newSetFromMap(ConcurrentHashMap<BaseFeature, Boolean>())

    private inline fun <T> withResolving(item: IResolveDex, block: () -> T): T {
        resolvingItems.add(item)
        try {
            return block()
        } finally {
            resolvingItems.remove(item)
        }
    }

    /**
     * 串行化 DexKit 解析。
     *
     * 启动期后台修复与用户点开开关时的按需解析可能同时发生；DexKitBridge 不保证线程安全，
     * 这里保证同一时刻只有一个功能在解析。
     */
    private val dexResolveLock = Any()

    /** 该功能是否尝试过加载（成功或失败），诊断页据此决定要不要把它算进锚点清单。 */
    fun wasAttempted(item: IResolveDex): Boolean = attemptedItems.contains(item)

    /**
     * 自检页专用：把本次已实例化的功能缓存一次性补读，避免把「没加载过」误报成「锚点失效」。
     *
     * 只读缓存，不触发 DexKit 扫描；仍然只在用户主动打开自检/诊断页时发生。
     */
    fun ensureAllPrepared() {
        if (!TargetProcesses.isInMain) return
        val items = FeatureRuntime.instantiatedDex()
        attemptedItems.addAll(items)
        var loaded = 0
        items.forEach { item ->
            if (preparedItems.contains(item)) return@forEach
            val cache = runCatching { DexCacheManager.loadItemCacheChecked(item) }.getOrNull()
            if (cache != null) {
                val missing = runCatching { item.loadFromCache(cache.values) }.getOrDefault(emptySet())
                if (cache.valid && missing.isEmpty()) {
                    preparedItems.add(item)
                    loaded++
                }
            }
        }
        WeLogger.d(TAG, "diagnostics cache warm-up: $loaded/${items.size}")
    }

    /**
     * 委托第一次被访问时的补水入口。
     *
     * 惰性启动后，关闭的功能既没有实例化也没有读缓存；但「对话归拢 → 文件夹头像」这类
     * 跨功能复用会直接访问另一个功能的 Dex 委托。若不在这里补水，对方拿到的是占位符，
     * 表现就是「开关开着，但某个子能力静默失效」。
     *
     * @return true 表示该委托以后不必再进入本方法（已就绪或已判定不再重试）；
     *         false 表示本次没准备好，下一次访问还要再试。委托把 true 缓存在自己的
     *         volatile 位里，`.method` / `.clazz` 的重复读取就不会再走三次并发查表。
     */
    internal fun onDelegateAccess(feature: BaseFeature): Boolean {
        // 非主进程的缓存已由 NonMainFeatures 在 startAll() 前读好；这里不登记也不补水。
        if (!TargetProcesses.isInMain) return true
        if (feature.name.isEmpty()) FeatureRuntime.register(feature)
        val item = feature as? IResolveDex ?: return true
        if (preparedItems.contains(item)) return true
        // resolveDex 内部会再读委托；解析中直接短路，否则会无限递归。
        if (resolvingItems.contains(item)) return false
        // 已经失败过的不在热路径上重试；用户开关 / 后台适配会走 prepareDexFor 再试。
        if (resolveFailedItems.contains(item)) return true
        val ok = prepareDexFor(feature)
        WeLogger.d(TAG, "on-demand delegate prepare: ${feature.displayName} ok=$ok")
        return ok
    }

    /** 注册入口在适配期间被调用：先记下来，适配结束后统一解析并补启动。 */
    internal fun onLazyStartDeferred(feature: ApiFeature) {
        if (!isLazyApi(feature)) return
        deferredLazyApis.add(feature)
        WeLogger.d(TAG, "lazy api deferred: ${feature.displayName}")
    }

    /** 依赖功能尚未就绪：适配结束后统一解析依赖并补启动。 */
    internal fun onEnableDeferred(feature: BaseFeature) {
        deferredEnableFeatures.add(feature)
        WeLogger.d(TAG, "feature deferred (dependencies): ${feature.displayName}")
    }

    /**
     * 确保本功能在 onEnable 里直接复用的功能缓存已就绪。
     *
     * 只做缓存准备，不调用依赖的 startup()：共享能力（如头像渲染）不等于开启那个功能。
     */
    internal fun prepareDependenciesFor(feature: BaseFeature): Boolean {
        val deps = runCatching { feature.dexDependencies }.getOrDefault(emptyList())
        var ready = true
        deps.forEach { dep ->
            // 直接引用得到的单例可能还没有 name；先补元数据，否则缓存路径会退化成 ".json"。
            FeatureRuntime.register(dep)
            if (dep.name.isEmpty()) {
                WeLogger.w(TAG, "dex dependency without metadata: ${dep.javaClass.name}")
                ready = false
                return@forEach
            }
            if (dep is IResolveDex && !prepareDexFor(dep)) ready = false
        }
        return ready
    }

    /**
     * 启动阶段完成后（或用户打开开关时）确保该功能的 Dex 委托已就绪。
     *
     * @return true 可以继续 [BaseFeature.enable]；false 表示当前还不能启动。
     */
    internal fun prepareDexFor(feature: BaseFeature): Boolean {
        val item = feature as? IResolveDex ?: return true
        if (preparedItems.contains(item)) return true
        attemptedItems.add(item)
        // 非主进程在 [loadFeatures] 里已经按白名单读过缓存；这里不再重复读，
        // 也不引入解析流程（非主进程没有 DexKit 修复任务）。
        if (!TargetProcesses.isInMain) return true

        // 正在后台修复、且就在当前批次里的功能：AlwaysOn / 设置入口允许带病先启动，
        // 其余等待解析完成。不在批次里的功能照常走缓存/同步解析——它们通常只是被
        // 另一个已开启功能直接引用，不能因为别的功能在修复就被无限期推迟。
        if (resolutionRunning && resolutionPending.contains(feature)) {
            return feature is AlwaysOnFeature || feature is WeSettingsInjector
        }

        val cache = runCatching { DexCacheManager.loadItemCacheChecked(item) }.getOrNull()
        if (cache != null) {
            val missing = runCatching { item.loadFromCache(cache.values) }.getOrDefault(emptySet())
            if (cache.valid && missing.isEmpty()) {
                preparedItems.add(item)
                return true
            }
        }

        // 惰性 API 在后台适配期间不做同步 DexKit 解析：它多半只是被某个启动中功能的
        // 注册入口提前碰到，没必要为了一个菜单项把主线程卡几秒。先返回 false，
        // 适配结束后 handleBrokenItems 会统一补启动。
        if (resolutionRunning && feature is ApiFeature && isLazyApi(feature)) {
            WeLogger.d(TAG, "defer lazy api ${feature.displayName}: dex resolution in progress")
            return false
        }

        // 缓存缺失/失效：只在这一个功能第一次被使用时发生（首次安装或微信升级后）。
        // 同步解析一次，之后写盘，后续启动直接走缓存。
        return resolveDexNow(item, feature)
    }

    private fun resolveDexNow(item: IResolveDex, feature: BaseFeature): Boolean {
        // 直接调用路径也要防重入；主要入口已由 onDelegateAccess 短路。
        if (resolvingItems.contains(item)) return false
        if (Preferences.noDexResolve) {
            resolveFailedItems.add(item)
            return false
        }
        val bridge = runCatching { DexKit }.getOrNull() ?: run {
            resolveFailedItems.add(item)
            return false
        }
        return runCatching {
            val elapsed = measureTime {
                synchronized(dexResolveLock) {
                    withResolving(item) { item.resolveAllDex(bridge) }
                }
            }
            DexCacheManager.saveItemCache(item)
            preparedItems.add(item)
            resolveFailedItems.remove(item)
            WeLogger.d(TAG, "on-demand dex resolved: ${feature.displayName} in $elapsed")
            true
        }.getOrElse {
            resolveFailedItems.add(item)
            WeLogger.e(TAG, "on-demand dex resolve failed: ${feature.displayName}", it)
            false
        }
    }

    /** 该功能是否正在等待 DexKit 解析；等待期间 onEnable 里的 hook 会被静默跳过。 */
    internal fun isAwaitingDexResolution(feature: BaseFeature): Boolean =
        resolutionRunning && feature !is WeSettingsInjector && feature !is AlwaysOnFeature &&
            resolutionPending.contains(feature)

    /** 首次安装/缓存失效后是否仍在后台解析锚点；界面据此显示「正在适配」。 */
    val isResolving: Boolean
        get() = resolutionRunning

    /** 适配进度：已完成 / 总数；未在适配时为 null。 */
    val resolutionProgress: Pair<Int, Int>?
        get() {
            if (!resolutionRunning) return null
            val total = resolutionTotal
            if (total <= 0) return 0 to 0
            return (total - resolutionPending.size).coerceIn(0, total) to total
        }

    /** 上次弹「加载完成」的 elapsedRealtime，用于节流。 */
    private const val KEY_STARTUP_TOAST_AT = "toast_startup_at"

    fun loadFeatures() {
        // 非主进程（push / appbrand）只启动白名单里的少数功能，且**绝不访问** FeaturesProvider：
        // 那个列表一被读取就会实例化全部功能对象。实测 push 进程因此从 108MB 涨到 307MB，
        // 在这类内存吃紧的机器上会被 LMK 反复杀死，微信连接池随之卡在 CLOSE-WAIT，发消息全红。
        if (!TargetProcesses.isInMain) {
            val items = NonMainFeatures.itemsForCurrentProcess()
            // 白名单功能同样要靠缓存把 hook 目标还原出来，否则 hookBefore 拿到的是占位符，
            // 功能会"启动成功但完全没反应"——这是最难发现的一种失效。
            var loaded = 0
            items.filterIsInstance<IResolveDex>().forEach { item ->
                // 白名单里列的是「本进程可能用到的功能」，不代表用户已开启；
                // 未开启的功能主进程不会为它解析/写 dex 缓存，这里查不到缓存是正常状态，
                // 不应每次 appbrand 启动都打 W 日志误导排查。
                if (item is SwitchFeature && !item.effectiveEnabled) return@forEach
                val name = (item as? BaseFeature)?.name ?: "?"
                val path = runCatching { DexCacheManager.cachePathFor(item) }.getOrElse { "?" }
                val exists = runCatching { java.io.File(path).exists() }.getOrDefault(false)
                val cache = runCatching { DexCacheManager.loadItemCache(item) }.getOrNull()
                if (cache != null) {
                    runCatching { item.loadFromCache(cache) }
                        .onFailure { WeLogger.e(TAG, "loadFromCache failed: $name", it) }
                    loaded++
                }
                // 只在缓存不可用时打一行。正常情况每个进程启动都会刷「exists=true
                // cacheLoaded=true」这种必然成立的内容，属于排查期的脚手架。
                if (!exists || cache == null) {
                    WeLogger.w(
                        TAG,
                        "白名单 $name 的 dex 缓存不可用：exists=$exists cacheLoaded=${cache != null} path=$path",
                    )
                }
            }
            WeLogger.d(TAG, "非主进程：${items.size} 个白名单功能，还原 $loaded 份 dex 描述符")
            NonMainFeatures.startAll()
            return
        }

        // 主进程先装崩溃防护：微信 8.0.80 的 RecyclerView 在嵌套 ScrollView 里布局时，
        // 原生 header / 异步刷新留下的无效 child 会让 scrapOrRecycleView 对 null 调
        // shouldIgnore()，整进程崩溃。该 hook 不改变任何返回值，只清理非法 child。
        runCatching { RecyclerViewGuard.install() }
            .onFailure { WeLogger.w(TAG, "RecyclerView 崩溃防护启动失败", it) }

        // 只读构建期元数据：不会创建任何功能对象，也不会加载功能类。
        val allMetas = FeaturesProvider.ALL_META
        // 旧版本「密友各隐藏面默认开启」的兼容：只改已有隐藏名单的用户，新安装不写任何开关。
        runCatching { HiddenContactSurfaceMigration.migrateLegacyDefaults() }
            .onFailure { WeLogger.e(TAG, "密友隐藏面默认值迁移失败", it) }
        // 早期迁移会读 feature.name；惰性启动后对象不再由 ALL_HOOK_ITEMS 预赋值，先补元数据。
        runCatching {
            FeatureRuntime.register(NativeAntiDetection)
            FeatureRuntime.register(PreventXposedDetection)
        }.onFailure { WeLogger.w(TAG, "早期功能元数据注册失败", it) }
        runCatching { NativeAntiDetection.resetAfterUpgradeIfNeeded() }
            .onFailure { WeLogger.e(TAG, "防检测覆盖关闭迁移失败", it) }
        // 统一防检测的 native 部分不依赖 DexKit：首次安装/缓存重建期间 guard 还在等待
        // 锚点解析（不会 enable），若只靠它写 flag，native_init 会一直读不到标记。
        // 这里先把标记和 native 钩子落地，避免「开关默认开启但没生效」的空窗。
        runCatching { NativeAntiDetection.syncOnStartup(AntiDetectionGuard.effectiveEnabled) }
            .onFailure { WeLogger.e(TAG, "防检测 native 启动同步失败", it) }

        // 惰性启动清单：API 默认需要；开关类只加载「用户真的开了」的；
        // 内置常驻由 FeatureMeta.builtIn 兜底。关闭的功能完全不实例化、不读缓存。
        val startupMetas = selectStartupMetas(allMetas)
        val startupFeatures = startupMetas.mapNotNull { meta ->
            runCatching { FeatureRuntime.instanceOf(meta) }
                .onFailure { WeLogger.e(TAG, "instantiate failed for ${meta.name}", it) }
                .getOrNull()
        }
        val dependencyFeatures = startupFeatures
            .flatMap { feature ->
                runCatching { feature.dexDependencies }.getOrDefault(emptyList())
            }
            .filter { it !in startupFeatures }
            .distinct()
        dependencyFeatures.forEach { FeatureRuntime.register(it) }
        val dependencyDexItems = dependencyFeatures
            .filterIsInstance<IResolveDex>()
            .filter { item ->
                val named = (item as BaseFeature).name.isNotEmpty()
                if (!named) WeLogger.w(TAG, "dex dependency without metadata: ${item.javaClass.name}")
                named
            }
        val allDexItems = (startupFeatures.filterIsInstance<IResolveDex>() + dependencyDexItems).distinct()
        attemptedItems.addAll(allDexItems)

        verifyNonMainRegistry(allMetas)

        // 一次读盘完成「校验 + 恢复」：以前是 getOutdatedItems（逐项读 JSON 校验）之后再
        // loadDescriptorsFromCache（逐项再读一遍），289 个功能就是 578 次文件读 + JSON 解析，
        // 全部压在启动的主线程上。现在合并成一遍（见 DexCacheManager.loadItemCacheChecked），
        // 而且只处理本次真正要启动的功能。
        val allBrokenItems = loadDescriptorsFromCache(allDexItems)
        WeLogger.d(TAG, "dex cache: ${allDexItems.size - allBrokenItems.size}/${allDexItems.size} 项可直接使用")

        if (allBrokenItems.isNotEmpty()) {
            if (!Preferences.noDexResolve && TargetProcesses.isInMain) {
                resolutionPending.clear()
                resolutionPending.addAll(allBrokenItems.filterIsInstance<BaseFeature>())
                resolutionTotal = resolutionPending.size
                resolutionRunning = true
            }
            handleBrokenItems(allBrokenItems)
        }

        val timings = ArrayList<Pair<String, Long>>(startupFeatures.size)
        val elapsed = measureTime {
            startupFeatures.forEach { feature ->
                val isBroken = feature is IResolveDex && allBrokenItems.contains(feature)

                // 当前微信版本已不支持的功能（微信把这部分实现删掉了）：完全不启动，
                // 即便旧配置里开关仍是开着的。unavailableReason 必须是稳定判定（版本号），
                // 不能用 DexKit 解析状态——解析未完成时同样为 true，会误跳过。
                if (feature is SwitchFeature && feature.unavailableReason != null) {
                    // 属于正常分支（该功能就是为本版本准备的），设置页也会展示原因，不再占 I 级。
                    WeLogger.d(TAG, "skipping ${feature.name} — 当前微信版本不支持：${feature.unavailableReason}")
                    return@forEach
                }

                if (isBroken && feature !is WeSettingsInjector && feature !is AlwaysOnFeature) {
                    WeLogger.w(TAG, "skipping ${feature.name} — incomplete cache, awaiting re-resolution")
                    return@forEach
                }

                // 单个 feature 启动失败绝不能中断整轮加载：之前没有隔离，任何一个 feature
                // 在 startup() 里抛异常，排在它后面的功能（含各类 API 服务）就全都不会启动，
                // 表现成「开关是开的但功能没反应」。
                val took = measureTime {
                    runCatching { feature.startup() }
                        .onFailure { WeLogger.e(TAG, "startup failed for ${feature.displayName}", it) }
                }
                timings += feature.displayName to took.inWholeMicroseconds
            }
        }
        WeLogger.d(TAG, "enabling all hook items took $elapsed")
        // 惰性启动的收益需要可对比的数字：元数据总数 / 实际选中 / 实际实例化 / 读缓存的项。
        WeLogger.d(
            TAG,
            "startup plan: meta=${allMetas.size}, selected=${startupMetas.size}, " +
                "instantiated=${FeatureRuntime.instantiated().size}, dex=${allDexItems.size}, " +
                "cacheReady=${allDexItems.size - allBrokenItems.size}"
        )
        timings.sortedByDescending { it.second }.take(10).forEach { (name, us) ->
            if (us >= 1_000) WeLogger.d(TAG, "  slow startup: $name ${us / 1000.0}ms")
        }

        logUnresolvedDelegates(
            allDexItems,
            autoRepairPending = allBrokenItems.isNotEmpty() && !Preferences.noDexResolve && TargetProcesses.isInMain,
        )

        maybeShowStartupToast()
    }

    /**
     * 启动清单：只列出「本次启动必须创建」的功能元数据。
     *
     * - [FeatureKind.API]：默认启动；[LAZY_API_CLASSES] 里的服务由依赖方首次使用时启动；
     * - [FeatureKind.SWITCH] / [FeatureKind.CLICKABLE]：只看偏好，用户没开就不创建；
     * - hidden 的内部功能：由统一防检测等常驻入口直接调用 [BaseFeature.enable]，
     *   必须先实例化并读好缓存，否则会被误当成「未开启」而漏初始化；
     * - [FeatureKind.OTHER]：没有已知实现，保守启动（目前项目内为空）。
     */
    private fun selectStartupMetas(all: List<FeatureMeta>): List<FeatureMeta> {
        val out = ArrayList<FeatureMeta>(all.size)
        for (meta in all) {
            when (meta.kind) {
                // API 默认启动；惰性服务等依赖方第一次真正使用（注册入口/委托访问）时再启动。
                FeatureKind.API -> if (meta.className !in LAZY_API_CLASSES) out += meta
                FeatureKind.SWITCH, FeatureKind.CLICKABLE ->
                    if (meta.builtIn || meta.hidden || meta.enabledByPreference()) out += meta
                FeatureKind.OTHER -> out += meta
            }
        }
        return out
    }

    /**
     * 「加载完成」提示。只在**用户把微信拉到前台**时弹：
     * 进程被系统回收后由 push 服务拉起时 importance = SERVICE(300)，
     * 这种后台重启不该提示，否则一次内存回收循环就会看成「模块反复重载」。
     * 另外做 60s 节流，极端情况下最多每分钟一条。
     */
    private fun maybeShowStartupToast() {
        if (!TargetProcesses.isInMain) return
        if (!Preferences.showStartupToast) return
        val app = runCatching { HostInfo.application }.getOrNull()
        if (app == null) {
            WeLogger.d(TAG, "startup toast skipped: no application")
            return
        }
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching {
                val now = SystemClock.elapsedRealtime()
                val last = WePrefs.getLongOrDef(KEY_STARTUP_TOAST_AT, 0L)
                // last > now 说明设备重启过（elapsedRealtime 归零），按首次处理。
                if (last in 1..now && now - last < 60_000L) {
                    WeLogger.d(TAG, "startup toast skipped: shown ${(now - last) / 1000}s ago")
                    return@postDelayed
                }
                val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val importance = am?.runningAppProcesses
                    ?.firstOrNull { it.pid == Process.myPid() }
                    ?.importance
                if (importance != null &&
                    importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
                ) {
                    WeLogger.d(TAG, "startup toast skipped: background start (importance=$importance)")
                    return@postDelayed
                }
                WePrefs.putLong(KEY_STARTUP_TOAST_AT, now)
                WeLogger.d(TAG, "startup toast shown")
                if (isResolving) {
                    val p = resolutionProgress
                    showToast(
                        if (p != null) "${BuildConfig.BRAND} 正在适配微信版本（${p.first}/${p.second}），请稍候…"
                        else "${BuildConfig.BRAND} 正在适配微信版本，请稍候…"
                    )
                } else {
                    showToast("${BuildConfig.BRAND} 加载成功!")
                }
            }.onFailure { WeLogger.d(TAG, "startup toast skipped: ${it.message}") }
        }, 1_500L)
    }

    // ---------------------------------------------------------------------------

    /**
     * 校验 [NonMainFeatures] 白名单没有漏登记。
     *
     * 任何 `targetProcessMask` 含非主进程位的功能，都必须出现在白名单里；漏了会导致它在
     * push / appbrand 静默不启动——这种失效没有报错，只能靠这里的启动日志发现。
     */
    private fun verifyNonMainRegistry(allMetas: List<FeatureMeta>) {
        runCatching {
            // 用构建期标记做静态校验，避免为了读 targetProcessMask 而实例化全部功能。
            val declared = allMetas
                .filter { it.nonMainProcess }
                .map { it.className }
                .toSet()
            val registered = NonMainFeatures.registeredClasses.map { it.name }.toSet()
            val missing = declared - registered
            if (missing.isNotEmpty()) {
                WeLogger.e(
                    TAG,
                    "非主进程功能未登记白名单：${missing.joinToString { it.substringAfterLast('.') }}；" +
                        "这些功能在 push/appbrand 不会启动，请补进 NonMainFeatures"
                )
            }
        }.onFailure { WeLogger.e(TAG, "非主进程白名单校验失败", it) }
    }

    /**
     * 把「DexKit 没找到的方法」按功能汇总成几条日志。
     *
     * 这些 key 对应的 hook 会在 [BaseFeature.hookBefore] / [BaseFeature.hookAfter] 里被静默跳过，
     * 表现就是「开关是开的但功能没反应」。以前只能把 cache/dex 的 JSON 拉下来逐个比对才能发现，
     * 现在启动时直接打出来，微信改版后一眼就能看出哪些功能需要重新适配。
     */
    private fun logUnresolvedDelegates(items: List<IResolveDex>, autoRepairPending: Boolean = false) {
        val report = items.mapNotNull { item ->
            val missing = item.dexDelegates.filter { it.isPlaceholder }.map { it.key }
            if (missing.isEmpty()) null
            else ((item as? BaseFeature)?.displayName ?: item.javaClass.simpleName) to missing
        }
        if (report.isEmpty()) {
            WeLogger.d(TAG, "DexKit 解析完整：所有 hook 目标均已找到")
            return
        }
        // 已登记 supersededAnchors 的锚点是「旧版路径、新版已有替代实现」；
        // 整个功能被判定为「当前微信版本不支持」的，也不算待适配。
        val superseded = items.sumOf { item ->
            val base = item as? BaseFeature
            val declared = base?.supersededAnchors.orEmpty()
            val wholeDisabled = runCatching { base?.unavailableReason != null }.getOrDefault(false)
            item.dexDelegates.count { it.isPlaceholder && (wholeDisabled || it.key in declared) }
        }
        val total = report.sumOf { it.second.size }
        val realMissing = total - superseded
        // 待适配为 0 时只是「有锚点走了替代路径」的信息，不该计进日志页的告警数；
        // 真的有待适配的锚点才升级为 W。
        val summary = "DexKit 未解析 $total 个方法（已由新路径替代 $superseded 个，" +
            "实际待适配 $realMissing 个），涉及 ${report.size} 个功能"
        when {
            realMissing == 0 -> WeLogger.d(TAG, summary)
            // 首次安装 / 缓存失效：这些还没解析过，后台会自动适配，不能当「待适配」报警。
            autoRepairPending -> WeLogger.d(
                TAG,
                "DexKit 待解析 $realMissing 个方法（缓存未就绪，后台自动适配中），涉及 ${report.size} 个功能",
            )
            else -> WeLogger.w(TAG, summary)
        }
        // 明细只在排查时看，降到 debug：否则每次冷启动会固定刷 1 条汇总 + N 条明细的告警。
        report.forEach { (name, keys) ->
            WeLogger.d(TAG, "  · $name：${keys.joinToString("、")}")
        }
    }

    // ---------------------------------------------------------------------------

    /**
     * 逐项读缓存并恢复委托状态。
     *
     * - 某个委托的 key 缺失 → 其他委托不受影响，仍正常加载；该 item 记为待修复。
     * - hash 与构建期不一致（resolveDex 实现变了）→ 同样只是记为待修复。
     * - 缓存文件不存在 / 读取失败 → 删除损坏文件，整个 item 记为待修复。
     *
     * @return 需要 DexKit 重新扫描的 item。
     */
    private fun loadDescriptorsFromCache(items: List<IResolveDex>): List<IResolveDex> {
        val brokenItems = mutableListOf<IResolveDex>()

        for (item in items) {
            val base = item as? BaseFeature
            val path = base?.displayName ?: item.javaClass.simpleName
            val cache = try {
                DexCacheManager.loadItemCacheChecked(item)
            } catch (e: Exception) {
                WeLogger.e(TAG, "cache load failed for $path", e)
                null
            }

            if (cache == null) {
                WeLogger.w(TAG, "cache missing/corrupt for $path")
                runCatching { DexCacheManager.deleteCache(item) }
                brokenItems += item
                continue
            }

            // 即使整体判定为失效，也先把能用的委托恢复出来：WeSettingsInjector 这类
            // 允许带病启动的功能，至少能拿到一部分锚点。
            val missingKeys = item.loadFromCache(cache.values)
            if (!cache.valid || missingKeys.isNotEmpty()) {
                // 两种失效原因要分开说：hash 变了（改了 resolveDex）时 missing 往往是空的，
                // 旧文案会打成「loaded 48/48, missing: []」，看起来像误报。
                val total = item.dexDelegates.size
                WeLogger.w(
                    TAG,
                    "$path: 缓存需重新解析（valid=${cache.valid}, " +
                        "loaded ${total - missingKeys.size}/$total, missing=$missingKeys）"
                )
                brokenItems += item
            } else {
                // 缓存完整：本次启动可以直接 enable，不必再走 prepareDexFor 的补读。
                preparedItems.add(item)
            }
        }

        return brokenItems
    }

    private fun handleBrokenItems(brokenItems: List<IResolveDex>) {
        if (Preferences.noDexResolve) return
        if (!TargetProcesses.isInMain) return

        // 不再弹「DEX 适配」对话框：这条路本来就是自动修复，弹窗只增加了「点重启」这一步。
        // 改成后台静默修复 + 结束时一条 toast，失败才提示用户看日志。
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            val bridge = runCatching { DexKit }.getOrNull()
            if (bridge == null) {
                WeLogger.w(TAG, "DexKit 不可用，跳过后台修复")
                return@launch
            }

            var repaired = 0
            val failed = mutableListOf<String>()
            // 解析成功但缓存没落盘的：功能可用，只是下次启动还要再解析一遍。
            // 单列出来，不再混进「适配失败」，也不影响补启用。
            val saveFailed = mutableListOf<String>()
            // 本次启动解析成功的项目。解析前它们被当作 broken 跳过，onEnable 从未执行；
            // 用户在解析完成前打开开关时，[BaseFeature.enable] 会拒绝启动并等待解析，
            // 所以下面只补「还没启动」的。
            val resolvedItems = mutableListOf<IResolveDex>()
            // 修复项里有 API 服务时，部分服务需要赶在微信第一次调用前挂 hook，
            // 晚挂只能覆盖后续调用，提示里保留重启建议。
            var apiRepaired = false
            brokenItems.forEach { item ->
                val name = (item as? BaseFeature)?.displayName ?: item.javaClass.simpleName
                val resolved = runCatching {
                    synchronized(dexResolveLock) {
                        withResolving(item) { item.resolveAllDex(bridge) }
                    }
                }
                (item as? BaseFeature)?.let { resolutionPending.remove(it) }
                resolved.onFailure {
                    failed += name
                    resolveFailedItems.add(item)
                    WeLogger.e(TAG, "自动适配失败: $name", it)
                }
                if (resolved.isFailure) return@forEach

                repaired++
                resolvedItems += item
                preparedItems.add(item)
                resolveFailedItems.remove(item)
                if (item is ApiFeature) apiRepaired = true
                // 「解析成功」与「落盘成功」是两件事：前者决定功能能不能启用，
                // 后者只决定下次启动要不要重新解析。写盘失败不能拦着功能启用。
                if (DexCacheManager.saveItemCache(item)) {
                    WeLogger.i(TAG, "已自动适配: $name")
                } else {
                    saveFailed += name
                    WeLogger.w(TAG, "已自动适配但缓存未写入: $name")
                }
            }

            // 解析已结束，后续 startup() 不再被等待逻辑拦住。
            resolutionPending.clear()

            // 补启动放主线程：与 loadFeatures() 调 startup() 的线程保持一致。
            // 顺序不能反：SwitchFeature 的 onEnable 会向 API 服务注册监听/查询，
            // API 先启动，功能才能拿到可用的服务。
            if (resolvedItems.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    // 内置常驻功能已经先启动了，这里只补它依赖 DexKit 的部分。
                    resolvedItems.forEach { (it as? AlwaysOnFeature)?.onAnchorsResolved() }
                    // 设置入口是例外：启动时锚点未解析会跳过注入，且不参与下面的 startup()
                    // 重跑（会重复挂 LauncherUI）。这里只补注入本身，入口不必等微信重启。
                    if (resolvedItems.any { it === WeSettingsInjector }) {
                        runCatching { WeSettingsInjector.retryInjectionAfterDexResolved() }
                            .onFailure { WeLogger.w(TAG, "设置入口补注入失败", it) }
                    }
                    resolvedItems.filterIsInstance<ApiFeature>()
                        .filter { it !== WeSettingsInjector && !it.isActive }
                        .forEach { api ->
                            runCatching { api.startup() }
                                .onFailure { WeLogger.w(TAG, "自动启用失败: ${api.displayName}", it) }
                            if (api.isActive) {
                                WeLogger.i(TAG, "已自动启用: ${api.displayName}")
                            } else {
                                WeLogger.w(TAG, "自动启用未生效: ${api.displayName}")
                            }
                        }
                    resolvedItems.filterIsInstance<SwitchFeature>()
                        .filter {
                            it.unavailableReason == null && it.effectiveEnabled && !it.isActive
                        }
                        .forEach { feature ->
                            runCatching { feature.startup() }
                                .onFailure { WeLogger.w(TAG, "自动启用失败: ${feature.displayName}", it) }
                            if (feature.isActive) {
                                WeLogger.i(TAG, "已自动启用: ${feature.displayName}")
                            } else {
                                WeLogger.w(TAG, "自动启用未生效: ${feature.displayName}")
                            }
                        }
                }
            }

            // 适配期间被推迟启动的功能：惰性 API + 依赖未就绪的功能。
            // 先按需解析缓存（仍在 IO 线程），再回主线程补启动；解析期间同样防重入。
            val deferred = LinkedHashSet<BaseFeature>(
                deferredLazyApis.size + deferredEnableFeatures.size
            )
            deferred.addAll(deferredLazyApis)
            deferred.addAll(deferredEnableFeatures)
            deferredLazyApis.clear()
            deferredEnableFeatures.clear()
            val deferredReady = ArrayList<BaseFeature>(deferred.size)
            deferred.forEach { feature ->
                val item = feature as? IResolveDex
                if (item == null || preparedItems.contains(item)) {
                    deferredReady += feature
                    return@forEach
                }
                val resolved = runCatching {
                    synchronized(dexResolveLock) {
                        withResolving(item) { item.resolveAllDex(bridge) }
                    }
                }
                if (resolved.isSuccess) {
                    preparedItems.add(item)
                    resolveFailedItems.remove(item)
                    if (DexCacheManager.saveItemCache(item)) {
                        WeLogger.i(TAG, "已适配推迟功能: ${feature.displayName}")
                    } else {
                        WeLogger.w(TAG, "推迟功能已适配但缓存未写入: ${feature.displayName}")
                    }
                    deferredReady += feature
                } else {
                    resolveFailedItems.add(item)
                    WeLogger.e(
                        TAG,
                        "推迟功能适配失败: ${feature.displayName}",
                        resolved.exceptionOrNull() ?: IllegalStateException("unknown resolve failure"),
                    )
                }
            }
            // 适配阶段结束；后续 startup()/委托访问不再被等待逻辑或惰性 defer 拦住。
            resolutionRunning = false
            if (deferredReady.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    deferredReady.filter { it !is WeSettingsInjector && !it.isActive }
                        .forEach { feature ->
                            runCatching { feature.enable() }
                                .onFailure { WeLogger.w(TAG, "推迟功能补启动失败: ${feature.displayName}", it) }
                            if (feature.isActive) {
                                WeLogger.i(TAG, "已补启动功能: ${feature.displayName}")
                            } else {
                                WeLogger.w(TAG, "推迟功能补启动未生效: ${feature.displayName}")
                            }
                        }
                }
            }

            // 版本兼容性只在「修复完之后仍然解析不到」时才提示。
            //
            // 修复前判会把「微信升级后首次启动」误报成不兼容：那一刻 dex 缓存的 key 全变，
            // 每一项都要重新解析，失效功能数等于功能总数，直接命中最高档
            // 「兼容性较差，N/N 个功能暂未适配」并弹提示 —— 实际几秒后就适配完了。
            // 只统计本次实际加载过的功能：惰性启动后，从未开启的功能连缓存都没读过，
            // 把它们算进「待适配」会凭空多出几十个红叉。
            val allItems = FeatureRuntime.instantiatedDex()
                .filter { preparedItems.contains(it) || brokenItems.contains(it) }
            val stillBroken = countFeaturesNeedingAdaptation(allItems)
            val compatible = reportCompatibility(stillBroken, allItems.size)

            val restartHint = if (apiRepaired) "，部分服务需重启微信后完全生效" else ""
            val message = when {
                !compatible -> "当前微信版本部分功能暂未适配，等待模块更新"
                repaired == 0 && failed.isEmpty() -> null
                failed.isEmpty() && saveFailed.isEmpty() -> "已自动适配 $repaired 个功能$restartHint"
                failed.isEmpty() -> "已自动适配 $repaired 个功能，${saveFailed.size} 个缓存未写入$restartHint"
                repaired == 0 -> "${failed.size} 个功能适配失败，详见日志"
                else -> "$repaired 个已适配，${failed.size} 个失败（详见日志）$restartHint"
            }
            if (message != null) {
                withContext(Dispatchers.Main) { runCatching { showToast(message) } }
            }
        }.invokeOnCompletion {
            resolutionPending.clear()
            deferredLazyApis.clear()
            deferredEnableFeatures.clear()
            resolutionRunning = false
            resolutionTotal = 0
        }
    }

    /**
     * 还剩几个功能解析不到锚点。
     *
     * 口径与 [logUnresolvedDelegates] 一致：已登记 `supersededAnchors` 的旧锚点、
     * 以及整个功能被判为「当前版本不支持」的，都不算待适配。
     */
    private fun countFeaturesNeedingAdaptation(items: List<IResolveDex>): Int =
        items.count { item ->
            val base = item as? BaseFeature
            val wholeDisabled = runCatching { base?.unavailableReason != null }.getOrDefault(false)
            if (wholeDisabled) {
                false
            } else {
                val declared = base?.supersededAnchors.orEmpty()
                item.dexDelegates.any { it.isPlaceholder && it.key !in declared }
            }
        }

    /** 记录版本兼容性结论；不兼容时返回 false，由调用方决定是否提示用户。 */
    private fun reportCompatibility(failed: Int, total: Int): Boolean = try {
        val (compatible, message) = VersionCompat.checkCompatibility(failed, total)
        if (compatible) WeLogger.i(TAG, "版本兼容性: $message")
        else WeLogger.w(TAG, "版本兼容性警告: $message")
        compatible
    } catch (e: Throwable) {
        WeLogger.e(TAG, "版本兼容性检测异常", e)
        true
    }
}
