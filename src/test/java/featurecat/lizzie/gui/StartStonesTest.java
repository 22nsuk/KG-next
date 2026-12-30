package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.KataGoRules;
import featurecat.lizzie.enginegame.EngineGameMove;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.Movelist;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.ScoreTally;
import featurecat.lizzie.rules.Stone;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.swing.JCheckBox;
import javax.swing.JTextField;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The stones before the first move are in the first position of a record, and nowhere else. */
class StartStonesTest {
  private static final KataGoRules RULES =
      KataGoRules.parse("= {\"whiteHandicapBonus\":\"N\"}").orElseThrow();

  /** KataGo gives White points for the same stones: none after a white one, and none for one. */
  @ParameterizedTest
  @CsvSource({
    "(;SZ[5]HA[2]AB[bb][dd];W[ca];B[ac]), 2",
    "(;SZ[5]AB[bb][dd];W[ca];B[ac]), 2",
    "(;SZ[5]AB[bb];B[dd];W[ca]), 2",
    "(;SZ[5]HA[2];B[bb];B[dd];W[ca]), 2",
    "(;SZ[5]HA[3]AB[bb][dd];W[ca]), 2",
    "(;SZ[5]HA[2];B[bb];W[ca]), 1",
    "(;SZ[5]AB[bb][dd]AW[cc];B[ca]), 0",
    "(;SZ[5]AB[bb][dd]AW[cc];W[ca]), 0",
    "(;SZ[5];B[bb];W[ca]), 1"
  })
  void theHandicapIsWhatTheRecordShows(String record, int handicap) throws Exception {
    try (var ignored = RulesLayerTestHarness.open(5)) {
      load(record);

      assertEquals(handicap, handicapStones());
    }
  }

  @Test
  void aStartStoneThatTheUserErasesIsNoHandicapOfTheRecord() throws Exception {
    try (var ignored = RulesLayerTestHarness.open(5)) {
      load("(;SZ[5]HA[2]AB[bb][dd];W[ca])");

      Lizzie.board.editMove(new int[] {3, 3}, false, true);

      assertEquals(1, handicapStones());
    }
  }

  /** The user moves the black stone at B4 of a five-line board one line up. */
  @ParameterizedTest
  @CsvSource({
    "(;SZ[5]HA[2]AB[bb][dd]), (;SZ[5]AB[ba][dd]PL[W])",
    "(;SZ[5]HA[2]AB[bb][dd];W[ca];B[ac]), (;SZ[5]AB[ba][dd];W[ca];B[ac])",
    "(;SZ[5]AB[bb][dd]AW[cc]PL[W];W[ca]), (;SZ[5]AB[ba][dd]AW[cc]PL[W];W[ca])"
  })
  void theOtherStonesStayWhenTheUserMovesAStartStone(String record, String moved) throws Exception {
    try (var ignored = RulesLayerTestHarness.open(5)) {
      load(moved);
      Stone[] expected = Lizzie.board.getData().stones.clone();
      boolean blackToPlay = Lizzie.board.getData().blackToPlay;
      Field start = LizzieFrame.class.getDeclaredField("startcoords");
      start.setAccessible(true);
      start.set(Lizzie.frame, new int[] {1, 1});
      load(record);

      Lizzie.frame.DraggedReleased(
          1, 0, new PointRenderer(), Stone.BLACK, true, new int[] {1, 1});

      while (Lizzie.board.nextMove(false)) {}
      assertArrayEquals(expected, Lizzie.board.getData().stones);
      assertEquals(blackToPlay, Lizzie.board.getData().blackToPlay);
    }
  }

