package com.AARCNoa.zhiyou.utils

import com.AARCNoa.zhiyou.constants.Preferences
import com.AARCNoa.zhiyou.preferences.WePrefs
import de.robv.android.xposed.XposedBridge
import java.io.File

/**
 * 「激活框架」信息：模块是被哪个 Xposed 框架、以哪套 API 加载的。
 *
 * 以前这套信息分两个来源写缓存：
 * - 环境名（LSPosed / LSPatch）只在**模块 App 进程**里探测后写盘，微信进程里的设置页
 *   经常读到空值，于是显示「未知」；
 * - API 版本只在 libxposed 入口（standard flavor）的 `onModuleLoaded` 里写，
 *   而它执行时 MMKV 还没初始化，写入必然失败。
 *
 * 现在统一成一份缓存 [Preferences.CACHED_FRAMEWORK]，由**真正加载过模块的进程**写入：
 * - 微信进程：`/proc/self/maps` 找框架 native 库 → 类探测 → 调用栈兜底，拿到品牌，
 *   再取 [XposedBridge] 的 API 级别；
 * - 模块 App 进程：libxposed 服务绑定成功后，用框架自报的名字/版本覆盖（更准）。
 *
 * 缓存里不再写品牌明文（`LSPosed · API 102` 会把框架身份留在微信进程的 mm_prefs 里）：
 * 只存 `品牌码|API级别[|版本]`，例如 `1|102`。UI 串由 [display] 现场还原，旧版写下的明文
 * 串读取时就地翻译并回写，显示结果保持不变。
 *
 * 品牌码：1=LSPosed、2=LSPatch、3=EdXposed、4=太极、5=Xposed、9=未知（自报名字不落盘）。
 * API 字段：>0 为 API 级别；0 表示「无 API，按 Xposed 显示」（对应旧文本的 `· Xposed` 后缀）；
 * -1 表示没有 API 信息（libxposed 服务没有上报 apiVersion）。
 *
 * UI 只读 [display]，读不到就地探一次，不会再有「未知」以外的空白。
 */
object HostFramework {

    private const val TAG = "HostFramework"
    private const val UNKNOWN = "未知"

    // ── 落盘品牌码 ──────────────────────────────────────────────────────────
    // 用固定编号而不是枚举 ordinal：以后加品牌或调顺序也不会把已写下的缓存读错。

    private const val BRAND_LSPOSED = 1
    private const val BRAND_LSPATCH = 2
    private const val BRAND_EDXPOSED = 3
    private const val BRAND_TAICHI = 4
    private const val BRAND_XPOSED = 5
    private const val BRAND_UNKNOWN = 9

    private val VALID_BRANDS = setOf(
        BRAND_LSPOSED, BRAND_LSPATCH, BRAND_EDXPOSED, BRAND_TAICHI, BRAND_XPOSED, BRAND_UNKNOWN,
    )

    private val BRAND_NAMES = mapOf(
        BRAND_LSPOSED to "LSPosed",
        BRAND_LSPATCH to "LSPatch",
        BRAND_EDXPOSED to "EdXposed",
        BRAND_TAICHI to "太极",
        BRAND_XPOSED to "Xposed",
    )

    /** `/proc/self/maps` 里出现即说明该框架的 native 部分注入进了本进程。 */
    private val BRAND_BY_LIB = listOf(
        "zygisk_lsposed" to BRAND_LSPOSED,
        "lspatch" to BRAND_LSPATCH,
        "edxposed" to BRAND_EDXPOSED,
        "taichi" to BRAND_TAICHI,
    )

    /** 框架实现类：类能加载到，品牌就确定（比字符串匹配更硬）。 */
    private val BRAND_BY_CLASS = listOf(
        "org.lsposed.lspd.core.Main" to BRAND_LSPOSED,
        "org.lsposed.lspd.impl.LSPosedBridge" to BRAND_LSPOSED,
        "org.lspatch.Loader" to BRAND_LSPATCH,
        "org.lspatch.runtime.LSPatchProvider" to BRAND_LSPATCH,
        "org.meowcat.edxposed.core.Main" to BRAND_EDXPOSED,
    )

