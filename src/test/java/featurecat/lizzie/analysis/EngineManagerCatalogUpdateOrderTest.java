package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.enginegame.EngineGamePlan;
import featurecat.lizzie.enginegame.EngineGamePlans;
import featurecat.lizzie.gui.BottomToolbar;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.util.Utils;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import javax.swing.JComboBox;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The settings screen refreshes the catalog on the event thread. The weight setup and the end of an
 * engine game refresh it on their own threads, also while the settings screen is open. Whatever
 * they overlap, the list saved last is the one that stays.
 */
class EngineManagerCatalogUpdateOrderTest {
  @TempDir Path root;
  private final Leelaz previousPrimary = Lizzie.leelaz;
  private final Leelaz previousSecondary = Lizzie.leelaz2;
  private final EngineManager previousManager = Lizzie.engineManager;
  private final Config previousConfig = Lizzie.config;
  private final Board previousBoard = Lizzie.board;
  private final LizzieFrame previousFrame = Lizzie.frame;
  private final Menu previousMenu = LizzieFrame.menu;
  private final BottomToolbar previousToolbar = LizzieFrame.toolbar;
  private final JFontMenu previousEngineMenu = Menu.engineMenu;
  private final int previousIndex = EngineManager.currentEngineNo;
  private final int previousSecondaryIndex = EngineManager.currentEngineNo2;
  private final boolean previousEmpty = EngineManager.isEmpty;
  private final EngineGamePlan firstAgainstSecond = EngineGamePlans.harness(0, 1, false);
  private CatalogManager manager;

  /** A is the primary of the running list [A, B]. */
  @BeforeEach
  void openCatalog() throws Exception {
    Lizzie.config = ConfigTestHelper.createForTests(root);
    Lizzie.board = null;
    Lizzie.frame = null;
    Lizzie.leelaz2 = null;
    Menu.engineMenu = null;
    LizzieFrame.menu = allocate(SilentMenu.class);
    LizzieFrame.toolbar = allocate(SilentToolbar.class);
    LizzieFrame.toolbar.enginePkBlack = new JComboBox<>();
    LizzieFrame.toolbar.enginePkWhite = new JComboBox<>();
    save("A", "B");
    List<Leelaz> engines = new ArrayList<>();
    for (EngineData saved : Utils.getEngineData()) {
      Leelaz engine = new Leelaz(saved.commands);
      engine.savedEntryId = saved.id;
      engine.oriWidth = saved.width;
      engine.oriHeight = saved.height;
      engine.ip = saved.ip;
      engine.port = saved.port;
      engine.userName = saved.userName;
      engine.getEngineName(saved.index);
      engines.add(engine);
    }
    manager = new CatalogManager(engines);
    Lizzie.setEngineManager(manager);
    Lizzie.leelaz = engines.get(0);
    EngineManager.currentEngineNo = 0;
    EngineManager.currentEngineNo2 = -1;
    EngineManager.isEmpty = false;
  }

  @AfterEach
  void restore() throws Exception {
    manager.read.release();
    manager.rebuild.release();
    manager.create.release();
    SwingUtilities.invokeAndWait(() -> {});
    Lizzie.setEngineManager(previousManager);
    Lizzie.leelaz = previousPrimary;
    Lizzie.leelaz2 = previousSecondary;
    Lizzie.config = previousConfig;
    Lizzie.board = previousBoard;
    Lizzie.frame = previousFrame;
    LizzieFrame.menu = previousMenu;
    LizzieFrame.toolbar = previousToolbar;
    Menu.engineMenu = previousEngineMenu;
    EngineManager.currentEngineNo = previousIndex;
    EngineManager.currentEngineNo2 = previousSecondaryIndex;
    EngineManager.isEmpty = previousEmpty;
  }

