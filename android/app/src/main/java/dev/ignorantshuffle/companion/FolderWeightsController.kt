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
        val values: Map<String, Map<String, Double>>, val note: String)

    init {
        worker.execute {
            try {
                val saved = store.load()
                handler.post { config = saved.first; files = saved.second; matcher = LibraryMatcher(files) }
                complete(Snapshot(saved.first, saved.second, readRoots(saved.first), "Music folders loaded"))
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
            updated.updateLink(track, audio, file.id)
            results.add(IdentifiedFile(track.title, filePath(file), match.description, match.saved))
        }
        persist(config.copy(links = updated))
        return results
    }
    fun observe(track: Track, audio: AudioDetails): Boolean {
        val before = match(track)
        if (details(track) != audio) observed[track.observationKey] = audio
        val after = match(track)
        if (!blocked && after.path != null && (track.playlistSlot != null || before.path == null)) {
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
        return matcher.file(match)?.let(::fileLabel) ?: match.description
    }
    fun statisticsKey(track: Track): String = match(track).let {m ->m.path?.let {PortableStatistics.identity(m.root,it)}?:track.key}
    fun statisticsRoots(): Pair<List<StatisticsRoot>,(String,String,String)->FileMatch> {
        val snapshot=LibraryMatcher(files);val links=config.links.toMap()
        return config.roots.map {StatisticsRoot(it.uri,store.documents(Uri.parse(it.uri),32*1024*1024))} to
            {key: String,title: String,artist: String ->snapshot.match(key,null,title,artist,links)}
    }
    fun pickerFailed(exception: Throwable) { status = "Music-folder selection failed: ${exception.message}"; event(status); changed() }
    fun effective(tracks: List<Track>, unresolved: MutableList<Track>? = null): Map<String, Double> = buildMap {
        tracks.forEach { track -> val match = match(track)
            if (match.path == null) unresolved?.add(track)
            match.path?.let { this@FolderWeightsController.values[match.root]?.get(it) }?.let { put(track.key, it) }
        }
    }
    fun adjustment(track: Track): Double? = match(track).let { m -> m.path?.let { adjustments[m.root]?.get(it)?.minus(1.0) } }
    fun seedAdjustments(scores: Map<Track,Double>) {
        val candidates=scores.mapNotNull { (track,score) ->
            val m=match(track);m.path?.let { Triple(m.root,it,score) }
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
        val match=match(track);val path=match.path ?: error("Link this track to a music file first")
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
        val learned=snapshot.config.roots.associate { root -> root.uri to SharedWeightFile.read(SavedAdjustments.documents(store.documents(Uri.parse(root.uri)))) }
        handler.post {
        adjustments=learned
        config = snapshot.config; files = snapshot.files; values = snapshot.values
        matcher = LibraryMatcher(files); busy = false; error = null
        status = "${snapshot.note}; ${files.size} files; ${values.values.sumOf { it.size }} saved weights"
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
        Snapshot(next, allFiles, values + (root.uri to weights), "Music folder added")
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
            Snapshot(config, indexed, weights, if (rescan) "Music folders reindexed" else "Weights reloaded")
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
    fun edit(track: Track, value: Double?) {
        val match = match(track)
        val path = match.path ?: error("Link this playlist entry to a music file first")
        val audio = details(track)
        val identified = if (value != null && (track.playlistSlot != null || hasLink(track) ||
            matcher.match(track, config.links).path == null)) matcher.file(match) else null
        launch("Saving weight: $path") {
            val next = if (identified == null) config else config.withLink(track, audio, identified.id)
            if (next != config) store.save(next, files)
            val updated = SharedWeightFile.edit(store.documents(Uri.parse(match.root))) { if (value == null) it.remove(path) else it[path] = value }
            Snapshot(next, files, values + (match.root to updated), "Weight saved in music root")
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
