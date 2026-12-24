package com.sheepskip.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import dev.chrisbanes.haze.blur.hazeBlur
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.foundation.Image
import androidx.compose.ui.platform.LocalContext
import com.sheepskip.app.data.AppIconCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * 大圆角卡片。
 *
 * 2.0 改动：实色卡片 → **毛玻璃卡片**。
 *
 * 实色卡片（纯白 / 深灰实底）压在渐变背景上会显得「贴纸感」——
 * 边界太硬，与背景没有过渡。玻璃卡片把背景模糊后透上来，
 * 层次立刻就出来了。
 *
 * 降级路径：[hazeStateOrNull] 拿不到 state 时（组件被单独预览时），
 * 自动退回半透明实色 —— 不崩、不黑屏，只是没有模糊。
 */
@Composable
fun LSCard(
    modifier: Modifier = Modifier,
    padding: Dp = 16.dp,
    radius: Dp = 22.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = ls
    val shape = RoundedCornerShape(radius)
    /*
     * 模糊开关只读 LocalBlurEnabled（2026-11-22 修黑屏 P0）。
     *
     * 之前这里每个 LSCard 实例都注册一个 LifecycleEventObserver，
     * 切前后台时生命周期状态变化 → 全部卡片同时重组 → modifier 链在
     * hazeBlur / 实色之间翻转 → 渲染线程在 surface 重建的同一时刻
     * 撕掉并重建全部 RenderEffect 层 → 新窗口首帧画不出来（黑屏）。
     *
     * 与 MainActivity 里的定板一致：**模糊不随生命周期切换**。
     * 总开关（外观页 glassBlur）由 LocalBlurEnabled 在根部一次性下发，
     * 组合期间恒定，切前后台没有任何状态翻转。
     */
    val blurEnabled = UiCompatibility.blurEnabled(android.os.Build.VERSION.SDK_INT, LocalBlurEnabled.current)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            /*
             * 卡片**不做真模糊**（2026-11-22 修「切回前台黑屏」）。
             *
             * 原来这里每张卡都挂一层 hazeBlur。首页 6~8 张卡就是 6~8 个独立
             * RenderEffect，回前台时窗口 surface 重建，这些层要在首帧全部重建：
             * 实测 GPU 打到 93%（GpuWorkReport），主线程报
             * `Skipped 404 frames`（约 6.7s），首帧画不出来 → 整屏黑。
             *
             * 关键是：卡片底下的背景是**同一套柔和渐变**，模糊它和不模糊它
             * 几乎看不出区别（模糊只有在背后有对比内容时才可见）。真正有意义的
             * 模糊只有两处 —— 顶部玻璃条（滚动内容滑进去被糊）和底部浮岛，
             * 它们保留 hazeBlur。这里换成半透明实色 + lsEdge 描边，视觉几乎无差，
             * GPU 层数从 10 降到 2，黑屏面从结构上消失。
             */
            .background(if (blurEnabled) c.glassFill else com.sheepskip.app.ui.glassFallback(), shape)
            .lsEdge(shape)
            .padding(padding),
        content = content
    )
}

/**
 * 应用图标（2026-11-22 提出为公共组件）。
 *
 * 原来只有首页的 TopAppIcon 走这条路径（内存 LRU → 未命中在 IO 线程读磁盘解码），
 * 记录页自己画了个「应用名首字母」的方块占位。同一个应用在两处长得不一样，
 * 所以把这条按需加载逻辑提到公共层，谁都能用同一份缓存。
 *
 * 关键约束：组合期只查内存 LRU，绝不在组合线程读磁盘 —— 列表滚动时
 * 每一行都会调它，一旦同步 IO 立刻掉帧。
 */
