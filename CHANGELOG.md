# Changelog

All notable maintenance updates to this fork are documented here.

## Unreleased

## next-2026-12-16.1

### KG-next

- Remove the player strength estimate: `Analyze -> Strength estimate`, the `Strength` button of the top toolbar and its function-search entry, the report window with its bundled XGBoost 20TUN rank models, and the experimental HumanSL 40 estimate with its background policy preparation. The rank models were trained outside this repository; the calibration scripts, sample data and design notes kept here produced only earlier models that are no longer shipped, and are removed with it. AI Coach (HumanSL training) keeps its model download and launch settings, and the move-quality marks on the board are unchanged. On the first start after upgrading, the `strength-humansl-background-enabled` setting leaves `config.txt`, and the HumanSL 40 policy cache in `.lizzie/strength-humansl40-policy-cache` under the user's home folder is deleted in the background: only the policy files, worker configuration and KataGo logs the estimate wrote, then each folder, `.lizzie` included, when nothing else is in it. If the cache cannot be fully deleted, the next start tries again. The log records `Removed the retired strength estimate policy cache`. Models imported for the estimate stay in the `strength-models` folder of the work directory; delete that folder by hand if it is no longer needed.

- Remove the tsumego screen-capture helper: `Analyze -> Capture tsumego (Shift+T)`, its function-search entry, the Capture button of the tsumego frame dialog and the capture settings dialog, together with the bundled `CaptureTsumeGo1.2.jar` (a prebuilt 2022 helper whose source is not in this repository) and its three instruction images. `Shift+T` is now unassigned instead of falling through to the policy toggle of `T`. On the first start after upgrading, the five `capture-*` settings leave `config.txt`, and the helper copy earlier builds extracted to `captureTsumeGo/CaptureTsumeGo1.2.jar` in the work directory is deleted, with its folder when nothing else is in it; if the copy cannot be deleted, the next start retries. The log records `Removed the retired tsumego capture helper`. The tsumego frame itself (`Analyze -> Tsumego frame (Shift+E)`) is unchanged.

- Remove AI commentary: the API-key explanation window (`Analyze -> AI Commentary`), its toolbar button, function-search entry and settings dialog, the bundled commentary knowledge files and the Pachi joseki SGF set they used. Explanations already saved in SGF comments stay in the file unchanged when it is opened and saved again; the comment pane hides their markers and metadata and shows the saved text as plain text, without Markdown formatting, under an "AI Commentary" title. On the first start after upgrading, the API key the feature remembered is deleted from the system credential store and its `teacher.properties` settings file leaves the work directory; if the key cannot be deleted, or the credential store that holds it is unavailable, the file stays and the next start retries. The log records `Removed retired AI commentary settings`. AI Coach (HumanSL training) is unchanged.

- On Linux, keep SSH engine passwords in the Secret Service through `secret-tool` when it answers. The availability check asked for `secret-tool --version`, an option `secret-tool` does not have, so Linux always used the reversible fallback; passwords saved that way move on the next start, as on Windows and macOS. A `secret-tool` lookup or clear that prints an error now counts as a failure instead of "nothing stored", so the AI commentary and Zhizi Cloud cleanups keep their retry when the Secret Service fails.

- Retire Pachi the way Leela, Leela Zero and SAI were retired: an engine whose GTP `name` starts with `pachi` is refused at startup with a diagnostic and no automatic restart, as the primary, comparison, preload or engine-game engine. Saved engine entries and options stay in the settings file; select KataGo or another engine. The diagnostic now names Pachi in all eight languages under the key `Leelaz.unsupportedEngine`, and the README in every language says which engines are retired.

- Drop the special case for engines whose GTP `name` starts with `llzero`. They now start like any other GTP engine, so analysis commands no longer add the side to play and "change next turn" plays a pass instead of switching the turn. The `noLcb` flag that this case set had no reader left and is removed. Saved engine settings are unchanged.

