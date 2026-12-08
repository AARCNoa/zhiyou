package com.AARCNoa.zhiyou.features.items.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import com.AARCNoa.zhiyou.ui.content.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.AARCNoa.zhiyou.activity.settings.ai.AiAvatar
import com.AARCNoa.zhiyou.activity.settings.ai.AiDangerButton
import com.AARCNoa.zhiyou.activity.settings.ai.AiDivider
import com.AARCNoa.zhiyou.activity.settings.ai.AiEmptyCard
import com.AARCNoa.zhiyou.activity.settings.ai.AiPrimaryButton
import com.AARCNoa.zhiyou.activity.settings.ai.AiSecondaryButton
import com.AARCNoa.zhiyou.activity.settings.ai.AiSwitchRow
import com.AARCNoa.zhiyou.activity.settings.ai.AiTextInput
import com.AARCNoa.zhiyou.activity.settings.ai.AiWheelColumn
import com.AARCNoa.zhiyou.activity.settings.ai.AiWheelDivider
import com.AARCNoa.zhiyou.features.items.chat.ScheduledMessage.MessageSegment
import com.AARCNoa.zhiyou.features.items.chat.ScheduledMessage.MessageType
import com.AARCNoa.zhiyou.features.items.chat.ScheduledMessage.ScheduleConfig
import com.AARCNoa.zhiyou.features.items.chat.ScheduledMessage.TalkerCandidate
import com.AARCNoa.zhiyou.ui.content.ScrimDialog
import com.AARCNoa.zhiyou.ui.icons.OutlinedIcons
import com.AARCNoa.zhiyou.ui.style.SoftCard
import com.AARCNoa.zhiyou.ui.style.WxPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

private const val PAGE_LIST = 0
private const val PAGE_EDITOR = 1
private const val PAGE_PICK_TALKER = 2
private const val PAGE_PICK_TIME = 3
private const val PAGE_ADD_SEGMENT = 4
private const val PAGE_SEGMENT_TEXT = 5

/**
 * 定时消息弹窗，与 AI 页同一套视觉。
 *
 * 列表 / 编辑 / 选对象 / 选时间 / 加消息段共用一个对话框，靠 [page] 切换
 * （不叠两层遮罩：叠了会变暗两遍，返回键也说不清该关哪一层）。
 */
