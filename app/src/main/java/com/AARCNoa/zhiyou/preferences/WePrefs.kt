package com.AARCNoa.zhiyou.preferences

import android.content.SharedPreferences
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

@Suppress("unused")
abstract class WePrefs protected constructor() : SharedPreferences, SharedPreferences.Editor {

    fun getBoolOrFalse(key: String): Boolean {
        return getBoolean(key, false)
    }

    fun getString(key: String): String? {
        return getString(key, null)
    }

    fun getStringOrDef(key: String, def: String): String {
        return getString(key, def)!!
    }

    @JvmName("getStringOrDefNullable")
    fun getStringOrDef(key: String, def: String?): String? {
        return getString(key, def)
    }

    fun getStringSetOrDef(key: String, def: Set<String>): Set<String> {
        return getStringSet(key, def)!!
    }

    abstract fun getObject(key: String): Any?

    abstract fun getBytes(key: String, defValue: ByteArray?): ByteArray?

    abstract fun getBytesOrDefault(key: String, defValue: ByteArray): ByteArray

    abstract fun putBytes(key: String, value: ByteArray)

    abstract fun save()

    abstract fun putObject(key: String, obj: Any): WePrefs

    /** 压缩底层存储、丢弃已删除键留下的旧字节。默认实现为空。 */
    open fun trimStorage() {}

    fun containsKey(k: String): Boolean {
        return contains(k)
    }

    override fun edit(): SharedPreferences.Editor {
        return this
    }

    abstract val isReadOnly: Boolean

    abstract val isPersistent: Boolean

    companion object {
        /** 中性文件名；旧版 `wekit_prefs` 由 [com.AARCNoa.zhiyou.loader.utils.NativeLoader] 首次启动时迁移。 */
        const val PREFS_NAME = "mm_prefs"
        const val LEGACY_PREFS_NAME = "wekit_prefs"

        /**
         * 旧 key 里的 `wcx_` 是模块存在性痕迹；首次访问时把值原样迁到中性 key。
         * 迁移失败不影响读取（读取方此时已用新 key，拿默认值即可）。
         */
        private val LEGACY_KEY_RENAMES = linkedMapOf(
            "hsp_wcx_settings" to "hsp_settings_entry",
            "wcx_team_pending" to "team_pending",
        )

        /**
         * 进程内唯一的偏好实例。
         *
         * 用 PUBLICATION 而不是默认的 SYNCHRONIZED：这个 getter 在每一次读开关时都会走到
         * （`prefOption` 的 getValue、[com.AARCNoa.zhiyou.constants.Preferences] 的每个委托），
         * SYNCHRONIZED 会给每次读取加一次 monitor 进出。初始化体是幂等的
         * （MMKV 对同一 id 返回同一个句柄，旧 key 迁移带 contains 判断），并发重复执行无副作用。
         */
        val default by lazy(LazyThreadSafetyMode.PUBLICATION) {
            MmkvPrefsImpl(PREFS_NAME).also { prefs ->
                LEGACY_KEY_RENAMES.forEach { (oldKey, newKey) ->
                    runCatching {
                        if (prefs.contains(oldKey)) {
                            if (!prefs.contains(newKey)) {
                                prefs.getObject(oldKey)?.let { prefs.putObject(newKey, it) }
                            }
                            prefs.remove(oldKey)
                        }
                    }
                }
            }
        }

        fun getBoolOrFalse(key: String): Boolean {
            return default.getBoolOrFalse(key)
        }

        fun getBoolOrDef(key: String, def: Boolean): Boolean {
            return default.getBoolean(key, def)
        }

        fun getString(key: String): String? {
            return default.getString(key)
        }

        fun getStringOrDef(key: String, def: String): String {
            return default.getStringOrDef(key, def)
        }

        @JvmName("getStringOrDefNullable")
        fun getStringOrDef(key: String, def: String?): String? {
            return default.getStringOrDef(key, def)
        }

        fun getStringSetOrDef(key: String, def: Set<String>): Set<String> {
            return default.getStringSetOrDef(key, def)
        }

        fun getStringSet(key: String): Set<String>? {
            return default.getStringSet(key, null)
        }

        fun getLongOrDef(key: String, def: Long): Long {
            return default.getLong(key, def)
        }

        fun getIntOrDef(key: String, def: Int): Int {
            return default.getInt(key, def)
        }

        fun getFloatOrDef(key: String, def: Float): Float {
            return default.getFloat(key, def)
        }

        fun putString(key: String, value: String) {
            default.putString(key, value)
        }

        fun putInt(key: String, value: Int) {
            default.putInt(key, value)
        }

        fun putBool(key: String, value: Boolean) = default.putBoolean(key, value)

        fun putLong(key: String, value: Long) = default.putLong(key, value)

        fun putFloat(key: String, value: Float) = default.putFloat(key, value)

        fun putStringSet(key: String, value: Set<String>) {
            default.putStringSet(key, value)
        }

        fun containsKey(key: String) = default.containsKey(key)

        fun remove(key: String) = default.remove(key)

        // -- Delegate properties --

        /**
         * 偏好代理的唯一模板：读键、写键两个动作由各类型注入。
         *
         * 原先每种类型各写一份 `object : ReadWriteProperty`（getValue / setValue 各一遍），
         * 同一条读写规则要同步改 8 处；现在模板只有这一份，各类型只声明自己的存取动作，
         * 新增一种可存的类型 = 一个 codec + 一个一行工厂。
         */
        private class PrefDelegate<T>(
            private val key: String,
            private val defValue: T,
            private val read: (String, T) -> T,
            private val write: (String, T) -> Unit,
        ) : ReadWriteProperty<Any?, T> {

            override fun getValue(thisRef: Any?, property: KProperty<*>): T = read(key, defValue)

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
                write(key, value)
            }
        }

