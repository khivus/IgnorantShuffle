package dev.ignorantshuffle.companion

import org.junit.Assert.*
import org.junit.Test

class PortableWeightsTest {
    private val track = Track(7, "opaque/aimp-id", null, "Song", "Artist")
    private val file = LibraryFile("Album/Song.flac", "content://real-file/1", "Song", "Artist")
    private fun rejects(block: () -> Unit) {
        var failed = false
        try { block() } catch (_: Exception) { failed = true }
        assertTrue("Invalid operation must fail", failed)
    }
    @Test fun windowsAndAndroidReadTheSameFixture() {
        val text = requireNotNull(javaClass.getResourceAsStream("/portable-weights.tsv")).bufferedReader().use { it.readText() }
        val values = PortableWeights.parse(text)
        assertEquals(4, values.size)
        assertEquals(0.0, values["Album/Excluded.flac"]!!, 0.0)
        assertEquals(2.5, values["Album/Quiet.mp3"]!!, 0.0)
        assertEquals(25.125, values["Музыка/Любимая песня.flac"]!!, 0.0)
        assertEquals(100.0, values["Other/Big.ogg"]!!, 0.0)
        assertEquals(values, PortableWeights.parse(PortableWeights.write(values)))
    }
    @Test fun acceptsWindowsBomCrLfAndPreservesUnknownKeys() {
        val values = PortableWeights.parse("\uFEFF# shared\r\n0\tAlbum/A.mp3\r\n1.25\tC:\\old\\legacy.flac\r\n9\tAlbum/A.mp3\r\n")
        assertEquals(9.0, values["Album/A.mp3"]!!, 0.0)
        assertEquals(values, PortableWeights.parse(PortableWeights.write(values)))
    }
    @Test fun corruptFileCannotPartiallyApply() {
        listOf("NaN", "Infinity", "-1", "1e999", "0x1p3", "broken").forEach {
            rejects { PortableWeights.parse("0\tExcluded.mp3\n$it\tother.mp3") }
        }
        listOf("1\t", "1\ta\tb", "1\ta\u0000b", "   ").forEach { rejects { PortableWeights.parse(it) } }
    }
    @Test fun relativeKeysCannotEscapeTheSelectedTree() {
        listOf("../a.mp3", "/a.mp3", "C:/a.mp3", "a\\b.mp3", "a//b.mp3", "./a.mp3").forEach { assertFalse(PortableWeights.relative(it)) }
        assertTrue(PortableWeights.relative(file.path))
        assertTrue(PortableWeights.relative("Музыка/песня.flac"))
    }
    @Test fun uniqueTagsMatchWithoutInventingAPathFromAimpId() {
        assertEquals(file.path, LibraryMatcher(listOf(file)).match(track, emptyMap()).path)
        assertNull(LibraryMatcher(emptyList()).match(track, emptyMap()).path)
    }
    @Test fun singleManualChoiceSurvivesReimportWithoutPlaybackOrStableTags() {
        val chosen = file.copy(title = "Other tag", path = "Music/01 - Song.flac", durationMs = 180000, bytes = 5000)
        val before = track.copy(mediaId = "playlist:track/A/1", artist = "")
        val after = before.copy(queueId = 99, mediaId = "playlist:track/B/7", title = " SONG ")
        val saved = FolderConfig().withManualLink(before, AudioDetails(), chosen.id)
        val index = LibraryMatcher(listOf(chosen), saved)
        assertTrue(index.match(after, saved.links).saved)
        assertEquals(chosen.path, index.match(after, saved.links, AudioDetails(180500, "New album")).path)
        assertNull(index.match(after.copy(bytes = 6000), saved.links).path)
        assertNull(index.match(after, saved.links, AudioDetails(190000)).path)
        val another = chosen.copy(path = "Live/02 - Song.flac")
        assertNull(LibraryMatcher(listOf(chosen, another), saved).match(after, saved.links).path)
        val cleared = saved.withManualLink(after, AudioDetails(), null)
        assertNull(LibraryMatcher(listOf(chosen), cleared).match(after, cleared.links).path)
    }

