package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The owner of PRIMARY may take the engine selection to write a command, so a thread that holds the
 * selection must not wait for PRIMARY.
 */
class PrimarySelectionLockOrderTest {
  /** What another thread does while a restore owns PRIMARY. */
  enum Rival {
    /** The first engine is switched, as in the reported freeze. */
    INSTALL_PRIMARY,
    ROLL_BACK_PRIMARY,
    PUBLISH_PRIMARY,
    /** The change also owns the analysis fence, which every command of the restore needs. */
    CHANGE_UNDER_ANALYSIS_FENCE,
    /** A check under the selection that changes nothing. */
    CAPTURE_GENERATION,
    RUN_IF_PRIMARY
  }

  /** What the owner of PRIMARY does meanwhile. */
  enum Owner {
    POSITION_COMMAND,
    ANALYSIS_ADMISSION
  }

  @TempDir Path tempDir;

  static Stream<Arguments> cases() {
    return Arrays.stream(Rival.values())
        .flatMap(rival -> Arrays.stream(Owner.values()).map(owner -> Arguments.of(rival, owner)));
  }

  @ParameterizedTest
  @MethodSource("cases")
  void selectionHolderNeverBlocksTheOwnerOfPrimary(Rival rival, Owner owner) throws Exception {
    // A deadlock would keep both locks for the rest of the test run, so it gets its own process.
    Path output = tempDir.resolve("probe.log");
    Process child =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-ea",
                "-Djava.awt.headless=true",
                "-cp",
                System.getProperty("java.class.path"),
                Probe.class.getName(),
                rival.name(),
                owner.name(),
                tempDir.toString())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    try {
      assertTrue(child.waitFor(60, TimeUnit.SECONDS), () -> "probe hung: " + read(output));
      assertEquals(0, child.exitValue(), () -> read(output));
    } finally {
      child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void waitingForPrimaryUnderTheSelectionFailsEvenWithoutContention() throws Exception {
    Leelaz previous = Lizzie.leelaz;
    synchronized (selectionLock()) {
      assertTrue(EngineManager.holdsEngineSelection());
      assertThrows(AssertionError.class, () -> Lizzie.setPrimaryEngine(previous));
      assertThrows(AssertionError.class, Lizzie::awaitPrimaryEngine);
    }
    assertFalse(EngineManager.holdsEngineSelection());
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (java.io.IOException failure) {
      return failure.toString();
    }
  }

  private static Object selectionLock() throws ReflectiveOperationException {
    Field field = EngineManager.class.getDeclaredField("ENGINE_SELECTION_STATE_LOCK");
    field.setAccessible(true);
    return field.get(null);
  }

  public static final class Probe {
    public static void main(String[] args) {
      try {
        run(Rival.valueOf(args[0]), Owner.valueOf(args[1]), Path.of(args[2]));
        System.exit(0);
      } catch (Throwable failure) {
        failure.printStackTrace();
        System.exit(1);
      }
    }

    private static void run(Rival rival, Owner owner, Path directory) throws Exception {
      Lizzie.config = config(directory);
      ByteArrayOutputStream written = new ByteArrayOutputStream();
      Leelaz current = engine(written);
      Leelaz target = engine(new ByteArrayOutputStream());
      EngineManager manager = new EngineManager(List.of(current, target));
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(current);
      long generation = Lizzie.capturePrimaryEngineGeneration(current);
      Callable<Boolean> change = rivalAction(rival, manager, current, target, generation);

      CountDownLatch owned = new CountDownLatch(1);
      CountDownLatch write = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicReference<Boolean> changed = new AtomicReference<>();
      Thread restore =
          thread(
              "restore",
              failure,
              () ->
                  assertTrue(
                      Lizzie.runIfPrimaryEngine(
                          current,
                          generation,
                          () -> {
                            owned.countDown();
                            await(write);
                            if (owner == Owner.POSITION_COMMAND) {
                              current.sendCommandNoLeelaz2("play B D4");
                            } else {
                              assertEquals(
                                  true,
                                  EngineManager.callIfCurrentAnalysisSelection(
                                      current, null, null, () -> true));
                            }
                            // The engine must still be the first one after its own command.
                            assertEquals(current, Lizzie.leelaz);
                          })));
      Thread selector = thread("selector", failure, () -> changed.set(change.call()));
      // A switch is accepted by a change of the authority under the selection. Whoever has the
      // authority must not wait for PRIMARY then: neither a presentation nor the selector. The two
      // are separate threads, as each closes a cycle only while the other one goes on.
      Thread presentation =
          thread(
              "presentation",
              failure,
              () -> {
                var lease =
                    Lizzie.claimEngineAuthorityPresentation(
                        Lizzie.board, manager, current, generation);
                if (lease != null) lease.close();
              });
      Thread acceptance =
          thread(
              "acceptance",
              failure,
              () -> {
                synchronized (selectionLock()) {
                  Lizzie.runWithEngineAuthorityMutation(() -> null);
                }
              });
      restore.start();
      await(owned);
      selector.start();
      awaitSettled(selector);
      presentation.start();
      awaitSettled(presentation);
      acceptance.start();
      awaitSettled(acceptance);
      write.countDown();
      List<Thread> started = List.of(restore, selector, presentation, acceptance);
      for (Thread thread : started) thread.join(TimeUnit.SECONDS.toMillis(5));

      ThreadMXBean threads = ManagementFactory.getThreadMXBean();
      long[] deadlocked = threads.findDeadlockedThreads();
      if (deadlocked != null) {
        List<String> stacks = new ArrayList<>();
        for (ThreadInfo info : threads.getThreadInfo(deadlocked, true, true)) {
          stacks.add(info.getThreadName() + " waits for " + info.getLockName() + "\n  "
              + String.join("\n  ", Arrays.stream(info.getStackTrace()).limit(14)
                  .map(String::valueOf).toList()));
        }
        throw new AssertionError("DEADLOCK\n" + String.join("\n", stacks));
      }
      // The JVM does not count a wait for the readers of the authority as part of a deadlock.
      assertEquals(
          List.of(),
          started.stream().filter(Thread::isAlive).map(Thread::getName).toList(),
          "threads that did not finish");
      if (failure.get() != null) throw new AssertionError(failure.get());
      assertEquals(true, changed.get(), "the other thread's step was lost");
      assertEquals(
          owner == Owner.POSITION_COMMAND,
          written.toString(StandardCharsets.UTF_8).contains("play B D4"));
      Leelaz expected =
          switch (rival) {
            case INSTALL_PRIMARY, PUBLISH_PRIMARY, CHANGE_UNDER_ANALYSIS_FENCE -> target;
            case ROLL_BACK_PRIMARY -> null;
            default -> current;
          };
      assertEquals(expected, Lizzie.leelaz);
    }

    private static Callable<Boolean> rivalAction(
        Rival rival, EngineManager manager, Leelaz current, Leelaz target, long generation)
        throws ReflectiveOperationException {
      Object selection = selectionLock();
      return switch (rival) {
        case INSTALL_PRIMARY -> {
          Method install =
              Arrays.stream(EngineManager.class.getDeclaredMethods())
                  .filter(method -> method.getName().equals("installProvisionalEngineSelection"))
                  .findFirst()
                  .orElseThrow();
          install.setAccessible(true);
          yield () ->
              (Boolean) install.invoke(manager, manager.engineList, true, current, target, null);
        }
        case CHANGE_UNDER_ANALYSIS_FENCE -> {
          Field field =
              EngineManager.class.getDeclaredField("ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK");
          field.setAccessible(true);
          ReentrantLock fence = (ReentrantLock) field.get(null);
          Method change =
              EngineManager.class.getDeclaredMethod(
                  "changePrimarySelection", ReentrantLock.class, Supplier.class);
          change.setAccessible(true);
          Supplier<Boolean> step =
              () -> {
                assertTrue(fence.isHeldByCurrentThread());
                Lizzie.setPrimaryEngine(target);
                return true;
              };
          yield () -> (Boolean) change.invoke(null, fence, step);
        }
        case ROLL_BACK_PRIMARY -> {
          Method rollBack =
              EngineManager.class.getDeclaredMethod(
                  "rollbackPrimaryEngineSelection", Leelaz.class, Leelaz.class, int.class);
          rollBack.setAccessible(true);
          yield () -> {
            rollBack.invoke(null, current, null, -1);
            return true;
          };
        }
        case PUBLISH_PRIMARY -> {
          Method publish =
              EngineManager.class.getDeclaredMethod(
                  "publishPrimarySelectionState", Leelaz.class, int.class, boolean.class);
          publish.setAccessible(true);
          yield () -> {
            publish.invoke(null, target, 1, false);
            return true;
          };
        }
        case CAPTURE_GENERATION ->
            () -> {
              synchronized (selection) {
                return Lizzie.capturePrimaryEngineGeneration(current) == generation;
              }
            };
        case RUN_IF_PRIMARY ->
            () -> {
              synchronized (selection) {
                return Lizzie.runIfPrimaryEngine(current, generation, () -> {});
              }
            };
      };
    }

    private static Leelaz engine(ByteArrayOutputStream output) throws Exception {
      Leelaz engine = new Leelaz("");
      engine.installCommandOutputForTest(output);
      engine.started = engine.isLoaded = true;
      engine.isKatago = true;
      return engine;
    }

    private static Config config(Path directory) throws Exception {
      return ConfigTestHelper.createForTests(directory);
    }

    private interface Step {
      void run() throws Exception;
    }

    private static Thread thread(String name, AtomicReference<Throwable> failure, Step step) {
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
      return thread;
    }

    /** Either the thread has finished, or it waits for a lock. */
    private static void awaitSettled(Thread thread) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (thread.getState() != Thread.State.WAITING
          && thread.getState() != Thread.State.BLOCKED
          && thread.getState() != Thread.State.TERMINATED) {
        assertTrue(System.nanoTime() < deadline, thread.getName() + " is " + thread.getState());
        Thread.sleep(1);
      }
    }

    private static void await(CountDownLatch latch) {
      try {
        assertTrue(latch.await(10, TimeUnit.SECONDS));
      } catch (InterruptedException interrupted) {
        throw new AssertionError(interrupted);
      }
    }
  }
}
