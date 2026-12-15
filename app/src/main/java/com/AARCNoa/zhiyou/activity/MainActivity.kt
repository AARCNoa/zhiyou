package com.AARCNoa.zhiyou.activity

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import com.AARCNoa.zhiyou.ui.content.TextField
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.topjohnwu.superuser.Shell
import com.AARCNoa.zhiyou.BuildConfig
import com.AARCNoa.zhiyou.constants.PackageNames
import com.AARCNoa.zhiyou.ui.content.Button
import com.AARCNoa.zhiyou.ui.content.DefaultColumn
import com.AARCNoa.zhiyou.ui.content.IconButton
import com.AARCNoa.zhiyou.ui.content.ScrimDropdownMenu
import com.AARCNoa.zhiyou.ui.content.ScrimMenuItem
import com.AARCNoa.zhiyou.ui.content.TextButton
import com.AARCNoa.zhiyou.ui.icons.FilledIcons
import com.AARCNoa.zhiyou.ui.icons.OutlinedIcons
import com.AARCNoa.zhiyou.ui.utils.GitHubIcon
import com.AARCNoa.zhiyou.ui.utils.theme.ThemeSettings
import com.AARCNoa.zhiyou.ui.utils.theme.darkScheme
import com.AARCNoa.zhiyou.ui.utils.theme.lightScheme
import com.AARCNoa.zhiyou.utils.android.getEnabled
import com.AARCNoa.zhiyou.utils.android.setEnabled
import com.AARCNoa.zhiyou.utils.android.showToast
import com.AARCNoa.zhiyou.ui.style.WxPalette
import com.AARCNoa.zhiyou.ui.style.cardSurface
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.draw.clip
import com.AARCNoa.zhiyou.ui.style.SoftDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    private val prefs by lazy { getPreferences(MODE_PRIVATE) }

    private var isLaunchingWeChat = false

    override fun onStop() {
        super.onStop()
        if (isLaunchingWeChat) {
            isLaunchingWeChat = false
            finishAndRemoveTask()
        }
    }

    /**
     * App 端主题：跟随「设置 → 界面 → 主题模式」。
     *
     * 原来默认值是 `isSystemInDarkTheme()`，于是 App 主页只认系统开关：用户在模块里选
     * 「深色模式」而系统仍是浅色时，主页卡片不会变深，而微信内的设置页已经变深 —— 两处观感不一致。
     */
    @Composable
    private fun ModuleTheme(
        darkTheme: Boolean = ThemeSettings.themeMode.resolve(),
        content: @Composable () -> Unit
    ) {
        val colorScheme = if (darkTheme) darkScheme else lightScheme
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = MotionScheme.expressive(),
        ) {
            content()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        Shell.getShell()

        setContent {
            ModuleTheme {
                AppContent()
            }
        }
    }

    @Composable
    private fun AppContent() {
        val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

        var showMenu by remember { mutableStateOf(false) }
        var showAboutDialog by remember { mutableStateOf(false) }
        var showHelpDialog by remember { mutableStateOf(false) }
        var showConfirmDeleteTinkerDialog by remember { mutableStateOf(false) }
        var showConfirmDeleteModuleDataDialog by remember { mutableStateOf(false) }
        var showNoRootDialog by remember { mutableStateOf(false) }
        var showModifyHostPkgNameDialog by remember { mutableStateOf(false) }
        /** 主页上任何一步动作失败都进这个弹窗：打开微信、root 脚本执行失败共用。 */
        var actionError by remember { mutableStateOf<String?>(null) }

        var isLauncherIconEnabled by remember {
            mutableStateOf(
                ComponentName(
                    this,
                    "${PackageNames.MODULE}.activity.MainActivityAlias"
                ).getEnabled(this)
            )
        }

        // 宿主包名：改完立即反映到「快捷操作」的副标题上，不用退出重进。
        var hostPkg by remember {
            mutableStateOf(prefs.getString("host_pkg_name", PackageNames.WECHAT)!!)
        }

        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .background(WxPalette.pageBackground()),
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    title = {
                        Column(horizontalAlignment = Alignment.Start) {
                            Text(
                                text = BuildConfig.BRAND,
                                fontSize = 28.sp,
                                color = WxPalette.textPrimary(),
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "微信增强模块 · ${BuildConfig.VERSION_NAME}",
                                fontSize = 12.sp,
                                color = WxPalette.textSecondary()
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(3.dp)
                            .copy(alpha = 0.9f),
                    ),
                    actions = {
                        // 与设置页下拉同一个外壳：全屏遮罩 + 锚定菜单。
                        ScrimDropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                            alignEnd = true,
                            anchor = {
                                IconButton(onClick = { showMenu = true }) {
                                    Icon(
                                        FilledIcons.More_vert,
                                        contentDescription = "Menu"
                                    )
                                }
                            },
                        ) {
                            ScrimMenuItem("帮助") {
                                showMenu = false
                                showHelpDialog = true
                            }
                            ScrimMenuItem("关于") {
                                showMenu = false
                                showAboutDialog = true
                            }
                        }
                    },
                    scrollBehavior = scrollBehavior
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .padding(innerPadding)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(top = 6.dp, start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // ① 快捷操作：只剩「打开模块设置」——强行停止并启动微信已移除，
                // 那一步会打断用户正在用的微信，收益远不如风险。
                SectionTitle("快捷操作")
                WhiteCard {
                    ListRow(
                        icon = OutlinedIcons.Settings,
                        title = "打开模块设置",
                        subtitle = "打开微信内的模块设置",
                        onClick = {
                            try {
                                startActivity(com.AARCNoa.zhiyou.utils.android.Intent {
                                    setClassName(hostPkg, "${PackageNames.WECHAT}.ui.LauncherUI")
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    putExtra(BuildConfig.TAG, "1")
                                })
                                isLaunchingWeChat = true
                            } catch (e: Exception) {
                                actionError = e.message ?: "无法打开微信 (包名: $hostPkg)"
                            }
                        }
                    )
                }

                // ② 模块管理：原来全藏在右上角三点菜单里，现在直接摆在主页。
                SectionTitle("模块管理")
                WhiteCard {
                    ListRow(
                        icon = OutlinedIcons.Build,
                        title = "修复模块加载",
                        subtitle = "清除微信热更新缓存，修复模块不加载",
                        onClick = { showConfirmDeleteTinkerDialog = true },
                    )
                    SoftDivider()
                    ListRow(
                        icon = OutlinedIcons.Delete,
                        title = "清除模块数据",
                        subtitle = "删除模块功能配置，用于解决闪退",
                        onClick = { showConfirmDeleteModuleDataDialog = true },
                    )
                    SoftDivider()
                    ListRow(
                        icon = if (isLauncherIconEnabled) {
                            OutlinedIcons.Visibility_off
                        } else {
                            OutlinedIcons.Visibility
                        },
                        title = if (isLauncherIconEnabled) "隐藏桌面图标" else "显示桌面图标",
                        // 主 Activity 声明了 xposed 的 MODULE_SETTINGS，桌面图标关掉后
                        // 仍能从框架管理器（LSPosed「模块设置」）回到这一页，不是单向门。
                        subtitle = "隐藏后仍可从框架管理器打开本页",
                        onClick = {
                            val componentName = ComponentName(
                                this@MainActivity,
                                "${PackageNames.MODULE}.activity.MainActivityAlias"
                            )
                            val newState = !isLauncherIconEnabled
                            componentName.setEnabled(this@MainActivity, newState)
                            isLauncherIconEnabled = newState
                        },
                    )
                    SoftDivider()
                    ListRow(
                        icon = OutlinedIcons.Edit,
                        title = "设置宿主包名",
                        subtitle = hostPkg,
                        onClick = { showModifyHostPkgNameDialog = true },
                    )
                }

                if (showModifyHostPkgNameDialog) {
                    var pkgName by remember { mutableStateOf(hostPkg) }

                    AlertDialog(
                        onDismissRequest = { showModifyHostPkgNameDialog = false },
                        title = { Text("设置宿主包名") },
                        text = {
                            DefaultColumn {
                                Text("控制模块首页「打开模块设置」打开的目标微信包名, 适用于通过修改包名而非多用户实现多微信共存的用户")

                                TextField(
                                    label = { Text("宿主包名 (默认为 com.tencent.mm)") },
                                    value = pkgName,
                                    onValueChange = { pkgName = it }
                                )
                            }

                        },
                        dismissButton = {
                            TextButton(onClick = {
                                showModifyHostPkgNameDialog = false
                            }) { Text("取消") }
                        },
                        confirmButton = {
                            Button(onClick = {
                                showModifyHostPkgNameDialog = false
                                prefs.edit {
                                    putString("host_pkg_name", pkgName)
                                }
                                hostPkg = pkgName
                            }) { Text("确定") }
                        })
                }

                if (showConfirmDeleteTinkerDialog) {
                    val paths = remember {
                        @Suppress("SdCardPath")
                        listOf(
                            "/data/data/${PackageNames.WECHAT}/tinker",
                            "/data/data/${PackageNames.WECHAT}/tinker_server",
                            "/data/data/${PackageNames.WECHAT}/tinker_temp",
                            "/data/user/0/${PackageNames.WECHAT}/tinker",
                            "/data/user/0/${PackageNames.WECHAT}/tinker_server",
                            "/data/user/0/${PackageNames.WECHAT}/tinker_temp",
                            "/data/user/999/${PackageNames.WECHAT}/tinker",
                            "/data/user/999/${PackageNames.WECHAT}/tinker_server",
                            "/data/user/999/${PackageNames.WECHAT}/tinker_temp"
                        )
                    }

                    AlertDialog(
                        onDismissRequest = { showConfirmDeleteTinkerDialog = false },
                        title = { Text("修复模块加载") },
                        text = {
                            Text(
                                "本操作将尝试修复微信热更新导致的模块不加载, 执行后请重启微信\n" +
                                        "将清空以下路径的内容, 并将其权限递归设置为 000 以阻止微信重读写, 请确认无误后再继续!\n${
                                            paths.joinToString("\n") { "- $it" }
                                        }"
                            )
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                showConfirmDeleteTinkerDialog = false
                            }) { Text("取消") }
                        },
                        confirmButton = {
                            Button(onClick = {
                                showConfirmDeleteTinkerDialog = false
                                if (!(Shell.isAppGrantedRoot() ?: false)) {
                                    showNoRootDialog = true
                                } else {
                                    // 8 个路径合成一段脚本、只起一次 su：原来是每路径一个 su（8 次授权握手），
                                    // 且不 waitFor、不读输出，su 被拒或 find/chmod 失败也照样 toast「操作成功」。
                                    lifecycleScope.launch {
                                        val outcome = runRootScript(wipeTinkerScript(paths))
                                        val error = outcome.error
                                        if (error == null) {
                                            showToast(
                                                this@MainActivity,
                                                if (outcome.handled > 0) {
                                                    "已清理 ${outcome.handled} 个热更新目录"
                                                } else {
                                                    "没有找到热更新目录，无需修复"
                                                },
                                            )
                                        } else {
                                            actionError = "修复模块加载失败：$error\n" +
                                                    "请确认已授予 Root 权限，重启微信后重试。"
                                        }
                                    }
                                }
                            }) { Text("确定") }
                        })
                }

                if (showConfirmDeleteModuleDataDialog) {
                    val paths = remember {
                        @Suppress("SdCardPath")
                        listOf(
                            "/data/data/${PackageNames.WECHAT}/files/mmkv/mm_prefs",
                            "/data/data/${PackageNames.WECHAT}/files/mmkv/mm_prefs.crc",
                            "/data/data/${PackageNames.WECHAT}/files/mmkv/wekit_prefs",
                            "/data/data/${PackageNames.WECHAT}/files/mmkv/wekit_prefs.crc",
                        )
                    }

                    AlertDialog(
                        onDismissRequest = { showConfirmDeleteModuleDataDialog = false },
                        title = { Text("清除模块数据") },
                        text = {
                            Text(
                                "本操作将删除模块的功能配置, 用于解决部分功能导致微信无限闪退, 删除后请重启微信\n将删除以下路径的文件, 请确认无误后再删除!\n${
                                    paths.joinToString("\n") { "- $it" }
                                }"
                            )
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                showConfirmDeleteModuleDataDialog = false
                            }) { Text("取消") }
                        },
                        confirmButton = {
                            Button(onClick = {
                                showConfirmDeleteModuleDataDialog = false
                                if (!(Shell.isAppGrantedRoot() ?: false)) {
                                    showNoRootDialog = true
                                } else {
                                    // if using Shell.cmd or su -c without -mm, the view of /data/user/0 is restricted
                                    lifecycleScope.launch {
                                        val outcome = runRootScript(wipeModuleDataScript(paths))
                                        val error = outcome.error
                                        if (error == null) {
                                            showToast(
                                                this@MainActivity,
                                                if (outcome.handled > 0) {
                                                    "已删除 ${outcome.handled} 个配置文件"
                                                } else {
                                                    "没有找到模块配置文件，可能已经清理过"
                                                },
                                            )
                                        } else {
                                            actionError = "清除模块数据失败：$error\n" +
                                                    "请确认已授予 Root 权限，重启微信后重试。"
                                        }
                                    }
                                }
                            }) { Text("确定") }
                        })
                }

                if (showNoRootDialog) {
                    AlertDialog(
                        onDismissRequest = { showNoRootDialog = false },
                        title = { Text("未授予 Root 权限") },
                        text = { Text("请授予 Root 权限以执行此操作") },
                        confirmButton = {
                            Button(onClick = {
                                showNoRootDialog = false
                            }) { Text("确定") }
                        })
                }

                actionError?.let { error ->
                    AlertDialog(
                        onDismissRequest = { actionError = null },
                        title = { Text("操作失败") },
                        text = { Text(error) },
                        confirmButton = {
                            Button(onClick = {
                                actionError = null
                            }) { Text("确定") }
                        })
                }

                SectionTitle("相关链接")
                WhiteCard {
                    ListRow(
                        icon = OutlinedIcons.Chat,
                        title = "交流群组",
                        subtitle = GROUP_URL.removePrefix("https://"),
                        onClick = {
                            runCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GROUP_URL)))
                            }
                        },
                    )
                    SoftDivider()
                    ListRow(
                        icon = GitHubIcon,
                        title = "项目地址",
                        subtitle = PROJECT_URL.removePrefix("https://"),
                        onClick = {
                            runCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PROJECT_URL)))
                            }
                        },
                    )
                }
            }

            if (showHelpDialog) {
                AlertDialog(
                    onDismissRequest = { showHelpDialog = false },
                    title = { Text(text = "帮助") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("模块入口", fontWeight = FontWeight.SemiBold)
                            Text("微信 → 我 → 设置 → ${BuildConfig.BRAND} 设置")
                            Text("功能开关、日志与设置都在这里；本应用只是启动器。", fontSize = 13.sp)
                            Text("备用入口", fontWeight = FontWeight.SemiBold)
                            Text("微信首页「＋」→ ${BuildConfig.BRAND}（需开启「首页右上角菜单」）", fontSize = 13.sp)
                            Text("找不到入口", fontWeight = FontWeight.SemiBold)
                            Text("确认框架已启用且作用域包含微信，重启后仍不出现可点「修复模块加载」。", fontSize = 13.sp)
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showHelpDialog = false }) {
                            Text("知道了")
                        }
                    },
                )
            }

            if (showAboutDialog) {
                AlertDialog(
                    onDismissRequest = { showAboutDialog = false },
                    title = { Text(text = "关于") },
                    text = {
                        Column {
                            Text("${BuildConfig.BRAND} 是一款基于 Xposed 的免费微信增强模块")
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("让 AI 帮你管理好友记忆、标签，总结群聊。")
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("版本: ${BuildConfig.VERSION_NAME}")
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showAboutDialog = false }) {
                            Text("确定")
                        }
                    },
                )
            }
        }
    }

    /** 分区标题：灰色小字裸排。 */
    @Composable
    private fun SectionTitle(text: String) {
        Text(
            text = text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = WxPalette.textSecondary(),
            modifier = Modifier.padding(start = 6.dp, top = 8.dp),
        )
    }

    /** 分组卡片容器：冷调玻璃底 + 渐变高光描边，与设置页/自检页同一套视觉。 */
    @Composable
    private fun WhiteCard(content: @Composable ColumnScope.() -> Unit) {
        val shape = RoundedCornerShape(WxPalette.CardRadius)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .cardSurface(shape),
            content = content,
        )
    }

    /** 卡片内一行：圆角图标 + 标题/副标题 + 右箭头。 */
    @Composable
    private fun ListRow(
        icon: ImageVector,
        title: String,
        subtitle: String? = null,
        onClick: () -> Unit,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(WxPalette.primarySoft()),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = WxPalette.Primary,
                    modifier = Modifier.size(19.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = WxPalette.textPrimary(),
                )
                if (!subtitle.isNullOrEmpty()) {
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        color = WxPalette.textSecondary(),
                    )
                }
            }
            Text(
                text = "\u203A",
                fontSize = 20.sp,
                color = WxPalette.textTertiary(),
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

private const val PROJECT_URL = "https://github.com/AARCNoa/zhiyou"
private const val GROUP_URL = "https://t.me/zhiyou9"

/** `su` 握手 + 脚本执行的总上限；超过基本是授权弹窗没点。 */
private const val ROOT_TIMEOUT_SECONDS = 20L

/** 失败回显截断长度：`find` 权限报错可能很长，全塞进弹窗反而看不清结论。 */
private const val ROOT_OUTPUT_LIMIT = 300

/** root 脚本的结果：成功时带上处理/跳过条数，失败时 `error` 是给用户看的原因。 */
private class RootOutcome(val handled: Int, val skipped: Int, val error: String?)

/**
 * 执行一段 root 脚本：**一次** su 调用，边读输出边等退出码。
 *
 * 两点必须保留/补齐：
 * - `-mm`：不带它时 su 落在独立挂载命名空间，`/data/user/0/...` 的视图受限（原「清除模块数据」注释）。
 * - 输出与退出码：原实现 `ProcessBuilder(...).start()` 之后不管进程，su 被拒、`find` 被 SELinux 拦、
 *   `chmod` 失败都照样 toast「操作成功」。
 */
private suspend fun runRootScript(script: String): RootOutcome = withContext(Dispatchers.IO) {
    val process = try {
        ProcessBuilder("su", "-mm", "-c", script).redirectErrorStream(true).start()
    } catch (e: Exception) {
        return@withContext RootOutcome(0, 0, "无法启动 su：${e.message ?: e.javaClass.simpleName}")
    }
    // 输出必须边跑边读：等进程结束再读，管道写满会互相卡死。
    val output = async { process.inputStream.bufferedReader().use { it.readText() } }
    if (!process.waitFor(ROOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        output.cancel()
        return@withContext RootOutcome(0, 0, "等待 su 超时（${ROOT_TIMEOUT_SECONDS}s），可能授权弹窗没有确认")
    }
    parseRootOutcome(runCatching { output.await() }.getOrDefault(""), process.exitValue())
}

/**
 * 解析脚本约定输出：`OK:<路径>` / `SKIP:<路径>` / `FAIL:<路径>` / `COUNT:<处理数>:<跳过数>`。
 *
 * 条数单独由 `COUNT` 行给：路径「不存在」与「根本没有权限看」在 shell 里都是 `[ -d ]` 假，
 * 只看退出码会漏报，把跳过数亮出来用户才知道这次是不是空操作。
 */
private fun parseRootOutcome(text: String, exitCode: Int): RootOutcome {
    var handled = 0
    var skipped = 0
    val failed = mutableListOf<String>()
    val noise = StringBuilder()
    text.lineSequence().forEach { raw ->
        val line = raw.trim()
        when {
            line.startsWith("OK:") -> handled++
            line.startsWith("SKIP:") -> skipped++
            line.startsWith("FAIL:") -> failed += line.removePrefix("FAIL:")
            line.startsWith("COUNT:") -> {
                val parts = line.removePrefix("COUNT:").split(":")
                handled = parts.getOrNull(0)?.toIntOrNull() ?: handled
                skipped = parts.getOrNull(1)?.toIntOrNull() ?: skipped
            }
            line.isNotEmpty() && noise.length < ROOT_OUTPUT_LIMIT ->
                noise.append(line).append(' ')
        }
    }
    if (exitCode == 0) return RootOutcome(handled, skipped, null)
    val detail = failed.take(3).joinToString("；") { "处理失败：$it" }
    val reason = detail.ifBlank { noise.toString().trim().take(ROOT_OUTPUT_LIMIT) }
    return RootOutcome(handled, skipped, "退出码 $exitCode：${reason.ifBlank { "su 无输出" }}")
}

/**
 * 「修复模块加载」脚本：清空 tinker 目录并把权限压成 000，阻止微信重写回热更新包。
 *
 * 9 个候选路径（`/data/data`、`/data/user/0`、`/data/user/999` × 3 个目录）合成一段脚本，
 * 一次 su 走完；不存在的路径记为 SKIP 而不是成功。
 *
 * `chmod 000` 不加 `-R`：目录已被 `find -mindepth 1` 清空，`-R` 会先把目录自身去掉 x 位，
 * 再递归读目录子项时必然 `Permission denied`（设备实测），旧写法每次都以非零码退出。
 */
private fun wipeTinkerScript(paths: List<String>): String = buildString {
    append("fail=0; handled=0; skipped=0\n")
    append("for p in")
    paths.forEach { append(" '").append(it).append('\'') }
    append("; do\n")
    append("  if [ ! -d \"\$p\" ]; then skipped=\$((skipped+1)); echo \"SKIP:\$p\"; continue; fi\n")
    append("  if find \"\$p\" -mindepth 1 -exec rm -rf {} + && chmod 000 \"\$p\"; then\n")
    append("    handled=\$((handled+1)); echo \"OK:\$p\"\n")
    append("  else\n")
    append("    fail=1; echo \"FAIL:\$p\"\n")
    append("  fi\n")
    append("done\n")
    append("echo \"COUNT:\$handled:\$skipped\"\n")
    append("exit \$fail\n")
}

/**
 * 「清除模块数据」脚本：删掉 mmkv 里的模块配置（含 .crc）。
 *
 * 同样一次 su 走完 4 个文件；文件本来就不存在时记 SKIP，不当成删除成功。
 */
private fun wipeModuleDataScript(paths: List<String>): String = buildString {
    append("fail=0; handled=0; skipped=0\n")
    append("for p in")
    paths.forEach { append(" '").append(it).append('\'') }
    append("; do\n")
    append("  if [ ! -e \"\$p\" ]; then skipped=\$((skipped+1)); echo \"SKIP:\$p\"; continue; fi\n")
    append("  if rm -f \"\$p\"; then\n")
    append("    handled=\$((handled+1)); echo \"OK:\$p\"\n")
    append("  else\n")
    append("    fail=1; echo \"FAIL:\$p\"\n")
    append("  fi\n")
    append("done\n")
    append("echo \"COUNT:\$handled:\$skipped\"\n")
    append("exit \$fail\n")
}
