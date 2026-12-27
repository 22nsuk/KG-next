package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.EngineStartupStatus;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.remote.EngineTransport;
import featurecat.lizzie.enginegame.EngineGamePlan;
import featurecat.lizzie.enginegame.EngineGamePlans;
import featurecat.lizzie.gui.BoardRenderer;
import featurecat.lizzie.gui.BottomToolbar;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.JFontButton;
import featurecat.lizzie.gui.JFontLabel;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.SetCustomMode;
import featurecat.lizzie.gui.web.WebBoardManager;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.rules.Zobrist;
import featurecat.lizzie.util.Utils;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.swing.JComboBox;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class EngineManagerLifecycleReservationTest {
  private JFontMenu previousEngineMenu;
  private Config previousFixtureConfig;
  private Board previousFixtureBoard;
  private boolean previousFixtureEmpty;
  private int previousFixtureEngineNo;
  private int previousFixtureEngineNo2;
  private Set<Process> previousProcesses;

  @BeforeEach
  void installHeadlessEngineMenu() {
    previousProcesses = AnalysisResourceCoordinatorTestAccess.liveLocalComputeProcesses();
    previousEngineMenu = Menu.engineMenu;
    previousFixtureConfig = Lizzie.config;
    previousFixtureBoard = Lizzie.board;
    previousFixtureEmpty = EngineManager.isEmpty;
    previousFixtureEngineNo = EngineManager.currentEngineNo;
    previousFixtureEngineNo2 = EngineManager.currentEngineNo2;
    Menu.engineMenu = new SilentJFontMenu();
    Lizzie.config = null;
    Lizzie.board = null;
    EngineManager.isEmpty = false;
    EngineManager.currentEngineNo = 0;
    EngineManager.currentEngineNo2 = -1;
  }

  @AfterEach
  void restoreHeadlessEngineMenu() {
    Menu.engineMenu = previousEngineMenu;
    Lizzie.config = previousFixtureConfig;
    Lizzie.board = previousFixtureBoard;
    EngineManager.isEmpty = previousFixtureEmpty;
    EngineManager.currentEngineNo = previousFixtureEngineNo;
    EngineManager.currentEngineNo2 = previousFixtureEngineNo2;
  }

  /** The classes that run later in this process count the engines that are running. */
  @AfterEach
  void leavesNoEngineRunning() throws InterruptedException {
    java.util.function.Supplier<List<ProcessHandle.Info>> left =
        () ->
            AnalysisResourceCoordinatorTestAccess.liveLocalComputeProcesses().stream()
                .filter(process -> !previousProcesses.contains(process))
                .map(Process::info)
                .toList();
    awaitCondition(() -> left.get().isEmpty(), () -> "this test left running: " + left.get());
  }


  @Test
  void setupModeRejectsForegroundEngineSwitchBeforeLifecyclePreparation() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    SetupGuardEngineManager manager = new SetupGuardEngineManager(List.of(current, target));
    try {
      Lizzie.board = preparedRestoreBoard();
      Lizzie.board.setSetupMode(true);
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = null;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);

      assertEquals(1, manager.setupModeBlockCount);
      assertSame(current, Lizzie.leelaz);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void switchReservesCurrentAndFrozenTargetWithoutSeparateMirrorReservation() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz future = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz mirror = new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(current, future));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      current.started = true;
      current.isLoaded = true;
      future.started = true;
      future.isLoaded = true;
      mirror.started = true;
      mirror.isLoaded = true;
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = mirror;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);

      assertTrue(current.hasExclusiveGtpWorkInProgress());
      assertTrue(future.hasExclusiveGtpWorkInProgress());
      assertFalse(mirror.hasExclusiveGtpWorkInProgress());
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void secondarySwitchReservesPreviousSecondaryAndTargetWithoutReservingPrimaryMirror()
      throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    RecordingSwitchLeelaz primary = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz currentSecondary = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(primary, currentSecondary, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      primary.started = true;
      primary.isLoaded = true;
      currentSecondary.started = true;
      currentSecondary.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      Lizzie.leelaz = primary;
      Lizzie.leelaz2 = currentSecondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;

      manager.switchEngine(2, false);

      assertFalse(primary.hasExclusiveGtpWorkInProgress());
      assertTrue(currentSecondary.hasExclusiveGtpWorkInProgress());
      assertTrue(target.hasExclusiveGtpWorkInProgress());
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void saveAfterAdmissionDoesNotDetachOrReplaceThePreviousEngine(
      boolean fastChange, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    Leelaz previous = Lizzie.leelaz;
    Leelaz secondary = Lizzie.leelaz2;
    LizzieFrame frame = Lizzie.frame;
    EngineManager previousManager = Lizzie.engineManager;
    AtomicInteger quits = new AtomicInteger();
    RecordingSwitchLeelaz current =
        new RecordingSwitchLeelaz() {
          @Override
          public void normalQuit() {
            quits.incrementAndGet();
          }
        };
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    try {
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.fastChange = fastChange;
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject().put("engine-settings-list", new JSONArray());
      Lizzie.config.config = new JSONObject();
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = null;
      current.started = current.isLoaded = target.started = target.isLoaded = true;
      DeferredBoardSynchronizationEngineManager manager =
          new DeferredBoardSynchronizationEngineManager(List.of(current, target));
      // Hold back the automatic refresh so only the save can invalidate the reservation.
      Lizzie.setEngineManager(null);
      current.onLifecycleReservation =
          () -> {
            EngineData added = new EngineData();
            added.commands = "run-C";
            Utils.saveEngineSettings(new ArrayList<>(List.of(added)));
          };
      manager.switchEngineIfAvailable(1, true);
      assertTrue(Lizzie.config.engineCatalogGeneration() > 0);
      assertEquals(0, quits.get());
      assertFalse(current.commands.contains("name"));
      assertSame(current, Lizzie.leelaz);
      assertNull(manager.synchronizationEngine);
      assertEquals(EngineManager.EngineSwitchUiPhase.FAILED, manager.engineSwitchUiSnapshot(true).phase());
    } finally {
      Lizzie.setEngineManager(previousManager);
      Lizzie.leelaz = previous;
      Lizzie.leelaz2 = secondary;
      Lizzie.frame = frame;
    }
  }

  @Test
  void switchExecutionUsesFrozenEnginesWhenCatalogSlotsChangeAfterReservation() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz replacementCurrent = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz replacementTarget = new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(new ArrayList<>(List.of(current, target)));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      current.started = true;
      current.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = null;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      current.onLifecycleReservation =
          () -> {
            manager.engineList.set(0, replacementCurrent);
            manager.engineList.set(1, replacementTarget);
          };

      manager.switchEngine(1, true);

      assertSame(target, Lizzie.leelaz);
      assertSame(target, manager.synchronizationEngine);
      assertTrue(current.commands.contains("name"));
      assertFalse(replacementCurrent.commands.contains("name"));
      assertTrue(replacementTarget.commands.isEmpty());
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void switchReleaseFenceUsesTheSameCatalogInstanceAsExecution() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    JFontMenu previousEngineMenu = Menu.engineMenu;
    Menu previousMenu = LizzieFrame.menu;
    BoardRenderer previousBoardRenderer = LizzieFrame.boardRenderer;
    EngineManager previousManager = Lizzie.engineManager;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz firstTarget = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz laterTarget = new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(
            new TargetChangingList(current, firstTarget, laterTarget));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Menu.engineMenu = new SilentJFontMenu();
      LizzieFrame.menu = allocate(SilentUpdateMenu.class);
      Lizzie.engineManager = manager;
      LizzieFrame.boardRenderer = new BoardRenderer(false);
      Lizzie.board = preparedRestoreBoard();
      current.started = true;
      current.isLoaded = true;
      firstTarget.started = true;
      firstTarget.isLoaded = true;
      laterTarget.started = true;
      laterTarget.isLoaded = true;
      setLeelazField(current, "engineStateUnrestored", true);
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = null;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      assertTrue(manager.switchEngineIfAvailable(1, true));

      RecordingSwitchLeelaz executedTarget = (RecordingSwitchLeelaz) manager.synchronizationEngine;
      assertSame(executedTarget, Lizzie.leelaz);
      manager.synchronization.run();
      manager.afterSync.run();
      assertEquals(1, executedTarget.boardSynchronizationConfirmations);
      assertFalse(
          executedTarget.hasExclusiveGtpLifecycleTransitionForTest(),
          "the convergent route releases reservations before the stable frame/fence handoff");
      executedTarget.completeBoardSynchronization();
      assertFalse(executedTarget.hasExclusiveGtpWorkInProgress());
      assertEquals(
          0,
          executedTarget == firstTarget
              ? laterTarget.boardSynchronizationConfirmations
              : firstTarget.boardSynchronizationConfirmations);
    } finally {
      firstTarget.completeBoardSynchronization();
      laterTarget.completeBoardSynchronization();
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      SwingUtilities.invokeAndWait(() -> {});
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      Menu.engineMenu = previousEngineMenu;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.boardRenderer = previousBoardRenderer;
      Lizzie.engineManager = previousManager;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void switchEmptyPreparationCannotReenterExactRestoreAfterLifecycleEffects() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    JFontMenu previousEngineMenu = Menu.engineMenu;
    Menu previousMenu = LizzieFrame.menu;
    BoardRenderer previousBoardRenderer = LizzieFrame.boardRenderer;
    EngineManager previousManager = Lizzie.engineManager;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    PreparedRestoreBoard board = fallbackRestoreBoard();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(current, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Menu.engineMenu = new SilentJFontMenu();
      LizzieFrame.menu = allocate(SilentUpdateMenu.class);
      Lizzie.engineManager = manager;
      LizzieFrame.boardRenderer = new BoardRenderer(false);
      Lizzie.board = board;
      current.started = true;
      current.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      Lizzie.leelaz = current;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);
      board.getHistory().getStart().getData().stones[Board.getIndex(3, 3)] = Stone.BLACK;
      manager.synchronization.run();

      assertTrue(board.rootRestoreReceived);
      assertFalse(board.genericRestoreReceived);
      assertFalse(board.preparedRestoreReceived);
      assertTrue(target.loadedSgf.isEmpty());
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      SwingUtilities.invokeAndWait(() -> {});
      Lizzie.leelaz = previousPrimary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      Menu.engineMenu = previousEngineMenu;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.boardRenderer = previousBoardRenderer;
      Lizzie.engineManager = previousManager;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void sameSlotDoubleEngineSelectionIsRejectedBeforeLifecyclePreparation() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    Leelaz current = new Leelaz("");
    Leelaz secondary = new Leelaz("");
    DeferredSwitchEngineManager manager =
        new DeferredSwitchEngineManager(List.of(current, secondary));
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.board = preparedRestoreBoard();
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;

      assertFalse(manager.switchEngineIfAvailable(1, true));

      assertEquals(0, manager.switchCount);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(secondary.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
    }
  }

  @Test
  void updateEnginesRefusedByAnOccupiedPrimaryIsAppliedOnceThePrimaryIsFree() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    try {
      state.install();
      Leelaz.EngineModeReservation mode =
          state.previousForegroundEngine.beginEngineModeReservation();
      state.manager.updateEngines();
      assertTrue(state.manager.engineList.isEmpty(), "the occupied primary refuses the rebuild");

      mode.close();
      SwingUtilities.invokeAndWait(() -> {});

      assertEquals(1, state.manager.engineList.size());
      assertSame(state.manager.engineList.get(0), Lizzie.leelaz);
      state.releaseStartup();
      state.releaseBoardFence();
      awaitEngineStartupReady();
    } finally {
      state.restore();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void removingThePrimarysEntryStartsTheEntryInItsPlace(boolean duplicateRefresh) throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try {
      state.install();
      LizzieFrame.boardRenderer = new BoardRenderer(false);
      state.manager.engineList = new ArrayList<>(List.of(state.previousForegroundEngine));
      Lizzie.config
          .leelazConfig
          .getJSONArray("engine-settings-list")
          .getJSONObject(0)
          .put("name", "next");

      if (duplicateRefresh) {
        state.previousForegroundEngine.onForceQuit =
            () -> {
              try {
                state.manager.refreshEngineCatalog();
              } catch (IOException failure) {
                throw new AssertionError(failure);
              }
            };
      }
      state.manager.refreshEngineCatalog();
      SwingUtilities.invokeAndWait(() -> {});

      assertEquals(
          EngineManager.EngineSwitchUiPhase.SWITCHING,
          state.manager.engineSwitchUiSnapshot(true).phase(),
          "it would leave no engine at all");
      state.releaseStartup();
      state.releaseBoardFence();
      awaitEngineStartupReady();
      assertSame(state.manager.engineList.get(0), Lizzie.leelaz);
    } finally {
      state.restore();
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  /**
   * From the stop of an engine until its successor is ready, a list saved meanwhile may neither end
   * the start, which would leave no engine, nor get lost.
   */
  @ParameterizedTest
  @CsvSource({
    "in its place, stopped",
    "in its place, loading",
    "edited entry, stopped",
    "edited entry, scheduled",
    "edited entry, loading",
    "chosen, loading",
    "restarted, stopped"
  })
  void aListSavedDuringAnEngineStartIsInstalledAfterIt(
      String start, String moment, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try {
      state.install();
      LizzieFrame.boardRenderer = new BoardRenderer(false);
      Config config = ConfigTestHelper.createForTests(root);
      config.extraMode = ExtraMode.Normal;
      config.uiConfig = new JSONObject();
      config.leelazConfig = Lizzie.config.leelazConfig;
      config.config = new JSONObject();
      Lizzie.config = config;
      TrustedUpdateEngineManager manager = state.manager;
      UpdateForegroundLeelaz running = state.previousForegroundEngine;
      boolean edited = start.equals("edited entry");
      Runnable save =
          () -> {
            ArrayList<EngineData> later = Utils.getEngineData();
            // A replacement that is found by its place has to keep the place.
            boolean byPlace = start.equals("in its place") && moment.equals("stopped");
            EngineData other = new EngineData();
            other.id = other.name = "other";
            other.commands = "run-other";
            if (!edited) later.get(0).name = "renamed";
            later.add(byPlace ? later.size() : 0, other);
            Utils.saveEngineSettings(later);
          };
      if (moment.equals("scheduled")) manager.beforeReplacementStart = save;
      if (moment.equals("stopped") && !start.equals("restarted")) running.onStopped = save;

      SwingUtilities.invokeAndWait(
          () -> {
            ArrayList<EngineData> entries = Utils.getEngineData();
            EngineData next = entries.get(0);
            next.id = "next";
            if (!edited) next.name = "next";
            if (start.equals("chosen")) {
              EngineData kept = new EngineData();
              kept.id = "kept";
              kept.name = running.oriEnginename;
              kept.commands = "run-kept";
              entries.add(kept);
            }
            manager.engineList = new ArrayList<>(List.of(running));
            // This also asks for the refresh, which follows on this thread.
            Utils.saveEngineSettings(entries);
            if (start.equals("chosen")) {
              runEntry(running, "kept");
              try {
                manager.engineList.add(0, manager.createUnstartedEngine(Utils.getEngineData().get(0)));
              } catch (IOException failure) {
                throw new AssertionError(failure);
              }
              EngineManager.currentEngineNo = 1;
            }
          });
      SwingUtilities.invokeAndWait(() -> {});
      if (start.equals("chosen")) manager.switchEngine(0, true);
      waitForCommandCount(state.commandLog, "name", 1, 10_000L);
      if (moment.equals("loading")) {
        List<Leelaz> starting = manager.engineList;
        save.run();
        manager.refreshEngineCatalog();
        SwingUtilities.invokeAndWait(() -> {});
        assertSame(starting, manager.engineList, "the start still counts in this list");
        assertFalse(manager.switchEngineIfAvailable(0, true), "a new number needs the saved list");
        assertFalse(manager.killOtherEngines(), "the menu must keep showing them as running");
      }
      Files.writeString(state.startupGate, "ready");
      state.releaseBoardFence();
      awaitEngineStartupReady();
      if (start.equals("restarted")) {
        Leelaz restarted = Lizzie.leelaz;
        awaitCondition(() -> !restarted.hasExclusiveGtpWorkInProgress());
        Thread restart = new Thread(() -> manager.reStartEngine());
        restart.start();
        // It waits between the stop and the start, and there the list is saved.
        awaitCondition(() -> restarted.isNormalEnd);
        save.run();
        restart.join(TimeUnit.SECONDS.toMillis(5));
        waitForCommandCount(state.commandLog, "name", 2, 10_000L);
      }

      List<String> expected = new ArrayList<>(List.of("other", edited ? "update-target" : "renamed"));
      if (start.equals("in its place") && moment.equals("stopped")) {
        java.util.Collections.reverse(expected);
      }
      if (start.equals("chosen")) expected.add("update-target");
      awaitCondition(
          () ->
              manager.engineList.stream().map(engine -> engine.oriEnginename).toList()
                      .equals(expected)
                  && !Lizzie.leelaz.hasExclusiveGtpWorkInProgress());
      assertFalse(EngineManager.isEmpty);
      assertEquals(expected.get(EngineManager.currentEngineNo), Lizzie.leelaz.oriEnginename);
      assertSame(manager.engineList.get(EngineManager.currentEngineNo), Lizzie.leelaz);
      assertEquals("next", Lizzie.leelaz.savedEntryId);
      assertTrue(Lizzie.leelaz.isStarted() && Lizzie.leelaz.isLoaded());
    } finally {
      state.restore();
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  /**
   * P and S run side by side, and a saved list drops P. An entry that is left becomes the primary,
   * and S comes back beside it unless its own entry is gone or the only one left.
   */
  @ParameterizedTest
  @CsvSource({
    "P S, next S, next, S",
    "S P, S next, next, S",
    "P S T, S T, T, S",
    "S T P, S T, T, S",
    "P S T, T, T,",
    "P S, S, S,",
    "S P, S, S,",
  })
  void removingThePrimaryOfAPairKeepsTheEnginesThatAreLeft(
      String running, String saved, String primary, String secondary,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, running.split(" "))) {
      BoardHistoryList game = pair.state.board.getHistory();
      pair.save(saved.split(" "));
      pair.awaitPair(primary, secondary);
      assertSame(game, pair.state.board.getHistory());
      assertEquals(0, pair.state.board.clearCount);
      assertFalse(pair.state.previousForegroundEngine.isStarted());
      assertFalse(pair.state.previousSecondaryEngine.isStarted());
      List<String> restores = sgfLines(Files.readString(pair.state.commandLog));
      assertEquals(secondary == null ? 1 : 2, restores.size());
      assertTrue(restores.stream().allMatch(sgf -> sgf.contains("KM[6.5]")), restores::toString);
    }
  }

  /** The lists saved while the pair is being replaced still say which engines to start. */
  @Test
  void aListSavedWhileAPairIsStoppedStillBringsBothBack(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.previousForegroundEngine.onStopped =
          () -> {
            ArrayList<EngineData> later = Utils.getEngineData();
            later.get(1).name = "renamed";
            later.add(pair.entry("other"));
            Utils.saveEngineSettings(later);
          };
      pair.save("next", "S");
      pair.awaitPair("next", "renamed");
      assertEquals(3, pair.manager.engineList.size());
    }
  }

  /** An analysis with the engine in use goes on only while nothing about the engine changes. */
  @Test
  void aSavedListKeepsTheSizeAndKomiThatTheEnginesInUseWereTold(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      EngineData[] saved = pair.entries("first", "A", "B").toArray(EngineData[]::new);
      for (EngineData entry : saved) entry.width = entry.height = 13;
      saved[0].width = saved[0].height = 19;
      pair.save(saved);
      pair.awaitPair("first", null);
      pair.choose("A", true);
      pair.choose("B", false);
      List<Leelaz> inUse = List.of(Lizzie.leelaz, Lizzie.leelaz2);
      CurrentEngineAnalysisContext analysis = new CurrentEngineAnalysisContext(Lizzie.leelaz);
      for (EngineData entry : saved) entry.komi = 5.5F;
      saved[0].name = "renamed";
      pair.save(saved);
      assertEquals("renamed", pair.manager.engineList.get(0).oriEnginename);
      assertEquals(inUse, List.of(Lizzie.leelaz, Lizzie.leelaz2));
      for (Leelaz engine : inUse) {
        assertEquals("19x19, 6.5", engine.width + "x" + engine.height + ", " + engine.komi);
        assertEquals(
            "13x13, 5.5", engine.oriWidth + "x" + engine.oriHeight + ", " + engine.orikomi);
      }
      assertTrue(analysis.matchesCurrentEngine());
    }
  }

  /** A new size starts another engine, whose first size and komi are those of its entry. */
  @ParameterizedTest(name = "komi chosen by the user: {0}")
  @ValueSource(booleans = {false, true})
  void anEmptyBoardTakesTheSizeAndKomiSavedForTheEngineInUse(
      boolean chosen, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    double komi = chosen ? 4.5 : 5.5;
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      pair.replaceBoth("A");
      if (chosen) pair.chooseKomi(komi);
      Leelaz before = Lizzie.leelaz;
      EngineData edited = pair.entry("A");
      edited.width = edited.height = 13;
      edited.komi = 5.5F;
      pair.save(edited);
      awaitCondition(() -> Lizzie.leelaz != before);
      pair.awaitPrimary("A");
      Leelaz engine = Lizzie.leelaz;
      assertEquals("13x13, " + komi, engine.width + "x" + engine.height + ", " + engine.komi);
      assertEquals(13, Board.boardWidth);
      assertEquals(komi, pair.state.board.getHistory().getGameInfo().getKomi());
      assertEquals("komi " + komi, pair.lastSent("komi "));
    }
  }

  /** The save leaves the engine in use alone, so the new komi first counts when it starts again. */
  @ParameterizedTest
  @CsvSource({"untouched, 5.5", "chosen, 4.5", "game, 6.5"})
  void anEngineThatStartsAgainAfterASaveIsToldTheKomiOfTheBoard(
      String held, double komi, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      if (!held.equals("game")) {
        pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      }
      pair.replaceBoth("A");
      if (held.equals("chosen")) pair.chooseKomi(komi);
      EngineData edited = pair.entry("A");
      edited.komi = 5.5F;
      pair.save(edited);
      Leelaz engine = Lizzie.leelaz;
      Process ended = processOf(engine);
      ended.destroyForcibly().waitFor();
      awaitCondition(engine::isProcessDead);
      awaitCondition(() -> !engine.isStarted());
      engine.restartClosedEngine();
      pair.awaitPrimary("A");
      assertSame(engine, Lizzie.leelaz);
      assertNotSame(ended, processOf(engine));
      assertEquals(komi, pair.state.board.getHistory().getGameInfo().getKomi());
      assertEquals(komi, engine.komi);
      assertEquals("komi " + komi, pair.lastSent("komi "));
    }
  }

  /** The engine may name itself before its start has sent the last of its own commands. */
  @ParameterizedTest
  @CsvSource({
    "lost, 19, boardsize 19", "lost, 13, boardsize 13", "switched, 13, boardsize 13",
    "restarted, 13, boardsize 13", "lost, 19, known_init 2", "switched, 19, known_init 2",
    "restarted, 19, known_init 2", "lost, 19, none"
  })
  void theBoardFollowsTheLastCommandOfTheStart(
      String how, int size, String late, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      SwingUtilities.invokeAndWait(() -> Lizzie.leelaz.boardSize(size, size));
      String stones = analyzesOneMove(game);
      String name = how.equals("switched") ? "C" : "A";
      OrderedStartLeelaz started = game.created.get(name);
      setCommandsOfTheEntry(started);
      started.beforeCommand(late, untilTheBoardWaitsOrComes(game, name));
      List<String> told = toldUntilTheBoardIsConfirmed(game, name, how);
      assertEquals(COMMANDS_OF_THE_START_AND_BOARD.formatted(size), startAndBoard(told));
      game.awaitEverywhere(stones);
      assertSame(started, Lizzie.leelaz);
    }
  }

  /** The other engine of a comparison only gets the board. */
  @ParameterizedTest
  @ValueSource(strings = {"lost", "restarted", "switched"})
  void theCommandsOfAStartAreForThatEngineOnly(
      String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      String stones = analyzesOneMove(game);
      String name = how.equals("switched") ? "C" : "A";
      setCommandsOfTheEntry(game.created.get(name));
      int before = game.told("B", "").size();
      List<String> told = toldUntilTheBoardIsConfirmed(game, name, how);
      assertEquals(COMMANDS_OF_THE_START_AND_BOARD.formatted(19), startAndBoard(told));
      game.awaitEverywhere(stones);
      List<String> other = game.told("B", "");
      assertEquals("clear_board", startAndBoard(other.subList(before, other.size())));
    }
  }

  /** The first engine is still starting when the second one has begun. */
  @Test
  void bothEnginesOfASavedListGetTheCommandsOfTheirOwnEntry(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      String stones = analyzesOneMove(game);
      List<EngineData> edited = new ArrayList<>();
      for (String name : List.of("A", "B")) {
        EngineData entry = game.pair.entry(name);
        entry.commands =
            game.created.get(name).oriEngineCommand.replace(" " + name + " ", " new" + name + " ");
        entry.initialCommand = name.equals("A") ? "known_init 1;known_init 2" : "known_init 3";
        edited.add(entry);
      }
      var factory = game.pair.manager.engineFactory;
      game.pair.manager.engineFactory =
          entry -> {
            OrderedStartLeelaz engine = (OrderedStartLeelaz) factory.create(entry);
            engine.mayStart.countDown();
            if (entry.name.equals("A")) {
              engine.beforeCommand(
                  "known_init 2",
                  () -> awaitCondition(() -> !game.told("newB", "known_init 3").isEmpty()));
            }
            return engine;
          };
      game.pair.save(edited.toArray(EngineData[]::new));
      assertEquals(
          "boardsize 19, known_init 1, known_init 2, clear_board",
          startAndBoard(toldUntilTheBoardIsConfirmed(game, "newA", 0)));
      assertEquals(
          "boardsize 19, known_init 3, clear_board",
          startAndBoard(toldUntilTheBoardIsConfirmed(game, "newB", 0)));
      for (String name : List.of("newA", "newB")) {
        // A restore that runs again clears the board on its way to the same stones.
        awaitCondition(
            () -> stones.equals(game.known(name)),
            () -> name + " knows " + game.known(name) + " instead of " + stones,
            15);
      }
    }
  }

  /** The console and the analysis of the user are refused, as during the rest of a restart. */
  @Test
  void onlyTheStartItselfReachesTheEngineBeforeTheBoard(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      String stones = analyzesOneMove(game);
      OrderedStartLeelaz engine = game.created.get("A");
      Executable wait = untilTheBoardWaitsOrComes(game, "A");
      java.util.concurrent.CompletableFuture<Boolean> analyzes =
          new java.util.concurrent.CompletableFuture<>();
      Thread user =
          new Thread(
              () -> {
                engine.sendCommand("known_by_the_user");
                engine.analyzeAvoid("avoid", "D4", 1);
                analyzes.complete(engine.isPondering());
              });
      engine.beforeCommand(
          "boardsize 19",
          () -> {
            wait.execute();
            user.start();
            analyzes.get(10, TimeUnit.SECONDS);
          });
      toldUntilTheBoardIsConfirmed(game, "A", "lost");
      game.awaitEverywhere(stones);
      assertFalse(analyzes.get(10, TimeUnit.SECONDS));
      assertEquals(0, game.toldBeforeNow("A", "known_by_the_user"));
      assertEquals(List.of(), game.told("A", "avoid"));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"lost", "switched", "restarted"})
  void theBoardComesEvenIfTheStartFailsBeforeItsLastCommand(
      String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      String stones = analyzesOneMove(game);
      String name = how.equals("switched") ? "C" : "A";
      OrderedStartLeelaz started = game.created.get(name);
      Executable wait = untilTheBoardWaitsOrComes(game, name);
      started.beforeCommand(
          "boardsize 19",
          () -> {
            wait.execute();
            throw new IllegalStateException("The start fails before its last command");
          });
      toldUntilTheBoardIsConfirmed(game, name, how);
      game.awaitEverywhere(stones);
      assertSame(started, Lizzie.leelaz);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"lost", "switched", "restarted"})
  void anEngineThatEndsBeforeTheLastCommandOfItsStartHasNotStarted(
      String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      String stones = analyzesOneMove(game);
      Leelaz before = Lizzie.leelaz;
      String name = how.equals("switched") ? "C" : "A";
      OrderedStartLeelaz started = game.created.get(name);
      Executable wait = untilTheBoardWaitsOrComes(game, name);
      CountDownLatch ended = new CountDownLatch(1);
      started.beforeCommand(
          "boardsize 19",
          () -> {
            wait.execute();
            processOf(started).destroyForcibly().waitFor();
            awaitCondition(() -> !started.isStarted());
            ended.countDown();
          });
      startAgain(game, how);
      assertTrue(ended.await(20, TimeUnit.SECONDS));
      if (how.equals("switched")) {
        awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.FAILED);
        awaitTheReturnToTheEngineBefore(game.pair.manager);
        game.awaitEverywhere(stones);
        assertSame(before, Lizzie.leelaz);
      }
      awaitCondition(() -> !started.hasExclusiveGtpWorkInProgress());
      assertFalse(started.isLoaded());
    }
  }

  private static final String COMMANDS_OF_THE_START_AND_BOARD =
      "zengtp_config_set {\"strength\":7}, boardsize %d, known_init 1, known_init 2, clear_board";

  private static void setCommandsOfTheEntry(Leelaz engine) {
    engine.gtpConfigurationProtocol = "zengtp-config";
    engine.gtpConfigurationProfile = new JSONObject().put("strength", 7);
    engine.initialCommand = "known_init 1;known_init 2";
  }

  /** Each once, as a restore can take more than one round. */
  private static String startAndBoard(List<String> told) {
    return told.stream()
        .filter(line -> line.matches("(zengtp|boardsize|known_init|clear_board).*"))
        .distinct()
        .collect(java.util.stream.Collectors.joining(", "));
  }

  private static String analyzesOneMove(PairGame game) throws Exception {
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
    game.userPlays(3, 3);
    String stones = PairGame.shown();
    game.awaitEverywhere(stones);
    return stones;
  }

  /** The primary A is lost and starts again by itself, or is restarted, or C takes its place. */
  private static void startAgain(PairGame game, String how) throws Exception {
    Leelaz primary = Lizzie.leelaz;
    switch (how) {
      case "switched" -> game.change(() -> game.pair.manager.switchEngine(2, true));
      case "restarted" -> game.change(game.pair.manager::reStartEngine);
      default -> {
        processOf(primary).destroyForcibly().waitFor();
        primary.beginAutomaticEngineRestartAttempt().restartClosedEngine();
      }
    }
  }

  private static List<String> toldUntilTheBoardIsConfirmed(
      PairGame game, String name, String how) throws Exception {
    int before = game.told(name, "").size();
    startAgain(game, how);
    return toldUntilTheBoardIsConfirmed(game, name, before);
  }

  private static List<String> toldUntilTheBoardIsConfirmed(PairGame game, String name, int before)
      throws Exception {
    List<String> told = new ArrayList<>();
    awaitCondition(
        () -> {
          List<String> all = game.told(name, "");
          told.clear();
          told.addAll(all.subList(before, all.size()));
          return told.contains("clear_board")
              && told.lastIndexOf("name") > told.indexOf("clear_board");
        },
        () -> "The board is not confirmed after " + told,
        20);
    return told;
  }

  /** Until the board waits for the rest of the start, or is restored without it. */
  private static Executable untilTheBoardWaitsOrComes(PairGame game, String name) {
    int clears = game.told(name, "clear_board").size();
    return () ->
        awaitCondition(
            () ->
                game.created.get(name).looksAtTheNamedEngine.get() > 2
                    || game.told(name, "clear_board").size() > clears,
            () -> "The board neither waits nor comes, " + game,
            15);
  }

  /** What an engine knows decides how it gets the board. */
  @Test
  void anEngineThatStartsAgainByItselfGetsNoBoardWithoutItsListOfCommands(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      analyzesOneMove(game);
      int clears = game.told("A", "clear_board").size();
      OrderedStartLeelaz engine = game.created.get("A");
      engine.startTimeoutMillis = 2000L;
      engine.beforeCommand(
          "list_commands",
          () -> {
            throw new IllegalStateException("The start ends without asking for the list");
          });
      startAgain(game, "lost");
      awaitCondition(() -> !engine.hasExclusiveGtpWorkInProgress(), () -> "still waits", 15);
      assertEquals(clears, game.told("A", "clear_board").size());
      assertFalse(engine.isLoaded());
    }
  }

  /** GTP gives the list no order. The restart waits for its end, so it must see its beginning. */
  @ParameterizedTest
  @ValueSource(strings = {"protocol_version first", "protocol_version second", "neither"})
  void anEngineStartsAgainByItselfInWhateverOrderItListsItsCommands(
      String order, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "Gnugo", null)) {
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      Leelaz engine = Lizzie.leelaz;
      Process ended = processOf(engine);
      List<String> listed = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
      if (order.endsWith("first")) listed.add(0, "protocol_version");
      if (order.endsWith("second")) listed.add(1, "protocol_version");
      Files.write(GameGtpFixture.commands(game.directory, "A"), listed);
      ended.destroyForcibly().waitFor();
      Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt();
      assertNotNull(attempt);
      CountDownLatch restarted = new CountDownLatch(1);
      attempt.restartClosedEngine(restarted::countDown);
      assertTrue(restarted.await(15, TimeUnit.SECONDS), () -> "not restarted, " + game);
      assertSame(engine, Lizzie.leelaz);
      assertNotSame(ended, processOf(engine));
      assertTrue(engine.isLoaded());
      assertEquals(listed, engine.commandLists);
    }
  }

  /**
   * A pass is a move that an undo takes back. An engine that keeps one the board has left, or lacks
   * one the board has, loses the wrong move with the next undo.
   */
  @ParameterizedTest
  @CsvSource({
    "Gnugo, step by step, ", "Gnugo, step by step, B", "Gnugo, by jumps, ", "Gnugo, by jumps, B",
    "Gnugo, after a restore, ", "Gnugo, after a restore, B",
    "Sayuri, step by step, ", "Sayuri, step by step, B", "Sayuri, by jumps, ",
    "Sayuri, by jumps, B", "Sayuri, after a restore, ", "Sayuri, after a restore, B",
    "KataGo, step by step, B", "KataGo, by jumps, B", "KataGo, after a restore, B"
  })
  void theEnginesHaveTheBoardOnBothSidesOfAPass(
      String program, String how, String secondary, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, secondary)) {
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Lizzie.board.place(2, 2, Stone.BLACK);
            Lizzie.board.place(15, 3, Stone.WHITE);
            Lizzie.board.pass();
            Lizzie.board.pass();
            Lizzie.board.place(3, 3, Stone.BLACK);
          });
      game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
      if (how.equals("after a restore")) {
        game.pair.choose("C", true);
        game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
      }
      String[] boards = {"{}", "{C17=B}", "{C17=B, Q16=W}", "{C17=B, Q16=W}", "{C17=B, Q16=W}"};
      for (int move = boards.length - 1; move >= 0; move--) {
        int to = move;
        if (how.equals("by jumps")) {
          SwingUtilities.invokeAndWait(() -> Lizzie.board.goToMoveNumber(to));
        } else {
          takeBack(1);
        }
        game.awaitEverywhere(boards[move]);
      }
      // Forth in one way and back in the other one.
      SwingUtilities.invokeAndWait(
          () -> {
            if (how.equals("by jumps")) Lizzie.board.goToMoveNumber(4);
            else for (int i = 0; i < 4; i++) Lizzie.board.nextMove(i == 3);
          });
      game.awaitEverywhere("{C17=B, Q16=W}");
      if (how.equals("by jumps")) takeBack(3);
      else SwingUtilities.invokeAndWait(() -> Lizzie.board.goToMoveNumber(1));
      game.awaitEverywhere("{C17=B}");
    }
  }

  /** The engine has made this pass itself, so nothing is sent for it. */
  @ParameterizedTest
  @CsvSource({"Gnugo, ", "Gnugo, B", "Sayuri, ", "Sayuri, B", "KataGo, ", "KataGo, B"})
  void aPassOfTheEngineIsTakenBackLikeAMove(
      String program, String secondary, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, secondary)) {
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      if (secondary != null) {
        game.awaitAsked("B", 1);
        game.replies("B", "pass");
      }
      game.replies("A", "pass");
      awaitCondition(() -> Lizzie.board.getData().isPassNode(), () -> "no pass, " + game, 15);
      game.awaitEverywhere("{C17=B}");
      takeBack(1);
      game.awaitEverywhere("{C17=B}");
      takeBack(1);
      game.awaitEverywhere("{}");
      for (String engine : List.of("A", "B")) assertEquals(List.of(), game.told(engine, "pass"));
    }
  }

  /** The engine is told of the pass before it is asked, so that it knows whose turn it is. */
  @ParameterizedTest
  @CsvSource({"Gnugo, ", "Gnugo, B", "Sayuri, ", "Sayuri, B", "KataGo, ", "KataGo, B"})
  void aPassOfTheUserReachesTheEngineOnce(
      String program, String secondary, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, secondary)) {
      List<String> engines = secondary == null ? List.of("A") : List.of("B", "A");
      game.userPlays(2, 2);
      for (String engine : engines) game.awaitAsked(engine, 1);
      for (String engine : engines) game.replies(engine, "Q16");
      game.awaitEverywhere("{C17=B, Q16=W}");
      SwingUtilities.invokeAndWait(() -> Lizzie.board.pass());
      for (String engine : engines) {
        game.awaitAsked(engine, 2);
        assertEquals(List.of("play B pass"), game.told(engine, "pass"));
      }
      for (String engine : engines) game.replies(engine, "D4");
      game.awaitEverywhere("{C17=B, D4=W, Q16=W}");
      takeBack(2);
      game.awaitEverywhere("{C17=B, Q16=W}");
      takeBack(2);
      game.awaitEverywhere("{}");
    }
  }

  /** The user passes for the engine, which has not chosen that pass and must hear of it. */
  @ParameterizedTest
  @CsvSource({
    "Gnugo, after a refusal", "Sayuri, after a refusal", "KataGo, after a refusal",
    "Gnugo, while it thinks", "Sayuri, while it thinks", "KataGo, while it thinks"
  })
  void aPassInPlaceOfTheEngineReachesIt(
      String program, String when, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      boolean refused = when.equals("after a refusal");
      Leelaz engine = Lizzie.leelaz;
      if (refused) Files.createFile(GameGtpFixture.refusal(game.directory, "A"));
      game.userPlays(2, 2);
      if (refused) {
        // If its start ends only now, the engine is asked once more, and refuses again.
        awaitCondition(
            () -> game.timesAsked("A") > 0 && engine.unansweredMove == null,
            () -> "no answer, " + game,
            15);
      } else game.awaitAsked("A", 1);
      SwingUtilities.invokeAndWait(() -> Lizzie.board.pass());
      if (!refused) game.replies("A", "D4");
      awaitCondition(() -> !game.told("A", "play W pass").isEmpty(), () -> "not told, " + game, 15);
      game.awaitEverywhere("{C17=B}");
      takeBack(1);
      game.awaitEverywhere("{C17=B}");
      takeBack(1);
      game.awaitEverywhere("{}");
    }
  }

  /** Once moves were taken back, whose turn it is does not say who has made the next pass. */
  @ParameterizedTest
  @CsvSource({
    "Gnugo, the user passes for the engine", "Sayuri, the user passes for the engine",
    "KataGo, the user passes for the engine",
    "Gnugo, the user passes again", "Sayuri, the user passes again", "KataGo, the user passes again",
    "Gnugo, forward", "Sayuri, forward", "KataGo, forward"
  })
  void aPassAfterMovesWereTakenBackReachesTheEngine(
      String program, String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      String three = "{C17=B, D16=B, Q16=W}";
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      game.replies("A", "Q16");
      game.awaitEverywhere("{C17=B, Q16=W}");
      game.userPlays(3, 3);
      game.awaitAsked("A", 2);
      if (how.equals("the user passes for the engine")) {
        game.replies("A", "R4");
        game.awaitEverywhere("{C17=B, D16=B, Q16=W, R4=W}");
        game.userPlays(4, 4);
        game.awaitAsked("A", 3);
        takeBack(2);
        game.replies("A", "K10");
      } else {
        game.replies("A", "pass");
        awaitCondition(() -> Lizzie.board.getData().isPassNode(), () -> "no pass, " + game, 15);
        game.awaitEverywhere(three);
        takeBack(1);
      }
      game.awaitEverywhere(three);
      if (how.equals("forward")) SwingUtilities.invokeAndWait(() -> Lizzie.board.nextMove(true));
      else SwingUtilities.invokeAndWait(() -> Lizzie.board.pass());
      game.awaitEverywhere(three);
      int asked = game.timesAsked("A");
      game.userPlays(5, 5);
      game.awaitAsked("A", asked + 1);
      game.replies("A", "D4");
      game.awaitEverywhere("{C17=B, D16=B, D4=W, F14=B, Q16=W}");
      takeBack(2);
      game.awaitEverywhere(three);
      takeBack(2);
      game.awaitEverywhere("{C17=B, Q16=W}");
      assertEquals(List.of("play W pass"), game.told("A", "pass"));
    }
  }

  /**
   * The participants tell each other their passes. Two in a row end the game. An engine that only
   * analyses does not have the last one until it is told.
   */
  @ParameterizedTest
  @CsvSource({
    "Gnugo, genmove, C17 pass D16 pass pass", "Gnugo, genmove, C17 pass D16 E16 pass pass",
    "KataGo, genmove, C17 pass D16 pass pass", "KataGo, genmove, C17 pass D16 E16 pass pass",
    "Gnugo, analysis, C17 pass D16 pass pass", "Gnugo, analysis, C17 pass D16 E16 pass pass",
    "Sayuri, analysis, C17 pass D16 pass pass", "Sayuri, analysis, C17 pass D16 E16 pass pass",
    "KataGo, analysis, C17 pass D16 pass pass", "KataGo, analysis, C17 pass D16 E16 pass pass"
  })
  void anEngineGameIsTakenBackOverItsPasses(
      String program, String how, String moves, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    List<String> played = List.of(moves.split(" "));
    try (PairGame game = new PairGame(root, program, null)) {
      game.startsAnEngineGame(how.equals("genmove"));
      game.enginesPlay(played, 0, () -> null);
      game.awaitNoEngineGame();
      game.isTakenBack(played, played.size());
    }
  }

  /**
   * In a game by analysis the engine looks for its move once the user has made one, whichever color
   * the user has and whether that move is new or was taken back before.
   */
  @ParameterizedTest
  @CsvSource({
    "KataGo, W, pass, once", "KataGo, W, pass, again", "KataGo, W, Q16, again",
    "Sayuri, W, pass, once", "Gnugo, W, pass, once", "Gnugo, W, Q16, again",
    "KataGo, B, pass, once", "KataGo, B, pass, again", "KataGo, B, Q16, again"
  })
  void aGameByAnalysisGoesOnAfterTheMoveOfTheUser(
      String program, String user, String move, String how,
      @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    try (PairGame game = new PairGame(root, program, null)) {
      Files.createFile(GameGtpFixture.analysis(game.directory, "A"));
      boolean black = user.equals("B");
      SwingUtilities.invokeAndWait(() -> game.beginsByAnalysis(black));
      Map<String, String> stones = new java.util.TreeMap<>();
      if (!black) {
        game.awaitAnalysisAfter("A", null);
        game.replies("A", "C17");
        stones.put("C17", "B");
        game.awaitEverywhere(stones.toString());
      }
      Runnable moves =
          () -> {
            if (move.equals("pass")) Lizzie.board.pass();
            else Lizzie.board.place(15, 3);
          };
      SwingUtilities.invokeAndWait(moves);
      if (how.equals("again")) {
        takeBack(1);
        game.awaitEverywhere(stones.toString());
        SwingUtilities.invokeAndWait(moves);
      }
      game.awaitAnalysisAfter("A", user + " " + move);
      if (!move.equals("pass")) stones.put(move, user);
      game.replies("A", "D4");
      stones.put("D4", black ? "W" : "B");
      game.awaitEverywhere(stones.toString());
    } finally {
      LizzieFrame.toolbar = previousToolbar;
    }
  }

  /**
   * A pass that the engine finds best is its move. It is told of that pass once, and then it is the
   * turn of the user, however often the analysis names a pass again.
   */
  @ParameterizedTest
  @CsvSource({
    "KataGo, B, Q16", "KataGo, B, pass", "KataGo, W, Q16", "KataGo, W, pass",
    "Sayuri, B, pass", "Sayuri, W, Q16", "Gnugo, B, Q16", "Gnugo, W, pass"
  })
  void theEnginePassesInAGameByAnalysis(
      String program, String user, String move, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    try (PairGame game = new PairGame(root, program, null)) {
      Files.createFile(GameGtpFixture.analysis(game.directory, "A"));
      boolean black = user.equals("B");
      String engine = black ? "W" : "B";
      SwingUtilities.invokeAndWait(() -> game.beginsByAnalysis(black));
      Map<String, String> stones = new java.util.TreeMap<>();
      if (!black) {
        game.awaitAnalysisAfter("A", null);
        game.replies("A", "C17");
        stones.put("C17", "B");
        game.awaitEverywhere(stones.toString());
      }
      SwingUtilities.invokeAndWait(
          () -> {
            if (move.equals("pass")) Lizzie.board.pass();
            else Lizzie.board.place(15, 3);
          });
      if (!move.equals("pass")) stones.put(move, user);
      game.awaitAnalysisAfter("A", user + " " + move);
      int moves = Lizzie.board.getHistory().getMoveNumber();

      game.replies("A", "pass");
      game.awaitAnalysisAfter("A", engine + " pass");
      assertTrue(Lizzie.board.getData().isPassNode());
      assertEquals(engine.equals("B"), Lizzie.board.getData().lastMoveColor.isBlack());
      assertEquals(black, Lizzie.board.getHistory().isBlacksTurn());

      // The engine goes on analysing for the user. The second reply shows that the first was read.
      for (String best : List.of("pass", "D16")) {
        game.replies("A", best);
        awaitCondition(
            () -> {
              List<MoveData> found = Lizzie.leelaz.getBestMoves();
              return !found.isEmpty() && found.get(0).coordinate.equals(best);
            },
            () -> "not analysed: " + best + ", " + game,
            15);
      }
      assertEquals(moves + 1, Lizzie.board.getHistory().getMoveNumber());

      SwingUtilities.invokeAndWait(() -> Lizzie.board.place(16, 15));
      stones.put("R4", user);
      game.awaitAnalysisAfter("A", user + " R4");
      game.replies("A", "D4");
      stones.put("D4", engine);
      game.awaitEverywhere(stones.toString());
      List<String> passes = new ArrayList<>(List.of("play " + engine + " pass"));
      if (move.equals("pass")) passes.add(0, "play " + user + " pass");
      assertEquals(passes, game.told("A", "pass"));
    } finally {
      LizzieFrame.toolbar = previousToolbar;
    }
  }

  /**
   * The same analysis plays for the user as well if both colors are chosen, on a board that is
   * recognised on the screen, and without any game. A pass would have no end or reach nobody there.
   */
  @ParameterizedTest
  @CsvSource({"for the user", "one-way recognition", "two-way recognition", "no game"})
  void theAnalysisPassesOnlyForTheEngineOfAGame(
      String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Files.createFile(GameGtpFixture.analysis(game.directory, "A"));
      boolean userIsBlack = how.equals("for the user");
      SwingUtilities.invokeAndWait(
          () -> {
            game.beginsByAnalysis(userIsBlack);
            LizzieFrame.toolbar.chkAutoPlayBlack.setSelected(true);
            Lizzie.frame.syncBoard = how.endsWith("recognition");
            Lizzie.frame.bothSync = how.startsWith("two-way");
            Lizzie.config.readBoardPonder = true;
            Lizzie.frame.isAnaPlayingAgainstLeelaz = !how.equals("no game");
          });
      game.awaitAnalysisAfter("A", null);
      int analyses = game.told("A", "analyze").size();
      game.replies("A", "pass");
      awaitCondition(
          () -> game.told("A", "analyze").size() > analyses, () -> "not read, " + game, 15);
      game.replies("A", "D4");
      game.awaitEverywhere("{D4=B}");
      assertEquals(List.of(), game.told("A", "pass"));
    } finally {
      LizzieFrame.toolbar = previousToolbar;
    }
  }

  /**
   * The engines of an engine game do not hear of a pass that the user makes in it. If the board took
   * one, the next move would not fit and the game would never go on.
   */
  @ParameterizedTest
  @CsvSource({
    "Gnugo, genmove, P", "Gnugo, analysis, P", "KataGo, genmove, P", "KataGo, analysis, P",
    "Gnugo, genmove, P on the separate board", "Gnugo, analysis, change of the turn",
    "KataGo, genmove, change of the turn", "KataGo, analysis, change of the turn"
  })
  void anEngineGameDoesNotTakeAPassOfTheUser(
      String program, String how, String way, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      Runnable pass =
          () -> {
            if (way.equals("change of the turn")) {
              Lizzie.board.changeNextTurnForTheUser();
              return;
            }
            java.awt.event.KeyEvent key =
                new java.awt.event.KeyEvent(
                    new javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_PRESSED, 0L, 0,
                    java.awt.event.KeyEvent.VK_P, 'p');
            if (way.equals("P")) new featurecat.lizzie.gui.Input().keyPressed(key);
            else new featurecat.lizzie.gui.InputIndependentMainBoard().keyPressed(key);
          };
      game.startsAnEngineGame(how.equals("genmove"));
      game.enginesPlay(
          List.of("C17", "Q16", "D16", "R4"),
          0,
          () -> {
            SwingUtilities.invokeAndWait(pass);
            return null;
          });
      awaitCondition(
          () -> PairGame.shown().equals("{C17=B, D16=B, Q16=W, R4=W}"),
          () -> "the game does not go on, " + Lizzie.engineGame.current() + ", " + game,
          15);
      assertEquals(4, Lizzie.board.getHistory().getMoveNumber());
      if (how.equals("genmove")) game.awaitAsked("A", 3);
      else game.awaitAnalysisAfter("A", "W R4");
      // Without an engine game the same key passes.
      SwingUtilities.invokeAndWait(Lizzie.engineGame::stop);
      game.awaitNoEngineGame();
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.leelaz.canAddPlayer = false;
            pass.run();
          });
      assertEquals(5, Lizzie.board.getHistory().getMoveNumber());
      assertTrue(Lizzie.board.getData().isPassNode());
    }
  }

  /** The start has its board by the time it asks for the parameters, and fails if that changes. */
  @ParameterizedTest
  @CsvSource({"key", "console"})
  void aPassOfTheUserDoesNotEndTheStartOfAnEngineGame(
      String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Path hold = GameGtpFixture.hold(game.directory, "A");
      Files.writeString(hold, "kata-get-param-state");
      game.startsAnEngineGame(false);
      awaitCondition(() -> !game.told("A", "kata-get-param-state").isEmpty(), game::toString, 15);
      assertTrue(Lizzie.engineGame.current().starting());
      if (how.equals("console")) typeInTheConsole("play B pass");
      else SwingUtilities.invokeAndWait(() -> Lizzie.board.passOfTheUser());
      Files.delete(hold);
      awaitCondition(
          () -> Lizzie.engineGame.current().playing() || !game.failedStarts.isEmpty(),
          game::toString,
          15);
      assertEquals(List.of(), game.failedStarts);
      game.enginesPlay(List.of("C17", "Q16"), 0, () -> null);
      game.awaitAnalysisAfter("A", "W Q16");
    }
  }

  /**
   * The second pass decides the game at once. Its engine only analyses, so it does not have that
   * pass yet; whether and when it takes it changes nothing about the game.
   */
  @ParameterizedTest
  @CsvSource({
    "KataGo, late, pauses and goes on", "Gnugo, late, pauses and goes on",
    "KataGo, late, stops", "Gnugo, late, stops",
    "KataGo, late, takes back", "Gnugo, late, takes back",
    "KataGo, refused, waits", "Gnugo, refused, waits",
    "KataGo, never, waits", "Gnugo, never, waits"
  })
  void theLastPassEndsAnEngineGameWhateverItsEngineAnswers(
      String program, String answer, String user, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    List<String> played = List.of("C17", "Q16", "D16", "pass", "pass");
    try (PairGame game = new PairGame(root, program, null)) {
      game.startsAnEngineGame(false);
      Path hold = GameGtpFixture.hold(game.directory, "A");
      if (answer.equals("never")) game.created.get("A").restoreTimeoutMillis = 500L;
      game.enginesPlay(
          played,
          0,
          () ->
              Files.createFile(
                  answer.equals("refused")
                      ? GameGtpFixture.refusedPass(game.directory, "A")
                      : hold));
      awaitCondition(() -> Lizzie.board.getHistory().getMoveNumber() == 5, game::toString, 15);
      // The end follows the move at once. A product that waits for the answer first is still on.
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
      while (Lizzie.engineGame.current().playing() && System.nanoTime() < end) Thread.sleep(5L);
      if (user.equals("pauses and goes on")) {
        // What the other one would play if it was asked.
        game.replies("C", "R4");
        SwingUtilities.invokeAndWait(
            () -> {
              Lizzie.engineGame.pause();
              Lizzie.engineGame.resume();
            });
        awaitCondition(
            () -> !game.isEngineGameOn() || Lizzie.board.getHistory().getMoveNumber() > 5,
            game::toString,
            15);
      } else if (user.equals("stops")) {
        SwingUtilities.invokeAndWait(Lizzie.engineGame::stop);
      }
      assertEquals(5, Lizzie.board.getHistory().getMoveNumber(), "a move after the end");
      // The app shuts an engine down that does not even answer while the game is wound up.
      if (user.equals("pauses and goes on") || user.equals("stops")) Files.delete(hold);
      game.awaitNoEngineGame();
      if (user.equals("takes back")) takeBack(2);
      if (answer.equals("refused")) {
        // It refuses that pass in the board as well. The user is told, and as after any board that
        // an engine refuses, this one is not used until it is started again.
        awaitCondition(
            () ->
                ((PairGameFrame) Lizzie.frame).restoreFailures > 0
                    && !game.created.get("A").isLoaded(),
            game::toString,
            15);
        // It may still be asked whether it has that board.
        List<String> told = game.told("A", "play");
        int undone = game.told("A", "undo").size();
        takeBack(2);
        assertEquals(3, Lizzie.board.getHistory().getMoveNumber());
        assertEquals(told, game.told("A", "play"));
        assertEquals(undone, game.told("A", "undo").size());
        return;
      }
      if (answer.equals("never")) {
        // The user is told that this engine does not have the board. KataGo, which does not confirm
        // its own parameters either, is not used any more.
        awaitCondition(
            () ->
                program.equals("KataGo")
                    ? !game.created.get("A").isLoaded()
                    : ((PairGameFrame) Lizzie.frame).restoreFailures > 0,
            game::toString,
            15);
      }
      Files.deleteIfExists(hold);
      if (answer.equals("never")) return;
      game.isTakenBack(played, user.equals("takes back") ? 3 : played.size());
      assertEquals(5, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    }
  }

  /**
   * If the save fails before the game is wound up, the engine whose turn it would be comes to the
   * front. It was not told the last move, whichever way that ended the game.
   */
  @ParameterizedTest
  @CsvSource({
    "KataGo, analysis, passes, fails", "Gnugo, analysis, passes, fails",
    "KataGo, analysis, passes, fails early", "Gnugo, analysis, passes, fails early",
    "Sayuri, analysis, passes, fails early", "KataGo, genmove, passes, fails early",
    "Gnugo, genmove, passes, fails early", "KataGo, analysis, full, succeeds",
    "Gnugo, analysis, full, succeeds", "KataGo, analysis, full, fails early",
    "Gnugo, analysis, full, fails early", "KataGo, analysis, passes, fails early and is stopped",
    "Gnugo, analysis, passes, fails early and is stopped"
  })
  void anEngineGameIsTakenBackWhetherOrNotItCouldBeSaved(
      String program,
      String how,
      String ending,
      String save,
      @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    boolean full = ending.equals("full");
    boolean saved = save.equals("succeeds");
    try (PairGame game = new PairGame(root, program, null)) {
      List<String> played = new ArrayList<>();
      List<featurecat.lizzie.enginegame.EngineGameMove> opening = new ArrayList<>();
      if (full) {
        // Black fills one half and White the other, so that all have a liberty until the last move.
        for (int i = 0; i < 361; i++) {
          int point = i % 2 == 0 ? i / 2 : 360 - i / 2;
          played.add(Board.convertCoordinatesToName(point % 19, point / 19));
          if (i == 360) continue;
          opening.add(
              0,
              new featurecat.lizzie.enginegame.EngineGameMove(
                  point % 19, point / 19, i + 1, i % 2 == 0, false));
        }
        Lizzie.config.noCapture = true;
      } else {
        played.addAll(List.of("C17", "Q16", "D16", "pass", "pass"));
      }
      game.pair.manager.windsUpAfterFailedSave = save.startsWith("fails early");
      if (save.endsWith("stopped")) {
        game.pair.manager.atFailedSave = () -> Lizzie.engineGame.stop();
      }
      AtomicBoolean canWrite = new AtomicBoolean(saved);
      game.pair.manager.saveWriter =
          (path, text, sgf) -> {
            if (!canWrite.get()) throw new IOException("controlled failure of the save");
          };
      game.startsAnEngineGame(
          how.equals("genmove"),
          start -> {
            start.autosave(true);
            if (full) start.continueGame(true).continueMoves(opening);
          });
      CompletableFuture<Void> woundUp =
          EngineManager.activeEngineGameTransactionForTest().retirementCompleted;
      game.enginesPlay(played, opening.size(), () -> null);
      if (saved) game.awaitNoEngineGame();
      else {
        awaitCondition(() -> game.pair.manager.saveFailures > 0, game::toString, 15);
        SwingUtilities.invokeAndWait(() -> {});
      }
      if (full) {
        // A step before the game is wound up is refused, as its engines still belong to it.
        if (!saved) woundUp.get(15, TimeUnit.SECONDS);
        // No engine can be given a board on which nothing has a liberty.
        takeBack(1);
        game.isTakenBack(played, played.size() - 1, 2);
      } else {
        game.isTakenBack(played, played.size());
      }
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
      if (!saved) {
        canWrite.set(true);
        assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
        game.awaitNoEngineGame();
        game.awaitEverywhere(PairGame.stones(played, full ? played.size() - 3 : 0));
      }
    }
  }

  /** The engine lacks the last move from the end of the game on, however long the save takes. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, succeeds, at once", "Gnugo, succeeds, at once",
    "KataGo, fails, at once", "Gnugo, fails, at once",
    "KataGo, succeeds, afterwards", "Gnugo, succeeds, afterwards",
    "KataGo, fails, afterwards", "Gnugo, fails, afterwards"
  })
  void anEngineGameIsTakenBackWhileItIsSaved(
      String program, String save, String when, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    List<String> played = List.of("C17", "Q16", "D16", "pass", "pass");
    CountDownLatch canWrite = new CountDownLatch(1);
    try (PairGame game = new PairGame(root, program, null)) {
      AtomicBoolean fails = new AtomicBoolean(save.equals("fails"));
      game.pair.manager.saveWriter =
          (path, text, sgf) -> {
            try {
              assertTrue(canWrite.await(30, TimeUnit.SECONDS));
            } catch (InterruptedException interruption) {
              throw new AssertionError(interruption);
            }
            if (fails.get()) throw new IOException("controlled failure of the save");
          };
      game.startsAnEngineGame(false, start -> start.autosave(true));
      CompletableFuture<Void> woundUp =
          EngineManager.activeEngineGameTransactionForTest().retirementCompleted;
      game.enginesPlay(played, 0, () -> null);
      awaitCondition(() -> !Lizzie.engineGame.current().playing(), game::toString, 15);
      if (when.equals("at once")) takeBack(1);
      woundUp.get(15, TimeUnit.SECONDS);
      takeBack(when.equals("at once") ? 1 : 2);
      game.awaitEverywhere(PairGame.stones(played, 3));
      canWrite.countDown();
      if (fails.get()) {
        awaitCondition(() -> game.pair.manager.saveFailures > 0, game::toString, 15);
        game.awaitEverywhere(PairGame.stones(played, 3));
        fails.set(false);
        assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      }
      game.awaitNoEngineGame();
      game.isTakenBack(played, 3);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    } finally {
      canWrite.countDown();
    }
  }

  /** While KataGo gets its own parameters back it takes no board. It gets that afterwards. */
  @ParameterizedTest
  @ValueSource(strings = {"stops", "saves again", "steps back"})
  void theBoardIsNotLostWhileTheParametersAreRestored(
      String user, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    List<String> played = List.of("C17", "Q16", "D16", "pass", "pass");
    CountDownLatch canSend = new CountDownLatch(1);
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      game.pair.manager.saveWriter =
          (path, text, sgf) -> {
            if (fails.get()) throw new IOException("controlled failure of the save");
          };
      game.startsAnEngineGame(false, start -> start.autosave(true));
      CompletableFuture<Void> woundUp =
          EngineManager.activeEngineGameTransactionForTest().retirementCompleted;
      RunningPair.restoreQueue().submit(() -> canSend.await(30, TimeUnit.SECONDS));
      game.enginesPlay(played, 0, () -> null);
      awaitCondition(() -> game.pair.manager.saveFailures > 0, game::toString, 15);
      woundUp.get(15, TimeUnit.SECONDS);
      Leelaz front = Lizzie.leelaz;
      // The board after this step waits to be sent when the engine is taken.
      int back = user.equals("steps back") ? 1 : 0;
      takeBack(back);
      Path hold = Files.createFile(GameGtpFixture.hold(game.directory, front.oriEnginename));
      if (user.equals("stops")) SwingUtilities.invokeAndWait(Lizzie.engineGame::stop);
      else {
        fails.set(false);
        assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      }
      awaitCondition(() -> !front.isLifecycleFree(), game::toString, 15);
      canSend.countDown();
      // The board is on its way, and the engine still answers nothing about its parameters.
      Thread.sleep(300L);
      assertFalse(front.isLifecycleFree());
      Files.delete(hold);
      game.isTakenBack(played, played.size() - back);
      assertTrue(front.isLoaded());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
      fails.set(false);
      if (user.equals("stops")) {
        assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      }
    } finally {
      canSend.countDown();
    }
  }

  /** The engine has confirmed the board before it gets its parameters back, and drops the steps. */
  @Test
  void aStepWhileTheParametersAreRestoredReachesTheEngine(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    List<String> played = List.of("C17", "Q16", "D16", "pass", "pass");
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      game.pair.manager.saveWriter =
          (path, text, sgf) -> {
            if (fails.get()) throw new IOException("controlled failure of the save");
          };
      game.startsAnEngineGame(false, start -> start.autosave(true));
      game.enginesPlay(played, 0, () -> null);
      awaitCondition(() -> game.pair.manager.saveFailures > 0, game::toString, 15);
      awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending(), game::toString, 15);
      Leelaz front = Lizzie.leelaz;
      Path hold = GameGtpFixture.hold(game.directory, front.oriEnginename);
      Files.writeString(hold, "kata-set-params");
      fails.set(false);
      assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      awaitCondition(() -> !front.isLifecycleFree(), game::toString, 15);
      takeBack(2);
      assertFalse(front.isLifecycleFree());
      Files.delete(hold);
      game.awaitNoEngineGame();
      game.isTakenBack(played, 3);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** An engine game of analysing engines has ended, and the user looks at it. */
  private static void playsAGameThatIsNotSaved(PairGame game, AtomicBoolean fails)
      throws Exception {
    game.pair.manager.saveWriter =
        (path, text, sgf) -> {
          if (fails.get()) throw new IOException("controlled failure of the save");
        };
    game.startsAnEngineGame(false, start -> start.autosave(true));
    game.enginesPlay(List.of("C17", "Q16", "D16", "pass", "pass"), 0, () -> null);
    awaitCondition(() -> game.pair.manager.saveFailures > 0, game::toString, 15);
    awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending(), game::toString, 15);
  }

  /** Until the returned file is gone, the engine in front does not get its own parameters back. */
  private static Path holdsTheParameters(PairGame game, AtomicBoolean fails) throws Exception {
    return holdsTheParameters(game, fails, Lizzie.leelaz);
  }

  private static Path holdsTheParameters(PairGame game, AtomicBoolean fails, Leelaz engine)
      throws Exception {
    Path hold = GameGtpFixture.hold(game.directory, engine.oriEnginename);
    Files.writeString(hold, "kata-set-params");
    fails.set(false);
    assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
    awaitCondition(() -> !engine.isLifecycleFree(), game::toString, 15);
    // Until then the engine still reads what it was sent before.
    awaitCondition(
        () -> game.lastTold(engine).startsWith("kata-set-params"),
        game::toString,
        15);
    return hold;
  }

  /**
   * The engines drop what they are told of a new record, and get its board afterwards. A record
   * that is opened brings its board itself. {@code beside} is the engine in second place.
   */
  @ParameterizedTest
  @CsvSource({
    "clears it, none", "clears it and moves, none", "clears it twice, none", "resizes it, none",
    "puts handicap stones on it, none", "puts a problem on it, none", "joins a room, none",
    "opens a record, none", "fails to open one and steps back, none",
    "clears it, another", "clears it and moves, another", "resizes it, another",
    "opens a record, another", "clears it, the other player", "resizes it, the other player"
  })
  void aNewRecordIsNotLostWhileTheParametersAreRestored(
      String user, String beside, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    int width = Board.boardWidth;
    int height = Board.boardHeight;
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      LizzieFrame.menu.txtKomi = new javax.swing.JTextField();
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      String player = front.oriEnginename.equals("A") ? "C" : "A";
      if (!beside.equals("none")) game.pair.choose(beside.equals("another") ? "B" : player, false);
      takeBack(2);
      game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
      SwingUtilities.invokeAndWait(front::ponder);
      Board.ClearStateSnapshot shown = Lizzie.board.captureClearState();
      Path hold = holdsTheParameters(game, fails);
      int before = game.told(front.oriEnginename, "").size();
      if (user.startsWith("fails")) {
        theUser(game, "clears it");
        SwingUtilities.invokeAndWait(() -> Lizzie.board.restoreClearState(shown));
        takeBack(1);
      } else theUser(game, user);
      assertFalse(front.isLifecycleFree());
      Files.delete(hold);

      game.awaitNoEngineGame();
      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
      game.awaitEverywhere(PairGame.shown());
      assertEquals(user.startsWith("fails"), PairGame.shown().contains("Q16=W"));
      List<Leelaz> used = beside.equals("none") ? List.of(front) : List.of(front, Lizzie.leelaz2);
      for (Leelaz engine : used) {
        awaitCondition(
            () -> game.lastTold(engine).contains("analyze"),
            () -> engine.oriEnginename + " does not analyse, " + game,
            15);
      }
      List<String> told = game.told(front.oriEnginename, "");
      told = told.subList(before, told.size());
      assertEquals(1, told.stream().filter("clear_board"::equals).count(), told::toString);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    } finally {
      Board.boardWidth = width;
      Board.boardHeight = height;
      Zobrist.init();
    }
  }

  /** With a button of another window, before or after the engines have the new record. */
  @ParameterizedTest
  @CsvSource({
    "stops, none, during", "stops, another, during", "stops and goes on, none, during",
    "stops, none, after"
  })
  void theAnalysisOfANewRecordThatTheUserHasStoppedDoesNotGoOn(
      String user, String beside, String when, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      if (!beside.equals("none")) game.pair.choose("B", false);
      takeBack(2);
      game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
      SwingUtilities.invokeAndWait(front::ponder);
      Path hold = holdsTheParameters(game, fails);
      theUser(game, "clears it");
      if (when.equals("after")) {
        Files.delete(hold);
        awaitCondition(
            () -> !Lizzie.board.isEngineAlignmentPending()
                && game.lastTold(front).contains("analyze"),
            game::toString,
            15);
      }
      assertTrue(front.isPondering());
      SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderAlone);
      assertFalse(front.isPondering());
      boolean goesOn = user.endsWith("goes on");
      if (goesOn) SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderAlone);
      Files.deleteIfExists(hold);

      game.awaitNoEngineGame();
      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
      game.awaitEverywhere("{}");
      if (goesOn) {
        awaitCondition(() -> game.lastTold(front).contains("analyze"), game::toString, 15);
      } else {
        Thread.sleep(300L);
        assertFalse(game.lastTold(front).contains("analyze"), () -> "analyses again, " + game);
      }
      assertEquals(goesOn, front.isPondering());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /**
   * The game that could not be saved is still there, but its board is gone. It is stopped before it
   * is wound up, or afterwards.
   */
  @ParameterizedTest
  @CsvSource({
    "early, clears it", "early, clears it and moves", "early, resizes it", "late, clears it",
    "late, clears it and moves", "late, resizes it"
  })
  void aNewRecordIsNotLostWhenAGameThatIsNotSavedIsStopped(
      String stop, String user, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    int width = Board.boardWidth;
    int height = Board.boardHeight;
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      List<Path> holds = new ArrayList<>();
      for (String name : List.of("A", "C")) holds.add(GameGtpFixture.hold(game.directory, name));
      if (stop.equals("early")) {
        game.pair.manager.windsUpAfterFailedSave = true;
        game.pair.manager.atFailedSave = () -> Lizzie.engineGame.stop();
        game.pair.manager.saveWriter =
            (path, text, sgf) -> {
              if (!fails.get()) return;
              for (Path hold : holds) Files.writeString(hold, "kata-set-params");
              throw new IOException("controlled failure of the save");
            };
        game.startsAnEngineGame(false, start -> start.autosave(true));
        game.enginesPlay(List.of("C17", "Q16", "D16", "pass", "pass"), 0, () -> null);
        awaitCondition(() -> game.pair.manager.saveFailures > 0, game::toString, 15);
      } else {
        playsAGameThatIsNotSaved(game, fails);
        for (Path hold : holds) Files.writeString(hold, "kata-set-params");
        SwingUtilities.invokeAndWait(Lizzie.engineGame::stop);
      }
      Leelaz front = Lizzie.leelaz;
      awaitCondition(
          () -> game.lastTold(front).startsWith("kata-set-params"), game::toString, 15);
      assertFalse(front.isLifecycleFree());
      theUser(game, user);
      assertTrue(Lizzie.board.isEngineAlignmentPending(), "nobody will send the board");
      assertFalse(front.isLifecycleFree());
      for (Path hold : holds) Files.delete(hold);

      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
      game.awaitEverywhere(PairGame.shown());
      assertFalse(PairGame.shown().contains("Q16=W"));
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
      fails.set(false);
      assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      game.awaitNoEngineGame();
      game.awaitEverywhere(PairGame.shown());
    } finally {
      Board.boardWidth = width;
      Board.boardHeight = height;
      Zobrist.init();
    }
  }

  /**
   * The user chose the game while the engines still had the parameters of an engine game, and its
   * first second is over before they have their own ones back. {@code beside} is the engine in second
   * place.
   */
  @ParameterizedTest
  @CsvSource({
    "the user, none, during", "the engine, none, during", "a handicap, none, during",
    "a clock, none, during", "the user, B, during", "the engine, B, during",
    "a handicap, B, during", "the user, none, after", "the engine, none, after",
    "a handicap, none, after", "a clock, none, after"
  })
  void aGameThatBeginsWhileTheParametersAreRestoredGetsItsFirstMove(
      String first, String beside, String when, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      String name = front.oriEnginename;
      if (!beside.equals("none")) game.pair.choose(beside, false);
      Path hold = holdsTheParameters(game, fails);
      if (when.equals("after")) {
        Files.delete(hold);
        game.awaitNoEngineGame();
        awaitCondition(
            () -> front.isLifecycleFree() && !Lizzie.board.isEngineAlignmentPending(),
            game::toString,
            15);
      }
      int before = game.told(name, "").size();
      boolean clock = first.equals("a clock");
      boolean userIsFirst = first.equals("the user") || clock;
      Lizzie.config.maxGameThinkingTimeSeconds = 7;
      game.startsAgain(first.equals("a handicap") ? 2 : 0, !first.equals("the engine"), clock);
      if (when.equals("during")) {
        // A game that does not wait has begun by then, and its request has been refused.
        Thread.sleep(1500L);
        assertFalse(front.isLifecycleFree());
        if (userIsFirst && Lizzie.frame.allowPlaceStone) game.userPlays(9, 9);
        Files.delete(hold);
      }
      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      if (userIsFirst && PairGame.shown().equals("{}")) game.userPlays(9, 9);

      game.awaitAsked(name, 1);
      List<String> told = game.told(name, "");
      told = told.subList(before, told.size());
      assertEquals(clock ? 1 : 0, told.stream().filter("kata-set-param maxTime 7"::equals).count());
      theEnginesAnswer(game, beside, 1);
      assertEquals(
          switch (first) {
            case "the engine" -> "{R4=B}";
            case "a handicap" -> "{D4=B, Q16=B, R4=W}";
            default -> "{K10=B, R4=W}";
          },
          PairGame.shown());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /**
   * The window for a new game keeps the engine from others, and is open when the engine game before
   * has been saved. {@code answers} says whether the engine has its own parameters back by then.
   */
  @ParameterizedTest
  @CsvSource({
    "begins the game, before", "begins the game, after", "cancels, before", "cancels, after",
    "cancels and analyses, before", "cancels and analyses, after"
  })
  void theWindowForANewGameDoesNotEndTheEngine(
      String user, String answers, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    List<String> played = List.of("C17", "Q16", "D16", "pass", "pass");
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      String name = front.oriEnginename;
      Object process = front.currentEngineIncarnation();
      Lizzie.config.genmoveGameNoTime = true;
      if (user.endsWith("analyses")) {
        takeBack(2);
        SwingUtilities.invokeAndWait(front::ponder);
        // The step back may have resumed the analysis as well.
        assertTrue(game.toldBeforeNow(name, "analyze") > 0);
      }
      OpenNewGameDialog window = OpenNewGameDialog.with(front);
      window.isOpened();
      int before = game.told(name, "").size();
      Path hold = GameGtpFixture.hold(game.directory, name);
      if (answers.equals("after")) Files.writeString(hold, "kata-set-params");
      fails.set(false);
      assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      if (answers.equals("after")) {
        awaitCondition(
            () ->
                !front.isCurrentLiveEngineIncarnation(process)
                    || game.lastTold(front).startsWith("kata-set-params"),
            game::toString,
            15);
      } else {
        awaitCondition(
            () -> !EngineManager.hasUnrestoredEngineGameParameters(),
            () -> "the parameters are still those of the game, " + game,
            15);
      }
      assertTrue(front.isCurrentLiveEngineIncarnation(process), "the engine was ended");
      window.isClosed(user.startsWith("cancels"));
      if (answers.equals("after")) {
        Thread.sleep(300L);
        Files.delete(hold);
      }

      if (user.equals("begins the game")) {
        awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
        game.userPlays(9, 9);
        game.awaitAsked(name, 1);
        theEnginesAnswer(game, "none", 1);
        assertEquals("{K10=B, R4=W}", PairGame.shown());
      } else {
        awaitCondition(
            () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
        if (user.endsWith("analyses")) {
          game.awaitEverywhere(PairGame.stones(played, 3));
          awaitCondition(
              () -> game.lastTold(front).contains("analyze"),
              () -> "does not analyse, " + game,
              15);
          assertTrue(front.isPondering());
        } else game.isTakenBack(played, played.size(), 3);
      }
      List<String> all = game.told(name, "");
      List<String> told = all.subList(before, all.size());
      long searches =
          told.stream()
              .takeWhile(line -> !line.startsWith("kata-set-params"))
              .filter(line -> line.contains("analyze") || line.contains("genmove"))
              .count();
      assertEquals(
          0, searches, () -> "searched with the parameters of the game: "
              + all.subList(before - 9, before) + told);
      assertTrue(front.isCurrentLiveEngineIncarnation(process));
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).gamesNotStarted);
    }
  }

  /** The user chooses another engine in the window that is open when the game has been saved. */
  @Test
  void theWindowForANewGameChangesTheEngineAfterTheParametersAreRestored(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      Object process = front.currentEngineIncarnation();
      Lizzie.config.genmoveGameNoTime = true;
      OpenNewGameDialog window = OpenNewGameDialog.with(game.created.get("B"));
      window.isOpened();
      fails.set(false);
      assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      awaitCondition(
          () -> !EngineManager.hasUnrestoredEngineGameParameters(),
          () -> "the parameters are still those of the game, " + game,
          15);
      assertTrue(front.isCurrentLiveEngineIncarnation(process), "the engine was ended");
      window.changesTo(1);
      window.isClosed(false);

      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      assertEquals("B", Lizzie.leelaz.oriEnginename);
      game.userPlays(9, 9);
      game.awaitAsked("B", 1);
      theEnginesAnswer(game, "none", 1);
      assertEquals("{K10=B, R4=W}", PairGame.shown());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** The next engine game has its engines before the last one could give their parameters back. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theNextEngineGameWaitsForTheParametersOfTheLastOne(
      boolean genmove, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    // As KataGo does, they know clear_cache, which a game sends before it sets its parameters.
    List<String> listed = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
    listed.addAll(
        List.of(
            "clear_cache", "kata-analyze", "kata-genmove_analyze", "kata-get-param",
            "kata-get-param-state", "kata-get-rules", "kata-set-param", "kata-set-params",
            "kata-set-rules", "lz-analyze", "stop", "time_left", "time_settings"));
    Path directory = Files.createDirectories(root.resolve("engines"));
    for (String name : List.of("A", "C")) {
      Files.write(GameGtpFixture.commands(directory, name), listed);
    }
    CountDownLatch isNext = new CountDownLatch(1);
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      List<Leelaz> engines = List.of(game.created.get("A"), game.created.get("C"));
      List<Object> processes = engines.stream().map(Leelaz::currentEngineIncarnation).toList();
      for (Leelaz engine : engines) {
        ((OrderedStartLeelaz) engine).beforeItsParameters = () -> awaitLatch(isNext);
      }
      fails.set(false);
      assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      game.awaitNoEngineGame();
      List<Path> holds = new ArrayList<>();
      int[] before = new int[2];
      for (int i = 0; i < 2; i++) {
        String name = engines.get(i).oriEnginename;
        if (genmove) Files.deleteIfExists(GameGtpFixture.analysis(game.directory, name));
        Path hold = GameGtpFixture.hold(game.directory, name);
        Files.writeString(hold, "boardsize");
        holds.add(hold);
        before[i] = game.told(name, "").size();
      }
      game.startsAnEngineGame(genmove);
      awaitCondition(
          () -> engines.stream().noneMatch(Leelaz::isLifecycleFree), game::toString, 15);
      isNext.countDown();
      for (int i = 0; i < 2; i++) {
        Leelaz engine = engines.get(i);
        Object process = processes.get(i);
        awaitCondition(
            () ->
                waitsToGetItsParametersBack(engine)
                    || !engine.isCurrentLiveEngineIncarnation(process),
            game::toString,
            15);
        assertTrue(
            engine.isCurrentLiveEngineIncarnation(process), engine.oriEnginename + " was ended");
      }
      for (Path hold : holds) Files.delete(hold);

      game.enginesPlay(List.of("C3", "Q3", "pass", "pass"), 0, () -> null);
      game.awaitNoEngineGame();
      awaitCondition(
          () -> !EngineManager.hasUnrestoredEngineGameParameters(), game::toString, 15);
      for (int i = 0; i < 2; i++) {
        List<String> told = game.told(engines.get(i).oriEnginename, "");
        told = told.subList(before[i], told.size());
        int search = 0;
        while (!told.get(search).contains("analyze")) search++;
        assertTrue(
            told.subList(0, search).stream().anyMatch(line -> line.startsWith("kata-set-params")),
            told::toString);
        assertTrue(told.subList(0, search).contains("clear_cache"), told::toString);
        assertTrue(engines.get(i).isCurrentLiveEngineIncarnation(processes.get(i)));
      }
      assertEquals(List.of(), game.failedStarts);
    } finally {
      isNext.countDown();
    }
  }

  /**
   * The game was not saved before the user began another one, and is saved during that. The engine
   * then refuses to choose a move until it has its own parameters back.
   */
  @ParameterizedTest
  @CsvSource({
    "moves, none, 1", "moves, B, 1", "moves and takes back and moves, none, 1",
    "moves and takes back, none, 0", "moves and stops the game, none, 0",
    "moves and begins again, none, 0", "moves and the restore fails, none, 1",
    "moves and the engine dies, none, 1", "moves while the board is sent, none, 1",
    "moves while the board is sent, B, 1", "moves afterwards, none, 1"
  })
  void theRequestThatIsRefusedWhileTheParametersAreRestoredIsMadeOnce(
      String user, String beside, int asked, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      String name = front.oriEnginename;
      if (!beside.equals("none")) game.pair.choose(beside, false);
      game.startsAgain(0, true, false);
      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      game.awaitEverywhere("{}");
      Path hold = holdsTheParameters(game, fails);
      Object process = front.currentEngineIncarnation();
      boolean isLate = user.endsWith("is sent");
      if (isLate) {
        // The engine has its parameters back, and is asked whether it has the board.
        Files.writeString(hold, "name");
        awaitCondition(
            () -> front.isLifecycleFree() && game.lastTold(front).equals("name"),
            game::toString,
            15);
      }
      if (!user.equals("moves afterwards")) {
        game.userPlays(9, 9);
        assertFalse(front.isThinking, "asked while the parameters are restored");
      }
      if (user.contains("takes back")) takeBack(1);
      if (user.endsWith("back and moves")) game.userPlays(9, 9);
      if (user.endsWith("stops the game")) {
        SwingUtilities.invokeAndWait(() -> Lizzie.frame.stopAiPlayingAndPolicy());
      }
      if (user.endsWith("begins again")) game.startsAgain(0, true, false);
      if (user.endsWith("fails")) {
        Files.writeString(
            GameGtpFixture.commands(game.directory, name),
            "boardsize\nclear_board\nkata-genmove_analyze\nkomi\nlist_commands\nname\nplay\nversion");
      }
      assertEquals(isLate, front.isLifecycleFree());
      if (user.endsWith("dies")) processOf(front).destroyForcibly();
      Files.delete(hold);
      if (user.endsWith("fails") || user.endsWith("dies")) {
        awaitCondition(
            () -> !front.isCurrentLiveEngineIncarnation(process) && front.isLifecycleFree(),
            () -> "still runs, " + game,
            15);
        assertEquals(0, game.timesAsked(name));
        Files.deleteIfExists(GameGtpFixture.commands(game.directory, name));
        if (!front.isStarted()) game.change(game.pair.manager::reStartEngine);
      }
      game.awaitNoEngineGame();
      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
      if (user.equals("moves afterwards")) game.userPlays(9, 9);

      game.awaitAsked(name, asked);
      if (asked == 1) theEnginesAnswer(game, beside, 1);
      else {
        game.awaitEverywhere(user.contains("stops") ? "{K10=B}" : "{}");
        assertEquals(0, game.timesAsked(name));
        assertFalse(front.isThinking);
      }
      if (process == front.currentEngineIncarnation()) {
        assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
      }
    }
  }

  /**
   * The engine in front was not in the engine game. The one beside it was, and still gets its own
   * parameters back when the game with the user begins.
   */
  @ParameterizedTest
  @ValueSource(strings = {"moves", "moves while the board is sent", "moves afterwards"})
  void anEngineThatWasNotInTheEngineGameIsAskedForItsFirstMove(
      String user, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      String player = Lizzie.leelaz.oriEnginename;
      game.pair.choose("B", true);
      game.pair.choose(player, false);
      Leelaz front = Lizzie.leelaz;
      Leelaz restored = Lizzie.leelaz2;
      Path hold = holdsTheParameters(game, fails, restored);
      game.startsAgain(0, true, false);
      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      assertFalse(restored.isLifecycleFree());
      assertTrue(front.isLifecycleFree());
      Path confirmation = GameGtpFixture.hold(game.directory, "B");
      if (user.endsWith("is sent")) {
        int boards = game.told("B", "clear_board").size();
        Files.writeString(confirmation, "name");
        Files.delete(hold);
        awaitCondition(
            () -> game.told("B", "clear_board").size() > boards
                && game.lastTold(front).equals("name"),
            game::toString,
            15);
      }
      if (user.endsWith("afterwards")) {
        Files.delete(hold);
        awaitCondition(
            () -> restored.isLifecycleFree() && !Lizzie.board.isEngineAlignmentPending(),
            game::toString,
            15);
      }
      game.userPlays(9, 9);
      Files.deleteIfExists(hold);
      Files.deleteIfExists(confirmation);

      game.awaitNoEngineGame();
      game.awaitAsked("B", 1);
      theEnginesAnswer(game, player, 1);
      assertEquals("{K10=B, R4=W}", PairGame.shown());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** The user has moved, and pauses the game before the engine can be asked. */
  @ParameterizedTest
  @CsvSource({
    "the parameters are restored, goes on afterwards, 1",
    "the parameters are restored, goes on before, 1",
    "the board is sent, goes on afterwards, 1", "the board is sent, goes on before, 1",
    "the board is sent, takes back and goes on, 0"
  })
  void theEngineIsNotAskedWhileTheGameIsPaused(
      String when, String user, int asked, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      String name = front.oriEnginename;
      game.startsAgain(0, true, false);
      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      game.awaitEverywhere("{}");
      Path hold = holdsTheParameters(game, fails);
      if (when.equals("the board is sent")) {
        Files.writeString(hold, "name");
        awaitCondition(
            () -> front.isLifecycleFree() && game.lastTold(front).equals("name"),
            game::toString,
            15);
      }
      game.userPlays(9, 9);
      game.presses("pauseGame");
      assertTrue(Leelaz.isGamePaused);
      if (user.equals("goes on before")) game.presses("pauseGame");
      Files.delete(hold);
      game.awaitNoEngineGame();
      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
      if (!user.equals("goes on before")) {
        game.awaitEverywhere("{K10=B}");
        Thread.sleep(300L);
        assertEquals(0, game.timesAsked(name), "asked during the pause");
        assertFalse(front.isThinking);
        if (user.startsWith("takes back")) takeBack(1);
        game.presses("pauseGame");
      }
      assertFalse(Leelaz.isGamePaused);

      game.awaitAsked(name, asked);
      if (asked == 1) theEnginesAnswer(game, "none", 1);
      else {
        game.awaitEverywhere("{}");
        Thread.sleep(300L);
        assertEquals(0, game.timesAsked(name));
      }
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** The engine that takes over knows nothing of the pause, which is the game's. */
  @Test
  void aPausedGameStaysPausedWithAnotherEngine(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      String name = Lizzie.leelaz.oriEnginename;
      game.startsAgain(0, true, false);
      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      game.awaitEverywhere("{}");
      Path hold = holdsTheParameters(game, fails);
      game.userPlays(9, 9);
      game.presses("pauseGame");
      Files.delete(hold);
      game.awaitNoEngineGame();
      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);

      game.pair.choose("B", true);
      game.awaitEverywhere("{K10=B}");
      Thread.sleep(300L);
      assertEquals(0, game.timesAsked(name));
      assertEquals(0, game.timesAsked("B"), "asked during the pause");
      assertTrue(Leelaz.isGamePaused);
      game.presses("pauseGame");
      assertFalse(Leelaz.isGamePaused);
      theEnginesAnswer(game, "none", 1);
      assertEquals(0, game.timesAsked(name));
    }
  }

  /** Some controls end a game without the steps that otherwise go with it. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void thePauseOfAGameThatHasEndedIsNotOneOfTheNext(
      boolean paused, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      game.startsAgain(0, true, false);
      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      game.awaitEverywhere("{}");
      if (paused) game.presses("pauseGame");
      assertEquals(paused, Leelaz.isGamePaused);
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Lizzie.leelaz.isThinking = false;
            Lizzie.frame.continueAiPlaying(true, true, true, false);
          });
      theEnginesAnswer(game, "none", 1);
      assertEquals("{R4=B}", PairGame.shown());
      assertFalse(Leelaz.isGamePaused);
    }
  }

  /** The engine has the first move, but does not have its own parameters back yet. */
  @ParameterizedTest
  @ValueSource(strings = {"goes on afterwards", "goes on before"})
  void aGameThatIsPausedBeforeItBeginsWaitsForTheUser(
      String user, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      String name = front.oriEnginename;
      Path hold = holdsTheParameters(game, fails);
      game.startsAgain(0, false, false);
      game.presses("pauseGame");
      assertTrue(Leelaz.isGamePaused);
      if (user.equals("goes on before")) game.presses("pauseGame");
      Files.delete(hold);
      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      if (user.equals("goes on afterwards")) {
        Thread.sleep(300L);
        assertEquals(0, game.timesAsked(name), "asked during the pause");
        assertTrue(Leelaz.isGamePaused);
        assertFalse(front.isThinking);
        game.presses("pauseGame");
      }
      game.awaitAsked(name, 1);
      theEnginesAnswer(game, "none", 1);
      assertEquals("{R4=B}", PairGame.shown());
    }
  }

  /** The app ends an engine that does not take its parameters back, and may start it again. */
  @ParameterizedTest
  @ValueSource(strings = {"stays away", "is started again"})
  void aGameDoesNotWaitForAnEngineThatHasEndedForGood(
      String engine, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      String name = front.oriEnginename;
      Path hold = holdsTheParameters(game, fails);
      game.startsAgain(0, false, false);
      Path commands = GameGtpFixture.commands(game.directory, name);
      Files.writeString(
          commands,
          "boardsize\nclear_board\nkata-genmove_analyze\nkomi\nlist_commands\nname\nplay\nversion");
      if (engine.equals("stays away")) {
        Files.delete(hold);
        awaitCondition(
            () -> !Lizzie.frame.isHumanGameStartPending(), () -> "still waits, " + game, 15);
        SwingUtilities.invokeAndWait(() -> {});
        assertTrue(Lizzie.frame.allowPlaceStone);
        assertFalse(Lizzie.frame.isPlayingAgainstLeelaz);
        assertEquals(1, ((PairGameFrame) Lizzie.frame).gamesNotStarted);
        assertEquals(0, game.timesAsked(name));
        return;
      }
      AtomicReference<Leelaz.AutomaticRestartAttempt> attempt = new AtomicReference<>();
      // As in a recovery, the restart owns the engine before the game looks at it again.
      SwingUtilities.invokeAndWait(
          () -> {
            try {
              Files.delete(hold);
              awaitCondition(
                  () -> !front.isStarted() && front.isLifecycleFree(), game::toString, 15);
              attempt.set(front.beginAutomaticEngineRestartAttempt());
            } catch (Exception failure) {
              throw new AssertionError(failure);
            }
          });
      assertNotNull(attempt.get());
      // The game looks again several times.
      Thread.sleep(400L);
      assertTrue(Lizzie.frame.isHumanGameStartPending());
      Files.delete(commands);
      attempt.get().restartClosedEngine();
      game.awaitAsked(name, 1);
      theEnginesAnswer(game, "none", 1);
      assertEquals("{R4=B}", PairGame.shown());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).gamesNotStarted);
    }
  }

  /**
   * The engine game has ended and is not saved. Its button to save it stays, but the one that stops
   * a game now means the game with the user.
   */
  @Test
  void theGameWithTheUserIsStoppedWhileTheParametersAreRestored(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      game.startsAgain(0, true, false);
      awaitCondition(() -> Lizzie.frame.allowPlaceStone, () -> "not begun, " + game, 15);
      game.awaitEverywhere("{}");
      Path hold = GameGtpFixture.hold(game.directory, front.oriEnginename);
      Files.writeString(hold, "kata-set-params");
      fails.set(false);
      game.presses("pauseGame");
      assertFalse(Leelaz.isGamePaused);
      awaitCondition(
          () -> game.lastTold(front).startsWith("kata-set-params"), game::toString, 15);
      assertFalse(front.isLifecycleFree());
      game.userPlays(9, 9);
      game.presses("stopGame");
      assertFalse(Lizzie.frame.isPlayingAgainstLeelaz);
      Files.delete(hold);

      game.awaitNoEngineGame();
      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
      game.awaitEverywhere("{K10=B}");
      Thread.sleep(300L);
      assertEquals(0, game.timesAsked(front.oriEnginename));
      assertFalse(front.isThinking);
    }
  }

  @Test
  void theButtonsMeanAnEngineGameThatIsPlayed(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      game.startsAnEngineGame(false);
      game.enginesPlay(List.of("C17", "Q16"), 0, () -> null);
      game.presses("pauseGame");
      awaitCondition(() -> Lizzie.engineGame.current().paused(), game::toString, 15);
      assertFalse(Leelaz.isGamePaused);
      game.presses("stopGame");
      game.awaitNoEngineGame();
    }
  }

  /** Nobody waits for a move of an engine any more. */
  @Test
  void aGameThatIsStoppedWhileTheParametersAreRestoredDoesNotBegin(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      Leelaz front = Lizzie.leelaz;
      Path hold = holdsTheParameters(game, fails);
      game.startsAgain(0, false, false);
      Thread.sleep(1200L);
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.stopAiPlayingAndPolicy());
      Files.delete(hold);
      game.awaitNoEngineGame();
      game.awaitEverywhere("{}");
      // As long as a game takes to begin.
      Thread.sleep(1500L);
      assertEquals(0, game.timesAsked(front.oriEnginename));
      assertFalse(Lizzie.frame.isHumanGameStartPending());
      assertTrue(Lizzie.frame.allowPlaceStone);
    }
  }

  /** Both think, as they are asked together, and choose the same move. No second request comes. */
  private static void theEnginesAnswer(PairGame game, String beside, int times) throws Exception {
    if (!beside.equals("none")) {
      game.awaitAsked(beside, times);
      game.replies(beside, "R4");
    }
    game.replies(Lizzie.leelaz.oriEnginename, "R4");
    awaitCondition(() -> PairGame.shown().contains("R4="), game::toString, 15);
    game.awaitEverywhere(PairGame.shown());
    Thread.sleep(300L);
    assertEquals(times, game.timesAsked(Lizzie.leelaz.oriEnginename));
    if (!beside.equals("none")) assertEquals(times, game.timesAsked(beside));
  }

  /**
   * The engine is slow to take the board that it is sent, and the user goes on in the meantime. It
   * is asked for a move once, when it has the present board, and not for one that nobody waits for.
   */
  @ParameterizedTest
  @CsvSource({
    "opens a record, continues later, none, 1", "opens a record, continues, none, 1",
    "opens a record, continues and moves, none, 1", "opens a record, begins, none, 1",
    "opens a record, begins and moves, none, 1", "opens a record, begins twice, none, 1",
    "opens a record, begins with a handicap, none, 1", "sends it, continues, none, 1",
    "sends it, continues and moves, none, 1", "sends it, begins and moves, none, 1",
    "opens a record, continues, B, 1", "opens a record, continues and moves, B, 1",
    "opens a record, begins and moves, B, 1", "opens a record, continues and stops, none, 0",
    "opens a record, continues and moves and takes back, none, 0",
    "opens a record, continues and changes the engine, none, 1",
    "opens a record, continues and moves and the engine dies, none, 1",
    "opens a record, continues and moves and the engine is started by itself, none, 1"
  })
  void anEngineIsAskedForTheMoveOfAGameOnceItHasTheBoard(
      String before, String user, String beside, int asked,
      @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", beside.equals("none") ? null : beside)) {
      Lizzie.config.autoQuickAnalyzeOnLoad = false;
      Lizzie.config.genmoveGameNoTime = true;
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      Leelaz front = Lizzie.leelaz;
      Path hold = GameGtpFixture.hold(game.directory, "A");
      boolean isRecord = before.startsWith("opens");
      if (!isRecord) {
        theUser(game, "opens a record");
        awaitTheBoardEverywhere(game, false);
      }
      Files.writeString(hold, isRecord ? "loadsgf" : "clear_board");
      if (isRecord) theUser(game, "opens a record");
      else SwingUtilities.invokeAndWait(() -> Lizzie.board.resendMoveToEngine(front, false));
      awaitCondition(
          () -> game.lastTold(front).startsWith(isRecord ? "loadsgf" : "clear_board"),
          game::toString,
          15);
      if (user.endsWith("later")) {
        Files.delete(hold);
        awaitTheBoardEverywhere(game, false);
      }

      boolean moves = user.contains("moves");
      if (user.startsWith("begins")) {
        boolean handicap = user.endsWith("handicap");
        game.startsAgain(handicap ? 2 : 0, moves || handicap, false);
        if (user.endsWith("twice")) game.startsAgain(0, false, false);
        // The first second of a new game.
        if (handicap) Thread.sleep(1300L);
        else {
          awaitCondition(() -> !Lizzie.frame.isHumanGameStartPending(), game::toString, 15);
        }
      } else {
        SwingUtilities.invokeAndWait(
            () -> Lizzie.frame.continueAiPlaying(true, !moves, true, false));
      }
      if (moves) game.userPlays(2, 2);
      if (!user.endsWith("later")) assertFalse(front.isThinking, "asked without the board");
      if (user.endsWith("takes back")) takeBack(1);
      if (user.endsWith("stops")) {
        SwingUtilities.invokeAndWait(() -> Lizzie.frame.stopAiPlayingAndPolicy());
      }
      if (user.endsWith("dies")) {
        processOf(front).destroyForcibly();
        // It counts as started until its reader has cleaned up, and a restart is not needed then.
        awaitCondition(
            () -> !front.isStarted() && front.isLifecycleFree(), game::toString, 15);
        game.change(game.pair.manager::reStartEngine);
      }
      if (user.endsWith("by itself")) {
        readySince(front, 60);
        endsByItself(front);
        isStartedAgain(game, front);
      }
      if (user.endsWith("the engine")) {
        game.change(() -> change(game.pair.manager, "switch the primary"));
      }
      Files.deleteIfExists(hold);

      if (asked == 0) {
        awaitTheBoardEverywhere(game, false);
        game.awaitEverywhere("{K10=B, L11=W}");
        Thread.sleep(500L);
        assertEquals(0, game.timesAsked("A"));
        assertFalse(front.isThinking);
        return;
      }
      String name = user.endsWith("the engine") ? "C" : "A";
      game.awaitAsked(name, 1);
      if (user.endsWith("handicap")) awaitCondition(() -> !PairGame.shown().equals("{}"));
      for (String each : beside.equals("none") ? List.of(name) : List.of(name, beside)) {
        game.awaitAsked(each, 1);
        assertEquals(PairGame.shown(), game.known(each), each + " chooses for another board");
      }
      theEnginesAnswer(game, beside, 1);
      if (name.equals("C")) assertEquals(0, game.timesAsked("A"));
      assertEquals(
          user.startsWith("continues"), PairGame.shown().contains("K10=B, L11=W"), game::toString);
      assertEquals(moves, PairGame.shown().contains("C17=B"), game::toString);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /**
   * The engine confirms the board while the action that continues the game still holds the engine.
   * Such an action does not ask at its end, unlike a change of the engines.
   */
  @ParameterizedTest
  @CsvSource({
    "sends it, none, false", "sends it, B, false", "sends it, none, true",
    "opens a record, none, false"
  })
  void theActionThatContinuesAGameDoesNotLoseTheRequest(
      String before, String beside, boolean refused,
      @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", beside.equals("none") ? null : beside)) {
      Lizzie.config.autoQuickAnalyzeOnLoad = false;
      Lizzie.config.genmoveGameNoTime = true;
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      Leelaz front = Lizzie.leelaz;
      Path hold = GameGtpFixture.hold(game.directory, "A");
      boolean isRecord = before.startsWith("opens");
      if (!isRecord) {
        theUser(game, "opens a record");
        awaitTheBoardEverywhere(game, false);
      }
      Files.writeString(hold, isRecord ? "loadsgf" : "clear_board");
      if (isRecord) theUser(game, "opens a record");
      else SwingUtilities.invokeAndWait(() -> Lizzie.board.resendMoveToEngine(front, false));
      awaitCondition(
          () -> game.lastTold(front).startsWith(isRecord ? "loadsgf" : "clear_board"),
          game::toString,
          15);
      if (refused) Files.createFile(GameGtpFixture.refusal(game.directory, "A"));

      AtomicBoolean restored = new AtomicBoolean();
      AtomicBoolean restoredMeanwhile = new AtomicBoolean();
      ((PairGameFrame) Lizzie.frame).atNextTitle =
          () -> {
            assertFalse(front.isLifecycleFree());
            assertFalse(front.isThinking, "asked without the board");
            assertTrue(front.runAfterRestores(() -> restored.set(true)));
            try {
              Files.delete(hold);
              awaitCondition(restored::get, game::toString, 15);
            } catch (IOException | InterruptedException failure) {
              throw new AssertionError(failure);
            }
            restoredMeanwhile.set(!front.isLifecycleFree());
          };
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.continueAiPlaying(true, true, true, false));
      assertTrue(restoredMeanwhile.get());
      assertTrue(front.isLifecycleFree());

      game.awaitAsked("A", 1);
      if (refused) {
        Thread.sleep(500L);
        assertEquals(1, game.timesAsked("A"));
        return;
      }
      assertEquals("{K10=B, L11=W}", game.known("A"));
      theEnginesAnswer(game, beside, 1);
      assertEquals("{K10=B, L11=W, R4=B}", PairGame.shown());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** The user has no name for the training yet. The engine gets the board while the app says so. */
  @Test
  void aTrainingThatDoesNotStartDoesNotLoseTheRequest(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Lizzie.config.contributeUserName = "";
      Lizzie.config.autoQuickAnalyzeOnLoad = false;
      Lizzie.config.genmoveGameNoTime = true;
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      Leelaz front = Lizzie.leelaz;
      theUser(game, "opens a record");
      awaitTheBoardEverywhere(game, false);
      Path hold = GameGtpFixture.hold(game.directory, "A");
      Files.writeString(hold, "clear_board");
      SwingUtilities.invokeAndWait(() -> Lizzie.board.resendMoveToEngine(front, false));
      awaitCondition(
          () -> game.lastTold(front).startsWith("clear_board"), game::toString, 15);
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.continueAiPlaying(true, true, true, false));
      assertFalse(front.isThinking, "asked without the board");

      AtomicBoolean restored = new AtomicBoolean();
      ((PairGameFrame) Lizzie.frame).atContributeSettings =
          () -> {
            assertTrue(front.runAfterRestores(() -> restored.set(true)));
            try {
              Files.delete(hold);
              awaitCondition(restored::get, game::toString, 15);
            } catch (IOException | InterruptedException failure) {
              throw new AssertionError(failure);
            }
            assertFalse(front.isLifecycleFree());
          };
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.startContributeEngine());
      assertTrue(restored.get());
      game.awaitAsked("A", 1);
      assertEquals("{K10=B, L11=W}", game.known("A"));
      theEnginesAnswer(game, "none", 1);
    }
  }

  /** The rest of a record that the engine is still told does not end up on the board after it. */
  @ParameterizedTest
  @CsvSource({
    "clears it, none", "clears it twice, none", "clears it, B", "opens a record, none",
    "resizes it, none", "reads it again, none", "begins in the size of the engine, none",
    "begins in the size of the engine, B"
  })
  void aBoardIsNotFollowedByTheRestOfAnEarlierRecord(
      String user, String beside, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    int width = Board.boardWidth;
    int height = Board.boardHeight;
    try (PairGame game = new PairGame(root, "KataGo", beside.equals("none") ? null : beside)) {
      Lizzie.config.autoQuickAnalyzeOnLoad = false;
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Lizzie.leelaz.ponder();
          });
      Leelaz front = Lizzie.leelaz;
      Path hold = GameGtpFixture.hold(game.directory, "A");
      Files.writeString(hold, "loadsgf");
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.config.loadSgfLast = true;
            featurecat.lizzie.rules.SGFParser.loadFromString("(;SZ[19]KM[7.5];B[cc];W[dd];B[pp])");
          });
      awaitCondition(() -> game.lastTold(front).startsWith("loadsgf"), game::toString, 15);
      boolean begins = user.startsWith("begins");
      if (begins) {
        front.oriWidth = front.oriHeight = 13;
        game.startsAgain(0, false, false, true);
      } else theUser(game, user);
      Files.delete(hold);

      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
      game.awaitEverywhere(user.startsWith("opens") ? "{K10=B, L11=W}" : "{}");
      if (begins) {
        for (String each : beside.equals("none") ? List.of("A") : List.of("A", beside)) {
          game.awaitAsked(each, 1);
        }
      } else if (!user.startsWith("opens")) {
        awaitCondition(() -> game.lastTold(front).contains("analyze"), game::toString, 15);
      }
      if (begins || user.startsWith("resizes")) {
        // To load a record gives the engine the size of that one.
        List<String> told = game.told("A", "");
        int last = told.size() - 1;
        while (!told.get(last).startsWith("loadsgf")) last--;
        assertTrue(told.subList(last, told.size()).contains("boardsize 13"), told::toString);
      }
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    } finally {
      Board.boardWidth = width;
      Board.boardHeight = height;
      Zobrist.init();
    }
  }

  /**
   * Nobody brings the engine such a record, so the request must not wait for it for ever. This is
   * only about the request: the engine still lacks the stones of the record and chooses a move for
   * the board that it had before, which is wrong and has always been so.
   */
  @ParameterizedTest
  @ValueSource(strings = {"continues", "continues after a change of the board that failed"})
  void aRecordWithRefusedRulesDoesNotHoldBackTheRequest(
      String user, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Lizzie.config.autoQuickAnalyzeOnLoad = false;
      Lizzie.config.genmoveGameNoTime = true;
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      PairGameFrame frame = (PairGameFrame) Lizzie.frame;
      frame.acceptsRules = false;
      theUser(game, "opens a record with unknown rules");
      awaitCondition(() -> frame.rulesQuestions == 1, game::toString, 15);
      SwingUtilities.invokeAndWait(() -> {});
      assertTrue(Lizzie.board.isEngineAlignmentPending());
      assertFalse(Lizzie.board.isOnItsWay());
      if (user.endsWith("failed")) {
        Board.ClearStateSnapshot shown = Lizzie.board.captureClearState();
        SwingUtilities.invokeAndWait(
            () -> {
              Lizzie.board.clear(false);
              Lizzie.board.requireEngineAlignment();
              Lizzie.board.leaveEngineAlignment();
              Lizzie.board.restoreClearState(shown);
            });
      }
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.continueAiPlaying(true, true, true, false));
      game.awaitAsked("A", 1);
    }
  }

  /** The engine has no stones of the record, so it is not asked about the move of the user. */
  @Test
  void aPausedGameThatGoesOnDoesNotAskAnEngineThatLacksTheRecord(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Lizzie.config.autoQuickAnalyzeOnLoad = false;
      Lizzie.config.genmoveGameNoTime = true;
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      PairGameFrame frame = (PairGameFrame) Lizzie.frame;
      frame.acceptsRules = false;
      theUser(game, "opens a record with unknown rules");
      awaitCondition(() -> frame.rulesQuestions == 1, game::toString, 15);
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.continueAiPlaying(true, false, true, false));
      game.userPlays(2, 2);
      game.presses("pauseGame");
      assertTrue(Leelaz.isGamePaused);
      game.presses("pauseGame");
      assertFalse(Leelaz.isGamePaused);
      Thread.sleep(500L);
      assertEquals(0, game.timesAsked("A"));
      assertFalse(Lizzie.leelaz.isThinking);
    }
  }

  /** The next game begins before the engines of the last one have their own parameters back. */
  @Test
  void theNextEngineGameKeepsItsBoardWhenTheParametersAreRestored(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AtomicBoolean fails = new AtomicBoolean(true);
      playsAGameThatIsNotSaved(game, fails);
      BoardHistoryList last = Lizzie.board.getHistory();
      AtomicReference<Object> accepted = new AtomicReference<>();
      Lizzie.engineGame.replaceChromeForTest(
          transition -> {
            if (transition.kind()
                == featurecat.lizzie.enginegame.EngineGameChromeTransition.Kind.BATCH_ENDED) {
              accepted.set(game.accepts(false, start -> {}));
            }
          });
      Path hold = holdsTheParameters(game, fails);
      assertInstanceOf(featurecat.lizzie.enginegame.Acceptance.Accepted.class, accepted.get());
      awaitCondition(() -> Lizzie.board.getHistory() != last, game::toString, 15);
      assertFalse(Lizzie.board.isEngineAlignmentPending());
      Files.delete(hold);
      awaitCondition(() -> Lizzie.engineGame.current().playing(), game::toString, 15);
      int boards = game.told("A", "clear_board").size() + game.told("C", "clear_board").size();
      game.enginesPlay(List.of("C3", "Q3"), 0, () -> null);
      awaitCondition(() -> PairGame.shown().equals("{C3=B, Q3=W}"), game::toString, 15);
      assertFalse(Lizzie.board.isEngineAlignmentPending());
      assertEquals(
          boards, game.told("A", "clear_board").size() + game.told("C", "clear_board").size());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** Whatever brings the engines another board ends that. The next step is an undo again. */
  @ParameterizedTest
  @ValueSource(strings = {"opens a record", "begins an engine game", "restarts the engine"})
  void theMarkOfAnEndedGameDoesNotOutliveIt(
      String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      game.startsAnEngineGame(false);
      game.enginesPlay(List.of("C17", "Q16", "D16", "pass", "pass"), 0, () -> null);
      game.awaitNoEngineGame();
      game.awaitEverywhere(PairGame.shown());
      // The next game may begin while the last one still gives the engine its own parameters back.
      awaitCondition(
          () ->
              (action.equals("begins an engine game")
                      || !EngineManager.occupiesEngineGameAdmission())
                  && !Lizzie.board.isEngineAlignmentPending(),
          game::toString,
          15);
      Lizzie.board.engineLacksTheBoard(Lizzie.board.getHistory(), null);

      if (action.equals("begins an engine game")) {
        game.startsAnEngineGame(true);
        awaitCondition(() -> Lizzie.engineGame.current().playing(), game::toString, 15);
        assertFalse(Lizzie.board.isEngineAlignmentPending());
        game.enginesPlay(List.of("C3", "Q3", "pass", "pass"), 0, () -> null);
        game.awaitNoEngineGame();
      } else if (action.equals("restarts the engine")) {
        Leelaz engine = Lizzie.leelaz;
        awaitCondition(engine::isLifecycleFree, game::toString, 15);
        Object process = engine.currentEngineIncarnation();
        game.change(game.pair.manager::reStartEngine);
        awaitCondition(
            () -> engine.isLoaded() && !engine.isCurrentLiveEngineIncarnation(process),
            () -> "not restarted, " + game,
            15);
      } else theUser(game, action);

      awaitCondition(
          () -> !Lizzie.board.isEngineAlignmentPending(), () -> "the mark stays, " + game, 15);
      game.userPlays(1, 9);
      game.userPlays(17, 9);
      game.awaitEverywhere(PairGame.shown());
      String front = Lizzie.leelaz.oriEnginename;
      int undone = game.told(front, "undo").size();
      takeBack(1);
      game.awaitEverywhere(PairGame.shown());
      // With the mark, a step sends the whole board and no undo.
      awaitCondition(
          () -> game.told(front, "undo").size() > undone, () -> "no undo, " + game, 15);
    }
  }

  /** Each step sends the board in place of the step before, which is no failure to tell of. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void stepsThatDoNotWaitForTheEngineAreNoFailure(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    List<String> played = List.of("C17", "Q16", "D16", "R5", "E3", "K10", "pass", "pass");
    try (PairGame game = new PairGame(root, program, null)) {
      game.startsAnEngineGame(false);
      game.enginesPlay(played, 0, () -> null);
      game.awaitNoEngineGame();
      game.awaitEverywhere(PairGame.stones(played, played.size()));
      Path hold = Files.createFile(GameGtpFixture.hold(game.directory, "C"));
      int[] confirmations = {game.told("C", "name").size()};
      Files.createFile(GameGtpFixture.goOn(game.directory, "C"));
      Lizzie.board.engineLacksTheBoard(Lizzie.board.getHistory(), null);
      Lizzie.board.sendEndedEngineGame(Lizzie.board.getHistory());
      for (int i = 0; i < 6; i++) {
        // The engine is asked whether it has the board of the step before.
        awaitCondition(
            () -> game.told("C", "name").size() > confirmations[0], game::toString, 15);
        confirmations[0] = game.told("C", "name").size();
        takeBack(1);
        Files.createFile(GameGtpFixture.goOn(game.directory, "C"));
      }
      Files.delete(hold);
      game.awaitEverywhere(PairGame.stones(played, 2));
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** The engine gets the board, but analyses it only once the user asks for that. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void anEndedEngineGameIsNotAnalysedUntilTheUserGoesOn(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    List<String> played = List.of("C17", "Q16", "D16", "R5", "pass", "pass");
    try (PairGame game = new PairGame(root, program, null)) {
      game.startsAnEngineGame(false);
      game.enginesPlay(played, 0, () -> null);
      game.awaitNoEngineGame();
      String last = "play W pass";
      // KataGo gets the board again if it had it before it got its own parameters back.
      awaitCondition(
          () ->
              !EngineManager.occupiesEngineGameAdmission()
                  && !game.told("C", last).isEmpty()
                  && !Lizzie.board.isEngineAlignmentPending(),
          game::toString,
          15);
      List<String> told = game.told("C", "");
      assertEquals(
          List.of(),
          told.subList(told.indexOf(last), told.size()).stream()
              .filter(command -> command.contains("analyze"))
              .toList());
      takeBack(3);
      game.awaitEverywhere(PairGame.stones(played, 3));
      awaitCondition(
          () -> game.told("C", "").get(game.told("C", "").size() - 1).contains("analyze"),
          game::toString,
          15);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** The next game of a match brings its own board, which nothing of the last one may follow. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void theNextEngineGameBeginsRightAfterTheLastPass(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    List<String> played = List.of("C17", "Q16", "D16", "pass", "pass");
    try (PairGame game = new PairGame(root, program, null)) {
      game.pair.manager.saveWriter = (path, text, sgf) -> {};
      game.startsAnEngineGame(false, start -> start.batch(true).batchLimit(2));
      game.enginesPlay(played, 0, () -> null);
      awaitCondition(
          () -> game.isEngineGameOn() && Lizzie.board.getHistory().getMoveNumber() == 0,
          game::toString,
          15);
      List<String> next = List.of("E3", "R5", "pass", "pass");
      game.enginesPlay(next, 0, () -> null);
      game.awaitNoEngineGame();
      assertEquals(List.of(), game.failedStarts);
      for (String engine : List.of("A", "C")) {
        assertEquals(1, game.told(engine, "play B C17").size(), engine);
      }
      game.isTakenBack(next, next.size());
    }
  }

  /** A game ends at its start when an engine refuses a command, so none may get one it lacks. */
  @ParameterizedTest
  @CsvSource({"genmove, false", "genmove, true", "lz-analyze, false", "lz-analyze, true"})
  void anEngineGameStartsWhetherOrNotTheEnginesKnowHowToClearTheirCache(
      String search, boolean known, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    List<String> listed = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
    listed.add("lz-analyze");
    if (known) listed.add("clear_cache");
    Path engines = Files.createDirectories(root.resolve("engines"));
    for (String engine : List.of("A", "C")) {
      Files.write(GameGtpFixture.commands(engines, engine), listed);
    }
    try (PairGame game = new PairGame(root, "Gnugo", null)) {
      game.startsAnEngineGame(search.equals("genmove"));
      awaitCondition(
          () -> !game.told("A", search).isEmpty() || !game.failedStarts.isEmpty(),
          () -> "Black was not asked, " + Lizzie.engineGame.current() + ", " + game,
          15);
      assertEquals(List.of(), game.failedStarts);
      // Black is asked for its move last, and reads nothing more until it has one.
      assertEquals(known ? 1 : 0, game.told("A", "clear_cache").size());
      assertEquals(known ? 1 : 0, game.toldBeforeNow("C", "clear_cache"));
    }
  }

  @Test
  void anEngineGameStartsWithTheCommandsOfItsEntries(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "Gnugo", null)) {
      setCommandsOfTheEntry(game.created.get("C"));
      game.startsAnEngineGame(true);
      awaitCondition(
          () -> game.timesAsked("A") > 0 || !game.failedStarts.isEmpty(),
          () -> "Black was not asked, " + Lizzie.engineGame.current() + ", " + game,
          15);
      assertEquals(List.of(), game.failedStarts);
      String told = startAndBoard(game.told("C", ""));
      assertEquals(COMMANDS_OF_THE_START_AND_BOARD.formatted(19), told);
    }
  }

  /** Each engine of a pair gets the command once if it knows it, whatever the other one knows. */
  @ParameterizedTest
  @CsvSource({"true, true", "true, false", "false, true", "false, false"})
  void refreshingTheMoveClearsTheCacheOfEachEngineThatKnowsHow(
      boolean primaryKnows, boolean secondaryKnows, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    Map<String, Boolean> knows = Map.of("A", primaryKnows, "B", secondaryKnows);
    Path engines = Files.createDirectories(root.resolve("engines"));
    for (String engine : knows.keySet()) {
      List<String> listed = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
      if (knows.get(engine)) listed.add("clear_cache");
      Files.write(GameGtpFixture.commands(engines, engine), listed);
    }
    try (PairGame game = new PairGame(root, "Gnugo", "B")) {
      game.awaitEverywhere("{}");
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.refreshCurrentMove());
      for (String engine : List.of("B", "A")) {
        assertEquals(knows.get(engine) ? 1 : 0, game.toldBeforeNow(engine, "clear_cache"), engine);
      }
    }
  }

  /** Stones placed before the first move are a game too, although it has only one node. */
  @ParameterizedTest
  @ValueSource(strings = {"none", "moves", "stones placed"})
  void theSuccessorOfAPairsPrimaryTakesItsBoardSizeOnlyWithoutAGame(
      String held, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean game = !held.equals("none");
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      if (held.equals("stones placed")) {
        pair.state.board.setHistory(historyWithStone(3, 3, 6.5));
      } else if (!held.equals("moves")) {
        pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      }
      BoardHistoryList before = pair.state.board.getHistory();
      EngineData next = pair.entry("next");
      next.width = next.height = 13;
      pair.save(next, pair.entry("S"));
      pair.awaitPair("next", "S");
      assertEquals(game, before == pair.state.board.getHistory());
      int size = game ? 19 : 13;
      assertEquals(game ? 0 : 1, pair.state.board.clearCount);
      assertEquals(size, Board.boardWidth);
      assertEquals(size, Lizzie.leelaz.width);
      assertEquals(size, Lizzie.leelaz2.width);
    }
  }

  /** The engines take a while to stop, and a game can be opened meanwhile. */
  @ParameterizedTest
  @CsvSource({"19, 13", "9, 13", "9, 19"})
  void aGameLoadedWhileThePairStopsStays(
      int gameSize, int engineSize, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      BoardData start = BoardData.empty(gameSize, gameSize);
      start.stones[0] = Stone.BLACK;
      BoardHistoryList loaded = new BoardHistoryList(start);
      pair.state.previousForegroundEngine.onForceQuit = () -> pair.state.board.setHistory(loaded);
      EngineData next = pair.entry("next");
      next.width = next.height = engineSize;
      pair.save(next, pair.entry("S"));
      pair.awaitPair("next", "S");
      assertSame(loaded, pair.state.board.getHistory());
      assertEquals(gameSize, Board.boardWidth);
      assertEquals(gameSize, Lizzie.leelaz.width);
      assertEquals(gameSize, Lizzie.leelaz2.width);
    }
  }

  /** Saving a change to the entry in use builds its engine again. The game is the same one. */
  @ParameterizedTest
  @CsvSource({
    "pair, 9, 19, game", "single, 9, 19, game", "pair, 19, 13, game", "single, 19, 13, game",
    "pair, 9, 19, loaded", "single, 9, 19, loaded", "pair, 9, 19, empty", "single, 9, 19, empty",
    "pair, 19, 13, empty", "single, 19, 13, empty"
  })
  void theEditedPrimaryTakesItsBoardSizeOnlyWithoutAGame(
      String mode,
      int boardSize,
      int engineSize,
      String held,
      @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    boolean paired = mode.equals("pair");
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      if (!paired) {
        pair.manager.killThisEngines2();
        Lizzie.leelaz2 = null;
        Lizzie.config.extraMode = ExtraMode.Normal;
      }
      BoardData start = BoardData.empty(boardSize, boardSize);
      if (!held.equals("empty")) start.stones[0] = Stone.BLACK;
      BoardHistoryList game = new BoardHistoryList(start);
      pair.state.board.setHistory(game);
      if (held.equals("loaded")) {
        pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
        pair.state.previousForegroundEngine.onForceQuit = () -> pair.state.board.setHistory(game);
      }
      EngineData edited = pair.entry("P");
      edited.width = edited.height = engineSize;
      edited.commands = edited.commands.replace(" -cp ", " -Dedited=true -cp ");
      pair.save(edited, pair.entry("S"));
      pair.awaitPair("P", paired ? "S" : null);
      assertNotSame(pair.state.previousForegroundEngine, Lizzie.leelaz);
      int size = held.equals("empty") ? engineSize : boardSize;
      assertEquals(!held.equals("empty"), game == pair.state.board.getHistory());
      assertEquals(size, Board.boardWidth);
      assertEquals(size, Lizzie.leelaz.width);
      if (paired) assertEquals(size, Lizzie.leelaz2.width);
      assertEquals("boardsize " + size, pair.lastBoardSizeSent());
      if (held.equals("game")) {
        // The moves from the root would leave out the stone that was placed before them.
        assertEquals(0, pair.state.board.rootRestoreCount);
        assertTrue(countCommands(Files.readString(pair.state.commandLog), "loadsgf ") > 0);
      }
    }
  }

  /** The entry gets a komi of 6.5. The new engine and the secondary follow the board. */
  @ParameterizedTest
  @CsvSource({
    "pair, recorded, 19, 0.5", "single, recorded, 19, 0.5",
    "pair, recorded without a move, 19, 0.5", "single, recorded without a move, 19, 0.5",
    "pair, unrecorded, 19, 7.5", "single, unrecorded, 19, 7.5",
    "pair, chosen, 19, 4.5", "single, chosen, 19, 4.5",
    "pair, empty, 19, 6.5", "single, empty, 19, 6.5",
    "pair, empty, 13, 6.5", "single, empty, 13, 6.5"
  })
  void theEditedPrimaryGivesItsKomiOnlyToAnEmptyBoard(
      String mode,
      String held,
      int engineSize,
      double komi,
      @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    boolean paired = mode.equals("pair");
    double previousDefaultKomi = GameInfo.DEFAULT_KOMI;
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      GameInfo.DEFAULT_KOMI = 7.5;
      if (!paired) {
        pair.manager.killThisEngines2();
        Lizzie.leelaz2 = null;
        Lizzie.config.extraMode = ExtraMode.Normal;
      }
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(19, 19));
      switch (held) {
        case "recorded" -> history = historyWithStone(3, 3, 0.5);
        case "recorded without a move" -> {
          history.getGameInfo().markLoaded();
          history.getGameInfo().setKomiNoMenu(0.5);
        }
        case "unrecorded" -> history = historyWithStone(3, 3, 7.5);
        case "chosen" -> {
          history.getGameInfo().setKomiNoMenu(4.5);
          history.getGameInfo().changeKomi();
        }
        default -> history.getGameInfo().setKomiNoMenu(7.5);
      }
      pair.state.board.setHistory(history);
      EngineData edited = pair.entry("P");
      edited.komi = 6.5F;
      edited.width = edited.height = engineSize;
      edited.commands = edited.commands.replace(" -cp ", " -Dedited=true -cp ");
      pair.save(edited, pair.entry("S"));
      pair.awaitPair("P", paired ? "S" : null);
      assertNotSame(pair.state.previousForegroundEngine, Lizzie.leelaz);
      assertEquals(engineSize, Board.boardWidth);
      assertEquals(komi, pair.state.board.getHistory().getGameInfo().getKomi());
      // The board of this test only notes the komi that it would replay to both engines.
      boolean replayed = pair.state.board.rootRestoreCount > 0;
      double told = replayed ? pair.state.board.rootKomi : Lizzie.leelaz.komi;
      assertEquals(komi, told);
      if (paired && !replayed) assertEquals((float) komi, Lizzie.leelaz2.komi);
      assertEquals(6.5, GameInfo.DEFAULT_KOMI);
    } finally {
      GameInfo.DEFAULT_KOMI = previousDefaultKomi;
    }
  }

  /** The entry has a komi of 7.5. */
  @ParameterizedTest
  @CsvSource({"recorded, 0.5", "unrecorded, 6.5", "chosen, 4.5", "empty, 7.5"})
  void aRestartGivesTheKomiOfTheEngineOnlyToAnEmptyBoard(
      String held, double komi, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    double previousDefaultKomi = GameInfo.DEFAULT_KOMI;
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.manager.killThisEngines2();
      Lizzie.leelaz2 = null;
      Lizzie.config.extraMode = ExtraMode.Normal;
      EngineData edited = pair.entry("P");
      edited.commands = edited.commands.replace(" -cp ", " -Dedited=true -cp ");
      pair.save(edited, pair.entry("S"));
      pair.awaitPair("P", null);
      BoardHistoryList history =
          switch (held) {
            case "recorded" -> historyWithStone(3, 3, 0.5);
            case "unrecorded" -> historyWithStone(3, 3, 6.5);
            default -> new BoardHistoryList(BoardData.empty(19, 19));
          };
      if (held.equals("chosen")) {
        history.getGameInfo().setKomiNoMenu(4.5);
        history.getGameInfo().changeKomi();
      } else if (held.equals("empty")) {
        history.getGameInfo().setKomiNoMenu(6.5);
      }
      pair.state.board.setHistory(history);
      Leelaz engine = Lizzie.leelaz;
      Object previousProcess = engine.captureEngineIncarnationFence();

      pair.manager.reStartEngine();

      pair.awaitPair("P", null);
      assertSame(engine, Lizzie.leelaz);
      assertFalse(engine.isCurrentLiveEngineIncarnation(previousProcess));
      assertEquals(komi, pair.state.board.getHistory().getGameInfo().getKomi());
      assertEquals((float) komi, Lizzie.leelaz.komi);
    } finally {
      GameInfo.DEFAULT_KOMI = previousDefaultKomi;
    }
  }

  /** A trial at the first move takes the moves off the board. Its snapshot has the only copy. */
  @Test
  void theGameBehindATrialStaysWhenThePrimaryIsBuiltAgain(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      BoardHistoryList game = new BoardHistoryList(BoardData.empty(19, 19));
      game.add(moveNode(3, 3, Stone.BLACK, false, 1));
      game.toStart();
      pair.state.board.setHistory(game);
      pair.state.board.movelistwr = new ArrayList<>();
      featurecat.lizzie.rules.RulesLayerTestHarness.setTrialButton(new javax.swing.JButton());
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.tryPlay(false));
      assertTrue(Lizzie.frame.isTrying);
      assertTrue(pair.state.board.getHistory().isEmptyBoard());
      BoardHistoryList trial = pair.state.board.getHistory();
      EngineData edited = pair.entry("P");
      edited.width = edited.height = 13;
      pair.save(edited, pair.entry("S"));
      pair.awaitPair("P", "S");
      assertNotSame(pair.state.previousForegroundEngine, Lizzie.leelaz);
      assertSame(trial, pair.state.board.getHistory());
      assertEquals(19, Board.boardWidth);
      assertEquals(19, Lizzie.leelaz.width);
      assertEquals(19, Lizzie.leelaz2.width);
      assertNotNull(Lizzie.frame.getTrialSnapshot());
    }
  }

  /** A new game keeps the size of the board. The next start on it takes the one that was saved. */
  @Test
  void aBoardSizeThatWaitedForTheGameIsTakenByTheNextStart(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.manager.killThisEngines2();
      Lizzie.leelaz2 = null;
      Lizzie.config.extraMode = ExtraMode.Normal;
      pair.state.board.setHistory(historyWithStone(3, 3, 6.5));
      EngineData resized = pair.entry("P");
      resized.width = resized.height = 13;
      pair.save(resized, pair.entry("S"));
      pair.awaitPair("P", null);
      assertEquals(19, Lizzie.leelaz.width);
      pair.state.board.clear(false);
      assertEquals(19, Board.boardWidth);
      pair.manager.reStartEngine();
      pair.awaitPair("P", null);
      assertEquals(13, Board.boardWidth);
      assertEquals(13, Lizzie.leelaz.width);
      assertEquals("boardsize 13", pair.lastBoardSizeSent());
    }
  }

  /** A secondary that was turned off is neither synchronized with nor brought back. */
  @ParameterizedTest
  @ValueSource(strings = {"chosen", "removed", "edited"})
  void aSecondaryThatWasTurnedOffDoesNotHoldBackThePrimary(
      String change, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S", "T")) {
      pair.manager.killThisEngines2();
      assertFalse(Lizzie.leelaz2.isStarted());
      if (change.equals("chosen")) {
        pair.manager.switchEngine(2, true);
      } else if (change.equals("removed")) {
        pair.save("S", "T");
      } else {
        EngineData edited = pair.entry("P");
        edited.commands = edited.commands.replace(" -cp ", " -Dedited=true -cp ");
        pair.save(edited, pair.entry("S"), pair.entry("T"));
      }
      pair.awaitPrimary(change.equals("chosen") ? "T" : change.equals("removed") ? "S" : "P");
      assertEquals(-1, EngineManager.currentEngineNo2);
      assertTrue(Lizzie.leelaz2 == null || !Lizzie.leelaz2.isStarted());
    }
  }

  /** A save that keeps the engines installs a list too, and must not count the secondary as on. */
  @ParameterizedTest
  @ValueSource(strings = {"renamed", "moved"})
  void aSecondaryThatWasTurnedOffStaysOffAfterAnotherSave(
      String change, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "T", "S")) {
      pair.manager.killThisEngines2();
      EngineData secondary = pair.entry("S");
      if (change.equals("renamed")) secondary.name = "renamed";
      EngineData[] kept = {pair.entry("T"), secondary};
      if (change.equals("moved")) pair.save(kept[0], pair.entry("P"), kept[1]);
      else pair.save(pair.entry("P"), kept[0], kept[1]);
      assertSame(pair.state.previousForegroundEngine, Lizzie.leelaz);
      assertEquals(-1, EngineManager.currentEngineNo2);
      pair.save(change.equals("moved") ? new EngineData[] {secondary, kept[0]} : kept);
      pair.awaitPair("T", null);
      assertFalse(pair.manager.engineList.stream()
          .anyMatch(engine -> engine != Lizzie.leelaz && engine.isStarted()));
    }
  }

  /** Both are stopped when the secondary cannot start, but then the primary can be chosen alone. */
  @Test
  void aSecondaryThatCannotStartDoesNotHoldBackTheNextChoice(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      EngineData broken = pair.entry("S");
      broken.commands = "remote-compute://unavailable";
      pair.save(pair.entry("next"), broken);
      Leelaz failed = pair.manager.engineList.get(0);
      awaitCondition(
          () ->
              Lizzie.engineStartupStatus.snapshot().state == EngineStartupStatus.State.START_FAILED
                  && !failed.hasExclusiveGtpWorkInProgress());
      pair.manager.switchEngine(0, true);
      pair.awaitPrimary("next");
    }
  }

  /** The secondary's own entry was removed before, so no list has it when the primary goes. */
  @Test
  void aSecondaryWithoutAnEntryIsStoppedWithThePrimary(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S", "T")) {
      pair.save("P", "T");
      assertSame(pair.state.previousSecondaryEngine, Lizzie.leelaz2);
      assertTrue(Lizzie.leelaz2.isStarted());
      pair.save("T");
      pair.awaitPair("T", null);
      assertFalse(pair.state.previousSecondaryEngine.isStarted());
    }
  }

  /** Every added entry gets the same name at first, so a name may not tell the two apart. */
  @Test
  void aSecondaryWithTheNameOfTheRemovedPrimaryStaysTheSecondary(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S", "T")) {
      EngineData secondary = pair.entry("S");
      secondary.name = "P";
      pair.save(pair.entry("P"), secondary, pair.entry("T"));
      assertSame(pair.state.previousSecondaryEngine, Lizzie.leelaz2);
      pair.save(secondary, pair.entry("T"));
      pair.awaitPair("T", "P");
    }
  }

  /** Another entry with the name of a removed one is another engine, whatever its board size. */
  @Test
  void anotherEntryWithTheNameOfTheRemovedPrimaryIsNotThePrimary(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S", "T")) {
      BoardHistoryList game = pair.state.board.getHistory();
      EngineData other = pair.entry("other");
      other.name = "P";
      other.width = other.height = 13;
      pair.save(pair.entry("T"), other, pair.entry("S"));
      pair.awaitPair("T", "S");
      assertSame(game, pair.state.board.getHistory());
      assertEquals(19, Board.boardWidth);
    }
  }

  @Test
  void anotherEntryWithTheNameOfTheRemovedSecondaryIsNotTheSecondary(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      EngineData other = pair.entry("other");
      other.name = "S";
      pair.save(pair.entry("T"), other);
      pair.awaitPair("T", null);
    }
  }

  /** Entries got their ids only after the engines had been started from them. */
  @Test
  void aPairWithoutIdsIsStillFoundByName(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S", "T")) {
      Lizzie.leelaz.savedEntryId = "";
      Lizzie.leelaz2.savedEntryId = "";
      pair.save("T", "S", "P");
      pair.awaitPair("P", "S");
    }
  }

  /** The user added an entry and removed the primary before typing the new entry's command. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anEntryWithoutACommandDoesNotSucceedThePrimary(
      boolean ssh, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      EngineData blank = pair.entry("new");
      blank.commands = "";
      blank.useJavaSSH = ssh;
      pair.save(blank, pair.entry("S"));
      pair.awaitPair("S", null);
    }
  }

  /** GoGui answers one command before it gets the next, so those of the start wait for a while. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void thePrimaryIsReadyAlthoughTheSecondaryStartsAfterItsCommands(
      boolean empty, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      if (empty) pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      double komi = pair.state.board.getHistory().getGameInfo().getKomi();
      assertTrue(empty || komi != 7.5);
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      Files.delete(pair.state.startupGate);
      EngineData edited = pair.entry("P");
      edited.commands = edited.commands.replace(" -cp ", " -Dgogui=true -cp ");
      pair.save(edited, pair.entry("S"));
      OrderedStartLeelaz secondary = created.get("S");
      try {
        assertTrue(created.get("P").requireResponseBeforeSend);
        assertTrue(created.get("P").startCommandsSent.await(10, TimeUnit.SECONDS));
      } finally {
        secondary.mayStart.countDown();
        Files.writeString(pair.state.startupGate, "ready");
      }
      pair.awaitPair("P", "S");
      pair.settle("komi 4.5", 2);
      assertEquals(2, pair.timesSent("boardsize 19"));
      // The primary starts with the komi of the game on the board, and the secondary with its own.
      assertEquals(empty ? 2 : 1, pair.timesSent("komi 7.5"));
      assertTrue(empty || pair.timesSent("komi " + komi) > 0);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"added", "in place of another", "restarted"})
  void thePrimaryTakesCommandsWhileTheSecondaryStarts(
      String secondary, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      OrderedStartLeelaz started = created.get("B");
      Thread request = pair.requestHeldSecondary(secondary, started);
      try {
        Lizzie.leelaz.sendCommand("komi 5.5");
        awaitCondition(() -> pair.timesSent("komi 5.5") == 1);
      } finally {
        started.mayStart.countDown();
        request.join();
      }
      pair.awaitChosen("B", false);
      pair.settle("komi 4.5", 2);
      assertEquals(1, pair.timesSent("komi 5.5"));
    }
  }

  /** The primary analyzes on. The secondary gets the board, with its komi, at the end of its start. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aKomiChosenWhileTheSecondaryStartsReachesBothEngines(
      boolean processRuns, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      OrderedStartLeelaz started = created.get("B");
      Files.delete(pair.state.startupGate);
      Thread request = pair.requestHeldSecondary("added", started);
      try {
        if (processRuns) {
          started.mayStart.countDown();
          assertTrue(started.startCommandsSent.await(10, TimeUnit.SECONDS));
        }

        Lizzie.leelaz.komi(5.5);

        assertEquals(5.5, Lizzie.board.getHistory().getGameInfo().getKomi());
        awaitCondition(() -> pair.timesSent("komi 5.5") == 1);
      } finally {
        started.mayStart.countDown();
        Files.writeString(pair.state.startupGate, "ready");
        request.join();
      }
      pair.awaitChosen("B", false);
      // The board of this test only notes the komi that it would replay to both engines.
      boolean replayed = pair.state.board.rootRestoreCount > 0;
      assertEquals(5.5, replayed ? pair.state.board.rootKomi : Lizzie.leelaz2.komi);
    }
  }

  /** The restore drops the move of the user, so the primary would answer without knowing it. */
  @ParameterizedTest
  @ValueSource(strings = {"added", "in place of another", "restarted"})
  void thePrimaryAnswersNoMoveThatItWasNotToldWhileTheSecondaryStarts(
      String secondary, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      Thread request = pair.requestHeldSecondary(secondary, created.get("B"));
      Leelaz primary = Lizzie.leelaz;
      try {
        // What the board does with a move of the user in a game against the engine.
        primary.playMove(Stone.BLACK, "C17", true, false);
        assertFalse(primary.genmove("W", false));
        assertFalse(primary.isThinking);
      } finally {
        created.get("B").mayStart.countDown();
        request.join();
      }
      pair.awaitChosen("B", false);
      pair.settle("komi 4.5", 2);
      assertEquals(0, pair.timesSent("play B C17"));
      assertEquals(0, pair.timesSent("genmove W"));

      primary.isKatago = Lizzie.leelaz2.isKatago = false;
      assertTrue(primary.genmove("W", false));
      awaitCondition(() -> pair.timesSent("genmove W") == 2);
    }
  }

  /** The primary was not told the move, and no restore of the pair follows that would tell it. */
  @ParameterizedTest
  @CsvSource({
    "added, missing", "in place of another, missing", "restarted, missing",
    "added, ends at once", "in place of another, ends at once", "restarted, ends at once",
    "added, ends when asked", "in place of another, ends when asked", "restarted, ends when asked",
    // The board has rules, so the start first gives them to the engine and sends no position.
    "added, knows no rules", "in place of another, knows no rules", "restarted, knows no rules",
    "added, refuses the rules", "added, ends as it lists its commands", "added, lists no commands",
    // It stays selected and runs, but the restore of the primary does not depend on it.
    "restarted, refuses positions too"
  })
  void thePrimaryGetsTheMoveAfterTheStartOfTheSecondaryFailed(
      String secondary, String program, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      BoardData start = BoardData.empty(19, 19);
      // Only a board with stones before its first move is sent as a position.
      if (program.equals("refuses positions too")) start.stones[0] = Stone.BLACK;
      pair.state.board.setHistory(new BoardHistoryList(start));
      pair.state.board.getHistory().add(moveNode(15, 15, Stone.WHITE, true, 1));
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      OrderedStartLeelaz started = created.get("B");
      Thread request =
          pair.requestHeldSecondary(
              secondary,
              started,
              () -> {
                if (RULES_ENGINE_ANSWERS.containsKey(program)) {
                  Lizzie.board.getHistory().publishExternalRules("chinese");
                }
              });
      Leelaz primary = Lizzie.leelaz;
      try {
        synchronized (Lizzie.board) {
          Lizzie.board.getHistory().add(moveNode(2, 2, Stone.BLACK, false, 2));
        }
        primary.playMove(Stone.BLACK, "C17", true, false);
        pair.settle("komi 4.5", 1);
        assertEquals(0, pair.timesSent("play B C17"));
        Path asked =
            Files.writeString(
                root.resolve("Asked.java"),
                "class Asked { public static void main(String[] a) throws Exception {"
                    + " System.in.read(); } }");
        String java = pair.command.substring(0, pair.command.indexOf(" -cp "));
        started.setEngineCommand(
            switch (program) {
              case "missing" -> root.resolve("missing").toString();
              case "ends at once" -> java + " -version";
              case "ends when asked" -> java + " \"" + asked + "\"";
              default -> java + " \"" + rulesEngine(root, program) + "\"";
            });
        if (program.equals("lists no commands")) started.startTimeoutMillis = 10_000L;
      } finally {
        started.mayStart.countDown();
        request.join();
      }
      awaitCondition(
          () ->
              pair.manager.engineSwitchUiSnapshot(false).phase()
                  == EngineManager.EngineSwitchUiPhase.FAILED,
          () -> "the start did not fail",
          30);

      primary.isKatago = false;
      RunningPair.askUntilAccepted(() -> primary.genmove("W", false));
      // The other engine that is back in use gets the request too, and writes to the same log.
      List<String> asked =
          java.util.Collections.nCopies(
              secondary.equals("in place of another") ? 2 : 1, "genmove W");
      awaitCondition(() -> pair.timesSent("genmove W") == asked.size());
      assertSame(primary, Lizzie.leelaz);
      assertTrue(primary.isLoaded());
      List<String> expected = new ArrayList<>(List.of("play W Q4", "play B C17"));
      expected.addAll(asked);
      assertEquals(expected, pair.movesSentSinceTheLastClear());
    }
  }

  /** The failure is shown before the restore has its turn, and the user can ask at once. */
  @ParameterizedTest
  @CsvSource({"game, false", "console, false", "game, true", "console, true"})
  void thePrimaryAnswersNoMoveUntilItHasTheBoardAfterTheStartFailed(
      String asks, boolean plays, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      OrderedStartLeelaz started = created.get("B");
      Thread request = pair.requestHeldSecondary("added", started);
      Leelaz primary = Lizzie.leelaz;
      primary.isKatago = false;
      CountDownLatch mayRestore = new CountDownLatch(1);
      pair.restoreQueue()
          .submit(
              () -> {
                mayRestore.await();
                return null;
              });
      java.util.concurrent.Callable<Boolean> genmove =
          () ->
              asks.equals("game")
                  ? primary.genmove("W", false)
                  : primary.sendRawConsoleCommand("genmove W");
      try {
        try {
          synchronized (Lizzie.board) {
            Lizzie.board.getHistory().add(moveNode(2, 2, Stone.BLACK, false, 1));
          }
          started.setEngineCommand(root.resolve("missing").toString());
        } finally {
          started.mayStart.countDown();
          request.join();
        }
        awaitCondition(
            () ->
                pair.manager.engineSwitchUiSnapshot(false).phase()
                        == EngineManager.EngineSwitchUiPhase.FAILED
                    && !RunningPair.isBeingSynchronized(primary));
        assertFalse(genmove.call());
        if (plays) {
          synchronized (Lizzie.board) {
            Lizzie.board.getHistory().add(moveNode(3, 3, Stone.WHITE, true, 2));
            primary.playMove(Stone.WHITE, "D16", true, true);
          }
          assertFalse(genmove.call());
        }
      } finally {
        mayRestore.countDown();
      }
      RunningPair.askUntilAccepted(genmove);
      awaitCondition(() -> pair.timesSent("genmove W") > 0);
      assertEquals(
          plays
              ? List.of("play B C17", "play W D16", "genmove W")
              : List.of("play B C17", "genmove W"),
          pair.movesSentSinceTheLastClear());
    }
  }

  /** The restore was captured with the komi of the moment when the start failed. */
  @ParameterizedTest
  @CsvSource({"6.5, 8.5", "6.5, 7.5", "7.5, 6.5"})
  void thePrimaryKeepsTheKomiChangedWhileItsRestoreWaits(
      double before, double after, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      GameInfo game = Lizzie.board.getHistory().getGameInfo();
      game.setKomi(before);
      Lizzie.leelaz.sendCommand("komi " + before);
      OrderedStartLeelaz started = created.get("B");
      Thread request = pair.requestHeldSecondary("added", started);
      Leelaz primary = Lizzie.leelaz;
      primary.isKatago = false;
      CountDownLatch mayRestore = new CountDownLatch(1);
      pair.restoreQueue()
          .submit(
              () -> {
                mayRestore.await();
                return null;
              });
      try {
        try {
          synchronized (Lizzie.board) {
            Lizzie.board.getHistory().add(moveNode(2, 2, Stone.BLACK, false, 1));
          }
          started.setEngineCommand(root.resolve("missing").toString());
        } finally {
          started.mayStart.countDown();
          request.join();
        }
        awaitCondition(
            () ->
                pair.manager.engineSwitchUiSnapshot(false).phase()
                        == EngineManager.EngineSwitchUiPhase.FAILED
                    && !RunningPair.isBeingSynchronized(primary));
        assertTrue(Lizzie.board.chooseKomi(after));
        assertFalse(primary.genmove("W", false));
      } finally {
        mayRestore.countDown();
      }
      RunningPair.askUntilAccepted(() -> primary.genmove("W", false));
      awaitCondition(() -> pair.timesSent("genmove W") > 0);
      assertEquals(List.of("play B C17", "genmove W"), pair.movesSentSinceTheLastClear());
      assertEquals("komi " + after, pair.lastKomiSent());
      assertEquals(after, game.getKomi());
    }
  }

  /** The recovery owns PRIMARY as it asks for the analysis, so it does not wait to write it. */
  @Test
  void thePreviousPrimaryIsBackAlthoughItsAnalysisIsNotWrittenYet(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B");
      OrderedStartLeelaz primary = created.get("A");
      assertSame(primary, Lizzie.leelaz);
      primary.isKatago = false;
      primary.Pondering();
      CountDownLatch left = primary.leaveNextAnalysisToTheDispatcher();
      // A missing program would open the settings, and that stops the analysis.
      String java = pair.command.substring(0, pair.command.indexOf(" -cp "));
      created.get("B").setEngineCommand(java + " -version");
      created.get("B").mayStart.countDown();
      pair.failToSwitch(1, true);
      assertTrue(left.await(10, TimeUnit.SECONDS));
      awaitCondition(
          () -> {
            try {
              return activeFailedRollbackRecovery(pair.manager) == null;
            } catch (Exception failure) {
              throw new AssertionError(failure);
            }
          });
      assertSame(primary, Lizzie.leelaz);
      assertTrue(primary.isLoaded());
      assertFalse(RunningPair.analyzesAfter(pair.state.commandLog, "play W Q4"));
      Object reader = primary.engineIncarnationSnapshot();
      assertTrue(primary.suppressesGlobalEnginePresentation(reader));

      primary.letTheDispatcherWrite();
      awaitCondition(() -> RunningPair.analyzesAfter(pair.state.commandLog, "play W Q4"));
      awaitCondition(() -> !primary.suppressesGlobalEnginePresentation(reader));
    }
  }

  /** Statements of an engine that loads, but does not take the rules of the board. */
  private static final Map<String, String> RULES_ENGINE_ANSWERS =
      Map.of(
          "knows no rules", "",
          "refuses the rules",
              "if (c.equals(\"list_commands\")) body += \"\\nkata-get-rules\\nkata-set-rules\";"
                  + " if (c.startsWith(\"kata-set-rules\")) ok = false;",
          // Later than it is loaded, so the start has come to the rules.
          "refuses positions too", "if (c.startsWith(\"loadsgf\")) ok = false;",
          // Only the last check of a start reads the answers to the moves.
          "refuses moves", "if (c.startsWith(\"play \")) ok = false;",
          "ends as it lists its commands",
              "if (c.equals(\"list_commands\")) { Thread.sleep(1500); return; }",
          "lists no commands", "if (c.equals(\"list_commands\")) continue;");

  private static Path rulesEngine(Path root, String program) throws IOException {
    return Files.writeString(
        root.resolve("RulesEngine.java"),
        "class RulesEngine { public static void main(String[] a) throws Exception {"
            + " var in = new java.util.Scanner(System.in); while (in.hasNextLine()) {"
            + " String[] sent = in.nextLine().split(\" \", 2);"
            + " boolean numbered = sent[0].matches(\"[0-9]+\") && sent.length == 2;"
            + " String c = numbered ? sent[1] : String.join(\" \", sent); boolean ok = true;"
            + " String body = c.equals(\"name\") ? \" KataGo\" : c.equals(\"version\") ? \" 1.15\""
            + " : c.equals(\"list_commands\") ? \" protocol_version\" : \"\"; "
            + RULES_ENGINE_ANSWERS.get(program)
            + " System.out.print((ok ? \"=\" : \"?\") + (numbered ? sent[0] : \"\")"
            + " + body + \"\\n\\n\"); System.out.flush();"
            + " if (c.equals(\"quit\")) return; } } }");
  }

  /** A restore stops the search of the primary, so it must not come without a reason. */
  @ParameterizedTest
  @CsvSource({
    "nothing changed, false",
    "nothing changed while an earlier restore is due, true",
    "a move just after the updates stopped, true",
    "a move after the start succeeded, false",
    "a move of an engine game, false"
  })
  void theEndOfAStartRestoresThePrimaryOnlyIfItMissedSomething(
      String what, boolean restores, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      pair.choose("C", false);
      Leelaz primary = Lizzie.leelaz;
      OrderedStartLeelaz secondary = (OrderedStartLeelaz) Lizzie.leelaz2;
      awaitCondition(
          () ->
              !primary.hasExclusiveGtpWorkInProgress()
                  && !secondary.hasExclusiveGtpWorkInProgress());
      pair.settle("komi 6.5", 2);
      Runnable move =
          () -> {
            synchronized (Lizzie.board) {
              Lizzie.board.getHistory().add(moveNode(2, 2, Stone.BLACK, false, 1));
            }
          };
      if (what.equals("a move just after the updates stopped")) secondary.onReservation = move;
      boolean due = what.equals("nothing changed while an earlier restore is due");
      if (due) {
        move.run();
        primary.beginMissedMoveRestore();
      }
      EngineManager.InitialEngineStartupSynchronization start =
          EngineManager.InitialEngineStartupSynchronization.capture(
              null, secondary, primary, Lizzie.board, false, false);
      Class<?> type = EngineManager.InitialEngineStartupSynchronization.class;
      if (what.equals("a move after the start succeeded")) {
        Method run = type.getDeclaredMethod("runUntilStable");
        run.setAccessible(true);
        run.invoke(start);
        pair.settle("komi 5.5", 2);
        move.run();
      } else if (what.equals("a move of an engine game")) {
        Method bind =
            type.getDeclaredMethod(
                "bindEngineGameTransaction", EngineManager.EngineGameOwnerTransaction.class);
        bind.setAccessible(true);
        bind.invoke(start, allocate(EngineManager.EngineGameOwnerTransaction.class));
        move.run();
      }
      long sent = pair.timesSent("clear_board");

      start.close();
      if (due) primary.endMissedMoveRestore(false);

      pair.settle("komi 4.5", 2);
      assertFalse(primary.awaitsMissedMoves());
      assertEquals(restores, pair.timesSent("clear_board") > sent);
      assertEquals(restores, pair.timesSent("play B C17") > 0);
    }
  }

  /** The secondary runs all the time, but no engine gets a move while another one starts. */
  @ParameterizedTest
  @CsvSource({
    "secondary, moves, takes it", "primary, moves, takes it",
    "secondary, position, takes it", "primary, position, takes it",
    "secondary, analyzed moves, takes it", "primary, analyzed moves, takes it",
    // The primary does not depend on it.
    "secondary, position, refuses it", "primary, position, refuses it"
  })
  void theSecondaryInUseGetsTheMoveAfterASwitchFailed(
      String failing, String board, String secondaryAnswer,
      @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    boolean main = failing.equals("primary");
    boolean refuses = secondaryAnswer.equals("refuses it");
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      Path log = Files.createFile(root.resolve("secondary.log"));
      OrderedStartLeelaz secondary = created.get("C");
      String java = pair.command.substring(0, pair.command.indexOf(" -cp "));
      secondary.setEngineCommand(
          refuses
              ? java + " \"" + rulesEngine(root, "refuses positions too") + "\""
              : pair.command.replace(pair.state.commandLog.toString(), log.toString()));
      pair.choose("C", false);
      Leelaz primary = Lizzie.leelaz;
      assertSame(secondary, Lizzie.leelaz2);
      if (board.equals("position")) {
        BoardData start = BoardData.empty(19, 19);
        start.stones[0] = Stone.BLACK;
        Lizzie.board.setHistory(new BoardHistoryList(start));
      }
      boolean analyzed = board.equals("analyzed moves");
      primary.isKatago = secondary.isKatago = false;
      if (analyzed) primary.Pondering();
      OrderedStartLeelaz started = created.get("B");
      Thread request = new Thread(() -> pair.manager.switchEngine(1, main));
      request.start();
      assertTrue(started.startRequested.await(10, TimeUnit.SECONDS));
      CountDownLatch mayRestore = new CountDownLatch(1);
      RunningPair.restoreQueue()
          .submit(
              () -> {
                mayRestore.await();
                return null;
              });
      try {
        try {
          synchronized (Lizzie.board) {
            Lizzie.board.getHistory().add(moveNode(2, 2, Stone.BLACK, false, 1));
          }
          // A missing program would open the settings, and that stops the analysis.
          started.setEngineCommand(java + " -version");
        } finally {
          started.mayStart.countDown();
          request.join();
        }
        awaitCondition(
            () ->
                pair.manager.engineSwitchUiSnapshot(main).phase()
                        == EngineManager.EngineSwitchUiPhase.FAILED
                    && Lizzie.leelaz == primary
                    && primary.isLoaded()
                    && !primary.hasExclusiveGtpWorkInProgress()
                    && !RunningPair.isBeingSynchronized(primary));
        assertSame(secondary, Lizzie.leelaz2);
        assertTrue(secondary.isLoaded());
        // The secondary gets a copy of the request, and does not have the move yet.
        assertFalse(primary.genmove("W", false));
      } finally {
        mayRestore.countDown();
      }
      if (analyzed) {
        // The primary goes on when both have the move, and the secondary gets a copy of that.
        for (Path sent : List.of(pair.state.commandLog, log)) {
          awaitCondition(
              () -> RunningPair.analyzesAfter(sent, "play B C17"),
              () -> {
                try {
                  return sent.getFileName() + " got " + Files.readAllLines(sent);
                } catch (IOException failure) {
                  return failure.toString();
                }
              });
        }
        return;
      }
      RunningPair.askUntilAccepted(() -> primary.genmove("W", false));
      awaitCondition(() -> pair.timesSent("genmove W") == 1);
      List<String> expected = List.of("play B C17", "genmove W");
      assertEquals(expected, pair.movesSentSinceTheLastClear());
      if (!refuses) {
        awaitCondition(() -> RunningPair.timesSent(log, "genmove W") == 1);
        assertEquals(expected, RunningPair.movesSentSinceTheLastClear(log));
      }
      assertSame(primary, Lizzie.leelaz);
    }
  }

  /**
   * The previous primary answers before the thread that asked it goes on, so the analysis it
   * resumes is still in its queue. The secondary is not held then, and must not take it down. It
   * also has the board again before the recovery goes on, and both analyze in the end.
   */
  @Test
  void aRestoredPrimaryKeepsTheAnalysisThatWaitsInItsQueue(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      pair.state.board.sendsRootMoves = true;
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      Path log = Files.createFile(root.resolve("secondary.log"));
      OrderedStartLeelaz secondary = created.get("C");
      secondary.setEngineCommand(
          pair.command.replace(pair.state.commandLog.toString(), log.toString()));
      pair.choose("C", false);
      OrderedStartLeelaz primary = created.get("A");
      assertSame(primary, Lizzie.leelaz);
      primary.isKatago = secondary.isKatago = false;
      primary.Pondering();
      // There is no primary from the failure until the previous one has answered.
      HeldWriter asking = new HeldWriter(primary, "name", () -> Lizzie.leelaz == null);
      asking.onHeld = () -> primary.onDetach = asking.mayGoOn::countDown;
      pair.state.board.awaitsSecondaryRestore = true;

      OrderedStartLeelaz started = created.get("B");
      java.util.concurrent.FutureTask<Void> request =
          new java.util.concurrent.FutureTask<>(
              () -> {
                pair.request("B", true);
                return null;
              });
      new Thread(request).start();
      try {
        assertTrue(started.startRequested.await(10, TimeUnit.SECONDS));
        synchronized (Lizzie.board) {
          Lizzie.board.getHistory().add(moveNode(2, 2, Stone.BLACK, false, 1));
        }
        // A missing program would open the settings, and that stops the analysis.
        started.setEngineCommand(
            pair.command.substring(0, pair.command.indexOf(" -cp ")) + " -version");
      } finally {
        started.mayStart.countDown();
        request.get(10, TimeUnit.SECONDS);
      }

      assertTrue(asking.held.await(10, TimeUnit.SECONDS));
      assertTrue(asking.mayGoOn.await(10, TimeUnit.SECONDS), "the recovery did not end");
      assertSame(primary, Lizzie.leelaz);
      assertEquals(0, EngineManager.currentEngineNo);
      assertSame(secondary, Lizzie.leelaz2);
      // The primary gets the board from its recovery, and then once more with the secondary.
      awaitCondition(
          () -> pair.timesSent("play B C17") == 2,
          () -> "the primary got the move " + pair.timesSent("play B C17") + " times");
      for (Path sent : List.of(pair.state.commandLog, log)) {
        awaitCondition(
            () -> RunningPair.analyzesAfter(sent, "play B C17"),
            () -> {
              try {
                return sent.getFileName() + " got " + Files.readAllLines(sent);
              } catch (IOException failure) {
                return failure.toString();
              }
            });
      }
      assertTrue(primary.isStarted() && primary.isLoaded());
      assertFalse(asking.wentOnUnasked);
    }
  }

  /** The writer of the primary is busy, so what the owner sends is still in its queue. */
  @ParameterizedTest
  @CsvSource({"the primary, 1", "both, 2", "neither any more, 2"})
  void whatAnOwnerSendsIsCopiedToTheSecondaryOnlyIfItTakesIt(
      String holds, int copies, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B");
      pair.choose("B", false);
      Leelaz primary = Lizzie.leelaz;
      primary.sendCommand("komi 8.5");
      awaitCondition(() -> pair.timesSent("komi 8.5") == 2);
      HeldWriter busy = new HeldWriter(primary, "name", () -> true);
      Thread writer = new Thread(() -> primary.sendCommand("name"));
      writer.start();
      Leelaz.LifecycleCompletionClaim owner = null;
      try {
        assertTrue(busy.held.await(10, TimeUnit.SECONDS));
        owner =
            primary.tryBeginLifecycleCompletion(
                new Object(), holds.equals("both") ? Lizzie.leelaz2 : null);
        assertNotNull(owner);
        if (holds.equals("neither any more")) owner.abandonBeforeFence();
        owner.runAsCompletionFenceOwner(
            () -> {
              primary.sendCommand("time_settings 0 7 1");
              primary.syncKomiForCurrentGame(3.5);
            });
      } finally {
        busy.mayGoOn.countDown();
        writer.join();
      }
      for (String command : List.of("time_settings 0 7 1", "komi 3.5")) {
        awaitCondition(
            () -> pair.timesSent(command) >= copies,
            () -> command + " was sent " + pair.timesSent(command) + " times");
      }
      owner.abandonBeforeFence();
      primary.sendCommand("komi 4.5");
      awaitCondition(() -> pair.timesSent("komi 4.5") == 2);
      assertEquals(copies, pair.timesSent("time_settings 0 7 1"));
      assertEquals(copies, pair.timesSent("komi 3.5"));
      assertFalse(busy.wentOnUnasked);
    }
  }

  /**
   * The primary has got the move with the board of the start, and keeps it. A failure after the
   * check also ends whichever engine answered last, so no engine is asked for anything then.
   */
  @ParameterizedTest
  @CsvSource({
    "refuses the move, false", "refuses the move, true",
    "fails after the check, false"
  })
  void theSecondaryInUseGetsTheMoveAfterTheNextOneFailedLate(
      String how, boolean analyzed, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      pair.state.board.sendsRootMoves = true;
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      Path log = Files.createFile(root.resolve("secondary.log"));
      OrderedStartLeelaz secondary = created.get("C");
      secondary.setEngineCommand(
          pair.command.replace(pair.state.commandLog.toString(), log.toString()));
      pair.choose("C", false);
      Leelaz primary = Lizzie.leelaz;
      primary.isKatago = secondary.isKatago = false;
      if (analyzed) primary.Pondering();
      OrderedStartLeelaz started = created.get("B");
      String java = pair.command.substring(0, pair.command.indexOf(" -cp "));
      if (how.equals("refuses the move")) {
        started.setEngineCommand(java + " \"" + rulesEngine(root, "refuses moves") + "\"");
      } else {
        String failed = root.resolve("failed.log").toString();
        started.setEngineCommand(pair.command.replace(pair.state.commandLog.toString(), failed));
        started.onDetach =
            () -> {
              throw new IllegalStateException("controlled failure of the last step");
            };
      }
      Thread request = new Thread(() -> pair.manager.switchEngine(1, false));
      request.start();
      assertTrue(started.startRequested.await(10, TimeUnit.SECONDS));
      synchronized (Lizzie.board) {
        Lizzie.board.getHistory().add(moveNode(2, 2, Stone.BLACK, false, 1));
      }
      started.mayStart.countDown();
      request.join();
      java.util.function.BooleanSupplier failed =
          () ->
              pair.manager.engineSwitchUiSnapshot(false).phase()
                  == EngineManager.EngineSwitchUiPhase.FAILED;
      java.util.function.Supplier<String> shown =
          () ->
              pair.manager.engineSwitchUiSnapshot(false).phase()
                  + ", secondary "
                  + (Lizzie.leelaz2 == null ? null : Lizzie.leelaz2.oriEnginename)
                  + ", primary being synchronized: "
                  + RunningPair.isBeingSynchronized(primary);
      awaitCondition(
          () -> started.isLoaded() || failed.getAsBoolean(),
          () -> "the next one did not load: " + shown.get(),
          20);
      // Less than the time after which a check that got no answer fails by itself.
      awaitCondition(
          () ->
              failed.getAsBoolean()
                  && Lizzie.leelaz2 == secondary
                  && !RunningPair.isBeingSynchronized(primary),
          () -> "the previous one did not come back: " + shown.get());
      assertSame(primary, Lizzie.leelaz);
      java.util.function.Supplier<String> got =
          () -> {
            try {
              return "the secondary got " + Files.readAllLines(log);
            } catch (IOException failure) {
              return failure.toString();
            }
          };
      if (analyzed) {
        awaitCondition(() -> RunningPair.analyzesAfter(log, "play B C17"), got);
      } else {
        awaitCondition(() -> RunningPair.timesSent(log, "play B C17") == 1, got);
      }
      if (!analyzed && how.equals("refuses the move")) {
        RunningPair.askUntilAccepted(() -> primary.genmove("W", false));
        List<String> expected = List.of("play B C17", "genmove W");
        awaitCondition(() -> RunningPair.timesSent(log, "genmove W") == 1, got);
        assertEquals(expected, RunningPair.movesSentSinceTheLastClear(log));
        awaitCondition(() -> pair.timesSent("genmove W") == 1);
        assertEquals(expected, pair.movesSentSinceTheLastClear());
      }
      // The failed start has brought it the move, and a board that is sent again would, too.
      awaitCondition(() -> !primary.awaitsMissedMoves());
      // The other failure ends the primary. What a restore of it had confirmed is logged by now.
      if (how.equals("refuses the move")) pair.settle("komi 4.5", 1);
      assertEquals(1, pair.timesSent("play B C17"), "the primary has the board already");
      assertSame(secondary, Lizzie.leelaz2);
    }
  }

  /** A restore stops the search of the secondary, so it must not come without a reason. */
  @Test
  void theSecondaryInUseIsLeftAloneIfItMissedNothing(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      Map<String, OrderedStartLeelaz> created = pair.orderStarts();
      pair.replaceBoth("A", "B", "C");
      pair.choose("C", false);
      created.get("B").setEngineCommand(root.resolve("missing").toString());
      created.get("B").mayStart.countDown();
      Leelaz secondary = Lizzie.leelaz2;
      pair.settle("komi 4.5", 2);
      long sent = pair.timesSent("clear_board");
      pair.failToSwitch(1, false);
      awaitCondition(() -> !RunningPair.isBeingSynchronized(Lizzie.leelaz));
      assertSame(secondary, Lizzie.leelaz2);
      pair.settle("komi 5.5", 2);
      assertEquals(sent, pair.timesSent("clear_board"));
    }
  }

  /** The pair would fail as a whole, and with it the primary. */
  @Test
  void aSecondaryWhoseCommandWasClearedIsNotStartedAgain(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      EngineData blank = pair.entry("S");
      blank.commands = "";
      pair.save(pair.entry("next"), blank);
      pair.awaitPair("next", null);
    }
  }

  /**
   * Nothing is chosen for the user when no entry can start, and the game stays as it is. That holds
   * for the primary's own entry as well, and for one that only has its name.
   */
  @ParameterizedTest
  @CsvSource({
    "Double_Engine, new, new", "Double_Engine, P, P", "Double_Engine, new, P",
    "Normal, new, new", "Normal, P, P", "Normal, new, P"
  })
  void nothingSucceedsThePrimaryWhenNoEntryCanStart(
      ExtraMode mode, String id, String name, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      Lizzie.config.extraMode = mode;
      pair.state.board.setHistory(historyWithStone(3, 3, 6.5));
      BoardHistoryList game = pair.state.board.getHistory();
      EngineManager.EngineSwitchUiSnapshot shown = pair.manager.engineSwitchUiSnapshot(true);
      EngineData blank = pair.entry(name);
      blank.id = id;
      blank.commands = "";
      blank.width = blank.height = 13;
      pair.save(blank);
      assertSame(shown, pair.manager.engineSwitchUiSnapshot(true), "no switch was asked for");
      assertSame(game, pair.state.board.getHistory());
      assertEquals(19, Board.boardWidth);
      assertTrue(EngineManager.isEmpty);
      assertNull(Lizzie.leelaz2);
      assertFalse(pair.state.previousForegroundEngine.isStarted());
      assertFalse(pair.state.previousSecondaryEngine.isStarted());
      pair.save(blank, pair.entry("T"));
      pair.choose("T", true);
      pair.awaitPrimary("T");
    }
  }

  /**
   * The same rule as beside a secondary: the entry in X's place, then the next ones, then the
   * nearest before. One with a dash has no command. An open game stays, and an empty board takes
   * the size of the engine.
   */
  @ParameterizedTest
  @CsvSource({
    "A X B, A B, B, true", "A X, A, A, true", "A X, A, A, false", "A B X, A B, B, true",
    "A B X, B A, A, true", "A B X, A, A, true", "A X, T, T, true", "A X B, A B-, A, true",
    "A X B, A B-, A, false", "A X B C, A B- C, C, true", "A B X, A B-, A, true",
    "A X, '', '', true", "A X, A-, '', true"
  })
  void anotherEntrySucceedsASingleEngineThatWasRemoved(
      String before, String after, String successor, boolean hasGame,
      @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth(before.split(" "));
      Lizzie.config.extraMode = ExtraMode.Normal;
      pair.choose("X", true);
      pair.state.board.setHistory(
          hasGame ? historyWithStone(3, 3, 6.5) : new BoardHistoryList(BoardData.empty(19, 19)));
      BoardHistoryList game = pair.state.board.getHistory();
      EngineManager.EngineSwitchUiSnapshot shown = pair.manager.engineSwitchUiSnapshot(true);
      List<EngineData> saved = new ArrayList<>();
      for (String name : after.isEmpty() ? new String[0] : after.split(" ")) {
        EngineData entry = pair.entry(name.replace("-", ""));
        if (name.endsWith("-")) entry.commands = "";
        entry.width = entry.height = 13;
        saved.add(entry);
      }
      pair.save(saved.toArray(EngineData[]::new));
      if (successor.isEmpty()) {
        assertTrue(EngineManager.isEmpty);
        assertSame(shown, pair.manager.engineSwitchUiSnapshot(true), "no switch was asked for");
      } else {
        pair.awaitPrimary(successor);
        assertEquals(hasGame ? 19 : 13, Lizzie.leelaz.width);
      }
      assertEquals(hasGame ? 19 : 13, Board.boardWidth);
      if (hasGame) assertSame(game, pair.state.board.getHistory());
      assertNull(Lizzie.leelaz2);
    }
  }

  /** The list starts B by itself too, for its preload or as the secondary of two-engine mode. */
  @ParameterizedTest
  @CsvSource({
    "A B X, preload", "A X B, preload", "A B X, secondary", "A X B, secondary",
    "A B X, secondary that was turned off"
  })
  void aSuccessorThatRanInTheBackgroundIsStartedOnlyOnce(
      String before, String background, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth(before.split(" "));
      if (!background.equals("preload")) pair.choose("B", false);
      if (background.endsWith("off")) pair.manager.killThisEngines2();
      Lizzie.config.extraMode = ExtraMode.Normal;
      pair.choose("X", true);
      EngineData successor = pair.entry("B");
      successor.preload = background.equals("preload");
      pair.save(pair.entry("A"), successor);
      pair.awaitPrimary("B");
      assertNull(Lizzie.leelaz2);
    }
  }

  /** The start of X was accepted, so it ends before the list without X is used. */
  @Test
  void anotherEntrySucceedsASingleEngineThatWasRemovedWhileItStarted(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B", "X");
      Lizzie.config.extraMode = ExtraMode.Normal;
      Files.delete(pair.state.startupGate);
      pair.request("X", true);
      Leelaz removed = pair.manager.engineList.get(2);
      pair.save("A", "B");
      assertTrue(pair.manager.engineList.contains(removed), "the start keeps its list");
      Files.writeString(pair.state.startupGate, "ready");
      pair.awaitPrimary("B");
      assertFalse(removed.isStarted());
    }
  }

  @Test
  void anotherEntryTakesOverWhenThePrimarysOwnLosesItsCommand(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.state.board.setHistory(historyWithStone(3, 3, 6.5));
      BoardHistoryList game = pair.state.board.getHistory();
      EngineData blank = pair.entry("P");
      blank.commands = "";
      blank.width = blank.height = 13;
      pair.save(blank, pair.entry("S"), pair.entry("next"));
      pair.awaitPair("next", "S");
      assertSame(game, pair.state.board.getHistory());
      assertEquals(19, Board.boardWidth);
    }
  }

  /** Without a secondary an entry with the same name replaces the primary, but is another engine. */
  @ParameterizedTest
  @ValueSource(strings = {"removed", "without a command", "resized"})
  void anotherEntryWithThePrimarysNameContinuesTheGame(
      String change, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      Lizzie.config.extraMode = ExtraMode.Normal;
      pair.state.board.setHistory(historyWithStone(3, 3, 6.5));
      BoardHistoryList game = pair.state.board.getHistory();
      EngineData own = pair.entry("P");
      own.width = own.height = 13;
      if (change.equals("without a command")) own.commands = "";
      EngineData other = pair.entry("P");
      other.id = "other";
      other.width = other.height = 13;
      if (change.equals("removed")) pair.save(other);
      else pair.save(own, other);
      pair.awaitPrimary("P");
      // Nor does the primary itself take the board size that the user has just given it.
      assertEquals(change.equals("resized") ? "P" : "other", Lizzie.leelaz.savedEntryId);
      assertSame(game, pair.state.board.getHistory());
      assertEquals(19, Board.boardWidth);
      assertEquals(19, Lizzie.leelaz.width);
      assertEquals("boardsize 19", pair.lastBoardSizeSent());
    }
  }

  /** The engine that was the secondary may not be stopped, or replaced, as one afterwards. */
  @ParameterizedTest
  @ValueSource(strings = {"turned off", "left over from two-engine mode"})
  void aSecondaryThatBecomesThePrimaryIsNoLongerTheSecondary(
      String before, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B", "T");
      pair.choose("B", false);
      if (before.equals("turned off")) pair.manager.killThisEngines2();
      else Lizzie.config.extraMode = ExtraMode.Normal;
      pair.choose("B", true);
      Leelaz primary = Lizzie.leelaz;
      assertNull(Lizzie.leelaz2);
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      pair.save("T", "A", "B");
      assertEquals(-1, EngineManager.currentEngineNo2);
      pair.manager.killThisEngines2();
      assertTrue(primary.isStarted());
      pair.choose("T", false);
      pair.awaitPrimary("B");
      assertSame(primary, Lizzie.leelaz);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aPrimaryThatWasTurnedOffBecomesTheSecondaryOnly(
      boolean saved, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B", "T");
      pair.manager.killThisEngines();
      if (saved) pair.save("T", "A", "B");
      assertEquals(-1, EngineManager.currentEngineNo);
      pair.choose("A", false);
      Leelaz secondary = Lizzie.leelaz2;
      assertNotSame(secondary, Lizzie.leelaz);
      assertTrue(EngineManager.isEmpty);
      pair.choose("T", true);
      pair.awaitPair("T", "A");
      assertSame(secondary, Lizzie.leelaz2);
    }
  }

  /** The menus show the last switches, but here the engines of both are gone. */
  @Test
  void theMenusDoNotNameTheEnginesThatWereRemoved(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    JFontMenu previousMenu = Menu.engineMenu;
    JFontMenu previousMenu2 = Menu.engineMenu2;
    Menu shown = allocate(Menu.class);
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B", "T");
      pair.choose("B", false);
      pair.choose("T", true);
      pair.save("next");
      pair.awaitPair("next", null);
      Menu.engineMenu = new JFontMenu();
      Menu.engineMenu2 = new JFontMenu();
      SwingUtilities.invokeAndWait(
          () -> {
            shown.applyEngineSwitchUiState(pair.manager.engineSwitchUiSnapshot(true));
            shown.applyEngineSwitchUiState(pair.manager.engineSwitchUiSnapshot(false));
          });
      assertEquals("[1]: next", Menu.engineMenu.getText());
      assertEquals(
          Lizzie.resourceBundle.getString("Menu.noEngine"), Menu.engineMenu2.getText());
    } finally {
      Menu.engineMenu = previousMenu;
      Menu.engineMenu2 = previousMenu2;
    }
  }

  /** A menu draws the last switch again with every saved list, whatever became of its engine. */
  @ParameterizedTest
  @CsvSource({
    "secondary off, '[2]: A', ''",
    "primary off, '', '[3]: B'",
    "secondary promoted, '[3]: B', ''",
    "secondary promoted after a failed switch, '[4]: B', ''"
  })
  void theMenusNameAnEngineOnlyInTheRoleThatItHas(
      String change, String primary, String secondary, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B", "T");
      pair.choose("T", true);
      pair.choose("A", true);
      pair.choose("B", false);
      List<EngineData> saved =
          new ArrayList<>(List.of(pair.entry("T"), pair.entry("A"), pair.entry("B")));
      if (change.endsWith("failed switch")) {
        saved.add(0, pair.failToSwitch(root, false, saved));
      }
      if (change.equals("primary off")) pair.manager.killThisEngines();
      else pair.manager.killThisEngines2();
      if (change.contains("promoted")) pair.choose("B", true);
      EngineData renamed = saved.get(saved.size() - 3);
      renamed.name = "renamed";
      pair.save(saved.toArray(EngineData[]::new));
      assertEquals(List.of(primary, secondary), pair.enginesNamedByTheMenus());
    }
  }

  /**
   * The message names the engine that is back in use, or else the one that did not start. Only an
   * engine without an entry was in use before, except in the last two cases.
   */
  @ParameterizedTest
  @CsvSource({
    "no engine, refused, T", "no engine, broken, broken",
    "removed primary, refused, T", "removed primary, broken, broken",
    "removed secondary, refused, T", "removed secondary, broken, broken",
    "listed primary, refused, A", "listed primary, broken, A"
  })
  void theMenuTellsThatASwitchFailed(
      String previous, String target, String named, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B", "T");
      boolean main = !previous.equals("removed secondary");
      if (previous.equals("no engine") || previous.equals("removed primary")) {
        pair.manager.killThisEngines();
      }
      if (previous.equals("no engine")) pair.choose("A", false);
      if (!main) pair.choose("B", false);
      EngineData broken = pair.entry("broken");
      broken.commands = root.resolve("missing").toString();
      List<EngineData> saved = new ArrayList<>(List.of(broken, pair.entry("T")));
      if (!previous.equals("removed primary")) saved.add(pair.entry("A"));
      pair.save(saved.toArray(EngineData[]::new));
      Leelaz before = main ? Lizzie.leelaz : Lizzie.leelaz2;
      assertEquals(
          previous.startsWith("listed"), pair.manager.engineList.contains(before), "the setup");
      try (Leelaz.ExclusiveGtpLifecycleReservation held =
          pair.manager.engineList.get(1).beginExclusiveGtpLifecycleReservation()) {
        assertNotNull(held);
        pair.failToSwitch(target.equals("refused") ? 1 : 0, main);
      }
      String notice =
          Lizzie.resourceBundle.getString(
              named.equals("A") ? "Menu.engineSwitchRolledBack" : "Leelaz.engineFailed");
      int slot = List.of("broken", "T", "A").indexOf(named);
      assertEquals(
          "[" + (slot + 1) + "]: " + named + "  ·  " + notice,
          pair.enginesNamedByTheMenus().get(main ? 0 : 1));
    }
  }

  /** Only its own entry goes, so nothing else changes. The message does not pass to the target. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theMessageOfAFailedSwitchEndsWithTheEngineThatItNames(
      boolean main, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B");
      pair.choose("A", true);
      pair.choose("B", false);
      EngineData broken =
          pair.failToSwitch(root, main, List.of(pair.entry("A"), pair.entry("B")));
      if (main) {
        // One that runs would be replaced. Turning it off is refused until it is back in use.
        pair.awaitPrimary("A");
        awaitCondition(
            () -> {
              pair.manager.killThisEngines();
              return EngineManager.isEmpty;
            });
      }
      pair.save(broken, pair.entry(main ? "B" : "A"));
      assertEquals(
          main ? List.of("", "[2]: B") : List.of("[2]: A", ""), pair.enginesNamedByTheMenus());
    }
  }

  /** The engine that a failed switch went back to is named until its entry is gone. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aMenuNamesNoRemovedEngineAfterAFailedSwitch(
      boolean main, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "B");
      pair.choose("A", true);
      pair.choose("B", false);
      List<EngineData> saved = new ArrayList<>(List.of(pair.entry("A"), pair.entry("B")));
      saved.add(0, pair.failToSwitch(root, main, saved));
      pair.save(saved.toArray(EngineData[]::new));
      String failed = "  ·  " + Lizzie.resourceBundle.getString("Menu.engineSwitchRolledBack");
      assertEquals(
          List.of("[2]: A" + (main ? failed : ""), "[3]: B" + (main ? "" : failed)),
          pair.enginesNamedByTheMenus());
      EngineData blank = pair.entry("blank");
      blank.commands = "";
      pair.save(blank);
      assertEquals(List.of("", ""), pair.enginesNamedByTheMenus());
    }
  }

  /**
   * T was left running in the background by a switch to U, and then its entry is removed. The
   * engines that still have an entry keep running there.
   */
  @Test
  void anEngineInTheBackgroundIsStoppedWithItsEntry(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T", "U", "V");
      Process removed = pair.runInBackground("T", "U");
      Process kept = pair.runInBackground("U", "V");
      pair.save("A", "U", "V");
      awaitCondition(() -> !removed.isAlive());
      assertTrue(kept.isAlive());
      assertTrue(processOf(Lizzie.leelaz2).isAlive());
      assertTrue(processOf(Lizzie.leelaz).isAlive());
      pair.save("A", "V");
      awaitCondition(() -> !kept.isAlive());
    }
  }

  /** The owner of its lifecycle finishes first; nothing takes the engine away from it. */
  @Test
  void anEngineThatATaskHoldsIsStoppedOnceItIsLetGo(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T", "U");
      Process removed = pair.runInBackground("T", "U");
      try (Leelaz.ExclusiveGtpLifecycleReservation held =
          pair.manager.engineList.get(1).beginExclusiveGtpLifecycleReservation()) {
        assertNotNull(held);
        pair.save("A", "U");
        assertFalse(removed.waitFor(500, TimeUnit.MILLISECONDS));
      }
      awaitCondition(() -> !removed.isAlive());
    }
  }

  /** A web trial keeps every engine without holding any reservation. */
  @Test
  void anEngineRemovedDuringAWebTrialIsStoppedAfterIt(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    AtomicBoolean trial = new AtomicBoolean();
    WebBoardManager previousWebBoard = Lizzie.webBoardManager;
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T", "U");
      Process removed = pair.runInBackground("T", "U");
      Lizzie.webBoardManager =
          new WebBoardManager() {
            @Override
            public boolean isEngineOperationExcludedByTrial() {
              return trial.get();
            }
          };
      trial.set(true);
      pair.save("A", "U");
      assertFalse(removed.waitFor(500, TimeUnit.MILLISECONDS));
      trial.set(false);
      Leelaz.webTrialEnded();
      awaitCondition(() -> !removed.isAlive());
    } finally {
      Lizzie.webBoardManager = previousWebBoard;
    }
  }

  /** The secondary stays in use without its entry, until another engine takes its place. */
  @Test
  void aSecondaryWithoutAnEntryIsStoppedWhenAnotherIsChosen(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T", "U");
      pair.choose("T", false);
      Process removed = processOf(Lizzie.leelaz2);
      pair.save("A", "U");
      assertFalse(removed.waitFor(500, TimeUnit.MILLISECONDS));
      pair.choose("U", false);
      awaitCondition(() -> !removed.isAlive());
    }
  }

  /** It is not shown in the other modes, and coming back would start it by a number it lost. */
  @ParameterizedTest
  @ValueSource(strings = {"removed later", "mode menu", "custom layout", "layout dialog"})
  void aSecondaryWithoutAnEntryIsStoppedOutsideTwoEngineMode(
      String way, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T");
      pair.choose("T", false);
      Process removed = processOf(Lizzie.leelaz2);
      if (!way.equals("removed later")) pair.save("A");
      assertTrue(removed.isAlive());
      Lizzie.frame = allocate(ModeFrame.class);
      switch (way) {
        case "removed later" -> {
          EngineManager.publishExtraMode(Lizzie.config, ExtraMode.Normal);
          pair.save("A");
        }
        case "mode menu" -> SwingUtilities.invokeAndWait(() -> Lizzie.config.toggleExtraMode(0));
        case "custom layout" -> {
          useCustomLayout();
          SwingUtilities.invokeAndWait(() -> Lizzie.frame.switchToCustomMode(1));
        }
        default -> {
          LayoutDialog dialog = LayoutDialog.open();
          assertFalse(removed.waitFor(500, TimeUnit.MILLISECONDS));
          dialog.end("confirm");
        }
      }
      assertFalse(Lizzie.config.isDoubleEngineMode());
      awaitCondition(() -> !removed.isAlive());
      assertNull(Lizzie.leelaz2);
      assertEquals(-1, EngineManager.currentEngineNo2);
    }
  }

  /** A switch of the primary ends during the preview, and that also stops removed engines. */
  @Test
  void aCancelledLayoutDialogBringsBackTheSecondaryWithoutAnEntry(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T", "U");
      pair.choose("T", false);
      Leelaz secondary = Lizzie.leelaz2;
      Process removed = processOf(secondary);
      pair.save("A", "U");
      Lizzie.frame = allocate(ModeFrame.class);
      LayoutDialog dialog = LayoutDialog.open();
      assertFalse(Lizzie.config.isDoubleEngineMode());
      pair.choose("U", true);
      assertFalse(removed.waitFor(500, TimeUnit.MILLISECONDS));
      dialog.end("cancel");
      assertTrue(Lizzie.config.isDoubleEngineMode());
      assertFalse(removed.waitFor(500, TimeUnit.MILLISECONDS));
      assertSame(secondary, Lizzie.leelaz2);
      pair.choose("A", false);
      awaitCondition(() -> !removed.isAlive());
    }
  }

  /** Goes through the frame's own mode change, without a window. */
  private static final class ModeFrame extends LizzieFrame {
    @Override
    public void setMinimumSize(java.awt.Dimension size) {}

    @Override
    public synchronized int getExtendedState() {
      return MAXIMIZED_BOTH;
    }

    @Override
    public void setBounds(int x, int y, int width, int height) {}

    @Override
    public void setHideListScrollpane(boolean visible) {}

    @Override
    public void setVarTreeVisible(boolean visible) {}

    @Override
    public void reSetLoc() {}

    @Override
    public void refreshContainer() {}

    @Override
    public void refresh() {}

    @Override
    public void repaint() {}

    @Override
    public void invalidateTrackingAnalysis() {}

    @Override
    public boolean resetMovelistFrameandAnalysisFrame() {
      return false;
    }

    @Override
    public void requestProblemListRefresh() {}

    @Override
    public void setPdaAndWrn(double pda, double wrn) {}
  }

  private static void useCustomLayout() {
    Lizzie.config.customLayout1 =
        new JSONObject()
            .put("main-frame-maxsize", false)
            .put("main-frame-position", new JSONArray(List.of(0, 0, 100, 100)));
  }

  /** The dialog for a custom layout without its window. */
  private static final class LayoutDialog extends SetCustomMode {
    private LayoutDialog() {
      super(1, false, null);
    }

    private static LayoutDialog open() throws Exception {
      LayoutDialog dialog = allocate(LayoutDialog.class);
      useCustomLayout();
      dialog.run("startPreview");
      SwingUtilities.invokeAndWait(() -> Lizzie.config.loadCustomLayout(1));
      return dialog;
    }

    private void end(String button) throws Exception {
      run(button);
    }

    private void run(String name) throws Exception {
      Method method = SetCustomMode.class.getDeclaredMethod(name);
      method.setAccessible(true);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      SwingUtilities.invokeAndWait(
          () -> {
            try {
              method.invoke(this);
            } catch (ReflectiveOperationException thrown) {
              failure.set(thrown);
            }
          });
      if (failure.get() != null) throw new AssertionError(failure.get());
    }

    @Override
    public void setVisible(boolean visible) {}
  }

  /** No window appears that could end the preview. */
  @Test
  void aLayoutDialogThatDoesNotOpenKeepsNoEngine(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T");
      pair.choose("T", false);
      Process removed = processOf(Lizzie.leelaz2);
      pair.save("A");
      Lizzie.frame = allocate(ModeFrame.class);
      Lizzie.config.customLayout1 = new JSONObject();
      LayoutDialog dialog = allocate(LayoutDialog.class);
      for (Object[] given : new Object[][] {{"index", 1}, {"isSetCustom", true}}) {
        Field field = SetCustomMode.class.getDeclaredField((String) given[0]);
        field.setAccessible(true);
        field.set(dialog, given[1]);
      }
      AssertionError failure = assertThrows(AssertionError.class, () -> dialog.run("openPreview"));
      assertInstanceOf(org.json.JSONException.class, failure.getCause().getCause());
      assertFalse(Lizzie.config.isDoubleEngineMode());
      awaitCondition(() -> !removed.isAlive());
    }
  }

  /** The switch of the primary follows the board with the secondary, without holding it. */
  @Test
  void aSecondaryWithoutAnEntryIsStoppedOnlyAfterTheSwitchThatUsesIt(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T", "U");
      pair.choose("T", false);
      Process removed = processOf(Lizzie.leelaz2);
      pair.save("A", "U");
      Files.delete(pair.state.startupGate);
      pair.request("U", true);
      awaitCondition(
          () -> Lizzie.leelaz != null && Lizzie.leelaz.oriEnginename.equals("U")
              && Lizzie.leelaz.isStarted());
      EngineManager.publishExtraMode(Lizzie.config, ExtraMode.Normal);
      pair.manager.stopRemovedEngines(); // As the frame does with the new mode.
      assertFalse(removed.waitFor(500, TimeUnit.MILLISECONDS));
      Files.writeString(pair.state.startupGate, "ready");
      pair.awaitChosen("U", true);
      awaitCondition(() -> !removed.isAlive());
    }
  }

  /** Closing the application does not wait for whoever holds the engine. */
  @Test
  void closingTheApplicationStopsAnEngineWithoutAnEntry(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T", "U");
      Process removed = pair.runInBackground("T", "U");
      try (Leelaz.ExclusiveGtpLifecycleReservation held =
          pair.manager.engineList.get(1).beginExclusiveGtpLifecycleReservation()) {
        pair.save("A", "U");
        pair.save("A");
        Process secondary = processOf(Lizzie.leelaz2);
        assertTrue(removed.isAlive() && secondary.isAlive());
        pair.manager.forceKillAllEngines();
        awaitCondition(() -> !removed.isAlive() && !secondary.isAlive());
      }
    }
  }

  /** The start of a preloaded engine began before its entry was removed, and ends after it. */
  @Test
  void anEngineThatIsBeingPreloadedIsStoppedAfterItsStart(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    CountDownLatch saved = new CountDownLatch(1);
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      pair.replaceBoth("A", "T");
      Leelaz engine = pair.manager.engineList.get(1);
      EngineManager.setInitialEnginePreloadSchedulerForTest(
          new EngineManager.InitialEnginePreloadScheduler() {
            @Override
            public Thread create(Runnable work, String name) {
              return new Thread(work, name);
            }

            @Override
            public void configure(Thread worker) {}

            @Override
            public void start(Thread worker) {
              worker.start();
              try {
                // Until this returns, the start is not complete.
                assertTrue(saved.await(10, TimeUnit.SECONDS));
              } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
              }
            }
          });
      Method preload =
          EngineManager.class.getDeclaredMethod(
              "dispatchInitialEnginePreload", Leelaz.class, int.class);
      preload.setAccessible(true);
      Thread starter =
          new Thread(
              () -> {
                try {
                  preload.invoke(pair.manager, engine, 1);
                } catch (ReflectiveOperationException failure) {
                  throw new AssertionError(failure);
                }
              });
      starter.start();
      awaitCondition(engine::isStarted);
      Process removed = processOf(engine);
      pair.save("A");
      assertFalse(removed.waitFor(500, TimeUnit.MILLISECONDS));
      saved.countDown();
      awaitCondition(() -> !removed.isAlive());
      starter.join();
    } finally {
      saved.countDown();
      EngineManager.setInitialEnginePreloadSchedulerForTest(null);
    }
  }

  private static Process processOf(Leelaz engine) throws ReflectiveOperationException {
    return (Process) getLeelazField(engine, "process");
  }

  /** The user looks at P and S side by side; any other entry is not started. */
  private static final class RunningPair implements AutoCloseable {
    private final BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    private final UpdateEnginesState state = new UpdateEnginesState(19, 19, true);
    private final TrustedUpdateEngineManager manager = state.manager;
    private final String command;

    /** What the engine menus say after a list was saved; empty for no engine. */
    private List<String> enginesNamedByTheMenus() throws Exception {
      JFontMenu previousMenu = Menu.engineMenu;
      JFontMenu previousMenu2 = Menu.engineMenu2;
      Menu shown = allocate(Menu.class);
      try {
        Menu.engineMenu = new JFontMenu();
        Menu.engineMenu2 = new JFontMenu();
        SwingUtilities.invokeAndWait(
            () -> {
              shown.applyEngineSwitchUiState(manager.engineSwitchUiSnapshot(true));
              shown.applyEngineSwitchUiState(manager.engineSwitchUiSnapshot(false));
            });
        String none = Lizzie.resourceBundle.getString("Menu.noEngine");
        return Stream.of(Menu.engineMenu, Menu.engineMenu2)
            .map(menu -> menu.getText().equals(none) ? "" : menu.getText())
            .toList();
      } finally {
        Menu.engineMenu = previousMenu;
        Menu.engineMenu2 = previousMenu2;
      }
    }

    /** Puts an entry that cannot start before {@code saved} and has a switch to it fail. */
    private EngineData failToSwitch(Path root, boolean main, List<EngineData> saved)
        throws Exception {
      EngineData broken = entry("broken");
      broken.commands = root.resolve("missing").toString();
      List<EngineData> all = new ArrayList<>(saved);
      all.add(0, broken);
      save(all.toArray(EngineData[]::new));
      failToSwitch(0, main);
      return broken;
    }

    private void failToSwitch(int index, boolean main) throws Exception {
      manager.switchEngine(index, main);
      awaitCondition(
          () ->
              manager.engineSwitchUiSnapshot(main).phase()
                  == EngineManager.EngineSwitchUiPhase.FAILED);
    }

    private RunningPair(Path root, String... names) throws Exception {
      state.install();
      try {
        command = Utils.getEngineData().get(0).commands;
        Files.writeString(state.startupGate, "ready");
        state.releaseBoardFence();
        state.releaseCatchUp();
        LizzieFrame.boardRenderer = new BoardRenderer(false);
        Config config = ConfigTestHelper.createForTests(root);
        config.extraMode = ExtraMode.Double_Engine;
        config.uiConfig = new JSONObject();
        config.leelazConfig = new JSONObject().put("engine-settings-list", new JSONArray());
        config.config = new JSONObject();
        Lizzie.config = config;
        List<Leelaz> engines = new ArrayList<>();
        for (String name : names) {
          if (name.equals("P")) {
            EngineManager.currentEngineNo = engines.size();
            engines.add(state.previousForegroundEngine);
          } else if (name.equals("S")) {
            EngineManager.currentEngineNo2 = engines.size();
            engines.add(state.previousSecondaryEngine);
          } else {
            engines.add(manager.createUnstartedEngine(entry(name)));
          }
        }
        SwingUtilities.invokeAndWait(
            () -> {
              Utils.saveEngineSettings(entries(names));
              // The refresh that this save asks for follows on this thread and keeps these engines.
              for (int i = 0; i < names.length; i++) runEntry(engines.get(i), names[i]);
              manager.engineList = engines;
            });
        SwingUtilities.invokeAndWait(() -> {});
        assertSame(state.previousForegroundEngine, Lizzie.leelaz);
        assertSame(state.previousSecondaryEngine, Lizzie.leelaz2);
        assertEquals(names.length, manager.engineList.size());
      } catch (Exception | Error failure) {
        closeAfter(failure, this);
        throw failure;
      }
    }

    /** Engines by their names, filled as they are created. S and B wait for the test to start. */
    private Map<String, OrderedStartLeelaz> orderStarts() {
      Map<String, OrderedStartLeelaz> created = new java.util.concurrent.ConcurrentHashMap<>();
      manager.engineFactory =
          entry -> {
            OrderedStartLeelaz engine = new OrderedStartLeelaz(entry.commands);
            if (!List.of("S", "B").contains(entry.name)) engine.mayStart.countDown();
            created.put(entry.name, engine);
            return engine;
          };
      return created;
    }

    /** The start of B, the second entry, waits for the test. */
    private Thread requestHeldSecondary(String how, OrderedStartLeelaz started) throws Exception {
      return requestHeldSecondary(how, started, () -> {});
    }

    private Thread requestHeldSecondary(
        String how, OrderedStartLeelaz started, Runnable beforeRequest) throws Exception {
      if (how.equals("in place of another")) choose("C", false);
      if (how.equals("restarted")) {
        started.mayStart.countDown();
        choose("B", false);
        started.holdNextStart();
      }
      beforeRequest.run();
      Thread request =
          new Thread(
              () -> {
                if (how.equals("restarted")) manager.reStartEngine2();
                else manager.switchEngine(1, false);
              });
      request.start();
      assertTrue(started.startRequested.await(10, TimeUnit.SECONDS));
      assertSame(started, Lizzie.leelaz2);
      return request;
    }

    /**
     * Until the engines have what the board had queued. They log what they read, so only then are the
     * commands before it counted. The command must be a new one, and so many engines share the log.
     */
    private void settle(String command, int engines) throws Exception {
      restoreQueue().submit(() -> {}).get(20, TimeUnit.SECONDS);
      Lizzie.leelaz.sendCommand(command);
      awaitCondition(() -> timesSent(command) == engines);
    }

    private static java.util.concurrent.ExecutorService restoreQueue() throws Exception {
      Field queue = Board.class.getDeclaredField("HISTORY_RESTORE_EXECUTOR");
      queue.setAccessible(true);
      return (java.util.concurrent.ExecutorService) queue.get(null);
    }

    /** Asks again only after a refusal, so that the engine gets one request. */
    private static void askUntilAccepted(java.util.concurrent.Callable<Boolean> request)
        throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!request.call()) {
        assertTrue(System.nanoTime() < deadline, "the request was never accepted");
        Thread.sleep(5);
      }
    }

    /** What the primary was told and asked for, in order, since it was last given a board anew. */
    private List<String> movesSentSinceTheLastClear() throws IOException {
      return movesSentSinceTheLastClear(state.commandLog);
    }

    private static List<String> movesSentSinceTheLastClear(Path log) throws IOException {
      List<String> sent =
          Files.readAllLines(log).stream()
              .map(line -> line.replaceFirst("^\\d+ ", ""))
              .toList();
      return sent.subList(sent.lastIndexOf("clear_board") + 1, sent.size()).stream()
          .filter(line -> line.startsWith("play ") || line.startsWith("genmove "))
          .toList();
    }

    private String lastKomiSent() throws IOException {
      return Files.readAllLines(state.commandLog).stream()
          .map(line -> line.replaceFirst("^\\d+ ", ""))
          .filter(line -> line.startsWith("komi "))
          .reduce((earlier, later) -> later)
          .orElse("");
    }

    /** Whether an analysis was asked for after this command, with no other board in between. */
    private static boolean analyzesAfter(Path log, String command) {
      try {
        List<String> sent =
            Files.readAllLines(log).stream().map(line -> line.replaceFirst("^\\d+ ", "")).toList();
        int last = sent.lastIndexOf(command);
        return last >= 0
            && last >= sent.lastIndexOf("clear_board")
            && sent.subList(last + 1, sent.size()).stream()
                .anyMatch(line -> line.startsWith("lz-analyze "));
      } catch (IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
    }

    private long timesSent(String command) {
      return timesSent(state.commandLog, command);
    }

    private static long timesSent(Path log, String command) {
      try (Stream<String> sent = Files.lines(log)) {
        return sent.filter(line -> line.replaceFirst("^\\d+ ", "").equals(command)).count();
      } catch (IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
    }

    private EngineData entry(String name) {
      EngineData entry = new EngineData();
      entry.id = entry.name = name;
      entry.commands = command;
      entry.width = entry.height = 19;
      entry.komi = 7.5F;
      return entry;
    }

    private ArrayList<EngineData> entries(String... names) {
      ArrayList<EngineData> entries = new ArrayList<>();
      for (String name : names) entries.add(entry(name));
      return entries;
    }

    private void save(String... names) throws Exception {
      save(entries(names).toArray(EngineData[]::new));
    }

    /** Also asks for the refresh, which follows on the event thread. */
    private void save(EngineData... entries) throws Exception {
      SwingUtilities.invokeAndWait(
          () -> Utils.saveEngineSettings(new ArrayList<>(List.of(entries))));
      SwingUtilities.invokeAndWait(() -> {});
    }

    private void chooseKomi(double komi) {
      Lizzie.leelaz.komi(komi);
      state.board.getHistory().getGameInfo().changeKomi();
    }

    private String lastBoardSizeSent() throws IOException {
      return lastSent("boardsize ");
    }

    private String lastSent(String kind) throws IOException {
      return Files.readAllLines(state.commandLog).stream()
          .filter(command -> command.contains(kind))
          .map(command -> command.replaceFirst("^\\d+ ", ""))
          .reduce(null, (earlier, later) -> later);
    }

    private void awaitPrimary(String name) throws Exception {
      awaitCondition(
          () ->
              Lizzie.leelaz != null
                  && Lizzie.leelaz.oriEnginename.equals(name)
                  && Lizzie.leelaz.isStarted()
                  && Lizzie.leelaz.isLoaded()
                  && !EngineManager.isEmpty
                  && manager.engineList.indexOf(Lizzie.leelaz) == EngineManager.currentEngineNo
                  && !Lizzie.leelaz.hasExclusiveGtpWorkInProgress()
                  && !isBeingSynchronized(Lizzie.leelaz)
                  && !isStarting());
    }

    /** Until a start is over it keeps the list, and a switch may be refused. */
    private boolean isStarting() {
      try {
        Method keeps = EngineManager.class.getDeclaredMethod("engineStartKeepsCatalog");
        keeps.setAccessible(true);
        return (boolean) keeps.invoke(manager);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    }

    /** The reservation is free for a moment between two rounds, with the board of the first one. */
    private static boolean isBeingSynchronized(Leelaz engine) {
      try {
        return getLeelazField(engine, "initialEngineSyncAdmission") != null;
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    }

    /** P and S take no commands, so an engine can only be chosen beside others. */
    private void replaceBoth(String... names) throws Exception {
      save(names);
      awaitPair(names[0], null);
    }

    private void choose(String name, boolean main) throws Exception {
      request(name, main);
      awaitChosen(name, main);
    }

    private void request(String name, boolean main) throws Exception {
      List<String> listed = manager.engineList.stream().map(e -> e.oriEnginename).toList();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      // Refused until the start before it has given up the list.
      while (!manager.switchEngineIfAvailable(listed.indexOf(name), main)) {
        assertTrue(System.nanoTime() < deadline, "the switch was refused");
        Thread.sleep(5L);
      }
    }

    private void awaitChosen(String name, boolean main) throws Exception {
      awaitCondition(
          () -> {
            Leelaz engine = main ? Lizzie.leelaz : Lizzie.leelaz2;
            EngineManager.EngineSwitchUiSnapshot shown = manager.engineSwitchUiSnapshot(main);
            return shown.phase() == EngineManager.EngineSwitchUiPhase.ACTIVE
                && shown.targetName().equals(name)
                && engine != null
                && engine.isLoaded()
                && !engine.hasExclusiveGtpWorkInProgress()
                && !isStarting();
          });
    }

    /** Uses an engine as the secondary, and then another one in its place. */
    private Process runInBackground(String name, String next) throws Exception {
      if (Lizzie.leelaz2 == null) choose(name, false);
      assertEquals(name, Lizzie.leelaz2.oriEnginename);
      Process process = processOf(Lizzie.leelaz2);
      choose(next, false);
      assertTrue(process.isAlive());
      return process;
    }

    private void awaitPair(String primary, String secondary) throws Exception {
      awaitPrimary(primary);
      if (secondary == null) {
        assertNull(Lizzie.leelaz2);
        assertEquals(-1, EngineManager.currentEngineNo2);
        return;
      }
      assertSame(manager.engineList.get(EngineManager.currentEngineNo2), Lizzie.leelaz2);
      assertEquals(secondary, Lizzie.leelaz2.oriEnginename);
      assertTrue(Lizzie.leelaz2.isStarted() && Lizzie.leelaz2.isLoaded());
    }

    /** Only an engine in use may run without an entry. The cleanup would hide any other. */
    @Override
    public void close() throws Exception {
      java.util.function.Supplier<List<String>> left =
          () ->
              manager.createdEngines.stream()
                  .filter(engine -> engine != Lizzie.leelaz && engine != Lizzie.leelaz2)
                  .filter(engine -> !manager.engineList.contains(engine) && engine.isStarted())
                  .map(engine -> engine.oriEnginename)
                  .toList();
      try {
        awaitCondition(() -> left.get().isEmpty(), () -> "still running: " + left.get());
        // All tests share the queue, and a restore whose engine has ended holds it for seconds. The
        // restore of the primary is queued only when the one of the secondary ends.
        awaitCondition(
            () -> {
              Leelaz primary = Lizzie.leelaz;
              return !isStarting() && (primary == null || !primary.awaitsMissedMoves());
            },
            () -> "a restore of the pair did not end",
            20);
        restoreQueue().submit(() -> {}).get(20, TimeUnit.SECONDS);
      } finally {
        try {
          // The end of a game saves it into the folder of the test, on a thread of its own.
          featurecat.lizzie.gui.SgfSaveCoordinator.pendingSaves()
              .handle((saved, failure) -> null)
              .get(20, TimeUnit.SECONDS);
        } finally {
          state.restore();
          LizzieFrame.boardRenderer = previousRenderer;
        }
      }
    }
  }

  /** An engine is chosen the moment the start after a save lets go of A. */
  @ParameterizedTest
  @CsvSource({"A, true", "A, false", "B, true", "B, false"})
  void anEngineChosenAsAStartLetsGoStaysInUse(
      String name, boolean fast, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    CountDownLatch released = new CountDownLatch(1);
    CountDownLatch chosen = new CountDownLatch(1);
    try (RunningPair pair = new RunningPair(root, "P", "S")) {
      Lizzie.config.fastChange = fast;
      pair.manager.beforeReplacementStart =
          () -> {
            try {
              ((Leelaz.LifecycleCompletionClaim)
                      getLeelazField(Lizzie.leelaz, "lifecycleCompletionClaim"))
                  .runAfterEndpointRelease(
                      () -> {
                        released.countDown();
                        awaitLatch(chosen);
                      });
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          };
      pair.save("A", "B");
      awaitLatch(released);
      Leelaz started = Lizzie.leelaz;
      Process process = processOf(started);
      long before = Lizzie.capturePrimaryEngineGeneration(started);
      pair.request(name, true);
      awaitCondition(() -> Lizzie.capturePrimaryEngineGeneration(started) != before);
      chosen.countDown();
      pair.awaitChosen(name, true);
      assertEquals(name, Lizzie.leelaz.oriEnginename);
      awaitEngineStartupReady();
      // With quick switching A keeps running, chosen again or in the background.
      if (fast) assertTrue(started.isStarted() && process.isAlive());
    } finally {
      chosen.countDown();
    }
  }

  /** Nobody else closes what a constructor has set up before it failed. */
  private static void closeAfter(Throwable failure, AutoCloseable unfinished) {
    try {
      unfinished.close();
    } catch (Exception | Error unclosed) {
      failure.addSuppressed(unclosed);
    }
  }

  /** The user plays against A. An engine thinks until the test tells it its move. */
  private static final class PairGame implements AutoCloseable {
    private final featurecat.lizzie.gui.WinrateGraph previousGraph = LizzieFrame.winrateGraph;
    private final BoardRenderer previousRenderer2 = LizzieFrame.boardRenderer2;
    private final RunningPair pair;
    private final Path directory;
    private final Map<String, OrderedStartLeelaz> created;
    private final List<Object> failedStarts = new CopyOnWriteArrayList<>();

    /** B is the entry for the secondary and C the other one, for either place. */
    private PairGame(Path root, String program, String secondary) throws Exception {
      directory = Files.createDirectories(root.resolve("engines"));
      pair = new RunningPair(root, "P", "S");
      created = pair.orderStarts();
      try {
        LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
        LizzieFrame.boardRenderer2 = new BoardRenderer(false);
        PairGameFrame frame = allocate(PairGameFrame.class);
        frame.withoutHandicapStones = new CopyOnWriteArrayList<>();
        Lizzie.frame = frame;
        LizzieFrame.menu.byoyomiTime = new JFontLabel();
        Lizzie.board = new PairGameBoard();
        Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
        List<EngineData> entries = new ArrayList<>();
        for (String name : List.of("A", "B", "C")) {
          EngineData entry = pair.entry(name);
          String java = pair.command.substring(0, pair.command.indexOf(" -cp "));
          String classes = pair.command.substring(java.length() + 5).split(" ")[0];
          entry.commands =
              java + " -cp " + classes + " " + GameGtpFixture.class.getName() + " \"" + directory
                  + "\" " + name + " " + program;
          entries.add(entry);
        }
        pair.save(entries.toArray(EngineData[]::new));
        pair.awaitPair("A", null);
        created.get("B").mayStart.countDown();
        if (secondary != null) pair.choose(secondary, false);
        SwingUtilities.invokeAndWait(
            () -> {
              Lizzie.frame.playerIsBlack = true;
              Lizzie.frame.allowPlaceStone = true;
              Lizzie.frame.isPlayingAgainstLeelaz = true;
            });
      } catch (Exception | Error failure) {
        closeAfter(failure, this);
        throw failure;
      }
    }

    /** The user stops the game and begins one as Black, without a clock. */
    private void startsAgain(int handicap) throws Exception {
      startsAgain(handicap, true, false);
    }

    private void startsAgain(int handicap, boolean asBlack, boolean clock) throws Exception {
      startsAgain(handicap, asBlack, clock, false);
    }

    private void startsAgain(int handicap, boolean asBlack, boolean clock, boolean chosenForIt)
        throws Exception {
      Method start =
          LizzieFrame.class.getDeclaredMethod(
              "startNewGameWith",
              Leelaz.class,
              boolean.class,
              featurecat.lizzie.analysis.GameInfo.class,
              int.class,
              boolean.class);
      start.setAccessible(true);
      Lizzie.config.genmoveGameNoTime = !clock;
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Leelaz.isGamePaused = false;
            Lizzie.leelaz.isThinking = false;
            featurecat.lizzie.analysis.GameInfo info = new featurecat.lizzie.analysis.GameInfo();
            try {
              start.invoke(Lizzie.frame, Lizzie.leelaz, chosenForIt, info, handicap, asBlack);
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          });
    }

    /** The engine plays the first move that its analysis names. */
    private void beginsByAnalysis(boolean userIsBlack) {
      try {
        LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      } catch (Exception failure) {
        throw new AssertionError(failure);
      }
      LizzieFrame.toolbar.chkAutoPlayBlack = new javax.swing.JCheckBox("", !userIsBlack);
      LizzieFrame.toolbar.chkAutoPlayWhite = new javax.swing.JCheckBox("", userIsBlack);
      LizzieFrame.toolbar.chkAutoPlayTime = new javax.swing.JCheckBox();
      LizzieFrame.toolbar.chkAutoPlayPlayouts = new javax.swing.JCheckBox();
      LizzieFrame.toolbar.chkAutoPlayFirstPlayouts = new javax.swing.JCheckBox("", true);
      LizzieFrame.toolbar.txtAutoPlayFirstPlayouts = new javax.swing.JTextField("1");
      LizzieFrame.toolbar.isAutoPlay = true;
      Lizzie.config.analyzeBlack = true;
      Lizzie.config.analyzeWhite = true;
      Lizzie.config.playponder = true;
      Lizzie.config.anaGameResignMove = 100;
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
      Lizzie.frame.playerIsBlack = userIsBlack;
      Lizzie.leelaz.ponder();
    }

    /** A plays Black against C. */
    private void startsAnEngineGame(boolean genmove) throws Exception {
      startsAnEngineGame(genmove, start -> {});
    }

    private void startsAnEngineGame(
        boolean genmove, Consumer<featurecat.lizzie.enginegame.EngineGameParsedStart.Builder> more)
        throws Exception {
      if (!genmove) {
        for (String engine : List.of("A", "C")) {
          Path analysis = GameGtpFixture.analysis(directory, engine);
          if (!Files.exists(analysis)) Files.createFile(analysis);
        }
      }
      Lizzie.engineGame.replaceChromeForTest(transition -> {});
      Lizzie.engineGame.installMatchRulesConsentForTest(decision -> true);
      AtomicReference<Object> accepted = new AtomicReference<>();
      SwingUtilities.invokeAndWait(() -> accepted.set(accepts(genmove, more)));
      assertInstanceOf(featurecat.lizzie.enginegame.Acceptance.Accepted.class, accepted.get());
    }

    /** To be called on the event thread. */
    private Object accepts(
        boolean genmove,
        Consumer<featurecat.lizzie.enginegame.EngineGameParsedStart.Builder> more) {
      var start =
          featurecat.lizzie.enginegame.EngineGameParsedStart.builder()
              .first(participant(0))
              .second(participant(2))
              .genmove(genmove)
              .visitLimitEnabled(!genmove)
              .firstVisits(10)
              .secondVisits(10)
              .matchRules(KataGoRules.parse("chinese").orElseThrow())
              .autosave(false);
      more.accept(start);
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      return Lizzie.engineGame.accept(
          featurecat.lizzie.enginegame.EngineGameBatchSpecFactory.from(start.build()),
          new featurecat.lizzie.enginegame.StartObserver() {
            @Override
            public void playing() {}

            @Override
            public void startFailed(featurecat.lizzie.enginegame.StartFailure failure) {
              failedStarts.add(failure);
            }
          });
    }

    /** The engines of an engine game choose these moves, from number {@code from} on. */
    private void enginesPlay(
        List<String> moves, int from, org.junit.jupiter.api.function.ThrowingSupplier<?> beforeLast)
        throws Exception {
      // Until then the app does not take the one line in which an analysing engine names its move.
      awaitCondition(() -> Lizzie.engineGame.current().playing(), this::toString, 15);
      boolean genmove = !Files.exists(GameGtpFixture.analysis(directory, "A"));
      for (int i = from; i < moves.size(); i++) {
        String engine = i % 2 == 0 ? "A" : "C";
        String other = i % 2 == 0 ? "C" : "A";
        String before = i == from ? null : (i % 2 == 0 ? "W " : "B ") + moves.get(i - 1);
        if (genmove) awaitAsked(engine, (i - from) / 2 + 1);
        else awaitAnalysisAfter(engine, before);
        // The other one is still told to stop. A reply before that would end the game.
        if (i > from) awaitCondition(() -> wasToldToStop(other));
        try {
          if (i == moves.size() - 1) beforeLast.get();
        } catch (Throwable failure) {
          throw new AssertionError(failure);
        }
        replies(engine, moves.get(i));
      }
    }

    private boolean isEngineGameOn() {
      return !(Lizzie.engineGame.current()
          instanceof featurecat.lizzie.enginegame.EngineGameSnapshot.Idle);
    }

    private void awaitNoEngineGame() throws InterruptedException {
      awaitCondition(() -> !isEngineGameOn(), () -> "still playing, " + this, 15);
    }

    /** The first {@code count} of these moves, which Black begins. */
    private static String stones(List<String> moves, int count) {
      Map<String, String> stones = new java.util.TreeMap<>();
      for (int i = 0; i < count; i++) {
        if (!moves.get(i).equals("pass")) stones.put(moves.get(i), i % 2 == 0 ? "B" : "W");
      }
      return stones.toString();
    }

    private void isTakenBack(List<String> moves, int from) throws Exception {
      isTakenBack(moves, from, from);
    }

    /** From the position after {@code from} moves, one by one. */
    private void isTakenBack(List<String> moves, int from, int count) throws Exception {
      awaitEverywhere(stones(moves, from));
      for (int left = from - 1; left >= from - count; left--) {
        takeBack(1);
        awaitEverywhere(stones(moves, left));
      }
    }

    private featurecat.lizzie.enginegame.EngineParticipantIdentity participant(int entry) {
      Leelaz engine = pair.manager.engineList.get(entry);
      return new featurecat.lizzie.enginegame.EngineParticipantIdentity(
          engine.oriEngineCommand, engine.oriEnginename);
    }

    /** What the button in the menu does. */
    private void presses(String button) throws Exception {
      for (String name : List.of("doubleMenuPauseGame", "resourceBundle")) {
        Field field = featurecat.lizzie.gui.Menu.class.getDeclaredField(name);
        field.setAccessible(true);
        if (field.get(LizzieFrame.menu) != null) continue;
        field.set(
            LizzieFrame.menu,
            name.equals("resourceBundle") ? Lizzie.resourceBundle : new JFontButton());
      }
      Method press = featurecat.lizzie.gui.Menu.class.getDeclaredMethod(button);
      press.setAccessible(true);
      SwingUtilities.invokeAndWait(
          () -> {
            try {
              press.invoke(LizzieFrame.menu);
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          });
    }

    private void userPlays(int x, int y) throws Exception {
      SwingUtilities.invokeAndWait(() -> Lizzie.board.place(x, y, Stone.BLACK));
    }

    /** Requested on a thread of its own, as an engine may keep the switch waiting. */
    private void change(Runnable request) {
      new Thread(request, "change of the engines").start();
    }

    private void replies(String engine, String move) throws IOException {
      Path written = Files.writeString(directory.resolve(engine + ".next"), move);
      Files.move(written, GameGtpFixture.reply(directory, engine));
    }

    private List<String> told(String engine, String command) {
      try {
        Path log = GameGtpFixture.log(directory, engine);
        if (!Files.exists(log)) return List.of();
        return Files.readAllLines(log).stream().filter(line -> line.contains(command)).toList();
      } catch (IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
    }

    private String lastTold(Leelaz engine) {
      List<String> told = told(engine.oriEnginename, "");
      return told.isEmpty() ? "" : told.get(told.size() - 1);
    }

    /** How often the engine was told so, once it has read all that was sent to it until now. */
    private int toldBeforeNow(String engine, String command) throws InterruptedException {
      created.get(engine).sendCommand("known_command");
      awaitCondition(
          () -> !told(engine, "known_command").isEmpty(),
          () -> engine + " does not read, " + this,
          15);
      return told(engine, command).size();
    }

    /** The end of the turn of an engine in an engine game. */
    private boolean wasToldToStop(String engine) {
      List<String> told = told(engine, "");
      return !told.isEmpty() && List.of("name", "stop").contains(told.get(told.size() - 1));
    }

    /** The engine analyses the position after this move of the other one, or the first position. */
    private void awaitAnalysisAfter(String engine, String move) throws InterruptedException {
      awaitCondition(
          () -> {
            List<String> told = told(engine, "");
            int last = told.size() - 1;
            return last > 0
                && told.get(last).split(" ")[0].endsWith("analyze")
                && (move == null || told.get(last - 1).equals("play " + move));
          },
          () -> engine + " does not analyse, " + this + told(engine, "") + failedStarts,
          15);
    }

    private int timesAsked(String engine) {
      return told(engine, "genmove").size();
    }

    /** The engine may have to start first, which takes a while on a busy machine. */
    private void awaitAsked(String engine, int times) throws InterruptedException {
      awaitCondition(
          () -> timesAsked(engine) == times,
          () -> engine + " was asked " + timesAsked(engine) + " times, " + this,
          15);
    }

    /** The restore has written behind the request, which the engine is still busy with. */
    private void awaitRestoreBehindTheRequest(Leelaz engine, Runnable change) throws Exception {
      int before = commandsSent(engine);
      change(change);
      awaitCondition(() -> commandsSent(engine) > before, () -> "nothing was sent");
    }

    /** Those that wait for the reply of the engine included. */
    private static int commandsSent(Leelaz engine) {
      try {
        return (int) getLeelazField(engine, "cmdNumber")
            + ((java.util.Collection<?>) getLeelazField(engine, "cmdQueue")).size();
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    }

    private static String shown() {
      Map<String, String> stones = new java.util.TreeMap<>();
      Stone[] all = Lizzie.board.getHistory().getStones();
      for (int i = 0; i < all.length; i++) {
        if (all[i] == Stone.EMPTY) continue;
        int[] at = Board.getCoord(i);
        stones.put(Board.convertCoordinatesToName(at[0], at[1]), all[i].isBlack() ? "B" : "W");
      }
      return stones.toString();
    }

    private String known(Leelaz engine) {
      return known(engine.oriEnginename);
    }

    private String known(String engine) {
      try {
        return Files.readString(GameGtpFixture.position(directory, engine));
      } catch (IOException failure) {
        return failure.toString();
      }
    }

    /** The board and the engines that run come to these stones, and stay there. */
    private void awaitEverywhere(String stones) throws Exception {
      java.util.function.BooleanSupplier settled =
          () ->
              Lizzie.leelaz != null
                  && Lizzie.leelaz.isLoaded()
                  && !Lizzie.leelaz.hasExclusiveGtpWorkInProgress()
                  && shown().equals(stones)
                  && known(Lizzie.leelaz).equals(stones)
                  && (Lizzie.leelaz.activeComparisonEngine() == null
                      || !Lizzie.leelaz2.isLoaded()
                      || known(Lizzie.leelaz2).equals(stones));
      // Each round of a restore clears the engines again, so it takes some time to be sure.
      long[] since = {System.nanoTime()};
      awaitCondition(
          () -> {
            if (!settled.getAsBoolean()) since[0] = System.nanoTime();
            return System.nanoTime() - since[0] > TimeUnit.MILLISECONDS.toNanos(200);
          },
          () -> "expected " + stones + ", " + this,
          15);
      SwingUtilities.invokeAndWait(() -> {});
      assertTrue(settled.getAsBoolean(), () -> "did not stay at " + stones + ", " + this);
    }

    /** The engines that have ended by an error of their own. */
    private String failures() {
      StringBuilder failures = new StringBuilder();
      for (String name : created.keySet()) {
        Path failure = GameGtpFixture.failure(directory, name);
        try {
          if (Files.exists(failure)) {
            failures.append(", ").append(name).append(" failed: ").append(Files.readString(failure));
          }
        } catch (IOException unreadable) {
          failures.append(", ").append(unreadable);
        }
      }
      return failures.toString();
    }

    @Override
    public String toString() {
      if (Lizzie.leelaz == null) return "board " + shown() + ", no primary" + failures();
      return "board "
          + shown()
          + ", primary "
          + Lizzie.leelaz.oriEnginename
          + " "
          + known(Lizzie.leelaz)
          + (Lizzie.leelaz2 == null
              ? ""
              : ", secondary " + Lizzie.leelaz2.oriEnginename + " " + known(Lizzie.leelaz2))
          + failures();
    }

    @Override
    public void close() throws Exception {
      try {
        // The pair is closed in any case, or its engines stay in use for all later tests.
        try (pair) {
          Lizzie.frame.isPlayingAgainstLeelaz = false;
          Lizzie.engineGame.stop();
          // All restores share a thread, which would wait for the reply of an engine that is closed.
          for (OrderedStartLeelaz engine : created.values()) {
            awaitCondition(
                () ->
                    !isBeingRestored(engine)
                        && !(engine.holdsUnusedMove
                            && engine == Lizzie.leelaz
                            && engine.isStarted()
                            && engine.isLoaded()),
                () -> "still being restored, " + this,
                10);
          }
        }
      } finally {
        Lizzie.engineGame.resetForTest();
        EngineManager.resetEngineGameTransactionStateForTest();
        LizzieFrame.winrateGraph = previousGraph;
        LizzieFrame.boardRenderer2 = previousRenderer2;
      }
    }
  }

  private static final class PairGameBoard extends Board {
    private PairGameBoard() throws ReflectiveOperationException {
      Field tip = Board.class.getDeclaredField("neverPassedInGame");
      tip.setAccessible(true);
      tip.setBoolean(this, false);
    }

    /** Once, when the engine that a failed restart leaves behind is found to lack the board. */
    private volatile Runnable onGivingUpTheOtherEngine;

    @Override
    public boolean isEngineAlignmentPending() {
      Runnable once = onGivingUpTheOtherEngine;
      if (once != null && isGivingUpTheOtherEngine(Thread.currentThread())) {
        onGivingUpTheOtherEngine = null;
        once.run();
      }
      return super.isEngineAlignmentPending();
    }

    private static boolean isGivingUpTheOtherEngine(Thread thread) {
      return java.util.Arrays.stream(thread.getStackTrace())
          .anyMatch(frame -> frame.getMethodName().equals("mirrorRestoreEnded"));
    }

    @Override
    public void setMovelistAll() {}

    @Override
    public void clearAfterMove() {}

    /** Once, when a restart has sent the board, before it leaves the engines to anybody else. */
    private volatile Runnable onceSentByARestart;

    private void sentByARestart() {
      Runnable once = onceSentByARestart;
      onceSentByARestart = null;
      if (once != null) once.run();
    }

    @Override
    public void resendMoveToEngine(
        Leelaz engine,
        boolean loadEngine,
        ExactSnapshotEngineRestore.PreparedRestore preparedRestore) {
      super.resendMoveToEngine(engine, loadEngine, preparedRestore);
      sentByARestart();
    }

    @Override
    public void resendMoveToEngineFromRoot(
        Leelaz engine,
        Leelaz mirror,
        boolean loadEngine,
        boolean isEngineGame,
        ArrayList<featurecat.lizzie.rules.Movelist> moves,
        Double komi) {
      super.resendMoveToEngineFromRoot(engine, mirror, loadEngine, isEngineGame, moves, komi);
      sentByARestart();
    }
  }

  /** From its start until its engines have their own parameters back. The game goes on meanwhile. */
  @ParameterizedTest
  @CsvSource({"analysis, false", "analysis, true", "genmove, false", "genmove, true"})
  void aWebTrialDoesNotEnterAnEngineGame(
      String mode, boolean two, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    WebBoardManager previousManager = Lizzie.webBoardManager;
    EngineFollowController previousController = Lizzie.engineFollowController;
    boolean genmove = mode.equals("genmove");
    List<String> played = List.of("C17", "Q16", "D16", "pass", "pass");
    try (PairGame game = new PairGame(root, "KataGo", two ? "B" : null)) {
      EngineFollowController controller = new EngineFollowController(new LeelazEngineCommandSink());
      WebBoardManager manager = new WebBoardManager();
      manager.setEngineFollowController(controller);
      Lizzie.engineFollowController = controller;
      Lizzie.webBoardManager = manager;
      AtomicBoolean fails = new AtomicBoolean(true);
      game.pair.manager.saveWriter =
          (path, text, sgf) -> {
            if (fails.get()) throw new IOException("controlled failure of the save");
          };
      game.awaitEverywhere("{}");
      game.startsAnEngineGame(genmove, start -> start.autosave(true));
      assertFalse(entersATrial(manager), "at the start");
      awaitCondition(() -> Lizzie.engineGame.current().playing(), game::toString, 15);
      assertFalse(entersATrial(manager), "while the engines play");
      game.enginesPlay(played, 0, () -> null);
      awaitCondition(() -> game.pair.manager.saveFailures > 0, game::toString, 15);
      assertFalse(entersATrial(manager), "before the game is saved");

      Leelaz other = game.created.get("C");
      Path hold = GameGtpFixture.hold(game.directory, "C");
      if (!genmove) Files.writeString(hold, "kata-set-params");
      fails.set(false);
      assertTrue(game.pair.manager.retryEngineGameSave().get(15, TimeUnit.SECONDS));
      if (!genmove) {
        awaitCondition(
            () -> game.lastTold(other).startsWith("kata-set-params"), game::toString, 15);
        assertFalse(entersATrial(manager), "while the parameters are restored");
        Files.delete(hold);
      }
      awaitCondition(
          () -> !featurecat.lizzie.gui.EngineGameDesktop.batchActive(), game::toString, 15);
      awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending(), game::toString, 15);

      List<String> shown = new ArrayList<>(List.of(Lizzie.leelaz.oriEnginename));
      if (two) {
        // The start of the game has ended the second engine.
        shown.add(shown.contains("A") ? "C" : "A");
        game.pair.choose(shown.get(1), false);
        game.awaitEverywhere(PairGame.stones(played, played.size()));
      }
      List<Integer> before =
          shown.stream().map(name -> game.told(name, "clear_board").size()).toList();
      awaitCondition(() -> entersATrial(manager), () -> "refused after the game, " + game, 15);
      controller.awaitIdle();
      for (int i = 0; i < shown.size(); i++) {
        assertEquals(before.get(i) + 1, game.told(shown.get(i), "clear_board").size(), shown.get(i));
      }
      game.awaitEverywhere(PairGame.stones(played, played.size()));
      manager.exitTrial("visitor");
      awaitCondition(() -> !manager.isEngineOperationExcludedByTrial(), game::toString, 15);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    } finally {
      Lizzie.webBoardManager = previousManager;
      Lizzie.engineFollowController = previousController;
    }
  }

  private static boolean entersATrial(WebBoardManager manager) {
    return manager.enterTrial("visitor", Lizzie.board.getHistory().getCurrentHistoryNode());
  }

  /** The last engine game has asked for this engine, which somebody else has. */
  private static boolean waitsToGetItsParametersBack(Leelaz engine) {
    try {
      Field lock = Leelaz.class.getDeclaredField("engineArbitrationLock");
      Field waiters = Leelaz.class.getDeclaredField("lifecycleWaiters");
      lock.setAccessible(true);
      waiters.setAccessible(true);
      synchronized (lock.get(engine)) {
        List<?> waiting = (List<?>) waiters.get(engine);
        return waiting != null
            && waiting.stream()
                .anyMatch(
                    waiter ->
                        waiter
                            .getClass()
                            .getName()
                            .startsWith(EngineGameParameterSession.class.getName()));
      }
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** Waits for the user as the real one does: the event thread goes on with other events. */
  private static final class OpenNewGameDialog extends featurecat.lizzie.gui.NewGameDialog {
    private CountDownLatch opened;
    private java.awt.SecondaryLoop window;
    private boolean cancelled;

    private OpenNewGameDialog() {
      super(null);
    }

    private static OpenNewGameDialog with(Leelaz engine) throws Exception {
      OpenNewGameDialog dialog = allocate(OpenNewGameDialog.class);
      dialog.opened = new CountDownLatch(1);
      dialog.gameInfo = new featurecat.lizzie.analysis.GameInfo();
      var values =
          Map.of(
              "chosenEngine", engine, "checkContinuePlay", new featurecat.lizzie.gui.JFontCheckBox());
      for (var value : values.entrySet()) {
        Field field =
            featurecat.lizzie.gui.NewGameDialog.class.getDeclaredField(value.getKey());
        field.setAccessible(true);
        field.set(dialog, value.getValue());
      }
      return dialog;
    }

    private void isOpened() throws Exception {
      ((PairGameFrame) Lizzie.frame).newGameDialog = this;
      SwingUtilities.invokeLater(Lizzie.frame::startNewGame);
      awaitLatch(opened);
    }

    /** As the button does that closes the real one. */
    private void changesTo(int entry) throws Exception {
      SwingUtilities.invokeAndWait(
          () -> {
            try {
              Class<?> dialog = featurecat.lizzie.gui.NewGameDialog.class;
              Field retained = dialog.getDeclaredField("retainedEngineModeReservation");
              Field requested = dialog.getDeclaredField("requestedSwitch");
              retained.setAccessible(true);
              requested.setAccessible(true);
              requested.set(
                  this,
                  Lizzie.engineManager
                      .switchEngineTrackedIfAvailable(
                          entry, true, (Leelaz.EngineModeReservation) retained.get(this))
                      .orElseThrow());
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          });
    }

    private void isClosed(boolean cancels) throws Exception {
      SwingUtilities.invokeAndWait(
          () -> {
            cancelled = cancels;
            window.exit();
          });
      // The action that has opened it is over as well.
      SwingUtilities.invokeAndWait(() -> {});
    }

    @Override
    public void setVisible(boolean visible) {
      window =
          java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
      opened.countDown();
      window.enter();
    }

    @Override
    public void dispose() {}

    @Override
    public boolean playerIsBlack() {
      return true;
    }

    @Override
    public boolean isCancelled() {
      return cancelled;
    }
  }

  private static final class PairGameFrame extends LizzieFrame {
    private featurecat.lizzie.gui.NewGameDialog newGameDialog;

    @Override
    protected featurecat.lizzie.gui.NewGameDialog createNewGameDialog() {
      return newGameDialog;
    }

    private volatile int restoreFailures;
    private volatile int rulesQuestions;
    private volatile boolean acceptsRules;

    /** Runs once, while the action that begins or continues a game still holds the engine. */
    private Runnable atNextTitle;

    /** Runs while the training that lacks a setting still holds the engine. */
    private Runnable atContributeSettings;

    @Override
    public void openContributeSettings() {
      atContributeSettings.run();
    }

    @Override
    protected int showImportedRulesFailurePrompt(String message) {
      rulesQuestions++;
      return acceptsRules ? JOptionPane.YES_OPTION : JOptionPane.NO_OPTION;
    }

    private volatile java.util.function.BooleanSupplier onRulesOverride;

    @Override
    public boolean requestLifecycleRulesOverride(
        BoardHistoryList.SessionRulesTarget rulesTarget,
        Leelaz primary,
        long primaryGeneration,
        Leelaz mirror,
        SessionRulesSynchronizer.Result failure) {
      if (onRulesOverride != null) return onRulesOverride.getAsBoolean();
      rulesQuestions++;
      if (acceptsRules) {
        Lizzie.board
            .getHistory()
            .authorizeAnalysisWithCurrentRules(rulesTarget, primary, primaryGeneration, mirror);
      }
      return acceptsRules;
    }

    /** What the engine said each time. */
    private List<String> withoutHandicapStones;

    private volatile int gamesNotStarted;

    @Override
    protected void showGameNotStarted() {
      gamesNotStarted++;
    }

    @Override
    protected void showNoHandicapStones(int stones, String reason) {
      withoutHandicapStones.add(reason);
    }

    @Override
    public void removeInput(boolean shouldRemove) {}

    @Override
    public void setResult(String result) {}

    @Override
    public void setPlayers(String whiteName, String blackName) {}

    /** Asked before the user is told that a restore has failed. */
    @Override
    public boolean isDisplayable() {
      if (StackWalker.getInstance()
          .walk(
              frames ->
                  frames.anyMatch(
                      frame -> frame.getMethodName().equals("showHistoryRestoreFailure")))) {
        restoreFailures++;
      }
      return false;
    }

    @Override
    public String getTitle() {
      return "";
    }

    @Override
    public void setTitle(String title) {}

    @Override
    public void updateTitle() {
      Runnable action = atNextTitle;
      atNextTitle = null;
      if (action != null) action.run();
    }

    @Override
    public void resetTitle() {}

    @Override
    public void reSetLoc() {}

    @Override
    public void refresh() {}

    @Override
    public void refreshAfterMove() {}

    @Override
    public void onMainEnginePonder() {}

    @Override
    public void addInput(boolean shouldAdd) {}

    @Override
    public void invalidateTrackingAnalysis() {}

    @Override
    public void clearKataEstimate() {}

    @Override
    public boolean resetMovelistFrameandAnalysisFrame() {
      return false;
    }

    @Override
    public void requestProblemListRefresh() {}

    private volatile boolean hasParameterControls;

    @Override
    public void setPdaAndWrn(double pda, double wrn) {
      if (hasParameterControls) super.setPdaAndWrn(pda, wrn);
    }

    @Override
    public BoardHistoryNode getDisplayNode() {
      return Lizzie.board.getHistory().getCurrentHistoryNode();
    }

    @Override
    public void clearSelectImage() {}

    @Override
    public void requestAnalysisRefresh() {}

    @Override
    public void requestAnalysisTitleUpdate() {}

    @Override
    public void redrawBoardrendererBackground() {}

    @Override
    public void renderVarTree(int vw, int vh, boolean changeSize, boolean needGetEnd) {}
  }

  /** It keeps its place beside the primary, and is no partner until it runs again. */
  @ParameterizedTest
  @CsvSource({
    "dies, analyzes", "dies, plays", "dies, takes back", "dies, clears the board",
    "dies, opens a record", "dies, plays against it",
    "is turned off, analyzes", "is turned off, plays", "is turned off, takes back",
    "is turned off, clears the board", "is turned off, opens a record",
    "is turned off, plays against it",
    "has just died, analyzes", "has just died, plays"
  })
  void thePrimaryGoesOnBesideASecondaryThatHasEnded(
      String how, String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz secondary = beginWithTwoStones(game);
      if (!action.equals("analyzes")) {
        pressAnalyze();
        awaitAnalysesOfBoth(game, 1);
      }
      end(game, secondary, how);
      int analyses = game.told("A", "kata-analyze").size();
      SwingUtilities.invokeAndWait(
          () -> {
            switch (action) {
              case "analyzes" -> Lizzie.frame.togglePonderMannul();
              case "plays" -> Lizzie.board.place(4, 4, Stone.BLACK);
              case "takes back" -> Lizzie.board.previousMove(true);
              case "clears the board" -> Lizzie.board.clear(false);
              case "opens a record" ->
                  featurecat.lizzie.rules.SGFParser.loadFromString("(;SZ[19]KM[7.5]AB[aa][cc])");
              default -> {
                Lizzie.frame.isPlayingAgainstLeelaz = true;
                Lizzie.board.place(4, 4, Stone.BLACK);
              }
            }
          });
      if (action.equals("plays against it")) {
        game.awaitAsked("A", 1);
        game.replies("A", "Q16");
        awaitCondition(() -> PairGame.shown().equals("{C17=B, D16=W, E15=B, Q16=W}"), game::toString);
      } else {
        awaitAnalyses(game, "A", analyses + 1);
      }
      game.awaitEverywhere(PairGame.shown());
      assertSame(secondary, Lizzie.leelaz2);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"dies", "is turned off"})
  void aSecondaryThatRunsAgainIsAPartnerAgain(
      String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz secondary = beginWithTwoStones(game);
      end(game, secondary, how);
      pressAnalyze();
      awaitAnalyses(game, "A", 1);
      SwingUtilities.invokeAndWait(() -> Lizzie.board.place(4, 4, Stone.BLACK));
      Board.FrozenPrimaryPosition alone =
          Lizzie.board.freezeCurrentPositionForPrimaryEngineExactRestore().orElseThrow();
      // One that was turned off is chosen again.
      if (how.equals("dies")) game.change(game.pair.manager::reStartEngine2);
      else game.change(() -> game.pair.manager.switchEngine(1, false));
      awaitCondition(
          () -> {
            Leelaz again = Lizzie.leelaz2;
            return again != null
                && again.isStarted()
                && again.isLoaded()
                && again.isLifecycleFree();
          },
          game::toString,
          15);
      game.awaitEverywhere("{C17=B, D16=W, E15=B}");
      assertFalse(alone.matchesCurrentBoardAndPrimary());
      int restored = game.told("B", "clear_board").size();
      assertTrue(alone.recaptureCurrentPositionForSamePrimary().orElseThrow().execute());
      assertEquals(restored + 1, game.told("B", "clear_board").size());
      int before = game.told("B", "kata-analyze").size();
      SwingUtilities.invokeAndWait(() -> Lizzie.board.place(5, 5, Stone.WHITE));
      awaitAnalyses(game, "B", before + 1);
      game.awaitEverywhere("{C17=B, D16=W, E15=B, F14=W}");
    }
  }

  /** What the user has asked of both goes on with the primary: a trial, or rules it cannot take. */
  @ParameterizedTest
  @CsvSource({
    "is unchanged, accepted rules", "dies, accepted rules", "is turned off, accepted rules",
    "is unchanged, a trial", "dies, a trial", "is turned off, a trial",
    "is unchanged, the next step of a trial", "dies, the next step of a trial",
    "is turned off, the next step of a trial"
  })
  void theRunningAnalysisIsShownWhenTheSecondaryHasEnded(
      String how, String what, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    EngineFollowController previous = Lizzie.engineFollowController;
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz secondary = beginWithTwoStones(game);
      boolean trial = !what.equals("accepted rules");
      if (!trial) acceptRules(Lizzie.board.getHistory().publishExternalRules("Chinese"), secondary);
      pressAnalyze();
      awaitAnalysesOfBoth(game, 1);
      if (trial) {
        BoardHistoryNode shown = Lizzie.board.getHistory().getCurrentHistoryNode();
        Lizzie.engineFollowController = new EngineFollowController(new LeelazEngineCommandSink());
        if (what.equals("a trial")) {
          Lizzie.engineFollowController.onTrialEnter(shown);
          awaitAnalysesOfBoth(game, 2);
        } else {
          // It is taken before both have confirmed the first one.
          Path hold = Files.createFile(GameGtpFixture.hold(game.directory, "A"));
          int asked = game.told("B", "name").size();
          Lizzie.engineFollowController.onTrialEnter(shown.previous().orElseThrow());
          awaitCondition(() -> game.told("B", "name").size() > asked, game::toString, 15);
          if (!how.equals("is unchanged")) end(game, secondary, how);
          Lizzie.engineFollowController.onTrialDisplayNodeChanged(shown);
          Files.delete(hold);
          awaitAnalyses(game, "A", 2);
        }
      }
      if (!how.equals("is unchanged") && !what.startsWith("the next")) end(game, secondary, how);
      awaitShown(game, 900);
      if (trial) return;
      int analyses = game.told("A", "kata-analyze").size();
      SwingUtilities.invokeAndWait(() -> Lizzie.board.place(4, 4, Stone.BLACK));
      awaitAnalyses(game, "A", analyses + 1);
    } finally {
      Lizzie.engineFollowController = previous;
    }
  }

  /** The primary has the board on its own, so what it finds then is shown as well. */
  @ParameterizedTest
  @CsvSource({
    "dies, accepted rules", "refuses the board, accepted rules", "dies, a trial",
    "refuses the board, a trial", "dies, a step back across a setup",
    "refuses the board, a step back across a setup"
  })
  void theAnalysisIsShownWhenTheSecondaryDoesNotGetTheBoard(
      String how, String what, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    EngineFollowController previous = Lizzie.engineFollowController;
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz secondary = beginWithTwoStones(game);
      boolean trial = what.equals("a trial");
      if (what.equals("accepted rules")) {
        acceptRules(Lizzie.board.getHistory().publishExternalRules("Chinese"), secondary);
      } else if (!trial) {
        SwingUtilities.invokeAndWait(
            () -> SGFParser.loadFromString("(;SZ[19]KM[7.5];B[cc];W[dd];AB[ee][ff];B[gg];W[hh])"));
        SwingUtilities.invokeAndWait(
            () -> {
              while (Lizzie.board.nextMove(true)) {}
            });
        game.awaitEverywhere(PairGame.shown());
      }
      // It begins by itself with a record, and the button would pause it.
      if (!what.startsWith("a step")) pressAnalyze();
      awaitAnalysesOfBoth(game, 1);
      awaitQuiet(game, "A");
      awaitQuiet(game, "B");
      for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = 3000L;
      int before = game.told("A", "kata-analyze").size();
      if (how.equals("dies")) Files.createFile(GameGtpFixture.hold(game.directory, "B"));
      else refuseTheBoard(game, "B");
      if (trial) {
        Lizzie.engineFollowController = new EngineFollowController(new LeelazEngineCommandSink());
        Lizzie.engineFollowController.onTrialEnter(
            Lizzie.board.getHistory().getCurrentHistoryNode());
      } else if (what.equals("accepted rules")) {
        pressAnalyze();
        pressAnalyze();
      } else {
        SwingUtilities.invokeAndWait(
            () -> {
              for (int i = 0; i < 3; i++) Lizzie.board.previousMove(true);
              assertEquals("{C17=B, D16=W}", PairGame.shown());
            });
      }
      if (how.equals("dies")) {
        awaitCondition(() -> awaitsRestore(secondary), () -> "no restore waits, " + game, 15);
        processOf(secondary).destroyForcibly();
        awaitCondition(() -> !awaitsRestore(secondary), () -> "still waits, " + game, 15);
      } else {
        awaitCondition(() -> !secondary.isLoaded(), () -> "still in use, " + game, 15);
      }
      awaitCondition(
          () -> game.told("A", "kata-analyze").size() > before, () -> "no analysis, " + game, 15);
      awaitShown(game, 900);
      if (trial) return;
      assertGoesOnAnalyzing(game, 5);
      awaitShown(game, 901);
    } finally {
      Lizzie.engineFollowController = previous;
    }
  }

  /**
   * The user accepted the rules for the primary alone. They are asked about the new engine, and the
   * primary goes on whatever they answer.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void thePrimaryGoesOnWithAcceptedRulesWhenASecondaryStarts(
      boolean accepted, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      beginWithTwoStones(game);
      OrderedStartLeelaz secondary = game.created.get("B");
      BoardHistoryList.SessionRulesTarget rules =
          Lizzie.board.getHistory().publishExternalRules("Chinese");
      acceptRules(rules, null);
      pressAnalyze();
      awaitAnalyses(game, "A", 1);
      CountDownLatch asked = new CountDownLatch(1);
      ((PairGameFrame) Lizzie.frame).onRulesOverride =
          () -> {
            if (accepted) acceptRules(rules, secondary);
            asked.countDown();
            return accepted;
          };
      game.change(() -> game.pair.manager.switchEngine(1, false));
      assertTrue(asked.await(20, TimeUnit.SECONDS));
      awaitPhase(
          game,
          false,
          accepted
              ? EngineManager.EngineSwitchUiPhase.ACTIVE
              : EngineManager.EngineSwitchUiPhase.FAILED);
      int analyses = game.told("A", "kata-analyze").size();
      playNext(4, 4);
      awaitAnalyses(game, "A", analyses + 1);
      awaitShown(game, 900);
    }
  }

  /**
   * A running engine that is chosen names itself again. The commands that follow its name ask for
   * its rules, or set the preferred ones, so they have to come before the rules of the board.
   */
  @ParameterizedTest
  @CsvSource({
    "asks for the rules, while the board sets them",
    "asks for the rules, after the board set them",
    "sets the preferred rules, while the board sets them",
    "sets the preferred rules, after the board set them"
  })
  void aRunningEngineTakesTheRulesOfTheBoardWhenItIsChosen(
      String afterItsName, String late, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    List<String> listed = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
    listed.addAll(
        List.of("kata-get-param", "kata-get-rules", "kata-set-param", "kata-set-rules", "stop"));
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Files.write(GameGtpFixture.commands(game.directory, "C"), listed);
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      game.pair.choose("C", true);
      game.pair.choose("A", true);
      Lizzie.config.autoLoadKataRules = afterItsName.startsWith("sets");
      Lizzie.config.kataRules = KataGoRules.parse("japanese").orElseThrow().toGtpArgument();
      Lizzie.board.getHistory().publishExternalRules("Chinese");
      int before = game.told("C", "kata-set-rules").size();
      Path hold = GameGtpFixture.hold(game.directory, "C");
      boolean during = late.startsWith("while");
      if (during) Files.writeString(hold, "kata-set-rules");
      CountDownLatch sent = new CountDownLatch(1);
      game.created.get("C").aroundCommandsAfterName =
          commands -> {
            // The switch must wait for these commands, so this wait ends without the board's.
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (System.nanoTime() < deadline
                && (during
                    ? game.told("C", "kata-set-rules").size() == before
                    : phase(game, true) != EngineManager.EngineSwitchUiPhase.ACTIVE)) {
              java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L);
            }
            try {
              commands.run();
            } finally {
              sent.countDown();
            }
          };

      game.pair.request("C", true);
      assertTrue(sent.await(20, TimeUnit.SECONDS));
      if (during) Files.delete(hold);

      awaitCondition(
          () -> phase(game, true) != EngineManager.EngineSwitchUiPhase.SWITCHING,
          game::toString,
          15);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).rulesQuestions, "asked about its own query");
      game.pair.awaitChosen("C", true);
      game.toldBeforeNow("C", "name");
      List<String> rules = game.told("C", "kata-set-rules");
      assertTrue(
          KataGoRules.parse(rules.get(rules.size() - 1).substring("kata-set-rules ".length()))
              .orElseThrow()
              .semanticallyEquals(KataGoRules.parse("chinese").orElseThrow()),
          rules::toString);
      assertTrue(SessionRulesSynchronizer.permitsOrdinaryAnalysis(Lizzie.leelaz));
    }
  }

  /** The name of the engine is not up to a line of its error stream that takes longer. */
  @Test
  void aSlowDiagnosticDoesNotHoldBackTheBoardOfAChosenEngine(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    List<String> listed = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
    listed.addAll(
        List.of("kata-get-param", "kata-get-rules", "kata-set-param", "kata-set-rules", "stop"));
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Files.write(GameGtpFixture.commands(game.directory, "C"), listed);
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      game.pair.choose("C", true);
      game.pair.choose("A", true);
      Lizzie.board.getHistory().publishExternalRules("Chinese");
      int before = game.told("C", "kata-set-rules").size();
      Path hold = GameGtpFixture.hold(game.directory, "C");
      Files.writeString(hold, "name");
      Files.writeString(GameGtpFixture.diagnostic(game.directory, "C"), "");
      CountDownLatch inProgress = new CountDownLatch(1);
      CountDownLatch goOn = new CountDownLatch(1);
      game.created.get("C").onceParsingADiagnostic =
          () -> {
            inProgress.countDown();
            awaitUninterruptibly(goOn);
          };
      try {
        game.pair.request("C", true);
        assertTrue(inProgress.await(20, TimeUnit.SECONDS));
        Files.delete(hold);

        game.pair.awaitChosen("C", true);
        assertEquals(before + 1, game.told("C", "kata-set-rules").size());
        assertEquals(1L, goOn.getCount());
      } finally {
        goOn.countDown();
      }
    }
  }

  /** "Analyze with the current rules". */
  private static void acceptRules(BoardHistoryList.SessionRulesTarget rules, Leelaz secondary) {
    Lizzie.board
        .getHistory()
        .authorizeAnalysisWithCurrentRules(
            rules, Lizzie.leelaz, Lizzie.capturePrimaryEngineGeneration(Lizzie.leelaz), secondary);
  }

  /** The user sees what the primary finds. */
  private static void awaitShown(PairGame game, int visits) throws Exception {
    awaitCondition(
        () -> {
          Lizzie.leelaz.parseAnalysisLineForTest(
              "info move E5 visits " + visits + " winrate 5000 prior 1000 lcb 5000 order 0 pv E5");
          return Lizzie.board.getHistory().getData().getPlayouts() == visits;
        },
        () -> "the analysis is not shown, " + game);
  }

  /** The user opens a record while both are gone, and goes on playing while they start again. */
  @Test
  void enginesThatDiedTogetherFollowARecordOpenedMeanwhile(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz secondary = beginWithTwoStones(game);
      Leelaz primary = Lizzie.leelaz;
      pressAnalyze();
      awaitAnalysesOfBoth(game, 1);
      end(game, secondary, "dies");
      end(game, primary, "dies");
      awaitCondition(() -> !primary.isStarted(), game::toString, 15);
      SwingUtilities.invokeAndWait(
          () -> {
            featurecat.lizzie.rules.SGFParser.loadFromString(
                "(;SZ[19]KM[0.5]AB[aa][cc];W[bb];B[dd])", false);
            Lizzie.frame.synchronizeImportedSgfAfterParserLoad();
          });
      // What waits for the primary finds the secondary beside it then, as when it looks late.
      CountDownLatch bothRun = new CountDownLatch(1);
      PositionConfirmedRollbackTest.kifuExecutor(Lizzie.frame)
          .submit(() -> bothRun.await(60, TimeUnit.SECONDS));
      for (Leelaz engine : List.of(primary, secondary)) {
        Path hold = Files.createFile(GameGtpFixture.hold(game.directory, engine.oriEnginename));
        game.change(
            engine == primary
                ? game.pair.manager::reStartEngine
                : game.pair.manager::reStartEngine2);
        awaitCondition(engine::isStarted, game::toString, 15);
        int row = engine == primary ? 8 : 10;
        for (int column = 8; column < 12; column++) playNext(column, row);
        Files.delete(hold);
        awaitPhase(game, engine == primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      }
      bothRun.countDown();
      playNext(2, 11);
      game.awaitEverywhere(PairGame.shown());
      int analyses = game.told("A", "kata-analyze").size();
      playNext(3, 11);
      awaitAnalyses(game, "A", analyses + 1);
      game.awaitEverywhere(PairGame.shown());
    }
  }

  /** Both restart by themselves, the secondary later. It gets what the primary was told alone. */
  @ParameterizedTest
  @ValueSource(strings = {"while it starts", "after it has read the board"})
  void thePrimaryGoesOnWhileASecondaryThatDiedWithItRestarts(
      String when, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz secondary = beginWithTwoStones(game);
      Leelaz primary = Lizzie.leelaz;
      pressAnalyze();
      awaitAnalysesOfBoth(game, 1);
      end(game, primary, "dies");
      end(game, secondary, "dies");
      awaitCondition(() -> !primary.isStarted(), game::toString, 15);
      List<Leelaz.AutomaticRestartAttempt> attempts =
          List.of(
              primary.beginAutomaticEngineRestartAttempt(),
              secondary.beginAutomaticEngineRestartAttempt());
      restart(game, attempts.get(0));
      awaitCondition(
          () -> primary.isLoaded() && primary.isLifecycleFree(), game::toString, 15);
      Path hold = GameGtpFixture.hold(game.directory, "B");
      if (when.equals("while it starts")) {
        Files.createFile(hold);
        restart(game, attempts.get(1));
        awaitCondition(secondary::isStarted, game::toString, 15);
        playNext(4, 4);
        playNext(5, 5);
        SwingUtilities.invokeAndWait(() -> Lizzie.board.previousMove(true));
        SwingUtilities.invokeAndWait(() -> Lizzie.board.clear(false));
        playNext(6, 6);
        SwingUtilities.invokeAndWait(() -> primary.chooseGameKomi(2.5));
        awaitCondition(() -> !game.told("A", "komi 2.5").isEmpty(), game::toString, 15);
        assertEquals("{G13=B}", PairGame.shown());
        assertEquals(1, game.told("A", "play B G13").size());
        assertFalse(secondary.isLifecycleFree());
        Files.delete(hold);
      } else {
        CountDownLatch played = new CountDownLatch(1);
        secondary.beforeConfirmation =
            () -> {
              try {
                playNext(4, 4);
                awaitCondition(
                    () -> !game.told("A", "play B E15").isEmpty(), game::toString, 15);
              } catch (Exception failure) {
                throw new AssertionError(failure);
              }
              played.countDown();
            };
        restart(game, attempts.get(1));
        assertTrue(played.await(20, TimeUnit.SECONDS));
      }
      awaitCondition(
          () -> secondary.isLoaded() && secondary.isLifecycleFree(), game::toString, 15);
      game.awaitEverywhere(PairGame.shown());
      if (when.equals("while it starts")) {
        awaitCondition(
            () -> {
              List<String> komi = game.told("B", "komi");
              return !komi.isEmpty() && komi.get(komi.size() - 1).equals("komi 2.5");
            },
            () -> "B was told " + game.told("B", "komi"));
      }
      int analyses = game.told("B", "kata-analyze").size();
      playNext(7, 7);
      awaitAnalyses(game, "B", analyses + 1);
      game.awaitEverywhere(PairGame.shown());
    }
  }

  /** Both have the board then. Its end does not take the confirmation of the primary back. */
  @ParameterizedTest
  @ValueSource(strings = {"takes back", "hands back", "is replaced"})
  void aSecondaryThatDiesOnceBothHaveConfirmedLeavesThePrimaryReady(
      String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz secondary = beginWithTwoStones(game);
      Leelaz primary = Lizzie.leelaz;
      if (action.equals("takes back")) {
        // A step back over stones that were set up restores the whole board.
        BoardHistoryList record =
            featurecat.lizzie.rules.SGFParser.parseSgf("(;SZ[19]KM[7.5];B[cc];AB[ee])", true);
        while (record.next().isPresent()) {}
        SwingUtilities.invokeAndWait(() -> Lizzie.board.setHistory(record));
      }
      pressAnalyze();
      awaitAnalysesOfBoth(game, 1);
      game.awaitEverywhere(PairGame.shown());
      Runnable dies =
          () -> {
            try {
              end(game, secondary, "has just died");
            } catch (Exception failure) {
              throw new AssertionError(failure);
            }
          };
      int analyses = game.told("A", "kata-analyze").size();
      if (action.equals("is replaced")) {
        // The new primary settles what the board still waits for, as after an import. The change
        // needs both to the end, so it fails and leaves the old primary.
        Lizzie.board.requireEngineAlignment();
        CountDownLatch ended = new CountDownLatch(1);
        // It confirms the board after the new primary.
        secondary.afterConfirmation =
            () -> {
              dies.run();
              ended.countDown();
            };
        game.created.get("C").mayStart.countDown();
        game.change(() -> game.pair.manager.switchEngine(2, true));
        assertTrue(ended.await(20, TimeUnit.SECONDS));
        awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.FAILED);
        awaitCondition(
            () -> Lizzie.leelaz == primary && primary.isLoaded() && primary.isLifecycleFree(),
            game::toString,
            15);
        awaitTheReturnToTheEngineBefore(game.pair.manager);
        // A move before this would take the place of the position that it is to analyze.
        awaitAnalyses(game, "A", analyses + 1);
      } else {
        Path hold = Files.createFile(GameGtpFixture.hold(game.directory, "A"));
        int asked = game.told("B", "name").size();
        CountDownLatch handedBack = new CountDownLatch(1);
        SwingUtilities.invokeAndWait(
            () -> {
              if (action.equals("takes back")) {
                Lizzie.board.previousMove(true);
              } else {
                Lizzie.board.restorePositionForPonder(
                    primary, Board.PonderResume.forPrimary(primary), handedBack::countDown);
              }
            });
        awaitCondition(() -> game.told("B", "name").size() > asked, game::toString, 15);
        if (action.equals("takes back")) {
          synchronized (Lizzie.board) {
            Files.delete(hold);
            awaitCondition(
                () ->
                    Stream.of(
                            java.lang.management.ManagementFactory.getThreadMXBean()
                                .dumpAllThreads(false, false))
                        .anyMatch(
                            each ->
                                each.getThreadName().equals("lizzie-history-restore")
                                    && each.getThreadState() == Thread.State.BLOCKED
                                    && each.getLockInfo().getIdentityHashCode()
                                        == System.identityHashCode(Lizzie.board)),
                () -> "the restore does not wait for the board",
                15);
            dies.run();
          }
          awaitAnalyses(game, "A", analyses + 1);
        } else {
          SwingUtilities.invokeAndWait(
              () -> {
                try {
                  Files.delete(hold);
                  RunningPair.restoreQueue().submit(() -> {}).get(15, TimeUnit.SECONDS);
                } catch (Exception failure) {
                  throw new AssertionError(failure);
                }
                dies.run();
              });
          assertTrue(handedBack.await(5, TimeUnit.SECONDS), "the analysis is not handed back");
        }
      }
      awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending(), game::toString, 15);
      int before = game.told("A", "kata-analyze").size();
      playNext(5, 5);
      awaitAnalyses(game, "A", before + 1);
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** What ends an automatic quick analysis sends the board as well, while a step still waits. */
  @ParameterizedTest
  @CsvSource({"back, B", "back,", "in, B", "in,"})
  void aStepGoesOnAnalyzingWhenTheBoardIsSentAgainMeanwhile(
      String step, String secondary, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", secondary)) {
      Path hold = beginAStepThatWaits(game, step, 8000L);
      int before = game.told("A", "kata-analyze").size();
      sendTheBoardAgain();
      Files.delete(hold);
      awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending(), game::toString, 15);
      awaitAnalyses(game, "A", before + 1);
      game.awaitEverywhere(PairGame.shown());
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "the user pauses",
        "the analysis begins",
        "the analysis is handed back",
        "the user steps on",
        "an import waits"
      })
  void theBoardSentAgainHeedsWhatHappensMeanwhile(
      String meanwhile, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean begins = meanwhile.startsWith("the analysis");
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Path hold = beginAStepThatWaits(game, begins ? "back, idle" : "back", 8000L);
      int before = game.told("A", "kata-analyze").size();
      if (meanwhile.equals("the analysis is handed back")) {
        Leelaz primary = Lizzie.leelaz;
        SwingUtilities.invokeAndWait(
            () ->
                Lizzie.board.restorePositionForPonder(
                    primary, Board.PonderResume.forPrimary(primary), primary::ponder));
      } else if (begins) {
        Method resume =
            LizzieFrame.class.getDeclaredMethod(
                "resumeForegroundAnalysisForCurrentPosition", boolean.class);
        resume.setAccessible(true);
        SwingUtilities.invokeAndWait(
            () -> {
              try {
                assertEquals(true, resume.invoke(Lizzie.frame, false));
              } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
              }
            });
      } else {
        sendTheBoardAgain();
      }
      if (meanwhile.equals("the user pauses")) pressAnalyze();
      if (meanwhile.equals("the user steps on")) {
        SwingUtilities.invokeAndWait(() -> Lizzie.board.previousMove(true));
      }
      if (meanwhile.equals("an import waits")) {
        SwingUtilities.invokeAndWait(
            () -> {
              Lizzie.board.requireEngineAlignment();
              Lizzie.board.resendCurrentPositionToPrimaryEngine();
            });
      }
      Files.delete(hold);
      if (meanwhile.equals("an import waits")) {
        RunningPair.restoreQueue().submit(() -> {}).get(15, TimeUnit.SECONDS);
        assertTrue(Lizzie.board.isEngineAlignmentPending());
      } else {
        awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending(), game::toString, 15);
      }
      if (begins || meanwhile.equals("the user steps on")) {
        awaitAnalyses(game, "A", before + 1);
        game.awaitEverywhere(PairGame.shown());
        return;
      }
      if (meanwhile.equals("the user pauses")) playNext(7, 7);
      game.awaitEverywhere(PairGame.shown());
      Thread.sleep(300);
      assertEquals(before, game.told("A", "kata-analyze").size());
    }
  }

  @Test
  void aStepAnalyzesAfterTheBoardSentAgainHasFailedAsWell(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      beginAStepThatWaits(game, "in", 1500L);
      int before = game.told("A", "kata-analyze").size();
      sendTheBoardAgain();
      end(game, Lizzie.leelaz2, "dies");
      RunningPair.restoreQueue().submit(() -> {}).get(15, TimeUnit.SECONDS);
      SwingUtilities.invokeAndWait(() -> Lizzie.board.previousMove(true));
      awaitAnalyses(game, "A", before + 1);
      awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending(), game::toString, 15);
    }
  }

  /** No restore is left that would start the analysis, so the button has to. */
  @ParameterizedTest
  @CsvSource({"in, dies", "in, is turned off", "back, is turned off"})
  void theAnalyzeButtonWorksAfterTheBoardSentAgainHasFailedAsWell(
      String step, String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      beginAStepThatWaits(game, step, 1500L);
      int before = game.told("A", "kata-analyze").size();
      sendTheBoardAgain();
      end(game, Lizzie.leelaz2, how);
      RunningPair.restoreQueue().submit(() -> {}).get(15, TimeUnit.SECONDS);
      // A step back leaves the engine marked as analyzing, which the first press ends.
      if (Lizzie.leelaz.isPondering()) pressAnalyze();
      pressAnalyze();
      awaitAnalyses(game, "A", before + 1);
      awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending(), game::toString, 15);
      assertFalse(Lizzie.frame.isUserAnalysisPaused());
    }
  }

  /**
   * An analysis runs, and a step over stones that were set up waits for the last engine. The
   * returned file holds that one.
   */
  private static Path beginAStepThatWaits(PairGame game, String step, long limit)
      throws Exception {
    beginWithTwoStones(game);
    BoardHistoryList record =
        featurecat.lizzie.rules.SGFParser.parseSgf(
            "(;SZ[19]KM[7.5];B[cc];W[dd];AB[ee][ff])", true);
    while (record.next().isPresent()) {}
    if (step.equals("in")) record.previous();
    SwingUtilities.invokeAndWait(() -> Lizzie.board.setHistory(record));
    pressAnalyze();
    awaitAnalyses(game, "A", 1);
    if (step.endsWith("idle")) SwingUtilities.invokeAndWait(Lizzie.leelaz::notPondering);
    game.awaitEverywhere(PairGame.shown());
    for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = limit;
    Leelaz last = Lizzie.leelaz2 == null ? Lizzie.leelaz : Lizzie.leelaz2;
    Path hold = Files.createFile(GameGtpFixture.hold(game.directory, last.oriEnginename));
    SwingUtilities.invokeAndWait(
        () -> {
          if (step.equals("in")) Lizzie.board.nextMove(true);
          else Lizzie.board.previousMove(true);
        });
    assertTrue(Lizzie.board.isEngineAlignmentPending());
    if (step.equals("in")) {
      awaitCondition(() -> !Lizzie.leelaz.isPondering(), game::toString, 15);
    }
    return hold;
  }

  private static void sendTheBoardAgain() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> assertTrue(Lizzie.board.resendCurrentPositionToPrimaryEngine()));
  }

  @ParameterizedTest
  @CsvSource({"is unchanged, false", "dies, true", "is turned off, true", "has just died, true"})
  void aChoiceMadeForBothHoldsForThePrimaryAlone(
      String how, boolean alone, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz secondary = beginWithTwoStones(game);
      Leelaz primary = Lizzie.leelaz;
      Board.FrozenPrimaryPosition confirmed =
          Lizzie.board.freezeCurrentPositionForPrimaryEngineExactRestore().orElseThrow();
      if (alone) end(game, secondary, how);
      assertEquals(true, confirmed.matchesCurrentBoardAndPrimary());
      assertEquals(true, isCurrentSelection(primary, secondary));
      assertEquals(alone, isCurrentSelection(primary, null));
      assertEquals(false, isCurrentSelection(primary, game.created.get("C")));
      assertEquals(false, isCurrentSelection(secondary, primary));
    }
  }

  private static boolean isCurrentSelection(Leelaz primary, Leelaz secondary) {
    return EngineManager.callIfCurrentAnalysisSelection(primary, secondary, null, () -> true);
  }

  private static void playNext(int x, int y) throws Exception {
    SwingUtilities.invokeAndWait(
        () ->
            Lizzie.board.place(
                x, y, Lizzie.board.getHistory().isBlacksTurn() ? Stone.BLACK : Stone.WHITE));
  }

  private static void restart(PairGame game, Leelaz.AutomaticRestartAttempt attempt) {
    game.change(
        () -> {
          try {
            attempt.restartClosedEngine();
          } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
          }
        });
  }

  /** Neither begins before both have confirmed the board, and both are told the same. */
  @Test
  void twoRunningEnginesBeginToAnalyzeTogether(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      beginWithTwoStones(game);
      int toldA = game.told("A", "").size();
      int toldB = game.told("B", "").size();
      Files.createFile(GameGtpFixture.hold(game.directory, "B"));
      int confirmed = game.told("A", "name").size();
      pressAnalyze();
      awaitCondition(() -> game.told("A", "name").size() > confirmed);
      assertEquals(List.of(), game.told("A", "kata-analyze"));
      Files.delete(GameGtpFixture.hold(game.directory, "B"));
      awaitAnalyses(game, "A", 1);
      awaitAnalyses(game, "B", 1);
      SwingUtilities.invokeAndWait(() -> Lizzie.board.place(4, 4, Stone.BLACK));
      awaitAnalyses(game, "A", 2);
      awaitAnalyses(game, "B", 2);
      List<String> a = game.told("A", "");
      List<String> b = game.told("B", "");
      assertEquals(a.subList(toldA, a.size()), b.subList(toldB, b.size()));
      assertEquals(
          List.of("play B E15", "kata-analyze"),
          a.subList(a.size() - 2, a.size()).stream()
              .map(line -> line.startsWith("kata-analyze") ? "kata-analyze" : line)
              .toList());
    }
  }

  /** The game is over, and both engines have C17 and D16. Returns the secondary. */
  private static OrderedStartLeelaz beginWithTwoStones(PairGame game) throws Exception {
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
    game.userPlays(2, 2);
    SwingUtilities.invokeAndWait(
        () -> {
          Lizzie.board.place(3, 3, Stone.WHITE);
          Lizzie.leelaz.notPondering();
        });
    game.awaitEverywhere("{C17=B, D16=W}");
    return (OrderedStartLeelaz) Lizzie.leelaz2;
  }

  /** One that has just died is not cleaned up yet. */
  private static void end(PairGame game, Leelaz engine, String how) throws Exception {
    if (how.equals("is turned off")) {
      // As the menu does: what comes next on the event thread finds it turned off.
      SwingUtilities.invokeAndWait(game.pair.manager::killThisEngines2);
      return;
    }
    Object process = getLeelazField(engine, "readerStreamBinding");
    Field terminated = process.getClass().getDeclaredField("terminated");
    terminated.setAccessible(true);
    if (how.equals("has just died")) {
      terminated.setBoolean(process, true);
      return;
    }
    processOf(engine).destroyForcibly();
    awaitCondition(
        () -> {
          try {
            return terminated.getBoolean(process);
          } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
          }
        });
  }

  private static void pressAnalyze() throws Exception {
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.togglePonderMannul());
  }

  /** Ended before it gets its copy, the secondary would fail the start of the analysis. */
  private static void awaitAnalysesOfBoth(PairGame game, int times) throws Exception {
    awaitAnalyses(game, "A", times);
    awaitAnalyses(game, "B", times);
  }

  private static void awaitAnalyses(PairGame game, String engine, int times) throws Exception {
    awaitCondition(
        () -> game.told(engine, "kata-analyze").size() >= times,
        () -> engine + " did not analyze, " + game + ", told " + game.told(engine, ""),
        15);
  }

  /** An engine thinks longer than it has to confirm its board, and gets the board all the same. */
  @ParameterizedTest
  @CsvSource({
    "add, KataGo", "replace the secondary, KataGo", "restart the secondary, KataGo",
    "switch the primary, KataGo", "restart the primary, KataGo",
    "add, Gnugo", "replace the secondary, Gnugo", "restart the secondary, Gnugo",
    "switch the primary, Gnugo", "restart the primary, Gnugo"
  })
  void aChangeWaitsForTheMoveHoweverLongItTakes(
      String change, String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, change.equals("add") ? null : "B")) {
      beginAChangeBehindAMove(game, change, 3000L);
      boolean primary = change.endsWith("the primary");
      Thread.sleep(4500L);
      assertEquals(
          EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, primary), game::toString);
      if (!primary) game.replies("A", "Q16");
      if (!change.equals("add")) game.replies("B", "S5");
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      game.awaitEverywhere("{C17=B, Q16=W}");
      assertTrue(Lizzie.leelaz.isLoaded() && Lizzie.leelaz2.isLoaded());
    }
  }

  /** The engine has the same time to confirm its board as ever, but from its move on. */
  @ParameterizedTest
  @CsvSource({"true, KataGo", "true, Gnugo", "false, KataGo"})
  void theTimeToConfirmTheBoardBeginsWithTheMove(
      boolean thinks, String program, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      Leelaz engine = Lizzie.leelaz;
      if (!thinks) {
        SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
        for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = 3000L;
        Files.createFile(GameGtpFixture.hold(game.directory, "A"));
        game.change(() -> game.pair.manager.switchEngine(1, false));
        awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.SWITCHING);
      } else {
        beginAChangeBehindAMove(game, "add", 3000L);
        Files.createFile(GameGtpFixture.hold(game.directory, "A"));
        Thread.sleep(4500L);
        assertTrue(engine.isLoaded());
        game.replies("A", "Q16");
      }
      long since = System.nanoTime();
      awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.FAILED);
      long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since);
      assertTrue(took > 2000L, () -> took + " ms");
      assertFalse(engine.isLoaded());
      Files.delete(GameGtpFixture.hold(game.directory, "A"));
    }
  }

  /** Nothing is left to wait for, so the change does not outlast what the user does. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "turns the primary off",
        "turns the secondary off",
        "turns both off",
        "restarts the primary",
        "loses the primary"
      })
  void aChangeEndsWithTheEngineThatItWaitsFor(
      String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Leelaz engine = Lizzie.leelaz;
      EngineManager manager = game.pair.manager;
      beginAChangeBehindAMove(game, "add", 60_000L);
      switch (action) {
        case "turns the primary off" -> manager.killThisEngines();
        case "turns the secondary off" -> manager.killThisEngines2();
        case "turns both off" -> manager.killAllEngines();
        case "restarts the primary" -> game.change(manager::reStartEngine);
        default -> ((Process) getLeelazField(engine, "process")).destroyForcibly();
      }
      awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.FAILED);
      if (action.equals("restarts the primary")) {
        awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.ACTIVE);
      }
      if (action.equals("turns the secondary off") || action.equals("restarts the primary")) {
        assertSame(engine, Lizzie.leelaz);
        assertTrue(engine.isLoaded());
      }
    }
  }

  /** An engine that never replies keeps the user no longer than one that confirms no board. */
  @ParameterizedTest
  @CsvSource({"add, true", "add, false", "switch the primary, true", "switch the primary, false"})
  void whatTheUserWantsNextEndsTheWaitOfAChange(
      String change, boolean primary, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", change.equals("add") ? null : "B")) {
      Leelaz before = Lizzie.leelaz;
      EngineManager manager = game.pair.manager;
      beginAChangeBehindAMove(game, change, 5000L);
      boolean waiting = change.endsWith("the primary");
      int next = waiting ? 0 : 2;
      askUntilTheWaitEnds(game, waiting, () -> manager.switchEngine(next, primary));
      awaitCondition(() -> before.isLoaded() && before.isLifecycleFree());
      if (waiting) game.replies("B", "S5");
      awaitTheReturnToTheEngineBefore(manager);
    }
  }

  /** The first restart waits for the secondary, and fails while the second one has the engine. */
  @Test
  void theSecondOfTwoRestartsKeepsItsEngine(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      beginAChangeBehindAMove(game, "restart the primary", 60_000L);
      game.pair.manager.reStartEngine();
      Thread.sleep(1500L);
      assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, true), game::toString);
      game.replies("B", "S5");
      awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.ACTIVE);
      game.awaitEverywhere("{C17=B, Q16=W}");
      assertTrue(Lizzie.leelaz2.isLoaded());
    }
  }

  /** The secondary is still waited for when either has gone that the change was made for. */
  @ParameterizedTest
  @ValueSource(strings = {"turns it off", "loses it", "restarts the secondary"})
  void aChangeOfThePrimaryEndsWithTheNewOne(
      String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz before = Lizzie.leelaz;
      Leelaz secondary = Lizzie.leelaz2;
      beginAChangeBehindAMove(game, "switch the primary", 60_000L);
      if (action.equals("turns it off")) game.pair.manager.killThisEngines();
      else if (action.equals("restarts the secondary")) game.pair.manager.reStartEngine2();
      else ((Process) getLeelazField(Lizzie.leelaz, "process")).destroyForcibly();
      awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.FAILED);
      awaitCondition(() -> Lizzie.leelaz == before && before.isLoaded());
      if (action.equals("restarts the secondary")) {
        awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.ACTIVE);
        game.awaitEverywhere("{C17=B, Q16=W}");
      } else {
        game.replies("B", "S5");
      }
      assertSame(secondary, Lizzie.leelaz2);
      assertTrue(secondary.isLoaded());
      awaitTheReturnToTheEngineBefore(game.pair.manager);
    }
  }

  /** A setup tool asks for a saved entry, and tells the user itself to try again. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aToolThatIsRefusedEndsTheWaitOfAChange(
      boolean hasSaved, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      EngineManager manager = game.pair.manager;
      ArrayList<EngineData> entries = Utils.getEngineData();
      EngineData wanted = entries.get(2);
      beginAChangeBehindAMove(game, "add", 5000L);
      if (hasSaved) {
        java.util.Collections.swap(entries, 1, 2);
        game.pair.save(entries.toArray(EngineData[]::new));
      }
      askUntilTheWaitEnds(
          game,
          false,
          () -> assertTrue(manager.switchEntryTrackedIfAvailable(wanted, true).isEmpty()));
      RunningPair.askUntilAccepted(
          () -> manager.switchEntryTrackedIfAvailable(wanted, true).isPresent());
      awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.ACTIVE);
      assertEquals("C", Lizzie.leelaz.oriEnginename);
    }
  }

  /** The board reader confirms the board for itself, and leaves the change to the user. */
  @Test
  void theBoardReaderDoesNotTakeThePlaceOfAChange(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      EngineManager manager = game.pair.manager;
      Method confirm =
          ReadBoard.class.getDeclaredMethod(
              "scheduleResumeAnalysisAfterSync", BoardHistoryNode.class);
      confirm.setAccessible(true);
      beginAChangeBehindAMove(game, "add", 5000L);
      Object change = getLeelazField(Lizzie.leelaz, "changeAwaitingMove");
      assertNotNull(change);
      confirm.invoke(allocate(ReadBoard.class), (Object) null);
      assertSame(change, getLeelazField(Lizzie.leelaz, "changeAwaitingMove"));
      askUntilTheWaitEnds(game, false, () -> manager.switchEngine(2, true));
    }
  }

  /** It keeps both engines to itself until the board is confirmed, but not from its own end. */
  @ParameterizedTest
  @ValueSource(strings = {"loses the primary", "loses the secondary", "turns the secondary off"})
  void anAutomaticRestartEndsWithTheEngineThatItWaitsFor(
      String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz primary = Lizzie.leelaz;
      Leelaz secondary = Lizzie.leelaz2;
      beginAChangeBehindAMove(game, "restart the primary by itself", 60_000L);
      if (action.equals("turns the secondary off")) game.pair.manager.killThisEngines2();
      else {
        Leelaz lost = action.equals("loses the primary") ? primary : secondary;
        ((Process) getLeelazField(lost, "process")).destroyForcibly();
      }
      awaitCondition(
          () -> primary.isLifecycleFree() && secondary.isLifecycleFree(),
          () -> "still waiting, " + game,
          15);
      // It stays in use, and gets the board after its move.
      if (action.equals("loses the primary")) {
        assertTrue(secondary.isLoaded(), game::toString);
        game.replies("B", "D4");
      }
    }
  }

  /** The engine that is to confirm the board is still busy with a move that it was asked for. */
  private static void beginAChangeBehindAMove(PairGame game, String change, long limit)
      throws Exception {
    Leelaz secondary = Lizzie.leelaz2;
    game.userPlays(2, 2);
    game.awaitAsked("A", 1);
    if (secondary != null) game.awaitAsked("B", 1);
    boolean automatic = change.equals("restart the primary by itself");
    boolean primary = automatic || change.endsWith("the primary");
    if (primary) {
      game.replies("A", "Q16");
      awaitCondition(() -> PairGame.shown().equals("{C17=B, Q16=W}"));
    }
    for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = limit;
    Leelaz waitedFor = primary ? secondary : Lizzie.leelaz;
    game.awaitRestoreBehindTheRequest(waitedFor, () -> change(game.pair.manager, change));
    if (!automatic) awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.SWITCHING);
    awaitCondition(
        () -> {
          try {
            return getLeelazField(waitedFor, "changeAwaitingMove") != null;
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        },
        () -> "the change does not wait, " + game,
        15);
  }

  private static void change(EngineManager manager, String change) {
    switch (change) {
      case "add" -> manager.switchEngine(1, false);
      case "replace the secondary" -> manager.switchEngine(2, false);
      case "restart the secondary" -> manager.reStartEngine2();
      case "switch the primary" -> manager.switchEngine(2, true);
      case "restart the primary by itself" -> restartByItself(Lizzie.leelaz);
      case "restart the secondary by itself" -> restartByItself(Lizzie.leelaz2);
      default -> manager.reStartEngine();
    }
  }

  private static void restartByItself(Leelaz engine) {
    try {
      ((Process) getLeelazField(engine, "process")).destroyForcibly().waitFor();
      Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt();
      assertNotNull(attempt);
      attempt.restartClosedEngine();
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }

  /** The change keeps the time to confirm the board, and ends with a request after that. */
  private static void askUntilTheWaitEnds(PairGame game, boolean primary, Runnable request)
      throws Exception {
    request.run();
    Thread.sleep(300L);
    assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, primary));
    Thread.sleep(6000L);
    assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, primary));
    request.run();
    awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.FAILED);
  }

  /** With time for a slow machine, as none of these ends by itself. */
  private static void awaitPhase(
      PairGame game, boolean primary, EngineManager.EngineSwitchUiPhase expected)
      throws InterruptedException {
    awaitCondition(
        () -> phase(game, primary) == expected, () -> phase(game, primary) + ", " + game, 15);
  }

  /** It would start that engine again after the test has turned it off. */
  private static void awaitTheReturnToTheEngineBefore(EngineManager manager) throws Exception {
    Field recovery = EngineManager.class.getDeclaredField("failedRollbackRecovery");
    recovery.setAccessible(true);
    var pending = (java.util.concurrent.atomic.AtomicReference<?>) recovery.get(manager);
    awaitCondition(() -> pending.get() == null, () -> "still returning to the engine before");
  }

  private static EngineManager.EngineSwitchUiPhase phase(PairGame game, boolean primary) {
    return game.pair.manager.engineSwitchUiSnapshot(primary).phase();
  }

  /** The engines are as good as before when the user goes on with another board meanwhile. */
  @ParameterizedTest
  @CsvSource({
    "add, B, clears it", "add, B, resizes it", "add, B, opens a record", "add, B, analyzes",
    "add, B, opens a record with setup stones", "add, B, begins a handicap game",
    "add, A, clears it", "add, A, resizes it", "add, A, opens a record", "add, A, analyzes",
    "add, A, begins a handicap game",
    "replace the secondary, C, opens a record", "replace the secondary, A, clears it",
    "restart the secondary, B, clears it", "restart the secondary, A, opens a record",
    "switch the primary, C, clears it", "switch the primary, C, opens a record",
    "switch the primary, B, clears it", "switch the primary, B, opens a record",
    "restart the primary, A, opens a record", "restart the primary, B, clears it"
  })
  void aChangeGoesOnWithTheBoardThatTheUserHasMeanwhile(
      String change, String confirming, String action,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", change.equals("add") ? null : "B")) {
      beginAChangeThatWaitsFor(game, change, confirming, 20_000L);
      theUser(game, action);
      Files.delete(GameGtpFixture.hold(game.directory, confirming));
      awaitPhase(game, change.endsWith("the primary"), EngineManager.EngineSwitchUiPhase.ACTIVE);
      if (action.equals("begins a handicap game")) {
        game.awaitAsked("A", 1);
        // The same move, as the secondary keeps one of its own.
        game.replies("A", "K10");
        game.replies("B", "K10");
        awaitCondition(() -> PairGame.shown().contains("K10=W"));
      }
      awaitTheBoardEverywhere(game);
    }
  }

  /** The user is told so once, and can choose as soon as the engine runs again. */
  @ParameterizedTest
  @CsvSource({
    "restart the primary, chooses another, starts",
    "restart the primary, chooses another, gets the board",
    "restart the primary, chooses another, gets a later board",
    "restart the primary, restarts it again, starts",
    "restart the primary, restarts it again, gets the board",
    "restart the primary, turns it off, starts",
    "restart the primary, turns it off, gets the board",
    "restart the secondary, chooses another, starts",
    "restart the secondary, chooses another, gets the board",
    "restart the secondary, restarts it again, starts",
    "restart the secondary, restarts it again, gets the board",
    "restart the primary by itself, chooses another, starts",
    "restart the primary by itself, chooses another, gets the board",
    "switch the primary, chooses another, starts",
    "switch the primary, chooses another, gets the board"
  })
  void aRefusedRequestLeavesTheStartOfAnEngineAlone(
      String change, String request, String during, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    boolean primary = !change.endsWith("the secondary");
    try (PairGame game = new PairGame(root, "KataGo", primary ? null : "B")) {
      TrustedUpdateEngineManager manager = game.pair.manager;
      boolean automatic = change.endsWith("by itself");
      String name = change.startsWith("switch") ? "C" : primary ? "A" : "B";
      Runnable ask = request(manager, request, primary, name.equals("C") ? 0 : 2);
      Runnable goOn = beginAChangeHeldWhile(game, change, name, during);
      String stones = PairGame.shown();
      long begun = manager.engineSwitchUiSnapshot(primary).token();
      SwingUtilities.invokeAndWait(ask);
      awaitCondition(() -> manager.refusals.get() == 1, () -> "not refused, " + game, 15);
      goOn.run();
      if (!automatic) {
        awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
        assertEquals(begun, manager.engineSwitchUiSnapshot(primary).token());
      }
      game.awaitEverywhere(stones);
      Leelaz started = primary ? Lizzie.leelaz : Lizzie.leelaz2;
      assertSame(game.created.get(name), started);
      assertTrue(started.isLoaded());
      assertEquals(1, manager.refusals.get());
      if (!request.equals("chooses another") || name.equals("C")) return;
      awaitCondition(started::isLifecycleFree, () -> "still restarting, " + game, 15);
      SwingUtilities.invokeAndWait(ask);
      awaitChosen(game, "C", primary);
    }
  }

  /** From then on the restart no longer holds the engine, and makes way for what comes next. */
  @ParameterizedTest
  @CsvSource({
    "restart the primary, chooses another, C",
    "restart the primary, restarts it again, A",
    "restart the secondary, chooses another, C",
    "restart the secondary, restarts it again, B"
  })
  void aRequestIsTakenWhileARestartedEngineConfirmsTheBoard(
      String change, String request, String chosen, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    boolean primary = change.endsWith("the primary");
    try (PairGame game = new PairGame(root, "KataGo", primary ? null : "B")) {
      TrustedUpdateEngineManager manager = game.pair.manager;
      String name = primary ? "A" : "B";
      beginAChangeThatWaitsFor(game, change, name, 20_000L);
      long before = manager.engineSwitchUiSnapshot(primary).token();
      SwingUtilities.invokeAndWait(request(manager, request, primary, 2));
      awaitCondition(
          () -> manager.engineSwitchUiSnapshot(primary).token() > before,
          () -> "not taken, " + game,
          15);
      Files.delete(GameGtpFixture.hold(game.directory, name));
      awaitChosen(game, chosen, primary);
      assertEquals(0, manager.refusals.get());
    }
  }

  @Test
  void theUserChoosesAnotherEngineAfterARestartThatFailed(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Leelaz engine = Lizzie.leelaz;
      Runnable goOn = beginAChangeHeldWhile(game, "restart the primary", "A", "starts");
      processOf(engine).destroyForcibly().waitFor();
      goOn.run();
      awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.FAILED);
      awaitCondition(engine::isLifecycleFree, () -> "still restarting, " + game, 15);
      SwingUtilities.invokeAndWait(() -> game.pair.manager.switchEngine(2, true));
      awaitChosen(game, "C", true);
      assertEquals(0, game.pair.manager.refusals.get());
    }
  }

  private static Runnable request(
      EngineManager manager, String request, boolean primary, int another) {
    return switch (request) {
      case "chooses another" -> () -> manager.switchEngine(another, primary);
      case "restarts it again" -> primary ? manager::reStartEngine : manager::reStartEngine2;
      default -> manager::killThisEngines;
    };
  }

  private static void awaitChosen(PairGame game, String name, boolean primary) throws Exception {
    awaitCondition(
        () -> {
          var shown = game.pair.manager.engineSwitchUiSnapshot(primary);
          return shown.phase() == EngineManager.EngineSwitchUiPhase.ACTIVE
              && shown.targetName().equals(name);
        },
        () -> name + " is not chosen, " + phase(game, primary) + ", " + game,
        20);
    game.awaitEverywhere(PairGame.shown());
    assertSame(game.created.get(name), primary ? Lizzie.leelaz : Lizzie.leelaz2);
    assertTrue(game.created.get(name).isLoaded());
  }

  /** The engine called {@code name} does not get past that part until the returned action runs. */
  private static Runnable beginAChangeHeldWhile(
      PairGame game, String change, String name, String during) throws Exception {
    OrderedStartLeelaz engine = game.created.get(name);
    if (during.equals("starts")) {
      beginWithTwoStones(game);
      CountDownLatch held = new CountDownLatch(1);
      CountDownLatch goOn = new CountDownLatch(1);
      engine.beforeCommand(
          "boardsize 19",
          () -> {
            held.countDown();
            assertTrue(goOn.await(30, TimeUnit.SECONDS));
          });
      game.change(() -> change(game.pair.manager, change));
      assertTrue(held.await(15, TimeUnit.SECONDS), game::toString);
      return goOn::countDown;
    }
    // Only setup stones make the restore wait for the engine, which gets them from a file.
    Path hold = GameGtpFixture.hold(game.directory, name);
    Path setup = Files.writeString(game.directory.resolve("setup"), "loadsgf");
    int before;
    if (during.equals("gets a later board")) {
      beginAChangeThatWaitsFor(game, change, name, 20_000L);
      before = game.told(name, "loadsgf").size();
      theUser(game, "opens a record with setup stones");
      Files.move(setup, hold, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    } else {
      theUser(game, "opens a record with setup stones");
      game.awaitEverywhere(PairGame.shown());
      engine.restoreTimeoutMillis = 20_000L;
      before = game.told(name, "loadsgf").size();
      Files.move(setup, hold);
      game.change(() -> change(game.pair.manager, change));
    }
    awaitCondition(
        () -> game.told(name, "loadsgf").size() > before, () -> "no restore, " + game, 15);
    return () -> assertTrue(hold.toFile().delete());
  }

  /** The restore of a record cannot begin while the change sends the board, and tries again. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aChangeWaitsForTheRestoreThatFollowsOneThatGaveUp(
      boolean begun, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      OrderedStartLeelaz added = beginAChangeThatWaitsFor(game, "add", "B", 20_000L);
      Leelaz.PositionRestore gaveUp = Lizzie.leelaz.capturePositionRestore(added);
      if (begun) {
        Runnable refused =
            () -> {
              throw new IllegalStateException("The engines are taken");
            };
        assertThrows(IllegalStateException.class, () -> gaveUp.execute(refused));
      } else {
        gaveUp.cancel();
      }
      Files.delete(GameGtpFixture.hold(game.directory, "B"));
      // The change has its reply now, and only the next restore brings a board to confirm.
      Thread.sleep(500L);
      assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, false));
      theUser(game, "opens a record with setup stones");
      awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.ACTIVE);
      awaitTheBoardEverywhere(game);
    }
  }

  /**
   * The user goes on from a record that is still being analysed. That analysis ends during the game,
   * while the engine thinks. Only a board that has changed since the record is sent again then.
   */
  @ParameterizedTest
  @CsvSource({
    "true, false, user", "true, false, engine", "true, true, user", "true, true, engine",
    // Without an analysis of the record.
    "false, false, user", "false, true, engine"
  })
  void theEndOfTheAnalysisOfARecordLeavesTheEngineItsMove(
      boolean analysed, boolean pair, String first, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", pair ? "B" : null)) {
      Lizzie.config.autoQuickAnalyzeOnLoad = analysed;
      Lizzie.config.genmoveGameNoTime = true;
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      theUser(game, "opens a record");
      AtomicReference<AutomaticQuickAnalysisTask> analysis = new AtomicReference<>();
      if (analysed) {
        Field field = LizzieFrame.class.getDeclaredField("automaticQuickAnalysisTask");
        field.setAccessible(true);
        awaitCondition(
            () -> {
              try {
                analysis.set((AutomaticQuickAnalysisTask) field.get(Lizzie.frame));
              } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
              }
              // The window has the analysis before that has started.
              return analysis.get() != null && analysis.get().isActive();
            },
            () -> "the record is not analysed, " + game,
            15);
        assertTrue(analysis.get().isActive());
      }
      game.awaitEverywhere("{K10=B, L11=W}");

      boolean engineFirst = first.equals("engine");
      List<String> engines = pair ? List.of("A", "B") : List.of("A");
      SwingUtilities.invokeAndWait(
          () -> Lizzie.frame.continueAiPlaying(true, engineFirst, true, false));
      if (!engineFirst) game.userPlays(2, 2);
      for (String engine : engines) game.awaitAsked(engine, 1);
      if (analysed) {
        awaitCondition(
            () -> !analysis.get().isActive(), () -> "the analysis goes on, " + game, 15);
      }
      // What the end of the analysis sends is on its way to the engines now.
      SwingUtilities.invokeAndWait(() -> {});
      for (String engine : engines) game.replies(engine, "R4");
      game.awaitEverywhere(
          engineFirst ? "{K10=B, L11=W, R4=B}" : "{C17=B, K10=B, L11=W, R4=W}");

      SwingUtilities.invokeAndWait(
          () -> Lizzie.board.place(3, 3, engineFirst ? Stone.WHITE : Stone.BLACK));
      for (String engine : engines) game.awaitAsked(engine, 2);
      for (String engine : engines) game.replies(engine, "S5");
      game.awaitEverywhere(
          engineFirst
              ? "{D16=W, K10=B, L11=W, R4=B, S5=B}"
              : "{C17=B, D16=B, K10=B, L11=W, R4=W, S5=W}");

      SwingUtilities.invokeAndWait(() -> Lizzie.frame.stopAiPlayingAndPolicy());
      assertFalse(Lizzie.frame.isPlayingAgainstLeelaz);
      assertAnalyzes(game);
    }
  }

  /** It keeps both engines to itself, so they get what the user does only from the restart. */
  @ParameterizedTest
  @CsvSource({
    "A, moves", "A, takes back", "A, clears it", "A, resizes it", "A, opens a record",
    "B, moves", "B, takes back", "B, clears it", "B, resizes it"
  })
  void anAutomaticRestartBringsTheBoardThatTheUserHasMeanwhile(
      String confirming, String action, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      beginAChangeThatWaitsFor(game, "restart the primary by itself", confirming, 20_000L);
      theUser(game, action);
      Files.delete(GameGtpFixture.hold(game.directory, confirming));
      awaitCondition(
          () -> Lizzie.leelaz.isLifecycleFree() && Lizzie.leelaz2.isLifecycleFree(),
          () -> "still restarting, " + game,
          15);
      awaitTheBoardEverywhere(game);
    }
  }

  /** The restart sends the board just before the restore of the record that brings it too. */
  @Test
  void anAutomaticRestartEndsWhenItKeepsARestoreFromTheEngines(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz primary =
          beginAChangeThatWaitsFor(game, "restart the primary by itself", "A", 20_000L);
      Object[] before = {lineageOf(primary), lineageOf(Lizzie.leelaz2)};
      CountDownLatch confirmed = new CountDownLatch(1);
      CountDownLatch captured = new CountDownLatch(1);
      primary.onBarrierBegin =
          () -> {
            confirmed.countDown();
            assertDoesNotThrow(() -> captured.await(10, TimeUnit.SECONDS));
          };
      primary.aroundRestoreCapture =
          capture -> {
            assertDoesNotThrow(() -> Files.delete(GameGtpFixture.hold(game.directory, "A")));
            assertDoesNotThrow(() -> confirmed.await(10, TimeUnit.SECONDS));
            Leelaz.PositionRestore restore = capture.get();
            captured.countDown();
            assertDoesNotThrow(
                () ->
                    awaitCondition(
                        () ->
                            isAnother(before[0], primary)
                                && isAnother(before[1], Lizzie.leelaz2)));
            return restore;
          };
      theUser(game, "opens a record");
      assertTrue(captured.await(20, TimeUnit.SECONDS));
      awaitCondition(
          () -> primary.isLifecycleFree() && Lizzie.leelaz2.isLifecycleFree(),
          () -> "still restarting, " + game,
          15);
      awaitTheBoardEverywhere(game);
    }
  }

  /** A restore that was refused has sent nothing, so the board that the restart sent is right. */
  @Test
  void anAutomaticRestartGoesOnWhenARestoreForOneBoardBeforeIsRefused(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz primary =
          beginAChangeThatWaitsFor(game, "restart the primary by itself", "A", 20_000L);
      Leelaz secondary = Lizzie.leelaz2;
      Leelaz.PositionRestore restore = primary.capturePositionRestore(secondary);
      CountDownLatch sent = new CountDownLatch(1);
      Object before = lineageOf(secondary);
      secondary.sendCommand("boardsize 19");
      awaitCondition(() -> isAnother(before, secondary));
      // The secondary has another board, so nothing is sent.
      assertThrows(IllegalStateException.class, () -> restore.execute(sent::countDown));
      assertEquals(1, sent.getCount());
      theUser(game, "moves");
      Files.delete(GameGtpFixture.hold(game.directory, "A"));
      awaitCondition(
          () -> primary.isLifecycleFree() && secondary.isLifecycleFree(),
          () -> "still restarting, " + game,
          15);
      awaitTheBoardEverywhere(game);
    }
  }

  /** Nothing else can bring a board to the engines that the restart keeps to itself. */
  @ParameterizedTest
  @ValueSource(strings = {"A", "B"})
  void anAutomaticRestartFailsAtOnceWhenARestoreMeanwhileGivesUp(
      String confirming, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      beginAChangeThatWaitsFor(game, "restart the primary by itself", confirming, 20_000L);
      theUser(game, "opens a record without liberties");
      Files.delete(GameGtpFixture.hold(game.directory, confirming));
      awaitCondition(
          () -> Lizzie.leelaz.isLifecycleFree() && Lizzie.leelaz2.isLifecycleFree(),
          () -> "still restarting, " + game,
          5);
      assertFalse(Lizzie.leelaz.isLoaded());
    }
  }

  /** Only the restarted engine has failed. The other one has missed the move, and gets it. */
  @ParameterizedTest
  @CsvSource({
    "B, starts", "B, confirms the board", "A, starts", "A, confirms the board",
    "B, waits for the other one", "A, waits for the other one"
  })
  void anAutomaticRestartThatFailsLeavesTheOtherEngineInUse(
      String restarted, String when, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz engine = game.created.get(restarted);
      OrderedStartLeelaz other = game.created.get(restarted.equals("A") ? "B" : "A");
      String change =
          restarted.equals("A") ? "restart the primary by itself" : "restart the secondary by itself";
      String confirming = when.startsWith("waits") ? other.oriEnginename : restarted;
      if (when.equals("starts")) {
        beginWithTwoStones(game);
        Files.createFile(GameGtpFixture.hold(game.directory, restarted));
        Process ended = processOf(engine);
        game.change(() -> change(game.pair.manager, change));
        awaitCondition(() -> processOfOrNull(engine) != ended && engine.isStarted());
      } else {
        beginAChangeThatWaitsFor(game, change, confirming, 20_000L);
      }
      theUser(game, "moves");
      processOf(engine).destroyForcibly();
      Files.delete(GameGtpFixture.hold(game.directory, confirming));
      awaitCondition(
          () -> engine.isLifecycleFree() && other.isLifecycleFree(),
          () -> "still restarting, " + game,
          15);
      assertFalse(engine.isLoaded());
      assertTrue(other.isLoaded(), () -> "the other one is out of use, " + game);
      awaitCondition(
          () -> game.known(other).equals(PairGame.shown()),
          () -> "another board, " + game + ", told " + game.told(other.oriEnginename, ""),
          15);
      if (restarted.equals("A")) {
        assertGoesOnWithAnotherPartner(game, other);
      } else {
        assertAnalyzes(game);
        assertGoesOnAnalyzing(game, 12);
      }
    }
  }

  /** What the primary did before the restart goes on by itself, from the board of the user. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theGameOrTheAnalysisGoesOnWhenTheRestartOfTheSecondaryFails(
      boolean isGame, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz secondary = game.created.get("B");
      if (isGame) {
        game.userPlays(2, 2);
        game.awaitAsked("A", 1);
        game.awaitAsked("B", 1);
        game.replies("B", "Q16");
        game.replies("A", "Q16");
        game.awaitEverywhere("{C17=B, Q16=W}");
      } else {
        beginWithTwoStones(game);
        SwingUtilities.invokeAndWait(EngineManagerLifecycleReservationTest::theUserAnalyzes);
        awaitAnalysesOfBoth(game, 1);
        awaitQuiet(game, "A");
      }
      Path hold = Files.createFile(GameGtpFixture.hold(game.directory, "B"));
      Process ended = processOf(secondary);
      game.change(() -> restartByItself(secondary));
      awaitCondition(() -> processOfOrNull(secondary) != ended && secondary.isStarted());
      theUser(game, "moves");
      int analyzed = game.told("A", "kata-analyze").size();
      processOf(secondary).destroyForcibly();
      Files.delete(hold);
      if (isGame) {
        game.awaitAsked("A", 2);
        game.replies("A", "D4");
        game.awaitEverywhere("{C17=B, D4=W, K10=B, Q16=W}");
        assertEquals(2, game.timesAsked("A"));
      } else {
        awaitAnalyses(game, "A", analyzed + 1);
        game.awaitEverywhere("{C17=B, D16=W, K10=B}");
      }
    }
  }

  /** Nobody knows which board it has, so it is as good as the one that has ended. */
  @Test
  void theOtherEngineOfAFailedRestartIsNotUsedIfItRefusesTheBoard(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz engine =
          beginAChangeThatWaitsFor(game, "restart the secondary by itself", "B", 20_000L);
      Leelaz primary = Lizzie.leelaz;
      refuseTheBoard(game, "A");
      theUser(game, "moves");
      int analyzed = game.told("A", "kata-analyze").size();
      processOf(engine).destroyForcibly();
      Files.delete(GameGtpFixture.hold(game.directory, "B"));
      awaitCondition(() -> !primary.isLoaded(), () -> "still in use, " + game, 15);
      assertEquals(analyzed, game.told("A", "kata-analyze").size());
    }
  }

  /** The board has setup stones, and a loadsgf is given up long before the move is there. */
  @ParameterizedTest
  @ValueSource(strings = {"A", "B"})
  void theOtherEngineOfAFailedRestartMayThinkForLong(
      String restarted, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz other = game.created.get(restarted.equals("A") ? "B" : "A");
      openARecordWithSetupStones(game);
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = true);
      game.userPlays(9, 9);
      game.awaitAsked("A", 1);
      game.awaitAsked("B", 1);
      Leelaz.setLoadSgfTimeoutsForTest(200L, 1000L);
      failToRestart(game, restarted);
      Thread.sleep(2500L);
      assertTrue(other.isLoaded(), () -> "out of use while it thinks, " + game);
      game.replies(other.oriEnginename, "Q16");
      if (restarted.equals("B")) awaitCondition(() -> PairGame.shown().contains("Q16=W"));
      awaitCondition(
          () -> game.known(other).equals(PairGame.shown()),
          () -> "another board, " + game + ", told " + game.told(other.oriEnginename, ""),
          15);
      awaitCondition(() -> !other.awaitsMissedMoves());
      assertTrue(other.isLoaded(), game::toString);
    } finally {
      Leelaz.resetLoadSgfTimeoutsForTest();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"A", "B"})
  void theOtherEngineOfAFailedRestartIsNotUsedIfItNeverTakesTheBoard(
      String restarted, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz other = game.created.get(restarted.equals("A") ? "B" : "A");
      openARecordWithSetupStones(game);
      Leelaz.setLoadSgfTimeoutsForTest(200L, 1000L);
      Path hold = GameGtpFixture.hold(game.directory, other.oriEnginename);
      Files.writeString(hold, "loadsgf");
      failToRestart(game, restarted);
      awaitCondition(() -> !other.isLoaded(), () -> "still in use, " + game, 15);
      assertFalse(other.awaitsMissedMoves());
      Files.delete(hold);
    } finally {
      Leelaz.resetLoadSgfTimeoutsForTest();
    }
  }

  /** The restore of its earlier process ends late, and says nothing about the new one. */
  @ParameterizedTest
  @CsvSource({"A, the user", "B, the user", "A, itself", "B, itself"})
  void theOtherEngineOfAFailedRestartStaysInUseAfterARestartOfItsOwn(
      String name, String restartedBy, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz other = game.created.get(name);
      boolean primary = name.equals("A");
      beginWithTwoStones(game);
      for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = 20_000L;
      Path hold = Files.createFile(GameGtpFixture.hold(game.directory, name));
      failToRestart(game, primary ? "B" : "A");
      awaitCondition(() -> awaitsRestore(other), () -> "no restore waits, " + game, 15);
      Process hanging = processOf(other);
      game.change(
          () -> {
            if (restartedBy.equals("itself")) restartByItself(other);
            else if (primary) game.pair.manager.reStartEngine();
            else game.pair.manager.reStartEngine2();
          });
      awaitCondition(
          () -> processOfOrNull(other) != hanging, () -> "no new process, " + game, 15);
      Files.delete(hold);
      if (restartedBy.equals("the user")) {
        awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      }
      awaitCondition(
          () -> other.isLifecycleFree() && !other.awaitsMissedMoves(),
          () -> "still restarting, " + game,
          15);
      assertTrue(other.isLoaded(), () -> "out of use after its restart, " + game);
      awaitCondition(
          () -> game.known(other).equals(PairGame.shown()),
          () -> "another board, " + game + ", told " + game.told(name, ""),
          15);
    }
  }

  /** The user restarts it just after its earlier process was found to lack the board. */
  @ParameterizedTest
  @ValueSource(strings = {"A", "B"})
  void theOtherEngineOfAFailedRestartStaysInUseIfRestartedAsItIsGivenUp(
      String name, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    CountDownLatch restarted = new CountDownLatch(1);
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz other = game.created.get(name);
      boolean primary = name.equals("A");
      beginWithTwoStones(game);
      refuseTheBoard(game, name);
      AtomicReference<Thread> givingUp = new AtomicReference<>();
      ((PairGameBoard) Lizzie.board).onGivingUpTheOtherEngine =
          () -> {
            givingUp.set(Thread.currentThread());
            try {
              restarted.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          };
      failToRestart(game, primary ? "B" : "A");
      awaitCondition(() -> givingUp.get() != null, () -> "not given up, " + game, 15);
      Process earlier = processOf(other);
      Files.delete(GameGtpFixture.commands(game.directory, name));
      game.change(
          () -> {
            if (primary) game.pair.manager.reStartEngine();
            else game.pair.manager.reStartEngine2();
          });
      awaitCondition(
          () -> processOfOrNull(other) != earlier, () -> "no new process, " + game, 15);
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      assertTrue(other.isLoaded(), () -> "not restarted, " + game);
      restarted.countDown();
      awaitCondition(() -> !PairGameBoard.isGivingUpTheOtherEngine(givingUp.get()));
      assertTrue(other.isLoaded(), () -> "out of use after its restart, " + game);
    } finally {
      restarted.countDown();
    }
  }

  /** The game brings its own board to its engines, and has begun while this one was thinking. */
  @Test
  void theOtherEngineOfAFailedRestartIsLeftToTheEngineGameThatHasBegun(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    Field active = EngineManager.class.getDeclaredField("activeEngineGameTransaction");
    active.setAccessible(true);
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz other = game.created.get("B");
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      game.awaitAsked("B", 1);
      failToRestart(game, "A");
      assertTrue(other.awaitsMissedMoves(), game::toString);
      int before = game.told("B", "clear_board").size();
      active.set(null, allocate(EngineManager.EngineGameOwnerTransaction.class));
      try {
        game.replies("B", "Q16");
        awaitCondition(() -> !other.awaitsMissedMoves(), () -> "still waits, " + game, 15);
        assertEquals(before, game.told("B", "clear_board").size(), game::toString);
        assertTrue(other.isLoaded(), game::toString);
      } finally {
        active.set(null, null);
      }
    }
  }

  /** The change has the other engine while that one thinks, and may end without the board. */
  @ParameterizedTest
  @CsvSource({
    "A, starts", "B, starts", "A, does not start", "B, does not start",
    "A, 'does not start, nor does the other one take the board'",
    "B, 'does not start, nor does the other one take the board'"
  })
  void theOtherEngineOfAFailedRestartGetsTheBoardAfterTheUserRestartsTheFailedOne(
      String restarted, String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz failed = game.created.get(restarted);
      OrderedStartLeelaz other = game.created.get(restarted.equals("A") ? "B" : "A");
      boolean primary = restarted.equals("A");
      boolean takesTheBoard = !how.contains("nor");
      thinkOverSetupStones(game);
      failToRestartWhileItThinks(game, restarted, other);
      failed.startRequested = new CountDownLatch(1);
      failed.mayStart = new CountDownLatch(1);
      game.change(
          () -> {
            if (primary) game.pair.manager.reStartEngine();
            else game.pair.manager.reStartEngine2();
          });
      awaitLatch(failed.startRequested);
      replyAndTakeBack(game, other);
      assertFalse(game.known(other).equals(PairGame.shown()), game::toString);
      if (takesTheBoard) assertTrue(other.isLoaded(), () -> "out of use in the change, " + game);

      if (how.equals("starts")) {
        failed.mayStart.countDown();
        awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      } else {
        Leelaz.setLoadSgfTimeoutsForTest(200L, 1000L);
        Process ended = processOfOrNull(failed);
        Path hold = Files.createFile(GameGtpFixture.hold(game.directory, restarted));
        failed.mayStart.countDown();
        awaitCondition(() -> processOfOrNull(failed) != ended && failed.isStarted());
        if (!takesTheBoard) {
          Files.writeString(GameGtpFixture.hold(game.directory, other.oriEnginename), "loadsgf");
        }
        processOf(failed).destroyForcibly();
        Files.delete(hold);
        awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.FAILED);
      }
      awaitNoMissedMoves(game, other);
      if (takesTheBoard) {
        assertTrue(other.isLoaded(), () -> "out of use, " + game);
        awaitCondition(
            () -> game.known(other).equals(PairGame.shown()),
            () -> "another board, " + game + ", told " + game.told(other.oriEnginename, ""),
            15);
      } else {
        awaitCondition(() -> !other.isLoaded(), () -> "in use without the board, " + game, 15);
        Files.delete(GameGtpFixture.hold(game.directory, other.oriEnginename));
      }
    } finally {
      Leelaz.resetLoadSgfTimeoutsForTest();
    }
  }

  /** Somebody else has the other engine at the moment when it could get the board. */
  @ParameterizedTest
  @CsvSource({
    "A, is let go of", "B, is let go of", "A, dies", "B, dies", "A, is left to an engine game",
    "B, is left to an engine game"
  })
  void theOtherEngineOfAFailedRestartIsAwaitedWhileSomebodyHasIt(
      String restarted, String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    Field active = EngineManager.class.getDeclaredField("activeEngineGameTransaction");
    active.setAccessible(true);
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz other = game.created.get(restarted.equals("A") ? "B" : "A");
      thinkOverSetupStones(game);
      failToRestartWhileItThinks(game, restarted, other);
      int boards;
      try (var reservation = other.beginExclusiveGtpLifecycleReservation()) {
        assertNotNull(reservation);
        replyAndTakeBack(game, other);
        boards = game.told(other.oriEnginename, "loadsgf").size();
        if (how.equals("dies")) processOf(other).destroyForcibly();
        if (how.contains("game")) {
          active.set(null, allocate(EngineManager.EngineGameOwnerTransaction.class));
        }
        if (!how.equals("is let go of")) awaitNoMissedMoves(game, other);
      } finally {
        active.set(null, null);
      }
      if (how.equals("is let go of")) {
        awaitNoMissedMoves(game, other);
        // The primary has taken the move back as well, so its stones alone do not tell.
        assertTrue(game.told(other.oriEnginename, "loadsgf").size() > boards, game::toString);
        awaitCondition(
            () -> game.known(other).equals(PairGame.shown()),
            () -> "another board, " + game + ", told " + game.told(other.oriEnginename, ""),
            15);
        assertTrue(other.isLoaded(), game::toString);
      }
    }
  }

  /** Whoever had the restore refused has let go before anybody could see who that was. */
  @ParameterizedTest
  @ValueSource(strings = {"A", "B"})
  void theOtherEngineOfAFailedRestartGetsTheBoardAfterARefusalThatIsOver(
      String restarted, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz other = game.created.get(restarted.equals("A") ? "B" : "A");
      thinkOverSetupStones(game);
      failToRestartWhileItThinks(game, restarted, other);
      CountDownLatch refused = new CountDownLatch(1);
      other.onRestoreAlone = other::beginInitialBoardSynchronization;
      other.onRefusal =
          () -> {
            other.endInitialBoardSynchronization();
            refused.countDown();
          };
      game.replies(other.oriEnginename, "Q16");
      awaitLatch(refused);
      awaitNoMissedMoves(game, other);
      assertTrue(other.isLoaded(), () -> "out of use, " + game);
      awaitCondition(
          () -> game.known(other).equals(PairGame.shown()),
          () -> "another board, " + game + ", told " + game.told(other.oriEnginename, ""),
          15);
    }
  }

  private static void thinkOverSetupStones(PairGame game) throws Exception {
    openARecordWithSetupStones(game);
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = true);
    game.userPlays(9, 9);
    game.awaitAsked("A", 1);
    game.awaitAsked("B", 1);
  }

  /** Returns when what waited for the reply was done. */
  private static void replyAndTakeBack(PairGame game, OrderedStartLeelaz engine)
      throws Exception {
    CountDownLatch replied = engine.repliesUsed = new CountDownLatch(1);
    game.replies(engine.oriEnginename, "Q16");
    awaitLatch(replied);
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
    takeBack(1);
  }

  /** Neither too few nor too many: the engine would refuse to move, or move without the board. */
  private static void awaitNoMissedMoves(PairGame game, Leelaz engine) throws Exception {
    awaitCondition(() -> !engine.awaitsMissedMoves(), () -> "still waits, " + game, 15);
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(0, getLeelazField(engine, "missedMoveRestores"));
  }

  private static void openARecordWithSetupStones(PairGame game) throws Exception {
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
    Lizzie.config.loadSgfLast = true;
    theUser(game, "opens a record with setup stones");
    awaitTheBoardEverywhere(game);
    // It begins a little later, and would send the board once more in a game that has begun.
    awaitCondition(() -> !game.told("A", "kata-analyze").isEmpty(), () -> "no analysis, " + game);
  }

  /** It ends by itself, and again while it starts. */
  private static void failToRestart(PairGame game, String name) throws Exception {
    OrderedStartLeelaz engine = game.created.get(name);
    Path hold = Files.createFile(GameGtpFixture.hold(game.directory, name));
    Process ended = processOf(engine);
    game.change(() -> restartByItself(engine));
    awaitCondition(() -> processOfOrNull(engine) != ended && engine.isStarted());
    processOf(engine).destroyForcibly();
    Files.delete(hold);
    awaitCondition(engine::isLifecycleFree, () -> "still restarting, " + game, 15);
  }

  /** Returns when the board for the other engine waits for its move, which is after the restart. */
  private static void failToRestartWhileItThinks(
      PairGame game, String name, OrderedStartLeelaz other) throws Exception {
    CountDownLatch waits = other.waitsForReplies = new CountDownLatch(1);
    failToRestart(game, name);
    awaitLatch(waits);
  }

  /** The restarted engine has the board or will have it, whatever becomes of the other one. */
  @ParameterizedTest
  @CsvSource({
    "A, dies", "A, is turned off", "B, dies", "B, is turned off", "B, does not reply",
    "starts, dies", "starts, is turned off"
  })
  void anAutomaticRestartGoesOnWithoutTheOtherEngine(
      String waitsFor, String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz primary = game.created.get("A");
      Leelaz secondary = Lizzie.leelaz2;
      String confirming = waitsFor.equals("starts") ? "A" : waitsFor;
      Path hold = GameGtpFixture.hold(game.directory, confirming);
      if (waitsFor.equals("starts")) {
        beginWithTwoStones(game);
        Files.createFile(hold);
        Process ended = processOf(primary);
        game.change(() -> change(game.pair.manager, "restart the primary by itself"));
        awaitCondition(() -> processOfOrNull(primary) != ended && primary.isStarted());
      } else {
        long limit = how.equals("does not reply") ? 3000L : 20_000L;
        beginAChangeThatWaitsFor(game, "restart the primary by itself", confirming, limit);
      }
      theUser(game, "moves");
      if (!how.equals("does not reply")) end(game, secondary, how);
      if (!confirming.equals("B")) Files.delete(hold);
      awaitCondition(
          () -> primary.isLifecycleFree() && secondary.isLifecycleFree(),
          () -> "still restarting, " + game,
          15);
      Files.deleteIfExists(hold);
      // The primary does not wait until the end of the process has been cleaned up.
      awaitCondition(
          () -> !(secondary.isLoaded() && secondary.isStarted()),
          () -> "the other one is still in use, " + game,
          15);
      assertTrue(primary.isLoaded(), () -> "the restarted one is out of use, " + game);
      awaitCondition(
          () -> game.known(primary).equals(PairGame.shown()),
          () -> "another board, " + game + ", told " + game.told("A", ""),
          15);
      assertAnalyzes(game);
      assertGoesOnAnalyzing(game, 12);
    }
  }

  private static Process processOfOrNull(Leelaz engine) {
    try {
      return processOf(engine);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** The engine is slow with its reply alone, and has taken all of the earlier board by then. */
  @ParameterizedTest
  @CsvSource({
    "add, B, analyzes", "add, A, opens a record", "switch the primary, C, clears it",
    "restart the primary, A, analyzes", "restart the primary by itself, A, resizes it",
    "add, B, does nothing"
  })
  void aLaterBoardHasTheWholeTimeToBeConfirmed(
      String change, String confirming, String action,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean automatic = change.endsWith("by itself");
    boolean primary = !change.equals("add");
    try (PairGame game = new PairGame(root, "KataGo", automatic ? "B" : null)) {
      OrderedStartLeelaz engine = beginAChangeThatWaitsFor(game, change, confirming, 4000L);
      Path hold = GameGtpFixture.hold(game.directory, confirming);
      Files.writeString(hold, "name");
      Thread.sleep(2000L);
      if (action.equals("does nothing")) {
        awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.FAILED);
        assertFalse(engine.isLoaded());
        Files.delete(hold);
        return;
      }
      theUser(game, action);
      Thread.sleep(2700L);
      if (!automatic) {
        assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, primary));
      }
      Files.delete(hold);
      if (!automatic) awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      awaitCondition(engine::isLifecycleFree, () -> "still restarting, " + game, 15);
      assertTrue(engine.isLoaded(), game::toString);
      game.awaitEverywhere(PairGame.shown());
    }
  }

  /** The restart has compared the board, and still waits for a restore that somebody else began. */
  @ParameterizedTest
  @ValueSource(strings = {"moves", "clears it", "does nothing"})
  void anAutomaticRestartBringsWhatTheUserDoesWhileItWaitsForARestore(
      String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz primary =
          beginAChangeThatWaitsFor(game, "restart the primary by itself", "A", 20_000L);
      Leelaz.ExactSnapshotRestoreAdmission restore =
          primary.captureExactSnapshotRestoreAdmission(
              Leelaz.ExactSnapshotRestoreOwner.BOARD_SYNC, null, Lizzie.leelaz2);
      Object claim = getLeelazField(primary, "lifecycleCompletionClaim");
      Files.delete(GameGtpFixture.hold(game.directory, "A"));
      awaitCondition(
          () -> {
            try {
              return (boolean) getField(claim, "fenceSuccessPending");
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          },
          () -> "it does not wait, " + game,
          15);
      if (!action.equals("does nothing")) theUser(game, action);
      restore.completeBoardSync();
      awaitCondition(
          () -> primary.isLifecycleFree() && Lizzie.leelaz2.isLifecycleFree(),
          () -> "still restarting, " + game,
          15);
      awaitTheBoardEverywhere(game);
    }
  }

  /** Whoever opens the record asks about its rules, and the restart does not ask again. */
  @ParameterizedTest
  @ValueSource(strings = {"accepts them", "refuses them", "moves after accepting them"})
  void anAutomaticRestartLeavesTheRulesOfARecordToTheUser(
      String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      PairGameFrame frame = (PairGameFrame) Lizzie.frame;
      frame.acceptsRules = !action.equals("refuses them");
      boolean isOpen = action.equals("moves after accepting them");
      if (isOpen) {
        theUser(game, "opens a record with unknown rules");
        awaitTheBoardEverywhere(game);
      }
      beginAChangeThatWaitsFor(game, "restart the primary by itself", "A", 20_000L);
      int before = frame.rulesQuestions;
      theUser(game, isOpen ? "moves elsewhere" : "opens a record with unknown rules");
      Files.delete(GameGtpFixture.hold(game.directory, "A"));
      awaitCondition(
          () -> Lizzie.leelaz.isLifecycleFree() && Lizzie.leelaz2.isLifecycleFree(),
          () -> "still restarting, " + game,
          15);
      if (!frame.acceptsRules) {
        awaitCondition(() -> frame.rulesQuestions == before + 1);
        assertTrue(Lizzie.leelaz.isLoaded() && Lizzie.leelaz2.isLoaded());
        assertTrue(Lizzie.board.isEngineAlignmentPending());
        assertEquals(List.of(), game.told("A", "kata-analyze"));
        theUser(game, "opens a record");
      }
      awaitTheBoardEverywhere(game);
      assertEquals(before + (isOpen ? 0 : 1), frame.rulesQuestions);
    }
  }

  /** The record finds the engines taken by the restart, which has sent them the same board. */
  @ParameterizedTest
  @CsvSource({
    "B, takes the engines", "B, has sent the board", "none, takes the engines",
    "none, has sent the board"
  })
  void anAutomaticRestartGoesOnWhenARecordIsRefusedBeforeItSendsAnything(
      String secondary, String restart, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    boolean both = !secondary.equals("none");
    try (PairGame game = new PairGame(root, "KataGo", both ? secondary : null)) {
      ((PairGameFrame) Lizzie.frame).acceptsRules = true;
      OrderedStartLeelaz primary =
          beginAChangeThatWaitsFor(game, "restart the primary by itself", "A", 20_000L);
      CountDownLatch opened = new CountDownLatch(1);
      CountDownLatch taken = new CountDownLatch(1);
      AtomicReference<Leelaz.PositionRestore> refused = new AtomicReference<>();
      primary.aroundRestoreCapture =
          capture -> {
            opened.countDown();
            awaitUninterruptibly(taken);
            refused.set(capture.get());
            return refused.get();
          };
      Runnable refuse =
          () -> {
            taken.countDown();
            awaitTheEndOf(refused);
          };
      if (restart.equals("takes the engines")) primary.afterReservation = refuse;
      else ((PairGameBoard) Lizzie.board).onceSentByARestart = refuse;
      theUser(game, "opens a record with unknown rules");
      assertTrue(opened.await(15, TimeUnit.SECONDS));
      Files.delete(GameGtpFixture.hold(game.directory, "A"));
      awaitCondition(primary::isLifecycleFree, () -> "still restarting, " + game, 15);
      assertNull(primary.afterReservation);
      assertNull(((PairGameBoard) Lizzie.board).onceSentByARestart);
      assertTrue(primary.isLoaded(), "the restarted engine was given up");
      awaitTheBoardEverywhere(game, both);
    }
  }

  /** Nobody knows which board an engine has that was sent only a part of one. */
  @ParameterizedTest
  @ValueSource(strings = {"B", "none"})
  void anAutomaticRestartFailsWhenARecordIsRefusedAfterItSentAPart(
      String secondary, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean both = !secondary.equals("none");
    try (PairGame game = new PairGame(root, "KataGo", both ? secondary : null)) {
      ((PairGameFrame) Lizzie.frame).acceptsRules = true;
      OrderedStartLeelaz primary =
          beginAChangeThatWaitsFor(game, "restart the primary by itself", "A", 20_000L);
      AtomicReference<Leelaz.PositionRestore> refused = new AtomicReference<>();
      primary.aroundRestoreCapture =
          capture -> {
            refused.set(capture.get());
            primary.onRestoreClear =
                () -> {
                  throw new IllegalStateException("the rest is refused");
                };
            return refused.get();
          };
      theUser(game, "opens a record with unknown rules");
      awaitTheEndOf(refused);
      assertNull(primary.onRestoreClear);
      Files.delete(GameGtpFixture.hold(game.directory, "A"));
      awaitCondition(primary::isLifecycleFree, () -> "still restarting, " + game, 15);
      assertFalse(primary.isLoaded());
    }
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    try {
      assertTrue(latch.await(15, TimeUnit.SECONDS));
    } catch (InterruptedException failure) {
      throw new AssertionError(failure);
    }
  }

  private static void awaitTheEndOf(AtomicReference<Leelaz.PositionRestore> restore) {
    try {
      awaitCondition(
          () -> {
            try {
              return restore.get() != null
                  && ((AtomicBoolean) getField(restore.get(), "finished")).get();
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          },
          () -> "the record is not refused",
          15);
    } catch (InterruptedException failure) {
      throw new AssertionError(failure);
    }
  }

  @Test
  void aChangeFailsAtOnceWhenTheNewBoardIsRefused(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      OrderedStartLeelaz added = beginAChangeThatWaitsFor(game, "add", "B", 20_000L);
      Object replaced = lineageOf(added);
      Files.write(GameGtpFixture.commands(game.directory, "B"), List.of("name", "komi", "stop"));
      theUser(game, "clears it");
      awaitCondition(() -> isAnother(replaced, added));
      Files.delete(GameGtpFixture.hold(game.directory, "B"));
      awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.FAILED);
      assertFalse(added.isLoaded());
      assertEquals(0, ((AtomicInteger) getLeelazField(added, "awaitedBoardConfirmations")).get());
    }
  }

  /** Each new board has to be confirmed too, which the user need not wait for longer than once. */
  @ParameterizedTest
  @ValueSource(
      strings = {"turns it off", "loses it", "chooses another engine", "waits for a reply"})
  void aChangeWithOneNewBoardAfterAnotherEndsLikeAnyOther(
      String action, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Leelaz primary = Lizzie.leelaz;
      EngineManager manager = game.pair.manager;
      boolean endsIt = action.equals("turns it off") || action.equals("loses it");
      long limit = endsIt ? 60_000L : 6000L;
      OrderedStartLeelaz added = beginAChangeThatWaitsFor(game, "add", "B", limit);
      long begun = System.nanoTime();
      for (String next : List.of("clears it", "resizes it")) {
        // So that the last board still has time when the user has waited for as long as for one.
        if (!endsIt && next.equals("resizes it")) Thread.sleep(limit / 2);
        Object replaced = lineageOf(added);
        theUser(game, next);
        awaitCondition(() -> isAnother(replaced, added));
        // It confirms the board from before, and then not the one that has taken its place.
        awaitCondition(
            () -> {
              try {
                if (awaitsConfirmation(added)) return true;
                Files.writeString(GameGtpFixture.goOn(game.directory, "B"), "");
                Thread.sleep(50L);
                return awaitsConfirmation(added);
              } catch (IOException | InterruptedException failure) {
                throw new AssertionError(failure);
              }
            },
            () -> "nobody waits for the new board, " + game,
            15);
      }
      long latest = System.nanoTime();
      switch (action) {
        case "turns it off" -> manager.killThisEngines2();
        case "loses it" -> processOf(added).destroyForcibly();
        case "chooses another engine" -> {
          long sinceBegun = TimeUnit.NANOSECONDS.toMillis(latest - begun);
          Thread.sleep(Math.max(0L, limit + 100L - sinceBegun));
          assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, false));
          manager.switchEngine(2, true);
        }
        default -> {}
      }
      long asked = System.nanoTime();
      awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.FAILED);
      if (action.equals("waits for a reply")) {
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - latest);
        assertTrue(took > limit - 1000L, () -> took + " ms");
      } else if (action.equals("chooses another engine")) {
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - asked);
        assertTrue(took < 2000L, () -> took + " ms");
      }
      assertSame(primary, Lizzie.leelaz);
      assertTrue(primary.isLoaded());
      assertEquals(0, ((AtomicInteger) getLeelazField(added, "awaitedBoardConfirmations")).get());
      Files.deleteIfExists(GameGtpFixture.hold(game.directory, "B"));
    }
  }

  /** The other engine has confirmed the board already, or still has time to do so. */
  @ParameterizedTest
  @CsvSource({
    "restart the primary, A, B, dies", "restart the primary, A, B, does not reply",
    "restart the secondary, B, A, dies", "restart the secondary, B, A, does not reply"
  })
  void aRestartedEngineStaysWhenOnlyTheOtherOneFails(
      String change, String restarted, String other, String how,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      boolean primary = restarted.equals("A");
      OrderedStartLeelaz lost = beginAChangeThatWaitsFor(game, change, other, 3000L);
      if (how.equals("dies")) processOf(lost).destroyForcibly();
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      Leelaz stays = game.created.get(restarted);
      assertSame(stays, primary ? Lizzie.leelaz : Lizzie.leelaz2);
      awaitCondition(stays::isLifecycleFree);
      assertTrue(stays.isLoaded());
      if (how.equals("does not reply")) assertFalse(lost.isLoaded());
      assertGoesOnWithAnotherPartner(game, stays);
      Files.deleteIfExists(GameGtpFixture.hold(game.directory, other));
    }
  }

  /** The restarted engine has the board, so the wait for the other one can end without a failure. */
  @ParameterizedTest
  @CsvSource({"restart the primary, A, B", "restart the secondary, B, A"})
  void aRestartedEngineStaysWhenTheUserTurnsTheOtherOneOff(
      String change, String restarted, String other,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      boolean primary = restarted.equals("A");
      EngineManager manager = game.pair.manager;
      OrderedStartLeelaz thinks = game.created.get(other);
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      game.awaitAsked("B", 1);
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      game.change(() -> change(manager, change));
      awaitCondition(
          () -> awaitsConfirmation(thinks), () -> "nobody waits for the board, " + game, 15);
      game.change(primary ? manager::killThisEngines2 : manager::killThisEngines);
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      Leelaz stays = game.created.get(restarted);
      assertSame(stays, primary ? Lizzie.leelaz : Lizzie.leelaz2);
      awaitCondition(stays::isLifecycleFree);
      assertTrue(stays.isLoaded());
      assertGoesOnWithAnotherPartner(game, stays);
    }
  }

  @ParameterizedTest
  @CsvSource({"B, dies", "B, is turned off", "A, dies"})
  void anEngineGoesOnWhenItsPartnerEndsDuringARestoreOfBoth(
      String lost, String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz gone = game.created.get(lost);
      OrderedStartLeelaz stays = game.created.get(lost.equals("B") ? "A" : "B");
      beginARestoreOfBoth(game, 20_000L, 20_000L);
      if (how.equals("dies")) processOf(gone).destroyForcibly();
      else game.change(game.pair.manager::killThisEngines2);
      // The other one still thinks, so that its end is seen at once and not when the time is up.
      awaitCondition(() -> !awaitsRestore(gone), () -> "still waits for it, " + game, 15);
      game.replies(stays.oriEnginename, "Q16");
      // It is asked once more, on its own, and for a moment before that nothing waits for it.
      long[] awaited = {System.nanoTime()};
      awaitCondition(
          () -> {
            if (awaitsRestore(stays)) awaited[0] = System.nanoTime();
            return System.nanoTime() - awaited[0] > TimeUnit.MILLISECONDS.toNanos(300);
          },
          () -> "the restore still waits, " + game,
          15);
      assertTrue(stays.isLoaded());
      assertGoesOnWithAnotherPartner(game, stays);
    }
  }

  /** Nobody thinks about a move, so the engines only have to reply, and the time is long. */
  @ParameterizedTest
  @CsvSource({
    "B, dies", "B, is turned off", "B, has just died before", "B, dies before", "A, dies",
    "alone, dies", "alone, has just died before"
  })
  void aRestoreEndsAtOnceWithAnEngineThatOnlyHasToReply(
      String which, String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean alone = which.equals("alone");
    try (PairGame game = new PairGame(root, "KataGo", alone ? null : "B")) {
      String name = alone ? "A" : which;
      OrderedStartLeelaz gone = game.created.get(name);
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      game.userPlays(2, 2);
      game.awaitEverywhere("{C17=B}");
      for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = 20_000L;
      Path hold = GameGtpFixture.hold(game.directory, name);
      Files.writeString(hold, "name");
      CountDownLatch ended = new CountDownLatch(1);
      boolean before = how.endsWith(" before");
      if (before) {
        game.created.get("A").onConfirmationStart =
            () -> {
              try {
                if (how.startsWith("dies")) processOf(gone).destroyForcibly().waitFor();
                else end(game, gone, "has just died");
              } catch (Exception failure) {
                throw new AssertionError(failure);
              }
              ended.countDown();
            };
      }
      SwingUtilities.invokeAndWait(EngineManagerLifecycleReservationTest::theUserAnalyzes);
      if (before) {
        assertTrue(ended.await(15, TimeUnit.SECONDS), game::toString);
      } else {
        awaitCondition(() -> awaitsRestore(gone), () -> "no restore waits, " + game, 15);
        awaitQuiet(game, name);
        assertTrue(awaitsRestore(gone), "it does not wait for the reply");
        end(game, gone, how);
      }
      if (which.equals("B")) {
        awaitCondition(
            () -> !game.told("A", "kata-analyze").isEmpty(), () -> "no analysis, " + game, 8);
      } else {
        awaitCondition(() -> !awaitsRestore(gone), () -> "still waits for it, " + game, 8);
      }
      if (!alone) assertTrue(game.created.get(which.equals("A") ? "B" : "A").isLoaded());
      Files.delete(hold);
    }
  }

  /** The secondary was chosen for a copy of the analysis, and ends before both are queued. */
  @ParameterizedTest
  @CsvSource({"has just died", "dies"})
  void anAnalysisGoesOutAloneWhenItsPartnerEndsBeforeItGetsTheCopy(
      String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz gone = game.created.get("B");
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      game.userPlays(2, 2);
      game.awaitEverywhere("{C17=B}");
      assertEquals(List.of(), game.told("A", "kata-analyze"));
      CountDownLatch ended = new CountDownLatch(1);
      gone.onAnalysisCopy =
          () -> {
            try {
              // One that ends while the board is sent would fail the restore of both.
              awaitCondition(() -> !hasPendingRestore(Lizzie.leelaz) && !hasPendingRestore(gone));
              end(game, gone, how);
            } catch (Exception failure) {
              throw new AssertionError(failure);
            }
            ended.countDown();
          };
      SwingUtilities.invokeAndWait(EngineManagerLifecycleReservationTest::theUserAnalyzes);
      assertTrue(ended.await(15, TimeUnit.SECONDS), game::toString);
      awaitCondition(
          () -> !game.told("A", "kata-analyze").isEmpty(), () -> "no analysis, " + game, 8);
      awaitQuiet(game, "A");
      assertEquals(1, game.told("A", "kata-analyze").size(), game::toString);
      assertEquals(List.of(), game.told("B", "kata-analyze"));
      assertTrue(Lizzie.leelaz.isLoaded());
    }
  }

  /** The same for a change of the engines, whether another one is beside it or not. */
  @ParameterizedTest
  @CsvSource({
    "add, B, , FAILED", "add, A, , FAILED", "restart the primary, A, , FAILED",
    "switch the primary, C, , FAILED", "switch the primary, C, B, FAILED",
    "restart the secondary, B, B, FAILED", "restart the primary, B, B, ACTIVE",
    "restart the secondary, A, B, ACTIVE"
  })
  void aChangeEndsAtOnceWithAnEngineThatOnlyHasToReply(
      String change, String lost, String secondary, EngineManager.EngineSwitchUiPhase expected,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", secondary)) {
      OrderedStartLeelaz engine = beginAChangeThatWaitsFor(game, change, lost, 20_000L);
      processOf(engine).destroyForcibly();
      boolean primary = change.endsWith("the primary");
      awaitCondition(
          () -> phase(game, primary) == expected, () -> phase(game, primary) + ", " + game, 8);
      Files.deleteIfExists(GameGtpFixture.hold(game.directory, lost));
      awaitTheReturnToTheEngineBefore(game.pair.manager);
    }
  }

  /** The change goes on with the process that an automatic restart starts, however long it takes. */
  @ParameterizedTest
  @CsvSource({
    "add, B, , at once", "add, A, , at once", "switch the primary, C, , at once",
    "switch the primary, C, B, at once", "switch the primary, B, B, at once",
    "restart the primary, A, , at once", "restart the secondary, B, B, at once",
    "restart the secondary, A, B, at once", "add, B, , later", "add, A, , later",
    "switch the primary, C, , later", "restart the primary, A, , later",
    "restart the primary, B, B, later"
  })
  void aChangeUsesTheProcessThatAnAutomaticRestartHasStarted(
      String change, String lost, String secondary, String when,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean later = when.equals("later");
    try (PairGame game = new PairGame(root, "KataGo", secondary)) {
      OrderedStartLeelaz engine =
          beginAChangeThatWaitsFor(game, change, lost, later ? 2000L : 20_000L);
      boolean primary = change.endsWith("the primary");
      Path hold = GameGtpFixture.hold(game.directory, lost);
      Process ended = processOf(engine);
      Leelaz.AutomaticRestartAttempt restart = endsAndWillBeRestarted(engine);
      if (!later) Files.delete(hold);
      restart.restartClosedEngine();
      if (later) {
        Thread.sleep(3000L);
        assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, primary));
        Files.delete(hold);
      }
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      assertNotSame(ended, processOf(engine));
      assertTrue(engine.isLoaded(), game::toString);
      Leelaz changed = primary ? Lizzie.leelaz : Lizzie.leelaz2;
      String expected = change.equals("switch the primary") ? "C" : primary ? "A" : "B";
      assertSame(game.created.get(expected), changed);
      assertEquals(
          game.pair.manager.engineList.indexOf(changed),
          primary ? EngineManager.currentEngineNo : EngineManager.currentEngineNo2);
      if (secondary != null || !primary) {
        assertSame(game.created.get("B"), Lizzie.leelaz2);
        assertTrue(Lizzie.leelaz2.isLoaded(), game::toString);
      }
      game.awaitEverywhere(PairGame.shown());
      assertAnalyzes(game);
    }
  }

  /** An engine that has the board ends before anybody has asked it to confirm that. */
  @ParameterizedTest
  @CsvSource({
    "switch the primary, C, , has restarted", "switch the primary, C, B, has restarted",
    "switch the primary, B, B, has restarted", "add, B, , has restarted",
    "add, A, , has restarted", "restart the primary, A, , has restarted",
    "restart the secondary, B, B, has restarted", "switch the primary, C, , restarts",
    "switch the primary, C, B, restarts", "add, B, , restarts", "add, A, , restarts",
    "restart the primary, A, , restarts", "restart the secondary, B, B, restarts",
    "switch the primary, C, , restarts in vain", "add, B, , restarts in vain",
    "switch the primary, C, , goes on", "add, B, , goes on", "restart the primary, A, , goes on",
    "restart the secondary, B, B, goes on"
  })
  void aChangeUsesTheProcessThatStartedBeforeTheConfirmation(
      String change, String lost, String secondary, String how,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean primary = change.endsWith("the primary");
    try (PairGame game = new PairGame(root, "KataGo", secondary)) {
      beginWithTwoStones(game);
      String name = change.equals("switch the primary") ? "C" : primary ? "A" : "B";
      OrderedStartLeelaz target = game.created.get(name);
      OrderedStartLeelaz engine = game.created.get(lost);
      Path hold = GameGtpFixture.hold(game.directory, lost);
      var done = new java.util.concurrent.CompletableFuture<Process>();
      target.onceTheBoardIsSent =
          () -> {
            try {
              Process ended = processOf(engine);
              if (!how.equals("goes on")) {
                Leelaz.AutomaticRestartAttempt restart = endsAndWillBeRestarted(engine);
                if (!how.equals("has restarted")) Files.createFile(hold);
                restart.restartClosedEngine();
                if (how.equals("has restarted")) {
                  awaitCondition(engine::isLifecycleFree, () -> "still restarting, " + game, 15);
                  assertTrue(engine.isLoaded(), game::toString);
                }
              }
              done.complete(ended);
            } catch (Throwable failure) {
              done.completeExceptionally(failure);
            }
          };
      game.change(() -> change(game.pair.manager, change));
      Process ended = done.get(30, TimeUnit.SECONDS);
      if (how.startsWith("restarts")) {
        awaitCondition(
            () ->
                phase(game, primary) != EngineManager.EngineSwitchUiPhase.SWITCHING
                    || isAwaited(engine),
            () -> "nobody waits for the restart, " + game,
            15);
        assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, primary));
        if (how.equals("restarts in vain")) processOf(engine).destroyForcibly();
        Files.delete(hold);
      }
      if (how.equals("restarts in vain")) {
        awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.FAILED);
        awaitTheEngineBefore(game);
        return;
      }
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      assertEquals(how.equals("goes on"), ended == processOf(engine));
      assertTrue(engine.isLoaded(), game::toString);
      assertSame(target, primary ? Lizzie.leelaz : Lizzie.leelaz2);
      assertEquals(
          game.pair.manager.engineList.indexOf(target),
          primary ? EngineManager.currentEngineNo : EngineManager.currentEngineNo2);
      game.awaitEverywhere(PairGame.shown());
      assertAnalyzes(game);
    }
  }

  /** Somebody goes on once nothing holds this engine. */
  private static boolean isAwaited(Leelaz engine) {
    try {
      return getLeelazField(engine, "lifecycleWaiters") != null;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** Nobody has confirmed the board, so the engine is not used, and the one before comes back. */
  @ParameterizedTest
  @CsvSource({"add, B", "switch the primary, C", "restart the primary, A"})
  void aChangeFailsWithTheAutomaticRestartOfItsEngine(
      String change, String lost, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      OrderedStartLeelaz engine = beginAChangeThatWaitsFor(game, change, lost, 20_000L);
      boolean primary = change.endsWith("the primary");
      Process ended = processOf(engine);
      endsAndWillBeRestarted(engine).restartClosedEngine();
      assertNotSame(ended, processOf(engine));
      processOf(engine).destroyForcibly();
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.FAILED);
      Files.deleteIfExists(GameGtpFixture.hold(game.directory, lost));
      assertFalse(engine.isLoaded());
      awaitTheEngineBefore(game);
      if (engine == Lizzie.leelaz) {
        // It is the engine before itself, and ran only until its process ended.
        game.change(game.pair.manager::reStartEngine);
        awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.ACTIVE);
      }
      game.awaitEverywhere(PairGame.shown());
      assertAnalyzes(game);
    }
  }

  /** A move while the engine starts gives the change another board, which it asks for once. */
  @ParameterizedTest
  @CsvSource({
    "switch the primary, C, ", "add, B, ", "restart the primary, A, ",
    "restart the secondary, B, B"
  })
  void aChangeEndsWhenTheUserMovesWhileItsEngineStarts(
      String change, String name, String secondary,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean primary = change.endsWith("the primary");
    try (PairGame game = new PairGame(root, "KataGo", secondary)) {
      Runnable goOn = beginAChangeHeldWhile(game, change, name, "starts");
      playNext(9, 9);
      goOn.run();
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      assertSame(game.created.get(name), primary ? Lizzie.leelaz : Lizzie.leelaz2);
      game.awaitEverywhere(PairGame.shown());
      awaitQuiet(game, name);
      int asked = game.told(name, "name").size();
      assertTrue(asked < 20, () -> "asked " + asked + " times");
      assertAnalyzes(game);
    }
  }

  /** The process that is to confirm the later board ends. */
  @ParameterizedTest
  @CsvSource({
    "switch the primary, C, true", "add, B, true", "add, A, true", "restart the primary, A, true",
    "switch the primary, C, false", "add, B, false"
  })
  void aChangeKnowsTheProcessThatConfirmsALaterBoard(
      String change, String lost, boolean isRestarted,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean primary = change.endsWith("the primary");
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      OrderedStartLeelaz engine = beginAChangeThatWaitsFor(game, change, lost, 20_000L);
      Path hold = GameGtpFixture.hold(game.directory, lost);
      playNext(9, 9);
      engine.onBarrierEnd = () -> assertDoesNotThrow(() -> Files.createFile(hold));
      Files.delete(hold);
      awaitCondition(
          () -> Files.exists(hold) && awaitsConfirmation(engine),
          () -> "nobody waits for the later board, " + game,
          15);
      if (isRestarted) {
        Leelaz.AutomaticRestartAttempt restart = endsAndWillBeRestarted(engine);
        Files.delete(hold);
        restart.restartClosedEngine();
        awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
        assertTrue(engine.isLoaded(), game::toString);
      } else {
        processOf(engine).destroyForcibly();
        awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.FAILED);
        Files.delete(hold);
        awaitTheEngineBefore(game);
      }
      game.awaitEverywhere(PairGame.shown());
      assertAnalyzes(game);
    }
  }

  /** The restarted one has confirmed the board of the user, which is not the first one. */
  @Test
  void aRestartedEngineWithALaterBoardStaysWhenTheUserTurnsTheOtherOneOff(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Runnable goOn = beginAChangeHeldWhile(game, "restart the primary", "A", "starts");
      OrderedStartLeelaz other = game.created.get("B");
      other.restoreTimeoutMillis = 20_000L;
      playNext(9, 9);
      Path hold = GameGtpFixture.hold(game.directory, "B");
      other.onBarrierEnd = () -> assertDoesNotThrow(() -> Files.createFile(hold));
      goOn.run();
      awaitCondition(
          () -> Files.exists(hold) && awaitsConfirmation(other),
          () -> "nobody waits for the board, " + game,
          15);
      game.change(game.pair.manager::killThisEngines2);
      awaitPhase(game, true, EngineManager.EngineSwitchUiPhase.ACTIVE);
      Files.delete(hold);
      assertSame(game.created.get("A"), Lizzie.leelaz);
      assertTrue(Lizzie.leelaz.isLoaded());
    }
  }

  /** The late failure of the first restart is not one of the second, which can fail by itself. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlyTheLastRestartByTheUserDecidesWhetherTheEngineIsUsed(
      boolean lastFails, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      OrderedStartLeelaz engine =
          beginAChangeThatWaitsFor(game, "restart the primary", "A", 2000L);
      Path hold = GameGtpFixture.hold(game.directory, "A");
      Process first = processOf(engine);
      long token = game.pair.manager.engineSwitchUiSnapshot(true).token();
      game.change(() -> game.pair.manager.reStartEngine());
      awaitCondition(
          () -> game.pair.manager.engineSwitchUiSnapshot(true).token() != token,
          () -> "no second restart, " + game,
          15);
      // The time of the first one is up while the second one still starts.
      Thread.sleep(3000L);
      assertNotSame(first, processOf(engine));
      assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, true));
      if (lastFails) {
        engine.restoreTimeoutMillis = 20_000L;
        engine.onBarrierEnd = () -> assertDoesNotThrow(() -> Files.createFile(hold));
      }
      Files.delete(hold);
      if (lastFails) {
        awaitCondition(
            () -> Files.exists(hold) && awaitsConfirmation(engine),
            () -> "nobody waits for the second one, " + game,
            15);
        processOf(engine).destroyForcibly();
      }
      awaitPhase(
          game,
          true,
          lastFails
              ? EngineManager.EngineSwitchUiPhase.FAILED
              : EngineManager.EngineSwitchUiPhase.ACTIVE);
      Files.deleteIfExists(hold);
      Thread.sleep(300L);
      assertEquals(!lastFails, engine.isLoaded());
      if (!lastFails) game.awaitEverywhere(PairGame.shown());
    }
  }

  /** The failure is told just before the engine of the change loses its place. */
  private static void awaitTheEngineBefore(PairGame game) throws Exception {
    awaitCondition(
        () -> Lizzie.leelaz == game.created.get("A") && Lizzie.leelaz2 == null,
        () -> "the engine before is not back, " + game,
        15);
    awaitTheReturnToTheEngineBefore(game.pair.manager);
  }

  /**
   * The restart holds the engine before its process ends. The recovery of an INT8 or OpenCL failure
   * takes it a moment after that, and a change that looks in between fails as without a restart.
   */
  private static Leelaz.AutomaticRestartAttempt endsAndWillBeRestarted(Leelaz engine)
      throws Exception {
    Leelaz.AutomaticRestartAttempt restart = engine.beginAutomaticEngineRestartAttempt();
    assertNotNull(restart);
    processOf(engine).destroyForcibly().waitFor();
    awaitCondition(() -> !engine.isStarted(), () -> "its end was not noticed", 15);
    engine.isLoaded = false;
    return restart;
  }

  /** It would not be asked before the restarted one has replied, which goes on without it. */
  @ParameterizedTest
  @CsvSource({"restart the primary, A, B", "restart the secondary, B, A"})
  void aRestartedEngineThatOnlyHasToReplyOutlivesTheOtherOne(
      String change, String restarted, String other,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      OrderedStartLeelaz stays = beginAChangeThatWaitsFor(game, change, restarted, 20_000L);
      boolean primary = restarted.equals("A");
      end(game, game.created.get(other), "dies");
      Thread.sleep(500L);
      assertEquals(EngineManager.EngineSwitchUiPhase.SWITCHING, phase(game, primary));
      Files.delete(GameGtpFixture.hold(game.directory, restarted));
      awaitPhase(game, primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
      assertSame(stays, primary ? Lizzie.leelaz : Lizzie.leelaz2);
      assertTrue(stays.isLoaded());
    }
  }

  /** The engine that is left has the board, and its analysis goes on with the next moves. */
  @ParameterizedTest
  @CsvSource({
    "dies, both think", "is turned off, both think", "refuses the board, both think",
    "does not reply, both think", "dies, only it thinks", "is turned off, only it thinks",
    "refuses the board, only it thinks", "does not reply, only it thinks", "dies, none thinks",
    "is turned off, none thinks", "refuses the board, none thinks", "does not reply, none thinks"
  })
  void anEngineGoesOnAnalyzingWhenItsPartnerDoesNotGetTheBoard(
      String how, String when, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz stays = Lizzie.leelaz;
      Leelaz gone = Lizzie.leelaz2;
      Path hold = GameGtpFixture.hold(game.directory, "B");
      boolean goesOnRunning = how.equals("refuses the board") || how.equals("does not reply");
      if (when.equals("none thinks")) {
        SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
        game.userPlays(2, 2);
        game.awaitEverywhere("{C17=B}");
        for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = 3000L;
        if (how.equals("refuses the board")) refuseTheBoard(game, "B");
        else Files.createFile(hold);
        SwingUtilities.invokeAndWait(EngineManagerLifecycleReservationTest::theUserAnalyzes);
        if (!how.equals("refuses the board")) {
          awaitCondition(() -> awaitsRestore(gone), () -> "no restore waits, " + game, 15);
        }
      } else {
        beginARestoreOfBoth(game, 20_000L, 3000L);
      }
      if (when.equals("only it thinks")) {
        game.replies("A", "Q16");
        awaitCondition(() -> game.known(stays).equals("{C17=B}"));
        awaitQuiet(game, "A");
        assertTrue(awaitsRestore(stays), "the restore of both is over");
      }
      switch (how) {
        case "dies" -> processOf(gone).destroyForcibly();
        case "is turned off" -> game.change(game.pair.manager::killThisEngines2);
        case "refuses the board" -> refuseTheBoard(game, "B");
        default -> {
          if (!Files.exists(hold)) Files.createFile(hold);
        }
      }
      if (goesOnRunning) {
        if (!when.equals("none thinks")) game.replies("B", "S5");
        awaitCondition(() -> !gone.isLoaded(), () -> "the partner is still in use, " + game, 15);
      } else {
        awaitCondition(() -> !awaitsRestore(gone), () -> "still waits for it, " + game, 15);
        awaitQuiet(game, "A");
      }
      if (when.equals("both think")) game.replies("A", "Q16");
      assertTrue(stays.isLoaded());
      // The user asked for it before the partner was lost, and does not have to ask again.
      awaitCondition(
          () -> !game.told("A", "kata-analyze").isEmpty(), () -> "no analysis, " + game, 15);
      assertGoesOnAnalyzing(game, 5);
      assertAnalyzes(game);
      awaitQuiet(game, "A");
      SwingUtilities.invokeAndWait(() -> Lizzie.board.previousMove(true));
      assertEquals("{C17=B, F14=W}", PairGame.shown());
      awaitCondition(
          () -> game.known(stays).equals(PairGame.shown()), () -> "no undo, " + game, 15);
      assertEquals(List.of(), game.told("B", "F14"), "a restore waits for it again");
      SwingUtilities.invokeAndWait(() -> Lizzie.config.extraMode = ExtraMode.Normal);
      assertGoesOnAnalyzing(game, 7);
      Files.deleteIfExists(hold);
    }
  }

  /** Each engine has to have the board itself, whatever the other one has replied. */
  @ParameterizedTest
  @CsvSource({
    "A, refuses the board", "B, refuses the board", "A, does not reply", "B, does not reply"
  })
  void noEngineStaysInUseWhenNeitherGetsTheBoard(
      String first, String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz primary = Lizzie.leelaz;
      Leelaz secondary = Lizzie.leelaz2;
      beginARestoreOfBoth(game, 1500L, 1500L);
      for (String engine : List.of("A", "B")) {
        if (how.equals("does not reply")) {
          Files.createFile(GameGtpFixture.hold(game.directory, engine));
        } else {
          refuseTheBoard(game, engine);
        }
      }
      game.replies(first, "Q16");
      Leelaz earlier = first.equals("A") ? primary : secondary;
      Leelaz later = first.equals("A") ? secondary : primary;
      awaitCondition(() -> !earlier.isLoaded(), () -> "still in use, " + game, 15);
      assertTrue(later.isLoaded(), "it still thinks about its move");
      game.replies(first.equals("A") ? "B" : "A", "S5");
      awaitCondition(() -> !later.isLoaded(), () -> "the later one is still in use, " + game, 15);
      for (String engine : List.of("A", "B")) {
        Files.deleteIfExists(GameGtpFixture.hold(game.directory, engine));
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"A", "B"})
  void anEngineThatRefusesTheBoardLaterDoesNotStayInUse(
      String later, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz slow = game.created.get(later);
      Leelaz other = game.created.get(later.equals("A") ? "B" : "A");
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      game.userPlays(2, 2);
      game.awaitEverywhere("{C17=B}");
      for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = 20_000L;
      refuseTheBoard(game, "A");
      refuseTheBoard(game, "B");
      Files.createFile(GameGtpFixture.hold(game.directory, later));
      SwingUtilities.invokeAndWait(EngineManagerLifecycleReservationTest::theUserAnalyzes);
      awaitCondition(() -> !other.isLoaded(), () -> "still in use, " + game, 15);
      assertTrue(slow.isLoaded(), "it has not replied yet");
      Files.delete(GameGtpFixture.hold(game.directory, later));
      Files.writeString(GameGtpFixture.goOn(game.directory, later), "");
      awaitCondition(() -> !slow.isLoaded(), () -> "the later one is still in use, " + game, 15);
    }
  }

  /** The user stops the game and analyzes, while both engines still think about a move. */
  private static void beginARestoreOfBoth(PairGame game, long limit, long limitOfPartner)
      throws Exception {
    game.created.get("A").restoreTimeoutMillis = limit;
    game.created.get("B").restoreTimeoutMillis = limitOfPartner;
    game.userPlays(2, 2);
    game.awaitAsked("A", 1);
    game.awaitAsked("B", 1);
    SwingUtilities.invokeAndWait(
        () -> {
          Lizzie.frame.isPlayingAgainstLeelaz = false;
          Lizzie.leelaz.isThinking = false;
          theUserAnalyzes();
        });
    awaitCondition(
        () -> awaitsRestore(Lizzie.leelaz) && awaitsRestore(Lizzie.leelaz2),
        () -> "no restore waits, " + game,
        15);
  }

  private static void refuseTheBoard(PairGame game, String engine) throws IOException {
    Files.write(
        GameGtpFixture.commands(game.directory, engine),
        List.of("name", "komi", "stop", "undo", "kata-analyze"));
  }

  private static void assertGoesOnAnalyzing(PairGame game, int y) throws Exception {
    String primary = Lizzie.leelaz.oriEnginename;
    for (int x : new int[] {5, 7}) {
      awaitQuiet(game, primary);
      int before = game.told(primary, "kata-analyze").size();
      Stone next = Lizzie.board.getHistory().isBlacksTurn() ? Stone.BLACK : Stone.WHITE;
      SwingUtilities.invokeAndWait(() -> Lizzie.board.place(x, y, next));
      awaitCondition(
          () -> game.told(primary, "kata-analyze").size() > before,
          () -> "no analysis of the next move, " + game,
          15);
      awaitCondition(
          () -> game.known(Lizzie.leelaz).equals(PairGame.shown()),
          () -> "another board, " + game + ", told " + game.told(primary, ""),
          15);
    }
  }

  /** The analysis sends the board some more times when it begins. */
  private static void awaitQuiet(PairGame game, String engine) throws Exception {
    long[] since = {System.nanoTime()};
    int[] told = {-1};
    awaitCondition(
        () -> {
          int now = game.told(engine, "").size();
          if (now != told[0]) since[0] = System.nanoTime();
          told[0] = now;
          return System.nanoTime() - since[0] > TimeUnit.MILLISECONDS.toNanos(300);
        },
        () -> "commands without end, " + game,
        15);
  }

  private static void assertAnalyzes(PairGame game) throws Exception {
    String primary = Lizzie.leelaz.oriEnginename;
    int before = game.told(primary, "analyze").size();
    SwingUtilities.invokeAndWait(EngineManagerLifecycleReservationTest::theUserAnalyzes);
    awaitCondition(
        () -> game.told(primary, "analyze").size() > before,
        () -> "no analysis, " + game + ", told " + game.told(primary, ""),
        15);
  }

  private static void assertGoesOnWithAnotherPartner(PairGame game, Leelaz engine)
      throws Exception {
    awaitCondition(engine::isLifecycleFree);
    boolean primary = engine == Lizzie.leelaz;
    game.change(() -> game.pair.manager.switchEngine(2, !primary));
    awaitCondition(() -> (primary ? Lizzie.leelaz2 : Lizzie.leelaz) == game.created.get("C"));
    awaitPhase(game, !primary, EngineManager.EngineSwitchUiPhase.ACTIVE);
    assertSame(engine, primary ? Lizzie.leelaz : Lizzie.leelaz2);
    assertTrue(engine.isLoaded());
    game.awaitEverywhere(PairGame.shown());
    assertAnalyzes(game);
  }

  private static void theUserAnalyzes() {
    Lizzie.leelaz.notPondering();
    Lizzie.frame.togglePonderMannul();
  }

  /** From the moment that a restore is captured until it has ended. */
  private static boolean hasPendingRestore(Leelaz engine) {
    try {
      Object lineage = lineageOf(engine);
      return lineage != null && ((AtomicInteger) getField(lineage, "pendingRestoreOwners")).get() > 0;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static boolean awaitsRestore(Leelaz engine) {
    try {
      Object lineage = lineageOf(engine);
      return lineage != null && getField(lineage, "changeListeners") != null;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** {@code confirming} has the board with C17 and D16, and does not reply to its confirmation. */
  private static OrderedStartLeelaz beginAChangeThatWaitsFor(
      PairGame game, String change, String confirming, long limit) throws Exception {
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
    game.userPlays(2, 2);
    SwingUtilities.invokeAndWait(() -> Lizzie.board.place(3, 3, Stone.WHITE));
    game.awaitEverywhere(PairGame.shown());
    for (OrderedStartLeelaz each : game.created.values()) each.restoreTimeoutMillis = limit;
    OrderedStartLeelaz engine = game.created.get(confirming);
    Path hold = GameGtpFixture.hold(game.directory, confirming);
    engine.onBarrierEnd =
        () -> {
          try {
            Files.createFile(hold);
          } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
          }
        };
    game.change(() -> change(game.pair.manager, change));
    awaitCondition(
        () -> Files.exists(hold) && awaitsConfirmation(engine),
        () -> "nobody waits for the board, " + game,
        15);
    return engine;
  }

  private static void theUser(PairGame game, String action) throws Exception {
    if (action.equals("begins a handicap game")) {
      game.startsAgain(2);
      return;
    }
    SwingUtilities.invokeAndWait(
        () -> {
          switch (action) {
            case "moves" -> Lizzie.board.place(9, 9, Stone.BLACK);
            case "moves elsewhere" -> Lizzie.board.place(15, 15, Stone.BLACK);
            case "takes back" -> Lizzie.board.previousMove(true);
            case "clears it" -> Lizzie.board.clear(false);
            case "resizes it" -> Lizzie.board.reopen(13, 13);
            case "reads it again" -> Lizzie.board.clearForReadBoard();
            case "clears it twice" -> {
              Lizzie.board.clear(false);
              Lizzie.board.clear(false);
            }
            case "clears it and moves" -> {
              Lizzie.board.clear(false);
              Lizzie.board.place(9, 9, Stone.BLACK);
            }
            case "puts handicap stones on it" -> {
              Lizzie.board.clear(false);
              assertTrue(Lizzie.board.setupFixedHandicap(3));
            }
            case "puts a problem on it" -> {
              BoardData problem = BoardData.empty(19, 19);
              problem.stones[Board.getIndex(2, 2)] = Stone.WHITE;
              problem.zobrist.toggleStone(2, 2, Stone.WHITE);
              Lizzie.board.flattenWithCondition(
                  problem.stones, problem.zobrist, true, List.of(), 7.5);
            }
            case "joins a room" -> Lizzie.board.clearForOnline();
            case "opens a record" -> {
              Lizzie.config.loadSgfLast = true;
              featurecat.lizzie.rules.SGFParser.loadFromString("(;SZ[19]KM[7.5];B[jj];W[ki])");
            }
            case "opens a record with unknown rules" -> {
              Lizzie.config.loadSgfLast = true;
              featurecat.lizzie.rules.SGFParser.loadFromString(
                  "(;SZ[19]KM[7.5]RU[unknown];B[jj];W[ki])");
            }
            case "opens a record without liberties" ->
                featurecat.lizzie.rules.SGFParser.loadFromString(
                    "(;SZ[19]KM[7.5]AB[ab][ba]AW[aa])");
            case "opens a record with setup stones" ->
                featurecat.lizzie.rules.SGFParser.loadFromString(
                    "(;SZ[19]KM[7.5]AB[aa][cc];W[bb])");
            case "analyzes" -> theUserAnalyzes();
            default -> throw new IllegalArgumentException(action);
          }
        });
  }

  /** Both engines stay in use with the board of the user, who is told of no failure. */
  private static void awaitTheBoardEverywhere(PairGame game) throws Exception {
    awaitTheBoardEverywhere(game, true);
  }

  private static void awaitTheBoardEverywhere(PairGame game, boolean both) throws Exception {
    awaitCondition(
        () -> !Lizzie.board.isEngineAlignmentPending(),
        () -> "the board still waits for the engines, " + game,
        15);
    // A record that is opened during the change sends the board once more, some time later.
    Field record = LizzieFrame.class.getDeclaredField("pendingKifuEngineSyncRoot");
    record.setAccessible(true);
    awaitCondition(
        () -> {
          try {
            return record.get(Lizzie.frame) == null;
          } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
          }
        },
        () -> "the record still waits for the engines, " + game,
        15);
    if (both) {
      assertNotNull(Lizzie.leelaz2, game::toString);
      assertTrue(Lizzie.leelaz2.isLoaded(), game::toString);
    }
    game.awaitEverywhere(PairGame.shown());
    for (Leelaz each : both ? List.of(Lizzie.leelaz, Lizzie.leelaz2) : List.of(Lizzie.leelaz)) {
      String engine = each.oriEnginename;
      List<String> sizes = game.told(engine, "boardsize ");
      assertEquals("boardsize " + Board.boardWidth, sizes.get(sizes.size() - 1), engine);
    }
    assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
  }

  private static Object lineageOf(Leelaz engine) throws ReflectiveOperationException {
    Object binding = getLeelazField(engine, "readerStreamBinding");
    if (binding == null) return null;
    Object queued = getField(binding, "queuedAnalysisStateLineage");
    return queued != null ? queued : getField(binding, "analysisStateLineage");
  }

  private static boolean isAnother(Object lineage, Leelaz engine) {
    try {
      return lineageOf(engine) != lineage;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** Somebody waits until this engine has the board that it was sent last. */
  private static boolean awaitsConfirmation(Leelaz engine) {
    try {
      Object lineage = lineageOf(engine);
      return ((AtomicInteger) getLeelazField(engine, "awaitedBoardConfirmations")).get() > 0
          && lineage != null
          && getField(lineage, "changeListeners") != null;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** The restore sends the primary the same position, which its reply still fits. */
  @ParameterizedTest
  @CsvSource({
    "added, KataGo", "in place of another, KataGo", "restarted, KataGo", "fails to start, KataGo",
    "added, Gnugo", "in place of another, Gnugo", "restarted, Gnugo",
    // Gets one command at a time.
    "added, Golaxy", "in place of another, Golaxy", "restarted, Golaxy"
  })
  void aReplyIsPlacedOnceWhenTheSecondaryChangesInTheMeantime(
      String secondary, String program, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    String before =
        secondary.equals("restarted") ? "B" : secondary.equals("in place of another") ? "C" : null;
    try (PairGame game = new PairGame(root, program, before)) {
      Leelaz primary = Lizzie.leelaz;
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      if (secondary.equals("fails to start")) {
        game.created.get("B").setEngineCommand(root.resolve("missing").toString());
        game.pair.failToSwitch(1, false);
      } else {
        game.awaitRestoreBehindTheRequest(
            primary,
            secondary.equals("restarted")
                ? game.pair.manager::reStartEngine2
                : () -> game.pair.manager.switchEngine(1, false));
      }
      game.replies("A", "Q16");
      game.awaitEverywhere("{C17=B, Q16=W}");
      assertEquals(1, game.timesAsked("A"));
      assertFalse(primary.isThinking);

      game.userPlays(3, 3);
      game.awaitAsked("A", 2);
      game.replies("A", "R4");
      if (Lizzie.leelaz2 != null && Lizzie.leelaz2.isLoaded()) {
        game.replies(Lizzie.leelaz2.oriEnginename, "R4");
      }
      game.awaitEverywhere("{C17=B, D16=B, Q16=W, R4=W}");
    }
  }

  /** Whether A replies before it goes or not, White gets one move. */
  @ParameterizedTest
  @CsvSource({
    "switched, false, KataGo", "switched, true, KataGo", "switched, false, Gnugo",
    "switched, true, Gnugo", "switched, false, Golaxy", "restarted, false, KataGo",
    "ended, false, KataGo"
  })
  void theNextPrimaryIsAskedForTheMoveThatIsMissing(
      String how, boolean repliesInTime, String program,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      Leelaz primary = Lizzie.leelaz;
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      String next = how.equals("switched") ? "C" : "A";
      OrderedStartLeelaz started = game.created.get(next);
      started.holdNextStart();
      switch (how) {
        case "switched" -> game.change(() -> game.pair.manager.switchEngine(2, true));
        case "restarted" -> game.change(game.pair.manager::reStartEngine);
        default -> {
          processOf(primary).destroyForcibly().waitFor();
          Method restart =
              EngineManager.class.getDeclaredMethod("restartEngineAutomatically", Leelaz.class);
          restart.setAccessible(true);
          game.change(
              () -> {
                try {
                  restart.invoke(game.pair.manager, primary);
                } catch (ReflectiveOperationException failure) {
                  throw new AssertionError(failure);
                }
              });
        }
      }
      assertTrue(started.startRequested.await(10, TimeUnit.SECONDS));
      if (repliesInTime) {
        game.replies("A", "Q16");
        awaitCondition(() -> !Files.exists(GameGtpFixture.reply(game.directory, "A")));
      }
      started.mayStart.countDown();
      game.awaitAsked(next, next.equals("A") ? 2 : 1);
      game.replies(next, "Q17");
      game.awaitEverywhere("{C17=B, Q17=W}");
      assertSame(started, Lizzie.leelaz);
      assertEquals(next.equals("A") ? 2 : 1, game.timesAsked(next));
    }
  }

  /** The check that runs every five seconds, which starts an engine that ended by itself. */
  private static void checksWhetherTheEngineRuns(PairGame game) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            invokeCheckEngineAlive(game.pair.manager);
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        });
  }

  private static void readySince(Leelaz engine, long seconds) {
    assertTrue(engine.isLoaded());
    assertTrue(
        engine
            .startupProgress(engine.captureEngineIncarnationFence(), 1L)
            .loaded(System.nanoTime() - TimeUnit.SECONDS.toNanos(seconds)));
  }

  /** As the reader leaves an engine whose process ended a minute after it was ready. */
  static void endedAfterAMinute(Leelaz engine) throws ReflectiveOperationException {
    Method binding = Leelaz.class.getDeclaredMethod("currentReaderStreamBinding");
    binding.setAccessible(true);
    EngineStartupProgress progress = engine.startupProgress(binding.invoke(engine), 1L);
    long now = System.nanoTime();
    assertTrue(progress.loaded(now - TimeUnit.SECONDS.toNanos(60)));
    progress.retire(now);
    engine.isLoaded = true;
    engine.started = false;
    engine.isDownWithError = true;
  }

  private static void endsByItself(Leelaz engine) throws Exception {
    processOf(engine).destroyForcibly().waitFor();
    awaitCondition(
        () -> !engine.isStarted() && engine.isDownWithError, () -> "its end was not noticed", 15);
  }

  private static void isStartedAgain(PairGame game, Leelaz engine) throws Exception {
    Process ended = processOf(engine);
    awaitCondition(
        () -> {
          try {
            checksWhetherTheEngineRuns(game);
            return processOf(engine) != ended && engine.isLoaded();
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        },
        () -> "it was not started again, " + game,
        15);
  }

  @ParameterizedTest
  @ValueSource(strings = {"idle", "analyzing", "pair", "pair without its secondary"})
  void aPrimaryThatEndsByItselfIsStartedAgainEachTime(
      String state, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean paired = state.startsWith("pair");
    try (PairGame game = new PairGame(root, "KataGo", paired ? "B" : null)) {
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      game.userPlays(3, 3);
      game.awaitEverywhere("{D16=B}");
      Leelaz primary = Lizzie.leelaz;
      if (state.equals("analyzing")) primary.Pondering();
      if (state.equals("pair without its secondary")) endsByItself(Lizzie.leelaz2);
      for (int time = 0; time < 2; time++) {
        readySince(primary, 60);
        endsByItself(primary);
        isStartedAgain(game, primary);
        assertSame(primary, Lizzie.leelaz);
        game.awaitEverywhere("{D16=B}");
        assertEquals(state.equals("analyzing"), primary.isPondering());
      }
      Process started = processOf(primary);
      for (int i = 0; i < 3; i++) checksWhetherTheEngineRuns(game);
      assertSame(started, processOf(primary));
    }
  }

  @Test
  void anEngineThatEndsWhileItThinksIsStartedAgainAndAskedOnceMore(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Leelaz primary = Lizzie.leelaz;
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      readySince(primary, 60);
      endsByItself(primary);
      isStartedAgain(game, primary);
      game.awaitAsked("A", 2);
      game.replies("A", "Q17");
      game.awaitEverywhere("{C17=B, Q17=W}");
      assertEquals(2, game.timesAsked("A"));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"ended too soon", "turned off"})
  void anEngineThatShouldStayOffIsNotStartedAgain(
      String why, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      game.awaitEverywhere("{}");
      Leelaz primary = Lizzie.leelaz;
      Process ended = processOf(primary);
      if (why.equals("turned off")) {
        readySince(primary, 60);
        primary.forceQuit();
        assertTrue(ended.waitFor(10, TimeUnit.SECONDS));
        awaitCondition(() -> !primary.isStarted());
      } else {
        readySince(primary, 40);
        endsByItself(primary);
      }
      for (int i = 0; i < 5; i++) {
        checksWhetherTheEngineRuns(game);
        Thread.sleep(50L);
      }
      assertSame(ended, processOf(primary));
      assertFalse(primary.isStarted());
    }
  }

  @Test
  void anEngineThatEndsDuringABenchmarkIsStartedAgainAfterIt(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "Gnugo", null)) {
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      game.userPlays(3, 3);
      game.awaitEverywhere("{D16=B}");
      Leelaz primary = Lizzie.leelaz;
      Process ended = processOf(primary);
      readySince(primary, 60);
      assertTrue(
          featurecat.lizzie.util.KataGoRuntimeHelper.pauseCurrentAnalysisForBenchmark().accepted());
      try {
        endsByItself(primary);
        for (int i = 0; i < 3; i++) checksWhetherTheEngineRuns(game);
        assertSame(ended, processOf(primary));
      } finally {
        featurecat.lizzie.util.KataGoRuntimeHelper.restoreAnalysisAfterBenchmark(false);
      }
      isStartedAgain(game, primary);
      game.awaitEverywhere("{D16=B}");
    }
  }

  /** The check runs while the reader still puts together what the user is told. */
  @Test
  void theUserIsToldOfTheEndBeforeTheEngineIsStartedAgain(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    java.util.ResourceBundle texts = Lizzie.resourceBundle;
    CountDownLatch mayTell = new CountDownLatch(1);
    CountDownLatch tells = new CountDownLatch(1);
    List<EngineStartupStatus.State> shown = new CopyOnWriteArrayList<>();
    java.util.function.Consumer<EngineStartupStatus.Snapshot> listener =
        status -> shown.add(status.state);
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      game.awaitEverywhere("{}");
      OrderedStartLeelaz primary = game.created.get("A");
      readySince(primary, 60);
      primary.holdNextStart();
      java.util.ResourceBundle own = Lizzie.resourceBundle;
      Lizzie.resourceBundle =
          new java.util.ResourceBundle() {
            @Override
            protected Object handleGetObject(String key) {
              if (key.equals("Leelaz.engineEndUnormalHint")) {
                tells.countDown();
                try {
                  assertTrue(mayTell.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                  throw new IllegalStateException(interrupted);
                }
              }
              return own.getObject(key);
            }

            @Override
            public java.util.Enumeration<String> getKeys() {
              return own.getKeys();
            }
          };
      Lizzie.engineStartupStatus.ready();
      Lizzie.engineStartupStatus.addListener(listener);
      processOf(primary).destroyForcibly().waitFor();
      assertTrue(tells.await(10, TimeUnit.SECONDS));
      assertTrue(primary.isDownWithError);
      primary.mayStart.countDown();
      for (int i = 0; i < 3; i++) checksWhetherTheEngineRuns(game);
      assertEquals(1, primary.startRequested.getCount(), "started before the user was told");
      mayTell.countDown();
      awaitCondition(
          () -> shown.contains(EngineStartupStatus.State.START_FAILED),
          () -> "the user was not told, " + shown,
          15);
      isStartedAgain(game, primary);
      game.awaitEverywhere("{}");
      awaitCondition(
          () -> Lizzie.engineStartupStatus.snapshot().state == EngineStartupStatus.State.READY,
          () -> "shows " + shown,
          15);
      assertEquals(
          List.of(
              EngineStartupStatus.State.READY,
              EngineStartupStatus.State.START_FAILED,
              EngineStartupStatus.State.READY),
          shown);
    } finally {
      mayTell.countDown();
      Lizzie.engineStartupStatus.removeListener(listener);
      Lizzie.resourceBundle = texts;
    }
  }

  /** The game starts its engines again itself, once it is over. */
  @Test
  void theCheckDoesNotStartAnEngineTwiceAfterItsGameEnded(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      game.startsAnEngineGame(true);
      awaitCondition(
          () -> game.timesAsked("A") > 0 || !game.failedStarts.isEmpty(),
          () -> "Black was not asked, " + game,
          15);
      assertEquals(List.of(), game.failedStarts);
      Leelaz black = game.created.get("A");
      int starts = game.told("A", "list_commands").size();
      readySince(black, 60);
      processOf(black).destroyForcibly().waitFor();
      isStartedAgain(game, black);
      for (int i = 0; i < 20; i++) {
        checksWhetherTheEngineRuns(game);
        Thread.sleep(50L);
      }
      assertEquals(starts + 1, game.told("A", "list_commands").size());
      assertTrue(black.isStarted() && black.isLoaded());
    }
  }

  /** The switch to C fails, and A comes back once it has done with the lost search. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void thePrimaryStillMovesOnceAfterTheSwitchToAnotherFailed(
      boolean repliesBeforeTheFailure, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      OrderedStartLeelaz broken = game.created.get("C");
      broken.holdNextStart();
      broken.setEngineCommand(root.resolve("missing").toString());
      game.change(() -> game.pair.manager.switchEngine(2, true));
      assertTrue(broken.startRequested.await(10, TimeUnit.SECONDS));
      if (repliesBeforeTheFailure) {
        game.replies("A", "Q16");
        awaitCondition(() -> !Files.exists(GameGtpFixture.reply(game.directory, "A")));
      }
      broken.mayStart.countDown();
      if (!repliesBeforeTheFailure) {
        awaitCondition(
            () ->
                game.pair.manager.engineSwitchUiSnapshot(true).phase()
                    == EngineManager.EngineSwitchUiPhase.FAILED);
        game.replies("A", "Q16");
      }
      game.awaitAsked("A", 2);
      game.replies("A", "Q17");
      game.awaitEverywhere("{C17=B, Q17=W}");
      assertEquals("A", Lizzie.leelaz.oriEnginename);
      assertEquals(2, game.timesAsked("A"));
    }
  }

  /** The request is refused as long as the primary does not have the board. */
  @Test
  void aMoveMadeDuringTheRestoreIsAnsweredAfterIt(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      OrderedStartLeelaz secondary = game.created.get("B");
      secondary.holdNextStart();
      game.change(() -> game.pair.manager.switchEngine(1, false));
      assertTrue(secondary.startRequested.await(10, TimeUnit.SECONDS));
      game.userPlays(2, 2);
      assertFalse(Lizzie.leelaz.isThinking);
      secondary.mayStart.countDown();
      game.awaitAsked("A", 1);
      game.awaitAsked("B", 1);
      game.replies("A", "Q16");
      game.replies("B", "Q16");
      game.awaitEverywhere("{C17=B, Q16=W}");
      assertEquals(1, game.timesAsked("A"));
    }
  }

  /** A is not told the move at first. Asked before its own restore, it would answer another one. */
  @Test
  void aMoveMadeWhileTheSecondaryFailsToStartIsAnsweredOnce(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      OrderedStartLeelaz secondary = game.created.get("B");
      secondary.holdNextStart();
      secondary.setEngineCommand(root.resolve("missing").toString());
      game.change(() -> game.pair.manager.switchEngine(1, false));
      assertTrue(secondary.startRequested.await(10, TimeUnit.SECONDS));
      game.userPlays(2, 2);
      assertEquals(0, game.timesAsked("A"));
      secondary.mayStart.countDown();
      game.awaitAsked("A", 1);
      List<String> told = game.told("A", "");
      String request = game.told("A", "genmove").get(0);
      assertTrue(
          told.subList(0, told.indexOf(request)).stream()
              .anyMatch(line -> line.contains("play B C17")),
          told::toString);
      game.replies("A", "Q16");
      game.awaitEverywhere("{C17=B, Q16=W}");
      assertEquals(1, game.timesAsked("A"));
    }
  }

  /** A is back before its secondary has the move, and refuses the request until both have it. */
  @Test
  void aMoveMadeWhileAnotherPrimaryFailsToStartIsAnsweredOnceByThePair(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Leelaz secondary = Lizzie.leelaz2;
      OrderedStartLeelaz broken = game.created.get("C");
      broken.holdNextStart();
      broken.setEngineCommand(root.resolve("missing").toString());
      game.change(() -> game.pair.manager.switchEngine(2, true));
      assertTrue(broken.startRequested.await(10, TimeUnit.SECONDS));
      game.userPlays(2, 2);
      broken.mayStart.countDown();
      game.awaitAsked("A", 1);
      game.awaitAsked("B", 1);
      for (String engine : List.of("A", "B")) {
        List<String> told = game.told(engine, "");
        int request = told.indexOf(game.told(engine, "genmove").get(0));
        assertTrue(told.subList(0, request).contains("play B C17"), told::toString);
      }
      game.replies("A", "Q16");
      game.replies("B", "Q16");
      game.awaitEverywhere("{C17=B, Q16=W}");
      assertSame(secondary, Lizzie.leelaz2);
      assertEquals(1, game.timesAsked("A"));
      assertEquals(1, game.timesAsked("B"));
    }
  }

  /** The board is the same as before, so A gets no restore whose end could ask again. */
  @Test
  void aGameThatBeginsWhileTheSecondaryFailsToStartGetsItsFirstMove(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      OrderedStartLeelaz secondary = game.created.get("B");
      secondary.holdNextStart();
      secondary.setEngineCommand(root.resolve("missing").toString());
      game.change(() -> game.pair.manager.switchEngine(1, false));
      assertTrue(secondary.startRequested.await(10, TimeUnit.SECONDS));
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.playerIsBlack = false;
            Lizzie.leelaz.genmove("b");
          });
      assertFalse(Lizzie.leelaz.isThinking);
      secondary.mayStart.countDown();
      game.awaitAsked("A", 1);
      game.replies("A", "D4");
      game.awaitEverywhere("{D4=B}");
      assertEquals(1, game.timesAsked("A"));
    }
  }

  /** Whoever has seen the primary confirm the board may be too early for the request. */
  @ParameterizedTest
  @CsvSource({"true, false, 1", "false, true, 1", "false, false, 0"})
  void aRequestRefusedDuringARestoreIsMadeAtItsEndIfThePrimaryHasTheBoard(
      boolean restored, boolean confirmedByAnother, int asked,
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Leelaz primary = Lizzie.leelaz;
      primary.beginMissedMoveRestore();
      primary.beginMissedMoveRestore();
      game.userPlays(2, 2);
      if (confirmedByAnother) {
        AwaitedEngineMove.askAgainIfUnanswered();
        SwingUtilities.invokeAndWait(() -> {});
      }
      primary.endMissedMoveRestore(false);
      SwingUtilities.invokeAndWait(() -> {});
      assertFalse(primary.isThinking, "the other restore still runs");
      primary.endMissedMoveRestore(restored);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(asked == 1, primary.isThinking);
      game.awaitAsked("A", asked);
      if (asked == 1) game.replies("A", "Q16");
      game.awaitEverywhere(asked == 1 ? "{C17=B, Q16=W}" : "{C17=B}");
    }
  }

  /** The user changed the position, so the reply to the old one is of no use to anybody. */
  @ParameterizedTest
  @CsvSource({"takes the move back, false", "takes the move back, true", "stops the game, true"})
  void noEngineIsAskedForAMoveThatTheUserNoLongerWaitsFor(
      String what, boolean switches, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      boolean takenBack = what.equals("takes the move back");
      SwingUtilities.invokeAndWait(
          () -> {
            if (takenBack) Lizzie.board.previousMove(true);
            else Lizzie.frame.isPlayingAgainstLeelaz = false;
          });
      String left = takenBack ? "{}" : "{C17=B}";
      if (switches) game.change(() -> game.pair.manager.switchEngine(2, true));
      game.replies("A", "Q16");
      if (switches) {
        game.pair.awaitPrimary("C");
        game.awaitEverywhere(left);
        assertEquals(0, game.timesAsked("C"));
      } else {
        awaitCondition(() -> !Files.exists(GameGtpFixture.reply(game.directory, "A")));
        Thread.sleep(200L);
        assertEquals(left, PairGame.shown());

        // The request for the next move is not mistaken for the old one.
        game.userPlays(3, 3);
        game.awaitAsked("A", 2);
        assertEquals("{D16=B}", PairGame.shown());
        game.replies("A", "R4");
        awaitCondition(() -> PairGame.shown().equals("{D16=B, R4=W}"), game::toString);
      }
    }
  }

  /** The board is locked until A is told, which needs the monitor of A. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void aReplyThatArrivesWhileTheMoveIsTakenBackStopsNothing(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      OrderedStartLeelaz primary = game.created.get("A");
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      java.lang.management.ThreadMXBean threads =
          java.lang.management.ManagementFactory.getThreadMXBean();
      List<Object> heldByTheReader = new java.util.concurrent.CopyOnWriteArrayList<>();
      primary.onUndo =
          () -> {
            long self = Thread.currentThread().getId();
            try {
              game.replies("A", "Q16");
              awaitCondition(
                  () -> {
                    for (var thread : threads.dumpAllThreads(true, false)) {
                      if (thread.getLockOwnerId() != self) continue;
                      heldByTheReader.addAll(List.of(thread.getLockedMonitors()));
                      return true;
                    }
                    return !primary.isThinking;
                  });
            } catch (IOException | InterruptedException failure) {
              throw new AssertionError(failure);
            }
            // Going on with the monitor taken would stop both threads for good.
            int engine = System.identityHashCode(primary);
            for (Object held : heldByTheReader) {
              assertFalse(
                  ((java.lang.management.MonitorInfo) held).getIdentityHashCode() == engine,
                  "the reader waits for the board and keeps the engine");
            }
          };
      SwingUtilities.invokeAndWait(() -> Lizzie.board.previousMove(true));
      awaitCondition(() -> !primary.isThinking);
      assertEquals("{}", PairGame.shown());
    }
  }

  /** The reply to the move that was taken back is no reply to the next one. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void aReplyToAMoveThatWasTakenBackDoesNotEndTheNextRequest(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      SwingUtilities.invokeAndWait(() -> Lizzie.board.previousMove(true));
      game.userPlays(3, 3);
      game.replies("A", "Q16");
      game.awaitAsked("A", 2);
      assertEquals("{D16=B}", PairGame.shown());
      assertTrue(Lizzie.leelaz.isThinking);
      game.replies("A", "R4");
      awaitCondition(() -> PairGame.shown().equals("{D16=B, R4=W}"), game::toString);
    }
  }

  /** The secondary is asked as well. Its move, if it differs, is not the move of the user. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void onlyThePrimaryMovesWhenTheEnginesDisagree(
      boolean secondaryFirst, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      Lizzie.config.playponder = true;
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      game.awaitAsked("B", 1);
      for (String engine : secondaryFirst ? List.of("B", "A") : List.of("A", "B")) {
        game.replies(engine, engine.equals("A") ? "Q16" : "R4");
        awaitCondition(() -> !Files.exists(GameGtpFixture.reply(game.directory, engine)));
        Thread.sleep(200L);
      }
      awaitCondition(() -> PairGame.shown().equals("{C17=B, Q16=W}"), game::toString);
      Thread.sleep(200L);
      assertEquals("{C17=B, Q16=W}", PairGame.shown());
      assertEquals(1, game.timesAsked("A"));
    }
  }

  /** An engine plays the move that it chooses, so a second request would have it play twice. */
  @ParameterizedTest
  @ValueSource(strings = {"goes on", "is refused"})
  void aPositionThatTheEngineThinksAboutIsNotAskedAgain(
      String second, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      game.created.get("A").refusesMoves = second.equals("is refused");
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Lizzie.frame.isPlayingAgainstLeelaz = true;
            Lizzie.leelaz.genmove("W");
          });
      game.replies("A", "Q16");
      game.awaitEverywhere("{C17=B, Q16=W}");
      assertEquals(1, game.timesAsked("A"));
    }
  }

  /** The move was chosen for another komi or other rules, so it may be a bad one for these. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, komi", "KataGo, rules", "Sayuri, komi", "Sayuri, rules", "Gnugo, komi",
    "Gnugo, rules"
  })
  void anotherMoveIsAskedForUnderAnotherKomiOrOtherRules(
      String program, String changed, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      SwingUtilities.invokeAndWait(
          () -> {
            if (changed.equals("komi")) Lizzie.leelaz.komi(5.5);
            else Lizzie.board.getHistory().publishExternalRules("japanese");
          });
      game.replies("A", "Q16");
      game.awaitAsked("A", 2);
      assertEquals("{C17=B}", PairGame.shown());
      assertEquals("{C17=B}", game.known(Lizzie.leelaz));
      if (changed.equals("komi")) {
        List<String> all = game.told("A", "");
        List<String> komi = game.told("A", "komi");
        assertTrue(komi.get(komi.size() - 1).contains("5.5"));
        assertTrue(all.lastIndexOf(komi.get(komi.size() - 1)) < all.size() - 1);
      }
      game.replies("A", "Q17");
      game.awaitEverywhere("{C17=B, Q17=W}");
      assertEquals(2, game.timesAsked("A"));
    }
  }

  /** B C17, W Q16, B D16, and the engine thinks about the next move. */
  private static void playUntilTheEngineThinks(PairGame game) throws Exception {
    game.userPlays(2, 2);
    game.awaitAsked("A", 1);
    game.replies("A", "Q16");
    game.awaitEverywhere("{C17=B, Q16=W}");
    game.userPlays(3, 3);
    game.awaitAsked("A", 2);
  }

  private static void typeInTheConsole(String command) throws Exception {
    GtpConsolePane console = allocate(SilentGtpConsole.class);
    for (Map.Entry<String, Object> each :
        Map.of(
            "txtCommand", new featurecat.lizzie.gui.JFontTextField(command),
            "resourceBundle", Lizzie.resourceBundle)
            .entrySet()) {
      Field field = GtpConsolePane.class.getDeclaredField(each.getKey());
      field.setAccessible(true);
      field.set(console, each.getValue());
    }
    Method post = GtpConsolePane.class.getDeclaredMethod("postCommand", java.awt.event.ActionEvent.class);
    post.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            post.invoke(console, (Object) null);
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
  }

  private static void takeBack(int moves) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          for (int i = 0; i < moves; i++) Lizzie.board.previousMove(i == moves - 1);
        });
  }

  /** The engine plays the move that it chooses. An undo sent before that removes this move. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, one move", "KataGo, two moves", "KataGo, game over", "Sayuri, one move",
    "Sayuri, two moves", "Sayuri, game over", "Gnugo, one move", "Gnugo, two moves",
    "Gnugo, game over"
  })
  void anEngineWhoseReplyIsOfNoUseGetsTheBoardAgain(
      String program, String change, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      if (change.equals("game over")) Lizzie.frame.isPlayingAgainstLeelaz = false;
      else takeBack(change.equals("one move") ? 1 : 2);
      game.replies("A", "R4");
      game.awaitEverywhere(
          switch (change) {
            case "one move" -> "{C17=B, Q16=W}";
            case "two moves" -> "{C17=B}";
            default -> "{C17=B, D16=B, Q16=W}";
          });
      assertEquals(2, game.timesAsked("A"));
      if (!change.equals("one move")) return;

      game.userPlays(4, 4);
      game.awaitAsked("A", 3);
      game.replies("A", "S5");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
    }
  }

  /** The user is faster than the engine, which must not think about the next move already. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, elsewhere", "KataGo, at the same point", "KataGo, several times",
    "Sayuri, elsewhere", "Sayuri, at the same point", "Sayuri, several times",
    "Gnugo, elsewhere", "Gnugo, at the same point", "Gnugo, several times"
  })
  void aMoveIsAskedForWhenTheEngineHasTheBoardAgain(
      String program, String replayed, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      if (replayed.equals("several times")) {
        game.userPlays(5, 5);
        takeBack(1);
      }
      if (replayed.equals("at the same point")) game.userPlays(3, 3);
      else game.userPlays(4, 4);
      String user = replayed.equals("at the same point") ? "D16=B" : "E15=B";
      game.replies("A", "R4");
      game.awaitAsked("A", 3);
      assertEquals("{C17=B, " + user + ", Q16=W}", game.known(Lizzie.leelaz));
      game.replies("A", "S5");
      game.awaitEverywhere("{C17=B, " + user + ", Q16=W, S5=W}");
      assertEquals(3, game.timesAsked("A"));
    }
  }

  /** The user goes on while the engine gets the board again. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, takes back", "KataGo, plays", "KataGo, adds an engine", "Sayuri, takes back",
    "Sayuri, plays", "Sayuri, adds an engine", "Gnugo, takes back", "Gnugo, plays",
    "Gnugo, adds an engine"
  })
  void theBoardThatTheUserHasInTheMeantimeReachesTheEngine(
      String program, String user, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      Leelaz engine = Lizzie.leelaz;
      Path hold = Files.createFile(GameGtpFixture.hold(game.directory, "A"));
      game.replies("A", "R4");
      awaitCondition(() -> isBeingRestored(engine));
      switch (user) {
        case "takes back" -> takeBack(1);
        case "plays" -> game.userPlays(4, 4);
        default -> {
          game.change(() -> game.pair.manager.switchEngine(1, false));
          Thread.sleep(200L);
        }
      }
      assertEquals(2, game.timesAsked("A"));
      Files.delete(hold);
      if (user.equals("plays")) {
        game.awaitAsked("A", 3);
        assertEquals("{C17=B, E15=B, Q16=W}", game.known(engine));
        game.replies("A", "S5");
        game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
        return;
      }
      if (user.equals("adds an engine")) game.pair.awaitChosen("B", false);
      game.awaitEverywhere(user.equals("takes back") ? "{C17=B}" : "{C17=B, Q16=W}");
      assertEquals(2, game.timesAsked("A"));
    }
  }

  private static boolean isBeingRestored(Leelaz engine) {
    try {
      return (int) getLeelazField(engine, "missedMoveRestores") > 0;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** The engine has played nothing, so it still has the board. */
  @Test
  void aRequestThatWaitedForARefusalIsMadeWithoutARestore(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "Gnugo", null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      game.userPlays(4, 4);
      int before = game.told("A", "clear_board").size() + game.told("A", "loadsgf").size();
      game.replies("A", "?");
      game.awaitAsked("A", 3);
      assertEquals(
          before, game.told("A", "clear_board").size() + game.told("A", "loadsgf").size());
      game.replies("A", "S5");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void aRefusalWithoutAnotherRequestIsNotRepeated(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      if (program.equals("Gnugo")) game.replies("A", "?");
      else {
        takeBack(1);
        game.replies("A", "R4");
        game.awaitEverywhere("{C17=B, Q16=W}");
        Files.createFile(GameGtpFixture.refusal(game.directory, "A"));
        game.userPlays(4, 4);
        game.awaitAsked("A", 3);
      }
      int asked = game.timesAsked("A");
      Thread.sleep(500L);
      assertEquals(asked, game.timesAsked("A"));
    }
  }

  /** What the request waits for never comes. */
  @ParameterizedTest
  @ValueSource(strings = {"it ends and is restarted", "it is restarted", "another is chosen"})
  void aRequestDoesNotWaitForAnEngineThatIsGone(
      String event, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      game.userPlays(4, 4);
      String next = event.equals("another is chosen") ? "C" : "A";
      int before = game.timesAsked(next);
      if (event.equals("it ends and is restarted")) {
        Leelaz engine = Lizzie.leelaz;
        game.replies("A", "exit");
        awaitCondition(() -> !engine.isStarted() || !engine.isLoaded());
      }
      game.change(
          next.equals("C")
              ? () -> game.pair.manager.switchEngine(2, true)
              : () -> game.pair.manager.reStartEngine());
      game.awaitAsked(next, before + 1);
      game.pair.awaitPrimary(next);
      game.replies(next, "S5");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
      assertEquals(before + 1, game.timesAsked(next));
    }
  }

  /** The engine goes away while it gets the board again. */
  @ParameterizedTest
  @ValueSource(strings = {"it is restarted", "another is chosen"})
  void aRequestDoesNotWaitForARestoreThatNeverEnds(
      String event, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      game.userPlays(4, 4);
      Leelaz engine = Lizzie.leelaz;
      Path hold = Files.createFile(GameGtpFixture.hold(game.directory, "A"));
      game.replies("A", "R4");
      awaitCondition(() -> isBeingRestored(engine));
      String next = event.equals("another is chosen") ? "C" : "A";
      int before = game.timesAsked(next);
      game.change(
          next.equals("C")
              ? () -> game.pair.manager.switchEngine(2, true)
              : () -> game.pair.manager.reStartEngine());
      Thread.sleep(300L);
      Files.delete(hold);
      // A restore gives up a process that is gone only after eight seconds.
      awaitCondition(
          () -> game.timesAsked(next) == before + 1, () -> "was not asked, " + game, 12);
      game.replies(next, "S5");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
      game.userPlays(5, 5);
      game.awaitAsked(next, before + 2);
      takeBack(1);
      game.replies(next, "R4");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
    }
  }

  /** The restore for the last game reaches the engine with the board of the new one. */
  @ParameterizedTest
  @CsvSource({
    "a game, KataGo", "a game, Gnugo", "a record, KataGo", "a record, Gnugo"
  })
  void theNextBoardIsNotReplacedByTheLastGame(
      String next, String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Lizzie.leelaz.isThinking = false;
            Lizzie.board.clear(false);
            if (next.equals("a record")) {
              Lizzie.board.place(9, 9, Stone.BLACK);
              Lizzie.board.place(10, 10, Stone.WHITE);
              return;
            }
            Lizzie.frame.playerIsBlack = false;
            Lizzie.frame.isPlayingAgainstLeelaz = true;
            Lizzie.leelaz.genmove("B");
          });
      game.replies("A", "R4");
      if (next.equals("a record")) {
        game.awaitEverywhere("{K10=B, L9=W}");
        assertEquals(2, game.timesAsked("A"));
        return;
      }
      game.awaitAsked("A", 3);
      assertEquals("{}", game.known(Lizzie.leelaz));
      game.replies("A", "C3");
      game.awaitEverywhere("{C3=B}");
      assertEquals(3, game.timesAsked("A"));
    }
  }

  /** The analysis that the user started after the game goes on with the board. */
  @Test
  void anAnalysisAfterTheGameGoesOnAfterTheRestore(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      playUntilTheEngineThinks(game);
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Lizzie.leelaz.isThinking = false;
            Lizzie.leelaz.ponder();
          });
      game.replies("A", "R4");
      game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
      awaitCondition(
          () -> {
            List<String> all = game.told("A", "");
            return all.get(all.size() - 1).startsWith("kata-analyze");
          },
          () -> game.told("A", "").toString());
      assertTrue(Lizzie.leelaz.isPondering());
    }
  }

  /** Both the change of the engines and the reply send the board. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void aTakeBackAndAnAddedSecondaryLeaveTheEnginesAtTheBoard(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      Leelaz primary = Lizzie.leelaz;
      game.awaitRestoreBehindTheRequest(primary, () -> game.pair.manager.switchEngine(1, false));
      game.replies("A", "R4");
      game.pair.awaitChosen("B", false);
      game.awaitEverywhere("{C17=B, Q16=W}");
      game.userPlays(4, 4);
      game.awaitAsked("A", 3);
      game.awaitAsked("B", 1);
      game.replies("B", "S5");
      game.replies("A", "S5");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
    }
  }

  /** The restore waits for the end of the change, which then has not brought the board. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void aFailedStartOfTheSecondaryLeavesTheEngineAtTheBoard(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      game.userPlays(4, 4);
      OrderedStartLeelaz secondary = game.created.get("B");
      secondary.setEngineCommand(root.resolve("missing").toString());
      secondary.holdNextStart();
      game.change(() -> game.pair.manager.switchEngine(1, false));
      assertTrue(secondary.startRequested.await(10, TimeUnit.SECONDS));
      game.replies("A", "R4");
      awaitCondition(() -> Lizzie.leelaz.holdsUnusedMove);
      secondary.mayStart.countDown();
      game.awaitAsked("A", 3);
      assertEquals("{C17=B, E15=B, Q16=W}", game.known(Lizzie.leelaz));
      game.replies("A", "S5");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
    }
  }

  /** Like {@link #playUntilTheEngineThinks}, but both engines of the pair think. */
  private static void playUntilThePairThinks(PairGame game) throws Exception {
    game.userPlays(2, 2);
    for (String engine : List.of("A", "B")) {
      game.awaitAsked(engine, 1);
      game.replies(engine, "Q16");
    }
    game.awaitEverywhere("{C17=B, Q16=W}");
    game.userPlays(3, 3);
    for (String engine : List.of("A", "B")) game.awaitAsked(engine, 2);
  }

  /**
   * The secondary plays a move of its own. It may think for longer than a restore waits for an
   * answer, so the restore must not begin before it is done.
   */
  @ParameterizedTest
  @CsvSource({
    "KataGo, one move, A", "KataGo, one move, B", "KataGo, game over, A", "KataGo, game over, B",
    "KataGo, another move, A", "KataGo, another move, B", "KataGo, komi, A", "KataGo, komi, B",
    "Gnugo, one move, A", "Gnugo, another move, A", "Gnugo, another move, B",
    // Gets one command at a time.
    "Golaxy, another move, A", "Golaxy, another move, B"
  })
  void bothEnginesGetTheBoardAgain(
      String program, String change, String first, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      Leelaz secondary = Lizzie.leelaz2;
      for (OrderedStartLeelaz engine : game.created.values()) engine.restoreTimeoutMillis = 700;
      switch (change) {
        case "game over" -> Lizzie.frame.isPlayingAgainstLeelaz = false;
        case "komi" -> SwingUtilities.invokeAndWait(() -> Lizzie.leelaz.komi(5.5));
        default -> takeBack(1);
      }
      if (change.equals("another move")) game.userPlays(4, 4);
      game.replies(first, first.equals("A") ? "R4" : "S5");
      Thread.sleep(1500L);
      assertEquals(2, game.timesAsked("A"));
      game.replies(first.equals("A") ? "B" : "A", first.equals("A") ? "S5" : "R4");

      String board =
          switch (change) {
            case "one move" -> "{C17=B, Q16=W}";
            case "another move" -> "{C17=B, E15=B, Q16=W}";
            default -> "{C17=B, D16=B, Q16=W}";
          };
      boolean asksAgain = change.equals("another move") || change.equals("komi");
      if (asksAgain) {
        for (String engine : List.of("A", "B")) game.awaitAsked(engine, 3);
      }
      game.awaitEverywhere(board);
      assertSame(secondary, Lizzie.leelaz2);
      assertTrue(secondary.isLoaded());
      if (!asksAgain) {
        assertEquals(2, game.timesAsked("A"));
        assertEquals(2, game.timesAsked("B"));
        return;
      }
      for (String engine : List.of("A", "B")) game.replies(engine, "T3");
      game.awaitEverywhere(board.replace("}", ", T3=W}"));
      assertEquals(3, game.timesAsked("A"));
      assertEquals(3, game.timesAsked("B"));
    }
  }

  /** The secondary that the restore waits for never replies. */
  @ParameterizedTest
  @ValueSource(strings = {"it ends", "it is restarted", "another is chosen"})
  void thePrimaryDoesNotWaitForASecondaryThatIsGone(
      String event, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      playUntilThePairThinks(game);
      takeBack(1);
      game.userPlays(4, 4);
      Leelaz primary = Lizzie.leelaz;
      game.replies("A", "R4");
      awaitCondition(() -> isBeingRestored(primary));
      Thread.sleep(200L);
      assertEquals(2, game.timesAsked("A"));
      switch (event) {
        case "it ends" -> game.replies("B", "exit");
        case "it is restarted" -> game.change(game.pair.manager::reStartEngine2);
        default -> game.change(() -> game.pair.manager.switchEngine(2, false));
      }
      // A restore gives up a process that is gone only after eight seconds.
      awaitCondition(() -> game.timesAsked("A") == 3, () -> "was not asked, " + game, 12);
      assertEquals("{C17=B, E15=B, Q16=W}", game.known(primary));
      String secondary = event.equals("another is chosen") ? "C" : "B";
      game.replies("A", "S5");
      String board = "{C17=B, E15=B, Q16=W, S5=W}";
      if (event.equals("it ends")) {
        awaitCondition(() -> PairGame.shown().equals(board), game::toString);
        assertEquals(board, game.known(primary));
      } else {
        game.pair.awaitChosen(secondary, false);
        game.replies(secondary, "S5");
        game.awaitEverywhere(board);
      }
      assertEquals(3, game.timesAsked("A"));
    }
  }

  /**
   * Both are asked, and each plays the move that it chooses, but the board has that of the primary.
   * The secondary is brought to it without a restore, whatever it chose and whenever.
   */
  @ParameterizedTest
  @CsvSource({
    "KataGo, S5, A", "KataGo, S5, B", "KataGo, R4, A", "KataGo, R4, B", "KataGo, pass, A",
    "KataGo, pass, B", "KataGo, resign, A", "KataGo, resign, B", "KataGo, ?, A",
    "Sayuri, S5, A", "Sayuri, S5, B", "Gnugo, S5, A", "Gnugo, S5, B", "Gnugo, R4, A",
    "Gnugo, R4, B", "Gnugo, resign, A", "Gnugo, resign, B", "Gnugo, ?, A",
    // Gets one command at a time.
    "Golaxy, S5, A", "Golaxy, S5, B"
  })
  void theSecondaryFollowsTheMoveOfThePrimary(
      String program, String chosen, String first, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      int cleared = game.told("B", "clear_board").size();
      game.replies(first, first.equals("A") ? "R4" : chosen);
      Thread.sleep(300L);
      game.replies(first.equals("A") ? "B" : "A", first.equals("A") ? chosen : "R4");
      game.awaitEverywhere("{C17=B, D16=B, Q16=W, R4=W}");

      game.userPlays(4, 4);
      for (String engine : List.of("A", "B")) {
        game.awaitAsked(engine, 3);
        game.replies(engine, engine.equals("A") ? "T3" : "T4");
      }
      game.awaitEverywhere("{C17=B, D16=B, E15=B, Q16=W, R4=W, T3=W}");
      assertEquals(cleared, game.told("B", "clear_board").size());
      assertTrue(Lizzie.leelaz2.isLoaded());
    }
  }

  /** The user goes on with the primary, and the secondary catches up move by move. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, S5, plays", "KataGo, R4, plays", "KataGo, resign, plays", "KataGo, S5, takes back",
    "KataGo, R4, takes back", "KataGo, resign, takes back", "Gnugo, S5, plays",
    "Gnugo, resign, plays", "Gnugo, S5, takes back", "Golaxy, S5, plays", "Golaxy, S5, takes back"
  })
  void theUserDoesNotWaitForTheSecondary(
      String program, String chosen, String next, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      for (OrderedStartLeelaz engine : game.created.values()) engine.restoreTimeoutMillis = 700;
      game.replies("A", "R4");
      awaitCondition(
          () -> PairGame.shown().equals("{C17=B, D16=B, Q16=W, R4=W}"), game::toString, 15);
      if (next.equals("takes back")) takeBack(2);
      game.userPlays(4, 4);
      game.awaitAsked("A", 3);
      game.replies("A", "T3");
      String before = next.equals("takes back") ? "{C17=B, " : "{C17=B, D16=B, ";
      String after = next.equals("takes back") ? "Q16=W, " : "Q16=W, R4=W, ";
      String board = before + "E15=B, " + after + "T3=W}";
      awaitCondition(() -> PairGame.shown().equals(board), game::toString, 15);
      // Longer than a command that changes the board may take when no engine thinks.
      Thread.sleep(1000L);
      assertEquals(2, game.timesAsked("B"));
      game.replies("B", chosen);
      game.awaitAsked("B", 3);
      game.replies("B", "T4");
      game.awaitEverywhere(board);
      assertTrue(Lizzie.leelaz2.isLoaded());
    }
  }

  /** Nothing takes the place of the move that the secondary has too much. */
  @ParameterizedTest
  @CsvSource({"KataGo, A", "KataGo, B", "Gnugo, A", "Gnugo, B"})
  void theSecondaryTakesItsMoveBackWhenThePrimaryResigns(
      String program, String first, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      setLeelazField(Lizzie.leelaz, "msg", allocate(VisibleMessage.class));
      game.replies(first, first.equals("A") ? "resign" : "S5");
      Thread.sleep(300L);
      game.replies(first.equals("A") ? "B" : "A", first.equals("A") ? "S5" : "resign");
      game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
    }
  }

  @ParameterizedTest
  @CsvSource({"KataGo, A", "KataGo, B", "Gnugo, A", "Gnugo, B"})
  void theSecondaryFollowsAPassOfThePrimary(
      String program, String first, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      game.replies(first, first.equals("A") ? "pass" : "S5");
      Thread.sleep(300L);
      game.replies(first.equals("A") ? "B" : "A", first.equals("A") ? "S5" : "pass");
      for (String engine : List.of("A", "B")) {
        awaitCondition(
            () -> movesOf(game, engine).equals("PASS D16 Q16 C17"),
            () -> engine + " knows " + movesOf(game, engine) + ", told " + game.told(engine, "pass"),
            15);
      }
      // The primary chose it, and only the secondary is told, once.
      game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
      for (String engine : List.of("A", "B")) {
        assertEquals(engine.equals("A") ? 0 : 1, game.toldBeforeNow(engine, "pass"), engine);
        assertEquals("PASS D16 Q16 C17", movesOf(game, engine), engine);
      }
      takeBack(2);
      game.awaitEverywhere("{C17=B, Q16=W}");
    }
  }

  private static String movesOf(PairGame game, String engine) {
    try {
      return Files.readString(GameGtpFixture.moves(game.directory, engine));
    } catch (IOException failure) {
      return failure.toString();
    }
  }

  private static boolean isSet(java.lang.reflect.Field flag, Object owner) {
    try {
      return flag.getBoolean(owner);
    } catch (IllegalAccessException failure) {
      throw new AssertionError(failure);
    }
  }

  /** What is written to an engine from now on, which a test may hold up or have fail once. */
  private static final class WatchedOutput extends java.io.BufferedOutputStream {
    private final String command;
    private final boolean fails;
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch goesOn = new CountDownLatch(1);
    private final List<String> writtenWithTheBoard = new CopyOnWriteArrayList<>();

    private WatchedOutput(Leelaz engine, String command, boolean fails) throws Exception {
      super((java.io.OutputStream) getLeelazField(engine, "outputStream"));
      this.command = command;
      this.fails = fails;
      Object binding = getLeelazField(engine, "readerStreamBinding");
      java.lang.reflect.Field output = binding.getClass().getDeclaredField("output");
      output.setAccessible(true);
      output.set(binding, this);
      setLeelazField(engine, "outputStream", this);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      String line = new String(bytes, offset, length).trim().replaceFirst("^\\d+ ", "");
      if (Thread.holdsLock(Lizzie.board)) writtenWithTheBoard.add(line);
      if (reached.getCount() > 0 && line.startsWith(command)) {
        reached.countDown();
        if (fails) throw new IOException("the test lets this write fail");
        try {
          goesOn.await();
        } catch (InterruptedException interrupted) {
          throw new IOException(interrupted);
        }
      }
      super.write(bytes, offset, length);
    }
  }

  private static void awaitNoMoveRequest(PairGame game, Leelaz engine) throws Exception {
    Object binding = getLeelazField(engine, "readerStreamBinding");
    java.lang.reflect.Field request = binding.getClass().getDeclaredField("moveRequest");
    request.setAccessible(true);
    awaitCondition(
        () -> {
          try {
            return request.get(binding) == null;
          } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
          }
        },
        game::toString,
        15);
  }

  /** It takes nothing for a while. What it has to be told waits, in order, and nothing else does. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, name, R4", "KataGo, undo, R4", "KataGo, play, R4", "Gnugo, name, R4",
    "Golaxy, name, R4", "KataGo, name, pass", "KataGo, name, resign"
  })
  void theMoveOfThePrimaryCountsWhileTheSecondaryReadsNothing(
      String program, String stuck, String move, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      Leelaz primary = Lizzie.leelaz;
      setLeelazField(primary, "msg", allocate(VisibleMessage.class));
      game.replies("B", "S5");
      awaitCondition(() -> game.known("B").contains("S5=W"), game::toString, 15);
      awaitNoMoveRequest(game, Lizzie.leelaz2);
      WatchedOutput output = new WatchedOutput(Lizzie.leelaz2, stuck, false);
      try {
        game.replies("A", move);
        assertTrue(output.reached.await(15, TimeUnit.SECONDS), game::toString);
        awaitCondition(() -> primary.unansweredMove == null && !primary.isThinking, game::toString);
        CountDownLatch free = new CountDownLatch(1);
        new Thread(
                () -> {
                  synchronized (Lizzie.board) {
                    free.countDown();
                  }
                })
            .start();
        assertTrue(free.await(5, TimeUnit.SECONDS), "somebody keeps the board");
        String white = move.equals("R4") ? ", R4=W" : "";
        assertEquals("{C17=B, D16=B, Q16=W" + white + "}", PairGame.shown());
        if (move.equals("R4")) {
          SwingUtilities.invokeLater(() -> Lizzie.board.place(4, 4, Stone.BLACK));
          awaitCondition(() -> PairGame.shown().contains("E15=B"), game::toString);
        }
        assertEquals(List.of(), output.writtenWithTheBoard);
      } finally {
        output.goesOn.countDown();
      }
      if (!move.equals("R4")) {
        game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
        assertEquals(move.equals("pass") ? "PASS D16 Q16 C17" : "D16 Q16 C17", movesOf(game, "B"));
        return;
      }
      for (String engine : List.of("A", "B")) game.awaitAsked(engine, 3);
      assertEquals("E15 R4 D16 Q16 C17", movesOf(game, "B"));
      game.replies("A", "T3");
      game.replies("B", "T4");
      game.awaitEverywhere("{C17=B, D16=B, E15=B, Q16=W, R4=W, T3=W}");
      assertEquals(List.of(), output.writtenWithTheBoard);
    }
  }

  /** The engine never sees that command, so it has another board, and gets all of it again. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, undo", "KataGo, play", "Gnugo, undo", "Gnugo, play", "Golaxy, undo",
    // Nothing fails.
    "KataGo, no such command"
  })
  void aSecondaryThatACommandDoesNotReachGetsTheBoard(
      String program, String lost, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      Leelaz secondary = Lizzie.leelaz2;
      game.replies("B", "S5");
      awaitCondition(() -> game.known("B").contains("S5=W"), game::toString, 15);
      awaitNoMoveRequest(game, secondary);
      WatchedOutput output = new WatchedOutput(secondary, lost, true);
      game.replies("A", "R4");
      game.awaitEverywhere("{C17=B, D16=B, Q16=W, R4=W}");
      assertEquals(lost.equals("no such command") ? 1 : 0, output.reached.getCount());
      assertSame(secondary, EngineManager.secondaryInUse());
      game.userPlays(4, 4);
      for (String engine : List.of("A", "B")) game.awaitAsked(engine, 3);
      game.replies("A", "T3");
      game.replies("B", "T4");
      game.awaitEverywhere("{C17=B, D16=B, E15=B, Q16=W, R4=W, T3=W}");
    }
  }

  /** The secondary is turned off after the first of the commands that bring it to that move. */
  @ParameterizedTest
  @CsvSource({"KataGo, R4", "Gnugo, R4", "KataGo, resign"})
  void theMoveOfThePrimaryCountsIfTheSecondaryEndsMeanwhile(
      String program, String move, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      Leelaz primary = Lizzie.leelaz;
      setLeelazField(primary, "msg", allocate(VisibleMessage.class));
      game.replies("B", "S5");
      awaitCondition(() -> game.known("B").contains("S5=W"), game::toString, 15);
      Thread.sleep(200L);
      Object binding = getLeelazField(Lizzie.leelaz2, "readerStreamBinding");
      java.lang.reflect.Field ended = binding.getClass().getDeclaredField("readerShutdownRequested");
      java.lang.reflect.Field output = binding.getClass().getDeclaredField("output");
      ended.setAccessible(true);
      output.setAccessible(true);
      java.io.BufferedOutputStream endsAfterACommand =
          new java.io.BufferedOutputStream((java.io.BufferedOutputStream) output.get(binding)) {
            @Override
            public synchronized void flush() throws IOException {
              super.flush();
              try {
                ended.set(binding, true);
              } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
              }
            }
          };
      output.set(binding, endsAfterACommand);
      setLeelazField(Lizzie.leelaz2, "outputStream", endsAfterACommand);
      try {
        game.replies("A", move);
        awaitCondition(() -> isSet(ended, binding), game::toString);
        awaitCondition(() -> primary.unansweredMove == null && !primary.isThinking);
        if (move.equals("resign")) return;
        String board = "{C17=B, D16=B, Q16=W, R4=W}";
        awaitCondition(() -> PairGame.shown().equals(board), game::toString);
        game.userPlays(4, 4);
        game.awaitAsked("A", 3);
        assertEquals("{C17=B, D16=B, E15=B, Q16=W, R4=W}", game.known(primary));
        game.replies("A", "T3");
        awaitCondition(() -> PairGame.shown().contains("T3=W"), game::toString);
      } finally {
        ended.set(binding, false);
      }
    }
  }

  /** What it chose is gone with the board that it had then. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, it gets the board", "Gnugo, it gets the board", "KataGo, it is restarted",
    "Gnugo, it is restarted", "KataGo, it comes only now", "Gnugo, it comes only now"
  })
  void aSecondaryThatGotTheBoardInTheMeantimeHasNoMoveToTakeBack(
      String program, String event, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean added = event.equals("it comes only now");
    try (PairGame game = new PairGame(root, program, added ? null : "B")) {
      if (added) playUntilTheEngineThinks(game);
      else {
        playUntilThePairThinks(game);
        game.replies("B", "S5");
        // Or the restart ends the process before that, and the next one takes this reply.
        awaitCondition(() -> game.known("B").contains("S5=W"), game::toString, 15);
      }
      switch (event) {
        case "it gets the board" ->
            SwingUtilities.invokeAndWait(
                () -> Lizzie.board.resendMoveToSecondary(Lizzie.leelaz2, confirmed -> {}));
        case "it is restarted" -> game.change(game.pair.manager::reStartEngine2);
        default -> game.change(() -> game.pair.manager.switchEngine(1, false));
      }
      Thread.sleep(1500L);
      game.replies("A", "R4");
      game.awaitEverywhere("{C17=B, D16=B, Q16=W, R4=W}");
      game.userPlays(4, 4);
      game.awaitAsked("A", 3);
      game.replies("A", "T3");
      game.replies("B", "T4");
      game.awaitEverywhere("{C17=B, D16=B, E15=B, Q16=W, R4=W, T3=W}");
    }
  }

  /** An engine that knows no undo gets the whole board, or is not used if it does not take it. */
  @ParameterizedTest
  @CsvSource({"KataGo, true", "Gnugo, true", "KataGo, false", "Gnugo, false"})
  void aSecondaryThatRefusesToFollowDoesNotKeepAnotherBoard(
      String program, boolean takesTheBoard, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      Leelaz secondary = Lizzie.leelaz2;
      List<String> known = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
      known.remove("undo");
      known.add("kata-genmove_analyze");
      if (takesTheBoard) known.add("loadsgf");
      else known.remove("clear_board");
      Files.write(GameGtpFixture.commands(game.directory, "B"), known);
      game.replies("A", "R4");
      game.replies("B", "S5");
      if (!takesTheBoard) {
        awaitCondition(() -> EngineManager.secondaryInUse() == null, game::toString, 15);
      }
      game.awaitEverywhere("{C17=B, D16=B, Q16=W, R4=W}");
      assertEquals(takesTheBoard, EngineManager.secondaryInUse() == secondary);
      game.userPlays(4, 4);
      game.awaitAsked("A", 3);
      game.replies("A", "T3");
      if (takesTheBoard) game.replies("B", "T3");
      game.awaitEverywhere("{C17=B, D16=B, E15=B, Q16=W, R4=W, T3=W}");
    }
  }

  /** Nothing can be sent to it then, so no restore fails that would take it out of use. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void aSecondaryThatCanGetNoBoardIsTurnedOff(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      game.startsAgain(2);
      for (String engine : List.of("A", "B")) game.awaitAsked(engine, 1);
      Leelaz secondary = Lizzie.leelaz2;
      List<String> known = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
      known.remove("undo");
      Files.write(GameGtpFixture.commands(game.directory, "B"), known);
      game.replies("A", "C3");
      game.replies("B", "S5");
      awaitCondition(() -> !secondary.isStarted(), game::toString, 15);
      game.userPlays(4, 4);
      game.awaitAsked("A", 2);
      game.replies("A", "T3");
      game.awaitEverywhere("{C3=W, D4=B, E15=B, Q16=B, T3=W}");
    }
  }

  /** It ends, or never replies, after the primary has moved. */
  @ParameterizedTest
  @CsvSource({"KataGo, exit", "Gnugo, exit", "KataGo, nothing", "Gnugo, nothing"})
  void theGameGoesOnWithoutAReplyOfTheSecondary(
      String program, String reply, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      Leelaz primary = Lizzie.leelaz;
      game.replies("A", "R4");
      awaitCondition(
          () -> PairGame.shown().equals("{C17=B, D16=B, Q16=W, R4=W}"), game::toString, 15);
      if (reply.equals("exit")) game.replies("B", reply);
      game.userPlays(4, 4);
      game.awaitAsked("A", 3);
      game.replies("A", "T3");
      String board = "{C17=B, D16=B, E15=B, Q16=W, R4=W, T3=W}";
      awaitCondition(() -> PairGame.shown().equals(board), game::toString, 15);
      assertEquals(board, game.known(primary));
      assertTrue(primary.isLoaded());
    }
  }

  /** A game by analysis asks neither engine for a move, so both are told all of them. */
  @Test
  void bothEnginesAreToldTheMovesOfAGameByAnalysis(@org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
          });
      game.userPlays(2, 2);
      SwingUtilities.invokeAndWait(() -> Lizzie.board.place("R4"));
      game.awaitEverywhere("{C17=B, R4=W}");
      assertEquals(0, game.timesAsked("A") + game.timesAsked("B"));
      Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
    }
  }

  /** The end of an analysis game waits in the queue for the engine, and the board follows it. */
  @Test
  void aBreadthThatIsBroughtBackDoesNotHoldUpTheRestore(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      AnalysisGameBreadth analysisGame = new AnalysisGameBreadth(Stream.of(Lizzie.leelaz));
      analysisGame.turnOff();
      awaitCondition(
          () -> !game.told("A", "kata-set-param analysisWideRootNoise").isEmpty(),
          () -> game.told("A", "").toString());
      playUntilTheEngineThinks(game);
      analysisGame.end(Lizzie.leelaz);
      takeBack(1);
      game.userPlays(4, 4);
      game.replies("A", "R4");
      game.awaitAsked("A", 3);
      assertEquals("{C17=B, E15=B, Q16=W}", game.known(Lizzie.leelaz));
      List<String> told = game.told("A", "");
      List<String> breadth = game.told("A", "kata-set-param analysisWideRootNoise");
      assertEquals("kata-set-param analysisWideRootNoise 0.04", breadth.get(breadth.size() - 1));
      String request = game.told("A", "genmove").get(2);
      assertTrue(
          told.lastIndexOf(breadth.get(breadth.size() - 1)) < told.lastIndexOf(request),
          told::toString);
      game.replies("A", "S5");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
    }
  }

  /** The toolbar shows the values of the primary alone, so the secondary has to have them too. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "is added", "is added during analysis", "is replaced", "is restarted",
        "restarts by itself", "restarts after the primary", "was in the background"
      })
  void aSecondaryGetsTheParametersThatTheUserSetWithoutIt(
      String how, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    boolean added = how.startsWith("is added");
    boolean later =
        how.equals("restarts after the primary") || how.equals("was in the background");
    try (PairGame game = new PairGame(root, "KataGo", added ? null : "B")) {
      showParameterControls(game);
      String name = how.equals("is replaced") ? "C" : "B";
      if (how.equals("is added during analysis")) {
        pressAnalyze();
        awaitAnalyses(game, "A", 1);
      }
      if (!later) setParameters("0.2", "1.5");
      if (!added && !later) {
        // Both have it at once, and only once.
        awaitParameters(game, "B", List.of("0.2"), List.of("1.5"));
      }
      Leelaz before = Lizzie.leelaz2;
      switch (how) {
        case "restarts after the primary" -> {
          Leelaz primary = Lizzie.leelaz;
          end(game, primary, "dies");
          end(game, before, "dies");
          awaitCondition(
              () -> !primary.isStarted() && !before.isStarted(), game::toString, 15);
          Leelaz.AutomaticRestartAttempt first = primary.beginAutomaticEngineRestartAttempt();
          Leelaz.AutomaticRestartAttempt second = before.beginAutomaticEngineRestartAttempt();
          restart(game, first);
          awaitCondition(
              () -> primary.isLoaded() && primary.isLifecycleFree(), game::toString, 15);
          Path hold = Files.createFile(GameGtpFixture.hold(game.directory, "B"));
          restart(game, second);
          awaitCondition(before::isStarted, game::toString, 15);
          // This start does not hold the primary, which takes the edit alone.
          setParameters("0.2", "1.5");
          assertFalse(before.isLifecycleFree());
          Files.delete(hold);
          awaitCondition(
              () -> before.isLoaded() && before.isLifecycleFree(), game::toString, 15);
        }
        case "was in the background" -> {
          Process process = game.pair.runInBackground("B", "C");
          setParameters("0.2", "1.5");
          game.pair.choose("B", false);
          assertSame(process, processOf(Lizzie.leelaz2));
        }
        case "is restarted" -> {
          Object process = readerOf(before);
          game.change(game.pair.manager::reStartEngine2);
          awaitCondition(
              () -> process != readerOf(before) && before.isLoaded(), game::toString, 15);
          game.pair.awaitChosen("B", false);
        }
        case "restarts by itself" -> {
          end(game, before, "dies");
          awaitCondition(() -> !before.isStarted(), game::toString, 15);
          restart(game, before.beginAutomaticEngineRestartAttempt());
          awaitCondition(
              () -> before.isLoaded() && before.isLifecycleFree(), game::toString, 15);
        }
        default -> game.pair.choose(name, false);
      }
      boolean again = how.equals("is restarted") || how.equals("restarts by itself");
      awaitParameters(
          game,
          name,
          again ? List.of("0.2", "0.2") : List.of("0.2"),
          again ? List.of("1.5", "1.5") : List.of("1.5"));
      if (how.equals("is added during analysis")) awaitAnalysisAfterTheParameters(game, "B");
      // One that has them follows the next edit as before.
      setParameters("0", "0");
      List<String> wrn = again ? List.of("0.2", "0.2", "0.0") : List.of("0.2", "0.0");
      List<String> pda = again ? List.of("1.5", "1.5", "0.0") : List.of("1.5", "0.0");
      awaitParameters(game, name, wrn, pda);
    }
  }

  /** The secondary keeps its own values then. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "only the console set them", "the primary was changed since",
        "the console has changed them since", "the user set them back"
      })
  void aSecondaryKeepsItsParametersWhen(
      String what, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      showParameterControls(game);
      if (!what.startsWith("only")) setParameters("0.2", "1.5");
      switch (what) {
        case "the primary was changed since" -> game.pair.choose("C", true);
        case "the user set them back" -> setParameters("0.04", "0");
        default -> {
          Lizzie.leelaz.sendCommand("kata-set-param analysisWideRootNoise 0.3");
          Lizzie.leelaz.sendCommand("kata-set-param playoutDoublingAdvantage 0.5");
          awaitCondition(() -> Double.valueOf(0.5).equals(Lizzie.leelaz.confirmedPda()));
        }
      }
      game.pair.choose("B", false);
      awaitParameters(game, "B", List.of(), List.of());
    }
  }

  /** Turned off for a game, the breadth of the primary is not the one that the user set. */
  @Test
  void aSecondaryAddedDuringAnAnalysisGameGetsTheBreadthOfTheUserAfterIt(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      showParameterControls(game);
      setParameters("0.2", "1.5");
      AnalysisGameBreadth analysisGame = new AnalysisGameBreadth(Stream.of(Lizzie.leelaz));
      analysisGame.turnOff();
      awaitCondition(
          () -> Double.valueOf(0).equals(Lizzie.leelaz.confirmedAnalysisWideRootNoise()));
      game.pair.choose("B", false);
      awaitParameters(game, "B", List.of(), List.of("1.5"));
      pressAnalyze();
      awaitAnalysesOfBoth(game, 1);
      SwingUtilities.invokeAndWait(() -> analysisGame.end(Lizzie.leelaz));
      awaitParameters(game, "B", List.of("0.2"), List.of("1.5"));
      awaitAnalysisAfterTheParameters(game, "B");
    }
  }

  @Test
  void aSecondaryWithAnAggressivenessOfItsOwnGetsOnlyTheBreadth(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      showParameterControls(game);
      setParameters("0.2", "1.5");
      game.created.get("B").isDymPda = true;
      game.pair.choose("B", false);
      assertTrue(Lizzie.leelaz2.isDymPda);
      awaitParameters(game, "B", List.of("0.2"), List.of());
    }
  }

  /** While it was the primary, the user gave it other values than it had as the secondary. */
  @Test
  void aSecondaryThatWasThePrimaryGetsTheParametersAgain(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      showParameterControls(game);
      setParameters("0.2", "1.5");
      awaitParameters(game, "B", List.of("0.2"), List.of("1.5"));
      game.pair.choose("C", false);
      game.pair.choose("B", true);
      setParameters("0.1", "0.5");
      game.pair.choose("A", true);
      game.pair.choose("B", false);
      awaitParameters(game, "B", List.of("0.2", "0.1", "0.2"), List.of("1.5", "0.5", "1.5"));
    }
  }

  /** The aggressiveness is refused at once then, and no answer follows that could repeat it. */
  @Test
  void aSecondaryGetsTheParametersThoughAnotherCommandIsBeingWritten(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      showParameterControls(game);
      setParameters("0.04", "1.5");
      OrderedStartLeelaz secondary = game.created.get("B");
      secondary.refusesParameters = true;
      game.pair.choose("B", false);
      awaitCondition(() -> secondary.confirmedPda() != null);
      CountDownLatch writing = new CountDownLatch(1);
      CountDownLatch written = new CountDownLatch(1);
      Thread writer =
          new Thread(
              () ->
                  EngineManager.runIfNoActiveEngineGameAnalysisOutput(
                      () -> {
                        writing.countDown();
                        try {
                          written.await(20, TimeUnit.SECONDS);
                        } catch (InterruptedException stopped) {
                          throw new AssertionError(stopped);
                        }
                      }));
      writer.start();
      assertTrue(writing.await(10, TimeUnit.SECONDS));
      secondary.refusesParameters = false;
      SwingUtilities.invokeAndWait(() -> LizzieFrame.menu.refreshBreadthAdmission());
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(List.of(), setIn(game, "B", "playoutDoublingAdvantage"));
      written.countDown();
      writer.join();
      awaitParameters(game, "B", List.of(), List.of("1.5"));
    }
  }

  /** The answer is shown under the locks of the primary, which may come after that of B. */
  @Test
  void showingAnAnswerOfThePrimaryDoesNotWaitForTheSecondary(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", "B")) {
      showParameterControls(game);
      Method lockOf = Leelaz.class.getDeclaredMethod("engineArbitrationLock");
      lockOf.setAccessible(true);
      Object lock = lockOf.invoke(Lizzie.leelaz2);
      CountDownLatch held = new CountDownLatch(1);
      CountDownLatch shown = new CountDownLatch(1);
      AtomicBoolean waited = new AtomicBoolean();
      Thread holder =
          new Thread(
              () -> {
                synchronized (lock) {
                  held.countDown();
                  try {
                    waited.set(!shown.await(5, TimeUnit.SECONDS));
                  } catch (InterruptedException stopped) {
                    throw new AssertionError(stopped);
                  }
                }
              });
      SwingUtilities.invokeAndWait(
          () -> {
            holder.start();
            try {
              held.await();
            } catch (InterruptedException stopped) {
              throw new AssertionError(stopped);
            }
            assertTrue(Lizzie.leelaz.showConfirmedAnalysisParameters());
            shown.countDown();
          });
      holder.join();
      assertFalse(waited.get(), "the toolbar waited for the secondary");
    }
  }

  /** No game is played, and the toolbar shows what the primary has. */
  private static void showParameterControls(PairGame game) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          Lizzie.frame.isPlayingAgainstLeelaz = false;
          try {
            Field texts = Menu.class.getDeclaredField("resourceBundle");
            texts.setAccessible(true);
            texts.set(LizzieFrame.menu, Lizzie.resourceBundle);
            Method controls = Menu.class.getDeclaredMethod("initializeKataAnalysisFields");
            controls.setAccessible(true);
            controls.invoke(LizzieFrame.menu);
            ((PairGameFrame) Lizzie.frame).hasParameterControls = true;
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    awaitCondition(
        () -> {
          Menu.requestBreadthAdmissionRefresh();
          return LizzieFrame.menu.txtWRN.isEnabled()
              && LizzieFrame.menu.txtWRN.getText().equals("0.04");
        },
        () ->
            "the toolbar shows "
                + LizzieFrame.menu.txtWRN.getText()
                + ", A was told "
                + game.told("A", ""),
        15);
  }

  /** As the user does on the toolbar. */
  private static void setParameters(String breadth, String aggressiveness) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          LizzieFrame.menu.setUseWrn(true, LizzieFrame.menu.txtWRN.getText());
          LizzieFrame.menu.txtWRN.setText(breadth);
          LizzieFrame.menu.setUseGfPda(true, LizzieFrame.menu.txtGfPDA.getText());
        });
    // The toolbar refuses this one while another command is being written, and keeps the text.
    boolean[] taken = {false};
    for (int i = 0; i < 200 && !taken[0]; i++) {
      if (i > 0) Thread.sleep(20L);
      SwingUtilities.invokeAndWait(
          () -> {
            LizzieFrame.menu.txtGfPDA.setText(aggressiveness);
            taken[0] = Lizzie.leelaz.pda == Double.parseDouble(aggressiveness);
          });
    }
    awaitCondition(
        () ->
            Double.valueOf(breadth).equals(Lizzie.leelaz.confirmedAnalysisWideRootNoise())
                && Double.valueOf(aggressiveness).equals(Lizzie.leelaz.confirmedPda()),
        () ->
            "the primary has "
                + Lizzie.leelaz.confirmedAnalysisWideRootNoise()
                + " and "
                + Lizzie.leelaz.confirmedPda(),
        15);
  }

  /** The engine was told to set these values, in this order, and gets no others. */
  private static void awaitParameters(
      PairGame game, String engine, List<String> breadth, List<String> aggressiveness)
      throws Exception {
    java.util.function.BooleanSupplier has =
        () ->
            setIn(game, engine, "analysisWideRootNoise").equals(breadth)
                && setIn(game, engine, "playoutDoublingAdvantage").equals(aggressiveness);
    java.util.function.Supplier<String> told =
        () -> engine + " was told " + game.told(engine, "set-param") + ", " + game;
    awaitCondition(has, told, 10);
    // A copy of the same edit, or a value that is not to be given, would come after an answer.
    for (int i = 0; i < 5; i++) {
      Menu.requestBreadthAdmissionRefresh();
      Thread.sleep(40L);
    }
    assertTrue(has.getAsBoolean(), told);
  }

  /** Any command ends the analysis of an engine. */
  private static void awaitAnalysisAfterTheParameters(PairGame game, String engine)
      throws Exception {
    awaitCondition(
        () -> {
          List<String> told = game.told(engine, "kata-");
          return !told.isEmpty() && told.get(told.size() - 1).startsWith("kata-analyze");
        },
        () -> engine + " does not analyze, told " + game.told(engine, "kata-"),
        15);
  }

  private static List<String> setIn(PairGame game, String engine, String parameter) {
    return game.told(engine, "kata-set-param " + parameter + " ").stream()
        .map(line -> line.substring(line.lastIndexOf(' ') + 1))
        .toList();
  }

  private static Object readerOf(Leelaz engine) {
    try {
      return getLeelazField(engine, "readerStreamBinding");
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** Stands for the open message about the end of the game. */
  private static final class VisibleMessage extends featurecat.lizzie.gui.Message {
    @Override
    public boolean isVisible() {
      return true;
    }
  }

  /** The stones of a handicap game come from the engine, which may still think about the last one. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, before the start, false", "KataGo, before the start, true",
    "KataGo, after the start, false", "KataGo, after the start, true",
    "Gnugo, before the start, false", "Gnugo, before the start, true",
    "Gnugo, after the start, false", "Gnugo, after the start, true",
    "Golaxy, before the start, true", "Golaxy, after the start, true"
  })
  void aHandicapGameBeginsWithTheStonesInTheEngine(
      String program, String reply, boolean slow, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      game.startsAgain(2);
      Path hold = GameGtpFixture.hold(game.directory, "A");
      if (slow) Files.createFile(hold);
      // The game itself gives the engine a second to settle before its first command.
      if (reply.equals("after the start")) Thread.sleep(1800L);
      game.replies("A", "R4");
      if (slow) {
        Thread.sleep(reply.equals("after the start") ? 600L : 1800L);
        Files.delete(hold);
      }
      game.awaitAsked("A", 3);
      game.replies("A", "C3");
      game.awaitEverywhere("{C3=W, D4=B, Q16=B}");
      assertEquals(1, game.told("A", "handicap").size());
      game.userPlays(4, 4);
      game.awaitAsked("A", 4);
      game.replies("A", "S5");
      game.awaitEverywhere("{C3=W, D4=B, E15=B, Q16=B, S5=W}");

      game.startsAgain(0);
      Thread.sleep(1500L);
      game.userPlays(2, 2);
      game.awaitAsked("A", 5);
      game.replies("A", "Q17");
      game.awaitEverywhere("{C17=B, Q17=W}");
      assertEquals(5, game.timesAsked("A"));
    }
  }

  /** Either engine of the pair may be the last to finish its move of the last game. */
  @ParameterizedTest
  @CsvSource({"KataGo, A", "KataGo, B", "Gnugo, A", "Gnugo, B"})
  void aHandicapGameOfAPairWaitsForBothEngines(
      String program, String last, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      playUntilThePairThinks(game);
      game.startsAgain(2);
      game.replies(last.equals("A") ? "B" : "A", "R4");
      Thread.sleep(2500L);
      assertEquals(0, game.told("A", "handicap").size());
      game.replies(last, "S5");
      game.awaitAsked("A", 3);
      assertEquals("{D4=B, Q16=B}", game.known(Lizzie.leelaz));
      game.replies("A", "C3");
      game.awaitAsked("B", 3);
      game.replies("B", "C3");
      game.awaitEverywhere("{C3=W, D4=B, Q16=B}");
      assertTrue(Lizzie.leelaz.isLoaded() && Lizzie.leelaz2.isLoaded());
    }
  }

  /** The engines may choose different stones. Those of the primary count. */
  @ParameterizedTest
  @CsvSource({"KataGo, C16 R4", "Gnugo, C16 R4", "KataGo, exit", "Gnugo, exit"})
  void aHandicapGameOfAPairHasTheStonesOfThePrimary(
      String program, String secondary, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      Files.writeString(GameGtpFixture.handicap(game.directory, "B"), secondary);
      game.startsAgain(2);
      game.awaitAsked("A", 1);
      assertEquals("{D4=B, Q16=B}", PairGame.shown());
      assertEquals("{D4=B, Q16=B}", game.known(Lizzie.leelaz2));
      game.replies("A", "C3");
      game.awaitAsked("B", 1);
      game.replies("B", "C3");
      game.awaitEverywhere("{C3=W, D4=B, Q16=B}");
      assertTrue(Lizzie.leelaz.isLoaded() && Lizzie.leelaz2.isLoaded());
    }
  }

  /** It would go on from the empty board, so it is turned off, and the user can choose it again. */
  @ParameterizedTest
  @CsvSource({"KataGo, true", "Gnugo, true", "KataGo, false", "Gnugo, false"})
  void aSecondaryThatDoesNotTakeTheStonesIsTurnedOff(
      String program, boolean inAGame, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      List<String> known = new ArrayList<>(GameGtpFixture.BASIC_COMMANDS);
      known.addAll(List.of("fixed_handicap", "place_free_handicap", "kata-genmove_analyze"));
      Files.write(GameGtpFixture.commands(game.directory, "B"), known);
      Leelaz secondary = Lizzie.leelaz2;
      if (inAGame) {
        game.startsAgain(2);
        game.awaitAsked("A", 1);
        game.replies("A", "C3");
        game.awaitEverywhere("{C3=W, D4=B, Q16=B}");
        game.userPlays(4, 4);
        game.awaitAsked("A", 2);
        game.replies("A", "S5");
        game.awaitEverywhere("{C3=W, D4=B, E15=B, Q16=B, S5=W}");
      } else {
        SwingUtilities.invokeAndWait(
            () -> {
              Lizzie.frame.isPlayingAgainstLeelaz = false;
              assertTrue(Lizzie.leelaz.sendRawConsoleCommand("fixed_handicap 2"));
            });
        awaitCondition(() -> !secondary.isStarted(), game::toString, 15);
        game.awaitEverywhere("{D4=B, Q16=B}");
      }
      assertEquals(0, game.timesAsked("B"));
      assertFalse(secondary.isStarted());
      assertEquals(-1, EngineManager.currentEngineNo2);
      assertEquals(1, ((PairGameFrame) Lizzie.frame).restoreFailures);

      Files.delete(GameGtpFixture.commands(game.directory, "B"));
      game.pair.choose("B", false);
      game.awaitEverywhere(PairGame.shown());
      assertTrue(Lizzie.leelaz2.isLoaded());
    }
  }

  /** The restore for the stones fails then, but the start of the engine brings them as well. */
  @ParameterizedTest
  @CsvSource({"KataGo, B", "Gnugo, B", "KataGo, C", "Gnugo, C"})
  void aSecondaryThatIsChangedWhileItGetsTheStonesStaysInUse(
      String program, String next, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      Path hold = GameGtpFixture.hold(game.directory, "B");
      Files.writeString(hold, "loadsgf");
      game.startsAgain(2);
      awaitCondition(() -> !game.told("B", "loadsgf").isEmpty(), game::toString, 15);
      Object before = Lizzie.leelaz2.engineIncarnationSnapshot();
      EngineManager manager = game.pair.manager;
      game.change(next.equals("B") ? manager::reStartEngine2 : () -> manager.switchEngine(2, false));
      Thread.sleep(300L);
      Files.delete(hold);
      awaitCondition(
          () ->
              EngineManager.secondaryInUse() != null
                  && Lizzie.leelaz2.oriEnginename.equals(next)
                  && Lizzie.leelaz2.engineIncarnationSnapshot() != before,
          game::toString,
          15);
      awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.ACTIVE);
      game.awaitAsked("A", 1);
      game.replies("A", "C3");
      // It is asked as well if it has come by then.
      game.replies(next, "C3");
      game.awaitEverywhere("{C3=W, D4=B, Q16=B}");
      assertTrue(Lizzie.leelaz2.isStarted() && Lizzie.leelaz2.isLoaded());
    }
  }

  /** A change of the primary holds the secondary as well, and sends the board to both. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, switch, C",
    "Gnugo, switch, C",
    "KataGo, restart, A",
    "Gnugo, restart, A",
    "KataGo, restart by itself, A",
    "Gnugo, restart by itself, A"
  })
  void aSecondaryStaysInUseWhenThePrimaryIsChangedBeforeItGetsTheStones(
      String program, String change, String next, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      Leelaz primary = Lizzie.leelaz;
      Leelaz secondary = Lizzie.leelaz2;
      Object incarnation = secondary.engineIncarnationSnapshot();
      Object before = primary.engineIncarnationSnapshot();
      EngineManager manager = game.pair.manager;
      Path hold = GameGtpFixture.hold(game.directory, next);
      Files.writeString(GameGtpFixture.handicap(game.directory, "B"), "C16 R4");
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            assertTrue(primary.sendRawConsoleCommand("fixed_handicap 2"));
            try {
              // The stones are shown, but the secondary gets them only after this event.
              awaitCondition(() -> PairGame.shown().equals("{D4=B, Q16=B}"), game::toString, 15);
              Files.writeString(hold, "loadsgf play");
              game.change(
                  switch (change) {
                    case "switch" -> () -> manager.switchEngine(2, true);
                    case "restart" -> manager::reStartEngine;
                    default -> () -> restartByItself(primary);
                  });
              awaitCondition(() -> isHeldByAChange(secondary), game::toString, 15);
            } catch (Exception failure) {
              throw new AssertionError(failure);
            }
          });
      // The first one sees the restore of the secondary refused, the second one what follows.
      for (int i = 0; i < 2; i++) SwingUtilities.invokeAndWait(() -> {});
      assertSame(secondary, EngineManager.secondaryInUse(), "the secondary was turned off");
      Files.delete(hold);
      awaitCondition(
          () ->
              Lizzie.leelaz != null
                  && Lizzie.leelaz.oriEnginename.equals(next)
                  && Lizzie.leelaz.engineIncarnationSnapshot() != before
                  && Lizzie.leelaz.isLoaded()
                  && !isHeldByAChange(secondary),
          game::toString,
          15);
      assertSame(secondary, EngineManager.secondaryInUse());
      assertSame(incarnation, secondary.engineIncarnationSnapshot());
      game.awaitEverywhere("{D4=B, Q16=B}");
      assertTrue(secondary.isStarted() && secondary.isLoaded());
    }
  }

  /** It is turned off as it runs without the stones, and a restart brings them. */
  @ParameterizedTest
  @CsvSource({"KataGo, true", "Gnugo, true", "KataGo, false", "Gnugo, false"})
  void aSecondaryThatRestartsBeforeItIsTurnedOffStaysInUse(
      String program, boolean restarts, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      Files.write(GameGtpFixture.commands(game.directory, "B"), GameGtpFixture.BASIC_COMMANDS);
      OrderedStartLeelaz secondary = (OrderedStartLeelaz) Lizzie.leelaz2;
      Object before = secondary.engineIncarnationSnapshot();
      int entry = EngineManager.currentEngineNo2;
      CountDownLatch reached = new CountDownLatch(1);
      secondary.onceSeenAliveByAnEvent =
          () -> {
            reached.countDown();
            if (!restarts) return;
            try {
              Files.delete(GameGtpFixture.commands(game.directory, "B"));
              game.change(() -> restartByItself(secondary));
              awaitCondition(
                  () -> secondary.engineIncarnationSnapshot() != before && secondary.isStarted(),
                  game::toString,
                  15);
            } catch (Exception failure) {
              throw new AssertionError(failure);
            }
          };
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            assertTrue(Lizzie.leelaz.sendRawConsoleCommand("fixed_handicap 2"));
          });
      assertTrue(reached.await(15, TimeUnit.SECONDS), game::toString);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(restarts ? entry : -1, EngineManager.currentEngineNo2);
      assertEquals(restarts, secondary.isStarted());
      if (restarts) awaitCondition(() -> secondary.isLoaded(), game::toString, 15);
      game.awaitEverywhere("{D4=B, Q16=B}");
      assertEquals(restarts, secondary.isStarted() && secondary.isLoaded());
    }
  }

  private static boolean isHeldByAChange(Leelaz engine) {
    return !engine.submitOrdinaryLiveBoardForwarding(
        EngineManager.OrdinaryLiveBoardForwardingIntent.of(() -> true));
  }

  /** What the user types goes to both engines, of which the primary counts as well. */
  @ParameterizedTest
  @CsvSource({"KataGo, place_free_handicap 2", "KataGo, fixed_handicap 2", "Gnugo, fixed_handicap 2"})
  void theStonesThatAreTypedIntoTheConsoleAreThoseOfThePrimary(
      String program, String command, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      Files.writeString(GameGtpFixture.handicap(game.directory, "B"), "C16 R4");
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            assertTrue(Lizzie.leelaz.sendRawConsoleCommand(command));
          });
      game.awaitEverywhere("{D4=B, Q16=B}");
    }
  }

  /** The stones are on the board, but the first move waits for the secondary to have them. */
  @ParameterizedTest
  @CsvSource({"KataGo, is stopped", "Gnugo, is stopped", "KataGo, loses its engine"})
  void aHandicapGameMayEndWhileTheSecondaryGetsItsStones(
      String program, String event, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, "B")) {
      Leelaz engine = Lizzie.leelaz;
      Path hold = GameGtpFixture.hold(game.directory, "B");
      Files.writeString(hold, "loadsgf play");
      game.startsAgain(2);
      awaitCondition(() -> PairGame.shown().equals("{D4=B, Q16=B}"), game::toString, 15);
      SwingUtilities.invokeAndWait(
          () -> {
            assertTrue(Lizzie.frame.isHumanGameStartPending());
            if (event.equals("is stopped")) Lizzie.frame.stopAiPlayingAndPolicy();
          });
      if (event.equals("loses its engine")) {
        ((Process) getLeelazField(engine, "process")).destroyForcibly();
      }
      awaitCondition(() -> !Lizzie.frame.isPlayingAgainstLeelaz, game::toString, 15);
      Files.delete(hold);
      Thread.sleep(500L);
      SwingUtilities.invokeAndWait(() -> {});
      assertFalse(Lizzie.frame.isPlayingAgainstLeelaz);
      assertFalse(Lizzie.frame.isHumanGameStartPending());
      assertTrue(Lizzie.frame.allowPlaceStone);
      assertEquals(0, game.timesAsked("A"));
      if (event.equals("is stopped")) game.awaitEverywhere("{D4=B, Q16=B}");
    }
  }

  /** Nobody answers, or not with stones, so the user gets the board back. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, ends, false", "Gnugo, ends, false", "Gnugo, knows no handicap, false",
    "KataGo, ends, true", "Gnugo, ends, true", "Gnugo, knows no handicap, true"
  })
  void aHandicapGameEndsWithoutItsStones(
      String program, String engine, boolean pair, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, pair ? "B" : null)) {
      if (engine.equals("ends")) {
        Files.writeString(GameGtpFixture.handicap(game.directory, "A"), "exit");
      } else {
        Files.write(
            GameGtpFixture.commands(game.directory, "A"), GameGtpFixture.BASIC_COMMANDS);
      }
      game.startsAgain(2);
      awaitCondition(() -> !Lizzie.frame.isPlayingAgainstLeelaz, game::toString, 15);
      SwingUtilities.invokeAndWait(() -> {});
      assertTrue(Lizzie.frame.allowPlaceStone);
      assertEquals(
          engine.equals("ends") ? List.of("") : List.of("unknown command"),
          ((PairGameFrame) Lizzie.frame).withoutHandicapStones);
      assertEquals("{}", PairGame.shown());
      assertEquals(0, game.timesAsked("A"));
      if (engine.equals("ends")) return;
      game.userPlays(4, 4);
      game.awaitEverywhere("{E15=B}");
    }
  }

  /** The engine sets up its stones all the same, and only then can it be told of the board. */
  @ParameterizedTest
  @CsvSource({"KataGo, false", "KataGo, true", "Gnugo, false", "Gnugo, true", "Golaxy, false"})
  void anEngineWhoseHandicapStonesAreOfNoUseGetsTheBoardAgain(
      String program, boolean pair, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, pair ? "B" : null)) {
      Path hold = GameGtpFixture.hold(game.directory, "A");
      Files.writeString(hold, "fixed_handicap place_free_handicap");
      game.startsAgain(2);
      awaitCondition(() -> Lizzie.leelaz.handicapRequest != null, game::toString, 15);
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.isPlayingAgainstLeelaz = false);
      awaitCondition(() -> !Lizzie.frame.isHumanGameStartPending(), game::toString, 15);
      game.userPlays(4, 4);
      Files.delete(hold);
      game.awaitEverywhere("{E15=B}");
      assertFalse(Lizzie.leelaz.holdsUnusedMove);
    }
  }

  /**
   * The switch may send the primary a board without the stones. It sends another one with them, but
   * may fail if the game sends the secondary its stones while the switch is still at work.
   */
  @ParameterizedTest
  @CsvSource({
    "KataGo, false", "Gnugo, false", "Golaxy, false",
    "KataGo, true", "Gnugo, true", "Golaxy, true"
  })
  void aSecondaryMayComeWhileAHandicapGameWaitsForItsStones(
      String program, boolean stonesFirst, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      Path hold = GameGtpFixture.hold(game.directory, "A");
      Files.writeString(hold, "fixed_handicap place_free_handicap");
      game.startsAgain(2);
      awaitCondition(() -> Lizzie.leelaz.handicapRequest != null, game::toString, 15);
      game.awaitRestoreBehindTheRequest(
          Lizzie.leelaz, () -> game.pair.manager.switchEngine(1, false));
      Thread.sleep(300L);
      if (stonesFirst) {
        awaitCondition(() -> EngineManager.secondaryInUse() != null, game::toString, 15);
        Path secondHold = GameGtpFixture.hold(game.directory, "B");
        Files.writeString(secondHold, "loadsgf play");
        // The primary names the stones, but does not confirm the board of the switch yet.
        Path next = Files.writeString(game.directory.resolve("A.next"), "clear_board");
        Files.move(next, hold, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        awaitCondition(() -> PairGame.shown().equals("{D4=B, Q16=B}"), game::toString, 15);
        Thread.sleep(300L);
        SwingUtilities.invokeAndWait(() -> {});
        assertFalse(Lizzie.leelaz.awaitsMissedMoves(), "the secondary gets a second restore");
        Files.delete(secondHold);
      }
      Files.delete(hold);
      game.awaitAsked("A", 1);
      game.replies("A", "C3");
      // It is asked as well if it has come by then, which may be a moment after the primary.
      game.replies("B", "C3");
      awaitPhase(game, false, EngineManager.EngineSwitchUiPhase.ACTIVE);
      game.awaitEverywhere("{C3=W, D4=B, Q16=B}");
    }
  }

  /** Both send the whole board. Neither of the two may count as a failure of the engine. */
  @ParameterizedTest
  @CsvSource({
    "a record, before the reply, KataGo", "a record, after the reply, KataGo",
    "a record, before the reply, Gnugo", "a record, after the reply, Gnugo",
    "the same board, after the reply, KataGo", "the same board, after the reply, Gnugo"
  })
  void anotherRestoreAndTheOneForTheReplyBothEnd(
      String other, String when, String program, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      boolean record = other.equals("a record");
      if (!record) game.userPlays(4, 4);
      Leelaz engine = Lizzie.leelaz;
      Path hold = Files.createFile(GameGtpFixture.hold(game.directory, "A"));
      if (when.equals("after the reply")) {
        game.replies("A", "R4");
        awaitCondition(() -> isBeingRestored(engine));
        Thread.sleep(200L);
      }
      SwingUtilities.invokeAndWait(
          () -> {
            if (record) {
              Lizzie.frame.isPlayingAgainstLeelaz = false;
              Lizzie.config.loadSgfLast = true;
              assertTrue(
                  featurecat.lizzie.rules.SGFParser.loadFromString(
                      "(;SZ[19]KM[7.5];B[jj];W[ki])"));
            } else {
              Lizzie.board.resendMoveToEngine(engine, false);
            }
          });
      Thread.sleep(300L);
      if (when.equals("before the reply")) game.replies("A", "R4");
      Thread.sleep(500L);
      Files.delete(hold);
      if (record) game.awaitEverywhere("{K10=B, L11=W}");
      else {
        game.awaitAsked("A", 3);
        game.replies("A", "S5");
        game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
        assertEquals(3, game.timesAsked("A"));
      }
      awaitCondition(() -> !isBeingRestored(engine) && !engine.holdsUnusedMove);
      if (record) awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending());
      assertTrue(engine.isLoaded());
      assertEquals(0, ((PairGameFrame) Lizzie.frame).restoreFailures);
    }
  }

  /** It got the board as the secondary, so nothing is left to undo when it is in front again. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void anEngineThatGotTheBoardBehindAnotherHasNoUnusedMove(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      Leelaz engine = Lizzie.leelaz;
      Lizzie.config.fastChange = true;
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      game.pair.choose("C", true);
      game.replies("A", "R4");
      awaitCondition(() -> engine.holdsUnusedMove);
      game.pair.choose("A", false);
      game.awaitEverywhere("{C17=B, D16=B, Q16=W}");
      assertSame(engine, Lizzie.leelaz2);
      assertFalse(engine.holdsUnusedMove);
    }
  }

  /** The game has brought its own board to its engines. */
  @Test
  void anUnusedMoveIsLeftToTheEngineGameThatHasBegun(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    java.lang.reflect.Field active =
        EngineManager.class.getDeclaredField("activeEngineGameTransaction");
    active.setAccessible(true);
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      Leelaz engine = Lizzie.leelaz;
      // Its reader ends the start, and forgets an unused move, after it has let go of the engine.
      // It takes the next reply only when it is done with that.
      CountDownLatch started = new CountDownLatch(1);
      engine.afterItsReplies(() -> true, started::countDown);
      assertTrue(started.await(5, TimeUnit.SECONDS));
      int before = game.told("A", "").size();
      active.set(null, allocate(EngineManager.EngineGameOwnerTransaction.class));
      try {
        engine.holdsUnusedMove = true;
        AwaitedEngineMove.sendTheBoardAgain(engine);
        SwingUtilities.invokeAndWait(() -> {});
        Thread.sleep(500L);
        assertEquals(before, game.told("A", "").size());
      } finally {
        active.set(null, null);
      }
      AwaitedEngineMove.sendTheBoardAgain(engine);
      awaitCondition(() -> !engine.holdsUnusedMove);
      assertTrue(game.told("A", "").size() > before);
    }
  }

  /** An engine that gives up plays nothing, and no longer thinks. */
  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Sayuri", "Gnugo"})
  void anEngineThatResignedIsAskedInTheNextGame(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      setLeelazField(Lizzie.leelaz, "msg", allocate(VisibleMessage.class));
      game.replies("A", "resign");
      awaitCondition(() -> !Lizzie.leelaz.isThinking);
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.isPlayingAgainstLeelaz = false;
            Lizzie.board.clear(false);
            Lizzie.frame.playerIsBlack = false;
            Lizzie.frame.isPlayingAgainstLeelaz = true;
            Lizzie.leelaz.genmove("B");
          });
      game.awaitAsked("A", 3);
      game.replies("A", "C3");
      game.awaitEverywhere("{C3=B}");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"KataGo", "Gnugo"})
  void aPassThatIsOfNoUseIsUndone(
      String program, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, program, null)) {
      playUntilTheEngineThinks(game);
      takeBack(1);
      game.userPlays(4, 4);
      game.replies("A", "pass");
      game.awaitAsked("A", 3);
      assertEquals("{C17=B, E15=B, Q16=W}", game.known(Lizzie.leelaz));
      game.replies("A", "S5");
      game.awaitEverywhere("{C17=B, E15=B, Q16=W, S5=W}");
    }
  }

  /** A refusal is no reason to ask again. Only the end of another restore is. */
  @ParameterizedTest
  @ValueSource(strings = {"the engine", "the program"})
  void aRequestThatIsRefusedAfterTheRestoreIsNotRepeated(
      String refuses, @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      boolean byEngine = refuses.equals("the engine");
      OrderedStartLeelaz next = game.created.get("C");
      Path refusal = GameGtpFixture.refusal(game.directory, "C");
      if (byEngine) Files.createFile(refusal);
      else next.refusesMoves = true;
      game.change(() -> game.pair.manager.switchEngine(2, true));
      awaitCondition(() -> next.movesRequested.get() == 1);
      game.pair.awaitPrimary("C");
      Thread.sleep(500L);
      assertEquals(1, next.movesRequested.get());
      assertEquals(byEngine ? 1 : 0, game.timesAsked("C"));
      assertEquals("{C17=B}", PairGame.shown());

      Files.deleteIfExists(refusal);
      next.refusesMoves = false;
      game.pair.choose("B", false);
      game.awaitAsked("B", 1);
      game.replies("C", "Q17");
      game.replies("B", "Q17");
      game.awaitEverywhere("{C17=B, Q17=W}");
      assertEquals(2, next.movesRequested.get());
    }
  }

  /** One move costs its share of the clock once, whichever engine makes it in the end. */
  @ParameterizedTest
  @CsvSource({
    "time_settings 0 30 5, W 30 4, W 30 3",
    "kata-time_settings fischer 60 5, W 65.00 0, W 70.00 0"
  })
  void theNextPrimaryGetsTheTimeThatTheMoveBeganWith(
      String clock, String first, String second, @org.junit.jupiter.api.io.TempDir Path root)
      throws Exception {
    try (PairGame game = new PairGame(root, "KataGo", null)) {
      featurecat.lizzie.rules.EngineCountDown countDown =
          new featurecat.lizzie.rules.EngineCountDown();
      assertTrue(countDown.setEngineCountDown(clock, Lizzie.leelaz));
      countDown.initialize(false);
      game.pair.manager.playingAgainstHumanEngineCountDown = countDown;
      game.userPlays(2, 2);
      game.awaitAsked("A", 1);
      assertEquals(List.of("time_left " + first), game.told("A", "time_left"));
      for (int tick = 0; tick < 300; tick++) countDown.countDownCentiseconds();

      game.change(() -> game.pair.manager.switchEngine(2, true));
      game.awaitAsked("C", 1);
      assertEquals(List.of("time_left " + first), game.told("C", "time_left"));
      game.replies("C", "Q16");
      game.awaitEverywhere("{C17=B, Q16=W}");
      game.userPlays(3, 3);
      game.awaitAsked("C", 2);
      assertEquals(
          List.of("time_left " + first, "time_left " + second), game.told("C", "time_left"));
      game.replies("C", "R4");
      game.awaitEverywhere("{C17=B, D16=B, Q16=W, R4=W}");
    }
  }

  /** The start tells of READY after its release, still by its number in the list it keeps. */
  @Test
  void aStartKeepsItsListUntilWhatFollowsItsReleaseIsDone() throws Exception {
    Leelaz engine = new Leelaz("");
    List<String> order = new ArrayList<>();
    Leelaz.LifecycleCompletionClaim claim = engine.tryBeginLifecycleCompletion(new Object(), null);
    claim.runAfterSettlement(() -> order.add("list given up"));
    claim.runAfterEndpointRelease(() -> order.add("ready"));
    claim.abandonBeforeFence();
    assertEquals(List.of("ready", "list given up"), order);
  }

  /** B did not start, and A is being brought back, when a list is saved. */
  @Test
  void aListSavedWhileThePreviousEngineIsBroughtBackIsInstalledAfterIt(
      @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    BlockingRollbackRecoveryLeelaz engine = new BlockingRollbackRecoveryLeelaz();
    TrustedUpdateEngineManager manager = new TrustedUpdateEngineManager(List.of(engine));
    try {
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.extraMode = ExtraMode.Normal;
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject().put("engine-settings-list", new JSONArray());
      Lizzie.config.config = new JSONObject();
      ExactSnapshotRestoreProtocolFixture.install(
          engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      Lizzie.board = preparedRestoreBoard();
      Lizzie.frame = null;
      LizzieFrame.menu = null;
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(null);
      EngineManager.isEmpty = true;
      EngineManager.currentEngineNo = -1;
      engine.started = true;
      engine.isLoaded = true;
      engine.isCheckingName = false;
      Object recovery = installSyntheticFailedRollbackRecovery(manager, engine, Lizzie.board);
      SwingUtilities.invokeAndWait(() -> invokeFailedRollbackRecoveryDispatch(manager, recovery));
      awaitLatch(engine.reservationEntered);

      EngineData other = new EngineData();
      other.id = other.name = "other";
      other.commands = "run-other";
      EngineData kept = new EngineData();
      kept.id = "previous";
      kept.name = "previous";
      kept.commands = "run-previous";
      SwingUtilities.invokeAndWait(
          () -> {
            Utils.saveEngineSettings(new ArrayList<>(List.of(other, kept)));
            runEntry(engine, "previous");
          });
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(List.of(engine), manager.engineList);
      engine.allowReservation.countDown();

      awaitCondition(() -> manager.engineList.size() == 2);
      assertSame(engine, manager.engineList.get(1));
      assertSame(engine, Lizzie.leelaz);
      assertFalse(EngineManager.isEmpty);
      assertEquals(1, EngineManager.currentEngineNo);
      assertNull(activeFailedRollbackRecovery(manager));
    } finally {
      engine.allowReservation.countDown();
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  /** Makes {@code engine} the one that was started from this saved entry. */
  private static void runEntry(Leelaz engine, String id) {
    for (EngineData saved : Utils.getEngineData()) {
      if (!saved.id.equals(id)) continue;
      engine.savedEntryId = saved.id;
      engine.oriEngineCommand = saved.commands;
      engine.oriWidth = saved.width;
      engine.oriHeight = saved.height;
      engine.ip = saved.ip;
      engine.port = saved.port;
      engine.userName = saved.userName;
    }
  }

  private static void awaitCondition(java.util.function.BooleanSupplier condition)
      throws InterruptedException {
    awaitCondition(
        condition,
        () ->
            "timed out with "
                + Lizzie.engineManager.engineList.stream().map(e -> e.oriEnginename).toList()
                + ", number "
                + EngineManager.currentEngineNo
                + ", busy "
                + (Lizzie.leelaz != null && Lizzie.leelaz.hasExclusiveGtpWorkInProgress()));
  }

  private static void awaitCondition(
      java.util.function.BooleanSupplier condition, java.util.function.Supplier<String> failure)
      throws InterruptedException {
    awaitCondition(condition, failure, 5);
  }

  private static void awaitCondition(
      java.util.function.BooleanSupplier condition,
      java.util.function.Supplier<String> failure,
      long seconds)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    // Not looked at again once it was met, as it need not last.
    boolean met = condition.getAsBoolean();
    while (!met && System.nanoTime() < deadline) {
      Thread.sleep(5L);
      met = condition.getAsBoolean();
    }
    assertTrue(met, failure);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void removingThePrimarysEntryInSetupModeIsAppliedOnceTheModeEnds(boolean byAnotherGame)
      throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try {
      state.install();
      LizzieFrame.boardRenderer = new BoardRenderer(false);
      List<Leelaz> running = new ArrayList<>(List.of(state.previousForegroundEngine));
      state.manager.engineList = running;
      Lizzie.config
          .leelazConfig
          .getJSONArray("engine-settings-list")
          .getJSONObject(0)
          .put("name", "next");
      // The mode was entered while this engine was still starting.
      state.board.setSetupMode(true);
      state.manager.refreshEngineCatalog();
      assertSame(running, state.manager.engineList, "setup mode starts no engine");

      if (byAnotherGame) {
        state.board.setHistory(historyWithStone(3, 3, 6.5));
      } else {
        state.board.setSetupMode(false);
      }
      SwingUtilities.invokeAndWait(() -> {});

      assertEquals("next", state.manager.engineList.get(0).oriEnginename);
      state.releaseStartup();
      state.releaseBoardFence();
      awaitEngineStartupReady();
      assertSame(state.manager.engineList.get(0), Lizzie.leelaz, "engines can be selected again");
    } finally {
      state.restore();
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void updateEnginesEndsTheRestartOfAnEngineItReplaces() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    try {
      state.install();
      Leelaz replaced = new Leelaz("replaced");
      state.manager.engineList = new ArrayList<>(List.of(replaced));
      Leelaz.AutomaticRestartAttempt attempt = replaced.beginAutomaticEngineRestartAttempt();
      assertNotNull(attempt);

      state.manager.updateEngines();

      assertFalse(attempt.isPending(), "it would start an engine that no list has");
      assertNull(replaced.beginAutomaticEngineRestartAttempt());
      state.releaseStartup();
      state.releaseBoardFence();
      awaitEngineStartupReady();
    } finally {
      state.restore();
    }
  }

  @Test
  void updateEnginesSameSizeFreezesExactRestoreBeforeReplacementStarts() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    try {
      state.install();
      state.previousForegroundEngine.onForceQuit =
          () -> {
            BoardHistoryList history = state.board.getHistory();
            history.getStart().getData().stones[Board.getIndex(3, 3)] = Stone.EMPTY;
            history.getGameInfo().setKomiNoMenu(7.5);
            history.add(moveNode(0, 1, Stone.BLACK, false, 2));
          };
      state.manager.updateEngines();
      Leelaz preparedTarget = state.manager.engineList.get(0);
      Leelaz.EngineModeReservation competingReservation =
          preparedTarget.beginEngineModeReservation();
      if (competingReservation != null) {
        competingReservation.close();
      }
      assertNull(competingReservation);
      assertTrue(state.previousForegroundEngine.hasExclusiveGtpWorkInProgress());
      state.releaseStartup();

      String commands = waitForLog(state.commandLog, "play W Q4", 2000L);
      assertEquals(1, countCommands(commands, "loadsgf "));
      assertTrue(commands.contains("AB[dd]"));
      assertTrue(commands.contains("KM[6.5]"));
      assertTrue(commands.contains("play W Q4"));
      assertFalse(commands.contains("play B A18"));
      assertEquals(19, Board.boardWidth);
      assertEquals(19, Board.boardHeight);
      awaitLifecycleTransitionReleased(preparedTarget);
      assertFalse(preparedTarget.hasExclusiveGtpLifecycleTransitionForTest());
      assertNull(preparedTarget.beginEngineModeReservation());
      assertEquals(
          Leelaz.ExclusiveGtpLeaseAvailability.ENGINE_LIFECYCLE,
          preparedTarget.previewForegroundAnalysisLeaseAvailability());
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      state.releaseBoardFence();
      awaitEngineStartupReady();
      Leelaz.EngineModeReservation afterFence = preparedTarget.beginEngineModeReservation();
      assertNotNull(afterFence);
      afterFence.close();
      assertFalse(state.previousForegroundEngine.hasExclusiveGtpWorkInProgress());
    } finally {
      state.restore();
    }
  }

  @Test
  void updateEnginesClaimErrorClosesCapturedLifecycleAndPreservesCleanupFailure()
      throws Exception {
    AssertionError claimFailure = new AssertionError("controlled update claim failure");
    AssertionError cleanupFailure = new AssertionError("controlled update cleanup failure");
    UpdateClaimErrorLeelaz replacement =
        new UpdateClaimErrorLeelaz(claimFailure, cleanupFailure);
    try (UpdateFailureState state = new UpdateFailureState(replacement, null)) {
      state.install();

      AssertionError thrown =
          assertThrows(AssertionError.class, state.manager::updateEngines);

      assertSame(claimFailure, thrown);
      assertEquals(1, thrown.getSuppressed().length);
      assertSame(cleanupFailure, thrown.getSuppressed()[0]);
      assertFalse(EngineManager.isUpdating);
      assertLifecycleAvailable(state.previousForegroundEngine);
      assertLifecycleAvailable(replacement);
    }
  }

  @Test
  void updateEnginesCreationIOExceptionAlwaysClearsUpdatingState() throws Exception {
    IOException creationFailure = new IOException("controlled update creation failure");
    UpdateFailureLeelaz replacement = new UpdateFailureLeelaz();
    try (UpdateFailureState state =
        new UpdateFailureState(replacement, null, creationFailure)) {
      state.install();

      IOException thrown = assertThrows(IOException.class, state.manager::updateEngines);

      assertSame(creationFailure, thrown);
      assertEquals(1, state.manager.createAttemptCount);
      assertFalse(EngineManager.isUpdating);
      assertLifecycleAvailable(state.previousForegroundEngine);
      assertLifecycleAvailable(replacement);
    }
  }

  @Test
  void updateEnginesCreationErrorAlwaysClearsUpdatingState() throws Exception {
    AssertionError creationFailure = new AssertionError("controlled update creation error");
    UpdateFailureLeelaz replacement = new UpdateFailureLeelaz();
    try (UpdateFailureState state =
        new UpdateFailureState(replacement, null, creationFailure)) {
      state.install();

      AssertionError thrown =
          assertThrows(AssertionError.class, state.manager::updateEngines);

      assertSame(creationFailure, thrown);
      assertEquals(1, state.manager.createAttemptCount);
      assertFalse(EngineManager.isUpdating);
      assertLifecycleAvailable(state.previousForegroundEngine);
      assertLifecycleAvailable(replacement);
    }
  }

  @Test
  void updateEnginesDoesNotSuppressCleanupFailureOntoItself() throws Exception {
    AssertionError sharedFailure = new AssertionError("shared update claim and cleanup failure");
    UpdateClaimErrorLeelaz replacement =
        new UpdateClaimErrorLeelaz(sharedFailure, sharedFailure);
    try (UpdateFailureState state = new UpdateFailureState(replacement, null)) {
      state.install();

      AssertionError thrown =
          assertThrows(AssertionError.class, state.manager::updateEngines);

      assertSame(sharedFailure, thrown);
      assertEquals(0, thrown.getSuppressed().length);
      assertFalse(EngineManager.isUpdating);
      assertLifecycleAvailable(state.previousForegroundEngine);
      assertLifecycleAvailable(replacement);
    }
  }

  @Test
  void updateEnginesLeaseConflictPreservesCleanupFailureAndClearsUpdatingState()
      throws Exception {
    AssertionError cleanupFailure = new AssertionError("controlled lease cleanup failure");
    UpdateLeaseConflictLeelaz replacement = new UpdateLeaseConflictLeelaz(cleanupFailure);
    try (UpdateFailureState state = new UpdateFailureState(replacement, null)) {
      state.install();

      IllegalStateException thrown =
          assertThrows(IllegalStateException.class, state.manager::updateEngines);

      assertEquals(1, thrown.getSuppressed().length);
      assertSame(cleanupFailure, thrown.getSuppressed()[0]);
      assertFalse(EngineManager.isUpdating);
      assertLifecycleAvailable(state.previousForegroundEngine);
      assertLifecycleAvailable(replacement);
    }
  }

  @Test
  void updateEnginesReplacementThreadStartErrorRetainsCleanupOwnershipUntilStartSucceeds()
      throws Exception {
    AssertionError startFailure = new AssertionError("controlled replacement start failure");
    UpdateFailureLeelaz replacement = new UpdateFailureLeelaz();
    try (UpdateFailureState state = new UpdateFailureState(replacement, startFailure)) {
      state.install();

      AssertionError thrown =
          assertThrows(AssertionError.class, state.manager::updateEngines);

      assertSame(startFailure, thrown);
      assertEquals(0, replacement.startCount);
      assertFalse(EngineManager.isUpdating);
      assertLifecycleAvailable(state.previousForegroundEngine);
      assertLifecycleAvailable(replacement);
      Leelaz.LifecycleCompletionClaim freshClaim =
          replacement.tryBeginLifecycleCompletion(new Object(), null);
      assertNotNull(freshClaim, "the failed Thread.start must release the completion claim");
      freshClaim.abandonBeforeFence();
    }
  }

  @Test
  void updateEnginesConvergesToNavigatedBoardWhileReplacementReadinessDelayed() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    try {
      state.install();
      state.manager.updateEngines();
      Leelaz replacement = state.manager.engineList.get(0);
      // Production Board navigation remains available while the replacement readiness is gated.
      assertTrue(state.board.previousMove(false));
      state.releaseStartup();

      String commands = waitForCommandCount(state.commandLog, "loadsgf ", 2, 2000L);
      assertTrue(state.board.nextMove(false));
      state.releaseCatchUp();
      commands = waitForCommandCount(state.commandLog, "loadsgf ", 3, 2000L);
      assertEquals(3, countCommands(commands, "loadsgf "));
      assertEquals(1, state.board.getHistory().getData().moveNumber);
      assertEquals(Stone.WHITE, state.board.getHistory().getData().lastMoveColor);
      awaitLifecycleTransitionReleased(replacement);
      assertFalse(replacement.hasExclusiveGtpLifecycleTransitionForTest());
      assertNull(replacement.beginEngineModeReservation());
      assertEquals(
          Leelaz.ExclusiveGtpLeaseAvailability.ENGINE_LIFECYCLE,
          replacement.previewForegroundAnalysisLeaseAvailability());
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      state.releaseBoardFence();
      awaitEngineStartupReady();
      Leelaz.EngineModeReservation afterFence = replacement.beginEngineModeReservation();
      assertNotNull(afterFence);
      afterFence.close();
      assertFalse(state.previousForegroundEngine.hasExclusiveGtpWorkInProgress());
    } finally {
      state.restore();
    }
  }

  @Test
  void updateReadyObserversRunOnlyAfterLifecycleCompletionEndpointsRelease() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    AtomicReference<Boolean> lifecycleAvailableAtReady = new AtomicReference<>();
    AtomicReference<Leelaz> replacementRef = new AtomicReference<>();
    Consumer<EngineStartupStatus.Snapshot> listener =
        snapshot -> {
          if (snapshot.state != EngineStartupStatus.State.READY || !snapshot.isCurrent()) {
            return;
          }
          Leelaz replacement = replacementRef.get();
          Leelaz.EngineModeReservation reservation =
              replacement == null ? null : replacement.beginEngineModeReservation();
          lifecycleAvailableAtReady.set(reservation != null);
          if (reservation != null) {
            reservation.close();
          }
        };
    try {
      state.install();
      state.manager.updateEngines();
      Leelaz replacement = state.manager.engineList.get(0);
      assertSame(replacement, Lizzie.leelaz);
      assertEquals(0, EngineManager.currentEngineNo);
      assertFalse(
          EngineManager.isEmpty,
          "installing the update replacement must retire the no-engine selection atomically");
      replacementRef.set(replacement);
      Lizzie.engineStartupStatus.addListener(listener);
      state.releaseStartup();
      waitForLog(state.commandLog, "loadsgf ", 10_000L);
      awaitLifecycleTransitionReleased(replacement);
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      state.releaseBoardFence();
      awaitCondition(() -> lifecycleAvailableAtReady.get() != null);

      assertTrue(
          lifecycleAvailableAtReady.get(),
          "READY listeners must observe the old lifecycle completion claim already released");
    } finally {
      Lizzie.engineStartupStatus.removeListener(listener);
      state.restore();
    }
  }

  @Test
  void updateEnginesRestoreFailureLeavesReplacementUnavailableAndReleasesReservation()
      throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    try {
      state.install();
      state.failLoadSgf();
      state.manager.updateEngines();
      Leelaz replacement = state.manager.engineList.get(0);
      state.releaseStartup();

      waitForLog(state.commandLog, "loadsgf ", 2000L);
      awaitEngineUnavailable(replacement);
      awaitReservationReleased(replacement);
      assertFalse(replacement.isLoaded());
      assertFalse(replacement.hasUnrestoredReadBoardGmaState());
      assertEquals(1, countCommands(Files.readString(state.commandLog), "loadsgf "));
      Leelaz.EngineModeReservation recovery = replacement.beginEngineModeReservation();
      assertNotNull(recovery);
      recovery.close();
    } finally {
      state.restore();
    }
  }

  @Test
  void updateEnginesFinalFenceFailureQuarantinesReplacementAndReleasesCompletionGate()
      throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    try {
      state.install();
      state.failFence();
      state.manager.updateEngines();
      Leelaz replacement = state.manager.engineList.get(0);
      state.releaseStartup();

      waitForCommandCount(state.commandLog, "name", 2, 2000L);
      awaitLifecycleTransitionReleased(replacement);
      assertFalse(replacement.hasExclusiveGtpLifecycleTransitionForTest());
      assertNull(replacement.beginEngineModeReservation());
      state.releaseBoardFence();
      awaitEngineUnavailable(replacement);
      assertFalse(replacement.isLoaded());
      assertFalse(replacement.hasUnrestoredReadBoardGmaState());
      assertFalse(
          Lizzie.engineStartupStatus.snapshot().state == EngineStartupStatus.State.READY);
      Leelaz.EngineModeReservation recovery = replacement.beginEngineModeReservation();
      assertNotNull(recovery);
      recovery.close();
    } finally {
      state.restore();
    }
  }

  @Test
  void updateEnginesDoesNotRestoreAnEmptyBoardAtTheSizeItIsAboutToLose()
      throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(13, 19);
    try {
      state.install();
      // White to play would need an exact restore if this board kept its size.
      BoardData whiteToPlay = BoardData.empty(19, 19);
      whiteToPlay.blackToPlay = false;
      state.board.setHistory(new BoardHistoryList(whiteToPlay));
      assertTrue(state.board.getHistory().getStart().requiresEngineSnapshot());
      state.manager.updateEngines();
      Leelaz replacement = state.manager.engineList.get(0);
      state.releaseStartup();

      waitForLog(state.commandLog, "list_commands", 2000L);
      awaitLifecycleTransitionReleased(replacement);
      state.releaseBoardFence();
      awaitEngineStartupReady();
      assertEquals(0, countCommands(Files.readString(state.commandLog), "loadsgf "));
      assertEquals(1, state.board.clearCount);
      // The frozen root replay converges through one catch-up root replay of the cleared board.
      assertEquals(2, state.board.rootRestoreCount);
      assertEquals(0, state.board.rootMoves.size());
      assertEquals(0, state.board.getHistory().getData().moveNumber);
      assertTrue(
          java.util.Arrays.stream(state.board.getHistory().getData().stones)
              .allMatch(stone -> stone == Stone.EMPTY));
      assertEquals(13, Board.boardWidth);
      assertEquals(19, Board.boardHeight);
    } finally {
      state.restore();
    }
  }
  @Test
  void updateEnginesConvergesBothReplacementEnginesBeforeReady() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19, true);
    try {
      state.install();
      state.manager.updateEngines();
      Leelaz replacement = state.manager.engineList.get(0);
      Leelaz mirror = state.manager.engineList.get(1);
      // Navigate while both replacement engines' readiness is gated.
      assertTrue(state.board.previousMove(false));
      state.releaseStartup();
      state.releaseBoardFence();

      // The frozen round (2 loadsgf commands, one per captured engine) restores the
      // pre-navigation frame. Keep the later catch-up responses gated, but do not make
      // cross-process command dispatch depend on which engine reaches its final fence first.
      // The frame recheck then starts a catch-up round whose loadsgf responses remain gated.
      waitForCommandCount(state.commandLog, "loadsgf ", 4, 10_000L);
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      assertNull(replacement.beginEngineModeReservation());
      assertNull(mirror.beginEngineModeReservation());
      // Navigate again while both engines are blocked in the catch-up round.
      assertTrue(state.board.nextMove(false));
      state.releaseCatchUp();
      waitForCommandCount(state.commandLog, "loadsgf ", 6, 10_000L);
      assertEquals(1, state.board.getHistory().getData().moveNumber);
      assertEquals(Stone.WHITE, state.board.getHistory().getData().lastMoveColor);

      // Both captured replacement engines converge to the final Board position before Ready/fence
      // completion: every round restores the static root, and later catch-up rounds replay the
      // Board's final white tail to both engines.
      waitForCommandCount(state.commandLog, "name", 4, 10_000L);
      String commands = Files.readString(state.commandLog);
      assertEquals(6, countCommands(commands, "loadsgf "));
      List<String> restores = sgfLines(commands);
      assertEquals(6, restores.size());
      assertTrue(restores.get(0).contains("AB[dd]"), "target frozen round must restore the root");
      assertTrue(restores.get(1).contains("AB[dd]"), "mirror frozen round must restore the root");
      assertTrue(
          restores.stream().allMatch(sgf -> sgf.contains("KM[6.5]")),
          "navigation must preserve the Board's captured komi on every replacement route");
      assertEquals(4, countCommands(commands, "play W Q4"));

      awaitLifecycleTransitionReleased(replacement);
      awaitLifecycleTransitionReleased(mirror);
      assertFalse(replacement.hasExclusiveGtpLifecycleTransitionForTest());
      assertFalse(mirror.hasExclusiveGtpLifecycleTransitionForTest());
      awaitEngineStartupReady();
      assertTrue(replacement.isLoaded());
      assertTrue(mirror.isLoaded());
      Leelaz.EngineModeReservation targetAfterFence = replacement.beginEngineModeReservation();
      assertNotNull(targetAfterFence);
      targetAfterFence.close();
      Leelaz.EngineModeReservation mirrorAfterFence = mirror.beginEngineModeReservation();
      assertNotNull(mirrorAfterFence);
      mirrorAfterFence.close();
    } finally {
      state.restore();
    }
  }

  @Test
  void updateEnginesMirrorStartIOExceptionRetiresStartedTargetAndFailsClosed() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19, true, true);
    boolean previousFirstLaunchSession = forceFirstLaunchSession(true);
    try {
      state.install();
      state.manager.updateEngines();
      Leelaz replacement = state.manager.engineList.get(0);
      Leelaz mirror = state.manager.engineList.get(1);

      // The target started its fake engine process before the frozen mirror's startEngine threw
      // IOException; the replacement must retire every endpoint that actually started.
      awaitEngineUnavailable(replacement);
      awaitEngineUnavailable(mirror);
      assertFalse(replacement.isLoaded());
      assertFalse(mirror.isLoaded());
      assertFalse(replacement.isStarted(), "the started target must be retired, not leaked");
      assertFalse(mirror.isStarted());
      assertFalse(replacement.hasExclusiveGtpWorkInProgress());
      assertFalse(mirror.hasExclusiveGtpWorkInProgress());
      awaitLifecycleTransitionReleased(replacement);
      awaitLifecycleTransitionReleased(mirror);
      assertFalse(replacement.hasExclusiveGtpLifecycleTransitionForTest());
      assertFalse(mirror.hasExclusiveGtpLifecycleTransitionForTest());
      assertFalse(replacement.hasUnrestoredReadBoardGmaState());
      assertFalse(mirror.hasUnrestoredReadBoardGmaState());
      // The existing synchronization failure path keeps the replacement out of Ready/ponder.
      assertFalse(
          Lizzie.engineStartupStatus.snapshot().state == EngineStartupStatus.State.READY);
      // Lifecycle/completion ownership is released for a fresh admission.
      Leelaz.EngineModeReservation targetRecovery = replacement.beginEngineModeReservation();
      assertNotNull(targetRecovery);
      targetRecovery.close();
      Leelaz.EngineModeReservation mirrorRecovery = mirror.beginEngineModeReservation();
      assertNotNull(mirrorRecovery);
      mirrorRecovery.close();
    } finally {
      state.restore();
      forceFirstLaunchSession(previousFirstLaunchSession);
    }
  }

  @Test
  void updateEnginesSchedulingFailureKeepsPrimaryWhenLifecycleCloseAlsoFails() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19, false, false, true);
    Thread.UncaughtExceptionHandler previousHandler =
        Thread.getDefaultUncaughtExceptionHandler();
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    CountDownLatch escapedFailure = new CountDownLatch(1);
    try {
      Thread.setDefaultUncaughtExceptionHandler(
          (thread, failure) -> {
            if (failure == state.schedulerManager.schedulingFailure
                || failure == state.schedulerManager.lifecycleCloseFailure) {
              if (escaped.compareAndSet(null, failure)) {
                escapedFailure.countDown();
              }
            }
          });
      state.install();
      state.manager.updateEngines();

      assertTrue(
          escapedFailure.await(10, TimeUnit.SECONDS),
          "controlled scheduling failure should escape the replacement worker");
      Throwable failure = escaped.get();
      assertSame(state.schedulerManager.schedulingFailure, failure);
      assertTrue(
          java.util.Arrays.stream(failure.getSuppressed())
              .anyMatch(suppressed -> suppressed == state.schedulerManager.lifecycleCloseFailure),
          () ->
              "lifecycle close failure should be suppressed onto the scheduling failure,"
                  + " suppressed="
                  + java.util.Arrays.toString(failure.getSuppressed()));
      assertEquals(1, state.schedulerManager.lifecycleCloseCount.get());
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previousHandler);
      state.restore();
    }
  }

  @Test
  void updateStartAttemptClosesPublishedFailureWithoutTouchingSameObjectRebind()
      throws Exception {
    PartialPublishedStartLeelaz engine = new PartialPublishedStartLeelaz();
    Leelaz.UpdateEngineStartAttempt attempt = engine.beginUpdateEngineStartAttempt();

    AssertionError failure =
        assertThrows(AssertionError.class, () -> attempt.startEngine(0));
    Object failedIncarnation = attempt.publishedIncarnation();
    assertNotNull(failedIncarnation);

    RecordingTransport replacementTransport = new RecordingTransport(false);
    setLeelazField(engine, "remoteTransport", replacementTransport);
    engine.useRemoteCompute = true;
    engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
    Object replacementIncarnation = engine.currentEngineIncarnation();
    engine.started = true;
    engine.isLoaded = true;

    attempt.failClose(failure);

    assertEquals(1, engine.failedTransport.closeCount.get());
    assertEquals(0, replacementTransport.closeCount.get());
    assertFalse(failedIncarnation == replacementIncarnation);
    assertSame(replacementIncarnation, engine.currentEngineIncarnation());
    assertTrue(engine.started);
    assertTrue(engine.isLoaded);
    engine.forceQuit();
  }

  @Test
  void updateStartAttemptRejectsAStartThatReturnsWithoutPublishingAReader() throws Exception {
    EmptyReturningStartLeelaz engine = new EmptyReturningStartLeelaz();
    Leelaz.UpdateEngineStartAttempt attempt = engine.beginUpdateEngineStartAttempt();

    IOException failure = assertThrows(IOException.class, () -> attempt.startEngine(0));
    assertTrue(failure.getMessage().contains("live reader incarnation"));
    attempt.failClose(failure);

    Leelaz.UpdateEngineStartAttempt retry = engine.beginUpdateEngineStartAttempt();
    retry.failClose(new AssertionError("controlled retry settlement"));
  }

  @Test
  void mirrorAttemptAcquireErrorSettlesTargetWithoutReplacingPrimaryFailure() throws Exception {
    AssertionError cleanupFailure = new AssertionError("controlled target cleanup failure");
    PrestartedAttemptAcquireLeelaz target =
        new PrestartedAttemptAcquireLeelaz(cleanupFailure);
    FailingAttemptAcquireLeelaz mirror = new FailingAttemptAcquireLeelaz();
    Leelaz.UpdateEngineStartAttempt targetAttempt = target.beginUpdateEngineStartAttempt();

    AssertionError thrown =
        assertThrows(
            AssertionError.class,
            () ->
                EngineManager.beginMirrorUpdateEngineStartAttempt(
                    targetAttempt, mirror));

    assertSame(mirror.acquisitionFailure, thrown);
    assertEquals(1, thrown.getSuppressed().length);
    assertSame(cleanupFailure, thrown.getSuppressed()[0]);
    assertEquals(1, target.transport.closeCount.get());

    Leelaz.UpdateEngineStartAttempt retry = target.beginUpdateEngineStartAttempt();
    retry.failClose(new AssertionError("controlled retry settlement"));
  }

  @Test
  void pairedStartCompletionRejectsReboundMirrorWithoutSettlingEitherAttempt()
      throws Exception {
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    PrestartedAttemptAcquireLeelaz mirror = new PrestartedAttemptAcquireLeelaz(null);
    Leelaz.UpdateEngineStartAttempt targetAttempt = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartAttempt mirrorAttempt = mirror.beginUpdateEngineStartAttempt();
    Object failedMirrorIncarnation = mirrorAttempt.publishedIncarnation();
    RecordingTransport replacementTransport = new RecordingTransport(false);
    setLeelazField(mirror, "remoteTransport", replacementTransport);
    mirror.useRemoteCompute = true;
    mirror.installFreshCommandOutputForTest(new ByteArrayOutputStream());
    Object replacementIncarnation = mirror.currentEngineIncarnation();
    mirror.started = true;
    mirror.isLoaded = true;
    AtomicInteger finalizationCount = new AtomicInteger();

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                Leelaz.completeUpdateEngineStartAttempts(
                    targetAttempt, mirrorAttempt, finalizationCount::incrementAndGet));

    assertEquals(0, finalizationCount.get());
    assertFalse(failedMirrorIncarnation == replacementIncarnation);
    mirrorAttempt.failClose(failure);
    targetAttempt.failClose(failure);
    assertEquals(1, target.transport.closeCount.get());
    assertEquals(1, mirror.transport.closeCount.get());
    assertEquals(0, replacementTransport.closeCount.get());
    assertSame(replacementIncarnation, mirror.currentEngineIncarnation());
    assertTrue(mirror.started);
    assertTrue(mirror.isLoaded);

    Leelaz.UpdateEngineStartAttempt targetRetry = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartAttempt mirrorRetry = mirror.beginUpdateEngineStartAttempt();
    targetRetry.failClose(new AssertionError("controlled target retry settlement"));
    mirrorRetry.failClose(new AssertionError("controlled mirror retry settlement"));
    mirror.forceQuit();
  }

  @Test
  void pairedStartCompletionFinalizationErrorLeavesBothAttemptsFailCloseable()
      throws Exception {
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    PrestartedAttemptAcquireLeelaz mirror = new PrestartedAttemptAcquireLeelaz(null);
    Leelaz.UpdateEngineStartAttempt targetAttempt = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartAttempt mirrorAttempt = mirror.beginUpdateEngineStartAttempt();
    AssertionError finalizationFailure =
        new AssertionError("controlled lifecycle close failure");

    AssertionError thrown =
        assertThrows(
            AssertionError.class,
            () ->
                Leelaz.completeUpdateEngineStartAttempts(
                    targetAttempt,
                    mirrorAttempt,
                    () -> {
                      throw finalizationFailure;
                    }));

    assertSame(finalizationFailure, thrown);
    assertEquals(0, target.transport.closeCount.get());
    assertEquals(0, mirror.transport.closeCount.get());
    targetAttempt.failClose(thrown);
    mirrorAttempt.failClose(thrown);
    assertEquals(1, target.transport.closeCount.get());
    assertEquals(1, mirror.transport.closeCount.get());
    Leelaz.UpdateEngineStartAttempt targetRetry = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartAttempt mirrorRetry = mirror.beginUpdateEngineStartAttempt();
    targetRetry.failClose(new AssertionError("controlled target retry settlement"));
    mirrorRetry.failClose(new AssertionError("controlled mirror retry settlement"));
  }

  @Test
  void lifecycleCompletionFailureWithThrowingMessageStillSettlesAttemptsAndReleasesEndpoints()
      throws Exception {
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    PrestartedAttemptAcquireLeelaz mirror = new PrestartedAttemptAcquireLeelaz(null);
    Leelaz.UpdateEngineStartAttempt targetAttempt = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartAttempt mirrorAttempt = mirror.beginUpdateEngineStartAttempt();
    Leelaz.LifecycleCompletionClaim lifecycle =
        target.tryBeginLifecycleCompletion(new Object(), mirror);
    assertNotNull(lifecycle);
    ThrowingMessageError failure = new ThrowingMessageError();
    AtomicReference<String> failureDetail = new AtomicReference<>();
    CountDownLatch endpointsReleased = new CountDownLatch(1);
    lifecycle.runAfterEndpointRelease(endpointsReleased::countDown);

    lifecycle.completeSuccess(
        () -> {
          throw failure;
        },
        detail -> {
          failureDetail.set(detail);
          mirrorAttempt.failClose(failure);
          targetAttempt.failClose(failure);
        });

    assertEquals("lifecycle completion callback failed", failureDetail.get());
    assertTrue(endpointsReleased.await(2, TimeUnit.SECONDS));
    assertEquals(1, target.transport.closeCount.get());
    assertEquals(1, mirror.transport.closeCount.get());
    assertTrue(
        java.util.Arrays.stream(failure.getSuppressed())
            .anyMatch(suppressed -> suppressed == failure.messageFailure));
    Leelaz.LifecycleCompletionClaim retry =
        target.tryBeginLifecycleCompletion(new Object(), mirror);
    assertNotNull(retry);
    assertTrue(retry.abandonBeforeFence());
  }

  @Test
  void concurrentLifecycleCloseFailureRejectsClaimedGroupCompletionAndFailsClosed()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    BlockingLifecycleCloseLeelaz target = new BlockingLifecycleCloseLeelaz();
    PrestartedAttemptAcquireLeelaz mirror = new PrestartedAttemptAcquireLeelaz(null);
    SilentFailureEngineManager manager =
        new SilentFailureEngineManager(List.of(target, mirror));
    SilentSwitchFrame readyFrame = allocate(SilentSwitchFrame.class);
    EngineManager.InitialEngineStartupSynchronization synchronization =
        EngineManager.InitialEngineStartupSynchronization.capturePrepared(
            null, target, mirror, preparedRestoreBoard(), false, false);
    Leelaz.UpdateEngineStartAttempt targetAttempt = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartAttempt mirrorAttempt = mirror.beginUpdateEngineStartAttempt();
    Method beginCompletion =
        EngineManager.InitialEngineStartupSynchronization.class.getDeclaredMethod(
            "beginLifecycleCompletionClaim");
    beginCompletion.setAccessible(true);
    beginCompletion.invoke(synchronization);
    AtomicReference<Throwable> workerCloseFailure = new AtomicReference<>();
    AtomicReference<Throwable> completionFailure = new AtomicReference<>();
    AtomicInteger readyTransitions = new AtomicInteger();
    Consumer<EngineStartupStatus.Snapshot> readyListener =
        snapshot -> {
          if (snapshot.state == EngineStartupStatus.State.READY) {
            readyTransitions.incrementAndGet();
          }
        };
    Thread completion =
        new Thread(
            () -> {
              try {
                manager.completeUpdateEngineReplacementStart(
                    0,
                    target,
                    mirror,
                    targetAttempt,
                    mirrorAttempt,
                    synchronization);
              } catch (Throwable failure) {
                completionFailure.set(failure);
                mirrorAttempt.failClose(failure);
                targetAttempt.failClose(failure);
                manager.reportUpdateEngineStartFailure(
                    0, target, targetAttempt, mirror, mirrorAttempt, failure);
              }
            },
            "claimed-group-finalization");
    Thread workerClose =
        new Thread(
            () -> {
              try {
                synchronization.close();
              } catch (Throwable failure) {
                workerCloseFailure.set(failure);
              }
            },
            "worker-lifecycle-close");
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(target);
      setLeelazField(
          target,
          "startupPrimaryEngineGeneration",
          Lizzie.capturePrimaryEngineGeneration(target));
      targetAttempt.bindPrimaryEngineGeneration(
          Lizzie.capturePrimaryEngineGeneration(target));
      Lizzie.leelaz2 = mirror;
      Config fixtureConfig = allocate(Config.class);
      fixtureConfig.uiConfig = new JSONObject();
      fixtureConfig.leelazConfig = new JSONObject();
      Lizzie.config = fixtureConfig;
      Lizzie.frame = readyFrame;
      LizzieFrame.menu = allocate(SilentUpdateMenu.class);
      LizzieFrame.toolbar = null;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;
      Lizzie.engineStartupStatus.checking("engine.starting", "controlled group finalization");
      Lizzie.engineStartupStatus.addListener(readyListener);
      workerClose.start();
      assertTrue(target.closeEntered.await(2, TimeUnit.SECONDS));
      invokeCloseBundledStartupDialog(target);
      assertEquals(
          EngineStartupStatus.State.CHECKING,
          Lizzie.engineStartupStatus.snapshot().state,
          "bundled startup must not bypass the pending lifecycle/update terminal owner");
      assertEquals(0, readyTransitions.get());
      completion.start();
      Thread.sleep(100L);
      assertTrue(completion.isAlive(), "finalization close must await the owned close outcome");
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(0, readyTransitions.get(), "READY must not precede lifecycle close success");
    } finally {
      target.allowClose.countDown();
      completion.join(2_000L);
      workerClose.join(2_000L);
      Lizzie.engineStartupStatus.removeListener(readyListener);
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
    }
    assertFalse(completion.isAlive());
    assertFalse(workerClose.isAlive());
    assertSame(target.closeFailure, completionFailure.get());
    assertSame(target.closeFailure, workerCloseFailure.get());
    assertSame(
        target.closeFailure,
        assertThrows(AssertionError.class, synchronization::close));
    assertEquals(1, target.transport.closeCount.get());
    assertEquals(1, mirror.transport.closeCount.get());
    assertFalse(target.started);
    assertFalse(mirror.started);
    assertEquals(
        EngineStartupStatus.State.START_FAILED,
        Lizzie.engineStartupStatus.snapshot().state);
    assertEquals(0, readyTransitions.get(), "failed finalization must never publish READY");
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(0, readyFrame.reSetLocCount, "failed finalization must not queue ready UI");
    Leelaz.LifecycleCompletionClaim retry =
        target.tryBeginLifecycleCompletion(new Object(), mirror);
    assertNotNull(retry);
    assertTrue(retry.abandonBeforeFence());
    Lizzie.engineStartupStatus.ready();
  }

  @Test
  void initializationCommandFailureCannotPublishReadyOrQueueReadyUi() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    FailingReadyCommandLeelaz engine = new FailingReadyCommandLeelaz();
    SilentSwitchFrame frame = allocate(SilentSwitchFrame.class);
    Config config = allocate(Config.class);
    AtomicInteger readyTransitions = new AtomicInteger();
    Consumer<EngineStartupStatus.Snapshot> listener =
        snapshot -> {
          if (snapshot.state == EngineStartupStatus.State.READY) {
            readyTransitions.incrementAndGet();
          }
        };
    try {
      Lizzie.config = config;
      Lizzie.frame = frame;
      LizzieFrame.menu = null;
      LizzieFrame.toolbar = null;
      Lizzie.setPrimaryEngine(engine);
      Lizzie.engineStartupStatus.checking("engine.starting", "controlled ready command");
      Lizzie.engineStartupStatus.addListener(listener);

      AssertionError thrown =
          assertThrows(
              AssertionError.class,
              () -> Lizzie.initializeAfterVersionCheck(false, engine, false));

      assertSame(engine.commandFailure, thrown);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(0, readyTransitions.get());
      assertEquals(0, frame.reSetLocCount, "failed prepare must not enqueue ready UI");
    } finally {
      Lizzie.engineStartupStatus.removeListener(listener);
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void ordinaryInitializationCannotCommitReadyAfterPrimaryGenerationChanges() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    QuietExitLeelaz replacement = new QuietExitLeelaz();
    SwitchingPrimaryDuringInitializationLeelaz engine =
        new SwitchingPrimaryDuringInitializationLeelaz(replacement);
    SilentSwitchFrame frame = allocate(SilentSwitchFrame.class);
    try {
      Lizzie.config = allocate(Config.class);
      Lizzie.frame = frame;
      LizzieFrame.menu = null;
      LizzieFrame.toolbar = null;
      Lizzie.setPrimaryEngine(engine);
      Lizzie.engineStartupStatus.checking("engine.starting", "replacement selection");

      Lizzie.initializeAfterVersionCheck(false, engine, false);
      SwingUtilities.invokeAndWait(() -> {});

      assertSame(replacement, Lizzie.leelaz);
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(0, frame.reSetLocCount, "stale primary must not publish ready UI");
    } finally {
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void profilePersistenceRetryFailureSettlesExactStartWithoutOverwritingFailureStatus()
      throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousSaveFailed = forceStartupProfileSaveFailed(true);
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    FailingSaveConfig config = allocate(FailingSaveConfig.class);
    try {
      Lizzie.config = config;
      Lizzie.frame = null;
      LizzieFrame.menu = null;
      LizzieFrame.toolbar = null;
      Lizzie.setPrimaryEngine(target);
      Lizzie.engineStartupStatus.failed(
          "EngineStartup.profileSaveFailed",
          "Settings could not be saved - click to repair",
          "controlled profile persistence failure");
      EngineStartupStatus.Snapshot profileFailure = Lizzie.engineStartupStatus.snapshot();

      Lizzie.PreparedEngineReadyPublication publication =
          Lizzie.prepareInitializeAfterVersionCheck(
              false, target, false, Lizzie.capturePrimaryEngineGeneration(target));
      assertNotNull(publication);
      assertFalse(publication.readyPublicationEnabled());
      try (Leelaz.UpdateEngineStartCompletion completion =
          Leelaz.claimUpdateEngineStartCompletion(attempt, null)) {
        assertTrue(
            Lizzie.runIfPrimaryEngine(
                target,
                publication.primaryGeneration(),
                () -> completion.complete(publication::prepareReadyStatus)));
      }

      assertSame(profileFailure, Lizzie.engineStartupStatus.snapshot());
      assertEquals(0, target.transport.closeCount.get());
      Leelaz.UpdateEngineStartAttempt retry = target.beginUpdateEngineStartAttempt();
      retry.failClose(new AssertionError("controlled retry settlement"));
      assertEquals(0, target.transport.closeCount.get());
    } finally {
      forceStartupProfileSaveFailed(previousSaveFailed);
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      target.forceQuit();
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void startCompletionGateDefersSameObjectRebindUntilFinalizationReturns() throws Exception {
    PrestartedAttemptAcquireLeelaz engine = new PrestartedAttemptAcquireLeelaz(null);
    Leelaz.UpdateEngineStartAttempt attempt = engine.beginUpdateEngineStartAttempt();
    Object startedIncarnation = attempt.publishedIncarnation();
    CountDownLatch rebindStarted = new CountDownLatch(1);
    CountDownLatch rebindCompleted = new CountDownLatch(1);
    AtomicReference<Throwable> rebindFailure = new AtomicReference<>();
    Thread rebind =
        new Thread(
            () -> {
              rebindStarted.countDown();
              try {
                engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
              } catch (Throwable failure) {
                rebindFailure.set(failure);
              } finally {
                rebindCompleted.countDown();
              }
            },
            "update-completion-gated-rebind");
    try {
      Leelaz.completeUpdateEngineStartAttempts(
          attempt,
          null,
          () -> {
            rebind.start();
            try {
              assertTrue(rebindStarted.await(2, TimeUnit.SECONDS));
              assertFalse(
                  rebindCompleted.await(250, TimeUnit.MILLISECONDS),
                  "same-object rebind must wait without holding up finalization");
              assertSame(startedIncarnation, engine.currentEngineIncarnation());
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new AssertionError(interrupted);
            }
          });

      assertTrue(rebindCompleted.await(2, TimeUnit.SECONDS));
      assertNull(rebindFailure.get());
      assertFalse(startedIncarnation == engine.currentEngineIncarnation());
    } finally {
      rebind.join(2_000L);
      engine.forceQuit();
    }
  }

  @Test
  void claimedStartCompletionWinsConcurrentFailureAndKeepsRebindGated() throws Exception {
    PrestartedAttemptAcquireLeelaz engine = new PrestartedAttemptAcquireLeelaz(null);
    Leelaz.UpdateEngineStartAttempt attempt = engine.beginUpdateEngineStartAttempt();
    CountDownLatch finalizationEntered = new CountDownLatch(1);
    CountDownLatch allowFinalization = new CountDownLatch(1);
    CountDownLatch rebindCompleted = new CountDownLatch(1);
    AtomicReference<Throwable> completionFailure = new AtomicReference<>();
    Thread completion =
        new Thread(
            () -> {
              try {
                Leelaz.completeUpdateEngineStartAttempts(
                    attempt,
                    null,
                    () -> {
                      finalizationEntered.countDown();
                      try {
                        if (!allowFinalization.await(5, TimeUnit.SECONDS)) {
                          throw new AssertionError("timed out waiting to release finalization");
                        }
                      } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                      }
                    });
              } catch (Throwable failure) {
                completionFailure.set(failure);
              }
            },
            "claimed-update-start-completion");
    Thread rebind =
        new Thread(
            () -> {
              engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
              rebindCompleted.countDown();
            },
            "failure-racing-update-rebind");
    try {
      completion.start();
      assertTrue(finalizationEntered.await(2, TimeUnit.SECONDS));
      assertNull(
          attempt.claimFailClose(new AssertionError("late losing failure")),
          "the exact completion claim is the settlement winner");
      rebind.start();
      assertFalse(
          rebindCompleted.await(250, TimeUnit.MILLISECONDS),
          "a losing failure must not tear down the completion rebind gate");
      allowFinalization.countDown();
      completion.join(2_000L);
      assertFalse(completion.isAlive());
      assertNull(completionFailure.get());
      assertTrue(rebindCompleted.await(2, TimeUnit.SECONDS));
      assertEquals(0, engine.transport.closeCount.get());
    } finally {
      allowFinalization.countDown();
      completion.join(2_000L);
      rebind.join(2_000L);
      engine.forceQuit();
    }
  }

  @Test
  void blockedFailedStartTransportCleanupDoesNotHoldLifecycleOrOtherIdentity()
      throws Exception {
    PrestartedAttemptAcquireLeelaz target =
        new PrestartedAttemptAcquireLeelaz(true, null);
    QuietExitLeelaz other = new QuietExitLeelaz();
    EngineManager manager = new EngineManager(List.of(target, other));
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    CountDownLatch synchronizationReleased = new CountDownLatch(1);
    target.isDownWithError = true;
    try {
      manager.synchronizeUpdateEnginesWhenReady(
          0,
          target,
          null,
          attempt,
          null,
          () -> {
            throw new AssertionError("unready engine must not synchronize");
          },
          synchronizationReleased::countDown);

      assertTrue(target.transport.closeEntered.await(2, TimeUnit.SECONDS));
      assertTrue(
          synchronizationReleased.await(2, TimeUnit.SECONDS),
          "lifecycle release must not wait for a blocked remote close");
      Leelaz.UpdateEngineStartAttempt retry = target.beginUpdateEngineStartAttempt();
      retry.failClose(new AssertionError("controlled retry settlement"));
      Leelaz.EngineModeReservation otherReservation = other.beginEngineModeReservation();
      assertNotNull(otherReservation);
      otherReservation.close();
    } finally {
      target.transport.allowClose.countDown();
    }
  }

  @Test
  void cleanupSchedulerFailuresFallbackOnlyAfterLifecycleRelease() throws Exception {
    PrestartedAttemptAcquireLeelaz target =
        new PrestartedAttemptAcquireLeelaz(true, null);
    FailingUpdateCleanupSchedulingEngineManager manager =
        new FailingUpdateCleanupSchedulingEngineManager(List.of(target));
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    CountDownLatch lifecycleReleased = new CountDownLatch(1);
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    Thread caller =
        new Thread(
            () -> {
              try {
                manager.synchronizeUpdateEnginesWhenReady(
                    0,
                    target,
                    null,
                    attempt,
                    null,
                    () -> {},
                    lifecycleReleased::countDown);
              } catch (Throwable failure) {
                escaped.set(failure);
              }
            },
            "update-synchronization-scheduling-failure");
    try {
      caller.start();
      assertTrue(lifecycleReleased.await(2, TimeUnit.SECONDS));
      assertTrue(target.transport.closeEntered.await(2, TimeUnit.SECONDS));
      assertTrue(caller.isAlive(), "synchronous last-resort cleanup is intentionally blocked");
      Leelaz.UpdateEngineStartAttempt retry = target.beginUpdateEngineStartAttempt();
      retry.failClose(new AssertionError("controlled retry settlement"));
    } finally {
      target.transport.allowClose.countDown();
      caller.join(2_000L);
    }
    assertFalse(caller.isAlive());
    assertSame(manager.synchronizationSchedulingFailure, escaped.get());
    assertTrue(
        java.util.Arrays.stream(escaped.get().getSuppressed())
            .anyMatch(failure -> failure == manager.cleanupThreadFailure));
    assertTrue(
        java.util.Arrays.stream(escaped.get().getSuppressed())
            .anyMatch(failure -> failure == manager.cleanupFallbackFailure));
  }

  @Test
  void updateFailureStatusListenerRunsOutsideSelectionAndEngineLocks() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    SilentFailureEngineManager manager = new SilentFailureEngineManager(List.of(target));
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    Object failedIncarnation = attempt.publishedIncarnation();
    ThrowingMessageError failure = new ThrowingMessageError();
    Leelaz.UpdateEngineStartFailureCleanup cleanup = null;
    AtomicReference<Boolean> engineLockAvailable = new AtomicReference<>();
    Consumer<EngineStartupStatus.Snapshot> listener =
        status -> {
          if (status.state != EngineStartupStatus.State.START_FAILED) {
            return;
          }
          CountDownLatch probeCompleted = new CountDownLatch(1);
          Thread probe =
              new Thread(
                  () -> {
                    engineLockAvailable.set(
                        target.runIfEngineIncarnationFenceUnchanged(
                            failedIncarnation, () -> {}));
                    probeCompleted.countDown();
                  },
                  "failed-status-engine-lock-probe");
          probe.start();
          try {
            if (!probeCompleted.await(2, TimeUnit.SECONDS)) {
              engineLockAvailable.set(false);
            }
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            engineLockAvailable.set(false);
          }
        };
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(target);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      attempt.bindPrimaryEngineGeneration(Lizzie.capturePrimaryEngineGeneration(target));
      cleanup = attempt.claimFailClose(failure);
      Lizzie.engineStartupStatus.checking("engine.starting", "controlled update");
      Lizzie.engineStartupStatus.addListener(listener);

      manager.reportUpdateEngineStartFailure(
          0, target, attempt, null, null, failure);
      SwingUtilities.invokeAndWait(() -> {});

      assertEquals(
          EngineStartupStatus.State.START_FAILED,
          Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(Boolean.TRUE, engineLockAvailable.get());
      assertEquals(1, manager.failureCount.get());
      assertTrue(
          java.util.Arrays.stream(failure.getSuppressed())
              .anyMatch(suppressed -> suppressed == failure.messageFailure));
    } finally {
      Lizzie.engineStartupStatus.removeListener(listener);
      if (cleanup != null) {
        cleanup.finish();
      }
      Lizzie.engineManager = previousManager;
      Lizzie.leelaz = previousPrimary;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void staleUpdateFailureCannotOverwriteReboundRuntimeStatus() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    SilentFailureEngineManager manager = new SilentFailureEngineManager(List.of(target));
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    AssertionError failure = new AssertionError("controlled stale update failure");
    Leelaz.UpdateEngineStartFailureCleanup cleanup = null;
    RecordingTransport replacementTransport = new RecordingTransport(false);
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(target);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      attempt.bindPrimaryEngineGeneration(Lizzie.capturePrimaryEngineGeneration(target));
      cleanup = attempt.claimFailClose(failure);
      setLeelazField(target, "remoteTransport", replacementTransport);
      target.useRemoteCompute = true;
      target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      target.started = true;
      target.isLoaded = true;
      Lizzie.engineStartupStatus.checking("engine.starting", "replacement runtime");

      manager.reportUpdateEngineStartFailure(
          0, target, attempt, null, null, failure);

      assertEquals(
          EngineStartupStatus.State.CHECKING,
          Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(0, manager.failureCount.get());
      assertTrue(target.started);
      assertTrue(target.isLoaded);
    } finally {
      if (cleanup != null) {
        cleanup.finish();
      }
      target.forceQuit();
      Lizzie.engineManager = previousManager;
      Lizzie.leelaz = previousPrimary;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void updateFailureCommitSerializesWithPrimaryGenerationChange() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    QuietExitLeelaz interveningPrimary = new QuietExitLeelaz();
    SilentFailureEngineManager manager = new SilentFailureEngineManager(List.of(target));
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    AssertionError failure = new AssertionError("controlled serialized update failure");
    Object incarnation = target.currentEngineIncarnation();
    CountDownLatch endpointHeld = new CountDownLatch(1);
    CountDownLatch releaseEndpoint = new CountDownLatch(1);
    CountDownLatch eventQueueBlocked = new CountDownLatch(1);
    CountDownLatch releaseEventQueue = new CountDownLatch(1);
    CountDownLatch replacementStarted = new CountDownLatch(1);
    CountDownLatch replacementCompleted = new CountDownLatch(1);
    AtomicReference<Throwable> reportFailure = new AtomicReference<>();
    Thread endpointBlocker =
        new Thread(
            () ->
                target.runIfEngineIncarnationFenceUnchanged(
                    incarnation,
                    () -> {
                      endpointHeld.countDown();
                      awaitLatch(releaseEndpoint);
                    }),
            "update-failure-endpoint-blocker");
    Thread reporter =
        new Thread(
            () -> {
              try {
                manager.reportUpdateEngineStartFailure(
                    0, target, attempt, null, null, failure);
              } catch (Throwable escaped) {
                reportFailure.set(escaped);
              }
            },
            "update-failure-reporter");
    Thread primaryReplacement =
        new Thread(
            () -> {
              replacementStarted.countDown();
              // Exercise an away/back transition: object identity alone is insufficient to fence
              // the old failure once this generation owns a new startup transaction.
              Lizzie.setPrimaryEngine(interveningPrimary);
              Lizzie.setPrimaryEngine(target);
              Lizzie.engineStartupStatus.checking("engine.starting", "replacement generation");
              replacementCompleted.countDown();
            },
            "update-failure-primary-replacement");
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(target);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      attempt.bindPrimaryEngineGeneration(Lizzie.capturePrimaryEngineGeneration(target));
      Lizzie.engineStartupStatus.checking("engine.starting", "failed generation");
      SwingUtilities.invokeLater(
          () -> {
            eventQueueBlocked.countDown();
            awaitLatch(releaseEventQueue);
          });
      assertTrue(eventQueueBlocked.await(2, TimeUnit.SECONDS));
      endpointBlocker.start();
      assertTrue(endpointHeld.await(2, TimeUnit.SECONDS));
      reporter.start();
      assertTrue(awaitThreadState(reporter, Thread.State.BLOCKED, 2_000L));
      primaryReplacement.start();
      assertTrue(replacementStarted.await(2, TimeUnit.SECONDS));
      assertFalse(
          replacementCompleted.await(100, TimeUnit.MILLISECONDS),
          "replacement cannot publish while the exact failure commit awaits the endpoint");

      releaseEndpoint.countDown();
      reporter.join(2_000L);
      primaryReplacement.join(2_000L);
      assertFalse(reporter.isAlive());
      assertFalse(primaryReplacement.isAlive());
      assertNull(reportFailure.get());
      assertSame(target, Lizzie.leelaz);
      assertEquals(
          EngineStartupStatus.State.CHECKING,
          Lizzie.engineStartupStatus.snapshot().state,
          "the replacement generation's status must linearize after the old exact failure");

      releaseEventQueue.countDown();
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(0, manager.failureCount.get());
    } finally {
      releaseEndpoint.countDown();
      releaseEventQueue.countDown();
      endpointBlocker.join(2_000L);
      reporter.join(2_000L);
      primaryReplacement.join(2_000L);
      attempt.failClose(failure);
      target.forceQuit();
      interveningPrimary.forceQuit();
      Lizzie.engineManager = previousManager;
      Lizzie.leelaz = previousPrimary;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void staleUpdateAcquisitionFailureCannotCrossPrimaryAwayBackGeneration() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    QuietExitLeelaz target = new QuietExitLeelaz();
    QuietExitLeelaz interveningPrimary = new QuietExitLeelaz();
    SilentFailureEngineManager manager = new SilentFailureEngineManager(List.of(target));
    AssertionError failure = new AssertionError("controlled stale acquisition failure");
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(target);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      Object expectedIncarnation = target.captureEngineIncarnationFence();
      long staleGeneration = Lizzie.capturePrimaryEngineGeneration(target);

      Lizzie.setPrimaryEngine(interveningPrimary);
      Lizzie.setPrimaryEngine(target);
      Lizzie.engineStartupStatus.checking("engine.starting", "replacement generation");
      EngineStartupStatus.Snapshot replacementStatus = Lizzie.engineStartupStatus.snapshot();

      manager.reportUpdateEngineStartAcquisitionFailure(
          0, target, expectedIncarnation, staleGeneration, failure);
      SwingUtilities.invokeAndWait(() -> {});

      assertSame(replacementStatus, Lizzie.engineStartupStatus.snapshot());
      assertEquals(0, manager.failureCount.get());
    } finally {
      target.forceQuit();
      interveningPrimary.forceQuit();
      Lizzie.engineManager = previousManager;
      Lizzie.leelaz = previousPrimary;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void deferredEngineGamePrimaryPublicationRejectsAwayBackGeneration() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    QuietExitLeelaz current = new QuietExitLeelaz();
    QuietExitLeelaz candidate = new QuietExitLeelaz();
    QuietExitLeelaz intervening = new QuietExitLeelaz();
    EngineManager manager = new EngineManager(List.of(current, candidate));
    EngineGamePlan plan = EngineGamePlans.harness(0, 1, false);
    CountDownLatch publicationReady = new CountDownLatch(1);
    CountDownLatch allowPublication = new CountDownLatch(1);
    AtomicReference<Boolean> published = new AtomicReference<>();
    Thread publisher = null;
    try {
      Lizzie.engineManager = manager;
      Lizzie.board = preparedRestoreBoard();
      current.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      candidate.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      current.started = true;
      current.isLoaded = true;
      candidate.started = true;
      candidate.isLoaded = true;
      EngineManager.resetEngineGameTransactionStateForTest();
      Lizzie.setPrimaryEngine(current);
      EngineManager.EngineGameOwnerTransaction transaction =
          EngineManager.beginEngineGameTransaction(manager, plan, null, true);
      assertNotNull(transaction);
      assertTrue(EngineManager.transitionEngineGameToDispatched(transaction));
      assertTrue(
          EngineManager.activateEngineGameTransaction(
              transaction,
              current,
              0,
              current.currentEngineIncarnation(),
              candidate.currentEngineIncarnation()));
      long expectedGeneration = Lizzie.capturePrimaryEngineGeneration(current);
      EngineManager.DeferredEngineGamePrimaryPublication publication =
          EngineManager.prepareEngineGamePrimaryPublication(
              manager,
              plan,
              1,
              candidate,
              current,
              expectedGeneration,
              candidate.currentEngineIncarnation(),
              false,
              Lizzie.board,
              Lizzie.board.getContextRevision(),
              Lizzie.board.getHistory().isBlacksTurn());
      assertNotNull(publication);
      publisher =
          new Thread(
              () -> {
                publicationReady.countDown();
                awaitLatch(allowPublication);
                published.set(publication.publish());
              },
              "deferred-engine-game-primary-publication");
      publisher.start();
      assertTrue(publicationReady.await(2, TimeUnit.SECONDS));

      Lizzie.setPrimaryEngine(intervening);
      Lizzie.setPrimaryEngine(current);
      allowPublication.countDown();
      publisher.join(2_000L);

      assertFalse(publisher.isAlive());
      assertEquals(Boolean.FALSE, published.get());
      assertSame(current, Lizzie.leelaz);
    } finally {
      allowPublication.countDown();
      if (publisher != null) {
        publisher.join(2_000L);
      }
      current.forceQuit();
      candidate.forceQuit();
      intervening.forceQuit();
      Lizzie.engineManager = previousManager;
      Lizzie.leelaz = previousPrimary;
      Lizzie.board = previousBoard;
      EngineManager.resetEngineGameTransactionStateForTest();
    }
  }

  @Test
  void updateFailureMarksOnlyExactMirrorButStillFailsCurrentTarget() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    RecordingLifecycleFailureLeelaz target = new RecordingLifecycleFailureLeelaz();
    RecordingLifecycleFailureLeelaz mirror = new RecordingLifecycleFailureLeelaz();
    SilentFailureEngineManager manager = new SilentFailureEngineManager(List.of(target, mirror));
    Leelaz.UpdateEngineStartAttempt targetAttempt = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartAttempt mirrorAttempt = mirror.beginUpdateEngineStartAttempt();
    AssertionError failure = new AssertionError("controlled paired update failure");
    RecordingTransport replacementTransport = new RecordingTransport(false);
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(target);
      Lizzie.leelaz2 = mirror;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;
      targetAttempt.bindPrimaryEngineGeneration(
          Lizzie.capturePrimaryEngineGeneration(target));
      Lizzie.engineStartupStatus.checking("engine.starting", "controlled paired update");

      setLeelazField(mirror, "remoteTransport", replacementTransport);
      mirror.useRemoteCompute = true;
      mirror.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      Object replacementIncarnation = mirror.currentEngineIncarnation();
      mirror.started = true;
      mirror.isLoaded = true;

      manager.reportUpdateEngineStartFailure(
          0, target, targetAttempt, mirror, mirrorAttempt, failure);
      SwingUtilities.invokeAndWait(() -> {});

      assertEquals(EngineStartupStatus.State.START_FAILED, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(1, target.lifecycleFailureCount.get());
      assertEquals(
          0,
          mirror.lifecycleFailureCount.get(),
          "a rebound mirror must not receive the old paired attempt's failure bookkeeping");
      assertSame(replacementIncarnation, mirror.currentEngineIncarnation());
      assertTrue(mirror.started);
      assertTrue(mirror.isLoaded);
    } finally {
      targetAttempt.failClose(failure);
      mirrorAttempt.failClose(failure);
      target.forceQuit();
      mirror.forceQuit();
      Lizzie.engineManager = previousManager;
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void queuedUpdateFailureDialogIsDroppedAfterStatusRecovers() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    SilentFailureEngineManager manager = new SilentFailureEngineManager(List.of(target));
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    AssertionError failure = new AssertionError("controlled deferred update failure");
    CountDownLatch eventQueueBlocked = new CountDownLatch(1);
    CountDownLatch releaseEventQueue = new CountDownLatch(1);
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(target);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      attempt.bindPrimaryEngineGeneration(Lizzie.capturePrimaryEngineGeneration(target));
      Lizzie.engineStartupStatus.checking("engine.starting", "controlled update");
      SwingUtilities.invokeLater(
          () -> {
            eventQueueBlocked.countDown();
            awaitLatch(releaseEventQueue);
          });
      assertTrue(eventQueueBlocked.await(2, TimeUnit.SECONDS));

      manager.reportUpdateEngineStartFailure(0, target, attempt, null, null, failure);
      assertEquals(
          EngineStartupStatus.State.START_FAILED,
          Lizzie.engineStartupStatus.snapshot().state);
      Lizzie.engineStartupStatus.ready();
      releaseEventQueue.countDown();
      SwingUtilities.invokeAndWait(() -> {});

      assertEquals(0, manager.failureCount.get());
    } finally {
      releaseEventQueue.countDown();
      attempt.failClose(failure);
      target.forceQuit();
      Lizzie.engineManager = previousManager;
      Lizzie.leelaz = previousPrimary;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void updateStartAttemptDoesNotHoldEngineLockWhilePublishingStartedIcon() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    Object selectionLock = engineSelectionStateLock();
    IconPublishingStartLeelaz engine = new IconPublishingStartLeelaz();
    EngineManager manager = new EngineManager(List.of(engine));
    Leelaz.UpdateEngineStartAttempt attempt = engine.beginUpdateEngineStartAttempt();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread start =
        new Thread(
            () -> {
              try {
                attempt.startEngine(0);
              } catch (Throwable startFailure) {
                failure.set(startFailure);
              }
            },
            "update-start-lock-order");
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(engine);
      Lizzie.leelaz2 = null;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      synchronized (selectionLock) {
        start.start();
        assertTrue(engine.iconPublicationEntered.await(2, TimeUnit.SECONDS));
        Object incarnation = engine.currentEngineIncarnation();
        AtomicBoolean probeSucceeded = new AtomicBoolean();
        CountDownLatch probeCompleted = new CountDownLatch(1);
        Thread engineLockProbe =
            new Thread(
                () -> {
                  probeSucceeded.set(
                      engine.runIfCurrentEngineIncarnation(incarnation, () -> {}));
                  probeCompleted.countDown();
                },
                "selection-to-engine-lock-probe");
        engineLockProbe.start();
        assertTrue(
            probeCompleted.await(2, TimeUnit.SECONDS),
            "start must not hold the engine lock while waiting for selection state");
        assertTrue(probeSucceeded.get());
      }
      start.join(2_000L);
      assertFalse(start.isAlive(), "start must finish after the selection lock is released");
      assertNull(failure.get());
      attempt.complete();
      engine.forceQuit();
    } finally {
      start.join(2_000L);
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void terminalReadyUsesPrimaryThenEndpointLockOrderWithoutStaleOverwrite() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    QuietExitLeelaz replacement = new QuietExitLeelaz();
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartCompletion completion =
        Leelaz.claimUpdateEngineStartCompletion(attempt, null);
    Object incarnation = attempt.publishedIncarnation();
    long generation;
    CountDownLatch endpointHeld = new CountDownLatch(1);
    CountDownLatch releaseEndpoint = new CountDownLatch(1);
    AtomicReference<Throwable> settlementFailure = new AtomicReference<>();
    Thread endpointBlocker =
        new Thread(
            () ->
                target.runIfCurrentEngineIncarnation(
                    incarnation,
                    () -> {
                      endpointHeld.countDown();
                      try {
                        if (!releaseEndpoint.await(5, TimeUnit.SECONDS)) {
                          throw new AssertionError("timed out waiting to release endpoint lock");
                        }
                      } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                      }
                    }),
            "terminal-ready-endpoint-blocker");
    try {
      Lizzie.setPrimaryEngine(target);
      generation = Lizzie.capturePrimaryEngineGeneration(target);
      Lizzie.engineStartupStatus.checking("engine.starting", "controlled terminal lock order");
      endpointBlocker.start();
      assertTrue(endpointHeld.await(2, TimeUnit.SECONDS));
      long expectedGeneration = generation;
      Thread settlement =
          new Thread(
              () -> {
                try {
                  if (!Lizzie.runIfPrimaryEngine(
                      target,
                      expectedGeneration,
                      () -> completion.complete(Lizzie.engineStartupStatus::prepareReady))) {
                    throw new AssertionError("terminal primary fence unexpectedly stale");
                  }
                } catch (Throwable failure) {
                  settlementFailure.set(failure);
                }
              },
              "terminal-ready-settlement");
      Thread switchPrimary =
          new Thread(
              () -> {
                Lizzie.setPrimaryEngine(replacement);
                Lizzie.engineStartupStatus.checking("engine.starting", "replacement primary");
              },
              "terminal-ready-primary-switch");
      settlement.start();
      assertTrue(awaitThreadState(settlement, Thread.State.BLOCKED, 2_000L));
      switchPrimary.start();
      Thread.sleep(100L);
      assertTrue(switchPrimary.isAlive(), "primary switch must wait behind terminal settlement");
      releaseEndpoint.countDown();
      settlement.join(2_000L);
      switchPrimary.join(2_000L);

      assertFalse(settlement.isAlive());
      assertFalse(switchPrimary.isAlive());
      assertNull(settlementFailure.get());
      assertSame(replacement, Lizzie.leelaz);
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      Leelaz.UpdateEngineStartAttempt retry = target.beginUpdateEngineStartAttempt();
      retry.failClose(new AssertionError("controlled retry settlement"));
    } finally {
      releaseEndpoint.countDown();
      endpointBlocker.join(2_000L);
      completion.close();
      target.forceQuit();
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void bundledReadyCannotSupersedeDeferredTerminalReadyNotification() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    PrestartedAttemptAcquireLeelaz target = new PrestartedAttemptAcquireLeelaz(null);
    Leelaz.UpdateEngineStartAttempt attempt = target.beginUpdateEngineStartAttempt();
    Leelaz.UpdateEngineStartCompletion completion =
        Leelaz.claimUpdateEngineStartCompletion(attempt, null);
    SilentSwitchFrame frame = allocate(SilentSwitchFrame.class);
    Object incarnation = attempt.publishedIncarnation();
    CountDownLatch endpointHeld = new CountDownLatch(1);
    CountDownLatch releaseEndpoint = new CountDownLatch(1);
    CountDownLatch terminalCommitted = new CountDownLatch(1);
    CountDownLatch allowTerminalPublication = new CountDownLatch(1);
    AtomicReference<Throwable> settlementFailure = new AtomicReference<>();
    AtomicReference<Throwable> bundledFailure = new AtomicReference<>();
    AtomicReference<EngineStartupStatus.PreparedNotification> readyNotification =
        new AtomicReference<>();
    AtomicInteger readyTransitions = new AtomicInteger();
    Consumer<EngineStartupStatus.Snapshot> listener =
        snapshot -> {
          if (snapshot.state == EngineStartupStatus.State.READY) {
            readyTransitions.incrementAndGet();
          }
        };
    Thread endpointBlocker =
        new Thread(
            () ->
                target.runIfCurrentEngineIncarnation(
                    incarnation,
                    () -> {
                      endpointHeld.countDown();
                      awaitLatch(releaseEndpoint);
                    }),
            "bundled-ready-endpoint-blocker");
    Thread settlement = null;
    Thread bundled = null;
    try {
      Lizzie.config = allocate(Config.class);
      Lizzie.frame = frame;
      LizzieFrame.menu = null;
      LizzieFrame.toolbar = null;
      Lizzie.setPrimaryEngine(target);
      long generation = Lizzie.capturePrimaryEngineGeneration(target);
      setLeelazField(target, "startupPrimaryEngineGeneration", generation);
      Lizzie.engineStartupStatus.checking("engine.starting", "controlled terminal publication");
      Lizzie.PreparedEngineReadyPublication publication =
          Lizzie.prepareInitializeAfterVersionCheck(false, target, false, generation);
      assertNotNull(publication);
      long checkingRevision = Lizzie.engineStartupStatus.snapshot().revision;
      Lizzie.engineStartupStatus.addListener(listener);

      endpointBlocker.start();
      assertTrue(endpointHeld.await(2, TimeUnit.SECONDS));
      settlement =
          new Thread(
              () -> {
                try {
                  assertTrue(
                      Lizzie.runIfPrimaryEngine(
                          target,
                          generation,
                          () ->
                              readyNotification.set(
                                  completion.complete(publication::prepareReadyStatus))));
                  terminalCommitted.countDown();
                  assertTrue(allowTerminalPublication.await(5, TimeUnit.SECONDS));
                  EngineStartupStatus.PreparedNotification notification = readyNotification.get();
                  if (notification != null && notification.isCurrent()) {
                    notification.run();
                    publication.runPresentation();
                  }
                } catch (Throwable failure) {
                  settlementFailure.set(failure);
                }
              },
              "deferred-terminal-ready-publication");
      settlement.start();
      assertTrue(awaitThreadState(settlement, Thread.State.BLOCKED, 2_000L));
      bundled =
          new Thread(
              () -> {
                try {
                  invokeCloseBundledStartupDialog(target);
                } catch (Throwable failure) {
                  bundledFailure.set(failure);
                }
              },
              "queued-bundled-ready-publication");
      bundled.start();
      assertTrue(awaitThreadState(bundled, Thread.State.BLOCKED, 2_000L));
      releaseEndpoint.countDown();
      assertTrue(terminalCommitted.await(2, TimeUnit.SECONDS));
      bundled.join(2_000L);

      assertFalse(bundled.isAlive());
      assertNull(bundledFailure.get());
      assertSame(readyNotification.get().snapshot(), Lizzie.engineStartupStatus.snapshot());
      assertEquals(checkingRevision + 1L, Lizzie.engineStartupStatus.snapshot().revision);
      allowTerminalPublication.countDown();
      settlement.join(2_000L);
      assertFalse(settlement.isAlive());
      assertNull(settlementFailure.get());
      assertEquals(1, readyTransitions.get());
      assertEquals(1, frame.reSetLocCount);
    } finally {
      releaseEndpoint.countDown();
      allowTerminalPublication.countDown();
      endpointBlocker.join(2_000L);
      if (settlement != null) settlement.join(2_000L);
      if (bundled != null) bundled.join(2_000L);
      Lizzie.engineStartupStatus.removeListener(listener);
      completion.close();
      target.forceQuit();
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void updateEnginesRestoreSettlesInFlightReplacementBeforeRestoringGlobals() throws Exception {
    UpdateEnginesState state = new UpdateEnginesState(19, 19);
    try {
      state.install();
      state.manager.updateEngines();
      Leelaz replacement = state.manager.engineList.get(0);

      // The first name response is deliberately gated, so teardown begins while replacement startup
      // still owns the lifecycle transition.
      assertTrue(replacement.hasExclusiveGtpLifecycleTransitionForTest());
      state.restore();

      Process replacementProcess = (Process) getLeelazField(replacement, "process");
      ScheduledExecutorService stdoutExecutor =
          (ScheduledExecutorService) getLeelazField(replacement, "executor");
      ScheduledExecutorService stderrExecutor =
          (ScheduledExecutorService) getLeelazField(replacement, "executorErr");
      assertTrue(state.cleanupLifecycleSettled);
      assertTrue(state.cleanupProcessesStopped);
      assertTrue(state.cleanupExecutorsStopped);
      assertEquals(2, state.capturedReaderExecutors.size());
      assertTrue(
          state.capturedReaderExecutors.stream().allMatch(ScheduledExecutorService::isShutdown));
      assertTrue(
          state.capturedReaderExecutors.stream().allMatch(ScheduledExecutorService::isTerminated));
      assertFalse(replacement.hasExclusiveGtpLifecycleTransitionForTest());
      assertTrue(replacementProcess == null || !replacementProcess.isAlive());
      assertNotNull(stdoutExecutor);
      assertNotNull(stderrExecutor);
      assertTrue(stdoutExecutor.isShutdown());
      assertTrue(stderrExecutor.isShutdown());
      assertTrue(stdoutExecutor.isTerminated());
      assertTrue(stderrExecutor.isTerminated());
      assertSame(state.previousConfig, Lizzie.config);
      assertSame(state.previousMenu, LizzieFrame.menu);
    } finally {
      state.restore();
    }
  }

  @Test
  void testOnlyProcessFallbackCannotRescueProductionCleanupResult() throws Exception {
    FallbackCleanupLeelaz engine = new FallbackCleanupLeelaz();
    FallbackProcess process = new FallbackProcess();
    setLeelazField(engine, "process", process);

    assertFalse(UpdateEnginesState.stopReplacementProcesses(List.of(engine), 1L));
    assertEquals(1, process.forcibleDestroyCount.get());
    assertFalse(process.isAlive());
  }

  @Test
  void testOnlyExecutorFallbackCannotRescueProductionCleanupResult() throws Exception {
    ScheduledExecutorService executor = runningReaderExecutor();
    try {
      assertFalse(UpdateEnginesState.awaitCapturedReaderExecutorsStopped(List.of(executor), 1L));
      assertTrue(executor.isShutdown());
      assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void capturedReaderExecutorsShareOneProductionTerminationDeadline() {
    BudgetConsumingExecutor first = new BudgetConsumingExecutor(80L);
    BudgetConsumingExecutor second = new BudgetConsumingExecutor(80L);
    try {
      assertFalse(
          UpdateEnginesState.awaitCapturedReaderExecutorsStopped(List.of(first, second), 120L));
      assertEquals(0, first.fallbackShutdownCount.get());
      assertEquals(1, second.fallbackShutdownCount.get());
      assertTrue(first.isTerminated());
      assertTrue(second.isTerminated());
    } finally {
      first.shutdownNow();
      second.shutdownNow();
    }
  }

  @Test
  void readerExecutorShutdownFromItsOwnWorkerDoesNotAwaitItself() throws Exception {
    ScheduledExecutorService stdoutExecutor = Executors.newSingleThreadScheduledExecutor();
    ScheduledExecutorService stderrExecutor = Executors.newSingleThreadScheduledExecutor();
    CountDownLatch shutdownReturned = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    long[] shutdownElapsedNanos = new long[1];
    Method shutdownReaderExecutors =
        Leelaz.class.getDeclaredMethod(
            "shutdownReaderExecutors",
            ScheduledExecutorService.class,
            ScheduledExecutorService.class);
    shutdownReaderExecutors.setAccessible(true);
    try {
      stdoutExecutor.execute(
          () -> {
            try {
              long startedAt = System.nanoTime();
              shutdownReaderExecutors.invoke(null, stdoutExecutor, stderrExecutor);
              shutdownElapsedNanos[0] = System.nanoTime() - startedAt;
              assertFalse(Thread.currentThread().isInterrupted());
            } catch (Throwable invocationFailure) {
              failure.set(invocationFailure);
            } finally {
              shutdownReturned.countDown();
            }
          });

      assertTrue(shutdownReturned.await(3, TimeUnit.SECONDS));
      assertTrue(stdoutExecutor.awaitTermination(3, TimeUnit.SECONDS));
      assertTrue(stderrExecutor.awaitTermination(3, TimeUnit.SECONDS));
      assertNull(failure.get());
      assertTrue(shutdownElapsedNanos[0] < TimeUnit.MILLISECONDS.toNanos(500L));
      assertTrue(stdoutExecutor.isTerminated());
      assertTrue(stderrExecutor.isTerminated());
    } finally {
      stdoutExecutor.shutdownNow();
      stderrExecutor.shutdownNow();
    }
  }

  @Test
  void javaSshExitPathsCloseExactSessionAndBothReaderExecutors() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Menu previousMenu = LizzieFrame.menu;
    try {
      Lizzie.leelaz2 = null;
      LizzieFrame.menu = allocate(SilentUpdateMenu.class);
      for (String exitPath : List.of("normal", "force", "shutdown", "terminal")) {
        QuietExitLeelaz engine = new QuietExitLeelaz();
        RecordingSshController ssh = new RecordingSshController(engine);
        ScheduledExecutorService stdout = runningReaderExecutor();
        ScheduledExecutorService stderr = runningReaderExecutor();
        Object binding = installJavaSshReaderBinding(engine, ssh, stdout, stderr);
        Lizzie.leelaz = engine;

        switch (exitPath) {
          case "normal" -> engine.normalQuit();
          case "force" -> engine.forceQuit();
          case "shutdown" -> engine.shutdown();
          case "terminal" -> invokeShutdownReaderTransport(engine, binding);
          default -> throw new AssertionError(exitPath);
        }

        assertEquals(1, ssh.closeCount.get(), exitPath);
        assertTrue(stdout.isShutdown(), exitPath);
        assertTrue(stderr.isShutdown(), exitPath);
        assertTrue(stdout.awaitTermination(3, TimeUnit.SECONDS), exitPath);
        assertTrue(stderr.awaitTermination(3, TimeUnit.SECONDS), exitPath);
        assertEquals(
            !exitPath.equals("terminal"),
            (boolean) getField(binding, "normalExitRequested"),
            exitPath);
      }
    } finally {
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      LizzieFrame.menu = previousMenu;
    }
  }

  @Test
  void readerShutdownBeforeInstallSkipsBothSubmissionsWithoutRejection() throws Exception {
    QuietExitLeelaz engine = new QuietExitLeelaz();
    RecordingSshController ssh = new RecordingSshController(engine);
    Object binding = installJavaSshReaderBinding(engine, ssh, null, null);
    engine.shutdown();
    RecordingSubmissionExecutor stdout = new RecordingSubmissionExecutor(false);
    RecordingSubmissionExecutor stderr = new RecordingSubmissionExecutor(false);
    try {
      assertFalse(invokeStartReaderExecutors(engine, binding, stdout, stderr));
      assertEquals(0, stdout.submissionCount.get());
      assertEquals(0, stderr.submissionCount.get());
      assertTrue(stdout.isShutdown());
      assertTrue(stderr.isShutdown());
    } finally {
      stdout.shutdownNow();
      stderr.shutdownNow();
    }
  }

  @Test
  void readerInstallAndShutdownSerializeAcrossBothTaskSubmissions() throws Exception {
    QuietExitLeelaz engine = new QuietExitLeelaz();
    RecordingSshController ssh = new RecordingSshController(engine);
    Object binding = installJavaSshReaderBinding(engine, ssh, null, null);
    RecordingSubmissionExecutor stdout = new RecordingSubmissionExecutor(true);
    RecordingSubmissionExecutor stderr = new RecordingSubmissionExecutor(false);
    AtomicReference<Throwable> installFailure = new AtomicReference<>();
    AtomicReference<Throwable> shutdownFailure = new AtomicReference<>();
    Thread install =
        new Thread(
            () -> {
              try {
                assertTrue(invokeStartReaderExecutors(engine, binding, stdout, stderr));
              } catch (Throwable failure) {
                installFailure.set(failure);
              }
            });
    Thread shutdown =
        new Thread(
            () -> {
              try {
                engine.shutdown();
              } catch (Throwable failure) {
                shutdownFailure.set(failure);
              }
            });
    try {
      install.start();
      assertTrue(stdout.submissionEntered.await(3, TimeUnit.SECONDS));
      shutdown.start();
      assertTrue(awaitThreadState(shutdown, Thread.State.BLOCKED, 3_000L));
      assertFalse(stdout.isShutdown());
      assertFalse(stderr.isShutdown());
      stdout.allowSubmission.countDown();
      install.join(3_000L);
      shutdown.join(3_000L);

      assertFalse(install.isAlive());
      assertFalse(shutdown.isAlive());
      assertNull(installFailure.get());
      assertNull(shutdownFailure.get());
      assertEquals(1, stdout.submissionCount.get());
      assertEquals(1, stderr.submissionCount.get());
      assertEquals(1, ssh.closeCount.get());
      assertTrue(stdout.awaitTermination(3, TimeUnit.SECONDS));
      assertTrue(stderr.awaitTermination(3, TimeUnit.SECONDS));
    } finally {
      stdout.allowSubmission.countDown();
      stdout.shutdownNow();
      stderr.shutdownNow();
      install.join(3_000L);
      shutdown.join(3_000L);
    }
  }

  @Test
  void staleBindingNormalQuitUsesCapturedOutputAndCannotOverwriteReplacementState()
      throws Exception {
    for (boolean retiredLocal : List.of(false, true)) {
      for (boolean replacementLocal : List.of(false, true)) {
        assertStaleBindingExitDoesNotAffectReplacement(true, retiredLocal, replacementLocal);
      }
    }
  }

  @Test
  void staleBindingForceQuitDoesNotWriteOrOverwriteReplacementState() throws Exception {
    for (boolean retiredLocal : List.of(false, true)) {
      for (boolean replacementLocal : List.of(false, true)) {
        assertStaleBindingExitDoesNotAffectReplacement(false, retiredLocal, replacementLocal);
      }
    }
  }

  @Test
  void stoppedIconMutationSerializesWithSameObjectReaderRebind() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Menu previousMenu = LizzieFrame.menu;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    QuietExitLeelaz engine = new QuietExitLeelaz();
    Object stoppedIncarnation = engine.currentEngineIncarnation();
    EngineManager manager = new EngineManager(List.of(engine));
    BlockingStoppedIconMenu menu = allocate(BlockingStoppedIconMenu.class);
    menu.iconMutationEntered = new CountDownLatch(1);
    menu.allowIconMutation = new CountDownLatch(1);
    AtomicReference<Throwable> rebindFailure = new AtomicReference<>();
    CountDownLatch rebindStarted = new CountDownLatch(1);
    CountDownLatch rebindCompleted = new CountDownLatch(1);
    Thread rebind =
        new Thread(
            () -> {
              rebindStarted.countDown();
              try {
                rebindReader(engine);
              } catch (Throwable failure) {
                rebindFailure.set(failure);
              } finally {
                rebindCompleted.countDown();
              }
            },
            "same-object-icon-rebind");
    rebind.setDaemon(true);
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(engine);
      Lizzie.leelaz2 = null;
      LizzieFrame.menu = menu;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.started = true;
      engine.isLoaded = true;

      EngineManager.publishStoppedEngineIconIfCurrent(engine, stoppedIncarnation);
      assertTrue(menu.iconMutationEntered.await(2, TimeUnit.SECONDS));
      assertTrue(menu.mutationOnEdt);

      rebind.start();
      assertTrue(rebindStarted.await(2, TimeUnit.SECONDS));
      assertFalse(
          rebindCompleted.await(250, TimeUnit.MILLISECONDS),
          "same-object rebind must not cross the checked stopped-icon mutation");
      assertSame(stoppedIncarnation, engine.currentEngineIncarnation());

      menu.allowIconMutation.countDown();
      assertTrue(rebindCompleted.await(2, TimeUnit.SECONDS));
      assertNull(rebindFailure.get());
      assertFalse(stoppedIncarnation == engine.currentEngineIncarnation());
      SwingUtilities.invokeAndWait(() -> menu.changeEngineIcon(0, 1));
      assertEquals(1, menu.lastPrimaryMode, "the rebound runtime's icon must remain newest");
    } finally {
      menu.allowIconMutation.countDown();
      rebind.join(2_000L);
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      LizzieFrame.menu = previousMenu;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void enginePresentationLeasesIncarnationWithoutNestingSelectionState() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Menu previousMenu = LizzieFrame.menu;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PresentationLockOrderLeelaz engine =
        new PresentationLockOrderLeelaz(engineSelectionStateLock());
    EngineManager manager = new EngineManager(List.of(engine));
    SilentUpdateMenu menu = allocate(SilentUpdateMenu.class);
    try {
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(engine);
      Lizzie.leelaz2 = null;
      LizzieFrame.menu = menu;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.started = true;
      engine.isLoaded = true;
      Object incarnation = engine.currentEngineIncarnation();

      EngineManager.publishStoppedEngineIconIfCurrent(engine, incarnation);
      EngineManager.publishStartedEngineIconIfCurrent(engine, incarnation);
      EngineManager.publishReadyEngineIconIfCurrent(engine, incarnation);
      manager.publishReplacementEngineMenuStateIfCurrent(
          0, engine, incarnation, "Current engine", 2);
      SwingUtilities.invokeAndWait(() -> {});

      assertEquals(2, engine.runtimeUiLeaseChecks.get());
      assertEquals(2, engine.presentationLeaseChecks.get());
      assertFalse(
          engine.selectionLockHeldDuringLeaseClaim.get(),
          "engine presentation must not nest selection and endpoint lock acquisition");
    } finally {
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      LizzieFrame.menu = previousMenu;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  private static void assertStaleBindingExitDoesNotAffectReplacement(
      boolean normalQuit, boolean retiredLocal, boolean replacementLocal) throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Menu previousMenu = LizzieFrame.menu;
    EngineStartupStatus.Snapshot previousStartupStatus = Lizzie.engineStartupStatus.snapshot();
    QuietExitLeelaz engine = new QuietExitLeelaz();
    AssertionError expectedExitFailure =
        normalQuit ? null : new AssertionError("controlled stale force-close failure");
    RecordingSshController retiredSsh =
        retiredLocal ? null : new RecordingSshController(engine, true, expectedExitFailure);
    BlockingDestroyProcess retiredProcess =
        retiredLocal ? new BlockingDestroyProcess(expectedExitFailure) : null;
    RecordingSshController replacementSsh =
        replacementLocal ? null : new RecordingSshController(engine);
    RecordingDestroyProcess replacementProcess =
        replacementLocal ? new RecordingDestroyProcess() : null;
    ScheduledExecutorService retiredStdout = runningReaderExecutor();
    ScheduledExecutorService retiredStderr = runningReaderExecutor();
    ByteArrayOutputStream retiredBytes = new ByteArrayOutputStream();
    BufferedOutputStream retiredOutput = new BufferedOutputStream(retiredBytes);
    ByteArrayOutputStream replacementBytes = new ByteArrayOutputStream();
    Object retiredBinding =
        retiredLocal
            ? installLocalReaderBinding(
                engine, retiredProcess, retiredStdout, retiredStderr, retiredOutput)
            : installJavaSshReaderBinding(
                engine, retiredSsh, retiredStdout, retiredStderr, retiredOutput);
    java.util.concurrent.locks.ReentrantLock retirementFence =
        (java.util.concurrent.locks.ReentrantLock)
            getField(retiredBinding, "analysisOutputMutationLock");
    if (!normalQuit && retiredLocal) {
      // Model a graceful claimant that already owns transport close while forceQuit captures this
      // exact stubborn process. The later same-object rebind must remain untouched.
      setField(retiredBinding, "transportCloseClaimed", true);
    }
    Object retiredForegroundSample = installForegroundSampleSentinel(engine);
    AtomicReference<Throwable> exitFailure = new AtomicReference<>();
    AtomicReference<Throwable> rebindFailure = new AtomicReference<>();
    CountDownLatch rebindCompleted = new CountDownLatch(1);
    Thread rebind =
        new Thread(
            () -> {
              try {
                rebindReader(engine, replacementBytes);
              } catch (Throwable failure) {
                rebindFailure.set(failure);
              } finally {
                rebindCompleted.countDown();
              }
            },
            "same-object-exit-rebind");
    rebind.setDaemon(true);
    Object replacementForegroundSample = null;
    Thread exit =
        new Thread(
            () -> {
              try {
                if (normalQuit) {
                  engine.normalQuit();
                } else {
                  engine.forceQuit();
                }
              } catch (Throwable failure) {
                exitFailure.set(failure);
              }
            });
    boolean retirementFenceHeld = false;
    try {
      Lizzie.setPrimaryEngine(engine);
      Lizzie.leelaz2 = null;
      LizzieFrame.menu = allocate(SilentUpdateMenu.class);
      engine.started = true;
      engine.isLoaded = true;
      engine.isNormalEnd = false;
      engine.bindCurrentPrimaryEngineGeneration();
      Lizzie.engineStartupStatus.checking("replacement.still.starting", "controlled");
      retirementFence.lock();
      retirementFenceHeld = true;
      exit.start();
      assertTrue(
          awaitLockWaiter(retirementFence, exit, 3_000L),
          "the stale exit must reach the binding-scoped retirement fence");
      if (replacementLocal) {
        engine.useRemoteCompute = false;
        engine.useJavaSSH = false;
        setLeelazField(engine, "process", replacementProcess);
        setLeelazField(engine, "javaSSH", null);
      } else {
        engine.useRemoteCompute = false;
        engine.useJavaSSH = true;
        setLeelazField(engine, "process", null);
        setLeelazField(engine, "javaSSH", replacementSsh);
      }

      rebind.start();
      assertFalse(
          rebindCompleted.await(250, TimeUnit.MILLISECONDS),
          "a production rebind must wait for the exact old-runtime stop claim");
      retirementFence.unlock();
      retirementFenceHeld = false;
      assertTrue(
          (retiredLocal ? retiredProcess.cleanupEntered : retiredSsh.closeEntered)
              .await(3, TimeUnit.SECONDS));
      assertTrue(rebindCompleted.await(3, TimeUnit.SECONDS));
      assertNull(rebindFailure.get());
      Object replacementOutput = getLeelazField(engine, "outputStream");
      engine.started = true;
      engine.isLoaded = true;
      engine.isNormalEnd = false;
      replacementForegroundSample = installForegroundSampleSentinel(engine);
      assertFalse(retiredForegroundSample == replacementForegroundSample);
      (retiredLocal ? retiredProcess.allowCleanup : retiredSsh.allowClose).countDown();
      exit.join(3_000L);

      assertFalse(exit.isAlive());
      if (expectedExitFailure == null) {
        assertNull(exitFailure.get());
      } else {
        assertSame(expectedExitFailure, exitFailure.get());
      }
      if (retiredLocal) {
        assertEquals(normalQuit ? 1 : 0, retiredProcess.destroyCount.get());
        assertEquals(normalQuit ? 0 : 1, retiredProcess.forcibleDestroyCount.get());
      } else {
        assertEquals(1, retiredSsh.closeCount.get());
      }
      if (replacementLocal) {
        assertEquals(0, replacementProcess.destroyCount.get());
        assertEquals(0, replacementProcess.forcibleDestroyCount.get());
      } else {
        assertEquals(0, replacementSsh.closeCount.get());
      }
      assertTrue(retiredStdout.awaitTermination(3, TimeUnit.SECONDS));
      assertTrue(retiredStderr.awaitTermination(3, TimeUnit.SECONDS));
      assertSame(replacementOutput, getLeelazField(engine, "outputStream"));
      assertEquals(normalQuit ? "quit\n" : "", retiredBytes.toString(StandardCharsets.UTF_8));
      assertEquals("", replacementBytes.toString(StandardCharsets.UTF_8));
      assertSame(
          replacementForegroundSample,
          foregroundSample(engine),
          "stale remote cleanup must preserve replacement owner bookkeeping");
      assertTrue(engine.started);
      assertTrue(engine.isLoaded);
      assertFalse(engine.isNormalEnd);
      assertEquals(
          EngineStartupStatus.State.CHECKING,
          Lizzie.engineStartupStatus.snapshot().state,
          "stale shutdown must not publish READY for the rebound runtime");
    } finally {
      if (retirementFenceHeld) {
        retirementFence.unlock();
      }
      (retiredLocal ? retiredProcess.allowCleanup : retiredSsh.allowClose).countDown();
      exit.join(3_000L);
      rebind.join(3_000L);
      retiredStdout.shutdownNow();
      retiredStderr.shutdownNow();
      removeForegroundSample(engine);
      restoreStartupStatus(previousStartupStatus);
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      LizzieFrame.menu = previousMenu;
    }
  }

  @Test
  void normalQuitRemoteCleanupAttemptsTransportAndBothExecutorsAfterErrors() throws Exception {
    QuietExitLeelaz engine = new QuietExitLeelaz();
    AssertionError transportFailure = new AssertionError("controlled transport close failure");
    IllegalStateException stdoutFailure =
        new IllegalStateException("controlled stdout shutdown failure");
    AssertionError stderrFailure = new AssertionError("controlled stderr shutdown failure");
    RecordingTransport transport = new RecordingTransport(false, transportFailure);
    FailingShutdownExecutor stdout = new FailingShutdownExecutor(stdoutFailure);
    FailingShutdownExecutor stderr = new FailingShutdownExecutor(stderrFailure);
    BufferedOutputStream output = new BufferedOutputStream(new ByteArrayOutputStream());
    try {
      Object binding = installRemoteReaderBinding(engine, transport, stdout, stderr);
      setField(binding, "output", output);
      setLeelazField(engine, "outputStream", output);

      AssertionError thrown = assertThrows(AssertionError.class, engine::normalQuit);

      assertSame(transportFailure, thrown);
      assertEquals(1, transport.closeCount.get());
      assertEquals(1, stdout.shutdownCount.get());
      assertEquals(1, stderr.shutdownCount.get());
      assertEquals(2, thrown.getSuppressed().length);
      assertSame(stdoutFailure, thrown.getSuppressed()[0]);
      assertSame(stderrFailure, thrown.getSuppressed()[1]);
      assertNull(
          getLeelazField(engine, "outputStream"),
          "exact output cleanup must still run after transport/executor failures");
    } finally {
      stdout.cleanup();
      stderr.cleanup();
    }
  }

  @Test
  void normalQuitLocalCleanupDestroysProcessAfterStdoutShutdownError() throws Exception {
    QuietExitLeelaz engine = new QuietExitLeelaz();
    IllegalStateException stdoutFailure =
        new IllegalStateException("controlled local stdout shutdown failure");
    FailingShutdownExecutor stdout = new FailingShutdownExecutor(stdoutFailure);
    FailingShutdownExecutor stderr = new FailingShutdownExecutor(null);
    RecordingDestroyProcess process = new RecordingDestroyProcess();
    try {
      installLocalReaderBinding(engine, process, stdout, stderr, null);

      IllegalStateException thrown =
          assertThrows(IllegalStateException.class, engine::normalQuit);

      assertSame(stdoutFailure, thrown);
      assertEquals(1, stdout.shutdownCount.get());
      assertEquals(1, stderr.shutdownCount.get());
      assertEquals(1, process.destroyCount.get());
    } finally {
      stdout.cleanup();
      stderr.cleanup();
    }
  }

  @Test
  void forceQuitErrorsStillAttemptEveryCleanupAndClearExactOutput() throws Exception {
    QuietExitLeelaz engine = new QuietExitLeelaz();
    AssertionError transportFailure = new AssertionError("controlled force close failure");
    IllegalStateException stdoutFailure =
        new IllegalStateException("controlled force stdout shutdown failure");
    AssertionError stderrFailure = new AssertionError("controlled force stderr shutdown failure");
    RecordingTransport transport = new RecordingTransport(false, transportFailure);
    FailingShutdownExecutor stdout = new FailingShutdownExecutor(stdoutFailure);
    FailingShutdownExecutor stderr = new FailingShutdownExecutor(stderrFailure);
    BufferedOutputStream output = new BufferedOutputStream(new ByteArrayOutputStream());
    try {
      Object binding = installRemoteReaderBinding(engine, transport, stdout, stderr);
      setField(binding, "output", output);
      setLeelazField(engine, "outputStream", output);

      AssertionError thrown = assertThrows(AssertionError.class, engine::forceQuit);

      assertSame(transportFailure, thrown);
      assertEquals(1, transport.closeCount.get());
      assertEquals(1, stdout.shutdownCount.get());
      assertEquals(1, stderr.shutdownCount.get());
      assertEquals(2, thrown.getSuppressed().length);
      assertSame(stdoutFailure, thrown.getSuppressed()[0]);
      assertSame(stderrFailure, thrown.getSuppressed()[1]);
      assertNull(getLeelazField(engine, "outputStream"));
    } finally {
      stdout.cleanup();
      stderr.cleanup();
    }
  }

  @Test
  void exactClaimNotPonderingErrorDoesNotConsumeTransportCloseOwnership() throws Exception {
    FailingNotPonderingLeelaz engine = new FailingNotPonderingLeelaz();
    RecordingSshController ssh = new RecordingSshController(engine);
    Object incarnation = installJavaSshReaderBinding(engine, ssh, null, null);

    AssertionError thrown =
        assertThrows(
            AssertionError.class,
            () -> engine.normalQuitIfCurrentIncarnation(incarnation));
    assertSame(engine.failure, thrown);
    assertEquals(0, ssh.closeCount.get());

    engine.failNotPondering = false;
    assertTrue(engine.normalQuitIfCurrentIncarnation(incarnation));
    assertEquals(1, ssh.closeCount.get());
  }

  @Test
  void exactForceClaimIsNonProtocolIdempotentAndSingleOwner() throws Exception {
    NonProtocolForceLeelaz engine = new NonProtocolForceLeelaz();
    RecordingTransport transport = new RecordingTransport(false);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    BufferedOutputStream output = new BufferedOutputStream(bytes);
    Object binding = installRemoteReaderBinding(engine, transport, null, null);
    setField(binding, "output", output);
    setLeelazField(engine, "outputStream", output);

    Leelaz.ExactForceQuitClaim claim =
        engine.claimForceQuitIfCurrentIncarnation(binding);

    assertNotNull(claim);
    assertNull(engine.claimForceQuitIfCurrentIncarnation(binding));
    assertEquals(0, engine.notPonderingCount.get());
    claim.finish();
    claim.finish();

    assertEquals(0, engine.notPonderingCount.get());
    assertEquals(0, transport.closeCount.get());
    assertEquals(1, transport.abortCount.get());
    assertEquals("", bytes.toString(StandardCharsets.UTF_8));
    assertFalse(engine.forceQuitIfCurrentIncarnation(binding));
  }

  @Test
  void exactForceFinishesWhileGracefulQuitOutputIsBlocked() throws Exception {
    NonProtocolForceLeelaz engine = new NonProtocolForceLeelaz();
    BlockingQuitOutputStream blockedOutput = new BlockingQuitOutputStream();
    RecordingTransport transport = new RecordingTransport(false);
    transport.abortAction = blockedOutput::release;
    BufferedOutputStream output = new BufferedOutputStream(blockedOutput);
    Object binding = installRemoteReaderBinding(engine, transport, null, null);
    setField(binding, "output", output);
    setLeelazField(engine, "outputStream", output);
    Leelaz.ExactNormalQuitClaim graceful =
        engine.claimNormalQuitIfCurrentIncarnation(binding);
    assertNotNull(graceful);
    AtomicReference<Throwable> gracefulFailure = new AtomicReference<>();
    AtomicReference<Throwable> forceFailure = new AtomicReference<>();
    Thread gracefulThread =
        new Thread(
            () -> {
              try {
                graceful.finish();
              } catch (Throwable failure) {
                gracefulFailure.set(failure);
              }
            },
            "blocked-graceful-engine-quit");
    Thread forceThread = null;
    try {
      gracefulThread.start();
      assertTrue(blockedOutput.writeEntered.await(2, TimeUnit.SECONDS));
      Leelaz.ExactForceQuitClaim force =
          engine.claimForceQuitIfCurrentIncarnation(binding);
      assertNotNull(force);
      assertNull(engine.claimForceQuitIfCurrentIncarnation(binding));
      forceThread =
          new Thread(
              () -> {
                try {
                  force.finish();
                } catch (Throwable failure) {
                  forceFailure.set(failure);
                }
              },
              "exact-force-engine-quit");
      forceThread.start();
      forceThread.join(1_000L);

      assertFalse(forceThread.isAlive(), "force cleanup must not wait for graceful output");
      gracefulThread.join(2_000L);
      assertFalse(gracefulThread.isAlive());
      assertNull(forceFailure.get());
      assertNull(gracefulFailure.get());
      assertEquals(1, engine.notPonderingCount.get(), "only the graceful claim may stop pondering");
      assertEquals(1, transport.abortCount.get());
      assertEquals(1, transport.closeCount.get());
      assertEquals("quit\n", blockedOutput.bytes.toString(StandardCharsets.UTF_8));
    } finally {
      blockedOutput.release();
      if (forceThread != null) forceThread.join(2_000L);
      gracefulThread.join(2_000L);
    }
  }

  @Test
  void exactForceClaimClosesOnlyFrozenBindingAcrossRebind() throws Exception {
    NonProtocolForceLeelaz engine = new NonProtocolForceLeelaz();
    RecordingTransport retiredTransport = new RecordingTransport(false);
    RecordingTransport replacementTransport = new RecordingTransport(false);
    BufferedOutputStream retiredOutput =
        new BufferedOutputStream(new ByteArrayOutputStream());
    Object retiredBinding = installRemoteReaderBinding(engine, retiredTransport, null, null);
    setField(retiredBinding, "output", retiredOutput);
    setLeelazField(engine, "outputStream", retiredOutput);
    Leelaz.ExactForceQuitClaim claim =
        engine.claimForceQuitIfCurrentIncarnation(retiredBinding);
    assertNotNull(claim);

    setLeelazField(engine, "remoteTransport", replacementTransport);
    ByteArrayOutputStream replacementBytes = new ByteArrayOutputStream();
    rebindReader(engine, replacementBytes);
    Object replacementBinding = engine.currentEngineIncarnation();
    Object replacementOutput = getLeelazField(engine, "outputStream");
    engine.started = true;
    engine.isLoaded = true;

    assertNull(engine.claimForceQuitIfCurrentIncarnation(retiredBinding));
    claim.finish();
    claim.finish();

    assertFalse(retiredBinding == replacementBinding);
    assertSame(replacementBinding, engine.currentEngineIncarnation());
    assertSame(replacementOutput, getLeelazField(engine, "outputStream"));
    assertTrue(engine.started);
    assertTrue(engine.isLoaded);
    assertEquals(1, retiredTransport.abortCount.get());
    assertEquals(0, retiredTransport.closeCount.get());
    assertEquals(0, replacementTransport.abortCount.get());
    assertEquals(0, replacementTransport.closeCount.get());
    assertEquals("", replacementBytes.toString(StandardCharsets.UTF_8));
  }

  @Test
  void exactForceEscalatesLocalProcessAfterGracefulClaim() throws Exception {
    NonProtocolForceLeelaz engine = new NonProtocolForceLeelaz();
    RecordingDestroyProcess process = new RecordingDestroyProcess();
    setLeelazField(engine, "process", process);
    engine.useRemoteCompute = false;
    engine.useJavaSSH = false;
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    rebindReader(engine, bytes);
    Object binding = engine.currentEngineIncarnation();
    Leelaz.ExactNormalQuitClaim graceful =
        engine.claimNormalQuitIfCurrentIncarnation(binding);
    Leelaz.ExactForceQuitClaim force =
        engine.claimForceQuitIfCurrentIncarnation(binding);

    assertNotNull(graceful);
    assertNotNull(force, "graceful physical-close ownership must not consume force escalation");
    force.finish();
    graceful.finish();

    assertEquals(1, process.forcibleDestroyCount.get());
    assertEquals(1, process.destroyCount.get());
    assertEquals("quit\n", bytes.toString(StandardCharsets.UTF_8));
  }

  @Test
  void exactForceAggregatesAbortAndExecutorFailuresBeforeClearingOutput() throws Exception {
    NonProtocolForceLeelaz engine = new NonProtocolForceLeelaz();
    AssertionError abortFailure = new AssertionError("controlled exact abort failure");
    IllegalStateException stdoutFailure =
        new IllegalStateException("controlled exact force stdout failure");
    AssertionError stderrFailure = new AssertionError("controlled exact force stderr failure");
    RecordingTransport transport = new RecordingTransport(false, abortFailure);
    FailingShutdownExecutor stdout = new FailingShutdownExecutor(stdoutFailure);
    FailingShutdownExecutor stderr = new FailingShutdownExecutor(stderrFailure);
    BufferedOutputStream output = new BufferedOutputStream(new ByteArrayOutputStream());
    try {
      Object binding = installRemoteReaderBinding(engine, transport, stdout, stderr);
      setField(binding, "output", output);
      setLeelazField(engine, "outputStream", output);
      Leelaz.ExactForceQuitClaim claim =
          engine.claimForceQuitIfCurrentIncarnation(binding);
      assertNotNull(claim);

      AssertionError thrown = assertThrows(AssertionError.class, claim::finish);

      assertSame(abortFailure, thrown);
      assertEquals(0, transport.closeCount.get());
      assertEquals(1, transport.abortCount.get());
      assertEquals(1, stdout.shutdownCount.get());
      assertEquals(1, stderr.shutdownCount.get());
      assertEquals(2, thrown.getSuppressed().length);
      assertSame(stdoutFailure, thrown.getSuppressed()[0]);
      assertSame(stderrFailure, thrown.getSuppressed()[1]);
      assertNull(getLeelazField(engine, "outputStream"));
      claim.finish();
      assertEquals(1, transport.abortCount.get());
    } finally {
      stdout.cleanup();
      stderr.cleanup();
    }
  }

  @Test
  void exactClaimPreservesReboundForegroundSampleAcrossLocalRemoteCombinations()
      throws Exception {
    for (boolean retiredLocal : List.of(false, true)) {
      for (boolean replacementLocal : List.of(false, true)) {
        QuietExitLeelaz engine = new QuietExitLeelaz();
        RecordingDestroyProcess retiredProcess =
            retiredLocal ? new RecordingDestroyProcess() : null;
        RecordingTransport retiredTransport =
            retiredLocal ? null : new RecordingTransport(false);
        RecordingDestroyProcess replacementProcess =
            replacementLocal ? new RecordingDestroyProcess() : null;
        RecordingTransport replacementTransport =
            replacementLocal ? null : new RecordingTransport(false);
        Object retiredBinding =
            retiredLocal
                ? installLocalReaderBinding(engine, retiredProcess, null, null, null)
                : installRemoteReaderBinding(engine, retiredTransport, null, null);
        Object retiredSample = installForegroundSampleSentinel(engine);
        Leelaz.ExactNormalQuitClaim claim =
            engine.claimNormalQuitIfCurrentIncarnation(retiredBinding);
        assertNotNull(claim);

        if (replacementLocal) {
          engine.useRemoteCompute = false;
          engine.useJavaSSH = false;
          setLeelazField(engine, "process", replacementProcess);
          setLeelazField(engine, "remoteTransport", null);
        } else {
          engine.useRemoteCompute = true;
          engine.useJavaSSH = false;
          setLeelazField(engine, "process", null);
          setLeelazField(engine, "remoteTransport", replacementTransport);
        }
        rebindReader(engine);
        Object replacementSample = installForegroundSampleSentinel(engine);
        assertFalse(retiredSample == replacementSample);
        engine.started = true;
        engine.isLoaded = true;

        claim.finish();

        assertSame(
            replacementSample,
            foregroundSample(engine),
            "retiredLocal=" + retiredLocal + ", replacementLocal=" + replacementLocal);
        assertTrue(engine.started);
        assertTrue(engine.isLoaded);
        if (retiredLocal) {
          assertEquals(1, retiredProcess.destroyCount.get());
        } else {
          assertEquals(1, retiredTransport.closeCount.get());
        }
        if (replacementLocal) {
          assertEquals(0, replacementProcess.destroyCount.get());
          assertEquals(0, replacementProcess.forcibleDestroyCount.get());
        } else {
          assertEquals(0, replacementTransport.closeCount.get());
        }
        removeForegroundSample(engine);
      }
    }
  }

  @Test
  void quarantineAdmissionCannotMarkAReboundRuntimeUnavailable() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    BlockingMarkUnavailableLeelaz engine = new BlockingMarkUnavailableLeelaz();
    Object retiredIncarnation = engine.currentEngineIncarnation();
    AtomicReference<Runnable> quarantine = new AtomicReference<>();
    AtomicReference<Throwable> admissionFailure = new AtomicReference<>();
    Thread admission =
        new Thread(
            () -> {
              try {
                quarantine.set(
                    invokeQuarantineStaleInitialEngineIncarnation(
                        engine, retiredIncarnation, 7001L));
              } catch (Throwable failure) {
                admissionFailure.set(failure);
              }
            },
            "quarantine-admission-race");
    try {
      Lizzie.setPrimaryEngine(null);
      Lizzie.leelaz2 = null;
      engine.isLoaded = true;
      admission.start();
      assertTrue(engine.markUnavailableEntered.await(3, TimeUnit.SECONDS));

      rebindReader(engine);
      Object replacementIncarnation = engine.currentEngineIncarnation();
      engine.isLoaded = true;
      engine.allowMarkUnavailable.countDown();
      admission.join(3_000L);

      assertFalse(admission.isAlive());
      assertNull(admissionFailure.get());
      assertNull(quarantine.get());
      assertFalse(retiredIncarnation == replacementIncarnation);
      assertTrue(engine.isLoaded, "stale admission must not mark the rebound runtime unavailable");
      assertFalse(isFailedEngineQuarantined(engine));
    } finally {
      engine.allowMarkUnavailable.countDown();
      admission.join(3_000L);
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
    }
  }

  @Test
  void failedStopThreadAllocationConfigurationOrStartSettlesQuarantineExactlyOnce()
      throws Exception {
    for (String failureStage : List.of("allocation", "configuration", "start")) {
      Leelaz previousPrimary = Lizzie.leelaz;
      Leelaz previousSecondary = Lizzie.leelaz2;
      QuietExitLeelaz engine = new QuietExitLeelaz();
      RecordingSshController ssh = new RecordingSshController(engine);
      Object incarnation = installJavaSshReaderBinding(engine, ssh, null, null);
      AssertionError schedulingFailure =
          new AssertionError("controlled failed-stop " + failureStage + " failure");
      CountDownLatch configuredThreadGate = new CountDownLatch(1);
      AtomicReference<Thread> configuredThread = new AtomicReference<>();
      try {
        Lizzie.setPrimaryEngine(null);
        Lizzie.leelaz2 = null;
        engine.started = true;
        engine.isLoaded = true;
        Runnable stop =
            invokeQuarantineStaleInitialEngineIncarnation(engine, incarnation, 7002L);
        assertNotNull(stop);
        assertTrue(isFailedEngineQuarantined(engine));
        if (failureStage.equals("allocation")) {
          EngineManager.setFailedEngineStopThreadFactoryForTest(
              (ignored, name) -> {
                throw schedulingFailure;
              });
        } else if (failureStage.equals("configuration")) {
          EngineManager.setFailedEngineStopThreadFactoryForTest(
              (ignored, name) -> {
                Thread alreadyStarted =
                    new Thread(
                        () -> {
                          try {
                            configuredThreadGate.await();
                          } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                          }
                        },
                        name + "-configured");
                alreadyStarted.start();
                configuredThread.set(alreadyStarted);
                return alreadyStarted;
              });
        } else {
          EngineManager.setFailedEngineStopThreadFactoryForTest(
              (task, name) ->
                  new Thread(task, name) {
                    @Override
                    public synchronized void start() {
                      throw schedulingFailure;
                    }
                  });
        }

        invokeDispatchFailedEngineStop(stop, 7002L);

        assertFalse(isFailedEngineQuarantined(engine));
        assertEquals(1, ssh.closeCount.get());
        Runnable retry =
            invokeQuarantineStaleInitialEngineIncarnation(engine, incarnation, 7003L);
        assertNotNull(retry, "scheduling failure must not strand quarantine admission");
        retry.run();
        assertFalse(isFailedEngineQuarantined(engine));
        assertEquals(1, ssh.closeCount.get(), "the exact transport must settle only once");
      } finally {
        configuredThreadGate.countDown();
        if (configuredThread.get() != null) {
          configuredThread.get().join(3_000L);
        }
        EngineManager.setFailedEngineStopThreadFactoryForTest(null);
        Lizzie.setPrimaryEngine(previousPrimary);
        Lizzie.leelaz2 = previousSecondary;
      }
    }
  }

  @Test
  void failedStopPreClaimErrorStillClosesExactRuntimeAndReleasesQuarantine()
      throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    FailingNotPonderingLeelaz engine = new FailingNotPonderingLeelaz();
    RecordingSshController ssh = new RecordingSshController(engine);
    Object incarnation = installJavaSshReaderBinding(engine, ssh, null, null);
    try {
      Lizzie.setPrimaryEngine(null);
      Lizzie.leelaz2 = null;
      engine.started = true;
      engine.isLoaded = true;
      Runnable stop =
          invokeQuarantineStaleInitialEngineIncarnation(engine, incarnation, 7010L);
      assertNotNull(stop);
      assertTrue(isFailedEngineQuarantined(engine));

      stop.run();

      assertFalse(isFailedEngineQuarantined(engine));
      assertEquals(1, ssh.closeCount.get());
      assertFalse(engine.started);
      assertFalse(engine.isLoaded);
      assertSame(incarnation, engine.currentEngineIncarnation());
    } finally {
      EngineManager.setFailedEngineStopThreadFactoryForTest(null);
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
    }
  }

  @Test
  void failedStopSchedulerErrorStillClosesAfterPreClaimErrorAndKeepsPrimaryFailure()
      throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    FailingNotPonderingLeelaz engine = new FailingNotPonderingLeelaz();
    RecordingSshController ssh = new RecordingSshController(engine);
    Object incarnation = installJavaSshReaderBinding(engine, ssh, null, null);
    AssertionError schedulingFailure =
        new AssertionError("controlled failed-stop scheduling failure");
    try {
      Lizzie.setPrimaryEngine(null);
      Lizzie.leelaz2 = null;
      engine.started = true;
      engine.isLoaded = true;
      Runnable stop =
          invokeQuarantineStaleInitialEngineIncarnation(engine, incarnation, 7011L);
      assertNotNull(stop);
      EngineManager.setFailedEngineStopThreadFactoryForTest(
          (task, name) ->
              new Thread(task, name) {
                @Override
                public synchronized void start() {
                  throw schedulingFailure;
                }
              });

      invokeDispatchFailedEngineStop(stop, 7011L);

      assertFalse(isFailedEngineQuarantined(engine));
      assertEquals(1, ssh.closeCount.get());
      assertFalse(engine.started);
      assertFalse(engine.isLoaded);
      assertSame(incarnation, engine.currentEngineIncarnation());
      assertTrue(
          java.util.Arrays.stream(schedulingFailure.getSuppressed())
              .anyMatch(suppressed -> suppressed == engine.failure));
    } finally {
      EngineManager.setFailedEngineStopThreadFactoryForTest(null);
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
    }
  }

  @Test
  void failedStopSchedulingDoesNotRetireAnIncarnationThatRecoveredReady() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    QuietExitLeelaz engine = new QuietExitLeelaz();
    RecordingSshController ssh = new RecordingSshController(engine);
    Object incarnation = installJavaSshReaderBinding(engine, ssh, null, null);
    try {
      Lizzie.setPrimaryEngine(null);
      Lizzie.leelaz2 = null;
      engine.started = true;
      engine.isLoaded = true;
      Runnable stop =
          invokeQuarantineStaleInitialEngineIncarnation(engine, incarnation, 7004L);
      assertNotNull(stop);
      EngineManager.setFailedEngineStopThreadFactoryForTest(
          (task, name) ->
              new Thread(task, name) {
                @Override
                public synchronized void start() {
                  engine.isLoaded = true;
                  throw new AssertionError("controlled scheduling failure after late READY");
                }
              });

      invokeDispatchFailedEngineStop(stop, 7004L);

      assertFalse(isFailedEngineQuarantined(engine));
      assertEquals(0, ssh.closeCount.get());
      assertTrue(engine.started);
      assertTrue(engine.isLoaded);
      assertSame(incarnation, engine.currentEngineIncarnation());
    } finally {
      EngineManager.setFailedEngineStopThreadFactoryForTest(null);
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
    }
  }

  @Test
  void staleOrTerminatedBindingCannotInstallOrPublishReaderExecutors() throws Exception {
    QuietExitLeelaz engine = new QuietExitLeelaz();
    RecordingSshController retiredSsh = new RecordingSshController(engine);
    Object staleBinding = installJavaSshReaderBinding(engine, retiredSsh, null, null);
    ScheduledExecutorService replacementStdout = runningReaderExecutor();
    ScheduledExecutorService replacementStderr = runningReaderExecutor();
    Object replacementBinding =
        newJavaSshReaderBinding(
            new RecordingSshController(engine), replacementStdout, replacementStderr, 2L);
    RecordingSubmissionExecutor staleStdout = new RecordingSubmissionExecutor(false);
    RecordingSubmissionExecutor staleStderr = new RecordingSubmissionExecutor(false);
    RecordingSubmissionExecutor terminatedStdout = new RecordingSubmissionExecutor(false);
    RecordingSubmissionExecutor terminatedStderr = new RecordingSubmissionExecutor(false);
    try {
      setLeelazField(engine, "readerStreamBinding", replacementBinding);
      setLeelazField(engine, "executor", replacementStdout);
      setLeelazField(engine, "executorErr", replacementStderr);

      assertFalse(invokeStartReaderExecutors(engine, staleBinding, staleStdout, staleStderr));
      assertEquals(0, staleStdout.submissionCount.get());
      assertEquals(0, staleStderr.submissionCount.get());
      assertSame(replacementStdout, getLeelazField(engine, "executor"));
      assertSame(replacementStderr, getLeelazField(engine, "executorErr"));

      setField(replacementBinding, "terminated", true);
      assertFalse(
          invokeStartReaderExecutors(
              engine, replacementBinding, terminatedStdout, terminatedStderr));
      assertEquals(0, terminatedStdout.submissionCount.get());
      assertEquals(0, terminatedStderr.submissionCount.get());
      assertSame(replacementStdout, getLeelazField(engine, "executor"));
      assertSame(replacementStderr, getLeelazField(engine, "executorErr"));
      assertTrue(staleStdout.isShutdown());
      assertTrue(staleStderr.isShutdown());
      assertTrue(terminatedStdout.isShutdown());
      assertTrue(terminatedStderr.isShutdown());
    } finally {
      staleStdout.shutdownNow();
      staleStderr.shutdownNow();
      terminatedStdout.shutdownNow();
      terminatedStderr.shutdownNow();
      replacementStdout.shutdownNow();
      replacementStderr.shutdownNow();
    }
  }

  @Test
  void externalExitAndTerminalCleanupCloseEachExactTransportOnlyOnce() throws Exception {
    for (boolean remote : List.of(false, true)) {
      QuietExitLeelaz engine = new QuietExitLeelaz();
      RecordingSshController ssh = remote ? null : new RecordingSshController(engine, true);
      RecordingTransport transport = remote ? new RecordingTransport(true) : null;
      ScheduledExecutorService stdout = runningReaderExecutor();
      ScheduledExecutorService stderr = runningReaderExecutor();
      Object binding =
          remote
              ? installRemoteReaderBinding(engine, transport, stdout, stderr)
              : installJavaSshReaderBinding(engine, ssh, stdout, stderr);
      CountDownLatch closeEntered = remote ? transport.closeEntered : ssh.closeEntered;
      CountDownLatch allowClose = remote ? transport.allowClose : ssh.allowClose;
      AtomicInteger closeCount = remote ? transport.closeCount : ssh.closeCount;
      AtomicReference<Throwable> externalFailure = new AtomicReference<>();
      AtomicReference<Throwable> terminalFailure = new AtomicReference<>();
      Thread external =
          new Thread(
              () -> {
                try {
                  engine.shutdown();
                } catch (Throwable failure) {
                  externalFailure.set(failure);
                }
              });
      Thread terminal =
          new Thread(
              () -> {
                try {
                  invokeShutdownReaderTransport(engine, binding);
                } catch (Throwable failure) {
                  terminalFailure.set(failure);
                }
              });
      try {
        external.start();
        assertTrue(closeEntered.await(3, TimeUnit.SECONDS), "remote=" + remote);
        terminal.start();
        terminal.join(3_000L);
        assertFalse(terminal.isAlive(), "remote=" + remote);
        assertEquals(1, closeCount.get(), "remote=" + remote);
        allowClose.countDown();
        external.join(3_000L);
        assertFalse(external.isAlive(), "remote=" + remote);
        assertNull(externalFailure.get(), "remote=" + remote);
        assertNull(terminalFailure.get(), "remote=" + remote);
        assertEquals(1, closeCount.get(), "remote=" + remote);
        assertTrue(stdout.awaitTermination(3, TimeUnit.SECONDS), "remote=" + remote);
        assertTrue(stderr.awaitTermination(3, TimeUnit.SECONDS), "remote=" + remote);
      } finally {
        allowClose.countDown();
        external.join(3_000L);
        terminal.join(3_000L);
        stdout.shutdownNow();
        stderr.shutdownNow();
      }
    }
  }

  @Test
  void localGracefulCloseCanBeEscalatedByForceQuit() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Menu previousMenu = LizzieFrame.menu;
    QuietExitLeelaz engine = new QuietExitLeelaz();
    FallbackProcess process = new FallbackProcess();
    try {
      Lizzie.leelaz = engine;
      Lizzie.leelaz2 = null;
      LizzieFrame.menu = allocate(SilentUpdateMenu.class);
      setLeelazField(engine, "process", process);
      Method currentBinding = Leelaz.class.getDeclaredMethod("currentReaderStreamBinding");
      currentBinding.setAccessible(true);
      Object binding = currentBinding.invoke(engine);

      invokeShutdownReaderTransport(engine, binding);
      assertTrue(process.isAlive(), "the controlled process ignores graceful destroy");
      assertEquals(0, process.forcibleDestroyCount.get());

      engine.forceQuit();

      assertFalse(process.isAlive());
      assertEquals(1, process.forcibleDestroyCount.get());
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
      }
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      LizzieFrame.menu = previousMenu;
    }
  }

  @Test
  void foregroundEngineSwitchKeepsCurrentGameKomiBesideFrozenSnapshotRoute() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(current, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);

      BoardData snapshot = BoardData.empty(19, 19);
      snapshot.stones[Board.getIndex(3, 3)] = Stone.BLACK;
      BoardHistoryList history = new BoardHistoryList(snapshot);
      Stone[] afterMove = snapshot.stones.clone();
      afterMove[Board.getIndex(15, 15)] = Stone.WHITE;
      history.add(
          BoardData.move(
              afterMove,
              new int[] {15, 15},
              Stone.WHITE,
              true,
              new Zobrist(),
              1,
              new int[19 * 19],
              0,
              0,
              50,
              0));
      history.getGameInfo().setKomiNoMenu(6.5);
      RecordingSwitchBoard board = allocate(RecordingSwitchBoard.class);
      board.setHistory(history);
      Lizzie.board = board;

      current.started = true;
      current.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      target.komi = 5.5f;
      target.orikomi = 5.5f;
      current.onLifecycleReservation =
          () -> {
            history.getStart().getData().stones[Board.getIndex(3, 3)] = Stone.EMPTY;
            history.getData().lastMove = java.util.Optional.of(new int[] {0, 0});
            history.getGameInfo().setKomiNoMenu(7.5);
          };
      Lizzie.leelaz = current;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);

      assertEquals(7.5, history.getGameInfo().getKomi());
      assertEquals(7.5f, target.komi);
      assertTrue(target.commands.contains("komi 7.5"));
      assertFalse(target.commands.contains("komi 5.5"));
      assertNotNull(manager.synchronization);
      assertThrows(PreparedRestoreObserved.class, manager.synchronization::run);
      assertTrue(board.preparedRestoreReceived);
      assertTrue(target.loadedSgf.contains("KM[6.5]"));
      assertTrue(target.loadedSgf.contains("AB[dd]"));
      assertTrue(target.commands.contains("play W Q4"));
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void foregroundEngineSwitchFollowsKomiThatUserChoseBeforeExecution() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousBoardWidth = Board.boardWidth;
    int previousBoardHeight = Board.boardHeight;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    PreparedRestoreBoard board = fallbackRestoreBoard();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(current, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = board;
      Board.boardWidth = 19;
      Board.boardHeight = 19;
      board.getHistory().getGameInfo().setKomiNoMenu(6.5);
      current.started = true;
      current.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      target.width = 19;
      target.height = 19;
      target.oriWidth = 19;
      target.oriHeight = 19;
      target.orikomi = 7.5f;
      target.komi = 6.5f;
      current.onLifecycleReservation = board.getHistory().getGameInfo()::changeKomi;
      Lizzie.leelaz = current;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);

      assertEquals(6.5, board.getHistory().getGameInfo().getKomi());
      assertEquals(6.5f, target.komi);
      assertTrue(target.commands.contains("komi 6.5"));
      assertFalse(target.commands.contains("komi 7.5"));
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Board.boardWidth = previousBoardWidth;
      Board.boardHeight = previousBoardHeight;
    }
  }

  @Test
  void pkStartCapturesPreparedRestoreBeforePreRestoreCommands() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    BoardHistoryList history = board.getHistory();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.started = true;
      engine.isLoaded = true;
      engine.isKatago = true;
      engine.width = 19;
      engine.height = 19;
      engine.komi = 7.5f;
      engine.orikomi = 7.5f;
      engine.mutateOnFirstCommand = () -> mutateHistory(history);
      engine.onLifecycleReservation = () -> history.getGameInfo().setKomiNoMenu(7.5);

      new EngineManager(List.of(engine)).startEngineForPk(0);

      assertTrue(board.restoreCompleted.await(2, TimeUnit.SECONDS));
      assertTrue(board.preparedRestoreReceived);
      assertFalse(board.genericRestoreReceived);
      assertTrue(board.engineGameInitialization);
      assertTrue(engine.loadedSgf.contains("AB[dd]"));
      assertTrue(engine.loadedSgf.contains("KM[6.5]"));
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkRestartCatchesUpNavigationBeforeFinalFenceAndAnalysis() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard(2);
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.isLoaded = true;
      engine.blockRestore = true;
      engine.deferBoardSynchronizationCompletion = true;
      new EngineManager(List.of(engine)).restartEngineForPk(0);

      assertTrue(engine.restoreEntered.await(2, TimeUnit.SECONDS));
      assertTrue(board.nextMove(false));
      engine.allowRestore.countDown();
      assertTrue(board.restoreCompleted.await(2, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (engine.restoreCount < 2 && System.nanoTime() < deadline) {
        Thread.sleep(10L);
      }
      assertTrue(engine.restoreCount >= 2, "navigation must trigger a PK catch-up restore");
      assertEquals(0, engine.ponderCount, "analysis waits for the final response fence");
      long fenceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (engine.pendingBoardSynchronizationCompletion == null
          && System.nanoTime() < fenceDeadline) {
        Thread.sleep(10L);
      }
      assertNotNull(engine.pendingBoardSynchronizationCompletion);
      engine.pendingBoardSynchronizationCompletion.run();
      assertEquals(1, engine.ponderCount, "PK analysis starts after the final fence");
    } finally {
      engine.allowRestore.countDown();
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkStartCatchesUpNavigationDuringFinalFenceBeforePublishingCompletion()
      throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard(2);
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.started = true;
      engine.isLoaded = true;
      engine.width = 19;
      engine.height = 19;
      engine.deferBoardSynchronizationCompletion = true;
      EngineManager manager = new EngineManager(List.of(engine));

      EngineManager.PkEngineSynchronization completion =
          manager.startEngineForPkSynchronization(0);

      assertTrue(board.restoreCompleted.await(2, TimeUnit.SECONDS));
      assertTrue(engine.isLoaded(), "engine readiness precedes lifecycle convergence");
      assertFalse(completion.isComplete(), "PK workflow must remain gated on the final fence");
      long firstFenceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (engine.pendingBoardSynchronizationCompletion == null
          && System.nanoTime() < firstFenceDeadline) {
        Thread.sleep(10L);
      }
      Runnable firstFence = engine.pendingBoardSynchronizationCompletion;
      assertNotNull(firstFence);

      assertTrue(board.nextMove(false));
      firstFence.run();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while ((engine.restoreCount < 2
              || engine.pendingBoardSynchronizationCompletion == firstFence)
          && System.nanoTime() < deadline) {
        Thread.sleep(10L);
      }
      assertTrue(engine.restoreCount >= 2, "fence-time navigation must trigger catch-up");
      assertFalse(completion.isComplete(), "completion waits for the catch-up response fence");

      Runnable catchUpFence = engine.pendingBoardSynchronizationCompletion;
      assertNotNull(catchUpFence);
      assertTrue(catchUpFence != firstFence);
      catchUpFence.run();
      assertTrue(completion.await());
      Leelaz.ExclusiveGtpLifecycleReservation reservation =
          engine.beginExclusiveGtpLifecycleReservation();
      assertNotNull(reservation, "completion publishes only after endpoint claims are released");
      reservation.close();
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkStartFailureLeavesPreGameOnlyAfterBothOwnersSettle() throws Exception {
    LizzieFrame previousFrame = Lizzie.frame;
    try {
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      EngineManager manager = new EngineManager(List.of());
      EngineManager.PkEngineSynchronization black =
          manager.startEngineForPkSynchronization(-1);
      EngineManager.PkEngineSynchronization white =
          manager.startEngineForPkSynchronization(-1);

      assertFalse(manager.finishPkEngineSynchronizations(black, white));

      assertFalse(EngineManager.hasActiveEngineGameTransaction());
      assertTrue(black.isComplete());
      assertTrue(white.isComplete());
    } finally {
      Lizzie.frame = previousFrame;
    }
  }

  @Test
  void pkStartSynchronousFailureStillSettlesBothOwnersAndLeavesPreGame()
      throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    GtpConsolePane previousGtpConsole = Lizzie.gtpConsole;
    Config previousConfig = Lizzie.config;
    PkRestoreLeelaz failing = new PkRestoreLeelaz();
    PkRestoreLeelaz healthy = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.gtpConsole = allocate(SilentGtpConsole.class);
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = failing;
      Lizzie.board = board;
      failing.started = true;
      failing.isLoaded = true;
      failing.width = 19;
      failing.height = 19;
      failing.mutateOnFirstCommand =
          () -> {
            throw new IllegalStateException("controlled synchronous PK start failure");
          };
      healthy.started = true;
      healthy.isLoaded = true;
      healthy.width = 19;
      healthy.height = 19;
      EngineManager manager = new EngineManager(List.of(failing, healthy));

      EngineManager.PkEngineSynchronization black =
          manager.startEngineForPkSynchronization(0);
      EngineManager.PkEngineSynchronization white =
          manager.startEngineForPkSynchronization(1);

      assertFalse(manager.finishPkEngineSynchronizations(black, white));
      assertTrue(black.isComplete());
      assertTrue(white.isComplete());
      assertFalse(EngineManager.hasActiveEngineGameTransaction());
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.gtpConsole = previousGtpConsole;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void pkStartRestoresTheFrozenTargetWhenCatalogChangesAfterReservation() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz target = new PkRestoreLeelaz();
    PkRestoreLeelaz replacement = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    EngineManager manager = new EngineManager(new ArrayList<>(List.of(target)));
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = target;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      target.started = true;
      target.isLoaded = true;
      target.width = 19;
      target.height = 19;
      target.onLifecycleReservation = () -> manager.engineList.set(0, replacement);

      manager.startEngineForPk(0);

      assertTrue(board.restoreCompleted.await(2, TimeUnit.SECONDS));
      assertEquals(1, target.restoreCount);
      assertTrue(target.loadedSgf.contains("AB[dd]"));
      assertTrue(target.loadedSgf.contains("KM[6.5]"));
      assertEquals(0, replacement.restoreCount);
      assertTrue(replacement.loadedSgf.isEmpty());
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkStartCompletionClaimExcludesCapturedMirrorWithoutRoundReservation() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz previousMirror = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PkRestoreLeelaz capturedMirror = new PkRestoreLeelaz();
    PkRestoreLeelaz laterMirror = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.leelaz2 = capturedMirror;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.started = true;
      engine.isLoaded = true;
      engine.width = 19;
      engine.height = 19;
      engine.resolvedMirrors = List.of(capturedMirror, laterMirror);
      engine.blockRestore = true;

      new EngineManager(List.of(engine)).startEngineForPk(0);

      assertTrue(engine.restoreEntered.await(2, TimeUnit.SECONDS));
      assertFalse(capturedMirror.hasExclusiveGtpLifecycleTransitionForTest());
      assertNull(capturedMirror.beginExclusiveGtpLifecycleReservation());
      Leelaz.ExclusiveGtpLifecycleReservation unrelatedMirrorReservation =
          laterMirror.beginExclusiveGtpLifecycleReservation();
      assertNotNull(unrelatedMirrorReservation);
      unrelatedMirrorReservation.close();
      engine.allowRestore.countDown();
      assertTrue(board.restoreCompleted.await(2, TimeUnit.SECONDS));
      awaitReservationReleased(engine);
      awaitReservationReleased(capturedMirror);
      assertFalse(engine.hasExclusiveGtpWorkInProgress());
      assertFalse(capturedMirror.hasExclusiveGtpWorkInProgress());
    } finally {
      engine.allowRestore.countDown();
      Lizzie.leelaz = previousEngine;
      Lizzie.leelaz2 = previousMirror;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkStartFallbackUsesCapturedBoardRouteWhenAsyncRestoreRuns() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PreparedRestoreBoard capturedBoard = fallbackRestoreBoard();
    PreparedRestoreBoard liveBoard = preparedRestoreBoard();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.board = capturedBoard;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.started = true;
      engine.isLoaded = false;
      engine.width = 19;
      engine.height = 19;

      new EngineManager(List.of(engine)).startEngineForPk(0);

      Lizzie.board = liveBoard;
      engine.isLoaded = true;
      assertTrue(capturedBoard.restoreCompleted.await(2, TimeUnit.SECONDS));
      assertFalse(capturedBoard.genericRestoreReceived);
      assertFalse(liveBoard.genericRestoreReceived);
      assertFalse(liveBoard.preparedRestoreReceived);
      assertTrue(capturedBoard.rootRestoreReceived);
    } finally {
      engine.isLoaded = true;
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkRestartCapturesPreparedRestoreBeforeEngineStart() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    BoardHistoryList history = board.getHistory();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.isKatago = true;
      engine.width = 19;
      engine.height = 19;
      engine.komi = 7.5f;
      engine.orikomi = 7.5f;
      engine.mutateOnStart = () -> mutateHistory(history);
      engine.onLifecycleReservation = () -> history.getGameInfo().setKomiNoMenu(7.5);
      engine.readyAfterStart = false;

      new EngineManager(List.of(engine)).restartEngineForPk(0);

      assertTrue(engine.startCompleted.await(2, TimeUnit.SECONDS));
      engine.isLoaded = true;
      assertTrue(board.restoreCompleted.await(2, TimeUnit.SECONDS));
      assertTrue(board.preparedRestoreReceived);
      assertFalse(board.genericRestoreReceived);
      assertTrue(engine.loadedSgf.contains("AB[dd]"));
      assertTrue(engine.loadedSgf.contains("KM[6.5]"));
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkRestartUsesFrozenTargetWhenCatalogSlotChangesAfterReservation() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz target = new PkRestoreLeelaz();
    PkRestoreLeelaz replacement = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    EngineManager manager = new EngineManager(new ArrayList<>(List.of(target)));
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = target;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      target.width = 19;
      target.height = 19;
      target.onLifecycleReservation = () -> manager.engineList.set(0, replacement);

      manager.restartEngineForPk(0);

      assertTrue(target.startCompleted.await(2, TimeUnit.SECONDS));
      assertFalse(replacement.startCompleted.await(100, TimeUnit.MILLISECONDS));
      assertTrue(board.restoreCompleted.await(2, TimeUnit.SECONDS));
      assertTrue(board.preparedRestoreReceived);
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkStartRestoreFailureReleasesReservationWithoutChangingEngineStatePolicy() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.started = true;
      engine.isLoaded = true;
      engine.width = 19;
      engine.height = 19;
      engine.failRestore = true;

      new EngineManager(List.of(engine)).startEngineForPk(0);

      assertTrue(engine.restoreFailure.await(2, TimeUnit.SECONDS));
      awaitEngineUnavailable(engine);
      assertFalse(engine.isLoaded());
      assertFalse(engine.hasUnrestoredReadBoardGmaState());
      assertFalse(engine.hasExclusiveGtpWorkInProgress());
      Leelaz.EngineModeReservation ordinaryReservation = engine.beginEngineModeReservation();
      assertNotNull(ordinaryReservation);
      ordinaryReservation.close();
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkRestartRestoreFailureReleasesReservationWithoutChangingEngineStatePolicy()
      throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.width = 19;
      engine.height = 19;
      engine.failRestore = true;

      new EngineManager(List.of(engine)).restartEngineForPk(0);

      assertTrue(engine.startCompleted.await(2, TimeUnit.SECONDS));
      assertTrue(engine.restoreFailure.await(2, TimeUnit.SECONDS));
      awaitEngineUnavailable(engine);
      assertFalse(engine.isLoaded());
      assertFalse(engine.hasUnrestoredReadBoardGmaState());
      assertFalse(engine.hasExclusiveGtpWorkInProgress());
      Leelaz.EngineModeReservation ordinaryReservation = engine.beginEngineModeReservation();
      assertNotNull(ordinaryReservation);
      ordinaryReservation.close();
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkRestartHoldsReservationWhileBlockedRestoreSettlesAsFailure() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz previousMirror = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PkRestoreLeelaz mirror = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.leelaz2 = mirror;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.width = 19;
      engine.height = 19;
      engine.failRestore = true;
      engine.blockRestore = true;
      engine.resolvedMirrors = List.of(mirror);

      new EngineManager(List.of(engine)).restartEngineForPk(0);

      assertTrue(engine.startCompleted.await(2, TimeUnit.SECONDS));
      engine.isLoaded = true;
      assertTrue(engine.restoreEntered.await(2, TimeUnit.SECONDS));
      assertNull(engine.beginExclusiveGtpLifecycleReservation());
      assertFalse(mirror.hasExclusiveGtpLifecycleTransitionForTest());
      assertNull(mirror.beginExclusiveGtpLifecycleReservation());
      engine.allowRestore.countDown();
      assertTrue(engine.restoreFailure.await(2, TimeUnit.SECONDS));
      awaitEngineUnavailable(engine);
      assertFalse(engine.hasUnrestoredReadBoardGmaState());
      assertFalse(engine.hasExclusiveGtpWorkInProgress());
      Leelaz.EngineModeReservation ordinaryReservation = engine.beginEngineModeReservation();
      assertNotNull(ordinaryReservation);
      ordinaryReservation.close();
    } finally {
      engine.allowRestore.countDown();
      Lizzie.leelaz = previousEngine;
      Lizzie.leelaz2 = previousMirror;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void pkStartAdmissionConflictUsesLeaseUiInsteadOfLeakingException() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    PkRestoreLeelaz engine = new PkRestoreLeelaz();
    PreparedRestoreBoard board = preparedRestoreBoard();
    Leelaz.EngineModeReservation reservation = null;
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.leelaz = engine;
      Lizzie.board = board;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      engine.started = true;
      engine.isLoaded = true;
      reservation = engine.beginEngineModeReservation();
      assertNotNull(reservation);

      LeaseConflictEngineManager manager = new LeaseConflictEngineManager(List.of(engine));
      assertDoesNotThrow(() -> manager.startEngineForPk(0));
      assertEquals(1, manager.leaseConflictCount);
      assertFalse(board.restoreCompleted.await(50, TimeUnit.MILLISECONDS));
    } finally {
      if (reservation != null) {
        reservation.close();
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void engineSwitchBindsTargetAndKomiToOneHistoryInstance() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(current, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);

      BoardHistoryList capturedHistory = historyWithStone(3, 3, 6.5);
      capturedHistory.add(moveNode(15, 15, Stone.WHITE, true, 1));
      BoardHistoryList replacementHistory = historyWithStone(0, 0, 7.5);
      replacementHistory.add(moveNode(0, 1, Stone.WHITE, true, 1));
      HistorySwapBoard board = allocate(HistorySwapBoard.class);
      board.firstHistory = capturedHistory;
      board.secondHistory = replacementHistory;
      Lizzie.board = board;

      current.started = true;
      current.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      Lizzie.leelaz = current;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);

      assertNotNull(manager.synchronization);
      assertThrows(PreparedRestoreObserved.class, manager.synchronization::run);
      assertTrue(target.loadedSgf.contains("AB[dd]"));
      assertTrue(target.loadedSgf.contains("KM[6.5]"));
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  private static BoardHistoryList historyWithStone(int x, int y, double komi) {
    BoardData snapshot = BoardData.empty(19, 19);
    snapshot.stones[Board.getIndex(x, y)] = Stone.BLACK;
    BoardHistoryList history = new BoardHistoryList(snapshot);
    history.getGameInfo().setKomiNoMenu(komi);
    return history;
  }

  private static BoardData moveNode(
      int x, int y, Stone color, boolean blackToPlay, int moveNumber) {
    Stone[] stones = new Stone[19 * 19];
    java.util.Arrays.fill(stones, Stone.EMPTY);
    stones[Board.getIndex(x, y)] = color;
    return BoardData.move(
        stones,
        new int[] {x, y},
        color,
        blackToPlay,
        new Zobrist(),
        moveNumber,
        new int[19 * 19],
        0,
        0,
        50,
        0);
  }

  private static PreparedRestoreBoard preparedRestoreBoard() throws Exception {
    return preparedRestoreBoard(0);
  }

  private static PreparedRestoreBoard preparedRestoreBoard(int moveCount) throws Exception {
    BoardData snapshot = BoardData.empty(19, 19);
    snapshot.stones[Board.getIndex(3, 3)] = Stone.BLACK;
    BoardHistoryList history = new BoardHistoryList(snapshot);
    history.getGameInfo().setKomiNoMenu(6.5);
    for (int move = 1; move <= moveCount; move++) {
      Stone color = move % 2 == 1 ? Stone.BLACK : Stone.WHITE;
      history.add(moveNode(3 + move, 3, color, color != Stone.BLACK, move));
    }
    history.toStart();
    PreparedRestoreBoard board = allocate(PreparedRestoreBoard.class);
    board.restoreCompleted = new CountDownLatch(1);
    board.setHistory(history);
    return board;
  }


  private static PreparedRestoreBoard fallbackRestoreBoard() throws Exception {
    BoardHistoryList history = new BoardHistoryList(BoardData.empty(19, 19));
    PreparedRestoreBoard board = allocate(PreparedRestoreBoard.class);
    board.restoreCompleted = new CountDownLatch(1);
    board.setHistory(history);
    return board;
  }

  private static void mutateHistory(BoardHistoryList history) {
    history.getStart().getData().stones[Board.getIndex(3, 3)] = Stone.EMPTY;
    history.getGameInfo().setKomiNoMenu(7.5);
  }

  @Test
  void mainSwitchRejectsUnrelatedSecondaryLifecycleBeforeMirrorRestore() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz previousMirror = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz secondary = new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(current, target));
    AtomicReference<Leelaz.EngineModeReservation> secondaryReservation = new AtomicReference<>();
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);

      BoardData snapshot = BoardData.empty(19, 19);
      snapshot.stones[Board.getIndex(3, 3)] = Stone.BLACK;
      BoardHistoryList history = new BoardHistoryList(snapshot);
      Stone[] afterMove = snapshot.stones.clone();
      afterMove[Board.getIndex(15, 15)] = Stone.WHITE;
      history.add(
          BoardData.move(
              afterMove,
              new int[] {15, 15},
              Stone.WHITE,
              true,
              new Zobrist(),
              1,
              new int[19 * 19],
              0,
              0,
              50,
              0));
      RecordingSwitchBoard board = allocate(RecordingSwitchBoard.class);
      board.setHistory(history);
      Lizzie.board = board;

      current.started = true;
      current.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      secondary.started = true;
      secondary.isLoaded = true;
      setLeelazField(
          secondary, "outputStream", new BufferedOutputStream(new ByteArrayOutputStream()));
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      current.onLifecycleReservation =
          () -> secondaryReservation.set(secondary.beginEngineModeReservation());

      manager.switchEngine(1, true);

      assertNotNull(manager.synchronization);
      assertThrows(IllegalStateException.class, manager.synchronization::run);
      assertNotNull(secondaryReservation.get());
      assertTrue(secondary.hasExclusiveGtpWorkInProgress());
      assertTrue(target.loadedSgf.isEmpty());
      assertTrue(secondary.loadedSgf.isEmpty());
      assertTrue(target.commands.stream().noneMatch(command -> command.startsWith("play ")));
      assertTrue(secondary.commands.stream().noneMatch(command -> command.startsWith("play ")));
      secondaryReservation.get().close();
      secondaryReservation.set(null);
      assertFalse(secondary.hasExclusiveGtpWorkInProgress());
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      if (secondaryReservation.get() != null) {
        secondaryReservation.get().close();
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.leelaz2 = previousMirror;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void mainSwitchRestoresFrozenMirrorAndTargetWithoutCompetingLifecycle() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz previousMirror = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz secondary = new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(current, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);

      BoardData snapshot = BoardData.empty(19, 19);
      snapshot.stones[Board.getIndex(3, 3)] = Stone.BLACK;
      BoardHistoryList history = new BoardHistoryList(snapshot);
      Stone[] afterMove = snapshot.stones.clone();
      afterMove[Board.getIndex(15, 15)] = Stone.WHITE;
      history.add(
          BoardData.move(
              afterMove,
              new int[] {15, 15},
              Stone.WHITE,
              true,
              new Zobrist(),
              1,
              new int[19 * 19],
              0,
              0,
              50,
              0));
      RecordingSwitchBoard board = allocate(RecordingSwitchBoard.class);
      board.setHistory(history);
      Lizzie.board = board;

      current.started = true;
      current.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      secondary.started = true;
      secondary.isLoaded = true;
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);

      assertNotNull(manager.synchronization);
      assertThrows(PreparedRestoreObserved.class, manager.synchronization::run);
      assertTrue(target.loadedSgf.contains("AB[dd]"));
      assertTrue(secondary.loadedSgf.contains("AB[dd]"));
      assertTrue(target.commands.stream().anyMatch(command -> command.startsWith("play ")));
      assertTrue(secondary.commands.stream().anyMatch(command -> command.startsWith("play ")));
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.leelaz2 = previousMirror;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void configurationSwitchRejectsPreExistingMirrorReservationBeforeAnySwitchWork()
      throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz previousMirror = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    Leelaz current = new Leelaz("");
    Leelaz target = new Leelaz("");
    Leelaz mirror = new Leelaz("");
    DeferredSwitchEngineManager manager =
        new DeferredSwitchEngineManager(List.of(current, target));
    Leelaz.EngineModeReservation mirrorReservation = null;
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;

      BoardData snapshot = BoardData.empty(19, 19);
      snapshot.stones[Board.getIndex(3, 3)] = Stone.BLACK;
      Board board = allocate(Board.class);
      board.setHistory(new BoardHistoryList(snapshot));
      Lizzie.board = board;

      Lizzie.leelaz = current;
      Lizzie.leelaz2 = mirror;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      mirrorReservation = mirror.beginEngineModeReservation();
      assertNotNull(mirrorReservation);

      assertFalse(manager.switchEngineIfAvailable(1, true));

      assertEquals(0, manager.switchCount);
      assertEquals(0, manager.conflictCount);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
      assertTrue(mirror.hasExclusiveGtpWorkInProgress());
    } finally {
      if (mirrorReservation != null) {
        mirrorReservation.close();
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.leelaz2 = previousMirror;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }


  @Test
  void unresponsiveRemoteAnalysisRestartsAndRestoresThroughExistingLifecycle() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    TrackingRestartLeelaz engine = new TrackingRestartLeelaz();
    engine.useRemoteCompute = true;
    engine.started = true;
    engine.processDead = true;
    engine.Pondering();
    EngineManager manager = new EngineManager(List.of(engine));
    try {
      Lizzie.leelaz = engine;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.restartUnresponsiveRemoteEngine(engine);

      assertTrue(engine.restartCompleted.await(2, TimeUnit.SECONDS));
      assertEquals(1, engine.restartCount);
    } finally {
      Lizzie.leelaz = previousEngine;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void disconnectedRemoteSessionRestartsEvenWhenOrdinaryPonderIsNotActive() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    TrackingRestartLeelaz engine = new TrackingRestartLeelaz();
    engine.useRemoteCompute = true;
    engine.started = true;
    engine.processDead = true;
    EngineManager manager = new EngineManager(List.of(engine));
    try {
      Lizzie.leelaz = engine;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.restartUnresponsiveRemoteEngine(engine);

      assertTrue(engine.restartCompleted.await(2, TimeUnit.SECONDS));
      assertEquals(1, engine.restartCount);
    } finally {
      Lizzie.leelaz = previousEngine;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void automaticJavaSshRestartDoesNotClearQuarantinedGmaState() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    TrackingRestartLeelaz engine = new TrackingRestartLeelaz();
    engine.useJavaSSH = true;
    engine.javaSSHClosed = true;
    endedAfterAMinute(engine);
    assertTrue(engine.endedByItselfAfterWorking());
    setEngineStateUnrestored(engine, true);
    EngineManager manager = new EngineManager(List.of(engine));
    try {
      Lizzie.leelaz = engine;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      invokeCheckEngineAlive(manager);

      assertEquals(0, engine.restartCount);
      assertTrue(engine.hasUnrestoredReadBoardGmaState());
    } finally {
      Lizzie.leelaz = previousEngine;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void automaticProcessRestartDoesNotRaceAnActiveGmaReservation() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    TrackingRestartLeelaz engine = new TrackingRestartLeelaz();
    engine.processDead = true;
    endedAfterAMinute(engine);
    assertTrue(engine.endedByItselfAfterWorking());
    Leelaz.EngineModeReservation reservation = engine.beginEngineModeReservation();
    setReadBoardGmaReservation(engine, reservation);
    EngineManager manager = new EngineManager(List.of(engine));
    try {
      Lizzie.leelaz = engine;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      invokeCheckEngineAlive(manager);

      assertEquals(0, engine.restartCount);
    } finally {
      setReadBoardGmaReservation(engine, null);
      reservation.close();
      Lizzie.leelaz = previousEngine;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void automaticProcessRestartLosesTheRaceWhenGmaReservesBeforeRestartDispatch() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    TrackingRestartLeelaz engine = new TrackingRestartLeelaz();
    engine.processDead = true;
    endedAfterAMinute(engine);
    engine.blockProcessDeadCheck = true;
    EngineManager manager = new EngineManager(List.of(engine));
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread checkThread =
        new Thread(
            () -> {
              try {
                invokeCheckEngineAlive(manager);
              } catch (Throwable ex) {
                failure.set(ex);
              }
            });
    Leelaz.EngineModeReservation reservation = null;
    try {
      Lizzie.leelaz = engine;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      checkThread.start();
      assertTrue(engine.processDeadCheckEntered.await(1, TimeUnit.SECONDS));
      reservation = engine.beginEngineModeReservation();
      assertNotNull(reservation);
      setReadBoardGmaReservation(engine, reservation);

      engine.releaseProcessDeadCheck.countDown();
      checkThread.join(1000L);

      assertFalse(checkThread.isAlive());
      assertEquals(null, failure.get());
      assertEquals(0, engine.restartCount);
    } finally {
      engine.releaseProcessDeadCheck.countDown();
      checkThread.join(1000L);
      setReadBoardGmaReservation(engine, null);
      if (reservation != null) {
        reservation.close();
      }
      Lizzie.leelaz = previousEngine;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void remoteAutomaticRestartHandsItsReservationToTheBoardRestore() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    TrackingRestartLeelaz engine = new TrackingRestartLeelaz();
    engine.processDead = true;
    endedAfterAMinute(engine);
    engine.useRemoteCompute = true;
    engine.blockSecondProcessDeadCheck = true;
    EngineManager manager = new EngineManager(List.of(engine));
    Leelaz.EngineModeReservation competingReservation = null;
    try {
      Lizzie.leelaz = engine;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      invokeCheckEngineAlive(manager);
      assertTrue(engine.secondProcessDeadCheckEntered.await(1, TimeUnit.SECONDS));
      competingReservation = engine.beginEngineModeReservation();
      boolean competingReservationAcquired = competingReservation != null;
      if (competingReservation != null) {
        competingReservation.close();
        competingReservation = null;
      }
      engine.releaseSecondProcessDeadCheck.countDown();
      assertTrue(engine.restartCompleted.await(1, TimeUnit.SECONDS));

      assertFalse(competingReservationAcquired);
      assertEquals(1, engine.restartCount);
      awaitReservationReleased(engine);
      Leelaz.EngineModeReservation afterRestore = engine.beginEngineModeReservation();
      assertNotNull(afterRestore);
      afterRestore.close();
    } finally {
      engine.releaseSecondProcessDeadCheck.countDown();
      if (competingReservation != null) {
        competingReservation.close();
      }
      Lizzie.leelaz = previousEngine;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void switchKeepsCurrentAndTargetReservedUntilBoardSynchronizationCompletes() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz current = new Leelaz("");
    Leelaz target = new Leelaz("");
    DeferredSwitchEngineManager manager =
        new DeferredSwitchEngineManager(List.of(current, target));
    try {
      Lizzie.leelaz = current;

      manager.switchEngine(1, true);

      assertTrue(current.hasExclusiveGtpWorkInProgress());
      assertTrue(target.hasExclusiveGtpWorkInProgress());
      assertNotNull(manager.afterSync);

      Thread synchronizationThread = new Thread(manager.afterSync);
      synchronizationThread.start();
      synchronizationThread.join();

      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.leelaz = previousEngine;
    }
  }


  @Test
  void configurationSwitchReportsReservationConflictWithoutGenericPopup() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    LifecycleConflictLeelaz current = new LifecycleConflictLeelaz();
    Leelaz target = new Leelaz("");
    DeferredSwitchEngineManager manager =
        new DeferredSwitchEngineManager(List.of(current, target));
    try {
      Lizzie.leelaz = current;

      assertFalse(manager.switchEngineIfAvailable(1, true));
      assertEquals(0, manager.conflictCount);
      assertEquals(0, manager.switchCount);
    } finally {
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void retainedNewGameReservationCanBeReusedForTheSameForegroundSwitch() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    Leelaz current = new Leelaz("");
    Leelaz target = new Leelaz("");
    DeferredSwitchEngineManager manager = new DeferredSwitchEngineManager(List.of(current, target));
    Leelaz.EngineModeReservation retainedReservation = null;
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.board = preparedRestoreBoard();
      Lizzie.leelaz = current;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      retainedReservation = current.beginEngineModeReservation();
      assertNotNull(retainedReservation);

      assertTrue(
          manager.switchEngineTrackedIfAvailable(1, true, retainedReservation).isPresent());

      assertEquals(1, manager.switchCount);
      assertTrue(current.hasExclusiveGtpWorkInProgress());
      assertTrue(target.hasExclusiveGtpWorkInProgress());
      manager.afterSync.run();
      assertTrue(
          current.hasExclusiveGtpWorkInProgress(),
          "the retained new-game reservation must remain active until its dialog flow exits");
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      if (retainedReservation != null) {
        retainedReservation.close();
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void retainedReservationFromAnotherEngineCannotBypassSwitchExclusion() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz current = new Leelaz("");
    Leelaz target = new Leelaz("");
    Leelaz unrelated = new Leelaz("");
    DeferredSwitchEngineManager manager = new DeferredSwitchEngineManager(List.of(current, target));
    Leelaz.EngineModeReservation unrelatedReservation = unrelated.beginEngineModeReservation();
    try {
      Lizzie.leelaz = current;

      assertFalse(
          manager.switchEngineTrackedIfAvailable(1, true, unrelatedReservation).isPresent());

      assertEquals(1, manager.conflictCount);
      assertEquals(0, manager.switchCount);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      if (unrelatedReservation != null) {
        unrelatedReservation.close();
      }
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void switchReservesDistinctTargetBeforeTouchingCurrentOwner() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    List<String> reservationOrder = new java.util.ArrayList<>();
    OrderedLifecycleLeelaz current = new OrderedLifecycleLeelaz("current", reservationOrder, false);
    OrderedLifecycleLeelaz target = new OrderedLifecycleLeelaz("target", reservationOrder, true);
    DeferredSwitchEngineManager manager =
        new DeferredSwitchEngineManager(List.of(current, target));
    try {
      Lizzie.leelaz = current;

      assertFalse(manager.switchEngineIfAvailable(1, true));

      assertEquals(List.of("target"), reservationOrder);
      assertEquals(0, current.reservationAttempts);
      assertEquals(0, manager.switchCount);
    } finally {
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void switchReleasesReservedTargetWhenCurrentReservationThrows() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    List<String> reservationOrder = new ArrayList<>();
    IllegalStateException reservationFailure =
        new IllegalStateException("controlled current reservation failure");
    ThrowingLifecycleLeelaz current =
        new ThrowingLifecycleLeelaz("current", reservationOrder, reservationFailure);
    OrderedLifecycleLeelaz target =
        new OrderedLifecycleLeelaz("target", reservationOrder, false);
    DeferredSwitchEngineManager manager =
        new DeferredSwitchEngineManager(List.of(current, target));
    try {
      Lizzie.board = null;
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = null;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      assertFalse(manager.switchEngineIfAvailable(1, true));

      assertEquals(List.of("target", "current"), reservationOrder);
      assertEquals(0, manager.switchCount);
      assertEquals(1, manager.failureCount);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
      Leelaz.ExclusiveGtpLifecycleReservation retry =
          target.beginExclusiveGtpLifecycleReservation();
      assertNotNull(retry, "the target reservation acquired first must not leak");
      retry.close();
    } finally {
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void initialSynchronizationReleasesReservedTargetWhenPreviousReservationThrows()
      throws Exception {
    List<String> reservationOrder = new ArrayList<>();
    AssertionError reservationFailure =
        new AssertionError("controlled previous reservation error");
    ThrowingLifecycleLeelaz previous =
        new ThrowingLifecycleLeelaz("previous", reservationOrder, reservationFailure);
    OrderedLifecycleLeelaz target =
        new OrderedLifecycleLeelaz("target", reservationOrder, false);
    Board board = preparedRestoreBoard();

    AssertionError observed =
        assertThrows(
            AssertionError.class,
            () ->
                EngineManager.InitialEngineStartupSynchronization.capture(
                    previous, target, null, board, false, false));

    assertSame(reservationFailure, observed);
    assertEquals(List.of("target", "previous"), reservationOrder);
    assertFalse(previous.hasExclusiveGtpWorkInProgress());
    assertFalse(target.hasExclusiveGtpWorkInProgress());
    assertNull(getLeelazField(target, "initialEngineSyncAdmission"));
    Leelaz.ExclusiveGtpLifecycleReservation retry =
        target.beginExclusiveGtpLifecycleReservation();
    assertNotNull(retry, "the target must be reservable after startup capture aborts");
    retry.close();
  }

  @Test
  void recoverySwitchWaitsForTargetBoardSynchronizationFenceBeforeReleasingReservations()
      throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz current = new Leelaz("");
    setEngineStateUnrestored(current, true);
    FenceTrackingLeelaz target = new FenceTrackingLeelaz();
    target.started = true;
    target.isLoaded = true;
    RecoverySwitchEngineManager manager =
        new RecoverySwitchEngineManager(List.of(current, target), target);
    try {
      Lizzie.leelaz = current;

      manager.switchEngine(1, true);
      assertTrue(current.hasExclusiveGtpWorkInProgress());
      assertTrue(target.hasExclusiveGtpWorkInProgress());

      manager.afterSync.run();

      assertNotNull(target.confirmation);
      assertTrue(current.hasExclusiveGtpWorkInProgress());
      assertTrue(target.hasExclusiveGtpWorkInProgress());
      target.confirmation.run();
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void failedRecoverySwitchFenceLeavesTargetUnavailableAndReleasesReservations() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz current = new Leelaz("");
    setEngineStateUnrestored(current, true);
    FenceTrackingLeelaz target = new FenceTrackingLeelaz();
    target.started = true;
    target.isLoaded = true;
    RecoverySwitchEngineManager manager =
        new RecoverySwitchEngineManager(List.of(current, target), target);
    try {
      Lizzie.leelaz = current;

      manager.switchEngine(1, true);
      manager.afterSync.run();
      target.rejection.accept("controlled fence failure");

      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
      assertFalse(target.isLoaded());
      assertFalse(target.hasUnrestoredReadBoardGmaState());
      Leelaz.EngineModeReservation recovery = target.beginEngineModeReservation();
      assertNotNull(recovery);
      recovery.close();
      assertEquals(1, manager.failureCount);
    } finally {
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void selectingTheSameQuarantinedEngineDoesNotPretendToRecoverIt() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    FenceTrackingLeelaz current = new FenceTrackingLeelaz();
    current.started = true;
    current.isLoaded = true;
    setEngineStateUnrestored(current, true);
    RecoverySwitchEngineManager manager =
        new RecoverySwitchEngineManager(List.of(current), current);
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.board = preparedRestoreBoard();
      Lizzie.leelaz = current;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      assertFalse(manager.switchEngineIfAvailable(0, true));

      assertNull(manager.afterSync);
      assertNull(current.confirmation);
      assertTrue(current.hasUnrestoredReadBoardGmaState());
      assertFalse(current.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.setPrimaryEngine(previousEngine);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void selectingTheSameForegroundEngineSkipsASecondBoardConfirmation() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    FenceTrackingLeelaz current = new FenceTrackingLeelaz();
    current.started = true;
    current.isLoaded = true;
    RecoverySwitchEngineManager manager =
        new RecoverySwitchEngineManager(List.of(current), current);
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.board = preparedRestoreBoard();
      Lizzie.leelaz = current;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      assertTrue(manager.switchEngineIfAvailable(0, true));
      assertNotNull(manager.afterSync);
      manager.afterSync.run();

      assertNull(current.confirmation);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.setPrimaryEngine(previousEngine);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void switchingToAQuarantinedTargetDoesNotPretendToRestoreItsRuntimeState() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz current = new Leelaz("");
    FenceTrackingLeelaz target = new FenceTrackingLeelaz();
    target.started = true;
    target.isLoaded = true;
    setEngineStateUnrestored(target, true);
    setCapabilityDiscoveryComplete(target, true);
    RecoverySwitchEngineManager manager =
        new RecoverySwitchEngineManager(List.of(current, target), target);
    try {
      Lizzie.leelaz = current;

      manager.switchEngine(1, true);
      manager.afterSync.run();

      assertEquals(null, target.confirmation);
      assertTrue(target.hasUnrestoredReadBoardGmaState());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void explicitlyRestartingAQuarantinedTargetClearsItOnlyAfterTheBoardFence() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    boolean previousEmpty = EngineManager.isEmpty;
    Leelaz current = new Leelaz("");
    FenceTrackingLeelaz target = new FenceTrackingLeelaz();
    target.started = true;
    target.isLoaded = true;
    setEngineStateUnrestored(target, true);
    setCapabilityDiscoveryComplete(target, true);
    RecoverySwitchEngineManager manager =
        new RecoverySwitchEngineManager(List.of(current, target), target);
    try {
      Lizzie.leelaz = current;
      EngineManager.isEmpty = false;

      manager.reStartEngine(1);
      manager.afterSync.run();
      assertNotNull(target.confirmation);
      assertTrue(target.hasUnrestoredReadBoardGmaState());

      target.confirmation.run();

      assertFalse(target.hasUnrestoredReadBoardGmaState());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.leelaz = previousEngine;
      EngineManager.isEmpty = previousEmpty;
    }
  }

  @Test
  void ordinaryForegroundActivationStartsAnalysisForInitialAndReopenedEngine() throws Exception {
    assertForegroundActivationStartsAnalysis(false);
    assertForegroundActivationStartsAnalysis(true);
  }

  private void assertForegroundActivationStartsAnalysis(boolean reopenCurrentEngine)
      throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    Menu previousMenu = LizzieFrame.menu;
    JFontMenu previousEngineMenu = Menu.engineMenu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    BoardRenderer previousBoardRenderer = LizzieFrame.boardRenderer;
    EngineManager previousManager = Lizzie.engineManager;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz target = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz noEngineSentinel =
        reopenCurrentEngine ? target : new RecordingSwitchLeelaz();
    DeferredBoardSynchronizationEngineManager manager =
        new DeferredBoardSynchronizationEngineManager(List.of(target));
    SilentSwitchFrame frame = allocate(SilentSwitchFrame.class);
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      config.notStartPondering = false;
      Lizzie.config = config;
      Lizzie.frame = frame;
      LizzieFrame.menu = allocate(CountingRestartMenu.class);
      Menu.engineMenu = new SilentJFontMenu();
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      LizzieFrame.boardRenderer = new BoardRenderer(false);
      Lizzie.board = fallbackRestoreBoard();
      Lizzie.engineManager = manager;
      noEngineSentinel.started = true;
      noEngineSentinel.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      target.isKatago = true;
      target.width = 19;
      target.height = 19;
      target.oriWidth = 19;
      target.oriHeight = 19;
      target.orikomi = 7.5f;
      Lizzie.leelaz = noEngineSentinel;
      if (reopenCurrentEngine) {
        EngineManager.isEmpty = false;
        EngineManager.currentEngineNo = 0;
        assertTrue(manager.killAllEngines());
        assertTrue(EngineManager.isEmpty);
        target.started = true;
        target.isLoaded = true;
      } else {
        EngineManager.isEmpty = true;
        EngineManager.currentEngineNo = -1;
      }
      Lizzie.engineStartupStatus.checking("engine.starting", "using existing cache");

      manager.switchEngine(0, true);
      target.isCheckingName = false;
      assertNotNull(manager.synchronization);
      manager.synchronization.run();
      manager.afterSync.run();
      target.completeBoardSynchronization();
      SwingUtilities.invokeAndWait(() -> {});

      assertSame(target, Lizzie.leelaz);
      assertEquals(1, target.ponderCount);
      assertTrue(target.isPondering());
      assertTrue(target.isResponseUpToDate());
      assertEquals(1, target.responseFreshenedAfterPonderCount);
      assertEquals(EngineStartupStatus.State.READY, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(1, frame.reSetLocCount);
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      if (manager.afterSync != null) {
        manager.afterSync.run();
      }
      SwingUtilities.invokeAndWait(() -> {});
      Lizzie.leelaz = previousPrimary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      LizzieFrame.menu = previousMenu;
      Menu.engineMenu = previousEngineMenu;
      LizzieFrame.toolbar = previousToolbar;
      LizzieFrame.boardRenderer = previousBoardRenderer;
      Lizzie.engineManager = previousManager;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void inactiveExplicitRestartWaitsForBoardFenceBeforeInitializationAndRelease() throws Exception {
    assertExplicitRestartWaitsForBoardFence(true);
  }

  @Test
  void pausedExplicitRestartWaitsForBoardFenceAndPublishesTerminalState() throws Exception {
    assertExplicitRestartWaitsForBoardFence(false);
  }

  @Test
  void secondaryActiveExplicitRestartSettlesAfterOwnerBoardFence() throws Exception {
    assertSecondaryExplicitRestartSettlesAfterOwnerBoardFence(true);
  }

  @Test
  void secondaryPausedExplicitRestartStaysPausedAfterOwnerBoardFence() throws Exception {
    assertSecondaryExplicitRestartSettlesAfterOwnerBoardFence(false);
  }

  @Test
  void explicitRestartFinalInitializationFailureWithoutPreparedRestoreFailsClosedAndReleasesOnce()
      throws Exception {
    assertUnpreparedExplicitRestartFinalInitializationFailure(true, true);
    assertUnpreparedExplicitRestartFinalInitializationFailure(false, false);
  }

  private void assertUnpreparedExplicitRestartFinalInitializationFailure(
      boolean main, boolean callbackOnEdt) throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    EngineManager previousManager = Lizzie.engineManager;
    Menu previousMenu = LizzieFrame.menu;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    TrackingRestartActionLeelaz primary = new TrackingRestartActionLeelaz();
    FailingFinalInitializationLeelaz target = new FailingFinalInitializationLeelaz();
    FinalInitializationFailureEngineManager manager =
        new FinalInitializationFailureEngineManager(
            main ? List.of(target) : List.of(primary, target));
    AtomicInteger releaseCount = new AtomicInteger();
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    try {
      primary.started = true;
      primary.isLoaded = true;
      target.started = true;
      target.isLoaded = true;
      target.isCheckingName = false;
      Lizzie.leelaz = main ? target : primary;
      Lizzie.leelaz2 = main ? null : target;
      Lizzie.engineManager = manager;
      LizzieFrame.menu = null;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = main ? -1 : 1;
      Lizzie.engineStartupStatus.ready();

      Field trackerField = EngineManager.class.getDeclaredField("engineSwitchUiTracker");
      trackerField.setAccessible(true);
      EngineManager.EngineSwitchUiTracker tracker =
          (EngineManager.EngineSwitchUiTracker) trackerField.get(manager);
      int targetIndex = main ? 0 : 1;
      EngineManager.EngineSwitchUiSnapshot switching =
          tracker.begin(
              main,
              targetIndex,
              "restart-target",
              target,
              targetIndex,
              "restart-target",
              target);

      Field transactionField = EngineManager.class.getDeclaredField("engineSwitchTransaction");
      transactionField.setAccessible(true);
      assertNull(
          ((AtomicReference<?>) transactionField.get(manager)).get(),
          "this regression must exercise the no-transaction explicit restart path");

      Method callbackFactory =
          java.util.Arrays.stream(EngineManager.class.getDeclaredMethods())
              .filter(
                  method ->
                      method.getName().equals("releaseEngineLifecycleAfterBoardSync")
                          && method.getParameterCount() == 7
                          && method.getParameterTypes()[5] == Runnable.class)
              .findFirst()
              .orElseThrow();
      callbackFactory.setAccessible(true);
      Runnable completion =
          (Runnable)
              callbackFactory.invoke(
                  manager,
                  main ? target : primary,
                  target,
                  main,
                  true,
                  false,
                  (Runnable) releaseCount::incrementAndGet,
                  null);

      if (callbackOnEdt) {
        SwingUtilities.invokeAndWait(
            () -> {
              try {
                completion.run();
              } catch (Throwable failure) {
                escaped.set(failure);
              }
            });
      } else {
        Thread worker =
            new Thread(
                () -> {
                  try {
                    completion.run();
                  } catch (Throwable failure) {
                    escaped.set(failure);
                  }
                },
                "explicit-restart-final-initialization-test");
        worker.start();
        worker.join(2000L);
        assertFalse(worker.isAlive(), "the lifecycle completion worker must return");
      }
      SwingUtilities.invokeAndWait(() -> {});

      assertNull(escaped.get(), "final initialization failure must not escape its callback thread");
      assertFalse(target.isLoaded, "a target that failed final initialization is not routable");
      EngineManager.EngineSwitchUiSnapshot failed = manager.engineSwitchUiSnapshot(main);
      assertEquals(switching.token(), failed.token(), "the exact admitted token must be failed");
      assertEquals(EngineManager.EngineSwitchUiPhase.FAILED, failed.phase());
      assertEquals(1, target.lifecycleFailureCount);
      assertEquals(main ? 1 : 0, target.primaryInitializationCount);
      assertEquals(main ? 0 : 1, target.secondaryInitializationCount);
      assertEquals(1, manager.failureCount);
      assertEquals(1, releaseCount.get(), "the lifecycle release must run exactly once");
      assertEquals(
          main ? EngineStartupStatus.State.START_FAILED : EngineStartupStatus.State.READY,
          Lizzie.engineStartupStatus.snapshot().state,
          "startup status must reflect the remaining routable primary owner");
      assertNull(((AtomicReference<?>) transactionField.get(manager)).get());
    } finally {
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.engineManager = previousManager;
      LizzieFrame.menu = previousMenu;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void boardFenceSetupErrorWithDistinctFailureCleanupErrorSettlesFailureOnce()
      throws Exception {
    assertBoardFenceSetupAndFailureCleanupErrorSettleOnce(false);
  }

  @Test
  void boardFenceSetupErrorReusedByFailureCleanupSettlesFailureOnce() throws Exception {
    assertBoardFenceSetupAndFailureCleanupErrorSettleOnce(true);
  }

  private void assertBoardFenceSetupAndFailureCleanupErrorSettleOnce(
      boolean reuseSetupFailure) throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    LizzieFrame previousFrame = Lizzie.frame;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    AssertionError setupFailure = new AssertionError("controlled board fence setup failure");
    AssertionError cleanupFailure =
        reuseSetupFailure
            ? setupFailure
            : new AssertionError("controlled board fence failure cleanup");
    SetupFailureFenceLeelaz target = new SetupFailureFenceLeelaz(setupFailure);
    SetupFailureFenceEngineManager manager =
        new SetupFailureFenceEngineManager(List.of(target));
    AtomicInteger releaseCount = new AtomicInteger();
    try {
      target.started = true;
      target.isLoaded = true;
      target.oriEnginename = "setup-failure-target";
      Lizzie.leelaz = target;
      Lizzie.leelaz2 = null;
      Lizzie.frame = null;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      Field trackerField = EngineManager.class.getDeclaredField("engineSwitchUiTracker");
      trackerField.setAccessible(true);
      EngineManager.EngineSwitchUiTracker tracker =
          (EngineManager.EngineSwitchUiTracker) trackerField.get(manager);
      EngineManager.EngineSwitchUiSnapshot switching =
          tracker.begin(
              true,
              0,
              target.oriEnginename,
              target,
              0,
              target.oriEnginename,
              target);

      Class<?> restoreType =
          Class.forName("featurecat.lizzie.analysis.EngineManager$PreparedLifecycleRestore");
      Method capture =
          java.util.Arrays.stream(restoreType.getDeclaredMethods())
              .filter(
                  method ->
                      method.getName().equals("capture") && method.getParameterCount() == 7)
              .findFirst()
              .orElseThrow();
      capture.setAccessible(true);
      Object lifecycleRestore =
          capture.invoke(null, null, target, null, null, null, new ArrayList<>(), false);
      setField(lifecycleRestore, "engineSwitchUiToken", switching.token());
      setField(lifecycleRestore, "engineSwitchUiIndex", 0);
      setField(lifecycleRestore, "engineSwitchUiMain", true);

      Method callbackFactory =
          java.util.Arrays.stream(EngineManager.class.getDeclaredMethods())
              .filter(
                  method ->
                      method.getName().equals("releaseEngineLifecycleAfterBoardSync")
                          && method.getParameterCount() == 7
                          && method.getParameterTypes()[5] == Runnable.class)
              .findFirst()
              .orElseThrow();
      callbackFactory.setAccessible(true);
      Runnable completion =
          (Runnable)
              callbackFactory.invoke(
                  manager,
                  target,
                  target,
                  true,
                  false,
                  false,
                  (Runnable)
                      () -> {
                        releaseCount.incrementAndGet();
                        throw cleanupFailure;
                      },
                  lifecycleRestore);

      AssertionError thrown = assertThrows(AssertionError.class, completion::run);

      assertSame(cleanupFailure, thrown);
      assertEquals(1, manager.failureCount);
      assertEquals(1, target.lifecycleFailureCount);
      assertEquals(1, releaseCount.get());
      assertEquals(
          EngineManager.EngineSwitchUiPhase.FAILED,
          manager.engineSwitchUiSnapshot(true).phase());
    } finally {
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.frame = previousFrame;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  private void assertSecondaryExplicitRestartSettlesAfterOwnerBoardFence(boolean resumePonder)
      throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    TrackingRestartActionLeelaz primary = new TrackingRestartActionLeelaz();
    TrackingRestartActionLeelaz secondary = new TrackingRestartActionLeelaz();
    DeferredSecondaryRestartEngineManager manager =
        new DeferredSecondaryRestartEngineManager(List.of(primary, secondary), secondary);
    List<String> terminalOrder = new ArrayList<>();
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(LizzieFrame.class);
      Lizzie.board = preparedRestoreBoard();
      primary.started = true;
      primary.isLoaded = true;
      secondary.started = true;
      secondary.isLoaded = true;
      secondary.Pondering();
      if (resumePonder) {
        primary.Pondering();
      } else {
        primary.notPondering();
      }
      primary.onPonder = () -> terminalOrder.add("ponder");
      secondary.onSecondaryTerminal = () -> terminalOrder.add("terminal");
      secondary.onResponseWatermark = () -> terminalOrder.add("watermark");
      setLeelazField(secondary, "currentCmdNum", 15);
      setLeelazField(secondary, "cmdNumber", 17);
      Lizzie.leelaz = primary;
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;
      Lizzie.engineStartupStatus.checking("primary.still.starting", "controlled");

      manager.reStartEngine2();
      assertEquals(1, secondary.shutdownCount);
      assertNotNull(manager.afterSync);
      assertTrue(secondary.hasExclusiveGtpWorkInProgress());

      manager.afterSync.run();

      assertNotNull(
          secondary.confirmation,
          "secondary explicit restart must wait for its owner board synchronization fence");
      assertTrue(secondary.hasExclusiveGtpWorkInProgress());
      assertEquals(0, secondary.secondaryTerminalCount);
      assertEquals(0, primary.ponderCount);
      assertEquals(0, secondary.ponderCount);
      assertFalse(secondary.isResponseUpToDate());
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);

      Runnable confirmation = secondary.confirmation;
      secondary.confirmation = null;
      confirmation.run();

      assertNotNull(
          primary.confirmation,
          "secondary restart must also wait for the captured primary mirror fence");
      assertEquals(0, secondary.secondaryTerminalCount);
      assertTrue(secondary.hasExclusiveGtpWorkInProgress());
      Runnable mirrorConfirmation = primary.confirmation;
      primary.confirmation = null;
      mirrorConfirmation.run();

      assertEquals(1, secondary.secondaryTerminalCount);
      assertTrue(secondary.secondaryTerminalWhileLifecycleHeld);
      assertTrue(secondary.responseWatermarkWhileLifecycleHeld);
      assertTrue(secondary.canRestoreDymPda);
      assertFalse(secondary.isPondering());
      assertEquals(resumePonder ? 1 : 0, primary.ponderCount);
      assertEquals(0, secondary.ponderCount);
      assertEquals(
          resumePonder
              ? List.of("terminal", "ponder", "watermark")
              : List.of("terminal", "watermark"),
          terminalOrder);
      assertTrue(secondary.isResponseUpToDate());
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      assertFalse(secondary.hasExclusiveGtpWorkInProgress());
    } finally {
      if (secondary.confirmation != null) {
        Runnable confirmation = secondary.confirmation;
        secondary.confirmation = null;
        confirmation.run();
      } else if (manager.afterSync != null && secondary.secondaryTerminalCount == 0) {
        manager.afterSync.run();
        if (secondary.confirmation != null) {
          Runnable confirmation = secondary.confirmation;
          secondary.confirmation = null;
          confirmation.run();
        }
      }
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void secondaryExplicitRestartFenceFailureRetiresLifecycleFailClosed() throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    TrackingRestartActionLeelaz primary = new TrackingRestartActionLeelaz();
    TrackingRestartActionLeelaz secondary = new TrackingRestartActionLeelaz();
    DeferredSecondaryRestartEngineManager manager =
        new DeferredSecondaryRestartEngineManager(List.of(primary, secondary), secondary);
    boolean settled = false;
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(LizzieFrame.class);
      Lizzie.board = preparedRestoreBoard();
      primary.started = true;
      primary.isLoaded = true;
      primary.notPondering();
      secondary.started = true;
      secondary.isLoaded = true;
      Lizzie.leelaz = primary;
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;
      Lizzie.engineStartupStatus.ready();

      manager.reStartEngine2();
      manager.afterSync.run();

      assertNotNull(secondary.rejection);
      assertTrue(secondary.hasExclusiveGtpWorkInProgress());
      secondary.rejection.accept("controlled secondary board fence failure");
      settled = true;

      assertFalse(secondary.isLoaded());
      assertEquals(0, secondary.secondaryTerminalCount);
      assertEquals(0, primary.ponderCount);
      assertEquals(0, secondary.ponderCount);
      assertEquals(1, manager.failureCount);
      assertFalse(secondary.hasExclusiveGtpWorkInProgress());
      assertEquals(EngineStartupStatus.State.READY, Lizzie.engineStartupStatus.snapshot().state);
    } finally {
      if (!settled && manager.afterSync != null) {
        manager.afterSync.run();
        if (secondary.rejection != null) {
          secondary.rejection.accept("controlled secondary board fence cleanup");
        }
      }
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void secondaryExplicitRestartBoardFenceTimeoutRetiresLifecycleFailClosed() throws Exception {
    assertSecondaryExplicitRestartBoardFenceFailClosed(false);
  }

  @Test
  void secondaryExplicitRestartBoardFenceSendFailureRetiresLifecycleFailClosed() throws Exception {
    assertSecondaryExplicitRestartBoardFenceFailClosed(true);
  }

  private void assertSecondaryExplicitRestartBoardFenceFailClosed(boolean failOnSend)
      throws Exception {
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Config previousConfig = Lizzie.config;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    TrackingRestartActionLeelaz primary = new TrackingRestartActionLeelaz();
    TrackingRestartActionLeelaz secondary = new TrackingRestartActionLeelaz();
    DeferredSecondaryRestartEngineManager manager =
        new DeferredSecondaryRestartEngineManager(List.of(primary, secondary), secondary);
    GatedCommandOutputStream gatedOutput = new GatedCommandOutputStream(failOnSend);
    Thread fenceThread = null;
    boolean fenceSettled = false;
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(LizzieFrame.class);
      Lizzie.board = preparedRestoreBoard();
      primary.started = true;
      primary.isLoaded = true;
      primary.notPondering();
      secondary.started = true;
      secondary.isLoaded = true;
      secondary.useRealBoardSynchronizationFence = true;
      secondary.boardSynchronizationTimeoutMillis = 100L;
      setLeelazField(secondary, "currentCmdNum", 15);
      setLeelazField(secondary, "cmdNumber", 17);
      Lizzie.leelaz = primary;
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;
      Lizzie.engineStartupStatus.ready();
      secondary.restartOutput = gatedOutput;

      manager.reStartEngine2();
      assertEquals(1, secondary.shutdownCount);
      assertNotNull(manager.afterSync);

      fenceThread = new Thread(() -> manager.afterSync.run(), "secondary-restart-board-fence");
      fenceThread.start();
      assertTrue(gatedOutput.writeEntered.await(2, TimeUnit.SECONDS));

      int fenceResponseCommandId = pendingFenceResponseCommandId(secondary);
      assertEquals(0, manager.failureCount);
      assertFalse(
          primary.hasExclusiveGtpWorkInProgress(),
          "secondary restart must not reserve the primary lifecycle");
      assertTrue(secondary.hasExclusiveGtpWorkInProgress());
      assertTrue(secondary.isLoaded());
      assertEquals(0, secondary.secondaryTerminalCount);
      assertEquals(0, secondary.initializationCount);
      assertEquals(0, primary.ponderCount);
      assertEquals(0, secondary.ponderCount);
      assertFalse(secondary.responseWatermarkWhileLifecycleHeld);
      assertEquals(1, pendingResponseHandlerCount(secondary));
      assertEquals(EngineStartupStatus.State.READY, Lizzie.engineStartupStatus.snapshot().state);

      gatedOutput.releaseWrite();
      fenceThread.join(2000);
      assertFalse(fenceThread.isAlive());
      fenceThread = null;
      assertTrue(manager.fenceFailureSettled.await(2, TimeUnit.SECONDS));
      awaitReservationReleased(secondary);
      fenceSettled = true;

      assertFalse(secondary.isLoaded());
      assertEquals(0, secondary.secondaryTerminalCount);
      assertEquals(0, secondary.initializationCount);
      assertEquals(0, primary.ponderCount);
      assertEquals(0, secondary.ponderCount);
      assertFalse(secondary.responseWatermarkWhileLifecycleHeld);
      assertEquals(1, manager.failureCount);
      assertFalse(primary.hasExclusiveGtpWorkInProgress());
      assertFalse(secondary.hasExclusiveGtpWorkInProgress());
      assertEquals(EngineStartupStatus.State.READY, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(0, pendingResponseHandlerCount(secondary));

      processCommandResponse(secondary, "=" + fenceResponseCommandId + " name");

      assertEquals(1, manager.failureCount);
      assertEquals(0, secondary.secondaryTerminalCount);
      assertEquals(0, secondary.initializationCount);
      assertEquals(0, primary.ponderCount);
      assertEquals(0, secondary.ponderCount);
      assertFalse(secondary.isLoaded());
      assertFalse(primary.hasExclusiveGtpWorkInProgress());
      assertFalse(secondary.hasExclusiveGtpWorkInProgress());
      assertEquals(EngineStartupStatus.State.READY, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(0, pendingResponseHandlerCount(secondary));
    } finally {
      gatedOutput.releaseWrite();
      if (fenceThread != null) {
        fenceThread.join(2000);
      }
      if (!fenceSettled && gatedOutput.writeEntered.getCount() == 0) {
        try {
          manager.fenceFailureSettled.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
      Lizzie.engineStartupStatus.ready();
    }
  }

  private void assertExplicitRestartWaitsForBoardFence(boolean resumePonder) throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    LizzieFrame previousFrame = Lizzie.frame;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    Menu previousMenu = LizzieFrame.menu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    TrackingRestartActionLeelaz engine = new TrackingRestartActionLeelaz();
    CountingRestartFrame frame = allocate(CountingRestartFrame.class);
    CountingRestartMenu menu = allocate(CountingRestartMenu.class);
    BottomToolbar toolbar = allocate(SilentSwitchToolbar.class);
    PreparedRestoreBoard board = preparedRestoreBoard();
    Config config = allocate(Config.class);
    config.fastChange = true;
    config.extraMode = ExtraMode.Normal;
    engine.started = true;
    engine.isLoaded = true;
    if (resumePonder) {
      engine.Pondering();
    } else {
      engine.notPondering();
    }
    RecoverySwitchEngineManager manager = new RecoverySwitchEngineManager(List.of(engine), engine);
    boolean synchronizationRan = false;
    try {
      Lizzie.config = config;
      Lizzie.board = board;
      Lizzie.leelaz = engine;
      Lizzie.frame = frame;
      LizzieFrame.menu = menu;
      LizzieFrame.toolbar = toolbar;
      EngineManager.isEmpty = false;
      Lizzie.engineStartupStatus.checking("engine.starting", "using existing cache");
      engine.invokeRealInitialization = true;

      manager.reStartEngine(0);
      manager.afterSync.run();
      synchronizationRan = true;

      assertNotNull(engine.confirmation);
      assertTrue(engine.isLoaded);
      assertEquals(EngineStartupStatus.State.CHECKING, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(0, engine.initializationCount);
      assertEquals(0, engine.ponderCount);
      assertTrue(engine.hasExclusiveGtpWorkInProgress());

      engine.confirmation.run();
      SwingUtilities.invokeAndWait(() -> {});

      assertTrue(engine.isLoaded);
      assertEquals(EngineStartupStatus.State.READY, Lizzie.engineStartupStatus.snapshot().state);
      assertEquals(1, engine.initializationCount);
      assertEquals(resumePonder, engine.resumePonderIntent);
      assertEquals(resumePonder ? 1 : 0, engine.ponderCount);
      assertEquals(resumePonder, engine.isPondering());
      if (resumePonder) {
        assertTrue(engine.ponderWhileLifecycleHeld);
      }
      assertTrue(engine.isResponseUpToDate());
      assertEquals(1, frame.reSetLocCount);
      assertEquals(1, menu.updateCount);
      assertFalse(engine.hasExclusiveGtpWorkInProgress());
    } finally {
      if (!synchronizationRan && manager.afterSync != null) {
        manager.afterSync.run();
      }
      SwingUtilities.invokeAndWait(() -> {});
      Lizzie.leelaz = previousEngine;
      Lizzie.frame = previousFrame;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void restartSynchronizationPropagatesReceiptIntoTheFinalBoardFence() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    ReceiptAwareFenceLeelaz engine = new ReceiptAwareFenceLeelaz();
    engine.started = true;
    engine.isLoaded = true;
    setCapabilityDiscoveryComplete(engine, true);
    setLeelazField(engine, "outputStream", new BufferedOutputStream(new ByteArrayOutputStream()));
    Lizzie.leelaz = engine;
    Leelaz.ExclusiveGtpLifecycleReservation reservation = null;
    try {
      reservation = engine.beginExclusiveGtpLifecycleReservation();
      assertNotNull(reservation);
      rebindReader(engine);
      ReceiptSynchronizationEngineManager manager =
          new ReceiptSynchronizationEngineManager(List.of(engine));
      manager.synchronize(engine, () -> engine.confirmBoardSynchronization(() -> {}, detail -> {}));

      assertTrue(manager.completed.await(1, TimeUnit.SECONDS));
      assertTrue(engine.receiptSeenByBoardFence);
    } finally {
      if (reservation != null) {
        reservation.close();
      }
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void restartSynchronizationFailureRetiresReceiptWithoutCreatingGmaQuarantine() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    TrackingRestartActionLeelaz engine = new TrackingRestartActionLeelaz();
    engine.started = true;
    engine.isLoaded = true;
    setCapabilityDiscoveryComplete(engine, true);
    setLeelazField(engine, "outputStream", new BufferedOutputStream(new ByteArrayOutputStream()));
    Lizzie.leelaz = engine;
    Leelaz.ExclusiveGtpLifecycleReservation reservation = null;
    try {
      reservation = engine.beginExclusiveGtpLifecycleReservation();
      assertNotNull(reservation);
      rebindReader(engine);
      ReceiptSynchronizationEngineManager manager =
          new ReceiptSynchronizationEngineManager(List.of(engine));
      Leelaz.ExclusiveGtpLifecycleReservation heldReservation = reservation;

      manager.synchronize(
          engine,
          () -> {
            throw new IllegalStateException("controlled board restore failure");
          },
          heldReservation::close);

      assertTrue(manager.completed.await(1, TimeUnit.SECONDS));
      assertFalse(engine.isLoaded());
      assertFalse(engine.hasUnrestoredReadBoardGmaState());
      assertFalse(engine.hasExclusiveGtpWorkInProgress());
    } finally {
      if (reservation != null) {
        reservation.close();
      }
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void staleRestartFailureReceiptCannotUnloadReboundRuntime() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    TrackingRestartActionLeelaz engine = new TrackingRestartActionLeelaz();
    setCapabilityDiscoveryComplete(engine, true);
    setLeelazField(engine, "outputStream", new BufferedOutputStream(new ByteArrayOutputStream()));
    Lizzie.leelaz = engine;
    Leelaz.ExclusiveGtpLifecycleReservation reservation = null;
    try {
      reservation = engine.beginExclusiveGtpLifecycleReservation();
      assertNotNull(reservation);
      rebindReader(engine);
      Runnable staleFailure =
          engine.currentRestartBoardSynchronizationFailureAction(
              "controlled stale restart board failure");

      rebindReader(engine);
      engine.isLoaded = true;
      staleFailure.run();

      assertTrue(engine.isLoaded());
      assertTrue(engine.hasExclusiveGtpWorkInProgress());
    } finally {
      if (reservation != null) {
        reservation.close();
      }
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void restartReceiptIsDetachedFromTheReaderBindingWhenLifecycleEnds() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz engine = new TrackingRestartActionLeelaz();
    setCapabilityDiscoveryComplete(engine, true);
    setLeelazField(engine, "outputStream", new BufferedOutputStream(new ByteArrayOutputStream()));
    Lizzie.leelaz = engine;
    try {
      Leelaz.ExclusiveGtpLifecycleReservation reservation =
          engine.beginExclusiveGtpLifecycleReservation();
      assertNotNull(reservation);
      rebindReader(engine);
      Object binding = getLeelazField(engine, "readerStreamBinding");
      assertNotNull(getField(binding, "restartBootstrapReceipt"));

      reservation.close();

      assertEquals(null, getField(binding, "restartBootstrapReceipt"));
    } finally {
      Lizzie.leelaz = previousEngine;
    }
  }


  @Test
  void secondaryRestartConflictDoesNotShutDownSecondaryEngine() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz previousSecondEngine = Lizzie.leelaz2;
    int previousSecondEngineNo = EngineManager.currentEngineNo2;
    LifecycleConflictLeelaz current = new LifecycleConflictLeelaz();
    TrackingShutdownLeelaz secondary = new TrackingShutdownLeelaz();
    DeferredSwitchEngineManager manager =
        new DeferredSwitchEngineManager(List.of(current, secondary));
    try {
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = secondary;
      EngineManager.currentEngineNo2 = 1;

      manager.reStartEngine2();

      assertEquals(1, manager.conflictCount);
      assertEquals(0, secondary.shutdownCount);
      assertEquals(0, manager.switchCount);
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.leelaz2 = previousSecondEngine;
      EngineManager.currentEngineNo2 = previousSecondEngineNo;
    }
  }

  @Test
  void primaryRestartKeepsIndexZeroAfterSecondaryExplicitRestart() throws Exception {
    RestartIndexLeelaz primary = new RestartIndexLeelaz("same-command");
    RestartIndexLeelaz secondary = new RestartIndexLeelaz("same-command");
    try (RestartIndexTestEnvironment environment =
        new RestartIndexTestEnvironment(List.of(primary, secondary), 0, 1)) {
      environment.manager.reStartEngine2();
      assertEquals(1, secondary.shutdownCount);
      assertEquals(0, EngineManager.currentEngineNo);
      environment.completeDeferredSwitch();

      environment.manager.reStartEngine();

      assertEquals(1, primary.shutdownCount);
      assertEquals(0, primary.startIndex);
      assertEquals(0, EngineManager.currentEngineNo);
    }
  }

  @Test
  void primaryRestartRejectsTheSameEngineIndex() throws Exception {
    RestartIndexLeelaz shared = new RestartIndexLeelaz("shared");
    RestartIndexLeelaz unrelated = new RestartIndexLeelaz("unrelated");
    try (RestartIndexTestEnvironment environment =
        new RestartIndexTestEnvironment(List.of(shared, unrelated), 0, 0)) {
      // This path stops before any frame interaction. Avoid showing a real modal dialog from the
      // Unsafe-allocated test frame, which is not a fully initialized AWT Window on Windows.
      LizzieFrame testFrame = Lizzie.frame;
      Lizzie.frame = null;
      try {
        environment.manager.reStartEngine();
      } finally {
        Lizzie.frame = testFrame;
      }

      assertEquals(0, shared.shutdownCount);
      assertEquals(0, unrelated.shutdownCount);
    }
  }

  @Test
  void primaryRestartUsesItsCurrentNonZeroIndex() throws Exception {
    RestartIndexLeelaz unused = new RestartIndexLeelaz("unused");
    RestartIndexLeelaz secondary = new RestartIndexLeelaz("secondary");
    RestartIndexLeelaz primary = new RestartIndexLeelaz("primary");
    try (RestartIndexTestEnvironment environment =
        new RestartIndexTestEnvironment(List.of(unused, secondary, primary), 2, 1)) {
      environment.manager.reStartEngine();

      assertEquals(1, primary.shutdownCount);
      assertEquals(2, primary.startIndex);
      assertEquals(0, secondary.shutdownCount);
    }
  }

  @Test
  void secondaryRestartAfterCloseDoesNotUseInvalidEngineIndex() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz previousSecondEngine = Lizzie.leelaz2;
    int previousSecondEngineNo = EngineManager.currentEngineNo2;
    Leelaz current = new Leelaz("");
    TrackingShutdownLeelaz secondary = new TrackingShutdownLeelaz();
    EngineManager manager = new EngineManager(List.of(current, secondary));
    try {
      Lizzie.leelaz = current;
      Lizzie.leelaz2 = secondary;
      EngineManager.currentEngineNo2 = 1;

      manager.killThisEngines2();
      manager.reStartEngine2();

      assertEquals(-1, EngineManager.currentEngineNo2);
      assertEquals(1, secondary.shutdownCount);
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.leelaz2 = previousSecondEngine;
      EngineManager.currentEngineNo2 = previousSecondEngineNo;
    }
  }

  @Test
  void failedTargetReadinessReleasesBothSwitchReservationsWithoutSynchronization()
      throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz current = new Leelaz("");
    Leelaz target = unavailableStartedEngine();
    target.isDownWithError = true;
    ReadinessFailureEngineManager manager =
        new ReadinessFailureEngineManager(List.of(current, target), target, 1000L);
    try {
      Lizzie.leelaz = current;
      Lizzie.engineManager = manager;

      manager.switchEngine(1, true);

      assertTrue(manager.completed.await(1, TimeUnit.SECONDS));
      assertTrue(manager.failurePresented.await(1, TimeUnit.SECONDS));
      assertNull(Lizzie.leelaz);
      assertTrue(EngineManager.isEmpty);
      assertEquals(1, manager.failureCount);
      assertEquals(0, manager.synchronizationCount);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
      assertFalse(target.isLoaded());
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.engineManager = previousManager;
    }
  }

  @Test
  void targetReadinessTimeoutReleasesBothSwitchReservations() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz current = new Leelaz("");
    Leelaz target = unavailableStartedEngine();
    ReadinessFailureEngineManager manager =
        new ReadinessFailureEngineManager(List.of(current, target), target, 10L);
    try {
      Lizzie.leelaz = current;
      Lizzie.engineManager = manager;

      manager.switchEngine(1, true);

      assertTrue(manager.completed.await(1, TimeUnit.SECONDS));
      assertTrue(manager.failurePresented.await(1, TimeUnit.SECONDS));
      assertEquals(1, manager.failureCount);
      assertEquals(0, manager.synchronizationCount);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.leelaz = previousEngine;
      Lizzie.engineManager = previousManager;
    }
  }

  @Test
  void switchWaitsForPublishedNameCheckAndBoardSynchronizationBeforeCompleting() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz current = new Leelaz("");
    ControlledReadinessLeelaz target = unavailableControlledEngine(500L);
    ControlledReadinessEngineManager manager =
        new ControlledReadinessEngineManager(List.of(current, target), target, 1000L);
    try {
      Lizzie.leelaz = current;

      manager.switchEngine(1, true);
      assertTrue(target.firstLoadedReadEntered.await(1, TimeUnit.SECONDS));
      target.isLoaded = true;
      target.allowFirstLoadedRead.countDown();

      assertTrue(target.secondLoadedReadEntered.await(1, TimeUnit.SECONDS));
      assertTrue(current.hasExclusiveGtpWorkInProgress());
      assertTrue(target.hasExclusiveGtpWorkInProgress());

      target.isCheckingName = false;
      target.allowSecondLoadedRead.countDown();
      assertTrue(manager.synchronizationStarted.await(1, TimeUnit.SECONDS));
      assertEquals(1L, manager.completed.getCount());
      assertTrue(current.hasExclusiveGtpWorkInProgress());
      assertTrue(target.hasExclusiveGtpWorkInProgress());

      manager.allowSynchronizationToComplete.countDown();
      assertTrue(manager.completed.await(1, TimeUnit.SECONDS));
      assertEquals(1, manager.synchronizationCount);
      assertEquals(0, manager.failureCount);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      target.started = false;
      target.releaseLoadedReads();
      manager.allowSynchronizationToComplete.countDown();
      manager.completed.await(1, TimeUnit.SECONDS);
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void publishedAbnormalExitFailsWithoutWaitingForTheStartupTimeout() throws Exception {
    assertPublishedTerminalStateFailsImmediately(
        target -> target.isDownWithError = true, "abnormal exit");
  }

  @Test
  void publishedNormalExitFailsWithoutWaitingForTheStartupTimeout() throws Exception {
    assertPublishedTerminalStateFailsImmediately(
        target -> target.isNormalEnd = true, "normal exit");
  }

  @Test
  void publishedStoppedStateFailsWithoutWaitingForTheStartupTimeout() throws Exception {
    assertPublishedTerminalStateFailsImmediately(target -> target.started = false, "stopped");
  }

  @Test
  void tuningStateExtendsTheOrdinaryStartupDeadline() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    Leelaz current = new Leelaz("");
    ControlledReadinessLeelaz target = unavailableControlledEngine(1000L);
    EngineStartupProgress progress = target.startupProgress(target.currentEngineIncarnation(), 10L);
    assertTrue(progress.observe("Performing autotuning", progress.deadlineNanos() - 1L));
    ControlledReadinessEngineManager manager =
        new ControlledReadinessEngineManager(List.of(current, target), target, 10L);
    try {
      Lizzie.leelaz = current;

      manager.switchEngine(1, true);
      assertTrue(target.firstLoadedReadEntered.await(1, TimeUnit.SECONDS));
      target.allowFirstLoadedRead.countDown();
      assertTrue(target.secondLoadedReadEntered.await(1, TimeUnit.SECONDS));
      assertFalse(manager.completed.await(50, TimeUnit.MILLISECONDS));
      target.allowSecondLoadedRead.countDown();
      assertTrue(target.thirdLoadedReadEntered.await(1, TimeUnit.SECONDS));

      target.isLoaded = true;
      target.isCheckingName = false;
      target.allowThirdLoadedRead.countDown();
      assertTrue(manager.synchronizationStarted.await(1, TimeUnit.SECONDS));
      manager.allowSynchronizationToComplete.countDown();
      assertTrue(manager.completed.await(1, TimeUnit.SECONDS));
      assertEquals(1, manager.synchronizationCount);
      assertEquals(0, manager.failureCount);
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      target.started = false;
      target.releaseLoadedReads();
      manager.allowSynchronizationToComplete.countDown();
      manager.completed.await(1, TimeUnit.SECONDS);
      Lizzie.leelaz = previousEngine;
    }
  }

  @Test
  void tuningTimeoutReleasesBothSwitchReservations() throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz current = new Leelaz("");
    ControlledReadinessLeelaz target = unavailableControlledEngine(100L);
    EngineStartupProgress progress = target.startupProgress(target.currentEngineIncarnation(), 10L);
    assertTrue(progress.observe("Performing autotuning", progress.deadlineNanos() - 1L));
    ControlledReadinessEngineManager manager =
        new ControlledReadinessEngineManager(List.of(current, target), target, 10L);
    try {
      Lizzie.leelaz = current;
      Lizzie.engineManager = manager;
      target.releaseLoadedReads();

      manager.switchEngine(1, true);

      assertTrue(manager.completed.await(1, TimeUnit.SECONDS));
      assertTrue(manager.failurePresented.await(1, TimeUnit.SECONDS));
      assertNull(Lizzie.leelaz);
      assertTrue(EngineManager.isEmpty);
      assertEquals(1, manager.failureCount);
      assertEquals(0, manager.synchronizationCount);
      assertFalse(target.isLoaded());
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      target.started = false;
      target.releaseLoadedReads();
      manager.allowSynchronizationToComplete.countDown();
      manager.completed.await(1, TimeUnit.SECONDS);
      Lizzie.leelaz = previousEngine;
      Lizzie.engineManager = previousManager;
    }
  }

  @Test
  void synchronizationReceiptPreflightErrorReleasesOrdinarySwitchOwnershipOnce()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    RecordingSwitchLeelaz primary = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz secondary = new RecordingSwitchLeelaz();
    PreflightFailureLeelaz target = new PreflightFailureLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(List.of(primary, secondary, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      primary.started = secondary.started = target.started = true;
      primary.isLoaded = secondary.isLoaded = target.isLoaded = true;
      target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      assertNotNull(target.captureEngineIncarnationFence());
      Lizzie.setPrimaryEngine(primary);
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;

      manager.switchEngine(2, false);

      assertEquals(1, target.preflightCount);
      assertEquals(1, target.detachCount);
      assertFalse(primary.hasExclusiveGtpWorkInProgress());
      assertFalse(secondary.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
      assertSame(secondary, Lizzie.leelaz2);
      assertFalse(target.isLoaded());
      assertEquals(EngineManager.EngineSwitchUiPhase.FAILED,
          manager.engineSwitchUiSnapshot(false).phase());
      assertNull(activeEngineSwitchTransaction(manager));
    } finally {
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
    }
  }

  @Test
  void synchronizationWorkerStartThenThrowDelegatesAfterSyncExactlyOnce() throws Exception {
    Leelaz engine = new Leelaz("");
    engine.started = true;
    engine.isLoaded = true;
    engine.isCheckingName = false;
    StartThenThrowSynchronizationEngineManager manager =
        new StartThenThrowSynchronizationEngineManager(List.of(engine));
    AtomicInteger synchronizationCount = new AtomicInteger();
    AtomicInteger afterSyncCount = new AtomicInteger();

    manager.synchronizeForTest(
        engine,
        () -> {
          synchronizationCount.incrementAndGet();
          manager.workerClaimed.countDown();
        },
        () -> {
          afterSyncCount.incrementAndGet();
          manager.completed.countDown();
        });

    assertTrue(manager.completed.await(2, TimeUnit.SECONDS));
    assertEquals(1, manager.startCount);
    assertEquals(1, synchronizationCount.get());
    assertEquals(1, afterSyncCount.get());
  }

  @Test
  void rollbackWorkerStartThenThrowLeavesTheWorkerAsSoleSettlementOwner() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    BlockingRollbackRecoveryLeelaz engine = new BlockingRollbackRecoveryLeelaz();
    StartThenThrowRollbackEngineManager manager =
        new StartThenThrowRollbackEngineManager(List.of(engine), engine);
    AtomicInteger restoreFailureCount = new AtomicInteger();
    try {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      // Fail the worker's restore explicitly, independent of optional protocol branches.
      ExactSnapshotRestoreProtocolFixture.install(
          engine,
          command -> {
            if (command.startsWith("loadsgf ")) {
              restoreFailureCount.incrementAndGet();
              return ExactSnapshotRestoreProtocolFixture.Response.error(
                  "controlled rollback restore failure");
            }
            return ExactSnapshotRestoreProtocolFixture.Response.success();
          });
      Lizzie.board = preparedRestoreBoard();
      Lizzie.frame = null;
      LizzieFrame.menu = null;
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(null);
      EngineManager.isEmpty = true;
      EngineManager.currentEngineNo = -1;
      engine.started = true;
      engine.isLoaded = true;
      engine.isCheckingName = false;
      Object recovery = installSyntheticFailedRollbackRecovery(manager, engine, Lizzie.board);

      SwingUtilities.invokeAndWait(() -> invokeFailedRollbackRecoveryDispatch(manager, recovery));
      engine.allowReservation.countDown();

      assertTrue(manager.rollbackFinished.await(2, TimeUnit.SECONDS));
      assertEquals(1, manager.startCount);
      assertEquals(1, engine.reservationCount.get());
      assertEquals(1, restoreFailureCount.get());
      assertEquals(1L, engine.recoveryCompleted.getCount());
      assertEquals(1, manager.settlementCount);
      assertNull(activeFailedRollbackRecovery(manager));
      assertNull(Lizzie.leelaz);
      assertEquals(0, manager.failureCount);
      assertFalse(engine.hasExclusiveGtpWorkInProgress());
    } finally {
      engine.allowReservation.countDown();
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void ordinaryCloseErrorPublishesNoTargetSelectionPdaActiveUiOrReady() throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    FailingDetachRecordingSwitchLeelaz target =
        new FailingDetachRecordingSwitchLeelaz();
    DeferredLifecycleFenceEngineManager manager =
        new DeferredLifecycleFenceEngineManager(List.of(current, target));
    RecordingPdaMenu menu = allocate(RecordingPdaMenu.class);
    menu.engines = new ArrayList<>();
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.menu = menu;
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      current.started = target.started = true;
      current.isLoaded = target.isLoaded = true;
      target.isCheckingName = false;
      target.isKataGoPda = true;
      ExactSnapshotRestoreProtocolFixture.Transport targetTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              target, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      target.installFreshCommandOutputForTest(targetTransport);
      assertNotNull(target.captureEngineIncarnationFence());
      Lizzie.setPrimaryEngine(current);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      Lizzie.engineStartupStatus.checking("engine.starting", "controlled close failure");

      manager.switchEngine(1, true);
      assertNotNull(manager.synchronization);
      manager.synchronization.run();
      manager.afterSync.run();
      assertNotNull(((RecordingSwitchLeelaz) target).boardSynchronizationCompletion);

      AssertionError thrown =
          assertThrows(AssertionError.class, target::completeBoardSynchronization);

      assertSame(target.closeFailure, thrown);
      assertTrue(menu.engines.stream().noneMatch(engine -> engine == target));
      assertEquals(0, manager.engineSwitchUiSnapshot(true).activeIndex());
      assertEquals(EngineManager.EngineSwitchUiPhase.FAILED,
          manager.engineSwitchUiSnapshot(true).phase());
      assertTrue(Lizzie.leelaz != target);
      assertTrue(Lizzie.engineStartupStatus.snapshot().state
          != EngineStartupStatus.State.READY);
      assertFalse(target.hasExclusiveGtpWorkInProgress());
      assertNull(activeEngineSwitchTransaction(manager));
    } finally {
      current.completeBoardSynchronization();
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void ordinaryTransactionRemainsAuthoritativeUntilCloseAndTerminalCommitFinish()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    Menu previousMenu = LizzieFrame.menu;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    BlockingDetachRecordingSwitchLeelaz target =
        new BlockingDetachRecordingSwitchLeelaz();
    RecordingSwitchLeelaz laterTarget = new RecordingSwitchLeelaz();
    DeferredLifecycleFenceEngineManager manager =
        new DeferredLifecycleFenceEngineManager(List.of(current, target, laterTarget));
    AtomicReference<Throwable> completionFailure = new AtomicReference<>();
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.menu = allocate(SilentUpdateMenu.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      current.started = target.started = laterTarget.started = true;
      current.isLoaded = target.isLoaded = laterTarget.isLoaded = true;
      target.isCheckingName = laterTarget.isCheckingName = false;
      Lizzie.setPrimaryEngine(current);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);
      manager.synchronization.run();
      manager.afterSync.run();
      Thread completion =
          new Thread(
              () -> {
                try {
                  target.completeBoardSynchronization();
                } catch (Throwable failure) {
                  completionFailure.set(failure);
                }
              },
              "controlled-ordinary-terminal-close");
      completion.setDaemon(true);
      completion.start();
      assertTrue(target.detachEntered.await(2, TimeUnit.SECONDS));

      manager.switchEngine(2, true);

      assertSame(target, Lizzie.leelaz);
      assertEquals(0, EngineManager.currentEngineNo);
      assertTrue(laterTarget.commands.isEmpty());
      assertNotNull(activeEngineSwitchTransaction(manager));
      target.allowDetach.countDown();
      completion.join(2000L);

      assertFalse(completion.isAlive());
      assertNull(completionFailure.get());
      assertSame(target, Lizzie.leelaz);
      assertEquals(1, EngineManager.currentEngineNo);
      assertEquals(EngineManager.EngineSwitchUiPhase.ACTIVE,
          manager.engineSwitchUiSnapshot(true).phase());
      assertNull(activeEngineSwitchTransaction(manager));
      assertEquals(1, manager.conflictCount);
    } finally {
      target.allowDetach.countDown();
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void staleSynchronizationFailureCannotUnloadOrStopReboundSameObjectIncarnation()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RebindingSynchronizationFailureLeelaz target =
        new RebindingSynchronizationFailureLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(List.of(current, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      current.started = target.started = true;
      current.isLoaded = target.isLoaded = true;
      target.isCheckingName = false;
      target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      Lizzie.setPrimaryEngine(current);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);
      assertNotNull(manager.synchronizationWork);
      target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      target.isLoaded = true;
      target.started = true;
      target.isCheckingName = false;
      target.failSynchronization = true;
      manager.synchronizationWork.run();

      assertTrue(target.isLoaded);
      assertTrue(target.started);
      assertNull(Lizzie.leelaz);
      assertEquals(0, target.normalQuitCount);
      assertEquals(1, target.notPonderingCount);
      assertNull(manager.failurePresentation);
      assertEquals(0, manager.failureCount);
      assertEquals(
          EngineManager.EngineSwitchUiPhase.IDLE,
          manager.engineSwitchUiSnapshot(true).phase());
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
      assertNull(activeEngineSwitchTransaction(manager));
    } finally {
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void queuedSynchronizationFailureDialogRevalidatesManagerBoardCatalogAndPrimary()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    RecordingSwitchLeelaz primary = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz secondary = new RecordingSwitchLeelaz();
    RebindingSynchronizationFailureLeelaz target =
        new RebindingSynchronizationFailureLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(
            new ArrayList<>(List.of(primary, secondary, target)));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      primary.started = secondary.started = target.started = true;
      primary.isLoaded = secondary.isLoaded = target.isLoaded = true;
      target.isCheckingName = false;
      ExactSnapshotRestoreProtocolFixture.Transport targetTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              target, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      target.installFreshCommandOutputForTest(targetTransport);
      Lizzie.setPrimaryEngine(primary);
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;

      manager.switchEngine(2, false);
      target.isCheckingName = false;
      target.failResponseFreshening = true;
      manager.synchronizationWork.run();
      assertNotNull(manager.failurePresentation);
      assertEquals(1, target.responseFresheningCount);

      manager.engineList.set(2, new RecordingSwitchLeelaz());
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = new EngineManager(List.of(primary));
      Lizzie.setPrimaryEngine(new RecordingSwitchLeelaz());
      Lizzie.engineStartupStatus.checking("engine.starting", "new authority");
      manager.failurePresentation.run();

      assertEquals(0, manager.failureCount);
    } finally {
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void synchronizationFailureUsesThePrimaryGenerationFrozenAtProvisionalInstall()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz away = new RecordingSwitchLeelaz();
    RebindingSynchronizationFailureLeelaz target =
        new RebindingSynchronizationFailureLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(List.of(current, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      current.started = away.started = target.started = true;
      current.isLoaded = away.isLoaded = target.isLoaded = true;
      target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      Lizzie.setPrimaryEngine(current);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);
      assertNotNull(manager.synchronizationWork);
      target.started = true;
      target.isLoaded = true;
      target.isCheckingName = false;
      Lizzie.setPrimaryEngine(away);
      Lizzie.setPrimaryEngine(target);
      target.failSynchronization = true;
      manager.synchronizationWork.run();

      assertTrue(target.isLoaded);
      assertTrue(target.started);
      assertSame(target, Lizzie.leelaz);
      assertEquals(0, target.normalQuitCount);
      assertEquals(1, target.notPonderingCount);
      assertEquals(0, manager.failureCount);
      assertEquals(
          EngineManager.EngineSwitchUiPhase.IDLE,
          manager.engineSwitchUiSnapshot(true).phase());
      assertNull(activeEngineSwitchTransaction(manager));
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void synchronizationFailureActionRunsAfterTheExactEndpointLockIsReleased()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    LockOrderingSynchronizationFailureLeelaz target =
        new LockOrderingSynchronizationFailureLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(List.of(current, target));
    Thread synchronizationWorker = null;
    Thread selectionContender = null;
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      current.started = target.started = true;
      current.isLoaded = target.isLoaded = true;
      target.isCheckingName = false;
      target.selectionLock = engineSelectionStateLock();
      target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
      Object targetIncarnation = target.captureEngineIncarnationFence();
      Lizzie.setPrimaryEngine(current);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);
      assertNotNull(manager.synchronizationWork);
      target.isCheckingName = false;
      int notPonderingBeforeSynchronization = target.notPonderingCount;
      target.failSynchronization = true;
      synchronizationWorker =
          new Thread(manager.synchronizationWork, "synchronization-failure-lock-order");
      synchronizationWorker.setDaemon(true);
      synchronizationWorker.start();
      assertTrue(target.failureActionEntered.await(2, TimeUnit.SECONDS));

      CountDownLatch selectionHeld = new CountDownLatch(1);
      selectionContender =
          new Thread(
              () -> {
                synchronized (target.selectionLock) {
                  selectionHeld.countDown();
                  target.runIfEngineIncarnationFenceUnchanged(targetIncarnation, () -> {});
                }
              },
              "synchronization-failure-selection-contender");
      selectionContender.setDaemon(true);
      selectionContender.start();
      assertTrue(selectionHeld.await(2, TimeUnit.SECONDS));
      target.allowFailureActionSelection.countDown();

      synchronizationWorker.join(2_000L);
      selectionContender.join(2_000L);
      assertFalse(synchronizationWorker.isAlive());
      assertFalse(selectionContender.isAlive());
      assertEquals(0L, target.failureActionCompleted.getCount());
      assertTrue(
          ((RebindingSynchronizationFailureLeelaz) target)
              .twoNotPonderingCalls.await(2, TimeUnit.SECONDS));
      assertEquals(notPonderingBeforeSynchronization + 2, target.notPonderingCount);
      assertNull(activeEngineSwitchTransaction(manager));
    } finally {
      target.allowFailureActionSelection.countDown();
      if (synchronizationWorker != null) synchronizationWorker.join(2_000L);
      if (selectionContender != null) selectionContender.join(2_000L);
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void boardSupersessionPublishesNeutralStateForTheAbandonedSwitchToken()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    RecordingSwitchLeelaz current = new RecordingSwitchLeelaz();
    RebindingSynchronizationFailureLeelaz target =
        new RebindingSynchronizationFailureLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(List.of(current, target));
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Normal;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      current.started = target.started = true;
      current.isLoaded = target.isLoaded = true;
      target.isCheckingName = false;
      ExactSnapshotRestoreProtocolFixture.Transport targetTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              target, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      target.installFreshCommandOutputForTest(targetTransport);
      Lizzie.setPrimaryEngine(current);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;

      manager.switchEngine(1, true);
      assertNotNull(manager.synchronizationWork);
      assertEquals(
          EngineManager.EngineSwitchUiPhase.SWITCHING,
          manager.engineSwitchUiSnapshot(true).phase());
      int publicationsBeforeFailure = manager.uiPublicationCount;
      Lizzie.board = preparedRestoreBoard();
      target.isCheckingName = false;
      target.failSynchronization = true;
      manager.synchronizationWork.run();

      assertEquals(
          EngineManager.EngineSwitchUiPhase.IDLE,
          manager.engineSwitchUiSnapshot(true).phase());
      assertNotNull(manager.lastPublishedSnapshot);
      assertEquals(
          EngineManager.EngineSwitchUiPhase.IDLE, manager.lastPublishedSnapshot.phase());
      assertTrue(manager.uiPublicationCount > publicationsBeforeFailure);
      assertTrue(target.started);
      assertTrue(target.isLoaded);
      assertEquals(0, target.normalQuitCount);
      assertNull(Lizzie.leelaz);
      assertNull(activeEngineSwitchTransaction(manager));
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
    }
  }

  @Test
  void synchronizationFailureSettlementPinsTheExactIncarnationUntilRollbackCompletes()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    RecordingSwitchLeelaz primary = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz secondary = new RecordingSwitchLeelaz();
    BlockingFailureActionSynchronizationLeelaz target =
        new BlockingFailureActionSynchronizationLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(
            new ArrayList<>(List.of(primary, secondary, target)));
    Thread synchronizationWorker = null;
    Thread rebindWorker = null;
    CountDownLatch rebindStarted = new CountDownLatch(1);
    CountDownLatch rebindCompleted = new CountDownLatch(1);
    AtomicReference<Throwable> rebindFailure = new AtomicReference<>();
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      primary.started = secondary.started = target.started = true;
      primary.isLoaded = secondary.isLoaded = target.isLoaded = true;
      target.isCheckingName = false;
      ExactSnapshotRestoreProtocolFixture.Transport targetTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              target, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      target.installFreshCommandOutputForTest(targetTransport);
      Lizzie.setPrimaryEngine(primary);
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;

      manager.switchEngine(2, false);
      target.isCheckingName = false;
      ((RebindingSynchronizationFailureLeelaz) target).failResponseFreshening = true;
      synchronizationWorker =
          new Thread(manager.synchronizationWork, "synchronization-failure-settlement-lease");
      synchronizationWorker.setDaemon(true);
      synchronizationWorker.start();
      assertTrue(target.failureActionEntered.await(2, TimeUnit.SECONDS));

      rebindWorker =
          new Thread(
              () -> {
                rebindStarted.countDown();
                try {
                  target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
                  target.started = true;
                  target.isLoaded = true;
                  target.isCheckingName = false;
                } catch (Throwable failure) {
                  rebindFailure.set(failure);
                } finally {
                  rebindCompleted.countDown();
                }
              },
              "synchronization-failure-rebind-after-commit");
      rebindWorker.setDaemon(true);
      rebindWorker.start();
      assertTrue(rebindStarted.await(2, TimeUnit.SECONDS));
      assertTrue(awaitThreadState(rebindWorker, Thread.State.WAITING, 2_000L));
      assertFalse(
          rebindCompleted.await(10, TimeUnit.MILLISECONDS),
          "the exact failure settlement must gate a replacement incarnation");

      target.allowFailureAction.countDown();
      synchronizationWorker.join(2_000L);
      assertFalse(synchronizationWorker.isAlive());
      assertTrue(rebindCompleted.await(2, TimeUnit.SECONDS));
      rebindWorker.join(2_000L);

      assertNull(rebindFailure.get());
      assertEquals(0L, target.failureActionCompleted.getCount());
      assertSame(secondary, Lizzie.leelaz2);
      assertTrue(target.started);
      assertTrue(target.isLoaded);
      assertNotNull(manager.failurePresentation);
      manager.failurePresentation.run();
      assertEquals(0, manager.failureCount);
      assertNull(activeEngineSwitchTransaction(manager));
    } finally {
      target.allowFailureAction.countDown();
      if (synchronizationWorker != null) synchronizationWorker.join(2_000L);
      if (rebindWorker != null) rebindWorker.join(2_000L);
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
    }
  }

  @Test
  void synchronizationFailurePresentationPinsTheExactIncarnationWhileShown()
      throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    RecordingSwitchLeelaz primary = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz secondary = new RecordingSwitchLeelaz();
    RebindingSynchronizationFailureLeelaz target =
        new RebindingSynchronizationFailureLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(
            new ArrayList<>(List.of(primary, secondary, target)));
    Thread presentationWorker = null;
    Thread rebindWorker = null;
    CountDownLatch rebindStarted = new CountDownLatch(1);
    CountDownLatch rebindCompleted = new CountDownLatch(1);
    AtomicReference<Throwable> rebindFailure = new AtomicReference<>();
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      primary.started = secondary.started = target.started = true;
      primary.isLoaded = secondary.isLoaded = target.isLoaded = true;
      target.isCheckingName = false;
      ExactSnapshotRestoreProtocolFixture.Transport targetTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              target, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      target.installFreshCommandOutputForTest(targetTransport);
      Lizzie.setPrimaryEngine(primary);
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;

      manager.switchEngine(2, false);
      target.isCheckingName = false;
      target.failResponseFreshening = true;
      ExactSnapshotEngineRestore.Failure preparationFailure =
          new ExactSnapshotEngineRestore.Failure(
              ExactSnapshotEngineRestore.FailureCategory.SNAPSHOT_PREPARATION,
              "controlled staging failure");
      target.responseFresheningFailure = preparationFailure;
      manager.synchronizationWork.run();
      assertNotNull(manager.failurePresentation);
      manager.blockFailurePresentation = true;

      presentationWorker =
          new Thread(manager.failurePresentation, "synchronization-failure-presentation-lease");
      presentationWorker.setDaemon(true);
      presentationWorker.start();
      assertTrue(manager.failurePresentationEntered.await(2, TimeUnit.SECONDS));
      rebindWorker =
          new Thread(
              () -> {
                rebindStarted.countDown();
                try {
                  target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
                  target.started = true;
                  target.isLoaded = true;
                } catch (Throwable failure) {
                  rebindFailure.set(failure);
                } finally {
                  rebindCompleted.countDown();
                }
              },
              "synchronization-failure-rebind-during-presentation");
      rebindWorker.setDaemon(true);
      rebindWorker.start();
      assertTrue(rebindStarted.await(2, TimeUnit.SECONDS));
      assertTrue(awaitThreadState(rebindWorker, Thread.State.WAITING, 2_000L));
      assertFalse(
          rebindCompleted.await(10, TimeUnit.MILLISECONDS),
          "a replacement incarnation must wait for the claimed failure presentation");

      manager.allowFailurePresentation.countDown();
      presentationWorker.join(2_000L);
      assertFalse(presentationWorker.isAlive());
      assertTrue(rebindCompleted.await(2, TimeUnit.SECONDS));
      rebindWorker.join(2_000L);

      assertNull(rebindFailure.get());
      assertEquals(1, manager.failureCount);
      assertSame(preparationFailure, manager.presentedFailure);
      assertTrue(target.started);
      assertTrue(target.isLoaded);
      assertSame(secondary, Lizzie.leelaz2);
    } finally {
      manager.allowFailurePresentation.countDown();
      if (presentationWorker != null) presentationWorker.join(2_000L);
      if (rebindWorker != null) rebindWorker.join(2_000L);
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
    }
  }

  @Test
  void synchronizationFailurePresentationPinsBoardAuthorityWhileShown()
      throws Exception {
    assertSynchronizationFailurePresentationPinsAuthority(
        PresentationAuthoritySupersession.BOARD);
  }

  @Test
  void synchronizationFailurePresentationPinsManagerAuthorityWhileShown()
      throws Exception {
    assertSynchronizationFailurePresentationPinsAuthority(
        PresentationAuthoritySupersession.MANAGER);
  }

  @Test
  void synchronizationFailurePresentationPinsPrimaryAuthorityWhileShown()
      throws Exception {
    assertSynchronizationFailurePresentationPinsAuthority(
        PresentationAuthoritySupersession.PRIMARY);
  }

  private static void assertSynchronizationFailurePresentationPinsAuthority(
      PresentationAuthoritySupersession supersession) throws Exception {
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz previousPrimary = Lizzie.leelaz;
    Leelaz previousSecondary = Lizzie.leelaz2;
    Board previousBoard = Lizzie.board;
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    BottomToolbar previousToolbar = LizzieFrame.toolbar;
    boolean previousEmpty = EngineManager.isEmpty;
    int previousEngineNo = EngineManager.currentEngineNo;
    int previousEngineNo2 = EngineManager.currentEngineNo2;
    RecordingSwitchLeelaz primary = new RecordingSwitchLeelaz();
    RecordingSwitchLeelaz secondary = new RecordingSwitchLeelaz();
    RebindingSynchronizationFailureLeelaz target =
        new RebindingSynchronizationFailureLeelaz();
    DeferredSynchronizationWorkEngineManager manager =
        new DeferredSynchronizationWorkEngineManager(
            new ArrayList<>(List.of(primary, secondary, target)));
    Board replacementBoard = preparedRestoreBoard();
    RecordingSwitchLeelaz replacementPrimary = new RecordingSwitchLeelaz();
    EngineManager replacementManager = new EngineManager(List.of(primary));
    Thread presentationWorker = null;
    Thread authorityWriter = null;
    Thread rebindWorker = null;
    AtomicReference<Throwable> presentationFailure = new AtomicReference<>();
    AtomicReference<Throwable> authorityFailure = new AtomicReference<>();
    AtomicReference<Throwable> rebindFailure = new AtomicReference<>();
    CountDownLatch authorityWriterStarted = new CountDownLatch(1);
    CountDownLatch authorityWriterCompleted = new CountDownLatch(1);
    CountDownLatch rebindCompleted = new CountDownLatch(1);
    try {
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.engineManager = manager;
      primary.started = secondary.started = target.started = true;
      primary.isLoaded = secondary.isLoaded = target.isLoaded = true;
      target.isCheckingName = false;
      ExactSnapshotRestoreProtocolFixture.Transport targetTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              target, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      target.installFreshCommandOutputForTest(targetTransport);
      Lizzie.setPrimaryEngine(primary);
      Lizzie.leelaz2 = secondary;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = 1;

      manager.switchEngine(2, false);
      target.isCheckingName = false;
      target.failResponseFreshening = true;
      manager.synchronizationWork.run();
      assertNotNull(manager.failurePresentation);
      manager.blockFailurePresentation = true;

      presentationWorker =
          new Thread(
              () -> {
                try {
                  manager.failurePresentation.run();
                } catch (Throwable failure) {
                  presentationFailure.set(failure);
                }
              },
              "synchronization-failure-post-claim-authority-" + supersession);
      presentationWorker.setDaemon(true);
      presentationWorker.start();
      assertTrue(manager.failurePresentationEntered.await(2, TimeUnit.SECONDS));

      authorityWriter =
          new Thread(
              () -> {
                authorityWriterStarted.countDown();
                try {
                  switch (supersession) {
                    case BOARD:
                      Lizzie.setBoard(replacementBoard);
                      break;
                    case MANAGER:
                      Lizzie.setEngineManager(replacementManager);
                      break;
                    case PRIMARY:
                      Lizzie.setPrimaryEngine(replacementPrimary);
                      break;
                  }
                } catch (Throwable failure) {
                  authorityFailure.set(failure);
                } finally {
                  authorityWriterCompleted.countDown();
                }
              },
              "synchronization-failure-authority-writer-" + supersession);
      authorityWriter.setDaemon(true);
      authorityWriter.start();
      assertTrue(authorityWriterStarted.await(2, TimeUnit.SECONDS));
      assertTrue(awaitThreadState(authorityWriter, Thread.State.WAITING, 2_000L));
      assertFalse(
          authorityWriterCompleted.await(10, TimeUnit.MILLISECONDS),
          "authority mutation must wait for the active failure presentation");

      manager.allowFailurePresentation.countDown();
      presentationWorker.join(2_000L);

      assertFalse(presentationWorker.isAlive());
      assertNull(presentationFailure.get());
      assertEquals(1, manager.failureCount);
      assertTrue(authorityWriterCompleted.await(2, TimeUnit.SECONDS));
      authorityWriter.join(2_000L);
      assertFalse(authorityWriter.isAlive());
      assertNull(authorityFailure.get());

      rebindWorker =
          new Thread(
              () -> {
                try {
                  target.installFreshCommandOutputForTest(new ByteArrayOutputStream());
                } catch (Throwable failure) {
                  rebindFailure.set(failure);
                } finally {
                  rebindCompleted.countDown();
                }
              },
              "synchronization-failure-post-claim-authority-rebind-" + supersession);
      rebindWorker.setDaemon(true);
      rebindWorker.start();
      assertTrue(rebindCompleted.await(2, TimeUnit.SECONDS));
      rebindWorker.join(2_000L);
      assertFalse(rebindWorker.isAlive());
      assertNull(rebindFailure.get());
    } finally {
      manager.allowFailurePresentation.countDown();
      if (presentationWorker != null) presentationWorker.join(2_000L);
      if (authorityWriter != null) authorityWriter.join(2_000L);
      if (rebindWorker != null) rebindWorker.join(2_000L);
      Lizzie.engineManager = previousManager;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      LizzieFrame.toolbar = previousToolbar;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
    }
  }

  private enum PresentationAuthoritySupersession {
    BOARD,
    MANAGER,
    PRIMARY
  }

  @Test
  void engineIncarnationLeaseRejectsOwnerRebindWithoutStrandingLaterRebinds()
      throws Exception {
    RecordingSwitchLeelaz engine = new RecordingSwitchLeelaz();
    engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
    Object incarnation = engine.captureEngineIncarnationFence();
    Leelaz.EngineIncarnationLease lease =
        engine.claimEngineIncarnationLease(incarnation);
    assertNotNull(lease);
    try {
      assertThrows(
          IllegalStateException.class,
          () -> engine.installFreshCommandOutputForTest(new ByteArrayOutputStream()));
      assertSame(incarnation, engine.captureEngineIncarnationFence());
    } finally {
      lease.close();
    }

    engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
    assertNotSame(incarnation, engine.captureEngineIncarnationFence());
  }

  private static void assertPublishedTerminalStateFailsImmediately(
      Consumer<ControlledReadinessLeelaz> publishTerminalState, String stateDescription)
      throws Exception {
    Leelaz previousEngine = Lizzie.leelaz;
    EngineManager previousManager = Lizzie.engineManager;
    Leelaz current = new Leelaz("");
    ControlledReadinessLeelaz target = unavailableControlledEngine(500L);
    ControlledReadinessEngineManager manager =
        new ControlledReadinessEngineManager(List.of(current, target), target, 5000L);
    try {
      Lizzie.leelaz = current;
      Lizzie.engineManager = manager;

      manager.switchEngine(1, true);
      assertTrue(target.firstLoadedReadEntered.await(1, TimeUnit.SECONDS));
      publishTerminalState.accept(target);
      target.allowFirstLoadedRead.countDown();

      assertTrue(
          manager.completed.await(500, TimeUnit.MILLISECONDS),
          stateDescription + " should fail before the five-second startup timeout");
      target.releaseLoadedReads();
      assertTrue(manager.failurePresented.await(1, TimeUnit.SECONDS));
      assertNull(Lizzie.leelaz);
      assertTrue(EngineManager.isEmpty);
      assertEquals(1, manager.failureCount);
      assertEquals(0, manager.synchronizationCount);
      assertFalse(target.isLoaded());
      assertFalse(current.hasExclusiveGtpWorkInProgress());
      assertFalse(target.hasExclusiveGtpWorkInProgress());
    } finally {
      target.started = false;
      target.releaseLoadedReads();
      manager.allowSynchronizationToComplete.countDown();
      manager.completed.await(1, TimeUnit.SECONDS);
      Lizzie.leelaz = previousEngine;
      Lizzie.engineManager = previousManager;
    }
  }

  private static ControlledReadinessLeelaz unavailableControlledEngine(long tuningTimeoutMillis)
      throws Exception {
    ControlledReadinessLeelaz engine = new ControlledReadinessLeelaz(tuningTimeoutMillis);
    engine.started = true;
    engine.isLoaded = false;
    engine.isCheckingName = true;
    engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
    return engine;
  }

  private static Leelaz unavailableStartedEngine() throws Exception {
    Leelaz engine = new Leelaz("");
    engine.started = true;
    engine.isLoaded = false;
    engine.isCheckingName = true;
    engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
    return engine;
  }


  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static void setLeelazField(Leelaz engine, String name, Object value) throws Exception {
    Field field = Leelaz.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(engine, value);
  }

  private static void invokeCloseBundledStartupDialog(Leelaz engine) throws Exception {
    Method method = Leelaz.class.getDeclaredMethod("closeBundledStartupDialog");
    method.setAccessible(true);
    method.invoke(engine);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("timed out waiting for controlled test latch");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static Object getLeelazField(Leelaz engine, String name)
      throws ReflectiveOperationException {
    Field field = Leelaz.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(engine);
  }

  private static Object getField(Object target, String name) throws ReflectiveOperationException {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static Runnable invokeQuarantineStaleInitialEngineIncarnation(
      Leelaz engine, Object incarnation, long token) throws Exception {
    Method method =
        EngineManager.class.getDeclaredMethod(
            "quarantineStaleInitialEngineIncarnation", Leelaz.class, Object.class, long.class);
    method.setAccessible(true);
    return (Runnable) method.invoke(null, engine, incarnation, token);
  }

  private static void invokeDispatchFailedEngineStop(Runnable stop, long token) throws Exception {
    Method method =
        EngineManager.class.getDeclaredMethod(
            "dispatchFailedEngineStop", Runnable.class, long.class);
    method.setAccessible(true);
    method.invoke(null, stop, token);
  }

  @SuppressWarnings("rawtypes")
  private static boolean isFailedEngineQuarantined(Leelaz engine) throws Exception {
    Field field = EngineManager.class.getDeclaredField("FAILED_ENGINE_QUARANTINES");
    field.setAccessible(true);
    Map quarantines = (Map) field.get(null);
    synchronized (engineSelectionStateLock()) {
      return quarantines.containsKey(engine);
    }
  }

  private static Object engineSelectionStateLock() throws Exception {
    Field field = EngineManager.class.getDeclaredField("ENGINE_SELECTION_STATE_LOCK");
    field.setAccessible(true);
    return field.get(null);
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static Object installForegroundSampleSentinel(Object owner) throws Exception {
    Field field = AnalysisResourceCoordinator.class.getDeclaredField("FOREGROUND_SAMPLES");
    field.setAccessible(true);
    Map samples = (Map) field.get(null);
    Object sentinel = new Object();
    synchronized (samples) {
      samples.put(owner, sentinel);
    }
    return sentinel;
  }

  @SuppressWarnings("rawtypes")
  private static Object foregroundSample(Object owner) throws Exception {
    Field field = AnalysisResourceCoordinator.class.getDeclaredField("FOREGROUND_SAMPLES");
    field.setAccessible(true);
    Map samples = (Map) field.get(null);
    synchronized (samples) {
      return samples.get(owner);
    }
  }

  @SuppressWarnings("rawtypes")
  private static void removeForegroundSample(Object owner) throws Exception {
    Field field = AnalysisResourceCoordinator.class.getDeclaredField("FOREGROUND_SAMPLES");
    field.setAccessible(true);
    Map samples = (Map) field.get(null);
    synchronized (samples) {
      samples.remove(owner);
    }
  }

  private static void restoreStartupStatus(EngineStartupStatus.Snapshot snapshot) {
    if (snapshot == null) {
      return;
    }
    switch (snapshot.state) {
      case CHECKING:
        Lizzie.engineStartupStatus.checking(snapshot.messageKey, snapshot.fallback);
        break;
      case NEEDS_REPAIR:
        Lizzie.engineStartupStatus.needsRepair(
            snapshot.messageKey, snapshot.fallback, snapshot.detail);
        break;
      case START_FAILED:
        Lizzie.engineStartupStatus.failed(
            snapshot.messageKey, snapshot.fallback, snapshot.detail);
        break;
      case READY:
      default:
        Lizzie.engineStartupStatus.ready();
        break;
    }
  }

  private static void setField(Object target, String name, Object value)
      throws ReflectiveOperationException {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  /**
   * Installs the same provisional selection and exact runtime authority as the production switch
   * body before a readiness-only test substitutes its controlled synchronization worker.
   */
  private static void installPreparedSynchronizationFailureAuthority(
      EngineManager manager,
      EngineManager.PreparedEngineSwitch preparedSwitch,
      Leelaz target,
      boolean main) {
    if (manager == null || target == null) {
      throw new AssertionError("controlled switch authority is unavailable");
    }
    try {
      Object transaction;
      if (preparedSwitch == null) {
        Field transactionField =
            EngineManager.class.getDeclaredField("engineSwitchTransaction");
        transactionField.setAccessible(true);
        transaction = ((AtomicReference<?>) transactionField.get(manager)).get();
      } else {
        transaction = getField(preparedSwitch, "engineSwitchTransaction");
      }
      if (transaction == null) {
        throw new AssertionError("controlled switch transaction is unavailable");
      }
      Leelaz previous =
          preparedSwitch == null
              ? (Leelaz) getField(transaction, "previousEngine")
              : (Leelaz) getField(preparedSwitch, "previousEngine");
      Method install =
          EngineManager.class.getDeclaredMethod(
              "installProvisionalEngineSelection",
              List.class,
              boolean.class,
              Leelaz.class,
              Leelaz.class,
              transaction.getClass());
      install.setAccessible(true);
      if (!(Boolean) install.invoke(manager, manager.engineList, main, previous, target, transaction)) {
        throw new AssertionError("controlled provisional selection was rejected");
      }
      Object incarnation = target.captureEngineIncarnationFence();
      if (incarnation == null) {
        throw new AssertionError("controlled target has no exact runtime binding");
      }
      setField(transaction, "targetInstalled", true);
      setField(transaction, "targetEngineIncarnation", incarnation);
      setField(transaction, "targetEngineIncarnationCaptured", true);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static ScheduledExecutorService runningReaderExecutor() throws Exception {
    ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
    executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
    return executor;
  }

  private static Object installJavaSshReaderBinding(
      Leelaz engine,
      SSHController ssh,
      ScheduledExecutorService stdout,
      ScheduledExecutorService stderr)
      throws Exception {
    return installJavaSshReaderBinding(engine, ssh, stdout, stderr, null);
  }

  private static Object installJavaSshReaderBinding(
      Leelaz engine,
      SSHController ssh,
      ScheduledExecutorService stdout,
      ScheduledExecutorService stderr,
      BufferedOutputStream output)
      throws Exception {
    engine.useJavaSSH = true;
    setLeelazField(engine, "javaSSH", ssh);
    setLeelazField(engine, "outputStream", output);
    Method currentBinding = Leelaz.class.getDeclaredMethod("currentReaderStreamBinding");
    currentBinding.setAccessible(true);
    Object binding = currentBinding.invoke(engine);
    setField(binding, "stdoutExecutor", stdout);
    setField(binding, "stderrExecutor", stderr);
    setLeelazField(engine, "executor", stdout);
    setLeelazField(engine, "executorErr", stderr);
    return binding;
  }

  private static Object installRemoteReaderBinding(
      Leelaz engine,
      EngineTransport transport,
      ScheduledExecutorService stdout,
      ScheduledExecutorService stderr)
      throws Exception {
    engine.useRemoteCompute = true;
    setLeelazField(engine, "remoteTransport", transport);
    Method currentBinding = Leelaz.class.getDeclaredMethod("currentReaderStreamBinding");
    currentBinding.setAccessible(true);
    Object binding = currentBinding.invoke(engine);
    setField(binding, "stdoutExecutor", stdout);
    setField(binding, "stderrExecutor", stderr);
    setLeelazField(engine, "executor", stdout);
    setLeelazField(engine, "executorErr", stderr);
    return binding;
  }

  private static Object installLocalReaderBinding(
      Leelaz engine,
      Process process,
      ScheduledExecutorService stdout,
      ScheduledExecutorService stderr,
      BufferedOutputStream output)
      throws Exception {
    engine.useRemoteCompute = false;
    engine.useJavaSSH = false;
    Class<?> bindingType = Class.forName(Leelaz.class.getName() + "$ReaderStreamBinding");
    java.lang.reflect.Constructor<?> constructor =
        bindingType.getDeclaredConstructor(
            java.io.BufferedReader.class,
            java.io.BufferedReader.class,
            BufferedOutputStream.class,
            Process.class,
            EngineTransport.class,
            SSHController.class,
            long.class,
            long.class);
    constructor.setAccessible(true);
    Object binding =
        constructor.newInstance(
            null,
            null,
            output,
            process,
            null,
            null,
            2L,
            Lizzie.capturePrimaryEngineGeneration(engine));
    setField(binding, "stdoutExecutor", stdout);
    setField(binding, "stderrExecutor", stderr);
    setLeelazField(engine, "process", process);
    setLeelazField(engine, "readerStreamBinding", binding);
    setLeelazField(engine, "outputStream", output);
    setLeelazField(engine, "executor", stdout);
    setLeelazField(engine, "executorErr", stderr);
    return binding;
  }

  private static Object newJavaSshReaderBinding(
      SSHController ssh,
      ScheduledExecutorService stdout,
      ScheduledExecutorService stderr,
      long incarnation)
      throws Exception {
    return newJavaSshReaderBinding(ssh, stdout, stderr, null, incarnation);
  }

  private static Object newJavaSshReaderBinding(
      SSHController ssh,
      ScheduledExecutorService stdout,
      ScheduledExecutorService stderr,
      BufferedOutputStream output,
      long incarnation)
      throws Exception {
    Class<?> bindingType = Class.forName(Leelaz.class.getName() + "$ReaderStreamBinding");
    java.lang.reflect.Constructor<?> constructor =
        bindingType.getDeclaredConstructor(
            java.io.BufferedReader.class,
            java.io.BufferedReader.class,
            BufferedOutputStream.class,
            Process.class,
            EngineTransport.class,
            SSHController.class,
            long.class,
            long.class);
    constructor.setAccessible(true);
    Object binding =
        constructor.newInstance(null, null, output, null, null, ssh, incarnation, -1L);
    setField(binding, "stdoutExecutor", stdout);
    setField(binding, "stderrExecutor", stderr);
    return binding;
  }

  private static boolean invokeStartReaderExecutors(
      Leelaz engine,
      Object binding,
      ScheduledExecutorService stdout,
      ScheduledExecutorService stderr)
      throws Exception {
    Method start =
        Leelaz.class.getDeclaredMethod(
            "startReaderExecutors",
            binding.getClass(),
            ScheduledExecutorService.class,
            ScheduledExecutorService.class);
    start.setAccessible(true);
    return (boolean) start.invoke(engine, binding, stdout, stderr);
  }

  private static void invokeShutdownReaderTransport(Leelaz engine, Object binding)
      throws Exception {
    Method shutdown = Leelaz.class.getDeclaredMethod("shutdownReaderTransport", binding.getClass());
    shutdown.setAccessible(true);
    shutdown.invoke(engine, binding);
  }

  private static boolean awaitThreadState(Thread thread, Thread.State state, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (System.nanoTime() < deadline) {
      if (thread.getState() == state) return true;
      Thread.sleep(5L);
    }
    return thread.getState() == state;
  }

  private static boolean awaitLockWaiter(
      java.util.concurrent.locks.ReentrantLock lock, Thread thread, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (System.nanoTime() < deadline) {
      if (lock.hasQueuedThread(thread)) return true;
      Thread.sleep(5L);
    }
    return lock.hasQueuedThread(thread);
  }

  private static boolean hasRestartBootstrapReceiptContext(Leelaz engine) {
    try {
      @SuppressWarnings("unchecked")
      ThreadLocal<Object> context =
          (ThreadLocal<Object>) getLeelazField(engine, "restartBootstrapReceiptContext");
      return context.get() != null;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }


  private static void processCommandResponse(Leelaz engine, String line) throws Exception {
    Method method = Leelaz.class.getDeclaredMethod("processCommandResponseLine", String.class);
    method.setAccessible(true);
    method.invoke(engine, line);
  }

  private static void setEngineStateUnrestored(Leelaz engine, boolean value) throws Exception {
    Field field = Leelaz.class.getDeclaredField("engineStateUnrestored");
    field.setAccessible(true);
    field.setBoolean(engine, value);
  }

  private static boolean forceFirstLaunchSession(boolean value) throws Exception {
    Field field = Lizzie.class.getDeclaredField("firstLaunchSession");
    field.setAccessible(true);
    boolean previous = field.getBoolean(null);
    field.setBoolean(null, value);
    return previous;
  }

  private static boolean forceStartupProfileSaveFailed(boolean value) throws Exception {
    Field field = Lizzie.class.getDeclaredField("startupProfileSaveFailed");
    field.setAccessible(true);
    boolean previous = field.getBoolean(null);
    field.setBoolean(null, value);
    return previous;
  }

  private static void setCapabilityDiscoveryComplete(Leelaz engine, boolean value)
      throws Exception {
    Field field = Leelaz.class.getDeclaredField("endGetCommandList");
    field.setAccessible(true);
    field.setBoolean(engine, value);
  }


  private static void rebindReader(Leelaz engine) {
    rebindReader(engine, new ByteArrayOutputStream());
  }

  private static void rebindReader(Leelaz engine, ByteArrayOutputStream output) {
    try {
      Method method =
          Leelaz.class.getDeclaredMethod(
              "initializeStreams",
              java.io.InputStream.class,
              java.io.OutputStream.class,
              java.io.InputStream.class);
      method.setAccessible(true);
      method.invoke(
          engine,
          new java.io.ByteArrayInputStream(new byte[0]),
          output,
          new java.io.ByteArrayInputStream(new byte[0]));
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static void setReadBoardGmaReservation(
      Leelaz engine, Leelaz.EngineModeReservation reservation) throws Exception {
    Field field = Leelaz.class.getDeclaredField("readBoardGmaReservation");
    field.setAccessible(true);
    field.set(engine, reservation);
  }

  private static int pendingResponseHandlerCount(Leelaz engine) throws Exception {
    Object handlers = getLeelazField(engine, "pendingResponseHandlers");
    synchronized (handlers) {
      return ((java.util.Collection<?>) handlers).size();
    }
  }

  private static int pendingFenceResponseCommandId(Leelaz engine) throws Exception {
    Object handlers = getLeelazField(engine, "pendingResponseHandlers");
    synchronized (handlers) {
      java.util.ArrayDeque<?> pending = (java.util.ArrayDeque<?>) handlers;
      assertEquals(1, pending.size());
      return (Integer) getField(pending.peekFirst(), "responseCommandId");
    }
  }

  private static void awaitEngineUnavailable(Leelaz engine) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline
        && (engine.isLoaded() || engine.hasExclusiveGtpWorkInProgress())) {
      Thread.sleep(10L);
    }
  }

  private static void awaitReservationReleased(Leelaz engine) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline && engine.hasExclusiveGtpWorkInProgress()) {
      Thread.sleep(10L);
    }
    assertFalse(engine.hasExclusiveGtpWorkInProgress());
  }

  private static void assertLifecycleAvailable(Leelaz engine) {
    assertFalse(engine.hasExclusiveGtpWorkInProgress());
    assertFalse(engine.hasExclusiveGtpLifecycleTransitionForTest());
    Leelaz.EngineModeReservation reservation = engine.beginEngineModeReservation();
    assertNotNull(reservation);
    reservation.close();
  }

  /**
   * Waits for the narrow lifecycle round transition to be released at the stable restore frame.
   * The broad completion claim can still reject unrelated engine-mode owners until the final fence
   * settles, so callers must keep broad-busy assertions until fence settlement.
   */
  private static void awaitLifecycleTransitionReleased(Leelaz engine) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline && engine.hasExclusiveGtpLifecycleTransitionForTest()) {
      Thread.sleep(10L);
    }
    assertFalse(engine.hasExclusiveGtpLifecycleTransitionForTest());
  }

  /** READY is set while the start still holds the engine, and told once it has let go. */
  private static void awaitEngineStartupReady() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline
        && Lizzie.engineStartupStatus.snapshot().state != EngineStartupStatus.State.READY) {
      Thread.sleep(10L);
    }
    assertEquals(EngineStartupStatus.State.READY, Lizzie.engineStartupStatus.snapshot().state);
    Leelaz engine = Lizzie.leelaz;
    awaitCondition(() -> engine == null || !engine.hasExclusiveGtpWorkInProgress());
  }

  private static String waitForLog(Path log, String marker, long timeoutMillis) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    String content = "";
    while (System.currentTimeMillis() < deadline) {
      content = readLog(log);
      if (content.contains(marker)) {
        return content;
      }
      Thread.sleep(10L);
    }
    assertTrue(content.contains(marker), "timed out waiting for engine log marker: " + marker);
    return content;
  }

  private static String waitForCommandCount(
      Path log, String command, int expectedCount, long timeoutMillis) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    String content = "";
    while (System.currentTimeMillis() < deadline) {
      content = readLog(log);
      if (countCommands(content, command) >= expectedCount) {
        return content;
      }
      Thread.sleep(10L);
    }
    assertTrue(
        countCommands(content, command) >= expectedCount,
        "timed out waiting for engine command count: "
            + command
            + " x"
            + expectedCount
            + " actual="
            + countCommands(content, command)
            + " log=\n"
            + content);
    return content;
  }

  private static String readLog(Path log) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
    while (true) {
      try {
        return Files.readString(log);
      } catch (IOException ex) {
        if (System.nanoTime() >= deadline) {
          return "";
        }
        Thread.sleep(10L);
      }
    }
  }

  private static int countCommands(String log, String command) {
    int count = 0;
    for (String line : log.split("\\R")) {
      if (line.contains(command)) {
        count++;
      }
    }
    return count;
  }

  private static List<String> sgfLines(String log) {
    List<String> lines = new ArrayList<>();
    for (String line : log.split("\\R")) {
      if (line.startsWith("SGF:")) {
        lines.add(line);
      }
    }
    return lines;
  }

  private static void invokeCheckEngineAlive(EngineManager manager) throws Exception {
    Method method = EngineManager.class.getDeclaredMethod("checkEngineAlive");
    method.setAccessible(true);
    method.invoke(manager);
  }

  private static Object activeEngineSwitchTransaction(EngineManager manager) throws Exception {
    Field field = EngineManager.class.getDeclaredField("engineSwitchTransaction");
    field.setAccessible(true);
    return ((AtomicReference<?>) field.get(manager)).get();
  }

  private static Object activeFailedRollbackRecovery(EngineManager manager) throws Exception {
    Field field = EngineManager.class.getDeclaredField("failedRollbackRecovery");
    field.setAccessible(true);
    return ((AtomicReference<?>) field.get(manager)).get();
  }

  private static Object installSyntheticFailedRollbackRecovery(
      EngineManager manager, Leelaz engine, Board board) throws Exception {
    Field trackerField = EngineManager.class.getDeclaredField("engineSwitchUiTracker");
    trackerField.setAccessible(true);
    EngineManager.EngineSwitchUiTracker tracker =
        (EngineManager.EngineSwitchUiTracker) trackerField.get(manager);
    EngineManager.EngineSwitchUiSnapshot switching =
        tracker.begin(true, -1, "", null, 0, "rollback", engine);
    EngineManager.EngineSwitchUiSnapshot failed =
        tracker.fail(switching.token(), true, "controlled rollback").orElseThrow();
    Class<?> recoveryType =
        java.util.Arrays.stream(EngineManager.class.getDeclaredClasses())
            .filter(type -> type.getSimpleName().equals("FailedRollbackRecovery"))
            .findFirst()
            .orElseThrow();
    java.lang.reflect.Constructor<?> constructor = recoveryType.getDeclaredConstructors()[0];
    constructor.setAccessible(true);
    Object recovery =
        constructor.newInstance(failed, engine, 0, board, null, false, null);
    Field recoveryField = EngineManager.class.getDeclaredField("failedRollbackRecovery");
    recoveryField.setAccessible(true);
    @SuppressWarnings("unchecked")
    AtomicReference<Object> activeRecovery =
        (AtomicReference<Object>) recoveryField.get(manager);
    activeRecovery.set(recovery);
    return recovery;
  }

  private static void invokeFailedRollbackRecoveryDispatch(
      EngineManager manager, Object recovery) {
    try {
      Method method =
          EngineManager.class.getDeclaredMethod(
              "dispatchFailedRollbackRecovery", recovery.getClass());
      method.setAccessible(true);
      method.invoke(manager, recovery);
    } catch (java.lang.reflect.InvocationTargetException invocationFailure) {
      Throwable failure = invocationFailure.getCause();
      if (failure instanceof RuntimeException) {
        throw (RuntimeException) failure;
      }
      if (failure instanceof Error) {
        throw (Error) failure;
      }
      throw new AssertionError(failure);
    } catch (ReflectiveOperationException reflectionFailure) {
      throw new AssertionError(reflectionFailure);
    }
  }

  private static final class DeferredSwitchEngineManager extends EngineManager {
    private Runnable afterSync;
    private int conflictCount;
    private int switchCount;
    private int failureCount;

    private DeferredSwitchEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void switchEngineInternal(
        int index, boolean isMain, PreparedEngineSwitch preparedSwitch, Runnable afterSync) {
      switchCount++;
      this.afterSync = afterSync;
    }

    @Override
    protected void showForegroundEngineLeaseInUse() {
      conflictCount++;
    }

    @Override
    protected void showSameEngineSelection() {}

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount++;
    }
  }

  private static class DeferredSynchronizationWorkEngineManager extends EngineManager {
    private Runnable synchronizationWork;
    private Runnable failurePresentation;
    private int failureCount;
    private Throwable presentedFailure;
    private int uiPublicationCount;
    private EngineSwitchUiSnapshot lastPublishedSnapshot;
    private boolean blockFailurePresentation;
    private final CountDownLatch failurePresentationEntered = new CountDownLatch(1);
    private final CountDownLatch allowFailurePresentation = new CountDownLatch(1);

    private DeferredSynchronizationWorkEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected Thread createEngineSynchronizationThread(Runnable synchronization) {
      synchronizationWork = synchronization;
      return new Thread(synchronization, "controlled-deferred-synchronization");
    }

    @Override
    protected void configureEngineSynchronizationThread(Thread worker) {}

    @Override
    protected void startEngineSynchronizationThread(Thread worker) {}

    @Override
    protected void enqueueEngineSynchronizationFailurePresentation(Runnable presentation) {
      failurePresentation = presentation;
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, Throwable failure) {
      presentedFailure = failure;
      showEngineSynchronizationFailure(engine, (String) null);
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      if (blockFailurePresentation) {
        failurePresentationEntered.countDown();
        awaitLatch(allowFailurePresentation);
      }
      failureCount++;
    }

    @Override
    protected void publishEngineSwitchUiState(EngineSwitchUiSnapshot snapshot) {
      uiPublicationCount++;
      lastPublishedSnapshot = snapshot;
    }
  }

  private static final class StartThenThrowSynchronizationEngineManager extends EngineManager {
    private final AssertionError startFailure =
        new AssertionError("controlled start-after-worker synchronization failure");
    private final CountDownLatch workerClaimed = new CountDownLatch(1);
    private final CountDownLatch completed = new CountDownLatch(1);
    private int startCount;

    private StartThenThrowSynchronizationEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    private void synchronizeForTest(
        Leelaz engine, Runnable synchronization, Runnable afterSync) {
      synchronizeEngineWhenReady(engine, synchronization, afterSync);
    }

    @Override
    protected void startEngineSynchronizationThread(Thread worker) {
      startCount++;
      worker.start();
      awaitLatch(workerClaimed);
      throw startFailure;
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {}
  }

  private static final class StartThenThrowRollbackEngineManager extends EngineManager {
    private final AssertionError startFailure =
        new AssertionError("controlled start-after-worker rollback failure");
    private final BlockingRollbackRecoveryLeelaz engine;
    private final CountDownLatch rollbackFinished = new CountDownLatch(1);
    private int startCount;
    private int failureCount;
    private int settlementCount;

    private StartThenThrowRollbackEngineManager(
        List<Leelaz> engines, BlockingRollbackRecoveryLeelaz engine) {
      super(engines);
      this.engine = engine;
    }

    @Override
    protected void startFailedRollbackRecoveryWorker(Thread worker) {
      startCount++;
      worker.start();
      awaitLatch(engine.reservationEntered);
      throw startFailure;
    }

    @Override
    protected Thread createFailedRollbackRecoveryWorker(Runnable work, String name) {
      return super.createFailedRollbackRecoveryWorker(
          () -> {
            try {
              work.run();
            } finally {
              rollbackFinished.countDown();
            }
          },
          name);
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount++;
    }

    @Override
    protected void publishEngineSwitchUiState(EngineSwitchUiSnapshot snapshot) {
      settlementCount++;
    }
  }

  private static final class DeferredLifecycleFenceEngineManager extends EngineManager {
    private Runnable synchronization;
    private Runnable afterSync;
    private int conflictCount;

    private DeferredLifecycleFenceEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void synchronizeEngineWhenReady(
        Leelaz engine, Runnable synchronization, Runnable afterSync) {
      this.synchronization = synchronization;
      this.afterSync = afterSync;
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {}

    @Override
    protected void showForegroundEngineLeaseInUse() {
      conflictCount++;
    }

    @Override
    protected void publishEngineSwitchUiState(EngineSwitchUiSnapshot snapshot) {}
  }

  private static final class FinalInitializationFailureEngineManager extends EngineManager {
    private int failureCount;

    private FinalInitializationFailureEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount++;
    }
  }

  private static final class FailingFinalInitializationLeelaz extends Leelaz {
    private int primaryInitializationCount;
    private int secondaryInitializationCount;
    private int lifecycleFailureCount;

    private FailingFinalInitializationLeelaz() throws Exception {
      super("");
    }

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      onSuccess.run();
    }

    @Override
    void initializeAfterExplicitRestartBoardSynchronization(boolean resumePonder) {
      primaryInitializationCount++;
      throw new IllegalStateException("controlled primary final initialization failure");
    }

    @Override
    void completeSecondaryExplicitRestartBoardSynchronization() {
      secondaryInitializationCount++;
      throw new AssertionError("controlled secondary final initialization failure");
    }

    @Override
    void markLifecycleBoardSynchronizationFailed(
        String detail, boolean preserveUnrestoredState) {
      lifecycleFailureCount++;
    }
  }

  private static final class SetupFailureFenceLeelaz extends Leelaz {
    private final AssertionError setupFailure;
    private int lifecycleFailureCount;

    private SetupFailureFenceLeelaz(AssertionError setupFailure) throws Exception {
      super("");
      this.setupFailure = setupFailure;
    }

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      throw setupFailure;
    }

    @Override
    void markLifecycleBoardSynchronizationFailed(
        String detail, boolean preserveUnrestoredState) {
      lifecycleFailureCount++;
    }
  }

  private static final class SetupFailureFenceEngineManager extends EngineManager {
    private int failureCount;

    private SetupFailureFenceEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount++;
    }

    @Override
    protected void publishEngineSwitchUiState(EngineSwitchUiSnapshot snapshot) {}
  }

  private static final class DeferredSecondaryRestartEngineManager extends EngineManager {
    private final Leelaz target;
    private final CountDownLatch fenceFailureSettled = new CountDownLatch(1);
    private Runnable afterSync;
    private int failureCount;

    private DeferredSecondaryRestartEngineManager(List<Leelaz> engines, Leelaz target) {
      super(engines);
      this.target = target;
    }

    @Override
    protected void switchEngineInternal(
        int index, boolean isMain, PreparedEngineSwitch preparedSwitch, Runnable afterSync) {
      Lizzie.leelaz2 = target;
      target.started = true;
      target.isLoaded = true;
      this.afterSync = target.withCurrentRestartBootstrapReceipt(afterSync);
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount++;
      fenceFailureSettled.countDown();
    }
  }

  private static final class GatedCommandOutputStream extends java.io.OutputStream {
    private final CountDownLatch writeEntered = new CountDownLatch(1);
    private final CountDownLatch releaseWrite = new CountDownLatch(1);
    private final boolean failOnRelease;
    private final ByteArrayOutputStream sink = new ByteArrayOutputStream();

    private GatedCommandOutputStream(boolean failOnRelease) {
      this.failOnRelease = failOnRelease;
    }

    @Override
    public void write(int value) throws java.io.IOException {
      awaitWriteEntry();
      if (failOnRelease) {
        throw new java.io.IOException("controlled board fence send failure");
      }
      sink.write(value);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
      awaitWriteEntry();
      if (failOnRelease) {
        throw new java.io.IOException("controlled board fence send failure");
      }
      sink.write(bytes, offset, length);
    }

    private void awaitWriteEntry() {
      writeEntered.countDown();
      try {
        releaseWrite.await();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("controlled board fence stream interrupted", interrupted);
      }
    }

    private void releaseWrite() {
      releaseWrite.countDown();
    }
  }

  private static final class LifecycleConflictLeelaz extends Leelaz {
    private LifecycleConflictLeelaz() throws Exception {
      super("");
    }

    @Override
    public synchronized ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation() {
      return null;
    }

  }


  private static final class TrackingRestartActionLeelaz extends Leelaz {
    private int shutdownCount;
    private int ponderCount;
    private boolean ponderWhileLifecycleHeld;
    private Runnable confirmation;
    private Consumer<String> rejection;
    private boolean emitPonderCommand;
    private boolean invokeRealInitialization;
    private int initializationCount;
    private boolean resumePonderIntent;
    private int secondaryTerminalCount;
    private boolean secondaryTerminalWhileLifecycleHeld;
    private boolean responseWatermarkWhileLifecycleHeld;
    private Runnable onPonder;
    private Runnable onSecondaryTerminal;
    private Runnable onResponseWatermark;
    private boolean useRealBoardSynchronizationFence;
    private long boardSynchronizationTimeoutMillis = -1L;
    private java.io.OutputStream restartOutput;

    private TrackingRestartActionLeelaz() throws Exception {
      super("");
      started = true;
      isLoaded = true;
      isKatago = true;
      commandLists.addAll(List.of("stop", "boardsize", "komi", "kata-analyze"));
    }

    @Override
    public void shutdown() {
      shutdownCount++;
      if (restartOutput == null) rebindReader(this);
      else installFreshCommandOutputForTest(restartOutput);
    }

    @Override
    public void ponder() {
      ponderWhileLifecycleHeld = hasExclusiveGtpWorkInProgress();
      ponderCount++;
      if (onPonder != null) {
        onPonder.run();
      }
      if (emitPonderCommand) {
        cmdNumber++;
      }
    }

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      if (useRealBoardSynchronizationFence) {
        super.confirmBoardSynchronization(onSuccess, onFailure);
      } else {
        confirmation = onSuccess;
        rejection = onFailure;
      }
    }

    @Override
    protected long readBoardGmaRestoreResponseTimeoutMillis() {
      return boardSynchronizationTimeoutMillis > 0
          ? boardSynchronizationTimeoutMillis
          : super.readBoardGmaRestoreResponseTimeoutMillis();
    }

    @Override
    void completeSecondaryExplicitRestartBoardSynchronization() {
      secondaryTerminalCount++;
      secondaryTerminalWhileLifecycleHeld = hasExclusiveGtpWorkInProgress();
      if (onSecondaryTerminal != null) {
        onSecondaryTerminal.run();
      }
      super.completeSecondaryExplicitRestartBoardSynchronization();
    }

    @Override
    public void setResponseUpToDate() {
      responseWatermarkWhileLifecycleHeld = hasExclusiveGtpWorkInProgress();
      if (onResponseWatermark != null) {
        onResponseWatermark.run();
      }
      super.setResponseUpToDate();
    }

    @Override
    void initializeAfterExplicitRestartBoardSynchronization(boolean resumePonder) {
      initializationCount++;
      resumePonderIntent = resumePonder;
      if (invokeRealInitialization) {
        super.initializeAfterExplicitRestartBoardSynchronization(resumePonder);
      } else {
        if (resumePonder) {
          ponder();
        }
        setResponseUpToDate();
      }
    }
  }


  private static final class SilentSwitchFrame extends LizzieFrame {
    private int reSetLocCount;

    /** The user does not go on with other rules. */
    @Override
    public boolean requestLifecycleRulesOverride(
        BoardHistoryList.SessionRulesTarget rulesTarget,
        Leelaz primary,
        long primaryGeneration,
        Leelaz mirror,
        SessionRulesSynchronizer.Result failure) {
      return false;
    }

    @Override
    public String getTitle() {
      return "";
    }

    @Override
    public void setTitle(String title) {}

    @Override
    public void reSetLoc() {
      reSetLocCount++;
    }

    @Override
    public void invalidateTrackingAnalysis() {}

    @Override
    public void addInput(boolean shouldAdd) {}

    @Override
    public void clearKataEstimate() {}

    @Override
    public boolean resetMovelistFrameandAnalysisFrame() {
      return false;
    }

    @Override
    public void refresh() {}

    @Override
    public void requestProblemListRefresh() {}

    @Override
    public void setPdaAndWrn(double pda, double wrn) {}
  }

  private static final class SilentJFontMenu extends JFontMenu {
    @Override
    public void setText(String text) {}
  }

  private static class QuietExitLeelaz extends Leelaz {
    protected QuietExitLeelaz() throws Exception {
      super("");
    }
  }

  private static final class PresentationLockOrderLeelaz extends QuietExitLeelaz {
    private final Object selectionLock;
    private final AtomicBoolean selectionLockHeldDuringLeaseClaim = new AtomicBoolean();
    private final AtomicInteger runtimeUiLeaseChecks = new AtomicInteger();
    private final AtomicInteger presentationLeaseChecks = new AtomicInteger();

    private PresentationLockOrderLeelaz(Object selectionLock) throws Exception {
      this.selectionLock = selectionLock;
    }

    @Override
    EngineRuntimeUiLease claimEngineRuntimeUiLeaseIfCurrent(Object expectedIncarnation) {
      runtimeUiLeaseChecks.incrementAndGet();
      selectionLockHeldDuringLeaseClaim.compareAndSet(
          false, Thread.holdsLock(selectionLock));
      return super.claimEngineRuntimeUiLeaseIfCurrent(expectedIncarnation);
    }

    @Override
    EngineRuntimeUiLease claimEnginePresentationLeaseIfCurrent(
        Object expectedIncarnation, boolean requireParserReady) {
      presentationLeaseChecks.incrementAndGet();
      selectionLockHeldDuringLeaseClaim.compareAndSet(
          false, Thread.holdsLock(selectionLock));
      return super.claimEnginePresentationLeaseIfCurrent(
          expectedIncarnation, requireParserReady);
    }
  }

  private static final class PartialPublishedStartLeelaz extends QuietExitLeelaz {
    private final RecordingTransport failedTransport = new RecordingTransport(false);
    private final AssertionError startFailure =
        new AssertionError("controlled failure after reader publication");

    private PartialPublishedStartLeelaz() throws Exception {
      super();
    }

    @Override
    public void startEngine(int index) {
      try {
        setLeelazField(this, "remoteTransport", failedTransport);
      } catch (Exception reflectionFailure) {
        throw new AssertionError(reflectionFailure);
      }
      useRemoteCompute = true;
      installFreshCommandOutputForTest(new ByteArrayOutputStream());
      started = true;
      isLoaded = true;
      throw startFailure;
    }
  }

  private static final class EmptyReturningStartLeelaz extends QuietExitLeelaz {
    private EmptyReturningStartLeelaz() throws Exception {
      super();
    }

    @Override
    public void startEngine(int index) {
      started = false;
      isLoaded = false;
    }
  }

  private static final class FailingReadyCommandLeelaz extends QuietExitLeelaz {
    private final AssertionError commandFailure =
        new AssertionError("controlled post-restore engine command failure");

    private FailingReadyCommandLeelaz() throws Exception {
      super();
    }

    @Override
    public void notPondering() {
      throw commandFailure;
    }
  }

  private static final class FailingSaveConfig extends Config {
    private FailingSaveConfig() throws IOException {
      super();
    }

    @Override
    public void save() throws IOException {
      throw new IOException("controlled profile persistence retry failure");
    }
  }

  private static final class SwitchingPrimaryDuringInitializationLeelaz extends QuietExitLeelaz {
    private final Leelaz replacement;

    private SwitchingPrimaryDuringInitializationLeelaz(Leelaz replacement) throws Exception {
      super();
      this.replacement = replacement;
    }

    @Override
    public void notPondering() {
      Lizzie.setPrimaryEngine(replacement);
    }

    @Override
    public void setResponseUpToDate() {}
  }

  private static class PrestartedAttemptAcquireLeelaz extends QuietExitLeelaz {
    private final RecordingTransport transport;
    private boolean seedAttempt = true;

    private PrestartedAttemptAcquireLeelaz(Throwable cleanupFailure) throws Exception {
      this(false, cleanupFailure);
    }

    private PrestartedAttemptAcquireLeelaz(boolean blockClose, Throwable cleanupFailure)
        throws Exception {
      super();
      transport = new RecordingTransport(blockClose, cleanupFailure);
    }

    @Override
    UpdateEngineStartAttempt beginUpdateEngineStartAttempt() {
      UpdateEngineStartAttempt attempt = super.beginUpdateEngineStartAttempt();
      if (seedAttempt) {
        seedAttempt = false;
        try {
          attempt.startEngine(0);
        } catch (IOException startFailure) {
          throw new AssertionError(startFailure);
        }
      }
      return attempt;
    }

    @Override
    public void startEngine(int index) {
      try {
        setLeelazField(this, "remoteTransport", transport);
      } catch (Exception reflectionFailure) {
        throw new AssertionError(reflectionFailure);
      }
      useRemoteCompute = true;
      installFreshCommandOutputForTest(new ByteArrayOutputStream());
      started = true;
      isLoaded = true;
    }
  }

  private static final class RecordingLifecycleFailureLeelaz
      extends PrestartedAttemptAcquireLeelaz {
    private final AtomicInteger lifecycleFailureCount = new AtomicInteger();

    private RecordingLifecycleFailureLeelaz() throws Exception {
      super(null);
    }

    @Override
    void markLifecycleBoardSynchronizationFailed(String detail, boolean preserveUnrestoredState) {
      lifecycleFailureCount.incrementAndGet();
    }
  }

  private static final class FailingAttemptAcquireLeelaz extends QuietExitLeelaz {
    private final AssertionError acquisitionFailure =
        new AssertionError("controlled mirror attempt acquisition failure");

    private FailingAttemptAcquireLeelaz() throws Exception {
      super();
    }

    @Override
    UpdateEngineStartAttempt beginUpdateEngineStartAttempt() {
      throw acquisitionFailure;
    }
  }

  private static final class ThrowingMessageError extends AssertionError {
    private final AssertionError messageFailure =
        new AssertionError("controlled failure-detail extraction error");

    @Override
    public String getMessage() {
      throw messageFailure;
    }
  }

  private static final class BlockingLifecycleCloseLeelaz extends QuietExitLeelaz {
    private final AssertionError closeFailure =
        new AssertionError("controlled lifecycle cleanup failure");
    private final CountDownLatch closeEntered = new CountDownLatch(1);
    private final CountDownLatch allowClose = new CountDownLatch(1);
    private final RecordingTransport transport = new RecordingTransport(false);
    private boolean seedAttempt = true;

    private BlockingLifecycleCloseLeelaz() throws Exception {
      super();
    }

    @Override
    UpdateEngineStartAttempt beginUpdateEngineStartAttempt() {
      UpdateEngineStartAttempt attempt = super.beginUpdateEngineStartAttempt();
      if (seedAttempt) {
        seedAttempt = false;
        try {
          attempt.startEngine(0);
        } catch (IOException startFailure) {
          throw new AssertionError(startFailure);
        }
      }
      return attempt;
    }

    @Override
    public void startEngine(int index) {
      try {
        setLeelazField(this, "remoteTransport", transport);
      } catch (Exception reflectionFailure) {
        throw new AssertionError(reflectionFailure);
      }
      useRemoteCompute = true;
      installFreshCommandOutputForTest(new ByteArrayOutputStream());
      started = true;
      isLoaded = true;
    }

    @Override
    void detachInitialEngineSyncAdmission(EngineManager.InitialEngineSyncAdmission admission) {
      closeEntered.countDown();
      try {
        if (!allowClose.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("timed out waiting to release lifecycle close");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(interrupted);
      }
      super.detachInitialEngineSyncAdmission(admission);
      throw closeFailure;
    }
  }

  private static final class FailingUpdateCleanupSchedulingEngineManager
      extends EngineManager {
    private final AssertionError synchronizationSchedulingFailure =
        new AssertionError("controlled synchronization thread scheduling failure");
    private final AssertionError cleanupThreadFailure =
        new AssertionError("controlled cleanup thread scheduling failure");
    private final AssertionError cleanupFallbackFailure =
        new AssertionError("controlled cleanup fallback scheduling failure");

    private FailingUpdateCleanupSchedulingEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected Thread createUpdateEngineSynchronizationThread(Runnable synchronization) {
      return new Thread() {
        @Override
        public synchronized void start() {
          throw synchronizationSchedulingFailure;
        }
      };
    }

    @Override
    protected Thread createUpdateEngineStartCleanupThread(Runnable cleanup) {
      throw cleanupThreadFailure;
    }

    @Override
    protected void executeUpdateEngineStartCleanupFallback(Runnable cleanup) {
      throw cleanupFallbackFailure;
    }
  }

  private interface EngineFactory {
    Leelaz create(EngineData entry) throws IOException;
  }

  /**
   * Holds the thread that has written a command, and with it the commands after that one. The
   * engine gets what comes before only together with that command, so the thread that reads its
   * replies has nothing to do and does not write the command itself. Not for a command that changes
   * the board: its writer also keeps others from adding commands.
   */
  private static final class HeldWriter extends java.io.FilterOutputStream {
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch mayGoOn = new CountDownLatch(1);
    private final String command;
    private final java.util.function.BooleanSupplier begins;
    private volatile Runnable onHeld = () -> {};
    private volatile boolean wentOnUnasked;
    private final ByteArrayOutputStream unsent = new ByteArrayOutputStream();

    private HeldWriter(Leelaz engine, String command, java.util.function.BooleanSupplier begins)
        throws Exception {
      super(processOf(engine).getOutputStream());
      this.command = command;
      this.begins = begins;
      awaitCondition(
          () -> {
            try {
              engine.installCommandOutputForTest(this);
              return true;
            } catch (IllegalStateException stillWriting) {
              return false;
            }
          });
    }

    @Override
    public void write(int value) {
      unsent.write(value);
    }

    @Override
    public void flush() throws IOException {
      boolean waits = held.getCount() > 0 && begins.getAsBoolean();
      String last = unsent.toString(StandardCharsets.UTF_8).lines().reduce("", (a, b) -> b);
      if (waits && !last.replaceFirst("^\\d+ ", "").equals(command)) return;
      if (waits) onHeld.run();
      unsent.writeTo(out);
      unsent.reset();
      out.flush();
      if (!waits) return;
      held.countDown();
      try {
        wentOnUnasked = !mayGoOn.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        wentOnUnasked = true;
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Starts only when the test lets it, and tells when its start has queued its commands. */
  private static final class OrderedStartLeelaz extends Leelaz {
    private final CountDownLatch startCommandsSent = new CountDownLatch(1);
    private volatile CountDownLatch startRequested = new CountDownLatch(1);
    private volatile CountDownLatch mayStart = new CountDownLatch(1);
    private volatile long startTimeoutMillis;
    private volatile long restoreTimeoutMillis;
    private Runnable onReservation;
    private volatile Runnable onUndo;
    private volatile Runnable onDetach;

    /** Once, when the board begins a restore of this engine without the other one. */
    private volatile Runnable onRestoreAlone;

    /** Once, when that restore was refused, before anybody knows. */
    private volatile Runnable onRefusal;

    @Override
    public boolean submitOrdinaryLiveBoardForwarding(
        EngineManager.OrdinaryLiveBoardForwardingIntent intent) {
      Runnable once = onRestoreAlone;
      if (once != null && isForTheRestoreAlone()) {
        onRestoreAlone = null;
        once.run();
      }
      return super.submitOrdinaryLiveBoardForwarding(intent);
    }

    @Override
    public boolean runAfterRestores(Runnable action) {
      boolean waits = super.runAfterRestores(action);
      Runnable once = onRefusal;
      // A move of the game asks as well, whether an earlier board is still on its way.
      if (!waits && once != null && isForTheRestoreAlone()) {
        onRefusal = null;
        once.run();
      }
      return waits;
    }

    private static boolean isForTheRestoreAlone() {
      return StackWalker.getInstance()
          .walk(
              frames ->
                  frames.anyMatch(
                      frame -> frame.getMethodName().equals("resendMoveToEngineAlone")));
    }

    /** Counts down when somebody waits for all replies. */
    private volatile CountDownLatch waitsForReplies;

    /** Counts down when the one that waited for all replies has gone on. */
    private volatile CountDownLatch repliesUsed;

    @Override
    void afterItsReplies(java.util.function.BooleanSupplier isNeeded, Runnable action) {
      super.afterItsReplies(
          isNeeded,
          () -> {
            try {
              action.run();
            } finally {
              if (repliesUsed != null) repliesUsed.countDown();
            }
          });
      if (waitsForReplies != null) waitsForReplies.countDown();
    }

    private volatile boolean refusesParameters;

    @Override
    public boolean canSetAnalysisWideRootNoise() {
      return !refusesParameters && super.canSetAnalysisWideRootNoise();
    }

    /** Once, when this engine was chosen for a copy of an analysis, before that is queued. */
    private volatile Runnable onAnalysisCopy;

    @Override
    public boolean supportsRootTreeReuse() {
      Runnable once = onAnalysisCopy;
      if (once != null
          && StackWalker.getInstance()
              .walk(
                  frames ->
                      frames.anyMatch(
                          frame -> frame.getMethodName().equals("prepareDefaultMirroredCommand")))) {
        onAnalysisCopy = null;
        once.run();
      }
      return super.supportsRootTreeReuse();
    }

    /** Once, when a start has read the board for the last time. */
    private volatile Runnable beforeConfirmation;

    /** Once, when the engines of a start have confirmed the board. */
    private volatile Runnable afterConfirmation;

    private OrderedStartLeelaz(String command) throws IOException {
      super(command);
    }

    /** Once, on the thread that sends the commands that follow the next name. */
    private volatile Consumer<Runnable> aroundCommandsAfterName;

    @Override
    void dispatchStartupPostActionWorker(Runnable worker) {
      Consumer<Runnable> once = aroundCommandsAfterName;
      aroundCommandsAfterName = null;
      super.dispatchStartupPostActionWorker(once == null ? worker : () -> once.accept(worker));
    }

    /** Once, while a line of the error stream is in progress. */
    private volatile Runnable onceParsingADiagnostic;

    @Override
    boolean suppressesGlobalEnginePresentation(Object expected) {
      Runnable once = onceParsingADiagnostic;
      if (once != null
          && StackWalker.getInstance()
              .walk(calls -> calls.limit(4).map(StackWalker.StackFrame::getMethodName).toList())
              .contains("parseLineForError")) {
        onceParsingADiagnostic = null;
        once.run();
      }
      return super.suppressesGlobalEnginePresentation(expected);
    }

    /** Once, when this process is about to get its parameters back. */
    private volatile Runnable beforeItsParameters;

    /** Once, when the event thread has seen this process alive, before it goes on. */
    private volatile Runnable onceSeenAliveByAnEvent;

    @Override
    boolean isCurrentLiveEngineIncarnation(Object expected) {
      boolean alive = super.isCurrentLiveEngineIncarnation(expected);
      Runnable restore = beforeItsParameters;
      if (restore != null
          && Thread.currentThread().getName().equals("engine-game-parameter-restore")) {
        beforeItsParameters = null;
        restore.run();
      }
      Runnable once = onceSeenAliveByAnEvent;
      if (once != null && alive && SwingUtilities.isEventDispatchThread()) {
        onceSeenAliveByAnEvent = null;
        once.run();
      }
      return alive;
    }

    @Override
    void confirmBoardSynchronization(
        Leelaz mirror, Runnable onSuccess, java.util.function.Consumer<String> onFailure) {
      Runnable before = beforeConfirmation;
      Runnable after = afterConfirmation;
      beforeConfirmation = afterConfirmation = null;
      if (before != null) before.run();
      super.confirmBoardSynchronization(
          mirror,
          () -> {
            if (after != null) after.run();
            onSuccess.run();
          },
          onFailure);
    }

    @Override
    void detachInitialEngineSyncAdmission(EngineManager.InitialEngineSyncAdmission admission) {
      super.detachInitialEngineSyncAdmission(admission);
      Runnable once = onDetach;
      onDetach = null;
      if (once != null) once.run();
    }

    private volatile Runnable onBarrierEnd;

    private volatile Runnable onBarrierBegin;

    @Override
    public void beginInitialBoardSynchronization() {
      Runnable once = onBarrierBegin;
      onBarrierBegin = null;
      if (once != null) once.run();
      super.beginInitialBoardSynchronization();
    }

    private volatile java.util.function.Function<
            java.util.function.Supplier<PositionRestore>, PositionRestore>
        aroundRestoreCapture;

    @Override
    public PositionRestore capturePositionRestore(Leelaz mirror) {
      var once = aroundRestoreCapture;
      aroundRestoreCapture = null;
      return once == null
          ? super.capturePositionRestore(mirror)
          : once.apply(() -> super.capturePositionRestore(mirror));
    }

    /** Once, on the thread that has sent the board, before it asks for the confirmation. */
    private volatile Runnable onceTheBoardIsSent;

    private volatile Thread sender;

    private void boardIsSent() {
      Runnable once = onceTheBoardIsSent;
      if (once == null || sender != Thread.currentThread() || Thread.holdsLock(Lizzie.board)) {
        return;
      }
      onceTheBoardIsSent = null;
      once.run();
    }

    @Override
    public boolean isStarted() {
      boardIsSent();
      return super.isStarted();
    }

    @Override
    boolean isBeingRestartedAutomatically() {
      boardIsSent();
      return super.isBeingRestartedAutomatically();
    }

    @Override
    public void setResponseUpToDate() {
      boardIsSent();
      super.setResponseUpToDate();
    }

    /** Before anybody asks this engine to confirm its board. */
    private void barrierEnds() {
      sender = Thread.currentThread();
      Runnable once = onBarrierEnd;
      onBarrierEnd = null;
      if (once != null) once.run();
    }

    @Override
    void endInitialEngineSyncAdmission(EngineManager.InitialEngineSyncAdmission admission) {
      barrierEnds();
      super.endInitialEngineSyncAdmission(admission);
    }

    @Override
    public void endInitialBoardSynchronization() {
      barrierEnds();
      super.endInitialBoardSynchronization();
    }

    /** The commands of a restore have the same time to be replied to. */
    private static boolean isCalledByAConfirmation() {
      return StackWalker.getInstance()
          .walk(frames -> frames.skip(2).findFirst())
          .orElseThrow()
          .getClassName()
          .endsWith("$BoardSynchronizationConfirmation");
    }

    /** Once, when somebody begins to wait until this engine and its mirror have the board. */
    private volatile Runnable onConfirmationStart;

    @Override
    protected long readBoardGmaRestoreResponseTimeoutMillis() {
      Runnable once = onConfirmationStart;
      if (once != null && isCalledByAConfirmation()) {
        onConfirmationStart = null;
        once.run();
      }
      return restoreTimeoutMillis > 0
          ? restoreTimeoutMillis
          : super.readBoardGmaRestoreResponseTimeoutMillis();
    }

    @Override
    long engineStartupSynchronizationTimeoutMillis() {
      return startTimeoutMillis > 0
          ? startTimeoutMillis
          : super.engineStartupSynchronizationTimeoutMillis();
    }

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      Runnable once = onReservation;
      onReservation = null;
      if (once != null) once.run();
      ExclusiveGtpLifecycleReservation reservation =
          super.beginExclusiveGtpLifecycleReservation(owner);
      once = afterReservation;
      afterReservation = null;
      if (once != null) once.run();
      return reservation;
    }

    private volatile Runnable afterReservation;

    /** Once, when a restore has sent this engine its first command. */
    private volatile Runnable onRestoreClear;

    @Override
    void onCapturedRestoreClearCommandSent() {
      super.onCapturedRestoreClearCommandSent();
      Runnable once = onRestoreClear;
      onRestoreClear = null;
      if (once != null) once.run();
    }

    @Override
    public void undo(boolean addPlayer, boolean blackToPlay) {
      if (onUndo != null) onUndo.run();
      super.undo(addPlayer, blackToPlay);
    }

    private volatile CountDownLatch analysisLeft;

    /** Another thread is in the analysis fence then, and the dispatcher does not run yet. */
    private CountDownLatch leaveNextAnalysisToTheDispatcher() {
      return analysisLeft = new CountDownLatch(1);
    }

    private void letTheDispatcherWrite() throws ReflectiveOperationException {
      ((AtomicBoolean) getLeelazField(this, "eventDispatchCommandScheduled")).set(false);
      // Not with a command: one that follows an analysis in the queue replaces it.
      Method send = Leelaz.class.getDeclaredMethod("trySendCommandFromQueue");
      send.setAccessible(true);
      send.invoke(this);
    }

    private volatile String heldCommand;
    private volatile Executable beforeHeldCommand;
    private final AtomicInteger looksAtTheNamedEngine = new AtomicInteger();

    /** Does this once, on the thread that sends that command, right before it is sent. */
    private void beforeCommand(String command, Executable action) {
      beforeHeldCommand = action;
      heldCommand = command;
    }

    @Override
    public void sendCommand(String command) {
      if (command.equals(heldCommand)) {
        heldCommand = null;
        try {
          beforeHeldCommand.execute();
        } catch (Throwable failure) {
          throw new IllegalStateException(failure);
        }
      }
      super.sendCommand(command);
    }

    /**
     * Counts the looks of who waits for this start, once the engine has given its name and its list
     * of commands. A wait that ends with the first such look has read this twice at most.
     */
    @Override
    public boolean isLoaded() {
      boolean loaded = super.isLoaded();
      if (loaded
          && beforeHeldCommand != null
          && !isCheckingName
          && isRulesCapabilityDiscoveryComplete()
          && StackWalker.getInstance()
              .walk(
                  frames ->
                      frames.anyMatch(
                          frame -> frame.getMethodName().matches("waitFor\\w+Readiness")))) {
        looksAtTheNamedEngine.incrementAndGet();
      }
      return loaded;
    }

    @Override
    public void ponder() {
      CountDownLatch left = analysisLeft;
      if (left == null || !Lizzie.ownsPrimaryEngine()) {
        super.ponder();
        return;
      }
      analysisLeft = null;
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch asked = new CountDownLatch(1);
      Thread other =
          new Thread(
              () -> {
                EngineManager.enterAnalysisOutput();
                try {
                  entered.countDown();
                  asked.await();
                } catch (InterruptedException interrupted) {
                  throw new IllegalStateException(interrupted);
                } finally {
                  EngineManager.leaveAnalysisOutput();
                }
              });
      other.start();
      try {
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        ((AtomicBoolean) getLeelazField(this, "eventDispatchCommandScheduled")).set(true);
        super.ponder();
      } catch (InterruptedException | ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      } finally {
        asked.countDown();
      }
      left.countDown();
    }

    private void holdNextStart() {
      startRequested = new CountDownLatch(1);
      mayStart = new CountDownLatch(1);
    }

    @Override
    public void startEngine(int index) throws IOException {
      startRequested.countDown();
      try {
        assertTrue(mayStart.await(10, TimeUnit.SECONDS));
      } catch (InterruptedException interrupted) {
        throw new IllegalStateException(interrupted);
      }
      super.startEngine(index);
    }

    @Override
    void afterEngineGameBootstrapWorkerForTest(
        EngineManager.EngineGameOwnerTransaction transaction) {
      startCommandsSent.countDown();
    }

    private final AtomicInteger movesRequested = new AtomicInteger();
    private volatile boolean refusesMoves;

    @Override
    public boolean genmove(String color, boolean inputCommand) {
      movesRequested.incrementAndGet();
      if (!refusesMoves) return super.genmove(color, inputCommand);
      beginInitialBoardSynchronization();
      try {
        return super.genmove(color, inputCommand);
      } finally {
        endInitialBoardSynchronization();
      }
    }
  }

  private static class TrustedUpdateEngineManager extends EngineManager {
    private Runnable beforeReplacementStart;
    private EngineFactory engineFactory;
    private CompletedEngineGameFiles.Writer saveWriter;
    private volatile int saveFailures;
    private boolean windsUpAfterFailedSave;
    private Runnable atFailedSave = () -> {};

    /** An engine without an entry may still run, so the list does not name them all. */
    private final List<Leelaz> createdEngines = new CopyOnWriteArrayList<>();

    /** How often the user was told that an engine is in use. */
    private final AtomicInteger refusals = new AtomicInteger();

    private TrustedUpdateEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    CompletedEngineGameFiles.Writer engineGameSaveWriter() {
      return saveWriter == null ? super.engineGameSaveWriter() : saveWriter;
    }

    @Override
    protected Thread createEngineGameWorker(Runnable task, String name) {
      if (!windsUpAfterFailedSave || !name.equals("engine-game-match-rules-restore")) {
        return super.createEngineGameWorker(task, name);
      }
      Runnable later =
          () -> {
            try {
              awaitCondition(() -> saveFailures > 0);
            } catch (InterruptedException interruption) {
              throw new AssertionError(interruption);
            }
            task.run();
          };
      return super.createEngineGameWorker(later, name);
    }

    @Override
    void showEngineGameSaveFailure(Path target, Exception failure) {
      atFailedSave.run();
      saveFailures++;
    }

    @Override
    protected void showForegroundEngineLeaseInUse() {
      refusals.incrementAndGet();
      super.showForegroundEngineLeaseInUse();
    }

    @Override
    protected void startUpdateEngineReplacement(Thread replacementStart) {
      if (beforeReplacementStart != null) beforeReplacementStart.run();
      super.startUpdateEngineReplacement(replacementStart);
    }

    @Override
    protected Leelaz createUnstartedEngine(EngineData engineData) throws IOException {
      Leelaz engine;
      if (engineFactory == null) {
        engine = super.createUnstartedEngine(engineData);
      } else {
        engine = engineFactory.create(engineData);
        try {
          Method apply =
              EngineManager.class.getDeclaredMethod(
                  "applySavedEngineMetadata", Leelaz.class, EngineData.class);
          apply.setAccessible(true);
          apply.invoke(this, engine, engineData);
        } catch (ReflectiveOperationException failure) {
          throw new AssertionError(failure);
        }
      }
      engine.trustDirectLocalSnapshotFileAccessForTest();
      createdEngines.add(engine);
      return engine;
    }
  }

  private static final class FailingOuterUpdateSchedulerEngineManager
      extends TrustedUpdateEngineManager {
    private final AssertionError schedulingFailure =
        new AssertionError("controlled outer update synchronization scheduling failure");
    private final AssertionError lifecycleCloseFailure =
        new AssertionError("controlled outer update lifecycle close failure");
    private final AtomicInteger lifecycleCloseCount = new AtomicInteger();

    private FailingOuterUpdateSchedulerEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected Thread createUpdateEngineSynchronizationThread(Runnable synchronization) {
      return new Thread() {
        @Override
        public synchronized void start() {
          throw schedulingFailure;
        }
      };
    }

    @Override
    protected void closeUpdateEngineLifecycleSynchronization(
        EngineManager.InitialEngineStartupSynchronization synchronization) {
      lifecycleCloseCount.incrementAndGet();
      try {
        super.closeUpdateEngineLifecycleSynchronization(synchronization);
      } finally {
        // Always throw the injected close failure. Real close() can also throw during
        // racy engine teardown; Java then suppresses that onto this controlled Error.
        throw lifecycleCloseFailure;
      }
    }
  }

  private static final class SilentFailureEngineManager extends EngineManager {
    private final AtomicInteger failureCount = new AtomicInteger();

    private SilentFailureEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount.incrementAndGet();
    }
  }

  private static final class IconPublishingStartLeelaz extends QuietExitLeelaz {
    private final CountDownLatch iconPublicationEntered = new CountDownLatch(1);

    private IconPublishingStartLeelaz() throws Exception {
      super();
    }

    @Override
    public void startEngine(int index) {
      installFreshCommandOutputForTest(new ByteArrayOutputStream());
      started = true;
      isLoaded = true;
      Object incarnation = currentEngineIncarnation();
      iconPublicationEntered.countDown();
      EngineManager.publishStartedEngineIconIfCurrent(this, incarnation);
    }
  }

  private static final class BlockingMarkUnavailableLeelaz extends QuietExitLeelaz {
    private final CountDownLatch markUnavailableEntered = new CountDownLatch(1);
    private final CountDownLatch allowMarkUnavailable = new CountDownLatch(1);

    private BlockingMarkUnavailableLeelaz() throws Exception {
      super();
    }

    @Override
    boolean markUnavailableIfCurrentIncarnation(Object expectedIncarnation) {
      markUnavailableEntered.countDown();
      try {
        if (!allowMarkUnavailable.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("timed out waiting to release quarantine admission");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(interrupted);
      }
      return super.markUnavailableIfCurrentIncarnation(expectedIncarnation);
    }
  }

  private static final class FailingNotPonderingLeelaz extends QuietExitLeelaz {
    private final AssertionError failure =
        new AssertionError("controlled notPondering failure before exact claim");
    private boolean failNotPondering = true;

    private FailingNotPonderingLeelaz() throws Exception {
      super();
    }

    @Override
    public void notPondering() {
      if (failNotPondering) {
        throw failure;
      }
      super.notPondering();
    }
  }

  private static final class NonProtocolForceLeelaz extends QuietExitLeelaz {
    private final AtomicInteger notPonderingCount = new AtomicInteger();

    private NonProtocolForceLeelaz() throws Exception {
      super();
    }

    @Override
    public void notPondering() {
      notPonderingCount.incrementAndGet();
    }
  }

  private static final class FailingShutdownExecutor extends ScheduledThreadPoolExecutor {
    private final Throwable failure;
    private final AtomicInteger shutdownCount = new AtomicInteger();

    private FailingShutdownExecutor(Throwable failure) {
      super(1);
      this.failure = failure;
    }

    @Override
    public void shutdown() {
      shutdownCount.incrementAndGet();
      if (failure instanceof RuntimeException) {
        throw (RuntimeException) failure;
      }
      if (failure instanceof Error) {
        throw (Error) failure;
      }
      super.shutdown();
    }

    private void cleanup() {
      super.shutdownNow();
    }
  }

  private static class RecordingDestroyProcess extends Process {
    protected final AtomicInteger destroyCount = new AtomicInteger();
    protected final AtomicInteger forcibleDestroyCount = new AtomicInteger();
    private volatile boolean alive = true;

    protected RecordingDestroyProcess() {}

    @Override
    public java.io.OutputStream getOutputStream() {
      return new ByteArrayOutputStream();
    }

    @Override
    public java.io.InputStream getInputStream() {
      return java.io.InputStream.nullInputStream();
    }

    @Override
    public java.io.InputStream getErrorStream() {
      return java.io.InputStream.nullInputStream();
    }

    @Override
    public int waitFor() {
      alive = false;
      return 0;
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) {
      return !alive;
    }

    @Override
    public int exitValue() {
      if (alive) {
        throw new IllegalThreadStateException("recording process still alive");
      }
      return 0;
    }

    @Override
    public void destroy() {
      destroyCount.incrementAndGet();
      alive = false;
    }

    @Override
    public Process destroyForcibly() {
      forcibleDestroyCount.incrementAndGet();
      alive = false;
      return this;
    }

    @Override
    public boolean isAlive() {
      return alive;
    }
  }

  private static final class BlockingQuitOutputStream extends java.io.OutputStream {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final CountDownLatch writeEntered = new CountDownLatch(1);
    private final CountDownLatch allowWrite = new CountDownLatch(1);

    @Override
    public void write(int value) {
      awaitRelease();
      bytes.write(value);
    }

    @Override
    public void write(byte[] buffer, int offset, int length) {
      awaitRelease();
      bytes.write(buffer, offset, length);
    }

    private void awaitRelease() {
      writeEntered.countDown();
      try {
        if (!allowWrite.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("timed out waiting for exact force abort");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(interrupted);
      }
    }

    private void release() {
      allowWrite.countDown();
    }
  }

  private static final class BlockingDestroyProcess extends RecordingDestroyProcess {
    private final Throwable cleanupFailure;
    private final CountDownLatch cleanupEntered = new CountDownLatch(1);
    private final CountDownLatch allowCleanup = new CountDownLatch(1);

    private BlockingDestroyProcess(Throwable cleanupFailure) {
      this.cleanupFailure = cleanupFailure;
    }

    @Override
    public void destroy() {
      awaitCleanupRelease();
      super.destroy();
      throwCleanupFailure();
    }

    @Override
    public Process destroyForcibly() {
      awaitCleanupRelease();
      Process destroyed = super.destroyForcibly();
      throwCleanupFailure();
      return destroyed;
    }

    private void awaitCleanupRelease() {
      cleanupEntered.countDown();
      try {
        if (!allowCleanup.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("timed out waiting to release controlled process cleanup");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(interrupted);
      }
    }

    private void throwCleanupFailure() {
      if (cleanupFailure instanceof RuntimeException) {
        throw (RuntimeException) cleanupFailure;
      }
      if (cleanupFailure instanceof Error) {
        throw (Error) cleanupFailure;
      }
    }
  }

  private static final class FallbackCleanupLeelaz extends Leelaz {
    private FallbackCleanupLeelaz() throws Exception {
      super("");
    }

    @Override
    public void forceQuit() {}
  }

  private static final class FallbackProcess extends Process {
    private final AtomicInteger forcibleDestroyCount = new AtomicInteger();
    private volatile boolean alive = true;

    @Override
    public java.io.OutputStream getOutputStream() {
      return new ByteArrayOutputStream();
    }

    @Override
    public java.io.InputStream getInputStream() {
      return java.io.InputStream.nullInputStream();
    }

    @Override
    public java.io.InputStream getErrorStream() {
      return java.io.InputStream.nullInputStream();
    }

    @Override
    public int waitFor() {
      alive = false;
      return 0;
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) {
      return !alive;
    }

    @Override
    public int exitValue() {
      if (alive) {
        throw new IllegalThreadStateException("controlled process still alive");
      }
      return 0;
    }

    @Override
    public void destroy() {}

    @Override
    public Process destroyForcibly() {
      forcibleDestroyCount.incrementAndGet();
      alive = false;
      return this;
    }

    @Override
    public boolean isAlive() {
      return alive;
    }
  }

  private static final class RecordingSshController extends SSHController {
    private final boolean blockClose;
    private final Throwable closeFailure;
    private final AtomicInteger closeCount = new AtomicInteger();
    private final CountDownLatch closeEntered = new CountDownLatch(1);
    private final CountDownLatch allowClose = new CountDownLatch(1);

    private RecordingSshController(Leelaz owner) {
      this(owner, false);
    }

    private RecordingSshController(Leelaz owner, boolean blockClose) {
      this(owner, blockClose, null);
    }

    private RecordingSshController(
        Leelaz owner, boolean blockClose, Throwable closeFailure) {
      super(owner, "127.0.0.1", "22");
      this.blockClose = blockClose;
      this.closeFailure = closeFailure;
    }

    @Override
    public void close() {
      closeCount.incrementAndGet();
      closeEntered.countDown();
      if (blockClose) {
        try {
          if (!allowClose.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("timed out waiting to release controlled SSH close");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
      }
      if (closeFailure instanceof RuntimeException) {
        throw (RuntimeException) closeFailure;
      }
      if (closeFailure instanceof Error) {
        throw (Error) closeFailure;
      }
    }

  }

  private static final class RecordingTransport implements EngineTransport {
    private final boolean blockClose;
    private final Throwable closeFailure;
    private final AtomicInteger closeCount = new AtomicInteger();
    private final AtomicInteger abortCount = new AtomicInteger();
    private final CountDownLatch closeEntered = new CountDownLatch(1);
    private final CountDownLatch allowClose = new CountDownLatch(1);
    private volatile Runnable abortAction = () -> {};

    private RecordingTransport(boolean blockClose) {
      this(blockClose, null);
    }

    private RecordingTransport(boolean blockClose, Throwable closeFailure) {
      this.blockClose = blockClose;
      this.closeFailure = closeFailure;
    }

    @Override
    public void start() {}

    @Override
    public java.io.InputStream stdout() {
      return null;
    }

    @Override
    public java.io.OutputStream stdin() {
      return null;
    }

    @Override
    public java.io.InputStream stderr() {
      return null;
    }

    @Override
    public boolean isOpen() {
      return true;
    }

    @Override
    public String description() {
      return "recording transport";
    }

    @Override
    public void close() {
      closeCount.incrementAndGet();
      closeEntered.countDown();
      if (blockClose) {
        try {
          if (!allowClose.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("timed out waiting to release controlled transport close");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
      }
      if (closeFailure instanceof RuntimeException) {
        throw (RuntimeException) closeFailure;
      }
      if (closeFailure instanceof Error) {
        throw (Error) closeFailure;
      }
    }

    @Override
    public void abort() {
      abortCount.incrementAndGet();
      abortAction.run();
      if (closeFailure instanceof RuntimeException) {
        throw (RuntimeException) closeFailure;
      }
      if (closeFailure instanceof Error) {
        throw (Error) closeFailure;
      }
    }
  }

  private static final class RecordingSubmissionExecutor extends ScheduledThreadPoolExecutor {
    private final boolean gateFirstSubmission;
    private final AtomicInteger submissionCount = new AtomicInteger();
    private final CountDownLatch submissionEntered = new CountDownLatch(1);
    private final CountDownLatch allowSubmission = new CountDownLatch(1);

    private RecordingSubmissionExecutor(boolean gateFirstSubmission) {
      super(1);
      this.gateFirstSubmission = gateFirstSubmission;
    }

    @Override
    public void execute(Runnable command) {
      int submission = submissionCount.incrementAndGet();
      if (gateFirstSubmission && submission == 1) {
        submissionEntered.countDown();
        try {
          if (!allowSubmission.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("timed out waiting to release controlled reader submission");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
      }
      super.execute(() -> {});
    }
  }

  private static final class BudgetConsumingExecutor extends ScheduledThreadPoolExecutor {
    private final long requiredWaitNanos;
    private final AtomicInteger fallbackShutdownCount = new AtomicInteger();
    private volatile boolean terminated;

    private BudgetConsumingExecutor(long requiredWaitMillis) {
      super(1);
      requiredWaitNanos = TimeUnit.MILLISECONDS.toNanos(requiredWaitMillis);
    }

    @Override
    public boolean isShutdown() {
      return true;
    }

    @Override
    public boolean isTerminated() {
      return terminated;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
      if (terminated) {
        return true;
      }
      long allowedWaitNanos = Math.max(0L, unit.toNanos(timeout));
      TimeUnit.NANOSECONDS.sleep(Math.min(requiredWaitNanos, allowedWaitNanos));
      if (allowedWaitNanos >= requiredWaitNanos) {
        terminated = true;
      }
      return terminated;
    }

    @Override
    public List<Runnable> shutdownNow() {
      fallbackShutdownCount.incrementAndGet();
      terminated = true;
      return super.shutdownNow();
    }
  }

  private static final class SilentGtpConsole extends GtpConsolePane {
    private SilentGtpConsole() {
      super((java.awt.Window) null);
    }

    @Override
    public boolean isVisible() {
      return false;
    }

    @Override
    public void addCommand(String command, int commandNumber, String engineName) {}

    @Override
    public void addCommandForEngineGame(
        String command, int commandNumber, String engineName, boolean isBlack) {}

    @Override
    public void addLine(String line) {}

    @Override
    public void addErrorLine(String line) {}
  }

  private static final class PkRestoreLeelaz extends Leelaz {
    private final List<String> commands = new ArrayList<>();
    private final CountDownLatch startCompleted = new CountDownLatch(1);
    private final CountDownLatch restoreFailure = new CountDownLatch(1);
    private final CountDownLatch restoreEntered = new CountDownLatch(1);
    private final CountDownLatch allowRestore = new CountDownLatch(1);
    private String loadedSgf = "";
    private Runnable mutateOnFirstCommand;
    private Runnable mutateOnStart;
    private Runnable onLifecycleReservation;
    private boolean commandMutated;
    private boolean readyAfterStart = true;
    private boolean failRestore;
    private boolean blockRestore;
    private List<Leelaz> resolvedMirrors = List.of();
    private int mirrorResolutionCount;
    private volatile int restoreCount;
    private volatile int ponderCount;
    private volatile boolean deferBoardSynchronizationCompletion;
    private volatile Runnable pendingBoardSynchronizationCompletion;

    private PkRestoreLeelaz() throws Exception {
      super("");
      ExactSnapshotRestoreProtocolFixture.install(
          this,
          command -> {
            commands.add(command);
            if (command.startsWith("loadsgf ")) {
              restoreEntered.countDown();
              if (blockRestore) {
                assertTrue(allowRestore.await(2, TimeUnit.SECONDS));
              }
              if (failRestore) {
                restoreFailure.countDown();
                return ExactSnapshotRestoreProtocolFixture.Response.error(
                    "controlled PK restore failure");
              }
              loadedSgf = Files.readString(Path.of(command.substring("loadsgf ".length())));
              restoreCount++;
            }
            return ExactSnapshotRestoreProtocolFixture.Response.success();
          });
    }

    @Override
    public void sendCommand(String command) {
      commands.add(command);
      if (!commandMutated && mutateOnFirstCommand != null) {
        commandMutated = true;
        mutateOnFirstCommand.run();
      }
    }

    @Override
    public void notPondering() {}


    @Override
    public void clearBestMoves() {}

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      if (onLifecycleReservation != null) {
        onLifecycleReservation.run();
      }
      return super.beginExclusiveGtpLifecycleReservation(owner);
    }

    @Override
    public void startEngine(int index) {
      if (mutateOnStart != null) {
        mutateOnStart.run();
      }
      started = true;
      isLoaded = readyAfterStart;
      isCheckingName = false;
      startCompleted.countDown();
    }

    @Override
    public void nameCmd() {}

    @Override
    public void ponder() {
      ponderCount++;
    }

    @Override
    void confirmBoardSynchronization(
        Leelaz mirror, Runnable onSuccess, Consumer<String> onFailure) {
      if (deferBoardSynchronizationCompletion) {
        pendingBoardSynchronizationCompletion = onSuccess;
      } else {
        onSuccess.run();
      }
    }

    @Override
    Leelaz resolveLoadSgfMirrorEngine() {
      if (resolvedMirrors.isEmpty()) {
        return super.resolveLoadSgfMirrorEngine();
      }
      int index = Math.min(mirrorResolutionCount++, resolvedMirrors.size() - 1);
      return resolvedMirrors.get(index);
    }
  }

  private static final class PreparedRestoreBoard extends Board {
    private CountDownLatch restoreCompleted;
    private boolean preparedRestoreReceived;
    private boolean genericRestoreReceived;
    private boolean rootRestoreReceived;
    private boolean engineGameInitialization;

    @Override
    public void resendMoveToEngine(
        Leelaz engine,
        boolean loadEngine,
        ExactSnapshotEngineRestore.PreparedRestore preparedRestore) {
      receivePreparedRestore(preparedRestore, false);
    }

    @Override
    public void resendMoveToEngine(
        Leelaz engine,
        boolean loadEngine,
        ExactSnapshotEngineRestore.PreparedRestore preparedRestore,
        boolean isEngineGame) {
      receivePreparedRestore(preparedRestore, isEngineGame);
    }

    private void receivePreparedRestore(
        ExactSnapshotEngineRestore.PreparedRestore preparedRestore, boolean isEngineGame) {
      if (preparedRestore == null) {
        genericRestoreReceived = true;
      } else {
        preparedRestoreReceived = true;
        engineGameInitialization = isEngineGame;
        preparedRestore.execute();
      }
      restoreCompleted.countDown();
    }

    @Override
    public void resendMoveToEngine(Leelaz engine, boolean loadEngine) {
      genericRestoreReceived = true;
      restoreCompleted.countDown();
    }

    @Override
    public void resendMoveToEngineFromRoot(
        Leelaz engine,
        Leelaz mirrorEngine,
        boolean loadEngine,
        boolean isEngineGame,
        ArrayList<featurecat.lizzie.rules.Movelist> moves,
        Double gameKomi) {
      rootRestoreReceived = true;
      engineGameInitialization = isEngineGame;
      restoreCompleted.countDown();
    }

    @Override
    public void restoreMoveNumber(
        ArrayList<featurecat.lizzie.rules.Movelist> mv,
        boolean isEngineGame,
        Leelaz engine,
        boolean loadEngine) {
      genericRestoreReceived = true;
      restoreCompleted.countDown();
    }
  }
  private static class UpdateFailureLeelaz extends Leelaz {
    private int startCount;

    private UpdateFailureLeelaz() throws Exception {
      super("");
      oriEnginename = "update-target";
      currentEnginename = oriEnginename;
      oriWidth = 19;
      oriHeight = 19;
      width = 19;
      height = 19;
    }

    @Override
    public void startEngine(int index) {
      startCount++;
      started = true;
      isLoaded = true;
    }
  }

  private static final class UpdateClaimErrorLeelaz extends UpdateFailureLeelaz {
    private final AssertionError claimFailure;
    private AssertionError cleanupFailure;

    private UpdateClaimErrorLeelaz(
        AssertionError claimFailure, AssertionError cleanupFailure) throws Exception {
      this.claimFailure = claimFailure;
      this.cleanupFailure = cleanupFailure;
    }

    @Override
    LifecycleCompletionClaim tryBeginLifecycleCompletion(Object owner, Leelaz frozenMirror) {
      throw claimFailure;
    }

    @Override
    void detachInitialEngineSyncAdmission(EngineManager.InitialEngineSyncAdmission admission) {
      super.detachInitialEngineSyncAdmission(admission);
      AssertionError failure = cleanupFailure;
      cleanupFailure = null;
      if (failure != null) {
        throw failure;
      }
    }
  }

  private static final class UpdateLeaseConflictLeelaz extends UpdateFailureLeelaz {
    private AssertionError cleanupFailure;

    private UpdateLeaseConflictLeelaz(AssertionError cleanupFailure) throws Exception {
      this.cleanupFailure = cleanupFailure;
    }

    @Override
    LifecycleCompletionClaim tryBeginLifecycleCompletion(Object owner, Leelaz frozenMirror) {
      return null;
    }

    @Override
    void detachInitialEngineSyncAdmission(EngineManager.InitialEngineSyncAdmission admission) {
      super.detachInitialEngineSyncAdmission(admission);
      AssertionError failure = cleanupFailure;
      cleanupFailure = null;
      if (failure != null) {
        throw failure;
      }
    }
  }

  private static final class UpdateFailureEngineManager extends EngineManager {
    private final Leelaz replacement;
    private final Error replacementStartFailure;
    private final Throwable createFailure;
    private int createAttemptCount;

    private UpdateFailureEngineManager(Leelaz replacement, Error replacementStartFailure) {
      this(replacement, replacementStartFailure, null);
    }

    private UpdateFailureEngineManager(
        Leelaz replacement, Error replacementStartFailure, Throwable createFailure) {
      super(List.of());
      this.replacement = replacement;
      this.replacementStartFailure = replacementStartFailure;
      this.createFailure = createFailure;
    }

    @Override
    protected Leelaz createUnstartedEngine(EngineData engineData) throws IOException {
      createAttemptCount++;
      if (createFailure instanceof IOException) {
        throw (IOException) createFailure;
      }
      if (createFailure instanceof RuntimeException) {
        throw (RuntimeException) createFailure;
      }
      if (createFailure instanceof Error) {
        throw (Error) createFailure;
      }
      return replacement;
    }

    @Override
    protected void startUpdateEngineReplacement(Thread replacementStart) {
      if (replacementStartFailure != null) {
        throw replacementStartFailure;
      }
      super.startUpdateEngineReplacement(replacementStart);
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {}

    @Override
    protected void showForegroundEngineLeaseInUse() {}
  }

  private static final class UpdateFailureState implements AutoCloseable {
    private final Leelaz previousPrimary = Lizzie.leelaz;
    private final Leelaz previousSecondary = Lizzie.leelaz2;
    private final Board previousBoard = Lizzie.board;
    private final LizzieFrame previousFrame = Lizzie.frame;
    private final Config previousConfig = Lizzie.config;
    private final JFontMenu previousEngineMenu = Menu.engineMenu;
    private final boolean previousEmpty = EngineManager.isEmpty;
    private final boolean previousUpdating = EngineManager.isUpdating;
    private final int previousEngineNo = EngineManager.currentEngineNo;
    private final int previousEngineNo2 = EngineManager.currentEngineNo2;
    private final int previousBoardWidth = Board.boardWidth;
    private final int previousBoardHeight = Board.boardHeight;
    private final UpdateForegroundLeelaz previousForegroundEngine;
    private final UpdateFailureEngineManager manager;

    private UpdateFailureState(UpdateFailureLeelaz replacement, Error replacementStartFailure)
        throws Exception {
      this(replacement, replacementStartFailure, null);
    }

    private UpdateFailureState(
        UpdateFailureLeelaz replacement,
        Error replacementStartFailure,
        Throwable createFailure)
        throws Exception {
      previousForegroundEngine = new UpdateForegroundLeelaz();
      previousForegroundEngine.oriEnginename = "update-target";
      previousForegroundEngine.started = true;
      previousForegroundEngine.isLoaded = true;
      manager =
          new UpdateFailureEngineManager(replacement, replacementStartFailure, createFailure);
    }

    private void install() throws Exception {
      Config config = allocate(Config.class);
      config.extraMode = ExtraMode.Normal;
      config.leelazConfig =
          new JSONObject()
              .put(
                  "engine-settings-list",
                  new JSONArray()
                      .put(
                          new JSONObject()
                              .put("command", "controlled-update-engine")
                              .put("name", "update-target")
                              .put("preload", false)
                              .put("width", 19)
                              .put("height", 19)
                              .put("komi", 7.5)));
      config.uiConfig = new JSONObject();
      Lizzie.config = config;
      Lizzie.frame = allocate(SilentSwitchFrame.class);
      Lizzie.board = preparedRestoreBoard();
      Lizzie.leelaz = previousForegroundEngine;
      Lizzie.leelaz2 = null;
      Menu.engineMenu = new SilentJFontMenu();
      Board.boardWidth = 19;
      Board.boardHeight = 19;
      EngineManager.isEmpty = false;
      EngineManager.isUpdating = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = -1;
    }

    @Override
    public void close() {
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.config = previousConfig;
      Menu.engineMenu = previousEngineMenu;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.isUpdating = previousUpdating;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
      Board.boardWidth = previousBoardWidth;
      Board.boardHeight = previousBoardHeight;
    }
  }

  private static final class UpdateEnginesState {
    private final int targetWidth;
    private final int targetHeight;
    private final boolean doubleEngine;
    private final boolean mirrorStartFails;
    private final Leelaz previousEngine = Lizzie.leelaz;
    private final Leelaz previousMirror = Lizzie.leelaz2;
    private final EngineManager previousEngineManager = Lizzie.engineManager;
    private final Board previousBoard = Lizzie.board;
    private final LizzieFrame previousFrame = Lizzie.frame;
    private final GtpConsolePane previousGtpConsole = Lizzie.gtpConsole;
    private final BottomToolbar previousToolbar = LizzieFrame.toolbar;
    private final Menu previousMenu = LizzieFrame.menu;
    private final Config previousConfig = Lizzie.config;
    private final JFontMenu previousEngineMenu = Menu.engineMenu;
    private final JFontMenu previousEngineMenu2 = Menu.engineMenu2;
    private final boolean previousEmpty = EngineManager.isEmpty;
    private final int previousEngineNo = EngineManager.currentEngineNo;
    private final int previousEngineNo2 = EngineManager.currentEngineNo2;
    private final int previousBoardWidth = Board.boardWidth;
    private final int previousBoardHeight = Board.boardHeight;
    private final UpdateForegroundLeelaz previousForegroundEngine;
    private final UpdateForegroundLeelaz previousSecondaryEngine;
    private final UpdateBoard board;
    private final TrustedUpdateEngineManager manager;
    private final FailingOuterUpdateSchedulerEngineManager schedulerManager;
    private final String updateEngineCommand;
    private final Path commandLog;
    private final Path startupGate;
    private final Path boardFenceGate;
    private final Path loadSgfFailure;
    private final Path catchUpGate;
    private final Path fenceFailure;
    private boolean cleanupLifecycleSettled;
    private boolean cleanupProcessesStopped;
    private boolean cleanupExecutorsStopped;
    private List<ScheduledExecutorService> capturedReaderExecutors = List.of();
    private boolean restored;

    private UpdateEnginesState(int targetWidth, int targetHeight) throws Exception {
      this(targetWidth, targetHeight, false);
    }

    private UpdateEnginesState(int targetWidth, int targetHeight, boolean doubleEngine)
        throws Exception {
      this(targetWidth, targetHeight, doubleEngine, false);
    }

    private UpdateEnginesState(
        int targetWidth, int targetHeight, boolean doubleEngine, boolean mirrorStartFails)
        throws Exception {
      this(targetWidth, targetHeight, doubleEngine, mirrorStartFails, false);
    }

    private UpdateEnginesState(
        int targetWidth,
        int targetHeight,
        boolean doubleEngine,
        boolean mirrorStartFails,
        boolean failSynchronizationScheduling)
        throws Exception {
      this.targetWidth = targetWidth;
      this.targetHeight = targetHeight;
      this.doubleEngine = doubleEngine;
      this.mirrorStartFails = mirrorStartFails;
      schedulerManager =
          failSynchronizationScheduling
              ? new FailingOuterUpdateSchedulerEngineManager(List.of())
              : null;
      previousForegroundEngine = new UpdateForegroundLeelaz();
      previousForegroundEngine.oriEnginename = "update-target";
      previousForegroundEngine.started = true;
      previousForegroundEngine.isLoaded = true;
      previousSecondaryEngine = doubleEngine ? new UpdateForegroundLeelaz() : null;
      if (previousSecondaryEngine != null) {
        previousSecondaryEngine.oriEnginename = "update-mirror";
        previousSecondaryEngine.started = true;
        previousSecondaryEngine.isLoaded = true;
      }
      commandLog = Files.createTempFile("lizzie-update-engine-", ".log");
      startupGate = Files.createTempFile("lizzie-update-engine-startup-", ".gate");
      boardFenceGate = Files.createTempFile("lizzie-update-engine-fence-", ".gate");
      loadSgfFailure = Files.createTempFile("lizzie-update-engine-loadsgf-", ".failure");
      catchUpGate = Files.createTempFile("lizzie-update-engine-catchup-", ".gate");
      fenceFailure = Files.createTempFile("lizzie-update-engine-fence-", ".failure");
      Files.delete(loadSgfFailure);
      Files.delete(startupGate);
      Files.delete(boardFenceGate);
      Files.delete(catchUpGate);
      Files.delete(fenceFailure);
      updateEngineCommand =
          updateEngineCommand(
              commandLog,
              startupGate,
              loadSgfFailure,
              boardFenceGate,
              catchUpGate,
              fenceFailure);
      board = allocate(UpdateBoard.class);
      BoardHistoryList history = historyWithStone(3, 3, 6.5);
      history.add(moveNode(15, 15, Stone.WHITE, true, 1));
      board.setHistory(history);
      manager =
          schedulerManager == null ? new TrustedUpdateEngineManager(List.of()) : schedulerManager;
    }

    private void install() {
      Config config = allocateUnchecked(Config.class);
      config.extraMode = doubleEngine ? ExtraMode.Double_Engine : ExtraMode.Normal;
      JSONObject engineConfig =
          new JSONObject()
              .put("command", updateEngineCommand)
              .put("name", "update-target")
              .put("preload", false)
              .put("width", targetWidth)
              .put("height", targetHeight)
              .put("komi", 7.5);
      JSONArray engines = new JSONArray().put(engineConfig);
      if (doubleEngine) {
        JSONObject mirrorConfig =
            new JSONObject(engineConfig.toString()).put("name", "update-mirror");
        if (mirrorStartFails) {
          // An unknown remote-compute command has no transport, so the mirror's startEngine
          // throws IOException before any process launches.
          mirrorConfig.put("command", "remote-compute://unavailable");
        }
        engines.put(mirrorConfig);
      }
      config.leelazConfig = new JSONObject().put("engine-settings-list", engines);
      config.uiConfig = new JSONObject();
      Lizzie.config = config;
      Lizzie.engineManager = manager;
      Lizzie.frame = allocateUnchecked(SilentSwitchFrame.class);
      Lizzie.gtpConsole = allocateUnchecked(SilentGtpConsole.class);
      LizzieFrame.toolbar = allocateUnchecked(SilentSwitchToolbar.class);
      LizzieFrame.toolbar.enginePkBlack = new JComboBox<>();
      LizzieFrame.toolbar.enginePkWhite = new JComboBox<>();
      LizzieFrame.menu = allocateUnchecked(SilentUpdateMenu.class);
      Menu.engineMenu = new JFontMenu();
      Menu.engineMenu2 = new JFontMenu();
      Lizzie.leelaz = previousForegroundEngine;
      Lizzie.leelaz2 = previousSecondaryEngine;
      Lizzie.board = board;
      Lizzie.engineStartupStatus.checking("engine.starting", "update replacement");
      Board.boardWidth = 19;
      Board.boardHeight = 19;
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      EngineManager.currentEngineNo2 = doubleEngine ? 1 : -1;
    }

    private void releaseStartup() throws Exception {
      awaitReplacementProcessLaunch(30_000L);
      // Both replacement fixtures block their first `name` on startupGate. Opening the
      // gate after only one name lets the ready engine start dual-engine loadsgf before
      // the second process exists, so the restore waits 5s for a response that never
      // comes. Later `name` commands wait on the fence gate, so this count is only safe
      // before the startup gate is written.
      waitForCommandCount(commandLog, "name", expectedReplacementProcesses(), 10_000L);
      Files.writeString(startupGate, "ready");
    }

    private int expectedReplacementProcesses() {
      return doubleEngine && !mirrorStartFails ? 2 : 1;
    }

    private void awaitReplacementProcessLaunch(long timeoutMillis) throws Exception {
      assertFalse(manager.engineList == null || manager.engineList.isEmpty());
      int expected = expectedReplacementProcesses();
      assertTrue(
          manager.engineList.size() >= expected,
          "replacement engine list is smaller than the expected process count");
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      for (int index = 0; index < expected; index++) {
        Leelaz replacement = manager.engineList.get(index);
        Process replacementProcess = null;
        while (replacementProcess == null && System.nanoTime() < deadline) {
          replacementProcess = (Process) getLeelazField(replacement, "process");
          if (replacementProcess == null) {
            Thread.sleep(10L);
          }
        }
        assertNotNull(
            replacementProcess, "timed out waiting for replacement process launch index=" + index);
        assertTrue(
            replacementProcess.isAlive(),
            "replacement process exited before sending name index=" + index);
      }
    }

    private void releaseBoardFence() throws Exception {
      Files.writeString(boardFenceGate, "ready");
    }
    private void releaseCatchUp() throws Exception {
      Files.writeString(catchUpGate, "ready");
    }

    private void failFence() throws Exception {
      Files.writeString(fenceFailure, "fail");
    }
    private void failLoadSgf() throws Exception {
      Files.writeString(loadSgfFailure, "fail");
    }

    private void restore() {
      if (restored) {
        return;
      }
      try {
        Files.writeString(startupGate, "ready");
      } catch (Exception ignored) {
      }
      try {
        releaseBoardFence();
      } catch (Exception ignored) {
      }
      try {
        releaseCatchUp();
      } catch (Exception ignored) {
      }
      List<Leelaz> replacementEngines = new ArrayList<>(manager.createdEngines);
      if (manager.engineList != null) {
        for (Leelaz engine : manager.engineList) {
          if (!replacementEngines.contains(engine)) replacementEngines.add(engine);
        }
      }
      List<Leelaz> lifecycleParticipants = new ArrayList<>(replacementEngines);
      lifecycleParticipants.add(previousForegroundEngine);
      if (previousSecondaryEngine != null) {
        lifecycleParticipants.add(previousSecondaryEngine);
      }
      cleanupLifecycleSettled = awaitReplacementLifecycleSettlement(lifecycleParticipants, 10_000L);
      CapturedReaderExecutors executorCapture = captureReaderExecutors(replacementEngines);
      capturedReaderExecutors = executorCapture.executors;
      cleanupProcessesStopped = stopReplacementProcesses(replacementEngines);
      boolean capturedExecutorsStopped =
          awaitCapturedReaderExecutorsStopped(capturedReaderExecutors, 2_000L);
      cleanupExecutorsStopped = executorCapture.complete && capturedExecutorsStopped;
      if (!cleanupLifecycleSettled) {
        // Drain late work for isolation, but never let test cleanup overwrite the production
        // settlement result captured before forceQuit.
        awaitReplacementLifecycleSettlement(lifecycleParticipants, 2_000L);
      }
      try {
        SwingUtilities.invokeAndWait(() -> {});
      } catch (Exception ignored) {
      }
      try {
        Files.deleteIfExists(commandLog);
        Files.deleteIfExists(startupGate);
        Files.deleteIfExists(loadSgfFailure);
        Files.deleteIfExists(boardFenceGate);
        Files.deleteIfExists(catchUpGate);
        Files.deleteIfExists(fenceFailure);
      } catch (Exception ignored) {
      }
      Lizzie.leelaz = previousEngine;
      Lizzie.leelaz2 = previousMirror;
      Lizzie.engineManager = previousEngineManager;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.gtpConsole = previousGtpConsole;
      LizzieFrame.toolbar = previousToolbar;
      LizzieFrame.menu = previousMenu;
      Lizzie.config = previousConfig;
      Menu.engineMenu = previousEngineMenu;
      Menu.engineMenu2 = previousEngineMenu2;
      EngineManager.isEmpty = previousEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      EngineManager.currentEngineNo2 = previousEngineNo2;
      Board.boardWidth = previousBoardWidth;
      Board.boardHeight = previousBoardHeight;
      restored = true;
      if (!cleanupLifecycleSettled || !cleanupProcessesStopped || !cleanupExecutorsStopped) {
        throw new AssertionError(
            "updateEngines teardown did not settle: lifecycleSettled="
                + cleanupLifecycleSettled
                + ", processesStopped="
                + cleanupProcessesStopped
                + ", executorsStopped="
                + cleanupExecutorsStopped);
      }
    }

    private static boolean awaitReplacementLifecycleSettlement(
        List<Leelaz> lifecycleParticipants, long timeoutMillis) {
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      while (System.nanoTime() < deadline) {
        boolean lifecycleActive = false;
        for (Leelaz engine : lifecycleParticipants) {
          if (engine != null && engine.hasExclusiveGtpWorkInProgress()) {
            lifecycleActive = true;
            break;
          }
        }
        if (!lifecycleActive) {
          return true;
        }
        try {
          Thread.sleep(10L);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
      for (Leelaz engine : lifecycleParticipants) {
        if (engine != null && engine.hasExclusiveGtpWorkInProgress()) {
          return false;
        }
      }
      return true;
    }

    private static boolean stopReplacementProcesses(List<Leelaz> replacementEngines) {
      return stopReplacementProcesses(replacementEngines, 2_000L);
    }

    private static boolean stopReplacementProcesses(
        List<Leelaz> replacementEngines, long productionExitTimeoutMillis) {
      boolean allStopped = true;
      for (Leelaz engine : replacementEngines) {
        Process runningProcess = null;
        try {
          runningProcess = (Process) getLeelazField(engine, "process");
          engine.forceQuit();
        } catch (Exception cleanupFailure) {
          allStopped = false;
        }
        if (runningProcess == null) {
          continue;
        }
        if (!awaitExactProcessExit(runningProcess, productionExitTimeoutMillis)) {
          // This is test-only leak prevention. A fallback can make teardown safe, but it must
          // never turn a missed production deadline green.
          allStopped = false;
          try {
            runningProcess.destroyForcibly();
          } catch (RuntimeException cleanupFailure) {
            allStopped = false;
          }
          if (!awaitExactProcessExit(runningProcess, 2_000L)) {
            allStopped = false;
          }
        }
        if (runningProcess.isAlive()) {
          allStopped = false;
        }
      }
      return allStopped;
    }

    private static CapturedReaderExecutors captureReaderExecutors(List<Leelaz> replacementEngines) {
      List<ScheduledExecutorService> captured = new ArrayList<>();
      boolean complete = true;
      for (Leelaz engine : replacementEngines) {
        try {
          Object binding = getLeelazField(engine, "readerStreamBinding");
          if (binding == null) {
            continue;
          }
          Object readerExecutorLock = getField(binding, "readerExecutorLock");
          synchronized (readerExecutorLock) {
            for (String fieldName : List.of("stdoutExecutor", "stderrExecutor")) {
              ScheduledExecutorService service =
                  (ScheduledExecutorService) getField(binding, fieldName);
              if (service != null
                  && captured.stream().noneMatch(capturedService -> capturedService == service)) {
                captured.add(service);
              }
            }
          }
        } catch (Exception captureFailure) {
          complete = false;
        }
      }
      return new CapturedReaderExecutors(List.copyOf(captured), complete);
    }

    private static boolean awaitExactProcessExit(Process process, long timeoutMillis) {
      boolean interrupted = false;
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      try {
        while (process.isAlive()) {
          long remaining = deadline - System.nanoTime();
          if (remaining <= 0L) {
            break;
          }
          try {
            if (process.waitFor(remaining, TimeUnit.NANOSECONDS)) {
              break;
            }
          } catch (InterruptedException interruption) {
            interrupted = true;
          }
        }
        return !process.isAlive();
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }

    private static boolean awaitCapturedReaderExecutorsStopped(
        List<ScheduledExecutorService> capturedExecutors, long timeoutMillis) {
      boolean allStopped = true;
      long productionDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      List<ScheduledExecutorService> fallbackCleanup = new ArrayList<>();
      for (ScheduledExecutorService service : capturedExecutors) {
        boolean shutdownByProduction = service.isShutdown();
        boolean terminatedByProduction =
            shutdownByProduction && awaitExactExecutorTerminationUntil(service, productionDeadline);
        if (!terminatedByProduction) {
          allStopped = false;
          fallbackCleanup.add(service);
        }
      }
      for (ScheduledExecutorService service : fallbackCleanup) {
        service.shutdownNow();
      }
      long fallbackDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      for (ScheduledExecutorService service : fallbackCleanup) {
        awaitExactExecutorTerminationUntil(service, fallbackDeadline);
      }
      return allStopped;
    }

    private static final class CapturedReaderExecutors {
      private final List<ScheduledExecutorService> executors;
      private final boolean complete;

      private CapturedReaderExecutors(List<ScheduledExecutorService> executors, boolean complete) {
        this.executors = executors;
        this.complete = complete;
      }
    }

    private static boolean awaitExactExecutorTerminationUntil(
        ScheduledExecutorService service, long deadlineNanos) {
      boolean interrupted = false;
      try {
        while (!service.isTerminated()) {
          long remaining = deadlineNanos - System.nanoTime();
          if (remaining <= 0L) {
            break;
          }
          try {
            if (service.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
              break;
            }
          } catch (InterruptedException interruption) {
            interrupted = true;
          }
        }
        return service.isTerminated();
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }

    private static <T> T allocateUnchecked(Class<T> type) {
      try {
        return allocate(type);
      } catch (Exception failure) {
        throw new AssertionError(failure);
      }
    }

    private static String updateEngineCommand(
        Path commandLog,
        Path startupGate,
        Path loadSgfFailure,
        Path boardFenceGate,
        Path catchUpGate,
        Path fenceFailure)
        throws Exception {
      boolean windows =
          System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
      Path javaExecutable =
          Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java")
              .toAbsolutePath()
              .normalize();
      Path testClasses =
          Path.of(
                  UpdateEngineGtpFixture.class
                      .getProtectionDomain()
                      .getCodeSource()
                      .getLocation()
                      .toURI())
              .toAbsolutePath()
              .normalize();
      return commandQuote(javaExecutable.toString())
          + " -cp "
          + commandQuote(testClasses.toString())
          + " "
          + UpdateEngineGtpFixture.class.getName()
          + " "
          + commandQuote(commandLog.toString())
          + " "
          + commandQuote(startupGate.toString())
          + " "
          + commandQuote(loadSgfFailure.toString())
          + " "
          + commandQuote(boardFenceGate.toString())
          + " "
          + commandQuote(catchUpGate.toString())
          + " "
          + commandQuote(fenceFailure.toString());
    }

    private static String commandQuote(String value) {
      if (value.indexOf('"') >= 0) {
        throw new IllegalArgumentException("command argument contains a double quote: " + value);
      }
      return "\"" + value + "\"";
    }
  }

  private static class UpdateForegroundLeelaz extends Leelaz {
    private Runnable onForceQuit;

    /** Runs once, right after a rebuild has stopped every engine. */
    private Runnable onStopped;

    @Override
    public void notPondering() {
      super.notPondering();
      if (!EngineManager.isEmpty || onStopped == null) return;
      Runnable stopped = onStopped;
      onStopped = null;
      stopped.run();
    }

    @Override
    public void normalQuit() {
      started = false;
    }

    protected UpdateForegroundLeelaz() throws Exception {
      super("");
    }

    @Override
    public void forceQuit() {
      if (onForceQuit != null) {
        onForceQuit.run();
      }
      started = false;
    }
  }

  private static final class UpdateBoard extends Board {
    private int clearCount;
    private int rootRestoreCount;
    private ArrayList<featurecat.lizzie.rules.Movelist> rootMoves;
    private Double rootKomi;

    /** Whether a start gives its engines the moves, and not only this record of them. */
    private boolean sendsRootMoves;

    /** Whether the thread that has both engines restored goes on only after the secondary. */
    private boolean awaitsSecondaryRestore;

    @Override
    public synchronized void resendMoveToEachEngine(
        Leelaz primary, Leelaz secondary, java.util.function.Consumer<Boolean> settled) {
      super.resendMoveToEachEngine(primary, secondary, settled);
      if (!awaitsSecondaryRestore) return;
      try {
        java.util.concurrent.Future<?> restored = RunningPair.restoreQueue().submit(() -> {});
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        // The restore needs this board, which the caller holds as well.
        while (!restored.isDone() && System.nanoTime() < deadline) wait(5L);
      } catch (Exception failure) {
        throw new AssertionError(failure);
      }
    }

    @Override
    public void clear(boolean isEngineGame) {
      clearCount++;
      setHistory(new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight)));
    }

    /** The real decision, with the clear above: this board has no window to reset. */
    @Override
    public int[] reopenOnlyBoardIfEmpty(int width, int height) {
      if (hasNothingToKeep() && (width != Board.boardWidth || height != Board.boardHeight)) {
        Board.boardWidth = width;
        Board.boardHeight = height;
        GameInfo before = getHistory().getGameInfo();
        clear(false);
        if (before.hasOwnKomi()) {
          getHistory().getGameInfo().copyKomiOriginFrom(before);
          getHistory().getGameInfo().setKomi(before.getKomi());
        }
      }
      return new int[] {Board.boardWidth, Board.boardHeight};
    }

    @Override
    public void resendMoveToEngine(
        Leelaz engine,
        boolean loadEngine,
        ExactSnapshotEngineRestore.PreparedRestore preparedRestore) {
      preparedRestore.execute();
    }

    @Override
    public void resendMoveToEngineFromRoot(
        Leelaz engine,
        Leelaz mirrorEngine,
        boolean loadEngine,
        boolean isEngineGame,
        ArrayList<featurecat.lizzie.rules.Movelist> moves,
        Double gameKomi) {
      rootRestoreCount++;
      rootMoves = featurecat.lizzie.rules.Movelist.copyList(moves);
      rootKomi = gameKomi;
      if (sendsRootMoves) {
        super.resendMoveToEngineFromRoot(
            engine, mirrorEngine, loadEngine, isEngineGame, moves, gameKomi);
      }
    }
  }

  private static final class SilentUpdateMenu extends Menu {
    @Override
    public void toggleDoubleMenuGameStatus() {}

    @Override
    public void updateEngineMenu() {}

    @Override
    public void changeEngineIcon(int index, int mode) {}

    @Override
    public void changeEngineIcon2(int index, int mode) {}

    @Override
    public void changeicon(int index) {}

    @Override
    public void updateMenuStatusForEngine() {}

    @Override
    public void showPda(boolean show) {}
  }

  private static final class BlockingStoppedIconMenu extends Menu {
    private CountDownLatch iconMutationEntered;
    private CountDownLatch allowIconMutation;
    private volatile boolean mutationOnEdt;
    private volatile int lastPrimaryMode = -1;

    @Override
    public void changeEngineIcon(int index, int mode) {
      mutationOnEdt = SwingUtilities.isEventDispatchThread();
      if (mode == 0) {
        iconMutationEntered.countDown();
        try {
          if (!allowIconMutation.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("timed out waiting to release stopped-icon mutation");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
      }
      lastPrimaryMode = mode;
    }

    @Override
    public void changeEngineIcon2(int index, int mode) {}
  }

  private static final class LeaseConflictEngineManager extends EngineManager {
    private int leaseConflictCount;

    private LeaseConflictEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void showForegroundEngineLeaseInUse() {
      leaseConflictCount++;
    }
  }

  private static final class HistorySwapBoard extends Board {
    private BoardHistoryList firstHistory;
    private BoardHistoryList secondHistory;
    private int historyCalls;

    @Override
    public BoardHistoryList getHistory() {
      historyCalls++;
      return historyCalls <= 3 ? firstHistory : secondHistory;
    }

    @Override
    public ArrayList<featurecat.lizzie.rules.Movelist> getMoveList() {
      return new ArrayList<>();
    }

    @Override
    public void resendMoveToEngine(
        Leelaz engine,
        boolean loadEngine,
        ExactSnapshotEngineRestore.PreparedRestore preparedRestore) {
      preparedRestore.execute();
      throw new PreparedRestoreObserved();
    }
  }

  private static final class SilentSwitchToolbar extends BottomToolbar {
    @Override
    public void enableDisabelForEngineGame(boolean enable) {}

    @Override
    public void reSetButtonLocation() {}
  }

  private static class RecordingSwitchLeelaz extends Leelaz {
    private final List<String> commands = new ArrayList<>();
    private Runnable onLifecycleReservation;
    private String loadedSgf = "";
    private int boardSynchronizationConfirmations;
    private Runnable boardSynchronizationCompletion;
    private int ponderCount;
    private int responseFreshenedAfterPonderCount = -1;

    protected RecordingSwitchLeelaz() throws Exception {
      super("");
      ExactSnapshotRestoreProtocolFixture.install(
          this,
          command -> {
            commands.add(command);
            if (command.startsWith("loadsgf ")) {
              loadedSgf = Files.readString(Path.of(command.substring("loadsgf ".length())));
            }
            return ExactSnapshotRestoreProtocolFixture.Response.success();
          });
    }

    @Override
    public void sendCommand(String command) {
      commands.add(command);
    }

    @Override
    public void nameCmdfornoponder() {
      commands.add("name");
    }

    @Override
    public ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation() {
      return beginLifecycleReservation(null);
    }

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      return beginLifecycleReservation(owner);
    }

    private ExclusiveGtpLifecycleReservation beginLifecycleReservation(Object owner) {
      if (onLifecycleReservation != null) {
        onLifecycleReservation.run();
      }
      return owner == null
          ? super.beginExclusiveGtpLifecycleReservation()
          : super.beginExclusiveGtpLifecycleReservation(owner);
    }

    @Override
    public void notPondering() {}

    @Override
    public void clearBestMoves() {}

    @Override
    public void ponder() {
      ponderCount++;
      Pondering();
    }

    @Override
    public void setResponseUpToDate() {
      super.setResponseUpToDate();
      responseFreshenedAfterPonderCount = ponderCount;
    }

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      boardSynchronizationConfirmations++;
      boardSynchronizationCompletion = onSuccess;
    }

    void completeBoardSynchronization() {
      Runnable completion = boardSynchronizationCompletion;
      boardSynchronizationCompletion = null;
      if (completion != null) {
        completion.run();
      }
    }

    @Override
    public void loadSgf(Path sgfFile, Runnable afterConsumed) {
          try {
        loadedSgf = Files.readString(sgfFile);
          } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
          }
      afterConsumed.run();
    }
  }

  private static final class PreflightFailureLeelaz extends RecordingSwitchLeelaz {
    private final AssertionError preflightFailure =
        new AssertionError("controlled restart receipt preflight failure");
    private int preflightCount;
    private int detachCount;

    private PreflightFailureLeelaz() throws Exception {
      super();
    }

    @Override
    Runnable withCurrentRestartBootstrapReceipt(Runnable action) {
      preflightCount++;
      throw preflightFailure;
    }

    @Override
    void detachInitialEngineSyncAdmission(EngineManager.InitialEngineSyncAdmission admission) {
      detachCount++;
      super.detachInitialEngineSyncAdmission(admission);
    }
  }

  private static class RebindingSynchronizationFailureLeelaz
      extends RecordingSwitchLeelaz {
    private final AssertionError synchronizationFailure =
        new AssertionError("controlled synchronization failure");
    boolean failSynchronization;
    private boolean failResponseFreshening;
    private RuntimeException responseFresheningFailure;
    private int normalQuitCount;
    int notPonderingCount;
    private int responseFresheningCount;
    private final CountDownLatch twoNotPonderingCalls = new CountDownLatch(2);

    private RebindingSynchronizationFailureLeelaz() throws Exception {
      super();
    }

    @Override
    public synchronized void notPondering() {
      notPonderingCount++;
      twoNotPonderingCalls.countDown();
      if (failSynchronization) {
        failSynchronization = false;
        throw synchronizationFailure;
      }
      super.notPondering();
    }

    @Override
    public void setResponseUpToDate() {
      responseFresheningCount++;
      if (failResponseFreshening) {
        if (responseFresheningFailure != null) {
          throw responseFresheningFailure;
        }
        throw synchronizationFailure;
      }
      super.setResponseUpToDate();
    }

    @Override
    public void normalQuit() {
      normalQuitCount++;
    }
  }

  private static final class LockOrderingSynchronizationFailureLeelaz
      extends RebindingSynchronizationFailureLeelaz {
    private final CountDownLatch failureActionEntered = new CountDownLatch(1);
    private final CountDownLatch allowFailureActionSelection = new CountDownLatch(1);
    private final CountDownLatch failureActionCompleted = new CountDownLatch(1);
    private Object selectionLock;

    private LockOrderingSynchronizationFailureLeelaz() throws Exception {
      super();
    }

    @Override
    Runnable currentRestartBoardSynchronizationFailureAction(String detail) {
      return () -> {
        failureActionEntered.countDown();
        awaitLatch(allowFailureActionSelection);
        synchronized (selectionLock) {
          failureActionCompleted.countDown();
        }
      };
    }
  }

  private static final class BlockingFailureActionSynchronizationLeelaz
      extends RebindingSynchronizationFailureLeelaz {
    private final CountDownLatch failureActionEntered = new CountDownLatch(1);
    private final CountDownLatch allowFailureAction = new CountDownLatch(1);
    private final CountDownLatch failureActionCompleted = new CountDownLatch(1);

    private BlockingFailureActionSynchronizationLeelaz() throws Exception {
      super();
    }

    @Override
    Runnable currentRestartBoardSynchronizationFailureAction(String detail) {
      return () -> {
        failureActionEntered.countDown();
        awaitLatch(allowFailureAction);
        failureActionCompleted.countDown();
      };
    }
  }

  private static final class FailingDetachRecordingSwitchLeelaz
      extends RecordingSwitchLeelaz {
    private final AssertionError closeFailure =
        new AssertionError("controlled ordinary lifecycle close failure");

    private FailingDetachRecordingSwitchLeelaz() throws Exception {
      super();
    }

    @Override
    void detachInitialEngineSyncAdmission(EngineManager.InitialEngineSyncAdmission admission) {
      super.detachInitialEngineSyncAdmission(admission);
      throw closeFailure;
    }
  }

  private static final class BlockingDetachRecordingSwitchLeelaz
      extends RecordingSwitchLeelaz {
    private final CountDownLatch detachEntered = new CountDownLatch(1);
    private final CountDownLatch allowDetach = new CountDownLatch(1);

    private BlockingDetachRecordingSwitchLeelaz() throws Exception {
      super();
    }

    @Override
    void detachInitialEngineSyncAdmission(EngineManager.InitialEngineSyncAdmission admission) {
      super.detachInitialEngineSyncAdmission(admission);
      detachEntered.countDown();
      awaitLatch(allowDetach);
    }
  }

  private static final class BlockingRollbackRecoveryLeelaz extends RecordingSwitchLeelaz {
    private final CountDownLatch reservationEntered = new CountDownLatch(1);
    private final CountDownLatch allowReservation = new CountDownLatch(1);
    private final CountDownLatch recoveryCompleted = new CountDownLatch(1);
    private final AtomicInteger reservationCount = new AtomicInteger();

    private BlockingRollbackRecoveryLeelaz() throws Exception {
      super();
    }

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      reservationCount.incrementAndGet();
      reservationEntered.countDown();
      awaitLatch(allowReservation);
      return super.beginExclusiveGtpLifecycleReservation(owner);
    }

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      try {
        onSuccess.run();
      } finally {
        recoveryCompleted.countDown();
      }
    }
  }

  private static final class RecordingPdaMenu extends Menu {
    private List<Leelaz> engines = new ArrayList<>();

    @Override
    public void showPdaForEngine(Leelaz engine, long primaryGeneration, boolean show) {
      engines.add(engine);
    }

    @Override
    public void updateMenuStatusForEngine() {}

    @Override
    public void changeEngineIcon(int index, int mode) {}

    @Override
    public void changeEngineIcon2(int index, int mode) {}
  }

  private static final class RestartIndexTestEnvironment implements AutoCloseable {
    private final Leelaz previousPrimary = Lizzie.leelaz;
    private final Leelaz previousSecondary = Lizzie.leelaz2;
    private final Board previousBoard = Lizzie.board;
    private final LizzieFrame previousFrame = Lizzie.frame;
    private final BottomToolbar previousToolbar = LizzieFrame.toolbar;
    private final Menu previousMenu = LizzieFrame.menu;
    private final JFontMenu previousEngineMenu = Menu.engineMenu;
    private final BoardRenderer previousBoardRenderer = LizzieFrame.boardRenderer;
    private final Config previousConfig = Lizzie.config;
    private final boolean previousEmpty = EngineManager.isEmpty;
    private final int previousEngineNo = EngineManager.currentEngineNo;
    private final int previousEngineNo2 = EngineManager.currentEngineNo2;
    private final DeferredBoardSynchronizationEngineManager manager;

    private RestartIndexTestEnvironment(
        List<RestartIndexLeelaz> engines, int primaryIndex, int secondaryIndex) throws Exception {
      List<Leelaz> catalog = new ArrayList<>(engines);
      manager = new DeferredBoardSynchronizationEngineManager(catalog);
      Config config = allocate(Config.class);
      config.fastChange = true;
      config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config = config;
      Lizzie.frame = allocate(CountingRestartFrame.class);
      LizzieFrame.toolbar = allocate(SilentSwitchToolbar.class);
      LizzieFrame.menu = allocate(SilentUpdateMenu.class);
      Menu.engineMenu = new SilentJFontMenu();
      LizzieFrame.boardRenderer = new BoardRenderer(false);
      Lizzie.board = preparedRestoreBoard();
      engines.forEach(
          engine -> {
            engine.started = true;
            engine.isLoaded = true;
          });
      Lizzie.leelaz = catalog.get(primaryIndex);
      Lizzie.leelaz2 = catalog.get(secondaryIndex);
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = primaryIndex;
      EngineManager.currentEngineNo2 = secondaryIndex;
    }

    private void completeDeferredSwitch() {
      Runnable synchronization = manager.synchronization;
      manager.synchronization = null;
      if (synchronization != null) {
        synchronization.run();
      }
      Runnable completion = manager.afterSync;
      manager.afterSync = null;
      if (completion != null) {
        completion.run();
      }
    }

    @Override
    public void close() throws Exception {
      Throwable completionFailure = null;
      try {
        completeDeferredSwitch();
        SwingUtilities.invokeAndWait(() -> {});
      } catch (Throwable failure) {
        completionFailure = failure;
      } finally {
        Lizzie.leelaz = previousPrimary;
        Lizzie.leelaz2 = previousSecondary;
        Lizzie.board = previousBoard;
        Lizzie.frame = previousFrame;
        LizzieFrame.toolbar = previousToolbar;
        LizzieFrame.menu = previousMenu;
        Menu.engineMenu = previousEngineMenu;
        LizzieFrame.boardRenderer = previousBoardRenderer;
        Lizzie.config = previousConfig;
        EngineManager.isEmpty = previousEmpty;
        EngineManager.currentEngineNo = previousEngineNo;
        EngineManager.currentEngineNo2 = previousEngineNo2;
      }
      if (completionFailure instanceof Exception) {
        throw (Exception) completionFailure;
      }
      if (completionFailure instanceof Error) {
        throw (Error) completionFailure;
      }
    }
  }

  private static final class RestartIndexLeelaz extends Leelaz {
    private int shutdownCount;
    private int startIndex = -1;

    private RestartIndexLeelaz(String command) throws Exception {
      super(command);
      ExactSnapshotRestoreProtocolFixture.install(
          this, ignored -> ExactSnapshotRestoreProtocolFixture.Response.success());
    }

    @Override
    public void shutdown() {
      shutdownCount++;
      started = false;
    }

    @Override
    public void startEngine(int index) {
      startIndex = index;
      started = true;
      isLoaded = true;
      isCheckingName = false;
    }

    @Override
    void initializeAfterExplicitRestartBoardSynchronization(boolean resumePonder) {}

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      onSuccess.run();
    }
  }

  private static final class RecordingSwitchBoard extends Board {
    private boolean preparedRestoreReceived;

    @Override
    public void resendMoveToEngine(
        Leelaz engine,
        boolean loadEngine,
        ExactSnapshotEngineRestore.PreparedRestore preparedRestore) {
      preparedRestoreReceived = true;
      preparedRestore.execute();
      throw new PreparedRestoreObserved();
    }
  }

  private static final class PreparedRestoreObserved extends RuntimeException {}

  private static final class TargetChangingList extends AbstractList<Leelaz> {
    private final Leelaz current;
    private final Leelaz firstTarget;
    private final Leelaz laterTarget;
    private int targetReads;

    private TargetChangingList(Leelaz current, Leelaz firstTarget, Leelaz laterTarget) {
      this.current = current;
      this.firstTarget = firstTarget;
      this.laterTarget = laterTarget;
    }

    @Override
    public Leelaz get(int index) {
      if (index == 0) {
        return current;
      }
      if (index == 1) {
        return targetReads++ == 0 ? firstTarget : laterTarget;
      }
      throw new IndexOutOfBoundsException(index);
    }

    @Override
    public int size() {
      return 2;
    }
  }

  private static final class DeferredBoardSynchronizationEngineManager extends EngineManager {
    private Runnable synchronization;
    private Runnable afterSync;
    private Leelaz synchronizationEngine;

    private DeferredBoardSynchronizationEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void synchronizeEngineWhenReady(
        Leelaz engine, Runnable synchronization, Runnable afterSync) {
      this.synchronizationEngine = engine;
      this.synchronization = synchronization;
      this.afterSync = afterSync;
    }

    @Override
    protected void showSameEngineSelection() {}
  }
  private static final class SetupGuardEngineManager extends EngineManager {
    private int setupModeBlockCount;

    private SetupGuardEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void showSetupModeEngineUnavailable() {
      setupModeBlockCount++;
    }
  }

  private static final class CountingRestartFrame extends LizzieFrame {
    private int reSetLocCount;


    @Override
    public void reSetLoc() {
      reSetLocCount++;
    }

    @Override
    public boolean resetMovelistFrameandAnalysisFrame() {
      return false;
    }

    @Override
    public void requestProblemListRefresh() {}

    @Override
    public void refresh() {}
  }

  private static final class CountingRestartMenu extends Menu {
    private int updateCount;

    @Override
    public void changeicon(int index) {}

    @Override
    public void changeEngineIcon(int index, int mode) {}

    @Override
    public void showPda(boolean show) {}

    @Override
    public void updateMenuStatusForEngine() {
      updateCount++;
    }
  }


  private static final class OrderedLifecycleLeelaz extends Leelaz {
    private final String name;
    private final List<String> reservationOrder;
    private final boolean rejectReservation;
    private int reservationAttempts;

    private OrderedLifecycleLeelaz(
        String name, List<String> reservationOrder, boolean rejectReservation) throws Exception {
      super("");
      this.name = name;
      this.reservationOrder = reservationOrder;
      this.rejectReservation = rejectReservation;
    }

    @Override
    public ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation() {
      return beginLifecycleReservation(null);
    }

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      return beginLifecycleReservation(owner);
    }

    private ExclusiveGtpLifecycleReservation beginLifecycleReservation(Object owner) {
      reservationAttempts++;
      reservationOrder.add(name);
      if (rejectReservation) {
        return null;
      }
      return owner == null
          ? super.beginExclusiveGtpLifecycleReservation()
          : super.beginExclusiveGtpLifecycleReservation(owner);
    }
  }

  private static final class ThrowingLifecycleLeelaz extends Leelaz {
    private final String name;
    private final List<String> reservationOrder;
    private final RuntimeException runtimeFailure;
    private final Error errorFailure;

    private ThrowingLifecycleLeelaz(
        String name, List<String> reservationOrder, RuntimeException failure) throws Exception {
      super("");
      this.name = name;
      this.reservationOrder = reservationOrder;
      this.runtimeFailure = failure;
      this.errorFailure = null;
    }

    private ThrowingLifecycleLeelaz(String name, List<String> reservationOrder, Error failure)
        throws Exception {
      super("");
      this.name = name;
      this.reservationOrder = reservationOrder;
      this.runtimeFailure = null;
      this.errorFailure = failure;
    }

    @Override
    public ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation() {
      return failReservation();
    }

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      return failReservation();
    }

    private ExclusiveGtpLifecycleReservation failReservation() {
      reservationOrder.add(name);
      if (runtimeFailure != null) {
        throw runtimeFailure;
      }
      throw errorFailure;
    }
  }

  private static final class FenceTrackingLeelaz extends Leelaz {
    private Runnable confirmation;
    private Consumer<String> rejection;

    private FenceTrackingLeelaz() throws Exception {
      super("");
    }

    @Override
    void initializeAfterExplicitRestartBoardSynchronization(boolean resumePonder) {}

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      confirmation = onSuccess;
      rejection = onFailure;
    }
  }

  private static final class ReceiptAwareFenceLeelaz extends Leelaz {
    private boolean receiptSeenByBoardFence;

    private ReceiptAwareFenceLeelaz() throws Exception {
      super("");
      isKatago = true;
      commandLists.addAll(List.of("stop", "boardsize", "komi", "kata-analyze"));
    }

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      receiptSeenByBoardFence = hasRestartBootstrapReceiptContext(this);
      onSuccess.run();
    }
  }

  private static final class ReceiptSynchronizationEngineManager extends EngineManager {
    private final CountDownLatch completed = new CountDownLatch(1);

    private ReceiptSynchronizationEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    private void synchronize(Leelaz engine, Runnable afterSync) {
      synchronize(engine, () -> {}, afterSync);
    }

    private void synchronize(Leelaz engine, Runnable synchronization, Runnable afterSync) {
      synchronizeEngineWhenReady(
          engine,
          synchronization,
          () -> {
            afterSync.run();
            completed.countDown();
          });
    }
  }

  private static final class RecoverySwitchEngineManager extends EngineManager {
    private final Leelaz target;
    private Runnable afterSync;
    private int failureCount;

    private RecoverySwitchEngineManager(List<Leelaz> engines, Leelaz target) {
      super(engines);
      this.target = target;
    }

    @Override
    protected void switchEngineInternal(
        int index, boolean isMain, PreparedEngineSwitch preparedSwitch, Runnable afterSync) {
      Lizzie.leelaz = target;
      target.started = true;
      target.isLoaded = true;
      this.afterSync = afterSync;
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount++;
    }
  }

  private static final class ReadinessFailureEngineManager extends EngineManager {
    private final Leelaz target;
    private final long timeoutMillis;
    private final CountDownLatch completed = new CountDownLatch(1);
    private final CountDownLatch failurePresented = new CountDownLatch(1);
    private int failureCount;
    private int synchronizationCount;

    private ReadinessFailureEngineManager(List<Leelaz> engines, Leelaz target, long timeoutMillis) {
      super(engines);
      this.target = target;
      this.timeoutMillis = timeoutMillis;
    }

    @Override
    protected void switchEngineInternal(
        int index, boolean isMain, PreparedEngineSwitch preparedSwitch, Runnable afterSync) {
      installPreparedSynchronizationFailureAuthority(this, preparedSwitch, target, isMain);
      synchronizeEngineWhenReady(
          target,
          () -> synchronizationCount++,
          () -> {
            afterSync.run();
            completed.countDown();
          });
    }

    @Override
    protected long engineSynchronizationTimeoutMillis(Leelaz engine) {
      return timeoutMillis;
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount++;
      failurePresented.countDown();
    }
  }

  private static final class ControlledReadinessEngineManager extends EngineManager {
    private final Leelaz target;
    private final long timeoutMillis;
    private final CountDownLatch synchronizationStarted = new CountDownLatch(1);
    private final CountDownLatch allowSynchronizationToComplete = new CountDownLatch(1);
    private final CountDownLatch completed = new CountDownLatch(1);
    private final CountDownLatch failurePresented = new CountDownLatch(1);
    private int failureCount;
    private int synchronizationCount;

    private ControlledReadinessEngineManager(
        List<Leelaz> engines, Leelaz target, long timeoutMillis) {
      super(engines);
      this.target = target;
      this.timeoutMillis = timeoutMillis;
    }

    @Override
    protected void switchEngineInternal(
        int index, boolean isMain, PreparedEngineSwitch preparedSwitch, Runnable afterSync) {
      installPreparedSynchronizationFailureAuthority(this, preparedSwitch, target, isMain);
      synchronizeEngineWhenReady(
          target,
          () -> {
            synchronizationStarted.countDown();
            await(allowSynchronizationToComplete);
            synchronizationCount++;
          },
          () -> {
            afterSync.run();
            completed.countDown();
          });
    }

    @Override
    protected long engineSynchronizationTimeoutMillis(Leelaz engine) {
      return timeoutMillis;
    }

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
      failureCount++;
      failurePresented.countDown();
    }

    private static void await(CountDownLatch latch) {
      try {
        latch.await();
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("controlled board synchronization interrupted", ex);
      }
    }
  }

  private static final class ControlledReadinessLeelaz extends Leelaz {
    private final AtomicInteger loadedReadCount = new AtomicInteger();
    private final CountDownLatch firstLoadedReadEntered = new CountDownLatch(1);
    private final CountDownLatch allowFirstLoadedRead = new CountDownLatch(1);
    private final CountDownLatch secondLoadedReadEntered = new CountDownLatch(1);
    private final CountDownLatch allowSecondLoadedRead = new CountDownLatch(1);
    private final CountDownLatch thirdLoadedReadEntered = new CountDownLatch(1);
    private final CountDownLatch allowThirdLoadedRead = new CountDownLatch(1);
    private final long tuningTimeoutMillis;

    private ControlledReadinessLeelaz(long tuningTimeoutMillis) throws Exception {
      super("");
      this.tuningTimeoutMillis = tuningTimeoutMillis;
    }

    @Override
    public boolean isLoaded() {
      int read = loadedReadCount.incrementAndGet();
      if (read == 1) {
        firstLoadedReadEntered.countDown();
        await(allowFirstLoadedRead);
      } else if (read == 2) {
        secondLoadedReadEntered.countDown();
        await(allowSecondLoadedRead);
      } else if (read == 3) {
        thirdLoadedReadEntered.countDown();
        await(allowThirdLoadedRead);
      }
      return super.isLoaded();
    }

    @Override
    long engineTuningSynchronizationTimeoutMillis() {
      return tuningTimeoutMillis;
    }

    private void releaseLoadedReads() {
      allowFirstLoadedRead.countDown();
      allowSecondLoadedRead.countDown();
      allowThirdLoadedRead.countDown();
    }

    private static void await(CountDownLatch latch) {
      try {
        latch.await();
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("controlled readiness read interrupted", ex);
      }
    }
  }

  private static final class TrackingShutdownLeelaz extends Leelaz {
    private int shutdownCount;

    private TrackingShutdownLeelaz() throws Exception {
      super("");
    }

    @Override
    public void shutdown() {
      shutdownCount++;
    }

    @Override
    public void normalQuit() {
      shutdownCount++;
    }
  }

  private static final class TrackingRestartLeelaz extends Leelaz {
    private final CountDownLatch processDeadCheckEntered = new CountDownLatch(1);
    private final CountDownLatch releaseProcessDeadCheck = new CountDownLatch(1);
    private final CountDownLatch secondProcessDeadCheckEntered = new CountDownLatch(1);
    private final CountDownLatch releaseSecondProcessDeadCheck = new CountDownLatch(1);
    private final CountDownLatch restartCompleted = new CountDownLatch(1);
    private boolean processDead;
    private boolean blockProcessDeadCheck;
    private boolean blockSecondProcessDeadCheck;
    private int processDeadCheckCount;
    private int restartCount;

    private TrackingRestartLeelaz() throws Exception {
      super("");
    }

    @Override
    public boolean isProcessDead() {
      processDeadCheckCount++;
      if (blockProcessDeadCheck) {
        processDeadCheckEntered.countDown();
        await(releaseProcessDeadCheck);
      }
      if (blockSecondProcessDeadCheck && processDeadCheckCount == 2) {
        secondProcessDeadCheckEntered.countDown();
        await(releaseSecondProcessDeadCheck);
      }
      return processDead;
    }

    @Override
    public void normalQuit() {
      // The controlled remote transport is already dead; the automatic restart start
      // must not touch real transport or UI state.
    }

    @Override
    public void startEngine(int index) {
      restartCount++;
      // Mark the engine stopped so automatic restart readiness fails fast and the attempt's
      // completion claim is released deterministically without touching a real board or streams.
      started = false;
      restartCompleted.countDown();
    }

    private static void await(CountDownLatch latch) {
      try {
        latch.await();
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("controlled restart check interrupted", ex);
      }
    }
  }
}
