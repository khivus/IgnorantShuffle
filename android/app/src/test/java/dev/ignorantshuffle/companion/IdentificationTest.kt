package dev.ignorantshuffle.companion

import org.junit.Assert.*
import org.junit.Test

class IdentificationTest {
    private val source = Track(1, "playlist:track/A/1", null, "Bridge", "Probe")
    private val a = Track(0, "playlist:track/A/0", null, "Twin", "Probe")
    private val b = a.copy(queueId = 2, mediaId = "playlist:track/A/2")
    private val studio = LibraryFile("Studio/Twin.mp3", "one", "Twin", "Probe", durationMs = 125048)
    private val live = studio.copy(path = "Live/Twin.mp3", uri = "two", durationMs = 146051)
    private val matcher = LibraryMatcher(listOf(studio, live))

    private inner class Player(var playing: Boolean = false) : IdentificationPlayer {
        val selected = mutableListOf<Track>()
        var current = source
        var position = 24000L
        var tick = 0
        var onTick: () -> Unit = {}
        var missing: Track? = null
        var truncateSeek = false
        var ignored: Track? = null
        var staleId: Track? = null
        override fun sample(): ProbeSample {
            val stale = current != source && tick < 2
            val duration = when {
                current == missing -> null
                stale -> 132000L
                current == a -> 125000L
                current == b -> 146000L
                else -> 132000L
            }
            return ProbeSample(current.queueId, if (stale || current == staleId) source.mediaId else current.mediaId, current.title,
                AudioDetails(duration, "Test", "Probe"), position, playing, !playing)
        }
        override fun select(track: Track) {
            selected.add(track)
            if (track == ignored) return
            current = track
            position = 0
            playing = true
            tick = 0
        }
        override fun pause() { playing = false }
        override fun play() { playing = true }
        override fun seek(position: Long) { this.position = if (truncateSeek) position / 1000 * 1000 else position }
        override fun waitForUpdate() { tick++; onTick() }
    }

    @Test fun ignoresStaleMetadataAndRestoresPausedOrPlayingSource() {
        for (playing in listOf(false, true)) {
            val player = Player(playing)
            val result = IdentificationScan().run(player, source, listOf(a,b)) { _, _ -> }
            assertNull(result.problem)
            assertEquals(listOf(studio.path, live.path), result.samples.map { matcher.match(it.key, emptyMap(), it.value).path })
            assertEquals(listOf(a,b,source), player.selected)
            assertEquals(24000L, player.position)
            assertEquals(playing, player.playing)
        }
    }

    @Test fun cancellationRestoresSourceAndKeepsOnlyConfirmedRows() {
        val player = Player()
        val scan = IdentificationScan()
        player.onTick = { if (player.current == b) scan.cancelled = true }
        val result = scan.run(player, source, listOf(a,b)) { _, _ -> }
        assertTrue(result.cancelled)
        assertEquals(setOf(a), result.samples.keys)
        assertEquals(source, player.current)
        assertFalse(player.playing)
        assertEquals(24000L, player.position)
    }

    @Test fun doesNotOverrideAnExternalSelection() {
        val player = Player()
        val scan = IdentificationScan()
        player.onTick = { player.current = b }
        val result = scan.run(player, source, listOf(a)) { _, _ -> }
        assertTrue(scan.replaced)
        assertTrue(result.samples.isEmpty())
        assertEquals(listOf(a),player.selected)
    }

    @Test fun droppedReturnAndSeekAreRetriedForPlayingAndPausedSources() {
        for (playing in listOf(true, false)) {
            val player = Player(playing)
            var seeks = 0
            val attempts = mutableListOf<Int>()
            val unreliable = object : IdentificationPlayer by player {
                override fun returnTo(track: Track, attempt: Int) {
                    attempts.add(attempt)
                    if (attempt > 0) player.select(track)
                }
                override fun seek(position: Long) {
                    if (++seeks > 1) player.seek(position)
                }
            }
            val result = IdentificationScan().run(unreliable, source, listOf(a)) { _, _ -> }
            assertNull(result.problem)
            assertEquals(listOf(0, 1), attempts)
            assertEquals(2, seeks)
            assertEquals(source, player.current)
            assertEquals(24000L, player.position)
            assertEquals(playing, player.playing)
        }
    }

