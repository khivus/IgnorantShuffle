package dev.ignorantshuffle.companion

import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/** Windows-compatible UTF-8 TSV. Preserve unknown/legacy keys when editing. */
object PortableWeights {
    const val FILENAME = "IgnorantShuffle.weights.tsv"
    private val decimal = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
    fun parse(text: String): Map<String, Double> = linkedMapOf<String, Double>().apply {
        text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
            val line = raw.removeSuffix("\r")
            if (line.isEmpty() || line.startsWith('#')) return@forEachIndexed
            val parts = line.split('\t', limit = 2)
            require(parts.size == 2 && decimal.matches(parts[0].trim())) { "Line ${index + 1}: expected weight<TAB>track" }
            val value = parts[0].trim().toDoubleOrNull()
            require(value != null && value.isFinite() && value >= 0) { "Line ${index + 1}: invalid weight" }
            require(parts[1].isNotEmpty() && parts[1].none { it == '\t' || it == '\r' || it == '\n' || it == '\u0000' }) {
                "Line ${index + 1}: invalid track key"
            }
            put(parts[1], value)
        }
    }
    fun write(values: Map<String, Double>): String = buildString {
        appendLine("# IgnorantShuffle weights v1: weight<TAB>track (UTF-8)")
        values.toSortedMap().forEach { (path, value) -> appendLine("$value\t$path") }
    }.also { require(parse(it) == values) { "Invalid portable weights" } }

    fun relative(path: String): Boolean = path.isNotEmpty() && !path.startsWith('/') &&
        path.none { it == '\\' || it == ':' || it == '\t' || it == '\r' || it == '\n' || it == '\u0000' } &&
        path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
}

data class MusicRoot(val uri: String, val label: String)
fun readableSize(bytes: Long): String {
    if (bytes < 1000) return "$bytes B"
    val (unit, divisor) = when {
        bytes >= 1_000_000_000 -> "GB" to 1_000_000_000.0
        bytes >= 1_000_000 -> "MB" to 1_000_000.0
        else -> "KB" to 1000.0
    }
    return String.format(Locale.ROOT, "%.2f %s", bytes / divisor, unit)
}

data class AudioDetails(val durationMs: Long? = null, val album: String = "", val artist: String = "", val uri: String? = null)

data class LibraryFile(val path: String, val uri: String, val title: String, val artist: String, val root: String = "",
    val bytes: Long? = null, val durationMs: Long? = null, val album: String = "", val year: String = "", val bitrate: Long? = null,
    val digest: String? = null, val sample: String? = null, val modified: Long? = null,
    val originalRoot: String? = null, val originalPath: String? = null) {
    val details get() = listOfNotNull(
        durationMs?.let { String.format(Locale.ROOT, "%d:%02d", it / 60000, it / 1000 % 60) },
        bytes?.let(::readableSize), bitrate?.let { "${(it + 500) / 1000} kbps" }
    ).joinToString(" · ")
    val storageRoot get() = originalRoot ?: root
    val storagePath get() = originalPath ?: path
    val id get() = if (storageRoot.isEmpty()) storagePath else "$storageRoot|$storagePath"
}
data class FileMatch(val path: String?, val description: String, val root: String = "", val saved: Boolean = false, val groupOnly: Boolean = false)
data class FolderConfig(val roots: List<MusicRoot> = emptyList(), val links: Map<String, String> = emptyMap(),
    val transferRoot: String? = null, val groups: Map<String, String> = emptyMap(), val missing: List<LibraryFile> = emptyList()) {
    val root get() = transferRoot?.takeIf { selected -> roots.any { it.uri == selected } } ?: roots.firstOrNull()?.uri
    val label get() = roots.firstOrNull { it.uri == root }?.label ?: "No music folders selected"
}

// Stored alongside legacy links in music-folder.json. A recording shared by
// conflicting choices is ambiguous and must never override a row-specific choice.
fun FolderConfig.withLink(track: Track, details: AudioDetails, id: String?): FolderConfig {
    val updated = links.toMutableMap()
    updated.updateLink(track, details, id)
    return copy(links = updated)
}