        fun prefOption(key: String, default: String): ReadWriteProperty<Any?, String> =
            PrefDelegate(key, default, { k, d -> getStringOrDef(k, d) }, { k, v -> putString(k, v) })

        fun prefOption(key: String, default: Int): ReadWriteProperty<Any?, Int> =
            PrefDelegate(key, default, { k, d -> getIntOrDef(k, d) }, { k, v -> putInt(k, v) })

        fun prefOption(key: String, defValue: Boolean): ReadWriteProperty<Any?, Boolean> =
            PrefDelegate(key, defValue, { k, d -> default.getBoolean(k, d) }, { k, v -> putBool(k, v) })

        fun prefOption(key: String, default: Long): ReadWriteProperty<Any?, Long> =
            PrefDelegate(key, default, { k, d -> getLongOrDef(k, d) }, { k, v -> putLong(k, v) })

        fun prefOption(key: String, default: Float): ReadWriteProperty<Any?, Float> =
            PrefDelegate(key, default, { k, d -> getFloatOrDef(k, d) }, { k, v -> putFloat(k, v) })

        fun prefOption(key: String, default: Set<String>): ReadWriteProperty<Any?, Set<String>> =
            PrefDelegate(key, default, { k, d -> getStringSetOrDef(k, d) }, { k, v -> putStringSet(k, v) })

        fun prefOption(key: String, defValue: ByteArray): ReadWriteProperty<Any?, ByteArray> =
            PrefDelegate(key, defValue, { k, d -> default.getBytesOrDefault(k, d) }, { k, v -> default.putBytes(k, v) })

        @JvmName("prefOptionNullable")
        fun prefOption(key: String, defValue: String?): ReadWriteProperty<Any?, String?> =
            PrefDelegate(key, defValue, { k, d -> getStringOrDef(k, d) }, { k, v -> default.putString(k, v) })

        @JvmName("prefOptionNullableBytes")
        fun prefOption(key: String, defValue: ByteArray?): ReadWriteProperty<Any?, ByteArray?> =
            PrefDelegate(key, defValue, { k, d -> default.getBytes(k, d) }, { k, v ->
                if (v != null) default.putBytes(k, v) else remove(k)
            })

        inline fun <reified T : Any> prefOption(
            key: String,
            defValue: T
        ): ReadWriteProperty<Any?, T> =
            object : ReadWriteProperty<Any?, T> {
                override fun getValue(thisRef: Any?, property: KProperty<*>): T {
                    @Suppress("UNCHECKED_CAST")
                    return default.getObject(key) as? T ?: defValue
                }

                override fun setValue(
                    thisRef: Any?,
                    property: KProperty<*>,
                    value: T
                ) {
                    default.putObject(key, value)
                }
            }
    }
}
