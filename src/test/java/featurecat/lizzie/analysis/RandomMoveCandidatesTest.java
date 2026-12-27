package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class RandomMoveCandidatesTest {
  private static final List<MoveData> MOVES =
      List.of(
          move("best", 55, 100),
          move("enough", 54, 50),
          move("few", 54, 4),
          move("weak", 40, 90));

  @Test
  void aVisitLimitKeepsOnlyMovesWithEnoughVisitsAndEachOnce() {
    assertEquals(List.of("best", "enough"), names(Leelaz.randomMoveCandidates(MOVES, 5, true, 5)));
    assertEquals(
        List.of("best", "enough", "few"), names(Leelaz.randomMoveCandidates(MOVES, 5, true, 3)));
  }

  @Test
  void theLimitIsAShareOfTheMostVisitsAndIncludesItsOwnValue() {
    assertEquals(
        List.of("best", "enough", "few"), names(Leelaz.randomMoveCandidates(MOVES, 5, true, 4)));
    List<MoveData> mostVisitsLater =
        List.of(move("best", 55, 50), move("most", 54, 100), move("few", 54, 8));
    assertEquals(
        List.of("best", "most"), names(Leelaz.randomMoveCandidates(mostVisitsLater, 5, true, 10)));
  }

  /** 21.6% of 375 is exactly 81; the product of the two doubles is a little more. */
  @Test
  void aLimitInTenthsStartsAtExactlyItsShareOfTheVisits() {
    for (int most : new int[] {375, 1000, 12_345, Integer.MAX_VALUE}) {
      for (int tenths = 1; tenths <= 1000; tenths++) {
        int least = (int) ((tenths * (long) most + 999) / 1000);
        List<MoveData> moves =
            List.of(move("best", 55, most), move("least", 54, least), move("less", 54, least - 1));
        assertEquals(
            List.of("best", "least"),
            names(Leelaz.randomMoveCandidates(moves, 5, true, tenths / 10.0)),
            tenths / 10.0 + "% of " + most);
      }
    }
  }

  @Test
  void movesWithoutAnyVisitsAreAllDrawn() {
    List<MoveData> unvisited = List.of(move("best", 55, 0), move("other", 54, 0));
    assertEquals(
        List.of("best", "other"), names(Leelaz.randomMoveCandidates(unvisited, 5, true, 5)));
  }

  @Test
  void withoutAVisitLimitOnlyTheWinrateDecides() {
    assertEquals(
        List.of("best", "enough", "few"), names(Leelaz.randomMoveCandidates(MOVES, 5, false, 90)));
  }

  /** Only an engine that finds a pass best passes. */
  @Test
  void aPassIsDrawnOnlyIfItIsTheBestMove() {
    List<MoveData> passLater =
        List.of(move("best", 55, 100), move("pass", 55, 90), move("other", 54, 80));
    assertEquals(
        List.of("best", "other"), names(Leelaz.randomMoveCandidates(passLater, 5, true, 5)));
    List<MoveData> passFirst = List.of(move("pass", 55, 100), move("other", 54, 90));
    assertEquals(
        List.of("pass", "other"), names(Leelaz.randomMoveCandidates(passFirst, 5, true, 5)));
  }

  /** Each kind of game uses its own limit, whatever the setting of the other one is. */
  @Test
  void eachKindOfGameUsesItsOwnLimit() throws Exception {
    Config previous = Lizzie.config;
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field.get(null);
    Leelaz engine = (Leelaz) unsafe.allocateInstance(Leelaz.class);
    Lizzie.config = (Config) unsafe.allocateInstance(Config.class);
    try {
      for (boolean engineGameLimit : List.of(false, true)) {
        Lizzie.config.checkRandomVisits = engineGameLimit;
        Lizzie.config.percentsRandomVisits = 60;
        Lizzie.config.anaGameRandomPlayoutsDiff = 5;
        assertEquals(Set.of("best", "enough"), drawn(engine, true));
        Lizzie.config.anaGameRandomPlayoutsDiff = 0;
        assertEquals(Set.of("best", "enough", "few"), drawn(engine, true));
        assertEquals(
            engineGameLimit ? Set.of("best") : Set.of("best", "enough", "few"),
            drawn(engine, false));
      }
    } finally {
      Lizzie.config = previous;
    }
  }

  /** The moves drawn in so many tries that missing one of three has no real chance. */
  private static Set<String> drawn(Leelaz engine, boolean analysisGame) {
    Set<String> names = new TreeSet<>();
    for (int i = 0; i < 500; i++) {
      names.add(engine.randomBestmove(MOVES, 5, analysisGame).coordinate);
    }
    assertTrue(names.contains("best"), names.toString());
    return names;
  }

  private static List<String> names(List<MoveData> moves) {
    return moves.stream().map(move -> move.coordinate).toList();
  }

  private static MoveData move(String name, double winrate, int playouts) {
    MoveData move = new MoveData();
    move.coordinate = name;
    move.winrate = winrate;
    move.playouts = playouts;
    return move;
  }
}
