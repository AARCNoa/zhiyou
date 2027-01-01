package com.AARCNoa.zhiyou.features.items.chat

import dev.ujhhgtg.reflekt.reflekt
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.dexClass
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.reflection.int
import java.lang.reflect.Modifier

@Feature(
    name = "解除单个表情数量上限",
    categories = ["聊天"],
    description = "解除表情面板「添加的单个表情」分类的 999 个数量上限, 允许无限添加图片表情"
)
object UnlockCustomEmojiLimit : SwitchFeature(), IResolveDex {

    /**
     * 8.0.81 锚点漂移：旧锚点要求同一类里既有 `uninstallEmoticon Failed to send net scene: `、
     * 又有方法引用 `custom_full`；8.0.81 把两者拆到了 `feature.emoji.s4` 与 EmojiStorageState，
     * 旧委托保留给 8.0.80 兜底，新路径见 [methodConditionallyShowDialog811]。
     */
    override val supersededAnchors: Map<String, String> = mapOf(
        "UnlockCustomEmojiLimit:methodConditionallyShowDialog" to
                "8.0.81 uninstallEmoticon 日志串在 feature.emoji.s4、custom_full 在 EmojiStorageState，由 methodConditionallyShowDialog811 覆盖",
    )

    private val methodGetCustomEmojiMaxSize by dexMethod {
        matcher {
            usingEqStrings("CustomEmojiMaxSize")
            returnType(int)
            paramCount(0)
            modifiers = Modifier.STATIC
        }
    }

    private val methodComputeEmojiStorageState by dexMethod {
        matcher {
            usingEqStrings("MicroMsg.EmojiStorageState", "normal_custom_size")
            returnType(Void.TYPE)
            paramCount(1)
        }
    }

    private val classMmkv by dexClass {
        matcher {
            usingEqStrings("MicroMsg.MultiProcessMMKV", "getMMKV name is illegal")
        }
    }

    private val methodGetMmkv by dexMethod {
        matcher {
            declaredClass(classMmkv.clazz)
            usingEqStrings("MicroMsg.MultiProcessMMKV", "getMMKV name is illegal")
        }
    }

    private val methodAddEmojiOnSceneEnd by dexMethod {
        matcher {
            usingEqStrings("CgiBackupEmojiOperate onResult: errType=")
        }
    }

    private val classCgiBack by dexClass {
        matcher {
            usingEqStrings("CgiBack{errType=")
        }
    }

    private val methodChattingUiEmoji by dexMethod {
        matcher {
            usingEqStrings("addToCustom. over max size.")
        }
    }

    private val methodConditionallyShowDialog by dexMethod {
        matcher {
            declaredClass {
                usingEqStrings("uninstallEmoticon Failed to send net scene: ")
            }
            usingEqStrings("custom_full")
        }
    }

    // 8.0.81 适配：旧锚点的类级串（uninstallEmoticon）与 custom_full 已分家，改成直接定位
    // EmojiStorageState 的 custom_full 读取入口 e()Z（内部先 a(false) 重算，再读 MMKV 的 custom_full）。
    // 8.0.81 里 EmojiAddCustomDialogUI.c8 正是先调 e() 再决定是否弹「自定义表情已满」，
    // 在 e() 之前清掉标记即可阻止弹窗；用类级两串锁定 EmojiStorageState，再以 custom_full + ()Z 唯一命中 e()。
    private val methodConditionallyShowDialog811 by dexMethod(allowFailure = true) {
        matcher {
            declaredClass {
                usingEqStrings("MicroMsg.EmojiStorageState", "normal_custom_size")
            }
            usingEqStrings("custom_full")
            paramCount(0)
            returnType("boolean")
        }
    }

    private fun putCustomFullFalseInMmkv() {
        runCatching {
            val mmkv = methodGetMmkv.method.invoke(null, "emoji_stg", 2, null)
            mmkv.reflekt().invokeMethod("putBoolean", "custom_full", false)
        }
    }

    override fun onEnable() {
        methodGetCustomEmojiMaxSize.hookBefore {
            result = Int.MAX_VALUE
        }

        methodAddEmojiOnSceneEnd.hookBefore {
            val resp = args[0]
            classCgiBack.reflekt<Any>().fields {
                type = int
            }.forEach {
                it.set(resp, 0)
            }
        }

        listOf(
            methodComputeEmojiStorageState,
            methodChattingUiEmoji,
            methodConditionallyShowDialog,
            methodConditionallyShowDialog811
        ).forEach {
            it.hookBefore {
                putCustomFullFalseInMmkv()
            }
        }
    }
}
