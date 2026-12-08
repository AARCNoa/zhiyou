package com.AARCNoa.zhiyou.features.items.system

import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.TargetProcesses
import com.AARCNoa.zhiyou.utils.WeLogger

/**
 * 微信 RiskScanner 的 Java 侧 Root 检测伪装。
 *
 * 调用链：`RiskScannerReqBufferService.b()` → `v26/c.a()` → `w26/a.b()` → `z26/e.a()`；
 * 返回值写入上报包的 root 字段。RiskScanner 服务在 Manifest 中固定运行于 `:hotpot..`，
 * 主进程的 hook 覆盖不到，因此本功能必须声明 [TargetProcesses.PROC_HOTPOT]。
 *
 * 该检测独立于 `WCProbe$Info.q()`（native `ab`），现有统一防检测没有覆盖。
 */
@Feature(
    name = "风险扫描 Root 伪装",
    categories = ["系统与隐私"],
    description = "在 RiskScanner 进程中伪装 Java 侧 Root 检测，避免人脸/支付风险上报携带 Root 状态",
)
object RiskScannerRootSpoof : SwitchFeature(), IResolveDex {

    private const val TAG = "RiskScannerRootSpoof"

    /** 已并入「统一防检测」，不在功能列表单独展示。 */
    override val hidden: Boolean
        get() = true

    /** 内置常驻：没有开关，主进程与 RiskScanner 进程都生效。 */
    override val isBuiltIn: Boolean
        get() = true

    override val targetProcessMask: Int
        get() = TargetProcesses.PROC_MAIN or TargetProcesses.PROC_HOTPOT

    override fun onEnable() {
        if (methodRiskScannerRoot.isPlaceholder) {
            WeLogger.w(TAG, "RiskScanner root anchor not found, skip")
            return
        }
        // 0 = 未发现 Root。原方法只被 RiskScanner 用于生成上报字段，改写无业务副作用。
        methodRiskScannerRoot.hookBefore { result = 0 }
        WeLogger.i(TAG, "hooked RiskScanner root check -> 0")
    }

    /**
     * Java 侧 Root 检测：su 文件、`/proc` 进程、setuid 位、debuggerd 等。
     * 3200 为 `f46/e.a()`、3220 为 `z26/e.a()`；类名/包名混淆，按方法内独有的日志串定位。
     * 返回 0 表示环境干净。
     */
    private val methodRiskScannerRoot by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("SetuidBitChecker s-bit found : ")
            name = "a"
            paramCount = 0
            returnType = "int"
        }
    }
}
