package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.ScoreResult;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.ScoreTally;
import featurecat.lizzie.rules.Stone;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.regex.Pattern;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Whose rules say what the four handicap stones of a score are worth: those that the running engine
 * has confirmed, else those of the game, else those that an engine told while the game was on the
 * board. The engine is a real one whose answers the test writes.
 */
class ScoreRulesSourceTest {
  private static final String AGA =
      "{\"ko\":\"SITUATIONAL\",\"scoring\":\"AREA\",\"tax\":\"NONE\",\"suicide\":false,"
          + "\"hasButton\":false,\"whiteHandicapBonus\":\"N-1\",\"friendlyPassOk\":true}";
  private static final String CHINESE = AGA.replace("N-1", "N");

  private RulesLayerTestHarness env;
  private Leelaz engine;
  private ByteArrayOutputStream sent;
  private Window window;

  @BeforeEach
  void openBoard() throws Exception {
    env = RulesLayerTestHarness.open(9);
  }

  @AfterEach
  void closeBoard() throws Exception {
    Lizzie.frame.isInScoreMode = false;
    SwingUtilities.invokeAndWait(() -> {});
    env.close();
  }

  /** The engine had AGA rules before it was started again, and before the game was opened. */
  @ParameterizedTest
  @CsvSource({
    "confirms, Chinese, 3", "confirms, , 3", "confirms, House, 3",
    "refuses, Chinese, 4", "refuses, chinese-kgs, 4", "refuses, Japanese, 0", "refuses, bga, 3",
    "has not answered, Chinese, 4", "was not asked, Chinese, 4",
    "tells nothing, Chinese, 4", "tells garbage, Chinese, 4", "tells other fields, Chinese, 4",
    "is none, Chinese, 4", "is none, Japanese, 0"
  })
  void aScoreTakesTheRulesOfTheRunningEngineElseThoseOfTheGame(
      String engineDoes, String recorded, int bonus) throws Exception {
    engineThat(engineDoes);
    open(record(recorded));

    assertEquals(bonus, count().handicapBonus());
  }

  @ParameterizedTest
  @CsvSource({
    "refuses, , true", "refuses, '', true", "refuses, House, true", "refuses, Chinese, false",
    "has not answered, , true", "was not asked, , true", "tells nothing, , true",
    "tells garbage, , true", "tells other fields, , true", "is none, , true",
    "is none, Japanese, false", "confirms, , false"
  })
  void aScoreWithoutAnyKnownRulesSaysSo(String engineDoes, String recorded, boolean lacks)
      throws Exception {
    engineThat(engineDoes);
    open(record(recorded));

    ScoreTally area = count();
    assertEquals(lacks, area.lacksHandicapBonus());
    if (lacks) assertEquals(0, area.handicapBonus());

    // The territory has no such points, and a game without handicap stones has none either.
    Lizzie.config.useTerritoryInScore = true;
    assertFalse(count().lacksHandicapBonus());
    Lizzie.config.useTerritoryInScore = false;
    open("(;SZ[9]AB[cc]AW[gg];B[ee])");
    assertFalse(count().lacksHandicapBonus());
  }

  /** The result on display takes the rules as soon as the engine tells them. */
  @Test
  void aShownScoreFollowsTheAnswerOfTheEngine() throws Exception {
    engineThat("has not answered");
    open(record(null));
    assertEquals(0, count().handicapBonus());

    answer("=", AGA);
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(3, window.shown().handicapBonus());
  }

  @Test
  void aClosedScoreWindowStaysClosedWhenTheEngineAnswers() throws Exception {
    engineThat("has not answered");
    open(record(null));
    count();
    window.visible = false;

    answer("=", AGA);
    SwingUtilities.invokeAndWait(() -> {});

    assertFalse(window.visible);
    assertEquals(0, window.shown().handicapBonus());
  }

  /** Control: what the user has seen does not change because the engine starts again. */
  @Test
  void aShownScoreKeepsTheRulesThatItsEngineConfirmed() throws Exception {
    open(record("Chinese"));
    engineThat("confirms");
    assertEquals(3, count().handicapBonus());

    newProcess();
    ask();
    answer("?", "unknown command");
    SwingUtilities.invokeAndWait(Lizzie.board::showGroupResult);

    assertEquals(3, window.shown().handicapBonus());
  }

