# Analysis readability

The line below the winrate bar emphasizes the **previous move's change** with bold text.
Positive changes use green and negative changes use red; the signed values remain visible.
When score changes are available, their sign determines the emphasis color. Otherwise the
winrate change determines it. A change displayed as `0.0` keeps the ordinary text color.

The previous-move text can grow to 1.5 times the ordinary size limit when the row has enough
height and width. Narrow panels use separate lines for the lead/source and the previous move
within the existing statistics area, using a slightly shorter winrate bar to keep the text legible.
This does not change the application's font setting, coordinate font, or outer panel geometry.

## Winrates beside names

Enable **View → Main panel settings → Show winrates beside player names**, or click the
name strip below the board. Function search can locate the same menu checkbox. The option
starts off and is saved after a successful configuration write. If saving fails, the application
reports the error and keeps the previous choice.

- Black's percentage follows the black name; White's percentage precedes the white name.
- The main board and independent main board read the primary analysis slot. The comparison
  board reads its own secondary slot.
- Both percentages describe the position displayed by that board. The rounded values add
  up to `100.0%`, including halfway rounding cases.
- Long names are abbreviated after reserving space for percentages, source labels and
  live engine-game match scores. The font also adapts to retain an identifiable name prefix. Existing Korean font selection and turn stones remain.
- Clicking the name strip toggles only this display choice. It does not play a move, including
  through the manual input route used during an engine game.
- When names are hidden, empty, or replaced by setup/heat-map presentation, their former
  clickable area is cleared. The existing **Show name in board** option still controls whether
  the strip itself is displayed.

## What a displayed value means

| Display | Meaning |
| --- | --- |
| Percentage with no source suffix | Analysis stored for this position; not proof that the current engine can reuse it. |
| **Saved analysis** | Analysis loaded with a sufficiently complete saved analysis header. |
| **Retained analysis** | An earlier result preserved for display after analysis reuse was invalidated. |
| **Earlier position (move N)** in the statistics row | A temporary reference from an earlier position when the selected position has no displayable analysis. |
| `--` beside a name | No displayable analysis for this position and this engine slot. |
| **No analysis** in the statistics row | Neither the selected position nor its limited previous-position fallback has displayable analysis. |

The name strip never substitutes an earlier position's percentage. The statistics panel retains
its existing limited fallback, but labels its move explicitly. An earlier-position fallback cannot
produce a fabricated previous-move change. Visits alone, the default 50%, non-finite values and
out-of-range percentages are not analysis payloads. Saved and retained payloads remain visible;
display eligibility is separate from engine-reuse eligibility.

Changing the player to move retains each engine slot's original analysis perspective. The name
percentages, statistics, title and ordinary graph keep the same black/white interpretation, including
score and previous-move changes. New analysis replaces only its own slot's perspective. Both slots
are invalidated by a turn edit, even when the comparison board is hidden.

Copies preserve this perspective. When it differs from the position's player to move, SGF analysis
headers append the named extension `analysisTurn=B` or `analysisTurn=W` without adding missing
score fields; candidate values remain unchanged. Files without this extension use their position's turn,
as before. Older readers do not understand this extension or the retained perspective;
already-saved files that never recorded it cannot be repaired automatically.

The existing score and winrate perspective calculations remain authoritative. Engine games
retain their own-engine comparison, sometimes two moves apart, with gain/loss expressed for
the side that just played. The arrow points toward the new black-winrate boundary, including
same-turn setup positions.

## Analysis progress

Analysis results, graph progress, and whole-game session state changes share the existing
250ms comment/problem-list refresh interval. Each publication reads current data on the Swing
event thread. Whole-game preparation, baseline/deep analysis, and pausing count as running;
a paused or terminal session does not. The ordinary analysis engine remains a separate source
of running state.

Navigation, filter changes, and explicit list refreshes retain their immediate publication path.
On whole-game completion, cancellation, or failure, the final problem list is published after
move metadata settles, followed by a graph refresh. This final list publication bypasses the
progress interval, and an intervening board or history replacement rejects the old completion.
Metadata worker/callback coalescing remains the responsibility of `Board`.

## Implementation and verification

This selectively adapts [upstream PR #736](https://github.com/wimi321/lizzieyzy-next/pull/736)
and [PR #730](https://github.com/wimi321/lizzieyzy-next/pull/730). It retains KG-next's payload,
score-perspective and transactional configuration rules. It does not add a separate broadcast
window or an additional persistent font-size setting.

`BoardAnalysisTurnTest` covers repeated turn edits, separate engine-slot replacement, copies,
and repeated SGF save/reopen, including short legacy headers. The desktop readability test compares
the rendered statistics and name text before and after a real turn-change action.

Focused tests cover missing payloads, saved and invalidated analysis, primary/secondary slot
ownership, previous-position fallback, percentage rounding, score and winrate perspectives,
atomic setting publication on save failure, long multilingual names, Unicode truncation,
and row clipping at ordinary and simulated 2× rendering scales. The frame regression checks
compare the complete status text area with independently specified source, score and change
text. This permits source labels while still rejecting stale scores, nonadjacent move changes
and missing measured-zero scores. Both images use the current platform's fonts. Existing
coordinate and analysis-provenance regression tests remain applicable.

```bash
./mvnw -B -Dfmt.skip=true -Djava.awt.headless=true \
  -Dtest=BoardAnalysisTurnTest,LizzieFrameRegressionTest,WinrateReadingTest,MoveStatusLineTest,BoardNamePlateTest,MoveStatusTextTest,BoardRendererKoreanNameTest,BoardCoordinateStyleTest,MainWindowTitleTest,AnalysisProvenanceDisplayTest,BoardDataAnalysisProvenanceTest,FunctionSearchTest,LocalizationResourceParityTest test
```

`AnalysisReadabilityDesktopTest` starts the production application with an isolated profile and
deterministic analysis payloads. It exercises Korean main and independent windows, real input
listeners, the engine-game manual route, function-search/menu wiring, persisted display choice,
long names, a resized window, 200% bold coordinates, hidden/setup hitbox invalidation, and
rendered arrow direction/color. It also renders the comparison name strip to verify that primary
slot updates cannot change its percentages. The desktop lane requires this test to run without
skipping.

`AnalysisProgressDesktopTest` also feeds the production analysis result handler while nine of
17 requests remain outstanding. It verifies that the graph and the main/independent player-name
readings update without navigation or an explicit full refresh; engine I/O alone is controlled.
It also waits for the intermediate and final problem-list counts and running state.
The request/session regression suites cover JSON/GTP sidebar throttling, immediate user/filter
updates, and preparing/paused/resumed/terminal state publication without analysis responses.

```bash
./mvnw -B -Dfmt.skip=true -Djava.awt.headless=false -Dlizzie.desktop.required=true \
  -Dtest=AnalysisReadabilityDesktopTest,AnalysisProgressDesktopTest test
```

The desktop probe has been verified on Linux Swing and a native Windows desktop using controlled
analysis. It does not run a real KataGo model or GPU, or establish native macOS or physical HiDPI
coverage. The screenshots below are Linux Swing captures using controlled saved analysis.

![Korean names and previous-move emphasis](screenshots/analysis-readability/analysis-readability-ko.png)

![Narrow window, retained analysis and 200% bold coordinates](screenshots/analysis-readability/analysis-readability-narrow-ko.png)

![Independent main board](screenshots/analysis-readability/analysis-readability-independent-ko.png)
