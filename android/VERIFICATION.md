# Track identification on the Android 36 emulator — 2026-12-13

Tested with the AIMP 4.31.1750 playlist below. Preparing a different media ID
left the old metadata in place. Selecting a queue item started playback even
from pause. The scan therefore explicitly allows for short audible clips.

- With Bridge paused at 24 seconds, a manual scan matched both versions of
  Twin and returned to Bridge paused at 24 seconds. The queued Twin remained
  queued and neither probe appeared in IgnorantShuffle listening history.
- The transport test also restored playing audio and handled cancellation after
  the first match. Seek verification allows 500 ms for player reporting.
- After assigning weights of 2 and 9 and importing A again with a new UUID,
  the current Twin matched passively. Automatic mode probed only the other
  Twin, recovered its saved file association and restored both weights.
- The JVM tests exercise stale metadata, unavailable duration, external track
  changes, cancellation and repeated IDs. The emulator tests used the public
  media session and Android controller, without driving the Compose UI.

# Track IDs in AIMP 4.31.1750 on the Android 36 emulator — 2026-12-13

In **Support → Debug → AIMP track IDs**, capture a reference while a known
recording is playing. Toggle Shuffle in AIMP, then compare. Switch to another
saved playlist and back, select the same recording and compare again. Keep
IgnorantShuffle running. The reference stays in process memory. Copy report
includes media IDs, playlist and song metadata. Review it before sharing.

A real MediaSession test used two MP3s named Twin.mp3 in different directories,
both tagged Twin / Probe / Test, with durations of 125 and 146 seconds.
A third track, Bridge, separated them in playlist A and was alone in B.

- All three rows had media IDs. None had a media URI, size or extras. Playback
  included artist, album and duration, without a media URI. One row initially
  had empty subtitle and description before its tags loaded.
- Shuffle moved the 146-second track from queue ID 2 to 0. Its media ID kept
  the form `playlist:track/<playlist UUID>/2`. The app's comparison reported
  three shared unique IDs and two moved rows. Turning Shuffle off reversed it.
- Selecting B and returning to A through the existing playlists with Shuffle on
  preserved the full media ID. Force-stopping AIMP and launching it normally
  also preserved the ID.
- Opening A.m3u8 again via ACTION_VIEW created another A in AIMP's media
  browser with a new UUID. IDs are local to a playlist instance. An unchanged
  ID alone cannot prove file identity following a manual playlist edit.

These checks concern the session data. The emulator test used public media
controls and did not verify the Compose layout or weight editing on a phone.

# Static playback feedback and background requests — 2026-11-15

- Playback buttons draw static Requested feedback before dispatch; no spinner or
  animated feedback banner. Removed the artificial one-second button cooldown.
- Manual playback queue reads, track construction/hashing and transport commands
  run on a dedicated worker. Metadata/queue callback snapshots are read there too;
  controller/model/UI updates remain on the main thread. Stale session snapshots
  and cancelled commands are discarded; preparation has an eight-second timeout.
- Diagnostic journal appends run on a separate serial worker. Track hashes retain
  the same persisted keys while avoiding per-byte formatted-string allocation.

Phone checks remaining: use a large playlist and tap Next, Previous and Play now;
Requested should appear first, with no spinner/slide animation. Scroll the playlist
while AIMP responds; the UI should remain responsive. Tap repeatedly: only one
request should dispatch. Disconnect/reconnect AIMP during a request: old work must
not switch the new session. Recheck minimum weight 7, queue consumption, history,
notification actions, automatic screen-off switching and diagnostic log export.
Actual AIMP response latency and OEM behavior require phone verification.

# Android playback and saving follow-up — 2026-11-15

Implemented: unchanged reloads retain rolls; metadata changes refresh playlist weights;
corner readiness indicator; immediate haptic and one-second Requested feedback for
Previous / Next / Play now; Refresh appears only while disconnected. Saving shared
rules or learning options automatically writes the settings file when sharing is on.
Unpublished settings are persisted and retried after reopening. Appearance,
notifications and playback preferences remain in the device's atomic preferences file.
Enabling sharing publishes the current local common settings; explicit Reload shared
imports remote values. Previously reverted values must be set again.

Minimum-weight eligibility now includes app-queue choices and dispatch validation.
Excluded queued entries remain stored and become available if eligible later.
Timed mode corrects below-minimum early skips while automatic shuffle and AIMP
shuffle are on, even with combined early-skip correction off. Play now remains an
explicit manual override. Android/AIMP can briefly play a rejected fragment before
reporting it; automatic switching cannot control AIMP when shuffle is disabled.

Phone checks (not automated):

- Player: tap Previous and Next; expect immediate vibration (subject to system
  haptic settings), Requested and spinner, then playback confirmation. Try Play now
  on an expanded playlist entry; expect the same feedback and no double dispatch.
