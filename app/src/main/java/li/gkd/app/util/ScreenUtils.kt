package li.gkd.app.util

import android.graphics.Point
import android.os.Build
import android.view.WindowManager
import com.sheepskip.app.SkipService
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import li.gkd.app.model.ScreenSize

object ScreenUtils {
    /** One action owns its dimensions across suspension, refresh and transport fallback. */
    class Snapshot(
        val size: ScreenSize,
        val source: String,
        val displayId: Int,
        val rotation: Int,
        val legacySize: ScreenSize? = null,
        val maximumSize: ScreenSize? = null,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Snapshot>
    }

    internal data class Selection(val size: ScreenSize, val source: String)

    internal fun selectSize(
        api: Int, current: ScreenSize?, legacy: () -> ScreenSize?, resources: () -> ScreenSize,
    ): Selection {
        if (api >= 30 && current != null && current.width > 0 && current.height > 0)
            return Selection(current, "window_metrics")
        val old = legacy()
        if (old != null && old.width > 0 && old.height > 0)
            return Selection(old, if (api >= 30) "legacy_fallback" else "legacy_display")
        return Selection(resources(), "resources_fallback")
    }

    @Suppress("DEPRECATION")
    fun snapshot(includeComparisons: Boolean = false): Snapshot {
        val service: android.content.Context = SkipService.instance
            ?: checkNotNull(com.sheepskip.app.priv.AutomationRuntime.contextForScreen())
        val manager = service.getSystemService(android.content.Context.WINDOW_SERVICE) as WindowManager
        val display = manager.defaultDisplay
        // Match GKD's API 30 boundary; old systems must not invoke WindowMetrics.
        val current = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching {
            val bounds = manager.currentWindowMetrics.bounds
            ScreenSize(bounds.width(), bounds.height())
        }.getOrNull() else null
        val legacy by lazy { runCatching {
            val point = Point()
            display.getRealSize(point)
            ScreenSize(point.x, point.y)
        }.getOrNull() }
        val selected = selectSize(Build.VERSION.SDK_INT, current, { legacy }) {
            val metrics = service.resources.displayMetrics
            ScreenSize(metrics.widthPixels, metrics.heightPixels)
        }
        // Comparisons are diagnostic only: never choose the largest dimensions or rescale nodes.
        val maximum = if (includeComparisons && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching {
            val bounds = manager.maximumWindowMetrics.bounds
            ScreenSize(bounds.width(), bounds.height())
        }.getOrNull() else null
        return Snapshot(selected.size, selected.source, display.displayId, display.rotation,
            if (includeComparisons) legacy else null, maximum)
    }

    fun getSize(): ScreenSize = snapshot().size

    fun contains(x: Float, y: Float, size: ScreenSize = getSize()): Boolean =
        x.isFinite() && y.isFinite() && x >= 0 && y >= 0 && x < size.width && y < size.height
}
