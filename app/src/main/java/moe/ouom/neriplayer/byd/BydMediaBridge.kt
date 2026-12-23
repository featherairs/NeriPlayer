package moe.ouom.neriplayer.byd

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import moe.ouom.neriplayer.core.player.PlayerManager
import moe.ouom.neriplayer.core.player.queue.policy.QueueRepeatMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * 比亚迪 DiLink 100 小迪媒体协议桥。
 *
 * 官方汽水音乐车机版（com.luna.music.car）在 manifest 里注册：
 *  - receiver: AUTOVOICE_COMMON_CONTROL / COMMON_OPERATION / COMMON_QUERY / MEDIA_REGISTER
 *  - 通过 bindService(AUTOVOICE_MEDIA_REGISTER -> com.byd.autovoice) 取得 IBydMediaAIDL，
 *    以其事务码 1 注册包名、媒体类型 [1001] 与 IBydMediaListener。
 *  - 命令结果以广播 AUTOVOICE_COMMON_RESULT 回给 com.byd.autovoice（extras: mediaApp / result）。
 *
 * 这里按官方报文实现最小可用子集：播放/暂停/上下曲/搜索点歌/播放状态查询/播放模式。
 */
internal object BydMediaBridge {
    private const val TAG = "NeriBydMedia"

    const val ACTION_COMMON_CONTROL = "com.byd.action.AUTOVOICE_COMMON_CONTROL"
    const val ACTION_COMMON_OPERATION = "com.byd.action.AUTOVOICE_COMMON_OPERATION"
    const val ACTION_COMMON_QUERY = "com.byd.action.AUTOVOICE_COMMON_QUERY"
    const val ACTION_COMMON_RESULT = "com.byd.action.AUTOVOICE_COMMON_RESULT"
    const val ACTION_MEDIA_REGISTER = "com.byd.action.AUTOVOICE_MEDIA_REGISTER"

    private const val EXTRA_CONTROL_METHOD = "EXTRA_COMMON_CONTROL_METHOD"
    private const val EXTRA_CONTROL_PARAM = "EXTRA_COMMON_CONTROL_PARAM"
    private const val EXTRA_OPERATION_METHOD = "EXTRA_COMMON_OPERATION_METHOD"
    private const val EXTRA_OPERATION_PARAM = "EXTRA_COMMON_OPERATION_PARAM"
    private const val EXTRA_QUERY_METHOD = "EXTRA_COMMON_QUERY_METHOD"
    private const val EXTRA_QUERY_PARAM = "EXTRA_COMMON_QUERY_PARAM"

    private const val PKG_AUTOVOICE = "com.byd.autovoice"
    private const val AIDL_DESCRIPTOR = "com.bydsdk.autovoice.IBydMediaAIDL"
    private const val LISTENER_DESCRIPTOR = "com.bydsdk.autovoice.IBydMediaListener"
    private const val CALLBACK_DESCRIPTOR = "com.bydsdk.autovoice.IBydMediaCallback"

    private const val MEDIA_TYPE_MUSIC = 1001
    private const val MEDIA_SOURCE_ONLINE_MUSIC = 12
    private const val STATE_PLAY = 1
    private const val STATE_PAUSE = 2

    private const val CODE_SUCCESS = 0
    private const val CODE_ERROR = 1
    private const val CODE_NOT_SUPPORT = 3
    private const val CODE_NO_DATA = 7

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private val listenerBinder = BydMediaListenerBinder()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var binding = false

    @Volatile
    private var bound = false

    /** 小迪通过 IBydMediaListener.setCallback 回传的结果回调通道（IBydMediaCallback） */
    @Volatile
    private var mediaCallback: IBinder? = null

    private var reconnectAttempts = 0
    private var retryScheduled = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bound = true
            binding = false
            reconnectAttempts = 0
            BydBridgeDebug.toast(appContext, "已连接小迪服务")
            if (service != null) {
                registerOnService(service)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            binding = false
            mediaCallback = null
            BydBridgeDebug.toast(appContext, "小迪服务断开，将重连")
            scheduleRebind()
        }

