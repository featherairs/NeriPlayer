package moe.ouom.neriplayer.byd

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import moe.ouom.neriplayer.BuildConfig

/**
 * BYD 小迪桥诊断输出。
 *
 * 车机上没有 adb，因此同时在三处留痕：
 *  1. logcat（tag: NeriBydMedia）
 *  2. Toast
 *  3. 应用内记录（SharedPreferences 持久化），打开 App 时弹窗展示，重启进程也不丢
 *
 * 调试面板/Toast 由构建属性 neri.byd.debugPanel 控制（见 BuildConfig.BYD_DEBUG_PANEL）：
 * 关掉后只保留 logcat，不再弹面板、不写 SharedPreferences。
 */
internal object BydBridgeDebug {
    const val TAG = "NeriBydMedia"
    val PANEL_ENABLED: Boolean = BuildConfig.BYD_DEBUG_PANEL
    val TOAST_ENABLED: Boolean = PANEL_ENABLED

    private const val PREFS = "byd_bridge_debug"
    private const val KEY_EVENTS = "events"
    private const val MAX_EVENTS = 120
    private const val MAX_LINE = 280

    private val handler = Handler(Looper.getMainLooper())
    private val events = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Volatile
    private var appContext: Context? = null

    private var loaded = false

    fun attach(context: Context) {
        appContext = context.applicationContext
        synchronized(this) {
            if (loaded) return
            loaded = true
            val ctx = appContext ?: return
            val raw = runCatching {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EVENTS, null)
            }.getOrNull() ?: return
            raw.split('\n').filter { it.isNotBlank() }.takeLast(MAX_EVENTS).forEach { events.addLast(it) }
        }
    }

    fun record(message: String) {
        Log.i(TAG, message)
        if (!PANEL_ENABLED) return
        val ctx = appContext
        synchronized(this) {
            if (!loaded && ctx != null) {
                loaded = true
                val raw = runCatching {
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EVENTS, null)
                }.getOrNull()
                if (raw != null) {
                    raw.split('\n').filter { it.isNotBlank() }.takeLast(MAX_EVENTS).forEach { events.addLast(it) }
                }
            }
            val line = "${timeFormat.format(Date())} ${message.replace('\n', ' ').take(MAX_LINE)}"
            events.addLast(line)
            while (events.size > MAX_EVENTS) events.removeFirst()
            if (ctx != null) {
                runCatching {
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_EVENTS, events.joinToString("\n"))
                        .apply()
                }
            }
        }
    }

    fun log(message: String) = record(message)

    fun toast(context: Context?, message: String) {
        if (context != null) attach(context)
        record(message)
        if (!TOAST_ENABLED) return
        val ctx = context?.applicationContext ?: appContext ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            show(ctx, message)
        } else {
            handler.post { show(ctx, message) }
        }
    }

    fun snapshot(context: Context? = null): String {
        if (context != null) attach(context)
        synchronized(this) {
            return events.joinToString("\n").ifBlank { "(暂无记录)" }
        }
    }

    fun clear() {
        synchronized(this) {
            events.clear()
            loaded = true
            appContext?.let { ctx ->
                runCatching {
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_EVENTS).apply()
                }
            }
        }
    }

    private fun show(context: Context, message: String) {
        runCatching {
            Toast.makeText(context, "音理音理·小迪: ${message.take(100)}", Toast.LENGTH_SHORT).show()
        }
    }
}
