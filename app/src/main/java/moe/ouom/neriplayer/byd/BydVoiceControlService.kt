package moe.ouom.neriplayer.byd

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 注册给小迪的控制服务占位（EXTRA_SERVICE_NAME）。小迪可能把控制指令以 startService 形式投递给
 * 登记的服务，统一转给 [BydVoiceCommandHandler]；不提供 Binder，未识别的 action 直接忽略。
 */
class BydVoiceControlService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            val extras = intent.extras
            val extraSummary = extras?.let { b -> b.keySet().joinToString { key -> "$key=${b.get(key)}" } }.orEmpty()
            BydBridgeDebug.record(
                "controlService action=${intent.action} extras=${extraSummary.take(220)}"
            )
            val appContext = applicationContext ?: this
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                try {
                    withTimeoutOrNull(9000L) {
                        BydVoiceCommandHandler.dispatch(appContext, intent)
                    }
                } catch (error: Throwable) {
                    Log.w("NeriBydVoice", "voice service dispatch failed", error)
                }
            }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
