package moe.ouom.neriplayer.byd

import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.ouom.neriplayer.core.player.PlayerManager
import moe.ouom.neriplayer.core.player.service.AudioPlayerService
import moe.ouom.neriplayer.core.startup.player.PlayerPreloadedInitializer
import moe.ouom.neriplayer.data.model.SongItem
import moe.ouom.neriplayer.ui.viewmodel.tab.NeteaseExploreSearchType
import moe.ouom.neriplayer.ui.viewmodel.tab.parseNeteaseSearchResults
import moe.ouom.neriplayer.ui.viewmodel.tab.rankExploreSongSearchResults
import moe.ouom.neriplayer.ui.viewmodel.tab.searchSongItems

/**
 * 比亚迪小迪语音指令处理。
 *
 * 小迪把媒体类指令以广播（AUTOVOICE_*）形式发给白名单包名，搜索槽位字段命名是 BYD 自己的
 * EXTRA_* 形式，且实际槽位不可靠（歌手、歌名、分类词可能落在任意槽里），因此按组合兜底解析。
 */
internal object BydVoiceCommandHandler {
    private const val TAG = "NeriBydVoice"

    const val ACTION_BYD_SEARCH = "com.byd.action.AUTOVOICE_SEARCH"
    const val ACTION_BYD_SEARCH_PLUS = "com.byd.action.AUTOVOICE_SEARCH_PLUS"
    const val ACTION_BYD_PLAY_RANDOM = "com.byd.action.AUTOVOICE_PLAY_RANDOM"
    const val ACTION_BYD_PLAY_FAVORITE = "com.byd.action.AUTOVOICE_PLAY_FAVORITE"
    const val ACTION_BYD_PLAY_LATELY = "com.byd.action.AUTOVOICE_PLAY_LATELY"
    const val ACTION_BYD_PLAY_DOWNLOAD = "com.byd.action.AUTOVOICE_PLAY_DOWNLOAD"
    const val ACTION_BYD_RECOMMEND = "com.byd.action.AUTOVOICE_RECOMMEND"
    const val ACTION_BYD_JUMP_TO = "com.byd.action.AUTOVOICE_JUMP_TO"

    const val ACTION_BYD_PLAY = "com.byd.action.AUTOVOICE_PLAY"
    const val ACTION_BYD_PAUSE = "com.byd.action.AUTOVOICE_PAUSE"
    const val ACTION_BYD_RESUME = "com.byd.action.AUTOVOICE_RESUME"
    const val ACTION_BYD_NEXT = "com.byd.action.AUTOVOICE_NEXT"
    const val ACTION_BYD_PREVIOUS = "com.byd.action.AUTOVOICE_PREVIOUS"
    const val ACTION_BYD_STOP = "com.byd.action.AUTOVOICE_STOP"
    const val ACTION_BYD_PLAY_PAUSE = "com.byd.action.AUTOVOICE_PLAY_PAUSE"

    const val ACTION_MEDIA_BUTTON = "android.intent.action.MEDIA_BUTTON"
    const val ACTION_KUWO_MEDIA_BUTTON = "cn.kuwo.kwmusicauto.action.MEDIA_BUTTON"

    private const val EXTRA_BYD_KEYWORDS = "EXTRA_KEYWORDS_SEARCH"
    private const val EXTRA_BYD_ARTIST = "EXTRA_ARTIST_SEARCH"
    private const val EXTRA_BYD_TAGS = "EXTRA_PROGRAM_TAGS"

    private const val MAX_QUEUE_SIZE = 20

    suspend fun dispatch(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val extras = intent.extras
        Log.d(
            TAG,
            "voice action=$action extras=${extras?.keySet()?.joinToString { key -> "$key=${extras.get(key)}" }}"
        )
        when (action) {
            ACTION_BYD_SEARCH, ACTION_BYD_SEARCH_PLUS -> {
                val keyword = extras?.getString(EXTRA_BYD_KEYWORDS) ?: extras?.getString("KEYWORDS")
                val artist = extras?.getString(EXTRA_BYD_ARTIST) ?: extras?.getString("ARTIST")
                val tags = extras?.getString(EXTRA_BYD_TAGS) ?: extras?.getString("PROGRAM_TAGS")
                handleVoiceSearch(context, keyword, artist, tags)
            }

            ACTION_BYD_PLAY_RANDOM -> handleRandom(context)

            ACTION_BYD_PLAY_FAVORITE,
            ACTION_BYD_PLAY_LATELY,
            ACTION_BYD_PLAY_DOWNLOAD,
            ACTION_BYD_RECOMMEND,
            ACTION_BYD_JUMP_TO -> handleContinue(context)

            ACTION_BYD_PLAY, ACTION_BYD_RESUME -> handleTransport(context, "play")
            ACTION_BYD_PAUSE, ACTION_BYD_STOP -> handleTransport(context, "pause")
            ACTION_BYD_PLAY_PAUSE -> handleTransport(context, "toggle")
            ACTION_BYD_NEXT -> handleTransport(context, "next")
            ACTION_BYD_PREVIOUS -> handleTransport(context, "previous")

            ACTION_MEDIA_BUTTON, ACTION_KUWO_MEDIA_BUTTON -> handleMediaButton(context, intent)

            else -> Log.d(TAG, "ignored action=$action")
        }
    }

