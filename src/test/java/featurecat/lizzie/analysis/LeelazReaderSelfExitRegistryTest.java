package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.Zobrist;
import featurecat.lizzie.util.Utils;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * A local engine that exits on its own is closed by the stdout reader, which claims the transport
 * close. That claim must also release the exact child from the local compute registry; a later
 * quit no longer owns the close and reports nothing.
 */
class LeelazReaderSelfExitRegistryTest {
  private static final long WAIT_SECONDS = 10;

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
  private Leelaz engine;
  private Process child;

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
      if (child != null) {
        child.destroyForcibly();
        child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS);
      }
      if (engine != null) engine.forceQuit();
    } finally {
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

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void readerCloseOfSelfExitedLocalEngineReleasesLocalComputeRegistration() throws Exception {
    // Settle dead entries left by earlier tests so they neither hide nor fake this release.
    int baseline = AnalysisResourceCoordinator.activeLocalComputeProcessCount();
    loadSavedEngine(selfExitFixtureCommand());

    engine.startEngine(0);
    child = (Process) field(Leelaz.class, engine, "process");
    assertTrue(child.isAlive(), "the fixture waits for its exit line");
    assertTrue(engine.isStarted());
    assertTrue(
        AnalysisResourceCoordinator.isLocalComputeProcessTrackedForTesting(child),
        "a started local engine must be registered as local compute");
    assertEquals(baseline + 1, AnalysisResourceCoordinatorTestAccess.rawLocalComputeProcessCount());

    // The engine ends by itself: the reader sees stdout EOF and claims the transport close.
    child.getOutputStream().write("fixture-exit\n".getBytes(StandardCharsets.UTF_8));
    child.getOutputStream().flush();
    assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), "the fixture must exit on request");
    await(() -> !engine.isStarted(), "the reader must retire the self-exited incarnation");

    // No registry query may prune here: the closing claimant itself must release the child.
    await(
        () -> !AnalysisResourceCoordinator.isLocalComputeProcessTrackedForTesting(child),
        "the reader's transport-close claim must release the exact exited child");
    assertEquals(baseline, AnalysisResourceCoordinatorTestAccess.rawLocalComputeProcessCount());

    // A later quit no longer owns the close and must leave the registry as it is.
    engine.forceQuit();
    assertFalse(AnalysisResourceCoordinator.isLocalComputeProcessTrackedForTesting(child));
    assertEquals(baseline, AnalysisResourceCoordinatorTestAccess.rawLocalComputeProcessCount());
  }

  private void loadSavedEngine(String command) throws Exception {
    EngineData settings = new EngineData();
    settings.name = "Self-exiting registry engine";
    settings.commands = command;
    settings.width = settings.height = 19;
    Utils.saveEngineSettings(new ArrayList<>(List.of(settings)));
    EngineManager manager =
        new EngineManager(
            Lizzie.config, -1, false, Utils.normalizeEngineSettings(), QuietEngine::new);
    Lizzie.setEngineManager(manager);
    engine = manager.engineList.get(0);
    assertEquals(command, engine.engineCommand());
    Lizzie.setPrimaryEngine(engine);
    EngineManager.currentEngineNo = 0;
    EngineManager.isEmpty = false;
  }

  private String selfExitFixtureCommand() throws IOException {
    Path launcher = tempDir.resolve("self-exit-engine");
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String classes = Path.of("target", "test-classes").toAbsolutePath().toString();
    Files.writeString(
        launcher,
        "#!/bin/sh\nexec "
            + shellQuote(java)
            + " -cp "
            + shellQuote(classes)
            + " "
            + shellQuote(SelfExitEngine.class.getName())
            + "\n");
    assertTrue(launcher.toFile().setExecutable(true));
    return "\"" + launcher + "\"";
  }

  private static String shellQuote(String text) {
    return "'" + text.replace("'", "'\\''") + "'";
  }

  private static void await(BooleanSupplier condition, String message) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
    assertTrue(condition.getAsBoolean(), message);
  }

  private static Object field(Class<?> type, Object target, String name) throws Exception {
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

  private static final class QuietEngine extends Leelaz {
    QuietEngine(String command) throws IOException {
      super(command);
    }

    @Override
    void tryToDignosticForTerminalReader(
        String message, boolean primaryEngine, long primaryGeneration, Object incarnation) {
      // The unexpected-exit dialog is not what this test observes.
    }
  }

  private static final class QuietConsole extends GtpConsolePane {
    private QuietConsole() {
      super(null);
    }

    @Override
    public void addLine(String line) {}

    @Override
    public void addErrorLine(String line) {}
  }

  private static final class QuietFrame extends LizzieFrame {
    @Override
    public void refresh() {}

    @Override
    public void reSetLoc() {}

    @Override
    public void resetTitle() {}

    @Override
    public void addInput(boolean add) {}

    @Override
    public boolean resetMovelistFrameandAnalysisFrame() {
      return false;
    }
  }

  /** A local engine child that stays alive until the test asks it to exit on its own. */
  public static final class SelfExitEngine {
    public static void main(String[] args) throws IOException {
      BufferedReader input =
          new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
      for (String line; (line = input.readLine()) != null; ) {
        if (line.contains("fixture-exit")) return;
      }
    }
  }
}
