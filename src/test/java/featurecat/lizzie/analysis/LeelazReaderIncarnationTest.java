package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.TestTempFolders;
import featurecat.lizzie.enginegame.EngineGamePlans;
import featurecat.lizzie.analysis.remote.EngineTransport;
import featurecat.lizzie.gui.BottomToolbar;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.HtmlMessage;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.logging.DiagnosticModule;
import featurecat.lizzie.logging.LoggingLimits;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.LoggingSettings;
import featurecat.lizzie.logging.SharedDiagnosticLogs;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import featurecat.lizzie.rules.Board;
import java.awt.Window;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class LeelazReaderIncarnationTest {
  @TempDir Path loggingDirectory;

  @AfterEach
  void resetLogging() {
    LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
  }

  @ParameterizedTest
  @ValueSource(strings = {"visible", "hidden", "java-ssh", "external-ssh"})
  void trialConsoleUsesTheReadingConnectionsVisibility(String mode) throws Exception {
    // TrialDiag caches its launch flag; each case needs a fresh JVM.
    Path console = loggingDirectory.resolve("console.log");
    Process child = new ProcessBuilder(
        ProcessHandle.current().info().command().orElseThrow(), "-Dlizzie.trial.diag=true",
        "-cp", System.getProperty("java.class.path"), TrialReader.class.getName(), mode)
        .redirectErrorStream(true).redirectOutput(console.toFile()).start();
    try {
      assertTrue(child.waitFor(20, TimeUnit.SECONDS), "trial diagnostic child timed out");
      String text = Files.readString(console);
      assertEquals(0, child.exitValue(), text);
      boolean hidden = !mode.equals("visible");
      assertTrue(text.contains("[katago-stderr] " + (hidden ? "<hidden-command>" : "PrivateStderrQ8")), text);
      assertTrue(text.contains("[trial-raw-info] " + (hidden ? "<hidden-command>" : "info move D4")), text);
      assertTrue(text.contains(hidden ? "topMove=(unknown)" : "topMove=D4"), text);
      if (hidden) {
        assertFalse(text.contains("PrivateStderrQ8"), text);
        assertFalse(text.contains("PrivateInfoJ6"), text);
      }
    } finally {
      if (child.isAlive()) {
        assertTrue(child.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
      }
    }
  }

  public static final class TrialReader {
    public static void main(String[] args) throws Exception {
      try (GlobalState ignored = GlobalState.install()) {
        String command = switch (args[0]) {
          case "hidden" -> "encryption||" + featurecat.lizzie.util.Utils.doEncrypt2("katago gtp");
          case "external-ssh" -> "ssh example.invalid katago gtp";
          default -> "katago gtp";
        };
        Leelaz engine = new Leelaz(command);
        engine.useJavaSSH = args[0].equals("java-ssh");
        initializeStreams(engine, bytes(""), bytes("PrivateStderrQ8\n"));
        engine.useJavaSSH = engine.isSSH = false; // The source reader still belongs to the SSH connection.
        Lizzie.leelaz = engine;
        Lizzie.frame = allocate(SilentFrame.class);
        Lizzie.board = new Board();
        LizzieFrame.toolbar = allocate(BottomToolbar.class);
        engine.started = engine.isLoaded = true;
        engine.isKatago = true;
        engine.sendOrdinaryAnalysisCommandForTest("kata-analyze 1");
        Lizzie.engineFollowController = new EngineFollowController(null) {
          @Override public boolean isTrialActive() { return true; }
        };
        Method readError = Leelaz.class.getDeclaredMethod("readError");
        readError.setAccessible(true);
        readError.invoke(engine);
        String move = args[0].equals("visible") ? "D4" : "PrivateInfoJ6";
        engine.parseAnalysisLineForTest("info move " + move + " visits 42 winrate 0.5 pv D4");
      }
    }
  }

  @Test
  void startupProgressIsSharedAndRetiredStderrCannotExtendAReplacement() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      initializeStreams(engine, bytes(""), bytes("Creating new plan cache for model\n"));
      Object oldBinding = engine.currentEngineIncarnation();
      Field suppression = oldBinding.getClass().getDeclaredField("suppressGlobalEnginePresentation");
      suppression.setAccessible(true);
      suppression.setBoolean(oldBinding, true);
      EngineStartupProgress oldProgress = engine.startupProgress(oldBinding, 90_000L);
      Method readError = Leelaz.class.getDeclaredMethod("readError", oldBinding.getClass());
      readError.setAccessible(true);
      readError.invoke(engine, oldBinding);
      assertEquals(EngineStartupProgress.Stage.TENSORRT_PLAN,
          engine.startupProgressSnapshot(oldBinding).stage());
      assertTrue(engine.isTuning);
      assertSame(oldProgress, engine.startupProgress(oldBinding, 1L),
          "a second waiter cannot replace the process budget");

      initializeStreams(engine, bytes(""), bytes(""));
      Object replacement = engine.currentEngineIncarnation();
      EngineStartupProgress next = engine.startupProgress(replacement, 90_000L);
      long deadline = next.deadlineNanos();
      Method parseError = Leelaz.class.getDeclaredMethod(
          "parseLineForError", String.class, oldBinding.getClass());
      parseError.setAccessible(true);
      parseError.invoke(engine, "Performing autotuning", oldBinding);
      assertFalse(engine.isTuning, "the old process cannot set the replacement's tuning flag");
      assertEquals(deadline, next.deadlineNanos());
      assertNull(engine.startupProgressSnapshot(oldBinding));
      assertEquals(EngineStartupProgress.Stage.RETIRED,
          oldProgress.snapshot(System.nanoTime()).stage());
    }
  }

  @Test
  void expiredStartupRejectsLateLoadedCommitAndOnlyANewBindingCanRetry() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      initializeStreams(engine, bytes(""), bytes(""));
      Object binding = engine.currentEngineIncarnation();
      EngineStartupProgress progress = engine.startupProgress(binding, 90_000L);
      assertTrue(progress.expired(progress.deadlineNanos()));
      Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
      loaded.setAccessible(true);
      var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
          () -> loaded.invoke(engine));
      assertInstanceOf(IllegalStateException.class, failure.getCause());
      assertFalse(engine.isLoaded);

      initializeStreams(engine, bytes(""), bytes(""));
      loaded.invoke(engine);
      assertTrue(engine.isLoaded);
      assertEquals(EngineStartupProgress.Stage.SYNCHRONIZING,
          engine.startupProgressSnapshot(engine.currentEngineIncarnation()).stage());
    }
  }

  @Test
  void automaticRestartCannotWaitForeverForCommandListAfterLoaded() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      initializeStreams(engine, bytes(""), bytes(""));
      engine.started = true;
      engine.isLoaded = true;
      engine.isCheckingName = false;
      setField(engine, "endGetCommandList", false);
      EngineStartupProgress progress = engine.startupProgress(engine.currentEngineIncarnation(), 1L);
      progress.expired(progress.deadlineNanos());
      Method wait = Leelaz.class.getDeclaredMethod("waitForAutomaticRestartReadiness", Leelaz.class);
      wait.setAccessible(true);
      assertEquals(false, wait.invoke(null, engine));
      assertEquals(false, getField(engine, "endGetCommandList"));
    }
  }

  @Test
  void startupObserversDoNotBlockTheEdtOnARebindingTransport() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      initializeStreams(engine, bytes(""), bytes(""));
      Object binding = engine.currentEngineIncarnation();
      EngineStartupProgress progress = engine.startupProgress(binding, 90_000L);
      Method arbitration = Leelaz.class.getDeclaredMethod("engineArbitrationLock");
      arbitration.setAccessible(true);
      Object lock = arbitration.invoke(engine);
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Thread transport = new Thread(() -> {
        synchronized (lock) {
          entered.countDown();
          try {
            release.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        }
      });
      transport.start();
      try {
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        var observation = new java.util.concurrent.FutureTask<>(() -> {
          assertTrue(SwingUtilities.isEventDispatchThread());
          assertEquals(progress.deadlineNanos(), engine.startupDeadlineNanos(binding, Long.MIN_VALUE));
          return engine.startupProgressSnapshot(binding);
        });
        SwingUtilities.invokeLater(observation);
        assertNotNull(observation.get(2, TimeUnit.SECONDS));
        assertEquals(1L, release.getCount(), "observations must finish while transport is blocked");
      } finally {
        release.countDown();
        transport.join(2000L);
        assertFalse(transport.isAlive());
      }
    }
  }

  @Test
  void loadedCommitClearsTuningIfStderrWasConsumedAfterTheNameResponse() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      initializeStreams(engine, bytes(""), bytes(""));
      Object binding = engine.currentEngineIncarnation();
      Field suppression = binding.getClass().getDeclaredField("suppressGlobalEnginePresentation");
      suppression.setAccessible(true);
      suppression.setBoolean(binding, true);
      engine.isCheckingName = false;
      engine.parseAnalysisErrorLineForTest("Creating new plan cache for model");
      assertTrue(engine.isTuning);
      Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
      loaded.setAccessible(true);
      loaded.invoke(engine);
      assertTrue(engine.isLoaded);
      assertFalse(engine.isTuning, "late stderr must not keep a loaded engine unavailable");
      engine.parseAnalysisErrorLineForTest("Performing autotuning");
      assertFalse(engine.isTuning);
    }
  }

  @Test
  void streamOnlyRebindPreservesExistingError() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      initializeStreams(engine, bytes(""), bytes(""));
      engine.isDownWithError = true;
      initializeStreams(engine, bytes(""), bytes(""));
      assertTrue(engine.isDownWithError, "stream-only replacement must not clear a failure");
    }
  }

  @Test
  void staleReadersDoNotConsumeOrTerminateReboundStreams() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      RecordingProcess oldProcess = new RecordingProcess();
      BlockingInputStream oldStdout = new BlockingInputStream("=800000000\n\n");
      BlockingInputStream oldStderr = new BlockingInputStream("", true);
      setField(engine, "process", oldProcess);
      initializeStreams(engine, oldStdout, oldStderr);
      Object oldBinding = getField(engine, "readerStreamBinding");
      engine.started = true;
      engine.isLoaded = true;
      engine.isNormalEnd = true;

      AtomicReference<Throwable> stdoutFailure = new AtomicReference<>();
      AtomicReference<Throwable> stderrFailure = new AtomicReference<>();
      Thread stdoutThread = invokeInThread(engine, "read", stdoutFailure);
      Thread stderrThread = invokeInThread(engine, "readError", stderrFailure);
      assertTrue(oldStdout.awaitRead());
      assertTrue(oldStderr.awaitRead());

      RecordingProcess newProcess = new RecordingProcess();
      ByteArrayInputStream newStdout =
          new ByteArrayInputStream("new-stdout\n".getBytes(StandardCharsets.UTF_8));
      ByteArrayInputStream newStderr =
          new ByteArrayInputStream("new-stderr\n".getBytes(StandardCharsets.UTF_8));
      setField(engine, "process", newProcess);
      initializeStreams(engine, newStdout, newStderr);
      Lizzie.leelaz = engine;
      engine.isKatago = true;
      engine.commandLists.addAll(
          java.util.List.of(
              "stop",
              "boardsize",
              "komi",
              "kata-get-rules",
              "kata-set-rules",
              "clear_board",
              "play",
              "set_position",
              "kata-analyze"));
      setField(engine, "endGetCommandList", true);
      AtomicInteger leaseReady = new AtomicInteger();
      assertEquals(
          Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE,
          engine.beginForegroundAnalysisLease(
              new Object(), line -> {}, leaseReady::incrementAndGet, () -> {}));
      invokeTerminal(engine, oldBinding);

      oldStdout.release();
      oldStderr.release();
      stdoutThread.join(1000L);
      stderrThread.join(1000L);

      assertFalse(stdoutThread.isAlive());
      assertFalse(stderrThread.isAlive());
      assertEquals(null, stdoutFailure.get());
      assertEquals(null, stderrFailure.get());
      assertEquals(0, newProcess.destroyCount);
      assertTrue(engine.isStarted());
      assertTrue(engine.isLoaded());
      assertTrue(engine.hasExclusiveGtpLease());
      assertEquals("new-stdout", currentReader(engine, "inputStream").readLine());
      assertEquals("new-stderr", currentReader(engine, "errorStream").readLine());
      assertFalse(recentLines(engine, "recentStdoutLines").contains(""));
      assertEquals(0, leaseReady.get(), "an old reader's stop frame cannot activate the new lease");
      dispatchExclusiveLine(engine, "=800000000");
      assertEquals(0, leaseReady.get(), "the current stop header still needs its boundary");
      assertTrue(dispatchExclusiveLine(engine, ""));
      assertEquals(1, leaseReady.get());
      engine.endExclusiveGtpSession();
    }
  }

  @Test
  void currentStdoutTerminalWaitsForInProgressStderrLine() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      RecordingProcess process = new RecordingProcess();
      BlockingGtpConsole console = allocate(BlockingGtpConsole.class);
      console.initialize();
      Lizzie.gtpConsole = console;
      setField(engine, "process", process);
      initializeStreams(engine, bytes(""), bytes("held-stderr-line\n"));
      Lizzie.leelaz = engine;
      engine.started = true;
      engine.isLoaded = true;
      engine.isNormalEnd = true;

      AtomicReference<Throwable> stderrFailure = new AtomicReference<>();
      Thread stderrThread = invokeInThread(engine, "readError", stderrFailure);
      assertTrue(console.awaitLine());

      AtomicReference<Throwable> stdoutFailure = new AtomicReference<>();
      Thread stdoutThread = invokeInThread(engine, "read", stdoutFailure);
      stdoutThread.join(1000L);

      assertFalse(stdoutThread.isAlive());
      assertEquals(null, stdoutFailure.get());
      assertEquals(0, process.destroyCount);
      assertTrue(engine.isStarted());

      console.releaseLine();
      stderrThread.join(1000L);

      assertFalse(stderrThread.isAlive());
      assertEquals(null, stderrFailure.get());
      assertEquals(1, process.destroyCount);
      assertFalse(engine.isStarted());
    }
  }

  /** A reader binding whose launch owner stated no visibility starts protected. */
  @Test
  void readerBindingWithoutAStatedVisibilityStartsHidden() throws Exception {
    Class<?> type = Class.forName(Leelaz.class.getName() + "$ReaderStreamBinding");
    var constructor =
        type.getDeclaredConstructor(
            BufferedReader.class,
            BufferedReader.class,
            java.io.BufferedOutputStream.class,
            Process.class,
            EngineTransport.class,
            SSHController.class,
            long.class,
            long.class);
    constructor.setAccessible(true);
    Object binding = constructor.newInstance(null, null, null, null, null, null, 1L, -1L);
    Field visibility = type.getDeclaredField("diagnosticVisibility");
    visibility.setAccessible(true);
    assertEquals(EngineCommandVisibility.HIDDEN, visibility.get(binding));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void externalSshRetainsLateStderrDuringStartupAndRuntime(boolean ready) throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("plink host katago gtp");
      assertTrue(engine.isSSH);
      var attempt = EngineStartupDiagnostics.getDefault().begin(
          "external-ssh", "MAIN_BOARD", List.of("plink", "host", "katago", "gtp"), true,
          EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.SSH);
      var exited = new AtomicBoolean();
      var process = new RecordingProcess() {
        @Override public int exitValue() {
          if (!exited.get()) throw new IllegalThreadStateException("still running");
          return 23;
        }
        @Override public boolean isAlive() { return !exited.get(); }
      };
      var stderr = new BlockingInputStream("first late line\nprivate remote message\n");
      setField(engine, "process", process);
      setField(engine, "startupDiagnosticAttempt", attempt);
      initializeStreams(engine, bytes(""), stderr);
      if (ready) {
        Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
        loaded.setAccessible(true);
        loaded.invoke(engine);
      }
      Object binding = engine.currentEngineIncarnation();
      Field localOutput = binding.getClass().getDeclaredField("localFailureOutput");
      localOutput.setAccessible(true);
      Field shutdown = binding.getClass().getDeclaredField("readerShutdownRequested");
      shutdown.setAccessible(true);
      engine.started = true;
      var stderrFailure = new AtomicReference<Throwable>();
      var stdoutFailure = new AtomicReference<Throwable>();
      Thread stderrThread = invokeInThread(engine, "readError", stderrFailure);
      assertTrue(stderr.awaitRead());
      Thread stdoutThread = invokeInThread(engine, "read", stdoutFailure);
      try {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!shutdown.getBoolean(binding) && System.nanoTime() < deadline) Thread.sleep(2);
        assertTrue(shutdown.getBoolean(binding), "stdout EOF must claim transport cleanup first");
        assertTrue(attempt.collectingOutput());
        exited.set(true);
      } finally {
        stderr.release();
        stderrThread.join(3000);
        stdoutThread.join(3000);
        // Rebinding waits for the claimed terminal cleanup, including its physical close.
        setField(engine, "startupDiagnosticAttempt", null);
        initializeStreams(engine, bytes(""), bytes(""));
      }
      assertNull(stderrFailure.get());
      assertNull(stdoutFailure.get());
      String localText = ((LocalEngineFailureOutput) localOutput.get(binding)).appendTo("");
      assertTrue(localText.contains("private remote message"), localText);
      if (ready) {
        assertNull(attempt.snapshot(), "runtime failure must not publish a startup failure");
        return;
      }
      var record = attempt.snapshot().toJson();
      assertEquals(23, record.optInt("exitCode", -1), record.toString());
      assertEquals("natural", record.getString("exitObservation"));
      assertEquals("completed", record.getString("collectionState"));
      assertEquals("[SSH stderr omitted]", record.getString("stderr"));
      assertFalse(record.toString().contains("private remote message"));
    }
  }

  @Test
  void transportShutdownFailureStillCompletesTerminalCleanupOnce() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      CleanupRecordingLeelaz engine = new CleanupRecordingLeelaz();
      RecordingProcess process = new ThrowingProcess();
      BlockingGtpConsole console = allocate(BlockingGtpConsole.class);
      console.initialize();
      Lizzie.gtpConsole = console;
      setField(engine, "process", process);
      initializeStreams(engine, bytes("held-stdout-line\n"), bytes(""));
      Object binding = getField(engine, "readerStreamBinding");
      Lizzie.leelaz = engine;
      engine.started = true;
      engine.isLoaded = true;
      engine.isNormalEnd = true;
      engine.isKatago = true;
      engine.commandLists.addAll(
          java.util.List.of(
              "stop",
              "boardsize",
              "komi",
              "kata-get-rules",
              "kata-set-rules",
              "clear_board",
              "play",
              "set_position",
              "kata-analyze"));
      setField(engine, "endGetCommandList", true);

      AtomicReference<Throwable> stdoutFailure = new AtomicReference<>();
      Thread stdoutThread = invokeInThread(engine, "read", stdoutFailure);
      assertTrue(console.awaitLine());
      assertEquals(
          Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE,
          engine.beginForegroundAnalysisLease(new Object(), line -> {}, () -> {}, () -> {}));
      assertTrue(engine.hasExclusiveGtpLease());
      invokeTerminal(engine, binding);

      console.releaseLine();
      stdoutThread.join(1000L);

      assertFalse(stdoutThread.isAlive());
      assertEquals(null, stdoutFailure.get());
      assertEquals(0, readerLinesInProgress(binding));
      assertFalse(engine.isStarted());
      assertFalse(engine.hasExclusiveGtpLease());
      assertEquals(1, engine.readBoardCleanupCount);
      assertEquals(1, process.destroyCount);

      invokeTerminal(engine, binding);
      assertEquals(1, engine.readBoardCleanupCount);
      assertEquals(1, process.destroyCount);
    }
  }

  @Test
  void recoveryRequestedRemoteTransportSkipsCrashDialogAndDispatchesSessionRebuild()
      throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      RecoveryTransport transport = new RecoveryTransport();
      RecoveryRecordingManager manager = new RecoveryRecordingManager(engine);
      engine.useRemoteCompute = true;
      setField(engine, "remoteTransport", transport);
      initializeStreams(engine, bytes(""), bytes(""));
      Object binding = getField(engine, "readerStreamBinding");
      Lizzie.leelaz = engine;
      Lizzie.engineManager = manager;
      engine.started = true;
      engine.isLoaded = true;
      engine.isNormalEnd = false;

      invokeTerminal(engine, binding);

      assertEquals(1, transport.closeCount);
      assertEquals(1, manager.restartCount);
      assertFalse(engine.isStarted());
      SwingUtilities.invokeAndWait(() -> {});
      assertFalse(
          java.util.Arrays.stream(Window.getWindows())
              .anyMatch(window -> window instanceof HtmlMessage && window.isDisplayable()));
    }
  }

  @Test
  void unexpectedStdoutEofIsRecordedAsStructuredTransportFailure() throws Exception {
    LoggingRuntime runtime = startEngineDiagnostics();
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      RecoveryTransport transport = new RecoveryTransport();
      engine.useRemoteCompute = true;
      setField(engine, "remoteTransport", transport);
      initializeStreams(engine, bytes(""), bytes(""));
      Object binding = getField(engine, "readerStreamBinding");
      Lizzie.leelaz = engine;
      Lizzie.engineManager = new RecoveryRecordingManager(engine);
      engine.started = true;
      engine.isLoaded = true;

      invokeTerminal(engine, binding);
      awaitLogs(runtime);

      String app = Files.readString(loggingDirectory.resolve("logs/app.log"));
      assertTrue(app.contains("engine event=transport-failure"), app);
      assertTrue(app.contains("stream=stdout"), app);
      assertTrue(app.contains("reason=unexpected-eof"), app);
      assertTrue(app.contains("errorType=none"), app);
    }
  }

  @Test
  void replacedTransportDoesNotInheritRetiredReadersRecoveryRequest() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      engine.useRemoteCompute = true;
      setField(engine, "remoteTransport", new RecoveryTransport());
      initializeStreams(engine, bytes(""), bytes(""));
      assertTrue(engine.isRemoteSessionRecoveryRequested());

      // Replacement startup can fail before publishing streams; the old request is then stale.
      setField(engine, "remoteTransport", new RecoveryTransport());
      assertFalse(engine.isRemoteSessionRecoveryRequested());
      initializeStreams(engine, bytes(""), bytes(""));
      assertTrue(engine.isRemoteSessionRecoveryRequested());
    }
  }

  @Test
  void stdoutIOExceptionIsStructuredWithoutPersistingItsMessage() throws Exception {
    LoggingRuntime runtime = startEngineDiagnostics();
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      RecoveryTransport transport = new RecoveryTransport();
      engine.useRemoteCompute = true;
      setField(engine, "remoteTransport", transport);
      initializeStreams(engine, bytes(""), bytes(""));
      Object binding = getField(engine, "readerStreamBinding");
      Lizzie.leelaz = engine;
      Lizzie.engineManager = new RecoveryRecordingManager(engine);
      engine.started = true;
      engine.isLoaded = true;

      invokeTerminal(engine, binding, new IOException("secret transport payload"));
      awaitLogs(runtime);

      String app = Files.readString(loggingDirectory.resolve("logs/app.log"));
      assertTrue(app.contains("reason=io-error"), app);
      assertTrue(app.contains("errorType=IOException"), app);
      assertFalse(app.contains("secret transport payload"), app);
    }
  }

  @Test
  void abnormalReaderCleanupSuppressesStaleDiagnosticAfterAnEdtRebind() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      DeferredDiagnosticLeelaz engine = new DeferredDiagnosticLeelaz();
      RecordingProcess process = new RecordingProcess();
      setField(engine, "process", process);
      initializeStreams(engine, bytes(""), bytes(""));
      Object binding = getField(engine, "readerStreamBinding");
      int previousCurrentEngineNo = EngineManager.currentEngineNo;
      Lizzie.engineManager =
          new EngineManager(new java.util.ArrayList<>(List.of(engine)));
      EngineManager.currentEngineNo = 0;
      Lizzie.setPrimaryEngine(engine);
      engine.bindCurrentPrimaryEngineGeneration();
      boolean previousFirstLaunch = forceFirstLaunchSession(false);
      engine.started = true;
      engine.isLoaded = true;
      engine.isNormalEnd = false;

      AtomicReference<Throwable> terminalFailure = new AtomicReference<>();
      AtomicReference<Throwable> rebindFailure = new AtomicReference<>();
      AtomicReference<Thread> edtThread = new AtomicReference<>();
      CountDownLatch rebindEntered = new CountDownLatch(1);
      CountDownLatch rebindFinished = new CountDownLatch(1);
      Thread terminalThread =
          new Thread(
              () -> {
                try {
                  invokeTerminal(
                      engine, binding, new IOException("controlled reader terminal failure"));
                } catch (Throwable failure) {
                  terminalFailure.set(failure);
                }
              },
              "test-reader-terminal-cleanup");
      terminalThread.setDaemon(true);

      try {
        terminalThread.start();
        assertTrue(engine.cleanupReached.await(5, TimeUnit.SECONDS));
        assertTrue((boolean) getField(engine, "readerTerminalCleanupInProgress"));

        SwingUtilities.invokeLater(
            () -> {
              edtThread.set(Thread.currentThread());
              rebindEntered.countDown();
              try {
                initializeStreams(engine, bytes(""), bytes(""));
              } catch (Throwable failure) {
                rebindFailure.set(failure);
              } finally {
                rebindFinished.countDown();
              }
            });
        assertTrue(rebindEntered.await(5, TimeUnit.SECONDS));
        assertTrue(awaitThreadState(edtThread, Thread.State.WAITING, 5, TimeUnit.SECONDS));

        engine.allowCleanupToFinish.countDown();
        terminalThread.join(TimeUnit.SECONDS.toMillis(5));
        assertFalse(terminalThread.isAlive(), "reader cleanup must not wait for the EDT");
        assertTrue(rebindFinished.await(5, TimeUnit.SECONDS), "EDT rebind must be notified");
        SwingUtilities.invokeAndWait(() -> {});

        assertEquals(null, terminalFailure.get());
        assertEquals(null, rebindFailure.get());
        assertEquals(null, engine.diagnosticFailure.get());
        assertEquals(
            0,
            engine.diagnosticCount.get(),
            "a terminal diagnostic from the retired reader must not overwrite the rebound runtime");
        assertFalse((boolean) getField(engine, "readerTerminalCleanupInProgress"));
      } finally {
        engine.allowCleanupToFinish.countDown();
        if (terminalThread.isAlive()) {
          terminalThread.interrupt();
          terminalThread.join(TimeUnit.SECONDS.toMillis(5));
        }
        SwingUtilities.invokeAndWait(() -> {});
        forceFirstLaunchSession(previousFirstLaunch);
        EngineManager.currentEngineNo = previousCurrentEngineNo;
      }
    }
  }

  @Test
  void parserTriggeredTerminalCleansUpOnceAfterCurrentLineIsReleased() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      BottomToolbar previousToolbar = LizzieFrame.toolbar;
      try {
        Lizzie.frame = allocate(SilentFrame.class);
        LizzieFrame.toolbar = allocate(BottomToolbar.class);
        Leelaz engine = new Leelaz("");
        RecordingProcess process = new RecordingProcess();
        setField(engine, "process", process);
        initializeStreams(engine, bytes(""), bytes("info parser-triggered shutdown\n"));
        Object binding = getField(engine, "readerStreamBinding");
        process.observeReaderLines(engine);
        Lizzie.leelaz = engine;
        Lizzie.board = new Board();
        engine.started = true;
        engine.isLoaded = true;
        engine.isNormalEnd = true;
        engine.isZen = true;
        engine.sendOrdinaryAnalysisCommandForTest("lz-analyze 1");

        Method readError = Leelaz.class.getDeclaredMethod("readError");
        readError.setAccessible(true);
        readError.invoke(engine);

        assertEquals(1, process.destroyCount);
        assertEquals(0, process.readerLinesInProgressAtDestroy);
        assertFalse(engine.isStarted());

        invokeTerminal(engine, binding);
        assertEquals(1, process.destroyCount);
        SwingUtilities.invokeAndWait(() -> {});
        assertFalse(
            java.util.Arrays.stream(Window.getWindows())
                .anyMatch(window -> window instanceof HtmlMessage && window.isDisplayable()));
      } finally {
        LizzieFrame.toolbar = previousToolbar;
      }
    }
  }

  @Test
  void currentStderrEofDoesNotDiscardAlreadyArrivedStdoutTail() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      RecordingProcess process = new RecordingProcess();
      setField(engine, "process", process);
      initializeStreams(engine, bytes("tail-frame\n"), bytes(""));
      Lizzie.leelaz = engine;
      engine.started = true;
      engine.isLoaded = true;
      engine.isNormalEnd = true;

      Method readError = Leelaz.class.getDeclaredMethod("readError");
      readError.setAccessible(true);
      readError.invoke(engine);

      assertEquals(0, process.destroyCount);
      assertTrue(engine.isStarted());

      Method read = Leelaz.class.getDeclaredMethod("read");
      read.setAccessible(true);
      read.invoke(engine);

      assertTrue(recentLines(engine, "recentStdoutLines").contains("tail-frame"));
      assertEquals(1, process.destroyCount);
      assertFalse(engine.isStarted());
    }
  }

  @Test
  void currentStderrReadFailureOnlyEndsStderrReader() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      RecordingProcess process = new RecordingProcess();
      InputStream failingStderr =
          new InputStream() {
            @Override
            public int read() throws IOException {
              throw new IOException("controlled current stderr failure");
            }
          };
      setField(engine, "process", process);
      initializeStreams(engine, bytes(""), failingStderr);
      engine.started = true;
      engine.isNormalEnd = true;

      Method readError = Leelaz.class.getDeclaredMethod("readError");
      readError.setAccessible(true);
      readError.invoke(engine);

      assertEquals(0, process.destroyCount);
      assertTrue(engine.isStarted());
    }
  }

  @Test
  void genmovePkPassingContinuationDoesNotReadInsideParser() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("");
      Leelaz dummy = new Leelaz("");
      EngineManager manager = new EngineManager(List.of(engine, dummy));
      BufferedReader reboundReader =
          new BufferedReader(new InputStreamReader(bytes("D4\n"), StandardCharsets.UTF_8));
      setField(engine, "inputStream", reboundReader);
      setField(engine, "startedEngineN", 0);
      Lizzie.leelaz = engine;
      Lizzie.engineManager = manager;
      EngineManager.resetEngineGameTransactionStateForTest();
      assertNotNull(
          EngineManager.beginEngineGameTransaction(
              manager, EngineGamePlans.harness(0, 1, true), null, true));
      Lizzie.board = new Board();
      BufferedReader capturedReader =
          new BufferedReader(
              new InputStreamReader(bytes("not-a-coordinate\n"), StandardCharsets.UTF_8));

      Method method =
          Leelaz.class.getDeclaredMethod(
              "parseLineForGenmovePk", String.class, BufferedReader.class, Object.class);
      method.setAccessible(true);
      method.invoke(engine, "= Passing", capturedReader, getField(engine, "readerStreamBinding"));

      assertEquals("D4", reboundReader.readLine());
      assertEquals("not-a-coordinate", capturedReader.readLine());
    }
  }

  /**
   * Rules of unknown origin protect whatever the engine prints afterwards. A local engine's crash
   * text must still reach its own failure window, once, and nothing that is shared.
   */
  @Test
  void protectedRulesLeaveALocalEnginesOutputToItsOwnFailureWindow() throws Exception {
    LoggingRuntime runtime = startEngineDiagnostics();
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("katago gtp");
      var attempt = EngineStartupDiagnostics.getDefault().begin(
          "local-engine", "MAIN_BOARD", List.of("katago", "gtp"), true,
          EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.OTHER);
      var stdout = new PipedOutputStream();
      var stderr = new PipedOutputStream();
      setField(engine, "process", new RecordingProcess());
      setField(engine, "startupDiagnosticAttempt", attempt);
      initializeStreams(engine, new PipedInputStream(stdout), new PipedInputStream(stderr));
      Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
      loaded.setAccessible(true);
      loaded.invoke(engine);
      Object binding = engine.currentEngineIncarnation();
      Field visibility = binding.getClass().getDeclaredField("diagnosticVisibility");
      visibility.setAccessible(true);
      assertEquals(EngineCommandVisibility.VISIBLE, visibility.get(binding));
      Lizzie.leelaz = engine;
      engine.started = true;
      engine.isKatago = true;
      var stderrFailure = new AtomicReference<Throwable>();
      var stdoutFailure = new AtomicReference<Throwable>();
      Thread stderrThread = invokeInThread(engine, "readError", stderrFailure);
      Thread stdoutThread = invokeInThread(engine, "read", stdoutFailure);
      try {
        writeLine(stderr, "EarlierPublicLineK2");
        awaitRecentStderr(engine, "EarlierPublicLineK2");
        // An ordinary local engine shares its lines, so its window shows the shared text as it is.
        assertNull(localFailureText(engine, attempt, binding, "Engine ended"));
        assertTrue(exitDiagnostic(engine, "Engine ended").contains("EarlierPublicLineK2"));

        String rules = new JSONObject().put("extension", "LegacyRulesQ5").toString();
        Config config = Lizzie.config;
        config.uiConfig = new JSONObject();
        config.autoLoadKataRules = true;
        config.kataRules = rules;
        config.uiConfig.put("kata-rules", rules);
        engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules"));
        setField(engine, "endGetCommandList", true);
        engine.confirmKataRulesAfterStartup(false);
        assertEquals(EngineCommandVisibility.HIDDEN, visibility.get(binding));

        writeLine(stderr, "PrivateCudaFailureZ4: out of memory");
        awaitRecentStderr(engine, EngineCommandVisibility.HIDDEN_VALUE);
        stdout.close();
        stdoutThread.join(3000);
      } finally {
        stdout.close();
        stderr.close();
        stderrThread.join(3000);
        stdoutThread.join(3000);
      }
      assertFalse(stderrThread.isAlive());
      assertFalse(stdoutThread.isAlive());
      assertNull(stderrFailure.get());
      assertNull(stdoutFailure.get());
      assertFalse(engine.isStarted());

      String shared = exitDiagnostic(engine, "Engine ended");
      assertTrue(shared.startsWith("Engine ended"), shared);
      assertFalse(shared.contains("PrivateCudaFailureZ4"), shared);
      assertFalse(shared.contains("Recent stderr"), shared);
      assertFalse(shared.contains(EngineCommandVisibility.HIDDEN_VALUE), shared);
      Supplier<String> window = localFailureText(engine, attempt, binding, shared);
      assertNotNull(window, "a protected connection shows the window its own tail");
      String local = window.get();
      assertTrue(local.startsWith(shared), local);
      assertTrue(local.contains("EarlierPublicLineK2"), local);
      assertTrue(local.contains("PrivateCudaFailureZ4: out of memory"), local);
      assertEquals(1, local.split("Recent stderr:", -1).length - 1, local);
      // An application note may name a command by its placeholder; no line stands in for output.
      assertTrue(local.lines().noneMatch(EngineCommandVisibility.HIDDEN_VALUE::equals), local);

      assertNull(attempt.snapshot(), "a runtime failure publishes no startup record");
      ArrayDeque<String> recent = recentLines(engine, "recentStderrLines");
      synchronized (recent) {
        assertFalse(String.join("\n", recent).contains("PrivateCudaFailureZ4"), recent.toString());
      }
      SharedDiagnosticLogs.assertAppAndBundle(
          runtime, "reason=unexpected-eof", "PrivateCudaFailureZ4");
    }
  }

  /**
   * A note this application writes about an engine can quote what it tried to send. On an SSH
   * engine such a note belongs to the failure window alone: the exit text also feeds the status
   * tooltip, and it stays free of the command and of the transport's own words.
   */
  @Test
  void sendFailureNoteOfAnSshEngineStaysInItsOwnFailureWindow() throws Exception {
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("plink host katago gtp");
      var attempt = EngineStartupDiagnostics.getDefault().begin(
          "external-ssh", "MAIN_BOARD", List.of("plink", "host", "katago", "gtp"), true,
          EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.SSH);
      var stdout = new PipedOutputStream();
      var stderr = new PipedOutputStream();
      setField(engine, "process", new RecordingProcess());
      setField(engine, "startupDiagnosticAttempt", attempt);
      initializeStreams(engine, new PipedInputStream(stdout), new PipedInputStream(stderr));
      Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
      loaded.setAccessible(true);
      loaded.invoke(engine);
      Object binding = engine.currentEngineIncarnation();
      Lizzie.leelaz = engine;
      engine.started = true;
      engine.isKatago = true;
      setField(engine, "endGetCommandList", true);
      var stderrFailure = new AtomicReference<Throwable>();
      var stdoutFailure = new AtomicReference<Throwable>();
      Thread stderrThread = invokeInThread(engine, "readError", stderrFailure);
      Thread stdoutThread = invokeInThread(engine, "read", stdoutFailure);
      try {
        try {
          writeLine(stderr, "PrivateRemoteFailureT7: out of memory");
          awaitRecentStderr(engine, EngineCommandVisibility.HIDDEN_VALUE);

          // An analysis that borrows this engine restores the rules the engine reported.
          engine.installCommandOutputForTest(new RejectingOutput("PrivateRulesQ1"));
          engine.commandLists.addAll(List.of("stop", "boardsize", "rectangular_boardsize", "komi",
              "kata-get-rules", "kata-set-rules", "clear_board", "play", "set_position",
              "kata-analyze"));
          var acquisition =
              engine.acquireForegroundAnalysisLease(line -> {}, lease -> {}, lease -> {}, false);
          assertEquals(
              Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE, acquisition.availability());
          Method dispatch = Leelaz.class.getDeclaredMethod("dispatchExclusiveGtpLine", String.class);
          dispatch.setAccessible(true);
          assertEquals(true, dispatch.invoke(engine, "=800000000"));
          assertEquals(true, dispatch.invoke(engine, ""));
          assertFalse(
              engine.sendExclusiveGtpCommand(
                  "800000001 kata-set-rules {\"ko\":\"SIMPLE\",\"source\":\"PrivateRulesQ1\"}"));
        } finally {
          stdout.close();
          stderr.close();
          stderrThread.join(3000);
          stdoutThread.join(3000);
        }
        assertNull(stderrFailure.get());
        assertNull(stdoutFailure.get());

        String shared = exitDiagnostic(engine, "Engine ended");
        assertFalse(shared.contains("PrivateRulesQ1"), shared);
        assertFalse(shared.contains("PrivateTransportW2"), shared);
        assertFalse(shared.contains("PrivateRemoteFailureT7"), shared);
        assertFalse(shared.contains("Recent stderr"), shared);
        Supplier<String> window = localFailureText(engine, attempt, binding, shared);
        assertNotNull(window, "an SSH connection shows the window its own tail");
        String local = window.get();
        assertTrue(local.startsWith(shared), local);
        assertTrue(local.contains("PrivateRemoteFailureT7: out of memory"), local);
        assertEquals(
            1, local.split("Failed to send exclusive remote GTP command", -1).length - 1, local);
        assertEquals(1, local.split("Recent stderr:", -1).length - 1, local);
        assertTrue(local.lines().noneMatch(EngineCommandVisibility.HIDDEN_VALUE::equals), local);
      } finally {
        // Rebinding waits for the drain's cleanup thread, so it cannot outlive this test's state.
        setField(engine, "startupDiagnosticAttempt", null);
        initializeStreams(engine, bytes(""), bytes(""));
      }
    }
  }

  /** A restart during the SSH drain gives the engine a new id; the old reader's close keeps its own. */
  @Test
  void closeFailureAfterAnSshDrainIsRecordedForTheEngineThatEnded() throws Exception {
    LoggingRuntime runtime = startEngineDiagnostics();
    try (GlobalState ignored = GlobalState.install()) {
      Leelaz engine = new Leelaz("plink host katago gtp");
      var attempt = EngineStartupDiagnostics.getDefault().begin(
          "external-ssh", "MAIN_BOARD", List.of("plink", "host", "katago", "gtp"), true,
          EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.SSH);
      var stderr = new BlockingInputStream("late line\n");
      setField(engine, "process", new ThrowingProcess());
      setField(engine, "startupDiagnosticAttempt", attempt);
      initializeStreams(engine, bytes(""), stderr);
      Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
      loaded.setAccessible(true);
      loaded.invoke(engine);
      Object binding = engine.currentEngineIncarnation();
      Field shutdown = binding.getClass().getDeclaredField("readerShutdownRequested");
      shutdown.setAccessible(true);
      engine.started = true;
      setField(engine, "loggingEngineId", "eng-ended");
      var stderrFailure = new AtomicReference<Throwable>();
      var stdoutFailure = new AtomicReference<Throwable>();
      Thread stderrThread = invokeInThread(engine, "readError", stderrFailure);
      assertTrue(stderr.awaitRead());
      Thread stdoutThread = invokeInThread(engine, "read", stdoutFailure);
      try {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!shutdown.getBoolean(binding) && System.nanoTime() < deadline) Thread.sleep(2);
        assertTrue(shutdown.getBoolean(binding), "stdout EOF must claim transport cleanup first");
        assertTrue(attempt.collectingOutput(), "the close must still be waiting for stderr");
        setField(engine, "loggingEngineId", "eng-restarted");
      } finally {
        stderr.release();
        stderrThread.join(3000);
        stdoutThread.join(3000);
        // Rebinding waits for the claimed terminal cleanup, including its physical close.
        setField(engine, "startupDiagnosticAttempt", null);
        initializeStreams(engine, bytes(""), bytes(""));
      }
      assertNull(stderrFailure.get());
      assertNull(stdoutFailure.get());
      awaitLogs(runtime);
      String app = Files.readString(loggingDirectory.resolve("logs/app.log"));
      String closeFailure = app.lines().filter(line -> line.contains("reason=shutdown-error"))
          .findFirst().orElseThrow(() -> new AssertionError(app));
      assertTrue(closeFailure.contains("eng-ended"), closeFailure);
      assertFalse(closeFailure.contains("eng-restarted"), closeFailure);
    }
  }

  /** The stdout of an engine that ends by itself closes a moment before its exit can be seen. */
  @Test
  void aFailedLocalStartKeepsTheExitCodeSeenAfterItsOutputEnded() throws Exception {
    try (EndedStart start = new EndedStart(30_000)) {
      start.endOutput();
      Thread.sleep(100);
      assertEquals(0, start.process.destroyed.get(), "the engine must be left to end by itself");
      start.process.exit(17);
      start.awaitClosed();

      assertEquals(17, start.diagnostic().getInt("exitCode"));
      assertEquals("natural", start.diagnostic().getString("exitObservation"));
      assertEquals("completed", start.diagnostic().getString("collectionState"));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"normalQuit", "forceQuit", "shutdown"})
  void closingAFailedLocalStartEndsTheWaitForItsExit(String action) throws Exception {
    try (EndedStart start = new EndedStart(5_000)) {
      start.endOutput();
      switch (action) {
        case "normalQuit" -> start.engine.normalQuit();
        case "forceQuit" -> start.engine.forceQuit();
        default -> start.engine.shutdown();
      }
      start.awaitClosed();

      // The deadline would have ended it as "timeout".
      assertEquals("cancelled", start.terminalReason());
      assertTrue(start.diagnostic().isNull("exitCode"));
      assertTrue(start.process.destroyed.get() > 0);
    }
  }

  @Test
  void aReplacementEndsTheWaitForTheExitOfAFailedLocalStart() throws Exception {
    try (EndedStart start = new EndedStart(30_000)) {
      start.endOutput();
      start.finishReplacement(start.replace());

      assertEquals("exit-unavailable", start.terminalReason());
      assertEquals(1, start.process.destroyed.get());
    }
  }

  /** The close is held between its claim and the record of the failure. */
  @Test
  void aReplacementKeepsTheFailureThatIsAboutToBeRecorded() throws Exception {
    try (EndedStart start = new EndedStart(30_000)) {
      start.process.exit(17);
      Field selection = EngineManager.class.getDeclaredField("ENGINE_SELECTION_STATE_LOCK");
      selection.setAccessible(true);
      invokeInThread(start.engine, "readError", new AtomicReference<>()).join(10_000);
      Thread reader;
      Thread replacement;
      synchronized (selection.get(null)) {
        reader = invokeInThread(start.engine, "read", new AtomicReference<>());
        start.awaitField("readerTerminalCleanupInProgress", true);
        assertNull(start.attempt.snapshot());
        replacement = start.replace();
        assertEquals(Thread.State.WAITING, replacement.getState());
      }
      start.finishReplacement(replacement);
      reader.join(10_000);

      assertNotNull(start.attempt.snapshot(), "the failure must be recorded");
      assertEquals(17, start.diagnostic().getInt("exitCode"));
      assertEquals("natural", start.diagnostic().getString("exitObservation"));
    }
  }

  /** The replacement waits for a reader's line first, and that line's end starts the close. */
  @Test
  void aReplacementThatWaitedFirstDoesNotWaitForTheExit() throws Exception {
    try (EndedStart start = new EndedStart(30_000)) {
      start.readerLine("beginReaderLine");
      start.endOutput();
      Thread replacement = start.replace();
      assertEquals(Thread.State.WAITING, replacement.getState());
      start.readerLine("endReaderLine");
      start.finishReplacement(replacement);

      assertEquals("exit-unavailable", start.terminalReason());
      assertEquals(1, start.process.destroyed.get());
    }
  }

  /** Its start had not returned yet. Either the reader or the failed start then owns the close. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aStartThatFailsAfterItsEngineEndedKeepsTheExitCode(boolean startOwnsTheClose)
      throws Exception {
    try (EndedStart start = new EndedStart(30_000)) {
      start.failBeforeTheStartReturned(startOwnsTheClose);
      Thread.sleep(100);
      assertEquals(0, start.process.destroyed.get(), "the engine must be left to end by itself");
      start.process.exit(17);
      start.awaitDestroyed();

      assertEquals(17, start.diagnostic().getInt("exitCode"));
      assertEquals("natural", start.diagnostic().getString("exitObservation"));
      assertEquals("completed", start.diagnostic().getString("collectionState"));
    }
  }

  /** A start that failed no longer counts as started, but its process can still run. */
  @ParameterizedTest
  @CsvSource({
    "application, false",
    "application, true",
    "all engines, true",
    "other engines, true",
    "this engine, true",
    "removed engine, true"
  })
  void stoppingEnginesEndsAFailedStartThatIsStillClosing(String stop, boolean startOwnsTheClose)
      throws Exception {
    int engineNo = EngineManager.currentEngineNo;
    int engineNo2 = EngineManager.currentEngineNo2;
    boolean empty = EngineManager.isEmpty;
    try (EndedStart start = new EndedStart(30_000)) {
      Lizzie.leelaz = null; // One that another test left in use would refuse the stop.
      start.failBeforeTheStartReturned(startOwnsTheClose);
      boolean removed = stop.equals("removed engine");
      EngineManager manager =
          new EngineManager(new ArrayList<>(removed ? List.of() : List.of(start.engine)));
      assertFalse(start.engine.isStarted());
      assertEquals(0, start.process.destroyed.get());
      switch (stop) {
        case "application" -> manager.forceKillAllEngines();
        case "all engines" -> assertTrue(manager.killAllEngines());
        case "other engines" -> assertTrue(manager.killOtherEngines());
        case "this engine" -> {
          Lizzie.leelaz = start.engine;
          Lizzie.frame = allocate(SilentFrame.class);
          manager.killThisEngines();
        }
        default -> {
          Field field = EngineManager.class.getDeclaredField("removedEngines");
          field.setAccessible(true);
          @SuppressWarnings("unchecked")
          Set<Leelaz> engines = (Set<Leelaz>) field.get(manager);
          engines.add(start.engine);
          manager.stopRemovedEngines();
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
          while (!engines.isEmpty() && System.nanoTime() < deadline) Thread.sleep(2);
          assertTrue(engines.isEmpty(), "the removed engine must be let go");
        }
      }

      assertTrue(start.process.destroyed.get() > 0, "its process must not be passed over");
      assertEquals("startup-exit", start.diagnostic().getString("phase"));
    } finally {
      EngineManager.currentEngineNo = engineNo;
      EngineManager.currentEngineNo2 = engineNo2;
      EngineManager.isEmpty = empty;
    }
  }

  /** Stderr is still open, so the readers end only after the close that somebody else owns. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void settlingAFailedStartDoesNotWaitForItsReaders(boolean startOwnsTheClose) throws Exception {
    try (EndedStart start = new EndedStart(30_000)) {
      CountingExecutor readers = start.failBeforeTheStartReturned(startOwnsTheClose);

      assertEquals(0, readers.awaitedBy(Thread.currentThread()));
    }
  }

  /** The first sign of its end can be a startup command that no longer reaches it. */
  @Test
  void anEngineThatEndedWhileItWasSentACommandKeepsItsExitCode() throws Exception {
    try (EndedStart start = new EndedStart(30_000)) {
      start.engine.installCommandOutputForTest(
          new OutputStream() {
            @Override
            public void write(int value) throws IOException {
              throw new IOException("Broken pipe");
            }
          });
      start.engine.isCheckingName = true;
      Method parse = Leelaz.class.getDeclaredMethod("parseLine", String.class);
      parse.setAccessible(true);
      parse.invoke(start.engine, "= KataGo");
      start.awaitField("readerTerminalCleanupInProgress", true);
      Thread.sleep(100);
      assertEquals(0, start.process.destroyed.get(), "the engine must be left to end by itself");
      start.endOutput();
      start.process.exit(17);
      start.awaitClosed();

      assertEquals(17, start.diagnostic().getInt("exitCode"));
      assertEquals("natural", start.diagnostic().getString("exitObservation"));
      assertEquals("completed", start.diagnostic().getString("collectionState"));
    }
  }

  /** The engine still writes after such a command failed, and ends only if somebody reads it. */
  @ParameterizedTest
  @ValueSource(ints = {2, 20_000})
  void anEngineThatNoLongerListensIsReadToItsEnd(int lines) throws Exception {
    Path goOn = loggingDirectory.resolve("go-on");
    Process child = LeavingEngine.start(goOn, lines);
    try (EndedStart start = new EndedStart(30_000, child, "")) {
      Thread stdout = start.failOnItsAnswer();
      Files.createFile(goOn);
      assertTrue(child.waitFor(10, TimeUnit.SECONDS), "its output must not block the engine");
      start.awaitClosed();

      assertEquals(17, start.diagnostic().getInt("exitCode"));
      assertEquals("natural", start.diagnostic().getString("exitObservation"));
      assertEquals("completed", start.diagnostic().getString("collectionState"));
      String output = start.diagnostic().getString("stdout");
      assertTrue(output.endsWith("line " + lines), output);
      assertTrue(start.diagnostic().getString("stderr").endsWith("last words"));
      assertFalse(
          recentLines(start.engine, "recentStdoutLines").contains("line " + lines),
          "a retired reader must not pass its output on");
      stdout.join(10_000);
      assertFalse(stdout.isAlive());
    } finally {
      child.destroyForcibly();
    }
  }

  @ParameterizedTest
  @CsvSource({"deadline, 200", "replacement, 30000", "normalQuit, 30000", "forceQuit, 30000"})
  void anEngineThatNeverStopsWritingIsStillClosed(String end, long deadlineMillis)
      throws Exception {
    Path goOn = Files.createFile(loggingDirectory.resolve("go-on"));
    Process child = LeavingEngine.start(goOn, Integer.MAX_VALUE);
    try (EndedStart start = new EndedStart(deadlineMillis, child, "")) {
      Thread stdout = start.failOnItsAnswer();
      switch (end) {
        case "deadline" -> {}
        case "replacement" -> start.finishReplacement(start.replace());
        case "normalQuit" -> start.engine.normalQuit();
        default -> start.engine.forceQuit();
      }
      assertTrue(child.waitFor(10, TimeUnit.SECONDS), "the engine must be closed");
      start.awaitClosed();
      stdout.join(10_000);
      assertFalse(stdout.isAlive(), "its reader must end");
      assertTrue(start.diagnostic().isNull("exitCode"));
    } finally {
      child.destroyForcibly();
    }
  }

  /** This application refused an engine that still runs, so there is no exit to wait for. */
  @Test
  void aRefusedLocalEngineIsClosedAtOnce() throws Exception {
    try (EndedStart start = new EndedStart(5_000, null, "= Pachi 12\nlast output\n")) {
      start.engine.isCheckingName = true;
      start.endOutput();

      assertEquals(1, start.process.destroyed.get());
      assertFalse(start.engine.isStarted());
      assertTrue(start.diagnostic().isNull("exitCode"));
      // Its reader stopped at the refused line, which was not the end of the output.
      assertEquals("exit-unavailable", start.terminalReason());
      assertTrue(start.diagnostic().getString("stdout").endsWith("last output"));
    }
  }

  @Test
  void aLocalEngineThatWasReadyIsClosedAtOnce() throws Exception {
    try (EndedStart start = new EndedStart(5_000)) {
      Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
      loaded.setAccessible(true);
      loaded.invoke(start.engine);
      invokeTerminal(start.engine, start.binding);

      assertEquals(1, start.process.destroyed.get());
      assertFalse(start.engine.isStarted());
      assertNull(start.attempt.snapshot());
    }
  }

  @Test
  void aLocalEngineThatOnlyClosedItsOutputIsClosedAtTheDeadline() throws Exception {
    try (EndedStart start = new EndedStart(200)) {
      start.endOutput();
      start.awaitClosed();

      assertEquals("timeout", start.terminalReason());
      assertTrue(start.diagnostic().isNull("exitCode"));
      assertEquals(1, start.process.destroyed.get());
    }
  }

  private static void writeLine(OutputStream stream, String line) throws IOException {
    stream.write((line + "\n").getBytes(StandardCharsets.UTF_8));
    stream.flush();
  }

  private static void awaitRecentStderr(Leelaz engine, String text) throws Exception {
    ArrayDeque<String> lines = recentLines(engine, "recentStderrLines");
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      synchronized (lines) {
        if (lines.contains(text)) return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("stderr line was not read: " + text);
  }

  /** The text of an engine exit as the engine composes it for whatever may be shared. */
  private static String exitDiagnostic(Leelaz engine, String baseMessage) throws Exception {
    Method method = Leelaz.class.getDeclaredMethod("buildEngineExitDiagnostic", String.class);
    method.setAccessible(true);
    return (String) method.invoke(engine, baseMessage);
  }

  /** The supplier the failure window is bound to, or null when it shows the message as it is. */
  @SuppressWarnings("unchecked")
  private static Supplier<String> localFailureText(
      Leelaz engine, EngineStartupDiagnostics.Attempt attempt, Object binding, String message)
      throws Exception {
    Method method = Leelaz.class.getDeclaredMethod(
        "localStartupFailureText",
        EngineStartupDiagnostics.Attempt.class, Object.class, String.class);
    method.setAccessible(true);
    return (Supplier<String>) method.invoke(engine, attempt, binding, message);
  }

  private static Thread invokeInThread(
      Leelaz engine, String methodName, AtomicReference<Throwable> failure) {
    Thread thread =
        new Thread(
            () -> {
              try {
                Method method = Leelaz.class.getDeclaredMethod(methodName);
                method.setAccessible(true);
                method.invoke(engine);
              } catch (Throwable throwable) {
                failure.set(throwable);
              }
            },
            "test-" + methodName);
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  private static void initializeStreams(Leelaz engine, InputStream stdout, InputStream stderr)
      throws Exception {
    Method method =
        Leelaz.class.getDeclaredMethod(
            "initializeStreams", InputStream.class, OutputStream.class, InputStream.class);
    method.setAccessible(true);
    method.invoke(engine, stdout, new ByteArrayOutputStream(), stderr);
  }

  private LoggingRuntime startEngineDiagnostics() {
    LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
    LoggingRuntime runtime =
        LoggingRuntime.initialize(
            new WorkDirectoryResolution(loggingDirectory, List.of()),
            new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    runtime.applySettings(
        LoggingSettings.defaults()
            .withDiagnosticsEnabled(true)
            .withDiagnosticModules(EnumSet.of(DiagnosticModule.ENGINE)));
    return runtime;
  }

  private static void awaitLogs(LoggingRuntime runtime) throws Exception {
    Method method = LoggingRuntime.class.getDeclaredMethod("awaitIdle");
    method.setAccessible(true);
    method.invoke(runtime);
  }

  private static void invokeTerminal(Leelaz engine, Object binding) throws Exception {
    invokeTerminal(engine, binding, null);
  }

  private static void invokeTerminal(Leelaz engine, Object binding, Throwable failure)
      throws Exception {
    Method method =
        Leelaz.class.getDeclaredMethod(
            "terminateReaderIncarnation", binding.getClass(), Throwable.class);
    method.setAccessible(true);
    method.invoke(engine, binding, failure);
  }

  private static BufferedReader currentReader(Leelaz engine, String name) throws Exception {
    return (BufferedReader) getField(engine, name);
  }

  private static int readerLinesInProgress(Object binding) throws Exception {
    Field field = binding.getClass().getDeclaredField("linesInProgress");
    field.setAccessible(true);
    return field.getInt(binding);
  }

  private static boolean dispatchExclusiveLine(Leelaz engine, String line) throws Exception {
    Method method = Leelaz.class.getDeclaredMethod("dispatchExclusiveGtpLine", String.class);
    method.setAccessible(true);
    return (boolean) method.invoke(engine, line);
  }

  @SuppressWarnings("unchecked")
  private static ArrayDeque<String> recentLines(Leelaz engine, String name) throws Exception {
    return (ArrayDeque<String>) getField(engine, name);
  }

  private static Object getField(Leelaz engine, String name) throws Exception {
    Field field = Leelaz.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(engine);
  }

  private static boolean awaitThreadState(
      AtomicReference<Thread> thread, Thread.State expected, long timeout, TimeUnit unit)
      throws InterruptedException {
    long deadline = System.nanoTime() + unit.toNanos(timeout);
    do {
      Thread current = thread.get();
      if (current != null && current.getState() == expected) {
        return true;
      }
      Thread.sleep(5L);
    } while (System.nanoTime() < deadline);
    Thread current = thread.get();
    return current != null && current.getState() == expected;
  }

  private static boolean forceFirstLaunchSession(boolean value) throws Exception {
    Field field = Lizzie.class.getDeclaredField("firstLaunchSession");
    field.setAccessible(true);
    boolean previous = field.getBoolean(null);
    field.setBoolean(null, value);
    return previous;
  }

  private static void setField(Leelaz engine, String name, Object value) throws Exception {
    Field field = Leelaz.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(engine, value);
  }

  private static ByteArrayInputStream bytes(String text) {
    return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
  }

  private static <T> T allocate(Class<T> type) throws InstantiationException {
    return type.cast(UnsafeHolder.UNSAFE.allocateInstance(type));
  }

  private static final class GlobalState implements AutoCloseable {
    private final Config previousConfig;
    private final Leelaz previousLeelaz;
    private final GtpConsolePane previousGtpConsole;
    private final Board previousBoard;
    private final LizzieFrame previousFrame;
    private final EngineManager previousEngineManager;

    private GlobalState(
        Config previousConfig,
        Leelaz previousLeelaz,
        GtpConsolePane previousGtpConsole,
        Board previousBoard,
        LizzieFrame previousFrame,
        EngineManager previousEngineManager) {
      this.previousConfig = previousConfig;
      this.previousLeelaz = previousLeelaz;
      this.previousGtpConsole = previousGtpConsole;
      this.previousBoard = previousBoard;
      this.previousFrame = previousFrame;
      this.previousEngineManager = previousEngineManager;
    }

    private static GlobalState install() throws Exception {
      GlobalState state =
          new GlobalState(
              Lizzie.config,
              Lizzie.leelaz,
              Lizzie.gtpConsole,
              Lizzie.board,
              Lizzie.frame,
              Lizzie.engineManager);
      Lizzie.config =
          ConfigTestHelper.createForTests(TestTempFolders.create("leelaz-reader-incarnation"));
      Lizzie.gtpConsole = allocate(SilentGtpConsole.class);
      Lizzie.frame = null;
      EngineManager.resetEngineGameTransactionStateForTest();
      return state;
    }

    @Override
    public void close() {
      EngineManager.resetEngineGameTransactionStateForTest();
      Lizzie.config = previousConfig;
      Lizzie.leelaz = previousLeelaz;
      Lizzie.gtpConsole = previousGtpConsole;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.engineManager = previousEngineManager;
    }
  }

  private static final class SilentGtpConsole extends GtpConsolePane {
    private SilentGtpConsole() {
      super(null);
    }

    @Override
    public boolean isVisible() {
      return false;
    }

    @Override
    public void addLine(String line) {}

    @Override
    public void addErrorLine(String line) {}
  }

  private static final class SilentFrame extends LizzieFrame {
    private SilentFrame() {}

    @Override
    public void requestAnalysisRefresh() {}

    @Override
    public boolean isDisplayable() {
      return false;
    }
  }

  private static final class BlockingGtpConsole extends GtpConsolePane {
    private CountDownLatch lineEntered;
    private CountDownLatch lineReleased;

    private BlockingGtpConsole() {
      super(null);
    }

    private void initialize() {
      lineEntered = new CountDownLatch(1);
      lineReleased = new CountDownLatch(1);
    }

    @Override
    public boolean isVisible() {
      return true;
    }

    @Override
    public void addLine(String line) {
      blockLine();
    }

    @Override
    public void addErrorLine(String line) {
      blockLine();
    }

    private void blockLine() {
      lineEntered.countDown();
      try {
        if (!lineReleased.await(2, TimeUnit.SECONDS)) {
          throw new AssertionError("timed out waiting to release parser line");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(interrupted);
      }
    }

    private boolean awaitLine() throws InterruptedException {
      return lineEntered.await(1, TimeUnit.SECONDS);
    }

    private void releaseLine() {
      lineReleased.countDown();
    }
  }

  private static final class CleanupRecordingLeelaz extends Leelaz {
    private int readBoardCleanupCount;

    private CleanupRecordingLeelaz() throws IOException {
      super("");
    }

    @Override
    public void failReadBoardGmaEngineRestore(String detail) {
      readBoardCleanupCount++;
      super.failReadBoardGmaEngineRestore(detail);
    }
  }

  private static final class DeferredDiagnosticLeelaz extends Leelaz {
    private final CountDownLatch cleanupReached = new CountDownLatch(1);
    private final CountDownLatch allowCleanupToFinish = new CountDownLatch(1);
    private final CountDownLatch diagnosticShown = new CountDownLatch(1);
    private final AtomicInteger diagnosticCount = new AtomicInteger();
    private final AtomicBoolean diagnosticOnEdt = new AtomicBoolean();
    private final AtomicBoolean diagnosticRanWithNullConfig = new AtomicBoolean();
    private final AtomicReference<Throwable> diagnosticFailure = new AtomicReference<>();
    private volatile boolean diagnosticModal = true;

    private DeferredDiagnosticLeelaz() throws IOException {
      super("");
    }

    @Override
    public void failReadBoardGmaEngineRestore(String detail) {
      cleanupReached.countDown();
      try {
        if (!allowCleanupToFinish.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("timed out waiting to finish reader cleanup");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(interrupted);
      }
    }

    @Override
    public void tryToDignostic(String message, boolean isModal) {
      Config config = Lizzie.config;
      try {
        if (java.awt.GraphicsEnvironment.isHeadless()) {
          Lizzie.config = null;
          diagnosticRanWithNullConfig.set(true);
          super.tryToDignostic(message, isModal);
        }
      } catch (Throwable failure) {
        diagnosticFailure.set(failure);
      } finally {
        Lizzie.config = config;
        diagnosticCount.incrementAndGet();
        diagnosticOnEdt.set(SwingUtilities.isEventDispatchThread());
        diagnosticModal = isModal;
        diagnosticShown.countDown();
      }
    }
  }

  private static final class RecoveryRecordingManager extends EngineManager {
    private int restartCount;

    private RecoveryRecordingManager(Leelaz engine) {
      super(java.util.List.of(engine));
    }

    @Override
    void restartUnresponsiveRemoteEngine(Leelaz engine) {
      restartCount++;
    }
  }

  private static final class RecoveryTransport implements EngineTransport {
    private int closeCount;

    @Override
    public void start() {}

    @Override
    public InputStream stdout() {
      return bytes("");
    }

    @Override
    public OutputStream stdin() {
      return new ByteArrayOutputStream();
    }

    @Override
    public InputStream stderr() {
      return bytes("");
    }

    @Override
    public boolean isOpen() {
      return false;
    }

    @Override
    public boolean isRecoveryRequested() {
      return true;
    }

    @Override
    public String description() {
      return "test recovery transport";
    }

    @Override
    public void close() {
      closeCount++;
    }

    @Override
    public void abort() {
      closeCount++;
    }
  }

  private static final class BlockingInputStream extends InputStream {
    private final byte[] payload;
    private final boolean fail;
    private final CountDownLatch reading = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private int offset;

    private BlockingInputStream(String payload) {
      this(payload, false);
    }

    private BlockingInputStream(String payload, boolean fail) {
      this.payload = payload.getBytes(StandardCharsets.UTF_8);
      this.fail = fail;
    }

    @Override
    public int read(byte[] buffer, int targetOffset, int length) throws IOException {
      reading.countDown();
      try {
        if (!released.await(2, TimeUnit.SECONDS)) {
          throw new IOException("timed out waiting to release test reader");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IOException(interrupted);
      }
      if (fail) {
        throw new IOException("controlled stale reader failure");
      }
      if (offset >= payload.length) {
        return -1;
      }
      int copied = Math.min(length, payload.length - offset);
      System.arraycopy(payload, offset, buffer, targetOffset, copied);
      offset += copied;
      return copied;
    }

    @Override
    public int read() throws IOException {
      byte[] single = new byte[1];
      return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
    }

    private boolean awaitRead() throws InterruptedException {
      return reading.await(1, TimeUnit.SECONDS);
    }

    private void release() {
      released.countDown();
    }
  }

  /** A local engine that is not ready yet. The test decides when its exit can be seen. */
  private static final class EndedStart implements AutoCloseable {
    private final GlobalState global = GlobalState.install();
    private final ExitingProcess process = new ExitingProcess();
    private final Leelaz engine = new Leelaz("katago gtp");
    private final EngineStartupDiagnostics diagnostics;
    private final EngineStartupDiagnostics.Attempt attempt;
    private final Object binding;

    private EndedStart(long deadlineMillis) throws Exception {
      this(deadlineMillis, null, "");
    }

    /** Without {@code child}, the engine has written {@code stdout} and the test decides its end. */
    private EndedStart(long deadlineMillis, Process child, String stdout) throws Exception {
      diagnostics =
          new EngineStartupDiagnostics(
              new EngineStartupDiagnostics.Policy(1, deadlineMillis, 40, 1024, 65_536), null);
      attempt =
          diagnostics.begin(
              "local-start",
              "MAIN_BOARD",
              List.of("katago", "gtp"),
              true,
              EngineCommandVisibility.VISIBLE,
              EngineStartupDiagnostics.Transport.OTHER);
      setField(engine, "process", child == null ? process : child);
      setField(engine, "startupDiagnosticAttempt", attempt);
      if (child == null) initializeStreams(engine, bytes(stdout), bytes("last words\n"));
      else engine.initializeStreams();
      binding = engine.currentEngineIncarnation();
      engine.started = true;
    }

    /**
     * The child answers, and the first command after that no longer reaches it. Returns the stdout
     * reader.
     */
    private Thread failOnItsAnswer() throws Exception {
      engine.isCheckingName = true;
      invokeInThread(engine, "readError", new AtomicReference<>());
      Thread stdout = invokeInThread(engine, "read", new AtomicReference<>());
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (attempt.snapshot() == null && System.nanoTime() < deadline) Thread.sleep(2);
      assertNotNull(attempt.snapshot(), "the start must fail");
      return stdout;
    }

    /** Both readers reach the end of their stream and return, whatever the close waits for. */
    private void endOutput() throws Exception {
      var failure = new AtomicReference<Throwable>();
      Thread stderr = invokeInThread(engine, "readError", failure);
      stderr.join(10_000);
      Thread stdout = invokeInThread(engine, "read", failure);
      stdout.join(10_000);
      assertFalse(stdout.isAlive(), "the reader must not wait for the exit");
      assertNull(failure.get());
    }

    private void awaitClosed() throws Exception {
      awaitField("readerTerminalCleanupInProgress", false);
    }

    private void awaitField(String name, boolean expected) throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while ((boolean) getField(engine, name) != expected && System.nanoTime() < deadline)
        Thread.sleep(2);
      assertEquals(expected, getField(engine, name), name);
    }

    private void awaitDestroyed() throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (process.destroyed.get() == 0 && System.nanoTime() < deadline) Thread.sleep(2);
      assertEquals(1, process.destroyed.get());
    }

    /** The engine ends its output, and only then its start fails. Returns the stderr reader. */
    private CountingExecutor failBeforeTheStartReturned(boolean startOwnsTheClose)
        throws Exception {
      Leelaz.UpdateEngineStartAttempt failed = engine.beginUpdateEngineStartAttempt();
      Method record =
          failed.getClass().getDeclaredMethod("recordBindingLocked", binding.getClass());
      record.setAccessible(true);
      record.invoke(failed, binding);
      CountingExecutor readers = new CountingExecutor();
      Field executor = binding.getClass().getDeclaredField("stderrExecutor");
      executor.setAccessible(true);
      executor.set(binding, readers);
      if (startOwnsTheClose) readerLine("beginReaderLine");
      endOutput();
      if (!startOwnsTheClose) awaitCloseClaim();
      failed.failClose(new IOException("start returned without a live reader"));
      if (startOwnsTheClose) readerLine("endReaderLine");
      return readers;
    }

    /** The reader's cleanup thread takes the close a moment after the reader returned. */
    private void awaitCloseClaim() throws Exception {
      Field claimed = binding.getClass().getDeclaredField("transportCloseClaimed");
      claimed.setAccessible(true);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!claimed.getBoolean(binding) && System.nanoTime() < deadline) Thread.sleep(2);
      assertTrue(claimed.getBoolean(binding), "the reader must own the close");
    }

    private void readerLine(String method) throws Exception {
      Method line = Leelaz.class.getDeclaredMethod(method, binding.getClass());
      line.setAccessible(true);
      line.invoke(engine, binding);
    }

    /** Starts a replacement and returns once it waits for the old launch. */
    private Thread replace() throws Exception {
      setField(engine, "startupDiagnosticAttempt", null);
      Thread replacement =
          new Thread(
              () -> {
                try {
                  initializeStreams(engine, bytes(""), bytes(""));
                } catch (Exception failure) {
                  throw new AssertionError(failure);
                }
              },
              "test-replacement");
      replacement.setDaemon(true);
      replacement.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (replacement.isAlive()
          && replacement.getState() != Thread.State.WAITING
          && System.nanoTime() < deadline) Thread.sleep(2);
      return replacement;
    }

    /** Far below the deadline of a launch whose output never completes. */
    private void finishReplacement(Thread replacement) throws Exception {
      replacement.join(10_000);
      assertFalse(replacement.isAlive(), "a replacement must not wait for the old launch's exit");
      assertNotSame(binding, engine.currentEngineIncarnation());
    }

    /** The final record. A replacement can be done a moment before the collector completes it. */
    private JSONObject diagnostic() throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (attempt.collectingOutput() && System.nanoTime() < deadline) Thread.sleep(2);
      assertFalse(attempt.collectingOutput(), "the record must be completed");
      return attempt.snapshot().toJson();
    }

    private String terminalReason() throws Exception {
      return diagnostic()
          .getJSONObject("sources")
          .getJSONObject("process-tail")
          .getString("terminalReason");
    }

    @Override
    public void close() {
      engine.forceQuit();
      diagnostics.close();
      global.close();
    }
  }

  /** Stops listening, answers once, and writes the rest and ends only when told to. */
  public static final class LeavingEngine {
    private static Process start(Path goOn, int lines) throws IOException {
      return new ProcessBuilder(
              ProcessHandle.current().info().command().orElseThrow(),
              "-cp",
              System.getProperty("java.class.path"),
              LeavingEngine.class.getName(),
              goOn.toString(),
              String.valueOf(lines))
          .start();
    }

    public static void main(String[] args) throws Exception {
      System.in.close();
      System.out.println("= KataGo");
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (!Files.exists(Path.of(args[0])) && System.nanoTime() < deadline) Thread.sleep(5);
      for (int line = 1; line <= Integer.parseInt(args[1]) && !System.out.checkError(); line++)
        System.out.println("line " + line);
      System.err.println("last words");
      System.exit(17);
    }
  }

  /** Notes who waits for a reader to end. */
  private static final class CountingExecutor extends ScheduledThreadPoolExecutor {
    private final List<Thread> waiters = new CopyOnWriteArrayList<>();

    private CountingExecutor() {
      super(1);
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
      waiters.add(Thread.currentThread());
      return super.awaitTermination(timeout, unit);
    }

    private long awaitedBy(Thread waiter) {
      return waiters.stream().filter(waiter::equals).count();
    }
  }

  private static final class ExitingProcess extends RecordingProcess {
    private final AtomicInteger destroyed = new AtomicInteger();
    private volatile Integer exit;

    private void exit(int code) {
      exit = code;
    }

    @Override
    public int exitValue() {
      Integer code = exit;
      if (code == null) throw new IllegalThreadStateException();
      return code;
    }

    @Override
    public void destroy() {
      destroyed.incrementAndGet();
    }

    @Override
    public boolean isAlive() {
      return exit == null;
    }
  }

  private static class RecordingProcess extends Process {
    private int destroyCount;
    private Leelaz readerOwner;
    private int readerLinesInProgressAtDestroy = -1;

    private void observeReaderLines(Leelaz owner) {
      readerOwner = owner;
    }

    @Override
    public OutputStream getOutputStream() {
      return new ByteArrayOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return bytes("");
    }

    @Override
    public InputStream getErrorStream() {
      return bytes("");
    }

    @Override
    public int waitFor() {
      return 0;
    }

    @Override
    public int exitValue() {
      return 0;
    }

    @Override
    public void destroy() {
      destroyCount++;
      if (readerOwner != null) {
        try {
          Object binding = getField(readerOwner, "readerStreamBinding");
          Field linesInProgress = binding.getClass().getDeclaredField("linesInProgress");
          linesInProgress.setAccessible(true);
          readerLinesInProgressAtDestroy = linesInProgress.getInt(binding);
        } catch (Exception reflectionFailure) {
          throw new AssertionError(reflectionFailure);
        }
      }
    }

    @Override
    public boolean isAlive() {
      return true;
    }
  }

  /** A command pipe that fails, in the transport's own words, on a command carrying {@code text}. */
  private static final class RejectingOutput extends OutputStream {
    private final String text;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

    private RejectingOutput(String text) {
      this.text = text;
    }

    @Override
    public synchronized void write(int value) {
      pending.write(value);
    }

    @Override
    public synchronized void flush() throws IOException {
      String command = pending.toString(StandardCharsets.UTF_8);
      pending.reset();
      if (command.contains(text)) {
        throw new IOException("ChannelExec[user@203.0.113.5:22] closed: PrivateTransportW2");
      }
    }
  }

  private static final class ThrowingProcess extends RecordingProcess {
    @Override
    public void destroy() {
      super.destroy();
      throw new IllegalStateException("controlled process destroy failure");
    }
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
