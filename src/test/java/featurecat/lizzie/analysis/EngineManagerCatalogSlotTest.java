package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.rules.Board;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Remote recovery follows its engine when the catalog is reordered, and ends with its entry. */
class EngineManagerCatalogSlotTest {
  private static final String NAME = StartedCatalogEntry.NAME;

  @TempDir Path root;
  private final Leelaz previousPrimary = Lizzie.leelaz;
  private final Leelaz previousSecondary = Lizzie.leelaz2;
  private final Config previousConfig = Lizzie.config;
  private final Board previousBoard = Lizzie.board;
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
    entry.close();
    Lizzie.leelaz = previousPrimary;
    Lizzie.leelaz2 = previousSecondary;
    Lizzie.config = previousConfig;
    Lizzie.board = previousBoard;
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

    assertEquals(1, entry.manager.rebuilds);
    assertTrue(entry.manager.primaryFreeAtRebuild, "the cancelled recovery let go of the engine");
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

    assertEquals(1, engine.forceQuits, "the restart is stopped rather than awaited");
    assertEquals(0, entry.manager.rebuilds, "the restart still holds the engine");
    engine.start.release();
    await(() -> entry.manager.rebuilds == 1);
    assertTrue(entry.manager.primaryFreeAtRebuild);
    assertReleased();
  }

  private void assertReleased() {
    Leelaz.EngineModeReservation reservation = engine.beginEngineModeReservation();
    assertNotNull(reservation, "the recovery released every reservation");
    reservation.close();
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
    assertTrue(condition.getAsBoolean(), "the recovery thread did not settle");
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

  /** A remote engine whose transport is gone and whose restarts never become ready. */
  private static final class RemoteEngine extends Leelaz {
    private final List<Integer> startedIndexes = new CopyOnWriteArrayList<>();
    private final CountDownLatch restarted = new CountDownLatch(1);
    private final Gate recoveryCheck = new Gate();
    private final Gate start = new Gate();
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
