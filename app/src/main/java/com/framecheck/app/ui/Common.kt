package com.framecheck.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.graphicsLayer

/** 无涟漪点击，保持黑白干净 */
@Composable
fun Modifier.clickableNoRipple(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()

    // 按压时轻微缩小 + 淡出，松手弹回，比单纯的涟汦更有实物感
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = 1400f),
        label = "pressScale"
    )
    val alpha by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.72f else 1f,
        animationSpec = tween(90),
        label = "pressAlpha"
    )

    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            this.alpha = alpha
        }
        .clickable(
            enabled = enabled,
            interactionSource = source,
            indication = null,
            onClick = onClick
        )
}

/** 细横线分隔 */
@Composable
fun Rule(modifier: Modifier = Modifier, color: Color = HairLine) {
    Box(
        modifier.fillMaxWidth().height(1.dp).background(color)
    )
}

/** 小标题：前置方块，大写风标签 */
@Composable
fun SectionTag(text: String, trailing: String? = null, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(Ink))
        Text(
            text = text,
            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
            color = Ink,
            modifier = Modifier.padding(start = 7.dp)
        )
        if (trailing != null) {
            Box(Modifier.weight(1f)) {}
            Text(
                text = trailing,
                style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                color = InkFaint
            )
        }
    }
}

/** 黑白分段选择器 */
@Composable
fun Segmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier
            .fillMaxWidth()
            .height(42.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(PaperAlt)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        options.forEachIndexed { i, label ->
            val active = i == selectedIndex
            // 选中背景与文字颜色都做平滑过渡
            val bg by animateColorAsState(
                targetValue = if (active) Ink else Color.Transparent,
                animationSpec = tween(220),
                label = "segBg"
            )
            val fg by animateColorAsState(
                targetValue = if (active) Paper else InkSoft,
                animationSpec = tween(220),
                label = "segFg"
            )
            Box(
                Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(bg)
                    .clickableNoRipple { if (!active) onSelect(i) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    fontSize = 13.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    color = fg
                )
            }
        }
    }
}

/** 一栏：左侧标题 + 右侧数值 */
@Composable
fun ParamHeader(title: String, value: String, hint: String? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            Text(title, style = androidx.compose.material3.MaterialTheme.typography.titleMedium, color = Ink)
            if (hint != null) {
                Text(hint, style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = InkFaint)
            }
        }
        Text(
            text = value,
            style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
            color = Ink,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun StatusDot(active: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(if (active) Signal else HairLine)
    )
}

/** 边框胶囊按钮，极简 */
@Composable
fun OutlineChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Box(
        modifier
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (enabled) Paper else PaperAlt)
            .clickableNoRipple(enabled) { onClick() }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
            color = if (enabled) Ink else InkFaint,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
fun VSpace(h: Int) {
    Box(Modifier.height(h.dp))
}
