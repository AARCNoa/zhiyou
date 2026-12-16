package com.AARCNoa.zhiyou.features.items.beautify

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.AARCNoa.zhiyou.BuildConfig
import com.AARCNoa.zhiyou.features.api.ui.WeChatMessageViewApi
import com.AARCNoa.zhiyou.features.core.ClickableFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.preferences.WePrefs.Companion.prefOption
import com.AARCNoa.zhiyou.ui.content.AlertDialogContent
import com.AARCNoa.zhiyou.ui.content.Button
import com.AARCNoa.zhiyou.ui.content.DefaultColumn
import com.AARCNoa.zhiyou.ui.content.TextButton
import com.AARCNoa.zhiyou.ui.utils.showComposeDialog
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.android.showToast
import com.AARCNoa.zhiyou.utils.fs.KnownPaths
import com.AARCNoa.zhiyou.utils.fs.createDirsSafe
import dev.ujhhgtg.reflekt.reflekt
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.WeakHashMap
import kotlin.io.path.absolutePathString
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * 主题商店：
 * - 入口：wcx 设置 → 设置 → 微信主题 → 主题商城
 * - 六款内置主题：Hello Kitty（花朵气泡）/ 小熊（miko 小狗边框气泡）/ 线条小狗（加油鸭鸭气泡）/
 *   吉伊卡哇（花朵气泡）/ 美食小狗（面包🍞气泡）/ 小兔子（猫咪气泡）
 * - 壁纸只作用于五个页面：消息主页、通讯录、发现、我、聊天背景。
 *   四个 Tab 的壁纸放在各自页容器的最底层（页面背景），聊天页写入微信自己的聊天背景 View，
 *   壁纸始终位于内容下方，不遮挡控件。
 * - 四个 Tab 内的中性底衬（白/灰/黑）在原 Drawable 上压 alpha，彩色背景、文字与图片不动；
 *   整页大小的灰底直接全透明；聊天页内部不处理，其它页面不接管。
 * - 气泡按「自定义消息气泡」的方式应用：主题气泡写入 <模块数据>/assets/left_bubble.9.png（对方）
 *   与 right_bubble.9.png（自己），9-patch 黑边解析为 NinePatchDrawable，同时开启该功能开关
 * - 界面透明度 5%~100% 滑杆调节（只改控件底衬，壁纸/文字/图片不透明，即时生效）
 * - 恢复默认主题：还原壁纸层/页面原背景/聊天背景与应用主题前的气泡
 * - 素材内置在模块 APK assets/theme_store/（壁纸 + 每主题 left/right 气泡）
 */
@Feature(
    name = "主题商城",
    categories = ["界面美化"],
    description = "六款卡通主题一键应用：消息主页、通讯录、发现、我、聊天背景五页壁纸 + 对应主题气泡，支持透明度调节与恢复默认主题"
)
object ThemeStore : ClickableFeature() {

    private const val TAG = "ThemeStore"
    /**
     * 控件底衬的不透明度：透明度滑杆越高，底衬越透明、壁纸越明显。
     * 只作用于背景，不影响文字/图片本身。
     */
    private fun backgroundAlpha(): Int =
        255 - (overlayOpacityPct.coerceIn(5, 100) * 255 / 100)
    private const val CHAT_BG_VIEW_CLASS = "com.tencent.mm.ui.chatting.ChattingImageBGView"
    private const val BOUNCE_VIEW_CLASS = "com.tencent.mm.ui.widget.pulldown.WeUIBounceViewV2"
    private val BOUNCE_COLOR_SETTERS = arrayOf(
        "setBgColor",
        "setStart2EndBgColor",
        "setEnd2StartBgColor",
        "setStart2EndBgColorByActionBar",
        "setEnd2StartBgColorByNavigationBar",
    )
    private val BOUNCE_DRAWABLE_SETTERS = arrayOf(
        "setBg", "setStart2EndBg", "setEnd2StartBg",
        "setMStart2EndBg", "setMEnd2StartBg",
        "setMStart2EndBgByActionBar", "setMEnd2StartBgByNavigationBar",
    )
    private const val LAUNCHER_UI_CLASS = "com.tencent.mm.ui.LauncherUI"
    private const val CHATTING_UI_CLASS = "com.tencent.mm.ui.chatting.ChattingUI"
    /** 最近页（下拉小程序/最近使用）的半透明深灰遮罩：白字需要底衬，同时仍能透出主题壁纸。 */
    private const val RECENT_SCRIM_COLOR = 0xCC262626.toInt()
    private const val LEFT_BUBBLE_FILE = "left_bubble.9.png"   // 对方
    private const val RIGHT_BUBBLE_FILE = "right_bubble.9.png" // 自己
    private const val CUSTOM_BUBBLES_PREF_KEY = "自定义消息气泡"
    /** 应用主题前用户没有自定义气泡的标记：恢复默认时据此删除主题气泡。 */
    private const val NO_BUBBLE_MARKER = "no_existing_bubbles"

    // ══════════════════════════════════════════════════════════
    // 持久化
    // ══════════════════════════════════════════════════════════
    private var activeThemeId by prefOption("theme_store_active_id", "")
    private var overlayOpacityPct by prefOption("theme_store_overlay_opacity", 40)

    // ══════════════════════════════════════════════════════════
    // 壁纸层 / 页面背景状态（都在主线程读写）
    // ══════════════════════════════════════════════════════════
    /** Tab 页容器 -> 铺在页面背景上的壁纸 Drawable。 */
    private val tabWallpapers = WeakHashMap<ViewGroup, Drawable>()

    /** Tab 页当前壁纸路径（换主题时据此重建 Drawable）。 */
    private val tabWallpaperPaths = WeakHashMap<ViewGroup, String?>()

    /** Tab 页原本的背景（恢复默认时还原）。 */
    private val pageOriginalBackgrounds = WeakHashMap<ViewGroup, Drawable?>()

    /** 当前已经被调成半透明的 Drawable（同一个 Drawable 不重复处理）。 */
    private val appliedBackgrounds = WeakHashMap<View, Drawable>()

    /** 必须保持全透明（alpha=0）的底衬，滑杆刷新时不能被重新压回半透明。 */
    private val zeroedBackgrounds = WeakHashMap<Drawable, Boolean>()

    /** View 背景 Drawable 的原始 alpha（恢复默认时还原）。 */
    private val originalBgAlpha = WeakHashMap<View, Int>()
    private val originalImageAlpha = WeakHashMap<ImageView, Int>()

    /** ListView 分割线/缓存色原值（恢复默认时还原）。 */
    private val originalDividers = WeakHashMap<ListView, DividerBackup>()
    private val originalCacheHints = WeakHashMap<ListView, Int>()

    /** RecyclerView ItemDecoration 里被隐藏的分割线 Drawable 原 alpha。 */
    private val originalDecorationAlpha = WeakHashMap<Drawable, Int>()

    private val recentPreDrawVto = WeakHashMap<View, ViewTreeObserver>()
    private val recentVisibleState = WeakHashMap<View, Boolean>()
    /** 已经挂过展开监听的最近页宿主；避免每次 resume 重复添加。 */
    private val recentWatchedHosts = WeakHashMap<View, Boolean>()
    private val tabPagers = WeakHashMap<Activity, ViewGroup>()