internal fun MutableMap<String, String>.updateLink(track: Track, details: AudioDetails, id: String?) {
    val updated = this
    val exact = track.linkKey.takeUnless { track.sessionOnly }
    val slot = if (track.aimpLink == null) track.playlistSlot else null
    val owner = track.aimpLink ?: slot ?: exact ?: return
    val previous = updated[owner] ?: exact?.let { updated[it] }
    val oldEvidence = updated.remove("alias:$owner")
    // Editing before playback must not discard details learned on a previous run.
    val evidence = track.recordingKey(details) ?: oldEvidence
    if (oldEvidence != null && (id == null || oldEvidence == evidence) && updated[oldEvidence] == previous)
        updated.remove(oldEvidence)
    if (!track.sessionOnly) updated.remove(track.key)
    for (key in listOfNotNull(slot, exact, track.aimpLink)) {
        if (id == null) updated.remove(key) else updated[key] = id
    }
    if (evidence != null) {
        val existing = updated[evidence]
        if (id == null) {
            if (existing == previous || previous == null) updated.remove(evidence)
        } else {
            updated["alias:$owner"] = evidence
            updated[evidence] = if (existing == null || existing == id) id else ""
        }
    }
}

// Compare Android external-storage document IDs across tree/document and file URIs.
private fun storagePath(value: String): String? {
    if (value.startsWith("/")) return value
    if (!value.startsWith("file:") && !value.startsWith("content:")) return null
    val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return null
    if (uri.scheme == "file") return uri.path
    if (uri.authority != "com.android.externalstorage.documents") return null
    val id = uri.path?.substringAfter("/document/", "") ?: return null
    if (':' !in id) return null
    val volume = id.substringBefore(':')
    val prefix = if (volume == "primary") "/storage/emulated/0" else "/storage/$volume"
    return "$prefix/${id.substringAfter(':')}"
}

private fun normalizedName(value: String) = Normalizer.normalize(value.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)

// Manual decisions survive an AIMP reimport even if the row had no playback details.
// An empty value suppresses legacy recovery after the user clears a choice.
fun FolderConfig.withManualLink(track: Track, details: AudioDetails, id: String?): FolderConfig {
    val next = withLink(track, details, id)
    val title = normalizedName(track.title)
    if (title.isEmpty()) return next
    return next.copy(links = next.links + ("manual:$title" to id.orEmpty()))
}

class LibraryMatcher(files: List<LibraryFile>, private val config: FolderConfig = FolderConfig()) {
    val groups = FileGroups(files, config)
    fun canonical(match: FileMatch): FileMatch {
        val leader = file(match)?.let(groups::leader) ?: return match
        return match.copy(path = leader.storagePath, root = leader.storageRoot)
    }
    private val paths = files.associateBy { it.id }
    private val locationsByPath = files.associateBy { it.root to it.path }
    fun file(match: FileMatch) = match.path?.let { locationsByPath[match.root to it] }
    private val uris = files.groupBy { it.uri }
    private val locations = files.mapNotNull { file -> storagePath(file.uri)?.let { it to file } }
        .groupBy({ it.first }, { it.second })
    private val linkedIds = config.links.values.toHashSet()
    // Index both labels AIMP can show before and after loading the tags. A
    // collision anywhere in the library disables this fallback for that name.
    private val uniqueNames = buildMap<String, LibraryFile?> {
        for (file in files) {
            val name = file.path.substringAfterLast('/')
            for (label in setOf(file.title, name, name.substringBeforeLast('.'))) {
                val key = normalizedName(label)
                if (key.isNotEmpty() && get(key) != file) put(key, if (containsKey(key)) null else file)
            }
        }
    }

    private fun LibraryFile.matchesName(name: String) =
        normalizedName(title).contains(name) || normalizedName(path.substringAfterLast('/')).contains(name)

