package com.AARCNoa.zhiyou.features.core

import com.AARCNoa.zhiyou.constants.Preferences
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.preferences.WePrefs
import java.util.concurrent.ConcurrentHashMap

/**
 * 功能类型。由 KSP 在构建期判定，运行期不需要再实例化就能区分。
 *
 * [CLICKABLE] 也继承 [SwitchFeature]，启动逻辑与 [SWITCH] 完全一致；
 * 分开只是为了设置页能正确显示齿轮/点击行为。
 */
enum class FeatureKind { API, SWITCH, CLICKABLE, OTHER }

/**
 * 构建期生成的功能元数据。
 *
 * 过去 [FeaturesProvider.ALL_HOOK_ITEMS] 一被读取就会实例化全部约 290 个功能对象，
 * 并让 131 个 DexKit 功能全部读缓存、首次安装全部解析锚点——这些工作几乎都花在
 * **用户根本没开**的功能上。这里把「功能是谁、叫什么、默认是否启用」提前到构建期，
 * 启动时只看元数据就能决定要不要创建实例。
 */
class FeatureMeta(
    val name: String,
    val categories: List<String>,
    val description: String,
    val kind: FeatureKind,
    /** 内置常驻：没有开关，启动即加载（见 [SwitchFeature.isBuiltIn]）。 */
    val builtIn: Boolean,
    /** 不在设置列表展示（见 [BaseFeature.hidden]）。 */
    val hidden: Boolean,
    /** 声明了非主进程 [SwitchFeature.targetProcessMask]，用于启动时校验白名单。 */
    val nonMainProcess: Boolean,
    /**
     * 全限定类名。刻意不保存 `Class` 引用：`Foo::class.java` 会触发类加载，
     * 290 个功能即使不实例化也会在启动时被加载一遍。类名只在日志/白名单校验里用字符串比较。
     */
    val className: String,
    private val factory: () -> BaseFeature,
) {
    fun newInstance(): BaseFeature = factory()

    /**
     * 给「被直接引用、尚未走构建期工厂」的单例补上元数据。
     *
     * 惰性启动后，关闭的功能不会从 `ALL_HOOK_ITEMS` 创建；别的功能直接写
     * `SomeFeature.xxx` 时，Kotlin 只会初始化这个 object，`name/categories/description`
     * 仍是空的。委托第一次被访问时会调用 [FeatureRuntime.register] 走这里补上。
     */
    fun applyTo(feature: BaseFeature) {
        if (feature.name.isEmpty()) {
            feature.name = name
            feature.categories = categories
            feature.description = description
        }
    }

    /**
     * 按当前偏好，是否需要在启动阶段加载。
     *
     * 只对 [FeatureKind.SWITCH] / [FeatureKind.CLICKABLE] 有意义；[FeatureKind.API]
     * 默认在启动阶段加载，少数惰性服务由 [FeaturesLoader] 的名单控制。
     *
     * 注意：构建期拿不到 `defaultEnabled` 的 getter 返回值，所以启动阶段无法像
     * [SwitchFeature.effectiveEnabled] 那样回落 `defaultEnabled`；默认开启项必须在
     * [DEFAULT_ENABLED] 里按 name 显式登记，否则会「开关默认开、启动却不加载」。
     * 未登记的覆盖仍按 false 处理（例如 HideModuleFromAppList 声明了 defaultEnabled=true，
     * 但不在名单里，启动阶段不会加载）。
     */
    fun enabledByPreference(): Boolean {
        if (builtIn) return true
        if (SwitchFeature.CATEGORY_WITH_MASTER_SWITCH in categories &&
            !Preferences.hiddenContactsMasterEnabled
        ) {
            return false
        }
        return WePrefs.getBoolOrDef(name, name in DEFAULT_ENABLED)
    }

    companion object {
        /**
         * 启动阶段按「默认开启」处理的功能名（必须与 `@Feature(name = ...)` 完全一致）。
         *
         * 只登记确实需要默认开启的能力；用户显式写过偏好时仍以存储值为准。名字同时是
         * 开关的落库键，改名前先确认迁移策略。
         */
        private val DEFAULT_ENABLED: Set<String> = setOf(
            // RiskScannerReqBufferService 在 :hotpot 上报 Java Root 状态；默认关闭等于裸奔。
            "风险扫描 Root 伪装",
        )
    }
}

/**
 * 已实例化的功能注册表。
 *
 * 所有功能都是 Kotlin `object`，同一元数据无论从启动路径、设置页还是热重载取实例，
 * 拿到的都是同一个对象。注册表只负责：
 * - 按需创建（[instanceOf]）；
 * - 让诊断/自检页面能拿到「本次确实加载过」的功能，而不是强迫实例化全部。
 */
object FeatureRuntime {

    private val instances = ConcurrentHashMap<String, BaseFeature>()

    /** 类名 → 元数据；只用于给「直接引用」的单例补 name/categories/description。 */
    private val metaByClass: Map<String, FeatureMeta> by lazy {
        FeaturesProvider.ALL_META.associateBy { it.className }
    }

    /**
     * 登记一个被直接引用的功能单例，并在必要时补上构建期元数据。
     *
     * 只应在主进程调用：非主进程刻意不读 `FeaturesProvider.ALL_META`，
     * 那边的 name/categories 由 [NonMainFeatures] 手工补。
     */
    fun register(feature: BaseFeature) {
        if (feature.name.isEmpty()) {
            metaByClass[feature.javaClass.name]?.applyTo(feature)
        }
        if (feature.name.isNotEmpty()) {
            instances.putIfAbsent(feature.name, feature)
        }
    }

    /** 取实例；未创建过则用构建期工厂创建并登记。 */
    fun instanceOf(meta: FeatureMeta): BaseFeature =
        instances.getOrPut(meta.name) { meta.newInstance() }

    /** 只查已创建的实例，不触发创建。 */
    fun peek(name: String): BaseFeature? = instances[name]

    /** 本次进程已实例化的功能（含设置页打开后创建的）。 */
    fun instantiated(): List<BaseFeature> = instances.values.toList()

    /** 已实例化且需要 DexKit 的功能，供启动日志与后台修复统计使用。 */
    fun instantiatedDex(): List<IResolveDex> = instances.values.filterIsInstance<IResolveDex>()
}