- Connected AIMP: Refresh is absent. Stop/disconnect AIMP: Refresh is available;
  reconnect and confirm it disappears. Check the corner status with each shuffle
  switch off, both on, paused playback, and no eligible tracks.
- Enable sharing in Music folders. Set minimum 7, cooldown, finite mode, balance
  and smart-learning options. Confirm shared save status and the values in
  IgnorantShuffle.settings.tsv. Fully close/reopen: all applied values persist.
- Change appearance, notification buttons and playback timing (use Apply where
  provided). Close/reopen: device preferences persist and are not imported from
  the shared common-settings file. Disable sharing and repeat local rule saving.
- Revoke folder access, save a common rule, close/reopen, restore access and
  return to the app: local edits remain and pending shared save completes.
  Change several shared options quickly; the final values must reach the file.
- Minimum 7: queue tracks weighted 6 and 7; Next selects the eligible entry and
  retains the excluded one. Switch playlists and verify every automatic target
  has weight >= 7, including after a shared weight reload and a restart.
- With automatic shuffle and AIMP shuffle on, try early skips with combined
  correction on and off. Below-minimum tracks are corrected; timed-only mode
  allows eligible early skips. Manual Play now still permits a below-minimum track.
- Verify screen-off track-end switching, pause/resume, finite-pass completion,
  notification Next/Previous, and explicit Reload shared after a remote edit.

# Drawer clarity and configurable smart weights — 2026-11-10

- Drawer groups now use shaded uppercase accessibility headings and dividers;
  page rows are indented and retain normal selectable navigation styling. The
  top-right AIMP dot now includes Connected / Disconnected text. Labelled switch
  rows toggle as a single accessible control rather than separate text and switch
  targets.
- Added opt-in Smart weights with separate early-skip, full-listen, qualified
  replay and volume-rise switches. Normal feedback is −2%, +0.5%, +1% and +0.25%,
  with a default ±15% overall limit and +1.5% positive session budget. Learning
  strength and ±5/15/25% limits are configurable. Listening balance now also has
  Gentle / Medium / Full strength. Both preserve base weights, exclusions, queue
  priority and the currently published roll.
- Smart scores and session deduplication migrate into the private statistics
  database without replacing version-1 history or options. Scores persist,
  freeze while statistics are paused, and participate in clear/export. Seeking,
  duplicate observations, automatic companion repeats, invalid volume baselines
  and detected device changes are guarded against inappropriate learning.
- Android build, all **196 Kotlin/JVM tests**, all **eight emulator tests**, lint
  (zero errors) and APK signature verification passed. Emulator tests at
  **320 dp / 1.3 font scaling** exercise drawer-heading semantics, the connection
  label, actual smart-strength/cap/signal controls, real SQLite migration,
  persistence, export, clear and the combined positive session budget.
