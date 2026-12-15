package com.AARCNoa.zhiyou.features.items.system

import android.os.Debug
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.core.AlwaysOnFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.security.ByteChannelPolicy
import com.AARCNoa.zhiyou.security.InfoPolicy
import com.AARCNoa.zhiyou.security.SofttypePolicy
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.reflection.ClassLoaders
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 统一防检测出口。
 *
 * 只做两件事：
 * 1. 在 `WCProbe$Info` 的静态方法上改写返回值 —— 覆盖 Java 侧全部消费者
 *    （softtype、Rb/x6、NormsgDataService、qi4/k 重复应用检查）。
 * 2. 在 softtype 拼接函数的返回值上做标签净化 —— 覆盖只存在于 Java 内联的检查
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

        installByteChannelHooks(infoClass)
        installSofttypeHook()
        installDebuggerHook()

        // 统一开关只拉起“模块检测”本身：
        // - NativeAntiDetection：libc 外围钩子 + GetWCProbeAPI vtable 替换
        // - PreventXposedDetection：Tinker 的 j3 检测
        // 环境/支付伪装（SpoofEnvironment）已拆成独立开关，默认不随统一入口启动。
        runCatching { NativeAntiDetection.enable() }
            .onFailure { WeLogger.w(TAG, "NativeAntiDetection enable failed", it) }
        runCatching { PreventXposedDetection.enable() }
            .onFailure { WeLogger.w(TAG, "PreventXposedDetection enable failed", it) }

        WeLogger.d(
            TAG,
            "unified layers: native=${NativeAntiDetection.isActive} " +
                "xposed=${PreventXposedDetection.isActive}",
        )

        verify()
    }

    override fun onDisable() {
        runCatching { PreventXposedDetection.disable() }
        runCatching { NativeAntiDetection.disable() }
        qMethod = null
        aMethod = null
        pMethod = null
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
        installByteChannelHooks(resolveInfoClass())
        installSofttypeHook()
        // 早启动时这两个子层还在 DexKit 门槛后面（enable 被拒），解析完成后补拉一次。
        // NativeAntiDetection 已激活时 enable() 是 no-op；SpoofEnvironment 已改为独立开关。
        runCatching { NativeAntiDetection.enable() }
            .onFailure { WeLogger.w(TAG, "NativeAntiDetection refresh failed", it) }
        runCatching { PreventXposedDetection.enable() }
            .onFailure { WeLogger.w(TAG, "PreventXposedDetection refresh failed", it) }
        WeLogger.d(TAG, "anchors resolved, layers refreshed")
        verify()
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
        // 纯函数自检：确认 softtype 五个 int 标签的输出仍是十进制整数。
        // 这里不依赖真实上报，能在启动阶段就抓住“把 0 写成 false”这类回归。
        val softtypeOk = SofttypePolicy.selfTest()

        lastVerify = "q=$q a=${aMethod != null} p=${pMethod != null} " +
            "i3=${if (methodSofttype.isPlaceholder) "missing" else "resolved"} " +
            "softtype=${if (softtypeOk) "ok" else "bad"} " +
            "bytes=${byteHookedKeys.size}/${ByteChannelPolicy.HOOKS.size}"

        verifyFailed = q == true || !softtypeOk
        if (verifyFailed) {
            WeLogger.w(TAG, "防检测自检未通过：$lastVerify")
        } else {
            WeLogger.i(TAG, "防检测自检通过：$lastVerify")
        }
    }
}
