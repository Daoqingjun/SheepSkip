package com.sheepskip.app.priv

import android.os.Build

/**
 * 品牌化的一次性配置命令。
 *
 * 2026-12-01 用户定板：一键配置按品牌保留真正用得上的命令 —— 
 *  - **ColorOS（OPPO / 一加 / 真我）**：显示「禁用系统优化」选项 → 解除权限限制 → WSS 授权 → 包名豁免名单；
 *  - **其它品牌**：WSS 授权 + 解除权限限制。
 *
 * ColorOS 的提醒页操作仅供用户手动执行，并提供恢复；不接入自动授权或保活。
 * 命令本体是裸 shell，展示时由界面补上 `adb shell` 前缀。
 * ColorOS 包名豁免命令先读原值、判重追加并回读，不覆盖其它包。
 */
object BrandSetup {
    internal const val WSS_COMMAND = "pm grant com.sheepskip.app android.permission.WRITE_SECURE_SETTINGS"

    internal fun verifiedWssResult(raw: Privilege.Result, before: Boolean, after: Boolean): Privilege.Result = when {
        after -> raw.copy(ok = true, output = when {
            before -> "已确认当前用户拥有 WSS 权限，无需重复授权"
            !raw.ok -> "命令返回异常，但已确认当前用户拥有 WSS 权限"
            else -> "已确认当前用户获得 WSS 权限"
        }, error = null)
        raw.ok -> raw.copy(ok = false, output = "", error = "命令已返回，但当前用户仍未获得 WSS 权限")
        else -> raw
    }

    internal fun needsXiaomiWssHelp(command: String, result: Privilege.Result,
        manufacturer: String = Build.MANUFACTURER, brand: String = Build.BRAND): Boolean {
        if (command != WSS_COMMAND || result.ok ||
            (result.channel != Privilege.Channel.ADB && result.channel != Privilege.Channel.SHIZUKU)) return false
        if (listOf(manufacturer, brand).none { it.trim().lowercase() in listOf("xiaomi", "redmi", "poco") }) return false
        return listOfNotNull(result.error, result.output).any { "android.permission.GRANT_RUNTIME_PERMISSIONS" in it }
    }


    internal fun setupPriority(reason: String): Int = when (reason) {
        "shizuku_permission_granted" -> 3
        "channel_connected", "root_server_connected" -> 2
        "app_start", "activity_resume" -> 1
        else -> 0
    }

    internal fun preparePermissions(current: () -> Boolean, hasWss: () -> Boolean, grant: () -> Unit,
        colorOs: Boolean, showEntry: () -> Boolean?, exempt: () -> Boolean): String {
        if (!current()) return "cancelled"
        if (!hasWss() && current()) grant()
        if (!current()) return "cancelled"
        if (!hasWss()) return "wss=false"
        if (!colorOs) return "wss=true"
        val entry = showEntry()
        if (!current()) return "cancelled"
        return "wss=true,entry=$entry,exempt=${exempt()}"
    }

    internal const val OPTIMIZATION_ENTRY = "system_opt_enable"
    internal const val SHOW_SYSTEM_OPTIMIZATION = "settings put secure $OPTIMIZATION_ENTRY 1"

    /** 仅显示开发者选项入口，保留用户的优化开关和系统提醒设置。 */
    internal fun prepareColorOs(context: android.content.Context, current: () -> Boolean): Boolean? {
        if (!isColorOs() || !current() || !com.sheepskip.app.SkipService.canWriteSecure(context)) return null
        val version = runCatching { com.sheepskip.app.ui.Device.read(context).osVersion }.getOrNull() ?: return null
        if (!shouldShowSystemOptimization(true, version)) return null
        return runCatching {
            val resolver = context.contentResolver
            fun shown() = android.provider.Settings.Secure.getInt(resolver, OPTIMIZATION_ENTRY, 0) == 1
            if (!shown() && current()) android.provider.Settings.Secure.putInt(resolver, OPTIMIZATION_ENTRY, 1)
            shown()
        }.getOrDefault(false)
    }
    internal const val A11Y_GUIDE_COMPONENT =
        "com.oplus.safecenter/.accessibility.AccessibilityGuideCloseActivity"
    internal const val DISABLE_A11Y_GUIDE = "pm disable --user 0 $A11Y_GUIDE_COMPONENT"
    internal const val RESTORE_A11Y_GUIDE = "pm enable --user 0 $A11Y_GUIDE_COMPONENT"

    internal fun isGuideCommand(command: String) = command == DISABLE_A11Y_GUIDE || command == RESTORE_A11Y_GUIDE

    internal fun verifyGuideResult(command: String, result: Privilege.Result, readState: () -> Int): Privilege.Result {
        val expected = when (command) {
            DISABLE_A11Y_GUIDE -> android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            RESTORE_A11Y_GUIDE -> android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else -> return result
        }
        if (!result.ok) return result
        return try {
            if (readState() == expected) result
            else result.copy(ok = false, error = "命令已返回，但系统提醒页状态回读不符，未确认生效")
        } catch (_: Exception) {
            result.copy(ok = false, error = "无法回读系统提醒页状态，未确认生效；当前系统可能不支持")
        }
    }

