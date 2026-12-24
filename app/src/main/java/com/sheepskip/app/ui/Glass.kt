package com.sheepskip.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.theme.Motion
import com.sheepskip.app.ui.theme.ls
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.hazeGlass
import dev.chrisbanes.haze.hazeSource
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 2.0 玻璃拟态组件。
 *
 * 毛玻璃要成立有个前提：**面板背后必须有东西**。
 * 1.x 的界面是一整块纯色背景（`MaterialTheme.colorScheme.background`），
 * 拿它去模糊，模糊出来的还是同一块纯色 —— 视觉上完全看不出「玻璃」。
 *
 * 所以 2.0 的结构是：
 *   背景层（`LSGradientBackdrop`）→ 彩色渐变 + 光斑，作为「有东西可模糊」的底，
 *                            同时被标记为 hazeSource
 *   玻璃层（`LSGlassCard`）→ 抓取背景，模糊 + 半透明叠色 + 高光描边
 *
 * 两层分开的原因还有一个：背景层是**整屏共享**的，
 * 而 HazeState 是「谁抓谁」的对应关系 —— 玻璃卡片必须引用**同一个** HazeState，
 * 才能抓到背景层的内容。所以 HazeState 在整屏根部创建一次往下传。
 */

/**
 * 整屏共享的 HazeState。
 *
 * 用 CompositionLocal 而不是逐层传参 —— 玻璃卡片分布在六个页面里
 * （首页、应用、规则、记录、关于、详情），逐个加参数会让每个页面签名
 * 都多一个没意义的入参，而且以后新增页面很容易漏掉。
 *
 * null 表示「当前不在有 HazeState 的作用域里」（比如单独预览某个组件），
 * 这时玻璃组件自动退化成半透明实色，不会崩。
 */
val LocalHazeState = staticCompositionLocalOf<HazeState?> { null }

/**
 * 取当前 HazeState，没有就返回 null。
 */
@Composable
fun hazeStateOrNull(): HazeState? = LocalHazeState.current

/**
 * C17 光影描边（2026-11-20 用户反馈「描边太硬」）。
 *
 * COS17 的卡片描边不是一圈 1dp 实线：
 *   - 上缘一道**高光**（光从上来）；
 *   - 下缘一道**暗影**（厚度感）；
 *   - 左右**羽化**渐隐到不可见。
 *
 * 用垂直渐变 Brush 的 border 一次模拟：顶部 edgeTop → 中段全透明 → 底部 edgeBottom。
 * 中段占大头（上下各只显一点点），左右自然羽化 —— 这就是「上下有光影、左右羽化」。
 *
 * 替代此前的 `border(1.dp, 纯色, shape)` —— 实线描边在半透明玻璃上显得像线框，生硬。
 */
/**
 * 模糊总闸（2026-11-20，解决「从其他应用切回卡 2 秒」）。
 *
 * 现象与数据：切回后只渲染 4 帧、其中 90 分位单帧 500ms，`Slow issue draw commands: 3`。
 * 原因：进程没被杀（PID 不变）、Activity 是 HOT 启动（60ms）—— 卡在**绘制**：
 * 界面上每一层毛玻璃（各卡片 + 浮岛 + 顶部玻璃）都是独立 RenderEffect，
 * 窗口恢复时要在首帧把它们全部重建一遍。
 *
 * 做法：resume 后的前 300ms 关掉模糊（玻璃退回「近似实色」的填充），
 * 300ms 后再打开。用户看到的是「切回来先清晰、随即玻璃浮现」，
 * 首帧不需要重建任何 RenderEffect。
 */
val LocalBlurEnabled = androidx.compose.runtime.staticCompositionLocalOf { false }

internal fun Modifier.compatHazeSource(state: HazeState): Modifier =
    if (UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, true)) hazeSource(state) else this

