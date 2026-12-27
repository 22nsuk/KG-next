package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A restore led by one engine also sends commands to the other one. While it waits for the lock of
 * the leading engine it must hold no lock that the owner of that lock may take next: the queue of
 * either engine, or the arbitration lock of an engine that comes later in the order.
 */
class LeelazRestoreLockOrderTest {
  private static final long LIMIT_SECONDS = 10L;

  /** Where the other engine checks the restore under a lock of its own. */
  enum Way {
    COMMAND,
    /** Commands that change the state of the engine are admitted together. */
    STATEFUL_COMMANDS,
    /** A start or restart owns both engines, so a command is first asked if it belongs to it. */
    CHECK_DURING_COMPLETION
  }

  private Config previousConfig;
  private LizzieFrame previousFrame;
  private Leelaz previousPrimary;
  private Leelaz previousSecondary;

  @BeforeEach
  void setUp() throws Exception {
    previousConfig = Lizzie.config;
    previousFrame = Lizzie.frame;
    previousPrimary = Lizzie.leelaz;
    previousSecondary = Lizzie.leelaz2;
    Lizzie.config = RulesLayerTestHarness.allocate(Config.class);
    Lizzie.config.extraMode = ExtraMode.Normal;
    Lizzie.frame = RulesLayerTestHarness.allocate(LizzieFrame.class);
    Lizzie.leelaz = null;
    Lizzie.leelaz2 = null;
  }

  @AfterEach
  void tearDown() {
    Lizzie.config = previousConfig;
    Lizzie.frame = previousFrame;
    Lizzie.leelaz = previousPrimary;
    Lizzie.leelaz2 = previousSecondary;
  }

  @ParameterizedTest
  @CsvSource({
    "COMMAND, true",
    "COMMAND, false",
    "STATEFUL_COMMANDS, true",
    "STATEFUL_COMMANDS, false",
    "CHECK_DURING_COMPLETION, true",
    "CHECK_DURING_COMPLETION, false"
  })
  void aRestoreWaitsForTheLeadingEngineWithoutLocksThatComeLater(Way way, boolean leaderIsFirst)
      throws Exception {
    Leelaz older = new Leelaz("");
    Leelaz newer = new Leelaz("");
    Leelaz leader = leaderIsFirst ? older : newer;
    Leelaz other = leaderIsFirst ? newer : older;
    leader.installFreshCommandOutputForTest(new ByteArrayOutputStream());
    ByteArrayOutputStream written = new ByteArrayOutputStream();
    other.installFreshCommandOutputForTest(written);
    Lizzie.leelaz = leader;

    Object owner = null;
    if (way == Way.CHECK_DURING_COMPLETION) {
      owner = new Object();
      assertNotNull(leader.tryBeginLifecycleCompletion(owner, other));
    }
    Leelaz.ExactSnapshotRestoreAdmission admission =
        leader.captureExactSnapshotRestoreAdmission(
            owner == null
                ? Leelaz.ExactSnapshotRestoreOwner.ORDINARY
                : Leelaz.ExactSnapshotRestoreOwner.LIFECYCLE,
            owner,
            other);
    Object leaderLock = lock(leader, "engineArbitrationLock");
    Object otherLock = lock(other, "engineArbitrationLock");
    Object otherQueue = lock(other, "commandQueue");

    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread holder =
        start(
            "holder of the leading engine",
            failure,
            () -> {
              synchronized (leaderLock) {
                held.countDown();
                release.await(4 * LIMIT_SECONDS, TimeUnit.SECONDS);
              }
            });
    List<Thread> threads = new ArrayList<>(List.of(holder));
    boolean waits;
    boolean queueIsFree;
    boolean lockIsFree;
    try {
      assertTrue(held.await(LIMIT_SECONDS, TimeUnit.SECONDS));
      Thread restore =
          start(
              "restore",
              failure,
              () ->
                  other.withExactSnapshotRestoreAdmission(
                      admission,
                      () -> {
                        switch (way) {
                          case COMMAND -> other.sendCommandNoLeelaz2("play B D4");
                          case STATEFUL_COMMANDS -> other.syncKomiForCurrentGame(5.5);
                          case CHECK_DURING_COMPLETION ->
                              assertEquals(false, isRejectedDuringCompletion(other));
                        }
                      }));
      threads.add(restore);
      waits = awaitBlockedBy(restore, holder);
      queueIsFree = canBeTaken(otherQueue, failure, threads);
      lockIsFree = canBeTaken(otherLock, failure, threads);
    } finally {
      release.countDown();
      for (Thread thread : threads) thread.join(TimeUnit.SECONDS.toMillis(LIMIT_SECONDS));
    }

    assertTrue(waits, "the restore did not come to wait for the leading engine");
    assertTrue(queueIsFree, "the restore waits with the queue of the other engine");
    if (leaderIsFirst) {
      assertTrue(lockIsFree, "the restore waits with the lock of an engine that comes later");
    }
    for (Thread thread : threads) assertFalse(thread.isAlive(), thread.getName());
    assertEquals(null, failure.get());
    assertEquals(
        switch (way) {
          case COMMAND -> "play B D4\n";
          case STATEFUL_COMMANDS -> "komi 5.5\n";
          case CHECK_DURING_COMPLETION -> "";
        },
        written.toString(StandardCharsets.UTF_8).replaceAll("(?m)^\\d+ ", ""));
  }

  private interface Step {
    void run() throws Exception;
  }

  private static Thread start(String name, AtomicReference<Throwable> failure, Step step) {
    Thread thread =
        new Thread(
            () -> {
              try {
                step.run();
              } catch (Throwable thrown) {
                failure.compareAndSet(null, thrown);
              }
            },
            name);
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  private static boolean awaitBlockedBy(Thread waiting, Thread holder) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
    while (System.nanoTime() < deadline && waiting.isAlive()) {
      ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(waiting.threadId());
      if (info != null
          && info.getThreadState() == Thread.State.BLOCKED
          && info.getLockOwnerId() == holder.threadId()) {
        return true;
      }
      Thread.sleep(5L);
    }
    return false;
  }

  /** Whether a third thread gets the lock while the restore waits. */
  private static boolean canBeTaken(
      Object lock, AtomicReference<Throwable> failure, List<Thread> threads) throws Exception {
    CountDownLatch taken = new CountDownLatch(1);
    threads.add(
        start(
            "third thread",
            failure,
            () -> {
              synchronized (lock) {
                taken.countDown();
              }
            }));
    return taken.await(2L, TimeUnit.SECONDS);
  }

  private static Object isRejectedDuringCompletion(Leelaz engine) {
    try {
      Method method =
          Leelaz.class.getDeclaredMethod(
              "shouldRejectCommandDuringLifecycleCompletion", String.class);
      method.setAccessible(true);
      return method.invoke(engine, "play B D4");
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static Object lock(Leelaz engine, String name) throws Exception {
    Method method = Leelaz.class.getDeclaredMethod(name);
    method.setAccessible(true);
    return method.invoke(engine);
  }
}
