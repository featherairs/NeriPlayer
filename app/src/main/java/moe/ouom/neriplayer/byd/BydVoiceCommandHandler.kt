package moe.ouom.neriplayer.byd

import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.ouom.neriplayer.core.di.AppContainer
import moe.ouom.neriplayer.core.player.PlayerManager
import moe.ouom.neriplayer.core.player.service.AudioPlayerService
import moe.ouom.neriplayer.core.startup.player.PlayerPreloadedInitializer
import moe.ouom.neriplayer.data.local.playlist.LocalPlaylistRepository
import moe.ouom.neriplayer.data.local.playlist.system.FavoritesPlaylist
import moe.ouom.neriplayer.data.model.SongItem
import moe.ouom.neriplayer.ui.viewmodel.tab.NeteaseExploreSearchType
import moe.ouom.neriplayer.ui.viewmodel.tab.parseNeteaseHomeSongs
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
    private const val RANDOM_RECOMMEND_LIMIT = 30

    suspend fun dispatch(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val extras = intent.extras
        val rawExtras = extras?.let { b -> b.keySet().joinToString { key -> "$key=${b.get(key)}" } }.orEmpty()
        BydBridgeDebug.record("dispatch action=$action extras=${rawExtras.take(200)}")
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
        val word = rawKeyword?.takeIf { it.isNotBlank() } ?: rawTags
        searchAndPlay(context, word, rawArtist)
    }

    /**
     * 按 歌名/关键词 + 歌手 搜索并开始播放。
     * 供旧 AUTOVOICE_* 广播与官方 AUTOVOICE_COMMON_* 协议共用。
     */
    internal suspend fun searchAndPlay(
        context: Context,
        rawWord: String?,
        rawArtist: String?
    ): Boolean {
        val artist = rawArtist?.trim()?.takeIf { it.isNotEmpty() }
        val word = rawWord?.trim()?.takeIf { it.isNotEmpty() }
            ?.let(::stripPlayPrefix)
            ?.let(::stripPlaySuffix)
            ?.takeIf { it.isNotEmpty() }
        if (word == null && artist == null) {
            Log.w(TAG, "voice search empty query")
            return false
        }

        val queries = buildList {
            add(listOfNotNull(word, artist).joinToString(" ").trim())
            if (artist != null) add(artist)
            if (word != null && word != artist) add(word)
        }.filter { it.isNotEmpty() }.distinct()
        BydBridgeDebug.record("searchAndPlay word=${word.orEmpty()} artist=${artist.orEmpty()} queries=$queries")

        var songs = emptyList<SongItem>()
        var usedQuery = queries.firstOrNull().orEmpty()
        for (query in queries) {
            val found = searchNeteaseSongs(query)
            if (found.isNotEmpty()) {
                songs = found
                usedQuery = query
                break
            }
        }
        if (songs.isEmpty()) {
            Log.w(TAG, "voice search no result: queries=$queries")
            BydBridgeDebug.record("search no result queries=$queries")
            return false
        }

        val ranked = rankExploreSongSearchResults(word ?: artist ?: usedQuery, songs)
            .take(MAX_QUEUE_SIZE)
        if (ranked.isEmpty()) {
            BydBridgeDebug.record("search ranked empty query=$usedQuery")
            return false
        }
        ensurePlayer(context)
        Log.d(TAG, "voice search play ${ranked.size} songs for query=$usedQuery top=${ranked.firstOrNull()?.name}")
        BydBridgeDebug.record("play query=$usedQuery count=${ranked.size} top=${ranked.firstOrNull()?.name}")
        PlayerManager.playPlaylist(ranked, 0)
        startPlaybackService(context)
        return true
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

    /**
     * 「播放歌曲 / 随机播放」：
     * 优先取「我喜欢的音乐」歌单，随机打乱后整张列表从随机顺序开始播完；
     * 喜欢歌单为空或读不到时，改从推荐曲库（登录态每日推荐 → 匿名推荐新歌）打乱后整张播放。
     */
    internal suspend fun handleRandom(context: Context): Boolean {
        ensurePlayer(context)

        val favoriteSongs = loadFavoriteSongs(context)
        BydBridgeDebug.record("playRandom source=favorite count=${favoriteSongs.size}")
        if (favoriteSongs.isNotEmpty()) {
            val shuffled = favoriteSongs.shuffled()
            val first = shuffled.first()
            Log.d(TAG, "voice random favorites: count=${shuffled.size} first=${first.name}/${first.artist}")
            BydBridgeDebug.record("playRandom shuffle=favorite count=${shuffled.size} first=${first.name}/${first.artist}")
            playRandomList(context, shuffled)
            return true
        }

        val recommendSongs = loadRecommendSongs()
        BydBridgeDebug.record("playRandom source=recommend count=${recommendSongs.size}")
        if (recommendSongs.isNotEmpty()) {
            val shuffled = recommendSongs.shuffled()
            val first = shuffled.first()
            Log.d(TAG, "voice random recommend: count=${shuffled.size} first=${first.name}/${first.artist}")
            BydBridgeDebug.record("playRandom shuffle=recommend count=${shuffled.size} first=${first.name}/${first.artist}")
            playRandomList(context, shuffled)
            return true
        }
        return false
    }

    private fun playRandomList(context: Context, shuffledSongs: List<SongItem>) {
        PlayerManager.playPlaylist(shuffledSongs, 0)
        startPlaybackService(context)
    }

    private fun loadFavoriteSongs(context: Context): List<SongItem> {
        return runCatching {
            val appContext = context.applicationContext ?: context
            val playlists = LocalPlaylistRepository.getInstance(appContext).playlists.value
            FavoritesPlaylist.firstOrNull(playlists, appContext)?.songs.orEmpty()
        }.onFailure { Log.w(TAG, "load favorite songs failed", it) }
            .getOrDefault(emptyList())
    }

    private suspend fun loadRecommendSongs(): List<SongItem> {
        val client = AppContainer.neteaseClient
        // 已登录：优先网易云「每日推荐」；未登录或失败时退回匿名「推荐新歌」
        if (runCatching { client.hasLogin() }.getOrDefault(false)) {
            val daily = runCatching {
                val raw = withContext(Dispatchers.IO) {
                    client.getDailyRecommendedSongs(afresh = true)
                }
                parseNeteaseHomeSongs(raw)
            }.onFailure { Log.w(TAG, "daily recommend songs failed", it) }
                .getOrDefault(emptyList())
            if (daily.isNotEmpty()) return daily
        }
        return runCatching {
            val raw = withContext(Dispatchers.IO) {
                client.getPersonalizedNewSongs(
                    limit = RANDOM_RECOMMEND_LIMIT,
                    usePersistedCookies = false
                )
            }
            parseNeteaseHomeSongs(raw)
        }.onFailure { Log.w(TAG, "personalized new songs failed", it) }
            .getOrDefault(emptyList())
    }

    internal suspend fun handleContinue(context: Context): Boolean {
        ensurePlayer(context)
        if (!PlayerManager.hasItems()) {
            Log.d(TAG, "no queue restored yet, ignore continue")
            return false
        }
        PlayerManager.play()
        startPlaybackService(context)
        return true
    }

    internal suspend fun handleTransport(context: Context, command: String): Boolean {
        ensurePlayer(context)
        val before = "init=${PlayerManager.isPlayerInitialized()} hasItems=${PlayerManager.hasItems()} playing=${PlayerManager.isPlayingFlow.value}"
        val result = when (command) {
            "play", "resume", "continue" -> {
                if (!PlayerManager.hasItems()) false
                else {
                    PlayerManager.play()
                    startPlaybackService(context)
                    true
                }
            }
            "pause" -> {
                PlayerManager.pause()
                true
            }
            "toggle" -> {
                if (!PlayerManager.hasItems()) false
                else {
                    PlayerManager.togglePlayPause()
                    startPlaybackService(context)
                    true
                }
            }
            "next" -> {
                if (!PlayerManager.hasItems()) false
                else {
                    PlayerManager.next()
                    true
                }
            }
            "previous" -> {
                if (!PlayerManager.hasItems()) false
                else {
                    PlayerManager.previous()
                    true
                }
            }
            else -> false
        }
        BydBridgeDebug.record("transport $command -> ok=$result $before afterPlaying=${PlayerManager.isPlayingFlow.value} hasItems=${PlayerManager.hasItems()}")
        return result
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

    internal suspend fun ensurePlayer(context: Context) {
        if (PlayerManager.isPlayerInitialized()) return
        val app = context.applicationContext as? Application ?: return
        // 与 App 启动路径一致：在 IO 上预读设置与上次播放快照，再把内存态交给 PlayerManager
        try {
            PlayerPreloadedInitializer(app).initialize()
        } catch (error: Throwable) {
            Log.w(TAG, "player initialize failed", error)
        }
    }

    internal fun startPlaybackService(context: Context) {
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

    /** 去掉“周杰伦的歌/歌曲/音乐”这类口语后缀，避免按歌手搜索时搜不到 */
    private fun stripPlaySuffix(raw: String): String {
        val text = raw.trim()
        val suffixes = listOf("的歌曲", "的音乐", "的歌")
        suffixes.forEach { suffix ->
            if (text.endsWith(suffix) && text.length > suffix.length + 1) {
                return text.removeSuffix(suffix).trim()
            }
        }
        return text
    }
}
