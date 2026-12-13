# Android companion architecture

Windows and Android live in this repository. Both compile `src/selection.cpp`:
weighted draws, zero exclusions, cooldown fallback and finite-pass filtering have
one implementation. `plan_next` composes those rules for the Android controller.
The Windows SDK adapter retains its native lookahead/history behavior.

Android uses Kotlin/Compose, a small JNI bridge, and AIMP's exposed MediaSession.
It does not own an audio player. Notification access grants session discovery;
no notification content is inspected. The separate AIMP Media Probe remains a
diagnostic tool and is not modified or replaced by the companion.

Phone tests showed immediate media-ID/queue selection working. Queue insertion
and append did not establish scheduling support. Consequently the first app
provides explicit Smart Next/Previous and an optional automatic weighted shuffle.
The timer switches near the estimated end, may clip endings, can be delayed by
Android, and does not replace headset/lock-screen Next. The saved automatic preference is restored at startup and after connection loss;
commands wait for a connected session with usable timing and AIMP Shuffle on. It must not fight manual track selections or retry failed
commands in a loop. This is not equivalent to Windows's pre-playback GetNext hook.

v0.2 holds renewable bounded CPU leases only during valid timed playback/pending
handoff and releases them on pause/off/disconnect. This addresses Handler uptime
deadlines slipping during deep sleep, with an explicit battery cost. Each deadline
captures its published choice and roll sequence; its lightweight revalidation does
not refetch/hash the queue twice. Queue additions/reorders preserve a valid roll;
target removal invalidates it. Roll/dispatch/observed-result and both-clock logs
are automatic and persisted by default. Device testing remains necessary.

Presentation preferences are stored separately from weight/rule settings. Theme,
accent, logging and notification-stat edits cannot consume progress or reroll.
Status notifications are optional, quiet, private, and independent of media buttons.

Only observed PLAYING tracks advance history/cooldown/finite progress. Previewing,
rerolling, UI redraws and command dispatch do not consume tracks. One command can
be pending at a time, with a bounded confirmation timeout.

Queue IDs are volatile. Persistent Android identities are used only for file links
and listening history. Each selected music root has its own file index and
`IgnorantShuffle.weights.tsv`. Indexes, root selections and links are cached
privately; track weights never are. Matching spans the selected roots and
uses location, then title/artist, file size, album and duration when available.
Playback metadata supplements queue descriptions for the active row. Ambiguous matches
require an explicit link. The private music-folder index stores links by media
identity and recording details. For repeated labels without an AIMP playlist
media ID, the fallback is the position in a hash of the ordered title/artist
list. For AIMP playlist IDs, matching ignores delayed subtitle changes and
avoids carrying an old position into a newly imported playlist. Conflicting recording details cannot identify a
unique file. Queue requests tied only to a volatile row ID expire on catalog
change or disconnect.
Weights I/O is serialized off the playback/UI thread. Each edit rereads its
root file; import replaces it and export copies the original text. See
[folder storage](shared-music-folder.md).

The automatic lead is configurable from 0 to 5000 ms (300 by default). A scheduled
roll captures its lead for deadline validation. Notifications can include paused
playback or be limited to PLAYING. Exports have a dated `.log` name and time header.

Maintain both by running the common C++ tests and the Windows x64/x86 regression
suites whenever selection changes. Android additionally needs Kotlin state-machine
tests, lint, native builds, and real-phone playback checks. Platform limitations
belong in the UI and release notes, not implicit assumptions in the shared rules.

Android updates are application-scoped and independent of the playback controller.
Stable combined releases identify Android using the APK's app-specific version;
legacy Android-tagged releases remain readable, with optional preview inclusion.
Network/file verification runs on a separate worker; downloads and
installer handoff require user actions. The app validates hash, identity, version,
signing key and ABI and uses a narrow private APK FileProvider. Daily foreground
checks can be disabled. See [Android updates](android-updates.md).

## Following AIMP shuffle mode and manual queue limitations

