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
     *
     * 这五个标签在 `com/tencent/mm/plugin/normsg/e.smali` 里全部用
     * `StringBuilder.append(I)` 写入，正常 wire 格式是 `<level>0</level>`，
     * 不是 `<level>false</level>`。int 字段出现字符串会被服务端当成异常，
     * 因此期望值必须是十进制整数，不能写 true/false。
     *
     * `k53`（RecentTasks.instanceId）未取得正常环境原值，暂不改写；
     * 直接写 0 可能比真实值更异常。新增标签只改这张表，不改安装器。
     */
    val TAGS: Map<String, String> = linkedMapOf(
        "level" to "0",
        "lctmoc" to "0",
        "k26" to "0",
        "k41" to "0",
        "k52" to "0",
    )

    /**
     * 预编译的「标签模式 → 替换文本」。
     *
     * 两处修正：
     * - 原实现每次 sanitize 为 5 个标签各 new 一个 Regex（编译 pattern 是毫秒级开销），这里编译一次；
     * - `.*?` 默认不跨行：标签值被换行包裹（格式化过的 XML、带尾部 `\n` 的值）时旧写法**静默不替换**，
     *   真值原样漏给检测。加 DOT_MATCHES_ALL 后跨行也能替换。
     */
    private val TAG_REPLACEMENTS: List<Pair<Regex, String>> = TAGS.map { (tag, value) ->
        Regex("<$tag>.*?</$tag>", RegexOption.DOT_MATCHES_ALL) to "<$tag>$value</$tag>"
    }

    /** 五个标签的「标签名/值」；用于检查输出是否仍然是合法的整数结构。 */
    private val TAG_VALUE_RE = Regex(
        "<(${TAGS.keys.joinToString("|")})>([^<]*)</\\1>",
    )

    /** 按标签名替换，不依赖标签顺序和空白。 */
    fun sanitize(xml: String): String {
        var out = xml
        for ((pattern, replacement) in TAG_REPLACEMENTS) {
            out = pattern.replace(out, replacement)
        }
        return out
    }

    /**
     * 输出是否与正常环境同构：五个标签都存在、值都是十进制整数、且等于策略值。
     *
     * 这是对 `e.smali` 的 `append(I)` 的直接校验：只要某个值被写成 `false`，
     * `toIntOrNull()` 就是 null，这里会返回 false。
     */
    fun isNormal(xml: String): Boolean {
        val found = TAG_VALUE_RE.findAll(xml)
            .associate { it.groupValues[1] to it.groupValues[2] }
        if (found.keys != TAGS.keys) return false
        return found.all { (tag, value) ->
            value.toIntOrNull() != null && value == TAGS[tag]
        }
    }

    /**
     * 纯函数自检：用一份全 1 的样本走 sanitize，结果必须全部变成策略值且仍是整数。
     * 任何把 `"0"` 改成 `"false"` 的改动都会让这里返回 false。
     */
    fun selfTest(): Boolean {
        val sample = buildString {
            append("<softtype>")
            TAGS.keys.forEach { tag ->
                append('<').append(tag).append(">1</").append(tag).append('>')
            }
            append("</softtype>")
        }
        return isNormal(sanitize(sample))
    }

    /** 兼容旧调用：所有策略标签都已是期望值即视为已净化。 */
    fun isSanitized(xml: String): Boolean = isNormal(xml)
}

/**
 * `com.tencent.mm.normsg.WCProbe$Info` 静态方法 → 期望返回值。
 *
 * 这些方法是所有 Java 侧消费链的唯一入口（I3 softtype、Rb/x6、NormsgDataService、
 * qi4/k 重复应用检查），改这里等于一次性覆盖全部消费者。
 */
object InfoPolicy {

    /**
     * 方法名 → 期望返回值。
     *
     * `o`（maps/路径扫描）刻意不在这里：正常环境返回的是非空 maps 文本，
     * 直接写空串比真实值更异常。让它走 native，由 native 的 open/maps 清洗负责。
     */
    val RETURNS: Map<String, Any> = linkedMapOf(
        "q" to false, // Root
        "a" to false, // 多开（/proc/*/cmdline）
        "p" to false, // Magisk
    )
}

/**
 * `WCProbe$Info` 的字节出口策略。
 *
 * 目前全部放行：
 * - `f(III[B)` 虽然被 `Ec()` 的 0x1F 分支使用，但 smali 里 `WCProbe$Info.f`
 *   只是 `return c$p.aa(...)`，没有“正常返回空”的分支；直接返回 `byte[0]`
 *   可能比真实值更异常，先保留原值，等动态观测确认 0x1F 的实际长度。
 * - `e(I)` 固定走 subtype=0 的普通编码。
 * - `l(I)` / `m(I)` 是 APK 摘要/比对，返回空会被当成“读取失败/篡改”。
 * - `g/h/i/j/k/c/d/dispatchEncryptJNIFuncCall/n` 涉及 Intent、录音、设备信息、
 *   列表、WSSI、摄像头状态、CSSI 和加密分发，统一空字节会破坏业务结构/字段。
 *
 * `b()`（native `ao`，22 次 sigaction）语义未确认，也不列入。
 */
object ByteChannelPolicy {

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

    /** 暂不安装任何 Java 字节 hook；待 0x1F 原值动态确认后再决定。 */
    val HOOKS: List<Spec> = emptyList()

    /** 明确放行的字节出口：保留真实返回值/结构，避免业务与字段异常。 */
    val PASSTHROUGH: List<String> = listOf(
        "e", "f", "g", "h", "i", "j", "k", "c", "d",
        "dispatchEncryptJNIFuncCall", "n", "l", "m",
    )
}
