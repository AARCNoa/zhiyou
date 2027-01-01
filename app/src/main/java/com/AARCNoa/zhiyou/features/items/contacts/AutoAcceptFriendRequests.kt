package com.AARCNoa.zhiyou.features.items.contacts

import android.annotation.SuppressLint
import android.content.ContentValues
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import com.AARCNoa.zhiyou.ui.utils.ListItem
import androidx.compose.material3.MaterialTheme
import com.AARCNoa.zhiyou.ui.content.OutlinedTextField
import com.AARCNoa.zhiyou.ui.content.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.DexConstructorDelegate
import com.AARCNoa.zhiyou.dexkit.dsl.dexConstructor
import com.AARCNoa.zhiyou.dexkit.dsl.dexMethod
import com.AARCNoa.zhiyou.features.api.core.WeApi
import com.AARCNoa.zhiyou.features.api.core.WeDatabaseApi
import com.AARCNoa.zhiyou.features.api.core.WeDatabaseListenerApi
import com.AARCNoa.zhiyou.features.api.core.WeMessageApi
import com.AARCNoa.zhiyou.features.api.net.WeNetSceneApi
import com.AARCNoa.zhiyou.features.api.core.models.MessageInfo
import com.AARCNoa.zhiyou.features.api.core.models.MessageType
import com.AARCNoa.zhiyou.features.core.ClickableFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.preferences.WePrefs.Companion.prefOption
import com.AARCNoa.zhiyou.ui.content.AlertDialogContent
import com.AARCNoa.zhiyou.ui.content.Button
import com.AARCNoa.zhiyou.ui.content.TextButton
import com.AARCNoa.zhiyou.ui.utils.showComposeDialog
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.android.showToast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.luckypray.dexkit.DexKitBridge
import kotlin.random.Random

