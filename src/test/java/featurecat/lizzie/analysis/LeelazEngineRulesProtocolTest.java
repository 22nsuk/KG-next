package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.TestTempFolders;
import featurecat.lizzie.enginegame.EngineGamePlans;
import featurecat.lizzie.enginegame.MatchRulesTexts;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.rules.Board;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import javax.swing.AbstractButton;
import javax.swing.SwingUtilities;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class LeelazEngineRulesProtocolTest {
  private static final String CHINESE =
      "{\"ko\":\"SIMPLE\",\"scoring\":\"AREA\",\"tax\":\"NONE\",\"suicide\":false,"
          + "\"hasButton\":false,\"whiteHandicapBonus\":\"N\",\"friendlyPassOk\":true}";
  private static final String POSITIONAL_CHINESE =
      "{\"ko\":\"POSITIONAL\",\"scoring\":\"AREA\",\"tax\":\"NONE\",\"suicide\":false,"
          + "\"hasButton\":false,\"whiteHandicapBonus\":\"N\",\"friendlyPassOk\":true}";
  // Actual kata-get-rules payload after japanese/korean on the installed KataGo v1.18.2.
  private static final String JAPANESE_READBACK =
      "{\"friendlyPassOk\":false,\"hasButton\":false,\"ko\":\"SIMPLE\","
          + "\"scoring\":\"TERRITORY\",\"suicide\":false,\"tax\":\"SEKI\","
          + "\"whiteHandicapBonus\":\"0\"}";

  @Test
  void parameterReadbackPublishesTheCompletePairRegardlessOfRulesResponseOrder() throws Exception {
    for (String order : List.of("RPW", "PRW", "PWR", "WPR", "WRP", "RWP")) {
      try (Fixture fixture = Fixture.ordinary()) {
        Menu toolbar = fixture.installParameterToolbar();
        fixture.engine.queryEngineRules();
        fixture.engine.readKataParameters(TimeUnit.MINUTES.toMillis(1));
        for (char response : order.toCharArray()) {
          String command = response == 'R' ? "kata-get-rules"
              : "kata-get-param " + (response == 'P' ? "playoutDoublingAdvantage" : "analysisWideRootNoise");
          String value = response == 'R' ? CHINESE : response == 'P' ? "1.75" : "0.35";
          fixture.engine.dispatchReaderLineForTest(
              "=" + commandIdFor(fixture.output.toString(), command) + " " + value);
        }
        SwingUtilities.invokeAndWait(() -> {
          assertEquals("1.75", toolbar.txtGfPDA.getText(), order);
          assertEquals("0.35", toolbar.txtWRN.getText(), order);
        });
        assertEquals(1.75, fixture.engine.pda);
        assertEquals(0.35, fixture.engine.wrn);
        assertTrue(fixture.engine.engineRulesResult().isConfirmed());
        assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
      }
    }
  }

  @Test
  void rejectedOrInvalidParameterDoesNotPublishAPartialPair() throws Exception {
    for (String response : List.of("?%d unsupported", "=%d malformed", "=%d NaN")) {
      try (Fixture fixture = Fixture.controlledParameters()) {
        Menu toolbar = fixture.installParameterToolbar();
        fixture.engine.readKataParameters(30_000);
        fixture.reply("kata-get-param playoutDoublingAdvantage", "1.75");
        int wrnId = commandIdFor(fixture.output.toString(), "kata-get-param analysisWideRootNoise");
        fixture.engine.dispatchReaderLineForTest(String.format(response, wrnId));
        fixture.reply("kata-get-rules", CHINESE);
        assertParameterToolbar(toolbar, "", "");
        assertTrue(fixture.engine.engineRulesResult().isConfirmed());
      }
    }
  }

  @Test
  void failedRulesQueryDoesNotBlockZeroParameterReadback() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installParameterToolbar();
      fixture.engine.readKataParameters(30_000);
      int rulesId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      fixture.engine.dispatchReaderLineForTest("?" + rulesId + " unsupported rules");
      fixture.reply("kata-get-param analysisWideRootNoise", "0");
      assertParameterToolbar(toolbar, "", "");
      fixture.reply("kata-get-param playoutDoublingAdvantage", "0");
      assertParameterToolbar(toolbar, "0", "0");
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, fixture.engine.engineRulesResult().status());
    }
  }

  @Test
  void expiredReadCannotPublishLateParametersOrCancelItsSuccessor() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installParameterToolbar();
      ControlledParameterLeelaz engine = (ControlledParameterLeelaz) fixture.engine;
      engine.readKataParameters(30_000);
      int oldWrnId = commandIdFor(fixture.output.toString(), "kata-get-param analysisWideRootNoise");
      Runnable oldTimeout = engine.timeout;
      fixture.reply("kata-get-param playoutDoublingAdvantage", "1.75");
      fixture.reply("kata-get-rules", CHINESE);
      oldTimeout.run();
      engine.dispatchReaderLineForTest("=" + oldWrnId + " 0.35");
      assertParameterToolbar(toolbar, "", "");

      engine.readKataParameters(30_000);
      fixture.reply("kata-get-param analysisWideRootNoise", "0.25");
      oldTimeout.run();
      fixture.reply("kata-get-param playoutDoublingAdvantage", "2");
      assertParameterToolbar(toolbar, "2", "0.25");
      assertEquals(2, engine.pda);
      assertEquals(0.25, engine.wrn);
    }
  }

  @Test
  void newReadDoesNotCombineOldResponsesWithItsOwnPair() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installParameterToolbar();
      fixture.engine.readKataParameters(30_000);
      int oldPdaId = commandIdFor(fixture.output.toString(), "kata-get-param playoutDoublingAdvantage");
      int oldWrnId = commandIdFor(fixture.output.toString(), "kata-get-param analysisWideRootNoise");
      fixture.engine.readKataParameters(30_000);
      fixture.engine.dispatchReaderLineForTest("=" + oldPdaId + " 8");
      fixture.reply("kata-get-param analysisWideRootNoise", "0.25");
      fixture.engine.dispatchReaderLineForTest("=" + oldWrnId + " 0.9");
      assertParameterToolbar(toolbar, "", "");
      fixture.reply("kata-get-param playoutDoublingAdvantage", "2");
      assertParameterToolbar(toolbar, "2", "0.25");
    }
  }

  @Test
  void editMadeDuringTheReadIsShownOnceTheEngineConfirmsIt() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installParameterToolbar();
      fixture.engine.readKataParameters(30_000);
      assertTrue(fixture.engine.trySetAnalysisWideRootNoise("0.7"));
      fixture.reply("kata-get-param playoutDoublingAdvantage", "0");
      fixture.reply("kata-get-param analysisWideRootNoise", "0.3");
      assertParameterToolbar(toolbar, "", "");
      fixture.reply("kata-get-rules", CHINESE);
      fixture.engine.processCommandResponseLineForTest("="); // Edits are sent without a command id.
      SwingUtilities.invokeAndWait(() -> {});
      assertParameterToolbar(toolbar, "0", "0.7");
      assertEquals("0.7", Lizzie.config.txtKataEngineWRN);
    }
  }

  /** The game dialog can bring a slow engine to the front and start before its first answers. */
  @ParameterizedTest
  @CsvSource({"false", "true"})
  void gameStartedDuringTheFirstReadBringsBackTheEnginesOwnBreadth(boolean stoppedBeforeTheAnswers)
      throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine front = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      front.readAndAnswer();
      assertParameterToolbar(toolbar, "0", "0.5");
      AnsweringEngine slow = new AnsweringEngine(fixture.secondEngine(), fixture.secondOutput, 0.3);
      slow.leelaz.readKataParameters(30_000);
      Lizzie.setPrimaryEngine(slow.leelaz);
      Lizzie.frame.clearWRNforGame();
      if (!stoppedBeforeTheAnswers) {
        slow.answer();
        assertEquals(0, slow.wrn, "off during the game");
      }
      Lizzie.frame.restoreWRN();
      slow.answer();
      assertEquals(0.3, slow.wrn);
      assertEquals(0.3, slow.leelaz.confirmedAnalysisWideRootNoise());
      assertParameterToolbar(toolbar, "0", "0.3");
      assertTrue(Lizzie.config.chkKataEngineWRN);
      assertEquals("0.3", Lizzie.config.txtKataEngineWRN);
      assertEquals(0.5, front.wrn);
      slow.leelaz.cancelParameterRead();
    }
  }

  @Test
  void engineThatStaysInFrontAfterAFailedSwitchToAGameIsShownAgain() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine front = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      front.readAndAnswer();
      AnsweringEngine silent =
          new AnsweringEngine(fixture.secondEngine(), fixture.secondOutput, 0.3);
      Lizzie.setPrimaryEngine(silent.leelaz);
      Lizzie.frame.clearWRNforGame();
      Lizzie.frame.restoreWRN();
      Lizzie.setPrimaryEngine(front.leelaz);
      Menu.requestBreadthAdmissionRefresh();
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(0.5, front.wrn);
      assertTrue(Lizzie.config.chkKataEngineWRN);
      assertParameterToolbar(toolbar, "0", "0.5");
    }
  }

  @Test
  void engineThatLeftTheForegroundDuringTheGameGetsItsBreadthBack() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine first = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      first.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      first.answer();
      assertEquals(0, first.wrn);
      AnsweringEngine next = new AnsweringEngine(fixture.secondEngine(), fixture.secondOutput, 0.3);
      Lizzie.setPrimaryEngine(next.leelaz);
      next.readAndAnswer();
      Lizzie.frame.restoreWRN();
      first.answer();
      next.answer();
      assertEquals(0.5, first.wrn);
      assertEquals(0.3, next.wrn);
      assertFalse(fixture.secondOutput.toString().contains("kata-set-param"));
      assertParameterToolbar(toolbar, "0", "0.3");
      next.leelaz.cancelParameterRead();
    }
  }

  @Test
  void everyComparedEngineGetsItsOwnBreadthBackAfterAGame() throws Exception {
    Leelaz previousSecond = Lizzie.leelaz2;
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine first = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      first.readAndAnswer();
      AnsweringEngine second =
          new AnsweringEngine(fixture.secondEngine(), fixture.secondOutput, 0.3);
      Lizzie.leelaz2 = second.leelaz;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Lizzie.frame.clearWRNforGame();
      first.answer();
      second.answer();
      assertEquals(0, first.wrn);
      assertEquals(0, second.wrn);
      Lizzie.frame.restoreWRN();
      first.answer();
      second.answer();
      assertEquals(0.5, first.wrn);
      assertEquals(0.3, second.wrn);
    } finally {
      Lizzie.leelaz2 = previousSecond;
    }
  }

  /** The panel leaves the console alone during the game, so its value has to be shown after it. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "kata-set-param analysisWideRootNoise 0.7",
        "kata-set-params {\"analysisWideRootNoise\":0.7}",
        "kata-set-params {\"analysis\\u0057ideRootNoise\":\"0.7\"}"
      })
  void breadthSetInTheConsoleDuringTheGameStaysAndIsShownAfterIt(String command) throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      assertTrue(engine.leelaz.sendRawConsoleCommand(command));
      engine.answer();
      assertEquals(0.7, engine.wrn);
      assertFalse(Lizzie.config.chkKataEngineWRN, "off during the game");
      Lizzie.frame.restoreWRN();
      engine.answer();
      assertEquals(0.7, engine.wrn);
      assertParameterToolbar(toolbar, "0", "0.7");
      assertTrue(Lizzie.config.chkKataEngineWRN);
    }
  }

  @Test
  void breadthSetWhileTheEarlierOneIsOnItsWayBackIsShown() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      Lizzie.frame.restoreWRN();
      engine.answerNext();
      assertTrue(fixture.output.toString().contains("kata-set-param analysisWideRootNoise 0.5"));
      assertTrue(engine.leelaz.sendRawConsoleCommand("kata-set-param analysisWideRootNoise 0.7"));
      engine.answer();
      assertEquals(0.7, engine.wrn);
      assertParameterToolbar(toolbar, "0", "0.7");
    }
  }

  @Test
  void breadthSetInTheConsoleOfTheEngineThatCameToTheFrontIsShownAfterTheGame()
      throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine first = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      first.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      first.answer();
      AnsweringEngine next = new AnsweringEngine(fixture.secondEngine(), fixture.secondOutput, 0.3);
      Lizzie.setPrimaryEngine(next.leelaz);
      next.readAndAnswer();
      assertTrue(next.leelaz.sendRawConsoleCommand("kata-set-param analysisWideRootNoise 0.7"));
      next.answer();
      Lizzie.frame.restoreWRN();
      first.answer();
      next.answer();
      assertEquals(0.5, first.wrn);
      assertEquals(0.7, next.wrn);
      assertParameterToolbar(toolbar, "0", "0.7");
      next.leelaz.cancelParameterRead();
    }
  }

  @Test
  void engineThatRefusesToTurnTheBreadthOffIsShownWithItAfterTheGame() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      engine.refusesWrites = true;
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      assertEquals(0.5, engine.leelaz.wrn);
      Lizzie.frame.restoreWRN();
      engine.answer();
      assertParameterToolbar(toolbar, "0", "0.5");
      assertTrue(Lizzie.config.chkKataEngineWRN);
    }
  }

  @Test
  void breadthTurnedOffInTheConsoleDuringTheGameIsShownAsOffAfterIt() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      assertTrue(engine.leelaz.trySetAnalysisWideRootNoise("0.7"));
      Lizzie.config.chkKataEngineWRN = true;
      SwingUtilities.invokeAndWait(() -> toolbar.setUseWrn(true, "0.7"));
      engine.answer();
      assertTrue(
          engine.leelaz.sendRawConsoleCommand("kata-set-param analysisWideRootNoise 0"));
      engine.answer();
      Lizzie.frame.restoreWRN();
      engine.answer();
      assertEquals(0, engine.wrn);
      Field checkbox = Menu.class.getDeclaredField("chkWRN");
      checkbox.setAccessible(true);
      assertFalse(((AbstractButton) checkbox.get(toolbar)).isSelected());
      assertFalse(Lizzie.config.chkKataEngineWRN);
    }
  }

  /** Without a value KataGo goes back to its own default, which only the engine can tell. */
  @Test
  void breadthResetInTheConsoleDuringTheGameIsAskedForAfterIt() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      assertTrue(engine.leelaz.sendRawConsoleCommand("kata-set-param analysisWideRootNoise"));
      engine.answer();
      Lizzie.frame.restoreWRN();
      engine.answer();
      assertEquals(AnsweringEngine.DEFAULT_WRN, engine.wrn);
      assertParameterToolbar(toolbar, "0", String.valueOf(AnsweringEngine.DEFAULT_WRN));
    }
  }

  /** The same command for the other parameter says nothing about the breadth. */
  @Test
  void otherParameterSetInTheConsoleDuringTheGameKeepsTheBreadthToBringBack() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      assertTrue(
          engine.leelaz.sendRawConsoleCommand("kata-set-params {\"playoutDoublingAdvantage\":1}"));
      engine.answer();
      Lizzie.frame.restoreWRN();
      engine.answer();
      assertEquals(0.5, engine.wrn);
    }
  }

  @ParameterizedTest
  @CsvSource({"true", "false"})
  void discardedBreadthDoesNotComeBackAfterALaterGame(boolean answered) throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      if (answered) engine.answer();
      else engine.answerNext(); // The command that turns it off is written now.
      Lizzie.frame.discardWRNRestoreSnapshot();
      engine.answer();
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      Lizzie.frame.restoreWRN();
      engine.answer();
      assertEquals(0, engine.wrn);
    }
  }

  @Test
  void gameAgainstAnotherKindOfEngineLeavesTheBreadthPanelAlone() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      fixture.engine.isKatago = false;
      String sent = fixture.output.toString();
      Lizzie.frame.clearWRNforGame();
      Lizzie.frame.restoreWRN();
      assertEquals(sent, fixture.output.toString());
      assertTrue(Lizzie.config.chkKataEngineWRN);
      assertParameterToolbar(toolbar, "0", "0.5");
    }
  }

  @Test
  void processStartedDuringTheGameKeepsItsStartupBreadth() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      ByteArrayOutputStream restarted = new ByteArrayOutputStream();
      fixture.engine.installFreshCommandOutputForTest(restarted);
      Lizzie.frame.restoreWRN();
      assertFalse(restarted.toString().contains("kata-set-param"), restarted.toString());
    }
  }

  /** What the user can send; {@code value} is null if the engine refuses it. */
  private enum BreadthChange {
    NUMBER("kata-set-param analysisWideRootNoise 0.7", 0.7),
    ANOTHER_NUMBER("kata-set-param analysisWideRootNoise 0.3", 0.3),
    ZERO("kata-set-param analysisWideRootNoise 0", 0.0),
    ONLY_THE_ENGINE_CAN_TELL("kata-set-params {\"analysisWideRootNoise\":0.9}", 0.9),
    REFUSED("kata-set-param analysisWideRootNoise wide", null);

    private final String command;
    private final Double value;

    BreadthChange(String command, Double value) {
      this.command = command;
      this.value = value;
    }
  }

  private enum RefusedQuestions {
    NONE,
    ALL,
    FIRST,
    EVERY_OTHER;

    private boolean refuses(int question) {
      return switch (this) {
        case NONE -> false;
        case ALL -> true;
        case FIRST -> question == 0;
        case EVERY_OTHER -> question % 2 == 1;
      };
    }
  }

  /**
   * One order of game starts, game ends, changes and analyses. The engine is silent after the events from
   * {@code silentFrom} up to {@code silentTo}; a negative start stands for one answer per event.
   */
  private record BreadthCase(
      List<Object> events,
      int silentFrom,
      int silentTo,
      RefusedQuestions refused,
      boolean readBeforeTheGames,
      boolean oneCommandAtATime) {
    private static final String START = "start";
    private static final String END = "end";
    private static final String ANALYZE = "analyze";

    /** Ends a game and goes on with it as an analysis game, for which the breadth stays on. */
    private static final String GO_ON = "go on";

    private static List<BreadthCase> all(int games) {
      List<List<Object>> orders = new ArrayList<>();
      List<List<Object>> withAnalysis = new ArrayList<>();
      List<Object> onlyGames = new ArrayList<>();
      for (int game = 0; game < games; game++) onlyGames.addAll(List.of(START, END));
      orders.add(onlyGames);
      addWithAnalysis(onlyGames, withAnalysis);
      for (int first = 0; first <= onlyGames.size(); first++) {
        for (BreadthChange change : BreadthChange.values()) {
          List<Object> one = new ArrayList<>(onlyGames);
          one.add(first, change);
          orders.add(one);
          addWithAnalysis(one, withAnalysis);
          for (int second = first + 1; second <= one.size(); second++) {
            for (BreadthChange next : BreadthChange.values()) {
              List<Object> two = new ArrayList<>(one);
              two.add(second, next);
              orders.add(two);
            }
          }
        }
      }
      orders.addAll(withAnalysis);
      List<BreadthCase> cases = new ArrayList<>();
      for (List<Object> order : orders) {
        for (int from = -1; from <= order.size(); from++) {
          for (int to = from <= 0 ? 0 : from + 1; to <= order.size(); to++) {
            if (from < 0 && to > 0) break;
            for (RefusedQuestions refused : RefusedQuestions.values()) {
              for (int option = 0; option < 4; option++) {
                cases.add(
                    new BreadthCase(
                        order, from, to, refused, (option & 1) == 0, (option & 2) == 0));
              }
            }
          }
        }
      }
      return cases;
    }

    private static void addWithAnalysis(List<Object> order, List<List<Object>> orders) {
      for (int place = 0; place <= order.size(); place++) {
        for (String analysis : List.of(ANALYZE, GO_ON)) {
          List<Object> more = new ArrayList<>(order);
          more.add(place, analysis);
          orders.add(more);
        }
      }
    }

    private void run() throws Exception {
      try (Fixture fixture = Fixture.controlledParameters()) {
        Menu toolbar = fixture.installAnalysisGame();
        Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
        AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
        if (readBeforeTheGames) engine.readAndAnswer();
        engine.refusedQuestions = refused;
        engine.questions = 0;
        fixture.engine.requireResponseBeforeSend = oneCommandAtATime;
        double own = 0.5;
        boolean told = readBeforeTheGames;
        boolean changedInTheGame = false;
        boolean off = false;
        boolean showsTheEnd = false;
        for (int event = 0; event < events.size(); event++) {
          Object next = events.get(event);
          if (next == START) {
            changedInTheGame = false;
            off = true;
            showsTheEnd = false;
            Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
            Lizzie.frame.clearWRNforGame();
          } else if (next == END) {
            showsTheEnd |= off;
            off = false;
            Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
            Lizzie.frame.restoreWRN();
          } else if (next == ANALYZE) {
            engine.leelaz.ponder();
          } else if (next == GO_ON) {
            showsTheEnd |= off;
            off = false;
            Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
            Lizzie.frame.restoreWRN();
            Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
            engine.leelaz.ponder();
          } else {
            BreadthChange change = (BreadthChange) next;
            showsTheEnd = false;
            assertTrue(engine.leelaz.sendRawConsoleCommand(change.command));
            if (change.value != null) {
              own = change.value;
              told = change != BreadthChange.ONLY_THE_ENGINE_CAN_TELL;
              changedInTheGame = true;
            }
          }
          if (silentFrom < 0) {
            if (engine.hasQuestion()) engine.answerNext();
          } else if (event < silentFrom || event >= silentTo) {
            engine.answer();
            if (next == ANALYZE || next == GO_ON) assertTrue(engine.analyzes, "still analyzes");
            if (!off) {
              assertEquals(own, engine.wrn, "between games");
            } else if (changedInTheGame) {
              assertEquals(own, engine.wrn, "the user changed it in this game");
            } else if (refused == RefusedQuestions.NONE || told) {
              assertEquals(0, engine.wrn, "off in a game");
            } else if (refused == RefusedQuestions.ALL) {
              assertEquals(own, engine.wrn, "nobody could bring it back");
            }
          }
        }
        engine.answer();
        assertEquals(own, engine.wrn, "as if there had been no game");
        Object last = events.isEmpty() ? null : events.get(events.size() - 1);
        if (last == ANALYZE || last == GO_ON) assertTrue(engine.analyzes, "still analyzes");
        if (showsTheEnd && (refused == RefusedQuestions.NONE || told)) {
          assertEquals(own != 0, Lizzie.config.chkKataEngineWRN);
          if (own != 0) assertEquals(own, Double.parseDouble(toolbar.txtWRN.getText()));
        }
      }
    }
  }

  /**
   * After any games the engine has the last value that it accepted from the user, and an analysis
   * that was started last still runs. All orders of the games with up to two changes, or with one
   * change and one analysis, are combined with silences of the engine and refused questions; a part
   * of them runs here, and all with {@code -Dbreadth.cases.step=1}.
   */
  @ParameterizedTest
  @ValueSource(ints = {0, 1, 2, 3})
  void gamesLeaveTheBreadthAsIfThereHadBeenNone(int games) {
    List<BreadthCase> cases = BreadthCase.all(games);
    int step = Integer.getInteger("breadth.cases.step", List.of(7, 23, 101, 307).get(games));
    List<String> failures = new ArrayList<>();
    for (int index = 0; index < cases.size(); index += step) {
      try {
        cases.get(index).run();
      } catch (Exception | AssertionError failure) {
        failures.add(cases.get(index) + ": " + failure.getMessage());
      }
    }
    System.out.println(
        games + " games: every " + step + " of " + cases.size() + ", failed " + failures.size());
    assertTrue(
        failures.isEmpty(),
        () -> failures.size() + " failed, first "
            + String.join("\n", failures.subList(0, Math.min(5, failures.size()))));
  }

  /** The start runs in the background, so the game can be over before the second engine's turn. */
  @Test
  void gameThatEndsWhileItStillStartsLeavesTheSecondEngineAlone() throws Exception {
    Leelaz previousSecond = Lizzie.leelaz2;
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      HeldOutput output = new HeldOutput();
      fixture.engine.installFreshCommandOutputForTest(output);
      AnsweringEngine first = new AnsweringEngine(fixture.engine, output, 0.5);
      first.readAndAnswer();
      AnsweringEngine second =
          new AnsweringEngine(fixture.secondEngine(), fixture.secondOutput, 0.3);
      second.readAndAnswer();
      Lizzie.leelaz2 = second.leelaz;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      output.held = true;
      Thread start = new Thread(Lizzie.frame::clearWRNforGame);
      start.start();
      assertTrue(output.reached.await(10, TimeUnit.SECONDS));
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
            Lizzie.frame.restoreWRN();
          });
      output.release.countDown();
      start.join(10_000);
      assertFalse(start.isAlive());
      first.answer();
      second.answer();
      assertEquals(0.5, first.wrn);
      assertEquals(0.3, second.wrn);
      assertEquals(0.3, second.leelaz.confirmedAnalysisWideRootNoise());
    } finally {
      Lizzie.leelaz2 = previousSecond;
    }
  }

  @Test
  void analysisStartedRightAfterAGameGoesOnInBothEngines() throws Exception {
    Leelaz previousSecond = Lizzie.leelaz2;
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine first = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      AnsweringEngine second =
          new AnsweringEngine(fixture.secondEngine(), fixture.secondOutput, 0.3);
      Lizzie.leelaz2 = second.leelaz;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Lizzie.frame.clearWRNforGame();
      first.answer();
      second.answer();
      assertEquals(0, first.wrn);
      assertEquals(0, second.wrn);
      Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
      Lizzie.frame.restoreWRN();
      first.leelaz.ponder();
      first.answer();
      second.answer();
      assertEquals(0.5, first.wrn);
      assertEquals(0.3, second.wrn);
      assertTrue(first.analyzes);
      assertTrue(second.analyzes);
    } finally {
      Lizzie.leelaz2 = previousSecond;
    }
  }

  private static final class HeldOutput extends ByteArrayOutputStream {
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean held;

    @Override
    public void flush() throws IOException {
      if (!held) return;
      reached.countDown();
      try {
        if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("still held");
      } catch (InterruptedException interrupted) {
        throw new IOException(interrupted);
      }
    }
  }

  @Test
  void gameThatIsOverBeforeItsBackgroundStartLeavesTheBreadthAlone() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
      Lizzie.frame.restoreWRN();
      Lizzie.frame.clearWRNforGame();
      engine.answer();
      assertEquals(0.5, engine.wrn);
      assertTrue(Lizzie.config.chkKataEngineWRN);
    }
  }

  @Test
  void lateStartOfAnEarlierGameDoesNotTakeOverTheNextOne() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      engine.readAndAnswer();
      AnalysisGameBreadth earlier = new AnalysisGameBreadth(Stream.of(engine.leelaz));
      AnalysisGameBreadth next = new AnalysisGameBreadth(Stream.of(engine.leelaz));
      next.turnOff();
      earlier.end(null);
      earlier.turnOff();
      engine.answer();
      assertEquals(0, engine.wrn, "off in the next game");
      next.end(null);
      engine.answer();
      assertEquals(0.5, engine.wrn);
    }
  }

  /** The queue can move on in the moment between an answer and the note of what it says. */
  @Test
  void breadthGoesOffAlthoughTheAnswerIsStillBeingRead() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      Lizzie.frame.clearWRNforGame();
      Field process = Leelaz.class.getDeclaredField("readerStreamBinding");
      process.setAccessible(true);
      Thread reader = new Thread(engine::answerNext);
      synchronized (process.get(engine.leelaz)) {
        reader.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (reader.getState() != Thread.State.BLOCKED) {
          assertTrue(System.nanoTime() < deadline);
          Thread.sleep(1);
        }
        engine.leelaz.sendCommand("name");
      }
      reader.join(10_000);
      assertFalse(reader.isAlive());
      engine.answer();
      assertEquals(0, engine.wrn);
    }
  }

  /** Another command would stop an analysis that is already running. */
  @Test
  void breadthGoesOffAheadOfTheCommandsThatStartTheGame() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      fixture.installAnalysisGame();
      AnsweringEngine engine = new AnsweringEngine(fixture.engine, fixture.output, 0.5);
      Lizzie.frame.clearWRNforGame();
      engine.leelaz.sendCommand("name");
      assertEquals(1, engine.lines().length, "waits for the value to bring back");
      engine.answer();
      List<String> commands =
          Stream.of(engine.lines()).map(line -> line.replaceFirst("^\\d+ ", "")).toList();
      assertEquals(
          List.of(
              "kata-get-param analysisWideRootNoise",
              "kata-set-param analysisWideRootNoise 0",
              "name"),
          commands.subList(0, 3));
    }
  }

  /** KataGo's side of the two parameters: it answers in the order the commands were written. */
  private static final class AnsweringEngine {
    private static final double DEFAULT_WRN = 0.04;
    private final Leelaz leelaz;
    private final ByteArrayOutputStream output;
    private double wrn;
    private int answered;
    private boolean refusesReads;
    private boolean refusesWrites;
    private RefusedQuestions refusedQuestions = RefusedQuestions.NONE;
    private int questions;

    /** Any further command stops an analysis. */
    private boolean analyzes;

    private AnsweringEngine(Leelaz leelaz, ByteArrayOutputStream output, double wrn) {
      this.leelaz = leelaz;
      this.output = output;
      this.wrn = wrn;
    }

    private void readAndAnswer() throws Exception {
      leelaz.readKataParameters(30_000);
      answer();
    }

    /** Answers until nothing is left to send; another thread sends what the event thread queues. */
    private void answer() throws Exception {
      do {
        while (hasQuestion()) answerNext();
        SwingUtilities.invokeAndWait(() -> {});
        SwingUtilities.invokeAndWait(() -> {});
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!hasQuestion() && isSending()) {
          assertTrue(System.nanoTime() < deadline, "the queue is stuck");
          Thread.sleep(1);
        }
      } while (hasQuestion());
    }

    private boolean isSending() throws ReflectiveOperationException {
      Field scheduled = Leelaz.class.getDeclaredField("eventDispatchCommandScheduled");
      Field queued = Leelaz.class.getDeclaredField("cmdQueue");
      scheduled.setAccessible(true);
      queued.setAccessible(true);
      Collection<?> commands = (Collection<?>) queued.get(leelaz);
      synchronized (commands) {
        return !commands.isEmpty() || ((AtomicBoolean) scheduled.get(leelaz)).get();
      }
    }

    private boolean hasQuestion() {
      return answered < lines().length;
    }

    private void answerNext() {
      String line = lines()[answered++].trim();
      String id = line.replaceFirst("^(\\d*).*$", "$1");
      String[] words = line.substring(id.length()).trim().split(" ");
      analyzes = words[0].equals("kata-analyze");
      boolean breadth = words.length > 1 && words[1].equals("analysisWideRootNoise");
      boolean read = words[0].equals("kata-get-param");
      boolean refused = read ? refusesReads : refusesWrites;
      if (read && breadth && refusedQuestions.refuses(questions++)) refused = true;
      try {
        Double set = null;
        if (words[0].equals("kata-set-param") && breadth) {
          set = words.length == 2 ? DEFAULT_WRN : Double.valueOf(words[2]);
        } else if (words[0].equals("kata-set-params")) {
          JSONObject values = new JSONObject(words[1]);
          String name = "analysisWideRootNoise";
          if (values.has(name)) set = values.getDouble(name);
        }
        if (set != null && !refused) wrn = set;
      } catch (NumberFormatException | JSONException invalid) {
        refused = true;
      }
      String value =
          read ? (breadth ? String.valueOf(wrn) : "0")
              : words[0].equals("kata-get-rules") ? CHINESE : "";
      leelaz.processCommandResponseLineForTest(
          (refused ? "?" : "=") + id + " " + value);
    }

    /** The complete lines: a command reaches the output byte by byte. */
    private String[] lines() {
      String written = output.toString();
      return written.substring(0, written.lastIndexOf('\n') + 1).lines().toArray(String[]::new);
    }
  }

  @Test
  void readStartedBeforeTheEngineReachedTheForegroundIsShown() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installParameterToolbar();
      Leelaz replacement = fixture.secondEngine();
      replacement.readKataParameters(30_000);
      Lizzie.setPrimaryEngine(replacement);
      SwingUtilities.invokeAndWait(() -> {});
      assertParameterToolbar(toolbar, "", "");
      replacement.dispatchReaderLineForTest("=" + commandIdFor(fixture.secondOutput.toString(),
          "kata-get-param playoutDoublingAdvantage") + " 2");
      replacement.dispatchReaderLineForTest("=" + commandIdFor(fixture.secondOutput.toString(),
          "kata-get-param analysisWideRootNoise") + " 0.25");
      SwingUtilities.invokeAndWait(() -> {});
      assertParameterToolbar(toolbar, "2", "0.25");
      replacement.cancelParameterRead();
    }
  }

  @Test
  void cancelledReadCannotPublishQueuedToolbarUpdate() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installParameterToolbar();
      fixture.engine.readKataParameters(30_000);
      SwingUtilities.invokeAndWait(() -> {
        fixture.reply("kata-get-param playoutDoublingAdvantage", "1.75");
        fixture.reply("kata-get-param analysisWideRootNoise", "0.35");
        fixture.engine.cancelParameterRead();
      });
      assertParameterToolbar(toolbar, "", "");
      fixture.engine.readKataParameters(30_000);
      fixture.reply("kata-get-param playoutDoublingAdvantage", "0");
      fixture.reply("kata-get-param analysisWideRootNoise", "0");
      assertParameterToolbar(toolbar, "0", "0");
    }
  }

  @Test
  void readerReplacementCannotPublishQueuedToolbarUpdate() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installParameterToolbar();
      fixture.engine.readKataParameters(30_000);
      SwingUtilities.invokeAndWait(() -> {
        fixture.reply("kata-get-param playoutDoublingAdvantage", "1.75");
        fixture.reply("kata-get-param analysisWideRootNoise", "0.35");
        fixture.engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      });
      assertParameterToolbar(toolbar, "", "");
    }
  }

  @Test
  void foregroundReplacementRejectsOldPairBeforeEdtPublication() throws Exception {
    try (Fixture fixture = Fixture.controlledParameters()) {
      Menu toolbar = fixture.installParameterToolbar();
      Leelaz replacement = fixture.secondEngine();
      fixture.engine.readKataParameters(30_000);
      SwingUtilities.invokeAndWait(() -> {
        fixture.reply("kata-get-param playoutDoublingAdvantage", "1.75");
        fixture.reply("kata-get-param analysisWideRootNoise", "0.35");
        Lizzie.setPrimaryEngine(replacement);
      });
      assertParameterToolbar(toolbar, "", "");
      SwingUtilities.invokeAndWait(() -> {}); // The panel asks the new engine by itself.
      replacement.readKataParameters(30_000);
      replacement.dispatchReaderLineForTest("=" + commandIdFor(fixture.secondOutput.toString(),
          "kata-get-param playoutDoublingAdvantage") + " 2");
      replacement.dispatchReaderLineForTest("=" + commandIdFor(fixture.secondOutput.toString(),
          "kata-get-param analysisWideRootNoise") + " 0.25");
      assertParameterToolbar(toolbar, "2", "0.25");
      replacement.cancelParameterRead();
    }
  }

  private static void assertParameterToolbar(Menu toolbar, String pda, String wrn) throws Exception {
    SwingUtilities.invokeAndWait(() -> {
      if (pda.isEmpty()) assertEquals("", toolbar.txtGfPDA.getText());
      else assertEquals(Double.parseDouble(pda), Double.parseDouble(toolbar.txtGfPDA.getText()));
      if (wrn.isEmpty()) assertEquals("", toolbar.txtWRN.getText());
      else assertEquals(Double.parseDouble(wrn), Double.parseDouble(toolbar.txtWRN.getText()));
    });
  }

  @Test
  void successfulReadbackBecomesConfirmedActualRulesNotTheRequest() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.engine.applyEngineRules(KataGoRules.parse("chinese").orElseThrow());
      int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
      fixture.engine.dispatchReaderLineForTest("=" + setId);
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      fixture.engine.dispatchReaderLineForTest("=" + queryId + " " + POSITIONAL_CHINESE);

      EngineRulesResult result = fixture.engine.engineRulesResult();
      assertTrue(result.isConfirmed());
      assertEquals("POSITIONAL", result.observed().string("ko"));
      assertFalse(result.observed().semanticallyEquals(KataGoRules.parse("chinese").orElseThrow()));
      assertEquals(KataGoRules.Summary.CHINESE, fixture.engine.rulesSummary);
    }
  }

  @ParameterizedTest
  @CsvSource({
      "false, kata-set-rules japanese", "true, kata-set-rules japanese",
      "false, kata-set-rule ko POSITIONAL", "true, kata-set-rule ko POSITIONAL",
      "false, kgs-rules japanese", "true, kgs-rules japanese",
      "false, loadsgf changed-rules.sgf", "true, loadsgf changed-rules.sgf"})
  void aLaterPhysicalRulesWriteSupersedesQueryAndSetterReadbacks(boolean apply, String command)
      throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.confirm(CHINESE);
      String previousPresentation = fixture.engine.recentRulesLine;
      var operation = apply
          ? fixture.engine.applyEngineRulesOperation(KataGoRules.parse("japanese").orElseThrow())
          : fixture.engine.queryEngineRulesOperation();
      if (apply) fixture.reply("kata-set-rules", "");
      fixture.engine.sendCommand(command);
      assertTrue(fixture.output.toString().contains(command + "\n"));
      fixture.reply("kata-get-rules", JAPANESE_READBACK);

      EngineRulesResult result = operation.await(1_000L);
      assertNotNull(result);
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, result.status());
      assertEquals(EngineRulesResult.Reason.INVALID_READBACK, result.reason());
      assertEquals(Lizzie.resourceBundle.getString("MatchRules.reason.INVALID_READBACK"),
          MatchRulesTexts.statusLabel(result.status(), result.reason(), Lizzie.resourceBundle));
      assertTrue(result.lastKnownStale());
      assertNull(fixture.engine.currentConfirmedRules());
      assertEquals(previousPresentation, fixture.engine.recentRulesLine);
      assertEquals(previousPresentation, Lizzie.config.currentRulesReadback().line());

      // A fresh query after the write can establish current rules again.
      fixture.engine.processCommandResponseLineForTest("=");
      fixture.confirm(JAPANESE_READBACK);
      assertTrue(fixture.engine.engineRulesResult().isConfirmed());
      assertTrue(fixture.engine.currentConfirmedRules()
          .semanticallyEquals(KataGoRules.parse("japanese").orElseThrow()));
    }
  }

  @Test
  void namedJapaneseAndKoreanRequestsMatchReadbackAndPublishJapaneseSummary() throws Exception {
    for (String name : List.of("japanese", "korean")) {
      try (Fixture fixture = Fixture.ordinary()) {
        KataGoRules requested = KataGoRules.parse(name).orElseThrow();
        fixture.engine.applyEngineRules(requested);
        fixture.engine.dispatchReaderLineForTest(
            "=" + commandIdFor(fixture.output.toString(), "kata-set-rules"));
        fixture.reply("kata-get-rules", JAPANESE_READBACK);

        EngineRulesResult result = fixture.engine.engineRulesResult();
        assertTrue(result.isConfirmed(), name);
        assertTrue(result.observed().semanticallyEquals(requested), name);
        assertEquals(KataGoRules.Summary.JAPANESE, fixture.engine.rulesSummary, name);
        assertEquals("= " + JAPANESE_READBACK, fixture.engine.recentRulesLine, name);
        assertEquals(fixture.engine.recentRulesLine, Lizzie.config.currentRulesReadback().line(), name);
      }
    }
  }

  @Test
  void queuedQueryObservesWritesAheadOfItWhenItActuallyReachesTheEngine() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.engine.requireResponseBeforeSend = true;
      fixture.engine.sendCommand("name");
      fixture.engine.sendCommand("kata-set-rules japanese");
      var query = fixture.engine.queryEngineRulesOperation();
      assertFalse(fixture.output.toString().contains("kata-set-rules"));
      assertFalse(fixture.output.toString().contains("kata-get-rules"));

      fixture.engine.processCommandResponseLineForTest("= KataGo");
      assertTrue(fixture.output.toString().contains("kata-set-rules japanese"));
      assertFalse(fixture.output.toString().contains("kata-get-rules"));
      fixture.engine.processCommandResponseLineForTest("=");
      fixture.reply("kata-get-rules", JAPANESE_READBACK);

      assertTrue(query.await(1_000L).isConfirmed());
      assertTrue(fixture.engine.currentConfirmedRules()
          .semanticallyEquals(KataGoRules.parse("japanese").orElseThrow()));
    }
  }

  @Test
  void unrelatedPhysicalCommandDoesNotSupersedeRulesReadback() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      var query = fixture.engine.queryEngineRulesOperation();
      fixture.engine.sendCommand("komi 7.5");
      fixture.reply("kata-get-rules", CHINESE);
      assertTrue(query.await(1_000L).isConfirmed());
      assertNotNull(fixture.engine.currentConfirmedRules());
      fixture.engine.processCommandResponseLineForTest("=");
    }
  }

  @Test
  void matchingQueryErrorIsNotMaskedByPreviousConfirmedRules() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.confirm(CHINESE);
      String previous = fixture.engine.recentRulesLine;

      fixture.engine.queryEngineRules();
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      fixture.engine.dispatchReaderLineForTest("?" + queryId + " unknown command");

      EngineRulesResult result = fixture.engine.engineRulesResult();
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, result.status());
      assertEquals(EngineRulesResult.Reason.QUERY_REJECTED, result.reason());
      assertTrue(result.lastKnownStale());
      assertEquals(previous, fixture.engine.recentRulesLine);
      assertFalse(result.isConfirmed());
    }
  }

  @Test
  void lateResponseDoesNotUpdateAReplacementEngine() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.engine.queryEngineRules();
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      Leelaz replacement = fixture.replaceEngine();
      fixture.engine.dispatchReaderLineForTest("=" + queryId + " " + CHINESE);

      assertEquals("", replacement.recentRulesLine);
      assertEquals("", Lizzie.config.currentRulesReadback().line());
      assertFalse(replacement.engineRulesResult().isConfirmed());
    }
  }

  @Test
  void timeoutRetiresSetAndLateAckCannotLaunchReadback() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Leelaz.EngineRulesOperation operation =
          fixture.engine.applyEngineRulesOperation(KataGoRules.parse("chinese").orElseThrow(), 50L);
      int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
      EngineRulesResult settled = operation.await(TimeUnit.SECONDS.toMillis(2));

      assertNotNull(settled);
      assertEquals(EngineRulesResult.Status.SET_FAILED, settled.status());
      assertEquals(EngineRulesResult.Reason.SET_TIMEOUT, settled.reason());
      fixture.engine.processCommandResponseLineForTest("=" + setId);

      assertEquals(
          EngineRulesResult.Status.SET_FAILED, fixture.engine.engineRulesResult().status());
      assertEquals(
          EngineRulesResult.Reason.SET_TIMEOUT, fixture.engine.engineRulesResult().reason());
      assertFalse(fixture.output.toString().contains("kata-get-rules"));
      assertFalse(fixture.engine.engineRulesResult().isConfirmed());
    }
  }

  @Test
  void timeoutRetiresQueryAndLateReadbackCannotBecomeConfirmed() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Leelaz.EngineRulesOperation operation = fixture.engine.queryEngineRulesOperation(50L);
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      EngineRulesResult settled = operation.await(TimeUnit.SECONDS.toMillis(2));

      assertNotNull(settled);
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, settled.status());
      assertEquals(EngineRulesResult.Reason.QUERY_TIMEOUT, settled.reason());
      fixture.engine.processCommandResponseLineForTest("=" + queryId + " " + CHINESE);

      assertEquals(
          EngineRulesResult.Status.QUERY_FAILED, fixture.engine.engineRulesResult().status());
      assertEquals(
          EngineRulesResult.Reason.QUERY_TIMEOUT, fixture.engine.engineRulesResult().reason());
      assertEquals("", fixture.engine.recentRulesLine);
      assertFalse(fixture.engine.engineRulesResult().isConfirmed());
    }
  }

  @Test
  void replacingOperationRetiresOldResponseWithoutTouchingSuccessor() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Leelaz.EngineRulesOperation oldOperation = fixture.engine.queryEngineRulesOperation(1000L);
      int oldQueryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      Leelaz.EngineRulesOperation successor =
          fixture.engine.applyEngineRulesOperation(
              KataGoRules.parse("chinese").orElseThrow(), 1000L);
      int successorSetId = commandIdFor(fixture.output.toString(), "kata-set-rules");

      EngineRulesResult replaced = oldOperation.await(TimeUnit.SECONDS.toMillis(2));
      assertNotNull(replaced);
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, replaced.status());
      assertEquals(EngineRulesResult.Reason.REPLACED, replaced.reason());

      fixture.engine.processCommandResponseLineForTest("=" + oldQueryId + " " + CHINESE);
      assertEquals(successor.generation(), fixture.engine.engineRulesResult().generation());
      assertEquals(EngineRulesResult.Status.PENDING, successor.snapshot().status());

      fixture.engine.dispatchReaderLineForTest("=" + successorSetId);
      int successorQueryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      fixture.engine.dispatchReaderLineForTest("=" + successorQueryId + " " + POSITIONAL_CHINESE);
      assertTrue(successor.result().isConfirmed());
      assertEquals("POSITIONAL", successor.result().observed().string("ko"));
    }
  }

  @Test
  void lateReadbackAfterReplacementCannotOverwriteRulesCache() throws Exception {
    try (Fixture fixture = Fixture.controlledResponse()) {
      ControlledRulesResponseLeelaz engine = (ControlledRulesResponseLeelaz) fixture.engine;
      try {
        fixture.confirm(CHINESE);
        String previousRulesLine = engine.recentRulesLine;
        String previousConfigRules = Lizzie.config.currentRulesReadback().line();
        engine.pauseNextResponse();
        Leelaz.EngineRulesOperation oldOperation = engine.queryEngineRulesOperation(1000L);
        int oldQueryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
        Throwable[] responseFailure = new Throwable[1];
        Thread responseWorker =
            new Thread(
                () -> {
                  try {
                    engine.dispatchReaderLineForTest("=" + oldQueryId + " " + POSITIONAL_CHINESE);
                  } catch (Throwable thrown) {
                    responseFailure[0] = thrown;
                  }
                },
                "engine-rules-replacement-response-test");
        responseWorker.start();

        assertTrue(engine.responsePeekEntered.await(2, TimeUnit.SECONDS));
        Leelaz.EngineRulesOperation successor = engine.queryEngineRulesOperation(1000L);
        int successorQueryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
        EngineRulesResult replaced = oldOperation.await(TimeUnit.SECONDS.toMillis(2));
        assertNotNull(replaced);
        assertEquals(EngineRulesResult.Reason.REPLACED, replaced.reason());

        engine.releaseResponsePeek.countDown();
        responseWorker.join(TimeUnit.SECONDS.toMillis(2));
        assertFalse(responseWorker.isAlive());
        assertNull(responseFailure[0], () -> "response worker failed: " + responseFailure[0]);
        assertEquals(successor.generation(), engine.engineRulesResult().generation());
        assertEquals(EngineRulesResult.Status.PENDING, engine.engineRulesResult().status());
        assertEquals(previousRulesLine, engine.recentRulesLine);
        assertEquals(previousConfigRules, Lizzie.config.currentRulesReadback().line());

        engine.dispatchReaderLineForTest("=" + successorQueryId + " " + CHINESE);
        assertTrue(successor.result().isConfirmed());
        assertEquals(previousRulesLine, engine.recentRulesLine);
        assertEquals(previousConfigRules, Lizzie.config.currentRulesReadback().line());
      } finally {
        engine.releaseResponsePeek.countDown();
      }
    }
  }

  @Test
  void replacingReaderBindingCannotConsumeTheOldRulesResponse() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Leelaz.EngineRulesOperation operation = fixture.engine.queryEngineRulesOperation(1000L);
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");

      fixture.engine.installFreshCommandStreamsForTest(
          new ByteArrayInputStream(new byte[0]),
          new ByteArrayOutputStream(),
          new ByteArrayInputStream(new byte[0]));
      fixture.engine.processCommandResponseLineForTest("=" + queryId + " " + CHINESE);

      assertFalse(operation.isDone());
      assertEquals(EngineRulesResult.Status.PENDING, operation.snapshot().status());
      EngineRulesResult settled = operation.await(TimeUnit.SECONDS.toMillis(2));
      assertNotNull(settled);
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, settled.status());
      assertEquals(EngineRulesResult.Reason.QUERY_TIMEOUT, settled.reason());
      assertEquals("", fixture.engine.recentRulesLine);
    }
  }

  @Test
  void sendFailureCompletesOperationAsFailedWithoutSyntheticSuccess() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Leelaz failing = Fixture.liveEngine(new ThrowingOutputStream());
      Leelaz.EngineRulesOperation operation =
          failing.applyEngineRulesOperation(KataGoRules.parse("chinese").orElseThrow(), 1000L);
      EngineRulesResult result = operation.await(TimeUnit.SECONDS.toMillis(2));

      assertNotNull(result);
      assertEquals(EngineRulesResult.Status.SET_FAILED, result.status());
      assertEquals(EngineRulesResult.Reason.SEND_FAILED, result.reason());
      assertFalse(result.isConfirmed());
    }
  }

  private static final class ThrowingOutputStream extends OutputStream {
    @Override
    public void write(int value) throws IOException {
      throw new IOException("synthetic transport failure");
    }
  }

  @Test
  void invalidReadbackIsFailureNotSuccess() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.engine.queryEngineRules();
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      fixture.engine.dispatchReaderLineForTest("=" + queryId + " not-json");

      EngineRulesResult result = fixture.engine.engineRulesResult();
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, result.status());
      assertEquals(EngineRulesResult.Reason.INVALID_READBACK, result.reason());
    }
  }

  @Test
  void malformedBraceReadbackDoesNotOverwriteSuccessfulRulesCache() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.confirm(CHINESE);
      String previousRulesLine = fixture.engine.recentRulesLine;
      String previousConfigRules = Lizzie.config.currentRulesReadback().line();
      fixture.engine.readKataParameters(TimeUnit.SECONDS.toMillis(30));

      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      fixture.engine.dispatchReaderLineForTest("=" + queryId + " {\"ko\":");

      EngineRulesResult result = fixture.engine.engineRulesResult();
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, result.status());
      assertEquals(EngineRulesResult.Reason.INVALID_READBACK, result.reason());
      assertEquals(previousRulesLine, fixture.engine.recentRulesLine);
      assertEquals(previousConfigRules, Lizzie.config.currentRulesReadback().line());
    }
  }

  @Test
  void settableButNotQueryableStartupIsUnconfirmed() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.engine.commandLists.clear();
      fixture.engine.commandLists.add("kata-set-rules");
      Lizzie.config.autoLoadKataRules = true;
      Lizzie.config.kataRules = CHINESE;
      fixture.engine.confirmKataRulesAfterStartup(false, 50L, TimeUnit.SECONDS.toMillis(2));
      assertTrue(fixture.output.toString().contains("kata-set-rules"));
      int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
      fixture.engine.dispatchReaderLineForTest("=" + setId);
      assertFalse(fixture.output.toString().contains("kata-get-rules"));
      assertTrue(fixture.engine.engineRulesResult().isUnconfirmed());
      assertEquals(
          EngineRulesResult.Reason.QUERY_UNSUPPORTED, fixture.engine.engineRulesResult().reason());
    }
  }

  @Test
  void missingSetCapabilityDoesNotSendSetCommand() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.engine.commandLists.clear();
      fixture.engine.commandLists.add("kata-get-rules");
      Lizzie.config.autoLoadKataRules = true;
      Lizzie.config.kataRules = CHINESE;
      fixture.engine.confirmKataRulesAfterStartup(false, 50L, TimeUnit.SECONDS.toMillis(2));
      assertFalse(fixture.output.toString().contains("kata-set-rules"));
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      fixture.engine.dispatchReaderLineForTest("=" + queryId + " " + CHINESE);
      assertTrue(fixture.engine.engineRulesResult().isConfirmed());
    }
  }

  @Test
  void isolatedStartupDoesNotPublishForegroundCache() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Lizzie.config.recordCurrentKataGoRules("= previous", false);
      Lizzie.config.autoLoadKataRules = true;
      Lizzie.config.kataRules = CHINESE;
      Leelaz isolated = fixture.secondEngine();
      isolated.confirmKataRulesAfterStartup(true, 50L, TimeUnit.SECONDS.toMillis(2));
      int setId = commandIdFor(fixture.secondOutput.toString(), "kata-set-rules");
      isolated.dispatchReaderLineForTest("=" + setId);
      int queryId = commandIdFor(fixture.secondOutput.toString(), "kata-get-rules");
      isolated.dispatchReaderLineForTest("=" + queryId + " " + CHINESE);
      assertTrue(isolated.engineRulesResult().isConfirmed());
      assertEquals("= previous", Lizzie.config.currentRulesReadback().line());
      assertEquals("", Lizzie.leelaz.recentRulesLine);
    }
  }

  @Test
  void unparseableStartupDefaultDoesNotSendSetCommand() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Lizzie.config.autoLoadKataRules = true;
      Lizzie.config.kataRules = "not-a-rules-value";
      fixture.engine.confirmKataRulesAfterStartup(false, 50L, TimeUnit.SECONDS.toMillis(2));
      assertFalse(fixture.output.toString().contains("kata-set-rules"));
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      fixture.engine.dispatchReaderLineForTest("=" + queryId + " " + CHINESE);
      assertTrue(fixture.engine.engineRulesResult().isConfirmed());
    }
  }

  @Test
  void startupConfirmationDoesNotBlockCallerBeforeCommandListCompletes() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Field ready = Leelaz.class.getDeclaredField("endGetCommandList");
      ready.setAccessible(true);
      ready.setBoolean(fixture.engine, false);
      long startedAt = System.nanoTime();
      fixture.engine.confirmKataRulesAfterStartup(
          false, TimeUnit.SECONDS.toMillis(2), TimeUnit.SECONDS.toMillis(2));
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) < 500L);
      assertFalse(fixture.output.toString().contains("kata-get-rules"));
      assertEquals(EngineRulesResult.Status.PENDING, fixture.engine.engineRulesResult().status());
      ready.setBoolean(fixture.engine, true);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
      while (System.nanoTime() < deadline
          && !fixture.output.toString().contains("kata-get-rules")) {
        Thread.sleep(20L);
      }
      assertTrue(fixture.output.toString().contains("kata-get-rules"));
    }
  }

  @Test
  void matchOwnerAppliesRulesDuringEngineGameOccupancy() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      EngineManager.resetEngineGameTransactionStateForTest();
      EngineManager manager = new EngineManager(List.of(fixture.engine, fixture.secondEngine()));
      Lizzie.engineManager = manager;
      assertNotNull(
          EngineManager.beginEngineGameTransaction(
              manager, EngineGamePlans.harness(0, 1, true), null, true));
      try {
        assertTrue(EngineManager.occupiesEngineGameAdmission());
        assertFalse(fixture.engine.applyEngineRules(KataGoRules.parse("japanese").orElseThrow()));
        assertEquals(
            EngineRulesResult.Reason.OCCUPIED, fixture.engine.engineRulesResult().reason());
        fixture.engine.enableAutoSettleMatchRulesForTest();
        assertTrue(
            fixture.engine.applyEngineRulesForMatchOwner(
                KataGoRules.parse("japanese").orElseThrow()));
        assertTrue(fixture.engine.engineRulesResult().isConfirmed());
        assertEquals("TERRITORY", fixture.engine.engineRulesResult().observed().string("scoring"));
      } finally {
        EngineManager.resetEngineGameTransactionStateForTest();
      }
    }
  }

  @Test
  void matchOwnerReadbackRetainsOwnerAdmissionAfterSetAck() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      GtpConsolePane previousConsole = Lizzie.gtpConsole;
      Lizzie.gtpConsole = SilentGtpConsole.create();
      try {
        EngineManager.resetEngineGameTransactionStateForTest();
        EngineManager manager = new EngineManager(List.of(fixture.engine, fixture.secondEngine()));
        Lizzie.engineManager = manager;
        EngineManager.EngineGameOwnerTransaction transaction =
            EngineManager.beginEngineGameTransaction(
                manager, EngineGamePlans.harness(0, 1, true), null, true);
        assertNotNull(transaction);
        Leelaz.EngineRulesOperation[] operation = new Leelaz.EngineRulesOperation[1];
        Throwable[] failure = new Throwable[1];
        Thread ownerWorker =
            new Thread(
                () -> {
                  try {
                    boolean current =
                        EngineManager.runEngineGameIoStepForTest(
                            transaction,
                            () -> {
                              operation[0] =
                                  fixture.engine.applyEngineRulesForMatchOwnerOperation(
                                      KataGoRules.parse("japanese").orElseThrow());
                              try {
                                operation[0].await(TimeUnit.SECONDS.toMillis(2));
                              } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(interrupted);
                              }
                            });
                    if (!current) {
                      failure[0] =
                          new AssertionError("owner transaction retired before rules settled");
                    }
                  } catch (Throwable thrown) {
                    failure[0] = thrown;
                  }
                },
                "engine-rules-owner-test");
        ownerWorker.start();

        long setDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!fixture.output.toString().contains("kata-set-rules")
            && System.nanoTime() < setDeadline) {
          Thread.sleep(10L);
        }
        int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
        fixture.engine.dispatchReaderLineForTest("=" + setId);

        long queryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!fixture.output.toString().contains("kata-get-rules")
            && System.nanoTime() < queryDeadline) {
          Thread.sleep(10L);
        }
        assertTrue(
            fixture.output.toString().contains("kata-get-rules"),
            () ->
                "owner readback was not sent: status="
                    + operation[0].snapshot().status()
                    + " reason="
                    + operation[0].snapshot().reason());
        int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
        fixture.engine.dispatchReaderLineForTest("=" + queryId + " " + POSITIONAL_CHINESE);
        ownerWorker.join(TimeUnit.SECONDS.toMillis(2));

        assertFalse(ownerWorker.isAlive());
        assertNull(failure[0], () -> "owner worker failed: " + failure[0]);
        assertNotNull(operation[0].result());
        assertTrue(operation[0].result().isConfirmed());
        assertEquals("POSITIONAL", operation[0].result().observed().string("ko"));
      } finally {
        Lizzie.gtpConsole = previousConsole;
        EngineManager.resetEngineGameTransactionStateForTest();
      }
    }
  }

  /** The engine that a match started is still answering its first question when the match asks. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void matchAsksAfterTheRulesQuestionOfTheStartupIsAnswered(boolean startupSetsRules) throws Exception {
    try (StartingMatch match = new StartingMatch(startupSetsRules, 30_000L)) {
      match.prepareUntilItWaitsOrEnds();

      assertTrue(match.isCurrent(), "The match gave up while its engine was answering: " + match.sent());
      String first = startupSetsRules ? "kata-set-rules" : "kata-get-rules";
      assertEquals(List.of(first), match.sent(), "The first question stays the only one until its answer");

      match.answerEverything();
      assertTrue(match.isCurrent());
      assertNull(match.failure.get());
      assertEquals(
          startupSetsRules
              ? List.of("kata-set-rules", "kata-get-rules", "kata-get-rules", "kata-set-rules", "kata-get-rules")
              : List.of("kata-get-rules", "kata-get-rules", "kata-set-rules", "kata-get-rules"),
          match.sent());
    }
  }

  /** Waiting must not hide an engine that is really in trouble, nor outlive the match. */
  @ParameterizedTest
  @ValueSource(strings = {"refused", "never answered", "match ended"})
  void matchDoesNotStartWhenTheRulesQuestionOfTheStartupFails(String end) throws Exception {
    boolean silent = end.equals("never answered");
    try (StartingMatch match = new StartingMatch(false, silent ? 1_000L : 30_000L)) {
      match.prepareUntilItWaitsOrEnds();
      if (end.equals("refused")) {
        int id = commandIdFor(match.fixture.output.toString(), "kata-get-rules");
        match.fixture.engine.dispatchReaderLineForTest("?" + id + " cannot tell");
      } else if (end.equals("match ended")) {
        EngineManager.failEngineGameTransaction(match.transaction, new IllegalStateException("ended by the test"));
      }

      match.awaitWorker();
      assertFalse(match.isCurrent(), end);
      if (!end.equals("refused")) assertEquals(List.of("kata-get-rules"), match.sent());
    }
  }

  /**
   * The answer to a question of a match that has ended is dropped, so the question stays open until
   * its timeout. The next match asks at once, and also past an open question of no match at all.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void matchDoesNotWaitForAnOpenRulesQuestionOfAnotherOwner(boolean ofAnEndedMatch) throws Exception {
    try (StartingMatch match = new StartingMatch(ofAnEndedMatch)) {
      match.prepareUntilItWaitsOrEnds();

      assertTrue(match.isCurrent());
      assertTrue(match.earlier.isDone(), "The match waits for a question that nobody answers");
      match.await(() -> match.sent().size() == 2);
      assertEquals(List.of("kata-get-rules", "kata-get-rules"), match.sent());

      match.answerEverything();
      assertTrue(match.isCurrent());
      assertNull(match.failure.get());
    }
  }

  private static final class StartingMatch implements AutoCloseable {
    final Fixture fixture = Fixture.ordinary();
    final GtpConsolePane previousConsole = Lizzie.gtpConsole;
    final EngineManager.EngineGameOwnerTransaction transaction;
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Leelaz white;
    final Thread worker;
    final Leelaz.EngineRulesOperation earlier;
    private final Set<String> answered = new HashSet<>();

    /** The engine is still answering the first question of this match. */
    StartingMatch(boolean startupSetsRules, long startupTimeoutMillis) throws Exception {
      this(startupSetsRules, startupTimeoutMillis, "this match");
    }

    /** The engine was asked by a match that has ended, or by no match. */
    StartingMatch(boolean byAnEndedMatch) throws Exception {
      this(false, 30_000L, byAnEndedMatch ? "an ended match" : "no match");
    }

    private StartingMatch(boolean startupSetsRules, long startupTimeoutMillis, String asker) throws Exception {
      Lizzie.gtpConsole = SilentGtpConsole.create();
      // The analysis goes on after a match, which asks the window about the game of the user.
      Lizzie.frame = allocate(ParameterFrame.class);
      Lizzie.config.autoLoadKataRules = startupSetsRules;
      Lizzie.config.kataRules = CHINESE;
      white = fixture.secondEngine();
      EngineManager manager = new EngineManager(List.of(fixture.engine, white));
      Lizzie.engineManager = manager;
      EngineManager.EngineGameOwnerTransaction asking = asker.equals("no match") ? null : begin(manager);
      Runnable ask = () -> fixture.engine.confirmKataRulesAfterStartup(true, 50L, startupTimeoutMillis);
      if (asking == null) ask.run();
      else assertTrue(EngineManager.runEngineGameIoStepForTest(asking, ask));
      await(() -> !sent().isEmpty());
      earlier = fixture.engine.engineRulesOperation();
      if (asker.equals("an ended match")) {
        EngineManager.failEngineGameTransaction(asking, new IllegalStateException("ended by the test"));
        answer(fixture.engine, fixture.output);
        await(EngineManager::isEngineGameWoundUp);
        assertFalse(earlier.isDone(), "The answer to an ended match is dropped");
      }
      transaction = asker.equals("this match") ? asking : begin(manager);
      Method prepare = EngineManager.class.getDeclaredMethod(
          "prepareMatchRulesForEngineGame", EngineManager.EngineGameOwnerTransaction.class);
      prepare.setAccessible(true);
      worker = new Thread(() -> {
        try {
          EngineManager.runEngineGameIoStepForTest(transaction, () -> {
            try {
              prepare.invoke(manager, transaction);
            } catch (ReflectiveOperationException thrown) {
              throw new IllegalStateException(thrown);
            }
          });
        } catch (Throwable thrown) {
          failure.set(thrown);
        }
      }, "engine-game-analysis-start");
    }

    private static EngineManager.EngineGameOwnerTransaction begin(EngineManager manager) {
      EngineManager.EngineGameOwnerTransaction begun =
          EngineManager.beginEngineGameTransaction(manager, EngineGamePlans.harness(0, 1, true), null, true);
      assertNotNull(begun);
      return begun;
    }

    boolean isCurrent() {
      return EngineManager.isCurrentEngineGameTransaction(transaction);
    }

    /** The worker has met the unanswered question: it waits for an answer, or the match is over. */
    void prepareUntilItWaitsOrEnds() throws InterruptedException {
      worker.start();
      await(() -> !isCurrent() || Stream.of(worker.getStackTrace())
          .anyMatch(frame -> frame.getMethodName().equals("waitForEngineGameCondition")));
    }

    void answerEverything() throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (worker.isAlive() && System.nanoTime() < deadline) {
        answer(fixture.engine, fixture.output);
        answer(white, fixture.secondOutput);
        Thread.sleep(5L);
      }
      awaitWorker();
    }

    private void answer(Leelaz engine, ByteArrayOutputStream output) throws IOException {
      for (String line : written(output)) {
        String[] command = line.trim().split(" ");
        if (command.length < 2 || !command[1].startsWith("kata-") || !answered.add(engine.hashCode() + " " + command[0]))
          continue;
        engine.dispatchReaderLineForTest(
            "=" + command[0] + (command[1].equals("kata-get-rules") ? " " + CHINESE : ""));
      }
    }

    /** The engine writes from another thread: the last line may be there in part only. */
    private static String[] written(ByteArrayOutputStream output) {
      String text = output.toString();
      return text.substring(0, text.lastIndexOf('\n') + 1).split("\\R");
    }

    void awaitWorker() throws InterruptedException {
      await(() -> !worker.isAlive());
    }

    /** What the engine of the startup question was sent about rules. */
    List<String> sent() {
      return Stream.of(written(fixture.output))
          .map(line -> line.trim().split(" "))
          .filter(command -> command.length > 1 && command[1].endsWith("-rules"))
          .map(command -> command[1])
          .toList();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (!condition.getAsBoolean()) {
        assertTrue(System.nanoTime() < deadline, "The match neither went on nor ended");
        Thread.sleep(5L);
      }
    }

    @Override
    public void close() throws Exception {
      if (isCurrent()) EngineManager.failEngineGameTransaction(transaction, new IllegalStateException("test over"));
      // Nothing of the match is left for the next test: its commands are answered, its work is done.
      answer(fixture.engine, fixture.output);
      answer(white, fixture.secondOutput);
      await(EngineManager::isEngineGameWoundUp);
      ExactSnapshotRestoreProtocolFixture.awaitRestoreWorker();
      Lizzie.gtpConsole = previousConsole;
      fixture.close();
    }
  }

  @Test
  void matchOwnerReadbackIsRetiredWhenOwnerEndsBeforePhysicalWrite() throws Exception {
    try (Fixture fixture = Fixture.controlledOwner()) {
      GtpConsolePane previousConsole = Lizzie.gtpConsole;
      Lizzie.gtpConsole = SilentGtpConsole.create();
      ControlledOwnerLeelaz engine = (ControlledOwnerLeelaz) fixture.engine;
      try {
        EngineManager.resetEngineGameTransactionStateForTest();
        EngineManager manager = new EngineManager(List.of(fixture.engine, fixture.secondEngine()));
        Lizzie.engineManager = manager;
        EngineManager.EngineGameOwnerTransaction transaction =
            EngineManager.beginEngineGameTransaction(
                manager, EngineGamePlans.harness(0, 1, true), null, true);
        assertNotNull(transaction);
        Leelaz.EngineRulesOperation[] operation = new Leelaz.EngineRulesOperation[1];
        Throwable[] failure = new Throwable[1];
        Thread ownerWorker =
            new Thread(
                () -> {
                  try {
                    EngineManager.runEngineGameIoStepForTest(
                        transaction,
                        () -> {
                          operation[0] =
                              fixture.engine.applyEngineRulesForMatchOwnerOperation(
                                  KataGoRules.parse("japanese").orElseThrow());
                          try {
                            operation[0].await(TimeUnit.SECONDS.toMillis(2));
                          } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                          }
                        });
                  } catch (Throwable thrown) {
                    failure[0] = thrown;
                  }
                },
                "engine-rules-owner-retirement-test");
        ownerWorker.start();

        long setDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!fixture.output.toString().contains("kata-set-rules")
            && System.nanoTime() < setDeadline) {
          Thread.sleep(10L);
        }
        int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
        Throwable[] responseFailure = new Throwable[1];
        Thread responseWorker =
            new Thread(
                () -> {
                  try {
                    fixture.engine.dispatchReaderLineForTest("=" + setId);
                  } catch (Throwable thrown) {
                    responseFailure[0] = thrown;
                  }
                },
                "engine-rules-owner-response-test");
        responseWorker.start();

        assertTrue(engine.queryOutputEntered.await(2, TimeUnit.SECONDS));
        EngineManager.failEngineGameTransaction(
            transaction, new IllegalStateException("owner retired before rules readback write"));
        assertFalse(EngineManager.isCurrentEngineGameTransaction(transaction));
        engine.releaseQueryOutput.countDown();
        ownerWorker.join(TimeUnit.SECONDS.toMillis(2));
        responseWorker.join(TimeUnit.SECONDS.toMillis(2));

        assertFalse(ownerWorker.isAlive());
        assertFalse(responseWorker.isAlive());
        assertNull(responseFailure[0], () -> "response worker failed: " + responseFailure[0]);
        assertNull(failure[0], () -> "owner worker failed: " + failure[0]);
        assertFalse(
            fixture.output.toString().contains("kata-get-rules"), fixture.output.toString());
        assertNotNull(operation[0].result());
        assertEquals(EngineRulesResult.Status.QUERY_FAILED, operation[0].result().status());
        assertEquals(EngineRulesResult.Reason.SEND_FAILED, operation[0].result().reason());
      } finally {
        engine.releaseQueryOutput.countDown();
        Lizzie.gtpConsole = previousConsole;
        EngineManager.resetEngineGameTransactionStateForTest();
      }
    }
  }

  @Test
  void occupancyRejectsRuleMutation() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      fixture.engine.beginForegroundRestoreForTest();
      boolean sent = fixture.engine.applyEngineRules(KataGoRules.parse("chinese").orElseThrow());
      assertFalse(sent);
      assertEquals(
          EngineRulesResult.Status.SET_FAILED, fixture.engine.engineRulesResult().status());
      assertEquals(EngineRulesResult.Reason.OCCUPIED, fixture.engine.engineRulesResult().reason());
      assertFalse(fixture.output.toString().contains("kata-set-rules"));
    }
  }

  @Test
  void lifecycleRulesOperationRetainsOwnerAdmissionThroughReadback() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      Object owner = new Object();
      try (Leelaz.ExclusiveGtpLifecycleReservation reservation =
          fixture.engine.beginExclusiveGtpLifecycleReservation(owner)) {
        assertNotNull(reservation);
        Leelaz.ExactSnapshotRestoreAdmission admission =
            fixture.engine.captureExactSnapshotRestoreAdmission(
                Leelaz.ExactSnapshotRestoreOwner.LIFECYCLE, owner, null);
        Leelaz.EngineRulesOperation[] operation = new Leelaz.EngineRulesOperation[1];
        fixture.engine.withExactSnapshotRestoreAdmission(
            admission,
            () ->
                operation[0] =
                    fixture.engine.applyEngineRulesOperation(
                        KataGoRules.parse("japanese").orElseThrow()));

        assertTrue(operation[0].accepted());
        int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
        fixture.engine.dispatchReaderLineForTest("=" + setId);
        int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
        fixture.engine.dispatchReaderLineForTest("=" + queryId + " " + CHINESE);

        assertTrue(operation[0].result().isConfirmed());
      }
    }
  }

  @Test
  void rulesCommandsAreNotMirroredToTheSecondEngine() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      ExtraMode previousMode = Lizzie.config.extraMode;
      Leelaz previousSecond = Lizzie.leelaz2;
      Leelaz second = fixture.secondEngine();
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Lizzie.leelaz2 = second;
      try {
        fixture.engine.applyEngineRules(KataGoRules.parse("chinese").orElseThrow());
        assertTrue(fixture.output.toString().contains("kata-set-rules"));
        assertFalse(
            fixture.secondOutput.toString().contains("kata-set-rules"),
            fixture.secondOutput.toString());
      } finally {
        Lizzie.config.extraMode = previousMode;
        Lizzie.leelaz2 = previousSecond;
      }
    }
  }

  private static int commandIdFor(String commands, String command) {
    String[] lines = commands.split("\\R");
    for (int index = lines.length - 1; index >= 0; index--) {
      String trimmed = lines[index].trim();
      int split = trimmed.indexOf(' ');
      if (split <= 0) {
        continue;
      }
      if (trimmed.substring(split + 1).startsWith(command)) {
        return Integer.parseInt(trimmed.substring(0, split));
      }
    }
    throw new AssertionError("missing " + command + " in " + commands);
  }

  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
  }

  private static final class ParameterFrame extends LizzieFrame {
    private ParameterFrame() throws IOException { super(); }

    @Override
    public void refresh() {}

    @Override
    public void clearSelectImage() {}
  }

  private static final class SilentGtpConsole extends GtpConsolePane {
    private SilentGtpConsole() {
      super(null);
    }

    private static SilentGtpConsole create() throws Exception {
      Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
      field.setAccessible(true);
      return (SilentGtpConsole)
          ((sun.misc.Unsafe) field.get(null)).allocateInstance(SilentGtpConsole.class);
    }

    @Override
    public void addCommandForEngineGame(
        String command, int commandNumber, String engineName, boolean isBlack) {}
  }

  private static final class ControlledRulesResponseLeelaz extends Leelaz {
    private final CountDownLatch responsePeekEntered = new CountDownLatch(1);
    private final CountDownLatch releaseResponsePeek = new CountDownLatch(1);
    private volatile boolean pauseNextResponse;

    private ControlledRulesResponseLeelaz() throws IOException {
      super("");
    }

    private void pauseNextResponse() {
      pauseNextResponse = true;
    }

    @Override
    void afterEngineRulesResponseHandlerPeek() {
      if (!pauseNextResponse) {
        return;
      }
      pauseNextResponse = false;
      responsePeekEntered.countDown();
      try {
        releaseResponsePeek.await();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static final class ControlledOwnerLeelaz extends Leelaz {
    private final CountDownLatch queryOutputEntered = new CountDownLatch(1);
    private final CountDownLatch releaseQueryOutput = new CountDownLatch(1);

    private ControlledOwnerLeelaz() throws IOException {
      super("");
    }

    @Override
    void beforeEngineRulesCommandPhysicalWrite(String command) {
      if (!"kata-get-rules".equals(command)) {
        return;
      }
      queryOutputEntered.countDown();
      try {
        releaseQueryOutput.await();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static final class ControlledParameterLeelaz extends Leelaz {
    private Runnable timeout;

    private ControlledParameterLeelaz() throws IOException {
      super("");
    }

    @Override
    void scheduleParameterReadTimeout(Runnable timeout, long timeoutMillis) {
      this.timeout = timeout;
    }
  }

  private static final class Fixture implements AutoCloseable {
    private final Config previousConfig;
    private final Leelaz previousLeelaz;
    private final GtpConsolePane previousConsole;
    private final Board previousBoard;
    private final LizzieFrame previousFrame;
    private final Menu previousMenu;
    private final EngineManager previousManager;
    final Leelaz engine;
    final ByteArrayOutputStream output;
    ByteArrayOutputStream secondOutput;

    private Fixture() throws Exception {
      this(null, new ByteArrayOutputStream());
    }

    private Fixture(Leelaz suppliedEngine, ByteArrayOutputStream fixtureOutput) throws Exception {
      previousConfig = Lizzie.config;
      previousLeelaz = Lizzie.leelaz;
      previousConsole = Lizzie.gtpConsole;
      previousBoard = Lizzie.board;
      previousFrame = Lizzie.frame;
      previousMenu = LizzieFrame.menu;
      previousManager = Lizzie.engineManager;
      Lizzie.config = ConfigTestHelper.createForTests(TestTempFolders.create("engine-rules"));
      Lizzie.gtpConsole = null;
      Lizzie.frame = null;
      EngineManager.resetEngineGameTransactionStateForTest();
      output = fixtureOutput;
      engine = suppliedEngine == null ? liveEngine(output) : suppliedEngine;
      Lizzie.setPrimaryEngine(engine);
      Lizzie.board = new Board();
    }

    static Fixture ordinary() throws Exception {
      return new Fixture();
    }

    static Fixture controlledParameters() throws Exception {
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      ControlledParameterLeelaz engine = new ControlledParameterLeelaz();
      liveEngine(engine, output);
      return new Fixture(engine, output);
    }

    static Fixture controlledResponse() throws Exception {
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      ControlledRulesResponseLeelaz engine = new ControlledRulesResponseLeelaz();
      liveEngine(engine, output);
      return new Fixture(engine, output);
    }

    static Fixture controlledOwner() throws Exception {
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      ControlledOwnerLeelaz engine = new ControlledOwnerLeelaz();
      liveEngine(engine, output);
      return new Fixture(engine, output);
    }

    Menu installParameterToolbar() throws Exception {
      ParameterFrame frame = allocate(ParameterFrame.class);
      Menu toolbar = allocate(Menu.class);
      SwingUtilities.invokeAndWait(() -> {
        try {
          for (String name : List.of("txtGfPDA", "txtWRN", "chkPDA", "chkWRN")) {
            Field field = Menu.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(toolbar, field.getType().getConstructor().newInstance());
          }
        } catch (ReflectiveOperationException failure) {
          throw new AssertionError(failure);
        }
      });
      LizzieFrame.menu = toolbar;
      Lizzie.frame = frame;
      return toolbar;
    }

    Menu installAnalysisGame() throws Exception {
      Menu toolbar = installParameterToolbar();
      Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
      Lizzie.config.disableWRNInGame = true;
      return toolbar;
    }

    void reply(String command, String payload) {
      try {
        engine.dispatchReaderLineForTest("=" + commandIdFor(output.toString(), command) + " " + payload);
      } catch (IOException failure) {
        throw new AssertionError(failure);
      }
    }

    void confirm(String payload) throws Exception {
      engine.queryEngineRules();
      int queryId = commandIdFor(output.toString(), "kata-get-rules");
      engine.dispatchReaderLineForTest("=" + queryId + " " + payload);
    }

    Leelaz replaceEngine() throws Exception {
      Leelaz replacement = liveEngine(new ByteArrayOutputStream());
      Lizzie.setPrimaryEngine(replacement);
      return replacement;
    }

    Leelaz secondEngine() throws Exception {
      secondOutput = new ByteArrayOutputStream();
      return liveEngine(secondOutput);
    }

    private static Leelaz liveEngine(OutputStream stream) throws Exception {
      return liveEngine(new Leelaz(""), stream);
    }

    private static Leelaz liveEngine(Leelaz created, OutputStream stream) throws Exception {
      created.installFreshCommandOutputForTest(stream);
      created.started = true;
      created.isLoaded = true;
      created.isKatago = true;
      created.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules"));
      Field ready = Leelaz.class.getDeclaredField("endGetCommandList");
      ready.setAccessible(true);
      ready.setBoolean(created, true);
      return created;
    }

    @Override
    public void close() {
      engine.cancelParameterRead();
      EngineManager.resetEngineGameTransactionStateForTest();
      Lizzie.config = previousConfig;
      Lizzie.setPrimaryEngine(previousLeelaz);
      Lizzie.gtpConsole = previousConsole;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      Lizzie.engineManager = previousManager;
    }
  }
}
