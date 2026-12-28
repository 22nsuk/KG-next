package featurecat.lizzie.rules;

import featurecat.lizzie.analysis.KataGoRules;
import featurecat.lizzie.gui.ScoreResult;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The score of one position. It keeps what it counted, because the board can move on, change its
 * size or get another game while the score is counted and shown.
 */
public class GroupInfo {
  /** The game of the position, see {@link Board#isOnBoard}. */
  final Object game;
  public final int width;
  public final int height;
  final Stone[] oriStones;
  final int blackCaptures;
  final int whiteCaptures;
  final int handicapStones;
  /** What an engine told about its rules during this score, for when it is gone or starts again. */
  final AtomicReference<KataGoRules> rules;
  /** Its position went out of the record, see {@link Board#isOnBoard}. */
  boolean ended;
  public final GroupStatus[][] groupStatus;
  // public GroupStatus[][] markedStatus;
  public int maxGoupIndex = -1;
  public boolean groupHasNextB = false;
  public boolean groupHasNextW = false;
  public ScoreResult scoreResult;

  GroupInfo(
      Object game, int width, int height, BoardData position, int handicapStones,
      AtomicReference<KataGoRules> rules) {
    this.game = game;
    this.width = width;
    this.height = height;
    oriStones = position.stones.clone();
    blackCaptures = position.blackCaptures;
    whiteCaptures = position.whiteCaptures;
    this.handicapStones = handicapStones;
    this.rules = rules;
    groupStatus = new GroupStatus[width][height];
  }

  int index(int x, int y) {
    return x * height + y;
  }
}
