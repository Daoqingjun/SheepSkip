package com.sheepskip.app.data

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 统一日志入口；内存按最近五分钟、容量与条数裁剪，无周期任务。
 * 用户保存时后台独立归档；分享仅授予所选文件的临时读取权。
 * 结构化摘要按字段白名单；已读节点另走有界 RunEvidence，旧文本仅局部脱敏。
 */
object RunLog {
    private const val MAX_LINES = 3000
    private const val MAX_CHARS = 900

    private val lock = Any()
    private val lines = RollingLogBuffer<String>(3_000, 2 * 1024 * 1024, ::logElapsedMs)
    private val structured = StructuredRunLog(monotonicMs = ::logElapsedMs)
    private var dropped = 0L
    // append始终在lock内；复用格式器，避免每条日志构造Locale/Calendar等对象。
    private val lineFormatter = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.CHINA)
    private val lineDate = Date()
    @Volatile private var enabled = true

    /**
     * 中间行前缀。命中这些前缀的行**只进内存缓冲，不写 logcat**。
     *
     * 中间行实测约 20 行/秒，每次写 logcat 都是一次跨进程 socket 写 + 系统日志服务
     * 处理，是持续开销；而它们的价值只在「导出运行日志」时才体现 —— 缓冲里照样全有。
     * 动作行（MATCH / INDEX-SKIP / SKIP / GESTURE / TOAST-CALL）照旧写 logcat，便于实时观察。
     * 需要全量 logcat 时 touch files/debug_log_full。
     */
    private val TRACE_PREFIXES = arrayOf(
        "CAND ", "WXDIAG ", "FB-CHECK ", "RULES ", "IDX ", "HOLD ", "NODE ",
        "WINS ", "ACT-RESET ", "EVTDIAG ", "EVENT ", "APPS ", "TYPES "
    )

    /** 全量模式：中间行也写 logcat（默认关）。 */
    @Volatile
    private var verbose = false

    private val matchFields = Regex("""\b(text|desc)=([^\s,]+)""")
    private val labelField = Regex("""label=.*?(?=\s@|$)""")

    private var requested = true
    private var diagnostic = false

    fun setEnabled(v: Boolean) = synchronized(lock) {
        requested = v
        applyEnabled()
    }

    internal fun setDiagnosticEnabled(v: Boolean) = synchronized(lock) {
        diagnostic = v
        applyEnabled()
    }

    private fun applyEnabled() {
        RunEvidence.useElapsedClock()
        val value = requested || diagnostic
        enabled = value
        structured.setEnabled(value)
        RunEvidence.setEnabled(value)
        if (!value) {
            lines.clear()
            dropped = 0
        }
    }

    fun isEnabled(): Boolean = enabled

    internal fun countWork(work: DiagnosticWork) {
        if (enabled) synchronized(lock) { structured.countWork(work) }
    }

    internal fun nativeCache(reason: NativeCacheReason, vararg fields: Pair<String, Any?>) {
        if (enabled) synchronized(lock) { structured.nativeCache(reason, fields) }
    }

    internal fun endRejectionSession() {
        if (enabled) synchronized(lock) { structured.endRejectionSession() }
    }

    internal fun ruleRejected(pkg: String, session: Long, ruleId: String, code: Int, reason: String,
        activity: String?, native: Boolean, count: Int, total: Int?, remainingMs: Long) {
        if (enabled) synchronized(lock) {
            structured.ruleRejected(pkg, session, ruleId, code, reason, activity, native, count, total, remainingMs)
        }
    }

    fun setVerbose(v: Boolean) {
        verbose = v
    }

    fun lineCount(): Int = synchronized(lock) { lines.values().size }

    /** 启动方把此 ID 传给其他进程，并在各进程首条结构化事件前调用 [bindRunId]。 */
    fun runId(): String = synchronized(lock) { structured.runId }

    /** 仅接受 1..64 位 ASCII 字母、数字、下划线、连字符；已有事件后拒绝换 ID。 */
    fun bindRunId(runId: String): Boolean = synchronized(lock) { structured.bindRunId(runId) }

    /** 关键动作进入独立的 1024 条缓冲。stage 和字符串字段必须是程序代码或标识符。 */
    fun event(stage: String, vararg fields: Pair<String, Any?>) {
        synchronized(lock) { structured.event(stage, fields) }
    }

    /**
     * 诊断进入独立的 2048 条缓冲，最多保留 256 个采样键。
     * 同键在 intervalMs 内抑制；需立即区分的 ruleId/reason 等变化应拼入 key，勿放界面内容。
     */
    fun sampleEvent(key: String, intervalMs: Long, stage: String, vararg fields: Pair<String, Any?>) {
        synchronized(lock) { structured.sampleEvent(key, intervalMs, stage, fields) }
    }

    fun i(msg: String) {
        /*
         * 发版总闸：SHIPPING=true 时一律不写 logcat，只进内存缓冲。
         *
         * 2026-11-17 教训：判断行（CAND / RULES / RUN / FQ …）在排查期约 20 行/秒，
         * 动作行平时少但有 incident 时会突然密集。写 logcat 是一次跨进程 socket 写 +
         * 系统日志服务处理，是实打实的持续开销；而它们进内存缓冲是纯本地数组操作。
         * 「导出运行日志」从缓冲取，所以发版后用户报问题照样能复盘 —— 只砍掉实时写
         * logcat 这一条路。开发时把 DebugGate.SHIPPING 改 false 即可恢复实时输出。
         */
        if (!DebugGate.allowed()) {
            append('I', msg)
            return
        }
        if (!verbose && isTrace(msg)) {
            append('I', msg)
            return
        }
        android.util.Log.i("SheepSkip", msg)
        append('I', msg)
    }

    /** 判断是不是「中间行」（只看行首标签，不全文匹配，避免误伤动作行内容）。 */
    private fun isTrace(msg: String): Boolean {
        for (p in TRACE_PREFIXES) if (msg.startsWith(p)) return true
        return false
    }

    fun w(msg: String) {
        if (DebugGate.allowed()) android.util.Log.w("SheepSkip", msg)
        append('W', msg)
    }

    fun w(msg: String, t: Throwable) {
        if (DebugGate.allowed()) android.util.Log.w("SheepSkip", msg, t)
        append('W', "$msg | ${t.javaClass.simpleName}")
    }

    fun e(msg: String) {
        if (DebugGate.allowed()) android.util.Log.e("SheepSkip", msg)
        append('E', msg)
    }

    fun e(msg: String, t: Throwable) {
        if (DebugGate.allowed()) android.util.Log.e("SheepSkip", msg, t)
        append('E', "$msg | ${t.javaClass.simpleName}")
    }

    private fun append(level: Char, raw: String) {
        synchronized(lock) {
            if (!enabled) return
            val clean = sanitize(raw)
            val one = if (clean.length > MAX_CHARS) clean.take(MAX_CHARS) + "…" else clean
            lineDate.time = System.currentTimeMillis()
            val stamp = lineFormatter.format(lineDate)
            val line = "$stamp $level $one"
            lines.add(line, line.length * 2 + 96)
            dropped = lines.dropped
        }
    }

    /** 旧文本格式的局部替换，不保证任意 msg 中的界面内容均已脱敏。 */
    private fun sanitize(raw: String): String {
        // 快筛：绝大多数行不含界面文字，别为它们白分配一遍
        if (raw.indexOf("text=") < 0 && raw.indexOf("desc=") < 0 &&
            raw.indexOf("label=") < 0
        ) return raw
        val s = raw.replace('\n', ' ')
        return when {
            // TOAST-CALL 里的 text= 是应用自己的提示语，不是界面文字；
            // 一并抹掉，免得导出文件里出现 text=中文 被误读成「保存了界面文字」。
            s.startsWith("MATCH ") || s.startsWith("TOAST-CALL ") ->
                matchFields.replace(s) { it.groupValues[1] + "=<略>" }
            s.startsWith("INDEX-SKIP ") -> labelField.replace(s, "label=<略>")
            else -> s
        }
    }

    internal data class ExportSnapshot(
        val lines: List<String>,
        val dropped: Long,
        val structured: StructuredRunLog.Snapshot,
        val evidence: RunEvidence.Snapshot,
        val capturedAt: Long,
        val startedAt: Long,
    )

    /** Freeze before launching an IO coroutine; subsequent records cannot change this selection. */
    internal fun freeze(): ExportSnapshot = synchronized(lock) {
        val text = lines.values()
        val streams = structured.snapshot()
        val evidence = RunEvidence.snapshot()
        val at = System.currentTimeMillis()
        ExportSnapshot(text, lines.dropped, streams, evidence, at,
            minOf(at - lines.ageMs(), at - streams.events.ageMs, at - streams.diagnostics.ageMs,
                at - evidence.ageMs))
    }

    fun export(context: Context): File {
        val snapshot = freeze()
        val meta = LogArchive(java.util.UUID.randomUUID().toString(), "run", snapshot.startedAt, snapshot.capturedAt)
        return LogArchiveFiles.exportFile(context.cacheDir, meta) { writeArchive(context, snapshot, it) }
    }

    internal fun writeArchive(context: Context, snapshot: ExportSnapshot, zip: File) {
        ZipOutputStream(zip.outputStream().buffered()).use { z -> writeEntries(context, snapshot, z) }
    }

    internal fun writeEntries(context: Context, snapshot: ExportSnapshot, z: ZipOutputStream) {
            z.writeText("运行日志.txt", buildString {
                append("羊跳跳 运行日志\n")
                append("实际起点: ${fmt(snapshot.startedAt)}\n")
                append("封存时间: ${fmt(snapshot.capturedAt)}\n")
                append("采集窗口: 最多 5 分钟；实际覆盖 ${(snapshot.capturedAt - snapshot.startedAt).coerceAtLeast(0) / 1000} 秒\n")
                append("条数上限: $MAX_LINES；容量上限: 2 MiB；因容量/条数丢弃 ${snapshot.dropped} 行\n")
                append("\n说明: 只保留已有事件、已有节点读取和用户操作目标元数据，不保存键盘输入、截图或整树。\n")
                append("旧文本格式仅按已知字段脱敏，报告分享前请自行检查。\n\n")
                snapshot.lines.forEach { append(it).append('\n') }
            })
            z.writeText("诊断信息.txt", diagnose(context))
            z.writeText("关键事件.jsonl", snapshot.structured.events.jsonl())
            z.writeText("匹配诊断.jsonl", snapshot.structured.diagnostics.jsonl())
            z.writeText("节点与操作.jsonl", snapshot.evidence.entries.joinToString("\n", postfix = "\n") {
                li.gkd.app.util.JsonUtils.default.encodeToString(RunEvidenceEntry.serializer(), it)
            })
            z.writeText("回溯边界.json", kotlinx.serialization.json.buildJsonObject {
                put("windowMs", kotlinx.serialization.json.JsonPrimitive(300_000))
                put("capturedAt", kotlinx.serialization.json.JsonPrimitive(snapshot.capturedAt))
                put("startedAt", kotlinx.serialization.json.JsonPrimitive(snapshot.startedAt))
                put("nodeDropped", kotlinx.serialization.json.JsonPrimitive(snapshot.evidence.dropped))
                put("nodeRepeated", kotlinx.serialization.json.JsonPrimitive(snapshot.evidence.suppressed))
                put("nodeValueTruncated", kotlinx.serialization.json.JsonPrimitive(snapshot.evidence.truncated))
                put("persistentRolling", kotlinx.serialization.json.JsonPrimitive(false))
            }.toString())
            z.writeText("无障碍状态.jsonl", com.sheepskip.app.A11yRestore.exportLedger(context))
            z.writeText("进程服务历史.jsonl", com.sheepskip.app.KeepAliveDiagnostics.export(context))
            z.writeText("进程退出原因.jsonl", com.sheepskip.app.KeepAliveDiagnostics.exits(context))
            LastCrash.read(context)?.let { z.writeText("最近一次未捕获异常.txt", it) }
            z.writeText("日志元数据.json", snapshot.structured.metadata(
                snapshot.lines.size, snapshot.dropped, MAX_LINES,
            ))
    }

    private fun ZipOutputStream.writeText(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun diagnose(context: Context): String {
        val ver = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: Exception) {
            null
        }
        val s = Settings(context)
        val activeSub = (context.applicationContext as? com.sheepskip.app.SkipApp)
            ?.repo?.activeSubscription?.value
        return buildString {
            append("状态读取时间: ${fmt(System.currentTimeMillis())}（后台归档时读取，不是故障瞬间的原子状态）\n")
            append("版本: ${ver?.versionName} (${ver?.versionCode})\n")
            append(
                "设备: ${Build.MANUFACTURER} ${Build.MODEL} / " +
                    "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n"
            )
            append("内置规则库: v${AppState.gkdVersion.value} · 规则总数 ${AppState.ruleInventory.value.total} 条\n")
            append("生效下载订阅: ${activeSub?.let { "id=${it.id} · v${it.version}" } ?: "无"}\n")
            append("工作模式: ${if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) "自动化" else "无障碍"}\n")
            append("自动化会话: ${com.sheepskip.app.priv.AutomationRuntime.status.value}\n")
            append("无障碍 enabled: ${secure(context, "accessibility_enabled")}\n")
            append("已启用服务: ${secure(context, "enabled_accessibility_services")}\n")
            append("静默模式: ${s.silentMode}\n")
            append("记录开关: ${s.recordEnabled}\n")
            append("文字兜底: ${s.fallbackEnabled}\n")
            append("运行日志: ${s.runLogEnabled}\n")
            append("节点上限: ${s.nodeLimit} · 扫描窗口: ${s.scanWindowSec}s\n")
            append(com.sheepskip.app.KeepAliveDiagnostics.snapshot(context))
        }
    }

    private fun secure(context: Context, key: String): String = try {
        android.provider.Settings.Secure.getString(context.contentResolver, key) ?: "(空)"
    } catch (_: Exception) {
        "(读取失败)"
    }

    private fun fmt(t: Long) =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(t))

    /** 唯一出口：系统分享控件。用户自己选发给谁，应用不碰网络。 */
    fun share(context: Context) {
        val zip = export(context)
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", zip
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享运行日志"))
    }
}
