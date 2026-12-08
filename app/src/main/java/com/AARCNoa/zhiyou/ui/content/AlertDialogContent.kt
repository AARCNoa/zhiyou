package com.AARCNoa.zhiyou.ui.content

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.AARCNoa.zhiyou.ui.style.WxPalette
import com.AARCNoa.zhiyou.ui.style.cardSurface
import com.AARCNoa.zhiyou.ui.utils.ListItem

/** 两套弹窗壳（[AlertDialogContent] / `ScrimDialog`）共用的规格，只此一份。 */
object DialogSpec {
    val Shape: Shape = RoundedCornerShape(24.dp)
    val ContentPadding: Dp = 20.dp
    val ContentSpacing: Dp = 14.dp
    val TitleTextStyle: TextStyle = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold)
}

/**
 * 弹窗卡片的唯一画法：`cardSurface`（底色 + 1dp 描边）+ 统一内边距与间距。
 *
 * 两套挂载方式（Android Dialog 窗口 / decorView OverlayHost）都只负责定位与阴影，
 * 卡片本身一律走这里，改一处两边同时变。
 */
@Composable
fun DialogCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .cardSurface(DialogSpec.Shape)
            .padding(DialogSpec.ContentPadding),
        verticalArrangement = Arrangement.spacedBy(DialogSpec.ContentSpacing),
        content = content,
    )
}

/**
 * 全局弹窗外壳：Android Dialog 窗口里的那张卡片。
 * 只在这里定义一次，业务代码不要再各自手写标题 / 分隔线 / 底色。
 */
@Composable
fun AlertDialogContent(
    modifier: Modifier = Modifier,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)?,
    text: @Composable (() -> Unit)?,
    confirmButton: (@Composable () -> Unit)? = null,
    dismissButton: (@Composable () -> Unit)? = null
) {
    Surface(
        shape = DialogSpec.Shape,
        color = Color.Transparent,
        tonalElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .wrapContentHeight()
    ) {
        DialogCard(Modifier.fillMaxWidth()) {
            if (icon != null) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CompositionLocalProvider(LocalContentColor provides WxPalette.Primary) {
                        icon()
                    }
                }
            }
            title?.let {
                CompositionLocalProvider(
                    LocalTextStyle provides DialogSpec.TitleTextStyle,
                    LocalContentColor provides WxPalette.textPrimary(),
                ) {
                    it()
                }
            }
            text?.let {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                ) {
                    CompositionLocalProvider(
                        LocalTextStyle provides MaterialTheme.typography.bodyMedium,
                        LocalContentColor provides WxPalette.textPrimary()
                    ) {
                        it()
                    }
                }
            }
            if (confirmButton != null || dismissButton != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    CompositionLocalProvider(LocalTextStyle provides MaterialTheme.typography.labelLarge) {
                        dismissButton?.invoke()
                        confirmButton?.invoke()
                    }
                }
            }
        }
    }
}

/**
 * 嵌在 Compose 树里的二级弹窗：用 [Dialog] 保留独立窗口 / 遮罩 / 返回键行为，
 * 卡片复用 [AlertDialogContent]，避免再出现 M3 `AlertDialog` 的默认外观。
 */
@Composable
fun DialogWindow(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    confirmButton: (@Composable () -> Unit)? = null,
    dismissButton: (@Composable () -> Unit)? = null,
) {
    Dialog(onDismissRequest = onDismissRequest) {
        AlertDialogContent(
            modifier = modifier,
            icon = icon,
            title = title,
            text = text,
            confirmButton = confirmButton,
            dismissButton = dismissButton,
        )
    }
}

/** 弹窗内分节小标题：统一口径，不用 `colorScheme.primary` 那种额外强调色。 */
@Composable
fun DialogSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = WxPalette.textSecondary(),
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

/** 弹窗内分隔线：统一取 WxPalette 分割线色。 */
@Composable
fun DialogDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 8.dp),
        color = WxPalette.divider(),
    )
}

/** 弹窗内单选行：统一无底色 ListItem + 品牌色单选圈，替代各功能手写的 ModeRow。 */
@Composable
fun DialogRadioRow(
    title: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    ListItem(
        modifier = Modifier
            .clickable(onClick = onClick)
            .fillMaxWidth(),
        leadingContent = {
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(
                    selectedColor = WxPalette.Primary,
                    unselectedColor = WxPalette.textSecondary(),
                ),
            )
        },
        supportingContent = { Text(summary) },
        headlineContent = { Text(title) },
    )
}
