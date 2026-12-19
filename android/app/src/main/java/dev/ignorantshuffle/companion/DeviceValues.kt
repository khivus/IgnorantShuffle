package dev.ignorantshuffle.companion

/** UTF-8 TSV shared with Windows. A deletion is a timestamped entry, independent of weight zero. */
internal object DeviceValues {
    data class Record(val time: Long, val origin: String, val value: Double?)
    private val device = Regex("[A-Za-z0-9-]{1,128}")

    // The Android preferences XML serializer can append indentation after a final newline.
    fun readPreference(text: String) = PortableWeights.parse(text.trimEnd())

    fun documents(source: WeightDocuments, filename: String): WeightDocuments = object : WeightDocuments by source {
        private fun name(value: String) = value.replace(PortableWeights.FILENAME, filename)
        override fun find(name: String) = source.find(name(name))
        override fun create(name: String) = source.create(name(name))
        override fun rename(id: String, name: String) = source.rename(id, name(name))
    }

    fun decode(encoded: Map<String, Double>, origin: String): Map<String, Record> = buildMap {
        for ((key, value) in encoded) {
            val parts = key.split('/', limit = 3)
            val time = parts.first().toLongOrNull()
            require(parts.size == 3 && parts[2].isNotEmpty() && time != null && time >= 0 &&
                time.toString() == parts[0] && (parts[1] == "s" || parts[1] == "d" && value == 0.0)) {
                "Invalid device value row: $key"
            }
            require(put(parts[2], Record(time, origin, value.takeIf { parts[1] == "s" })) == null) {
                "Duplicate device value: ${parts[2]}"
            }
        }
    }

    fun encode(values: Map<String, Record>): Map<String, Double> = values.map { (key, record) ->
        "${record.time}/${if(record.value == null) "d" else "s"}/$key" to (record.value ?: 0.0)
    }.toMap()

    private fun MutableMap<String, Record>.merge(values: Map<String, Record>) {
        for ((key, record) in values) {
            val current = get(key)
            if (current == null || record.time > current.time ||
                record.time == current.time && record.origin > current.origin) put(key, record)
        }
    }

    private fun prefix(kind: String) = "IgnorantShuffle.$kind."

    fun read(source: WeightDocuments, kind: String): Map<String, Record> = buildMap {
        val prefix = prefix(kind)
        SharedWeightFile.read(documents(source, "${prefix}tsv")).forEach { (key, value) -> put(key, Record(0,"",value)) }
        for (name in source.names().distinct()) {
            if (!name.startsWith(prefix) || !name.endsWith(".tsv")) continue
            if (name.length <= prefix.length + 4) continue
            val origin = name.substring(prefix.length, name.length - 4)
            if (device.matches(origin)) merge(decode(SharedWeightFile.read(documents(source, name)), origin))
        }
    }

    fun ownDocuments(source: WeightDocuments, kind: String, origin: String): WeightDocuments {
        require(device.matches(origin)) { "Invalid device identity" }
        return documents(source, "${prefix(kind)}$origin.tsv")
    }

    fun publish(source: WeightDocuments, kind: String, origin: String, edits: Map<String, Record>): Map<String, Double> {
        val docs = ownDocuments(source, kind, origin)
        if (edits.isEmpty()) return SharedWeightFile.read(docs)
        return SharedWeightFile.edit(docs) { entries ->
            val combined = decode(entries, origin).toMutableMap().apply { merge(edits) }
            entries.clear()
            entries.putAll(encode(combined))
        }
    }

    fun stamp(local: MutableMap<String, Record>, observed: Map<String, Record>, key: String, value: Double?, now: Long) {
        val previous = maxOf(local[key]?.time ?: 0, observed[key]?.time ?: 0)
        check(previous < Long.MAX_VALUE) { "Device timestamp exhausted" }
        local[key] = Record(maxOf(now, previous + 1), "", value)
    }

    fun effective(values: Map<String, Record>): Map<String, Double> =
        values.mapNotNull { (key, record) -> record.value?.let { key to it } }.toMap()

    fun weightChanges(observed: Map<String, Record>, edits: Map<String, Double?>): Map<String, Record> = buildMap {
        val now = System.currentTimeMillis()
        for ((key, value) in edits) {
            if (key !in observed || observed[key]?.value != value) stamp(this, observed, key, value, now)
        }
    }
}
