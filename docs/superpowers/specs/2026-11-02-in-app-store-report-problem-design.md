# In-app Devin store and "Report a problem" — Design

Date: 2026-11-02
Issue: nasserkhosravi/devin-proj#173

## Intent

Some client apps ship a production-monitoring build (e.g. Snapp's "ProdMonitoring") that non-technical people install. When something goes wrong, we want that person to hand us the app's Devin logs with two taps, without installing the Devin presenter APK and without any technical step.

Today this is impossible: `devin-write` writes through `ContentResolver` into a provider that only the presenter app hosts (`com.khosravi.devin.provider`, declared in `present-app`'s manifest). Without a presenter installed, `DevinTool.init` fails to register the client and logs go nowhere. The Room database file exists only in the presenter's process.

## Intended flow

1. The user notices a problem and opens the app's side menu.
2. They tap **Report a problem**.
3. The app builds Devin's existing export zip (one JSON file per tag plus an `index` file) from its own store and opens the Android share sheet. The user sends it through any messenger.
4. A developer opens the zip and reads the logs. A future desktop presenter will import the same zip.

## Goals

- A client app can run Devin with its **own in-app store**: Room DB plus a content provider hosted in the client app. Logs are kept with no presenter installed.
- The in-app provider authority is derived from the client's package name (e.g. `<applicationId>.devin`), so it never conflicts with the presenter's `com.khosravi.devin.provider` when both are installed. (Two providers with one authority fail the install with `INSTALL_FAILED_CONFLICTING_PROVIDER`.)
- The client app chooses, in `DevinTool.init`, whether logs also go to an installed presenter: write to the in-app store only, to both, or to the presenter only (today's behavior, which stays the default so existing clients are unaffected).
- The **zip export** and the **retention** logic currently in `present-app` become reusable by the client app. Both apps must produce byte-compatible zips, because the desktop presenter and `present-app`'s import depend on the format.
- **Retention for the in-app store:** age-based, default 1 day. The count cap is off by default; the client may set one in `DevinTool.init`.
- **"Report a problem" uses a fixed export preset** chosen by the client app (which tags, how many days). The user picks nothing.
- The export reuses today's options: a tag whitelist and an up-to-N-days limit.

## Non-goals

- No presenter UI inside the client app. Viewing happens in the presenter or, later, the desktop presenter.
- No SQL-query or raw database export. The zip's JSON layout is the contract.
- No upload to a backend. Sharing is through the Android share sheet only.
- No redaction and no tag exclusions in the first version; the report includes everything in the store, HTTP bodies included. (Decided: it does not matter for this use.)
- No new permissions and no separate process for the store (see Constraints).

## Anti-goals (a failure even if it technically works)

- An existing client app that does nothing changes its behavior or its manifest after upgrading `devin-write`.
- The in-app store keeps growing on a customer's phone because retention never runs.
- A tester with both ProdMonitoring and the real presenter installed cannot install one of them.
- The zip produced by the client app cannot be imported by the presenter.

## Constraints and facts from the code

- The Room DB (`DevinDB`, `db_devin`) and `DevinContentProvider` are already in `devin-write`. `devin-write`'s own manifest declares only a `<queries>` entry for the fixed authority. `present-app` declares the provider.
- The authority is hardcoded in `DevinContentProvider` (`AUTHORITY`, `URI_ALL_LOG`, `URI_ROOT_CLIENT`) and baked into the public `DevinUriHelper` object, which `present-app` also uses to read. `PresenterVerifier` resolves the provider by that authority too. An in-app authority means the URI helpers and the provider need a configurable authority, and the client-side write path (`LogCore`, `DevinTool.putClient`) must be able to target the in-app authority.
- Export lives in `present-app`: `ExportViewModel.Common.prepareLogsForExport` builds the zip (via `ContentProviderLogsDao`, `InterAppJsonConverter`, `ExportOptions`). It depends on presenter-only classes and cannot be called from a client app as is.
- Retention lives in `present-app` (`RetentionPolicy`, `RetentionCleaner`, `RetentionObserver`, `AppPref` settings), triggered by a `ContentObserver` on log inserts and described in `2026-10-13-data-retention-design.md`. That design relied on the provider living in the presenter's process; with an in-app provider the trigger must run in the client's process.
- `devin-write-no-op` must keep the same public API as `devin-write`, so every new public symbol needs an empty twin there.
- Android permissions belong to the app, not the process, so embedding adds none. A separate process for the store would add IPC cost and a permanently running second process on every log write; the store stays in the app's main process and writes stay on background threads.
- Release components: changes to `devin-write` / `devin-write-no-op` are the `write` component; changes to `present-app` are `presenter`. A change needing both is split into one branch per component, each targeting its own release branch (see `AGENTS.md`). `present-app` builds `devin-write` from source, so a presenter release ships whatever is on `main`.

## Decisions (as made in the brainstorm)

- Report mechanism: a "Report a problem" button in the client's side menu, producing a zip through the Android share sheet.
- The zip is Devin's existing export format; the developer opens it by hand.
- The client app decides whether logs also go to an installed presenter. (The user said the client app can decide, either presenter-only when available or both alongside.)
- Retention is age-based, default 1 day; count is not important.
- No SQL-based export.
- No redaction.

## My calls (not yet confirmed by the user)

- **Default mode for a client that opts into the in-app store is "both"**: the in-app store is always written, and logs are also mirrored to an installed presenter. The in-app store is what the report depends on, so it is never skipped.
- **Configuration lives in `DevinTool.init`** next to `trustedPresenters`, as an opt-in; omitting it keeps today's behavior.
- **A shared module for export and retention.** Storage code (DB, provider) stays in `devin-write`. Export and retention are extracted from `present-app` into a shared module that `present-app` and client apps depend on. Whether to name it `devin-storage` or something narrower such as `devin-export`, and whether it is a new published component with its own no-op twin, is left to the builder after weighing the release-flow cost (a new component needs its own CHANGELOG, tag and workflow).
- **The share helper** (FileProvider URI plus `ACTION_SEND`) is a small function the client calls from its menu handler; the client app owns the button and its placement.
- **Large-log safety:** retention at 1 day with no count cap can still grow on a very chatty app; the optional count cap is the escape hatch.

## Left to the builder

- Module layout and naming, and how to split the work into branches per release component.
- How to make the authority configurable without breaking existing clients or the presenter's reads (e.g. manifest placeholder, an init-time authority, a subclassed provider declared by the client).
- Where the in-app retention trigger runs (insert observer, init-time trim, or both) and how it is throttled.
- Handling of a presenter being installed or uninstalled after `init` (today `isProviderInstalled()` is a snapshot).
- Tests, once the user asks for them; per `AGENTS.md` do not add tests until told.

## Out of scope for this issue

- The desktop presenter's import of the zip (tracked separately, see #162).
- Any change to the zip's JSON layout.
