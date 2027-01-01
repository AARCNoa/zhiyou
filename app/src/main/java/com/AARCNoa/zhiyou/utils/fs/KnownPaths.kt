package com.AARCNoa.zhiyou.utils.fs

import android.os.Environment
import android.util.Log
import com.AARCNoa.zhiyou.constants.PackageNames
import com.AARCNoa.zhiyou.utils.HostInfo
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.div

object KnownPaths {

    /**
     * 内部数据目录：仿微信 `wxacache` / `wxafiles` / `wxanewfiles` 的命名风格，
     * 不再使用 `.wcc` 这类一眼能看出是模块的短名。
     */
    const val INTERNAL_DIR = "wxastore"

    /** 公开导出目录：同样跟随微信风格命名。 */
    const val PUBLIC_DIR = INTERNAL_DIR

    /** 历史目录：启动时先合并、再把整棵目录删掉，旧路径不再留在磁盘上。 */
    private const val LEGACY_DATA_DIR = "WCX"
    private const val LEGACY_PREVIOUS_DIR = ".wcc"
    private const val LEGACY_FLAG_DIR = "zhiyou"

    /** 崩溃日志目录名保持中性，避免成为可识别的模块特征。 */
    private const val CRASH_DIR = "trace"
    private const val LEGACY_CRASH_DIR = "crashes"
    private const val LOGS_DIR = "logs"

    // ── v2 布局的固定目录/文件名（见 notes/design/module-data-layout.md）────────
    private const val CACHE_DIR = "cache"
    private const val DATA_DIR = "data"
    private const val STATE_DIR = "state"
    private const val TMP_DIR = "tmp"
    private const val DEX_DIR = "dex"
    private const val PANELS_DIR = "panels"
    private const val MEDIA_DIR = "media"
    private const val SNAP_DIR = "snap"
    private const val SDK_DIR = "sdk"
    private const val CF_DIR = "cf"
    private const val THEMES_DIR = "themes"
    private const val TAB_THEMES_DIR = "tab_themes"
    private const val THEME_STORE_DIR = "theme_store"
    private const val ASSETS_DIR = "assets"
    private const val AVATAR_DIR = "avatar"
    private const val VOICE_DIR = "voice"
    private const val MOMENTS_DIR = "moments"

    private const val LAYOUT_MARKER = "v2"
    private const val MIGRATION_TAG = "MM"

    // ── 旧布局里需要迁移/清理的条目 ──────────────────────────────────────────
    private const val LEGACY_DEX_CACHE_DIR = "dex_cache"
    private const val LEGACY_TMP_DIR = "tmp"
    private const val LEGACY_SDK_DUMP_DIR = "sdk_dump"
    private const val LEGACY_STICKER_PANEL_DIR = "sticker_panel"
    private const val LEGACY_VOICE_PANEL_DIR = "voice_panel"
    private const val LEGACY_VIDEO_FILE = "virtual_voip_video.mp4"
    private const val LEGACY_ROOT_PANELS_DIR = "panels"
    private const val LEGACY_SNAP_WRAPPER_DIR = "view-sticker-as-image"
    private const val LEGACY_ACCOUNT_FOLDERS_PREFIX = "chat_folders_"
    private const val LEGACY_HOME_SIDE_PANEL_DIR = "home_side_panel"
    private const val LEGACY_FAVORITE_VOICE_DIR = "favorite-voice"

    /** 旧版本写过的所有防检测标记名；统一在这里定义，迁移与升级清理共用。 */
    val LEGACY_FLAG_NAMES = listOf(
        "native_anti_detection_explicit_enabled.flag",
        "native_anti_detection_enabled.flag",
        "native_anti_detection_opt_in.flag",
        "native_anti_detection_user_enabled.flag",
    )

    /** 公开导出目录的历史品牌名（`Download/` 下），同样合并后删除。 */
    private val LEGACY_PUBLIC_DIRS = listOf("zhiyou", "知友AI")
    const val FLAG_NAME = "n.flag"
    const val SAFE_MODE_FLAG_NAME = "safe_mode.flag"

    /** 旧根目录整树 → 新 `data/...` 子目录。 */
    private val LEGACY_DATA_DIRS: List<Pair<String, List<String>>> = listOf(
        THEMES_DIR to listOf(DATA_DIR, THEMES_DIR),
        TAB_THEMES_DIR to listOf(DATA_DIR, TAB_THEMES_DIR),
        THEME_STORE_DIR to listOf(DATA_DIR, THEME_STORE_DIR),
        ASSETS_DIR to listOf(DATA_DIR, ASSETS_DIR),
        LEGACY_STICKER_PANEL_DIR to listOf(DATA_DIR, PANELS_DIR, "sticker"),
        LEGACY_VOICE_PANEL_DIR to listOf(DATA_DIR, PANELS_DIR, "voice"),
    )

