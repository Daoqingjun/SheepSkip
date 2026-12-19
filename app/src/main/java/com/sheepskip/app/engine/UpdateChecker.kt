package com.sheepskip.app.engine

import android.content.Context
import android.content.pm.PackageManager
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用版本检查（2026-11-22，按 2.0 设计文档「联网仅用于订阅与 APK 更新」）。
 *
 * 为什么读 JSON 而不是解析网页：
 * 用户的下载页是 Halo 博客文章（`halo.daoqing.fun`），正文里只有一个附件链接，
 * 文件名里带着版本号（`羊跳跳1.5.261119v055.apk.zip`）。靠正则去解析文章 HTML
 * 有两个硬伤 —— Halo 的模板随时改、文章里的措辞随时改，任何一处变动都会让
 * 「检查更新」静默失效，而用户看不到原因。
 *
 * 所以约定一个**由站长维护的静态 JSON**（放在同一个站点上，比如
 * `/upload/sheepskip_update.json`）。它只有五个字段，站长每次发版改三行：
 *
 * ```json
 * {
 *   "versionCode": 2026112219,          // 必须与 build.gradle.kts 的 versionCode 同源
 *   "versionName": "2.0.261122.85",     // 只用于界面展示
 *   "url": "https://.../羊跳跳2.0.85.apk", // 直链，最好是纯 .apk（不要 zip）
 *   "size": 2662734,                     // 可选，字节；缺失就不显示大小
 *   "notes": "修了搜索框点击区、补了彩云天气开屏规则"   // 可选，弹窗里显示
 * }
 * ```
 *
 * 判据：远端 versionCode > 本机 versionCode 才算有新版（与 Android 自身的升级判据一致，
 * 不比较 versionName 字符串 —— "2.0.9" 与 "2.0.10" 字符串比大小会得到错误结果）。
 */
object UpdateChecker {

    /**
     * 更新信息源（2026-11-22 定板：Halo 附件目录的固定地址）。
     *
     * 站长在极空间 `/nvme12/my/data/Docker/Halo/halo2/attachments/upload/` 下放两个文件：
     *   - `sheepskip_update.json`（版本描述，本常量指向它）
     *   - `sheepskip-<versionName>.apk`（安装包，json 里的 url 指向它）
     * 前台地址 = https://www.daoqing.fun:2053/upload/<文件名>
     *
     * 换成别的地址时只改这一行；用户侧也可通过 [com.sheepskip.app.data.Settings.updateUrl] 覆盖。
     */
    const val DEFAULT_UPDATE_URL = "https://www.daoqing.fun:2053/upload/sheepskip_update.json"

    @kotlinx.serialization.Serializable
    data class Result(
        val ok: Boolean,
        val hasUpdate: Boolean,
        val message: String,
        val versionName: String = "",
        val versionCode: Long = 0L,
        /** 新版安装包直链；为空表示只有版本号、没有下载地址 */
        val url: String = "",
        val sizeBytes: Long = 0L,
        val notes: String = "",
        val githubUrl: String = "",
        val sha256: String = "",
    )

    data class DownloadProgress(val downloaded: Long, val total: Long, val source: String, val complete: Boolean = false) {
        val percent: Int? get() = if (complete) 100 else if (total > 0)
            (downloaded.toDouble() * 100 / total).toInt().coerceIn(0, 99) else null
        fun text(): String {
            fun mb(bytes: Long) = String.format(java.util.Locale.CHINA, "%.2f MB", bytes / 1_048_576.0)
            return "$source · ${percent?.let { "$it% · " }.orEmpty()}${mb(downloaded)}" +
                if (total > 0) " / ${mb(total)}" else "（总大小未知）"
        }
    }

    internal fun versionStatus(result: Result?): String = when {
        result == null -> "已是最新版本"
        !result.ok -> "检查失败"
        result.hasUpdate -> "检测到新版本"
        else -> "已是最新版本"
    }

