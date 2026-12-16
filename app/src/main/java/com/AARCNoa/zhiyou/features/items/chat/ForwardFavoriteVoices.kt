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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.file.Path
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
                val voiceFile = resolveFavoriteVoiceFile(voiceInfo, RuntimeConfig.userDataDir)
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
                            val playable = withContext(Dispatchers.IO) { preparePlayableFavoriteVoice(ctx, source) }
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
                                        prepareSilkForSend(ctx, source).also { temp = it }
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

private val FAVORITE_VOICE_EXTENSIONS = setOf("silk", "amr", "opus", "mp3", "m4a", "aac", "wav", "ogg")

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

/**
 * 收藏项的 filePath 可能是旧路径/相对路径，也可能与本地缓存实际落盘位置不一致；
 * 按「原路径 → 缓存桶精确路径 → 缓存桶扫描」依次解析，避免播放缓存已生成却仍提示未缓存。
 */
private fun resolveFavoriteVoiceFile(
    voiceInfo: FavInfoProto.VoiceInfoProto,
    baseStorageDir: Path,
): File? {
    val rawPath = voiceInfo.filePath?.trim().orEmpty()
    if (rawPath.isNotEmpty()) {
        val raw = File(rawPath)
        val candidates = buildList {
            if (raw.isAbsolute) {
                add(raw)
            } else {
                add(baseStorageDir.resolve(rawPath).toFile())
                baseStorageDir.parent?.parent?.let { add(it.resolve(rawPath).toFile()) }
            }
        }
        candidates.firstOrNull { it.isFile && it.length() > 0L }?.let { return it }
    }

    val cacheName = voiceInfo.fileCacheName.trim().ifEmpty {
        rawPath.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
    }
    if (cacheName.isEmpty()) return null

    val favoriteDir = baseStorageDir.resolve("favorite").toFile()
    if (!favoriteDir.isDirectory) return null
    val preferredExt = voiceInfo.fileCacheType.trim().trimStart('.')
    val bucketDir = File(favoriteDir, (cacheName.hashCode() and 0xFF).toString())
    findFavoriteVoiceInDir(bucketDir, cacheName, preferredExt)?.let { return it }

    // 兼容不同版本可能使用过的桶算法：在 favorite 下的数字桶目录里按缓存名再找一次。
    return favoriteDir.listFiles()?.asSequence()
        ?.filter { it.isDirectory && it != bucketDir && it.name.all(Char::isDigit) }
        ?.mapNotNull { findFavoriteVoiceInDir(it, cacheName, preferredExt) }
        ?.firstOrNull()
}

private fun findFavoriteVoiceInDir(dir: File, cacheName: String, preferredExt: String): File? {
    if (!dir.isDirectory) return null
    val matches = dir.listFiles()?.filter { file ->
        file.isFile && file.length() > 0L && (
            file.name == cacheName ||
                (file.name.startsWith("$cacheName.") && file.extension.lowercase() in FAVORITE_VOICE_EXTENSIONS)
            )
    } ?: return null
    return matches.sortedWith(
        compareByDescending<File> { preferredExt.isNotEmpty() && it.extension.equals(preferredExt, true) }
            .thenByDescending { it.extension.equals("silk", true) }
            .thenByDescending { it.lastModified() }
    ).firstOrNull()
}

private fun preparePlayableFavoriteVoice(context: Context, source: File): File {
    if (!isSilkFile(source)) return source
    val dir = File(context.cacheDir, "favorite-voice").apply { mkdirs() }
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

private fun prepareSilkForSend(context: Context, source: File): File {
    val dir = File(context.cacheDir, "favorite-voice").apply { mkdirs() }
    val out = File(dir, "send-${UUID.randomUUID()}.silk")
    if (!AudioUtils.anyToSilk(source.absolutePath, out.absolutePath) || !out.isFile || out.length() <= 0L) {
        out.delete()
        error("语音转码失败")
    }
    return out
}