  /** The engine answers and is started again before the event thread gets to the result. */
  @ParameterizedTest
  @CsvSource({"true", "false"})
  void rulesThatWereToldRightBeforeARestartAreNotLost(boolean restarts) throws Exception {
    engineThat("has not answered");
    open(record("Japanese"));
    assertEquals(0, count().handicapBonus());

    SwingUtilities.invokeAndWait(
        () -> {
          try {
            answer("=", CHINESE);
            if (restarts) newProcess();
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        });
    SwingUtilities.invokeAndWait(Lizzie.board::showGroupResult);

    assertEquals(4, window.shown().handicapBonus());
  }

  /** Another game takes the board, and its engine is gone, while the score waits for the board. */
  @ParameterizedTest
  @CsvSource({"true", "false"})
  void aScoreThatWaitsForTheBoardDoesNotBringTheRulesOfTheGameBefore(boolean waits)
      throws Exception {
    engineThat("confirms");
    open(record("AGA"));
    Thread[] events = new Thread[1];
    SwingUtilities.invokeAndWait(() -> events[0] = Thread.currentThread());
    ScoreTally shown;
    if (waits) {
      window = RulesLayerTestHarness.allocate(Window.class);
      synchronized (Lizzie.board) {
        SwingUtilities.invokeLater(this::score);
        awaitWaiting(events[0], "countPoints");
        takeTheBoardWithoutAnEngine();
      }
      SwingUtilities.invokeAndWait(() -> {});
      shown = window.shown();
    } else {
      takeTheBoardWithoutAnEngine();
      shown = count();
    }

    assertEquals(0, shown.handicapBonus());
    assertFalse(shown.lacksHandicapBonus());
  }

  private static void takeTheBoardWithoutAnEngine() throws Exception {
    Lizzie.setPrimaryEngine(new Leelaz(""));
    open(record("Japanese"));
  }

  private static void awaitWaiting(Thread thread, String method) {
    long end = System.nanoTime() + 10_000_000_000L;
    while (thread.getState() != Thread.State.BLOCKED
        || List.of(thread.getStackTrace()).stream()
            .noneMatch(call -> call.getMethodName().equals(method))) {
      assertTrue(System.nanoTime() < end, method + " must wait for the board");
      Thread.onSpinWait();
    }
  }

  /** The record names no rules, as that of any game played here. The engine told them during it. */
  @ParameterizedTest
  @CsvSource({
    "before, is gone, 3", "during, is gone, 3", "before, is started again, 3",
    "during, is started again, 3", "during, refuses, 3", "during, tells other fields, 3",
    "never, is gone, -1", "of the game before, is gone, -1", "of the game before, refuses, -1"
  })
  void aGameKeepsTheRulesThatItWasPlayedWith(String told, String engine, int bonus)
      throws Exception {
    switch (told) {
      case "before" -> {
        engineThat("confirms");
        open(record(null));
      }
      case "during" -> {
        open(record(null));
        engineThat("confirms");
      }
      case "never" -> open(record(null));
      default -> {
        open(record(null));
        engineThat("confirms");
        newProcess();
        open(record(null));
      }
    }
    leaves(engine);

    assertCounts(bonus);
    assertFalse(SGFParser.saveToString(false).contains("RU["));
  }

  private void leaves(String how) throws Exception {
    if (how.equals("is gone")) {
      Lizzie.setPrimaryEngine(new Leelaz(""));
      return;
    }
    newProcess();
    if (how.equals("is started again")) return;
    ask();
    if (how.equals("refuses")) answer("?", "unknown command");
    else answer("=", "{\"ko\":\"SIMPLE\",\"scoring\":\"AREA\"}");
  }

  /** An engine told AGA rules during the game, or none did. The record is asked first. */
  @ParameterizedTest
  @CsvSource({
    "Chinese, true, 4", "Chinese, false, 4", ", true, 3", ", false, -1", "'', true, 3",
    "'', false, -1", "House, true, -1", "House, false, -1",
    "koSITUATIONALscoreAREAtaxNONEsui0button1whbN-1fpok1, true, -1",
    "koSITUATIONALscoreAREAtaxNONEsui0button1whbN-1fpok1, false, -1"
  })
  void whatAnEngineToldCountsOnlyInAGameThatNamesNoRules(
      String recorded, boolean told, int bonus) throws Exception {
    open(record(recorded));
    if (told) engineThat("confirms");
    leaves("is gone");
    assertCounts(bonus);

    // A record that was read apart from the board has not published what it names.
    BoardHistoryList apart = SGFParser.parseSgf(record(recorded), false);
    apart.setHead(apart.getMainEnd());
    Lizzie.board.replaceOnlineHistory(apart, current -> true);
    assertCounts(bonus);
  }

  private void assertCounts(int bonus) throws Exception {
    ScoreTally tally = count();
    assertEquals(bonus < 0, tally.lacksHandicapBonus());
    assertEquals(Math.max(bonus, 0), tally.handicapBonus());
  }

  /** The other engine has confirmed its rules already, so no answer of it will come. */
  @ParameterizedTest
  @CsvSource({"true, 4", "false, 3"})
  void aShownScoreFollowsAChangeToAnEngineThatHasToldItsRules(boolean visible, int bonus)
      throws Exception {
    engineThat("confirms");
    open(record(null));
    assertEquals(3, count().handicapBonus());
    window.visible = visible;
    engine = new Leelaz("");
    newProcess();
    ask();
    answer("=", CHINESE);

    Lizzie.setPrimaryEngine(engine);
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(visible, window.visible);
    assertEquals(bonus, window.shown().handicapBonus());
  }

  /** What the record says comes before what an engine told while no score was on display. */
  @Test
  void theRulesOfTheRecordComeBeforeThoseThatAnEngineToldDuringTheGame() throws Exception {
    open(record("Chinese"));
    engineThat("confirms");
    leaves("is gone");

    assertEquals(4, count().handicapBonus());
  }

  /** The engine that comes was running already. It has confirmed other rules and is not asked. */
  @Test
  void aGameTakesTheRulesOfTheEngineThatItIsSwitchedTo() throws Exception {
    engineThat("confirms");
    Leelaz first = engine;
    engine = new Leelaz("");
    newProcess();
    ask();
    answer("=", CHINESE);
    open(record(null));
    assertEquals(3, count().handicapBonus());
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.isInScoreMode = false);

    Lizzie.setPrimaryEngine(engine);
    newProcess();
    engine = first;
    assertEquals(4, count().handicapBonus());
    // An engine that is not the primary one says nothing about this game.
    newProcess();
    ask();
    answer("=", AGA);
    Lizzie.setPrimaryEngine(new Leelaz(""));
    assertEquals(4, count().handicapBonus());
  }

