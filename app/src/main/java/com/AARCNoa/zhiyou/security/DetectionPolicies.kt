package com.AARCNoa.zhiyou.security

/**
 * 防检测策略表。
 *
 * 这里只放"期望值"和纯函数，不依赖微信类、不装 hook —— 安装器负责把策略挂到锚点上，
 * 这样策略可以单独单测，微信改版时也只需要改这张表。
 */
object SofttypePolicy {

    /**
     * `<softtype>` 里的标签 → 期望值。
     *
     * 依据（8.0.80 / 3220 静态分析）：
     * - level  = WCProbe$Info.q()（Root）
     * - lctmoc = Settings.Secure "mock_location"
     * - k26    = Debug.isDebuggerConnected()
     * - k41    = lv3/i0（QEMU/模拟器痕迹）
     * - k52    = WCProbe$Info.a()（多开）
     * - k53    = lv3/j0（RecentTasks.instanceId）
     *
     * 新增标签只改这张表，不改安装器。
     */
    val TAGS: Map<String, String> = linkedMapOf(
        "level" to "false",
        "lctmoc" to "0",
        "k26" to "false",
        "k41" to "0",
        "k52" to "0",
        "k53" to "0",
    )

    /** 按标签名替换，不依赖标签顺序和空白。 */
    fun sanitize(xml: String): String {
        var out = xml
        for ((tag, value) in TAGS) {
            out = out.replace(Regex("<$tag>.*?</$tag>"), "<$tag>$value</$tag>")
        }
        return out
    }

    /** 自检用：所有策略标签都已是期望值。 */
    fun isSanitized(xml: String): Boolean = TAGS.all { (tag, value) ->
        xml.contains("<$tag>$value</$tag>")
    }
}

/**
 * `com.tencent.mm.normsg.WCProbe$Info` 静态方法 → 期望返回值。
 *
 * 这些方法是所有 Java 侧消费链的唯一入口（I3 softtype、Rb/x6、NormsgDataService、
 * qi4/k 重复应用检查），改这里等于一次性覆盖全部消费者。
 */
object InfoPolicy {

    /** 方法名 → 期望返回值。 */
    val RETURNS: Map<String, Any> = linkedMapOf(
        "q" to false, // Root
        "a" to false, // 多开（/proc/*/cmdline）
        "p" to false, // Magisk
        "o" to "",    // 模块列表（逗号分隔，空串让消费方跳过）
    )
}

/**
 * `WCProbe$Info` 的字节出口策略。
 *
 * 不是所有出口都无差别返回空：反编译 `WCProbe$Info` / `plugin.normsg.e` 后确认：
 * - `e(I)` 固定调用 `aa(mode, 0, 0, null)`，是 subtype=0 的普通路径；
 * - `f(III[B)` 被 `Ec()` 使用：`f(0, 账号就绪 ? 0 : 0x1F, flag, payload)`；
 *   只有账号未就绪/特殊场景才走 `0x1F`。
 * - `l(I)` / `m(I)` 是 APK 摘要/比对，返回空反而可能被上层当成“读取失败/篡改”，
 *   保持真实返回值更一致。
 *
 * 所以只对 `f` 的 `0x1F` 分支返回空；`e`、`l`、`m` 不挂载，原样放行。
 *
 * `b()`（native `ao`，22 次 sigaction）语义未确认，也不列入。
 */
object ByteChannelPolicy {

    /** 检测/特殊场景使用的 subtype；`Ec()` 在账号未就绪时使用该值。 */
    const val DETECTION_SUBTYPE = 0x1F

    /**
     * @param params 参数类型提示；`null` = 通配（用于混淆过的内部类）。
     * @param blockArgIndex 非空时：仅当该位置参数等于 [blockArgValue] 才返回空。
     * @param blockArgValue 触发拦截的参数值。
     */
    data class Spec(
        val name: String,
        val paramCount: Int,
        val params: List<Class<*>?> = emptyList(),
        val blockArgIndex: Int? = null,
        val blockArgValue: Int? = null,
    )

    private val INT = Int::class.javaPrimitiveType!!
    private val LONG = Long::class.javaPrimitiveType!!

    val HOOKS: List<Spec> = listOf(
        // 只拦 subtype=0x1F 的编码路径；subtype=0 的普通业务编码放行。
        Spec(
            "f", 4, listOf(INT, INT, INT, ByteArray::class.java),
            blockArgIndex = 1, blockArgValue = DETECTION_SUBTYPE,
        ),
        Spec("g", 1, listOf(android.content.Intent::class.java)),
        Spec("h", 1, listOf(ByteArray::class.java)),
        Spec("i", 5, listOf(INT, String::class.java, LONG, INT, String::class.java)),
        Spec("j", 3, listOf(INT, java.util.List::class.java, INT)),
        Spec("k", 6, listOf(String::class.java, String::class.java, String::class.java, String::class.java, String::class.java, INT)),
        Spec("c", 6, listOf(LONG, null, null, LONG, null, null)),
        Spec("d", 4, listOf(String::class.java, LONG, String::class.java, INT)),
        Spec("dispatchEncryptJNIFuncCall", 1, listOf(ByteArray::class.java)),
        Spec("n", 0),
    )

    /** 明确放行的出口：仅用于文档/自检说明，不安装 hook。 */
    val PASSTHROUGH: List<String> = listOf("e", "l", "m")
}