    /**
     * 最近页底衬：页面背景固定为「壁纸 + 灰层」LayerDrawable，灰层 alpha 随下拉位置 0..0xCC 变化。
     * 最近页内容自身透明，灰层在壁纸之上、内容之下，不切 background 对象，展开/收起不闪。
     */
    private var recentScrimAlpha = 0
    private val dimTabWallpapers = WeakHashMap<ViewGroup, Drawable>()
    private val scrimDrawables = WeakHashMap<ViewGroup, ColorDrawable>()
    /** 关闭主题恢复原背景时，临时绕过「页面背景必须保持壁纸」的拦截。 */
    private var bypassPageBackgroundGuard = false
    /** 「壁纸 + 灰」层：必须绕过透明化 hook，否则会被压成 backgroundAlpha()（滑杆拉满时直接变 0）。 */
    private val scrimLayers = WeakHashMap<Drawable, Boolean>()
    private val recentLoc = IntArray(2)
    /** FrostedContentView.setFrostedEnabled(boolean)：缓存 Method，避免每次布局/扫描都反射查找。 */
    private val setFrostedEnabledMethod: java.lang.reflect.Method? by lazy {
        val app = HostApplication
        if (app == null) {
            null
        } else {
            runCatching {
                Class.forName("com.tencent.mm.ui.FrostedContentView", false, app.classLoader)
                    .getMethod("setFrostedEnabled", java.lang.Boolean.TYPE)
            }.getOrNull()
        }
    }
    /** API 31 的 View.setRenderEffect：只解析一次，供面板清理复用。 */
    private val setRenderEffectMethod: java.lang.reflect.Method? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val effectClass = Class.forName("android.graphics.RenderEffect")
                View::class.java.getMethod("setRenderEffect", effectClass)
            }.getOrNull()
        } else {
            null
        }
    }

    /** Tab 页索引与延迟重扫去重。 */
    private val pageIndexes = WeakHashMap<ViewGroup, Int>()
    private val rescanScheduled = WeakHashMap<ViewGroup, Boolean>()
    private val pageGlobalWatchers =
        java.util.Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())

    private data class DividerBackup(val divider: Drawable?, val alpha: Int)


    /** 被清空的灰阶 tint（恢复默认时还原）。 */
    private val clearedTints = WeakHashMap<View, ColorStateList?>()

    /** Tab 页上次清背景的时间，避免每次布局都整页递归。 */
    private val lastBackgroundClearAt = WeakHashMap<ViewGroup, Long>()

    /** 已经处理过下拉回弹背景的页（每页只处理一次）。 */
    private val bounceHandledPages = WeakHashMap<ViewGroup, Boolean>()

    /** 已关闭磨砂层的页（FrostedContentView 会把内容模糊后再盖一层，壁纸全被挡）。 */
    private val frostedDisabledPages = WeakHashMap<ViewGroup, Boolean>()

    /** 已经挂了布局监听的 ViewPager。 */
    private val watchedPagers = java.util.Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())

    /** 聊天背景 View -> 原图（恢复默认时还原）。 */
    private val chatBackgrounds = WeakHashMap<ImageView, ChatBgBackup>()

    private data class ChatBgBackup(val drawable: Drawable?, val imageAlpha: Int)

    @Volatile private var chatHooksInstalled = false
    private var chatHookFailureLogged = false
    @Volatile private var bounceHooksInstalled = false
    @Volatile private var backgroundHooksInstalled = false
    @Volatile private var overlayHooksInstalled = false

    /** 当前壁纸位图缓存：同一张壁纸在四个页面共用，避免每次切页重复解码。 */
    private var wallpaperBitmapPath: String? = null
    private var wallpaperBitmap: Bitmap? = null

    // ══════════════════════════════════════════════════════════
    // 主题定义
    // ══════════════════════════════════════════════════════════
    private data class ThemeInfo(
        val id: String,
        val name: String,
        val wallpaperAsset: String,
        val bubbleOtherAsset: String, // 对方气泡（left）
        val bubbleSelfAsset: String,  // 自己气泡（right）
        val previewColor: Long
    )

    private val builtinThemes = listOf(
        ThemeInfo(
            id = "hellokitty", name = "Hello Kitty",
            wallpaperAsset = "theme_store/wallpaper/hellokitty.jpg",
            bubbleOtherAsset = "theme_store/bubbles/hellokitty/left_bubble.9.png",
            bubbleSelfAsset = "theme_store/bubbles/hellokitty/right_bubble.9.png",
            previewColor = 0xFFFFB6C1L
        ),
        ThemeInfo(
            id = "bear", name = "小熊",
            wallpaperAsset = "theme_store/wallpaper/bear.jpg",
            bubbleOtherAsset = "theme_store/bubbles/bear/left_bubble.9.png",
            bubbleSelfAsset = "theme_store/bubbles/bear/right_bubble.9.png",
            previewColor = 0xFFD7A76FL
        ),
        ThemeInfo(
            id = "puppy", name = "线条小狗",
            wallpaperAsset = "theme_store/wallpaper/puppy.jpg",
            bubbleOtherAsset = "theme_store/bubbles/puppy/left_bubble.9.png",
            bubbleSelfAsset = "theme_store/bubbles/puppy/right_bubble.9.png",
            previewColor = 0xFFFFE082L
        ),
        ThemeInfo(
            id = "chiikawa", name = "吉伊卡哇",
            wallpaperAsset = "theme_store/wallpaper/chiikawa.jpg",
            bubbleOtherAsset = "theme_store/bubbles/chiikawa/left_bubble.9.png",
            bubbleSelfAsset = "theme_store/bubbles/chiikawa/right_bubble.9.png",
            previewColor = 0xFFA8D8F0L
        ),
        ThemeInfo(
            id = "food_puppy", name = "美食小狗",
            wallpaperAsset = "theme_store/wallpaper/food_puppy.jpg",
            bubbleOtherAsset = "theme_store/bubbles/food_puppy/left_bubble.9.png",
            bubbleSelfAsset = "theme_store/bubbles/food_puppy/right_bubble.9.png",
            previewColor = 0xFFF7E0B0L
        ),
        ThemeInfo(
            id = "bunny", name = "小兔子",
            wallpaperAsset = "theme_store/wallpaper/bunny.jpg",
            bubbleOtherAsset = "theme_store/bubbles/bunny/left_bubble.9.png",
            bubbleSelfAsset = "theme_store/bubbles/bunny/right_bubble.9.png",
            previewColor = 0xFFFAD0DCL
        )
    )

    private fun builtinTheme(id: String): ThemeInfo? = builtinThemes.firstOrNull { it.id == id }

    /** 当前生效的主题（内置主题）。 */
    private fun currentTheme(): ThemeInfo? =
        builtinThemes.firstOrNull { it.id == activeThemeId }

    // ══════════════════════════════════════════════════════════
    // 素材目录（模块数据镜像）
    // ══════════════════════════════════════════════════════════
    private val themeStoreDir by lazy { (KnownPaths.moduleData / "theme_store").createDirsSafe() }
    private val builtinDir by lazy { (themeStoreDir / "builtin").createDirsSafe() }

    /**
     * 气泡备份目录。
     *
     * **不能用 lazy**：恢复默认会删掉整个目录，之后再次应用主题时 lazy 缓存的 Path 已失效，
     * `listDirectoryEntries()` 会抛 `NoSuchFileException`（日志里那条「备份气泡异常」就是它）。
     * 每次都 `createDirsSafe()` 才是幂等的。
     */
    private val backupBubbleDir: Path
        get() = (themeStoreDir / "backup_bubbles").createDirsSafe()

    private fun builtinThemeDir(theme: ThemeInfo) = builtinDir / theme.id

    private fun builtinWallpaperFile(theme: ThemeInfo) = builtinThemeDir(theme) / theme.wallpaperAsset.substringAfterLast('/')

    private fun builtinBubbleFile(theme: ThemeInfo, sideName: String) = builtinThemeDir(theme) / sideName

    // ══════════════════════════════════════════════════════════
    // 生命周期
    // ══════════════════════════════════════════════════════════
    @Volatile private var callbacksRegistered = false
    /** 已经排过一次「等 Application 就绪再注册」的主线程任务，避免重复入队。 */
    @Volatile private var callbackRetryPosted = false

    /** 已恢复过的主题 id，用来给 [ensureRestored] 去重。 */
    @Volatile private var restoredThemeId: String? = null

    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {
            // 进程启动早期注册可能失败（Application 还没 attach、MMKV 还没就绪），
            // 这里每次 resume 都补一次 —— 这是「划掉后台重开、主题就丢了」的兜底。
            ensureCallbacks()
            ensureChatHooks()
            ensureBounceHooks()
            ensureRestored("Activity.onResume")
            if (isThemeActive()) {
                try { applyThemeTo(activity) } catch (e: Throwable) { WeLogger.w(TAG, "onActivityResumed 应用主题异常", e) }
            }
        }
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    override fun onEnable() {
        ensureCallbacks()
        ensureChatHooks()
        ensureBounceHooks()
        ensureRestored("onEnable")
    }

    override fun onDisable() {
        restoreDefault()
        registerCallbacks(false)
        restoredThemeId = null
        // BaseFeature.disable() 已经执行过 unhookAll()；这些幂等标记必须一起复位，
        // 否则再次开启时 ensureXxxHooks() 会直接 return，主题 hook 装不回来。
        chatHooksInstalled = false
        backgroundHooksInstalled = false
        overlayHooksInstalled = false
        bounceHooksInstalled = false
    }

    /**
     * 幂等注册生命周期回调。
     *
     * [onEnable] 跑在 `callApplicationOnCreate` 里，此时 [HostApplication] 理论上可用，
     * 但不同 ROM 的 Application 初始化顺序并不一致；拿不到就等下次 resume 再试，
     * 不能像原来那样「失败一次就永久放弃」。
     */
    private fun ensureCallbacks() {
        if (callbacksRegistered) return
        val app = HostApplication
        if (app == null) {
            // Application 还没 attach：排到下一条主线程消息再试（onEnable 可能跑在 attach 中途）。
            if (!callbackRetryPosted) {
                callbackRetryPosted = true
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    callbackRetryPosted = false
                    ensureCallbacks()
                    ensureRestored("Application 就绪")
                }
            }
            return
        }
        try {
            app.registerActivityLifecycleCallbacks(activityCallbacks)
            callbacksRegistered = true
            ensureChatHooks()
            ensureBounceHooks()
            WeLogger.d(TAG, "已注册 Activity 生命周期回调")
        } catch (e: Throwable) {
            WeLogger.w(TAG, "注册生命周期回调异常", e)
        }
    }

    /**
     * 补一次主题恢复。
     *
     * [onEnable] 时刻可能还没有任何 Activity（`applyThemeToAllLive()` 遍历到空集合），
     * 也可能 MMKV 尚未就绪（`activeThemeId` 读成空串）。只在那里恢复一次，就会出现
     * 「配置里明明存着主题，重启后壁纸和气泡都没了」。
     *
     * 用 [restoredThemeId] 去重：同一个主题只全量应用一次，后续由各 Activity 的
     * `onResume` 单独补挂。
     */
    private fun ensureRestored(from: String) {
        val id = activeThemeId
        if (id.isEmpty() || id == restoredThemeId) return
        restoredThemeId = id
        applyThemeToAllLive()
        WeLogger.i(TAG, "已恢复主题：$id（触发点：$from）")
    }

    private fun registerCallbacks(register: Boolean) {
        try {
            val app = HostApplication ?: return
            if (register && !callbacksRegistered) {
                app.registerActivityLifecycleCallbacks(activityCallbacks)
                callbacksRegistered = true
            } else if (!register && callbacksRegistered) {
                app.unregisterActivityLifecycleCallbacks(activityCallbacks)
                callbacksRegistered = false
            }
        } catch (e: Throwable) { WeLogger.e(TAG, "registerCallbacks 异常", e) }
    }

    /**
     * 宿主 Application。
     *
     * **必须是 getter，不能用 `by lazy`**：`onEnable` 可能早于 Application attach，
     * 第一次访问拿到 null 就被永久缓存，之后 `createPackageContext`、注册生命周期回调
     * 全部失效 —— 表现就是「重启后主题没了、气泡也不生效」。
     */
    private val HostApplication: Application?
        get() = runCatching {
            Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication").invoke(null) as? Application
        }.getOrNull()

    // ══════════════════════════════════════════════════════════
    // 素材读取（模块 APK 内置 assets → 一次性提取到模块数据目录）
    // ══════════════════════════════════════════════════════════
    /** 从模块 APK assets 读取内置素材；失败返回 null。 */
    private fun readBuiltinAsset(assetPath: String): ByteArray? = try {
        val pkgCtx = HostApplication?.createPackageContext(BuildConfig.APPLICATION_ID, 0)
            ?: return null
        pkgCtx.assets.open(assetPath).use { it.readBytes() }
    } catch (e: Throwable) {
        WeLogger.w(TAG, "读取内置素材失败：$assetPath（$e）")
        null
    }

    /** 确保某个主题的素材已提取到模块数据目录（壁纸 + 两个气泡）。 */
    private fun ensureBuiltinExtracted(theme: ThemeInfo, force: Boolean = false) {
        val dir = builtinThemeDir(theme)
        val entries = listOf(
            theme.wallpaperAsset to builtinWallpaperFile(theme),
            theme.bubbleOtherAsset to builtinBubbleFile(theme, LEFT_BUBBLE_FILE),
            theme.bubbleSelfAsset to builtinBubbleFile(theme, RIGHT_BUBBLE_FILE)
        )
        for ((asset, dest) in entries) {
            if (!force && dest.exists()) continue
            val bytes = readBuiltinAsset(asset) ?: continue
            try {
                dir.createDirsSafe()
                Files.write(dest, bytes)
            } catch (e: Throwable) { WeLogger.w(TAG, "提取素材失败：$asset", e) }
        }
    }

    /** 对话框打开时一次性提取全部内置主题素材（缩略图直接从本地文件加载）。 */
    private fun ensureAllBuiltinExtracted() {
        try { builtinThemes.forEach { ensureBuiltinExtracted(it) } } catch (e: Throwable) { WeLogger.w(TAG, "提取全部素材异常", e) }
    }

    // ══════════════════════════════════════════════════════════
    // 应用主题
    // ══════════════════════════════════════════════════════════
    private fun applyThemeInternal(id: String) {
        val theme = builtinTheme(id) ?: run { WeLogger.w(TAG, "未知主题：$id"); return }
        try {
            // 应用主题时必然有 Activity，是注册生命周期回调最可靠的时机。
            ensureCallbacks()
            ensureChatHooks()
            ensureBounceHooks()
            ensureBuiltinExtracted(theme)
            backupExistingBubbles()
            // 气泡写入模块 assets（left=对方 / right=自己），并开启「自定义消息气泡」开关
            copySafely(builtinBubbleFile(theme, LEFT_BUBBLE_FILE), KnownPaths.moduleAssets / LEFT_BUBBLE_FILE)
            copySafely(builtinBubbleFile(theme, RIGHT_BUBBLE_FILE), KnownPaths.moduleAssets / RIGHT_BUBBLE_FILE)
            WePrefs.putBool(CUSTOM_BUBBLES_PREF_KEY, true)
            // 只写 pref 不会改变**当前进程**的运行时状态：主题是在设置页应用的，回到聊天页时
            // CustomMessageBubbles 仍是「关」，气泡要等下次重启微信才出现 —— 这就是
            // 「应用主题后气泡不见了」的根因。这里同步把运行时开关打开。
            if (!CustomMessageBubbles.isEnabled) {
                CustomMessageBubbles.isEnabled = true
                WeLogger.i(TAG, "已同时启用「自定义消息气泡」")
            }
            activeThemeId = id
            applyThemeToAllLive()
            // 气泡是 View 级样式，已经渲染出来的消息不会自己刷新；
            // 让聊天列表重绑一次，回到聊天页立刻就能看到新气泡。
            WeChatMessageViewApi.refreshChattingList()
            WeLogger.i(TAG, "已应用主题：${theme.name}")
        } catch (e: Throwable) {
            WeLogger.e(TAG, "applyThemeInternal 异常", e)
        }
    }

    private fun copySafely(src: java.nio.file.Path, dst: java.nio.file.Path) {
        if (!src.exists()) { WeLogger.w(TAG, "复制源不存在：${src.absolutePathString()}"); return }
        try {
            dst.parent?.createDirsSafe()
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Throwable) { WeLogger.w(TAG, "复制失败：${src.name} → ${dst.name}", e) }
    }

    /** 是否有任一壁纸引擎需要工作：内置主题（主题商城）或 TabTheme 的独立 Tab 壁纸。 */
    private fun isThemeActive(): Boolean = activeThemeId.isNotEmpty() || TabTheme.activeInProcess

    /** TabTheme 配置变化后调用：清缓存并按当前激活状态统一重铺或还原。 */
    internal fun onTabThemeChanged() {
        wallpaperBitmapPath = null
        wallpaperBitmap = null
        tabWallpaperPaths.clear()
        if (isThemeActive()) {
            applyThemeToAllLive()
        } else {
            removeTabWallpapers()
            restorePageBackgrounds()
            restoreChatBackgrounds()
        }
    }

    /** 让 TabTheme 也能保证生命周期回调与 hook 可用（不依赖主题商城开关是否打开）。 */
    internal fun ensureWallpaperEngine() {
        ensureCallbacks()
        ensureChatHooks()
        ensureBounceHooks()
    }

    /** Tab 页壁纸：TabTheme 同索引图片优先，其次内置主题壁纸；聊天背景（index=null）只用内置壁纸。 */
    private fun wallpaperSource(index: Int? = null): java.nio.file.Path? {
        if (index != null) TabTheme.wallpaperFileFor(index)?.let { return it }
        return builtinTheme(activeThemeId)?.let { builtinWallpaperFile(it) }?.takeIf { it.exists() }
    }

    private fun tabWallpaperAlpha(index: Int): Int =
        if (TabTheme.wallpaperFileFor(index) != null) TabTheme.effectiveAlpha() else 255

    // ══════════════════════════════════════════════════════════
    // 应用范围：只有消息主页/通讯录/发现/我（LauncherUI 四页）与聊天背景
    // ══════════════════════════════════════════════════════════
    private fun applyThemeToAllLive() {
        liveActivities().forEach { act ->
            try { applyThemeTo(act) } catch (e: Throwable) { WeLogger.w(TAG, "应用主题到 ${act.javaClass.simpleName} 异常", e) }
        }
    }

    private fun applyThemeTo(activity: Activity) {
        if (!isThemeActive()) return
        if (isLauncherUI(activity)) {
            if (TabTheme.activeInProcess) {
                runCatching { TabTheme.applyStatusBarIfNeeded(activity) }
            }
            applyTabWallpapers(activity)
            // 聊天页在 8.x 既可能是独立 Activity，也可能是 LauncherUI 里的 Fragment；
            // 后者没有 Activity resume 信号，这里顺带扫一次。
            applyChatBackground(activity)
            runCatching { convertPanelBackgrounds(activity) }
        } else if (isChattingPage(activity)) {
            applyChatBackground(activity)
        }
    }

    private fun isLauncherUI(activity: Activity): Boolean =
        activity.javaClass.name == LAUNCHER_UI_CLASS

    /**
     * 聊天页判定：沿父类链匹配 `ChattingUI` 及其 8.0.80 的 26+ 个变体
     * （ChattingMainUI / BizHalfScreenChattingUI / FinderChattingUI / VoipChattingUI /
     * OpenImKefuServiceChattingUI / variants.AppBrandChattingUI 等）。
     * 精确等号只能覆盖主类，因此用包含关系；未来新增子类同样命中。
     */
    private fun isChattingPage(activity: Activity): Boolean {
        var clazz: Class<*>? = activity.javaClass
        var depth = 0
        while (clazz != null && depth < 8) {
            val name = clazz.name
            if (name == CHATTING_UI_CLASS ||
                name.contains("ChattingUI") ||
                name.contains("ChattingMainUI")
            ) {
                return true
            }
            clazz = clazz.superclass
            depth++
        }
        return false
    }

    // ══════════════════════════════════════════════════════════
    // 四个 Tab：壁纸插在各自页容器的 index 0（所有 UI 之下）
    // ══════════════════════════════════════════════════════════
    private fun applyTabWallpapers(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        fun decorateOnce(): Boolean {
            if (!isThemeActive()) return true
            val cached = tabPagers[activity]
            val pager = if (cached != null && cached.isAttachedToWindow && cached.childCount >= 2) {
                cached
            } else {
                findTabPager(activity)?.also { tabPagers[activity] = it }
            }
            if (pager == null) return false
            watchPager(pager)
            decorateTabPages(pager)
            return true
        }
        // 已有 pager（绝大多数 resume，包括从朋友圈/聊天返回）直接复用，不再整棵 decor 重扫。
        if (decorateOnce()) return
        // 冷启动页面晚建时才重试；一旦找到 pager，后续定时器直接跳过。
        for (delay in longArrayOf(300L, 900L, 1800L, 3000L)) {
            decor.postDelayed({
                runCatching {
                    val cached = tabPagers[activity]
                    if (isThemeActive() &&
                        (cached == null || !cached.isAttachedToWindow || cached.childCount < 2)
                    ) {
                        decorateOnce()
                    }
                }
            }, delay)
        }
    }

    /** 在 LauncherUI 里找 Tab 的 ViewPager；四个 Tab 页就是它的前四个子 View。 */
    private fun findTabPager(activity: Activity): ViewGroup? {
        val decor = activity.window?.decorView as? ViewGroup ?: return null
        var best: ViewGroup? = null
        var bestScore = Long.MIN_VALUE
        var visited = 0
        fun walk(v: View, depth: Int) {
            if (visited >= 6000 || depth > 32) return
            visited++
            if (v is ViewGroup && v.childCount >= 2 && isViewPagerLike(v)) {
                // 有 4 个子页的优先；同为 4 页时取面积最大的（排除页面内部的小 Pager）。
                val fourPages = if (v.childCount >= 4) 1_000_000_000L else 0L
                val score = fourPages + v.width.toLong() * v.height
                if (score > bestScore) {
                    bestScore = score
                    best = v
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(decor, 0)
        return best
    }

    private fun isViewPagerLike(v: ViewGroup): Boolean {
        var clazz: Class<*>? = v.javaClass
        var depth = 0
        while (clazz != null && depth < 6) {
            if (clazz.name.contains("ViewPager")) return true
            clazz = clazz.superclass
            depth++
        }
        return false
    }

    /** 页面被懒创建/切换时重新铺一次；监听只装一次，随 pager 自己销毁。 */
    private fun watchPager(pager: ViewGroup) {
        if (!watchedPagers.add(pager)) return
        runCatching {
            pager.viewTreeObserver.addOnGlobalLayoutListener {
                if (isThemeActive()) decorateTabPages(pager)
            }
        }.onFailure {
            watchedPagers.remove(pager)
            WeLogger.d(TAG, "Tab 页布局监听安装失败：${it.message}")
        }
    }

    private fun decorateTabPages(pager: ViewGroup) {
        if (!isThemeActive()) return
        val count = minOf(4, pager.childCount)
        for (index in 0 until count) {
            val page = pager.getChildAt(index) as? ViewGroup ?: continue
            runCatching { ensureTabWallpaper(page, index) }
        }
    }

    /** 页面布局/内容变化后延迟补扫一次，避开 Layout 回调内改背景。 */
    private fun schedulePageRescan(page: ViewGroup, delayMs: Long = 80L) {
        if (!isThemeActive() || !page.isShown || !tabWallpapers.containsKey(page)) return
        if (rescanScheduled.containsKey(page)) return
        rescanScheduled[page] = true
        val index = pageIndexes[page] ?: 0
        page.postDelayed({
            rescanScheduled.remove(page)
            if (isThemeActive() && tabWallpapers.containsKey(page)) {
                runCatching { ensureTabWallpaper(page, index) }
            }
        }, delayMs.coerceAtLeast(40L))
    }

    private fun ensureTabWallpaper(page: ViewGroup, index: Int) {
        if (!isThemeActive()) return
        val theme = currentTheme()
        pageIndexes[page] = index
        // 页面自身也挂全局布局监听：懒加载内容 attach 后即便 pager 没触发也能补扫。
        // 只监听可见页，切到后台 Tab 的页面布局不再触发整页重扫。
        if (pageGlobalWatchers.add(page)) {
            runCatching {
                page.viewTreeObserver.addOnGlobalLayoutListener {
                    if (isThemeActive() && page.isShown) schedulePageRescan(page)
                }
            }
        }
        val src = wallpaperSource(index)
        val wallpaperPath = src?.absolutePathString()
        val alpha = tabWallpaperAlpha(index)
        val current = tabWallpapers[page]
        val currentDim = dimTabWallpapers[page]
        // 背景可能被微信重设；换主题/换 Tab 图片时路径也会变，两种情况都重建一次。
        // 最近页展开时页面背景会临时换成压暗层，那是我们自己设置的状态，不能当成被重设。
        val applied = page.background
        if (current == null || tabWallpaperPaths[page] != wallpaperPath ||
            (applied !== current && applied !== currentDim)
        ) {
            val bitmap = wallpaperBitmapFor(src)
            val drawable: Drawable = if (bitmap != null) {
                BitmapDrawable(page.resources, bitmap).also { it.alpha = alpha }
            } else {
                // 壁纸文件缺失：内置主题回退主题色；仅 TabTheme 无图时透明
                if (theme != null) ColorDrawable(theme.previewColor.toInt()) else ColorDrawable(0)
            }
            if (!pageOriginalBackgrounds.containsKey(page) &&
                applied !== current && applied !== currentDim
            ) {
                pageOriginalBackgrounds[page] = applied
            }
            tabWallpapers[page] = drawable
            val gray = ColorDrawable(RECENT_SCRIM_COLOR)
            if (recentScrimAlpha > 0) gray.alpha = recentScrimAlpha
            val dimLayer = android.graphics.drawable.LayerDrawable(arrayOf(drawable, gray))
            scrimLayers[dimLayer] = true
            dimTabWallpapers[page] = dimLayer
            scrimDrawables[page] = gray
            tabWallpaperPaths[page] = wallpaperPath
            applyTabPageBackground(page)
            WeLogger.d(TAG, "tab #$index 壁纸层已挂载：${page.javaClass.simpleName}")
        } else {
            // 只用当前透明度更新壁纸层（TabTheme 的透明度滑杆），不要动灰色 LayerDrawable 的 alpha。
            current.alpha = alpha
        }
        runCatching { setFrostedEnabledMethod?.invoke(page, false) }
        if (frostedDisabledPages.put(page, true) == null) {
            WeLogger.d(TAG, "tab #$index 已关闭页面磨砂层")
        }
        if (bounceHandledPages.put(page, true) == null) {
            runCatching { clearBounceBackground(page) }
        }
        // 最近页容器（TaskBarContainer）固定在首页 Tab #0 内；只对可见页做补扫/清底，
        // 后台 Tab 的布局不再触发整页全树遍历。
        if (page.isShown) {
            if (index == 0 && recentWatchedHosts.keys.none { it.javaClass.name.contains("TaskBarContainer") }) {
                scanAndWatchRecentHosts(page, maxVisited = 2500)
            }
            // 只处理这四个页面：清掉内部的白/灰/黑底衬，让壁纸从 UI 下方透出来。
            val now = android.os.SystemClock.uptimeMillis()
            val last = lastBackgroundClearAt[page] ?: 0L
            if (now - last >= 400L) {
                lastBackgroundClearAt[page] = now
                val cleared = runCatching { clearPageBackgrounds(page) }.getOrDefault(0)
                if (cleared > 0) WeLogger.d(TAG, "tab #$index 透明底衬/分割线 $cleared 处")
            } else {
                // 懒加载内容常常在 400ms 节流窗口内 attach，之后又没有新的布局事件。
                // 被节流时必须补排一次延迟扫描，否则「我」页只扫到 2 个底衬。
                schedulePageRescan(page, 420L - (now - last))
            }
        }
    }

    /**
     * 某页当前应该使用的背景：始终用「壁纸 + 灰」层，平时灰层 alpha=0。
     * 这样展开/收起只动灰层 alpha，不切换 background 对象，不会闪。
     */
    private fun pageBackgroundFor(page: ViewGroup): Drawable? {
        dimTabWallpapers[page]?.let { return it }
        return tabWallpapers[page]
    }

    /** 按最近页底衬不透明度更新灰色层；背景固定为 LayerDrawable，不来回替换。 */
    private fun applyTabPageBackground(page: ViewGroup) {
        val want = pageBackgroundFor(page) ?: return
        scrimDrawables[page]?.alpha = recentScrimAlpha
        if (page.background !== want) page.background = want
    }

    /** 最近页展开时按面板位置连续计算灰底不透明度，收起即回到 0。 */
    private fun updateRecentPanelDim(host: View) {
        if (!isThemeActive()) return
        // 只由 TaskBarContainer 驱动；AppBrandDesktopContainerView 是它内部的兄弟层，
        // 自身测量可能滞后，若也参与切换会把刚铺好的底衬又撤掉。
        if (!host.javaClass.name.contains("TaskBarContainer")) return
        val loc = recentLoc
        host.getLocationOnScreen(loc)
        val h = host.height
        val targetAlpha = if (!host.isShown || h <= 0) {
            0
        } else {
            // 收起态 y≈-h*0.9，完全展开 y=0；中间按位置线性淡入，不再到阈值突然切换。
            val start = -h * 0.9f
            val progress = ((loc[1] - start) / (0f - start)).coerceIn(0f, 1f)
            (progress * 0xCC).toInt()
        }
        val prevAlpha = recentScrimAlpha
        if (targetAlpha == prevAlpha) return
        recentScrimAlpha = targetAlpha
        if (prevAlpha == 0 || targetAlpha == 0) {
            WeLogger.d(
                TAG,
                "最近页底衬切换：$prevAlpha -> $targetAlpha " +
                    "y=${loc[1]} h=$h pages=${tabWallpapers.size} shown=${host.isShown}",
            )
        }
        tabWallpapers.keys.toList().forEach { applyTabPageBackground(it) }
    }

    private fun wallpaperBitmapFor(src: java.nio.file.Path?): Bitmap? {
        if (src == null) return null
        val path = src.absolutePathString()
        wallpaperBitmap?.takeIf { wallpaperBitmapPath == path && !it.isRecycled }?.let { return it }
        val bitmap = runCatching { BitmapFactory.decodeFile(path) }.getOrNull() ?: return null
        wallpaperBitmapPath = path
        wallpaperBitmap = bitmap
        return bitmap
    }

    /**
     * 把四个 Tab 页内部的中性底衬改成半透明，让底层壁纸透出来。
     *
     * 白/浅灰/深灰/黑都算底衬：只在原 Drawable 上改 alpha，不替换背景对象，
     * 圆角、九宫格留白和状态都不变。占页面一半以上的 ColorDrawable 直接全透明，
     * 避免整页灰纱；列表行、小卡片按滑杆保留底衬。
     * 彩色背景（红点、彩色标签、彩色卡片）保持原样；文字、头像、按钮等控件
     * 自身的背景不处理。每页最多遍历 6000 个节点，被改的 View 记录原 alpha，
     * 恢复默认时还原。
     */
    private fun clearPageBackgrounds(root: ViewGroup): Int {
        val dm = root.resources.displayMetrics
        val screen = dm.widthPixels.toLong() * dm.heightPixels
        var visited = 0
        var cleared = 0
        fun walk(v: View, depth: Int) {
            if (visited >= 6000 || depth > 32) return
            visited++
            val fullPage = v.width.toLong() * v.height >= screen / 2
            val thinBar = isFullWidthThinBar(v)
            // 列表分割线不是 View.background，必须单独清；主题页的黑色横条大多来自这里。
            if (v is ListView) {
                if (neutralizeListDecorations(v)) {
                    cleared++
                    WeLogger.d(TAG, "已透明化 ListView 分割线：${v.javaClass.simpleName}")
                }
            } else if (v.javaClass.name == "androidx.recyclerview.widget.RecyclerView") {
                if (neutralizeRecyclerDecorations(v)) cleared++
            }
            // ImageView 也要处理背景：微信「我」页状态卡等占位块会挂在 ImageView 上。
            // 空 TextView 的纯色底块同样是占位方块（状态条右侧空白方块常见来源），
            // 只跳过有文字的真实控件。
            val emptyPlaceholder = v is TextView && v.text.isNullOrEmpty() &&
                v.background is ColorDrawable &&
                v.background !is BitmapDrawable
            val control = (v is TextView && !emptyPlaceholder) || v is ProgressBar ||
                v is SeekBar || v is CompoundButton
            if (!control) {
                val bg = v.background
                if (bg != null) {
                    if (bg === appliedBackgrounds[v]) {
                        // 微信可能自己改回不透明，每轮按滑杆重新压一次。
                        val original = originalBgAlpha[v] ?: 255
                        runCatching {
                            val clearWhole = fullPage || thinBar ||
                                zeroedBackgrounds.containsKey(bg)
                            bg.alpha = if (clearWhole &&
                                (bg is ColorDrawable || bg is GradientDrawable)
                            ) 0 else {
                                minOf(original, backgroundAlpha())
                            }
                        }
                    } else {
                        val originalAlpha = bg.alpha
                        val wholeBar = fullPage || thinBar
                        val placeholder = (v is ImageView && v.drawable == null) ||
                            emptyPlaceholder
                        if (makeBackgroundTranslucent(bg, fullPage = wholeBar || placeholder)) {
                            if (!originalBgAlpha.containsKey(v)) {
                                originalBgAlpha[v] = originalAlpha
                            }
                            appliedBackgrounds[v] = bg
                            cleared++
                        }
                    }
                }
                val tint = v.backgroundTintList
                if (tint != null && isNeutralBackdrop(tint.defaultColor)) {
                    if (!clearedTints.containsKey(v)) clearedTints[v] = tint
                    runCatching { v.backgroundTintList = null }
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        return cleared
    }

    /** 把 ListView 的分割线压成全透明（保留分割线高度），并清掉列表缓存色。 */
    private fun neutralizeListDecorations(list: ListView): Boolean {
        var changed = false
        val divider = list.divider
        if (divider != null && divider.alpha != 0 && isNeutralListDivider(divider)) {
            if (!originalDividers.containsKey(list)) {
                originalDividers[list] = DividerBackup(divider, divider.alpha)
            }
            if (!originalDecorationAlpha.containsKey(divider)) {
                originalDecorationAlpha[divider] = divider.alpha
            }
            runCatching {
                divider.mutate()
                divider.alpha = 0
                changed = true
            }
        }
        val cacheHint = list.cacheColorHint
        if (cacheHint != 0 && isNeutralBackdrop(cacheHint)) {
            if (!originalCacheHints.containsKey(list)) originalCacheHints[list] = cacheHint
            runCatching {
                list.cacheColorHint = 0
                changed = true
            }
        }
        return changed
    }

    private fun isNeutralListDivider(divider: Drawable): Boolean {
        if (divider is ColorDrawable) return isNeutralBackdrop(divider.color)
        // ListView.divider 本身就是分割装饰：NinePatch / StateList / 自定义分割线在主题页
        // 统一隐藏（保留 dividerHeight 间距），避免留下黑色横条。
        return true
    }

    /** RecyclerView 的分割线装饰（DividerItemDecoration 等）内部 Drawable 直接隐藏。 */
    private fun neutralizeRecyclerDecorations(rv: View): Boolean {
        var changed = false
        runCatching {
            val count = rv.javaClass.getMethod("getItemDecorationCount")
                .invoke(rv) as? Int ?: 0
            if (count <= 0) return false
            val getAt = rv.javaClass.getMethod(
                "getItemDecorationAt",
                Int::class.javaPrimitiveType,
            )
            for (i in 0 until count) {
                val deco = getAt.invoke(rv, i) ?: continue
                var clazz: Class<*>? = deco.javaClass
                var depth = 0
                while (clazz != null && clazz != Any::class.java && depth++ < 6) {
                    for (field in clazz.declaredFields) {
                        if (field.type != Drawable::class.java) continue
                        runCatching {
                            field.isAccessible = true
                            val d = field.get(deco) as? Drawable ?: return@runCatching
                            if (d.alpha == 0) return@runCatching
                            val neutralDivider = (d is ColorDrawable &&
                                isNeutralBackdrop(d.color)) ||
                                d is GradientDrawable ||
                                deco.javaClass.name.contains("Divider", ignoreCase = true)
                            if (!neutralDivider) return@runCatching
                            if (!originalDecorationAlpha.containsKey(d)) {
                                originalDecorationAlpha[d] = d.alpha
                            }
                            d.mutate()
                            d.alpha = 0
                            changed = true
                        }
                    }
                    clazz = clazz.superclass
                }
            }
        }
        return changed
    }

    /** 主题页顶部/分组之间常见整宽细横条：不是整页，但属于装饰底条，主题下要全透明。 */
    private fun isFullWidthThinBar(view: View): Boolean {
        if (view.height <= 0) return false
        val density = view.resources.displayMetrics.density
        if (view.height > (36f * density).toInt()) return false
        val parentWidth = (view.parent as? View)?.width ?: 0
        return parentWidth > 0 && view.width >= (parentWidth * 0.88f).toInt()
    }

    /**
     * 直接改 View 现有背景 Drawable 的 alpha（不换背景对象）。
     *
     * 只调 Drawable.alpha，不碰 padding / 圆角 / 状态列表，所以控件位置不会漂移，
     * 也不会受「先 setBackground 再被微信重设」的影响。
     * - BitmapDrawable（普通图片）不动；
     * - 平铺纯灰阶 ColorDrawable（白/灰/黑底块）一律全透明，否则浅灰底块会在
     *   壁纸上留下空白方块、黑色横条；
     * - 圆角 GradientDrawable 等底衬按滑杆保留半透明；
     * - 整页底图/模糊图/细横条直接全透明。
     */
    private fun makeBackgroundTranslucent(
        bg: Drawable,
        allowBitmap: Boolean = false,
        fullPage: Boolean = false,
    ): Boolean {
        if (scrimLayers.containsKey(bg)) return false
        // 普通页面里的 BitmapDrawable 是头像/图片，不能动；
        // 下拉小程序面板里的 BitmapDrawable 是模糊灰层，要允许压透明。
        if (bg is BitmapDrawable && !allowBitmap) return false
        val flatNeutral = bg is ColorDrawable && isNeutralBackdrop(bg.color)
        if (bg is ColorDrawable && !isNeutralBackdrop(bg.color)) return false
        return runCatching {
            bg.mutate()
            val original = bg.alpha
            val target = if (flatNeutral ||
                (fullPage && (bg is ColorDrawable ||
                    allowBitmap || bg is GradientDrawable))
            ) 0 else minOf(original, backgroundAlpha())
            if (target == 0) zeroedBackgrounds[bg] = true
            else zeroedBackgrounds.remove(bg)
            bg.alpha = target
            true
        }.getOrDefault(false)
    }

    /**
     * 灰阶都算「底衬」（白/浅灰/深灰/黑），纯彩色（红点、彩色标签/卡片）不动。
     * 下拉小程序的灰色遮罩也由这里命中。
     */
    private fun isNeutralBackdrop(color: Int): Boolean {
        if ((color ushr 24) == 0) return false
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return maxOf(r, g, b) - minOf(r, g, b) <= 12
    }

    private fun removeTabWallpapers() {
        bypassPageBackgroundGuard = true
        try {
            tabWallpapers.entries.toList().forEach { (page, drawable) ->
                runCatching {
                    val dim = dimTabWallpapers[page]
                    if (page.background === drawable || (dim != null && page.background === dim)) {
                        page.background = pageOriginalBackgrounds[page]
                    }
                    runCatching { setFrostedEnabledMethod?.invoke(page, true) }
                }
            }
        } finally {
            bypassPageBackgroundGuard = false
        }
        tabWallpapers.clear()
        dimTabWallpapers.clear()
        scrimDrawables.clear()
        scrimLayers.clear()
        recentScrimAlpha = 0
        tabWallpaperPaths.clear()
        pageOriginalBackgrounds.clear()
        frostedDisabledPages.clear()
    }

    private fun restorePageBackgrounds() {
        originalBgAlpha.entries.toList().forEach { (view, alpha) ->
            runCatching { view.background?.alpha = alpha }
        }
        originalDividers.entries.toList().forEach { (list, backup) ->
            runCatching {
                list.divider = backup.divider
                backup.divider?.alpha = backup.alpha
            }
        }
        originalCacheHints.entries.toList().forEach { (list, hint) ->
            runCatching { list.cacheColorHint = hint }
        }
        originalDecorationAlpha.entries.toList().forEach { (drawable, alpha) ->
            runCatching { drawable.alpha = alpha }
        }
        clearedTints.entries.toList().forEach { (view, tint) ->
            runCatching { view.backgroundTintList = tint }
        }
        originalImageAlpha.entries.toList().forEach { (view, alpha) ->
            runCatching { view.imageAlpha = alpha }
        }
        originalBgAlpha.clear()
        originalImageAlpha.clear()
        originalDividers.clear()
        originalCacheHints.clear()
        originalDecorationAlpha.clear()
        zeroedBackgrounds.clear()
        restoreRecentScrims()
        clearedTints.clear()
        appliedBackgrounds.clear()
        lastBackgroundClearAt.clear()
        rescanScheduled.clear()
        pageIndexes.clear()
    }

    // ══════════════════════════════════════════════════════════
    // 聊天背景：写微信自己的 ChattingImageBGView
    // ══════════════════════════════════════════════════════════
    private fun ensureChatHooks() {
        if (chatHooksInstalled) return
        val app = HostApplication ?: return
        runCatching {
            val clazz = Class.forName(CHAT_BG_VIEW_CLASS, false, app.classLoader)
            clazz.reflekt().constructors().forEach { ctor ->
                ctor.hookAfter {
                    val iv = thisObject as? ImageView ?: return@hookAfter
                    if (!isThemeActive()) return@hookAfter
                    // 微信在构造后还会写默认/用户背景，这里延后覆盖一次。
                    iv.post { runCatching { applyChatWallpaperTo(iv) } }
                    iv.postDelayed({ runCatching { applyChatWallpaperTo(iv) } }, 600L)
                }
            }
            chatHooksInstalled = true
            WeLogger.d(TAG, "聊天背景 hook 已安装")
        }.onFailure {
            if (!chatHookFailureLogged) {
                chatHookFailureLogged = true
                WeLogger.w(TAG, "聊天背景 hook 安装失败（已降级）：${it.message}")
            } else {
                WeLogger.d(TAG, "聊天背景 hook 仍未安装：${it.message}")
            }
        }
    }

    /**
     * 实时把新创建/复用的列表行背景压成半透明。
     *
     * 只在原 Drawable 上调 alpha，不替换对象、不动 padding，所以不会漂移；
     * 在 setBackground* 的当帧生效，滑列表时不会再闪一下白底。
     */
    private fun ensureBackgroundAlphaHooks() {
        if (backgroundHooksInstalled) return
        backgroundHooksInstalled = true
        for (name in arrayOf("setBackground", "setBackgroundDrawable")) {
            runCatching {
                View::class.reflekt()
                    .firstMethodOrNull { this.name = name; parameterCount = 1 }
                    ?.hookBefore {
                        if (!isThemeActive()) return@hookBefore
                        val view = thisObject as? View ?: return@hookBefore
                        if (!bypassPageBackgroundGuard && view is ViewGroup) {
                            val pageBg = pageBackgroundFor(view)
                            if (pageBg != null) {
                                // 切 Tab 时微信会重设页面背景/磨砂；当帧直接换回主题背景，避免闪一下原皮。
                                if (args.isNotEmpty()) {
                                    args[0] = pageBg
                                }
                                if (recentScrimAlpha > 0) {
                                    scrimDrawables[view]?.alpha = recentScrimAlpha
                                }
                                return@hookBefore
                            }
                        }
                        if (isRecentScrimHost(view)) {
                            // 宿主自身保持透明，遮罩铺在内容根内部最底层。
                            if (args.isNotEmpty() && args.getOrNull(0) is Drawable) {
                                args[0] = ColorDrawable(0)
                            }
                            view.post { watchRecentScrimHost(view) }
                            return@hookBefore
                        }
                        if (!shouldTint(view)) {
                            view.post {
                                if (isThemeActive() && shouldTint(view)) {
                                    convertBackground(view)
                                }
                            }
                            return@hookBefore
                        }
                        val drawable = args.getOrNull(0) as? Drawable ?: return@hookBefore
                        val original = drawable.alpha
                        val panel = isMiniProgramPanel(view)
                        val dm = view.resources.displayMetrics
                        val fullPage = view.width.toLong() * view.height >=
                            dm.widthPixels.toLong() * dm.heightPixels / 2
                        if (makeBackgroundTranslucent(drawable, allowBitmap = panel, fullPage = fullPage)) {
                            if (!originalBgAlpha.containsKey(view)) {
                                originalBgAlpha[view] = original
                            }
                            appliedBackgrounds[view] = drawable
                        }
                    }
            }
        }
        // 下拉小程序的"模糊灰"可能是 RenderEffect 模糊；主题开启时直接去掉。
        runCatching {
            View::class.reflekt()
                .firstMethodOrNull { name = "setRenderEffect"; parameterCount = 1 }
                ?.hookBefore {
                    if (!isThemeActive()) return@hookBefore
                    val view = thisObject as? View ?: return@hookBefore
                    if (isLauncherContext(view.context)) args[0] = null
                }
        }
        // 面板的模糊底图常是 ImageView.setImageBitmap，不是背景。
        for (name in arrayOf("setImageDrawable", "setImageBitmap", "setImageResource")) {
            runCatching {
                ImageView::class.reflekt()
                    .firstMethodOrNull { this.name = name; parameterCount = 1 }
                    ?.hookAfter {
                        if (!isThemeActive()) return@hookAfter
                        val view = thisObject as? ImageView ?: return@hookAfter
                        if (!isLauncherContext(view.context)) return@hookAfter
                        if (!isMiniProgramPanel(view)) return@hookAfter
                        convertBackground(view)
                        view.post {
                            if (isThemeActive() && isMiniProgramPanel(view)) {
                                convertBackground(view)
                            }
                        }
                    }
            }
        }
        for (name in arrayOf(
            "setBackgroundColor",
            "setBackgroundResource",
            "setBackgroundTintList",
        )) {
            runCatching {
                View::class.reflekt()
                    .firstMethodOrNull { this.name = name; parameterCount = 1 }
                    ?.hookAfter {
                        if (!isThemeActive()) return@hookAfter
                        val view = thisObject as? View ?: return@hookAfter
                        if (!bypassPageBackgroundGuard && view is ViewGroup) {
                            val pageBg = pageBackgroundFor(view)
                            if (pageBg != null) {
                                runCatching { view.background = pageBg }
                                return@hookAfter
                            }
                        }
                        if (isRecentScrimHost(view)) {
                            view.post { applyRecentScrim(view) }
                            return@hookAfter
                        }
                        if (!shouldTint(view)) return@hookAfter
                        convertBackground(view)
                        // 行可能先 bind 后 attach，attach 后再补一次。
                        view.post { if (isThemeActive()) convertBackground(view) }
                    }
            }
        }
        WeLogger.d(TAG, "列表行背景实时透明 hook 已安装")
    }

    private fun shouldTint(view: View): Boolean {
        if (isRecentScrimHost(view)) return false
        if (view is TextView || view is ProgressBar || view is SeekBar || view is CompoundButton) {
            return false
        }
        if (isInChatView(view)) return false
        // 最近页面板内的 View 上下文可能是包装过的 ContextWrapper，不能只认 LauncherUI；
        // 否则面板内容根上的截图/底色不会被清掉，会盖住主题壁纸和半透明遮罩。
        if (isMiniProgramPanel(view)) return true
        if (!isLauncherContext(view.context)) return false
        if (view is ImageView) return isInThemedPage(view)
        return isInThemedPage(view)
    }

    private fun isInChatView(view: View): Boolean {
        var current: View? = view
        var depth = 0
        while (current != null && depth++ < 40) {
            val name = current.javaClass.name
            if (name.contains("Chatting") ||
                name.contains("ChatFooter") ||
                name.contains("ChatBottom")
            ) {
                return true
            }
            current = current.parent as? View
        }
        return false
    }

    private fun isInThemedPage(view: View): Boolean {
        var current: View? = view
        var depth = 0
        while (current != null && depth++ < 40) {
            if (tabWallpapers.containsKey(current)) return true
            current = current.parent as? View
        }
        return false
    }

    /** 下拉小程序面板：它可能是页面的兄弟节点，不在四个 Tab 页内部。 */
    private fun isMiniProgramPanel(view: View): Boolean {
        var current: View? = view
        var depth = 0
        while (current != null && depth++ < 40) {
            val name = current.javaClass.name
            // 注意不要只凭 "Recent" 判断：微信「我」页的状态组件类名里也有
            // RecentStatus（如 RecentStatusView），误判会把状态卡当小程序面板处理，
            // 把里面的封面 ImageView 隐藏成空白方块。这里只认真正的小程序面板特征。
            if (name.contains("AppBrand") ||
                name.contains("MultiTask") ||
                name.contains("TaskBar") ||
                name.contains("Pulldown") ||
                name.contains("PullDown") ||
                (name.contains("Recent") && name.contains("MiniProgram"))
            ) {
                return true
            }
            current = current.parent as? View
        }
        return false
    }

    private fun convertBackground(view: View) {
        val panel = isMiniProgramPanel(view)
        val dm = view.resources.displayMetrics
        val screen = dm.widthPixels.toLong() * dm.heightPixels
        val fullPage = view.width.toLong() * view.height >= screen / 2 || isFullWidthThinBar(view)
        val bg = view.background
        if (bg != null) {
            val original = bg.alpha
            if (makeBackgroundTranslucent(bg, allowBitmap = panel, fullPage = fullPage)) {
                if (panel && fullPage && original > 0) {
                    WeLogger.d(
                        TAG,
                        "最近页面板清底：${view.javaClass.simpleName} " +
                            "bg=${bg.javaClass.simpleName} alpha=$original",
                    )
                }
                if (!originalBgAlpha.containsKey(view)) originalBgAlpha[view] = original
                appliedBackgrounds[view] = bg
            }
        }
        val tint = view.backgroundTintList
        if (tint != null && isNeutralBackdrop(tint.defaultColor)) {
            if (!clearedTints.containsKey(view)) clearedTints[view] = tint
            runCatching { view.backgroundTintList = null }
        }
        if (panel) {
            // 面板的"模糊灰"也可能来自前景 Drawable 或 RenderEffect。
            runCatching {
                val fg = view.foreground
                if (fg != null) makeBackgroundTranslucent(fg, allowBitmap = true, fullPage = fullPage)
            }
            // 大面积 ImageView 是模糊截图底图，隐藏它；小图标不受影响。
            if (view is ImageView && view.drawable is BitmapDrawable) {
                view.post {
                    val area = view.width.toLong() * view.height
                    val screen = view.resources.displayMetrics.run {
                        widthPixels.toLong() * heightPixels
                    }
                    if (area >= screen / 4) {
                        if (!originalImageAlpha.containsKey(view)) {
                            originalImageAlpha[view] = view.imageAlpha
                        }
                        view.imageAlpha = 0
                    }
                }
            }
            setRenderEffectMethod?.let { m ->
                runCatching { m.invoke(view, null) }
            }
        }
    }

    /** 扫一遍 LauncherUI：把已经存在的下拉小程序面板背景也压成半透明。 */
    /** 下拉最近页的承载容器：在这里铺一层半透明灰，避免白字直接压在壁纸上。 */
    private fun isRecentScrimHost(view: View): Boolean {
        val name = view.javaClass.name
        return name.contains("TaskBarContainer") ||
            name.contains("AppBrandDesktopContainerView")
    }

    private fun applyRecentScrim(view: View) {
        if (!isThemeActive() || !isRecentScrimHost(view)) return
        updateRecentPanelDim(view)
    }

    /** 最近页展开时重扫内容：处理打开瞬间才测量成全屏的截图/背景。 */
    private fun rescanRecentPanel(host: View) {
        if (!isThemeActive()) return
        applyRecentScrim(host)
        val dm = host.resources.displayMetrics
        val screen = dm.widthPixels.toLong() * dm.heightPixels
        var visited = 0
        fun walk(v: View) {
            if (visited++ > 6000) return
            if (shouldTint(v)) runCatching { convertBackground(v) }
            // 全屏位图 ImageView（最近页背景快照）在展开时才完成测量，必须按当前尺寸隐藏。
            if (v is ImageView && v.width.toLong() * v.height >= screen / 4) {
                val d = v.drawable
                if (d is BitmapDrawable && v.imageAlpha != 0) {
                    if (!originalImageAlpha.containsKey(v)) {
                        originalImageAlpha[v] = v.imageAlpha
                    }
                    runCatching { v.imageAlpha = 0 }
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        if (host is ViewGroup) {
            for (i in 0 until host.childCount) walk(host.getChildAt(i))
        }
    }

    /** 在子树里查找最近页宿主并补挂展开监听（只在尚未挂上时做一次）。 */
    private fun scanAndWatchRecentHosts(root: View, maxVisited: Int = 4000) {
        var visited = 0
        fun walk(v: View, depth: Int) {
            if (visited++ > maxVisited || depth > 48) return
            if (isRecentScrimHost(v)) watchRecentScrimHost(v)
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        runCatching { walk(root, 0) }
    }

    private fun watchRecentScrimHost(view: View) {
        if (recentWatchedHosts.containsKey(view)) {
            applyRecentScrim(view)
            return
        }
        recentWatchedHosts[view] = true
        applyRecentScrim(view)
        val preDraw = ViewTreeObserver.OnPreDrawListener {
            if (isThemeActive() && view.height > 0) {
                // 按面板当前位置更新底衬透明度，跟随下拉/回弹动画连续变化。
                updateRecentPanelDim(view)
                val visible = recentLoc[1] > -view.height / 2
                val prev = recentVisibleState[view] ?: false
                if (visible != prev) {
                    recentVisibleState[view] = visible
                    if (visible) {
                        view.post {
                            applyRecentScrim(view)
                            rescanRecentPanel(view)
                        }
                    }
                }
            }
            true
        }
        fun attachPreDraw(v: View) {
            // 只在已 attach 后用真实 Window VTO，并记录已注册的 VTO 实例，避免重复挂同一个监听。
            if (!v.isAttachedToWindow) return
            val vto = v.viewTreeObserver
            if (recentPreDrawVto[v] === vto) return
            recentPreDrawVto[v] = vto
            runCatching { vto.addOnPreDrawListener(preDraw) }
        }
        val globalLayout = ViewTreeObserver.OnGlobalLayoutListener {
            if (isThemeActive() && view.height > 0) updateRecentPanelDim(view)
        }
        attachPreDraw(view)
        runCatching {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    attachPreDraw(v)
                    runCatching { v.viewTreeObserver.addOnGlobalLayoutListener(globalLayout) }
                    v.post { applyRecentScrim(v) }
                }
                override fun onViewDetachedFromWindow(v: View) {
                    recentPreDrawVto.remove(v)
                }
            })
            view.addOnLayoutChangeListener { v, _, t, _, b, _, ot, _, ob ->
                if (isThemeActive() && (t != ot || b != ob) && v.height > 0) {
                    v.post { applyRecentScrim(v) }
                }
            }
        }
        view.postDelayed({ applyRecentScrim(view) }, 300L)
        view.postDelayed({ applyRecentScrim(view) }, 1200L)
    }

    private fun restoreRecentScrims() {
        recentScrimAlpha = 0
        // 若某个 Tab 页正被最近页压暗，先还原成正常壁纸。
        tabWallpapers.keys.toList().forEach { page ->
            scrimDrawables[page]?.alpha = 0
            val base = tabWallpapers[page] ?: return@forEach
            runCatching { if (page.background !== base) page.background = base }
        }
        dimTabWallpapers.clear()
        scrimDrawables.clear()
        scrimLayers.clear()
    }

    private fun convertPanelBackgrounds(activity: Activity) {
        val decor = activity.window?.decorView as? ViewGroup ?: return
        var visited = 0
        fun walk(v: View, depth: Int) {
            if (visited++ > 30000 || depth > 64) return
            val cn = v.javaClass.name
            if (cn == "com.tencent.mm.ui.FrostedContentView") {
                runCatching { setFrostedEnabledMethod?.invoke(v, false) }
            }
            if (cn == "com.tencent.mm.plugin.multitask.ui.bg.DynamicBgContainer" ||
                cn == "com.tencent.mm.dynamicbackground.view.DynamicBackgroundGLSurfaceView"
            ) {
                runCatching { if (v.visibility != View.INVISIBLE) v.visibility = View.INVISIBLE }
            }
            if (isRecentScrimHost(v)) {
                watchRecentScrimHost(v)
            }
            setRenderEffectMethod?.let { m ->
                runCatching { m.invoke(v, null) }
            }
            if (shouldTint(v)) runCatching { convertBackground(v) }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(decor, 0)
    }

    /**
     * 微信下拉小程序/多任务面板的灰色来自自绘的动态背景层，不是 View.background。
     * 主题开启时直接跳过这些 onDraw，露出下面的主题壁纸。
     */
    private fun ensureOverlayHooks() {
        if (overlayHooksInstalled) return
        val app = HostApplication ?: return
        val dynamicBgClasses = arrayOf(
            "com.tencent.mm.plugin.multitask.ui.bg.DynamicBgContainer",
            "com.tencent.mm.dynamicbackground.view.DynamicBackgroundGLSurfaceView",
        )
        for (className in arrayOf(
            "com.tencent.mm.dynamicbackground.view.GradientColorBackgroundView",
            "com.tencent.mm.plugin.taskbar.ui.TaskBarBottomView",
            "com.tencent.mm.plugin.taskbar.ui.TaskBarContainer",
            "com.tencent.mm.plugin.appbrand.widget.desktop.AppBrandDesktopContainerView",
        )) {
            runCatching {
                val clazz = Class.forName(className, false, app.classLoader)
                clazz.reflekt()
                    .firstMethodOrNull { name = "onDraw"; parameterCount = 1 }
                    ?.hookBefore {
                        if (isThemeActive()) result = null
                    }
            }
        }
        // 最近页最底层的动态背景是 GLSurfaceView 自绘的灰/白渐变，不是 View.background，
        // 也拦不住 onDraw；主题开启时把 DynamicBgContainer 和 GLSurfaceView 压成 INVISIBLE，
        // 并在微信每次显示它时继续压回去，避免整块动态背景盖住主题壁纸。
        for (className in dynamicBgClasses) {
            runCatching {
                val clazz = Class.forName(className, false, app.classLoader)
                clazz.reflekt().constructors().forEach { ctor ->
                    ctor.hookAfter {
                        if (isThemeActive()) {
                            (thisObject as? View)?.visibility = View.INVISIBLE
                        }
                    }
                }
                clazz.reflekt().firstMethodOrNull {
                    name = "setVisibility"
                    parameterCount = 1
                }?.hookBefore {
                    if (isThemeActive() && args.getOrNull(0) == View.VISIBLE) {
                        args[0] = View.INVISIBLE
                    }
                }
            }
        }
        // 切 Tab 时微信会把已关闭的磨砂层重新打开，造成原皮/模糊一闪；主题页上强制保持关闭。
        var frostedHookInstalled = false
        runCatching {
            val clazz = Class.forName("com.tencent.mm.ui.FrostedContentView", false, app.classLoader)
            val m = clazz.reflekt().firstMethodOrNull {
                name = "setFrostedEnabled"
                parameterCount = 1
            }
            m?.hookBefore {
                if (!isThemeActive()) return@hookBefore
                val v = thisObject as? View ?: return@hookBefore
                if (tabWallpapers.containsKey(v) && args.getOrNull(0) == true) {
                    args[0] = false
                }
            }
            frostedHookInstalled = m != null
        }
        WeLogger.d(
            TAG,
            "FrostedContentView 磨砂开关 hook：${if (frostedHookInstalled) "已安装" else "未找到方法"}",
        )
        // 新绑定的列表项/页面内容在 attach 前还不属于任何主题页，setBackground hook 认不出；
        // attach 后立刻补一次清底，保证第一帧就是主题风格，不闪原皮。
        runCatching {
            View::class.reflekt().firstMethodOrNull {
                name = "onAttachedToWindow"
                parameterCount = 0
            }?.hookAfter {
                if (!isThemeActive()) return@hookAfter
                val v = thisObject as? View ?: return@hookAfter
                // 大部分 View 根本没背景；先做 O(1) 快速排除，避免返回页面时逐个遍历祖先树造成卡顿。
                if (v.background == null) return@hookAfter
                if (v is TextView || v is ProgressBar || v is SeekBar || v is CompoundButton) return@hookAfter
                if (isInChatView(v)) return@hookAfter
                if (shouldTint(v)) runCatching { convertBackground(v) }
            }
        }
        overlayHooksInstalled = true
        WeLogger.d(TAG, "动态背景/多任务灰层 hook 已安装")
    }

    /**
     * 微信 8.0.80 的 Tab 页内容外面套了一层 `MMWeUIBounceView`（继承 [BOUNCE_VIEW_CLASS]）。
     * 它不用 View.background，而是自己在 draw 里画 `setBgColor` 写入的 ColorDrawable（默认白色）。
     * 这里把颜色 setter 在 LauncherUI 里统一改成 0，并主动清一次已写入的颜色。
     */
    private fun ensureBounceHooks() {
        ensureOverlayHooks()
        ensureBackgroundAlphaHooks()
        if (bounceHooksInstalled) return
        val app = HostApplication ?: return
        runCatching {
            val clazz = Class.forName(BOUNCE_VIEW_CLASS, false, app.classLoader)
            for (name in BOUNCE_COLOR_SETTERS) {
                runCatching {
                    clazz.reflekt().firstMethodOrNull {
                        this.name = name
                        parameterCount = 1
                    }?.hookBefore {
                        if (!isThemeActive()) return@hookBefore
                        val view = thisObject as? View ?: return@hookBefore
                        if (!isLauncherContext(view.context)) return@hookBefore
                        if (args.getOrNull(0) is Int) args[0] = 0
                    }
                }
            }
            // 下拉小程序时会换成 Drawable 背景（灰色遮罩/模糊底图），颜色 setter 拦不到。
            // 8.0.80 还会走 setM*/ByActionBar/ByNavigationBar 系列，全部替换成全透明，
            // 不能只压到背景透明度滑杆的 alpha——那会留一层灰罩住主题壁纸。
            for (name in BOUNCE_DRAWABLE_SETTERS) {
                runCatching {
                    clazz.reflekt().firstMethodOrNull {
                        this.name = name
                        parameterCount = 1
                    }?.hookBefore {
                        if (!isThemeActive()) return@hookBefore
                        val view = thisObject as? View ?: return@hookBefore
                        if (!isLauncherContext(view.context)) return@hookBefore
                        if (args.getOrNull(0) is Drawable) args[0] = ColorDrawable(0)
                    }
                }
            }
            // 最近页展开可能通过 translationY 完成（不会触发 layout/resume），
            // 这里在容器位移变化时补扫背景并重铺遮罩。
            runCatching {
                View::class.reflekt()
                    .firstMethodOrNull { name = "setTranslationY"; parameterCount = 1 }
                    ?.hookAfter {
                        if (!isThemeActive()) return@hookAfter
                        val view = thisObject as? View ?: return@hookAfter
                        if (isRecentScrimHost(view)) {
                            view.post {
                                if (isThemeActive() && view.isAttachedToWindow) {
                                    applyRecentScrim(view)
                                    rescanRecentPanel(view)
                                }
                            }
                        }
                    }
            }
            // 最近页容器：构造后铺半透明深灰遮罩；随后的布局/背景 setter 还会再兜底。
            for (className in arrayOf(
                "com.tencent.mm.plugin.taskbar.ui.TaskBarContainer",
                "com.tencent.mm.plugin.appbrand.widget.desktop.AppBrandDesktopContainerView",
            )) {
                runCatching {
                    val clazz = Class.forName(className, false, app.classLoader)
                    var hooked = 0
                    clazz.reflekt().constructors().forEach { ctor ->
                        ctor.hookAfter {
                            val v = thisObject as? View ?: return@hookAfter
                            watchRecentScrimHost(v)
                        }
                        hooked++
                    }
                    WeLogger.d(TAG, "最近页容器 hook 已安装：$className($hooked)")
                }.onFailure {
                    WeLogger.w(TAG, "最近页容器 hook 安装失败：$className（${it.message}）")
                }
            }
            // WeUIBounceViewV2.b(child, offset) 会把 J/K/L/M 里的 Drawable 直接
            // setBackground 到滚动子视图 G；即使 setter 被微信换路径绕过，这里每帧兜底清空，
            // 保证下拉/回弹过程中不会出现一层最近页背景盖在主题壁纸上。
            runCatching {
                clazz.reflekt().firstMethodOrNull {
                    this.name = "b"
                    parameterCount = 2
                }?.hookAfter {
                    if (!isThemeActive()) return@hookAfter
                    val bounce = thisObject as? View ?: return@hookAfter
                    if (!isLauncherContext(bounce.context)) return@hookAfter
                    val child = args.getOrNull(0) as? View ?: return@hookAfter
                    if (!isRecentScrimHost(child) && child.background != null) {
                        child.background = null
                    }
                }
            }
            bounceHooksInstalled = true
            WeLogger.d(TAG, "下拉回弹背景 hook 已安装")
        }.onFailure {
            WeLogger.d(TAG, "下拉回弹背景 hook 安装失败：${it.message}")
        }
    }

    private fun clearBounceBackground(page: ViewGroup) {
        val bounce = findBounceView(page) ?: return
        for (name in BOUNCE_COLOR_SETTERS) {
            runCatching {
                bounce.javaClass.getMethod(name, Integer.TYPE).invoke(bounce, 0)
            }
        }
    }

    /** 沿 ContextWrapper 链确认是不是 LauncherUI（View.context 可能被主题包装）。 */
    private fun isLauncherContext(context: Context?): Boolean {
        var current: Context? = context
        var depth = 0
        while (current != null && depth++ < 8) {
            if (current.javaClass.name == LAUNCHER_UI_CLASS) return true
            current = (current as? ContextWrapper)?.baseContext
        }
        return false
    }

    private fun findBounceView(page: ViewGroup): View? {
        var found: View? = null
        fun walk(v: View, depth: Int) {
            if (found != null || depth > 8) return
            if (v.javaClass.name == "com.tencent.mm.ui.widget.pulldown.MMWeUIBounceView") {
                found = v
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(page, 0)
        return found
    }

    private fun applyChatBackground(activity: Activity) {
        val decor = activity.window?.decorView as? ViewGroup ?: return
        var visited = 0
        fun walk(v: View, depth: Int) {
            if (visited >= 6000 || depth > 40) return
            visited++
            if (v is ImageView && v.javaClass.name == CHAT_BG_VIEW_CLASS) {
                runCatching { applyChatWallpaperTo(v) }
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(decor, 0)
    }

    private fun applyChatWallpaperTo(iv: ImageView) {
        if (!isThemeActive()) return
        val theme = currentTheme() ?: return
        val src = wallpaperSource()
        if (!chatBackgrounds.containsKey(iv)) {
            chatBackgrounds[iv] = ChatBgBackup(iv.drawable, iv.imageAlpha)
            WeLogger.d(TAG, "聊天背景已接管")
        }
        val bitmap = wallpaperBitmapFor(src)
        if (bitmap != null) iv.setImageBitmap(bitmap)
        else iv.setImageDrawable(ColorDrawable(theme.previewColor.toInt()))
        iv.imageAlpha = 255
    }

    private fun restoreChatBackgrounds() {
        chatBackgrounds.entries.toList().forEach { (iv, backup) ->
            runCatching {
                iv.setImageDrawable(backup.drawable)
                iv.imageAlpha = backup.imageAlpha
            }
        }
        chatBackgrounds.clear()
    }

    /**
     * 恢复默认：清空主题 id、还原壁纸层/页面原背景/聊天背景、还原应用主题前的气泡文件。
     *
     * 三件事必须一起做，缺一条就会出现「点了恢复默认，气泡还在」：
     * 1. 还原气泡文件（用户原本没有则删掉主题气泡）；
     * 2. 把当前已经渲染出来的气泡 View 换回原背景；
     * 3. 移除四 Tab 壁纸层、还原被清空的页面背景与聊天背景。
     */
    private fun restoreDefault() {
        try {
            restoreBubbleBackup()
            // 气泡由 CustomMessageBubbles 统一绘制并记录原背景，这里让它把已渲染的视图换回去。
            // （原来 ThemeStore 自己也有一份 painter + paintedBubbles，但只有「主题商城」
            //  开关本身处于启用时才会注册监听；用户通常只开「自定义消息气泡」，那份记录永远是空的，
            //  于是「恢复默认」还原不了任何一个气泡。）
            CustomMessageBubbles.resetPaintedBubbles()
            // 若用户本来自定义过气泡（有备份），上面只是换回原生背景，
            // 还需要重绑一次让「自定义消息气泡」把它们自己的气泡重新贴上去。
            WeChatMessageViewApi.refreshChattingList()
            activeThemeId = ""
            removeTabWallpapers()
            restorePageBackgrounds()
            restoreChatBackgrounds()
            wallpaperBitmapPath = null
            wallpaperBitmap = null
            // 主题商城恢复默认不影响 TabTheme：它仍启用时按它的图片继续铺；否则保持原样。
            if (isThemeActive()) applyThemeToAllLive()
        } catch (e: Throwable) {
            WeLogger.e(TAG, "restoreDefault 异常", e)
        }
    }

/** 通过 ActivityThread.mActivities 获取进程内所有存活 Activity。 */
    private fun liveActivities(): List<Activity> = try {
        val atClass = Class.forName("android.app.ActivityThread")
        val at = atClass.getDeclaredMethod("currentActivityThread").invoke(null)
        val activitiesField = atClass.getDeclaredField("mActivities")
        activitiesField.isAccessible = true
        val activities = activitiesField.get(at) as? Map<*, *> ?: return emptyList()
        buildList {
            for (record in activities.values) {
                val activity = record?.javaClass?.getDeclaredField("activity")
                    ?.apply { isAccessible = true }
                    ?.get(record) as? Activity ?: continue
                if (activity.isFinishing || activity.isDestroyed) continue
                add(activity)
            }
        }
    } catch (e: Throwable) {
        WeLogger.d(TAG, "liveActivities 失败：${e.message}")
        emptyList()
    }

    /**
     * 滑杆即时生效：只改控件底衬的 alpha，壁纸与聊天背景始终保持不透明。
     * 滑杆越高 → 底衬越透明 → 壁纸越明显。
     */
    private fun updateAlphaOnLive(alpha: Float) {
        val bgAlpha = 255 - (alpha.coerceIn(0f, 1f) * 255).toInt().coerceIn(0, 255)
        tabWallpapers.entries.forEach { (page, drawable) ->
            val alpha = tabWallpaperAlpha(pageIndexes[page] ?: 0)
            runCatching { drawable.alpha = alpha }
        }
        appliedBackgrounds.entries.toList().forEach { (view, drawable) ->
            val original = originalBgAlpha[view] ?: 255
            runCatching {
                drawable.alpha = if (zeroedBackgrounds.containsKey(drawable)) 0
                else minOf(original, bgAlpha)
            }
        }
        chatBackgrounds.keys.forEach { iv ->
            runCatching { iv.imageAlpha = 255 }
        }
    }

    // ══════════════════════════════════════════════════════════
    // 气泡备份/恢复（应用主题前先备份用户原有气泡，恢复默认时还原）
    // ══════════════════════════════════════════════════════════
    /**
     * 应用主题前先备份用户原有气泡。
     *
     * 三种情形要分开记：
     * - 模块 assets 里有 left/right → 各自复制进备份目录；
     * - 一个都没有（用户原本就用微信默认气泡）→ 写 [NO_BUBBLE_MARKER] 标记，
     *   恢复默认时据此**删除**主题气泡，否则主题气泡会留在原地继续生效；
     * - 备份目录里已有内容（或已有标记）→ 说明是重复应用，保留第一次的备份。
     */
    private fun backupExistingBubbles() {
        try {
            val dir = backupBubbleDir
            if (dir.listDirectoryEntries().isNotEmpty()) return
            val left = KnownPaths.moduleAssets / LEFT_BUBBLE_FILE
            val right = KnownPaths.moduleAssets / RIGHT_BUBBLE_FILE
            var copied = false
            if (left.exists()) {
                Files.copy(left, dir / LEFT_BUBBLE_FILE, StandardCopyOption.REPLACE_EXISTING)
                copied = true
            }
            if (right.exists()) {
                Files.copy(right, dir / RIGHT_BUBBLE_FILE, StandardCopyOption.REPLACE_EXISTING)
                copied = true
            }
            if (!copied) Files.write(dir / NO_BUBBLE_MARKER, ByteArray(0))
        } catch (e: Throwable) { WeLogger.w(TAG, "备份气泡异常", e) }
    }

    private fun restoreBubbleBackup() {
        try {
            val dir = backupBubbleDir
            val left = dir / LEFT_BUBBLE_FILE
            val right = dir / RIGHT_BUBBLE_FILE
            val hasBackup = left.exists() || right.exists()
            // 没有可还原的用户气泡（应用主题前本来就用微信默认气泡，或备份目录已丢失）
            // → 删掉主题气泡并关掉开关。否则「恢复默认」之后气泡样式还挂在消息上。
            if (!hasBackup) {
                runCatching { (KnownPaths.moduleAssets / LEFT_BUBBLE_FILE).toFile().takeIf { it.exists() }?.delete() }
                runCatching { (KnownPaths.moduleAssets / RIGHT_BUBBLE_FILE).toFile().takeIf { it.exists() }?.delete() }
                WePrefs.putBool(CUSTOM_BUBBLES_PREF_KEY, false)
                // 同理：pref 关掉不等于运行时关掉，否则「恢复默认」后气泡还在，
                // 要等重启微信才消失。
                if (CustomMessageBubbles.isEnabled) {
                    CustomMessageBubbles.isEnabled = false
                    WeLogger.i(TAG, "已同时关闭「自定义消息气泡」")
                }
            }
            if (left.exists()) Files.copy(left, KnownPaths.moduleAssets / LEFT_BUBBLE_FILE, StandardCopyOption.REPLACE_EXISTING)
            if (right.exists()) Files.copy(right, KnownPaths.moduleAssets / RIGHT_BUBBLE_FILE, StandardCopyOption.REPLACE_EXISTING)
            runCatching { dir.toFile().deleteRecursively() }
        } catch (e: Throwable) { WeLogger.w(TAG, "还原气泡异常", e) }
    }

    // ══════════════════════════════════════════════════════════
    // 设置 UI：主题商城（入口：wcx 设置 → 设置 → 微信主题）
    // ══════════════════════════════════════════════════════════
    override fun onClick(context: ComponentActivity) {
        try {
            // 用户主动打开面板时必然有 Activity —— 顺便把「启动早期没注册上」的回调和主题补一次。
            ensureCallbacks()
            ensureRestored("打开主题商城")
            ensureAllBuiltinExtracted()
            showComposeDialog(context) {
                var currentId by remember { mutableStateOf(activeThemeId) }
                var opacity by remember { mutableStateOf(overlayOpacityPct.coerceIn(5, 100)) }
                AlertDialogContent(
                    title = { Text("主题商城") },
                    text = {
                        DefaultColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text("六款卡通主题：一键应用主页四页与聊天背景壁纸，并匹配对应气泡", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(6.dp))
                            builtinThemes.forEach { theme ->
                                ThemeRow(
                                    theme = theme,
                                    active = currentId == theme.id,
                                    onApply = {
                                        applyThemeInternal(theme.id)
                                        currentId = theme.id
                                        updateAlphaOnLive(opacity / 100f)
                                    }
                                )
                                Spacer(Modifier.height(4.dp))
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "界面透明度 ${opacity}%",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(end = 8.dp)
                                )
                                Slider(
                                    value = opacity.toFloat(),
                                    onValueChange = {
                                        opacity = it.toInt().coerceIn(5, 100)
                                        overlayOpacityPct = opacity
                                        updateAlphaOnLive(opacity / 100f)
                                    },
                                    valueRange = 5f..100f,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Row {
                                TextButton(onClick = {
                                    restoreDefault()
                                    currentId = ""
                                    showToast(context, "已恢复默认主题")
                                }) { Text("恢复默认主题") }
                            }
                        }
                    },
                    dismissButton = { TextButton(onDismiss) { Text("取消") } },
                    confirmButton = {
                        Button(onClick = onDismiss) { Text("关闭") }
                    }
                )
            }
        } catch (e: Throwable) {
            WeLogger.e(TAG, "onClick 异常", e)
            showToast(context, "主题商城打开失败")
        }
    }

    /**
     * 类初始化就把「恢复」链路挂上。
     *
     * [onEnable] 只在「主题商城」这个开关被用户打开时才执行，而它默认是关的 ——
     * 用户通常是直接从设置页的「主题工坊」入口进来（[onClick] 不检查开关），
     * 于是 `onEnable` 从来没跑过。结果就是：应用主题当下有效，**重启微信后壁纸全没了**。
     * 这里不依赖开关，只要类被 features 列表实例化就注册回调。
     *
     * 放在文件靠后位置是有意的：Kotlin 按声明顺序初始化，[activityCallbacks] 等属性
     * 必须先就位，`init` 里引用它们才安全。
     */
    init {
        runCatching {
            ensureCallbacks()
            ensureRestored("类初始化")
        }.onFailure { WeLogger.w(TAG, "初始化恢复链路异常", it) }
    }

    @Composable
    private fun ThemeRow(theme: ThemeInfo, active: Boolean, onApply: () -> Unit) {
        val thumbFile = remember(theme.id) { builtinWallpaperFile(theme).toFile().takeIf { it.exists() } }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ComposeColor(theme.previewColor))
            ) {
                if (thumbFile != null) {
                    AsyncImage(
                        model = thumbFile,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().size(44.dp)
                    )
                }
            }
            Text(
                text = theme.name + (if (active) "（使用中）" else ""),
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
            )
            Button(onClick = onApply) { Text(if (active) "已应用" else "应用") }
        }
    }
}