package com.sheepskip.app.data
import com.sheepskip.app.data.RunLog

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * 应用图标的「磁盘索引 + 内存 LRU」两级缓存。
 *
 * ## 为什么不再一次性全解码
 *
 * 之前是启动时把 164 张图标全解成 `Bitmap` 常驻内存（约 3.4MB）。看着不多，但这台
 * 机器可用内存只剩 400MB 左右、swap 已用 7.8GB —— 这 3.4MB 的分配加上 164 次
 * `createBitmap` 会把内存压力顶上去了，表现出来就是列表慢速拖动时每帧 13ms、
 * 掉帧 13~19%。
 *
 * 对照：KernelSU 的超级用户页（同样 Compose + LazyColumn，同样一行
 * 「图标 + 标题 + 包名 + 右侧状态」）在**同一台机器、同一时刻**测出来是
 * 0% 掉帧、50 分位 5ms。它用的就是 `AppIconCache.getCached()` + `LaunchedEffect`
 * 按需加载：只有可见的那十来行才持有 Bitmap，其余只留在磁盘上。
 *
 * ## 文件格式（VERSION 4）
 *
 * ```
 * MAGIC(int) VERSION(int) APK versionCode(int) fingerprint(int) count(int)
 * count × [ pkg(UTF) name(UTF) offset(int) len(int) ]
 * 数据区（offset 相对数据区起点）
 * ```
 *
 * 存索引是为了能**随机读单张**：没有 offset 就只能顺序扫到目标，等于每次滚动
 * 都要读 3MB。图标像素仍用原始 ARGB（PNG 编解码的 CPU 成本更高）。
 */
object AppIconCache {

    private const val FILE = "apps_cache.bin"
    private const val MAGIC = 0x534B4150   // "SKAP"
    private const val VERSION = 4
    private const val MAX_ROWS = 4000

    class Entry(
        val pkg: String,
        val name: String,
        /** APK 文件的 lastModified：只有它变了才需要重新取图标 */
        val mtime: Long,
        val offset: Int,
        val len: Int
    )

    /**
     * 写缓存时的一行：图标已经是**序列化好的字节**（`[w][h][pixels]`），
     * 不是 Bitmap —— 增量更新时大部分行直接从旧文件原样搬过来，
     * 既不进 Bitmap，也不碰 PackageManager。
     */
    class Row(val pkg: String, val name: String, val mtime: Long, val icon: ByteArray?)

    class Snapshot(val fp: Int, val entries: List<Entry>) {
        val byPkg: Map<String, Entry> = entries.associateBy { it.pkg }
    }

    /** 进程内保留一份索引，滚动时不必反复解析文件头 */
    @Volatile private var snapshot: Snapshot? = null
    @Volatile private var dataStart = 0L
    @Volatile private var raf: RandomAccessFile? = null
    val revision = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /**
     * 内存 LRU。96 是索引加载前的起步值；[loadIndex] 读到条目数后会按
     * `条目数 + 32` 自动扩容，配合 [prewarm] 让全部图标常驻。
     *
     * 为什么必须装得下全部图标：慢速滑动时按需加载（96 项）够用，但**首次快速 fling**
     * 会在几百毫秒里扫过上百行。LruCache 一旦小于应用数，前面的图标被淘汰、每行进场
     * 都要重新 `LaunchedEffect` + 磁盘读 + 建 Bitmap，主线程跟不上 —— 实测冷缓存 fling
     * 是 90 分位 32ms / 33 次丢 vsync，而预热满缓存后 6ms / 0 次丢帧。
     * 164 项 × 72×72×4 ≈ 3.4MB，全程在后台 IO 线程，不碰主线程，也不调用昂贵的
     * `getApplicationIcon`（那只发生在真正的冷扫里）。
     */
    private val mem by lazy { object : LruCache<String, ImageBitmap>(96) {} }

