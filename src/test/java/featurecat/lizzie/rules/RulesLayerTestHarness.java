package featurecat.lizzie.rules;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.gui.BoardRenderer;
import featurecat.lizzie.gui.BottomToolbar;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.WinrateGraph;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;

/**
 * Minimal headless fixture for Board / SGFParser rules tests. Stubs GUI and engine callbacks so
 * play, capture, history jumps, parse, and save can run without a window, network, or KataGo.
 */
public final class RulesLayerTestHarness implements AutoCloseable {
  private final TrackingBoard ownedBoard;
  private final LizzieFrame ownedFrame;
  private final int previousBoardWidth;
  private final int previousBoardHeight;
  private final Board previousBoard;
  private final LizzieFrame previousFrame;
  private final Menu previousMenu;
  private final WinrateGraph previousWinrateGraph;
  private final BoardRenderer previousBoardRenderer;
  private final Leelaz previousLeelaz;
  private final Config previousConfig;
  private final boolean previousEngineEmpty;
  private final boolean previousSavingRaw;
  private final boolean previousUrlSgf;
  private final boolean previousCanGoAfterload;
  private final String previousFileNameTitle;
  private final featurecat.lizzie.analysis.EngineFollowController previousEngineFollowController;

  private RulesLayerTestHarness(
      TrackingBoard ownedBoard,
      LizzieFrame ownedFrame,
      int previousBoardWidth,
      int previousBoardHeight,
      Board previousBoard,
      LizzieFrame previousFrame,
      Menu previousMenu,
      WinrateGraph previousWinrateGraph,
      BoardRenderer previousBoardRenderer,
      Leelaz previousLeelaz,
      Config previousConfig,
      boolean previousEngineEmpty,
      boolean previousSavingRaw,
      boolean previousUrlSgf,
      boolean previousCanGoAfterload,
      String previousFileNameTitle,
      featurecat.lizzie.analysis.EngineFollowController previousEngineFollowController) {
    this.ownedBoard = ownedBoard;
    this.ownedFrame = ownedFrame;
    this.previousBoardWidth = previousBoardWidth;
    this.previousBoardHeight = previousBoardHeight;
    this.previousBoard = previousBoard;
    this.previousFrame = previousFrame;
    this.previousMenu = previousMenu;
    this.previousWinrateGraph = previousWinrateGraph;
    this.previousBoardRenderer = previousBoardRenderer;
    this.previousLeelaz = previousLeelaz;
    this.previousConfig = previousConfig;
    this.previousEngineEmpty = previousEngineEmpty;
    this.previousSavingRaw = previousSavingRaw;
    this.previousUrlSgf = previousUrlSgf;
    this.previousCanGoAfterload = previousCanGoAfterload;
    this.previousFileNameTitle = previousFileNameTitle;
    this.previousEngineFollowController = previousEngineFollowController;
  }

  public static RulesLayerTestHarness open() throws Exception {
    return open(5);
  }

  public static RulesLayerTestHarness open(int boardSize) throws Exception {
    int previousBoardWidth = Board.boardWidth;
    int previousBoardHeight = Board.boardHeight;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    WinrateGraph previousWinrateGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousBoardRenderer = LizzieFrame.boardRenderer;
    Leelaz previousLeelaz = Lizzie.leelaz;
    Config previousConfig = Lizzie.config;
    boolean previousEngineEmpty = EngineManager.isEmpty;
    boolean previousSavingRaw = LizzieFrame.isSavingRaw;
    boolean previousUrlSgf = LizzieFrame.urlSgf;
    boolean previousCanGoAfterload = LizzieFrame.canGoAfterload;
    String previousFileNameTitle = LizzieFrame.fileNameTitle;
    featurecat.lizzie.analysis.EngineFollowController previousEngineFollowController =
        Lizzie.engineFollowController;

    Board.boardWidth = boardSize;
    Board.boardHeight = boardSize;
    Zobrist.init();

    TrackingBoard board = allocate(TrackingBoard.class);
    board.movelistwr = new ArrayList<>();
    board.setHistory(new BoardHistoryList(BoardData.empty(boardSize, boardSize)));
    Lizzie.board = board;

    TrackingFrame frame = allocate(TrackingFrame.class);
    Lizzie.frame = frame;
    LizzieFrame.menu = allocate(HeadlessMenu.class);
    LizzieFrame.menu.txtKomi = new javax.swing.JTextField();
    LizzieFrame.winrateGraph = allocate(WinrateGraph.class);
    // The renderer is headless-safe; construct it so its image surfaces and other final
    // collaborators exist when loadFile invokes real cleanup methods on this stub.
    LizzieFrame.boardRenderer = new NoOpBoardRenderer();
    LizzieFrame.isSavingRaw = false;
    LizzieFrame.urlSgf = false;

    TrackingLeelaz leelaz = new TrackingLeelaz();
    Lizzie.setPrimaryEngine(leelaz);
    EngineManager.isEmpty = true;
    Lizzie.engineFollowController = null;

    Config config = allocate(Config.class);
    config.playSound = false;
    config.noCapture = false;
    config.readKomi = true;
    config.appendWinrateToComment = false;
    config.showComment = true;
    config.newMoveNumberInBranch = false;
    config.noRefreshOnMouseMove = false;
    config.initialMaxScoreLead = 10;
    Lizzie.config = config;

    return new RulesLayerTestHarness(
        board,
        frame,
        previousBoardWidth,
        previousBoardHeight,
        previousBoard,
        previousFrame,
        previousMenu,
        previousWinrateGraph,
        previousBoardRenderer,
        previousLeelaz,
        previousConfig,
        previousEngineEmpty,
        previousSavingRaw,
        previousUrlSgf,
        previousCanGoAfterload,
        previousFileNameTitle,
        previousEngineFollowController);
  }

