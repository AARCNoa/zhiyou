package com.AARCNoa.zhiyou.utils.fs

import java.security.MessageDigest

/**
 * 模块数据的逻辑 ID → 不透明文件名。
 *
 * 布局见 `notes/design/module-data-layout.md`：数据内容保持明文，只把落盘文件名
 * 收敛为 `sha256("zy:" + logicalId)` 的前 12 位十六进制；固定映射集中在这里，
 * 业务代码不再各自拼功能名。每账号文件用 `sha256("zy:cf:" + wxid)` 前 12 位，
 * DexKit 缓存用 `sha256("zy:dex:" + cacheLabel)` 前 12 位。
 */
object DataIds {

    const val AUTO_ACCEPT_TRANSFER_SETTINGS = "c2b55bfd5293"
    const val CHAT_FOLDERS = "1359a2dcee1e"
    const val CONVERSATION_GROUPS = "fa696d10518f"
    const val CUSTOM_AVATARS_MAP = "d46c8bf075b4"
    const val FEATURE_FLAG_OVERRIDES = "40703c669b1c"
    const val MOMENTS_CUSTOM_BOTTOM_DETAILS = "2fb40e8385e0"
    const val REAL_NAMES = "d916324dffbe"
    const val REAL_NAMES_FIRST_CHAR = "5ac7708e9b0b"
    const val REAL_NAMES_FIRST_CHAR_PROGRESS = "086043fae43d"
    const val RED_PACKET_GROUP_MEMBERS = "d4f547226b1e"
    const val RED_PACKET_SETTINGS = "1bfc6c63e21c"
    const val VIRTUAL_VOIP_VIDEO = "6a35abf5970d"

    /**
     * 旧版根目录文件名（带功能语义）→ 新 data ID。
     *
     * 只用于两处：布局迁移时把旧文件搬到 `data/<id>.json`，以及配置备份恢复旧备份
     * （`__file__conversation_groups.json` 这类键）时定位到新路径。
     */
    val LEGACY_ROOT_FILES: Map<String, String> = linkedMapOf(
        "auto_accept_transfer_settings.json" to AUTO_ACCEPT_TRANSFER_SETTINGS,
        "chat_folders.json" to CHAT_FOLDERS,
        "conversation_groups.json" to CONVERSATION_GROUPS,
        "custom_avatars_map.json" to CUSTOM_AVATARS_MAP,
        "feature_flag_overrides.json" to FEATURE_FLAG_OVERRIDES,
        "moments_custom_bottom_details.json" to MOMENTS_CUSTOM_BOTTOM_DETAILS,
        "real_names.json" to REAL_NAMES,
        "real_names_first_char.json" to REAL_NAMES_FIRST_CHAR,
        "real_names_first_char_progress.json" to REAL_NAMES_FIRST_CHAR_PROGRESS,
        "red_packet_group_members.json" to RED_PACKET_GROUP_MEMBERS,
        "red_packet_settings.json" to RED_PACKET_SETTINGS,
    )

    /** 每账号的对话归拢配置：`data/cf/<sha256("zy:cf:" + wxid)[:12]>.json`。 */
    fun accountFolders(wxid: String): String = sha256Prefix("zy:cf:$wxid")

    /** DexKit 解析缓存：`cache/dex/<sha256("zy:dex:" + cacheLabel)[:12]>.json`。 */
    fun dexCache(cacheLabel: String): String = sha256Prefix("zy:dex:$cacheLabel")

    /** sha256(UTF-8) 的前 12 位十六进制（六字节足够避免固定映射冲突）。 */
    private fun sha256Prefix(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val out = StringBuilder(12)
        for (i in 0 until 6) {
            val b = digest[i].toInt() and 0xFF
            out.append(hex[b ushr 4]).append(hex[b and 0x0F])
        }
        return out.toString()
    }
}
