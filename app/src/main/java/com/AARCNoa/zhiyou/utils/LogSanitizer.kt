package com.AARCNoa.zhiyou.utils

import com.AARCNoa.zhiyou.features.core.FeatureRuntime
import com.AARCNoa.zhiyou.features.core.FeaturesProvider
import java.util.concurrent.atomic.AtomicReference

/**
 * 落盘日志 / 崩溃报告的脱敏器（Phase 1，内容仍明文，只换 token）。
 *
 * 规则见 `notes/design/module-data-layout.md` §3.3：
 * - 只作用于**写盘前**（[WeLogger] 的写线程、[com.AARCNoa.zhiyou.utils.crash.CrashLogsManager]），
 *   logcat 保持原文；
 * - 纯转换：输入任意文本，返回脱敏后的文本，不写盘、不修改入参；
 * - 最长优先 + 单遍替换：同一个位置只命中一个规则，替换结果不会被再次扫描，所以
 *   `EdXposed` 不会被 `Xposed` 先吃掉、`统一防检测` 不会被 `防检测` 先吃掉、描述符里的
 *   `WCProbe$Info` 不会被类名规则拆开；
 * - 线程安全、懒加载：主进程 / 模块 App 进程首次写日志时构建一次匹配表；微信子进程
 *   （push / appbrand / hotpot…）**不读** [FeaturesProvider.ALL_META]（那个列表会加载全部
 *   功能元数据），只用内置的 NonMainFeatures 白名单，和 `NonMainFeatures` 保持一致；
 * - 任何异常都退回原文，绝不因为脱敏把日志写失败。
 *
 * 代号约定：
 * - 模块包 / 品牌 / native 库：`<pkg>` / `<m>` / `<lib>`
 * - 框架 / root / 注入工具：`<fw>` / `<root>`
 * - 功能名 / 功能显示名 / 功能类名：`F<8hex>`（FNV-1a 哈希；同一功能在任意进程编号一致）
 * - 锚点 key / 方法描述符 / 目标类（`WCProbe$Info`）：`H<8hex>`
 * - 敏感词：防检测、反检测 → `AD`；锚点 → `anchor`；注入 → `inj`
 */
object LogSanitizer {

    // ── 公开 API ─────────────────────────────────────────────────────────────

    /**
     * 脱敏任意文本。tag / message / stack trace / 整份崩溃报告都走这里。
     * 失败时原样返回（脱敏是尽力而为，不能影响日志落盘）。
     */
    fun sanitize(text: String): String {
        if (text.isEmpty()) return text
        return try {
            sanitizeInternal(text)
        } catch (_: Throwable) {
            text
        }
    }

    /** 脱敏日志 tag；`null` 保持 `null`（[WeLogger] 的格式里会打印成 `null`）。 */
    fun sanitizeTag(tag: String?): String? = if (tag.isNullOrEmpty()) tag else sanitize(tag)

    /** 脱敏日志正文。 */
    fun sanitizeMessage(message: String): String = sanitize(message)

    /** 脱敏异常堆栈。 */
    fun sanitizeStack(stack: String): String = sanitize(stack)

    // ── 规则 ─────────────────────────────────────────────────────────────────

    /**
     * @property pattern 命中串（最长优先）
     * @property replacement 替换串（不会再被扫描）
     * @property wordBoundary 仅对英文小写 token 生效：前后不能紧邻 ASCII 字母/数字，
     *   避免把 `exposed` 当成 `xposed` 替换。
     * @property featureClass 功能类简名：若后面紧跟 `:属性名`，按锚点 key（`H<hash>`）处理。
     */
    private class Rule(
        val pattern: String,
        val replacement: String,
        val wordBoundary: Boolean = false,
        val featureClass: Boolean = false,
    )

