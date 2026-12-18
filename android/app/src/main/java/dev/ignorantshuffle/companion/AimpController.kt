package dev.ignorantshuffle.companion

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaMetadata
import android.media.AudioManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.service.notification.NotificationListenerService
import androidx.core.content.edit
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.ZonedDateTime
import java.util.UUID

class ShuffleApplication : Application() {
    val controller by lazy { AimpController(this) }
    val updates by lazy { AppUpdates(this) { controller.log(it) } }
}
class SessionAccessService : NotificationListenerService() {
    private val controller get() = (application as ShuffleApplication).controller
    override fun onListenerConnected() { super.onListenerConnected(); controller.log("Notification listener connected"); controller.refresh() }
    override fun onListenerDisconnected() { controller.stop("Notification listener disconnected"); super.onListenerDisconnected() }
    override fun onDestroy() { controller.stop("Notification listener destroyed"); super.onDestroy() }
}

private data class Pending(val label: String, val target: String?, val before: Playback,
    val correctivePause: Boolean = false, val reactiveCorrection: Boolean = false, val fallback: Boolean = false,
    val userReplay: Boolean = false, val automaticSelection: Boolean = false)

class AimpController(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val playbackWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val journalWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val manager = context.getSystemService(MediaSessionManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val component = ComponentName(context, SessionAccessService::class.java)
    private val store = SettingsStore(context)
    private val preferenceStore = PreferenceStore(context)
    private val model = ShuffleModel(NativePlanner(),nativeLearning=true)
    val folder = FolderWeightsController(context, ::log, ::folderChanged)
    private val journal = DiagnosticJournal(context.filesDir)
    private val notifications = RollNotifications(context) { log(it) }
    private val issueNotifications = PlaybackIssueNotifications(context)
    private val audit = PlaybackAudit()
    private val reactive = ReactivePlayback()
    private val runId = UUID.randomUUID().toString().take(8)
    private val notificationToken = UUID.randomUUID().toString()
    private val power = context.getSystemService(PowerManager::class.java)
    private val wake by lazy {
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IgnorantShuffle:timed-playback").apply { setReferenceCounted(false) }
    }
    private val cpu = CpuLease(object : LeaseHandle {
        override fun acquire(timeout: Long) { wake.acquire(timeout) }
        override fun release() { if (wake.isHeld) wake.release() }
    }, { task, delay -> handler.postDelayed(task, delay); Unit }, { handler.removeCallbacks(it) }, { log(it) },
        { e -> log("CPU protection failed: $e"); disableAutomatic("Timed mode stopped: CPU protection unavailable") })
    private var compat: MediaControllerCompat? = null
    private var compatCallback: MediaControllerCompat.Callback? = null
    var aimpRepeat by mutableStateOf(-1); private set
    val playbackMode get() = when {
        aimpRepeat == 1 -> "Repeat Track"
        !automatic || !automaticPlaybackAllowed() -> ""
        settings.finite -> "Play Playlist Once"
        aimpRepeat == 2 || aimpRepeat == 3 -> "Repeat Playlist"
        else -> "Nonstop Shuffle"
    }
    val finiteCycle get() = automatic && automaticPlaybackAllowed() && model.finiteCycle
    private var playlistFinished by mutableStateOf(false)
    val cycleFinished get() = playlistFinished
    val remainingEligible get() = model.eligibleCount(false)
    var aimpShuffle by mutableStateOf(AimpShuffleMode.UNKNOWN); private set
    private var native: MediaController? = null
    private var callback: MediaController.Callback? = null
    private var listening = false
    @Volatile private var operation: Pending? = null
    @Volatile private var sessionGeneration = 0L
    private var preparationSequence = 0L
    private var observationVersion = 0L
    private var actions = 0L
    private var scheduled: ScheduledRoll? = null
    private var publishedSequence = -1L
    private var publishedRollCount = 0L
    private var sessionRollCount by mutableStateOf(0L)
    private var environmentRegistered = false
    var preferences by mutableStateOf(AppPreferences()); private set
    var rollSequence by mutableStateOf(0L); private set
    val displayedRollNumber: Long
        get() = if (statistics.ready && statistics.collecting) {
            if (preferences.sumDeviceRolls) statistics.totalRolls else statistics.deviceRolls
        } else sessionRollCount
    var rollReason by mutableStateOf("No roll yet"); private set
    var logError by mutableStateOf<String?>(null); private set
    var notificationStatus by mutableStateOf("Next-roll notifications are off"); private set
    var notificationsAllowed by mutableStateOf(false); private set
    var debugNotificationsAllowed by mutableStateOf(false); private set
    var debugIssue by mutableStateOf<String?>(null); private set
    var debugStatus by mutableStateOf("Playback debug mode is off"); private set
    var automatic by mutableStateOf(false); private set
    var automaticStatus by mutableStateOf("Timed automatic mode is off"); private set
    var status by mutableStateOf("Grant notification access, then start music in AIMP"); private set
    var permission by mutableStateOf(false); private set
    var connected by mutableStateOf(false); private set
    var playback by mutableStateOf(Playback()); private set
    var tracks by mutableStateOf(emptyList<Track>()); private set
    var settings by mutableStateOf(Settings()); private set
    var weights by mutableStateOf(emptyMap<String, Double>()); private set
    var preview by mutableStateOf(Choice(null)); private set
    var canPrevious by mutableStateOf(false); private set
    private var commandPending by mutableStateOf(false)
    val pending get() = commandPending || scanning
    var result by mutableStateOf(""); private set
    internal val visibleResult get() = PlaybackEvidence.visibleResult(result, preferences.debugPlayback)
    var storageError by mutableStateOf<String?>(null); private set
    var events by mutableStateOf(emptyList<String>()); private set
    var appQueue by mutableStateOf(emptyList<QueueEntry>()); private set
    private var countsInitialized = false
    private var statisticsCounts: Map<String, Long> = emptyMap()
    private var statisticsConfiguration: Pair<FolderConfig,List<LibraryFile>>?=null
    private fun learningCounts()=tracks.associate {it.key to (statisticsCounts[folder.statisticsKey(it)]?:statisticsCounts[it.key]?:0L)}
    fun smartScore(track: Track): Double = (if(preferences.smartWeights.persist) folder.adjustment(track)?.combined ?: statistics.smartScores[folder.statisticsKey(track)] ?: statistics.smartScores[track.key] ?: 0.0
        else statistics.smartScores[folder.statisticsKey(track)] ?: statistics.smartScores[track.key] ?: 0.0).coerceIn(-preferences.smartWeights.limit,preferences.smartWeights.limit)
    fun localSmartPoints(track: Track) = weight(track)*(folder.adjustment(track)?.local ?: 0.0)
    fun smartPoints(track: Track) = weight(track)*smartScore(track)
    fun weightSummary(track: Track) = WeightPresentation.summary(weight(track),if(preferences.smartWeights.enabled || preferences.smartWeights.persist) smartScore(track) else 0.0)
    private fun learningScores()=tracks.associate {it.key to smartScore(it)}
    fun setSmartAdjustment(track: Track, text: String) = guarded {
        val points=text.toDoubleOrNull() ?: error("Enter a signed weight adjustment")
        val score=WeightPresentation.scoreFromPoints(weight(track),points,preferences.smartWeights.limit)
        saveSmartAdjustment(track,score,SavedAdjustments.Edit.SetLocal,"Smart adjustment saved for this device")
    }
    fun resetSmartAdjustment(track: Track, allDevices: Boolean) = guarded {
        saveSmartAdjustment(track,0.0,if(allDevices) SavedAdjustments.Edit.ResetAll else SavedAdjustments.Edit.SetLocal,
            if(allDevices) "Smart adjustment reset will sync to all devices" else "Smart adjustment reset for this device")
    }
    private fun saveSmartAdjustment(track: Track, score: Double, mode: SavedAdjustments.Edit, message: String) {
        check(!folder.blocked) { "Reload music folders before editing adjustments" }
        folder.editAdjustment(track,score,mode,preferences.smartWeights.limit) { _,_ -> guarded {
            if(!preferences.smartWeights.persist)
                changePreferences(preferences.copy(smartWeights=preferences.smartWeights.copy(persist=true)))
            acknowledge(message)
        } }
    }
    private var passCompleted = false
    private var passStarted = false
    val statistics = StatisticsRepository(context, onLearningNotice = { key, reason, old, new, step ->
        val track=tracks.find { folder.statisticsKey(it)==key || it.key==key }
        if(track!=null) {
            fun notice(before: Double, after: Double) = acknowledge("Smart weights: $reason · ${track.title}: " +
                WeightPresentation.summary(weight(track),after) +
                " (change " + WeightPresentation.number(weight(track)*(after-before)) + " points)")
            if(preferences.smartWeights.persist && folder.match(track).path!=null && !folder.blocked) {
                val limit=preferences.smartWeights.limit
                folder.editAdjustment(track,step,SavedAdjustments.Edit.Learn,limit) { after,before ->
                    notice((before?.combined ?: old).coerceIn(-limit,limit),after.combined.coerceIn(-limit,limit))
                }
            } else notice(old,new)
        }
    }, onSmartScores = { scores ->
        model.smartWeights(preferences.smartWeights,tracks.associate {it.key to (if(preferences.smartWeights.persist) folder.adjustment(it)?.combined ?: scores[folder.statisticsKey(it)] ?: scores[it.key] ?: 0.0 else scores[folder.statisticsKey(it)] ?: scores[it.key] ?: 0.0)})
        if(connected && !pending) { updatePreview("Smart listening feedback");scheduleTimer() }
    }) { counts ->
        val before = tracks.associate { it.key to model.selectionWeight(it) }
        val changed = tracks.filter { (counts[folder.statisticsKey(it)] ?: counts[it.key] ?: 0L) > (statisticsCounts[folder.statisticsKey(it)] ?: statisticsCounts[it.key] ?: 0L) }
        val hadCounts = countsInitialized
        countsInitialized = true
        statisticsCounts = counts
        model.balance(preferences.balanceListening, learningCounts(), preferences.balanceStrength)
        if (hadCounts && preferences.balanceListening) changed.forEach { track ->
            val old = before[track.key] ?: 0.0
            val new = model.selectionWeight(track)
            if (kotlin.math.abs(new-old)>1e-9) acknowledge("Listening balance: qualified listen · ${track.title}: " + String.format(java.util.Locale.ROOT,"weight %.4f to %.4f (%+.4f)",old,new,new-old))
        }
        if (connected && !pending) { updatePreview("Listening totals changed"); scheduleTimer() }
    }
    private val cooldownListening = ListeningStatistics { delta ->
        if (delta.plays > 0) model.qualifiedListen(delta.session.key)
    }.apply { collecting(true) }
    private val queueStore = context.getSharedPreferences("app-queue", Context.MODE_PRIVATE)

    private val statisticsPoll = Runnable { if (connected) guarded { read(rearm = false) } }
    var feedback by mutableStateOf(""); private set
    var feedbackSequence by mutableStateOf(0L); private set
    fun acknowledge(message: String) { feedback = message; feedbackSequence++ }
    private val sharedStore = context.getSharedPreferences("shared-settings", Context.MODE_PRIVATE)
    var shareSettings by mutableStateOf(sharedStore.getBoolean("enabled", false)); private set
    var sharedSettingsStatus by mutableStateOf("Sharing is off"); private set
    private val sharedWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var applyingShared = false
    private var sharedGeneration = 0L
    private var sharedBefore: String? = null
    private var sharedRoot: String? = null
    private val sharedSettingsRoot get() = folder.config.roots.firstOrNull()?.uri
    private fun commonSettings() = PortableSettings(settings, preferences.balanceListening, preferences.balanceStrength, preferences.smartWeights)
    fun changeSharedSettings(enabled: Boolean) {
        sharedGeneration++; sharedStore.edit().putBoolean("enabled", enabled).apply(); shareSettings = enabled
        sharedSettingsStatus = if(enabled) "Loading shared settings" else "Sharing is off; current settings stay on this device"
        acknowledge(sharedSettingsStatus)
        if(enabled) loadSharedSettings(automaticLoad = false)
    }
    fun reloadSharedSettings() {
        if (publishingSettings) return
        sharedStore.edit().remove("pendingPatch").remove("pendingRoot").apply()
        loadSharedSettings(automaticLoad = false)
    }
    private fun loadSharedSettings(automaticLoad: Boolean) {
        if(!shareSettings) return
        if (sharedStore.contains("pendingPatch")) { publishPendingSettings(); return }
        val root = sharedSettingsRoot ?: run { sharedSettingsStatus = "Choose a music folder first"; acknowledge(sharedSettingsStatus); return }
        val generation = ++sharedGeneration; val localBefore = commonSettings()
        sharedWorker.execute {
            runCatching {
                val docs = PortableSettings.documents(MusicFolderStore(context).documents(Uri.parse(root)))
                SharedWeightFile.read(docs)
                docs.find(PortableWeights.FILENAME)?.let(docs::read)
            }.onSuccess { text -> handler.post {
                if(!shareSettings || sharedSettingsRoot != root || generation != sharedGeneration) return@post
                try {
                    check(!pending && storageError == null) { "Wait for playback confirmation and restore local settings access before reloading" }
                    check(commonSettings() == localBefore) { "Local settings changed while loading; reload again" }
                    val value = text?.let(PortableSettings::decode)
                    val baselineKey = "loaded:$root"
                    val signature = value?.encode()
                    if (automaticLoad && signature != null && sharedStore.getString(baselineKey, null) == signature) {
                        sharedRoot = root; sharedBefore = text
                        sharedSettingsStatus = if (value == commonSettings()) "Shared settings are up to date" else "Local settings kept; shared settings have not changed"
                        return@post
                    }
                    val changed = value != null && value != commonSettings()
                    applyingShared = true
                    if(changed) {
                        configure(value.rules)
                        check(settings == value.rules) { "Cannot apply shared rules; local settings preserved" }
                        changePreferences(preferences.copy(balanceListening = value.balance, balanceStrength = value.balanceStrength, smartWeights = value.smart))
                    }
                    check(value == null || commonSettings() == value) { "Cannot apply shared settings completely" }
                    sharedStore.edit().putString(baselineKey, signature).apply()
                    sharedRoot = root; sharedBefore = text
                    sharedSettingsStatus = if(value == null) "No shared file yet. Use Publish current settings to create it." else if(changed) "Shared settings loaded" else "Shared settings are up to date"
                    if(changed) acknowledge(sharedSettingsStatus)
                } catch(e: Exception) { sharedSettingsStatus = "Shared settings unchanged: ${e.message}"; acknowledge(sharedSettingsStatus) }
                finally { applyingShared = false }
            } }.onFailure { e -> handler.post { sharedSettingsStatus = "Shared settings unavailable: ${e.message}"; acknowledge(sharedSettingsStatus) } }
        }
    }
    private val sharedPoll = object : Runnable {
        override fun run() {
            if (shareSettings && !publishingSettings && !pending && sharedSettingsRoot != null) {
                loadSharedSettings(automaticLoad = true)
            }
            handler.postDelayed(this, 5000)
        }
    }

    private var publishingSettings = false
    private fun queueSharedSettingsSave(before: PortableSettings, initialize: Boolean = false) {
        if (!shareSettings || applyingShared) return
        val root = sharedSettingsRoot ?: return
        val existing = sharedStore.getString("pendingPatch", null)
        check(existing == null || sharedStore.getString("pendingRoot", null) == root) {
            "An unsynced edit belongs to another music folder"
        }
        val patch = existing?.let(PortableWeights::parse).orEmpty().toMutableMap()
        val previous = before.values()
        for ((key, value) in commonSettings().values()) {
            val old = previous.getValue(key)
            if (value != old) {
                patch.putIfAbsent("base/$key", old)
                patch[key] = value
            }
        }
        if (initialize && patch.isEmpty()) {
            for ((key, value) in commonSettings().values()) patch["seed/$key"] = value
        }
        if (patch.isEmpty()) return
        if (sharedRoot == root && sharedBefore == null)
            for ((key, value) in previous) patch.putIfAbsent("seed/$key", value)
        sharedGeneration++
        check(sharedStore.edit().putString("pendingPatch", PortableWeights.write(patch))
            .putString("pendingRoot", root).commit()) { "Cannot queue shared settings save" }
        publishPendingSettings()
    }
    fun publishSharedSettings() = guarded { queueSharedSettingsSave(commonSettings(), initialize = true) }
    private fun publishPendingSettings() {
        if (!shareSettings || publishingSettings) return
        val payload = sharedStore.getString("pendingPatch", null) ?: return
        val root = sharedSettingsRoot ?: run {
            sharedSettingsStatus = "Saved on this device; choose a music folder to finish sharing"
            return
        }
        if (sharedStore.getString("pendingRoot", null) != root) {
            sharedSettingsStatus = "An unsynced edit belongs to another music folder"
            return
        }
        publishingSettings = true
        sharedWorker.execute {
            runCatching {
                val patch = PortableWeights.parse(payload)
                val docs = PortableSettings.documents(MusicFolderStore(context).documents(Uri.parse(root)))
                SharedWeightFile.edit(docs) { values ->
                    check(docs.names().none { it.startsWith("IgnorantShuffle.settings.sync-conflict", ignoreCase = true) }) {
                        "Resolve the Syncthing settings conflict before publishing"
                    }
                    PortableSettings.applyPatch(values, patch)
                }
                requireNotNull(docs.find(PortableWeights.FILENAME)).let(docs::read).also(PortableSettings::decode)
            }.onSuccess { text -> handler.post {
                publishingSettings = false
                val queued = sharedStore.getString("pendingPatch", null)
                if (queued == payload) {
                    sharedStore.edit().remove("pendingPatch").remove("pendingRoot").commit()
                } else if (queued != null && sharedStore.getString("pendingRoot", null) == root) {
                    val latest = PortableWeights.parse(queued).toMutableMap()
                    val published = PortableSettings.decode(text).values()
                    val sent = PortableWeights.parse(payload)
                    for ((key, value) in sent.filterKeys { !it.contains('/') && it != "initialize" }) {
                        if (published[key] == value && latest["base/$key"] == sent["base/$key"] && key in latest) {
                            if (latest[key] == value) {
                                latest.remove(key)
                                latest.remove("base/$key")
                            } else latest["base/$key"] = value
                        }
                    }
                    val edit = sharedStore.edit()
                    if (latest.keys.any { !it.contains('/') }) edit.putString("pendingPatch", PortableWeights.write(latest))
                    else edit.remove("pendingPatch").remove("pendingRoot")
                    edit.commit()
                }
                if (sharedSettingsRoot == root) { sharedRoot = root; sharedBefore = text }
                sharedSettingsStatus = "Settings saved on this device and in the shared file"
                acknowledge(sharedSettingsStatus)
                loadSharedSettings(automaticLoad = true)
            } }.onFailure { e -> handler.post {
                publishingSettings = false
                val message = "Saved on this device; shared save pending: ${e.message}"
                if (sharedSettingsStatus != message) acknowledge(message)
                sharedSettingsStatus = message
            } }
        }
    }
    fun enqueue(track: Track, atBeginning: Boolean = false) = guarded {
        check(track.selectable && !pending) { "Wait for playback confirmation" }
        val entry = QueueEntry.from(track)
        saveQueue(if (atBeginning) listOf(entry) + appQueue else appQueue + entry)
        acknowledge("Added [${if (atBeginning) 1 else appQueue.size}] ${track.title}")
    }
    fun removeQueue(id: String) = guarded { check(!pending); saveQueue(appQueue.filterNot { it.id == id }); acknowledge("Removed from queue") }
    fun clearQueue() = guarded { check(!pending); saveQueue(emptyList()); acknowledge("Queue cleared") }
    fun moveQueue(index: Int, direction: Int) = guarded {
        check(!pending)
        val value = appQueue.toMutableList()
        val target = index + direction
        require(index in value.indices && target in value.indices)
        val entry = value.removeAt(index); value.add(target, entry); saveQueue(value); acknowledge("Moved ${entry.title} to [${target + 1}]")
    }
    private fun saveQueue(value: List<QueueEntry>) {
        val temporary = tracks.filter { it.sessionOnly }.mapTo(hashSetOf()) { it.key }
        queueStore.edit().putString("entries", QueueEntry.encode(value.filterNot { it.key in temporary })).apply()
        appQueue = value; model.setQueue(value)
        if (connected) { updatePreview("App queue changed"); scheduleTimer() }
    }

    init {
        sharedStore.edit().remove("pendingSettings").apply()
        handler.postDelayed(sharedPoll, 5000)
        events = journal.tail()
        runCatching { preferenceStore.load() }.onSuccess { preferences = it }
            .onFailure { log("Preference read failed; using defaults: $it") }
        runCatching { QueueEntry.decode(queueStore.getString("entries", "[]") ?: "[]") }
            .onSuccess { appQueue = it; model.setQueue(it) }.onFailure { log("App queue could not be read: $it") }
        model.balance(preferences.balanceListening, learningCounts(), preferences.balanceStrength)
        model.smartWeights(preferences.smartWeights,learningScores())
        statistics.configureSmartWeights(preferences.smartWeights)
        automatic = preferences.automatic
        automaticStatus = if (automatic) "Waiting for a connected AIMP session" else "Timed automatic mode is off"
        log("Restored automatic preference: ${preferences.automatic}")
        log("PROCESS START; IgnorantShuffle Android ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}); Core ${ShuffleNative.coreVersion()}; Android ${Build.VERSION.RELEASE}; ${Build.MANUFACTURER} ${Build.MODEL}")
        try {
            val loaded = store.load()
            settings = loaded.first; weights = emptyMap()
            model.configure(settings, weights)
        } catch (e: Exception) { storageError = e.toString(); log("Saved settings unreadable; preserved: $e") }
    }

    fun log(text: String) {
        if (!preferences.logging) return
        val line = "${ZonedDateTime.now()} elapsed=${SystemClock.elapsedRealtime()} uptime=${SystemClock.uptimeMillis()} " +
            "run=$runId screen=${power.isInteractive} idle=${power.isDeviceIdleMode} $text"
        events = (events + line).takeLast(200)
        journalWorker.execute {
            journal.append(line)
            val failure = journal.failure
            handler.post { logError = failure }
        }
    }

    fun changePreferences(value: AppPreferences) = guarded {
        if (value == preferences) return@guarded
        val commonBefore = commonSettings()
        val preferencesBeforeLearning=preferences.smartWeights
        val timingChanged = value.leadMs != preferences.leadMs || value.reactivePlayback != preferences.reactivePlayback ||
            value.correctionDelayMs != preferences.correctionDelayMs
        if (timingChanged) check(!pending) { "Wait for the pending playback command" }
        val debugChanged = value.debugPlayback != preferences.debugPlayback
        preferenceStore.save(value)
        if (!value.logging) log("Automatic logging disabled by user")
        preferences = value
        if (commonSettings() != commonBefore) queueSharedSettingsSave(commonBefore)
        model.balance(value.balanceListening, learningCounts(),value.balanceStrength)
        model.smartWeights(value.smartWeights,learningScores())
        if(value.smartWeights!=preferencesBeforeLearning) statistics.configureSmartWeights(value.smartWeights)
        if (connected && !pending) { updatePreview("Preferences changed"); scheduleTimer() }
        if (debugChanged) {
            audit.cancel(); handler.removeCallbacks(auditPoll)
            debugStatus = if (value.debugPlayback) "Waiting for the next selected track" else "Playback debug mode is off"
            if (!value.debugPlayback) dismissDebugIssue()
            sustainCpu()
        }
        if (value.logging) log("App preferences updated: $value")
        acknowledge("Settings saved")
        refreshNotifications()
        if (timingChanged) {
            reactive.reset(); handler.removeCallbacks(reactivePoll)
            log("Automatic playback mode changed: combined=${value.reactivePlayback}; lead=${value.leadMs}ms; correctionDelay=${value.correctionDelayMs}ms")
            read()
        }
    }

    fun refreshNotifications() {
        notificationsAllowed = notifications.allowed()
        debugNotificationsAllowed = if (preferences.debugPlayback) issueNotifications.allowed() else false
        if (aimpRepeat == 1) {
            notifications.clear()
            notificationStatus = "AIMP is repeating the current track"
        } else if (!connected || storageError != null || folder.blocked) {
            notifications.clear()
            notificationStatus = if (preferences.notifyRoll) "Waiting for a connected AIMP session" else "Next-roll notifications are off"
        } else notificationStatus = notifications.render(preferences, preview, preview.track?.let(::weight) ?: 0.0,
            settings, automatic, rollSequence, playback.state, notificationToken, pending,
            playback.track?.key, model.previous())
    }

    private val environment = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { log("SYSTEM ${intent?.action}; scheduled=$scheduled") }
    }
    private val audioDevices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { statistics.engine.volumeRouteChanged(SystemClock.elapsedRealtime()) }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { statistics.engine.volumeRouteChanged(SystemClock.elapsedRealtime()) }
    }
    private fun observeVolume(info: MediaController.PlaybackInfo?) {
        if (scanning) return
        val c=native ?: return
        val now=SystemClock.elapsedRealtime()
        val track=playback.track
        val metadata=c.metadata
        val matches=track!=null && (track.mediaId?.let { it==metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) }
            ?: (track.title==metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) && track.artist==metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()))
        if(pending || reactive.waiting || !matches || c.playbackState?.state!=3) { statistics.engine.volumeRouteChanged(now);return }
        val value=info?.let {
            val route=if(Build.VERSION.SDK_INT>=30) it.volumeControlId.orEmpty() else ""
            ListeningVolume(it.playbackType,it.volumeControl,it.maxVolume,it.currentVolume,"${it.audioAttributes}/$route")
        }
        statistics.engine.observeVolume(playback.copy(track=track?.copy(statisticsIdentity=folder.statisticsKey(track))),value,now)
    }

    private fun granted(): Boolean = if (Build.VERSION.SDK_INT >= 27)
        context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)
    else AndroidSettings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        ?.split(':')?.any { ComponentName.unflattenFromString(it) == component } == true

    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { list -> guarded { attach(list.orEmpty()) } }

    fun refresh() = guarded {
        permission = granted()
        if (!permission) { stop("Notification access is not granted"); return@guarded }
        if (!listening) { manager.addOnActiveSessionsChangedListener(sessions, component, handler); listening = true }
        if (!environmentRegistered) {
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
                addAction(Intent.ACTION_SCREEN_OFF); addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(environment, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(environment, filter)
            environmentRegistered = true
            audio.registerAudioDeviceCallback(audioDevices,handler)
        }
        attach(manager.getActiveSessions(component))
    }

    private fun attach(list: List<MediaController>) {
        val matches = list.filter { it.packageName == "com.aimp.player" }
        val c = matches.firstOrNull { it.sessionToken == native?.sessionToken } ?: matches.firstOrNull()
        if (c == null) { detach("No active AIMP session. Start music in AIMP."); return }
        if (c.sessionToken == native?.sessionToken) { readAsync(); return }
        detach("Switching AIMP session")
        val cb = object : MediaController.Callback() {
            private fun active() = native?.sessionToken == c.sessionToken
            override fun onMetadataChanged(metadata: MediaMetadata?) {
                // AIMP can publish the new playlist's metadata before (or without)
                // a queue-change callback. Resolve its tracks and weights together.
                if (active()) readAsync()
            }
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (active()) guarded { log("Playback callback state=${state?.state}, position=${state?.position}"); read() }
            }
            override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) { if(active())guarded { observeVolume(info) } }
            override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) {
                if (!active()) return
                if (queue != null) scan?.queueChanged(queue.map { it.queueId to it.description.mediaId })
                readAsync()
            }
            override fun onSessionDestroyed() { if (active()) { detach("AIMP session destroyed"); refresh() } }
        }
        c.registerCallback(cb, handler)
        native = c; callback = cb; connected = true
        val compatibility = MediaControllerCompat(context, requireNotNull(MediaSessionCompat.Token.fromToken(c.sessionToken)))
        val modeCallback = object : MediaControllerCompat.Callback() {
            private fun active() = native?.sessionToken == c.sessionToken
            override fun onSessionReady() { if (active()) guarded { read() } }
            override fun onRepeatModeChanged(repeatMode: Int) { if (active()) guarded { read() } }
            override fun onShuffleModeChanged(shuffleMode: Int) { if (active()) guarded { read() } }
        }
        compat = compatibility; compatCallback = modeCallback
        compatibility.registerCallback(modeCallback, handler)
        automatic = preferences.automatic
        automaticStatus = if (automatic) "Waiting for playable track timing" else "Timed automatic mode is off"
        status = "Connected to AIMP; ${matches.size} session(s)"
        log(status)
        val aimpVersion = runCatching { context.packageManager.getPackageInfo("com.aimp.player", 0).versionName }.getOrNull()
        log("AIMP version=$aimpVersion; powerSave=${power.isPowerSaveMode}; batteryExempt=${power.isIgnoringBatteryOptimizations(context.packageName)}")
        readAsync()
    }

    private fun detach(reason: String) {
        sessionGeneration++; preparationSequence++; observationVersion++
        scan?.replaced = true
        scan = null
        resetAutomaticChecks()
        unresolved = emptyList()
        scanMatches = emptyList()
        scanStatus = ""
        statistics.flushShared()
        handler.removeCallbacks(statisticsPoll); statistics.engine.disconnect(); passCompleted = false; passStarted = false
        audit.cancel(); handler.removeCallbacks(auditPoll)
        debugStatus = if (preferences.debugPlayback) "Waiting for a connected AIMP session" else "Playback debug mode is off"
        if (pending) finish("INCONCLUSIVE: $reason")
        disableAutomatic(if (preferences.automatic) "Timed mode waiting for AIMP: $reason" else "Timed automatic mode is off")
        native?.let { c -> callback?.let { cb -> runCatching { c.unregisterCallback(cb) } } }
        compat?.let { c -> compatCallback?.let { cb -> runCatching { c.unregisterCallback(cb) } } }
        compat = null; compatCallback = null; aimpShuffle = AimpShuffleMode.UNKNOWN; aimpRepeat = -1; playlistFinished = false
        native = null; callback = null; connected = false; actions = 0
        // Disconnect cancels work, not the user's saved on/off choice.
        automatic = preferences.automatic
        forgetTemporaryRows()
        cooldownListening.disconnect(); model.disconnect(); tracks = emptyList(); playback = Playback(); preview = Choice(null); canPrevious = false
        status = reason
        notifications.clear()
        notificationStatus = if (preferences.notifyRoll) "Waiting for a connected AIMP session" else "Next-roll notifications are off"
        log(reason)
    }

    fun stop(reason: String) {
        if(environmentRegistered) audio.unregisterAudioDeviceCallback(audioDevices)
        if (environmentRegistered) runCatching { context.unregisterReceiver(environment) }
        environmentRegistered = false
        if (listening) runCatching { manager.removeOnActiveSessionsChangedListener(sessions) }
        listening = false
        detach(reason)
    }

    private fun uri(value: String?): String? = value?.takeIf { it.isNotBlank() && !Uri.parse(it).scheme.isNullOrBlank() }

    private data class SessionSnapshot(val mode: AimpShuffleMode, val repeat: Int, val state: PlaybackState?,
        val metadata: MediaMetadata?, val queue: List<Track>, val audioInfo: MediaController.PlaybackInfo?)

    private fun forgetTemporaryRows(next: List<Track> = emptyList()) {
        folder.forgetPlaybackDetails(next.mapNotNullTo(hashSetOf()) { it.aimpLink })
        val temporary = tracks.filter { it.sessionOnly }.mapTo(hashSetOf()) { it.key }
        if (temporary.isNotEmpty()) {
            appQueue = appQueue.filterNot { it.key in temporary }
            model.setQueue(appQueue)
        }
    }

    private fun readQueue(c: MediaController) = distinguishTracks(c.queue.orEmpty().map {
        val d = it.description
        val size = runCatching { d.extras?.getLong(android.provider.OpenableColumns.SIZE) }.getOrNull()
        val audio = runCatching { AudioDetails(
            d.extras?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { ms -> ms > 0 },
            d.extras?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        ) }.getOrDefault(AudioDetails())
        Track(it.queueId, d.mediaId?.takeIf(String::isNotBlank), uri(d.mediaUri?.toString()),
            d.title?.toString().orEmpty(), d.subtitle?.toString().orEmpty(), bytes = size?.takeIf { n -> n > 0 }, audio = audio)
    })

    private fun snapshot(c: MediaController, compatibility: MediaControllerCompat?): SessionSnapshot {
        val queue = readQueue(c)
        return SessionSnapshot(AimpShuffleMode.fromSession(runCatching { compatibility?.shuffleMode ?: -1 }.getOrDefault(-1)),
            runCatching { compatibility?.repeatMode ?: -1 }.getOrDefault(-1), c.playbackState, c.metadata, queue, c.playbackInfo)
    }

    private fun readAsync() {
        if (scanning) return
        val c = native ?: return
        val compatibility = compat
        val session = sessionGeneration
        val observation = ++observationVersion
        playbackWorker.execute {
            val captured = runCatching { snapshot(c, compatibility) }
            handler.post {
                if (session == sessionGeneration && observation == observationVersion && native?.sessionToken == c.sessionToken)
                    guarded { read(snapshot = captured.getOrThrow()) }
            }
        }
    }

    private fun read(rearm: Boolean = true, refreshQueue: Boolean = false, react: Boolean = true,
        snapshot: SessionSnapshot? = null) {
        if (scanning) return
        val c = native ?: return
        observationVersion++
        val mode = snapshot?.mode ?: AimpShuffleMode.fromSession(runCatching { compat?.shuffleMode ?: -1 }.getOrDefault(-1))
        if (aimpShuffle != mode) log("AIMP shuffle mode: $aimpShuffle -> $mode")
        val repeat = snapshot?.repeat ?: runCatching { compat?.repeatMode ?: -1 }.getOrDefault(-1)
        if (aimpShuffle != mode || aimpRepeat != repeat) {
            reactive.reset()
            handler.removeCallbacks(endTimer); scheduled = null
            model.setRepeatPlaylist(repeat == 2 || repeat == 3)
            model.newPass()
            passStarted = false; passCompleted = false; playlistFinished = false
        }
        aimpShuffle = mode
        aimpRepeat = repeat
        val state = if (snapshot != null) snapshot.state else c.playbackState
        val metadata = if (snapshot != null) snapshot.metadata else c.metadata
        val queue = snapshot?.queue ?: if (refreshQueue || tracks.isEmpty()) readQueue(c) else tracks
        if (queue != tracks) {
            log("CATALOG changed: ${tracks.size} -> ${queue.size} entries; targets=${queue.take(20)}")
            if (queue.map { it.observationKey }.toSet() != tracks.map { it.observationKey }.toSet()) {
                resetAutomaticChecks()
                scanMatches = emptyList()
                scanStatus = ""
            }
            forgetTemporaryRows(queue)
            tracks = queue; model.catalog(queue)
            model.balance(preferences.balanceListening,learningCounts(),preferences.balanceStrength)
            model.smartWeights(preferences.smartWeights,learningScores())
            applyWeights(preservePreview = true)
        }
        val mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        val mediaUri = uri(metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI))
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).orEmpty()
        val current = observedTrack(queue, state?.activeQueueItemId, mediaId, mediaUri, title)
        val next = Playback(state?.state ?: 0, title.ifBlank { "Unknown track" },
            metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(), state?.position ?: -1,
            if (metadata?.containsKey(MediaMetadata.METADATA_KEY_DURATION) == true)
                metadata.getLong(MediaMetadata.METADATA_KEY_DURATION) else -1,
            state?.playbackSpeed ?: 0f, state?.lastPositionUpdateTime ?: 0, current)
        if (current != null && metadata != null &&
            (next.state == PlaybackState.STATE_PLAYING || next.state == PlaybackState.STATE_PAUSED) &&
            (operation?.target == null || operation?.target == current.key)) {
            val audio = AudioDetails(next.duration.takeIf { it > 0 } ?: current.audio.durationMs,
                metadata.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty().ifBlank { current.audio.album },
                next.artist, mediaUri)
            if (folder.observe(current, audio)) {
                model.balance(preferences.balanceListening, learningCounts(), preferences.balanceStrength)
                model.smartWeights(preferences.smartWeights, learningScores())
                applyWeights(preservePreview = true)
            }
        }
        actions = state?.actions ?: 0
        if (next.title != playback.title || next.state != playback.state || next.track?.key != playback.track?.key)
            log("Observed state=${next.state}; title=${next.title}; id=$mediaId; queueId=${current?.queueId}; position=${next.position}; actions=0x${actions.toString(16)}")
        val reactiveReady = automatic && !playlistFinished && automaticPlaybackAllowed() &&
            connected && permission && storageError == null && !folder.blocked
        if (!reactiveReady) {
            reactive.reset(); handler.removeCallbacks(reactivePoll)
        } else if (react && (!pending || reactive.correcting) &&
            reactive.shouldObserve(preferences.reactivePlayback, current?.let {
                model.eligible(it) && (!finiteCycle || it.key == model.currentKey || !model.alreadyPlayed(it))
            })) {
            val target = reactive.roll?.choice?.track
            if (target != null && tracks.none { it.key == target.key }) {
                log("REACTIVE cancelled: captured target removed from AIMP playlist")
                reactive.reset()
            }
            when (val decision = reactive.observe(next, SystemClock.elapsedRealtime(), preferences.correctionDelayMs)) {
                ReactiveDecision.Wait -> {
                    statistics.engine.reject(); cooldownListening.reject()
                    handler.removeCallbacks(endTimer); scheduled = null
                    playback = next
                    scheduleReactivePoll(); sustainCpu()
                    return // Do not count the rejected fragment in history/cooldown/finite progress.
                }
                is ReactiveDecision.Correct -> {
                    statistics.engine.reject(); cooldownListening.reject()
                    playback = next
                    log("REACTIVE roll=${decision.roll.sequence}; observed=${decision.rejected}; target=${decision.roll.choice.track?.key}; stable=${preferences.correctionDelayMs}ms")
                    if (decision.roll.choice.track == null) {
                        playlistFinished = settings.finite && passCompleted
                        automaticStatus = if (playlistFinished) "Playlist completed" else "No eligible tracks"
                        endPlayback(c, corrective = true)
                    } else {
                        playChoice(decision.roll.choice, correction = decision)
                        scheduleReactivePoll()
                    }
                    return
                }
                is ReactiveDecision.Accept -> if (decision.manualOverride) {
                    log("REACTIVE manual override accepted: ${next.track?.key} selected again within ${ReactivePlayback.OVERRIDE_MS}ms")
                }
            }
        }
        // AIMP can cross the deadline before our timed dispatch runs. Audit the
        // captured roll too, so an unexpected natural next track is visible.
        val plan = scheduled
        if (preferences.debugPlayback && !audit.active && automatic && automaticPlaybackAllowed() && PlaybackAudit.handoffDue(plan, next, SystemClock.elapsedRealtime())) {
            armAudit(playback, requireNotNull(plan?.choice?.track), requireNotNull(plan).sequence)
        }
        playback = next
        observeAudit()
        var restartedObservation = false
        if (next.state == PlaybackState.STATE_PLAYING && current != null && operation?.correctivePause != true) {
            if (finiteCycle && !passStarted) { passStarted = true; statistics.shuffle("pass_started") }
            val op = operation
            val restarted = op != null && op.target == current.key && model.currentKey == current.key &&
                (op.reactiveCorrection || (op.before.track?.key == current.key &&
                    op.before.position >= 3000 && next.position in 0..999))
            val rollover = finiteCycle && preview.nextCycle && preview.track?.key == current.key &&
                (current.key != model.currentKey || restarted)
            if (rollover) {
                passCompleted = false
                statistics.shuffle("pass_started")
            }
            model.confirmPlaying(current, restarted, rollover)
            restartedObservation = restarted
            if (model.queue != appQueue) saveQueue(model.queue)
        }
        val observed = current ?: title.takeIf { it.isNotBlank() }?.let { Track(-1, mediaId, mediaUri, it, next.artist) }
        if (operation?.correctivePause != true && (operation?.target == null || operation?.target == observed?.key)) {
            cooldownListening.observe(next.copy(track = observed), SystemClock.elapsedRealtime(), System.currentTimeMillis(), restartedObservation)
            statistics.engine.observe(next.copy(track = observed?.copy(statisticsIdentity=folder.statisticsKey(observed))), SystemClock.elapsedRealtime(), System.currentTimeMillis(), restartedObservation,
                userReplay = operation?.userReplay==true, automaticTransition = operation?.automaticSelection==true || operation?.fallback==true,
                manualSwitch = operation?.let { it.target==observed?.key && !it.automaticSelection && !it.userReplay && !it.fallback && !it.reactiveCorrection }==true)
        }
        else { statistics.engine.reject(); cooldownListening.reject() }
        observeVolume(if (snapshot != null) snapshot.audioInfo else c.playbackInfo)
        handler.removeCallbacks(statisticsPoll)
        if (next.state == PlaybackState.STATE_PLAYING) handler.postDelayed(statisticsPoll, 1000)
        var commandConfirmed = false
        operation?.let { op ->
            val verified = PlaybackEvidence.confirmed(op.label, op.target, op.before, next)
            log("VERIFY ${op.label}; expected=${op.target}; actual=${next.track?.key}; state=${next.state}; position=${next.position}; matched=$verified")
            if (verified) {
                if (op.fallback) statistics.shuffle("cooldown_fallback")
                finish("OBSERVED: ${op.label} matched subsequent playback")
                commandConfirmed = true
            }
        }
        updatePreview("Playback/catalog observation")
        if (finiteCycle && !passCompleted && model.tracks.any(model::eligible) &&
            remainingEligible == 0) {
            passCompleted = true; statistics.shuffle("pass_completed")
        }
        if (rearm || commandConfirmed) scheduleTimer()
        scheduleIdentification()
    }

    private val identificationSettings = context.getSharedPreferences("identification", Context.MODE_PRIVATE)
    var identificationMode by mutableStateOf(IdentificationMode.entries.firstOrNull {
        it.name == identificationSettings.getString("mode", null)
    } ?: IdentificationMode.MANUAL); private set
    var unresolved by mutableStateOf(emptyList<Track>()); private set
    var scanStatus by mutableStateOf(""); private set
    var scanMatches by mutableStateOf(emptyList<IdentifiedFile>()); private set
    private var scan by mutableStateOf<IdentificationScan?>(null)
    val scanning get() = scan != null
    val canScan get() = !pending && connected && !folder.blocked && storageError == null &&
        playback.track?.queueId?.let { it >= 0 } == true && playback.position >= 0 && playback.duration > 0 &&
        (playback.state == PlaybackState.STATE_PLAYING || playback.state == PlaybackState.STATE_PAUSED) &&
        AimpIdentificationPlayer.supported(actions)
    private val attempted = mutableSetOf<String>()
    private var autoStopped = false
    private var retriedStart = false
    private fun resetAutomaticChecks() {
        attempted.clear()
        retriedStart = false
        autoStopped = false
        handler.removeCallbacks(autoCheck)
        autoScheduled = false
    }
    private fun needsCheck(track: Track) = track.queueId >= 0 && track.observationKey !in attempted
    private var autoScheduled = false
    private val autoCheck = Runnable {
        autoScheduled = false
        if (identificationMode == IdentificationMode.AUTOMATIC && !autoStopped && canScan &&
            !reactive.waiting && !audit.active && unresolved.isNotEmpty()) {
            val targets = unresolved.filter(::needsCheck)
            if (targets.isNotEmpty()) startScan(targets)
        }
    }

    private fun scheduleIdentification() {
        if (identificationMode == IdentificationMode.AUTOMATIC && !autoStopped &&
            canScan && !autoScheduled && unresolved.any(::needsCheck)) {
            autoScheduled = true
            handler.postDelayed(autoCheck, 750)
        }
    }

    fun changeIdentificationMode(mode: IdentificationMode) {
        identificationSettings.edit { putString("mode", mode.name) }
        identificationMode = mode
        if (mode == IdentificationMode.AUTOMATIC) folder.reload()
        resetAutomaticChecks()
        scheduleIdentification()
    }

    fun cancelScan() {
        autoStopped = true
        scan?.cancelled = true
        scanStatus = "Cancelling and restoring playback…"
    }

    fun identify(track: Track? = null) {
        if (!canScan) return
        val targets = if (track == null) unresolved else unresolved.filter { it.key == track.key }
        if (targets.isNotEmpty()) startScan(targets)
    }

    private fun startScan(targets: List<Track>) {
        val c = native ?: return
        val source = playback.track ?: return
        val task = IdentificationScan(tracks)
        val rows = targets.distinctBy { it.key }.sortedBy { it.key != source.key }
        var visited = 0
        scan = task
        scanMatches = emptyList()
        scanStatus = "Checking ${rows.size} tracks…"
        observationVersion++
        handler.removeCallbacks(endTimer)
        handler.removeCallbacks(reactivePoll)
        handler.removeCallbacks(statisticsPoll)
        handler.removeCallbacks(auditPoll)
        audit.cancel()
        scheduled = null
        reactive.reset()
        statistics.engine.reject()
        cooldownListening.reject()
        refreshNotifications()
        playbackWorker.execute {
            val result = task.run(AimpIdentificationPlayer(c), source, rows) { index, track ->
                if (track != null) visited = index + 1
                handler.post {
                    if (scan === task && !task.cancelled) scanStatus = if (track == null) "Restoring playback…"
                        else "Checking ${index + 1} of ${rows.size} · ${track.title}"
                }
            }
            handler.post {
                if (scan !== task) return@post
                scan = null
                guarded {
                    // A single request must not suppress the rest of the playlist. Successful
                    // but ambiguous probes stay available for manual review without looping.
                    if (result.cancelled || task.replaced || folder.blocked) autoStopped = true
                    if (result.problem != null) {
                        if (visited > 0 || retriedStart) autoStopped = true
                        retriedStart = true
                    }
                    if (!task.replaced && !folder.blocked) {
                        rows.take(visited).mapTo(attempted) { it.observationKey }
                        scanMatches = folder.acceptScan(result.samples)
                        model.balance(preferences.balanceListening, learningCounts(), preferences.balanceStrength)
                        model.smartWeights(preferences.smartWeights, learningScores())
                        applyWeights(preservePreview = true)
                    }
                    val status = when {
                        task.replaced -> "Playlist or playback changed. Scan stopped."
                        folder.blocked -> "Folder unavailable. Check tracks again."
                        result.problem != null -> result.problem
                        result.cancelled -> "Scan cancelled."
                        else -> "Scan complete."
                    }
                    val saved = scanMatches.count { it.saved }
                    val skipped = visited - result.samples.size
                    scanStatus = "$status ${result.samples.size} of ${rows.size} checked. ${scanMatches.size} identified ($saved from saved links)." +
                        if (skipped > 0) " $skipped unconfirmed. Retry or select manually." else ""
                    log("IDENTIFICATION $scanStatus")
                    acknowledge("$scanStatus ${unresolved.size} left to review.")
                    readAsync()
                }
            }
        }
    }

    private fun updatePreview(reason: String = "Settings changed") {
        if (scanning) return
        if (storageError != null || folder.blocked) return
        preview = model.next()
        canPrevious = model.previous() != null
        val newRolls = model.rollCount - publishedRollCount
        publishedRollCount = model.rollCount
        sessionRollCount = model.rollCount
        if (newRolls > 0) statistics.shuffle("roll", newRolls)
        if (publishedSequence != model.choiceSequence) {
            publishedSequence = model.choiceSequence; rollSequence = publishedSequence; rollReason = reason
            log("ROLL #$rollSequence reason=$reason; source=${playback.track}; choice=$preview; settings=$settings; targetWeight=${preview.track?.let(::weight)}")
        }
        refreshNotifications()
    }

    fun weight(track: Track) = weights[track.key] ?: settings.defaultWeight
    fun selectionWeight(track: Track) = model.selectionWeight(track)
    fun statisticsKey(track: Track) = folder.statisticsKey(track)

    private fun applyWeights(preservePreview: Boolean = false) {
        val unknown = mutableListOf<Track>()
        val identities = mutableMapOf<String, String>()
        val effective = folder.effective(tracks, unknown, identities)
        model.identities(identities)
        unresolved = if (folder.active && folder.files.isNotEmpty()) unknown else emptyList()
        if (weights != effective || model.settings != settings) {
            weights = effective; model.configure(settings, weights, preservePreview)
        }
    }
    private var lastFolderSnapshot: Triple<FolderConfig, List<LibraryFile>, Map<String, Map<String, Double>>>? = null
    private fun folderChanged() {
        if(!folder.busy) {
            val snapshot = Triple(folder.config, folder.files, folder.values)
            if (folder.error != null || snapshot != lastFolderSnapshot) acknowledge(folder.error ?: folder.status)
            lastFolderSnapshot = snapshot; if(shareSettings && sharedSettingsRoot != sharedRoot) loadSharedSettings(automaticLoad = true) }
        if (folder.blocked) {
            reactive.reset(); handler.removeCallbacks(reactivePoll)
            handler.removeCallbacks(endTimer); scheduled = null; preview = Choice(null)
            if (folder.error != null) disableAutomatic("Music-root weights unavailable; restore access and reload")
            refreshNotifications(); return
        }
        val configuration=folder.config to folder.files
        if(statisticsConfiguration!=configuration) {
            statisticsConfiguration=configuration
            val (roots,resolve)=folder.statisticsRoots();statistics.configureRoots(roots,resolve)
        }
        model.balance(preferences.balanceListening,learningCounts(),preferences.balanceStrength)
        model.smartWeights(preferences.smartWeights,learningScores())
        applyWeights(); updatePreview("Music-folder weights updated"); scheduleTimer()
        scheduleIdentification()
        val matched = if (folder.active && folder.files.isNotEmpty()) tracks.size - unresolved.size else 0
        log("FOLDER root=${folder.config.root}; shared=${folder.active}; matched=$matched/${tracks.size}; overrides=${folder.values.size}")
    }
    fun chooseMusicFolder(uri: Uri) = guarded { folder.select(uri) }
    fun reloadSharedWeights() {
        if (scanning) return
        folder.reload()
        loadSharedSettings(automaticLoad = true)
    }
    fun linkFile(track: Track, path: String?) { folder.link(track, path) }
    fun weightSource(track: Track): String {
        val path = folder.match(track).path
        if (folder.members(track).size > 1) return if (track.key in weights) "Shared weight" else "Shared default"
        return when {
            path != null && folder.values[folder.match(track).root]?.containsKey(path) == true -> "Music root Ã‚Â· $path"
            else -> "Default"
        }
    }

    fun configure(value: Settings) = guarded {
        check(storageError == null) { "Saved settings could not be read; existing data is preserved" }
        if (value == settings) return@guarded
        val before = commonSettings()
        store.save(value)
        if (value.finite != settings.finite) {
            passCompleted = false
            passStarted = value.finite
            if (value.finite) statistics.shuffle("pass_started")
        }
        settings = value; model.configure(value, weights)
        if (!value.finite || remainingEligible > 0) playlistFinished = false
        queueSharedSettingsSave(before)
        updatePreview(); scheduleTimer(); log("Settings changed: $value"); acknowledge("Shuffle rules saved")
    }

    fun setWeight(track: Track, text: String, inherit: Boolean = false) = guarded {
        check(!pending && storageError == null && !folder.blocked)
        val number = if (inherit) null else text.toDoubleOrNull().also {
            require(it != null && it.isFinite() && it >= 0) { "Enter a finite nonnegative weight" }
        }
        check(folder.active) { "Choose a music root before saving weights" }
        folder.edit(track, number)
    }

    fun importWeights(text: String) = guarded {
        check(!pending && storageError == null && folder.error == null) { "Restore music-folder access and reload before importing weights" }
        folder.import(text)
    }

    fun exportWeights(copy: (String) -> Unit) = guarded {
        check(!pending && storageError == null && !folder.blocked)
        folder.export(copy)
    }
    fun newPass() = guarded { model.newPass(); playlistFinished = false; passCompleted = false; passStarted = finiteCycle; if (finiteCycle) statistics.shuffle("pass_started"); updatePreview(); scheduleTimer(); log("Started a new finite pass; current track counted"); acknowledge("New pass started") }
    fun reroll() = guarded { if (!pending && aimpRepeat != 1 && preview.queueEntryId == null) { statistics.shuffle("reroll"); model.next(true); updatePreview("User reroll"); scheduleTimer(); acknowledge("Next choice rerolled") } }
    fun smartNext() = guarded { if (!pending && aimpRepeat != 1) playChoice(model.next()) }
    fun smartPrevious() = guarded { if (!pending && aimpRepeat != 1) model.previous()?.let { playChoice(it,userReplay=true) } }
    fun play(track: Track) = guarded { if (!pending) playChoice(Choice(track),userReplay=track.key==playback.track?.key, manualChoice = true) }

    fun playNotificationRoll(action: RollAction) = guarded {
        if (!notificationActionsAvailable() || !preferences.notificationNext ||
            !action.matches(notificationToken, rollSequence, preview)) {
            log("Ignored unavailable or outdated notification roll #${action.sequence}")
            return@guarded
        }
        playChoice(preview, notificationAction = action)
    }

    private fun notificationActionsAvailable() = connected && !pending && aimpRepeat != 1 && preferences.notifyRoll &&
        preferences.notificationVisibility.allows(playback.state) && storageError == null && !folder.blocked

    fun playNotificationPrevious(action: PreviousRollAction) = guarded {
        val previous = model.previous()
        if (!notificationActionsAvailable() || !preferences.notificationPrevious || !action.matches(notificationToken, rollSequence, playback.track?.key, previous)) {
            log("Ignored unavailable or outdated notification Previous for roll #${action.sequence}")
            return@guarded
        }
        playChoice(requireNotNull(previous), previousAction = action, userReplay = true)
    }

    private fun playChoice(choice: Choice, planned: ScheduledRoll? = null, notificationAction: RollAction? = null,
        previousAction: PreviousRollAction? = null, correction: ReactiveDecision.Correct? = null, userReplay: Boolean = false, manualChoice: Boolean = false, refreshSource: Boolean = true) {
        check(storageError == null && !folder.blocked) { "Storage is loading/unavailable; playback selection disabled" }
        val target = choice.track ?: run { result = "No eligible tracks / finite pass complete"; return }
        // Manual requests refresh the queue. Timed requests already performed a
        // lightweight source read; do not refetch/hash the whole queue twice here.
        if (refreshSource && planned == null && correction == null) {
            if (pending) return
            val c = native ?: error("No AIMP session")
            val compatibility = compat
            val session = sessionGeneration
            val request = ++preparationSequence
            commandPending = true
            val preparationTimeout = Runnable {
                if (request == preparationSequence && pending && operation == null) {
                    preparationSequence++
                    commandPending = false
                    result = "AIMP playlist read timed out; no command sent"
                    acknowledge(result)
                    scheduleTimer()
                }
            }
            handler.postDelayed(preparationTimeout, 8000)
            result = "Preparing: ${target.title}"
            reactive.reset(); handler.removeCallbacks(reactivePoll)
            handler.removeCallbacks(endTimer); scheduled = null
            playbackWorker.execute {
                val captured = runCatching { snapshot(c, compatibility) }
                handler.post {
                    // A disconnected session must not dispatch into its replacement.
                    handler.removeCallbacks(preparationTimeout)
                    if (session != sessionGeneration || request != preparationSequence || native?.sessionToken != c.sessionToken) return@post
                    commandPending = false
                    guarded {
                        read(react = false, snapshot = captured.getOrThrow())
                        playChoice(choice, planned, notificationAction, previousAction, correction,
                            userReplay, manualChoice, refreshSource = false)
                    }
                }
            }
            return
        }
        if (pending || (!manualChoice && aimpRepeat == 1)) return
        if (notificationAction != null && (!notificationActionsAvailable() || !preferences.notificationNext || !notificationAction.matches(notificationToken, rollSequence, preview))) {
            log("Notification roll #${notificationAction.sequence} cancelled after playback/catalog changed")
            return
        }
        if (previousAction != null && (!notificationActionsAvailable() || !preferences.notificationPrevious ||
            !previousAction.matches(notificationToken, rollSequence, playback.track?.key, model.previous()))) {
            log("Notification Previous cancelled after playback/catalog/history changed")
            return
        }
        if (planned != null && (!automaticPlaybackAllowed() || !HandoffPolicy.valid(planned, timing(), model.choiceSequence, SystemClock.elapsedRealtime(), aimpShuffle))) {
            log("Timed choice cancelled: source/timing changed during revalidation"); scheduleTimer(); return
        }
        val fresh = tracks.firstOrNull { it.key == target.key } ?: error("Queue changed; choose again")
        val uniqueMediaId = tracks.none { it.mediaId == fresh.mediaId && it.key != fresh.key }
        if (!manualChoice && !model.eligible(fresh)) {
            updatePreview("Target is below the minimum weight"); scheduleTimer()
            acknowledge("Song change cancelled: target is below the minimum weight")
            return
        }
        val c = native ?: error("No AIMP session")
        check(granted()) { "Notification access was revoked" }
        if (correction != null) check(automatic && automaticPlaybackAllowed() &&
            playback.track?.key == correction.rejected && playback.state == PlaybackState.STATE_PLAYING) {
            "Reactive correction cancelled: playback or mode changed"
        }
        else reactive.reset()
        val transport = c.transportControls
        val sequence = correction?.roll?.sequence ?: planned?.sequence ?: rollSequence
        log("DISPATCH roll=$sequence; source=${playback.track}; target=$fresh; choice=$choice")
        model.requested(choice)
        if (preferences.debugPlayback) armAudit(playback, fresh, sequence)
        begin("Play ${fresh.title}", fresh.key, reactiveCorrection = correction != null, fallback = choice.cooldownFallback,
            userReplay=userReplay,automaticSelection=planned!=null || correction!=null)
        val supported = actions
        val command = operation
        val session = sessionGeneration
        playbackWorker.execute {
            if (operation !== command || sessionGeneration != session) return@execute
            runCatching {
                when {
                    uniqueMediaId && fresh.mediaId != null && supported and PlaybackState.ACTION_PLAY_FROM_MEDIA_ID != 0L -> transport.playFromMediaId(fresh.mediaId, null)
                    fresh.queueId >= 0 && supported and PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM != 0L -> transport.skipToQueueItem(fresh.queueId)
                    fresh.uri != null && supported and PlaybackState.ACTION_PLAY_FROM_URI != 0L -> transport.playFromUri(Uri.parse(fresh.uri), null)
                    else -> error("AIMP advertises no supported selection command for this track")
                }
            }.onFailure { error -> handler.post {
                if (operation === command) finish("EXCEPTION: ${error.message}")
            } }
        }
    }

    fun basic(play: Boolean, expectedSource: String? = null) = guarded {
        if (pending) return@guarded
        val c = native ?: error("No AIMP session")
        reactive.reset(); handler.removeCallbacks(reactivePoll)
        read(react = false); check(granted())
        reactive.reset()
        if (expectedSource != null && (!automaticPlaybackAllowed() || !EndTiming.due(timing(), expectedSource, SystemClock.elapsedRealtime(), preferences.leadMs))) {
            log("Timed pause cancelled: source/timing changed during revalidation"); return@guarded
        }
        check(supportsBasic(play)) { "AIMP does not advertise this command" }
        begin(if (play) "Play" else "Pause", null)
        if (play) c.transportControls.play() else c.transportControls.pause()
    }

    private fun endPlayback(controller: MediaController, corrective: Boolean) {
        if (playlistFinished && actions and PlaybackState.ACTION_STOP != 0L) {
            begin("Stop", null, correctivePause = corrective)
            controller.transportControls.stop()
        } else {
            check(supportsBasic(false)) { "AIMP does not advertise Pause" }
            begin("Pause", null, correctivePause = corrective)
            controller.transportControls.pause()
        }
    }

    fun supportsBasic(play: Boolean) = actions and (if (play) PlaybackState.ACTION_PLAY else PlaybackState.ACTION_PAUSE) != 0L

    private val timeout = Runnable {
        guarded { read() }
        if (pending) finish("INCONCLUSIVE after 8 seconds; no confirming playback. No retry sent.")
    }
    private fun begin(label: String, key: String?, correctivePause: Boolean = false, reactiveCorrection: Boolean = false, fallback: Boolean = false,
        userReplay: Boolean = false, automaticSelection: Boolean = false) {
        handler.removeCallbacks(endTimer); scheduled = null
        operation = Pending(label, key, playback, correctivePause, reactiveCorrection, fallback,userReplay,automaticSelection); commandPending = true
        result = "Waiting for AIMP: $label"; acknowledge(result)
        log("COMMAND $label; target=$key")
        handler.postDelayed(timeout, 8000)
        sustainCpu()
        refreshNotifications()
    }
    private fun finish(message: String) {
        handler.removeCallbacks(timeout); operation = null; commandPending = false; model.cancelRequest()
        result = message
        visibleResult?.let(::acknowledge)
        log("RESULT $message")
        if (!PlaybackEvidence.isConfirmation(message)) disableAutomatic("Timed mode stopped after unconfirmed command")
        refreshNotifications()
    }

    fun changeAutomatic(enabled: Boolean) = guarded {
        if (enabled) check(connected && permission && storageError == null && !pending && !folder.blocked) { "Connect AIMP and finish loading/current commands first" }
        val saved = preferences.copy(automatic = enabled)
        preferenceStore.save(saved)
        preferences = saved
        log("USER saved timed automatic preference=$enabled")
        model.newPass()
        passStarted = false; passCompleted = false; playlistFinished = false
        if (!enabled) { disableAutomatic("Timed automatic mode is off"); return@guarded }
        automatic = true
        log("USER ENABLED weighted shuffle; reactive=${preferences.reactivePlayback}; lead=${preferences.leadMs}ms; CPU protection while playing; no queue insertion")
        read()
        refreshNotifications()
    }

    private fun disableAutomatic(reason: String) {
        handler.removeCallbacks(endTimer); scheduled = null
        reactive.reset(); handler.removeCallbacks(reactivePoll)
        if (automatic) log(reason)
        automatic = false; automaticStatus = reason; acknowledge(reason)
        cpu.update(false)
        refreshNotifications()
    }

    private fun timing() = TimingSnapshot(playback.track?.key, playback.state, playback.position,
        playback.duration, playback.speed, playback.updatedAt)

    internal fun hasTrackEndTiming() =
        EndTiming.delayMillis(timing(), SystemClock.elapsedRealtime(), preferences.leadMs) != null

    private fun automaticPlaybackAllowed() = aimpShuffle == AimpShuffleMode.ON && (aimpRepeat == 0 || aimpRepeat == 2 || aimpRepeat == 3)

    private fun scheduleTimer() {
        handler.removeCallbacks(endTimer); scheduled = null
        sustainCpu()
        if (!automatic || !connected || !permission || storageError != null || pending || folder.blocked) return
        if (playlistFinished) { automaticStatus = "Playlist completed"; return }
        if (!automaticPlaybackAllowed()) {
            reactive.reset(); handler.removeCallbacks(reactivePoll)
            automaticStatus = if (aimpShuffle == AimpShuffleMode.OFF) "Waiting: turn Shuffle on in AIMP" else if (aimpRepeat == 1) "AIMP is repeating the current track" else "Waiting for AIMP to report shuffle and repeat modes"
            return
        }
        run {
            if (playback.state == PlaybackState.STATE_PLAYING && playback.track != null) {
                // Settings/reroll can run while an unexpected fragment is settling.
                // Keep the last accepted source, not that unaccepted fragment.
                model.currentKey?.let { reactive.arm(it, preview, model.choiceSequence) }
            }
            if (!reactive.timedPlaybackReady(playback, model.currentKey)) {
                automaticStatus = "Waiting for playback / minimum-weight or early-skip correction"
                return
            }
        }
        val delay = EndTiming.delayMillis(timing(), SystemClock.elapsedRealtime(), preferences.leadMs)
        if (delay == null) {
            automaticStatus = if (preferences.reactivePlayback)
                "Combined: early-skip correction active; waiting for usable track-end timing"
                else "Waiting for PLAYING state with a known track, position, speed and duration"
            return
        }
        scheduled = ScheduledRoll(requireNotNull(playback.track).key, preview, model.choiceSequence,
            SystemClock.elapsedRealtime() + delay, SystemClock.uptimeMillis() + delay, preferences.leadMs)
        automaticStatus = "${if (preferences.reactivePlayback) "Combined: " else ""}Timed switch in approximately ${delay / 1000}s; lead ${preferences.leadMs}ms. AIMP/Android timing can differ."
        log("TIMER armed roll=$rollSequence target=${preview.track}; delay=$delay; scheduled=$scheduled; sample=${timing()}")
        handler.postDelayed(endTimer, delay)
    }

    private fun sustainCpu() {
        // AIMP can briefly report PAUSED/BUFFERING during the requested handoff.
        // Keep the bounded command-confirmation window awake through that state.
        val ready = automatic && automaticPlaybackAllowed() && connected && permission && storageError == null && !folder.blocked
        cpu.update((preferences.debugPlayback && audit.active && connected && permission) ||
            if (preferences.reactivePlayback || reactive.waiting) ready && (pending || reactive.waiting || playback.state == PlaybackState.STATE_PLAYING)
            else CpuProtection.needed(ready, pending, timing(), SystemClock.elapsedRealtime(), preferences.leadMs))
    }

    private fun scheduleReactivePoll() {
        handler.removeCallbacks(reactivePoll)
        if (reactive.waiting) handler.postDelayed(reactivePoll,
            reactive.nextCheckDelayMillis(SystemClock.elapsedRealtime(), preferences.correctionDelayMs))
    }

    // Poll only during settling, a bounded AIMP pause gap, or correction confirmation.
    private val reactivePoll = Runnable {
        if (automatic && connected && reactive.waiting) guarded { read() }
    }

    fun dismissDebugIssue() { debugIssue = null; issueNotifications.clear() }

    private fun armAudit(before: Playback, target: Track, sequence: Long) {
        audit.arm(before, target, sequence, SystemClock.elapsedRealtime())
        debugStatus = "Checking roll #$sequence: ${target.title}"
        log("DEBUG EXPECT roll=$sequence source=${before.track?.key} target=${target.key} title=${target.title}")
        handler.removeCallbacks(auditPoll); handler.postDelayed(auditPoll, 250)
    }

    private fun observeAudit() {
        val result = audit.observe(playback, SystemClock.elapsedRealtime()) ?: return
        handler.removeCallbacks(auditPoll)
        debugStatus = result.message
        log("DEBUG ${if (result.matched) "MATCH" else "ISSUE"}: ${result.message}")
        if (!result.matched) {
            debugIssue = result.message
            debugNotificationsAllowed = issueNotifications.show(result.message, preferences.accent)
            if (!debugNotificationsAllowed) log("DEBUG issue notification blocked; issue remains visible in the app")
        }
        sustainCpu()
    }

    private val auditPoll = object : Runnable {
        override fun run() {
            if (!preferences.debugPlayback || !audit.active || !connected) return
            guarded { read(rearm = false) }
            if (audit.active) handler.postDelayed(this, 250)
        }
    }

    private val endTimer = Runnable {
        val planned = scheduled
        scheduled = null
        guarded {
            if (automatic && !pending && planned != null) {
                log("TIMER fired roll=${planned.sequence}; elapsedLate=${SystemClock.elapsedRealtime() - planned.elapsedDeadline}ms; uptimeLate=${SystemClock.uptimeMillis() - planned.uptimeDeadline}ms")
                val beforeHandoff = playback
                read(rearm = false)
                if (!pending && automatic && automaticPlaybackAllowed() && HandoffPolicy.valid(planned, timing(), model.choiceSequence, SystemClock.elapsedRealtime(), aimpShuffle)) {
                    log("Timed deadline reached for ${planned.source}; captured roll=${planned.sequence}")
                    val choice = planned.choice
                    if (choice.track == null) {
                        playlistFinished = settings.finite && passCompleted
                        automaticStatus = if (playlistFinished) "Playlist completed" else "No eligible tracks"
                        native?.let { endPlayback(it, corrective = false) }
                    } else playChoice(choice, planned)
                } else {
                    if (preferences.debugPlayback && !audit.active && automaticPlaybackAllowed() && PlaybackAudit.handoffDue(planned, playback, SystemClock.elapsedRealtime())) {
                        armAudit(beforeHandoff, requireNotNull(planned.choice.track), planned.sequence)
                        observeAudit()
                    }
                    log("HANDOFF CANCELLED: planned=$planned; actual=$playback; currentRoll=${model.choiceSequence}. " +
                        if (preferences.reactivePlayback) "Combined mode follows observed playback." else "AIMP/manual playback left unchanged.")
                    scheduleTimer()
                }
            }
        }
    }

    private inline fun guarded(action: () -> Unit) {
        try { action() }
        catch (e: Exception) {
            if (commandPending) finish("EXCEPTION: ${e.message}")
            result = e.message ?: e.toString(); acknowledge(result); log("ERROR: $e")
            disableAutomatic("Timed mode stopped after an error")
            if (e is SecurityException) stop("Session access denied; check notification access")
        } catch (e: LinkageError) {
            disableAutomatic("Timed mode stopped: native library unavailable")
            result = "Native shuffle library unavailable: $e"; storageError = result; log(result)
        }
    }

    val passCount get() = model.eligibleCount(true)
    fun savedEvents(): List<String> = journal.contents().lineSequence().filter(String::isNotBlank).toList()
    private var reference by mutableStateOf<AimpSessionReport?>(null)
    var sessionReport by mutableStateOf(""); private set
    var sampling by mutableStateOf(false); private set
    val hasReference get() = reference != null

    fun captureSession(compare: Boolean) {
        if (sampling) return
        val controller = native ?: run { sessionReport = "Start playback in AIMP and grant notification access."; return }
        val baseline = if (compare) reference else null
        sampling = true
        playbackWorker.execute {
            val result = runCatching {
                val sample = AimpSessionReport.read(controller)
                check(sample.ids.isNotEmpty()) { "AIMP has no playlist rows yet. Try again after playback starts." }
                sample to (baseline?.compare(sample) ?: sample.summary)
            }
            handler.post {
                sampling = false
                if (controller.sessionToken != native?.sessionToken) {
                    sessionReport = "AIMP reconnected during capture. Try again."
                } else result.fold({ (sample, report) ->
                    if (baseline == null) reference = sample
                    sessionReport = report
                }, { sessionReport = "Capture failed: ${it.message}" })
            }
        }
    }

    fun clearSessionReport() {
        reference = null
        sessionReport = ""
    }

    fun report(full: Boolean = false): String = buildString {
        appendLine("Diagnostic export: ${ZonedDateTime.now()}")
        appendLine((context.applicationContext as ShuffleApplication).updates.snapshot())
        appendLine("IgnorantShuffle Android ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}); Core ${ShuffleNative.coreVersion()}\n$status\n$settings\n$playback\nPreview: $preview\nResult: $result")
        appendLine("Preferences: $preferences; log error: ${journal.failure}; roll=$rollSequence reason=$rollReason")
        appendLine("Playback debug: $debugStatus; issue=$debugIssue; notificationAllowed=$debugNotificationsAllowed")
        appendLine("Scheduled: $scheduled; screen=${power.isInteractive}; idle=${power.isDeviceIdleMode}")
        appendLine("CPU held=${wake.isHeld}; powerSave=${power.isPowerSaveMode}; batteryExempt=${power.isIgnoringBatteryOptimizations(context.packageName)}")
        appendLine("Music folder: ${folder.config}; busy=${folder.busy}; error=${folder.error}; ${folder.status}")
        (if (full) tracks else tracks.take(20)).forEach { appendLine("TRACK $it key=${it.key} weight=${weight(it)} source=${weightSource(it)} fileMatch=${folder.match(it)}") }
        if (!full && tracks.size > 20) appendLine("Queue truncated in summary; export full log for every track")
        appendLine("Queue: ${tracks.size}; explicit weights: ${weights.size}; current-pass starts: ${passCount}")
        appendLine("Weighted shuffle enabled: $automatic; AIMP shuffle=$aimpShuffle; $automaticStatus")
        appendLine("Experimental combined playback: ${preferences.reactivePlayback}; settle=${preferences.correctionDelayMs}ms; override=${ReactivePlayback.OVERRIDE_MS}ms; pauseGrace=${ReactivePlayback.PAUSE_GRACE_MS}ms")
        appendLine(if (preferences.reactivePlayback) "Timed track-end switches plus early AIMP-skip corrections."
            else "Immediate companion controls; AIMP's own next-track selection is independent.")
        if (full) appendLine(journal.contents())
        else events.takeLast(100).forEach { appendLine(it) }
    }
}
