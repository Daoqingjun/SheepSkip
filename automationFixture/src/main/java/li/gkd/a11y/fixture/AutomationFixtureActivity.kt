package li.gkd.a11y.fixture

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import org.json.JSONObject

/** Counters are fixture ground truth, independent of the automation app's own success result. */
class AutomationFixtureActivity : Activity() {
    private var clicks = 0
    private var downs = 0
    private var ups = 0
    private var moves = 0
    private var reads = 0
    private var backs = 0
    private var menuStep = 0
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); show(intent) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); show(intent) }
    private fun show(intent: Intent) {
        if (intent.getBooleanExtra("report", false)) { save(); return }
        clicks = 0; downs = 0; ups = 0; moves = 0; reads = 0; backs = 0
        if (intent.getBooleanExtra("recordingSteps", false)) { menuStep = 0; showRecordingMenu(); return }
        if (intent.action == Intent.ACTION_MAIN || intent.getBooleanExtra("feedSteps", false)) {
            showFeedAd()
            return
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(this).apply { text = "自动化隔离验证"; textSize = 20f })
        val button = object : Button(this) {
            override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                reads++; super.onInitializeAccessibilityNodeInfo(info)
            }
        }.apply {
            text = "automation-target"
            contentDescription = "automation-target"
            setOnClickListener { clicks++; text = "automation-done"; save() }
            setOnLongClickListener { clicks++; text = "automation-long-done"; save(); true }
        }
        root.addView(button, LinearLayout.LayoutParams(-1, 400))
        setContentView(root)
        save()
    }
    // Real Android buttons: reveal the next row without replacing the clicked view or its label.
    private fun showFeedAd() {
        fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
        val feed = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(32))
        }
        fun line(label: String, size: Float) = TextView(this).apply {
            text = label; textSize = size
            setPadding(0, dp(12), 0, dp(12))
            feed.addView(this)
        }
        line("朋友动态", 22f)
        line("山野小店  ·  刚刚", 16f).setTextColor(0xff526b8a.toInt())
        line("周末去露营，带一杯新烘好的咖啡。", 17f)
        val labels = listOf("广告", "关闭该广告", "直接关闭")
        fun reveal(index: Int) {
            if (index == labels.size) {
                line("广告已关闭", 16f).setTextColor(0xff167557.toInt())
                return
            }
            val button = Button(this).apply {
                text = labels[index]
                setOnLongClickListener { true }
                setOnClickListener {
                    isEnabled = false
                    clicks++
                    reveal(index + 1)
                    save()
                }
            }
            feed.addView(button, LinearLayout.LayoutParams(if (index == 0) dp(88) else -1, dp(58)).apply {
                gravity = android.view.Gravity.END
            })
        }
        reveal(0)
        feed.minimumHeight = resources.displayMetrics.heightPixels + dp(120)
        setContentView(android.widget.ScrollView(this).apply { addView(feed) })
        save()
    }

    private fun showRecordingMenu() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(30,180,30,0) }
        root.addView(TextView(this).apply { text = "广告 · 逐步采集验证"; textSize = 20f })
        if (menuStep < 3) {
            val label = listOf("关闭广告", "不感兴趣", "确认关闭")[menuStep]
            root.addView(object : Button(this) {
                // Deliberately omit the click accessibility event; controls remain readable.
                override fun sendAccessibilityEvent(eventType: Int) {
                    if (eventType != android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED) super.sendAccessibilityEvent(eventType)
                }
            }.apply {
                text = label; contentDescription = label
                setOnClickListener { clicks++; menuStep++; showRecordingMenu() }
            }, LinearLayout.LayoutParams(400,160))
        } else root.addView(TextView(this).apply { text = "广告已关闭" })
        setContentView(root)
        save()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) { MotionEvent.ACTION_DOWN -> downs++; MotionEvent.ACTION_UP -> ups++; MotionEvent.ACTION_MOVE -> moves++ }
        val result = super.dispatchTouchEvent(event)
        save()
        return result
    }
    @Suppress("DEPRECATION") override fun onBackPressed() { backs++; save(); super.onBackPressed() }
    private fun save() { File(filesDir, "state.json").writeText(JSONObject().put("clicks", clicks).put("downs", downs)
        .put("ups", ups).put("moves", moves).put("nodeReads", reads).put("backs", backs).toString()) }
}
