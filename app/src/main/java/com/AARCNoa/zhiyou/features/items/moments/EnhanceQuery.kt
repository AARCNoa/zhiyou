package com.AARCNoa.zhiyou.features.items.moments

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.AARCNoa.zhiyou.BuildConfig
import com.AARCNoa.zhiyou.features.api.core.WeDatabaseApi
import com.AARCNoa.zhiyou.features.api.core.WeDatabaseListenerApi
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.OverlayFeature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.preferences.WePrefs
import com.AARCNoa.zhiyou.ui.content.AlertDialogContent
import com.AARCNoa.zhiyou.ui.content.ScrimDialog
import com.AARCNoa.zhiyou.ui.content.TextButton
import com.AARCNoa.zhiyou.ui.style.WxPalette
import com.AARCNoa.zhiyou.ui.utils.showComposeDialog
import com.AARCNoa.zhiyou.utils.WeLogger
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClassOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Switch

@Feature(name = "朋友圈万年历", categories = ["朋友圈"], description = "按日期查看朋友圈历史，并自动缓存图片与视频")
object EnhanceQuery : SwitchFeature(), WeDatabaseListenerApi.IQueryListener, OverlayFeature {

    private const val TAG = "EnhanceQuery"

    private const val OVERLAY_TAG = "zhiyou_moments_history"

    private const val CALENDAR_TAG = "zhiyou_moments_calendar"

    private const val PREF_CACHE_ALL_MEDIA = "enhance_query_cache_all_media"

    private const val MOMENTS_UI = "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI"

    private val cacheAllRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    private const val FLUTTER_ACTIVITY = "com.tencent.mm.plugin.flutter.ui.MMFlutterViewActivity"

    /** 8.0.80 联系人朋友圈常见入口（原生）。 */
    private const val SNS_BROWSE_UI = "com.tencent.mm.plugin.sns.ui.SnsBrowseUI"

    /** 8.0.80 部分账号/灰度仍是原生联系人朋友圈页。 */
    private const val SNS_USER_UI = "com.tencent.mm.plugin.sns.ui.SnsUserUI"

    @Volatile
    private var currentProfileUser: String? = null

