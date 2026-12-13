@file:Suppress("DEPRECATION")
package dev.ignorantshuffle.companion

import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File

class TrackLinksDeviceTest : InstrumentationTestCase() {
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
    }
}
