package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupResult;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupSnapshot;
import java.lang.reflect.Field;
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

/** The list can be edited between the save of a weight and the switch to the entry that has it. */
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