@Composable
fun AppIcon(
    pkg: String,
    size: Dp = 40.dp,
    radius: Dp = 12.dp,
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val iconRevision by AppIconCache.revision.collectAsState()
    var icon by remember(pkg, iconRevision) { mutableStateOf(AppIconCache.getCached(pkg)) }
    if (icon == null) {
        LaunchedEffect(pkg, iconRevision) {
            val loaded = withContext(Dispatchers.IO) { AppIconCache.loadInto(ctx, pkg) }
            if (loaded != null) icon = loaded
        }
    }
    val c = ls
    Box(
        modifier
            .size(size)
            .clip(RoundedCornerShape(radius))
            .background(c.neutralPillBg),
        contentAlignment = Alignment.Center
    ) {
        val bmp = icon
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = pkg,
                modifier = Modifier.size(size - 6.dp).clip(RoundedCornerShape(radius - 2.dp)),
                contentScale = androidx.compose.ui.layout.ContentScale.Fit
            )
        } else {
            // 图标未就绪时先给首字符占位，加载完成自动替换
            Text(
                pkg.take(1).uppercase(),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = c.textTertiary
            )
        }
    }
}

/** One finite hop on entry/tap; no timer, background frames or image regeneration. */
@Composable
internal fun SheepMascot(size: Dp, modifier: Modifier = Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    val density = LocalDensity.current
    val hop = remember { Animatable(0f) }
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var visible by remember { mutableStateOf(false) }
    var tap by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(resumed, visible, tap) {
        hop.snapTo(0f)
        if (resumed && visible && (android.os.Build.VERSION.SDK_INT < 26 || android.animation.ValueAnimator.areAnimatorsEnabled())) {
            hop.animateTo(1f, tween(190, easing = com.sheepskip.app.ui.theme.Motion.fluid))
            hop.animateTo(0f, com.sheepskip.app.ui.theme.Motion.bouncy())
        }
    }
    // ic_sheep 放大 1.22 倍后，实体只占画布中间约 60%。按可见宽度排版，
    // 内层仍居中保留原图、点击区域和跳跃空间，不把透明像素再算进左右间距。
    Box(modifier.width(size * .60f).requiredSize(size).onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        visible = bounds.width > 0 && bounds.height > 0 && bounds.bottom > 0 && bounds.top < view.height &&
            bounds.right > 0 && bounds.left < view.width
    }.clickable(enabled = resumed, role = Role.Button, onClickLabel = "让小羊跳一下") {
        if (!hop.isRunning) tap++
    }, contentAlignment = Alignment.Center) {
        Image(painterResource(com.sheepskip.app.R.drawable.ic_sheep), contentDescription = "羊跳跳小羊",
            modifier = Modifier.fillMaxSize().graphicsLayer {
                val value = if (resumed && visible) hop.value else 0f
                translationY = with(density) { (-4).dp.toPx() } * value
                rotationZ = -5f * value
                // 仅放大带透明留白的图像，点击范围和行高不随动画变化。
                scaleX = 1.22f + 0.025f * value
                scaleY = 1.22f + 0.04f * value
            })
    }
}

/**
 * 分组标题。
 *
 * 绿底上用品牌色区分分组标题，说明文字与页面副标题同色。
 */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    hint: String? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    val c = ls
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.sectionTitle,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (hint != null) {
            Spacer(Modifier.width(8.dp))
            Text(hint, fontSize = 12.sp, lineHeight = 16.sp, color = c.textSecondary,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else Spacer(Modifier.weight(1f))
        trailing?.invoke()
    }
}

/**
 * 统计小卡。
 *
 * C17 规格（设计文档 12.3）：数字用**主文字色**（黑），不用品牌绿 ——
 * 截图里的大数字全是黑色，绿色只用在开关/单选/链接这类「可操作」元素上。
 */
@Composable
fun StatCard(value: String, label: String, modifier: Modifier = Modifier) {
    val c = ls
    LSCard(modifier = modifier, padding = 14.dp, radius = 18.dp) {
        Text(value, fontSize = 25.sp, fontWeight = FontWeight.Bold, color = c.textPrimary)
        Spacer(Modifier.height(3.dp))
        Text(label, fontSize = 12.sp, color = c.textSecondary)
    }
}

/**
 * 统计小瓦片（图1 C17「隐私卡片」样式，2026-11-20 用户定板）。
 *
 * 与 [StatCard] 的区别：标签在**上**、大数字压在**左下角**、单位小字随基线；
 * 无数据时显示灰色「–」，不补 0 —— 跟截图的「– 次」一致。
 * 三张并排时高度由外层统一（heightIn(min)），数字区沉底对齐。
 */
