package com.AARCNoa.zhiyou.features.items.chat

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import com.AARCNoa.zhiyou.activity.TransparentActivity
import com.AARCNoa.zhiyou.features.api.core.WeDatabaseApi
import com.AARCNoa.zhiyou.features.api.core.WeMessageApi
import com.AARCNoa.zhiyou.features.core.ClickableFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.OverlayFeature
import com.AARCNoa.zhiyou.utils.HostInfo
import com.AARCNoa.zhiyou.preferences.WePrefs.Companion.prefOption
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.android.showToast
import com.AARCNoa.zhiyou.utils.fs.KnownPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CancellationException
import kotlin.io.path.absolutePathString

@Feature(
    name = "定时发送消息",
    categories = ["聊天"],
    description = "在指定时间发送消息到群聊或私聊，支持每天重复或单次发送，支持多种消息类型"
)
object ScheduledMessage : ClickableFeature(), OverlayFeature {

    private const val TAG = "ScheduledMessage"
    private const val ALARM_ACTION = "com.AARCNoa.zhiyou.SCHEDULED_MESSAGE"
    private const val EXTRA_SCHEDULE_ID = "schedule_id"

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class MessageSegment(
        val type: MessageType,
        val content: String = "",
        val filePath: String = "",
        val duration: Int = 0
    ) : java.io.Serializable

    @Serializable
    data class ScheduleConfig(
        val id: String,
        val talker: String,
        val talkerName: String,
        // 下面四个是旧版「单条消息」存储字段，已由 [segments] 取代。
        // 还留在数据类里是为了读出老用户已存的旧任务；[migrateLegacySchedules] 会把它们转成消息段。
        val messageType: MessageType = MessageType.TEXT,
        val content: String = "",
        val filePath: String = "",
        val duration: Int = 0,
        val hour: Int = 9,
        val minute: Int = 0,
        val repeatDaily: Boolean = true,
        var enabled: Boolean = true,
        var nextSendTime: Long = 0,
        val segments: List<MessageSegment> = emptyList()
    ) : java.io.Serializable

    /** 选择发送对象时的一行。 */
    class TalkerCandidate(
        val wxId: String,
        val name: String,
        val sub: String,
        val avatarUrl: String,
    )

    enum class MessageType(val description: String) {
        TEXT("文本"),
        IMAGE("图片"),
        VOICE("语音"),
        VIDEO("视频"),
        FILE("文件"),
        LINK("链接")
    }

    private var schedules by prefOption("scheduled_messages", emptyList<ScheduleConfig>())
    private val activeAlarms = ConcurrentHashMap<String, PendingIntent>()
    private val timerJobs = ConcurrentHashMap<String, Job>()

    /**
     * 数据布局 v2 迁移：旧 `tmp/sched_*` 附件已搬到 `cache/tmp`，把偏好里记录的旧绝对路径
     * 同步改前缀；否则历史定时任务发送时会找不到附件。幂等、无网络/无 UI。
     */
    fun migrateLegacyAttachmentRoots(oldRoot: String, newRoot: String) {
        runCatching {
            val oldPrefix = oldRoot.trimEnd('/') + "/"
            val newPrefix = newRoot.trimEnd('/') + "/"
            fun fix(path: String): String =
                if (path.startsWith(oldPrefix)) newPrefix + path.removePrefix(oldPrefix) else path
            val current = schedules
            if (current.isEmpty()) return@runCatching
            val updated = current.map { cfg ->
                cfg.copy(
                    filePath = fix(cfg.filePath),
                    segments = cfg.segments.map { seg -> seg.copy(filePath = fix(seg.filePath)) },
                )
            }
            if (updated != current) schedules = updated
        }.onFailure { WeLogger.w(TAG, "migrate legacy attachment roots failed", it) }
    }

    /** 同一触发时刻只处理一次：进程内定时器与 AlarmManager 双源同刻触发时去重。 */
    private val firedSlots = ConcurrentHashMap<String, Boolean>()

    private lateinit var alarmReceiver: BroadcastReceiver

