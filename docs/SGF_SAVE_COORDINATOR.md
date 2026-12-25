# SGF save coordinator

The four Save As modes use the same chooser, owned by the main window. Existing
extension normalization and overwrite cancellation are retained. The filename
field uses the normal chooser behavior; no hidden frame or delayed focus thread
is created. Saving over the current original file uses the same write pipeline.
Batch analysis, single-file automatic analysis, played games, contribution games,
periodic/exit saves and saved-list edits also use that worker.

## Snapshot and publication

The event thread freezes node relationships, the selected node and game metadata
under the original history's structural lock, which also guards engine-game move
commits on reader threads. It releases that lock before copying node payloads or
serializing SGF, avoiding a nested history-to-payload lock order. A subsequent
engine move cannot appear halfway through the captured tree. Each node is copied
under the short lock also used
by primary, secondary and whole-game payload commits. The save-specific copy also
detaches candidate fields and PV/visit lists: renderers can still modify the live
candidate objects. Engine publication can continue after each node copy. No engine
lock is held while serializing the whole tree or writing to disk.

The request owns a private tree plus captured export mode, board size, engine
rules, display preferences, language bundle and application version. The worker
formats comments, analysis, ownership, provenance hashes and the SGF text before
opening the destination. It never reads the current board, engine or configuration.
Successful serialization retains its immutable string for write retries and releases
the tree; serialization failures are retained too, so a partially formatted tree
is never rendered again. Waiting requests retain their detached trees until the
worker reaches them, within the existing queue limit. Tree and payload copying
still take place on the requesting owner; this change does not eliminate capture
cost or impose a byte-size limit on queued snapshots.

Completed engine games keep their existing terminal-owner capture before engine
retirement, including response-thread callers. Their dedicated file worker also
serializes the detached snapshot. Synchronous string exports used by editing,
clipboard and upload callers retain their immediate-return contract.

Current-branch export follows the selected node's ancestors, then its main
continuation. It retains setup nodes, passes and game metadata without clearing,
replaying, navigating or pruning the live tree. Other export modes retain every
variation. Snapshot export modes are explicit values and never change the shared
raw/comment flags.

A single worker serializes disk operations and their event-thread publication.
The queue has 17 admission slots. Each ordinary request occupies one slot, and
contribution reservations share one scheduling slot. An unwatched reservation
retains its original move reports and export settings. Only the runnable save expands
those reports into a board tree. Watched records can contain arbitrary edits, so at
most 16 watched captures or deferred watched histories can be held across sessions.
A request exceeding this limit reports a retryable save failure. Independent ready requests can pass a blocked write.
Writes
with potentially matching filenames retain their submission order even across
different directory paths, which may be aliases. The queue compares canonically
decomposed names without querying the filesystem on the event thread. The writer
uses the original filename. Each manual save
updates the current file and recent directory only if a later successful save
has not already updated that field. Rejection and write failure complete the
request exceptionally and do not stop subsequent requests.

SGF replacement flushes a temporary UTF-8 file in the destination directory,
then atomically replaces the destination. There is deliberately no destructive fallback on a
filesystem that cannot perform atomic replacement. A failed save reports the
existing save error and retains the original file.

Successful completion updates the current filename and recent directory only
if the original board, history and root still own the application. Continued
editing does not alter an already captured save. An export does not rename the
current document. Engine pause/resume is confined to the chooser/capture phase
and never resumes an engine that was replaced while the dialog was open.

Shutdown defers through completion futures, including event-thread publication,
before persisting configuration and exiting. A comment that is still being typed
is written to its node before the final capture. Final autosave runs once; the
continuation drains any later accepted writes without starting another final
autosave. A failed write cancels shutdown and leaves it retryable. No shutdown
continuation waits synchronously for disk work on the event thread.

Shutdown and delayed startup recovery compare the game's explicit edit state,
not an SGF export. The state includes the original board/history/cursor, tree
structure, setup stones, game information, node properties and exact authored
comments. Normal engine visits, candidates, ownership, provenance and generated
analysis comments may continue changing without being mistaken for a user edit.
Explicit primary/secondary invalidation and information-clear actions advance a
live node's analysis-edit revision. A subsequent engine response cannot erase
that action merely by making the result valid again. These revisions and comment
ownership are runtime state; they do not change the SGF format or restore live
permissions from imported analysis.