    /**
     * 指纹 = 包名集合 + 每个包 APK 文件的 mtime。
     *
     * 应用装了/卸了/更新了 → 指纹变 → 缓存作废，重扫一遍。
     * 其它任何事（开关、规则、主题）都不影响，所以正常使用几乎永远命中。
     *
     * 用 APK 的 `lastModified` 而不是 `PackageInfo.lastUpdateTime`：
     * `ApplicationInfo` 上根本没有 lastUpdateTime 字段，而按包名再查一次
     * `getPackageInfo` 是 145 次跨进程调用；`File.lastModified()` 只是一次 stat。
     *
     * [selfPkg] 不参与应用指纹。羊跳跳自身升级保留已有应用索引与图标。
     */
    fun fingerprint(infos: List<ApplicationInfo>, selfPkg: String?): Int {
        var h = 17
        for (ai in infos.sortedBy { it.packageName }) {
            if (selfPkg != null && ai.packageName == selfPkg) continue
            h = h * 31 + ai.packageName.hashCode()
            val t = try {
                File(ai.sourceDir ?: "").lastModified()
            } catch (_: Exception) {
                0L
            }
            h = h * 31 + t.toInt()
        }
        return h
    }

    /** 读索引（不碰图标数据）。失败/格式不符返回 null。 */
    @Synchronized
    fun loadIndex(context: Context): Snapshot? {
        snapshot?.let { return it }
        val (snap, start) = readIndex(File(context.filesDir, FILE)) ?: return null
        dataStart = start
        snapshot = snap
        val need = (snap.entries.size + 32).coerceAtMost(512)
        if (need > mem.maxSize()) mem.resize(need)
        return snap
    }

    internal fun readIndex(f: File): Pair<Snapshot, Long>? {
        if (!f.exists() || f.length() < 24L) return null
        try {
            DataInputStream(BufferedInputStream(FileInputStream(f), 64 * 1024)).use { i ->
                if (i.readInt() != MAGIC) return null
                if (i.readInt() != VERSION) return null
                i.readInt() // 兼容 v4 文件头；宿主升级不使其他应用的图标失效。
                val fp = i.readInt()
                val n = i.readInt()
                if (n <= 0 || n > MAX_ROWS) return null
                val list = ArrayList<Entry>(n)
                var bytes = 0L
                for (k in 0 until n) {
                    val pkg = i.readUTF()
                    val name = i.readUTF()
                    val mtime = i.readLong()
                    val off = i.readInt()
                    val len = i.readInt()
                    if (off.toLong() != bytes || len !in 0..(512 * 512 * 4 + 8) || len in 1..8) return null
                    bytes += len
                    list.add(Entry(pkg, name, mtime, off, len))
                }
                if (bytes != i.available().toLong()) return null
                val snap = Snapshot(fp, list)
                if (snap.byPkg.size != n) return null
                return snap to (f.length() - bytes)
            }
        } catch (_: Throwable) {
            return null
        }
    }

    /** 只取内存里的（命中才返回），不碰磁盘 —— 组合阶段用这个，零 IO */
    fun getCached(pkg: String): ImageBitmap? = mem.get(pkg)

