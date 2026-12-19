package com.sheepskip.app.engine

import android.content.Context
import android.content.SharedPreferences
import com.sheepskip.app.SkipApp
import com.sheepskip.app.data.AppState
import com.sheepskip.app.data.Settings
import com.sheepskip.app.priv.AutomationRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** UI resume or explicit clicks only. No worker, timer, alarm or download side effects. */
internal object ForegroundUpdateChecks {
    internal const val DAY_MS = 24 * 60 * 60 * 1000L
    internal const val RETRY_MS = 60 * 60 * 1000L
    private val appLock = Mutex()
    private val subLock = Mutex()

    fun editAuxAddress(settings: Settings, key: String, name: String, url: String): Boolean {
        if (!subLock.tryLock()) return false
        return try { settings.updateAuxSourceAddress(key, name, url) } finally { subLock.unlock() }
    }
    private val _updating = MutableStateFlow<String?>(null)
    val updating = _updating.asStateFlow()
    private val json = Json { ignoreUnknownKeys = true }
    private val _appResult = MutableStateFlow<UpdateChecker.Result?>(null)
    val appResult = _appResult.asStateFlow()
    private val _appChecking = MutableStateFlow(false)
    val appChecking = _appChecking.asStateFlow()
    private val _subscription = MutableStateFlow<SubscriptionNotice?>(null)
    val subscription = _subscription.asStateFlow()
    private val _subscriptionChecking = MutableStateFlow(false)
    val subscriptionChecking = _subscriptionChecking.asStateFlow()
    private var appGeneration = 0L

    @Serializable
    data class SubscriptionNotice(val source: String, val id: Long, val version: Int,
        val hasUpdate: Boolean, val message: String, val ok: Boolean = true)

    /** 每次只操作一个来源；key="main" 表示主订阅。 */
    data class SourceUpdateState(
        val key: String,
        val status: String,
        val message: String,
        val version: Int,
        val usedMirror: Boolean = false,
    )

