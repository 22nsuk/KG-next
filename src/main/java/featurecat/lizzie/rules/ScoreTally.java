package featurecat.lizzie.rules;

import featurecat.lizzie.Lizzie;
import java.util.Locale;
import org.json.JSONObject;

/**
 * One counting of a score: what was counted, the komi and the rules that it uses, and the result in
 * words. It never changes. The window draws it and a confirmation writes it, so what is written is
 * what one counting gave, whatever changes meanwhile.
 *
 * @param blackCaptures the white stones that Black took, together with the dead ones
 * @param whiteCaptures the black stones that White took, together with the dead ones
 * @param handicapBonus what the rules of the engine take from Black for the handicap stones when
 *     the area is counted
 * @param territory whether the territory is counted, not the area
 * @param result what is shown and written into the game
 */
public record ScoreTally(
    int blackAlive, int blackPoints, int whiteAlive, int whitePoints, int blackCaptures,
    int whiteCaptures, double komi, int handicapBonus, boolean territory, String result) {

  /**
   * Adds up the points as they are marked now.
   *
   * @param rules what the engine told about its rules, or null
   */
  static ScoreTally count(GroupInfo score, double komi, boolean territory, String rules) {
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
        handicapBonus(rules, score.handicapStones), territory);
  }

  public static ScoreTally of(
      int blackAlive, int blackPoints, int whiteAlive, int whitePoints, int blackCaptures,
      int whiteCaptures, double komi, int handicapBonus, boolean territory) {
    ScoreTally tally =
        new ScoreTally(
            blackAlive, blackPoints, whiteAlive, whitePoints, blackCaptures, whiteCaptures, komi,
            handicapBonus, territory, null);
    return new ScoreTally(
        blackAlive, blackPoints, whiteAlive, whitePoints, blackCaptures, whiteCaptures, komi,
        handicapBonus, territory, tally.describe());
  }

  /** What the rules of the engine give White for the handicap stones. */
  public static int handicapBonus(String rules, int handicapStones) {
    if (rules == null || rules.length() <= 2 || handicapStones <= 1) return 0;
    return switch (new JSONObject(rules.substring(2)).optString("whiteHandicapBonus", "")) {
      case "N" -> handicapStones;
      case "N-1" -> handicapStones - 1;
      default -> 0;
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