    /**
     * 与功能表无关的固定规则：模块身份、框架/root、敏感词、normsg 目标类。
     *
     * 这些规则在任何进程、任何初始化阶段都可用（[staticIndex] 在 object 初始化时建好），
     * 不依赖 [FeaturesProvider] 或任何可能反向写日志的类。
     */
    private val STATIC_RULES: List<Rule> = buildList {
        fun add(pattern: String, replacement: String, wordBoundary: Boolean = false) {
            this += Rule(pattern, replacement, wordBoundary)
        }

        // ── 模块包 / 品牌 / native 库 ────────────────────────────────────────
        // 顺序无关：索引里按长度降序排，长串先命中。
        add("com.AARCNoa.zhiyou", "<pkg>")
        add("com/AARCNoa/zhiyou", "<pkg>")
        add("com_AARCNoa_zhiyou", "<pkg>")
        add("com.AARCNoa", "<pkg>")
        add("libzhiyou_native", "<lib>")
        add("zhiyou_native", "<lib>")
        add("libzhiyou", "<lib>")
        add("AARCNoa", "<m>")
        add("aarcnoa", "<m>")
        add("zhiyou", "<m>")
        add("知友AI", "<m>")
        add("知友", "<m>")
        add("WeKit", "<m>")
        add("WEKIT", "<m>")
        add("wekit-native", "<m>")
        add("wekit_native", "<m>")
        add("wekit", "<m>")
        add("Hchat", "<m>")
        add("hchat", "<m>")
        // 旧品牌/旧前缀（BuildConfig.TAG = WCX、旧 `wcx_*` 偏好键、旧日志名 `wcx-*.log`）。
        add("WCX", "<m>")
        add("Wcx", "<m>")
        add("wcx", "<m>")
        add("/data/adb", "<root>")
        add("data/adb", "<root>")
        add("libshadowhook", "<lib>")
        add("ShadowHook", "<lib>")
        add("shadowhook", "<lib>")

        // ── 框架 / root / 注入工具 ──────────────────────────────────────────
        add("LSPosed", "<fw>")
        add("LSPatch", "<fw>")
        add("EdXposed", "<fw>")
        add("Xposed", "<fw>")
        add("太极", "<fw>")
        add("VirtualXposed", "<fw>")
        add("Dreamland", "<fw>")
        add("lsposed", "<fw>")
        add("lspatch", "<fw>")
        add("edxposed", "<fw>")
        // 小写 xposed 要防 `exposed` 误伤：只匹配独立 token / 包名段。
        add("xposed", "<fw>", wordBoundary = true)
        add("libxposed", "<fw>")
        add("taichi", "<fw>")
        add("dreamland", "<fw>")
        add("lspd", "<fw>")
        add("edxp", "<fw>")
        add("org.lsposed", "<fw>")
        add("org.lspatch", "<fw>")
        add("org.meowcat.edxposed", "<fw>")
        add("de.robv.android.xposed", "<fw>")
        add("com.taichi", "<fw>")
        add("io.va.exposed", "<fw>")
        add("top.canyie.dreamland", "<fw>")
        add("me.weishu.exp", "<fw>")
        add("me.weishu", "<fw>")
        add("generated_proxy_classes", "<fw>")

        add("ReZygisk", "<root>")
        add("Zygisk", "<root>")
        add("Riru", "<root>")
        add("Magisk", "<root>")
        add("APatch", "<root>")
        add("KernelSU", "<root>")
        add("SukiSU", "<root>")
        add("Frida", "<root>")
        add("Dobby", "<root>")
        add("zygisk", "<root>")
        add("riru", "<root>")
        add("magisk", "<root>")
        add("apatch", "<root>")
        add("kernelsu", "<root>")
        add("sukisu", "<root>")
        add("frida", "<root>")
        add("dobby", "<root>")
        add("com.topjohnwu.magisk", "<root>")
        add("io.github.huskydg.magisk", "<root>")
        add("io.github.vvb2060.magisk", "<root>")
        add("me.weishu.kernelsu", "<root>")
        add("me.bmax.apatch", "<root>")
        add("com.sukisu.ultra", "<root>")
        add("org.sukisu.manager", "<root>")
        add("com.rifsxd.ksunext", "<root>")

        // ── 敏感词（中文 + 日志里同样出现过的英文写法）──────────────────────
        add("防检测", "AD")
        add("反检测", "AD")
        add("anti-detection", "AD")
        add("anti-detect", "AD")
        add("anti_detection", "AD")
        add("AntiDetection", "AD")
        add("antiDetection", "AD")
        add("锚点", "anchor")
        add("注入", "inj")
        // 英文日志里同样会写 inject/injected/injecting（WeSettingsInjector / ErudaConsole / StickersManagerEnhancements …）。
        add("injecting", "inj")
        add("injected", "inj")
        add("injection", "inj")
        add("inject", "inj")
        add("Inject", "inj")

        // ── normsg 目标类：日志里会以 `WCProbe$Info` / `Info.xxx (com.tencent.mm...WCProbe$Info)`
        //    的形式出现；descriptor（`L...;->...`）由 descriptor 规则统一处理，这里补非 descriptor 写法。
        val wcProbe = "H" + fnv8("Lcom/tencent/mm/normsg/WCProbe\$Info;")
        add("com.tencent.mm.normsg.WCProbe\$Info", wcProbe)
        add("WCProbe\$Info", wcProbe)
        add("WCProbe", wcProbe)
    }

