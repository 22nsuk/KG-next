package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
            SetupSnapshot.class, String.class, int.class, String.class, boolean.class);
    constructor.setAccessible(true);
    weightOfB = constructor.newInstance(null, "B", 1, "B", false);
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

  /** Nothing takes the place of the last entry, so no later switch replaces the finished one. */
  @Test
  void aRemovalAfterTheSwitchLeavesNoWeightApplied() throws Exception {
    save("A", "B");
    manager.refreshEngineCatalog();
    long token = switchToB();

    save("A");
    manager.refreshEngineCatalog();

    assertEquals(1, manager.engineList.size());
    assertEquals(token, manager.engineSwitchUiSnapshot(true).token());
    assertEquals(AppliedEngineWaitState.SUPERSEDED, waitState(token));
  }

  @Test
  void anEngineThatEndedAfterTheSwitchLeavesNoWeightApplied() throws Exception {
    long token = switchToB();

    Lizzie.leelaz.started = false;

    assertEquals(AppliedEngineWaitState.SUPERSEDED, waitState(token));
  }

  /** B is running, selected and reported as such; the setup window has not looked yet. */
  private long switchToB() throws Exception {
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
    assertEquals(AppliedEngineWaitState.ACTIVE, waitState(token));
    return token;
  }

  private AppliedEngineWaitState waitState(long token) {
    return KataGoAutoSetupDialog.evaluateAppliedEngineWait(
        manager, manager.engineSwitchUiSnapshot(true), token, weightOfB.entryId);
  }

  private static KataGoAutoSetupDialog dialog() throws Exception {
    Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    unsafe.setAccessible(true);
    // The reload reads no component; a constructed dialog would need a display.
    return (KataGoAutoSetupDialog)
        ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(KataGoAutoSetupDialog.class);
  }

  private static void save(String... names) {
    JSONArray saved = new JSONArray();
    for (String name : names) {
      String command = "katago gtp -model " + name + ".bin.gz -config gtp.cfg";
      saved.put(new JSONObject().put("id", name).put("name", name).put("command", command));
    }
    Lizzie.config.leelazConfig = new JSONObject().put("engine-settings-list", saved);
  }

  /** Records what a switch was submitted for and starts nothing. */
  private static final class RecordingManager extends EngineManager {
    private final List<String> targets = new ArrayList<>();

    private RecordingManager() {
      super(new ArrayList<>());
    }

    @Override
    protected void publishEngineSwitchUiState(EngineSwitchUiSnapshot snapshot) {
      if (snapshot == null || snapshot.phase() != EngineSwitchUiPhase.SWITCHING) return;
      targets.add(snapshot.targetName());
      throw new IllegalStateException("no engine is started in this test");
    }
  }
}
