package featurecat.lizzie.gui.web;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.LeelazResponseTestBridge;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebTrialGeneratedMoveTest {
  private RulesLayerTestHarness rules;
  private WebBoardManager previousManager;
  private WebBoardManager manager;
  private Leelaz engine;
  private BoardHistoryNode anchor;
  private final ByteArrayOutputStream output = new ByteArrayOutputStream();

  @BeforeEach
  void setUp() throws Exception {
    rules = RulesLayerTestHarness.open();
    previousManager = Lizzie.webBoardManager;
    manager = new WebBoardManager(new WebTrialTestFixture.Events());
    manager.setOverrideSinkForTest(node -> {});
    manager.setDesktopRefresherForTest(() -> {});
    Lizzie.webBoardManager = manager;
    engine = new Leelaz("");
    engine.started = engine.isLoaded = true;
    LeelazResponseTestBridge.installOutput(engine, output);
    Lizzie.setPrimaryEngine(engine);
    anchor = Lizzie.board.getHistory().getCurrentHistoryNode();
  }

  @AfterEach
  void tearDown() {
    LeelazResponseTestBridge.reset(engine);
    Lizzie.webBoardManager = previousManager;
    rules.close();
  }

  private void enterTrial() {
    assertTrue(manager.enterTrial("owner", anchor));
    manager.applyTrialMove("owner", 1, 1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void trialRejectsConsoleGenmoveBeforeItsResponseCanChangeTheDesktop(boolean analyze)
      throws Exception {
    enterTrial();
    engine.isKatago = analyze;
    boolean admitted = engine.genmove("b", true);
    String wire = output.toString(StandardCharsets.UTF_8).trim();
    if (admitted) {
      String id = wire.substring(0, wire.indexOf(' '));
      LeelazResponseTestBridge.dispatch(engine, "=" + id + (analyze ? "" : " D4"));
      if (analyze) LeelazResponseTestBridge.dispatch(engine, "play D4");
      LeelazResponseTestBridge.dispatch(engine, "");
    }
    assertSame(anchor, Lizzie.board.getHistory().getCurrentHistoryNode());
    assertFalse(admitted);
    assertEquals("", wire);
    assertFalse(engine.isInputCommand);
    assertFalse(engine.isThinking);
  }

  @ParameterizedTest
  @ValueSource(strings = {"genmove w", "19Genmove_Debug w", "genmove_analyze w 10",
      "genmove_white", "genmove_black", "kgs-genmove_cleanup w",
      "80 LZ-GENMOVE_ANALYZE w 10", "003KATA-GENMOVE_ANALYZE w 10 # search"})
  void trialRejectsRawGeneratedMoves(String command) {
    enterTrial();
    assertFalse(engine.sendRawConsoleCommand(command));
    assertEquals("", output.toString(StandardCharsets.UTF_8));
    assertTrue(engine.sendRawConsoleCommand("known_command genmove"));
    assertTrue(output.toString(StandardCharsets.UTF_8).contains("known_command genmove"));
  }

  @Test
  void trialExcludesGenerationOnTheComparisonEngineAndAllowsAnIndependentEngine() throws Exception {
    Leelaz previousMirror = Lizzie.leelaz2;
    Leelaz mirror = new Leelaz("");
    mirror.started = mirror.isLoaded = true;
    ByteArrayOutputStream mirrorOutput = new ByteArrayOutputStream();
    LeelazResponseTestBridge.installOutput(mirror, mirrorOutput);
    try {
      Lizzie.leelaz2 = mirror;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      enterTrial();
      assertFalse(mirror.sendRawConsoleCommand("genmove_debug w"));
      mirror.sendCommandNoLeelaz2("genmove w");
      assertEquals("", mirrorOutput.toString(StandardCharsets.UTF_8));
      assertEquals("", output.toString(StandardCharsets.UTF_8));
      Lizzie.config.extraMode = ExtraMode.Normal;
      assertTrue(mirror.sendRawConsoleCommand("genmove_debug w"));
      assertTrue(mirrorOutput.toString(StandardCharsets.UTF_8).contains("genmove_debug w"));
    } finally {
      LeelazResponseTestBridge.reset(mirror);
      Lizzie.leelaz2 = previousMirror;
    }
  }

  @Test
  void rawGenerationQueuedBeforeTrialIsRetiredWhenItsPredecessorSettles() throws Exception {
    assertTrue(engine.sendRawConsoleCommand("9 komi 6.5"));
    assertTrue(engine.sendRawConsoleCommand("33 kata-genmove_analyze w 10"));
    assertFalse(output.toString(StandardCharsets.UTF_8).contains("genmove"));
    enterTrial();
    LeelazResponseTestBridge.settleCommand(engine, "=9");
    engine.sendCommandNoLeelaz2("protocol_version");
    String wire = output.toString(StandardCharsets.UTF_8);
    assertTrue(wire.contains("protocol_version"), wire);
    assertFalse(wire.contains("genmove"), wire);
  }

  @Test
  void trialRejectsDesktopGenmoveBeforeSettingThinking() {
    enterTrial();
    assertFalse(engine.genmove("w", false));
    assertFalse(engine.isThinking);
    assertEquals("", output.toString(StandardCharsets.UTF_8));
  }

  @Test
  void uncommittedTrialReservationExcludesNewDesktopRequestsAndReleasesThemOnClose() {
    try (Leelaz.EngineModeReservation entry = engine.beginWebTrialReservation()) {
      assertNotNull(entry);
      assertFalse(engine.genmove("w", true));
      assertFalse(engine.genmove("w", false));
      assertFalse(engine.isThinking);
      assertEquals("", output.toString(StandardCharsets.UTF_8));
    }
    assertTrue(engine.genmove("w", true));
    assertTrue(output.toString(StandardCharsets.UTF_8).contains("genmove w"));
  }

  @Test
  void rejectedDesktopGenerationKeepsTheEngineIdle() throws Exception {
    Leelaz unavailable = new Leelaz("") {
      @Override public boolean hasGtpCapability() { return false; }
    };
    Lizzie.setPrimaryEngine(unavailable);
    assertFalse(unavailable.genmove("w", false));
    assertFalse(unavailable.isThinking);
  }

  @Test
  void trialCannotOvertakeDesktopGenmoveBetweenSubmissionAndThinkingFlag() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    LeelazResponseTestBridge.installOutput(engine, new OutputStream() {
      @Override public void write(int octet) {
        entered.countDown();
        try {
          assertTrue(release.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
          throw new AssertionError(interrupted);
        }
        output.write(octet);
      }
    });
    FutureTask<Boolean> genmove = new FutureTask<>(() -> engine.genmove("b", false));
    Thread writer = new Thread(genmove);
    writer.start();
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      assertFalse(engine.isThinking);
      assertEquals(WebBoardManager.TrialEnterResult.ENGINE_BUSY,
          manager.enterTrialWithResult("owner", anchor));
      assertTrue(anchor.variations.isEmpty());
    } finally {
      release.countDown();
      writer.join(5000);
    }
    assertTrue(genmove.get(5, TimeUnit.SECONDS));
  }

  @Test
  void pendingManualResponseOnTheNewComparisonEngineAlsoExcludesTrial() throws Exception {
    assertTrue(engine.genmove("w", true));
    String wire = output.toString(StandardCharsets.UTF_8);
    String id = wire.substring(0, wire.indexOf(' '));
    Leelaz previousMirror = Lizzie.leelaz2;
    try {
      Lizzie.setPrimaryEngine(new Leelaz(""));
      Lizzie.leelaz2 = engine;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      assertEquals(WebBoardManager.TrialEnterResult.ENGINE_BUSY,
          manager.enterTrialWithResult("owner", anchor));
      LeelazResponseTestBridge.dispatch(engine, "=" + id + " D4");
      LeelazResponseTestBridge.dispatch(engine, "");
      assertSame(anchor, Lizzie.board.getHistory().getCurrentHistoryNode());
      enterTrial();
    } finally {
      Lizzie.leelaz2 = previousMirror;
    }
  }

  @Test
  void outstandingConsoleMoveExcludesTrialThroughTheTerminalResponse() throws Exception {
    engine.isKatago = true;
    assertTrue(engine.genmove("b", true));
    String command = output.toString(StandardCharsets.UTF_8);
    String id = command.substring(0, command.indexOf(' '));
    LeelazResponseTestBridge.dispatch(engine, "=" + id);
    LeelazResponseTestBridge.dispatch(engine, "play D4");
    assertEquals(WebBoardManager.TrialEnterResult.ENGINE_BUSY,
        manager.enterTrialWithResult("owner", anchor));
    assertTrue(anchor.variations.isEmpty());
    LeelazResponseTestBridge.dispatch(engine, "");
    assertTrue(manager.enterTrial("owner", Lizzie.board.getHistory().getCurrentHistoryNode()));
  }
}