- Remove the built-in Zhizi Cloud paid remote compute: sign-in, VIP purchase, account details, its server engine catalog and its Socket.IO engine transport. `Settings -> Remote Compute` now connects only a self-hosted KaTrain-compatible `ws`/`wss` engine; SSH remote engines, AI commentary and local engines are unchanged. On the first start after upgrading, saved Zhizi engines leave the engine list (a default or last engine that pointed to one moves to the first usable local engine, or to none), an analysis engine that used Zhizi returns to the default, the remote provider returns to local, the old Zhizi keys leave the settings file, and the remembered Zhizi login is deleted from the system credential store, retried on the next start if that fails. The log records `Removed retired Zhizi Cloud settings`.

- Rename the public release assets to `KG-next-<date>.<N>-<os>-<arch>-<variant>[-<form>].<ext>`, where `<date>.<N>` is the release tag without `next-`, for example `KG-next-2026-12-07.2-windows-x64-nvidia-cuda12-portable.zip`. The CPU packages are named `cpu` instead of `with-katago`, `core-update` becomes `app-update`, the Linux NVIDIA package names its CUDA major version, and the macOS DMG is `macos-arm64-metal.dmg`. `scripts/release_asset_topology.py` is the only definition of the names; packaging, validation, workflows and tests ask it by asset role. Folder and file names inside the packages, the manifests and the engine assets are unchanged, and releases up to `next-2026-12-07.2` keep their old names. A Windows CPU portable extracted into a folder named after the zip, and the Linux CPU package, now report their package type as CPU instead of the complete KataGo package; nothing else about them changes. Install notes point to the SHA-256 digest GitHub shows for each asset instead of an unpublished checksum file.

- Retire the Intel Mac KataGo engine (`macos-amd64`): the engine catalog, source-build matrix and job, packaging and audit scripts now cover 14 targets with Apple Silicon as the only macOS engine. Already published engine archives are untouched. On an Intel Mac (or a Rosetta shell), `prepare_bundled_katago.sh` explains that no engine is provided instead of looking for a missing archive, and KataGo auto setup says the platform is unsupported when no engine is found, also for 32-bit Windows and Linux. Engines already installed under `engines/katago/macos-amd64` and saved engine profiles keep working.

## next-2026-12-07.2

### KG-next

- Stop building and publishing the Intel Mac (`mac-intel.with-katago.dmg`) package. macOS releases now cover Apple Silicon only: the release topology, publisher, release notes, R2 mirror, DMG packaging, signing and validation scripts no longer have an Intel unit, and an Intel DMG found in a draft release keeps it unpublished. See [README](README.md).

- Preserve the rest of a starting position when deleting or recoloring one setup stone. Recalculate later moves and variations, retain comments and SGF metadata through undo, redo and save/reopen, and reject edits that would make a continuation illegal without changing the game. Confirm the edited position with the engine before resuming analysis.

- Expose independent PDA and search breadth (WRN) visibility controls in toolbar customization, add an optional candidate display limit to both toolbar layouts, and make these settings reachable through function search. Correct Korean and Japanese WRN labels and retain existing analysis when display preferences change. See [Toolbar settings](docs/TOOLBAR_SETTINGS.md).

- Keep benchmark speeds linked to the search-thread, NN-server and batch settings that produced them, including accepted extra GPU trials. Persist the measurement source, distinguish older or unmatched recommendations in the result card, and withhold the pre-analysis time estimate when its reference settings cannot be confirmed.

- Preserve compressed SGF setup point lists (`AB`, `AW`, `AE`) through file, clipboard, edit and branch imports, handicap recognition and repeated saves. Reject malformed ranges without retaining a partial import, and keep later edits when saving setup snapshots. Validate board dimensions before expanding ranges, and exercise compressed setup through desktop open, engine synchronization, save and reopen.

- Emphasize previous-move changes with bold, fitted text and gain/loss colors. Add opt-in winrates beside player names through the name strip, View menu and function search; label saved, retained and earlier-position readings, preserve missing-analysis placeholders and comparison-engine ownership, and save the display choice transactionally. See [Analysis readability](docs/ANALYSIS_READABILITY.md).

