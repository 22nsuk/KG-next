package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.OnlineDialog;
import featurecat.lizzie.gui.SubBoardRenderer;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.GIBParser;
import featurecat.lizzie.rules.Movelist;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Switching a 19x19 board to an engine whose own board size is 13x13. */
class EngineManagerSetupBoardSwitchTest {
  private final EngineManager previousManager = Lizzie.engineManager;
  private final JFontMenu previousEngineMenu = Menu.engineMenu;
  private final int previousEngineNo = EngineManager.currentEngineNo;
  private final int previousEngineNo2 = EngineManager.currentEngineNo2;
  private final Leelaz previousSecondEngine = Lizzie.leelaz2;
  private final SubBoardRenderer previousSubBoardRenderer = LizzieFrame.subBoardRenderer;
  private RulesLayerTestHarness rules;
  private AutoCloseable toolbar;
  private SwitchedEngine target;
  private DeferredSynchronizationManager manager;
  /** Runs once, after the switch looked at the board and before it changes anything. */
  private Runnable whileTheSwitchIsPrepared;
  private BoardHistoryNode loadedRoot;

  @BeforeEach
  void openBoard() throws Exception {
    rules = RulesLayerTestHarness.open(19);
    toolbar = rules.installIdleToolbar();
    Lizzie.config.fastChange = true;
    Lizzie.config.extraMode = ExtraMode.Normal;
    Lizzie.config.persisted = new JSONObject().put("ui-persist", new JSONObject());
    LizzieFrame.subBoardRenderer = new SubBoardRenderer(false);
    Menu.engineMenu = new JFontMenu();
    SwitchedEngine current = new SwitchedEngine(19);
    current.run();
    target = new SwitchedEngine(13);
    manager = new DeferredSynchronizationManager(List.of(current, target));
    Lizzie.engineManager = manager;
    Lizzie.setPrimaryEngine(current);
    EngineManager.isEmpty = false;
    EngineManager.currentEngineNo = 0;
    EngineManager.currentEngineNo2 = -1;
  }

  @AfterEach
  void closeBoard() throws Exception {
    Board.beforeHistoryOverwriteEngineForward = null;
    if (manager.afterSync != null) manager.afterSync.run();
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
    toolbar.close();
    rules.close();
    LizzieFrame.subBoardRenderer = previousSubBoardRenderer;
    Lizzie.leelaz2 = previousSecondEngine;
    Lizzie.engineManager = previousManager;
    Menu.engineMenu = previousEngineMenu;
    EngineManager.currentEngineNo = previousEngineNo;
    EngineManager.currentEngineNo2 = previousEngineNo2;
  }

  @ParameterizedTest
  @CsvSource({
    "(;SZ[19]HA[2]AB[pd][dp]), true",
    "(;SZ[19]HA[2]AB[pd][dp]), false",
    "(;SZ[19]AB[pd]AW[dp]PL[W]), true",
    "(;SZ[19]AB[pd]AW[dp]PL[W]), false"
  })
  void stonesPlacedBeforeTheFirstMoveStay(String sgf, boolean running) throws Exception {
    assertTrue(SGFParser.loadFromString(sgf, false));
    BoardHistoryNode root = Lizzie.board.getHistory().getStart();
    Stone[] stones = root.getData().stones.clone();
    if (running) target.run();

    manager.switchEngine(1, true);

    assertSame(target, Lizzie.leelaz);
    assertSame(root, Lizzie.board.getHistory().getStart());
    assertEquals(List.of(stones), List.of(root.getData().stones));
    assertEquals(19, Board.boardWidth);
    assertEquals(19, Board.boardHeight);
    assertEquals(19, target.width);
    assertEquals(19, target.height);
    assertNotNull(manager.synchronization);
    manager.synchronization.run();
    String sent = target.snapshots.get(target.snapshots.size() - 1);
    assertTrue(sent.contains("SZ[19]") && sent.contains("[pd]") && sent.contains("[dp]"), sent);
  }

  /** Older paths keep the stones only in the start list, beside an empty first node. */
  @Test
  void stonesOfTheStartListStay() {
    Movelist stone = new Movelist();
    stone.x = 15;
    stone.y = 3;
    stone.isblack = true;
    stone.movenum = 1;
    Lizzie.board.startStonelist = new ArrayList<>(List.of(stone));
    Lizzie.board.hasStartStone = true;
    target.run();

    manager.switchEngine(1, true);

    assertEquals(19, Board.boardWidth);
    assertTrue(Lizzie.board.hasStartStone);
    assertEquals(1, Lizzie.board.startStonelist.size());
  }