@Composable
fun StatTile(
    label: String,
    value: Int?,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null
) {
    val c = ls
    LSCard(modifier = modifier.heightIn(min = 96.dp), padding = LsSpace.page, radius = 24.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = c.accentText, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.textSecondary, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.Bottom) {
            if (value == null) {
                // 无数据：灰色短横，不补 0、不伪造（图1 的「– 次」）
                Text("–", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = c.textTertiary)
            } else {
                Text(value.toString(), fontSize = 28.sp, fontWeight = FontWeight.Bold, color = c.textMetric)
            }
            Spacer(Modifier.width(3.dp))
            Text(
                "次",
                fontSize = 11.sp,
                color = c.textSecondary,
                modifier = Modifier.padding(bottom = 4.dp)
            )
        }
    }
}

/**
 * 方形指标小卡（图2「摄像头/麦克风」样式，2026-11-20 用户定板）。
 *
 * 用于订阅数据卡右侧：标签在左上、大数字在左下、单位小字随基线。
 * 底色用中性灰（不是白）—— 它嵌在白卡里，靠色差分出层次。
 */
@Composable
fun SubMetric(
    label: String,
    value: String,
    unit: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null
) {
    val c = ls
    /*
     * 直接用 LSCard（2026-11-21 用户反馈「第二排表情色和第三排不一致」）：
     * 原来手写 clip/background/lsEdge，与 StatTile 用的 LSCard 在底色与描边上
     * 有细微差异（LSCard 内部有玻璃层与统一 padding），并排看就是两个色。
     * 改成同一容器后两排完全同源。
     */
    LSCard(
        modifier = modifier.fillMaxWidth().heightIn(min = 96.dp),
        padding = LsSpace.page,
        radius = 24.dp
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = c.accentText, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
            }
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.textSecondary, maxLines = 1)
        }
        Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = c.textMetric)
            Spacer(Modifier.width(3.dp))
            Text(unit, fontSize = 10.sp, color = c.textSecondary, modifier = Modifier.padding(bottom = 4.dp))
        }
    }
}

/** 状态点 */
@Composable
fun StatusDot(ok: Boolean, modifier: Modifier = Modifier, neutral: Boolean = false) {
    val c = ls
    Box(
        modifier
            .size(7.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(
                when {
                    neutral -> c.textTertiary
                    ok -> c.accent
                    else -> Color(0xFFFF9500)
                }
            )
    )
}

/** 绿色药丸 (半透明底 + 绿字) */
@Composable
fun GreenPill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, small: Boolean = false) {
    val c = ls
    Surface(
        modifier = modifier.clickable { onClick() },
        shape = RoundedCornerShape(50),
        /*
         * 淡绿胶囊（2026-11-20 用户要求「复制按钮改成淡淡的绿色胶囊」）：
         * 原来用 accentSoft（近白的薄荷色），在玻璃卡上几乎看不出是「按钮」；
         * 改成 14% 品牌绿 —— 仍是淡的，但一眼能认出是可点的胶囊。
         */
        color = c.actionPillBg,
        border = BorderStroke(1.dp, c.actionPillBorder)
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = if (small) 14.dp else 18.dp, vertical = if (small) 6.dp else 8.dp),
            fontSize = if (small) 12.sp else 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = c.accentText
        )
    }
}

/** 中性药丸 */
@Composable
fun NeutralPill(text: String, onClick: (() -> Unit)? = null, modifier: Modifier = Modifier, small: Boolean = false) {
    val c = ls
    Surface(
        modifier = modifier.then(if (onClick != null) Modifier.clickable { onClick() } else Modifier),
        shape = RoundedCornerShape(50),
        color = c.neutralPillBg
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = if (small) 12.dp else 18.dp, vertical = if (small) 5.dp else 8.dp),
            fontSize = if (small) 12.sp else 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = c.neutralPillText
        )
    }
}

