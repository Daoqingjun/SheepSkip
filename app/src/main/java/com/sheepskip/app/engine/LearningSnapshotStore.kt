package com.sheepskip.app.engine

import com.sheepskip.app.SkipService
import com.sheepskip.app.ai.AiSnapshot
import com.sheepskip.app.data.LearnCandidate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.add
import java.io.File
import java.io.FileOutputStream

/** Each Android window owns its detached tree; missing trees remain visible in the inventory. */
@Serializable
internal data class SnapshotWindowLayer(val windowId: Int, val z: Int, val active: Boolean,
    val focused: Boolean, val tree: AiSnapshot? = null, val status: String = "captured",
    val bounds: List<Int> = emptyList(), val displayId: Int = 0)

/** Detached nodes and an optional, explicitly requested local PNG. No live service references. */
@Serializable
internal data class LearningSnapshot(val tree: AiSnapshot, val width: Int, val height: Int, val savedAt: Long,
    val screenshotPng: String? = null, val underlay: AiSnapshot? = null,
    val windows: List<SnapshotWindowLayer> = emptyList(), val selectedWindow: Int? = null,
    val windowRequiresAnchor: Boolean = false) {
    // Never replay a rule against a synthetic tree spanning Android windows.
    // windowRequiresAnchor is retained only for reading snapshots created by version 146.
    fun layer(background: Boolean) = if (!background) this else
        copy(tree = checkNotNull(underlay), screenshotPng = null, underlay = null, windows = emptyList(),
            selectedWindow = null, windowRequiresAnchor = true)

    fun windowLayer(index: Int): LearningSnapshot {
        if (index == 0) return this
        if (windows.isEmpty()) { require(index == 1); return layer(true) }
        val entry = windows.filter { it.windowId != selectedWindow }.getOrNull(index - 1)
            ?: error("窗口不存在")
        return copy(tree = checkNotNull(entry.tree) { "该窗口控件不可读取：${entry.status}" }, screenshotPng = null,
            underlay = null, windows = emptyList(), selectedWindow = entry.windowId,
            windowRequiresAnchor = true)
    }

    fun windowLabels(): List<String> = if (windows.isEmpty())
        listOf("前台窗口") + if (underlay != null) listOf("底页") else emptyList()
        else listOf("前台窗口") + windows.filter { it.windowId != selectedWindow }.map {
            "窗口 ${it.windowId} · 层级 ${it.z}" + if (it.tree == null) " · ${it.status}" else ""
        }

    fun screenshotBytes(): ByteArray? = screenshotPng?.let {
        kotlin.io.encoding.Base64.decode(it).also(::validateScreenshot)
    }

    private fun validateScreenshot(bytes: ByteArray) {
        require(bytes.size in 33..16 * 1024 * 1024 &&
            bytes.take(8) == listOf(137,80,78,71,13,10,26,10).map(Int::toByte) &&
            bytes.sliceArray(12..15).contentEquals(byteArrayOf(73,72,68,82))) { "快照图片格式或大小无效" }
        val header = java.nio.ByteBuffer.wrap(bytes,16,8)
        require(header.int == width && header.int == height && width.toLong() * height <= 12_000_000L) {
            "图片与节点尺寸不一致"
        }
    }
    fun validate() {
        tree.validate()
        require(width in 1..32768 && height in 1..32768 && savedAt > 0) { "快照尺寸或时间无效" }
        require(screenshotPng == null || tree.complete) { "节点不完整，不能保存图片" }
        screenshotBytes()
        val pkg = tree.appId
        require(windows.size <= 32 && windows.map { it.windowId }.distinct().size == windows.size) { "窗口数量或身份无效" }
        if (windows.isNotEmpty()) {
            val selected = windows.singleOrNull { it.windowId == selectedWindow }
            require(selected?.tree == tree) { "前台窗口与控件不一致" }
            for (entry in windows) {
                require(entry.windowId >= 0 && entry.status.length <= 64 && entry.displayId >= 0)
                require(entry.bounds.isEmpty() || entry.bounds.size == 4 &&
                    entry.bounds[2] >= entry.bounds[0] && entry.bounds[3] >= entry.bounds[1]) { "窗口区域无效" }
                if (entry.windowId == selectedWindow) continue // already checked against the primary tree
                entry.tree?.let { page ->
                    require(page.appId == pkg) { "不能混入其他应用窗口" }
                    copy(tree = page, screenshotPng = null, underlay = null, windows = emptyList(), selectedWindow = null)
                        .validate()
                }
            }
            require(windows.sumOf { it.tree?.nodes?.size ?: 0 } - tree.nodes.size <= com.sheepskip.app.ai.EXTRA_WINDOW_NODES) { "附加窗口节点超过上限" }
        }
        underlay?.let { page ->
            require(tree.activityId != null && page.appId == pkg &&
                page.activityId == tree.activityId) {
                "底页与前台窗口归属不一致"
            }
            require(page.complete) { "底页控件不完整" }
            layer(true).validate()
        }
        require(pkg != "com.sheepskip.app" && pkg != "com.android.systemui" &&
            (SkipService.learningPageAllowed(pkg, tree.activityId, "com.sheepskip.app") ||
                tree.activityId == null)) {
            "该页面不能用于快照学习"
        }
        for (node in tree.nodes) {
            val a = node.attr
            require(a["password"].toString() != "true" && (a["editable"].toString() != "true" ||
                (a["visibleToUser"].toString() == "false" && a["enabled"].toString() == "false" &&
                    a.keys.all { it in maskedKeys }))) { "包含敏感控件，无法保存" }
        }
    }

    fun sourcePoint(x: Float, y: Float, viewWidth: Int, viewHeight: Int): Pair<Int, Int> {
        require(x >= 0 && y >= 0 && x < viewWidth && y < viewHeight)
        return (x * width / viewWidth).toInt() to (y * height / viewHeight).toInt()
    }

    fun select(x: Int, y: Int, now: Long): Pair<Int, LearnCandidate> {
        val candidate = SnapshotLearning.draft(tree,x,y,width,height,false,now,controlsOnly = screenshotPng == null)
        val id = checkNotNull(SnapshotLearning.pick(tree,x,y,width,height,false)).id
        if (candidate.conditions.isNotEmpty() || !candidate.region?.evidence.isNullOrEmpty()) {
            SnapshotLearning.verify(tree,id,candidate)
        }
        return id to candidate
    }

    fun verify(targetId: Int, rule: Rule) {
        SnapshotLearning.verify(tree, targetId, rule)
    }

    fun verify(targetId: Int, candidate: LearnCandidate) = SnapshotLearning.verify(tree, targetId, candidate)

    fun withAnchor(targetId: Int, item: LearnCandidate, x: Int, y: Int): LearnCandidate {
        return applyAnchor(targetId,item,SnapshotLearning.anchor(tree,x,y,width,height,targetId))
    }

    fun withImageMarker(targetId: Int, item: LearnCandidate, markerId: Int): LearnCandidate {
        val marker = SnapshotLearning.imageMarkers(tree,targetId,width,height).single { it.nodeId == markerId }
        val guard = requireNotNull(marker.selector) { marker.issue.orEmpty() }
        val updated = if (marker.targetSelector != null) {
            require(item.actionKind in setOf(ActionKind.CLICK, ActionKind.CLICK_NODE,
                ActionKind.CLICK_CENTER, ActionKind.BACK)) { "图片弹窗请使用点击或返回" }
            require(item.actionKind !in setOf(ActionKind.CLICK, ActionKind.CLICK_NODE) ||
                tree.nodes.single { it.id == targetId }.attr["clickable"] == kotlinx.serialization.json.JsonPrimitive(true)) {
                "该关闭控件不可点击，请选择坐标点击或返回"
            }
            item.copy(strategy = LearnStrategy.STRUCTURE,
                region = MarkedRegion(marker.targetSelector,guard,item.activity),
                maximum = 1, targetQualifier = "", conditions = emptyList())
        } else if (item.region != null) item.copy(region = item.region.copy(evidence = guard))
            else item.copy(conditions = listOf(guard))
        val classified = if (updated.skipType == SkipType.OTHER.key) updated.copy(skipType = SkipType.FULL_AD.key) else updated
        SnapshotLearning.verify(tree,targetId,classified)
        return classified
    }

    internal fun applyAnchor(targetId: Int, item: LearnCandidate, guard: String): LearnCandidate {
        val updated = if (item.region != null) item.copy(region = item.region.copy(evidence = guard))
            else item.copy(conditions = listOf(guard))
        SnapshotLearning.verify(tree,targetId,updated)
        return updated
    }

    companion object {
        private val maskedKeys = setOf("left","top","right","bottom","width","height","editable","enabled","visibleToUser","childCount","index","depth")
    }
}

