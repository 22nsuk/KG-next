package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.enginegame.EngineGamePlans;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.EngineCountDown;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.Stone;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The owner of PRIMARY may take the engine selection to write a command, so a thread that holds the
 * selection must not wait for PRIMARY. The owner itself must not wait for a lock whose holder may
 * need PRIMARY, and nobody waits for the authority while holding the selection.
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

  /** What another thread holds while it needs a lock that a second thread may own. */
  enum Holder {
    /** The reader plays a move for the engine from inside the analysis fence. */
    ANALYSIS_FENCE,
    /** A move of an engine game is committed under the lock of the game. */
    GAME,
    /** A finished game changes PRIMARY under the lock of its window, which the next one needs. */
    GAME_WINDOW,
    /** The answer to a manual request is played while its presentation keeps the authority. */
    PRESENTATION,
    /** The reader plays a move from inside the analysis fence while another thread has the board. */
    ANALYSIS_FENCE_FOR_THE_BOARD,
    /** The dispatcher owns PRIMARY and goes on to a request for a move, which needs the board. */
    DISPATCHER
  }

  /** How PRIMARY changes after a restore was admitted and before its commands are written. */
  enum Change {
    NONE,
    AWAY,
    AWAY_AND_BACK
  }

  /** How the board is sent to the engine. */
  enum Restore {
    ROOT_REPLAY,
    EXACT_SNAPSHOT
  }

  /** Why the restore cannot write its commands itself. */
  enum Obstacle {
    ANALYSIS_FENCE,
    /** A game turns the breadth off, which waits for an answer and keeps its place in front. */
    BREADTH_OF_A_GAME
  }

  @TempDir Path tempDir;

  static Stream<Arguments> cases() {
    return Arrays.stream(Rival.values())
        .flatMap(rival -> Arrays.stream(Owner.values()).map(owner -> Arguments.of(rival, owner)));
  }

  @ParameterizedTest
  @MethodSource("cases")
  void selectionHolderNeverBlocksTheOwnerOfPrimary(Rival rival, Owner owner) throws Exception {
    probe(rival.name(), owner.name());
  }

  @ParameterizedTest
  @EnumSource(Holder.class)
  void theHolderOfAnOuterLockGetsPastTheOtherThread(Holder holder) throws Exception {
    probe(holder.name());
  }

  static Stream<Arguments> restores() {
    return Arrays.stream(Restore.values())
        .flatMap(
            restore ->
                Arrays.stream(Change.values())
                    .flatMap(
                        change ->
                            Arrays.stream(Obstacle.values())
                                .map(obstacle -> Arguments.of(restore, change, obstacle))));
  }

  @ParameterizedTest
  @MethodSource("restores")
  void aRestoreLeftToTheDispatcherIsWrittenOnlyForItsOwnSelection(
      Restore restore, Change change, Obstacle obstacle) throws Exception {
    probe(restore.name(), change.name(), obstacle.name());
  }

  private void probe(String... step) throws Exception {
    // A deadlock would keep both locks for the rest of the test run, so it gets its own process.
    Path output = tempDir.resolve("probe.log");
    List<String> command =
        new ArrayList<>(
            List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-ea",
                "-Djava.awt.headless=true",
                "-cp",
                System.getProperty("java.class.path"),
                Probe.class.getName(),
                tempDir.toString()));
    command.addAll(List.of(step));
    Process child =
        new ProcessBuilder(command)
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

  @Test
  void waitingInTheWrongOrderFailsEvenWithoutContention() throws Exception {
    Leelaz primary = Lizzie.leelaz;
    long generation = Lizzie.capturePrimaryEngineGeneration(primary);
    for (String outer :
        List.of("ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK", "ENGINE_GAME_UI_MUTATION_LOCK")) {
      ReentrantLock lock = lock(outer);
      assertThrows(
          AssertionError.class,
          () -> Lizzie.runIfPrimaryEngine(primary, generation, lock::lock),
          outer);
      assertFalse(lock.isHeldByCurrentThread(), outer);
      Board previous = Lizzie.board;
      Lizzie.board = RulesLayerTestHarness.allocate(Board.class);
      try {
        synchronized (Lizzie.board) {
          assertThrows(AssertionError.class, lock::lock, outer);
        }
      } finally {
        Lizzie.board = previous;
      }
      assertFalse(lock.isHeldByCurrentThread(), outer);
    }
    synchronized (selectionLock()) {
      assertThrows(
          AssertionError.class, () -> Lizzie.runWithEngineAuthorityMutation(() -> null));
    }
  }

  private static ReentrantLock lock(String name) throws ReflectiveOperationException {
    Field field = EngineManager.class.getDeclaredField(name);
    field.setAccessible(true);
    return (ReentrantLock) field.get(null);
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
    private static final String ASK_BREADTH = "kata-get-param analysisWideRootNoise";
    private static final String BEHIND_THE_RESTORE = "protocol_version";

    public static void main(String[] args) {
      try {
        if (args.length == 2) run(Holder.valueOf(args[1]), Path.of(args[0]));
        else if (args.length == 4)
          run(
              Restore.valueOf(args[1]),
              Change.valueOf(args[2]),
              Obstacle.valueOf(args[3]),
              Path.of(args[0]));
        else run(Rival.valueOf(args[1]), Owner.valueOf(args[2]), Path.of(args[0]));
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
              () -> changeEngineAuthority(() -> null));
      restore.start();
      await(owned);
      selector.start();
      awaitSettled(selector);
      presentation.start();
      awaitSettled(presentation);
      acceptance.start();
      awaitSettled(acceptance);
      write.countDown();
      join(failure, restore, selector, presentation, acceptance);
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

    private static void run(Holder holder, Path directory) throws Exception {
      boolean needsBoard =
          holder == Holder.ANALYSIS_FENCE_FOR_THE_BOARD || holder == Holder.DISPATCHER;
      if (needsBoard) {
        // The process ends with the test, so nothing has to be put back.
        RulesLayerTestHarness.open(19);
        EngineManager.isEmpty = false;
      }
      Lizzie.config = config(directory);
      CountDownLatch analyzing = new CountDownLatch(1);
      CountDownLatch mayAnalyze = new CountDownLatch(1);
      ByteArrayOutputStream written =
          new ByteArrayOutputStream() {
            @Override
            public void flush() {
              if (toString(StandardCharsets.UTF_8).contains("lz-analyze")) {
                analyzing.countDown();
                await(mayAnalyze);
              }
            }
          };
      Leelaz current = engine(written);
      Leelaz target = engine(new ByteArrayOutputStream());
      EngineManager manager = new EngineManager(List.of(current, target));
      Lizzie.engineManager = manager;
      Lizzie.setPrimaryEngine(current);
      long generation = Lizzie.capturePrimaryEngineGeneration(current);
      EngineManager.EngineGameOwnerTransaction game =
          holder == Holder.GAME
              ? EngineManager.beginEngineGameTransaction(
                  manager, EngineGamePlans.harness(0, 1, true), null, true)
              : null;
      assertEquals(holder == Holder.GAME, game != null);
      // Every command of a game is shown in the console once it is written.
      if (game != null) Lizzie.gtpConsole = silentConsole();

      CountDownLatch owned = new CountDownLatch(1);
      CountDownLatch goOn = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      if (needsBoard) {
        // The request for a move is then a plain "genmove".
        current.isKatago = false;
        Thread player =
            thread(
                "player",
                failure,
                () -> {
                  synchronized (Lizzie.board) {
                    owned.countDown();
                    await(goOn);
                    if (holder == Holder.DISPATCHER) {
                      Lizzie.capturePrimaryEngineGeneration(current);
                    } else {
                      current.playMove(Stone.BLACK, "D4");
                      current.playMove(Stone.WHITE, "Q16");
                    }
                  }
                });
        if (holder == Holder.DISPATCHER) {
          // The request has seen which engine is the first one, but is not in the queue yet.
          Lizzie.frame.isPlayingAgainstLeelaz = true;
          LateCountDown countDown = RulesLayerTestHarness.allocate(LateCountDown.class);
          countDown.asked = new CountDownLatch(1);
          countDown.analyzing = analyzing;
          manager.playingAgainstHumanEngineCountDown = countDown;
          Thread request =
              thread("request", failure, () -> assertTrue(current.genmove("W", true)));
          request.start();
          await(countDown.asked);
          holding(
              lock("ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK"),
              () -> {
                Thread restore =
                    thread(
                        "restore",
                        failure,
                        () ->
                            assertTrue(
                                Lizzie.runIfPrimaryEngine(
                                    current,
                                    generation,
                                    () -> current.sendCommandNoLeelaz2("lz-analyze 10"))));
                restore.start();
                join(failure, restore);
              });
          // The dispatcher writes the analysis now, so it goes on to what is asked for meanwhile.
          join(failure, request);
          player.start();
          await(owned);
          mayAnalyze.countDown();
          awaitBlockedDispatcher();
          goOn.countDown();
          join(failure, player);
          awaitWritten(written, "genmove W");
          return;
        }
        Thread reader =
            thread(
                "reader",
                failure,
                () ->
                    assertTrue(
                        EngineManager.runIfNoActiveEngineGameAnalysisOutput(
                            () -> Lizzie.board.isEngineAlignmentPending())));
        player.start();
        await(owned);
        reader.start();
        awaitSettled(reader);
        goOn.countDown();
        join(failure, player, reader);
        awaitWritten(written, "play W Q16");
        String moves = written.toString(StandardCharsets.UTF_8);
        assertTrue(moves.contains("play B D4"), moves);
        assertTrue(moves.indexOf("play B D4") < moves.indexOf("play W Q16"), moves);
        return;
      }
      if (holder == Holder.PRESENTATION) {
        Thread answer =
            thread(
                "answer",
                failure,
                () -> {
                  try (var lease =
                      Lizzie.claimEngineAuthorityPresentation(
                          Lizzie.board, manager, current, generation)) {
                    assertTrue(lease != null);
                    owned.countDown();
                    await(goOn);
                    EngineManager.hasActiveEngineGameTransaction();
                  }
                });
        AtomicReference<Object> accepted = new AtomicReference<>();
        Thread acceptance =
            thread("switch", failure, () -> accepted.set(beginSwitch(manager, target)));
        answer.start();
        await(owned);
        acceptance.start();
        awaitSettled(acceptance);
        goOn.countDown();
        join(failure, answer, acceptance);
        assertTrue(accepted.get() != null, "the switch was lost");
        return;
      }

      Runnable commands =
          () -> {
            current.sendCommandNoLeelaz2("play B D4");
            current.sendCommandNoLeelaz2("play W Q16");
          };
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
                            await(goOn);
                            if (game == null) commands.run();
                            else EngineManager.runEngineGameIoStepForTest(game, commands);
                          })));
      Step needsPrimary = () -> Lizzie.capturePrimaryEngineGeneration(current);
      List<Thread> others =
          switch (holder) {
            case ANALYSIS_FENCE ->
                List.of(
                    thread(
                        "reader",
                        failure,
                        () ->
                            assertTrue(
                                EngineManager.runIfNoActiveEngineGameAnalysisOutput(
                                    () -> Lizzie.capturePrimaryEngineGeneration(current)))));
            case GAME ->
                List.of(thread("move", failure, () -> holding(game.mutationLock, needsPrimary)));
            default ->
                List.of(
                    thread(
                        "finished game",
                        failure,
                        () ->
                            holding(
                                lock("ENGINE_GAME_UI_MUTATION_LOCK"),
                                () -> Lizzie.setPrimaryEngine(target))),
                    thread(
                        "next game",
                        failure,
                        () ->
                            holding(
                                lock("ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK"),
                                () -> holding(lock("ENGINE_GAME_UI_MUTATION_LOCK"), () -> {}))));
          };
      restore.start();
      await(owned);
      for (Thread other : others) {
        other.start();
        awaitSettled(other);
      }
      goOn.countDown();
      List<Thread> all = new ArrayList<>(others);
      all.add(restore);
      join(failure, all.toArray(Thread[]::new));
      // PRIMARY changed before the dispatcher could write, so the engine must not get the moves.
      boolean dropped = holder == Holder.GAME_WINDOW;
      if (dropped) current.sendCommandNoLeelaz2("name");
      // The dispatcher may still be writing what the owner of PRIMARY left to it.
      awaitWritten(written, dropped ? "name" : "play W Q16");
      String lines = written.toString(StandardCharsets.UTF_8);
      if (dropped) {
        assertFalse(lines.contains("play"), lines);
        return;
      }
      assertTrue(lines.contains("play B D4"), lines);
      assertTrue(lines.indexOf("play B D4") < lines.indexOf("play W Q16"), lines);
    }

    private static void run(Restore kind, Change change, Obstacle obstacle, Path directory)
        throws Exception {
      // The process ends with the test, so nothing has to be put back.
      RulesLayerTestHarness.open(19);
      EngineManager.isEmpty = false;
      Lizzie.config = config(directory);
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Leelaz current = engine(new ByteArrayOutputStream());
      Leelaz mirror = engine(new ByteArrayOutputStream());
      ExactSnapshotRestoreProtocolFixture.Transport written = answering(current);
      ExactSnapshotRestoreProtocolFixture.Transport mirrored = answering(mirror);
      Leelaz target = engine(new ByteArrayOutputStream());
      Lizzie.engineManager = new EngineManager(List.of(current, target, mirror));
      Lizzie.setPrimaryEngine(current);
      Lizzie.leelaz2 = mirror;
      Board board = Lizzie.board;
      if (kind == Restore.EXACT_SNAPSHOT) {
        BoardData root = board.getHistory().getStart().getData();
        root.stones[Board.getIndex(15, 15)] = Stone.BLACK;
        board.hasStartStone = true;
      }
      board.getHistory().place(3, 15, Stone.BLACK, false);
      Method prepare =
          Board.class.getDeclaredMethod("prepareHistoryNavigationRestore", boolean.class);
      prepare.setAccessible(true);
      Object restore = prepare.invoke(board, false);
      Method execute = restore.getClass().getDeclaredMethod("execute");
      execute.setAccessible(true);

      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicReference<Object> unconfirmed = new AtomicReference<>();
      Thread restoring =
          thread("restore", failure, () -> unconfirmed.set(execute.invoke(restore)));
      Step restoreWhileHeld =
          () -> {
            restoring.start();
            // Now everything that the owner of PRIMARY could not write is with the dispatcher.
            awaitHandedOver(restoring);
            if (change != Change.NONE) Lizzie.setPrimaryEngine(target);
            if (change == Change.AWAY_AND_BACK) Lizzie.setPrimaryEngine(current);
          };
      if (obstacle == Obstacle.ANALYSIS_FENCE) {
        holding(lock("ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK"), restoreWhileHeld);
      } else {
        new AnalysisGameBreadth(Stream.of(current)).turnOff();
        restoreWhileHeld.run();
        assertEquals(List.of(ASK_BREADTH), written.commands());
        written.respond("= 0.5");
      }
      join(failure, restoring);
      // The restore ends with its first command that is dropped, and the dispatcher goes on. This
      // command comes behind all of them, for either selection.
      current.sendCommandNoLeelaz2(BEHIND_THE_RESTORE);
      awaitWritten(written, BEHIND_THE_RESTORE);
      assertEquals(change != Change.NONE, unconfirmed.get(), "written: " + written.commands());
      List<String> position =
          written.commands().stream()
              .filter(line -> !List.of("name", BEHIND_THE_RESTORE).contains(line))
              .filter(line -> !line.startsWith("kata-"))
              .toList();
      if (obstacle == Obstacle.BREADTH_OF_A_GAME) {
        assertEquals(
            List.of(ASK_BREADTH, "kata-set-param analysisWideRootNoise 0"),
            written.commands().subList(0, 2));
      }
      if (change == Change.NONE) {
        assertTrue(position.contains("play B D4"), position.toString());
      } else {
        assertEquals(List.of(), position, "written for a selection that had ended");
      }
      assertTrue(current.isLoaded(), "another selection does not make the engine unusable");
      assertTrue(mirror.isLoaded(), "the comparison engine is still in use");
      if (kind == Restore.ROOT_REPLAY) {
        // It stays the comparison engine, so its board must not lose the move. The restore does not
        // wait for that once the first engine has changed.
        awaitWritten(mirrored, "play B D4");
      }
    }

    private static void awaitWritten(ByteArrayOutputStream written, String command)
        throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!written.toString(StandardCharsets.UTF_8).contains(command)) {
        assertTrue(System.nanoTime() < deadline, "written: " + written);
        Thread.sleep(5);
      }
    }

    private static void awaitWritten(
        ExactSnapshotRestoreProtocolFixture.Transport written, String command)
        throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!written.commands().contains(command)) {
        assertTrue(System.nanoTime() < deadline, "no " + command + " in " + written.commands());
        Thread.sleep(5);
      }
    }

    /** Waits until the dispatcher needs the board, which another thread has. */
    private static void awaitBlockedDispatcher() throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (Thread.getAllStackTraces().keySet().stream()
          .noneMatch(
              thread ->
                  thread.getName().startsWith("lizzie-gtp-command-dispatch")
                      && thread.getState() == Thread.State.BLOCKED)) {
        assertTrue(System.nanoTime() < deadline, "the dispatcher never needed the board");
        Thread.sleep(5);
      }
    }

    private static ExactSnapshotRestoreProtocolFixture.Transport answering(Leelaz engine) {
      return ExactSnapshotRestoreProtocolFixture.installAsync(
          engine,
          command ->
              command.equals(ASK_BREADTH)
                  ? null
                  : ExactSnapshotRestoreProtocolFixture.Response.success());
    }

    /** Keeps the request for a move until the engine is told to analyze. */
    private static final class LateCountDown extends EngineCountDown {
      private CountDownLatch asked;
      private CountDownLatch analyzing;

      @Override
      public void sendTimeLeftTo(Leelaz engine, boolean sameMoveAgain) {
        asked.countDown();
        await(analyzing);
      }
    }

    private static GtpConsolePane silentConsole() {
      return RulesLayerTestHarness.allocate(SilentConsole.class);
    }

    private static final class SilentConsole extends GtpConsolePane {
      private SilentConsole() {
        super(null);
      }

      @Override
      public void addCommandForEngineGame(
          String command, int commandNumber, String engineName, boolean isBlack) {}

      @Override
      public boolean isVisible() {
        return false;
      }
    }

    private static void holding(ReentrantLock lock, Step step) throws Exception {
      lock.lock();
      try {
        step.run();
      } finally {
        lock.unlock();
      }
    }

    private static Object beginSwitch(EngineManager manager, Leelaz target)
        throws ReflectiveOperationException {
      Method begin =
          EngineManager.class.getDeclaredMethod(
              "tryBeginEngineSwitchTransaction", boolean.class, int.class, Leelaz.class);
      begin.setAccessible(true);
      return begin.invoke(manager, true, 1, target);
    }

    private static void changeEngineAuthority(Supplier<?> change)
        throws ReflectiveOperationException {
      Method method =
          EngineManager.class.getDeclaredMethod("changeEngineAuthority", Supplier.class);
      method.setAccessible(true);
      method.invoke(null, change);
    }

    private static void join(AtomicReference<Throwable> failure, Thread... started)
        throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      for (Thread thread : started) {
        thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
      }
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
          Arrays.stream(started).filter(Thread::isAlive).map(Thread::getName).toList(),
          "threads that did not finish");
      if (failure.get() != null) throw new AssertionError(failure.get());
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
          ReentrantLock fence = lock("ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK");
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

    /**
     * Waits until the restore has sent its commands and goes on to the answers. A blocked thread may
     * only be passing a lock, and once PRIMARY has changed, the restore sends none of the commands
     * that it still has.
     */
    private static void awaitHandedOver(Thread restoring) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (Arrays.stream(restoring.getStackTrace())
          .noneMatch(
              frame ->
                  List.of("confirmAndPublish", "awaitCompletion")
                      .contains(frame.getMethodName()))) {
        assertTrue(
            System.nanoTime() < deadline,
            () -> restoring.getState() + " " + Arrays.toString(restoring.getStackTrace()));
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
