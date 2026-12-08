package com.AARCNoa.zhiyou.features.core

import androidx.compose.runtime.Composable

/**
 * 配置界面不走原生 Dialog，而是作为覆盖层直接画在设置页上（[com.AARCNoa.zhiyou.ui.content.ScrimDialog]），
 * 与 AI 页同一套视觉。
 *
 * 覆盖层是独立的 Compose 树，读不到调用方状态的后续更新：实现里要用的数据须在打开时自己读，
 * 或在每次改动后重新读。
 */
interface OverlayFeature {
    @Composable
    fun Overlay(onDismiss: () -> Unit)
}
