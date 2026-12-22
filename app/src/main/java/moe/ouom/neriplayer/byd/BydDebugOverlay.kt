package moe.ouom.neriplayer.byd

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import moe.ouom.neriplayer.util.platform.isBydHeadUnit

/**
 * 临时联调面板：打开 App 时把最近的小迪握手/广播/点歌记录弹出来，
 * 方便在没有 adb 的车机上直接看到卡在哪一步。定位完成后连同 [BydBridgeDebug] 一起删除。
 */
internal object BydDebugOverlay {
    private var lastShownHash = 0

    fun show(activity: ComponentActivity) {
        if (!BydBridgeDebug.TOAST_ENABLED) return
        if (activity.isFinishing || activity.isDestroyed) return
        val snapshotText = BydBridgeDebug.snapshot(activity)
        val hash = snapshotText.hashCode()
        if (hash == lastShownHash) return
        lastShownHash = hash

        val content = buildHeader(activity) + "\n----\n" + snapshotText
        val density = activity.resources.displayMetrics.density
        val pad = (12 * density).toInt()
        val textView = TextView(activity).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(pad, pad, pad, pad)
            text = content
        }
        val scroll = ScrollView(activity).apply {
            addView(
                textView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        runCatching {
            AlertDialog.Builder(activity)
                .setTitle("小迪联调记录（临时）")
                .setView(scroll)
                .setPositiveButton("知道了", null)
                .setNegativeButton("清空") { _, _ -> BydBridgeDebug.clear() }
                .setNeutralButton("自测点歌") { _, _ ->
                    activity.lifecycleScope.launch {
                        BydBridgeDebug.record("自测点歌 start")
                        val ok = BydVoiceCommandHandler.searchAndPlay(activity, "周杰伦", null)
                        BydBridgeDebug.toast(activity, "自测点歌 -> ${if (ok) "已触发播放" else "未找到/失败"}")
                    }
                }
                .show()
        }
    }

    private fun buildHeader(context: Context): String = buildString {
        val versionName = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
        append("pkg=").append(context.packageName).append(" ver=").append(versionName).append('\n')
        append("MANUFACTURER=").append(Build.MANUFACTURER)
            .append(" BRAND=").append(Build.BRAND).append('\n')
        append("MODEL=").append(Build.MODEL)
            .append(" DEVICE=").append(Build.DEVICE).append('\n')
        append("PRODUCT=").append(Build.PRODUCT)
            .append(" HW=").append(Build.HARDWARE).append('\n')
        append("isBydHeadUnit=").append(isBydHeadUnit())
    }
}
