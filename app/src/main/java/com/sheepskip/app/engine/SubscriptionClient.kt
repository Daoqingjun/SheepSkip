package com.sheepskip.app.engine

import android.content.Context
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import li.gkd.app.subscription.RawSubscription
import li.gkd.app.subscription.RawSubscriptionParser
import li.songe.json5.Json5
import org.json.JSONObject

/**
 * GKD 订阅客户端（2026-11-20，按 2.0 设计文档「联网仅用于订阅与 APK 更新」）。
 *
 * 设计文档里的口径（原文）：
 *   - 三源 = 基线 assets + 单订阅 files + 本机增量 files，统一 gkd.json5；
 *   - 订阅文件里的 `id` 是订阅身份，`version` 只是该订阅自己的构建序号：
 *     只有 **id 相同** 才比 version（GKD `SubscriptionRepository` 的判据）；
 *   - 订阅更新只替换订阅分区，绝不冲掉本机学的规则。
 *
 * 本类只负责「把远端 gkd.json5 拉下来、校验、落到本机订阅分区」这一件事；
 * 合并进运行期规则集由 [RuleRepository] 负责（资产基线及品牌 → 下载订阅 → 本机，品牌特调保留）。
 */
object SubscriptionClient {

    /** 订阅文件落在 files/sheepskip/ 下，与 gkd_local.json 同级。 */
    private const val SUB_FILE = "gkd_subscription.json5"

    data class Result(
        val ok: Boolean,
        /** 是否真的写入了新版本（false 表示已是最新或失败） */
        val updated: Boolean,
        val message: String,
        val id: Long = 0L,
        val version: Int = 0
    )

    internal data class Identity(val id: Long, val version: Int)
    internal data class VersionCheck(val id: Long, val version: Int, val hasUpdate: Boolean,
        val message: String, val source: String)

    internal fun bundledIdentity(context: Context): Identity? = runCatching {
        context.assets.open("rules_meta.json").bufferedReader().use {
            val meta = JSONObject(it.readText())
            Identity(meta.getLong("gkdId"), meta.getInt("gkdVersion"))
        }
    }.getOrNull()

    internal fun canOverrideBundled(download: Identity, bundled: Identity?): Boolean =
        bundled == null || download.id != bundled.id || download.version > bundled.version

    fun subFile(context: Context): File =
        File(File(context.filesDir, "sheepskip"), SUB_FILE)

    internal fun historyFile(active: File, id: Long) = File(active.parentFile, "gkd_subscription_$id.json5")

    /** 只认规范文件名。按时间升序枚举，仓库从最新存档开始取差集。 */
    internal fun historyFiles(active: File): List<Pair<Long, File>> =
        active.parentFile?.listFiles().orEmpty().mapNotNull { file ->
            val id = file.name.removePrefix("gkd_subscription_").removeSuffix(".json5").toLongOrNull()
                ?: return@mapNotNull null
            if (file == historyFile(active, id) && file.isFile) id to file else null
        }.sortedWith(compareBy({ it.second.lastModified() }, { it.first }))

    /**
     * 拉取并落盘。**必须在后台线程调用**（内部是阻塞 IO）。
     *
     * 不做「静默失败」：任何异常都折成一句人能看懂的话交给界面显示，
     * 否则用户只会看到「检查更新点了没反应」。
     */
    internal fun versionEndpoint(source: String, declared: String?): String? {
        if (declared.isNullOrBlank()) return null
        val resolved = runCatching { URL(URL(source), declared).toExternalForm() }.getOrNull() ?: return null
        return resolved.takeIf { (it.startsWith("https://") || it.startsWith("http://")) && it != source }
    }

