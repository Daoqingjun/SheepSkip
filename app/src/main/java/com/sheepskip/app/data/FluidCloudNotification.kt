package com.sheepskip.app.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.Layout
import android.text.style.AlignmentSpan
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.sheepskip.app.BuildConfig
import com.sheepskip.app.MainActivity
import com.sheepskip.app.R

/**
 * 小米叠加 Live Update 与超级岛模板；vivo 未配置时仍回退普通通知。8 秒撤回。
 */
object FluidCloudNotification {
    internal const val ID = 2780
    internal const val CHANNEL = "sheepskip_fluid_cloud"
    internal const val ISLAND_CHANNEL = "sheepskip_native_island_v2"
    internal const val XIAOMI_CHANNEL = "sheepskip_xiaomi_action_tip"
    internal const val BANNER_CHANNEL = "sheepskip_skip_banner"
    internal const val DURATION_MS = 8_000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var dismiss: Runnable? = null
    private val notificationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var generation = 0L
    private var vivoPosted = false
    private val vivoRom by lazy {
        VivoAtomicNotification.isVivoSystem(systemProperty("ro.vivo.os.version"),
            systemProperty("ro.vivo.os.name"))
    }
    /** 仅读缓存的ROM属性；不访问厂商Provider，不申请权限。 */
    fun usesBanner() = FluidCloudPolicy.usesBanner(xiaomiRom, vivoRom, Build.MANUFACTURER, Build.BRAND,
        BuildConfig.VIVO_ATOMIC_SCENE.isNotBlank())

    private fun channel(system: HyperOsNotificationSupport) = when {
        usesBanner() -> BANNER_CHANNEL
        system.isXiaomiSystem -> XIAOMI_CHANNEL
        vivoRom -> ISLAND_CHANNEL
        else -> CHANNEL
    }

    // Immutable ROM properties are cached; focus permission is read afresh off the main thread.
    private val xiaomiRom by lazy {
        HyperOsNotification.isXiaomiSystem(systemProperty("ro.mi.os.version.name"),
            systemProperty("ro.miui.ui.version.name"), null, null) ||
            listOf(Build.MANUFACTURER, Build.BRAND).any {
                it.lowercase() in setOf("xiaomi", "redmi", "poco")
            }
    }

    private fun systemProperty(key: String): String? = runCatching {
        (Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, key) as? String)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    internal fun readSystemSupport(context: Context): HyperOsNotificationSupport {
        val protocol = runCatching {
            Settings.System.getString(context.contentResolver, "notification_focus_protocol")?.toIntOrNull()
        }.getOrNull()?.takeIf { it > 0 }
        val xiaomi = xiaomiRom || (protocol ?: 0) > 0
        // Never call a vendor ContentProvider on non-Xiaomi systems.
        val focus = if (xiaomi) runCatching {
            val result = context.contentResolver.call(Uri.parse("content://miui.statusbar.notification.public"),
                "canShowFocus", null, Bundle().apply { putString("package", context.packageName) })
            if (result?.containsKey("canShowFocus") == true) result.getBoolean("canShowFocus") else null
        }.getOrNull() else null
        val island = if (xiaomi) systemProperty("persist.sys.feature.island")?.let {
            when (it.lowercase()) {
                "1", "true", "y", "yes", "on" -> true
                "0", "false", "n", "no", "off" -> false
                else -> null
            }
        } else null
        return HyperOsNotificationSupport(xiaomi, protocol, island, focus)
    }

    private val supportsLiveUpdate by lazy {
        Build.VERSION.SDK_INT >= 36 && runCatching {
            Notification.Builder::class.java.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
        }.isSuccess
    }

    /** null 表示系统通知开关已就绪；是否展示为岛仍由系统决定。 */
    suspend fun permissionHint(context: Context): String? = withContext(Dispatchers.IO) {
        readPermissionHint(context)
    }