    /** 元数据里可能带绝对路径的目录：搬完整树后需要把旧前缀改成新前缀。 */
    private val PATH_REWRITE_DIRS = setOf(
        LEGACY_STICKER_PANEL_DIR,
        LEGACY_VOICE_PANEL_DIR,
        TAB_THEMES_DIR,
    )

    /** 公共目录迁移只做一次，downloads 与 purgeLegacy 都会触发。 */
    private val publicMigrated = java.util.concurrent.atomic.AtomicBoolean(false)

    val internalStorage: Path by lazy {
        Environment.getExternalStorageDirectory().asPath
    }

    private val hostRoot: Path by lazy {
        internalStorage / "Android" / "data" /
                runCatching { HostInfo.packageName }.getOrDefault(PackageNames.WECHAT)
    }

    private val hostCacheRoot: Path by lazy { hostRoot / "cache" }

    /** 宿主的外部私有目录（`files/`）：不会被「清除缓存」与低存储回收删除。 */
    private val hostFilesRoot: Path by lazy { hostRoot / "files" }

    /**
     * 模块数据根目录。
     *
     * 放在宿主 `files/` 而不是 `cache/`：`cache` 整棵会被系统「清除缓存」与低存储回收
     * 删除，而这里有对话分组、归拢文件夹、自定义头像、主题、红包设置这类**用户数据**，
     * 丢了不可恢复（dex 缓存丢了只是要重新解析）。老版本把数据放在 `cache/wxastore`，
     * 首次启动会整棵搬过来（见 [moveOutOfCache]）。
     *
     * `purgeLegacy` 处理更早的历史布局，[migrateLayoutV2] 把上一版散落在根目录的
     * 数据文件/目录收敛到 `cache/`、`data/`、`state/`（仅宿主主进程，只做一次，
     * `state/v2` 幂等）。
     */
    val moduleData: Path by lazy {
        val target = hostFilesRoot / INTERNAL_DIR
        target.createDirsSafe()
        moveOutOfCache(hostCacheRoot / INTERNAL_DIR, target)
        purgeLegacy(target)
        runCatching { migrateLayoutV2(target) }.onFailure {
            Log.w(MIGRATION_TAG, "layout v2 aborted; will retry")
        }
        target
    }

    val codeCacheDir: Path by lazy {
        HostInfo.application.codeCacheDir.asPath
    }

    /** 模块数据根目录（Python 脚本等扩展数据挂在它下面）。 */
    val moduleRoot: Path by lazy { moduleData }

    // ── cache/（可再生）──────────────────────────────────────────────────────

    val cacheRoot: Path by lazy { (moduleData / CACHE_DIR).createDirsSafe() }

    /** 临时缓存：原 `moduleData/tmp`，目录改为 `cache/tmp`。 */
    val moduleCache: Path by lazy { (cacheRoot / TMP_DIR).createDirsSafe() }

    /** DexKit 解析缓存：原根目录 `dex_cache/`。 */
    val cacheDexDir: Path by lazy { (cacheRoot / DEX_DIR).createDirsSafe() }

    /** 面板临时文件：原 `moduleCache/panels`。 */
    val cachePanelsDir: Path by lazy { (cacheRoot / PANELS_DIR).createDirsSafe() }

    private val cacheMediaRoot: Path by lazy { (cacheRoot / MEDIA_DIR).createDirsSafe() }

    /** 首页侧边栏头像缓存：原宿主 `cacheDir/home_side_panel`。 */
    val cacheMediaAvatarDir: Path by lazy { (cacheMediaRoot / AVATAR_DIR).createDirsSafe() }

    /** 收藏语音转码缓存：原宿主 `cacheDir/favorite-voice`。 */
    val cacheMediaVoiceDir: Path by lazy { (cacheMediaRoot / VOICE_DIR).createDirsSafe() }

    /** 朋友圈媒体缓存：原外部 `cache/wxastore/media`。 */
    val cacheMediaMomentsDir: Path by lazy { (cacheMediaRoot / MOMENTS_DIR).createDirsSafe() }

    /** 贴纸快照：原 `moduleCache/view-sticker-as-image/snapshots`。 */
    val cacheSnapDir: Path by lazy { (cacheRoot / SNAP_DIR).createDirsSafe() }

    /** 小程序 SDK dump（仅 debug）：原根目录 `sdk_dump/`。 */
    val cacheSdkDir: Path by lazy { (cacheRoot / SDK_DIR).createDirsSafe() }

    // ── data/（用户数据，不可再生）──────────────────────────────────────────

    val dataRoot: Path by lazy { (moduleData / DATA_DIR).createDirsSafe() }

    /** 自定义气泡等提取资源：原根目录 `assets/`。 */
    val moduleAssets: Path by lazy { (dataRoot / ASSETS_DIR).createDirsSafe() }

    /** 用户主题：原根目录 `themes/`。 */
    val themesDir: Path by lazy { (dataRoot / THEMES_DIR).createDirsSafe() }