  /** The record of the same game is replaced, or another game comes, after the engine is gone. */
  @ParameterizedTest
  @CsvSource({
    "flatten, 3", "return to a saved state, 3", "a newer online record, 3",
    "a longer online record, 3", "another online room, -1", "clear for a room, -1",
    "clear the board, -1", "open a file, -1"
  })
  void theRulesStayWithTheirGame(String change, int bonus) throws Exception {
    open(record(null));
    engineThat("confirms");
    var saved = Lizzie.board.captureGameState();
    leaves("is gone");
    BoardHistoryList record = SGFParser.parseSgf(record(null), true);
    record.setHead(record.getMainEnd());
    switch (change) {
      case "flatten" -> {
        // The position before the white stone, which would end the handicap stones.
        Lizzie.board.previousMove(false);
        Lizzie.board.flatten();
      }
      case "return to a saved state" -> Lizzie.board.restoreGameState(saved);
      case "a newer online record" -> Lizzie.board.replaceOnlineHistory(record, current -> true);
      case "a longer online record" ->
          Lizzie.board.syncOnlineHistory(
              SGFParser.parseSgf(record(null).replace(")", ";B[aa])"), true), current -> null);
      case "another online room" -> Lizzie.board.replaceOnlineHistory(record, current -> false);
      case "clear for a room", "clear the board" -> {
        if (change.equals("clear the board")) Lizzie.board.clear(false);
        else Lizzie.board.clearForOnline();
        for (int[] stone : new int[][] {{2, 2}, {6, 6}, {2, 6}, {6, 2}}) {
          Lizzie.board.place(stone[0], stone[1], Stone.BLACK);
        }
      }
      case "open a file" -> open(record(null));
      default -> throw new AssertionError(change);
    }

    assertCounts(bonus);
  }