  @ParameterizedTest
  @CsvSource({"true, false", "false, false", "true, true", "false, true"})
  void anEmptyBoardTakesTheSizeOfTheNewEngine(boolean running, boolean noHandicapStones) {
    // A game set up with a handicap of 0 sets this without placing a stone.
    Lizzie.board.hasStartStone = noHandicapStones;
    if (running) target.run();

    manager.switchEngine(1, true);

    assertSame(target, Lizzie.leelaz);
    assertEquals(13, Board.boardWidth);
    assertEquals(13, Board.boardHeight);
    assertEquals(13, target.width);
    assertEquals(13, target.height);
  }

  /** The game is only off the board: ending the trial or undoing the edit brings it back. */
  @ParameterizedTest
  @CsvSource({"trial, true", "trial, false", "deleted, true", "deleted, false"})
  void aGameThatCanBeBroughtBackStays(String how, boolean running) throws Exception {
    assertTrue(SGFParser.loadFromString("(;SZ[19];B[pd])", false));
    Board board = Lizzie.board;
    if (how.equals("trial")) {
      while (board.getHistory().previous().isPresent()) {}
      RulesLayerTestHarness.setTrialButton(new javax.swing.JButton());
      javax.swing.SwingUtilities.invokeAndWait(() -> Lizzie.frame.tryPlay(false));
      assertTrue(Lizzie.frame.isTrying);
      // The menu can drop the undo during a trial. The snapshot is then the only copy.
      board.cleanedittemp();
    } else {
      board.getHistory().toStart();
      board.deleteMoveNoHintAfter();
    }
    assertTrue(board.getHistory().isEmptyBoard());
    if (running) target.run();

    manager.switchEngine(1, true);

    assertSame(target, Lizzie.leelaz);
    assertEquals(19, Board.boardWidth);
    assertEquals(19, target.width);
    if (how.equals("trial")) board.restoreGameState(Lizzie.frame.getTrialSnapshot());
    else board.cleanedit();
    assertEquals(Stone.BLACK, board.getHistory().getMainEnd().getData().stones[Board.getIndex(15, 3)]);
  }

  /** Clearing the board drops the undo too, so such a board is empty. */
  @Test
  void aClearedBoardTakesTheSizeOfTheNewEngine() {
    assertTrue(SGFParser.loadFromString("(;SZ[19];B[pd])", false));
    Lizzie.board.getHistory().toStart();
    Lizzie.board.deleteMoveNoHintAfter();
    assertTrue(Lizzie.board.canUndoEdit());
    Lizzie.board.clear(false);

    manager.switchEngine(1, true);

    assertSame(target, Lizzie.leelaz);
    assertEquals(13, Board.boardWidth);
    assertEquals(13, target.width);
  }

  @ParameterizedTest
  @CsvSource({
    "(;SZ[19]HA[2]AB[pd][dp]), 13, 19, true",
    "(;SZ[19]HA[2]AB[pd][dp]), 13, 19, false",
    "(;SZ[19];B[pd];W[dp]), 13, 19, true",
    "(;SZ[9]HA[2]AB[gc][cg]), 13, 9, true",
    "(;SZ[9]HA[2]AB[gc][cg]), 13, 9, false",
    "(;SZ[13]HA[2]AB[jd][dj]), 13, 13, true",
    "(;SZ[13]HA[2]AB[jd][dj]), 13, 13, false",
    "(;SZ[9]HA[2]AB[gc][cg]), 19, 9, true",
    "(;SZ[9]HA[2]AB[gc][cg]), 19, 9, false"
  })
  void aGameLoadedWhileTheSwitchIsPreparedStays(
      String sgf, int engineSize, int gameSize, boolean running) throws Exception {
    target.width = target.height = target.oriWidth = target.oriHeight = engineSize;
    if (running) target.run();
    loadWhileTheSwitchIsPrepared(sgf);

    manager.switchEngine(1, true);

    assertNotNull(loadedRoot);
    assertSame(target, Lizzie.leelaz);
    assertSame(loadedRoot, Lizzie.board.getHistory().getStart());
    assertEquals(gameSize, Board.boardWidth);
    assertEquals(gameSize, Board.boardHeight);
    assertEquals(gameSize, target.width);
    assertEquals(gameSize, target.height);
    manager.synchronization.run();
    assertSame(loadedRoot, Lizzie.board.getHistory().getStart());
    assertEquals(gameSize, target.width);
  }