/** 与外观选项共用无描边的中性灰。 */
@Composable
fun OutlinePill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, small: Boolean = false) {
    val c = ls
    Surface(
        modifier = modifier.clickable { onClick() },
        shape = RoundedCornerShape(50),
        color = c.choicePillBg
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = if (small) 12.dp else 18.dp, vertical = if (small) 5.dp else 8.dp),
            fontSize = if (small) 12.sp else 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = c.choicePillText
        )
    }
}

/** 单行说明超出才显示展开箭头；完整内容可展开。 */
@Composable
fun ExpandableDescription(
    text: String,
    modifier: Modifier = Modifier,
    fontSize: androidx.compose.ui.unit.TextUnit = 12.sp,
    lineHeight: androidx.compose.ui.unit.TextUnit = 18.sp,
    color: Color? = null
) {
    var expanded by remember(text) { mutableStateOf(false) }
    var overflows by remember(text) { mutableStateOf(false) }
    val expandable = expanded || overflows
    Row(modifier.fillMaxWidth()
        .then(if (expandable) Modifier.clickable(role = Role.Button,
            onClickLabel = if (expanded) "收起说明" else "展开说明") { expanded = !expanded } else Modifier)
        .semantics { if (expandable) stateDescription = if (expanded) "已展开" else "已收起" },
        verticalAlignment = Alignment.Top) {
        if (expandable) {
            Icon(if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                contentDescription = null, tint = color ?: ls.textSecondary,
                modifier = Modifier.padding(top = 2.dp, end = 3.dp).size(16.dp))
        }
        Text(text, modifier = Modifier.weight(1f), fontSize = fontSize, lineHeight = lineHeight,
            color = color ?: ls.textSecondary, maxLines = if (expanded) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow })
    }
}

/** 设置行: 标题 + 副标题 + 尾部控件 */
@Composable
fun SettingRow(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null
) {
    val c = ls
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        /*
         * 只有真的传了 leading 才占那 10dp（2026-11-21 用户反馈「导出/导入/白名单
         * 的左边距比其他卡片大」）：原来无条件插一个 10dp Spacer，
         * 没图标的那几行文字会比同卡其它内容右移 10dp，看起来像另一套缩进。
         */
        leading?.let {
            it()
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.textHeading,
                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                ExpandableDescription(subtitle, color = c.textSecondary)
            }
        }
        trailing?.invoke()
    }
}

/**
 * 羊跳跳开关。
 * hero = true 时为守护卡上的反色样式 (白色轨道 + 绿色圆点)。
 */
@Composable
fun LSSwitch(
    modifier: Modifier = Modifier,
    checked: Boolean,
    hero: Boolean = false,
    /** false 时只作装饰, 不响应点击 (首页守护卡右上那个开关) */
    interactive: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val c = ls
    /*
     * 乐观状态。
     *
     * checked 来自设置 (SharedPreferences), 点完之后要等外部重组才会把新值传回来,
     * 中间那一小段界面是完全不动的 —— 用户感知就是「点了没反应, 过会儿才跳」。
     * 这里先改本地状态让滑块立刻动, 同时照常回调写回设置;
     * 外部值真变了再同步一次, 两者不会打架。
     */
    var local by remember { mutableStateOf(checked) }
    LaunchedEffect(checked) { local = checked }
    Switch(
        checked = local,
        onCheckedChange = if (interactive) {
            { v -> local = v; onCheckedChange(v) }
        } else null,
        modifier = modifier,
        colors = SwitchDefaults.colors(
            checkedThumbColor = if (hero) c.accent else c.switchOnThumb,
            checkedTrackColor = if (hero) Color.White else c.switchOnTrack,
            checkedBorderColor = if (hero) Color.White else c.switchOnTrack,
            uncheckedThumbColor = c.switchOffThumb,
            uncheckedTrackColor = c.switchOffTrack,
            uncheckedBorderColor = c.switchOffTrack
        )
    )
}