    override fun onEnable() {
        alarmReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val scheduleId = intent?.getStringExtra(EXTRA_SCHEDULE_ID) ?: return
                CoroutineScope(Dispatchers.IO).launch {
                    handleScheduleTrigger(scheduleId)
                }
            }
        }

        runCatching {
            val filter = IntentFilter(ALARM_ACTION)
            // Android 13+ 必须声明接收器导出标志，否则注册抛 SecurityException
            ContextCompat.registerReceiver(
                HostInfo.application,
                alarmReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure {
            WeLogger.e(TAG, "failed to register alarm receiver", it)
        }

        migrateLegacySchedules()

        runCatching {
            schedules.filter { it.enabled }.forEach { schedule ->
                scheduleAlarm(schedule)
            }
        }.onFailure {
            WeLogger.e(TAG, "failed to schedule alarms", it)
        }
    }

    override fun onDisable() {
        activeAlarms.values.forEach { it.cancel() }
        activeAlarms.clear()
        timerJobs.values.forEach { it.cancel() }
        timerJobs.clear()
        runCatching {
            HostInfo.application.unregisterReceiver(alarmReceiver)
        }.onFailure {
            WeLogger.e(TAG, "failed to unregister alarm receiver", it)
        }
    }

    private fun scheduleAlarm(schedule: ScheduleConfig, allowCatchUp: Boolean = true) {
        val context = HostInfo.application
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(ALARM_ACTION).apply {
            putExtra(EXTRA_SCHEDULE_ID, schedule.id)
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            schedule.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerTime =
            if (allowCatchUp) calculateNextTriggerTime(schedule) else calculateNextOccurrence(schedule)
        if (triggerTime <= 0) return
        schedule.nextSendTime = triggerTime
        updateSchedule(schedule)

        // 进程内定时器：只要微信进程存活就保证准点触发，不受系统闹钟权限/省电策略影响
        scheduleInProcess(schedule)

        runCatching {
            val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    alarmManager.canScheduleExactAlarms()
            if (exactAllowed) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    pendingIntent
                )
            } else {
                // 未授予精确闹钟权限：退化为不精确闹钟，系统会尽量在相近时间触发
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    pendingIntent
                )
            }

            activeAlarms[schedule.id] = pendingIntent
        }.onFailure {
            WeLogger.e(TAG, "failed to set exact alarm for schedule ${schedule.id}", it)
            // 最后兜底：精确闹钟被拒绝时再尝试一次不精确闹钟
            runCatching {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    pendingIntent
                )
                activeAlarms[schedule.id] = pendingIntent
            }.onFailure { e2 ->
                WeLogger.e(TAG, "fallback alarm also failed for ${schedule.id}", e2)
            }
        }
    }

    /**
     * 进程内准点定时器：微信进程存活时按 nextSendTime 用 delay 触发，
     * 与 AlarmManager 互为冗余（配合 handleScheduleTrigger 的时间守卫去重，不会重复发送）。
     */
    private fun scheduleInProcess(schedule: ScheduleConfig) {
        timerJobs.remove(schedule.id)?.cancel()
        val next = schedule.nextSendTime
        val delayMs = next - System.currentTimeMillis()
        if (delayMs <= 0) return
        val job = CoroutineScope(Dispatchers.IO).launch {
            try {
                delay(delayMs)
                handleScheduleTrigger(schedule.id)
            } catch (e: CancellationException) {
                // 任务被取消（停用/删除/重设闹钟）
            } catch (e: Throwable) {
                WeLogger.e(TAG, "in-process timer failed for ${schedule.id}", e)
            }
        }
        timerJobs[schedule.id] = job
    }

    private const val CATCH_UP_WINDOW_MS = 15 * 60 * 1000L
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    private fun todayTargetMillis(schedule: ScheduleConfig): Long =
        java.time.LocalDateTime.now()
            .with(LocalTime.of(schedule.hour, schedule.minute))
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    /**
     * 下一次触发时刻（仅用于启用/注册任务时，允许 15 分钟错过补发）：
     * 今天目标已过且在补发窗口内 → 立即补发；否则取 [calculateNextOccurrence]。
     */
    private fun calculateNextTriggerTime(schedule: ScheduleConfig): Long {
        val now = System.currentTimeMillis()
        val todayTarget = todayTargetMillis(schedule)
        if (todayTarget > now) return todayTarget
        if (!schedule.repeatDaily) return -1L
        // 错过不久（15分钟内）视为“上次未发”，立即补发一次
        return if (now - todayTarget < CATCH_UP_WINDOW_MS) now + 2000L
        else calculateNextOccurrence(schedule)
    }

    /**
     * 严格取下一次自然触发时刻：今天目标已过则取明天同一时间。
     * 发送完成后的重排必须走这里，绝不能再进补发窗口，
     * 否则每次发送后 2 秒又触发一次，形成无限重发循环。
     */
    private fun calculateNextOccurrence(schedule: ScheduleConfig): Long {
        if (!schedule.repeatDaily) return -1L
        val todayTarget = todayTargetMillis(schedule)
        return if (todayTarget > System.currentTimeMillis()) todayTarget
        else todayTarget + DAY_MS
    }

    private suspend fun handleScheduleTrigger(scheduleId: String) {
        val schedule = schedules.find { it.id == scheduleId } ?: return

        if (!schedule.enabled) return

        // 时间守卫：进程内定时器与闹钟可能先后触发，只允许到点后执行，避免重复发送
        val nowMs = System.currentTimeMillis()
        if (schedule.nextSendTime > 0 && nowMs < schedule.nextSendTime - 2000) {
            WeLogger.i(TAG, "trigger for ${schedule.id} fired too early, skipping (next=${schedule.nextSendTime}, now=$nowMs)")
            return
        }

        // 同刻占位去重：同一触发时刻（闹钟+进程内定时器双源）只处理一次
        val slot = schedule.nextSendTime
        if (firedSlots.putIfAbsent("${schedule.id}#$slot", true) != null) {
            WeLogger.i(TAG, "duplicate trigger for ${schedule.id} at slot $slot, skipping")
            return
        }
        WeLogger.i(TAG, "scheduled trigger fired for ${schedule.id} (next=${schedule.nextSendTime}, now=$nowMs)")

        val sent = try {
            schedule.segments.forEachIndexed { index, segment ->
                check(sendSegment(schedule.talker, segment)) { "消息段 ${segment.type} 发送失败" }
                if (index < schedule.segments.size - 1) {
                    delay(500)
                }
            }

            WeLogger.i(TAG, "scheduled message sent to ${schedule.talker}")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            WeLogger.e(TAG, "failed to send scheduled message", e)
            false
        }
        if (!sent) return

        if (schedule.repeatDaily) {
            // 仅在发送成功后推进并重排到下一个自然日，失败时保留原执行状态。
            scheduleAlarm(schedule, allowCatchUp = false)
        }
    }

    private fun sendSegment(talker: String, segment: MessageSegment): Boolean =
        when (segment.type) {
            MessageType.TEXT -> segment.content.isNotBlank() && WeMessageApi.sendText(talker, segment.content)
            MessageType.LINK -> segment.content.isNotBlank() && WeMessageApi.sendText(talker, segment.content)
            MessageType.IMAGE -> segment.filePath.isNotBlank() && WeMessageApi.sendImage(talker, segment.filePath)
            MessageType.VOICE -> segment.filePath.isNotBlank() && WeMessageApi.sendVoice(talker, segment.filePath, segment.duration)
            MessageType.VIDEO -> segment.filePath.isNotBlank() && WeMessageApi.sendVideo(talker, segment.filePath)
            MessageType.FILE -> {
                if (segment.filePath.isBlank()) false
                else {
                    val fileName = segment.filePath.substringAfterLast('/')
                    WeMessageApi.sendFile(talker, segment.filePath, fileName)
                }
            }
        }

    /** 旧版「单条消息」任务转成一段消息段；转换结果落盘后旧字段不再被读取。 */
    private fun migrateLegacySchedules() {
        val migrated = schedules.map { schedule ->
            if (schedule.segments.isNotEmpty() ||
                (schedule.content.isBlank() && schedule.filePath.isBlank())
            ) {
                schedule
            } else {
                schedule.copy(
                    segments = listOf(
                        MessageSegment(
                            type = schedule.messageType,
                            content = schedule.content,
                            filePath = schedule.filePath,
                            duration = schedule.duration
                        )
                    )
                )
            }
        }
        if (migrated != schedules) schedules = migrated
    }

    /**
     * 选择发送对象的候选：好友、群，再加上「会话列表里有、但既不是好友也不是群」的会话
     * （bot、企业微信联系人、公众号等）——只要聊过就能定时。
     */
    private fun loadTalkerCandidates(): List<TalkerCandidate> {
        val result = linkedMapOf<String, TalkerCandidate>()
        fun put(wxId: String, name: String, sub: String = "", avatarUrl: String = "") {
            if (wxId.isBlank()) return
            result.putIfAbsent(
                wxId,
                TalkerCandidate(
                    wxId = wxId,
                    name = name.ifBlank { wxId },
                    sub = sub,
                    avatarUrl = avatarUrl,
                )
            )
        }
        runCatching {
            WeDatabaseApi.getFriends().forEach { friend ->
                put(friend.wxId, friend.displayName, friend.customWxId, friend.avatarUrl)
            }
            WeDatabaseApi.getGroups().forEach { group ->
                put(group.wxId, group.displayName, "", group.avatarUrl)
            }
            WeDatabaseApi.executeQuery(
                """
                SELECT c.username, r.conRemark, r.nickname, i.reserved2 AS avatarUrl
                FROM rconversation c
                LEFT JOIN rcontact r ON r.username = c.username
                LEFT JOIN img_flag i ON i.username = c.username
                """.trimIndent()
            ).forEach { row ->
                val remark = row["conRemark"]?.toString().orEmpty()
                val nickname = row["nickname"]?.toString().orEmpty()
                put(
                    row["username"]?.toString().orEmpty(),
                    remark.ifBlank { nickname },
                    if (remark.isNotBlank() && nickname.isNotBlank()) nickname else "",
                    row["avatarUrl"]?.toString().orEmpty(),
                )
            }
        }.onFailure {
            WeLogger.e(TAG, "failed to load talker candidates", it)
        }
        return result.values.toList()
    }

    private fun cancelAlarm(schedule: ScheduleConfig) {
        timerJobs.remove(schedule.id)?.cancel()
        val pi = activeAlarms.remove(schedule.id) ?: return
        pi.cancel()
        runCatching {
            val am = HostInfo.application.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pi)
        }.onFailure { WeLogger.w(TAG, "cancel alarm failed for ${schedule.id}", it) }
    }

    private fun addSchedule(schedule: ScheduleConfig) {
        schedules = schedules + schedule
        if (schedule.enabled) {
            scheduleAlarm(schedule)
        }
    }

    private fun updateSchedule(schedule: ScheduleConfig) {
        schedules = schedules.map { if (it.id == schedule.id) schedule else it }
    }

    private fun deleteSchedule(schedule: ScheduleConfig) {
        cancelAlarm(schedule)
        schedules = schedules.filter { it.id != schedule.id }
    }
    /**
     * 通过 TransparentActivity 拉起系统文件选择器，把选中的 Uri 内容拷贝到 moduleCache
     * 并把本地路径回调给调用方。IMAGE/VIDEO 走 PickVisualMedia，VOICE/FILE 走 OpenDocument。
     */
    fun pickMediaFile(
        type: MessageType,
        onPicked: (String) -> Unit
    ) {
        TransparentActivity.launch(HostInfo.application) {
            if (type == MessageType.IMAGE || type == MessageType.VIDEO) {
                val launcher = registerForActivityResult(
                    ActivityResultContracts.PickVisualMedia()
                ) { uri ->
                    finish()
                    if (uri == null) return@registerForActivityResult
                    featureLaunch {
                        copyUriToCache(uri, type)?.let { path ->
                            withContext(Dispatchers.Main) { onPicked(path) }
                        }
                    }
                }
                val visualMediaType = if (type == MessageType.IMAGE) {
                    ActivityResultContracts.PickVisualMedia.ImageOnly
                } else {
                    ActivityResultContracts.PickVisualMedia.VideoOnly
                }
                launcher.launch(PickVisualMediaRequest(visualMediaType))
            } else {
                val mimeTypes = when (type) {
                    MessageType.VOICE -> arrayOf("audio/*")
                    MessageType.FILE -> arrayOf("*/*")
                    else -> arrayOf("*/*")
                }
                val launcher = registerForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    finish()
                    if (uri == null) return@registerForActivityResult
                    featureLaunch {
                        copyUriToCache(uri, type)?.let { path ->
                            withContext(Dispatchers.Main) { onPicked(path) }
                        }
                    }
                }
                launcher.launch(mimeTypes)
            }
        }
    }

    private fun FragmentActivity.copyUriToCache(uri: Uri, type: MessageType): String? {
        return try {
            val resolver = contentResolver
            val displayName = resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: "picked_${System.currentTimeMillis()}"
            val safeName = displayName.ifBlank { "picked_${System.currentTimeMillis()}" }
            val destFile = KnownPaths.moduleCache.resolve("sched_${System.currentTimeMillis()}_$safeName")
            resolver.openInputStream(uri)?.use { input ->
                Files.copy(input, destFile, StandardCopyOption.REPLACE_EXISTING)
            } ?: run {
                WeLogger.e(TAG, "copyUriToCache: openInputStream returned null for $uri")
                return null
            }
            WeLogger.i(TAG, "picked media file cached: ${destFile.absolutePathString()}")
            destFile.absolutePathString()
        } catch (e: Exception) {
            WeLogger.e(TAG, "copyUriToCache failed for type=$type uri=$uri", e)
            null
        }
    }

    override fun onClick(context: ComponentActivity) {
        // 配置界面走 [Overlay]；这里是 ClickableFeature 的占位，不会被点到。
    }

    @Composable
    override fun Overlay(onDismiss: () -> Unit) {
        ScheduledMessageDialog(
            loadSchedules = { schedules },
            loadCandidates = ::loadTalkerCandidates,
            onDismiss = onDismiss,
            onAdd = ::addSchedule,
            onUpdate = ::updateSchedule,
            onDelete = ::deleteSchedule,
            onToggleEnabled = { schedule, enabled ->
                if (enabled) {
                    schedule.enabled = true
                    updateSchedule(schedule)
                    // scheduleAlarm 会自己算下一次触发时刻并写回 nextSendTime。
                    scheduleAlarm(schedule)
                } else {
                    cancelAlarm(schedule)
                    schedule.enabled = false
                    updateSchedule(schedule)
                }
            },
            onPickFile = ::pickMediaFile,
        )
    }
}