Live authored comment writes and generated comment formatting share the node's
payload monitor. A generated comment supplies its formatter to that owner, so
reading the authored origin, formatting the displayed text and publishing both
cannot straddle an editor commit. Reapplying the unchanged displayed comment is
a no-op and retains its generated origin. This also protects a pending save when
the user commits a comment while a whole-game response is generating its text.

If an edit arrives after the final autosave capture, shutdown is cancelled and
the current game stays open. A fresh close saves that retained state and can
then exit. An ordinary analysis response alone does not require another close or
another final autosave. Capturing edit state follows the save snapshot's lock
ordering: freeze topology under the history monitor, release it, then read each
node's small state under its payload monitor.

Continuation checks retain that original edit snapshot and compare current values
directly instead of capturing a second tree. Root/cursor, metadata, rules identity
and every node's ordered children are checked under the history monitor. After
releasing it, each node's extra stones and payload are checked under separate node
and BoardData monitors. A difference ends the comparison immediately; an equal
tree still requires the complete comparison. The original snapshot continues to
own its copied arrays, properties and extra-stone values.

Authored comments, markup, off-cursor branches and explicit analysis edits remain
protected; normal engine publication and generated comments are still ignored.
`isCurrent()` checks context revision at entry and after payload comparison, so a
context renewal while waiting for a payload cannot authorize a strict continuation.
Recovery's `hasSameGame()` deliberately ignores only that revision, retaining the
other checks. This does not make the separate topology/payload phases a globally
atomic snapshot.

## Automatic records and batches

The requesting event captures the SGF input, cursor metadata, name, destination and a
detached preview image. Directory creation, unused-ID lookup/reservation, atomic
SGF and manifest replacement, preview encoding/replacement and file cleanup run
on the worker. A new saved record cannot claim an orphaned SGF/preview or a
dangling link. Failed played-game saves remove only their own empty reservation.

Saved-list edits and autosaves share one manifest. Their preparation reads the
latest published metadata when each request reaches the front of the queue;
capturing the entire manifest at click time would lose intervening renames,
deletions or additions. Disk success publishes the detached manifest on the
event thread. The clicked list button stays disabled while its operation is
pending, and only the original, still-open panel is refreshed after success.

SGF, manifest and preview are separate atomic replacements, not a multi-file
crash transaction. SGF failure preserves the previous metadata and preview.
Manifest failure preserves in-memory metadata and leaves the complete SGF.
Automatic slots additionally retain the recovery information described below;
ordinary saved-list records still require manual recovery after a manifest
failure. A missing or failed optional preview does not undo a committed record;
its obsolete preview is removed where possible. Deletion commits the manifest
before cleanup, so cleanup failure leaves an orphan rather than reviving the record.

Startup recovery uses the same queue for reading/promoting the periodic slot and
committing its metadata. SGF validation remains on the event thread. Autosave is
gated until startup selection has completed, and a failed recovery retains the
source slot for retry. Engine preload follows the startup completion future.

### Automatic save interruption recovery

Forced-process-stop tests exposed two overwrite sequences: a first periodic SGF
written before its manifest marker was ignored on restart and overwritten by the
next autosave of the older resumed game; an exit SGF written before clearing an
older periodic marker was replaced by that older periodic record during recovery.

Before replacing either automatic slot, the shared worker atomically writes
`save/automatic-save-intent.json`. Version 1 records only the slot, intended UTF-8
SGF SHA-256, time, move number and cursor path. The manifest and preview work
follow the existing order. The intent is removed after completion. It contains
no SGF copy or full manifest snapshot and cannot select an arbitrary file path.

Startup and failed-save retry settle this record before legacy periodic-slot
promotion. A matching SGF is validated on the EDT; its slot metadata is merged
into the latest manifest without reverting unrelated saved-list edits. An exit
intent clears the older periodic marker. A nonmatching/absent SGF means the
intended content is not present; the old files are left in place. Unreadable
evidence, metadata failure, cleanup failure and a damaged record retain recovery
state until a save settles it as described below. A validated intended slot remains
the resume choice even if its metadata repair or subsequent promotion fails. Previews
are optional and may be discarded after repair.

