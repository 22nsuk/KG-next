package featurecat.lizzie.analysis;

import static featurecat.lizzie.analysis.HiddenCommandFixture.assertNoFragment;
import static featurecat.lizzie.analysis.HiddenCommandFixture.assertNoFragmentInAppLog;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.EngineStartupStatus;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.remote.SshCredentialTestStore;
import featurecat.lizzie.analysis.ssh.SshKnownHosts;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.gui.EngineFailedMessage;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.logging.DiagnosticBundleExporter;
import featurecat.lizzie.logging.DiagnosticBundleRequest;
import featurecat.lizzie.logging.DiagnosticModule;
import featurecat.lizzie.logging.LoggingLimits;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.LoggingSettings;
import featurecat.lizzie.logging.TraceScope;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.rules.Zobrist;
import featurecat.lizzie.util.Utils;
import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.datatransfer.DataFlavor;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.swing.JButton;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Saved settings, the actual startup/readers, the failure window, and every shared bundle entry. */
class SshSharedDiagnosticIntegrationTest {
  private static final String POSITIONAL = "OpaqueLaunchLocator7Q";
  private static final String STDOUT = "OpaqueStandardOutput8R";
  private static final String STDERR = "OpaqueStandardError9S";
  private static final String OLD_STDERR = "OpaquePreviousConnection3V";
  private static final String PASSWORD = "SyntheticCredential4W";
  private static final List<String> PRIVATE_TEXT =
      List.of(POSITIONAL, STDOUT, STDERR, OLD_STDERR, PASSWORD);

  @TempDir Path tempDir;
  private Config oldConfig;
  private Leelaz oldPrimary;
  private Leelaz oldSecondary;
  private EngineManager oldManager;
  private Board oldBoard;
  private LizzieFrame oldFrame;
  private Menu oldMenu;
  private GtpConsolePane oldConsole;
  private int oldWidth;
  private int oldHeight;
  private int oldIndex;
  private int oldIndex2;
  private boolean oldEmpty;
  private boolean oldFirstLaunch;
  private LoggingRuntime runtime;
  private TestEngine engine;
  private final List<Connection> connections = new ArrayList<>();
  private final List<EngineFailedMessage> dialogs = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    oldConfig = Lizzie.config;
    oldPrimary = Lizzie.leelaz;
    oldSecondary = Lizzie.leelaz2;
    oldManager = Lizzie.engineManager;
    oldBoard = Lizzie.board;
    oldFrame = Lizzie.frame;
    oldMenu = LizzieFrame.menu;
    oldConsole = Lizzie.gtpConsole;
    oldWidth = Board.boardWidth;
    oldHeight = Board.boardHeight;
    oldIndex = EngineManager.currentEngineNo;
    oldIndex2 = EngineManager.currentEngineNo2;
    oldEmpty = EngineManager.isEmpty;
    oldFirstLaunch = (Boolean) field(Lizzie.class, null, "firstLaunchSession");
    setField(Lizzie.class, null, "firstLaunchSession", true);
    new SshCredentialTestStore().install();
    LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
    runtime =
        LoggingRuntime.initialize(
            new WorkDirectoryResolution(tempDir, List.of()),
            new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    runtime.applySettings(
        LoggingSettings.defaults()
            .withDiagnosticsEnabled(true)
            .withDiagnosticModules(EnumSet.of(DiagnosticModule.ENGINE)));
    runtime.captureStandardError();
    runtime.startFullTrace(EnumSet.of(TraceScope.ENGINE_GTP));
    Lizzie.config = ConfigTestHelper.createForTests(tempDir);
    Lizzie.config.config = new JSONObject();
    Lizzie.config.uiConfig = new JSONObject();
    Lizzie.config.leelazConfig = new JSONObject();
    Lizzie.config.extraMode = ExtraMode.Normal;
    Lizzie.config.fastChange = true;
    Lizzie.config.autoCheckEngineAlive = false;
    Lizzie.setPrimaryEngine(null);
    Lizzie.leelaz2 = null;
    LizzieFrame.menu = null;
    Board.boardWidth = Board.boardHeight = 19;
    Zobrist.init();
    Board board = allocate(Board.class);
    board.startStonelist = new ArrayList<>();
    board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
    Lizzie.board = board;
    Lizzie.frame = allocate(QuietFrame.class);
    Lizzie.gtpConsole = allocate(QuietConsole.class);
    EngineManager.currentEngineNo = EngineManager.currentEngineNo2 = -1;
    EngineManager.isEmpty = true;
  }

