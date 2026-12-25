package featurecat.lizzie.rules;

import java.util.Arrays;

public class NodeInfo {
  public boolean analyzed;
  public boolean analyzedMatchValue;
  public int[] coords;
  public int moveNum;
  public boolean isBlack;
  public double winrate;
  public double diffWinrate;
  public int playouts;
  public int previousPlayouts;
  public double scoreMeanDiff;
  public double scoreLead;
  public boolean isMatchAi;
  public double percentsMatch;

  /** The first candidate, which has no loss. An engine game never sets it on an analyzed move. */
  public boolean isBest;

  /**
   * Where {@code isBest}, {@code isMatchAi} and {@code percentsMatch} come from. Only ordinary
   * analysis sets it, after every other value here, so without it the record is not known to be
   * complete: an engine game or a copy wrote it.
   */
  MoveMatch match;

  boolean isEmpty() {
    return coords == null;
  }

  boolean describesMove(BoardData move, int moveNumber) {
    return moveNum == moveNumber
        && isBlack == !move.blackToPlay
        && Arrays.equals(coords, move.lastMove.orElseThrow());
  }

  public double getScoreMeanDiff() {
    if (this.isBest) return 0;
    else return scoreMeanDiff;
  }

  public double getWinrateDiff() {
    if (this.isBest) return 0;
    else return diffWinrate;
  }
}