  /** The names and values are those of Rules::parseRules in KataGo's cpp/game/rules.cpp. */
  @ParameterizedTest
  @CsvSource({
    "japanese, 0", "korean, 0", "chinese, 4", "chinese-ogs, 4", "chinese_kgs, 4",
    "stone-scoring, 0", "ancient-area, 0", "ancient-territory, 0", "aga-button, 3", "aga, 3",
    "bga, 3", "french, 3", "nz, 0", "new-zealand, 0", "tromp-taylor, 0", "goe, 0", "ing, 0"
  })
  void theNamedRulesGiveWhatTheyGiveInKataGo(String name, int bonus) throws Exception {
    open(record(name));
    engineThat("is none");

    ScoreTally tally = count();
    assertEquals(bonus, tally.handicapBonus());
    assertFalse(tally.lacksHandicapBonus());
  }

  private static String record(String rules) {
    return "(;SZ[9]HA[4]" + (rules == null ? "" : "RU[" + rules + "]")
        + "AB[cc][gg][cg][gc];W[ee])";
  }

  private static void open(String sgf) {
    assertTrue(SGFParser.loadFromString(sgf, false));
    while (Lizzie.board.nextMove(false)) {}
    BoardHistoryNode last = Lizzie.board.getHistory().getCurrentHistoryNode();
    assertEquals(1, last.getData().moveNumber);
  }

  private void engineThat(String does) throws Exception {
    if (does.equals("is none")) {
      Lizzie.setPrimaryEngine(new Leelaz(""));
      return;
    }
    engine = new Leelaz("");
    newProcess();
    Lizzie.setPrimaryEngine(engine);
    ask();
    answer("=", AGA);
    if (does.equals("confirms")) return;
    newProcess();
    if (does.equals("was not asked")) return;
    ask();
    switch (does) {
      case "has not answered" -> {}
      case "refuses" -> answer("?", "unknown command");
      case "tells nothing" -> answer("=", "");
      case "tells garbage" -> answer("=", "{oops");
      case "tells other fields" -> answer("=", "{\"ko\":\"SIMPLE\",\"scoring\":\"AREA\"}");
      default -> throw new AssertionError(does);
    }
  }

  /** A process that has told its commands, as at a start. */
  private void newProcess() throws Exception {
    sent = new ByteArrayOutputStream();
    engine.installFreshCommandOutputForTest(sent);
    engine.started = true;
    engine.isLoaded = true;
    engine.isKatago = true;
    engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules"));
    var ready = Leelaz.class.getDeclaredField("endGetCommandList");
    ready.setAccessible(true);
    ready.setBoolean(engine, true);
  }

  private void ask() {
    engine.queryEngineRules();
  }

  private void answer(String sign, String text) throws Exception {
    var asked = Pattern.compile("(\\d+) kata-get-rules").matcher(sent.toString());
    assertTrue(asked.find(), sent.toString());
    engine.dispatchReaderLineForTest(sign + asked.group(1) + " " + text);
  }

  private ScoreTally count() throws Exception {
    window = RulesLayerTestHarness.allocate(Window.class);
    SwingUtilities.invokeAndWait(this::score);
    assertTrue(window.visible);
    return window.shown();
  }

  private void score() {
    assertTrue(Lizzie.board.countPoints());
    Lizzie.board.boardGroupInfo.scoreResult = window;
    Lizzie.board.showGroupResult();
  }

  private static final class Window extends ScoreResult {
    private boolean visible;

    private Window() {
      super(null);
    }

    @Override
    protected void draw(ScoreTally tally) {}

    @Override
    public boolean isVisible() {
      return visible;
    }

    @Override
    public void setVisible(boolean shows) {
      visible = shows;
    }
  }
}