The Player switch **Enable weighted shuffle** enables automatic playback of the
weighted choice, the configured number of milliseconds before the estimated
track end. `MediaControllerCompat.getShuffleMode()` and its session-ready / mode
callbacks gate the timer. Shuffle off or unknown cancels automatic handoffs and
releases the timing wake lock; turning AIMP Shuffle on resumes an enabled app.
An in-flight timer checks the mode again before dispatch. Explicit Play / Next /
Previous actions remain user commands and do not change AIMP's shuffle setting.

AIMP's MediaSession queue is its playlist, **not its separate manual queue**.
Do not interpret a nonempty session list as queued requests. Inspection of the
public AIMP 4.31.1750 APK (SHA256
`42c1838b9b228d5c981f48c4822729b4d50f6774e27e200706190a10a6b45d75`)
confirms its session list is built from playlist items and its browser routes
cover folders, music library and playlists, with no manual-queue route or count.
Automatic waiting for that private queue to drain cannot currently be implemented
through this integration. Turn off **Enable weighted shuffle** while using AIMP's
manual queue, then enable it again after the queue finishes.

References: [Android compatibility controller](https://developer.android.com/reference/android/support/v4/media/session/MediaControllerCompat),
[AIMP's explanation of its manual queue](https://aimp.ru/blogs/?p=1589),
[official APK download](https://aimp.ru/?do=download&os=android).

## Drawer, app queue and local statistics

Only the selected drawer page is composed. Each page retains saveable scroll and
search state. Playlist rows expose file details on demand; Logs moves diagnostic
settings to Diagnostics and loads/filters saved events off the UI thread.

The app queue stores stable identities and individual entry IDs in a separate
private preference file. It resolves targets against the current AIMP catalog,
keeps unavailable entries for later, and prioritizes available entries over weighted
rolls. A request token is removed only on accepted playback of its target; failures,
previews and duplicate callbacks cannot drain the queue. Duplicate track requests
are separate entries, and a same-track repeat needs observed restart evidence.
AIMP's private queue is still independent, so its limitation above still applies.

Listening accounting has its own reducer and serialized SQLite worker in
`noBackupFilesDir`. Only accepted playback observations reach it; reactive settling
and rejected fragments break the baseline. The one-second observer uses monotonic
intervals and validates position advancement. It neither fetches the full playlist
each second nor requests additional CPU leases. Missing observations may therefore
undercount screen-off listening; they never fill a gap after sleep or disconnect.
Database reads, writes and exports run off the playback/UI thread. See the
[statistics contract](android-statistics.md) for thresholds, date attribution,
privacy, export fields and device checks.

Listening balance applies a bounded 0.25–4× multiplier derived from qualified
all-time synced play counts using the shared C++ learning calculation before
passing weights to the native planner.
Eligibility still uses saved base weights. The catalog mean is calculated once,
not for every candidate. Newly learned counts affect future rolls and do not
replace the currently published choice. Windows uses the same learning formula;
portable weights are unchanged and statistics sidecars share counts and feedback.

Smart weights use additive bounded preference scores. SQLite version 3 migrates
version 1/2 history, feedback and collection settings. The private no-backup database
retains pending observations; per-device portable sidecars in each music root
share cumulative records and stable IDs with Windows. Worker-side file reads,
merging and atomic replacement preserve weights and other devices' shards.
A serialized transaction deduplicates each local signal, and shared-ledger folding
enforces the +1.5% positive session budget. Pause stops new local learning; imports
can still change totals. Clear writes synchronized tombstones and clears known
feedback. See [portable schema](statistics-files.md).

The listening reducer only rewards qualified replays and qualified volume rises.
Completion requires observed media progress, a near-end position and no seek/long
gap ambiguity. Volume sampling uses MediaController playback info and its callback;
audio-device changes reset its stable baseline. Command/track mismatches and
reactive fragments are excluded. Native same-track wraps are weak replay evidence;
known automatic companion same-track selections are excluded. Smart settings have
independent signal toggles, learning strength and an overall ±5/15/25% limit.
Listening-balance strength softens its multiplier toward one using an exponent.