- Click the main window's rules caption to choose rules and komi for the current game. Keep handicap komi and startup defaults, wait for matching rules confirmation before changing komi, and gate analysis until the current game has been restored to the engine pair. Preserve prior analysis payloads and unchanged/rejected selections. See [Quick rules and komi switching](docs/QUICK_RULE_SWITCHING.md).

- Upgrade the bundled Windows ReadBoard from 3.0.6 to the pinned 3.2.0 WebView2 release. Preserve the original executable and full runtime/UI/language directory, validate its active `asInvoker` manifest, and require ready/version/quit in the native pipe smoke. Document Windows 10 1809+ and the separate WebView2 Evergreen prerequisite; keep hosted-update settings preservation and core-update behavior unchanged.

- Preserve reusable analysis when manual KataGo rules already match or the engine rejects a change. Hold incoming analysis while a manual change and its recovery readback are pending, retain displayed results on uncertain failures, and keep startup-default preferences independent of the current engine result.

- Add theme-specific 100% / 140% / 200% and bold coordinate labels to main, comparison and independent main boards, adapting upstream #725. Preserve the default appearance, Korean font selection, coordinate formats and external-board overlay alignment. Recompute margins and stone caches together when label size changes, including same-size images and coordinate visibility changes, and expose the setting through function search.

- Re-enter an existing pass variation after stepping back, preserving its comments, analysis and continuation instead of creating a duplicate branch.

- Keep variation move numbers continuous through passes, including SGF loading, so coordinate-based move lookup selects the correct move after a pass.

## next-2026-10-31.1

### KG-next

- Preserve ReadBoard's JSON and two legacy user configuration files when activating an update, after confirming the old helper has exited. Abort before replacement if settings cannot be copied; attempt backup restoration independently of staging cleanup and retain all failure details.
- Route ordinary analysis, tracking attention and background graph progress through the existing bounded Swing refresh queue. Keep current-search reuse checks in their existing owner, merge graph/title requests without losing board work, and serialize candidate visibility changes with analysis cache adoption so deeper results remain intact.
- Write completed engine-game SGF and result summaries in the background, retaining frozen payloads and per-file retry progress. Keep Stop independent of saving, wait for save-state publication before shutdown, and start a successor only after both saving and engine retirement finish. Capture optional graph images on the UI thread and encode them with the background write.

## next-2026-10-27.1

### KG-next

