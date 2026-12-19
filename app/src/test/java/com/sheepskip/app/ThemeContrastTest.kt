package com.sheepskip.app

import java.io.File
import kotlin.math.pow
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeContrastTest {
    private val ui = File("src/main/java/com/sheepskip/app/ui")

    @Test fun heroAndPillTextRemainReadableAcrossThemesAndOverlays() {
        val source = ui.resolve("theme/Theme.kt").readText()
        fun palette(mode: String) = source.substringAfter("private val $mode = LsColors(").substringBefore("\n)")
        for (mode in listOf("Light", "Dark")) {
            val current = palette(mode)
            fun color(name: String): Int {
                val shared = current.contains("$name = Light.$name,")
                return Regex("""\b$name\s*=\s*Color\(0x([0-9A-Fa-f]{8})\)""")
                    .find(if (shared) palette("Light") else current)!!.groupValues[1].toLong(16).toInt()
            }
            fun blend(base: Int, over: Int, intensity: Double = 1.0): Int {
                val alpha = (over ushr 24) / 255.0 * intensity
                return listOf(16, 8, 0).sumOf { shift ->
                    val a = (base ushr shift) and 255
                    val b = (over ushr shift) and 255
                    ((1 - alpha) * a + alpha * b).roundToInt() shl shift
                }
            }
            fun luminance(rgb: Int, shade: Int = 0): Double {
                val composite = blend(rgb, shade)
                fun channel(shift: Int): Double {
                    val v = ((composite ushr shift) and 255) / 255.0
                    return if (v <= .04045) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
                }
                return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
            }
            val light = mode == "Light"
            fun checkContrast(label: String, text: Int, bg: Double) {
                val fg = luminance(text)
                assertTrue(text ushr 24 == 255 && fg < bg)
                val ratio = (maxOf(fg, bg) + .05) / (minOf(fg, bg) + .05)
                assertTrue("$mode $label: $ratio", ratio >= 4.5)
            }
            val scrim = color("heroScrim")
            assertTrue(scrim == 0)
            for (point in listOf("heroCardStart", "heroCardMid", "heroCardEnd")) {
                val surface = blend(color(point), scrim)
                if (!light) {
                    val green = (surface shr 8) and 255
                    assertTrue("$point 夜间卡面失去薄荷色", green - ((surface shr 16) and 255) >= 40 && green > (surface and 255))
                    assertTrue("$point 夜间亮度不合适", luminance(surface) in .40.. .72)
                }
                for (overlay in listOf(0, color("heroGlint"), color("heroShade"))) {
                    val base = blend(surface, overlay)
                    for (strength in listOf(0.0, .5, 1.0)) {
                        val lit = blend(base, color("heroLift"), strength)
                        for (token in listOf("heroCardTitle", "heroCardMuted")) {
                            checkContrast("$point/$token/$strength", color(token), luminance(lit))
                        }
                        checkContrast("badge $point/$strength", color("heroCardTitle"),
                            luminance(lit, color("heroBadgeTint")))
                    }
                }
            }
            if (light) {
                // 参考图使用浅薄荷玻璃卡，深墨绿字的 4.5:1 对比度仍由上方逐点保证。
                val left = luminance(color("heroCardStart"))
                assertTrue(left in .60.. .75)
                assertTrue(left < luminance(color("heroCardMid")))
                assertTrue(luminance(color("heroCardMid")) < luminance(color("heroCardEnd")))
            }
            val fills = Regex("Color\\(0x([0-9A-F]{8})\\)").findAll(source.substringAfter("LsColors.recordingFill").substringBefore("\n"))
                .map { it.groupValues[1].toLong(16).toInt() }.toList()
            val fill = if (light) fills.last() else fills.first()
            assertTrue(fill ushr 24 in 1..254)
            for (base in listOf(0, 0xffffff)) {
                val fg = luminance(color("textPrimary"))
                val bg = luminance(blend(base, fill))
                assertTrue("$mode recording surface", (maxOf(fg, bg) + .05) / (minOf(fg, bg) + .05) >= 4.5)
            }
            // Brand buttons remain independent of the recording surface.
            assertTrue(1.05 / (luminance(color("heroEnd")) + .05) >= 4.5)
            assertTrue(color("choicePillBg") == (if (light) 0xFFEBEEF1 else 0xFF34383E).toInt())
            assertTrue(color("choicePillText") == (if (light) 0xFF505962 else 0xFFE0E4E9).toInt())
            for (role in listOf("neutralPill", "choicePill")) {
                val text = luminance(color("${role}Text"))
                val bg = luminance(color("${role}Bg"))
                val ratio = (maxOf(text, bg) + .05) / (minOf(text, bg) + .05)
                assertTrue("$mode $role: $ratio", ratio >= 4.5)
            }
        }
    }

    @Test fun heroMascotsStayFramelessWithCachedStaticLight() {
        val card = ui.resolve("Components.kt").readText().substringAfter("fun GreenGradientCard(").substringBefore("\n}")
        assertTrue(card.contains("drawWithCache") && card.contains("Brush.radialGradient"))
        // 左侧光晕和上沿反光必须在文字留白内淡出，正文配色由上面的对比度测试覆盖。
        assertTrue(card.contains("glow(Offset.Zero, 74.dp)") && card.contains("endY = 18.dp.toPx()"))
        assertTrue(card.contains("glow(corner, 78.dp)") && card.contains("pivot = corner"))
        assertTrue(card.contains("scale(1f,") && card.contains("horizontal = horizontalPadding, vertical = 18.dp"))
        assertTrue(card.contains("horizontalPadding: Dp = 16.dp"))
        val mascot = ui.resolve("Components.kt").readText().substringAfter("fun SheepMascot(").substringBefore("\n}")
        assertTrue(mascot.contains("width(size * .60f).requiredSize(size)"))
        assertTrue(!card.contains("horizontalGradient") && !card.contains("InfiniteTransition"))
        for (page in listOf("HomePage", "AboutPage")) {
            val source = ui.resolve("pages/$page.kt").readText()
            val cardCall = if (page == "HomePage") "GreenGradientCard(lightStrength = .50f) {" else "GreenGradientCard(horizontalPadding = 14.dp) {"
            assertTrue(source.contains(cardCall))
            val header = source.substringAfter(cardCall).substringBefore("Column(Modifier.weight(1f))")
            assertTrue(header.contains("SheepMascot(size = 60.dp)"))
            assertTrue(!header.contains(".background(") && !header.contains(".border(") && !header.contains(".clip("))
            assertTrue(!source.contains("appearance = true"))
        }
    }

    @Test fun ruleButtonsChoicesAndDismissShareFlatAppearance() {
        val source = ui.resolve("Components.kt").readText()
        fun body(name: String) = source.substringAfter("fun $name(").substringBefore("\n}")
        val dismiss = body("LsAlertDialog").substringAfter("if (dismissButton != null)").substringBefore("dismissButton()")
        for (button in listOf(body("OutlinePill"), body("ChoiceChip"), dismiss)) {
            assertTrue(button.contains("c.choicePillBg") && button.contains("c.choicePillText"))
            assertTrue(!button.contains(".border(") && !button.contains("BorderStroke("))
        }
        val rules = ui.resolve("pages/RulesPage.kt").readText()
        assertTrue(rules.contains("OutlinePill(\"导入\""))
        assertTrue(!rules.contains("Text(\"取消\", color = c.textSecondary)"))
    }

    @Test fun mintBackdropAndFiveMetricIconsShareExistingComponents() {
        val glass = ui.resolve("Glass.kt").readText().substringAfter("fun LSGradientBackdrop(").substringBefore("fun LSGlassCard(")
        assertTrue(glass.contains("c.backdropTop") && glass.contains("c.backdropMid") && glass.contains("c.backdropBottom"))
        assertTrue(glass.contains("drawWithCache") && glass.contains("drawOval"))
        assertTrue(!glass.contains("InfiniteTransition") && !glass.contains("hazeBlur("))
        val home = ui.resolve("pages/HomePage.kt").readText()
        for (name in listOf("Apps", "Bolt", "Today", "CalendarMonth", "QueryStats")) {
            assertTrue(home.contains("Icons.Filled.$name)"))
        }
        assertTrue(ui.resolve("pages/AppsPage.kt").readText().contains("LSGradientBackdrop(hazeState = backdropHaze)"))
        assertTrue(ui.resolve("../MainActivity.kt").readText().contains("if (!appsTab) LSGradientBackdrop(hazeState = hazeState)"))
    }

    @Test fun cardsAndRowsUseTheirThemeRoles() {
        val components = ui.resolve("Components.kt").readText()
        fun body(name: String) = components.substringAfter("fun $name(", "").substringBefore("\n}")
        assertTrue(body("SectionHeader").contains("c.sectionTitle"))
        assertTrue(body("SectionHeader").contains("c.textSecondary"))
        assertTrue(body("SettingRow").contains("c.textHeading"))
        assertTrue(body("SettingRow").contains("c.textSecondary"))
        assertTrue(body("LSHorizontalDivider").contains("ls.divider"))
        for (page in listOf("HomePage", "AboutPage")) {
            val source = ui.resolve("pages/$page.kt").readText()
            assertTrue(source.contains("c.heroCardTitle"))
            assertTrue(source.contains("c.heroCardMuted"))
        }
    }
}
