@file:Suppress("DEPRECATION")
package dev.ignorantshuffle.companion

import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File

class TrackLinksDeviceTest : InstrumentationTestCase() {
    fun testSevenSingleChoicesAfterPlaylistReload() {
        val directory = File(instrumentation.targetContext.filesDir, "single-choice-test")
        directory.mkdirs()
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir() = directory
        }
        val files = (1..7).map { LibraryFile("Music/Title $it.mp3", "content://test/$it", "Title $it", "Artist", "root") }
        val rows = files.mapIndexed { i, file -> Track(i.toLong(), "playlist:track/A/$i", null, file.title, "") }
        val store = MusicFolderStore(context)
        var config = FolderConfig()
        rows.forEachIndexed { i, row ->
            config = config.withManualLink(row, AudioDetails(), files[i].id)
            store.save(config, files)
        }
        val (saved, indexed) = MusicFolderStore(context).load()
        val matcher = LibraryMatcher(indexed, saved)
        val reloaded = rows.reversed().mapIndexed { i, row ->
            row.copy(mediaId = "playlist:track/B/$i", queueId = (i + 15).toLong())
        }
        assertEquals(files.reversed().map { it.path }, reloaded.map { matcher.match(it, saved.links).path })
    }

    fun testRestartWithRenumberedDuplicates() {
        val directory = File(instrumentation.targetContext.filesDir, "link-test")
        directory.mkdirs()
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir() = directory
        }
        val files = listOf("Live", "Studio").map { LibraryFile("$it/Song.flac", "content://test/$it", "Song", "Artist", "root") }
        fun queue(start: Long) = distinguishTracks((start..start + 1).map { Track(it, null, null, "Song", "Artist") })
        val rows = queue(12)
        val config = FolderConfig(links = mapOf("legacy" to files[0].id))
            .withLink(rows[0], AudioDetails(), files[0].id)
            .withLink(rows[1], AudioDetails(), files[1].id)
        val store = MusicFolderStore(context)
        // When run again after an APK replacement, verify the prior process's data first.
        if (File(directory, "music-folder.json").exists()) {
            val (old, oldFiles) = store.load()
            val oldMatcher = LibraryMatcher(oldFiles)
            assertEquals(files.map { it.path }, queue(56).map { oldMatcher.match(it, old.links).path })
        }
        store.save(config, files)
        val (restored, index) = MusicFolderStore(context).load()
        assertEquals(config.links, restored.links)
        val matcher = LibraryMatcher(index)
        assertEquals(files.map { it.path }, queue(34).map { matcher.match(it, restored.links).path })

        val copies = fingerprintCopies(files.map { it.copy(bytes = 3) }) { "abc".byteInputStream() }
        store.save(config, copies)
        val (cached, hashed) = store.load()
        assertEquals(copies, hashed)
        val grouped = FileGroups(hashed, cached)
        assertEquals(2, grouped.members(hashed.first()).size)
        val split = grouped.change(hashed, split = true)
        store.save(split, hashed)
        assertEquals(1, FileGroups(hashed, store.load().first).members(hashed.first()).size)
        val manual = FileGroups(files, split).change(files, split = false)
        store.save(manual, files)
        assertEquals(2, FileGroups(files, store.load().first).members(files.first()).size)
    }
}
