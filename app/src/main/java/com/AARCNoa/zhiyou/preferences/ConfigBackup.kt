package com.AARCNoa.zhiyou.preferences

import android.content.Context
import android.util.Base64
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.tencent.mm.ui.LauncherUI
import com.AARCNoa.zhiyou.activity.TransparentActivity
import com.AARCNoa.zhiyou.utils.HostInfo
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.android.showToastSuspend
import com.AARCNoa.zhiyou.utils.fs.DataIds
import com.AARCNoa.zhiyou.utils.fs.KnownPaths
import com.AARCNoa.zhiyou.utils.serialization.DefaultJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.io.path.exists
import kotlin.io.path.div
import kotlin.io.path.readText
import kotlin.io.path.writeText


// ---------------------------------------------------------------------------
//  配置备份 / 恢复
//
//  从 SettingsPager（UI 文件）抽出来的：这里是纯粹的「遍历 MMKV → JSON → 文件」逻辑，
//  和界面无关。改备份格式时不应该在 900 行的设置页里翻。
// ---------------------------------------------------------------------------

internal fun exportConfig(context: Context) {
    TransparentActivity.launch(context) {
        val exportLauncher = registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            if (uri == null) {
                finish()
                return@registerForActivityResult
            }
            lifecycleScope.launch(Dispatchers.IO) {
                val exportJson = run {
                    val map = WePrefs.default.getAll()
                    val jsonObject = buildJsonObject {
                        // JSON 数字不带类型：Int 范围内的 Long（时间戳、计数）恢复时会被写成 Int，
                        // 之后 getLong 读回默认值。这里把每个 key 的类型单独存一份，恢复时按标签还原。
                        put(TYPE_KEY, buildJsonObject {
                            for ((key, value) in map) put(key, kindOf(value))
                        })
                        for ((key, value) in map) {
                            when (value) {
                                is Boolean -> put(key, value)
                                is Int -> put(key, value)
                                is Long -> put(key, value)
                                is Float -> put(key, value)
                                is Double -> put(key, value)
                                is String -> put(key, value)
                                is Set<*> -> put(key, buildJsonArray {
                                    @Suppress("UNCHECKED_CAST")
                                    (value as Set<String>).forEach { add(it) }
                                })

                                is ByteArray -> put(key, Base64.encodeToString(value, Base64.NO_WRAP))

                                null -> put(key, JsonNull)

                                // 旧实现这里没有 else：字节数组与序列化对象静默丢失，恢复后变成默认值。
                                else -> WeLogger.w("WePrefs", "backup skips unsupported value: $key")
                            }
                        }
                        // 数据文件不属于 WePrefs：聊天分组存在 moduleData/data/<id>.json，
                        // 只打包偏好时，恢复后分组会全部失效；这里连分组一起打包。
                        // 备份键用不透明 ID，不再写 `__file__conversation_groups.json` 这类功能名。
                        runCatching {
                            val groupsFile = KnownPaths.dataFile(DataIds.CONVERSATION_GROUPS)
                            if (groupsFile.exists()) {
                                put("__file__${DataIds.CONVERSATION_GROUPS}.json", groupsFile.readText())
                            }
                        }.onFailure {
                            WeLogger.e("WePrefs", "failed to bundle conversation groups", it)
                        }
                    }
                    DefaultJson.encodeToString(jsonObject)
                }
                runCatching {
                    HostInfo.application.contentResolver.openOutputStream(uri, "w")!!.use { fos ->
                        fos.writer().use { it.write(exportJson) }
                    }
                }.onFailure {
                    showToastSuspend("导出失败!")
                    WeLogger.e("WePrefs", "failed to export", it)
                }.onSuccess { showToastSuspend("导出成功") }
                withContext(Dispatchers.Main) { finish() }
            }
        }
        exportLauncher.launch("prefs_backup.json")
    }
}