    /** 四 Tab 主题背景：原根目录 `tab_themes/`。 */
    val tabThemesDir: Path by lazy { (dataRoot / TAB_THEMES_DIR).createDirsSafe() }

    /** 内置主题素材镜像：原根目录 `theme_store/`。 */
    val themeStoreDir: Path by lazy { (dataRoot / THEME_STORE_DIR).createDirsSafe() }

    /** 表情面板历史：原根目录 `sticker_panel/`。 */
    val stickerPanelDir: Path by lazy { (dataRoot / PANELS_DIR / "sticker").createDirsSafe() }

    /** 语音面板历史：原根目录 `voice_panel/`。 */
    val voicePanelDir: Path by lazy { (dataRoot / PANELS_DIR / "voice").createDirsSafe() }

    /** 虚拟视频通话视频：原根目录 `virtual_voip_video.mp4`。 */
    val virtualVoipVideoFile: Path by lazy {
        (dataRoot / MEDIA_DIR).createDirsSafe() / "${DataIds.VIRTUAL_VOIP_VIDEO}.mp4"
    }

    private val accountFoldersDir: Path by lazy { (dataRoot / CF_DIR).createDirsSafe() }

    /** 数据 JSON 的固定落盘位置：`data/<id>.json`（内容保持明文）。 */
    fun dataFile(id: String): Path = dataRoot / "$id.json"

    /** 每账号的对话归拢配置：`data/cf/<sha256("zy:cf:"+wxid)[:12]>.json`。 */
    fun accountFoldersFile(wxid: String): Path =
        accountFoldersDir / "${DataIds.accountFolders(wxid)}.json"

    // ── 日志 / 崩溃 / 状态 ───────────────────────────────────────────────────

    /** 运行日志目录（WeLogger 专用，按天轮转）。 */
    val logsDir: Path by lazy {
        (moduleData / LOGS_DIR).createDirsSafe()
    }

    /**
     * 崩溃日志目录：和 `logs/` 平级，单独一棵。
     *
     * 崩溃时日志子系统可能正处于半损坏状态（内存不足、写盘失败、进程将死），
     * 崩溃日志必须走最少的依赖独立落盘，不和运行日志共用轮转/清理逻辑。
     */
    val crashLogsDir: Path by lazy {
        (moduleData / CRASH_DIR).createDirsSafe()
    }

    /** 空标记目录：`n.flag`、`safe_mode.flag`、`v2` 迁移标记。 */
    val stateDir: Path by lazy { (moduleData / STATE_DIR).createDirsSafe() }

    /** 防检测标记（空文件）；native 侧按同一路径读取。 */
    val flagFile: Path by lazy { stateDir / FLAG_NAME }

    /** 安全模式标记（空文件）。 */
    val safeModeFlagFile: Path by lazy { stateDir / SAFE_MODE_FLAG_NAME }

    val downloads: Path by lazy {
        val target = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            .toPath() / PUBLIC_DIR
        target.createDirsSafe()
        migrateLegacyPublic(target)
        target
    }

    // ── 旧路径清理 ───────────────────────────────────────────────────────────

    /**
     * 把 `cache/wxastore` 整体搬到 `files/wxastore`。
     *
     * 迁移是逐项容错的（[mergeTree]）；只有确认源目录里已经没有任何文件时才删源目录，
     * 搬失败的文件留在原处，下次启动会再试——不能为了「不留两份」把用户数据删掉。
     */
    private fun moveOutOfCache(src: Path, dst: Path) {
        if (!Files.exists(src)) return
        val merged = runCatching {
            Files.createDirectories(dst)
            mergeTree(src, dst)
        }.isSuccess
        if (merged && !hasRegularFiles(src)) deleteTree(src)
    }

    private fun hasRegularFiles(path: Path): Boolean = runCatching {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@runCatching false
        Files.walk(path).use { stream -> stream.anyMatch { Files.isRegularFile(it) } }
    }.getOrDefault(true)

    /**
     * 历史上模块换过三次落盘位置：
     * 1. `Android/data/<host>/WCX/`（最早的数据根）
     * 2. `Android/data/<host>/cache/WCX/`（旧的临时缓存根）
     * 3. `Android/data/<host>/cache/.wcc/`（上一次合并后的路径）
     *
     * 每一处都先合并进新目录，再把旧目录整棵删除。只合并不删除等于白合并：
     * 旧目录还在磁盘上，检测逻辑照样能扫到。删除失败会在下次启动继续尝试。
     */
    private fun purgeLegacy(target: Path) {
        moveAndDelete(hostRoot / LEGACY_DATA_DIR, target)
        moveAndDelete(hostCacheRoot / LEGACY_DATA_DIR, target / TMP_DIR)
        moveAndDelete(hostCacheRoot / LEGACY_PREVIOUS_DIR, target)
        migrateLegacyFlag(target)
        runCatching { migrateLegacyPublic(downloads) }
        // 崩溃日志目录改名为 trace：旧 crashes 与 logs/crashes 都合并进来。
        // 旧的散落 diag.log 已并入运行日志，直接删除。
        runCatching {
            val rootCrashes = target / CRASH_DIR
            listOf(target / LEGACY_CRASH_DIR, target / "logs" / LEGACY_CRASH_DIR).forEach { legacy ->
                if (Files.exists(legacy)) {
                    Files.createDirectories(rootCrashes)
                    mergeTree(legacy, rootCrashes)
                    deleteTree(legacy)
                }
            }
            Files.deleteIfExists(target / "diag.log")
            // 日志文件名也去掉模块品牌：wcx-* → log-*，wcx-crash-* → crash-*。
            renamePrefix(target / "logs", "wcx-", "log-")
            renamePrefix(target / CRASH_DIR, "wcx-crash-", "crash-")
        }
    }

