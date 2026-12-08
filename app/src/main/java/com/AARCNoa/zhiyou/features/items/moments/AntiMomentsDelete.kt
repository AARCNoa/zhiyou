package com.AARCNoa.zhiyou.features.items.moments

import android.content.ContentValues
import android.database.Cursor
import com.AARCNoa.zhiyou.features.api.core.WeApi
import com.AARCNoa.zhiyou.features.api.core.WeDatabaseListenerApi
import com.AARCNoa.zhiyou.features.api.net.WeProtoData
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.WeLogger

@Feature(name = "朋友圈防撤回", categories = ["朋友圈"], description = "拦截他人朋友圈删除并添加标记")
object AntiMomentsDelete : SwitchFeature(), WeDatabaseListenerApi.IUpdateListener, WeDatabaseListenerApi.IDeleteFilter {

    private const val TAG = "AntiMomentsDelete"
    private const val TBL_SNS_INFO = "SnsInfo"
    const val INTERCEPT_MARKER = "[拦截删除]"

    /** 只处理单行精确删除；IN/AND/批量清理一律放行。 */
    private val SIMPLE_DELETE = Regex("^(snsid|rowid|localid)\\s*=\\s*(\\?|\\d+)$")

    /**
     * 微信有时会绕过 update，直接 `DELETE FROM SnsInfo WHERE snsId=...` 删行。
     *
     * 这里不能调用 WeMomentsApi.getSnsInfoBySnsId：它会通过 p4.pk() 构造
     * SnsInfoStorage（f2），而 f2.<init> 本身就会执行一次 delete，重新进入本 hook，
     * 形成无限递归，主线程 ANR。
     *
     * 所以直接对同一个 SQLiteDatabase 做只读查询，拿 userName 判断作者；
     * 不构造 SnsInfoStorage，也不会触发 delete。
     */
    override fun onUpdate(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?, conflictAlgorithm: Int) {
        try {
            when (table) {
                TBL_SNS_INFO -> handleSnsRecord(values)
            }
        } catch (ex: Throwable) {
            WeLogger.e(TAG, "拦截处理异常", ex)
        }
    }

    override fun allowDelete(
        table: String,
        whereClause: String?,
        whereArgs: Array<String>?,
        database: Any?,
    ): Boolean {
        if (!table.equals(TBL_SNS_INFO, ignoreCase = true)) return true
        // 防御性重入保护：即使底层 cursor/关闭动作意外触发 delete，也直接放行。
        if (inDeleteFilter.get() == true) return true
        inDeleteFilter.set(true)
        return try {
            val clause = whereClause?.lowercase().orEmpty()
            if (clause.isBlank()) return true

            val arg = whereArgs?.firstOrNull()
            val match = SIMPLE_DELETE.find(clause) ?: return true
            val column = if (match.groupValues[1] == "snsid") "snsId" else "rowid"
            val rawId = match.groupValues[2].takeIf { it != "?" } ?: arg ?: return true
            val id = if (column == "snsId") {
                rawId.toLongOrNull()?.toString() ?: return true
            } else {
                rawId.toIntOrNull()?.toString() ?: return true
            }

            val owner = queryOwner(database, column, id)?.trim().orEmpty()
            if (!loggedFirstDeleteQuery) {
                loggedFirstDeleteQuery = true
                WeLogger.i(TAG, "delete filter active: column=$column id=$id owner=${owner.ifEmpty { "null" }}")
            }
            val self = WeApi.selfWxId
            if (owner.isEmpty() || self.isEmpty() || owner == self) return true

            logDeleteThrottled(owner, clause, arg)
            false
        } catch (e: Throwable) {
            WeLogger.w(TAG, "删除过滤失败，放行", e)
            true
        } finally {
            inDeleteFilter.set(false)
        }
    }

    /** 只读查 SnsInfo 作者；失败返回 null，调用方按“查不到就放行”处理。 */
    private fun queryOwner(database: Any?, column: String, id: String): String? {
        if (database == null || id.isBlank()) return null
        return runCatching {
            val rawQuery = database.javaClass.methods.firstOrNull {
                it.name == "rawQuery" &&
                    it.parameterTypes.size == 2 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == Array<String>::class.java
            } ?: return@runCatching null

            val cursor = rawQuery.invoke(
                database,
                "SELECT userName FROM SnsInfo WHERE $column=? LIMIT 1",
                arrayOf(id),
            ) as? Cursor ?: return@runCatching null

            cursor.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrElse {
            WeLogger.w(TAG, "查询 SnsInfo 作者失败", it)
            null
        }
    }

    private val inDeleteFilter = ThreadLocal<Boolean>()

    @Volatile
    private var loggedFirstDeleteQuery = false

    @Volatile
    private var lastDeleteLogAt = 0L

    private fun logDeleteThrottled(owner: String, clause: String, arg: String?) {
        val now = System.currentTimeMillis()
        if (now - lastDeleteLogAt < 60_000L) return
        lastDeleteLogAt = now
        WeLogger.i(TAG, "blocked SnsInfo delete: owner=$owner where=$clause arg=$arg")
    }

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
    }

    private fun handleSnsRecord(values: ContentValues) {
        val typeVal = values.get("type") as? Int
        if (typeVal == null) {
            WeLogger.d(TAG, "skip SnsInfo update: no type, keys=${values.keySet()}")
            return
        }
        // 微信只回写部分列时 sourceType 会缺失；缺失按 0 处理，不能直接放弃。
        val sourceVal = values.get("sourceType") as? Int ?: 0
        if (sourceVal != 0) {
            // 正常同步刷新（sourceType=2/130 等），不打印，避免每次刷新刷屏。
            return
        }
        WeLogger.d(
            TAG,
            "SnsInfo deletion candidate: type=$typeVal sourceType=$sourceVal keys=${values.keySet()} " +
                "userName=${values.get("userName")} snsId=${values.get("snsId")} localId=${values.get("localId")}",
        )

        if (!MomentsContentType.allTypeIds.contains(typeVal)) {
            WeLogger.d(TAG, "skip: type=$typeVal not moments content")
            return
        }

        val kindName = MomentsContentType.fromId(typeVal)?.displayName ?: "Unknown[$typeVal]"

        // 移除来源
        values.remove("sourceType")

        // 注入水印
        val contentBytes = values.getAsByteArray("content")
        if (contentBytes == null) {
            WeLogger.d(TAG, "skip: no content bytes")
            return
        }
        try {
            val proto = WeProtoData.fromMessageBytes(contentBytes)

            if (appendWatermark(proto, 5)) {
                values.put("content", proto.toMessageBytes())
                WeLogger.i(TAG, "intercepted: [$kindName], marker injected")
            } else {
                WeLogger.d(TAG, "skip: watermark field 5 not present")
            }
        } catch (e: Exception) {
            WeLogger.e(TAG, "failed to handle moments protobuf", e)
        }
    }

    private fun appendWatermark(proto: WeProtoData, fieldNumber: Int): Boolean {
        try {
            val json = proto.toJsonObject()
            val key = fieldNumber.toString()

            if (!json.has(key)) return false

            val currentVal = json.get(key)

            if (currentVal is String) {
                if (currentVal.contains(INTERCEPT_MARKER)) {
                    return false
                }
                val newVal = "$INTERCEPT_MARKER $currentVal "
                proto.setLenUtf8(fieldNumber, 0, newVal)
                return true
            }
        } catch (e: Exception) {
            WeLogger.e(TAG, "注入标记失败", e)
        }
        return false
    }
}
