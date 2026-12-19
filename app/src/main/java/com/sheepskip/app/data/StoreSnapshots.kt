package com.sheepskip.app.data

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.sheepskip.app.engine.GkdRuleDocument
import com.sheepskip.app.engine.Rule
import java.io.File

// 调用方持有对应的存储锁。应用内写入一律原子替换，inode 可区分同毫秒、同长度的提交。
internal data class FileGeneration(val inode: Long, val size: Long, val modified: Long, val changed: Long)

internal fun File.generation(): FileGeneration? = try {
    val s = Os.stat(path)
    FileGeneration(s.st_ino, s.st_size, lastModified(), s.st_ctime)
} catch (e: ErrnoException) {
    if (e.errno != OsConstants.ENOENT) throw e
    null
}

internal class CommittedSnapshot<T : Any> {
    private var generation: FileGeneration? = null
    var last: T? = null
        private set

    fun current(key: FileGeneration?): T? = if (key == generation) last else null

    fun publish(key: FileGeneration?, value: T): T {
        generation = key
        last = value
        return value
    }
}

internal class StoreSnapshots {
    val local = CommittedSnapshot<GkdRuleDocument.Loaded>()
    val pending = CommittedSnapshot<List<LearnCandidate>>()
    val history = CommittedSnapshot<RecordHistory>()
}

internal fun Rule.freshModel() = copy(gestureBounds = gestureBounds?.clone()).also {
    it.isGlobal = isGlobal
    it.isGlobalSplash = isGlobalSplash
}

internal fun LearnCandidate.draftCopy() = copy(bounds = bounds.clone(), conditions = conditions.toList())

internal class RecordHistory(val ads: List<SkipRecord>, val other: List<SkipRecord>) {
    fun updated(record: SkipRecord, merge: Boolean): RecordHistory? {
        val next = ads.toMutableList()
        val item = record.copy(hitTypes = java.util.Collections.unmodifiableSet(record.hitTypes.toSet()))
        if (merge) {
            val index = next.indexOfFirst { it.pkg == item.pkg && it.splashSession == item.splashSession }
            if (index < 0) return null
            next[index] = item
        } else next.add(0, item)
        return RecordHistory(next, other)
    }
}