    private fun readPermissionHint(context: Context): String? {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return "请允许通知权限"
        val system = readSystemSupport(context)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(channel(system))?.importance == NotificationManager.IMPORTANCE_NONE) {
            return if (usesBanner()) "请开启「跳过提示横幅」通知类别" else "请开启「流体云上岛」通知类别"
        }
        if (usesBanner()) return null
        if (system.isXiaomiSystem) system.hint()?.let { return it }
        if (vivoRom) return VivoAtomicNotification.hint(BuildConfig.VIVO_ATOMIC_SCENE)
        val canPromote = if (supportsLiveUpdate) runCatching {
            NotificationManager::class.java.getMethod("canPostPromotedNotifications")
                .invoke(context.getSystemService(NotificationManager::class.java)) as Boolean
        }.getOrNull() else null
        return if (canPromote == false) "请开启系统「实时更新/流体云」权限" else null
    }

    fun openSettings(context: Context): Boolean {
        val actions = if (vivoRom || !NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            listOf(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        } else listOf("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS", Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        for (action in actions) {
            if (runCatching {
                context.startActivity(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess) return true
        }
        return false
    }

    fun show(context: Context, text: String, previewResult: ((String) -> Unit)? = null) {
        val app = context.applicationContext
        notificationScope.launch {
            val requestGeneration = ++generation
            val system = withContext(Dispatchers.IO) { readSystemSupport(app) }
            if (requestGeneration != generation) return@launch
            // 动作回调排队后用户可能关闭开关；派发前再读持久化值。
            if (!app.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
                    .getBoolean("fluid_cloud_enabled", false)) return@launch
            try {
                val manager = NotificationManagerCompat.from(app)
                if (!manager.areNotificationsEnabled()) {
                    previewResult?.invoke("未发送测试通知，请允许应用通知")
                    return@launch
                }
                val bannerFallback = usesBanner()
                val unavailable = when {
                    bannerFallback -> null
                    vivoRom -> VivoAtomicNotification.hint(BuildConfig.VIVO_ATOMIC_SCENE)
                    else -> null
                }
                if (unavailable != null) {
                    cancelPosted(manager)
                    previewResult?.invoke("未发送测试通知：$unavailable")
                    RunLog.event("feedback.fluid_cloud", "posted" to false, "reason" to "vendor_not_ready")
                    return@launch
                }
                ensureChannel(app, system)
                if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(channel(system))?.importance == NotificationManager.IMPORTANCE_NONE) {
                    previewResult?.invoke("未发送测试通知，请开启流体云通知类别")
                    return@launch
                }
                val notification = buildNotification(app, text, system)
                @android.annotation.SuppressLint("MissingPermission")
                manager.notify(ID, notification)
                if (vivoRom && !bannerFallback) vivoPosted = true
                dismiss?.let(mainHandler::removeCallbacks)
                dismiss = Runnable { cancelPosted(manager); dismiss = null }.also {
                    mainHandler.postDelayed(it, DURATION_MS)
                }
                previewResult?.invoke(if (bannerFallback) "测试通知已提交，系统决定是否显示顶部横幅" else "测试通知已提交，是否上岛请查看状态栏")
                RunLog.event("feedback.fluid_cloud", "posted" to true,
                    "liveUpdateApi" to supportsLiveUpdate,
                    "xiaomiSystem" to system.isXiaomiSystem, "focusProtocol" to system.focusProtocol,
                    "supportsIsland" to system.supportsIsland, "canShowFocus" to system.canShowFocus,
                    "fallback" to bannerFallback,
                    "promotedRequested" to notification.extras.getBoolean("android.requestPromotedOngoing", false),
                    "focusTemplate" to notification.extras.containsKey("miui.focus.param"),
                    "islandTemplate" to (notification.extras.containsKey("miui.focus.param") && system.includeIsland))
            } catch (error: Exception) {
                previewResult?.invoke("测试通知发送失败，请检查通知设置")
                RunLog.w("FLUID-CLOUD ${error.javaClass.simpleName}: ${error.message}")
            }
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        notificationScope.launch {
            ++generation // Discard a pending capability query when disabled/disconnected.
            dismiss?.let(mainHandler::removeCallbacks)
            dismiss = null
            runCatching { cancelPosted(NotificationManagerCompat.from(app)) }
        }
    }

    private fun cancelPosted(manager: NotificationManagerCompat) {
        manager.cancel(ID)
        if (vivoRom) manager.cancel(VivoAtomicNotification.CANCEL_TAG, ID)
        vivoPosted = false
    }

    private fun ensureChannel(context: Context, system: HyperOsNotificationSupport) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java)
        // A new template channel must not revive notifications the user explicitly blocked.
        val xiaomiLegacyBlocked = system.isXiaomiSystem && manager.getNotificationChannel(XIAOMI_CHANNEL) == null &&
            listOf(BANNER_CHANNEL, ISLAND_CHANNEL).any {
                manager.getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE
            }
        manager.createNotificationChannel(
            // Xiaomi's new DEFAULT channel must not inherit the old native-island LOW importance.
            NotificationChannel(channel(system), if (usesBanner()) "跳过提示横幅" else "流体云上岛",
                when {
                    usesBanner() -> NotificationManager.IMPORTANCE_HIGH
                    xiaomiLegacyBlocked -> NotificationManager.IMPORTANCE_NONE
                    system.isXiaomiSystem -> NotificationManager.IMPORTANCE_DEFAULT
                    vivoRom -> NotificationManager.IMPORTANCE_LOW
                    else -> NotificationManager.IMPORTANCE_DEFAULT
                }).apply {
                description = "开屏广告跳过后的实时提示"
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    internal fun buildNotification(context: Context, text: String,
        system: HyperOsNotificationSupport): Notification {
        // 保留原生实时通知模板，正文用段落样式声明左对齐，展开后同样生效。
        val preferences = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
        val day = skipPeriodKeys(System.currentTimeMillis()).day
        val today = if (preferences.getString("stat_date", "") == day)
            preferences.getInt("today_count", 0) else 0
        val body = SpannableString(FluidCloudPolicy.countText(today)).apply {
            setSpan(AlignmentSpan.Standard(Layout.Alignment.ALIGN_NORMAL), 0, length,
                Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        }
        val intent = PendingIntent.getActivity(context, ID, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (!usesBanner() && !vivoRom && Build.VERSION.SDK_INT >= 36 && supportsLiveUpdate) {
            runCatching {
                val builder = Notification.Builder(context, channel(system))
                    .setSmallIcon(R.drawable.ic_sheep_notification)
                    .setContentTitle(text)
                    .setContentText(body)
                    // 岛/卡片本体不跳转，只有明确点击「查看」才打开应用。
                    .addAction(Notification.Action.Builder(null as Icon?, "查看", intent).build())
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setColorized(false)
                    .setTimeoutAfter(DURATION_MS)
                runCatching {
                    val styleClass = Class.forName("android.app.Notification\$ProgressStyle")
                    val style = styleClass.getDeclaredConstructor().newInstance()
                    styleClass.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType).invoke(style, true)
                    styleClass.getMethod("setProgress", Int::class.javaPrimitiveType).invoke(style, 50)
                    val segmentClass = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
                    val segment = segmentClass.getConstructor(Int::class.javaPrimitiveType).newInstance(100)
                    styleClass.getMethod("addProgressSegment", segmentClass).invoke(style, segment)
                    runCatching {
                        styleClass.getMethod("setProgressTrackerIcon", Icon::class.java)
                            .invoke(style, Icon.createWithResource(context, R.drawable.ic_sheep))
                    }
                    builder.setStyle(style as Notification.Style).setCategory(Notification.CATEGORY_PROGRESS)
                }.onFailure {
                    if (!system.isXiaomiSystem) throw it
                    builder.setStyle(Notification.BigTextStyle().bigText(body))
                    RunLog.w("FLUID-CLOUD Xiaomi ProgressStyle fallback: ${it.javaClass.simpleName}")
                }
                Notification.Builder::class.java.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                    .invoke(builder, true)
                runCatching {
                    Notification.Builder::class.java.getMethod("setShortCriticalText", String::class.java)
                        .invoke(builder, text.take(6))
                }
                return builder.build().apply {
                    extras.putBoolean("android.requestPromotedOngoing", true)
                    if (system.useFocusTemplate) attachHyperOsExtras(context, this, text, system.includeIsland)
                }
            }.onFailure { RunLog.w("FLUID-CLOUD Live Update fallback: ${it.javaClass.simpleName}") }
        }
        return NotificationCompat.Builder(context, channel(system))
            .setSmallIcon(R.drawable.ic_sheep_notification)
            .setContentTitle(text)
            .setContentText(body)
            .addAction(0, "查看", intent)
            .setOngoing(!usesBanner())
            .setOnlyAlertOnce(true)
            .apply {
                if (usesBanner()) setPriority(NotificationCompat.PRIORITY_HIGH) else setSilent(true)
                if (system.isXiaomiSystem) setStyle(NotificationCompat.BigTextStyle().bigText(body))
            }
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setTimeoutAfter(DURATION_MS)
            .build().apply {
                if (usesBanner()) return@apply
                if (system.useFocusTemplate) {
                    extras.putBoolean("android.requestPromotedOngoing", true)
                    attachHyperOsExtras(context, this, text, system.includeIsland)
                } else if (vivoRom) extras.putAll(VivoAtomicNotification.extras(context.getString(R.string.app_name),
                    text, BuildConfig.VIVO_ATOMIC_SCENE, Icon.createWithResource(context, R.drawable.ic_sheep),
                    intent, (DURATION_MS / 1000L).toInt(), vivoPosted))
            }
    }

    private fun attachHyperOsExtras(context: Context, notification: Notification, text: String,
        includeIsland: Boolean) {
        // Match XA: template failure must not discard an otherwise valid notification.
        runCatching {
            val icon = Icon.createWithResource(context, R.drawable.ic_sheep)
            val pics = Bundle().apply {
                putParcelable("miui.focus.pic_imageText", icon)
                putParcelable("miui.focus.pic_ticker", icon)
                putParcelable("miui.focus.pic_aod", icon)
            }
            val parameters = HyperOsNotification.parameters(context.getString(R.string.app_name), text,
                (DURATION_MS / 1000L).toInt(), includeIsland)
            notification.extras.putBundle("miui.focus.pics", pics)
            notification.extras.putString("miui.focus.param", parameters)
        }.onFailure { RunLog.w("FLUID-CLOUD Xiaomi template fallback: ${it.javaClass.simpleName}") }
    }
}
