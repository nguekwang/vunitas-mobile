package dev.nguekwang.vnitas.ui.video

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.nguekwang.vnitas.AppContainer
import dev.nguekwang.vnitas.core.ErrorText
import dev.nguekwang.vnitas.core.MediaKind
import dev.nguekwang.vnitas.core.UserError
import dev.nguekwang.vnitas.data.db.MediaFile
import dev.nguekwang.vnitas.ui.common.Viewer
import dev.nguekwang.vnitas.playback.MediaItems
import dev.nguekwang.vnitas.playback.ScreenPlayback
import dev.nguekwang.vnitas.ui.NowPlaying
import dev.nguekwang.vnitas.ui.nowPlaying
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The video being watched (owner, 2027-01-02). Its player belongs to the app and not to the
 * player screen, so a video whose screen is left (swiped down or by going back) plays on, docked
 * in the bar above the tabs like the music; a tap on the bar opens the screen again on the same
 * player. The bar is one for music and video: it shows the one played last, so music that starts
 * ends the video ([close]). Streams from B2 with Range requests through the shared
 * media cache. Main thread only.
 */
@UnstableApi
class VideoDock(private val context: Context, private val c: AppContainer) {
    var player: ExoPlayer? = null
        private set
    private var playback: ScreenPlayback? = null
    private var path: String? = null
    private var load: Job? = null
    private var ticker: Job? = null
    private val scope = MainScope()

    var error by mutableStateOf<String?>(null)
        private set
    var title by mutableStateOf("")
        private set
    var speed by mutableStateOf(1.0f)
        private set

    /** The videos of the list by path, and the one being watched. */
    private var files: Map<String, MediaFile> = emptyMap()
    var current by mutableStateOf<MediaFile?>(null)
        private set

    /** Waiting for the list or for the next part of the video. */
    var waiting by mutableStateOf(false)
        private set

    private val _now = MutableStateFlow<NowPlaying?>(null)

    /** What the bar shows of the video; null while there is none. */
    val now: StateFlow<NowPlaying?> = _now.asStateFlow()
    private val _docked = MutableStateFlow(false)

    /** True while the video goes on without its screen. */
    val docked: StateFlow<Boolean> = _docked.asStateFlow()

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            _now.value = nowPlaying(player).takeIf { it.mediaId != null }
        }

        // The speed set here is also the speed the next video starts at (owner, 2026-12-31: set in the player, not in temperatio).
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            speed = playbackParameters.speed
            c.appScope.launch { c.settings.setVideoSpeed(playbackParameters.speed) }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // Paused from the notification or by another app, maybe with the screen not in front.
            if (!isPlaying) savePosition()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            waiting = playbackState == Player.STATE_BUFFERING
        }

        override fun onPlayerError(e: PlaybackException) {
            savePosition()
            error = ErrorText.of(e)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            title = mediaItem?.mediaMetadata?.title?.toString() ?: ""
            current = files[mediaItem?.mediaId]
            error = null
            mediaItem?.let { c.appScope.launch { c.repository.recordPlay(it.mediaId) } }
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION || reason == Player.DISCONTINUITY_REASON_SEEK) {
                oldPosition.mediaItem?.let { item ->
                    if (oldPosition.mediaItemIndex != newPosition.mediaItemIndex) {
                        c.appScope.launch { c.repository.savePosition(item.mediaId, oldPosition.positionMs, 0) }
                    }
                }
            }
        }
    }

    /**
     * Plays the video at [path] with the videos around it of the list it was opened from
     * ([queryId], [index]: [Viewer.list], the same as for a photo). The video already open goes on as it is.
     */
    fun open(path: String, queryId: Int = 0, index: Int = -1) {
        if (player != null && path == this.path) return
        savePosition()
        val p = player ?: AppPlayer.build(context, DefaultMediaSourceFactory(c.mediaDataSourceFactory)).also(::host)
        this.path = path
        error = null
        waiting = true
        load?.cancel()
        load = scope.launch {
            try {
                val file = c.repository.get(path) ?: throw UserError("File not found. Refresh the list")
                val (query, at) = Viewer.list(c, queryId, index, path, MediaKind.VIDEO)
                val from = (at - 200).coerceAtLeast(0)
                val window = c.repository.list(query.copy(limit = from + 400)).drop(from).take(400)
                    .takeIf { list -> list.any { it.path == path } } ?: listOf(file)
                files = window.associateBy { it.path }
                val items = window.map { MediaItems.playable(c, it, withSubtitles = true) }
                val pos = c.repository.position(path)
                p.setMediaItems(items, window.indexOfFirst { it.path == path }, pos)
                speed = c.settings.current().videoSpeed
                p.setPlaybackSpeed(speed)
                p.prepare()
                p.play()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                waiting = false
                error = ErrorText.of(e)
            }
        }
    }

    private fun host(p: ExoPlayer) {
        player = p
        playback = ScreenPlayback(context, p, VideoPlayerActivity::class.java)
        p.addListener(listener)
        ticker = scope.launch {
            while (isActive) {
                delay(5000)
                if (p.isPlaying) savePosition()
            }
        }
    }

    fun retry() {
        val p = player ?: return
        error = null
        p.prepare()
        p.play()
    }

    /** After the file menu: a video that was renamed, moved or deleted leaves the list and the next one plays; the last one ends ([onEmpty]). */
    fun dropIfGone(onEmpty: () -> Unit) {
        val p = player ?: return
        val id = p.currentMediaItem?.mediaId ?: return
        scope.launch {
            if (c.repository.get(id) != null || player !== p || p.currentMediaItem?.mediaId != id) return@launch
            if (p.mediaItemCount > 1) return@launch p.removeMediaItem(p.currentMediaItemIndex)
            close()
            onEmpty()
        }
    }

    /** The screen went away with the video left on: it plays on in the bar. A video that never loaded ends. */
    fun lower() {
        if (_now.value == null) close() else _docked.value = true
    }

    /** The screen is in front again. */
    fun raise() {
        _docked.value = false
    }

    fun savePosition() {
        val p = player ?: return
        val item = p.currentMediaItem ?: return
        val pos = p.currentPosition
        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: 0
        c.appScope.launch { c.repository.savePosition(item.mediaId, pos, dur) }
    }

    /** Ends the video: its place is kept, the player released and the bar left to the music. */
    fun close() {
        val p = player ?: return
        load?.cancel()
        ticker?.cancel()
        savePosition()
        p.removeListener(listener)
        playback?.close()
        playback = null
        p.release()
        player = null
        path = null
        title = ""
        files = emptyMap()
        current = null
        waiting = false
        error = null
        _now.value = null
        _docked.value = false
    }
}
