package dev.ignorantshuffle.companion

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PortableStatisticsTest {
    private fun play(id: String="android",ms: Long=30000)=PortableStat("$id/l/2026-11-10",kind="L",key="Artist/Track.flac",title="Track, \"quoted\"",artist="Artist",session=id,day="2026-11-10",started=1000,updated=ms+1000,ms=ms,plays=1)
    private class Documents: WeightDocuments {
        val files=linkedMapOf(PortableWeights.FILENAME to "# weights kept unchanged\n5\tArtist/Track.flac\n")
        var failWrites=false
        var writes=0
        override fun names()=files.keys.toList()
        override fun find(name: String)=name.takeIf {it in files}
        override fun read(id: String)=requireNotNull(files[id])
        override fun create(name: String): String {check(name !in files);files[name]="";return name}
        override fun write(id: String,text: String) {check(!failWrites);writes++;files[id]=text}
        override fun rename(id: String,name: String): String {check(name !in files);files[name]=requireNotNull(files.remove(id));return name}
        override fun delete(id: String) {check(files.remove(id)!=null)}
    }
    @Test fun movedTrackKeepsLinksWeightsAndOneHistoryAcrossRepeatedMoves() {
        val docs = Documents()
        val root = "music"
        val file = LibraryFile("Artist/Track.flac", "content://old", "Track", "Artist", root, 100, sample = "unique")
        val config = FolderConfig(listOf(MusicRoot(root, "Music"), MusicRoot("second", "Second")),
            links = mapOf("row" to file.id), groups = mapOf(file.id to ""))
        val (after, moved) = reconcileLocations(config, listOf(file),
            listOf(file.copy(path = "Renamed/Track.flac", uri = "content://new")))
        val (gap, _) = reconcileLocations(after, moved, emptyList())
        val (next, files) = reconcileLocations(gap, emptyList(),
            listOf(file.copy(root = "second", path = "single.flac", uri = "content://single")))
        val matcher = LibraryMatcher(files, next)
        val match = matcher.match("row", null, "", "", next.links)
        assertEquals("single.flac", match.path)
        assertEquals(file.id, matcher.file(match)?.id)
        assertEquals("", next.groups[files.single().id])
        val key = matcher.canonical(match)
        assertEquals(file.path, key.path)
        assertEquals(root, key.root)
        val weights = editCopies(files, 0.0, "android") { assertEquals(root, it); docs }
        assertEquals(0.0, matcher.groups.weight(files.single(), weights)!!, 0.0)
        val dir = Files.createTempDirectory("relocated").toFile()
        try {
            val store = SharedStatisticsStore(dir, "android")
            store.configure(listOf(StatisticsRoot(root, docs))) { _,_,_ -> key }
            val first = play().copy(key = PortableStatistics.identity(root, file.path))
            store.sync(listOf(first), true)
            val records = store.sync(listOf(first, play("after").copy(key = "row")), true)
            assertEquals(setOf(first.key), records.map { it.key }.toSet())
            assertEquals(2L, records.sumOf { it.plays }.toLong())
        } finally { dir.deleteRecursively() }
    }

    @Test fun samplesRejectShortReadsAndAmbiguousMovesDoNotStealLinks() {
        val bytes = ByteArray(60000) { it.toByte() }
        val sample = relocationSample(60000, bytes.inputStream())
        assertNotNull(sample)
        assertNull(relocationSample(60001, bytes.inputStream()))
        bytes[30000]++
        assertNotEquals(sample, relocationSample(60000, bytes.inputStream()))
        val file = LibraryFile("old.mp3", "content://old", "Song", "", "music", 60000, sample = sample)
        val config = FolderConfig(listOf(MusicRoot("music", "Music")))
        val copy = file.copy(path = "copy.mp3")
        val other = file.copy(path = "other.mp3")
        for (scanned in listOf(listOf(file, copy), listOf(other, copy), listOf(copy.copy(sample = null)))) {
            val (_, indexed) = reconcileLocations(config, listOf(file), scanned)
            assertEquals(scanned.map { it.id }, indexed.map { it.id })
        }
        val (_, moved) = reconcileLocations(config, listOf(file), listOf(copy))
        val (_, reused) = reconcileLocations(config, moved, listOf(file.copy(sample = "different"), copy))
        assertEquals(file.id, reused.last().id)
        assertNotEquals(file.id, reused.first().id)
    }

    @Test fun cppGoldenFileAndUnicodeRoundTrip() {
        val text=requireNotNull(javaClass.classLoader?.getResource("portable-statistics.tsv")).readText(Charsets.UTF_8)
        val ledger=PortableStatistics.parse(text)
        assertEquals(2,ledger.active().size);assertEquals(70000L,ledger.active().sumOf {it.ms})
        ledger.put(play("emoji").copy(title="Музыка 🎵\n\t",key="Музыка/🎵.flac"))
        assertEquals(ledger.records,PortableStatistics.parse(ledger.text()).records)
    }
    @Test fun revisionsMergingConflictsAndClearAreDeterministic() {
        val a=PortableStatistics();val b=PortableStatistics();a.put(play());a.put(play(ms=40000));b.put(play("windows"))
        a.merge(b);a.merge(b);assertEquals(2,a.active().sumOf {it.plays}.toInt())
        b.merge(a);assertEquals(a.records,b.records)
        assertThrows(IllegalArgumentException::class.java) {a.merge(play().copy(revision=2,ms=50000))}
        a.clear("android",50000);b.put(play(ms=60000));a.merge(b);assertTrue(a.active().isEmpty())
        a.put(play("offline-new"));assertEquals(1,a.active().size)
        assertThrows(IllegalArgumentException::class.java) {a.put(play("bad").copy(key="../outside"))}
    }
    @Test fun twoDeviceSidecarsCombineWithoutOverwritingWeightsOrDoubleCountingAndClearPropagates() {
        val docs=Documents();val weights=docs.files[PortableWeights.FILENAME]
        val dir=Files.createTempDirectory("statistics-sync-test").toFile()
        try {
            val a=SharedStatisticsStore(java.io.File(dir,"a"),"android")
            val b=SharedStatisticsStore(java.io.File(dir,"b"),"windows")
            val resolve: (String,String,String)->FileMatch={_,_,_->FileMatch("Artist/Track.flac","Fixture","music-root")}
            a.configure(listOf(StatisticsRoot("music-root",docs)),resolve);b.configure(listOf(StatisticsRoot("music-root",docs)),resolve)
            a.sync(listOf(play()),true)
            val merged=b.sync(listOf(play("windows",40000)),true)
            assertEquals(70000L,merged.sumOf {it.ms});assertEquals(2,merged.sumOf {it.plays}.toInt())
            assertEquals(2,a.sync(listOf(play()),true).size);assertEquals(weights,docs.files[PortableWeights.FILENAME])
            assertEquals(2,docs.files.keys.count(PortableStatistics::shard))
            a.clear();assertTrue(b.sync(listOf(play("windows",40000)),true).isEmpty())
            assertEquals(1,b.sync(listOf(play("windows",40000),play("offline-new")),true).size)
        } finally {dir.deleteRecursively()}
    }
    @Test fun failedSharedWritePreservesExistingFilesAndRetriesPendingObservations() {
        val docs=Documents();val dir=Files.createTempDirectory("statistics-pending-test").toFile()
        try {
            val store=SharedStatisticsStore(dir,"android")
            store.configure(listOf(StatisticsRoot("root",docs))) {_,_,_->FileMatch("Artist/Track.flac","Fixture","root")}
            store.sync(listOf(play()),true)
            val original=docs.files[PortableStatistics.filename("android")]
            docs.failWrites=true;store.sync(listOf(play(ms=40000)),true)
            assertEquals(original,docs.files[PortableStatistics.filename("android")]);assertTrue(store.status.contains("pending"))
            docs.failWrites=false;store.sync(listOf(play(ms=40000)),true)
            assertEquals(40000L,PortableStatistics.parse(requireNotNull(docs.files[PortableStatistics.filename("android")])).active().single().ms)
        } finally {dir.deleteRecursively()}
    }
    @Test fun unlinkedLegacyHistoryStaysPendingAndMigratesOnceWhenLinked() {
        val docs=Documents();val dir=Files.createTempDirectory("statistics-migration-test").toFile()
        try {
            val store=SharedStatisticsStore(dir,"android")
            assertEquals(1,store.sync(listOf(play()),true).size)
            store.configure(listOf(StatisticsRoot("root",docs))) {_,_,_->FileMatch("Artist/Track.flac","Linked","root")}
            repeat(3) {assertEquals(1,store.sync(listOf(play()),true).size)}
            assertEquals(1,PortableStatistics.parse(requireNotNull(docs.files[PortableStatistics.filename("android")])).active().size)
            assertEquals("root" to "Artist/Track.flac",PortableStatistics.location(store.records(listOf(play())).single().key))
        } finally {dir.deleteRecursively()}
    }
    @Test fun frequentObservationsPublishInBatchesAndUnchangedCachesAreNotReplaced() {
        val docs=Documents();val dir=Files.createTempDirectory("statistics-batch-test").toFile()
        var now=0L
        try {
            val store=SharedStatisticsStore(dir,"android") {now}
            store.configure(listOf(StatisticsRoot("root",docs))) {_,_,_->FileMatch("Artist/Track.flac","Fixture","root")}
            store.sync(listOf(play()))
            assertEquals(1,docs.writes)
            // Set a distinctive timestamp, so no sleep or filesystem timestamp resolution is needed.
            dir.listFiles()!!.forEach {assertTrue(it.setLastModified(1000000L))}
            store.sync(listOf(play()),true)
            assertEquals(1,docs.writes)
            assertTrue(dir.listFiles()!!.all {it.lastModified()==1000000L})
            now=119999;assertEquals(40000L,store.sync(listOf(play(ms=40000))).single().ms)
            assertEquals(1,docs.writes)
            now=120000;store.sync(listOf(play(ms=50000)))
            assertEquals(2,docs.writes)
            assertEquals(50000L,PortableStatistics.parse(docs.read(PortableStatistics.filename("android"))).active().single().ms)
            store.sync(listOf(play(ms=60000)),true)
            assertEquals(3,docs.writes)
        } finally {dir.deleteRecursively()}
    }
}