    @Test fun cancellationWhileSkipIsInFlightQueuesReturnBehindIt() {
        val player = Player(true)
        val scan = IdentificationScan()
        val commands = mutableListOf<Track>()
        val delayed = object : IdentificationPlayer by player {
            override fun select(track: Track) {
                commands.add(track)
                scan.cancelled = true
            }
            override fun returnTo(track: Track, attempt: Int) {
                commands.add(track)
                player.select(track)
            }
        }
        val result = scan.run(delayed, source, listOf(a)) { _, _ -> }
        assertTrue(result.cancelled)
        assertNull(result.problem)
        assertEquals(listOf(a, source), commands)
        assertEquals(24000L, player.position)
        assertTrue(player.playing)
    }

    @Test fun shuffledBatchTracksMovingQueuePositionsAndReturnsToOriginalMediaId() {
        for (count in listOf(7, 10)) {
            val targets = (1..count).map { a.copy(queueId = it.toLong(), mediaId = "playlist:track/A/${it + 1}") }
            val origin = source.copy(queueId = 0)
            val catalog = listOf(origin) + targets
            val order = catalog.toMutableList()
            val scan = IdentificationScan(catalog)
            val player = Player(true)
            player.current = origin
            val shuffling = object : IdentificationPlayer by player {
                override fun select(track: Track) {
                    val chosen = order.removeAt(track.queueId.toInt())
                    assertEquals(track.mediaId, chosen.mediaId)
                    order.add(0, chosen)
                    scan.queueChanged(order.mapIndexed { i, t -> i.toLong() to t.mediaId })
                    player.select(chosen.copy(queueId = 0))
                }
                override fun returnTo(track: Track, attempt: Int) = select(track)
            }
            val result = scan.run(shuffling, origin, targets) { _, _ -> }
            assertNull(result.problem)
            assertFalse(scan.replaced)
            assertEquals(targets, result.samples.keys.toList())
            assertEquals(origin.mediaId, player.current.mediaId)
            assertEquals(24000L, player.position)
            assertTrue(player.playing)
        }
    }

    @Test fun activeRowCanArriveBeforeShuffledQueueDuringReturn() {
        val scan = IdentificationScan(listOf(a, source, b))
        val player = Player(true)
        var returning = false
        val delayed = object : IdentificationPlayer by player {
            override fun returnTo(track: Track, attempt: Int) {
                returning = true
                player.select(track.copy(queueId = b.queueId))
            }
        }
        player.onTick = {
            if (returning && player.tick == 5)
                scan.queueChanged(listOf(0L to a.mediaId, 1L to b.mediaId, 2L to source.mediaId))
        }
        val result = scan.run(delayed, source, listOf(a)) { _, _ -> }
        assertFalse(scan.replaced)
        assertNull(result.problem)
        assertEquals(source.mediaId, player.current.mediaId)
        assertEquals(24000L, player.position)
        assertTrue(player.playing)
    }

    @Test fun changedOrAmbiguousQueueNeverReceivesAReturnCommand() {
        for (newIds in listOf(listOf("other", a.mediaId), listOf(a.mediaId, a.mediaId), listOf(source.mediaId))) {
            val player = Player(true)
            val scan = IdentificationScan(listOf(a, source))
            player.onTick = { scan.queueChanged(newIds.mapIndexed { i, id -> i.toLong() to id }) }
            scan.run(player, source, listOf(a)) { _, _ -> }
            assertTrue(scan.replaced)
            assertEquals(listOf(a), player.selected)
        }
    }

