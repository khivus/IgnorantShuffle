package dev.ignorantshuffle.companion

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.pow

private fun linkText(value: String) = Normalizer.normalize(value.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)

private fun linkDigest(text: String) = java.util.Base64.getUrlEncoder().withoutPadding()
    .encodeToString(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

data class Track(val queueId: Long, val mediaId: String?, val uri: String?, val title: String, val artist: String,
    val statisticsIdentity: String?=null, val bytes: Long? = null,
    val discriminator: String? = null, val sessionOnly: Boolean = false, val audio: AudioDetails = AudioDetails(),
    val playlistSlot: String? = null) {
    // Conservative app-local identity. Do not persist numeric queue IDs or guess file paths.
    val key: String = statisticsIdentity ?: run {
        val base = listOf(mediaId ?: uri ?: "unidentified", title, artist).joinToString("\u0000")
        val text = discriminator?.let { "$base\u0000$it" } ?: base
        "android:v1:" + MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .let { digest ->
                val hex = "0123456789abcdef"
                buildString(digest.size * 2) { digest.forEach { byte ->
                    val n = byte.toInt() and 255
                    append(hex[n ushr 4]); append(hex[n and 15])
                } }
            }
    }
    // A link made while both versions are present must also work in a shorter playlist.
    val linkKey by lazy {
        when {
            discriminator != null -> key
            uri != null && mediaId != null -> copy(discriminator = "uri:$uri").key
            uri == null && bytes != null -> copy(discriminator = "bytes:$bytes").key
            else -> key
        }
    }
    val labelIdentity by lazy { linkText(title) + "\u0000" + linkText(artist) }
    // AIMP may fill the artist in only after first playback. The media ID survives Shuffle.
    val aimpLink by lazy {
        mediaId?.takeIf { it.startsWith("playlist:track/") && !sessionOnly && discriminator == null }
            ?.let { "aimp:" + linkDigest(it + "\u0000" + linkText(title)) }
    }
    val observationKey get() = aimpLink ?: key
    fun recordingKey(details: AudioDetails): String? {
        val location = uri ?: details.uri
        if (location != null) return "location:" + linkDigest(location)
        if (bytes == null && details.durationMs == null) return null
        val label = linkText(title) + "\u0000" + linkText(details.artist.ifBlank { artist })
        return "recording:" + linkDigest(listOf(label, bytes, details.durationMs, linkText(details.album)).joinToString("\u0000"))
    }
    val selectable get() = mediaId != null || uri != null || queueId >= 0
}

// Preserve existing keys for unrelated tracks. Queue IDs can distinguish otherwise
// opaque rows only for the lifetime of this catalog.
fun distinguishTracks(queue: List<Track>): List<Track> {
    val counts = queue.groupingBy { it.key }.eachCount()
    val located = queue.map { track ->
        if (counts[track.key] == 1) track
        else when {
            track.uri != null -> if (track.mediaId == null) track else track.copy(discriminator = "uri:${track.uri}")
            track.bytes != null -> track.copy(discriminator = "bytes:${track.bytes}")
            else -> track
        }
    }
    val remaining = located.groupingBy { it.key }.eachCount()
    val labels = located.groupingBy { it.labelIdentity }.eachCount()
    // Reuse an occurrence only in the same ordered catalog. Queue and media IDs may be regenerated.
    val catalog by lazy { linkDigest(located.joinToString("\u0001") { it.labelIdentity }) }
    return located.mapIndexed { index, track ->
        val opaque = remaining[track.key] != 1 && track.uri == null && track.queueId >= 0
        val slot = if (labels[track.labelIdentity] != 1) "playlist:$catalog:$index" else null
        when {
            opaque -> track.copy(discriminator = "${track.discriminator}:row:${track.queueId}", sessionOnly = true, playlistSlot = slot)
            slot != null -> track.copy(playlistSlot = slot)
            else -> track
        }
    }
}

fun observedTrack(queue: List<Track>, activeId: Long?, mediaId: String?, uri: String?, title: String): Track? {
    val candidates = queue.filter {
        (title.isBlank() || it.title.isBlank() || it.title == title) && when {
            uri != null && it.uri != null -> it.uri == uri
            !mediaId.isNullOrBlank() && it.mediaId != null -> it.mediaId == mediaId
            else -> it.queueId == activeId
        }
    }
    return candidates.firstOrNull { it.queueId >= 0 && it.queueId == activeId }
        ?: candidates.singleOrNull { uri != null && it.uri == uri }
        ?: candidates.firstOrNull()?.takeIf { first -> candidates.all { it.key == first.key } }
}

data class Settings(val defaultWeight: Double = 5.0, val cooldown: Int = 3, val finite: Boolean = false,
    val minimumWeight: Double = 1.0, val cooldownQualifiedOnly: Boolean = false) {
    fun validate() {
        require(defaultWeight.isFinite() && defaultWeight >= 0) { "Default weight must be finite and nonnegative" }
        require(cooldown in 0..10000) { "Cooldown must be between 0 and 10000" }
        require(minimumWeight.isFinite() && minimumWeight > 0) { "Minimum weight must be finite and greater than 0" }
    }
}

data class Choice(val track: Track?, val probability: Double = 0.0, val eligible: Int = 0,
    val excluded: Int = 0, val blocked: Int = 0, val cooldownFallback: Boolean = false,
    val remaining: Int = 0, val historyIndex: Int? = null, val queueEntryId: String? = null, val nextCycle: Boolean = false)

fun interface Planner {
    fun choose(tracks: List<Track>, weights: DoubleArray, recent: List<String>, played: List<String>,
        settings: Settings, avoid: String): Choice
}

object ShuffleNative {
    init { System.loadLibrary("ignorant_shuffle") }
    external fun coreVersion(): String
    external fun learningWeight(base: Double,minimum: Double,plays: Long,mean: Double,balance: Boolean,
        balanceStrength: Double,smart: Boolean,score: Double,limit: Double): Double
    external fun plan(keys: Array<String>, weights: DoubleArray, recent: Array<String>, played: Array<String>,
        cooldown: Int, finite: Boolean, avoid: String, unit: Double): DoubleArray
}

class NativePlanner : Planner {
    override fun choose(tracks: List<Track>, weights: DoubleArray, recent: List<String>, played: List<String>,
        settings: Settings, avoid: String): Choice {
        val result = ShuffleNative.plan(tracks.map { it.key }.toTypedArray(), weights, recent.toTypedArray(),
            played.toTypedArray(), settings.cooldown, settings.finite, avoid, kotlin.random.Random.nextDouble())
        return Choice(tracks.getOrNull(result[0].toInt()), result[1], result[2].toInt(), result[3].toInt(),
            result[4].toInt(), result[5] != 0.0, result[6].toInt())
    }
}

class ShuffleModel(private val planner: Planner, private val nativeLearning: Boolean=false) {
    var repeatPlaylist = false
        private set
    val finiteCycle get() = settings.finite || repeatPlaylist
    fun setRepeatPlaylist(value: Boolean) {
        if (value == repeatPlaylist) return
        repeatPlaylist = value
        newPass()
    }

    var tracks: List<Track> = emptyList(); private set
    var settings = Settings(); private set
    var weights: Map<String, Double> = emptyMap(); private set
    var currentKey: String? = null; private set
    val recent = mutableListOf<String>()
    val played = linkedSetOf<String>()
    private var aliases = emptyMap<String, String>()
    private var knownFiles = emptyMap<String, String>()
    private var pool = emptyList<Track>()
    private fun representative(key: String) = aliases[key] ?: key
    private fun playedKeys() = played.mapTo(linkedSetOf(), ::representative)
    fun alreadyPlayed(track: Track) = representative(track.key) in playedKeys()
    fun eligibleCount(playedOnly: Boolean): Int {
        val used = playedKeys()
        return pool.count { eligible(it) && (it.key in used) == playedOnly }
    }

    // Keep transport, explicit queue and history row-specific. Project only shuffle draws.
    fun identities(files: Map<String, String>) {
        val currentRows = tracks.mapTo(hashSetOf()) { it.key }
        val leaders = mutableMapOf<String, String>()
        val next = mutableMapOf<String, String>()
        pool = tracks.filter { track ->
            val identity = files[track.key]?.let { "file:$it" }
                ?: track.uri?.takeIf { it.isNotBlank() }?.let { "uri:$it" } ?: track.key
            val key = leaders.getOrPut(identity) { track.key }
            if (track.key != key) next[track.key] = key
            key == track.key
        }.distinctBy { it.key }
        // Keep a played copy on cooldown if its row disappears while a sibling remains.
        val retained = mutableMapOf<String, String>()
        for ((key, file) in knownFiles) {
            if (key !in files && key !in currentRows && (key in played || key in recent)) {
                retained[key] = file
                leaders["file:$file"]?.let { next[key] = it }
            }
        }
        knownFiles = retained + files
        if (aliases != next) invalidatePreview()
        aliases = next
        balanceMean = ListeningBalance.mean(playCounts, pool)
    }
    private val timeline = mutableListOf<String>()
    private var cursor = -1
    private var navigation: Int? = null
    private var requestedQueue: String? = null
    var queue: List<QueueEntry> = emptyList(); private set
    private var balanced = false
    private var playCounts: Map<String, Long> = emptyMap()
    private var balanceMean = 0.0
    private var balanceStrength=1.0
    private var smart=SmartWeightOptions()
    private var smartScores: Map<String,Double> = emptyMap()
    private var preview: Choice? = null
    private var savedFuture: Choice? = null
    var choiceSequence: Long = 0; private set
    var rollCount: Long = 0; private set

    private fun invalidatePreview() { preview = null; savedFuture = null }

    fun weight(track: Track) = weights[track.key] ?: settings.defaultWeight
    fun eligible(track: Track) = weight(track) >= settings.minimumWeight

    fun balance(enabled: Boolean, counts: Map<String, Long>, strength: Double = 1.0) {
        require(strength.isFinite() && strength in 0.25..1.0)
        if (balanced == enabled && playCounts == counts && balanceStrength==strength) return
        val changedMode = balanced != enabled || balanceStrength!=strength
        balanceStrength=strength
        balanced = enabled; playCounts = counts.toMap(); balanceMean = ListeningBalance.mean(playCounts, pool)
        // Newly learned totals affect the next roll; keep the currently published commitment.
        if (changedMode) invalidatePreview()
    }
    fun smartWeights(options: SmartWeightOptions, scores: Map<String,Double>) {
        options.validate()
        require(scores.values.all { it.isFinite() })
        if(smart!=options) invalidatePreview()
        smart=options;smartScores=scores.toMap()
    }
    fun learningFactor(track: Track): Double = (if(balanced) ListeningBalance.factor(track.key,playCounts,balanceMean).pow(balanceStrength) else 1.0) * smart.factor(smartScores[track.key]?:0.0)
    fun selectionWeight(track: Track): Double = when {
        nativeLearning -> ShuffleNative.learningWeight(weight(track),settings.minimumWeight,playCounts[track.key]?:0L,balanceMean,
            balanced,balanceStrength,smart.enabled || smart.persist,smartScores[track.key]?:0.0,smart.limit)
        !eligible(track) -> 0.0
        !balanced && !smart.enabled && !smart.persist -> weight(track)
        else -> (weight(track) * learningFactor(track)).coerceAtMost(Double.MAX_VALUE / 4)
    }

    fun setQueue(entries: List<QueueEntry>) {
        if (entries == queue) return
        queue = entries.toList(); invalidatePreview()
    }

    fun configure(settings: Settings, weights: Map<String, Double>, preservePreview: Boolean = false) {
        settings.validate()
        require(weights.values.all { it.isFinite() && it >= 0 }) { "Weights must be finite and nonnegative" }
        if (settings == this.settings && weights == this.weights) return
        val changedMode = settings.finite != this.settings.finite
        val keep = preservePreview && settings == this.settings && preview?.track?.let { t ->
            (this.weights[t.key] ?: this.settings.defaultWeight) == (weights[t.key] ?: settings.defaultWeight)
        } == true
        if (settings.cooldownQualifiedOnly != this.settings.cooldownQualifiedOnly) recent.clear()
        this.settings = settings
        this.weights = weights.toMap()
        if (changedMode) newPass()
        if (!keep) invalidatePreview()
    }

    fun catalog(value: List<Track>) {
        val changed = tracks.map { it.key }.sorted() != value.map { it.key }.sorted()
        tracks = value
        pool = tracks
        balanceMean = ListeningBalance.mean(playCounts, pool)
        // A published roll is a commitment, not a request to draw again on queue
        // reorder/addition. Removal of its target requires an explicit new roll.
        if (changed && listOfNotNull(preview, savedFuture).any { choice ->
            choice.track?.let { chosen -> value.none { it.key == chosen.key } } != false
        }) invalidatePreview()
    }

    fun confirmPlaying(track: Track, restarted: Boolean = false, advanceCycle: Boolean = false) {
        val key = track.key
        if (key == currentKey && !restarted && !advanceCycle) return
        if (advanceCycle) played.clear()
        val target = navigation
        val fromHistory = target != null && timeline.getOrNull(target) == key
        if (fromHistory) {
            if (cursor == timeline.lastIndex) savedFuture = preview
            cursor = requireNotNull(target)
        }
        else {
            savedFuture = null
            while (timeline.size > cursor + 1) timeline.removeAt(timeline.lastIndex)
            timeline.add(key)
            if (timeline.size > 10001) timeline.removeAt(0)
            cursor = timeline.lastIndex
        }
        navigation = null
        requestedQueue?.let { id ->
            if (queue.any { it.id == id && it.key == key }) {
                queue = queue.filterNot { it.id == id }; requestedQueue = null
            }
        }
        currentKey = key
        if (!settings.cooldownQualifiedOnly) recent.add(key)
        if (recent.size > 10001) recent.removeAt(0)
        if (finiteCycle) played.add(key)
        preview = if (fromHistory && cursor == timeline.lastIndex) savedFuture else null
        if (preview != null) choiceSequence++
        if (cursor == timeline.lastIndex) savedFuture = null
    }

    fun qualifiedListen(key: String) {
        if (!settings.cooldownQualifiedOnly) return
        recent.add(key)
        if (recent.size > 10001) recent.removeAt(0)
        invalidatePreview()
    }

    fun newPass() {
        played.clear()
        currentKey?.let { if (finiteCycle) played.add(it) }
        invalidatePreview()
    }

    fun disconnect() {
        tracks = emptyList(); aliases = emptyMap(); knownFiles = emptyMap(); pool = emptyList(); currentKey = null; recent.clear(); played.clear(); timeline.clear()
        cursor = -1; navigation = null; requestedQueue = null; invalidatePreview()
    }

    fun next(reroll: Boolean = false): Choice {
        val old = preview
        if (reroll) savedFuture = null
        if (!reroll && old != null) return old.copy(track = old.track?.let { t -> tracks.firstOrNull { it.key == t.key } })
        queue.firstNotNullOfOrNull { entry -> tracks.firstOrNull { it.key == entry.key && it.selectable && eligible(it) }?.let {
            Choice(it, remaining = eligibleCount(false), queueEntryId = entry.id)
        } }?.let { preview = it; choiceSequence++; return it }
        if (!reroll && cursor >= 0 && cursor < timeline.lastIndex) {
            val forward = tracks.firstOrNull { it.key == timeline[cursor + 1] && eligible(it) }
            if (forward != null) return Choice(forward, historyIndex = cursor + 1).also { preview = it; choiceSequence++ }
        }
        // Apply the eligibility cutoff before native cooldown/finite-pass rules,
        // while preserving the actual stored weights and their relative chances.
        val selectionWeights = pool.map(::selectionWeight).toDoubleArray()
        val rules = settings.copy(finite = finiteCycle)
        val avoid = if (reroll) old?.track?.key?.let(::representative).orEmpty() else ""
        val choice = planner.choose(pool, selectionWeights, recent.map(::representative), playedKeys().toList(), rules, avoid)
        return (if (repeatPlaylist && !settings.finite && choice.track == null && selectionWeights.any { it > 0 })
            planner.choose(pool, selectionWeights, recent.map(::representative), emptyList(), rules, avoid).copy(nextCycle = true)
        else choice).also {
                preview = it; choiceSequence++
                if (it.track != null) rollCount++
            }
    }

    fun previous(): Choice? {
        for (index in cursor - 1 downTo 0) {
            val track = tracks.firstOrNull { it.key == timeline[index] && eligible(it) } ?: continue
            return Choice(track, historyIndex = index)
        }
        return null
    }

    fun requested(choice: Choice) { navigation = choice.historyIndex; requestedQueue = choice.queueEntryId }
    fun cancelRequest() { navigation = null; requestedQueue = null }
}
