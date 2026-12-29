# Sync weights, settings, adjustments and statistics between devices

[Back to README](../README.md)

Each installation writes **`IgnorantShuffle.weights.<device-id>.tsv`** in each
music root. Both apps read all device files and use the latest edit for each
root-relative song path. Resetting a song to the default is an edit and can
supersede an older weight. An explicit weight of zero still excludes the song.

For example, `D:\Music\Artist\Song.flac` and Android's
`Music/Artist/Song.flac` share the key `Artist/Song.flac`. Select `D:\Music` on
Windows and `Music` on Android, rather than their `Artist` subfolder.

1. Windows: open **Track weights... > Weight storage...** and add the music root.
   Use one folder per line for multiple libraries, then **Apply / reload**.
2. Android: open **Music folders > Music-folder weights > Add music root**. Select the
   matching root with the system picker and let indexing finish. Add other roots
   separately. Separate libraries must not overlap.
3. Set individual song weights in either app. On Android, use **Link music file**
   for unmatched/ambiguous playlist entries. File links and indexes stay on the
   device; weights are saved only in the linked file's music root.
4. Sync the matching music folders and their device files. Reload weights on
   Android or use **Apply / reload** in Windows **Music folders**.

**Import** replaces the selected root's effective weights. **Export** writes the
combined explicit weights as a regular TSV.
On Android, both buttons are in **Music folders > Music-folder weights**, beside the
root controls. With multiple roots, use the radio choices to select the desired
root before transferring. Files from different roots remain
separate even if their relative song paths are identical. Unmatched songs use
the configured default weight until linked.

## Moving music

Let each device finish indexing the original files before reorganizing your
library. You can rename a folder, move a whole album or move a single track
between indexed folders. Keep the original and destination music roots
configured. If the root itself changes, update its location or grant access
again. Update stale AIMP playlist entries so AIMP can open the new files.

- Windows checks at startup, when reloading roots and when Windows reports
  file or folder name changes. It follows the file ID on the same volume.
  For a copy followed by deletion, the old file must be gone and the filename,
  size and exact modification time must uniquely match.
- Android checks at startup and when reloading weights. On return to the app,
  it checks in the background if at least a minute has passed since the last
  check. Use **Reload weights** to pick up synced changes immediately.
  It matches size and a SHA-256 fingerprint of samples from the beginning,
  middle and end. **Reindex files** forces a fresh read. A provider that
  cannot supply the size or readable samples may prevent recognition.

When syncing a folder in either direction, include
`IgnorantShuffle.moves.<device-id>.tsv` alongside the music, weights and
statistics. For moves within a root, Windows shares the current and original
relative paths and file size. This helps when Android sees both locations
during sync. Android verifies the stored fingerprint and waits for the old
file to disappear. If the move record arrives late, Android checks again
on the next refresh. Android also shares a fingerprint of the sampled bytes
for moves within a root. Windows checks it against the received file and
uses the original key even when sync changes the modification time.
Let sync finish before playing or linking the new copy.

The full index stays private to each installation. Recognized tracks keep their
original root and relative key in exports, weight edits, adjustments and
listening records. This keeps earlier plays and new plays together without
rewriting other devices' records. Android file links follow that same key.
A new installation with no pre-move index cannot reconstruct those mappings.
Ambiguous moves may stay unlinked. An ordinary copy keeps a separate
identity, subject to Android's existing identical-copy sharing settings.