If unreadable evidence caused startup to display an older fallback, retry must
not overwrite the recovered record with a previously captured fallback. The
original configuration and explicit-edit snapshot identify that case. Recovery
compares authored game and cursor identity without treating an engine-alignment
context revision as a user edit; context-sensitive snapshot callers stay strict.
Only a periodic save reloads, and only over an unchanged fallback; a fresh request
captures the recovered game. The final save leaves an unchanged fallback out and
succeeds, so the app closes and the next start tries again.
If AI Coach still owns the board, the retry retains fallback protection and
waits for successful Coach teardown before reloading. The continuation checks
the original configuration and unchanged game again; a stop request, pending
cleanup or failed cleanup does not permit fallback writes or cursor changes.
An empty fallback whose size or komi only an engine changed is still unchanged, however
often it did. One that was cleared, whose size was chosen, or whose komi was chosen, even
with the same number, is not, whether an engine changed it before or after that.
`Board.reopenOnlyBoardIfEmpty()` is the way for engines and records that on the new
history. Every other new board counts as the user's. The last game does not open there any
more. Nor does it open while a comment is typed, or on a
board that a game, a sync, an online game or a contribution uses, even before it changed
anything. Startup and the periodic save ask that in one place,
`LizzieFrame.openLastGameInsteadOf()`, right before the game opens: the records are read
off the event thread, so such a use may have begun meanwhile.

#### What may replace an automatic record

Only a game replaces an automatic record. A board whose file would hold no move, stone,
comment, mark, player name or result is not written, and that save succeeds without
touching any record, whatever state they are in and whether or not the last game is
resumed at startup. Size and komi do not count, even when chosen by hand, because an
engine sets them too. A comment, a name or a result alone counts, except that names and
a result do not while an online game is followed: the site sends them before the first
move. A comment, a name or another text in which nothing can be seen does not count.
That includes every Unicode space and characters of no width. Neither does the comment
that the analysis of an empty board writes. Older versions also saved empty boards. Such
a record counts as absent: it neither opens nor replaces the exit record at startup.

`GameEditSnapshot.holdsNoGame()` answers that for the board and for a record. It looks
at every node that a file gets, not only at the first variation: during a sync the first
node is a placeholder (`DD[true]`) for the next remote move, and a move of the user is
beside it. `BoardHistoryList.isEmptyBoard()` does not see that move. A record is read as
when it is opened, and the board that it would show decides. Do not add a second rule
for files. When a record shows an empty board only because its moves or its text were
dropped while reading, or because its end is missing, it counts as damaged, so it is
renamed and not replaced. The comment of an analysis is recognized in the current
language only. `Board.hasNothingToKeep()` answers another question, whether opening may
replace the board, and therefore also counts what a trial, an undo or a redo can bring
back. An engine that starts gives the board its size only when both agree
(`Board.takesEngineSize()`), because the new size starts a new record. Otherwise the
engine takes the size of the board, as it does for a game with moves.

`AutomaticRecords` decides which records a game may replace. The final save, the
periodic save, the periodic slot used instead of the exit one and the promotion at
startup all ask it before they replace anything.

They ask before every save, not once in a session, because a sync or a restored backup can
change a record while the app runs. The session remembers only the SHA-256 of what it
opened and of what it last wrote to each slot. A record that still has that content is its
own and needs no copy. Any other content is judged by the table below, as at the next
start. A whole last game then counts as one that should have opened when the next start
would open it, and a damaged record that is not the last game needs no copy while the last
game is whole. A record that cannot be read counts as unknown, even when this session wrote
it: it may have changed before another program locked it. The other record is then kept too,
so a virus scanner that holds the last save for a moment can cause one copy of an older game
that this session has not opened.

Another program can also replace a record between two readings. `AutomaticRecord` is what
one reading found: the bytes, their SHA-256 and the text. Judging a record, copying it,
opening it, promoting it and remembering it as opened all use the same reading, never the file
again. A copy is therefore what was judged, whatever the file holds by then. A record that is
renamed instead is compared after the renaming, when nothing can take its place any more. When
it is not what was judged, it gets its name back and the judging starts again. A record that
could not be read is renamed only while it still cannot be read, so nobody knows what it holds.
`LizzieFrame.readAutomaticRecord()` is the place that reads for all of them.
Right before a record is replaced, `AutomaticRecords.requireUnchanged()` compares both files
with what was judged. When one has changed, nothing is replaced and the judging starts again,
at most three times. Then the save fails, and the next one tries again. Only a change between
that comparison and the replacement itself is not noticed.

