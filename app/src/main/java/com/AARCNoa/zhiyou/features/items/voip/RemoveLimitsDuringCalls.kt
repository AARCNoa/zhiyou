package com.AARCNoa.zhiyou.features.items.voip

import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import com.AARCNoa.zhiyou.BuildConfig
import dev.ujhhgtg.reflekt.reflekt
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.DexMethodDelegate
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.HostInfo
import com.AARCNoa.zhiyou.utils.WeLogger
import java.lang.reflect.Method

/**
 * 移除通话时聊天限制：把所有「设备占用检查」方法钉成 false。
 *
 * 旧实现用 `invoke 了 MultiTalkActionEvent 的静态无参 boolean 方法` 当作锚点，
 * 再拿它的 declaringClass 去约束其余 11 个方法。微信 8.0.77 起多人通话模块被移除，
 * 8.0.79 的 dex 里已经没有任何方法 invoke MultiTalkActionEvent（实测 classes15.dex），
 * 锚点匹配失败 → 其余方法全部拿不到类 → 功能整体静默失效。
 *
 * 现在改成每个方法各自按「日志字符串 + 参数个数」独立定位（8.0.79 实测全部落在
 * com.tencent.mm.voipmp.helper.DeviceOccupyHelper，混淆名 Lpq/b;），不再依赖任何锚点。
 * 微信改类名/挪包都不影响，只有日志串变化才会失效——失效时日志会明确写出来。
 */
@Feature(name = "移除通话时聊天限制", categories = ["音视频通话"], description = "绕过正在通话时聊天限制")
object RemoveLimitsDuringCalls : SwitchFeature(), IResolveDex {

    private const val TAG = "RemoveLimitsDuringCalls"
    private const val OC = "MicroMsg.DeviceOccupy"

    /** check*Using 三兄弟是 8.0.7x 早期版本的占用检查入口，新版已换成 isMultiTalking 等 9 个锚点。 */
    override val supersededAnchors: Map<String, String> = mapOf(
        "RemoveLimitsDuringCalls:methodCheckDeviceUsing" to "老版本占用检查，新版由 isMultiTalking/isCameraUsing 等覆盖",
        "RemoveLimitsDuringCalls:methodCheckAudioDeviceUsing" to "同上",
        "RemoveLimitsDuringCalls:methodCheckSpeakerUsing" to "同上",
    )

    override fun onEnable() {
        var hooked = 0
        val skipped = mutableListOf<String>()

        targets().forEach { (label, delegate) ->
            // 多候选兼容：命中多个时**每个 boolean 候选都 hook** —— 它们都是「是否占用」的
            // 谓词，只 hook 取到的第一个会在 8.0.76 这类版本上漏掉另一个重载。
            // candidates 为空（走了缓存、或 DexKit 未跑）时退回单个 method。
            val methods = runCatching { delegate.candidateMethods() }.getOrDefault(emptyList())
                .ifEmpty { runCatching { listOf(delegate.method) }.getOrDefault(emptyList()) }
            if (methods.isEmpty() || delegate.isPlaceholder) {
                skipped += label
                return@forEach
            }
            var hookedForLabel = 0
            val seen = mutableSetOf<String>()
            for (method in methods) {
                // 只拦返回 boolean 的：钉成 false 就等于「没有占用」，其它类型一律不碰
                if (method.returnType != Boolean::class.javaPrimitiveType &&
                    method.returnType != java.lang.Boolean::class.java
                ) {
                    skipped += "$label(${method.returnType?.simpleName})"
                    continue
                }
                val id = "${method.declaringClass?.name}#${method.name}"
                if (!seen.add(id)) continue
                runCatching {
                    method.hookBefore { result = false }
                }.onSuccess { hookedForLabel++ }
                    .onFailure { WeLogger.e(TAG, "$label hook 失败（$id）", it) }
            }
            if (hookedForLabel > 0) {
                hooked += hookedForLabel
                WeLogger.i(
                    TAG,
                    "$label 已 hook ${hookedForLabel}/${methods.size} 个候选：${seen.joinToString("、")}"
                )
            } else {
                skipped += label
            }
        }

        WeLogger.d(TAG, "通话限制移除：已 hook $hooked 个；跳过 ${skipped.size} 个${if (skipped.isEmpty()) "" else " -> $skipped"}")
        if (hooked == 0) {
            WeLogger.w(TAG, "一个都没 hook 上，功能不会生效（微信可能改了这个类的日志串）")
        }
        installVoipEventSpoof()
        installCallProbe()
    }