  /** The moves of a stone are silent, but not what comes after them. */
  @ParameterizedTest
  @CsvSource({
    "onto a stone, true", "onto a stone, false", "to an empty point, true",
    "to an empty point, false", "nowhere, true"
  })
  void theSoundStaysAsItWasWhenTheUserDragsAStone(String where, boolean sound) throws Exception {
    try (var ignored = RulesLayerTestHarness.open(5)) {
      load("(;SZ[5]AB[bb][dd];W[ca];B[ac])");
      Lizzie.config.playSound = sound;
      Field start = LizzieFrame.class.getDeclaredField("startcoords");
      start.setAccessible(true);
      start.set(Lizzie.frame, new int[] {1, 1});
      int[] to =
          switch (where) {
            case "onto a stone" -> new int[] {3, 3};
            case "to an empty point" -> new int[] {1, 0};
            default -> new int[] {1, 1};
          };

      Lizzie.frame.DraggedReleased(
          to[0], to[1], new PointRenderer(), Stone.BLACK, true, new int[] {1, 1});

      assertEquals(sound, Lizzie.config.playSound);
      int moved = where.equals("to an empty point") ? 0 : 1;
      assertEquals(Stone.BLACK, Lizzie.board.getstonestat(new int[] {1, moved}));
      assertEquals(Stone.BLACK, Lizzie.board.getstonestat(new int[] {3, 3}));
    }
  }

  /** The next player and the handicap come from the order of the stones. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(;SZ[5]HA[2]AB[bb][dd];W[ca];B[ac])",
        "(;SZ[5]HA[2]AB[bb][dd]PL[W])",
        "(;SZ[5]AB[bb][dd]AW[cc];W[ca])",
        "(;SZ[5]AB[bb][dd]AW[cc][ca]PL[W])",
        "(;SZ[5]AB[bb][dd]AW[cc][ca]PL[B])",
        "(;SZ[5]AB[bb]AW[cc]PL[B])"
      })
  void aGameOfTwoEnginesGoesOnWithTheStartStones(String record) throws Exception {
    try (var ignored = RulesLayerTestHarness.open(5)) {
      Lizzie.config.uiConfig = new JSONObject();
      load(record);
      Stone[] expected = Lizzie.board.getData().stones.clone();
      boolean blackToPlay = Lizzie.board.getData().blackToPlay;
      var bonus = ScoreTally.handicapBonus(RULES, handicapStones());

      ArrayList<Movelist> moves = new ArrayList<>();
      for (EngineGameMove move :
          EngineGameBatchSpecCapture.fromToolbar(continuingToolbar(), List.of()).continueMoves()) {
        Movelist listed = new Movelist();
        listed.x = move.x();
        listed.y = move.y();
        listed.isblack = move.black();
        listed.ispass = move.pass();
        moves.add(listed);
      }
      Lizzie.board.clear(false);
      Lizzie.board.setlist(moves);

      assertArrayEquals(expected, Lizzie.board.getData().stones);
      assertEquals(blackToPlay, Lizzie.board.getData().blackToPlay);
      assertEquals(bonus, ScoreTally.handicapBonus(RULES, handicapStones()));
    }
  }

  private static int handicapStones() {
    return Lizzie.board.countHandicapStones(Lizzie.board.getHistory().getCurrentHistoryNode());
  }

  private static void load(String record) {
    assertTrue(SGFParser.loadFromString(record, false));
    while (Lizzie.board.nextMove(false)) {}
  }

  private static BottomToolbar continuingToolbar() throws Exception {
    BottomToolbar toolbar = RulesLayerTestHarness.allocate(BottomToolbar.class);
    for (Field field : BottomToolbar.class.getDeclaredFields()) {
      if (!field.getName().contains("enginePk")) continue;
      field.setAccessible(true);
      if (field.getType() == JCheckBox.class) field.set(toolbar, new JCheckBox());
      if (field.getType() == JTextField.class) field.set(toolbar, new JTextField());
    }
    toolbar.chkenginePkContinue.setSelected(true);
    return toolbar;
  }

  /** The screen has one pixel for each point. */
  private static final class PointRenderer extends BoardRenderer {
    PointRenderer() {
      super(false);
    }

    @Override
    public Optional<int[]> convertScreenToCoordinates(int x, int y) {
      return Optional.of(new int[] {x, y});
    }

    @Override
    public void removedrawmovestone() {}
  }
}