    private fun recover(track: Track, links: Map<String, String>, details: AudioDetails): FileMatch? {
        val name = normalizedName(track.title)
        val manual = links["manual:$name"]
        val file = if (name in uniqueNames) uniqueNames[name] ?: return null else {
            // AIMP may omit a track-number prefix present in the only matching filename.
            val chosen = paths[manual] ?: return null
            if (!chosen.matchesName(name) || paths.values.any { it != chosen && it.matchesName(name) }) return null
            chosen
        }
        if (manual != null && manual != file.id) return null
        if (manual == null) {
            if (file.id !in linkedIds) return null
            val artist = details.artist.ifBlank { track.artist }
            if (artist.isNotBlank() && file.artist.isNotBlank() && normalizedName(artist) != normalizedName(file.artist)) return null
        }
        if (track.bytes != null && file.bytes != null && track.bytes != file.bytes) return null
        val duration = details.durationMs
        if (duration != null && duration > 0 && file.durationMs != null &&
            kotlin.math.abs(file.durationMs - duration) > 1000) return null
        return FileMatch(file.path, "Previously selected file", file.root, saved = true)
    }
    private fun metadata(title: String, artist: String) = normalizedName(title) to normalizedName(artist)
    private val tags = files.filter { it.title.isNotBlank() }.groupBy { metadata(it.title, it.artist) }
    private val titles = files.groupBy { normalizedName(it.title) }
    private fun saved(id: String) = paths[id]?.let { FileMatch(it.path, "Saved match", it.root, saved = true) }
        ?: FileMatch(null, "Linked file is missing; link again")

    fun match(track: Track, links: Map<String, String>, details: AudioDetails = track.audio): FileMatch {
        if (links.isNotEmpty()) {
            (track.aimpLink?.let { links[it] } ?: links[track.linkKey] ?: links[track.key])?.let { return saved(it) }
            val slot = if (track.aimpLink == null) track.playlistSlot else null
            val row = slot?.let { links[it] }
            val evidence = track.recordingKey(details)
            val oldEvidence = slot?.let { links["alias:$it"] }
            // A sibling's first play cannot override an explicit choice made before playback.
            if (row != null && (evidence == null || oldEvidence == null || oldEvidence == evidence))
                return saved(row)
            if (evidence != null) {
                val recording = links[evidence]
                if (!recording.isNullOrEmpty() && config.groups[recording] != "") return saved(recording)
            }
        }
        val match = match(track.key,track.uri,track.title,track.artist,emptyMap(),track.bytes,track.mediaId,details)
        if (match.path != null || links.isEmpty()) return match
        return recover(track, links, details) ?: match
    }
    fun match(key: String,uri: String?,title: String,artist: String,links: Map<String,String>, bytes: Long? = null, mediaId: String? = null, details: AudioDetails = AudioDetails()): FileMatch {
        links[key]?.let {
            return saved(it)
        }
        val direct = uri?.let { uris[it] ?: locations[storagePath(it)] }
            ?: details.uri?.let { uris[it] ?: locations[storagePath(it)] }
            ?: mediaId?.let { uris[it] ?: locations[storagePath(it)] }
        if (direct?.size == 1) return FileMatch(direct.single().path, "Media URI", direct.single().root)
        if (title.isBlank()) return FileMatch(null, "Missing track title; link a file")
        val performer = details.artist.ifBlank { artist }
        val tagged = tags[metadata(title, performer)].orEmpty()
        val duration = details.durationMs?.takeIf { it > 0 }
        val byTitle = performer.isBlank() && titles[normalizedName(title)].orEmpty().size > 1 ||
            (performer.isBlank() || tagged.isEmpty()) && (duration != null || bytes != null)
        val candidates = if (byTitle) titles[normalizedName(title)].orEmpty().filter {
            performer.isBlank() || it.artist.isBlank() || normalizedName(it.artist) == normalizedName(performer)
        } else tagged
        if (candidates.isEmpty()) return FileMatch(null, when {
            titles[normalizedName(title)].isNullOrEmpty() -> "AIMP’s title differs from the indexed tags. Check the filename."
            performer.isBlank() -> "AIMP has not supplied the artist. Play this track or choose its file."
            else -> "AIMP’s artist differs from the indexed tags. Check the file."
        })
        // Unknown fields cannot rule out a competing file. Allow decoder rounding of up to one second.
        val possible = candidates.filter { file ->
            (bytes == null || file.bytes == null || file.bytes == bytes) &&
            (duration == null || file.durationMs == null || kotlin.math.abs(file.durationMs - duration) <= 1000) &&
            (details.album.isBlank() || file.album.isBlank() || normalizedName(file.album) == normalizedName(details.album))
        }
        if (possible.size > 1) {
            val leader = groups.leader(possible.first())
            if (possible.all { groups.leader(it) == leader })
                return FileMatch(leader.path, "Shared weight", leader.root, groupOnly = true)
        }
        val file = possible.singleOrNull()
        if (file != null) {
            val sizeMatch = bytes != null && file.bytes == bytes
            val durationMatch = duration != null && file.durationMs != null
            val albumMatch = details.album.isNotBlank() && file.album.isNotBlank()
            if (sizeMatch || durationMatch || (!byTitle && (albumMatch || candidates.size == 1))) {
                val reason = when {
                    sizeMatch -> "File size"
                    durationMatch -> "Playing time"
                    albumMatch -> "Album"
                    else -> "Unique title + artist match"
                }
                return FileMatch(file.path, reason, file.root)
            }
        }
        return FileMatch(null, if (possible.isEmpty()) "File details differ. Check the folder index."
            else "AIMP’s details don’t identify a single file.")
    }
}