    /**
     * `sq.g` 在语音消息点击时先读 `VoipCheckIsDeviceUsingEvent`：
     * `b10.c` 为 true 就显示「正在语音/视频通话，可稍后再试」并终止。
     * 这里只针对该事件清掉 b/c，不影响其它事件。
     */
    private fun installVoipEventSpoof() {
        runCatching {
            val cl = HostInfo.application.classLoader
            val iEvent = cl.loadClass("com.tencent.mm.sdk.event.IEvent")
            iEvent.reflekt()
                .firstMethod {
                    name = "e"
                    parameterCount = 0
                }.hookAfter {
                    if (thisObject.javaClass.name !=
                        "com.tencent.mm.autogen.events.VoipCheckIsDeviceUsingEvent"
                    ) {
                        return@hookAfter
                    }
                    val b10 = thisObject.reflekt()
                        .firstField { name = "g" }
                        .get() ?: return@hookAfter
                    b10.reflekt().firstField { name = "b" }.set(false)
                    b10.reflekt().firstField { name = "c" }.set(false)
                }
            WeLogger.i(TAG, "VoipCheckIsDeviceUsingEvent spoof installed")
        }.onFailure { WeLogger.w(TAG, "VoipCheck event spoof failed", it) }
    }

    /**
     * Debug 专用：记录含「通话/语音/稍后/无法」的 Toast 与 Dialog 调用栈，
     * 用来定位仍未覆盖的拦截入口。Release 不会安装。
     */
    private fun installCallProbe() {
        if (!BuildConfig.DEBUG) return
        runCatching {
            Toast::class.reflekt()
                .firstMethod {
                    name = "show"
                    parameterCount = 0
                }.hookBefore {
                    val toast = thisObject as? Toast ?: return@hookBefore
                    val text = extractToastText(toast)
                    if (text.contains("通话") || text.contains("语音") ||
                        text.contains("稍后") || text.contains("无法")
                    ) {
                        WeLogger.w("CallProbe", "toast: $text\n${WeLogger.currentStackTrace}")
                    }
                }
        }.onFailure { WeLogger.w(TAG, "Toast probe failed", it) }

        runCatching {
            Dialog::class.reflekt()
                .firstMethod {
                    name = "show"
                    parameterCount = 0
                }.hookBefore {
                    val dialog = thisObject as? Dialog ?: return@hookBefore
                    WeLogger.w(
                        "CallProbe",
                        "dialog: ${dialog.javaClass.name}\n${WeLogger.currentStackTrace}"
                    )
                }
        }.onFailure { WeLogger.w(TAG, "Dialog probe failed", it) }
    }

