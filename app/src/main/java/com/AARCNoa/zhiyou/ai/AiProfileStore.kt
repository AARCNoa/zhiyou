package com.AARCNoa.zhiyou.ai

import com.AARCNoa.zhiyou.BuildConfig
import com.AARCNoa.zhiyou.utils.HostInfo
import com.AARCNoa.zhiyou.utils.WeLogger
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * AI 档案的落盘层：路径、原子写、档案与索引的读写。
 *
 * 数据放在 `HostInfo.application.filesDir/ai`，也就是微信进程的私有目录
 * （`/data/data/com.tencent.mm/files/ai`）。
 *
 * **AI 页与 AI 功能同处微信进程** —— 设置页由 `ActivityProxy` 代理到微信进程启动
 * （`WeSettingsInjector.openSettingsDialog`），因此这里不需要任何跨进程通道：
 * 页面直接读档案，功能直接写档案。
 *
 * 写入走「临时文件 + rename」：AI 调用是异步的，读取侧可能在写入过程中进来，
 * 半截 JSON 会让整份档案解析失败。
 */
object AiProfileStore {

    private const val TAG = "AiProfileStore"

    /**
     * `ignoreUnknownKeys` 必须开：档案是「旧版本文件 + 新版本代码」混着用的，
     * 删字段或改名字时不能因此读不出整份档案。
     * `encodeDefaults` 开着是为了让文件里出现 `autoReply: false` 这种显式值，
     * 排查「开关到底是没写还是写了 false」时不用猜。
     * `prettyPrint` 只在 debug 开：缩进能让写盘大 20~30%，500 条记忆的档案每次写都多几十 KB。
     */
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = BuildConfig.DEBUG
    }

    private val privateRoot: Path by lazy {
        HostInfo.application.filesDir.toPath().resolve("ai")
    }

    val root: Path get() = ensure(privateRoot)
    val profilesDir: Path get() = ensure(root / "profiles")

    /** 好友摘要数组（AI 页列表只读这个）。 */
    val indexFile: Path get() = root / "index.json"

    /** 微信进程导出的好友快照，含 `pyInitial` / `quanPin`，供 A-Z 分组。 */
    val friendsFile: Path get() = root / "friends.json"

    fun profileFile(wxId: String): Path = profilesDir / "$wxId.json"

    /**
     * 进程内档案缓存，最多 [CACHE_SIZE] 份。
     *
     * 读档案的人要的往往只是两个开关（自动回复的每条落库消息、长按菜单、设置页轮询），
     * 而一份 500 条记忆的档案约 150KB / 250KB 内存 —— 每条消息都读盘 + 全量解析纯属浪费。
     *
     * 失效只在写路径做：档案只有本对象能写（`saveProfile` / `deleteProfile`），
     * 且设置页与功能同处微信进程，所以不需要按 mtime 校验。
     */
    private const val CACHE_SIZE = 4

    /** 同一份坏档案最多留几份备份（按时间戳倒序）。 */
    private const val CORRUPT_BACKUP_KEEP = 3

    private val cache = object : LinkedHashMap<String, AiProfile>(CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AiProfile>?): Boolean =
            size > CACHE_SIZE
    }

    /**
     * [cache] 的短锁：**只保护 map 本身，绝不覆盖任何 IO 或序列化**。
     *
     * 原来 `isAutoReplyOn` 与 `saveProfile` 共用对象监视器，结果是一份 250KB 档案在序列化 +
     * 落盘 + 索引读改写的整段时间里，每条消息的自动回复判断都被堵住（消息落库线程卡在
     * 写入路径上）。现在读侧只抢这把只做一次 map 查找的锁。
     *
     * 锁顺序固定为「对象监视器 → [cacheLock]」，反向路径不存在，不会死锁。
     */
    private val cacheLock = Any()

    private fun cachedProfile(wxId: String): AiProfile? = synchronized(cacheLock) { cache[wxId] }

    private fun cacheProfile(profile: AiProfile) {
        synchronized(cacheLock) { cache[profile.wxId] = profile }
    }

    private fun evictProfile(wxId: String) {
        synchronized(cacheLock) { cache.remove(wxId) }
    }

    /**
     * `index.json` 的解析缓存。
     *
     * 每次写档案都要走一遍 `upsertIndexEntry` →「读整份索引 + 全量反序列化 + 排序 + 写回」，
     * 初始化一个好友要落 20~30 次档案，300 条的索引就是这样被解析几十遍的。索引只由本对象
     * 写（`saveIndex` / `rebuildIndex` 都会刷新这里），所以可以直接缓存整份对象。
     *
     * 代价：外部（换机拷贝、手工替换文件）改了 `index.json` 不会自动看见，
     * 需要走一次 [invalidateIndexCache] 或重启 —— 与档案缓存的口径一致。
     */
    @Volatile
    private var cachedIndex: AiProfileIndex? = null

    /**
     * 开着自动回复的会话集合，**只查内存**。
     *
     * 消息落库是全局 hook：每条消息都会进来，而绝大多数会话没有开自动回复。原来为了拿
     * `autoReply` 这个布尔值，每条文字消息都要 `readProfile`（未命中 [cache] 时读盘 + 解析
     * 整份档案）。这里把开关复制进索引，启动时预热一次，之后每条消息只做一次 Set 查找。
     *
     * 失效只在写路径（[saveProfile] / [deleteProfile] / [rebuildIndex]），与 [cache] 同源。
     */
    @Volatile
    private var autoReplySet: Set<String>? = null

    /** 集合是否已经建好。没建好时 [isAutoReplyOn] 退回读档案，宁可慢一次也不漏回。 */
    @Volatile
    private var autoReplyReady = false

    // ── 档案 ────────────────────────────────────────────────────────────────

    @Synchronized
    fun readProfile(wxId: String): AiProfile? {
        cachedProfile(wxId)?.let { return it }
        val text = readText(profileFile(wxId)) ?: return null
        val profile = runCatching { json.decodeFromString<AiProfile>(text) }
            .getOrElse {
                // 解析失败不能让调用方以为「没有档案」，否则会覆盖掉还能修好的数据 ——
                // 但只留一句日志也不够：下一次 saveProfile 把这个文件整份替换掉，数据就真没了。
                // 先把坏文件挪到 `*.corrupt-<时间戳>` 备份（只改名、不删除），再按「没有档案」返回。
                val backup = quarantineCorrupt(wxId)
                log(
                    "profile 解析失败：$wxId：${it.javaClass.simpleName}: ${it.message}" +
                        (backup?.let { " → 已备份到 ${it.fileName}" } ?: "（备份失败，原文件保留）"),
                )
                return null
            }
        cacheProfile(profile)
        return profile
    }

    /**
     * 把解析失败的档案挪到 `$wxId.json.corrupt-<时间戳>`，同名只保留最近 [CORRUPT_BACKUP_KEEP] 份。
     *
     * 为什么只改名不删除：坏档案多半是「旧版本写的 / 写到一半被杀 / 手工改过」，人工修一行就能救回来；
     * 而调用方此刻已经把它当成「没有档案」，下一次整理会往原路径写出新档案 ——
     * 不先挪走，用户数据就永久没了。
     *
     * 备份名不以 `.json` 结尾，[listProfileIds] 与 [rebuildIndex] 不会把它当成档案读回来。
     *
     * @return 备份文件的路径；文件不存在或改名失败时返回 null（原文件保持不动）。
     */
    @Synchronized
    private fun quarantineCorrupt(wxId: String): Path? = runCatching {
        val source = profileFile(wxId)
        if (!source.exists()) return@runCatching null
        val target = source.resolveSibling("$wxId.json.corrupt-${System.currentTimeMillis()}")
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        profilesDir.toFile()
            .listFiles { file -> file.name.startsWith("$wxId.json.corrupt-") }
            ?.sortedByDescending { it.name }
            ?.drop(CORRUPT_BACKUP_KEEP)
            ?.forEach { stale -> runCatching { stale.delete() } }
        target
    }.getOrElse { null }

    /**
     * 该会话是否开着自动回复（且档案已就绪）。**正常只查内存；预热未完成时回落读一次档案。**
     *
     * [cache] 命中时直接用档案里的值（最新）；未命中时查 [autoReplySet]，它只是索引里
     * `autoReply = true` 的那几条，启动后加载一次。消息落库的每条消息都会调它，
     * 所以预热完成后这里不碰文件。
     *
     * **不加 `@Synchronized`**：它和写路径共用监视器时，一份大档案的序列化 + 落盘会把
     * 消息线程一起堵住。读侧只需要 [cacheLock]（map 查找）和两个 volatile 快照。
     * 预热未完成时的 [readProfile] 回落仍会进监视器，但那只发生在启动前几十毫秒。
     */
    fun isAutoReplyOn(wxId: String): Boolean {
        cachedProfile(wxId)?.let { return it.isReady && it.autoReply }
        // 预热还没完成：这条消息按旧路径读一次档案。反过来（先返回 false）会把
        // 升级后、预热完成前的消息整段漏掉。
        if (!autoReplyReady) return readProfile(wxId)?.let { it.isReady && it.autoReply } == true
        return wxId in (autoReplySet ?: emptySet())
    }

    /**
     * 入口显隐用：是否有「档案就绪且开着自动回复」的好友。
     *
     * 返回 null 表示索引还没预热完（[warmAutoReplySet] 尚未完成），调用方应视为
     * 「未知」——这一轮别据此隐藏入口，等下一次轮询再判。
     */
    fun anyAutoReplyOrNull(): Boolean? =
        if (autoReplyReady) (autoReplySet ?: emptySet()).isNotEmpty() else null

    /**
     * 启动后调一次（后台线程）：把开关集合建好。
     *
     * 旧索引没有 `autoReply` 字段，第一次会触发一次 [rebuildIndex]（读全部档案），
     * 所以**不能在消息线程上做**。
     */
    fun warmAutoReplySet() {
        if (autoReplyReady) return
        loadAutoReplySet()
    }

    @Synchronized
    private fun loadAutoReplySet(): Set<String> {
        autoReplySet?.let {
            autoReplyReady = true
            return it
        }
        val set = loadIndex().profiles
            .asSequence()
            .filter { it.state == AiProfileState.READY && it.autoReply }
            .mapTo(HashSet()) { it.wxId }
        autoReplySet = set
        autoReplyReady = true
        return set
    }

    /**
     * 写入档案并同步索引条目。
     *
     * 先写档案、再写索引：中途失败时索引少一条（列表看不到），比索引有但档案是空的好修 ——
     * `rebuildIndex()` 能按目录重建索引，反过来无法恢复档案内容。
     */
    @Synchronized
    fun saveProfile(profile: AiProfile): Boolean {
        val text = runCatching { json.encodeToString(profile) }.getOrElse {
            log("profile 序列化失败：${profile.wxId}：${it.javaClass.simpleName}")
            return false
        }
        if (!writeAtomic(profileFile(profile.wxId), text)) return false
        val wasOn = autoReplySet?.contains(profile.wxId) == true
        cacheProfile(profile)
        upsertIndexEntry(profile.toSummary())
        // 与索引同步：开关是在设置页改的，改完下一条消息就要生效。
        autoReplySet = autoReplySet?.let { set ->
            if (profile.isReady && profile.autoReply) set + profile.wxId else set - profile.wxId
        }
        // 总览入口跟着「自动回复」走：只有这个布尔值变了才通知，标签/记忆的写入不触发。
        if (wasOn != (profile.isReady && profile.autoReply)) AiOverviewEntryState.refresh()
        return true
    }

    /**
     * 读-改-写。用于开关、聊天目标这类只改几个字段的操作。
     *
     * 返回改后的档案；档案不存在时返回 null（不凭空创建，否则一个手滑点开弹窗
     * 就会给陌生人建一份空档案）。
     *
     * **内容没变就不落盘**：写给「清理无日期记忆」「保存未改动的关系目标」这类可能空转的
     * 调用方用。每次写都是「档案全量序列化 + 索引全量读改写」，一次空转等于白写两份文件。
     */
    @Synchronized
    fun patchProfile(wxId: String, block: (AiProfile) -> AiProfile): AiProfile? {
        val current = readProfile(wxId) ?: return null
        val updated = block(current)
        if (updated == current) return updated
        return if (saveProfile(updated)) updated else null
    }

    /** 删除档案。标签与记忆随文件一起消失 —— 这是全模块唯一的清除入口。 */
    @Synchronized
    fun deleteProfile(wxId: String): Boolean {
        val wasOn = autoReplySet?.contains(wxId) == true
        evictProfile(wxId)
        autoReplySet = autoReplySet?.minus(wxId)
        val removed = delete(profileFile(wxId))
        removeIndexEntry(wxId)
        // 总览里的约定一起清：档案都没了，入口红点却还亮着一个点不进去的条目。
        runCatching { AiOverviewStore.removeFriend(wxId) }
        if (wasOn) AiOverviewEntryState.refresh()
        return removed
    }

    fun listProfileIds(): List<String> = runCatching {
        profilesDir.toFile().listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.map { it.name.removeSuffix(".json") }
            ?: emptyList()
    }.getOrElse {
        log("list profiles failed: ${it.javaClass.simpleName}")
        emptyList()
    }

    // ── 索引 ────────────────────────────────────────────────────────────────

    fun loadIndex(): AiProfileIndex {
        cachedIndex?.let { return it }
        val text = readText(indexFile) ?: return AiProfileIndex().also { cachedIndex = it }
        val index = runCatching { json.decodeFromString<AiProfileIndex>(text) }
            .getOrElse {
                log("index 解析失败，将从档案目录重建：${it.javaClass.simpleName}")
                return rebuildIndex()
            }
        if (index.version < AiProfileIndex.CURRENT_VERSION) {
            // 旧索引没有 autoReply 字段，读出来全是 false —— 拿它判断开关会让自动回复
            // 全部失效。重建一次补上真实值，之后写出的都是新版本。
            log("index 版本 ${index.version} -> ${AiProfileIndex.CURRENT_VERSION}，重建索引")
            return rebuildIndex()
        }
        cachedIndex = index
        return index
    }

    /** 外部替换过 `index.json`（换机拷贝 / 手工恢复）后调用，让下一次 [loadIndex] 重新读盘。 */
    fun invalidateIndexCache() {
        cachedIndex = null
    }

    /**
     * 按 `profiles/` 目录重建索引。
     *
     * 用于两种情况：索引文件坏了；或者档案是外部拷进来的（换机、手动恢复）。
     */
    @Synchronized
    fun rebuildIndex(): AiProfileIndex {
        val summaries = listProfileIds().mapNotNull { id -> readProfile(id)?.toSummary() }
            .sortedWith(compareBy({ it.pyInitial.ifBlank { AiLetterIndex.OTHER } }, { it.sortKey }))
        val index = AiProfileIndex(profiles = summaries)
        saveIndex(index)
        cachedIndex = index
        // 索引是开关集合的来源，重建后直接用它刷新，不必等下一次预热。
        autoReplySet = summaries.asSequence()
            .filter { it.state == AiProfileState.READY && it.autoReply }
            .mapTo(HashSet()) { it.wxId }
        autoReplyReady = true
        return index
    }

    @Synchronized
    fun saveIndex(index: AiProfileIndex): Boolean {
        val text = runCatching { json.encodeToString(index) }.getOrElse {
            log("index 序列化失败：${it.javaClass.simpleName}")
            return false
        }
        val written = writeAtomic(indexFile, text)
        // 写成功才更新缓存；写失败时保持旧对象，下一次 loadIndex 仍会读盘重试。
        if (written) cachedIndex = index
        return written
    }

    @Synchronized
    fun upsertIndexEntry(entry: AiProfileSummary) {
        val current = loadIndex().profiles
        val existing = current.firstOrNull { it.wxId == entry.wxId }
        // 摘要没变就不重写 index.json：初始化每片要写 2~3 次档案（进度 + 工具写入），
        // 其中大部分条目的 tagCount / memoryCount / progress 都没变，
        // 每次都序列化并落盘一份 300 条的列表纯属浪费。
        if (existing == entry) return
        val merged = current.filterNot { it.wxId == entry.wxId } + entry
        saveIndex(AiProfileIndex(profiles = merged.sortedWith(SUMMARY_ORDER)))
    }

    @Synchronized
    fun removeIndexEntry(wxId: String) {
        val current = loadIndex().profiles
        if (current.none { it.wxId == wxId }) return
        saveIndex(AiProfileIndex(profiles = current.filterNot { it.wxId == wxId }))
    }

    private val SUMMARY_ORDER =
        compareBy<AiProfileSummary>({ it.pyInitial.ifBlank { AiLetterIndex.OTHER } }, { it.sortKey })

    // ── 好友快照 ────────────────────────────────────────────────────────────

    fun loadFriends(): AiFriendSnapshot {
        val text = readText(friendsFile) ?: return AiFriendSnapshot()
        return runCatching { json.decodeFromString<AiFriendSnapshot>(text) }
            .getOrElse {
                log("friends 解析失败：${it.javaClass.simpleName}")
                AiFriendSnapshot()
            }
    }

    fun saveFriends(friends: List<AiFriend>): Boolean {
        val sorted = friends.sortedWith(compareBy({ it.groupKey }, { it.sortKey }))
        val snapshot = AiFriendSnapshot(
            exportedAt = System.currentTimeMillis(),
            friends = sorted,
        )
        val text = runCatching { json.encodeToString(snapshot) }.getOrElse {
            log("friends 序列化失败：${it.javaClass.simpleName}")
            return false
        }
        return writeAtomic(friendsFile, text)
    }

    // ── 底层 IO ─────────────────────────────────────────────────────────────

    fun readText(file: Path): String? = runCatching {
        if (file.exists()) file.readText() else null
    }.getOrElse {
        log("read failed: ${file.fileName}: ${it.javaClass.simpleName}")
        null
    }

    /**
     * 原子写。失败返回 false 而不是抛异常 —— 调用方（例如 AI 页保存开关）需要把失败
     * 反映成一次可回滚的 UI 操作，不希望整页崩掉。
     */
    fun writeAtomic(file: Path, text: String): Boolean = runCatching {
        file.parent?.createDirectories()
        val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
        tmp.writeText(text)
        // 先试原子替换；外部存储（sdcardfs / FUSE）不一定支持 ATOMIC_MOVE，
        // 不支持时退化成普通替换 —— 同目录同文件系统的 rename 在实践上仍然是原子的。
        runCatching {
            Files.move(
                tmp,
                file,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.getOrElse {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
        true
    }.getOrElse {
        log("write failed: ${file.fileName}: ${it.javaClass.simpleName}: ${it.message}")
        false
    }

    fun delete(file: Path): Boolean = runCatching { Files.deleteIfExists(file) }
        .getOrElse {
            log("delete failed: ${file.fileName}: ${it.javaClass.simpleName}")
            false
        }

    private fun ensure(path: Path): Path = path.also {
        runCatching { it.createDirectories() }
    }

    /** 探针 / IO 失败的日志同时走 WeLogger 与 logcat：模块进程里 WeLogger 未必写得进目录。 */
    private fun log(message: String) = storeLog(TAG, message)
}

/** 档案 → 索引条目。索引只保留列表要显示的字段，不复制标签与记忆。 */
fun AiProfile.toSummary(): AiProfileSummary = AiProfileSummary(
    wxId = wxId,
    nickname = nickname,
    remark = remark,
    pyInitial = AiLetterIndex.groupOf(pyInitial.ifBlank { nickname }),
    sortKey = quanPin.ifBlank { nickname.lowercase() },
    avatarUrl = avatarUrl,
    state = state,
    autoReply = isReady && autoReply,
    autoIncremental = isReady && autoIncremental,
    autoIncrementalMinute = autoIncrementalMinute,
    autoIncrementalDay = autoIncrementalDay,
    autoIncrementalAt = autoIncrementalAt,
    auditing = auditing,
    progress = progress,
    tagCount = tags.size,
    memoryCount = memories.size,
    lastError = lastError,
)
