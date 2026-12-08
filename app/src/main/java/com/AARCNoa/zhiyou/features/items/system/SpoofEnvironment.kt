package com.AARCNoa.zhiyou.features.items.system

import android.provider.Settings
import dev.ujhhgtg.reflekt.reflekt
import org.json.JSONObject
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.WeLogger

@Feature(name = "环境伪装", categories = ["系统与隐私"], description = "伪装未启用 ADB, 开发者选项或 VPN, 可能有助于通过人脸等场景下的环境安全性检测")
object SpoofEnvironment : SwitchFeature(), IResolveDex {

    private const val TAG = "SpoofEnvironment"

    /** 已并入「统一防检测」，不再单独展示。 */
    override val hidden: Boolean
        get() = true

    /** 旧开关的历史偏好不再自动生效，只能由统一开关拉起。 */
    override val shouldEnableOnStartup: Boolean
        get() = false

    override fun onEnable() {
        Settings.Global::class.reflekt()
            .firstMethod {
                name = "getInt"
                parameterCount = 3
            }.hookBefore {
                try {
                    val name = args[1] as? String? ?: return@hookBefore
                    if (name == "adb_enabled") {
                        // 仅当原方法返回 int 时才设置 result = 0，避免对非 int 方法（如 getInstance）造成 ClassCastException
                        if (method is java.lang.reflect.Method) {
                            val returnType = (method as java.lang.reflect.Method).returnType
                            if (returnType == Int::class.javaPrimitiveType || returnType == Integer::class.java) {
                                result = 0
                            }
                        }
                    }
                } catch (e: Throwable) {
                    // 兜底异常捕获，防止单条 Hook 异常导致微信主线程崩溃
                }
            }

        Settings.Secure::class.reflekt()
            .firstMethod {
                name = "getInt"
                parameterCount = 3
            }.hookBefore {
                try {
                    val name = args[1] as? String? ?: return@hookBefore
                    // development_settings_enabled：开发者选项
                    // mock_location：normsg softtype 的 <lctmoc> 标签（见 AntiDetectionGuard）
                    if (name == "development_settings_enabled" || name == "mock_location") {
                        // 仅当原方法返回 int 时才设置 result = 0，避免对非 int 方法（如 getInstance）造成 ClassCastException
                        if (method is java.lang.reflect.Method) {
                            val returnType = (method as java.lang.reflect.Method).returnType
                            if (returnType == Int::class.javaPrimitiveType || returnType == Integer::class.java) {
                                result = 0
                            }
                        }
                    }
                } catch (e: Throwable) {
                    // 兜底异常捕获，防止单条 Hook 异常导致微信主线程崩溃
                }
            }

        methodIsVpnEnabled.hookBefore {
            try {
                // 仅当原方法返回 boolean 时才设置 result = false
                if (method is java.lang.reflect.Method) {
                    val returnType = (method as java.lang.reflect.Method).returnType
                    if (returnType == Boolean::class.javaPrimitiveType || returnType == java.lang.Boolean::class.java) {
                        result = false
                    }
                }
            } catch (e: Throwable) {
                // 兜底异常捕获
            }
        }

        // 无障碍服务列表：normsg 的 AccessibilityObserver 和 Kinda 的
        // getAccessibilityServiceLocal 都会读它。对这台机器只有 Scene 的辅助服务，
        // 返回空可同时压掉 normsg 上报和 Kinda 设备指纹；Scene 本身不受影响。
        Settings.Secure::class.reflekt()
            .firstMethod {
                name = "getString"
                parameterCount = 2
            }.hookBefore {
                try {
                    val name = args[1] as? String? ?: return@hookBefore
                    if (name == "enabled_accessibility_services" &&
                        method is java.lang.reflect.Method &&
                        (method as java.lang.reflect.Method).returnType == String::class.java
                    ) {
                        result = ""
                    }
                } catch (e: Throwable) {
                    // 兜底异常捕获
                }
            }

        // 读屏状态：3200 是 il0.s3.Jj()，3220 是 dk0.s3.Gj()，返回 2 = 未开启。
        if (methodAccessibilityTouchExploration.isPlaceholder) {
            WeLogger.w(TAG, "accessibility touch-exploration anchor not found, skip")
        } else {
            methodAccessibilityTouchExploration.hookBefore {
                try {
                    if (method is java.lang.reflect.Method) {
                        val returnType = (method as java.lang.reflect.Method).returnType
                        if (returnType == Int::class.javaPrimitiveType || returnType == Integer::class.java) {
                            result = 2
                        }
                    }
                } catch (e: Throwable) {
                    // 兜底异常捕获
                }
            }
        }

        // 支付网络遥测里的 hasSystemProxy：只改这一个字段，不动其他网络信息。
        if (methodPayNetworkInfo.isPlaceholder) {
            WeLogger.w(TAG, "payment network info anchor not found, skip")
        } else {
            methodPayNetworkInfo.hookAfter {
                try {
                    val json = result as? JSONObject ?: return@hookAfter
                    if (json.optBoolean("hasSystemProxy", false)) {
                        json.put("hasSystemProxy", false)
                        WeLogger.i(TAG, "payment proxy flag spoofed -> false")
                    }
                } catch (e: Throwable) {
                    WeLogger.w(TAG, "payment proxy spoof failed: ${e.message}")
                }
            }
        }

        // 银联 SDK 在支付/汇款路径把 /system/bin/su 是否存在写入 JSON 的 "root" 字段。
        // 只改写该字段，不动其他支付参数。
        if (methodUnionPayRoot.isPlaceholder) {
            WeLogger.w(TAG, "UnionPay root anchor not found, skip")
        } else {
            methodUnionPayRoot.hookAfter {
                val text = result as? String ?: return@hookAfter
                if (text.contains("\"root\":\"1\"")) {
                    result = text.replace("\"root\":\"1\"", "\"root\":\"0\"")
                    WeLogger.i(TAG, "UnionPay root field spoofed -> 0")
                }
            }
        }
    }

    /**
     * `com.unionpay.a.a(Context, boolean, String)`：银联 SDK 的设备信息 JSON 构造器。
     * 3200 / 3220 均为同一签名，类名未混淆，直接按类名 + 方法名 + 参数个数定位。
     */
    private val methodUnionPayRoot by dexMethod(allowFailure = true) {
        matcher {
            declaredClass { className = "com.unionpay.a" }
            name = "a"
            paramCount = 3
            returnType = "java.lang.String"
        }
    }

    private val methodIsVpnEnabled by dexMethod {
        matcher {
            declaredClass {
                usingEqStrings("MicroMsg.WalletSecurityUtilService")
            }

            usingEqStrings("connectivity")
            usingNumbers(4)
        }
    }

    /**
     * 无障碍触摸探索：3200 是 `il0.s3.Jj()`，3220 是 `dk0.s3.Gj()`。
     * 用方法内唯一日志串定位，不绑定混淆类名/方法名。
     */
    private val methodAccessibilityTouchExploration by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("[getAccessibilityIsTouchExplorationEnabled] needCloseCheck: ")
            paramCount = 0
            returnType = "int"
        }
    }

    /**
     * 支付网络信息 JSON：3200 是 `com.tencent.mm.plugin.pay.kit.zf.d`，
     * 3220 是 `...vf.d`，方法名和签名一致。
     */
    private val methodPayNetworkInfo by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("hasSystemProxy")
            name = "d"
            paramCount = 1
        }
    }
}
