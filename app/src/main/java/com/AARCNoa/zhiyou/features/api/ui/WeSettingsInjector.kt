package com.AARCNoa.zhiyou.features.api.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.tencent.mm.plugin.setting.ui.setting.SettingsUI
import com.tencent.mm.plugin.setting.ui.setting_new.base.BaseSettingPrefUI
import com.tencent.mm.plugin.setting.ui.setting_new.base.BaseSettingUI
import com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingAdditionHeaderSearch
import com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupAccountInfo
import com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupMain
import com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupPersonalInfo
import com.tencent.mm.pluginsdk.ui.chat.ChatFooter
import com.tencent.mm.ui.LauncherUI
import com.tencent.mm.ui.base.preference.IconPreference
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.isBuiltin
import dev.ujhhgtg.reflekt.utils.toClassOrNull
import com.AARCNoa.zhiyou.BuildConfig
import com.AARCNoa.zhiyou.activity.settings.SettingsActivity
import com.AARCNoa.zhiyou.constants.PackageNames
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.dexClass
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.core.ApiFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.reflection.bool
import com.AARCNoa.zhiyou.utils.reflection.int
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import java.lang.reflect.Modifier

@Feature(name = "设置模块入口", categories = ["API"])
object WeSettingsInjector : ApiFeature(), IResolveDex, WeChatInputBarApi.IInputBarListener {

    private val methodSetKey by dexMethod()
    private val methodSetTitle by dexMethod()
    private val methodGetKey by dexMethod()
    private val methodAddPref by dexMethod()

