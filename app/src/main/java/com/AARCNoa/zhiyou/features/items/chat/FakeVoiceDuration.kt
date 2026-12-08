package com.AARCNoa.zhiyou.features.items.chat

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import com.AARCNoa.zhiyou.ui.content.TextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.AARCNoa.zhiyou.BuildConfig
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.core.ClickableFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.ui.content.AlertDialogContent
import com.AARCNoa.zhiyou.ui.content.Button
import com.AARCNoa.zhiyou.ui.content.TextButton
import com.AARCNoa.zhiyou.ui.utils.showComposeDialog
import com.AARCNoa.zhiyou.utils.android.showToast
import com.AARCNoa.zhiyou.utils.WeLogger

@Feature(name = "伪装语音时长", categories = ["聊天"], description = "预设定伪装发送语音显示的时长")
object FakeVoiceDuration : ClickableFeature(), IResolveDex {

    private const val TAG = "FakeVoiceDuration"

    private val methodVoiceRecorderGetLength by dexMethod {
        matcher {
            declaredClass {
                usingEqStrings("MicroMsg.SceneVoice.Recorder", "Stop file success: ")
            }
            returnType = "long"
        }
    }

    /**
     * 同一个 Recorder 的 `stop()`：只有它内部调用 getLength 拿到的值会写进
     * 语音消息的 voicelen。UI 计时、手势判断也会调 getLength，那些必须保持真实值。
     */
    private val methodVoiceRecorderStop by dexMethod {
        matcher {
            declaredClass {
                usingEqStrings("MicroMsg.SceneVoice.Recorder", "Stop file success: ")
            }
            name = "stop"
            paramCount = 0
            returnType = "boolean"
        }
    }

    /** 标记当前线程正在执行 stop()，只有这一次 getLength 允许伪装。 */
    private val inStop = ThreadLocal<Boolean>()

    private const val KEY_DURATION = "fake_voice_duration_seconds"

    private const val DEFAULT_DURATION_SEC = 1
    private const val MAX_DURATION_SEC = 60

    override fun onEnable() {
        // 只伪装 stop() 里那一次 getLength。
        //
        // getLength 同时被 UI 计时、手势判断和 stop() 使用：
        //   - ChatFooter 用它的返回值缓存 y6，并在 `if (y6 > 0)` 分支里判断是否已有录音；
        //   - 只要录音期间返回值是伪装值，UI 的状态机就会提前走成
        //     「取消 / 转文字 / 发送语音」，松开不再自动发送。
        // stop() 内部只用它算出消息的 voicelen，在这一层替换不会影响 UI。
        methodVoiceRecorderStop.hookBefore { inStop.set(true) }
        methodVoiceRecorderStop.hookAfter { inStop.remove() }

        methodVoiceRecorderGetLength.hookAfter {
            val real = result as? Long ?: return@hookAfter
            if (real <= 0L) return@hookAfter
            // stop() 只会调用一次 getLength，取完即清，避免异常路径把标记泄漏给后续 UI 调用。
            if (inStop.get() != true) return@hookAfter
            inStop.remove()
            val fake = getFakeDurationMs()
            if (fake > 0L) {
                result = fake
                if (BuildConfig.DEBUG) {
                    WeLogger.i(TAG, "stop 时长替换：real=${real}ms -> fake=${fake}ms")
                }
            }
        }
    }

    /**
     * Returns the faked voice duration in milliseconds.
     * Public so other features (e.g. ForwardFavoriteVoices) that send voice via
     * WeMessageApi.sendVoice — which bypasses the recorder hook — can apply the
     * same fake duration for consistency.
     */
    fun getFakeDurationMs(): Long {
        val durationSec = WePrefs.getIntOrDef(KEY_DURATION, DEFAULT_DURATION_SEC)
            .coerceIn(0, MAX_DURATION_SEC)
        return durationSec * 1000L
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var durationInput by remember {
                mutableStateOf(WePrefs.getIntOrDef(KEY_DURATION, DEFAULT_DURATION_SEC).toString())
            }
            AlertDialogContent(
                title = { Text("伪装语音时长") },
                text = {
                    TextField(
                        value = durationInput,
                        onValueChange = {
                            durationInput = it.filter(Char::isDigit).take(2)
                        },
                        label = { Text("语音时长 (秒，最大${MAX_DURATION_SEC}秒)") }
                    )
                },
                dismissButton = {
                    TextButton(onDismiss) { Text("取消") }
                },
                confirmButton = {
                    Button(onClick = {
                        val durationSec = durationInput.toIntOrNull()
                        if (durationSec == null) {
                            showToast("时长格式不正确!")
                            return@Button
                        }
                        if (durationSec < 0 || durationSec > MAX_DURATION_SEC) {
                            showToast("时长范围: 0-${MAX_DURATION_SEC}秒")
                            return@Button
                        }
                        WePrefs.putInt(KEY_DURATION, durationSec)
                        onDismiss()
                    }) { Text("确定") }
                }
            )
        }
    }
}
