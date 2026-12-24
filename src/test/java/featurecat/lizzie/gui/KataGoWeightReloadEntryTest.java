package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.EngineManager.EngineSwitchUiSnapshot;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.gui.KataGoAutoSetupDialog.AppliedEngineWaitState;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupResult;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupSnapshot;
import featurecat.lizzie.util.Utils;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The list can be edited at any time between the save of a weight and the report of its use. */
class KataGoWeightReloadEntryTest {
  @TempDir Path root;
  private final Config previousConfig = Lizzie.config;
  private final Board previousBoard = Lizzie.board;
  private final Leelaz previousPrimary = Lizzie.leelaz;
  private final EngineManager previousManager = Lizzie.engineManager;
  private final LizzieFrame previousFrame = Lizzie.frame;
  private final int previousIndex = EngineManager.currentEngineNo;
  private final boolean previousEmpty = EngineManager.isEmpty;
  private RecordingManager manager;
  private SetupResult weightOfB;

  /** The weight was saved in B, entry 1 of the running list [A, B, C]. */
  @BeforeEach
  void saveTheWeight() throws Exception {
    Lizzie.config = ConfigTestHelper.createForTests(root);
    Lizzie.board = null;
    Lizzie.frame = null;
    Lizzie.leelaz = null;
    EngineManager.currentEngineNo = -1;
    EngineManager.isEmpty = true;
    save("A", "B", "C");
    manager = new RecordingManager();
    Lizzie.setEngineManager(manager);
    manager.refreshEngineCatalog();
    var constructor =
        SetupResult.class.getDeclaredConstructor(
            SetupSnapshot.class, EngineData.class, int.class, String.class, boolean.class);
    constructor.setAccessible(true);
    weightOfB = constructor.newInstance(null, Utils.getEngineData().get(1), 1, "B", false);
  }

  @AfterEach
  void restore() throws Exception {
    SwingUtilities.invokeAndWait(() -> {});
    Lizzie.setEngineManager(previousManager);
    Lizzie.config = previousConfig;
    Lizzie.board = previousBoard;
    Lizzie.leelaz = previousPrimary;
    Lizzie.frame = previousFrame;
    EngineManager.currentEngineNo = previousIndex;
    EngineManager.isEmpty = previousEmpty;
  }

  @Test
  void aReorderBeforeTheSwitchStillSwitchesToTheEntryWithTheWeight() throws Exception {
    save("A", "C", "B");

    dialog().reloadRunningEngine(weightOfB, manager);

    assertEquals(List.of("B"), manager.targets);
  }

  @Test
  void aRemovalBeforeTheSwitchStartsNoOtherEntry() throws Exception {
    save("A", "C");

    var outcome = dialog().reloadRunningEngine(weightOfB, manager);

    assertEquals(List.of(), manager.targets);
    assertFalse(outcome.warning.isBlank(), "the weight was not applied");
  }

  @Test
  void aReorderAfterTheSwitchLeavesTheWeightApplied() throws Exception {
    long token = switchToB();

    save("B", "A", "C");
    manager.refreshEngineCatalog();

    assertEquals(AppliedEngineWaitState.ACTIVE, waitState(token));
  }

  @Test
  void anEntryThatTakesOverLeavesNoWeightApplied() throws Exception {
    long token = switchToB();

    save("A");
    manager.refreshEngineCatalog();

    assertEquals(List.of("A"), manager.targets);
    assertNotEquals(token, manager.engineSwitchUiSnapshot(true).token());
    assertEquals(AppliedEngineWaitState.SUPERSEDED, waitState(token));
  }

  /** No entry is left to take over, so no later switch replaces the finished one. */
  @Test
  void aRemovalAfterTheSwitchLeavesNoWeightApplied() throws Exception {
    long token = switchToB();

    save();
    manager.refreshEngineCatalog();

    assertEquals(0, manager.engineList.size());
    assertEquals(token, manager.engineSwitchUiSnapshot(true).token());
    assertEquals(AppliedEngineWaitState.SUPERSEDED, waitState(token));
  }

  @Test
  void anEngineThatEndedAfterTheSwitchLeavesNoWeightApplied() throws Exception {
    long token = switchToB();

    Lizzie.leelaz.started = false;

    assertEquals(AppliedEngineWaitState.SUPERSEDED, waitState(token));
  }

  /** The window also applies engine programs, so the request is all that the entry starts. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "katago gtp -model W2.bin.gz -config gtp.cfg",
        "katago-cuda gtp -model B.bin.gz -config gtp.cfg"
      })
  void anEditOfWhatTheEntryStartsIsNotTheWeightApplied(String edited) throws Exception {
    editB("command", edited);

    var outcome = dialog().reloadRunningEngine(weightOfB, manager);

    assertEquals(List.of(), manager.targets, "nobody asked this window for the edited engine");
    assertFalse(outcome.warning.isBlank(), "the weight was not applied");

    long token = runB();
    assertEquals(edited, Lizzie.leelaz.getEngineCommand());
    assertEquals(AppliedEngineWaitState.SUPERSEDED, waitState(token));
  }

  /** The running list still has the old model, and nothing tells yet that it will be replaced. */
  @Test
  void anEditSavedJustBeforeTheSwitchStartsNoOldModel() throws Exception {
    beforeTheSwitch(() -> editB("command", "katago gtp -model W2.bin.gz -config gtp.cfg"));

    var outcome = dialog().reloadRunningEngine(weightOfB, manager);

    assertEquals(List.of(), manager.targets);
    assertFalse(outcome.warning.isBlank(), "the weight was not applied");
  }