- Physical AIMP/OEM playback and volume reporting still need the
  [smart-weight phone checks](../docs/android-statistics.md#smart-weights). Volume
  rises are weak evidence; the signal can be disabled independently. Native AIMP
  same-track repeats can be observed but their cause cannot be established.
- Local follow-up only: no version bump, push, tag or release.

# Android navigation, queue and local statistics — 2026-11-10

- Implemented a Material navigation drawer with separate listening, settings and
  support groups. Only the selected page is composed; saveable page state retains
  list positions and searches. Playlist uses expandable details, and Logs reserves
  its body for events with filtering/export/history tools in a menu. Saved log
  loading and filtering run off the UI thread. The weight editor retains all 0–10
  presets and scrolls at compact sizes; timing presets wrap with enlarged text.
- Added a persistent app queue with confirmed consumption, fresh AIMP target
  resolution, retained unavailable entries and independent duplicate requests.
  Added opt-in listening balance using qualified all-time local plays while keeping
  saved weights, eligibility and published choices stable.
- Added separate private SQLite listening statistics, local calendar filters,
  overview/chart/rankings/history/track totals/shuffle views, pause, confirmed clear
  and explicit CSV/JSON export. Statistics are excluded from backup and transfer;
  no statistics network or synchronization path was added.
- Android universal APK build, all **181 Kotlin/JVM tests**, and lint passed
  (zero lint errors; SDK, existing API/style and KTX suggestions remain). Native
  builds cover arm64-v8a, armeabi-v7a and x86_64.
- All **four instrumentation tests** passed on the disposable Android 16 / API 36
  emulator, including at **320 dp / 1.3 font scaling**. Tests cover the real drawer,
  public versus internal app naming, clear cancellation, SQLite filtering and
  reopening, persisted pause, export data/failure isolation and clearing without
  touching unrelated data. The navigation harness explicitly refreshes Android's
  accessibility cache after scrolling.
- Windows x64 and Win32 plugin builds and all **six CTest suites per architecture**
  passed. External plugin/file metadata uses **Ignorant Shuffle**; its own windows
  retain **IgnorantShuffle**. Offline release-bundle, version and publisher checks
  passed; the generated public release title uses the spaced name.
- No versions, remote branches, tags or releases were changed. Work was committed
  locally in verified phases only.
- Physical-phone AIMP playback, audible transitions, large real-library scroll
  performance, OEM background survival and live Windows AIMP behavior remain
  unverified. Follow the complete [phone checklist](../docs/android-statistics.md#verification-and-remaining-phone-checks)
  for queue/notifications, playback accounting, settings/storage, filters, data
  controls, balance and regression checks. Statistics deliberately discard long
  observation gaps and can undercount deep-sleep playback.

# Release v0.16.0 verification — 2026-11-07

- Included Windows 0.14.0, Android 0.8.0 (versionCode 10), unchanged core 0.1.0.
- Rebuilt Windows for x64 and Win32; all six CTest suites passed on each.
- Rebuilt the universal Android APK; all 127 Kotlin/JVM tests, build and lint passed.
  Verified the package/version/code, all three native ABI ELF architectures and
  the pinned update-signing certificate.
- Installed the release APK over the previous Android build on the disposable
  Android 16 / API 36 emulator. Three cold starts and three Home/resume cycles
  passed; existing music-root selections and cached file index stayed unchanged.
- Version/publisher/bundle regressions and complete package preflight passed.
  Verified Windows DLL versions/architectures, installer contents, compatibility
  alias and local integrity manifests. Public packages exclude checksum files.
- Physical-phone AIMP playback and live Windows AIMP installation remain untested.

# Music-root controls verification — 2026-11-07

- Android build, lint, APK signature verification and all 127 Kotlin/JVM tests passed.
- Tested the actual Compose UI and Android document pickers on the disposable
  Android 16 / API 36 emulator using two real writable music trees with cached
  file indexes, including a long root name.
- Remove opened a confirmation before any storage mutation. Cancel preserved the
  assignment/index byte for byte. Confirming removal affected only the chosen root;
  its music and weights file and the other root's data stayed intact.
- Root radio selection changed the transfer destination while retaining both roots
  and their existing file indexes. A single root appears as a plain folder name.
- Export from Shuffle copied the selected file exactly, including BOM, comments,
  number formatting and CRLF. Import from Shuffle replaced only the selected root.
- Reproduced an import being rejected while onResume reloaded the music folders.
  The fixed build logged the import waiting for that reload, then applied it; the
  imported bytes and unchanged other-root file were checked directly.
- Checked layout at 360 dp and at 320 dp with 1.3 font scaling: long names wrap,
  and paired transfer/maintenance buttons remain aligned without overlap.
- Playlist no longer contains Import/Export. Three cold starts and three Home/resume
  cycles passed with the final APK and existing folder grants/indexes retained.
- Actual AIMP playback and physical-phone/OEM behavior remain untested.

## Phone verification checklist for the folder controls

1. Open **Shuffle > Music-folder weights**. With one root, expect its plain name;
   with several, select a radio choice. The selected root must be clearly marked,
   with no new music indexing or playback command caused by selection.
2. Tap **Remove music root**, then **Cancel** or Back. Expect the assignment,
   index and current playback to remain. To test confirmation, use a small spare
   root: only its assignment/index should be removed; its music/weights stay in
   storage. Adding it again explicitly starts indexing, as the prompt explains.
3. Select a root and use **Export weights** in Shuffle to save a backup. Import
   that same copy with **Import weights**, then check its saved values in Playlist.
   Returning from the picker must apply the import, even if weights are reloading;
   other roots must keep their values. Canceling either picker must keep all files.
4. Check **Reload weights**, **Reindex files**, long root names and both transfer
   buttons at your usual and enlarged font sizes. Labels may wrap; controls must
   stay aligned and tappable. Playlist should retain track weights/file links and
   playback actions, with no duplicate Import/Export buttons.
5. With AIMP playing, check the saved weighted-shuffle/timing settings and any
   enabled notification controls after selecting a transfer root, canceling removal,
   returning from a picker, and backgrounding/reopening the app. Expected playback
   settings and the current music root assignments must survive.

# Android startup-crash fix verification — 2026-11-07

- Reproduced the previous APK's cold-start crash on an isolated Android 16 / API 36
  x86_64 emulator: `IllegalStateException: Music-folder operation already in progress`
  from `MainActivity.onResume` calling `FolderWeightsController.reload` before the
  initial folder load completed.
- The fixed APK passed three cold starts and three Home/resume cycles with fresh
  app data, plus two cold starts and two resumes with a legacy version-1 folder
  configuration pointing to an unavailable folder. The saved file stayed intact.
- The same startup smoke check rejects the old APK with the reproduced exception.
- All 127 Kotlin/JVM tests passed; Android build, lint and APK signature verification
  passed. No physical-phone or actual AIMP playback validation was performed.

The following sections record earlier builds and their limitations.

# Android 0.7.0 / combined 0.15.0 verification — 2026-11-06

- 124 Kotlin/JVM tests passed, including stale Previous/Next actions, source and
  history changes, finite-pass completion and saved lock-screen preferences.
- Android build and lint completed with 0 errors, 23 warnings and 2 hints. The
  universal APK includes arm64-v8a, armeabi-v7a and x86_64 native libraries.
- Release preflight verified application ID, version 0.7.0, versionCode 9, the
  pinned update-signing certificate and the APK hash.
- Windows 0.13.1 built for x64 and Win32; all six CTest suites passed on each.
  Installer contents, DLL versions/architectures and local checksums passed the
  release preflight. Offline version, publisher and bundle regressions passed.
- No phone/emulator installation, actual AIMP playback, lock-screen presentation,
  battery-exemption dialog or live Windows installer/restart test was performed.
  These checks do not establish device/OEM behavior or audible playback results.

The following sections record earlier builds and their limitations.

# Android 0.5.0 / combined 0.13.0 verification — 2026-10-29

- 107 Kotlin/JVM tests passed, including combined bundle/APK version selection,
  playback audit outcomes/cancellation/timeouts, persisted debug preferences and
  basic Markdown parsing.
- Android debug APK built for arm64-v8a, armeabi-v7a and x86_64. Lint completed
  with 0 errors (19 warnings and 2 hints). APK signature verified; the release
  preflight also checks the existing pinned signer, app/version/code and hashes.
- Windows 0.12.1 built for x64 and Win32; all six CTest groups passed on both.
  Offline version/publisher/bundle checks passed, including the legacy alias,
  complete cross-platform asset set, checksums and unchanged-app update rejection.
- No phone/emulator UI, actual AIMP playback, Android notification presentation,
  or live installer/restart check was performed. Debug outcomes use observed media
  session state; they do not prove which audio reached the speakers.
- No push, remote tag change or release publication was performed.

The following section records an earlier build and its limitations.

# Android 0.2.0 verification — 2026-10-28

- Windows/C++ selection sources are unchanged in this update. The earlier shared-core
  extraction passed 6/6 CTest suites on both x64 and Win32; those suites were not
  rerun for these Android-only changes.
- Android debug APK built with NDK 28.2.13676358 for arm64-v8a, armeabi-v7a and
  x86_64. All three compile the same `src/selection.cpp` used by Windows.
- **46 Kotlin/JVM tests passed**: history/preview/weights/transfer rules, command
  confirmation, timing guards, captured-roll stability on catalog changes, CPU-lease
  lifecycle including transient handoff states, persistent log rotation/failure,
  notification field selection and text contrast for every theme/accent pair.
  JNI is built/packaged but not executed by JVM tests.
- Android lint completed with no errors. Advisory findings concern SDK freshness,
  backup configuration, state boxing and optional KTX conveniences.
- Native libraries and the JNI entry point inspected; APK signature and merged
  manifest checked. The new normal WAKE_LOCK permission supports timed playback
  while the screen is off. Optional POST_NOTIFICATIONS is requested at runtime
  only when enabling roll notifications on Android 13+. No network, storage,
  foreground-service, accessibility or privileged media-control permission is added.
- `tools/build-android.ps1 -Offline` packages a signed debug APK and SHA256 file.
  This is a preview/test signing key, not a store release. Its certificate matches
  v0.1.0, so installation as an update preserves application data and weights.
- The CI workflow is supplied for future pushes. Hosted Linux/Windows/Android
  jobs have not been run in this session; no push or release was requested.

No phone/emulator installation or UI/audio runtime test was performed. No ADB was
used. Real JNI loading, AIMP response, permission/OEM behavior, background survival,
Smart Previous/Next and timed handoff need the README's phone checks.

Timed mode is a deliberately imperfect fallback: it switches about 300ms early,
may clip an ending, can miss a deadline during suspension, and does not control
AIMP/headset Next. It is opt-in and resets off on process start/connection loss.
The user's v0.1.0 phone test established manual/automatic selection, with a
screen-off mismatch. v0.2.0 addresses identified sleep/deadline/reroll paths;
retesting the new APK on the actual phone is required to confirm that fix.
The Logs tab records planned roll, dispatched target, observed result, deadline
lateness, both clocks and power state. Themed pager layout, system permission
dialogs, and actual notification rendering also require device verification.
