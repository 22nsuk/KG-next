package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.NewAnaGameDialog;
import featurecat.lizzie.gui.NewGameDialog;
import featurecat.lizzie.gui.SubBoardRenderer;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import java.awt.Window;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The dialogs of a new game choose another engine. Only the windows and processes are fake. */
class NewGameOtherEngineTest {
  private final EngineManager previousManager = Lizzie.engineManager;
  private final JFontMenu previousEngineMenu = Menu.engineMenu;
  private final int previousEngineNo = EngineManager.currentEngineNo;
  private final int previousEngineNo2 = EngineManager.currentEngineNo2;
  private final boolean previousEmpty = EngineManager.isEmpty;
  private final SubBoardRenderer previousSubBoardRenderer = LizzieFrame.subBoardRenderer;
  private final GtpConsolePane previousConsole = Lizzie.gtpConsole;
  private final double previousDefaultKomi = GameInfo.DEFAULT_KOMI;
  private RulesLayerTestHarness rules;
  private AutoCloseable toolbar;
  private PlayingEngine current;
  private PlayingEngine chosen;
  private GameFrame frame;
  private boolean limitsTheUser;

  @BeforeEach
  void openGame() throws Exception {
    rules = RulesLayerTestHarness.open(19);
    toolbar = rules.installIdleToolbar();
    fillControls(LizzieFrame.toolbar, LizzieFrame.toolbar.getClass());
    fill(LizzieFrame.menu, Menu.class, "chkWRN", "txtWRN", "byoyomiTime");
    Lizzie.config.fastChange = true;
    Lizzie.config.autoSavePlayedGame = true;
    Lizzie.config.extraMode = ExtraMode.Normal;
    Lizzie.config.persisted = new JSONObject().put("ui-persist", new JSONObject());
    Lizzie.config.uiConfig = new JSONObject();
    Lizzie.config.leelazConfig = new JSONObject();
    Lizzie.config.txtKataEngineWRN = "0";
    LizzieFrame.subBoardRenderer = new SubBoardRenderer(false);
    Lizzie.gtpConsole = RulesLayerTestHarness.allocate(GtpConsolePane.class);
    Menu.engineMenu = new JFontMenu();
    frame = RulesLayerTestHarness.allocate(GameFrame.class);
    frame.allowPlaceStone = true;
    Lizzie.frame = frame;
    RulesLayerTestHarness.stopBackgroundEngineSync(frame);
    current = new PlayingEngine();
    chosen = new PlayingEngine();
    Lizzie.engineManager = new QuietEngineManager(List.of(current, chosen));
    current.comeUp();
    Lizzie.setPrimaryEngine(current);
    EngineManager.isEmpty = false;
    EngineManager.currentEngineNo = 0;
    EngineManager.currentEngineNo2 = -1;
    Lizzie.board.place(15, 3);
    Lizzie.board.place(3, 15);
    Lizzie.board.place(15, 15);
    SwingUtilities.invokeAndWait(() -> {});
    current.commands.clear();
  }