    internal const val EXEMPT_PACKAGE =
        "key=accessibility_turn_off_skip_package; " +
        "current=\$(settings --user 0 get secure \"\$key\") || exit 1; " +
        "[ \"\$current\" != null ] || current=; " +
        "case \"\$current\" in *[!a-zA-Z0-9_.:]*) echo \"invalid list; unchanged\" >&2; exit 1;; esac; " +
        "case \":\$current:\" in *:com.sheepskip.app:*) ;; *) " +
        "settings --user 0 put secure \"\$key\" \"\${current:+\$current:}com.sheepskip.app\" || exit 1;; esac; " +
        "current=\$(settings --user 0 get secure \"\$key\") || exit 1; " +
        "case \":\$current:\" in *:com.sheepskip.app:*) ;; " +
        "*) echo \"readback failed\" >&2; exit 1;; esac"

    /** 只认厂商 ROM 版本，不把 Android 版本当成 ColorOS 版本。 */
    internal fun shouldShowSystemOptimization(colorOs: Boolean, versions: String): Boolean {
        if (!colorOs) return false
        val major = versions.lineSequence().mapNotNull {
            Regex("(?i)^(?:ColorOS\\s*|V)?(\\d+)(?:\\.|$)")
                .find(it.trim())?.groupValues?.get(1)?.toIntOrNull()
        }.firstOrNull()
        return major != null && major >= 16
    }

    data class SetupCommand(
        val title: String,
        val command: String,
        val note: String? = null,
        val restoreCommand: String? = null
    ) {
        /** 复合命令整体交给设备 shell，防止分号或变量在电脑端展开。 */
        val displayCommand: String get() = if (command == EXEMPT_PACKAGE) "adb shell '$command'" else "adb shell $command"
    }

    /** 是不是 ColorOS 系（OPPO / 一加 / 真我）。 */
    fun isColorOs(): Boolean {
        val s = "${Build.MANUFACTURER} ${Build.BRAND} ${Build.DISPLAY}".lowercase()
        return s.contains("oppo") || s.contains("realme") || s.contains("oneplus")
    }

    /** 品牌名（界面上一句话说明用的是哪套命令）。 */
    fun brandLabel(): String = when {
        isColorOs() -> "ColorOS 系（OPPO / 一加 / 真我）"
        else -> "${Build.MANUFACTURER.ifBlank { Build.BRAND }}"
    }

    /** 按品牌给出的配置命令序列。 */
    fun commands(): List<SetupCommand> = commands(isColorOs())

    internal fun commands(colorOs: Boolean): List<SetupCommand> =
        if (colorOs) colorOsCommands() else genericCommands()

    private fun colorOsCommands(): List<SetupCommand> = listOf(
        SetupCommand(
            title = "显示禁用系统优化",
            command = SHOW_SYSTEM_OPTIMIZATION,
            note = "ColorOS 中文界面默认隐藏这一项，执行后显示。\n\n" +
                "显示之后，再到开发者选项中，下滑到最后一页，找到禁用系统优化，开启。等执行完下述命令，再关闭本选项。"
        ),
        SetupCommand(
            title = "解除权限限制",
            command = "appops set com.sheepskip.app ACCESS_RESTRICTED_SETTINGS allow",
            note = "解除系统对羊跳跳的权限限制，才可以开启无障碍服务。"
        ),
        SetupCommand(
            title = "WSS 授权",
            command = WSS_COMMAND,
            note = "授予写入系统设置权限（WRITE_SECURE_SETTINGS），重启掉无障碍也能自愈，保障服务正常运行。（强烈推荐）"
        ),
        SetupCommand(
            title = "加入 ColorOS 豁免名单",
            command = EXEMPT_PACKAGE,
            note = "加入本包自动关闭豁免名单；与下方的系统提醒页开关相互独立。"
        ),
        SetupCommand(
            title = "关闭无障碍提醒弹窗",
            command = DISABLE_A11Y_GUIDE,
            note = "禁用系统的无障碍提醒页，对其它应用的同类提醒也会生效。",
            restoreCommand = RESTORE_A11Y_GUIDE
        )
    )

    private fun genericCommands(): List<SetupCommand> = listOf(
        SetupCommand(
            title = "WSS 授权",
            command = WSS_COMMAND,
            note = "授予写入系统设置权限（WRITE_SECURE_SETTINGS），重启掉无障碍也能自愈，保障服务正常运行。（强烈推荐）"
        ),
        SetupCommand(
            title = "解除权限限制",
            command = "appops set com.sheepskip.app ACCESS_RESTRICTED_SETTINGS allow",
            note = "解除系统对羊跳跳的权限限制（或叫受限制的权限），才可以开启无障碍服务。"
        )
    )

}
