package com.AARCNoa.zhiyou.features.items.miniapps

import android.view.View
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClassOrNull
import com.AARCNoa.zhiyou.features.core.Feature

import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.TargetProcesses
import com.AARCNoa.zhiyou.utils.WeLogger

@Feature(
    name = "绕过防沉迷",
    categories = ["小程序"],
    description = "绕过微信游戏小程序的未成年防沉迷\n绕过后可能没有声音, 看广告能恢复"
)
object BypassUnderageGamingLimit : SwitchFeature() {

    private const val TAG = "BypassUnderageGamingLimit"

    /**
     * 防沉迷拦截页的 URL 特征（8.0.80 实机日志确认）：
     * 实际拦截页就是 `jiazhang.qq.com/healthy/dist/faceRecognition/game_no.html?...`；
     * 另外两条是其它入口的兜底，统一用 contains 而不是 startsWith。
     */
    private val LIMIT_URL_MARKERS = arrayOf(
        "jiazhang.qq.com/healthy/dist/faceRecognition/game_no.html",
        "jiazhang.qq.com/wap/family",
        "minigame/static/age-tips",
        "faceRecognition",
    )

    override val targetProcessMask get() = TargetProcesses.PROC_MAIN or TargetProcesses.PROC_APPBRAND

    override fun onEnable() {
        var hooked = 0
        listOf(
            "com.tencent.xweb.pinus.PSWebview",
            "com.tencent.xweb.pinus.sdk.WebView",
            "com.tencent.xweb.WebView"
        ).forEach { className ->
            val clazz = className.toClassOrNull() ?: return@forEach
            runCatching {
                // 8.0.80 实际调用的是 loadUrl(String)，而 firstMethod("loadUrl") 会落到
                // (String, Map) 重载上，hook 收不到任何调用——这是之前“开关开了但没效果”的根因。
                // 必须遍历全部重载分别 hook。
                clazz.reflekt().methods { name = "loadUrl" }.forEach { method ->
                    method.hookBefore {
                        val url = args.getOrNull(0) as? String ?: return@hookBefore
                        handleLimitPage(thisObject, url, className)
                    }
                    hooked++
                }
            }.onFailure { WeLogger.e(TAG, "hook $className.loadUrl 失败", it) }
        }
        if (hooked == 0) {
            WeLogger.w(TAG, "三个 WebView 类都没 hook 上，防沉迷不会生效")
        } else {
            WeLogger.d(TAG, "防沉迷 hook 已装：$hooked 个 loadUrl 重载")
        }
    }

    private fun handleLimitPage(obj: Any?, url: String, from: String) {
        if (LIMIT_URL_MARKERS.none { url.contains(it, ignoreCase = true) }) return
        val webView = obj as? View ?: return
        // 移出可视区域而不是拦加载：页面本身正常存在，微信拿不到用户操作。
        webView.translationX = 99999.0f
        webView.translationY = 99999.0f
        webView.scaleX = 0.01f
        webView.scaleY = 0.01f
        webView.alpha = 0f
        WeLogger.i(TAG, "已移走防沉迷页面[$from]：${url.take(160)}")
    }
}
