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
        (track.aimpLink != null || track.title.isBlank() || title.trim().equals(track.title.trim(), ignoreCase = true))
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
        // AIMP may publish only whole seconds, even after a millisecond seek.
        val positioned = await(player, true) {
            it.confirms(source) && it.position >= 0 && abs(it.position - start.position) < 1000
        } != null
        if (start.playing) {
            checkSession()
            check(player.sample().confirms(source)) { "Original track changed before resume" }
            player.play()
            check(await(player, true) { it.confirms(source) && it.playing } != null) { "Resume not confirmed" }
        }
        check(positioned) { "Playback position not confirmed" }
    }

    fun run(player: IdentificationPlayer, source: Track, targets: List<Track>, progress: (Int, Track?) -> Unit): ScanResult {
        val samples = linkedMapOf<Track, AudioDetails>()
        var problem: String? = null
        var changed = false
        var start: ProbeSample? = null
        var expectedRow = source.queueId
        try {
            checkSession()
            start = await(player, false) { it.confirms(source) && it.position >= 0 }
            if (start == null && !cancelled) error("Wait for stable playback in AIMP, then try again")
            for ((index, track) in targets.withIndex()) {
                checkSession()
                if (cancelled) break
                progress(index, track)
                if (cancelled) break
                if (track.queueId < 0) continue
                // Queue ownership and metadata confirmation are separate. AIMP can keep
                // stale tags or ignore a skip without changing the active queue row.
                val before = await(player, false) { (it.playing || it.paused) && it.row >= 0 }
                if (cancelled) break
                if (before == null || before.row != expectedRow) {
                    replaced = true
                    error("Playback changed outside the scan")
                }
                checkSession()
                if (track.queueId != expectedRow) {
                    changed = true
                    player.select(track)
                }
                var last: AudioDetails? = null
                var unrelated = 0
                val found = await(player, false) { sample ->
                    if ((sample.playing || sample.paused) && sample.row >= 0 && sample.row != expectedRow && sample.row != track.queueId) {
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
                    if (cancelled) break
                    val active = player.sample()
                    if (active.row == expectedRow || active.row == track.queueId) {
                        expectedRow = active.row
                        continue
                    }
                    replaced = true
                    error("AIMP changed tracks outside the scan")
                }
                expectedRow = found.row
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