/** 渐变绿卡 (首页守护中) */
@Composable
fun GreenGradientCard(
    modifier: Modifier = Modifier,
    radius: Dp = 26.dp,
    lightStrength: Float = 1f,
    horizontalPadding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = ls
    val shape = RoundedCornerShape(radius)
    Surface(
        modifier = modifier.fillMaxWidth()
            .dropShadow(shape, Shadow(radius = 10.dp, spread = 1.dp, color = c.heroShadow))
            .lsEdge(shape, reflectedSides = true),
        shape = shape,
        color = Color.Transparent
    ) {
        Box(Modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val base = Brush.linearGradient(listOf(c.heroCardStart, c.heroCardMid, c.heroCardEnd),
                start = Offset(0f, h), end = Offset(w, 0f))
            // 对角漫反射只占小羊与开关所在的两端，不随宽屏扩散到正文。
            val lift = c.heroLift.copy(alpha = c.heroLift.alpha * lightStrength)
            val fade = lift.copy(alpha = 0f)
            fun glow(center: Offset, radius: Dp) = Brush.radialGradient(
                0f to lift, .46f to lift.copy(alpha = lift.alpha * .56f),
                .8f to lift.copy(alpha = lift.alpha * .10f), 1f to fade,
                center = center, radius = radius.toPx()
            )
            val corner = Offset(w, h)
            val left = glow(Offset.Zero, 74.dp)
            val right = glow(corner, 78.dp)
            val sheen = Brush.verticalGradient(
                0f to lift.copy(alpha = lift.alpha * .55f), .55f to lift.copy(alpha = lift.alpha * .14f),
                1f to fade, endY = 18.dp.toPx()
            )
            val depth = Brush.verticalGradient(0f to c.heroGlint, .5f to Color.Transparent, 1f to c.heroShade)
            onDrawBehind {
                drawRect(base)
                // 只压暗渐变底，不影响边缘反光、小羊和文字。
                if (c.heroScrim.alpha > 0f) drawRect(c.heroScrim)
                drawRect(depth)
                scale(1f, 1.65f, pivot = Offset.Zero) { drawRect(left) }
                scale(1f, 1.5f, pivot = corner) { drawRect(right) }
                drawRect(sheen)
            }
        }) {
            Column(Modifier.padding(horizontal = horizontalPadding, vertical = 18.dp), content = content)
        }
    }
}

/** Shared translucent menu; four-sided highlights without per-popup real-time blur. */
@Composable
internal fun LsDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = ls
    val shape = RoundedCornerShape(24.dp)
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        shape = shape,
        containerColor = c.card.copy(alpha = 0.80f),
        tonalElevation = 0.dp,
        // A translucent surface must not expose its own platform shadow through the menu interior.
        shadowElevation = 0.dp,
        border = BorderStroke(1.dp, Brush.linearGradient(listOf(c.edgeTop, c.edgeBottom, c.edgeTop))),
        content = { Column(Modifier.padding(horizontal = LsSpace.listGap, vertical = LsSpace.listGap), content = content) }
    )
}

@Composable
internal fun LsMenuChoice(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val c = ls
    DropdownMenuItem(
        text = { Text(text, color = if (enabled) c.textPrimary else c.textTertiary) },
        enabled = enabled,
        trailingIcon = { RadioButton(selected = selected, onClick = null, enabled = enabled,
            colors = RadioButtonDefaults.colors(selectedColor = c.accentText, unselectedColor = c.textSecondary)) },
        onClick = onClick
    )
}

/** 顶部页面标题 */
@Composable
fun PageHeader(
    subtitle: String,
    modifier: Modifier = Modifier,
    /**
     * 是否自己让出「状态栏 + 顶部玻璃区」。
     * 放进 LazyColumn 首项时（应用页 / 记录页）传 false —— 外层已经让过了，
     * 再让一次就是一条两百来像素的空白。
     */
    insetTop: Boolean = true,
    itemGap: Dp = 0.dp,
    trailing: (@Composable () -> Unit)? = null
) {
    val c = ls
    /*
     * 状态栏 inset（2026-11-20）：内容层不再整体 statusBarsPadding，
     * 页面自己把标题让到状态栏下方 —— 这样滚动时内容能穿过状态栏区域，
     * 被顶部那层玻璃条模糊，而不是「撞到状态栏被硬裁」。
     */
    val statusTop = if (insetTop) {
        WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + LsSpace.statusGlass
    } else {
        0.dp
    }
    Column(
        modifier.padding(
            start = 4.dp,
            end = if (trailing == null) 0.dp else 4.dp,
            // 让到顶部玻璃区（状态栏 + statusGlass）下方：静止时标题清晰，滚动时进入模糊区
            top = 8.dp + statusTop,
            bottom = LsSpace.headerAfter - itemGap
        )
    ) {
        // 标题在内容采样层外绘制，这里仅保留其位置和随列表滚动的操作入口。
        Box(Modifier.fillMaxWidth().height(headerLineHeight), contentAlignment = Alignment.CenterEnd) {
            trailing?.invoke()
        }
        // 副标题留空时不占位。
        if (subtitle.isNotEmpty()) {
            // 8dp≈28px：满足用户「主副标题至少 18px」的要求，5 个页面统一
            Spacer(Modifier.height(8.dp))
            Text(subtitle, fontSize = 12.sp, color = c.textSecondary)
        }
    }
}