    /**
     * 从磁盘读一张并放进内存缓存。**在 IO 线程调用**。
     * 失败返回 null（调用方退回「首字占位」），不会抛。
     */
    @Synchronized
    fun loadInto(context: Context, pkg: String): ImageBitmap? {
        mem.get(pkg)?.let { return it }
        val snap = loadIndex(context) ?: return null
        val e = snap.byPkg[pkg] ?: return null
        if (e.len <= 8) return null
        return try {
            val bmp = readIcon(context, e) ?: return null
            val ib = bmp.asImageBitmap()
            mem.put(pkg, ib)
            ib
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 把磁盘缓存里的全部图标一次性读进内存 LRU。**在 IO 线程调用**。
     *
     * 关键是赶在用户**首次快速滑动之前**把内存填满：LruCache 容量已按条目数扩容
     * （见 [loadIndex]），预热后 `getCached` 全部命中，AppRow 不再为每个进场行
     * 启动加载协程。实测冷缓存 fling 是 90 分位 32ms / 33 次丢 vsync，预热后 6ms / 0 次。
     *
     * 只读已编码的字节 + createBitmap，不调用昂贵的 getApplicationIcon；
     * 164 张约 3.4MB，全程后台，不碰主线程。重复调用只补未命中的项，近乎零开销。
     */
    fun prewarmAll(context: Context): Int {
        val snap = loadIndex(context) ?: return 0
        var n = 0
        val t0 = System.currentTimeMillis()
        for (e in snap.entries) {
            // 若期间缓存被 save() 重建（装/删应用），旧 offset 已失效，立刻中止
            if (snapshot !== snap) break
            if (mem.get(e.pkg) != null) continue
            try {
                if (loadInto(context, e.pkg) != null) n++
            } catch (_: Throwable) {
            }
        }
        RunLog.i("APPS prewarm n=$n/${snap.entries.size} cap=${mem.maxSize()} " +
                "${System.currentTimeMillis() - t0}ms"
        )
        return n
    }

    @Synchronized
    private fun readIcon(context: Context, e: Entry): Bitmap? {
        val r = raf ?: run {
            val f = File(context.filesDir, FILE)
            if (!f.exists()) return null
            RandomAccessFile(f, "r").also { raf = it }
        }
        r.seek(dataStart + e.offset)
        val w = r.readInt()
        val h = r.readInt()
        if (w !in 1..512 || h !in 1..512) return null
        val n = w * h * 4
        if (n + 8 > e.len) return null
        val buf = ByteArray(n)
        r.readFully(buf)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            it.copyPixelsFromBuffer(ByteBuffer.wrap(buf))
        }
    }

    /**
     * 把一张图标编码成 `[w][h][argb pixels]`。
     *
     * 列表页只在「这个包是新的 / 刚更新过」时调它 —— 其余行从旧缓存原样搬字节，
     * 连 Bitmap 都不创建。
     */
    fun encodeIcon(bmp: Bitmap?): ByteArray? {
        if (bmp == null || bmp.isRecycled) return null
        if (bmp.width !in 1..512 || bmp.height !in 1..512) return null
        return try {
            encodeIconBuffer(bmp.width, bmp.height, bmp.byteCount) { bmp.copyPixelsToBuffer(it) }
        } catch (_: Throwable) {
            null
        }
    }

    internal fun encodeIconBuffer(width: Int, height: Int, byteCount: Int, copyPixels: (ByteBuffer) -> Unit): ByteArray {
        // Android 9's JNI release uses the offset pointer: both position and arrayOffset must be 0.
        // Copy raw (premultiplied, native-order) pixels separately; keep the v4 header unchanged.
        val pixels = ByteBuffer.allocate(byteCount)
        copyPixels(pixels)
        return ByteBuffer.allocate(8 + byteCount).putInt(width).putInt(height).put(pixels.array()).array()
    }

    /** 从旧缓存里原样取出一行图标的字节（增量更新时搬运用）。必须在 [save] 之前调用。 */
    @Synchronized
    fun readRaw(context: Context, e: Entry): ByteArray? {
        if (e.len <= 8 || snapshot?.byPkg?.get(e.pkg) !== e) return null
        return try {
            val r = raf ?: run {
                val f = File(context.filesDir, FILE)
                if (!f.exists()) return null
                RandomAccessFile(f, "r").also { raf = it }
            }
            r.seek(dataStart + e.offset)
            val buf = ByteArray(e.len)
            r.readFully(buf)
            buf
        } catch (_: Throwable) {
            null
        }
    }

    /** 写缓存。行里的 icon 已经是字节，不会有 Bitmap 常驻。 */
    @Synchronized
    fun save(context: Context, fp: Int, rows: List<Row>) {
        val dst = File(context.filesDir, FILE)
        val tmp = File(context.filesDir, "$FILE.tmp")
        val data = ByteArrayOutputStream(4 * 1024 * 1024)
        val meta = ArrayList<IntArray>(rows.size)
        for (r in rows) {
            val off = data.size()
            val icon = r.icon
            val len = icon?.size ?: 0
            if (len > 0) data.write(icon)
            meta.add(intArrayOf(off, len))
        }
        try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 128 * 1024)).use { o ->
                o.writeInt(MAGIC)
                o.writeInt(VERSION)
                o.writeInt(com.sheepskip.app.BuildConfig.VERSION_CODE)
                o.writeInt(fp)
                o.writeInt(rows.size)
                rows.forEachIndexed { i, r ->
                    o.writeUTF(r.pkg)
                    o.writeUTF(r.name)
                    o.writeLong(r.mtime)
                    o.writeInt(meta[i][0])
                    o.writeInt(meta[i][1])
                }
                data.writeTo(o)
                o.flush()
            }
            android.system.Os.rename(tmp.path, dst.path)
            closeQuietly()
            revision.value += 1
        } catch (_: Throwable) {
            tmp.delete()
        }
    }

    private fun closeQuietly() {
        try {
            raf?.close()
        } catch (_: Throwable) {
        }
        raf = null
        snapshot = null
        dataStart = 0L
        mem.evictAll()
    }

    /** 退出列表时放开文件句柄 */
    @Synchronized
    fun release() {
        closeQuietly()
    }
}