  @AfterEach
  void tearDown() throws Exception {
    try {
      for (Connection connection : connections) connection.finish();
      if (engine != null && engine.isStarted()) engine.forceQuit();
      for (Connection connection : connections) {
        if (connection.binding != null) awaitReaderTermination(connection);
      }
      SwingUtilities.invokeAndWait(
          () -> {
            for (EngineFailedMessage dialog : dialogs) {
              for (Window owned : dialog.getOwnedWindows()) owned.dispose();
              dialog.dispose();
            }
          });
    } finally {
      LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
      SshCredentialTestStore.reset();
      Lizzie.engineStartupStatus.ready();
      setField(Lizzie.class, null, "firstLaunchSession", oldFirstLaunch);
      Lizzie.config = oldConfig;
      Lizzie.setPrimaryEngine(oldPrimary);
      Lizzie.leelaz2 = oldSecondary;
      Lizzie.setEngineManager(oldManager);
      Lizzie.board = oldBoard;
      Lizzie.frame = oldFrame;
      LizzieFrame.menu = oldMenu;
      Lizzie.gtpConsole = oldConsole;
      Board.boardWidth = oldWidth;
      Board.boardHeight = oldHeight;
      Zobrist.init();
      EngineManager.currentEngineNo = oldIndex;
      EngineManager.currentEngineNo2 = oldIndex2;
      EngineManager.isEmpty = oldEmpty;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void javaSshConnectionExceptionUsesProfileVisibilityInStatusAndLocalWindow(boolean hidden)
      throws Exception {
    String command = "remote-wrapper " + POSITIONAL;
    loadSavedEngine(true, command, hidden);
    engine.bindCurrentPrimaryEngineGeneration();
    setField(Lizzie.class, null, "firstLaunchSession", false);
    SSHController controller =
        new SSHController(engine, "synthetic.invalid", "22") {
          @Override
          SshKnownHosts knownHosts() {
            // Inject the same untrusted detail as a transport that quotes the failed exec request.
            throw new IllegalStateException("SSH exec refused: " + command);
          }

          @Override
          protected void onConnectionFailed(String message) {
            // Present the real failure window without blocking on the subsequent settings editor.
            engine.tryToDignostic(message, false);
          }
        };
    try {
      assertFalse(controller.login(command, "player", Utils.doEncrypt(PASSWORD)));
    } finally {
      controller.close();
    }
    var status = Lizzie.engineStartupStatus.snapshot();
    assertEquals(EngineStartupStatus.State.START_FAILED, status.state);
    assertEquals(!hidden, status.detail.contains(POSITIONAL), status.detail);
    if (hidden) assertTrue(status.detail.contains(EngineCommandVisibility.HIDDEN_VALUE));
    if (!GraphicsEnvironment.isHeadless()) {
      EngineFailedMessage dialog =
          (EngineFailedMessage) field(Leelaz.class, engine, "engineFailedMessage");
      assertNotNull(dialog);
      dialogs.add(dialog);
      JTextArea local = (JTextArea) field(EngineFailedMessage.class, dialog, "messageArea");
      assertEquals(status.detail, local.getText());
      assertEquals(!hidden, dialogText(dialog).contains(POSITIONAL));
    }
  }

  @Test
  void savedJavaSshFailureSharesMetadataAfterLateStderr() throws Exception {
    Connection connection = connection();
    loadSavedEngine(true, "remote-wrapper " + POSITIONAL);
    EngineStartupDiagnostics.Attempt attempt = failStdout(connection);
    String attemptId = attempt.id();
    String engineId = attempt.snapshot().engineId();
    assertEquals("collecting", attempt.snapshot().toJson().getString("collectionState"));
    assertTrue(attempt.snapshot().toJson().getString("stderr").isEmpty());

    connection.stderr.line(STDERR);
    connection.stderr.end();
    await(() -> !attempt.collectingOutput());
    EngineStartupDiagnostic finalSnapshot = attempt.snapshot();
    assertEquals(attemptId, finalSnapshot.attemptId());
    assertEquals(engineId, finalSnapshot.engineId());
    assertEquals("MAIN_BOARD", finalSnapshot.toJson().getString("launchPurpose"));
    assertTrue(finalSnapshot.toJson().getString("stdout").length() > 0);
    assertTrue(finalSnapshot.toJson().getString("stderr").length() > 0);
    assertNotEquals("collecting", finalSnapshot.toJson().getString("collectionState"));
    assertNotEquals(
        "timeout",
        finalSnapshot.toJson().getJSONObject("sources").getJSONObject("process-tail")
            .getString("terminalReason"));
    assertAllSharedSurfaces(finalSnapshot);
  }

  @Test
  void stderrParserReleasingTheLastLineCanDrainBufferedSshOutput() throws Exception {
    Connection connection = connection();
    loadSavedEngine(true, "remote-wrapper " + POSITIONAL);
    var parsing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    ((QuietConsole) Lizzie.gtpConsole).onErrorLine = line -> {
      parsing.countDown();
      try {
        assertTrue(release.await(5, TimeUnit.SECONDS));
      } catch (InterruptedException interrupted) {
        throw new AssertionError(interrupted);
      }
    };
    engine.startEngine(0);
    connection.binding = engine.currentEngineIncarnation();
    EngineStartupDiagnostics.Attempt attempt = attempt();
    connection.stderr.line("first stderr line");
    try {
      assertTrue(parsing.await(5, TimeUnit.SECONDS));
      connection.stdout.end();
      // With stderr still inside the parser, stdout EOF must leave cleanup to the last line.
      var stdoutReader = (ExecutorService) field(connection.binding.getClass(), connection.binding,
          "stdoutExecutor");
      stdoutReader.submit(() -> {}).get(5, TimeUnit.SECONDS);
      connection.stderr.line(STDERR);
      connection.stderr.end();
    } finally {
      release.countDown();
    }
    awaitReaderTermination(connection);
    assertEquals("completed", attempt.snapshot().toJson().getString("collectionState"));
    var local = (LocalEngineFailureOutput) field(connection.binding.getClass(), connection.binding,
        "localFailureOutput");
    assertTrue(local.appendTo("").contains(STDERR), local.appendTo(""));
    assertAllSharedSurfaces(attempt.snapshot());
  }

  @Test
  void savedJavaSshFailureWindowKeepsLocalOutputSeparateFromCopyAndZip() throws Exception {
    requireDisplay();
    Connection connection = connection();
    loadSavedEngine(true, "remote-wrapper " + POSITIONAL);
    EngineStartupDiagnostics.Attempt attempt = failStdout(connection);
    EngineFailedMessage dialog = showFailure();
    connection.stderr.line(STDERR);
    connection.stderr.end();
    await(() -> !attempt.collectingOutput());
    await(() -> dialogText(dialog).contains(STDERR));
    assertTrue(dialogText(dialog).contains(STDOUT));
    EngineStartupDiagnostic displayed = displayedDiagnostic(dialog);
    assertEquals(attempt.id(), displayed.attemptId());
    assertEquals(attempt.snapshot().toJson().getString("collectionState"),
        displayed.toJson().getString("collectionState"));

    SwingUtilities.invokeAndWait(() -> {
      JButton detailsButton = button(dialog, "EngineFailedMessage.details");
      assertNotNull(detailsButton);
      detailsButton.doClick();
      Window details = java.util.Arrays.stream(dialog.getOwnedWindows())
          .filter(window -> "EngineFailedMessage.diagnosticWindow".equals(window.getName()))
          .findFirst().orElseThrow();
      assertTrue(details.isShowing());
      JButton copyButton = button(details, "EngineFailedMessage.copyError");
      assertNotNull(copyButton);
      copyButton.doClick();
    });
    String copied =
        (String) Toolkit.getDefaultToolkit().getSystemClipboard().getData(DataFlavor.stringFlavor);
    assertNoFragment(copied, PRIVATE_TEXT);
    JSONObject copy = new JSONObject(copied);
    assertEquals(displayed.attemptId(), copy.getString("attemptId"));
    assertEquals(displayed.engineId(), copy.getString("engineId"));
    assertEquals(displayed.toJson().getString("stderr"), copy.getString("stderr"));
    assertAllSharedSurfaces(displayed);
  }

  @Test
  void runtimeSshFailureShowsTheLastErrorLocallyAndOmitsItFromTheBundle() throws Exception {
    requireDisplay();
    Connection connection = connection();
    loadSavedEngine(true, "remote-wrapper " + POSITIONAL);
    setField(Lizzie.class, null, "firstLaunchSession", false);
    engine.startEngine(0);
    connection.binding = engine.currentEngineIncarnation();
    Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
    loaded.setAccessible(true);
    loaded.invoke(engine);
    EngineStartupDiagnostics.Attempt attempt = attempt();
    assertFalse(attempt.collectingOutput());

    connection.stderr.line(STDERR + " before EOF");
    await(() -> observedOutputContains("recentStderrLines", EngineCommandVisibility.HIDDEN_VALUE));
    connection.stdout.end();
    await(() -> attempt.collectingOutput() || !engine.isStarted());
    connection.stderr.line("first late line");
    connection.stderr.line(STDERR + " after EOF");
    connection.stderr.end();
    awaitReaderTermination(connection);
    assertTrue(engine.terminalDiagnosticPresented.await(5, TimeUnit.SECONDS));
    EngineFailedMessage dialog =
        (EngineFailedMessage) field(Leelaz.class, engine, "engineFailedMessage");
    assertNotNull(dialog, "unexpected EOF must present the runtime failure window");
    dialogs.add(dialog);
    String local = dialogText(dialog);
    assertTrue(local.contains(STDERR + " before EOF"));
    assertTrue(local.contains(STDERR + " after EOF"));
    assertEquals(1, local.split("Recent stderr:", -1).length - 1, local);
    // An application note may name a command by its placeholder; no line stands in for output.
    assertTrue(local.lines().noneMatch(EngineCommandVisibility.HIDDEN_VALUE::equals), local);
    assertNull(attempt.snapshot());
    EngineStartupDiagnostic shared = displayedDiagnostic(dialog);
    assertNoFragment(shared.shareText(), PRIVATE_TEXT);
    awaitLogs();
    export(shared).forEach((name, text) -> assertNoFragment(name + "\n" + text, PRIVATE_TEXT));
  }

  @Test
  void remoteStderrThatNeverEndsFinishesWithinTheExistingTailBudget() throws Exception {
    Connection connection = connection();
    loadSavedEngine(true, "remote-wrapper " + POSITIONAL);
    EngineStartupDiagnostics.Attempt attempt = failStdout(connection);
    await(() -> !attempt.collectingOutput());
    EngineStartupDiagnostic timedOut = attempt.snapshot();
    JSONObject value = timedOut.toJson();
    assertEquals("partial", value.getString("collectionState"));
    assertEquals("timeout",
        value.getJSONObject("sources").getJSONObject("process-tail").getString("terminalReason"));
    connection.stderr.line(STDERR);
    connection.stderr.end();
    awaitReaderTermination(connection);
    assertSame(timedOut, attempt.snapshot(), "a closed collection must not publish late evidence");
    assertAllSharedSurfaces(timedOut);
  }

  @Test
  void retiredReaderCannotUpdateTheReplacementFailure() throws Exception {
    Connection oldConnection = connection();
    Connection replacement = connection();
    loadSavedEngine(true, "remote-wrapper " + POSITIONAL);
    EngineStartupDiagnostics.Attempt oldAttempt = failStdout(oldConnection);
    await(() -> !engine.isStarted());
    EngineStartupDiagnostics.Attempt current = failStdout(replacement);
    assertNotEquals(oldAttempt.id(), current.id());
    assertNotEquals(oldAttempt.snapshot().engineId(), current.snapshot().engineId());
    replacement.stderr.line(STDERR);
    replacement.stderr.end();
    await(() -> !current.collectingOutput());
    EngineStartupDiagnostic expected = current.snapshot();
    EngineFailedMessage dialog = GraphicsEnvironment.isHeadless() ? null : showFailure();

    oldConnection.stderr.line(OLD_STDERR);
    oldConnection.stderr.end();
    awaitReaderTermination(oldConnection);
    SwingUtilities.invokeAndWait(() -> {});
    assertSame(expected, current.snapshot());
    if (dialog != null) {
      await(() -> dialogText(dialog).contains(STDERR));
      assertFalse(dialogText(dialog).contains(OLD_STDERR));
      assertEquals(current.id(), displayedDiagnostic(dialog).attemptId());
    }
    assertAllSharedSurfaces(expected);
  }


  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void automaticRestartDoesNotInheritRetiredReaderError(boolean replacementFails)
      throws Exception {
    Connection old = connection();
    Connection replacement = connection();
    loadSavedEngine(true, "remote-wrapper " + POSITIONAL);
    RestartProbe probe = new RestartProbe();
    engine.restartProbe = probe;
    RestartGtpPeer peer = new RestartGtpPeer(replacement.stdout, !replacementFails);
    replacement.stdin = peer;
    CountDownLatch completed = new CountDownLatch(1);
    // A loaded runner can preempt the fence's sender after its reply is already readable.
    // Make that order deterministic: completion runs while the fence send is in progress.
    // The reader drains the command queue too, and it could not read the reply to a fence whose
    // write holds it, so the fence is queued only once the reader has nothing left to handle.
    if (!replacementFails) {
      peer.holdFinalFenceUntil(completed);
      probe.beforeFinalFence = peer::awaitRepliesHandled;
    }

    // One real move, not just an empty diagram, must be replayed before the final fence.
    BoardHistoryList history = Lizzie.board.getHistory();
    history.getGameInfo().setKomiNoMenu(6.5);
    Stone[] stones = history.getData().stones.clone();
    stones[Board.getIndex(5, 5)] = Stone.BLACK;
    history.add(
        BoardData.move(
            stones, new int[] {5, 5}, Stone.BLACK, false, new Zobrist(55L), 1,
            new int[19 * 19], 0, 0, 50, 0));

    engine.startEngine(0);
    old.binding = engine.currentEngineIncarnation();
    assertTrue(probe.bootstrapFinished.await(10, TimeUnit.SECONDS));
    // Establish the old, previously ready engine without requiring a second GTP peer.
    Method loaded = Leelaz.class.getDeclaredMethod("markEngineLoaded");
    loaded.setAccessible(true);
    loaded.invoke(engine);
    engine.isCheckingName = false;
    engine.advertiseCommandsForTest(List.of("protocol_version", "play", "kata-analyze"));
    engine.Pondering();

    AtomicReference<String> failure = new AtomicReference<>();
    FutureTask<Void> start = null;
    Thread starter = null;
    try {
      old.finish();
      // This is after the old Java SSH connection is marked closed, but before its
      // terminal cleanup sets the error flag. The normal automatic restart is admissible.
      assertTrue(probe.cleanupReached.await(10, TimeUnit.SECONDS));
      assertTrue(engine.javaSSHClosed);
      assertTrue(engine.isLoaded());
      try (Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt()) {
        assertNotNull(attempt);
        probe.bootstrapFinished = new CountDownLatch(1);
        start = new FutureTask<>(() -> {
          attempt.restartClosedEngine(completed::countDown, failure::set);
          return null;
        });
        starter = new Thread(start, "test-ssh-automatic-restart");
        starter.setDaemon(true);
        starter.start();
        await(() -> replacement.connected);
        // login() is downstream of startEngineOwned's early error reset.
        assertFalse(engine.isDownWithError);
        assertSame(old.binding, engine.currentEngineIncarnation());
        probe.releaseCleanup.countDown();
        start.get(10, TimeUnit.SECONDS);
        replacement.binding = engine.currentEngineIncarnation();
        assertNotEquals(old.binding, replacement.binding);
        assertTrue(probe.errorAtPublication, "the old terminal error must precede the new binding");
        assertFalse(engine.isDownWithError, "the replacement must not inherit the old error");

        assertTrue(probe.bootstrapFinished.await(10, TimeUnit.SECONDS));
        if (replacementFails) {
          // An actual EOF on the newly published connection must still fail the restart.
          replacement.finish();
        }
        assertTrue(completed.await(15, TimeUnit.SECONDS), "restart must settle");
        if (replacementFails) {
          assertNotNull(failure.get(), "new startup failure must not report success");
          await(() -> !engine.isStarted() && engine.isDownWithError);
          assertFalse(engine.isLoaded());
          assertNull(probe.resumedPonder);
          assertFalse(peer.commands().contains("clear_board"));
        } else {
          assertNull(failure.get(), () -> failure.get() + "; commands=" + peer.commands()
              + "; loaded=" + engine.isLoaded()
              + "; commandListReady=" + engine.isRulesCapabilityDiscoveryComplete());
          assertTrue(engine.isLoaded(), "replacement must remain ready");
          assertTrue(engine.isRulesCapabilityDiscoveryComplete());
          assertTrue(engine.commandLists.containsAll(List.of("name", "play", "kata-analyze")),
              "the replacement must discover individual GTP commands");
          assertFalse(engine.isDownWithError);
          assertEquals(Boolean.TRUE, probe.resumedPonder);
          assertTrue(peer.finalFenceHeldThroughCompletion(),
              () -> "completion must run while the final fence send is still in progress; "
                  + peer.finalFenceState() + "; commands=" + peer.commands());
          String move = "play B " + Board.convertCoordinatesToName(5, 5);
          await(() -> peer.commands().contains("kata-analyze 10"));
          List<String> commands = peer.commands();
          int clear = commands.lastIndexOf("clear_board");
          int play = commands.lastIndexOf(move);
          int fence = commands.lastIndexOf("name");
          assertTrue(clear >= 0 && clear < play && play < fence
              && fence < commands.indexOf("kata-analyze 10"), commands.toString());
          assertEquals(List.of(move), peer.position(), "peer must have the restored move");
        }
      }
    } finally {
      probe.releaseCleanup.countDown();
      // Unblock a failed test before the fixture restores the application globals.
      if (starter != null) {
        replacement.finish();
        starter.join(TimeUnit.SECONDS.toMillis(15));
        assertFalse(starter.isAlive(), "restart caller must terminate");
        if (replacement.connected && replacement.binding == null) {
          replacement.binding = engine.currentEngineIncarnation();
        }
        assertTrue(completed.await(15, TimeUnit.SECONDS), "restart worker must settle");
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"ssh", "plink"})
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void externalSshLaunchersShareOnlyMetadata(String launcher) throws Exception {
    loadSavedEngine(false, localFixtureCommand(launcher));
    assertTrue(engine.isSSH, "the configured executable must exercise the supported SSH path");
    EngineStartupDiagnostic diagnostic = runLocalFailure();
    assertEquals("ssh", diagnostic.toJson().getJSONObject("launch").getString("transport"));
    assertAllSharedSurfaces(diagnostic);
  }

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void visibleLocalEngineStillSharesUsefulCommandAndOutput() throws Exception {
    loadSavedEngine(false, localFixtureCommand("synthetic-engine"));
    assertFalse(engine.isSSH);
    EngineStartupDiagnostic diagnostic = runLocalFailure();
    assertTrue(diagnostic.shareText().contains(POSITIONAL));
    assertTrue(diagnostic.shareText().contains(STDOUT));
    assertTrue(diagnostic.shareText().contains(STDERR));
    String bundle = String.join("\n", export(diagnostic).values());
    assertTrue(bundle.contains(POSITIONAL));
    assertTrue(bundle.contains(STDOUT));
    assertTrue(bundle.contains(STDERR));
  }

  private Connection connection() {
    Connection connection = new Connection();
    connections.add(connection);
    return connection;
  }

  private void loadSavedEngine(boolean javaSsh, String command) throws Exception {
    loadSavedEngine(javaSsh, command, false);
  }

  private void loadSavedEngine(boolean javaSsh, String command, boolean hidden) throws Exception {
    EngineData settings = new EngineData();
    settings.name = "Synthetic diagnostic engine";
    settings.commands = hidden ? "encryption||" + Utils.doEncrypt2(command) : command;
    settings.width = settings.height = 19;
    settings.useJavaSSH = javaSsh;
    settings.ip = "synthetic.invalid";
    settings.port = "22";
    settings.userName = "synthetic-user";
    settings.password = PASSWORD;
    Utils.saveEngineSettings(new ArrayList<>(List.of(settings)));
    EngineManager manager =
        new EngineManager(
            Lizzie.config, -1, false, Utils.normalizeEngineSettings(),
            saved -> new TestEngine(saved, connections));
    Lizzie.setEngineManager(manager);
    engine = (TestEngine) manager.engineList.get(0);
    assertEquals(javaSsh, engine.useJavaSSH);
    assertEquals(command, engine.engineCommand());
    Lizzie.setPrimaryEngine(engine);
    EngineManager.currentEngineNo = 0;
    EngineManager.isEmpty = false;
  }

  private EngineStartupDiagnostics.Attempt failStdout(Connection connection) throws Exception {
    engine.startEngine(0);
    assertTrue(connection.connected, "saved useJavaSSH must reach the SSH controller");
    assertEquals("remote-wrapper " + POSITIONAL, connection.command);
    assertTrue(connection.stdout.reading.await(5, TimeUnit.SECONDS));
    assertTrue(connection.stderr.reading.await(5, TimeUnit.SECONDS));
    EngineStartupDiagnostics.Attempt attempt = attempt();
    connection.binding = engine.currentEngineIncarnation();
    assertTrue(attempt.isSsh());
    connection.stdout.line(STDOUT);
    connection.stdout.end();
    await(() -> attempt.snapshot() != null);
    return attempt;
  }

  private EngineStartupDiagnostic runLocalFailure() throws Exception {
    engine.startEngine(0);
    await(() -> observedOutputContains("recentStderrLines", STDERR));
    await(() -> observedOutputContains("recentStdoutLines", STDOUT));
    EngineStartupDiagnostics.Attempt attempt = attempt();
    // This failing fixture never completes GTP bootstrap, so control its exit outside that queue.
    Process process = (Process) field(Leelaz.class, engine, "process");
    process.getOutputStream().write("fixture-exit\n".getBytes(StandardCharsets.UTF_8));
    process.getOutputStream().flush();
    await(() -> attempt.snapshot() != null && !attempt.collectingOutput());
    return attempt.snapshot();
  }

  private boolean observedOutputContains(String name, String text) {
    try {
      if (engine.isSSH) {
        Object binding = engine.currentEngineIncarnation();
        LocalEngineFailureOutput local = (LocalEngineFailureOutput)
            field(binding.getClass(), binding, "localFailureOutput");
        return local != null && local.appendTo("").contains(text);
      }
      ArrayDeque<?> lines = (ArrayDeque<?>) field(Leelaz.class, engine, name);
      synchronized (lines) {
        return lines.stream().anyMatch(line -> String.valueOf(line).contains(text));
      }
    } catch (Exception error) {
      throw new AssertionError(error);
    }
  }

  private static void awaitReaderTermination(Connection connection) throws Exception {
    for (String name : List.of("stdoutExecutor", "stderrExecutor")) {
      ExecutorService executor = (ExecutorService)
          field(connection.binding.getClass(), connection.binding, name);
      if (executor != null)
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), name + " did not terminate");
    }
  }

  private EngineStartupDiagnostics.Attempt attempt() throws Exception {
    return (EngineStartupDiagnostics.Attempt) field(Leelaz.class, engine, "startupDiagnosticAttempt");
  }

  private void assertAllSharedSurfaces(EngineStartupDiagnostic snapshot) throws Exception {
    assertNoFragment(snapshot.toJson().toString(), PRIVATE_TEXT);
    assertNoFragment(snapshot.shareText(), PRIVATE_TEXT);
    awaitLogs();
    String app = Files.readString(tempDir.resolve("logs/app.log"));
    assertTrue(app.contains("engine event=startup-failed"), app);
    assertTrue(app.contains(snapshot.attemptId()), app);
    assertNoFragmentInAppLog(app, PRIVATE_TEXT);
    Map<String, String> bundle = export(snapshot);
    bundle.forEach((name, text) -> assertNoFragment(name + ":\n" + text, PRIVATE_TEXT));
    JSONObject attachmentRecord = new JSONObject(bundle.get("snapshots/engine-startup-failure.json"));
    assertEquals("available", attachmentRecord.getString("status"));
    JSONObject attachment = attachmentRecord.getJSONObject("failure");
    assertEquals(snapshot.attemptId(), attachment.getString("attemptId"));
    assertEquals(snapshot.engineId(), attachment.getString("engineId"));
    assertEquals(snapshot.toJson().getString("collectionState"), attachment.getString("collectionState"));
    assertEquals(snapshot.toJson().getString("stderr"), attachment.getString("stderr"));
  }

  private Map<String, String> export(EngineStartupDiagnostic snapshot) throws Exception {
    DiagnosticBundleRequest request =
        new DiagnosticBundleRequest(
            runtime, runtime.traceSessionSnapshot().scopes(), false, false, Lizzie.config.config,
            null, ReadBoardLoggingSnapshot.detached(), "next-dev", "unknown", snapshot);
    Path zip =
        new DiagnosticBundleExporter(DiagnosticBundleExporter.defaultOutputDirectory(tempDir))
            .export(request);
    Map<String, String> entries = new LinkedHashMap<>();
    try (ZipInputStream input = new ZipInputStream(Files.newInputStream(zip))) {
      for (ZipEntry entry; (entry = input.getNextEntry()) != null; ) {
        if (!entry.isDirectory())
          entries.put(entry.getName(), new String(input.readAllBytes(), StandardCharsets.UTF_8));
      }
    }
    assertTrue(entries.containsKey("snapshots/engine-startup-failure.json"), entries.keySet().toString());
    return entries;
  }

  private EngineFailedMessage showFailure() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> assertTrue(engine.showStartupFailureDiagnostic("Application-owned startup failure")));
    EngineFailedMessage dialog =
        (EngineFailedMessage) field(Leelaz.class, engine, "engineFailedMessage");
    assertNotNull(dialog);
    dialogs.add(dialog);
    return dialog;
  }

  private static EngineStartupDiagnostic displayedDiagnostic(EngineFailedMessage dialog)
      throws Exception {
    EngineStartupDiagnostic[] value = new EngineStartupDiagnostic[1];
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            value[0] = (EngineStartupDiagnostic)
                field(EngineFailedMessage.class, dialog, "displayedDiagnostic");
          } catch (Exception error) {
            throw new AssertionError(error);
          }
        });
    return value[0];
  }

  private static String dialogText(EngineFailedMessage dialog) {
    StringBuilder text = new StringBuilder();
    try {
      SwingUtilities.invokeAndWait(() -> collectText(dialog, text));
    } catch (Exception error) {
      throw new AssertionError(error);
    }
    return text.toString();
  }

  private static void collectText(Component component, StringBuilder text) {
    if (component instanceof JTextArea area) text.append(area.getText()).append('\n');
    if (component instanceof Container container)
      for (Component child : container.getComponents()) collectText(child, text);
  }

  private static JButton button(Component component, String name) {
    if (component instanceof JButton button && name.equals(button.getName())) return button;
    if (component instanceof Container container) {
      for (Component child : container.getComponents()) {
        JButton match = button(child, name);
        if (match != null) return match;
      }
    }
    return null;
  }

  private String localFixtureCommand(String executable) throws IOException {
    Path launcher = tempDir.resolve(executable);
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String classes = Path.of("target", "test-classes").toAbsolutePath().toString();
    Files.writeString(launcher,
        "#!/bin/sh\nexec " + shellQuote(java) + " -cp " + shellQuote(classes) + " "
            + shellQuote(LocalFailureEngine.class.getName()) + " \"$@\"\n");
    assertTrue(launcher.toFile().setExecutable(true));
    return "\"" + launcher + "\" " + POSITIONAL;
  }

  private static String shellQuote(String text) {
    return "'" + text.replace("'", "'\\''") + "'";
  }

  private void awaitLogs() throws Exception {
    Method awaitIdle = LoggingRuntime.class.getDeclaredMethod("awaitIdle", long.class, TimeUnit.class);
    awaitIdle.setAccessible(true);
    assertTrue((Boolean) awaitIdle.invoke(runtime, 10L, TimeUnit.SECONDS));
  }

  private static void await(BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
    assertTrue(condition.getAsBoolean(), "the diagnostic did not reach the required state");
  }

  private static void requireDisplay() {
    boolean headless = GraphicsEnvironment.isHeadless();
    if (Boolean.getBoolean("lizzie.desktop.required") && headless)
      throw new AssertionError("Desktop lane requires an operational display");
    assumeFalse(headless);
  }

  private static Object field(Class<?> type, Object target, String name) throws Exception {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static void setField(Class<?> type, Object target, String name, Object value)
      throws Exception {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class TestEngine extends Leelaz {
    private final ArrayDeque<Connection> pending;
    private final CountDownLatch terminalDiagnosticPresented = new CountDownLatch(1);
    private RestartProbe restartProbe;

    TestEngine(String command, List<Connection> connections) throws IOException {
      super(command);
      pending = new ArrayDeque<>(connections);
    }

    @Override
    void tryToDignosticForTerminalReader(
        String message, boolean primaryEngine, long primaryGeneration, Object incarnation) {
      if (restartProbe == null) {
        super.tryToDignosticForTerminalReader(message, primaryEngine, primaryGeneration, incarnation);
      }
      terminalDiagnosticPresented.countDown();
    }

    @Override
    void afterEngineGameBootstrapWorkerForTest(EngineManager.EngineGameOwnerTransaction transaction) {
      if (restartProbe != null) restartProbe.bootstrapFinished.countDown();
    }

    @Override
    void beforeReaderBindingPublicationForTest() {
      if (restartProbe != null) restartProbe.errorAtPublication = isDownWithError;
    }

    @Override
    public void failReadBoardGmaEngineRestore(String detail) {
      if (restartProbe != null && restartProbe.blockCleanup.compareAndSet(true, false)) {
        restartProbe.cleanupReached.countDown();
        try {
          assertTrue(restartProbe.releaseCleanup.await(15, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
      }
      super.failReadBoardGmaEngineRestore(detail);
    }

    @Override
    long engineStartupSynchronizationTimeoutMillis() {
      return restartProbe == null
          ? super.engineStartupSynchronizationTimeoutMillis() : TimeUnit.SECONDS.toMillis(10);
    }

    @Override
    void confirmBoardSynchronization(Runnable onSuccess, Consumer<String> onFailure) {
      if (restartProbe != null) restartProbe.beforeFinalFence.run();
      super.confirmBoardSynchronization(onSuccess, onFailure);
    }

    @Override
    void resumeClosedEngineAfterBoardSynchronization(boolean resumePonder) {
      if (restartProbe == null) {
        super.resumeClosedEngineAfterBoardSynchronization(resumePonder);
        return;
      }
      // Avoid the synthetic frame's missing Swing renderers. Exercise the command handoff
      // after the real restore fence, as in LeelazAutomaticRestartConvergenceTest.
      restartProbe.resumedPonder = resumePonder;
      if (resumePonder) sendCommand("kata-analyze 10");
    }

    @Override
    SSHController createSshController() {
      Connection connection = pending.removeFirst();
      return new SSHController(this, ip, port) {
        @Override
        public Boolean login(String command, String userName, String password) {
          connection.command = command;
          connection.connected = true;
          return Boolean.TRUE;
        }

        @Override
        public Boolean loginByFileKey(String command, String userName, File key) {
          throw new AssertionError("this saved fixture uses a synthetic password");
        }

        @Override
        public InputStream getStdout() { return connection.stdout; }

        @Override
        public InputStream getSterr() { return connection.stderr; }

        @Override
        public OutputStream getStdin() { return connection.stdin; }

        @Override
        public void close() {
          // Already-buffered channel data can arrive after stdout EOF and transport retirement.
          // The test controls each stream's EOF independently and closes both in tearDown.
        }
      };
    }
  }

  private static final class RestartProbe {
    final AtomicBoolean blockCleanup = new AtomicBoolean(true);
    final CountDownLatch cleanupReached = new CountDownLatch(1);
    final CountDownLatch releaseCleanup = new CountDownLatch(1);
    volatile CountDownLatch bootstrapFinished = new CountDownLatch(1);
    volatile Runnable beforeFinalFence = () -> {};
    volatile boolean errorAtPublication;
    volatile Boolean resumedPonder;
  }

  /** A GTP peer on the existing controlled SSH streams, including numbered fence replies. */
  private static final class RestartGtpPeer extends ByteArrayOutputStream {
    private final ControlledInput stdout;
    private final boolean respond;
    private final List<String> commands = new ArrayList<>();
    private final List<String> moves = new ArrayList<>();
    private CountDownLatch finalFenceRelease;
    private final CountDownLatch finalFenceHoldEnded = new CountDownLatch(1);
    private volatile boolean finalFenceHeld;
    private volatile boolean finalFenceReleasedByCompletion;

    RestartGtpPeer(ControlledInput stdout, boolean respond) {
      this.stdout = stdout;
      this.respond = respond;
    }

    synchronized List<String> commands() { return List.copyOf(commands); }

    synchronized List<String> position() { return List.copyOf(moves); }

    synchronized void holdFinalFenceUntil(CountDownLatch release) { finalFenceRelease = release; }

    /**
     * Returns once the reader has handled the reply to the restored move, the last command before
     * the fence, and waits for more output. Until the fence is answered it then sends nothing.
     */
    void awaitRepliesHandled() {
      try {
        await(() -> !position().isEmpty() && stdout.readerWaits());
      } catch (Exception error) {
        throw new AssertionError(error);
      }
    }

    /** True once the final fence's write stayed in progress until the release, not a timeout. */
    boolean finalFenceHeldThroughCompletion() throws InterruptedException {
      return finalFenceHeld
          && finalFenceHoldEnded.await(10, TimeUnit.SECONDS)
          && finalFenceReleasedByCompletion;
    }

    String finalFenceState() {
      return "held=" + finalFenceHeld + ", releasedByCompletion=" + finalFenceReleasedByCompletion;
    }

    private boolean holdsFinalFence(String command) {
      // The bootstrap name probe precedes the restored move; the final fence follows it.
      return finalFenceRelease != null && !finalFenceHeld && command.equals("name")
          && !moves.isEmpty();
    }

    /** Keeps the final fence's write in progress, with its reply readable, until release. */
    private void holdFinalFence() {
      try {
        finalFenceReleasedByCompletion = finalFenceRelease.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } finally {
        finalFenceHoldEnded.countDown();
      }
    }

    @Override
    public synchronized void flush() {
      String batch = toString(StandardCharsets.UTF_8);
      reset();
      for (String raw : batch.split("\\R")) {
        String command = raw.trim();
        if (command.isEmpty()) continue;
        String id = "";
        int separator = command.indexOf(' ');
        if (separator > 0 && command.substring(0, separator).chars().allMatch(Character::isDigit)) {
          id = command.substring(0, separator);
          command = command.substring(separator + 1);
        }
        commands.add(command);
        if (!respond) continue;
        if (command.equals("clear_board") || command.startsWith("boardsize ")) moves.clear();
        if (command.startsWith("play ")) moves.add(command);
        // Decide before the reply is readable: completion may run as soon as it is.
        boolean holdFence = holdsFinalFence(command);
        if (holdFence) finalFenceHeld = true;
        String payload = switch (command) {
          case "name" -> "KataGo";
          case "version" -> "1.18.2";
          case "protocol_version" -> "2";
          case "list_commands" ->
              String.join("\n", "protocol_version", "name", "version", "list_commands",
                  "boardsize", "komi", "clear_board", "play", "stop", "kata-analyze");
          default -> "";
        };
        if (command.startsWith("kata-get-param ") || command.equals("kata-get-rules")) {
          stdout.line("?" + id + " unsupported");
        } else {
          stdout.line("=" + id + (payload.isEmpty() ? "" : " " + payload));
        }
        stdout.line("");
        if (holdFence) holdFinalFence();
      }
    }
  }

  private static final class Connection {
    final ControlledInput stdout = new ControlledInput();
    final ControlledInput stderr = new ControlledInput();
    OutputStream stdin = new ByteArrayOutputStream();
    volatile boolean connected;
    volatile String command;
    Object binding;

    void finish() {
      stdout.end();
      stderr.end();
    }
  }

  private static final class ControlledInput extends InputStream {
    private final ArrayDeque<Integer> bytes = new ArrayDeque<>();
    final CountDownLatch reading = new CountDownLatch(1);
    private boolean eof;
    private boolean waiting;

    /** Whether everything written so far was read and the reader asks for more. */
    synchronized boolean readerWaits() { return waiting && bytes.isEmpty(); }

    synchronized void line(String text) {
      for (byte value : (text + "\n").getBytes(StandardCharsets.UTF_8)) bytes.add(value & 0xff);
      notifyAll();
    }

    synchronized void end() {
      eof = true;
      notifyAll();
    }

    @Override
    public synchronized int read() throws IOException {
      reading.countDown();
      while (bytes.isEmpty() && !eof) {
        waiting = true;
        try {
          wait();
        } catch (InterruptedException error) {
          Thread.currentThread().interrupt();
          throw new IOException("Synthetic reader interrupted", error);
        } finally {
          waiting = false;
        }
      }
      if (!bytes.isEmpty()) return bytes.removeFirst();
      return -1;
    }

    @Override
    public synchronized int read(byte[] destination, int offset, int length) throws IOException {
      if (length == 0) return 0;
      int first = read();
      if (first < 0) return -1;
      destination[offset] = (byte) first;
      int count = 1;
      while (count < length && !bytes.isEmpty()) destination[offset + count++] = (byte) (int) bytes.removeFirst();
      return count;
    }

    @Override
    public void close() { end(); }
  }

  private static final class QuietConsole extends GtpConsolePane {
    private Consumer<String> onErrorLine;
    private QuietConsole() { super(null); }
    @Override public void addLine(String line) {}
    @Override public void addErrorLine(String line) {
      if (onErrorLine != null) onErrorLine.accept(line);
    }
  }

  private static final class QuietFrame extends LizzieFrame {
    @Override public java.awt.GraphicsConfiguration getGraphicsConfiguration() {
      return GraphicsEnvironment.isHeadless()
          ? null
          : GraphicsEnvironment.getLocalGraphicsEnvironment()
              .getDefaultScreenDevice().getDefaultConfiguration();
    }
    @Override public void refresh() {}
    @Override public void reSetLoc() {}
    @Override public void resetTitle() {}
    @Override public void addInput(boolean add) {}
    @Override public boolean resetMovelistFrameandAnalysisFrame() { return false; }
  }

  /** Executed by a temporary local launcher named ssh/plink; no SSH connection is made. */
  public static final class LocalFailureEngine {
    public static void main(String[] args) throws IOException {
      System.err.println(STDERR + " " + String.join(" ", args));
      System.err.flush();
      System.out.println(STDOUT);
      System.out.flush();
      BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
      for (String line; (line = input.readLine()) != null; ) {
        if (line.contains("fixture-exit")) return;
      }
    }
  }
}
