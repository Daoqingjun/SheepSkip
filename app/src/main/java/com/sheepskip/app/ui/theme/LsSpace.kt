package com.sheepskip.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.dp

// 浮岛外框的实测高度含系统导航、岛下边距和字体缩放。
internal val LocalNavHeight = compositionLocalOf { 96.dp }

/**
 * 全局间距规范（2026-11-20 用户要求「统一一下全局规范，其他页面也一样」）。
 *
 * 起因：首页各区块之间混用 10 / 16 / 6dp，看着别扭；其他页面也各有 4/6/8/10/12/22/26。
 * 这里收成一套固定值，所有页面只允许从这里取，不再写裸数字。
 *
 * 取值依据 ColorOS 17 的清理存储页（用户给的参考图）实测比例：
 *   - 卡片之间 ≈ 16dp
 *   - 分组标题与它的卡片 ≈ 8dp（标题像「贴在卡片上沿」）
 *   - 分组标题之前要明显大于卡间距，才有「换了一组」的感觉 ≈ 22dp
 */
object LsSpace {
    /** 页面左右边距 */
    val page = 16.dp

    /** 页头到第一项的总间距，包含列表项自带的间隔。 */
    val headerAfter = 20.dp
    val listGap = 8.dp
    val rulesGap = 10.dp

    /** 同级卡片 / 区块之间 */
    val card = 16.dp

    /** 分组标题（SectionHeader）之前：拉开上一组 */
    val groupBefore = 22.dp

    /** 分组标题与它的卡片之间 */
    val groupAfter = 8.dp

    /** 最后一项与浮岛间保留一个卡片间距，不重复叠加系统导航栏。 */
    val navClearance @Composable get() = LocalNavHeight.current + card

    /**
     * 顶部玻璃区在状态栏之外多占的高度（2026-11-20）。
     *
     * 玻璃模糊区从「只盖状态栏」扩到「状态栏 + 这一截」，内容下滑时标题也会被糊掉，
     * 顶部是一整片毛玻璃。各页面标题的初始位置要让到这之下（否则标题静止时就发虚）。
     */
    val statusGlass = 30.dp
}
