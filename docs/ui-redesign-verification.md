# Navigation, queue and shared settings verification

## Implemented behavior

Android lists all pages in the drawer under Listen, Settings and Support headings. Each group also has a full-width, fixed Material bottom navigation bar with icons and labels. Listen contains Player, Playlist, Queue and Stats. Support includes Diagnostics, Logs and Updates. Existing per-page scroll and search state is retained while navigating.

Queue additions show all matching queue positions beside the playlist title, including duplicate entries. Queue rows animate into position. Hold a row's drag handle to move it; screen-reader users have Move earlier / Move later actions. Unavailable tracks remain in the queue. Short action feedback uses the snackbar area and does not block controls or move page content.

Windows keeps playback controls and quick weights in the player. Its footer has Settings and Reroll. Settings is a reusable modeless window with grouped categories for Track weights, Shuffle rules, Music folders, Statistics, Learning, Diagnostics and logs, and About and updates. Cooldown editing is under Shuffle rules. Statistics, learning and update views are embedded instead of opening separate windows.

## Shared settings

The **Use latest settings across devices** switch is off by default. Off applies this device's settings. On applies the latest edit for each portable rule. Both modes save local edits to this device's file in the first configured music root. See [settings and music-folder sync](shared-music-folder.md#settings-and-smart-adjustments).

## Agent checks

The original navigation verification covered Android compilation, 205 passing JVM tests, lint, APK signing and compilation of the device navigation test APK; Windows x64 and x86 builds and eight native suites per architecture; a common settings fixture consumed on both platforms; malformed settings; opt-in behavior; conflict rejection; backup creation; embedded page ownership, reuse and teardown; and existing selection, cooldown, finite-pass, weight-storage, statistics and update contracts. See the chat for final results. Automated native tests use fixture players, not a running AIMP installation.

## User testing still required

- Android navigation: open the drawer and open every page under Listen, Settings and Support. Check that headings are not selectable. Use every bottom navigation item; all items in the current group must fit without horizontal scrolling, with icons and labels above the system navigation area. Check all five Settings items on a narrow phone and with a larger font. Return to a searched/scrolled Playlist and confirm its state is retained. Back closes the drawer first, then returns to Player.
- Queue feedback: add one song twice and another song once from Playlist. Expect a short confirmation, both position labels on the duplicate song, and immediate interaction with other controls while the message is showing. Remove an entry and clear the queue; labels and confirmations must update.
- Queue dragging: queue enough songs to scroll. Hold a handle and drag up/down and near either viewport edge. Expect reordering, row movement and scrolling without opening a modal. Release and restart the app; order must persist. Test TalkBack Move earlier / Move later actions as well.
- Playback regression: play the first queued song using Play next, then use Previous and Next. Queued entries precede weighted choices, explicit zero-weight entries remain playable, and unavailable entries remain stored. Verify automatic handoffs with AIMP Shuffle on, pause/resume, headset skips, and both timed and reactive modes.
- Other Android actions: save weights and shuffle rules, change theme/notifications, link a file, reload/reindex a folder, import/export weights, copy/export logs, pause collection, export statistics and clear disposable statistics. Expect inline state changes or brief feedback, including a visible failure message when access is unavailable. Test notification Next/Previous toggles after these changes.
- Windows player: check quick weights, exclusion, shuffle/finite/attachment/pin toggles, next-choice details, cooldown warning and reroll. Open Settings while music plays and verify the player remains usable.
- Windows Settings: visit every left category, resize the window, use Tab/Shift+Tab/Enter/Escape, close and reopen it. Check labels, focus and selected category at your display scaling. No old weights/statistics/update popup should appear. Resize, minimize/restore, cover/uncover the window and switch categories repeatedly; sidebar and page buttons must remain painted and clickable. Track selection, sorting, bulk/custom weights, folder import/export, learning options, logs and update controls must work in their embedded views.
- Settings source. Change a rule on each device while using local settings. After sync, each device keeps its own values. Enable the latest-settings switch and verify both devices adopt the winning edit for each rule. Toggle it off and reopen the app to verify that the local values return.
- Offline merge. Change different rules and different track weights on both devices, and then change the same rule and track at different times. After sync and reload, check that unrelated edits survive and the later edit wins for the shared rule and track.
- Settings recovery. With disposable files, try an invalid field or unavailable root. Check that the error is visible and the last usable settings remain applied. Restore the valid file and reload.

Live AIMP playback, touch/TalkBack interaction, cross-device file sync, installer interaction and visual checks at the user's display scaling require manual verification.

## Update settings and notices

- On Android, open Support > Updates. Expect all controls on that page, with no Manage updates launcher or separate update dialog. Test manual check, release notes, download/cancel/retry and installation permissions while normal navigation remains available.
- On each platform, enable automatic checks, choose 1 minute, save and wait with the app running. Expect another metadata check after the interval. Restart immediately after a check: startup must check again. Repeat with automatic checks off: startup and elapsed intervals must not check, while manual checking must still work. Restore your preferred interval afterward.
- Restart both apps after saving a custom interval and confirm it persists. Reject zero, a non-number and more than 10080 minutes without changing the saved interval. Update settings must remain local when shared settings is enabled.
- With a newer test release, expect Android's Update available text above the connection status; tapping the area opens Updates directly. Windows must show only a text notice at the bottom of the player, including during download/ready states. After installing the newer version, a completed check should clear the notice. Check both connected and disconnected Android states.
- On Android, restart with a verified APK already cached and check that startup still requests current release information. Rotate or navigate away during download, return and install; the existing signing and package-verification rules must remain in force. Background timing and real network/package-installer behavior require device testing.

## Windows settings value checks

- With combined mode enabled and older settings present, change minimum weight to 6 and enable Play playlist once. Close and reopen Settings, then visit every category. Both newer values and the active playback mode should remain in effect.
- Reopen Shuffle rules after edits from the monitor; verify default/minimum weights, cooldown and finite mode show current values. Finite mode disables cooldown editing without clearing the stored cooldown.
- Revisit Music folders and About and updates after changing saved values. Roots, sharing, update source, automatic checks and interval must reflect current settings. Unsaved field edits are discarded when revisiting a page.
- Load custom shared learning strengths/limits between the preset values. The Learning page must show Custom values; applying without edits must preserve them exactly. Collection and all learning signal switches must survive category changes and reopening.
