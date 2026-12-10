package dev.ignorantshuffle.companion

import android.media.session.PlaybackState

internal enum class ShuffleFix(val label: String) {
    INSTALL_AIMP("Get AIMP"),
    OPEN_AIMP("Open AIMP"),
    REFRESH("Refresh connection"),
    NOTIFICATION_ACCESS("Notification access"),
    ENABLE_SHUFFLE("Enable weighted shuffle"),
    MUSIC_FOLDERS("Music folders"),
    SHUFFLE_RULES("Shuffle rules"),
    START_PASS("Start a new pass"),
    DIAGNOSTICS("Diagnostics"),
    BATTERY_SETTINGS("Battery settings")
}

internal enum class ShuffleBlocker(val title: String, val status: String, vararg val fixes: ShuffleFix) {
    AIMP_MISSING("AIMP is not installed", "Disconnected", ShuffleFix.INSTALL_AIMP),
    NOTIFICATION_ACCESS("Notification access is off", "Disconnected", ShuffleFix.NOTIFICATION_ACCESS),
    DISCONNECTED("No active AIMP session", "Disconnected", ShuffleFix.OPEN_AIMP, ShuffleFix.REFRESH),
    SHUFFLE_DISABLED("Weighted shuffle is off", "Won’t switch songs", ShuffleFix.ENABLE_SHUFFLE),
    SHUFFLE_STOPPED("Weighted shuffle stopped", "Won’t switch songs", ShuffleFix.ENABLE_SHUFFLE, ShuffleFix.DIAGNOSTICS),
    STORAGE_ERROR("Saved settings are unavailable", "Won’t switch songs", ShuffleFix.DIAGNOSTICS),
    FOLDER_ERROR("Music-folder weights are unavailable", "Won’t switch songs", ShuffleFix.MUSIC_FOLDERS),
    FOLDER_LOADING("Music-folder weights are loading", "Loading weights"),
    REPEAT_TRACK("Repeat Track is on in AIMP", "Repeat Track", ShuffleFix.OPEN_AIMP),
    AIMP_SHUFFLE_OFF("Shuffle is off in AIMP", "Won’t switch songs", ShuffleFix.OPEN_AIMP),
    AIMP_MODE_UNKNOWN("Waiting for AIMP playback modes", "Waiting for AIMP"),
    PASS_COMPLETE("Playlist pass is complete", "Playlist completed"),
    PLAYBACK_STOPPED("AIMP is not playing", "Waiting for playback", ShuffleFix.OPEN_AIMP),
    TRACK_UNAVAILABLE("Current track is missing from AIMP’s playlist", "Waiting for track", ShuffleFix.OPEN_AIMP),
    NO_ELIGIBLE_TRACK("No eligible next track", "No next song", ShuffleFix.SHUFFLE_RULES),
    TIMING_UNAVAILABLE("Track-end timing is unavailable", "Waiting for timing");
}

internal data class ShuffleAvailability(
    val aimpInstalled: Boolean,
    val notificationAccess: Boolean,
    val connected: Boolean,
    val automatic: Boolean,
    val automaticRequested: Boolean,
    val storageError: Boolean,
    val folderError: Boolean,
    val folderBusy: Boolean,
    val aimpShuffle: AimpShuffleMode,
    val aimpRepeat: Int,
    val cycleFinished: Boolean,
    val pending: Boolean,
    val playbackState: Int,
    val currentTrack: Boolean,
    val nextTrack: Boolean,
    val timingAvailable: Boolean
) {
    fun blockers(): List<ShuffleBlocker> = buildList {
        if (!connected && !aimpInstalled) add(ShuffleBlocker.AIMP_MISSING)
        if (!notificationAccess) add(ShuffleBlocker.NOTIFICATION_ACCESS)
        if (aimpInstalled && notificationAccess && !connected) add(ShuffleBlocker.DISCONNECTED)
        if (storageError) add(ShuffleBlocker.STORAGE_ERROR)
        if (folderError) add(ShuffleBlocker.FOLDER_ERROR)
        else if (folderBusy) add(ShuffleBlocker.FOLDER_LOADING)
        if (!automaticRequested) add(ShuffleBlocker.SHUFFLE_DISABLED)
        else if (!automatic && connected && notificationAccess) add(ShuffleBlocker.SHUFFLE_STOPPED)

        if (!connected || !notificationAccess) return@buildList
        if (aimpRepeat == 1) add(ShuffleBlocker.REPEAT_TRACK)
        if (aimpShuffle == AimpShuffleMode.OFF) add(ShuffleBlocker.AIMP_SHUFFLE_OFF)
        if (aimpShuffle == AimpShuffleMode.UNKNOWN || aimpRepeat !in 0..3) add(ShuffleBlocker.AIMP_MODE_UNKNOWN)
        if (cycleFinished) add(ShuffleBlocker.PASS_COMPLETE)
        if (pending || cycleFinished) return@buildList
        val playing = playbackState == PlaybackState.STATE_PLAYING
        if (!playing && playbackState != PlaybackState.STATE_PAUSED) add(ShuffleBlocker.PLAYBACK_STOPPED)
        if (playing && !currentTrack) add(ShuffleBlocker.TRACK_UNAVAILABLE)
        if (currentTrack && !storageError && !folderBusy && !folderError && !nextTrack) add(ShuffleBlocker.NO_ELIGIBLE_TRACK)
        if (playing && currentTrack && nextTrack && !timingAvailable) add(ShuffleBlocker.TIMING_UNAVAILABLE)
    }
}