  @ParameterizedTest
  @CsvSource({"13, true", "13, false", "19, true", "19, false"})
  void anEmptyGameLoadedWhileTheSwitchIsPreparedTakesTheSizeOfTheNewEngine(
      int engineSize, boolean running) {
    target.width = target.height = target.oriWidth = target.oriHeight = engineSize;
    if (running) target.run();
    loadWhileTheSwitchIsPrepared("(;SZ[9])");

    manager.switchEngine(1, true);

    assertNotNull(loadedRoot);
    assertSame(target, Lizzie.leelaz);
    assertEquals(engineSize, Board.boardWidth);
    assertEquals(engineSize, Board.boardHeight);
    assertEquals(engineSize, target.width);
    assertEquals(engineSize, target.height);
  }

  /** The second engine never changes the board. It takes the size of the game that is there now. */
  @ParameterizedTest
  @CsvSource({"true", "false"})
  void theSecondEngineTakesTheSizeOfAGameLoadedWhileTheSwitchIsPrepared(boolean running) {
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    if (running) target.run();
    loadWhileTheSwitchIsPrepared("(;SZ[9]HA[2]AB[gc][cg])");

    manager.switchEngine(1, false);

    assertNotNull(loadedRoot);
    assertSame(target, Lizzie.leelaz2);
    assertSame(loadedRoot, Lizzie.board.getHistory().getStart());
    assertEquals(9, Board.boardWidth);
    assertEquals(9, target.width);
    assertEquals(9, target.height);
  }

  /** The board was emptied for the game, and the switch comes before the loading goes on. */
  @ParameterizedTest
  @CsvSource({"19, true", "19, false", "9, true", "9, false"})
  void aGibGameStaysWhenTheSwitchMeetsItsLoading(int sizeBefore, boolean running) {
    assertTrue(SGFParser.loadFromString("(;SZ[" + sizeBefore + "];B[cc];W[gg])", false));
    if (running) target.run();
    GIBParser.PreparedGame game =
        GIBParser.prepareFileContent(
            "INI 0 1 2\nSTO 0 2 2 16 16\nSTO 0 3 1 2 2\nSKI 0 4\nSTO 0 5 1 9 9\n");
    switchWhenTheBoardIsEmptied();

    assertTrue(GIBParser.loadPreparedGame(game));

    assertSame(target, Lizzie.leelaz);
    assertEquals(19, Board.boardWidth);
    assertEquals(19, Board.boardHeight);
    assertEquals(6, Lizzie.board.getHistory().mainTrunkLength());
    manager.synchronization.run();
    assertEquals(19, target.width);
    assertEquals(19, target.height);
    assertEquals(6, Lizzie.board.getHistory().mainTrunkLength());
  }

  /** The remote game has no stone yet, so the switch gives the board the size of the engine. */
  @ParameterizedTest
  @CsvSource({"9, true", "9, false", "19, true", "19, false"})
  void theBoardReturnsToTheSizeThatReadBoardReads(int size, boolean emptyFrameFirst)
      throws Exception {
    ReadBoard readBoard = connectReadBoard();
    readBoard.parseLine("start " + size + " " + size);
    if (emptyFrameFirst) readFrame(readBoard, size);
    manager.switchEngine(1, true);
    assertEquals(13, Board.boardWidth, "the switch must have changed the size");

    readFrame(readBoard, size, 0, 2);

    assertEquals(size, Board.boardWidth);
    assertEquals(size, Board.boardHeight);
    assertEquals(2, stonesOnTheBoard());
    manager.synchronization.run();
    assertEquals(size, target.width);
    assertEquals(size, target.height);
    readFrame(readBoard, size, 0, 2, 4);
    assertEquals(3, stonesOnTheBoard());
  }