Whether the board holds something for a file is asked of the copy that the save will write,
not of the board. An engine that starts can replace an empty board from its own thread, so
the copy is taken under the `Board` monitor. A game that takes the place of the copied one
while its picture is drawn costs the save only that picture.

The last game is the one that a valid intent names, else the periodic record while it is
marked as newer, else the exit record. When that slot is absent or empty, it is the other
one.

| The last game | What is kept before it or the other record is replaced |
| --- | --- |
| is whole, and was opened or is not wanted | nothing: this is ordinary use |
| is whole, but should have opened and did not | the last game |
| was deleted from the list | nothing |
| is damaged, cannot be read, or the intent is damaged | both records |

"Not wanted" means that resuming is off or that the app was started with a file. A whole
record that was opened in this session needs no copy in any row, unless the manifest lists
it as described below.

- A record is kept as a copy, for example `autoGame1-copy.sgf`, which is on the disk
  before the record is replaced. One that is damaged or cannot be copied is renamed as
  described below. An unchanged record is not copied again.
- One that can be neither copied nor renamed, for example because another program holds
  it, is not replaced. The manifest lists it as `save-auto-game-unkept-1` or `-2`, before
  anything else is touched. When that is the exit record, the final save puts the game into
  the periodic slot instead. A periodic save never uses the exit slot: it fails, and the
  next one tries again. Every later save and
  start tries to keep a listed record before it is replaced. The entry goes once the
  record is kept, deleted from the list or gone. A missing or unusable entry means that
  nothing is listed.
- Only when both slots are taken this way, a damaged intent cannot be renamed, or the
  manifest cannot be written, does the final save fail and cancel shutdown. No record has been
  lost then, and closing works again once the files are free.

An opened record can therefore get a copy that nobody needs: when another program keeps it
from being read at the moment of the first periodic save, it is listed and later copied.
If that happens again in every session, each one can add a copy.

#### Records that were deleted from the list

Deleting an automatic record from the saved-game list leaves its file. The manifest
gets index -2, as in older versions, and the SHA-256 of the file. While both match,
the record does not open, needs no copy and may be replaced. When the exit record
was deleted, an older periodic record does not take its place. The next save to the
slot makes it an ordinary record again.

Anything less certain protects the game: another content, for example of a save that
stopped before the manifest, a file that could not be read when it was deleted, an
index that an older version wrote, or a pending intent for that slot. While the
intent itself is damaged, a new game is saved only after every record was copied, the
deleted one included.

#### Damaged records

Recovery, the resumed fallback and opening a file decode a
record in the same way, `SgfFileReader`, but two questions stay apart:

- Can it be opened? This includes the loader's tolerance for a fragment without
  its beginning.
- May it replace the exit record? Then it must also begin as an SGF game does,
  with `(;`. Its bytes are copied as they are, not the decoded text.

A record that fails the second question and an intent that is not valid are damaged: the
whole content was read, so waiting cannot change that. A file that cannot be read may
still hold the game. It stays until a new game has to be saved.

Startup never moves a damaged record; its warning names the record and the new name. The
next save of a game, or the next periodic save that would open the last game, reads it
again and, when it is still damaged, renames it to `<name>.unreadable-backup`, with a
number when that name is taken. Such a save never deletes it. Startup does replace a damaged
exit record without a backup when the periodic record is newer and whole, as older versions
did. After the renaming, recovery continues as if the record were absent. An older record
that can be opened is resumed only by a periodic save over an unchanged board. A fragment
can itself be opened, so it is shown at every start and stays until a new game has to be
saved.

Every automatic record is written as UTF-8. When the one that a pending intent names is
not, its content cannot be compared with the intent, but it may be the newest game with a
damaged byte. It is therefore a damaged record, not one that never arrived.

Without its intent nobody can tell which record is the newest, whatever the manifest
says. Both are therefore kept before the intent is renamed.

User edits and newly opened games retain their normal ownership. Failure to
capture that protective state does not enable automatic saving.

