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

/** Stones that no move played are in the positions of a record, and nowhere else. */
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
        "(;SZ[5]AB[bb]AW[cc]PL[B])",
        "(;SZ[5]HA[2]AB[bb][dd];W[ca];B[ac];W[cc];B[ee];AE[bb];W[de])",
        "(;SZ[5]HA[2]AB[bb][dd];W[ca];B[ac];AE[bb]PL[B])",
        "(;SZ[5]HA[2]AB[bb][dd];W[ca];B[ac];W[cc];AW[bb];B[ee])"
      })
  void aGameOfTwoEnginesGoesOnWithTheStartStones(String record) throws Exception {
    try (var ignored = RulesLayerTestHarness.open(5)) {
      Lizzie.config.uiConfig = new JSONObject();
      load(record);
      Stone[] expected = Lizzie.board.getData().stones.clone();
      boolean blackToPlay = Lizzie.board.getData().blackToPlay;
      var bonus = ScoreTally.handicapBonus(RULES, handicapStones());

      ArrayList<Movelist> moves = movesOfTheNextMatch();
      Lizzie.board.clear(false);
      Lizzie.board.setlist(moves);

      assertArrayEquals(expected, Lizzie.board.getData().stones);
      assertEquals(blackToPlay, Lizzie.board.getData().blackToPlay);
      assertEquals(bonus, ScoreTally.handicapBonus(RULES, handicapStones()));
    }
  }

  /**
   * A new game goes on from the end of the record with these moves. Stones can be placed after the
   * first move too. A game keeps its moves, unless a later position lacks some of their stones.
   */
  @ParameterizedTest
  @CsvSource({
    "only moves, ;B[bb];W[dd];B[];W[cc], Bbb Wdd B Wcc",
    "a capture, ;B[ba];W[aa];B[ab];W[dd], Bba Waa Bab Wdd",
    "between moves, ;B[bb];W[dd];AB[aa][ba]AW[ee];B[cc], Bbb Wdd Bba Baa Wee Bcc",
    "twice, ;B[bb];AW[ee];W[dd];AB[aa];B[cc], Bbb Wee Wdd Baa Bcc",
    "last and White is next, ;B[bb];W[dd];AB[aa][ba]AW[ee]PL[W], Bbb Wdd Wee Bba Baa",
    "last and Black is next, ;B[bb];W[dd];AB[aa][ba]AW[ee]PL[B], Bbb Wdd Bba Baa Wee",
    "only black ones and Black is next, ;B[bb];W[dd];AB[aa]PL[B], Bbb Wdd Baa W",
    "where a stone was captured, ;B[ba];W[aa];B[ab];AW[ee];AB[aa];W[dd],"
        + " Bba Waa Bab Wee Baa Wdd",
    "with a move, ;B[bb];W[dd]AW[ee];B[cc], Bbb Wdd Wee Bcc",
    "a handicap after an empty position, ;AB[bb][dd];W[ca];B[ac], Bdd Bbb Wca Bac",
    "one white stone after the handicap, ;AB[bb][dd]AW[cc]PL[B], Wcc Bdd Bbb W",
    "one taken off, ;B[bb];W[dd];AE[bb];B[cc], Wdd Bcc",
    "one taken off at the end, ;B[bb];W[dd];B[cc];AE[bb]PL[B], Bcc Wdd",
    "all but one black one taken off, ;B[bb];W[dd];B[cc];W[ee];AE[bb]PL[W], Wee Wdd Bcc",
    "all taken off, ;B[bb];W[dd];AE[bb][dd];B[cc], Bcc",
    "one of the other colour, ;B[bb];W[dd];AW[bb];B[cc], Wbb Wdd Bcc",
    "one placed after one was taken off, ;B[bb];W[dd];AE[bb];B[cc];AB[aa];W[ee],"
        + " Wdd Bcc Baa Wee",
    "only another side to play, ;B[bb];W[dd];B[cc];PL[B], Bbb Wdd Bcc W"
  })
  void aNewGameGoesOnWithTheStonesThatWerePlaced(String placed, String record, String played)
      throws Exception {
    try (var ignored = RulesLayerTestHarness.open(5)) {
      Lizzie.config.uiConfig = new JSONObject();
      load("(;SZ[5]" + record + ")");
      Stone[] expected = Lizzie.board.getData().stones.clone();
      boolean blackToPlay = Lizzie.board.getHistory().isBlacksTurn();
      String match = inOrder(movesOfTheNextMatch());
      while (Lizzie.board.previousMove(false)) {}

      // As an opening of a match, which is read from the start of the record.
      ArrayList<Movelist> moves =
          Lizzie.board.movesOnEmptyBoard(Lizzie.board.getHistory().getEnd());
      Lizzie.board.clear(false);
      Lizzie.board.setlist(moves);

      assertEquals(played, inOrder(moves));
      assertEquals(played, match);
      assertArrayEquals(expected, Lizzie.board.getData().stones);
      assertEquals(blackToPlay, Lizzie.board.getHistory().isBlacksTurn());
    }
  }

  /** The screen shows the side of the next move, also if the other one passed in silence. */
  @ParameterizedTest
  @CsvSource({
    ";B[bb];B[dd], Bbb W",
    ";B[bb];W[cc];W[dd], Bbb Wcc B",
    ";B[bb];W[cc];B[dd], Bbb Wcc",
    ";B[bb];W[cc];AB[aa];B[dd], Bbb Wcc Baa W",
    ";B[bb];W[cc];AB[aa]AW[ee];W[dd], Bbb Wcc Baa Wee",
    ";W[dd], B"
  })
  void theSideOnTheScreenIsNextWhenAGameGoesOnBeforeTheLastMove(String record, String played)
      throws Exception {
    try (var ignored = RulesLayerTestHarness.open(5)) {
      Lizzie.config.uiConfig = new JSONObject();
      load("(;SZ[5]" + record + ")");
      Lizzie.board.previousMove(false);
      boolean blackToPlay = Lizzie.board.getHistory().isBlacksTurn();
      ArrayList<Movelist> moves = movesOfTheNextMatch();

      Lizzie.board.clear(false);
      Lizzie.board.setlist(moves);

      assertEquals(played, inOrder(moves));
      assertEquals(blackToPlay, Lizzie.board.getHistory().isBlacksTurn());
    }
  }

  private static ArrayList<Movelist> movesOfTheNextMatch() throws Exception {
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
    return moves;
  }

  /** The list starts at its end. A pass is only a colour. */
  private static String inOrder(List<Movelist> moves) {
    StringBuilder played = new StringBuilder();
    for (int index = moves.size() - 1; index >= 0; index--) {
      Movelist move = moves.get(index);
      played.append(move.isblack ? " B" : " W");
      if (!move.ispass) played.append((char) ('a' + move.x)).append((char) ('a' + move.y));
    }
    return played.toString().trim();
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
