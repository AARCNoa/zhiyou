package com.AARCNoa.zhiyou.features.api.core

import com.AARCNoa.zhiyou.dexkit.abc.IResolveDex
import com.AARCNoa.zhiyou.dexkit.dsl.dexConstructor
import com.AARCNoa.zhiyou.features.api.core.WeContactApi.deleteContact
import com.AARCNoa.zhiyou.features.api.net.WeNetSceneApi
import com.AARCNoa.zhiyou.features.api.net.WePacketHelper
import com.AARCNoa.zhiyou.features.api.net.models.protobuf.BlockContactProto
import com.AARCNoa.zhiyou.features.api.net.models.protobuf.DelContactProto
import com.AARCNoa.zhiyou.features.api.net.models.protobuf.OpLog
import com.AARCNoa.zhiyou.features.api.net.models.protobuf.UserNameProto
import com.AARCNoa.zhiyou.features.core.ApiFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.utils.WeLogger
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

@Feature(name = "联系人服务", categories = ["API"], description = "提供联系人管理能力")
object WeContactApi : ApiFeature(), IResolveDex {

    private const val TAG = "WeContactApi"

    /** How aggressively [deleteContact] should remove a contact. */
    enum class DeleteMode {
        /** Remove the contact only. */
        DELETE_ONLY,

        /** Block the contact (add to blacklist), then remove it. */
        BLOCK_AND_DELETE
    }

    /**
     * Delete (and optionally block) a contact via the `oplog` CGI.
     *
     * Modern WeChat has no standalone `deletecontact` CGI; contact removal is funneled through
     * the generic oplog endpoint as [OpLog.CMD_DELETE_CONTACT] (and [OpLog.CMD_BLOCK_CONTACT]
     * for blocking). [DeleteMode.BLOCK_AND_DELETE] packs both operations into a single oplog request.
     *
     * Suspends until the server responds, returning `true` on success and `false` on failure.
     * Callers that delete in bulk should space out invocations themselves, as WeChat's server
     * rate-limits these requests.
     */
    suspend fun deleteContact(wxId: String, mode: DeleteMode = DeleteMode.DELETE_ONLY): Boolean =
        suspendCancellableCoroutine { cont ->
            try {
                val operations = buildList {
                    if (mode == DeleteMode.BLOCK_AND_DELETE) {
                        add(OpLog.operation(OpLog.CMD_BLOCK_CONTACT, BlockContactProto(UserNameProto(wxId))))
                    }
                    add(OpLog.operation(OpLog.CMD_DELETE_CONTACT, DelContactProto(UserNameProto(wxId))))
                }

                WePacketHelper.sendCgiRaw(
                    "/cgi-bin/micromsg-bin/oplog", 681, 0, 0, OpLog.encodeRequest(operations)
                ) {
                    onSuccess { _ -> if (cont.isActive) cont.resume(true) }
                    onFailure { errType, errCode, errMsg ->
                        WeLogger.w(TAG, "deleteContact $wxId failed: $errType, $errCode, $errMsg")
                        if (cont.isActive) cont.resume(false)
                    }
                }
            } catch (e: Exception) {
                WeLogger.e(TAG, "deleteContact $wxId failed", e)
                if (cont.isActive) cont.resume(false)
            }
        }

    /**
     * 8.0.80 及更早版本的构造器锚点：`com.tencent.mm.pluginsdk.model` 包过滤。
     * 8.0.81 起 NetSceneVerifyUser 被 R8 迁出该包（现 `kg5.r3`），旧锚点 0 命中，
     * 由 [ctorNetSceneVerifyUserV81] 覆盖；保留作老版本兜底。
     */
    private val ctorNetSceneVerifyUser by dexConstructor(allowFailure = true) {
        searchPackages("com.tencent.mm.pluginsdk.model")
        matcher {
            usingEqStrings("MicroMsg.NetSceneVerifyUser.dkverify", "getLabelIdList, %s")
        }
    }

    /**
     * 8.0.81 构造器锚点：TAG `MicroMsg.NetSceneVerifyUser.dkverify` 与 LabelIdList 解析失败日志
     * 方法级 AND，去掉包名限制后全 APK 唯一命中
     * `kg5.r3.<init>(int,String,String,int,String,int,List,ci5/ij5)`。
     */
    private val ctorNetSceneVerifyUserV81 by dexConstructor(allowFailure = true) {
        matcher {
            usingEqStrings("MicroMsg.NetSceneVerifyUser.dkverify", "getLabelIdList, %s")
        }
    }

    override val supersededAnchors: Map<String, String> = mapOf(
        "WeContactApi:ctorNetSceneVerifyUser" to
                "8.0.81 起 NetSceneVerifyUser 移出 com.tencent.mm.pluginsdk.model（现 kg5.r3），改由 ctorNetSceneVerifyUserV81 覆盖",
    )

    /** 当前版本可用的构造器委托：8.0.81 优先新锚点，老版本回退旧锚点。 */
    private fun verifyUserCtor(): java.lang.reflect.Constructor<*>? =
        sequenceOf(ctorNetSceneVerifyUserV81, ctorNetSceneVerifyUser)
            .filter { !it.isPlaceholder }
            .mapNotNull { runCatching { it.constructor }.getOrNull() }
            .firstOrNull()

    /**
     * 构造器首参（opcode）候选：原实现固定传 3（8.0.81 已确认 VERIFYOK == 3），
     * 构造失败（老版本 opcode 语义不同）时再退回 1/2，不靠盲试决定首选值。
     */
    private val VERIFY_USER_OPCODES = intArrayOf(3, 1, 2)

    fun verifyUser(userId: String, ticket: String, scene: Int, privacy: Int = 0) {
        try {
            val ctor = verifyUserCtor() ?: run {
                WeLogger.w(TAG, "verifyUser 不可用：NetSceneVerifyUser 构造器未解析")
                return
            }
            var lastError: Throwable? = null
            for (opcode in VERIFY_USER_OPCODES) {
                try {
                    // 构造器参数个数随版本增长：8.0.81 为 8 参
                    // (opcode, user, ticket, scene, "", privacy, labelList, callback)，老版本 4/6 参。
                    val args: Array<Any?> = when (ctor.parameterCount) {
                        4 -> arrayOf(opcode, userId, ticket, scene)
                        6 -> arrayOf(opcode, userId, ticket, scene, "", privacy)
                        else -> arrayOf(opcode, userId, ticket, scene, "", privacy, null, null)
                    }
                    val netScene = ctor.newInstance(*args)
                    WeNetSceneApi.sendNetScene(netScene)
                    return
                } catch (e: Throwable) {
                    lastError = e
                }
            }
            val error = lastError
            if (error != null) {
                WeLogger.w(TAG, "verifyUser failed for all opcode candidates", error)
            } else {
                WeLogger.w(TAG, "verifyUser failed for all opcode candidates")
            }
        } catch (e: Exception) {
            WeLogger.e("WeContactApi", "verifyUser failed", e)
        }
    }
}
