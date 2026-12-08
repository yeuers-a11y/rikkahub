package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.theme.JetbrainsMono

/**
 * 回复正文里代码块、表格、公式/图表骨架等「富文本卡片」共用的外观，
 * 真实卡片与加载骨架用同一套形状、底色与标题栏，交叉淡入时轮廓完全重合。
 */
object RichCardDefaults {
    val HeaderHeight = 40.dp
    val ActionSize = 30.dp
    val ActionIconSize = 16.dp

    val shape: Shape
        @Composable get() = MaterialTheme.shapes.large

    val containerColor: Color
        @Composable get() = MaterialTheme.colorScheme.surfaceContainer

    val headerColor: Color
        @Composable get() = MaterialTheme.colorScheme.surfaceContainerHigh

    val border: BorderStroke
        @Composable get() = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f))

    val actionTint: Color
        @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
}

/**
 * 富文本卡片容器：柔和描边 + 色调底 + 统一标题栏。
 */
@Composable
fun RichCard(
    modifier: Modifier = Modifier,
    header: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RichCardDefaults.shape
    Column(
        modifier = modifier
            .clip(shape)
            .border(RichCardDefaults.border, shape)
            .background(RichCardDefaults.containerColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(RichCardDefaults.HeaderHeight)
                .background(RichCardDefaults.headerColor)
                .padding(start = 12.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = header,
        )
        content()
    }
}

/**
 * 标题栏左侧的类型标签：小图标 + 名称，代码语言用等宽字体。
 */
@Composable
fun RowScope.RichCardTitle(
    icon: ImageVector,
    title: String,
    monospace: Boolean = false,
) {
    Row(
        modifier = Modifier.weight(1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = title,
            fontSize = 12.sp,
            lineHeight = 14.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = if (monospace) JetbrainsMono else null,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Spacer(Modifier.size(4.dp))
}

/**
 * 标题栏右侧的圆形图标按钮，30dp 触控区 + 圆形水波纹，比裸图标更容易点中。
 */
@Composable
fun RichCardAction(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = RichCardDefaults.actionTint,
) {
    Box(
        modifier = modifier
            .size(RichCardDefaults.ActionSize)
            .clip(CircleShape)
            .clickable(
                role = Role.Button,
                indication = ripple(bounded = true),
                interactionSource = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(RichCardDefaults.ActionIconSize),
        )
    }
}