    @Test fun existingLinksRecoverOnlyUniqueCompatibleFiles() {
        val saved = FolderConfig().withLink(track, AudioDetails(), file.id)
        val newRow = track.copy(mediaId = "playlist:track/new/2", artist = "")
        val index = LibraryMatcher(listOf(file), saved)
        assertEquals(file.path, index.match(newRow, saved.links).path)
        assertNull(index.match(newRow.copy(artist = "Different"), saved.links).path)
        val second = file.copy(path = "Live/Song.flac")
        assertNull(LibraryMatcher(listOf(file, second), saved).match(newRow, saved.links).path)
        val cleared = saved.withManualLink(newRow, AudioDetails(), null)
        assertNull(LibraryMatcher(listOf(file), cleared).match(newRow, cleared.links).path)
    }

    @Test fun duplicateTagsRequireAnExplicitFileLink() {
        val other = file.copy(path = "Other/Song.flac", uri = "content://real-file/2")
        val matcher = LibraryMatcher(listOf(file, other))
        assertNull(matcher.match(track, emptyMap()).path)
        assertEquals(other.path, matcher.match(track, mapOf(track.key to other.path)).path)
    }
    @Test fun missingManualLinkDoesNotSilentlySwitchToAnotherFile() {
        assertNull(LibraryMatcher(listOf(file)).match(track, mapOf(track.key to "Gone.flac")).path)
    }
    @Test fun directUriResolvesAmbiguousTagsAndPathCaseStaysExact() {
        val other = file.copy(path = "Other/song.flac", uri = "content://real-file/2")
        assertEquals(other.path, LibraryMatcher(listOf(file, other)).match(track.copy(uri = other.uri), emptyMap()).path)
    }

