package moe.ouom.neriplayer.byd

import android.content.Context
import android.content.Intent
import android.util.Log
import moe.ouom.neriplayer.util.platform.isBydHeadUnit

/**
 * 向小迪（com.byd.autovoice）注册为第三方音乐应用。
 *
 * 本构建固定使用 BYD 白名单包名 com.luna.music.car，因此不再以 isBydHeadUnit() 作为前置门槛
 * （部分 DiLink 版本 Build 字段不含 byd 标记，会导致整个注册被跳过），仅记录到诊断面板。
 */
internal object BydVoiceRegistrar {
    private const val TAG = "NeriBydVoice"
    private const val ACTION_FUNCTION_UPDATE = "com.byd.action.FUNCTION_UPDATE"
    private const val PKG_AUTOVOICE = "com.byd.autovoice"
    private const val CONTROL_SERVICE = "moe.ouom.neriplayer.byd.BydVoiceControlService"

    fun register(context: Context) {
        BydBridgeDebug.attach(context.applicationContext)
        BydBridgeDebug.record("registrar pkg=${context.packageName} bydHeadUnit=${isBydHeadUnit()}")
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
            BydBridgeDebug.record("sent FUNCTION_UPDATE")
        }.onFailure {
            Log.w(TAG, "register failed", it)
            BydBridgeDebug.record("FUNCTION_UPDATE failed: ${it.javaClass.simpleName}")
        }
        // 新协议：绑定小迪的 AUTOVOICE_MEDIA_REGISTER 服务并登记 IBydMediaListener
        BydMediaBridge.register(context)
    }
}