@Composable
internal fun SubpageIntro(text: String) {
    Text(text, modifier = Modifier.padding(top = 14.dp, bottom = 14.dp),
        fontSize = 12.sp, lineHeight = 18.sp, color = ls.textSecondary)
}

/** 小标签 */
@Composable
fun TinyBadge(
    text: String,
    modifier: Modifier = Modifier,
    color: Color? = null,
    textColor: Color? = null
) {
    val c = ls
    Surface(modifier = modifier, shape = RoundedCornerShape(6.dp), color = color ?: c.badgeBg) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = textColor ?: c.badgeText
        )
    }
}

/** 可选中芯片 */
@Composable
fun ChoiceChip(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val c = ls
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (selected) c.actionPillBg else c.choicePillBg)
            .selectable(selected, enabled = enabled, role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick)
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) c.accentText else c.choicePillText
        )
    }
}

/** 分割线 */
@Composable
fun LSHorizontalDivider(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(ls.divider)
    )
}

/**
 * 全局弹窗（2026-11-20 用户要求「全局弹窗样式改成 COS17」）。
 *
 * 原来的 `AlertDialog(...)` 走的是 Material3 的默认配色（surfaceContainerHigh 带一点灰紫调），
 * 和本应用的浅绿玻璃底不搭，看起来像"系统默认框"。
 * 这里统一成 C17 口径：纯白卡片 + 28dp 大圆角、标题 17sp 加粗左对齐、
 * 正文 13sp 次色、按钮行右对齐（取消灰、确认绿加粗）。
 *
 * 用法与 Material3 的 AlertDialog 完全一致 —— 把 `AlertDialog(` 换成 `LsAlertDialog(` 即可。
 */
