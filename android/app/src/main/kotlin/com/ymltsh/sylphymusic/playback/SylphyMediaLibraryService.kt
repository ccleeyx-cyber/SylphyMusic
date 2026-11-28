package com.ymltsh.sylphymusic.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import com.google.common.collect.ImmutableList
import androidx.media3.session.*
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.ymltsh.sylphymusic.MainActivity
import com.ymltsh.sylphymusic.SylphyApplication
import com.ymltsh.sylphymusic.R
import org.json.JSONObject

@UnstableApi
class SylphyMediaLibraryService : MediaLibraryService() {
    private lateinit var player: MpvMedia3Player
    private var session: MediaLibrarySession? = null
    private var lastNotificationState: Pair<Boolean, Boolean>? = null
    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this)
            .setChannelId("music.sylphy.playback").setChannelName(R.string.app_name).build()
            .apply { setSmallIcon(R.drawable.ic_stat_sylphy) })
        player = MpvMedia3Player(application as SylphyApplication).also { native ->
            native.trace("media_service_created")
            native.onFocusPending = { intent ->
                // A second skip/seek while already buffering may not trigger
                // another notification event. Existing Media3 foreground
                // ownership still permits the new intent's focus request.
                if (isPlaybackOngoing) android.os.Handler(mainLooper).post {
                    if (isPlaybackOngoing) native.foregroundReady(intent)
                }
            }
        }
        val activity = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaLibrarySession.Builder(this, player, object : MediaLibrarySession.Callback {
            override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo,
                                         mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
                // Queue identities resolve locally; browsed library identities
                // are answered by the Dart catalog. URLs/credentials never
                // enter this path — playback still resolves through Dart.
                val known = player.libraryItems().associateBy { it.mediaId }
                val app = application as SylphyApplication
                val futures = mediaItems.map { item ->
                    known[item.mediaId]?.let { Futures.immediateFuture(it) }
                        ?: trackItem(app, item.mediaId)
                }
                return Futures.allAsList(futures)
            }
            override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                          params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
                Futures.immediateFuture(LibraryResult.ofItem(MediaItem.Builder().setMediaId("root")
                    .setMediaMetadata(MediaMetadata.Builder().setTitle("风灵音乐").setIsBrowsable(true).setIsPlayable(false).build()).build(), params))
            override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                       parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                if (page < 0) return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
                if (parentId == "sylphy.queue") {
                    // Legacy queue-only root kept for older controllers.
                    val size = if (pageSize <= 0) 200 else pageSize
                    val entries = player.libraryItems()
                    val start = (page.toLong() * size).coerceAtMost(entries.size.toLong()).toInt()
                    return Futures.immediateFuture(LibraryResult.ofItemList(entries.subList(start, (start.toLong() + size).coerceAtMost(entries.size.toLong()).toInt()), params))
                }
                val size = if (pageSize <= 0) 200 else pageSize.coerceAtMost(250)
                val result = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                try {
                    (application as SylphyApplication).browseLibrary(parentId, page * size, size) { data ->
                        try {
                            if (data == null) {
                                result.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                                return@browseLibrary
                            }
                            val items = data.optJSONArray("items") ?: org.json.JSONArray()
                            val mapped = (0 until items.length()).map { browseItem(items.getJSONObject(it)) }
                            result.set(LibraryResult.ofItemList(ImmutableList.copyOf(mapped), params))
                        } catch (_: Exception) {
                            result.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                        }
                    }
                } catch (_: Exception) {
                    result.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                }
                return result
            }
            override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                   mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
                player.libraryItems().firstOrNull { it.mediaId == mediaId }?.let {
                    return Futures.immediateFuture(LibraryResult.ofItem(it, null))
                }
                val result = SettableFuture.create<LibraryResult<MediaItem>>()
                val app = application as SylphyApplication
                Futures.addCallback(trackItem(app, mediaId), object : com.google.common.util.concurrent.FutureCallback<MediaItem> {
                    override fun onSuccess(item: MediaItem?) {
                        result.set(if (item == null) LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE) else LibraryResult.ofItem(item, null))
                    }
                    override fun onFailure(t: Throwable) { result.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)) }
                }, ContextCompat.getMainExecutor(this@SylphyMediaLibraryService))
                return result
            }
            override fun onConnectAsync(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.ConnectionResult> {
                // Media3 1.11's deprecated Callback.onConnect returns an EMPTY
                // sentinel, not the default controller permissions. Copying it
                // strips GET_TIMELINE, PLAY_PAUSE, SEEK and all other commands
                // from both Flutter and Media3's own notification controller.
                // External media browsers (Android Auto / CarWith) get the
                // standard session + library commands so they can browse and
                // play; the private sylphy.control command stays own-package.
                val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                if (controller.packageName == packageName) {
                    commands.add(SessionCommand("sylphy.control", Bundle.EMPTY))
                }
                val accepted = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                    .setAvailableSessionCommands(commands.build())
                    .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                return Futures.immediateFuture(accepted.build())
            }
            override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                                         command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                if (controller.packageName != packageName || command.customAction != "sylphy.control")
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_PERMISSION_DENIED))
                return try {
                    val action = args.getString("action") ?: "snapshot"
                    val data = JSONObject(args.getString("data") ?: "{}")
                    fun response() = SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply {
                        putString("snapshot", player.snapshotJson(data.optLong("revision", -1)))
                    })
                    if (action == "seek") {
                        if (!player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE))
                        player.seekTo(data.getLong("position"))
                        val executor = ContextCompat.getMainExecutor(this@SylphyMediaLibraryService)
                        return Futures.catching(
                            Futures.transform(player.awaitSeek(), { response() }, executor),
                            Exception::class.java,
                            { SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE) }, executor)
                    }
                    if (action == "wake") {
                        player.wakeNotification()
                        // Entering the app is an explicit external refresh;
                        // paused playback stays paused and has no focus request.
                        triggerNotificationUpdate()
                    }
                    else if (action == "shutdown") { player.stop(); stopSelf() }
                    else if (action != "snapshot") player.custom(action, data)
                    Futures.immediateFuture(response())
                } catch (_: Exception) { Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE)) }
            }
        }).setSessionActivity(activity).build()
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session
    private fun browseItem(json: org.json.JSONObject): MediaItem {
        val browsable = json.optBoolean("browsable")
        val metadata = MediaMetadata.Builder()
            .setTitle(json.optString("title"))
            .setSubtitle(json.optString("subtitle").takeIf { it.isNotEmpty() })
            .setIsBrowsable(browsable)
            .setIsPlayable(json.optBoolean("playable"))
            .build()
        return MediaItem.Builder().setMediaId(json.getString("id")).setMediaMetadata(metadata).build()
    }
    /** Resolves a library identity to a playable MediaItem via the Dart catalog. */
    private fun trackItem(app: SylphyApplication, mediaId: String): ListenableFuture<MediaItem> {
        val result = SettableFuture.create<MediaItem>()
        try {
            app.trackInfo(mediaId) { info ->
                try {
                    if (info == null) {
                        result.setException(IllegalArgumentException("Unknown media identity"))
                        return@trackInfo
                    }
                    result.set(MediaItem.Builder().setMediaId(info.optString("key", mediaId))
                        .setMediaMetadata(MediaMetadata.Builder()
                            .setTitle(info.optString("title"))
                            .setArtist(info.optString("artist"))
                            .setAlbumTitle(info.optString("album"))
                            .setIsPlayable(true).setIsBrowsable(false).build())
                        .build())
                } catch (e: Exception) { result.setException(e) }
            }
        } catch (e: Exception) { result.setException(e) }
        return result
    }
    @Suppress("DEPRECATION")
    private fun observeOwnForeground(): String = try {
        val services = getSystemService(android.app.ActivityManager::class.java).getRunningServices(32)
        val own = services.firstOrNull { it.service.className == SylphyMediaLibraryService::class.java.name }
        if (own == null) "unknown" else if (own.foreground) "yes" else "no"
    } catch (_: Exception) { "unknown" }

    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void> {
        val intent = if (startInForegroundRequired) player.pendingFocusIntent else null
        val state = startInForegroundRequired to isPlaybackOngoing
        val audit = state != lastNotificationState || intent != null
        lastNotificationState = state
        if (audit) player.trace("media3_notification_requested", org.json.JSONObject()
            .put("fgs_requested", startInForegroundRequired).put("playing", isPlaybackOngoing))
        val updated = try {
            super.onUpdateNotificationAsync(session, startInForegroundRequired)
        } catch (error: Exception) {
            player.trace("media3_notification_failed")
            throw error
        }
        updated.addListener({
            try {
                updated.get()
                // Future completion means the Media3 request completed, NOT OS FGS confirmation.
                if (audit) {
                    player.trace("media3_notification_completed", org.json.JSONObject()
                        .put("fgs_requested", startInForegroundRequired).put("playing", isPlaybackOngoing))
                    player.trace("media3_fgs_observed", org.json.JSONObject().put("os_fgs", observeOwnForeground()))
                }
                if (intent != null && isPlaybackOngoing)
                    player.pendingFocusIntent?.let { player.foregroundReady(it) }
            } catch (_: Exception) {
                player.trace("media3_notification_failed")
                if (intent != null) player.foregroundFailed(intent)
            }
        }, ContextCompat.getMainExecutor(this))
        return updated
    }
    override fun onDestroy() {
        player.trace("media_service_destroyed")
        session?.release(); session = null
        player.release()
        super.onDestroy()
    }
}
