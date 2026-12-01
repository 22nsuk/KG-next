package featurecat.lizzie.analysis;

import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.Stone;

/** Scoring inputs lost when a recorded history is restarted from a static diagram. */
record SnapshotScoring(boolean missingPrisoners, boolean changedHandicap, boolean omittedPass) {
  static final SnapshotScoring NONE = new SnapshotScoring(false, false, false);

  enum Conflict {
    PRISONERS("prisonerBalance", "This starting position has unequal prisoner counts. Its missing moves cannot be replayed. Analysis requires confirmed area scoring."),
    HANDICAP("handicapBonus", "Restoring this position changes the inferred handicap. Analysis requires rules without a white handicap bonus."),
    BUTTON("claimedButton", "The first pass cannot be replayed from this position. Analysis requires rules without a pass button.");

    final String messageKey;
    final String detail;

    Conflict(String key, String detail) {
      this.messageKey = "EngineFollow.positionRestore." + key;
      this.detail = detail;
    }
  }

  boolean restricted() {
    return missingPrisoners || changedHandicap || omittedPass;
  }

  /** Only real actions present in the request can re-establish the opening and pass button. */
  SnapshotScoring afterReplay(BoardHistoryNode from, BoardHistoryNode target) {
    if (!omittedPass && !changedHandicap) return this;
    Stone next = Stone.EMPTY;
    for (BoardHistoryNode node = target; node != from; node = node.previous().orElseThrow()) {
      BoardData data = node.getData();
      if (!data.isHistoryActionNode() || data.dummy) continue;
      if (next == data.lastMoveColor) {
        // KataGo clears history at these same stones before playing the second action.
        // Captures live on the board and survive the reset. A replayed pass is still sent.
        return new SnapshotScoring(missingPrisoners, false, false);
      }
      next = data.lastMoveColor;
    }
    // A declared side to play also defines the boundary before the first replayed action.
    if (next != Stone.EMPTY && next.isBlack() != from.blackToPlayAfterHistory()) {
      return new SnapshotScoring(missingPrisoners, false, false);
    }
    return this;
  }

  SnapshotScoring untilReplacementSucceeds(SnapshotScoring next) {
    return new SnapshotScoring(missingPrisoners || next.missingPrisoners,
        changedHandicap || next.changedHandicap, omittedPass || next.omittedPass);
  }

  Conflict conflict(KataGoRules rules, boolean useRequestDefaults) {
    if (missingPrisoners && (rules == null || !(rules.usesAreaScoring()
        || (useRequestDefaults && !rules.hasField(KataGoRules.SCORING) && !rules.hasField("score"))))) {
      return Conflict.PRISONERS;
    }
    if (changedHandicap && !usesRuleDefault(rules, KataGoRules.WHITE_HANDICAP_BONUS, "0", useRequestDefaults)) {
      return Conflict.HANDICAP;
    }
    if (omittedPass && !usesRuleDefault(rules, KataGoRules.HAS_BUTTON, "false", useRequestDefaults)) {
      return Conflict.BUTTON;
    }
    return null;
  }

  // JSON requests start from KataGo's defaults. A physical engine needs confirmed rules.
  private static boolean usesRuleDefault(KataGoRules rules, String field, String defaultValue,
      boolean useRequestDefaults) {
    return rules != null && (rules.hasField(field)
        ? defaultValue.equals(rules.string(field)) : useRequestDefaults);
  }

  Conflict requestConflict(Object rules) {
    return restricted() ? conflict(KataGoRules.parse(rules.toString()).orElse(null), true) : null;
  }

  /** An isolated diagram has no preceding moves to establish its opening. */
  static SnapshotScoring forDiagram(BoardData data) {
    String handicap = data.getProperty("HA");
    try {
      int declared = handicap == null ? 0 : Integer.parseInt(handicap.trim());
      boolean changed = observedHandicapMismatch(data, declared, handicapCount(blackOnlyCount(data)));
      return new SnapshotScoring(data.hasUnequalCaptures(), changed, false);
    } catch (NumberFormatException invalidHandicap) {
      return new SnapshotScoring(data.hasUnequalCaptures(), data.moveNumber > 0, false);
    }
  }