    /**
     * NonMainFeatures 白名单的镜像（name / categories / 类简名）。
     *
     * 主进程从 [FeaturesProvider.ALL_META] 读全量（这 9 个也在里面）；这里只用于
     * ① 微信子进程（不读 ALL_META）② ALL_META 初始化失败时的兜底。
     * 名称 / 分类必须与 `features/core/NonMainFeatures.kt` 保持一致（那里是功能侧的源）。
     */
    private class NonMainFeature(
        val name: String,
        val categories: List<String>,
        val className: String,
    )

    private val NON_MAIN_FEATURES: List<NonMainFeature> = listOf(
        NonMainFeature("Eruda 调试面板", listOf("小程序"), "com.AARCNoa.zhiyou.features.items.miniapps.ErudaConsole"),
        NonMainFeature("屏蔽@全体成员提醒", listOf("聊天"), "com.AARCNoa.zhiyou.features.items.chat.BlockAllMentionNotifications"),
        NonMainFeature("指纹支付", listOf("红包与支付"), "com.AARCNoa.zhiyou.features.items.payment.FingerprintPay"),
        NonMainFeature("绕过防沉迷", listOf("小程序"), "com.AARCNoa.zhiyou.features.items.miniapps.BypassUnderageGamingLimit"),
        NonMainFeature("统一防检测", listOf("系统与隐私"), "com.AARCNoa.zhiyou.features.items.system.AntiDetectionGuard"),
        NonMainFeature("跳过启动页面", listOf("小程序"), "com.AARCNoa.zhiyou.features.items.miniapps.SkipSplash"),
        NonMainFeature("跳过激励广告", listOf("小程序"), "com.AARCNoa.zhiyou.features.items.miniapps.SkipRewardedAds"),
        NonMainFeature("风险扫描 Root 伪装", listOf("系统与隐私"), "com.AARCNoa.zhiyou.features.items.system.RiskScannerRootSpoof"),
        NonMainFeature("隐藏联系人通知抑制", listOf("API"), "com.AARCNoa.zhiyou.features.items.contacts.hidecontacts.HideContactsNotifications"),
    )

