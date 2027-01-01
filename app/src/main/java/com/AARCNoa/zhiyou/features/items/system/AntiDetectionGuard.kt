package com.AARCNoa.zhiyou.features.items.system

import android.os.Debug
import android.provider.Settings
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.core.AlwaysOnFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.security.ByteChannelPolicy
import com.AARCNoa.zhiyou.security.InfoPolicy
import com.AARCNoa.zhiyou.security.SofttypePolicy
import com.AARCNoa.zhiyou.utils.TargetProcesses
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.reflection.ClassLoaders
import dev.ujhhgtg.reflekt.reflekt
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 统一防检测出口。
 *
 * Java 侧覆盖：
 * 1. 在 `WCProbe$Info` 的静态方法上改写返回值：`q/a/p` 固定为干净值；`o` 的逗号分隔
 *    maps 文本按模块/框架特征过滤（覆盖 `ClientCheckHook` 与 `zh0/v.Cg` → cmd 771 两条上报链）。
 * 2. 拦 `ClientCheckConsistency` 的任意文件 MD5/大小查询：只拦 root/模块特征路径，
 *    `@` 前缀的微信自身 APK 校验照常放行。
 * 3. 在 softtype 拼接函数的返回值上做标签净化 —— 覆盖只存在于 Java 内联的检查
 *    （mock_location、Debugger、QEMU、RecentTasks）。
 *
 * 不在 native 层逐个 hook libc：`libwechatnormsg.so` 自带 svc shim，libc hook 对它无效。
 * native 侧的 GetWCProbeAPI / 属性 spoof 由 NativeAntiDetection 的 Rust 部分负责。
 */
@Feature(
    name = "统一防检测",
    categories = ["系统与隐私"],
    description = "内置常驻：Java 出口改写 normsg 结果（Root/Magisk/多开/模拟器/调试器/softtype），" +
        "并同时安装 native 层钩子与 GetWCProbeAPI vtable 替换。不提供开关",
)
object AntiDetectionGuard : SwitchFeature(), IResolveDex, AlwaysOnFeature {

    /** 放在「设置」页，不再出现在功能列表。 */
    override val hidden: Boolean
        get() = true

    /** 内置常驻：不渲染开关、不受历史偏好影响，启动即启用。 */
    override val isBuiltIn: Boolean
        get() = true

    /**
     * 主进程 + `:hotpot`（NormsgDataService / RiskScannerReqBufferService）。
     *
     * 非主进程只装 Java 出口 hook；native 钩子已由 `native_init` 在库加载时装好，
     * Tinker 检测只在主进程发生，因此 `onEnable` 里只在主进程拉起这两个子层。
     */
    override val targetProcessMask: Int
        get() = TargetProcesses.PROC_MAIN or TargetProcesses.PROC_HOTPOT

    private const val TAG = "AntiDetectionGuard"
    private const val INFO_CLASS = "com.tencent.mm.normsg.WCProbe\$Info"

    // ── DexKit 锚点：优先按类名+方法名，微信改版时只需改这里 ──

    private val methodInfoQ by dexMethod {
        matcher {
            declaredClass { className = INFO_CLASS }
            name = "q"
            paramCount = 0
            returnType = "boolean"
        }
    }

    private val methodInfoA by dexMethod {
        matcher {
            declaredClass { className = INFO_CLASS }
            name = "a"
            paramCount = 0
            returnType = "boolean"
        }
    }

    private val methodInfoP by dexMethod {
        matcher {
            declaredClass { className = INFO_CLASS }
            name = "p"
            paramCount = 0
            returnType = "boolean"
        }
    }