    private fun moveAndDelete(src: Path, dst: Path) {
        runCatching {
            if (!Files.exists(src)) return
            Files.createDirectories(dst)
            mergeTree(src, dst)
        }
        // 合并失败也删：能搬的已经搬走，剩下的都是缓存/日志副本，不能留在旧路径上。
        deleteTree(src)
    }

    /**
     * 旧 flag：优先搬到新目录；新目录已有同名标记时旧副本直接删掉。
     * 最后把空的 `zhiyou/` 目录也删掉。
     */
    private fun migrateLegacyFlag(target: Path) {
        runCatching {
            val legacyFlagDir = hostRoot / LEGACY_FLAG_DIR
            val newFlag = target / STATE_DIR / FLAG_NAME
            Files.createDirectories(newFlag.parent)
            LEGACY_FLAG_NAMES.forEach { name ->
                val legacyFlag = legacyFlagDir / name
                if (!Files.exists(legacyFlag)) return@forEach
                if (Files.exists(newFlag)) {
                    Files.deleteIfExists(legacyFlag)
                } else {
                    Files.move(legacyFlag, newFlag)
                }
            }
        }
        deleteTree(hostRoot / LEGACY_FLAG_DIR)
    }

    private fun migrateLegacyPublic(target: Path) {
        if (!publicMigrated.compareAndSet(false, true)) return
        val downloadRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            .toPath()
        LEGACY_PUBLIC_DIRS.forEach { legacyName ->
            val legacy = downloadRoot / legacyName
            runCatching {
                if (!Files.exists(legacy)) return@runCatching
                Files.createDirectories(target)
                mergeTree(legacy, target)
            }
            deleteTree(legacy)
        }
    }