    internal fun due(now: Long, success: Long, attempt: Long): Boolean {
        fun elapsed(since: Long, interval: Long) = since <= 0 || now < since || now - since >= interval
        return elapsed(success, DAY_MS) && elapsed(attempt, RETRY_MS)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("foreground_update_checks", Context.MODE_PRIVATE)
    private fun isDue(prefs: SharedPreferences, key: String, source: String): Boolean =
        prefs.getString("${key}_source", null) != source || due(System.currentTimeMillis(),
            prefs.getLong("${key}_success", 0), prefs.getLong("${key}_attempt", 0))

    suspend fun onForeground(context: Context) {
        AppState.rulesLoaded.first { it }
        currentCoroutineContext().ensureActive()
        checkApp(context, manual = false)
        currentCoroutineContext().ensureActive()
        checkSubscription(context)
    }

    suspend fun checkApp(context: Context, manual: Boolean): UpdateChecker.Result? {
        val observedGeneration = appGeneration
        return withContext(Dispatchers.IO) {
            appLock.withLock {
                currentCoroutineContext().ensureActive()
                val source = Settings(context).updateUrl.ifBlank { UpdateChecker.DEFAULT_UPDATE_URL }.trim()
                val prefs = prefs(context)
                if ((!manual && !isDue(prefs, "app", source)) ||
                    (manual && observedGeneration != appGeneration && prefs.getString("app_source", null) == source)) {
                    _appResult.value = prefs.getString("app_result", null)?.let {
                        runCatching { json.decodeFromString<UpdateChecker.Result>(it) }.getOrNull()
                    }?.let { it.copy(hasUpdate = it.ok && it.versionCode > UpdateChecker.localVersionCode(context)) }
                    return@withLock _appResult.value
                }
                _appChecking.value = true
                val changedSource = prefs.getString("app_source", null) != source
                prefs.edit().putString("app_source", source).putLong("app_attempt", System.currentTimeMillis())
                    .apply { if (changedSource) { remove("app_success"); remove("app_result") } }.commit()
                try {
                    // A check never changes the chosen rule source or downloads an APK.
                    val result = UpdateChecker.check(context, source, syncSubscriptionUrl = false)
                    prefs.edit().putString("app_result", json.encodeToString(result)).apply {
                        if (result.ok) putLong("app_success", System.currentTimeMillis())
                    }.commit()
                    appGeneration++
                    _appResult.value = result
                    result
                } finally { _appChecking.value = false }
            }
        }
    }

    suspend fun checkSubscription(context: Context, manual: Boolean = false): SubscriptionNotice? = withContext(Dispatchers.IO) {
        subLock.withLock {
            currentCoroutineContext().ensureActive()
            val settings = Settings(context)
            val source = settings.subUrl.trim()
            val backup = settings.subUrlBackup.trim()
            val cacheKey = "$source\n$backup"
            val prefs = prefs(context)
            val identity = currentSubscription(context)
            if (!manual && !isDue(prefs, "sub", cacheKey)) {
                val saved = prefs.getString("sub_result", null)?.let {
                    runCatching { json.decodeFromString<SubscriptionNotice>(it) }.getOrNull()
                }?.takeIf { it.source == source }
                _subscription.value = saved?.let { reconcile(it, identity) }
                return@withLock _subscription.value
            }
            _subscriptionChecking.value = true
            prefs.edit().putString("sub_source", cacheKey).putLong("sub_attempt", System.currentTimeMillis())
                .apply { if (prefs.getString("sub_source", null) != cacheKey) remove("sub_success") }.commit()
            try {
                // Never probe the full gkd.json5: use only an explicitly declared checkUpdateUrl.
                val urls = listOf(source, backup).filter { it.isNotBlank() }.distinct()
                    .mapNotNull { ruleUrl -> declaredEndpoint(context, ruleUrl) }.distinct()
                var notice: SubscriptionNotice? = null
                for (url in urls) {
                    currentCoroutineContext().ensureActive()
                    val probe = runCatching { SubscriptionClient.checkVersion(url, identity) }.getOrNull() ?: continue
                    notice = SubscriptionNotice(source, probe.id, probe.version, probe.hasUpdate, probe.message)
                    break
                }
                val result = notice ?: SubscriptionNotice(source, 0, 0, false,
                    "订阅版本检查暂不可用，可手动更新订阅", ok = false)
                _subscription.value = result
                prefs.edit().putString("sub_result", json.encodeToString(result)).apply {
                    if (result.ok) putLong("sub_success", System.currentTimeMillis())
                }.commit()
                result
            } finally { _subscriptionChecking.value = false }
        }
    }

    internal fun reconcile(notice: SubscriptionNotice, current: SubscriptionClient.Identity?): SubscriptionNotice {
        if (!notice.ok) return notice
        val result = SubscriptionClient.versionCheck("{id:${notice.id},version:${notice.version}}", current, notice.source)
        return notice.copy(hasUpdate = result.hasUpdate, message = result.message)
    }

    internal fun currentSubscription(context: Context): SubscriptionClient.Identity? =
        (context.applicationContext as? SkipApp)?.repo?.activeSubscription?.value ?: SubscriptionClient.bundledIdentity(context)

    internal fun declaredEndpoint(context: Context, source: String): String? {
        val declared = prefs(context).getString("endpoint:$source", null) ?: if (
            source in setOf(Settings.DEFAULT_SUB_URL, Settings.DEFAULT_SUB_URL_BACKUP)) {
            runCatching { context.assets.open("rules_meta.json").bufferedReader().use {
                org.json.JSONObject(it.readText()).optString("gkdCheckUpdateUrl")
            } }.getOrNull()
        } else null
        return SubscriptionClient.versionEndpoint(source, declared)
    }

    /** Source provenance comes only from the user's successfully downloaded, validated subscription. */
    fun rememberEndpoint(context: Context, source: String, declared: String?) {
        prefs(context).edit().apply {
            if (declared.isNullOrBlank()) remove("endpoint:$source") else putString("endpoint:$source", declared)
        }.commit()
    }

    private fun subscriptionUpdated(context: Context, settings: Settings, message: String) {
        val current = currentSubscription(context) ?: return
        val source = settings.subUrl.trim()
        val updated = SubscriptionNotice(source, current.id, current.version, false, message)
        _subscription.value = updated
        prefs(context).edit().putString("sub_source", "$source\n${settings.subUrlBackup.trim()}")
            .putLong("sub_success", System.currentTimeMillis()).putLong("sub_attempt", System.currentTimeMillis())
            .putString("sub_result", json.encodeToString(updated)).commit()
    }

    /** 手动请求不排队；与前台版本探测共用锁。删除也走同一路径，不能与写盘交错。 */
    suspend fun updateSource(context: Context, key: String, remove: Boolean = false): SourceUpdateState {
        if (!_updating.compareAndSet(null, key)) return SourceUpdateState(key, "busy", "正在更新其他来源", 0)
        return try {
            withContext(Dispatchers.IO) {
                AppState.rulesLoaded.first { it }
                subLock.withLock {
                    currentCoroutineContext().ensureActive()
                    val settings = Settings(context)
                    val repo = (context.applicationContext as SkipApp).repo
                    if (key == "main") {
                        require(!remove)
                        val result = SubscriptionClient.refresh(context, settings.subUrl, settings.subUrlBackup)
                        val message = if (result.updated) {
                            val summary = repo.reloadSubscriptionSummary()
                            AutomationRuntime.reloadCurrentRules()
                            summary
                        } else result.message
                        if (result.ok) subscriptionUpdated(context, settings, message)
                        return@withLock SourceUpdateState(key, if (!result.ok) "failed" else if (result.updated) "updated" else "up_to_date", message, result.version)
                    }
                    val source = settings.auxSource(key) ?: error("该来源已移除")
                    if (remove) {
                        check(settings.removeAuxSource(key)) { "移除失败" }
                        // 只移除同步入口，不重建规则或重置执行状态。
                        return@withLock SourceUpdateState(key, "removed", "已删除订阅源，保留已合并的规则", source.state.version)
                    }
                    check(AuxSourceModels.canSync(source.config)) { "该内置来源仅提供离线规则" }
                    check(source.config.enabled) { "来源未启用" }
                    val r = try { SubscriptionClient.refreshAux(context, source.config) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { SubscriptionClient.AuxResult(false, false, "failed", e.message ?: "同步失败") }
                    val now = System.currentTimeMillis()
                    settings.updateAuxSourceState(key, source.state.copy(
                        status = r.status, message = r.message, lastAttemptAt = now,
                        lastSuccessAt = if (r.ok) now else source.state.lastSuccessAt,
                        version = if (r.ok) r.version else source.state.version))
                    if (r.ok && (source.config.addressChanged || source.config.migratedEndpoint != null) && r.usedUrl.isNotEmpty()) {
                        settings.acknowledgeAuxAddress(key, r.usedUrl, r.checkEndpoint)
                    }
                    if (r.updated) {
                        repo.reloadAuxLayer()
                        AutomationRuntime.reloadCurrentRules()
                    }
                    SourceUpdateState(key, r.status, r.message, r.version, r.usedMirror)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { SourceUpdateState(key, "failed", e.message ?: "操作失败，请重试", 0) }
        finally { _updating.value = null }
    }
}