  /** ReadBoard tells about a frame before its rows, and the first row is what resizes the board. */
  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void theFirstFoxMoveIsAMoveAfterTheSizeReturns(boolean switched, boolean emptyFrameFirst)
      throws Exception {
    ReadBoard readBoard = connectReadBoard();
    readBoard.parseLine("start 19 19");
    if (emptyFrameFirst) {
      describeFoxFrame(readBoard, 0);
      readFrame(readBoard, 19);
    }
    if (switched) manager.switchEngine(1, true);

    describeFoxFrame(readBoard, 1);
    readFrame(readBoard, 19, 60);

    BoardHistoryNode move = Lizzie.board.getHistory().getCurrentHistoryNode();
    assertEquals(19, Board.boardWidth);
    assertEquals(1, stonesOnTheBoard());
    assertTrue(move.getData().isMoveNode());
    assertEquals(1, move.getData().moveNumber);
    assertFalse(move.getData().blackToPlay);
    assertSame(Lizzie.board.getHistory().getStart(), move.previous().orElseThrow());
  }

  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void whiteBeginsAFoxHandicapGameAfterTheSizeReturns(boolean switched, boolean emptyFrameFirst)
      throws Exception {
    ReadBoard readBoard = connectReadBoard();
    readBoard.parseLine("start 19 19");
    if (emptyFrameFirst) {
      describeFoxFrame(readBoard, 0);
      readFrame(readBoard, 19);
    }
    if (switched) manager.switchEngine(1, true);

    describeFoxFrame(readBoard, 0);
    String[] cells = emptyCells(19);
    cells[60] = cells[300] = "1";
    readCells(readBoard, 19, cells);

    assertEquals(19, Board.boardWidth);
    assertEquals(2, stonesOnTheBoard());
    assertEquals(0, Lizzie.board.getHistory().getData().moveNumber);
    assertFalse(Lizzie.board.getHistory().isBlacksTurn());
  }

  /** The room decides the size of its board, also before the first move. The engine follows. */
  @ParameterizedTest
  @CsvSource({"true", "false"})
  void anOnlineGameWithoutAMoveKeepsItsBoardAndGoesOn(boolean running) throws Exception {
    if (running) target.run();
    try (OnlineGame online = new OnlineGame(true)) {
      Lizzie.board.clearForOnline();

      manager.switchEngine(1, true);

      assertSame(target, Lizzie.leelaz);
      assertEquals(0, online.stops());
      assertTrue(LizzieFrame.urlSgf);
      assertEquals(19, Board.boardWidth);
      manager.synchronization.run();
      assertEquals(19, target.width);
      assertEquals(19, target.height);
    }
  }

  @Test
  void theBoardTakesTheSizeOfTheEngineAgainAfterTheOnlineGame() throws Exception {
    try (OnlineGame online = new OnlineGame(false)) {
      Lizzie.board.clearForOnline();
      manager.switchEngine(1, true);
      assertEquals(13, Board.boardWidth);
      assertEquals(0, online.stops());
    }
  }

  /** The browser feeds the board of a Yike game, whatever its window shows to ReadBoard. */
  @ParameterizedTest
  @CsvSource({"yike, false", "yike, true", "generic, true"})
  void aFrameDoesNotTakeTheBoardFromAnOnlineGame(String platform, boolean following)
      throws Exception {
    ReadBoard readBoard = connectReadBoard();
    readBoard.parseLine("start 19 19");
    Lizzie.board.reopen(13, 13);
    try (OnlineGame online = new OnlineGame(following)) {
      BoardHistoryNode root = Lizzie.board.getHistory().getStart();
      readBoard.parseLine("syncPlatform " + platform);
      readFrame(readBoard, 19, 60);

      assertSame(root, Lizzie.board.getHistory().getStart());
      assertEquals(13, Board.boardWidth);
      assertEquals(0, stonesOnTheBoard());
      assertEquals(0, online.stops());
    }
  }

  @Test
  void aGameOfAnotherSizeStaysWhileReadBoardReads() throws Exception {
    ReadBoard readBoard = connectReadBoard();
    readBoard.parseLine("start 9 9");
    assertTrue(SGFParser.loadFromString("(;SZ[13]HA[2]AB[jd][dj])", false));
    BoardHistoryNode root = Lizzie.board.getHistory().getStart();

    readFrame(readBoard, 9, 0, 2);

    assertSame(root, Lizzie.board.getHistory().getStart());
    assertEquals(13, Board.boardWidth);
    assertEquals(2, stonesOnTheBoard());
  }

  @Test
  void aNewGameAgainstTheEngineKeepsItsSizeWhileReadBoardReads() throws Exception {
    ReadBoard readBoard = connectReadBoard();
    readBoard.parseLine("start 9 9");
    Lizzie.board.reopen(13, 13);
    Lizzie.frame.isPlayingAgainstLeelaz = true;

    readFrame(readBoard, 9, 0, 2);

    assertEquals(13, Board.boardWidth);
    assertEquals(0, stonesOnTheBoard());
  }

  private void switchWhenTheBoardIsEmptied() {
    Board.beforeHistoryOverwriteEngineForward =
        () -> {
          Board.beforeHistoryOverwriteEngineForward = null;
          manager.switchEngine(1, true);
        };
  }

