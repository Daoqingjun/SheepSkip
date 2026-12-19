package com.sheepskip.app.engine

/**
 * 辅助订阅源的配置与运行状态（多 GKD 订阅源接入 · 阶段 0）。
 *
 * 辅助源与 master 订阅（sub_*）完全隔离：配置存在 Settings 的独立表，
 * 缓存落在 files/sheepskip/gkd_aux_<key>.json5，状态与配置同表存储。
 */
data class AuxSourceConfig(
    val key: String,
    val name: String,
    val primaryUrl: String,
    val mirrorUrls: List<String>,
    val expectedId: Long,
    val expectedVersion: Int,
    val cacheFile: String,
    val license: String,
    val attribution: String,
    val builtin: Boolean,
    val enabled: Boolean,
    // 删源后只保留地址摘要用于重加时找回原 key，不保存可用的同步地址。
    val detachedUrlHash: String = "",
    // 地址迁移后，旧文件声明的版本端点不能代表新地址。
    val addressChanged: Boolean = false,
    // null 表示沿用规则文件，空串表示新地址未声明探测端点。
    val migratedEndpoint: String? = null,
)

data class AuxSourceState(
    val status: String = "unknown",
    val lastSuccessAt: Long = 0L,
    val lastAttemptAt: Long = 0L,
    val version: Int = 0,
    val message: String = "",
)

data class AuxSource(val config: AuxSourceConfig, val state: AuxSourceState)

/**
 * 内置 6 源的种子配置。URL 已经 GitHub API 核实存在且 curl 实测可达
 * （raw 偶发 000，故镜像回退必需）。MRLC id=2 已被用户排除，不在表内。
 *
 * license 仅记录上游 LICENSE 或 package.json 中的声明，留空表示未核实再分发许可。
 */
object AuxSourceModels {
    // 5506 只撤下订阅入口，已纳入的规则作为固定离线补充保留，沿用原身份以保留规则开关。
    internal val FIXED_5506 = AuxSource(
        AuxSourceConfig("seed-5506", "CKy 固定补充规则", "", emptyList(), 5506L, 26,
            "gkd_aux_seed-5506.json5", "ISC", "CKylinMC", builtin = true, enabled = true),
        AuxSourceState(),
    )

    internal fun canSync(config: AuxSourceConfig): Boolean = config.detachedUrlHash.isEmpty() &&
        (!config.builtin || config.expectedId in setOf(557L, 777L, 1L, 233L))

    internal fun runtimeSources(sources: List<AuxSource>): List<AuxSource> =
        (sources.filterNot { it.config.builtin && it.config.key == FIXED_5506.config.key } + FIXED_5506)
            .filter { it.config.enabled }.distinctBy { it.config.key }.sortedBy { it.config.key }

    internal fun builtinConfig(key: String, expectedId: Long, builtin: Boolean): AuxSourceConfig? {
        if (!builtin) return null
        return (BUILTIN_SOURCES + FIXED_5506).firstOrNull { it.config.key == key && it.config.expectedId == expectedId }?.config
    }

    val BUILTIN_SOURCES: List<AuxSource> = listOf(
        AuxSource(
            AuxSourceConfig(
                key = "seed-557",
                name = "火山虾",
                primaryUrl = "https://raw.githubusercontent.com/VolcanoSAhrimp/gkd-rule/main/dist/gkd.json5",
                mirrorUrls = listOf(
                    "https://volcanosahrimp.github.io/gkd-rule/dist/gkd.json5",
                    "https://fastly.jsdelivr.net/gh/VolcanoSAhrimp/gkd-rule@main/dist/gkd.json5",
                ),
                expectedId = 557L,
                expectedVersion = 79,
                cacheFile = "gkd_aux_seed-557.json5",
                license = "",
                attribution = "VolcanoSAhrimp",
                builtin = true,
                enabled = true,
            ),
            AuxSourceState(),
        ),
        AuxSource(
            AuxSourceConfig(
                key = "seed-777",
                name = "少年阿鲲",
                primaryUrl = "https://gkd-rules-777.pages.dev/gkd.json5",
                mirrorUrls = listOf(
                    "https://raw.githubusercontent.com/Lin-arm/gkd-Rules/main/dist/gkd.json5",
                ),
                expectedId = 777L,
                expectedVersion = 132,
                cacheFile = "gkd_aux_seed-777.json5",
                license = "",
                attribution = "Lin-arm",
                builtin = true,
                enabled = true,
            ),
            AuxSourceState(),
        ),
        AuxSource(
            AuxSourceConfig(
                key = "seed-1",
                name = "梦念逍遥",
                primaryUrl = "https://raw.githubusercontent.com/MengNianxiaoyao/gkd-subscription/main/dist/gkd.json5",
                mirrorUrls = listOf(
                    "https://registry.npmmirror.com/gkd-subscription/latest/files/dist/gkd.json5",
                ),
                expectedId = 1L,
                expectedVersion = 79,
                cacheFile = "gkd_aux_seed-1.json5",
                license = "MIT",
                attribution = "MengNianxiaoyao",
                builtin = true,
                enabled = true,
            ),
            AuxSourceState(),
        ),
        AuxSource(
            AuxSourceConfig(
                key = "seed-233",
                name = "甘霖",
                primaryUrl = "https://raw.githubusercontent.com/ganlinte/GKD-subscription/main/dist/ganlin_gkd.json5",
                mirrorUrls = listOf(
                    "https://cdn.jsdelivr.net/gh/ganlinte/GKD-subscription@main/dist/ganlin_gkd.json5",
                ),
                expectedId = 233L,
                expectedVersion = 72,
                cacheFile = "gkd_aux_seed-233.json5",
                license = "MIT",
                attribution = "ganlinte",
                builtin = true,
                enabled = true,
            ),
            AuxSourceState(),
        ),
        AuxSource(
            AuxSourceConfig(
                key = "seed-825",
                name = "Adpro",
                primaryUrl = "https://raw.githubusercontent.com/Adpro-Team/GKD_subscription/main/dist/Adpro_gkd.json5",
                mirrorUrls = listOf(
                    "https://cdn.jsdelivr.net/gh/Adpro-Team/GKD_subscription@main/dist/Adpro_gkd.json5",
                ),
                expectedId = 825L,
                expectedVersion = 90,
                cacheFile = "gkd_aux_seed-825.json5",
                license = "SATA-2.0",
                attribution = "Adpro-Team",
                builtin = true,
                enabled = true,
            ),
            AuxSourceState(),
        ),
        AuxSource(
            AuxSourceConfig(
                key = "seed-666",
                name = "AIsouler",
                primaryUrl = "https://raw.githubusercontent.com/AIsouler/GKD_subscription/main/dist/AIsouler_gkd.json5",
                mirrorUrls = listOf(
                    "https://cdn.jsdelivr.net/gh/AIsouler/GKD_subscription/main/dist/AIsouler_gkd.json5",
                ),
                expectedId = 666L,
                expectedVersion = 406,
                cacheFile = "gkd_aux_seed-666.json5",
                license = "",
                attribution = "AIsouler",
                builtin = true,
                enabled = true,
            ),
            AuxSourceState(),
        ),
    )
}
