package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.logging.DiagnosticBundleExporter;
import featurecat.lizzie.logging.DiagnosticBundleRequest;
import featurecat.lizzie.logging.DiagnosticModule;
import featurecat.lizzie.logging.EngineObservation;
import featurecat.lizzie.logging.LoggingLimits;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.LoggingSettings;
import featurecat.lizzie.logging.SharedDiagnosticLogs;
import featurecat.lizzie.logging.TraceScope;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.util.Utils;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Engine replies can become later commands when restoring parameters or foreground rules. */
class ProtectedGtpCommandLogTest {
  private static final String REPLY_CANARY = "OpaqueGmaReplyQ7";
  private static final String ERROR_CANARY = "OpaqueWriteErrorR8";

  enum Mode {
    VISIBLE_LOCAL,
    HIDDEN_LOCAL,
    JAVA_SSH,
    EXTERNAL_SSH;

    boolean protectedOutput() {
      return this != VISIBLE_LOCAL;
    }
  }

  @TempDir Path tempDir;
  private Config previousConfig;
  private Leelaz previousPrimary;
  private Leelaz previousSecondary;
  private GtpConsolePane previousConsole;
  private LizzieFrame previousFrame;
  private LoggingRuntime runtime;
  private Leelaz engine;

  @BeforeEach
  void setUp() throws Exception {
    previousConfig = Lizzie.config;
    previousPrimary = Lizzie.leelaz;
    previousSecondary = Lizzie.leelaz2;
    previousConsole = Lizzie.gtpConsole;
    previousFrame = Lizzie.frame;
    LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
    runtime =
        LoggingRuntime.initialize(
            new WorkDirectoryResolution(tempDir, List.of()),
            new LoggingLimits(128, 32, 64, 32, 7, 1_000_000, 256_000));
    runtime.applySettings(
        LoggingSettings.defaults()
            .withDiagnosticsEnabled(true)
            .withDiagnosticModules(EnumSet.of(DiagnosticModule.ENGINE, DiagnosticModule.GTP_SUMMARY)));
    runtime.startFullTrace(EnumSet.of(TraceScope.ENGINE_GTP));
    runtime.captureStandardError();
    Lizzie.config = ConfigTestHelper.createForTests(tempDir);
    Lizzie.config.config = new JSONObject();
    Lizzie.config.extraMode = ExtraMode.Normal;
    Lizzie.frame = allocate(LizzieFrame.class);
    Lizzie.gtpConsole = null;
    Lizzie.setPrimaryEngine(null);
    Lizzie.leelaz2 = null;
  }

  @AfterEach
  void tearDown() throws Exception {
    try {
      if (engine != null) engine.retireReadBoardGmaSession();
      SwingUtilities.invokeAndWait(() -> {});
    } finally {
      if (runtime != null) runtime.shutdown();
      Lizzie.config = previousConfig;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.gtpConsole = previousConsole;
      Lizzie.frame = previousFrame;
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"legacy", "public", "older-writer"})
  void startupRulesAndTheirReadbackUseTheSavedSourcesVisibility(String source) throws Exception {
    RecordingOutput output = prepare(Mode.VISIBLE_LOCAL, false);
    engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules"));
    Lizzie.frame = null;
    String rules = new JSONObject().put("extension", REPLY_CANARY).toString();
    Config config = Lizzie.config;
    config.uiConfig = new JSONObject();
    config.autoLoadKataRules = true;
    config.kataRules = rules;
    if (!source.equals("legacy")) {
      // An older app may replace kata-rules while leaving a previous public value's marker.
      String previous = source.equals("public") ? rules : "japanese";
      new Config.RulesReadback(previous, false).writePreference(config.uiConfig, "kata-rules");
    }
    config.uiConfig.put("kata-rules", rules);
    engine.confirmKataRulesAfterStartup(false);
    respond(output, "kata-set-rules " + rules, "");
    respond(output, "kata-get-rules", rules);
    assertEquals(REPLY_CANARY, engine.currentConfirmedRules().string("extension"));
    boolean protect = !source.equals("public");
    var bundle = exportBundle();
    if (protect) {
      assertNoCanaries(bundle);
      assertTrue(trace(bundle).contains("gtp raw command=<hidden-command>"), trace(bundle));
    } else {
      assertTrue(trace(bundle).contains("kata-set-rules " + rules), trace(bundle));
      assertTrue(trace(bundle).lines().anyMatch(line -> line.contains("gtp raw response=")
          && line.contains(REPLY_CANARY)), trace(bundle));
    }
    assertEquals(protect, config.currentRulesReadback().protectedOutput());
  }

