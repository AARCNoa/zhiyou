package com.AARCNoa.zhiyou.features.items.chat

import android.app.Activity
import android.content.Context
import android.media.MediaPlayer
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClass
import com.AARCNoa.zhiyou.features.api.core.WeMessageApi
import com.AARCNoa.zhiyou.features.api.net.models.protobuf.FavInfoProto
import com.AARCNoa.zhiyou.features.api.ui.WeCurrentConversationApi
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.ui.content.AlertDialogContent
import com.AARCNoa.zhiyou.ui.content.Button
import com.AARCNoa.zhiyou.ui.content.TextButton
import com.AARCNoa.zhiyou.ui.icons.OutlinedIcons
import com.AARCNoa.zhiyou.ui.utils.showComposeDialog
import com.AARCNoa.zhiyou.utils.AudioUtils
import com.AARCNoa.zhiyou.utils.RuntimeConfig
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.android.getTopMostActivity
import com.AARCNoa.zhiyou.utils.android.showToast
import com.AARCNoa.zhiyou.utils.coerceToInt
import com.AARCNoa.zhiyou.utils.fs.KnownPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

@Feature(name = "转发收藏语音", categories = ["聊天"], description = "在聊天菜单的「收藏」中允许转发语音")
object ForwardFavoriteVoices : SwitchFeature() {