    fun localVersionCode(context: Context): Long = try {
        val pm = context.packageManager
        val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: Exception) {
        0L
    }

    /**
     * 检查更新。**必须在后台线程调用**（阻塞 IO）。
     *
     * 失败一律折成一句人话 —— 用户点「检查更新」最怕「点了没反应」。
     */
    fun check(context: Context, urlOverride: String? = null, syncSubscriptionUrl: Boolean = true): Result {
        val settings = Settings(context)
        val u = (urlOverride ?: settings.updateUrl.ifEmpty { DEFAULT_UPDATE_URL }).trim()
        if (u.isEmpty()) {
            return Result(false, false, "未配置更新源")
        }
        if (!u.startsWith("https://") && !u.startsWith("http://")) {
            return Result(false, false, "更新源必须是 http(s) 链接")
        }
        val localCode = localVersionCode(context)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SheepSkip/2.0 (Android)")
                // 防止代理/网关缓存：每次都要拿到最新的版本号
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result(false, false, "服务器返回 HTTP $code")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            if (text.isBlank()) {
                return Result(false, false, "更新源返回为空")
            }
            val root = try {
                JSONObject(text)
            } catch (e: Exception) {
                // 同样不回显异常：解析错误里会带出原文片段
                return Result(false, false, "更新信息格式不正确")
            }
            val remoteCode = root.optLong("versionCode", 0L)
            if (remoteCode <= 0L) {
                return Result(false, false, "更新源缺少 versionCode")
            }
            val remoteName = root.optString("versionName", remoteCode.toString())
            /*
             * 订阅地址也由服务端下发（2026-11-22 用户要求）。
             *
             * 以后要换订阅源，只改 sheepskip_update.json 里的 `sub_url` 就行，
             * 不用重新发版；用户点一次「检查更新」就同步到本地（写进 Settings.subUrl）。
             * 只在下发值与本地不同时才写，避免每次都触发一次 SharedPreferences commit。
             */
            val remoteSubUrl = root.optString("sub_url", "")
            if (syncSubscriptionUrl && remoteSubUrl.isNotBlank() && remoteSubUrl != settings.subUrl) {
                settings.subUrl = remoteSubUrl
                RunLog.i("UPDATE 订阅地址已同步")
            }
            val dl = root.optString("url", "")
            val size = root.optLong("size", 0L)
            val notes = root.optString("notes", "")
            if (remoteCode > localCode) {
                RunLog.i("UPDATE 发现新版 $remoteName($remoteCode) > 本机 $localCode")
                Result(true, true, "检测到新版本", remoteName, remoteCode, dl, size, notes,
                    root.optString("github_url", ""), root.optString("sha256", ""))
            } else {
                settings.updateCheckedAt = System.currentTimeMillis()
                RunLog.i("UPDATE 已是最新 本机 $localCode 远端 $remoteCode")
                Result(true, false, "已是最新版本", remoteName, remoteCode)
            }
        } catch (e: Exception) {
            RunLog.i("UPDATE 检查失败 ${e.javaClass.simpleName}: ${e.message}")
            /*
             * 对外文案**不回显底层异常消息**（2026-11-22 用户反馈）。
             *
             * 系统异常的消息里常常带完整主机名 / IP / 端口，例如
             *   Failed to connect to update.example.com/203.0.113.1:2053
             * 截图发出去就等于把服务端地址公开了。这里按异常类型映射成
             * 「用户能做什么」的一句话；详细原因只留在内存日志（RunLog）。
             *
             * 注意顺序：ConnectException 是 SocketException 的子类，
             * 必须排在它前面，否则会被父类分支吃掉。
             */
            val friendly = when (e) {
                is java.net.UnknownHostException -> "远程地址解析失败"
                is java.net.SocketTimeoutException -> "远程连接超时"
                is java.net.ConnectException -> "远程连接失败"
                is java.net.SocketException -> "远程连接中断"
                is javax.net.ssl.SSLException -> "安全连接失败"
                is java.io.IOException -> "网络异常"
                else -> "检查失败"
            }
            Result(false, false, friendly)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * 把 APK 下载到私有目录，返回可交给系统安装器的 File。
     *
     * 为什么下载到 filesDir 而不是缓存目录：缓存可能被系统在安装前清掉；
     * FileProvider 也已按这个目录配置好了（见 AndroidManifest）。
     */
    internal data class DownloadSource(val label: String, val url: String)

    internal fun downloadSources(info: Result): List<DownloadSource> {
        val original = info.url.trim()
        val github = info.githubUrl.takeIf {
            it.startsWith("https://github.com/Daoqingjun/SheepSkip/releases/download/") && it.endsWith(".apk")
        } ?: original.takeIf {
            it.startsWith("https://github.com/Daoqingjun/SheepSkip/releases/download/") && it.endsWith(".apk")
        } ?: original.takeIf {
            // Only the official attachment naming contract is mapped; custom sources remain untouched.
            it == "https://www.daoqing.fun:2053/upload/sheepskip-${info.versionName}.apk" &&
                info.versionName.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]{6}\\.[0-9]+"))
        }?.let {
            "https://github.com/Daoqingjun/SheepSkip/releases/download/v${info.versionName}/SheepSkip-${info.versionName}.apk"
        }
        return buildList {
            if (github != null) {
                add(DownloadSource("GitHub 加速", "https://gh-proxy.com/$github"))
                add(DownloadSource("备用加速", "https://ghfast.top/$github"))
            }
            if (original.startsWith("https://") || original.startsWith("http://"))
                add(DownloadSource("原下载源", original))
            if (github != null) add(DownloadSource("GitHub 直连", github))
        }.distinctBy { it.url }
    }