    @Test fun failedReturnIsBoundedAndNeverSeeksTheProbe() {
        val player = Player(true)
        player.ignored = source
        val result = IdentificationScan().run(player, source, listOf(a)) { _, _ -> }
        assertNotNull(result.problem)
        assertEquals(3, player.selected.count { it == source })
        assertEquals(0L, player.position)
        assertTrue(player.playing)
    }

    @Test fun externalSelectionDuringReturnStopsRetries() {
        val player = Player(true)
        player.ignored = source
        player.onTick = { if (source in player.selected) player.current = b }
        val scan = IdentificationScan()
        scan.run(player, source, listOf(a)) { _, _ -> }
        assertTrue(scan.replaced)
        assertEquals(listOf(a, source), player.selected)
        assertEquals(b, player.current)
    }

    @Test fun wholeSecondSeekStillResumesPlayingSource() {
        val player = Player(true)
        player.position = 24987
        player.truncateSeek = true
        val result = IdentificationScan().run(player, source, listOf(a,b)) { _, _ -> }
        assertNull(result.problem)
        assertTrue(player.playing)
        assertEquals(24000L, player.position)
    }

    @Test fun skippedCommandOrUnconfirmedTagsDoNotAbortBatch() {
        for (ignored in listOf(true, false)) {
            val player = Player()
            if (ignored) player.ignored = a else player.staleId = a
            val scan = IdentificationScan()
            val result = scan.run(player, source, listOf(a,b)) { _, _ -> }
            assertNull(result.problem)
            assertFalse(scan.replaced)
            assertEquals(listOf(a,b,source), player.selected)
            assertEquals(setOf(b), result.samples.keys)
            assertEquals(146000L, result.samples[b]?.durationMs)
            assertEquals(source, player.current)
            assertEquals(24000L, player.position)
        }
    }

    @Test fun missingDurationLeavesManualReviewAndContinues() {
        val player = Player()
        player.missing = a
        val result = IdentificationScan().run(player,source,listOf(a,b)) { _, _ -> }
        assertEquals(setOf(b), result.samples.keys)
        assertEquals(source, player.current)
    }

    @Test fun alreadyPlayingRowNeedsNoTransportCommands() {
        val player = Player(true)
        val result = IdentificationScan().run(player,source,listOf(source)) { _, _ -> }
        assertEquals(132000L, result.samples[source]?.durationMs)
        assertTrue(player.selected.isEmpty())
    }

    @Test fun savedAimpIdSurvivesTagLoadingAndShuffleButReimportRequiresEvidence() {
        val queue = distinguishTracks(listOf(a,b))
        val audio = AudioDetails(125000, "Test", "Probe")
        val saved = FolderConfig().withLink(queue[0].copy(artist = ""), audio, studio.id)
        assertEquals(studio.path, matcher.match(a.copy(queueId = 2),saved.links).path)
        assertNull(matcher.match(queue[1],saved.links).path)
        val other = distinguishTracks(listOf(a.copy(mediaId = "playlist:track/B/0"),b.copy(mediaId = "playlist:track/B/2")))
        assertNull(matcher.match(other[0], saved.links).path)
        assertTrue(matcher.match(other[1],saved.links,audio).saved)
        assertEquals(studio.path, matcher.match(other[1],saved.links,audio).path)
        assertEquals(live.path, matcher.match(other[0],saved.links,audio.copy(durationMs = 146000)).path)
    }

    @Test fun missingSourceOrReplacedPlaylistSendsNoCommands() {
        val player = Player()
        player.position = -1
        assertNotNull(IdentificationScan().run(player, source, listOf(a)) { _, _ -> }.problem)
        val scan = IdentificationScan()
        scan.replaced = true
        assertNotNull(scan.run(player, source, listOf(b)) { _, _ -> }.problem)
        assertTrue(player.selected.isEmpty())
    }
}
