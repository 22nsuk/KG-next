package featurecat.lizzie.rules;

import featurecat.lizzie.analysis.MoveData;
import java.util.Arrays;
import java.util.List;

/**
 * Match judgments are derived from analysis candidates and the current display policy. Both are
 * kept, so that a judgment can be told apart from one that newer candidates would give.
 */
record MoveMatch(boolean isBest, double percents, int candidateNumber, boolean isMatch,
    List<MoveData> candidates, int bestNums, double percentPlayouts) {
  static MoveMatch evaluate(BoardData played, List<MoveData> candidates,
      int bestNums, double percentPlayouts) {
    boolean best = false;
    boolean match = false;
    double percent = 0;
    int candidateNumber = 0;
    double maxPlayouts = 0;
    for (MoveData candidate : candidates) maxPlayouts = Math.max(maxPlayouts, candidate.playouts);
    if (played.isMoveNode()) {
      for (int i = 0; i < candidates.size(); i++) {
        MoveData candidate = candidates.get(i);
        var coordinate = Board.asCoordinates(candidate.coordinate, played.zobrist.height());
        if (coordinate.isPresent() && Arrays.equals(coordinate.get(), played.lastMove.orElseThrow())) {
          double ratio = candidate.playouts / maxPlayouts;
          if (ratio * 100 >= percentPlayouts && i < bestNums) {
            best |= i == 0;
            match = true;
          }
          percent = i == 0 ? 1 : ratio;
          candidateNumber = i + 1;
        }
      }
    }
    return new MoveMatch(
        best, percent, candidateNumber, match, candidates, bestNums, percentPlayouts);
  }

  /** A new result brings a new candidate list, so the list itself tells whether it is the same. */
  boolean isJudgedBy(List<MoveData> candidates, int bestNums, double percentPlayouts) {
    return this.candidates == candidates
        && this.bestNums == bestNums
        && this.percentPlayouts == percentPlayouts;
  }

  /** For a restored record of ordinary analysis, which the next pass must still complete. */
  void applyTo(NodeInfo info) {
    write(info, isBest, null);
  }

  /**
   * For an engine game, whose record ordinary analysis must not take for its own. Its loss is
   * against the result two moves before, so even the first candidate can have one.
   */
  void applyToEngineGame(NodeInfo info) {
    write(info, false, null);
  }

  /** The last write of ordinary analysis: every other value of the record is already in place. */
  void complete(NodeInfo info) {
    write(info, isBest, this);
  }

  private void write(NodeInfo info, boolean isBest, MoveMatch match) {
    info.isBest = isBest;
    info.isMatchAi = isMatch;
    info.percentsMatch = percents;
    info.match = match;
  }
}
