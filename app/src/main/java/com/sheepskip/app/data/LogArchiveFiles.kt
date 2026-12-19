package com.sheepskip.app.data

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipOutputStream

/** In-directory rename publishes a complete ZIP; a failed writer never replaces an older save. */
internal object LogArchiveFiles {
    const val LIMIT_BYTES = 200L * 1024 * 1024
    fun validateId(id: String) { require(id.matches(Regex("[A-Za-z0-9-]{1,64}"))) }

    // The ID separates same-second exports, while the actual file name stays readable.
    fun exportFile(cache: File, archive: LogArchive, write: (File) -> Unit): File {
        validateId(archive.id)
        val root = File(cache, "logs")
        val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        root.listFiles().orEmpty().filter { it.name.startsWith("share-") && it.isDirectory }.forEach { folder ->
            folder.listFiles().orEmpty().filter { it.isFile && it.lastModified() < cutoff }.forEach { it.delete() }
            if (folder.lastModified() < cutoff || folder.list()?.isEmpty() == true) folder.delete()
        }
        val dir = File(root, "share-${archive.id}")
        check(dir.isDirectory || dir.mkdirs()) { "无法创建日志分享目录" }
        val target = File(dir, archive.displayName())
        val pending = File.createTempFile("zip-", ".pending", dir)
        try {
            write(pending)
            check(pending.renameTo(target)) { "无法生成分享文件" }
            return target
        } finally { pending.delete() }
    }

    fun write(dir: File, id: String, limit: Long = LIMIT_BYTES,
        publish: (File, File) -> Unit, write: (ZipOutputStream) -> Unit) {
        validateId(id)
        check(dir.isDirectory || dir.mkdirs()) { "无法创建本地日志目录" }
        val target = File(dir, "$id.zip")
        val temp = File(dir, "$id.pending")
        try {
            FileOutputStream(temp).use { file ->
                ZipOutputStream(file.buffered()).use { output ->
                    write(output)
                    output.finish(); output.flush(); file.fd.sync()
                }
            }
            val others = dir.listFiles().orEmpty().filter { it.extension == "zip" && it != target }
                .sumOf { it.length() }
            check(others + temp.length() <= limit) { "本地日志已达容量上限，请分享并删除不需要的历史" }
            publish(temp, target)
        } finally { temp.delete() }
    }
}
