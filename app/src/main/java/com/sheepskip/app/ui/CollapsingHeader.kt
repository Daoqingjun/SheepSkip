package com.sheepskip.app.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.rememberHazeState

// 只读实际位置，不累计手势。首项离屏后，后续条目局部偏移归零也保持收起。
internal fun topGlassAlpha(firstIndex: Int, offsetPx: Int, fadePx: Float): Float {
    if (firstIndex > 0) return 1f
    val t = (offsetPx / fadePx).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun ScrollableState.progress(distance: Float): Float = when (this) {
    is LazyListState -> topGlassAlpha(firstVisibleItemIndex, firstVisibleItemScrollOffset, distance)
    is ScrollState -> topGlassAlpha(0, value, distance)
    else -> 0f
}

internal val headerLineHeight: Dp
    @Composable get() = with(LocalDensity.current) { 36.sp.toDp() }

internal val compactBarHeight: Dp
    @Composable get() = with(LocalDensity.current) { maxOf(48.dp, 24.sp.toDp() + 12.dp) }

@Composable
internal fun CollapsingTitle(
    title: String,
    state: ScrollableState,
    source: HazeState,
    subpage: Boolean = false,
    hasTrailing: Boolean = false,
    pinnedHeight: Dp = 0.dp
) {
    val c = ls
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val statusTopPx = WindowInsets.statusBars.getTop(density)
    val inset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bar = compactBarHeight
    val line = headerLineHeight
    val expandedTop = if (subpage) bar + 4.dp else LsSpace.statusGlass + 8.dp
    val travel = expandedTop + line / 2 - bar / 2
    val blur = UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, LocalBlurEnabled.current)
    // 吸顶后，完整模糊一直延伸到计数下沿；仅最后一小段留白露出清晰列表。
    val hasPinned = pinnedHeight > 0.dp
    val tail = if (hasPinned) 16.dp else 10.dp
    val glassHeight = inset + bar + pinnedHeight + (if (hasPinned) 4.dp else 0.dp) + tail
    val fadeStart = if (hasPinned) 1f - tail / glassHeight else .78f
    val style = if (blur) remember(fadeStart) {
        HazeBlurStyle {
            blurRadius(16.dp)
            noiseFactor(0f)
            mask(Brush.verticalGradient(0f to Color.Black, fadeStart to Color.Black, 1f to Color.Transparent))
        }
    } else null
    val fill = if (blur) c.glassFill else c.background
    val tint = remember(fill, blur, fadeStart) {
        // 仅衰减玻璃底色，保留标题背后的模糊；关闭毛玻璃时用实底隔开正文。
        if (blur) Brush.verticalGradient(
            0f to fill.copy(alpha = fill.alpha * .90f),
            (1f / 3f) to fill.copy(alpha = fill.alpha * .65f),
            (2f / 3f) to fill.copy(alpha = fill.alpha * .30f),
            1f to fill.copy(alpha = 0f)
        ) else Brush.verticalGradient(0f to fill, fadeStart to fill, 1f to fill.copy(alpha = 0f))
    }
    // 模糊只采样正文，标题单独绘制在玻璃上。关闭模糊时保留可读的渐隐底色。
    Box(Modifier.fillMaxWidth().height(glassHeight)
        .pointerInput(state, statusTopPx) {
            detectTapGestures(onDoubleTap = { offset ->
                if (offset.y <= statusTopPx + with(density) { 4.dp.toPx() }) {
                    scope.launch {
                        when (state) {
                            is LazyListState -> state.animateScrollToItem(0)
                            is ScrollState -> state.animateScrollTo(0)
                        }
                    }
                }
            })
        }
        .graphicsLayer { alpha = state.progress(LsSpace.statusGlass.toPx()) }
        .then(if (blur) Modifier.hazeBlur(input = HazeInput.Sources(source), style = checkNotNull(style)) else Modifier)
        .background(tint))
    Box(Modifier.fillMaxWidth().padding(top = inset + expandedTop, start = 20.dp,
        end = if (hasTrailing) 80.dp else 20.dp).height(line), contentAlignment = Alignment.CenterStart) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = 27.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, color = c.textPrimary,
            modifier = Modifier.semantics { heading() }.graphicsLayer {
                val p = state.progress(travel.toPx())
                transformOrigin = TransformOrigin(0f, .5f)
                scaleX = 1f - (10f / 27f) * p
                scaleY = scaleX
                translationY = -travel.toPx() * p
                // 二级页先横移让开返回键，再落到按钮右边。
                translationX = if (subpage) 44.dp.toPx() * (1f - (1f - p) * (1f - p))
                    else -4.dp.toPx() * p
            })
    }
}

@Composable
internal fun SubpageHeader(
    title: String,
    onBack: () -> Unit,
    state: ScrollableState,
    modifier: Modifier = Modifier,
    backEnabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable (top: Dp) -> Unit
) {
    val c = ls
    val source = rememberHazeState()
    val inset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bar = compactBarHeight
    val top = inset + bar + 4.dp + headerLineHeight
    Box(modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().compatHazeSource(source).background(c.background)) { content(top) }
        CollapsingTitle(title, state, source, subpage = true, hasTrailing = trailing != null)
        Row(Modifier.fillMaxWidth().padding(top = inset, start = LsSpace.page, end = LsSpace.page).height(bar),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(c.card).lsEdge(CircleShape)
                .clickable(enabled = backEnabled, role = Role.Button, onClick = onBack),
                contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = c.textPrimary,
                    modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.weight(1f))
            trailing?.invoke()
        }
    }
}