    @OptIn(ExperimentalSerializationApi::class)
    override fun onEnable() {
        "com.tencent.mm.plugin.fav.ui.FavSelectUI".toClass().reflekt().firstMethod { name = "onItemClick" }.hookBefore {
            runCatching {
                val view = args[1] as? View ?: return@runCatching
                val tag = view.tag ?: return@runCatching

                val a = tag.reflekt().firstFieldOrNull { name = "a"; superclass() }?.get() ?: return@runCatching
                val type = a.reflekt().firstFieldOrNull { name = "field_type"; superclass() }?.get() as? Int ?: return@runCatching

                if (type != 3) return@runCatching

                val favPhoto = a.reflekt().firstFieldOrNull { name = "field_favProto"; superclass() }?.get() ?: return@runCatching
                val bytes = favPhoto.reflekt().firstMethodOrNull { name = "getData"; superclass() }?.invoke() as? ByteArray ?: return@runCatching

                val favInfo = ProtoBuf.decodeFromByteArray<FavInfoProto>(bytes)
                val voiceInfo = favInfo.voiceInfo

                val ctx = thisObject as Activity
                val voiceFile = resolveFavoriteVoiceFile(voiceInfo, RuntimeConfig.userDataDir, ctx)
                val fallbackDurationMs = voiceInfo.duration.toLong().takeIf { it in 100L..600_000L } ?: 0L

                showComposeDialog(ctx) {
                    val player = remember { MediaPlayer() }
                    var isPlaying by remember { mutableStateOf(false) }
                    var currentPositionMs by remember { mutableLongStateOf(0L) }
                    val totalDurationMs = remember {
                        voiceFile?.let { runCatching { AudioUtils.getDurationMs(it.absolutePath) }.getOrDefault(0L) }
                            ?.takeIf { it > 0L } ?: fallbackDurationMs
                    }
                    var prepared by remember { mutableStateOf(false) }
                    var prepareError by remember { mutableStateOf<String?>(null) }
                    val previewTemps = remember { mutableListOf<File>() }

                    LaunchedEffect(Unit) {
                        val source = voiceFile
                        if (source == null || !source.isFile || source.length() <= 0L) {
                            prepareError = "语音未缓存，请先在收藏中播放一次"
                            return@LaunchedEffect
                        }
                        runCatching {
                            // 微信收藏缓存是 SILK 格式，Android MediaPlayer 直接 prepare 会报
                            // "Prepare failed.: status=0x1"；试听前先转成 MP3。
                            val playable = withContext(Dispatchers.IO) { preparePlayableFavoriteVoice(source) }
                            if (playable.absolutePath != source.absolutePath) previewTemps += playable
                            player.setDataSource(playable.absolutePath)
                            player.prepare()
                            player.setOnCompletionListener {
                                isPlaying = false
                                currentPositionMs = totalDurationMs
                            }
                            prepared = true
                        }.onFailure {
                            prepareError = it.message ?: "音频加载失败"
                        }
                    }

                    DisposableEffect(Unit) {
                        onDispose {
                            runCatching { player.release() }
                            previewTemps.forEach { it.delete() }
                        }
                    }

                    LaunchedEffect(isPlaying) {
                        while (isPlaying && prepared) {
                            currentPositionMs = runCatching { player.currentPosition.toLong() }
                                .getOrDefault(currentPositionMs)
                            delay(200.milliseconds)
                        }
                    }

                    fun togglePlay() {
                        if (!prepared || prepareError != null) return
                        runCatching {
                            if (player.isPlaying) {
                                player.pause()
                                isPlaying = false
                            } else {
                                if (currentPositionMs >= totalDurationMs && totalDurationMs > 0) {
                                    player.seekTo(0)
                                    currentPositionMs = 0L
                                }
                                player.start()
                                isPlaying = true
                            }
                        }.onFailure {
                            showToast(ctx, it.message ?: "播放失败")
                        }
                    }

                    AlertDialogContent(
                        title = { Text("转发收藏语音") },
                        text = {
                            Column {
                                VoicePreviewBar(
                                    isPlaying = isPlaying,
                                    currentPositionMs = currentPositionMs,
                                    totalDurationMs = totalDurationMs,
                                    prepareError = prepareError,
                                    onTogglePlay = ::togglePlay,
                                )
                            }
                        },
                        dismissButton = {
                            TextButton(onDismiss) { Text("取消") }
                        },
                        confirmButton = {
                            Button({
                                val source = voiceFile
                                if (source == null || !source.isFile || source.length() <= 0L) {
                                    showToast(ctx, "语音未缓存，请先在收藏中播放一次")
                                    return@Button
                                }
                                val durationMs = if (FakeVoiceDuration.isActive) {
                                    FakeVoiceDuration.getFakeDurationMs().toInt()
                                } else {
                                    totalDurationMs.coerceToInt()
                                }
                                var temp: File? = null
                                val sendFile = runCatching {
                                    if (isDirectWechatVoice(source)) source else {
                                        prepareSilkForSend(source).also { temp = it }
                                    }
                                }.getOrNull()
                                if (sendFile == null) {
                                    showToast(ctx, "语音格式转换失败")
                                    return@Button
                                }
                                val sent = runCatching {
                                    WeMessageApi.sendVoice(WeCurrentConversationApi.value, sendFile.absolutePath, durationMs)
                                }.getOrDefault(false)
                                temp?.delete()
                                if (!sent) {
                                    showToast(ctx, "语音发送失败")
                                    return@Button
                                }
                                showToast(ctx, "已发送")
                                onDismiss()
                                getTopMostActivity()?.finish()
                            }) { Text("发送") }
                        })
                }

                try {
                    // 仅当原方法返回 void 时才设置 result = null
                    if (method is java.lang.reflect.Method) {
                        val returnType = (method as java.lang.reflect.Method).returnType
                        if (returnType == Void.TYPE) {
                            result = null
                        }
                    }
                } catch (e: Throwable) {
                    // 兜底异常捕获，防止单条 Hook 异常导致微信主线程崩溃
                }
            }.onFailure {
                WeLogger.e("ForwardFavoriteVoices", "onItemClick failed", it)
            }
        }
    }
}

