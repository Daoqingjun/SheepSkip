package com.sheepskip.app.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 未配置厂商接入时允许普通通知回退；不把 ColorOS 当成 HyperOS。 */
internal object FluidCloudPolicy {
    const val BANNER_HINT = "应用未入驻该生态开发者，系统会降级为通知横幅"
    const val BANNER_HINT_MS = 5_000L
    fun usesBanner(xiaomi: Boolean, vivo: Boolean, manufacturer: String, brand: String,
        xiaomiConfigured: Boolean, vivoConfigured: Boolean): Boolean = when {
        xiaomi -> !xiaomiConfigured
        vivo -> !vivoConfigured
        else -> listOf(manufacturer, brand).any {
            it.lowercase() in setOf("xiaomi", "redmi", "poco", "vivo", "iqoo")
        }
    }
    fun countText(today: Int) = "今日已跳${today.coerceAtLeast(0)}次"
}

/** Capability and template data; framework access stays in FluidCloudNotification. */
internal data class HyperOsNotificationSupport(
    val isXiaomiSystem: Boolean,
    val focusProtocol: Int? = null,
    val supportsIsland: Boolean? = null,
    val canShowFocus: Boolean? = null,
) {
    fun hint(configured: Boolean): String? {
        if (!isXiaomiSystem) return null
        val device = when {
            focusProtocol == 1 -> "当前系统不支持超级岛模板"
            focusProtocol == 2 -> "当前系统仅支持焦点通知"
            supportsIsland == false -> "设备报告不支持超级岛"
            canShowFocus == false -> "系统未允许焦点通知，请检查通知设置"
            focusProtocol == null || supportsIsland == null || canShowFocus == null -> "未能确认超级岛能力或焦点通知权限"
            else -> null
        }
        if (!configured && includeIsland) return listOfNotNull(device, "尚未配置小米平台 APP_ID 或完成准入，改用普通通知").joinToString("。")
        return device
    }

    // An unknown probe must not disable a ROM that can consume the XA template.
    val useFocusTemplate: Boolean
        get() = isXiaomiSystem && (focusProtocol == null || focusProtocol >= 2)
    val includeIsland: Boolean
        get() = useFocusTemplate && supportsIsland != false && focusProtocol != 2
}

internal object HyperOsNotification {
    fun isXiaomiSystem(hyperOsVersion: String?, miuiVersion: String?, protocol: Int?,
        canShowFocus: Boolean?): Boolean =
        !hyperOsVersion.isNullOrBlank() || !miuiVersion.isNullOrBlank() ||
            (protocol ?: 0) > 0 || canShowFocus != null

    /** HyperOS 焦点通知 / 超级岛参数（param_v2）。 */
    fun parameters(appName: String, text: String, durationSeconds: Int, includeIsland: Boolean): String {
        val content = text.ifBlank { appName }
        val shortTitle = content.take(4)
        val picInfo = buildJsonObject {
            put("type", 1)
            put("pic", "miui.focus.pic_imageText")
        }
        return buildJsonObject {
            put("param_v2", buildJsonObject {
                // Template protocol 1 is distinct from the system OS1/OS2/OS3 probe.
                put("protocol", 1)
                put("business", "sheepskip_action_tip")
                put("timeout", maxOf(1, (durationSeconds + 59) / 60))
                put("updatable", true)
                put("reopen", "reopen")
                // 直接展示岛摘要；无权限时不退化为普通横幅。
                put("filterWhenNoPermission", true)
                put("islandFirstFloat", false)
                put("enableFloat", false)
                put("ticker", content.take(16))
                put("tickerPic", "miui.focus.pic_ticker")
                put("aodTitle", shortTitle)
                put("aodPic", "miui.focus.pic_aod")
                if (includeIsland) put("param_island", buildJsonObject {
                    put("islandProperty", 1)
                    put("islandTimeout", durationSeconds)
                    put("bigIslandArea", buildJsonObject {
                        put("imageTextInfoLeft", buildJsonObject {
                            put("type", 1)
                            put("picInfo", picInfo)
                            put("textInfo", buildJsonObject {
                                put("title", shortTitle)
                                put("content", content.take(4))
                                put("useHighLight", false)
                            })
                        })
                        put("textInfo", buildJsonObject {
                            put("title", content.take(4))
                            put("content", content.take(8))
                        })
                    })
                    put("smallIslandArea", buildJsonObject { put("picInfo", picInfo) })
                })
                put("baseInfo", buildJsonObject {
                    put("title", appName)
                    put("content", content.take(32))
                    put("type", 1)
                })
            })
        }.toString()
    }
}