    private fun extractToastText(toast: Toast): String {
        val root = runCatching { toast.view }.getOrNull() ?: return ""
        val out = StringBuilder()
        fun walk(view: View?) {
            when (view) {
                is TextView -> out.append(view.text).append(' ')
                is ViewGroup -> for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(root)
        return out.toString().trim()
    }

    /**
     * 目标方法清单。字符串取自微信 8.0.79 实测（classes15.dex → DeviceOccupyHelper）。
     * 参数个数一并作为约束，避免同一个串命中同族的另一个重载。
     */
    private fun targets(): List<Pair<String, DexMethodDelegate>> = listOf(
        "isMultiTalking(1)" to methodIsMultiTalking1,
        "isMultiTalking(2)" to methodIsMultiTalking2,
        "isCameraUsing" to methodIsCameraUsing,
        "isVoiceUsing(1)" to methodIsVoiceUsing1,
        "isVoiceUsing(2)" to methodIsVoiceUsing2,
        "checkAppBrandVoiceUsing" to methodCheckAppBrandVoiceUsing,
        "checkAppBrandVoiceUsingAndShowToast" to methodCheckAppBrandVoiceUsing2,
        "checkAppBrandCameraUsing" to methodCheckAppBrandCameraUsing,
        "checkAppBrandCameraUsingAndShowToast" to methodCheckAppBrandCameraUsing2,
        // 聊天语音/语音输入前的「通话中，无法使用此功能」检查。
        // 3200 是 sr.b.z(Context)，不走 isVoiceUsing/isMultiTalking 那组锚点。
        "checkInCall" to methodCheckInCall,
        // 视频号直播跳转的「语音通话中，请稍后再试」检查（Finder.LiveJumpChecker）。
        "finderLiveCallState" to methodFinderLiveCallState,
        // 老版本微信（8.0.7x 早期）才有的几个占用检查，新版本已删除，允许失败。
        "checkDeviceUsing" to methodCheckDeviceUsing,
        "checkAudioDeviceUsing" to methodCheckAudioDeviceUsing,
        "checkSpeakerUsing" to methodCheckSpeakerUsing,
    )

    private val methodIsMultiTalking1 by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "isMultiTalking")
            paramCount = 1
            returnType = "boolean"
        }
    }

    private val methodIsMultiTalking2 by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "isMultiTalking")
            paramCount = 2
            returnType = "boolean"
        }
    }

    // 8.0.76 实测该特征命中 2 个重载（do：isCameraUsing 多签名）。
    // 这里允许「多命中不报错」，实际由 onEnable 对**每个** boolean 候选都 hook（见下）。
    private val methodIsCameraUsing by dexMethod(allowMultiple = true, allowFailure = true) {
        matcher {
            usingEqStrings(OC, "isCameraUsing")
            returnType = "boolean"
        }
    }

    private val methodIsVoiceUsing1 by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "isVoiceUsing")
            paramCount = 1
            returnType = "boolean"
        }
    }

    private val methodIsVoiceUsing2 by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "isVoiceUsing")
            paramCount = 2
            returnType = "boolean"
        }
    }

    private val methodCheckAppBrandVoiceUsing by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "checkAppBrandVoiceUsing isVoiceUsing:%b, isCameraUsing:%b")
            returnType = "boolean"
        }
    }

    private val methodCheckAppBrandVoiceUsing2 by dexMethod(allowMultiple = true, allowFailure = true) {
        matcher {
            usingEqStrings(OC, "checkAppBrandVoiceUsingAndShowToast isVoiceUsing:%b, isCameraUsing:%b")
            returnType = "boolean"
        }
    }

    private val methodCheckAppBrandCameraUsing by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "checkAppBrandCameraUsing isVoiceUsing:%b, isCameraUsing:%b")
            returnType = "boolean"
        }
    }

    private val methodCheckAppBrandCameraUsing2 by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "checkAppBrandCameraUsingAndShowToast isVoiceUsing:%b, isCameraUsing:%b")
            returnType = "boolean"
        }
    }

    /**
     * `sr.b.z(Context)Z`（3200）：调用 n5.Jj() 判断是否在通话中，
     * 是则弹「通话中，无法使用此功能」(0x7f100acd) 并返回 true。
     * 用类日志串 + 资源 ID + 参数个数定位，不绑定混淆方法名。
     */
    private val methodCheckInCall by dexMethod(allowFailure = true) {
        matcher {
            // z(Context) 本身不打 MicroMsg.DeviceOccupy 日志，只引用资源 ID，
            // 因此不能加 usingEqStrings(OC)，否则会漏掉。
            usingNumbers(2131757773)
            paramCount = 1
            returnType = "boolean"
        }
    }

    /**
     * 系统通话/音频模式判断：Finder 直播跳转（3200 `fs2.ba.d` / 3220 `br2.ba.d`）
     * 命中后弹「语音通话中，请稍后再试」并终止跳转。
     *
     * 3200 的 `qj5.k.Ij()Z` 通过反射 `com/tencent/mm/telephony/feature/TelephonyFeatureService`
     * 取 call state；3220 的 `li5.k.Fj()Z` 改成直接反射 TelephonyManager.getCallState，
     * 该字符串在 3220 的 18 个 dex 里已完全不存在（实测 0 命中），旧锚点必然失效。
     * 两者唯一的稳定共同点：零参 boolean，且都读取 TelephonyManager 与 AudioManager
     * 两个静态字段（3200/3220 各自形状扫描都只有 1 个候选）。
     */
    private val methodFinderLiveCallState by dexMethod(allowMultiple = true, allowFailure = true) {
        matcher {
            paramCount = 0
            returnType = "boolean"
            addUsingField { type(android.telephony.TelephonyManager::class.java) }
            addUsingField { type(android.media.AudioManager::class.java) }
        }
    }

    private val methodCheckDeviceUsing by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "checkDeviceUsing")
            returnType = "boolean"
        }
    }

    private val methodCheckAudioDeviceUsing by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "checkAudioDeviceUsing")
            returnType = "boolean"
        }
    }

    private val methodCheckSpeakerUsing by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(OC, "checkSpeakerUsing")
            returnType = "boolean"
        }
    }
}