No migration is needed when the intent is absent. A background existence check
keeps legacy startup from waiting behind unrelated queued saves; operations
which can repair files still use the shared save queue. This evidence does not
identify the age of orphaned files created by older versions. An older KG-next
version ignores a pending intent and does not provide this recovery guarantee.
The tests cover abrupt JVM termination between replacements, not power loss,
filesystem crash durability, or a transaction across all record files.

Single and batch automatic analysis use the same save operation. It reports each
attempt once through `SgfObservation`, including failures before file creation.
The local failure callback receives the original exception. Shared diagnostics
record the failure type because the output name can contain player or model names.

Batch analysis retains one frozen save input and its serialized SGF through a failed-save retry and advances
only after disk success. Duplicate starts/retries during a pending write are
ignored; stop, game replacement or frame replacement prevents a late completion
from advancing the current batch. Contribution batches capture the displayed history only when it belongs to the requested
game. Other games are replayed into detached histories, preserving the open board and
its selected move. The first game starts displaying automatically only if the empty
startup board is still open with its original contents. Incoming moves and autoplay update the board only while the watched
history is displayed. Selecting the game again restores its updated move list. Both
watched and detached records replay moves with the contribution game's capture rules
and label analysis with the model that played the move. Finished-game notifications
on stdout or stderr start one result lookup per game. With automatic saving enabled,
completion freezes the watched tree or reserves the unwatched game's move reports
and settings immediately. Move updates delivered later on the other pipe
request a follow-up save. The first such request reserves its position and completion
in the shared queue using the game number and ID. Further moves share that reservation
and move it behind intervening saves. The EDT freezes the latest requested watched history
when the preceding write finishes, before stopping releases the board, or before
applying a move with autosave disabled. Save All freezes each game immediately and
can use its outstanding reservation at the explicit request's position. The writer yields between records
to ready independent saves. A completed contribution game is
marked saved only if the written version still matches it. Contribution result
lookups read at most the first 8 MiB of the SGF. Local and external SSH each run at
most two reads at a time so stalled shared mounts leave local capacity available.
Each finished game queues one lookup. Its ten-second deadline includes time spent
waiting for a worker. If the deadline expires or the prefix has no complete root
`RE`, the result stays empty. Each completed game retains its pending lookup across
automatic contribution engine restarts. An explicit save requested during the lookup freezes
the save inputs immediately and uses that game's resolved result in both the SGF and its filename.
The shutdown wait includes this request immediately. Until the result is ready,
independent SGF saves may use the writer. An overwrite whose path could match the
pending contribution filename keeps its place after the contribution write.
When the lookup completes, the watched board also receives the result for ordinary
SGF saves if the same game history is displayed and its result has not been edited.
The filename stays a single component beneath the session's save directory.
Explicit contribution captures for the same output retain their request order.
The event thread can submit identical captures twice, preserving changes to
comments, analysis and export settings
which the contribution move-list version alone cannot identify. The existing
in-flight automatic-save gate still combines duplicate automatic requests.

Swing callers use completion futures. The legacy boolean saved-game entry points
wait for actual completion only when called off the event thread; they reject
EDT calls rather than returning a misleading queued-as-success value. Background
waiters retain interruption status after receiving the actual result.

## Validation

- `AtomicSgfFileWriterTest`: complete UTF-8 replacement, Chinese paths, uppercase
  extensions, locked/rejected replacement, unsupported atomic moves, missing
  parent directories and temporary-file cleanup.
- `SgfSaveQueueTest`: blocked disk I/O leaves the event thread responsive,
  snapshot-only worker input, retired-board completion, ordered repeated saves,
  fresh-metadata preparation after publication, bounded queue rejection and
  recovery after preparation/write failures.
- `BatchAnalysisSaveTest` / `QuickBatchFlowTest`: frozen batch retry, no early
  progress, stop during a queued save and stale completion isolation.
- `AutomaticSaveSafetyTest` / `AutomaticSaveRecoveryTest`: record and manifest
  failure, ordered saved-list edits, frozen captures, optional previews and
  recovery-slot preservation.