    /**
     * `Info.o(String, boolean)`：maps/PID 扫描文本。
     *
     * 8.0.81 dex 签名：`(Ljava/lang/String;Z)Ljava/lang/String;`（静态）。
     * 唯一 Java 调用方是 `plugin/normsg/e.ic`，被 `ClientCheckHook` 与 `zh0/v.Cg` 共用；
     * 两者都传 `(",", false)`，因此输出是逗号分隔列表。8.0.80 同名同签名，锚点通用。
     */
    private val methodInfoO by dexMethod {
        matcher {
            declaredClass { className = INFO_CLASS }
            name = "o"
            paramCount = 2
            returnType = "java.lang.String"
        }
    }

    /**
     * 8.0.81 新增的 `ClientCheckConsistency` 文件预言机：`o61/u.a(String,J,J)String` 取 MD5。
     *
     * 8.0.81 全 dex 里同时含 `MD5` / `@` / `MicroMsg.BigBallSysCmdMsgConsumer` 且签名
     * 为 `(String,long,long)→String` 的只有该方法；唯一调用点是 `o61/u.B7` 的该分支。
     * 8.0.80 没有这条协议时 0 命中，`allowFailure` 静默降级。
     */
    private val methodClientCheckMd5 by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("MD5", "@", "MicroMsg.BigBallSysCmdMsgConsumer")
            paramTypes("java.lang.String", "long", "long")
            returnType = "java.lang.String"
        }
    }

    /** 同一分支的 `o61/u.b(String)J`：取文件大小。 */
    private val methodClientCheckSize by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("@", "MicroMsg.BigBallSysCmdMsgConsumer")
            paramTypes("java.lang.String")
            returnType = "long"
        }
    }

    /**
     * 银联 SDK 设备信息 JSON 构造器：`com.unionpay.a.a(Context,Z,String)String`。
     *
     * 3200 / 3220 / 8.0.81 均为同一签名，类名未混淆，按类名 + 方法名 + 参数个数定位。
     * 只用于把 `"root":"1"` 改写为 `"root":"0"`（root 故事与 RiskScanner/normsg 保持一致）。
     */
    private val methodUnionPayRoot by dexMethod(allowFailure = true) {
        matcher {
            declaredClass { className = "com.unionpay.a" }
            name = "a"
            paramCount = 3
            returnType = "java.lang.String"
        }
    }

    /**
     * 8.0.81 新增的 `ClientCheckConsistency` 锚点在旧版本上是 0 命中，属预期降级。
     *
     * 只在 8.0.81 以下把这两个 key 登记为「旧版没有该检测面」，避免旧版自检页/启动日志
     * 误报 2 个待适配锚点；8.0.81 起不登记，真解析失败会照常报出来。
     */
    override val supersededAnchors: Map<String, String>
        get() = if (hostVersionAtLeast(8, 0, 81)) {
            emptyMap()
        } else {
            mapOf(
                "AntiDetectionGuard:methodClientCheckMd5" to
                    "8.0.81 新增的 ClientCheckConsistency 文件预言机，旧版无此检测面",
                "AntiDetectionGuard:methodClientCheckSize" to "同上",
            )
        }

    /** `plugin/normsg/e.I3(int)`：softtype 拼接函数，用两个独有的标签串定位。 */
    private val methodSofttype by dexMethod {
        matcher {
            usingEqStrings("<softtype><lctmoc>")
            usingEqStrings("</k65></softtype>")
            paramCount = 1
        }
    }

    // ── 运行时状态 ──

    private var qMethod: Method? = null
    private var aMethod: Method? = null
    private var pMethod: Method? = null

    /** `Info.o` maps 文本过滤是否已挂上；失败时进 runtimeIssue。 */
    private var infoOHooked = false

    /** Info.o 首次过滤记录、过滤后为空的告警都只打一次，避免按上报次数刷日志。 */
    private var infoOFilterLogged = false
    private var infoOEmptyWarned = false
    private var infoOFormatWarned = false

    /** ClientCheckConsistency 两个文件预言机是否已挂上（仅主进程安装）。 */
    private var clientCheckMd5Hooked = false
    private var clientCheckSizeHooked = false
    private var clientCheckBlockLogged = false

    /** Settings（ADB/开发者选项）与银联 root 的伪装是否已挂上；onEnable/onAnchorsResolved 都会调用，需幂等。 */
    private var settingsSpoofHooked = false
    private var unionPayHooked = false
    private var unionPaySpoofLogged = false

    /** 已完成字节通道 hook 的签名（name/paramCount）；onEnable 与 onAnchorsResolved 都会调用，需幂等。 */
    private val byteHookedKeys = linkedSetOf<String>()

    /** 解析失败的字节出口签名，进 runtimeIssue 暴露给自检页。 */
    private val byteMethodMisses = linkedSetOf<String>()

    /** 放行出口只记一次，避免 onEnable / onAnchorsResolved 重复刷日志。 */
    private var bytePassthroughLogged = false

    private var lastVerify: String? = null
    private var verifyFailed: Boolean = false

    /** softtype 锚点解析完成后只挂一次；[AlwaysOnFeature.onAnchorsResolved] 会来补挂。 */
    private var softtypeHooked = false

    /** 真实 softtype 输出结构异常只告警一次，避免每次上报刷日志。 */
    private var softtypeWarned = false

    override fun onEnable() {
        val infoClass = resolveInfoClass()

        qMethod = resolveInfoMethod(infoClass, "q", InfoPolicy.RETURNS.getValue("q"))
        aMethod = resolveInfoMethod(infoClass, "a", InfoPolicy.RETURNS.getValue("a"))
        pMethod = resolveInfoMethod(infoClass, "p", InfoPolicy.RETURNS.getValue("p"))

        runCatching { installInfoOMapsFilter(infoClass) }
            .onFailure { WeLogger.w(TAG, "Info.o 过滤安装失败", it) }
        runCatching { installClientCheckFileGuard() }
            .onFailure { WeLogger.w(TAG, "ClientCheck 文件查询拦截安装失败", it) }
        installByteChannelHooks(infoClass)
        installSofttypeHook()
        installDebuggerHook()
        runCatching { installSettingsSpoof() }
            .onFailure { WeLogger.w(TAG, "Settings 伪装安装失败", it) }
        runCatching { installUnionPayRootGuard() }
            .onFailure { WeLogger.w(TAG, "银联 root 伪装安装失败", it) }

        // 统一开关只拉起“模块检测”本身：
        // - NativeAntiDetection：libc 外围钩子 + GetWCProbeAPI vtable 替换
        // - PreventXposedDetection：Tinker 的 j3 检测
        // 原独立开关「环境伪装」已移除：ADB/开发者选项伪装并入这里默认常开（2026-12-31 判别实验实证有效），
        // VPN/无障碍/支付代理伪装因与本模块其它上报通道矛盾或无实证收益而移除。
        // 非主进程（:hotpot）只装 Java 出口：native 钩子已由 native_init 在库加载时装好，
        // Tinker 检测只在主进程发生；避免在 hotpot 额外拉起子功能、多刷 I 级日志。
        if (TargetProcesses.isInMain) {
            runCatching { NativeAntiDetection.enable() }
                .onFailure { WeLogger.w(TAG, "NativeAntiDetection enable failed", it) }
            runCatching { PreventXposedDetection.enable() }
                .onFailure { WeLogger.w(TAG, "PreventXposedDetection enable failed", it) }
        }

        // 非主进程不碰子层对象，避免 hotpot 为一条 D 日志多加载两个功能类。
        val layerState = if (TargetProcesses.isInMain) {
            "native=${NativeAntiDetection.isActive} xposed=${PreventXposedDetection.isActive}"
        } else {
            "java-only"
        }
        WeLogger.d(TAG, "unified layers: process=${TargetProcesses.currentName} $layerState")

        verify()
    }

    override fun onDisable() {
        if (TargetProcesses.isInMain) {
            runCatching { PreventXposedDetection.disable() }
            runCatching { NativeAntiDetection.disable() }
        }
        qMethod = null
        aMethod = null
        pMethod = null
        infoOHooked = false
        infoOFilterLogged = false
        infoOEmptyWarned = false
        infoOFormatWarned = false
        clientCheckMd5Hooked = false
        clientCheckSizeHooked = false
        clientCheckBlockLogged = false
        byteHookedKeys.clear()
        byteMethodMisses.clear()
        bytePassthroughLogged = false
        lastVerify = null
        verifyFailed = false
        softtypeHooked = false
        softtypeWarned = false
    }

    override fun runtimeIssue(): String? {
        if (!isActive) return null
        if (verifyFailed) return "防检测自检未通过：${lastVerify ?: "unknown"}"
        val missing = buildList {
            if (qMethod == null) add("Info.q")
            if (aMethod == null) add("Info.a")
            if (pMethod == null) add("Info.p")
            if (!infoOHooked) add("Info.o")
            if (TargetProcesses.isInMain && hostVersionAtLeast(8, 0, 81) &&
                (!clientCheckMd5Hooked || !clientCheckSizeHooked)
            ) {
                add("ClientCheck")
            }
            if (methodSofttype.isPlaceholder) add("e.I3")
            if (byteMethodMisses.isNotEmpty()) add("byte:${byteMethodMisses.joinToString("|")}")
        }
        if (missing.isNotEmpty()) return "防检测锚点未解析：${missing.joinToString()}"
        return null
    }

    // ── 安装 ──

    /**
     * Info 方法解析：先用 DexKit 委托，失败再按类名直接反射。
     * 类名在 8.0.80 未混淆，直接反射是 DexKit 命中失败时的兜底。
     */
    private fun resolveInfoClass(): Class<*>? = runCatching {
        ClassLoaders.HOST.loadClass(INFO_CLASS)
    }.onFailure {
        WeLogger.w(TAG, "WCProbe\$Info 直接加载失败，仅依赖 DexKit", it)
    }.getOrNull()

    private fun resolveInfoMethod(clazz: Class<*>?, name: String, value: Any): Method? {
        val fromDex = runCatching {
            when (name) {
                "q" -> methodInfoQ.method
                "a" -> methodInfoA.method
                "p" -> methodInfoP.method
                else -> null
            }
        }.getOrNull()

        val method = fromDex ?: runCatching {
            clazz?.getDeclaredMethod(name)
        }.getOrNull()

        if (method == null) {
            WeLogger.w(TAG, "Info.$name 未解析，跳过")
            return null
        }

        method.hookBefore { result = value }
        WeLogger.d(TAG, "hooked Info.$name -> $value (${method.declaringClass.name})")
        return method
    }

    /**
     * `Info.o` 兜底：`c$p.ac` 读 maps/PID 后返回 `path + "0x" + <指针>` 逐条拼接文本。
     *
     * 8.0.81 实测该输出没有逗号、首个 String 实参不参与拆分（native 只做指针格式化），
     * `ClientCheckHook` 原样回传整串，`zh0/v.Cg` 的 `split(",")` 只会得到一个元素。
     * 即使以后 normsg 偏移再次漂移、native 清洗失效，Java 出口也会按 `0x` 地址切条、
     * 丢掉命中模块/框架特征的 path；正常环境没有命中项时原样返回。未知格式不冒险删整串。
     */
    private fun installInfoOMapsFilter(infoClass: Class<*>?) {
        if (infoOHooked) return
        runCatching {
            val method = runCatching { methodInfoO.method }.getOrNull()
                ?: infoClass?.getDeclaredMethod(
                    "o",
                    String::class.java,
                    Boolean::class.javaPrimitiveType,
                )
                ?: return@runCatching
            val extraTokens = runCatching { NativeAntiDetection.collectModuleTokens() }
                .onFailure { WeLogger.d(TAG, "module tokens unavailable for Info.o filter: ${it.message}") }
                .getOrDefault(emptyList())

            method.hookAfter {
                val raw = result as? String ?: return@hookAfter
                if (raw.isEmpty()) return@hookAfter
                val filtered = InfoOTextFilter.filter(raw, extraTokens)
                if (filtered.total == 0) {
                    if (!infoOFormatWarned) {
                        infoOFormatWarned = true
                        WeLogger.w(TAG, "Info.o 输出格式未识别（len=${raw.length}），保留原样")
                    }
                    return@hookAfter
                }
                if (filtered.removed == 0) return@hookAfter
                result = filtered.text
                if (!infoOFilterLogged) {
                    infoOFilterLogged = true
                    WeLogger.d(
                        TAG,
                        "Info.o maps 过滤：${filtered.total} 条中移除 ${filtered.removed} 条，" +
                            "len ${raw.length} -> ${filtered.text.length}",
                    )
                }
                if (filtered.text.isEmpty() && !infoOEmptyWarned) {
                    infoOEmptyWarned = true
                    WeLogger.w(TAG, "Info.o 过滤后为空（原始条目全部命中敏感特征）")
                }
            }
            infoOHooked = true
            WeLogger.d(
                TAG,
                "hooked Info.o -> path0xP entry filter (static=${ModuleArtifacts.TOKENS.size}, " +
                    "dynamic=${extraTokens.size})",
            )
        }.onFailure { WeLogger.w(TAG, "Info.o maps 过滤未安装", it) }
    }

    /**
     * `ClientCheckConsistency` 文件预言机（8.0.81 新增，旧版没有这两个锚点）。
     *
     * 只 hook `o61/u.a`（MD5）与 `o61/u.b`（大小）：8.0.81 全 dex 里二者唯一调用点都是
     * `o61/u.B7` 的该分支，比改写 B7 的入参 Map 更窄，也不影响 `@` 前缀的微信 APK 自校验。
     * 拦截时返回原方法「非 `@` 路径取不到文件」时的自然值：MD5 空串、大小 0
     * （`o61/u.a` 异常分支返回 `""`，`vfs.d7.k` 找不到文件返回 0）。
     * 只在主进程安装：`o61/u.B7` 不走 `:hotpot`，非主进程挂它只会白拉两个微信类。
     */
    private fun installClientCheckFileGuard() {
        if (!TargetProcesses.isInMain) return
        if (!clientCheckMd5Hooked && !methodClientCheckMd5.isPlaceholder) {
            runCatching {
                methodClientCheckMd5.hookBefore {
                    val path = args.getOrNull(0) as? String ?: return@hookBefore
                    if (ClientCheckFileFilter.shouldBlock(path)) {
                        result = ""
                        logClientCheckBlocked("md5")
                    }
                }
                clientCheckMd5Hooked = true
                WeLogger.d(TAG, "hooked ClientCheckConsistency md5 oracle -> block sensitive path")
            }.onFailure { WeLogger.w(TAG, "ClientCheck md5 拦截安装失败", it) }
        }
        if (!clientCheckSizeHooked && !methodClientCheckSize.isPlaceholder) {
            runCatching {
                methodClientCheckSize.hookBefore {
                    val path = args.getOrNull(0) as? String ?: return@hookBefore
                    if (ClientCheckFileFilter.shouldBlock(path)) {
                        result = 0L
                        logClientCheckBlocked("size")
                    }
                }
                clientCheckSizeHooked = true
                WeLogger.d(TAG, "hooked ClientCheckConsistency size oracle -> block sensitive path")
            }.onFailure { WeLogger.w(TAG, "ClientCheck size 拦截安装失败", it) }
        }
    }

    private fun logClientCheckBlocked(kind: String) {
        if (clientCheckBlockLogged) return
        clientCheckBlockLogged = true
        WeLogger.d(TAG, "ClientCheckConsistency $kind 查询已拦截（敏感路径）")
    }

    /**
     * 字节通道：当前全部放行，等 0x1F 的实际返回长度确认后再决定是否加窄 hook。
     *
     * 依据 `WCProbe$Info` smali：
     * - `f(III[B)` 只是 `return c$p.aa(...)`，没有“正常返回空”的分支；
     * - `e(I)` 固定走 subtype=0，`l/m` 是 APK 摘要/比对；
     * - `g/h/i/j/k/c/d/dispatchEncryptJNIFuncCall/n` 涉及业务/加密/上报结构，
     *   统一返回空字节会制造“长度 0、字段缺失”的新特征。
     *
     * 只 hook Java 包装，不碰 `c$p` 的 native —— 换版本只需要方法名/参数个数。
     */
    private fun installByteChannelHooks(infoClass: Class<*>?) {
        for (spec in ByteChannelPolicy.HOOKS) {
            val key = "${spec.name}/${spec.paramCount}"
            if (key in byteHookedKeys) continue

            val method = resolveByteMethod(infoClass, spec)
            if (method == null) {
                if (byteMethodMisses.add(key)) {
                    WeLogger.w(TAG, "Info.${spec.name}(${spec.paramCount}) 未解析，跳过")
                }
                continue
            }

            val filterIndex = spec.blockArgIndex
            val filterValue = spec.blockArgValue
            method.hookBefore {
                val shouldBlock = filterIndex == null ||
                    (args.getOrNull(filterIndex) as? Int) == filterValue
                if (shouldBlock) result = ByteArray(0)
            }
            byteHookedKeys += key
            byteMethodMisses -= key

            val filter = if (filterIndex != null) " [arg$filterIndex=$filterValue]" else ""
            WeLogger.d(TAG, "hooked Info.${spec.name}(${spec.paramCount})$filter -> byte[0]")
        }

        if (!bytePassthroughLogged) {
            bytePassthroughLogged = true
            WeLogger.d(
                TAG,
                "passthrough Info.${ByteChannelPolicy.PASSTHROUGH.joinToString("/")}（保持真实返回值）",
            )
        }
    }

    /** 按 名称 + 参数个数 + 返回 byte[] + static 定位；参数类型只用于重载消歧。 */
    private fun resolveByteMethod(infoClass: Class<*>?, spec: ByteChannelPolicy.Spec): Method? {
        if (infoClass == null) return null

        val candidates = infoClass.declaredMethods.filter { m ->
            m.name == spec.name &&
                m.parameterTypes.size == spec.paramCount &&
                m.returnType == ByteArray::class.java &&
                Modifier.isStatic(m.modifiers)
        }.filter { m ->
            spec.params.isEmpty() ||
                spec.params.indices.all { i ->
                    spec.params[i]?.let { it == m.parameterTypes[i] } ?: true
                }
        }

        if (candidates.size == 1) return candidates[0]
        if (candidates.size > 1) {
            WeLogger.w(
                TAG,
                "Info.${spec.name}(${spec.paramCount}) 命中 ${candidates.size} 个候选，跳过：" +
                    candidates.joinToString { it.parameterTypes.contentToString() },
            )
        }
        return null
    }

    private fun installSofttypeHook() {
        // softtype 由主进程的业务/风控 UI 拼接；:hotpot 的 NormsgDataService 不调用它，
        // 避免在非主进程为一条用不到的 hook 额外加载 normsg 插件类。
        if (!TargetProcesses.isInMain) return
        if (softtypeHooked || methodSofttype.isPlaceholder) return
        methodSofttype.hookAfter {
            val xml = result as? String ?: return@hookAfter
            val cleaned = SofttypePolicy.sanitize(xml)
            if (!SofttypePolicy.isNormal(cleaned) && !softtypeWarned) {
                softtypeWarned = true
                WeLogger.w(
                    TAG,
                    "softtype 输出结构异常（标签缺失或非整数），仍按清洗结果返回：" +
                        cleaned.take(240),
                )
            }
            if (cleaned != xml) result = cleaned
        }
        softtypeHooked = true
    }

    /**
     * 内置常驻功能允许在锚点未解析时先启动（Info 方法有反射兜底），
     * 后台解析完成后由这里补挂 softtype，避免“第一次启动时 i3 永久缺失”。
     */
    override fun onAnchorsResolved() {
        // 早启动时 Info 类或个别方法可能还没解析出来，这里按反射重试一次（已挂的会跳过）。
        val infoClass = resolveInfoClass()
        runCatching { installInfoOMapsFilter(infoClass) }
            .onFailure { WeLogger.w(TAG, "Info.o 过滤补挂失败", it) }
        runCatching { installClientCheckFileGuard() }
            .onFailure { WeLogger.w(TAG, "ClientCheck 文件查询拦截补挂失败", it) }
        installByteChannelHooks(infoClass)
        installSofttypeHook()
        runCatching { installSettingsSpoof() }
            .onFailure { WeLogger.w(TAG, "Settings 伪装补挂失败", it) }
        runCatching { installUnionPayRootGuard() }
            .onFailure { WeLogger.w(TAG, "银联 root 伪装补挂失败", it) }
        // 早启动时这两个子层还在 DexKit 门槛后面（enable 被拒），解析完成后补拉一次。
        // NativeAntiDetection 已激活时 enable() 是 no-op。
        // 非主进程只装 Java 出口，不在这里拉起子层（同 onEnable）。
        if (TargetProcesses.isInMain) {
            runCatching { NativeAntiDetection.enable() }
                .onFailure { WeLogger.w(TAG, "NativeAntiDetection refresh failed", it) }
            runCatching { PreventXposedDetection.enable() }
                .onFailure { WeLogger.w(TAG, "PreventXposedDetection refresh failed", it) }
        }
        WeLogger.d(TAG, "anchors resolved, layers refreshed")
        verify()
    }

    /**
     * ADB / 开发者选项伪装（原「环境伪装」中经判别实验证实有效的两项）。
     *
     * `np/w0.a()`（adb_enabled）与 `np/w0.b()`（development_settings_enabled）等 Java 读者
     * 全部走 `Settings.Global/Secure.getInt`，在这里按 key 拦截即可全覆盖；`aa` 的 native
     * 采集不读这两项，不存在跨通道矛盾（2026-12-31 判别实验：关=true 脏值、开=false 干净）。
     */
    private fun installSettingsSpoof() {
        if (settingsSpoofHooked) return
        runCatching {
            Settings.Global::class.reflekt()
                .firstMethod {
                    name = "getInt"
                    parameterCount = 3
                }.hookBefore {
                    try {
                        val name = args[1] as? String? ?: return@hookBefore
                        if (name == "adb_enabled" &&
                            method is Method &&
                            (method as Method).returnType == Int::class.javaPrimitiveType
                        ) {
                            result = 0
                        }
                    } catch (e: Throwable) {
                        // 单条 hook 异常不阻断微信主线程
                    }
                }
            Settings.Secure::class.reflekt()
                .firstMethod {
                    name = "getInt"
                    parameterCount = 3
                }.hookBefore {
                    try {
                        val name = args[1] as? String? ?: return@hookBefore
                        if (name == "development_settings_enabled" &&
                            method is Method &&
                            (method as Method).returnType == Int::class.javaPrimitiveType
                        ) {
                            result = 0
                        }
                    } catch (e: Throwable) {
                        // 同上
                    }
                }
            settingsSpoofHooked = true
            WeLogger.d(TAG, "hooked Settings getInt -> adb_enabled/development_settings_enabled = 0")
        }.onFailure { WeLogger.w(TAG, "Settings 伪装 hook 失败", it) }
    }

    /**
     * 银联 SDK 设备信息 JSON 的 "root" 字段伪装（与 RiskScanner 同属 root 故事的一致性保险）。
     *
     * `com.unionpay.a.a(Context,Z,String)` 在支付/汇款路径构造设备 JSON；本机实测即使存在
     * `/system/bin/su` 也返回 `"root":"0"`（无判别力），但其它 ROM/参数组合可能返回 1，
     * 保留该 hook 让 root 上报与 RiskScanner/normsg 保持一致。只改写这一个字段。
     */
    private fun installUnionPayRootGuard() {
        if (unionPayHooked) return
        if (methodUnionPayRoot.isPlaceholder) {
            WeLogger.d(TAG, "unionpay root anchor not found, skip")
            return
        }
        runCatching {
            methodUnionPayRoot.hookAfter {
                val text = result as? String ?: return@hookAfter
                if (text.contains("\"root\":\"1\"")) {
                    result = text.replace("\"root\":\"1\"", "\"root\":\"0\"")
                    if (!unionPaySpoofLogged) {
                        unionPaySpoofLogged = true
                        WeLogger.i(TAG, "unionpay root field spoofed -> 0")
                    }
                }
            }
            unionPayHooked = true
            WeLogger.d(TAG, "hooked unionpay root field -> 0")
        }.onFailure { WeLogger.w(TAG, "unionpay root 伪装安装失败", it) }
    }

    private fun installDebuggerHook() {
        runCatching {
            Debug::class.java.getDeclaredMethod("isDebuggerConnected").hookBefore { result = false }
            WeLogger.d(TAG, "hooked Debug.isDebuggerConnected -> false")
        }.onFailure { WeLogger.w(TAG, "Debug.isDebuggerConnected hook 失败", it) }
    }

    // ── 自检 ──

    /**
     * 安装后自检。
     *
     * 只调用 `Info.q()`（最多几次 faccessat / 属性读取，代价低）；
     * `a` 会扫 /proc，`p` 会读 mounts —— 都不在自检里调用，避免启用瞬间卡顿。
     */
    private fun verify() {
        val q = runCatching { qMethod?.invoke(null) as? Boolean }.getOrNull()
        // 纯函数自检：确认 softtype 五个 int 标签的输出仍是十进制整数，且新增过滤器判定正确。
        // 这里不依赖真实上报，能在启动阶段就抓住“把 0 写成 false”这类回归。
        val softtypeOk = SofttypePolicy.selfTest()
        val filtersOk = InfoOTextFilter.selfTest() && ClientCheckFileFilter.selfTest()
        val clientCheck = listOf(clientCheckMd5Hooked, clientCheckSizeHooked).count { it }
        val clientCheckText =
            if (hostVersionAtLeast(8, 0, 81)) "$clientCheck/2" else "n/a"

        lastVerify = "q=$q a=${aMethod != null} p=${pMethod != null} " +
            "o=${if (infoOHooked) "hooked" else "missing"} " +
            "cc=$clientCheckText " +
            "i3=${if (methodSofttype.isPlaceholder) "missing" else "resolved"} " +
            "softtype=${if (softtypeOk) "ok" else "bad"} " +
            "filters=${if (filtersOk) "ok" else "bad"} " +
            "bytes=${byteHookedKeys.size}/${ByteChannelPolicy.HOOKS.size}"

        verifyFailed = q == true || !softtypeOk || !filtersOk
        if (verifyFailed) {
            WeLogger.w(TAG, "自检未通过")
            WeLogger.d(TAG, "自检详情：$lastVerify")
        } else {
            // 落盘日志只留结论；hook 命中状态（q/a/p/o、cc、softtype 等）只进 debug 日志。
            if (TargetProcesses.isInMain) WeLogger.i(TAG, "自检通过") else WeLogger.d(TAG, "自检通过")
            WeLogger.d(TAG, "自检详情：$lastVerify")
        }
    }
}
