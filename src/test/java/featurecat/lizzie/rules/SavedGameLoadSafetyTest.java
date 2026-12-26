package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.ExactSnapshotRestoreProtocolFixture;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.BottomToolbar;
import featurecat.lizzie.gui.Input;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.SgfFailureDialogTestSupport;
import featurecat.lizzie.gui.SgfReadTestSupport;
import featurecat.lizzie.gui.SavedGamePreviewTestSupport;
import featurecat.lizzie.gui.SgfSaveCoordinator;
import featurecat.lizzie.gui.SgfSaveTestSupport;
import featurecat.lizzie.gui.SidebarPanel;
import featurecat.lizzie.gui.TempGameData;
import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.HeadlessException;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.event.AWTEventListener;
import java.awt.event.MouseEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseListener;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLayeredPane;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Real file/saved-list entrypoints and SGF I/O; only native painting/analysis are stubbed. */
@Isolated("Uses shared Lizzie state and observes the queued open-failure dialog")
class SavedGameLoadSafetyTest {
  private static final String ORIGINAL_SGF =
      "(;SZ[5]KM[6.5]PB[original black]PW[original white]RE[B+2.5]C[original root]"
          + ";B[aa](;W[bb]C[original selected];B[cc]C[original leaf])"
          + "(;W[ee]C[original branch]))";
  private static final String SAVED_SGF =
      "(;SZ[5]KM[7.5]PB[saved black]PW[saved white]C[saved root]"
          + ";B[dd](;W[cc];B[ee])(;W[ba]C[saved branch];B[ab]))";

  @TempDir Path directory;
  private RulesLayerTestHarness rules;
  private SavedListFrame frame;
  private Config config;
  private JPanel list;
  private JLayeredPane listContainer;
  private JPopupMenu preview;
  private File originalFile;
  private String originalPlayers;
  private String originalResult;
  private ResourceBundle previousResources;
  private EngineManager previousManager;
  private Leelaz previousSecondary;
  private File previousFile;
  private Thread.UncaughtExceptionHandler previousExceptionHandler;
  private final List<Throwable> asynchronousFailures = new CopyOnWriteArrayList<>();
  private final AtomicInteger errorDialogs = new AtomicInteger();
  private final CountDownLatch errorDialogAttempted = new CountDownLatch(1);
  private AWTEventListener dialogResponder;
  private SgfFailureDialogTestSupport dialogOwner;
  private ExactSnapshotRestoreProtocolFixture.Transport transport;
  private final List<String> synchronizedSnapshots = new CopyOnWriteArrayList<>();

  enum EntryPoint { BUTTON, THUMBNAIL, PREVIEW }

  enum FileOpenEntry { DROP, STARTUP }

  enum SavedPosition {
    BRANCH(2, "1,0,w_3,3,b"),
    MOVE_NUMBER(1, "");

    final int moveNumber;
    final String moves;

    SavedPosition(int moveNumber, String moves) {
      this.moveNumber = moveNumber;
      this.moves = moves;
    }
  }

  enum Slot {
    MANUAL(false, "game1"),
    AUTO(true, "autoGame1");

    final boolean automatic;
    final String filename;

    Slot(boolean automatic, String filename) {
      this.automatic = automatic;
      this.filename = filename;
    }
  }

  static Stream<Arguments> failedOpens() {
    return Arrays.stream(EntryPoint.values()).flatMap(entry ->
        Arrays.stream(SavedPosition.values()).flatMap(position ->
            Arrays.stream(Slot.values()).flatMap(slot ->
                Stream.of("missing", "malformed")
                    .map(input -> Arguments.of(entry, position, slot, input)))));
  }

  static Stream<Arguments> successfulOpens() {
    return Arrays.stream(EntryPoint.values()).flatMap(entry ->
        Arrays.stream(SavedPosition.values()).flatMap(position ->
            Arrays.stream(Slot.values()).flatMap(slot ->
                Stream.of(false, true)
                    .map(loadLast -> Arguments.of(entry, position, slot, loadLast)))));
  }

  static Stream<Arguments> failedExternalOpens() {
    return Arrays.stream(FileOpenEntry.values()).flatMap(entry ->
        Stream.of("missing", "malformed", "gib-short-ini", "gib-invalid-coordinate",
            "gib-unrecognized", "gib-apply-failure").map(input -> Arguments.of(entry, input)));
  }

  @Test
  void previewScalingFailureDoesNotHideSavedGame() throws Exception {
    prepareSavedItem(SavedPosition.MOVE_NUMBER, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    BoardHistoryList original = Lizzie.board.getHistory();
    String metadata = config.saveBoardConfig.toString();
    try (var previewRead = SavedGamePreviewTestSupport.failAfterDecode(frame)) {
      SwingUtilities.invokeAndWait(frame::showTempGamePanel);
      previewRead.awaitStarted();
      previewRead.release();
      SavedGamePreviewTestSupport.awaitPending(frame);
      assertEquals(1, previewRead.reads(), "The decoded image must reach the failure boundary");
    }
    SwingUtilities.invokeAndWait(() -> {
      assertSame(original, Lizzie.board.getHistory());
      assertEquals(metadata, config.saveBoardConfig.toString());
      assertTrue(listContainer.isVisible());
      assertEquals(0, errorDialogs.get());
      assertNull(frame.reportedSaveFailure);
      click(EntryPoint.BUTTON, SavedPosition.MOVE_NUMBER, Slot.MANUAL);
    });
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(() -> {
      assertFalse(listContainer.isVisible());
      assertEquals("saved root", Lizzie.board.getHistory().getStart().getData().comment);
      assertEquals(1, Lizzie.board.getCurrentMovenumber());
      assertEquals(0, errorDialogs.get());
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"file", "string", "download", "async-string", "parser", "gib"})
  void disabledAutomaticAnalysisStillSynchronizesLoadedRecordAndAllowsManualResume(String entry)
      throws Exception {
    installAcknowledgingEngine();
    SwingUtilities.invokeAndWait(() -> {
      frame.togglePonderMannul();
      assertTrue(Lizzie.leelaz.isPondering());
    });
    awaitAnalysisCommandCount(1);
    SwingUtilities.invokeAndWait(() -> {
      frame.togglePonderMannul();
      assertTrue(frame.isUserAnalysisPaused());
    });
    transport.awaitResponses();
    long analysisBeforeLoad = analysisCommandCount();
    synchronizedSnapshots.clear();
    File file = directory.resolve(entry.equals("gib") ? "opened.gib" : "opened.sgf").toFile();
    Files.writeString(file.toPath(), entry.equals("gib")
        ? "INI 0 0 0\nSTO 0 1 1 3 3\nSTO 0 2 2 15 15\n" : SAVED_SGF);

    SwingUtilities.invokeAndWait(() -> {
      switch (entry) {
        case "file", "gib" -> assertTrue(frame.loadFile(file, true, false));
        case "string" -> assertTrue(frame.loadSgfString(SAVED_SGF, 0, true, false, null));
        case "download" -> assertTrue(frame.loadDownloadedSgfString(SAVED_SGF, 0, true, false, null));
        case "async-string" -> frame.loadSgfStringAsync(SAVED_SGF, 0, true, false, null);
        case "parser" -> assertTrue(SGFParser.loadFromString(SAVED_SGF));
        default -> throw new AssertionError(entry);
      }
    });
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS), "load must reach engine sync");
    SwingUtilities.invokeAndWait(frame.resumeAction);
    transport.awaitResponses();

    assertFalse(synchronizedSnapshots.isEmpty(), "the engine must receive the new position");
    assertFalse(Lizzie.board.isEngineAlignmentPending());
    assertFalse(Lizzie.leelaz.isPondering(), "opening a record must respect the disabled setting");
    assertEquals(analysisBeforeLoad, analysisCommandCount());
    assertNull(getFrameField("automaticQuickAnalysisTask"));

    SwingUtilities.invokeAndWait(frame::togglePonderMannul);
    awaitAnalysisCommandCount(analysisBeforeLoad + 1);
    assertTrue(Lizzie.leelaz.isPondering(), "explicit analysis remains available after loading");
    assertEquals(analysisBeforeLoad + 1, analysisCommandCount());
    assertFalse(config.autoQuickAnalyzeOnLoad, "manual resume must not change the saved preference");
  }

  static Stream<Arguments> pendingLoadAnalysisControls() {
    return Stream.of("file", "string", "download", "async-string", "parser", "gib")
        .flatMap(entry -> Stream.of(false, true).map(toolbar -> Arguments.of(entry, toolbar)));
  }

  @ParameterizedTest
  @MethodSource("pendingLoadAnalysisControls")
  void manualAnalysisDuringLoadWaitsForSynchronization(String entry, boolean toolbar)
      throws Exception {
    CountDownLatch snapshotSent = holdNextSnapshotResponse();
    File file = directory.resolve(entry.equals("gib") ? "pending.gib" : "pending.sgf").toFile();
    Files.writeString(file.toPath(), entry.equals("gib")
        ? "INI 0 0 0\nSTO 0 1 1 3 3\nSTO 0 2 2 15 15\n" : SAVED_SGF);
    SwingUtilities.invokeAndWait(() -> {
      switch (entry) {
        case "file", "gib" -> assertTrue(frame.loadFile(file, true, false));
        case "string" -> assertTrue(frame.loadSgfString(SAVED_SGF, 0, true, false, null));
        case "download" -> assertTrue(frame.loadDownloadedSgfString(SAVED_SGF, 0, true, false, null));
        case "async-string" -> frame.loadSgfStringAsync(SAVED_SGF, 0, true, false, null);
        case "parser" -> assertTrue(SGFParser.loadFromString(SAVED_SGF));
        default -> throw new AssertionError(entry);
      }
    });
    assertTrue(snapshotSent.await(5, TimeUnit.SECONDS), "hold the real loadsgf ACK");
    activateAnalysisControl(toolbar);
    activateAnalysisControl(toolbar);
    assertTrue(Lizzie.board.isEngineAlignmentPending());
    assertFalse(Lizzie.leelaz.isPondering());
    assertEquals(0, analysisCommandCount(), "analysis must wait for the confirmed position");
    releaseSnapshotResponse();
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(frame.resumeAction);
    awaitAnalysisCommandCount(1);
    assertFalse(Lizzie.board.isEngineAlignmentPending());
    assertTrue(Lizzie.leelaz.isPondering());
    assertNull(getFrameField("automaticQuickAnalysisTask"), "manual start uses foreground analysis");
    assertFalse(config.autoQuickAnalyzeOnLoad);
  }