For provider/file errors, restore access or fix the file and reload. If only a
`.bak` survives, restore it to the original filename first. Removing a root
from settings leaves its files in place. See
[existing-installation guidance](weight-storage.md#existing-installations).

## Settings and smart adjustments

**Use latest settings across devices** selects how a device applies shuffle rules
and learning options. With the toggle off it uses its own values. With it on, each
setting uses the latest edit it has received. In either mode, edits sync through
`IgnorantShuffle.settings.<device-id>.tsv` in the first configured music root.
Use **Publish this device's settings** to send the whole local configuration as
fresh edits. Appearance, permissions, playback integration, and the selector
itself are local.

The latest timestamp wins independently for each song and each setting.
Identical timestamps are resolved by device ID. Keep automatic date and time
enabled, since an offline edit from a clock that is ahead can otherwise win.
Applying a received value does not publish it again. The old canonical settings
and weights files remain readable as the baseline for fields and tracks without
newer edits. Reconcile any legacy conflict copies before upgrading all writers.
Keep the canonical legacy files and the current device files in sync.

Smart adjustments still sum each device's contribution for the current reset
generation. [Saved smart adjustments](smart-adjustments.md)

## Statistics alongside weights

Both versions also save **`IgnorantShuffle.statistics.<device-id>.tsv`** files in
each configured music root. Include **all** of these files in the same local
folder-copy/sync job as weights. Statistics stay separate
from weights and logs; weight-only Import/Export still transfers only weights.
The applications do not upload files or provide a server/cloud backup service.
A sync tool you configure controls where its own copies go.

Each device writes only its own file. Both applications read all device files
and merge stable record IDs and revisions, so copying files repeatedly does not
double-count plays. Do not rename shards to another device's name or combine them
by concatenation. Root-relative track paths match across Windows and Android;
use the same root boundaries and relative music layout on both devices.

Statistics exchange with root files while active roughly every two minutes.
Windows keeps local recovery snapshots about every ten seconds; Android batches
private database updates for up to ten seconds, flushing sooner for qualified
plays, early exits, learning, reads and explicit sync. An abrupt process kill can
lose the most recent unflushed observations. Unchanged files are not rewritten.
Windows **Reload / sync**, normal shutdown and Android background/disconnect
flushes publish pending changes immediately. Pending observations survive unavailable roots in a
private local cache. Android migrates its existing private history when tracks
can be linked to files; unlinked history stays pending until linked. Removing a
root never deletes its files.

**Pause collection** pauses this device only. Other devices' imported totals can
still change. The pause choice stays local. Learning options can use device or
synced settings. Shared play counts and feedback drive future choices on both platforms. Live finite-pass
progress, queued items, diagnostic logs and the already published next roll remain
local. This is file synchronization, not remote playback control.

**Clear statistics** requires confirmation and writes deletion markers for all
known records, including imported ones. Sync those markers to the other devices;
old copies and later revisions of those known records cannot restore them.
Previously unseen records from a disconnected device may appear on its next sync.
Clear again after all devices synchronize to remove those too. Keep deletion
markers in the shards. Clearing does not erase weights, logs or exported copies.
Malformed/conflicting files and surviving `.bak` files are preserved and reported;
restore the backup or resolve the file problem before retrying.

The shared schema is documented in [Statistics files](statistics-files.md).

## Syncthing with an always-on laptop, PC and phone

Use **Send & Receive** for this combined music-and-statistics folder on all three
devices. Connect both PC and phone to the always-on laptop and share the same
folder with them. A direct PC/phone connection is optional. The laptop holds
updates until the other device reconnects; PC and phone need not be online
together. Before the phone leaves home, background IgnorantShuffle to flush its
statistics, then let Syncthing finish. Offline edits to weights, settings and
smart adjustments are supported. Sync all devices before a global adjustment reset.

Enable **Staggered File Versioning**, for example 30 days, on the laptop as a
recovery aid. It archives remote replacements/deletions, not edits made locally
on the laptop. Keep an independent backup for music you cannot replace.

Add these ignore patterns on **each** device (in the root folder's `.stignore`
or Syncthing's Ignore Patterns editor). Merge them with existing patterns:

```text
// Local replacement/rollback files; keep the final TSV files synchronized.
IgnorantShuffle.*.tsv.tmp*
IgnorantShuffle.*.tsv.*.tmp
IgnorantShuffle.*.tsv.transfer-*.tmp
IgnorantShuffle.*.tsv.bak
```

These match the app's temporary/backup names on both platforms. Do not ignore
`IgnorantShuffle.statistics.*.tsv`, weights, or shared settings. `.stignore` itself
is not synchronized, so configure it separately on all devices. Ignoring `.bak`
does not delete it; it remains available for local recovery.

| File | Writer policy |
| --- | --- |
| `IgnorantShuffle.statistics.<device-id>.tsv` | Each installation writes its own shard; everyone reads all shards. |
| `IgnorantShuffle.weights.<device-id>.tsv` | One writer per file. Latest edit for each song applies. |
| `IgnorantShuffle.settings.<device-id>.tsv` | One writer per file. Latest edit for each setting applies in combined mode. |
| `IgnorantShuffle.adjustments.<device-id>.tsv` | One writer per file. Contributions sum after the latest reset. |
| AIMP profiles, app databases, preferences, caches and logs | Keep local, outside the synced music folder. |

Do not synchronize or clone the Windows AIMP profile between the PC and laptop:
`preferences.ini` contains the statistics device identity, and the statistics
cache is private. Two running installations with the same identity violate the
one-writer-per-shard rule. If you already cloned a profile, stop both AIMP copies,
back up the profiles, remove only the `[Statistics]` `Device` entry on one machine,
then restart it so it generates a fresh identity. Keep the old shards/history.

Use one device for music tag or playlist edits if other apps modify the same
audio or playlist files.

For existing `sync-conflict` copies, pause playback and sync, then back up **all**
variants before resolving anything. Do not blindly delete statistics variants or
concatenate TSVs. Statistics use latest revisions per record ID; differing data at
the same revision needs investigation and is preserved/reported by the app.
Legacy weights/settings need a deliberate choice or manual entry-by-entry merge. Resume
sync after reconciliation. Exact filenames and variants are needed to determine
whether a particular conflict came from a copied identity, temporary file, or
multiple writers; write frequency alone does not establish its cause.

References: [Syncthing conflict handling](https://docs.syncthing.net/users/syncing.html),
[folder types](https://docs.syncthing.net/users/foldertypes.html),
[ignore patterns](https://docs.syncthing.net/users/ignoring.html), and
[file versioning](https://docs.syncthing.net/users/versioning.html).
