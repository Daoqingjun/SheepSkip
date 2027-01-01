package com.sheepskip.app.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.zip.ZipFile
import li.gkd.app.matching.MatchCoordinator
import li.gkd.app.matching.diagnostics.MatchDiagnosticCapture
import li.gkd.app.matching.diagnostics.prepareDiagnosticArchive
import li.gkd.app.util.JsonUtils

@Serializable
internal data class LogArchive(
    val id: String,
    val kind: String,
    val startedAt: Long,
    val endedAt: Long,
    val apps: List<String> = emptyList(),
    val bytes: Long = 0,
    val extraApps: List<String>? = null, // null denotes a legacy archive without an event index
) {
    fun displayName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(Date(endedAt))
        return "羊跳跳_${if (kind == "run") "运行日志" else "诊断日志"}_$stamp.zip"
    }
}

internal class ArchiveAppIndex(private val meta: LogArchive) {
    private val packageId = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)*")
    private fun valid(pkg: String) = pkg.length in 1..255 && packageId.matches(pkg)
    private val primary = meta.apps.filter(::valid).toMutableSet()
    private val extra = meta.extraApps.orEmpty().filter(::valid).toMutableSet()

    fun add(time: Long, pkg: String) {
        if (!valid(pkg)) return
        if (meta.kind == "run" || time in meta.startedAt..meta.endedAt) primary.add(pkg)
        else extra.add(pkg)
    }

    fun record(line: String) {
        if (line.isBlank()) return
        val row = runCatching { JsonUtils.default.parseToJsonElement(line) }.getOrNull() as? JsonObject ?: return
        val time = (row["timeMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return
        val fields = row["fields"] as? JsonObject ?: row
        for (key in listOf("pkg", "packageName", "foregroundPkg")) {
            (fields[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.let { add(time, it) }
        }
    }

    fun restore(zip: ZipFile): LogArchive {
        if (meta.extraApps == null) {
            for (name in listOf("关键事件.jsonl", "匹配诊断.jsonl", "节点与操作.jsonl")) {
                val entry = zip.getEntry(name) ?: continue
                if (entry.size !in 1L..16_777_216L) continue
                try {
                    zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { rows -> rows.forEach(::record) }
                } catch (_: java.io.IOException) { /* Other entries can still identify apps. */ }
            }
        }
        return build()
    }

    fun build() = meta.copy(apps = primary.toList(), extraApps = (extra - primary).toList())
}

internal data class LogCaptureStatus(
    val active: Boolean = false,
    val busy: Boolean = false,
    val startedAt: Long = 0,
    val message: String = "尚未开始诊断",
)

/** Saves outlive the Activity. No timer or routine node/disk work is started here. */
internal object LogArchives {
    val status = MutableStateFlow(LogCaptureStatus())
    val revision = MutableStateFlow(0L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val io = Mutex()
    private val lock = Any()
    private var owner: MatchCoordinator? = null
    @Volatile private var sessionOwner: MatchCoordinator? = null
    // The callback can arrive before the engine is ready. Never construct a host to trace it.
    internal val callbackDiagnostics get() = sessionOwner?.diagnostics?.takeIf { it.enabled && status.value.active }
    private var session: String? = null
    private var retrySave: (suspend () -> Unit)? = null
    private var busy = false
    private var pendingCount = 0
    // GKD may append late operation completion to an already stopped session.
    private val frozenSessions = LinkedHashMap<String, RunLog.ExportSnapshot>()
    private val captureVersions = LinkedHashMap<String, Long>()
    private val deleted = HashSet<String>()

    fun attach(coordinator: MatchCoordinator) = synchronized(lock) { owner = coordinator }
    fun detach(coordinator: MatchCoordinator) = synchronized(lock) {
        if (owner === coordinator) owner = null
    }

    fun start(colors: com.sheepskip.app.ui.theme.LsColors, context: Context, requestPermission: Boolean = true) {
        val app = context.applicationContext
        val target = synchronized(lock) {
            if (busy || pendingCount > 0 || status.value.active || retrySave != null) return
            val value = owner ?: run {
                status.value = status.value.copy(message = "执行引擎未就绪，请先开启服务"); return
            }
            if (requestPermission && android.os.Build.VERSION.SDK_INT >= 26 &&
                com.sheepskip.app.SkipService.instance == null && com.sheepskip.app.PureCompanionController.overlayService == null &&
                !com.sheepskip.app.ManualOverlay.allowed(app)) {
                com.sheepskip.app.ManualOverlay.request(app, com.sheepskip.app.ManualOverlay.Action.DIAGNOSTICS)
                return
            }
            busy = true
            status.value = LogCaptureStatus(busy = true, message = "正在开始诊断")
            value
        }
        scope.launch {
            try {
                val value = target.startDiagnostics(true, null, recordQueries = true, recordSystem = true)
                synchronized(lock) {
                    session = value.id; sessionOwner = target
                    status.value = LogCaptureStatus(true, busy = true, startedAt = value.startedAt,
                        message = "正在显示诊断悬浮窗")
                    RunLog.setDiagnosticEnabled(true)
                }
                val overlayError = withContext(Dispatchers.Main.immediate) {
                    val current = synchronized(lock) {
                        if (session != value.id || !status.value.active) false
                        else {
                            busy = false
                            status.value = status.value.copy(busy = false,
                                message = "正在采集诊断日志，点击悬浮窗停止并保存")
                            true
                        }
                    }
                    if (current) LogControlOverlay.show(colors, app) else null
                }
                if (overlayError != null) {
                    // Never leave a recording running without its promised stop control.
                    target.stopDiagnostics(value.id)
                    error(overlayError)
                }
            } catch (error: Exception) {
                synchronized(lock) {
                    session = null; sessionOwner = null
                    status.value = status.value.copy(active = false)
                    RunLog.setDiagnosticEnabled(false)
                }
                com.sheepskip.app.SkipService.instance?.refreshLearningDelivery()
                com.sheepskip.app.priv.AutomationRuntime.refreshManualDelivery()
                fail(error)
                if (requestPermission && error.message == com.sheepskip.app.ManualOverlay.REQUIRED) {
                    withContext(Dispatchers.Main.immediate) {
                        com.sheepskip.app.ManualOverlay.request(app, com.sheepskip.app.ManualOverlay.Action.DIAGNOSTICS)
                    }
                }
            }
        }
    }

    fun stop() {
        val pair = synchronized(lock) {
            if (busy || !status.value.active) return
            val id = session ?: return
            val target = sessionOwner ?: return
            busy = true
            status.value = status.value.copy(busy = true, message = "正在结束并保存")
            target to id
        }
        scope.launch {
            try { pair.first.stopDiagnostics(pair.second) }
            catch (error: Exception) { fail(error) }
        }
    }

    private fun LogArchive.indexed(snapshot: RunLog.ExportSnapshot): LogArchive {
        val index = ArchiveAppIndex(this)
        snapshot.structured.events.records.forEach(index::record)
        snapshot.structured.diagnostics.records.forEach(index::record)
        snapshot.evidence.entries.forEach { index.add(it.timeMs, it.pkg) }
        return index.build()
    }

    fun captured(context: Context, value: MatchDiagnosticCapture) {
        val id = value.session.id
        val data = synchronized(lock) {
            if (id in deleted) return
            val frozen = frozenSessions.getOrPut(id) { RunLog.freeze() }
            while (frozenSessions.size > 2) frozenSessions.remove(frozenSessions.keys.first())
            val version = (captureVersions[id] ?: 0) + 1
            captureVersions[id] = version
            while (captureVersions.size > 16) captureVersions.remove(captureVersions.keys.first())
            pendingCount++
            if (session == id) {
                status.value = status.value.copy(active = false, busy = true, message = "正在保存诊断日志")
                RunLog.setDiagnosticEnabled(false)
            }
            frozen to version
        }
        com.sheepskip.app.SkipService.instance?.refreshLearningDelivery()
        com.sheepskip.app.priv.AutomationRuntime.refreshManualDelivery()
        val app = context.applicationContext
        scope.launch {
            val save: suspend () -> Unit = {
                io.withLock {
                    if (synchronized(lock) { id !in deleted && captureVersions[id] == data.second }) {
                        val state = value.session
                        val meta = LogArchive(id, "diagnostic", state.startedAt,
                            state.stoppedAt ?: data.first.capturedAt, state.appIds.toList()).indexed(data.first)
                        persist(app, meta) { output ->
                            output.putNextEntry(ZipEntry("gkd/diagnostic.json"))
                            val writer = output.writer(Charsets.UTF_8)
                            prepareDiagnosticArchive(value).writeJson(writer)
                            writer.flush(); output.closeEntry()
                            RunLog.writeEntries(app, data.first, output)
                        }
                    }
                }
            }
            try {
                save()
                synchronized(lock) {
                    if (session == id && captureVersions[id] == data.second) {
                        session = null; sessionOwner = null; busy = false
                        status.value = LogCaptureStatus(message = "诊断日志已保存到本地")
                    }
                }
            } catch (error: Exception) {
                synchronized(lock) { retrySave = save }
                fail(error)
            } finally { synchronized(lock) { pendingCount-- } }
        }
    }

    data class RunSave(val busy: Boolean = false, val retry: Boolean = false,
        val message: String = "将刚才的运行记录独立保存到本机。")
    val runSave = MutableStateFlow(RunSave())
    private var failedRun: (suspend () -> Unit)? = null

    fun saveRun(context: Context) {
        val save = synchronized(lock) {
            if (runSave.value.busy) return
            runSave.value = RunSave(busy = true, message = "正在保存运行日志")
            failedRun ?: prepareRun(context.applicationContext, RunLog.freeze())
        }
        scope.launch {
            try {
                save()
                synchronized(lock) {
                    failedRun = null
                    runSave.value = RunSave(message = "运行日志已保存到本地")
                }
            } catch (error: Exception) {
                synchronized(lock) {
                    failedRun = save
                    runSave.value = RunSave(retry = true, message = "保存失败：${error.message.orEmpty().take(120)}")
                }
            }
        }
    }

    private fun prepareRun(app: Context, snapshot: RunLog.ExportSnapshot): suspend () -> Unit {
        val meta = LogArchive(UUID.randomUUID().toString(), "run", snapshot.startedAt, snapshot.capturedAt)
        return {
            io.withLock {
                persist(app, meta.indexed(snapshot)) { RunLog.writeEntries(app, snapshot, it) }
            }
        }
    }

    fun retry() {
        val save = synchronized(lock) {
            if (busy || pendingCount > 0) return
            val value = retrySave ?: return
            busy = true; status.value = status.value.copy(busy = true)
            value
        }
        scope.launch {
            try {
                save()
                synchronized(lock) {
                    retrySave = null; busy = false
                    if (!status.value.active) { session = null; sessionOwner = null }
                    status.value = status.value.copy(busy = false, message = "日志已重新保存到本地")
                }
            } catch (error: Exception) { fail(error) }
        }
    }

    fun hasRetry() = synchronized(lock) { retrySave != null }
    private fun fail(error: Throwable) = synchronized(lock) {
        busy = false
        status.value = status.value.copy(busy = false, message = "操作失败：${error.message?.take(120) ?: error.javaClass.simpleName}")
    }

    private fun directory(context: Context) = File(context.filesDir, "log-archives").apply {
        check(isDirectory || mkdirs()) { "无法创建本地日志目录" }
    }

    private fun persist(context: Context, meta: LogArchive, write: (ZipOutputStream) -> Unit) {
        val dir = directory(context)
        LogArchiveFiles.write(dir, meta.id, publish = { temp, target ->
            android.system.Os.rename(temp.absolutePath, target.absolutePath)
        }) { output ->
            output.putNextEntry(ZipEntry("archive.json"))
            output.write(JsonUtils.default.encodeToString(LogArchive.serializer(), meta).toByteArray(Charsets.UTF_8))
            output.closeEntry()
            write(output)
        }
        revision.value++
    }

    suspend fun list(context: Context): List<LogArchive> = io.withLock {
        directory(context).listFiles().orEmpty().filter { it.extension == "zip" }.mapNotNull { file ->
            runCatching { ZipFile(file).use { zip ->
                val raw = zip.getInputStream(zip.getEntry("archive.json")).bufferedReader().use { it.readText() }
                val meta = JsonUtils.default.decodeFromString(LogArchive.serializer(), raw)
                require(meta.id == file.nameWithoutExtension)
                ArchiveAppIndex(meta).restore(zip).copy(bytes = file.length())
            } }.getOrNull()
        }.sortedByDescending { it.endedAt }
    }

    suspend fun delete(context: Context, archive: LogArchive) = io.withLock {
        LogArchiveFiles.validateId(archive.id)
        check(File(directory(context), "${archive.id}.zip").delete()) { "未能删除日志" }
        synchronized(lock) { deleted.add(archive.id); frozenSessions.remove(archive.id) }
        revision.value++
    }

    suspend fun share(context: Context, archive: LogArchive) {
        LogArchiveFiles.validateId(archive.id)
        val file = withContext(Dispatchers.IO) {
            io.withLock {
                val source = File(directory(context), "${archive.id}.zip")
                LogArchiveFiles.exportFile(context.cacheDir, archive) { tmp ->
                    source.inputStream().use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
                }
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newRawUri("日志", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "分享${if (archive.kind == "run") "运行日志" else "诊断日志"}"))
    }
}