  @Test
  void pendingManualAnalysisDoesNotCarryIntoAnotherRecord() throws Exception {
    CountDownLatch snapshotSent = holdNextSnapshotResponse();
    SwingUtilities.invokeAndWait(() ->
        assertTrue(frame.loadSgfString(SAVED_SGF, 0, true, false, null)));
    assertTrue(snapshotSent.await(5, TimeUnit.SECONDS));
    activateAnalysisControl(false);
    // Finish the first sync, but keep its EDT continuation queued until another record is loaded.
    releaseSnapshotResponse();
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS));
    Runnable staleResume = frame.resumeAction;
    frame.resumeScheduled = new CountDownLatch(1);
    SwingUtilities.invokeAndWait(() -> {
      assertTrue(frame.loadSgfString(ORIGINAL_SGF, 0, true, false, null));
      staleResume.run();
    });
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(frame.resumeAction);
    transport.awaitResponses();
    assertEquals(0, analysisCommandCount());
    assertFalse(Lizzie.leelaz.isPondering());
  }

  @Test
  void asynchronousStringApplicationCompletesBeforeTheEngineAcknowledgesThePosition() throws Exception {
    CountDownLatch snapshotSent = holdNextSnapshotResponse();
    var applied = frame.loadSgfStringAsync(SAVED_SGF, 0, true, false, null);
    assertTrue(applied.get(5, TimeUnit.SECONDS));
    assertTrue(snapshotSent.await(5, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(() -> {
      assertTrue(Lizzie.board.isEngineAlignmentPending());
      assertEquals(0, analysisCommandCount());
      assertEquals("saved root", Lizzie.board.getHistory().getStart().getData().comment);
    });
    releaseSnapshotResponse();
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(frame.resumeAction);
    transport.awaitResponses();
    assertFalse(Lizzie.board.isEngineAlignmentPending());
  }

  private CountDownLatch holdNextSnapshotResponse() throws Exception {
    CountDownLatch snapshotSent = new CountDownLatch(1);
    installAcknowledgingEngine(command -> {
      if (command.startsWith("loadsgf ") && snapshotSent.getCount() != 0) {
        snapshotSent.countDown();
        return null;
      }
      return ExactSnapshotRestoreProtocolFixture.Response.success();
    });
    return snapshotSent;
  }

  private void releaseSnapshotResponse() {
    String request = transport.rawCommands().stream()
        .filter(command -> command.contains(" loadsgf ")).findFirst().orElseThrow();
    transport.respond("=" + request.substring(0, request.indexOf(' ')));
  }

  private void activateAnalysisControl(boolean toolbar) throws Exception {
    BottomToolbar control = RulesLayerTestHarness.allocate(AnalysisControlToolbar.class);
    Method toggle = BottomToolbar.class.getDeclaredMethod("toggleAnalysisFromToolbar");
    toggle.setAccessible(true);
    SwingUtilities.invokeAndWait(() -> {
      if (toolbar) {
        try {
          toggle.invoke(control);
        } catch (ReflectiveOperationException failure) {
          throw new AssertionError(failure);
        }
      } else {
        new Input().keyPressed(new KeyEvent(new JPanel(), KeyEvent.KEY_PRESSED,
            0L, 0, KeyEvent.VK_SPACE, ' '));
      }
    });
  }

  static final class AnalysisControlToolbar extends BottomToolbar {
    @Override public void setTxtUnfocuse() {}
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void loadCompletionUsesCurrentAutomaticAnalysisSetting(boolean enabled) throws Exception {
    installAcknowledgingEngine();
    config.autoQuickAnalyzeOnLoad = !enabled;
    SwingUtilities.invokeAndWait(() ->
        assertTrue(frame.loadSgfString("(;SZ[5])", 0, true, false, null)));
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS));
    assertEquals(0, analysisCommandCount());

    SwingUtilities.invokeAndWait(() -> {
      config.autoQuickAnalyzeOnLoad = enabled;
      frame.resumeAction.run();
    });
    if (enabled) awaitAnalysisCommandCount(1);
    assertEquals(enabled, Lizzie.leelaz.isPondering());
    assertEquals(enabled ? 1 : 0, analysisCommandCount());
  }

  private void awaitAnalysisCommandCount(long expected) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (analysisCommandCount() < expected && System.nanoTime() < deadline) {
      transport.awaitResponses();
      Thread.sleep(5);
    }
    assertEquals(expected, analysisCommandCount(), transport.commands().toString());
  }

  private long analysisCommandCount() {
    return transport.commands().stream().filter(command -> command.startsWith("kata-analyze")).count();
  }

  @BeforeEach
  void prepare() throws Exception {
    SgfSaveTestSupport.awaitPending();
    SgfReadTestSupport.awaitPending();
    previousResources = Lizzie.resourceBundle;
    previousManager = Lizzie.engineManager;
    previousSecondary = Lizzie.leelaz2;
    previousFile = LizzieFrame.curFile;
    previousExceptionHandler = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
      if (thread.getName().startsWith("AWT-EventQueue")
          && GraphicsEnvironment.isHeadless()
          && failure instanceof HeadlessException
          && Arrays.stream(failure.getStackTrace()).anyMatch(element ->
              element.getClassName().equals(JOptionPane.class.getName())
                  && element.getMethodName().equals("showMessageDialog"))) {
        errorDialogs.incrementAndGet();
        errorDialogAttempted.countDown();
      } else {
        asynchronousFailures.add(failure);
      }
    });
    if (!GraphicsEnvironment.isHeadless()) {
      dialogResponder = event -> {
        if (event.getID() != WindowEvent.WINDOW_OPENED
            || !(event.getSource() instanceof JDialog dialog)) return;
        JOptionPane pane = findOptionPane(dialog);
        if (pane == null || !Lizzie.resourceBundle
            .getString("LizzieFrame.prompt.failedToOpenFile").equals(pane.getMessage())) return;
        errorDialogs.incrementAndGet();
        errorDialogAttempted.countDown();
        pane.setValue(JOptionPane.OK_OPTION);
      };
      Toolkit.getDefaultToolkit().addAWTEventListener(dialogResponder, AWTEvent.WINDOW_EVENT_MASK);
    }
    rules = RulesLayerTestHarness.open();
    Lizzie.resourceBundle = ResourceBundle.getBundle("l10n.DisplayStrings", Locale.ENGLISH);
    Lizzie.engineManager = null;
    Lizzie.leelaz2 = null;
    config = ConfigTestHelper.createForTests(directory);
    config.persisted = new JSONObject().put("filesystem", new JSONObject());
    config.uiConfig = new JSONObject();
    config.saveBoardConfig = new JSONObject();
    config.playSound = true;
    config.readKomi = true;
    config.showComment = true;
    config.showListPane = true;
    config.showVariationGraph = true;
    config.initialMaxScoreLead = 10;
    config.autoQuickAnalyzeOnLoad = false;
    Lizzie.config = config;
    Files.createDirectories(directory.resolve("save"));
    originalFile = directory.resolve("current.sgf").toFile();
    Files.writeString(originalFile.toPath(), ORIGINAL_SGF);
    frame = RulesLayerTestHarness.allocate(SavedListFrame.class);
    frame.resumeScheduled = new CountDownLatch(1);
    Lizzie.frame = frame;
    SwingUtilities.invokeAndWait(() -> {
      dialogOwner = SgfFailureDialogTestSupport.install();
      QuietMenu menu = RulesLayerTestHarness.allocate(QuietMenu.class);
      menu.txtKomi = new JTextField();
      LizzieFrame.menu = menu;
      frame.mainPanel = new JPanel();
      frame.mainPanel.setSize(1024, 768);
      frame.commentScrollPane = new JScrollPane();
      frame.commentEditPane = new JScrollPane();
      frame.commentEditPane.setVisible(false); // The real frame starts without an open comment draft.
      frame.sidebarPanel = RulesLayerTestHarness.allocate(QuietSidebar.class);
      setFrameField("varTreeScrollPane", new JScrollPane());
      frame.listScrollpane = new JScrollPane();
      list = new JPanel();
      listContainer = new JLayeredPane();
      listContainer.setVisible(false);
      setFrameField("tempGamePanel", list);
      setFrameField("tempGamePanelAll", listContainer);
      setFrameField("tempGamePanelTop", new JPanel());
      setFrameField("tempGameScrollPanel", new JScrollPane(list));
      Lizzie.board.setHistory(SGFParser.parseSgf(ORIGINAL_SGF, true));
      BoardHistoryList history = Lizzie.board.getHistory();
      menu.txtKomi.setText(String.valueOf(history.getGameInfo().getKomi()));
      history.setHead(history.getStart().next().orElseThrow().next().orElseThrow());
      frame.setPlayers("original white", "original black");
      frame.setResult("B+2.5");
      originalPlayers = frame.playerTitle;
      try {
        originalResult = (String) getFrameField("resultTitle");
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
      LizzieFrame.curFile = originalFile;
      LizzieFrame.fileNameTitle = originalFile.getName();
      LizzieFrame.canGoAfterload = true;
    });
  }

  @AfterEach
  void restore() throws Exception {
    try {
      SgfSaveTestSupport.awaitPending();
      SgfReadTestSupport.awaitPending();
      if (frame != null && frame.historyAtFailedPlayerUpdate != null) awaitHistoryRestores();
      if (frame != null) {
        SavedGamePreviewTestSupport.clear(frame);
        SwingUtilities.invokeAndWait(() -> {});
        Object coordinator = getFrameField("kifuEngineSyncCoordinator");
        ExecutorService worker = null;
        if (coordinator != null) {
          Field field = coordinator.getClass().getDeclaredField("executor");
          field.setAccessible(true);
          worker = (ExecutorService) field.get(coordinator);
        }
        SwingUtilities.invokeAndWait(() -> {
          if (preview != null) preview.setVisible(false);
          frame.shutdownKifuEngineSyncCoordinator();
          dialogOwner.close();
        });
        if (worker != null) assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        SwingUtilities.invokeAndWait(() -> {});
      }
    } finally {
      try {
        if (transport != null) transport.close();
      } finally {
        if (dialogResponder != null) Toolkit.getDefaultToolkit().removeAWTEventListener(dialogResponder);
        if (rules != null) rules.close();
        Lizzie.resourceBundle = previousResources;
        Lizzie.engineManager = previousManager;
        Lizzie.leelaz2 = previousSecondary;
        LizzieFrame.curFile = previousFile;
        Thread.setDefaultUncaughtExceptionHandler(previousExceptionHandler);
      }
    }
    if (!asynchronousFailures.isEmpty()) {
      throw new AssertionError("Unexpected asynchronous saved-list failure", asynchronousFailures.get(0));
    }
  }

  @ParameterizedTest(name = "{0}, {1}, {2}, {3}")
  @MethodSource("failedOpens")
  void failedSavedItemOpenPreservesCurrentGameAndKeepsListOpen(
      EntryPoint entry, SavedPosition position, Slot slot, String input) throws Exception {
    prepareSavedItem(entry, position, slot);
    if (input.equals("malformed")) Files.writeString(savedFile(slot), "not an SGF game tree");
    BoardHistoryList history = Lizzie.board.getHistory();
    BoardHistoryNode selected = history.getCurrentHistoryNode();
    Stone[] stones = history.getStones().clone();
    String originalTree = SGFParser.saveToString(false);
    String originalMetadata = config.saveBoardConfig.toString();

    SwingUtilities.invokeAndWait(() -> click(entry, position, slot));
    assertTrue(errorDialogAttempted.await(5, TimeUnit.SECONDS), "the load failure must be reported");
    drainSavedOpen();

    assertAll(
        () -> assertSame(history, Lizzie.board.getHistory()),
        () -> assertSame(selected, Lizzie.board.getHistory().getCurrentHistoryNode()),
        () -> assertArrayEquals(stones, Lizzie.board.getHistory().getStones()),
        () -> assertEquals(originalTree, SGFParser.saveToString(false), "all branches/comments survive"),
        () -> assertEquals("original selected", Lizzie.board.getData().comment),
        () -> assertSame(originalFile, LizzieFrame.curFile),
        () -> assertEquals(originalFile.getName(), LizzieFrame.fileNameTitle),
        () -> assertEquals(originalPlayers, frame.playerTitle),
        () -> assertEquals(originalResult, getFrameField("resultTitle")),
        () -> assertEquals(ORIGINAL_SGF, Files.readString(originalFile.toPath())),
        () -> assertEquals(originalMetadata, config.saveBoardConfig.toString()),
        () -> assertEquals(0, frame.listCloses),
        () -> assertTrue(listContainer.isVisible()),
        () -> assertTrue((Boolean) getFrameField("canShowBigBoardImage")),
        () -> assertFalse(config.showListPane),
        () -> assertFalse(config.showVariationGraph),
        () -> assertTrue(config.playSound),
        () -> assertTrue(LizzieFrame.canGoAfterload),
        () -> assertFalse(Lizzie.board.isLoadingFile),
        () -> assertEquals(1, errorDialogs.get()),
        () -> assertNull(getFrameField("kifuEngineSyncCoordinator")),
        () -> assertEquals(1, frame.resumeScheduled.getCount()));
    if (entry == EntryPoint.PREVIEW) assertTrue(preview.isVisible());
  }

  @ParameterizedTest(name = "{0}, {1}, {2}, loadLast={3}")
  @MethodSource("successfulOpens")
  void successfulSavedItemOpenRestoresSavedPositionBeforeResuming(
      EntryPoint entry, SavedPosition position, Slot slot, boolean loadLast) throws Exception {
    prepareSavedItem(entry, position, slot);
    Files.writeString(savedFile(slot), SAVED_SGF);
    config.loadSgfLast = loadLast;
    installAcknowledgingEngine();
    BoardHistoryList previous = Lizzie.board.getHistory();
    SwingUtilities.invokeAndWait(() -> click(entry, position, slot));
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS), "the real load must reach engine sync");
    SwingUtilities.invokeAndWait(() -> {});
    transport.awaitResponses();

    BoardHistoryList loaded = Lizzie.board.getHistory();
    BoardHistoryNode first = loaded.getStart().next().orElseThrow();
    BoardHistoryNode expected = position == SavedPosition.BRANCH
        ? first.getVariation(1).orElseThrow() : first;
    assertAll(
        () -> assertNotSame(previous, loaded),
        () -> assertSame(expected, loaded.getCurrentHistoryNode()),
        () -> assertSame(expected, frame.nodeWhenListClosed),
        () -> assertSame(expected, frame.nodeWhenResumeScheduled),
        () -> assertEquals(position.moveNumber, Lizzie.board.getCurrentMovenumber()),
        () -> assertEquals(2, first.numberOfChildren(), "restoring a branch must not duplicate moves"),
        () -> assertEquals(Stone.BLACK, rules.stoneAt(3, 3)),
        () -> assertEquals(position == SavedPosition.BRANCH ? Stone.WHITE : Stone.EMPTY, rules.stoneAt(1, 0)),
        () -> assertEquals(Stone.EMPTY, rules.stoneAt(0, 0), "the previous game must be replaced"),
        () -> assertEquals("saved root", loaded.getStart().getData().comment),
        () -> assertEquals(slot.filename + ".sgf", LizzieFrame.fileNameTitle),
        () -> assertEquals(1, frame.listCloses),
        () -> assertFalse(listContainer.isVisible()),
        () -> assertFalse((Boolean) getFrameField("canShowBigBoardImage")),
        () -> assertTrue(config.showListPane),
        () -> assertTrue(config.showVariationGraph),
        () -> assertTrue(config.playSound),
        () -> assertFalse(Lizzie.board.isLoadingFile),
        () -> assertEquals(0, errorDialogs.get()));
    assertEquals(1, synchronizedSnapshots.size(), "exact restore must load one history anchor");
    BoardHistoryList engineSnapshot = SGFParser.parseSgf(synchronizedSnapshots.get(0), true);
    assertArrayEquals(loaded.getStart().getData().stones, engineSnapshot.getStart().getData().stones);
    assertEquals(loaded.getStart().getData().blackToPlay, engineSnapshot.getStart().getData().blackToPlay);
    // The acknowledged restore loads its immutable history anchor, then the path to the cursor.
    List<String> commands = transport.commands();
    int anchor = 0;
    while (!commands.get(anchor).startsWith("loadsgf ")) anchor++;
    List<String> restoredMoves = commands.subList(anchor + 1, commands.size()).stream()
        .filter(command -> command.startsWith("play ")).toList();
    assertEquals(position == SavedPosition.BRANCH
        ? List.of("play B D2", "play W B5") : List.of("play B D2"), restoredMoves);
    if (entry == EntryPoint.PREVIEW) assertFalse(preview.isVisible());
  }

  /** Paths are child indexes from the root; the reopened game must have the same tree. */
  static Stream<Arguments> reopenedPositions() {
    return Stream.of(
        Arguments.of("setup on the main line",
            "(;SZ[5];B[aa];W[bb];AE[aa];B[cc];W[dd])", List.of(0, 0, 0, 0, 0)),
        Arguments.of("setup inside a variation",
            "(;SZ[5];B[aa];W[bb](;B[cc];W[dd])(;B[dc];W[cd];AE[bb]AB[ee];B[ba];W[ab]))",
            List.of(0, 0, 1, 0, 0, 0, 0)),
        Arguments.of("variation that starts with setup",
            "(;SZ[5];B[aa];W[bb](;B[cc];W[dd])(;AE[aa];B[ee];W[dd]))", List.of(0, 0, 1, 0, 0)),
        Arguments.of("consecutive setups and a pass",
            "(;SZ[5];B[aa];W[bb];AE[aa];AW[ee];B[];W[aa])", List.of(0, 0, 0, 0, 0, 0)),
        Arguments.of("setup before the first move",
            "(;SZ[5];AB[aa]AW[bb];B[cc];W[dd])", List.of(0, 0, 0)),
        Arguments.of("root setup stones",
            "(;SZ[5]AB[aa]AW[bb]PL[B];B[cc];AE[aa];W[dd])", List.of(0, 0, 0)),
        Arguments.of("no setup, main line",
            "(;SZ[5];B[aa];W[bb](;B[cc];W[dd])(;B[dc];W[cd]))", List.of(0, 0, 0)),
        Arguments.of("no setup, variation",
            "(;SZ[5];B[aa];W[bb](;B[cc];W[dd])(;B[dc];W[cd]))", List.of(0, 0, 1, 0)),
        Arguments.of("start of the game",
            "(;SZ[5];B[aa];W[bb];AE[aa];B[cc])", List.of()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("reopenedPositions")
  void savedGameReopensAtTheSameNodeWithoutAddingMoves(
      String name, String sgf, List<Integer> path) throws Exception {
    BoardHistoryNode saved = saveAndReopen(sgf, path, false, () -> {});
    assertReopenedAt(saved, path);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("reopenedPositions")
  void automaticSaveReopensAtTheSameNodeWithoutAddingMoves(
      String name, String sgf, List<Integer> path) throws Exception {
    BoardHistoryNode saved = saveAndReopen(sgf, path, true, () -> {});
    assertReopenedAt(saved, path);
  }

  @ParameterizedTest(name = "automatic={0}")
  @ValueSource(booleans = {false, true})
  void startStonesAreNotPlayedAgainWhenTheSavedGameReopens(boolean automatic) throws Exception {
    List<Integer> path = List.of(0, 0, 0);
    BoardHistoryNode saved = saveAndReopen(
        "(;SZ[5]AB[ba]AB[ab]PL[W];W[cc];AE[ba];B[dd])", path, automatic, () -> {});
    assertReopenedAt(saved, path);
  }

  /** Earlier versions ended the list with the start stones, captured ones included. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "(;SZ[5]AB[ba]AB[ab]PL[W];W[cc];AE[ba];B[dd])|3,3,b_2,2,w",
        "(;SZ[5]AB[ba]AB[ab]PL[W];W[cc];AE[ba];B[dc];W[ee];W[ba];B[dd])"
            + "|3,3,b_1,0,w_4,4,w_3,2,b_2,2,w"
      })
  void startStonesInAListOfAnEarlierVersionAreNotPlayedAgain(String sgf, String moves)
      throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          BoardHistoryList history = SGFParser.parseSgf(sgf, true);
          history.toStart();
          Lizzie.board.setHistory(history);
          String before = shape(history.getStart());

          Lizzie.board.goToSavedPosition(moves + "_0,1,b_0,0,w_1,0,b", 0);

          assertEquals(before, shape(history.getStart()), "no move may be added");
          assertSame(history.getMainEnd(), history.getCurrentHistoryNode());
        });
  }

  /** A trial counts its moves again from 0, but the list still has every move from the root. */
  static Stream<Arguments> trialPositions() {
    return Stream.of(
        Arguments.of("(;SZ[5];B[aa];W[bb];B[cc];W[dd])", List.of(0, 0, 0), "", List.of(0, 0, 0)),
        Arguments.of("(;SZ[5](;B[aa];W[bb];B[cc])(;W[dd];B[ee]))", List.of(0, 0, 0), "33w",
            List.of(0, 0, 0, 0)),
        Arguments.of("(;SZ[5];B[aa];W[bb];AE[aa];B[cc])", List.of(0, 0, 0, 0), "33w",
            List.of(0, 0, 0, 0, 0)),
        Arguments.of("(;SZ[5];B[aa];W[bb];AE[aa];B[cc])", List.of(0, 0, 0, 0), "00w44b",
            List.of(0, 0, 0, 0, 0, 0)))
        .flatMap(position -> Stream.of(false, true).map(automatic -> Arguments.of(
            position.get()[0], position.get()[1], position.get()[2], position.get()[3], automatic)));
  }

  @ParameterizedTest(name = "{0} at {1}, trial {2}, automatic={4}")
  @MethodSource("trialPositions")
  void gameSavedDuringATrialReopensAtTheTrialPosition(String sgf, List<Integer> start,
      String trialMoves, List<Integer> path, boolean automatic) throws Exception {
    BoardHistoryNode saved = saveAndReopen(sgf, start, automatic, () -> playTrial(trialMoves));
    assertEquals(trialMoves.length() / 3, saved.getData().moveNumber, "the trial restarts numbering");
    assertReopenedAt(saved, path);
  }

  @ParameterizedTest(name = "trial {0}")
  @ValueSource(strings = {"", "33b", "10w33b"})
  void trialInAGameWithStartStonesReopensAtTheTrialPosition(String trialMoves) throws Exception {
    BoardHistoryNode saved = saveAndReopen(
        "(;SZ[5]AB[ba]AB[ab]PL[W];W[cc];AE[ba];B[dc];W[ee])", List.of(0, 0, 0, 0), true,
        () -> playTrial(trialMoves));
    assertReopenedAt(saved, pathOf(saved));
  }

  private static void playTrial(String moves) {
    Lizzie.board.beginTrial();
    for (int i = 0; i < moves.length(); i += 3) {
      int before = Lizzie.board.getCurrentMovenumber();
      Lizzie.board.place(moves.charAt(i) - '0', moves.charAt(i + 1) - '0',
          moves.charAt(i + 2) == 'b' ? Stone.BLACK : Stone.WHITE);
      assertEquals(before + 1, Lizzie.board.getCurrentMovenumber(), "the trial move must be played");
    }
  }

  @ParameterizedTest(name = "automatic={0}")
  @ValueSource(booleans = {false, true})
  void gameSavedOnASetupReopensAtTheMoveBeforeItWithoutAddingMoves(boolean automatic)
      throws Exception {
    // The saved list does not say whether the setup after its last move was selected.
    BoardHistoryNode saved = saveAndReopen(
        "(;SZ[5];B[aa];W[bb];AE[aa];B[cc])", List.of(0, 0, 0), automatic, () -> {});
    assertReopenedAt(saved.previous().orElseThrow(), List.of(0, 0));
  }

  @Test
  void savedMovesMissingFromTheFileAreStillPlayed() throws Exception {
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.board.setHistory(SGFParser.parseSgf("(;SZ[5];B[aa])", true));
      Lizzie.board.goToSavedPosition("1,1,w_0,0,b", 2);
    });
    assertEquals(List.of(0, 0), pathOf(Lizzie.board.getHistory().getCurrentHistoryNode()));
    assertEquals(Stone.WHITE, rules.stoneAt(1, 1));
  }

  private BoardHistoryNode saveAndReopen(
      String sgf, List<Integer> path, boolean automatic, Runnable beforeSave) throws Exception {
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig);
    AtomicReference<BoardHistoryNode> saved = new AtomicReference<>();
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.board.setHistory(SGFParser.parseSgf(sgf, true));
      BoardHistoryList history = Lizzie.board.getHistory();
      history.setHead(nodeAt(history, path));
      beforeSave.run();
      saved.set(history.getCurrentHistoryNode());
    });
    if (automatic) {
      setFrameField("autoSaveStartupPrepared", true);
      setFrameField("autoSaveRecoveryComplete", true);
      assertTrue(frame.saveAutoGame(1));
    } else {
      assertTrue(frame.addTempGame(1, "saved game"));
    }
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.board.setHistory(SGFParser.parseSgf(ORIGINAL_SGF, true));
      frame.showTempGamePanel();
      click(EntryPoint.BUTTON, null, null);
    });
    assertTrue(frame.resumeScheduled.await(5, TimeUnit.SECONDS), "the saved game must open");
    SwingUtilities.invokeAndWait(() -> {});
    return saved.get();
  }

  private static void assertReopenedAt(BoardHistoryNode saved, List<Integer> path) {
    BoardHistoryList loaded = Lizzie.board.getHistory();
    BoardHistoryNode root = saved;
    while (root.previous().isPresent()) root = root.previous().get();
    BoardHistoryNode savedRoot = root;
    assertAll(
        () -> assertNotSame(savedRoot, loaded.getStart(), "the game must come from the file"),
        () -> assertEquals(shape(savedRoot), shape(loaded.getStart()), "no variation may be added"),
        () -> assertEquals(path, pathOf(loaded.getCurrentHistoryNode())),
        () -> assertArrayEquals(saved.getData().stones, loaded.getStones()));
  }

  private static BoardHistoryNode nodeAt(BoardHistoryList history, List<Integer> path) {
    BoardHistoryNode node = history.getStart();
    for (int index : path) node = node.getVariation(index).orElseThrow();
    return node;
  }

  private static List<Integer> pathOf(BoardHistoryNode node) {
    java.util.LinkedList<Integer> path = new java.util.LinkedList<>();
    while (node.previous().isPresent()) {
      BoardHistoryNode parent = node.previous().get();
      path.addFirst(parent.getVariations().indexOf(node));
      node = parent;
    }
    return path;
  }

  private static String shape(BoardHistoryNode node) {
    StringBuilder shape = new StringBuilder("(").append(node.getData().getNodeKind());
    node.getVariations().forEach(child -> shape.append(shape(child)));
    return shape.append(')').toString();
  }

  static Stream<Arguments> overwrittenItems() {
    return Arrays.stream(EntryPoint.values()).flatMap(entry ->
        Arrays.stream(Slot.values()).map(slot -> Arguments.of(entry, slot)));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("overwrittenItems")
  void overwrittenItemCannotOpenBeforePublicationAndUsesLatestPositionAfterwards(
      EntryPoint entry, Slot slot) throws Exception {
    prepareSavedItem(entry, SavedPosition.BRANCH, slot);
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig);
    Files.writeString(savedFile(slot), SAVED_SGF);
    setFrameField("autoSaveStartupPrepared", true);
    setFrameField("autoSaveRecoveryComplete", true);
    Lizzie.setPrimaryEngine(null);
    BoardHistoryList current = Lizzie.board.getHistory();
    BoardHistoryNode selected = current.getCurrentHistoryNode();
    String metadata = config.saveBoardConfig.toString();
    AtomicReference<CompletableFuture<Boolean>> save = new AtomicReference<>();

    try (var held = SgfSaveTestSupport.holdPublicationOf(savedFile(slot))) {
      SwingUtilities.invokeAndWait(() -> {
        if (slot.automatic) {
          save.set(frame.saveAutoGameAsync(1));
        } else {
          try {
            Method overwrite = LizzieFrame.class.getDeclaredMethod(
                "saveTemporaryGameAsync", int.class, String.class, boolean.class);
            overwrite.setAccessible(true);
            @SuppressWarnings("unchecked")
            CompletableFuture<Boolean> completion =
                (CompletableFuture<Boolean>) overwrite.invoke(frame, 1, "replacement", false);
            save.set(completion);
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        }
      });
      held.awaitWritten();
      // Real SGF/manifest/preview writes finished; the old row still owns the previous path.
      assertTrue(Files.readString(savedFile(slot)).contains(";B[aa]"));
      assertEquals(metadata, config.saveBoardConfig.toString());
      assertFalse(save.get().isDone());
      SwingUtilities.invokeAndWait(() -> {
        click(entry, SavedPosition.BRANCH, slot);
        assertSame(current, Lizzie.board.getHistory(), "pending overwrite must not open a mixed record");
        assertSame(selected, current.getCurrentHistoryNode());
        assertEquals(0, frame.listCloses);
        assertTrue(listContainer.isVisible());
      });
      held.release();
    }
    assertTrue(save.get().get(5, TimeUnit.SECONDS));
    // The original click must resume after publication without another click.
    drainSavedOpen();
    SwingUtilities.invokeAndWait(() -> {
      BoardHistoryList loaded = Lizzie.board.getHistory();
      assertNotSame(current, loaded);
      assertEquals(1, loaded.getStart().numberOfChildren(), "old moves must not create a new variation");
      assertEquals(2, loaded.getStart().next().orElseThrow().numberOfChildren());
      assertEquals(2, loaded.getMoveNumber());
      assertEquals("original selected", loaded.getData().comment);
      assertEquals(Stone.BLACK, rules.stoneAt(0, 0));
      assertEquals(Stone.WHITE, rules.stoneAt(1, 1));
      assertEquals(Stone.EMPTY, rules.stoneAt(3, 3));
      assertFalse(listContainer.isVisible());
    });
  }

  @Test
  void queuedSavedItemOpenSurvivesListRefreshAndOrdinaryAnalysis() throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Lizzie.setPrimaryEngine(null);
    BoardHistoryList current = Lizzie.board.getHistory();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        click(EntryPoint.BUTTON, SavedPosition.BRANCH, Slot.MANUAL);
        assertSame(current, Lizzie.board.getHistory());
        Lizzie.board.getData().winrate = 61;
        Lizzie.board.getData().setPlayouts(42);
        Lizzie.board.getData().setGeneratedComment(() -> "ordinary analysis update");
        frame.showTempGamePanel();
        assertTrue(listContainer.isVisible());
      });
      blocked.release();
    }
    drainSavedOpen();
    assertEquals("saved black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
    assertEquals(1, frame.listCloses);
    assertFalse(listContainer.isVisible());
  }

  @ParameterizedTest
  @EnumSource(EntryPoint.class)
  void savedItemReadLeavesTheEdtResponsiveUntilItsPositionCanBeRestored(EntryPoint entry)
      throws Exception {
    prepareSavedItem(entry, SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Lizzie.setPrimaryEngine(null);
    BoardHistoryList current = Lizzie.board.getHistory();
    BoardHistoryNode selected = current.getCurrentHistoryNode();
    try (var read = SgfReadTestSupport.block()) {
      SwingUtilities.invokeAndWait(() -> click(entry, SavedPosition.BRANCH, Slot.MANUAL));
      read.awaitStarted();
      SwingUtilities.invokeAndWait(() -> {
        assertSame(current, Lizzie.board.getHistory());
        assertSame(selected, current.getCurrentHistoryNode());
        assertEquals(0, frame.listCloses);
        assertTrue(listContainer.isVisible());
        assertTrue(config.playSound);
        assertFalse(Lizzie.board.isLoadingFile);
        // Neither ordinary engine updates nor rebuilding the same list retires its selection.
        current.getData().setPlayouts(42);
        current.getData().setGeneratedComment(() -> "analysis while reading");
        frame.showTempGamePanel();
      });
      read.release();
    }
    assertEquals("saved branch", Lizzie.board.getData().comment);
    assertEquals(2, Lizzie.board.getCurrentMovenumber());
    assertEquals(1, frame.listCloses);
    assertFalse(listContainer.isVisible());
  }

  static Stream<Arguments> pendingOpenRetirements() {
    return Stream.of("history", "comment", "cursor", "closed", "reopened", "frame", "config",
        "primary-invalidation", "secondary-invalidation")
        .flatMap(change -> Stream.of(false, true).map(reading -> Arguments.of(change, reading)));
  }

  @ParameterizedTest
  @MethodSource("pendingOpenRetirements")
  void queuedSavedItemOpenDoesNotReplaceNewerUserState(String change, boolean reading) throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Lizzie.setPrimaryEngine(null);
    BoardHistoryList replacement = SGFParser.parseSgf("(;SZ[5]C[newer game];B[ee])", true);
    Config replacementConfig = change.equals("config")
        ? ConfigTestHelper.createForTests(directory.resolve("replacement")) : null;
    frame.loadedPlayers = new CopyOnWriteArrayList<>();
    AtomicReference<BoardHistoryList> retainedHistory = new AtomicReference<>();
    AtomicReference<BoardHistoryNode> retainedPosition = new AtomicReference<>();
    AtomicReference<String> retainedComment = new AtomicReference<>();
    AtomicInteger closesAfterChange = new AtomicInteger();
    try {
      try (var blocked = reading ? null : SgfSaveTestSupport.blockWorker();
          var read = reading ? SgfReadTestSupport.block() : null) {
        SwingUtilities.invokeAndWait(() -> click(EntryPoint.BUTTON, SavedPosition.BRANCH, Slot.MANUAL));
        if (reading) read.awaitStarted();
        SwingUtilities.invokeAndWait(() -> {
          switch (change) {
            case "history" -> Lizzie.board.setHistory(replacement);
            case "comment" -> Lizzie.board.getData().setAuthoredComment("newer authored comment");
            case "cursor" -> Lizzie.board.getHistory().setHead(Lizzie.board.getHistory().getStart());
            case "closed" -> frame.hideTempGamePanel(true, true);
            case "reopened" -> {
              frame.hideTempGamePanel(true, true);
              frame.showTempGamePanel();
            }
            case "frame" -> Lizzie.frame = null;
            case "config" -> Lizzie.config = replacementConfig;
            case "primary-invalidation" -> Lizzie.board.getData().invalidatePrimaryAnalysis();
            case "secondary-invalidation" -> Lizzie.board.getData().invalidateSecondaryAnalysis();
            default -> throw new AssertionError(change);
          }
          retainedHistory.set(Lizzie.board.getHistory());
          retainedPosition.set(Lizzie.board.getHistory().getCurrentHistoryNode());
          retainedComment.set(Lizzie.board.getData().comment);
          closesAfterChange.set(frame.listCloses);
        });
      }
      drainSavedOpen();
      SwingUtilities.invokeAndWait(() -> {
        assertSame(retainedHistory.get(), Lizzie.board.getHistory());
        assertSame(retainedPosition.get(), Lizzie.board.getHistory().getCurrentHistoryNode());
        assertEquals(retainedComment.get(), Lizzie.board.getData().comment);
        assertEquals(closesAfterChange.get(), frame.listCloses);
        assertTrue(frame.loadedPlayers.isEmpty(), "a retired request must never parse its file");
        assertEquals(0, errorDialogs.get());
      });
    } finally {
      SwingUtilities.invokeAndWait(() -> {
        Lizzie.frame = frame;
        Lizzie.config = config;
      });
    }
  }

  @Test
  void latestSavedItemOpenWinsWhileWritesArePending() throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Files.writeString(savedFile(Slot.AUTO), SAVED_SGF.replace("saved black", "latest black"));
    Files.copy(directory.resolve("save/game1.bmp"), directory.resolve("save/autoGame1.bmp"));
    config.saveBoardConfig.put("save-auto-game-index1", 1);
    config.saveBoardConfig.put("save-auto-game-move-number1", 1);
    config.saveBoardConfig.put("save-auto-game-move-list1", "");
    Lizzie.setPrimaryEngine(null);
    frame.loadedPlayers = new CopyOnWriteArrayList<>();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        frame.showTempGamePanel();
        requestSavedOpen(false, 1);
        requestSavedOpen(true, 1);
      });
      blocked.release();
    }
    drainSavedOpen();
    assertEquals("latest black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
    assertEquals(1, Lizzie.board.getCurrentMovenumber());
    assertEquals(1, frame.listCloses);
    assertFalse(listContainer.isVisible());
    assertFalse(frame.loadedPlayers.contains("saved black"), "the superseded file must not be parsed");
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void savedAndOrdinaryOpensShareSelectionOwnership(boolean savedFirst, boolean reading)
      throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Path ordinary = Files.writeString(directory.resolve("ordinary.sgf"),
        SAVED_SGF.replace("saved black", "ordinary black"));
    Lizzie.setPrimaryEngine(null);
    frame.loadedPlayers = new CopyOnWriteArrayList<>();
    AtomicReference<CompletableFuture<Boolean>> normal = new AtomicReference<>();
    Runnable saved = () -> requestSavedOpen(false, 1);
    Runnable external = () -> normal.set(frame.openFileAsync(ordinary.toFile(), true, false));
    try (var blocked = reading ? null : SgfSaveTestSupport.blockWorker();
        var read = reading ? SgfReadTestSupport.block() : null) {
      SwingUtilities.invokeAndWait(savedFirst ? saved : external);
      if (reading) read.awaitStarted();
      SwingUtilities.invokeAndWait(savedFirst ? external : saved);
    }
    drainSavedOpen();
    assertEquals(savedFirst, normal.get().get(5, TimeUnit.SECONDS));
    assertEquals(List.of(savedFirst ? "ordinary black" : "saved black"), frame.loadedPlayers);
    assertEquals(savedFirst ? 0 : 1, frame.listCloses);
    assertEquals(savedFirst, listContainer.isVisible());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void saveCompletionCannotReplaceANewerOpenWaitingForQuickAnalysisRestore(boolean newerSaved)
      throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Path latest = Files.writeString(newerSaved ? savedFile(Slot.AUTO) : directory.resolve("latest.sgf"),
        SAVED_SGF.replace("saved black", "latest black"));
    config.saveBoardConfig.put("save-auto-game-index1", 1);
    config.saveBoardConfig.put("save-auto-game-move-number1", 1);
    config.saveBoardConfig.put("save-auto-game-move-list1", "");
    Lizzie.setPrimaryEngine(null);
    frame.loadedPlayers = new CopyOnWriteArrayList<>();
    AtomicReference<CompletableFuture<Boolean>> normal = new AtomicReference<>();
    AtomicReference<Object> accepted = new AtomicReference<>();
    try {
      try (var blocked = SgfSaveTestSupport.blockWorker()) {
        SwingUtilities.invokeAndWait(() -> {
          requestSavedOpen(false, 1);
          // Foreground cleanup can become necessary after the earlier save barrier began.
          // Hold that phase; use the real admission, supersession, save and read paths.
          setFrameField("analysisControlCleanupInProgress", true);
          if (newerSaved) requestSavedOpen(true, 1);
          else normal.set(frame.openFileAsync(latest.toFile(), true, false));
          try {
            accepted.set(getFrameField("pendingKifuOpen"));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
          assertNotNull(accepted.get());
          assertTrue(frame.loadedPlayers.isEmpty());
        });
        blocked.release();
      }
      drainSavedOpen();
      SwingUtilities.invokeAndWait(() -> {
        try {
          assertSame(accepted.get(), getFrameField("pendingKifuOpen"),
              "an older save completion must not take the newer selection's restore continuation");
          if (!newerSaved) assertFalse(normal.get().isDone(), "the accepted open is still waiting");
          setFrameField("analysisControlCleanupInProgress", false);
          Method restored = LizzieFrame.class.getDeclaredMethod("finishDeferredKifuOpenAfterQuickAnalysisRestore");
          restored.setAccessible(true);
          assertEquals(true, restored.invoke(frame));
        } catch (ReflectiveOperationException failure) {
          throw new AssertionError(failure);
        }
      });
      drainSavedOpen();
      if (!newerSaved) assertTrue(normal.get().get(5, TimeUnit.SECONDS));
      assertEquals(List.of("latest black"), frame.loadedPlayers);
      assertEquals("latest black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
      assertEquals(newerSaved ? 1 : 0, frame.listCloses);
    } finally {
      SwingUtilities.invokeAndWait(() -> {
        setFrameField("analysisControlCleanupInProgress", false);
        setFrameField("kifuOpenWaitingForQuickAnalysisRestore", false);
        setFrameField("pendingKifuOpen", null);
      });
    }
  }

  @Test
  void newerSavedSelectionSurvivesThePreviousLoadsFinalization() throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Files.writeString(savedFile(Slot.AUTO), SAVED_SGF.replace("saved black", "latest black"));
    config.saveBoardConfig.put("save-auto-game-index1", 1);
    config.saveBoardConfig.put("save-auto-game-move-number1", 1);
    config.saveBoardConfig.put("save-auto-game-move-list1", "");
    Lizzie.setPrimaryEngine(null);
    frame.duringParse = () -> SwingUtilities.invokeLater(() -> requestSavedOpen(true, 1));
    SwingUtilities.invokeAndWait(() -> requestSavedOpen(false, 1));
    drainSavedOpen();
    assertEquals("latest black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
    assertEquals(1, Lizzie.board.getCurrentMovenumber());
    assertEquals(1, frame.listCloses, "the earlier completion must leave the new selection's list open");
    assertFalse(listContainer.isVisible());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void savedSelectionWaitsForPreviousFinalizationAndSavePublication(boolean saveBeforeSelection)
      throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig);
    config.loadSgfLast = true;
    Path ordinary = Files.writeString(directory.resolve("ordinary.sgf"),
        ORIGINAL_SGF.replace("original black", "ordinary black"));
    Lizzie.setPrimaryEngine(null);
    AtomicReference<CompletableFuture<Boolean>> overwrite = new AtomicReference<>();
    Runnable save = () -> {
      try {
        Method action = LizzieFrame.class.getDeclaredMethod(
            "saveTemporaryGameAsync", int.class, String.class, boolean.class);
        action.setAccessible(true);
        @SuppressWarnings("unchecked")
        CompletableFuture<Boolean> completion =
            (CompletableFuture<Boolean>) action.invoke(frame, 1, "replacement", false);
        overwrite.set(completion);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    };
    try (var held = SgfSaveTestSupport.holdNextPublication()) {
      frame.duringParse = () -> SwingUtilities.invokeLater(() -> {
        assertEquals(0, Lizzie.board.getCurrentMovenumber(), "the previous navigation is still pending");
        if (saveBeforeSelection) save.run();
        requestSavedOpen(false, 1);
        if (!saveBeforeSelection) save.run();
      });
      AtomicReference<CompletableFuture<Boolean>> opened = new AtomicReference<>();
      SwingUtilities.invokeAndWait(() ->
          opened.set(frame.openFileAsync(ordinary.toFile(), true, false)));
      assertTrue(opened.get().get(5, TimeUnit.SECONDS));
      held.awaitWritten();
      SwingUtilities.invokeAndWait(() -> {
        assertEquals(3, Lizzie.board.getCurrentMovenumber(), "load-last navigation must settle first");
        assertTrue(listContainer.isVisible());
        assertEquals(0, frame.listCloses);
      });
      held.release();
    }
    assertTrue(overwrite.get().get(5, TimeUnit.SECONDS));
    drainSavedOpen();
    assertEquals("ordinary black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
    assertEquals(0, Lizzie.board.getCurrentMovenumber(), "restore the cursor published with the SGF");
    assertEquals(1, Lizzie.board.getHistory().getStart().numberOfChildren(), "no obsolete saved path");
    assertEquals(1, frame.listCloses);
    assertFalse(listContainer.isVisible());
  }

  @ParameterizedTest
  @ValueSource(strings = {"overwrite", "unpublished", "metadata-failure", "delete"})
  void savedItemChangesDuringReadCannotMixFileAndCursor(String change) throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig);
    JSONObject published = config.saveBoardConfig;
    Lizzie.setPrimaryEngine(null);
    BoardHistoryList current = Lizzie.board.getHistory();
    BoardHistoryNode selected = current.getCurrentHistoryNode();
    if (change.equals("metadata-failure")) {
      Path blocked = Files.createDirectory(directory.resolve("blocked-metadata"));
      Files.writeString(blocked.resolve("keep"), "keep");
      Field filename = Config.class.getDeclaredField("saveBoardFilename");
      filename.setAccessible(true);
      filename.set(config, blocked.toString());
    }
    AtomicReference<CompletableFuture<Boolean>> mutation = new AtomicReference<>();
    try (var read = SgfReadTestSupport.block();
        var held = change.equals("unpublished") ? SgfSaveTestSupport.holdNextPublication() : null) {
      SwingUtilities.invokeAndWait(() -> requestSavedOpen(false, 1));
      read.awaitStarted();
      SwingUtilities.invokeAndWait(() -> {
        try {
          Method action = change.equals("delete")
              ? LizzieFrame.class.getDeclaredMethod("deleteTempGameAsync", int.class)
              : LizzieFrame.class.getDeclaredMethod(
                  "saveTemporaryGameAsync", int.class, String.class, boolean.class);
          action.setAccessible(true);
          @SuppressWarnings("unchecked")
          CompletableFuture<Boolean> completion = (CompletableFuture<Boolean>) (change.equals("delete")
              ? action.invoke(frame, 1) : action.invoke(frame, 1, "replacement", false));
          mutation.set(completion);
        } catch (ReflectiveOperationException failure) {
          throw new AssertionError(failure);
        }
      });
      if (held != null) held.awaitWritten();
      else mutation.get().handle((value, failure) -> null).get(5, TimeUnit.SECONDS);
      if (change.equals("delete")) assertFalse(Files.exists(savedFile(Slot.MANUAL)));
      else assertTrue(Files.readString(savedFile(Slot.MANUAL)).contains(";B[aa]"));
      if (change.equals("metadata-failure")) {
        assertTrue(mutation.get().isCompletedExceptionally());
        assertSame(published, config.saveBoardConfig, "failed publication leaves the old cursor");
      }
      read.release();
      SgfReadTestSupport.awaitPending();
      SwingUtilities.invokeAndWait(() -> {
        assertSame(current, Lizzie.board.getHistory());
        assertSame(selected, current.getCurrentHistoryNode());
        assertTrue(listContainer.isVisible());
        assertEquals(0, frame.listCloses);
        assertEquals(0, errorDialogs.get(), "a retired missing-file read must stay silent");
      });
    }
    if (change.equals("overwrite") || change.equals("unpublished")) {
      assertTrue(mutation.get().get(5, TimeUnit.SECONDS));
      SwingUtilities.invokeAndWait(() -> requestSavedOpen(false, 1));
      drainSavedOpen();
      assertNotSame(current, Lizzie.board.getHistory());
      assertEquals("original selected", Lizzie.board.getData().comment);
      assertEquals(1, Lizzie.board.getHistory().getStart().numberOfChildren());
      assertEquals(1, frame.listCloses);
    }
  }

  @Test
  void queuedSavedItemOpenAlsoWaitsForWritesAcceptedAfterItsFirstBarrier() throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Lizzie.setPrimaryEngine(null);
    AtomicReference<CompletableFuture<Path>> laterSave = new AtomicReference<>();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        click(EntryPoint.BUTTON, SavedPosition.BRANCH, Slot.MANUAL);
        laterSave.set(SgfSaveCoordinator.saveCaptured(
            savedFile(Slot.MANUAL), SAVED_SGF.replace("saved black", "latest disk black"),
            () -> true, ignored -> {}, failure -> {}));
      });
      blocked.release();
    }
    laterSave.get().get(5, TimeUnit.SECONDS);
    drainSavedOpen();
    assertEquals("latest disk black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
    assertEquals(1, frame.listCloses);
    assertFalse(listContainer.isVisible());
  }

  @Test
  void failedPendingWriteKeepsCurrentGameAndAllowsANewOpenRequest() throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    Lizzie.setPrimaryEngine(null);
    BoardHistoryList current = Lizzie.board.getHistory();
    Path invalidTarget = Files.createDirectory(directory.resolve("not-a-file.sgf"));
    Files.writeString(invalidTarget.resolve("keep"), "preserve");
    AtomicReference<CompletableFuture<Path>> failedSave = new AtomicReference<>();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        failedSave.set(SgfSaveCoordinator.saveCaptured(
            invalidTarget, SAVED_SGF, () -> true, ignored -> {}, failure -> {}));
        click(EntryPoint.BUTTON, SavedPosition.BRANCH, Slot.MANUAL);
      });
      blocked.release();
    }
    drainSavedOpen();
    assertTrue(failedSave.get().isCompletedExceptionally());
    SwingUtilities.invokeAndWait(() -> {
      assertSame(current, Lizzie.board.getHistory());
      assertTrue(listContainer.isVisible());
      assertEquals(0, frame.listCloses);
      assertNotNull(frame.reportedSaveFailure, "the deferred open must report the save failure");
      click(EntryPoint.BUTTON, SavedPosition.BRANCH, Slot.MANUAL);
    });
    drainSavedOpen();
    assertEquals("saved black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
    assertEquals(1, frame.listCloses);
    assertEquals("preserve", Files.readString(invalidTarget.resolve("keep")));
  }

  private void drainSavedOpen() throws Exception {
    SgfSaveTestSupport.awaitPending();
    SgfReadTestSupport.awaitPending();
  }

  private void requestSavedOpen(boolean automatic, int index) {
    assertTrue(SwingUtilities.isEventDispatchThread());
    try {
      Method open = LizzieFrame.class.getDeclaredMethod(
          "openSavedGame", boolean.class, int.class, boolean.class, boolean.class);
      open.setAccessible(true);
      open.invoke(frame, automatic, index, true, true);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  @Test
  void queuedSavedItemCompletionCannotChangeAReplacementGame() throws Exception {
    prepareSavedItem(SavedPosition.BRANCH, Slot.MANUAL);
    Files.writeString(savedFile(Slot.MANUAL), SAVED_SGF);
    BoardHistoryList replacement = SGFParser.parseSgf("(;SZ[5]C[newer game];B[ee];W[de])", true);
    replacement.setHead(replacement.getEnd());
    BoardHistoryNode selected = replacement.getCurrentHistoryNode();
    Stone[] stones = replacement.getStones().clone();

    frame.duringParse = () -> SwingUtilities.invokeLater(() -> {
      assertEquals("saved black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack(),
          "the saved file must actually parse before its finalizer is superseded");
      Lizzie.board.setHistory(replacement);
      LizzieFrame.fileNameTitle = "newer.sgf";
    });
    SwingUtilities.invokeAndWait(() -> {
      click(EntryPoint.BUTTON, SavedPosition.BRANCH, Slot.MANUAL);
    });
    drainSavedOpen();

    assertAll(
        () -> assertSame(replacement, Lizzie.board.getHistory()),
        () -> assertSame(selected, replacement.getCurrentHistoryNode()),
        () -> assertArrayEquals(stones, replacement.getStones()),
        () -> assertEquals("newer.sgf", LizzieFrame.fileNameTitle),
        () -> assertEquals(0, frame.listCloses),
        () -> assertTrue(listContainer.isVisible()),
        () -> assertTrue((Boolean) getFrameField("canShowBigBoardImage")),
        () -> assertNull(getFrameField("kifuEngineSyncCoordinator")),
        () -> assertEquals(0, errorDialogs.get()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "not an SGF", "(;SZ[5]AB[aa:])"})
  void rejectedPreparedSyntaxDoesNotClearOrRereadTheCurrentGame(String input) throws Exception {
    Path rejected = Files.writeString(directory.resolve("rejected.sgf"), input);
    Path recordingFile = directory.resolve("rejected-open.jfr");
    BoardHistoryList history = Lizzie.board.getHistory();
    BoardHistoryNode selected = history.getCurrentHistoryNode();
    AtomicReference<String> originalTree = new AtomicReference<>();
    AtomicReference<CompletableFuture<Boolean>> opened = new AtomicReference<>();
    try (var recording = new Recording()) {
      recording.enable("kg.sgf.Phase").withoutThreshold();
      recording.start();
      SwingUtilities.invokeAndWait(() -> {
        originalTree.set(assertDoesNotThrow(() -> SGFParser.saveToString(false)));
        opened.set(frame.openFileAsync(rejected.toFile(), true, false)
            .whenComplete((loaded, failure) -> Lizzie.frame = null));
      });
      assertFalse(opened.get().get(10, TimeUnit.SECONDS));
      assertTrue(errorDialogAttempted.await(5, TimeUnit.SECONDS));
      recording.stop();
      recording.dump(recordingFile);
    }
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.frame = frame;
      assertSame(history, Lizzie.board.getHistory());
      assertSame(selected, history.getCurrentHistoryNode());
      assertEquals(originalTree.get(), assertDoesNotThrow(() -> SGFParser.saveToString(false)));
      assertEquals(originalFile, LizzieFrame.curFile);
      assertEquals(originalFile.getName(), LizzieFrame.fileNameTitle);
      assertTrue(config.playSound);
      assertFalse(Lizzie.board.isLoadingFile);
      assertEquals(1, frame.resumeScheduled.getCount());
    });
    var phases = RecordingFile.readAllEvents(recordingFile).stream()
        .filter(event -> event.getEventType().getName().equals("kg.sgf.Phase")).toList();
    var reads = phases.stream().filter(event -> event.getString("phase").equals("file-read")).toList();
    assertEquals(1, reads.size(), "rejected syntax must not fall back to a synchronous reread");
    assertEquals("lizzie-sgf-read", reads.get(0).getThread().getJavaName());
    assertFalse(phases.stream().anyMatch(event -> event.getString("phase").equals("board-clear")));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("failedExternalOpens")
  void rejectedExternalFileCannotBecomeOriginalSaveTarget(FileOpenEntry entry, String input)
      throws Exception {
    boolean gib = input.startsWith("gib-");
    Path rejected = directory.resolve(gib ? "rejected.gib" : "rejected.sgf");
    String rejectedContent = switch (input) {
      case "gib-short-ini" -> "INI\n";
      case "gib-invalid-coordinate" -> "STO 0 1 1 3 3\nSTO 0 2 2 x 4\n";
      case "gib-apply-failure" -> "\\[GAMEBLACKNAME=New black\\]\r\nSTO 0 1 1 3 3\n";
      default -> "not a game tree; preserve this file";
    };
    if (!input.equals("missing")) Files.writeString(rejected, rejectedContent);
    if (gib) installAcknowledgingEngine();
    frame.failPlayerUpdate = input.equals("gib-apply-failure");
    BoardHistoryList current = Lizzie.board.getHistory();
    BoardHistoryNode selected = current.getCurrentHistoryNode();
    AtomicReference<String> originalTree = new AtomicReference<>();
    AtomicReference<CompletableFuture<Void>> opened = new AtomicReference<>();
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.board.getData().comment = "unsaved current game";
      originalTree.set(assertDoesNotThrow(() -> SGFParser.saveToString(false)));
      opened.set(openExternalFile(entry, rejected.toFile()).thenRun(() -> Lizzie.frame = null));
    });
    opened.get().get(5, TimeUnit.SECONDS);
    assertTrue(errorDialogAttempted.await(5, TimeUnit.SECONDS), "the load failure must be reported");
    if (input.equals("gib-apply-failure")) {
      SwingUtilities.invokeAndWait(() -> Lizzie.frame = frame);
      awaitHistoryRestores();
      transport.awaitResponses();
    }
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.frame = frame;
      assertSame(current, Lizzie.board.getHistory(), "a failed open must keep the current game");
      assertSame(selected, current.getCurrentHistoryNode());
      assertEquals(originalTree.get(), assertDoesNotThrow(() -> SGFParser.saveToString(false)));
      assertEquals("6.5", LizzieFrame.menu.txtKomi.getText(),
          "a failed open must keep the editable komi consistent with the retained game");
      assertEquals(originalFile.getName(), LizzieFrame.fileNameTitle);
      assertEquals(originalPlayers, frame.playerTitle);
      try {
        assertEquals(originalResult, getFrameField("resultTitle"));
        assertNull(getFrameField("kifuEngineSyncCoordinator"));
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
      assertTrue(config.playSound);
      assertTrue(LizzieFrame.canGoAfterload);
      assertFalse(Lizzie.board.isLoadingFile);
      assertEquals(1, frame.resumeScheduled.getCount(), "failure must not schedule load success");
      if (gib) assertFalse(EngineManager.isEmpty);
      config.showReplaceFileHint = false;
      frame.saveOriFile();
    });
    SgfSaveCoordinator.pendingSaves().get(5, TimeUnit.SECONDS);

    assertAll(
        () -> assertEquals(originalFile, LizzieFrame.curFile),
        () -> assertTrue(Files.readString(originalFile.toPath()).contains("unsaved current game"),
            "save original must write the retained game to its original file"),
        () -> {
          if (!input.equals("missing")) assertEquals(rejectedContent, Files.readString(rejected));
          else assertFalse(Files.exists(rejected), "a rejected missing file must not be created");
        },
        () -> assertEquals(1, errorDialogs.get()));
    if (gib) {
      if (input.equals("gib-apply-failure")) {
        assertNotSame(current, frame.historyAtFailedPlayerUpdate);
        List<String> commands = transport.commands();
        int lastClear = commands.lastIndexOf("clear_board");
        assertTrue(lastClear >= 0, "the engine must reset before replaying the retained game");
        assertEquals(List.of("play B A5", "play W B4"),
            commands.subList(lastClear + 1, commands.size()).stream()
                .filter(command -> command.startsWith("play ")).toList());
        assertTrue(commands.contains("komi 6.5"), "restore must also retain the old komi");
      } else {
        assertTrue(transport.commands().isEmpty(), "invalid input must not reset or play on the engine");
      }
    }
  }

  @ParameterizedTest
  @EnumSource(FileOpenEntry.class)
  void successfulExternalFileBecomesOriginalSaveTarget(FileOpenEntry entry) throws Exception {
    File opened = directory.resolve("opened.sgf").toFile();
    Files.writeString(opened.toPath(), SAVED_SGF);
    AtomicReference<CompletableFuture<Void>> requested = new AtomicReference<>();
    SwingUtilities.invokeAndWait(() -> requested.set(openExternalFile(entry, opened)));
    requested.get().get(5, TimeUnit.SECONDS);
    SwingUtilities.invokeAndWait(() -> {
      assertEquals(opened, LizzieFrame.curFile);
      assertEquals("saved root", Lizzie.board.getHistory().getStart().getData().comment);
      Lizzie.board.getHistory().getStart().getData().comment = "edited opened game";
      config.showReplaceFileHint = false;
      frame.saveOriFile();
    });
    SgfSaveCoordinator.pendingSaves().get(5, TimeUnit.SECONDS);

    assertAll(
        () -> assertEquals(opened, LizzieFrame.curFile),
        () -> assertTrue(Files.readString(opened.toPath()).contains("edited opened game")),
        () -> assertEquals(ORIGINAL_SGF, Files.readString(originalFile.toPath())),
        () -> assertEquals(0, errorDialogs.get()));
  }

  /** The first engine gives the empty board its size before the file is opened. */
  @Test
  void theStartupFileOpensOnAnEmptyBoardThatAnEngineResizedMeanwhile() throws Exception {
    Path requested = directory.resolve("requested.sgf");
    Files.writeString(requested, SAVED_SGF);
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    CompletableFuture<Void> startup = new CompletableFuture<>();
    SwingUtilities.invokeAndWait(
        () -> {
          // The restore goes on in a later event, so the size changes before that.
          frame.restoreStartupGameAsync(new String[] {requested.toString()})
              .whenComplete((opened, failure) -> startup.complete(null));
          Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
        });
    startup.get(5, TimeUnit.SECONDS);
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals("saved root", Lizzie.board.getHistory().getStart().getData().comment);
    assertEquals(requested.toFile(), LizzieFrame.curFile);
  }

  @Test
  void explicitStartupFileStillWinsAfterRecoveringThePreviousSession() throws Exception {
    String previousExit = "(;SZ[5]C[OLD_EXIT];B[aa])";
    String previousPeriodic = "(;SZ[5]C[NEW_PERIODIC];B[aa];W[bb])";
    Path exitSlot = directory.resolve("save/autoGame1.sgf");
    Path periodicSlot = directory.resolve("save/autoGame2.sgf");
    Files.writeString(exitSlot, previousExit);
    Files.writeString(periodicSlot, previousPeriodic);
    config.autoResume = true;
    config.saveBoardConfig = new JSONObject()
        .put("save-auto-game-index1", 1)
        .put("save-auto-game-index2", -5)
        .put("save-auto-game-time1", "old time")
        .put("save-auto-game-time2", "new time")
        .put("save-auto-game-move-number1", 1)
        .put("save-auto-game-move-number2", 2)
        .put("save-auto-game-move-list1", "old cursor")
        .put("save-auto-game-move-list2", "new cursor");
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig).put("other", "keep");
    config.saveTempBoard();
    Path requested = directory.resolve("requested.sgf");
    Files.writeString(requested, SAVED_SGF);

    frame.restoreStartupGameAsync(new String[] {requested.toString()}).get(5, TimeUnit.SECONDS);
    SwingUtilities.invokeAndWait(() -> {});

    JSONObject persisted = new JSONObject(Files.readString(directory.resolve("save/save")));
    TempGameData recovered = frame.getTempGameList().get(0);
    assertAll(
        () -> assertEquals(requested.toFile(), LizzieFrame.curFile),
        () -> assertEquals("saved root", Lizzie.board.getHistory().getStart().getData().comment),
        () -> assertEquals("saved black", Lizzie.board.getHistory().getGameInfo().getPlayerBlack()),
        () -> assertEquals(SAVED_SGF, Files.readString(requested)),
        () -> assertEquals(previousPeriodic, Files.readString(exitSlot)),
        () -> assertEquals(previousPeriodic, Files.readString(periodicSlot),
            "the previous recovery source must stay intact"),
        () -> assertEquals("keep", persisted.getString("other")),
        () -> assertTrue(persisted.getJSONObject("save").similar(config.saveBoardConfig)),
        () -> assertEquals(1, config.saveBoardConfig.getInt("save-auto-game-index1")),
        () -> assertEquals(-1, config.saveBoardConfig.getInt("save-auto-game-index2")),
        () -> assertEquals(1, recovered.index),
        () -> assertEquals("new time", recovered.time),
        () -> assertEquals(2, recovered.curMoveNumer),
        () -> assertEquals("new cursor", recovered.moves),
        () -> assertEquals(0, errorDialogs.get()));
    try (var files = Files.walk(directory)) {
      assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
    }
  }

  @Test
  void newestStartupRequestWinsWhilePreviousSessionRecoveryIsPending() throws Exception {
    String recovery = "(;SZ[5]C[previous periodic];B[aa];W[bb])";
    Files.writeString(directory.resolve("save/autoGame1.sgf"), "(;SZ[5]C[previous exit])");
    Files.writeString(directory.resolve("save/autoGame2.sgf"), recovery);
    config.saveBoardConfig = new JSONObject()
        .put("save-auto-game-index1", 1)
        .put("save-auto-game-index2", -5);
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig);
    config.saveTempBoard();
    String metadata = Files.readString(directory.resolve("save/save"));
    String supersededSgf = "(;SZ[5]PB[superseded black]PW[superseded white]C[superseded game];B[ee])";
    Path superseded = Files.writeString(directory.resolve("superseded.sgf"), supersededSgf);
    Path requested = Files.writeString(directory.resolve("requested.sgf"), SAVED_SGF);
    frame.loadedPlayers = new CopyOnWriteArrayList<>();
    AtomicReference<CompletableFuture<Void>> oldRequest = new AtomicReference<>();
    AtomicReference<CompletableFuture<Void>> newRequest = new AtomicReference<>();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        oldRequest.set(frame.restoreStartupGameAsync(new String[] {superseded.toString()}));
        newRequest.set(frame.restoreStartupGameAsync(new String[] {requested.toString()}));
      });
      assertFalse(oldRequest.get().isDone());
      assertFalse(newRequest.get().isDone());
      assertEquals(originalFile, LizzieFrame.curFile);
      assertTrue(frame.loadedPlayers.isEmpty());
      assertEquals(metadata, Files.readString(directory.resolve("save/save")));
      blocked.release();
      newRequest.get().get(5, TimeUnit.SECONDS);
      assertThrows(CancellationException.class, () -> oldRequest.get().get(5, TimeUnit.SECONDS));
    }
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(requested.toFile(), LizzieFrame.curFile);
    assertEquals("saved root", Lizzie.board.getHistory().getStart().getData().comment);
    assertTrue(frame.loadedPlayers.contains("saved black"), "the winning file must run the actual parser");
    assertFalse(frame.loadedPlayers.contains("superseded black"), "the older request must never publish a game");
    assertEquals(supersededSgf, Files.readString(superseded));
    assertEquals(SAVED_SGF, Files.readString(requested));
    assertEquals(recovery, Files.readString(directory.resolve("save/autoGame1.sgf")));
    assertEquals(recovery, Files.readString(directory.resolve("save/autoGame2.sgf")));
    assertEquals(-1, config.saveBoardConfig.getInt("save-auto-game-index2"));
    assertEquals(0, errorDialogs.get());
  }

  @ParameterizedTest
  @EnumSource(FileOpenEntry.class)
  void queuedExternalFileCompletionCannotReplaceANewerSaveTarget(FileOpenEntry entry)
      throws Exception {
    File opened = directory.resolve("opened.sgf").toFile();
    Files.writeString(opened.toPath(), SAVED_SGF);
    File replacementFile = directory.resolve("replacement.sgf").toFile();
    BoardHistoryList replacement = SGFParser.parseSgf("(;SZ[5]C[newer game];B[ee])", true);
    AtomicReference<CompletableFuture<Void>> requested = new AtomicReference<>();
    SwingUtilities.invokeAndWait(() -> requested.set(openExternalFile(entry, opened).thenRun(() -> {
      assertTrue(SwingUtilities.isEventDispatchThread());
      assertEquals("saved root", Lizzie.board.getHistory().getStart().getData().comment,
          "the file must parse before its queued completion is superseded");
      Lizzie.board.setHistory(replacement);
      LizzieFrame.curFile = replacementFile;
    })));
    requested.get().get(5, TimeUnit.SECONDS);
    SwingUtilities.invokeAndWait(() -> {});

    assertAll(
        () -> assertSame(replacement, Lizzie.board.getHistory()),
        () -> assertSame(replacementFile, LizzieFrame.curFile),
        () -> assertEquals(SAVED_SGF, Files.readString(opened.toPath())),
        () -> assertEquals(0, errorDialogs.get()));
  }

  @Test
  void droppedFileCompletionCannotRenameTheDocumentAfterFrameReplacement() throws Exception {
    File opened = directory.resolve("opened.sgf").toFile();
    Files.writeString(opened.toPath(), SAVED_SGF);
    File replacementFile = directory.resolve("replacement-owner.sgf").toFile();
    AtomicReference<CompletableFuture<Void>> requested = new AtomicReference<>();
    SwingUtilities.invokeAndWait(() -> requested.set(
        openExternalFile(FileOpenEntry.DROP, opened).thenRun(() -> {
          assertEquals("saved root", Lizzie.board.getHistory().getStart().getData().comment);
          // Keep the loaded board, but give the window to a new owner before the queued callback.
          Lizzie.frame = RulesLayerTestHarness.allocate(SavedListFrame.class);
          LizzieFrame.curFile = replacementFile;
        })));
    requested.get().get(5, TimeUnit.SECONDS);
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(replacementFile, LizzieFrame.curFile);
    assertEquals(0, errorDialogs.get());
  }

  private CompletableFuture<Void> openExternalFile(FileOpenEntry entry, File file) {
    assertTrue(SwingUtilities.isEventDispatchThread());
    Lizzie.leelaz.isLoaded = true;
    if (entry == FileOpenEntry.STARTUP) {
      return frame.restoreStartupGameAsync(new String[] {file.getPath()});
    }
    Transferable files = new Transferable() {
      @Override public DataFlavor[] getTransferDataFlavors() {
        return new DataFlavor[] {DataFlavor.javaFileListFlavor};
      }
      @Override public boolean isDataFlavorSupported(DataFlavor flavor) {
        return DataFlavor.javaFileListFlavor.equals(flavor);
      }
      @Override public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
        if (!isDataFlavorSupported(flavor)) throw new UnsupportedFlavorException(flavor);
        return List.of(file);
      }
    };
    try {
      Method drop = LizzieFrame.class.getDeclaredMethod("importDroppedKifuFilesAsync", Transferable.class);
      drop.setAccessible(true);
      @SuppressWarnings("unchecked")
      CompletableFuture<Boolean> requested = (CompletableFuture<Boolean>) drop.invoke(frame, files);
      return requested.thenApply(loaded -> null);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private void installAcknowledgingEngine() throws Exception {
    installAcknowledgingEngine(command -> ExactSnapshotRestoreProtocolFixture.Response.success());
  }

  private void installAcknowledgingEngine(
      ExactSnapshotRestoreProtocolFixture.CommandBehavior behavior) throws Exception {
    Leelaz engine = new Leelaz("");
    engine.started = true;
    engine.isLoaded = true;
    engine.isKatago = true;
    engine.commandLists.addAll(List.of("stop", "kata-analyze", "loadsgf"));
    Field commandsKnown = Leelaz.class.getDeclaredField("endGetCommandList");
    commandsKnown.setAccessible(true);
    commandsKnown.setBoolean(engine, true);
    transport = ExactSnapshotRestoreProtocolFixture.installAsync(engine, command -> {
      if (command.startsWith("loadsgf ")) {
        synchronizedSnapshots.add(Files.readString(Path.of(command.substring("loadsgf ".length()))));
      }
      return behavior.onCommand(command);
    });
    Lizzie.setPrimaryEngine(engine);
    EngineManager.isEmpty = false;
  }

  private static void awaitHistoryRestores() throws Exception {
    Field field = Board.class.getDeclaredField("HISTORY_RESTORE_EXECUTOR");
    field.setAccessible(true);
    ExecutorService executor = (ExecutorService) field.get(null);
    executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
    SwingUtilities.invokeAndWait(() -> {});
  }

  private void prepareSavedItem(SavedPosition position, Slot slot) throws Exception {
    config.saveBoardConfig = new JSONObject()
        .put("save-auto-game-index1", slot.automatic ? 1 : -1)
        .put("save-auto-game-move-number1", position.moveNumber)
        .put("save-auto-game-move-list1", position.moves)
        .put("save-game-index", new JSONArray(slot.automatic ? List.of() : List.of(1)))
        .put("save-game-name", new JSONArray(List.of("saved game")))
        .put("save-game-time", new JSONArray(List.of("saved time")))
        .put("save-game-move-number", new JSONArray(List.of(position.moveNumber)))
        .put("save-game-move-list", new JSONArray(List.of(position.moves)));
    assertTrue(ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB),
        "bmp", directory.resolve("save/" + slot.filename + ".bmp").toFile()));
    SwingUtilities.invokeAndWait(frame::showTempGamePanel);
    assertTrue(listContainer.isVisible());
  }

  private void prepareSavedItem(EntryPoint entry, SavedPosition position, Slot slot) throws Exception {
    prepareSavedItem(position, slot);
    if (entry != EntryPoint.PREVIEW) return;
    SwingUtilities.invokeAndWait(() -> {
      try {
        config.loadASaveZoom = true;
        Method show = LizzieFrame.class.getDeclaredMethod("showBigBoardImage", boolean.class,
            int.class, JPanel.class, int.class, int.class, int.class, String.class,
            boolean.class, boolean.class);
        show.setAccessible(true);
        show.invoke(frame, slot.automatic, 1, list, 150, 150,
            position.moveNumber, position.moves, true, true);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    });
    SavedGamePreviewTestSupport.awaitPending(frame);
    SwingUtilities.invokeAndWait(() -> {
      try {
        preview = (JPopupMenu) getFrameField("bigBoardPanel");
        assertNotNull(preview);
        preview.setVisible(true);
        assertTrue(preview.isVisible());
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    });
  }

  private Path savedFile(Slot slot) {
    return directory.resolve("save/" + slot.filename + ".sgf");
  }

  private void click(EntryPoint entry, SavedPosition position, Slot slot) {
    assertTrue(SwingUtilities.isEventDispatchThread());
    if (entry == EntryPoint.BUTTON) {
      Arrays.stream(list.getComponents()).filter(JButton.class::isInstance).map(JButton.class::cast)
          .filter(button -> Lizzie.resourceBundle.getString("LizzieFrame.saveAndLoad.load")
              .equals(button.getText())).findFirst().orElseThrow().doClick(0);
      return;
    }
    JPanel target = list;
    int x = 150;
    int y = 150;
    if (entry == EntryPoint.PREVIEW) {
      MouseEvent click = new MouseEvent(preview, MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, false);
      for (MouseListener listener : preview.getMouseListeners()) listener.mouseClicked(click);
    } else {
      MouseEvent click = new MouseEvent(target, MouseEvent.MOUSE_CLICKED, 0, 0, x, y, 1, false);
      for (MouseListener listener : target.getMouseListeners()) listener.mouseClicked(click);
    }
  }

  private Object getFrameField(String name) throws ReflectiveOperationException {
    Field field = LizzieFrame.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(frame);
  }

  private void setFrameField(String name, Object value) {
    try {
      Field field = LizzieFrame.class.getDeclaredField(name);
      field.setAccessible(true);
      field.set(frame, value);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static JOptionPane findOptionPane(Container container) {
    if (container instanceof JOptionPane pane) return pane;
    for (Component child : container.getComponents()) {
      if (child instanceof Container parent) {
        JOptionPane pane = findOptionPane(parent);
        if (pane != null) return pane;
      }
    }
    return null;
  }

  static final class QuietSidebar extends SidebarPanel {
    private QuietSidebar() { super(null, null, null); }
    @Override public void setVisible(boolean visible) {}
  }

  static final class QuietMenu extends Menu {
    @Override public void toggleEngineMenuStatus(boolean pondering, boolean thinking) {}
    @Override public void toggleDoubleMenuGameStatus() {}
  }

  static final class SavedListFrame extends LizzieFrame {
    int listCloses;
    BoardHistoryNode nodeWhenListClosed;
    BoardHistoryNode nodeWhenResumeScheduled;
    CountDownLatch resumeScheduled;
    Runnable resumeAction;
    List<String> loadedPlayers;
    Runnable duringParse;
    boolean failPlayerUpdate;
    BoardHistoryList historyAtFailedPlayerUpdate;
    java.io.IOException reportedSaveFailure;

    @Override
    protected void savedGameEditFailed(java.io.IOException failure) {
      assertTrue(SwingUtilities.isEventDispatchThread());
      reportedSaveFailure = failure;
    }

    @Override
    public java.awt.Image saveMainBoardToImageOri() {
      return new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
    }

    @Override
    public void setPlayers(String white, String black) {
      super.setPlayers(white, black);
      if (failPlayerUpdate) {
        historyAtFailedPlayerUpdate = Lizzie.board.getHistory();
        throw new IllegalStateException("player update failed");
      }
      if (loadedPlayers != null) loadedPlayers.add(black);
      Runnable action = duringParse;
      duringParse = null;
      if (action != null) action.run();
    }

    @Override
    public void hideTempGamePanel(boolean showList, boolean showVariation) {
      assertTrue(SwingUtilities.isEventDispatchThread());
      listCloses++;
      nodeWhenListClosed = Lizzie.board.getHistory().getCurrentHistoryNode();
      super.hideTempGamePanel(showList, showVariation);
    }

    @Override
    public void scheduleResumeAnalysisAfterLoad(int delayMillis, Runnable action) {
      assertTrue(SwingUtilities.isEventDispatchThread());
      nodeWhenResumeScheduled = Lizzie.board.getHistory().getCurrentHistoryNode();
      resumeAction = action;
      resumeScheduled.countDown();
    }

    @Override public int getWidth() { return 1024; }
    @Override public int getHeight() { return 768; }
    @Override public Insets getInsets() { return new Insets(0, 0, 0, 0); }
    @Override public void setVisible(boolean visible) {}
    @Override public void refresh() {}
    @Override public void refresh(int mode) {}
    @Override public void updateTitle() {}
    @Override public void setCommentPaneContent() {}
    @Override public boolean resetMovelistFrameandAnalysisFrame() { return false; }
    @Override protected void scheduleMovelistRefreshAfterKifuLoad() {}
    @Override public void onMainEnginePonder() {}
    @Override public void tryToResetByoTime() {}
    @Override public void clearKataEstimate() {}
    @Override public void requestProblemListRefresh() {}
    @Override public void refreshProblemListSnapshot() {}
    @Override public void redrawBoardrendererBackground() {}
  }
}
