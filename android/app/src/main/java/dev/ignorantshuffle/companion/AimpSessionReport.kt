package dev.ignorantshuffle.companion

import android.media.MediaMetadata
import android.media.session.MediaController
import android.provider.OpenableColumns

/** A read-only sample of AIMP's public MediaSession, independent of file matching. */
data class AimpSessionReport(
    val playlist: String, val ids: List<String?>, val activeId: String?, val activeRow: Long?,
    val duration: Long?, val summary: String
) {
    fun compare(current: AimpSessionReport): String = buildString {
        val old = ids.withIndex().groupBy({ it.value }, { it.index })
        val new = current.ids.withIndex().groupBy({ it.value }, { it.index })
        val common = old.keys.filter { it != null && old[it]?.size == 1 && new[it]?.size == 1 }
        val moved = common.count { old[it] != new[it] }
        appendLine("Playlist: $playlist → ${current.playlist}")
        appendLine("Rows: ${ids.size} → ${current.ids.size} · Shared unique IDs: ${common.size} · Moved: $moved")
        appendLine("Active queue ID: ${activeRow ?: "—"} → ${current.activeRow ?: "—"}")
        appendLine("Duration (ms): ${duration ?: "—"} → ${current.duration ?: "—"}")
        appendLine(when {
            activeId == null || current.activeId == null -> "Active media ID unavailable"
            activeId != current.activeId -> "Active media ID changed"
            duration != null && current.duration != null && duration != current.duration ->
                "Same media ID, different duration. Verify the file."
            else -> "Active media ID unchanged"
        })
        appendLine("Original ID: ${activeId ?: "—"}")
        appendLine()
        append(current.summary)
    }

    companion object {
        fun read(controller: MediaController): AimpSessionReport {
            val queue = controller.queue.orEmpty()
            val metadata = controller.metadata
            val active = controller.playbackState?.activeQueueItemId?.takeIf { it >= 0 }
            val row = queue.firstOrNull { it.queueId == active }?.description
            val id = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() }
            val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 }
            val playlist = controller.queueTitle?.toString() ?: "Unnamed"
            val ids = queue.map { it.description.mediaId?.takeIf(String::isNotBlank) }
            val summary = buildString {
                appendLine("$playlist · ${queue.size} rows")
                appendLine("Playing: ${metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "—"}")
                appendLine("Artist: ${metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "—"}")
                appendLine("Album: ${metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "—"}")
                appendLine("Duration: ${duration?.let { "$it ms" } ?: "—"}")
                appendLine("Active queue ID: ${active ?: "—"}")
                appendLine("Playback media ID: ${id ?: "—"}")
                appendLine("Row media ID: ${row?.mediaId ?: "—"}")
                appendLine("Row subtitle: ${row?.subtitle ?: "—"} · Description: ${row?.description ?: "—"}")
                appendLine("Playback URI: ${if (metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI).isNullOrBlank()) "absent" else "present"}")
                appendLine("Rows with media ID: ${ids.count { it != null }} · URI: ${queue.count { it.description.mediaUri != null }}")
                appendLine("Rows with size: ${queue.count { it.description.extras?.containsKey(OpenableColumns.SIZE) == true }}")
                appendLine("Row extras: ${row?.extras?.keySet()?.sorted()?.joinToString().orEmpty().ifBlank { "none" }}")
                append("Playback fields: " + metadata?.keySet()?.map { it.substringAfterLast('.') }?.sorted()?.joinToString().orEmpty().ifBlank { "none" })
            }
            return AimpSessionReport(playlist, ids, id, active, duration, summary)
        }
    }
}
