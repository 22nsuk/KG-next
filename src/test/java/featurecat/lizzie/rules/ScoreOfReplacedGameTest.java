package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.OnlineDialog;
import featurecat.lizzie.gui.ScoreResult;
import featurecat.lizzie.gui.SubBoardRenderer;
import featurecat.lizzie.gui.YikeUrlInfo;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The score belongs to the game on the board, so it ends when another game takes the board. */
class ScoreOfReplacedGameTest {
  @TempDir Path temp;
  private RulesLayerTestHarness env;
  private SubBoardRenderer previousSubBoardRenderer;
  private ScoringFrame frame;

  @BeforeEach
  void openBoard() throws Exception {
    previousSubBoardRenderer = LizzieFrame.subBoardRenderer;
    env = RulesLayerTestHarness.open(9);
    LizzieFrame.subBoardRenderer = RulesLayerTestHarness.allocate(SubBoardRenderer.class);
    LizzieFrame.boardRenderer.setBoardLength(400, 400);
    Lizzie.config.readKomi = true;
    Lizzie.config.uiConfig = new JSONObject();
    frame = RulesLayerTestHarness.allocate(ScoringFrame.class);
    frame.offEdt = Collections.synchronizedList(new ArrayList<>());
    Lizzie.frame = frame;
  }

  @AfterEach
  void closeBoard() throws Exception {
    SwingUtilities.invokeAndWait(() -> {});
    env.close();
    LizzieFrame.subBoardRenderer = previousSubBoardRenderer;
  }

  @ParameterizedTest
  @CsvSource({
    "9, open a file, 19", "19, open a file, 19", "19, open a small file, 9",
    "9, paste a game, 19", "9, open a GIB file, 19", "9, change the size, 13",
    "19, clear the board, 19", "19, clear for a file, 19", "19, open an online room, 19",
    "19, place handicap stones, 19", "19, build a wall, 19",
    "9, follow an online game, 19", "9, show an online game, 19", "19, undo an edit, 19",
    "19, clear for an edited list of moves, 19"
  })
  void theScoreEndsWhenAnotherGameTakesTheBoard(int size, String change, int newSize)
      throws Exception {
    env.board().reopen(size, size);
    env.board().place(2, 2, Stone.BLACK);
    Board.GameStateSnapshot before = env.board().captureGameState();
    score();

    switch (change) {
      case "open a file" -> assertTrue(SGFParser.load(file("a.sgf", 19), false, false));
      case "open a small file" -> assertTrue(SGFParser.load(file("a.sgf", 9), false, false));
      case "paste a game" -> assertTrue(SGFParser.loadFromString(sgf(19), false));
      case "open a GIB file" -> assertTrue(GIBParser.load(gib()));
      case "change the size" -> env.board().reopen(13, 13);
      case "clear the board" -> env.board().clear(false);
      case "clear for a file" -> env.board().clearWithoutPrimaryEngineForwarding();
      case "open an online room" -> env.board().clearForOnline();
      case "place handicap stones" -> assertTrue(env.board().setupFixedHandicap(4));
      case "build a wall" -> {
        Tsumego problem = new Tsumego();
        problem.getCoverSideAndIndex(false, false);
        problem.buildCoverWall(false, false, false, true);
      }
      case "follow an online game" ->
          env.board().syncOnlineHistory(SGFParser.parseSgf(sgf(19), true), history -> null);
      case "show an online game" -> env.board().setHistory(SGFParser.parseSgf(sgf(19), true));
      case "undo an edit" -> env.board().restoreGameState(before);
      case "clear for an edited list of moves" -> env.board().clearforedit();
      default -> throw new AssertionError(change);
    }

    assertEquals(newSize, Board.boardWidth);
    assertFalse(frame.isInScoreMode);
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(1, frame.closed);
    assertEquals(List.of(), frame.offEdt);
  }

  /** The position is the same game, but its captures do not come along. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theScoreStaysWhenItsPositionBecomesTheStartWithTheSameResult(boolean captured)
      throws Exception {
    env.board().place(0, 0, Stone.WHITE);
    env.board().place(0, 1, Stone.BLACK);
    if (captured) env.board().place(1, 0, Stone.BLACK);
    assertEquals(captured ? 1 : 0, env.board().getHistory().getData().blackCaptures);
    score();

    env.board().flatten();
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(!captured, frame.isInScoreMode);
    assertEquals(captured ? 1 : 0, frame.closed);
  }

  /** The window of the old score closes later, and must not take a new score with it. */
  @Test
  void aNewScoreStaysOpen() throws Exception {
    score();
    SwingUtilities.invokeAndWait(
        () -> {
          env.board().clear(false);
          score();
        });
    SwingUtilities.invokeAndWait(() -> {});

    assertTrue(frame.isInScoreMode);
    assertEquals(0, frame.closed);
  }

  @Test
  void theScoreStaysWithItsGame() throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    score();
    int shown = frame.drawn;

    onEdt(() -> env.board().getHistory().getGameInfo().setKomi(0.5));
    SwingUtilities.invokeAndWait(() -> {});