- `AutomaticSaveInterruptionTest` / `AutomaticSaveIntentTest`: abrupt child-JVM
  termination at actual replacement boundaries, both overwrite regressions,
  metadata/preview state, restart, unreadable evidence, failure/retry, concurrent
  stale captures, authored edits and configuration ownership. Ordinary saved-list
  orphan/cursor behavior is characterized without claiming automatic repair.
- `AutomaticRecordCombinationTest`: combinations of the board, both records, the
  intent, the way the app starts, a periodic save before the final one and a deletion
  from the list. By default a subset in which any three of them meet in every possible
  way, 1,496 of them; all 373,128 with `-Dkgnext.allCombinations=true`. Closing fails only
  while other programs hold both records, no game that nothing newer replaces is lost, a
  deleted game does not open, a new game opens at the next start, and records that are in
  order leave no copies.
- `EmptyGameRuleTest`: a board and a record with the same content get the same answer,
  for every text property of the SGF standard and others, also for what the application
  itself saves after an analysis and for 4,000 random trees with placeholders, variations
  and invisible texts.
- `AutomaticRecordKeepingTest`: several starts in a row, with held, damaged and empty
  records, and 24 starts of ordinary use without a single copy. Also a game that arrives
  right after any one of the readings of the last game or while it is being kept, and one
  that keeps changing.
- `AutomaticRecordTest`: a copy holds what was read, and only that is renamed.
- `HumanSlGameControllerIntegrationTest`: automatic recovery uses the real
  Coach teardown and file loader to check blocked fallback writes, failed
  teardown/retry, and edits or configuration replacement during deferred reload.
- `PlayedGameSaveSafetyTest` / `ContributeSaveTest`: directory/reservation work
  stays off the event thread, unique played-game files, contribution batches
  larger than the queue, version-aware publication and failed-save retry.
- `LizzieShutdownTest`: repeated close requests share the final save, configuration
  and resource cleanup wait for completion, and failure leaves shutdown retryable.
- `ShutdownSaveRaceDesktopTest`: the real application retains edits and explicit
  invalidation received during the final write, including invalidation followed
  by a fresh engine result. Primary/secondary updates at root and move positions,
  including replacement of an already-invalid result, permit normal shutdown.
  An editor commit blocked behind a generated comment retains its text and
  cancels shutdown; a fresh close persists that exact edited record.
- `GameEditSnapshotTest`: authored state and generated analysis comments have
  separate ownership; direct comment edits, topology, metadata and explicit
  analysis-edit revisions are retained without copying analysis payloads.
- `SavedGameSaveDesktopTest`: the actual Korean saved-list new-record action
  remains responsive while the shared worker is blocked, then publishes the SGF,
  preview and manifest and refreshes the list after release.
- `SGFSaveSnapshotTest`: selected branches, setup/pass round trips, mode/flag
  restoration, continued edits, a deliberately interrupted analysis commit, and
  concurrent engine moves during both structure capture and payload copying.
- `SGFDeferredSaveTest`: queued capture followed by mutation of candidate objects,
  PV/visit lists, ownership, comments, topology, metadata and export settings;
  serialization with live globals removed; cached retries, serialization failure,
  old-file preservation and queue continuation.
- `PlayedGameSaveSafetyTest`: JFR phase checks at the original-file and completed
  played-game entrypoints require EDT capture and serialization on `lizzie-sgf-save`.
- `OfflineBoardAcceptanceTest`: existing cancellation, overwrite protection and
  engine replacement checks, plus all four successful chooser flows, actual
  main-window ownership, Chinese filenames and preservation of the live tree.

Current execution results belong to the PR's CI run. Windows/Linux desktop
acceptance and native filename typing are separate from headless coverage;
programmatic chooser approval is not evidence of real keyboard input.

The first Linux SGF/real-CPU acceptance run on 2026-09-23 passed the real engine
case, but exposed a stale test dependency: `SgfUiAcceptanceIT` still waited for
the removed custom save dialog's static `LizzieFrame.text`. Its filename lookup
now locates the current chooser's visible, enabled, editable preset filename,
and rejects missing or ambiguous candidates. Robot clicks, clipboard typing,
Enter approval, overwrite cancellation and semantic round-trip assertions are
unchanged. `SgfUiFilenameFieldTest` checks the lookup without a desktop; the
full Linux keyboard flow must still pass separately. No production behavior was
changed to accommodate the probe.

