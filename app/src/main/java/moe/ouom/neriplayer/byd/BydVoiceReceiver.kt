package moe.ouom.neriplayer.byd

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 接收小迪（com.byd.action.AUTOVOICE_*）与旧酷我车机协议广播 */
open class BydVoiceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val extras = intent.extras
        val extraSummary = extras?.let { b -> b.keySet().joinToString { key -> "$key=${b.get(key)}" } }.orEmpty()
        BydBridgeDebug.record(
            "receiver action=${intent.action} extras=${extraSummary.take(220)}"
        )
        BydVoiceRegistrar.register(context)
        val appContext = context.applicationContext ?: context
        val pendingResult = goAsync()
        if (BydMediaBridge.isOfficialAction(intent.action)) {
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                try {
                    withTimeoutOrNull(12000L) {
                        BydMediaBridge.handleBroadcast(appContext, intent)
                    }
                } catch (error: Throwable) {
                    Log.w("NeriBydVoice", "media bridge dispatch failed", error)
                } finally {
                    runCatching { pendingResult.finish() }
                }
            }
            return
        }
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            try {
                // 广播接收器有 ~10s 超时，网络搜索留 9s 窗口
                withTimeoutOrNull(9000L) {
                    BydVoiceCommandHandler.dispatch(appContext, intent)
                }
            } catch (error: Throwable) {
                Log.w("NeriBydVoice", "voice dispatch failed", error)
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }
}
