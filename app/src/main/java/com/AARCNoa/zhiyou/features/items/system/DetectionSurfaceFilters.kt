package com.AARCNoa.zhiyou.features.items.system

/**
 * Java 侧防检测出口的纯函数过滤器。
 *
 * 这里只放「输入字符串 → 是否命中模块/框架特征」的判定，不依赖微信类、不装 hook，
 * 便于在 [AntiDetectionGuard.verify] 里跑纯函数自检。
 *
 * 覆盖两条 8.0.81 新增/确认的上报链：
 * 1. `WCProbe$Info.o(",", false)` 的 maps/PID 扫描文本（`ClientCheckHook` 与
 *    `zh0/v.Cg` → cmd 771 共用）；
 * 2. `ClientCheckConsistency` 的 `o61/u.a`/`b` 任意文件 MD5/大小查询。
 */
internal object ModuleArtifacts {

    /**
     * 模块/框架在 maps、路径里会暴露的字符串（统一小写匹配）。
     *
     * 前 24 项与 `wekit-native/src/native_hook.rs` 的 `KEYWORDS` 对齐：native 清洗
     * 生效时 [InfoOTextFilter] 不会命中任何条目；native 失效时由这里兜底。
     * 后面几项是 Java 侧额外覆盖的 root/框架特征，正常微信路径不会出现。
     */
    val TOKENS: List<String> = listOf(
        "wekit", "dexkit", "xposed", "lsposed", "lspd", "riru", "zygisk", "magisk",
        "edxp", "substrate", "frida", "dobby", "sandhook", "shadowhook", "whale",
        "taichi", "zhiyou", "aarcnoa", "silk_codec", "hchat", "wxastore", "n.flag",
        "mm_prefs", "dex_cache",
        "wekit_prefs", "apatch", "kernelsu", "sukisu", "data/adb", "adb/modules",
    )

    /** 命中任一特征时返回该特征，便于排查；不打印原文。 */
    fun matched(text: String, extraTokens: List<String> = emptyList()): String? {
        val lower = text.lowercase()
        TOKENS.firstOrNull { lower.contains(it) }?.let { return it }
        extraTokens.firstOrNull { it.isNotEmpty() && lower.contains(it.lowercase()) }?.let { return it }
        return null
    }
}

/**
 * `WCProbe$Info.o`（native `c$p.ac`）返回文本的过滤。
 *
 * 8.0.81 实测输出不是逗号列表，而是 `path + "0x" + <指针>` 逐条直接拼接，
 * 条与条之间没有分隔符；`e.ic` 传入的第一个 String 实参不参与拆分
 * （native 只把它当指针格式化，从未取内容）。`zh0/v.Cg` 的 `split(",")`
 * 因此只会得到一个元素、ClientCheckHook 也原样回传整串。
 *
 * 这里按地址标记切出每条 `(path, 0x...)` 对，只丢弃 path 命中模块/框架
 * token 的条目并原样拼回；带逗号的旧格式退回按分隔符切分；格式无法识别时
 * 原样返回，绝不把整串误删成空串。
 */
internal object InfoOTextFilter {

    data class Result(
        val text: String,
        val total: Int,
        val removed: Int,
    )

    private val ADDR = Regex("0x[0-9a-fA-F]+")

    /**
     * @param separator 仅用于兼容可能存在的逗号分隔旧格式；8.0.81 的
     *   `path0xP` 拼接格式不使用它。
     */
    fun filter(
        raw: String,
        extraTokens: List<String> = emptyList(),
        separator: String = ",",
    ): Result {
        if (raw.isEmpty()) return Result(raw, 0, 0)
        val matches = ADDR.findAll(raw).toList()
        if (matches.isNotEmpty()) {
            val kept = StringBuilder(raw.length)
            var removed = 0
            var prev = 0
            for (m in matches) {
                val path = raw.substring(prev, m.range.first)
                if (ModuleArtifacts.matched(path, extraTokens) != null) {
                    removed++
                } else {
                    kept.append(path).append(m.value)
                }
                prev = m.range.last + 1
            }
            val tail = raw.substring(prev)
            if (tail.isNotEmpty()) {
                if (ModuleArtifacts.matched(tail, extraTokens) != null) removed++ else kept.append(tail)
            }
            val total = matches.size + if (tail.isNotEmpty()) 1 else 0
            if (removed == 0) return Result(raw, total, 0)
            return Result(kept.toString(), total, removed)
        }
        val sep = separator.ifEmpty { "," }
        if (sep.isNotEmpty() && raw.contains(sep)) {
            val entries = raw.split(sep)
            val kept = ArrayList<String>(entries.size)
            var removed = 0
            for (entry in entries) {
                if (ModuleArtifacts.matched(entry, extraTokens) != null) {
                    removed++
                } else {
                    kept += entry
                }
            }
            if (removed == 0) return Result(raw, entries.size, 0)
            return Result(kept.joinToString(sep), entries.size, removed)
        }
        // 未知格式：宁可原样返回并让上层记录，也不做整串删除。
        return Result(raw, 0, 0)
    }

