package com.AARCNoa.zhiyou.utils.ui

import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.hookBeforeDirectly
import com.AARCNoa.zhiyou.utils.reflection.ClassLoaders
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 微信自带的 RecyclerView 在 ScrollView 等纵向嵌套容器里 measure 时，如果某个
 * child 的 `LayoutParams.mViewHolder` 为 null（原生 addHeaderView / 异步刷新竞态），
 * `LinearLayoutManager.onLayoutChildren -> detachAndScrapAttachedViews -> scrapOrRecycleView`
 * 会对 null 调 `shouldIgnore()`，直接把整个微信进程打崩。
 *
 * 这里只在 `detachAndScrapAttachedViews` 之前摘掉「没有 ViewHolder」的非法 child。
 * 正常 adapter 创建的 child 一定带 ViewHolder，因此不会误删正常行；非嵌套滚动的
 * RecyclerView 直接跳过，避免给普通列表增加反射开销。
 */
object RecyclerViewGuard {

    private const val TAG = "RecyclerViewGuard"
    private const val MAX_ANCESTOR_DEPTH = 32

    @Volatile
    private var installed = false

    /** LayoutParams -> mViewHolder 字段缓存；微信 R8 可能改掉字段名，按类型特征找。 */
    private val holderFieldCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Field>()
    private val noHolderField = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>(),
    )

    fun install() {
        if (installed) return
        synchronized(this) {
            if (installed) return
            runCatching {
                val rvClass = Class.forName(
                    "androidx.recyclerview.widget.RecyclerView",
                    false,
                    ClassLoaders.HOST,
                )
                val lmClass = Class.forName(
                    "androidx.recyclerview.widget.RecyclerView\$LayoutManager",
                    false,
                    ClassLoaders.HOST,
                )
                val getChildViewHolder = runCatching {
                    rvClass.getMethod("getChildViewHolder", View::class.java)
                }.getOrNull()
                val recyclerViewField = findRecyclerViewField(lmClass, rvClass)
                val removeViewAt = findRemoveViewAt(lmClass)

                val detachMethod = lmClass.methods.firstOrNull {
                    it.name == "detachAndScrapAttachedViews" && it.parameterCount == 1
                } ?: return@runCatching

                detachMethod.hookBeforeDirectly {
                    val manager = thisObject ?: return@hookBeforeDirectly
                    val recyclerView = runCatching { recyclerViewField?.get(manager) }
                        .getOrNull() as? ViewGroup ?: return@hookBeforeDirectly
                    if (!isInsideScrollView(recyclerView)) return@hookBeforeDirectly

                    // Remove top-down so indices stay valid while the list shrinks.
                    for (index in recyclerView.childCount - 1 downTo 0) {
                        val child = recyclerView.getChildAt(index) ?: continue
                        var holder = getChildViewHolder?.let { method ->
                            runCatching { method.invoke(recyclerView, child) }.getOrNull()
                        }
                        if (holder == null) holder = holderFromLayoutParams(child.layoutParams)
                        if (holder != null) continue
                        WeLogger.w(
                            TAG,
                            "移除无 ViewHolder 的 RecyclerView child: ${child.javaClass.name}",
                        )
                        val removed = if (removeViewAt != null) {
                            runCatching {
                                removeViewAt.invoke(manager, index)
                                true
                            }.getOrDefault(false)
                        } else {
                            false
                        }
                        if (!removed) {
                            runCatching { recyclerView.removeViewAt(index) }
                        }
                    }
                }
                installed = true
                WeLogger.d(TAG, "RecyclerView 无效 child 防护已安装")
            }.onFailure {
                WeLogger.w(TAG, "RecyclerView 无效 child 防护安装失败（忽略）", it)
            }
        }
    }

    private fun findRecyclerViewField(lmClass: Class<*>, rvClass: Class<*>): Field? =
        runCatching {
            generateSequence<Class<*>>(lmClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull { it.type == rvClass }
                ?.apply { isAccessible = true }
        }.getOrNull()

    private fun findRemoveViewAt(lmClass: Class<*>): Method? = runCatching {
        lmClass.getMethod("removeViewAt", Int::class.javaPrimitiveType)
    }.getOrNull()

    /**
     * Fallback when `RecyclerView.getChildViewHolder` was renamed by the host's R8:
     * the ViewHolder type is the only field type in LayoutParams that declares
     * `shouldIgnore()` (the method named in the crash stack).
     */
    private fun holderFromLayoutParams(params: Any?): Any? {
        val paramsClass = params?.javaClass ?: return null
        holderFieldCache[paramsClass]?.let { field ->
            return runCatching { field.get(params) }.getOrNull()
        }
        if (noHolderField.contains(paramsClass)) return null
        val field = paramsClass.declaredFields.firstOrNull { f ->
            !java.lang.reflect.Modifier.isStatic(f.modifiers) &&
                !f.type.isPrimitive &&
                runCatching { f.type.getMethod("shouldIgnore") }.isSuccess
        }
        if (field == null) {
            noHolderField.add(paramsClass)
            return null
        }
        field.isAccessible = true
        holderFieldCache[paramsClass] = field
        return runCatching { field.get(params) }.getOrNull()
    }

    private fun isInsideScrollView(view: View): Boolean {
        var parent: Any? = view.parent
        var depth = 0
        while (parent is View && depth++ < MAX_ANCESTOR_DEPTH) {
            if (parent is ScrollView) return true
            parent = parent.parent
        }
        return false
    }
}