@Composable
private fun VoicePreviewBar(
    isPlaying: Boolean,
    currentPositionMs: Long,
    totalDurationMs: Long,
    prepareError: String?,
    onTogglePlay: () -> Unit,
) {
    val progress = if (totalDurationMs > 0) min(1f, currentPositionMs.toFloat() / totalDurationMs.toFloat()) else 0f
    val surfaceColor = MaterialTheme.colorScheme.surfaceVariant

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(surfaceColor)
            .clickable(enabled = prepareError == null, onClick = onTogglePlay)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (isPlaying) OutlinedIcons.Pause else OutlinedIcons.Play_arrow,
            contentDescription = if (isPlaying) "暂停" else "播放",
            modifier = Modifier.size(28.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .height(4.dp)
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = formatDuration(currentPositionMs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = prepareError ?: formatDuration(totalDurationMs),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (prepareError != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

private val FAVORITE_VOICE_EXTENSIONS = setOf("silk", "amr", "opus", "speex", "mp3", "m4a", "aac", "wav", "ogg")

private fun headerContainsMagic(file: File, magic: String): Boolean {
    val bytes = ByteArray(32)
    val n = runCatching { FileInputStream(file).use { it.read(bytes) } }.getOrDefault(0)
    if (n <= 0) return false
    val text = String(bytes, 0, n, Charsets.ISO_8859_1)
    return text.startsWith(magic) || (text.length > 1 && text.substring(1).startsWith(magic))
}

private fun isSilkFile(file: File): Boolean = headerContainsMagic(file, "#!SILK_V3")

private fun isAmrFile(file: File): Boolean = headerContainsMagic(file, "#!AMR")

private fun isDirectWechatVoice(file: File): Boolean {
    val ext = file.extension.lowercase()
    return ext == "silk" || ext == "amr" || isSilkFile(file) || isAmrFile(file)
}

private fun md5Hex(text: String): String {
    val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/**
 * 收藏语音缓存的可能文件名：<dataId>、<dataId>.<fmt>、md5(md5+dataId)[.fmt]、<md5>[.fmt]。
 * 8.0.81 实测：缓存文件名基是 dataId（wire 20），扩展名是 dataFmt（wire 16）。
 */
private fun favoriteVoiceNames(voiceInfo: FavInfoProto.VoiceInfoProto): List<String> {
    val dataId = voiceInfo.fileCacheName.trim()
    val fmt = voiceInfo.fileCacheType.trim().trimStart('.')
    val md5 = voiceInfo.md5Checksum.trim().lowercase()
    val names = LinkedHashSet<String>()
    fun add(base: String) {
        if (base.isEmpty()) return
        names += base
        if (fmt.isNotEmpty()) names += "$base.$fmt"
    }
    add(dataId)
    if (md5.isNotEmpty() && dataId.isNotEmpty()) add(md5Hex(md5 + dataId))
    add(md5)
    return names.toList()
}

/**
 * 收藏根目录的候选。8.0.81 的根由 xg2.a3.F() 决定（RepairerConfig_FavRootSwitch 默认走 VFS），
 * VFS 会把账号目录映射到外部存储，所以内路 <dataDir>/MicroMsg/<hash>/favorite 常常是空的。
 * 先问微信自己拿，拿不到就把内路与外部几个 MicroMsg 目录都列上。
 */
private fun favoriteRootCandidates(baseStorageDir: Path, context: Context): List<File> {
    val roots = LinkedHashSet<File>()

    runCatching {
        val path = "xg2.a3".toClass().reflekt()
            .firstMethodOrNull { name = "F"; parameters() }
            ?.invoke(null) as? String
        if (!path.isNullOrBlank()) roots += File(path)
    }.onFailure { WeLogger.d("ForwardFavoriteVoices", "query favorite root failed: ${it.message}") }

    roots += baseStorageDir.resolve("favorite").toFile()

    val externalBases = LinkedHashSet<File>()
    runCatching {
        context.getExternalFilesDir(null)?.parentFile?.let { externalBases += File(it, "MicroMsg") }
    }
    externalBases += File("/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg")
    externalBases += File("/storage/emulated/0/tencent/MicroMsg")
    for (base in externalBases) {
        if (!base.isDirectory) continue
        base.listFiles()?.filter { it.isDirectory }?.forEach { account -> roots += File(account, "favorite") }
    }

    return roots.filter { it.isDirectory && it.canRead() }
}

private fun matchesFavoriteVoiceName(file: File, dataId: String, names: List<String>): Boolean {
    if (file.name in names) return true
    if (dataId.isEmpty()) return false
    return file.name.startsWith("$dataId.") && file.extension.lowercase() in FAVORITE_VOICE_EXTENSIONS
}

/**
 * 收藏项的 filePath 是「源路径」（聊天语音会被清理、收藏录音只对录音有效），不是缓存路径。
 * 播放后的缓存在 <favorite根>/<hash(dataId)&0xFF>/<dataId>.<fmt>，根目录还可能被映射到外部存储。
 * 按「源路径 → 精确桶路径 → 数字桶扫描 → favorite 子树按名扫」依次解析，
 * 避免播放过多次仍提示未缓存。
 */
private fun resolveFavoriteVoiceFile(
    voiceInfo: FavInfoProto.VoiceInfoProto,
    baseStorageDir: Path,
    context: Context,
): File? {
    val rawPath = voiceInfo.filePath?.trim().orEmpty()
    val dataId = voiceInfo.fileCacheName.trim()
    val size = voiceInfo.fileSize

    fun pick(files: List<File>): File? {
        val usable = files.filter { it.isFile && it.length() > 0L }
        if (usable.isEmpty()) return null
        if (size > 0L) usable.firstOrNull { it.length() == size }?.let { return it }
        return usable.first()
    }

    if (rawPath.isNotEmpty()) {
        val raw = File(rawPath)
        val candidates = if (raw.isAbsolute) listOf(raw) else listOfNotNull(
            baseStorageDir.resolve(rawPath).toFile(),
            baseStorageDir.parent?.resolve(rawPath)?.toFile(),
        )
        pick(candidates)?.let { return it }
    }

    val names = favoriteVoiceNames(voiceInfo)
    if (names.isEmpty()) return null
    val roots = favoriteRootCandidates(baseStorageDir, context)
    if (roots.isEmpty()) return null

    val bucket = dataId.ifEmpty { names.first().substringBefore('.') }.hashCode() and 0xFF

    for (root in roots) {
        // 1) 精确路径：<根>/<hash&0xFF>/<文件名>
        pick(names.map { File(root, "$bucket/$it") })?.let { return it }

        // 2) 桶算法可能有差异时，扫全部数字桶目录
        val buckets = root.listFiles()?.filter { it.isDirectory && it.name.all(Char::isDigit) }.orEmpty()
        for (dir in buckets) pick(names.map { File(dir, it) })?.let { return it }

        // 3) 兜底：按名字扫 favorite 子树（含 voice/ 这类非数字子目录），深度封顶避免进 music/web 深层
        val scanned = root.walkTopDown().maxDepth(2)
            .filter { it.isFile && it.length() > 0L && matchesFavoriteVoiceName(it, dataId, names) }
            .take(8)
            .toList()
        pick(scanned)?.let { return it }
    }
    return null
}

private fun preparePlayableFavoriteVoice(source: File): File {
    if (!isSilkFile(source)) return source
    val dir = KnownPaths.cacheMediaVoiceDir.toFile().apply { mkdirs() }
    val id = UUID.randomUUID().toString()
    val pcm = File(dir, "$id.pcm")
    val mp3 = File(dir, "$id.mp3")
    try {
        if (!AudioUtils.silkToPcm(source.absolutePath, pcm.absolutePath) || pcm.length() <= 0L) {
            error("语音解码失败")
        }
        if (!AudioUtils.pcmToMp3(pcm.absolutePath, mp3.absolutePath) || !mp3.isFile || mp3.length() <= 0L) {
            mp3.delete()
            error("语音转码失败")
        }
        return mp3
    } finally {
        pcm.delete()
    }
}

private fun prepareSilkForSend(source: File): File {
    val dir = KnownPaths.cacheMediaVoiceDir.toFile().apply { mkdirs() }
    val out = File(dir, "send-${UUID.randomUUID()}.silk")
    if (!AudioUtils.anyToSilk(source.absolutePath, out.absolutePath) || !out.isFile || out.length() <= 0L) {
        out.delete()
        error("语音转码失败")
    }
    return out
}
