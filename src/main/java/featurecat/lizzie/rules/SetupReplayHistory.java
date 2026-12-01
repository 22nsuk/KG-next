package featurecat.lizzie.rules;

import featurecat.lizzie.analysis.KataGoRules;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Compares each edited variation's play history with its original for ko and analysis reuse. */
final class SetupReplayHistory {
  private enum Ko { SIMPLE, POSITIONAL, SITUATIONAL, SPIGHT }

  private final Ko ko;
  private final boolean rulesHaveButton;
  private final Map<BoardHistoryNode, Played> actionsBeforeSetup = new IdentityHashMap<>();

  SetupReplayHistory(KataGoRules rules) {
    ko = switch (rules == null ? "" : rules.string(KataGoRules.KO)) {
      case "POSITIONAL" -> Ko.POSITIONAL;
      case "SITUATIONAL" -> Ko.SITUATIONAL;
      case "SPIGHT" -> Ko.SPIGHT;
      default -> Ko.SIMPLE;
    };
    rulesHaveButton = rules != null && rules.bool(KataGoRules.HAS_BUTTON);
  }

  private record Played(Zobrist original, Zobrist edited) {}

  /** Legacy moves can carry a setup applied after play. Freeze the move before either hash changes. */
  void recordActionBeforeSetup(BoardHistoryNode source, BoardData oldPlayed, BoardData played) {
    actionsBeforeSetup.put(source, new Played(oldPlayed.zobrist.clone(), played.zobrist.clone()));
  }

  // A setup, an out-of-turn action or a rule-specific pass can start a fresh ko history.
  private record State(boolean blackToPlay, boolean hasButton, int segment, Zobrist simpleKoBan) {}
  private record Position(Zobrist stones, boolean blackToPlay, int segment) {}

  private static final class Frame {
    final BoardHistoryNode original;
    final BoardHistoryNode edited;
    State originalState;
    State editedState;
    Position addedOriginal;
    Position addedEdit;
    Frame turnReset;
    boolean sameAnalysisHistory;
    int nextChild;

    Frame(BoardHistoryNode original, BoardHistoryNode edited) {
      this.original = original;
      this.edited = edited;
    }
  }

  /** Reject newly illegal moves and retain analysis whose inputs still match on the private copy. */
  boolean validateContinuations(BoardHistoryNode owner, BoardHistoryNode copiedOwner, int handicap,
      Function<BoardHistoryNode, List<BoardHistoryNode>> children) {
    // Erasing the only setup point can expose positions before the owner.
    ArrayDeque<Frame> prefix = new ArrayDeque<>();
    for (BoardHistoryNode original = owner, edited = copiedOwner; original != null;
        original = original.previous().orElse(null), edited = edited.previous().orElse(null)) {
      prefix.push(new Frame(original, edited));
    }
    Map<Position, Set<Position>> history = new HashMap<>();
    Frame parent = null;
    while (!prefix.isEmpty()) {
      Frame next = prefix.pop();
      remember(beforeAction(parent, next, history), next, history);
      parent = next;
    }

    // Push/pop indexes only the active path without copying a history at each fork.
    ArrayDeque<Frame> path = new ArrayDeque<>();
    copiedOwner.clearAnalysisAfterSetupEdit();
    path.push(parent);
    while (!path.isEmpty()) {
      parent = path.peek();
      List<BoardHistoryNode> originalChildren = children.apply(parent.original);
      if (parent.nextChild == originalChildren.size()) {
        path.pop();
        forget(parent, history);
        if (parent.turnReset != null) forget(parent.turnReset, history);
      } else {
        int child = parent.nextChild++;
        Frame next = new Frame(originalChildren.get(child), parent.edited.getVariations().get(child));
        Frame before = beforeAction(parent, next, history);
        if (introducesKo(before, next, history)) return false;
        remember(before, next, history);
        next.sameAnalysisHistory = sameAnalysisHistory(parent, next, handicap);
        if (next.sameAnalysisHistory) {
          next.edited.materializeRestoreNodeInfo();
          if (!parent.sameAnalysisHistory) {
            // A generated score difference at the anchor can still refer to its changed parent.
            BoardData data = next.edited.getData();
            data.setAuthoredComment(data.authoredComment());
          }
        } else {
          next.edited.clearAnalysisAfterSetupEdit();
        }
        path.push(next);
      }
    }
    return true;
  }

  /** KataGo starts the new player's history on the board immediately before out-of-turn play. */
  private Frame beforeAction(Frame parent, Frame node, Map<Position, Set<Position>> history) {
    BoardData action = node.original.getData();
    if (parent == null || !action.isHistoryActionNode() || (action.isPassNode() && action.dummy)) {
      return parent;
    }
    boolean black = action.lastMoveColor == Stone.BLACK;
    State original = forPlayer(parent.originalState, black);
    State edited = forPlayer(parent.editedState, black);
    if (original == parent.originalState && edited == parent.editedState) return parent;
    Frame before = new Frame(parent.original, parent.edited);
    before.originalState = original;
    before.editedState = edited;
    rememberPosition(before, history);
    node.turnReset = before;
    return before;
  }

  private State forPlayer(State prior, boolean black) {
    return prior.blackToPlay == black ? prior
        : new State(black, rulesHaveButton, prior.segment + 1, null);
  }