@Serializable
internal data class RecordingHistory(val savedAt: Long, val appId: String, val batch: Long, val step: Int,
    val document: kotlinx.serialization.json.JsonObject) {
    fun validate(): Rule {
        require(savedAt > 0 && batch > 0 && step > 0)
        val rule = GkdRuleDocument.load(document).models.single()
        require(rule.pkg == appId && rule.source == RuleSource.LEARNED &&
            SkipService.learningPageAllowed(appId, rule.activityIds?.singleOrNull(), "com.sheepskip.app"))
        return rule
    }
}

/** A post-click window copy, not a screenshot or proof of the pre-click page. */
@Serializable
internal data class RecordingNodeEvidence(val batch: Long, val step: Int, val savedAt: Long,
    val windowId: Int, val eventUptime: Long, val capturedAt: Long, val tree: AiSnapshot,
    val targetId: Int? = null) {
    fun validate() {
        require(batch > 0 && step in 1..30 && savedAt >= batch && windowId >= 0 &&
            eventUptime >= 0 && capturedAt >= savedAt)
        val width = tree.nodes.maxOfOrNull { it.attr["right"]?.toString()?.toIntOrNull() ?: 0 }?.coerceAtLeast(1) ?: 1
        val height = tree.nodes.maxOfOrNull { it.attr["bottom"]?.toString()?.toIntOrNull() ?: 0 }?.coerceAtLeast(1) ?: 1
        LearningSnapshot(tree, width, height, savedAt).validate()
        require(targetId == null || tree.nodes.any { it.id == targetId })
    }

    companion object {
        fun target(tree: AiSnapshot, candidate: LearnCandidate): Int? {
            if (tree.appId != candidate.pkg || (candidate.activity != null && tree.activityId != candidate.activity)) return null
            val matches = tree.nodes.filter { node ->
                fun value(key: String) = (node.attr[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.content
                val bounds = listOf("left", "top", "right", "bottom").map { value(it)?.toIntOrNull() }
                value("editable") != "true" && value("enabled") != "false" &&
                    value("name") == candidate.className && bounds == candidate.bounds.toList() &&
                    (!candidate.viewId.isNullOrBlank() && value("id") == candidate.viewId ||
                        candidate.viewId.isNullOrBlank() && (!candidate.text.isNullOrBlank() || !candidate.desc.isNullOrBlank()) &&
                        value("text").orEmpty() == candidate.text.orEmpty() && value("desc").orEmpty() == candidate.desc.orEmpty())
            }
            return matches.singleOrNull()?.id
        }
    }
}

/** Explicit user export only. Saved node strings and any included picture are unchanged. */
internal object SnapshotShareFiles {
    internal fun displayName(snapshot: LearningSnapshot, appName: String): String {
        val name = appName.trim().map { ch ->
            if (ch.isISOControl() || ch.code in setOf(34,42,47,58,60,62,63,92,124)) '_' else ch
        }.joinToString("").take(48).trim(' ', '.').ifBlank { snapshot.tree.appId.take(48) }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.CHINA)
            .format(java.util.Date(snapshot.savedAt))
        return "羊跳跳_快照_${name}_$stamp.zip"
    }

    @Synchronized
    fun write(cache: File, snapshot: LearningSnapshot, windowIndex: Int = 0, targetId: Int? = null,
        markerId: Int? = null, includeScreenshot: Boolean = false, message: String = "",
        versionName: String, versionCode: Long, appName: String = snapshot.tree.appId): File {
        snapshot.validate()
        val viewed = snapshot.windowLayer(windowIndex)
        require(targetId == null || viewed.tree.nodes.any { it.id == targetId }) { "选定目标已失效" }
        require(markerId == null || viewed.tree.nodes.any { it.id == markerId }) { "选定标识已失效" }
        val picture = if (includeScreenshot) snapshot.screenshotBytes() else null
        require(!includeScreenshot || picture != null) { "这份快照没有已保存画面" }
        val diagnostics = buildJsonObject {
            put("schemaVersion", 1)
            put("versionName", versionName)
            put("versionCode", versionCode)
            put("savedAt", snapshot.savedAt)
            put("appId", viewed.tree.appId)
            put("activityKnown", viewed.tree.activityId != null)
            viewed.tree.activityId?.let { put("activityId", it) }
            put("windowIndex", windowIndex)
            viewed.selectedWindow?.let { put("windowId", it) }
            targetId?.let { put("targetId", it) }
            markerId?.let { put("markerId", it) }
            put("screenshotIncluded", picture != null)
            put("message", message.take(512))
            runCatching { SnapshotLearning.imageStructureDiagnostics(viewed.tree,viewed.width,viewed.height) }
                .onSuccess { put("imageStructures", it) }
                .onFailure { put("imageStructureError", it.message?.take(256) ?: it.javaClass.simpleName) }
            if (targetId != null) {
                val candidates = runCatching { SnapshotLearning.imageMarkers(viewed.tree,targetId,viewed.width,viewed.height) }
                candidates.exceptionOrNull()?.let { put("imageMarkerError", it.message?.take(256) ?: it.javaClass.simpleName) }
                put("imageMarkers", buildJsonArray {
                    candidates.getOrNull().orEmpty().forEach { candidate -> add(buildJsonObject {
                        put("nodeId", candidate.nodeId)
                        put("label", candidate.label)
                        candidate.selector?.let { put("selector", it) }
                        candidate.targetSelector?.let { put("targetSelector", it) }
                        candidate.pattern?.let { put("pattern", it) }
                        candidate.panelId?.let { put("panelId", it) }
                        candidate.issue?.let { put("issue", it) }
                    }) }
                })
            }
        }
        val root = File(cache, "snapshot-shares")
        check(root.isDirectory || root.mkdirs()) { "无法创建快照分享目录" }
        val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        root.listFiles().orEmpty().filter { it.isFile && (it.name.startsWith("snapshot-") ||
            it.name.startsWith("羊跳跳_快照_")) && it.extension == "zip" && it.lastModified() < cutoff }.forEach { it.delete() }
        val baseName = displayName(snapshot, appName).removeSuffix(".zip")
        var target = File(root, "$baseName.zip")
        var sequence = 2
        while (target.exists()) target = File(root, "${baseName}_${sequence++}.zip")
        val pending = File.createTempFile("snapshot-", ".pending", root)
        try {
            FileOutputStream(pending).use { file ->
                java.util.zip.ZipOutputStream(file.buffered()).use { zip ->
                    fun entry(name: String, bytes: ByteArray) {
                        zip.putNextEntry(java.util.zip.ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                    }
                    // Preserve complete detached windows, not a stitched tree, and never embed base64 pixels.
                    entry("snapshot.json", Json.encodeToString(LearningSnapshot.serializer(),
                        snapshot.copy(screenshotPng = null)).encodeToByteArray())
                    entry("selection.json", diagnostics.toString().encodeToByteArray())
                    if (picture != null) entry("screenshot.png", picture)
                    zip.finish(); zip.flush(); file.fd.sync()
                }
            }
            check(root.listFiles().orEmpty().filter { it.isFile && it.extension == "zip" }
                .sumOf { it.length() } + pending.length() <= 200L * 1024 * 1024) { "快照分享缓存已满，请稍后重试" }
            check(pending.renameTo(target)) { "无法完成快照分享文件" }
            return target
        } finally { pending.delete() }
    }
}

/** Independent local snapshots. The legacy single-slot file remains readable. */
internal class LearningSnapshotStore(private val dir: File) {
    private val legacy = File(dir,"learning-controls.json")
    private val staging = File(dir,"learning-controls.new")
    data class Entry(val savedAt: Long, val appId: String, val nodeCount: Int, val complete: Boolean,
        val recording: Boolean = false, val step: Int = 0, val recordingRuleId: String? = null)
    private fun file(savedAt: Long) = File(dir,"learning-controls-$savedAt.json")
    private fun files() = dir.listFiles().orEmpty().filter {
        it.isFile && (it == legacy || it.name.matches(Regex("learning-controls-[0-9]+\\.json")))
    }
    private fun read(file: File): LearningSnapshot {
        require(file.length() in 1L..MAX_BYTES.toLong()) { "快照大小异常" }
        return Json.decodeFromString(LearningSnapshot.serializer(),file.readText()).also { it.validate() }
    }
    fun list(): List<Entry> = synchronized(lock) {
        (files().map { read(it).let { frame -> Entry(frame.savedAt, frame.tree.appId,
                if (frame.windows.isEmpty()) frame.tree.nodes.size + (frame.underlay?.nodes?.size ?: 0)
                else frame.windows.sumOf { it.tree?.nodes?.size ?: 0 },
                frame.tree.complete && frame.windows.all { it.tree?.complete == true }) } } +
            dir.listFiles().orEmpty().filter { it.name.matches(Regex("recording-history-[0-9]+\\.json")) }
                .map { file ->
                    val (history, ruleId) = readRecording(file)
                    Entry(history.savedAt, history.appId, 0, true, recording = true,
                        step = history.step, recordingRuleId = ruleId)
                })
            .distinctBy { it.savedAt }.sortedByDescending { it.savedAt }
    }

    private fun recordingFile(at: Long) = File(dir,"recording-history-$at.json")
    private fun evidenceFile(at: Long) = File(dir,"recording-nodes-$at.json")
    // Shared retention budget for all recording copies, including their metadata.
    private val recordingBudget = 25L * 1024 * 1024
    private val evidenceStaging get() = File(dir,"recording-nodes.new")

    @androidx.annotation.RequiresApi(26)
    fun saveRecordingNodes(entry: RecordingNodeEvidence) = synchronized(lock) {
        entry.validate()
        val bytes = Json.encodeToString(RecordingNodeEvidence.serializer(), entry).encodeToByteArray()
        val evidence = dir.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("recording-nodes-[0-9]+\\.json")) }
        val destination = evidenceFile(entry.savedAt)
        // Bound local node retention without deleting the user's previous captures.
        require(evidence.count { it != destination } < 50 &&
            evidence.filter { it != destination }.sumOf { it.length() } + bytes.size <= recordingBudget) {
            "录制节点副本已满；点击草稿仍保留"
        }
        try {
            FileOutputStream(evidenceStaging).use { it.write(bytes); it.fd.sync() }
            java.nio.file.Files.move(evidenceStaging.toPath(), destination.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { if (evidenceStaging.isFile) evidenceStaging.delete() }
        revision.value += 1
    }

    fun loadRecordingNodes(candidate: LearnCandidate): RecordingNodeEvidence? = synchronized(lock) {
        evidenceFile(candidate.time).takeIf { it.isFile }?.let { file ->
            require(file.length() in 1L..recordingBudget)
            Json.decodeFromString(RecordingNodeEvidence.serializer(), file.readText()).also { entry ->
                entry.validate()
                require(entry.batch == candidate.batch && entry.step == candidate.step &&
                    entry.savedAt == candidate.time && entry.tree.appId == candidate.pkg)
            }
        }
    }
    private fun readRecording(file: File): Pair<RecordingHistory, String> {
        require(file.length() in 1L..2 * 1024 * 1024)
        val history = Json.decodeFromString(RecordingHistory.serializer(), file.readText())
        return history to history.validate().id
    }
    fun loadRecording(at: Long): RecordingHistory? = synchronized(lock) {
        recordingFile(at).takeIf { it.isFile }?.let(::readRecording)?.first
    }
    @androidx.annotation.RequiresApi(26)
    fun saveRecording(candidate: LearnCandidate, rule: Rule) = synchronized(lock) {
        val entry = RecordingHistory(candidate.time,candidate.pkg,candidate.batch,candidate.step,
            GkdRuleDocument.fromModels(listOf(rule))).also { it.validate() }
        saveRecording(entry)
    }
    @androidx.annotation.RequiresApi(26)
    fun saveRecording(entry: RecordingHistory) = synchronized(lock) {
        entry.validate()
        val bytes = Json.encodeToString(RecordingHistory.serializer(),entry).encodeToByteArray()
        require(bytes.size <= 2 * 1024 * 1024)
        try {
            FileOutputStream(staging).use { it.write(bytes); it.fd.sync() }
            java.nio.file.Files.move(staging.toPath(),recordingFile(entry.savedAt).toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { if (staging.isFile) staging.delete() }
        revision.value += 1
    }

    companion object {
        private val lock = Any()
        val revision = MutableStateFlow(0L)
        val notice = MutableStateFlow("")
        val openSnapshot = MutableStateFlow<Long?>(null)
        private const val MAX_BYTES = 25 * 1024 * 1024
    }

    @androidx.annotation.RequiresApi(26)
    fun save(snapshot: LearningSnapshot) = synchronized(lock) {
        snapshot.validate()
        val bytes = Json.encodeToString(LearningSnapshot.serializer(),snapshot).encodeToByteArray()
        require(bytes.size <= MAX_BYTES) { "快照超过大小限制" }
        try {
            FileOutputStream(staging).use { it.write(bytes); it.fd.sync() }
            java.nio.file.Files.move(staging.toPath(),file(snapshot.savedAt).toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (staging.isFile) staging.delete()
        }
        notice.value = ""
        revision.value += 1
    }

    @androidx.annotation.RequiresApi(26)
    fun attachScreenshot(snapshot: LearningSnapshot, png: ByteArray) = synchronized(lock) {
        check(load(snapshot.savedAt) == snapshot) { "快照已替换或删除，不附加旧图片" }
        save(snapshot.copy(screenshotPng = kotlin.io.encoding.Base64.encode(png)))
    }

    fun load(savedAt: Long? = null): LearningSnapshot? = synchronized(lock) {
        if (staging.isFile) staging.delete()
        if (savedAt == null) return@synchronized list().firstOrNull { !it.recording }?.let { load(it.savedAt) }
        val current = file(savedAt)
        if (current.isFile) return@synchronized read(current)
        if (legacy.isFile) read(legacy).takeIf { it.savedAt == savedAt } else null
    }

    fun verifyCurrent(snapshot: LearningSnapshot, id: Int, candidate: LearnCandidate, background: Boolean = false,
        blocked: (String) -> Boolean) {
        check(load(snapshot.savedAt) == snapshot) { "快照已替换或删除，请重新打开" }
        require(!blocked(snapshot.tree.appId)) { "白名单应用不能学习" }
        snapshot.layer(background).verify(id,candidate)
    }

    fun verifyWindow(snapshot: LearningSnapshot, index: Int, id: Int, candidate: LearnCandidate,
        blocked: (String) -> Boolean) {
        check(load(snapshot.savedAt) == snapshot) { "快照已替换或删除，请重新打开" }
        require(!blocked(snapshot.tree.appId)) { "白名单应用不能学习" }
        snapshot.windowLayer(index).verify(id, candidate)
    }

    fun delete(savedAt: Long) = synchronized(lock) {
        val recording = recordingFile(savedAt)
        check(!recording.exists() || recording.delete()) { "未能删除录制历史" }
        val evidence = evidenceFile(savedAt)
        check(!evidence.exists() || evidence.delete()) { "未能删除录制节点副本" }
        val current = file(savedAt)
        check(!current.exists() || current.delete()) { "未能删除快照" }
        if (legacy.isFile && read(legacy).savedAt == savedAt) check(legacy.delete()) { "未能删除旧快照" }
        notice.value = ""
        revision.value += 1
    }
}
