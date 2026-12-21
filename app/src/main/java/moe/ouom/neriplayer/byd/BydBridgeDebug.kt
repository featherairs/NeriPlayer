package moe.ouom.neriplayer.byd

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast

/**
 * BYD 小迪桥诊断输出。
 *
 * 车机上没有 adb 时，通过 Toast 直接看到握手（绑定/登记）与小迪报文是否到达本应用，
 * 日志仍按原有 tag 打到 logcat。确认协议稳定后把 [TOAST_ENABLED] 关掉即可。
 */
internal object BydBridgeDebug {
    const val TAG = "NeriBydMedia"
    const val TOAST_ENABLED = true

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun log(message: String) {
        Log.i(TAG, message)
    }

    fun toast(context: Context?, message: String) {
        Log.i(TAG, message)
        if (!TOAST_ENABLED) return
        val ctx = context?.applicationContext ?: appContext ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            show(ctx, message)
        } else {
            handler.post { show(ctx, message) }
        }
    }

    private fun show(context: Context, message: String) {
        runCatching {
            Toast.makeText(context, "音理音理·小迪: ${message.take(100)}", Toast.LENGTH_SHORT).show()
        }
    }
}
