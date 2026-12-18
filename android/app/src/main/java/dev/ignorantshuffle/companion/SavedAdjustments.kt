package dev.ignorantshuffle.companion

/** Each device writes one snapshot. A newer reset generation supersedes older contributions. */
object SavedAdjustments {
    private const val PREFIX = "IgnorantShuffle.adjustments."
    const val FILENAME = "${PREFIX}tsv"
    private val originPattern = Regex("[A-Za-z0-9-]{1,128}")
    private val shardPattern = Regex("""IgnorantShuffle\.adjustments\.([A-Za-z0-9-]{1,128})\.tsv""")

    data class Generation(val number: Int = 0, val origin: String = "-") : Comparable<Generation> {
        override fun compareTo(other: Generation) = compareValuesBy(this, other, Generation::number, Generation::origin)
    }

    data class Value(val generation: Generation = Generation(), val combined: Double = 0.0, val local: Double = 0.0)
    private data class Contribution(val generation: Generation, val delta: Double)
    enum class Edit { SetLocal, Learn, ResetAll }

    internal fun documents(source: WeightDocuments, filename: String = FILENAME): WeightDocuments = object : WeightDocuments by source {
        private fun name(value: String) = value.replace(PortableWeights.FILENAME, filename)
        override fun find(name: String) = source.find(name(name))
        override fun create(name: String) = source.create(name(name))
        override fun rename(id: String, name: String) = source.rename(id, name(name))
    }

    private fun filename(origin: String): String {
        require(originPattern.matches(origin)) { "Invalid adjustment device identity" }
        return "$PREFIX$origin.tsv"
    }

    private fun contributions(entries: Map<String, Double>) = buildMap {
        entries.forEach { (key, factor) ->
            val parts = key.split('/', limit = 3)
            val epoch = parts.first().takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toIntOrNull()
            require(parts.size == 3 && epoch != null && epoch.toString() == parts[0] && parts[2].isNotEmpty() && factor <= 2 &&
                (if (epoch == 0) parts[1] == "-" else originPattern.matches(parts[1]))) { "Invalid adjustment row: $key" }
            require(put(parts[2], Contribution(Generation(epoch, parts[1]), factor - 1)) == null) {
                "Duplicate track in adjustments: ${parts[2]}"
            }
        }
    }

    private fun MutableMap<String, Value>.merge(rows: Map<String, Contribution>, local: Boolean) {
        for ((path, row) in rows) {
            val previous = get(path) ?: Value()
            val value = if (row.generation > previous.generation) Value(row.generation) else previous
            if (row.generation == value.generation) {
                put(path, value.copy(combined = value.combined + row.delta, local = if (local) row.delta else value.local))
            }
        }
    }

    private fun readPeers(source: WeightDocuments, ownFilename: String): Map<String, Value> = buildMap {
        SharedWeightFile.read(documents(source)).forEach { (path, factor) -> put(path, Value(combined = factor - 1)) }
        source.names().filter { it != ownFilename && shardPattern.matches(it) }.distinct().sorted().forEach { name ->
            merge(contributions(SharedWeightFile.read(documents(source, name))), local = false)
        }
    }

    fun read(source: WeightDocuments, origin: String): Map<String, Value> {
        val own = filename(origin)
        return readPeers(source, own).toMutableMap().apply {
            merge(contributions(SharedWeightFile.read(documents(source, own))), local = true)
        }
    }

    fun edit(source: WeightDocuments, origin: String, path: String, input: Double, mode: Edit, limit: Double): Map<String, Value> {
        val own = filename(origin)
        val peers = readPeers(source, own)
        val updated = SharedWeightFile.edit(documents(source, own)) { entries ->
            val rows = contributions(entries)
            val current = peers.toMutableMap().apply { merge(rows, local = true) }[path] ?: Value()
            val next = when (mode) {
                Edit.SetLocal -> Contribution(current.generation, input)
                Edit.Learn -> Contribution(current.generation, (current.local + input).coerceIn(-limit, limit))
                Edit.ResetAll -> {
                    check(current.generation.number < Int.MAX_VALUE) { "Smart adjustment reset limit reached" }
                    Contribution(Generation(current.generation.number + 1, origin), 0.0)
                }
            }
            rows[path]?.let { entries.remove("${it.generation.number}/${it.generation.origin}/$path") }
            entries["${next.generation.number}/${next.generation.origin}/$path"] = 1 + next.delta
        }
        return peers.toMutableMap().apply { merge(contributions(updated), local = true) }
    }
}
