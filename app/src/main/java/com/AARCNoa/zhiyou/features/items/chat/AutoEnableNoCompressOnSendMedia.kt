package com.AARCNoa.zhiyou.features.items.chat

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.TextView
import dev.ujhhgtg.reflekt.utils.toClass
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.WeLogger

@Feature(name = "自动启用发送原图", categories = ["聊天"], description = "发送媒体时自动勾选发送原图选项")
object AutoEnableNoCompressOnSendMedia : SwitchFeature() {

    private const val TAG = "AutoEnableNoCompressOnSendMedia"

    /** 新安装默认不开启；需要发原图的用户自行打开。 */
    override val defaultEnabled: Boolean get() = false

    /**
     * 8.0.80 微信实际会读的三个 extra。只补 `send_raw_img` 不够：
     * AlbumPreviewUI.initView 会同时检查 `key_send_raw_image` / `key_force_show_raw_image_button`。
     */
    private val RAW_EXTRA_KEYS = listOf(
        "key_send_raw_image",
        "send_raw_img",
        "key_force_show_raw_image_button",
    )

    private val GALLERY_ACTIVITIES = listOf(
        "com.tencent.mm.plugin.gallery.ui.GalleryEntryUI",
        "com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI",
        "com.tencent.mm.plugin.gallery.ui.ImagePreviewUI",
        "com.tencent.mm.plugin.gallery.ui.SelectAlbumPreviewFolderUI",
        "com.tencent.mm.plugin.gallery.ui.SmartGalleryUI",
        "com.tencent.mm.plugin.gallery.ui.VLogPreloadUI",
        "com.tencent.mm.plugin.gallery.ui.emoji.EmojiAlbumPreviewUI",
        "com.tencent.mm.plugin.gallery.ui.emoji.EmojiImagePreviewUI",
        "com.tencent.mm.plugin.gallery.picker.tab.MediaTabPickerUI",
        // 8.0.80 新版 picker（聊天发图实际走这里）
        "com.tencent.mm.plugin.picker.LocalMediaPickerUI",
        "com.tencent.mm.plugin.picker.preview.LocalMediaPreviewUI",
    )

    override fun onEnable() {
        GALLERY_ACTIVITIES.forEach { className ->
            runCatching {
                val clazz = className.toClass()
                clazz.hookBeforeOnCreate {
                    val activity = thisObject as Activity
                    RAW_EXTRA_KEYS.forEach { activity.intent.putExtra(it, true) }
                }
                // 兜底：个别版本/入口会重建 footer 或忽略 extra，三轮视图树扫描，
                // 找到“原图”开关就点；已经勾选/已点过则不再重复点，避免又取消。
                clazz.hookAfterOnCreate {
                    val activity = thisObject as Activity
                    WeLogger.i(TAG, "gallery onCreate: ${activity.javaClass.name}")
                    scheduleRawToggle(activity)
                }
                WeLogger.i(TAG, "hooked raw-image onCreate: $className")
            }.onFailure {
                WeLogger.w(TAG, "hook $className failed", it)
            }
        }
    }

    private fun scheduleRawToggle(activity: Activity) {
        val handler = Handler(Looper.getMainLooper())
        var done = false
        listOf(300L, 1000L, 2500L).forEach { delay ->
            handler.postDelayed({
                if (done || activity.isFinishing) return@postDelayed
                runCatching {
                    val roots = collectRoots(activity)
                    WeLogger.d(TAG, "scan raw toggle: roots=${roots.size}")
                    if (roots.any { toggleRawIfNeeded(it) }) {
                        done = true
                        WeLogger.i(TAG, "已自动勾选「发送原图」")
                    }
                }.onFailure {
                    WeLogger.w(TAG, "自动勾选发送原图失败：${it.message}")
                }
            }, delay)
        }
    }

    /**
     * 相册预览可能是 Activity 自身，也可能把底部栏放在 Dialog/PopupWindow 里。
     * 除了 decorView，再把 WindowManagerGlobal.mViews 的所有窗口根都扫一遍。
     */
    private fun collectRoots(activity: Activity): List<View> {
        val roots = mutableListOf<View>()
        activity.window?.decorView?.let { roots += it }
        runCatching {
            val clazz = Class.forName("android.view.WindowManagerGlobal")
            val instance = clazz.getMethod("getInstance").invoke(null)
            val field = clazz.getDeclaredField("mViews")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val views = field.get(instance) as? List<View> ?: return@runCatching
            views.filterNotNull().forEach { roots += it }
        }.onFailure {
            WeLogger.d(TAG, "读取 WindowManagerGlobal 失败：${it.message}")
        }
        return roots.distinct()
    }

    /**
     * 在相册预览页找“原图 / Original”开关。
     *
     * 微信的“原图”通常是一个 TextView，真正可点击的是它的父容器；
     * 所以文案命中后要向上找最近的可点击 View，再 performClick。
     * CompoundButton 已勾选、或 View/父容器已 selected，都视为已经开启。
     */
    private fun toggleRawIfNeeded(root: View?): Boolean {
        if (root == null) return false
        var handled = false

        fun walk(view: View) {
            if (handled) return
            val text = (view as? TextView)?.text?.toString()
            val desc = view.contentDescription?.toString()
            val isRawLabel = listOfNotNull(text, desc).any { value ->
                value.contains("原图", ignoreCase = true) || value.contains("Original", ignoreCase = true)
            }
            if (!isRawLabel) {
                val rawLike = listOfNotNull(text, desc).any { value ->
                    value.contains("原", ignoreCase = true) || value.contains("Original", ignoreCase = true)
                }
                if (rawLike) {
                    WeLogger.d(
                        TAG,
                        "raw candidate: class=${view.javaClass.name} text=$text desc=$desc " +
                            "clickable=${view.isClickable} shown=${view.isShown} selected=${view.isSelected}",
                    )
                }
            }

            if (isRawLabel) {
                var clickable: View? = view
                while (clickable != null && !clickable.isClickable) {
                    clickable = clickable.parent as? View
                }
                val alreadyOn = (view as? CompoundButton)?.isChecked == true ||
                    view.isSelected || clickable?.isSelected == true
                if (alreadyOn) {
                    handled = true
                    return
                }
                if (clickable != null && clickable.isShown) {
                    clickable.performClick()
                    handled = true
                    return
                }
            }

            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }

        walk(root)
        return handled
    }
}
