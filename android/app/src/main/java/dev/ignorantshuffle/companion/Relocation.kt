package dev.ignorantshuffle.companion

import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

// Bounded reads for SAF providers. This is separate from the full-file hash
// used to opt into sharing weights between identical copies.
internal fun relocationSample(size: Long, input: InputStream): String? {
    if (size <= 0) return null
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(8192)
    var position = 0L
    for (start in listOf(0L, (size - buffer.size) / 2, size - buffer.size)) {
        while (position < start) {
            val skipped = input.skip(start - position)
            if (skipped <= 0) return null
            position += skipped
        }
        val end = minOf(size, start + buffer.size)
        while (position < end) {
            val read = input.read(buffer, 0, (end - position).toInt())
            if (read <= 0) return null
            digest.update(buffer, 0, read)
            position += read
        }
    }
    if (input.read() != -1) return null
    return Base64.getEncoder().encodeToString(digest.digest())
}

internal data class MoveHint(val root: String, val path: String, val original: String, val bytes: Long)

// Include the sampled digest so Windows can verify a new copy even if the
// provider changed its timestamp. Never publish absolute paths or tree URIs.
internal fun publishMoveHints(root: String, docs: WeightDocuments, origin: String, files: List<LibraryFile>) {
    val rows = buildMap {
        for (file in files) {
            if (file.root != root || file.storageRoot != root || file.path == file.storagePath ||
                file.bytes == null || file.sample == null || '|' in file.path || '|' in file.storagePath ||
                file.storagePath.matches(Regex(""".*\.ignorant-[0-9]+"""))) continue
            val digest = Base64.getDecoder().decode(file.sample).joinToString("") { "%02x".format(it.toInt() and 255) }
            put("${file.path}|${file.storagePath}|$digest", file.bytes.toDouble())
        }
    }
    val own = DeviceValues.ownDocuments(docs, "moves", origin)
    if (rows.isEmpty() && own.find(PortableWeights.FILENAME) == null) return
    SharedWeightFile.edit(own) { it.clear(); it.putAll(rows) }
}

// Optional per-device snapshots. A torn or malformed snapshot cannot
// invalidate the local index or prevent normal weight loading.
internal fun readMoveHints(root: String, docs: WeightDocuments): List<MoveHint> {
    val pattern = Regex("""IgnorantShuffle\.moves\.[A-Za-z0-9-]{1,128}\.tsv""")
    return docs.names().filter(pattern::matches).flatMap { name ->
        try {
            val text = docs.read(requireNotNull(docs.find(name)))
            PortableWeights.parse(text).map { (row, size) ->
                val paths = row.split('|')
                require(paths.size in 2..3 && paths.take(2).all(PortableWeights::relative) &&
                    (paths.size == 2 || paths[2].matches(Regex("[a-f0-9]{64}"))) && size > 0 && size == size.toLong().toDouble())
                MoveHint(root, paths[0], paths[1], size.toLong())
            }
        } catch (_: Exception) { emptyList() }
    }
}

internal fun reconcileLocations(config: FolderConfig, previous: List<LibraryFile>, scanned: List<LibraryFile>,
    hints: List<MoveHint> = emptyList()):
    Pair<FolderConfig, List<LibraryFile>> {
    val roots = config.roots.mapTo(hashSetOf()) { it.uri }
    val known = (previous + config.missing).filter { it.storageRoot in roots }
    val byLocation = known.associateBy { it.root to it.path }
    val reserved = known.mapTo(hashSetOf()) { it.id }
    val claimed = hashSetOf<String>()
    fun signature(file: LibraryFile) = file.sample?.let { file.bytes to it }
    val old = known.filter { it.sample != null }.groupBy(::signature)
    val counts = scanned.groupingBy(::signature).eachCount()
    // Match unique content first so a replacement at the old path or a
    // swap of two names in one scan cannot steal a moved file's history.
    val moves = scanned.mapNotNull { file ->
        val key = signature(file) ?: return@mapNotNull null
        val from = old[key]?.singleOrNull() ?: return@mapNotNull null
        if (counts[key] != 1) return@mapNotNull null
        (file.root to file.path) to from
    }.toMap(mutableMapOf())
    // Creation first can leave two cached rows for one fingerprint, even
    // across restarts. Require independent evidence from the Windows index
    // before retiring the provisional destination. A live copy stays separate.
    val superseded = hashSetOf<String>()
    if (hints.isNotEmpty()) {
        val present = scanned.associateBy { it.root to it.path }
        val identities = known.associateBy { it.storageRoot to it.storagePath }
        val linked = config.links.values.toHashSet()
        val unique = hints.distinct()
        val sources = unique.groupingBy { it.root to it.original }.eachCount()
        val targets = unique.groupingBy { it.root to it.path }.eachCount()
        for (hint in unique) {
            val source = hint.root to hint.original
            val target = hint.root to hint.path
            if (sources[source] != 1 || targets[target] != 1 || target in moves) continue
            val before = identities[source] ?: continue
            val after = present[target] ?: continue
            val key = signature(after) ?: continue
            if (after.bytes != hint.bytes || signature(before) != key || counts[key] != 1 ||
                (before.root to before.path) in present) continue
            val provisional = byLocation[target]
            if (provisional != null) {
                if (provisional.storageRoot != hint.root || provisional.storagePath != hint.path ||
                    provisional.id in config.groups || provisional.id in linked ||
                    signature(provisional) != key) continue
                superseded.add(provisional.id)
            }
            moves[target] = before
        }
    }
    val matched = moves.values.mapTo(hashSetOf()) { it.id }
    val files = scanned.map { file ->
        val same = byLocation[file.root to file.path]
        val match = moves[file.root to file.path] ?: same?.takeUnless { it.id in matched }
        if (match != null) {
            claimed.add(match.id)
            file.copy(originalRoot = match.storageRoot.takeUnless { it == file.root },
                originalPath = match.storagePath.takeUnless { it == file.path })
        } else if (file.id in reserved) {
            // A different file now occupies the old name. Never reuse the moved track's journal.
            var suffix = 1
            var fresh: LibraryFile
            do { fresh = file.copy(originalPath = file.path + ".ignorant-" + suffix++) }
            while (fresh.id in reserved)
            reserved.add(fresh.id)
            fresh
        } else file
    }
    // A synchronizer may report deletion and creation in separate scans.
    val missing = known.filter { it.id !in claimed && it.id !in superseded && it.sample != null }
    return config.copy(missing = missing) to files
}