  /** Rules saved before disclosure markers existed are public when they only spell a preset. */
  @Test
  void legacyRulesThatSpellAnOfficialPresetLeaveALocalEngineVisible() throws Exception {
    RecordingOutput output = prepare(Mode.VISIBLE_LOCAL, false);
    engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules"));
    Lizzie.frame = null;
    String rules = KataGoRules.parse("chinese").orElseThrow().toGtpArgument();
    Config config = Lizzie.config;
    config.uiConfig = new JSONObject().put("kata-rules", rules);
    config.autoLoadKataRules = true;
    config.kataRules = rules;
    assertFalse(config.startupRulesPreference().protectedOutput());
    engine.confirmKataRulesAfterStartup(false);
    respond(output, "kata-set-rules " + rules, "");
    respond(output, "kata-get-rules", rules);
    assertFalse(engine.currentConfirmedRules().protectedOutput());
    assertFalse(config.currentRulesReadback().protectedOutput());
    var bundle = exportBundle();
    assertTrue(trace(bundle).contains("kata-set-rules " + rules), trace(bundle));

    // The same fields with one value no preset has are still of unknown origin.
    String custom = new JSONObject(rules).put("ko", "SITUATIONAL").toString();
    config.uiConfig.put("kata-rules", custom);
    config.kataRules = custom;
    assertTrue(config.startupRulesPreference().protectedOutput());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void webSocketRulesAndEchoesStayOutOfGtpLogsAndBundle(boolean hiddenLaunch) throws Exception {
    String command = RemoteComputeConfig.COMMAND_CUSTOM_WS;
    RecordingOutput output = prepare(hiddenLaunch ? "encryption||" + Utils.doEncrypt2(command) : command,
        false, false);
    String rulesCommand = "kata-set-rules " + new JSONObject().put("extension", REPLY_CANARY);
    engine.sendCommand(rulesCommand);
    assertTrue(output.commands().contains(rulesCommand));
    engine.processCommandResponseLineForTest("? " + ERROR_CANARY + REPLY_CANARY);
    SharedDiagnosticLogs.assertAppAndBundle(
        runtime, "gtp command=<hidden-command>", REPLY_CANARY, ERROR_CANARY);
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void tabSeparatedConsoleCommandSharesOnlyPermittedMetadata(Mode mode) throws Exception {
    RecordingOutput output = prepare(mode, false);
    String filename = "PrivateConsoleGame.sgf";
    String command = "42loadsgf\t" + filename;
    assertTrue(engine.sendRawConsoleCommand(command));
    assertTrue(output.rawCommands().contains(command), output.rawCommands().toString());
    engine.processCommandResponseLineForTest("=42");
    if (mode.protectedOutput()) {
      SharedDiagnosticLogs.assertAppAndBundle(
          runtime, "gtp command=<hidden-command> outcome=ok", filename);
    } else {
      SharedDiagnosticLogs.assertAppAndBundle(runtime, "gtp command=loadsgf outcome=ok");
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void primaryEngineParameterObservationUsesTheConnectionsVisibility(Mode mode) throws Exception {
    RecordingOutput output = prepare(mode, false);
    // A settings edit does not replace the connected transport.
    engine.useJavaSSH = engine.isSSH = false;
    String parameter = "humanSLProfile";
    String value = "rank_7k";
    String command = "kata-set-param " + parameter + " " + value;
    engine.sendCommand(command);
    assertTrue(output.commands().contains(command), output.commands().toString());
    if (mode.protectedOutput()) {
      SharedDiagnosticLogs.assertAppAndBundle(
          runtime, "engine event=dynamic-parameter", parameter, value);
    } else {
      SharedDiagnosticLogs.assertAppAndBundle(runtime, parameter + "=" + value);
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void rejectedSnapshotUsesTheRespondingReadersVisibility(Mode mode) throws Exception {
    prepare(mode, false);
    Path snapshot = Files.writeString(tempDir.resolve("PrivateSnapshotCanary.sgf"), "(;)");
    boolean ssh = mode == Mode.JAVA_SSH || mode == Mode.EXTERNAL_SSH;
    String restoreCommand = ssh ? "set_position B A3 W C1" : "loadsgf " + snapshot.toAbsolutePath();
    try (var wire = ExactSnapshotRestoreProtocolFixture.installAsync(engine, command -> {
      // Changing the settings after dispatch cannot change this reader's disclosure policy.
      engine.isSSH = engine.useJavaSSH = false;
      return ExactSnapshotRestoreProtocolFixture.Response.error(REPLY_CANARY);
    })) {
      var failure = assertThrows(ExactSnapshotEngineRestore.Failure.class, () -> {
        if (ssh) {
          engine.restoreInBandForExactSnapshotRestore(restoreCommand, null,
              engine.captureBoardSyncExactSnapshotRestoreAdmission(), () -> {}, null);
        } else {
          engine.loadSgf(snapshot, () -> {});
        }
      });
      assertTrue(wire.commands().contains(restoreCommand));
      assertEquals(ExactSnapshotEngineRestore.FailureCategory.GTP_ERROR, failure.category());
      failure.printStackTrace();
      if (mode.protectedOutput()) {
        SharedDiagnosticLogs.assertAppAndBundle(
            runtime, ssh ? "GTP snapshot restore failed" : "GTP loadsgf failed",
            REPLY_CANARY, ssh ? restoreCommand : snapshot.getFileName().toString());
      } else {
        assertTrue(failure.getMessage().contains(snapshot.toString()), failure.getMessage());
        SharedDiagnosticLogs.assertAppAndBundle(runtime, REPLY_CANARY);
      }
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void failedEngineGameParameterRestoreKeepsTheCommandAndCauseWithinItsPolicy(Mode mode)
      throws Exception {
    RecordingOutput output = prepare(mode, true);
    var result = new CompletableFuture<String>();
    String restoredValue = "0.184762935";
    String command = "kata-set-params {\"playoutDoublingAdvantage\":" + restoredValue + "}";
    engine.confirmEngineGameCommand(
        null, engine.captureEngineIncarnationFence(), command, null,
        () -> result.complete("ok"), result::complete);
    String detail = result.get(2, TimeUnit.SECONDS);
    assertTrue(output.commands().contains(command));
    assertFalse(detail.equals("ok"), detail);
    if (mode.protectedOutput()) {
      assertFalse(detail.contains(restoredValue), detail);
      SharedDiagnosticLogs.assertAppAndBundle(
          runtime, "Engine-game command <hidden-command> could not be sent", restoredValue, ERROR_CANARY);
    } else {
      SharedDiagnosticLogs.assertAppAndBundle(runtime, ERROR_CANARY);
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void finalStopRejectionUsesTheBorrowedReadersVisibility(Mode mode) throws Exception {
    prepare(mode, false);
    var lease = activateForegroundLease();
    var restored = new CompletableFuture<Boolean>();
    assertTrue(lease.release(() -> restored.complete(true), () -> restored.complete(false)));
    // Settings may already describe a different launch when this reader responds.
    engine.setEngineCommand("katago gtp");
    engine.useJavaSSH = false;
    String response = "?800000001 " + REPLY_CANARY;
    dispatchLeaseResponse(response);
    assertFalse(restored.get(3, TimeUnit.SECONDS));
    assertEquals(Leelaz.ForegroundAnalysisLeaseFailure.FINAL_STOP_ERROR_RESPONSE,
        lease.failureReason().orElseThrow());
    if (mode.protectedOutput()) {
      SharedDiagnosticLogs.assertAppAndBundle(runtime,
          "final stop command failed: " + EngineCommandVisibility.HIDDEN_VALUE, REPLY_CANARY);
    } else {
      SharedDiagnosticLogs.assertAppAndBundle(runtime, "final stop command failed: " + response);
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void borrowedForegroundCommandsAndRestoredRulesUseTheOriginalReadersVisibility(Mode mode) throws Exception {
    prepare(mode, false);
    Leelaz comparison = new Leelaz("katago gtp");
    comparison.isLoaded = comparison.started = comparison.isKatago = true;
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = comparison;
    EngineObservation.ensureStarted(comparison, "MAIN_BOARD");
    Board previousBoard = Lizzie.board;
    try (var borrowedWire = ExactSnapshotRestoreProtocolFixture.installAsync(engine,
             command -> "stop".equals(command) ? null : ExactSnapshotRestoreProtocolFixture.Response.success());
         var comparisonWire = ExactSnapshotRestoreProtocolFixture.installAsync(comparison,
             command -> ExactSnapshotRestoreProtocolFixture.Response.success())) {
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.setHistory(new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight)));
      Lizzie.board = board;
      String publicRulesCommand = "kata-set-rules japanese";
      engine.sendCommand(publicRulesCommand);
      assertTrue(comparisonWire.commands().contains(publicRulesCommand));
      borrowedWire.awaitResponses();
      comparisonWire.awaitResponses();
      var lease = activateForegroundLease();
      Lizzie.config.analysisReuseCurrentEngine = true;
      AnalysisEngine analysis = new AnalysisEngine(false);
      String parameterCommand = "kata-set-param humanSLProfile rank_5k";
      assertTrue(analysis.sendCommand(parameterCommand));
      assertTrue(borrowedWire.commands().contains(parameterCommand));
      if (mode.protectedOutput()) {
        SharedDiagnosticLogs.assertAppAndBundle(
            runtime, "engine event=dynamic-parameter", "humanSLProfile", "rank_5k");
      } else {
        SharedDiagnosticLogs.assertAppAndBundle(runtime, "humanSLProfile=rank_5k");
      }
      String rules = "{\"koRule\":\"POSITIONAL\",\"source\":\"" + REPLY_CANARY + "\"}";
      assertTrue(lease.setRestoreRules(rules));
      var restored = new CompletableFuture<Boolean>();
      assertTrue(lease.release(() -> restored.complete(true), () -> restored.complete(false)));
      dispatchLeaseResponse("=800000001");
      dispatchLeaseResponse("");
      assertTrue(restored.get(3, TimeUnit.SECONDS));

      String restoreCommand = "kata-set-rules " + rules;
      assertTrue(borrowedWire.commands().contains(restoreCommand), borrowedWire.commands().toString());
      assertTrue(comparisonWire.commands().stream().anyMatch(command -> command.startsWith("boardsize ")),
          comparisonWire.commands().toString());
      Map<String, String> bundle = exportBundle();
      assertTrue(trace(bundle).contains(publicRulesCommand), trace(bundle));
      if (mode.protectedOutput()) {
        assertNoCanaries(bundle);
        assertTrue(trace(bundle).contains("gtp raw command=<hidden-command>"), trace(bundle));
      } else {
        assertTrue(trace(bundle).contains(restoreCommand), trace(bundle));
      }
      assertFalse(comparisonWire.commands().contains(restoreCommand), comparisonWire.commands().toString());
    } finally {
      Lizzie.board = previousBoard;
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void gmaRestoresTheReplyOnWireWithoutSharingProtectedCommandText(Mode mode) throws Exception {
    RecordingOutput output = prepare(mode, false);
    CompletableFuture<String> completion = beginRestoreOfEngineReply(output);
    respond(output, "kata-set-param maxTime " + REPLY_CANARY, "");
    assertEquals("restored", completion.get(2, TimeUnit.SECONDS));

    Map<String, String> bundle = exportBundle();
    String trace = trace(bundle);
    assertTrue(output.commands().contains("kata-set-param maxTime " + REPLY_CANARY));
    if (mode.protectedOutput()) {
      assertNoCanaries(bundle);
      assertTrue(trace.contains("gtp raw command=<hidden-command>"), trace);
    } else {
      assertTrue(
          trace.lines().anyMatch(line -> line.contains("gtp raw command=")
              && line.contains("kata-set-param maxTime " + REPLY_CANARY)), trace);
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void gmaRestoreWriteFailureKeepsProtectedReplyAndExceptionOutOfSharedLogs(Mode mode)
      throws Exception {
    RecordingOutput output = prepare(mode, true);
    CompletableFuture<String> completion = beginRestoreOfEngineReply(output);
    String detail = completion.get(2, TimeUnit.SECONDS);
    assertTrue(output.commands().contains("kata-set-param maxTime " + REPLY_CANARY));

    Map<String, String> bundle = exportBundle();
    String app = bundle.get("logs/lizzie/app.log");
    assertNotNull(app);
    assertTrue(app.contains("Failed to send GTP command"), app);
    if (mode.protectedOutput()) {
      assertNoCanaries(bundle);
      assertFalse(detail.contains(REPLY_CANARY), detail);
      assertFalse(detail.contains(ERROR_CANARY), detail);
    } else {
      assertTrue(app.contains(REPLY_CANARY), app);
      assertTrue(app.contains(ERROR_CANARY), app);
      assertTrue(detail.contains(REPLY_CANARY), detail);
      assertTrue(detail.contains(ERROR_CANARY), detail);
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void thrownSendFailureCannotExposeProtectedTextThroughItsCause(Mode mode) throws Exception {
    RecordingOutput output = prepare(mode, true);
    Method send = Leelaz.class.getDeclaredMethod(
        "sendCommand", String.class, Runnable.class, boolean.class, boolean.class);
    send.setAccessible(true);
    Throwable failure = assertThrows(InvocationTargetException.class,
        () -> send.invoke(engine, "kata-set-param maxTime " + REPLY_CANARY, null, true, false))
        .getCause();
    assertInstanceOf(IllegalStateException.class, failure);
    assertTrue(output.commands().contains("kata-set-param maxTime " + REPLY_CANARY));
    StringWriter stack = new StringWriter();
    failure.printStackTrace(new PrintWriter(stack));
    if (mode.protectedOutput()) {
      assertNull(failure.getCause(), stack.toString());
      assertFalse(stack.toString().contains(REPLY_CANARY), stack.toString());
      assertFalse(stack.toString().contains(ERROR_CANARY), stack.toString());
    } else {
      assertInstanceOf(IOException.class, failure.getCause());
      assertTrue(stack.toString().contains(REPLY_CANARY), stack.toString());
      assertTrue(stack.toString().contains(ERROR_CANARY), stack.toString());
    }
  }

  private Leelaz.ForegroundAnalysisLease activateForegroundLease() throws Exception {
    engine.commandLists.addAll(List.of("boardsize", "rectangular_boardsize", "komi",
        "kata-get-rules", "kata-set-rules", "clear_board", "play", "set_position", "kata-analyze"));
    var acquisition = engine.acquireForegroundAnalysisLease(line -> {}, lease -> {}, lease -> {}, false);
    assertEquals(Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE, acquisition.availability());
    dispatchLeaseResponse("=800000000");
    dispatchLeaseResponse("");
    return acquisition.lease();
  }

  private void dispatchLeaseResponse(String line) throws Exception {
    Method dispatch = Leelaz.class.getDeclaredMethod("dispatchExclusiveGtpLine", String.class);
    dispatch.setAccessible(true);
    assertEquals(true, dispatch.invoke(engine, line));
  }

  private RecordingOutput prepare(Mode mode, boolean failRestore) throws Exception {
    String command = mode == Mode.EXTERNAL_SSH ? "ssh user@example.invalid katago gtp" : "katago gtp";
    if (mode == Mode.HIDDEN_LOCAL) command = "encryption||" + Utils.doEncrypt2(command);
    return prepare(command, mode == Mode.JAVA_SSH, failRestore);
  }

  private RecordingOutput prepare(String command, boolean javaSsh, boolean failRestore) throws Exception {
    engine = new Leelaz(command);
    engine.useJavaSSH = javaSsh;
    engine.started = true;
    engine.isLoaded = true;
    engine.isKatago = true;
    engine.commandLists.addAll(List.of("stop", "kata-get-param", "kata-set-param", "kata-genmove_analyze"));
    Field ready = Leelaz.class.getDeclaredField("endGetCommandList");
    ready.setAccessible(true);
    ready.setBoolean(engine, true);
    RecordingOutput output = new RecordingOutput(failRestore);
    engine.installCommandOutputForTest(output);
    Lizzie.setPrimaryEngine(engine);
    EngineObservation.ensureStarted(engine, "MAIN_BOARD");
    return output;
  }

  /** Exercise the actual parameter snapshot, cancellation and acknowledged restore path. */
  private CompletableFuture<String> beginRestoreOfEngineReply(RecordingOutput output)
      throws Exception {
    assertTrue(engine.genmoveAnalyzeForReadBoard("B", 5, 1000, false));
    respond(output, "kata-get-param ponderingEnabled", "true");
    respond(output, "kata-set-param ponderingEnabled false", "");
    respond(output, "kata-get-param maxTime", REPLY_CANARY);
    CompletableFuture<String> completion = new CompletableFuture<>();
    engine.completeReadBoardGmaEngineRestore(
        () -> completion.complete("restored"), completion::complete);
    respond(output, "kata-set-param maxTime 5", "");
    respond(output, "kata-set-param ponderingEnabled true", "");
    awaitCommand(output, "kata-set-param maxTime " + REPLY_CANARY);
    return completion;
  }

  private void respond(RecordingOutput output, String command, String payload) throws Exception {
    String raw = awaitCommand(output, command);
    engine.processCommandResponseLineForTest(
        "=" + raw.substring(0, raw.indexOf(' ')) + (payload.isEmpty() ? "" : " " + payload));
  }

  private static String awaitCommand(RecordingOutput output, String command) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    do {
      for (String raw : output.rawCommands()) {
        if (raw.substring(raw.indexOf(' ') + 1).equals(command)) return raw;
      }
      Thread.sleep(5);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("Command was not written: " + command + "; " + output.rawCommands());
  }

  private Map<String, String> exportBundle() throws Exception {
    Method idle = LoggingRuntime.class.getDeclaredMethod("awaitIdle", long.class, TimeUnit.class);
    idle.setAccessible(true);
    assertTrue((Boolean) idle.invoke(runtime, 5L, TimeUnit.SECONDS));
    DiagnosticBundleRequest request = new DiagnosticBundleRequest(
        runtime, EnumSet.of(TraceScope.ENGINE_GTP), new JSONObject(), null, "test");
    Path zip = new DiagnosticBundleExporter(tempDir.resolve("exports")).export(request);
    Map<String, String> entries = new LinkedHashMap<>();
    try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
      for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
        if (!entry.isDirectory()) entries.put(entry.getName(),
            new String(in.readAllBytes(), StandardCharsets.UTF_8));
      }
    }
    return entries;
  }

  private static void assertNoCanaries(Map<String, String> entries) {
    entries.forEach((name, value) -> {
      assertFalse(value.contains(REPLY_CANARY), name + ": " + value);
      assertFalse(value.contains(ERROR_CANARY), name + ": " + value);
    });
  }

  private static String trace(Map<String, String> entries) {
    return entries.entrySet().stream().filter(entry -> entry.getKey().contains("engine-trace"))
        .map(Map.Entry::getValue).findFirst().orElseThrow();
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class RecordingOutput extends OutputStream {
    private final boolean failRestore;
    private final StringBuilder current = new StringBuilder();
    private final List<String> raw = new ArrayList<>();

    private RecordingOutput(boolean failRestore) {
      this.failRestore = failRestore;
    }

    @Override
    public synchronized void write(int value) {
      current.append((char) value);
    }

    @Override
    public synchronized void flush() throws IOException {
      String command = current.toString().trim();
      current.setLength(0);
      if (command.isEmpty()) return;
      raw.add(command);
      if (failRestore && (command.contains(REPLY_CANARY) || command.contains("kata-set-params "))) {
        // A transport exception that resembles a JDK process-start error is still a write failure.
        String detail = "error=1, " + ERROR_CANARY;
        throw new IOException("Cannot run program \"gtp\": " + detail, new IOException(detail));
      }
    }

    private synchronized List<String> rawCommands() {
      return List.copyOf(raw);
    }

    private synchronized List<String> commands() {
      return raw.stream().map(command -> command.replaceFirst("^\\d+\\s+", "")).toList();
    }
  }
}
