package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.EngineFailedMessage.DiagnosticActionResult;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.logging.LogCategories;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtRepairContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

class AnalysisEngineSshDiagnosticsTest {
  private static final String SECRET = "OpaqueAnalysisRemoteText8B2";

  @Test
  void sshStdoutEofKeepsTheSameConnectionsLateStderrForTheLocalWindow() throws Exception {
    try (var session = new RemoteSession()) {
      var failureHandled = new CountDownLatch(1);
      session.engine.setFailureCallback(
          result -> session.engine.closeAfterFailure(restore -> failureHandled.countDown()));
      session.stdout.close();
      assertTrue(failureHandled.await(2, TimeUnit.SECONDS));
      session.awaitCollectingTail();
      assertTrue(session.attempt.collectingOutput());
      assertEquals(1, session.backendClosed.getCount());

      session.stderr.writeLine(SECRET);
      session.stderr.close();
      session.assertStopped();
      var diagnostic = session.attempt.snapshot();
      assertEquals("completed", diagnostic.toJson().getString("collectionState"));
      assertEquals("[SSH stderr omitted]", diagnostic.toJson().getString("stderr"));
      assertTrue(session.localText().contains(SECRET));
      assertEquals(session.attempt.id(), diagnostic.attemptId());
      assertEquals("analysis-fixture", diagnostic.engineId());
      assertEquals("WHOLE_GAME_ANALYSIS", diagnostic.toJson().getString("launchPurpose"));
      assertFalse(diagnostic.toJson().getJSONObject("launch").has("readerIncarnation"));
      session.assertNoSharedSecret();
    }
  }

  @ParameterizedTest
  @CsvSource({"shutdown,false", "replacement,false", "applicationExit,false", "shutdown,true"})
  void explicitRetirementStopsAnActiveSshDrain(String retirement, boolean ready) throws Exception {
    Field exitFence = AnalysisEngine.class.getDeclaredField("resourcesShuttingDown");
    exitFence.setAccessible(true);
    boolean previousExitFence = exitFence.getBoolean(null);
    try (var session = new RemoteSession()) {
      if (ready) session.attempt.ready();
      session.stdout.close();
      session.awaitOutputDrain();
      synchronized (session.stderr) {
        switch (retirement) {
          case "replacement" -> session.engine.normalQuitWithRestoreResult(null);
          case "applicationExit" -> AnalysisEngine.shutdownAllResources();
          default -> session.engine.shutdown();
        }
        // Bytes already in the pipe can still arrive while the transport closes.
        session.stderr.writeLine(SECRET);
        assertFalse(session.attempt.collectingOutput());
      }
      session.assertStopped(); // The fixture clock stays frozen before the drain deadline.
      assertFalse(session.localText().contains(SECRET));
      assertTrue(
          ((RecordingConsole) Lizzie.gtpConsole).lines.stream().noneMatch(line -> line.contains(SECRET)));
      if (ready) assertNull(session.attempt.snapshot());
      else {
        var tail =
            session.attempt.snapshot().toJson().getJSONObject("sources").getJSONObject("process-tail");
        assertEquals("cancelled", tail.getString("terminalReason"));
      }
    } finally {
      // Application exit fences later analysis starts, and later tests in this JVM start engines.
      exitFence.setBoolean(null, previousExitFence);
    }
  }