internal fun importConfig(context: Context) {
    TransparentActivity.launch(context) {
        val importLauncher = registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri == null) {
                finish()
                return@registerForActivityResult
            }
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    val jsonString = LauncherUI.getInstance()!!.contentResolver.openInputStream(uri)?.use { fis ->
                        fis.reader().readText()
                    } ?: return@launch
                    val jsonObject = DefaultJson.parseToJsonElement(jsonString).jsonObject
                    val types = jsonObject[TYPE_KEY] as? JsonObject
                    for ((key, element) in jsonObject) {
                        if (key == TYPE_KEY) continue
                        // 数据文件还原：__file__<name> 是导出时打包的 data/ 下文件。
                        // 旧备份的键是功能名（如 __file__conversation_groups.json），按映射表
                        // 落到新 data/<id>.json；新备份键本身就是 <id>.json。只接受安全文件名。
                        if (key.startsWith("__file__") && element is JsonPrimitive && element.isString) {
                            val fileName = key.removePrefix("__file__")
                            val legacyId = DataIds.LEGACY_ROOT_FILES[fileName]
                            val safeName = fileName.matches(Regex("[A-Za-z0-9._-]+")) && fileName.endsWith(".json")
                            if (legacyId == null && !safeName) {
                                WeLogger.w("WePrefs", "skip unsafe restore file name: " + fileName)
                                continue
                            }
                            runCatching {
                                val target = if (legacyId != null) {
                                    KnownPaths.dataFile(legacyId)
                                } else {
                                    KnownPaths.dataRoot / fileName
                                }
                                target.parent?.toFile()?.mkdirs()
                                target.writeText(element.content)
                            }.onFailure {
                                WeLogger.e("WePrefs", "failed to restore data file " + fileName, it)
                            }
                            continue
                        }
                        restorePref(key, element, types?.get(key)?.jsonPrimitive?.contentOrNull)
                    }
                }.onFailure {
                    showToastSuspend("导入失败!")
                    WeLogger.e("WePrefs", "failed to import", it)
                }.onSuccess { showToastSuspend("导入成功：聊天分组等数据文件已还原，其余设置重启微信后生效") }
                withContext(Dispatchers.Main) { finish() }
            }
        }
        importLauncher.launch(arrayOf("application/json"))
    }
}

// ---------------------------------------------------------------------------
//  类型标签：JSON 数字不携带类型，恢复时必须靠标签还原
// ---------------------------------------------------------------------------

private const val TYPE_KEY = "__types__"
private const val KIND_BOOL = "bool"
private const val KIND_INT = "int"
private const val KIND_LONG = "long"
private const val KIND_FLOAT = "float"
private const val KIND_STRING = "string"
private const val KIND_SET = "set"
private const val KIND_BYTES = "bytes"

private fun kindOf(value: Any?): String = when (value) {
    is Boolean -> KIND_BOOL
    is Int -> KIND_INT
    is Long -> KIND_LONG
    is Float, is Double -> KIND_FLOAT
    is String -> KIND_STRING
    is Set<*> -> KIND_SET
    is ByteArray -> KIND_BYTES
    else -> "other" // 备份时会被跳过（见 exportConfig 的 else 分支）
}

/**
 * 按导出时的类型标签还原一个偏好。
 *
 * 有标签时严格按标签写：Int 范围内的 Long 不会再被猜成 Int。
 * 没有标签（旧备份）时退回原来的「按 JSON 字面量猜类型」规则。
 */
private fun restorePref(key: String, element: JsonElement, kind: String?) {
    if (element is JsonNull) {
        WePrefs.default.remove(key)
        return
    }
    if (element is JsonArray) {
        WePrefs.default.putStringSet(key, element.mapTo(HashSet()) { it.jsonPrimitive.content })
        return
    }
    val primitive = element as? JsonPrimitive ?: return

    when (kind) {
        KIND_BOOL -> WePrefs.putBool(key, primitive.content == "true")
        KIND_INT -> primitive.intOrNull?.let { WePrefs.putInt(key, it) }
        KIND_LONG -> primitive.longOrNull?.let { WePrefs.putLong(key, it) }
        KIND_FLOAT -> primitive.floatOrNull?.let { WePrefs.putFloat(key, it) }
        KIND_STRING -> WePrefs.default.putString(key, primitive.content)
        KIND_BYTES -> runCatching { Base64.decode(primitive.content, Base64.NO_WRAP) }
            .onSuccess { WePrefs.default.putBytes(key, it) }
            .onFailure { WeLogger.e("WePrefs", "failed to restore bytes for $key", it) }

        else -> when {
            primitive.isString -> WePrefs.default.putString(key, primitive.content)
            primitive.booleanOrNull != null && (primitive.content == "true" || primitive.content == "false") ->
                WePrefs.putBool(key, primitive.boolean)

            primitive.longOrNull != null && primitive.intOrNull == null -> WePrefs.putLong(key, primitive.long)
            primitive.intOrNull != null -> WePrefs.putInt(key, primitive.int)
            primitive.floatOrNull != null -> WePrefs.putFloat(key, primitive.float)
        }
    }
}