    /** 纯函数自检：8.0.81 的 path0xP 拼接与旧逗号格式都要正确。 */
    fun selfTest(): Boolean {
        val sample = listOf(
            "/apex/com.android.art/lib64/libart.so",
            "/data/app/~~a/com.AARCNoa.zhiyou-1/base.apk",
            "/data/adb/modules/zygisk_lsposed/zygisk/arm64-v8a.so",
            "/system/bin/app_process64",
        ).joinToString("") { "${it}0x12345678" }
        val result = filter(sample)
        val p0x = "0x12345678"
        val expected = "/apex/com.android.art/lib64/libart.so${p0x}/system/bin/app_process64${p0x}"
        val legacy = filter(
            "/system/lib64/libc.so,/data/app/~~a/com.AARCNoa.zhiyou-1/base.apk,/system/bin/app_process64"
        )
        val clean = filter("/system/lib64/libc.so0x1/system/bin/app_process640x1")
        return result.total == 4 &&
            result.removed == 2 &&
            result.text == expected &&
            legacy.total == 3 &&
            legacy.removed == 1 &&
            legacy.text == "/system/lib64/libc.so,/system/bin/app_process64" &&
            clean.total == 2 &&
            clean.removed == 0
    }
}

/**
 * `ClientCheckConsistency` 文件预言机的路径判定。
 *
 * `o61/u.a(path, offset, size)` 取 MD5、`o61/u.b(path)` 取大小；二者在 8.0.81 里
 * 唯一调用点就是 `o61/u.B7` 的该分支。`@` 前缀走微信自己 APK 的 zip entry（校验
 * 自身完整性），永远放行；非 `@` 路径若命中 root/模块/框架特征才拦截，返回「文件
 * 不存在」时的自然值（MD5 空串、大小 0），不改变其它文件查询的结果。
 *
 * 判定只覆盖**干净设备上不存在**的路径：`su` 按路径段匹配、root 二进制名、模块/框架
 * 特征。`debuggerd`、`/proc/self/maps` 这类干净设备也存在的文件必须放行——拦了会让
 * 回包与干净环境不一致，反而成为新的异常特征（maps 本身另有 libc/memfd 清洗）。
 */
internal object ClientCheckFileFilter {

    /** 只在路径判定里额外拦截的 root 特征；模块/框架特征复用 [ModuleArtifacts]。 */
    private val ROOT_PATH_TOKENS: List<String> = listOf(
        "daemonsu", "superuser", "supersu",
    )

    fun shouldBlock(rawPath: String): Boolean {
        val path = rawPath.trim()
        if (path.isEmpty() || path.startsWith("@")) return false
        // `su` 必须按路径段匹配：避免误伤 files/issue、/system/super... 这类正常路径。
        if (path.split('/').any { it == "su" }) return true
        val lower = path.lowercase()
        if (ROOT_PATH_TOKENS.any { lower.contains(it) }) return true
        return ModuleArtifacts.matched(path) != null
    }

    fun selfTest(): Boolean {
        val mustBlock = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/data/app/~~x/com.AARCNoa.zhiyou-1/base.apk",
            "/data/data/com.tencent.mm/files/wxastore/logs/log-1.log",
            "/data/data/com.tencent.mm/files/mmkv/mm_prefs",
            "/data/adb/modules/zygisk_lsposed/zygisk/arm64-v8a.so",
            "/data/local/su",
        )
        val mustAllow = listOf(
            "@classes.dex",
            "@lib/arm64-v8a/libwechatnormsg.so",
            "/data/data/com.tencent.mm/files/foo.bin",
            "/system/bin/debuggerd",
            "/proc/self/maps",
        )
        return mustBlock.all(::shouldBlock) && mustAllow.none(::shouldBlock)
    }
}