@Composable
fun LsAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    /**
     * 确认胶囊的点击动作（2026-11-20）。
     *
     * 之前只有传入的 TextButton 的文字区域可点 —— 用户看到「整个按钮有按压动画，
     * 但点边缘没反应」。这里把整个 48dp 胶囊都绑上同一个动作。
     * 传了 [confirmButton] 里的既有逻辑时，两边都会触发同一件事（幂等），
     * 所以调用处只要把同一个 lambda 再传一次即可。
     */
    onConfirm: (() -> Unit)? = null,
    /** 取消胶囊的点击动作，默认等同 [onDismissRequest]。 */
    onDismissClick: (() -> Unit)? = null,
    /** 可选的中间动作，例如规则编辑器的逐次示例填充。 */
    extraButton: (@Composable () -> Unit)? = null
) {
    val c = ls
    /*
     * C17 弹窗（2026-11-20 用户按系统「错误报告」弹窗定板）：
     *   - 位置**靠下**（不是居中），手指够得到；
     *   - 尺寸更宽（左右各 16dp 边距），圆角 28dp；
     *   - 标题居中加粗；
     *   - 底部是**两个等宽大胶囊**（取消 / 确认），高 48dp、浅灰白底、全圆角。
     * 用 Dialog + 自绘布局，而不是 M3 AlertDialog —— 后者按钮固定在右下角、
     * 尺寸也收着，跟这张参考图差得远。
     */
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismissRequest,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = LsSpace.page)
                .padding(bottom = 56.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            Surface(
                modifier = modifier.fillMaxWidth(),
                shape = RoundedCornerShape(28.dp),
                color = c.card,
                shadowElevation = 8.dp
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(top = 22.dp, bottom = 16.dp)
                ) {
                    title?.let {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { it() }
                        Spacer(Modifier.height(14.dp))
                    }
                    text?.invoke()
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        extraButton?.let {
                            Box(Modifier.weight(1f).height(48.dp), contentAlignment = Alignment.Center) {
                                it()
                            }
                        }
                        if (dismissButton != null) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(c.choicePillBg)
                                    .clickable { (onDismissClick ?: onDismissRequest)() },
                                contentAlignment = Alignment.Center
                            ) {
                                androidx.compose.runtime.CompositionLocalProvider(LocalContentColor provides c.choicePillText) {
                                    dismissButton()
                                }
                            }
                        }
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(50))
                                .background(c.actionPillBg)
                                .border(1.dp, c.actionPillBorder, RoundedCornerShape(50))
                                /*
                                 * 【2026-11-24 补上确认胶囊的点击】
                                 *
                                 * 这里原来**没有 clickable** —— 能点纯属因为调用方塞的是 TextButton，
                                 * 靠它自己的点击区在响应。于是两个老问题同时存在：
                                 *   · 点胶囊边缘（文字之外）没反应；
                                 *   · 调用方换成纯 Text 后完全点不动（v158 就这样把「保存」弄坏了）。
                                 * onConfirm 参数一直是空的摆设，现在真正接上：
                                 * 传了 onConfirm 就整颗胶囊可点；没传则保持原样（交给内部控件）。
                                 */
                                .clickable(enabled = onConfirm != null) { onConfirm?.invoke() },
                            contentAlignment = Alignment.Center
                        ) {
                            confirmButton()
                        }
                    }
                }
            }
        }
    }
}

/**
 * 统计柱状图（2026-11-20，参考 COS17「屏幕使用时长」页）。
 *
 * 一根柱子一个桶，有值的用品牌绿、空桶用淡灰底柱；
 * 右侧三道刻度（0 / 中 / 最大），下沿为刻度文字。
 * 柱宽、间距按「桶数」自适应：24 根时细而密，7 根时粗而疏。
 */
@Composable
fun LsBarChart(
    values: List<Int>,
    labels: List<String>,
    modifier: Modifier = Modifier,
    height: Dp = 108.dp
) {
    val c = ls
    val maxV = (values.maxOrNull() ?: 0).coerceAtLeast(1)
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().height(height)) {
            // 柱区
            Canvas(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                val n = values.size.coerceAtLeast(1)
                val gap = if (n > 12) size.width / n * 0.28f else size.width / n * 0.42f
                val barW = (size.width / n) - gap
                val r = minOf(barW / 2f, 6.dp.toPx())
                values.forEachIndexed { i, v ->
                    val x = i * (size.width / n) + gap / 2f
                    // 空桶：淡底柱（占满高度的一小截，视觉上表示"这个桶存在但没数据"）
                    val emptyH = 3.dp.toPx()
                    drawRoundRect(
                        color = c.neutralPillBg,
                        topLeft = androidx.compose.ui.geometry.Offset(x, size.height - emptyH),
                        size = androidx.compose.ui.geometry.Size(barW, emptyH),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r)
                    )
                    if (v > 0) {
                        val h = (size.height - 2.dp.toPx()) * (v.toFloat() / maxV)
                        drawRoundRect(
                            color = c.accent,
                            topLeft = androidx.compose.ui.geometry.Offset(x, size.height - h),
                            size = androidx.compose.ui.geometry.Size(barW, h),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r)
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            // 右侧刻度
            Column(
                Modifier.width(34.dp).fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                listOf("$maxV", "${maxV / 2}", "0").forEach {
                    Text(it, fontSize = 9.sp, color = c.textTertiary)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        // 下沿标签
        Row(Modifier.fillMaxWidth()) {
            labels.forEach {
                Text(
                    it,
                    fontSize = 9.sp,
                    color = c.textTertiary,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
            Spacer(Modifier.width(42.dp))
        }
    }
}
