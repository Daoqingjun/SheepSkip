package com.sheepskip.app.ui.pages

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls

@Composable
internal fun StatementPage(kind: String, isCurrent: Boolean, onBack: () -> Unit) {
    val c = ls
    val context = LocalContext.current
    val title = when (kind) { "privacy" -> "隐私声明"; "testing" -> "测试声明"; else -> "开源声明" }
    var license by remember { mutableStateOf<OpenSourceLicense?>(null) }
    val version = remember(context) {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    BackHandler(enabled = isCurrent && license == null, onBack = onBack)
    val scroll = rememberScrollState()
    SubpageHeader(title, onBack, scroll) { top ->
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(top = top).navigationBarsPadding()
            .padding(horizontal = LsSpace.page).padding(bottom = LsSpace.card)) {
            SubpageIntro(when (kind) {
                "privacy" -> "了解数据如何在本机处理。"
                "testing" -> "使用说明与规则数据来源。"
                else -> "项目来源与第三方许可证。"
            })
            LSCard {
                when (kind) {
                    "privacy" -> {
                        Text(PRIVACY_STATEMENT, fontSize = 13.sp, lineHeight = 21.sp, color = c.textSecondary)
                        Spacer(Modifier.height(LsSpace.card))
                        Text(PRIVACY_DETAILS, fontSize = 12.sp, lineHeight = 19.sp, color = c.textTertiary)
                    }
                    "testing" -> {
                        Text("本版本用于学习研究和测试，按现状提供。使用与分发请遵守各项目的许可和传播限制。",
                            fontSize = 13.sp, lineHeight = 21.sp, color = c.textSecondary)
                        Spacer(Modifier.height(LsSpace.card))
                        Text(TESTING_DETAILS, fontSize = 12.sp, lineHeight = 19.sp, color = c.textTertiary)
                    }
                    else -> {
                        Text("羊跳跳自2.1版本之后，在规则执行层直接内联了 GKD 规则引擎的相关源码，此外还有少量宿主适配代码用于桥接，原始版权归GKD作者及贡献者所有。更多详情可至本项目仓库docs/UPSTREAM.md查阅，在此致谢原作者！",
                            fontSize = 13.sp, lineHeight = 21.sp, color = c.textSecondary)
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        OPEN_SOURCE_ENTRIES.forEachIndexed { index, entry ->
                            if (index > 0) LSHorizontalDivider()
                            SettingRow(title = entry.title, subtitle = entry.subtitle,
                                trailing = { Icon(Icons.Outlined.ChevronRight, null, tint = c.textTertiary) },
                                onClick = { license = entry.license })
                        }
                        Spacer(Modifier.height(LsSpace.card))
                        Text("请在本 APK 的原发布渠道查找与 $version 对应的完整源码包；未找到时，请向该渠道的发布者索取。" +
                            "GKD 上游仓库不含羊跳跳的修改，不能代替本版本的对应源码。",
                            fontSize = 12.sp, lineHeight = 19.sp, color = c.textSecondary)
                        Spacer(Modifier.height(LsSpace.card))
                        LSHorizontalDivider()
                        SettingRow(title = OpenSourceLicense.AUXILIARY.title, subtitle = "ISC、MIT、SATA 2.0 及传播限制",
                            trailing = { Icon(Icons.Outlined.ChevronRight, null, tint = c.textTertiary) },
                            onClick = { license = OpenSourceLicense.AUXILIARY })
                        Text("VolcanoSAhrimp/gkd-rule、Lin-arm/gkd-Rules、AIsouler/GKD_subscription " +
                            "尚未核实再分发许可，部分上游对传播有限制。未获许可前请勿分发这些规则或包含它们的安装包。",
                            fontSize = 12.sp, lineHeight = 19.sp, color = c.textSecondary)
                    }
                }
            }
        }
    }
    license?.let { OpenSourceLicenseDialog(it) { license = null } }
}

private data class LicenseEntry(val title: String, val subtitle: String, val license: OpenSourceLicense)
private val OPEN_SOURCE_ENTRIES = listOf(
    LicenseEntry("GKD v1.13.2（301e7e0）", "GPL-3.0 · github.com/gkd-kit/gkd", OpenSourceLicense.GKD),
    LicenseEntry("Shizuku API 13.1.5", "MIT · github.com/RikkaApps/Shizuku-API", OpenSourceLicense.SHIZUKU),
    LicenseEntry("Priv Kit Core 0.20.0 / Input 0.21.0 · HiddenApiBypass 6.2",
        "Apache-2.0 · github.com/priv-kit/priv-kit · github.com/LSPosed/AndroidHiddenApiBypass", OpenSourceLicense.APACHE),
    LicenseEntry("LibADB Android 3.1.1", "Apache-2.0 / BSD-3-Clause · Muntashir Al-Islam、Cameron Gutman", OpenSourceLicense.LIBADB),
    LicenseEntry("SPAKE2 Android 2.2.1", "LGPL-3.0 · Muntashir Al-Islam · MuntashirAkon/spake2-java", OpenSourceLicense.SPAKE2),
    LicenseEntry("XXPermissions 28.3 / DeviceCompat 2.6", "Apache-2.0 · getActivity · 应用列表权限适配", OpenSourceLicense.APACHE),
    LicenseEntry("Conscrypt 2.5.3", "Apache-2.0 · The Conscrypt Project Authors · google/conscrypt", OpenSourceLicense.APACHE),
    LicenseEntry("Bouncy Castle 1.81", "MIT · The Legion of the Bouncy Castle Inc.", OpenSourceLicense.BOUNCY_CASTLE),
    LicenseEntry("JSON5 与 Kotlin 序列化", "Apache-2.0 · kotlin-json5、kotlinx.serialization", OpenSourceLicense.APACHE)
)

private const val PRIVACY_STATEMENT = "数据本地存储 · 默认不主动联网，用户检查更新时获取规则与版本更新；使用 AI 规则助手时，仅在你点击生成后向所填服务商发送目标描述及预览中的节点数据。不发送截图或设备使用记录。\n\n" +
    "AI 功能默认不请求网络，发送前可预览所选快照的节点内容；跳过记录与已安装应用列表不会随 AI 请求发送。\n\n" +
    "无障碍服务只在窗口切换或开屏广告出现时检查界面控件，命中规则后点「跳过」，用完即弃；主动使用 AI 快照采集时，节点文字保存在本机独立快照和草稿区，密码或可编辑页面不保存。" +
    "直接标记时，仅按需截取一帧用于冻结画面，图片只留内存，停止或确认后释放，不保存、不上传。息屏、桌面、白名单应用一概不检查。\n\n" +
    "支付保护页面整页静默：不读取控件、不识别页面、不执行任何规则。"
private const val PRIVACY_DETAILS = "另外两处都由你主动触发：开启「日志」后只在本机记下脱敏的判断过程，点「分享」才生成临时文件；" +
    "点「开始录制」时会把点到的控件信息写到本机用于生成规则，停止录制后不再记录。详见「常见问题 → 隐私与读屏」。"
private const val TESTING_DETAILS = "主订阅来自 Lin-arm/GKD_subscription。辅助订阅的来源与许可见「开源声明」。" +
    "规则数据与应用代码分别授权，分享规则前请确认已获得相应许可。" +
    "日常跳过只读取本机界面控件，直接标记时按需截取一帧在本机临时显示，不保存或上传图片。"