    /** 目录内文件名换前缀；目标已存在同名文件时保留目标、删掉旧文件。 */
    private fun renamePrefix(dir: Path, oldPrefix: String, newPrefix: String) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.newDirectoryStream(dir).use { entries ->
                for (file in entries) {
                    val name = file.fileName?.toString() ?: continue
                    if (!name.startsWith(oldPrefix)) continue
                    val dest = dir.resolve(newPrefix + name.removePrefix(oldPrefix))
                    runCatching {
                        if (Files.exists(dest)) Files.deleteIfExists(file) else Files.move(file, dest)
                    }
                }
            }
        }
    }

    /** 递归合并：目标已有同名项的保留新数据、删掉旧副本；其余能搬就搬，搬不动就复制后删。 */
    private fun mergeTree(src: Path, dst: Path) {
        runCatching {
            Files.newDirectoryStream(src).use { entries ->
                for (child in entries) {
                    val name = child.fileName?.toString() ?: continue
                    val dest = dst.resolve(name)
                    runCatching {
                        if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) &&
                            !Files.isSymbolicLink(child)
                        ) {
                            Files.createDirectories(dest)
                            mergeTree(child, dest)
                        } else if (!Files.exists(dest)) {
                            runCatching { Files.move(child, dest) }.onFailure {
                                Files.copy(child, dest)
                                Files.deleteIfExists(child)
                            }
                        } else {
                            Files.deleteIfExists(child)
                        }
                    }
                }
            }
        }
    }

    /** 彻底删除一棵目录树；每一项独立容错，保证尽量清干净。 */
    private fun deleteTree(path: Path) {
        runCatching {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)) {
                Files.newDirectoryStream(path).use { entries ->
                    for (child in entries) deleteTree(child)
                }
            }
            Files.deleteIfExists(path)
        }
    }

    // ── v2 布局迁移 ──────────────────────────────────────────────────────────

    /**
     * 数据布局 v2 的一次性迁移（见 `notes/design/module-data-layout.md`）。
     *
     * - 只搬位置、改文件名，JSON 内容保持明文原样；
     * - 新文件已存在时保留新文件、删旧文件（新数据优先）；
     * - 面板/主题元数据 JSON 里记录的旧绝对路径同步改前缀（否则历史记录、标题、统计会失效）；
     * - 搬迁失败的旧文件/目录留在原处，且不写 `state/v2`，下次启动重试；
     * - 不调用 WeLogger：日志初始化本身要取 [moduleData]，在这里打日志会递归，
     *   所以只用 android.util.Log 的中性 tag。
     */
    private fun migrateLayoutV2(target: Path) {
        val marker = target / STATE_DIR / LAYOUT_MARKER
        if (Files.exists(marker)) return
        // 只在宿主主进程做（设计 §5）：push / appbrand / 模块 App 进程也会读 moduleData，
        // 多进程同时搬文件、清日志会互相踩；它们直接用新 getter 即可，等主进程迁移完。
        if (!isHostMainProcess()) return
        createLayoutDirs(target)

        var ok = true
        if (!migrateFlags(target)) ok = false
        if (!migrateDataFiles(target)) ok = false
        if (!migrateAccountFolders(target)) ok = false
        if (!migrateDataDirs(target)) ok = false
        if (!deleteLegacyCaches(target)) ok = false
        if (!purgeLegacyLogs(target)) ok = false

        if (!ok) {
            Log.w(MIGRATION_TAG, "layout v2 incomplete; old files kept, will retry")
            return
        }
        val marked = runCatching { Files.write(marker, ByteArray(0)) }.isSuccess
        if (marked) {
            Log.i(MIGRATION_TAG, "layout v2 ready")
        } else {
            Log.w(MIGRATION_TAG, "layout v2 marker not written; will retry")
        }
    }

    /**
     * 是否是宿主主进程（`/proc/self/cmdline` 等于宿主包名、不带 `:process` 后缀，且不是模块自己）。
     * 只读 `/proc/self/cmdline`，不走 [com.AARCNoa.zhiyou.utils.TargetProcesses]（其兜底会写日志，
     * 在迁移里调会递归）。
     */
    private fun isHostMainProcess(): Boolean = hostMainPackageOrNull() != null

    /** 宿主主进程的包名；非主进程 / 模块自己的进程 / 读不到时返回 null。 */
    private fun hostMainPackageOrNull(): String? = runCatching {
        val cmdline = java.io.File("/proc/self/cmdline").readBytes()
            .toString(Charsets.UTF_8)
            .trim('\u0000', '\n', '\r', ' ')
        cmdline.takeIf { it.isNotEmpty() && !it.contains(':') && it != PackageNames.MODULE }
    }.getOrNull()

    /** 先建好固定目录树；各 getter 也会按需创建，这里是让全新安装也直接得到完整布局。 */
    private fun createLayoutDirs(target: Path) {
        listOf(
            "$CACHE_DIR/$DEX_DIR",
            "$CACHE_DIR/$TMP_DIR",
            "$CACHE_DIR/$PANELS_DIR",
            "$CACHE_DIR/$MEDIA_DIR/$AVATAR_DIR",
            "$CACHE_DIR/$MEDIA_DIR/$VOICE_DIR",
            "$CACHE_DIR/$MEDIA_DIR/$MOMENTS_DIR",
            "$CACHE_DIR/$SNAP_DIR",
            "$CACHE_DIR/$SDK_DIR",
            "$DATA_DIR/$CF_DIR",
            "$DATA_DIR/$THEMES_DIR",
            "$DATA_DIR/$TAB_THEMES_DIR",
            "$DATA_DIR/$THEME_STORE_DIR",
            "$DATA_DIR/$ASSETS_DIR",
            "$DATA_DIR/$PANELS_DIR/sticker",
            "$DATA_DIR/$PANELS_DIR/voice",
            "$DATA_DIR/$MEDIA_DIR",
            LOGS_DIR,
            CRASH_DIR,
            STATE_DIR,
        ).forEach { (target / it).createDirsSafe() }
    }

    private fun migrateFlags(target: Path): Boolean {
        val stateDir = target / STATE_DIR
        var ok = true
        listOf(FLAG_NAME, SAFE_MODE_FLAG_NAME).forEach { name ->
            if (!moveFileVerified(target / name, stateDir / name)) {
                Log.w(MIGRATION_TAG, "flag move incomplete")
                ok = false
            }
        }
        // 旧防检测标记已废弃，不再使用也不搬进 state/，直接清掉，避免旧功能名留在磁盘上。
        LEGACY_FLAG_NAMES.forEach { name ->
            if (!deleteFileVerified(target / name)) {
                Log.w(MIGRATION_TAG, "legacy flag cleanup incomplete")
                ok = false
            }
        }
        return ok
    }

    private fun migrateDataFiles(target: Path): Boolean {
        var ok = true
        DataIds.LEGACY_ROOT_FILES.forEach { (oldName, id) ->
            val oldBase = target / oldName
            val newBase = target / DATA_DIR / "$id.json"
            if (!migrateFileWithSiblings(oldBase, newBase)) {
                Log.w(MIGRATION_TAG, "data file move incomplete")
                ok = false
            }
        }
        return ok
    }

    /** 按账号隔离的 `chat_folders_<wxid>.json`（含 `.bak` / `.tmp` 兄弟文件）批量迁移。 */
    private fun migrateAccountFolders(target: Path): Boolean {
        val cfDir = target / DATA_DIR / CF_DIR
        val wxids = linkedSetOf<String>()
        val scanned = runCatching {
            Files.newDirectoryStream(target).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName?.toString() ?: continue
                    if (!name.startsWith(LEGACY_ACCOUNT_FOLDERS_PREFIX)) continue
                    if (!Files.isRegularFile(entry)) continue
                    val rest = name.removePrefix(LEGACY_ACCOUNT_FOLDERS_PREFIX)
                    val wxid = when {
                        rest.endsWith(".json.bak") -> rest.removeSuffix(".json.bak")
                        rest.endsWith(".json.tmp") -> rest.removeSuffix(".json.tmp")
                        rest.endsWith(".json") -> rest.removeSuffix(".json")
                        else -> null
                    }
                    if (!wxid.isNullOrEmpty()) wxids += wxid
                }
            }
        }.isSuccess
        if (!scanned) {
            Log.w(MIGRATION_TAG, "account folder scan incomplete")
            return false
        }

        var ok = true
        wxids.forEach { wxid ->
            val oldBase = target / "$LEGACY_ACCOUNT_FOLDERS_PREFIX$wxid.json"
            val newBase = cfDir / "${DataIds.accountFolders(wxid)}.json"
            if (!migrateFileWithSiblings(oldBase, newBase)) {
                Log.w(MIGRATION_TAG, "account file move incomplete")
                ok = false
            }
        }
        return ok
    }

    private fun migrateDataDirs(target: Path): Boolean {
        var ok = true
        LEGACY_DATA_DIRS.forEach { (oldName, segments) ->
            val dest = segments.fold(target) { path, segment -> path / segment }
            val moved = moveDirVerified(target / oldName, dest)
            if (!moved) {
                Log.w(MIGRATION_TAG, "data dir move incomplete")
                ok = false
            }
            // 表情/语音面板的元数据（recents / .stats / .titles）里存的是绝对路径；
            // 整树搬家后把旧前缀改成新前缀，否则历史记录、标题、发送统计会全部对不上。
            if (moved && oldName in PATH_REWRITE_DIRS && !rewriteMovedDirPaths(target, oldName, dest)) {
                Log.w(MIGRATION_TAG, "panel metadata rewrite incomplete")
                ok = false
            }
        }
        val video = target / LEGACY_VIDEO_FILE
        val videoDest = target / DATA_DIR / MEDIA_DIR / "${DataIds.VIRTUAL_VOIP_VIDEO}.mp4"
        if (!moveFileVerified(video, videoDest)) {
            Log.w(MIGRATION_TAG, "video move incomplete")
            ok = false
        }
        return ok
    }

    /** 整树搬家后把元数据 JSON 中的旧绝对路径前缀改写成新前缀（只改字符串，不动 JSON 结构）。 */
    private fun rewriteMovedDirPaths(target: Path, oldName: String, newDir: Path): Boolean {
        if (!Files.exists(newDir)) return true
        val newPrefix = runCatching { newDir.toAbsolutePath().normalize().toString() }.getOrNull() ?: return false
        val oldPrefixes = listOf(
            target / oldName,
            hostCacheRoot / INTERNAL_DIR / oldName,
            hostRoot / LEGACY_DATA_DIR / oldName,
            hostCacheRoot / LEGACY_DATA_DIR / oldName,
            hostCacheRoot / LEGACY_PREVIOUS_DIR / oldName,
        ).mapNotNull { runCatching { it.toAbsolutePath().normalize().toString() }.getOrNull() }
            .filter { it != newPrefix }
        if (oldPrefixes.isEmpty()) return true

        var ok = true
        runCatching {
            val files = mutableListOf<Path>()
            Files.walk(newDir).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.fileName?.toString()?.endsWith(".json") == true }
                    .forEach { files.add(it) }
            }
            for (file in files) {
                if (!rewriteFilePrefixes(file, oldPrefixes, newPrefix)) ok = false
            }
        }.onFailure {
            Log.w(MIGRATION_TAG, "panel metadata scan incomplete")
            ok = false
        }
        return ok
    }

    private fun rewriteFilePrefixes(file: Path, oldPrefixes: List<String>, newPrefix: String): Boolean =
        runCatching {
            val text = String(Files.readAllBytes(file), Charsets.UTF_8)
            var updated = text
            for (oldPrefix in oldPrefixes) {
                if (updated.contains(oldPrefix)) updated = updated.replace(oldPrefix, newPrefix)
                // 兼容旧版用 org.json 写盘时把 `/` 转义成 `\/` 的 JSON。
                val escapedOld = oldPrefix.replace("/", "\\/")
                if (updated.contains(escapedOld)) {
                    updated = updated.replace(escapedOld, newPrefix.replace("/", "\\/"))
                }
            }
            if (updated == text) return@runCatching true
            val tmp = file.resolveSibling(file.fileName.toString() + ".v2tmp")
            try {
                Files.write(tmp, updated.toByteArray(Charsets.UTF_8))
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: Exception) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                runCatching { Files.deleteIfExists(tmp) }
            }
            true
        }.getOrElse {
            Log.w(MIGRATION_TAG, "panel metadata rewrite incomplete")
            false
        }

    /**
     * 旧缓存直接删：dex_cache、旧 tmp（含其中的 panels / 贴纸快照）、sdk_dump、旧根 media，
     * 早期版本的根 `panels` / `view-sticker-as-image`，以及宿主 cache 里的旧媒体缓存。
     */
    private fun deleteLegacyCaches(target: Path): Boolean {
        var ok = true
        listOf(
            target / LEGACY_DEX_CACHE_DIR,
            target / LEGACY_SDK_DUMP_DIR,
            target / MEDIA_DIR,
            target / LEGACY_ROOT_PANELS_DIR,
            target / LEGACY_SNAP_WRAPPER_DIR,
        ).forEach { path ->
            if (!deleteTreeVerified(path)) {
                Log.w(MIGRATION_TAG, "cache cleanup incomplete")
                ok = false
            }
        }
        // 旧 tmp 里的 `sched_*` 是「定时发送」附件，只搬走这些；其余临时文件直接删。
        // 搬完由 PrefsMaintenance 把 scheduled_messages 里的旧绝对路径改到 cache/tmp。
        val legacyTmp = target / LEGACY_TMP_DIR
        val schedOk = preserveScheduledMedia(legacyTmp, target / CACHE_DIR / TMP_DIR)
        if (!schedOk) {
            Log.w(MIGRATION_TAG, "scheduled media move incomplete")
            ok = false
        } else if (!deleteTreeVerified(legacyTmp)) {
            Log.w(MIGRATION_TAG, "cache cleanup incomplete")
            ok = false
        }

        val hostInternalCache = hostInternalCacheDir()
        val oldCacheDirs = buildList {
            add(hostCacheRoot / LEGACY_HOME_SIDE_PANEL_DIR)
            add(hostCacheRoot / LEGACY_FAVORITE_VOICE_DIR)
            add(hostCacheRoot / INTERNAL_DIR / MEDIA_DIR)
            if (hostInternalCache != null) {
                add(hostInternalCache / LEGACY_HOME_SIDE_PANEL_DIR)
                add(hostInternalCache / LEGACY_FAVORITE_VOICE_DIR)
                add(hostInternalCache / INTERNAL_DIR / MEDIA_DIR)
            }
        }
        if (hostInternalCache == null) {
            // 极早期（HostInfo 还没 init）也尽量拿到宿主缓存目录；实在拿不到就跳过这两处
            // 可再生缓存，不因此挡住用户数据迁移与旧日志清理。
            Log.w(MIGRATION_TAG, "host cache unavailable; internal cache dirs skipped")
        }
        oldCacheDirs.forEach { path ->
            if (!deleteTreeVerified(path)) {
                Log.w(MIGRATION_TAG, "host cache cleanup incomplete")
                ok = false
            }
        }
        // moveOutOfCache 已经把旧 `cache/wxastore` 的内容搬走；若里面只剩空目录（或只剩
        // 刚删掉的 media 缓存），把空壳也清掉。还有搬不动的文件时保留，交给下次启动重试。
        val legacyCacheRoot = hostCacheRoot / INTERNAL_DIR
        if (hasRegularFiles(legacyCacheRoot)) {
            Log.w(MIGRATION_TAG, "legacy cache root still has files; will retry")
            ok = false
        } else if (!deleteTreeVerified(legacyCacheRoot)) {
            Log.w(MIGRATION_TAG, "legacy cache root cleanup incomplete")
            ok = false
        }
        return ok
    }

    /** 把旧 `tmp/sched_*` 搬到 `cache/tmp`；失败时保留旧 tmp 以便下次重试。 */
    private fun preserveScheduledMedia(oldTmp: Path, newTmp: Path): Boolean {
        if (!Files.exists(oldTmp)) return true
        var ok = true
        runCatching {
            Files.newDirectoryStream(oldTmp).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName?.toString() ?: continue
                    if (!name.startsWith("sched_") || !Files.isRegularFile(entry)) continue
                    if (!moveFileVerified(entry, newTmp / name)) ok = false
                }
            }
        }.onFailure { ok = false }
        return ok
    }

    /**
     * 宿主内部 cacheDir（`/data/user/0/<host>/cache`）。
     *
     * [HostInfo] 还没初始化时退回到 `ActivityThread.currentApplication()`：极早期日志
     * 可能先于 `HostInfo.init` 触发迁移，拿不到这个目录就会漏清旧头像/语音缓存。
     */
    private fun hostInternalCacheDir(): Path? {
        val cacheDir = runCatching { HostInfo.application.cacheDir }.getOrNull()
            ?: runCatching {
                val app = Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentApplication")
                    .invoke(null) as? android.app.Application
                app?.cacheDir
            }.getOrNull()
        if (cacheDir != null) return runCatching { cacheDir.toPath() }.getOrNull()
        // 最后兜底：`/data/user/<userId>/<宿主包名>/cache`。进程是宿主主进程时 cmdline 就是包名。
        return runCatching {
            val pkg = hostMainPackageOrNull() ?: return@runCatching null
            val dataDir = Environment.getDataDirectory().toPath()
            val userDataDir = if (dataDir.fileName?.toString() == "data") {
                dataDir / "user" / (android.os.Process.myUid() / 100000).toString()
            } else {
                dataDir
            }
            userDataDir / pkg / "cache"
        }.getOrNull()
    }

    /** 旧日志/崩溃报告含明文 token，升级时一次性清空（目录保留，后续写新日志）。 */
    private fun purgeLegacyLogs(target: Path): Boolean {
        var ok = true
        listOf(target / LOGS_DIR, target / CRASH_DIR).forEach { dir ->
            if (!Files.exists(dir)) return@forEach
            runCatching {
                Files.newDirectoryStream(dir).use { entries ->
                    for (entry in entries) deleteTree(entry)
                }
            }.onFailure { Log.w(MIGRATION_TAG, "old log purge incomplete") }
            if (hasAnyEntry(dir)) {
                Log.w(MIGRATION_TAG, "old log purge incomplete")
                ok = false
            }
        }
        return ok
    }

    private fun hasAnyEntry(path: Path): Boolean = runCatching {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@runCatching false
        Files.newDirectoryStream(path).use { entries -> entries.iterator().hasNext() }
    }.getOrDefault(true)

    private fun deleteTreeVerified(path: Path): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        deleteTree(path)
        return !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    }

    /**
     * 迁移主文件及同源 `.bak` / `.tmp`：
     * - 新主文件已存在 → 旧主文件、旧备份都删除（新数据优先）；
     * - 否则主文件搬过去，`.bak` 一起搬过去（新备份已存在则删旧备份）；
     * - 旧 `.tmp` 是未完成写入的临时文件，直接丢弃，不搬进新目录。
     */
    private fun migrateFileWithSiblings(oldBase: Path, newBase: Path): Boolean {
        var ok = true
        val targetExisted = Files.exists(newBase)
        if (!moveFileVerified(oldBase, newBase)) ok = false

        val oldBackup = oldBase.resolveSibling(oldBase.fileName.toString() + ".bak")
        val newBackup = newBase.resolveSibling(newBase.fileName.toString() + ".bak")
        val backupOk = if (targetExisted || Files.exists(newBackup)) {
            deleteFileVerified(oldBackup)
        } else {
            moveFileVerified(oldBackup, newBackup)
        }
        if (!backupOk) ok = false

        val oldTmp = oldBase.resolveSibling(oldBase.fileName.toString() + ".tmp")
        if (!deleteFileVerified(oldTmp)) ok = false
        return ok
    }

    /** 搬文件：目标已存在则删旧；搬不动就复制、校验大小后再删旧；失败保留旧文件。 */
    private fun moveFileVerified(src: Path, dst: Path): Boolean {
        if (!Files.exists(src)) return true
        return runCatching {
            Files.createDirectories(dst.parent)
            if (Files.exists(dst)) {
                Files.deleteIfExists(src)
                return@runCatching !Files.exists(src)
            }
            try {
                Files.move(src, dst)
            } catch (_: Exception) {
                Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING)
                if (!Files.exists(dst) || Files.size(dst) != Files.size(src)) {
                    Files.deleteIfExists(dst)
                    return@runCatching false
                }
                Files.deleteIfExists(src)
            }
            Files.exists(dst) && !Files.exists(src)
        }.getOrDefault(false)
    }

    /** 搬目录树：合并进目标；只有源目录里确认没有剩余文件才删源，失败保留旧目录。 */
    private fun moveDirVerified(src: Path, dst: Path): Boolean {
        if (!Files.exists(src)) return true
        return runCatching {
            // 目标不存在/是空目录时优先整目录 rename，几万张表情也只是一个原子操作；
            // 目标已有内容才逐项合并（目标里的新数据优先）。
            if (!hasAnyEntry(dst)) {
                deleteTreeVerified(dst)
                try {
                    Files.move(src, dst)
                    return@runCatching Files.exists(dst) && !Files.exists(src)
                } catch (_: Exception) {
                    // 跨文件系统或不支持 rename：退回逐项搬。
                }
            }
            Files.createDirectories(dst)
            mergeTree(src, dst)
            if (hasRegularFiles(src)) {
                return@runCatching false
            }
            deleteTree(src)
            !Files.exists(src)
        }.getOrDefault(false)
    }

    private fun deleteFileVerified(path: Path): Boolean {
        if (!Files.exists(path)) return true
        return runCatching {
            Files.deleteIfExists(path)
            !Files.exists(path)
        }.getOrDefault(false)
    }
}