    internal fun readVersionDocument(input: java.io.InputStream): String {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(2048)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= 16 * 1024) { "版本信息过大，未下载完整规则" }
            output.write(buffer, 0, count)
        }
        return output.toString("UTF-8")
    }

    internal fun versionCheck(text: String, current: Identity?, source: String): VersionCheck {
        val root = Json5.parseToJsonElement(text) as? JsonObject ?: error("版本信息格式错误")
        require(root["apps"] == null && root["globalGroups"] == null) { "该地址返回完整规则，已停止检查" }
        val id = (root["id"] as? JsonPrimitive)?.long ?: error("版本信息缺少 id")
        val version = (root["version"] as? JsonPrimitive)?.int ?: error("版本信息缺少 version")
        require(version > 0) { "版本信息无效" }
        val hasUpdate = current == null || current.id != id || version > current.version
        return VersionCheck(id, version, hasUpdate, when {
            current != null && current.id != id -> "订阅源身份不同，请确认后手动更新"
            hasUpdate -> "检测到订阅新版本 v$version，请手动更新订阅"
            else -> "订阅已是最新版本 v${current?.version}"
        }, source)
    }

    /** The endpoint comes from the source's declared checkUpdateUrl, never the rule download URL. */
    internal fun checkVersion(url: String, current: Identity?): VersionCheck {
        require(url.startsWith("https://") || url.startsWith("http://")) { "只支持 http(s) 链接" }
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 8_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SheepSkip/2.5 Android subscription version check")
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            if (connection.responseCode !in 200..299) error("版本检查 HTTP ${connection.responseCode}")
            val text = connection.inputStream.use(::readVersionDocument)
            versionCheck(text, current, url)
        } finally { connection?.disconnect() }
    }

    /**
     * 带备用源的刷新（2026-11-23 用户要求）。
     *
     * 先试主链接；主链接**失败**（网络异常 / HTTP 非 2xx / 不是合法订阅）才试备用链接。
     * 「已是最新」算成功，不会再去打备用源 —— 那属于正常结果，不是失败。
     * 两条都失败时把两边的错误都写出来，否则用户只看到一句「更新失败」无从判断。
     */
    fun refresh(context: Context, primary: String, backup: String = ""): Result {
        val p = primary.trim()
        val b = backup.trim()
        val r1 = refreshOne(context, p)
        if (r1.ok) return r1
        if (b.isEmpty() || b == p) return r1
        RunLog.i("SUB 主链接失败，改用备用源：${r1.message}")
        val r2 = refreshOne(context, b)
        return if (r2.ok) {
            r2.copy(message = r2.message + "\n（主链接不可用，已改用备用源）")
        } else {
            Result(false, false, "主链接失败：${r1.message}\n备用链接失败：${r2.message}")
        }
    }

    /** 只在手动更新时允许探测失败回退到该地址的完整订阅。 */
    private fun unchanged(endpoint: String?, current: Identity): Boolean {
        if (endpoint == null) return false
        return try { !checkVersion(endpoint, current).hasUpdate }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    /** 单源刷新。外部一般用带备用源的 [refresh]。 */
    @Synchronized
    fun refreshOne(context: Context, url: String): Result {
        val settings = Settings(context)
        val u = url.trim()
        if (u.isEmpty()) return Result(false, false, "订阅链接为空")
        if (!u.startsWith("https://") && !u.startsWith("http://")) {
            return Result(false, false, "只支持 http(s) 链接")
        }
        val current = ForegroundUpdateChecks.currentSubscription(context)
        if (current != null && unchanged(ForegroundUpdateChecks.declaredEndpoint(context, u), current)) {
            return Result(true, false, "主订阅已是最新版本 v${current.version}", current.id, current.version)
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SheepSkip/2.0 (Android)")
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result(false, false, "服务器返回 HTTP $code")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            if (text.length < 64) {
                return Result(false, false, "返回内容过短（${text.length} 字节），可能不是规则文件")
            }
            // 用同一套解析器校验：解析不出来就不是合法订阅，不落盘
            val loaded = try {
                GkdNativeLoader.load(text)
            } catch (e: Exception) {
                return Result(false, false, "不是合法的 GKD 订阅文件：${e.message ?: "解析失败"}")
            }
            if (loaded.ruleCount <= 0) {
                return Result(false, false, "订阅里没有任何规则，已放弃")
            }
            val result = commitMain(subFile(context), text, bundledIdentity(context), loaded)
            // 只在文件提交成功后发布实际启用的版本。备用地址不能改写用户的主地址。
            settings.subId = result.id
            settings.subVersion = result.version
            settings.subUpdatedAt = System.currentTimeMillis()
            ForegroundUpdateChecks.rememberEndpoint(context, u, loaded.subscription.checkUpdateUrl)
            RunLog.i("SUB id=${result.id} v${result.version} ${result.message}")
            result
        } catch (e: Exception) {
            RunLog.i("SUB 更新失败 ${e.javaClass.simpleName}: ${e.message}")
            Result(false, false, "更新失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 活动文件是提交点。先验证目标底稿，再保存切出的来源，最后原子替换活动文件。 */
    internal fun commitMain(file: File, text: String, bundled: Identity?,
                            loaded: GkdNativeLoader.Loaded = GkdNativeLoader.load(text)): Result {
        require(loaded.ruleCount > 0) { "主订阅没有规则" }
        val id = loaded.subscriptionId
        val version = loaded.version
        fun read(source: File, expected: Long? = null): AuxBase? {
            if (!source.exists()) return null
            val content = source.readText()
            val parsed = GkdNativeLoader.load(content)
            check(parsed.ruleCount > 0 && (expected == null || expected == parsed.subscriptionId)) {
                "订阅副本损坏或身份不符，已保留原文件"
            }
            if (!canOverrideBundled(Identity(parsed.subscriptionId, parsed.version), bundled)) return null
            return AuxBase(content, parsed.subscription)
        }
        val active = read(file)
        val same = active?.subscription?.id == id
        val target = if (same) active else read(historyFile(file, id), id)
        val previous = target?.subscription?.version
        if (same && previous != null && version <= previous) {
            return Result(true, false, "已有下载订阅 id=$id v$previous，无需更新", id, previous)
        }
        fun archive() {
            if (active != null && !same) {
                val old = active.subscription
                writeAtomically(historyFile(file, old.id), active.text, old.id, old.version)
            }
        }
        // 有更新的同 ID 历史副本时优先恢复它。否则无活动下载文件即表示使用内置库。
        if (target == null && bundled != null && !canOverrideBundled(Identity(id, version), bundled)) {
            archive()
            if (active != null) check(file.delete()) { "无法切回内置订阅" }
            return Result(true, active != null, "使用内置订阅 id=$id v${bundled.version}", id, bundled.version)
        }
        val restore = previous != null && version <= previous
        val merged = when {
            target == null -> Merged(text, 0, 0)
            restore -> Merged(target.text, 0, 0)
            else -> mergeSameSource(target.text, text, id)
        }
        val selected = if (restore) checkNotNull(previous) else version
        archive()
        val saved = writeAtomically(file, merged.text, id, selected)
        val message = when {
            restore -> "已切回已保存订阅 id=$id v$selected"
            target == null -> "已下载 v$selected（文件含 ${saved.logicalCount()} 条 · ${saved.appCount} 个应用）"
            else -> "已更新到 v$selected（文件含 ${saved.logicalCount()} 条 · ${saved.appCount} 个应用）\n" +
                "增量：新增或替换 ${merged.replaced} 组 · 保留 ${merged.kept} 组"
        }
        return Result(true, true, message, id, selected)
    }

    internal fun validateSubscriptionFile(file: File, expectedId: Long, expectedVersion: Int): GkdNativeLoader.Loaded {
        val actual = GkdNativeLoader.load(file.readText())
        check(actual.subscriptionId == expectedId && actual.version == expectedVersion && actual.ruleCount > 0) {
            "订阅文件身份或版本不符：期望 id=$expectedId v$expectedVersion，实际 id=${actual.subscriptionId} v${actual.version}"
        }
        return actual
    }

    /** gkd.json5 头部里的订阅 id（GKD 的 `id` 字段，缺省 0）。 */
    private fun readHeaderId(raw: String): Long = try {
        Json5Parser.parseObject(raw).optLong("id", 0L)
    } catch (_: Exception) {
        0L
    }

    /** 本机订阅副本的版本信息（用于界面显示，不联网）。 */
    data class LocalInfo(val exists: Boolean, val id: Long, val version: Int, val rules: Int, val apps: Int)

    fun localInfo(context: Context): LocalInfo {
        val f = subFile(context)
        if (!f.exists()) return LocalInfo(false, 0L, 0, 0, 0)
        return try {
            val raw = f.readText()
            val loaded = GkdNativeLoader.load(raw)
            LocalInfo(true, loaded.subscriptionId, loaded.version, loaded.logicalCount(), loaded.appCount)
        } catch (_: Exception) {
            LocalInfo(false, 0L, 0, 0, 0)
        }
    }

    /**
     * 订阅增量的组级合并（2026-11-20）。
     *
     * 输入两份 gkd.json5 原文，输出合并后的文本：
     *   - 以**新订阅**为骨架；
     *   - 每个 app 下按 `groups[].key` 对齐：新组内容与旧组不同 → 用新组（算"替换"）；
     *     相同 → 保留（算"保留"）；
     *   - 旧订阅里有、新订阅里没有的组 → **保留**（增量，不删本地已有的组）；
     *   - 全局组按 key 同样增量合并；其他顶层字段（id/name/version 等）用新订阅的。
     *
     * 为什么在**原文**层面合并而不是 Rule 对象：Rule 是运行期模型，没有反向序列化；
     * 而组是原子的（preKeys 链在组内），按 groupKey 整组搬移正好符合订阅语义。
     */
    internal fun mergeIncremental(oldFile: File, newText: String): Merged {
        if (!oldFile.exists()) return Merged(newText, 0, 0)
        return mergeSameSource(oldFile.readText(), newText, null)
    }

    internal data class Merged(val text: String, val replaced: Int, val kept: Int)

    // ---- 辅助订阅源（多 GKD 订阅源接入，2026-12-14）----
    // 每个来源独立缓存文件、独立状态。写入时与主订阅共用临时文件校验和原子替换。

    const val AUX_FILE_PREFIX = "gkd_aux_"

    fun auxFile(context: Context, sourceKey: String): File =
        File(File(context.filesDir, "sheepskip"), "$AUX_FILE_PREFIX$sourceKey.json5")

    data class AuxResult(
        val ok: Boolean,
        /** 是否真的写入了新版本 */
        val updated: Boolean,
        val status: String,
        val message: String,
        val id: Long = 0L,
        val version: Int = 0,
        val usedMirror: Boolean = false,
        val usedUrl: String = "",
        val checkEndpoint: String? = null,
    )

    /** 原文仅用于同源增量合并，运行时只保留过滤后的定义。 */
    internal class AuxBase(val text: String, val subscription: RawSubscription, val readComplete: Boolean = true)

    private fun RawSubscription.hasAuxRules() = version > 0 && apps.any { app ->
        app.id.isNotBlank() && app.groups.any { group ->
            group.rules.any { !it.matches.isNullOrEmpty() || !it.anyMatches.isNullOrEmpty() } && group.valid
        }
    }

    /** 仅为当前启用的内置配置查找随包原文。历史状态和用户保存的 expectedVersion 均不参与选版。 */
    internal fun selectAuxBase(
        config: AuxSourceConfig, file: File, readAsset: (String) -> String,
    ): AuxBase? {
        if (!config.enabled) return null
        val seed = AuxSourceModels.builtinConfig(config.key, config.expectedId, config.builtin)
        fun parse(text: String): AuxBase? = try {
            val raw = RawSubscriptionParser.parse(text, preservePositions = true)
            if ((config.expectedId == 0L || raw.id == config.expectedId) && raw.hasAuxRules())
                AuxBase(text, raw) else null
        } catch (_: Exception) { null }

        val bundled = seed?.let {
            try { parse(readAsset("auxiliary/${it.expectedId}.json5")) }
            catch (_: java.io.IOException) { null }
        }
        // 读失败的回退只供本轮使用，不能让临时错误固定成下一轮的命中结果。
        fun fallback() = bundled?.let { AuxBase(it.text, it.subscription, readComplete = false) }
        if (!file.isFile) return if (file.exists()) fallback() else bundled
        val text = try { file.readText() } catch (_: java.io.IOException) { return fallback() }
        // 旧版首次同步可能已留下与随包原文逐字相同的完整副本。
        if (text == bundled?.text) return bundled
        val cached = parse(text) ?: return fallback()
        if (seed != null && bundled == null) return AuxBase(text, cached.subscription, readComplete = false)
        return if (bundled == null || cached.subscription.version > bundled.subscription.version) cached else bundled
    }

    /** Backups restore subscription definitions through the same validated file transaction as updates. */
    internal fun restoreBackupSource(destination: File, text: String, id: Long, version: Int): Boolean {
        val current = if (destination.isFile) runCatching { GkdNativeLoader.load(destination.readText()) }.getOrNull() else null
        if (current != null) {
            require(current.subscriptionId == id) { "本机订阅身份与备份不同" }
            if (current.version > version) return false
            if (destination.readText() == text) return true
        }
        writeAtomically(destination, text, id, version)
        return true
    }

    /** 校验实际写出的临时文件，在同一目录原子替换，任何校验失败都保留旧副本。 */
    private fun writeAtomically(dst: File, text: String, expectedId: Long, expectedVersion: Int): GkdNativeLoader.Loaded {
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        try {
            tmp.writeText(text)
            val saved = validateSubscriptionFile(tmp, expectedId, expectedVersion)
            // Android 7 没有 java.nio.file，沿用系统的 POSIX 原子替换。桌面 JVM 的 SDK_INT 为 0。
            if (android.os.Build.VERSION.SDK_INT in 1..25) {
                android.system.Os.rename(tmp.absolutePath, dst.absolutePath)
            } else {
                java.nio.file.Files.move(tmp.toPath(), dst.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            return saved
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun downloadAux(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 12_000
            conn.readTimeout = 20_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "SheepSkip/2.5 (Android)")
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            val code = conn.responseCode
            check(code in 200..299) { "HTTP $code" }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    /**
     * 拉取单个辅助源：主链接 → 逐个镜像。必须在后台线程调用（阻塞 IO）。
     *
     * 三重校验缺一不可：GkdNativeLoader.load 解析成功 + ruleCount > 0 + id 与 expectedId 相符。
     * 截断文件即便 HTTP 200 且长度 > 64 也会在解析处抛异常，此时必须回退下一个镜像，
     * 绝不能落盘。自建源 expectedId == 0 时，首次成功下载或复用缓存后固定正数 id。
     * 失败保留该来源上一次有效缓存。
     */
    @Synchronized
    fun refreshAux(context: Context, config: AuxSourceConfig): AuxResult {
        val result = refreshAux(
            config, auxFile(context, config.key),
            readAsset = { path -> context.assets.open(path).bufferedReader().use { it.readText() } },
            probe = ::checkVersion, download = ::downloadAux,
        )
        if (result.ok && !config.builtin && config.expectedId == 0L && result.id > 0L) {
            Settings(context).pinAuxSourceId(config.key, result.id)
        }
        return result
    }

    internal fun refreshAux(
        config: AuxSourceConfig, file: File, readAsset: (String) -> String,
        probe: (String, Identity) -> VersionCheck, download: (String) -> String,
    ): AuxResult {
        if (config.detachedUrlHash.isNotEmpty()) return AuxResult(false, false, "failed", "该来源已移除")
        if (!config.enabled) return AuxResult(false, false, "failed", "来源未启用")
        val candidates = (listOf(config.primaryUrl) + config.mirrorUrls)
            .map { it.trim() }
            .filter { it.startsWith("https://") || it.startsWith("http://") }
            .distinct()
        if (candidates.isEmpty()) {
            return AuxResult(false, false, "failed", "辅助源链接为空或不是 http(s)")
        }
        val errors = ArrayList<String>()
        val base = selectAuxBase(config, file, readAsset)
        val old = base?.subscription
        val expected = config.expectedId.takeIf { it != 0L } ?: old?.id
        val endpoint = if (config.addressChanged) null else
            versionEndpoint(candidates.first(), config.migratedEndpoint ?: old?.checkUpdateUrl)
        if (old != null && endpoint != null && endpoint !in candidates) {
            val check = try { probe(endpoint, Identity(old.id, old.version)) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            if (check != null && check.id == old.id && check.version in 1..old.version) {
                return AuxResult(true, false, "up_to_date", "已是最新版本 v${old.version}", old.id, old.version)
            }
        }
        for ((index, url) in candidates.withIndex()) {
            try {
                val text = download(url)
                if (text.length < 64) {
                    errors += "$url → 内容过短（${text.length} 字节）"
                    continue
                }
                // 截断的 JSON5 在这里抛异常，按「解析失败回退镜像」处理，绝不落盘
                val loaded = try {
                    GkdNativeLoader.load(text)
                } catch (e: Exception) {
                    errors += "$url → 解析失败：${e.message ?: e.javaClass.simpleName}"
                    continue
                }
                if (loaded.ruleCount <= 0 || !loaded.subscription.hasAuxRules()) {
                    errors += "$url → 辅助订阅版本或应用规则无效"
                    continue
                }
                val newId = loaded.subscriptionId
                if (expected != null && newId != expected) {
                    return AuxResult(
                        false, false, "identity_mismatch",
                        "订阅 id=$newId 与期望 id=$expected 不符，未写盘", newId, loaded.version,
                        index > 0, url,
                    )
                }
                if (old != null && loaded.version <= old.version) {
                    return AuxResult(
                        true, false, "up_to_date",
                        "已有辅助订阅 id=$newId v${old.version}，无需更新", newId, old.version,
                        index > 0, url, versionEndpoint(url, loaded.subscription.checkUpdateUrl).orEmpty(),
                    )
                }
                val merged = if (base != null) mergeAuxIncremental(base.text, text, newId) else Merged(text, 0, 0)
                val saved = writeAtomically(file, merged.text, newId, loaded.version)
                val savedCount = saved.logicalCount()
                return AuxResult(
                    true, true, if (index > 0) "mirrored" else "updated",
                    "已下载辅助订阅 v${loaded.version}（文件含 $savedCount 条 · ${saved.appCount} 个应用）",
                    newId, loaded.version, index > 0, url,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += "$url → ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return AuxResult(false, false, "failed", errors.joinToString("\n"))
    }

    internal fun mergeAuxIncremental(oldText: String, newText: String, expectedId: Long): Merged =
        mergeSameSource(oldText, newText, expectedId)

    private fun mergeSameSource(oldText: String, newText: String, expectedId: Long?): Merged {
        val old = Json5.parseToJsonElement(oldText) as JsonObject
        val fresh = Json5.parseToJsonElement(newText) as JsonObject
        val id = (fresh.getValue("id") as JsonPrimitive).long
        if ((expectedId != null && id != expectedId) || (old.getValue("id") as JsonPrimitive).long != id)
            return Merged(newText, 0, 0)

        fun appId(app: JsonObject) = (app.getValue("id") as JsonPrimitive).content
        fun key(group: JsonObject) = (group.getValue("key") as JsonPrimitive).int
        fun groups(app: JsonObject, field: String = "groups") = when (val g = app[field]) {
            is JsonArray -> g.map { it as JsonObject }
            is JsonObject -> listOf(g)
            else -> emptyList()
        }.distinctBy(::key)
        // 原生解析器优先采用首个非空应用与首个同编号组，不能在增量时改成最后一个。
        fun apps(root: JsonObject): Map<String, JsonObject> {
            val entries = (root["apps"] as? JsonArray).orEmpty().map { it as JsonObject }
            return entries.filter { groups(it).isNotEmpty() }.ifEmpty { entries }
                .distinctBy(::appId).associateBy(::appId)
        }
        val previous = apps(old)
        val incoming = apps(fresh)
        var changed = 0
        var kept = 0
        fun mergeGroups(before: JsonObject?, after: JsonObject?, field: String): JsonArray {
            val remaining = before?.let { groups(it, field) }.orEmpty().associateBy(::key).toMutableMap()
            val next = after?.let { groups(it, field) }.orEmpty()
            for (group in next) {
                if (remaining.remove(key(group)) == group) kept++ else changed++
            }
            kept += remaining.size
            return JsonArray(next + remaining.values)
        }
        val merged = (incoming.keys + previous.keys).map { pkg ->
            val app = incoming[pkg] ?: previous.getValue(pkg)
            JsonObject(app + ("groups" to mergeGroups(previous[pkg], incoming[pkg], "groups")))
        }
        val result = fresh.toMutableMap()
        result["apps"] = JsonArray(merged)
        if ("globalGroups" in old || "globalGroups" in fresh) {
            result["globalGroups"] = mergeGroups(old, fresh, "globalGroups")
        }
        return Merged(JsonObject(result).toString(), changed, kept)
    }
}
