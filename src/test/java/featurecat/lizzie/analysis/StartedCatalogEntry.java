package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.util.Utils;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;

/** An engine that started as entry 2 of [First, Started, Last], whose saved list then changes. */
final class StartedCatalogEntry implements AutoCloseable {
  static final String NAME = "Started";

  private final EngineManager previousManager = Lizzie.engineManager;
  private final int previousIndex = EngineManager.currentEngineNo;
  private final int previousSecondaryIndex = EngineManager.currentEngineNo2;
  private final boolean previousEmpty = EngineManager.isEmpty;
  final CatalogManager manager;
  private final Leelaz engine;

  /** {@code engine} must already be the primary or the comparison engine. */
  StartedCatalogEntry(Leelaz engine) throws Exception {
    this.engine = engine;
    Leelaz first = new Leelaz("first");
    Leelaz last = new Leelaz("last");
    first.savedEntryId = "First";
    engine.savedEntryId = NAME;
    last.savedEntryId = "Last";
    save("First", NAME, "Last");
    List<Leelaz> engines = List.of(first, engine, last);
    for (EngineData saved : Utils.getEngineData()) {
      // What the manager copies when it creates the engine, and matches at a refresh.
      Leelaz created = engines.get(saved.index);
      created.oriWidth = saved.width;
      created.oriHeight = saved.height;
      created.ip = saved.ip;
      created.port = saved.port;
      created.userName = saved.userName;
    }
    manager = new CatalogManager(new ArrayList<>(engines));
    Lizzie.setEngineManager(manager);
    boolean primary = Lizzie.leelaz == engine;
    EngineManager.currentEngineNo = primary ? 1 : 0;
    if (!primary) Lizzie.leelaz = first;
    EngineManager.currentEngineNo2 = primary ? -1 : 1;
    EngineManager.isEmpty = false;
    Field started = Leelaz.class.getDeclaredField("startedEngineN");
    started.setAccessible(true);
    started.setInt(engine, 1);
  }

  /** Saves this list and refreshes from the event thread, as the settings screen does. */
  void refresh(String... names) throws Exception {
    save(names);
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            manager.refreshEngineCatalog();
          } catch (IOException failure) {
            throw new AssertionError(failure);
          }
        });
  }

  private void save(String... names) {
    JSONArray saved = new JSONArray();
    for (String name : names) {
      String command = name.equals(NAME) ? engine.oriEngineCommand : name.toLowerCase();
      saved.put(new JSONObject().put("id", name).put("name", name).put("command", command));
    }
    Lizzie.config.leelazConfig = new JSONObject().put("engine-settings-list", saved);
  }

  /** Close before replacing the engine: a rebuild that still runs reserves the current primary. */
  @Override
  public void close() {
    Lizzie.setEngineManager(previousManager);
    // A later refresh sees the other manager and returns; wait for one that has passed that check.
    try {
      SwingUtilities.invokeAndWait(() -> {});
    } catch (InterruptedException | InvocationTargetException failure) {
      throw new AssertionError(failure);
    }
    EngineManager.currentEngineNo = previousIndex;
    EngineManager.currentEngineNo2 = previousSecondaryIndex;
    EngineManager.isEmpty = previousEmpty;
  }

  static final class CatalogManager extends EngineManager {
    volatile int rebuilds;
    volatile int refusals;

    private CatalogManager(List<Leelaz> engines) {
      super(engines);
    }

    /** Stands in for the rebuild, which only goes ahead with the primary's lifecycle. */
    @Override
    protected boolean rebuildEngines() {
      Leelaz.ExclusiveGtpLifecycleReservation lease =
          Lizzie.leelaz.beginExclusiveGtpLifecycleReservation(new Object());
      if (lease == null) {
        refusals++;
        return false;
      }
      lease.close();
      rebuilds++;
      return true;
    }
  }
}
