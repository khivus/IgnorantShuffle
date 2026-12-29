package dev.ignorantshuffle.companion

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    private val origin = statisticsDeviceOrigin(context)
    private val identification = context.getSharedPreferences("identification", Context.MODE_PRIVATE)
    private var matcher = LibraryMatcher(emptyList())
    var config by mutableStateOf(FolderConfig()); private set
    var files by mutableStateOf(emptyList<LibraryFile>()); private set
    var values by mutableStateOf(emptyMap<String, Map<String, Double>>()); private set
    private var adjustments by mutableStateOf(emptyMap<String, Map<String, SavedAdjustments.Value>>())
    var busy by mutableStateOf(true); private set
    var error by mutableStateOf<String?>(null); private set
    var status by mutableStateOf("Loading music folders"); private set
    val active get() = config.roots.isNotEmpty()
    val blocked get() = busy || error != null
    private data class ImportRequest(val root: String?, val text: String)
    private var pendingImport: ImportRequest? = null
    private var checkingFolders = false
    private var nextFolderCheck = 0L
    private fun deferFolderCheck() {
        nextFolderCheck = SystemClock.elapsedRealtime() + 60_000L
    }
    private data class Snapshot(val config: FolderConfig, val files: List<LibraryFile>,
        val values: Map<String, Map<String, Double>>, val note: String, val checkCopies: Boolean = false)

    init {
        worker.execute {
            try {
                val saved = store.load()
                handler.post { config = saved.first; files = saved.second; matcher = LibraryMatcher(files, config) }
                complete(refresh(saved.first, saved.second, false, "Music folders loaded"))
            } catch (e: Exception) { failed("Load music folders", e) }
        }
    }
    private fun readRoots(config: FolderConfig) = config.roots.associate { root ->
        root.uri to DeviceValues.effective(DeviceValues.read(store.documents(Uri.parse(root.uri)), "weights"))
    }
    private val observed = androidx.compose.runtime.mutableStateMapOf<String, AudioDetails>()
    fun forgetPlaybackDetails(keep: Set<String> = emptySet()) {
        observed.keys.toList().filterNot { it in keep }.forEach { observed.remove(it) }
    }
    fun details(track: Track) = observed[track.observationKey] ?: track.audio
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
    fun hasLink(track: Track) = match(track).saved || config.links.let {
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
        val weights = members.mapNotNull { values[it.storageRoot]?.get(it.storagePath) }.distinct()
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
    fun adjustment(track: Track): SavedAdjustments.Value? = canonical(track).let { m -> m.path?.let { adjustments[m.root]?.get(it) } }
    fun editAdjustment(track: Track, input: Double, mode: SavedAdjustments.Edit, limit: Double,
        saved: (SavedAdjustments.Value, SavedAdjustments.Value?) -> Unit) {
        val match=canonical(track);val path=match.path ?: error("Link this track to a music file first")
        worker.execute {
            try {
                val updated=SavedAdjustments.edit(store.documents(Uri.parse(match.root)),origin,path,input,mode,limit)
                handler.post {
                    val before=adjustments[match.root]?.get(path)
                    adjustments=adjustments+(match.root to updated)
                    changed()
                    saved(updated.getValue(path),before)
                }
            } catch(e: Exception) { failed("Save smart adjustment",e) }
        }
    }
    private fun readAdjustments(current: FolderConfig) = current.roots.associate { root ->
        root.uri to SavedAdjustments.read(store.documents(Uri.parse(root.uri)), origin)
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
        var moveSyncPending = false
        if (snapshot.checkCopies) for (root in snapshot.config.roots) {
            try { publishMoveHints(root.uri, store.documents(Uri.parse(root.uri)), origin, indexed) }
            catch (_: Exception) { moveSyncPending = true }
        }
        val nextMatcher = LibraryMatcher(indexed, snapshot.config)
        val learned = readAdjustments(snapshot.config)
        handler.post {
        if (snapshot.checkCopies) deferFolderCheck()
        adjustments=learned
        config = snapshot.config; files = indexed; values = snapshot.values
        matcher = nextMatcher; busy = false; error = null
        status = "${snapshot.note}; ${files.size} files; ${values.values.sumOf { it.size }} saved weights"
        if (moveSyncPending) status += " · move sync pending; reload after restoring folder access"
        if (unreadable > 0) status += " · $unreadable files could not be compared"
        event(status); changed()
        pendingImport?.let { request ->
            pendingImport = null
            try { importInto(request.root ?: config.root ?: error("Choose a music root for import"), request.text) }
            catch (e: Exception) { failed("Import weights", e) }
        }
    } }
    private fun failed(label: String, exception: Exception) { handler.post { reportFailure(label, exception) } }
    private fun reportFailure(label: String, exception: Throwable) {
        if (pendingImport != null) event("Pending import was not applied because music-folder loading failed")
        pendingImport = null
        busy = false; error = "$label failed: ${exception.message}"
        status = "Weights preserved. Restore folder access or fix the weights file, then reload."
        event("FOLDER ERROR: $exception"); changed()
    }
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
        val weights = DeviceValues.effective(DeviceValues.read(store.documents(uri), "weights"))
        val (updated, relocated) = reconcileLocations(next, files, allFiles)
        store.save(updated, relocated)
        Snapshot(updated, relocated, values + (root.uri to weights), "Music folder added", checkCopies = true)
    }
    private fun readSnapshot(current: FolderConfig, previous: List<LibraryFile>, rescan: Boolean, note: String,
        showProgress: Boolean): Snapshot {
        val scanned = current.roots.flatMap { root ->
            store.scan(Uri.parse(root.uri), if (rescan) emptyList() else previous) { count ->
                if (showProgress) handler.post { status = "Indexing ${root.label}: $count audio files" }
            }
        }
        val hints = current.roots.flatMap { root ->
            readMoveHints(root.uri, store.documents(Uri.parse(root.uri)))
        }
        val (next, indexed) = reconcileLocations(current, previous, scanned, hints)
        val weights = readRoots(next)
        return Snapshot(next, indexed, weights, note, checkCopies = true)
    }
    private fun refresh(current: FolderConfig, previous: List<LibraryFile>, rescan: Boolean, note: String): Snapshot {
        val snapshot = readSnapshot(current, previous, rescan, note, showProgress = true)
        if (current != snapshot.config || previous != snapshot.files) store.save(snapshot.config, snapshot.files)
        return snapshot
    }

    fun onForeground(now: Long = SystemClock.elapsedRealtime()) {
        if (busy || checkingFolders || !active) return
        if (error != null) return reload()
        if (now < nextFolderCheck) return

        // Keep the current roll and end timer live while checking for synced changes.
        val current = config
        val previous = files
        checkingFolders = true
        worker.execute {
            val result = runCatching {
                val snapshot = readSnapshot(current, previous, false, "Weights reloaded", showProgress = false)
                snapshot to readAdjustments(current)
            }
            handler.post {
                checkingFolders = false
                // A user operation or a newly learned link takes precedence over this scan.
                if (busy || config !== current || files !== previous) return@post
                val (snapshot, learned) = result.getOrElse {
                    reportFailure("Check music folders", it)
                    return@post
                }
                if (snapshot.config != current || snapshot.files != previous) {
                    launch("Updating music folders") {
                        store.save(snapshot.config, snapshot.files)
                        snapshot
                    }
                    return@post
                }
                deferFolderCheck()
                if (values != snapshot.values || adjustments != learned) {
                    values = snapshot.values
                    adjustments = learned
                    status = "Synced weights updated; ${files.size} files; ${values.values.sumOf { it.size }} saved weights"
                    event(status)
                    changed()
                }
            }
        }
    }
    fun reload(rescan: Boolean = false) {
        // onResume can run before the initial load posts its result to the main
        // thread. That load already reads the files; do not start a second one.
        if (busy || config.roots.isEmpty()) return
        launch(if (rescan) "Reindexing music folders" else "Reloading weights") {
            refresh(config, files, rescan, if (rescan) "Music folders reindexed" else "Weights reloaded")
        }
    }
    fun selectTransferRoot(root: String) = launch("Selecting import/export folder") {
        check(config.roots.any { it.uri == root })
        val next = config.copy(transferRoot = root); store.save(next, files)
        Snapshot(next, files, values, "Import/export folder selected")
    }
    fun removeRoot(root: String) = launch("Removing music folder") {
        val next = config.copy(roots = config.roots.filter { it.uri != root },
            missing = config.missing.filter { it.root != root && it.storageRoot != root })
        val remaining = files.filter { it.root != root }.map {
            if (it.storageRoot == root) it.copy(originalRoot = null, originalPath = null) else it
        }
        store.save(next, remaining)
        Snapshot(next, remaining, values - root, "Folder removed; its weights file was kept")
    }
    fun link(track: Track, id: String?) {
        val audio = details(track)
        launch("Saving file link") {
            check(id == null || files.any { it.id == id }) { "Choose an indexed music file" }
            val next = config.withManualLink(track, audio, id)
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
            val updated = editCopies(copies, value, origin) { store.documents(Uri.parse(it)) }
            Snapshot(next, files, values + updated, "Weight saved for ${copies.size} file(s)")
        }
    }
    fun import(text: String) {
        PortableWeights.parse(text)
        // Keep the requested import and target during a folder operation.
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
            val docs = store.documents(Uri.parse(root))
            val before = DeviceValues.read(docs, "weights")
            val edits = before.keys.associateWith<String, Double?> { null } + PortableWeights.parse(text)
            DeviceValues.publish(docs, "weights", origin, DeviceValues.weightChanges(before, edits))
            val updated = DeviceValues.effective(DeviceValues.read(docs, "weights"))
            Snapshot(config, files, values + (root to updated), "Weights file replaced")
        }
    }
    fun export(copy: (String) -> Unit) {
        val root = config.root ?: error("Choose a music root for export")
        launch("Copying music-root weights file") {
            copy(PortableWeights.write(DeviceValues.effective(DeviceValues.read(store.documents(Uri.parse(root)), "weights"))))
            Snapshot(config, files, values, "Weights file exported")
        }
    }
}