    internal fun copyDownload(input: java.io.InputStream, output: java.io.OutputStream,
        total: Long, source: String, progress: (DownloadProgress) -> Unit): Long {
        val buffer = ByteArray(64 * 1024)
        var downloaded = 0L
        val startedAt = System.nanoTime()
        var reportedAt = startedAt
        progress(DownloadProgress(0, total, source))
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            downloaded += n
            if (total > 0 && downloaded > total) throw IOException("下载内容大小不符")
            val now = System.nanoTime()
            val seconds = (now - startedAt) / 1_000_000_000L
            if (seconds > 10 && downloaded / seconds < 16 * 1024L)
                throw IOException("当前线路过慢，切换下一线路")
            if (now - reportedAt >= 200_000_000L) {
                progress(DownloadProgress(downloaded, total, source)); reportedAt = now
            }
        }
        if (total > 0 && downloaded != total) throw IOException("下载中断，文件不完整")
        progress(DownloadProgress(downloaded, total, source))
        return downloaded
    }

    /** A complete, verified file alone gets the final .apk name. Failed mirrors cannot poison cache. */
    @Synchronized
    fun downloadApk(context: Context, info: Result, progress: (DownloadProgress) -> Unit = {}): File {
        val dir = File(context.filesDir, "update").apply { check(isDirectory || mkdirs()) }
        val safe = info.versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
        val dst = File(dir, "sheepskip-$safe.apk")
        val partial = File(dir, "sheepskip-$safe.apk.part")
        val sources = downloadSources(info)
        check(sources.isNotEmpty()) { "更新源没有有效下载地址" }
        if (dst.isFile && runCatching { validateDownloadedApk(context, dst, info) }.isSuccess) {
            progress(DownloadProgress(dst.length(), dst.length(), "本地已下载", true)); return dst
        }
        for (source in sources) {
            var conn: HttpURLConnection? = null
            try {
                progress(DownloadProgress(0, info.sizeBytes, "连接${source.label}"))
                conn = (URL(source.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000; readTimeout = 12_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "SheepSkip/2.5 (Android)")
                    setRequestProperty("Accept-Encoding", "identity")
                }
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
                val length = conn.contentLengthLong
                if (info.sizeBytes > 0 && length > 0 && length != info.sizeBytes)
                    throw IOException("下载内容大小不符")
                val total = info.sizeBytes.takeIf { it > 0 } ?: length
                conn.inputStream.use { input -> partial.outputStream().use { out ->
                    copyDownload(input, out, total, source.label, progress)
                } }
                validateDownloadedApk(context, partial, info)
                android.system.Os.rename(partial.absolutePath, dst.absolutePath)
                progress(DownloadProgress(dst.length(), dst.length(), source.label, true))
                return dst
            } catch (error: Exception) {
                partial.delete()
                RunLog.w("UPDATE source failed ${source.label}: ${error.javaClass.simpleName}")
            } finally { conn?.disconnect() }
        }
        throw IOException("所有下载线路均失败，请稍后重试或切换网络")
    }

    @Suppress("DEPRECATION")
    private fun validateDownloadedApk(context: Context, file: File, update: Result) {
        require(file.length() >= 512 * 1024) { "下载内容过小，可能不是 APK" }
        require(update.sizeBytes <= 0 || file.length() == update.sizeBytes) { "下载文件大小不符" }
        if (update.sha256.isNotBlank()) {
            require(update.sha256.matches(Regex("[a-fA-F0-9]{64}"))) { "更新源校验值无效" }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val bytes = ByteArray(64 * 1024)
                while (true) { val n = input.read(bytes); if (n < 0) break; digest.update(bytes, 0, n) }
            }
            require(digest.digest().joinToString("") { "%02x".format(it) }.equals(update.sha256, true)) { "下载文件校验失败" }
        }
        val flags = if (android.os.Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags)
            ?: error("安装包无法解析")
        val version = if (android.os.Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        require(archive.packageName == context.packageName && version == update.versionCode) { "安装包身份或版本不符" }
        fun hashes(values: Array<android.content.pm.Signature>?) = values.orEmpty().map {
            java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) }
        }.toSet()
        val current: Set<String>
        val history: Set<String>
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val signing = archive.signingInfo ?: error("安装包缺少签名")
            current = hashes(signing.apkContentsSigners); history = hashes(signing.signingCertificateHistory)
        } else { current = hashes(archive.signatures); history = emptySet() }
        require(com.sheepskip.app.data.SignatureCheck.certTrusted(android.os.Build.VERSION.SDK_INT, current, history)) { "安装包签名不符" }
    }

    /** 只清理本应用私有更新目录；系统已安装版本是安装成功的依据。后台调用。 */
    @Synchronized
    fun cleanupInstalledApks(context: Context) {
        runCatching {
            val installed = localVersionCode(context)
            cleanupInstalledApks(File(context.filesDir, "update"), installed, context.packageName) archive@ { file ->
                @Suppress("DEPRECATION")
                val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
                    ?: return@archive null
                val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode
                    else @Suppress("DEPRECATION") info.versionCode.toLong()
                info.packageName to code
            }
        }.onFailure { RunLog.w("UPDATE cleanup failed: ${it.javaClass.simpleName}") }
    }

    internal fun cleanupInstalledApks(dir: File, installed: Long, packageName: String,
        archiveInfo: (File) -> Pair<String, Long>?): Int {
        if (installed <= 0 || !dir.isDirectory) return 0
        var deleted = 0
        for (file in dir.listFiles().orEmpty()) {
            if (!file.isFile || !file.name.startsWith("sheepskip-") || file.extension != "apk") continue
            // 不解析文件名版本。无法确认身份/版本的文件，以及尚未安装的较新版，均保留。
            val info = runCatching { archiveInfo(file) }.getOrNull() ?: continue
            if (info.first == packageName && info.second in 1..installed && file.delete()) deleted++
        }
        if (deleted > 0) RunLog.i("UPDATE cleaned installed APKs count=$deleted")
        return deleted
    }

    private class IOException(msg: String) : Exception(msg)
}