    assertTrue(frame.isInScoreMode);
    assertEquals(shown + 1, frame.drawn);
  }

  /** The click on the old window was already waiting when another game took the board. */
  @Test
  void aConfirmedScoreIsNotWrittenIntoAnotherGame() throws Exception {
    score();
    SwingUtilities.invokeAndWait(
        () -> {
          assertTrue(SGFParser.loadFromString("(;GM[1]SZ[9]RE[W+R];B[cc];W[gg])", false));
          confirm();
        });

    assertEquals("W+R", result());
  }

  @ParameterizedTest
  @CsvSource({
    "a comment, 9, (;SZ[9]AW[aa]AB[ba];B[cc]C[note]), true",
    "a move that captures, 9, (;SZ[9]AW[aa]AB[ba];B[cc];W[gg];B[ab]), true",
    "a corrected move, 9, (;SZ[9]AW[aa]AB[ba];B[dd]), false",
    "another size, 19, (;SZ[19]AW[aa]AB[ba];B[cc]), false",
    "another room, 9, (;SZ[9]AW[aa]AB[ba];B[dd]), false"
  })
  void theScoreStaysWhileItsOnlineGameGoesOn(String change, int size, String record, boolean stays)
      throws Exception {
    OnlineDialog room = room();
    receive(room, "(;SZ[9]AW[aa]AB[ba];B[cc])");
    score();

    if (change.equals("another room")) set(room, OnlineDialog.class, "roomId", 2L);
    receive(room, record);

    assertEquals(size, Board.boardWidth);
    assertEquals(stays, frame.isInScoreMode);
    assertEquals(stays ? 0 : 1, frame.closed);
    assertEquals(0, ((ScoreWindow) env.board().boardGroupInfo.scoreResult).captures());
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals(stays ? shownResult() : "", result());
  }

  /** The server corrected how the same stones came about. The result is not the same then. */
  @ParameterizedTest
  @CsvSource({
    "captures, (;SZ[9]AW[aa]AB[ba];B[ab]), (;SZ[9]AB[ba];B[ab]), false",
    "the shape of the board, (;SZ[4:9];B[aa]), (;SZ[9:4];B[aa]), false",
    "handicap stones, (;SZ[9];B[cc];B[gg];W[ee]), (;SZ[9];B[cc];W[ee];B[gg]), false",
    "a comment, (;SZ[9]AW[aa]AB[ba];B[ab]), (;SZ[9]AW[aa]AB[ba];B[ab]C[note]), true"
  })
  void theScoreEndsWhenItsStonesAreWorthAnotherResult(
      String change, String record, String corrected, boolean stays) throws Exception {
    OnlineDialog room = room();
    receive(room, record);
    score();
    Stone[] counted = env.board().boardGroupInfo.oriStones;

    receive(room, corrected);

    assertArrayEquals(counted, env.board().getHistory().getStones());
    assertEquals(stays, frame.isInScoreMode);
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals(stays ? shownResult() : "", result());
  }

  /** The result on display is replaced, not written, when the game has another komi now. */
  @Test
  void aResultWithAnOldKomiIsShownAgainAndNotWritten() throws Exception {
    OnlineDialog room = room();
    receive(room, "(;SZ[9]KM[6.5];B[cc])");
    score();
    ScoreWindow window = (ScoreWindow) env.board().boardGroupInfo.scoreResult;

    receive(room, "(;SZ[9]KM[7.5];B[cc])");
    assertTrue(frame.isInScoreMode);
    assertEquals(7.5, window.shown().komi());

    env.board().getHistory().getGameInfo().setKomiNoMenu(0.5);
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals("", result());
    assertEquals(0.5, window.shown().komi());
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals(shownResult(), result());
  }

  /** An engine that starts changes the komi while the click waits for the board. */
  @Test
  void aResultThatChangesWhileTheClickWaitsIsNotWritten() throws Exception {
    env.board().getHistory().getGameInfo().setKomiNoMenu(6.5);
    env.board().place(2, 2, Stone.BLACK);
    score();
    ScoreWindow window = (ScoreWindow) env.board().boardGroupInfo.scoreResult;
    Thread[] events = new Thread[1];
    SwingUtilities.invokeAndWait(() -> events[0] = Thread.currentThread());
    synchronized (env.board()) {
      SwingUtilities.invokeLater(this::confirm);
      long end = System.nanoTime() + 10_000_000_000L;
      while (!waitsToRecord(events[0])) {
        assertTrue(System.nanoTime() < end, "the click must wait for the board");
        Thread.onSpinWait();
      }
      env.board().getHistory().getGameInfo().setKomi(8.5);
    }
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals("", result());
    assertTrue(frame.isInScoreMode);
    assertEquals(8.5, window.shown().komi());
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals(shownResult(), result());
  }

  /** The engine tells other rules while the click waits for the board. The control: before it. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aResultWhoseRulesChangeWhileTheClickWaitsIsNotWritten(boolean waits) throws Exception {
    placeFourHandicapStones();
    Lizzie.leelaz.recentRulesLine = "= {\"whiteHandicapBonus\":\"0\"}";
    score();
    ScoreWindow window = (ScoreWindow) env.board().boardGroupInfo.scoreResult;
    Thread[] events = new Thread[1];
    SwingUtilities.invokeAndWait(() -> events[0] = Thread.currentThread());
    String told = "= {\"whiteHandicapBonus\":\"N\"}";
    if (waits) {
      synchronized (env.board()) {
        SwingUtilities.invokeLater(this::confirm);
        long end = System.nanoTime() + 10_000_000_000L;
        while (!waitsToRecord(events[0])) {
          assertTrue(System.nanoTime() < end, "the click must wait for the board");
          Thread.onSpinWait();
        }
        Lizzie.leelaz.recentRulesLine = told;
      }
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals("", result());
    } else {
      Lizzie.leelaz.recentRulesLine = told;
      SwingUtilities.invokeAndWait(() -> env.board().showGroupResult());
    }
    assertEquals(4, window.shown().handicapBonus());
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals(shownResult(), result());
  }

  /** The server corrects the rules of the same game. That has nothing to do with its komi. */
  @ParameterizedTest
  @CsvSource({
    "a new record, false, true", "a new record, true, true", "a new record, false, false",
    "the same record, false, true", "the same record, false, false"
  })
  void aShownScoreFollowsTheCorrectedRulesOfItsOnlineGame(
      String update, boolean readKomi, boolean open) throws Exception {
    Lizzie.config.readKomi = readKomi;
    String chinese = "(;SZ[9]KM[0.5]HA[4]RU[Chinese]AB[cc][gg][cg][gc];W[ee])";
    String japanese = chinese.replace("Chinese", "Japanese");
    OnlineDialog room = room();
    receive(room, chinese);
    score();
    ScoreWindow window = (ScoreWindow) env.board().boardGroupInfo.scoreResult;
    assertEquals(4, window.shown().handicapBonus());
    window.visible = open;

    if (update.equals("a new record")) receive(room, japanese);
    else env.board().syncOnlineHistory(SGFParser.parseSgf(japanese, true), history -> null);
    SwingUtilities.invokeAndWait(() -> {});

    assertTrue(frame.isInScoreMode);
    assertEquals(open, window.visible);
    assertEquals(open ? 0 : 4, window.shown().handicapBonus());
    if (!open) return;
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals(shownResult(), result());
  }

  private void placeFourHandicapStones() {
    for (int[] stone : new int[][] {{2, 2}, {6, 6}, {2, 6}, {6, 2}}) {
      env.board().place(stone[0], stone[1], Stone.BLACK);
    }
    env.board().place(4, 4, Stone.WHITE);
  }

  /** An engine that starts gives its komi while the points are added up or put on display. */
  @ParameterizedTest
  @ValueSource(strings = {"before the points are added up", "while they are put on display"})
  void onlyTheResultOfTheLastKomiIsWritten(String when) throws Exception {
    env.board().getHistory().getGameInfo().setKomiNoMenu(6.5);
    env.board().place(2, 2, Stone.BLACK);
    score();
    ScoreWindow window = (ScoreWindow) env.board().boardGroupInfo.scoreResult;
    Runnable engineStarts =
        () -> {
          Thread engine =
              new Thread(() -> env.board().getHistory().getGameInfo().setKomi(8.5));
          engine.start();
          try {
            engine.join(10_000);
          } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
          }
          assertFalse(engine.isAlive());
        };
    boolean isCounted = when.startsWith("while");
    if (isCounted) window.whileShown = engineStarts;
    else frame.whileDrawing = engineStarts;

    SwingUtilities.invokeAndWait(
        () -> {
          click("btnToggleRules");
          assertEquals(isCounted ? 6.5 : 8.5, window.shown().komi());
          if (isCounted) confirm();
          assertEquals("", result());
        });
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(8.5, window.shown().komi());
    assertTrue(window.shown().territory());
    assertEquals(80 - 8.5, window.shown().blackTotal() - window.shown().whiteTotal());
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals(shownResult(), result());
  }

  private static boolean waitsToRecord(Thread thread) {
    return thread.getState() == Thread.State.BLOCKED
        && List.of(thread.getStackTrace()).stream()
            .anyMatch(call -> call.getMethodName().equals("recordScore"));
  }

  /** Other rooms send their changes into the record on the board, not a whole new record. */
  @ParameterizedTest
  @CsvSource({
    "a comment, (;SZ[9]AB[ba];B[cc]C[note]), true", "a new move, (;SZ[9]AB[ba];B[cc];W[gg]), true",
    "a corrected move, (;SZ[9]AB[ba];B[dd]), false",
    "corrected stones, (;SZ[9]AB[ca];B[cc]), false"
  })
  void theScoreStaysWhileItsPositionIsInTheOnlineRecord(
      String change, String record, boolean stays) throws Exception {
    env.board().setHistory(SGFParser.parseSgf("(;SZ[9]KM[6.5]AB[ba];B[cc])", true));
    env.board().goToMoveNumber(1);
    score();

    env.board().syncOnlineHistory(SGFParser.parseSgf(record, true), history -> null);
    SwingUtilities.invokeAndWait(this::confirm);

    assertEquals(stays, frame.isInScoreMode);
    assertEquals(stays, !result().isEmpty());
  }

  /**
   * Its server sent a newer record during the trial. Another room is another game, and the stones
   * of the trial are not in the game either.
   */
  @ParameterizedTest
  @CsvSource({
    "none, false, true", "a comment, false, true", "another room, false, false",
    "none, true, false"
  })
  void theScoreStaysWhenATrialReturnsToItsOnlineGame(
      String change, boolean duringTrial, boolean stays) throws Exception {
    try (var toolbar = env.installIdleToolbar()) {
      RulesLayerTestHarness.setTrialButton(new JButton());
      OnlineDialog room = room();
      receive(room, "(;SZ[9]AW[aa]AB[ba];B[cc])");
      if (!duringTrial) score();
      SwingUtilities.invokeAndWait(() -> frame.tryPlay(false));
      if (duringTrial) {
        env.board().place(6, 6, Stone.WHITE);
        score();
      }
      if (change.equals("another room")) set(room, OnlineDialog.class, "roomId", 2L);
      if (!change.equals("none")) receive(room, "(;SZ[9]AW[aa]AB[ba];B[cc]C[note])");
      if (!stays) score();
      SwingUtilities.invokeAndWait(() -> frame.tryPlay(false));
      SwingUtilities.invokeAndWait(() -> {});
    }

    assertFalse(frame.isTrying);
    assertEquals(stays, frame.isInScoreMode);
  }

  /** The starting position is edited in place, so the game and its record stay the same objects. */
  @ParameterizedTest
  @CsvSource({
    "erase, false", "replace, false", "add, false", "clear, false",
    "the same stone, true", "erase nothing, true", "side to play, true"
  })
  void theScoreEndsWhenAStoneOfTheStartingPositionChanges(String change, boolean stays)
      throws Exception {
    env.board().setHistory(SGFParser.parseSgf("(;SZ[9]KM[6.5]AB[ee])", true));
    score();
    int black = countBlack(env.board().boardGroupInfo);

    SwingUtilities.invokeAndWait(
        () -> {
          assertTrue(
              switch (change) {
                case "erase" -> env.board().setupEraseStone(4, 4);
                case "replace" -> env.board().setupPlaceStone(4, 4, Stone.WHITE);
                case "add" -> env.board().setupPlaceStone(0, 0, Stone.WHITE);
                case "clear" -> env.board().setupClearAll();
                case "the same stone" -> env.board().setupPlaceStone(4, 4, Stone.BLACK);
                case "erase nothing" -> env.board().setupEraseStone(0, 0);
                case "side to play" -> env.board().setupSetSideToPlay(false);
                default -> throw new AssertionError(change);
              });
          click("confirmResult");
        });
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(stays ? shownResult() : "", result());
    assertEquals(stays, frame.isInScoreMode);
    assertEquals(stays ? 0 : 1, frame.closed);
    assertEquals(black, countBlack(env.board().boardGroupInfo), "the counted stones");
  }

  /** The board reader changes the board on its own thread while the score is drawn and added up. */
  @ParameterizedTest
  @CsvSource({"9, 19", "19, 9", "13, 13"})
  void theScoreIsAddedUpWhileTheBoardChangesItsSize(int size, int newSize) throws Exception {
    env.board().reopen(size, size);
    env.board().place(2, 2, Stone.BLACK);
    frame.whileDrawing =
        () -> {
          Thread reader = new Thread(() -> env.board().reopen(newSize, newSize));
          reader.start();
          try {
            reader.join(10_000);
          } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
          }
        };
    SwingUtilities.invokeAndWait(this::score);
    SwingUtilities.invokeAndWait(() -> {});

    boolean changed = size != newSize;
    assertEquals(newSize, Board.boardWidth);
    assertEquals(!changed, frame.isInScoreMode);
    assertEquals(changed ? 1 : 0, frame.closed);
    ScoreTally shown = env.board().boardGroupInfo.scoreResult.shown();
    assertEquals(changed, shown == null, "only the game on the board is counted");
    LizzieFrame.boardRenderer.drawScore(env.board().boardGroupInfo);
    int corner = newSize - 1;
    SwingUtilities.invokeAndWait(() -> env.board().toggleDeadStoneOrEmptyPoint(corner, corner));
    assertEquals(!changed, frame.isInScoreMode);
  }

  /** The click was already waiting, or came before the window of the old score had closed. */
  @ParameterizedTest
  @CsvSource({
    "btnClose, false, 0, 1", "btnClose, true, 0, 0",
    "btnRecalculate, false, 1, 0", "btnRecalculate, true, 0, 0"
  })
  void aButtonOfAnOldScoreLeavesTheNewGameAlone(
      String button, boolean replaced, int started, int ended) throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    score();
    SwingUtilities.invokeAndWait(
        () -> {
          if (replaced) env.board().clear(false);
          click(button);
          if (replaced) assertFalse(frame.isInScoreMode);
        });

    assertEquals(started, frame.started);
    assertEquals(ended, frame.ended);
  }

  @Test
  void theCurrentPositionIsCountedAgain() throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    score();
    env.board().place(6, 6, Stone.BLACK);
    SwingUtilities.invokeAndWait(() -> click("btnRecalculate"));

    assertTrue(frame.isInScoreMode);
    assertEquals(2, countBlack(env.board().boardGroupInfo), "the counted stones");
  }

  /** The board reader replaces the game right after the button has found its score there. */
  @ParameterizedTest
  @CsvSource({"btnClose, 19", "btnRecalculate, 19", "btnRecalculate, 9"})
  void aButtonDoesNotScoreAGameThatComesMeanwhile(String button, int newSize) throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    score();
    GroupInfo old = env.board().boardGroupInfo;
    int shown = frame.drawn;
    BoardHistoryList other = SGFParser.parseSgf(sgf(newSize), true);
    frame.afterTheCheck = () -> env.board().setHistory(other);
    var engine = RulesLayerTestHarness.allocate(PonderingEngine.class);
    engine.pondering = true;
    Lizzie.leelaz = engine;

    SwingUtilities.invokeAndWait(() -> click(button));
    SwingUtilities.invokeAndWait(() -> {});

    assertSame(other, env.board().getHistory());
    assertFalse(frame.isInScoreMode);
    assertEquals(shown, frame.drawn);
    GroupInfo last = env.board().boardGroupInfo;
    assertTrue(last == old || last.scoreResult == null);
    if (last != old) assertEquals(1, countBlack(last), "the counted stones");
    assertEquals(0, engine.toggled, "the analysis of the new game goes on");
    SwingUtilities.invokeAndWait(() -> env.board().toggleDeadStoneOrEmptyPoint(2, 2));
    assertEquals(shown, frame.drawn);
  }

  /** The new game arrives after the button has asked the engine whether it is analyzing. */
  @Test
  void countingAgainDoesNotStopTheAnalysisOfAGameThatComesMeanwhile() throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    score();
    BoardHistoryList other = SGFParser.parseSgf(sgf(19), true);
    var engine = RulesLayerTestHarness.allocate(PonderingEngine.class);
    engine.pondering = true;
    engine.whenAsked = () -> env.board().setHistory(other);
    Lizzie.leelaz = engine;
    frame.afterTheCheck = () -> {};
    SwingUtilities.invokeAndWait(() -> click("btnRecalculate"));

    assertSame(other, env.board().getHistory());
    assertEquals(0, engine.toggled);
    assertFalse(frame.ponderStatusBeforeScore);
  }

  /** The score stopped the analysis, so closing it starts the analysis again. */
  @ParameterizedTest
  @CsvSource({"true, false", "true, true", "false, false", "false, true"})
  void theAnalysisGoesOnAfterAScoreThatWasCountedAgain(boolean pondering, boolean again)
      throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    var engine = RulesLayerTestHarness.allocate(PonderingEngine.class);
    engine.pondering = pondering;
    Lizzie.leelaz = engine;
    frame.afterTheCheck = () -> {};
    frame.ponderStatusBeforeScore = true; // left over from a score that another game ended
    SwingUtilities.invokeAndWait(() -> {
      frame.startFinalScore();
      assertFalse(engine.pondering);
      if (again) click("btnRecalculate");
      assertFalse(engine.pondering);
      click("btnClose");
    });
    assertEquals(pondering, engine.pondering);
  }

  /** No engine is the primary while a failed change brings the one before back, or after it. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aScoreGoesOnWhenItsEngineLeaves(boolean pondering) throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    var engine = RulesLayerTestHarness.allocate(PonderingEngine.class);
    engine.pondering = pondering;
    Lizzie.leelaz = engine;
    frame.afterTheCheck = () -> {};
    SwingUtilities.invokeAndWait(() -> {
      frame.toggleScoreMode();
      Lizzie.leelaz = null;
      env.board().toggleDeadStoneOrEmptyPoint(2, 2);
      assertTrue(env.board().isScored());
      assertEquals(1, env.board().boardGroupInfo.scoreResult.shown().whiteCaptures());
      frame.toggleScoreMode();
      assertFalse(frame.isInScoreMode);
      env.board().place(3, 3, Stone.WHITE);
    });
    assertEquals(Stone.WHITE, env.board().getStones()[Board.getIndex(3, 3)]);
  }

  /** Nobody knows the rules then, and the points would be wrong without a word. */
  @Test
  void noScoreBeginsWithoutAnEngine() throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    Lizzie.leelaz = null;
    frame.afterTheCheck = () -> {};
    frame.ponderStatusBeforeScore = true;
    SwingUtilities.invokeAndWait(frame::toggleScoreMode);

    assertFalse(frame.isInScoreMode);
    assertSame(null, env.board().boardGroupInfo);
    assertTrue(frame.ponderStatusBeforeScore);
    assertEquals(0, frame.started);
    SwingUtilities.invokeAndWait(() -> env.board().place(3, 3, Stone.WHITE));
    assertEquals(Stone.WHITE, env.board().getStones()[Board.getIndex(3, 3)]);
  }

  /** The rules of the engine give White points for the handicap stones, with and without it. */
  @ParameterizedTest
  @CsvSource({
    "leaves, 4", "leaves and is counted again, 4", "leaves and comes back, 4",
    "tells no rules, 4", "gets other rules, 3", "has no such rules, 4", "tells a blank line, 4",
    "is replaced by an empty one, 4", "is replaced by an empty one and is counted again, 4",
    "is replaced by an empty one before it leaves, 4",
    "is replaced by an empty one before it leaves and is counted again, 4"
  })
  void theScoreOfAHandicapGameKeepsItsRules(String engineDoes, int bonus) throws Exception {
    placeFourHandicapStones();
    var engine = RulesLayerTestHarness.allocate(PonderingEngine.class);
    engine.recentRulesLine = "= {\"whiteHandicapBonus\":\"N\"}";
    Lizzie.leelaz = engine;
    Leelaz empty = new Leelaz("");
    frame.afterTheCheck = () -> {};
    SwingUtilities.invokeAndWait(() -> {
      frame.startFinalScore();
      ScoreTally first = env.board().boardGroupInfo.scoreResult.shown();
      assertEquals(4, first.handicapBonus());
      switch (engineDoes) {
        case "tells no rules" -> engine.recentRulesLine = null;
        case "gets other rules" ->
            engine.recentRulesLine = "= {\"whiteHandicapBonus\":\"N-1\"}";
        case "has no such rules" -> engine.recentRulesLine = "";
        case "tells a blank line" -> engine.recentRulesLine = " ";
        default -> Lizzie.leelaz = engineDoes.contains("empty one") ? empty : null;
      }
      if (engineDoes.contains("before it leaves")) {
        env.board().toggleDeadStoneOrEmptyPoint(4, 4);
        env.board().toggleDeadStoneOrEmptyPoint(4, 4);
        Lizzie.leelaz = null;
      }
      if (engineDoes.endsWith("again")) click("btnRecalculate");
      env.board().toggleDeadStoneOrEmptyPoint(4, 4);
      ScoreTally marked = env.board().boardGroupInfo.scoreResult.shown();
      assertEquals(bonus, marked.handicapBonus());
      assertEquals(1, marked.blackCaptures());
      if (engineDoes.endsWith("back")) Lizzie.leelaz = engine;
      env.board().toggleDeadStoneOrEmptyPoint(4, 4);
      ScoreTally last = env.board().boardGroupInfo.scoreResult.shown();
      assertEquals(first.blackTotal() + 4 - bonus, last.blackTotal());
      assertEquals(first.whiteTotal(), last.whiteTotal());
    });
  }

  /** Engines other than KataGo do not tell their rules. */
  @Test
  void anEngineThatNeverTellsItsRulesGivesNothingForHandicapStones() throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    env.board().place(6, 6, Stone.BLACK);
    env.board().place(4, 4, Stone.WHITE);
    Lizzie.leelaz = new Leelaz("");
    frame.afterTheCheck = () -> {};
    SwingUtilities.invokeAndWait(() -> {
      frame.startFinalScore();
      assertEquals(0, env.board().boardGroupInfo.scoreResult.shown().handicapBonus());
      click("btnRecalculate");
      assertEquals(0, env.board().boardGroupInfo.scoreResult.shown().handicapBonus());
    });
  }

  /** A failed opening gives the score back, but not over the score of a game that came between. */
  @Test
  void aScoreOfAGameThatIsTakenBackEnds() throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    Board.ClearStateSnapshot before = env.board().captureClearState();
    SwingUtilities.invokeAndWait(
        () -> {
          env.board().clear(false);
          score();
          env.board().restoreClearState(before);
          click("confirmResult");
        });
    SwingUtilities.invokeAndWait(() -> {});

    assertFalse(frame.isInScoreMode);
    assertEquals(1, frame.closed);
    assertEquals("", result());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theScoreStaysWhenATrialReturnsToItsGame(boolean sameGame) throws Exception {
    try (var toolbar = env.installIdleToolbar()) {
      RulesLayerTestHarness.setTrialButton(new JButton());
      env.board().place(2, 2, Stone.BLACK);
      score();
      SwingUtilities.invokeAndWait(() -> frame.tryPlay(false));
      env.board().place(3, 3, Stone.WHITE);
      if (!sameGame) {
        BoardHistoryList other = SGFParser.parseSgf(sgf(9), true);
        SwingUtilities.invokeAndWait(
            () -> {
              env.board().setHistory(other);
              score();
            });
      }

      SwingUtilities.invokeAndWait(() -> frame.tryPlay(false));
      SwingUtilities.invokeAndWait(() -> {});
    }

    assertFalse(frame.isTrying);
    assertEquals(1, env.board().getHistory().getMoveNumber());
    assertEquals(sameGame, frame.isInScoreMode);
    assertEquals(sameGame ? 0 : 1, frame.closed);
  }

  /** The first score had stones of the trial. The record that came then does not have them. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aNewScoreOfTheRecordStaysAfterTheTrial(boolean countsTheTrialFirst) throws Exception {
    try (var toolbar = env.installIdleToolbar()) {
      RulesLayerTestHarness.setTrialButton(new JButton());
      OnlineDialog room = room();
      receive(room, "(;SZ[9]AW[aa]AB[ba];B[cc])");
      SwingUtilities.invokeAndWait(() -> frame.tryPlay(false));
      env.board().place(6, 6, Stone.WHITE);
      if (countsTheTrialFirst) score();
      receive(room, "(;SZ[9]AW[aa]AB[ba];B[cc]C[note])");
      assertFalse(frame.isInScoreMode);
      score();
      SwingUtilities.invokeAndWait(() -> frame.tryPlay(false));
      SwingUtilities.invokeAndWait(() -> {});
    }

    assertFalse(frame.isTrying);
    assertTrue(frame.isInScoreMode);
    SwingUtilities.invokeAndWait(this::confirm);
    assertEquals(shownResult(), result());
  }

  /** The board of the failed game had another size, or the same. Nothing drew the points on it. */
  @ParameterizedTest
  @CsvSource({"9, a.gib", "19, a.gib", "19, a.sgf"})
  void theScoreStaysWhenAnotherGameCannotBeOpened(int size, String name) throws Exception {
    env.board().reopen(size, size);
    env.board().place(2, 2, Stone.BLACK);
    BoardHistoryList game = env.board().getHistory();
    String other = name.equals("a.gib") ? gib() : file(name, 19);
    score();
    int shown = frame.drawn;

    frame.failsToOpen = true;
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            assertFalse(
                name.equals("a.gib") ? GIBParser.load(other) : SGFParser.load(other, false, false));
          } catch (IllegalStateException failedToOpen) {
            assertEquals("a.gib", name);
          } catch (IOException unreadable) {
            throw new AssertionError(unreadable);
          }
        });
    SwingUtilities.invokeAndWait(() -> {});

    assertSame(game, env.board().getHistory());
    assertEquals(size, Board.boardWidth);
    assertTrue(frame.isInScoreMode);
    assertEquals(0, frame.closed);
    assertEquals(shown, frame.drawn);
  }

  @Test
  void theScoreCountsTheCapturesOfItsPosition() {
    env.board().place(0, 0, Stone.WHITE);
    env.board().place(1, 0, Stone.BLACK);
    env.board().place(8, 8, Stone.WHITE);
    env.board().place(0, 1, Stone.BLACK);
    score();
    ScoreWindow window = (ScoreWindow) env.board().boardGroupInfo.scoreResult;

    env.board().previousMove(false);
    onEdt(() -> env.board().getHistory().getGameInfo().setKomi(0.5));

    assertEquals(1, window.captures());
  }

  @Test
  void theScoreCountsTheHandicapStonesOfItsPosition() {
    env.board().place(2, 2, Stone.BLACK);
    env.board().place(6, 6, Stone.BLACK);
    env.board().place(4, 4, Stone.WHITE);
    Lizzie.leelaz.recentRulesLine = "= {\"whiteHandicapBonus\":\"N\"}";
    score();
    ScoreWindow window = (ScoreWindow) env.board().boardGroupInfo.scoreResult;
    assertEquals(2, window.shown().handicapBonus());

    env.board().previousMove(false);
    env.board().previousMove(false);
    onEdt(() -> env.board().getHistory().getGameInfo().setKomi(0.5));

    assertEquals(2, window.shown().handicapBonus());
  }

  private static void onEdt(Runnable task) {
    if (SwingUtilities.isEventDispatchThread()) {
      task.run();
      return;
    }
    try {
      SwingUtilities.invokeAndWait(task);
    } catch (InterruptedException | InvocationTargetException failure) {
      throw new AssertionError(failure);
    }
  }

  private void confirm() {
    click("confirmResult");
  }

  /** Clicks the real button of the score window, which has no screen here. */
  private void click(String name) {
    ScoreResult window = env.board().boardGroupInfo.scoreResult;
    try {
      set(window, ScoreResult.class, "dialogPane", new JPanel());
      set(window, ScoreResult.class, "buttonBar", new JPanel());
      var buttons = ScoreResult.class.getDeclaredMethod("initButtonBar");
      buttons.setAccessible(true);
      buttons.invoke(window);
      var button = ScoreResult.class.getDeclaredField(name);
      button.setAccessible(true);
      ((JButton) button.get(window)).doClick(0);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private String shownResult() {
    String result = env.board().boardGroupInfo.scoreResult.shown().result();
    assertFalse(result.isEmpty());
    return result;
  }

  private String result() {
    return env.board().getHistory().getGameInfo().getResult();
  }

  private static OnlineDialog room() throws Exception {
    OnlineDialog room = RulesLayerTestHarness.allocate(OnlineDialog.class);
    set(room, OnlineDialog.class, "type", YikeUrlInfo.TYPE_NEW_LIVE_ROOM);
    set(room, OnlineDialog.class, "branchIds", new HashMap<>());
    set(room, OnlineDialog.class, "txtUrl", new JTextField());
    var noSession =
        Class.forName(OnlineDialog.class.getName() + "$YikeSessionState")
            .getDeclaredMethod("empty");
    noSession.setAccessible(true);
    set(room, OnlineDialog.class, "activeYikeSession", noSession.invoke(null));
    set(room, OnlineDialog.class, "pendingYikeSession", noSession.invoke(null));
    return room;
  }

  private static int countBlack(GroupInfo score) {
    return Collections.frequency(List.of(score.oriStones), Stone.BLACK);
  }

  private static void receive(OnlineDialog room, String sgf) throws Exception {
    String payload = new JSONObject().put("result", new JSONObject().put("sgf", sgf)).toString();
    SwingUtilities.invokeAndWait(() -> room.parseSgf(payload, "", 0, false, false));
    SwingUtilities.invokeAndWait(() -> {});
  }

  private static void set(Object target, Class<?> owner, String name, Object value)
      throws ReflectiveOperationException {
    var field = owner.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  /** The same as the button that counts the points, without a real window. */
  private void score() {
    onEdt(
        () -> {
          env.board().countPoints();
          env.board().boardGroupInfo.scoreResult =
              RulesLayerTestHarness.allocate(ScoreWindow.class);
          env.board().showGroupResult();
        });
  }

  private String file(String name, int size) throws Exception {
    return Files.writeString(temp.resolve(name), sgf(size)).toString();
  }

  private String gib() throws IOException {
    String moves = "STO 0 1 1 3 3\nSTO 0 2 2 15 15\n";
    return Files.writeString(
            temp.resolve("a.gib"), "\\[GAMEINFOMAIN=GONGJE:65,\\]\r\n" + moves)
        .toString();
  }

  private static String sgf(int size) {
    return "(;GM[1]SZ[" + size + "]KM[6.5];B[cc];W[gg])";
  }

  private static final class PonderingEngine extends Leelaz {
    private int toggled;
    private boolean pondering;
    private Runnable whenAsked;

    private PonderingEngine() throws IOException {
      super("");
    }

    /** A stub has no process that could confirm the line. */
    @Override
    public featurecat.lizzie.analysis.KataGoRules currentConfirmedRules() {
      return featurecat.lizzie.analysis.KataGoRules.parse(recentRulesLine).orElse(null);
    }

    @Override
    public boolean isPondering() {
      if (whenAsked != null) whenAsked.run();
      return pondering;
    }

    @Override
    public void togglePonder() {
      toggled++;
      pondering = !pondering;
    }

    @Override
    public void ponder() {
      pondering = true;
    }
  }

  private static final class ScoreWindow extends ScoreResult {
    private Runnable whileShown;
    private boolean visible;

    private ScoreWindow() {
      super(null);
    }

    @Override
    protected void draw(ScoreTally tally) {
      if (whileShown == null) return;
      Runnable change = whileShown;
      whileShown = null;
      change.run();
    }

    private int captures() {
      return shown().blackCaptures() + shown().whiteCaptures();
    }

    @Override
    public boolean isVisible() {
      return visible;
    }

    @Override
    public void setVisible(boolean shows) {
      visible = shows;
    }
  }

  private static final class ScoringFrame extends LizzieFrame {
    private int drawn;
    private int closed;
    private int started;
    private int ended;
    private Runnable whileDrawing;
    private Runnable afterTheCheck;
    private List<String> offEdt;
    private boolean failsToOpen;

    @Override
    public void drawScore(GroupInfo info) {
      drawn++;
      if (info.scoreResult == null) {
        info.scoreResult = RulesLayerTestHarness.allocate(ScoreWindow.class);
      }
      if (whileDrawing == null) return;
      Runnable change = whileDrawing;
      whileDrawing = null;
      change.run();
    }

    @Override
    public void showFinalScore() {
      started++;
      if (afterTheCheck == null) return;
      afterTheCheck.run();
      super.showFinalScore();
    }

    @Override
    public void endFinalScore() {
      ended++;
      if (afterTheCheck != null) afterTheCheck.run();
      super.endFinalScore();
    }

    @Override
    public void clearScore() {
      closed++;
      if (!SwingUtilities.isEventDispatchThread()) offEdt.add("clearScore");
    }

    @Override
    public void refresh() {}

    @Override
    public void refresh(int mode) {}

    @Override
    public void resetTitle() {}

    @Override
    public void setPlayers(String whitePlayer, String blackPlayer) {
      if (failsToOpen) throw new IllegalStateException("The game could not be opened");
    }

    @Override
    public String getTitle() {
      return "";
    }

    @Override
    public void setTitle(String title) {}

    @Override
    public void synchronizeRestoredGame(boolean resumeAnalysis) {}

    @Override
    public void setResult(String result) {}

    @Override
    public void clearKataEstimate() {}

    @Override
    public void requestProblemListRefresh() {}

    @Override
    protected void scheduleMovelistRefreshAfterKifuLoad() {}

    @Override
    public void scheduleResumeAnalysisAfterLoad(int delayMillis, Runnable action) {}

    @Override
    public void updateTitle() {}

    @Override
    public boolean stopAiPlayingAndPolicy() {
      return false;
    }
  }
}
