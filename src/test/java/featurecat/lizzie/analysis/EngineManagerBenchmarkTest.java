package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.*;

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
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Real child processes exercise the same selection/stop boundary used by engine menus. */
@EnabledOnOs(OS.LINUX)
class EngineManagerBenchmarkTest {
  @TempDir Path directory;

  @Test
  void engineGameRejectsBenchmarkBeforeStartingEitherCatalogParticipant() throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture benchmark = env.fixture("game benchmark");
      Fixture peer = new Fixture(directory.resolve("game peer"), false);
      env.engines.add(peer.engine);
      java.util.concurrent.atomic.AtomicBoolean nonGtpNotice =
          new java.util.concurrent.atomic.AtomicBoolean();
      EngineManager manager =
          new EngineManager(List.of(benchmark.engine, peer.engine)) {
            @Override
            protected void showBenchmarkGtpUnavailable() {
              nonGtpNotice.set(true);
            }
          };
      Lizzie.setEngineManager(manager);
      var plan = featurecat.lizzie.enginegame.EngineGamePlans.harness(0, 1, false);
      assertFalse(manager.startEngineGame(plan));
      assertTrue(nonGtpNotice.get(), "the user must receive the non-GTP participant reason");
      assertFalse(Files.exists(benchmark.path.resolve("pid")));
      assertFalse(Files.exists(peer.path.resolve("pid")));
      assertSame(benchmark.engine, manager.engineList.get(plan.blackIndex()));
      assertSame(peer.engine, manager.engineList.get(plan.whiteIndex()));
    }
  }

  @Test
  void stoppingQueuedSelectionNeverCreatesProcess() throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture target = env.fixture("queued");
      EngineManager manager = env.manager(target.engine);
      SwingUtilities.invokeAndWait(
          () -> {
            assertTrue(manager.switchEngineIfAvailable(0, true));
            manager.killThisEngines();
          });
      SwingUtilities.invokeAndWait(() -> {});
      SwingUtilities.invokeAndWait(() -> {});
      assertFalse(Files.exists(target.path.resolve("pid")));
      assertEquals(
          Lizzie.resourceBundle.getString("Benchmark.cancelled"),
          manager.engineSwitchUiSnapshot(true).failureDetail());
    }
  }

  @Test
  void selectedDefaultRunsButUnselectedPreloadDoesNot() throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture unused = env.fixture("unused preload");
      Fixture selected = env.fixture("selected default");
      EngineData preload = new EngineData();
      preload.commands = unused.engine.engineCommand;
      preload.name = "Unused";
      preload.preload = true;
      preload.width = preload.height = 19;
      EngineData defaults = new EngineData();
      defaults.commands = selected.engine.engineCommand;
      defaults.name = "Selected";
      defaults.isDefault = true;
      defaults.width = defaults.height = 13;
      EngineManager manager =
          new EngineManager(
              Lizzie.config,
              0,
              true,
              new ArrayList<>(List.of(preload, defaults)),
              command -> {
                Leelaz engine = new NamedEngine(command);
                env.engines.add(engine);
                return engine;
              });
      selected.awaitReady();
      assertEquals(1, EngineManager.currentEngineNo);
      assertEquals(19, Board.boardWidth);
      assertFalse(Files.exists(unused.path.resolve("pid")));
      manager.forceKillAllEngines();
    }
  }

  @Test
  void modeReservationRejectsToolBeforeCreatingProcess() throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture target = env.fixture("reserved");
      EngineManager manager = env.manager(target.engine);
      try (var reservation = target.engine.beginExclusiveGtpLifecycleReservation(new Object())) {
        assertNotNull(reservation);
        assertFalse(manager.switchEngineIfAvailable(0, true));
        assertFalse(Files.exists(target.path.resolve("pid")));
      }
      assertTrue(manager.switchEngineIfAvailable(0, true));
      target.awaitReady();
    }
  }

  @Test
  void selectedBenchmarkPreservesArgumentsAndBoardWithoutProtocolOrReadinessBudget()
      throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture fixture = env.fixture("engine with spaces");
      Leelaz engine = fixture.engine;
      engine.initialCommand = "play B D4";
      engine.oriWidth = 13;
      engine.orikomi = 2.5f;
      EngineManager manager = env.manager(engine);
      BoardHistoryList history = Lizzie.board.getHistory();
      var node = history.getCurrentHistoryNode();
      double komi = history.getGameInfo().getKomi();

      assertTrue(manager.switchEngineIfAvailable(0, true));
      fixture.awaitReady();
      engine.togglePonder();
      engine.ponder();
      assertFalse(engine.isPondering(), "a benchmark cannot enter analysis mode");
      engine.sendCommand("name");
      engine.sendCommandNoLeelaz2("play B D4");
      fixture.command("checkpoint");
      fixture.awaitFile("checkpoint");
      assertEquals("", Files.readString(fixture.path.resolve("stdin")));
      assertFalse(engine.isLoaded());
      assertFalse(manager.isEngineSwitchActive(0, true));
      assertSame(history, Lizzie.board.getHistory());
      assertSame(node, history.getCurrentHistoryNode());
      assertEquals(komi, history.getGameInfo().getKomi());
      assertEquals(19, Board.boardWidth);
      await(
          () ->
              env.console.output.toString().contains("raw stdout")
                  && env.console.output.toString().contains("raw stderr"));
      assertTrue(
          Files.readString(fixture.path.resolve("argv"))
              .contains("numSearchThreads=3,logDir=benchmark/value"));

      fixture.command("exit 0");
      BenchmarkExecution.Snapshot result =
          engine.benchmarkExecution().completion().get(5, TimeUnit.SECONDS);
      assertEquals(BenchmarkExecution.State.SUCCEEDED, result.state());
      engine.cancelBenchmark();
      assertEquals(
          BenchmarkExecution.State.SUCCEEDED, engine.benchmarkExecution().snapshot().state());
      assertEquals(0, result.exitCode());
      assertTrue(result.outputTail().contains("final stdout"));
      assertTrue(result.outputTail().contains("final stderr"));
      assertFalse(engine.isLoaded());
      assertFalse(fixture.alive());
    }
  }

  @Test
  void bundledCudaBenchmarkEntryRunsWithTheFusedFfnOffSwitch() throws Exception {
    try (Environment env = new Environment(directory)) {
      Lizzie.config.katagoCudaFusedFfnDisabled = true;
      Fixture fixture = env.fixture("engines/katago/windows-x64-nvidia");
      EngineManager manager = env.manager(fixture.engine);

      assertTrue(manager.switchEngineIfAvailable(0, true));
      fixture.awaitReady();
      String argv = Files.readString(fixture.path.resolve("argv"));
      assertTrue(argv.contains("cudaUseFusedFFN=false"), argv);
      assertTrue(argv.contains("numSearchThreads=3"), argv);

      fixture.command("exit 0");
      fixture.engine.benchmarkExecution().completion().get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void nonzeroAndCreationFailureRetainDiagnosticsWithoutGtpFailureRecovery() throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture fixture = env.fixture("failure");
      EngineManager manager = env.manager(fixture.engine);
      assertTrue(manager.switchEngineIfAvailable(0, true));
      fixture.awaitReady();
      fixture.command("exit 7");
      var failed = fixture.engine.benchmarkExecution().completion().get(5, TimeUnit.SECONDS);
      assertEquals(BenchmarkExecution.State.FAILED, failed.state());
      assertEquals(7, failed.exitCode());
      assertTrue(failed.outputTail().contains("final stderr"));
      assertFalse(manager.isEngineSwitchActive(0, true));

      Leelaz missing = new NamedEngine("\"" + directory.resolve("missing/katago") + "\" benchmark");
      manager = env.manager(missing);
      assertTrue(manager.switchEngineIfAvailable(0, true));
      var notStarted = missing.benchmarkExecution().completion().get(5, TimeUnit.SECONDS);
      assertEquals(BenchmarkExecution.State.FAILED, notStarted.state());
      assertTrue(notStarted.detail().contains("katago"));
      assertNull(notStarted.exitCode());
    }
  }

  @Test
  void hiddenCreationFailureShowsOnlyTheSystemReason() throws Exception {
    try (Environment env = new Environment(directory)) {
      String command =
          "\""
              + directory.resolve("PrivateVault-31").resolve("katago")
              + "\" benchmark -model PrivateModel-12.bin.gz";
      Leelaz hidden = new NamedEngine("encryption||" + Utils.doEncrypt2(command));
      EngineManager manager = env.manager(hidden);
      assertTrue(manager.switchEngineIfAvailable(0, true));
      var notStarted = hidden.benchmarkExecution().completion().get(5, TimeUnit.SECONDS);
      SwingUtilities.invokeAndWait(() -> {});
      List<String> fragments = List.of("PrivateVault-31", "PrivateModel-12", "katago\"");

      assertEquals(BenchmarkExecution.State.FAILED, notStarted.state());
      HiddenCommandFixture.assertNoFragment(notStarted.detail(), fragments);
      assertTrue(
          notStarted.detail().matches("Cannot run program <hidden-command>.*: (?!<hidden).+"),
          notStarted.detail());
      String console = env.console.output.toString();
      HiddenCommandFixture.assertNoFragment(console, fragments);
      assertTrue(console.contains("Cannot run program <hidden-command>"), console);
    }
  }

  @Test
  void closeCurrentCancelsEvenAfterOutputEofAndExplicitSelectionCreatesFreshInvocation()
      throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture fixture = env.fixture("eof");
      EngineManager manager = env.manager(fixture.engine);
      assertTrue(manager.switchEngineIfAvailable(0, true));
      fixture.awaitReady();
      BenchmarkExecution first = fixture.engine.benchmarkExecution();
      fixture.command("eof");
      fixture.awaitFile("eof");
      assertTrue(fixture.alive());
      assertFalse(first.completion().isDone());
      manager.killThisEngines();
      assertEquals(
          BenchmarkExecution.State.CANCELLED, first.completion().get(5, TimeUnit.SECONDS).state());
      assertFalse(fixture.alive());

      fixture.reset();
      assertTrue(manager.switchEngineIfAvailable(0, true));
      fixture.awaitReady();
      BenchmarkExecution second = fixture.engine.benchmarkExecution();
      assertNotSame(first, second);
      assertEquals(BenchmarkExecution.State.CANCELLED, first.snapshot().state());
      manager.forceKillAllEngines();
      assertEquals(
          BenchmarkExecution.State.CANCELLED, second.completion().get(5, TimeUnit.SECONDS).state());
      assertFalse(fixture.alive());
    }
  }

  @Test
  void eachSlotOwnsItsOutputAndReplacingOneDoesNotStopTheOther() throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture primary = env.fixture("primary");
      Fixture secondary = env.fixture("secondary");
      Fixture replacement = env.fixture("replacement");
      EngineManager manager = env.manager(primary.engine, secondary.engine, replacement.engine);
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      assertTrue(manager.switchEngineIfAvailable(0, true));
      primary.awaitReady();
      assertTrue(manager.switchEngineIfAvailable(1, false));
      secondary.awaitReady();
      BenchmarkExecution oldPrimary = primary.engine.benchmarkExecution();
      assertTrue(manager.switchEngineIfAvailable(2, true));
      replacement.awaitReady();
      assertEquals(
          BenchmarkExecution.State.CANCELLED,
          oldPrimary.completion().get(5, TimeUnit.SECONDS).state());
      assertTrue(secondary.alive());
      assertSame(replacement.engine, Lizzie.leelaz);
      assertSame(secondary.engine, Lizzie.leelaz2);
      assertEquals(2, EngineManager.currentEngineNo);
      assertEquals(1, EngineManager.currentEngineNo2);
      assertEquals("", Files.readString(secondary.path.resolve("stdin")));
      assertTrue(manager.killAllEngines());
      assertEquals(
          BenchmarkExecution.State.CANCELLED,
          secondary.engine.benchmarkExecution().completion().get(5, TimeUnit.SECONDS).state());
      assertEquals(
          BenchmarkExecution.State.CANCELLED,
          replacement.engine.benchmarkExecution().completion().get(5, TimeUnit.SECONDS).state());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void switchingBackToGtpReapsToolAndRestoresBoard(boolean fastChange) throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture tool = env.fixture("tool");
      Fixture gtp = new Fixture(directory.resolve("benchmark gtp"), false);
      EngineManager manager = env.manager(tool.engine, gtp.engine);
      Lizzie.config.fastChange = fastChange;
      assertTrue(manager.switchEngineIfAvailable(0, true));
      tool.awaitReady();
      BenchmarkExecution old = tool.engine.benchmarkExecution();
      assertTrue(manager.switchEngineIfAvailable(1, true));
      try {
        await(() -> manager.isEngineSwitchActive(1, true));
      } catch (AssertionError failure) {
        throw new AssertionError(
            Files.readString(gtp.path.resolve("stdin"))
                + " failure="
                + manager.engineSwitchUiSnapshot(true).failureDetail(),
            failure);
      }
      assertFalse(tool.alive());
      assertEquals(BenchmarkExecution.State.CANCELLED, old.snapshot().state());
      assertTrue(Files.readString(gtp.path.resolve("stdin")).contains("clear_board"));
      assertSame(gtp.engine, Lizzie.leelaz);
      assertTrue(gtp.engine.isLoaded());
    }
  }

  /** Once the engine has been stopped for the tool, a save must not leave neither of them running. */
  @Test
  void aListSavedWhileTheEngineStopsForAToolDoesNotCancelTheTool() throws Exception {
    java.util.concurrent.CountDownLatch installs = new java.util.concurrent.CountDownLatch(1);
    featurecat.lizzie.gui.BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Environment env = new Environment(directory)) {
      LizzieFrame.boardRenderer = new featurecat.lizzie.gui.BoardRenderer(false);
      LizzieFrame.menu = allocate(QuietMenu.class);
      Fixture gtp = new Fixture(directory.resolve("gtp"), false);
      env.engines.add(gtp.engine);
      Fixture tool = env.fixture("tool");
      EngineManager manager = env.catalogManager(gtp, tool);
      Lizzie.config.fastChange = false;
      Lizzie.config.uiConfig = new org.json.JSONObject();
      Lizzie.config.config = new org.json.JSONObject();
      Lizzie.config.leelazConfig = new org.json.JSONObject();
      assertTrue(manager.switchEngineIfAvailable(0, true));
      await(() -> manager.isEngineSwitchActive(0, true));
      SwingUtilities.invokeAndWait(() -> {});
      ((NamedEngine) gtp.engine).afterQuit =
          () -> {
            // The event thread, which would install the list, is busy until the tool has started.
            SwingUtilities.invokeLater(
                () -> {
                  try {
                    installs.await(5, TimeUnit.SECONDS);
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                  }
                });
            env.saveCatalog("tool", "gtp");
            try {
              Lizzie.config.updateConfigSections(
                  (ui, leelaz) ->
                      leelaz.put(
                          "engine-settings-list", new org.json.JSONArray(List.of("tool", "gtp"))));
            } catch (java.io.IOException failure) {
              throw new AssertionError(failure);
            }
          };

      assertTrue(
          manager.switchEngineIfAvailable(1, true), "the engine is stopped, so the tool must start");
      tool.awaitReady();
      installs.countDown();
      await(() -> manager.engineList.get(0) == tool.engine && EngineManager.currentEngineNo == 0);

      assertTrue(tool.alive());
      assertFalse(gtp.alive());
      assertSame(tool.engine, Lizzie.leelaz);
      assertFalse(EngineManager.isEmpty);
    } finally {
      installs.countDown();
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void secondaryGtpRestoreDoesNotMirrorIntoPrimaryTool() throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture tool = env.fixture("primary tool");
      Fixture gtp = new Fixture(directory.resolve("secondary gtp"), false);
      EngineManager manager = env.manager(tool.engine, gtp.engine);
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      assertTrue(manager.switchEngineIfAvailable(0, true));
      tool.awaitReady();
      assertTrue(manager.switchEngineIfAvailable(1, false));
      await(() -> manager.isEngineSwitchActive(1, false));
      tool.command("checkpoint");
      tool.awaitFile("checkpoint");
      assertEquals("", Files.readString(tool.path.resolve("stdin")));
      assertTrue(tool.alive());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void reorderedToolRunsReportsAndCompletesAtTheSlotItHoldsNow(boolean reorderWhilePending)
      throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture a = env.fixture("A");
      Fixture b = env.fixture("B");
      Fixture c = env.fixture("C");
      EngineManager manager = env.catalogManager(a, b, c);
      if (reorderWhilePending) {
        // The selection worker starts after this EDT turn, so the refresh lands before it.
        SwingUtilities.invokeAndWait(
            () -> {
              assertTrue(manager.switchEngineIfAvailable(1, true));
              env.saveCatalog("A", "C", "B");
              refresh(manager);
            });
        b.awaitReady();
      } else {
        assertTrue(manager.switchEngineIfAvailable(1, true));
        b.awaitReady();
        env.saveCatalog("A", "C", "B");
        SwingUtilities.invokeAndWait(() -> refresh(manager));
      }

      BenchmarkExecution execution = b.engine.benchmarkExecution();
      assertSame(b.engine, manager.engineList.get(2));
      assertSame(b.engine, Lizzie.leelaz);
      assertEquals(2, EngineManager.currentEngineNo, "the selection names B's current slot");
      assertEquals(2, b.engine.currentEngineN());
      assertEquals("B", b.engine.oriEnginename);
      var shown = manager.engineSwitchUiSnapshot(true);
      assertEquals(EngineManager.EngineSwitchUiPhase.TOOL, shown.phase());
      assertEquals(2, shown.targetIndex());
      assertEquals("B", shown.targetName());

      b.command("exit 0");
      assertEquals(
          BenchmarkExecution.State.SUCCEEDED,
          execution.completion().get(5, TimeUnit.SECONDS).state());
      String succeeded = Lizzie.resourceBundle.getString("Benchmark.succeeded");
      await(() -> succeeded.equals(manager.engineSwitchUiSnapshot(true).failureDetail()));
      assertEquals(2, manager.engineSwitchUiSnapshot(true).targetIndex());
      String prefix = "benchmark[main:3#" + execution.invocationId() + "] ";
      await(() -> env.console.output.toString().contains(prefix + "final stdout"));
      assertTrue(env.console.output.toString().contains(prefix + succeeded));
      assertFalse(Files.exists(a.path.resolve("pid")));
      assertFalse(Files.exists(c.path.resolve("pid")));
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void removingToolEntryCancelsItsSelectionOrRunningExecution(boolean removeWhilePending)
      throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture a = env.fixture("A");
      Fixture b = env.fixture("B");
      Fixture c = env.fixture("C");
      EngineManager manager = env.catalogManager(a, b, c);
      String cancelled = Lizzie.resourceBundle.getString("Benchmark.cancelled");
      if (removeWhilePending) {
        SwingUtilities.invokeAndWait(
            () -> {
              assertTrue(manager.switchEngineIfAvailable(1, true));
              env.saveCatalog("A", "C");
              refresh(manager);
            });
        SwingUtilities.invokeAndWait(() -> {});
        SwingUtilities.invokeAndWait(() -> {});
        assertFalse(Files.exists(b.path.resolve("pid")), "a removed entry never starts");
        assertNull(b.engine.benchmarkExecution());
        assertNull(Lizzie.leelaz);
        assertEquals(-1, EngineManager.currentEngineNo);
        var shown = manager.engineSwitchUiSnapshot(true);
        assertEquals(cancelled, shown.failureDetail());
        assertEquals(-1, shown.targetIndex(), "a removed entry has no slot to show");
        assertEquals("B", shown.targetName());
      } else {
        Lizzie.config.extraMode = ExtraMode.Double_Engine;
        assertTrue(manager.switchEngineIfAvailable(0, true));
        a.awaitReady();
        assertTrue(manager.switchEngineIfAvailable(1, false));
        b.awaitReady();
        BenchmarkExecution running = b.engine.benchmarkExecution();
        env.saveCatalog("A", "C");
        SwingUtilities.invokeAndWait(() -> refresh(manager));
        assertEquals(
            BenchmarkExecution.State.CANCELLED,
            running.completion().get(5, TimeUnit.SECONDS).state());
        assertFalse(b.alive());
        assertEquals(-1, EngineManager.currentEngineNo2);
        // The label follows the completion, on the thread that completed it.
        await(() -> cancelled.equals(manager.engineSwitchUiSnapshot(false).failureDetail()));
        var shown = manager.engineSwitchUiSnapshot(false);
        assertEquals(-1, shown.targetIndex());
        assertEquals("B", shown.targetName());
        assertTrue(a.alive(), "the retained primary tool keeps running");
        assertSame(a.engine, Lizzie.leelaz);
        assertEquals(0, EngineManager.currentEngineNo);
      }
      assertFalse(Files.exists(c.path.resolve("pid")));
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void removingToolEntryCancelsItWhileTheRemovedPrimaryIsStillOccupied(boolean removeWhilePending)
      throws Exception {
    Leelaz.EngineModeReservation[] occupied = new Leelaz.EngineModeReservation[1];
    try (Environment env = new Environment(directory)) {
      Fixture a = env.fixture("A");
      Fixture b = env.fixture("B");
      Fixture c = env.fixture("C");
      EngineManager manager = env.catalogManager(a, b, c);
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      assertTrue(manager.switchEngineIfAvailable(0, true));
      a.awaitReady();
      await(() -> EngineManager.currentEngineNo == 0);
      SwingUtilities.invokeAndWait(() -> {});
      if (!removeWhilePending) {
        assertTrue(manager.switchEngineIfAvailable(1, false));
        b.awaitReady();
      }
      SwingUtilities.invokeAndWait(
          () -> {
            if (removeWhilePending) assertTrue(manager.switchEngineIfAvailable(1, false));
            occupied[0] = a.engine.beginEngineModeReservation();
            assertTrue(occupied[0] != null);
            env.saveCatalog("B", "C");
            refresh(manager);
            assertSame(a.engine, manager.engineList.get(0), "the rebuild waits for the primary");
            env.saveCatalog("C");
            refresh(manager);
          });

      if (removeWhilePending) {
        SwingUtilities.invokeAndWait(() -> {});
        SwingUtilities.invokeAndWait(() -> {});
        assertNull(b.engine.benchmarkExecution(), "a removed entry never starts");
        assertEquals(
            Lizzie.resourceBundle.getString("Benchmark.cancelled"),
            manager.engineSwitchUiSnapshot(false).failureDetail());
      } else {
        assertEquals(
            BenchmarkExecution.State.CANCELLED,
            b.engine.benchmarkExecution().completion().get(5, TimeUnit.SECONDS).state());
        assertFalse(b.alive());
      }
      assertSame(a.engine, manager.engineList.get(0), "the primary is still occupied");
    } finally {
      // Only now, when its manager is gone, so that the waiting rebuild does not run.
      if (occupied[0] != null) occupied[0].close();
      SwingUtilities.invokeAndWait(() -> {});
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void noNumberSelectsAnEntryWhileTheSavedListWaitsForThePrimary(boolean toolRemoved)
      throws Exception {
    Leelaz.EngineModeReservation occupied = null;
    try (Environment env = new Environment(directory)) {
      Fixture a = env.fixture("A");
      Fixture b = env.fixture("B");
      Fixture c = env.fixture("C");
      EngineManager manager = env.catalogManager(a, b, c);
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      assertTrue(manager.switchEngineIfAvailable(0, true));
      a.awaitReady();
      occupied = a.engine.beginEngineModeReservation();
      assertTrue(occupied != null);
      if (toolRemoved) {
        env.saveCatalog("C");
      } else {
        env.saveCatalog("B", "C");
      }
      SwingUtilities.invokeAndWait(() -> refresh(manager));
      assertSame(a.engine, manager.engineList.get(0), "the rebuild waits for the primary");

      // 1 is the removed B, or C to a window that lists the saved entries.
      assertFalse(manager.switchEngineIfAvailable(1, false));
      assertNull(b.engine.benchmarkExecution());
      assertNull(Lizzie.leelaz2);

      env.saveCatalog("A", "C");
      SwingUtilities.invokeAndWait(() -> refresh(manager));
      assertTrue(manager.switchEngineIfAvailable(1, false), "the saved list is installed again");
      c.awaitReady();
      assertSame(c.engine, Lizzie.leelaz2);
      assertFalse(Files.exists(b.path.resolve("pid")));
    } finally {
      if (occupied != null) occupied.close();
    }
  }

  @Test
  void aRebuildThatEndedWithoutANewListOnlyKeepsRemovedEntriesFromStarting() throws Exception {
    try (Environment env = new Environment(directory)) {
      Fixture a = env.fixture("A");
      Fixture b = env.fixture("B");
      Fixture c = env.fixture("C");
      EngineManager manager = env.catalogManager(a, b, c);
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      assertTrue(manager.switchEngineIfAvailable(0, true));
      a.awaitReady();
      env.saveCatalog("C");
      // The rebuild of this manager installs no list, as when its preparation fails.
      SwingUtilities.invokeAndWait(() -> refresh(manager));
      assertSame(a.engine, manager.engineList.get(0));

      assertFalse(manager.switchEngineIfAvailable(1, false));
      assertNull(b.engine.benchmarkExecution());
      assertTrue(manager.switchEngineIfAvailable(2, false), "nothing is waited for");
      c.awaitReady();
    }
  }

  private static void refresh(EngineManager manager) {
    try {
      manager.refreshEngineCatalog();
    } catch (java.io.IOException failure) {
      throw new AssertionError(failure);
    }
  }

  private static final String CHILD =
      """
      #!/usr/bin/python3
      import os, sys, pathlib, select, time
      p = pathlib.Path(__file__).parent
      (p/'pid').write_text(str(os.getpid()))
      (p/'argv').write_text(repr(sys.argv))
      (p/'stdin').write_text('')
      if sys.argv[1] == 'gtp':
          for line in sys.stdin:
              with (p/'stdin').open('a') as f: f.write(line)
              words = line.split()
              ident = words.pop(0) if words and words[0].isdigit() else ''
              cmd = words[0] if words else ''
              answer = 'ControlledGTP' if cmd == 'name' else '1.0' if cmd == 'version' else ''
              if cmd == 'list_commands': answer = 'name\\nversion\\nlist_commands\\nkomi\\nboardsize\\nclear_board\\nplay\\nquit'
              print('=' + ident + ' ' + answer + '\\n', flush=True)
              if cmd == 'quit': break
          sys.exit(0)
      print('raw stdout: unrecognized progress', flush=True)
      print('raw stderr: loading', file=sys.stderr, flush=True)
      (p/'ready').touch()
      eof = False
      while True:
          readable, _, _ = select.select([0], [], [], 0.01)
          if readable:
              data = os.read(0, 4096)
              if data:
                  with (p/'stdin').open('ab') as f: f.write(data)
          c = p/'control'
          if not c.exists(): continue
          command = c.read_text()
          if not command: continue
          c.unlink()
          if command == 'checkpoint': (p/'checkpoint').touch()
          if command == 'eof':
              os.close(1)
              os.close(2)
              eof = True
              (p/'eof').touch()
          if command.startswith('exit '):
              if not eof:
                  print('final stdout', flush=True)
                  print('final stderr', file=sys.stderr, flush=True)
              sys.exit(int(command.split()[1]))
      """;

  private static final class Fixture {
    final Path path;
    final Leelaz engine;

    Fixture(Path path) throws Exception {
      this(path, true);
    }

    Fixture(Path path, boolean benchmark) throws Exception {
      this.path = Files.createDirectories(path);
      Path executable = Files.writeString(path.resolve("katago"), CHILD);
      assertTrue(executable.toFile().setExecutable(true));
      engine =
          new NamedEngine(
              "\""
                  + executable
                  + "\" "
                  + (benchmark ? "benchmark" : "gtp")
                  + " -model \"model with spaces.bin.gz\""
                  + " -threads 3 -override-config numSearchThreads=3,logDir=benchmark/value");
    }

    void command(String value) throws Exception {
      Files.writeString(path.resolve("control"), value);
    }

    void awaitFile(String name) throws Exception {
      await(() -> Files.exists(path.resolve(name)));
    }

    void awaitReady() throws Exception {
      awaitFile("ready");
    }

    boolean alive() throws Exception {
      Path pid = path.resolve("pid");
      return Files.exists(pid)
          && ProcessHandle.of(Long.parseLong(Files.readString(pid)))
              .map(ProcessHandle::isAlive)
              .orElse(false);
    }

    void reset() throws Exception {
      for (String name : List.of("ready", "pid", "eof", "control", "checkpoint"))
        Files.deleteIfExists(path.resolve(name));
    }
  }

  private static void await(BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
    assertTrue(condition.getAsBoolean(), "controlled process did not reach the requested boundary");
  }

  private static final class NamedEngine extends Leelaz {
    /** When set, names come from the saved catalog at the index, as in production. */
    private volatile List<EngineData> savedCatalog;

    private volatile Runnable afterQuit;

    NamedEngine(String command) throws java.io.IOException {
      super(command);
    }

    @Override
    public String getEngineName(int index) {
      List<EngineData> catalog = savedCatalog;
      if (catalog == null) return "Controlled KataGo";
      String name = index < 0 || index >= catalog.size() ? "" : catalog.get(index).name;
      oriEnginename = name;
      currentEnginename = name;
      return name;
    }

    @Override
    long engineStartupSynchronizationTimeoutMillis() {
      return isBenchmark() ? 1 : 3000;
    }

    @Override
    public void normalQuit() {
      super.normalQuit();
      Runnable action = afterQuit;
      afterQuit = null;
      if (action != null) action.run();
    }
  }

  private static final class QuietMenu extends Menu {
    @Override
    public void applyEngineSwitchUiState(EngineManager.EngineSwitchUiSnapshot snapshot) {}

    @Override
    public void toggleEngineMenuStatus(boolean isPondering, boolean isThinking) {}

    @Override
    public void updateMenuStatusForEngine() {}

    @Override
    public void updateEngineMenu() {}
  }

  private static final class RecordingConsole extends GtpConsolePane {
    StringBuffer output;

    private RecordingConsole() {
      super(null);
    }

    @Override
    public void addLine(String line) {
      output.append(line);
    }
  }

  private static final class QuietFrame extends LizzieFrame {
    @Override
    public void refresh() {}

    @Override
    public void reSetLoc() {}

    @Override
    public void resetTitle() {}

    @Override
    public boolean resetMovelistFrameandAnalysisFrame() {
      return false;
    }
  }

  private static final class Environment implements AutoCloseable {
    final Config oldConfig = Lizzie.config;
    final Leelaz oldPrimary = Lizzie.leelaz, oldSecondary = Lizzie.leelaz2;
    final EngineManager oldManager = Lizzie.engineManager;
    final Board oldBoard = Lizzie.board;
    final LizzieFrame oldFrame = Lizzie.frame;
    final Menu oldMenu = LizzieFrame.menu;
    final GtpConsolePane oldConsole = Lizzie.gtpConsole;
    final int oldWidth = Board.boardWidth, oldHeight = Board.boardHeight;
    final int oldIndex = EngineManager.currentEngineNo, oldIndex2 = EngineManager.currentEngineNo2;
    final boolean oldEmpty = EngineManager.isEmpty;
    final Path root;
    final RecordingConsole console;
    final List<Leelaz> engines = new ArrayList<>();
    final List<EngineData> savedCatalog = new java.util.concurrent.CopyOnWriteArrayList<>();
    final java.util.Map<String, EngineData> savedEntries = new java.util.HashMap<>();

    Environment(Path root) throws Exception {
      this.root = root;
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.extraMode = ExtraMode.Normal;
      Lizzie.config.fastChange = true;
      Lizzie.config.autoCheckEngineAlive = false;
      Lizzie.setPrimaryEngine(null);
      Lizzie.leelaz2 = null;
      Lizzie.frame = null;
      LizzieFrame.menu = null;
      Board.boardWidth = Board.boardHeight = 19;
      Zobrist.init();
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      Lizzie.board = board;
      Lizzie.frame = allocate(QuietFrame.class);
      console = allocate(RecordingConsole.class);
      console.output = new StringBuffer();
      Lizzie.gtpConsole = console;
      EngineManager.currentEngineNo = EngineManager.currentEngineNo2 = -1;
      EngineManager.isEmpty = true;
    }

    Fixture fixture(String name) throws Exception {
      Fixture fixture = new Fixture(root.resolve(name));
      engines.add(fixture.engine);
      return fixture;
    }

    EngineManager manager(Leelaz... catalog) {
      for (Leelaz engine : catalog) if (!engines.contains(engine)) engines.add(engine);
      EngineManager manager = new EngineManager(new ArrayList<>(List.of(catalog)));
      Lizzie.setEngineManager(manager);
      return manager;
    }

    /** A manager whose refresh reads saved entries named after each fixture directory. */
    EngineManager catalogManager(Fixture... fixtures) {
      List<Leelaz> catalog = new ArrayList<>();
      for (Fixture fixture : fixtures) {
        NamedEngine engine = (NamedEngine) fixture.engine;
        EngineData data = new EngineData();
        data.id = data.name = fixture.path.getFileName().toString();
        data.commands = engine.oriEngineCommand;
        data.width = engine.oriWidth;
        data.height = engine.oriHeight;
        data.ip = engine.ip;
        data.port = engine.port;
        data.userName = engine.userName;
        engine.savedEntryId = data.id;
        engine.savedCatalog = savedCatalog;
        savedEntries.put(data.id, data);
        savedCatalog.add(data);
        catalog.add(engine);
        // Catalog creation names each entry from its saved slot.
        engine.getEngineName(catalog.size() - 1);
      }
      EngineManager manager =
          new EngineManager(catalog) {
            @Override
            protected ArrayList<EngineData> loadEngineCatalogSnapshot() {
              return new ArrayList<>(savedCatalog);
            }

            /** The first step of a rebuild, which an occupied primary refuses. */
            @Override
            protected boolean rebuildEngines() {
              return killAllEngines();
            }

            @Override
            protected void showForegroundEngineLeaseInUse() {}
          };
      Lizzie.setEngineManager(manager);
      return manager;
    }

    void saveCatalog(String... ids) {
      List<EngineData> next = new ArrayList<>();
      for (String id : ids) next.add(savedEntries.get(id));
      savedCatalog.clear();
      savedCatalog.addAll(next);
    }

    @Override
    public void close() throws Exception {
      try {
        for (Leelaz engine : engines) {
          engine.cancelBenchmark();
          if (engine.benchmarkExecution() != null)
            engine.benchmarkExecution().completion().get(5, TimeUnit.SECONDS);
          else if (engine.isStarted()) engine.forceQuit();
        }
        SwingUtilities.invokeAndWait(() -> {});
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
  }

  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
  }
}