  Board board() {
    return Lizzie.board;
  }

  Stone stoneAt(int x, int y) {
    return Lizzie.board.getHistory().getStones()[Board.getIndex(x, y)];
  }

  BoardHistoryNode current() {
    return Lizzie.board.getHistory().getCurrentHistoryNode();
  }

  /**
   * Loading or merging a record also updates the move infos on another thread. A test that writes
   * analysis into the nodes itself must let that finish first, or it can read a half-written tree.
   */
  public void awaitMovelistRefresh() {
    ownedBoard.awaitMovelistRefresh();
  }

  @Override
  public void close() {
    try {
      endBackgroundEngineSync(ownedFrame);
      // Some tests put a frame of their own in its place.
      if (Lizzie.frame != null && Lizzie.frame != ownedFrame && Lizzie.frame != previousFrame) {
        endBackgroundEngineSync(Lizzie.frame);
      }
      ownedBoard.awaitMovelistRefresh();
    } finally {
      Board.boardWidth = previousBoardWidth;
      Board.boardHeight = previousBoardHeight;
      Zobrist.init();
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.winrateGraph = previousWinrateGraph;
      LizzieFrame.boardRenderer = previousBoardRenderer;
      Lizzie.setPrimaryEngine(previousLeelaz);
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEngineEmpty;
      LizzieFrame.isSavingRaw = previousSavingRaw;
      LizzieFrame.urlSgf = previousUrlSgf;
      LizzieFrame.canGoAfterload = previousCanGoAfterload;
      LizzieFrame.fileNameTitle = previousFileNameTitle;
      Lizzie.engineFollowController = previousEngineFollowController;
    }
  }

  static boolean sameLastMove(BoardData data, int x, int y) {
    Optional<int[]> lastMove = data.lastMove;
    return lastMove.isPresent() && Arrays.equals(lastMove.get(), new int[] {x, y});
  }

  @SuppressWarnings("unchecked")
  public static <T> T allocate(Class<T> type) {
    try {
      return (T) UnsafeHolder.UNSAFE.allocateInstance(type);
    } catch (InstantiationException ex) {
      throw new IllegalStateException("Failed to allocate " + type.getSimpleName(), ex);
    }
  }

  static final class TrackingBoard extends Board {
    private boolean movelistRefreshRequested;

    @Override
    public synchronized void setMovelistAll(Runnable onComplete) {
      super.setMovelistAll(onComplete);
      if (getHistory() != null) movelistRefreshRequested = true;
    }

    private void awaitMovelistRefresh() {
      CountDownLatch completed;
      synchronized (this) {
        if (!movelistRefreshRequested) return;
        completed = new CountDownLatch(1);
        // Replaced histories retire their callbacks. A final current-history pass also drains
        // any stale pass before the fixture restores the globals used by updateMovelist.
        super.setMovelistAll(completed::countDown);
      }
      try {
        if (!completed.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("Move-list refresh did not finish before fixture teardown.");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrupted while draining move-list refresh.", interrupted);
      }
    }

    @Override
    public void clearAfterMove() {}
  }

  private static final class HeadlessMenu extends Menu {
    @Override
    public void toggleDoubleMenuGameStatus() {}
  }