    /**
     * 文本里的品牌指纹（用于翻译旧明文缓存、匹配服务自报的名字）。
     *
     * 顺序有意义：`EdXposed` 含 `xposed`，所以带前缀的必须先判；`LSPosed` 不含 `xposed`，
     * 放在最前也不影响。`太极` 没有稳定的英文名，两种写法都认。
     */
    private val BRAND_TOKENS = listOf(
        "lsposed" to BRAND_LSPOSED,
        "lspatch" to BRAND_LSPATCH,
        "edxposed" to BRAND_EDXPOSED,
        "taichi" to BRAND_TAICHI,
        "太极" to BRAND_TAICHI,
        "xposed" to BRAND_XPOSED,
    )

    /** 新格式：`品牌码|API级别[|版本]`。 */
    private val CODE_RE = Regex("""^([0-9]{1,2})\|(-?[0-9]{1,6})(?:\|([^|]{0,48}))?$""")

    /** 版本只留「像版本号」的短串，避免把名字/身份塞进版本字段写回盘上。 */
    private val VERSION_RE = Regex("""^[0-9A-Za-z][0-9A-Za-z._+\-() ]{0,31}$""")

    private val API_SUFFIX_RE = Regex("""^(.*?)\s*[·•]\s*API\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val XPOSED_SUFFIX_RE = Regex("""^(.*?)\s*[·•]\s*Xposed\s*$""", RegexOption.IGNORE_CASE)
    private val API_ONLY_RE = Regex("""^API\s*(\d+)$""", RegexOption.IGNORE_CASE)

    /** 版本串里出现这些词就丢掉：宁可少显示版本，也不把框架/模块身份写回 mm_prefs。 */
    private val SENSITIVE_TOKENS = listOf(
        "lsposed", "lspatch", "edxposed", "xposed", "taichi", "太极",
        "aarcnoa", "zhiyou", "wekit", "github", "wxastore", "mm_prefs", "知友",
    )

    /**
     * 模块刚在**微信进程**启动完（MMKV 已就绪）时调用一次。
     *
     * @param entryName 入口实现类名，用来区分经典 Xposed API 与 LibXposed API
     * @param entryApi  LibXposed 入口自报的 API 级别，经典入口传 0
     */
    fun recordAtLoad(entryName: String, entryApi: Int = 0) {
        runCatching {
            val api = if (entryName.contains("Lsp10x") && entryApi > 0) entryApi else xposedApiLevel()
            val brandCode = brand() ?: brandByApi(api) ?: BRAND_UNKNOWN
            // 旧版本写的是 "<品牌> · API N" / "<品牌> · Xposed"：api == 0 在码里仍表示
            // 「Xposed」后缀，还原出来的串与旧版完全一致。
            val stored = encode(brandCode, if (api > 0) api else 0, null)
            val text = render(stored) ?: UNKNOWN
            if (storedCode() != stored) {
                WePrefs.putString(Preferences.CACHED_FRAMEWORK, stored)
            }
            // 每个进程只留 WeLauncher 那条启动横幅，这里降到 D（logcat 仍可见）。
            WeLogger.d(TAG, "激活框架：$text")
        }.onFailure { WeLogger.w(TAG, "识别激活框架失败", it) }
    }

    /**
     * 模块 App 进程里 libxposed 服务绑定成功时调用：框架自报的名字/版本最权威。
     * 只在拿到有效名字/版本时覆盖，避免把微信进程刚写好的结果盖回空值。
     *
     * 自报名字只用来判品牌、版本只留版本号；品牌识别不出来（自报名字不在已知框架里）时
     * 只记 API 级别，名字/版本不落盘，UI 显示「未知」——不把未知框架的明文标识留在盘上。
     */
    fun recordFromService(name: String?, version: String?, apiVersion: Int) {
        val nameText = name?.trim().orEmpty()
        val versionText = version?.trim().orEmpty()
        if (nameText.isEmpty() && versionText.isEmpty()) return
        val brandFromName = brandOf(nameText)
        val brandCode = brandFromName ?: brandOf(versionText) ?: BRAND_UNKNOWN
        val versionPart = when {
            brandCode == BRAND_UNKNOWN -> null
            brandFromName != null -> safeVersion(versionText)
            // 有些框架把「名字+版本」都塞进 version 字段：品牌已在 version 里认出来，剥掉再当版本号。
            else -> safeVersion(dropBrandTokens(versionText, brandCode))
        }
        val stored = encode(brandCode, if (apiVersion > 0) apiVersion else -1, versionPart)
        runCatching {
            if (storedCode() != stored) {
                WePrefs.putString(Preferences.CACHED_FRAMEWORK, stored)
            }
        }
    }

    /** UI 读取：优先跨进程缓存，没有就当场探一次；旧版明文缓存读到即翻译并回写。 */
    fun display(): String = runCatching {
        val cached = storedCode()?.let { render(it) }
        if (cached != null) cached else recordless()
    }.getOrDefault(UNKNOWN)

    private fun recordless(): String {
        val api = xposedApiLevel()
        val found = brand() ?: brandByApi(api)
        val name = found?.let { BRAND_NAMES[it] }
        return when {
            name != null && api > 0 -> "$name · API $api"
            name != null -> name
            api > 0 -> "API $api"
            else -> UNKNOWN
        }
    }

    // ------------------------------------------------------------------ 编码 / 解码

    /** 读缓存并归一成新格式；旧版明文（`LSPosed · API 102`）翻译后回写，mm_prefs 里不再留品牌明文。 */
    private fun storedCode(): String? {
        val raw = WePrefs.getStringOrDef(Preferences.CACHED_FRAMEWORK, "")
        if (raw.isBlank()) return null
        if (parseCode(raw) != null) return raw
        val translated = translateLegacy(raw)
        runCatching { WePrefs.putString(Preferences.CACHED_FRAMEWORK, translated) }
        return translated
    }

    private fun encode(brandCode: Int, api: Int, version: String?): String = buildString {
        append(brandCode).append('|').append(api)
        if (!version.isNullOrEmpty()) append('|').append(version)
    }

    private fun parseCode(raw: String): Triple<Int, Int, String?>? {
        val match = CODE_RE.matchEntire(raw.trim()) ?: return null
        val brandCode = match.groupValues[1].toIntOrNull()?.takeIf { it in VALID_BRANDS } ?: return null
        val api = match.groupValues[2].toIntOrNull()?.takeIf { it >= -1 } ?: return null
        val version = match.groupValues.getOrNull(3)
            ?.takeIf { it.isNotEmpty() }
            ?.let { safeVersion(it) }
        return Triple(brandCode, api, version)
    }

    /** 把缓存码还原成 UI 串；旧版显示格式保持不变（`LSPosed · API 102`、`LSPosed · Xposed`）。 */
    private fun render(raw: String): String? {
        val (brandCode, api, version) = parseCode(raw) ?: return null
        val name = BRAND_NAMES[brandCode]
        val head = buildString {
            append(name ?: UNKNOWN)
            if (name != null && !version.isNullOrEmpty()) append(' ').append(version)
        }
        return when {
            api > 0 -> "$head · API $api"
            api == 0 -> "$head · Xposed"
            else -> head
        }
    }

    /**
     * 旧版明文缓存 → 新格式码。
     *
     * 旧写入点只有两种：`recordAtLoad` 的 `<品牌> · API N` / `<品牌> · Xposed`，
     * 和 `recordFromService` 的 `<名字> <版本> · API N`；外加显示兜底的 `API N`。
     * 品牌识别不出来时只保留 API 级别（品牌码 9），名字/版本丢弃。
     */
    private fun translateLegacy(raw: String): String {
        val text = raw.trim()
        var head = text
        var api = -1
        API_SUFFIX_RE.matchEntire(text)?.let {
            head = it.groupValues[1].trim()
            api = it.groupValues[2].toIntOrNull() ?: -1
        } ?: XPOSED_SUFFIX_RE.matchEntire(text)?.let {
            head = it.groupValues[1].trim()
            api = 0
        }
        API_ONLY_RE.matchEntire(head)?.let {
            // 只有 API 级别、没有品牌：api 0 仍按「Xposed」后缀处理，保持旧显示语义。
            val level = it.groupValues[1].toIntOrNull() ?: 0
            return encode(BRAND_UNKNOWN, if (level > 0) level else 0, null)
        }
        // 注意只看 head：`未知 · Xposed` 的 Xposed 是 API 后缀，不是品牌。
        val brandCode = brandOf(head) ?: BRAND_UNKNOWN
        val version = if (brandCode == BRAND_UNKNOWN) null else safeVersion(dropBrandTokens(head, brandCode))
        return encode(brandCode, api, version)
    }

    private fun brandOf(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val lower = text.lowercase()
        return BRAND_TOKENS.firstOrNull { lower.contains(it.first) }?.second
    }

    /** 把文本里属于该品牌的写法去掉（服务把「名字+版本」塞进同一字段时用）。 */
    private fun dropBrandTokens(text: String, brand: Int): String {
        var out = text
        BRAND_TOKENS.forEach { (token, code) ->
            if (code == brand) {
                val index = out.indexOf(token, ignoreCase = true)
                if (index >= 0) out = out.removeRange(index, index + token.length)
            }
        }
        return out.trim()
    }

    private fun safeVersion(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || !VERSION_RE.matches(value)) return null
        val lower = value.lowercase()
        if (SENSITIVE_TOKENS.any { lower.contains(it) }) return null
        return value
    }

    // ------------------------------------------------------------------ 探测

    private fun brand(): Int? = brandFromMaps() ?: brandFromClasses() ?: brandFromStack()

    /**
     * 三个探测全部落空时的兜底：`XposedBridge` 的版本号本身就是框架指纹。
     * 自带的「阻止 Native 检测」会把框架库从 /proc/self/maps 里抹掉，微信进程里
     * [brandFromMaps] 必然读不到，而经典 API 82 / EdXposed 93 早已无人使用，
     * 现在能通过经典入口加载模块、且版本 >= 93 的基本只有 LSPosed（官方 1.9 上报 93，新分支 100+）。
     */
    private fun brandByApi(api: Int): Int? = if (api >= 93) BRAND_LSPOSED else null

    private fun brandFromMaps(): Int? = runCatching {
        File("/proc/self/maps").useLines { lines ->
            lines.firstNotNullOfOrNull { line ->
                val lower = line.lowercase()
                BRAND_BY_LIB.firstOrNull { lower.contains(it.first) }?.second
            }
        }
    }.getOrNull()

    private fun brandFromClasses(): Int? {
        // Xposed API 类所在的 loader 就是框架自己的 loader（org.lsposed.lspd.* 与它同住），
        // 比 HostInfo.application 的 PathClassLoader 更有可能探到框架实现类。
        val loaders = listOfNotNull(
            XposedBridge::class.java.classLoader,
            HostFramework::class.java.classLoader,
            runCatching { HostInfo.application.classLoader }.getOrNull(),
        )
        for ((className, brand) in BRAND_BY_CLASS) {
            for (loader in loaders) {
                if (runCatching { Class.forName(className, false, loader) }.isSuccess) return brand
            }
        }
        return null
    }

    /** 兜底：框架分派 hook 回调时，调用栈上一定有它自己的类。 */
    private fun brandFromStack(): Int? {
        for (frame in Throwable().stackTrace) {
            val name = frame.className
            when {
                name.startsWith("org.lsposed.") -> return BRAND_LSPOSED
                name.startsWith("org.lspatch.") -> return BRAND_LSPATCH
                name.startsWith("org.meowcat.edxposed.") -> return BRAND_EDXPOSED
                name.startsWith("com.taichi.") -> return BRAND_TAICHI
            }
        }
        return null
    }

    /** 框架通过经典 XposedBridge 暴露的 API 级别（LSPosed 当前上报 102）。 */
    private fun xposedApiLevel(): Int {
        runCatching {
            XposedBridge::class.java.getField("XPOSED_BRIDGE_VERSION").getInt(null)
        }.getOrNull()?.let { if (it > 0) return it }
        return runCatching { XposedBridge.getXposedVersion() }.getOrDefault(0)
    }
}
