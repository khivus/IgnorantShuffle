package dev.ignorantshuffle.companion

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.SystemClock

class AimpIdentificationPlayer(private val controller: MediaController) : IdentificationPlayer {
    private val controls = controller.transportControls
    override fun sample(): ProbeSample {
        val state = checkNotNull(controller.playbackState) { "AIMP playback unavailable" }
        val metadata = controller.metadata
        val playing = state.state == PlaybackState.STATE_PLAYING
        val elapsed = if (playing && state.lastPositionUpdateTime > 0 && state.position >= 0)
            ((SystemClock.elapsedRealtime() - state.lastPositionUpdateTime).coerceAtLeast(0) * state.playbackSpeed).toLong() else 0
        return ProbeSample(state.activeQueueItemId, metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
            metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).orEmpty(),
            AudioDetails(metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 },
                metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),
                metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
                metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() }),
            state.position + elapsed, playing, state.state == PlaybackState.STATE_PAUSED)
    }
    override fun select(track: Track) = controls.skipToQueueItem(track.queueId)
    override fun returnTo(track: Track, attempt: Int) {
        val queue = controller.queue
        val id = track.mediaId
        if (queue != null) {
            check(queue.any { it.queueId == track.queueId && it.description.mediaId == id }) {
                "Original track is no longer in its playlist position"
            }
        }
        val actions = controller.playbackState?.actions ?: 0L
        if (attempt == 1 && id != null && queue?.count { it.description.mediaId == id } == 1 &&
            actions and PlaybackState.ACTION_PLAY_FROM_MEDIA_ID != 0L) {
            controls.playFromMediaId(id, null)
        } else select(track)
    }
    override fun pause() = controls.pause()
    override fun play() = controls.play()
    override fun seek(position: Long) = controls.seekTo(position)
    override fun waitForUpdate() = Thread.sleep(60)

    companion object {
        private const val REQUIRED = PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM or PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY
        fun supported(actions: Long) = actions and REQUIRED == REQUIRED
    }
}