  private void enableProfileWrites() {
    Lizzie.config.uiConfig = new JSONObject();
    Lizzie.config.config =
        new JSONObject().put("ui", Lizzie.config.uiConfig).put("leelaz", Lizzie.config.leelazConfig);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void deletingAnUnusedEntryBlocksItsOldSlotDuringTableUpdate(boolean fastChange)
      throws Exception {
    save("A", "unused", "B");
    refresh();
    enableProfileWrites();
    Lizzie.config.fastChange = fastChange;
    ArrayList<EngineData> entries = Utils.getEngineData();
    entries.remove(1);
    EngineData target = entries.get(1);
    AtomicReference<Integer> admitted = new AtomicReference<>();
    SwingUtilities.invokeAndWait(
        () -> {
          JTable table = new JTable(1, 1);
          table.setRowSelectionInterval(0, 0);
          table.getSelectionModel().addListSelectionListener(
              event -> admitted.set(
                  manager.switchEntryTrackedIfAvailable(target, true)
                      .map(EngineManager.EngineSwitchUiSnapshot::targetIndex).orElse(-1)));
          Utils.saveEngineSettings(entries);
          assertEquals(1, Utils.getEngineData().get(1).index);
          assertEquals("B", manager.engineList.get(2).savedEntryId);
          table.validate();
          table.updateUI();
          table.getSelectionModel().clearSelection();
          refresh();
        });
    assertEquals(List.of("A", "B"), ids());
    assertEquals(-1, admitted.get(), "the old slot was admitted before refresh");
    assertEquals(1, manager.switchEntryTrackedIfAvailable(target, true).orElseThrow().targetIndex());
  }

  @Test
  void publicationRejectsBothSidesAndGamesBeforeAndAfterTheArrayChanges() throws Exception {
    Gate before = new Gate();
    Gate after = new Gate();
    JSONObject live =
        new JSONObject(Lizzie.config.leelazConfig.toString()) {
          @Override
          public JSONObject put(String key, Object value) {
            if ("engine-settings-list".equals(key)) before.pass();
            super.put(key, value);
            if ("engine-settings-list".equals(key)) after.pass();
            return this;
          }
        };
    Lizzie.config.leelazConfig = live;
    enableProfileWrites();
    ArrayList<EngineData> entries = Utils.getEngineData();
    java.util.Collections.reverse(entries);
    before.arm();
    after.arm();
    FutureTask<Void> writer = new FutureTask<>(() -> Utils.saveEngineSettings(entries), null);
    new Thread(writer, "catalog-writer").start();
    try {
      for (Gate gate : List.of(before, after)) {
        gate.awaitEntered();
        assertEquals(gate == before ? "A" : "B", entry(0).getString("id"));
        FutureTask<Void> admission =
            new FutureTask<>(
                () -> {
                  assertFalse(startsAGame());
                  assertFalse(manager.switchEngineIfAvailable(1, true));
                  assertFalse(manager.switchEngineIfAvailable(1, false));
                  assertTrue(manager.switchEntryTrackedIfAvailable(entries.get(0), true).isEmpty());
                }, null);
        SwingUtilities.invokeLater(admission);
        admission.get(3, TimeUnit.SECONDS);
        gate.release();
      }
    } finally {
      before.release();
      after.release();
      writer.get(5, TimeUnit.SECONDS);
    }
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(List.of("B", "A"), ids());
    assertTrue(startsAGame());
  }

  @Test
  void oldReaderCannotAcknowledgeANewerSave() throws Exception {
    enableProfileWrites();
    FutureTask<Void> edit =
        new FutureTask<>(
            () -> {
              ArrayList<EngineData> entries = Utils.getEngineData();
              java.util.Collections.reverse(entries);
              Utils.saveEngineSettings(entries);
              manager.read.arm();
              Worker older = new Worker();
              manager.read.awaitEntered();
              try {
                EngineData added = new EngineData();
                added.commands = "run-C";
                added.name = added.id = "C";
                entries.add(added);
                Utils.saveEngineSettings(entries);
              } finally {
                manager.read.release();
              }
              older.finish();
              assertFalse(startsAGame());
              assertFalse(manager.switchEngineIfAvailable(0, true));
              return null;
            });
    SwingUtilities.invokeLater(edit);
    edit.get(8, TimeUnit.SECONDS);
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(List.of("B", "A", "C"), ids());
    assertTrue(startsAGame());
  }

  @Test
  void reentrantSaveInTheInstallingThreadCannotStartFromEitherOldList() throws Exception {
    enableProfileWrites();
    SwingUtilities.invokeAndWait(
        () -> {
          ArrayList<EngineData> entries = Utils.getEngineData();
          java.util.Collections.reverse(entries);
          Utils.saveEngineSettings(entries);
          manager.afterRead =
              () -> {
                assertFalse(startsAGame());
                entries.get(0).name = "renamed";
                Utils.saveEngineSettings(entries);
                refresh();
                assertFalse(manager.switchEngineIfAvailable(0, false));
              };
          refresh();
          assertFalse(startsAGame());
        });
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(List.of("B", "A"), ids());
    assertEquals("renamed", manager.engineList.get(0).oriEnginename);
    assertTrue(startsAGame());
  }

  @Test
  void saveDuringShutdownCannotStopTheNextEntryOrClearItsSlot() throws Exception {
    enableProfileWrites();
    ArrayList<EngineData> entries = Utils.getEngineData();
    java.util.Collections.reverse(entries);
    List<String> stopped = new ArrayList<>();
    Leelaz first =
        new Leelaz("") {
          @Override
          public void forceQuit() {
            stopped.add("first");
            Utils.saveEngineSettings(entries);
          }
        };
    Leelaz second =
        new Leelaz("") {
          @Override
          public void forceQuit() {
            stopped.add("second");
          }
        };
    first.started = second.started = true;
    SwingUtilities.invokeAndWait(
        () -> {
          List<Leelaz> original = manager.engineList;
          manager.engineList = List.of(first, second);
          try {
            assertFalse(manager.killAllEngines());
            assertEquals(List.of("first"), stopped);
            assertEquals(0, EngineManager.currentEngineNo);
          } finally {
            manager.engineList = original;
          }
        });
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(List.of("B", "A"), ids());
    assertEquals(1, EngineManager.currentEngineNo);
  }

  @Test
  void failedSaveRestoresThePreviousGeneration() throws Exception {
    enableProfileWrites();
    Files.createDirectory(root.resolve("config.txt"));
    ArrayList<EngineData> entries = Utils.getEngineData();
    java.util.Collections.reverse(entries);
    assertThrows(java.io.UncheckedIOException.class, () -> Utils.saveEngineSettings(entries));
    assertEquals("A", Utils.getEngineData().get(0).id);
    assertTrue(startsAGame());
  }

  @Test
  void savedListIsRetriedAfterTableOrInstallationFailure() throws Exception {
    enableProfileWrites();
    SwingUtilities.invokeAndWait(
        () -> {
          ArrayList<EngineData> entries = Utils.getEngineData();
          java.util.Collections.reverse(entries);
          assertThrows(IllegalStateException.class, () -> {
            Utils.saveEngineSettings(entries);
            throw new IllegalStateException("table listener failed before refresh");
          });
          manager.failNextRead = true;
          assertThrows(IllegalStateException.class, this::refresh);
          assertFalse(startsAGame());
        });
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(List.of("B", "A"), ids());
    assertTrue(startsAGame());
  }

  @Test
  void repeatedWorkerSavesAndEdtRefreshesDoNotBlockAdmission() throws Exception {
    enableProfileWrites();
    for (int i = 0; i < 20; i++) {
      FutureTask<Void> turn = new FutureTask<>(() -> {
        ArrayList<EngineData> entries = Utils.getEngineData();
        java.util.Collections.reverse(entries);
        FutureTask<Void> save = new FutureTask<>(() -> Utils.saveEngineSettings(entries), null);
        new Thread(save, "catalog-save").start();
        save.get(3, TimeUnit.SECONDS);
        assertFalse(startsAGame());
        refresh();
        assertEquals(entries.get(0).id, ids().get(0));
        assertTrue(startsAGame());
        return null;
      });
      SwingUtilities.invokeLater(turn);
      turn.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void deletingThePrimaryWithADuplicateEdtRefreshStartsItsReplacementOnce() throws Exception {
    enableProfileWrites();
    manager.create.arm();
    AtomicReference<Worker> worker = new AtomicReference<>();
    SwingUtilities.invokeAndWait(
        () -> {
          ArrayList<EngineData> entries = Utils.getEngineData();
          entries.remove(0);
          Utils.saveEngineSettings(entries);
          worker.set(new Worker());
          try {
            manager.create.awaitEntered();
            refresh();
          } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
          } finally {
            manager.create.release();
          }
        });
    worker.get().finish();
    SwingUtilities.invokeAndWait(() -> {});
    // A worker can also request the same generation after the EDT has drained.
    new Worker().finish();

    assertEquals(List.of("B"), ids());
    assertEquals(List.of("B"), manager.starts);
    assertSame(
        manager.startedCatalog,
        manager.engineList,
        "a duplicate refresh must not invalidate the asynchronous switch");
  }

  /** A was stopped for B, so B has to start from whichever list is installed in the end. */
  @ParameterizedTest
  @CsvSource({
    "primary stopped, worker",
    "primary stopped, event thread",
    "primary stopped and save fails, worker",
    "primary stopped and save fails, event thread",
    "start requested, worker",
    "start requested, event thread"
  })
  void aSaveDuringTheRebuildDoesNotLoseTheReplacementOfTheStoppedPrimary(
      String moment, String thread) throws Exception {
    enableProfileWrites();
    boolean saved = !moment.endsWith("save fails");
    FutureTask<Void> save =
        new FutureTask<>(
            () -> {
              if (!saved) {
                // The save before this one has written the file.
                Files.deleteIfExists(root.resolve("config.txt"));
                Files.createDirectory(root.resolve("config.txt"));
              }
              ArrayList<EngineData> entries = Utils.getEngineData();
              entries.get(0).name = "renamed";
              if (saved) Utils.saveEngineSettings(entries);
              else {
                assertThrows(
                    java.io.UncheckedIOException.class, () -> Utils.saveEngineSettings(entries));
              }
              return null;
            });
    if (moment.startsWith("start")) manager.refuseStart = save;
    else {
      Leelaz primary = manager.engineList.get(0);
      Leelaz stopped =
          new Leelaz(primary.oriEngineCommand) {
            private boolean ran;

            @Override
            public void notPondering() {
              super.notPondering();
              if (!EngineManager.isEmpty || ran) return;
              ran = true;
              save.run();
            }
          };
      stopped.savedEntryId = primary.savedEntryId;
      stopped.oriEnginename = primary.oriEnginename;
      manager.engineList.set(0, stopped);
      Lizzie.leelaz = stopped;
    }
    ArrayList<EngineData> entries = Utils.getEngineData();
    entries.remove(0);
    Utils.saveEngineSettings(entries);

    if (thread.equals("worker")) new Worker().finish();
    else refreshOnTheEventThread();
    for (int i = 0; i < 3; i++) SwingUtilities.invokeAndWait(() -> {});

    // Either thread may have run it, and the event thread only logs what is thrown there.
    save.get(3, TimeUnit.SECONDS);
    assertEquals(List.of("B"), ids());
    assertEquals(saved ? "renamed" : "B", manager.engineList.get(0).oriEnginename);
    assertEquals(List.of("B"), manager.starts, "no engine runs, and nothing else would start one");
    assertSame(manager.engineList, manager.startedCatalog);
    assertTrue(manager.switchEngineIfAvailable(0, true), "nothing is owed any more");
  }

  @Test
  void aSaveDuringAnotherThreadsRebuildDoesNotAddToItsHalfBuiltList() throws Exception {
    manager.create.arm();
    save("B");
    Worker rebuild = new Worker();
    manager.create.awaitEntered();
    assertEquals(List.of("A", "B"), ids(), "no partial catalog is published");

    publish("B", "C");
    refreshOnTheEventThread();
    manager.create.release();
    rebuild.finish();
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(List.of("B", "C"), ids());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anOlderReadDoesNotReplaceTheListSavedAfterIt(boolean onTheEventThread) throws Exception {
    Leelaz a = manager.engineList.get(0);
    manager.read.arm();
    save("A", "B");
    Worker older = new Worker();
    manager.read.awaitEntered();

    enableProfileWrites();
    ArrayList<EngineData> changed = entries("A", "B", "C");
    changed.get(0).initialCommand = "new";
    Utils.saveEngineSettings(changed);
    if (onTheEventThread) {
      refreshOnTheEventThread();
      manager.read.release();
      older.finish();
      SwingUtilities.invokeAndWait(() -> {});
    } else {
      Worker newer = new Worker();
      await(() -> !newer.thread.isAlive() || newer.thread.getState() == Thread.State.WAITING);
      manager.read.release();
      newer.finish();
      assertEquals(List.of("A", "B", "C"), ids(), "its caller goes on to start the saved number");
      older.finish();
    }

    assertEquals(List.of("A", "B", "C"), ids());
    assertSame(a, manager.engineList.get(0));
    assertEquals("new", a.initialCommand, "A starts next with the settings saved last");
  }

  @Test
  void aSaveIsNotInstalledJustForAnotherThreadsRebuildToReplaceIt() throws Exception {
    List<Leelaz> running = manager.engineList;
    manager.rebuild.arm();
    save("B");
    Worker rebuild = new Worker();
    manager.rebuild.awaitEntered();

    save("B", "C");
    refreshOnTheEventThread();

    assertSame(running, manager.engineList, "an engine started from it would end at once");
    manager.rebuild.release();
    rebuild.finish();
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(List.of("B", "C"), ids());
  }

  @Test
  void nothingStartsByNumberUntilTheListSavedLastIsInstalled() throws Exception {
    manager.read.arm();
    Worker older = new Worker();
    manager.read.awaitEntered();
    try {
      publish("B", "A");
      refreshOnTheEventThread();
      assertNull(
          EngineManager.beginEngineGameTransaction(manager, firstAgainstSecond, null, true),
          "the numbers of the saved list name other engines in the running one");
      manager.read.release();
      older.finish();
      SwingUtilities.invokeAndWait(() -> {});

      assertEquals(List.of("B", "A"), ids());
      assertNotNull(
          EngineManager.beginEngineGameTransaction(manager, firstAgainstSecond, null, true));
    } finally {
      EngineManager.resetEngineGameTransactionStateForTest();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void nothingStartsFromTheListThatARunningUpdateReplaces(boolean onTheEventThread)
      throws Exception {
    manager.read.arm();
    save("B", "A");
    Worker worker = onTheEventThread ? null : new Worker();
    if (onTheEventThread) SwingUtilities.invokeLater(this::refresh);
    manager.read.awaitEntered();
    try {
      assertFalse(startsAGame());
    } finally {
      manager.read.release();
    }
    if (worker != null) worker.finish();
    SwingUtilities.invokeAndWait(() -> {});
    assertTrue(startsAGame());
  }

  /** The update still has the turn, but only draws the list that it has installed. */
  @Test
  void anUpdateThatDrawsItsListHoldsNothingUp() throws Exception {
    Gate drawing = new Gate();
    ((SilentToolbar) LizzieFrame.toolbar).drawing = drawing;
    drawing.arm();
    save("B", "A");
    SwingUtilities.invokeLater(this::refresh);
    drawing.awaitEntered();
    try {
      assertEquals(List.of("B", "A"), ids());
      assertTrue(startsAGame());
    } finally {
      drawing.release();
    }
  }

  /** An update ends the engine game first, and installs its list only after that. */
  @Test
  void nothingStartsFromTheListThatWaitsForAGameToEnd() throws Exception {
    manager.retirement = new AtomicReference<>();
    try {
      assertNotNull(
          EngineManager.beginEngineGameTransaction(manager, firstAgainstSecond, null, true));
      save("B", "A");
      new Worker().finish();
      await(() -> manager.retirement.get() != null);
      assertEquals(List.of("A", "B"), ids());
      assertFalse(startsAGame());

      manager.retirement.get().run();
      assertEquals(List.of("B", "A"), ids());
      assertTrue(startsAGame());
    } finally {
      EngineManager.resetEngineGameTransactionStateForTest();
    }
  }

  private boolean startsAGame() {
    try {
      return EngineManager.beginEngineGameTransaction(manager, firstAgainstSecond, null, true)
          != null;
    } finally {
      EngineManager.resetEngineGameTransactionStateForTest();
    }
  }

  @Test
  void gameControlsDrawnLateShowTheListInstalledLast() throws Exception {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            // The worker's controls are queued behind this event.
            save("A", "B", "C");
            new Worker().finish();
            save("C", "A", "B");
            manager.refreshEngineCatalog();
          } catch (Throwable thrown) {
            failure.set(thrown);
          }
        });
    assertNull(failure.get());
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(List.of("C", "A", "B"), ids());
    assertEquals(
        List.of("[1]C", "[2]A", "[3]B"), gameControls(), "a game takes its numbers from them");
  }

  @Test
  void aRebuildDuringAnOlderDrawingOfTheGameControlsIsDrawnAfterIt() throws Exception {
    Gate drawing = new Gate();
    ((SilentToolbar) LizzieFrame.toolbar).drawing = drawing;
    drawing.arm();
    save("A", "B", "C");
    new Worker().finish();
    drawing.awaitEntered();
    try {
      // Without A, the primary, this one rebuilds the list on its own thread.
      save("C", "B");
      new Worker().finish();
    } finally {
      drawing.release();
    }
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(List.of("C", "B"), ids());
    assertEquals(List.of("[1]C", "[2]B"), gameControls());
  }

  private static List<String> gameControls() {
    JComboBox<String> black = LizzieFrame.toolbar.enginePkBlack;
    List<String> shown = new ArrayList<>();
    for (int i = 0; i < black.getItemCount(); i++) shown.add(black.getItemAt(i));
    return shown;
  }

  private static void save(String... names) {
    JSONArray saved = new JSONArray();
    for (String name : names) {
      saved.put(new JSONObject().put("id", name).put("name", name).put("command", "run-" + name));
    }
    Lizzie.config.leelazConfig = new JSONObject().put("engine-settings-list", saved);
  }

  private static ArrayList<EngineData> entries(String... names) {
    ArrayList<EngineData> result = new ArrayList<>();
    for (String name : names) {
      EngineData entry = new EngineData();
      entry.id = entry.name = name;
      entry.commands = "run-" + name;
      entry.width = entry.height = 19;
      result.add(entry);
    }
    return result;
  }

  private void publish(String... names) {
    enableProfileWrites();
    Utils.saveEngineSettings(entries(names));
  }

  private static JSONObject entry(int index) {
    return Lizzie.config.leelazConfig.getJSONArray("engine-settings-list").getJSONObject(index);
  }

  /** As the settings screen does after a save. It must return while another thread's is held. */
  private void refreshOnTheEventThread() throws Exception {
    CountDownLatch returned = new CountDownLatch(1);
    SwingUtilities.invokeLater(
        () -> {
          refresh();
          returned.countDown();
        });
    assertTrue(returned.await(3, TimeUnit.SECONDS), "the event thread must not wait");
  }

  private void refresh() {
    try {
      manager.refreshEngineCatalog();
    } catch (IOException failure) {
      throw new AssertionError(failure);
    }
  }

  private List<String> ids() {
    List<String> ids = new ArrayList<>();
    for (Leelaz engine : manager.engineList) ids.add(engine.savedEntryId);
    return ids;
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
    assertTrue(condition.getAsBoolean(), "the other update did not get that far");
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    unsafe.setAccessible(true);
    return (T) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(type);
  }

  /** A refresh on its own thread, as the weight setup and the end of an engine game run it. */
  private final class Worker {
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final Thread thread =
        new Thread(
            () -> {
              try {
                manager.refreshEngineCatalog();
              } catch (Throwable thrown) {
                failure.set(thrown);
              }
            });

    private Worker() {
      thread.setDaemon(true);
      thread.start();
    }

    private void finish() throws InterruptedException {
      thread.join(TimeUnit.SECONDS.toMillis(5));
      assertFalse(thread.isAlive(), "the refresh did not return");
      if (failure.get() != null) throw new AssertionError(failure.get());
    }
  }

  /** Can hold an update after its read, before its rebuild, and as its rebuild fills the list. */
  private static final class CatalogManager extends EngineManager {
    private final Gate read = new Gate();
    private boolean failNextRead;
    private Runnable afterRead;
    private final Gate rebuild = new Gate();
    private final Gate create = new Gate();
    private final List<String> starts = new ArrayList<>();
    private List<Leelaz> startedCatalog;

    /** When set, runs once in place of a start, as the save that makes it refused. */
    private Runnable refuseStart;

    /** When set, takes what follows the end of an engine game instead of running it. */
    private AtomicReference<Runnable> retirement;

    private CatalogManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected ArrayList<EngineData> loadEngineCatalogSnapshot() {
      if (failNextRead) {
        failNextRead = false;
        throw new IllegalStateException("catalog read failed");
      }
      ArrayList<EngineData> snapshot = super.loadEngineCatalogSnapshot();
      read.pass();
      if (afterRead != null) {
        Runnable callback = afterRead;
        afterRead = null;
        callback.run();
      }
      return snapshot;
    }

    @Override
    protected boolean rebuildEngines() throws IOException {
      rebuild.pass();
      return super.rebuildEngines();
    }

    @Override
    protected Leelaz createUnstartedEngine(EngineData data) throws IOException {
      if (isUpdating) create.pass();
      return super.createUnstartedEngine(data);
    }

    @Override
    protected Thread createEngineGameRetirementContinuationWorker(Runnable task, String name) {
      if (retirement == null) return super.createEngineGameRetirementContinuationWorker(task, name);
      retirement.set(task);
      return new Thread(() -> {}, name);
    }

    @Override
    protected void switchEngineInternal(
        int index, boolean main, PreparedEngineSwitch prepared, Runnable afterSync) {
      afterSync.run();
    }

    @Override
    public void switchEngine(int index, boolean isMain) {
      if (refuseStart != null) {
        Runnable save = refuseStart;
        refuseStart = null;
        save.run();
        return;
      }
      startedCatalog = engineList;
      starts.add(engineList.get(index).savedEntryId);
    }
  }

  /** Holds the first thread that passes once it is armed. */
  private static final class Gate {
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private boolean armed;

    private synchronized void arm() {
      armed = true;
    }

    private synchronized boolean take() {
      boolean taken = armed;
      armed = false;
      return taken;
    }

    private void pass() {
      if (!take()) return;
      entered.countDown();
      try {
        assertTrue(released.await(10, TimeUnit.SECONDS), "the gate was not released");
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }

    private void awaitEntered() throws InterruptedException {
      assertTrue(entered.await(5, TimeUnit.SECONDS), "no update reached the gate");
    }

    private void release() {
      released.countDown();
    }
  }

  private static final class SilentMenu extends Menu {
    @Override
    public void updateEngineMenu() {}
  }

  private static final class SilentToolbar extends BottomToolbar {
    /** Holds a drawing that has begun, when set. */
    private volatile Gate drawing;

    @Override
    public void removeEngineLis() {
      if (drawing != null) drawing.pass();
      super.removeEngineLis();
    }

    @Override
    public void reSetButtonLocation() {}

    @Override
    public void enableDisabelForEngineGame(boolean enable) {}
  }
}
