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
