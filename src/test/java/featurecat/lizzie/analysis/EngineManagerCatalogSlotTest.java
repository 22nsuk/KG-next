package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.web.WebBoardManager;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Remote recovery follows its engine when the catalog is reordered, and ends with its entry. */
class EngineManagerCatalogSlotTest {
  private static final String NAME = StartedCatalogEntry.NAME;

  @TempDir Path root;
  private final Leelaz previousPrimary = Lizzie.leelaz;
  private final Leelaz previousSecondary = Lizzie.leelaz2;
  private final Config previousConfig = Lizzie.config;
  private final Board previousBoard = Lizzie.board;
  private final LizzieFrame previousFrame = Lizzie.frame;
  private final JFontMenu previousEngineMenu = Menu.engineMenu;
  private RemoteEngine engine;
  private StartedCatalogEntry entry;

  @BeforeEach
  void disconnectTheSelectedRemoteEngine() throws Exception {
    Lizzie.config = ConfigTestHelper.createForTests(root);
    Lizzie.board = null;
    Menu.engineMenu = null;
    engine = new RemoteEngine();
    Lizzie.leelaz = engine;
    Lizzie.leelaz2 = null;
    entry = new StartedCatalogEntry(engine);
    // The reader clears this before it asks for the recovery, so the periodic check cannot help.
    engine.started = false;
  }

  @AfterEach
  void restore() {
    engine.recoveryCheck.release();
    engine.start.release();
    engine.reservation.release();
    entry.close();
    Lizzie.leelaz = previousPrimary;
    Lizzie.leelaz2 = previousSecondary;
    Lizzie.config = previousConfig;
    Lizzie.board = previousBoard;
    Lizzie.frame = previousFrame;
    Menu.engineMenu = previousEngineMenu;
  }

  @Test
  void disconnectAfterAReorderIsRecovered() throws Exception {
    entry.refresh("First", "Last", NAME);
    assertEquals(2, EngineManager.currentEngineNo);
    assertEquals(2, engine.currentEngineN());

    entry.manager.restartUnresponsiveRemoteEngine(engine);

    assertTrue(engine.restarted.await(5, TimeUnit.SECONDS), "the recovery must not be dropped");
    assertEquals(List.of(2), engine.startedIndexes);
    assertEquals(NAME, engine.currentEnginename);
  }

  @Test
  void reorderDuringTheRecoveryRestartsTheEntryAtItsNewNumber() throws Exception {
    engine.recoveryCheck.arm();
    entry.manager.restartUnresponsiveRemoteEngine(engine);
    engine.recoveryCheck.awaitEntered();

    entry.refresh("First", "Last", NAME);
    engine.recoveryCheck.release();

    assertTrue(engine.restarted.await(5, TimeUnit.SECONDS), "the recovery must not be dropped");
    assertEquals(List.of(2), engine.startedIndexes);
    assertEquals(NAME, engine.currentEnginename);
  }

  @Test
  void refreshJustBeforeTheStartReadsItsNameStillNamesTheSameEntry() throws Exception {
    engine.start.arm();
    entry.manager.restartUnresponsiveRemoteEngine(engine);
    engine.start.awaitEntered();

    entry.refresh(NAME, "Last");
    engine.start.release();

    assertTrue(engine.restarted.await(5, TimeUnit.SECONDS));
    assertEquals(List.of(1), engine.startedIndexes, "the start was given the number of its moment");
    assertEquals(NAME, engine.currentEnginename, "and that number is another entry's by now");
    assertEquals(0, engine.currentEngineN());
  }

  @Test
  void removingTheEntryCancelsItsPendingRecovery() throws Exception {
    engine.recoveryCheck.arm();
    entry.manager.restartUnresponsiveRemoteEngine(engine);
    engine.recoveryCheck.awaitEntered();

    entry.refresh("First", "Last");

    assertEquals(1, entry.manager.rebuilds, "the cancelled recovery let go of the engine");
    engine.recoveryCheck.release();
    await(() -> engine.canCheckAlive);
    assertEquals(List.of(), engine.startedIndexes);
    assertReleased();
  }

