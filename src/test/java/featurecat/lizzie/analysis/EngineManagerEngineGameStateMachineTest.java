package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.enginegame.EngineGameSide;
import featurecat.lizzie.enginegame.EngineGamePlan;
import featurecat.lizzie.enginegame.EngineGamePlans;
import featurecat.lizzie.analysis.remote.EngineTransport;
import featurecat.lizzie.gui.BottomToolbar;
import featurecat.lizzie.gui.DesktopTimeControl;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.EngineCountDown;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.util.StoneSoundTestSupport;
import java.awt.Window;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class EngineManagerEngineGameStateMachineTest {
  /** Watchdogs that production would run on a JVM-wide thread five seconds after a test. */
  private static final Queue<Runnable> PENDING_WATCHDOGS = new ConcurrentLinkedQueue<>();

  private EngineManager previousManager;
  private Leelaz previousPrimary;
  private Leelaz previousSecondary;
  private Config previousConfig;
  private LizzieFrame previousFrame;
  private BottomToolbar previousToolbar;
  private Menu previousMenu;
  private JFontMenu previousEngineMenu;
  private Board previousBoard;
  private GtpConsolePane previousGtpConsole;
  private boolean previousEmpty;
  private int previousEngineNo;

  private StateMachineLeelaz black;
  private StateMachineLeelaz white;
  private StateMachineLeelaz preload;
  private TrackingFrame frame;
  private TrackingToolbar toolbar;

  @BeforeEach
  void installStateMachineFixture() throws Exception {
    SwingUtilities.invokeAndWait(() -> {});
    previousManager = Lizzie.engineManager;
    previousPrimary = Lizzie.leelaz;
    previousSecondary = Lizzie.leelaz2;
    previousConfig = Lizzie.config;
    previousFrame = Lizzie.frame;
    previousToolbar = LizzieFrame.toolbar;
    previousMenu = LizzieFrame.menu;
    previousEngineMenu = Menu.engineMenu;
    previousBoard = Lizzie.board;
    previousGtpConsole = Lizzie.gtpConsole;
    previousEmpty = EngineManager.isEmpty;
    previousEngineNo = EngineManager.currentEngineNo;

    EngineManager.resetEngineGameTransactionStateForTest();
    Config config = allocate(Config.class);
    config.enginePkPonder = false;
    Lizzie.config = config;
    black = new StateMachineLeelaz();
    white = new StateMachineLeelaz();
    preload = new StateMachineLeelaz();
    black.bindLiveRuntime();
    white.bindLiveRuntime();
    preload.bindLiveRuntime();
    Lizzie.setPrimaryEngine(black);
    Lizzie.leelaz2 = null;
    frame = allocate(TrackingFrame.class);
    frame.inputAttempts = new AtomicInteger();
    frame.analysisRefreshRequests = new AtomicInteger();
    frame.analysisTitleUpdateRequests = new AtomicInteger();
    toolbar = allocate(TrackingToolbar.class);
    toolbar.enableAttempts = new AtomicInteger();
    Lizzie.frame = frame;
    LizzieFrame.toolbar = toolbar;
    LizzieFrame.menu = allocate(SilentMenu.class);
    Menu.engineMenu = new JFontMenu();
    Lizzie.board = preparedBoard();
    Lizzie.gtpConsole = allocate(SilentGtpConsole.class);
    EngineManager.isEmpty = false;
    EngineManager.currentEngineNo = 0;
  }

  @AfterEach
  void restoreStateMachineFixture() throws Exception {
    EngineManager.resetEngineGameTransactionStateForTest();
    try {
      ExactSnapshotRestoreProtocolFixture.awaitRestoreWorker();
    } finally {
      restoreGlobals();
    }
  }

  private void restoreGlobals() throws Exception {
    // Stop this test's engines now, not while a later test class is reading the engine log.
    Runnable watchdog;
    while ((watchdog = PENDING_WATCHDOGS.poll()) != null) watchdog.run();
    black.started = false;
    black.isLoaded = false;
    white.started = false;
    white.isLoaded = false;
    preload.started = false;
    preload.isLoaded = false;
    Lizzie.engineManager = previousManager;
    EngineManager.isEmpty = previousEmpty;
    EngineManager.currentEngineNo = previousEngineNo;
    Lizzie.setPrimaryEngine(previousPrimary);
    Lizzie.leelaz2 = previousSecondary;
    Lizzie.config = previousConfig;
    Lizzie.frame = previousFrame;
    LizzieFrame.toolbar = previousToolbar;
    LizzieFrame.menu = previousMenu;
    Menu.engineMenu = previousEngineMenu;
    Lizzie.board = previousBoard;
    Lizzie.gtpConsole = previousGtpConsole;
    StoneSoundTestSupport.setStoneSound(null);
    SwingUtilities.invokeAndWait(() -> {});
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = featurecat.lizzie.enginegame.EngineGameChromeTransition.Kind.class,
      names = {"USER_STOPPED", "BETWEEN_GAMES", "BATCH_ENDED"})
  void terminalGameChromeClearsCancelledKomiTarget(
      featurecat.lizzie.enginegame.EngineGameChromeTransition.Kind transition) throws Exception {
    Lizzie.frame = null;
    LizzieFrame.toolbar = null;
    Menu.engineMenu = null;
    LizzieFrame.menu.txtKomi = new javax.swing.JTextField("8.5");
    LizzieFrame.menu.txtKomi.setToolTipText("pending 8.5");
    featurecat.lizzie.gui.JFontLabel label = new featurecat.lizzie.gui.JFontLabel("Wait");
    Field labelField = Menu.class.getDeclaredField("lblKomiSpinner");
    labelField.setAccessible(true);
    labelField.set(LizzieFrame.menu, label);
    double applied = Lizzie.board.getHistory().getGameInfo().getKomi();
    SwingUtilities.invokeAndWait(() ->
        featurecat.lizzie.enginegame.SwingEngineGameChrome.INSTANCE.publish(
            new featurecat.lizzie.enginegame.EngineGameChromeTransition(
                transition, new featurecat.lizzie.enginegame.EngineGameSnapshot.Idle())));
    assertEquals(String.valueOf(applied), LizzieFrame.menu.txtKomi.getText());
    assertNull(LizzieFrame.menu.txtKomi.getToolTipText());
    assertEquals(Lizzie.resourceBundle.getString("Menu.komi"), label.getText());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void runtimeKomiReachesBothParticipantsBeforeLocalCommit(boolean whiteFirst) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.pauseEngineGame(owner);
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
    double previousKomi = Lizzie.board.getHistory().getGameInfo().getKomi();
    assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
    awaitKomiCommands("8.5");
    assertTrue(black.commandText().contains("komi 8.5"), black.commandText());
    assertTrue(white.commandText().contains("komi 8.5"), white.commandText());
    assertEquals(previousKomi, Lizzie.board.getHistory().getGameInfo().getKomi());
    settleEngineGameCommands(whiteFirst ? white : black);
    assertEquals(previousKomi, Lizzie.board.getHistory().getGameInfo().getKomi());
    settleEngineGameCommands(whiteFirst ? black : white);
    awaitOperationsReleased(owner);
    assertEquals(8.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertFalse(EngineManager.engineGameKomiState(owner).pending());
    assertTrue(owner.paused());
  }

  @ParameterizedTest
  @CsvSource({"false,false,false", "false,false,true", "false,true,false", "false,true,true",
      "true,false,false", "true,false,true", "true,true,false", "true,true,true"})
  void runtimeKomiPreservesSearchModeAndPauseIntent(
      boolean genmove, boolean ponder, boolean paused) throws Exception {
    Lizzie.board = recordingBoard();
    Lizzie.config.enginePkPonder = ponder;
    black.isKatago = !genmove;
    white.isKatago = !genmove;
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, EngineGamePlans.harness(0, 1, genmove), black, 0);
    if (genmove) assertTrue(black.genmoveForPk("B", owner));
    if (paused) EngineManager.pauseEngineGame(owner);
    assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
    if (genmove) {
      assertFalse(black.commandText().contains("komi 8.5"));
      black.parseEngineGameLineForTest("=" + commandIdFor(black.commandText(), "genmove B") + " D4");
      white.processCommandResponseLineForTest(
          "=" + commandIdFor(white.commandText(), "play B D4"));
      assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
      assertFalse(white.commandText().contains("genmove W"));
    }
    awaitKomiCommands("8.5");
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (EngineManager.engineGameKomiState(owner).pending() && System.nanoTime() < deadline) {
      Thread.sleep(5L);
    }
    assertEquals(8.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    if (!paused) {
      String expected = genmove ? "genmove W" : "kata-analyze";
      while (!(black.commandText() + white.commandText()).contains(expected)
          && System.nanoTime() < deadline) Thread.sleep(5L);
      assertTrue((black.commandText() + white.commandText()).contains(expected),
          EngineManager.engineGameKomiState(owner) + black.commandText() + white.commandText());
    } else {
      assertTrue(owner.paused());
      assertFalse(white.commandText().contains("genmove W"));
      assertFalse((black.commandText() + white.commandText()).contains("kata-analyze"));
    }
    manager.clearEngineGame();
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
    awaitOperationsReleased(owner);
  }

  @Test
  void hiddenEstimateIsNotRequestedInAnEngineGame() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    Lizzie.board = recordingBoard();
    List<String> sent = new java.util.ArrayList<>();
    for (StateMachineLeelaz engine : List.of(black, white)) {
      engine.isKatago = true;
      Lizzie.setPrimaryEngine(engine);
      engine.sendCommand("kata-analyze 10 ownership true");
      settleEngineGameCommands(engine);
      // The game's analysis waits for this answer if it is asked for before the stop is written.
      engine.processCommandResponseLineForTest("=");
      assertTrue(engine.commandText().contains("kata-analyze 10 ownership true"));
      sent.add(engine.commandText());
    }
    Lizzie.setPrimaryEngine(black);
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.pauseEngineGame(owner);
    EngineManager.resumeEngineGame(owner);
    awaitCondition(
        () -> {
          settleEngineGameCommands(black);
          return black.commandText().substring(sent.get(0).length()).contains("kata-analyze ");
        });
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
    playExactAnalysisMove(black, "D4", 1);
    String first = black.commandText().substring(sent.get(0).length());
    String second = white.commandText().substring(sent.get(1).length());
    assertTrue(first.contains("kata-analyze ") && second.contains("kata-analyze "), first + second);
    assertFalse((first + second).contains("ownership"), first + second);
  }

  @Test
  void runtimeKomiCoalescesTargetsWithoutResumingBetweenConfirmations() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.pauseEngineGame(owner);
    double original = Lizzie.board.getHistory().getGameInfo().getKomi();
    assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
    awaitKomiCommands("8.5");
    assertTrue(EngineManager.reviseEngineGameKomi(owner, 9.0, () -> {}));
    assertTrue(EngineManager.reviseEngineGameKomi(owner, 9.5, () -> {}));
    assertEquals(original, Lizzie.board.getHistory().getGameInfo().getKomi());
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
    awaitKomiCommands("9.5");
    assertEquals(8.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertFalse(black.commandText().contains("komi 9.0"));
    assertFalse(white.commandText().contains("komi 9.0"));
    assertFalse(black.commandText().contains("analyze"));
    assertFalse(white.commandText().contains("analyze"));
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
    awaitOperationsReleased(owner);
    assertEquals(9.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertEquals(original, owner.plan.komi());
    assertTrue(owner.paused());
  }

  @Test
  void cancelledRuntimeKomiRetiresOffEdtAndPreservesReplacement() throws Exception {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.pauseEngineGame(owner);
    assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
    awaitKomiCommands("8.5");
    black.blockForceQuit();
    CountDownLatch stopReturned = new CountDownLatch(1);
    SwingUtilities.invokeLater(() -> {
      try { manager.clearEngineGame(); }
      finally { stopReturned.countDown(); }
    });
    try {
      assertTrue(black.forceQuitEntered.await(2, TimeUnit.SECONDS));
      assertTrue(stopReturned.await(1, TimeUnit.SECONDS), "Stop must not wait for physical close");
      assertFalse(black.isLoaded());
      assertFalse(white.isLoaded());
      assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
      white.bindLiveRuntime();
    } finally {
      black.releaseForceQuit.countDown();
      assertTrue(stopReturned.await(2, TimeUnit.SECONDS));
    }
    assertTrue(black.forceQuitFinished.await(2, TimeUnit.SECONDS));
    manager.runWatchdog();
    awaitOperationsReleased(owner);
    assertTrue(white.isLoaded(), "Old cleanup must not close the replacement binding");
    assertEquals(7.5, Lizzie.board.getHistory().getGameInfo().getKomi());
  }

  @Test
  void cancelledRuntimeKomiCannotCommitLateConfirmations() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.pauseEngineGame(owner);
    double original = Lizzie.board.getHistory().getGameInfo().getKomi();
    assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
    awaitKomiCommands("8.5");
    manager.clearEngineGame();
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
    awaitOperationsReleased(owner);
    assertFalse(black.isLoaded());
    assertFalse(white.isLoaded());
    assertEquals(original, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertFalse(EngineManager.reviseEngineGameKomi(owner, 9.5, () -> {}));
    assertFalse(black.commandText().contains("komi 9.5"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"reject", "timeout", "replacement", "exit"})
  void failedRuntimeKomiRetainsLastConfirmedValue(String failure) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.pauseEngineGame(owner);
    white.komiTimeoutMillis = 500L;
    double original = Lizzie.board.getHistory().getGameInfo().getKomi();
    assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
    awaitKomiCommands("8.5");
    settleEngineGameCommands(black);
    int whiteKomiId = commandIdFor(white.commandText(), "komi 8.5");
    if (failure.equals("reject")) {
      white.processCommandResponseLineForTest("?" + whiteKomiId + " unsupported komi");
    } else if (failure.equals("replacement")) {
      white.bindLiveRuntime();
    } else if (failure.equals("exit")) {
      white.forceQuitIfCurrentIncarnation(white.currentEngineIncarnation());
    }
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (EngineManager.engineGameKomiState(owner).failure() == null
        && System.nanoTime() < deadline) Thread.sleep(5L);
    assertNotNull(EngineManager.engineGameKomiState(owner).failure());
    awaitOperationsReleased(owner);
    assertFalse(black.isLoaded(), "partially updated engine must not remain reusable");
    assertEquals(failure.equals("replacement"), white.isLoaded());
    assertEquals(original, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertFalse(EngineManager.reviseEngineGameKomi(owner, 9.5, () -> {}));
    white.processCommandResponseLineForTest("=" + whiteKomiId);
    assertEquals(original, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertFalse(black.commandText().contains("analyze"));
    assertFalse(white.commandText().contains("analyze"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void runtimeKomiDeadlineWaitsOnTheMonotonicScheduler(boolean answered) throws Exception {
    // java.util.Timer waits on wall-clock time: a backward clock step held a 500 ms deadline for
    // 2.3 s. The deadline must live on a ScheduledThreadPoolExecutor (System.nanoTime) instead.
    ScheduledThreadPoolExecutor deadlines =
        GtpResponseTimeoutScheduler.create("test-engine-game-command-deadlines");
    white.commandDeadlines = deadlines;
    try {
      ImmediateUiEngineManager manager = installManager();
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, gameInfo(), black, 0);
      EngineManager.pauseEngineGame(owner);
      white.komiTimeoutMillis = 500L;
      double original = Lizzie.board.getHistory().getGameInfo().getKomi();
      assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
      awaitKomiCommands("8.5");
      assertEquals(1, deadlines.getQueue().size(), "white's komi deadline must be scheduled");
      settleEngineGameCommands(black);
      if (answered) {
        settleEngineGameCommands(white);
        awaitOperationsReleased(owner);
        assertEquals(8.5, Lizzie.board.getHistory().getGameInfo().getKomi());
        assertEquals(0, deadlines.getCompletedTaskCount());
      } else {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (EngineManager.engineGameKomiState(owner).failure() == null
            && System.nanoTime() < deadline) Thread.sleep(5L);
        String failure = EngineManager.engineGameKomiState(owner).failure();
        assertNotNull(failure);
        assertTrue(failure.contains(EngineGameCommandFailure.timeout()), failure);
        awaitOperationsReleased(owner);
        assertEquals(original, Lizzie.board.getHistory().getGameInfo().getKomi());
        awaitCondition(() -> deadlines.getCompletedTaskCount() == 1);
      }
      assertEquals(0, deadlines.getQueue().size(), "a settled command must leave no deadline");
    } finally {
      white.commandDeadlines = null;
      deadlines.shutdownNow();
    }
  }

  @Test
  void runtimeKomiTransportFailureEndsUpdateWithoutCommitting() throws Exception {
    white.bindLiveRuntime(new FlushFailingOutput());
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, gameInfo(), black, 0);
    double original = Lizzie.board.getHistory().getGameInfo().getKomi();
    EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {});
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (EngineManager.engineGameKomiState(owner).failure() == null
        && System.nanoTime() < deadline) Thread.sleep(5L);
    while (!manager.hasPendingWatchdog() && System.nanoTime() < deadline) Thread.sleep(5L);
    manager.runWatchdog();
    awaitOperationsReleased(owner);
    assertNotNull(EngineManager.engineGameKomiState(owner).failure());
    assertEquals(original, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertFalse(black.isLoaded());
    assertFalse(white.isLoaded());
  }

  private void awaitKomiCommands(String target) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while ((!black.commandText().contains("komi " + target)
        || !white.commandText().contains("komi " + target)) && System.nanoTime() < deadline) {
      for (StateMachineLeelaz engine : List.of(black, white)) {
        for (String line : engine.commandText().split("\\R")) {
          if (line.matches("\\d+ (name|stop)")) {
            engine.processCommandResponseLineForTest("=" + line.substring(0, line.indexOf(' ')));
          }
        }
      }
      Thread.sleep(5L);
    }
    assertTrue(black.commandText().contains("komi " + target), black.commandText());
    assertTrue(white.commandText().contains("komi " + target), white.commandText());
  }

  @Test
  void openingCapturesEachProcessBeforeApplyingItsPositionParameters() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 0.0, 1.5, -0.5);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.2, 0.0)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 0.0, 1.5, -0.5), black, 0);
      session.applyOpening(owner);
      for (StateMachineLeelaz engine : List.of(black, white)) {
        String commands = engine.commandText();
        int firstSet = commands.indexOf("kata-set-param");
        assertTrue(commands.indexOf("kata-get-param-state " + WRN) < firstSet, commands);
        assertTrue(commands.indexOf("kata-get-param-state " + PDA) < firstSet, commands);
        assertTrue(commands.contains("kata-set-param " + PDA), commands);
      }
      assertEquals(0.5, kata.of(black));
      assertEquals(0.0, kata.of(white));
      assertEquals(1.5, kata.pda(black));
      assertEquals(-0.5, kata.pda(white));
      featurecat.lizzie.enginegame.EngineGameParameterState state =
          EngineGameParameterSession.state(owner);
      assertEquals(0.5, state.position(true).wrn().confirmed());
      assertEquals(0.0, state.position(false).wrn().confirmed());
      assertEquals(1.5, state.position(true).pda().confirmed());
      assertEquals(-0.5, state.position(false).pda().confirmed());
      assertFalse(state.pending());
    }
  }

  @Test
  void openingRefusesAggressivenessADedicatedPdaEngineCannotTakeBeforeAnyWrite() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 0.5, 0.0, 1.0);
    white.isKataGoPda = true;
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 0.5, 0.0, 1.0), black, 0);
      assertThrows(IllegalStateException.class, () -> session.applyOpening(owner));
      assertFalse(black.commandText().contains("kata-set-param"), black.commandText());
      assertFalse(white.commandText().contains("kata-set-param"), white.commandText());
      assertNull(EngineGameParameterSession.state(owner));
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {
    "1.8.2", "1.11.0", "1.18.1", "0.19.0", "unknown", "1.18", "1.18.2 garbage", ""
  })
  void openingRejectsUnsupportedVersionsBeforeChangingEitherParticipant(String version)
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.0, 0.0, 0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      kata.versions.put(white, version);
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.0, 0.0, 0.0, 0.0), black, 0);
      IllegalStateException failure = assertThrows(IllegalStateException.class,
          () -> session.applyOpening(owner));
      assertTrue(failure.getMessage().contains("1.18.2"), failure.getMessage());
      for (StateMachineLeelaz engine : List.of(black, white)) {
        assertFalse(engine.commandText().contains("kata-set-param"), engine.commandText());
      }
      assertNull(EngineGameParameterSession.state(owner));
      assertFalse(session.hasUnrestoredParameters());
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {
    "1.18.2", "1.18.2+g170-b6c96-s175M", "1.18.3", "1.19.0", "2.0.0"
  })
  void openingAcceptsSupportedVersionAndExactPdaReadback(String version) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.0, 0.0, 1.234567, -1.234567);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      kata.versions.put(white, version);
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.0, 0.0, 1.234567, -1.234567), black, 0);
      session.applyOpening(owner);
      assertEquals(1.234567, kata.pda(black));
      assertEquals(-1.234567, kata.pda(white));
      EngineManager.resetEngineGameTransactionStateForTest();
      session.restoreOnce();
      kata.awaitBoardConfirmed();
      assertEquals(0.0, kata.pda(black));
      assertEquals(0.0, kata.pda(white));
    }
  }

  @Test
  void dedicatedPdaEngineKeepsItsOwnAggressivenessAndRejectsAWholeMixedRequest() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 0.5, 1.0, 0.0);
    white.isKataGoPda = true;
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.0, 2.0)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 0.5, 1.0, 0.0), black, 0);
      session.applyOpening(owner);
      assertFalse(white.commandText().contains(PDA), "its PDA strategy is never read or set");
      assertEquals(2.0, kata.pda(white));
      assertEquals(0.5, kata.of(white));
      assertFalse(EngineGameParameterSession.state(owner).position(false).pda().supported());
      String blackBefore = black.commandText();
      String whiteBefore = white.commandText();

      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.UNSUPPORTED,
          EngineGameParameterSession.revise(
              owner,
              new featurecat.lizzie.enginegame.EngineGameParameterRequest(1.0, null, null, 0.5),
              () -> {}));
      Thread.sleep(100L);
      assertEquals(blackBefore, black.commandText(), "nothing is written for a rejected request");
      assertEquals(whiteBefore, white.commandText());
      assertFalse(EngineGameParameterSession.state(owner).pending());
    }
  }

  @ParameterizedTest
  @CsvSource({
    "0.1234567, 0.123457",
    "1.234567, 1.23457",
    "0.00001234567, 1.23457e-05",
    "0.9999999, 1",
    "0.1234565, 0.123456",
    "1.000005, 1.00001",
    "1.234565, 1.23456",
    "1e-10, 1e-10"
  })
  void exactSnapshotsConfirmOpeningSmallEditsAndRestore(double opening, String readback)
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(opening, 0.4, -1.234567, 0.0);
    // Inputs beyond the legacy scalar getter precision keep their full value in snapshots.
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.25, -0.75)) {
      double rounded = Double.parseDouble(readback);
      double edited = rounded == opening ? Math.nextUp(opening) : Math.nextAfter(opening, rounded);
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, opening, 0.4, -1.234567, 0.0), black, 0);
      session.applyOpening(owner);
      assertEquals(opening, kata.of(black), "the setter receives the full requested value");
      assertEquals(opening, black.wrn);
      assertEquals(-1.234567, black.pda, "PDA keeps its JSON round-trip precision");
      assertEquals(opening, EngineGameParameterSession.state(owner).first().wrn().confirmed());
      EngineManager.pauseEngineGame(owner);
      int sets = commandLineCount(black.commandText(), "kata-set-param " + WRN);

      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner, featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(edited, null),
              () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      awaitOperationsReleased(owner);
      var state = EngineGameParameterSession.state(owner);
      assertNull(state.failure());
      assertNull(state.first().wrn().target());
      assertEquals(edited, state.first().wrn().confirmed());
      assertEquals(edited, black.wrn);
      assertEquals(edited, kata.of(black));
      assertEquals(sets + 1, commandLineCount(black.commandText(), "kata-set-param " + WRN),
          "a distinct request is sent once even when its legacy rounded representation is unchanged");
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.UNCHANGED,
          EngineGameParameterSession.revise(
              owner, featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(edited, null),
              () -> {}));
      assertTrue(owner.paused());

      EngineManager.resetEngineGameTransactionStateForTest();
      session.restoreOnce();
      kata.awaitBoardConfirmed();
      assertEquals(0.3, kata.of(black));
      assertEquals(0.3, black.wrn);
      assertEquals(0.25, black.pda);
      assertEquals(0.7, white.wrn);
      assertEquals(-0.75, white.pda);
      assertTrue(black.isLoaded());
      assertTrue(white.isLoaded());
    }
  }

  @ParameterizedTest
  @CsvSource({
    "analysisWideRootNoise, 0.1234567, 0.123456",
    "analysisWideRootNoise, 0.1234567, 0.1234567001",
    "analysisWideRootNoise, 1e-10, 0",
    "analysisWideRootNoise, 0.1234567, NaN",
    "analysisWideRootNoise, 0.1234567, Infinity",
    "analysisWideRootNoise, 0.1234567, unreadable",
    "playoutDoublingAdvantage, -1.234567, -1.23457",
    "playoutDoublingAdvantage, 1e-10, 0"
  })
  void readbackPrecisionNeverHidesADifferentOrUnreadableValue(
      String parameter, double requested, String reply) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 0.4, 0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 0.4, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      kata.overrideNextReadback(white, parameter, reply);
      boolean wrn = WRN.equals(parameter);
      var request = new featurecat.lizzie.enginegame.EngineGameParameterRequest(
          null, wrn ? requested : null, null, wrn ? null : requested);
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(owner, request, () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      awaitOperationsReleased(owner);
      var state = EngineGameParameterSession.state(owner);
      var value = wrn ? state.second().wrn() : state.second().pda();
      assertNotNull(state.failure());
      assertNull(value.confirmed());
      assertEquals(requested, value.target());
      assertTrue(owner.paused(), "an unconfirmed value must still block play");

      // The retry gets the fixture's full-precision reply, which must also be supported.
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(owner, request, () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      awaitOperationsReleased(owner);
      assertNull(EngineGameParameterSession.state(owner).failure());
      assertEquals(requested, wrn ? white.wrn : white.pda);
      assertTrue(owner.paused(), "successful retry preserves the failure's pause");
    }
  }

  @Test
  void runtimeBreadthWritesOnlyTheEditedPositionAndKeepsTheMoveBudget() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = breadthSession(0.5, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.5, 0.0), black, 0);
      session.applyOpening(owner);
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.INVALID,
          EngineGameParameterSession.revise(
              owner,
              featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(2.5, null),
              () -> {}));
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.INVALID,
          EngineGameParameterSession.revise(
              owner,
              new featurecat.lizzie.enginegame.EngineGameParameterRequest(0.5, null, null, -3.5),
              () -> {}));
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.UNCHANGED,
          EngineGameParameterSession.revise(
              owner,
              new featurecat.lizzie.enginegame.EngineGameParameterRequest(0.5, 0.0, 0.0, null),
              () -> {}));
      int blackSets = commandLineCount(black.commandText(), "kata-set-param");
      int whitePdaSets = commandLineCount(white.commandText(), "kata-set-param " + PDA);
      black.startPonderTime = 1234L;
      black.pkMoveStartTime = 1234L;
      var shownAnalysis = Lizzie.board.getHistory().getStart().getData();
      shownAnalysis.setPlayouts(10);
      shownAnalysis.isChanged = false;

      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(null, 1.2),
              () -> {}));

      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      awaitCondition(() -> black.commandText().contains("kata-analyze"));
      awaitOperationsReleased(owner);
      assertEquals(1.2, kata.of(white));
      assertEquals(0.5, kata.of(black));
      assertEquals(blackSets, commandLineCount(black.commandText(), "kata-set-param"));
      assertEquals(
          whitePdaSets,
          commandLineCount(white.commandText(), "kata-set-param " + PDA),
          "only the edited parameter is written");
      assertEquals(1.2, EngineGameParameterSession.state(owner).position(false).wrn().confirmed());
      assertEquals(1234L, black.startPonderTime, "the update must not grant a new move budget");
      assertEquals(1234L, black.pkMoveStartTime);
      assertTrue(shownAnalysis.isChanged, "analysis of the old breadth must be invalidated");
    }
  }

  @Test
  void runtimeAggressivenessWritesOnlyThatParameterOfThatPosition() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 0.2, 0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.4, 0.6)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 0.2, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      String blackBefore = black.commandText();
      int whiteWrnSets = commandLineCount(white.commandText(), "kata-set-param " + WRN);
      black.startPonderTime = 4321L;
      var shownAnalysis = Lizzie.board.getHistory().getStart().getData();
      shownAnalysis.setPlayouts(10);
      shownAnalysis.isChanged = false;

      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              new featurecat.lizzie.enginegame.EngineGameParameterRequest(null, null, null, -2.0),
              () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      awaitCondition(() -> black.commandText().contains("kata-analyze"));
      awaitOperationsReleased(owner);

      assertEquals(-2.0, kata.pda(white));
      assertEquals(0.2, kata.of(white));
      assertEquals(0.0, kata.pda(black));
      assertEquals(
          whiteWrnSets,
          commandLineCount(white.commandText(), "kata-set-param " + WRN),
          "changing aggressiveness must not resend breadth");
      assertFalse(
          black.commandText().substring(blackBefore.length()).contains("kata-set-param"),
          "the other participant is not written");
      featurecat.lizzie.enginegame.EngineGameParameterState state =
          EngineGameParameterSession.state(owner);
      assertEquals(-2.0, state.position(false).pda().confirmed());
      assertEquals(0.2, state.position(false).wrn().confirmed());
      assertEquals(4321L, black.startPonderTime, "the update must not grant a new move budget");
      assertTrue(shownAnalysis.isChanged, "analysis of the old aggressiveness is invalidated");
    }
  }

  @ParameterizedTest
  @CsvSource({"parameters,false", "parameters,true", "komi,false", "komi,true",
      "manual,false", "manual,true"})
  void pauseOrdersStopAfterAnAlreadyAdmittedResume(String source, boolean ponderBoth)
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = breadthSession(0.0, 0.0);
    Lizzie.config.enginePkPonder = ponderBoth;
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      if (source.equals("manual")) {
        pauseAndAwaitStopCommands(owner);
      }
      CountDownLatch resuming = new CountDownLatch(1);
      CountDownLatch releaseResume = new CountDownLatch(1);
      black.beforePonder = () -> {
        resuming.countDown();
        await(releaseResume);
      };
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread pause = new Thread(() -> {
        try {
          EngineManager.pauseEngineGame(owner);
        } catch (Throwable thrown) {
          failure.compareAndSet(null, thrown);
        }
      }, "pause-during-search-resume");
      Thread manualResume = new Thread(() -> {
        try {
          EngineManager.resumeEngineGame(owner);
        } catch (Throwable thrown) {
          failure.compareAndSet(null, thrown);
        }
      }, "manual-search-resume");
      int blackStart = black.commandText().length();
      int whiteStart = white.commandText().length();
      try {
        switch (source) {
          case "parameters" -> EngineGameParameterSession.revise(
              owner, featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(0.8, null),
              () -> {});
          case "komi" -> assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
          case "manual" -> manualResume.start();
          default -> throw new AssertionError(source);
        }
        assertTrue(resuming.await(2, TimeUnit.SECONDS));
        pause.start();
        // Stop the resumer after its pause check but before the actual analysis command.
        // The fixed pause waits for the shared fence; the old pause sends stop and returns.
        awaitCondition(() -> owner.mutationLock.hasQueuedThread(pause) || !pause.isAlive());
      } finally {
        releaseResume.countDown();
        pause.join(2000L);
        manualResume.join(2000L);
      }
      assertFalse(pause.isAlive());
      assertFalse(manualResume.isAlive());
      assertNull(failure.get());
      // Queued commands have no physical leases yet. Observe each expected write before
      // waiting for those leases and checking the final analysis/stop order.
      awaitCondition(() -> {
        String blackCommands = black.commandText().substring(blackStart);
        String whiteCommands = white.commandText().substring(whiteStart);
        return commandLineCount(blackCommands, "kata-analyze") >= 1
            && commandLineCount(whiteCommands, "kata-analyze") >= (ponderBoth ? 1 : 0)
            && commandLineCount(blackCommands, "stop") >= 1
            && commandLineCount(whiteCommands, "stop") >= 1;
      });
      awaitOperationsReleased(owner);
      assertTrue(owner.paused());
      assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
      String blackCommands = black.commandText().substring(blackStart);
      String whiteCommands = white.commandText().substring(whiteStart);
      assertEquals(1, commandLineCount(blackCommands, "kata-analyze"));
      assertEquals(ponderBoth ? 1 : 0, commandLineCount(whiteCommands, "kata-analyze"));
      assertTrue(blackCommands.stripTrailing().endsWith("stop"), blackCommands);
      assertTrue(whiteCommands.stripTrailing().endsWith("stop"), whiteCommands);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void fastMoveAfterParameterResumeKeepsTheNextMovesOwnClock(boolean ponderBoth) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = breadthSession(0.0, 0.0);
    Lizzie.config.enginePkPonder = ponderBoth;
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      black.startPonderTime = black.pkMoveStartTime = 1234L;
      white.startPonderTime = white.pkMoveStartTime = 5678L;
      CountDownLatch resumed = new CountDownLatch(1);
      CountDownLatch releaseResume = new CountDownLatch(1);
      CountDownLatch readerReady = new CountDownLatch(1);
      black.afterPonder = () -> {
        resumed.countDown();
        await(releaseResume);
      };
      AtomicReference<Throwable> readerFailure = new AtomicReference<>();
      Thread reader = new Thread(() -> {
        try {
          readerReady.countDown();
          awaitCondition(() -> black.commandText().contains("kata-analyze"));
          // Streaming info can race the end of flush and be dropped as premature. The next
          // line must use the restored current-move budget and leave the next move's clock intact.
          awaitCondition(() -> {
            black.parseAnalysisLineForTest(kataAnalysisInfo("D4"));
            black.notifyAutoPkForEngineGameTest(
                true, EngineManager.captureEngineGamePrimaryContext(
                    black, black.currentEngineIncarnation()));
            return Lizzie.board.getHistory().getMoveNumber() == 1;
          });
        } catch (Throwable failure) {
          readerFailure.set(failure);
        }
      }, "fast-resumed-analysis");
      try {
        EngineGameParameterSession.revise(
            owner, featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(0.8, null), () -> {});
        assertTrue(resumed.await(2, TimeUnit.SECONDS));
        reader.start();
        assertTrue(readerReady.await(2, TimeUnit.SECONDS));
        // Exercise the earliest possible reply: either delivery waits for publication, or an
        // already emitted request's parser must wait for the same clock fence.
        awaitCondition(() -> !black.commandText().contains("kata-analyze")
            || owner.mutationLock.hasQueuedThread(reader) || !reader.isAlive());
      } finally {
        releaseResume.countDown();
        reader.join(2000L);
      }
      assertFalse(reader.isAlive());
      assertNull(readerFailure.get());
      awaitOperationsReleased(owner);
      assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
      assertFalse(Lizzie.board.getData().blackToPlay);
      assertTrue(white.pkMoveStartTime > 5678L, "the next move must keep its new budget");
      assertEquals(white.pkMoveStartTime, white.startPonderTime);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void manualStopCannotBeOverwrittenByAConfirmedParameterPublication(boolean pda) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 1.0, 0.0, 2.0);
    Field wrnControl = Menu.class.getDeclaredField("chkWRN");
    wrnControl.setAccessible(true);
    wrnControl.set(LizzieFrame.menu, new featurecat.lizzie.gui.JFontCheckBox());
    LizzieFrame.menu.txtWRN = new featurecat.lizzie.gui.JFontTextField();
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.25, -0.75)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 1.0, 0.0, 2.0), black, 0);
      session.applyOpening(owner);
      EngineManager.pauseEngineGame(owner);
      CountDownLatch publishing = new CountDownLatch(1);
      CountDownLatch releasePublication = new CountDownLatch(1);
      white.beforeLiveIncarnationAction = () -> {
        publishing.countDown();
        // This schedules a CPU pause after readback, not an interruptible protocol wait.
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        try {
          while (true) {
            try {
              assertTrue(releasePublication.await(
                  Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
              return;
            } catch (InterruptedException ignored) {
              interrupted = true;
            }
          }
        } finally {
          if (interrupted) Thread.currentThread().interrupt();
        }
      };
      AtomicReference<Throwable> stopFailure = new AtomicReference<>();
      Thread stop = new Thread(() -> {
        try {
          manager.stopEngineGame(0, true);
        } catch (Throwable failure) {
          stopFailure.set(failure);
        }
      }, "stop-during-parameter-publication");
      try {
        EngineGameParameterSession.revise(
            owner,
            new featurecat.lizzie.enginegame.EngineGameParameterRequest(
                null, pda ? null : 0.6, null, pda ? -1.5 : null),
            () -> {});
        assertTrue(publishing.await(2, TimeUnit.SECONDS));
        stop.start();
        awaitCondition(() -> owner.mutationLock.hasQueuedThread(stop)
            || !session.hasUnrestoredParameters());
      } finally {
        releasePublication.countDown();
        stop.join(2000L);
      }
      assertFalse(stop.isAlive());
      assertNull(stopFailure.get());
      awaitOperationsReleased(owner);
      awaitCondition(() -> !session.hasUnrestoredParameters());
      awaitCondition(owner::retirementFinishedForTest);
      kata.awaitBoardConfirmed();
      assertTrue(white.isLoaded(), "restoration must preserve the original process");
      assertEquals(0.7, kata.of(white));
      assertEquals(-0.75, kata.pda(white));
      assertEquals(kata.of(white), white.wrn, "late publication must not undo WRN restoration");
      assertEquals(kata.pda(white), white.pda, "late publication must not undo PDA restoration");
    }
  }

  @Test
  void pendingBreadthUpdateDeniesTheOldSearchItsMove() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = breadthSession(0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.0, 0.0)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      kata.hold();
      startExactAnalyze(black, owner, "B");
      EngineGameParameterSession.revise(
          owner, featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(0.8, null), () -> {});
      assertTrue(EngineGameParameterSession.state(owner).pending());
      assertEquals(featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner, featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(1.2, null), () -> {}));

      black.parseAnalysisLineForTest(kataAnalysisInfo("D4"));
      black.notifyAutoPkForEngineGameTest(
          true,
          EngineManager.captureEngineGamePrimaryContext(black, black.currentEngineIncarnation()));
      assertEquals(0, Lizzie.board.getHistory().getMoveNumber());

      int analyzes = commandLineCount(black.commandText(), "kata-analyze");
      kata.release();
      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      // The update clears pending before it starts the search that may play the next move.
      awaitCondition(() -> commandLineCount(black.commandText(), "kata-analyze") > analyzes);
      awaitOperationsReleased(owner);
      assertEquals(1.2, kata.of(black), "the pending update must apply the latest target");
      black.parseAnalysisLineForTest(kataAnalysisInfo("D4"));
      black.notifyAutoPkForEngineGameTest(
          true,
          EngineManager.captureEngineGamePrimaryContext(black, black.currentEngineIncarnation()));
      assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void breadthAndKomiUpdatesRunOneAfterTheOther(boolean breadthFirst) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    manager.timeoutMillis = 1500L;
    EngineGameParameterSession session = breadthSession(0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.0, 0.0)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      kata.hold();
      Runnable breadth =
          () ->
              EngineGameParameterSession.revise(
                  owner,
                  featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(0.8, null),
                  () -> {});
      Runnable komi = () -> assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
      (breadthFirst ? breadth : komi).run();
      (breadthFirst ? komi : breadth).run();
      kata.release();

      awaitCondition(
          () ->
              !EngineGameParameterSession.state(owner).pending()
                  && !EngineManager.engineGameKomiState(owner).pending());
      awaitOperationsReleased(owner);
      assertNull(EngineManager.engineGameKomiState(owner).failure());
      assertNull(EngineGameParameterSession.state(owner).failure());
      assertEquals(0.8, kata.of(black));
      assertEquals(8.5, Lizzie.board.getHistory().getGameInfo().getKomi());
      String sent = black.commandText();
      int set = sent.indexOf("kata-set-param analysisWideRootNoise 0.8");
      int komiSent = sent.indexOf("komi 8.5");
      assertTrue(breadthFirst ? set < komiSent : komiSent < set, sent);
      // Neither update restarts the search before the other one has finished.
      String between = breadthFirst ? sent.substring(set, komiSent) : sent.substring(komiSent, set);
      assertFalse(between.contains("kata-analyze"), between);
    }
  }

  @Test
  void failedBreadthUpdatePausesUntilAnApplySucceeds() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = breadthSession(0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.0, 0.0)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      kata.rejectSets(white, WRN);
      EngineGameParameterSession.revise(
          owner, featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(0.4, 0.6), () -> {});
      awaitCondition(() -> EngineGameParameterSession.state(owner).unresolved());
      awaitOperationsReleased(owner);
      featurecat.lizzie.enginegame.EngineGameParameterState failed =
          EngineGameParameterSession.state(owner);
      assertEquals(0.4, failed.position(true).wrn().confirmed());
      assertNull(
          failed.position(false).wrn().confirmed(),
          "a rejected participant has no confirmed value");
      assertEquals(0.6, failed.position(false).wrn().target());
      assertTrue(owner.paused());

      EngineManager.resumeEngineGame(owner);
      assertFalse(black.commandText().contains("kata-analyze"), "Continue must not bypass it");

      kata.acceptSets(white);
      EngineManager.pauseEngineGame(owner);
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(null, 0.6),
              () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).unresolved());
      awaitOperationsReleased(owner);
      assertEquals(0.6, kata.of(white));
      assertTrue(owner.paused(), "a paused game stays paused after the retry");
      assertFalse(black.commandText().contains("kata-analyze"));
      EngineManager.resumeEngineGame(owner);
      awaitCondition(() -> black.commandText().contains("kata-analyze"));
    }
  }

  @Test
  void acknowledgedSetterWithMismatchedReadbackStaysPausedUntilConfirmedRetry() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = breadthSession(0.5, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.5, 0.0), black, 0);
      session.applyOpening(owner);
      EngineManager.pauseEngineGame(owner);
      kata.overrideNextReadback(white, WRN, 0.7);

      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(null, 0.8),
              () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      awaitOperationsReleased(owner);

      var failed = EngineGameParameterSession.state(owner);
      assertNotNull(failed.failure(), "a successful setter ACK does not confirm a mismatched readback");
      assertNull(failed.second().wrn().confirmed());
      assertEquals(0.8, failed.second().wrn().target());
      assertEquals(0.8, kata.of(white), "the setter really applied; only its readback disagreed");
      assertEquals(EngineManager.EngineGamePhase.ACTIVE, owner.phase());
      assertTrue(owner.paused());
      int analyzes = commandLineCount(black.commandText(), "kata-analyze");
      EngineManager.resumeEngineGame(owner);
      assertTrue(owner.paused(), "Continue must not bypass an unconfirmed readback");
      assertEquals(analyzes, commandLineCount(black.commandText(), "kata-analyze"));

      // The low-level resume records intent even while blocked; the retry keeps the latest intent.
      // The desktop Module.resume rejects this request before reaching that low-level method.
      EngineManager.pauseEngineGame(owner);

      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(null, 0.8),
              () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      awaitOperationsReleased(owner);
      assertNull(EngineGameParameterSession.state(owner).failure());
      assertEquals(0.8, EngineGameParameterSession.state(owner).second().wrn().confirmed());
      assertEquals(0.8, kata.of(white));
      assertEquals(EngineManager.EngineGamePhase.ACTIVE, owner.phase());
      assertTrue(owner.paused(), "the successful retry preserves the user's manual pause");
      assertEquals(analyzes, commandLineCount(black.commandText(), "kata-analyze"));
    }
  }

  @Test
  void combinedUpdateIsNotReportedAppliedWhileOneParameterIsRejected() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.0, 0.0, 0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.0, 0.0)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.0, 0.0, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      kata.rejectSets(white, PDA);
      int analyzes = commandLineCount(black.commandText(), "kata-analyze");
      var shownAnalysis = Lizzie.board.getHistory().getStart().getData();
      shownAnalysis.setPlayouts(10);
      shownAnalysis.isChanged = false;
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              new featurecat.lizzie.enginegame.EngineGameParameterRequest(0.4, 0.6, 1.0, 1.5),
              () -> {}));
      awaitCondition(() -> EngineGameParameterSession.state(owner).unresolved());
      awaitOperationsReleased(owner);

      featurecat.lizzie.enginegame.EngineGameParameterState failed =
          EngineGameParameterSession.state(owner);
      assertEquals(0.4, failed.position(true).wrn().confirmed());
      assertEquals(1.0, failed.position(true).pda().confirmed());
      assertEquals(0.6, failed.position(false).wrn().confirmed());
      assertNull(failed.position(false).pda().confirmed());
      assertEquals(1.5, failed.position(false).pda().target());
      assertTrue(owner.paused(), "a partial confirmation is no success");
      assertTrue(
          shownAnalysis.isChanged, "analysis from before the confirmed changes is invalidated");
      EngineManager.resumeEngineGame(owner);
      Thread.sleep(100L);
      assertEquals(
          analyzes,
          commandLineCount(black.commandText(), "kata-analyze"),
          "Continue must not bypass the unconfirmed parameter");

      kata.acceptSets(white);
      int whiteWrnSets = commandLineCount(white.commandText(), "kata-set-param " + WRN);
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              new featurecat.lizzie.enginegame.EngineGameParameterRequest(null, null, null, 1.5),
              () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).unresolved());
      awaitOperationsReleased(owner);
      assertEquals(1.5, kata.pda(white));
      assertEquals(
          whiteWrnSets,
          commandLineCount(white.commandText(), "kata-set-param " + WRN),
          "the retry writes only what is still unmet");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"kata-set-param", "kata-get-param-state"})
  void timedOutParameterStaysPausedAndCanRetryWithoutAcceptingItsLateReply(String command)
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = breadthSession(0.5, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.5, 0.0), black, 0);
      session.applyOpening(owner);
      EngineManager.pauseEngineGame(owner);
      white.komiTimeoutMillis = 500L;
      kata.dropNextResponse(white, command + " " + WRN);
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(null, 0.8),
              () -> {}));
      awaitCondition(
          () -> owner.phase() != EngineManager.EngineGamePhase.ACTIVE
              || (EngineGameParameterSession.state(owner) != null
                  && EngineGameParameterSession.state(owner).unresolved()));
      awaitOperationsReleased(owner);

      assertEquals(EngineManager.EngineGamePhase.ACTIVE, owner.phase(),
          "a parameter timeout belongs to the paused edit, not the whole game lifecycle");
      var failed = EngineGameParameterSession.state(owner);
      assertNotNull(failed.failure());
      assertFalse(failed.pending());
      assertNull(failed.second().wrn().confirmed());
      assertEquals(0.8, failed.second().wrn().target());
      assertTrue(black.isLoaded() && white.isLoaded());
      EngineManager.resumeEngineGame(owner);
      assertTrue(owner.paused(), "Continue must not bypass a timed-out parameter");

      String lateReply = kata.droppedReply.get();
      assertNotNull(lateReply, "the fixture must drop the actual numbered response");
      white.processCommandResponseLineForTest(lateReply);
      assertEquals(failed, EngineGameParameterSession.state(owner),
          "a retired request cannot publish success after its timeout");
      assertEquals(
          featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
          EngineGameParameterSession.revise(
              owner,
              featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(null, 0.8),
              () -> {}));
      awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
      awaitOperationsReleased(owner);
      assertNull(EngineGameParameterSession.state(owner).failure());
      assertEquals(0.8, EngineGameParameterSession.state(owner).second().wrn().confirmed());
      assertEquals(0.8, kata.of(white));
      assertEquals(EngineManager.EngineGamePhase.ACTIVE, owner.phase());
    }
  }

  @Test
  void batchRestoreReturnsEachProcessToItsOwnPreBatchParameters() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 0.0, 1.0, -1.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.25, -0.75)) {
      EngineManager.EngineGameOwnerTransaction first =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 0.0, 1.0, -1.0), black, 0);
      session.applyOpening(first);
      EngineManager.pauseEngineGame(first);
      EngineGameParameterSession.revise(
          first,
          new featurecat.lizzie.enginegame.EngineGameParameterRequest(0.0, 1.5, 0.0, 2.5),
          () -> {});
      awaitCondition(() -> !EngineGameParameterSession.state(first).pending());
      awaitOperationsReleased(first);
      assertEquals(0.0, kata.of(black));
      assertEquals(0.0, kata.pda(black));
      // The predecessor retired; the next game swaps colors but keeps positions.
      EngineManager.resetEngineGameTransactionStateForTest();
      int captures = commandLineCount(black.commandText(), "kata-get-param-state");
      EngineManager.EngineGameOwnerTransaction second =
          activeTransaction(manager, parameterPlan(1, 0, 0.5, 0.0, 1.0, -1.0), white, 1);
      session.applyOpening(second);
      assertEquals(0.5, kata.of(black), "Engine 1 plays White now and keeps its opening value");
      assertEquals(1.0, kata.pda(black));
      assertEquals(0.0, kata.of(white));
      assertEquals(-1.0, kata.pda(white));
      assertEquals(
          captures + 2,
          commandLineCount(black.commandText(), "kata-get-param-state"),
          "only the two readbacks, no second capture of the same process");

      EngineManager.resetEngineGameTransactionStateForTest();
      session.restoreOnce();
      kata.awaitBoardConfirmed();
      assertEquals(0.3, kata.of(black));
      assertEquals(0.25, kata.pda(black));
      assertEquals(0.7, kata.of(white));
      assertEquals(-0.75, kata.pda(white));
      assertTrue(black.isLoaded());
      assertTrue(white.isLoaded());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void batchRestoresAbsentPdaAndExplicitZeroAsDifferentStates(boolean editDuringGame)
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 0.4, 0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      kata.configured.get(black).remove(PDA);
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 0.4, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      assertNotNull(kata.configured.get(black).get(PDA), "opening explicitly sets zero");
      if (editDuringGame) {
        EngineManager.pauseEngineGame(owner);
        EngineGameParameterSession.revise(owner,
            new featurecat.lizzie.enginegame.EngineGameParameterRequest(null, null, 1.234567, -1.234567),
            () -> {});
        awaitCondition(() -> !EngineGameParameterSession.state(owner).pending());
        awaitOperationsReleased(owner);
        assertNull(EngineGameParameterSession.state(owner).failure());
      }
      EngineManager.resetEngineGameTransactionStateForTest();
      session.restoreOnce();
      kata.awaitBoardConfirmed();
      assertNull(kata.configured.get(black).get(PDA), "automatic PDA needs the key absent again");
      assertEquals("0.0", kata.configured.get(white).get(PDA), "explicit zero must remain explicit");
      assertEquals(0.0, black.pda);
      assertEquals(0.0, white.pda);
      assertTrue(black.isLoaded() && white.isLoaded());
    }
  }

  @Test
  void numericRestoreCannotHideLossOfTheOriginalAutomaticMode() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 0.4, 0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      kata.configured.get(black).remove(PDA);
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 0.4, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      kata.ignoreDeletes = true;
      EngineManager.resetEngineGameTransactionStateForTest();
      session.restoreOnce();
      assertEquals(0.0, kata.pda(black), "the numeric readback alone appears restored");
      assertFalse(black.isLoaded(), "a process with the wrong mode must not be handed back");
      assertTrue(white.isLoaded());
      assertNotNull(Lizzie.engineGame.parameterRestoreFailure());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "0", "{}", "{\"value\":0}",
    "{\"value\":0,\"configuredValue\":0}", "{\"value\":0,\"configuredValue\":\"NaN\"}"})
  void openingRequiresTheSnapshotContractBeforeAnyWrite(String reply) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.0, 0.0, 0.0, 0.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      kata.snapshotOverrides.put(kata.key(white, PDA), reply);
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.0, 0.0, 0.0, 0.0), black, 0);
      assertThrows(IllegalStateException.class, () -> session.applyOpening(owner));
      assertFalse(black.commandText().contains("kata-set-param"));
      assertFalse(white.commandText().contains("kata-set-param"));
      assertFalse(session.hasUnrestoredParameters());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"reject", "rejectPda", "replacement"})
  void batchRestoreNeverTouchesAReplacementAndStopsAnUnrestoredProcess(String failure)
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    java.util.ResourceBundle previousBundle = Lizzie.resourceBundle;
    Lizzie.resourceBundle =
        java.util.ResourceBundle.getBundle(
            "l10n.DisplayStrings", java.util.Locale.SIMPLIFIED_CHINESE);
    EngineGameParameterSession session = parameterSession(0.5, 1.0, 0.0, 2.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.0, 0.5)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 1.0, 0.0, 2.0), black, 0);
      session.applyOpening(owner);
      EngineManager.resetEngineGameTransactionStateForTest();
      if (failure.equals("reject")) {
        kata.rejectSets(white, WRN);
      } else if (failure.equals("rejectPda")) {
        kata.rejectSets(white, PDA);
      } else {
        white.bindLiveRuntime();
      }
      Lizzie.engineGame.reportParameterRestoreFailure(null);
      String whiteBefore = white.commandText();
      session.restoreOnce();
      kata.awaitBoardConfirmed();
      assertEquals(0.3, kata.of(black));
      assertTrue(black.isLoaded());
      if (failure.equals("replacement")) {
        assertTrue(white.isLoaded());
        assertFalse(
            white.commandText().substring(whiteBefore.length()).contains("kata-set-param"),
            white.commandText());
        assertEquals(1.0, kata.of(white));
      } else {
        assertFalse(white.isLoaded(), "an unconfirmed restore must not stay reusable");
      }
      assertEquals(2.0, kata.pda(white), "no restore was confirmed for Engine 2's aggressiveness");
      String reported = Lizzie.engineGame.parameterRestoreFailure();
      if (failure.equals("replacement")) {
        assertNull(reported, "the new process has its own parameters");
        return;
      }
      // The participant and the application's own reason are in the user's language.
      String engine2 = Lizzie.resourceBundle.getString("EngineGameParameters.position2");
      String engine1 = Lizzie.resourceBundle.getString("EngineGameParameters.position1");
      assertTrue(reported != null && reported.startsWith(engine2 + ": "), String.valueOf(reported));
      assertFalse(reported.contains(engine1), reported);
      assertFalse(reported.contains("Engine 2"), reported);
      // The engine's own response is quoted unchanged inside the translated reason.
      String command =
          failure.equals("reject")
              ? "kata-set-params " + new org.json.JSONObject().put(WRN, "0.7")
              : "kata-set-params " + new org.json.JSONObject().put(PDA, "0.5");
      String[] reason =
          java.text.MessageFormat.format(
                  Lizzie.resourceBundle.getString("EngineGameCommand.rejected"), command, "\0")
              .split("\0");
      assertTrue(reported.startsWith(engine2 + ": " + reason[0]), reported);
      assertTrue(reported.endsWith(" unsupported" + (reason.length > 1 ? reason[1] : "")));
    } finally {
      Lizzie.resourceBundle = previousBundle;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void confirmedParameterNeverPublishesIntoAProcessReplacedBeforePublication(boolean restoring)
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGameParameterSession session = parameterSession(0.5, 1.0, 0.0, 2.0);
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.0, 0.5)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, parameterPlan(0, 1, 0.5, 1.0, 0.0, 2.0), black, 0);
      session.applyOpening(owner);
      if (restoring) {
        EngineManager.resetEngineGameTransactionStateForTest();
      } else {
        pauseAndAwaitStopCommands(owner);
      }
      AtomicBoolean replaced = new AtomicBoolean();
      white.beforeLiveIncarnationAction =
          () -> {
            // The real numbered readback is already confirmed. Replace its process before the
            // Java-side value is published, at the existing exact-incarnation action boundary.
            white.bindLiveRuntime();
            white.wrn = 0.2;
            white.pda = -0.25;
            replaced.set(true);
          };

      String failure;
      if (restoring) {
        session.restoreOnce();
        kata.awaitBoardConfirmed();
        failure = Lizzie.engineGame.parameterRestoreFailure();
      } else {
        assertEquals(
            featurecat.lizzie.enginegame.EngineGameParameterRevision.ACCEPTED,
            EngineGameParameterSession.revise(
                owner,
                featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(null, 0.6),
                () -> {}));
        awaitCondition(() -> EngineGameParameterSession.state(owner).unresolved());
        awaitOperationsReleased(owner);
        failure = EngineGameParameterSession.state(owner).failure();
        assertNull(EngineGameParameterSession.state(owner).second().wrn().confirmed());
      }

      assertTrue(replaced.get(), "the process must change after its readback and before publication");
      assertEquals(0.2, white.wrn, "the replacement keeps its own Java-side breadth");
      assertEquals(-0.25, white.pda, "the replacement keeps its own Java-side aggressiveness");
      assertTrue(white.isLoaded(), "failure cleanup must never terminate the replacement");
      assertTrue(white.commandText().isEmpty(),
          "the replacement must receive neither old parameters nor the old game's pause commands");
      assertNotNull(failure);
      assertTrue(
          failure.contains(Lizzie.resourceBundle.getString("EngineGameParameters.processChanged")),
          failure);
    }
  }

  private static final String WRN = "analysisWideRootNoise";
  private static final String PDA = "playoutDoublingAdvantage";

  private EngineGameParameterSession breadthSession(double first, double second) {
    return parameterSession(first, second, 0.0, 0.0);
  }

  private EngineGameParameterSession parameterSession(
      double firstWrn, double secondWrn, double firstPda, double secondPda) {
    black.isKatago = true;
    white.isKatago = true;
    return EngineGameParameterSession.forBatch(
        parameterPlan(0, 1, firstWrn, secondWrn, firstPda, secondPda), Lizzie.board, null);
  }

  private static EngineGamePlan breadthPlan(
      int blackIndex, int whiteIndex, double first, double second) {
    return parameterPlan(blackIndex, whiteIndex, first, second, 0.0, 0.0);
  }

  private static EngineGamePlan parameterPlan(
      int blackIndex,
      int whiteIndex,
      double firstWrn,
      double secondWrn,
      double firstPda,
      double secondPda) {
    return EngineGamePlans.harness(
        blackIndex,
        whiteIndex,
        0,
        1,
        false,
        new featurecat.lizzie.enginegame.EngineGameOpeningParameters(
            firstWrn, secondWrn, firstPda, secondPda));
  }

  private static void awaitCondition(java.util.function.BooleanSupplier condition)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(5L);
    }
    assertTrue(condition.getAsBoolean());
  }

  @ParameterizedTest
  @CsvSource({
      "false,version,id", "true,version,id",
      "false,version,payload", "true,version,payload",
      "false,parameter,value", "true,parameter,value",
      "false,parameter,newline", "true,parameter,newline"
  })
  void parameterResponderWaitsForTheCompleteNumberedCommand(
      boolean whiteParticipant, String operation, String split) throws Exception {
    CountDownLatch prefixWritten = new CountDownLatch(1);
    CountDownLatch releaseSuffix = new CountDownLatch(1);
    AtomicBoolean paused = new AtomicBoolean();
    ByteArrayOutputStream output = new ByteArrayOutputStream() {
      @Override
      public void write(int value) {
        String prefix = toString();
        boolean splitHere = switch (split) {
          case "id" -> prefix.length() == 1;
          case "payload" -> prefix.endsWith(" vers");
          case "value" -> prefix.endsWith(" 0.8");
          case "newline" -> value == '\n';
          default -> throw new AssertionError(split);
        };
        if (splitHere && paused.compareAndSet(false, true)) {
          prefixWritten.countDown();
          await(releaseSuffix);
        }
        super.write(value);
      }
    };
    StateMachineLeelaz engine = whiteParticipant ? white : black;
    engine.bindLiveRuntime(output);
    engine.komiTimeoutMillis = 1000L;
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, breadthPlan(0, 1, 0.0, 0.0), black, 0);
    boolean version = operation.equals("version");
    String command = version ? "version" : "kata-set-param " + WRN + " 0.85";
    java.util.concurrent.FutureTask<Void> confirmation = new java.util.concurrent.FutureTask<>(() -> {
      EngineGameParticipantCommands.confirmAll(owner, List.of(
          new EngineGameParticipantCommands.Leg(
              "participant", engine, engine.currentEngineIncarnation(), command,
              reply -> !version || reply.equals("1.18.2") ? null : "invalid version: " + reply)));
      return null;
    });
    Thread sender = new Thread(confirmation, "split-parameter-command");
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7, 0.0, 0.0, false)) {
      sender.start();
      try {
        assertTrue(prefixWritten.await(2, TimeUnit.SECONDS));
        kata.answer(engine);
        kata.answer(engine);
        kata.answer(engine);
        assertEquals(whiteParticipant ? 0.7 : 0.3, kata.of(engine),
            "an unterminated command must not change the peer's parameters");
        assertFalse(confirmation.isDone(), "an unterminated request cannot be confirmed");
      } finally {
        releaseSuffix.countDown();
        kata.responder.start();
        sender.join(2000L);
        if (sender.isAlive()) {
          confirmation.cancel(true);
          sender.join(2000L);
        }
      }
      assertFalse(sender.isAlive());
      confirmation.get(2, TimeUnit.SECONDS);
      if (!version) assertEquals(0.85, kata.of(engine));
    }
  }

  /** Answers numbered GTP commands like KataGo, keeping each process's breadth and PDA. */
  private final class FakeKataParameters implements AutoCloseable {
    private final java.util.Map<StateMachineLeelaz, String> versions =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<StateMachineLeelaz, java.util.Map<String, Double>> values =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<StateMachineLeelaz, java.util.Map<String, String>> configured =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, String> snapshotOverrides =
        new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean ignoreDeletes;
    private final java.util.Map<StateMachineLeelaz, Integer> answered = new java.util.HashMap<>();
    private final AtomicReference<Throwable> responderFailure = new AtomicReference<>();
    private final java.util.Set<String> rejected =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> droppedCommands =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, String> readbackOverrides =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicReference<String> droppedReply = new AtomicReference<>();
    private final AtomicBoolean held = new AtomicBoolean();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Thread responder;

    private FakeKataParameters(double blackWrn, double whiteWrn) {
      this(blackWrn, whiteWrn, 0.0, 0.0);
    }

    private FakeKataParameters(double blackWrn, double whiteWrn, double blackPda, double whitePda) {
      this(blackWrn, whiteWrn, blackPda, whitePda, true);
    }

    private FakeKataParameters(
        double blackWrn, double whiteWrn, double blackPda, double whitePda, boolean startResponder) {
      values.put(black, new java.util.concurrent.ConcurrentHashMap<>());
      values.put(white, new java.util.concurrent.ConcurrentHashMap<>());
      values.get(black).put(WRN, blackWrn);
      values.get(white).put(WRN, whiteWrn);
      values.get(black).put(PDA, blackPda);
      values.get(white).put(PDA, whitePda);
      for (StateMachineLeelaz engine : List.of(black, white)) {
        configured.put(engine, new java.util.concurrent.ConcurrentHashMap<>());
        values.get(engine).forEach((name, value) -> configured.get(engine).put(name, value.toString()));
      }
      responder =
          new Thread(
              () -> {
                while (running.get()) {
                  if (!held.get()) {
                    try {
                      answer(black);
                      answer(white);
                    } catch (RuntimeException | Error failure) {
                      responderFailure.compareAndSet(null, failure);
                    }
                  }
                  try {
                    Thread.sleep(2L);
                  } catch (InterruptedException interrupted) {
                    return;
                  }
                }
              },
              "fake-katago-parameters");
      responder.setDaemon(true);
      if (startResponder) responder.start();
    }

    private double of(StateMachineLeelaz engine) {
      return values.get(engine).get(WRN);
    }

    private double pda(StateMachineLeelaz engine) {
      return values.get(engine).get(PDA);
    }

    /** Once the game is over, the engine in front gets its parameters back, and then the board. */
    private void awaitBoardConfirmed() throws InterruptedException {
      awaitCondition(() -> !Lizzie.board.isEngineAlignmentPending());
    }

    private void hold() {
      held.set(true);
    }

    private void release() {
      held.set(false);
    }

    private void dropNextResponse(StateMachineLeelaz engine, String command) {
      droppedCommands.add(key(engine, command));
    }

    private void overrideNextReadback(StateMachineLeelaz engine, String parameter, double value) {
      overrideNextReadback(engine, parameter, Double.toString(value));
    }

    private void overrideNextReadback(StateMachineLeelaz engine, String parameter, String reply) {
      readbackOverrides.put(key(engine, parameter), reply);
    }

    private void rejectSets(StateMachineLeelaz engine, String parameter) {
      rejected.add(key(engine, parameter));
    }

    private void acceptSets(StateMachineLeelaz engine) {
      rejected.remove(key(engine, WRN));
      rejected.remove(key(engine, PDA));
    }

    private String key(StateMachineLeelaz engine, String parameter) {
      return (engine == black ? "black " : "white ") + parameter;
    }

    private void answer(StateMachineLeelaz engine) {
      String text = engine.commandText();
      // A writer can pause inside an ID or value; only a newline completes its request.
      int completeLength = text.lastIndexOf('\n') + 1;
      String[] lines = completeLength == 0
          ? new String[0] : text.substring(0, completeLength).split("\\R");
      int from = answered.getOrDefault(engine, 0);
      int until = lines.length;
      if (from > until) from = 0;
      for (int index = from; index < until; index++) {
        String line = lines[index].trim();
        if (line.isEmpty()) continue;
        String[] parts = line.split("\\s+");
        if (parts.length < 2 || !parts[0].chars().allMatch(Character::isDigit)) {
          engine.processCommandResponseLineForTest("=");
          continue;
        }
        String id = parts[0];
        String reply = "=" + id;
        if (parts.length == 2 && parts[1].equals("version")) {
          reply = "=" + id + " " + versions.getOrDefault(engine, "1.18.2");
        } else if (parts.length == 4
            && parts[1].equals("kata-set-param")
            && values.get(engine).containsKey(parts[2])) {
          if (rejected.contains(key(engine, parts[2]))) {
            reply = "?" + id + " unsupported";
          } else {
            values.get(engine).put(parts[2], Double.parseDouble(parts[3]));
            configured.get(engine).put(parts[2], parts[3]);
          }
        } else if (parts.length >= 3 && parts[1].equals("kata-set-params")) {
          org.json.JSONObject changes = new org.json.JSONObject(line.substring(line.indexOf('{')));
          for (String parameter : changes.keySet()) {
            if (rejected.contains(key(engine, parameter))) {
              reply = "?" + id + " unsupported";
            } else {
              String config = changes.getString(parameter);
              if (config.isEmpty()) {
                if (!ignoreDeletes) configured.get(engine).remove(parameter);
                values.get(engine).put(parameter, parameter.equals(PDA) ? 0.0 : 0.04);
              } else {
                configured.get(engine).put(parameter, config);
                values.get(engine).put(parameter, Double.parseDouble(config));
              }
            }
          }
        } else if (parts.length == 3
            && parts[1].equals("kata-get-param-state")
            && values.get(engine).containsKey(parts[2])) {
          String override = readbackOverrides.remove(key(engine, parts[2]));
          Object value = values.get(engine).get(parts[2]);
          if (override != null) {
            try {
              double number = Double.parseDouble(override);
              value = Double.isFinite(number) ? number : override;
            } catch (NumberFormatException invalid) {
              value = override;
            }
          }
          String config = configured.get(engine).get(parts[2]);
          String normal = new org.json.JSONObject().put("value", value)
              .put("configuredValue", config == null ? org.json.JSONObject.NULL : config).toString();
          String snapshot = snapshotOverrides.remove(key(engine, parts[2]));
          reply = "=" + id + " " + (snapshot == null ? normal : snapshot);
        }
        if (parts.length >= 3
            && droppedCommands.remove(key(engine, parts[1] + " " + parts[2]))) {
          droppedReply.set(reply);
        } else {
          engine.processCommandResponseLineForTest(reply);
        }
      }
      answered.put(engine, until);
    }

    @Override
    public void close() throws InterruptedException {
      running.set(false);
      responder.join(1000L);
      assertFalse(responder.isAlive(), "KataGo parameter fixture responder did not finish");
      if (responderFailure.get() != null) throw new AssertionError(responderFailure.get());
    }
  }

  @Test
  void admissionPublishesInfoAndEpochAtomicallyAndRejectsStalePredecessor() {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan first = gameInfo();
    EngineGamePlan replacement = gameInfo();

    EngineManager.EngineGameOwnerTransaction transaction =
        EngineManager.beginEngineGameTransaction(manager, first, null, true);

    assertNotNull(transaction);
    assertSame(first, EngineManager.activeEngineGameTransactionForTest().plan);
    assertEquals(EngineManager.EngineGamePhase.PREPARING, transaction.phase());
    assertNull(EngineManager.beginEngineGameTransaction(manager, replacement, null, true));
    assertSame(first, EngineManager.activeEngineGameTransactionForTest().plan);

    long staleEpoch = transaction.epoch();
    EngineManager.resetEngineGameTransactionStateForTest();
    assertNull(EngineManager.beginEngineGameTransaction(manager, replacement, staleEpoch, true));
    assertNull(EngineManager.activeEngineGameTransactionForTest());
  }

  @Test
  void terminalCancellationSerializesWithInFlightStageAndRejectsLateCallback() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    CountDownLatch stageEntered = new CountDownLatch(1);
    CountDownLatch releaseStage = new CountDownLatch(1);
    CountDownLatch stageDone = new CountDownLatch(1);
    CountDownLatch clearStarted = new CountDownLatch(1);
    CountDownLatch clearDone = new CountDownLatch(1);
    AtomicInteger effects = new AtomicInteger();
    Thread stage =
        new Thread(
            () -> {
              EngineManager.runIfCurrentEngineGameTransaction(
                  transaction,
                  () -> {
                    stageEntered.countDown();
                    await(releaseStage);
                    effects.incrementAndGet();
                  });
              stageDone.countDown();
            },
            "engine-game-in-flight-stage");
    Thread clearer =
        new Thread(
            () -> {
              clearStarted.countDown();
              manager.clearEngineGame();
              clearDone.countDown();
            },
            "engine-game-cancel");

    stage.start();
    assertTrue(stageEntered.await(2, TimeUnit.SECONDS));
    clearer.start();
    assertTrue(clearStarted.await(2, TimeUnit.SECONDS));
    assertFalse(clearDone.await(100, TimeUnit.MILLISECONDS));
    releaseStage.countDown();

    assertTrue(stageDone.await(2, TimeUnit.SECONDS));
    assertTrue(clearDone.await(2, TimeUnit.SECONDS));
    assertEquals(1, effects.get());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertFalse(
        EngineManager.runIfCurrentEngineGameTransaction(transaction, effects::incrementAndGet));
    assertEquals(1, effects.get());
  }

  @Test
  void schedulerFailureBeforeStartFailsOnceAndRejectsWorkerEffects() {
    WorkerSeamEngineManager manager = installManager(new WorkerSeamEngineManager(allEngines()));
    manager.workerMode = WorkerMode.THROW_BEFORE_START;
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    AtomicInteger effects = new AtomicInteger();

    AssertionError failure =
        assertThrows(
            AssertionError.class,
            () ->
                manager.dispatchEngineGameWorker(
                    transaction, "before-start", effects::incrementAndGet));

    assertSame(manager.schedulingFailure, failure);
    assertEquals(0, effects.get());
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertFalse(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void schedulerStartThenThrowLeavesTheStartedWorkerAsSoleOwner() throws Exception {
    WorkerSeamEngineManager manager = installManager(new WorkerSeamEngineManager(allEngines()));
    manager.workerMode = WorkerMode.START_THEN_THROW;
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    AtomicInteger effects = new AtomicInteger();
    CountDownLatch taskEntered = new CountDownLatch(1);
    CountDownLatch taskDone = new CountDownLatch(1);
    manager.taskEntered = taskEntered;

    assertTrue(
        manager.dispatchEngineGameWorker(
            transaction,
            "start-then-throw",
            () -> {
              effects.incrementAndGet();
              taskEntered.countDown();
              taskDone.countDown();
            }));

    assertTrue(taskDone.await(2, TimeUnit.SECONDS));
    assertEquals(1, effects.get());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertEquals(EngineManager.EngineGamePhase.PREPARING, transaction.phase());
  }

  @Test
  void retiredPkReadinessWorkerReleasesItsOwnerWithoutTouchingReplacementIncarnation()
      throws Exception {
    ReadinessGateEngineManager manager =
        installManager(new ReadinessGateEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    Object oldIncarnation = black.currentEngineIncarnation();
    assertTrue(
        EngineManager.bindEngineGameStartupIncarnation(
            transaction, black, oldIncarnation));
    black.isLoaded = false;
    black.isCheckingName = true;
    AtomicInteger synchronizationRuns = new AtomicInteger();
    AtomicInteger lifecycleCloses = new AtomicInteger();

    EngineManager.PkEngineSynchronization completion =
        manager.synchronizePkEngineWhenReadyForTest(
            transaction,
            black,
            oldIncarnation,
            synchronizationRuns::incrementAndGet,
            lifecycleCloses::incrementAndGet);

    assertTrue(manager.readinessProbeEntered.await(2, TimeUnit.SECONDS));
    manager.clearEngineGame();
    black.bindLiveRuntime();
    Object replacementIncarnation = black.currentEngineIncarnation();
    assertNotSame(oldIncarnation, replacementIncarnation);
    black.isCheckingName = false;
    black.isLoaded = true;
    manager.releaseReadinessProbe.countDown();

    assertFalse(completion.awaitUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(2)));
    awaitOperationsReleased(transaction);
    assertEquals(0, synchronizationRuns.get());
    assertEquals(1, lifecycleCloses.get());
    assertTrue(black.isLoaded, "stale readiness cleanup must preserve replacement readiness");
    assertSame(replacementIncarnation, black.currentEngineIncarnation());
  }

  @Test
  void freshEngineGameBootstrapKeepsBoardDefaultsAndOrdinaryPresentationUntouched()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    double previousDefaultKomi = GameInfo.DEFAULT_KOMI;
    double boardKomi = Lizzie.board.getHistory().getGameInfo().getKomi();
    black.firstLoad = true;
    black.komi = 9.5f;
    black.width = 13;
    black.height = 13;
    frame.isShowingHeatmap = true;
    frame.isShowingPolicy = true;
    black.trackEngineGameBootstrapCompletion();
    try {
      black.dispatchEngineGameBootstrapCommandsForTest(transaction);
      assertTrue(black.engineGameBootstrapCompleted.await(2, TimeUnit.SECONDS));

      assertTrue(black.commandText().contains("name"));
      assertTrue(black.commandText().contains("boardsize 13"));
      assertEquals(boardKomi, Lizzie.board.getHistory().getGameInfo().getKomi());
      assertEquals(previousDefaultKomi, GameInfo.DEFAULT_KOMI);
      assertFalse(black.firstLoad);

      black.publishEngineGameBootstrapPresentationForTest(transaction);
      assertTrue(frame.isShowingHeatmap);
      assertTrue(frame.isShowingPolicy);

      settleAllCommandResponses(black, transaction);
      awaitOperationsReleased(transaction);
    } finally {
      GameInfo.DEFAULT_KOMI = previousDefaultKomi;
    }
  }

  @Test
  void cancelledFreshBootstrapCannotSendOrPublishAfterItsWorkerGate() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    double previousDefaultKomi = GameInfo.DEFAULT_KOMI;
    double boardKomi = Lizzie.board.getHistory().getGameInfo().getKomi();
    black.firstLoad = true;
    black.komi = 9.5f;
    black.width = 13;
    black.height = 13;
    frame.isShowingHeatmap = true;
    frame.isShowingPolicy = true;
    black.blockEngineGameBootstrapBeforeCommands();
    try {
      black.dispatchEngineGameBootstrapCommandsForTest(transaction);
      assertTrue(black.engineGameBootstrapEntered.await(2, TimeUnit.SECONDS));

      manager.clearEngineGame();
      black.bindLiveRuntime();
      black.isLoaded = true;
      black.releaseEngineGameBootstrap.countDown();
      awaitOperationsReleased(transaction);

      assertEquals("", black.commandText());
      assertEquals(boardKomi, Lizzie.board.getHistory().getGameInfo().getKomi());
      assertEquals(previousDefaultKomi, GameInfo.DEFAULT_KOMI);
      assertTrue(black.firstLoad);
      black.publishEngineGameBootstrapPresentationForTest(transaction);
      assertTrue(frame.isShowingHeatmap);
      assertTrue(frame.isShowingPolicy);
    } finally {
      black.releaseEngineGameBootstrap.countDown();
      GameInfo.DEFAULT_KOMI = previousDefaultKomi;
    }
  }

  @Test
  void participantSynchronizationTimeoutFailsClosedAndRestoresEveryUiStep() {
    ImmediateUiEngineManager manager = installManager();
    manager.timeoutMillis = 10L;
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    assertTrue(EngineManager.transitionEngineGameToDispatched(transaction));
    frame.throwOnInputRestore = true;
    toolbar.controlsEnabled = false;
    Menu.engineMenu.setEnabled(false);
    Lizzie.board.isPkBoard = true;

    assertFalse(
        manager.finishPkEngineSynchronizations(
            transaction,
            new EngineManager.PkEngineSynchronization(),
            new EngineManager.PkEngineSynchronization()));

    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertFalse(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertFalse(Lizzie.board.isPkBoard);
    assertEquals(1, frame.inputAttempts.get());
    assertEquals(1, toolbar.enableAttempts.get());
    assertTrue(toolbar.controlsEnabled);
    assertTrue(Menu.engineMenu.isEnabled());
  }

  @Test
  void failedStageHasOneTerminalOwnerAndLateSiblingIsFenced() {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    AssertionError primary = new AssertionError("controlled engine command failure");
    AtomicInteger lateEffects = new AtomicInteger();

    assertSame(
        primary,
        assertThrows(
            AssertionError.class,
            () ->
                EngineManager.runIfCurrentEngineGameTransaction(
                    transaction,
                    () -> {
                      throw primary;
                    })));

    EngineManager.failEngineGameTransaction(
        transaction, new AssertionError("late sibling failure"));
    assertFalse(
        EngineManager.runIfCurrentEngineGameTransaction(transaction, lateEffects::incrementAndGet));
    assertEquals(0, lateEffects.get());
    assertSame(primary, transaction.terminalFailure());
  }

  @Test
  void retirementBlocksReplacementUntilRollbackPresentationCompletes() {
    DeferredUiEngineManager manager = installManager(new DeferredUiEngineManager(allEngines()));
    EngineGamePlan first = gameInfo();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, first);

    manager.clearEngineGame();
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertNotNull(manager.pendingUi.get());
    EngineGamePlan replacement = gameInfo();
    assertNull(EngineManager.beginEngineGameTransaction(manager, replacement, null, true));
    assertNull(EngineManager.activeEngineGameTransactionForTest());

    manager.runPendingUi();
    EngineManager.EngineGameOwnerTransaction replacementTransaction =
        EngineManager.beginEngineGameTransaction(manager, replacement, null, true);
    assertNotNull(replacementTransaction);
    assertSame(replacement, EngineManager.activeEngineGameTransactionForTest().plan);
  }

  @Test
  void activeGameRejectsPonderRoutingMutation() {
    ImmediateUiEngineManager manager = installManager();
    activeTransaction(manager, gameInfo(), black, 0);
    Lizzie.config.enginePkPonder = false;

    assertFalse(EngineManager.setEngineGamePonderEnabled(true));
    assertFalse(Lizzie.config.enginePkPonder);
    assertSame(black, Lizzie.leelaz);
  }

  @Test
  void deferredPrimaryPublishesOnlyExactParticipantAndUpdatesSelectionAtomically() {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan gameInfo = gameInfo();
    activeTransaction(manager, gameInfo, black, 0);
    long generation = Lizzie.capturePrimaryEngineGeneration(black);

    EngineManager.DeferredEngineGamePrimaryPublication nonParticipant =
        publication(manager, gameInfo, 2, preload, black, generation, false);
    assertNotNull(nonParticipant);
    assertFalse(nonParticipant.publish());
    assertSame(black, Lizzie.leelaz);

    EngineManager.DeferredEngineGamePrimaryPublication exact =
        publication(manager, gameInfo, 1, white, black, generation, false);
    assertNotNull(exact);
    assertTrue(exact.publish());
    assertSame(white, Lizzie.leelaz);
    assertEquals(1, EngineManager.currentEngineNo);
    assertFalse(EngineManager.isEmpty);
  }

  @Test
  void deferredPrimaryRejectsRebindBoardAdvanceAndPriorEpoch() {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan gameInfo = gameInfo();
    activeTransaction(manager, gameInfo, black, 0);
    long generation = Lizzie.capturePrimaryEngineGeneration(black);

    EngineManager.DeferredEngineGamePrimaryPublication rebound =
        publication(manager, gameInfo, 1, white, black, generation, false);
    white.bindLiveRuntime();
    assertFalse(rebound.publish());
    assertSame(black, Lizzie.leelaz);

    EngineManager.DeferredEngineGamePrimaryPublication boardAdvanced =
        publication(manager, gameInfo, 0, black, black, generation, false);
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
    assertFalse(boardAdvanced.publish());

    Lizzie.board = preparedBoard();
    EngineManager.DeferredEngineGamePrimaryPublication priorEpoch =
        publication(manager, gameInfo, 0, black, black, generation, false);
    manager.clearEngineGame();
    activeTransaction(manager, gameInfo, black, 0);
    assertFalse(priorEpoch.publish());
    assertSame(black, Lizzie.leelaz);
  }

  @Test
  void deferredPrimaryRejectsLineContextCapturedBeforeNextEpoch() {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan reusedBatchInfo = gameInfo();
    activeTransaction(manager, reusedBatchInfo, black, 0);
    EngineManager.EngineGamePrimaryContext staleLineContext =
        EngineManager.captureEngineGamePrimaryContext();
    assertNotNull(staleLineContext);

    manager.clearEngineGame();
    activeTransaction(manager, reusedBatchInfo, black, 0);

    assertNull(
        EngineManager.prepareEngineGamePrimaryPublication(
            staleLineContext,
            1,
            white,
            black,
            Lizzie.capturePrimaryEngineGeneration(black),
            white.currentEngineIncarnation(),
            Lizzie.board,
            Lizzie.board.getContextRevision(),
            Lizzie.board.getHistory().isBlacksTurn()));
    assertSame(black, Lizzie.leelaz);
  }

  @Test
  void ponderPublicationRequiresParticipantForCapturedTurn() {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan gameInfo = gameInfo();
    activeTransaction(manager, gameInfo, black, 0);
    Lizzie.config.enginePkPonder = true;
    long generation = Lizzie.capturePrimaryEngineGeneration(black);
    assertTrue(Lizzie.board.getHistory().isBlacksTurn());

    EngineManager.DeferredEngineGamePrimaryPublication wrongTurn =
        publication(manager, gameInfo, 1, white, black, generation, true);
    assertNotNull(wrongTurn);
    assertFalse(wrongTurn.publish());

    EngineManager.DeferredEngineGamePrimaryPublication mover =
        publication(manager, gameInfo, 0, black, black, generation, true);
    assertNotNull(mover);
    assertTrue(mover.publish());
    assertSame(black, Lizzie.leelaz);
    assertEquals(0, EngineManager.currentEngineNo);
  }

  @Test
  void participantStartupBudgetCannotBeCutOffByLegacyThirtySecondDefault() {
    BudgetAwareEngineManager manager =
        installManager(new BudgetAwareEngineManager(allEngines()));
    EngineGamePlan gameInfo = gameInfo();

    assertEquals(
        TimeUnit.SECONDS.toMillis(125L), manager.configuredStartupBudget(gameInfo));
  }

  @Test
  void eachExactParticipantCanExtendTheTransactionForObservedGpuPreparation() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    manager.timeoutMillis = 10L;
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    long initialDeadline = EngineManager.engineGameDeadlineNanos(transaction);

    Object blackBinding = black.currentEngineIncarnation();
    Object whiteBinding = white.currentEngineIncarnation();
    Field blackStartup = transaction.getClass().getDeclaredField("blackStartupIncarnation");
    Field whiteStartup = transaction.getClass().getDeclaredField("whiteStartupIncarnation");
    blackStartup.setAccessible(true);
    whiteStartup.setAccessible(true);
    blackStartup.set(transaction, blackBinding);
    whiteStartup.set(transaction, whiteBinding);
    EngineStartupProgress blackProgress = black.startupProgress(blackBinding, 10L);
    assertTrue(blackProgress.observe("Performing autotuning", blackProgress.deadlineNanos() - 1L));
    long blackDeadline = EngineManager.engineGameDeadlineNanos(transaction);
    white.tuningTimeoutMillis = TimeUnit.SECONDS.toMillis(140L);
    EngineStartupProgress whiteProgress = white.startupProgress(whiteBinding, 10L);
    assertTrue(whiteProgress.observe("Creating new plan cache", whiteProgress.deadlineNanos() - 1L));
    long whiteDeadline = EngineManager.engineGameDeadlineNanos(transaction);

    assertTrue(blackDeadline > initialDeadline);
    assertTrue(whiteDeadline > blackDeadline);
    assertEquals(whiteDeadline, EngineManager.engineGameDeadlineNanos(transaction),
        "polling the transaction does not renew either participant's budget");

    // Rebinding the same endpoint must not give this older transaction the replacement's budget.
    Method initialize = Leelaz.class.getDeclaredMethod(
        "initializeStreams", InputStream.class, OutputStream.class, InputStream.class);
    initialize.setAccessible(true);
    initialize.invoke(white, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
        new ByteArrayInputStream(new byte[0]));
    white.tuningTimeoutMillis = TimeUnit.SECONDS.toMillis(600L);
    EngineStartupProgress replacement = white.startupProgress(white.currentEngineIncarnation(), 90_000L);
    assertTrue(replacement.observe("Performing autotuning", replacement.deadlineNanos() - 1L));
    assertEquals(whiteDeadline, EngineManager.engineGameDeadlineNanos(transaction));
  }

  @Test
  void stopPublishesPkCommentRoutingBeforeRetiringTheTransaction() {
    StopCommentEngineManager manager =
        installManager(new StopCommentEngineManager(allEngines()));
    activeTransaction(manager, gameInfo(), black, 0);

    assertSame(
        manager.stopAfterComment,
        assertThrows(AssertionError.class, () -> manager.stopEngineGame(0, false)));
    assertTrue(manager.sawForcedEngineGame);
    assertFalse(manager.sawActiveFlag);
  }

  @Test
  void duplicateStopCannotClearTheTerminalOwnersSavingFlag() throws Exception {
    BlockingSaveEngineManager manager =
        installManager(new BlockingSaveEngineManager(allEngines()));
    activeTransaction(manager, gameInfo(), black, 0);
    AtomicReference<Throwable> firstFailure = new AtomicReference<>();
    Thread firstStop =
        new Thread(
            () -> {
              try {
                manager.stopEngineGame(0, false);
              } catch (Throwable failure) {
                firstFailure.set(failure);
              }
            },
            "engine-game-first-stop");

    firstStop.start();
    assertTrue(manager.savingStarted.await(2, TimeUnit.SECONDS));
    manager.stopEngineGame(0, false);
    manager.releaseSaving.countDown();
    firstStop.join(2000L);

    assertFalse(firstStop.isAlive());
    assertSame(manager.stopFailure, firstFailure.get());
  }

  @Test
  void pureEngineGameHistoryCommitHasNoBoardOrEngineSideEffectsForNewAndReplayNodes()
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    BoardHistoryList history = board.getHistory();
    BoardHistoryNode parent = history.getCurrentHistoryNode();
    boolean parentTurn = parent.getData().blackToPlay;
    black.maybeAdjustPdaCalls.set(0);
    white.maybeAdjustPdaCalls.set(0);

    Board.EngineGameMoveCommit coordinate =
        board.commitEngineGamePlace(
            history, parent, true, 3, 3, Stone.BLACK, false, false, false);
    assertNotNull(coordinate);
    BoardHistoryNode coordinateNode = coordinate.node();
    assertEquals(0, board.clearAfterMoveCalls.get());
    assertEquals(0, black.maybeAdjustPdaCalls.get());
    assertEquals(0, white.maybeAdjustPdaCalls.get());
    assertEquals("", black.commandText());
    assertEquals("", white.commandText());

    assertTrue(history.previous().isPresent());
    Board.EngineGameMoveCommit replayedCoordinate =
        board.commitEngineGamePlace(
            history, parent, true, 3, 3, Stone.BLACK, false, false, false);
    assertNotNull(replayedCoordinate);
    assertSame(coordinateNode, replayedCoordinate.node());
    assertTrue(history.previous().isPresent());

    Board.EngineGameMoveCommit pass =
        board.commitEngineGamePass(history, parent, true, Stone.BLACK, false);
    assertNotNull(pass);
    BoardHistoryNode passNode = pass.node();
    assertTrue(history.previous().isPresent());
    Board.EngineGameMoveCommit replayedPass =
        board.commitEngineGamePass(history, parent, true, Stone.BLACK, false);
    assertSame(passNode, replayedPass.node());
    assertEquals(parentTurn, parent.getData().blackToPlay);
    assertEquals(0, board.clearAfterMoveCalls.get());
    assertEquals(0, black.maybeAdjustPdaCalls.get());
    assertEquals(0, white.maybeAdjustPdaCalls.get());
    assertEquals("", black.commandText());
    assertEquals("", white.commandText());
  }

  @Test
  void pureCoordinateCommitRejectsWrongTurnAndNeverFastForwardsWrongColorMainChild()
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    BoardHistoryList history = board.getHistory();
    BoardHistoryNode parent = history.getCurrentHistoryNode();
    parent.getData().addProperty("PL", "B");
    history.place(3, 3, Stone.WHITE);
    BoardHistoryNode wrongColorChild = history.getCurrentHistoryNode();
    assertTrue(history.previous().isPresent());
    black.maybeAdjustPdaCalls.set(0);

    assertNull(
        board.commitEngineGamePlace(
            history, parent, true, 3, 3, Stone.WHITE, false, false, false));
    assertSame(parent, history.getCurrentHistoryNode());
    assertSame(wrongColorChild, parent.getVariation(0).orElse(null));

    Board.EngineGameMoveCommit committed =
        board.commitEngineGamePlace(
            history, parent, true, 3, 3, Stone.BLACK, false, false, false);
    assertNotNull(committed);
    assertNotSame(wrongColorChild, committed.node());
    assertSame(committed.node(), history.getCurrentHistoryNode());
    assertEquals(2, parent.numberOfChildren());
    assertSame(wrongColorChild, parent.getVariation(0).orElse(null));
    assertEquals(0, black.maybeAdjustPdaCalls.get());
  }

  @Test
  void purePassCommitRejectsWrongTurnAndNeverFastForwardsWrongColorMainChild()
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    BoardHistoryList history = board.getHistory();
    BoardHistoryNode parent = history.getCurrentHistoryNode();
    parent.getData().addProperty("PL", "B");
    history.pass(Stone.WHITE);
    BoardHistoryNode wrongColorChild = history.getCurrentHistoryNode();
    assertTrue(history.previous().isPresent());
    black.maybeAdjustPdaCalls.set(0);

    assertNull(board.commitEngineGamePass(history, parent, true, Stone.WHITE, false));
    assertSame(parent, history.getCurrentHistoryNode());
    assertSame(wrongColorChild, parent.getVariation(0).orElse(null));

    Board.EngineGameMoveCommit committed =
        board.commitEngineGamePass(history, parent, true, Stone.BLACK, false);
    assertNotNull(committed);
    assertNotSame(wrongColorChild, committed.node());
    assertSame(committed.node(), history.getCurrentHistoryNode());
    assertEquals(2, parent.numberOfChildren());
    assertSame(wrongColorChild, parent.getVariation(0).orElse(null));
    assertEquals(0, black.maybeAdjustPdaCalls.get());
  }

  @Test
  void engineGameRollbackRejectsParentMismatchWithoutMovingHistoryCursor() throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    BoardHistoryList history = board.getHistory();
    BoardHistoryNode parent = history.getCurrentHistoryNode();
    Board.EngineGameMoveCommit committed =
        board.commitEngineGamePlace(
            history, parent, true, 3, 3, Stone.BLACK, false, false, false);
    assertNotNull(committed);
    BoardHistoryNode unrelatedParent =
        new BoardHistoryList(BoardData.empty(19, 19)).getCurrentHistoryNode();

    assertFalse(board.rollbackEngineGameMove(history, unrelatedParent, committed));

    assertSame(committed.node(), history.getCurrentHistoryNode());
    assertSame(committed.node(), parent.getVariation(0).orElse(null));
  }

  @Test
  void primaryPublicationFailureRollsBackNewHistoryChildWithoutSideEffects() throws Exception {
    BlockingCommitBoard board = blockingCommitBoard();
    Lizzie.board = board;
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.EngineGamePrimaryContext primary =
        EngineManager.captureEngineGamePrimaryContext(
            black, black.currentEngineIncarnation());
    EngineManager.EngineGameMoveResponseContext move =
        EngineManager.captureEngineGameAnalysisMoveContext(primary);
    BoardHistoryNode parent = board.getHistory().getCurrentHistoryNode();
    Lizzie.config.playSound = true;
    AtomicInteger sounds = new AtomicInteger();
    StoneSoundTestSupport.setStoneSound(node -> sounds.incrementAndGet());
    AtomicReference<EngineManager.EngineGamePostMoveToken> result = new AtomicReference<>();
    AtomicReference<Throwable> commitFailure = new AtomicReference<>();
    Thread commit =
        new Thread(
            () -> {
              try {
                result.set(EngineManager.commitEngineGameMove(move, 3, 3, black, 0));
              } catch (Throwable failure) {
                commitFailure.set(failure);
              }
            },
            "engine-game-primary-race");

    commit.start();
    assertTrue(board.boardCommitted.await(2, TimeUnit.SECONDS));
    Lizzie.setPrimaryEngine(white);
    board.releaseCommit.countDown();
    commit.join(2000L);

    assertFalse(commit.isAlive());
    assertNull(result.get());
    assertTrue(commitFailure.get() instanceof IllegalStateException);
    assertSame(parent, board.getHistory().getCurrentHistoryNode());
    assertEquals(0, parent.numberOfChildren());
    assertEquals(0, board.clearAfterMoveCalls.get());
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, sounds.get());
  }

  @Test
  void primaryPublicationFailureRewindsToParentButPreservesReusedVariation() throws Exception {
    RecordingBoard seed = recordingBoard();
    BoardHistoryList history = seed.getHistory();
    BoardHistoryNode parent = history.getCurrentHistoryNode();
    Board.EngineGameMoveCommit seeded =
        seed.commitEngineGamePlace(
            history, parent, true, 3, 3, Stone.BLACK, false, false, false);
    BoardHistoryNode existing = seeded.node();
    assertTrue(history.previous().isPresent());
    BlockingCommitBoard board = blockingCommitBoard(history);
    Lizzie.board = board;
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.EngineGamePrimaryContext primary =
        EngineManager.captureEngineGamePrimaryContext(
            black, black.currentEngineIncarnation());
    EngineManager.EngineGameMoveResponseContext move =
        EngineManager.captureEngineGameAnalysisMoveContext(primary);
    AtomicReference<EngineManager.EngineGamePostMoveToken> result = new AtomicReference<>();
    AtomicReference<Throwable> commitFailure = new AtomicReference<>();
    Thread commit =
        new Thread(
            () -> {
              try {
                result.set(EngineManager.commitEngineGameMove(move, 3, 3, black, 0));
              } catch (Throwable failure) {
                commitFailure.set(failure);
              }
            },
            "engine-game-reused-primary-race");

    commit.start();
    assertTrue(board.boardCommitted.await(2, TimeUnit.SECONDS));
    Lizzie.setPrimaryEngine(white);
    board.releaseCommit.countDown();
    commit.join(2000L);

    assertNull(result.get());
    assertTrue(commitFailure.get() instanceof IllegalStateException);
    assertSame(parent, history.getCurrentHistoryNode());
    assertEquals(1, parent.numberOfChildren());
    assertSame(existing, parent.getVariation(0).orElse(null));
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
  }

  @Test
  void resetExplicitlySettlesReservedGenmoveAndRetiresItsTransaction() throws Exception {
    BlockingFirstWriteOutput output = new BlockingFirstWriteOutput();
    black.bindLiveRuntime(output);
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    AtomicReference<Throwable> senderFailure = new AtomicReference<>();
    Thread sender =
        new Thread(
            () -> {
              try {
                black.sendCommand("protocol_version");
              } catch (Throwable failure) {
                senderFailure.set(failure);
              }
            },
            "engine-game-blocking-prior-write");

    sender.start();
    assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
    assertTrue(black.genmoveForPk("B", transaction));
    black.resetGtpCommandStateForTest("controlled binding reset");

    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    output.releaseWrite.countDown();
    sender.join(2000L);
    assertFalse(sender.isAlive());
    assertNull(senderFailure.get());
    assertFalse(output.text().contains("genmove"));
  }

  @Test
  void exactNumberedGenmoveErrorSettlesCarrierAndFailsCurrentTransaction() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);

    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = firstCommandId(black.commandText());
    black.parseEngineGameLineForTest("?" + commandId + " controlled failure");

    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @Test
  void pausedGenmoveRecordsExactPendingSideWithoutToolbarFlags() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);

    EngineManager.pauseEngineGame(transaction);

    assertTrue(transaction.pausedForTest());
    assertFalse(black.genmoveForPk("B", transaction));
    assertEquals(EngineGameSide.BLACK, transaction.pendingGenmoveSideForTest());
    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
  }

  @Test
  void unnumberedGenmoveTerminalFramesDoNotCommitOrSettleExactTurn() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);

    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = commandIdFor(black.commandText(), "genmove B");

    black.parseEngineGameLineForTest("= D4");
    black.parseEngineGameLineForTest("play D4");
    black.parseEngineGameLineForTest("? stale predecessor failure");

    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
    assertEquals(1, transaction.operationsInFlightForTest());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());

    black.parseEngineGameLineForTest("=" + commandId + " D4");

    assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void unmatchedStrictStartupTerminalFramesCannotEnterOrdinaryNameParser() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.isLoaded = false;
    black.isCheckingName = true;

    black.sendEngineGameStartupCommandForTest("name", transaction);
    int commandId = commandIdFor(black.commandText(), "name");
    String commandsAfterName = black.commandText();

    black.dispatchReaderLineForTest("= KataGo");
    black.dispatchReaderLineForTest("=" + (commandId + 100_000) + " KataGo");

    assertTrue(black.isCheckingName);
    assertFalse(black.isKatago);
    assertFalse(black.isLoaded);
    assertEquals(commandsAfterName, black.commandText());
    assertEquals(1, transaction.operationsInFlightForTest());
  }

  @Test
  void recentParameterCacheRequiresMatchingIdAndNeverEntersGenericParser() throws Exception {
    black.pda = 0.25;
    black.isInputCommand = true;

    black.readKataParameters(TimeUnit.MINUTES.toMillis(2));
    int pdaCommandId =
        commandIdFor(black.commandText(), "kata-get-param playoutDoublingAdvantage");
    int wrnCommandId =
        commandIdFor(black.commandText(), "kata-get-param analysisWideRootNoise");
    int rulesCommandId = commandIdFor(black.commandText(), "kata-get-rules");

    black.dispatchReaderLineForTest("= D4");
    black.dispatchReaderLineForTest("=" + (pdaCommandId + 100_000) + " D4");

    assertEquals(0.25, black.pda, 0.0001);
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertTrue(black.isInputCommand);

    black.dispatchReaderLineForTest("=" + pdaCommandId + " 1.75");

    assertEquals(1.75, black.pda, 0.0001);
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertTrue(black.isInputCommand);

    String rulesPayload =
        "{\"scoring\":\"AREA\",\"ko\":\"POSITIONAL\",\"suicide\":true,"
            + "\"tax\":\"NONE\",\"whiteHandicapBonus\":\"N\",\"hasButton\":false}";
    black.dispatchReaderLineForTest("= " + rulesPayload);
    black.dispatchReaderLineForTest(
        "=" + (rulesCommandId + 100_000) + " " + rulesPayload);

    assertEquals("", black.recentRulesLine);

    black.dispatchReaderLineForTest("=" + rulesCommandId + " " + rulesPayload);

    assertEquals("= " + rulesPayload, black.recentRulesLine);
    assertEquals("= " + rulesPayload, Lizzie.config.currentRulesReadback().line());
    assertEquals(KataGoRules.Summary.OTHER, black.rulesSummary);
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertTrue(black.isInputCommand);

    black.dispatchReaderLineForTest("=" + wrnCommandId + " 0.5");
    assertEquals(1.75, black.pda, 0.0001);
    assertEquals(0.5, black.wrn, 0.0001);
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertTrue(black.isInputCommand);
    black.isInputCommand = false;
    SwingUtilities.invokeAndWait(() -> {});
    assertTrue(Lizzie.config.chkKataEnginePDA);
    assertEquals("1.75", Lizzie.config.txtKataEnginePDA);
    assertTrue(Lizzie.config.chkKataEngineWRN);
    assertEquals("0.5", Lizzie.config.txtKataEngineWRN);
  }

  @Test
  void malformedUnnumberedPdaDiagnosticDoesNotFailExactGenmoveCarrier() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);

    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = commandIdFor(black.commandText(), "genmove B");

    black.dispatchReaderLineForTest("PDA: not-a-number");

    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
    assertEquals(1, transaction.operationsInFlightForTest());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());

    black.dispatchReaderLineForTest("=" + commandId + " D4");
    assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void emptyAndMalformedPassingResponsesFailClosedWithoutBoardMutation() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan emptyGame = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction empty =
        activeTransaction(manager, emptyGame, black, 0);
    assertTrue(black.genmoveForPk("B", empty));
    int emptyId = firstCommandId(black.commandText());
    black.parseEngineGameLineForTest("=" + emptyId);
    assertEquals(EngineManager.EngineGamePhase.FAILED, empty.phase());
    assertEquals(0, empty.operationsInFlightForTest());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());

    EngineManager.resetEngineGameTransactionStateForTest();
    black.bindLiveRuntime();
    white.bindLiveRuntime();
    Lizzie.setPrimaryEngine(black);
    Lizzie.board = preparedBoard();
    EngineGamePlan passingGame = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction passing =
        activeTransaction(manager, passingGame, black, 0);
    assertTrue(black.genmoveForPk("B", passing));
    int passingId = firstCommandId(black.commandText());
    black.parseEngineGameLineForTest("=" + passingId + " Passing");
    assertTrue(EngineManager.isCurrentEngineGameTransaction(passing));
    black.parseEngineGameLineForTest("not-a-coordinate");
    assertEquals(EngineManager.EngineGamePhase.FAILED, passing.phase());
    assertEquals(0, passing.operationsInFlightForTest());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @Test
  void kataGenmoveAnalyzeEmptyEqualsThenPlayCommitsMove() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    black.isKatago = true;
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, white, 1);
    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = firstCommandId(black.commandText());

    black.parseEngineGameLineForTest("=" + commandId);
    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(1, transaction.operationsInFlightForTest());

    black.parseEngineGameLineForTest(kataAnalysisInfo());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());

    black.parseEngineGameLineForTest("play D4");
    assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
  }

  @Test
  void retiredAnalyzeTerminalAfterInitialAckDrainsWithoutLateMoveOrForce() throws Exception {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    black.isKatago = true;
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, EngineGamePlans.harness(0, 1, true), black, 0);
    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = firstCommandId(black.commandText());
    black.parseEngineGameLineForTest("=" + commandId);

    manager.clearEngineGame();
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
    black.parseEngineGameLineForTest("play D4");

    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
    assertEquals(0, transaction.operationsInFlightForTest());
    manager.runWatchdog();
    assertEquals(0, black.forceQuitAttempts.get());
    assertTrue(black.isStarted());
    assertTrue(black.isLoaded());
    assertNotNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
  }

  @Test
  void retiredAnalyzeInitialAckKeepsSuccessorBlockedUntilTerminal() throws Exception {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    black.isKatago = true;
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, EngineGamePlans.harness(0, 1, true), black, 0);
    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = firstCommandId(black.commandText());
    manager.clearEngineGame();

    black.parseEngineGameLineForTest("=" + commandId);
    assertEquals(1, transaction.openPhysicalRequestsForTest());
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
    black.parseEngineGameLineForTest(kataAnalysisInfo());
    black.parseEngineGameLineForTest("play");
    black.parseEngineGameLineForTest("play not-a-coordinate");
    assertEquals(1, transaction.openPhysicalRequestsForTest());
    black.parseEngineGameLineForTest("play pass");

    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
    assertEquals(0, transaction.operationsInFlightForTest());
    manager.runWatchdog();
    assertEquals(0, black.forceQuitAttempts.get());
    assertTrue(black.isStarted());
    assertTrue(black.isLoaded());
    assertNotNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void manualStopRestoresPositionBeforeSuccessfulOrFailedForegroundFence(boolean failFence)
      throws Exception {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    Field wrnControl = Menu.class.getDeclaredField("chkWRN");
    wrnControl.setAccessible(true);
    wrnControl.set(LizzieFrame.menu, new featurecat.lizzie.gui.JFontCheckBox());
    LizzieFrame.menu.txtWRN = new featurecat.lizzie.gui.JFontTextField();
    black.isKatago = true;
    AtomicBoolean engineHasLateStone = new AtomicBoolean();
    AtomicBoolean engineBlackToPlay = new AtomicBoolean(true);
    AtomicBoolean restoring = new AtomicBoolean();
    CountDownLatch restoreFenceReached = new CountDownLatch(1);
    ExactSnapshotRestoreProtocolFixture.Transport protocol =
        ExactSnapshotRestoreProtocolFixture.install(
            black,
            command -> {
              if (command.startsWith("kata-genmove_analyze")) return null;
              if (command.equals("clear_board") || command.startsWith("boardsize ")) {
                engineHasLateStone.set(false);
                engineBlackToPlay.set(true);
                restoring.set(true);
              }
              if (command.equals("name") && restoring.get()) {
                restoreFenceReached.countDown();
                return null;
              }
              return ExactSnapshotRestoreProtocolFixture.Response.success();
            });
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, EngineGamePlans.harness(0, 1, true), black, 0);
    assertTrue(black.genmoveForPk("B", transaction));
    manager.stopEngineGame(0, true);
    engineHasLateStone.set(true);
    engineBlackToPlay.set(false);
    black.parseEngineGameLineForTest("play D4");
    assertTrue(restoreFenceReached.await(2, TimeUnit.SECONDS));

    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertFalse(engineHasLateStone.get(), "foreground engine must not retain the late D4 stone");
    assertEquals(Lizzie.board.getHistory().isBlacksTurn(), engineBlackToPlay.get());
    assertFalse(black.isPondering());
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
    assertNull(black.beginExclusiveGtpLifecycleReservation());
    List<String> commands = protocol.rawCommands();
    int fenceId = firstCommandId(commands.get(commands.size() - 1));
    black.processCommandResponseLineForTest((failFence ? "?" : "=") + fenceId);
    assertEquals(!failFence, black.isLoaded());
    assertTrue(black.isStarted());
    assertFalse(black.isPondering());
    assertNotNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
  }

  /** The game leaves the engine that is to move as the primary, also when it was the secondary. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void endingAGameLeavesAnEngineInOneRoleOnly(boolean secondaryIsToMove) throws Exception {
    int previousSecondaryNo = EngineManager.currentEngineNo2;
    try {
      WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
      Leelaz secondary = secondaryIsToMove ? black : white;
      Lizzie.setPrimaryEngine(secondaryIsToMove ? white : black);
      Lizzie.leelaz2 = secondary;
      EngineManager.currentEngineNo2 = manager.engineList.indexOf(secondary);
      activeTransaction(manager, EngineGamePlans.harness(0, 1, false), black, 0);
      manager.changeEngIcoForEndPk();
      assertSame(black, Lizzie.leelaz);
      assertSame(secondaryIsToMove ? null : white, Lizzie.leelaz2);
      assertEquals(secondaryIsToMove ? -1 : 1, EngineManager.currentEngineNo2);
    } finally {
      EngineManager.currentEngineNo2 = previousSecondaryNo;
    }
  }

  @Test
  void validCoordinateAndPassResponsesCommitRealBoardAndSerializeNextGenmoveBehindPlayAck()
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.enginePkPonder = true;
    white.requireResponseBeforeSend = true;
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);

    assertTrue(black.genmoveForPk("B", transaction));
    int blackGenmoveId = commandIdFor(black.commandText(), "genmove B");
    black.parseEngineGameLineForTest("=" + blackGenmoveId + " D4");

    assertEquals(1, board.getHistory().getMoveNumber());
    assertFalse(board.getHistory().isBlacksTurn());
    assertSame(black, Lizzie.leelaz);
    assertEquals(0, EngineManager.currentEngineNo);
    assertFalse(EngineManager.isEmpty);
    assertTrue(white.commandText().contains("play B D4"));
    assertFalse(white.commandText().contains("genmove W"));

    int whitePlayId = commandIdFor(white.commandText(), "play B D4");
    white.processCommandResponseLineForTest("=" + whitePlayId);
    assertTrue(white.commandText().contains("genmove W"));
    assertTrue(
        commandLineIndex(white.commandText(), "play B D4")
            < commandLineIndex(white.commandText(), "genmove W"));

    int whiteGenmoveId = commandIdFor(white.commandText(), "genmove W");
    white.parseEngineGameLineForTest("=" + whiteGenmoveId + " pass");

    assertEquals(2, board.getHistory().getMoveNumber());
    assertTrue(board.getHistory().isBlacksTurn());
    assertSame(white, Lizzie.leelaz);
    assertEquals(1, EngineManager.currentEngineNo);
    assertFalse(EngineManager.isEmpty);
    assertTrue(black.commandText().contains("play W pass"));
    assertTrue(black.commandText().contains("genmove B"));
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void exactPostMoveClockSynchronizesBothFrozenColorsOnceBeforePlayAndGenmove()
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.enginePkPonder = true;
    black.requireResponseBeforeSend = true;
    white.requireResponseBeforeSend = true;
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    EngineCountDown blackClock = engineClock("kata-time_settings fischer 10 2", black, true);
    EngineCountDown whiteClock = engineClock("kata-time_settings fischer 10 2", white, false);
    assertTrue(
        EngineManager.installEngineGameCountDownsForTest(
            transaction, blackClock, whiteClock));

    assertTrue(black.genmoveForPk("B", transaction));
    int blackGenmoveId = commandIdFor(black.commandText(), "genmove B");
    black.parseEngineGameLineForTest("=" + blackGenmoveId + " D4");

    assertEquals(1, board.getHistory().getMoveNumber());
    assertEquals(1, commandLineCount(white.commandText(), "time_left W 12.00 0"));
    assertFalse(white.commandText().contains("play B D4"));
    assertFalse(white.commandText().contains("genmove W"));

    int whiteTimeId = commandIdFor(white.commandText(), "time_left W 12.00 0");
    white.processCommandResponseLineForTest("=" + whiteTimeId);
    assertTrue(white.commandText().contains("play B D4"));
    assertFalse(white.commandText().contains("genmove W"));
    int whitePlayId = commandIdFor(white.commandText(), "play B D4");
    white.processCommandResponseLineForTest("=" + whitePlayId);
    int whiteGenmoveId = commandIdFor(white.commandText(), "genmove W");
    white.parseEngineGameLineForTest("=" + whiteGenmoveId + " pass");

    assertEquals(2, board.getHistory().getMoveNumber());
    assertEquals(1, commandLineCount(black.commandText(), "time_left B 12.00 0"));
    assertFalse(black.commandText().contains("play W pass"));
    int blackTimeId = commandIdFor(black.commandText(), "time_left B 12.00 0");
    black.processCommandResponseLineForTest("=" + blackTimeId);
    assertTrue(black.commandText().contains("play W pass"));
    assertTrue(
        commandLineIndex(black.commandText(), "time_left B 12.00 0")
            < commandLineIndex(black.commandText(), "play W pass"));
    assertTrue(
        commandLineIndex(white.commandText(), "time_left W 12.00 0")
            < commandLineIndex(white.commandText(), "play B D4"));
    assertEquals(1, commandLineCount(white.commandText(), "time_left W 12.00 0"));
    assertEquals(1, commandLineCount(black.commandText(), "time_left B 12.00 0"));
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void exactTimeLeftErrorFailsOwningTransactionBeforeAnySuccessorCommand() throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.enginePkPonder = true;
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    EngineCountDown whiteClock = engineClock("kata-time_settings byoyomi 0 5 3", white, false);
    assertTrue(EngineManager.installEngineGameCountDownsForTest(transaction, null, whiteClock));

    assertTrue(black.genmoveForPk("B", transaction));
    int genmoveId = commandIdFor(black.commandText(), "genmove B");
    black.parseEngineGameLineForTest("=" + genmoveId + " D4");
    int timeId = commandIdFor(white.commandText(), "time_left W 5.00 3");
    assertFalse(white.commandText().contains("play B D4"));
    assertFalse(white.commandText().contains("genmove W"));

    white.processCommandResponseLineForTest("?" + timeId + " unsupported time_left");

    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(1, board.getHistory().getMoveNumber());
    assertFalse(white.commandText().contains("play B D4"));
    assertFalse(white.commandText().contains("genmove W"));
  }

  @Test
  void invalidExactClockOwnershipFailsInsteadOfStrandingCommittedMove() throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.enginePkPonder = true;
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    EngineCountDown whiteClock = engineClock("kata-time_settings byoyomi 0 5 3", white, false);
    assertTrue(EngineManager.installEngineGameCountDownsForTest(transaction, null, whiteClock));
    // Corrupt the frozen color after installation to model a stale/reused clock object. The
    // committed move must fail explicitly; consuming its once-only clock claim may never stall the
    // game with no successor command.
    whiteClock.initialize(true);

    assertTrue(black.genmoveForPk("B", transaction));
    int genmoveId = commandIdFor(black.commandText(), "genmove B");
    black.parseEngineGameLineForTest("=" + genmoveId + " D4");

    assertEquals(1, board.getHistory().getMoveNumber());
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertFalse(white.commandText().contains("time_left"));
    assertFalse(white.commandText().contains("play B D4"));
    assertFalse(white.commandText().contains("genmove W"));
    assertTrue(transaction.terminalFailure().getMessage().contains("clock lost exact"));
  }

  @Test
  void countdownTickCrossingByoyomiAndTerminalPerformsNoLateEngineWrite() {
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    EngineCountDown blackClock = engineClock("kata-time_settings byoyomi 0 0.01 2", black, true);
    assertTrue(EngineManager.installEngineGameCountDownsForTest(transaction, blackClock, null));

    EngineManager.tickEngineGameCountDownForTest(transaction);
    EngineManager.tickEngineGameCountDownForTest(transaction);
    assertEquals(0, commandLineCount(black.commandText(), "time_left"));

    manager.clearEngineGame();
    EngineManager.tickEngineGameCountDownForTest(transaction);
    blackClock.countDownCentiseconds();

    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(0, commandLineCount(black.commandText(), "time_left"));
  }

  @Test
  void opponentPlayErrorFailsExactGameAndCancelsQueuedNextGenmove() throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.enginePkPonder = true;
    white.requireResponseBeforeSend = true;
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);

    assertTrue(black.genmoveForPk("B", transaction));
    int genmoveId = commandIdFor(black.commandText(), "genmove B");
    black.parseEngineGameLineForTest("=" + genmoveId + " D4");
    int playId = commandIdFor(white.commandText(), "play B D4");
    assertFalse(white.commandText().contains("genmove W"));

    white.processCommandResponseLineForTest("?" + playId + " illegal move");

    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(1, board.getHistory().getMoveNumber());
    assertFalse(white.commandText().contains("genmove W"));
  }

  @Test
  void exactPostMoveNameErrorFailsOwningGameOnce() throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, gameInfo(), black, 0);
    EngineManager.EngineGamePrimaryContext primary =
        EngineManager.captureEngineGamePrimaryContext(
            black, black.currentEngineIncarnation());
    EngineManager.EngineGameMoveResponseContext response =
        EngineManager.captureEngineGameAnalysisMoveContext(primary);
    EngineManager.EngineGamePostMoveToken postMove =
        EngineManager.commitEngineGameMove(response, 3, 3, black, 0);
    assertNotNull(postMove);
    assertTrue(black.nameCmdfornoponder(postMove));
    int nameId = commandIdFor(black.commandText(), "name");

    black.processCommandResponseLineForTest("?" + nameId + " unsupported");

    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(1, board.getHistory().getMoveNumber());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void committedEngineGameMovePlaysGlobalStoneSoundOnceForCommittedNode(boolean pass)
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.playSound = true;
    List<BoardHistoryNode> sounded = new CopyOnWriteArrayList<>();
    StoneSoundTestSupport.setStoneSound(sounded::add);
    EngineManager.EngineGameMoveResponseContext response = activeAnalysisMoveResponse();

    EngineManager.EngineGamePostMoveToken postMove =
        EngineManager.commitEngineGameMove(
            response, pass ? null : 3, pass ? null : 3, black, 0);

    assertNotNull(postMove);
    assertEquals(List.of(board.getHistory().getCurrentHistoryNode()), sounded);
    assertSame(postMove.boardNode, sounded.get(0));
    assertNull(
        EngineManager.commitEngineGameMove(response, pass ? null : 4, pass ? null : 4, black, 0));
    assertEquals(1, sounded.size());
  }

  @Test
  void committedEngineGameMoveStaysSilentWhenGlobalStoneSoundIsOff() throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.playSound = false;
    AtomicInteger sounds = new AtomicInteger();
    StoneSoundTestSupport.setStoneSound(node -> sounds.incrementAndGet());

    assertNotNull(
        EngineManager.commitEngineGameMove(activeAnalysisMoveResponse(), 3, 3, black, 0));

    assertEquals(1, board.getHistory().getMoveNumber());
    assertEquals(0, sounds.get());
  }

  @Test
  void engineGameMoveSoundFailureKeepsCommittedMoveAndGameActive() throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.playSound = true;
    StoneSoundTestSupport.setStoneSound(
        node -> {
          throw new IllegalStateException("audio device unavailable");
        });
    EngineManager.EngineGameMoveResponseContext response = activeAnalysisMoveResponse();

    EngineManager.EngineGamePostMoveToken postMove =
        EngineManager.commitEngineGameMove(response, 3, 3, black, 0);

    assertNotNull(postMove);
    assertTrue(EngineManager.isCurrentEngineGamePostMoveToken(postMove));
    assertEquals(EngineManager.EngineGamePhase.ACTIVE, response.transaction.phase());
  }

  @ParameterizedTest
  @CsvSource({
    "false,false,false", "false,false,true", "false,true,false", "false,true,true",
    "true,false,false", "true,false,true", "true,true,false", "true,true,true"
  })
  void engineGameSoundHonorsExistingSyncPreference(
      boolean silenceSync, boolean urlSgf, boolean syncBoard) throws Exception {
    Lizzie.board = recordingBoard();
    Lizzie.config.playSound = true;
    Lizzie.config.notPlaySoundInSync = silenceSync;
    boolean previousUrlSgf = LizzieFrame.urlSgf;
    LizzieFrame.urlSgf = urlSgf;
    frame.syncBoard = syncBoard;
    AtomicInteger sounds = new AtomicInteger();
    StoneSoundTestSupport.setStoneSound(node -> sounds.incrementAndGet());
    try {
      assertNotNull(
          EngineManager.commitEngineGameMove(activeAnalysisMoveResponse(), 3, 3, black, 0));
      assertEquals(silenceSync && (urlSgf || syncBoard) ? 0 : 1, sounds.get());
      assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    } finally {
      LizzieFrame.urlSgf = previousUrlSgf;
    }
  }

  @ParameterizedTest
  @CsvSource({"-1,-1", "19,19", "3,3"})
  void rejectedEngineGameMoveNeverSounds(int x, int y) throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    board.getHistory().place(3, 3, Stone.WHITE);
    BoardHistoryNode parent = board.getHistory().getCurrentHistoryNode();
    Lizzie.config.playSound = true;
    AtomicInteger sounds = new AtomicInteger();
    StoneSoundTestSupport.setStoneSound(node -> sounds.incrementAndGet());
    EngineManager.EngineGameMoveResponseContext response = activeAnalysisMoveResponse();

    assertThrows(
        IllegalStateException.class,
        () -> EngineManager.commitEngineGameMove(response, x, y, black, 0));

    assertSame(parent, board.getHistory().getCurrentHistoryNode());
    assertEquals(0, parent.numberOfChildren());
    assertEquals(0, sounds.get());
    assertEquals(EngineManager.EngineGamePhase.FAILED, response.transaction.phase());
  }

  @Test
  void historyCanAdvanceWhileCommittedMoveSoundKeepsItsOriginalNode() throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.playSound = true;
    EngineManager.EngineGameMoveResponseContext response = activeAnalysisMoveResponse();
    CountDownLatch soundEntered = new CountDownLatch(1);
    CountDownLatch releaseSound = new CountDownLatch(1);
    AtomicReference<BoardHistoryNode> sounded = new AtomicReference<>();
    StoneSoundTestSupport.setStoneSound(
        node -> {
          sounded.set(node);
          soundEntered.countDown();
          await(releaseSound);
        });
    AtomicReference<EngineManager.EngineGamePostMoveToken> result = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread commit =
        new Thread(
            () -> {
              try {
                result.set(EngineManager.commitEngineGameMove(response, 3, 3, black, 0));
              } catch (Throwable commitFailure) {
                failure.set(commitFailure);
              }
            },
            "engine-game-sound-history-race");

    commit.start();
    try {
      assertTrue(soundEntered.await(2, TimeUnit.SECONDS));
      synchronized (board) {
        board.getHistory().pass(Stone.WHITE);
      }
      assertNotSame(sounded.get(), board.getHistory().getCurrentHistoryNode());
    } finally {
      releaseSound.countDown();
      commit.join(2000L);
    }

    assertFalse(commit.isAlive());
    assertNull(failure.get());
    assertNotNull(result.get());
    assertSame(result.get().boardNode, sounded.get());
    assertEquals(2, board.getHistory().getMoveNumber());
  }

  private EngineManager.EngineGameMoveResponseContext activeAnalysisMoveResponse()
      throws Exception {
    activeTransaction(installManager(), gameInfo(), black, 0);
    EngineManager.EngineGamePrimaryContext primary =
        EngineManager.captureEngineGamePrimaryContext(black, black.currentEngineIncarnation());
    return EngineManager.captureEngineGameAnalysisMoveContext(primary);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void responseOnFirstPhysicalGenmoveByteFindsInstalledCarrierAndCommitsExactlyOnce(boolean pass)
      throws Exception {
    ImmediateGenmoveResponseOutput output = new ImmediateGenmoveResponseOutput();
    black.bindLiveRuntime(output);
    String response =
        "=" + black.nextEngineGameResponseCommandIdForTest() + (pass ? " pass" : " D4");
    output.arm(black, response);
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    Lizzie.config.enginePkPonder = true;
    Lizzie.config.playSound = true;
    List<BoardHistoryNode> sounded = new CopyOnWriteArrayList<>();
    StoneSoundTestSupport.setStoneSound(sounded::add);
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);

    assertTrue(black.genmoveForPk("B", transaction));

    assertNull(output.responseFailure.get());
    assertEquals(1, output.responses.get());
    assertEquals(1, board.getHistory().getMoveNumber());
    assertFalse(board.getHistory().isBlacksTurn());
    assertSame(black, Lizzie.leelaz);
    assertTrue(white.commandText().contains(pass ? "play B pass" : "play B D4"));
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertEquals(List.of(board.getHistory().getCurrentHistoryNode()), sounded);
    black.parseEngineGameLineForTest(response);
    assertEquals(1, sounded.size());
    assertEquals(1, board.getHistory().getMoveNumber());
  }

  @Test
  void terminalAfterNumberedResponseSettlementFencesAllLateParserSideEffects()
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    black.blockAfterEngineGameResponseSettlement();
    assertTrue(black.genmoveForPk("B", transaction));
    int genmoveId = commandIdFor(black.commandText(), "genmove B");
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseEngineGameLineForTest("=" + genmoveId + " resign");
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "engine-game-response-settled-terminal-race");

    parser.start();
    assertTrue(black.responseSettled.await(2, TimeUnit.SECONDS));
    manager.clearEngineGame();
    String blackCommandsAfterTerminal = black.commandText();
    String whiteCommandsAfterTerminal = white.commandText();
    int movesAfterTerminal = board.getHistory().getMoveNumber();
    black.releaseSettledResponse.countDown();
    parser.join(2000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertFalse(black.resigned);
    assertEquals(movesAfterTerminal, board.getHistory().getMoveNumber());
    assertEquals(blackCommandsAfterTerminal, black.commandText());
    assertEquals(whiteCommandsAfterTerminal, white.commandText());

    EngineGamePlan successorInfo = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction successor =
        activeTransaction(manager, successorInfo, black, 0);
    assertTrue(EngineManager.isCurrentEngineGameTransaction(successor));
  }

  @Test
  void stopCancelsQueuedGenmoveBeforePhysicalWriteAndReturnsWithoutWaitingForPriorWrite()
      throws Exception {
    BlockingFirstWriteOutput output = new BlockingFirstWriteOutput();
    black.bindLiveRuntime(output);
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    AtomicReference<Throwable> senderFailure = new AtomicReference<>();
    Thread sender =
        new Thread(
            () -> {
              try {
                black.sendCommand("protocol_version");
              } catch (Throwable failure) {
                senderFailure.set(failure);
              }
            },
            "engine-game-stop-before-genmove-write");

    sender.start();
    assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
    assertTrue(black.genmoveForPk("B", transaction));
    manager.clearEngineGame();

    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertFalse(output.text().contains("genmove"));
    output.releaseWrite.countDown();
    sender.join(2000L);
    assertFalse(sender.isAlive());
    assertNull(senderFailure.get());
    assertFalse(output.text().contains("genmove"));
  }

  @Test
  void reservedQueuedStartupBeforeBytesNeverSchedulesPhysicalForce() throws Exception {
    BlockingFirstWriteOutput output = new BlockingFirstWriteOutput();
    black.bindLiveRuntime(output);
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    AtomicReference<Throwable> senderFailure = new AtomicReference<>();
    Thread sender =
        new Thread(
            () -> {
              try {
                black.sendCommand("protocol_version");
              } catch (Throwable failure) {
                senderFailure.set(failure);
              }
            },
            "engine-game-stop-before-startup-write");

    sender.start();
    assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    manager.clearEngineGame();

    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
    assertFalse(manager.hasPendingWatchdog());
    assertEquals(0, black.forceQuitAttempts.get());
    assertFalse(output.text().contains("clear_cache"));
    output.releaseWrite.countDown();
    sender.join(2000L);
    assertFalse(sender.isAlive());
    assertNull(senderFailure.get());
    assertFalse(output.text().contains("clear_cache"));
  }

  @Test
  void genericInFlightOperationNeverSchedulesPhysicalForce() throws Exception {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    CountDownLatch operationEntered = new CountDownLatch(1);
    CountDownLatch releaseOperation = new CountDownLatch(1);
    AtomicReference<Throwable> operationFailure = new AtomicReference<>();
    Thread operation =
        new Thread(
            () -> {
              try {
                EngineManager.runIfCurrentEngineGameOperation(
                    transaction,
                    () -> {
                      operationEntered.countDown();
                      await(releaseOperation);
                    });
              } catch (Throwable failure) {
                operationFailure.set(failure);
              }
            },
            "generic-engine-game-operation");

    operation.start();
    assertTrue(operationEntered.await(2, TimeUnit.SECONDS));
    manager.clearEngineGame();

    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(1, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
    assertFalse(manager.hasPendingWatchdog());
    assertEquals(0, black.forceQuitAttempts.get());
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));

    releaseOperation.countDown();
    operation.join(2_000L);
    assertFalse(operation.isAlive());
    assertNull(operationFailure.get());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertNotNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
  }

  @Test
  void physicalRequestWithoutResponseForcesOnceAndCompletesRetirement() throws Exception {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());

    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    assertEquals(1, transaction.operationsInFlightForTest());
    assertEquals(1, transaction.openPhysicalRequestsForTest());
    manager.clearEngineGame();

    assertTrue(manager.hasPendingWatchdog());
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
    manager.runWatchdog();

    assertEquals(1, black.forceQuitAttempts.get());
    assertEquals(1, black.successfulForceQuits.get());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
    assertNotNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
  }

  @Test
  void naturalResponseBeforeGracePreventsPhysicalForce() throws Exception {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());

    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    int commandId = commandIdFor(black.commandText(), "clear_cache");
    manager.clearEngineGame();
    assertTrue(manager.hasPendingWatchdog());

    black.processCommandResponseLineForTest("=" + commandId);
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
    manager.runWatchdog();

    assertEquals(0, black.forceQuitAttempts.get());
    assertEquals(0, black.successfulForceQuits.get());
  }

  @Test
  void responseRacingClaimedForceClosesPhysicalLeaseExactlyOnce() throws Exception {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.blockForceQuit();
    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    int commandId = commandIdFor(black.commandText(), "clear_cache");
    manager.clearEngineGame();
    AtomicReference<Throwable> watchdogFailure = new AtomicReference<>();
    Thread watchdog =
        new Thread(
            () -> {
              try {
                manager.runWatchdog();
              } catch (Throwable failure) {
                watchdogFailure.set(failure);
              }
            },
            "engine-game-response-force-race");

    watchdog.start();
    assertTrue(black.forceQuitEntered.await(2, TimeUnit.SECONDS));
    black.processCommandResponseLineForTest("=" + commandId);
    assertEquals(
        1,
        transaction.operationsInFlightForTest(),
        "a response cannot steal a lease after the force owner has claimed it");
    black.releaseForceQuit.countDown();
    watchdog.join(2_000L);

    assertFalse(watchdog.isAlive());
    assertNull(watchdogFailure.get());
    assertEquals(1, black.forceQuitAttempts.get());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
  }

  @Test
  void watchdogCannotForceReplacementAfterOldBindingWasRebound() {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    Object oldBinding = black.currentEngineIncarnation();
    EngineManager.EngineGamePhysicalRequestLease request =
        EngineManager.claimEngineGameStartupOutput(transaction, black, oldBinding);
    assertNotNull(request);
    manager.clearEngineGame();

    black.bindLiveRuntime();
    Object replacement = black.currentEngineIncarnation();
    assertNotSame(oldBinding, replacement);
    manager.runWatchdog();

    assertEquals(1, black.forceQuitAttempts.get());
    assertEquals(0, black.successfulForceQuits.get());
    assertSame(replacement, black.currentEngineIncarnation());
    assertTrue(black.started);
    assertTrue(black.isLoaded);
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void sameBindingWithMultiplePhysicalRequestsPerformsOneAbort() {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());

    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    black.sendEngineGameStartupCommandForTest("name", transaction);
    assertEquals(2, transaction.operationsInFlightForTest());
    assertEquals(2, transaction.openPhysicalRequestsForTest());
    manager.clearEngineGame();
    manager.runWatchdog();

    assertEquals(1, black.forceQuitAttempts.get());
    assertEquals(1, black.successfulForceQuits.get());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
  }

  @Test
  void forceFailureIsDiagnosedButStillReleasesEveryClaimedLease() {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    RuntimeException forceFailure = new IllegalStateException("controlled exact force failure");
    black.forceQuitFailure = forceFailure;

    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    black.sendEngineGameStartupCommandForTest("name", transaction);
    manager.clearEngineGame();
    manager.runWatchdog();

    assertSame(forceFailure, transaction.terminalFailure());
    assertEquals(1, black.forceQuitAttempts.get());
    assertEquals(0, black.successfulForceQuits.get());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
    assertNotNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
  }

  @Test
  void blackAndWhitePhysicalStreamsAreForcedIndependently() {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());

    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    white.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    assertEquals(2, transaction.operationsInFlightForTest());
    manager.clearEngineGame();
    manager.runWatchdog();

    assertEquals(1, black.forceQuitAttempts.get());
    assertEquals(1, white.forceQuitAttempts.get());
    assertEquals(1, black.successfulForceQuits.get());
    assertEquals(1, white.successfulForceQuits.get());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
  }

  @Test
  void schedulerFailureUsesIndependentFallbackAndCannotStrandRetirement() throws Exception {
    FailingWatchdogSchedulerManager manager =
        installManager(new FailingWatchdogSchedulerManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.blockForceQuit();
    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);

    manager.clearEngineGame();
    assertTrue(black.forceQuitEntered.await(2, TimeUnit.SECONDS));
    black.releaseForceQuit.countDown();
    assertTrue(black.forceQuitFinished.await(2, TimeUnit.SECONDS));
    awaitNoEngineGameOperations(transaction);

    assertSame(manager.schedulingFailure, transaction.terminalFailure());
    assertEquals(1, black.forceQuitAttempts.get());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, transaction.openPhysicalRequestsForTest());
    assertNotNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
  }

  @Test
  void graceConfigurationFailureFallsBackToDefaultBound() {
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    RuntimeException graceFailure =
        new IllegalStateException("controlled physical-watchdog grace failure");
    manager.graceFailure = graceFailure;
    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);

    manager.clearEngineGame();

    assertSame(graceFailure, transaction.terminalFailure());
    assertTrue(manager.hasPendingWatchdog());
    manager.runWatchdog();
    assertEquals(1, black.forceQuitAttempts.get());
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void terminalDoesNotWaitForParserQueuedBehindBlockedExactStateWrite() throws Exception {
    ArmableBlockingWriteOutput output = new ArmableBlockingWriteOutput();
    black.bindLiveRuntime(output);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    black.isKatago = true;
    black.sendEngineGameStartupCommandForTest("kata-analyze B 30", transaction);
    int analyzeId = commandIdFor(black.commandText(), "kata-analyze B 30");
    black.processCommandResponseLineForTest("=" + analyzeId);
    black.blockAfterAnalysisInfoAdmissionSnapshotCapture();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    AtomicReference<Throwable> senderFailure = new AtomicReference<>();
    AtomicReference<Throwable> terminalFailure = new AtomicReference<>();
    CountDownLatch parserCompleted = new CountDownLatch(1);
    CountDownLatch terminalCompleted = new CountDownLatch(1);
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              } finally {
                parserCompleted.countDown();
              }
            },
            "engine-game-parser-before-exact-state-write");
    Thread sender =
        new Thread(
            () -> {
              try {
                black.sendEngineGameStartupCommandForTest("clear_board", transaction);
              } catch (Throwable failure) {
                senderFailure.set(failure);
              }
            },
            "engine-game-blocked-exact-state-write");
    Thread terminal =
        new Thread(
            () -> {
              try {
                manager.clearEngineGame();
              } catch (Throwable failure) {
                terminalFailure.set(failure);
              } finally {
                terminalCompleted.countDown();
              }
            },
            "engine-game-state-write-terminal");

    boolean parserReturnedBeforeTransport;
    boolean terminalReturnedBeforeTransport;
    parser.start();
    try {
      assertTrue(black.analysisInfoSnapshotCaptured.await(2, TimeUnit.SECONDS));
      output.arm();
      sender.start();
      assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
      assertTrue(black.getBestMoves().isEmpty());
      black.releaseAnalysisInfoSnapshot.countDown();
      parserReturnedBeforeTransport = parserCompleted.await(2, TimeUnit.SECONDS);
      terminal.start();
      terminalReturnedBeforeTransport = terminalCompleted.await(2, TimeUnit.SECONDS);
    } finally {
      black.releaseAnalysisInfoSnapshot.countDown();
      output.releaseWrite.countDown();
    }
    terminal.join(2_000L);
    sender.join(2_000L);
    parser.join(2_000L);

    assertTrue(parserReturnedBeforeTransport);
    assertTrue(terminalReturnedBeforeTransport);
    assertFalse(parser.isAlive());
    assertFalse(terminal.isAlive());
    assertFalse(sender.isAlive());
    assertNull(parserFailure.get());
    assertNull(senderFailure.get());
    assertNull(terminalFailure.get());
    assertEquals(0, black.exactAnalysisActions.get());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
  }

  @Test
  void terminalDoesNotWaitForGenmoveParserBehindBlockedPhysicalWrite() throws Exception {
    ArmableBlockingWriteOutput output = new ArmableBlockingWriteOutput();
    black.bindLiveRuntime(output);
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    black.isKatago = true;
    output.arm();
    AtomicBoolean genmoveAccepted = new AtomicBoolean();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    AtomicReference<Throwable> senderFailure = new AtomicReference<>();
    AtomicReference<Throwable> terminalFailure = new AtomicReference<>();
    CountDownLatch parserCompleted = new CountDownLatch(1);
    CountDownLatch terminalCompleted = new CountDownLatch(1);
    Thread sender =
        new Thread(
            () -> {
              try {
                genmoveAccepted.set(black.genmoveForPk("B", transaction));
              } catch (Throwable failure) {
                senderFailure.set(failure);
              }
            },
            "engine-game-blocked-genmove-write");
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseEngineGameLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              } finally {
                parserCompleted.countDown();
              }
            },
            "engine-game-info-during-blocked-genmove-write");
    Thread terminal =
        new Thread(
            () -> {
              try {
                manager.clearEngineGame();
              } catch (Throwable failure) {
                terminalFailure.set(failure);
              } finally {
                terminalCompleted.countDown();
              }
            },
            "engine-game-genmove-write-terminal");

    boolean parserReturnedBeforeTransport;
    boolean terminalReturnedBeforeTransport;
    sender.start();
    try {
      assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
      parser.start();
      parserReturnedBeforeTransport = parserCompleted.await(2, TimeUnit.SECONDS);
      terminal.start();
      terminalReturnedBeforeTransport = terminalCompleted.await(2, TimeUnit.SECONDS);
      assertEquals(1, transaction.operationsInFlightForTest());
    } finally {
      output.releaseWrite.countDown();
    }
    terminal.join(2_000L);
    sender.join(2_000L);
    parser.join(2_000L);

    assertTrue(parserReturnedBeforeTransport);
    assertTrue(terminalReturnedBeforeTransport);
    assertFalse(parser.isAlive());
    assertFalse(terminal.isAlive());
    assertFalse(sender.isAlive());
    assertNull(parserFailure.get());
    assertNull(senderFailure.get());
    assertNull(terminalFailure.get());
    assertTrue(genmoveAccepted.get());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    int commandId = commandIdFor(output.text(), "kata-genmove_analyze B 0");
    black.parseEngineGameLineForTest("?" + commandId + " retired request");
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @ParameterizedTest
  @CsvSource({
      "pause,false,false", "pause,true,false", "pause,false,true", "pause,true,true",
      "manual,false,false", "manual,true,false", "manual,false,true", "manual,true,true",
      "komi,false,false", "komi,true,false", "komi,false,true", "komi,true,true",
      "parameters,false,false", "parameters,true,false", "parameters,false,true", "parameters,true,true"
  })
  void terminalCanCancelBlockedAnalysisCommands(
      String source, boolean whiteParticipant, boolean blockWrite) throws Exception {
    String command = source.equals("pause") ? "stop" : "kata-analyze";
    BlockingCommandFlushOutput output = new BlockingCommandFlushOutput(command, blockWrite);
    StateMachineLeelaz blockedEngine = whiteParticipant ? white : black;
    blockedEngine.bindLiveRuntime(output);
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineGameParameterSession session = breadthSession(0.0, 0.0);
    Lizzie.config.enginePkPonder = true;
    try (FakeKataParameters kata = new FakeKataParameters(0.3, 0.7)) {
      EngineManager.EngineGameOwnerTransaction owner =
          activeTransaction(manager, breadthPlan(0, 1, 0.0, 0.0), black, 0);
      session.applyOpening(owner);
      if (source.equals("manual")) {
        pauseAndAwaitStopCommands(owner);
      }
      output.beforeBlockedCommand = kata::hold;
      output.armed = true;
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread caller = new Thread(() -> {
        try {
          switch (source) {
            case "pause" -> EngineManager.pauseEngineGame(owner);
            case "manual" -> EngineManager.resumeEngineGame(owner);
            case "komi" -> EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {});
            case "parameters" -> EngineGameParameterSession.revise(owner,
                featurecat.lizzie.enginegame.EngineGameParameterRequest.wrn(0.8, null), () -> {});
            default -> throw new AssertionError(source);
          }
        } catch (Throwable thrown) {
          failure.compareAndSet(null, thrown);
        }
      }, "blocked-analysis-command");
      Thread terminal = new Thread(() -> {
        try {
          manager.clearEngineGame();
        } catch (Throwable thrown) {
          failure.compareAndSet(null, thrown);
        }
      }, "cancel-blocked-analysis-command");
      Thread parser = new Thread(() -> {
        try {
          blockedEngine.parseAnalysisLineForTest(kataAnalysisInfo());
        } catch (Throwable thrown) {
          failure.compareAndSet(null, thrown);
        }
      }, "info-during-blocked-analysis-command");
      Thread unavailable = new Thread(() -> {
        try {
          assertTrue(blockedEngine.markUnavailableIfCurrentIncarnation(
              whiteParticipant ? owner.whiteIncarnation : owner.blackIncarnation));
        } catch (Throwable thrown) {
          failure.compareAndSet(null, thrown);
        }
      }, "state-publication-during-blocked-analysis-command");
      try {
        caller.start();
        assertTrue(output.flushEntered.await(2, TimeUnit.SECONDS));
        parser.start();
        parser.join(1000L);
        unavailable.start();
        unavailable.join(1000L);
        assertFalse(unavailable.isAlive(), "endpoint state must not wait for physical output");
        terminal.start();
        terminal.join(1000L);
        assertFalse(terminal.isAlive(), "terminal must not wait for " + source + " transport");
        assertFalse(parser.isAlive(), "parser must not retain the terminal fence behind transport");
        assertTrue(manager.hasPendingWatchdog(), "the physical request must remain cancellable");
        assertEquals(EngineManager.EngineGamePhase.CANCELLED, owner.phase());
        manager.runWatchdog();
        assertEquals(1, blockedEngine.forceQuitAttempts.get());
        assertTrue(blockedEngine.getBestMoves().isEmpty(), "premature info must not be published");
      } finally {
        output.releaseFlush.countDown();
        kata.release();
        caller.join(2000L);
        terminal.join(2000L);
        parser.join(2000L);
        unavailable.join(2000L);
      }
      assertFalse(caller.isAlive());
      assertNull(failure.get());
      awaitOperationsReleased(owner);
      assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
    }
  }

  @ParameterizedTest
  @CsvSource({"startup,false", "startup,true", "postMove,false", "postMove,true",
      "genmove,false", "genmove,true"})
  void earlyResponseCannotRetireTheWriterOrHideItsFailure(String source, boolean failFlush)
      throws Exception {
    boolean genmove = source.equals("genmove");
    BlockingCommandFlushOutput output =
        new BlockingCommandFlushOutput(genmove ? "kata-genmove_analyze" : "stop");
    black.bindLiveRuntime(output);
    black.isKatago = true;
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, EngineGamePlans.harness(0, 1, genmove), black, 0);
    EngineManager.EngineGamePostMoveToken turn = source.equals("postMove")
        ? EngineManager.commitEngineGameMove(EngineManager.captureEngineGameAnalysisMoveContext(
            EngineManager.captureEngineGamePrimaryContext(black, black.currentEngineIncarnation())),
            3, 3, black, 0) : null;
    AtomicReference<Throwable> senderFailure = new AtomicReference<>();
    Thread sender = new Thread(() -> {
      try {
        switch (source) {
          case "startup" -> black.sendEngineGameStartupCommandForTest("stop", owner);
          case "postMove" -> black.nameCmdfornoponder(turn);
          case "genmove" -> black.genmoveForPk("B", owner);
          default -> throw new AssertionError(source);
        }
      } catch (Throwable failure) {
        senderFailure.set(failure);
      }
    }, "response-before-flush-return");
    output.armed = true;
    output.failAfterRelease = failFlush;
    try {
      sender.start();
      assertTrue(output.flushEntered.await(2, TimeUnit.SECONDS));
      int id = firstCommandId(output.toString());
      if (genmove) black.parseEngineGameLineForTest("?" + id + " controlled rejection");
      else black.processCommandResponseLineForTest("=" + id);
      assertEquals(1, owner.openPhysicalRequestsForTest(), "response does not finish the writer");
      assertFalse(owner.retirementFinishedForTest());
      if (!failFlush) {
        manager.clearEngineGame();
        assertTrue(manager.hasPendingWatchdog());
        manager.runWatchdog();
        assertEquals(1, black.forceQuitAttempts.get());
      }
    } finally {
      output.releaseFlush.countDown();
      sender.join(2000L);
    }
    assertFalse(sender.isAlive());
    if (failFlush) {
      awaitCondition(() -> owner.phase() == EngineManager.EngineGamePhase.FAILED);
    } else {
      assertNull(senderFailure.get());
    }
    settleEngineGameCommands(white);
    awaitOperationsReleased(owner);
  }

  @Test
  void exactDispatchedAnalysisRemainsCancellable() throws Exception {
    String command = "kata-analyze B 30";
    BlockingCommandFlushOutput output = new BlockingCommandFlushOutput(command);
    black.bindLiveRuntime(output);
    black.isKatago = true;
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction owner = beginPreparing(manager, gameInfo());
    assertTrue(EngineManager.transitionEngineGameToDispatched(owner));
    assertTrue(EngineManager.bindEngineGameStartupIncarnation(owner, black, black.currentEngineIncarnation()));
    assertTrue(EngineManager.bindEngineGameStartupIncarnation(owner, white, white.currentEngineIncarnation()));
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread sender = new Thread(() -> {
      try {
        black.sendEngineGameStartupCommandForTest(command, owner);
      } catch (Throwable thrown) {
        failure.compareAndSet(null, thrown);
      }
    }, "blocked-starting-analysis");
    Thread terminal = new Thread(() -> {
      try {
        manager.clearEngineGame();
      } catch (Throwable thrown) {
        failure.compareAndSet(null, thrown);
      }
    }, "cancel-blocked-starting-analysis");
    output.armed = true;
    try {
      sender.start();
      assertTrue(output.flushEntered.await(2, TimeUnit.SECONDS));
      black.parseAnalysisLineForTest(kataAnalysisInfo());
      assertEquals(0, black.exactAnalysisActions.get());
      assertEquals(0, black.ordinaryAnalysisActions.get());
      terminal.start();
      terminal.join(1000L);
      assertFalse(terminal.isAlive());
      assertTrue(manager.hasPendingWatchdog());
      manager.runWatchdog();
      assertEquals(1, black.forceQuitAttempts.get());
    } finally {
      output.releaseFlush.countDown();
      sender.join(2000L);
      terminal.join(2000L);
    }
    assertNull(failure.get());
    awaitOperationsReleased(owner);
  }

  @Test
  void terminalDoesNotWaitForAnalysisWriterWaitingOnTheOutputMonitor() throws Exception {
    java.io.BufferedOutputStream output = Leelaz.createCommandOutputStream(new ByteArrayOutputStream());
    black.installCommandOutputForTest(output);
    black.isKatago = true;
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction owner = activeTransaction(manager, gameInfo(), black, 0);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread sender = new Thread(() -> {
      try {
        black.sendEngineGameStartupCommandForTest("kata-analyze B 30", owner);
      } catch (Throwable thrown) {
        failure.compareAndSet(null, thrown);
      }
    }, "analysis-waiting-for-output-monitor");
    Thread terminal = new Thread(() -> {
      try {
        manager.clearEngineGame();
      } catch (Throwable thrown) {
        failure.compareAndSet(null, thrown);
      }
    }, "cancel-analysis-waiting-for-output-monitor");
    try {
      synchronized (output) {
        sender.start();
        awaitThreadState(sender, Thread.State.BLOCKED);
        terminal.start();
        terminal.join(1000L);
        assertFalse(terminal.isAlive(), "waiting for the transport monitor is also blocking I/O");
        assertTrue(manager.hasPendingWatchdog());
        manager.runWatchdog();
      }
    } finally {
      sender.join(2000L);
      terminal.join(2000L);
    }
    assertNull(failure.get());
    assertFalse(sender.isAlive());
    awaitOperationsReleased(owner);
  }

  @ParameterizedTest
  @CsvSource({"manual,stop", "manual,kata-genmove_analyze", "manual,kata-analyze",
      "komi,stop", "komi,kata-genmove_analyze", "komi,kata-analyze"})
  void terminalCanCancelEveryBlockedGenmoveResumeCommand(String source, String command)
      throws Exception {
    BlockingCommandFlushOutput output = new BlockingCommandFlushOutput(command);
    StateMachineLeelaz blockedEngine = command.equals("kata-analyze") ? white : black;
    blockedEngine.bindLiveRuntime(output);
    black.isKatago = white.isKatago = true;
    Lizzie.config.enginePkPonder = true;
    WatchdogEngineManager manager = installManager(new WatchdogEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, EngineGamePlans.harness(0, 1, true), black, 0);
    EngineManager.pauseEngineGame(owner);
    assertFalse(black.genmoveForPk("B", owner));
    assertEquals(EngineGameSide.BLACK, owner.pendingGenmoveSideForTest());
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
    AtomicReference<Throwable> resumeFailure = new AtomicReference<>();
    AtomicReference<Throwable> terminalFailure = new AtomicReference<>();
    Thread resume = new Thread(() -> {
      try {
        EngineManager.resumeEngineGame(owner);
      } catch (Throwable failure) {
        resumeFailure.set(failure);
      }
    }, "blocked-genmove-resume");
    Thread terminal = new Thread(() -> {
      try {
        manager.clearEngineGame();
      } catch (Throwable failure) {
        terminalFailure.set(failure);
      }
    }, "cancel-blocked-genmove-resume");
    output.armed = true;
    boolean cancelledBeforeRelease;
    boolean watchdogScheduled;
    try {
      if (source.equals("komi")) {
        assertTrue(EngineManager.reviseEngineGameKomi(owner, 8.5, () -> {}));
        EngineManager.resumeEngineGame(owner); // Still held by the pending komi barrier.
        awaitKomiCommands("8.5");
        settleEngineGameCommands(black);
        settleEngineGameCommands(white);
      } else {
        resume.start();
      }
      assertTrue(output.flushEntered.await(2, TimeUnit.SECONDS));
      terminal.start();
      terminal.join(1000L);
      cancelledBeforeRelease = !terminal.isAlive();
      watchdogScheduled = manager.hasPendingWatchdog();
    } finally {
      output.releaseFlush.countDown();
      terminal.join(2000L);
      resume.join(2000L);
    }
    assertFalse(terminal.isAlive());
    assertFalse(resume.isAlive());
    assertNull(terminalFailure.get());
    assertNull(resumeFailure.get());
    assertTrue(cancelledBeforeRelease, "terminal must not wait for " + command + " transport");
    assertTrue(watchdogScheduled, "the blocked request must remain reachable by retirement");
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, owner.phase());
    manager.runWatchdog();
    awaitOperationsReleased(owner);
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void admittedGenmoveSurvivesPauseWithoutLosingOrDuplicatingThePendingTurn(boolean resumeAgain)
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    black.isKatago = white.isKatago = true;
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, EngineGamePlans.harness(0, 1, true), black, 0);
    EngineManager.pauseEngineGame(owner);
    assertFalse(black.genmoveForPk("B", owner));
    CountDownLatch admitted = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    black.beforeNameCommand = () -> {
      admitted.countDown();
      await(release);
    };
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread resume = new Thread(() -> {
      try {
        EngineManager.resumeEngineGame(owner);
      } catch (Throwable thrown) {
        failure.set(thrown);
      }
    }, "pause-after-genmove-admission");
    resume.start();
    try {
      assertTrue(admitted.await(2, TimeUnit.SECONDS));
      assertTrue(owner.mutationLock.tryLock(), "admission must release the lock before I/O");
      owner.mutationLock.unlock();
      EngineManager.pauseEngineGame(owner);
      if (resumeAgain) EngineManager.resumeEngineGame(owner);
    } finally {
      release.countDown();
      resume.join(2000L);
    }
    assertFalse(resume.isAlive());
    assertNull(failure.get());
    assertEquals(1, commandLineCount(black.commandText(), "kata-genmove_analyze B"));
    assertNull(owner.pendingGenmoveSideForTest());
    assertEquals(!resumeAgain, owner.paused());

    // An admitted current move may finish after Pause. Only its successor is deferred.
    black.parseEngineGameLineForTest(
        "=" + commandIdFor(black.commandText(), "kata-genmove_analyze B 0") + " D4");
    white.processCommandResponseLineForTest(
        "=" + commandIdFor(white.commandText(), "play B D4"));
    assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    if (!resumeAgain) {
      assertEquals(EngineGameSide.WHITE, owner.pendingGenmoveSideForTest());
      assertEquals(0, commandLineCount(white.commandText(), "kata-genmove_analyze W"));
      EngineManager.resumeEngineGame(owner);
    }
    assertNull(owner.pendingGenmoveSideForTest());
    assertEquals(1, commandLineCount(white.commandText(), "kata-genmove_analyze W"));
  }

  @Test
  void fastResumedGenmoveCannotBeFollowedByOldOpponentPonder() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    black.isKatago = white.isKatago = true;
    Lizzie.config.enginePkPonder = true;
    EngineManager.EngineGameOwnerTransaction owner =
        activeTransaction(manager, EngineGamePlans.harness(0, 1, true), black, 0);
    EngineManager.pauseEngineGame(owner);
    assertFalse(black.genmoveForPk("B", owner));
    CountDownLatch sent = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    black.afterGenmove = () -> {
      sent.countDown();
      await(release);
    };
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread resume = new Thread(() -> {
      try {
        EngineManager.resumeEngineGame(owner);
      } catch (Throwable thrown) {
        failure.set(thrown);
      }
    }, "fast-genmove-resume");
    resume.start();
    try {
      assertTrue(sent.await(2, TimeUnit.SECONDS));
      black.parseEngineGameLineForTest(
          "=" + commandIdFor(black.commandText(), "kata-genmove_analyze B 0") + " D4");
      white.processCommandResponseLineForTest(
          "=" + commandIdFor(white.commandText(), "play B D4"));
      assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
      assertEquals(1, commandLineCount(white.commandText(), "kata-genmove_analyze W"));
    } finally {
      release.countDown();
      resume.join(2000L);
    }
    assertFalse(resume.isAlive());
    assertNull(failure.get());
    String commands = white.commandText();
    assertEquals(1, commandLineCount(commands, "kata-analyze"));
    assertTrue(commands.indexOf("kata-analyze") < commands.indexOf("kata-genmove_analyze W"),
        "old ponder must precede the opponent's next turn: " + commands);
  }

  @Test
  void coldStartBootstrapNameErrorDoesNotFailEngineGameTransaction() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.isLoaded = false;
    black.isCheckingName = true;
    black.trackEngineGameBootstrapCompletion();

    black.dispatchEngineGameBootstrapCommandsForTest(transaction);
    assertTrue(black.engineGameBootstrapCompleted.await(2, TimeUnit.SECONDS));

    assertTrue(black.commandText().contains("name"));
    assertFalse(
        usesEngineGameResponseCommandId(black.commandText(), "name"),
        "cold-start bootstrap name must not use engine-game command id 600000000");
    black.processCommandResponseLineForTest("?");

    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertEquals(EngineManager.EngineGamePhase.PREPARING, transaction.phase());
  }

  @Test
  void coldStartBootstrapSetupErrorStillFailsEngineGameTransaction() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.isLoaded = false;
    black.isCheckingName = true;
    black.trackEngineGameBootstrapCompletion();

    black.dispatchEngineGameBootstrapCommandsForTest(transaction);
    assertTrue(black.engineGameBootstrapCompleted.await(2, TimeUnit.SECONDS));
    assertFalse(usesEngineGameResponseCommandId(black.commandText(), "name"));
    assertFalse(
        usesEngineGameResponseCommandId(black.commandText(), "boardsize 19")
            || usesEngineGameResponseCommandId(black.commandText(), "boardsize 13"),
        "pre-recognition boardsize must not use engine-game command id 600000000");

    black.processCommandResponseLineForTest("=");
    black.processCommandResponseLineForTest("=");
    black.processCommandResponseLineForTest("=");
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));

    black.processCommandResponseLineForTest("?");
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
  }

  /**
   * An engine game's clock first reads the search limits it will put back after the game. KataGo
   * 1.4 to 1.11 list {@code kata-get-param} but answer these limits with an error, which would fail
   * the game's start.
   */
  @ParameterizedTest
  @CsvSource({"1.11.0, false", "1.12.0, true", "1.18.2, true"})
  void engineGameClockReadsTheLimitsOnlyFromEnginesThatAnswerThem(
      String version, boolean answersLimits) throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    readyForSearchLimitReads(black, version);

    assertTrue(
        EngineManager.runEngineGameIoStepForTest(
            transaction,
            () ->
                DesktopTimeControl.applyEngineGameTime(
                    black, DesktopTimeControl.SideMode.FIXED, 5, "")));
    for (String key : List.of("maxVisits", "maxPlayouts", "maxTime")) {
      String read = "kata-get-param " + key;
      if (!black.commandText().contains(read)) continue;
      int id = commandIdFor(black.commandText(), read);
      black.processCommandResponseLineForTest(
          answersLimits ? "=" + id + " 1125899906842624" : "?" + id + " Invalid parameter");
    }
    black.processCommandResponseLineForTest(
        "=" + commandIdFor(black.commandText(), "time_settings 0 5 1"));

    assertEquals(EngineManager.EngineGamePhase.PREPARING, transaction.phase());
    assertEquals(answersLimits ? 3 : 0, commandLineCount(black.commandText(), "kata-get-param"));
  }

  @Test
  void engineGameCommandsUseDedicatedIdsOnlyAfterNameRecognition() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.isLoaded = false;
    black.isCheckingName = true;
    black.trackEngineGameBootstrapCompletion();

    black.dispatchEngineGameBootstrapCommandsForTest(transaction);
    assertTrue(black.engineGameBootstrapCompleted.await(2, TimeUnit.SECONDS));
    assertFalse(usesEngineGameResponseCommandId(black.commandText(), "name"));

    black.isCheckingName = false;
    black.isLoaded = true;
    int expectedId = black.nextEngineGameResponseCommandIdForTest();
    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);

    assertEquals(expectedId, commandIdFor(black.commandText(), "clear_cache"));
    assertTrue(expectedId >= 600000000 && expectedId < 700000000);
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }


  @Test
  void nameRecognitionTimeoutCancelsEngineGameTransaction() throws Exception {
    ShortNameTimeoutEngineManager manager =
        installManager(new ShortNameTimeoutEngineManager(allEngines()));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.started = true;
    black.isLoaded = false;
    black.isCheckingName = true;
    Object incarnation = black.currentEngineIncarnation();
    assertTrue(EngineManager.bindEngineGameStartupIncarnation(transaction, black, incarnation));

    EngineManager.PkEngineSynchronization completion =
        manager.synchronizePkEngineWhenReadyForTest(
            transaction, black, incarnation, () -> {}, () -> {});

    assertFalse(completion.awaitUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(2)));
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
  }

  @Test
  void alreadyRecognizedParticipantDoesNotWaitForNameRecognition() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.started = true;
    black.isLoaded = true;
    black.isCheckingName = false;
    Object incarnation = black.currentEngineIncarnation();
    assertTrue(EngineManager.bindEngineGameStartupIncarnation(transaction, black, incarnation));
    CountDownLatch synchronizedReady = new CountDownLatch(1);

    manager.synchronizePkEngineWhenReadyForTest(
        transaction, black, incarnation, synchronizedReady::countDown, () -> {});

    assertTrue(synchronizedReady.await(2, TimeUnit.SECONDS));
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void closingEngineGameDialogCancelsPendingStart() {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());

    manager.clearEngineGame();

    assertFalse(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void startupCommandErrorFailsPreparingTransactionAndReleasesPhysicalLease() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());

    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    int commandId = commandIdFor(black.commandText(), "clear_cache");
    assertEquals(1, transaction.operationsInFlightForTest());
    black.processCommandResponseLineForTest("?" + commandId + " unsupported startup command");

    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void exactStartupCommandRequiresItsMatchingProtocolId() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());

    black.sendEngineGameStartupCommandForTest("clear_cache", transaction);
    int commandId = commandIdFor(black.commandText(), "clear_cache");
    assertEquals(1, transaction.operationsInFlightForTest());

    black.processCommandResponseLineForTest("=");
    assertEquals(1, transaction.operationsInFlightForTest());
    black.processCommandResponseLineForTest("=" + commandId);

    assertEquals(0, transaction.operationsInFlightForTest());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void strictStartupResponseTimeoutSettlesPhysicalPermitAndQuarantinesLateResponse()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    AtomicInteger responses = new AtomicInteger();
    Runnable response = responses::incrementAndGet;

    black.sendEngineGameStartupCommandWithResponseForTest(
        "kata-set-param analysisWideRootNoise 0.1", transaction, response);
    int commandId =
        commandIdFor(black.commandText(), "kata-set-param analysisWideRootNoise 0.1");
    assertEquals(1, transaction.operationsInFlightForTest());

    black.retireTimedOutNormalCommandForTest(response);

    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, responses.get());
    black.processCommandResponseLineForTest("=" + commandId);
    assertEquals(0, transaction.operationsInFlightForTest());
    assertEquals(0, responses.get());
  }

  @Test
  void queuedStartupResponseTimeoutCancelsBeforeAnyBytesAndReleasesRetirement()
      throws Exception {
    BlockingFirstWriteOutput output = new BlockingFirstWriteOutput();
    black.bindLiveRuntime(output);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    Runnable response = () -> {};
    Thread blocker = new Thread(() -> black.sendCommand("protocol_version"));

    blocker.start();
    assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
    black.sendEngineGameStartupCommandWithResponseForTest("clear_cache", transaction, response);

    black.retireTimedOutNormalCommandForTest(response);
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertFalse(output.text().contains("clear_cache"));

    output.releaseWrite.countDown();
    blocker.join(2_000L);
    assertFalse(blocker.isAlive());
    assertFalse(output.text().contains("clear_cache"));
  }

  @Test
  void freshBootstrapCommandsWriteBeforeLoadedAndUseOneExactPhysicalPermit() throws Exception {
    black.started = false;
    black.isLoaded = false;
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, game);

    black.sendEngineGameStartupCommandForTest("name", transaction);
    int nameId = commandIdFor(black.commandText(), "name");
    assertEquals(1, transaction.operationsInFlightForTest());
    black.processCommandResponseLineForTest("=" + nameId + " KataGo");
    assertEquals(0, transaction.operationsInFlightForTest());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));

    black.started = true;
    black.isLoaded = true;
    AtomicReference<Boolean> accepted = new AtomicReference<>(false);
    assertTrue(EngineManager.transitionEngineGameToDispatched(transaction));
    assertTrue(
        EngineManager.activateEngineGameTransaction(
            transaction,
            black,
            0,
            black.currentEngineIncarnation(),
            white.currentEngineIncarnation()));
    Leelaz.runWithEngineGameStartupCommandContext(
        transaction, () -> accepted.set(black.genmoveForPk("B", transaction)));
    assertTrue(accepted.get());
    assertEquals(
        1,
        transaction.operationsInFlightForTest(),
        "the dedicated genmove carrier must not receive a second startup permit");
  }

  @Test
  void stoppedGameRejectsDeferredNamePostActionBeforeAnyDerivedCommand() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    Lizzie.config.chkLzsaiEngineMem = true;
    Lizzie.config.autoLoadLzsaiEngineMem = true;
    Lizzie.config.txtLzsaiEngineMem = "256";
    black.isLoaded = false;
    black.isCheckingName = true;
    black.blockStartupPostActionWorker();

    black.sendEngineGameStartupCommandForTest("name", transaction);
    int nameId = commandIdFor(black.commandText(), "name");
    black.parseStartupCommandResponseForTest("=" + nameId + " GNU Go");
    assertTrue(black.startupPostWorkerEntered.await(2, TimeUnit.SECONDS));

    manager.clearEngineGame();
    black.releaseStartupPostWorker.countDown();
    black.startupPostWorker.join(2_000L);

    assertFalse(black.startupPostWorker.isAlive());
    assertNull(black.startupPostWorkerFailure.get());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertFalse(black.commandText().contains("lz-setoption"));
    assertFalse(black.isLoaded);
  }

  @ParameterizedTest
  @CsvSource({"false, Leela Zero", "true, Leela Zero", "false, Pachi", "true, Pachi"})
  void retiredStartupFailsParticipantWithoutRegisteringRecovery(boolean remote, String reportedName) throws Exception {
    CloseReleasedWriteOutput remoteOutput = new CloseReleasedWriteOutput();
    remoteOutput.releaseWrite.countDown();
    CloseReleasedTransport transport = new CloseReleasedTransport(remoteOutput);
    if (remote) {
      setRemoteTransport(black, transport);
      black.useRemoteCompute = true;
    }
    try (PipedInputStream stdout = new PipedInputStream();
        PipedOutputStream response = new PipedOutputStream(stdout)) {
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      black.commandOutput = output;
      black.installFreshCommandStreamsForTest(
          stdout, remote ? remoteOutput : output, new ByteArrayInputStream(new byte[0]));
      black.started = true;
      black.isLoaded = false;
      black.isCheckingName = true;
      black.runStartupPostActionsInline = true;
      RecoveryGateEngineManager manager =
          installManager(new RecoveryGateEngineManager(allEngines(), true));
      EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
      Object failedIncarnation = black.currentEngineIncarnation();
      assertTrue(
          EngineManager.recordEngineGameStartupIncarnation(transaction, black, failedIncarnation));
      black.sendEngineGameStartupCommandForTest("name", transaction);
      String writtenCommands = remote ? remoteOutput.toString() : output.toString();
      int nameId = commandIdFor(writtenCommands, "name");
      response.write(("=" + nameId + " " + reportedName + "\n").getBytes(StandardCharsets.UTF_8));
      response.close();
      AtomicReference<Throwable> readerFailure = new AtomicReference<>();
      Thread reader =
          new Thread(
              () -> {
                try {
                  invokeStartupReaderLoop(black);
                } catch (Throwable failure) {
                  readerFailure.set(failure);
                }
              },
              "retired-engine-game-startup-reader");

      reader.start();
      reader.join(2_000L);
      try {
        assertFalse(reader.isAlive(), "unsupported startup must finish without a readiness timeout");
        assertNull(readerFailure.get());
        assertFalse(black.started);
        assertFalse(black.isLoaded);
        assertTrue(black.isDownWithError);
        assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
        assertEquals(0, transaction.operationsInFlightForTest(), "the startup name permit must settle");
        assertNotNull(transaction.terminalFailure());
        assertTrue(
            throwableText(transaction.terminalFailure()).contains(reportedName),
            throwableText(transaction.terminalFailure()));
        if (remote) assertEquals(1, transport.closeCount.get());
        // The participant's pending commands fail with the reason the name check gave, not with a
        // second list of retired engines kept in EngineManager.
        String reason = black.unsupportedEngineReason(failedIncarnation);
        assertNotNull(reason);
        assertTrue(
            throwableText(transaction.terminalFailure()).contains(reason),
            throwableText(transaction.terminalFailure()));
        assertEquals(
            List.of(reason), black.retiredCommandStateDetails.stream().distinct().toList());

        assertEquals(
            EngineManager.EngineGameRecoveryDisposition.HANDLED,
            EngineManager.requestEngineGameParticipantRecovery(
                manager,
                black,
                failedIncarnation,
                EngineManager.EngineGameRecoveryCause.REMOTE_DISCONNECT));
        assertEquals(
            List.of(reason), black.retiredCommandStateDetails.stream().distinct().toList());
        Field deferred = transaction.getClass().getDeclaredField("deferredRecoveries");
        deferred.setAccessible(true);
        assertTrue(
            ((List<?>) deferred.get(transaction)).isEmpty(),
            "neither the reader nor a delayed remote-health callback may register retirement recovery");
        assertEquals(0, black.deferredRecoveryStartCount.get());
        assertFalse((remote ? remoteOutput.toString() : output.toString()).contains("lz-setoption"));
      } finally {
        manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
        manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.READINESS);
        manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION);
        if (manager.pendingUi.get() != null) manager.runPendingUi();
      }
      assertFalse(EngineManager.hasDeferredEngineGameRecoveryGateForTest());
    }
  }

  private static String throwableText(Throwable failure) {
    StringBuilder text = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      text.append(cause.getMessage()).append('\n');
    }
    return text.toString();
  }

  private static void invokeStartupReaderLoop(Leelaz engine) throws Exception {
    Method method = Leelaz.class.getDeclaredMethod("read");
    method.setAccessible(true);
    try {
      method.invoke(engine);
    } catch (InvocationTargetException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof Exception exception) throw exception;
      if (cause instanceof Error error) throw error;
      throw new AssertionError(cause);
    }
  }

  @Test
  void stoppedGameCannotPublishLoadedAfterLastPostCommandWasPhysicallyWritten()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    Lizzie.config.chkLzsaiEngineMem = true;
    Lizzie.config.autoLoadLzsaiEngineMem = true;
    Lizzie.config.txtLzsaiEngineMem = "256";
    black.isLoaded = false;
    black.isCheckingName = true;
    black.blockAfterStartupPostActionCommands();

    black.sendEngineGameStartupCommandForTest("name", transaction);
    int nameId = commandIdFor(black.commandText(), "name");
    black.parseStartupCommandResponseForTest("=" + nameId + " GNU Go");
    assertTrue(black.startupPostCommandsEntered.await(2, TimeUnit.SECONDS));
    assertTrue(black.commandText().contains("lz-setoption"));
    int setOptionId =
        commandIdFor(
            black.commandText(), "lz-setoption name Maximum Memory Use (MiB) value 256");

    manager.clearEngineGame();
    black.releaseStartupPostCommands.countDown();
    black.startupPostWorker.join(2_000L);

    assertFalse(black.startupPostWorker.isAlive());
    assertNull(black.startupPostWorkerFailure.get());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertFalse(black.isLoaded);
    assertEquals(1, transaction.operationsInFlightForTest());

    black.processCommandResponseLineForTest("=" + setOptionId);
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void retiredNameResponseSettlesWithoutEnteringClassifierOrMutatingReusedEndpoint()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.isLoaded = false;
    black.isCheckingName = true;
    black.blockAfterStartupResponseOwnerCapture();
    int previousLeelaVersion = Lizzie.config.leelaversion;
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();

    black.sendEngineGameStartupCommandForTest("name", transaction);
    int nameId = commandIdFor(black.commandText(), "name");
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseStartupCommandResponseForTest("=" + nameId + " KataGo");
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "retired-engine-game-name-response");
    parser.start();
    assertTrue(black.startupResponseOwnerCaptured.await(2, TimeUnit.SECONDS));

    manager.clearEngineGame();
    black.releaseStartupResponseOwner.countDown();
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
    assertTrue(black.isCheckingName);
    assertFalse(black.isKatago);
    assertFalse(black.isLoaded);
    assertEquals(previousLeelaVersion, Lizzie.config.leelaversion);
  }

  @Test
  void analysisOwnerInstalledAtPhysicalWriteSuppressesEarlyOutputUntilActivation()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    assertTrue(EngineManager.transitionEngineGameToDispatched(transaction));
    assertTrue(
        EngineManager.bindEngineGameStartupIncarnation(
            transaction, black, black.currentEngineIncarnation()));
    assertTrue(
        EngineManager.bindEngineGameStartupIncarnation(
            transaction, white, white.currentEngineIncarnation()));
    black.isKatago = true;

    black.sendEngineGameStartupCommandForTest("kata-analyze B 1", transaction);

    assertEquals("EXACT_CURRENT", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(0, black.exactAnalysisActions.get());
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());

    int commandId = commandIdFor(black.commandText(), "kata-analyze B 1");
    black.processCommandResponseLineForTest("=" + commandId);
    assertTrue(
        EngineManager.activateEngineGameTransaction(
            transaction,
            black,
            0,
            black.currentEngineIncarnation(),
            white.currentEngineIncarnation()));

    black.parseAnalysisLineForTest(kataAnalysisInfo());

    assertEquals(1, black.exactAnalysisActions.get());
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @Test
  void rulesEntryDuringEngineGameDoesNotInterruptAutomaticMoves() {
    EngineManager.EngineGameOwnerTransaction transaction = startExactAnalysisGame();
    startExactAnalyze(black, transaction, "B");
    playExactAnalysisMove(black, "D4", 1);
    playExactAnalysisMove(white, "Q16", 2);
    Lizzie.setPrimaryEngine(black);
    String before = black.commandText();

    Lizzie.frame.setRules();

    assertEquals(before, black.commandText());
    playExactAnalysisMove(black, "C3", 3);
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void exactAnalysisParticipantsAlternateFourMovesAndRefreshCurrentOutput() {
    EngineManager.EngineGameOwnerTransaction transaction = startExactAnalysisGame();
    startExactAnalyze(black, transaction, "B");
    Lizzie.config.playSound = true;
    List<BoardHistoryNode> sounded = new CopyOnWriteArrayList<>();
    StoneSoundTestSupport.setStoneSound(sounded::add);

    playExactAnalysisMove(black, "D4", 1);
    playExactAnalysisMove(white, "Q16", 2);
    playExactAnalysisMove(black, "C3", 3);
    playExactAnalysisMove(white, "Q3", 4);

    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertEquals(
        List.of(1, 2, 3, 4), sounded.stream().map(node -> node.getData().moveNumber).toList());
  }

  @Test
  void exactAnalysisDuplicateOutputAndStaleContextDoNotCommitAgain() {
    EngineManager.EngineGameOwnerTransaction transaction = startExactAnalysisGame();
    startExactAnalyze(black, transaction, "B");
    Lizzie.config.playSound = true;
    List<BoardHistoryNode> sounded = new CopyOnWriteArrayList<>();
    StoneSoundTestSupport.setStoneSound(sounded::add);
    EngineManager.EngineGamePrimaryContext firstContext =
        EngineManager.captureEngineGamePrimaryContext(
            black, black.currentEngineIncarnation());
    assertNotNull(firstContext);

    playExactAnalysisMove(black, "D4", 1);
    int refreshAfterCommit = frame.analysisRefreshRequests.get();
    int titleAfterCommit = frame.analysisTitleUpdateRequests.get();

    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo("D4"));
    black.notifyAutoPkForEngineGameTest(true, firstContext);

    assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    assertEquals("D4", lastMoveCoordinate());
    assertEquals(refreshAfterCommit, frame.analysisRefreshRequests.get());
    assertEquals(titleAfterCommit, frame.analysisTitleUpdateRequests.get());
    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertEquals(List.of(Lizzie.board.getHistory().getCurrentHistoryNode()), sounded);
  }

  @Test
  void exactAnalysisPassSoundsOnceAndRetiredOutputStaysSilent() {
    EngineManager.EngineGameOwnerTransaction transaction = startExactAnalysisGame();
    startExactAnalyze(black, transaction, "B");
    Lizzie.config.playSound = true;
    List<BoardHistoryNode> sounded = new CopyOnWriteArrayList<>();
    StoneSoundTestSupport.setStoneSound(sounded::add);
    black.parseAnalysisLineForTest(kataAnalysisInfo("pass"));
    EngineManager.EngineGamePrimaryContext context =
        EngineManager.captureEngineGamePrimaryContext(black, black.currentEngineIncarnation());

    black.notifyAutoPkForEngineGameTest(true, context);
    assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    assertTrue(Lizzie.board.getData().isPassNode());
    assertEquals(List.of(Lizzie.board.getHistory().getCurrentHistoryNode()), sounded);

    black.parseAnalysisLineForTest(kataAnalysisInfo("pass"));
    black.notifyAutoPkForEngineGameTest(true, context);
    assertEquals(1, sounded.size());
    assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void bothEngineGameModesSoundTheCommittedCaptureNode(boolean genmove) throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    board.getHistory().place(1, 0, Stone.BLACK);
    board.getHistory().place(0, 0, Stone.WHITE);
    BoardHistoryNode parent = board.getHistory().getCurrentHistoryNode();
    Lizzie.config.playSound = true;
    List<BoardHistoryNode> sounded = new CopyOnWriteArrayList<>();
    StoneSoundTestSupport.setStoneSound(sounded::add);
    if (genmove) {
      ImmediateUiEngineManager manager = installManager();
      EngineManager.EngineGameOwnerTransaction transaction =
          activeTransaction(manager, EngineGamePlans.harness(0, 1, true), black, 0);
      assertTrue(black.genmoveForPk("B", transaction));
      black.parseEngineGameLineForTest(
          "=" + commandIdFor(black.commandText(), "genmove B") + " A18");
    } else {
      EngineManager.EngineGameOwnerTransaction transaction = startExactAnalysisGame();
      startExactAnalyze(black, transaction, "B");
      playExactAnalysisMove(black, "A18", 3);
    }

    BoardHistoryNode committed = board.getHistory().getCurrentHistoryNode();
    assertEquals(3, committed.getData().moveNumber);
    assertEquals(parent.getData().blackCaptures + 1, committed.getData().blackCaptures);
    assertEquals(List.of(committed), sounded);
  }

  @Test
  void displayPublicationFailureDoesNotSplitPayloadOrFailExactGame() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    black.isKatago = true;
    black.sendEngineGameStartupCommandForTest("kata-analyze B 3", transaction);
    int commandId = commandIdFor(black.commandText(), "kata-analyze B 3");
    black.processCommandResponseLineForTest("=" + commandId);
    black.setBestMovesForEngineGameTest(List.of(move("Q16", 20, 55.0)));
    black.analysisDisplayPublicationFailure =
        new IllegalStateException("controlled display publication failure");

    black.parseAnalysisLineForTest(kataAnalysisInfo());

    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
    assertEquals(1, black.getBestMoves().size());
    assertEquals("D4", black.getBestMoves().get(0).coordinate);
    assertEquals(40, black.getBestMovesPlayouts());
    assertEquals(2.5, black.scoreMean, 0.0001);
    assertEquals(0.75, black.scoreStdev, 0.0001);
  }

  @Test
  void terminalAfterExactOutputRouteCaptureDropsLateMainInfoWithoutOrdinaryFallback()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    black.isKatago = true;
    black.sendEngineGameStartupCommandForTest("kata-analyze B 2", transaction);
    int commandId = commandIdFor(black.commandText(), "kata-analyze B 2");
    black.processCommandResponseLineForTest("=" + commandId);
    black.blockAfterAnalysisOutputRouteCapture();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "retired-analysis-main-info");

    parser.start();
    assertTrue(black.analysisRouteCaptured.await(2, TimeUnit.SECONDS));
    manager.clearEngineGame();
    black.releaseAnalysisRoute.countDown();
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(0, black.exactAnalysisActions.get());
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @Test
  void stdoutColorStatusUsesCapturedOwnerAndRejectsSameBindingSuccessor()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    black.sendEngineGameStartupCommandForTest("lz-analyze 17", transaction);
    int firstCommandId = commandIdFor(black.commandText(), "lz-analyze 17");
    black.processCommandResponseLineForTest("=" + firstCommandId);

    black.parseAnalysisLineForTest("| ST x 17, x x 6.5, x x x x x x");

    assertTrue(black.isColorEngine);
    assertEquals(17, black.stage);
    assertEquals(6.5f, black.komi);

    black.blockAfterAnalysisOutputRouteCapture();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(
                    "| ST x 29, x x 9.5, x x x x x x");
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "stdout-color-status-owner-successor");
    parser.start();
    try {
      assertTrue(black.analysisRouteCaptured.await(2, TimeUnit.SECONDS));
      black.sendEngineGameStartupCommandForTest("lz-analyze 29", transaction);
    } finally {
      black.releaseAnalysisRoute.countDown();
    }
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertEquals(17, black.stage);
    assertEquals(6.5f, black.komi);
    int successorCommandId = commandIdFor(black.commandText(), "lz-analyze 29");
    black.processCommandResponseLineForTest("=" + successorCommandId);
  }

  @Test
  void stderrMalkovichPdaUsesCapturedOwnerAndRejectsSameBindingSuccessor()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    black.isKatago = true;
    black.sendEngineGameStartupCommandForTest("kata-analyze B 18", transaction);
    int firstCommandId = commandIdFor(black.commandText(), "kata-analyze B 18");
    black.processCommandResponseLineForTest("=" + firstCommandId);

    black.parseAnalysisErrorLineForTest("MALKOVICH: (PDA 2.75)");
    assertEquals(2.75, black.pda);

    black.blockAfterAnalysisOutputRouteCapture();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisErrorLineForTest("MALKOVICH: (PDA 9.75)");
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "stderr-malkovich-owner-successor");
    parser.start();
    try {
      assertTrue(black.analysisRouteCaptured.await(2, TimeUnit.SECONDS));
      black.sendEngineGameStartupCommandForTest("kata-analyze W 19", transaction);
    } finally {
      black.releaseAnalysisRoute.countDown();
    }
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertEquals(2.75, black.pda);
    int successorCommandId = commandIdFor(black.commandText(), "kata-analyze W 19");
    black.processCommandResponseLineForTest("=" + successorCommandId);
  }

  @Test
  void analysisInfoClearAfterAdmissionSnapshotDropsIngressInfo() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 20");
    black.processCommandResponseLineForTest("=");
    black.setBestMovesForEngineGameTest(List.of(move("Q16", 20, 55.0)));
    black.blockAfterAnalysisInfoAdmissionSnapshotCapture();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "analysis-info-epoch-clear-race");
    parser.start();
    try {
      assertTrue(black.analysisInfoSnapshotCaptured.await(2, TimeUnit.SECONDS));
      black.clearBestMoves();
    } finally {
      black.releaseAnalysisInfoSnapshot.countDown();
    }
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());
    assertEquals(0, black.ordinaryAnalysisActions.get());
  }

  @Test
  void sameBindingExactSuccessorCancelsOldDeferredPrimaryPublication() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), white, 1);
    assertSame(white, Lizzie.leelaz);
    black.isKatago = true;
    black.sendEngineGameStartupCommandForTest("kata-analyze B 21", transaction);
    int firstCommandId = commandIdFor(black.commandText(), "kata-analyze B 21");
    black.processCommandResponseLineForTest("=" + firstCommandId);
    black.blockBeforeAnalysisPrimaryPublication();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "exact-analysis-deferred-primary-owner-race");
    parser.start();
    assertTrue(black.analysisPrimaryPublicationEntered.await(2, TimeUnit.SECONDS));

    black.sendEngineGameStartupCommandForTest("kata-analyze W 22", transaction);
    int successorCommandId = commandIdFor(black.commandText(), "kata-analyze W 22");
    black.releaseAnalysisPrimaryPublication.countDown();
    parser.join(2_000L);
    black.processCommandResponseLineForTest("=" + successorCommandId);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertSame(white, Lizzie.leelaz);
    assertEquals("EXACT_CURRENT", black.analysisOutputRouteForTest());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void engineGameAdmissionWinsBetweenOrdinaryRouteAndActionWithoutAutoplayLeak()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 3");
    black.processCommandResponseLineForTest("=");
    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
    black.blockBeforeOrdinaryAnalysisOutputAdmission();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "ordinary-analysis-engine-game-admission-race");

    parser.start();
    assertTrue(black.ordinaryAnalysisAdmissionEntered.await(2, TimeUnit.SECONDS));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.releaseOrdinaryAnalysisAdmission.countDown();
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @Test
  void sameBindingOrdinarySuccessorCancelsOldOwnerPostAction() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 31");
    black.processCommandResponseLineForTest("=");
    black.blockBeforeOrdinaryAnalysisOutputAdmission();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "ordinary-analysis-same-binding-owner-race");
    parser.start();
    assertTrue(black.ordinaryAnalysisAdmissionEntered.await(2, TimeUnit.SECONDS));

    black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 32");
    black.releaseOrdinaryAnalysisAdmission.countDown();
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
  }

  @Test
  void ordinaryInfoTargetChangeAfterCommitPreventsAutoPlay() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 34");
    black.processCommandResponseLineForTest("=");
    black.blockBeforeOrdinaryAnalysisOutputAdmission();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "ordinary-analysis-display-target-race");

    parser.start();
    assertTrue(black.ordinaryAnalysisAdmissionEntered.await(2, TimeUnit.SECONDS));
    frame.displayNodeOverride =
        new BoardHistoryNode(BoardData.empty(Board.boardWidth, Board.boardHeight));
    black.releaseOrdinaryAnalysisAdmission.countDown();
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void consolePdaBatchPreservesOrderOnPrimaryAndMirror(boolean dynamic) {
    installManager();
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = white;

    assertTrue(black.sendConsolePda(0.25, dynamic));

    for (String commands : List.of(black.commandText(), white.commandText())) {
      if (dynamic) {
        assertTrue(commands.contains("pda 0"), commands);
        assertTrue(commands.contains("dympdacap 0.25"), commands);
        assertTrue(commandLineIndex(commands, "pda 0")
            < commandLineIndex(commands, "dympdacap 0.25"), commands);
      } else {
        assertTrue(commands.contains("pda 0.25"), commands);
        assertFalse(commands.contains("dympdacap"), commands);
      }
    }
  }

  @Test
  void rejectedConsolePdaBatchCannotResetSecondaryLater() {
    installManager();
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = white;
    try (Leelaz.ExclusiveGtpLifecycleReservation reservation =
        black.beginExclusiveGtpLifecycleReservation()) {
      assertNotNull(reservation);
      assertFalse(black.sendConsolePda(0.25, true));
      assertFalse(black.commandText().contains("pda"), black.commandText());
      assertFalse(white.commandText().contains("pda"), white.commandText());
    }
    white.sendCommandNoLeelaz2("protocol_version");
    assertFalse(white.commandText().contains("pda"), white.commandText());
    assertTrue(white.commandText().contains("protocol_version"), white.commandText());
  }

  @Test
  void nonFiniteConsolePdaCannotEnqueueEitherCommand() {
    installManager();
    String before = black.commandText();
    assertFalse(black.sendConsolePda(Double.NaN, false));
    assertFalse(black.sendConsolePda(Double.POSITIVE_INFINITY, true));
    assertEquals(before, black.commandText());
  }

  @Test
  void boardClearKomiPairReleasesEndpointBeforeAnalysisAdmissionDrain() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 35");
    black.processCommandResponseLineForTest("=");
    black.blockInsideOrdinaryAnalysisOutputAction(
        () -> black.sendCommand("protocol_version"));
    black.trackStatefulOrdinaryPairAdmission();
    AtomicBoolean forwardAccepted = new AtomicBoolean();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    AtomicReference<Throwable> forwardFailure = new AtomicReference<>();
    CountDownLatch parserCompleted = new CountDownLatch(1);
    CountDownLatch forwardCompleted = new CountDownLatch(1);
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              } finally {
                parserCompleted.countDown();
              }
            },
            "ordinary-analysis-action-before-board-clear-pair");
    Thread forward =
        new Thread(
            () -> {
              try {
                forwardAccepted.set(
                    black.forwardBoardClearWithKomi("komi 7.5", 7.5, false));
              } catch (Throwable failure) {
                forwardFailure.set(failure);
              } finally {
                forwardCompleted.countDown();
              }
            },
            "board-clear-pair-after-analysis-admission");

    parser.start();
    try {
      assertTrue(black.ordinaryAnalysisActionEntered.await(2, TimeUnit.SECONDS));
      forward.start();
      assertTrue(black.statefulOrdinaryPairAdmitted.await(2, TimeUnit.SECONDS));
      black.releaseOrdinaryAnalysisAction.countDown();
      assertTrue(parserCompleted.await(2, TimeUnit.SECONDS));
      assertTrue(forwardCompleted.await(2, TimeUnit.SECONDS));
    } finally {
      black.releaseOrdinaryAnalysisAction.countDown();
    }
    parser.join(2_000L);
    forward.join(2_000L);

    assertFalse(parser.isAlive());
    assertFalse(forward.isAlive());
    assertNull(parserFailure.get());
    assertNull(forwardFailure.get());
    assertTrue(forwardAccepted.get());
    String commands = black.commandText();
    assertTrue(commands.indexOf("clear_board") < commands.indexOf("komi 7.5"), commands);
  }

  @Test
  void boardClearKomiPairCannotReorderPrimaryAndMirrorWithConcurrentKomi() throws Exception {
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = white;
    black.blockAfterStatefulOrdinaryPairAdmission();
    AtomicBoolean pairAccepted = new AtomicBoolean();
    AtomicReference<Throwable> pairFailure = new AtomicReference<>();
    AtomicReference<Throwable> komiFailure = new AtomicReference<>();
    CountDownLatch concurrentKomiStarted = new CountDownLatch(1);
    CountDownLatch concurrentKomiCompleted = new CountDownLatch(1);
    Thread pair =
        new Thread(
            () -> {
              try {
                pairAccepted.set(
                    black.forwardBoardClearWithKomi("komi 6.5", 6.5, false));
              } catch (Throwable failure) {
                pairFailure.set(failure);
              }
            },
            "ordered-board-clear-komi-pair");
    Thread concurrentKomi =
        new Thread(
            () -> {
              concurrentKomiStarted.countDown();
              try {
                black.komi(7.5);
              } catch (Throwable failure) {
                komiFailure.set(failure);
              } finally {
                concurrentKomiCompleted.countDown();
              }
            },
            "ordered-concurrent-komi");

    pair.start();
    try {
      assertTrue(black.statefulOrdinaryPairAdmitted.await(2, TimeUnit.SECONDS));
      concurrentKomi.start();
      assertTrue(concurrentKomiStarted.await(2, TimeUnit.SECONDS));
      assertTrue(
          concurrentKomiCompleted.await(2, TimeUnit.SECONDS),
          "dual-endpoint admission must not hold a caller lock while transport is deferred");
    } finally {
      black.releaseStatefulOrdinaryPairAdmission.countDown();
    }
    pair.join(2_000L);
    concurrentKomi.join(2_000L);

    assertFalse(pair.isAlive());
    assertFalse(concurrentKomi.isAlive());
    assertNull(pairFailure.get());
    assertNull(komiFailure.get());
    assertTrue(pairAccepted.get());
    assertEquals(7.5f, black.komi);
    String primaryCommands = black.commandText();
    String secondaryCommands = white.commandText();
    assertTrue(
        commandLineIndex(primaryCommands, "clear_board")
            < commandLineIndex(primaryCommands, "komi 6.5"));
    assertTrue(
        commandLineIndex(primaryCommands, "komi 6.5")
            < commandLineIndex(primaryCommands, "komi 7.5"));
    assertTrue(
        commandLineIndex(secondaryCommands, "clear_board")
            < commandLineIndex(secondaryCommands, "komi 6.5"));
    assertTrue(
        commandLineIndex(secondaryCommands, "komi 6.5")
            < commandLineIndex(secondaryCommands, "komi 7.5"));
  }

  @Test
  void boardClearKomiPairCannotReorderWithConcurrentMirroredPlay() throws Exception {
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = white;
    black.blockAfterStatefulOrdinaryPairAdmission();
    AtomicBoolean pairAccepted = new AtomicBoolean();
    AtomicReference<Throwable> pairFailure = new AtomicReference<>();
    AtomicReference<Throwable> playFailure = new AtomicReference<>();
    CountDownLatch playCompleted = new CountDownLatch(1);
    Thread pair =
        new Thread(
            () -> {
              try {
                pairAccepted.set(
                    black.forwardBoardClearWithKomi("komi 6.5", 6.5, false));
              } catch (Throwable failure) {
                pairFailure.set(failure);
              }
            },
            "board-clear-komi-before-mirrored-play");
    Thread play =
        new Thread(
            () -> {
              try {
                black.playMoveNoPonder(Stone.BLACK, "Q16");
              } catch (Throwable failure) {
                playFailure.set(failure);
              } finally {
                playCompleted.countDown();
              }
            },
            "mirrored-play-after-board-clear-komi");

    pair.start();
    try {
      assertTrue(black.statefulOrdinaryPairAdmitted.await(2, TimeUnit.SECONDS));
      play.start();
      assertTrue(playCompleted.await(2, TimeUnit.SECONDS));
    } finally {
      black.releaseStatefulOrdinaryPairAdmission.countDown();
    }
    pair.join(2_000L);
    play.join(2_000L);

    assertFalse(pair.isAlive());
    assertFalse(play.isAlive());
    assertNull(pairFailure.get());
    assertNull(playFailure.get());
    assertTrue(pairAccepted.get());
    for (String commands : List.of(black.commandText(), white.commandText())) {
      assertTrue(
          commandLineIndex(commands, "clear_board")
              < commandLineIndex(commands, "komi 6.5"));
      assertTrue(
          commandLineIndex(commands, "komi 6.5")
              < commandLineIndex(commands, "play B Q16"));
    }
  }

  @Test
  void delayedOlderKomiPublicationCannotOverwriteNewerAdmission() throws Exception {
    black.blockAfterNextCurrentStatefulAdmissionCheck();
    AtomicReference<Throwable> olderFailure = new AtomicReference<>();
    AtomicReference<Throwable> newerFailure = new AtomicReference<>();
    Thread older =
        new Thread(
            () -> {
              try {
                black.komi(6.5);
              } catch (Throwable failure) {
                olderFailure.set(failure);
              }
            },
            "delayed-older-komi-publication");
    Thread newer =
        new Thread(
            () -> {
              try {
                black.komi(7.5);
              } catch (Throwable failure) {
                newerFailure.set(failure);
              }
            },
            "newer-komi-publication");

    older.start();
    try {
      assertTrue(black.statefulOrdinaryPublicationChecked.await(2, TimeUnit.SECONDS));
      newer.start();
      awaitThreadState(newer, Thread.State.BLOCKED);
      assertTrue(newer.isAlive());
    } finally {
      black.releaseStatefulOrdinaryPublication.countDown();
    }
    older.join(2_000L);
    newer.join(2_000L);

    assertFalse(older.isAlive());
    assertFalse(newer.isAlive());
    assertNull(olderFailure.get());
    assertNull(newerFailure.get());
    assertEquals(7.5f, black.komi);
    assertEquals(7.5, Lizzie.board.getHistory().getGameInfo().getKomi());
  }

  @Test
  void failedPrimaryMirroredPlayCannotReplayLaterOnSecondary() {
    installManager();
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = white;
    black.requestCurrentReaderShutdownForTest();

    assertThrows(
        IllegalStateException.class,
        () -> black.playMoveNoPonder(Stone.BLACK, "Q16"));

    white.sendCommandNoLeelaz2("protocol_version");
    assertFalse(white.commandText().contains("play B Q16"), white.commandText());
    assertTrue(white.commandText().contains("protocol_version"), white.commandText());
  }

  @Test
  void failedPrimaryStateBatchCannotReplayLaterOnSecondary() {
    installManager();
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = white;
    black.requestCurrentReaderShutdownForTest();

    assertThrows(
        IllegalStateException.class,
        () -> black.forwardBoardClearWithKomi("komi 7.5", 7.5, false));

    white.sendCommandNoLeelaz2("protocol_version");
    String secondaryCommands = white.commandText();
    assertFalse(secondaryCommands.contains("clear_board"), secondaryCommands);
    assertFalse(secondaryCommands.contains("komi 7.5"), secondaryCommands);
    assertTrue(secondaryCommands.contains("protocol_version"), secondaryCommands);
  }

  @Test
  void failedSecondPrimaryStateCommandCancelsEntireSecondaryBatch() {
    ShutdownAfterFirstFlushOutput primaryOutput = new ShutdownAfterFirstFlushOutput();
    black.bindLiveRuntime(primaryOutput);
    primaryOutput.arm(black);
    installManager();
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = white;

    assertThrows(
        IllegalStateException.class,
        () -> black.forwardBoardClearWithKomi("komi 7.5", 7.5, false));

    white.sendCommandNoLeelaz2("protocol_version");
    String secondaryCommands = white.commandText();
    assertTrue(primaryOutput.text().contains("clear_board"), primaryOutput.text());
    assertFalse(primaryOutput.text().contains("komi 7.5"), primaryOutput.text());
    assertFalse(secondaryCommands.contains("clear_board"), secondaryCommands);
    assertFalse(secondaryCommands.contains("komi 7.5"), secondaryCommands);
    assertTrue(secondaryCommands.contains("protocol_version"), secondaryCommands);
  }

  @Test
  void commandStateResetCancelsQueuedMirrorBeforeLaterSecondaryDrain() throws Exception {
    black.requireResponseBeforeSend = true;
    white.requireResponseBeforeSend = true;
    black.sendCommandWithResponseForTest("name", () -> {});
    white.sendCommandWithResponseForTest("name", () -> {});
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = white;

    black.playMoveNoPonder(Stone.BLACK, "Q16");
    assertFalse(black.commandText().contains("play B Q16"), black.commandText());
    assertFalse(white.commandText().contains("play B Q16"), white.commandText());

    black.resetGtpCommandStateForTest("controlled paired-command reset");
    white.processCommandResponseLineForTest("= white");
    white.sendCommandNoLeelaz2("protocol_version");

    String secondaryCommands = white.commandText();
    assertFalse(secondaryCommands.contains("play B Q16"), secondaryCommands);
    assertTrue(secondaryCommands.contains("protocol_version"), secondaryCommands);
  }

  @Test
  void currentAnalysisOwnerSurvivesUnansweredOrdinaryCommandButNotPhysicalStateSuccessor()
      throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 34");
    black.sendCommandWithResponseForTest("name", () -> {});

    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());
    assertEquals("D4", black.getBestMoves().get(0).coordinate);

    black.playMoveNoPonder(Stone.BLACK, "Q16");

    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());
  }

  @Test
  void stateCommandTailInfoCannotAdoptSuccessorPayloadEpoch() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 35");
    black.processCommandResponseLineForTest("=");
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());

    black.playMoveNoPonder(Stone.BLACK, "Q16");
    int playCommandId = commandIdFor(black.commandText(), "play B Q16");
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());

    black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 36");
    assertFalse(black.commandText().contains("kata-analyze W 36"), black.commandText());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());

    black.processCommandResponseLineForTest("=" + playCommandId);

    assertTrue(
        commandLineIndex(black.commandText(), "play B Q16")
            < commandLineIndex(black.commandText(), "kata-analyze W 36"));
    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());
    assertEquals("D4", black.getBestMoves().get(0).coordinate);
    assertEquals(40, black.getBestMovesPlayouts());
  }

  @Test
  void stateCommandRetiresAnalysisBeforeItsFirstPhysicalByteIsObservable() throws Exception {
    ImmediateAnalysisTailOutput output = new ImmediateAnalysisTailOutput();
    black.bindLiveRuntime(output);
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 35");
    black.processCommandResponseLineForTest("=");
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());
    assertEquals(1, black.ordinaryAnalysisActions.get());

    output.arm(black, kataAnalysisInfo());
    black.playMoveNoPonder(Stone.BLACK, "Q16");

    assertEquals(1, output.tails.get());
    assertNull(output.tailFailure.get());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());
    assertEquals(
        1,
        black.ordinaryAnalysisActions.get(),
        "tail info observed from the first state-command byte must already be retired");
  }

  @Test
  void shutdownRequestedBindingRejectsTransactionlessStateBeforePayloadOrBytes()
      throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 35");
    black.processCommandResponseLineForTest("=");
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());
    assertEquals(40, black.getBestMovesPlayouts());
    String commandsBeforeShutdown = black.commandText();

    black.requestCurrentReaderShutdownForTest();

    assertThrows(
        IllegalStateException.class,
        () -> black.playMoveNoPonder(Stone.BLACK, "Q16"));
    assertEquals(commandsBeforeShutdown, black.commandText());
    assertEquals(1, black.getBestMoves().size());
    assertEquals("D4", black.getBestMoves().get(0).coordinate);
    assertEquals(40, black.getBestMovesPlayouts());
  }

  @Test
  void queuedSuccessorAnalysisSurvivesStateCommandReturn() throws Exception {
    ImmediateQueuedAnalysisOutput output = new ImmediateQueuedAnalysisOutput();
    black.bindLiveRuntime(output);
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 35");
    black.processCommandResponseLineForTest("=");
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());

    output.arm(black, "kata-analyze W 36");
    black.playMoveNoPonder(Stone.BLACK, "Q16");
    int playCommandId = commandIdFor(black.commandText(), "play B Q16");

    assertEquals(1, output.enqueues.get());
    assertNull(output.enqueueFailure.get());
    assertFalse(black.commandText().contains("kata-analyze W 36"), black.commandText());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertTrue(black.getBestMoves().isEmpty());

    black.processCommandResponseLineForTest("=" + playCommandId);

    assertTrue(
        commandLineIndex(black.commandText(), "play B Q16")
            < commandLineIndex(black.commandText(), "kata-analyze W 36"));
    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());
    assertEquals(40, black.getBestMovesPlayouts());
  }

  @Test
  void failedStateCommandPoisonsDependentAnalysisUntilFreshStateRebuild() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 35");
    black.processCommandResponseLineForTest("=");
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());

    black.playMoveNoPonder(Stone.BLACK, "Q16");
    int playCommandId = commandIdFor(black.commandText(), "play B Q16");
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 36");

    assertFalse(black.commandText().contains("kata-analyze W 36"), black.commandText());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());

    black.processCommandResponseLineForTest("?" + playCommandId + " illegal move");

    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());

    // Neither a late acknowledgement nor an unrelated command can revive the poisoned position
    // lineage or publish its dependent analysis.
    black.processCommandResponseLineForTest("=" + playCommandId);
    black.sendCommandNoLeelaz2("name");
    black.processCommandResponseLineForTest("=");
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertFalse(black.commandText().contains("kata-analyze W 36"), black.commandText());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());

    // A full state replacement deliberately starts a clean lineage, but its successor still
    // waits for the replacement acknowledgement before it can stream.
    black.sendCommandNoLeelaz2("clear_board");
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 37");
    assertFalse(black.commandText().contains("kata-analyze B 37"), black.commandText());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());

    black.processCommandResponseLineForTest("=" + commandIdFor(black.commandText(), "clear_board"));

    assertFalse(black.commandText().contains("kata-analyze W 36"), black.commandText());
    assertTrue(
        commandLineIndex(black.commandText(), "clear_board")
            < commandLineIndex(black.commandText(), "kata-analyze B 37"));
    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());
    assertEquals(40, black.getBestMovesPlayouts());
  }

  @Test
  void timedOutStateCommandPoisonsAndClearsDependentAnalysis() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 38");
    black.processCommandResponseLineForTest("=");
    Runnable playResponse = () -> {};

    black.sendCommandWithResponseForTest("play B Q16", playResponse);
    int playCommandId = commandIdFor(black.commandText(), "play B Q16");
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 39");
    assertFalse(black.commandText().contains("kata-analyze W 39"), black.commandText());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());

    black.retireTimedOutNormalCommandForTest(playResponse);

    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());
    assertFalse(black.commandText().contains("kata-analyze W 39"), black.commandText());

    black.processCommandResponseLineForTest("=" + playCommandId);

    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());
    assertFalse(black.commandText().contains("kata-analyze W 39"), black.commandText());
  }

  @Test
  void suppressedStateTimeoutPoisonsWithoutRetrySpin() throws Exception {
    installManager();
    black.isKatago = true;
    Runnable playResponse = () -> {};
    black.sendCommandWithResponseForTest("play B Q16", playResponse);
    int playCommandId = commandIdFor(black.commandText(), "play B Q16");
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 40");
    assertFalse(black.commandText().contains("kata-analyze W 40"), black.commandText());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertTrue(black.getBestMoves().isEmpty());
    black.suppressGlobalEnginePresentationForTest();
    assertTrue(black.suppressesGlobalEnginePresentation(black.analysisReaderBindingForTest()));
    AtomicReference<Throwable> timeoutFailure = new AtomicReference<>();
    Thread timeout =
        new Thread(
            () -> {
              try {
                black.retireTimedOutNormalCommandForTest(playResponse);
              } catch (Throwable failure) {
                timeoutFailure.set(failure);
              }
            },
            "suppressed-state-timeout");
    timeout.setDaemon(true);

    timeout.start();
    timeout.join(2_000L);

    assertFalse(timeout.isAlive(), "suppressed state failure must not spin on hidden ownership");
    assertNull(timeoutFailure.get());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());
    assertFalse(black.commandText().contains("kata-analyze W 40"), black.commandText());

    black.processCommandResponseLineForTest("=" + playCommandId);

    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());
    assertFalse(black.commandText().contains("kata-analyze W 40"), black.commandText());
  }

  @Test
  void clearCallerCannotEraseSuccessorPublishedBeforeItsReturn() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 35");
    black.processCommandResponseLineForTest("=");
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());
    black.afterClearStateCommand =
        () -> {
          assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
          assertTrue(black.getBestMoves().isEmpty());
          assertFalse(black.commandText().contains("kata-analyze W 36"), black.commandText());
          black.processCommandResponseLineForTest(
              "=" + commandIdFor(black.commandText(), "clear_board"));
          black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 36");
          black.parseAnalysisLineForTest(kataAnalysisInfo());
        };

    black.clear();

    assertTrue(
        commandLineIndex(black.commandText(), "clear_board")
            < commandLineIndex(black.commandText(), "kata-analyze W 36"));
    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
    assertEquals(1, black.getBestMoves().size());
    assertEquals("D4", black.getBestMoves().get(0).coordinate);
    assertEquals(40, black.getBestMovesPlayouts());
  }

  @Test
  void exactRestorePositionCommandsRetirePriorAnalysisOwner() throws Exception {
    installManager();
    black.isKatago = true;
    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 37");
    black.processCommandResponseLineForTest("=");
    black.parseAnalysisLineForTest(kataAnalysisInfo());

    black.sendCommandNoLeelaz2("set_position");
    int setPositionCommandId = commandIdFor(black.commandText(), "set_position");
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());

    black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 38");
    assertFalse(black.commandText().contains("kata-analyze W 38"), black.commandText());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());

    black.processCommandResponseLineForTest("=" + setPositionCommandId);

    assertTrue(
        commandLineIndex(black.commandText(), "set_position")
            < commandLineIndex(black.commandText(), "kata-analyze W 38"));
    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(1, black.getBestMoves().size());

    black.sendCommandNoLeelaz2("rectangular_boardsize 13 19");
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    assertTrue(black.getBestMoves().isEmpty());
    black.processCommandResponseLineForTest("=");
  }

  @Test
  void ordinaryGenmoveAnalyzePublishesOwnerAndAcceptsInfoOnFreshBinding()
      throws Exception {
    installManager();
    black.isKatago = true;

    black.sendOrdinaryAnalysisCommandForTest("kata-genmove_analyze B 33");

    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
    black.parseAnalysisLineForTest(kataAnalysisInfo());
    assertEquals(0, black.exactAnalysisActions.get());
    assertEquals(1, black.ordinaryAnalysisActions.get());
    black.processCommandResponseLineForTest("=");
  }

  @Test
  void retirementAndRecoverySuppressionBlockOrdinaryOwnershipUntilPhysicalReplacement()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    black.isKatago = true;
    black.sendEngineGameStartupCommandForTest("kata-analyze B 4", transaction);
    int exactCommandId = commandIdFor(black.commandText(), "kata-analyze B 4");

    manager.clearEngineGame();

    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals(1, transaction.operationsInFlightForTest());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    String beforeRejectedOrdinary = black.commandText();
    assertThrows(
        IllegalStateException.class,
        () -> black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 4"));
    assertEquals(beforeRejectedOrdinary, black.commandText());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());

    black.processCommandResponseLineForTest("=" + exactCommandId);
    awaitOperationsReleased(transaction);
    black.suppressGlobalEnginePresentationForTest();
    assertTrue(black.suppressesGlobalEnginePresentation(black.analysisReaderBindingForTest()));
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());

    black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 5");
    black.processCommandResponseLineForTest("=");

    assertFalse(
        black.suppressesGlobalEnginePresentation(black.analysisReaderBindingForTest()),
        black.commandText());
    assertEquals("ORDINARY_CURRENT", black.analysisOutputRouteForTest());
  }

  @Test
  void shutdownRequestRejectsRecoveryBindingBeforeEndpointStateFlip() throws Exception {
    installManager();
    Object recoveryToken = new Object();
    Object binding = black.authorizeAnalysisOutputRecoveryForCurrentBinding(recoveryToken);
    assertNotNull(binding);
    AtomicBoolean settlementRan = new AtomicBoolean();

    black.requestCurrentReaderShutdownForTest();

    assertTrue(black.isStarted());
    assertTrue(black.isLoaded());
    assertNull(black.authorizeAnalysisOutputRecoveryForCurrentBinding(recoveryToken));
    assertFalse(
        black.tryRunIfCurrentLiveRecoveryBinding(
            binding, recoveryToken, () -> settlementRan.set(true)));
    assertFalse(
        black.completeAnalysisOutputRecovery(
            binding,
            recoveryToken,
            false,
            () -> {
              settlementRan.set(true);
              return true;
            }));
    assertFalse(settlementRan.get());
    assertSame(recoveryToken, black.analysisOutputRecoveryTokenForTest());
  }

  @Test
  void exactRecoveryAuthorizationNeverContaminatesReplacementBinding() {
    installManager();
    Object staleBinding = black.analysisReaderBindingForTest();
    black.bindLiveRuntime();
    Object replacementBinding = black.analysisReaderBindingForTest();
    Object recoveryToken = new Object();

    assertNotSame(staleBinding, replacementBinding);
    assertNull(
        black.authorizeAnalysisOutputRecoveryForExactBinding(
            staleBinding, recoveryToken));
    assertSame(replacementBinding, black.analysisReaderBindingForTest());
    assertNull(black.analysisOutputRecoveryTokenForTest());
  }

  @Test
  void recoverySuppressionHandshakeCoversBindingPublicationRace() throws Exception {
    installManager();
    black.blockBeforeReaderBindingPublication();
    AtomicReference<Throwable> rebindFailure = new AtomicReference<>();
    Thread rebind =
        new Thread(
            () -> {
              try {
                black.bindLiveRuntime();
              } catch (Throwable failure) {
                rebindFailure.set(failure);
              }
            },
            "analysis-recovery-binding-publication-race");

    rebind.start();
    try {
      assertTrue(black.readerBindingPublicationEntered.await(2, TimeUnit.SECONDS));
      black.suppressGlobalEnginePresentationUntilPhysicalAnalysisOwnership();
    } finally {
      black.releaseReaderBindingPublication.countDown();
    }
    rebind.join(2_000L);

    assertFalse(rebind.isAlive());
    assertNull(rebindFailure.get());
    Object publishedBinding = black.analysisReaderBindingForTest();
    assertTrue(black.suppressesGlobalEnginePresentation(publishedBinding));
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
  }

  @Test
  void sameBindingBatchSuccessorReplacesRetiredExactOwnerOnlyAtPhysicalWrite()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction first = activeTransaction(manager, gameInfo(), black, 0);
    black.isKatago = true;
    black.sendEngineGameStartupCommandForTest("kata-analyze B 6", first);
    int firstCommandId = commandIdFor(black.commandText(), "kata-analyze B 6");
    black.processCommandResponseLineForTest("=" + firstCommandId);
    manager.clearEngineGame();
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());

    EngineManager.EngineGameOwnerTransaction successor =
        activeTransaction(manager, gameInfo(), black, 0);
    assertEquals(
        "EXACT_RETIRED",
        black.analysisOutputRouteForTest(),
        "admission alone must not repoint the unnumbered stream");

    black.sendEngineGameStartupCommandForTest("kata-analyze W 6", successor);
    int successorCommandId = commandIdFor(black.commandText(), "kata-analyze W 6");
    black.processCommandResponseLineForTest("=" + successorCommandId);

    assertEquals("EXACT_CURRENT", black.analysisOutputRouteForTest());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(successor));
  }

  @Test
  void delegatedBytesFollowedByFlushFailureQuarantineOwnerAndInvalidateOutput() {
    FlushFailingOutput output = new FlushFailingOutput();
    black.bindLiveRuntime(output);
    black.isKatago = true;

    black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 61");

    assertTrue(output.text().contains("kata-analyze B 61"));
    Object binding = black.analysisReaderBindingForTest();
    assertTrue(black.suppressesGlobalEnginePresentation(binding));
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
    String bytesAfterFailure = output.text();

    black.sendOrdinaryAnalysisCommandForTest("kata-analyze W 62");

    assertEquals(bytesAfterFailure, output.text(), "the polluted stream must stay invalidated");
    assertTrue(black.suppressesGlobalEnginePresentation(binding));
  }

  @Test
  void transactionlessOwnerAdmissionSpansPhysicalWriteAndFlush() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    BlockingFirstWriteOutput output = new BlockingFirstWriteOutput();
    black.bindLiveRuntime(output);
    black.isKatago = true;
    AtomicReference<Throwable> writerFailure = new AtomicReference<>();
    AtomicReference<EngineManager.EngineGameOwnerTransaction> admitted = new AtomicReference<>();
    CountDownLatch admissionStarted = new CountDownLatch(1);
    CountDownLatch admissionFinished = new CountDownLatch(1);
    Thread writer =
        new Thread(
            () -> {
              try {
                black.sendOrdinaryAnalysisCommandForTest("kata-analyze B 63");
              } catch (Throwable failure) {
                writerFailure.set(failure);
              }
            },
            "transactionless-analysis-physical-owner");
    writer.start();
    assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
    Thread admission =
        new Thread(
            () -> {
              admissionStarted.countDown();
              admitted.set(
                  EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));
              admissionFinished.countDown();
            },
            "engine-game-admission-behind-analysis-write");
    admission.start();

    try {
      assertTrue(admissionStarted.await(2, TimeUnit.SECONDS));
      awaitThreadState(admission, Thread.State.WAITING, Thread.State.BLOCKED);
      assertEquals(
          1L,
          admissionFinished.getCount(),
          "game admission must not cross owner installation before flush");
    } finally {
      output.releaseWrite.countDown();
    }
    writer.join(2_000L);
    admission.join(2_000L);

    assertFalse(writer.isAlive());
    assertFalse(admission.isAlive());
    assertNull(writerFailure.get());
    assertNotNull(admitted.get());
    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void exactAnalysisDropsPrematureInfoUntilPhysicalWriteAndFlushComplete(boolean delayedParser)
      throws Exception {
    BlockingFirstWriteOutput output = new BlockingFirstWriteOutput();
    black.bindLiveRuntime(output);
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction =
        activeTransaction(manager, gameInfo(), black, 0);
    black.isKatago = true;
    black.setBestMovesForEngineGameTest(List.of(move("Q16", 20, 55.0)));
    AtomicReference<Throwable> writerFailure = new AtomicReference<>();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    CountDownLatch parserFinished = new CountDownLatch(1);
    Thread writer =
        new Thread(
            () -> {
              try {
                black.sendEngineGameStartupCommandForTest("kata-analyze B 64", transaction);
              } catch (Throwable failure) {
                writerFailure.set(failure);
              }
            },
            "exact-analysis-physical-owner");
    writer.start();
    assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
    if (delayedParser) black.blockAfterAnalysisOutputRouteCapture();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              } finally {
                parserFinished.countDown();
              }
            },
            "exact-analysis-parser-behind-physical-owner");
    parser.start();

    try {
      if (delayedParser) {
        assertTrue(black.analysisRouteCaptured.await(2, TimeUnit.SECONDS));
        output.releaseWrite.countDown();
        writer.join(2000L);
        assertFalse(writer.isAlive());
        black.releaseAnalysisRoute.countDown();
      }
      assertTrue(
          parserFinished.await(2, TimeUnit.SECONDS),
          "premature info must be dropped without blocking terminal cancellation");
      assertEquals(0, black.exactAnalysisActions.get());
      assertTrue(black.getBestMoves().isEmpty(),
          "the premature line must not populate the new payload");
    } finally {
      output.releaseWrite.countDown();
      if (delayedParser) black.releaseAnalysisRoute.countDown();
    }
    writer.join(2_000L);
    parser.join(2_000L);

    assertFalse(writer.isAlive());
    assertFalse(parser.isAlive());
    assertNull(writerFailure.get());
    assertNull(parserFailure.get());
    assertEquals(0, black.exactAnalysisActions.get());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());

    black.parseAnalysisLineForTest(kataAnalysisInfo());

    assertEquals(1, black.exactAnalysisActions.get());
    assertEquals("D4", black.getBestMoves().get(0).coordinate);
    int commandId = commandIdFor(black.commandText(), "kata-analyze B 64");
    black.processCommandResponseLineForTest("=" + commandId);
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
  }

  @Test
  void zenRetiredOutputsNeverFallThroughToOrdinaryAutoplay() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction zen = activeTransaction(manager, gameInfo(), black, 0);
    black.isZen = true;
    black.sendEngineGameStartupCommandForTest("lz-analyze 7", zen);
    int zenCommandId = commandIdFor(black.commandText(), "lz-analyze 7");
    black.processCommandResponseLineForTest("=" + zenCommandId);
    manager.clearEngineGame();
    LizzieFrame.toolbar.isAutoPlay = true;

    black.parseAnalysisErrorLineForTest("I pass");

    assertEquals(0, black.exactAnalysisActions.get());
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @Test
  void engineGameAdmissionBetweenOrdinaryZenRouteAndPassPreventsBoardMutation()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    black.isZen = true;
    LizzieFrame.toolbar.isAutoPlay = true;
    black.sendOrdinaryAnalysisCommandForTest("lz-analyze 8");
    black.processCommandResponseLineForTest("=");
    black.blockBeforeOrdinaryAnalysisOutputAdmission();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseAnalysisErrorLineForTest("I pass");
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "ordinary-zen-engine-game-admission-race");

    parser.start();
    assertTrue(black.ordinaryAnalysisAdmissionEntered.await(2, TimeUnit.SECONDS));
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo());
    black.releaseOrdinaryAnalysisAdmission.countDown();
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(transaction));
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals(0, Lizzie.board.getHistory().getMoveNumber());
  }

  @Test
  void numberedGenmoveCarrierRoutesInfoWithoutInstallingUnnumberedAnalysisOwner()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    black.isKatago = true;
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, white, 1);
    white.scoreMean = 91.0;
    white.scoreStdev = 92.0;
    black.scoreMean = -11.0;
    black.scoreStdev = -12.0;

    assertTrue(black.genmoveForPk("B", transaction));
    assertFalse(black.hasAnalysisOutputOwnershipForTest());
    assertEquals("GENMOVE_CURRENT", black.analysisOutputRouteForTest(kataAnalysisInfo()));

    black.parseEngineGameLineForTest(kataAnalysisInfo());

    assertEquals(0, black.exactAnalysisActions.get());
    assertEquals(0, black.ordinaryAnalysisActions.get());
    assertEquals(1, black.getBestMoves().size());
    assertEquals("D4", black.getBestMoves().get(0).coordinate);
    assertEquals(40, black.getBestMovesPlayouts());
    assertEquals(2.5, black.scoreMean, 0.0001);
    assertEquals(0.75, black.scoreStdev, 0.0001);
    assertEquals(91.0, white.scoreMean, 0.0001);
    assertEquals(92.0, white.scoreStdev, 0.0001);
    assertEquals(
        2.5,
        Lizzie.board.getHistory().getCurrentHistoryNode().getData().scoreMean,
        0.0001);
    assertEquals(
        0.75,
        Lizzie.board.getHistory().getCurrentHistoryNode().getData().scoreStdev,
        0.0001);
    int commandId = firstCommandId(black.commandText());
    black.parseEngineGameLineForTest("?" + commandId + " controlled failure");
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void numberedGenmoveResignKeepsKataScoreOnPublishingParticipant() throws Exception {
    StopCommentEngineManager manager =
        installManager(new StopCommentEngineManager(allEngines()));
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    black.isKatago = true;
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, white, 1);
    white.scoreMean = 91.0;
    white.scoreStdev = 92.0;
    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = firstCommandId(black.commandText());

    black.parseEngineGameLineForTest(kataAnalysisInfo());
    assertSame(
        manager.stopAfterComment,
        assertThrows(
            AssertionError.class,
            () -> black.parseEngineGameLineForTest("=" + commandId + " resign")));

    assertTrue(black.resigned);
    assertEquals(2.5, black.scoreMean, 0.0001);
    assertEquals(0.75, black.scoreStdev, 0.0001);
    assertEquals(91.0, white.scoreMean, 0.0001);
    assertEquals(92.0, white.scoreStdev, 0.0001);
  }

  @Test
  void boardDataClearCannotZeroSuccessorAnalysisScore() {
    black.isKatago = true;
    white.isKatago = true;
    Lizzie.leelaz2 = white;
    black.scoreMean = 2.5;
    black.scoreStdev = 0.75;
    white.scoreMean = 8.5;
    white.scoreStdev = 1.25;
    BoardData displayData = Lizzie.board.getHistory().getCurrentHistoryNode().getData();
    displayData.scoreMean = 99.0;
    displayData.scoreStdev = 98.0;
    displayData.scoreMean2 = 97.0;
    displayData.scoreStdev2 = 96.0;

    displayData.tryToClearBestMoves();

    assertEquals(0.0, displayData.scoreMean, 0.0001);
    assertEquals(0.0, displayData.scoreStdev, 0.0001);
    assertEquals(0.0, displayData.scoreMean2, 0.0001);
    assertEquals(0.0, displayData.scoreStdev2, 0.0001);
    assertEquals(2.5, black.scoreMean, 0.0001);
    assertEquals(0.75, black.scoreStdev, 0.0001);
    assertEquals(8.5, white.scoreMean, 0.0001);
    assertEquals(1.25, white.scoreStdev, 0.0001);
  }

  @Test
  void numberedGenmoveInfoCapturedBeforeClearCannotReviveClearedPayload() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    black.isKatago = true;
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, white, 1);
    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = firstCommandId(black.commandText());
    black.setBestMovesForEngineGameTest(List.of(move("Q16", 20, 55.0)));
    black.blockAfterAnalysisInfoAdmissionSnapshotCapture();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseEngineGameLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "genmove-info-epoch-clear-race");
    parser.start();
    try {
      assertTrue(black.analysisInfoSnapshotCaptured.await(2, TimeUnit.SECONDS));
      black.clearBestMoves();
    } finally {
      black.releaseAnalysisInfoSnapshot.countDown();
    }
    parser.join(2_000L);

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());
    black.parseEngineGameLineForTest("?" + commandId + " controlled failure");
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void malformedNumberedGenmoveInfoDoesNotFailItsResponseCarrier() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    black.isKatago = true;
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, white, 1);
    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = firstCommandId(black.commandText());

    black.parseEngineGameLineForTest(
        "info move D4 visits malformed winrate 0.51 scoreLead 2.5 prior 0.2 pv D4");

    assertEquals(EngineManager.EngineGamePhase.ACTIVE, transaction.phase());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, black.getBestMovesPlayouts());
    black.parseEngineGameLineForTest("?" + commandId + " controlled failure");
    assertEquals(EngineManager.EngineGamePhase.FAILED, transaction.phase());
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void terminalAfterGenmoveRouteCaptureDropsLateInfo() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    black.isKatago = true;
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, white, 1);
    assertTrue(black.genmoveForPk("B", transaction));
    int commandId = firstCommandId(black.commandText());
    black.blockAfterAnalysisOutputRouteCapture();
    AtomicReference<Throwable> parserFailure = new AtomicReference<>();
    Thread parser =
        new Thread(
            () -> {
              try {
                black.parseEngineGameLineForTest(kataAnalysisInfo());
              } catch (Throwable failure) {
                parserFailure.set(failure);
              }
            },
            "genmove-info-terminal-route-race");
    parser.start();
    try {
      assertTrue(black.analysisRouteCaptured.await(2, TimeUnit.SECONDS));
      manager.clearEngineGame();
    } finally {
      black.releaseAnalysisRoute.countDown();
    }
    parser.join(2_000L);
    black.parseEngineGameLineForTest("?" + commandId + " retired request");

    assertFalse(parser.isAlive());
    assertNull(parserFailure.get());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertTrue(black.getBestMoves().isEmpty());
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void genmoveClockUpdateDoesNotClaimUnnumberedAnalysisOwnership()
      throws Exception {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan game = EngineGamePlans.harness(0, 1, true);
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);

    black.timeLeft("b", 10, 1, true);

    assertTrue(
        black.commandText().lines().map(String::trim).anyMatch("time_left b 10 1"::equals));
    assertFalse(black.hasAnalysisOutputOwnershipForTest());
    black.processCommandResponseLineForTest("=");
    assertTrue(black.genmoveForPk("B", transaction));
    assertEquals("GENMOVE_CURRENT", black.analysisOutputRouteForTest(kataAnalysisInfo()));
    int genmoveId = commandIdFor(black.commandText(), "genmove B");
    black.parseEngineGameLineForTest("?" + genmoveId + " controlled failure");
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  @Test
  void staleBindingWithoutOwnershipAndSameParticipantSlotsAreFailClosed() throws Exception {
    ImmediateUiEngineManager manager = installManager();
    Object oldBinding = black.analysisReaderBindingForTest();
    black.bindLiveRuntime();

    assertEquals("EXACT_RETIRED", black.analysisOutputRouteForTest(oldBinding));
    black.parseAnalysisLineForTest(kataAnalysisInfo(), oldBinding);
    assertEquals(0, black.ordinaryAnalysisActions.get());

    EngineGamePlan invalid = EngineGamePlans.harness(0, 0, false);
    assertNull(EngineManager.beginEngineGameTransaction(manager, invalid, null, true));
  }

  @Test
  void staleAnalysisContextCannotMoveOrStopSuccessorGame() {
    ImmediateUiEngineManager manager = installManager();
    EngineGamePlan first = gameInfo();
    EngineManager.EngineGameOwnerTransaction old = activeTransaction(manager, first, black, 0);
    EngineManager.EngineGamePrimaryContext stale =
        EngineManager.captureEngineGamePrimaryContext(
            black, black.currentEngineIncarnation());
    black.setBestMovesForEngineGameTest(List.of(move("D4", 10_000, 60.0)));

    manager.clearEngineGame();
    EngineGamePlan successorInfo = gameInfo();
    EngineManager.EngineGameOwnerTransaction successor =
        activeTransaction(manager, successorInfo, black, 0);
    int beforeMove = Lizzie.board.getHistory().getMoveNumber();
    black.notifyAutoPkForEngineGameTest(true, stale);

    assertEquals(EngineManager.EngineGamePhase.CANCELLED, old.phase());
    assertTrue(EngineManager.isCurrentEngineGameTransaction(successor));
    assertEquals(beforeMove, Lizzie.board.getHistory().getMoveNumber());
    assertEquals("", black.commandText());
    assertEquals("", white.commandText());
  }

  @Test
  void exactAnalysisDoublePassUsesSingleTerminalOwnerAndPreservesTerminalReason()
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    BoardHistoryNode root = board.getHistory().getCurrentHistoryNode();
    assertNotNull(
        board.commitEngineGamePass(
            board.getHistory(), root, true, Stone.BLACK, false));
    StopCommentEngineManager manager =
        installManager(new StopCommentEngineManager(allEngines()));
    EngineGamePlan game = gameInfo();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, white, 1);
    EngineManager.EngineGamePrimaryContext context =
        EngineManager.captureEngineGamePrimaryContext(
            white, white.currentEngineIncarnation());
    white.setBestMovesForEngineGameTest(List.of(move("pass", 10_000, 60.0)));

    assertSame(
        manager.stopAfterComment,
        assertThrows(
            AssertionError.class,
            () -> white.notifyAutoPkForEngineGameTest(true, context)));

    assertTrue(white.doublePass);
    assertTrue(white.resigned);
    assertEquals(2, board.getHistory().getMoveNumber());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals("", white.commandText());
    assertTrue(board.isEngineAlignmentPending(), "White was not told its pass");
  }

  @Test
  void exactAnalysisLastNoCapturePointTerminatesWithoutSendingPostMoveCommands()
      throws Exception {
    RecordingBoard board = recordingBoard();
    Lizzie.board = board;
    BoardData root = board.getHistory().getData();
    Arrays.fill(root.stones, Stone.WHITE);
    root.stones[Board.getIndex(3, 3)] = Stone.EMPTY;
    Lizzie.config.noCapture = true;
    StopCommentEngineManager manager =
        installManager(new StopCommentEngineManager(allEngines()));
    EngineGamePlan game = gameInfo();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    EngineManager.EngineGamePrimaryContext context =
        EngineManager.captureEngineGamePrimaryContext(
            black, black.currentEngineIncarnation());
    black.setBestMovesForEngineGameTest(
        List.of(move(Board.convertCoordinatesToName(3, 3), 10_000, 60.0)));

    assertSame(
        manager.stopAfterComment,
        assertThrows(
            AssertionError.class,
            () -> black.notifyAutoPkForEngineGameTest(true, context)));

    assertTrue(black.outOfMoveNum);
    assertTrue(black.resigned);
    assertEquals(1, board.getHistory().getMoveNumber());
    assertEquals(EngineManager.EngineGamePhase.CANCELLED, transaction.phase());
    assertEquals("", black.commandText());
    assertEquals("", white.commandText());
    assertTrue(board.isEngineAlignmentPending(), "Black was not told its move");
  }

  @Test
  void queuedLegacyRollbackCannotClobberSuccessorGameUi() {
    DeferredUiEngineManager manager = installManager(new DeferredUiEngineManager(allEngines()));
    EngineGamePlan legacy = gameInfo();
    assertNotNull(EngineManager.beginEngineGameTransaction(manager, legacy, null, true));

    manager.clearEngineGame();
    assertNotNull(manager.pendingUi.get());
    EngineGamePlan successorInfo = gameInfo();
    assertNull(EngineManager.beginEngineGameTransaction(manager, successorInfo, null, true));

    manager.runPendingUi();

    EngineManager.EngineGameOwnerTransaction successor = beginPreparing(manager, successorInfo);
    assertTrue(EngineManager.isCurrentEngineGameTransaction(successor));
    assertNull(manager.pendingUi.get());
  }

  @Test
  void remoteParticipantRecoveryGatesStartReadinessAndFinalConfirmation() throws Exception {
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), false));
    EngineManager.EngineGameOwnerTransaction failed =
        activeTransaction(manager, gameInfo(), black, 0);
    Object failedIncarnation = black.currentEngineIncarnation();
    black.enableDeferredRecoveryStart = true;
    black.sendDeferredRecoveryBootstrapStateCommand = true;

    manager.restartUnresponsiveRemoteEngine(black);

    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.START));
    assertEquals(EngineManager.EngineGamePhase.FAILED, failed.phase());
    assertSame(failedIncarnation, manager.recovery.failedIncarnationForTest());
    assertEquals(0, black.deferredRecoveryStartCount.get());
    assertTrue(EngineManager.hasDeferredEngineGameRecoveryGateForTest());
    assertTrue(EngineManager.hasEngineGameAnalysisOutputBarrier());
    AtomicBoolean ordinaryOutputAdmitted = new AtomicBoolean();
    assertFalse(
        EngineManager.runIfNoEngineGameAnalysisOutputBarrier(
            () -> ordinaryOutputAdmitted.set(true)));
    assertFalse(ordinaryOutputAdmitted.get());
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));

    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.READINESS));
    assertEquals(1, black.deferredRecoveryStartCount.get());
    Object replacementIncarnation = black.currentEngineIncarnation();
    assertNotSame(failedIncarnation, replacementIncarnation);
    assertTrue(
        black.recoveryTransport.commands().contains("komi 6.25"),
        black.recoveryTransport.commands().toString());
    assertTrue(black.suppressesGlobalEnginePresentation(replacementIncarnation));
    assertTrue(EngineManager.hasEngineGameAnalysisOutputBarrier());
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));

    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.READINESS);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION));
    List<String> recoveryCommands = black.recoveryTransport.commands();
    assertTrue(recoveryCommands.contains("komi 7.5"), recoveryCommands.toString());
    assertTrue(recoveryCommands.contains("clear_board"), recoveryCommands.toString());
    int quarantinedMoveCount = black.getBestMoves().size();
    black.parseStartupCommandResponseForTest(
        "info move D4 visits 100 winrate 5000 prior 1000 order 0 pv D4");
    assertEquals(quarantinedMoveCount, black.getBestMoves().size());
    assertTrue(black.suppressesGlobalEnginePresentation(replacementIncarnation));
    assertTrue(EngineManager.hasEngineGameAnalysisOutputBarrier());
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));

    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION);
    assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));
    assertFalse(EngineManager.hasDeferredEngineGameRecoveryGateForTest());
    assertFalse(EngineManager.hasEngineGameAnalysisOutputBarrier());
    assertNull(black.analysisOutputRecoveryTokenForTest());
    assertFalse(black.suppressesGlobalEnginePresentation(replacementIncarnation));
    assertTrue(
        EngineManager.runIfNoEngineGameAnalysisOutputBarrier(
            () -> ordinaryOutputAdmitted.set(true)));
    assertTrue(ordinaryOutputAdmitted.get());
    EngineManager.EngineGameOwnerTransaction successor =
        activeTransaction(manager, gameInfo(), black, 0);
    black.isKatago = true;
    black.sendEngineGameStartupCommandForTest("kata-analyze B 20", successor);
    assertEquals("EXACT_CURRENT", black.analysisOutputRouteForTest(kataAnalysisInfo()));
    black.parseStartupCommandResponseForTest(
        "info move D4 visits 100 winrate 5000 prior 1000 order 0 pv D4");
    assertFalse(black.getBestMoves().isEmpty());
    assertEquals("D4", black.getBestMoves().get(0).coordinate);
    assertTrue(EngineManager.isCurrentEngineGameTransaction(successor));
  }

  @Test
  void pkRestartEntryDefersExactParticipantUntilRetirement() throws Exception {
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), false));
    EngineManager.EngineGameOwnerTransaction failed =
        activeTransaction(manager, gameInfo(), black, 0);
    Object failedIncarnation = black.currentEngineIncarnation();
    black.enableDeferredRecoveryStart = true;

    manager.restartEngineForPk(0);

    assertEquals(EngineManager.EngineGamePhase.FAILED, failed.phase());
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.START));
    assertSame(failedIncarnation, manager.recovery.failedIncarnationForTest());
    assertEquals(0, black.deferredRecoveryStartCount.get());
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.READINESS));
    assertEquals(1, black.deferredRecoveryStartCount.get());
    assertNotSame(failedIncarnation, black.currentEngineIncarnation());
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.READINESS);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION));
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION);
    assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));
  }

  @Test
  void openClCompatibilityMutationWaitsForExactTransactionRetirement() throws Exception {
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), true));
    activeTransaction(manager, gameInfo(), black, 0);
    Object failedIncarnation = black.currentEngineIncarnation();
    black.enableDeferredRecoveryStart = true;
    black.allowDeferredOpenClRecovery = true;

    assertEquals(
        EngineManager.EngineGameRecoveryDisposition.HANDLED,
        EngineManager.requestEngineGameParticipantRecovery(
            manager,
            black,
            failedIncarnation,
            EngineManager.EngineGameRecoveryCause.OPENCL_NATIVE_EXIT));
    assertEquals(0, black.deferredOpenClPrepareCount.get());
    assertEquals(0, black.deferredRecoveryStartCount.get());

    manager.runPendingUi();
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.START));
    assertEquals(0, black.deferredOpenClPrepareCount.get());
    assertEquals(0, black.deferredRecoveryStartCount.get());
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.READINESS));
    assertEquals(1, black.deferredOpenClPrepareCount.get());
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.READINESS);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION));
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION);
    assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));
  }

  @Test
  void oldFailedBindingCannotRebindOrFailSuccessor() throws Exception {
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), true));
    EngineManager.EngineGameOwnerTransaction failed =
        activeTransaction(manager, gameInfo(), black, 0);
    Object failedIncarnation = black.currentEngineIncarnation();
    black.enableDeferredRecoveryStart = true;

    assertEquals(
        EngineManager.EngineGameRecoveryDisposition.HANDLED,
        EngineManager.requestEngineGameParticipantRecovery(
            manager,
            black,
            failedIncarnation,
            EngineManager.EngineGameRecoveryCause.OPENCL_NATIVE_EXIT));

    assertEquals(EngineManager.EngineGamePhase.FAILED, failed.phase());
    assertEquals(0, black.deferredOpenClPrepareCount.get());
    assertEquals(0, black.deferredRecoveryStartCount.get());
    assertNull(EngineManager.beginEngineGameTransaction(manager, gameInfo(), null, true));

    black.bindLiveRuntime();
    Object successorIncarnation = black.currentEngineIncarnation();
    assertNotSame(failedIncarnation, successorIncarnation);
    assertFalse(black.forceQuitIfCurrentIncarnation(failedIncarnation));
    assertTrue(black.isCurrentLiveEngineIncarnation(successorIncarnation));
    manager.runPendingUi();

    assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));
    assertEquals(0, black.deferredRecoveryStartCount.get());
    assertSame(successorIncarnation, black.currentEngineIncarnation());
    EngineManager.EngineGameOwnerTransaction successor =
        activeTransaction(manager, gameInfo(), black, 0);

    assertEquals(
        EngineManager.EngineGameRecoveryDisposition.HANDLED,
        EngineManager.requestEngineGameParticipantRecovery(
            manager,
            black,
            failedIncarnation,
            EngineManager.EngineGameRecoveryCause.REMOTE_DISCONNECT));
    assertTrue(EngineManager.isCurrentEngineGameTransaction(successor));
    assertSame(successorIncarnation, black.currentEngineIncarnation());
  }

  @Test
  void recoveryRequestDoesNotWaitForBlockedPhysicalWriter() throws Exception {
    CloseReleasedWriteOutput output = new CloseReleasedWriteOutput();
    CloseReleasedTransport transport = new CloseReleasedTransport(output);
    setRemoteTransport(black, transport);
    black.useRemoteCompute = true;
    black.bindLiveRuntime(output);
    Object failedIncarnation = black.currentEngineIncarnation();
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), false));
    EngineManager.EngineGameOwnerTransaction failed =
        activeTransaction(manager, gameInfo(), black, 0);
    black.enableDeferredRecoveryStart = true;
    AtomicReference<Throwable> senderFailure = new AtomicReference<>();
    AtomicReference<Throwable> requestFailure = new AtomicReference<>();
    Thread sender =
        new Thread(
            () -> {
              try {
                black.sendCommand("protocol_version");
              } catch (Throwable failure) {
                senderFailure.set(failure);
              }
            },
            "engine-game-recovery-blocked-writer");
    Thread request =
        new Thread(
            () -> {
              try {
                manager.restartUnresponsiveRemoteEngine(black);
              } catch (Throwable failure) {
                requestFailure.set(failure);
              }
            },
            "engine-game-recovery-request");

    sender.start();
    try {
      assertTrue(output.writeEntered.await(2, TimeUnit.SECONDS));
      request.start();
      request.join(1_000L);

      assertFalse(request.isAlive(), "terminal recovery must not wait for the physical writer");
      assertNull(requestFailure.get());
      assertEquals(EngineManager.EngineGamePhase.FAILED, failed.phase());
      assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.START));

      manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
      assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.READINESS));
      assertEquals(1, black.deferredRecoveryStartCount.get());
      assertNotSame(failedIncarnation, black.currentEngineIncarnation());
      sender.join(2_000L);
      assertFalse(sender.isAlive());
      assertNull(senderFailure.get());
      assertEquals(1, transport.closeCount.get());
      manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.READINESS);
      assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION));
      manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION);
      assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));
    } finally {
      output.close();
      manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
      manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.READINESS);
      manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION);
      request.join(2_000L);
      sender.join(2_000L);
    }
  }

  @Test
  void preparingParticipantFailureUsesFrozenStartupIncarnation() throws Exception {
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), false));
    EngineManager.EngineGameOwnerTransaction failed = beginPreparing(manager, gameInfo());
    Object startupIncarnation = black.currentEngineIncarnation();
    assertTrue(
        EngineManager.recordEngineGameStartupIncarnation(
            failed, black, startupIncarnation));
    black.enableDeferredRecoveryStart = true;

    assertEquals(
        EngineManager.EngineGameRecoveryDisposition.HANDLED,
        EngineManager.requestEngineGameParticipantRecovery(
            manager,
            black,
            startupIncarnation,
            EngineManager.EngineGameRecoveryCause.REMOTE_DISCONNECT));

    assertEquals(EngineManager.EngineGamePhase.FAILED, failed.phase());
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.START));
    assertSame(startupIncarnation, manager.recovery.failedIncarnationForTest());
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.READINESS));
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.READINESS);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION));
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION);
    assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));
  }

  @Test
  void preparingParticipantWithoutPublishedStartupBindingSuppressesPredecessorRestart() {
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), false));
    EngineManager.EngineGameOwnerTransaction preparing = beginPreparing(manager, gameInfo());
    Object predecessorIncarnation = black.currentEngineIncarnation();

    assertEquals(
        EngineManager.EngineGameRecoveryDisposition.HANDLED,
        EngineManager.requestEngineGameParticipantRecovery(
            manager,
            black,
            predecessorIncarnation,
            EngineManager.EngineGameRecoveryCause.REMOTE_DISCONNECT));

    assertTrue(EngineManager.isCurrentEngineGameTransaction(preparing));
    assertEquals(EngineManager.EngineGamePhase.PREPARING, preparing.phase());
    assertFalse(EngineManager.hasDeferredEngineGameRecoveryGateForTest());
    assertSame(predecessorIncarnation, black.currentEngineIncarnation());
  }

  @Test
  void recoveryStartFailureAfterBindingCleansExactRuntimeWithoutForegroundPresentation()
      throws Exception {
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), false));
    activeTransaction(manager, gameInfo(), black, 0);
    black.enableDeferredRecoveryStart = true;
    black.throwAfterDeferredRecoveryBinding = true;
    frame.isShowingHeatmap = true;
    frame.isShowingPolicy = true;
    Board foregroundBoard = Lizzie.board;
    double foregroundKomi = foregroundBoard.getHistory().getGameInfo().getKomi();

    manager.restartUnresponsiveRemoteEngine(black);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.START));
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
    assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));

    Object failedReplacement = black.currentEngineIncarnation();
    assertTrue(black.deferredRecoveryIsolationObserved);
    assertFalse(black.isCurrentLiveEngineIncarnation(failedReplacement));
    assertTrue(black.suppressesGlobalEnginePresentation(failedReplacement));
    assertFalse(black.started);
    assertFalse(black.isLoaded);
    assertNotNull(manager.recoveryFailureDetail);
    assertFalse(EngineManager.hasDeferredEngineGameRecoveryGateForTest());
    assertSame(foregroundBoard, Lizzie.board);
    assertEquals(foregroundKomi, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertTrue(frame.isShowingHeatmap);
    assertTrue(frame.isShowingPolicy);
    Leelaz.UpdateEngineStartAttempt retry = black.beginUpdateEngineStartAttempt();
    retry.failClose(new AssertionError("controlled post-recovery cleanup probe"));
  }

  /** The board waits for the commands that follow the name, or the recovery fails without them. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void recoveryBindingQuarantinesAsyncBootstrapConfigAndOrdinaryAnalysisOutput(boolean inTime)
      throws Exception {
    RecoveryGateEngineManager manager =
        installManager(new RecoveryGateEngineManager(allEngines(), false));
    if (!inTime) manager.readinessTimeoutMillis = 50L;
    activeTransaction(manager, gameInfo(), black, 0);
    black.enableDeferredRecoveryStart = true;
    black.blockStartupPostActionWorker();
    Lizzie.config.leelaversion = 314;
    Object startupStatus = Lizzie.engineStartupStatus.snapshot();
    frame.isShowingHeatmap = true;
    frame.isShowingPolicy = true;

    manager.restartUnresponsiveRemoteEngine(black);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.START));
    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.START);
    assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.READINESS));
    Object recoveryIncarnation = black.currentEngineIncarnation();
    assertTrue(black.suppressesGlobalEnginePresentation(recoveryIncarnation));

    black.isCheckingName = true;
    black.parseStartupCommandResponseForTest("= KataGoPda");
    assertTrue(black.startupPostWorkerEntered.await(2, TimeUnit.SECONDS));
    String startupCommands = black.commandText();
    assertEquals(314, Lizzie.config.leelaversion);
    assertSame(startupStatus, Lizzie.engineStartupStatus.snapshot());
    assertFalse(startupCommands.contains("getpda"));
    assertFalse(startupCommands.contains("getdympdacap"));
    assertFalse(startupCommands.contains("kata-get-param"));

    int engineMovesBefore = black.getBestMoves().size();
    int boardMovesBefore = Lizzie.board.getHistory().getMoveNumber();
    int boardSuggestionsBefore = Lizzie.board.getData().bestMoves.size();
    black.parseStartupCommandResponseForTest(
        "info move D4 visits 100 winrate 5000 prior 1000 order 0 pv D4");
    black.parseRecoveryStderrForTest("Nodes: 1000 I pass");
    black.dispatchBundledStartupTimeoutPresentationForTest(
        recoveryIncarnation, "controlled recovery startup timeout");
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(engineMovesBefore, black.getBestMoves().size());
    assertEquals(boardMovesBefore, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(boardSuggestionsBefore, Lizzie.board.getData().bestMoves.size());
    assertTrue(frame.isShowingHeatmap);
    assertTrue(frame.isShowingPolicy);
    assertSame(startupStatus, Lizzie.engineStartupStatus.snapshot());

    manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.READINESS);
    CountDownLatch confirmation =
        manager.entered[EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION.ordinal()];
    if (inTime) {
      assertFalse(confirmation.await(300, TimeUnit.MILLISECONDS), "went on without the commands");
    } else {
      assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));
      assertNotNull(manager.recoveryFailureDetail);
    }
    assertEquals(0, black.startupPostCommandsSent.get());
    String commandsBefore = black.commandText();

    // This callback was created while the binding was quarantined, and may run only after a failed
    // recovery has closed the engine. Its frozen authority must remain isolated even though a
    // recovered binding is then eligible for a future exact game owner.
    black.releaseStartupPostWorker.countDown();
    black.startupPostWorker.join(2_000L);
    assertFalse(black.startupPostWorker.isAlive());
    if (inTime) {
      assertNull(black.startupPostWorkerFailure.get());
      assertEquals(1, black.startupPostCommandsSent.get());
      // The start then still has to ask for the rules, which needs the list of commands.
      black.advertiseCommandsForTest(List.of("kata-get-rules"));
      assertTrue(manager.stageEntered(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION));
      manager.releaseStage(EngineManager.DeferredEngineGameRecoveryStage.CONFIRMATION);
      assertTrue(manager.recoveryFinished.await(2, TimeUnit.SECONDS));
      assertNull(manager.recoveryFailureDetail);
      assertFalse(black.suppressesGlobalEnginePresentation(recoveryIncarnation));
    } else {
      assertEquals(1L, confirmation.getCount());
      assertEquals(commandsBefore, black.commandText());
      assertFalse(black.isLoaded());
    }
    startupCommands = black.commandText();
    assertFalse(startupCommands.contains("getpda"));
    assertFalse(startupCommands.contains("getdympdacap"));
    assertFalse(startupCommands.contains("kata-get-param"));
    assertEquals(314, Lizzie.config.leelaversion);
    assertSame(startupStatus, Lizzie.engineStartupStatus.snapshot());
    assertTrue(frame.isShowingHeatmap);
    assertTrue(frame.isShowingPolicy);
  }

  private ImmediateUiEngineManager installManager() {
    return installManager(new ImmediateUiEngineManager(allEngines()));
  }

  private <T extends EngineManager> T installManager(T manager) {
    Lizzie.engineManager = manager;
    return manager;
  }

  private List<Leelaz> allEngines() {
    return List.of(black, white, preload);
  }

  private static MoveData move(String coordinate, int playouts, double winrate) {
    MoveData move = new MoveData();
    move.coordinate = coordinate;
    move.playouts = playouts;
    move.winrate = winrate;
    return move;
  }

  private EngineManager.EngineGameOwnerTransaction startExactAnalysisGame() {
    EngineGamePlan game = gameInfo();
    ImmediateUiEngineManager manager = installManager();
    EngineManager.EngineGameOwnerTransaction transaction = activeTransaction(manager, game, black, 0);
    black.isKatago = true;
    white.isKatago = true;
    return transaction;
  }

  private void startExactAnalyze(
      StateMachineLeelaz engine,
      EngineManager.EngineGameOwnerTransaction transaction,
      String color) {
    String command = "kata-analyze " + color + " 1";
    engine.sendEngineGameStartupCommandForTest(command, transaction);
    engine.processCommandResponseLineForTest(
        "=" + commandIdFor(engine.commandText(), command));
  }

  private void settleEngineGameCommands(StateMachineLeelaz engine) {
    int settled = 0;
    while (true) {
      int[] ids = numberedCommandIds(engine.commandText());
      if (ids.length == settled) {
        return;
      }
      for (int index = settled; index < ids.length; index++) {
        engine.processCommandResponseLineForTest("=" + ids[index]);
      }
      settled = ids.length;
    }
  }

  private void playExactAnalysisMove(
      StateMachineLeelaz engine, String coordinate, int expectedMoveNumber) {
    int refreshBefore = frame.analysisRefreshRequests.get();
    int titleBefore = frame.analysisTitleUpdateRequests.get();
    engine.parseAnalysisLineForTest(kataAnalysisInfo(coordinate));
    EngineManager.EngineGamePrimaryContext context =
        EngineManager.captureEngineGamePrimaryContext(
            engine, engine.currentEngineIncarnation());
    engine.notifyAutoPkForEngineGameTest(true, context);
    assertEquals(expectedMoveNumber, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(coordinate, lastMoveCoordinate());
    assertTrue(frame.analysisRefreshRequests.get() > refreshBefore);
    assertEquals(titleBefore, frame.analysisTitleUpdateRequests.get());
    settleEngineGameCommands(black);
    settleEngineGameCommands(white);
  }

  private static String lastMoveCoordinate() {
    return Lizzie.board
        .getLastMove()
        .map(coords -> Board.convertCoordinatesToName(coords[0], coords[1]))
        .orElseThrow(() -> new AssertionError("missing last move"));
  }

  private static String kataAnalysisInfo() {
    return kataAnalysisInfo("D4");
  }

  private static String kataAnalysisInfo(String coordinate) {
    return "info move "
        + coordinate
        + " visits 40 winrate 0.51 scoreLead 2.5 scoreStdev 0.75 prior 0.2 pv "
        + coordinate;
  }

  private static int[] numberedCommandIds(String output) {
    return output
        .lines()
        .map(String::trim)
        .map(line -> line.split("\\s+", 2)[0])
        .filter(token -> !token.isEmpty() && token.chars().allMatch(Character::isDigit))
        .mapToInt(Integer::parseInt)
        .toArray();
  }

  private static int firstCommandId(String output) {
    String firstLine = output.lines().findFirst().orElseThrow();
    return Integer.parseInt(firstLine.trim().split("\\s+", 2)[0]);
  }

  private static int commandIdFor(String output, String command) {
    return output
        .lines()
        .map(String::trim)
        .filter(line -> line.endsWith(command))
        .map(line -> line.split("\\s+", 2)[0])
        .mapToInt(Integer::parseInt)
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing command '" + command + "' in: " + output));
  }

  private static boolean usesEngineGameResponseCommandId(String output, String command) {
    return output
        .lines()
        .map(String::trim)
        .filter(line -> line.equals(command) || line.endsWith(" " + command))
        .anyMatch(
            line -> {
              String[] parts = line.split("\\s+", 2);
              if (parts.length < 2) {
                return false;
              }
              try {
                int commandId = Integer.parseInt(parts[0]);
                return commandId >= 600000000 && commandId < 700000000;
              } catch (NumberFormatException ignored) {
                return false;
              }
            });
  }

  private static int commandLineIndex(String output, String command) {
    String[] lines = output.split("\\R");
    for (int index = 0; index < lines.length; index++) {
      if (lines[index].trim().endsWith(command)) {
        return index;
      }
    }
    throw new AssertionError("missing command '" + command + "' in: " + output);
  }

  private static int commandLineCount(String output, String command) {
    return (int)
        output.lines().map(String::trim).filter(line -> line.contains(command)).count();
  }

  /** A KataGo that has listed the parameter commands and answered {@code version}. */
  private static void readyForSearchLimitReads(Leelaz engine, String version) throws Exception {
    engine.isKatago = true;
    engine.commandLists.addAll(List.of("kata-get-param", "kata-set-param"));
    Field commandListReady = Leelaz.class.getDeclaredField("endGetCommandList");
    commandListReady.setAccessible(true);
    commandListReady.setBoolean(engine, true);
    Method current = Leelaz.class.getDeclaredMethod("currentReaderStreamBinding");
    current.setAccessible(true);
    Object binding = current.invoke(engine);
    Field reported = binding.getClass().getDeclaredField("reportedEngineVersion");
    reported.setAccessible(true);
    reported.set(binding, version);
  }

  private static EngineCountDown engineClock(
      String settings, Leelaz engine, boolean blackToPlay) {
    EngineCountDown clock = new EngineCountDown();
    assertTrue(clock.setEngineCountDown(settings, engine));
    clock.initialize(blackToPlay);
    return clock;
  }

  private static RecordingBoard recordingBoard() throws Exception {
    RecordingBoard board = allocate(RecordingBoard.class);
    board.clearAfterMoveCalls = new AtomicInteger();
    board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
    return board;
  }

  private static BlockingCommitBoard blockingCommitBoard() throws Exception {
    return blockingCommitBoard(new BoardHistoryList(BoardData.empty(19, 19)));
  }

  private static BlockingCommitBoard blockingCommitBoard(BoardHistoryList history)
      throws Exception {
    BlockingCommitBoard board = allocate(BlockingCommitBoard.class);
    board.clearAfterMoveCalls = new AtomicInteger();
    board.boardCommitted = new CountDownLatch(1);
    board.releaseCommit = new CountDownLatch(1);
    board.setHistory(history);
    return board;
  }

  private static EngineGamePlan gameInfo() {
    return EngineGamePlans.harness(0, 1, false);
  }

  private static EngineManager.EngineGameOwnerTransaction beginPreparing(
      EngineManager manager, EngineGamePlan gameInfo) {
    EngineManager.EngineGameOwnerTransaction transaction =
        EngineManager.beginEngineGameTransaction(manager, gameInfo, null, true);
    assertNotNull(transaction);
    return transaction;
  }

  private static EngineManager.EngineGameOwnerTransaction activeTransaction(
      EngineManager manager, EngineGamePlan gameInfo, Leelaz selected, int selectedIndex) {
    EngineManager.EngineGameOwnerTransaction transaction = beginPreparing(manager, gameInfo);
    assertTrue(EngineManager.transitionEngineGameToDispatched(transaction));
    assertTrue(
        EngineManager.activateEngineGameTransaction(
            transaction,
            selected,
            selectedIndex,
            manager.engineList.get(gameInfo.blackIndex()).currentEngineIncarnation(),
            manager.engineList.get(gameInfo.whiteIndex()).currentEngineIncarnation()));
    return transaction;
  }

  private static EngineManager.DeferredEngineGamePrimaryPublication publication(
      EngineManager manager,
      EngineGamePlan gameInfo,
      int index,
      Leelaz candidate,
      Leelaz previousPrimary,
      long previousGeneration,
      boolean ponder) {
    return EngineManager.prepareEngineGamePrimaryPublication(
        manager,
        gameInfo,
        index,
        candidate,
        previousPrimary,
        previousGeneration,
        candidate.currentEngineIncarnation(),
        ponder,
        Lizzie.board,
        Lizzie.board.getContextRevision(),
        Lizzie.board.getHistory().isBlacksTurn());
  }

  private static Board preparedBoard() {
    try {
      Board board = allocate(Board.class);
      board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      return board;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(2, TimeUnit.SECONDS)) {
        throw new AssertionError("timed out waiting for engine-game test latch");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static void awaitThreadState(Thread thread, Thread.State... expectedStates) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    Thread.State observed = thread.getState();
    while (System.nanoTime() < deadline) {
      observed = thread.getState();
      for (Thread.State expected : expectedStates) {
        if (observed == expected) {
          return;
        }
      }
      if (observed == Thread.State.TERMINATED) {
        break;
      }
      Thread.yield();
    }
    throw new AssertionError(
        "thread "
            + thread.getName()
            + " did not enter one of "
            + Arrays.toString(expectedStates)
            + "; observed "
            + observed);
  }

  private void pauseAndAwaitStopCommands(EngineManager.EngineGameOwnerTransaction owner)
      throws InterruptedException {
    int blackStops = commandLineCount(black.commandText(), "stop");
    int whiteStops = commandLineCount(white.commandText(), "stop");
    EngineManager.pauseEngineGame(owner);
    // A zero operation count before these writes does not mean the queued stops completed.
    awaitCondition(() -> commandLineCount(black.commandText(), "stop") > blackStops
        && commandLineCount(white.commandText(), "stop") > whiteStops);
    awaitOperationsReleased(owner);
  }

  private static void awaitOperationsReleased(
      EngineManager.EngineGameOwnerTransaction transaction) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (transaction.operationsInFlightForTest() != 0 && System.nanoTime() < deadline) {
      Thread.sleep(5L);
    }
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  private static void settleAllCommandResponses(
      StateMachineLeelaz engine, EngineManager.EngineGameOwnerTransaction transaction)
      throws InterruptedException {
    java.util.HashSet<Integer> settled = new java.util.HashSet<>();
    int unnumberedSettled = 0;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (transaction.operationsInFlightForTest() != 0 && System.nanoTime() < deadline) {
      String[] lines = engine.commandText().split("\\R");
      int unnumberedSeen = 0;
      for (String line : lines) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
          continue;
        }
        String[] parts = trimmed.split("\\s+", 2);
        try {
          int id = Integer.parseInt(parts[0]);
          if (settled.add(id)) {
            engine.processCommandResponseLineForTest("=" + id);
          }
        } catch (NumberFormatException unnumbered) {
          unnumberedSeen++;
          if (unnumberedSeen > unnumberedSettled) {
            engine.processCommandResponseLineForTest("=");
            unnumberedSettled++;
          }
        }
      }
      Thread.sleep(5L);
    }
    assertEquals(0, transaction.operationsInFlightForTest());
  }

  private static void awaitNoEngineGameOperations(
      EngineManager.EngineGameOwnerTransaction transaction) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
    while (System.nanoTime() < deadline
        && (transaction.operationsInFlightForTest() != 0
            || !transaction.retirementFinishedForTest())) {
      Thread.onSpinWait();
    }
    assertEquals(0, transaction.operationsInFlightForTest());
    assertTrue(
        transaction.retirementFinishedForTest(),
        "fallback watchdog retirement must finish before a successor can be admitted");
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }


  private static final class ShortNameTimeoutEngineManager extends ImmediateUiEngineManager {
    private ShortNameTimeoutEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected long engineGameNameRecognitionTimeoutMillis() {
      return 10L;
    }

    @Override
    protected long engineSynchronizationTimeoutMillis(Leelaz engine) {
      return 10L;
    }
  }
  private static void setRemoteTransport(Leelaz engine, EngineTransport transport)
      throws Exception {
    Field field = Leelaz.class.getDeclaredField("remoteTransport");
    field.setAccessible(true);
    field.set(engine, transport);
  }

  private enum WorkerMode {
    NORMAL,
    THROW_BEFORE_START,
    START_THEN_THROW
  }

  private static class ImmediateUiEngineManager extends EngineManager {
    private long timeoutMillis = TimeUnit.SECONDS.toMillis(30L);

    private ImmediateUiEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected long engineGameStartupTimeoutMillis() {
      return timeoutMillis;
    }

    @Override
    protected long engineGameStartupTimeoutMillis(EngineGamePlan gameInfo) {
      return timeoutMillis;
    }

    @Override
    protected long engineGameNameRecognitionTimeoutMillis() {
      return 0L;
    }

    @Override
    protected void dispatchEngineGameUi(Runnable update) {
      update.run();
    }

    @Override
    protected void scheduleEngineGamePhysicalRequestWatchdog(
        Runnable task, long graceMillis, String name) {
      PENDING_WATCHDOGS.add(task);
    }
  }

  private static final class ReadinessGateEngineManager extends ImmediateUiEngineManager {
    private final CountDownLatch readinessProbeEntered = new CountDownLatch(1);
    private final CountDownLatch releaseReadinessProbe = new CountDownLatch(1);

    private ReadinessGateEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    void afterPkEngineReadinessProbeForTest(
        EngineManager.EngineGameOwnerTransaction transaction,
        Leelaz engine,
        Object expectedIncarnation) {
      readinessProbeEntered.countDown();
      boolean interrupted = false;
      while (true) {
        try {
          releaseReadinessProbe.await();
          break;
        } catch (InterruptedException waitInterrupted) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static final class BudgetAwareEngineManager extends EngineManager {
    private BudgetAwareEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected long engineSynchronizationTimeoutMillis(Leelaz engine) {
      return TimeUnit.SECONDS.toMillis(125L);
    }

    private long configuredStartupBudget(EngineGamePlan gameInfo) {
      return super.engineGameStartupTimeoutMillis(gameInfo);
    }
  }

  private static final class StopCommentEngineManager extends ImmediateUiEngineManager {
    private final AssertionError stopAfterComment =
        new AssertionError("controlled stop after PK comment routing");
    private volatile boolean sawForcedEngineGame;
    private volatile boolean sawActiveFlag;

    private StopCommentEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void appendEngineGameStopComment(boolean forceEngineGame) {
      sawForcedEngineGame = forceEngineGame;
      sawActiveFlag = EngineManager.hasPlayingEngineGameTransaction();
      throw stopAfterComment;
    }
  }

  private static final class BlockingSaveEngineManager extends ImmediateUiEngineManager {
    private final CountDownLatch savingStarted = new CountDownLatch(1);
    private final CountDownLatch releaseSaving = new CountDownLatch(1);
    private final AssertionError stopFailure =
        new AssertionError("controlled failure after duplicate stop check");

    private BlockingSaveEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    public void stopCountDown() {
      savingStarted.countDown();
      await(releaseSaving);
      throw stopFailure;
    }
  }

  private static final class DeferredUiEngineManager extends ImmediateUiEngineManager {
    private final AtomicReference<Runnable> pendingUi = new AtomicReference<>();

    private DeferredUiEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void dispatchEngineGameUi(Runnable update) {
      if (!pendingUi.compareAndSet(null, update)) {
        throw new AssertionError("duplicate rollback presentation");
      }
    }

    private void runPendingUi() {
      Runnable update = pendingUi.getAndSet(null);
      assertNotNull(update);
      update.run();
    }
  }

  private static final class WatchdogEngineManager extends ImmediateUiEngineManager {
    private final AtomicReference<Runnable> pendingWatchdog = new AtomicReference<>();
    private volatile RuntimeException graceFailure;
    private WatchdogEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected long engineGamePhysicalRequestForceGraceMillis() {
      if (graceFailure != null) {
        throw graceFailure;
      }
      return 5_000L;
    }

    @Override
    protected void scheduleEngineGamePhysicalRequestWatchdog(
        Runnable task, long graceMillis, String name) {
      assertEquals(5_000L, graceMillis);
      if (!pendingWatchdog.compareAndSet(null, task)) {
        throw new AssertionError("duplicate engine-game physical watchdog");
      }
    }

    private boolean hasPendingWatchdog() {
      return pendingWatchdog.get() != null;
    }

    private void runWatchdog() {
      Runnable task = pendingWatchdog.getAndSet(null);
      assertNotNull(task);
      task.run();
    }
  }

  private static final class FailingWatchdogSchedulerManager
      extends ImmediateUiEngineManager {
    private final AssertionError schedulingFailure =
        new AssertionError("controlled physical-watchdog scheduling failure");

    private FailingWatchdogSchedulerManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected long engineGamePhysicalRequestForceGraceMillis() {
      return 0L;
    }

    @Override
    protected void scheduleEngineGamePhysicalRequestWatchdog(
        Runnable task, long graceMillis, String name) {
      assertEquals(0L, graceMillis);
      throw schedulingFailure;
    }
  }

  private static final class RecoveryGateEngineManager extends ImmediateUiEngineManager {
    private final CountDownLatch[] entered = new CountDownLatch[3];
    private final CountDownLatch[] released = new CountDownLatch[3];
    private final boolean deferRollback;
    private final AtomicReference<Runnable> pendingUi = new AtomicReference<>();
    private final CountDownLatch recoveryFinished = new CountDownLatch(1);
    private volatile EngineManager.EngineGameDeferredRecovery recovery;
    private volatile String recoveryFailureDetail;
    private volatile long readinessTimeoutMillis;

    @Override
    protected long engineSynchronizationTimeoutMillis(Leelaz engine) {
      return readinessTimeoutMillis > 0
          ? readinessTimeoutMillis
          : super.engineSynchronizationTimeoutMillis(engine);
    }

    private RecoveryGateEngineManager(List<Leelaz> engines, boolean deferRollback) {
      super(engines);
      this.deferRollback = deferRollback;
      for (int index = 0; index < entered.length; index++) {
        entered[index] = new CountDownLatch(1);
        released[index] = new CountDownLatch(1);
      }
    }

    @Override
    protected void dispatchEngineGameUi(Runnable update) {
      if (!deferRollback) {
        update.run();
        return;
      }
      if (!pendingUi.compareAndSet(null, update)) {
        throw new AssertionError("duplicate deferred recovery rollback presentation");
      }
    }

    @Override
    protected void beforeDeferredEngineGameRecoveryStage(
        EngineManager.EngineGameDeferredRecovery recovery,
        EngineManager.DeferredEngineGameRecoveryStage stage) {
      this.recovery = recovery;
      entered[stage.ordinal()].countDown();
      await(released[stage.ordinal()]);
    }

    @Override
    protected void afterDeferredEngineGameRecovery(
        EngineManager.EngineGameDeferredRecovery recovery, String failureDetail) {
      this.recovery = recovery;
      recoveryFailureDetail = failureDetail;
      recoveryFinished.countDown();
    }

    private boolean stageEntered(EngineManager.DeferredEngineGameRecoveryStage stage)
        throws InterruptedException {
      return entered[stage.ordinal()].await(2, TimeUnit.SECONDS);
    }

    private void releaseStage(EngineManager.DeferredEngineGameRecoveryStage stage) {
      released[stage.ordinal()].countDown();
    }

    private void runPendingUi() {
      Runnable update = pendingUi.getAndSet(null);
      assertNotNull(update);
      update.run();
    }
  }

  private static final class WorkerSeamEngineManager extends ImmediateUiEngineManager {
    private final AssertionError schedulingFailure =
        new AssertionError("controlled scheduling failure");
    private volatile WorkerMode workerMode = WorkerMode.NORMAL;
    private volatile CountDownLatch taskEntered;

    private WorkerSeamEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected Thread createEngineGameWorker(Runnable task, String name) {
      return new Thread(task, name) {
        @Override
        public synchronized void start() {
          if (workerMode == WorkerMode.THROW_BEFORE_START) {
            throw schedulingFailure;
          }
          super.start();
          if (workerMode == WorkerMode.START_THEN_THROW) {
            await(taskEntered);
            throw schedulingFailure;
          }
        }
      };
    }
  }

  private static final class StateMachineLeelaz extends Leelaz {
    private long tuningTimeoutMillis = TimeUnit.SECONDS.toMillis(120L);
    private long komiTimeoutMillis = TimeUnit.SECONDS.toMillis(30L);
    private volatile ScheduledExecutorService commandDeadlines;
    private final AtomicInteger maybeAdjustPdaCalls = new AtomicInteger();
    private final AtomicInteger exactAnalysisActions = new AtomicInteger();
    private final AtomicInteger ordinaryAnalysisActions = new AtomicInteger();
    private ByteArrayOutputStream commandOutput;
    private volatile CountDownLatch responseSettled;
    private volatile CountDownLatch releaseSettledResponse;
    private final AtomicInteger startupPostCommandsSent = new AtomicInteger();
    private volatile CountDownLatch startupPostWorkerEntered;
    private volatile CountDownLatch releaseStartupPostWorker;
    private volatile CountDownLatch startupPostCommandsEntered;
    private volatile CountDownLatch releaseStartupPostCommands;
    private volatile CountDownLatch startupResponseOwnerCaptured;
    private volatile CountDownLatch releaseStartupResponseOwner;
    private volatile CountDownLatch engineGameBootstrapEntered;
    private volatile CountDownLatch releaseEngineGameBootstrap;
    private volatile CountDownLatch engineGameBootstrapCompleted;
    private volatile CountDownLatch forceQuitEntered;
    private volatile CountDownLatch releaseForceQuit;
    private volatile CountDownLatch forceQuitFinished;
    private volatile RuntimeException forceQuitFailure;
    private volatile CountDownLatch analysisRouteCaptured;
    private volatile CountDownLatch releaseAnalysisRoute;
    private volatile CountDownLatch analysisInfoSnapshotCaptured;
    private volatile CountDownLatch releaseAnalysisInfoSnapshot;
    private volatile CountDownLatch analysisPrimaryPublicationEntered;
    private volatile CountDownLatch releaseAnalysisPrimaryPublication;
    private volatile CountDownLatch ordinaryAnalysisAdmissionEntered;
    private volatile CountDownLatch releaseOrdinaryAnalysisAdmission;
    private volatile CountDownLatch ordinaryAnalysisActionEntered;
    private volatile CountDownLatch releaseOrdinaryAnalysisAction;
    private volatile Runnable ordinaryAnalysisActionAfterRelease;
    private volatile CountDownLatch statefulOrdinaryPairAdmitted;
    private volatile CountDownLatch releaseStatefulOrdinaryPairAdmission;
    private final AtomicBoolean blockNextStatefulOrdinaryPublication = new AtomicBoolean();
    private volatile CountDownLatch statefulOrdinaryPublicationChecked;
    private volatile CountDownLatch releaseStatefulOrdinaryPublication;
    private volatile Runnable afterClearStateCommand;
    private volatile CountDownLatch readerBindingPublicationEntered;
    private volatile CountDownLatch releaseReaderBindingPublication;
    private volatile RuntimeException analysisDisplayPublicationFailure;
    private volatile Thread startupPostWorker;
    private final AtomicReference<Throwable> startupPostWorkerFailure = new AtomicReference<>();
    private final AtomicInteger forceQuitAttempts = new AtomicInteger();
    private final AtomicInteger successfulForceQuits = new AtomicInteger();
    private volatile boolean enableDeferredRecoveryStart;
    private volatile boolean sendDeferredRecoveryBootstrapStateCommand;
    private volatile boolean throwAfterDeferredRecoveryBinding;
    private volatile boolean deferredRecoveryIsolationObserved;
    private volatile boolean runStartupPostActionsInline;
    private volatile boolean allowDeferredOpenClRecovery;
    private final AtomicInteger deferredRecoveryStartCount = new AtomicInteger();
    private final AtomicInteger deferredOpenClPrepareCount = new AtomicInteger();
    private final List<String> retiredCommandStateDetails = new CopyOnWriteArrayList<>();
    private volatile ExactSnapshotRestoreProtocolFixture.Transport recoveryTransport;
    private volatile Runnable beforeLiveIncarnationAction;
    private volatile Runnable beforePonder;
    private volatile Runnable afterPonder;
    private volatile Runnable beforeNameCommand;
    private volatile Runnable afterGenmove;

    private StateMachineLeelaz() throws Exception {
      super("");
    }

    private void bindLiveRuntime() {
      recoveryTransport = null;
      commandOutput = new ByteArrayOutputStream();
      installFreshCommandOutputForTest(commandOutput);
      started = true;
      isLoaded = true;
      isNormalEnd = false;
    }

    private void bindLiveRuntime(OutputStream output) {
      recoveryTransport = null;
      commandOutput = output instanceof ByteArrayOutputStream ? (ByteArrayOutputStream) output : null;
      installFreshCommandOutputForTest(output);
      started = true;
      isLoaded = true;
      isNormalEnd = false;
    }

    private String commandText() {
      ExactSnapshotRestoreProtocolFixture.Transport recoveryOutput = recoveryTransport;
      if (recoveryOutput != null) {
        return String.join(System.lineSeparator(), recoveryOutput.rawCommands());
      }
      return commandOutput == null ? "" : commandOutput.toString();
    }

    @Override
    boolean runIfCurrentLiveEngineIncarnation(Object expectedIncarnation, Runnable action) {
      Runnable before = beforeLiveIncarnationAction;
      beforeLiveIncarnationAction = null;
      if (before != null) before.run();
      return super.runIfCurrentLiveEngineIncarnation(expectedIncarnation, action);
    }

    @Override
    public void ponder() {
      Runnable before = beforePonder;
      beforePonder = null;
      if (before != null) before.run();
      super.ponder();
      Runnable after = afterPonder;
      afterPonder = null;
      if (after != null) after.run();
    }

    @Override
    public void startEngine(int index) throws IOException {
      if (!enableDeferredRecoveryStart) {
        super.startEngine(index);
        return;
      }
      deferredRecoveryStartCount.incrementAndGet();
      bindLiveRuntime();
      recoveryTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              this, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      deferredRecoveryIsolationObserved = Leelaz.isDeferredEngineGameRecoveryStartup();
      if (sendDeferredRecoveryBootstrapStateCommand) {
        sendCommandNoLeelaz2("komi 6.25");
      }
      if (throwAfterDeferredRecoveryBinding) {
        throw new AssertionError("controlled recovery failure after reader publication");
      }
      isCheckingName = false;
      isDownWithError = false;
    }

    @Override
    boolean retireEngineGameCommandStateForFailedIncarnation(
        Object expectedIncarnation, String detail) {
      retiredCommandStateDetails.add(detail);
      return super.retireEngineGameCommandStateForFailedIncarnation(expectedIncarnation, detail);
    }

    @Override
    boolean prepareBundledOpenClRecoveryForFailedIncarnation(Object expectedIncarnation) {
      deferredOpenClPrepareCount.incrementAndGet();
      return allowDeferredOpenClRecovery
          && isCurrentEngineIncarnation(expectedIncarnation);
    }

    @Override
    void confirmBoardSynchronization(
        Runnable onSuccess, java.util.function.Consumer<String> onFailure) {
      if (enableDeferredRecoveryStart) {
        onSuccess.run();
      } else {
        super.confirmBoardSynchronization(onSuccess, onFailure);
      }
    }

    @Override
    public void nameCmd() {
      Runnable before = beforeNameCommand;
      beforeNameCommand = null;
      if (before != null) before.run();
      if (!enableDeferredRecoveryStart) {
        super.nameCmd();
      }
    }

    @Override
    boolean sendEngineGameGenmove(
        String color, EngineManager.EngineGameMoveResponseContext context) {
      boolean accepted = super.sendEngineGameGenmove(color, context);
      Runnable after = afterGenmove;
      afterGenmove = null;
      if (after != null) after.run();
      return accepted;
    }

    private void blockAfterEngineGameResponseSettlement() {
      responseSettled = new CountDownLatch(1);
      releaseSettledResponse = new CountDownLatch(1);
    }

    private void blockStartupPostActionWorker() {
      startupPostWorkerEntered = new CountDownLatch(1);
      releaseStartupPostWorker = new CountDownLatch(1);
    }

    private void blockAfterStartupPostActionCommands() {
      startupPostCommandsEntered = new CountDownLatch(1);
      releaseStartupPostCommands = new CountDownLatch(1);
    }

    private void blockAfterStartupResponseOwnerCapture() {
      startupResponseOwnerCaptured = new CountDownLatch(1);
      releaseStartupResponseOwner = new CountDownLatch(1);
    }

    private void blockEngineGameBootstrapBeforeCommands() {
      engineGameBootstrapEntered = new CountDownLatch(1);
      releaseEngineGameBootstrap = new CountDownLatch(1);
    }

    private void trackEngineGameBootstrapCompletion() {
      engineGameBootstrapCompleted = new CountDownLatch(1);
    }

    private void blockAfterAnalysisOutputRouteCapture() {
      analysisRouteCaptured = new CountDownLatch(1);
      releaseAnalysisRoute = new CountDownLatch(1);
    }

    private void blockAfterAnalysisInfoAdmissionSnapshotCapture() {
      analysisInfoSnapshotCaptured = new CountDownLatch(1);
      releaseAnalysisInfoSnapshot = new CountDownLatch(1);
    }

    private void blockBeforeOrdinaryAnalysisOutputAdmission() {
      ordinaryAnalysisAdmissionEntered = new CountDownLatch(1);
      releaseOrdinaryAnalysisAdmission = new CountDownLatch(1);
    }

    private void blockInsideOrdinaryAnalysisOutputAction(Runnable afterRelease) {
      ordinaryAnalysisActionEntered = new CountDownLatch(1);
      releaseOrdinaryAnalysisAction = new CountDownLatch(1);
      ordinaryAnalysisActionAfterRelease = afterRelease;
    }

    private void trackStatefulOrdinaryPairAdmission() {
      statefulOrdinaryPairAdmitted = new CountDownLatch(1);
    }

    private void blockAfterStatefulOrdinaryPairAdmission() {
      statefulOrdinaryPairAdmitted = new CountDownLatch(1);
      releaseStatefulOrdinaryPairAdmission = new CountDownLatch(1);
    }

    private void blockAfterNextCurrentStatefulAdmissionCheck() {
      statefulOrdinaryPublicationChecked = new CountDownLatch(1);
      releaseStatefulOrdinaryPublication = new CountDownLatch(1);
      blockNextStatefulOrdinaryPublication.set(true);
    }

    private void blockBeforeAnalysisPrimaryPublication() {
      analysisPrimaryPublicationEntered = new CountDownLatch(1);
      releaseAnalysisPrimaryPublication = new CountDownLatch(1);
    }

    private void blockBeforeReaderBindingPublication() {
      readerBindingPublicationEntered = new CountDownLatch(1);
      releaseReaderBindingPublication = new CountDownLatch(1);
    }

    @Override
    void beforeEngineGameBootstrapCommandsForTest(
        EngineManager.EngineGameOwnerTransaction transaction) {
      CountDownLatch entered = engineGameBootstrapEntered;
      CountDownLatch release = releaseEngineGameBootstrap;
      if (entered == null || release == null) {
        return;
      }
      entered.countDown();
      boolean interrupted = false;
      while (true) {
        try {
          release.await();
          break;
        } catch (InterruptedException waitInterrupted) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    void afterEngineGameBootstrapCommandsForTest(
        EngineManager.EngineGameOwnerTransaction transaction) {
      if (engineGameBootstrapCompleted != null) {
        engineGameBootstrapCompleted.countDown();
      }
    }

    private void blockForceQuit() {
      forceQuitEntered = new CountDownLatch(1);
      releaseForceQuit = new CountDownLatch(1);
      forceQuitFinished = new CountDownLatch(1);
    }

    @Override
    boolean forceQuitIfCurrentIncarnation(Object expectedIncarnation) {
      forceQuitAttempts.incrementAndGet();
      try {
        if (forceQuitEntered != null) {
          forceQuitEntered.countDown();
          await(releaseForceQuit);
        }
        if (forceQuitFailure != null) {
          throw forceQuitFailure;
        }
        boolean forced = super.forceQuitIfCurrentIncarnation(expectedIncarnation);
        if (forced) {
          successfulForceQuits.incrementAndGet();
        }
        return forced;
      } finally {
        if (forceQuitFinished != null) {
          forceQuitFinished.countDown();
        }
      }
    }

    @Override
    void afterEngineGameStartupResponseOwnershipCapturedForTest(
        EngineManager.EngineGameOwnerTransaction transaction) {
      if (startupResponseOwnerCaptured == null) {
        return;
      }
      startupResponseOwnerCaptured.countDown();
      await(releaseStartupResponseOwner);
    }

    @Override
    void afterAnalysisOutputRouteCapturedForTest(String route) {
      CountDownLatch entered = analysisRouteCaptured;
      CountDownLatch release = releaseAnalysisRoute;
      if (entered == null || release == null) {
        return;
      }
      entered.countDown();
      await(release);
    }

    @Override
    void afterAnalysisInfoAdmissionSnapshotCapturedForTest() {
      CountDownLatch entered = analysisInfoSnapshotCaptured;
      CountDownLatch release = releaseAnalysisInfoSnapshot;
      if (entered == null || release == null) {
        return;
      }
      entered.countDown();
      await(release);
    }

    @Override
    void beforeAnalysisPrimaryPublicationForTest() {
      CountDownLatch entered = analysisPrimaryPublicationEntered;
      CountDownLatch release = releaseAnalysisPrimaryPublication;
      if (entered == null || release == null) {
        return;
      }
      entered.countDown();
      await(release);
    }

    @Override
    void beforeAnalysisDisplayPublicationForTest() {
      RuntimeException failure = analysisDisplayPublicationFailure;
      analysisDisplayPublicationFailure = null;
      if (failure != null) {
        throw failure;
      }
    }

    @Override
    void beforeReaderBindingPublicationForTest() {
      CountDownLatch entered = readerBindingPublicationEntered;
      CountDownLatch release = releaseReaderBindingPublication;
      if (entered == null || release == null) {
        return;
      }
      entered.countDown();
      await(release);
    }

    @Override
    void beforeOrdinaryAnalysisOutputAdmissionForTest() {
      CountDownLatch entered = ordinaryAnalysisAdmissionEntered;
      CountDownLatch release = releaseOrdinaryAnalysisAdmission;
      if (entered == null || release == null) {
        return;
      }
      entered.countDown();
      await(release);
    }

    @Override
    void beforeAnalysisOutputActionForTest(boolean exactEngineGame) {
      (exactEngineGame ? exactAnalysisActions : ordinaryAnalysisActions).incrementAndGet();
      if (exactEngineGame || ordinaryAnalysisActionEntered == null) {
        return;
      }
      ordinaryAnalysisActionEntered.countDown();
      await(releaseOrdinaryAnalysisAction);
      Runnable afterRelease = ordinaryAnalysisActionAfterRelease;
      if (afterRelease != null) {
        afterRelease.run();
      }
    }

    @Override
    void afterStatefulOrdinaryPairAdmissionForTest() {
      CountDownLatch admitted = statefulOrdinaryPairAdmitted;
      if (admitted != null) {
        admitted.countDown();
      }
      CountDownLatch release = releaseStatefulOrdinaryPairAdmission;
      if (release != null) {
        await(release);
      }
    }

    @Override
    void afterCurrentStatefulOrdinaryAdmissionCheckForTest(
        String mutationKind, long admissionGeneration) {
      if (!blockNextStatefulOrdinaryPublication.compareAndSet(true, false)) {
        return;
      }
      statefulOrdinaryPublicationChecked.countDown();
      await(releaseStatefulOrdinaryPublication);
    }

    @Override
    void afterClearStateCommandForTest() {
      Runnable action = afterClearStateCommand;
      if (action != null) {
        action.run();
      }
    }

    @Override
    void dispatchStartupPostActionWorker(Runnable worker) {
      if (runStartupPostActionsInline) {
        worker.run();
        return;
      }
      if (startupPostWorkerEntered == null && startupPostCommandsEntered == null) {
        super.dispatchStartupPostActionWorker(worker);
        return;
      }
      startupPostWorker =
          new Thread(
              () -> {
                if (startupPostWorkerEntered != null) {
                  startupPostWorkerEntered.countDown();
                  await(releaseStartupPostWorker);
                }
                try {
                  worker.run();
                } catch (Throwable failure) {
                  startupPostWorkerFailure.set(failure);
                }
              },
              "blocked-engine-game-startup-post-action");
      startupPostWorker.setDaemon(true);
      startupPostWorker.start();
    }

    @Override
    void afterStartupPostActionCommandsForTest() {
      startupPostCommandsSent.incrementAndGet();
      if (startupPostCommandsEntered == null) {
        return;
      }
      startupPostCommandsEntered.countDown();
      await(releaseStartupPostCommands);
    }

    @Override
    public void notPondering() {}

    @Override
    public void maybeAjustPDA(BoardHistoryNode node) {
      maybeAdjustPdaCalls.incrementAndGet();
    }

    @Override
    void afterEngineGameResponseSettledForTest() {
      CountDownLatch entered = responseSettled;
      CountDownLatch release = releaseSettledResponse;
      if (entered == null || release == null) {
        return;
      }
      entered.countDown();
      await(release);
    }

    @Override
    long engineTuningSynchronizationTimeoutMillis() {
      return tuningTimeoutMillis;
    }

    @Override
    protected long engineGameCommandResponseTimeoutMillis() {
      return komiTimeoutMillis;
    }

    @Override
    ScheduledExecutorService engineGameCommandDeadlineScheduler() {
      ScheduledExecutorService deadlines = commandDeadlines;
      return deadlines != null ? deadlines : super.engineGameCommandDeadlineScheduler();
    }
  }

  private static final class TrackingFrame extends LizzieFrame {
    private AtomicInteger inputAttempts;
    private volatile boolean throwOnInputRestore;
    private volatile BoardHistoryNode displayNodeOverride;
    private AtomicInteger analysisRefreshRequests;
    private AtomicInteger analysisTitleUpdateRequests;

    @Override
    public boolean isInputRoutingInitialized() {
      return true;
    }

    @Override
    public void addInput(boolean shouldAdd) {
      inputAttempts.incrementAndGet();
      if (throwOnInputRestore) {
        throw new AssertionError("controlled input restoration failure");
      }
    }

    @Override
    public void updateTitle() {}

    @Override
    public void clearSelectImage() {}

    @Override
    public BoardHistoryNode getDisplayNode() {
      return displayNodeOverride != null
          ? displayNodeOverride
          : Lizzie.board.getHistory().getCurrentHistoryNode();
    }

    @Override
    public void requestAnalysisRefresh() {
      analysisRefreshRequests.incrementAndGet();
    }

    @Override
    public void requestAnalysisTitleUpdate() {
      analysisTitleUpdateRequests.incrementAndGet();
    }

    @Override
    public void refresh() {}
  }

  private static final class SilentMenu extends Menu {
    private SilentMenu() {}

    @Override
    public void setPdaAndWrn(double pda, double wrn) {
      // This fixture has no widgets; LizzieFrame still publishes the real config values.
    }

    @Override
    public void toggleEngineMenuStatus(boolean isPondering, boolean isThinking) {}

    @Override
    public void toggleDoubleMenuGameStatus() {}

    @Override
    public void updateMenuStatusForEngine() {}

    @Override
    public void updateEngineMenu() {}

    @Override
    public void applyEngineSwitchUiState(EngineManager.EngineSwitchUiSnapshot snapshot) {}

    @Override
    public void changeEngineIcon(int index, int mode) {}

    @Override
    public void changeEngineIcon2(int index, int mode) {}

    @Override
    public void changeicon(int index) {}

    @Override
    public void showPdaForEngine(Leelaz engine, boolean show) {}

    @Override
    public void showPdaForEngine(Leelaz engine, long primaryGeneration, boolean show) {}

    @Override
    public void setBtnRankMark() {}
  }

  private static final class TrackingToolbar extends BottomToolbar {
    private AtomicInteger enableAttempts;
    private volatile boolean controlsEnabled;

    @Override
    public void enableDisabelForEngineGame(boolean enable) {
      enableAttempts.incrementAndGet();
      controlsEnabled = enable;
    }
  }

  private static class RecordingBoard extends Board {
    AtomicInteger clearAfterMoveCalls;

    @Override
    public void clearAfterMove() {
      clearAfterMoveCalls.incrementAndGet();
    }
  }

  private static final class BlockingCommitBoard extends RecordingBoard {
    private CountDownLatch boardCommitted;
    private CountDownLatch releaseCommit;

    @Override
    public synchronized Board.EngineGameMoveCommit commitEngineGamePlace(
        BoardHistoryList expectedHistory,
        BoardHistoryNode expectedNode,
        boolean expectedBlackToPlay,
        int x,
        int y,
        Stone color,
        boolean noCapture,
        boolean canSuicidal,
        boolean newMoveNumberInBranch) {
      Board.EngineGameMoveCommit committed =
          super.commitEngineGamePlace(
              expectedHistory,
              expectedNode,
              expectedBlackToPlay,
              x,
              y,
              color,
              noCapture,
              canSuicidal,
              newMoveNumberInBranch);
      boardCommitted.countDown();
      await(releaseCommit);
      return committed;
    }
  }

  private static final class BlockingFirstWriteOutput extends ByteArrayOutputStream {
    private final CountDownLatch writeEntered = new CountDownLatch(1);
    private final CountDownLatch releaseWrite = new CountDownLatch(1);
    private final AtomicBoolean first = new AtomicBoolean(true);

    @Override
    public void write(int value) {
      if (first.compareAndSet(true, false)) {
        writeEntered.countDown();
        await(releaseWrite);
      }
      synchronized (this) {
        super.write(value);
      }
    }

    private synchronized String text() {
      return toString();
    }
  }

  private static final class ArmableBlockingWriteOutput extends ByteArrayOutputStream {
    private final CountDownLatch writeEntered = new CountDownLatch(1);
    private final CountDownLatch releaseWrite = new CountDownLatch(1);
    private final AtomicBoolean armed = new AtomicBoolean();
    private final AtomicBoolean blocked = new AtomicBoolean();

    private void arm() {
      armed.set(true);
    }

    @Override
    public void write(int value) {
      if (armed.get() && blocked.compareAndSet(false, true)) {
        writeEntered.countDown();
        await(releaseWrite);
      }
      synchronized (this) {
        super.write(value);
      }
    }

    private synchronized String text() {
      return toString();
    }
  }

  private static final class FlushFailingOutput extends ByteArrayOutputStream {
    @Override
    public synchronized void flush() throws IOException {
      throw new IOException("controlled flush failure after delegated bytes");
    }

    private synchronized String text() {
      return toString();
    }
  }

  /** Leaves a real command's flush blocked even when terminal cancellation interrupts its worker. */
  private static final class BlockingCommandFlushOutput extends ByteArrayOutputStream {
    private final String command;
    private final boolean blockWrite;
    private final CountDownLatch flushEntered = new CountDownLatch(1);
    private final CountDownLatch releaseFlush = new CountDownLatch(1);
    private final AtomicBoolean blocked = new AtomicBoolean();
    private volatile boolean armed;
    private volatile Runnable beforeBlockedCommand;
    private volatile boolean failAfterRelease;

    private BlockingCommandFlushOutput(String command) {
      this(command, false);
    }

    private BlockingCommandFlushOutput(String command, boolean blockWrite) {
      this.command = command;
      this.blockWrite = blockWrite;
    }

    private boolean matches(String text) {
      String last = text.stripTrailing();
      last = last.substring(last.lastIndexOf('\n') + 1).replaceFirst("^\\d+\\s+", "");
      return armed && (last.equals(command) || last.startsWith(command + " "));
    }

    @Override
    public void write(int value) {
      if (matches(toString() + (char) value)) {
        Runnable before = beforeBlockedCommand;
        beforeBlockedCommand = null;
        if (before != null) before.run();
        if (blockWrite && value == '\n') block();
      }
      super.write(value);
    }

    @Override
    public void flush() throws IOException {
      if (!blockWrite && matches(toString())) block();
      if (failAfterRelease && blocked.get()) throw new IOException("controlled late flush failure");
    }

    private void block() {
      if (!blocked.compareAndSet(false, true)) return;
      flushEntered.countDown();
      boolean interrupted = false;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      try {
        while (true) {
          try {
            assertTrue(releaseFlush.await(
                Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            return;
          } catch (InterruptedException ignored) {
            interrupted = true;
          }
        }
      } finally {
        if (interrupted) Thread.currentThread().interrupt();
      }
    }
  }

  private static final class ShutdownAfterFirstFlushOutput extends ByteArrayOutputStream {
    private final AtomicInteger flushes = new AtomicInteger();
    private volatile StateMachineLeelaz engine;

    private void arm(StateMachineLeelaz engine) {
      this.engine = engine;
    }

    @Override
    public synchronized void flush() {
      StateMachineLeelaz currentEngine = engine;
      if (currentEngine != null && flushes.incrementAndGet() == 1) {
        currentEngine.requestCurrentReaderShutdownForTest();
      }
    }

    private synchronized String text() {
      return toString();
    }
  }

  private static final class CloseReleasedWriteOutput extends ByteArrayOutputStream {
    private final CountDownLatch writeEntered = new CountDownLatch(1);
    private final CountDownLatch releaseWrite = new CountDownLatch(1);
    private final java.util.concurrent.atomic.AtomicBoolean first =
        new java.util.concurrent.atomic.AtomicBoolean(true);

    @Override
    public void write(int value) {
      blockFirstWrite();
      super.write(value);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) {
      blockFirstWrite();
      super.write(bytes, offset, length);
    }

    private void blockFirstWrite() {
      if (first.compareAndSet(true, false)) {
        writeEntered.countDown();
        await(releaseWrite);
      }
    }

    @Override
    public void close() {
      releaseWrite.countDown();
    }
  }

  private static final class CloseReleasedTransport implements EngineTransport {
    private final CloseReleasedWriteOutput output;
    private final AtomicInteger closeCount = new AtomicInteger();

    private CloseReleasedTransport(CloseReleasedWriteOutput output) {
      this.output = output;
    }

    @Override
    public void start() {}

    @Override
    public InputStream stdout() {
      return new ByteArrayInputStream(new byte[0]);
    }

    @Override
    public OutputStream stdin() {
      return output;
    }

    @Override
    public InputStream stderr() {
      return new ByteArrayInputStream(new byte[0]);
    }

    @Override
    public boolean isOpen() {
      return closeCount.get() == 0;
    }

    @Override
    public String description() {
      return "controlled close-released transport";
    }

    @Override
    public void close() {
      if (closeCount.incrementAndGet() == 1) {
        output.close();
      }
    }

    // Matches the final exact non-protocol EngineTransport API; harmless as an extra method on
    // this branch's older interface.
    public void abort() {
      close();
    }
  }

  private static final class ImmediateGenmoveResponseOutput extends ByteArrayOutputStream {
    private final AtomicInteger responses = new AtomicInteger();
    private final AtomicReference<Throwable> responseFailure = new AtomicReference<>();
    private volatile StateMachineLeelaz engine;
    private volatile String response;

    private void arm(StateMachineLeelaz engine, String response) {
      this.engine = engine;
      this.response = response;
    }

    @Override
    public synchronized void write(int value) {
      StateMachineLeelaz currentEngine = engine;
      String currentResponse = response;
      if (currentEngine != null
          && currentResponse != null
          && responses.compareAndSet(0, 1)) {
        try {
          currentEngine.parseEngineGameLineForTest(currentResponse);
        } catch (Throwable failure) {
          responseFailure.set(failure);
        }
      }
      super.write(value);
    }
  }

  private static final class ImmediateAnalysisTailOutput extends ByteArrayOutputStream {
    private final AtomicInteger tails = new AtomicInteger();
    private final AtomicReference<Throwable> tailFailure = new AtomicReference<>();
    private volatile StateMachineLeelaz engine;
    private volatile String line;

    private void arm(StateMachineLeelaz engine, String line) {
      this.engine = engine;
      this.line = line;
    }

    @Override
    public synchronized void write(int value) {
      StateMachineLeelaz currentEngine = engine;
      String currentLine = line;
      if (currentEngine != null && currentLine != null && tails.compareAndSet(0, 1)) {
        try {
          currentEngine.parseAnalysisLineForTest(currentLine);
        } catch (Throwable failure) {
          tailFailure.set(failure);
        }
      }
      super.write(value);
    }
  }

  private static final class ImmediateQueuedAnalysisOutput extends ByteArrayOutputStream {
    private final AtomicInteger enqueues = new AtomicInteger();
    private final AtomicReference<Throwable> enqueueFailure = new AtomicReference<>();
    private volatile StateMachineLeelaz engine;
    private volatile String successorCommand;

    private void arm(StateMachineLeelaz engine, String successorCommand) {
      this.engine = engine;
      this.successorCommand = successorCommand;
    }

    @Override
    public synchronized void write(int value) {
      StateMachineLeelaz currentEngine = engine;
      String currentSuccessor = successorCommand;
      if (currentEngine != null
          && currentSuccessor != null
          && enqueues.compareAndSet(0, 1)) {
        try {
          currentEngine.sendOrdinaryAnalysisCommandForTest(currentSuccessor);
        } catch (Throwable failure) {
          enqueueFailure.set(failure);
        }
      }
      super.write(value);
    }
  }

  private static final class SilentGtpConsole extends GtpConsolePane {
    private SilentGtpConsole() {
      super((Window) null);
    }

    @Override
    public void addCommandForEngineGame(
        String command, int commandNumber, String engineName, boolean isBlack) {}

    @Override
    public void addCommand(String command, int commandNumber, String engineName) {}
  }
}
