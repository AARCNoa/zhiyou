package com.AARCNoa.zhiyou.utils.fs

import android.os.Environment
import com.AARCNoa.zhiyou.constants.PackageNames
import com.AARCNoa.zhiyou.utils.HostInfo
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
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
     */
    val moduleData: Path by lazy {
        val target = hostFilesRoot / INTERNAL_DIR
        target.createDirsSafe()
        moveOutOfCache(hostCacheRoot / INTERNAL_DIR, target)
        purgeLegacy(target)
        target
    }

    val codeCacheDir: Path by lazy {
        HostInfo.application.codeCacheDir.asPath
    }

    /** 模块数据根目录（Python 脚本等扩展数据挂在它下面）。 */
    val moduleRoot: Path by lazy { moduleData }

    /** 临时缓存并入同一目录树，避免再出现第二个顶层目录。 */
    val moduleCache: Path by lazy {
        (moduleData / "tmp").createDirsSafe()
    }

    val moduleAssets: Path by lazy {
        (moduleData / "assets").createDirsSafe()
    }

    /** 运行日志目录（WeLogger 专用，按天轮转）。 */
    val logsDir: Path by lazy {
        (moduleData / "logs").createDirsSafe()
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
        moveAndDelete(hostCacheRoot / LEGACY_DATA_DIR, target / "tmp")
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
            val newFlag = target / FLAG_NAME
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
}