    @Test fun reusedMediaIdResolvesByLocationAndSelectsTheRightRow() {
        val one = file.copy(uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FAlbum%2FSong.flac")
        val two = file.copy(path = "Live/Song.flac", uri = one.uri.replace("Album", "Live"))
        val matcher = LibraryMatcher(listOf(one, two))
        val queue = distinguishTracks(listOf(track.copy(uri = "file:///storage/emulated/0/Music/Album/Song.flac"),
            track.copy(queueId = 8, uri = two.uri)))
        assertNotEquals(queue.first().key, queue.last().key)
        assertEquals(listOf(one.path, two.path), queue.map { matcher.match(it, emptyMap()).path })
        val alone = distinguishTracks(listOf(track.copy(uri = two.uri))).single()
        assertEquals(queue.last().linkKey, alone.linkKey)
        assertEquals(two.path, matcher.match(alone, mapOf(queue.last().linkKey to two.id)).path)
        assertEquals(queue.last(), observedTrack(queue, 8, track.mediaId, null, track.title))
        assertEquals(queue.last(), observedTrack(queue, null, track.mediaId, two.uri, track.title))
        assertNull(observedTrack(queue, null, track.mediaId, null, track.title))
    }
    @Test fun sizeNarrowsMatchingTagsWithoutGuessingOnTiesOrUnknownSizes() {
        val one = file.copy(bytes = 5_000_000_000L)
        val two = file.copy(path = "Live/Song.flac", uri = "content://real-file/2", bytes = 42)
        val queue = distinguishTracks(listOf(track.copy(bytes = one.bytes), track.copy(queueId = 8, bytes = two.bytes)))
        assertNotEquals(queue.first().key, queue.last().key)
        val matcher = LibraryMatcher(listOf(one, two))
        assertEquals(listOf(one.path, two.path), queue.map { matcher.match(it, emptyMap()).path })
        for (size in listOf(null, one.bytes)) {
            assertNull(LibraryMatcher(listOf(one, two.copy(bytes = size))).match(queue.first(), emptyMap()).path)
        }
    }
    @Test fun opaqueRowsCanBeLinkedSeparately() {
        val queue = distinguishTracks(listOf(track, track.copy(queueId = 8)))
        assertTrue(queue.all { it.sessionOnly })
        val other = file.copy(path = "Other/Song.flac")
        val links = mapOf(queue.first().key to file.id, queue.last().key to other.id)
        val matcher = LibraryMatcher(listOf(file, other))
        assertEquals(listOf(file.path, other.path), queue.map { matcher.match(it, links).path })
    }

    @Test fun pickerShowsReadableFileDetails() {
        assertEquals("700 B", readableSize(700))
        assertEquals("750.00 KB", readableSize(750000))
        assertEquals("5.00 GB", readableSize(5_000_000_000))
        assertEquals("3:05 · 7.25 MB · 320 kbps",
            file.copy(durationMs = 185400, bytes = 7250000, bitrate = 320000).details)
    }
    @Test fun playbackDurationAndAlbumResolveOtherwiseIdenticalTags() {
        val studio = file.copy(durationMs = 180200, album = "Studio")
        val live = file.copy(path = "Live/Song.flac", durationMs = 241100, album = "Live")
        val matcher = LibraryMatcher(listOf(studio, live))
        assertNull(matcher.match(track, emptyMap()).path)
        assertEquals(live.path, matcher.match(track, emptyMap(), AudioDetails(241000)).path)
        assertEquals(live.path, matcher.match(track.copy(artist = ""), emptyMap(), AudioDetails(241000)).path)
        assertEquals(studio.path, matcher.match(track, emptyMap(), AudioDetails(album = "studio")).path)
        assertNull(matcher.match(track, emptyMap(), AudioDetails(241000, "Studio")).path)
        assertEquals(studio.path, matcher.match(track, mapOf(track.key to studio.id), AudioDetails(241000)).path)
    }
    @Test fun unknownAndNearEqualDurationsAreNotProof() {
        for (duration in listOf(null, 180800L, 180000L)) {
            val other = file.copy(path = "Other/Song.flac", durationMs = duration)
            val matcher = LibraryMatcher(listOf(file.copy(durationMs = 180000), other))
            assertNull(matcher.match(track, emptyMap(), AudioDetails(180000)).path)
        }
    }

    @Test fun opaqueDuplicateLinksSurviveQueueRenumberingAndClearingOne() {
        val other = file.copy(path = "Live/Song.flac")
        val matcher = LibraryMatcher(listOf(file, other))
        val original = distinguishTracks(listOf(track, track.copy(queueId = 8)))
        val saved = FolderConfig().withLink(original[0], AudioDetails(), file.id)
            .withLink(original[1], AudioDetails(), other.id)
        assertFalse(saved.links.containsKey(original[0].key))
        val updated = distinguishTracks(listOf(track.copy(queueId = 31, mediaId = "new"), track.copy(queueId = 12, mediaId = "new")))
        assertEquals(listOf(file.path, other.path), updated.map { matcher.match(it, saved.links).path })
        val cleared = saved.withLink(updated[0], AudioDetails(), null)
        assertNull(matcher.match(updated[0], cleared.links).path)
        assertEquals(other.path, matcher.match(updated[1], cleared.links).path)
        val changed = distinguishTracks(updated.map { it.copy(discriminator = null) } + track.copy(title = "Different"))
        assertNull(matcher.match(changed.first(), saved.links).path)
    }
    @Test fun recordingDetailsFollowReorderedDuplicatesAcrossChangedMediaIds() {
        val other = file.copy(path = "Live/Song.flac")
        val matcher = LibraryMatcher(listOf(file, other))
        val first = AudioDetails(181253, "Studio")
        val second = AudioDetails(241180, "Live")
        val queue = distinguishTracks(listOf(track, track.copy(queueId = 8)))
        val saved = FolderConfig().withLink(queue[0], first, file.id).withLink(queue[1], second, other.id)
        val updated = distinguishTracks(listOf(track.copy(mediaId = "new-1", audio = second),
            track.copy(queueId = 9, mediaId = "new-2", audio = first)))
        assertEquals(listOf(other.path, file.path), updated.map { matcher.match(it, saved.links).path })
        assertNull(LibraryMatcher(listOf(file)).match(updated.first(), saved.links).path)
    }
    @Test fun learningOneDuplicateDoesNotOverrideItsSiblingOrLosePlaybackDetailsOnEdit() {
        val other = file.copy(path = "Live/Song.flac")
        val matcher = LibraryMatcher(listOf(file, other))
        val queue = distinguishTracks(listOf(track, track.copy(queueId = 8)))
        val audio = AudioDetails(181200)
        val saved = FolderConfig().withLink(queue[0], AudioDetails(), file.id)
            .withLink(queue[1], AudioDetails(), other.id).withLink(queue[0], audio, file.id)
        assertEquals(other.path, matcher.match(queue[1], saved.links, audio).path)
        val edited = saved.withLink(queue[0], AudioDetails(), file.id)
        assertEquals(file.path, matcher.match(track.copy(mediaId = "new"), edited.links, audio).path)
    }
    @Test fun identicalRecordingDetailsKeepSeparateRowChoices() {
        val other = file.copy(path = "Live/Song.flac")
        val matcher = LibraryMatcher(listOf(file, other))
        val audio = AudioDetails(180000, "Album")
        val queue = distinguishTracks(listOf(track, track.copy(queueId = 8)))
        val saved = FolderConfig().withLink(queue[0], audio, file.id).withLink(queue[1], audio, other.id)
        assertEquals(listOf(file.path, other.path), queue.map { matcher.match(it, saved.links, audio).path })
        assertNull(matcher.match(track.copy(mediaId = "different"), saved.links, audio).path)
    }

    @Test fun hashesOnlyConfirmCompleteIdenticalStreamsAndCanBeOverridden() {
        val files = (1..6).map { LibraryFile("$it.mp3", "$it", "Song", "Artist", "root",
            if (it == 6) 10L else 3L) }
        val hashed = fingerprintCopies(files) {
            when (it.uri) {
                "1", "2" -> "abc".byteInputStream()
                "3" -> "xyz".byteInputStream()
                "4" -> "ab".byteInputStream()
                "5" -> throw java.io.IOException()
                else -> throw AssertionError()
            }
        }
        assertEquals(3, hashed.count { it.digest != null })
        assertEquals(hashed.take(3), fingerprintCopies(hashed.take(3)) { throw AssertionError() })
        val track = Track(0, "row", null, "Song", "Artist")
        val two = hashed.take(2)
        val index = LibraryMatcher(two)
        assertTrue(index.match(track, emptyMap()).groupOnly)
        assertNull(LibraryMatcher(hashed).match(track, emptyMap()).path)
        val split = index.groups.change(two, true)
        val separate = LibraryMatcher(two, split)
        assertNull(separate.match(track, emptyMap()).path)
        val joined = separate.groups.change(files.take(3), false)
        val merged = LibraryMatcher(files.take(3), joined)
        assertTrue(merged.match(track, emptyMap()).groupOnly)
        assertEquals(0.0, merged.groups.weight(files.first(), mapOf("root" to mapOf("1.mp3" to 10.0, "3.mp3" to 0.0))))
    }

    @Test fun groupEditsAcrossRootsRollbackAndResetTogether() {
        val roots = listOf("a", "b").associateWith { Documents().apply { initial("1\tSong.mp3\n") } }
        val files = roots.keys.map { LibraryFile("Song.mp3", it, "Song", "", it) }
        roots.getValue("b").corruptWrite = true
        assertTrue(runCatching { editCopies(files, 10.0, "phone", roots::getValue) }.isFailure)
        roots.values.forEach { assertEquals(1.0, DeviceValues.effective(DeviceValues.read(it,"weights"))["Song.mp3"]) }
        roots.getValue("b").corruptWrite = false
        editCopies(files, 10.0, "phone", roots::getValue)
        roots.values.forEach { assertEquals(10.0, DeviceValues.effective(DeviceValues.read(it,"weights"))["Song.mp3"]) }
        editCopies(files, null, "phone", roots::getValue)
        roots.values.forEach { assertTrue(DeviceValues.effective(DeviceValues.read(it,"weights")).isEmpty()) }
    }

    private class Documents : WeightDocuments {
        data class Entry(var name: String, var text: String)
        val entries = linkedMapOf<String, Entry>()
        var next = 0
        var renameCalls = 0
        var failRenames = emptySet<Int>()
        var corruptWrite = false
        var beforeRead: ((String) -> Unit)? = null
        override fun names() = entries.values.map { it.name }
        override fun find(name: String) = entries.entries.singleOrNull { it.value.name == name }?.key
        override fun read(id: String): String { beforeRead?.invoke(id); return entries.getValue(id).text }
        override fun create(name: String) = "id-${++next}".also { entries[it] = Entry(name, "") }
        override fun write(id: String, text: String) { entries.getValue(id).text = text + if (corruptWrite) "corruption" else "" }
        override fun rename(id: String, name: String): String {
            check(++renameCalls !in failRenames) { "Injected rename failure" }
            check(find(name) == null) { "Name already exists" }
            val entry = entries.remove(id)!!; entry.name = name
            return "id-${++next}".also { entries[it] = entry }
        }
        override fun delete(id: String) { check(entries.remove(id) != null) }
        fun initial(text: String) { write(create(PortableWeights.FILENAME), text) }
        fun canonical() = find(PortableWeights.FILENAME)?.let(::read)
    }
    @Test fun adjustmentShardsMergeAndResetWithoutWritingAnotherDevicesFile() {
        val docs = Documents()
        val path = "Artist/Song.flac"
        docs.initial("5\t$path\n")
        val legacy = docs.create(SavedAdjustments.FILENAME)
        docs.write(legacy, "1.03\t$path\n")
        val windowsName = "IgnorantShuffle.adjustments.windows-first.tsv"
        val windows = docs.create(windowsName)
        docs.write(windows, "0.98\t0/-/$path\n")
        docs.write(docs.create("IgnorantShuffle.adjustments.windows-first.sync-conflict-20261218-123456-XXXXXXX.tsv"), "ignored")
        val kind = SavedAdjustments.Edit.SetLocal
        assertEquals(.05, SavedAdjustments.edit(docs, "phone", path, .04, kind, .15).getValue(path).combined, 1e-12)
        assertEquals(.01, SavedAdjustments.edit(docs, "phone", path, 0.0, kind, .15).getValue(path).combined, 1e-12)
        assertEquals(0.0, SavedAdjustments.edit(docs, "phone", path, 0.0, SavedAdjustments.Edit.ResetAll, .15).getValue(path).combined, 0.0)
        assertEquals("0.98\t0/-/$path\n", docs.read(windows))
        docs.write(windows, "1.10\t0/-/$path\n")
        assertEquals(0.0, SavedAdjustments.read(docs, "windows-first").getValue(path).combined, 0.0)
        val learned = SavedAdjustments.edit(docs, "windows-first", path, -.02, SavedAdjustments.Edit.Learn, .15)
        assertEquals(-.02, learned.getValue(path).combined, 1e-12)
        SavedAdjustments.edit(docs, "phone", path, -.15, kind, .15)
        val localLearning = SavedAdjustments.edit(docs, "phone", path, .06, SavedAdjustments.Edit.Learn, .15)
        assertEquals(-.11, localLearning.getValue(path).combined, 1e-12)
        assertEquals("1.03\t$path\n", docs.read(legacy))
        assertEquals("5\t$path\n", docs.canonical())
    }

    @Test fun competingResetsSelectTheSameGenerationOnEveryDevice() {
        val docs = Documents()
        val path = "Artist/Song.flac"
        docs.write(docs.create("IgnorantShuffle.adjustments.phone.tsv"), "1.10\t1/phone/$path\n")
        docs.write(docs.create("IgnorantShuffle.adjustments.windows.tsv"), "1\t1/windows/$path\n")
        listOf("phone", "windows", "new-device").forEach { origin ->
            val result = SavedAdjustments.read(docs, origin).getValue(path)
            assertEquals(SavedAdjustments.Generation(1, "windows"), result.generation)
            assertEquals(0.0, result.combined, 0.0)
        }
    }

    @Test fun mixedDeviceFilesApplyBaseWeightSettingsAndAdjustmentsTogether() {
        val docs = Documents()
        val names = listOf("settings", "weights", "adjustments").flatMap { kind ->
            listOf("android-phone", "windows-pc").map { "IgnorantShuffle.$kind.$it.tsv" }
        }
        names.forEach { name ->
            val text = requireNotNull(javaClass.classLoader?.getResource("device-sync/$name")).readText()
            docs.write(docs.create(name), text)
        }
        val defaults = PortableSettings(Settings(), false, 1.0, SmartWeightOptions())
        val rules = PortableSettings.decode(PortableWeights.write(defaults.values() +
            DeviceValues.effective(DeviceValues.read(docs,"settings"))))
        val weight = DeviceValues.effective(DeviceValues.read(docs,"weights"))
        val path = "Album/Song.flac"
        val base = weight[path] ?: rules.rules.defaultWeight
        val adjustment = SavedAdjustments.read(docs,"android-phone").getValue(path).combined
        assertEquals(8, rules.rules.cooldown)
        assertEquals(2.0, rules.rules.minimumWeight, 0.0)
        assertEquals(3.0, weight.getValue("Album/Tie.flac"), 0.0)
        assertEquals(0.0, weight.getValue("Album/Excluded.flac"), 0.0)
        assertEquals(12.0, weight.getValue("Album/Other.flac"), 0.0)
        assertEquals(6.3, base * (1 + adjustment), 1e-12)
        val old = DeviceValues.read(docs, "weights")
        val peer = requireNotNull(docs.find("IgnorantShuffle.weights.windows-pc.tsv")).let(docs::read)
        DeviceValues.publish(docs,"weights","android-phone",DeviceValues.weightChanges(old,mapOf(path to 10.0)))
        SavedAdjustments.edit(docs,"android-phone",path,0.0,SavedAdjustments.Edit.ResetAll,.15)
        assertEquals(10.0, DeviceValues.effective(DeviceValues.read(docs,"weights")).getValue(path), 0.0)
        assertEquals(0.0, SavedAdjustments.read(docs,"windows-pc").getValue(path).combined, 0.0)
        assertEquals(peer, requireNotNull(docs.find("IgnorantShuffle.weights.windows-pc.tsv")).let(docs::read))
    }
    @Test fun editRereadsFileAndPreservesOtherDevicesValuesIncludingZero() {
        val docs = Documents(); docs.initial("0\tExcluded.mp3\n7\tOther.mp3\n")
        val result = SharedWeightFile.edit(docs) { it["New.mp3"] = 2.5 }
        assertEquals(0.0, result["Excluded.mp3"]!!, 0.0)
        assertEquals(7.0, result["Other.mp3"]!!, 0.0)
        assertEquals(result, SharedWeightFile.read(docs))
        assertEquals(2, docs.entries.size) // canonical + original backup, no temporary files
    }
    @Test fun failedTemporaryVerificationLeavesOriginalIntact() {
        val docs = Documents(); val original = "0\tExcluded.mp3\n"; docs.initial(original); docs.corruptWrite = true
        rejects { SharedWeightFile.edit(docs) { it["New.mp3"] = 5.0 } }
        assertEquals(original, docs.canonical()); assertEquals(1, docs.entries.size)
    }
    @Test fun failedPromotionRollsBackUsingReturnedDocumentId() {
        val docs = Documents(); val original = "0\tExcluded.mp3\n"; docs.initial(original); docs.failRenames = setOf(2)
        rejects { SharedWeightFile.edit(docs) { it["New.mp3"] = 5.0 } }
        assertEquals(original, docs.canonical()); assertEquals(1, docs.entries.size)
    }
    @Test fun rollbackFailureRetainsBackupAndBlocksEmptyFallback() {
        val docs = Documents(); docs.initial("0\tExcluded.mp3\n"); docs.failRenames = setOf(2, 3)
        rejects { SharedWeightFile.edit(docs) { it["New.mp3"] = 5.0 } }
        assertNull(docs.canonical())
        assertNotNull(docs.find(PortableWeights.FILENAME + ".bak"))
        rejects { SharedWeightFile.read(docs) }
    }
    @Test fun concurrentSyncChangeIsDetectedWithoutOverwritingIt() {
        val docs = Documents(); docs.initial("0\tExcluded.mp3\n")
        var reads = 0
        docs.beforeRead = { id -> if (docs.entries[id]?.name == PortableWeights.FILENAME && ++reads == 2)
            docs.entries.getValue(id).text = "0\tExcluded.mp3\n9\tSynced.mp3\n" }
        rejects { SharedWeightFile.edit(docs) { it["New.mp3"] = 5.0 } }
        docs.beforeRead = null
        assertEquals(9.0, SharedWeightFile.read(docs)["Synced.mp3"]!!, 0.0)
        assertFalse(SharedWeightFile.read(docs).containsKey("New.mp3"))
    }
    @Test fun invalidExistingFileIsNeverReplaced() {
        val docs = Documents(); val original = "NaN\tExcluded.mp3\n"; docs.initial(original)
        rejects { SharedWeightFile.edit(docs) { it["New.mp3"] = 5.0 } }
        assertEquals(original, docs.canonical()); assertEquals(1, docs.entries.size)
    }
    @Test fun firstFolderCreatesAWindowsReadableFile() {
        val docs = Documents(); assertTrue(SharedWeightFile.edit(docs) { }.isEmpty())
        assertTrue(requireNotNull(docs.canonical()).startsWith("# IgnorantShuffle weights v1:"))
        assertTrue(SharedWeightFile.read(docs).isEmpty())
    }
    @Test fun sameRelativePathInTwoRootsKeepsWeightsAndLinksSeparate() {
        val first = file.copy(root = "content://root-one")
        val second = file.copy(root = "content://root-two", uri = "content://real-file/2")
        val matcher = LibraryMatcher(listOf(first, second))
        assertNull(matcher.match(track, emptyMap()).path)
        assertEquals(first.root, matcher.match(track, mapOf(track.key to first.id)).root)
        assertEquals(second.root, matcher.match(track, mapOf(track.key to second.id)).root)
        assertEquals(second.root, matcher.match(track.copy(uri = second.uri), emptyMap()).root)
    }
    @Test fun importReplacesRatherThanMergesAndExportPreservesOriginalText() {
        val docs = Documents(); docs.initial("9\tOld.mp3\n")
        val imported = "\uFEFF# exact comment\r\n2.5000\tArtist/Song.flac\r\n"
        SharedWeightFile.replace(docs, imported)
        assertEquals(imported, SharedWeightFile.text(docs))
        assertFalse(SharedWeightFile.read(docs).containsKey("Old.mp3"))
        assertEquals(2.5, SharedWeightFile.read(docs)["Artist/Song.flac"]!!, 0.0)
        rejects { SharedWeightFile.replace(docs, "broken") }
        assertEquals(imported, SharedWeightFile.text(docs))
    }

}