  @Test
  void aReorderInstalledJustBeforeTheSwitchStillSwitchesToTheEntry() throws Exception {
    beforeTheSwitch(
        () -> {
          save("B", "A", "C");
          refresh();
        });

    dialog().reloadRunningEngine(weightOfB, manager);

    assertEquals(List.of("B"), manager.targets);
  }

  /** A list installed during a switch fails it, after the engine before it was stopped. */
  @Test
  void aReorderStillToBeInstalledStartsNoEntry() throws Exception {
    manager.reading = new CountDownLatch(1);
    manager.read = new CountDownLatch(1);
    KataGoAutoSetupDialog dialog = dialog();
    var reload = new FutureTask<>(() -> dialog.reloadRunningEngine(weightOfB, manager));
    new Thread(reload, "weight-reload").start();
    assertTrue(manager.reading.await(5, TimeUnit.SECONDS));

    // The event thread stays busy, so its own update is still to come when the switch is asked for.
    SwingUtilities.invokeAndWait(
        () -> {
          // Publish a real new generation while the weight worker still holds its older read.
          Lizzie.config.uiConfig = new JSONObject();
          Lizzie.config.config = new JSONObject()
              .put("ui", Lizzie.config.uiConfig).put("leelaz", Lizzie.config.leelazConfig);
          ArrayList<EngineData> reordered = Utils.getEngineData();
          java.util.Collections.swap(reordered, 0, 1);
          Utils.saveEngineSettings(reordered);
          refresh();
          manager.read.countDown();
          try {
            reload.get(5, TimeUnit.SECONDS);
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        });

    assertEquals(List.of(), manager.targets);
    assertFalse(reload.get().warning.isBlank(), "the weight was not applied");
  }

  /** The event thread's update no longer waits, but has not installed what it has read. */
  @Test
  void aReorderBeingInstalledStartsNoEntry() throws Exception {
    beforeTheSwitch(
        () -> {
          save("B", "A", "C");
          manager.read = new CountDownLatch(1);
          manager.reading = new CountDownLatch(1);
          SwingUtilities.invokeLater(this::refresh);
          try {
            assertTrue(manager.reading.await(5, TimeUnit.SECONDS));
          } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
          }
        });
    try {
      var outcome = dialog().reloadRunningEngine(weightOfB, manager);

      assertEquals(List.of(), manager.targets);
      assertFalse(outcome.warning.isBlank(), "the weight was not applied");
    } finally {
      manager.read.countDown();
    }
    SwingUtilities.invokeAndWait(() -> {});
    dialog().reloadRunningEngine(weightOfB, manager);
    assertEquals(List.of("B"), manager.targets, "the retry finds the reordered entry");
  }

  /** The rebuild would end the engine that the switch starts. */
  @Test
  void aRebuildThatWaitsForThePrimaryStartsNoEntry() throws Exception {
    Leelaz primary = manager.engineList.get(0);
    Lizzie.leelaz = primary;
    EngineManager.currentEngineNo = 0;
    EngineManager.isEmpty = false;
    try (Leelaz.EngineModeReservation mode = primary.beginEngineModeReservation()) {
      assertNotNull(mode);
      save("B", "C");

      var outcome = dialog().reloadRunningEngine(weightOfB, manager);

      assertEquals(List.of(), manager.targets);
      assertFalse(outcome.warning.isBlank(), "the weight was not applied");
    }
  }

  /** Runs {@code edit} as the switch is submitted, after the reload has refreshed the list. */
  private static void beforeTheSwitch(Runnable edit) throws Exception {
    EditedBoard board = allocate(EditedBoard.class);
    board.edit = edit;
    Lizzie.board = board;
  }