  private static boolean observedHandicapMismatch(BoardData data, int declaredHandicap, int inferred) {
    // Captures or an observed last move distinguish surviving stones from an opening setup.
    // A move counter alone can also label an authored diagram with no known opening.
    boolean compareHandicap = data.blackCaptures > 0 || data.whiteCaptures > 0
        || (data.moveNumber > 0 && (data.lastMove.isPresent()
            || declaredHandicap >= 2 || data.getProperty("HA") != null));
    return compareHandicap && handicapCount(declaredHandicap) != inferred;
  }

  static SnapshotScoring at(BoardHistoryNode anchor, int declaredHandicap) {
    if (anchor == null) return NONE;
    BoardData diagram = anchor.getData();
    int diagramBlack = blackOnlyCount(diagram);
    int inferred = handicapCount(diagramBlack);
    // A free-placement handicap can still be played in the tail after an unplayed setup.
    boolean changed = declaredHandicap >= 2 && inferred != declaredHandicap
        && (diagram.moveNumber > 0 || !anchor.startsIndependentSetup());
    // Compare the recorded play since the last independent diagram to the fresh engine start.
    BoardHistoryNode opening = anchor;
    int openingBlackMoves = 0;
    boolean whiteHasPlayed = false;
    boolean whitePassed = false;
    boolean omittedPass = false;
    Stone laterAction = Stone.EMPTY;
    BoardHistoryNode node = anchor;
    for (; !node.startsIndependentSetup(); node = node.previous().orElseThrow()) {
      BoardData data = node.getData();
      if (!data.isHistoryActionNode() || data.dummy) continue;
      // Both GTP play and JSON analysis restart history immediately before an out-of-turn
      // action. The opening already points at that board when we encounter its predecessor.
      if (laterAction == data.lastMoveColor) {
        break;
      }
      omittedPass |= data.isPassNode();
      laterAction = data.lastMoveColor;
      opening = node.previous().get();
      if (data.isMoveNode()) {
        if (data.lastMoveColor == Stone.WHITE) {
          openingBlackMoves = 0;
          whiteHasPlayed = true;
        } else openingBlackMoves++;
      } else {
        whitePassed |= data.lastMoveColor == Stone.WHITE;
      }
    }
    if (node.previous().isEmpty()) {
      changed |= observedHandicapMismatch(node.getData(), declaredHandicap, inferred);
    }
    if (laterAction != Stone.EMPTY) {
      int openingBlack = blackOnlyCount(opening.getData());
      // With the optional opening-move heuristic disabled, only initial stones matter.
      changed |= inferred != handicapCount(openingBlack);
      // A fresh diagram containing White always earns zero. Bound the original opening
      // across both engine settings without duplicating KataGo's pass heuristics.
      if (diagramBlack < 0) {
        changed |= openingBlack >= 0 && openingBlack + openingBlackMoves >= 2;
      } else if (openingBlack < 0 || whiteHasPlayed || whitePassed) {
        // The new opening can earn extra points from future Black moves even if both
        // bonuses are zero today.
        changed = true;
      } else {
        // An uninterrupted Black prefix has the same future with the heuristic enabled
        // only when the exact starting count (including zero and one) agrees.
        changed |= openingBlack + openingBlackMoves != diagramBlack;
      }
    }
    return new SnapshotScoring(diagram.hasUnequalCaptures(), changed, omittedPass);
  }

  /** A white stone rules out an inferred handicap regardless of the number of black stones. */
  private static int blackOnlyCount(BoardData data) {
    int black = 0;
    if (data.stones != null) {
      for (Stone stone : data.stones) {
        if (stone == Stone.WHITE) return -1;
        if (stone == Stone.BLACK) black++;
      }
    }
    return black;
  }

  private static int handicapCount(int black) {
    return black >= 2 ? black : 0;
  }
}