/** Provider operations are isolated so replacement/rollback can be tested on the JVM. */
interface WeightDocuments {
    fun names(): List<String> = emptyList()
    fun find(name: String): String?
    fun read(id: String): String
    fun create(name: String): String
    fun write(id: String, text: String)
    fun rename(id: String, name: String): String
    fun delete(id: String)
}

object SharedWeightFile {
    private const val BACKUP = "${PortableWeights.FILENAME}.bak"
    fun read(documents: WeightDocuments): Map<String, Double> {
        val id = documents.find(PortableWeights.FILENAME)
        check(id != null || documents.find(BACKUP) == null) { "Shared file is missing but its .bak exists; restore the backup before reloading" }
        return id?.let { PortableWeights.parse(documents.read(it)) }.orEmpty()
    }
    fun text(documents: WeightDocuments): String {
        read(documents)
        return documents.find(PortableWeights.FILENAME)?.let(documents::read) ?: PortableWeights.write(emptyMap())
    }
    fun replace(documents: WeightDocuments, text: String): Map<String, Double> {
        PortableWeights.parse(text)
        return save(documents, text) { values -> values.clear(); values.putAll(PortableWeights.parse(text)) }
    }
    fun edit(documents: WeightDocuments, transform: (MutableMap<String, Double>) -> Unit): Map<String, Double> =
        save(documents, null, transform)

    private fun save(documents: WeightDocuments, replacement: String?, transform: (MutableMap<String, Double>) -> Unit): Map<String, Double> {
        val original = documents.find(PortableWeights.FILENAME)
        check(original != null || documents.find(BACKUP) == null) { "Restore the shared .bak file before editing" }
        val before = original?.let(documents::read)
        val values = before?.let(PortableWeights::parse).orEmpty().toMutableMap()
        val unchanged = values.toMap()
        transform(values)
        if (replacement == null && original != null && values == unchanged) return values.toMap()
        val text = replacement ?: PortableWeights.write(values)
        var temporary: String? = documents.create("${PortableWeights.FILENAME}.${UUID.randomUUID()}.tmp")
        var backup: String? = null
        var promoted: String? = null
        try {
            documents.write(requireNotNull(temporary), text)
            check(documents.read(requireNotNull(temporary)) == text) { "Shared temporary-file verification failed" }
            check(documents.find(PortableWeights.FILENAME) == original && (original == null || documents.read(original) == before)) {
                "Shared weights changed during editing; reload and try again"
            }
            if (original != null) {
                documents.find(BACKUP)?.let(documents::delete)
                backup = documents.rename(original, BACKUP)
            }
            promoted = documents.rename(requireNotNull(temporary), PortableWeights.FILENAME)
            temporary = null
            check(documents.find(PortableWeights.FILENAME) == promoted && documents.read(requireNotNull(promoted)) == text) {
                "Shared replacement verification failed"
            }
            return values.toMap()
        } catch (e: Exception) {
            // Never truncate the original. If rollback also fails, keep its backup.
            promoted?.let { runCatching { documents.delete(it) } }
            backup?.let { id -> runCatching {
                check(documents.find(PortableWeights.FILENAME) == null)
                documents.rename(id, PortableWeights.FILENAME)
            } }
            throw IllegalStateException("Cannot save shared weights: ${e.message}. Original or .bak retained; reload before retrying.", e)
        } finally {
            temporary?.let { runCatching { documents.delete(it) } }
        }
    }
}
