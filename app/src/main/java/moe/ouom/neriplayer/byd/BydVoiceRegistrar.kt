package moe.ouom.neriplayer.byd

import android.content.Context
import android.content.Intent
import android.util.Log
import moe.ouom.neriplayer.util.platform.isBydHeadUnit

/**
 * 向小迪（com.byd.autovoice）注册为第三方音乐应用。
 *
 * 小迪的媒体控制表只在包名属于 BYD 白名单（如 com.luna.music.car 汽水音乐车机版）时放进来的登记，
 * 普通包名会被静默丢弃；因此该注册只在 BYD 车机上、且仅对 BYD 白名单包名构建有意义。
 */
internal object BydVoiceRegistrar {
    private const val TAG = "NeriBydVoice"
    private const val ACTION_FUNCTION_UPDATE = "com.byd.action.FUNCTION_UPDATE"
    private const val PKG_AUTOVOICE = "com.byd.autovoice"
    private const val CONTROL_SERVICE = "moe.ouom.neriplayer.byd.BydVoiceControlService"

    fun register(context: Context) {
        if (!isBydHeadUnit()) return
        runCatching {
            val intent = Intent(ACTION_FUNCTION_UPDATE).apply {
                setPackage(PKG_AUTOVOICE)
                putExtra("EXTRA_PACKAGE_NAME", context.packageName)
                putExtra("EXTRA_APPLICATION_TYPE", "MUSIC")
                putExtra("ISCONTROL", "true")
                putExtra("EXTRA_SERVICE_NAME", "${context.packageName}/$CONTROL_SERVICE")
            }
            context.sendBroadcast(intent)
            Log.d(TAG, "registered as BYD music app: ${context.packageName}")
        }.onFailure { Log.w(TAG, "register failed", it) }
        // 新协议：绑定小迪的 AUTOVOICE_MEDIA_REGISTER 服务并登记 IBydMediaListener
        BydMediaBridge.register(context)
    }
}