No throughput improvement is claimed. File-save serialization and disk I/O run
on the worker; tree capture remains on its requesting owner. The detached save
input carries the board, rules and formatting values needed after capture.

Save-only nodes omit the ko-detection hash and out-of-range display candidates.
Only a numbered snapshot root retains a detached move-number grid so the reader
can recover the known numbers of its starting stones. These copies are private serialization inputs,
not playable positions; ordinary `clone`, `sync` and analysis-adoption copies
retain their existing semantics. Stones remain detached at every node because
root setup and mid-tree setup deltas read both the node and its parent.
Ownership already stored in the internal immutable `CompactDoubleList` can be
shared with a save; all other lists (including unmodifiable views over mutable
storage) are copied. Candidate objects, PV/visit lists, properties and topology
remain detached. The history/BoardData lock order and terminal-owner capture are
unchanged.

This reduces per-node copying without a live-state cache. Incremental reuse would
need reliable revisions for all public mutable node fields and renderer edits;
moving capture to the worker would instead change which edits a save contains.
Neither is needed for this optimization. Capture still walks the selected tree
on its owner and remains linear in its retained topology and mutable payloads.

The subsequent [SGF measurement and interactive read path](SGF_PERFORMANCE.md)
records these phases separately. Chooser, single-file drop and recent-file SGF
reads/decode run on a bounded worker. Parsing and synchronous string exports retain
their existing calling context. Opening immediately after a file save waits for
its serialization, write and publication.

## Edit-protection comparison measurement (2026-10-31)

Baseline: `dbb1db978a2acada2f0b7057d6f3a7275a348db9`. An actual offline Swing process
on Ubuntu/WSL2, Java 21.0.12.1, Xvfb/Openbox and `-Xmx2g` installs each generated
fixture and captures its edit snapshot once. The measured interval covers only
`isCurrent()` or `hasSameGame()`, not the initial capture, synthetic edit, restore,
SGF serialization, hashing, or file I/O. It measures unchanged state, a root comment
edit and an edit on the final node in breadth-first order (an off-mainline leaf in
the wide tree). The cursor remains at the root.

There are 10 warmups and 20 retained comparisons per fixture/scenario/API/JVM,
with baseline/candidate/candidate/baseline separate JVMs: 1,440 timed comparisons,
960 retained. All samples are retained, including GC/scheduling effects. Exact
EDT allocated bytes and CPU time are collected around each complete comparison.
Production, compiled classes, probe and dependency hashes match their preflight
records before and after each run. Every comparison returns the expected Boolean;
restoring the edits restores both snapshot checks and the original SGF output.

| `isCurrent()` workload | Allocated bytes before → after | Median elapsed ms before → after |
| --- | ---: | ---: |
| Wide tree, 21,845 nodes, unchanged | 49,439,280 → 32 | 18.862 → 9.629 |
| Wide tree, root comment edit | 48,215,984 → 0 | 11.107 → 0.715 |
| Wide tree, late off-mainline comment edit | 49,439,248 → 32 | 22.838 → 9.245 |
| Dense analysis, 301 nodes, unchanged | 620,320 → 32 | 0.125 → 0.037 |
| Dense analysis, root comment edit | 593,888 → 0 | 0.054 → 0.002 |
| Dense analysis, late comment edit | 620,288 → 32 | 0.126 → 0.037 |

`hasSameGame()` has the same allocation medians in each scenario; unchanged wide
tree timing is 18.858 → 9.498 ms. Both JVM orders show the wide unchanged improvement
(18.62 → 9.69 and 19.01 → 9.34 ms). These values describe this shared-host workload
(24 logical CPUs, load averages roughly 0.8–0.9), not a frame-latency guarantee,
retained heap saving, or total-open speedup. The unchanged comparison still scans
the tree and stones, and the original snapshot's capture cost remains.

Regression coverage includes the two comparison modes, metadata value equality
(NaN/signed zero and engine records), null-valued property keys, in-place move and
extra-stone edits, analysis-property filtering, and actual monitor contention.
The contention test establishes that comparison is blocked on a held BoardData
monitor before checking that history and node monitors remain available. It also
renews context during that wait: the old implementation misses the strict renewal,
while the final revision check rejects it without changing recovery semantics.
