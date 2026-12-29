@file:Suppress("DEPRECATION")
package dev.ignorantshuffle.companion

import android.content.*
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.test.InstrumentationTestCase
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RelocationDeviceTest : InstrumentationTestCase() {
    // A real file-backed tree with path-based document IDs. No device storage permission needed.
    private fun contextFor(dir: File, music: File): ContextWrapper {
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                args: Array<out String>?, sort: String?): MatrixCursor {
                val parent = File(music, DocumentsContract.getDocumentId(uri).removePrefix("library"))
                return MatrixCursor(requireNotNull(projection)).apply {
                    requireNotNull(parent.listFiles()).forEach {
                        addRow(arrayOf("library/" + it.relativeTo(music).path, it.name,
                            if (it.isDirectory) Document.MIME_TYPE_DIR else if (it.extension == "wav") "audio/wav" else "text/plain",
                            it.length(), it.lastModified()))
                    }
                }
            }
            override fun openFile(uri: Uri, mode: String) = ParcelFileDescriptor.open(
                File(music, DocumentsContract.getDocumentId(uri).removePrefix("library/")), ParcelFileDescriptor.MODE_READ_ONLY)
            override fun getType(uri: Uri) = "audio/wav"
            override fun insert(uri: Uri, values: ContentValues?) = error("read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("read only")
        }
        val resolver = ContentResolver.wrap(provider)
        return object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir() = dir
            override fun getContentResolver() = resolver
        }
    }

    private class Documents(val root: File) : WeightDocuments {
        override fun names() = requireNotNull(root.list()).toList()
        override fun find(name: String) = name.takeIf { File(root, it).isFile }
        override fun read(id: String) = File(root, id).readText()
        override fun create(name: String) = name.also { check(File(root, it).createNewFile()) }
        override fun write(id: String, text: String) = File(root, id).writeText(text)
        override fun rename(id: String, name: String) = name.also { check(File(root, id).renameTo(File(root, it))) }
        override fun delete(id: String) { check(File(root, id).delete()) }
    }

    fun testForegroundKeepsWeightsAvailableDuringSync() {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val dir = File(instrumentation.targetContext.filesDir, "foreground-sync")
        dir.deleteRecursively()
        val music = File(dir, "Music").apply { mkdirs() }
        val context = contextFor(dir, music)
        val root = DocumentsContract.buildTreeDocumentUri("dev.ignorantshuffle.test", "library").toString()
        MusicFolderStore(context).save(FolderConfig(listOf(MusicRoot(root, "Music"))), emptyList())
        File(music, "Track.wav").writeBytes(ByteArray(100000) { it.toByte() })
        val weights = File(music, PortableWeights.FILENAME)
        weights.writeText(PortableWeights.write(mapOf("Track.wav" to 3.0)))
        val changes = LinkedBlockingQueue<String>()
        lateinit var folder: FolderWeightsController
        instrumentation.runOnMainSync {
            folder = FolderWeightsController(context, {}) {
                changes.add(if (folder.blocked) folder.status else folder.values[root]?.get("Track.wav").toString())
            }
        }
        assertEquals("3.0", changes.poll(15, TimeUnit.SECONDS))
        weights.writeText(PortableWeights.write(mapOf("Track.wav" to 0.0)))
        instrumentation.runOnMainSync {
            repeat(5) { folder.onForeground() }
            assertFalse(folder.blocked)
            assertEquals(3.0, folder.values[root]?.get("Track.wav"))
        }
        assertNull(changes.poll(500, TimeUnit.MILLISECONDS))
        instrumentation.runOnMainSync {
            repeat(3) { folder.onForeground(Long.MAX_VALUE) }
            assertFalse(folder.blocked)
        }
        assertEquals("0.0", changes.poll(15, TimeUnit.SECONDS))
        dir.deleteRecursively()
    }

    fun testAndroidFolderRename() = simulate("reverse")
    fun testCompletedMove() = simulate("complete")
    fun testDeletionFirst() = simulate("delete")
    fun testCreationFirst() = simulate("copy")
    fun testLateWindowsSnapshot() = simulate("late")

    private fun simulate(order: String) {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val dir = File(instrumentation.targetContext.filesDir, "sync-$order")
        dir.deleteRecursively()
        val music = File(dir, "Music").apply { mkdirs() }
        val docs = Documents(music)
        val context = contextFor(dir, music)
        val tree = DocumentsContract.buildTreeDocumentUri("dev.ignorantshuffle.test", "library")
        val root = tree.toString()
        val original = "Artist/Track.wav"
        val incoming = File(instrumentation.targetContext.filesDir, "sync-input")
        val external = File(incoming, "Track.wav").isFile
        val old = File(music, original).apply { parentFile!!.mkdirs() }
        if (external) incoming.resolve("Track.wav").copyTo(old)
        else old.writeBytes(ByteArray(100000) { it.toByte() })
        val windows = PortableStatistics().apply {
            put(PortableStat("win", kind="L", key=original, session="win", day="2026-01-01", plays=1, ms=30000))
        }
        val name = PortableStatistics.filename("windows")
        File(music, name).writeText(if (external) incoming.resolve(name).readText() else windows.text())
        fun scan(): LibraryFile? {
            val store = MusicFolderStore(context)
            val (cached, previous) = store.load()
            val config = if (cached.roots.isEmpty()) FolderConfig(listOf(MusicRoot(root, "Music")),
                links = mapOf("row" to "$root|$original")) else cached
            val scanned = store.scan(tree, previous) {}
            check(scanned.all { it.sample != null })
            val (next, files) = reconcileLocations(config, previous, scanned, readMoveHints(root, store.documents(tree)))
            store.save(next, files)
            return files.singleOrNull()
        }
        assertEquals(original, scan()?.path)
        val dest = File(music, "Moved/Track.wav").apply { parentFile!!.mkdirs() }
        val audio = old.readBytes()
        if (order == "delete") { check(old.delete()); assertNull(scan()) }
        if (order == "reverse") {
            check(dest.parentFile!!.delete())
            check(old.parentFile!!.renameTo(dest.parentFile!!))
        } else dest.writeBytes(audio)
        fun syncMoves() {
            val moves = "IgnorantShuffle.moves.windows.tsv"
            if (external) incoming.resolve(moves).copyTo(music.resolve(moves))
            else music.resolve(moves).writeText(PortableWeights.write(mapOf("Moved/Track.wav|$original" to audio.size.toDouble())))
        }
        if (order == "copy") syncMoves()
        if (order == "copy" || order == "late") {
            assertNull(scan())
            assertEquals(2, MusicFolderStore(context).load().second.map { it.id }.distinct().size)
        }
        if (order != "delete" && order != "reverse") check(old.delete())
        if (order == "late") {
            assertEquals("Moved/Track.wav", scan()?.storagePath)
            syncMoves()
        }
        assertEquals(original, scan()?.storagePath)
        val (saved, files) = MusicFolderStore(context).load()
        publishMoveHints(root, docs, "android", files)
        val hints = readMoveHints(root, docs)
        assertTrue(hints.contains(MoveHint(root, "Moved/Track.wav", original, audio.size.toLong())))
        val matcher = LibraryMatcher(files, saved)
        val linked = matcher.match("row", null, "", "", saved.links)
        assertEquals("Moved/Track.wav", linked.path)
        val match = matcher.canonical(linked)
        val store = SharedStatisticsStore(File(dir, "cache"), "android")
        store.configure(listOf(StatisticsRoot(root, docs))) { _,_,_ -> match }
        val play = PortableStat("phone", kind="L", key="row", session="phone", day="2026-01-02", plays=1, ms=20000)
        repeat(2) {
            val records = store.sync(listOf(play), true)
            assertEquals(setOf(PortableStatistics.identity(root, original)), records.map { it.key }.toSet())
            assertEquals(2L, records.sumOf { it.plays })
            assertEquals(50000L, records.sumOf { it.ms })
        }
        check(File(music, PortableStatistics.filename("android")).isFile)
    }
}
