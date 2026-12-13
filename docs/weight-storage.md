# Weight storage and import/export

[Back to README](../README.md)

## One file per music root

Track weights are saved **only** in `IgnorantShuffle.weights.tsv` inside each
configured music root. There are no private app/profile weights or folder/playlist
override layers. Each song has its own weight; a root is its save location.

For `D:\Music\Artist\Song.flac`, choose `D:\Music`. Its entry is
`Artist/Song.flac`. Choose the corresponding `Music` root on Android. Relative
paths let the file travel with its music when the drive or root name changes.

Add multiple separate roots for separate libraries. Each has its own weights file,
including when two libraries contain the same relative filename. Roots cannot
overlap. A Windows bulk selection spanning roots saves into each root separately.
Each file is replaced safely; a later failure reports how many root files saved.

On Windows, open **Track weights... > Weight storage...**, enter one music root
per line (or use **Add...**), and click **Apply / reload**. On Android, open
**Music folders > Music-folder weights > Add music root** and grant access with the
system folder picker. Use **Reindex files** after upgrading to read durations, albums,
file sizes, release years and bitrates.

Repeated references to the same identified file count once in weighted shuffle
on both platforms. All playlist rows remain available for manual playback.
Windows keeps different paths independent.

On Android, **Automatic scan** compares the SHA-256 hashes of same-size files
in your indexed music folders. Matching copies share one shuffle chance,
cooldown and finite-pass entry. Hashes are cached on this device. Use
**Reindex files** after replacing audio. Unknown sizes and incomplete reads
cannot establish a match. If several versions still fit AIMP's playback
details, the app asks you to choose.

In **Playlist**, choose **Select manually** or expand a row and open
**Change file link**. Tap **Same track · share weight**, select the files
and confirm **Share weight**. This works even for different encodings and
merges any groups containing the selected files. **Separate all** restores
independent weights and prevents automatic regrouping. These choices stay
on this device across updates.

The lowest explicit weight in a group applies, including zero. If none is
saved, the default applies. Grouping alone leaves existing values intact.
Editing or resetting the weight changes every member's entry in its music
folder. Separating later keeps the latest values. Cross-folder edits attempt
to restore earlier writes if another folder fails. Check the files if the app
reports a partial update.

The Android **Player** notice opens **Playlist** with unmatched entries first.
Use **Play to identify** for one entry or **Identify all unresolved tracks**
for the batch. **Show file matches** lists the result for each identified row.
If several files still match, use **Select manually** to choose by folder,
length and tags. Once linked, tap **Weight**. Android remembers the associations
locally across restarts and in-place updates. Weights remain in the music folders.

**Settings → Playback → Track identification** offers three modes.

- **Passive** learns as tracks play and allows individual checks.
- **Manual scan** (default) adds a button for checking all unresolved rows.
- **Automatic scan** checks unresolved rows on playlist load. It can start
  playback even when AIMP is paused. Select this only if brief audio is OK.

A scan skips an unconfirmed row after about three seconds and continues
when AIMP is still on the previous or requested row. The result shows how
many rows were checked and how many could be matched. Use **Identify all
unresolved tracks** to retry the remaining entries. Automatic checks track
attempts per row to avoid repeatedly playing ambiguous tracks.

Scans need a playing or paused, seekable source. **Cancel** also requests
restoration of the original track, position and play/pause state. The app
checks each step and retries ignored commands up to twice. With Shuffle on,
AIMP can rearrange the queue while scanning. When the same unique media IDs
are present, the scan follows them to their new positions and returns to the
original song. The queue order may change. If you
change playlists or disconnect AIMP during a scan, check playback in AIMP.
AIMP may record its own playback history. IgnorantShuffle skips probe events
for its queue, listening history, shuffle progress and smart weights.

Android remembers manual choices even when AIMP supplies no duration.
After reimport, a unique title or filename can recover a previously linked
file. Conflicting sizes or durations block this fallback. If another file
shares that name, check playback details or choose the correct version.
Use **Change file link → Automatic match** to clear a manual choice.

For AIMP playlist media IDs, links follow the ID through Shuffle. Reimporting
a playlist can generate new IDs, so a scan may be needed to recover prior
matches. For entries without distinct IDs or metadata the app can remember
positions in the same ordered playlist. If you swap indistinguishable rows,
check **Playlist → Change file link**. A changed playlist may need playback
or a new link. Clearing Android app data or uninstalling removes local links.
After upgrading from a version that kept some links only in memory, you may
need to identify those tracks once.

Songs without a saved root-file entry use **Default weight**, initially **5**.
Windows URLs and tracks outside configured roots also use that default; their
individual weights cannot be saved until a local music root is configured.
Android requires a file link before saving an individual weight. **Use default**
removes that song's saved entry. Choose **Reload weights** after external changes
or **Reindex files** on Android after adding or retagging music.

**Minimum weight** starts at **1** and must be finite and greater than zero.
Weights at or above it are eligible; lower values are excluded. Default weight
can be any finite nonnegative value. Both settings, along with cooldown and
finite mode, are device settings, separate from the music-root file. Changing
them never materializes default entries in that file.

Unreadable or malformed weights stop weighted selection with a visible error.
Restore folder access or repair the file and reload. A missing canonical file
with a `.bak` present requires backup recovery, preventing exclusions from being
silently lost. Removing a root from the app keeps its files intact. Android asks for confirmation
first; Cancel preserves its assignment and index. Adding a removed root again
requires indexing.

## Import and export copy the file

On Windows, choose the **import/export music root**, then Import or Export.
On Android, use **Import weights** and **Export weights** beside the root controls
in **Music folders > Music-folder weights**. Radio choices select the transfer root when
several are configured; a single root is displayed as a plain folder name. Import **replaces**
that root's complete file with the selected valid TSV. Omitted entries are removed.
Export copies the current file exactly, including comments, numeric formatting,
UTF-8 BOM and line endings. It adds no defaults or entries from the playlist.
Copying `IgnorantShuffle.weights.tsv` with a file manager does the same thing;
reload afterwards. Other music roots remain independent.

The file contains a nonnegative finite weight, a **tab**, and a root-relative track
path per line. Zero, fractions and weights above ten are supported. Blank lines
and `#` comments are allowed. Invalid numbers or empty keys reject the whole import.
Use forward slashes for relative paths, matching the music tree and filename case.
See [examples](../examples/weights.tsv) and the
[Windows/Android guide](shared-music-folder.md).

## Existing installations

Existing music-root files remain compatible. Previously selected roots are
retained. Old private profile/app weights and folder/playlist override files are
left untouched but are no longer read or written. If you need those values,
export them with the previous version before upgrading, convert absolute or
Android identity keys to root-relative file paths, then import into the matching
root. Existing root files can be copied directly without conversion.
