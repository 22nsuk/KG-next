package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.BottomToolbar;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.SGFParser;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.FutureTask;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;

class RootTreeReuseAnalysisLifecycleTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void oldInfoBetweenRestrictionRequestAndPhysicalWriteCannotConsumeTheNewResult(
      boolean rawParameters) throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.startAnalysis(fixture.primary, fixture.primaryTransport);
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1000));
      fixture.primary.requireResponseBeforeSend = true;
      fixture.primary.sendCommand("name");
      if (rawParameters) fixture.primary.analyzeAvoid("avoid b Q16 2");
      else fixture.primary.analyzeAvoid("allow", "D4", 2);

      assertEquals(2, fixture.primaryTransport.commands().size(), "restriction must be queued");
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1100));
      assertEquals(1100, fixture.current.getPlayouts(), "old stream remains live until replacement");
      assertNull(fixture.current.primaryAnalysisProvenance().moveRestrictions());
      fixture.respond(fixture.primary, fixture.primaryTransport, 1);
      assertEquals(3, fixture.primaryTransport.commands().size());
      fixture.primary.parseAnalysisLineForTest(info("D4", 50));

      assertEquals(50, fixture.current.getPlayouts(), "the new filtered search may reset visits");
      assertEquals("D4", fixture.current.bestMoves.get(0).coordinate);
      assertEquals(rawParameters ? List.of(new AnalysisMoveRestrictions.Clause("avoid", "B", "Q16", 2))
          : List.of(new AnalysisMoveRestrictions.Clause("allow", "B", "D4", 2),
              new AnalysisMoveRestrictions.Clause("allow", "W", "D4", 2)),
          fixture.current.primaryAnalysisProvenance().moveRestrictions().clauses());
      assertFalse(fixture.current.hasReusablePrimaryAnalysis(1, false));
      assertEquals(500, fixture.root.getPlayouts(), "other positions keep their cached analysis");
      assertFalse(fixture.root.isChanged);
      fixture.primary.parseAnalysisLineForTest(info("D4", 25));
      assertEquals(50, fixture.current.getPlayouts(), "the forced replacement is consumed once");
    }
  }

  @Test
  void aQueuedRestrictionReplacedByOrdinaryAnalysisDoesNotInvalidateTheCache() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.startAnalysis(fixture.primary, fixture.primaryTransport);
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1000));
      fixture.primary.requireResponseBeforeSend = true;
      fixture.primary.sendCommand("name");
      fixture.primary.analyzeAvoid("allow", "D4", 2);
      fixture.primary.sendCommand("kata-analyze 10");
      fixture.respond(fixture.primary, fixture.primaryTransport, 1);

      assertEquals(List.of("kata-analyze 10", "name", "kata-analyze 10"),
          fixture.primaryTransport.commands());
      fixture.primary.parseAnalysisLineForTest(info("Q16", 50));
      assertEquals(1000, fixture.current.getPlayouts());
      assertEquals("Q16", fixture.current.bestMoves.get(0).coordinate);
      assertFalse(fixture.current.isChanged);
      assertNull(fixture.current.primaryAnalysisProvenance().moveRestrictions());
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "124kata-analyze 10 allow b D4 1|50",
      "124 kata-analyze 10 # allow b D4 1|1000",
      "124 kata-analyze-file allow b D4 1|1000",
      "124 456 kata-analyze 10 allow b D4 1|1000"
  })
  void numberedRestrictionsUseOnlyTheParsedCommandAndArguments(String command, int expectedVisits)
      throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.startAnalysis(fixture.primary, fixture.primaryTransport);
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1000));
      assertTrue(fixture.primary.sendRawConsoleCommand(command));
      fixture.primary.parseAnalysisLineForTest(info("D4", 50));
      assertEquals(expectedVisits, fixture.current.getPlayouts());
      assertEquals(expectedVisits == 50, fixture.current.hasRestrictedPrimaryAnalysis());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"kata-genmove_analyze", "lz-genmove_analyze", "genmove_analyze"})
  void consoleGenmoveRestrictionsSurviveAdoptionAndSaveWithoutBecomingReusable(String verb)
      throws Exception {
    try (Fixture fixture = new Fixture()) {
      boolean kata = !verb.startsWith("lz-");
      fixture.primary.isKatago = kata;
      fixture.primary.bestMovesEnginename = kata ? "KataGo" : "LeelaZero";
      String ordinaryCommand = kata ? "kata-analyze 10" : "lz-analyze 10";
      fixture.primary.sendCommand(ordinaryCommand);
      fixture.respond(fixture.primary, fixture.primaryTransport, 0);
      fixture.primary.parseAnalysisLineForTest(kata ? info("Q16", 1000) : legacyInfo("Q16", 1000));
      String command = "124" + verb + " B 10 allow b D4 1 avoid w Q16 2 # allow b A1 1";
      assertTrue(fixture.primary.sendRawConsoleCommand(command));
      assertEquals(command, fixture.primaryTransport.rawCommands().get(1));
      fixture.primary.parseAnalysisLineForTest(kata ? info("D4", 50) : legacyInfo("D4", 50));

      assertEquals(50, fixture.current.getPlayouts(), "restricted results replace deeper ordinary ones");
      var source = fixture.current.primaryAnalysisProvenance();
      assertNotNull(source.moveRestrictions());
      assertEquals(List.of(new AnalysisMoveRestrictions.Clause("allow", "B", "D4", 1),
          new AnalysisMoveRestrictions.Clause("avoid", "W", "Q16", 2)),
          source.moveRestrictions().clauses());
      assertTrue(fixture.current.hasCompletePrimaryAnalysis(50, false));
      assertFalse(fixture.current.hasReusablePrimaryAnalysis(50, false));

      FutureTask<String> capture = new FutureTask<>(
          () -> SGFParser.saveSnapshot(Lizzie.board, false, false, false));
      SwingUtilities.invokeAndWait(capture);
      BoardData reopened = SGFParser.parseSgf(capture.get(), true)
          .getStart().next().orElseThrow().getData();
      assertEquals(50, reopened.getPlayouts(), capture.get());
      assertEquals(source.moveRestrictions(), reopened.primaryAnalysisProvenance().moveRestrictions());
      assertFalse(reopened.hasReusablePrimaryAnalysis(50, false));
      JSONObject metadata = new JSONObject(new String(
          Base64.getUrlDecoder().decode(reopened.getProperty("KGP")), StandardCharsets.UTF_8));
      assertEquals(3, metadata.getInt("version"));

      fixture.respond(fixture.primary, fixture.primaryTransport, 1);
      fixture.primary.sendCommand(ordinaryCommand);
      fixture.primary.parseAnalysisLineForTest(kata ? info("Q16", 25) : legacyInfo("Q16", 25));
      assertEquals(25, fixture.current.getPlayouts());
      assertNull(fixture.current.primaryAnalysisProvenance().moveRestrictions());
      assertTrue(fixture.current.hasReusablePrimaryAnalysis(25, false));
    }
  }

  @Test
  void nativeRestrictedPayloadKeepsTheExactReusedRootTotal() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.primary.advertiseCommandsForTest(List.of("kata-analyze", "kg-reuse-root-tree"));
      fixture.startAnalysis(fixture.primary, fixture.primaryTransport);
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1000) + " rootInfo visits 1000");
      fixture.primary.analyzeAvoid("allow", "D4", 1);
      assertTrue(fixture.primaryTransport.commands().get(1).contains("reuseRootTree true"));
      fixture.primary.parseAnalysisLineForTest(info("D4", 300) + " rootInfo visits 1000");

      assertEquals(1000, fixture.current.getPlayouts());
      assertEquals(1000, fixture.current.rootVisits);
      assertEquals(300, fixture.current.bestMoves.get(0).playouts);
      assertEquals("D4", fixture.current.bestMoves.get(0).coordinate);
      assertEquals(500, fixture.root.getPlayouts());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void removingRestrictionsKeepsTheReplacementPendingUntilAFullResult(boolean restart)
      throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.primary.analyzeAvoid("allow", "D4", 2);
      fixture.respond(fixture.primary, fixture.primaryTransport, 0);
      fixture.primary.parseAnalysisLineForTest(info("D4", 1000));
      fixture.primary.requireResponseBeforeSend = true;
      fixture.primary.sendCommand("name");
      fixture.primary.sendCommand("kata-analyze 10");
      fixture.primary.parseAnalysisLineForTest(info("D4", 1100));
      fixture.respond(fixture.primary, fixture.primaryTransport, 1);
      fixture.respond(fixture.primary, fixture.primaryTransport, 2);
      if (restart) fixture.primary.sendCommand("kata-analyze 11");
      fixture.primary.parseAnalysisLineForTest("info");
      fixture.primary.parseAnalysisLineForTest(info("Q16", 50));

      assertEquals(50, fixture.current.getPlayouts());
      assertEquals("Q16", fixture.current.bestMoves.get(0).coordinate);
      assertNull(fixture.current.primaryAnalysisProvenance().moveRestrictions());
      assertTrue(fixture.current.hasReusablePrimaryAnalysis(50, false));
      fixture.primary.parseAnalysisLineForTest(info("Q16", 25));
      assertEquals(50, fixture.current.getPlayouts());
    }
  }

  @Test
  void restrictionRemovalCannotReplaceSavedAnalysisAtAnotherPosition() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.primary.analyzeAvoid("allow", "D4", 2);
      fixture.respond(fixture.primary, fixture.primaryTransport, 0);
      fixture.primary.parseAnalysisLineForTest(info("D4", 1000));
      BoardData other = BoardData.empty(Board.boardWidth, Board.boardHeight);
      other.setPlayouts(5000);
      BoardHistoryList history = new BoardHistoryList(other);
      Lizzie.board.setHistory(history);
      fixture.primary.sendCommand("undo");
      fixture.respond(fixture.primary, fixture.primaryTransport, 1);
      fixture.primary.sendCommand("kata-analyze 10");
      fixture.primary.parseAnalysisLineForTest(info("Q16", 50));

      assertEquals(5000, other.getPlayouts());
      assertEquals(1000, fixture.current.getPlayouts());
      assertFalse(other.isChanged);
    }
  }

  @Test
  void eachMirroredOwnerGetsItsOwnFirstRestrictedAdoption() throws Exception {
    try (Fixture fixture = new Fixture()) {
      Leelaz secondary = new Leelaz("");
      secondary.started = true;
      secondary.isLoaded = true;
      secondary.isKatago = true;
      Lizzie.leelaz2 = secondary;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      ExactSnapshotRestoreProtocolFixture.Transport secondaryTransport =
          ExactSnapshotRestoreProtocolFixture.install(secondary, command -> null);
      fixture.primary.advertiseCommandsForTest(List.of("kata-analyze", "kg-reuse-root-tree"));
      secondary.advertiseCommandsForTest(List.of("kata-analyze"));
      fixture.primary.sendCommand("kata-analyze 10");
      fixture.respond(fixture.primary, fixture.primaryTransport, 0);
      fixture.respond(secondary, secondaryTransport, 0);
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1000) + " rootInfo visits 1000");
      secondary.parseAnalysisLineForTest(info("Q16", 2000));
      fixture.primary.requireResponseBeforeSend = true;
      secondary.requireResponseBeforeSend = true;
      fixture.primary.sendCommand("name");
      fixture.primary.analyzeAvoid("allow", "D4", 1);
      secondary.parseAnalysisLineForTest(info("Q16", 2100));
      fixture.respond(fixture.primary, fixture.primaryTransport, 1);
      fixture.primary.parseAnalysisLineForTest(info("D4", 300) + " rootInfo visits 1000");
      assertEquals(1000, fixture.current.getPlayouts());
      assertEquals(2100, fixture.current.getPlayouts2());
      fixture.respond(secondary, secondaryTransport, 1);
      assertFalse(secondaryTransport.commands().get(2).contains("reuseRootTree"));
      secondary.parseAnalysisLineForTest(info("D4", 50));

      assertEquals(50, fixture.current.getPlayouts2());
      assertEquals("D4", fixture.current.bestMoves2.get(0).coordinate);
      assertEquals(1000, fixture.current.getPlayouts());
      assertEquals(300, fixture.current.bestMoves.get(0).playouts);
      assertEquals(fixture.current.primaryAnalysisProvenance().moveRestrictions(),
          fixture.current.secondaryAnalysisProvenance().moveRestrictions());
    }
  }

  @Test
  void legacyMirroredPayloadsUseTheSameOwnerBoundReplacement() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.primary.isKatago = false;
      Leelaz secondary = new Leelaz("");
      secondary.started = true;
      secondary.isLoaded = true;
      secondary.isKatago = false;
      Lizzie.leelaz2 = secondary;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      ExactSnapshotRestoreProtocolFixture.Transport secondaryTransport =
          ExactSnapshotRestoreProtocolFixture.install(secondary, command -> null);
      fixture.primary.sendCommand("lz-analyze 10");
      fixture.respond(fixture.primary, fixture.primaryTransport, 0);
      fixture.respond(secondary, secondaryTransport, 0);
      fixture.primary.parseAnalysisLineForTest(legacyInfo("Q16", 1000));
      secondary.parseAnalysisLineForTest(legacyInfo("Q16", 2000));
      assertEquals(1000, fixture.current.getPlayouts());
      assertEquals(2000, fixture.current.getPlayouts2());
      fixture.primary.requireResponseBeforeSend = true;
      secondary.requireResponseBeforeSend = true;
      fixture.primary.sendCommand("name");
      fixture.primary.analyzeAvoid("allow", "D4", 2);
      fixture.primary.parseAnalysisLineForTest(legacyInfo("Q16", 1100));
      secondary.parseAnalysisLineForTest(legacyInfo("Q16", 2100));
      assertEquals(1100, fixture.current.getPlayouts());
      assertEquals(2100, fixture.current.getPlayouts2());
      fixture.respond(fixture.primary, fixture.primaryTransport, 1);
      fixture.respond(secondary, secondaryTransport, 1);
      fixture.primary.parseAnalysisLineForTest(legacyInfo("D4", 50));
      secondary.parseAnalysisLineForTest(legacyInfo("D4", 50));

      assertEquals(50, fixture.current.getPlayouts());
      assertEquals(50, fixture.current.getPlayouts2());
      fixture.primary.parseAnalysisLineForTest(legacyInfo("D4", 25));
      secondary.parseAnalysisLineForTest(legacyInfo("D4", 25));
      assertEquals(50, fixture.current.getPlayouts());
      assertEquals(50, fixture.current.getPlayouts2());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"ponder", "candidates", "parameters"})
  void hidingAndShowingTheEstimateAgainKeepsTheSearch(String request) throws Exception {
    try (Fixture fixture = new Fixture()) {
      Lizzie.config.useMovesOwnership = true;
      fixture.primary.supportMovesOwnership = true;
      fixture.showEstimate(false, request);
      assertFalse(fixture.lastCommand().contains("wnership"), "nobody has asked for it yet");
      fixture.showEstimate(true, request);
      assertTrue(fixture.lastCommand().contains(" ownership true"));
      assertTrue(fixture.lastCommand().contains(" movesOwnership true"));
      assertEquals(1, searchesClearedForOwnership(fixture.primaryTransport.commands()));
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1000) + " ownership 0.5 -0.5");
      assertEquals(List.of(0.5, -0.5), fixture.current.estimateArray);

      fixture.showEstimate(false, request);
      assertTrue(fixture.lastCommand().contains(" ownership true"));
      assertFalse(fixture.lastCommand().contains("movesOwnership"), "it only makes reports longer");
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1200) + " ownership 0.25 -0.25");
      assertEquals(1200, fixture.current.getPlayouts());
      assertNull(fixture.current.estimateArray, "a hidden estimate is dropped");

      fixture.showEstimate(true, request);
      assertEquals(1, searchesClearedForOwnership(fixture.primaryTransport.commands()));
      fixture.primary.parseAnalysisLineForTest(info("Q16", 1300) + " ownership -0.5 0.5");
      assertEquals(List.of(-0.5, 0.5), fixture.current.estimateArray);
    }
  }

  @ParameterizedTest
  @CsvSource({"move game,false", "analysis game,true", "remote engine,false", "new process,false"})
  void hiddenEstimateIsRequestedOnlyToKeepASearch(String when, boolean asks) throws Exception {
    try (Fixture fixture = new Fixture()) {
      Lizzie.config.playponder = true;
      fixture.showEstimate(true, "ponder");
      switch (when) {
        case "move game" -> Lizzie.frame.isPlayingAgainstLeelaz = true;
        case "analysis game" -> Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
        case "remote engine" -> fixture.primary.useRemoteCompute = true;
        case "new process" -> fixture.primaryTransport.replaceReader();
        default -> throw new AssertionError(when);
      }
      fixture.showEstimate(false, "ponder");
      assertTrue(fixture.lastCommand().startsWith("kata-analyze "));
      assertEquals(asks, fixture.lastCommand().contains(" ownership true"));
    }
  }

  @Test
  void generatedMoveAsksForOwnershipOnlyWhileTheEstimateIsShown() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.showEstimate(true, "ponder");
      fixture.showEstimate(false, "ponder");
      assertTrue(fixture.lastCommand().contains(" ownership true"));
      assertTrue(fixture.primary.genmove("B", true));
      assertTrue(fixture.lastCommand().startsWith("kata-genmove_analyze B "));
      assertFalse(fixture.lastCommand().contains("wnership"));
    }
  }

  @Test
  void estimateHiddenBeforeItsRequestWasSentIsNotRequested() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.showEstimate(false, "ponder");
      fixture.primary.requireResponseBeforeSend = true;
      fixture.primary.sendCommand("name");
      Lizzie.frame.toggleShowKataEstimate();
      Lizzie.frame.toggleShowKataEstimate();
      fixture.respond(fixture.primary, fixture.primaryTransport, 1);
      assertEquals(3, fixture.primaryTransport.commands().size());
      assertEquals(0, searchesClearedForOwnership(fixture.primaryTransport.commands()));
    }
  }

  /** KataGo's rule: a search that asks for ownership after one that did not starts over. */
  private static int searchesClearedForOwnership(List<String> commands) {
    int cleared = 0;
    boolean asked = false;
    for (String command : commands) {
      if (!GtpCommandText.parse(command).isAnalyze()) continue;
      boolean asks = command.contains("wnership true");
      if (asks && !asked) cleared++;
      asked = asks;
    }
    return cleared;
  }

  private static String info(String coordinate, int visits) {
    return "info move " + coordinate + " visits " + visits + " winrate 0.6 pv " + coordinate;
  }

  private static String legacyInfo(String coordinate, int visits) {
    return "info move " + coordinate + " visits " + visits + " winrate 6000 pv " + coordinate;
  }

  private static final class Fixture implements AutoCloseable {
    private final Config previousConfig = Lizzie.config;
    private final Board previousBoard = Lizzie.board;
    private final LizzieFrame previousFrame = Lizzie.frame;
    private final GtpConsolePane previousConsole = Lizzie.gtpConsole;
    private final BottomToolbar previousToolbar = LizzieFrame.toolbar;
    private final Menu previousMenu = LizzieFrame.menu;
    private final Leelaz previousPrimary = Lizzie.leelaz;
    private final Leelaz previousSecondary = Lizzie.leelaz2;
    private final Leelaz primary;
    private final ExactSnapshotRestoreProtocolFixture.Transport primaryTransport;
    private final BoardData root;
    private final BoardData current;

    private Fixture() throws Exception {
      Lizzie.config = allocate(Config.class);
      Lizzie.config.enableLizzieCache = true;
      Lizzie.config.analyzeUpdateIntervalCentisec = 10;
      Lizzie.gtpConsole = allocate(GtpConsolePane.class);
      Lizzie.frame = allocate(HeadlessFrame.class);
      LizzieFrame.toolbar = allocate(BottomToolbar.class);
      LizzieFrame.menu = allocate(HeadlessMenu.class);
      Lizzie.frame.priorityMoveCoords = new ArrayList<>();
      root = BoardData.empty(Board.boardWidth, Board.boardHeight);
      current = BoardData.empty(Board.boardWidth, Board.boardHeight);
      root.setPlayouts(500);
      BoardHistoryList history = new BoardHistoryList(root);
      history.add(current);
      Lizzie.board = allocate(Board.class);
      Lizzie.board.setHistory(history);
      primary = new Leelaz("");
      primary.started = true;
      primary.isLoaded = true;
      primary.isKatago = true;
      primary.advertiseCommandsForTest(List.of("kata-analyze"));
      Lizzie.leelaz = primary;
      Lizzie.leelaz2 = null;
      primaryTransport = ExactSnapshotRestoreProtocolFixture.install(primary, command -> null);
    }

    private void startAnalysis(Leelaz engine, ExactSnapshotRestoreProtocolFixture.Transport transport) {
      engine.sendCommand("kata-analyze 10");
      respond(engine, transport, 0);
    }

    /** Shows or hides the estimate, then asks for analysis as that request does. */
    private void showEstimate(boolean show, String request) {
      if (request.equals("ponder")) {
        Lizzie.config.showKataGoEstimate = !show;
        Lizzie.frame.toggleShowKataEstimate();
      } else {
        Lizzie.config.showKataGoEstimate = show;
        if (request.equals("candidates")) primary.analyzeAvoid("allow", "Q16", 1);
        else primary.analyzeAvoid("avoid b D4 1");
      }
      respond(primary, primaryTransport, primaryTransport.commands().size() - 1);
    }

    private String lastCommand() {
      List<String> commands = primaryTransport.commands();
      return commands.get(commands.size() - 1);
    }

    private void respond(Leelaz engine, ExactSnapshotRestoreProtocolFixture.Transport transport,
        int index) {
      String raw = transport.rawCommands().get(index);
      int split = raw.indexOf(' ');
      String id = split > 0 && Character.isDigit(raw.charAt(0)) ? raw.substring(0, split) : "";
      engine.processCommandResponseLineForTest("=" + id);
    }

    @Override
    public void close() {
      Lizzie.config = previousConfig;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.gtpConsole = previousConsole;
      LizzieFrame.toolbar = previousToolbar;
      LizzieFrame.menu = previousMenu;
      Lizzie.leelaz = previousPrimary;
      Lizzie.leelaz2 = previousSecondary;
    }
  }

  private static final class HeadlessFrame extends LizzieFrame {
    @Override
    public BoardHistoryNode getDisplayNode() {
      return Lizzie.board.getHistory().getCurrentHistoryNode();
    }

    @Override
    public void requestAnalysisRefresh() {}

    @Override
    public void requestAnalysisTitleUpdate() {}

    @Override
    public void clearKataEstimate() {}

    @Override
    public void clearSelectImage() {}

    @Override
    public void onMainEnginePonder() {}

    @Override
    public void refresh() {}
  }

  private static final class HeadlessMenu extends Menu {
    @Override
    public void toggleEngineMenuStatus(boolean isPondering, boolean isThinking) {}
  }

  private static <T> T allocate(Class<T> type) throws Exception {
    var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
  }
}