    private var overlayButton: TextView? = null
    private var overlayHost: Activity? = null
    private var overlayWindowManager: WindowManager? = null

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
        installOverlayHook()
        installMomentsUiHook()
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        overlayHost?.let { detachOverlay(it) }
        currentProfileUser = null
    }

    override fun onQuery(sql: String): String? {
        // 这个查询正是「当前打开的联系人朋友圈」发起的，
        // 从 WHERE SnsInfo.userName='wxid_xxx' 里直接拿到当前对象，比 intent extras 可靠。
        captureProfileUser(sql)
        val rewritten = rewriteSql(sql)
        return if (rewritten != sql) rewritten else null
    }

    private fun captureProfileUser(sql: String) {
        if (!sql.contains("SnsInfo.userName", ignoreCase = true)) return
        val match = Regex(
            """SnsInfo\.userName\s*=\s*(['"])([^'"]+)\1""",
            RegexOption.IGNORE_CASE,
        ).find(sql) ?: return
        val user = match.groupValues[2]
        if (user.length in 3..64 && !user.contains(' ') && !user.contains('\'')) {
            if (user != currentProfileUser) {
                WeLogger.d(TAG, "profile user captured from sql: $user")
                currentProfileUser = user
            }
        }
    }

    /**
     * 只增强「某个联系人的朋友圈」查询（H3/L4/A1，带 WHERE SnsInfo.userName=）。
     *
     * 原实现把 `(sourceType & 2 != 0 )` 的替换放在 userName 判断之外，
     * 导致主时间线（z4/X1/s4 等）也被改成 1=1，把没有正文/详情的
     * 撤回或本地残留行塞进主列表：主页能看到缩略图，点进详情却是空的。
     */
    private fun rewriteSql(sql: String): String {
        if (!sql.contains("select *,rowid from SnsInfo", false)) return sql
        if (!sql.contains("WHERE SnsInfo.userName=", false)) return sql

        return sql
            .replace(SOURCE_TYPE_FILTER, SOURCE_TYPE_FILTER_ENHANCED)
            .replace("(snsId >= ", "(1=1 or snsId >= ")
            .replace("(sourceType & 2 != 0 )", "(1=1)")
    }

    // ==================== 原生悬浮入口 ====================

    /**
     * 8.0.80 联系人朋友圈可能是 Flutter（MMFlutterViewActivity），
     * 也可能是原生 SnsBrowseUI / SnsUserUI；原生 ListView 适配器 hook 不到。
     * 这里在 Activity window 上放一个「历史」悬浮按钮，
     * 点开由模块自己渲染被拦截/私密的历史动态。
     */
    private fun installOverlayHook() {
        hookOverlayActivity(FLUTTER_ACTIVITY)
        hookOverlayActivity(SNS_BROWSE_UI)
        hookOverlayActivity(SNS_USER_UI)
    }

    /** 联系人朋友圈可能是 Flutter，也可能是原生 SnsUserUI，两个入口都挂。 */
    private fun hookOverlayActivity(className: String) {
        val clazz = className.toClassOrNull() ?: run {
            WeLogger.w(TAG, "$className not found, overlay skipped")
            return
        }
        runCatching {
            clazz.reflekt().firstMethod { name = "onResume" }.hookAfter {
                val activity = thisObject as? Activity ?: return@hookAfter
                // Flutter/原生页的 window token 在 onResume 时可能还没就绪，延后一点再挂。
                activity.window?.decorView?.postDelayed({
                    runCatching { attachOverlay(activity) }
                }, 300)
            }
            clazz.reflekt().firstMethod { name = "onPause" }.hookBefore {
                val activity = thisObject as? Activity ?: return@hookBefore
                detachOverlay(activity)
            }
        }.onFailure { WeLogger.w(TAG, "overlay hook failed for $className", it) }
    }

    /** 朋友圈主时间线：在「发布动态」按钮左侧放「万年历」入口，并按需启动全量缓存。 */
    private fun installMomentsUiHook() {
        val clazz = MOMENTS_UI.toClassOrNull() ?: run {
            WeLogger.w(TAG, "ImproveSnsTimelineUI not found")
            return
        }
        runCatching {
            clazz.reflekt().firstMethod { name = "onResume" }.hookAfter {
                val activity = thisObject as? Activity ?: return@hookAfter
                activity.window?.decorView?.postDelayed({
                    runCatching { attachCalendarButton(activity) }
                    runCatching { startCacheAllIfNeeded(activity.applicationContext) }
                }, 300)
            }
            clazz.reflekt().firstMethod { name = "onPause" }.hookBefore {
                (thisObject as? Activity)?.let { detachCalendarButton(it) }
            }
        }.onFailure { WeLogger.w(TAG, "moments ui hook failed", it) }
    }

    private fun attachCalendarButton(activity: Activity) {
        val root = activity.window?.decorView as? ViewGroup ?: return
        root.findViewWithTag<View>(CALENDAR_TAG)?.let { return }

        val density = activity.resources.displayMetrics.density
        val button = TextView(activity).apply {
            tag = CALENDAR_TAG
            text = "万年历"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(
                (10 * density).toInt(),
                (6 * density).toInt(),
                (10 * density).toInt(),
                (6 * density).toInt(),
            )
            background = GradientDrawable().apply {
                setColor(0xCC1A1A1A.toInt())
                cornerRadius = 16 * density
            }
            elevation = 4 * density
            setOnClickListener { showCalendarDialog(activity) }
        }
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        )
        runCatching { root.addView(button, lp) }
        // 进页面时标题栏可能还没完成布局，锚点可能暂时找不到，做几次短重试。
        val retry = object : Runnable {
            var attempts = 0
            override fun run() {
                val anchored = positionCalendarButton(activity, root, button, lp)
                if (!anchored && attempts < 6 &&
                    root.findViewWithTag<View>(CALENDAR_TAG) === button
                ) {
                    attempts++
                    root.postDelayed(this, 200)
                }
            }
        }
        root.post(retry)
    }

    /** 以右上角「发布动态」按钮为锚点，把「万年历」放在它左边，适配任意分辨率。 */
    private fun positionCalendarButton(
        activity: Activity,
        root: ViewGroup,
        button: TextView,
        lp: FrameLayout.LayoutParams,
    ): Boolean {
        val density = activity.resources.displayMetrics.density
        val anchor = findPublishAnchor(root)
        button.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val location = IntArray(2)
        val rootLocation = IntArray(2)
        root.getLocationInWindow(rootLocation)
        if (anchor != null) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.rightMargin = 0
            anchor.getLocationInWindow(location)
            // 换算成相对 decorView 的坐标，避免状态栏/导航栏导致偏移
            val anchorLeft = location[0] - rootLocation[0]
            val anchorTop = location[1] - rootLocation[1]
            lp.leftMargin = (anchorLeft - button.measuredWidth - (8 * density).toInt())
                .coerceAtLeast((8 * density).toInt())
            lp.topMargin = (anchorTop + (anchor.height - button.measuredHeight) / 2)
                .coerceAtLeast(0)
        } else {
            lp.gravity = Gravity.TOP or Gravity.END
            lp.rightMargin = (64 * density).toInt()
            lp.topMargin = (48 * density).toInt()
        }
        button.layoutParams = lp
        button.requestLayout()
        if (BuildConfig.DEBUG) {
            WeLogger.d(
                TAG,
                "calendar anchor=${anchor?.javaClass?.name} x=${location[0]} y=${location[1]} " +
                    "w=${anchor?.width} h=${anchor?.height}",
            )
        }
        return anchor != null
    }

    private fun findPublishAnchor(root: ViewGroup): View? {
        val screenWidth = root.width.takeIf { it > 0 } ?: root.resources.displayMetrics.widthPixels
        val topLimit = (root.height.takeIf { it > 0 } ?: root.resources.displayMetrics.heightPixels) / 4
        var best: View? = null
        var bestRight = 0
        fun walk(view: View) {
            if (view.visibility == View.VISIBLE && view.isShown &&
                view.width > 0 && view.height > 0
            ) {
                val location = IntArray(2)
                view.getLocationInWindow(location)
                val right = location[0] + view.width
                val top = location[1]
                val candidate = (view.isClickable || view is android.widget.ImageView) &&
                    view.width < screenWidth * 0.35
                if (candidate && top < topLimit && right > screenWidth * 0.6 && right <= screenWidth) {
                    if (right > bestRight) {
                        bestRight = right
                        best = view
                    }
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    walk(view.getChildAt(index))
                }
            }
        }
        walk(root)
        return best
    }

    private fun detachCalendarButton(activity: Activity) {
        val root = activity.window?.decorView as? ViewGroup ?: return
        root.findViewWithTag<View>(CALENDAR_TAG)?.let { runCatching { root.removeView(it) } }
    }

    private fun attachOverlay(activity: Activity) {
        val root = activity.window?.decorView as? ViewGroup ?: return
        extractProfileUser(activity)?.let { currentProfileUser = it }
        WeLogger.d(
            TAG,
            "overlay page: ${activity.javaClass.name} user=$currentProfileUser " +
                "extras=${activity.intent?.extras}",
        )
        if (overlayHost === activity && overlayButton != null) return
        detachOverlay(overlayHost ?: activity)

        val density = activity.resources.displayMetrics.density
        val button = TextView(activity).apply {
            tag = OVERLAY_TAG
            text = "历史"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(
                (12 * density).toInt(),
                (7 * density).toInt(),
                (12 * density).toInt(),
                (7 * density).toInt(),
            )
            background = GradientDrawable().apply {
                setColor(0xCC1A1A1A.toInt())
                cornerRadius = 18 * density
            }
            elevation = 6 * density
            setOnClickListener { showHistoryDialog(activity) }
        }

        // Flutter 页面的 FlutterView 是 SurfaceView，直接挂 decorView 会被它盖住；
        // 用 TYPE_APPLICATION_PANEL 挂到 Activity window 上，才能显示在最上层。
        var attached = false
        val wm = activity.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null) {
            runCatching {
                val token = root.windowToken ?: activity.window?.attributes?.token
                val winLp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.END or Gravity.BOTTOM
                    x = (16 * density).toInt()
                    y = (180 * density).toInt()
                    this.token = token
                    windowAnimations = 0
                }
                wm.addView(button, winLp)
                overlayWindowManager = wm
                attached = true
            }.onFailure { WeLogger.w(TAG, "overlay window attach failed, fallback decor", it) }
        }
        if (!attached) {
            val lp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.BOTTOM,
            ).apply {
                rightMargin = (16 * density).toInt()
                bottomMargin = (180 * density).toInt()
            }
            val added = runCatching { root.addView(button, lp) }.isSuccess
            if (!added) {
                WeLogger.w(TAG, "overlay decor attach failed")
                return
            }
        }
        overlayButton = button
        overlayHost = activity
    }

    private fun extractProfileUser(activity: Activity): String? {
        val intent = activity.intent
        val extras = intent?.extras
        if (extras != null) {
            // 诊断：把 extras 的每个键值都打出来，确认 Flutter 页面把谁传进来了
            if (BuildConfig.DEBUG) {
                runCatching {
                    for (key in extras.keySet()) {
                        WeLogger.d(TAG, "extra $key=${extras.get(key)}")
                    }
                }
            }
            for (key in listOf(
                "wxid", "username", "userName", "user_name",
                "snsUserName", "sns_user_name", "snsUserNameV2",
            )) {
                val value = runCatching { extras.getString(key) }.getOrNull()
                if (!value.isNullOrBlank() && value.startsWith("wxid_")) return value
            }
            for (key in extras.keySet()) {
                val raw = runCatching { extras.get(key) }.getOrNull()?.toString() ?: continue
                Regex("wxid_[A-Za-z0-9_-]+").find(raw)?.let { return it.value }
            }
        }
        // 兜底：扫描 Activity 的 String 字段（Flutter 路由参数有时存在成员变量里）
        var clazz: Class<*>? = activity.javaClass
        while (clazz != null && clazz != Activity::class.java) {
            for (field in clazz.declaredFields) {
                if (field.type != String::class.java) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(activity) as? String
                }.getOrNull() ?: continue
                Regex("wxid_[A-Za-z0-9_-]+").find(value)?.let { return it.value }
            }
            clazz = clazz.superclass
        }
        return null
    }

    private fun detachOverlay(activity: Activity) {
        // 清理旧版本直接挂 decorView 的残留
        activity.window?.decorView?.findViewWithTag<View>(OVERLAY_TAG)?.let { view ->
            (view.parent as? ViewGroup)?.let { parent -> runCatching { parent.removeView(view) } }
        }
        if (overlayHost !== activity) return
        overlayButton?.let { button ->
            (button.parent as? ViewGroup)?.let { parent -> runCatching { parent.removeView(button) } }
            overlayWindowManager?.let { wm -> runCatching { wm.removeView(button) } }
        }
        overlayButton = null
        overlayHost = null
        overlayWindowManager = null
    }

    // ==================== 历史列表 ====================

    @Composable
    override fun Overlay(onDismiss: () -> Unit) {
        val context = LocalContext.current
        var cacheAll by remember {
            mutableStateOf(WePrefs.getBoolOrDef(PREF_CACHE_ALL_MEDIA, true))
        }
        ScrimDialog(
            show = true,
            onDismissRequest = onDismiss,
            title = "朋友圈万年历",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "默认缓存所有图片和视频",
                        color = WxPalette.textPrimary(),
                    )
                    Text(
                        "关闭后只在打开历史时按需缓存",
                        fontSize = 11.sp,
                        color = WxPalette.textSecondary(),
                    )
                }
                Switch(checked = cacheAll, onCheckedChange = { checked ->
                    cacheAll = checked
                    WePrefs.putBool(PREF_CACHE_ALL_MEDIA, checked)
                    if (checked) startCacheAllIfNeeded(context)
                })
            }
            Spacer(Modifier.height(8.dp))
            Text("缓存路径", fontSize = 12.sp, color = WxPalette.textSecondary())
            Text(
                mediaCachePathForDisplay(context),
                fontSize = 11.sp,
                color = WxPalette.textTertiary(),
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    }

    /** 设置页可能开在模块应用里，路径统一显示微信宿主的缓存目录。 */
    private fun mediaCachePathForDisplay(context: Context): String {
        val hostBase = runCatching {
            context.createPackageContext("com.tencent.mm", 0).externalCacheDir
        }.getOrNull()
        val base = hostBase ?: context.externalCacheDir ?: context.cacheDir
        return File(base, "wxastore/media").absolutePath
    }

    private fun startCacheAllIfNeeded(context: Context) {
        if (!WePrefs.getBoolOrDef(PREF_CACHE_ALL_MEDIA, true)) return
        if (!cacheAllRunning.compareAndSet(false, true)) return
        Thread {
            try {
                cacheAllMomentsMedia(context)
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                WeLogger.w(TAG, "cache all media failed", e)
            } finally {
                cacheAllRunning.set(false)
            }
        }.start()
    }

    private fun showHistoryDialog(context: Context) {
        val profileUser = currentProfileUser
        showComposeDialog(context) {
            var entries by remember { mutableStateOf<List<HistoryEntry>>(emptyList()) }
            var loading by remember { mutableStateOf(true) }
            var displayName by remember { mutableStateOf<String?>(null) }

            LaunchedEffect(Unit) {
                if (!profileUser.isNullOrBlank()) {
                    displayName = withContext(Dispatchers.IO) {
                        runCatching { WeDatabaseApi.getDisplayName(profileUser) }.getOrNull()
                    }
                }
                entries = withContext(Dispatchers.IO) { loadHistory(context, profileUser) }
                loading = false
                launch(Dispatchers.IO) { prefetchHistoryMedia(context, entries) }
            }

            val titleName = displayName?.takeIf { it.isNotBlank() } ?: profileUser
            AlertDialogContent(
                title = {
                    Text(
                        if (titleName.isNullOrBlank()) "本地朋友圈历史"
                        else "本地朋友圈历史 · $titleName",
                    )
                },
                text = {
                    when {
                        loading -> Text("读取中…")
                        entries.isEmpty() -> Text(
                            if (profileUser.isNullOrBlank()) "没有拦截到的历史动态"
                            else "当前联系人没有消失或拦截的朋友圈",
                        )
                        else -> LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                            items(entries) { entry ->
                                HistoryRow(entry)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { dialog.dismiss() }) {
                        Text("关闭")
                    }
                },
            )
        }
    }

    private fun showCalendarDialog(activity: Activity) {
        showComposeDialog(activity) {
            AlertDialogContent(
                title = { Text("朋友圈万年历") },
                text = {
                    CalendarBody { year, month, day ->
                        dialog.dismiss()
                        jumpToDate(activity, year, month, day)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { dialog.dismiss() }) { Text("关闭") }
                },
            )
        }
    }

    @Composable
    private fun CalendarBody(onPick: (year: Int, month: Int, day: Int) -> Unit) {
        val today = remember { java.util.Calendar.getInstance() }
        var year by remember { mutableStateOf(today.get(java.util.Calendar.YEAR)) }
        var month by remember { mutableStateOf(today.get(java.util.Calendar.MONTH)) }

        val maxDay = remember(year, month) {
            java.util.Calendar.getInstance().apply {
                clear()
                set(year, month, 1)
            }.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
        }
        val firstOffset = remember(year, month) {
            java.util.Calendar.getInstance().apply {
                clear()
                set(year, month, 1)
            }.let { (it.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7 }
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = {
                    if (month == 0) {
                        month = 11
                        year -= 1
                    } else {
                        month -= 1
                    }
                }) { Text("‹") }
                Text("${year}年${month + 1}月", fontSize = 16.sp)
                TextButton(onClick = {
                    if (month == 11) {
                        month = 0
                        year += 1
                    } else {
                        month += 1
                    }
                }) { Text("›") }
            }
            Row(Modifier.fillMaxWidth()) {
                listOf("一", "二", "三", "四", "五", "六", "日").forEach { label ->
                    Text(
                        label,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
            for (row in 0 until 6) {
                Row(Modifier.fillMaxWidth()) {
                    for (column in 0 until 7) {
                        val cell = row * 7 + column
                        val day = cell - firstOffset + 1
                        if (day in 1..maxDay) {
                            val isToday = year == today.get(java.util.Calendar.YEAR) &&
                                month == today.get(java.util.Calendar.MONTH) &&
                                day == today.get(java.util.Calendar.DAY_OF_MONTH)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(36.dp)
                                    .clickable { onPick(year, month, day) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    day.toString(),
                                    fontSize = 13.sp,
                                    color = if (isToday) ComposeColor(0xFF07C160)
                                    else ComposeColor.Unspecified,
                                )
                            }
                        } else {
                            Spacer(Modifier.weight(1f).height(36.dp))
                        }
                    }
                }
            }
        }
    }

    private fun jumpToDate(activity: Activity, year: Int, month: Int, day: Int) {
        val calendar = java.util.Calendar.getInstance().apply {
            clear()
            set(year, month, day, 0, 0, 0)
        }
        val start = calendar.timeInMillis / 1000
        calendar.add(java.util.Calendar.DAY_OF_MONTH, 1)
        val end = calendar.timeInMillis / 1000
        if (scrollTimelineTo(activity, start, end)) return
        // 目标日期不在已加载窗口里：滚到底让微信加载更早的朋友圈，再试几次
        val savedPosition = findTimelineView(activity)?.let { firstVisiblePosition(it) } ?: -1
        pumpTimelineUntil(activity, start, end, 0, -1, 0) {
            // 没找到就恢复原位置，别把用户丢在列表底部
            if (savedPosition >= 0) {
                findTimelineView(activity)?.let { view ->
                    runCatching {
                        view.javaClass.getMethod("scrollToPosition", Int::class.java)
                            .invoke(view, savedPosition)
                    }
                }
            }
            showDayHistoryDialog(activity, start, end, month, day)
        }
    }

    /** 列表里没有目标日期时，反复滚到底触发加载，直到找到或无新数据。 */
    private fun pumpTimelineUntil(
        activity: Activity,
        start: Long,
        end: Long,
        attempt: Int,
        lastCount: Int,
        stagnant: Int,
        onGiveUp: () -> Unit,
    ) {
        if (activity.isFinishing || attempt >= 20) {
            onGiveUp()
            return
        }
        val timeline = findTimelineView(activity)
        if (timeline == null) {
            onGiveUp()
            return
        }
        val count = adapterCount(timeline)
        val nextStagnant = if (count == lastCount) stagnant + 1 else 0
        if (nextStagnant >= 5) {
            onGiveUp()
            return
        }
        runCatching {
            if (timeline is android.widget.ListView) {
                timeline.setSelection((count - 1).coerceAtLeast(0))
            } else {
                timeline.javaClass.getMethod("scrollToPosition", Int::class.java)
                    .invoke(timeline, (count - 1).coerceAtLeast(0))
                // 有些列表只有手指/惯性滚动才触发加载更多
                timeline.javaClass.getMethod("scrollBy", Int::class.java, Int::class.java)
                    .invoke(timeline, 0, timeline.height * 2)
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({
            if (scrollTimelineTo(activity, start, end)) return@postDelayed
            pumpTimelineUntil(activity, start, end, attempt + 1, count, nextStagnant, onGiveUp)
        }, 900)
    }

    private fun showDayHistoryDialog(
        activity: Activity,
        start: Long,
        end: Long,
        month: Int,
        day: Int,
    ) {
        showComposeDialog(activity) {
            var entries by remember { mutableStateOf<List<HistoryEntry>>(emptyList()) }
            var loading by remember { mutableStateOf(true) }
            LaunchedEffect(Unit) {
                entries = withContext(Dispatchers.IO) {
                    loadHistory(
                        activity,
                        null,
                        includeNormal = true,
                        fromTime = start,
                        toTime = end,
                    )
                }
                loading = false
            }
            AlertDialogContent(
                title = { Text("${month + 1}月${day}日朋友圈") },
                text = {
                    when {
                        loading -> Text("读取中…")
                        entries.isEmpty() -> Text("当天没有本地记录")
                        else -> LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                            items(entries) { entry -> HistoryRow(entry) }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { dialog.dismiss() }) { Text("关闭") }
                },
            )
        }
    }

    private fun collectListViews(activity: Activity): List<View> {
        val root = activity.window?.decorView as? ViewGroup ?: return emptyList()
        val views = mutableListOf<View>()
        fun walk(view: View) {
            // 不能直接 Class.forName(RecyclerView)：模块 classloader 里可能没有宿主类，
            // 一旦抛异常整个遍历就会中断。
            if (view is android.widget.ListView || isRecyclerLike(view)) {
                views.add(view)
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        runCatching { walk(root) }
        return views
    }

    private fun timelineWeight(view: View): Int {
        var bonus = 0
        var clazz: Class<*>? = view.javaClass
        while (clazz != null) {
            if (clazz.name.contains("ImproveRecyclerView")) {
                bonus = 100000
                break
            }
            clazz = clazz.superclass
        }
        return bonus + adapterCount(view).coerceAtLeast(0)
    }

    private fun findTimelineView(activity: Activity): View? =
        collectListViews(activity).maxByOrNull { timelineWeight(it) }

    private fun adapterCount(view: View): Int {
        if (view is android.widget.ListView) return view.adapter?.count ?: 0
        return runCatching {
            val adapter = view.javaClass.getMethod("getAdapter").invoke(view) ?: return -1
            adapter.javaClass.getMethod("getItemCount").invoke(adapter) as Int
        }.getOrDefault(-1)
    }

    private fun firstVisiblePosition(view: View): Int = runCatching {
        val manager = view.javaClass.getMethod("getLayoutManager").invoke(view) ?: return -1
        manager.javaClass.getMethod("findFirstVisibleItemPosition").invoke(manager) as Int
    }.getOrDefault(-1)

    /** 尝试在朋友圈时间线里滚到目标日期；找不到返回 false。 */
    private fun scrollTimelineTo(activity: Activity, start: Long, end: Long): Boolean {
        val views = collectListViews(activity).sortedByDescending { timelineWeight(it) }
        if (BuildConfig.DEBUG) {
            WeLogger.d(
                TAG,
                "scroll timeline views=" + views.joinToString { v ->
                    val adapter = runCatching {
                        v.javaClass.getMethod("getAdapter").invoke(v)
                    }.getOrNull()
                    v.javaClass.simpleName + "/" +
                        (adapter?.javaClass?.simpleName ?: "null") + ":" + adapterCount(v)
                },
            )
        }
        for (view in views) {
            val position = findDatePosition(view, start, end)
            if (position >= 0) {
                val ok = runCatching {
                    if (view is android.widget.ListView) {
                        view.setSelectionFromTop(position, 0)
                    } else {
                        view.javaClass.getMethod("scrollToPosition", Int::class.java)
                            .invoke(view, position)
                    }
                    true
                }.getOrDefault(false)
                if (ok) return true
            }
        }
        return false
    }

    /** 不依赖常量池里的 RecyclerView 类，沿父类链/方法结构识别列表控件。 */
    private fun isRecyclerLike(view: View): Boolean {
        var clazz: Class<*>? = view.javaClass
        while (clazz != null) {
            if (clazz.name == "androidx.recyclerview.widget.RecyclerView") return true
            clazz = clazz.superclass
        }
        val methods = view.javaClass.methods
        return methods.any { it.name == "getAdapter" && it.parameterCount == 0 } &&
            methods.any { it.name == "scrollToPosition" && it.parameterCount == 1 }
    }

    private fun findDatePosition(view: View, start: Long, end: Long): Int {
        return runCatching {
            val adapter = view.javaClass.getMethod("getAdapter").invoke(view) ?: return -1
            val count = adapter.javaClass.getMethod("getItemCount").invoke(adapter) as? Int ?: return -1
            if (count <= 0) return -1
            // 微信适配器不一定叫 getItem，先找出能返回数据对象的单参方法
            val getters = adapter.javaClass.methods.filter {
                it.parameterCount == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.returnType != Void.TYPE &&
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.name != "getItemViewType" && it.name != "getItemId"
            }.sortedBy { method ->
                when (method.name) {
                    "getItem" -> 0
                    "getItemData", "getItemAt" -> 1
                    else -> 2
                }
            }
            var getItem: java.lang.reflect.Method? = null
            for (getter in getters) {
                val first = runCatching { getter.invoke(adapter, 0) }.getOrNull() ?: continue
                if (extractCreateTime(first) != null) {
                    getItem = getter
                    break
                }
            }
            if (getItem == null) {
                // 适配器可能没有暴露 getItem，直接拿它内部的 List 字段
                val list = adapterItemList(adapter, count)
                if (list != null) {
                    val size = minOf(count, list.size)
                    for (index in 0 until size) {
                        val item = list.getOrNull(index)
                        val createTime = extractCreateTime(item)
                        if (BuildConfig.DEBUG && index < 3) {
                            WeLogger.d(
                                TAG,
                                "findDatePosition list idx=$index " +
                                    "item=${item?.javaClass?.name} time=$createTime",
                            )
                        }
                        if (createTime != null && createTime.toLong() in start until end) {
                            return index
                        }
                    }
                    return -1
                }
                if (BuildConfig.DEBUG) {
                    WeLogger.d(
                        TAG,
                        "findDatePosition: adapter=${adapter.javaClass.name} count=$count " +
                            "getters=${getters.joinToString { it.name }}",
                    )
                }
                return -1
            }
            for (index in 0 until count) {
                val item = runCatching { getItem.invoke(adapter, index) }.getOrNull()
                val createTime = extractCreateTime(item)
                if (createTime != null && createTime.toLong() in start until end) return index
            }
            -1
        }.getOrDefault(-1)
    }

    /** 从适配器内部找承载数据对象的 List，兜住没有 getItem 的实现。 */
    private fun adapterItemList(adapter: Any, count: Int): List<*>? {
        var clazz: Class<*>? = adapter.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (field in clazz.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                if (!List::class.java.isAssignableFrom(field.type)) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(adapter) as? List<*>
                }.getOrNull() ?: continue
                if (value.isEmpty()) continue
                // data 列表可能比 getItemCount 短（末尾有加载占位），只要能解析出时间就可用
                if (value.any { extractCreateTime(it) != null }) return value
            }
            clazz = clazz.superclass
        }
        return null
    }

    private fun extractCreateTime(item: Any?, depth: Int = 2): Int? {
        if (item == null || depth < 0) return null
        val clazz = item.javaClass
        // 直接叫 createTime / field_createTime 的字段最可靠
        for (field in clazz.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            if (!field.name.lowercase(Locale.US).contains("createtime")) continue
            if (field.type != Int::class.javaPrimitiveType &&
                field.type != Long::class.javaPrimitiveType
            ) {
                continue
            }
            val value = runCatching {
                field.isAccessible = true
                field.getLong(item)
            }.getOrNull() ?: continue
            if (value > 0) return value.toInt()
        }
        if (clazz.name.endsWith("SnsInfo")) {
            return runCatching { clazz.getMethod("getCreateTime").invoke(item) as? Int }
                .getOrNull()
        }
        if (clazz.name.startsWith("java.") || clazz.name.startsWith("android.")) return null
        runCatching { clazz.getMethod("getCreateTime").invoke(item) as? Int }
            .getOrNull()?.let { return it }
        for (field in clazz.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            if (field.type.isPrimitive || field.type == String::class.java) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(item)
            }.getOrNull() ?: continue
            extractCreateTime(value, depth - 1)?.let { return it }
        }
        return null
    }

    @Composable
    private fun HistoryRow(entry: HistoryEntry) {
        val context = LocalContext.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
        ) {
            Text(formatTime(entry.createTime), fontSize = 12.sp)
            if (entry.text.isNotBlank()) {
                Text(entry.text)
            }
            if (entry.media.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(entry.media) { media ->
                        MediaThumb(media) { openMedia(context, media) }
                    }
                }
            }
        }
    }

    @Composable
    private fun MediaThumb(media: HistoryMedia, onClick: () -> Unit) {
        val context = LocalContext.current
        val cacheKey = media.localThumbPath ?: media.localPath ?: media.thumbUrl ?: media.url
        var bitmap by remember(cacheKey) { mutableStateOf<Bitmap?>(null) }
        var loading by remember(cacheKey) { mutableStateOf(true) }
        var failed by remember(cacheKey) { mutableStateOf(false) }
        var attempt by remember(cacheKey) { mutableStateOf(0) }
        LaunchedEffect(cacheKey, attempt) {
            val result = withContext(Dispatchers.IO) {
                loadMediaThumbBitmapResult(context, media)
            }
            bitmap = result.bitmap
            when {
                result.bitmap != null -> {
                    loading = false
                    failed = false
                }
                // 原生下载已发起，等微信写盘后自动重试，不要直接判失败
                result.pending && attempt < 12 -> {
                    loading = true
                    failed = false
                    kotlinx.coroutines.delay(1500)
                    attempt += 1
                }
                else -> {
                    loading = false
                    failed = true
                }
            }
        }

        Box(
            modifier = Modifier
                .size(width = 120.dp, height = 120.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(ComposeColor(0xFF2A2A2A))
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            bitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (loading) {
                Text("加载中…", color = ComposeColor(0xFFAAAAAA), fontSize = 12.sp)
            }
            if (failed) {
                Text(
                    if (media.isVideo) "视频已删除" else "图片已删除",
                    color = ComposeColor(0xFFAAAAAA),
                    fontSize = 12.sp,
                )
            }
            if (media.isVideo) {
                Text(
                    "▶ 视频",
                    color = ComposeColor.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .background(ComposeColor(0x99000000), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }

    private fun openMedia(context: Context, media: HistoryMedia) {
        if (media.isVideo || media.localVideoPath != null) {
            showVideo(context, media)
        } else {
            showImage(context, media)
        }
    }

    /** 朋友圈 CDN 图片带 Referer 才能看；优先本地缓存，没有缓存再走网络。 */
    private fun showImage(context: Context, media: HistoryMedia) {
        val dialog = Dialog(context)
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(image, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        val status = TextView(context).apply {
            text = "加载原图…"
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 14f
        }
        root.addView(status, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        dialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
        )
        Thread {
            val result = loadOriginalBitmap(context, media)
            val bitmap = result.bitmap
            val failMessage = if (bitmap == null) probeImageFailure(media.url) else null
            Handler(Looper.getMainLooper()).post {
                if (bitmap != null) {
                    image.setImageBitmap(bitmap)
                    if (result.fromThumb) {
                        // 原图拿不到时明确提示，而不是让用户以为已经下载了原图
                        status.text = "原图不可用，显示缩略图"
                        status.visibility = View.VISIBLE
                    } else {
                        status.visibility = View.GONE
                    }
                } else {
                    status.text = failMessage ?: "原图加载失败"
                }
            }
        }.start()
    }

    /** 视频优先读 wxastore，其次微信 sight_ 缓存，最后让微信下载。 */
    private fun showVideo(context: Context, media: HistoryMedia) {
        val dialog = Dialog(context)
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val video = VideoView(context)
        root.addView(video, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        val progress = ProgressBar(context).apply { isIndeterminate = true }
        val status = TextView(context).apply {
            text = "下载中"
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 14f
        }
        val statusBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(progress, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(status, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        root.addView(statusBox, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { runCatching { video.stopPlayback() } }
        dialog.show()
        val metrics = context.resources.displayMetrics
        dialog.window?.setLayout(
            metrics.widthPixels,
            (metrics.widthPixels * 9 / 16).coerceAtMost(metrics.heightPixels),
        )

        val localVideo = media.localVideoPath?.let { File(it) }
            ?.takeIf { it.exists() && it.length() > 0 && isPlayableVideoFile(it) }
        val cachedVideo = mediaCacheFile(context, media.url, true)
            .takeIf { it.exists() && it.length() > 0 && isPlayableVideoFile(it) }
        val readyFile = cachedVideo ?: localVideo
        if (readyFile != null) {
            if (BuildConfig.DEBUG) WeLogger.i(TAG, "play local video: ${readyFile.absolutePath}")
            startVideoPlayback(video, status, progress, dialog, readyFile)
            return
        }

        progress.visibility = View.VISIBLE
        status.text = "下载中"
        Thread {
            val owner = media.ownerUser.orEmpty()
            var file: File? = null
            val state = probeVideoState(media.url)
            if (state == RemoteVideoState.DELETED) {
                Handler(Looper.getMainLooper()).post {
                    progress.visibility = View.GONE
                    status.text = "视频已删除"
                }
                return@Thread
            }

            val localIdForNative = media.snsLocalId ?: media.snsIdText
            if (state != RemoteVideoState.MP4 &&
                media.mediaObj != null && !localIdForNative.isNullOrBlank()
            ) {
                if (requestNativeVideoDownload(media, owner)) {
                    val deadline = System.currentTimeMillis() + 30_000
                    while (System.currentTimeMillis() < deadline) {
                        val candidate = resolveSnsVideoPath(media.mediaObj, owner)
                        if (candidate != null && isPlayableVideoFile(candidate)) {
                            file = candidate
                            break
                        }
                        Thread.sleep(1000)
                    }
                }
            }
            if (file == null) {
                file = downloadVideo(context, media.url) { read, total ->
                    val text = if (total > 0) {
                        "下载中 ${(read * 100 / total).coerceIn(0, 100)}%"
                    } else {
                        "下载中"
                    }
                    Handler(Looper.getMainLooper()).post { status.text = text }
                }
            }
            Handler(Looper.getMainLooper()).post {
                if (file == null) {
                    progress.visibility = View.GONE
                    status.text = "视频已删除"
                    return@post
                }
                startVideoPlayback(video, status, progress, dialog, file)
            }
        }.start()
    }

    private fun startVideoPlayback(
        video: VideoView,
        status: TextView,
        progress: ProgressBar,
        dialog: Dialog,
        file: File,
    ) {
        video.setVideoPath(file.absolutePath)
        video.setOnPreparedListener { player ->
            player.isLooping = false
            applyVideoAspect(dialog, player.videoWidth, player.videoHeight)
            status.visibility = View.GONE
            progress.visibility = View.GONE
            video.start()
        }
        video.setOnErrorListener { _, _, _ ->
            progress.visibility = View.GONE
            status.visibility = View.VISIBLE
            status.text = "视频已删除"
            true
        }
    }

    /** 弹窗尺寸跟随视频宽高比，横屏视频的弹窗就是横向的，不再固定竖屏。 */
    private fun applyVideoAspect(dialog: Dialog, videoWidth: Int, videoHeight: Int) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        val metrics = dialog.context.resources.displayMetrics
        var width = metrics.widthPixels
        var height = (width.toFloat() * videoHeight / videoWidth).toInt()
        if (height > metrics.heightPixels) {
            height = metrics.heightPixels
            width = (height.toFloat() * videoWidth / videoHeight).toInt()
        }
        dialog.window?.setLayout(width, height)
    }

    private fun loadHistory(
        context: Context,
        user: String?,
        includeNormal: Boolean = false,
        fromTime: Long? = null,
        toTime: Long? = null,
    ): List<HistoryEntry> = runCatching {
        // 微信可能在刚才的播放/浏览里新建了 sight_/snsb_ 缓存，每次打开历史重建索引
        invalidateSnsCacheIndex()
        // 只查当前打开的联系人；未识别到 wxid 时才退回全量（并打日志）
        val hasUser = !user.isNullOrBlank()
        val hasRange = fromTime != null && toTime != null
        val conditions = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (hasUser) {
            conditions.add("SnsInfo.userName=?")
            args.add(user)
        }
        if (hasRange) {
            conditions.add("createTime>=?")
            args.add(fromTime.toString())
            conditions.add("createTime<?")
            args.add(toTime.toString())
        }
        // 历史列表只要微信正常列表不展示的行；万年历按日期查时也要正常动态
        if (!includeNormal) conditions.add("(sourceType in (0,2))")
        val sql = "select *,rowid from SnsInfo where ${conditions.joinToString(" and ")} " +
            "order by SnsInfo.createTime desc limit ${if (hasRange) 500 else 200}"
        val argArray: Array<String>? = args.takeIf { it.isNotEmpty() }?.toTypedArray()
        if (BuildConfig.DEBUG) WeLogger.d(TAG, "loadHistory user=$user sql=$sql args=$argArray")
        val cursor = querySnsRows(sql, argArray) ?: return@runCatching emptyList()

        val snsInfoClass = "com.tencent.mm.plugin.sns.storage.SnsInfo".toClassOrNull()
            ?: return@runCatching emptyList()
        val ctor = snsInfoClass.getConstructor()
        val convert = snsInfoClass.getMethod("convertFrom", Cursor::class.java)
        val getTimeLine = snsInfoClass.getMethod("getTimeLine")
        val timeLineClass = "com.tencent.mm.protocal.protobuf.TimeLineObject".toClassOrNull()
        val contentDescField = findField(timeLineClass ?: snsInfoClass, "ContentDesc")
        val contentObjField = timeLineClass?.let { findField(it, "ContentObj") }
        val userNameField = findField(snsInfoClass, "field_userName")
        val createTimeField = findField(snsInfoClass, "field_createTime")
        val snsIdField = findField(snsInfoClass, "field_snsId")
        val contentField = findField(snsInfoClass, "field_content")
        val postBufField = findField(snsInfoClass, "field_postBuf")
        val typeField = findField(snsInfoClass, "field_type")
        val sourceTypeField = findField(snsInfoClass, "field_sourceType")
        val localPrivateField = findField(snsInfoClass, "field_localPrivate")
        val pravitedField = findField(snsInfoClass, "field_pravited")
        val localIdField = findField(snsInfoClass, "field_localid")

        val result = ArrayList<HistoryEntry>()
        var skippedNormal = 0
        cursor.use { c ->
            while (c.moveToNext()) {
                val info = ctor.newInstance()
                convert.invoke(info, c)
                val userName = userNameField?.get(info) as? String ?: ""
                val createTime = createTimeField?.getInt(info) ?: 0
                val snsId = snsIdField?.getLong(info) ?: 0L
                val content = contentField?.get(info) as? ByteArray
                val postBuf = postBufField?.get(info) as? ByteArray

                val sourceType = sourceTypeField?.getInt(info) ?: 0
                val localPrivate = localPrivateField?.getInt(info) ?: 0
                val pravited = pravitedField?.getInt(info) ?: 0
                // 历史列表只保留微信正常朋友圈列表不会展示的行：本地私密/拦截/隐藏
                if (!includeNormal && sourceType == 0 && localPrivate == 0 && pravited == 0) {
                    skippedNormal++
                    if (BuildConfig.DEBUG && skippedNormal <= 5) {
                        WeLogger.d(
                            TAG,
                            "skip normal snsId=$snsId type=${typeField?.getInt(info) ?: -1} " +
                                "sourceType=$sourceType localPrivate=$localPrivate pravited=$pravited",
                        )
                    }
                    continue
                }

                val timeLine = runCatching { getTimeLine.invoke(info) }.getOrNull()
                val contentDesc = timeLine?.let { tl ->
                    runCatching { contentDescField?.get(tl) as? String }.getOrNull()
                }.orEmpty()

                val contentObj = timeLine?.let { tl ->
                    runCatching { contentObjField?.get(tl) }.getOrNull()
                }
                val objD = contentObj?.let { findField(it.javaClass, "d")?.get(it) as? String }.orEmpty()
                val objF = contentObj?.let { findField(it.javaClass, "f")?.get(it) as? String }.orEmpty()
                val objG = contentObj?.let { findField(it.javaClass, "g")?.get(it) as? String }.orEmpty()
                val objText = extractContentObjText(contentObj)

                val text = contentDesc
                    .ifBlank { objD }
                    .ifBlank { objF }
                    .ifBlank { objG }
                    .ifBlank { objText }
                    .ifBlank { extractText(content) }
                    .ifBlank { extractBufText(postBuf) }

                val snsLocalId = localIdField?.let { runCatching { it.getInt(info) }.getOrNull() }
                    ?.takeIf { it > 0 }?.toString()
                val snsIdText = java.lang.Long.toUnsignedString(snsId)
                val media = extractMedia(timeLine, content, postBuf)
                    .map { attachLocalCache(context, userName, snsLocalId, snsIdText, it) }

                if (BuildConfig.DEBUG && result.size < 5) {
                    WeLogger.i(
                        TAG,
                        "history row snsId=$snsId type=${typeField?.getInt(info) ?: -1} " +
                            "sourceType=${sourceTypeField?.getInt(info) ?: -1} " +
                            "content=${content?.size ?: 0} postBuf=${postBuf?.size ?: 0} " +
                            "desc='${contentDesc.take(80)}' d='${objD.take(80)}' " +
                            "f='${objF.take(80)}' g='${objG.take(80)}' " +
                            "objText='${objText.take(80)}' text='${text.take(80)}' " +
                            "media=${media.map {
                                val kind = if (it.isVideo) "video" else "img"
                                val where = it.localVideoPath?.let { p -> "localvid:" + File(p).name }
                                    ?: it.localPath?.let { p -> "local:" + File(p).name }
                                    ?: ("net:" + (it.thumbUrl ?: it.url))
                                "$kind($where,id=${it.id})"
                            }}",
                    )
                }

                result.add(
                    HistoryEntry(
                        snsId = snsId,
                        userName = userName,
                        createTime = createTime,
                        text = text,
                        media = media,
                    ),
                )
            }
        }
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "history hidden=${result.size} skippedNormal=$skippedNormal")
        }
        result.distinctBy { it.snsId }.take(100)
    }.getOrDefault(emptyList())

    private fun formatTime(seconds: Int): String {
        if (seconds <= 0) return ""
        return runCatching {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(seconds * 1000L))
        }.getOrDefault("")
    }

    private const val SOURCE_TYPE_FILTER =
        "(sourceType in (8,264,10,266,12,268,14,270,24,280,26,282,28,284,30,286,72,328,74,330,76,332,78,334,88,344,90,346,92,348,94,350,136,392,138,394,140,396,142,398,152,408,154,410,156,412,158,414,200,456,202,458,204,460,206,462,216,472,218,474,220,476,222,478))"

    private const val SOURCE_TYPE_FILTER_ENHANCED =
        "(sourceType in (0,2,8,264,10,266,12,268,14,270,24,280,26,282,28,284,30,286,72,328,74,330,76,332,78,334,88,344,90,346,92,348,94,350,136,392,138,394,140,396,142,398,152,408,154,410,156,412,158,414,200,456,202,458,204,460,206,462,216,472,218,474,220,476,222,478))"
}