  @Test
  void sshStderrThatNeverEndsUsesTheAttemptDeadlineAndClosesItsReaders() throws Exception {
    try (var session = new RemoteSession()) {
      session.stderr.writeLine(SECRET);
      await(() -> session.localText().contains(SECRET));
      session.stdout.close();
      session.awaitCollectingTail();
      session.now.set(
          TimeUnit.MILLISECONDS.toNanos(
              EngineStartupDiagnostics.Policy.production().deadlineMillis()));

      session.assertStopped();
      var diagnostic = session.attempt.snapshot().toJson();
      assertEquals("partial", diagnostic.getString("collectionState"));
      assertEquals(
          "timeout",
          diagnostic
              .getJSONObject("sources")
              .getJSONObject("process-tail")
              .getString("terminalReason"));
      assertEquals("[SSH stderr omitted]", diagnostic.getString("stderr"));
      assertTrue(session.localText().contains(SECRET));
      session.assertNoSharedSecret();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void readyAnalysisEngineKeepsRuntimeStderrOnlyInItsLocalWindow(boolean stderrEnds)
      throws Exception {
    try (var session = new RemoteSession()) {
      session.attempt.ready();
      session.stdout.close();
      // The stdout reader has claimed cleanup before this connection emits its final error.
      session.awaitOutputDrain();
      session.stderr.writeLine(SECRET);
      await(() -> session.localText().contains(SECRET));
      if (stderrEnds) {
        session.stderr.close();
      } else {
        session.now.set(TimeUnit.MILLISECONDS.toNanos(
            EngineStartupDiagnostics.Policy.production().deadlineMillis()));
      }
      session.assertStopped();
      assertTrue(session.localText().contains(SECRET));
      assertNull(session.attempt.snapshot());
      assertTrue(session.published.isEmpty());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void normalSshShutdownCancelsBeforeEofWithoutInventingAFailure(boolean ready) throws Exception {
    try (var session = new RemoteSession()) {
      if (ready) session.attempt.ready();
      session.engine.shutdown();
      session.assertStopped();
      assertFalse(session.attempt.collectingOutput());
      assertNull(session.attempt.snapshot());
      assertTrue(session.published.isEmpty());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void delayedManualDiagnosticFollowsTheReasonForClosingSsh(boolean userShutdown) throws Exception {
    try (var session = new RemoteSession()) {
      set(session.engine, "isPreLoad", false);
      session.stderr.writeLine(SECRET);
      session.stderr.close();
      await(() -> session.stderrReader().isTerminated());
      // Let the readers and transport finish while the diagnostic callback is queued on Swing.
      SwingUtilities.invokeAndWait(() -> {
        if (userShutdown) session.engine.shutdown();
        else session.stdout.close();
        try {
          session.assertStopped();
        } catch (Exception e) {
          throw new AssertionError(e);
        }
      });
      SwingUtilities.invokeAndWait(() -> {});
      assertSame(userShutdown ? null : session.attempt, session.engine.displayed);
      assertTrue(session.localText().contains(SECRET));
    }
  }

  @Test
  void sshReaderExceptionDoesNotPrintItsRemoteTextToSystemErr() throws Exception {
    PrintStream previous = System.err;
    var capture = new ByteArrayOutputStream();
    try (var stderr = new PrintStream(capture, true, StandardCharsets.UTF_8);
        var session = new RemoteSession()) {
      System.setErr(stderr);
      session.stderr.fail(new IOException(SECRET));
      await(() -> session.stderrReader().isTerminated());
      session.stdout.close();
      session.assertStopped();
      assertFalse(capture.toString(StandardCharsets.UTF_8).contains(SECRET));
      assertEquals(
          "read-error",
          session
              .attempt
              .snapshot()
              .toJson()
              .getJSONObject("sources")
              .getJSONObject("process-tail")
              .getString("terminalReason"));
      session.assertNoSharedSecret();
    } finally {
      System.setErr(previous);
    }
  }

  @Test
  void sshJsonWarningsStayLocalForDedicatedExternalAndSharedForegroundCarriers() throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger(LogCategories.ENGINE);
    Level previousLevel = logger.getLevel();
    var events = new ListAppender<ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    logger.setLevel(Level.WARN);
    GtpConsolePane previousConsole = Lizzie.gtpConsole;
    RecordingConsole console = allocate(RecordingConsole.class);
    console.lines = new CopyOnWriteArrayList<>();
    Lizzie.gtpConsole = console;
    try {
      for (String carrier :
          List.of(
              "java-ssh",
              "external-ssh",
              "shared-ssh",
              "shared-external-ssh",
              "shared-hidden",
              "public-local")) {
        AnalysisEngine engine = bareEngine();
        if (carrier.equals("java-ssh")) engine.useJavaSSH = true;
        if (carrier.equals("external-ssh")) set(engine, "engineCommand", "plink " + SECRET);
        if (carrier.startsWith("shared-")) {
          Leelaz foreground = allocate(Leelaz.class);
          foreground.useJavaSSH = carrier.equals("shared-ssh");
          // The foreground owner's own saved command, shown to the user, still launches SSH.
          if (carrier.equals("shared-external-ssh")) foreground.engineCommand = "ssh " + SECRET;
          Field visibility = Leelaz.class.getDeclaredField("engineCommandVisibility");
          visibility.setAccessible(true);
          visibility.set(
              foreground,
              carrier.equals("shared-external-ssh")
                  ? EngineCommandVisibility.VISIBLE
                  : EngineCommandVisibility.HIDDEN);
          set(engine, "sharedForegroundEngine", foreground);
        }
        Method sshDialog = AnalysisEngine.class.getDeclaredMethod("usesSshDiagnostics");
        sshDialog.setAccessible(true);
        assertEquals(carrier.endsWith("ssh"), sshDialog.invoke(engine), carrier);
        Method report =
            AnalysisEngine.class.getDeclaredMethod("reportJsonDiagnostic", JSONObject.class);
        report.setAccessible(true);
        events.list.clear();
        console.lines.clear();
        report.invoke(engine, new JSONObject().put("warning", SECRET));
        assertEquals(1, events.list.size());
        String shared = events.list.get(0).getFormattedMessage();
        assertEquals(
            carrier.equals("public-local"), shared.contains(SECRET), carrier + ": " + shared);
        assertEquals(1, console.lines.size());
        assertTrue(console.lines.get(0).contains(SECRET), carrier);
      }
    } finally {
      Lizzie.gtpConsole = previousConsole;
      logger.detachAppender(events);
      logger.setLevel(previousLevel);
      events.stop();
    }
  }

  private static final class RemoteSession implements AutoCloseable {
    private final AtomicLong now = new AtomicLong();
    private final CopyOnWriteArrayList<EngineStartupDiagnostic> published =
        new CopyOnWriteArrayList<>();
    private final EngineStartupDiagnostics diagnostics =
        new EngineStartupDiagnostics(
            EngineStartupDiagnostics.Policy.production(), published::add, now::get);
    private final EngineStartupDiagnostics.Attempt attempt =
        diagnostics.begin(
            "analysis-fixture",
            "WHOLE_GAME_ANALYSIS",
            List.of("remote-engine", SECRET),
            false,
            EngineCommandVisibility.VISIBLE,
            EngineStartupDiagnostics.Transport.SSH);
    private final ControlledInput stdout = new ControlledInput();
    private final ControlledInput stderr = new ControlledInput();
    private final CountDownLatch backendClosed = new CountDownLatch(1);
    private final RecordingEngine engine;
    private final Object resources;
    private final GtpConsolePane previousConsole;
    private final LizzieFrame previousFrame;

    private RemoteSession() throws Exception {
      previousFrame = Lizzie.frame;
      Lizzie.frame = allocate(RecordingFrame.class);
      previousConsole = Lizzie.gtpConsole;
      RecordingConsole console = allocate(RecordingConsole.class);
      console.lines = new CopyOnWriteArrayList<>();
      Lizzie.gtpConsole = console;
      engine = bareEngine();
      engine.useJavaSSH = true;
      engine.javaSSH =
          new AnalysisEngineSSHController(engine, "fixture.invalid", "22", true) {
            @Override
            public void close() {
              super.close();
              stdout.close();
              stderr.close();
              backendClosed.countDown();
            }
          };
      set(engine, "startupDiagnosticAttempt", attempt);
      Method initialize =
          AnalysisEngine.class.getDeclaredMethod(
              "initializeStreams", InputStream.class, OutputStream.class, InputStream.class);
      initialize.setAccessible(true);
      initialize.invoke(engine, stdout, new ByteArrayOutputStream(), stderr);
      resources = get(engine, "readerResources");
      Method start = resources.getClass().getDeclaredMethod("start");
      start.setAccessible(true);
      start.invoke(resources);
      assertTrue(stdout.reading.await(2, TimeUnit.SECONDS));
      assertTrue(stderr.reading.await(2, TimeUnit.SECONDS));
    }

    private void awaitCollectingTail() throws Exception {
      await(() -> attempt.snapshot() != null);
      awaitOutputDrain();
      assertEquals("collecting", attempt.snapshot().toJson().getString("collectionState"));
    }

    private void awaitOutputDrain() throws Exception {
      // The cleanup owner must actually wait, so this fails if it closes SSH immediately at EOF.
      await(
          () -> {
            Thread cleanup = (Thread) get(resources, "cleanup");
            return backendClosed.getCount() == 0
                || (cleanup != null && cleanup.getState() == Thread.State.TIMED_WAITING);
          });
      assertEquals(1, backendClosed.getCount(), "Backend closed before the final stderr");
    }

    private ExecutorService stderrReader() throws Exception {
      return (ExecutorService) get(resources, "executorErr");
    }

    private void assertStopped() throws Exception {
      ((CompletableFuture<?>) get(resources, "closed")).get(5, TimeUnit.SECONDS);
      for (String field : List.of("executor", "executorErr"))
        assertTrue(((ExecutorService) get(resources, field)).awaitTermination(2, TimeUnit.SECONDS));
      assertEquals(0, backendClosed.getCount());
    }

    private String localText() throws Exception {
      return ((LocalEngineFailureOutput) get(resources, "localOutput")).appendTo("Startup failed");
    }

    private void assertNoSharedSecret() {
      assertFalse(published.isEmpty());
      for (var snapshot : published)
        assertFalse((snapshot.toJson() + snapshot.shareText()).contains(SECRET));
    }

    @Override
    public void close() throws Exception {
      try {
        attempt.cancel();
        engine.shutdown();
        stdout.close();
        stderr.close();
        assertStopped();
        SwingUtilities.invokeAndWait(() -> {});
      } finally {
        diagnostics.close();
        Lizzie.gtpConsole = previousConsole;
        Lizzie.frame = previousFrame;
      }
    }
  }

  /**
   * A connection pipe with controlled EOF and failure; no socket, shell or SSH server is involved.
   */
  private static final class ControlledInput extends InputStream {
    private final CountDownLatch reading = new CountDownLatch(1);
    private final ArrayDeque<Byte> bytes = new ArrayDeque<>();
    private boolean ended;
    private IOException failure;

    private synchronized void writeLine(String line) {
      assertFalse(ended, "Backend closed before its late output");
      for (byte value : (line + "\n").getBytes(StandardCharsets.UTF_8)) bytes.add(value);
      notifyAll();
    }

    private synchronized void fail(IOException error) {
      failure = error;
      notifyAll();
    }

    @Override
    public synchronized int read() throws IOException {
      reading.countDown();
      while (bytes.isEmpty() && !ended && failure == null) {
        try {
          wait();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IOException("Controlled reader interrupted", interrupted);
        }
      }
      if (!bytes.isEmpty()) return bytes.removeFirst() & 0xff;
      if (failure != null) throw failure;
      return -1;
    }

    @Override
    public synchronized int read(byte[] target, int offset, int length) throws IOException {
      if (length == 0) return 0;
      int first = read();
      if (first < 0) return -1;
      target[offset] = (byte) first;
      int count = 1;
      while (count < length && !bytes.isEmpty()) target[offset + count++] = bytes.removeFirst();
      return count;
    }

    @Override
    public synchronized void close() {
      ended = true;
      notifyAll();
    }
  }

  private static final class RecordingFrame extends LizzieFrame {
    @Override
    public void requestProblemListRefresh() {}
  }

  private static final class RecordingConsole extends GtpConsolePane {
    private List<String> lines;

    private RecordingConsole() {
      super(null);
    }

    @Override
    public void addLine(String line) {
      lines.add(line);
    }

    @Override
    public void addErrorLine(String line) {
      lines.add(line);
    }
  }

  private static final class RecordingEngine extends AnalysisEngine {
    private EngineStartupDiagnostics.Attempt displayed;

    private RecordingEngine() throws IOException {
      super(false);
    }

    @Override
    public DiagnosticActionResult tryToDignostic(
        String message, TensorRtRepairContext context, EngineStartupDiagnostics.Attempt attempt) {
      displayed = attempt;
      return DiagnosticActionResult.ofRepairChoice(true);
    }
  }

  private static RecordingEngine bareEngine() throws Exception {
    RecordingEngine engine = allocate(RecordingEngine.class);
    set(engine, "resourceBundle", Lizzie.resourceBundle);
    set(engine, "analyzeMap", new ConcurrentHashMap<>());
    set(engine, "isPreLoad", true);
    set(engine, "isLoaded", true);
    return engine;
  }

  private static void await(Callable<Boolean> condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (!condition.call() && System.nanoTime() < deadline) Thread.sleep(5);
    assertTrue(condition.call(), "Controlled reader condition did not complete");
  }

  private static void set(Object target, String name, Object value) throws Exception {
    Field field = AnalysisEngine.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static Object get(Object target, String name) throws Exception {
    Class<?> type = target instanceof AnalysisEngine ? AnalysisEngine.class : target.getClass();
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }
}
