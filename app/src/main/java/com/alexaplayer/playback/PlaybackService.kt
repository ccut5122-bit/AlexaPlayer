package com.alexaplayer.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.common.util.BitmapLoader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands as MediaSessionCommands
import androidx.media3.session.SessionResult
import com.alexaplayer.AlexaPlayerApp
import com.alexaplayer.MainActivity
import com.alexaplayer.R
import com.alexaplayer.core.model.AudioFocusBehaviour
import com.alexaplayer.core.util.DispatcherProvider
import com.alexaplayer.util.ErrorLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns playback.
 *
 * The player lives here, not in the UI, which is what makes audio survive the Activity
 * being destroyed, the app being swiped away or the screen turning off. The UI talks to
 * it exclusively through a [androidx.media3.session.MediaController].
 */
@UnstableApi
class PlaybackService : MediaSessionService() {

    private lateinit var player: ExoPlayer
    private lateinit var mediaSession: MediaSession
    private lateinit var audioFocus: AudioFocusController

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + kotlinx.coroutines.Dispatchers.Main.immediate)
    private val dispatchers: DispatcherProvider get() = (application as AlexaPlayerApp).container.dispatchers

    private var positionJob: Job? = null
    private var gapJob: Job? = null
    private var resumeAfterFocusLoss = false
    private var gaplessPlayback = true
    private var notificationEnabled = true
    private val autoFixAttempts = mutableMapOf<Long, Long>()

    /** Exposed for the in-app player so it can resolve titles and favourite state. */
    var container: com.alexaplayer.di.AppContainer? = null
        private set

    override fun onCreate() {
        super.onCreate()
        container = (application as AlexaPlayerApp).container

        player = ExoPlayer.Builder(this)
            // YouTube's CDN validates the request headers the extractor signed the URL
            // with, so playback replays them per-URL via the resolver below.
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    DefaultDataSource.Factory(
                        this,
                        ResolvingDataSource.Factory(
                            DefaultHttpDataSource.Factory(),
                        ) { dataSpec ->
                            val headers = StreamHeaders.of(dataSpec.uri.toString())
                            if (headers.isEmpty()) dataSpec else dataSpec.withRequestHeaders(headers)
                        },
                    ),
                ),
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                // Focus is managed explicitly so the user's pause/duck choice is honoured.
                false,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .build()

        audioFocus = AudioFocusController(
            context = this,
            behaviour = { currentAudioFocusBehaviour },
            callbacks = focusCallbacks,
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivityIntent())
            .setBitmapLoader(bitmapLoader())
            .setCallback(SessionCallback())
            .setId(SESSION_ID)
            .build()

        mediaSession.setCustomLayout(customLayout())

        setMediaNotificationProvider(buildNotificationProvider())

        player.addListener(playerListener)

        observeSettings()
    }

    private val currentAudioFocusBehaviour: AudioFocusBehaviour
        get() = container?.audioFocusBehaviour ?: AudioFocusBehaviour.PAUSE

    private fun observeSettings() {
        serviceScope.launch {
            container?.settingsRepository?.settings?.collect { settings ->
                gaplessPlayback = settings.gaplessPlayback
                if (settings.mediaNotificationEnabled) {
                    if (!notificationEnabled) {
                        // Fresh provider instance resets the foreground state a DETACHed
                        // notification put us in, so the banner comes back live.
                        setMediaNotificationProvider(buildNotificationProvider())
                    }
                } else if (player.isPlaying) {
                    // The user opted out of the media notification: keep the audio but
                    // detach it from the shade.
                    stopForeground(STOP_FOREGROUND_DETACH)
                }
                notificationEnabled = settings.mediaNotificationEnabled
            }
        }
    }

    private fun buildNotificationProvider(): DefaultMediaNotificationProvider =
        DefaultMediaNotificationProvider.Builder(this)
            .setChannelId(NOTIFICATION_CHANNEL_ID)
            .setChannelName(R.string.app_name)
            .setNotificationId(NOTIFICATION_ID)
            .build()
            .apply { setSmallIcon(R.drawable.ic_notification) }


    private val focusCallbacks = object : AudioFocusController.Callbacks {
        override fun onPauseForLoss() {
            resumeAfterFocusLoss = false
            player.pause()
        }

        override fun onPauseForTransientLoss(wasPlaying: Boolean) {
            resumeAfterFocusLoss = wasPlaying && player.isPlaying
            player.pause()
        }

        override fun onDuck(enabled: Boolean) {
            player.volume = if (enabled) DUCK_VOLUME else 1f
        }

        override fun onGain() {
            player.volume = 1f
            if (resumeAfterFocusLoss) {
                resumeAfterFocusLoss = false
                player.play()
            }
        }
    }

    /** With gapless disabled the user gets a deliberate short pause between tracks. */
    private fun scheduleNonGaplessPause() {
        gapJob?.cancel()
        gapJob = serviceScope.launch {
            delay(NON_GAPLESS_PAUSE_MS)
            if (player.isPlaying) {
                player.pause()
                player.play()
            }
        }
    }

    /** Artwork for the media notification, fetched from the stream's thumbnail URL. */
    private fun bitmapLoader(): BitmapLoader =
        DataSourceBitmapLoader.Builder(this)
            .setDataSourceFactory(
                DefaultHttpDataSource.Factory().setUserAgent(STREAM_USER_AGENT),
            )
            .build()

    private fun startPositionUpdates() {
        if (positionJob?.isActive == true) return
        positionJob = serviceScope.launch {
            while (true) {
                persistPosition()
                delay(POSITION_SAVE_INTERVAL_MS)
            }
        }
    }

    private fun persistPosition(forceClear: Boolean = false) {
        val songId = player.getCurrentMediaItem()?.songId() ?: return
        val position = player.currentPosition
        val duration = player.duration
        val library = container?.libraryRepository ?: return
        val finished = forceClear || (duration > 0 && position >= duration - FINISHED_THRESHOLD_MS)
        serviceScope.launch(dispatchers.io) {
            library.savePosition(songId, if (finished) 0L else position)
        }
    }

