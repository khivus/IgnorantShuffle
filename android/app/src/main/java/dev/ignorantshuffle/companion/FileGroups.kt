package dev.ignorantshuffle.companion

import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

// The index is a snapshot. A full folder scan drops cached hashes.
internal fun fingerprintCopies(files: List<LibraryFile>, open: (LibraryFile) -> InputStream?): List<LibraryFile> {
    val sizes = files.groupingBy { it.bytes }.eachCount()
    val buffer = ByteArray(65536)
    return files.map { file ->
        val size = file.bytes
        if (file.digest != null || size == null || size <= 0 || sizes[size] == 1) return@map file
        val hash = MessageDigest.getInstance("SHA-256")
        val digest = try {
            open(file)?.use { stream ->
                var total = 0L
                while (total <= size) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count == 0) return@use null
                    hash.update(buffer, 0, count)
                    total += count
                }
                if (total == size) Base64.getEncoder().encodeToString(hash.digest()) else null
            }
        } catch (_: Exception) { null }
        if (digest == null) file else file.copy(digest = digest)
    }
}

class FileGroups(files: List<LibraryFile>, private val config: FolderConfig) {
    // An explicit split (empty string) takes precedence over future automatic checks.
    private val byId = buildMap<String, List<LibraryFile>> {
        files.groupBy { file ->
            val manual = config.groups[file.id]
            when {
                manual != null -> if (manual.isEmpty()) null else "manual:$manual"
                file.digest != null -> "sha:${file.bytes}:${file.digest}"
                else -> null
            }
        }.forEach { (key, members) ->
            if (key != null && members.size > 1) {
                val ordered = members.sortedBy { it.id }
                ordered.forEach { put(it.id, ordered) }
            }
        }
    }

    fun members(file: LibraryFile) = byId[file.id] ?: listOf(file)
    fun leader(file: LibraryFile) = byId[file.id]?.first() ?: file
    fun weight(file: LibraryFile, values: Map<String, Map<String, Double>>) =
        members(file).mapNotNull { values[it.storageRoot]?.get(it.storagePath) }.minOrNull()

    fun change(selected: List<LibraryFile>, split: Boolean): FolderConfig {
        val ids = selected.flatMap(::members).mapTo(mutableSetOf()) { it.id }
        require(ids.size >= 2)
        val group = if (split) "" else UUID.randomUUID().toString()
        return config.copy(groups = config.groups + ids.associateWith { group })
    }
}

internal fun editCopies(files: List<LibraryFile>, weight: Double?, origin: String, documents: (String) -> WeightDocuments):
    Map<String, Map<String, Double>> {
    val roots = files.groupBy { it.storageRoot }
    val stores = roots.keys.associateWith(documents)
    val before = stores.mapValues { SharedWeightFile.read(DeviceValues.ownDocuments(it.value, "weights", origin)) }
    val updates = stores.mapValues { (root, docs) ->
        DeviceValues.weightChanges(DeviceValues.read(docs, "weights"), roots.getValue(root).associate { it.storagePath to weight })
    }
    val saved = mutableMapOf<String, Map<String, Double>>()
    try {
        for ((root, edits) in updates) {
            if (edits.isNotEmpty()) saved[root] = DeviceValues.publish(stores.getValue(root), "weights", origin, edits)
        }
    } catch (failure: Exception) {
        // Separate SAF providers cannot commit atomically. Never undo someone else's edit.
        for ((root, expected) in saved) {
            try {
                SharedWeightFile.edit(DeviceValues.ownDocuments(stores.getValue(root), "weights", origin)) {
                    check(it == expected)
                    it.clear()
                    it.putAll(before.getValue(root))
                }
            } catch (rollback: Exception) { failure.addSuppressed(rollback) }
        }
        if (failure.suppressed.isNotEmpty()) error("Partial group update. Check weights in all music folders and reload.")
        throw failure
    }
    return stores.mapValues { DeviceValues.effective(DeviceValues.read(it.value, "weights")) }
}
