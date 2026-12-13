package dev.ignorantshuffle.companion

import kotlin.math.abs

enum class IdentificationMode(val label: String, val help: String) {
    PASSIVE("Passive", "Learn during normal playback. You can still check one track at a time."),
    MANUAL("Manual scan", "Use Identify all in Playlist when you’re ready."),
    AUTOMATIC("Automatic scan", "Compare same-size files and share one weight for identical copies. Briefly play unresolved tracks when a playlist loads, even if playback is paused.")
}

data class ProbeSample(val row: Long, val mediaId: String?, val title: String, val audio: AudioDetails,
    val position: Long, val playing: Boolean, val paused: Boolean) {
    fun confirms(track: Track): Boolean = (playing || paused) && row == track.queueId &&
        (track.mediaId == null || mediaId == track.mediaId) &&
        (track.title.isBlank() || title == track.title)
}

interface IdentificationPlayer {
    fun sample(): ProbeSample
    fun select(track: Track)
    fun pause()
    fun play()
    fun seek(position: Long)
    fun waitForUpdate()
}

data class IdentifiedFile(val title: String, val path: String, val reason: String, val saved: Boolean)
data class ScanResult(val samples: Map<Track, AudioDetails>, val cancelled: Boolean, val problem: String?)

/** Only the scan owns transport until restore completes. Never select into a replacement playlist. */
class IdentificationScan {
    @Volatile var cancelled = false
    @Volatile var replaced = false

    private fun checkSession() = check(!replaced) { "AIMP playlist or session changed" }

    private fun await(player: IdentificationPlayer, restoring: Boolean, accept: (ProbeSample) -> Boolean): ProbeSample? {
        repeat(50) {
            checkSession()
            if (!restoring && cancelled) return null
            val sample = player.sample()
            if (accept(sample)) return sample
            player.waitForUpdate()
        }
        return null
    }

    private fun restore(player: IdentificationPlayer, source: Track, start: ProbeSample) {
        checkSession()
        player.select(source)
        check(await(player, true) { it.confirms(source) } != null) { "Original track not confirmed" }
        checkSession()
        player.pause()
        check(await(player, true) { it.confirms(source) && it.paused } != null) { "Pause not confirmed" }
        checkSession()
        player.seek(start.position)
        check(await(player, true) { it.confirms(source) && abs(it.position - start.position) <= 500 } != null) {
            "Playback position not confirmed"
        }
        if (start.playing) {
            checkSession()
            player.play()
            check(await(player, true) { it.confirms(source) && it.playing } != null) { "Resume not confirmed" }
        }
    }

    fun run(player: IdentificationPlayer, source: Track, targets: List<Track>, progress: (Int, Track?) -> Unit): ScanResult {
        val samples = linkedMapOf<Track, AudioDetails>()
        var problem: String? = null
        var changed = false
        var start: ProbeSample? = null
        var expected = source
        try {
            checkSession()
            start = player.sample()
            check(start.confirms(source) && start.position >= 0) { "Wait for stable playback in AIMP, then try again" }
            for ((index, track) in targets.withIndex()) {
                checkSession()
                if (cancelled) break
                progress(index, track)
                if (cancelled) break
                if (track.queueId < 0) continue
                if (!player.sample().confirms(expected)) {
                    replaced = true
                    error("Playback changed outside the scan")
                }
                checkSession()
                if (track != expected) {
                    changed = true
                    player.select(track)
                }
                var last: AudioDetails? = null
                var unrelated = 0
                val found = await(player, false) { sample ->
                    if ((sample.playing || sample.paused) && sample.row != expected.queueId && sample.row != track.queueId) {
                        if (++unrelated >= 2) {
                            replaced = true
                            error("Another track was selected outside the scan")
                        }
                    } else unrelated = 0
                    val valid = sample.confirms(track) && (sample.audio.durationMs ?: 0) > 0
                    val stable = valid && sample.audio == last
                    last = sample.audio.takeIf { valid }
                    stable
                }
                if (found == null) {
                    if (!cancelled && player.sample().confirms(track)) {
                        expected = track
                        continue // No usable duration. Keep the row for manual review and try the next one.
                    }
                    if (!cancelled) problem = "AIMP did not confirm ${track.title}. Check remaining tracks manually."
                    break
                }
                expected = track
                samples[track] = found.audio
            }
        } catch (e: Exception) {
            problem = e.message ?: "AIMP did not respond"
        } finally {
            if (changed && start != null && !replaced) {
                progress(samples.size, null)
                try { restore(player, source, start) }
                catch (e: Exception) { problem = "Check playback in AIMP. ${e.message}" }
            }
        }
        return ScanResult(samples, cancelled, problem)
    }
}
