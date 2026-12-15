package com.AARCNoa.zhiyou.loader.utils

import android.content.Context
import com.tencent.mmkv.MMKV
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.utils.fs.createDirsSafe
import kotlin.io.path.div
import kotlin.io.path.exists

object NativeLoader {

    /**
     * 尽早加载 native 库。
     *
     * 由 `ModuleLoader.init`（Xposed 入口，早于 Application 创建）调用，
     * 让 `native_init` 能在 WeChat 第一次扫描 maps/status/root 之前装好钩子。
     * `System.loadLibrary` 幂等，后续 [init] 再调用不会重复映射。
     */
    fun loadLibraries() {
        System.loadLibrary("dexkit")
        System.loadLibrary("zhiyou_native")
    }

    fun init(hostCtx: Context) {
        loadLibraries()
        val mmkvDir = hostCtx.filesDir.toPath() / "mmkv"
        if (!mmkvDir.exists()) {
            mmkvDir.createDirsSafe()
        }

        // 旧文件名 `wekit_prefs` 是模块存在性痕迹：在任何实例创建前直接改名，
        // 保留全部配置的同时让 files/mmkv 下只留下中性名。
        migrateLegacyMmkvFile(mmkvDir)

        MMKV.initialize(hostCtx, mmkvDir.toString())

        MMKV.mmkvWithID(WePrefs.PREFS_NAME, MMKV.MULTI_PROCESS_MODE)
    }

    private fun migrateLegacyMmkvFile(mmkvDir: java.nio.file.Path) {
        runCatching {
            val legacy = mmkvDir.resolve(WePrefs.LEGACY_PREFS_NAME)
            if (!legacy.exists()) return@runCatching
            val target = mmkvDir.resolve(WePrefs.PREFS_NAME)
            if (target.exists()) {
                // 新文件已存在（上一次已完成迁移），旧文件只剩痕迹，直接删掉。
                java.nio.file.Files.deleteIfExists(legacy)
            } else {
                java.nio.file.Files.move(legacy, target)
            }
            listOf(".crc", ".tmp").forEach { suffix ->
                val old = mmkvDir.resolve(WePrefs.LEGACY_PREFS_NAME + suffix)
                val new = mmkvDir.resolve(WePrefs.PREFS_NAME + suffix)
                if (!old.exists()) return@forEach
                if (!new.exists()) {
                    java.nio.file.Files.move(old, new)
                } else {
                    java.nio.file.Files.deleteIfExists(old)
                }
            }
        }
    }
}