- Extract KataGo `kata-raw-nn` heat-map parsing from `Leelaz`, exclude pass probability from board rows, and keep in-flight responses connected to the current display lists across heat-map resets.
- Add per-position breadth (WRN) and aggressiveness (PDA) to analysis-mode engine games, adapting upstream #684. Confirm both participants before play, allow edited-only changes through the game toolbar/menu, pause on failed confirmation, reset each game's opening values, and restore the exact pre-batch processes while preserving failed SGF saves for retry.
- Adapt upstream #654's title, lead/rounded-zero and played-candidate text fixes. Suppress stale evaluation text on unanalysed positions and require adjacent analysis for previous-move changes; keep retry feedback on its own line even when shortcut hints are hidden. Match Japanese/Korean presets to KataGo readback while preserving legacy territory-rule labels and strict protocol parameter comparison.
- Keep newer WRN/PDA values and analysis results when an asynchronous thread change or source restore completes without edits to those parameters. Apply explicit parameter edits from the validated submission, while saving menu and auto-load preferences independently.
- Stop background retries for imported positions that an in-band engine cannot represent, including White-to-play setups without a real move tail. Preserve the game and pause analysis, explain the unsupported position, and allow Continue to retry after selecting a compatible engine (#632, SPEC-001).
- Bind Windows acceptance failed-start cleanup to the original launcher and observed child process identities; leave uncertain survivors untouched and report incomplete cleanup. Bound transient CIM identity observations to three attempts, and retain failure diagnostics with a matching GUI launcher fixture (upstream #699, #703, #705).
- Preserve failed startup observations through cleanup so unverified children cannot be adopted later and surviving external descendants keep cleanup incomplete.
- Verify and persist SSH host keys before authentication, share the SSH transport across ordinary, analysis, contribution and server-catalog connections, and cancel pending connections without reviving a retired engine. Preserve contribution `forcequit` and use the configured port for private-key login.
- Prefer the system credential store for SSH passwords, migrate legacy settings through the existing transactional save, and keep cancelled or failed edits from replacing saved credentials. Preserve unreadable references and the legacy reversible-storage fallback when the system store is unavailable; explain that fallback in the password fields.
- Validate the actual HumanSL TensorRT companion against its pinned CUDA provenance and static-zlib linkage, require the exact TensorRT parser DLL, and identify the executable that failed startup checks while retaining separate CUDA12/CUDA13 runtime selection.
- Ground API-key commentary in frozen board coordinates, point-loss units, the recorded move, and legally replayed continuations. Keep complete selected positions within the range/whole-game request budget. Validate completed replies before display or SGF storage, allow at most one correction request, and reject interrupted replies or results whose game or target changed.
- Preserve managed engine profiles and selected models across restarts and portable package moves, including downloaded models in `user-data/weights`; keep CUDA12/CUDA13 profile selection separate and retain customized independent analysis commands.
- Keep ordinary and low-visit candidate markers visible until the first complete variation preview is ready, preserving cancellation and stale-result protection.
- Add problem-list sorting by loss or move order, keyboard navigation, stable selection and scroll position, and readable colors on supported custom theme surfaces.
- Make contribution startup clear only the local board, classify permanent build failures without repeated launches, and keep output draining during delayed or modal notifications. Select a saved local engine executable from contribution settings without changing its analysis profile.
- Share the rule editor across analysis and game setup, recognize SGF rule aliases and Ing (GOE), preserve imported fields that are inactive under territory scoring, and show komi convention hints without changing komi. Cancel leaves analysis unchanged.

- Preserve saved handicap analysis, explicit and inferred initial turns, and DD placeholder nodes with their own comments and analysis when opening, editing, saving, and recovering SGF files.
- Stop background retries when an imported position cannot prepare a readable engine snapshot. Keep the game available and analysis paused; after repairing the launcher or writable directories, use Continue to restore the current position before analysis resumes.
- Reject console `genmove` while the displayed position still needs engine alignment, including after snapshot preparation failure; preserve explicit move colors and request ownership after recovery.

### Inherited upstream changes

- Reserve Alt+Space and AltGr+Space for the window system or input method, without stopping AI Coach or toggling analysis. Preserve ordinary Space, Ctrl+Space and Shift+Space behavior (#694).
- Translate 88 diagnostics/logging labels, flash-analysis engine reuse messages, and the ReadBoard WebSocket pondering notice into Korean, preserving resource keys and formatting arguments (#635, Korean strings).
- Discard automatic-analysis progression and completion effects after cancellation, including already accepted engine output; preserve accepted analysis statistics, active analysis budgets, and independent autoplay (#710, common cancellation boundary).
- Explain explicit Windows DLL loader error 206 with guidance to extract the complete KG-next portable package into a new, shorter folder while preserving the original folder and data. Keep the DLL name and original error evidence, and avoid diagnosing path length from unrelated numbers or a long path alone (upstream #704).
- Copy complete JVM stderr lines, including caught exceptions printed with `printStackTrace`, into the existing sanitized application log while preserving the console output. Bind capture to its logging runtime and retire it without blocking shutdown; prevent logging-worker feedback and wait for submitted log events before verification reads (upstream #638, #644).
- Update JCEF from 127.3.1 to 152.0.6 / Chromium 152.0.7977.83, with matching Windows/macOS native checksums and package/workflow pins checked together (#631). Preserve KG-next's offline runtime lookup and existing Yike source validation. Embedded browsing requires Windows 10+ or macOS 13+; upgrading a JCEF 127 installation requires a full package because `core-update.zip` does not replace the browser runtime.
- Restore winrate graph click and drag navigation when opening an SGF before any engine has started. Preserve unsupported rule declarations for offline viewing, retain rule checks before batch analysis, and keep live-reader and engine-generation checks before completing engine synchronization (#711).
- Repair missing bundled analysis executables while preserving custom model/config choices and options; restrict missing-file foreground fallback to automatic quick analysis, preserve manual diagnostics and separate lightweight/remote engines, and refresh live graphs with or without a progress window (#652).
- Remove the retired lizzieyzy.cn sharing clients, login/search dialogs, hidden upload controls and offline search entries (#630). Remove only their legacy account, labels and search-window settings on successful configuration reads using atomic replacement; preserve local SGF saving and unrelated online sources.
- Accept Yike bridge queries only from the actual main frame of a Yike window on an HTTP(S) yikeweiqi.com domain; reject other sources before acknowledging or dispatching their payloads (#631).
- Run frame refreshes requested by engine threads on the Swing event thread, coalescing queued bursts while keeping event-thread refreshes synchronous (#633).
- Wait for the rules operation to complete before consuming its settled status, so the rules editor closes after a matching confirmation even when the confirmed snapshot arrives first (#642).

## next-2026-10-06.1

No entries were recorded here for this release. Its changes (PR #9–#17) are listed in the [release notes](https://github.com/22nsuk/KG-next/releases/tag/next-2026-10-06.1).

## next-2026-10-05.1

No entries were recorded here for this release. Its changes (PR #5–#8) are listed in the [release notes](https://github.com/22nsuk/KG-next/releases/tag/next-2026-10-05.1).

## next-2026-10-04.1

### KG-next

- Keep same-position first-ply allow/exclude subtrees with the capability-gated extension maintained in the 22nsuk/KataGo engine repository; preserve legacy behavior for unpatched engines and deeper restrictions.
- Stop marking unrelated positions stale when changing menu or rectangle restrictions, preserve the other allowed moves when removing one, and default new allow/exclude settings to the first ply without overriding saved depths.
- Add a separate NVIDIA CUDA 13.2 / cuDNN 9.24.0.43 portable with pinned official engine/runtime assets, complete DLL validation, separate driver inference checks, and release/download integration. Keep CUDA 12.8 and TensorRT companion compatibility.
- Rebrand visible app/installer identities as KG-next, separate installer identifiers and route manual update checks to this fork's releases while retaining legacy file and credential compatibility.
- Correct Korean actions and Go terminology, choose installed Korean-capable fonts and preserve usable custom font choices.
- Pin the requested B11 model to verified compressed/uncompressed digests, make Korean the primary README, and check catalog/documentation consistency in CI.

### Inherited upstream changes

- Let the Beta channel compare signed GitHub stable and test releases, select the highest valid version without downgrading or falling back to an older package, and retain a non-blocking warning when one candidate cannot be checked; preserve Stable source selection (#578).
- Show complete suggestion rows within the existing panel, tightening safe cell padding only when it fits one more row; align settled scrolling to row boundaries and preserve browsing position through resizing without changing fonts, candidates, or board sizes (#579).
- Keep live suggestion values and ordering current while retaining row density and browsing position; clamp the scroll range when candidates shrink or clear, including refreshes during resizing and panel collapse (#579).
- Serialize candidate-preview retirement with final publication and renderer consumption; run variation replay steps on the event thread and prevent cancelled replays from restoring stale lengths (#347).
- Preserve independent-board candidate actions when opening their context menu, step backward within the captured preview limit, route ordinary arrow keys to the selected second-engine variation, and retire all candidate previews when entering score mode (#347).
- Keep asynchronous candidate-preview navigation at its first move without changing game history; preserve frozen PVs and advance independent-board and second-engine Page Down requests through the selected variation (#347, #577).
- Keep source-board floating candidates visible until the first complete preview is ready, preserving the transparent overlay's hover target during background generation (#347).
- Keep the complete visible variation while stepping or switching candidates, then replace it atomically; comma and middle-click apply the visible PV and prefix while its replacement is pending (#347).
- Keep candidate markers hidden while a selected preview is being replaced after stepping or switching points, preventing a flash of idle suggestions before the next complete image (#347).
- Generate complete candidate previews immediately on one shared background worker for main, independent and floating boards; coalesce analysis updates fairly, publish matching stones/shadows/annotations together, and reject stale results after input, geometry or window-lifecycle changes. Remove the fixed hover delay (#347).
- Capture candidate variations before their preview is drawn so stepping, comma and middle-click use the selected PV; share isolated stone, shadow and annotation generation across main, independent and floating boards, preserving frozen PV visits and explicit refresh (#347).
- Capture isolated variation inputs for main, independent, floating, history-hint and secondary-board previews; simulate long variations with private working arrays while preserving PASS, snapshot metadata and existing display scheduling (#347).
- Wait for the current engine startup/switch to settle before restoring an imported SGF, so games opened with the Windows EXE also start their automatic quick curve; preserve pause and retire continuations after replacement, failure or shutdown.
- Decode professional ranks in Fox game lists as P1–P9 instead of 83–91 dan, while preserving online dan and kyu ranks for both players.
- Keep simplified variation-tree images bound to the current history, selected node and viewport; discard late drawings and repaint accepted images on the event thread without requiring another input. Preserve preview selection, navigation and viewport clipping.
- Scan diagnostic secret lines once during export, preserving complete GTP analysis lines, credential and path redaction, session aliases, and original line endings.
- Restore Chinese ancient rules as a standard engine-game choice using the existing `stone-scoring` preset; recognize equivalent saved rules without rewriting them and preserve non-equivalent custom parameters (#549).
- Show concrete engine startup and synchronization failures in the diagnostic window even without a retained startup snapshot; preserve the failure reason and command in copy/export actions and keep local Windows command-line diagnostics available (#555).
- Restore opt-in search-thread changes for the current KataGo process, including explicit remote requests, with confirmed readback and stale-process isolation; preserve saved thread sources and PDA/WRN auto-loading, and make advanced-parameter help match the dialog theme (#558).
- Keep the advanced-parameter thread checkbox reachable by mouse at all three font sizes (#558).
- Keep confirmed thread overrides checked for the same KataGo process; clearing a local override confirms a safe restart from the current saved source, while remote connections explain unsupported source reset and unknown reconnect provenance (#558).
- Show the current process's last confirmed thread count immediately while refreshing in the background; indicate loading or refresh failure and preserve in-progress edits (#558).
- Preserve imported SGF dates, including Fox downloads, partial dates and multi-day expressions, through editing and repeated/background saves; leave missing dates unknown while new games retain their creation date.
- Restore the textured default workspace background consistently for fresh and existing configurations, while retaining explicit background colors and custom wallpaper.
- Update the bundled default B11 Transformer to the official 2026-09-12 `kata1-tf3-b11c768-s11750M-d6216M.bin.gz`, with verified size and SHA-256 across Auto Setup and all release package checks; keep the pinned KataGo engine, optional B10/HumanSL models, and existing users' weights unchanged by core updates.
- Capture SGF save snapshots on the event thread and write them safely in the background; unify save dialogs under the main window and preserve the full live variation tree when exporting the current branch.
- Preserve all installed weight candidates after switching models, so bundled weights remain available without downloading again.
- Keep ownership-display menus and SGF save dialogs usable without an engine; restore save modes and the original analysis state when saving is cancelled.
- Resolve SGF extensions before overwrite confirmation in all save dialogs, preventing silent overwrites for names containing `sgf` and duplicate uppercase extensions.
- Keep diagnostics actions visible after asynchronous size estimates, constrain long metadata to the available width, and fit initial dialog bounds to the current monitor work area (#536).
- Explain engine startup failures with Windows status codes, explicit DLL errors, existing KataGo runtime checks, and bounded process output; preserve the error and command layout with separate details, copy, and diagnostic export actions (#535).
- Record startup errors and late process output in ordinary WARN logs under the original engine and launch identity, and attach the displayed failure to diagnostic bundles (#535).
- Review measured live/whole-game KataGo recommendations separately, bind them to engine/model/config/GPU identity, and apply or restore scene-specific settings only after explicit confirmation.
- Simplify engine-game rule selection to Chinese, Japanese/Korean, AGA/BGA, New Zealand, Tromp-Taylor, and custom rules; use matching rule-family names during games and preserve saved preset parameters until explicitly changed (#516).
- Keep komi controls, game-info editing, and score-graph rendering usable after engine startup failure; cover the no-engine desktop paths in required regression tests.
- Apply current-game komi changes through both engine participants, wait for acknowledgements before committing, preserve pause intent, and end the batch safely if synchronization fails (#518).
- Fix ordinary batch analysis rejecting its own startup; preserve batch ownership through engine handoff and file continuation, and clear failed or cancelled batches so analysis can be retried (#523).
- Preserve renamed bundled KataGo profiles across restarts, Auto Setup, and portable package moves using persistent ownership independent of display names; protect user-edited commands (#521).
- Read KataGo model names from bounded native weight headers so replacing `default.bin.gz` updates engine labels, Auto Setup catalog matching, and compatibility hints; retain distinct names for unlisted Transformer versions (#520).
- Replace isolated point evaluation with equal-weight, multi-point focus in the current supported local KataGo search tree; adopt and save ordinary analysis, retain attention outlines after targets complete, and preserve focus across identical ReadBoard frames (#414).
- Use KataGo root visits for ordinary analysis totals and budgets, preserve same-stream evaluation updates and cache depth protection, and retain exact root counts, candidate order, and edge allocation in SGF (#414).
- Allow fresh point evaluation after returning to an accepted ReadBoard position without another helper frame; validate position semantics and engine synchronization, and reject malformed or stale frame publication (#444).
- Add isolated local Xvfb acceptance for real search input, settings persistence across JVM restarts, and real-engine quick-analysis completion and pause, with bounded execution and retained evidence.
- Require seven real engine-process lifecycle and recovery scenarios on Linux/Xvfb and native Windows, with isolated evidence and fail-closed CI aggregation.
- Check each release shell script individually, discover ordinary integration tests automatically, and reject missing or skipped critical logging-smoke execution in local and hosted CI.
- Restore exact engine snapshots through safe per-target absolute or working-directory-relative SGF addresses, rejecting isolated local transports before board mutation.
- Show engine startup diagnostics for primary and secondary engines outside first-launch onboarding, including missing executable and model/config path errors.
- Ignore delayed primary-engine startup diagnostics after engine replacement so they cannot cancel a newer engine game.
- Preserve GTP command-list response boundaries during startup so automatic analysis and foreground quick-analysis capability discovery complete correctly.
- Resume current-position analysis after automatic SGF quick analysis returns a shared foreground engine, preserving user pause and avoiding duplicate position replay or analysis restarts.
- Prevent engine startup retry from deadlocking with a queued synchronization-failure presentation.
- Add offline function search from the toolbar and `Ctrl+K`/`Command+K`, covering menus, toolbars, board actions, and settings with multilingual queries, categorized browsing, current availability, and navigation to original controls and confirmations.
- Require the Linux/Xvfb desktop CI lane to execute both localized real-input function-search chains, rejecting missing or skipped evidence while retaining bounded probe artifacts and result counts.
- Require the Linux/Xvfb desktop CI lane to execute the production engine startup, snapshot restore, analysis, stop, and clean-quit process smoke, rejecting missing or skipped lifecycle evidence.
- Bind searchable settings to stable IDs when their rows are created, preserving navigation across row reordering and checking for missing or duplicate targets.
- Refresh function-search availability outside result painting while keeping visible states live and rechecking actions before activation.
- Preserve Windows CI stall evidence with per-test JUnit events, paired process/thread snapshots, bounded execution, and owned-process cleanup before artifact upload.
- Split CI into independent repository, script, and Java jobs with grouped local entrypoints and a unified `ci-required` gate; retain the existing required-check names during migration.
- Save KataGo rule preferences on confirmation and close the settings dialog after successful application.
- Keep SGF rule-failure navigation local until explicit confirmed restore, preserve trial-return rules and positions, and resume both comparison engines after synchronization (#448).
- Keep thread-source controls visible and locked to CFG for empty or unrecognized local targets, without explanatory warnings (#437).
- Keep remote connection labels with their fields after deferred Swing layout, align thread-source controls with the adjacent benchmark action, and show only current thread policy status (#437).
- Keep thread-source labels aligned across local and remote entries, use concise benchmark button labels, and clear stale tooltips when switching targets (#437).
- Avoid save prompts and accidental engine creation for untouched empty rows in engine settings, while preserving edits to new and existing entries (#437).
- Start KataGo performance checks from any saved local engine entry, preserve its complete GTP inputs and independent results, and support GTP-only configurations and first-run OpenCL tuning (#437).
- Store KataGo thread sources, recommendations, and Apple tuning profiles per saved engine; preserve entry ownership across edits and benchmarks, and safely reload CFG settings (#437).
- Keep remote KataGo search threads server-managed across initialization, local benchmark results, and legacy thread settings; show remote ownership in engine details and reject nonlocal benchmark targets (#437).
- Preserve local moves after stopping ReadBoard synchronization and retire obsolete placement confirmations and queued output (#432).
- Preserved diagnostic log record boundaries and stack-trace whitespace during export without weakening privacy redaction (#431).
- Made diagnostic export estimates describe approximate uncompressed content, pruned proven irrelevant archives before reading using native Windows file identities where needed, and displayed publication success independently of folder opening (#430).
- Wait for confirmed engine positions before starting ordinary analysis after moves and history navigation; resume ReadBoard analysis once at the final synchronized position while preserving valid node caches (#429).
- Preserved complete custom match rules, distinguished official rule presets, clarified unverified participation, and enabled match-rule inspection from independent-board shortcuts (#422).
- Run custom local KataGo `benchmark` commands as slot-owned, cancellable tasks with streamed output and exit-code results (#423).
- Prevented KataGo rules dialogs from interrupting engine games while their participants remain occupied (#421).
- Added CI to build the shaded jar on push and pull request.
- Added Dependabot configuration for Maven dependencies and GitHub Actions.
- Added installation, troubleshooting, maintenance, and release-process docs.
- Added Japanese and Korean install guides.
- Unified the project wording around Fox nickname search and novice-friendly account wording in docs and UI strings.
- Polished the repository landing page, community health files, and multilingual README structure.
- Added internal release metadata generation and a validator that keeps public releases limited to the main novice-friendly assets.

## 2026-04-17 - Board Sync Entry Recovery

- Restored the Windows board sync entry so users can still open the feature even when the legacy native `readboard` folder is not bundled.
- Added a guided download prompt that opens the maintained `readboard` releases page when the legacy helper is missing.
- Added regression tests for the missing-helper prompt flow and the new localization keys.
- Historical tag at that time: `2.5.3-next-2026-04-17.1`

## 2026-03-16 - First Maintained Release

- Restored Fox kifu sync for the maintained fork.
- Switched the user-facing flow to Fox ID input instead of username lookup.
- Published practical multi-platform release assets, including Windows, macOS, and Linux packages.
- Added macOS Intel dmg packaging alongside Apple Silicon packaging.
- Bundled KataGo and default weights in the main all-in-one packages.
- Historical tag at that time: `2.5.3-next-foxuid-2026-03-16.2`
