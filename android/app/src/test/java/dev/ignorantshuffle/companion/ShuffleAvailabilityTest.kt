package dev.ignorantshuffle.companion

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShuffleAvailabilityTest {
    private val ready = ShuffleAvailability(
        aimpInstalled = true,
        notificationAccess = true,
        connected = true,
        automatic = true,
        automaticRequested = true,
        storageError = false,
        folderError = false,
        folderBusy = false,
        aimpShuffle = AimpShuffleMode.ON,
        aimpRepeat = 0,
        cycleFinished = false,
        pending = false,
        playbackState = PlaybackState.STATE_PLAYING,
        currentTrack = true,
        nextTrack = true,
        timingAvailable = true
    )

    @Test fun readyAndPendingHandoffsHaveNoBlockers() {
        assertTrue(ready.blockers().isEmpty())
        assertTrue(ready.copy(pending = true, playbackState = PlaybackState.STATE_PAUSED, currentTrack = false,
            nextTrack = false, timingAvailable = false).blockers().isEmpty())
    }

    @Test fun pausingDoesNotAddABlockerOrHideOtherBlockers() {
        val paused = ready.copy(playbackState = PlaybackState.STATE_PAUSED, timingAvailable = false)
        assertTrue(paused.blockers().isEmpty())
        assertEquals(listOf(ShuffleBlocker.AIMP_SHUFFLE_OFF),
            paused.copy(aimpShuffle = AimpShuffleMode.OFF).blockers())
        assertEquals(listOf(ShuffleBlocker.PLAYBACK_STOPPED),
            paused.copy(playbackState = PlaybackState.STATE_STOPPED).blockers())
    }

    @Test fun missingAimpAndPermissionAppearTogetherWithoutGuessingPlaybackState() {
        val state = ready.copy(aimpInstalled = false, notificationAccess = false, connected = false,
            automatic = false, automaticRequested = false, aimpShuffle = AimpShuffleMode.UNKNOWN,
            aimpRepeat = -1, playbackState = PlaybackState.STATE_NONE, currentTrack = false, nextTrack = false)
        assertEquals(listOf(ShuffleBlocker.AIMP_MISSING, ShuffleBlocker.NOTIFICATION_ACCESS,
            ShuffleBlocker.SHUFFLE_DISABLED), state.blockers())
        assertEquals(listOf(ShuffleBlocker.DISCONNECTED, ShuffleBlocker.SHUFFLE_DISABLED),
            state.copy(aimpInstalled = true, notificationAccess = true).blockers())
    }

    @Test fun independentShuffleAndRepeatBlockersAppearTogether() {
        assertEquals(listOf(ShuffleBlocker.SHUFFLE_DISABLED, ShuffleBlocker.REPEAT_TRACK, ShuffleBlocker.AIMP_SHUFFLE_OFF),
            ready.copy(automatic = false, automaticRequested = false, aimpRepeat = 1,
                aimpShuffle = AimpShuffleMode.OFF).blockers())
    }

    @Test fun runtimeStopDiffersFromTurningShuffleOff() {
        assertEquals(listOf(ShuffleBlocker.SHUFFLE_STOPPED), ready.copy(automatic = false).blockers())
    }

    @Test fun loadingWeightsDoesNotLookLikeAnEmptyPlaylist() {
        assertEquals(listOf(ShuffleBlocker.FOLDER_LOADING),
            ready.copy(folderBusy = true, nextTrack = false).blockers())
        assertEquals(listOf(ShuffleBlocker.FOLDER_ERROR),
            ready.copy(folderError = true, nextTrack = false).blockers())
    }

    @Test fun completedPassExplainsTheExpectedStop() {
        assertEquals(listOf(ShuffleBlocker.PASS_COMPLETE),
            ready.copy(cycleFinished = true, playbackState = PlaybackState.STATE_PAUSED, nextTrack = false).blockers())
    }

    @Test fun missingTimingAndMissingNextTrackHaveDifferentReasons() {
        assertEquals(listOf(ShuffleBlocker.TIMING_UNAVAILABLE), ready.copy(timingAvailable = false).blockers())
        assertEquals(listOf(ShuffleBlocker.NO_ELIGIBLE_TRACK), ready.copy(nextTrack = false).blockers())
    }
}
