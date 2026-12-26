# IgnorantShuffle

Weighted smart shuffle for **AIMP 5.40 on Windows**, with an **Android companion**
preview. Give each track a weight to control how often it is chosen, add a cooldown
to reduce repeats, and see why the next track was selected.

[Windows downloads](https://github.com/khivus/IgnorantShuffle/releases) · [Android preview](https://github.com/khivus/IgnorantShuffle/releases) · [Changelogs](CHANGELOG.md) · [MIT License](LICENSE)

Every new release includes both Windows and Android downloads and lists their independent versions plus the bundled core version.

## Features

- One-click weights **0–10**, plus custom and imported values above 10 or fractional values. **0 excludes a track** from weighted selection.
- A saved **Minimum weight**, initially **1**: weights at or above it are eligible. The minimum must be greater than zero; positive fractions are allowed.
- Track cooldown with a visible fallback when the playlist is too short.
- Optional finite playlists: higher weights tend to play earlier, each eligible filename plays once per pass, then AIMP's end-of-playlist setting applies.
- Current/next track details, selection probabilities, and a **Reroll next** button.
- A compact, resizable panel with scrolling, always-on-top mode, and optional attachment beside AIMP.
- Bulk weight editing and exact weights-file import/export.
- One weights file per music root, with relative paths compatible with the Android companion. [Set up both devices](docs/shared-music-folder.md).
- Automatic [file and folder move detection](docs/shared-music-folder.md#moving-music) keeps listening history and weights with indexed tracks.
- Android navigation drawer and app queue; configurable listening balance, smart weights and [statistics on both versions](docs/statistics-files.md). Statistics sidecars live alongside weights for folder synchronization.
- Automatic update checks, with downloads and installation started only when you choose.

## Windows quick start

1. Download the **AIMP installer package (.aimppack)** from a **Windows** entry in [Releases](https://github.com/khivus/IgnorantShuffle/releases). It contains both x64 and x86 builds. Historical `v...` releases are also Windows releases.
2. Open it with AIMP or drop it onto AIMP's main window. Complete installation and restart if asked.
3. Enable Ignorant Shuffle in **Preferences → Plugins** if needed.
4. Add your music roots under **Track weights... > Weight storage...**, one folder per line. Each root stores its own weights file. Assign weights under **Track weights...**; unconfigured tracks default to **5**.
5. Turn on **AIMP Shuffle** and leave **Weighted shuffle enabled** checked in the plugin panel.

Separate DLL downloads are available for manual installation. Choose the architecture of **AIMP**, which may differ from Windows. See the [installation guide](docs/installation.md) for details.

## User guides

| Guide | Covers |
| --- | --- |
| [Installation](docs/installation.md) | AIMP package, manual DLL installation, and first use. |
| [Using the plugin](docs/usage.md) | Weight rules, panel controls, bulk edits, cooldown, and window behavior. |
| [Weight storage](docs/weight-storage.md) | Music-root files, multiple libraries, defaults, and import/export. |
| [Updates](docs/updates.md) | Automatic checks, manual checks, and installing a newer release. |
| [Troubleshooting](docs/troubleshooting.md) | Common playback and window questions, storage errors, and diagnostic logs. |

## Development

Windows, Android and the shared core have [independent versions](docs/versioning.md).
Edit the corresponding file in `versions/`; app diagnostics include the bundled
core version. Every release advances the combined version in
`versions/release.properties` and uses one stable `vMAJOR.MINOR.PATCH` tag.
Both applications read their own version from their download filenames.

An early **Android companion** now lives in [android/](android/README.md). It shares
the C++ selection rules with this Windows plugin and provides weight editing,
Smart Next/Previous, cooldown and finite passes. Optional timed automatic mode
switches the configured number of milliseconds before track end and requires AIMP Shuffle to be on. It can clip endings and is not equivalent to AIMP's Windows
queue extension. See [the platform design](docs/android-design.md) for the boundary.

| Guide | Covers |
| --- | --- |
| [Building](docs/building.md) | Windows toolchain, official AIMP SDK, build commands, and DLL paths. |
| [Testing](docs/testing.md) | Automated coverage and checks that still need a live AIMP session. |
| [Releasing](docs/releasing.md) | Package layout, release assets, updater requirements, and publishing. |
| [Android updates](docs/android-updates.md) | Release-note screen, download/install flow, Android tags and signing requirements. |

Both x64 and x86 builds have automated coverage for shuffle behavior, storage, logging, the AIMP adapter, and updates. See [Testing](docs/testing.md) for verification limits.

## AI disclosure and license

This plugin was made using **AI**, with OpenAI Codex assisting with its implementation, documentation, and tests.

IgnorantShuffle is open source under the [MIT License](LICENSE). The separately downloaded AIMP SDK retains its own license terms.

Optional **Cooldown only after a qualified listen** uses the existing qualification rule (30 seconds of observed listening or half the track, whichever is shorter; 30 seconds when duration is unknown). Selecting, starting, or skipping before qualification does not start or advance cooldown. In this mode, the cooldown count measures other qualified listens. The option defaults off, persists locally, and is included in shared settings. Switching modes clears cooldown history; playback history and finite-pass progress remain separate. Statistics collection need not be enabled.
