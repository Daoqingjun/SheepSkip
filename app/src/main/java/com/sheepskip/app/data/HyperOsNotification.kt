package com.sheepskip.app.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 小米按 XA 本地通知路径尝试；vivo 未配置厂商接入时保持普通通知回退。 */
internal object FluidCloudPolicy {
    const val BANNER_HINT = "应用未入驻该生态开发者，系统会降级为通知横幅"
    const val BANNER_HINT_MS = 5_000L
    fun usesBanner(xiaomi: Boolean, vivo: Boolean, manufacturer: String, brand: String,
        vivoConfigured: Boolean): Boolean = when {
        xiaomi -> false
        vivo -> !vivoConfigured
        else -> listOf(manufacturer, brand).any {
            it.lowercase() in setOf("vivo", "iqoo")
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
    fun hint(): String? {
        if (!isXiaomiSystem) return null
        return when {
            focusProtocol == 1 -> "系统报告不支持超级岛模板，仍将提交实时通知请求"
            focusProtocol == 2 -> "系统报告仅支持焦点通知，实际展示由系统决定"
            supportsIsland == false -> "设备报告不支持超级岛，实际展示由系统决定"
            canShowFocus == false -> "系统未允许焦点通知，请检查通知设置"
            focusProtocol == null || supportsIsland == null || canShowFocus == null -> "未能确认超级岛能力或焦点通知权限，仍将提交实时通知请求"
            else -> null
        }
    }

    // Like XA, probes are diagnostic only; the ROM decides whether to consume the template.
    val useFocusTemplate: Boolean
        get() = isXiaomiSystem
    val includeIsland: Boolean
        get() = isXiaomiSystem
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
                // Match XA's first/update presentation and leave fallback to the system.
                put("islandFirstFloat", true)
                put("enableFloat", true)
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