    private suspend fun handleVoiceSearch(
        context: Context,
        rawKeyword: String?,
        rawArtist: String?,
        rawTags: String?
    ) {
        val artist = rawArtist?.trim()?.takeIf { it.isNotEmpty() }
        val word = (rawKeyword?.takeIf { it.isNotBlank() } ?: rawTags)
            ?.let(::stripPlayPrefix)
            ?.takeIf { it.isNotEmpty() }
        if (word == null && artist == null) {
            handleContinue(context)
            return
        }

        val query = listOfNotNull(artist, word).joinToString(" ").trim()
        var songs = searchNeteaseSongs(query)
        // 歌手 + 歌名组合没搜到，退化为按歌手搜索
        if (songs.isEmpty() && artist != null && word != null) {
            songs = searchNeteaseSongs(artist)
        }
        if (songs.isEmpty() && word != null && word != artist) {
            songs = searchNeteaseSongs(word)
        }
        if (songs.isEmpty()) {
            Log.w(TAG, "voice search no result: query=$query")
            handleContinue(context)
            return
        }

        val ranked = rankExploreSongSearchResults(word ?: artist ?: query, songs)
            .take(MAX_QUEUE_SIZE)
        ensurePlayer(context)
        Log.d(TAG, "voice search play ${ranked.size} songs for query=$query top=${ranked.firstOrNull()?.name}")
        PlayerManager.playPlaylist(ranked, 0)
        startPlaybackService(context)
    }

    private suspend fun searchNeteaseSongs(query: String): List<SongItem> {
        if (query.isBlank()) return emptyList()
        return try {
            val raw = withContext(Dispatchers.IO) {
                PlayerManager.neteaseClient.searchSongsCancellable(
                    keyword = query,
                    limit = 12,
                    offset = 0,
                    type = 1,
                    usePersistedCookies = true
                )
            }
            val parsed = parseNeteaseSearchResults(raw, NeteaseExploreSearchType.SONG)
            searchSongItems(parsed.items)
        } catch (error: Throwable) {
            Log.w(TAG, "netease search failed: query=$query", error)
            emptyList()
        }
    }

    private suspend fun handleRandom(context: Context) {
        ensurePlayer(context)
        if (!PlayerManager.hasItems()) return
        PlayerManager.setShuffle(true)
        PlayerManager.play()
        startPlaybackService(context)
    }

    private suspend fun handleContinue(context: Context) {
        ensurePlayer(context)
        if (!PlayerManager.hasItems()) {
            Log.d(TAG, "no queue restored yet, ignore continue")
            return
        }
        PlayerManager.play()
        startPlaybackService(context)
    }

    private suspend fun handleTransport(context: Context, command: String) {
        ensurePlayer(context)
        when (command) {
            "play" -> {
                if (!PlayerManager.hasItems()) return
                PlayerManager.play()
                startPlaybackService(context)
            }
            "pause" -> PlayerManager.pause()
            "toggle" -> {
                PlayerManager.togglePlayPause()
                startPlaybackService(context)
            }
            "next" -> PlayerManager.next()
            "previous" -> PlayerManager.previous()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun handleMediaButton(context: Context, intent: Intent) {
        val keyEvent: KeyEvent? = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        if (keyEvent == null || keyEvent.action != KeyEvent.ACTION_DOWN) return
        val command = when (keyEvent.keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> "next"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "previous"
            KeyEvent.KEYCODE_MEDIA_PLAY -> "play"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause"
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "toggle"
            KeyEvent.KEYCODE_MEDIA_STOP -> "pause"
            else -> null
        } ?: return
        handleTransport(context, command)
    }

    private suspend fun ensurePlayer(context: Context) {
        if (PlayerManager.isPlayerInitialized()) return
        val app = context.applicationContext as? Application ?: return
        // 与 App 启动路径一致：在 IO 上预读设置与上次播放快照，再把内存态交给 PlayerManager
        try {
            PlayerPreloadedInitializer(app).initialize()
        } catch (error: Throwable) {
            Log.w(TAG, "player initialize failed", error)
        }
    }

    private fun startPlaybackService(context: Context) {
        runCatching {
            AudioPlayerService.startSyncService(
                context = context.applicationContext ?: context,
                source = "byd_voice",
                forceForeground = true
            )
        }.onFailure { Log.w(TAG, "start playback service failed", it) }
    }

    /** 去掉“播放/来一首/放一首”等口语前缀，只保留歌名 */
    private fun stripPlayPrefix(raw: String): String {
        val text = raw.trim()
        val prefixes = listOf(
            "播放一下", "给我播放", "我想听", "来一首", "来首", "放一首", "放首", "播放", "听听", "来听", "想听", "放"
        )
        prefixes.forEach { prefix ->
            if (text.startsWith(prefix) && text.length > prefix.length) {
                return text.substring(prefix.length).trim()
            }
        }
        val enPrefixes = listOf("play ", "play:", "song ", "search ")
        val lower = text.lowercase()
        enPrefixes.forEach { prefix ->
            if (lower.startsWith(prefix) && text.length > prefix.length) {
                return text.substring(prefix.length).trim()
            }
        }
        return text
    }
}