    // modern method
    private val classSettingItemClassesProvider by dexClass(allowFailure = true) {
        matcher {
            usingEqStrings("Repairer_Setting")

            superClass {
                usingEqStrings("type")
            }
        }
    }
    private val classBaseSettingItem by dexClass(allowFailure = true) {
        matcher {
            usingEqStrings("", "activity", "context", "intent")

            addMethod {
                name = "<init>"
                paramTypes("androidx.appcompat.app.AppCompatActivity")
            }

            addInterface {
                className("com.tencent.mm.plugin.newtips.model", StringMatchType.StartsWith)
            }
        }
    }
    // 8.0.81 适配：newtips 接口被 R8 从 `com.tencent.mm.plugin.newtips.model` 迁走（现 `az3.a`），
    // 旧锚点的 addInterface 过滤会把真目标排除。改用「基类特征串（""/"activity"/"context"/"intent"）
    // + <init>(AppCompatActivity) + 未混淆的接口方法 getPath()」定位；8.0.81 全 APK 唯一命中 `Llf4/f`。
    private val classBaseSettingItemV81 by dexClass(allowFailure = true) {
        matcher {
            usingEqStrings("", "activity", "context", "intent")

            addMethod {
                name = "<init>"
                paramTypes("androidx.appcompat.app.AppCompatActivity")
            }

            addMethod {
                name = "getPath"
                paramCount = 0
                returnType = "java.lang.String"
            }
        }
    }
    private val classBaseSettingSwitchItem by dexClass(allowFailure = true) {
        matcher {
            usingEqStrings("activity", "context", "itemView", "1", "0")

            addMethod {
                returnType = "int"
                usingNumbers(2)
            }

            addMethod {
                name = "<init>"
                paramTypes("androidx.appcompat.app.AppCompatActivity")
                usingNumbers(1)
            }

            superClass {
                usingEqStrings("activity")
            }
        }
    }
    private val classSettingLocation by dexClass(allowFailure = true) {
        matcher {
            usingEqStrings(", frontItem=")
        }
    }
    private val methodSettingGroupAccountInfoGetStringId by dexMethod(allowFailure = true) {
        matcher {
            declaredClass = "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupAccountInfo"
            usingEqStrings("SettingGroup_Main_AccountInfo")
            returnType = "java.lang.String"
        }
    }
    private val methodSettingGroupAccountInfoReturns1 by dexMethod(allowFailure = true) {
        matcher {
            declaredClass = "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupAccountInfo"
            usingNumbers(1)
            returnType = "int"
        }
    }
    private val methodSettingGroupPersonalInfoGetGroupNameResId by dexMethod(allowFailure = true) {
        matcher {
            declaredClass = "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupPersonalInfo"
            returnType = "java.lang.Integer"
        }
    }
    private val methodResourceHelperGetStringById by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("MicroMsg.ResourceHelper", "get string, resId %d, but context is null")
        }
    }
    private const val TAG = "WeSettingsInjector"

    /** 8.0.81 起设置项基类迁出 newtips.model 接口，旧锚点 0 命中，由 [classBaseSettingItemV81] 覆盖。 */
    override val supersededAnchors: Map<String, String> = mapOf(
        "WeSettingsInjector:classBaseSettingItem" to
                "8.0.81 把 newtips 接口从 com.tencent.mm.plugin.newtips.model 迁到 az3，旧 addInterface 过滤 0 命中，改由 classBaseSettingItemV81 覆盖",
    )

    /** 设置项基类：8.0.81 优先新锚点，8.0.80 及更早回退旧锚点。 */
    private val baseSettingItemAvailable: Boolean
        get() = !classBaseSettingItemV81.isPlaceholder || !classBaseSettingItem.isPlaceholder

    private val baseSettingItemClass: Class<*>
        get() = (if (!classBaseSettingItemV81.isPlaceholder) classBaseSettingItemV81 else classBaseSettingItem).clazz

    /** 注入是一次性的：DexKit 补适配完成后会再调一次，重复安装会在设置列表里加两份。 */
    private var legacyInjectionInstalled = false
    private var modernInjectionInstalled = false

    private const val PREFS_KEY = "wekit_settings_entry"
    private const val PREFS_TITLE = "${BuildConfig.BRAND} 设置"
    private const val PREFERENCE_CLASS_NAME = "com.tencent.mm.ui.base.preference.Preference"

    @SuppressLint("NonUniqueDexKitData")
    override fun resolveDex(dexKit: DexKitBridge) {
        // 零命中 / 多命中都只让入口降级：抛异常会中断整轮 resolveDex，其它锚点一起装不上。
        val prefClass = dexKit.findClass {
            matcher { className = PREFERENCE_CLASS_NAME }
        }.singleOrNull() ?: run {
            WeLogger.e(TAG, "Preference 类未找到或多命中，设置入口不可用")
            return
        }

        methodSetKey.find(dexKit, allowMultiple = true) {
            searchPackages("com.tencent.mm.ui.base.preference")
            matcher {
                declaredClass = PREFERENCE_CLASS_NAME
                returnType = "void"
                paramTypes("java.lang.String")
                usingStrings("Preference")
            }
        }

        val setTitleCandidates = prefClass.findMethod {
            matcher {
                returnType = "void"
                paramTypes("java.lang.CharSequence")
            }
        }
        if (setTitleCandidates.isNotEmpty()) {
            methodSetTitle.setDescriptor(setTitleCandidates.last())
        }

        val getKeyCandidates = prefClass.findMethod {
            matcher {
                paramCount = 0
                returnType = "java.lang.String"
            }
        }

        val targetGetKey = getKeyCandidates.firstOrNull { it.name != "toString" }

        if (targetGetKey != null) {
            methodGetKey.setDescriptor(targetGetKey)
        }

        val adapterClass = dexKit.findClass {
            searchPackages("com.tencent.mm.ui.base.preference")
            matcher {
                superClass = "android.widget.BaseAdapter"
                methods {
                    add {
                        modifiers = Modifier.PUBLIC
                        name = "getView"
                        paramCount = 3
                    }
                    add {
                        name = "<init>"
                        paramCount = 3
                    }
                }
            }
        }.singleOrNull()

        if (adapterClass != null) {
            methodAddPref.find(dexKit, allowMultiple = true) {
                searchPackages("com.tencent.mm.ui.base.preference")
                matcher {
                    declaredClass = adapterClass.name
                    paramTypes(PREFERENCE_CLASS_NAME, "int")
                    returnType = "void"
                }
            }
        }
    }

    override fun onEnable() {
        runCatching {
            hookLauncherUi()
        }.onFailure { WeLogger.w(TAG, "failed to hook LauncherUI") }

        WeChatInputBarApi.addListener(this)

        runCatching {
            injectLegacy()
        }.onFailure { WeLogger.w(TAG, "failed to inject into legacy settings") }

        runCatching {
            injectModern()
        }.onFailure { WeLogger.w(TAG, "failed to inject into modern settings", it) }
    }

    override fun onDisable() {
        WeChatInputBarApi.removeListener(this)
    }

    override fun onTextChanged(chatFooter: ChatFooter, text: String) {
        if (text != "#wcx") return
        chatFooter.lastText = ""
        openSettingsDialog(chatFooter.context)
    }

    private fun injectLegacy() {
        if (legacyInjectionInstalled) return
        val clsSettingsUi = "${PackageNames.WECHAT}.plugin.setting.ui.setting.SettingsUI"
            .toClassOrNull() ?: run {
            WeLogger.d(TAG, "legacy settings class not found, skipping（8.0.76+ 走新注入路径，属预期）")
            return
        }
        // 旧版设置页的 4 个方法锚点未解析时不装：hook 里 invoke 占位符会每次打开设置都报错。
        val legacyDelegates = listOf(methodSetKey, methodSetTitle, methodGetKey, methodAddPref)
        if (legacyDelegates.any { it.isPlaceholder }) {
            WeLogger.d(TAG, "legacy settings 锚点未解析，本轮跳过注入")
            return
        }

        clsSettingsUi.reflekt().firstMethod {
            name = "initView"
            parameterCount = 0
        }.hookAfter {
            val context = thisObject as SettingsUI

            try {
                val prefInstance = IconPreference(context)

                methodSetKey.method.invoke(prefInstance, PREFS_KEY)
                methodSetTitle.method.invoke(prefInstance, PREFS_TITLE)

                val prefScreen = context.reflekt().invokeMethod("getPreferenceScreen", superclass = true)

                methodAddPref.method.invoke(prefScreen, prefInstance, 0)

            } catch (e: Throwable) {
                WeLogger.e(TAG, "failed to insert pref item", e)
            }
        }

        clsSettingsUi.reflekt().firstMethod { name = "onPreferenceTreeClick" }
            .hookBefore {
                try {
                    if (args.size < 2) return@hookBefore
                    val preference = args[1] ?: return@hookBefore

                    val key = methodGetKey.method.invoke(preference) as? String

                    if (PREFS_KEY == key) {
                        val activity = thisObject as Activity

                        openSettingsDialog(activity)

                        try {
                            // 仅当原方法返回 boolean 时才设置 result = true
                            if (method is java.lang.reflect.Method) {
                                val returnType = (method as java.lang.reflect.Method).returnType
                                if (returnType == Boolean::class.javaPrimitiveType || returnType == java.lang.Boolean::class.java) {
                                    result = true
                                }
                            }
                        } catch (e: Throwable) {
                            // 兜底异常捕获，防止单条 Hook 异常导致微信主线程崩溃
                        }
                    }
                } catch (e: Throwable) {
                    WeLogger.e(TAG, "onPreferenceTreeClick hook 异常", e)
                }
            }
        legacyInjectionInstalled = true
    }

    private lateinit var mGetPageGroupItemClass: String
    private lateinit var mGetLevel: String
    private lateinit var mOnClick: String
    private lateinit var mGetKey: String
    private lateinit var mGetSettingLocation: String
    private lateinit var mGetNameResId: String
    private lateinit var mGetGroupNameResId: String
    private lateinit var mGetSwitchState: String
    private lateinit var mGetSwitchProperty: String

    private fun resolveMethodNames() {
        if (::mGetPageGroupItemClass.isInitialized) return

        // this is only used for resolving method names, so we'll hard-code SettingGroupAccountInfo
        SettingGroupAccountInfo::class.java.declaredMethods.run {
            mGetPageGroupItemClass = first { m -> m.returnType == Class::class.java }.name
            mGetLevel = methodSettingGroupAccountInfoReturns1.method.name
            mOnClick = first { m -> m.parameterCount == 3 }.name
            mGetKey = methodSettingGroupAccountInfoGetStringId.method.name
            mGetSettingLocation =
                last { m -> m.returnType == classSettingLocation.clazz }.name
            mGetNameResId =
                last { m ->
                    m.returnType == int &&
                            m.name != methodSettingGroupAccountInfoReturns1.method.name
                }.name
            mGetGroupNameResId = methodSettingGroupPersonalInfoGetGroupNameResId.method.name
            mGetSwitchState = classBaseSettingSwitchItem.reflekt().firstMethod {
                modifiers(Modifier.ABSTRACT)
                returnType = bool
            }.name
            mGetSwitchProperty = classBaseSettingSwitchItem.reflekt().firstMethod {
                modifiers(Modifier.ABSTRACT)
                returnType { !it.isBuiltin }
            }.name

            // non-play 8.0.69: C6, K6, Q6, w6, x6, z6, u6, W6, V6
            // non-play 8.0.70: k7, r7, w7, g7, h7, j7, ...
            // non-play 8.0.71: p7, w7, B7, l7, m7, o7, ...
            // play 8.0.69 (3022): E6, N6, U6, A6, B6, D6, ...
            WeLogger.d(
                TAG,
                "resolved all method names: $mGetPageGroupItemClass, $mGetLevel, $mOnClick, $mGetKey, $mGetSettingLocation, $mGetNameResId, $mGetGroupNameResId, " +
                        "$mGetSwitchState, $mGetSwitchProperty"
            )
        }
    }

    private fun injectModern() {
        if (modernInjectionInstalled) return
        "${PackageNames.WECHAT}.plugin.setting.ui.setting_new.settings.SettingGroupMain".toClassOrNull()
            ?: run {
                WeLogger.w(TAG, "modern settings class not found, skipping")
                return
            }

        // 锚点没解析全时直接跳过：下面 resolveMethodNames() 会读 .clazz / .method，
        // 占位委托会抛异常，而异常只会被 onEnable 的 runCatching 吞成一条没有堆栈的 W。
        val requiredDelegates = listOf(
            classSettingItemClassesProvider, classBaseSettingSwitchItem,
            classSettingLocation, methodSettingGroupAccountInfoGetStringId,
            methodSettingGroupAccountInfoReturns1, methodSettingGroupPersonalInfoGetGroupNameResId,
            methodResourceHelperGetStringById,
        )
        // 基类锚点有新旧两条路径（8.0.81 / ≤8.0.80），任一解析成功即可，算作一项。
        val unresolved = requiredDelegates.count { it.isPlaceholder } +
                if (baseSettingItemAvailable) 0 else 1
        if (unresolved > 0) {
            WeLogger.d(
                TAG,
                "modern settings 锚点未解析（$unresolved/${requiredDelegates.size + 1}），本轮跳过注入；" +
                    "下次 DexKit 适配完成后自动生效"
            )
            return
        }

        resolveMethodNames()

        val settingsManager = WeChatSettingsManager(
            baseSettingItemClass, classBaseSettingSwitchItem.clazz, classSettingLocation.clazz, classSettingItemClassesProvider.clazz,
            BaseSettingPrefUI::class.java, BaseSettingUI::class.java, methodResourceHelperGetStringById.method,
            mGetPageGroupItemClass, mGetLevel, mOnClick, mGetKey, mGetSettingLocation, mGetNameResId, mGetGroupNameResId, mGetSwitchState, mGetSwitchProperty
        )

        settingsManager.createItem {
            // key 只在本次注入内用于标识这个设置组，微信不持久化，改名不影响已有配置
            key = "SettingGroup_Main_Module1"
            title = "${BuildConfig.BRAND} 设置"
            level = 1
            groupTitle = "插件"
            pageClass = SettingGroupMain::class.java
            parentClass = SettingAdditionHeaderSearch::class.java
            childClass = SettingGroupPersonalInfo::class.java
            onClick = {
                try {
                    openSettingsDialog(it)
                } catch (e: Throwable) {
                    WeLogger.e(TAG, "modern settings onClick 异常", e)
                }
            }
        }
        settingsManager.install()
        modernInjectionInstalled = true
        WeLogger.i(TAG, "modern settings 入口已注入")
    }

    /**
     * DexKit 后台补适配完成后重试注入。
     *
     * 首次安装时 `onEnable()` 跑在缓存全空的那一轮：`injectModern()` 因为 8 个锚点还是
     * 占位符直接跳过。`FeaturesLoader` 不会再次 `startup()` 本功能（避免重复挂 LauncherUI
     * 的 hook），于是设置入口要等下一次微信冷启动才出现。这里只重跑注入本身，两个
     * `*InjectionInstalled` 保证重复调用不会在设置列表里加第二份。
     */
    fun retryInjectionAfterDexResolved() {
        if (!isActive) return
        runCatching { injectLegacy() }
            .onFailure { WeLogger.w(TAG, "补注入 legacy settings 失败", it) }
        runCatching { injectModern() }
            .onFailure { WeLogger.w(TAG, "补注入 modern settings 失败", it) }
        if (legacyInjectionInstalled || modernInjectionInstalled) {
            WeLogger.i(TAG, "DexKit 适配完成，已补注入设置入口")
        } else {
            WeLogger.w(TAG, "DexKit 适配完成，但设置入口仍未注入（锚点可能仍有缺失）")
        }
    }

    private fun hookLauncherUi() {
        LauncherUI::class.reflekt().apply {
            firstMethod { name = "onCreate" }
                .hookBefore {
                    try {
                        val activity = thisObject as Activity
                        if (!consumeOpenRequest(activity)) return@hookBefore
                        // wait for resources & theme to init
                        Handler(Looper.getMainLooper()).postDelayed({
                            openSettingsDialog(activity)
                        }, 500)
                    } catch (e: Throwable) {
                        WeLogger.e(TAG, "hookLauncherUi onCreate 异常", e)
                    }
                }

            firstMethod { name = "onNewIntent" }
                .hookBefore {
                    try {
                        val activity = thisObject as Activity
                        // onNewIntent 的新 Intent 在 args[0]，此时 activity.intent 可能还是旧的。
                        val incoming = args.getOrNull(0) as? Intent
                        if (!consumeOpenRequest(incoming ?: activity.intent)) return@hookBefore
                        if (incoming != null) activity.intent = incoming
                        openSettingsDialog(activity)
                    } catch (e: Throwable) {
                        WeLogger.e(TAG, "hookLauncherUi onNewIntent 异常", e)
                    }
                }

            // 兜底：模块在 LauncherUI 已经创建之后才加载（热重载/框架延迟）时，onCreate 里
            // 读不到启动标记。onResume 再补一次；标记读完即删，避免每次回首页重复打开设置。
            firstMethod { name = "onResume" }
                .hookAfter {
                    try {
                        val activity = thisObject as Activity
                        if (!consumeOpenRequest(activity)) return@hookAfter
                        Handler(Looper.getMainLooper()).postDelayed({
                            openSettingsDialog(activity)
                        }, 300)
                    } catch (e: Throwable) {
                        WeLogger.e(TAG, "hookLauncherUi onResume 异常", e)
                    }
                }
        }
    }

    /** 读取并消费「打开模块设置」的启动标记；重复投递不会反复拉起设置页。 */
    private fun consumeOpenRequest(activity: Activity): Boolean =
        consumeOpenRequest(activity.intent)

    private fun consumeOpenRequest(intent: Intent?): Boolean {
        intent ?: return false
        if (intent.getStringExtra(BuildConfig.TAG) == null) return false
        intent.removeExtra(BuildConfig.TAG)
        return true
    }

    @Suppress("NOTHING_TO_INLINE")
    fun openSettingsDialog(context: Context) {
        // 最简 Intent 即可：模块 Activity 由 ActivityProxy 接管、代理到微信进程启动。
        // 不要额外 setPackage 或换 className —— 代理按 component.className 判定，改了就路由不到。
        try {
            context.startActivity(Intent(context, SettingsActivity::class.java))
        } catch (e: Throwable) {
            WeLogger.e(TAG, "openSettingsDialog 启动失败", e)
        }
    }
}