  @AfterEach
  void closeGame() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          frame.isPlayingAgainstLeelaz = false;
          frame.isAnaPlayingAgainstLeelaz = false;
        });
    // A start that is still waiting sees at its next look that there is no game any more.
    await("the pending start to end", () -> !frame.isHumanGameStartPending());
    toolbar.close();
    rules.close();
    LizzieFrame.subBoardRenderer = previousSubBoardRenderer;
    Lizzie.engineManager = previousManager;
    Lizzie.gtpConsole = previousConsole;
    Menu.engineMenu = previousEngineMenu;
    EngineManager.isEmpty = previousEmpty;
    EngineManager.currentEngineNo = previousEngineNo;
    EngineManager.currentEngineNo2 = previousEngineNo2;
    GameInfo.DEFAULT_KOMI = previousDefaultKomi;
  }

  /** The engine plays black, or white after three stones or in the game that goes on. */
  @ParameterizedTest(name = "{0}, {1}, {2}")
  @CsvSource({
    "genmove, running, new", "genmove, starting, new",
    "genmove, running, handicap", "genmove, starting, handicap",
    "genmove, running, go on", "genmove, starting, go on",
    "analysis, running, new", "analysis, starting, new",
    "analysis, running, handicap", "analysis, starting, handicap",
    "analysis, running, go on", "analysis, starting, go on",
    "genmove, current, new", "genmove, current, handicap", "genmove, current, go on",
    "analysis, current, new", "analysis, current, handicap", "analysis, current, go on"
  })
  void theGameStartsWithTheChosenEngine(String mode, String state, String kind) throws Exception {
    PlayingEngine player = state.equals("current") ? current : chosen;
    if (state.equals("running")) chosen.comeUp();

    pressOk(mode, player, kind);
    if (state.equals("starting")) {
      Thread.sleep(300);
      assertTheGameWaits();
      chosen.comeUp();
    }

    String firstMove =
        kind.equals("handicap")
            ? "fixed_handicap 3"
            : mode.equals("analysis") ? "ponder" : kind.equals("new") ? "genmove b" : "genmove w";
    await(firstMove, () -> player.commands.contains(firstMove));
    SwingUtilities.invokeAndWait(() -> {});
    assertSame(player, Lizzie.leelaz);
    assertEquals(0, frame.notices);
    assertEquals(mode.equals("genmove"), frame.isPlayingAgainstLeelaz);
    assertEquals(mode.equals("analysis"), frame.isAnaPlayingAgainstLeelaz);
    assertEquals(kind.equals("go on") ? 3 : 0, movesOnTheBoard());
    assertEquals(0.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertTrue(Lizzie.board.getHistory().getGameInfo().changedKomi);
    List<String> komi = player.commands.stream().filter(c -> c.startsWith("komi ")).toList();
    assertEquals("komi 0.5", komi.get(komi.size() - 1));
    if (mode.equals("genmove")) {
      int clock = lastIndexOf(player, "time_settings");
      assertTrue(clock >= 0 && clock < player.commands.indexOf(firstMove), player.commands::toString);
    }
    if (player == chosen) {
      for (String gameCommand : List.of("time_settings", "genmove", "fixed_handicap", "ponder")) {
        assertEquals(-1, lastIndexOf(current, gameCommand), current.commands::toString);
      }
    }
  }

  /** The game on the board has stones that were not played. They stay for the game that goes on. */
  @ParameterizedTest
  @ValueSource(strings = {"genmove", "analysis"})
  void aRecordGoesOnWithItsStartStones(String mode) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          assertTrue(
              SGFParser.loadFromString("(;SZ[19]HA[2]AB[pd][dp];W[dd];B[pp])", false));
          while (Lizzie.board.nextMove(false)) {}
        });
    Stone[] stones = Lizzie.board.getHistory().getStones().clone();

    pressOk(mode, current, "go on");

    String request = mode.equals("genmove") ? "genmove w" : "ponder";
    await(request, () -> current.commands.contains(request));
    SwingUtilities.invokeAndWait(() -> {});
    assertArrayEquals(stones, Lizzie.board.getHistory().getStones());
    assertEquals(4, stonesOnTheBoard());
  }

  /** Its first request already belongs to the game, and is made with the stones on the board. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "running, new", "starting, new", "current, new",
    "running, handicap", "starting, handicap", "current, handicap",
    "running, go on", "starting, go on", "current, go on"
  })
  void theFirstMoveOfTheChosenEngineIsPlaced(String state, String kind) throws Exception {
    PlayingEngine player = state.equals("current") ? current : chosen;
    if (state.equals("running")) chosen.comeUp();
    pressOk("genmove", player, kind);
    if (state.equals("starting")) chosen.comeUp();
    if (kind.equals("handicap")) {
      awaitHandicapRequest(player, "fixed_handicap 3");
      assertEquals(-1, lastIndexOf(player, "genmove"), player.commands::toString);
      player.replies("fixed_handicap 3", "D4 Q16 D16");
    }
    String request = kind.equals("new") ? "genmove b" : "genmove w";
    await(request, () -> player.commands.contains(request));
    SwingUtilities.invokeAndWait(() -> {});
    int before = movesOnTheBoard();

    player.replies(request, "K10");

    await("the move of the engine", () -> movesOnTheBoard() == before + 1);
    assertEquals(
        kind.equals("new") ? Stone.BLACK : Stone.WHITE,
        Lizzie.board.getHistory().getStones()[Board.getIndex(9, 9)]);
    long stones =
        java.util.Arrays.stream(Lizzie.board.getHistory().getStones())
            .filter(stone -> stone != Stone.EMPTY)
            .count();
    assertEquals(kind.equals("new") ? 1 : 4, stones);
    assertEquals(1, player.commands.stream().filter(c -> c.startsWith("genmove")).count());
  }

  /** The restore that undoes the last move would take the stones that the engine has just set up. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "genmove, goes on", "analysis, goes on", "genmove, is stopped", "analysis, is stopped"
  })
  void aHandicapGameWaitsForTheMoveOfTheLastGame(String mode, String next) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          frame.isPlayingAgainstLeelaz = true;
          frame.playerIsBlack = true;
          current.genmove("W");
          frame.isPlayingAgainstLeelaz = false;
        });
    await("the last request", () -> current.commands.contains("genmove W"));
    pressOk(mode, current, "handicap");
    Thread.sleep(1500);
    assertEquals(-1, lastIndexOf(current, "fixed_handicap"), current.commands::toString);
    boolean stopped = next.equals("is stopped");
    if (stopped) SwingUtilities.invokeAndWait(frame::stopAiPlayingAndPolicy);

    current.replies("genmove W", "K10");
    if (stopped) {
      Thread.sleep(2500);
      assertEquals(-1, lastIndexOf(current, "fixed_handicap"), current.commands::toString);
      assertTrue(frame.allowPlaceStone);
      return;
    }
    await("the stones", () -> current.commands.contains("fixed_handicap 3"));
    assertFalse(current.holdsUnusedMove);
    current.replies("fixed_handicap 3", "D4 Q16 D16");
    await("the stones on the board", () -> !Lizzie.board.getHistory().isBlacksTurn());
    assertEquals(
        3,
        java.util.Arrays.stream(Lizzie.board.getHistory().getStones())
            .filter(stone -> stone == Stone.BLACK)
            .count());
  }

  /** The user is told what the engine says, and has a board to go on with. */
  @ParameterizedTest(name = "{0}, {1}, {2}")
  @CsvSource({
    "genmove, GTP, refuses", "analysis, GTP, refuses",
    "genmove, GTP, names none", "analysis, GTP, names none",
    "genmove, KataGo, refuses", "analysis, KataGo, refuses",
    "genmove, KataGo with free stones, refuses", "analysis, KataGo with free stones, refuses",
    "genmove, KataGo with free stones, names none", "analysis, KataGo with free stones, names none",
    "genmove, GTP, D4 Q16 Z1", "analysis, GTP, D4 Q16 Z1", "genmove, KataGo, Z1 Z2 Z3",
    "genmove, GTP, D4 Q16 D4", "analysis, GTP, D4 Q16 D4", "genmove, KataGo, D4 d4 Q16",
    "genmove, GTP, D20 Q16 D16", "analysis, GTP, D20 Q16 D16", "genmove, KataGo, D4 Q160 D16"
  })
  void aHandicapGameEndsWithoutTheStonesOfTheEngine(String mode, String program, String answer)
      throws Exception {
    boolean refuses = answer.equals("refuses");
    String stones = refuses || answer.equals("names none") ? "" : answer;
    String request = chooseProgram(program);
    pressOk(mode, current, "handicap");
    awaitHandicapRequest(current, request);

    if (refuses) current.refuses(request, "Board is too small");
    else current.replies(request, stones);

    assertTheGameEnds("3: " + (refuses ? "Board is too small" : stones));
    // The engine has set up something all the same.
    if (!refuses) await("the empty board", () -> isSentTheBoardAfter(request));
    SwingUtilities.invokeAndWait(() -> Lizzie.board.place(9, 9));
    assertEquals(1, movesOnTheBoard());
    assertTheRecordSays(0, "0.5");

    pressOk(mode, current, "handicap");
    await("the stones of the next game", () -> requests(current, request) == 2);
    current.replies(request, "D4 Q16 D16");
    assertTheHandicapGameBegins(mode);
    SwingUtilities.invokeAndWait(frame::stopAiPlayingAndPolicy);
    assertEquals(1, frame.savedGames);
  }

  /**
   * The last setting of an analysis game is made on a thread of its own. By the time that this goes
   * on, the user may have stopped the game and begun another one with the same engine.
   */
  @ParameterizedTest(name = "{0}, {1}, {2}")
  @CsvSource({
    "handicap, genmove, refuses", "handicap, genmove, names them",
    "handicap, analysis, refuses", "handicap, analysis, names them",
    "new, genmove, ", "new, no game, ", "handicap, no game, names them"
  })
  void aStoppedGameDoesNotBeginInTheNextOne(String kind, String next, String answer)
      throws Exception {
    CountDownLatch goesOn = new CountDownLatch(1);
    current.goesOnAfterKomi = goesOn;
    try {
      pressOk("analysis", current, kind);
      await("the last setting", () -> current.komiSetter != null);
      SwingUtilities.invokeAndWait(frame::stopAiPlayingAndPolicy);
      current.goesOnAfterKomi = null;
      current.commands.clear();
      if (!next.equals("no game")) pressOk(next, current, "new");
    } finally {
      goesOn.countDown();
    }
    current.komiSetter.join();
    SwingUtilities.invokeAndWait(() -> {});
    if (current.unanswered.contains("fixed_handicap 3")) {
      if (answer.equals("refuses")) current.refuses("fixed_handicap 3", "limited");
      else current.replies("fixed_handicap 3", "D4 Q16 D16");
    }
    String first = next.equals("analysis") ? "ponder" : "genmove b";
    if (next.equals("no game")) Thread.sleep(500);
    else await("the first move of the next game", () -> current.commands.contains(first));
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(next.equals("genmove"), frame.isPlayingAgainstLeelaz);
    assertEquals(next.equals("analysis"), frame.isAnaPlayingAgainstLeelaz);
    assertTrue(frame.allowPlaceStone);
    assertEquals(0, frame.notices);
    assertEquals(0, requests(current, "fixed_handicap 3"), current.commands::toString);
    assertEquals(
        next.equals("analysis") ? 1 : 0, requests(current, "ponder"), current.commands::toString);
    assertTrue(Lizzie.board.startStones().isEmpty());
    assertTrue(Lizzie.board.getHistory().isBlacksTurn());
    assertTheRecordSays(0, "0.5");
  }

  /** The rules may be chosen meanwhile, which sets the komi of a game without handicap. */
  @ParameterizedTest
  @CsvSource({"handicap, true", "new, false"})
  void anAnalysisGameHasTheKomiForItsStonesBeforeItAsksForThem(String kind, boolean expected)
      throws Exception {
    CountDownLatch goesOn = new CountDownLatch(1);
    current.goesOnAfterKomi = goesOn;
    try {
      pressOk("analysis", current, kind);
      await("the last setting", () -> current.komiSetter != null);
      GameInfo game = Lizzie.board.getHistory().getGameInfo();
      assertEquals(0, game.getHandicap());
      assertEquals(expected, LizzieFrame.isHandicapGame(game));
      SwingUtilities.invokeAndWait(frame::stopAiPlayingAndPolicy);
      assertFalse(LizzieFrame.isHandicapGame(game));
    } finally {
      goesOn.countDown();
    }
    current.komiSetter.join();
    SwingUtilities.invokeAndWait(() -> {});
  }

  /** Online moves are held back for a game that is starting, so it must not go on to wait. */
  @ParameterizedTest
  @ValueSource(strings = {"before the settings", "at the last setting", "and is stopped then"})
  void anAnalysisGameEndsWhenItsEngineIsGoneBeforeItBegins(String when) throws Exception {
    CountDownLatch goesOn = new CountDownLatch(1);
    current.goesOnAfterKomi = goesOn;
    try {
      pressOk("analysis", current, "handicap");
      if (!when.equals("before the settings")) {
        await("the last setting", () -> current.komiSetter != null);
      }
      assertTrue(LizzieFrame.toolbar.isAutoPlay);
      SwingUtilities.invokeAndWait(() -> Lizzie.leelaz = null);
      if (when.equals("and is stopped then")) {
        SwingUtilities.invokeAndWait(frame::stopAiPlayingAndPolicy);
      } else {
        goesOn.countDown();
      }
      Field starting = LizzieFrame.class.getDeclaredField("pendingAnalysisGame");
      starting.setAccessible(true);
      await(
          "the end of the game",
          () -> {
            try {
              return starting.get(frame) == null;
            } catch (IllegalAccessException failure) {
              throw new AssertionError(failure);
            }
          });
      SwingUtilities.invokeAndWait(() -> {});
      assertTrue(frame.allowPlaceStone);
      assertFalse(frame.isAnaPlayingAgainstLeelaz);
      assertFalse(LizzieFrame.toolbar.isAutoPlay, "the next analysis would play moves");
      assertEquals(-1, lastIndexOf(current, "fixed_handicap"), current.commands::toString);
    } finally {
      goesOn.countDown();
      Lizzie.leelaz = current;
    }
  }

  /** The start is behind the event that this happens in, when all settings have been made. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "handicap, the engine goes and comes back", "new, the engine goes and comes back",
    "handicap, the board is cleared", "new, the board is cleared",
    "handicap, nothing", "new, nothing"
  })
  void anAnalysisGameBeginsOnlyWithTheEngineAndBoardThatItWasSetUpWith(String kind, String event)
      throws Exception {
    CountDownLatch goesOn = new CountDownLatch(1);
    current.goesOnAfterKomi = goesOn;
    try {
      pressOk("analysis", current, kind);
      await("the last setting", () -> current.komiSetter != null);
      SwingUtilities.invokeAndWait(
          () -> {
            boolean engineGoes = event.startsWith("the engine");
            if (engineGoes) Lizzie.setPrimaryEngine(null);
            goesOn.countDown();
            await("the end of the settings", () -> !current.komiSetter.isAlive());
            if (engineGoes) Lizzie.setPrimaryEngine(current);
            if (event.equals("the board is cleared")) Lizzie.board.clear(false);
          });
    } finally {
      goesOn.countDown();
      current.goesOnAfterKomi = null;
    }
    if (!event.equals("nothing")) {
      assertTheGameEnds("not started");
      assertEquals(-1, lastIndexOf(current, "fixed_handicap"), current.commands::toString);
      assertTheRecordSays(0, event.equals("the board is cleared") ? "7.5" : "0.5");
      pressOk("analysis", current, kind);
    }
    if (kind.equals("handicap")) {
      awaitHandicapRequest(current, "fixed_handicap 3");
      current.replies("fixed_handicap 3", "D4 Q16 D16");
      assertTheHandicapGameBegins("analysis");
    } else {
      await("the first move", () -> lastIndexOf(current, "ponder") >= 0);
      assertTrue(frame.isAnaPlayingAgainstLeelaz);
      assertTrue(frame.allowPlaceStone);
      assertTheRecordSays(0, "0.5");
    }
    assertEquals(0, frame.notices);
  }

  /** Only the stones belong to the board that they were chosen for. */
  @ParameterizedTest
  @CsvSource({"handicap", "new"})
  void aGameThatWaitsForItsEngineDoesNotPutItsStonesOnAnotherBoard(String kind) throws Exception {
    Runnable start = fillIn("genmove", current, kind);
    SwingUtilities.invokeAndWait(
        () -> {
          start.run();
          Lizzie.board.clear(false);
        });
    if (kind.equals("handicap")) {
      assertTheGameEnds("not started");
      assertEquals(-1, lastIndexOf(current, "fixed_handicap"), current.commands::toString);
      assertTheRecordSays(0, "7.5");
    } else {
      await("the first move", () -> lastIndexOf(current, "genmove") >= 0);
      assertTrue(frame.isPlayingAgainstLeelaz);
      assertEquals(0, frame.notices);
    }
  }

  @ParameterizedTest
  @CsvSource({"genmove", "analysis"})
  void theRecordNamesTheStonesThatTheEngineHasPlaced(String mode) throws Exception {
    pressOk(mode, current, "handicap");
    awaitHandicapRequest(current, "fixed_handicap 3");
    assertTheRecordSays(0, "0.5");
    current.replies("fixed_handicap 3", "D4 Q16");
    String first = mode.equals("analysis") ? "ponder" : "genmove";
    await("the first move", () -> lastIndexOf(current, first) >= 0);
    assertTheRecordSays(2, "0.5");
  }

  /** The user is Black, who has nothing to do before the engine has answered White's first move. */
  @ParameterizedTest
  @CsvSource({"genmove", "analysis"})
  void theClockOfTheUserWaitsForTheStones(String mode) throws Exception {
    limitsTheUser = true;
    pressOk(mode, current, "handicap");
    awaitHandicapRequest(current, "fixed_handicap 3");
    assertTrue(LizzieFrame.isShowingByoTime);
    Thread.sleep(1200);
    assertEquals(0, frame.secondsOfTheUser);
    current.replies("fixed_handicap 3", "D4 Q16 D16");
    assertTheHandicapGameBegins(mode);
    Thread.sleep(1200);
    assertEquals(0, frame.secondsOfTheUser);
    if (mode.equals("genmove")) {
      current.replies("genmove w", "Q17");
      await("the clock", () -> frame.secondsOfTheUser > 0);
    }
  }

  /** The switch has taken the engine, which is still there and still the primary one. */
  @ParameterizedTest
  @CsvSource({"genmove", "analysis"})
  void theEngineIsNotToBlameWhenASwitchRefusesTheRequest(String mode) throws Exception {
    current.switchesAtTheRequest = true;
    pressOk(mode, current, "handicap");
    await("the switch", () -> !current.switchesAtTheRequest);
    assertTheGameEnds("not started");
    assertEquals(-1, lastIndexOf(current, "fixed_handicap"), current.commands::toString);
    assertTheRecordSays(0, "0.5");
    chosen.comeUp();
    await("the end of the switch", () -> phase() == EngineManager.EngineSwitchUiPhase.ACTIVE);
  }

  /** An engine that reads nothing for a while would stop the whole program. */
  @ParameterizedTest
  @CsvSource({"genmove", "analysis"})
  void theUserIsNotHeldUpWhileTheEngineDoesNotReadTheHandicapRequest(String mode)
      throws Exception {
    CountDownLatch reads = new CountDownLatch(1);
    current.readsHandicapAfter = reads;
    try {
      pressOk(mode, current, "handicap");
      await("the request", () -> current.handicapWriter != null);
      CountDownLatch goesOn = new CountDownLatch(1);
      SwingUtilities.invokeLater(goesOn::countDown);
      assertTrue(goesOn.await(5, TimeUnit.SECONDS), "held up on " + current.handicapWriter);
    } finally {
      reads.countDown();
    }
    awaitHandicapRequest(current, "fixed_handicap 3");
    current.replies("fixed_handicap 3", "D4 Q16 D16");
    assertTheHandicapGameBegins(mode);
  }

  /** Nobody is told when the engine will not reply any more. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "genmove, the engine is gone", "analysis, the engine is gone",
    "genmove, no engine", "analysis, no engine",
    "genmove, another engine", "analysis, another engine",
    "genmove, another record", "analysis, another record"
  })
  void aHandicapGameEndsWhenItsStonesCannotArriveAnyMore(String mode, String event)
      throws Exception {
    chosen.comeUp();
    pressOk(mode, current, "handicap");
    awaitHandicapRequest(current, "fixed_handicap 3");

    SwingUtilities.invokeAndWait(
        () -> {
          frame.countDownForHuman(1, 0, 0);
          switch (event) {
            case "the engine is gone" -> current.started = current.isLoaded = false;
            case "no engine" -> Lizzie.setPrimaryEngine(null);
            case "another engine" -> Lizzie.engineManager.switchEngine(1, true);
            case "another record" ->
                assertTrue(SGFParser.loadFromString("(;SZ[19]KM[6.5];B[aa];W[bb];B[cc])", false));
            default -> throw new IllegalArgumentException(event);
          }
        });

    assertTheGameEnds(event.equals("the engine is gone") ? "3: " : "not started");
    assertFalse(LizzieFrame.isShowingByoTime);
    assertFalse(LizzieFrame.toolbar.isAutoPlay);
    if (!event.equals("another engine")) current.replies("fixed_handicap 3", "D4 Q16 D16");
    Thread.sleep(500);
    SwingUtilities.invokeAndWait(() -> {});
    assertTrue(Lizzie.board.startStones().isEmpty());
    assertEquals(event.equals("another record") ? 3 : 0, movesOnTheBoard());
    assertTheRecordSays(0, event.equals("another record") ? "6.5" : "0.5");
  }

  /** The engine has set up stones that the board does not have, so it gets the board again. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "genmove, names them", "analysis, names them", "genmove, refuses", "analysis, refuses"
  })
  void aHandicapGameThatWasStoppedGetsNoStones(String mode, String answer) throws Exception {
    boolean refuses = answer.equals("refuses");
    pressOk(mode, current, "handicap");
    awaitHandicapRequest(current, "fixed_handicap 3");
    SwingUtilities.invokeAndWait(
        () -> {
          assertFalse(frame.allowPlaceStone);
          frame.stopAiPlayingAndPolicy();
          assertTrue(frame.allowPlaceStone);
          assertEquals(0, frame.savedGames);
          Lizzie.board.place(9, 9);
        });
    assertEquals(1, movesOnTheBoard());
    assertTheRecordSays(0, "0.5");

    pressOk(mode, current, "handicap");
    Thread.sleep(1500);
    assertEquals(1, requests(current, "fixed_handicap 3"), current.commands::toString);
    int before = current.commands.size();
    if (refuses) current.refuses("fixed_handicap 3", "Board is too small");
    else current.replies("fixed_handicap 3", "D4 Q16 D16");
    await("the stones of the next game", () -> requests(current, "fixed_handicap 3") == 2);
    assertTrue(Lizzie.board.startStones().isEmpty());
    assertEquals(
        !refuses,
        current.commands.subList(before, current.commands.size()).contains("clear_board"),
        current.commands::toString);
    current.replies("fixed_handicap 3", "D4 Q16 D16");
    assertTheHandicapGameBegins(mode);
    assertEquals(0, frame.notices);
  }

  /** The move of a game that goes on is asked for once the engine has the board again. */
  @ParameterizedTest
  @CsvSource({"names them", "refuses"})
  void aGameThatGoesOnWaitsForTheAnswerToTheHandicapRequest(String answer) throws Exception {
    pressOk("genmove", current, "handicap");
    awaitHandicapRequest(current, "fixed_handicap 3");
    SwingUtilities.invokeAndWait(
        () -> {
          frame.stopAiPlayingAndPolicy();
          Lizzie.board.place(9, 9);
        });
    pressOk("genmove", current, "go on");
    Thread.sleep(1500);
    assertEquals(-1, lastIndexOf(current, "genmove"), current.commands::toString);

    if (answer.equals("refuses")) current.refuses("fixed_handicap 3", "Board is too small");
    else current.replies("fixed_handicap 3", "D4 Q16 D16");
    await("the request", () -> current.commands.contains("genmove w"));
    SwingUtilities.invokeAndWait(() -> {});
    current.replies("genmove w", "Q17");
    await("the move of the engine", () -> movesOnTheBoard() == 2);
    assertTrue(Lizzie.board.startStones().isEmpty());
    assertEquals(1, requests(current, "genmove w"));
  }

  private String chooseProgram(String program) {
    current.isKatago = program.startsWith("KataGo");
    Lizzie.config.useFreeHandicap = program.endsWith("free stones");
    return (Lizzie.config.useFreeHandicap ? "place_free_handicap" : "fixed_handicap") + " 3";
  }

  private void awaitHandicapRequest(PlayingEngine engine, String request) throws Exception {
    await(request, () -> engine.commands.contains(request));
    SwingUtilities.invokeAndWait(() -> {});
  }

  private static void assertTheRecordSays(int handicap, String komi) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            String record = SGFParser.saveToString(false);
            assertEquals(handicap > 0, record.contains("HA[" + handicap + "]"), record);
            assertEquals(handicap > 0, record.contains("HA["), record);
            assertTrue(record.contains("KM[" + komi + "]"), record);
          } catch (IOException failure) {
            throw new AssertionError(failure);
          }
          GameInfo game = Lizzie.board.getHistory().getGameInfo();
          boolean chosenForStones = handicap > 0 || Lizzie.frame.isHumanGameStartPending();
          assertEquals(chosenForStones, LizzieFrame.isHandicapGame(game));
        });
  }

  private boolean isSentTheBoardAfter(String request) {
    return lastIndexOf(current, "clear_board") > lastIndexOf(current, request);
  }

  private static long stonesOnTheBoard() {
    return java.util.Arrays.stream(Lizzie.board.getHistory().getStones())
        .filter(stone -> stone != Stone.EMPTY)
        .count();
  }

  private static long requests(PlayingEngine engine, String request) {
    return engine.commands.stream().filter(request::equals).count();
  }

  /** {@code notice} is all that the user is told. */
  private void assertTheGameEnds(String notice) throws Exception {
    await(
        "the end of the game",
        () -> !frame.isPlayingAgainstLeelaz && !frame.isAnaPlayingAgainstLeelaz);
    SwingUtilities.invokeAndWait(() -> {});
    assertTrue(frame.allowPlaceStone);
    assertFalse(frame.isHumanGameStartPending());
    assertEquals(notice, frame.notice);
    assertEquals(1, frame.notices);
    assertEquals(0, frame.savedGames);
    frame.notices = 0;
    assertTrue(Lizzie.board.startStones().isEmpty());
    assertEquals(-1, lastIndexOf(current, "genmove"), current.commands::toString);
    assertEquals(-1, lastIndexOf(current, "ponder"), current.commands::toString);
    assertTrue(Lizzie.board.getHistory().getStart().getData().blackToPlay);
  }

  private void assertTheHandicapGameBegins(String mode) throws Exception {
    String first = mode.equals("analysis") ? "ponder" : "genmove";
    await("the first move", () -> lastIndexOf(current, first) >= 0);
    SwingUtilities.invokeAndWait(() -> {});
    assertTrue(frame.allowPlaceStone);
    assertFalse(Lizzie.board.getHistory().isBlacksTurn());
    assertEquals(
        3,
        java.util.Arrays.stream(Lizzie.board.getHistory().getStones())
            .filter(stone -> stone == Stone.BLACK)
            .count());
    assertTheRecordSays(3, "0.5");
  }

  @Test
  void onlyTheReplyToItsOwnRequestNamesTheHandicapStones() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          Lizzie.board.clear(false);
          assertTrue(current.genmove("b", true));
          current.sendCommand("fixed_handicap 3");
        });
    // The event thread may leave both to the dispatcher.
    await("the move", () -> current.commands.contains("genmove b"));
    current.replies("genmove b", "K10");
    int d4 = Board.getIndex(3, 15);
    assertEquals(Stone.EMPTY, Lizzie.board.getHistory().getStones()[d4]);
    awaitHandicapRequest(current, "fixed_handicap 3");
    current.replies("fixed_handicap 3", "D4 Q16 D16");
    assertEquals(Stone.BLACK, Lizzie.board.getHistory().getStones()[d4]);
  }

  @ParameterizedTest
  @ValueSource(strings = {"D4 Z1", "D4 D4", "D20 Q16"})
  void stonesThatCannotBeShownAreNotTakenFromTheConsole(String stones) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          Lizzie.board.clear(false);
          current.sendCommand("fixed_handicap 2");
        });
    awaitHandicapRequest(current, "fixed_handicap 2");
    current.replies("fixed_handicap 2", stones);
    await("the empty board", () -> isSentTheBoardAfter("fixed_handicap 2"));
    assertTrue(Lizzie.board.getHistory().isBlacksTurn());
    assertEquals(0, stonesOnTheBoard());
  }

  /** A game that goes on keeps its size. Any other ends, so what was on its board does not count. */
  @ParameterizedTest(name = "{0}, {1}, {2}")
  @CsvSource({
    "genmove, running, moves", "genmove, starting, moves",
    "genmove, running, names", "genmove, starting, names",
    "genmove, running, comment", "genmove, starting, comment",
    "genmove, running, nothing", "genmove, starting, nothing",
    "genmove, running, go on", "genmove, starting, go on",
    "analysis, running, moves", "analysis, starting, moves",
    "analysis, running, names", "analysis, starting, names",
    "analysis, running, comment", "analysis, starting, comment",
    "analysis, running, nothing", "analysis, starting, nothing",
    "analysis, running, go on", "analysis, starting, go on"
  })
  void theGameHasTheSizeOfTheEngineThatWasChosenForIt(String mode, String state, String before)
      throws Exception {
    boolean goesOn = before.equals("go on");
    chosen.width = chosen.height = chosen.oriWidth = chosen.oriHeight = 13;
    SwingUtilities.invokeAndWait(
        () -> {
          if (!goesOn && !before.equals("moves")) Lizzie.board.clear(false);
          // The app leaves its names when a game is stopped before the first move.
          if (before.equals("names")) {
            Lizzie.board.getHistory().getGameInfo().setPlayerBlack("me");
          }
          if (before.equals("comment")) {
            Lizzie.board.getHistory().getStart().getData().comment = "my note";
          }
        });
    if (state.equals("running")) chosen.comeUp();

    pressOk(mode, chosen, goesOn ? "go on" : "new");
    if (state.equals("starting")) {
      Thread.sleep(300);
      // Only an empty board takes the size at once. A game may still be given up.
      assertEquals(before.equals("nothing") ? 13 : 19, Board.boardWidth);
      chosen.comeUp();
    }

    String firstMove =
        mode.equals("analysis") ? "ponder" : goesOn ? "genmove w" : "genmove b";
    await(firstMove, () -> chosen.commands.contains(firstMove));
    SwingUtilities.invokeAndWait(() -> {});
    // An analysis game gets its names when it begins. The resize may not start a search before that.
    assertEquals(
        "engine",
        goesOn
            ? Lizzie.board.getHistory().getGameInfo().getPlayerWhite()
            : Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
    int size = goesOn ? 19 : 13;
    assertEquals(size, Board.boardWidth);
    assertEquals(size, Board.boardHeight);
    assertEquals(size, chosen.width);
    assertEquals(size, chosen.height);
    List<String> sizes =
        chosen.commands.stream().filter(c -> c.startsWith("boardsize ")).toList();
    // An engine that starts has its own size already.
    if (!sizes.isEmpty()) assertEquals("boardsize " + size, sizes.get(sizes.size() - 1));
    assertEquals(goesOn ? 3 : 0, movesOnTheBoard());
    assertEquals("", Lizzie.board.getHistory().getStart().getData().comment);
    assertEquals(0.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    List<String> komi = chosen.commands.stream().filter(c -> c.startsWith("komi ")).toList();
    assertEquals("komi 0.5", komi.get(komi.size() - 1));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "genmove, the switch fails", "analysis, the switch fails",
    "genmove, another switch", "analysis, another switch",
    "genmove, another game", "analysis, another game",
    "genmove, stopped", "analysis, stopped"
  })
  void aGameWhoseSwitchDidNotLeadToItIsNotStarted(String mode, String event) throws Exception {
    pressOk(mode, chosen, "new");
    Thread.sleep(300);
    assertTheGameWaits();

    switch (event) {
      case "the switch fails" -> chosen.fail();
      case "another switch" ->
          // On the event thread, so that the game cannot start in between.
          SwingUtilities.invokeAndWait(
              () -> {
                chosen.comeUp();
                await("the first switch", () -> phase() == EngineManager.EngineSwitchUiPhase.ACTIVE);
                await(
                    "the switch back",
                    () ->
                        Lizzie.engineManager.switchEngineTrackedIfAvailable(0, true).isPresent());
              });
      case "another game" ->
          SwingUtilities.invokeAndWait(
              () -> assertTrue(SGFParser.loadFromString("(;SZ[19]KM[7.5];B[aa];W[bb];B[cc])", false)));
      case "stopped" ->
          SwingUtilities.invokeAndWait(() -> assertTrue(frame.stopAiPlayingAndPolicy()));
      default -> throw new IllegalArgumentException(event);
    }

    await("the start to be given up", () -> !frame.isHumanGameStartPending());
    if (event.equals("stopped") || event.equals("another game")) chosen.comeUp();
    Thread.sleep(1500);
    SwingUtilities.invokeAndWait(() -> {});
    assertNoGame(event.equals("stopped") ? 0 : 1);
    assertEquals(3, movesOnTheBoard());
  }

  /** The switch has led to the game, which waits a second before its first move. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({"genmove, another switch", "genmove, stopped", "analysis, stopped"})
  void aGameThatIsEndedBeforeItsFirstMoveMakesNone(String mode, String event) throws Exception {
    boolean stopped = event.equals("stopped");
    chosen.comeUp();
    pressOk(mode, chosen, "new");
    await("the empty board", () -> movesOnTheBoard() == 0);
    // What the switch still asks of the event thread would otherwise unlock the breadth again.
    Thread.sleep(200);
    SwingUtilities.invokeAndWait(() -> {});

    SwingUtilities.invokeAndWait(
        () -> {
          assertFalse(frame.allowPlaceStone);
          // An engine event can ask for this at any time.
          LizzieFrame.menu.refreshBreadthAdmission();
          assertEquals(mode.equals("analysis"), breadth().isEnabled());
          if (stopped) {
            frame.stopAiPlayingAndPolicy();
            assertTrue(frame.allowPlaceStone);
          } else Lizzie.engineManager.switchEngine(0, true);
        });

    await("the start to be given up", () -> !frame.isHumanGameStartPending());
    Thread.sleep(1500);
    SwingUtilities.invokeAndWait(() -> {});
    assertNoGame(stopped ? 0 : 1);
    assertEquals(0, frame.savedGames);
  }

  @ParameterizedTest
  @CsvSource({"current", "running", "starting"})
  void anAnalysisGameTurnsOffTheBreadthOfItsEngineOnly(String state) throws Exception {
    Lizzie.config.disableWRNInGame = true;
    current.isKatago = chosen.isKatago = true;
    current.breadth = 0.5;
    chosen.breadth = 0.3;
    PlayingEngine player = state.equals("current") ? current : chosen;
    if (state.equals("running")) chosen.comeUp();
    pressOk("analysis", player, "new");
    if (state.equals("starting")) {
      Thread.sleep(300);
      assertTheGameWaits();
      chosen.comeUp();
    }
    await("the game", () -> player.commands.contains("ponder"));
    int off = player.commands.indexOf("kata-set-param analysisWideRootNoise 0");
    assertTrue(off >= 0 && off < player.commands.indexOf("ponder"), player.commands::toString);
    assertEquals(player == current ? 0 : 0.5, current.breadth);
    assertEquals(player == chosen ? 0 : 0.3, chosen.breadth);

    SwingUtilities.invokeAndWait(frame::stopAiPlayingAndPolicy);
    await("the breadth", () -> player.breadth != 0);
    SwingUtilities.invokeAndWait(() -> {});
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(0.5, current.breadth);
    assertEquals(0.3, chosen.breadth);
    assertTrue(breadth().isEnabled());
    assertTrue(Lizzie.config.chkKataEngineWRN);
    assertEquals(String.valueOf(player.breadth), Lizzie.config.txtKataEngineWRN);
  }

  private static final class Question
      implements Runnable, java.util.function.Consumer<Runnable> {
    private int asked;
    private boolean yes;

    @Override
    public void run() {
      accept(null);
    }

    @Override
    public void accept(Runnable whenAccepted) {
      asked++;
      if (yes) Lizzie.board.takeUpEngineAlignment();
    }
  }

  /** The old engine does not take the record that is still shown. The game is for the other one. */
  @ParameterizedTest
  @ValueSource(strings = {"genmove", "analysis"})
  void aRecordThatFailsMeanwhileDoesNotEndAGameThatWaitsForItsEngine(String mode)
      throws Exception {
    BoardHistoryNode root = Lizzie.board.getHistory().getStart();
    pressOk(mode, chosen, "new");
    Thread.sleep(300);
    assertTheGameWaits();
    Lizzie.board.requireEngineAlignment();
    field(LizzieFrame.class, "pendingKifuEngineSyncRoot").set(frame, root);
    java.lang.reflect.Method fails =
        LizzieFrame.class.getDeclaredMethod(
            "failImportedPositionSync", BoardHistoryNode.class,
            BoardHistoryList.SessionRulesTarget.class, Leelaz.class,
            long.class, Leelaz.class, RuntimeException.class);
    fails.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            fails.invoke(
                frame, root, Lizzie.board.getHistory().captureSessionRules(), Lizzie.leelaz,
                Lizzie.capturePrimaryEngineGeneration(Lizzie.leelaz),
                Lizzie.leelaz.activeComparisonEngine(), new IllegalStateException("not taken"));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    assertNull(field(LizzieFrame.class, "pendingKifuEngineSyncRoot").get(frame));
    assertTheGameWaits();
    chosen.comeUp();
    String firstMove = mode.equals("analysis") ? "ponder" : "genmove b";
    await(firstMove, () -> chosen.commands.contains(firstMove));
    assertEquals(0, frame.notices);
  }

  /** The restore of the record has failed. It is sent once more when the game begins. */
  @ParameterizedTest
  @ValueSource(strings = {"go on", "new"})
  void anAnalysisGameFromARecordThatTheEngineLacksSendsIt(String kind) throws Exception {
    Lizzie.board.requireEngineAlignment();
    Lizzie.board.leaveEngineAlignment();
    try {
      pressOk("analysis", current, kind);
      assertTrue(frame.isAnaPlayingAgainstLeelaz);
      if (kind.equals("new")) return;
      assertEquals(3, movesOnTheBoard());
      assertTrue(Lizzie.board.isOnItsWay(), "the record is not sent");
    } finally {
      frame.shutdownKifuEngineSyncCoordinator();
    }
  }

  /** The user has refused the rules of the record, so the engine lacks it. A new board is its own. */
  @ParameterizedTest
  @ValueSource(strings = {"go on", "new"})
  void anAnalysisGameFromARecordWithRefusedRulesAsksAboutThem(String kind) throws Exception {
    Question question = new Question();
    field(LizzieFrame.class, "pendingKifuRulesConsent").set(frame, question);
    field(LizzieFrame.class, "pendingKifuEngineSyncRoot")
        .set(frame, Lizzie.board.getHistory().getStart());
    Lizzie.board.requireEngineAlignment();
    Lizzie.board.leaveEngineAlignment();

    pressOk("analysis", current, kind);
    if (kind.equals("new")) {
      assertEquals(0, question.asked);
      assertTrue(frame.isAnaPlayingAgainstLeelaz);
      return;
    }
    assertEquals(1, question.asked, "the user is not asked");
    assertNoGame(0);
    assertEquals(3, movesOnTheBoard());
    // The user says yes, and the engine gets the board.
    question.yes = true;
    pressOk("analysis", current, kind);
    assertEquals(2, question.asked);
    assertTrue(frame.isAnaPlayingAgainstLeelaz);
    assertEquals(3, movesOnTheBoard());
  }

  private void pressOk(String mode, PlayingEngine engine, String kind) throws Exception {
    SwingUtilities.invokeAndWait(fillIn(mode, engine, kind));
  }

  /** The dialog of a new game, up to what its button does on the event thread. */
  private Runnable fillIn(String mode, PlayingEngine engine, String kind) throws Exception {
    boolean genmove = mode.equals("genmove");
    Window dialog =
        genmove
            ? RulesLayerTestHarness.allocate(HeadlessNewGameDialog.class)
            : RulesLayerTestHarness.allocate(HeadlessAnalysisGameDialog.class);
    Class<?> type = genmove ? NewGameDialog.class : NewAnaGameDialog.class;
    fillControls(dialog, type);
    field(type, "resourceBundle").set(dialog, Lizzie.resourceBundle);
    field(type, "cancelled").set(dialog, true);
    field(type, "gameInfo").set(dialog, new GameInfo());
    ((JComboBox<?>) field(type, "engine").get(dialog)).setSelectedIndex(engine == current ? 0 : 1);
    ((JComboBox<?>) field(type, "checkBoxPlayerIsBlack").get(dialog))
        .setSelectedIndex(kind.equals("handicap") || kind.equals("go on") ? 0 : 1);
    ((JComboBox<?>) field(type, "textFieldHandicap").get(dialog))
        .setSelectedIndex(kind.equals("handicap") ? 3 : 0);
    ((JCheckBox) field(type, "checkContinuePlay").get(dialog)).setSelected(kind.equals("go on"));
    ((JTextField) field(type, "textFieldKomi").get(dialog)).setText("0.5");
    ((JCheckBox) field(type, "chkLimitMyTime").get(dialog)).setSelected(limitsTheUser);
    ((JComboBox<?>) field(type, "textSaveTime").get(dialog))
        .setSelectedIndex(limitsTheUser ? 1 : 0);
    ((JTextField) field(type, "textTime").get(dialog)).setText("2");
    if (genmove) frame.newGame = (NewGameDialog) dialog;
    else {
      ((JCheckBox) field(type, "chkUseTime").get(dialog)).setSelected(true);
      frame.analysisGame = (NewAnaGameDialog) dialog;
    }
    return genmove ? frame::startNewGame : frame::startAnalyzeGameDialog;
  }

  private void assertTheGameWaits() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          assertTrue(frame.isHumanGameStartPending());
          assertEquals(3, movesOnTheBoard());
          Lizzie.board.place(9, 9);
          assertEquals(3, movesOnTheBoard(), "no move may be played meanwhile");
        });
  }

  private void assertNoGame(int notices) {
    assertEquals(notices, frame.notices);
    assertFalse(frame.isPlayingAgainstLeelaz);
    assertFalse(frame.isAnaPlayingAgainstLeelaz);
    assertTrue(frame.allowPlaceStone);
    assertTrue(breadth().isEnabled());
    for (PlayingEngine engine : List.of(current, chosen)) {
      for (String gameCommand : List.of("time_settings", "genmove", "ponder")) {
        assertEquals(
            -1,
            lastIndexOf(engine, gameCommand),
            () -> (engine == current ? "current " : "chosen ") + engine.commands);
      }
    }
  }

  private static JCheckBox breadth() {
    try {
      return (JCheckBox) field(Menu.class, "chkWRN").get(LizzieFrame.menu);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static EngineManager.EngineSwitchUiPhase phase() {
    return Lizzie.engineManager.engineSwitchUiSnapshot(true).phase();
  }

  private static int movesOnTheBoard() {
    int moves = 0;
    var node = Lizzie.board.getHistory().getStart();
    for (; node.next().isPresent(); node = node.next().get()) moves++;
    return moves;
  }

  private static int lastIndexOf(PlayingEngine engine, String command) {
    for (int i = engine.commands.size() - 1; i >= 0; i--) {
      if (engine.commands.get(i).contains(command)) return i;
    }
    return -1;
  }

  private static String state() {
    return phase()
        + (Lizzie.frame.isHumanGameStartPending() ? " pending " : " ")
        + ((GameFrame) Lizzie.frame).notices
        + " notices, engine " + EngineManager.currentEngineNo + " "
        + (Lizzie.leelaz instanceof PlayingEngine engine ? engine.commands : "none");
  }

  private static void await(String what, BooleanSupplier done) {
    long deadline = System.nanoTime() + 15_000_000_000L;
    while (!done.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, () -> "waited for " + what + ", " + state());
      try {
        Thread.sleep(20);
      } catch (InterruptedException stopped) {
        throw new AssertionError(stopped);
      }
    }
  }

  private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static void fillControls(Object owner, Class<?> type) throws Exception {
    for (Field field : type.getDeclaredFields()) {
      Class<?> control = field.getType();
      if (Modifier.isStatic(field.getModifiers())) continue;
      if (JCheckBox.class.isAssignableFrom(control)
          || JTextField.class.isAssignableFrom(control)
          || JComboBox.class.isAssignableFrom(control)) fill(owner, type, field.getName());
    }
  }

  private static void fill(Object owner, Class<?> type, String... names) throws Exception {
    for (String name : names) {
      Field field = field(type, name);
      Object control = field.getType().getConstructor().newInstance();
      if (control instanceof JTextField text) text.setText("0");
      if (control instanceof JComboBox<?> box) {
        @SuppressWarnings("unchecked")
        JComboBox<Object> items = (JComboBox<Object>) box;
        for (int i = 0; i < 4; i++) items.addItem(String.valueOf(i));
      }
      field.set(owner, control);
    }
  }

  private static final class GameFrame extends LizzieFrame {
    private NewGameDialog newGame;
    private NewAnaGameDialog analysisGame;
    private volatile int notices;
    private volatile String notice;
    private volatile int savedGames;
    private volatile int secondsOfTheUser;

    @Override
    public void drawContDownForHuman(int minutes, int seconds, int periods, int periodSeconds) {
      secondsOfTheUser++;
    }

    @Override
    public void autoSavePlayedGame() {
      savedGames++;
    }

    @Override
    protected NewGameDialog createNewGameDialog() {
      return newGame;
    }

    @Override
    protected NewAnaGameDialog createAnalyzeGameDialog() {
      return analysisGame;
    }

    @Override
    protected void showGameNotStarted() {
      notice = "not started";
      notices++;
    }

    @Override
    protected void showNoHandicapStones(int stones, String reason) {
      notice = stones + ": " + reason;
      notices++;
    }

    @Override
    public String getTitle() {
      return "";
    }

    @Override
    public void setTitle(String title) {}

    @Override
    public void updateTitle() {}

    @Override
    public void refresh() {}

    @Override
    public void refresh(int mode) {}

    @Override
    public void requestAnalysisRefresh() {}

    @Override
    public void onMainEnginePonder() {}

    @Override
    public void setPlayers(String whitePlayer, String blackPlayer) {}

    @Override
    public void resetTitle() {}

    @Override
    public void requestProblemListRefresh() {}

    @Override
    public void refreshProblemListSnapshot() {}

    @Override
    public void clearKataEstimate() {}
  }

  private static final class HeadlessNewGameDialog extends NewGameDialog {
    private HeadlessNewGameDialog() {
      super(null);
    }

    @Override
    public void setVisible(boolean visible) {
      if (visible) apply();
    }

    @Override
    public void dispose() {}
  }

  private static final class HeadlessAnalysisGameDialog extends NewAnaGameDialog {
    private HeadlessAnalysisGameDialog() {
      super(null);
    }

    @Override
    public void setVisible(boolean visible) {
      if (visible) apply();
    }

    @Override
    public void dispose() {}
  }

  private static final class QuietEngineManager extends EngineManager {
    private QuietEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void showForegroundEngineLeaseInUse() {}

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {}
  }

  /** Its process is ready for commands when {@link #comeUp} was called. */
  private static final class PlayingEngine extends Leelaz {
    private static final String BREADTH = "analysisWideRootNoise";
    private final List<String> commands = new CopyOnWriteArrayList<>();
    private final List<String> unanswered = new CopyOnWriteArrayList<>();
    private ExactSnapshotRestoreProtocolFixture.Transport transport;
    private volatile double breadth;

    /** Until then the engine takes no request for stones, so its writer waits. */
    private volatile CountDownLatch readsHandicapAfter;

    private volatile String handicapWriter;

    /** Holds up the thread that sets up an analysis game, once it has set the komi. */
    private volatile CountDownLatch goesOnAfterKomi;

    private volatile Thread komiSetter;
    private volatile boolean switchesAtTheRequest;
    private volatile boolean isTaken;

    private PlayingEngine() throws IOException {
      super("");
      width = height = oriWidth = oriHeight = 19;
      komi = orikomi = 7.5f;
      oriEnginename = "engine";
    }

    /**
     * Without a switch the engine starts here. A switch starts it itself, but first marks it as not
     * ready, which would undo what an earlier call says.
     */
    private void comeUp() {
      if (phase() == EngineManager.EngineSwitchUiPhase.SWITCHING) {
        await("the switch to start the engine", () -> started);
      } else if (!started) {
        startEngine(0);
      }
      isCheckingName = false;
      isLoaded = true;
    }

    /** The reply to {@code request}, and then those to the commands that waited behind it. */
    private void replies(String request, String move) {
      answers(request, "=", move);
    }

    private void refuses(String request, String reason) {
      answers(request, "?", reason);
    }

    private void answers(String request, String mark, String reply) {
      synchronized (transport) { // The engine may still be taking the request.
        assertEquals(request, unanswered.get(0));
      }
      answersNext(mark, " " + reply);
      while (!unanswered.isEmpty() && !thinksAbout(unanswered.get(0))) answersNext("=", "");
    }

    private void answersNext(String mark, String reply) {
      String sent;
      String command;
      synchronized (transport) {
        // Nothing that came after the first of them has been answered either.
        List<String> all = transport.rawCommands();
        sent = all.get(all.size() - unanswered.size());
        command = unanswered.remove(0);
      }
      String number = sent.substring(0, sent.length() - command.length()).trim();
      String line = mark + number + reply;
      parseAnalysisLineForTest(line);
      transport.respond(line);
    }

    private static boolean thinksAbout(String command) {
      return command.contains("genmove") || command.contains("_handicap");
    }

    @Override
    public void startEngine(int index) {
      transport = ExactSnapshotRestoreProtocolFixture.install(
          this,
          true,
          command -> {
            if (command.contains("_handicap") && readsHandicapAfter != null) {
              handicapWriter = Thread.currentThread().getName();
              readsHandicapAfter.await(20, TimeUnit.SECONDS);
            }
            commands.add(command);
            // A switch asks an engine that runs for its name again.
            if (command.equals("name") && isLoaded) isCheckingName = false;
            if (command.equals("kata-get-param " + BREADTH)) {
              return ExactSnapshotRestoreProtocolFixture.Response.success(String.valueOf(breadth));
            }
            if (command.startsWith("kata-set-param " + BREADTH + " ")) {
              breadth = Double.parseDouble(command.substring(command.lastIndexOf(' ') + 1));
            }
            // The engine thinks about some until the test tells it the reply.
            if (unanswered.isEmpty() && !thinksAbout(command)) {
              return ExactSnapshotRestoreProtocolFixture.Response.success();
            }
            unanswered.add(command);
            return null;
          });
      started = true;
    }

    @Override
    public boolean hasGtpCapability() {
      return !isTaken;
    }

    @Override
    public void askForHandicap(int stones, HandicapRequest.Game game) {
      if (switchesAtTheRequest) Lizzie.engineManager.switchEngine(1, true);
      isTaken = switchesAtTheRequest;
      super.askForHandicap(stones, game);
      isTaken = switchesAtTheRequest = false;
    }

    @Override
    public boolean komi(double komi) {
      boolean accepted = super.komi(komi);
      CountDownLatch goesOn = goesOnAfterKomi;
      if (goesOn == null || SwingUtilities.isEventDispatchThread()) return accepted;
      komiSetter = Thread.currentThread();
      try {
        goesOn.await(20, TimeUnit.SECONDS);
      } catch (InterruptedException stopped) {
        throw new AssertionError(stopped);
      }
      return accepted;
    }

    private void fail() {
      isDownWithError = true;
    }

    @Override
    public boolean canSetAnalysisWideRootNoise() {
      return true;
    }

    @Override
    public void ponder() {
      commands.add("ponder");
    }
  }
}