/** 不模糊时的玻璃近似填充（比正常玻璃更实一点，切换时几乎无感） */
@Composable
fun glassFallback(): Color {
    val c = ls
    return c.glassFill.copy(alpha = (c.glassFill.alpha + 0.18f).coerceAtMost(0.95f))
}

@Composable
fun Modifier.lsEdge(shape: Shape, reflectedSides: Boolean = false): Modifier {
    val c = ls
    val edge = if (reflectedSides) {
        // 主卡沿用普通卡的上下高光，侧边像导航一样收弱而不断开。
        Brush.verticalGradient(
            0f to c.edgeTop,
            .45f to c.edgeTop.copy(alpha = c.edgeTop.alpha * .24f),
            1f to c.edgeBottom
        )
    } else {
        Brush.verticalGradient(
            0f to c.edgeTop,
            .20f to Color.Transparent,
            .72f to Color.Transparent,
            1f to c.edgeBottom
        )
    }
    return border(BorderStroke(1.dp, edge), shape)
}

/**
 * 整屏渐变背景。
 *
 * 这层不是为了好看，是**毛玻璃的前提**。
 * 纯色背景模糊后还是纯色，玻璃就没有层次了。
 *
 * 必须挂 [hazeSource] —— 不挂的话玻璃层抓不到任何东西，
 * 效果等同于纯半透明色块（不会崩，但也没有毛玻璃）。
 */
@Composable
fun LSGradientBackdrop(
    hazeState: HazeState,
    modifier: Modifier = Modifier
) {
    val c = ls
    val isDark = c.background.luminance() < .5f
    Box(
        modifier
            .fillMaxSize()
            .compatHazeSource(hazeState)
            .clip(androidx.compose.ui.graphics.RectangleShape)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val base = Brush.verticalGradient(
                    0f to c.backdropTop, .48f to c.backdropMid, 1f to c.backdropBottom
                )
                val p1 = Offset(w * .20f, h * .08f)
                val p2 = Offset(w * .93f, h * .34f)
                val glow1 = Brush.radialGradient(
                    listOf(c.accent.copy(alpha = if (isDark) .14f else .20f), Color.Transparent),
                    center = p1, radius = w * .78f
                )
                val glow2 = Brush.radialGradient(
                    listOf(c.accent.copy(alpha = if (isDark) .08f else .10f), Color.Transparent),
                    center = p2, radius = w * .90f
                )
                val arc = c.glassHighlight.copy(alpha = if (isDark) .06f else .24f)
                onDrawBehind {
                    drawRect(base)
                    drawRect(glow1)
                    drawRect(glow2)
                    // 两层静态椭圆构成顶部柔和弧带，不引入动画或额外模糊层。
                    drawOval(arc, topLeft = Offset(-w * .62f, -w * .84f), size = Size(w * 1.67f, w * 1.24f))
                    drawOval(c.accent.copy(alpha = if (isDark) .045f else .075f),
                        topLeft = Offset(-w * .49f, -w * .70f), size = Size(w * 1.10f, w))
                }
            }
    )
}

/**
 * 毛玻璃卡片。
 *
 * 用 Haze 的**模糊**（hazeBlur）而不是玻璃材质（hazeGlass）：
 *   - hazeBlur 是纯粹的「把背后模糊掉」，视觉上就是毛玻璃；
 *   - hazeGlass 会额外做折射扭曲 —— 那层折射在柔和渐变背景上会露馅
 *     （边缘像素被推开，能看出不连续），在有图有纹理的背景上才好看。
 * 玻璃材质留给 [LSGlassPanel]，那个用在有明确底层内容的地方。
 */