  @Test
  void removingTheEntryWhileItRestartsRebuildsOnceTheRestartHasEnded() throws Exception {
    engine.start.arm();
    entry.manager.restartUnresponsiveRemoteEngine(engine);
    engine.start.awaitEntered();

    entry.refresh("First", "Last");

    assertTrue(engine.forceQuits > 0, "the restart is stopped rather than awaited");
    assertEquals(0, entry.manager.rebuilds, "the restart still holds the engine");
    engine.start.release();
    await(() -> entry.manager.rebuilds == 1);
    assertReleased();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void removingTheSecondaryWhileItPreparesItsRestartCreatesNoProcessOrConnection(boolean remote)
      throws Exception {
    StartingEngine secondary = new StartingEngine(remote);
    Leelaz primary = useAsSecondary(secondary);
    secondary.preparation.arm();
    Restart restart = new Restart(secondary);
    secondary.preparation.awaitEntered();

    entry.refresh("First", "Last");
    secondary.preparation.release();

    restart.awaitCancelled();
    assertEquals(List.of(), secondary.connections, "a removed entry must not connect");
    assertNull(field(secondary, "process"), "a removed entry must not start its process");
    assertTrue(primary.isLoaded, "the restart had not reached the primary yet");
    assertReleased(secondary);
    assertReleased(primary);
  }

  @Test
  void removingTheSecondaryWhileItConnectsClosesTheNewConnection() throws Exception {
    StartingEngine secondary = new StartingEngine(true);
    Leelaz primary = useAsSecondary(secondary);
    // A cancellation finds this old connection until the new one is bound to its readers.
    secondary.startEngine(1);
    secondary.connection.arm();
    Restart restart = new Restart(secondary);
    secondary.connection.awaitEntered();

    entry.refresh("First", "Last");
    secondary.connection.release();

    restart.awaitCancelled();
    assertEquals(2, secondary.connections.size());
    assertFalse(secondary.connections.get(1).isOpen(), "it would outlive its entry");
    assertFalse(secondary.isStarted());
    assertTrue(primary.isLoaded, "the restart had not reached the primary yet");
    assertReleased(secondary);
    assertReleased(primary);
  }

  @Test
  void removingThePrimaryWhileTheSecondaryRestartsRebuildsOnceThatRestartLetsGo()
      throws Exception {
    Leelaz primary = useAsSecondary(engine);
    Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt();
    assertNotNull(attempt);
    assertNull(primary.beginEngineModeReservation(), "the restart holds the primary as its mirror");

    entry.refresh(NAME, "Last");

    assertEquals(0, entry.manager.rebuilds, "the restart still holds the primary");
    assertTrue(attempt.isPending(), "the secondary keeps its entry and its restart");
    attempt.close();
    await(() -> entry.manager.rebuilds == 1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFailedReconnectIsNotReportedForARemovedEntry(boolean removed) throws Exception {
    StartingEngine primary = new StartingEngine(true);
    useAsSecondary(engine);
    entry.close();
    Lizzie.leelaz = primary;
    Lizzie.leelaz2 = null;
    entry = new StartedCatalogEntry(primary);
    primary.connectionFailure = new IOException("refused");
    primary.connection.arm();
    Lizzie.engineStartupStatus.checking("engine.starting", "reconnect");
    try {
      Restart restart = new Restart(primary);
      primary.connection.awaitEntered();
      if (removed) entry.refresh("First", "Last");
      primary.connection.release();
      restart.thread.join(TimeUnit.SECONDS.toMillis(5));

      assertSame(primary.connectionFailure.getClass(), restart.end.getClass());
      assertEquals(
          removed ? EngineStartupStatus.State.CHECKING : EngineStartupStatus.State.START_FAILED,
          Lizzie.engineStartupStatus.snapshot().state,
          "the report also holds the restart, and so the rebuild, until it is closed");
    } finally {
      Lizzie.engineStartupStatus.ready();
    }
  }

  @Test
  void removingThePrimaryAsItsRestartReservesItIsNotLost() throws Exception {
    engine.reservation.arm();
    CompletableFuture<Leelaz.AutomaticRestartAttempt> attempt =
        CompletableFuture.supplyAsync(engine::beginAutomaticEngineRestartAttempt);
    engine.reservation.awaitEntered();

    entry.refresh("First", "Last");
    engine.reservation.release();

    assertNull(attempt.get(5, TimeUnit.SECONDS), "a removed entry must not restart");
    await(() -> entry.manager.rebuilds == 1);
    assertReleased();
  }

  @Test
  void removingTheSecondaryAsItsRestartReservesItLeavesThePrimaryUsable() throws Exception {
    Leelaz primary = useAsSecondary(engine);
    engine.reservation.arm();
    CompletableFuture<Leelaz.AutomaticRestartAttempt> attempt =
        CompletableFuture.supplyAsync(engine::beginAutomaticEngineRestartAttempt);
    engine.reservation.awaitEntered();

    entry.refresh("First", "Last");
    engine.reservation.release();

    Leelaz.AutomaticRestartAttempt restart = attempt.get(5, TimeUnit.SECONDS);
    if (restart != null) assertThrows(IllegalStateException.class, restart::restartClosedEngine);
    assertEquals(List.of(), engine.startedIndexes);
    assertTrue(primary.isLoaded, "the restart had not reached the primary yet");
    assertReleased(engine);
    assertReleased(primary);
  }

  @Test
  void removingThePrimaryWhileAnotherModeHoldsItRebuildsOnceThatModeEnds() throws Exception {
    Leelaz.EngineModeReservation mode = engine.beginEngineModeReservation();

    entry.refresh("First", "Last");

    assertEquals(0, entry.manager.rebuilds);
    mode.close();
    await(() -> entry.manager.rebuilds == 1);
  }

  @Test
  void closingTheEntryWaitsForItsRunningRebuild() throws Exception {
    Leelaz.EngineModeReservation mode = engine.beginEngineModeReservation();
    entry.refresh("First", "Last");
    engine.reservation.arm();
    mode.close();
    engine.reservation.awaitEntered();

    Thread closing = new Thread(entry::close);
    closing.start();
    await(() -> closing.getState() == Thread.State.WAITING || !closing.isAlive());
    boolean waits = closing.isAlive();
    engine.reservation.release();
    closing.join(TimeUnit.SECONDS.toMillis(5));

    assertTrue(waits, "the rebuild could reserve the next test's engine");
    assertFalse(closing.isAlive());
    assertEquals(1, entry.manager.rebuilds);
  }

  @Test
  void anEngineGameDoesNotTakeNumbersWhileTheSavedListWaitsForThePrimary() throws Exception {
    EngineGamePlan firstAgainstLast = EngineGamePlans.harness(0, 2, false);
    Leelaz.EngineModeReservation mode = engine.beginEngineModeReservation();
    try {
      entry.refresh("First", "Last");
      assertNull(
          EngineManager.beginEngineGameTransaction(entry.manager, firstAgainstLast, null, true));

      entry.refresh("First", NAME, "Last");
      assertNotNull(
          EngineManager.beginEngineGameTransaction(entry.manager, firstAgainstLast, null, true));
    } finally {
      EngineManager.resetEngineGameTransactionStateForTest();
      mode.close();
    }
  }

  @Test
  void removingThePrimaryDuringAWebTrialRebuildsOnceTheTrialEnds() throws Exception {
    WebBoardManager previousWeb = Lizzie.webBoardManager;
    WebBoardManager web = new WebBoardManager();
    Lizzie.webBoardManager = web;
    try {
      BoardHistoryNode anchor = new BoardHistoryList(BoardData.empty(19, 19)).getStart();
      assertTrue(web.enterTrial("client", anchor));

      entry.refresh("First", "Last");

      assertEquals(0, entry.manager.rebuilds);
      web.exitTrial("client");
      await(() -> entry.manager.rebuilds == 1);
    } finally {
      web.forceExitTrial();
      Lizzie.webBoardManager = previousWeb;
    }
  }

  @Test
  void anEntryThatReturnsBeforeTheRebuildRestartsAgain() throws Exception {
    Leelaz.EngineModeReservation mode = engine.beginEngineModeReservation();
    entry.refresh("First", "Last");

    entry.refresh("First", NAME, "Last");
    mode.close();
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(0, entry.manager.rebuilds, "the entry is in the saved catalog again");
    Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt();
    assertNotNull(attempt);
    attempt.close();
  }

  @Test
  void anEndedRestartIsNotRetained() throws Exception {
    Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt();
    Object restart = field(attempt, "operation");
    Object claim = field(restart, "completionClaim");
    assertSame(claim, field(engine, "lifecycleCompletionClaim"));

    attempt.close();

    for (Field field : Leelaz.class.getDeclaredFields()) {
      if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
      Object held = field(engine, field.getName());
      assertFalse(
          held == restart || held == claim,
          () -> field.getName() + " would keep the last board and its restore data");
    }
  }

  private static Object field(Object owner, String name) throws Exception {
    Class<?> type = owner instanceof Leelaz ? Leelaz.class : owner.getClass();
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(owner);
  }

  /** Reopens the catalog with {@code secondary} beside a loaded primary, which is returned. */
  private Leelaz useAsSecondary(Leelaz secondary) throws Exception {
    entry.close();
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    unsafe.setAccessible(true);
    // A start only reads its flags; a constructed frame would need a display.
    Lizzie.frame =
        (LizzieFrame) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(LizzieFrame.class);
    Lizzie.leelaz = null;
    Lizzie.leelaz2 = secondary;
    entry = new StartedCatalogEntry(secondary);
    Lizzie.leelaz.isLoaded = true;
    return Lizzie.leelaz;
  }

  private void assertReleased() {
    assertReleased(engine);
  }

  private static void assertReleased(Leelaz engine) {
    Leelaz.EngineModeReservation reservation = engine.beginEngineModeReservation();
    assertNotNull(reservation, "the recovery released every reservation");
    reservation.close();
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
    assertTrue(condition.getAsBoolean(), "the recovery thread did not settle");
  }

  /** One automatic restart on its own thread, as the INT8 and OpenCL recoveries run it. */
  private static final class Restart {
    private final CountDownLatch completed = new CountDownLatch(1);
    private final Thread thread;
    private volatile Throwable end;

    private Restart(Leelaz engine) {
      Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt();
      assertNotNull(attempt);
      thread =
          new Thread(
              () -> {
                try {
                  attempt.restartClosedEngine(completed::countDown);
                } catch (Throwable thrown) {
                  end = thrown;
                  attempt.close();
                }
              });
      thread.start();
    }

    private void awaitCancelled() throws InterruptedException {
      assertTrue(completed.await(5, TimeUnit.SECONDS), "the restart did not settle");
      thread.join(TimeUnit.SECONDS.toMillis(5));
      assertNotNull(end);
      assertEquals("The engine's catalog entry was removed", end.getMessage(), end::toString);
    }
  }

  /** Holds one thread at a boundary of the recovery, once. */
  private static final class Gate {
    private volatile boolean armed;
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    void arm() {
      armed = true;
    }

    void pass() {
      if (!armed) return;
      entered.countDown();
      try {
        assertTrue(released.await(5, TimeUnit.SECONDS), "the gate was never released");
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }

    void awaitEntered() throws InterruptedException {
      assertTrue(entered.await(5, TimeUnit.SECONDS), "the recovery did not reach the gate");
    }

    void release() {
      released.countDown();
    }
  }

  /** An engine that runs the product's own start, up to its connection or process. */
  private static final class StartingEngine extends Leelaz {
    private final Gate preparation = new Gate();
    private final Gate connection = new Gate();
    private final List<EngineTransport> connections = new CopyOnWriteArrayList<>();
    private volatile IOException connectionFailure;

    private StartingEngine(boolean remote) throws IOException {
      super(
          remote
              ? "remote-compute://controlled"
              : ProcessHandle.current().info().command().orElseThrow() + " -version");
      useRemoteCompute = remote;
    }

    @Override
    public String getEngineName(int index) {
      preparation.pass();
      return super.getEngineName(index);
    }

    @Override
    protected EngineTransport createRemoteTransport() {
      return new EngineTransport() {
        private final CountDownLatch disconnected = new CountDownLatch(1);

        /** Says nothing until the connection is closed. */
        private final InputStream silence =
            new InputStream() {
              @Override
              public int read() throws IOException {
                try {
                  disconnected.await();
                } catch (InterruptedException interrupted) {
                  throw new InterruptedIOException();
                }
                return -1;
              }
            };

        @Override
        public void start() throws IOException {
          connections.add(this);
          connection.pass();
          if (connectionFailure != null) throw connectionFailure;
        }

        @Override
        public InputStream stdout() {
          return silence;
        }

        @Override
        public OutputStream stdin() {
          return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream stderr() {
          return silence;
        }

        @Override
        public boolean isOpen() {
          return disconnected.getCount() > 0;
        }

        @Override
        public String description() {
          return "controlled";
        }

        @Override
        public void abort() {
          disconnected.countDown();
        }

        @Override
        public void close() {
          disconnected.countDown();
        }
      };
    }
  }

  /** A remote engine whose transport is gone and whose restarts never become ready. */
  private static final class RemoteEngine extends Leelaz {
    private final List<Integer> startedIndexes = new CopyOnWriteArrayList<>();
    private final CountDownLatch restarted = new CountDownLatch(1);
    private final Gate recoveryCheck = new Gate();
    private final Gate start = new Gate();
    /** Between the reservation of a restart and its completion claim. */
    private final Gate reservation = new Gate();
    private volatile int forceQuits;

    private RemoteEngine() throws IOException {
      super("remote");
      useRemoteCompute = true;
    }

    @Override
    public boolean isProcessDead() {
      if (Thread.currentThread().getName().equals("lizzie-remote-engine-restart")) {
        recoveryCheck.pass();
      }
      return true;
    }

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      ExclusiveGtpLifecycleReservation reserved =
          super.beginExclusiveGtpLifecycleReservation(owner);
      if (reserved != null) reservation.pass();
      return reserved;
    }

    @Override
    public void normalQuit() {}

    @Override
    public void forceQuit() {
      forceQuits++;
    }

    @Override
    public void startEngine(int index) {
      start.pass();
      startedIndexes.add(index);
      getEngineName(index);
      restarted.countDown();
    }
  }
}