  /** The idle toolbar has no buttons, and starting a trial changes the text of this one. */
  public static void setTrialButton(javax.swing.JButton button) throws Exception {
    java.lang.reflect.Field field = BottomToolbar.class.getDeclaredField("tryPlay");
    field.setAccessible(true);
    field.set(LizzieFrame.toolbar, button);
  }

  /**
   * Loading a game also sends it to the engine on another thread. A test that switches engines
   * itself must not race with that.
   */
  public static void stopBackgroundEngineSync(LizzieFrame frame) throws Exception {
    var idle =
        (java.util.concurrent.ScheduledExecutorService)
            java.lang.reflect.Proxy.newProxyInstance(
                RulesLayerTestHarness.class.getClassLoader(),
                new Class<?>[] {java.util.concurrent.ScheduledExecutorService.class},
                (proxy, method, arguments) -> null);
    Field field = LizzieFrame.class.getDeclaredField("kifuEngineSyncCoordinator");
    field.setAccessible(true);
    var constructor =
        field
            .getType()
            .getDeclaredConstructor(java.util.concurrent.ScheduledExecutorService.class);
    constructor.setAccessible(true);
    field.set(frame, constructor.newInstance(idle));
  }

  /**
   * Ends what {@link #stopBackgroundEngineSync} keeps from starting. A frame goes on trying to send
   * its game after the test has ended, and what it does then is done to the board of the next test.
   * To be called while the board and the engine of the frame are still in place.
   */
  public static void endBackgroundEngineSync(LizzieFrame frame) {
    if (SwingUtilities.isEventDispatchThread()) {
      frame.shutdownKifuEngineSyncCoordinator();
      return;
    }
    try {
      // On the event thread, so that no event of the frame is still at work when this returns.
      SwingUtilities.invokeAndWait(frame::shutdownKifuEngineSyncCoordinator);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while ending the engine sync of a frame.", interrupted);
    } catch (InvocationTargetException failure) {
      throw new AssertionError("Could not end the engine sync of a frame.", failure.getCause());
    }
  }

  public AutoCloseable installIdleToolbar() {
    BottomToolbar previous = LizzieFrame.toolbar;
    LizzieFrame.toolbar = allocate(BottomToolbar.class);
    return () -> LizzieFrame.toolbar = previous;
  }

  static final class TrackingFrame extends LizzieFrame {
    int resultPublications;

    @Override
    public String getTitle() {
      return "";
    }

    @Override
    public void setTitle(String title) {}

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
    public void setResult(String result) {
      resultPublications++;
      super.setResult(result);
    }

    @Override
    public void requestProblemListRefresh() {}

    @Override
    public void refreshProblemListSnapshot() {}

    @Override
    public void clearKataEstimate() {}
  }

  static final class NoOpBoardRenderer extends BoardRenderer {
    private NoOpBoardRenderer() {
      super(false);
    }

    @Override
    public void clearAfterMove() {}

    @Override
    public void removedrawmovestone() {}
  }

  static final class TrackingLeelaz extends Leelaz {
    TrackingLeelaz() throws IOException {
      super("");
    }

    /** A stub has no process that could confirm the line. */
    @Override
    public featurecat.lizzie.analysis.KataGoRules currentConfirmedRules() {
      return featurecat.lizzie.analysis.KataGoRules.parse(recentRulesLine).orElse(null);
    }

    @Override
    public void playMove(Stone color, String move) {}

    @Override
    public void playMove(Stone color, String move, boolean addPlayer, boolean blackToPlay) {}

    @Override
    public void undo() {}

    @Override
    public void undo(boolean addPlayer, boolean blackToPlay) {}

    @Override
    public void clearBestMoves() {}

    @Override
    public boolean forwardBoardClearWithKomi(
        String komiCommand, double komi, boolean applyKomiSideEffects) {
      return true;
    }

    @Override
    public void maybeAjustPDA(BoardHistoryNode node) {}

    @Override
    public void modifyStart() {}

    @Override
    public void setModifyEnd() {}

    @Override
    public boolean isLoaded() {
      return false;
    }

    @Override
    public boolean isStarted() {
      return false;
    }

    @Override
    public boolean isPondering() {
      return false;
    }

    @Override
    public void clearPonderLimit() {}
  }

  private static final class UnsafeHolder {
    private static final sun.misc.Unsafe UNSAFE = loadUnsafe();

    private static sun.misc.Unsafe loadUnsafe() {
      try {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (sun.misc.Unsafe) field.get(null);
      } catch (ReflectiveOperationException ex) {
        throw new IllegalStateException("Failed to access Unsafe", ex);
      }
    }
  }
}
