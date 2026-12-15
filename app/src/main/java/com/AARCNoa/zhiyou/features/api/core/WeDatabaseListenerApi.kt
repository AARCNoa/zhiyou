package com.AARCNoa.zhiyou.features.api.core

import android.annotation.SuppressLint
import android.content.ContentValues
import com.tencent.wcdb.database.SQLiteDatabase
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClass
import com.AARCNoa.zhiyou.constants.Preferences
import com.AARCNoa.zhiyou.constants.WeChatVersions
import com.AARCNoa.zhiyou.features.core.ApiFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.utils.HostInfo
import com.AARCNoa.zhiyou.utils.WeLogger
import java.util.concurrent.CopyOnWriteArrayList

@SuppressLint("DiscouragedApi")
@Feature(name = "数据库监听服务", categories = ["API"], description = "提供数据库插入、更新与查询监听能力")
object WeDatabaseListenerApi : ApiFeature() {

    fun interface IInsertListener {
        fun onInsert(table: String, values: ContentValues)
    }

    fun interface IUpdateListener {
        fun onUpdate(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?, conflictAlgorithm: Int)
    }

    fun interface IQueryListener {
        fun onQuery(sql: String): String?
    }

    /** 插入过滤器：返回 false 表示阻止本次插入（result 置为 -1）。 */
    fun interface IInsertFilter {
        fun allowInsert(table: String, values: ContentValues): Boolean
    }

    /** 删除过滤器：返回 false 表示阻止本次删除（result 置为 0）。 */
    fun interface IDeleteFilter {
        fun allowDelete(
            table: String,
            whereClause: String?,
            whereArgs: Array<String>?,
            database: Any?,
        ): Boolean
    }

    private const val TAG = "WeDatabaseListenerApi"

    private val insertListeners = CopyOnWriteArrayList<IInsertListener>()
    private val updateListeners = CopyOnWriteArrayList<IUpdateListener>()
    private val queryListeners = CopyOnWriteArrayList<IQueryListener>()
    private val insertFilters = CopyOnWriteArrayList<IInsertFilter>()
    private val deleteFilters = CopyOnWriteArrayList<IDeleteFilter>()

    /**
     * 最近一次 `insertWithOnConflict` 的数据库实例（insert hook 时捕获）。
     * 供需要写库的调用方复用（如会话行重建时取 wcdb SQLiteDatabase 实例）。
     */
    @Volatile
    var lastInsertDb: SQLiteDatabase? = null
        private set

    fun addListener(listener: Any) {
        ensureStarted()
        if (listener is IInsertListener) {
            insertListeners.add(listener)
        }
        if (listener is IUpdateListener) {
            updateListeners.add(listener)
        }
        if (listener is IQueryListener) {
            queryListeners.add(listener)
        }
        if (listener is IInsertFilter) {
            insertFilters.add(listener)
        }
        if (listener is IDeleteFilter) {
            deleteFilters.add(listener)
            WeLogger.i(TAG, "delete filter registered: ${listener.javaClass.simpleName}")
        }
    }

    fun removeListener(listener: Any) {
        if (listener is IInsertListener) {
            insertListeners.remove(listener)
        }
        if (listener is IUpdateListener) {
            updateListeners.remove(listener)
        }
        if (listener is IQueryListener) {
            queryListeners.remove(listener)
        }
        if (listener is IInsertFilter) {
            insertFilters.remove(listener)
        }
        if (listener is IDeleteFilter) {
            deleteFilters.remove(listener)
        }
    }

    override fun onEnable() {
        // 逐步隔离：任一步骤解析失败都不应让整个「数据库监听服务」装挂失败
        // （否则所有依赖 IQueryListener 的功能——如隐藏联系人的通讯录/标签/搜索过滤——会一并失效）
        runCatching { hookDatabaseInsert() }.onFailure { WeLogger.e(TAG, "hookDatabaseInsert failed", it) }
        runCatching { hookDatabaseUpdate() }.onFailure { WeLogger.e(TAG, "hookDatabaseUpdate failed", it) }
        runCatching { hookDatabaseDelete() }.onFailure { WeLogger.e(TAG, "hookDatabaseDelete failed", it) }
        runCatching { hookDatabaseQuery() }.onFailure { WeLogger.e(TAG, "hookDatabaseQuery failed", it) }
    }

    override fun onDisable() {
        insertListeners.clear()
        updateListeners.clear()
        insertFilters.clear()
        deleteFilters.clear()
        queryListeners.clear()
    }

    // ==================== 私有辅助方法 ====================