@SuppressLint("SetTextI18n")
@Feature(
    name = "自动同意好友申请",
    categories = ["联系人与群组"],
    description = "自动同意好友申请，支持延迟设置、自动发送欢迎语、黑名单过滤"
)
object AutoAcceptFriendRequests : ClickableFeature(), IResolveDex,
    WeDatabaseListenerApi.IInsertListener {

    private const val TAG = "AutoAcceptFriendReq"

    /**
     * `verifyOkClick` 只覆盖「在验证页手动点通过」这一个入口；自动接受走的是
     * `methodVerifyAccept` + `ctorVerifyUserAcceptExecutable`，所以它解析不到不影响本功能。
     */
    override val supersededAnchors: Map<String, String> = mapOf(
        "AutoAcceptFriendRequests:methodVerifyOkClick" to "只覆盖手动点通过入口，自动接受走另一条链路",
        "AutoAcceptFriendRequests:ctorVerifyUserAccept" to
                "8.0.81 起 NetSceneVerifyUser 移出 com.tencent.mm.pluginsdk.model（现 kg5.r3），改由 ctorVerifyUserAcceptV81 覆盖",
    )

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    // ==================== 持久化偏好 ====================
    private var masterEnabled by prefOption("aafr_master_enabled", false)
    private var delayMode by prefOption("aafr_delay_mode", 0) // 0 = fixed, 1 = random
    private var fixedDelayMs by prefOption("aafr_fixed_delay_ms", 1000)
    private var randomDelayMinMs by prefOption("aafr_random_delay_min_ms", 1000)
    private var randomDelayMaxMs by prefOption("aafr_random_delay_max_ms", 5000)
    private var welcomeText by prefOption("aafr_welcome_text", "你好，我已通过你的好友申请")
    private var sendWelcome by prefOption("aafr_send_welcome", true)
    private var blacklistJson by prefOption("aafr_blacklist", "[]")

    // 已处理的好友请求（防重复处理）
    private val processedRequests = mutableSetOf<String>()

    private fun getBlacklist(): Set<String> {
        return runCatching {
            json.decodeFromString(SetSerializer(String.serializer()), blacklistJson)
        }.getOrDefault(emptySet())
    }

    enum class DelayMode(val value: Int, val description: String) {
        FIXED(0, "固定延迟"),
        RANDOM(1, "随机延迟")
    }

    // ==================== DexKit — 好友验证接受方法 ====================

    /**
     * 8.0.76 起 NetSceneVerifyUser 混淆为 pluginsdk.model.m3，旧日志字符串
     * "summerverify opcode[%s], verifyContent[%s], verifyScene[%s]" 被移除，
     * 接受操作的 opcode 改为 MM_VERIFYUSER_VERIFYOK 语义。
     * <init> 内含断言日志 "init MUST use opcode == MM_VERIFYUSER_VERIFYOK"，
     * 以此定位构造器（首参为 opcode）。
     *
     * 8.0.81 实测 VERIFYOK 的数值从 1 变为 3：`kg5.r3.<init>` 断言检查 `opcode == 3`
     * （dg6.a.f 不满足即抛异常），`SayHiWithSnsPermissionUI` 的接受入口也传 3；
     * 同时 `ch5.a` 里 opcode == 1 已是 MM_VERIFYUSER_ADDCONTACT。
     */
    private const val OPCODE_VERIFY_ACCEPT = 1 // 8.0.76~8.0.80: MM_VERIFYUSER_VERIFYOK
    private const val OPCODE_VERIFY_ACCEPT_V81 = 3 // 8.0.81+: MM_VERIFYUSER_VERIFYOK

    // 好友验证接受方法：NetSceneVerifyUser / NetSceneAddFriend 等
    // 在 WeChat 中，接受好友验证的典型方法是 VerifyUserTask 或 NetSceneVerifyUser
    private val methodVerifyAccept by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(
                "This NetSceneVerifyUser init MUST use opcode == MM_VERIFYUSER_VERIFYOK"
            )
        }
    }

    // 8.0.76 的 NetSceneVerifyUser 构造器（m3.<init>），用于主动构造"接受"请求
    // 使用内联查找版 dexConstructor（resolveInlineDex 时自动解析）
    // 解析失败降级为占位符而不是抛错。
    // 8.0.81 起实现类迁出 com.tencent.mm.pluginsdk.model（现 kg5.r3），旧包过滤 0 命中，
    // 保留给 8.0.80 及更早版本兜底。
    private val ctorVerifyUserAccept by dexConstructor(allowFailure = true) {
        searchPackages("com.tencent.mm.pluginsdk.model")
        matcher {
            usingEqStrings("This NetSceneVerifyUser init MUST use opcode == MM_VERIFYUSER_VERIFYOK")
        }
    }

    // 8.0.81 构造器锚点：断言串全 APK 唯一，去掉包名限制后唯一命中
    // kg5.r3.<init>(int,String,String,int,String,int,List,ci5/ij5)。
    private val ctorVerifyUserAcceptV81 by dexConstructor(allowFailure = true) {
        matcher {
            usingEqStrings("This NetSceneVerifyUser init MUST use opcode == MM_VERIFYUSER_VERIFYOK")
        }
    }

    // 8.0.77 修复：DexConstructorDelegate 对构造器解析不友好（解析失败时访问
    // .constructor 会抛 NoSuchMethodException → 自动同意失效）。
    // 改用 DexKit 按字符串直接解析接受入口构造器 <init>（混淆类 p3 的接受入口）。
    // 存为 Executable（兼容 Method / Constructor 两种返回）。
    // 8.0.81 实测 findMethod(<init>).getMethodInstance() 返回 null（日志 resolved: false），
    // 构造请求改走上面的 dexConstructor 委托。
    private var ctorVerifyUserAcceptExecutable: java.lang.reflect.Executable? = null

    /** 当前版本可用的接受入口构造器委托：8.0.81 优先新锚点，老版本回退旧锚点。 */
    private val acceptCtorDelegate: DexConstructorDelegate?
        get() = when {
            !ctorVerifyUserAcceptV81.isPlaceholder -> ctorVerifyUserAcceptV81
            !ctorVerifyUserAccept.isPlaceholder -> ctorVerifyUserAccept
            else -> null
        }

    /** 本模块自己构造接受请求时置真：构造器 hook 不再重复发欢迎语（由 onInsert 路径负责）。 */
    private val selfAcceptConstruction = ThreadLocal.withInitial { false }

    /**
     * 接受请求的 opcode 候选：先按版本选首选值（8.0.81+ 为 3，8.0.76~8.0.80 为 1），
     * 其余候选只在首选构造抛异常（版本判断失效或未知版本）时依次兜底。
     */
    private fun acceptOpcodeCandidates(): IntArray {
        val preferred =
            if (hostVersionAtLeast(8, 0, 81)) OPCODE_VERIFY_ACCEPT_V81 else OPCODE_VERIFY_ACCEPT
        return intArrayOf(preferred) +
                listOf(OPCODE_VERIFY_ACCEPT_V81, OPCODE_VERIFY_ACCEPT, 2)
                    .filter { it != preferred }
                    .toIntArray()
    }

    // 好友验证页面的 initView — 用于检测用户手动进入验证页面时提取信息
    // 备用：如果 NetScene 方法无法匹配，通过验证页面输入来触发
    private val methodVerifyOkClick by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings(
                "MicroMsg.VerifyUserUtil",
                "verify ok clicked"
            )
        }
    }

    override fun resolveDex(dexKit: DexKitBridge) {
        // 8.0.77 首选：接受入口改构造器（混淆类 p3.<init>）。
        // DexConstructorDelegate 解析构造器会失败（NoSuchMethodException），
        // 这里直接用 DexKit 按字符串匹配 <init> 方法（构造器也是 Executable，可 hook）。
        ctorVerifyUserAcceptExecutable = runCatching {
            val results = dexKit.findMethod {
                matcher {
                    name = "<init>"
                    usingEqStrings(
                        "This NetSceneVerifyUser init MUST use opcode == MM_VERIFYUSER_VERIFYOK"
                    )
                }
            }
            results.firstOrNull()?.getMethodInstance(com.AARCNoa.zhiyou.utils.reflection.ClassLoaders.HOST)
        }.getOrNull()
        WeLogger.i(TAG, "ctorVerifyUserAcceptExecutable resolved: ${ctorVerifyUserAcceptExecutable != null}")

        // 8.0.76+：NetSceneVerifyUser 混淆为 m3，<init> 含 MM_VERIFYUSER_VERIFYOK 断言日志
        methodVerifyAccept.find(dexKit, allowFailure = true) {
            matcher {
                usingEqStrings(
                    "This NetSceneVerifyUser init MUST use opcode == MM_VERIFYUSER_VERIFYOK"
                )
            }
        }

        // 旧版特征（8.0.7x 及更早）
        if (methodVerifyAccept.isPlaceholder) {
            methodVerifyAccept.find(dexKit, allowFailure = true) {
                matcher {
                    usingEqStrings(
                        "MicroMsg.NetSceneVerifyUser",
                        "summerverify opcode[%s], verifyContent[%s], verifyScene[%s]"
                    )
                }
            }
        }

        // 更旧版本回退（本地版保留）
        if (methodVerifyAccept.isPlaceholder) {
            methodVerifyAccept.find(dexKit, allowFailure = true) {
                matcher {
                    usingEqStrings(
                        "MicroMsg.NetSceneAddFriend",
                        "verify ok clicked"
                    )
                }
            }
        }

        methodVerifyOkClick.find(dexKit, allowFailure = true) {
            matcher {
                usingEqStrings(
                    "MicroMsg.VerifyUserUtil",
                    "verify ok clicked"
                )
            }
        }
    }

    // ==================== 生命周期 ====================

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)

        // 检查 DexKit 方法是否成功解析
        val verifyUnavailable = methodVerifyAccept.isPlaceholder && acceptCtorDelegate == null
        val verifyOkUnavailable = methodVerifyOkClick.isPlaceholder

        if (verifyUnavailable && verifyOkUnavailable) {
            WeLogger.w(TAG, "当前微信版本暂不支持自动同意好友申请 — DexKit 方法均未匹配")
            runCatching {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    showToast("当前微信版本暂不支持自动同意好友申请")
                }
            }
        }

        // 钩住好友验证接受方法，在微信内部接受好友请求时触发后续逻辑
        // 8.0.77 首选：DexKit 直接解析的接受入口构造器（p3.<init>）
        ctorVerifyUserAcceptExecutable?.let { ctor ->
            runCatching {
                ctor.hookAfter {
                    if (throwable != null) return@hookAfter
                    if (selfAcceptConstruction.get() == true) return@hookAfter
                    if (args.size < 3) return@hookAfter
                    if (!masterEnabled) return@hookAfter
                    val opcode = args[0] as? Int ?: return@hookAfter
                    // 1 = 8.0.76~8.0.80，2 = 更早，3 = 8.0.81+；构造器断言只让 VERIFYOK 通过。
                    if (opcode !in 1..3) return@hookAfter
                    val arg1 = (args[1] as? String)?.takeIf { it.isNotBlank() } ?: return@hookAfter
                    WeLogger.i(TAG, "friend request accepted via ctor(8.0.77): arg1=$arg1")
                    if (sendWelcome && welcomeText.isNotBlank()) {
                        val targetWxId = if (arg1.startsWith("v2_")) {
                            extractWxIdFromVerifyContent(arg1)
                        } else {
                            findNewFriendWxId(arg1)
                        }
                        if (targetWxId.isNotEmpty()) {
                            CoroutineScope(Dispatchers.IO).launch {
                                delay(1500) // 等待好友关系建立
                                runCatching {
                                    WeMessageApi.sendText(targetWxId, welcomeText)
                                    WeLogger.i(TAG, "welcome text sent to $targetWxId")
                                }.onFailure { e ->
                                    WeLogger.e(TAG, "failed to send welcome text", e)
                                }
                            }
                        }
                    }
                }
            }.onFailure { e ->
                WeLogger.e(TAG, "failed to hook ctorVerifyUserAcceptExecutable", e)
            }
        }

        runCatching {
            // 8.0.81：findMethod(<init>).getMethodInstance() 失败（executable == null），
            // 改由 ctorVerifyUserAcceptV81 / ctorVerifyUserAccept 委托拿构造器。
            // executable 已挂过同一构造器时不再重复挂，避免一次接受触发两遍欢迎语。
            val acceptCtor = if (ctorVerifyUserAcceptExecutable == null) {
                acceptCtorDelegate?.let { runCatching { it.constructor }.getOrNull() }
            } else {
                null
            }
            val legacyMethod = if (acceptCtor == null && ctorVerifyUserAcceptExecutable == null) {
                runCatching { methodVerifyAccept.method }.getOrNull()
            } else {
                null
            }
            if (acceptCtor != null) {
                // 8.0.77: NetSceneVerifyUser 混淆为 p3, 接受入口在 <init>(opcode=VERIFYOK), 用构造器 hook
                acceptCtor.hookAfter {
                    if (throwable != null) return@hookAfter
                    if (selfAcceptConstruction.get() == true) return@hookAfter
                    // 8.0.76 的 <init>(opcode, userId, ticket, scene, ...) 与旧版
                    // NetSceneVerifyUser 接受方法参数布局不同，先防护再取参。
                    if (args.size < 3) return@hookAfter
                    if (!masterEnabled) return@hookAfter
                    val opcode = args[0] as? Int ?: return@hookAfter
                    // 8.0.76~8.0.80: MM_VERIFYUSER_VERIFYOK == 1；旧版 == 2；8.0.81+ == 3
                    if (opcode !in 1..3) return@hookAfter

                    // 8.0.76: args[1] = userId(encryptUsername), args[2] = ticket
                    // 旧版: args[1] = verifyContent("v2_encrypt@ticket@scene"), args[2] = verifyScene
                    val arg1 = (args[1] as? String)?.takeIf { it.isNotBlank() } ?: return@hookAfter

                    WeLogger.i(TAG, "friend request accepted via verify: arg1=$arg1")

                    // 发送欢迎语
                    if (sendWelcome && welcomeText.isNotBlank()) {
                        val targetWxId = if (arg1.startsWith("v2_")) {
                            extractWxIdFromVerifyContent(arg1)
                        } else {
                            findNewFriendWxId(arg1)
                        }
                        if (targetWxId.isNotEmpty()) {
                            CoroutineScope(Dispatchers.IO).launch {
                                delay(1500) // 等待好友关系建立
                                runCatching {
                                    WeMessageApi.sendText(targetWxId, welcomeText)
                                    WeLogger.i(TAG, "welcome text sent to $targetWxId")
                                }.onFailure { e ->
                                    WeLogger.e(TAG, "failed to send welcome text", e)
                                }
                            }
                        }
                    }
                }
            } else if (legacyMethod != null) {
                legacyMethod.hookAfter {
                    if (throwable != null) return@hookAfter
                    // 旧版入口保留：8.0.76~8.0.80 接受 opcode == 1，旧版 == 2，8.0.81+ == 3
                    if (args.size < 3) return@hookAfter
                    if (!masterEnabled) return@hookAfter
                    val opcode = args[0] as? Int ?: return@hookAfter
                    if (opcode !in 1..3) return@hookAfter

                    val verifyContent = (args[1] as? String)?.takeIf { it.isNotBlank() } ?: return@hookAfter
                    val verifyScene = (args[2] as? String)?.takeIf { it.isNotBlank() } ?: return@hookAfter

                    WeLogger.i(TAG, "friend request accepted via legacy method: scene=$verifyScene")

                    // 发送欢迎语
                    if (sendWelcome && welcomeText.isNotBlank()) {
                        val targetWxId = extractWxIdFromVerifyContent(verifyContent)
                        if (targetWxId.isNotEmpty()) {
                            CoroutineScope(Dispatchers.IO).launch {
                                delay(1500) // 等待好友关系建立
                                runCatching {
                                    WeMessageApi.sendText(targetWxId, welcomeText)
                                    WeLogger.i(TAG, "welcome text sent to $targetWxId")
                                }.onFailure { e ->
                                    WeLogger.e(TAG, "failed to send welcome text", e)
                                }
                            }
                        }
                    }
                }
            } else if (ctorVerifyUserAcceptExecutable == null) {
                WeLogger.w(TAG, "methodVerifyAccept not resolved, auto-accept will use database listener fallback")
            }
        }.onFailure { e ->
            WeLogger.e(TAG, "failed to hook verify accept", e)
        }
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        processedRequests.clear()
    }

    // ==================== 数据库监听 — 检测好友验证消息 ====================

    override fun onInsert(table: String, values: ContentValues) {
        if (table != "message") return
        if (!masterEnabled) return

        val msgInfo = runCatching { MessageInfo.fromContentValues(values) }.getOrNull() ?: return
        if (msgInfo.isSelfSender) return
        if (msgInfo.typeCode != MessageType.FRIEND_VERIFY.code) return

        val content = msgInfo.content ?: return
        if (content.isEmpty()) return

        // 解析好友验证内容
        val encryptUsername = extractXmlValue(content, "encryptusername")
        val ticket = extractXmlValue(content, "ticket")
        val scene = extractXmlValue(content, "scene") ?: ""

        if (encryptUsername.isNullOrEmpty() || ticket.isNullOrEmpty()) {
            WeLogger.d(TAG, "friend verify message missing required fields")
            return
        }

        // 去重检查
        val requestKey = "$encryptUsername:$ticket"
        if (requestKey in processedRequests) {
            WeLogger.d(TAG, "duplicate friend request, skipped")
            return
        }
        processedRequests.add(requestKey)
        // 清理过期记录
        if (processedRequests.size > 200) {
            processedRequests.clear()
        }

        // 黑名单检查
        val blacklist = getBlacklist()
        if (encryptUsername in blacklist) {
            WeLogger.i(TAG, "user $encryptUsername is in blacklist, skipped")
            return
        }
        // 也检查原始 wxId
        val fromUser = extractXmlValue(content, "fromusername")
        if (fromUser != null && fromUser in blacklist) {
            WeLogger.i(TAG, "user $fromUser is in blacklist, skipped")
            return
        }

        WeLogger.i(TAG, "auto-accepting friend request: encryptUsername=$encryptUsername")

        // 计算延迟
        val delayMs = when (delayMode) {
            DelayMode.RANDOM.value -> {
                val min = randomDelayMinMs.coerceAtLeast(0)
                val max = randomDelayMaxMs.coerceAtLeast(min)
                Random.nextLong(min.toLong(), (max + 1).toLong())
            }
            else -> fixedDelayMs.coerceAtLeast(0).toLong()
        }

        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                if (delayMs > 0) {
                    delay(delayMs)
                }
                acceptFriendRequest(encryptUsername, ticket, scene)
                WeLogger.i(TAG, "friend request accepted: encryptUsername=$encryptUsername")

                // 发送欢迎语
                if (sendWelcome && welcomeText.isNotBlank()) {
                    delay(1500) // 等待好友关系建立
                    val targetWxId = findNewFriendWxId(encryptUsername)
                    if (targetWxId.isNotEmpty()) {
                        WeMessageApi.sendText(targetWxId, welcomeText)
                        WeLogger.i(TAG, "welcome text sent to $targetWxId")
                    }
                }
            }.onFailure { e ->
                WeLogger.e(TAG, "failed to accept friend request", e)
            }
        }
    }

    private fun acceptFriendRequest(encryptUsername: String, ticket: String, scene: String) {
        // 8.0.81 首选：dexConstructor 委托解析的接受入口构造器（findMethod(<init>) 路径在 8.0.81 为 null）
        // 老版本回退到 ctorVerifyUserAcceptExecutable / 旧构造器。
        val acceptCtor = acceptCtorDelegate?.let { runCatching { it.constructor }.getOrNull() }
            ?: (ctorVerifyUserAcceptExecutable as? java.lang.reflect.Constructor<*>)
        if (acceptCtor != null) {
            runCatching {
                val netScene = newAcceptScene(acceptCtor, encryptUsername, ticket, scene)
                WeNetSceneApi.sendNetScene(netScene)
                WeLogger.i(TAG, "verify accept NetScene sent via ctor: encryptUsername=$encryptUsername")
                return
            }.onFailure { e ->
                WeLogger.w(TAG, "accept via ctor failed, trying legacy path", e)
            }
        }
        // 旧版：methodVerifyAccept 解析为真实方法（不是 <init>）时直接调用（opcode 2）
        val legacyMethod = runCatching { methodVerifyAccept.method }.getOrNull()
        if (legacyMethod != null) {
            // 旧版：直接调用接受方法（opcode 2）
            runCatching {
                legacyMethod.invoke(
                    null, // static method
                    2, // opcode = accept
                    "v2_$encryptUsername@$ticket@$scene", // verifyContent
                    "", // verifyScene
                    ""  // additional
                )
            }.onFailure { e ->
                WeLogger.w(TAG, "legacy accept method invoke failed", e)
            }
        } else {
            // 回退：通过数据库操作模拟接受
            // 这是简化的实现，实际接受需要调用微信的 NetScene 接口
            WeLogger.w(TAG, "methodVerifyAccept not available, using fallback accept")
            fallbackAccept(encryptUsername, ticket, scene)
        }
    }

    /**
     * 用已解析的构造器构造「通过验证」的 NetSceneVerifyUser。
     *
     * 首参 opcode 随版本变：8.0.76~8.0.80 为 1，8.0.81+ 为 3，更早为 2。首选值由
     * [acceptOpcodeCandidates] 按版本给出；只有在首选构造抛异常（版本判断失效/未知版本）
     * 时才依次尝试其余候选。8.0.81 的构造器对错误 opcode 会直接抛断言异常，不会真的发出请求。
     * 参数个数同样按构造器 arity 补齐：8.0.81 为 8 参，老版本可能为 6 或 4 参。
     */
    private fun newAcceptScene(
        ctor: java.lang.reflect.Constructor<*>,
        encryptUsername: String,
        ticket: String,
        scene: String,
    ): Any {
        val sceneInt = scene.toIntOrNull() ?: 0
        var lastError: Throwable? = null
        for (opcode in acceptOpcodeCandidates()) {
            val args: Array<Any?> = when (ctor.parameterCount) {
                4 -> arrayOf(opcode, encryptUsername, ticket, sceneInt)
                6 -> arrayOf(opcode, encryptUsername, ticket, sceneInt, "", 0)
                else -> arrayOf(opcode, encryptUsername, ticket, sceneInt, "", 0, null, null)
            }
            try {
                selfAcceptConstruction.set(true)
                try {
                    return ctor.newInstance(*args)
                } finally {
                    selfAcceptConstruction.set(false)
                }
            } catch (e: Throwable) {
                lastError = e
                WeLogger.d(TAG, "accept ctor rejected opcode=$opcode: ${e.javaClass.simpleName}")
            }
        }
        throw lastError ?: IllegalStateException("no accepted opcode for ${ctor.declaringClass.name}")
    }

    private fun fallbackAccept(encryptUsername: String, ticket: String, scene: String) {
        // 回退方案：使用 WeChat 的 AddContact 或 VerifyUser 相关的 NetScene
        // 由于无法确定具体的 DexKit 签名，这里记录日志供用户参考
        WeLogger.w(TAG, "fallback accept not fully implemented, " +
                "request: encryptUsername=$encryptUsername, ticket=$ticket, scene=$scene")
        // 尝试通过 WeChat 的数据库操作来标记好友请求为已处理
        // 实际的自动接受功能需要 DexKit 成功解析 WeChat 的验证方法
    }

    private fun findNewFriendWxId(encryptUsername: String): String {
        // 尝试通过 encryptUsername 查找新好友的 wxId
        // 在 WeChat 中，好友请求被接受后，encryptUsername 会对应到实际 wxId
        return runCatching {
            WeDatabaseApi.rawQuery(
                "SELECT username FROM rcontact WHERE encryptUsername=?",
                arrayOf(encryptUsername)
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
            }
        }.getOrDefault("")
    }

    private fun extractWxIdFromVerifyContent(verifyContent: String): String {
        // 从 verifyContent 中提取 wxId
        // 格式通常是 "v2_encryptUsername@ticket@scene"
        return runCatching {
            val parts = verifyContent.split("@")
            if (parts.size >= 2) {
                val encryptUsername = parts[0].removePrefix("v2_")
                findNewFriendWxId(encryptUsername)
            } else ""
        }.getOrDefault("")
    }

    private fun extractXmlValue(xml: String, tag: String): String? {
        val regex = Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL)
        return regex.find(xml)?.groupValues?.getOrNull(1)?.trim()
    }

    // ==================== UI ====================

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var localMasterEnabled by remember { mutableStateOf(masterEnabled) }
            var localDelayMode by remember { mutableStateOf(delayMode) }
            var localFixedDelayMs by remember { mutableStateOf(fixedDelayMs) }
            var localRandomMinMs by remember { mutableStateOf(randomDelayMinMs) }
            var localRandomMaxMs by remember { mutableStateOf(randomDelayMaxMs) }
            var localWelcomeText by remember { mutableStateOf(welcomeText) }
            var localSendWelcome by remember { mutableStateOf(sendWelcome) }
            var localBlacklistJson by remember { mutableStateOf(blacklistJson) }
            var localBlacklist by remember { mutableStateOf(getBlacklist().joinToString("\n")) }

            AlertDialogContent(
                title = { Text("自动同意好友申请") },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    ) {
                        // 总开关
                        ListItem(
                            modifier = Modifier.clickable { localMasterEnabled = !localMasterEnabled },
                            trailingContent = {
                                Switch(checked = localMasterEnabled, onCheckedChange = null)
                            },
                            headlineContent = { Text("启用自动同意", fontWeight = FontWeight.SemiBold) },
                            supportingContent = { Text("开启后自动同意收到的所有好友申请") }
                        )

                        if (localMasterEnabled) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                            // 延迟设置
                            Text("延迟设置", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

                            DelayMode.values().forEach { mode ->
                                ListItem(
                                    modifier = Modifier.clickable { localDelayMode = mode.value },
                                    trailingContent = {
                                        Text(if (localDelayMode == mode.value) "✓" else "")
                                    },
                                    headlineContent = { Text(mode.description) }
                                )
                            }

                            when (localDelayMode) {
                                DelayMode.FIXED.value -> {
                                    val presets = listOf(0 to "立即", 500 to "0.5秒", 1000 to "1秒", 2000 to "2秒", 3000 to "3秒", 5000 to "5秒")
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        presets.forEach { (ms, label) ->
                                            FilterChip(
                                                selected = localFixedDelayMs == ms,
                                                onClick = { localFixedDelayMs = ms },
                                                label = { Text(label) }
                                            )
                                        }
                                    }
                                    OutlinedTextField(
                                        value = localFixedDelayMs.toString(),
                                        onValueChange = { v ->
                                            v.toIntOrNull()?.let { localFixedDelayMs = it.coerceIn(0, 60000) }
                                        },
                                        label = { Text("自定义延迟（毫秒）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                                    )
                                }
                                DelayMode.RANDOM.value -> {
                                    OutlinedTextField(
                                        value = localRandomMinMs.toString(),
                                        onValueChange = { v ->
                                            v.toIntOrNull()?.let { localRandomMinMs = it.coerceIn(0, 60000) }
                                        },
                                        label = { Text("最小延迟（毫秒）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                                    )
                                    Spacer(Modifier.padding(top = 4.dp))
                                    OutlinedTextField(
                                        value = localRandomMaxMs.toString(),
                                        onValueChange = { v ->
                                            v.toIntOrNull()?.let { localRandomMaxMs = it.coerceIn(0, 60000) }
                                        },
                                        label = { Text("最大延迟（毫秒）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                                    )
                                }
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                            // 欢迎语
                            ListItem(
                                modifier = Modifier.clickable { localSendWelcome = !localSendWelcome },
                                trailingContent = {
                                    Switch(checked = localSendWelcome, onCheckedChange = null)
                                },
                                headlineContent = { Text("自动发送欢迎语") },
                                supportingContent = { Text("通过好友申请后自动发送一条消息") }
                            )

                            if (localSendWelcome) {
                                OutlinedTextField(
                                    value = localWelcomeText,
                                    onValueChange = { localWelcomeText = it },
                                    label = { Text("欢迎语内容") },
                                    minLines = 2,
                                    maxLines = 4,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                                )
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                            // 黑名单
                            Text("黑名单管理", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "黑名单中的用户不会自动同意（每行一个 wxId）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp)
                            )
                            OutlinedTextField(
                                value = localBlacklist,
                                onValueChange = { localBlacklist = it },
                                label = { Text("黑名单 wxId") },
                                minLines = 3,
                                maxLines = 8,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                            )
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text("取消") }
                },
                confirmButton = {
                    Button(onClick = {
                        val newBlacklist = localBlacklist.lines()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .toSet()

                        masterEnabled = localMasterEnabled
                        delayMode = localDelayMode
                        fixedDelayMs = localFixedDelayMs
                        randomDelayMinMs = localRandomMinMs
                        randomDelayMaxMs = localRandomMaxMs
                        welcomeText = localWelcomeText
                        sendWelcome = localSendWelcome
                        blacklistJson = json.encodeToString(newBlacklist)
                        showToast("设置已保存")
                        onDismiss()
                    }) { Text("保存") }
                }
            )
        }
    }
}
