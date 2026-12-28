package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.ScoreResult;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.ScoreTally;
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
 * has confirmed, else those of the game. The engine is a real one whose answers the test writes.
 */
class ScoreRulesSourceTest {
  private static final String AGA =
      "{\"ko\":\"SITUATIONAL\",\"scoring\":\"AREA\",\"tax\":\"NONE\",\"suicide\":false,"
          + "\"hasButton\":false,\"whiteHandicapBonus\":\"N-1\",\"friendlyPassOk\":true}";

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

  /** The engine that ran before, or the same one before it was started again, had AGA rules. */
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
    open(record(recorded));
    engineThat(engineDoes);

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
    open(record(recorded));
    engineThat(engineDoes);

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
    open(record(null));
    engineThat("has not answered");
    assertEquals(0, count().handicapBonus());

    answer("=", AGA);
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(3, window.shown().handicapBonus());
  }

  @Test
  void aClosedScoreWindowStaysClosedWhenTheEngineAnswers() throws Exception {
    open(record(null));
    engineThat("has not answered");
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
    SwingUtilities.invokeAndWait(
        () -> {
          assertTrue(Lizzie.board.countPoints());
          Lizzie.board.boardGroupInfo.scoreResult = window;
          Lizzie.board.showGroupResult();
        });
    assertTrue(window.visible);
    return window.shown();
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
