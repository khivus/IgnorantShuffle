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
    fun returnTo(track: Track, attempt: Int) = select(track)
    fun pause()
    fun play()
    fun seek(position: Long)
    fun waitForUpdate()
}

data class IdentifiedFile(val title: String, val path: String, val reason: String, val saved: Boolean)
data class ScanResult(val samples: Map<Track, AudioDetails>, val cancelled: Boolean, val problem: String?)

/** Only the scan owns transport until restore completes. Never select into a replacement playlist. */
class IdentificationScan(catalog: List<Track> = emptyList()) {
    // In Shuffle mode AIMP moves a selected item into the current queue slot.
    // Keep scan bookkeeping in the original coordinates and translate only at
    // the transport boundary. Publish both directions in one immutable snapshot.
    private val initial = catalog.map { it.queueId to it.mediaId }
    private val originalRows = initial.associate { (row, id) -> id to row }
    private data class Rows(val live: Map<String?, Long>, val original: Map<Long, Long>)
    @Volatile private var rows: Rows? = null

    fun queueChanged(queue: List<Pair<Long, String?>>) {
        if (queue == initial) {
            rows = null
            return
        }
        val live = queue.associate { (row, id) -> id to row }
        if (queue.size != initial.size || live.size != queue.size || live.keys != originalRows.keys ||
            live.keys.any { it.isNullOrBlank() } || live.values.any { it < 0 } ||
            live.values.toSet().size != live.size || initial.map { it.first }.toSet().size != initial.size) {
            replaced = true
            return
        }
        rows = Rows(live, queue.associate { (row, id) -> row to originalRows.getValue(id) })
    }

    private fun translated(transport: IdentificationPlayer) = object : IdentificationPlayer by transport {
        private fun current(track: Track): Track {
            checkSession()
            val row = rows?.live?.getValue(track.mediaId) ?: return track
            return track.copy(queueId = row)
        }
        override fun select(track: Track) = transport.select(current(track))
        override fun returnTo(track: Track, attempt: Int) = transport.returnTo(current(track), attempt)
        override fun sample(): ProbeSample {
            val sample = transport.sample()
            val original = rows?.original?.get(sample.row) ?: return sample
            return sample.copy(row = original)
        }
    }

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

    private fun restore(player: IdentificationPlayer, source: Track, start: ProbeSample, owned: Set<Long>) {
        // AIMP may drop a command during the transition between two tracks. Wait for
        // two consistent observations before issuing the next transport command.
        fun observe(): ProbeSample {
            checkSession()
            // At the end of a shuffled pass AIMP can publish the new active
            // position before its reordered queue. Do not send commands while
            // waiting for the two callbacks to agree.
            repeat(10) {
                checkSession()
                val sample = player.sample()
                if ((sample.playing || sample.paused) && sample.row >= 0) {
                    if (sample.row in owned) return sample
                }
                player.waitForUpdate()
            }
            replaced = true
            error("Playback changed outside the scan")
        }
        fun confirm(action: (Int) -> Unit, forceFirst: Boolean = false, accept: (ProbeSample) -> Boolean): Boolean {
            repeat(3) { attempt ->
                val current = observe()
                if ((!forceFirst || attempt > 0) && accept(current)) {
                    player.waitForUpdate()
                    if (accept(observe())) return true
                }
                checkSession()
                action(attempt)
                var stable = false
                repeat(20) {
                    player.waitForUpdate()
                    val matches = accept(observe())
                    if (matches && stable) return true
                    stable = matches
                }
            }
            return false
        }
        fun onSource(action: () -> Unit) {
            check(observe().confirms(source)) { "Original track changed during restore" }
            action()
        }
        // Cancellation can arrive before AIMP has processed the outgoing skip.
        // Queue the return behind it even if the source is still being reported.
        check(confirm({ player.returnTo(source, it) }, forceFirst = cancelled) { it.confirms(source) }) {
            "Original track not confirmed after three attempts"
        }
        check(confirm({ onSource(player::pause) }) { it.confirms(source) && it.paused }) { "Pause not confirmed" }
        // AIMP may publish only whole seconds, even after a millisecond seek.
        val positioned = confirm({ onSource { player.seek(start.position) } }) {
            it.confirms(source) && it.paused && it.position >= 0 && abs(it.position - start.position) < 1000
        }
        if (start.playing) {
            check(confirm({ onSource(player::play) }) { it.confirms(source) && it.playing }) { "Resume not confirmed" }
        }
        check(positioned) { "Playback position not confirmed" }
    }

    fun run(transport: IdentificationPlayer, source: Track, targets: List<Track>, progress: (Int, Track?) -> Unit): ScanResult {
        val player = translated(transport)
        val samples = linkedMapOf<Track, AudioDetails>()
        var problem: String? = null
        var changed = false
        var start: ProbeSample? = null
        var expectedRow = source.queueId
        var requestedRow = source.queueId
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
                var outside = 0
                val before = await(player, false) {
                    (it.playing || it.paused) && it.row >= 0 && (it.row == expectedRow || ++outside >= 10)
                }
                if (cancelled) break
                checkNotNull(before) { "AIMP playback state unavailable" }
                if (before.row != expectedRow) {
                    replaced = true
                    error("Playback changed outside the scan")
                }
                checkSession()
                if (track.queueId != expectedRow) {
                    changed = true
                    requestedRow = track.queueId
                    player.select(track)
                }
                var last: AudioDetails? = null
                var unrelated = 0
                val found = await(player, false) { sample ->
                    if ((sample.playing || sample.paused) && sample.row >= 0 && sample.row != expectedRow && sample.row != track.queueId) {
                        if (++unrelated >= 10) {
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
                    check(active.row >= 0) { "AIMP did not report the active track" }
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
                try { restore(player, source, start, setOf(source.queueId, expectedRow, requestedRow)) }
                catch (e: Exception) { problem = "Check playback in AIMP. ${e.message}" }
            }
        }
        return ScanResult(samples, cancelled, problem)
    }
}