@Composable
fun LSGlassCard(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    padding: Dp = 16.dp,
    radius: Dp = 22.dp,
    blurRadius: Dp = 14.dp,
    /** 半透明填充色。传 null 用主题默认的玻璃色 */
    tint: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = ls
    /*
     * 模糊开关只读 LocalBlurEnabled（2026-11-22 修黑屏 P0，同 LSCard）：
     * 每个 LSGlassCard 一个 LifecycleEventObserver → 切前后台全卡翻转
     * modifier → RenderEffect 全量重建 → 黑屏。模糊不随生命周期切换。
     */
    val blurEnabled = UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, LocalBlurEnabled.current)
    val style = if (blurEnabled) remember(blurRadius) {
        HazeBlurStyle {
            blurRadius(blurRadius)
            noiseFactor(0f)
        }
    } else null
    val shape = RoundedCornerShape(radius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClick
                    )
                } else Modifier
            )
            /*
             * 模糊要画在**内容下面**，所以顺序是：
             * clip → hazeBlur（抓背景并画模糊层）→ 半透明填充 → 内容。
             * 半透明填充放在模糊之后，是为了让填充色也参与模糊，
             * 否则填充色是一块「贴在模糊图上的实色玻璃」，没有通透感。
             */
            .then(
                // resume 后的最初 300ms 不做模糊（RenderEffect 重建是切回卡顿的主因）
                if (blurEnabled) {
                    Modifier.hazeBlur(
                        input = HazeInput.Sources(hazeState),
                        style = checkNotNull(style)
                    )
                } else Modifier
            )
            .background(if (blurEnabled) (tint ?: c.glassFill) else glassFallback(), shape)
            .lsEdge(shape)
            .padding(padding),
        content = content
    )
}

/**
 * 玻璃面板（带折射与高光）。
 *
 * 与 [LSGlassCard] 的区别：这个是真的「一块玻璃」—— 有折射、有边缘高光，
 * 像是浮在内容之上的一块实体材质。适合用在悬浮岛这种主角元素上。
 *
 * ⚠️ 折射需要背后有**可识别的纹理**才好看。背后是纯色时，边缘会出现
 * 像素被推开的可见接缝。所以只在有渐变/光斑的地方用。
 */
@Composable
fun LSGlassPanel(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    radius: Dp = 26.dp,
    tint: Color? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val c = ls
    val shape = RoundedCornerShape(radius)
    if (!UiCompatibility.glassEnabled(android.os.Build.VERSION.SDK_INT, LocalBlurEnabled.current)) {
        Box(modifier.clip(shape).background(tint ?: glassFallback(), shape).lsEdge(shape), content = content)
        return
    }
    val style = remember(c.glassFill, radius) {
        GlassStyle.regular.then {
            tint(tint ?: c.glassFill)
            shape(shape)
        }
    }
    Box(
        modifier = modifier
            .clip(shape)
            .hazeGlass(
                input = HazeInput.Sources(hazeState),
                style = style
            )
    ) {
        content()
    }
}

/**
 * 玻璃药丸。
 *
 * 2.0 的次要操作换成这种：半透明玻璃底 + 细描边。
 * 放在彩色背景上层次比实色药丸好得多。
 */
@Composable
fun LSGlassPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    small: Boolean = false,
    tint: Color? = null
) {
    val c = ls
    val shape = RoundedCornerShape(50)
    Text(
        text,
        modifier = modifier
            .clip(shape)
            .clickable { onClick() }
            .background(tint ?: c.glassFill, shape)
            .lsEdge(shape)
            .padding(
                horizontal = if (small) 12.dp else 18.dp,
                vertical = if (small) 5.dp else 8.dp
            ),
        fontSize = if (small) 12.sp else 13.sp,
        color = c.glassOn
    )
}

/**
 * 流体按压反馈。
 *
 * 1.x 的药丸用的是系统默认的点击波纹 —— 在半透明玻璃上波纹会糊成一片，
 * 看不出按的是哪个。2.0 改成**按下时轻微缩放 + 变亮**，玻璃上依然清晰。
 */
@Composable
fun Modifier.fluidPress(pressed: Boolean, scaleTo: Float = 0.94f): Modifier {
    val scale by animateFloatAsState(
        targetValue = if (pressed) scaleTo else 1f,
        animationSpec = Motion.snappy(),
        label = "fluidPress"
    )
    return this.scale(scale)
}