@Composable
internal fun ScheduledMessageDialog(
    loadSchedules: () -> List<ScheduleConfig>,
    loadCandidates: () -> List<TalkerCandidate>,
    onDismiss: () -> Unit,
    onAdd: (ScheduleConfig) -> Unit,
    onUpdate: (ScheduleConfig) -> Unit,
    onDelete: (ScheduleConfig) -> Unit,
    onToggleEnabled: (ScheduleConfig, Boolean) -> Unit,
    onPickFile: (MessageType, (String) -> Unit) -> Unit,
) {
    // 覆盖层是独立的组合树，读不到调用方的后续更新，所以每次改动后自己重读。
    var schedules by remember { mutableStateOf(loadSchedules()) }
    fun save(block: () -> Unit) {
        block()
        schedules = loadSchedules()
    }
    var page by remember { mutableIntStateOf(PAGE_LIST) }
    var editingId by remember { mutableStateOf<String?>(null) }
    /** 编辑中草稿：对象 / 时间 / 是否重复 / 消息段。保存前不落盘。 */
    var draftTalker by remember { mutableStateOf("") }
    var draftName by remember { mutableStateOf("") }
    var draftHour by remember { mutableIntStateOf(9) }
    var draftMinute by remember { mutableIntStateOf(0) }
    var draftRepeat by remember { mutableStateOf(true) }
    var draftSegments by remember { mutableStateOf<List<MessageSegment>>(emptyList()) }
    /** 正在填写内容的消息段类型（文本 / 链接）。文件类消息段不走这里。 */
    var pendingTextType by remember { mutableStateOf<MessageType?>(null) }

    fun openEditor(schedule: ScheduleConfig?) {
        editingId = schedule?.id
        draftTalker = schedule?.talker.orEmpty()
        draftName = schedule?.talkerName.orEmpty()
        draftHour = schedule?.hour ?: 9
        draftMinute = schedule?.minute ?: 0
        draftRepeat = schedule?.repeatDaily ?: true
        draftSegments = schedule?.segments.orEmpty()
        page = PAGE_EDITOR
    }

    fun back() {
        when (page) {
            PAGE_LIST -> onDismiss()
            PAGE_PICK_TALKER, PAGE_PICK_TIME, PAGE_ADD_SEGMENT -> page = PAGE_EDITOR
            PAGE_SEGMENT_TEXT -> { pendingTextType = null; page = PAGE_EDITOR }
            else -> page = PAGE_LIST
        }
    }
    BackHandler { back() }

    val title = when (page) {
        PAGE_EDITOR -> if (editingId == null) "新建定时消息" else "编辑定时消息"
        PAGE_PICK_TALKER -> "选择发送对象"
        PAGE_PICK_TIME -> "发送时间"
        PAGE_ADD_SEGMENT -> "添加消息段"
        PAGE_SEGMENT_TEXT -> pendingTextType?.description ?: "消息内容"
        else -> "定时消息"
    }

    // 空状态时「还没有定时任务」放到标题同一行，页面里只留说明和新建按钮。
    val emptyList = page == PAGE_LIST && schedules.isEmpty()
    ScrimDialog(
        show = true,
        onDismissRequest = onDismiss,
        title = title,
        subtitle = if (emptyList) "还没有定时任务" else null,
    ) {
        Box(Modifier.heightIn(max = 560.dp)) {
            when (page) {
                PAGE_LIST -> ListPage(
                    schedules = schedules,
                    onToggleEnabled = { schedule, enabled -> save { onToggleEnabled(schedule, enabled) } },
                    onNew = { openEditor(null) },
                    onEdit = { openEditor(it) },
                )

                PAGE_EDITOR -> EditorPage(
                    talker = draftTalker,
                    talkerName = draftName,
                    hour = draftHour,
                    minute = draftMinute,
                    repeatDaily = draftRepeat,
                    segments = draftSegments,
                    showDelete = editingId != null,
                    onPickTalker = { page = PAGE_PICK_TALKER },
                    onPickTime = { page = PAGE_PICK_TIME },
                    onRepeatChange = { draftRepeat = it },
                    onAddSegment = { page = PAGE_ADD_SEGMENT },
                    onRemoveSegment = { draftSegments = draftSegments - it },
                    onPickFile = onPickFile,
                    onTextSegment = { type -> pendingTextType = type; page = PAGE_SEGMENT_TEXT },
                    onCancel = { page = PAGE_LIST },
                    onSave = {
                        val existing = schedules.firstOrNull { it.id == editingId }
                        save {
                        if (existing == null) {
                            onAdd(
                                ScheduleConfig(
                                    id = UUID.randomUUID().toString(),
                                    talker = draftTalker,
                                    talkerName = draftName,
                                    hour = draftHour,
                                    minute = draftMinute,
                                    repeatDaily = draftRepeat,
                                    segments = draftSegments,
                                )
                            )
                        } else {
                            // 已启用的任务重排闹钟（先撤再设）；只改属性不重排仍会按旧时间触发。
                            val updated = ScheduleConfig(
                                id = existing.id,
                                talker = draftTalker,
                                talkerName = draftName,
                                hour = draftHour,
                                minute = draftMinute,
                                repeatDaily = draftRepeat,
                                enabled = existing.enabled,
                                segments = draftSegments,
                            )
                            if (existing.enabled) {
                                onToggleEnabled(updated, true)
                            } else {
                                onUpdate(updated)
                            }
                        }
                        }
                        page = PAGE_LIST
                    },
                    onDelete = {
                        schedules.firstOrNull { it.id == editingId }?.let { deleted -> save { onDelete(deleted) } }
                        page = PAGE_LIST
                    },
                )

                PAGE_PICK_TALKER -> TalkerPickerPage(
                    loadCandidates = loadCandidates,
                    onPicked = { candidate ->
                        draftTalker = candidate.wxId
                        draftName = candidate.name
                        page = PAGE_EDITOR
                    },
                )

                PAGE_PICK_TIME -> TimePickerPage(
                    hour = draftHour,
                    minute = draftMinute,
                    onConfirm = { hour, minute ->
                        draftHour = hour
                        draftMinute = minute
                        page = PAGE_EDITOR
                    },
                )

                PAGE_ADD_SEGMENT -> SegmentTypePage(
                    onPickFile = onPickFile,
                    onPicked = { type, path ->
                        draftSegments = draftSegments + MessageSegment(type = type, filePath = path)
                        page = PAGE_EDITOR
                    },
                    onTextSegment = { type -> pendingTextType = type; page = PAGE_SEGMENT_TEXT },
                )

                PAGE_SEGMENT_TEXT -> {
                    val type = pendingTextType ?: MessageType.TEXT
                    SegmentTextPage(
                        type = type,
                        onConfirm = { text ->
                            draftSegments = draftSegments + MessageSegment(type = type, content = text)
                            pendingTextType = null
                            page = PAGE_EDITOR
                        },
                    )
                }
            }
        }
    }
}

