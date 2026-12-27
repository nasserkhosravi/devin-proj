# Changelog

## 4.12.0
- HTTP log detail: save a response body to a file from the overflow menu
- Log screen: open the deeplink Launcher from a top-bar action instead of the overflow menu
- Launcher: add current or saved launches to the home screen as named shortcuts that open the client directly

## 4.11.0
- Group repeated text logs into an expandable row, with a setting to turn it off
- Show an Open/Copy menu when tapping a link in a log
- Pull to refresh the log list and the client list
- Edit a custom filter from its chip menu
- Open the client app by deeplink from the new Launcher page, and relaunch, edit or delete saved launches
- Add new logs at the top when returning to the app, keeping the scroll position and marking what is new
- Open the selected filter's actions from a floating button
- Target Android 16 (SDK 36) and center content on wide windows

## 4.10.0
- Open a client from other apps with the `devin://client/<packageId>` deeplink
- Open the log detail from a session start row
- Show session starts between the logs of a tag filter
- Show each session start row above its session's logs and keep it pinned while scrolling
- Highlight links in log text and open them from the log detail

## 4.9.0
- Create a custom filter from several tags: long-press a tag → Select multiple. Previously saved custom filters are removed on upgrade.
- Show stack traces in log detail with the root cause first, app frames highlighted and a copy action
- Show log meta as coloured JSON
- Show app name, icon and log count in the client list
- Warn in the client list when notifications are off
- Make the session start row a compact band without an icon
- Hide the SessionStart tag from the tag row

## 4.8.0
- Order the tag row by use and recent activity
- Mark tags with new errors with a red dot
- Search tags from the tag row
- Show the tag row in two rows when there are many tags
- Show stored text bodies as plain text, with a note when truncated
- Report usage analytics and crashes through AppMetrica in release builds

## 4.7.0
- Migrate all screens to Jetpack Compose
- Draw screens edge-to-edge
- Make log list search sticky
- Improve contrast in light and dark themes
- Fix Verbose logs labelled as Info
- Keep release page open after Download in update prompt
- Support batched log writes from write 4.5.0

## 4.6.0
- Automatically delete old logs: logs older than N days or beyond the newest N per client (defaults: 7 days, 10,000 logs), configurable from a new Settings screen that also shows storage used.
- Pin filter tags from Settings, including tags no client has logged yet; `okhttp` is pinned by default.
- Fix exports/queries ignoring the time filter in some cases.
- Fix the last group of repeated text logs being dropped from the log list.

## 4.5.0
- Notify when a newer presenter release is published on GitHub (checked at most once a day; a notification plus a one-time dialog on the client selection screen; footer shows the available version). A major version bump (e.g. 4.x → 5.0.0) blocks the app with an "update required" dialog on the client selection screen (back closes the app). The footer version turns red while an update is available.
- Replace log item detail dialog with a dedicated full page, with a copy button.
- Show millisecond precision on log list item time.
- Allow HTTP log item path to wrap to two lines.
- Show app version and contributor name in StarterActivity footer; tapping it opens the GitHub releases page.
- Fix copy icon being invisible in dark theme.
- Report crashes via AppMetrica (release builds only; requires `appmetrica.apiKey` in `local.properties` or `APPMETRICA_API_KEY` env var).

## 4.4.0
- Implement session separator feature.
- Implement notification-log feature: notify per client+group with debounce, configurable per-group notification color and channel, wildcard tag support, and whitelist for allowed tags.
- Add copy-body and copy-as-cURL actions to HTTP request/response detail tabs.
- Add horizontal padding to HTTP log detail menu icon.
- Migrate to gradle version catalog.
- Highlight okhttp tag filter chip with a distinct color and "http" label.

## 4.3.1
- Change password field to textPassword.
- Fix crash on clearing logs in search.

## 4.3.0
- Redesign application, light and dark theme.
- Implement contextual menu for quick action on filter tags.
- Implement pining feature for tag and custom filter in LogActivity.
- Implement quick share feature for tag filter in LogActivity.
- Implement removing a custom filter from contextual menu in LogActivity.

## 4.2.0
- Implement client login (log password) feature.

## 4.1.0
- Improve exporting by create a dedicated dialog.
- Add default and custom export options.
- Improve client list UI UX by having refresh and changing UI.
- Fix StarterActivity crash when user back from LogActivity.

## 4.0.0
- Support ok-http special logs.
- Add search and pagination feature.
- Create a dedicated exporter dialog.
- All query on DB should be done on main thread.
- Able presenter module to run custom queries.

## 3.0.0
- Present image logs from image logger.
- Disable log counting feature.

## 2.0.0
- Support multi app client (Content provider moved to presenter).
- Add copy export in clipboard to ease sharing.

## 1.1.0
- Support filter by tag.
- Create header log date which show date in persian.
- Add count replicated logs feature.
- Colorize filters.
- Support import exporting logs.
- Separate clearing logs and filters.
- Change share text format.
- Support different log level, payload and throwable when log in presentation.
- Fix some bug.

## 1.0.1
- Initialize presenter application. 