  private void refresh() {
    try {
      manager.refreshEngineCatalog();
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  @Test
  void aRenameLeavesTheWeightApplied() throws Exception {
    editB("name", "Renamed");
    manager.refreshEngineCatalog();

    assertEquals(AppliedEngineWaitState.ACTIVE, waitState(runB()));
  }

  /** The rebuild without B waits for whoever keeps the engine; until then B is listed and runs. */
  @Test
  void aRemovalThatWaitsForTheEngineLeavesNoWeightApplied() throws Exception {
    long token = switchToB();
    Leelaz engine = Lizzie.leelaz;
    try (Leelaz.EngineModeReservation mode = engine.beginEngineModeReservation()) {
      assertNotNull(mode);
      save("A", "C");
      manager.refreshEngineCatalog();

      assertSame(engine, manager.engineList.get(1));
      assertTrue(manager.isSnapshotActiveEngineAvailable(manager.engineSwitchUiSnapshot(true)));
      assertEquals(AppliedEngineWaitState.SUPERSEDED, waitState(token));
      assertNotNull(
          dialog().reloadRunningEngine(weightOfB, manager).warning,
          "the engine in use needs no switch, but no longer has the weight's entry");

      save("A", "B", "C");
      manager.refreshEngineCatalog();
      assertEquals(AppliedEngineWaitState.ACTIVE, waitState(token));
    }
  }

  /** The event thread does not wait for the update of another thread, so its own comes later. */
  @Test
  void aRemovalThatWaitsForAnotherUpdateLeavesNoWeightApplied() throws Exception {
    long token = switchToB();
    manager.reading = new CountDownLatch(1);
    manager.read = new CountDownLatch(1);
    FutureTask<Void> earlier =
        new FutureTask<>(
            () -> {
              manager.refreshEngineCatalog();
              return null;
            });
    new Thread(earlier, "earlier-catalog-update").start();
    try {
      assertTrue(manager.reading.await(5, TimeUnit.SECONDS));

      saveAndRefreshOnTheEventThread("C", "B", "A");
      assertEquals(AppliedEngineWaitState.ACTIVE, waitState(token));

      saveAndRefreshOnTheEventThread("A", "C");
      assertEquals(AppliedEngineWaitState.SUPERSEDED, waitState(token));
    } finally {
      manager.read.countDown();
      earlier.get(5, TimeUnit.SECONDS);
    }
  }

  private void saveAndRefreshOnTheEventThread(String... names) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          save(names);
          refresh();
        });
  }

  private long switchToB() throws Exception {
    long token = runB();
    assertEquals(AppliedEngineWaitState.ACTIVE, waitState(token));
    return token;
  }

  /** B is running, selected and reported as such; the setup window has not looked yet. */
  private long runB() throws Exception {
    Leelaz engine = manager.engineList.get(1);
    engine.started = true;
    engine.isLoaded = true;
    Lizzie.leelaz = engine;
    EngineManager.currentEngineNo = 1;
    EngineManager.isEmpty = false;
    Field field = EngineManager.class.getDeclaredField("engineSwitchUiTracker");
    field.setAccessible(true);
    Object tracker = field.get(manager);
    Method begin =
        tracker
            .getClass()
            .getDeclaredMethod(
                "begin", boolean.class, int.class, String.class, int.class, String.class);
    begin.setAccessible(true);
    long token = ((EngineSwitchUiSnapshot) begin.invoke(tracker, true, 0, "A", 1, "B")).token();
    Method succeed =
        tracker
            .getClass()
            .getDeclaredMethod(
                "succeed", long.class, boolean.class, int.class, String.class, Leelaz.class);
    succeed.setAccessible(true);
    succeed.invoke(tracker, token, true, 1, "B", engine);
    return token;
  }

  private AppliedEngineWaitState waitState(long token) {
    return KataGoAutoSetupDialog.evaluateAppliedEngineWait(
        manager, manager.engineSwitchUiSnapshot(true), token, weightOfB.entry);
  }

  /** The reload reads no component; a constructed dialog would need a display. */
  private static KataGoAutoSetupDialog dialog() throws Exception {
    return allocate(KataGoAutoSetupDialog.class);
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    unsafe.setAccessible(true);
    return (T) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(type);
  }

  private static void save(String... names) {
    JSONArray saved = new JSONArray();
    for (String name : names) {
      String command = "katago gtp -model " + name + ".bin.gz -config gtp.cfg";
      saved.put(new JSONObject().put("id", name).put("name", name).put("command", command));
    }
    Lizzie.config.leelazConfig = new JSONObject().put("engine-settings-list", saved);
  }

  private static void editB(String key, String value) {
    Lizzie.config.leelazConfig.getJSONArray("engine-settings-list").getJSONObject(1).put(key, value);
  }

  /** A switch asks for setup mode first. */
  private static final class EditedBoard extends Board {
    private Runnable edit;

    @Override
    public boolean isSetupMode() {
      Runnable now = edit;
      edit = null;
      if (now != null) now.run();
      return false;
    }
  }

  /** Records what a switch was submitted for and starts nothing. */
  private static final class RecordingManager extends EngineManager {
    private final List<String> targets = new ArrayList<>();

    /** When set, an update tells here that it has read the saved list, and waits before using it. */
    private volatile CountDownLatch reading;

    private volatile CountDownLatch read;

    private RecordingManager() {
      super(new ArrayList<>());
    }

    @Override
    protected ArrayList<EngineData> loadEngineCatalogSnapshot() {
      ArrayList<EngineData> saved = super.loadEngineCatalogSnapshot();
      if (reading != null) {
        reading.countDown();
        try {
          assertTrue(read.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
          throw new AssertionError(interrupted);
        }
      }
      return saved;
    }

    @Override
    protected void publishEngineSwitchUiState(EngineSwitchUiSnapshot snapshot) {
      if (snapshot == null || snapshot.phase() != EngineSwitchUiPhase.SWITCHING) return;
      targets.add(snapshot.targetName());
      throw new IllegalStateException("no engine is started in this test");
    }
  }
}