/** 第 0 页：任务列表。 */
@Composable
private fun ListPage(
    schedules: List<ScheduleConfig>,
    onToggleEnabled: (ScheduleConfig, Boolean) -> Unit,
    onNew: () -> Unit,
    onEdit: (ScheduleConfig) -> Unit,
) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        // 标题由外层 ScrimDialog 提供，这里不再重复画一个。
        if (schedules.isEmpty()) {
            Text(
                text = "到设定时间，把消息段按顺序自动发给指定对象。",
                fontSize = 12.sp,
                color = WxPalette.textSecondary(),
                modifier = Modifier.padding(bottom = 14.dp),
            )
            AiPrimaryButton(text = "新建定时消息", onClick = onNew)
            return@Column
        }
        Spacer(Modifier.height(6.dp))
        schedules.forEachIndexed { index, schedule ->
            if (index > 0) AiDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onEdit(schedule) }
                    .padding(vertical = 10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AiAvatar(model = "", name = schedule.talkerName, size = 40)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = schedule.talkerName.ifBlank { schedule.talker },
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = WxPalette.textPrimary(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = timeLabel(schedule.hour, schedule.minute) +
                                if (schedule.repeatDaily) " · 每天" else " · 仅一次",
                            fontSize = 12.sp,
                            color = WxPalette.textSecondary(),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = schedule.enabled,
                        onCheckedChange = { onToggleEnabled(schedule, it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = WxPalette.Primary,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = WxPalette.textTertiary().copy(alpha = 0.5f),
                        ),
                    )
                }
                val summary = segmentsSummary(schedule.segments)
                if (summary.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = summary,
                        fontSize = 12.sp,
                        color = WxPalette.textSecondary(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 第 1 页：新建 / 编辑。 */
@Composable
private fun EditorPage(
    talker: String,
    talkerName: String,
    hour: Int,
    minute: Int,
    repeatDaily: Boolean,
    segments: List<MessageSegment>,
    showDelete: Boolean,
    onPickTalker: () -> Unit,
    onPickTime: () -> Unit,
    onRepeatChange: (Boolean) -> Unit,
    onAddSegment: () -> Unit,
    onRemoveSegment: (MessageSegment) -> Unit,
    onPickFile: (MessageType, (String) -> Unit) -> Unit,
    onTextSegment: (MessageType) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    var confirmDelete by remember { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        // 发送对象
        FieldLabel("发送对象")
        // 对话框本身已是一张卡，里面不再套卡：字段做成平铺的行，行间用分隔线。
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onPickTalker)
                .padding(vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AiAvatar(model = "", name = talkerName.ifBlank { "?" }, size = 36)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = talkerName.ifBlank { "点击选择" },
                        fontSize = 15.sp,
                        color = if (talker.isBlank()) WxPalette.textTertiary() else WxPalette.textPrimary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text("好友、群聊，或聊天列表里出现过的会话", fontSize = 11.sp, color = WxPalette.textTertiary())
                }
                Icon(
                    imageVector = OutlinedIcons.Chevron_right,
                    contentDescription = null,
                    tint = WxPalette.textTertiary(),
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // 发送时间
        AiDivider()
        FieldLabel("发送时间")
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onPickTime)
                .padding(vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = OutlinedIcons.Schedule,
                    contentDescription = null,
                    tint = WxPalette.Primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = timeLabel(hour, minute),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    color = WxPalette.textPrimary(),
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = OutlinedIcons.Chevron_right,
                    contentDescription = null,
                    tint = WxPalette.textTertiary(),
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // 消息段
        AiDivider()
        FieldLabel("消息段（按顺序发送）")
        Column(Modifier.fillMaxWidth()) {
            if (segments.isEmpty()) {
                Text(
                    "还没有消息段，先添加一条。",
                    fontSize = 13.sp,
                    color = WxPalette.textTertiary(),
                    modifier = Modifier.padding(14.dp),
                )
            }
            segments.forEachIndexed { index, segment ->
                if (index > 0) AiDivider(startPadding = 14.dp)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${index + 1}",
                        fontSize = 12.sp,
                        color = WxPalette.Primary,
                        modifier = Modifier.width(18.dp),
                    )
                    Icon(
                        imageVector = segment.type.icon(),
                        contentDescription = null,
                        tint = WxPalette.textSecondary(),
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = segment.summary(),
                        fontSize = 13.sp,
                        color = WxPalette.textPrimary(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = OutlinedIcons.Close,
                        contentDescription = "移除",
                        tint = WxPalette.textTertiary(),
                        modifier = Modifier
                            .size(22.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .clickable { onRemoveSegment(segment) }
                            .padding(3.dp),
                    )
                }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                AiSecondaryButton(text = "添加消息段", onClick = onAddSegment)
            }
        }

        AiSwitchRow(
            title = "每天重复",
            subtitle = if (repeatDaily) "关闭后到点只发一次" else "",
            checked = repeatDaily,
            onCheckedChange = onRepeatChange,
            showDivider = false,
        )

        val canSave = talker.isNotBlank() && segments.isNotEmpty()
        Spacer(Modifier.height(6.dp))
        AiPrimaryButton(text = "保存", onClick = onSave, enabled = canSave)
        AiSecondaryButton(text = "取消", onClick = onCancel, modifier = Modifier.padding(top = 8.dp))
        if (showDelete) {
            AiDangerButton(
                text = if (confirmDelete) "确认删除这条定时消息" else "删除",
                onClick = { if (confirmDelete) onDelete() else confirmDelete = true },
                modifier = Modifier.padding(top = 20.dp),
            )
        }
    }
}

/** 第 2 页：选择发送对象，可搜索。 */
@Composable
private fun TalkerPickerPage(
    loadCandidates: () -> List<TalkerCandidate>,
    onPicked: (TalkerCandidate) -> Unit,
) {
    var loading by remember { mutableStateOf(true) }
    var candidates by remember { mutableStateOf<List<TalkerCandidate>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        candidates = withContext(Dispatchers.IO) { runCatching(loadCandidates).getOrDefault(emptyList()) }
        loading = false
    }
    val filtered = remember(candidates, query) {
        val keyword = query.trim()
        if (keyword.isEmpty()) candidates
        else candidates.filter {
            it.name.contains(keyword, ignoreCase = true) ||
                it.sub.contains(keyword, ignoreCase = true) ||
                it.wxId.contains(keyword, ignoreCase = true)
        }
    }

    Column(Modifier.fillMaxWidth()) {
        SearchBox(query = query, onQueryChange = { query = it })
        Box(Modifier.fillMaxWidth().heightIn(max = 470.dp)) {
            when {
                loading -> CenterHint("读取联系人…")
                filtered.isEmpty() -> CenterHint(
                    if (candidates.isEmpty()) "没有读到联系人，请确认已登录微信后重试"
                    else "没有匹配的对象"
                )
                else -> LazyColumn(contentPadding = PaddingValues(bottom = 4.dp)) {
                    items(filtered, key = { it.wxId }) { candidate ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onPicked(candidate) }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AiAvatar(model = candidate.avatarUrl, name = candidate.name, size = 40)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = candidate.name,
                                    fontSize = 15.sp,
                                    color = WxPalette.textPrimary(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = candidate.sub.ifBlank { candidate.wxId },
                                    fontSize = 12.sp,
                                    color = WxPalette.textSecondary(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 第 3 页：发送时间，上午 / 下午 + 时 + 分三列滚轮。 */
@Composable
private fun TimePickerPage(
    hour: Int,
    minute: Int,
    onConfirm: (Int, Int) -> Unit,
) {
    // 滚轮第一位是「12」，之后 1..11，与系统闹钟一致。
    val hourLabels = remember { listOf("12") + (1..11).map { "%02d".format(it) } }
    val minuteLabels = remember { (0..59).map { "%02d".format(it) } }
    val periodLabels = remember { listOf("上午", "下午") }
    var pickedPeriod by remember { mutableIntStateOf(if (hour >= 12) 1 else 0) }
    var pickedHour by remember { mutableIntStateOf(hour % 12) }
    var pickedMinute by remember { mutableIntStateOf(minute) }
    val resultHour = (pickedPeriod * 12 + pickedHour) % 24

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(WxPalette.cardBackground())
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AiWheelColumn(
                items = periodLabels,
                selected = pickedPeriod,
                unit = "",
                modifier = Modifier.weight(1f),
            ) { pickedPeriod = it }
            AiWheelDivider()
            AiWheelColumn(
                items = hourLabels,
                selected = pickedHour,
                unit = "时",
                modifier = Modifier.weight(1f),
            ) { pickedHour = it }
            AiWheelDivider()
            AiWheelColumn(
                items = minuteLabels,
                selected = pickedMinute,
                unit = "分",
                modifier = Modifier.weight(1f),
            ) { pickedMinute = it }
        }
        Text(
            text = "每天 " + timeLabel(resultHour, pickedMinute),
            fontSize = 12.sp,
            color = WxPalette.textSecondary(),
            modifier = Modifier.padding(top = 6.dp, start = 2.dp),
        )
        Spacer(Modifier.height(6.dp))
        AiPrimaryButton(text = "确定", onClick = { onConfirm(resultHour, pickedMinute) })
    }
}

/** 第 4 页：添加消息段，先选类型。 */
@Composable
private fun SegmentTypePage(
    onPickFile: (MessageType, (String) -> Unit) -> Unit,
    onPicked: (MessageType, String) -> Unit,
    onTextSegment: (MessageType) -> Unit,
) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        MessageType.values().forEachIndexed { index, type ->
            if (index > 0) AiDivider(startPadding = 14.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        when (type) {
                            MessageType.TEXT, MessageType.LINK -> onTextSegment(type)
                            else -> onPickFile(type) { path -> onPicked(type, path) }
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = type.icon(),
                    contentDescription = null,
                    tint = WxPalette.Primary,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(14.dp))
                Text(text = type.description, fontSize = 15.sp, color = WxPalette.textPrimary())
            }
        }
    }
}

/** 第 5 页：填写文本 / 链接内容。 */
@Composable
private fun SegmentTextPage(
    type: MessageType,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        AiTextInput(
            value = text,
            onValueChange = { text = it },
            placeholder = if (type == MessageType.LINK) "粘贴链接或分享文案" else "输入要发送的文字",
            singleLine = false,
            minHeight = 160,
        )
        Spacer(Modifier.height(14.dp))
        AiPrimaryButton(text = "添加", onClick = { onConfirm(text.trim()) }, enabled = text.isNotBlank())
    }
}

// ---------- 小部件 ----------

@Composable
private fun FieldLabel(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        color = WxPalette.textSecondary(),
        modifier = Modifier.padding(start = 2.dp, top = 10.dp, bottom = 6.dp),
    )
}

@Composable
private fun CenterHint(text: String) {
    Box(Modifier.fillMaxWidth().padding(top = 40.dp), contentAlignment = Alignment.TopCenter) {
        Text(text, fontSize = 13.sp, color = WxPalette.textSecondary())
    }
}


@Composable
private fun SearchBox(query: String, onQueryChange: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(WxPalette.insetSurface())
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = OutlinedIcons.Search,
            contentDescription = null,
            tint = WxPalette.textTertiary(),
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text("搜索名称 / 微信号", fontSize = 14.sp, color = WxPalette.textTertiary())
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(fontSize = 14.sp, color = WxPalette.textPrimary()),
                cursorBrush = SolidColor(WxPalette.Primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun timeLabel(hour: Int, minute: Int): String = "%02d:%02d".format(hour, minute)

private fun segmentsSummary(segments: List<MessageSegment>): String {
    if (segments.isEmpty()) return ""
    return segments.joinToString("  |  ") { it.summary() }
}

private fun MessageSegment.summary(): String = when (type) {
    MessageType.TEXT -> "文本: ${content.take(20)}"
    MessageType.LINK -> "链接: ${content.take(20)}"
    MessageType.IMAGE -> "图片: ${filePath.substringAfterLast('/').take(20)}"
    MessageType.VOICE -> "语音: ${duration}ms"
    MessageType.VIDEO -> "视频: ${filePath.substringAfterLast('/').take(20)}"
    MessageType.FILE -> "文件: ${filePath.substringAfterLast('/').take(20)}"
}

private fun MessageType.icon(): ImageVector = when (this) {
    MessageType.TEXT -> OutlinedIcons.Edit
    MessageType.LINK -> OutlinedIcons.Send
    MessageType.IMAGE -> OutlinedIcons.Check_circle
    MessageType.VOICE -> OutlinedIcons.Mic
    MessageType.VIDEO -> OutlinedIcons.Videocam
    MessageType.FILE -> OutlinedIcons.Attach_file
}