    private fun formatArgs(args: Array<out Any?>): String {
        return args.mapIndexed { index, arg ->
            "arg[$index](${arg?.javaClass?.simpleName ?: "null"})=$arg"
        }.joinToString(", ")
    }

    private fun logWithStack(
        methodName: String,
        table: String,
        args: Array<out Any?>,
        result: Any? = null
    ) {
        if (!Preferences.verboseLog) return

        val argsInfo = formatArgs(args)
        val resultStr = if (result != null) ", result=$result" else ""
        val stackStr = ", stack=${WeLogger.currentStackTrace}"

        WeLogger.logChunkedD(TAG, "[$methodName] table=$table$resultStr, args=[$argsInfo]$stackStr")
    }

    // ==================== Insert Hook ====================

    private fun hookDatabaseInsert() {
        val insertMethod = runCatching {
            SQLiteDatabase::class.reflekt()
                .firstMethodOrNull {
                    name = "insertWithOnConflict"
                    parameters(String::class, String::class, ContentValues::class, Int::class)
                }
        }.getOrNull()
        if (insertMethod == null) {
            WeLogger.w(TAG, "insertWithOnConflict 未解析，插入监听不可用")
            return
        }
        // before：允许 IInsertFilter 阻止插入
        insertMethod.hookBefore {
            try {
                if (insertFilters.isEmpty()) return@hookBefore

                val table = args[0] as String
                val values = args[2] as ContentValues

                for (filter in insertFilters) {
                    if (!filter.allowInsert(table, values)) {
                        result = -1L
                        WeLogger.i(TAG, "insert blocked by filter: table=$table")
                        break
                    }
                }
            } catch (e: Throwable) {
                WeLogger.e(TAG, "Insert filter dispatch failed", e)
            }
        }
        // after：原逻辑（记录 db 实例 + 通知插入监听）
        insertMethod.hookAfter {
            lastInsertDb = thisObject as? SQLiteDatabase
            try {
                if (insertListeners.isEmpty()) return@hookAfter

                val table = args[0] as String
                val values = args[2] as ContentValues

                logWithStack("Insert", table, args, result)
                insertListeners.forEach { it.onInsert(table, values) }
            } catch (e: Throwable) {
                WeLogger.e(TAG, "Insert dispatch failed", e)
            }
        }
    }

    // ==================== Update Hook ====================

    private fun hookDatabaseUpdate() {
        listOf(
            "com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase"
        ).forEach { className ->
            val updateMethod = runCatching {
                className.toClass().reflekt()
                    .firstMethodOrNull {
                        name = "updateWithOnConflict"
                        parameters(
                            String::class,
                            ContentValues::class,
                            String::class,
                            Array<String>::class,
                            Int::class
                        )
                    }
            }.getOrNull()
            if (updateMethod == null) {
                WeLogger.w(TAG, "updateWithOnConflict 未解析（$className），该库更新监听不可用")
                return@forEach
            }
            updateMethod.hookBefore {
                    try {
                        val table = args[0] as String
                        val values = args[1] as ContentValues
                        val whereClause = args[2] as String?

                        val sourceType = values.getAsInteger("sourceType")
                        if (table.equals("SnsInfo", ignoreCase = true) &&
                            (sourceType == null || sourceType == 0)
                        ) {
                            WeLogger.d(
                                TAG,
                                "update SnsInfo where=$whereClause keys=${values.keySet()} " +
                                    "type=${values.get("type")} sourceType=${values.get("sourceType")} " +
                                    "userName=${values.get("userName")} snsId=${values.get("snsId")} " +
                                    "localId=${values.get("localId")}",
                            )
                        }
                        if (updateListeners.isEmpty()) return@hookBefore

                        @Suppress("UNCHECKED_CAST")
                        val whereArgs = args[3] as Array<String>?
                        val conflictAlgorithm = args[4] as Int

                        logWithStack("Update", table, args)

                        updateListeners.forEach { it.onUpdate(table, values, whereClause, whereArgs, conflictAlgorithm) }
                    } catch (e: Throwable) {
                        WeLogger.e(TAG, "update dispatch failed", e)
                    }
                }
        }
    }

    // ==================== Delete Hook ====================