private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                audioFocus.request()
                startPositionUpdates()
            } else {
                audioFocus.abandon()
                player.volume = 1f
                persistPosition()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                persistPosition(forceClear = true)
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val songId = mediaItem?.songId()
            if (songId != null) {
                serviceScope.launch { container?.libraryRepository?.markPlayed(songId) }
                startPositionUpdates()
            }
            if (!gaplessPlayback && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                scheduleNonGaplessPause()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val item = player.currentMediaItem
            val songId = item?.songId()
            val uri = item?.localConfiguration?.uri?.toString()
            val videoId = songId?.let { StreamIds.of(it) }
            val cause = generateSequence<Throwable>(error) { it.cause }.joinToString(" | ") { t -> "${t::class.java.simpleName}:${t.message.orEmpty()}" }
            ErrorLog.log("playback", "service error code=${error.errorCode} mediaId=$videoId uri=$uri cause=$cause", error)

            // Auto-fix: for expired/bad YouTube stream URLs, re-resolve and retry same item.
            val isSourceIssue = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
            if (isSourceIssue && songId != null && videoId != null && uri?.startsWith("http") == true) {
                val now = System.currentTimeMillis()
                val last = autoFixAttempts[songId] ?: 0L
                if (now - last > 30_000L) {
                    autoFixAttempts[songId] = now
                    val index = player.currentMediaItemIndex
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val playWhenReady = player.playWhenReady
                    serviceScope.launch {
                        runCatching {
                            val bridge = container?.youtubeBridge ?: return@runCatching
                            val failedClient = clientCodeFromStreamUrl(uri)
                            val stream = bridge.resolveRetry(videoId, 1080, failedClient)
                            val fresh = bridge.toSong(stream).toMediaItem()
                            withContext(kotlinx.coroutines.Dispatchers.Main) {
                                if (player.currentMediaItem?.songId() == songId) {
                                    player.replaceMediaItem(index, fresh)
                                    player.prepare()
                                    player.seekTo(index, pos)
                                    player.playWhenReady = playWhenReady
                                    ErrorLog.log("playback", "auto-fixed stream for $videoId (client=$failedClient)")
                                }
                            }
                        }.onFailure {
                            ErrorLog.log("playback", "auto-fix failed for $videoId", it)
                        }
                    }
                    return
                }
            }

            // Keep the queue intact: skip to the next item so a broken file does not
            // stop the whole session, and let the UI report it from the error flow.
            val hasNext = player.hasNextMediaItem()
            if (hasNext && player.mediaItemCount > 1) {
                player.seekToNextMediaItem()
                player.prepare()
            }
        }
    }

private inner class SessionCallback : MediaSession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session).build()


    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away should not stop music that is still playing, but it must
        // not leave an idle service behind either.
        if (!player.isPlaying) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        persistPosition()
        positionJob?.cancel()
        gapJob?.cancel()
        audioFocus.abandon()
        player.removeListener(playerListener)
        mediaSession.release()
        player.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun sessionActivityIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun customLayout(): List<CommandButton> = listOf(
        CommandButton.Builder()
            .setDisplayName(getString(R.string.action_close))
            .setIconResId(R.drawable.ic_notification_stop)
            .setPlayerCommand(Player.COMMAND_STOP)
            .build(),
    )

    companion object {
        const val SESSION_ID = "AlexaPlayerSession"
        const val NOTIFICATION_CHANNEL_ID = "alexa_playback"
        const val NOTIFICATION_ID = 4711

        private const val SEEK_INCREMENT_MS = 10_000L

        /**
         * Must match the header [com.alexaplayer.data.youtube.YoutubeBridge] resolved with:
         * YouTube's CDN answers a different client than the one that asked for the stream
         * with 403.
         */
        private const val STREAM_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0 Mobile Safari/537.36"
        private const val POSITION_SAVE_INTERVAL_MS = 5_000L
        private const val FINISHED_THRESHOLD_MS = 3_000L
        private const val NON_GAPLESS_PAUSE_MS = 450L
        private const val DUCK_VOLUME = 0.25f

        private fun clientCodeFromStreamUrl(uri: String?): String {
            if (uri.isNullOrBlank()) return ""
            return runCatching {
                val query = android.net.Uri.parse(uri).getQueryParameter("c") ?: return ""
                query
            }.getOrDefault("")
        }
    }
}
