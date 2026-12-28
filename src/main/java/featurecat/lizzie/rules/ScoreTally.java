package featurecat.lizzie.rules;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.KataGoRules;
import java.util.Locale;
import java.util.OptionalInt;

/**
 * One counting of a score: what was counted, the komi and the rules that it uses, and the result in
 * words. It never changes. The window draws it and a confirmation writes it, so what is written is
 * what one counting gave, whatever changes meanwhile.
 *
 * @param blackCaptures the white stones that Black took, together with the dead ones
 * @param whiteCaptures the black stones that White took, together with the dead ones
 * @param handicapBonus what the rules take from Black for the handicap stones when the area is
 *     counted
 * @param lacksHandicapBonus whether nobody knows what they take, so that this count takes nothing
 * @param territory whether the territory is counted, not the area
 * @param result what is shown and written into the game
 */
public record ScoreTally(
    int blackAlive, int blackPoints, int whiteAlive, int whitePoints, int blackCaptures,
    int whiteCaptures, double komi, int handicapBonus, boolean lacksHandicapBonus,
    boolean territory, String result) {

  /**
   * Adds up the points as they are marked now.
   *
   * @param handicapBonus see {@link #handicapBonus(KataGoRules, int)}
   */
  static ScoreTally count(
      GroupInfo score, double komi, boolean territory, OptionalInt handicapBonus) {
    int blackAlive = 0, blackPoints = 0, whiteAlive = 0, whitePoints = 0;
    int blackCaptures = score.blackCaptures;
    int whiteCaptures = score.whiteCaptures;
    for (int j = 0; j < score.height; j++) {
      for (int i = 0; i < score.width; i++) {
        GroupStatus status = score.groupStatus[i][j];
        if (status.isMarkedEmpty) continue;
        Stone stone = score.oriStones[score.index(i, j)];
        if (status.value == 1) {
          if (stone == Stone.BLACK) blackAlive++;
          else {
            if (stone == Stone.WHITE) blackCaptures++;
            blackPoints++;
          }
        } else if (status.value == 2) {
          if (stone == Stone.WHITE) whiteAlive++;
          else {
            if (stone == Stone.BLACK) whiteCaptures++;
            whitePoints++;
          }
        }
      }
    }
    return of(
        blackAlive, blackPoints, whiteAlive, whitePoints, blackCaptures, whiteCaptures, komi,
        handicapBonus, territory);
  }

  public static ScoreTally of(
      int blackAlive, int blackPoints, int whiteAlive, int whitePoints, int blackCaptures,
      int whiteCaptures, double komi, OptionalInt handicapBonus, boolean territory) {
    int bonus = handicapBonus.orElse(0);
    // Without the area nothing is taken from Black, so nothing is lacking.
    boolean lacksBonus = !territory && handicapBonus.isEmpty();
    ScoreTally tally =
        new ScoreTally(
            blackAlive, blackPoints, whiteAlive, whitePoints, blackCaptures, whiteCaptures, komi,
            bonus, lacksBonus, territory, null);
    return new ScoreTally(
        blackAlive, blackPoints, whiteAlive, whitePoints, blackCaptures, whiteCaptures, komi,
        bonus, lacksBonus, territory, tally.describe());
  }

  /**
   * What the rules give White for the handicap stones. Empty when there are such stones, but no
   * rules (null) or rules that do not say it.
   */
  public static OptionalInt handicapBonus(KataGoRules rules, int handicapStones) {
    if (handicapStones <= 1) return OptionalInt.of(0);
    return switch (rules == null ? "" : rules.string(KataGoRules.WHITE_HANDICAP_BONUS)) {
      case "0" -> OptionalInt.of(0);
      case "N" -> OptionalInt.of(handicapStones);
      case "N-1" -> OptionalInt.of(handicapStones - 1);
      default -> OptionalInt.empty();
    };
  }

  /** The living black stones as they count. */
  public int blackStones() {
    return blackAlive - handicapBonus;
  }

  public double blackTotal() {
    return territory ? blackPoints - whiteCaptures : blackStones() + blackPoints;
  }

  public double whiteTotal() {
    return (territory ? whitePoints - blackCaptures : whiteAlive + whitePoints) + komi;
  }

  private String describe() {
    double lead = blackTotal() - whiteTotal();
    if (lead == 0) return Lizzie.resourceBundle.getString("ScoreResult.draw");
    return Lizzie.resourceBundle.getString(
            lead > 0 ? "ScoreResult.blackWin" : "ScoreResult.whiteWin")
        + String.format(Locale.ENGLISH, "%.1f", Math.abs(lead))
        + Lizzie.resourceBundle.getString("ScoreResult.points");
  }
}
