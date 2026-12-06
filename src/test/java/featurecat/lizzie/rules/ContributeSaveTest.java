package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.ContributeEngine;
import featurecat.lizzie.analysis.ContributeGameInfo;
import featurecat.lizzie.analysis.ContributeMoveInfo;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.SgfSaveCoordinator;
import featurecat.lizzie.gui.SgfSaveTestSupport;
import featurecat.lizzie.logging.DiagnosticBundleExporter;
import featurecat.lizzie.logging.DiagnosticBundleRequest;
import featurecat.lizzie.logging.LoggingLimits;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.LoggingStatus;
import featurecat.lizzie.logging.SharedDiagnosticLogs;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real contribution capture/write/completion; only watched-game rendering is substituted. */
class ContributeSaveTest {
  @TempDir Path directory;
  private RulesLayerTestHarness rules;
  private ProjectionEngine engine;
  private ArrayList<ContributeGameInfo> games;
  private Path outputDirectory;

  @BeforeEach
  void prepare() throws Exception {
    rules = RulesLayerTestHarness.open();
    engine = RulesLayerTestHarness.allocate(ProjectionEngine.class);
    games = new ArrayList<>();
    set(engine, "contributeGames", games);
    String stamp = directory.getFileName().toString();
    set(engine, "timeStamp", stamp);
    outputDirectory = Path.of("").toAbsolutePath().resolve("ContributeGames").resolve(stamp);
    assertFalse(Files.exists(outputDirectory));
    Lizzie.frame.contributeEngine = engine;
    engine.watchingGameIndex = 0;
  }

  @AfterEach
  void restore() throws Exception {
    try {
      SgfSaveTestSupport.awaitPending();
    } finally {
      rules.close();
      if (Files.isDirectory(outputDirectory)) {
        try (var files = Files.walk(outputDirectory)) {
          for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
      } else {
        Files.deleteIfExists(outputDirectory);
      }
    }
  }

  @Test
  void largeBatchWaitsForDiskAndRestoresTheWatchedGameWhileSavingFrozenSnapshots() throws Exception {
    for (int i = 0; i < 20; i++) games.add(game(i, true));
    watch(games.get(0));
    SwingUtilities.invokeAndWait(() -> Lizzie.board.goToMoveNumber(1));
    CompletableFuture<Void> batch;
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(engine::saveAllGames);
      batch = batchCompletion();
      SwingUtilities.invokeAndWait(() -> {
        engine.saveAllGames();
        assertSame(games.get(0), get(engine, "currentWatchGame"));
        assertEquals(1, Lizzie.board.getCurrentMovenumber());
        Lizzie.board.getHistory().getStart().getData().comment = "edited after capture";
      });
      assertSame(batch, batchCompletion(), "repeated Save All must share its active batch");
      assertFalse(batch.isDone());
      assertFalse(SgfSaveCoordinator.pendingSaves().isDone());
      assertFalse(Files.exists(outputDirectory), "directory creation belongs to the save worker");
      assertTrue(games.stream().noneMatch(game -> game.saved));
      blocked.release();
      batch.get(10, TimeUnit.SECONDS);
    }

    try (var files = Files.list(outputDirectory)) {
      List<Path> saved = files.toList();
      assertEquals(20, saved.size(), "batch size must not overflow the bounded worker queue");
      for (ContributeGameInfo game : games) {
        String sgf = Files.readString(target(game));
        assertTrue(sgf.contains("C[" + game.gameId + "]"), sgf);
        assertFalse(sgf.contains("edited after capture"), sgf);
        assertTrue(game.saved);
      }
    }
  }

