package com.AARCNoa.zhiyou.utils

import android.app.ActivityManager
import android.os.Process
import com.AARCNoa.zhiyou.utils.android.getSystemService

object TargetProcesses {

    const val PROC_MAIN = 1
    const val PROC_PUSH = 1 shl 1
    const val PROC_APPBRAND = 1 shl 2
    const val PROC_TOOLS = 1 shl 3
    const val PROC_SANDBOX = 1 shl 4
    const val PROC_HOTPOT = 1 shl 5
    const val PROC_EXDEVICE = 1 shl 6
    const val PROC_SUPPORT = 1 shl 7
    const val PROC_CUPLOADER = 1 shl 8
    const val PROC_PATCH = 1 shl 9
    const val PROC_FALLBACK = 1 shl 10
    const val PROC_DEXOPT = 1 shl 11
    const val PROC_RECOVERY = 1 shl 12
    const val PROC_NOSPACE = 1 shl 13
    const val PROC_JECTL = 1 shl 14
    const val PROC_OPENGL_DETECTOR = 1 shl 15
    const val PROC_RUBBISHBIN = 1 shl 16
    const val PROC_ISOLATED = 1 shl 17
    const val PROC_RES_CAN_WORKER = 1 shl 18
    const val PROC_EXTMIG = 1 shl 19
    const val PROC_BACKTRACE = 1 shl 20
    const val PROC_TMASSISTANT = 1 shl 21
    const val PROC_SWITCH = 1 shl 22
    const val PROC_HLD = 1 shl 23
    const val PROC_PLAYCORE = 1 shl 24
    const val PROC_HLDFL = 1 shl 25
    const val PROC_MAGIC_EMOJI = 1 shl 26
    const val PROC_OTHERS = 1 shl 30

    val isInMain get() = currentType == PROC_MAIN

    /**
     * 本进程名。
     *
     * PUBLICATION 而不是默认的 SYNCHRONIZED：`isInMain` 在委托访问、功能开关、hook 入口
     * 都会被读到，SYNCHRONIZED 等于每次判断都进一次 monitor。初始化体只是读一次
     * /proc/self/cmdline，重复执行结果相同，可以安全地并发初始化。
     */
    val currentName by lazy(LazyThreadSafetyMode.PUBLICATION) {
        // /proc/self/cmdline 读的是本进程自己的命令行，任何系统版本都可读，
        // 也不会像 runningAppProcesses 那样在受限机型上返回 null。
        // 这一条很关键：取不到名字时旧实现回落 "unknown"，而 "unknown" 不含冒号，
        // 会被判成 PROC_MAIN —— 非主进程因此加载全部 283 个功能（push 内存翻三倍）。
        runCatching {
            java.io.File("/proc/self/cmdline").readBytes()
                .toString(Charsets.UTF_8)
                .trim('\u0000', '\n', '\r', ' ')
                .takeIf { it.isNotEmpty() }
        }.getOrNull()?.let { return@lazy it }

        var retry = 0
        do {
            runCatching {
                val ctx = HostInfo.application
                val am = ctx.getSystemService<ActivityManager>()
                val myPid = Process.myPid()

                val name = am.runningAppProcesses?.find { it?.pid == myPid }?.processName
                if (name != null) return@lazy name
            }.onFailure { WeLogger.e("TargetProcesses", "failed to get current process name", it) }
            retry++
        } while (retry < 3)
        // 回落值必须**带冒号**：`currentType` 按 `:` 判断，只有一个字段就当成主进程。
        // 旧回落值 "unknown" 没有冒号，于是「读不到进程名」→ PROC_MAIN → 被误判成主进程的
        // push / appbrand 进程会加载全部功能（push 内存翻三倍）。这里给一个明确不可能被
        // 认成主进程的哨兵：尾段 "unknown" 不命中任何表项 → PROC_OTHERS（只加载白名单）。
        WeLogger.w("TargetProcesses", "无法确定进程名，按其它进程处理（只加载白名单功能）")
        "unknown:unknown"
    }

    /**
     * 进程名尾段 → 进程位（精确匹配）。
     *
     * 表驱动而不是 `when` 链：新增一种微信进程只在这里加一行，不必再同步改一个分支；
     * 读代码时也不必顺着 27 个分支从头找到尾。
     */
    private val EXACT_TAILS: Map<String, Int> = mapOf(
        "push" to PROC_PUSH,
        "sandbox" to PROC_SANDBOX,
        "exdevice" to PROC_EXDEVICE,
        "support" to PROC_SUPPORT,
        "cuploader" to PROC_CUPLOADER,
        "patch" to PROC_PATCH,
        "fallback" to PROC_FALLBACK,
        "dexopt" to PROC_DEXOPT,
        "recovery" to PROC_RECOVERY,
        "nospace" to PROC_NOSPACE,
        "jectl" to PROC_JECTL,
        "opengl_detector" to PROC_OPENGL_DETECTOR,
        "rubbishbin" to PROC_RUBBISHBIN,
        "res_can_worker" to PROC_RES_CAN_WORKER,
        "extmig" to PROC_EXTMIG,
        "TMAssistantDownloadSDKService" to PROC_TMASSISTANT,
        "switch" to PROC_SWITCH,
        "hld" to PROC_HLD,
        "playcore_missing_splits_activity" to PROC_PLAYCORE,
        "hldfl" to PROC_HLDFL,
        "magic_emoji" to PROC_MAGIC_EMOJI,
    )

    /** 带序号后缀的进程（`appbrand0`、`tools2`…）；按顺序取第一个命中的前缀。 */
    private val PREFIX_TAILS: List<Pair<String, Int>> = listOf(
        "appbrand" to PROC_APPBRAND,
        "tools" to PROC_TOOLS,
        "hotpot" to PROC_HOTPOT,
        "isolated_process" to PROC_ISOLATED,
        "backtrace" to PROC_BACKTRACE,
    )

    /** 进程类型位；同样用 PUBLICATION：纯计算，重复初始化无副作用。 */
    val currentType by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val parts = currentName.split(":")
        if (parts.size == 1) {
            PROC_MAIN
        } else {
            val tail = parts.last()
            EXACT_TAILS[tail]
                ?: PREFIX_TAILS.firstOrNull { tail.startsWith(it.first) }?.second
                ?: PROC_OTHERS
        }
    }
}
