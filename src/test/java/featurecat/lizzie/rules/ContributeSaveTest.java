package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.ContributeEngine;
import featurecat.lizzie.analysis.ContributeGameInfo;
import featurecat.lizzie.analysis.ContributeMoveInfo;
import featurecat.lizzie.analysis.GameInfo;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.gui.ContributeView;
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
import featurecat.lizzie.util.OsPlatform;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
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
import java.util.concurrent.atomic.AtomicInteger;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises contribution history capture, queued writes and completion on the EDT. */
class ContributeSaveTest {
  @TempDir Path directory;
  private RulesLayerTestHarness rules;
  private ContributeEngine engine;
  private ArrayList<ContributeGameInfo> games;
  private Path outputDirectory;

  @BeforeEach
  void prepare() throws Exception {
    rules = RulesLayerTestHarness.open();
    engine = RulesLayerTestHarness.allocate(ContributeEngine.class);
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
  void resultIsTheDecodedRootPropertyOfTheGame() {
    assertEquals("", SGFParser.parseResult("(;GM[1]SZ[19])"));
    assertEquals("", SGFParser.parseResult("(;C[text RE[B+R\\]];B[aa]C[end])"));
    assertEquals("", SGFParser.parseResult("(;GM[1];B[aa]RE[B+R])"));
    assertEquals("custom]result longer than twenty characters",
        SGFParser.parseResult("(;RE[custom\\]result longer than twenty characters]SZ[19])"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void derivedSaveNameIsASingleComponentAndPreservesSgfMetadata(boolean batch) throws Exception {
    ContributeGameInfo game = game(0, true);
    game.sshSource = true;
    game.gameId = "group/id";
    game.blackPlayer = "black/team";
    game.whitePlayer = "white:team";
    game.gameResult = "custom/result";
    games.add(game);
    watch(game);
    SwingUtilities.invokeAndWait(() -> {
      if (batch) engine.saveAllGames();
      else saveOne(game);
    });
    SgfSaveTestSupport.awaitPending();
    Path target = outputDirectory.resolve("1_group_id_black_team_VS_white_team(custom_result).sgf");
    String saved = Files.readString(target);
    assertTrue(saved.contains("PB[black/team]"));
    assertTrue(saved.contains("PW[white:team]"));
    assertTrue(saved.contains("RE[custom/result]"));
    assertTrue(game.saved);
    try (var children = Files.list(outputDirectory)) {
      assertEquals(List.of(target), children.toList());
    }
  }

  @Test
  void detachedRatingGameStoresTheModelThatAnalyzedEachMove() throws Exception {
    var game = game(0, true);
    game.isRatingGame = true;
    games.add(game);
    for (var move : game.moveList) {
      var candidate = new MoveData();
      candidate.coordinate = move.isBlack ? "A5" : "B4";
      candidate.variation = List.of(candidate.coordinate);
      candidate.playouts = 24;
      candidate.isKataData = true;
      move.candidates = new ArrayList<>(List.of(candidate));
    }
    SwingUtilities.invokeAndWait(() -> saveOne(game));
    SgfSaveTestSupport.awaitPending();
    String saved = Files.readString(target(game));
    assertTrue(saved.contains("LZOP[" + game.blackPlayer + " "), saved);
    assertTrue(saved.contains("LZ[" + game.whitePlayer + " "), saved);
    var root = SGFParser.parseSgf(saved, true).getStart();
    assertEquals(game.blackPlayer, root.getData().engineName);
    assertEquals(game.whitePlayer, root.next().orElseThrow().getData().engineName);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void detachedGameReplaysSelfCaptureUnderItsOwnRules(boolean editorNoCapture) throws Exception {
    var game = game(0, true);
    games.add(game);
    game.rules.put("suicide", true);
    game.moveList.clear();
    // Black B5 connects to A5, removing both black stones from the top left.
    int[][] points = {{0, 0}, {0, 1}, {4, 4}, {1, 1}, {4, 3}, {2, 0}, {1, 0}};
    for (int i = 0; i < points.length; i++) {
      var move = new ContributeMoveInfo();
      move.isBlack = i % 2 == 0;
      move.pos = points[i];
      game.moveList.add(move);
    }
    Lizzie.config.noCapture = editorNoCapture;
    SwingUtilities.invokeAndWait(() -> saveOne(game));
    SgfSaveTestSupport.awaitPending();
    String saved = Files.readString(target(game));
    assertTrue(saved.contains(";B[ba]"), saved);
    var finalPosition = SGFParser.parseSgf(saved, true).getMainEnd().getData();
    assertEquals(points.length, finalPosition.moveNumber);
    assertEquals(2, finalPosition.whiteCaptures);
    assertEquals(Stone.EMPTY, finalPosition.stones[finalPosition.zobrist.index(0, 0)]);
    assertEquals(Stone.EMPTY, finalPosition.stones[finalPosition.zobrist.index(1, 0)]);
  }

  @ParameterizedTest
  @CsvSource({"false,false", "true,false", "true,true"})
  void unresolvedContributionLeavesTheWriterAvailableAndPreservesOverwriteOrder(
      boolean batch, boolean normalizeName) throws Exception {
    var game = game(0, true);
    // The 60-code-point reservation limit falls between marks that reorder under normalization.
    if (normalizeName) game.gameId = "a".repeat(56) + "e\u0315\u0300";
    games.add(game);
    var lookup = holdResult(game);
    Path original = target(game);
    Path manual = normalizeName ? original.resolveSibling(
        Normalizer.normalize(original.getFileName().toString(), Normalizer.Form.NFC)) : original;
    Path unrelated = outputDirectory.resolve("local.sgf");
    String edited = "(;SZ[5]C[later explicit save])";
    CompletableFuture<Void> shutdown;
    try {
      SwingUtilities.invokeAndWait(() -> {
        if (batch) engine.saveAllGames();
        else saveOne(game);
      });
      shutdown = SgfSaveCoordinator.pendingSaves();
      assertFalse(shutdown.isDone());
      // A same-file overwrite must wait, but it cannot block later writes to other files.
      var overwrite = SgfSaveCoordinator.saveCaptured(manual, edited, () -> true, path -> {}, error -> {});
      var local = SgfSaveCoordinator.saveCaptured(unrelated, edited,
          () -> true, path -> {}, error -> {});
      assertEquals(edited, Files.readString(local.get(3, TimeUnit.SECONDS)));
      assertFalse(shutdown.isDone());
      assertFalse(overwrite.isDone());
      assertFalse(Files.exists(original));
    } finally {
      lookup.complete(game.gameResult);
    }
    shutdown.get(5, TimeUnit.SECONDS);
    SgfSaveTestSupport.awaitPending();
    assertTrue(game.saved);
    assertEquals(edited, Files.readString(manual));
    assertTrue(Files.isRegularFile(original));
  }

  @Test
  void laterEditSurvivesAnUnresolvedFirstGameInSaveAll() throws Exception {
    var first = game(0, true);
    var second = game(1, true);
    games.add(first);
    games.add(second);
    var lookup = holdResult(first);
    String edited = "(;SZ[5]C[edited after Save All])";
    CompletableFuture<Void> batch;
    try {
      SwingUtilities.invokeAndWait(engine::saveAllGames);
      batch = batchCompletion();
      var manual = SgfSaveCoordinator.saveCaptured(target(second), edited,
          () -> true, path -> {}, error -> {});
      assertEquals(edited, Files.readString(manual.get(3, TimeUnit.SECONDS)));
      assertFalse(batch.isDone());
    } finally {
      lookup.complete(first.gameResult);
    }
    batch.get(5, TimeUnit.SECONDS);
    assertEquals(first.gameResult, SGFParser.parseResult(Files.readString(target(first))));
    assertEquals(edited, Files.readString(target(second)));
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
  void savingThroughShortNamePreservesManualEditAndLongFileName() throws Exception {
    var game = game(0, true);
    games.add(game);
    watch(game);
    Path file = target(game);
    Files.createDirectories(file.getParent());
    Files.writeString(file, "(;C[existing])");
    char[] buffer = new char[32768];
    int length = com.sun.jna.platform.win32.Kernel32.INSTANCE.GetShortPathName(
        file.toString(), buffer, buffer.length);
    assertTrue(length > 0 && length < buffer.length);
    Path shortName = file.resolveSibling(Path.of(new String(buffer, 0, length)).getFileName());
    org.junit.jupiter.api.Assumptions.assumeFalse(shortName.equals(file), "volume has no short filename");
    assertTrue(Files.isSameFile(file, shortName));

    var previous = LizzieFrame.curFile;
    var lookup = holdResult(game);
    try {
      Lizzie.config.persisted = new JSONObject().put("filesystem", new JSONObject());
      Lizzie.config.showReplaceFileHint = false;
      SwingUtilities.invokeAndWait(() -> {
        engine.saveAllGames();
        Lizzie.board.getHistory().getStart().getData().comment = "later manual edit";
        LizzieFrame.curFile = shortName.toFile();
        Lizzie.frame.saveOriFile();
      });
      SgfSaveCoordinator.saveCaptured(directory.resolve("independent.sgf"), "(;)", () -> true,
          path -> {}, error -> {}).get(3, TimeUnit.SECONDS);
      assertFalse(batchCompletion().isDone());
      lookup.complete(game.gameResult);
      SgfSaveTestSupport.awaitPending();
      assertTrue(Files.readString(file).contains("C[later manual edit]"));
      assertEquals(file.toFile(), LizzieFrame.curFile);
      try (var files = Files.list(file.getParent())) {
        assertEquals(List.of(file), files.toList());
      }
    } finally {
      lookup.complete(game.gameResult);
      SgfSaveTestSupport.awaitPending();
      LizzieFrame.curFile = previous;
    }
  }

  @Test
  void saveThroughDirectoryAliasPreservesManualEditAndNewerFileSelection() throws Exception {
    var game = game(0, true);
    games.add(game);
    watch(game);
    var lookup = holdResult(game);
    Path first = target(game);
    Files.createDirectories(outputDirectory);
    Path alias = directory.resolve("linked-games");
    if (OsPlatform.isWindows()) {
      Process junction = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
          alias.toString(), outputDirectory.toString()).start();
      assertEquals(0, junction.waitFor());
    } else {
      Files.createSymbolicLink(alias, outputDirectory);
    }
    Path second = directory.resolve("current.sgf");
    var previousFile = LizzieFrame.curFile;
    var filesystem = new JSONObject();
    Lizzie.config.persisted = new JSONObject().put("filesystem", filesystem);
    Lizzie.config.showReplaceFileHint = false;
    try {
      SwingUtilities.invokeAndWait(() -> {
        saveOne(game);
        Lizzie.board.getHistory().getStart().getData().comment = "later manual edit";
        LizzieFrame.curFile = alias.resolve(first.getFileName()).toFile();
        Lizzie.frame.saveOriFile();
        LizzieFrame.curFile = second.toFile();
        Lizzie.frame.saveOriFile();
      });
      // This ready write completes after the independent interactive save's UI publication.
      SgfSaveCoordinator.saveCaptured(directory.resolve("next.sgf"), "(;)", () -> true,
          path -> {}, error -> {}).get(3, TimeUnit.SECONDS);
      assertTrue(Files.isRegularFile(second));
      assertFalse(Files.exists(first));
      lookup.complete(game.gameResult);
      SgfSaveTestSupport.awaitPending();
      assertTrue(Files.readString(first).contains("C[later manual edit]"));
      assertEquals(second.toFile(), LizzieFrame.curFile);
      assertEquals(directory.toString(), filesystem.getString("last-folder"));
    } finally {
      lookup.complete(game.gameResult);
      SgfSaveTestSupport.awaitPending();
      LizzieFrame.curFile = previousFile;
      Files.delete(alias);
    }
  }

  private static CompletableFuture<String> holdResult(ContributeGameInfo game) throws Exception {
    var lookup = new CompletableFuture<String>();
    Field pendingResult = ContributeGameInfo.class.getDeclaredField("pendingResult");
    pendingResult.setAccessible(true);
    pendingResult.set(game, lookup);
    return lookup;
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
      // Even a batch larger than the queue must leave capacity and disk time for other saves.
      var batchStillWriting = new CompletableFuture<Boolean>();
      var independent = SgfSaveCoordinator.saveCaptured(directory.resolve("other.sgf"), "(;)",
          () -> true, path -> batchStillWriting.complete(!batch.isDone()), error -> {});
      blocked.release();
      assertEquals("(;)", Files.readString(independent.get(5, TimeUnit.SECONDS)));
      assertTrue(batchStillWriting.get(5, TimeUnit.SECONDS));
      batch.get(10, TimeUnit.SECONDS);
    }

    try (var files = Files.list(outputDirectory)) {
      List<Path> saved = files.toList();
      assertEquals(20, saved.size(), "batch size must not overflow the bounded worker queue");
      for (ContributeGameInfo game : games) {
        String sgf = Files.readString(target(game));
        assertTrue(sgf.contains("PB[" + game.blackPlayer + "]"), sgf);
        assertTrue(sgf.contains(";B[aa]") && sgf.contains(";W[bb]"), sgf);
        if (game == games.get(0)) assertTrue(sgf.contains("C[" + game.gameId + "]"), sgf);
        assertFalse(sgf.contains("edited after capture"), sgf);
        assertTrue(game.saved);
      }
    }
  }

  @Test
  void lateMoveCapturedAfterSaveAllIsTheLastVersionOnDiskEvenAfterStop() throws Exception {
    games.add(game(0, true));
    var updated = game(1, true);
    games.add(updated);
    Lizzie.config.contributeAutoSave = true;
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        engine.saveAllGames();
        var lateMove = new ContributeMoveInfo();
        lateMove.isBlack = true;
        lateMove.pos = new int[] {2, 2};
        updated.moveList.add(lateMove);
        saveOne(updated);
        Lizzie.frame.contributeEngine = null;
      });
    }
    assertTrue(Files.readString(target(updated)).contains(";B[cc]"));
    assertFalse(updated.saved, "the retired session must not publish UI state");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void deferredAutomaticSaveKeepsRequestOrderWithManualEdits(boolean anotherMoveAfterManual)
      throws Exception {
    var game = game(0, true);
    games.add(game);
    var previousFile = LizzieFrame.curFile;
    Lizzie.config.persisted = new JSONObject().put("filesystem", new JSONObject());
    Lizzie.config.showReplaceFileHint = false;
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        saveOne(game);
        var third = new ContributeMoveInfo();
        third.isBlack = true;
        third.pos = new int[] {2, 2};
        game.moveList.add(third);
        saveOne(game);
        Lizzie.board.setHistory(SGFParser.parseSgf("(;SZ[5]C[manual edit on another board])", true));
        LizzieFrame.curFile = target(game).toFile();
        Lizzie.frame.saveOriFile();
        if (anotherMoveAfterManual) {
          var fourth = new ContributeMoveInfo();
          fourth.pos = new int[] {3, 3};
          game.moveList.add(fourth);
          saveOne(game);
        }
      });
    } finally {
      LizzieFrame.curFile = previousFile;
    }
    String saved = Files.readString(target(game));
    if (anotherMoveAfterManual) assertTrue(saved.contains(";W[dd]"), saved);
    else assertTrue(saved.contains("C[manual edit on another board]"), saved);
  }

  @Test
  void automaticSaveCapturesOnlyTheLatestFollowUpDuringABlockedWrite() throws Exception {
    var game = game(0, true);
    games.add(game);
    watch(game);
    var history = Lizzie.board.getHistory();
    var captures = new java.util.concurrent.atomic.AtomicInteger();
    var info = new GameInfo() {
      @Override
      public GameInfo copyForSave() {
        captures.incrementAndGet();
        return super.copyForSave();
      }
    };
    info.setPlayerBlack(game.blackPlayer);
    info.setPlayerWhite(game.whitePlayer);
    info.setResultNoUI(game.gameResult);
    history.setGameInfo(info);
    long before = SgfSaveTestSupport.acceptedSaveRevision();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        saveOne(game);
        for (int i = 0; i < 20; i++) {
          var pass = new ContributeMoveInfo();
          pass.isBlack = i % 2 == 0;
          pass.isPass = true;
          game.moveList.add(pass);
          history.pass(pass.isBlack ? Stone.BLACK : Stone.WHITE, false, false, false, true);
          saveOne(game);
        }
        assertEquals(1, captures.get(), "the blocked writer needs only its admitted snapshot");
        // Retire the engine with the watched board still open, then edit it.
        Lizzie.frame.contributeEngine = RulesLayerTestHarness.allocate(ContributeEngine.class);
        set(engine, "lifecycle", java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        engine.normalQuit();
        history.getStart().getData().comment = "edit after stop";
      });
    }
    // One worker blocker, the original write and one follow-up.
    assertEquals(before + 3, SgfSaveTestSupport.acceptedSaveRevision());
    assertEquals(2, captures.get());
    var saved = SGFParser.parseSgf(Files.readString(target(game)), true);
    assertEquals(22, saved.getMainEnd().getData().moveNumber);
    assertEquals(game.gameId, saved.getStart().getData().comment);
    assertFalse(game.saved);
  }

  @Test
  void disablingAutosavePreservesOnlyThePreviouslyRequestedMoves() throws Exception {
    var game = game(0, true);
    games.add(game);
    Lizzie.config.contributeAutoSave = true;
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        saveOne(game);
        var third = new ContributeMoveInfo();
        third.isBlack = true;
        third.pos = new int[] {2, 2};
        game.moveList.add(third);
        saveOne(game);
        Lizzie.config.contributeAutoSave = false;
        var fourth = new JSONObject().put("gameId", game.gameId).put("initialStones", new JSONArray())
            .put("moves", new JSONArray(List.of(List.of("B", "A5"), List.of("W", "B4"), List.of("B", "C3"))))
            .put("move", new JSONArray(List.of("W", "D2"))).put("moveInfos", new JSONArray());
        assertTrue(engine.getJsonGameInfo(fourth, games));
      });
    }
    assertEquals(4, game.moveList.size());
    var saved = SGFParser.parseSgf(Files.readString(target(game)), true);
    assertEquals(3, saved.getMainEnd().getData().moveNumber);
    assertFalse(game.saved);
  }

  @Test
  void explicitBatchSupersedesDeferredAutoCaptureEvenIfTheOldWriteFails() throws Exception {
    var game = game(0, true);
    games.add(game);
    watch(game);
    var history = Lizzie.board.getHistory();
    Files.createDirectories(target(game)); // First target cannot be replaced by a file.
    long before = SgfSaveTestSupport.acceptedSaveRevision();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        saveOne(game);
        game.gameResult = "B+R";
        saveOne(game);
        history.getStart().getData().comment = "explicit batch";
        engine.saveAllGames();
        history.getStart().getData().comment = "later edit";
      });
    }
    assertEquals(before + 3, SgfSaveTestSupport.acceptedSaveRevision());
    assertTrue(game.saved);
    String saved = Files.readString(target(game));
    assertEquals("B+R", SGFParser.parseResult(saved));
    assertTrue(saved.contains("C[explicit batch]"), saved);
    assertFalse(saved.contains("later edit"), saved);
  }

  @Test
  void simultaneousAutomaticSavesSurviveABusyWriterAndAnotherGamesFailure() throws Exception {
    AtomicInteger historyCopies = new AtomicInteger();
    Lizzie.config.showKataGoScoreLeadWithKomi = true;
    for (int i = 0; i < 21; i++) {
      var game = game(i, true);
      game.komi = 6.5;
      var candidate = new MoveData() {
        @Override
        public MoveData copyForHistory() {
          historyCopies.incrementAndGet();
          return super.copyForHistory();
        }
      };
      candidate.coordinate = "B4";
      candidate.variation = List.of("B4", "C3");
      candidate.playouts = 25 + i;
      candidate.isKataData = true;
      game.moveList.get(1).candidates = List.of(candidate);
      games.add(game);
    }

    Files.createDirectories(target(games.get(0))); // Force the first replacement to fail.
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      SwingUtilities.invokeAndWait(() -> {
        games.forEach(this::saveOne);
        assertEquals(0, historyCopies.get(), "queued reports must not expand into board histories");
        Lizzie.config.showKataGoScoreLeadWithKomi = false;
        // Keep one current game to check success publication. The others receive a new revision.
        for (var game : games.subList(2, games.size())) {
          game.komi = 0.5;
          var changed = new ContributeMoveInfo();
          changed.pos = new int[] {4, 3};
          changed.candidates = List.of();
          game.moveList = new ArrayList<>(List.of(game.moveList.get(0), changed));
        }
      });
    }
    assertTrue(historyCopies.get() >= games.size() - 1, "the writer consumed the captured reports");
    assertFalse(games.get(0).saved);
    for (int i = 1; i < games.size(); i++) {
      var game = games.get(i);
      String saved = Files.readString(target(game));
      assertEquals(game.gameResult, SGFParser.parseResult(saved));
      assertTrue(saved.contains(";B[aa]") && saved.contains(";W[bb]"), saved);
      assertFalse(saved.contains(";W[ed]"), saved);
      var history = SGFParser.parseSgf(saved, true);
      assertEquals(6.5, history.getGameInfo().getKomi());
      var analyzed = history.getStart().next().orElseThrow().getData();
      assertTrue(analyzed.comment.contains(Lizzie.resourceBundle.getString("SGFParse.leadWithKomi")),
          analyzed.comment);
      var stored = analyzed.bestMoves.get(0);
      assertEquals("B4", stored.coordinate);
      assertEquals(25 + i, stored.playouts);
      assertEquals(List.of("B4", "C3"), stored.variation);
      assertEquals(i == 1, game.saved, "only the current revision may publish saved");
    }
  }

  @Test
  void watchedSaveOverflowLeavesRoomForRetryAfterTheWriterFinishes() throws Exception {
    class NoticeView extends ContributeView {
      String tip;

      @Override
      public boolean isShowing() {
        return true;
      }

      @Override
      public void setTip(String message) {
        tip = message;
      }
    }
    var view = RulesLayerTestHarness.allocate(NoticeView.class);
    Lizzie.frame.contributeView = view;
    var captures = new AtomicInteger();
    for (int i = 0; i < 17; i++) games.add(game(i, true));
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      for (int i = 0; i < games.size(); i++) {
        var game = games.get(i);
        watch(game);
        SwingUtilities.invokeAndWait(() -> {
          var history = Lizzie.board.getHistory();
          var info = new GameInfo() {
            @Override
            public GameInfo copyForSave() {
              captures.incrementAndGet();
              return super.copyForSave();
            }
          };
          info.setPlayerBlack(game.blackPlayer);
          info.setPlayerWhite(game.whitePlayer);
          info.setResultNoUI(game.gameResult);
          history.setGameInfo(info);
          history.getStart().getData().comment = "saved while watching " + game.gameId;
          saveOne(game);
          history.getStart().getData().comment = "later edit " + game.gameId;
        });
        assertEquals(Math.min(i + 1, 16), captures.get(), game.gameId);
        if (i < 16) assertNull(view.tip);
      }
      assertEquals(Lizzie.resourceBundle.getString("Contribute.tips.watchedSaveBusy"), view.tip);
      assertTrue(games.stream().noneMatch(game -> game.saved));
    }
    for (var game : games.subList(0, 16)) {
      String saved = Files.readString(target(game));
      assertTrue(saved.contains("C[saved while watching " + game.gameId + "]"), saved);
      assertTrue(game.saved, game.gameId);
    }
    var overflow = games.get(16);
    assertFalse(overflow.saved);
    assertFalse(Files.exists(target(overflow)));
    SwingUtilities.invokeAndWait(() -> saveOne(overflow));
    SgfSaveTestSupport.awaitPending();
    assertEquals(17, captures.get());
    assertTrue(overflow.saved);
    assertTrue(Files.readString(target(overflow)).contains("C[later edit " + overflow.gameId + "]"));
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

  /** With no launch to ask, the saved command decides the source as for every engine owner. */
  @Test
  void gameSourceWithoutALaunchFollowsTheSharedTransportRule() {
    record Source(boolean javaSsh, String command, boolean ssh) {}
    List<Source> sources =
        List.of(
            new Source(false, "katago contribute", false),
            new Source(true, "katago contribute", true),
            new Source(false, "ssh synthetic.invalid katago contribute", true),
            new Source(
                false,
                "\"C:\\Program Files\\PuTTY\\plink.exe\" synthetic.invalid katago contribute",
                true));
    for (int i = 0; i < sources.size(); i++) {
      Source source = sources.get(i);
      set(engine, "useJavaSSH", source.javaSsh());
      set(engine, "engineCommand", source.command());
      JSONObject response = new JSONObject()
          .put("gameId", "SourceGame" + i)
          .put("blackPlayer", "black")
          .put("whitePlayer", "white")
          .put("boardXSize", 5)
          .put("boardYSize", 5)
          .put("rules", new JSONObject().put("komi", 7.5))
          .put("initialStones", new JSONArray())
          .put("moves", new JSONArray())
          .put("move", new JSONArray(List.of("B", "A5")))
          .put("moveInfos", new JSONArray());
      assertTrue(engine.getJsonGameInfo(response, games), source.toString());
      assertEquals(source.ssh(), games.get(games.size() - 1).sshSource, source.toString());
    }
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
      assertTrue(engine.getJsonGameInfo(response, games));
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
        // A background request must release the engine monitor before the EDT captures.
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
    SwingUtilities.invokeAndWait(() -> {
      // Install an already watched position; desktop tests exercise rendering and opening files.
      String sgf = "(;SZ[5]PB[" + game.blackPlayer + "]PW[" + game.whitePlayer + "]RE["
          + game.gameResult + "]C[" + game.gameId + "];B[aa]" + (game.complete ? ";W[bb]" : "") + ")";
      BoardHistoryList history = SGFParser.parseSgf(sgf, true);
      Lizzie.board.setHistory(history);
      set(engine, "currentWatchGame", game);
      set(engine, "watchedHistory", history);
    });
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
    var black = new ContributeMoveInfo();
    black.isBlack = true;
    black.pos = new int[] {0, 0};
    var white = new ContributeMoveInfo();
    white.pos = new int[] {1, 1};
    game.moveList = new ArrayList<>(List.of(black, white));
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
}