  @Test
  void automaticSaveCoalescesPendingWritesAndPublishesSavedOnlyAfterCommit() throws Exception {
    ContributeGameInfo game = game(0, true);
    games.add(game);
    watch(game);
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> saveOne(game));
      Object pending = get(engine, "pendingGameSaves");
      SwingUtilities.invokeAndWait(() -> {
        saveOne(game);
        Lizzie.board.getHistory().getStart().getData().comment = "later board";
      });
      assertEquals(1, ((Map<?, ?>) pending).size());
      assertFalse(game.saved);
      assertFalse(Files.exists(outputDirectory));
      blocked.release();
    }
    assertTrue(game.saved);
    String sgf = Files.readString(target(game));
    assertTrue(sgf.contains("C[game-0]"));
    assertFalse(sgf.contains("later board"));
  }

  @Test
  void failedBatchWriteDoesNotMarkTheGameSavedAndCanRetry() throws Exception {
    ContributeGameInfo game = game(0, true);
    games.add(game);
    watch(game);
    Files.createDirectories(outputDirectory.getParent());
    Files.writeString(outputDirectory, "unrelated file");

    SwingUtilities.invokeAndWait(engine::saveAllGames);
    assertThrows(ExecutionException.class, () -> batchCompletion().get(5, TimeUnit.SECONDS));
    SgfSaveTestSupport.awaitPending();
    assertFalse(game.saved);
    assertEquals("unrelated file", Files.readString(outputDirectory));

    Files.delete(outputDirectory);
    SwingUtilities.invokeAndWait(engine::saveAllGames);
    batchCompletion().get(5, TimeUnit.SECONDS);
    assertTrue(game.saved);
    assertTrue(Files.readString(target(game)).contains("C[game-0]"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void saveFailureDisclosureUsesTheGameSourceCapturedBeforeTheWrite(boolean ssh) throws Exception {
    String gameId = "OpaqueGame7R";
    String black = "OpaqueBlack8S";
    String white = "OpaqueWhite9T";
    List<String> remoteText = List.of(gameId, black, white);
    LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
    LoggingRuntime runtime = LoggingRuntime.initialize(
        new WorkDirectoryResolution(directory, List.of()),
        new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    List<ClockMark> clock = new ArrayList<>(List.of(ClockMark.now("runtime-started")));
    try {
      set(engine, "useJavaSSH", ssh);
      set(engine, "engineCommand", "katago contribute");
      JSONObject response = new JSONObject()
          .put("gameId", gameId)
          .put("blackPlayer", black)
          .put("whitePlayer", white)
          .put("boardXSize", 5)
          .put("boardYSize", 5)
          .put("rules", new JSONObject().put("komi", 7.5))
          .put("initialStones", new JSONArray())
          .put("moves", new JSONArray())
          .put("move", new JSONArray(List.of("B", "A5")))
          .put("moveInfos", new JSONArray());
      assertTrue(engine.getJsonGameInfo(response, games, new ArrayList<>()));
      ContributeGameInfo game = games.get(0);
      assertEquals(ssh, game.sshSource);
      game.complete = true;
      game.gameResult = "B+R";
      watch(game);
      // A real filesystem conflict makes the writer's exception quote the captured target.
      Files.createDirectories(target(game));
      FileSystemException writeFailure;
      try (var blocked = SgfSaveTestSupport.blockWorker()) {
        SwingUtilities.invokeAndWait(engine::saveAllGames);
        CompletableFuture<Void> completion = batchCompletion();
        SwingUtilities.invokeAndWait(() -> {
          // A later connection policy cannot change disclosure for an admitted disk operation.
          set(engine, "useJavaSSH", !ssh);
          set(engine, "engineCommand", ssh ? "local-engine contribute" : "ssh synthetic.invalid command");
        });
        blocked.release();
        ExecutionException failure =
            assertThrows(ExecutionException.class, () -> completion.get(5, TimeUnit.SECONDS));
        writeFailure = assertInstanceOf(FileSystemException.class, failure.getCause());
      }
      SgfSaveTestSupport.awaitPending();
      assertFalse(game.saved);
      assertTrue(Files.isDirectory(target(game)), "the unrelated target directory must survive");
      Files.delete(target(game));
      SwingUtilities.invokeAndWait(engine::saveAllGames);
      batchCompletion().get(5, TimeUnit.SECONDS);
      assertTrue(game.saved);
      String saved = Files.readString(target(game));
      for (String value : remoteText) assertTrue(saved.contains(value), "the SGF itself is unchanged");
      // The export copies only what the writer has put on disk. Its own short wait is covered by
      // DiagnosticBundleExporterTest; here a slow writer gets the shared 10 seconds. A writer
      // still busy after that is not a failure yet: the export reports it as unwrittenRecords.
      boolean writerIdle = SharedDiagnosticLogs.awaitWriters(runtime);
      clock.add(ClockMark.now(writerIdle ? "writer-idle" : "writer-still-busy"));
      clock.add(ClockMark.now("request"));
      // How much the queued writer had put on disk: the export copies only what it can read.
      long appLogBytesAtRequest = sizeOrMinusOne(directory.resolve("logs/app.log"));
      var request = new DiagnosticBundleRequest(runtime, Set.of(), new JSONObject(), null, "test");
      Path zip = new DiagnosticBundleExporter(directory.resolve("exports")).export(request);
      clock.add(ClockMark.now("exported"));
      String persisted = Files.readString(directory.resolve("logs/app.log"));
      Map<String, byte[]> bundle = new LinkedHashMap<>();
      try (var archive = new java.util.zip.ZipFile(zip.toFile())) {
        var entries = archive.entries();
        while (entries.hasMoreElements()) {
          var entry = entries.nextElement();
          try (var input = archive.getInputStream(entry)) {
            bundle.put(entry.getName(), input.readAllBytes());
          }
        }
      }
      Supplier<String> exportState =
          () -> exportState(runtime, clock, appLogBytesAtRequest, bundle);
      // Without this event on disk the SSH checks below would prove nothing.
      assertTrue(persisted.contains("Could not save contribution SGF:"),
          () -> "the save failure must be on disk after the export; read "
              + persisted.getBytes(StandardCharsets.UTF_8).length + " bytes then\n"
              + exportState.get());
      for (String value : remoteText) {
        if (ssh) assertFalse(persisted.contains(value), "the writer must protect SSH-derived paths");
        else assertTrue(persisted.contains(value), "visible local diagnostics retain the path");
      }
      boolean recorded = false;
      for (var entry : bundle.entrySet()) {
        String content = new String(entry.getValue(), StandardCharsets.UTF_8);
        if (ssh) {
          for (String value : remoteText) {
            assertFalse(content.contains(value), () -> entry.getKey() + "\n" + exportState.get());
          }
        }
        if (entry.getKey().equals("logs/lizzie/app.log")) {
          recorded = content.contains("Could not save contribution SGF:");
          if (ssh) {
            assertTrue(content.contains("Could not save contribution SGF: error="
                + writeFailure.getClass().getSimpleName()), () -> content + "\n" + exportState.get());
          } else {
            String stackHeader = content.lines()
                .dropWhile(line -> !line.contains("Could not save contribution SGF:"))
                .skip(1).findFirst().orElse("");
            assertTrue(stackHeader.startsWith(writeFailure.getClass().getName() + ":"),
                () -> content + "\n" + exportState.get());
          }
        }
      }
      assertTrue(recorded, () -> "the failure event must survive export in both disclosure modes\n"
          + exportState.get());
    } finally {
      runtime.shutdown();
    }
  }

  @Test
  void interactiveSaveOfWatchedGameKeepsPlayerNamesInSgfAndOutOfSaveDiagnostics()
      throws Exception {
    ContributeGameInfo game = game(0, false);
    game.blackPlayer = "WatchBlack7Q";
    game.whitePlayer = "WatchWhite8R";
    game.moveList.clear();
    game.sshSource = true;
    var watched = RulesLayerTestHarness.allocate(ContributeEngine.class);
    var previousFile = LizzieFrame.curFile;
    LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
    LoggingRuntime runtime = LoggingRuntime.initialize(
        new WorkDirectoryResolution(directory, List.of()),
        new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    try {
      SwingUtilities.invokeAndWait(() -> watched.setGameToBoard(game, 0, true));
      String name = Lizzie.board.getHistory().getGameInfo().getSaveFileName();
      assertEquals(game.blackPlayer + "_Vs_" + game.whitePlayer, name);
      Path target = directory.resolve(name + "_20261202120000.sgf");
      Lizzie.config.persisted =
          new JSONObject().put("filesystem", new JSONObject().put("last-folder", directory.toString()));
      Lizzie.config.showReplaceFileHint = false;
      // Both interactive save commands submit the chosen target through captureAndSave.
      LizzieFrame.curFile = target.toFile();
      SwingUtilities.invokeAndWait(Lizzie.frame::saveOriFile);
      SgfSaveTestSupport.awaitPending();
      String saved = Files.readString(target);
      assertTrue(saved.contains("PB[" + game.blackPlayer + "]"), saved);
      assertTrue(saved.contains("PW[" + game.whitePlayer + "]"), saved);

      // The chosen filename can outlive its original board and a failed replacement quotes it.
      Files.delete(target);
      Files.createDirectory(target);
      SwingUtilities.invokeAndWait(() -> {
        Lizzie.board.setHistory(SGFParser.parseSgf("(;SZ[5])", true));
        Lizzie.frame.saveOriFile();
      });
      SgfSaveTestSupport.awaitPending();
      assertTrue(Files.isDirectory(target));
    } finally {
      LizzieFrame.curFile = previousFile;
      runtime.shutdown();
    }
    String persisted = Files.readString(directory.resolve("logs/app.log"));
    assertTrue(persisted.contains("sgf operation=save outcome=ok"), persisted);
    assertTrue(persisted.contains("sgf operation=save outcome=failed"), persisted);
    assertFalse(persisted.contains(game.blackPlayer), persisted);
    assertFalse(persisted.contains(game.whitePlayer), persisted);
  }

  @Test
  void retiredSessionStillWritesItsSnapshotWithoutPublishingItsSavedState() throws Exception {
    ContributeGameInfo game = game(0, true);
    games.add(game);
    watch(game);
    ContributeEngine replacement = RulesLayerTestHarness.allocate(ContributeEngine.class);
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(engine::saveAllGames);
      CompletableFuture<Void> batch = batchCompletion();
      SwingUtilities.invokeAndWait(() -> Lizzie.frame.contributeEngine = replacement);
      blocked.release();
      batch.get(5, TimeUnit.SECONDS);
    }
    assertSame(replacement, Lizzie.frame.contributeEngine);
    assertFalse(game.saved);
    assertTrue(Files.readString(target(game)).contains("C[game-0]"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void queuedSaveFromRetiredSessionDoesNotReplayGamesOntoNewBoard(boolean batch) throws Exception {
    games.add(game(0, true));
    games.add(game(1, true));
    watch(games.get(0));
    ContributeEngine replacement = RulesLayerTestHarness.allocate(ContributeEngine.class);
    BoardHistoryList replacementHistory = SGFParser.parseSgf("(;SZ[5]C[new session])", true);

    SwingUtilities.invokeAndWait(() -> {
      FutureTask<Void> request = new FutureTask<>(() -> {
        // The real watch thread can request an automatic save while holding this monitor.
        synchronized (engine) {
          if (batch) engine.saveAllGames();
          else saveOne(games.get(1));
        }
        return null;
      });
      Thread caller = new Thread(request, "contribution-save-caller");
      caller.setDaemon(true);
      caller.start();
      try {
        request.get(5, TimeUnit.SECONDS);
      } catch (Exception failure) {
        throw new AssertionError("background save must not wait for the event thread", failure);
      }
      // Retire the old session before its queued capture gets an opportunity to run.
      Lizzie.frame.contributeEngine = replacement;
      Lizzie.board.setHistory(replacementHistory);
    });
    SgfSaveTestSupport.awaitPending();

    assertSame(replacementHistory, Lizzie.board.getHistory());
    assertSame(replacement, Lizzie.frame.contributeEngine);
    assertNull(get(engine, "allGamesSave"));
    assertNull(get(engine, "pendingGameSaves"));
    assertFalse(Files.exists(outputDirectory));
  }

  @Test
  void gameFinishingDuringPartialSaveGetsAFreshCompletedAutomaticSave() throws Exception {
    ContributeGameInfo game = game(0, false);
    games.add(game);
    watch(game);
    Lizzie.config.contributeAutoSave = true;
    Path partialTarget = target(game);
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(engine::saveAllGames);
      CompletableFuture<Void> partial = batchCompletion();
      SwingUtilities.invokeAndWait(() -> {
        // Finished-game output adds the last move and updates the game/view result, without
        // rebuilding the watched board or replacing its previously empty GameInfo result.
        game.complete = true;
        Lizzie.board.getHistory().place(1, 1, Stone.WHITE, false, false, true);
        game.gameResult = "B+R";
        assertEquals("", Lizzie.board.getHistory().getGameInfo().getResult());
      });
      assertFalse(game.saved);
      blocked.release();
      partial.get(5, TimeUnit.SECONDS);
    }
    assertTrue(Files.readString(partialTarget).contains(";B[aa]"));
    String completed = Files.readString(target(game));
    assertTrue(completed.contains(";W[bb]"), completed);
    assertTrue(completed.contains("RE[B+R]"), completed);
    assertTrue(game.saved, "the partial snapshot must not suppress the completed-game save");
  }

  private void watch(ContributeGameInfo game) throws Exception {
    SwingUtilities.invokeAndWait(() -> engine.setGameToBoard(game, 0, true));
  }

  private static ContributeGameInfo game(int index, boolean complete) {
    ContributeGameInfo game = new ContributeGameInfo();
    game.gameId = "game-" + index;
    game.blackPlayer = "black-" + index;
    game.whitePlayer = "white-" + index;
    game.complete = complete;
    game.gameResult = complete ? "W+R" : "";
    game.sizeX = game.sizeY = 5;
    game.rules = new JSONObject();
    game.initMoveList = new ArrayList<>();
    game.moveList = new ArrayList<>(List.of(new ContributeMoveInfo(), new ContributeMoveInfo()));
    return game;
  }

  private Path target(ContributeGameInfo game) {
    return outputDirectory.resolve((games.indexOf(game) + 1) + "_" + game.gameId + "_"
        + game.blackPlayer + "_VS_" + game.whitePlayer + "(" + game.gameResult + ").sgf");
  }

  @SuppressWarnings("unchecked")
  private CompletableFuture<Void> batchCompletion() {
    return (CompletableFuture<Void>) get(engine, "allGamesSave");
  }

  private void saveOne(ContributeGameInfo game) {
    try {
      Method save = ContributeEngine.class.getDeclaredMethod(
          "saveGame", ContributeGameInfo.class, int.class);
      save.setAccessible(true);
      save.invoke(engine, game, games.indexOf(game));
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** A wall-clock reading paired with the monotonic clock, so a step of the wall clock shows. */
  private record ClockMark(String point, Instant wall, long nanos) {
    static ClockMark now(String point) {
      return new ClockMark(point, Instant.now(), System.nanoTime());
    }
  }

  /**
   * Why the bundle's copy of the application log differs from the disk. The exporter writes an
   * empty entry both when it cannot read the log and when every record is filtered out, so this
   * reports what tells those apart: the clock at each step (records stamped after the manifest's
   * captureTime are left out), the manifest's account of the source (bytes scanned, read errors,
   * records excluded by session or proof), the bundle's entries and the log files as they are now.
   */
  private String exportState(
      LoggingRuntime runtime, List<ClockMark> clock, long appLogBytesAtRequest,
      Map<String, byte[]> bundle) {
    StringBuilder state = new StringBuilder("--- export state, zone ")
        .append(ZoneId.systemDefault()).append('\n');
    ClockMark first = clock.get(0);
    for (ClockMark mark : clock) {
      state.append(mark.point()).append(" wall=").append(mark.wall())
          .append(" wallSinceStart=").append(Duration.between(first.wall(), mark.wall()).toMillis())
          .append("ms monotonicSinceStart=")
          .append(TimeUnit.NANOSECONDS.toMillis(mark.nanos() - first.nanos())).append("ms\n");
    }
    state.append("logs/app.log size before the request=").append(appLogBytesAtRequest).append('\n');
    LoggingStatus status = runtime.status();
    state.append("logging persistenceEnabled=").append(status.persistenceEnabled());
    for (LoggingStatus.StreamStatus stream : status.streams()) {
      state.append(' ').append(stream.stream()).append("(reason=").append(stream.reason())
          .append(" dropped=").append(stream.droppedCount())
          .append(" recovered=").append(stream.recovered()).append(')');
    }
    state.append('\n');
    byte[] manifest = bundle.get("manifest.json");
    if (manifest == null) {
      state.append("manifest.json missing\n");
    } else {
      try {
        JSONObject json = new JSONObject(new String(manifest, StandardCharsets.UTF_8));
        JSONObject sources = json.optJSONObject("sources");
        // The other sources are other files; keep the one this test reads.
        json.put("sources", new JSONObject().put("lizzie-app",
            sources == null ? JSONObject.NULL : sources.opt("lizzie-app")));
        state.append("manifest ").append(json).append('\n');
      } catch (RuntimeException e) {
        state.append("manifest unreadable: ").append(e).append('\n');
      }
    }
    state.append("bundle entries:\n");
    bundle.forEach((name, bytes) ->
        state.append("  ").append(name).append(' ').append(bytes.length).append('\n'));
    try (Stream<Path> files = Files.walk(directory.resolve("logs"))) {
      for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
        byte[] bytes = Files.readAllBytes(file);
        String text = new String(bytes, StandardCharsets.UTF_8);
        int failure = text.indexOf("Could not save contribution SGF:");
        state.append("--- ").append(directory.relativize(file))
            .append(" read=").append(bytes.length)
            .append(" attributeSize=").append(sizeOrMinusOne(file))
            .append(" saveFailureAtByte=").append(failure < 0 ? -1
                : text.substring(0, failure).getBytes(StandardCharsets.UTF_8).length)
            .append('\n')
            .append(text, Math.max(0, text.length() - 8_000), text.length()).append('\n');
      }
    } catch (IOException | RuntimeException e) {
      state.append("logs unavailable: ").append(e).append('\n');
    }
    return state.toString();
  }

  private static long sizeOrMinusOne(Path file) {
    try {
      return Files.size(file);
    } catch (IOException e) {
      return -1;
    }
  }

  private static Object get(Object target, String name) {
    try {
      Field field = ContributeEngine.class.getDeclaredField(name);
      field.setAccessible(true);
      return field.get(target);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static void set(Object target, String name, Object value) {
    try {
      Field field = ContributeEngine.class.getDeclaredField(name);
      field.setAccessible(true);
      field.set(target, value);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static final class ProjectionEngine extends ContributeEngine {
    @Override
    public synchronized void setGameToBoard(ContributeGameInfo game, int index, boolean saveGame) {
      assertTrue(SwingUtilities.isEventDispatchThread());
      set(this, "currentWatchGame", game);
      String sgf = "(;SZ[5]PB[" + game.blackPlayer + "]PW[" + game.whitePlayer + "]RE["
          + game.gameResult + "]C[" + game.gameId + "];B[aa]"
          + (game.complete ? ";W[bb]" : "") + ")";
      Lizzie.board.setHistory(SGFParser.parseSgf(sgf, true));
    }
  }
}