  private static ReadBoard connectReadBoard() throws Exception {
    ReadBoard readBoard = RulesLayerTestHarness.allocate(ReadBoard.class);
    setField(readBoard, "conflictTracker", new SyncConflictTracker());
    setField(readBoard, "historyJumpTracker", new SyncHistoryJumpTracker());
    setField(readBoard, "localNavigationTracker", new SyncLocalNavigationTracker());
    readBoard.tempcount = new ArrayList<>();
    Lizzie.frame.readBoard = readBoard;
    return readBoard;
  }

  private static void setField(ReadBoard readBoard, String name, Object value) throws Exception {
    var field = ReadBoard.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(readBoard, value);
  }

  /** Sends one complete frame. The stones at these points of it are black and white in turn. */
  private static void readFrame(ReadBoard readBoard, int size, int... points) {
    String[] cells = emptyCells(size);
    for (int i = 0; i < points.length; i++) cells[points[i]] = i % 2 == 0 ? "1" : "2";
    readCells(readBoard, size, cells);
  }

  private static String[] emptyCells(int size) {
    String[] cells = new String[size * size];
    Arrays.fill(cells, "0");
    return cells;
  }

  private static void readCells(ReadBoard readBoard, int size, String[] cells) {
    for (int row = 0; row < size; row++) {
      readBoard.parseLine(
          "re=" + String.join(",", Arrays.copyOfRange(cells, row * size, (row + 1) * size)));
    }
    readBoard.parseLine("end");
  }

  private static void describeFoxFrame(ReadBoard readBoard, int moveNumber) {
    readBoard.parseLine("syncPlatform fox");
    readBoard.parseLine("roomToken 1");
    readBoard.parseLine("liveTitleMove " + moveNumber);
    readBoard.parseLine("foxMoveNumber " + moveNumber);
    readBoard.parseLine("lastMoveSource none");
  }

  private static final class OnlineGame implements AutoCloseable {
    private final OnlineDialog previousDialog = LizzieFrame.onlineDialog;
    private final boolean previousFollowing = LizzieFrame.urlSgf;
    private final CountingOnlineDialog dialog =
        RulesLayerTestHarness.allocate(CountingOnlineDialog.class);

    private OnlineGame(boolean following) throws Exception {
      LizzieFrame.onlineDialog = dialog;
      LizzieFrame.urlSgf = following;
    }

    private int stops() {
      return dialog.stops;
    }

    @Override
    public void close() {
      LizzieFrame.onlineDialog = previousDialog;
      LizzieFrame.urlSgf = previousFollowing;
    }
  }

  private static final class CountingOnlineDialog extends OnlineDialog {
    private int stops;

    private CountingOnlineDialog() {
      super(null);
    }

    @Override
    public void stopSync() {
      stops++;
    }
  }

  private static long stonesOnTheBoard() {
    return Arrays.stream(Lizzie.board.getHistory().getStones())
        .filter(stone -> !stone.isEmpty())
        .count();
  }

  private void loadWhileTheSwitchIsPrepared(String sgf) {
    whileTheSwitchIsPrepared =
        () -> {
          assertTrue(SGFParser.loadFromString(sgf, false));
          loadedRoot = Lizzie.board.getHistory().getStart();
        };
  }

  private static final class DeferredSynchronizationManager extends EngineManager {
    private Runnable synchronization;
    private Runnable afterSync;

    private DeferredSynchronizationManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void synchronizeEngineWhenReady(
        Leelaz engine, Runnable synchronization, Runnable afterSync) {
      this.synchronization = synchronization;
      this.afterSync = afterSync;
    }
  }

  private final class SwitchedEngine extends Leelaz {
    private final List<String> snapshots = new ArrayList<>();

    private SwitchedEngine(int size) throws IOException {
      super("");
      width = height = oriWidth = oriHeight = size;
    }

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      Runnable action = whileTheSwitchIsPrepared;
      whileTheSwitchIsPrepared = null;
      if (action != null) action.run();
      return super.beginExclusiveGtpLifecycleReservation(owner);
    }

    private void run() {
      ExactSnapshotRestoreProtocolFixture.install(
          this,
          true,
          command -> {
            if (command.startsWith("loadsgf ")) {
              snapshots.add(Files.readString(Path.of(command.substring("loadsgf ".length()))));
            }
            return ExactSnapshotRestoreProtocolFixture.Response.success();
          });
      started = true;
      isLoaded = true;
    }

    @Override
    public void startEngine(int index) {
      run();
    }

    @Override
    public void ponder() {}
  }
}