    /**
     * 删除过滤：朋友圈防撤回需要拦截“他人动态被直接 DELETE 删行”。
     * 两套 wcdb 类都试；delete 返回 int，阻止时 result=0。
     */
    private fun hookDatabaseDelete() {
        listOf(
            "com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase"
        ).forEach { className ->
            val deleteMethod = runCatching {
                className.toClass().reflekt()
                    .firstMethodOrNull {
                        name = "delete"
                        parameters(String::class, String::class, Array<String>::class)
                    }
            }.getOrNull()
            if (deleteMethod == null) {
                WeLogger.w(TAG, "delete 未解析（$className），该库删除监听不可用")
                return@forEach
            }
            deleteMethod.hookBefore {
                try {
                    val table = args[0] as? String ?: return@hookBefore
                    val whereClause = args[1] as? String
                    @Suppress("UNCHECKED_CAST")
                    val whereArgs = args[2] as? Array<String>

                    if (table.equals("SnsInfo", ignoreCase = true)) {
                        WeLogger.d(TAG, "delete SnsInfo where=$whereClause args=${whereArgs?.joinToString()}")
                    }
                    if (deleteFilters.isEmpty()) return@hookBefore
                    if (deleteFilters.any { !it.allowDelete(table, whereClause, whereArgs, thisObject) }) {
                        // delete 返回受影响行数；返回 0 等价于“这一行没删”。
                        if (method is java.lang.reflect.Method &&
                            (method as java.lang.reflect.Method).returnType == Int::class.javaPrimitiveType
                        ) {
                            result = 0
                        }
                        WeLogger.d(TAG, "delete blocked by filter: table=$table where=$whereClause")
                    }
                } catch (e: Throwable) {
                    WeLogger.e(TAG, "Delete filter dispatch failed", e)
                }
            }
            WeLogger.i(TAG, "hooked delete on $className")
        }
    }

    // ==================== Query Hook ====================

    private fun hookDatabaseQuery() {
        val isPlay = HostInfo.isHostGooglePlay
        val version = HostInfo.versionCode
        val isNewVersion = !isPlay && version >= WeChatVersions.MM_8_0_43 || isPlay && version >= WeChatVersions.MM_8_0_48_PLAY

        if (isNewVersion) {
            hookNewQueryMethod()
        } else {
            hookOldQueryMethod()
        }
    }

    private fun hookNewQueryMethod() {
        val queryMethod = runCatching {
            com.tencent.wcdb.compat.SQLiteDatabase::class.reflekt()
                .firstMethodOrNull {
                    name = "rawQuery"
                    parameters(String::class, Array<Any>::class)
                }
        }.getOrNull()
        if (queryMethod == null) {
            WeLogger.w(TAG, "rawQuery 未解析（新版本路径），查询监听不可用")
            return
        }
        queryMethod.hookBefore {
                try {
                    if (queryListeners.isEmpty()) return@hookBefore

                    val sql = args[0] as? String ?: return@hookBefore
                    var currentSql = sql

                    logWithStack("rawQuery", "N/A", args)

                    queryListeners.forEach { listener ->
                        listener.onQuery(currentSql)?.let { currentSql = it }
                    }

                    if (currentSql != sql) {
                        args[0] = currentSql
                        if (Preferences.verboseLog)
                            WeLogger.d(
                                TAG,
                                "[rawQuery] SQL modified: $sql -> $currentSql, stack=${WeLogger.currentStackTrace}"
                            )
                    }
                } catch (e: Throwable) {
                    WeLogger.e(TAG, "New version query dispatch failed", e)
                }
            }
    }

    private fun hookOldQueryMethod() {
        val queryMethod = runCatching {
            SQLiteDatabase::class.reflekt().firstMethodOrNull {
                name = "rawQueryWithFactory"
                parameterCount = 5
            }
        }.getOrNull()
        if (queryMethod == null) {
            WeLogger.w(TAG, "rawQueryWithFactory 未解析（旧版本路径），查询监听不可用")
            return
        }
        queryMethod.hookBefore {
            try {
                if (queryListeners.isEmpty()) return@hookBefore

                val sql = args[1] as? String ?: return@hookBefore
                var currentSql = sql

                logWithStack(
                    "rawQueryWithFactory",
                    args[3] as? String ?: "N/A",
                    args
                )

                queryListeners.forEach { listener ->
                    listener.onQuery(currentSql)?.let { currentSql = it }
                }

                if (currentSql != sql) {
                    args[1] = currentSql
                    if (Preferences.verboseLog)
                        WeLogger.d(
                            TAG,
                            "[rawQueryWithFactory] SQL modified: $sql -> $currentSql, stack=${WeLogger.currentStackTrace}"
                        )
                }
            } catch (e: Throwable) {
                WeLogger.e(TAG, "Old version query dispatch failed", e)
            }
        }
    }
}