    /**
     * 本进程是不是微信的**子进程**（`com.tencent.mm:push` 这类带 `:` 的进程名）。
     *
     * 微信主进程与模块自己的 App 进程名没有 `:` → 走全量功能表；子进程只启动白名单功能，
     * 不读 `FeaturesProvider.ALL_META`（避免 push 进程额外加载全部功能元数据）。
     * 直接读 `/proc/self/cmdline`，不依赖 [TargetProcesses]（它初始化失败时会反写日志，
     * 而本方法可能在日志写线程里被调用）。
     */
    private val inHostSubprocess: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        runCatching {
            val raw = java.io.File("/proc/self/cmdline").readBytes()
            val end = raw.indexOfFirst { it == 0.toByte() }.let { if (it < 0) raw.size else it }
            String(raw, 0, end, Charsets.UTF_8).contains(':')
        }.getOrDefault(false)
    }

    /**
     * 匹配表。按首字符分组，组内按 pattern 长度降序；这样每个位置只需尝试同首字符的少数规则，
     * 天然满足「最长优先」。功能表变化时重建一次即可。
     */
    private class Index(val groups: Map<Char, Array<Rule>>)

    private val staticIndex: Index = buildIndex(STATIC_RULES)

    private val fullIndex = AtomicReference<Index>(null)

    /** 防重入：构建功能表时若又触发日志脱敏（极端情况），退回 staticIndex，避免 lazy 自锁。 */
    private val buildingIndex = ThreadLocal<Boolean>()

    private fun index(): Index {
        fullIndex.get()?.let { return it }
        if (buildingIndex.get() == true) return staticIndex
        buildingIndex.set(true)
        return try {
            val built = runCatching {
                val extra = buildFeatureRules()
                if (extra.isEmpty()) staticIndex else buildIndex(STATIC_RULES + extra)
            }.getOrDefault(staticIndex)
            fullIndex.compareAndSet(null, built)
            fullIndex.get() ?: built
        } finally {
            buildingIndex.remove()
        }
    }

    private fun buildFeatureRules(): List<Rule> {
        val rules = ArrayList<Rule>(FEATURE_RULE_HINT)
        val seen = HashSet<String>(FEATURE_RULE_HINT * 2)

        fun addFeature(name: String, categories: List<String>?, className: String?) {
            val featureName = name.trim()
            if (featureName.isEmpty()) return
            val id = "F" + fnv8(featureName)

            fun add(pattern: String, featureClass: Boolean = false) {
                if (pattern.isEmpty() || !seen.add(pattern)) return
                rules += Rule(pattern, id, featureClass = featureClass)
            }

            // ① 功能名（偏好键 / 日志里的 `feature.name`）
            add(featureName)
            // ② BaseFeature.displayName = "分类1,分类2/功能名"（FeaturesLoader / ModuleDiagnostics 直接打这个）
            if (!categories.isNullOrEmpty()) add(categories.joinToString(",") + "/" + featureName)
            // ③ 功能类简名（tag、异常堆栈、`NativeAntiDetection enable failed` 这类消息）
            if (!className.isNullOrEmpty()) {
                val simple = className.substringAfterLast('.')
                if (simple.isNotEmpty()) add(simple, featureClass = true)
            }
        }

        if (inHostSubprocess) {
            NON_MAIN_FEATURES.forEach { addFeature(it.name, it.categories, it.className) }
            // 子进程若将来把白名单功能登记进 FeatureRuntime，也一并覆盖（不触碰 ALL_META）。
            runCatching { FeatureRuntime.instantiated() }.getOrNull()?.forEach {
                addFeature(it.name, it.categories, it.javaClass.name)
            }
            return rules
        }

        // 主进程 / 模块 App 进程：只读构建期元数据，不会创建功能对象。
        val metas = runCatching { FeaturesProvider.ALL_META }.getOrNull()
        if (!metas.isNullOrEmpty()) {
            metas.forEach { addFeature(it.name, it.categories, it.className) }
        } else {
            // 极端兜底（构建期元数据初始化失败）：至少覆盖非主进程白名单 + 已实例化功能。
            NON_MAIN_FEATURES.forEach { addFeature(it.name, it.categories, it.className) }
            runCatching { FeatureRuntime.instantiated() }.getOrNull()?.forEach {
                addFeature(it.name, it.categories, it.javaClass.name)
            }
        }
        return rules
    }

    private const val FEATURE_RULE_HINT = 1024

    private fun buildIndex(rules: List<Rule>): Index {
        val unique = LinkedHashMap<String, Rule>(rules.size * 2)
        for (rule in rules) {
            if (rule.pattern.isNotEmpty() && !unique.containsKey(rule.pattern)) unique[rule.pattern] = rule
        }
        val byFirst = HashMap<Char, MutableList<Rule>>()
        for (rule in unique.values) {
            byFirst.getOrPut(rule.pattern[0]) { ArrayList() } += rule
        }
        val groups = HashMap<Char, Array<Rule>>(byFirst.size * 2)
        for ((first, list) in byFirst) {
            groups[first] = list.sortedByDescending { it.pattern.length }.toTypedArray()
        }
        return Index(groups)
    }

    // ── 匹配 / 替换 ──────────────────────────────────────────────────────────

    private fun sanitizeInternal(text: String): String {
        val idx = index()
        val length = text.length
        var i = 0
        var out: StringBuilder? = null

        while (i < length) {
            var bestLen = 0
            var bestReplacement: String? = null

            val group = idx.groups[text[i]]
            if (group != null) {
                for (rule in group) {
                    val pattern = rule.pattern
                    val patternLen = pattern.length
                    if (i + patternLen > length) continue
                    if (rule.wordBoundary && !asciiBoundaryOk(text, i, patternLen)) continue
                    if (!text.regionMatches(i, pattern, 0, patternLen)) continue

                    // 功能类简名 + `:属性名` = DexKit 锚点 key（如 AntiDetectionGuard:methodInfoQ）。
                    val colon = i + patternLen
                    if (rule.featureClass && colon + 1 < length && text[colon] == ':' && isIdentStart(text[colon + 1])) {
                        var end = colon + 2
                        while (end < length && isIdentPart(text[end])) end++
                        bestLen = end - i
                        bestReplacement = "H" + fnv8(text, i, end)
                    } else {
                        bestLen = patternLen
                        bestReplacement = rule.replacement
                    }
                    break
                }
            }

            // `Lcom/foo/Bar;->method(...)` / `Lcom/foo/Bar;->field:I` / 单独的 `Lcom/foo/Bar;`
            if (text[i] == 'L') {
                val descLen = descriptorLength(text, i)
                if (descLen > bestLen) {
                    bestLen = descLen
                    bestReplacement = "H" + fnv8(text, i, i + descLen)
                }
            }

            if (bestLen > 0 && bestReplacement != null) {
                if (out == null) out = StringBuilder(length + 16).append(text, 0, i)
                out.append(bestReplacement)
                i += bestLen
            } else {
                if (out != null) out.append(text[i])
                i++
            }
        }
        return out?.toString() ?: text
    }

    /**
     * 从 [start] 开始尝试匹配 JVM 描述符，返回匹配长度；不匹配返回 0。
     *
     * 只接受 `Lpkg/Class;`（至少一段 `/`，避免把普通英文单词当描述符）以及
     * `Lpkg/Class;->成员(...)返回` / `Lpkg/Class;->字段:类型`。
     * 手写状态机而不是 Regex：写线程上零正则、零中间对象。
     */
    private fun descriptorLength(text: String, start: Int): Int {
        val length = text.length
        if (start >= length || text[start] != 'L') return 0

        var j = start + 1
        var hasSlash = false
        while (j < length) {
            val c = text[j]
            if (c == ';') break
            if (c == '/') {
                hasSlash = true
                j++
                continue
            }
            if (!isTypeNameChar(c)) return 0
            j++
        }
        if (j >= length || text[j] != ';' || !hasSlash) return 0
        val classEnd = j + 1

        // 只有类描述符（如 `[Lcom/tencent/mm/foo;` 里的那一段）
        if (classEnd + 1 >= length || text[classEnd] != '-' || text[classEnd + 1] != '>') {
            return classEnd - start
        }

        var k = classEnd + 2
        val memberStart = k
        while (k < length && isMemberNameChar(text[k])) k++
        if (k == memberStart || k >= length) return classEnd - start

        return when (text[k]) {
            '(' -> {
                var p = k + 1
                while (p < length && text[p] != ')') {
                    if (!isDescriptorParamChar(text[p])) return classEnd - start
                    p++
                }
                if (p >= length) return classEnd - start
                val end = typeEnd(text, p + 1)
                if (end <= p + 1) classEnd - start else end - start
            }

            ':' -> {
                val end = typeEnd(text, k + 1)
                if (end <= k + 1) classEnd - start else end - start
            }

            else -> classEnd - start
        }
    }

    /** 解析一个字段/参数/返回类型，返回结束下标；失败返回 -1。 */
    private fun typeEnd(text: String, start: Int): Int {
        val length = text.length
        var i = start
        while (i < length && text[i] == '[') i++
        if (i >= length) return -1
        when (text[i]) {
            'Z', 'B', 'C', 'S', 'I', 'J', 'F', 'D', 'V' -> return i + 1
            'L' -> {
                i++
                var hasSlash = false
                while (i < length) {
                    val c = text[i]
                    if (c == ';') return if (hasSlash) i + 1 else -1
                    if (c == '/') {
                        hasSlash = true
                        i++
                        continue
                    }
                    if (!isTypeNameChar(c)) return -1
                    i++
                }
                return -1
            }

            else -> return -1
        }
    }

    private fun isTypeNameChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '$'

    private fun isMemberNameChar(c: Char): Boolean =
        isTypeNameChar(c) || c == '<' || c == '>'

    private fun isDescriptorParamChar(c: Char): Boolean =
        isTypeNameChar(c) || c == '/' || c == ';' || c == '['

    private fun isIdentStart(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c == '$'

    private fun isIdentPart(c: Char): Boolean = isIdentStart(c) || c in '0'..'9'

    private fun isAsciiAlnum(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    private fun asciiBoundaryOk(text: String, start: Int, len: Int): Boolean {
        val before = if (start > 0) text[start - 1] else '\u0000'
        val after = if (start + len < text.length) text[start + len] else '\u0000'
        return !isAsciiAlnum(before) && !isAsciiAlnum(after)
    }

    /** 8 位 FNV-1a（32 bit）十六进制；同一 token 在任意进程 / 任意构建都得到同一编号。 */
    private fun fnv8(text: CharSequence, start: Int = 0, end: Int = text.length): String {
        var hash = 0x811C9DC5.toInt()
        var i = start
        while (i < end) {
            hash = hash xor text[i].code
            hash *= 0x01000193
            i++
        }
        return (hash.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')
    }
}