  private static boolean sameAnalysisHistory(Frame parent, Frame node, int handicap) {
    BoardData original = node.original.getData();
    BoardData edited = node.edited.getData();
    // Equal stones after ordinary moves can carry different ko bans and engine move histories.
    // A non-root setup starts an independent engine position once both ko histories reset.
    boolean originalReset = node.originalState.segment != parent.originalState.segment;
    boolean editedReset = node.editedState.segment != parent.editedState.segment;
    if (originalReset != editedReset
        || !(parent.sameAnalysisHistory || (original.isSnapshotNode() && originalReset))
        || original.blackToPlay != edited.blackToPlay
        || original.blackCaptures != edited.blackCaptures
        || original.whiteCaptures != edited.whiteCaptures
        || !Arrays.equals(original.stones, edited.stones)) {
      return false;
    }
    if (!original.isSnapshotNode() || original.blackToPlay || !originalReset) return true;
    // An initial handicap places stones on an empty board. A run of PL-only snapshots cannot
    // create one. Avoid walking the ancestry for each of those nodes.
    if (Arrays.equals(original.stones, parent.original.getData().stones)
        && Arrays.equals(edited.stones, parent.edited.getData().stones)) return true;
    // GTP restore also checks the anchor's ancestry before selecting set_free_handicap.
    int width = original.zobrist.width();
    int height = original.zobrist.height();
    return InitialHandicapSetup.isInitialHandicap(node.original, handicap, width, height)
        == InitialHandicapSetup.isInitialHandicap(node.edited, handicap, width, height);
  }

  private boolean introducesKo(Frame parent, Frame node, Map<Position, Set<Position>> history) {
    BoardData original = node.original.getData();
    if (!original.isMoveNode()) return false;
    Played played = actionsBeforeSetup.get(node.original);
    Zobrist oldResult = played == null ? original.zobrist : played.original;
    Zobrist newResult = played == null ? node.edited.getData().zobrist : played.edited;
    if (newResult.equals(parent.editedState.simpleKoBan)
        && !oldResult.equals(parent.originalState.simpleKoBan)) {
      return true;
    }
    if (ko == Ko.SIMPLE) return false;
    boolean blackAfter = original.lastMoveColor == Stone.WHITE;
    Set<Position> matches = history.get(key(newResult, blackAfter, parent.editedState.segment));
    // All matching ancestors must already have matched the recorded move in its original segment.
    return matches != null && (matches.size() > 1
        || !matches.contains(key(oldResult, blackAfter, parent.originalState.segment)));
  }

  private void remember(Frame parent, Frame node, Map<Position, Set<Position>> history) {
    node.originalState = advance(node.original, parent == null ? null : parent.originalState);
    node.editedState = advance(node.edited, parent == null ? null : parent.editedState);
    rememberPosition(node, history);
  }

  private void rememberPosition(Frame node, Map<Position, Set<Position>> history) {
    if (ko == Ko.SIMPLE) return;
    Position original = key(node.original.getData().zobrist,
        node.originalState.blackToPlay, node.originalState.segment);
    Position edited = key(node.edited.getData().zobrist,
        node.editedState.blackToPlay, node.editedState.segment);
    if (history.computeIfAbsent(edited, ignored -> new HashSet<>()).add(original)) {
      node.addedOriginal = original;
      node.addedEdit = edited;
    }
  }

  private static void forget(Frame node, Map<Position, Set<Position>> history) {
    if (node.addedEdit == null) return;
    Set<Position> originals = history.get(node.addedEdit);
    originals.remove(node.addedOriginal);
    if (originals.isEmpty()) history.remove(node.addedEdit);
  }

  private Position key(Zobrist stones, boolean blackToPlay, int segment) {
    return new Position(stones, ko == Ko.SITUATIONAL && blackToPlay, segment);
  }

  private State advance(BoardHistoryNode node, State prior) {
    BoardData data = node.getData();
    if (prior == null) return new State(data.blackToPlay, rulesHaveButton, 0, null);
    BoardData parent = node.previous().orElseThrow().getData();
    if (data.isSnapshotNode()) {
      // A redundant PL alone does not interrupt play. Explicit placements do, even when idempotent.
      if (node.isRedundantPlayerSnapshot()) return prior;
      return new State(data.blackToPlay, rulesHaveButton, prior.segment + 1, null);
    }
    boolean placeholder = data.isPassNode() && data.dummy;
    boolean blackAfter = placeholder ? prior.blackToPlay : data.lastMoveColor == Stone.WHITE;
    boolean playerChange = (blackAfter ? "W" : "B").equalsIgnoreCase(data.getProperty("PL"));
    if (node.hasSetupEdits() || playerChange) {
      return new State(playerChange ? !blackAfter : blackAfter, rulesHaveButton, prior.segment + 1, null);
    }
    if (placeholder) return prior;
    if (data.isPassNode()) {
      int segment = ko == Ko.SPIGHT || prior.hasButton ? prior.segment + 1 : prior.segment;
      return new State(blackAfter, false, segment, null);
    }
    // Returning to the position before a single capture proves an immediate recapture. Consecutive
    // same-color SGF moves can also restore an earlier board by self-capture without a simple ko.
    Zobrist ban = data.capturedSingleOpponentSince(parent) ? parent.zobrist : null;
    return new State(blackAfter, prior.hasButton, prior.segment, ban);
  }
}
