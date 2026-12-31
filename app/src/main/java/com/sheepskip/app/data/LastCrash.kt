package com.sheepskip.app.data

import android.content.Context
import android.util.AtomicFile
import com.sheepskip.app.BuildConfig
import java.io.File

/** Separate from rolling logs. Never include exception messages, screen contents or thread names. */
internal object LastCrash {
    private const val FILE = "last-jvm-crash.txt"
    private const val LIMIT = 32 * 1024
    @Volatile var destination = "startup"

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        val main = android.os.Looper.getMainLooper().thread
        Thread.setDefaultUncaughtExceptionHandler(handler(previous) { thread, error ->
            val text = describe(error, thread === main, destination, System.currentTimeMillis())
            val file = AtomicFile(File(context.noBackupFilesDir, FILE))
            val output = file.startWrite()
            try {
                output.write(text.toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (failure: Throwable) {
                file.failWrite(output)
                throw failure
            }
        })
    }

    internal fun handler(previous: Thread.UncaughtExceptionHandler, save: (Thread, Throwable) -> Unit) =
        Thread.UncaughtExceptionHandler { thread, error ->
            try {
                save(thread, error)
            } catch (_: Throwable) {
                // Reporting may fail on OOM or full storage. Always preserve Android's original crash path.
            } finally {
                previous.uncaughtException(thread, error)
            }
        }

    internal fun describe(error: Throwable, main: Boolean, screen: String, time: Long) = buildString {
        appendLine("timeMs=$time version=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE}")
        appendLine("mainThread=$main destination=$screen")
        var cause: Throwable? = error
        repeat(6) { index ->
            val current = cause ?: return@buildString
            if (index > 0) append("Caused by: ")
            appendLine(current.javaClass.name.take(256))
            for (frame in current.stackTrace.take(32)) {
                appendLine("  at ${frame.toString().take(240)}")
                if (length >= LIMIT) return@buildString
            }
            cause = current.cause
        }
    }.take(LIMIT)

    fun read(context: Context): String? = runCatching {
        AtomicFile(File(context.noBackupFilesDir, FILE)).openRead().bufferedReader().use { reader ->
            val buffer = CharArray(LIMIT)
            var count = 0
            while (count < LIMIT) {
                val n = reader.read(buffer, count, LIMIT - count)
                if (n <= 0) break
                count += n
            }
            if (count > 0) String(buffer, 0, count) else null
        }
    }.getOrNull()
}