        override fun onBindingDied(name: ComponentName?) {
            bound = false
            binding = false
            mediaCallback = null
            BydBridgeDebug.toast(appContext, "小迪服务绑定失效，将重连")
            scheduleRebind()
        }

        override fun onNullBinding(name: ComponentName?) {
            bound = false
            binding = false
            mediaCallback = null
            BydBridgeDebug.toast(appContext, "小迪服务返回空绑定")
            scheduleRebind()
        }
    }

    fun isOfficialAction(action: String?): Boolean = when (action) {
        ACTION_COMMON_CONTROL,
        ACTION_COMMON_OPERATION,
        ACTION_COMMON_QUERY,
        ACTION_MEDIA_REGISTER,
        ACTION_COMMON_RESULT -> true
        else -> false
    }

    fun register(context: Context) {
        val app = context.applicationContext
        appContext = app
        BydBridgeDebug.attach(app)
        if (bound || binding) return
        binding = true
        try {
            val intent = Intent(ACTION_MEDIA_REGISTER).setPackage(PKG_AUTOVOICE)
            val ok = app.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            BydBridgeDebug.log("bind autovoice media service -> $ok")
            if (!ok) {
                binding = false
                BydBridgeDebug.toast(app, "绑定小迪服务失败(false)")
                scheduleRebind()
            } else {
                // 部分车机 bindService 返回 true 但服务迟迟不回调，超时后重新发起
                handler.postDelayed({
                    if (!bound && appContext === app) {
                        binding = false
                        BydBridgeDebug.toast(app, "连接小迪服务超时，重试")
                        scheduleRebind()
                    }
                }, 6000L)
            }
        } catch (error: Throwable) {
            binding = false
            BydBridgeDebug.toast(app, "绑定小迪服务异常: ${error.javaClass.simpleName}")
            Log.w(TAG, "bind autovoice media service failed", error)
            scheduleRebind()
        }
    }

    private fun scheduleRebind() {
        val ctx = appContext ?: return
        if (retryScheduled || reconnectAttempts >= 15) return
        retryScheduled = true
        handler.postDelayed({
            retryScheduled = false
            if (bound || binding) return@postDelayed
            reconnectAttempts++
            if (appContext === ctx) register(ctx)
        }, 4000L)
    }

    private fun registerOnService(service: IBinder) {
        val ctx = appContext ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(AIDL_DESCRIPTOR)
            data.writeString(ctx.packageName)
            data.writeIntArray(intArrayOf(MEDIA_TYPE_MUSIC))
            data.writeStrongBinder(listenerBinder)
            val ok = service.transact(1, data, reply, 0)
            reply.readException()
            BydBridgeDebug.toast(ctx, "IBydMediaAIDL 登记 ok=$ok")
        } catch (error: Throwable) {
            BydBridgeDebug.toast(ctx, "IBydMediaAIDL 登记异常: ${error.javaClass.simpleName}")
            Log.w(TAG, "IBydMediaAIDL.register failed", error)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** 处理 manifest receiver 收到的官方广播。 */
    suspend fun handleBroadcast(context: Context, intent: Intent) {
        val app = context.applicationContext
        appContext = app
        BydBridgeDebug.attach(app)
        val action = intent.action ?: return
        if (action == ACTION_MEDIA_REGISTER || action == ACTION_COMMON_RESULT) {
            BydBridgeDebug.toast(app, "收到注册请求 $action")
            register(app)
            return
        }
        val method: String? = when (action) {
            ACTION_COMMON_CONTROL -> intent.getStringExtra(EXTRA_CONTROL_METHOD)
            ACTION_COMMON_OPERATION -> intent.getStringExtra(EXTRA_OPERATION_METHOD)
            ACTION_COMMON_QUERY -> intent.getStringExtra(EXTRA_QUERY_METHOD)
            else -> return
        }
        val param: String? = when (action) {
            ACTION_COMMON_CONTROL -> intent.getStringExtra(EXTRA_CONTROL_PARAM)
            ACTION_COMMON_OPERATION -> intent.getStringExtra(EXTRA_OPERATION_PARAM)
            ACTION_COMMON_QUERY -> intent.getStringExtra(EXTRA_QUERY_PARAM)
            else -> null
        }
        BydBridgeDebug.toast(app, "收到广播 ${action.substringAfterLast('.')} / ${method.orEmpty()}")
        BydBridgeDebug.log("broadcast action=$action method=$method param=$param")
        when (action) {
            ACTION_COMMON_CONTROL -> handleControl(app, method.orEmpty(), param)
            ACTION_COMMON_OPERATION -> handleOperation(app, method.orEmpty(), param)
            ACTION_COMMON_QUERY -> handleQuery(app, method.orEmpty(), param)
        }
        // 官方在每次 COMMON_* 处理完后都会确保已绑定注册
        register(app)
    }

    private fun dispatchFromListener(kind: Int, method: String, param: String?) {
        val ctx = appContext ?: return
        BydBridgeDebug.toast(ctx, "收到直调 ${kindLabel(kind)} / $method")
        scope.launch {
            try {
                // 官方 IBydMediaListener 事务码：2 = operation，3 = control，4 = query
                when (kind) {
                    2 -> handleOperation(ctx, method, param)
                    3 -> handleControl(ctx, method, param)
                    4 -> handleQuery(ctx, method, param)
                }
            } catch (error: Throwable) {
                Log.w(TAG, "listener dispatch failed kind=$kind method=$method", error)
            }
        }
    }

    private fun kindLabel(kind: Int): String = when (kind) {
        2 -> "operation"
        3 -> "control"
        4 -> "query"
        else -> "kind$kind"
    }

    private suspend fun handleControl(context: Context, method: String, param: String?) {
        Log.d(TAG, "control method=$method param=$param")
        if (normalizeRandomMethod(method)) {
            bringAppToFront(context)
            val ok = BydVoiceCommandHandler.handleRandom(context)
            BydBridgeDebug.log("playRandom -> shuffle=true ok=$ok")
            sendResult(method, if (ok) CODE_SUCCESS else CODE_NO_DATA)
            return
        }
        val transportAction = normalizeTransportMethod(method)
        val result: Boolean = if (transportAction != null) {
            if (transportAction == "play") bringAppToFront(context)
            BydVoiceCommandHandler.handleTransport(context, transportAction)
        } else when (method) {
            "setPlayPattern" -> applyPlayPattern(parsePatternParam(param))
            "jumpToPlay" -> {
                val seconds = parseTimeSeconds(param)
                if (seconds != null) {
                    BydVoiceCommandHandler.ensurePlayer(context)
                    PlayerManager.seekTo(seconds * 1000L)
                    if (PlayerManager.hasItems()) {
                        PlayerManager.play()
                        BydVoiceCommandHandler.startPlaybackService(context)
                    }
                    true
                } else {
                    false
                }
            }
            "forward", "rewind" -> {
                BydVoiceCommandHandler.ensurePlayer(context)
                val delta = (parseTimeSecondsOrNull(param) ?: 30) * 1000L
                val target = (PlayerManager.playbackPositionFlow.value + if (method == "forward") delta else -delta)
                    .coerceAtLeast(0L)
                PlayerManager.seekTo(target)
                true
            }
            "collect" -> favoriteCurrent(context, add = true)
            "unCollect" -> favoriteCurrent(context, add = false)
            "searchMusic" -> {
                performSearchMusic(context, method, param)
                return
            }
            "playFavorite", "playLately", "playRecommend", "playMySongList",
            "openFavorite", "openLately", "openCollect" -> BydVoiceCommandHandler.handleContinue(context)
            else -> {
                sendResult(method, CODE_NOT_SUPPORT)
                return
            }
        }
        sendResult(method, if (result) CODE_SUCCESS else CODE_NO_DATA)
    }

    private suspend fun handleOperation(context: Context, method: String, param: String?) {
        Log.d(TAG, "operation method=$method param=$param")
        if (normalizeRandomMethod(method)) {
            bringAppToFront(context)
            val ok = BydVoiceCommandHandler.handleRandom(context)
            BydBridgeDebug.log("playRandom(operation) -> shuffle=true ok=$ok")
            sendResult(method, if (ok) CODE_SUCCESS else CODE_NO_DATA)
            return
        }
        val transportAction = normalizeTransportMethod(method)
        if (transportAction != null) {
            if (transportAction == "play") bringAppToFront(context)
            val ok = BydVoiceCommandHandler.handleTransport(context, transportAction)
            sendResult(method, if (ok) CODE_SUCCESS else CODE_NO_DATA)
            return
        }
        when (method) {
            "searchMusic" -> performSearchMusic(context, method, param)
            "playFavorite", "playLately", "playRecommend", "playMySongList",
            "openFavorite", "openLately", "openCollect" -> {
                val ok = BydVoiceCommandHandler.handleContinue(context)
                sendResult(method, if (ok) CODE_SUCCESS else CODE_NO_DATA)
            }
            "collect" -> {
                bringAppToFront(context)
                val ok = favoriteCurrent(context, add = true)
                sendResult(method, if (ok) CODE_SUCCESS else CODE_NO_DATA)
            }
            "unCollect" -> {
                val ok = favoriteCurrent(context, add = false)
                sendResult(method, if (ok) CODE_SUCCESS else CODE_NO_DATA)
            }
            else -> sendResult(method, CODE_NOT_SUPPORT)
        }
    }

    private suspend fun performSearchMusic(context: Context, method: String, param: String?) {
        val (keyword, artist) = parseSearchParam(param)
        bringAppToFront(context)
        val ok = BydVoiceCommandHandler.searchAndPlay(context, keyword, artist)
        BydBridgeDebug.toast(
            context,
            "点歌 $keyword${if (artist != null) " / $artist" else ""} -> ${if (ok) "已播放" else "未找到"}"
        )
        BydBridgeDebug.log("searchMusic keyword=$keyword artist=$artist ok=$ok")
        sendResult(method, if (ok) CODE_SUCCESS else CODE_NO_DATA)
    }

    private suspend fun handleQuery(context: Context, method: String, param: String?) {
        Log.d(TAG, "query method=$method param=$param")
        try {
            BydVoiceCommandHandler.ensurePlayer(context)
        } catch (error: Throwable) {
            Log.w(TAG, "query ensure player failed", error)
        }
        val msg: Any? = when (method) {
            "getPlayStatus" -> JSONObject().put("playStatus", playbackState())
            "getPlayState" -> JSONObject()
                .put("playStatus", playbackState())
                .put("mediaType", MEDIA_TYPE_MUSIC)
                .put("mediaSource", MEDIA_SOURCE_ONLINE_MUSIC)
            "getPlayContent" -> {
                val song = PlayerManager.currentSongFlow.value
                JSONObject()
                    .put("name", song?.name.orEmpty())
                    .put("artist", song?.artist.orEmpty())
                    .put("album", song?.album.orEmpty())
            }
            "getPlayTime" -> JSONObject().put(
                "time",
                (PlayerManager.playbackPositionFlow.value.coerceAtLeast(0L) / 1000L).toInt()
            )
            "getSupportMediaTypes" -> JSONArray().put(MEDIA_TYPE_MUSIC)
            "getSupportMediaSource" -> JSONArray().put(MEDIA_SOURCE_ONLINE_MUSIC)
            "getSupportPatterns" -> JSONArray().apply {
                put("CYCLE")
                put("LOOP")
                put("RANDOM")
            }
            "getCurPattern" -> currentPattern()
            else -> null
        }
        if (msg == null) {
            sendResult(method, CODE_NOT_SUPPORT)
        } else {
            sendResult(method, CODE_SUCCESS, msg)
        }
    }

    private fun sendResult(action: String, code: Int, msg: Any? = null) {
        val json = JSONObject().apply {
            put("action", action)
            put("code", code)
            if (msg != null) put("msg", msg)
        }
        sendRawResult(json.toString())
    }

    private fun sendRawResult(result: String) {
        val ctx = appContext ?: return
        // 官方 BYDMediaListenerImpl.notifyRawResult 走 setCallback 回传的 IBydMediaCallback.i(app, result)
        val callback = mediaCallback
        if (callback != null && callback.isBinderAlive) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR)
                data.writeString(ctx.packageName)
                data.writeString(result)
                val ok = callback.transact(1, data, reply, 0)
                reply.readException()
                BydBridgeDebug.log("callback reply ok=$ok mediaApp=${ctx.packageName} result=$result")
                return
            } catch (error: Throwable) {
                Log.w(TAG, "callback reply failed, fall back to broadcast", error)
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
        try {
            val intent = Intent(ACTION_COMMON_RESULT).apply {
                setPackage(PKG_AUTOVOICE)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra("mediaApp", ctx.packageName)
                putExtra("result", result)
            }
            ctx.sendBroadcast(intent)
            BydBridgeDebug.log("broadcast reply mediaApp=${ctx.packageName} result=$result")
        } catch (error: Throwable) {
            Log.w(TAG, "send result failed", error)
        }
    }

    private fun playbackState(): Int =
        if (PlayerManager.isPlayingFlow.value) STATE_PLAY else STATE_PAUSE

    private fun currentPattern(): String {
        if (PlayerManager.shuffleModeFlow.value) return "RANDOM"
        return if (PlayerManager.repeatModeFlow.value == QueueRepeatMode.ONE) "LOOP" else "CYCLE"
    }

    private fun parsePatternParam(param: String?): String? {
        if (param.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(param)
            obj.optString("pattern").takeIf { it.isNotBlank() }
                ?: obj.optString("playPattern").takeIf { it.isNotBlank() }
                ?: obj.optString("mode").takeIf { it.isNotBlank() }
        } catch (error: Throwable) {
            param.trim().trim('"')
        }
    }

    private fun applyPlayPattern(rawPattern: String?): Boolean {
        val pattern = rawPattern?.trim()?.uppercase() ?: return false
        return when (pattern) {
            "RANDOM", "SHUFFLE", "随机", "随机播放", "1" -> {
                PlayerManager.setShuffle(true)
                true
            }
            "LOOP", "SINGLE", "SINGLE_LOOP", "SINGLELOOP", "单曲", "单曲循环", "0" -> {
                PlayerManager.setShuffle(false)
                ensureRepeatMode(QueueRepeatMode.ONE)
            }
            "CYCLE", "LIST", "LIST_LOOP", "ORDER", "ALL", "SEQUENTIAL", "顺序播放", "列表循环" -> {
                PlayerManager.setShuffle(false)
                ensureRepeatMode(QueueRepeatMode.ALL)
            }
            else -> false
        }
    }

    private fun ensureRepeatMode(target: Int): Boolean {
        repeat(3) {
            if (PlayerManager.repeatModeFlow.value == target) return true
            PlayerManager.cycleRepeatMode()
        }
        return PlayerManager.repeatModeFlow.value == target
    }

    private suspend fun favoriteCurrent(context: Context, add: Boolean): Boolean {
        BydVoiceCommandHandler.ensurePlayer(context)
        if (PlayerManager.currentSongFlow.value == null) return false
        if (add) PlayerManager.addCurrentToFavorites() else PlayerManager.removeCurrentFromFavorites()
        return true
    }

    private fun parseTimeSeconds(param: String?): Long? {
        val obj = try {
            if (param.isNullOrBlank()) null else JSONObject(param)
        } catch (error: Throwable) {
            null
        } ?: return null
        if (!obj.has("time")) return null
        return obj.optLong("time").takeIf { it >= 0L }
    }

    private fun parseTimeSecondsOrNull(param: String?): Long? = parseTimeSeconds(param)

    private data class SearchParam(val keyword: String?, val artist: String?)

    private fun parseSearchParam(param: String?): SearchParam {
        if (param.isNullOrBlank()) return SearchParam(null, null)
        return try {
            val obj = JSONObject(param)
            val song = obj.optString("song").trim().takeIf { it.isNotEmpty() }
                ?: obj.optString("keyword").trim().takeIf { it.isNotEmpty() }
                ?: obj.optString("name").trim().takeIf { it.isNotEmpty() }
            val artist = obj.optString("artist").trim().takeIf { it.isNotEmpty() }
                ?: obj.optString("singer").trim().takeIf { it.isNotEmpty() }
            if (song == null && artist == null) {
                val all = mutableListOf<String>()
                collectStringValues(obj, all)
                val joined = all.joinToString(" ").trim().takeIf { it.isNotEmpty() }
                SearchParam(joined, null)
            } else {
                SearchParam(song, artist)
            }
        } catch (error: Throwable) {
            SearchParam(param.trim(), null)
        }
    }

    private fun collectStringValues(value: Any?, out: MutableList<String>) {
        when (value) {
            is String -> if (value.isNotBlank()) out.add(value.trim())
            is JSONObject -> {
                val keys = value.keys()
                while (keys.hasNext()) {
                    collectStringValues(value.opt(keys.next()), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    collectStringValues(value.opt(i), out)
                }
            }
        }
    }

    /** 兼容各版本 DiLink 对播放控制的命名差异 */
    private fun normalizeTransportMethod(raw: String): String? =
        when (raw.trim().lowercase().replace("_", "").replace("-", "")) {
            "play", "resume", "continue", "continueplay", "start" -> "play"
            "pause", "stop" -> "pause"
            "next", "nexttrack", "nextsong" -> "next"
            "previous", "prev", "prevtrack", "prevsong", "previoussong" -> "previous"
            "toggle", "playpause", "toggleplaypause", "togglepause", "playorpause" -> "toggle"
            else -> null
        }

    /** 兼容小迪“播放歌曲/随机播放”下发的 playRandom 命名变体 */
    private fun normalizeRandomMethod(raw: String): Boolean =
        when (raw.trim().lowercase().replace("_", "").replace("-", "")) {
            "playrandom", "randomplay", "playshuffle", "shuffleplay",
            "playmoderandom", "random", "shuffle" -> true
            else -> false
        }

    private fun bringAppToFront(context: Context) {
        try {
            val intent = Intent().apply {
                setClassName(context.packageName, "moe.ouom.neriplayer.activity.AppHostActivity")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            context.startActivity(intent)
        } catch (error: Throwable) {
            Log.w(TAG, "bring app to front failed", error)
        }
    }

    /** 小迪远程调用 IBydMediaListener 的回调桩。 */
    private class BydMediaListenerBinder : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                1 -> {
                    data.enforceInterface(LISTENER_DESCRIPTOR)
                    val callback = data.readStrongBinder()
                    BydMediaBridge.mediaCallback = callback
                    reply?.writeNoException()
                    BydBridgeDebug.log("收到小迪回调通道 callback=${callback != null}")
                    return true
                }
                2, 3, 4 -> {
                    data.enforceInterface(LISTENER_DESCRIPTOR)
                    val method = data.readString().orEmpty()
                    val param = data.readString()
                    reply?.writeNoException()
                    Log.d(TAG, "listener transact code=$code method=$method param=$param")
                    BydMediaBridge.dispatchFromListener(code, method, param)
                    return true
                }
                1598968902 -> {
                    reply?.writeString(LISTENER_DESCRIPTOR)
                    return true
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
        }
    }
}
