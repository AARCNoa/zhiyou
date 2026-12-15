package com.AARCNoa.zhiyou.utils

import android.content.Context
import android.content.SharedPreferences
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.div

object RuntimeConfig {

    lateinit var mmPrefs: SharedPreferences

    val loggedInWxId: String
        get() = mmPrefs.getString("login_weixin_username", "") ?: ""

    private class CachedDir(val uin: Int, val path: Path)

    /** 路径只由 default_uin 决定；uin 未变时不再重算 MD5（实测每次约 6µs）。 */
    @Volatile
    private var cachedDir: CachedDir? = null

    val userDataDir: Path
        get() {
            val context = HostInfo.application
            val prefs = context.getSharedPreferences("system_config_prefs", Context.MODE_PRIVATE)
            val defaultUin = prefs.getInt("default_uin", 0)
            cachedDir?.let { if (it.uin == defaultUin) return it.path }

            val targetDir = context.dataDir.toPath() / "MicroMsg" / md5FolderName(defaultUin)
            cachedDir = CachedDir(defaultUin, targetDir)
            return targetDir
        }

    private val hexLower = "0123456789abcdef".toCharArray()

    private fun md5FolderName(uin: Int): String {
        val digestBytes = MessageDigest.getInstance("MD5").digest("mm$uin".toByteArray(Charsets.UTF_8))
        val out = CharArray(32)
        for (i in digestBytes.indices) {
            val b = digestBytes[i].toInt() and 0xFF
            out[i * 2] = hexLower[b ushr 4]
            out[i * 2 + 1] = hexLower[b and 0x0F]
        }
        return String(out)
    }
}
