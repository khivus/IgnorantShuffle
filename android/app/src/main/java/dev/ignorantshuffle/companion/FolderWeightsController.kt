package dev.ignorantshuffle.companion

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.Executors

/** Only indexes and file links are cached privately. Track weights live in each music root. */
class FolderWeightsController(context: Context, private val event: (String) -> Unit, private val changed: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val store = MusicFolderStore(context)
    private val identification = context.getSharedPreferences("identification", Context.MODE_PRIVATE)
    private var matcher = LibraryMatcher(emptyList())
    var config by mutableStateOf(FolderConfig()); private set
    var files by mutableStateOf(emptyList<LibraryFile>()); private set
    var values by mutableStateOf(emptyMap<String, Map<String, Double>>()); private set
    var adjustments by mutableStateOf(emptyMap<String, Map<String, Double>>()); private set
    var busy by mutableStateOf(true); private set
    var error by mutableStateOf<String?>(null); private set
    var status by mutableStateOf("Loading music folders"); private set
    val active get() = config.roots.isNotEmpty()
    val blocked get() = busy || error != null
    private data class ImportRequest(val root: String?, val text: String)
    private var pendingImport: ImportRequest? = null
    private data class Snapshot(val config: FolderConfig, val files: List<LibraryFile>,
        val values: Map<String, Map<String, Double>>, val note: String, val checkCopies: Boolean = false)

    init {
        worker.execute {
            try {
                val saved = store.load()
                handler.post { config = saved.first; files = saved.second; matcher = LibraryMatcher(files, config) }
                complete(Snapshot(saved.first, saved.second, readRoots(saved.first), "Music folders loaded", checkCopies = true))
            } catch (e: Exception) { failed("Load music folders", e) }
        }
    }
    private fun readRoots(config: FolderConfig) = config.roots.associate { root ->
        root.uri to SharedWeightFile.read(store.documents(Uri.parse(root.uri)))
    }
    private val observed = androidx.compose.runtime.mutableStateMapOf<String, AudioDetails>()
    fun forgetPlaybackDetails(keep: Set<String> = emptySet()) {
        observed.keys.toList().filterNot { it in keep }.forEach { observed.remove(it) }
    }
    fun details(track: Track) = observed[track.observationKey] ?: track.audio
    fun checked(track: Track) = observed[track.observationKey]?.durationMs != null
    private fun persist(next: FolderConfig) {
        if (next == config) return
        config = next
        val index = files
        worker.execute {
            try { store.save(next, index) }
            catch (e: Exception) { handler.post {
                status = "Could not save track links: ${e.message}"
                event(status)
                changed()
            } }
        }
    }

    fun acceptScan(samples: Map<Track, AudioDetails>): List<IdentifiedFile> {
        val updated = config.links.toMutableMap()
        val results = mutableListOf<IdentifiedFile>()
        for ((track, audio) in samples) {
            observed[track.observationKey] = audio
            val match = matcher.match(track, config.links, audio)
            val file = matcher.file(match) ?: continue
            if (!match.groupOnly) updated.updateLink(track, audio, file.id)
            results.add(IdentifiedFile(track.title, filePath(file), match.description, match.saved))
        }
        persist(config.copy(links = updated))
        return results
    }
    fun observe(track: Track, audio: AudioDetails): Boolean {
        val before = match(track)
        if (details(track) != audio) observed[track.observationKey] = audio
        val after = match(track)
        if (!blocked && !after.groupOnly && after.path != null && (track.playlistSlot != null || before.path == null)) {
            val id = matcher.file(after)?.id
            val owner = track.aimpLink ?: track.playlistSlot ?: track.linkKey
            if (id != null && (config.links[owner] != id ||
                    (config.links["alias:$owner"] == null && track.recordingKey(audio) != null))) {
                persist(config.withLink(track, audio, id))
            }
        }
        return before.root != after.root || before.path != after.path
    }
    fun hasLink(track: Track) = config.links.let {
        track.linkKey in it || track.key in it || (track.aimpLink ?: track.playlistSlot)?.let(it::containsKey) == true ||
            !it[track.recordingKey(details(track))].isNullOrEmpty()
    }
    fun match(track: Track) = matcher.match(track, config.links, details(track))
    fun filePath(file: LibraryFile): String {
        val label = config.roots.firstOrNull { it.uri == file.root }?.label.orEmpty()
        val root = if (config.roots.count { it.label == label } > 1) Uri.decode(file.root.substringAfterLast('/')) else label
        return "$root/${file.path}"
    }
    private fun fileLabel(file: LibraryFile) = listOf(filePath(file), file.details).filter { it.isNotBlank() }.joinToString(" · ")
    fun description(track: Track): String {
        val match = match(track)
        val file = matcher.file(match) ?: return match.description
        val members = matcher.groups.members(file)
        if (members.size == 1) return fileLabel(file)
        val weights = members.mapNotNull { values[it.root]?.get(it.path) }.distinct()
        val conflict = if (weights.size > 1) " · using lowest saved weight ${weights.min()}" else ""
        val label = if (match.groupOnly) "Shared weight" else fileLabel(file) + " · shared weight"
        return "$label (${members.size} files)$conflict"
    }
    fun members(track: Track) = matcher.file(match(track))?.let(matcher.groups::members).orEmpty()
    fun groupSize(file: LibraryFile) = matcher.groups.members(file).size
    private fun canonical(track: Track) = matcher.canonical(match(track))
    fun statisticsKey(track: Track): String = canonical(track).let {m ->m.path?.let {PortableStatistics.identity(m.root,it)}?:track.key}
    fun statisticsRoots(): Pair<List<StatisticsRoot>,(String,String,String)->FileMatch> {
        val snapshot=matcher;val links=config.links.toMap()
        return config.roots.map {StatisticsRoot(it.uri,store.documents(Uri.parse(it.uri),32*1024*1024))} to
            {key: String,title: String,artist: String ->snapshot.canonical(snapshot.match(key,null,title,artist,links))}
    }
    fun pickerFailed(exception: Throwable) { status = "Music-folder selection failed: ${exception.message}"; event(status); changed() }
    fun effective(tracks: List<Track>, unresolved: MutableList<Track>? = null,
        identities: MutableMap<String, String>? = null): Map<String, Double> = buildMap {
        tracks.forEach { track -> val match = match(track)
            if (match.path == null) unresolved?.add(track)
            matcher.file(match)?.let { file ->
                identities?.put(track.key, matcher.groups.leader(file).id)
                matcher.groups.weight(file, this@FolderWeightsController.values)?.let { put(track.key, it) }
            }
        }
    }
    fun adjustment(track: Track): Double? = canonical(track).let { m -> m.path?.let { adjustments[m.root]?.get(it)?.minus(1.0) } }
    fun seedAdjustments(scores: Map<Track,Double>) {
        val candidates=scores.mapNotNull { (track,score) ->
            val m=canonical(track);m.path?.let { Triple(m.root,it,score) }
        }.filter { (root,path,_) -> adjustments[root]?.containsKey(path)!=true }
        if(candidates.isEmpty())return
        worker.execute {
            try {
                for((root,rows) in candidates.groupBy { it.first }) {
                    val updated=SharedWeightFile.edit(SavedAdjustments.documents(store.documents(Uri.parse(root)))) { values ->
                        rows.forEach { (_,path,score) -> if(!values.containsKey(path))values[path]=1+score }
                    }
                    handler.post { adjustments=adjustments+(root to updated);changed() }
                }
            } catch(e: Exception) { failed("Save current smart adjustments",e) }
        }
    }
    fun editAdjustment(track: Track, value: Double?, fallback: Double, delta: Double = 0.0, limit: Double) {
        val match=canonical(track);val path=match.path ?: error("Link this track to a music file first")
        worker.execute {
            try {
                val docs=SavedAdjustments.documents(store.documents(Uri.parse(match.root)))
                val updated=SharedWeightFile.edit(docs) { entries ->
                    val old=entries[path]?.minus(1.0) ?: fallback
                    entries[path]=1.0+(value ?: SavedAdjustments.updated(old,delta,limit)).coerceIn(-limit,limit)
                }
                handler.post { adjustments=adjustments+(match.root to updated);changed() }
            } catch(e: Exception) { failed("Save smart adjustment",e) }
        }
    }
    private fun complete(snapshot: Snapshot) {
        val automatic = identification.getString("mode", null) == IdentificationMode.AUTOMATIC.name
        // Revalidate previously confirmed copies on reindex even after leaving Automatic mode.
        val previous = if (snapshot.checkCopies && !automatic) files.filter { it.digest != null }.mapTo(hashSetOf()) { it.id }
            else emptySet()
        val candidates = if (!snapshot.checkCopies) emptyList() else snapshot.files.filter {
            snapshot.config.groups[it.id] == null && (automatic || it.id in previous)
        }
        val sizes = candidates.groupingBy { it.bytes }.eachCount()
        val pending = candidates.filter { it.digest == null && it.bytes != null && sizes.getValue(it.bytes) > 1 }
        val checked = if (pending.isEmpty()) emptyMap() else {
            handler.post { status = "Checking ${pending.size} files for identical copies" }
            store.fingerprint(candidates).associateBy { it.id }
        }
        val unreadable = pending.count { checked[it.id]?.digest == null }
        val indexed = if (checked.isEmpty()) snapshot.files else snapshot.files.map { checked[it.id] ?: it }
        if (indexed != snapshot.files) store.save(snapshot.config, indexed)
        val nextMatcher = LibraryMatcher(indexed, snapshot.config)
        val learned=snapshot.config.roots.associate { root -> root.uri to SharedWeightFile.read(SavedAdjustments.documents(store.documents(Uri.parse(root.uri)))) }
        handler.post {
        adjustments=learned
        config = snapshot.config; files = indexed; values = snapshot.values
        matcher = nextMatcher; busy = false; error = null
        status = "${snapshot.note}; ${files.size} files; ${values.values.sumOf { it.size }} saved weights"
        if (unreadable > 0) status += " · $unreadable files could not be compared"
        event(status); changed()
        pendingImport?.let { request ->
            pendingImport = null
            try { importInto(request.root ?: config.root ?: error("Choose a music root for import"), request.text) }
            catch (e: Exception) { failed("Import weights", e) }
        }
    } }
    private fun failed(label: String, exception: Exception) { handler.post {
        if (pendingImport != null) event("Pending import was not applied because music-folder loading failed")
        pendingImport = null
        busy = false; error = "$label failed: ${exception.message}"
        status = "Weights preserved. Restore folder access or fix the weights file, then reload."
        event("FOLDER ERROR: $exception"); changed()
    } }
    private fun launch(label: String, action: () -> Snapshot) {
        if (busy) { event("Music-folder operation already in progress; skipped: $label"); return }
        busy = true; error = null; status = label; changed()
        worker.execute { try { complete(action()) } catch (e: Exception) { failed(label, e) } }
    }
    fun select(uri: Uri) = launch("Indexing music folder") {
        val id = DocumentsContract.getTreeDocumentId(uri)
        config.roots.filter { it.uri != uri.toString() }.forEach { root ->
            val other = Uri.parse(root.uri)
            val otherId = DocumentsContract.getTreeDocumentId(other)
            check(uri.authority != other.authority || (id != otherId && !id.startsWith("$otherId/") && !otherId.startsWith("$id/"))) {
                "Choose separate music roots; this folder overlaps an existing root"
            }
        }
        val indexed = store.scan(uri) { count -> handler.post { status = "Indexing music folder: $count audio files" } }
        val root = MusicRoot(uri.toString(), store.label(uri))
        val next = config.copy(roots = config.roots.filter { it.uri != root.uri } + root, transferRoot = root.uri)
        val allFiles = files.filter { it.root != root.uri } + indexed
        val weights = SharedWeightFile.edit(store.documents(uri)) { }
        store.save(next, allFiles)
        Snapshot(next, allFiles, values + (root.uri to weights), "Music folder added", checkCopies = true)
    }
    fun reload(rescan: Boolean = false) {
        // onResume can run before the initial load posts its result to the main
        // thread. That load already reads the files; do not start a second one.
        if (busy || config.roots.isEmpty()) return
        launch(if (rescan) "Reindexing music folders" else "Reloading weights") {
            val indexed = if (rescan) config.roots.flatMap { store.scan(Uri.parse(it.uri)) { count ->
                handler.post { status = "Indexing ${it.label}: $count audio files" }
            } } else files
            val weights = readRoots(config)
            if (rescan) store.save(config, indexed)
            Snapshot(config, indexed, weights, if (rescan) "Music folders reindexed" else "Weights reloaded", checkCopies = true)
        }
    }
    fun selectTransferRoot(root: String) = launch("Selecting import/export folder") {
        check(config.roots.any { it.uri == root })
        val next = config.copy(transferRoot = root); store.save(next, files)
        Snapshot(next, files, values, "Import/export folder selected")
    }
    fun removeRoot(root: String) = launch("Removing music folder") {
        val next = config.copy(roots = config.roots.filter { it.uri != root })
        val remaining = files.filter { it.root != root }
        store.save(next, remaining)
        Snapshot(next, remaining, values - root, "Folder removed; its weights file was kept")
    }
    fun link(track: Track, id: String?) {
        val audio = details(track)
        launch("Saving file link") {
            check(id == null || files.any { it.id == id }) { "Choose an indexed music file" }
            val next = config.withLink(track, audio, id)
            store.save(next, files)
            Snapshot(next, files, values, "File link saved")
        }
    }
    fun share(track: Track, ids: Set<String>) {
        val selected = files.filter { it.id in ids }
        if (selected.size < 2) return
        val audio = details(track)
        launch("Sharing weight") {
            val grouped = matcher.groups.change(selected, split = false)
            val index = LibraryMatcher(files, grouped)
            val resolved = index.file(index.match(track, grouped.links, audio))
            val next = if (resolved != null && index.groups.leader(resolved) == index.groups.leader(selected.first()))
                grouped else grouped.withLink(track, audio, selected.first().id)
            store.save(next, files)
            Snapshot(next, files, values, "Files share one shuffle weight")
        }
    }
    fun separate(track: Track) {
        val copies = members(track)
        if (copies.size < 2) return
        launch("Separating files") {
            val next = matcher.groups.change(copies, split = true)
            store.save(next, files)
            Snapshot(next, files, values, "Files now use independent weights")
        }
    }
    fun edit(track: Track, value: Double?) {
        val match = match(track)
        val path = match.path ?: error("Link this playlist entry to a music file first")
        val audio = details(track)
        val copies = members(track)
        val identified = if (!match.groupOnly && value != null && (track.playlistSlot != null || hasLink(track) ||
            matcher.match(track, config.links).path == null)) matcher.file(match) else null
        launch("Saving weight: $path") {
            val next = if (identified == null) config else config.withLink(track, audio, identified.id)
            if (next != config) store.save(next, files)
            val updated = editCopies(copies, value) { store.documents(Uri.parse(it)) }
            Snapshot(next, files, values + updated, "Weight saved for ${copies.size} file(s)")
        }
    }
    fun import(text: String) {
        PortableWeights.parse(text)
        // Returning from the file picker can trigger onResume's reload before
        // its input stream has been read. Keep the requested import and target.
        if (busy) {
            check(pendingImport == null) { "A weights import is already waiting for music-folder loading" }
            pendingImport = ImportRequest(config.root, text)
            event("Weights import waiting for the current music-folder operation")
            return
        }
        importInto(config.root ?: error("Choose a music root for import"), text)
    }
    private fun importInto(root: String, text: String) {
        check(config.roots.any { it.uri == root }) { "The import's music root is no longer configured" }
        launch("Replacing music-root weights file") {
            val updated = SharedWeightFile.replace(store.documents(Uri.parse(root)), text)
            Snapshot(config, files, values + (root to updated), "Weights file replaced")
        }
    }
    fun export(copy: (String) -> Unit) {
        val root = config.root ?: error("Choose a music root for export")
        launch("Copying music-root weights file") {
            copy(SharedWeightFile.text(store.documents(Uri.parse(root))))
            Snapshot(config, files, values, "Weights file exported")
        }
    }
}
