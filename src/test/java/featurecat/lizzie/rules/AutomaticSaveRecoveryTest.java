package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.ReadBoard;
import featurecat.lizzie.gui.HumanSlGameController;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.SgfSaveTestSupport;
import featurecat.lizzie.gui.TempGameData;
import featurecat.lizzie.util.AutomaticRecord;
import featurecat.lizzie.util.AutomaticSaveIntent;
import featurecat.lizzie.util.SgfFileReader;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AutomaticSaveRecoveryTest {
  private static final String OLD = "(;SZ[5]C[OLD_EXIT];B[aa])";
  private static final String NEW = "(;SZ[5]C[NEW_PERIODIC];B[aa];W[bb])";
  private static final String CURRENT = "(;SZ[5]C[CURRENT_SESSION];B[dd])";
  private static final byte[] NOT_UTF8 = {(byte) 0xff, (byte) 0xfe, (byte) 0xff};
  @TempDir Path directory;
  private RulesLayerTestHarness rules;
  private RecoveryFrame frame;
  private Config config;
  private String originalMetadata;
  private File previousCurFile;

  @BeforeEach
  void prepare() throws Exception {
    SgfSaveTestSupport.awaitPending();
    rules = RulesLayerTestHarness.open();
    previousCurFile = LizzieFrame.curFile;
    config = ConfigTestHelper.createForTests(directory);
    config.autoResume = true;
    config.saveBoardConfig =
        new JSONObject()
            .put("save-auto-game-index1", 1)
            .put("save-auto-game-index2", -5)
            .put("save-auto-game-time1", "old time")
            .put("save-auto-game-time2", "new time")
            .put("save-auto-game-move-number1", 1)
            .put("save-auto-game-move-number2", 2)
            .put("save-auto-game-move-list1", "old cursor")
            .put("save-auto-game-move-list2", "new cursor");
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig).put("other", "keep");
    Files.createDirectories(directory.resolve("save"));
    config.saveTempBoard();
    originalMetadata = Files.readString(metadataFile());
    Files.writeString(slot(1, "sgf"), OLD);
    Files.writeString(slot(2, "sgf"), NEW);
    ImageIO.write(
        new BufferedImage(3, 3, BufferedImage.TYPE_INT_RGB), "bmp", slot(1, "bmp").toFile());
    ImageIO.write(
        new BufferedImage(5, 5, BufferedImage.TYPE_INT_RGB), "bmp", slot(2, "bmp").toFile());
    Lizzie.config = config;
    frame = RulesLayerTestHarness.allocate(RecoveryFrame.class);
    Lizzie.frame = frame;
    setCurrentBoard();
  }

  @AfterEach
  void restore() throws Exception {
    try {
      SgfSaveTestSupport.awaitPending();
    } finally {
      LizzieFrame.curFile = previousCurFile;
      if (rules != null) rules.close();
    }
  }

  @Test
  void periodicSaveAndStartupRecoveryPreserveSetupTurnDummySiblingAndAnalysis() throws Exception {
    // Complete the previous recovery first, then create a new crash-recovery record through
    // the production atomic save path rather than writing a hand-made recovery file.
    frame.restoreStartupGame(new String[0]);
    String sgf = "(;SZ[5]HA[2]KM[0.5]AB[aa][ee]PL[W]C[SETUP]"
        + "LZ[KataGo 45 123 2.5 1.2 0 rootVisits=123\n"
        + "move B4 visits 200 winrate 5500 pv B4]"
        + "(;W[bb]C[REAL];B[dd])(;DD[true]C[PLACEHOLDER]LB[cc:X]))";
    Lizzie.board.setHistory(SGFParser.parseSgf(sgf, true));
    BoardHistoryNode originalRoot = Lizzie.board.getHistory().getStart();
    assertFalse(originalRoot.getData().blackToPlay);
    assertEquals(123, originalRoot.getData().getPlayouts());
    frame.saveAutoGame(2);
    String saved = Files.readString(slot(2, "sgf"));
    assertTrue(saved.contains("DD[true]"));
    assertEquals(-5, config.saveBoardConfig.getInt("save-auto-game-index2"));
    String savedCursor = config.saveBoardConfig.getString("save-auto-game-move-list2");
    assertSame(originalRoot, Lizzie.board.getHistory().getStart(), "save must not replace the live tree");

    // Reload the disk manifest, as a new process would, retaining the older exit record.
    config.saveBoard = new JSONObject(Files.readString(metadataFile()));
    config.saveBoardConfig = config.saveBoard.getJSONObject("save");
    setCurrentBoard();
    frame = RulesLayerTestHarness.allocate(RecoveryFrame.class);
    Lizzie.frame = frame;
    frame.restoreStartupGame(new String[0]);
    assertEquals(saved, frame.loadedSgf);
    assertEquals(saved, Files.readString(slot(1, "sgf")));
    assertEquals(saved, Files.readString(slot(2, "sgf")), "recovery source stays intact");
    assertEquals(savedCursor, config.saveBoardConfig.getString("save-auto-game-move-list1"));
    assertEquals(-1, config.saveBoardConfig.getInt("save-auto-game-index2"));
    BoardHistoryNode recovered = Lizzie.board.getHistory().getStart();
    assertFalse(recovered.getData().blackToPlay);
    assertEquals(0.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertEquals(Stone.BLACK, recovered.getData().stones[Board.getIndex(0, 0)]);
    assertEquals(Stone.BLACK, recovered.getData().stones[Board.getIndex(4, 4)]);
    assertEquals(123, recovered.getData().getPlayouts());
    assertEquals(123, recovered.getData().rootVisits);
    assertEquals(200, recovered.getData().bestMoves.get(0).playouts);
    assertEquals(2, recovered.getVariations().size());
    BoardHistoryNode real = recovered.getVariations().get(0);
    BoardHistoryNode dummy = recovered.getVariations().get(1);
    assertEquals(Stone.WHITE, real.getData().lastMoveColor);
    assertEquals("REAL", real.getData().comment);
    assertTrue(dummy.getData().dummy);
    assertEquals("PLACEHOLDER", dummy.getData().comment);
    assertSame(real.getVariations().get(0), Lizzie.board.getHistory().getCurrentHistoryNode());
    assertEquals(Stone.BLACK, Lizzie.board.getData().lastMoveColor);
  }

  @Test
  void startupRecoversBeforeResumeAndExitCannotOverwriteWithTheOldGame() throws Exception {
    frame.restoreStartupGame(new String[0]);
    assertEquals(slot(1, "sgf").toFile(), frame.loadedFile);
    assertEquals(NEW, frame.loadedSgf);
    assertEquals("new time", frame.metadataAtLoad.getString("save-auto-game-time1"));
    assertEquals(2, Lizzie.board.getCurrentMovenumber());
    assertRecovered();
    assertEquals(5, ImageIO.read(slot(1, "bmp").toFile()).getWidth());
    frame.saveAutoGame(1);
    assertTrue(Files.readString(slot(1, "sgf")).contains("NEW_PERIODIC"));
    assertFalse(Files.readString(slot(1, "sgf")).contains("OLD_EXIT"));
    assertEquals(NEW, Files.readString(slot(2, "sgf")));
  }

  @Test
  void recoveryUsesConfiguredWorkDirectoryEvenWhenAutoResumeIsDisabled() throws Exception {
    assertNotEquals(Path.of("").toAbsolutePath(), directory.toAbsolutePath());
    config.autoResume = false;
    frame.restoreStartupGame(new String[0]);
    assertNull(frame.loadedFile);
    assertRecovered();
    assertTrue(SGFParser.saveToString(false).contains("CURRENT_SESSION"));
    frame.saveAutoGame(2);
    assertEquals(NEW, Files.readString(slot(1, "sgf")));
    assertTrue(Files.readString(slot(2, "sgf")).contains("CURRENT_SESSION"));
    // A current-session -5 marker must not be treated as another startup recovery.
    Lizzie.board.setHistory(SGFParser.parseSgf("(;SZ[5]C[AFTER_PERIODIC];B[cc])", true));
    frame.saveAutoGame(1);
    assertTrue(Files.readString(slot(1, "sgf")).contains("AFTER_PERIODIC"));
    assertEquals(-1, config.saveBoardConfig.getInt("save-auto-game-index2"));
  }

  @Test
  void savesBeforeStartupSelectionCannotOverwriteEitherSlot() throws Exception {
    assertFalse(frame.saveAutoGame(2));
    assertFalse(frame.saveAutoGame(1));
    assertEquals(OLD, Files.readString(slot(1, "sgf")));
    assertEquals(NEW, Files.readString(slot(2, "sgf")));
    assertEquals(originalMetadata, Files.readString(metadataFile()));
  }

  @Test
  void deferredStartupKeepsBothSlotsProtectedUntilTheContinuationRuns() throws Exception {
    Field cleanup = LizzieFrame.class.getDeclaredField("analysisControlCleanupInProgress");
    cleanup.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            cleanup.setBoolean(frame, true);
          } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
          }
        });
    CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
    SwingUtilities.invokeAndWait(() -> {});
    assertFalse(startup.isDone());
    assertFalse(frame.saveAutoGame(2));
    assertFalse(frame.saveAutoGame(1));
    assertNull(frame.loadedFile);
    assertEquals(OLD, Files.readString(slot(1, "sgf")));
    assertEquals(NEW, Files.readString(slot(2, "sgf")));
    assertEquals(originalMetadata, Files.readString(metadataFile()));
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            cleanup.setBoolean(frame, false);
            var finish =
                LizzieFrame.class.getDeclaredMethod("finishDeferredKifuOpenAfterQuickAnalysisRestore");
            finish.setAccessible(true);
            assertEquals(true, finish.invoke(frame));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    startup.get(5, TimeUnit.SECONDS);
    assertRecovered();
    assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("NEW_PERIODIC"));
  }

  @Test
  void supersededStartupSettlesItsFutureAndProtectsRecoveryUntilSelectionIsRetried() throws Exception {
    Field cleanup = LizzieFrame.class.getDeclaredField("analysisControlCleanupInProgress");
    cleanup.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            cleanup.setBoolean(frame, true);
          } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
          }
        });
    CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            var defer = LizzieFrame.class.getDeclaredMethod(
                "deferKifuOpenUntilAutomaticQuickAnalysisRestored", Runnable.class);
            defer.setAccessible(true);
            assertEquals(true, defer.invoke(frame, (Runnable) this::setCurrentBoard));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    assertThrows(CancellationException.class, () -> startup.get(5, TimeUnit.SECONDS));
    assertFalse(frame.saveAutoGame(1));
    assertFalse(frame.saveAutoGame(2));
    assertEquals(OLD, Files.readString(slot(1, "sgf")));
    assertEquals(NEW, Files.readString(slot(2, "sgf")));
    assertEquals(originalMetadata, Files.readString(metadataFile()));
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            cleanup.setBoolean(frame, false);
            var finish = LizzieFrame.class.getDeclaredMethod("finishDeferredKifuOpenAfterQuickAnalysisRestore");
            finish.setAccessible(true);
            assertEquals(true, finish.invoke(frame));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    frame.restoreStartupGameAsync(new String[] {"read"}).get(5, TimeUnit.SECONDS);
    assertRecovered();
    assertTrue(SGFParser.saveToString(false).contains("CURRENT_SESSION"));
    assertTrue(frame.saveAutoGame(2));
    assertEquals(NEW, Files.readString(slot(1, "sgf")));
    assertTrue(Files.readString(slot(2, "sgf")).contains("CURRENT_SESSION"));
  }

  @Test
  void blockedRecoveryLeavesTheEventThreadResponsiveAndBothSlotsProtected() throws Exception {
    AtomicBoolean responsive = new AtomicBoolean();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
      SwingUtilities.invokeAndWait(() -> responsive.set(true));
      assertTrue(responsive.get());
      assertFalse(startup.isDone());
      assertFalse(frame.saveAutoGameAsync(1).get(5, TimeUnit.SECONDS));
      assertFalse(frame.saveAutoGameAsync(2).get(5, TimeUnit.SECONDS));
      assertNull(frame.loadedFile);
      assertEquals(OLD, Files.readString(slot(1, "sgf")));
      assertEquals(NEW, Files.readString(slot(2, "sgf")));
      assertEquals(originalMetadata, Files.readString(metadataFile()));
      blocked.release();
      startup.get(5, TimeUnit.SECONDS);
    }
    assertRecovered();
    assertEquals(NEW, frame.loadedSgf);
  }

  @Test
  void startupWithoutAPendingRecoveryDoesNotWaitForTheSaveWorker() throws Exception {
    config.autoResume = false;
    config.saveBoardConfig.put("save-auto-game-index2", -1);
    config.saveTempBoard();
    String metadata = Files.readString(metadataFile());
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      frame.restoreStartupGameAsync(new String[] {"read"}).get(5, TimeUnit.SECONDS);
      assertEquals(OLD, Files.readString(slot(1, "sgf")));
      assertEquals(NEW, Files.readString(slot(2, "sgf")));
      assertEquals(metadata, Files.readString(metadataFile()));
    }
  }

  @Test
  void recoveryCompletesWithoutReplacingAGameOpenedWhileItsIoWasPending() throws Exception {
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
      SwingUtilities.invokeAndWait(
          () -> Lizzie.board.setHistory(SGFParser.parseSgf("(;SZ[5]C[user selection];B[ee])", true)));
      BoardHistoryNode selected = Lizzie.board.getHistory().getStart();
      assertFalse(startup.isDone());
      blocked.release();
      startup.get(5, TimeUnit.SECONDS);
      assertSame(selected, Lizzie.board.getHistory().getStart());
    }
    assertRecovered();
    assertNull(frame.loadedFile, "startup completion must not open an older selection");
    assertTrue(SGFParser.saveToString(false).contains("user selection"));
    assertTrue(frame.saveAutoGame(2), "the selected game is usable after recovery completion");
    assertEquals(NEW, Files.readString(slot(1, "sgf")));
    assertTrue(Files.readString(slot(2, "sgf")).contains("user selection"));
  }

  /** The first engine gives the empty board its size while the last game is being recovered. */
  @Test
  void theLastGameOpensOnAnEmptyBoardThatAnEngineResizedMeanwhile() throws Exception {
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
      SwingUtilities.invokeAndWait(() -> {});
      Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
      assertEquals(13, Board.boardWidth);
      assertFalse(startup.isDone());
      blocked.release();
      startup.get(5, TimeUnit.SECONDS);
    }
    assertRecovered();
    assertEquals(NEW, frame.loadedSgf);
    assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("NEW_PERIODIC"), "the exit save");
  }

  @ParameterizedTest
  @ValueSource(strings = {"move", "stone", "comment", "player", "cleared"})
  void whatTheUserDidOnAnEmptyBoardDuringRecoveryStays(String edit) throws Exception {
    config.playSound = false;
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
      SwingUtilities.invokeAndWait(() -> {});
      if (edit.equals("cleared")) SwingUtilities.invokeAndWait(() -> Lizzie.board.clear(false));
      else Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
      BoardHistoryList history = Lizzie.board.getHistory();
      editTheEmptyBoard(edit);
      blocked.release();
      startup.get(5, TimeUnit.SECONDS);
      assertSame(history, Lizzie.board.getHistory());
    }
    assertNull(frame.loadedFile);
  }

  /** An engine gives the empty board its size or its komi after the recovery failed. */
  @ParameterizedTest
  @ValueSource(strings = {"none", "size", "sizeAndBack", "komi"})
  void theLastGameOpensLaterOnABoardThatOnlyAnEngineChanged(String change) throws Exception {
    failTheFirstRecoveryOnAnEmptyBoard();
    String records = records();
    changeAsAnEngine(change);
    assertTrue(frame.saveAutoGame(1), "the app can close");
    assertEquals(records, records(), "and leaves the records alone");
    assertNull(frame.loadedFile);
    assertFalse(frame.saveAutoGame(2), "the periodic save opens the last game instead");
    assertEquals(NEW, frame.loadedSgf);
    assertRecovered();
    assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("NEW_PERIODIC"), "the exit save");
    assertEquals(NEW, Files.readString(slot(2, "sgf")));
  }

  private static void changeAsAnEngine(String change) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          if (change.startsWith("size")) Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
          if (change.equals("sizeAndBack")) Lizzie.board.reopenOnlyBoardIfEmpty(5, 5);
          if (change.equals("komi")) Lizzie.board.getHistory().getGameInfo().setKomi(6.5);
        });
  }

  /** Nothing opens on these boards any more, but the last game must still open next time. */
  @ParameterizedTest
  @CsvSource({
    "cleared, true", "clearedThenResized, true", "resizedThenCleared, true",
    "chosenSize, true", "undone, true", "chosenKomi, true",
    "sameKomiThenResized, true", "resizedThenSameKomi, true",
    "cleared, false", "clearedThenResized, false", "resizedThenCleared, false",
    "chosenSize, false", "undone, false", "chosenKomi, false",
    "sameKomiThenResized, false", "resizedThenSameKomi, false"
  })
  void anEmptyBoardOfTheUserLeavesTheRecordsAlone(String change, boolean resume) throws Exception {
    config.playSound = false;
    config.autoResume = resume;
    failTheFirstRecoveryOnAnEmptyBoard();
    String records = records();
    SwingUtilities.invokeAndWait(
        () -> {
          switch (change) {
            case "cleared" -> Lizzie.board.clear(false);
            case "clearedThenResized" -> {
              Lizzie.board.clear(false);
              Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
            }
            case "resizedThenCleared" -> {
              Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
              Lizzie.board.clear(false);
            }
            case "chosenSize" -> Lizzie.board.reopen(13, 13);
            case "sameKomiThenResized" -> {
              Lizzie.board.getHistory().getGameInfo().changeKomi();
              Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
            }
            case "resizedThenSameKomi" -> {
              Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
              Lizzie.board.getHistory().getGameInfo().changeKomi();
            }
            case "undone" -> {
              Lizzie.board.editMove(new int[] {1, 1}, true, false);
              Lizzie.board.cleanedit();
              assertTrue(Lizzie.board.canRedoEdit());
              assertFalse(Lizzie.board.hasNothingToKeep());
            }
            default -> {
              Lizzie.board.getHistory().getGameInfo().setKomi(0.5);
              Lizzie.board.getHistory().getGameInfo().changeKomi();
            }
          }
        });
    BoardHistoryList history = Lizzie.board.getHistory();
    assertTrue(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1));
    assertSame(history, Lizzie.board.getHistory());
    assertNull(frame.loadedFile);
    assertEquals(records, records());
  }

  /** The recovery succeeded, but opening the game failed. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theLastGameThatDidNotOpenOutlivesTheNextGame(boolean periodicFirst) throws Exception {
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    frame.failToOpen = true;
    frame.restoreStartupGame(new String[0]);
    assertRecovered();
    assertTrue(frame.saveAutoGame(1), "nothing to save yet");
    assertEquals(NEW, Files.readString(slot(1, "sgf")));
    setCurrentBoard();
    if (periodicFirst) assertTrue(frame.saveAutoGame(2));
    for (int i = 0; i < 3; i++) assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("CURRENT_SESSION"));
    assertEquals(NEW, Files.readString(slot("autoGame1-copy.sgf")));
    assertFalse(Files.exists(slot("autoGame1-copy-2.sgf")), "one copy is enough");
  }

  /** The user was faster than the recovery, so the last game never opened. */
  @Test
  void theLastGameOutlivesAGameThatBeganWhileItWasRecovered() throws Exception {
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
      SwingUtilities.invokeAndWait(() -> {});
      SwingUtilities.invokeAndWait(this::setCurrentBoard);
      blocked.release();
      startup.get(5, TimeUnit.SECONDS);
    }
    assertNull(frame.loadedFile);
    assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("CURRENT_SESSION"));
    assertEquals(NEW, Files.readString(slot("autoGame1-copy.sgf")));
  }

  /** The comment belongs to the board on which it is typed, never to the last game. */
  @Test
  void aCommentTypedDuringStartupStaysOnItsBoard() throws Exception {
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    BoardHistoryList history = Lizzie.board.getHistory();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
      SwingUtilities.invokeAndWait(() -> frame.typeComment("typed meanwhile"));
      blocked.release();
      startup.get(5, TimeUnit.SECONDS);
    }
    assertSame(history, Lizzie.board.getHistory());
    assertEquals("typed meanwhile", history.getStart().getData().comment);
    assertNull(frame.loadedFile);
  }

  @Test
  void aPeriodicSaveOpensNothingWhileACommentIsTyped() throws Exception {
    failTheFirstRecoveryOnAnEmptyBoard();
    BoardHistoryList history = Lizzie.board.getHistory();
    SwingUtilities.invokeAndWait(() -> frame.typeComment("typed meanwhile"));
    assertTrue(frame.saveAutoGame(2));
    assertSame(history, Lizzie.board.getHistory());
    assertTrue(frame.commentEditPane.isVisible(), "the user goes on typing");
    SwingUtilities.invokeAndWait(frame::commitCommentDraft);
    assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("typed meanwhile"));
    assertNull(frame.loadedFile);
  }

  @ParameterizedTest
  @ValueSource(strings = {"move", "stone", "comment", "player", "cleared"})
  void whatTheUserDidOnAnEmptyBoardAfterAFailedRecoveryStays(String edit) throws Exception {
    config.playSound = false;
    failTheFirstRecoveryOnAnEmptyBoard();
    if (edit.equals("cleared")) SwingUtilities.invokeAndWait(() -> Lizzie.board.clear(false));
    else Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
    editTheEmptyBoard(edit);
    if (edit.equals("cleared")) assertTheNextSaveChangesNothing();
    else assertTheNextSaveKeepsTheCurrentGame();
  }

  /** A game or a sync that has just begun shows an empty board too, often of another size. */
  @ParameterizedTest
  @ValueSource(strings = {"play", "analysisPlay", "coach", "readBoard", "online", "contribute"})
  void aGameThatJustBeganOnAResizedBoardIsNotReplacedByTheLastOne(String use) throws Exception {
    failTheFirstRecoveryOnAnEmptyBoard();
    Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
    boolean previousOnline = LizzieFrame.urlSgf;
    try {
      if (use.equals("readBoard")) frame.syncBoard = true;
      else begin(use);
      assertTheNextSaveChangesNothing();
    } finally {
      end(previousOnline);
    }
  }

  /** The records are read off the event thread. What begins meanwhile keeps its board. */
  @ParameterizedTest
  @CsvSource({
    "readBoard, false", "readBoard, true", "play, false", "play, true",
    "analysisPlay, false", "analysisPlay, true", "coach, false", "coach, true",
    "online, false", "online, true", "contribute, false", "contribute, true"
  })
  void aGameThatBeginsWhileTheLastOneIsReadKeepsItsBoard(String use, boolean atStartup)
      throws Exception {
    boolean previousOnline = LizzieFrame.urlSgf;
    try {
      BoardHistoryList history =
          whileTheLastGameIsRead(atStartup, () -> begin(use));
      assertSame(history, Lizzie.board.getHistory());
      assertNull(frame.loadedFile);
      assertTheNextSaveChangesNothing();
      // It ended without a move, so nothing stands in the way of the last game any more.
      end(previousOnline);
      frame.saveAutoGame(2);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(NEW, frame.loadedSgf);
    } finally {
      end(previousOnline);
    }
  }

  /** The older game was opened because the last one could not be read. */
  @ParameterizedTest
  @ValueSource(strings = {"readBoard", "play", "analysisPlay", "online", "contribute", "none"})
  void anOlderGameInUseIsNotReplacedByTheLastOne(String use) throws Exception {
    AutomaticSaveIntent.write(directory, 1, OLD, config.saveBoardConfig);
    Path marker = slot("automatic-save-intent.json");
    String intent = Files.readString(marker);
    Files.writeString(marker, "{unreadable");
    frame.restoreStartupGame(new String[0]);
    assertEquals(NEW, frame.loadedSgf, "the only one that is known");
    Files.writeString(marker, intent);
    frame.loadedFile = null;
    boolean previousOnline = LizzieFrame.urlSgf;
    BoardHistoryList history = Lizzie.board.getHistory();
    try {
      if (!use.equals("none")) begin(use);
      frame.saveAutoGame(2);
      SwingUtilities.invokeAndWait(() -> {});
      if (use.equals("none")) {
        assertEquals(OLD, frame.loadedSgf);
      } else {
        assertSame(history, Lizzie.board.getHistory());
        assertNull(frame.loadedFile);
      }
    } finally {
      end(previousOnline);
    }
  }

  /** An analysis has to give the board back first. The question is asked again after that. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theLastGameWaitsForAnAnalysisAndAsksAgain(boolean syncBegins) throws Exception {
    Field cleanup = LizzieFrame.class.getDeclaredField("analysisControlCleanupInProgress");
    cleanup.setAccessible(true);
    var finish = LizzieFrame.class.getDeclaredMethod("finishDeferredKifuOpenAfterQuickAnalysisRestore");
    finish.setAccessible(true);
    failTheFirstRecoveryOnAnEmptyBoard();
    BoardHistoryList history = Lizzie.board.getHistory();
    cleanup.set(frame, true);
    frame.saveAutoGame(2);
    SwingUtilities.invokeAndWait(() -> {});
    assertNull(frame.loadedFile);
    if (syncBegins) frame.syncBoard = true;
    cleanup.set(frame, false);
    SwingUtilities.invokeAndWait(() -> {
      try {
        finish.invoke(frame);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    });
    if (syncBegins) {
      assertSame(history, Lizzie.board.getHistory());
      assertNull(frame.loadedFile);
    } else {
      assertEquals(NEW, frame.loadedSgf);
    }
  }

  /** The user may choose the number that the board already has. */
  @ParameterizedTest
  @CsvSource({"false, 0", "false, 5.5", "true, 0", "true, 5.5"})
  void aBoardWithAChosenKomiOfTheSameValueStays(boolean atStartup, double before) throws Exception {
    BoardHistoryList history =
        whileTheLastGameIsRead(
            atStartup,
            () -> {
              var info = Lizzie.board.getHistory().getGameInfo();
              double komi = info.getKomi();
              // As SetKomi does, first with another number or at once with the same one.
              if (before != 0) {
                info.setKomi(before);
                info.changeKomi();
              }
              info.setKomi(komi);
              info.changeKomi();
            });
    assertSame(history, Lizzie.board.getHistory());
    assertNull(frame.loadedFile);
    assertTheNextSaveChangesNothing();
  }

  /** The start reads the records once. When that failed, a periodic save reads them again. */
  private BoardHistoryList whileTheLastGameIsRead(boolean atStartup, Runnable change)
      throws Exception {
    if (!atStartup) failTheFirstRecoveryOnAnEmptyBoard();
    else Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    BoardHistoryList history = Lizzie.board.getHistory();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      var reading = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<?>>();
      SwingUtilities.invokeAndWait(
          () -> reading.set(
              atStartup
                  ? frame.restoreStartupGameAsync(new String[0]) : frame.saveAutoGameAsync(2)));
      SwingUtilities.invokeAndWait(() -> {});
      assertFalse(reading.get().isDone());
      SwingUtilities.invokeAndWait(change);
      blocked.release();
      reading.get().get(5, TimeUnit.SECONDS);
    }
    SwingUtilities.invokeAndWait(() -> {});
    return history;
  }

  private void begin(String use) {
    switch (use) {
      case "play" -> frame.isPlayingAgainstLeelaz = true;
      case "analysisPlay" -> frame.isAnaPlayingAgainstLeelaz = true;
      case "coach" -> frame.humanSlGame = RulesLayerTestHarness.allocate(HumanSlGameController.class);
      case "readBoard" -> {
        // The lines that the tool sends for a board of the same size.
        ReadBoard tool = readBoard();
        tool.parseLine("sync");
        tool.parseLine("start 5 5");
        assertTrue(frame.syncBoard);
      }
      case "online" -> LizzieFrame.urlSgf = true;
      case "contribute" -> frame.isContributing = true;
      default -> throw new AssertionError(use);
    }
  }

  private static ReadBoard readBoard() {
    ReadBoard tool = RulesLayerTestHarness.allocate(ReadBoard.class);
    try {
      for (String name : new String[] {"conflictTracker", "historyJumpTracker"}) {
        Field tracker = ReadBoard.class.getDeclaredField(name);
        var constructor = tracker.getType().getDeclaredConstructor();
        constructor.setAccessible(true);
        tracker.setAccessible(true);
        tracker.set(tool, constructor.newInstance());
      }
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
    return tool;
  }

  private void end(boolean previousOnline) {
    LizzieFrame.urlSgf = previousOnline;
    frame.isPlayingAgainstLeelaz = false;
    frame.isAnaPlayingAgainstLeelaz = false;
    frame.humanSlGame = null;
    frame.syncBoard = false;
    frame.isContributing = false;
  }

  /** The exit save must succeed for the app to close, so there has to be a record to wait for. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theExitSaveDoesNotWaitForARecordThatIsGone(boolean resized) throws Exception {
    failTheFirstRecoveryOnAnEmptyBoard();
    if (resized) Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
    Files.delete(slot(1, "sgf"));
    Files.delete(slot(2, "sgf"));
    assertTrue(frame.saveAutoGame(1));
    assertNull(frame.loadedFile);
  }

  @ParameterizedTest
  @ValueSource(strings = {"move", "moveThenBack", "comment"})
  void recoveryPreservesEditsWithinTheSameHistoryWhileItsIoIsPending(String edit) throws Exception {
    Board board = Lizzie.board;
    BoardHistoryList history = board.getHistory();
    BoardHistoryNode root = history.getStart();
    config.playSound = false;
    SwingUtilities.invokeAndWait(() -> history.setHead(history.getEnd()));
    BoardHistoryNode original = history.getCurrentHistoryNode();
    long originalRevision = board.getContextRevision();
    AtomicReference<String> editedGame = new AtomicReference<>();
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      CompletableFuture<Void> startup = frame.restoreStartupGameAsync(new String[0]);
      SwingUtilities.invokeAndWait(() -> {
        if (edit.equals("comment")) {
          board.comment("user comment while recovery waits");
          assertSame(original, history.getCurrentHistoryNode());
          assertEquals(originalRevision, board.getContextRevision(), "comment edits are unversioned");
        } else {
          board.place(4, 4);
          assertNotSame(original, history.getCurrentHistoryNode(), "the real placement must commit");
          assertEquals(Stone.WHITE, board.getData().stones[Board.getIndex(4, 4)]);
          if (edit.equals("moveThenBack")) {
            assertTrue(board.previousMove(false));
            assertSame(original, history.getCurrentHistoryNode());
            assertNotEquals(originalRevision, board.getContextRevision());
          }
        }
        assertSame(history, board.getHistory());
        assertSame(root, history.getStart(), "these edits do not replace the history root");
        try {
          editedGame.set(SGFParser.saveSnapshot(board, true, true, false));
        } catch (IOException failure) {
          throw new AssertionError(failure);
        }
      });
      BoardHistoryNode selected = history.getCurrentHistoryNode();
      assertFalse(startup.isDone());
      assertEquals(originalMetadata, Files.readString(metadataFile()));
      blocked.release();
      startup.get(5, TimeUnit.SECONDS);
      assertSame(history, board.getHistory());
      assertSame(root, history.getStart());
      assertSame(selected, history.getCurrentHistoryNode());
    }
    assertRecovered();
    assertNull(frame.loadedFile, "recovery completion must not replace the edited live game");
    SwingUtilities.invokeAndWait(() -> {
      try {
        assertEquals(editedGame.get(), SGFParser.saveSnapshot(board, true, true, false));
      } catch (IOException failure) {
        throw new AssertionError(failure);
      }
    });
    assertTrue(frame.saveAutoGame(2));
    assertEquals(NEW, Files.readString(slot(1, "sgf")), "the previous session remains recoverable");
    String saved = Files.readString(slot(2, "sgf"));
    assertTrue(saved.contains("CURRENT_SESSION"));
    assertTrue(saved.contains(edit.equals("comment") ? "user comment while recovery waits" : ";W[ee]"));
  }

  @Test
  void missingPeriodicSourceKeepsThePreviousExitRecordAndMetadata() throws Exception {
    Files.delete(slot(2, "sgf"));
    byte[] preview = Files.readAllBytes(slot(1, "bmp"));
    frame.restoreStartupGame(new String[0]);
    assertEquals(OLD, frame.loadedSgf);
    assertEquals(OLD, Files.readString(slot(1, "sgf")));
    assertArrayEquals(preview, Files.readAllBytes(slot(1, "bmp")));
    assertEquals(originalMetadata, Files.readString(metadataFile()));
    assertEquals("old time", frame.getTempGameList().get(0).time);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "not an SGF",
        "\0\0\0\0",
        "\0\0\0\0;B[aa];W[bb])",
        "lost its beginning;B[aa];W[bb])",
        "\0\0;B[aa]C[a (note)];W[bb])"
      })
  void aDamagedPeriodicSourceIsKeptAsideAndNeverReplacesTheExitRecord(String damaged)
      throws Exception {
    Files.writeString(slot(2, "sgf"), damaged);
    config.autoResume = false;
    frame.restoreStartupGame(new String[0]);
    assertEquals(damaged, Files.readString(slot(2, "sgf")), "startup only looks at it");
    assertEquals(originalMetadata, Files.readString(metadataFile()));
    assertTrue(frame.saveAutoGame(2));
    assertEquals(OLD, Files.readString(slot(1, "sgf")));
    assertTrue(Files.readString(slot(2, "sgf")).contains("CURRENT_SESSION"));
    assertEquals(damaged, Files.readString(kept(slot(2, "sgf"))));
    assertTrue(frame.saveAutoGame(1), "the app can close");
  }

  /** Opening the file accepts these bytes, so the save must not call the shown game damaged. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aRecordThatOpensDespiteABadByteStaysTheLastGame(boolean resume) throws Exception {
    byte[] newest =
        "(;SZ[5]C[NEW_PERIODIC #];B[aa];W[bb])"
            .replace('#', '\u00ff')
            .getBytes(StandardCharsets.ISO_8859_1);
    Files.write(slot(2, "sgf"), newest);
    config.autoResume = resume;
    frame.restoreStartupGame(new String[0]);
    assertArrayEquals(newest, Files.readAllBytes(slot(1, "sgf")), "copied as it is");
    assertEquals(0, frame.recoveryFailures);
    assertEquals(resume, frame.loadedSgf != null);
    BoardHistoryList shown = Lizzie.board.getHistory();
    assertTrue(frame.saveAutoGame(1));
    assertSame(shown, Lizzie.board.getHistory());
    assertTrue(
        Files.readString(slot(1, "sgf")).contains(resume ? "NEW_PERIODIC" : "CURRENT_SESSION"));
    assertArrayEquals(newest, Files.readAllBytes(slot(2, "sgf")));
    assertFalse(Files.exists(kept(slot(2, "sgf"))));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theWarningNamesTheDamagedRecordAndItsNewName(boolean nameTaken) throws Exception {
    String name = "autoGame2.sgf.unreadable-backup";
    if (nameTaken) Files.writeString(slot(name), "an earlier one");
    if (nameTaken) name += ".1";
    Files.writeString(slot(2, "sgf"), "not an SGF");
    frame.restoreStartupGame(new String[0]);
    assertEquals(1, frame.recoveryFailures);
    assertTrue(frame.recoveryWarning.contains("renames it to " + name + " and first copies"));
    setCurrentBoard();
    assertTrue(frame.saveAutoGame(1));
    assertEquals("not an SGF", Files.readString(slot(name)));
  }

  @Test
  void theWarningPromisesNoNewNameWhileAutomaticSavingIsOff() throws Exception {
    config.autoSaveOnExit = false;
    Files.writeString(slot(2, "sgf"), "not an SGF");
    frame.restoreStartupGame(new String[0]);
    assertTrue(frame.recoveryWarning.contains("Damaged automatic record: autoGame2.sgf"));
    assertFalse(frame.recoveryWarning.contains("renames"));
  }

  /** The user plays on instead of waiting until the older game opens. */
  @ParameterizedTest
  @CsvSource({"damaged, false", "damaged, true", "fragment, false", "fragment, true"})
  void theExitRecordOutlivesAGameThatBeganBesideADamagedPeriodicOne(
      String periodic, boolean periodicSaveFirst) throws Exception {
    String content = periodic.equals("damaged") ? "no game" : ";B[aa]C[FRAGMENT];W[bb])";
    Files.writeString(slot(2, "sgf"), content);
    SwingUtilities.invokeAndWait(
        () -> Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5))));
    frame.restoreStartupGame(new String[0]);
    setCurrentBoard();
    if (periodicSaveFirst) assertTrue(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("CURRENT_SESSION"));
    assertEquals(OLD, Files.readString(slot("autoGame1-copy.sgf")));
    assertEquals(content, Files.readString(kept(slot(2, "sgf"))));
  }

  /** An interrupted save, whose record then also got a byte that is not UTF-8. */
  @ParameterizedTest
  @CsvSource({"1, -5", "2, -1"})
  void theIntendedRecordWithABadByteIsKept(int index, int periodicMark) throws Exception {
    config.saveBoardConfig.put("save-auto-game-index2", periodicMark);
    config.saveTempBoard();
    String newest = "(;SZ[5]C[NEWEST x];B[cc])";
    AutomaticSaveIntent.write(directory, index, newest, config.saveBoardConfig);
    byte[] bad = newest.replace(" x]", " \u00ff]").getBytes(StandardCharsets.ISO_8859_1);
    Files.write(slot(index, "sgf"), bad);
    frame.restoreStartupGame(new String[0]);
    assertEquals(1, frame.recoveryFailures);
    setCurrentBoard();
    assertTrue(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1));
    assertArrayEquals(bad, Files.readAllBytes(kept(slot(index, "sgf"))));
  }

  /** The detector names a charset for these letters that Java cannot decode. */
  @Test
  void aCommentInHzLettersDoesNotStopTheRecovery() throws Exception {
    String hz = "(;SZ[5]C[HZ_GAME ~{VPND~}];B[aa];W[bb])";
    Files.writeString(slot(2, "sgf"), hz);
    frame.restoreStartupGame(new String[0]);
    assertEquals(0, frame.recoveryFailures);
    assertEquals(hz, frame.loadedSgf);
    assertEquals(hz, Files.readString(slot(1, "sgf")));
    assertTrue(frame.saveAutoGame(1), "the app can close");
  }

  /** The exit save has to succeed, whatever the records hold, and must not lose them. */
  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void theAppCanCloseWhenNoRecordHoldsAGame(boolean resized, boolean periodicGone) throws Exception {
    failTheFirstRecoveryOnAnEmptyBoard();
    if (resized) Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
    Files.writeString(slot(1, "sgf"), "damaged exit record");
    if (periodicGone) Files.delete(slot(2, "sgf"));
    else Files.write(slot(2, "sgf"), NOT_UTF8);
    String records = records();
    BoardHistoryList history = Lizzie.board.getHistory();
    assertTrue(frame.saveAutoGame(1));
    assertSame(history, Lizzie.board.getHistory());
    assertNull(frame.loadedFile);
    assertEquals(records, records());
    setCurrentBoard();
    assertTrue(frame.saveAutoGame(1));
    assertEquals("damaged exit record", Files.readString(kept(slot(1, "sgf"))));
    if (!periodicGone) assertArrayEquals(NOT_UTF8, Files.readAllBytes(kept(slot(2, "sgf"))));
    assertTrue(Files.readString(slot(1, "sgf")).contains("CURRENT_SESSION"));
  }

  @Test
  void theOlderGameOpensWhenTheNewerRecordStaysDamaged() throws Exception {
    failTheFirstRecoveryOnAnEmptyBoard();
    Files.writeString(slot(2, "sgf"), "still damaged");
    assertFalse(frame.saveAutoGame(2), "this save opens the last game instead");
    assertEquals(OLD, frame.loadedSgf);
    assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("OLD_EXIT"));
    assertEquals("still damaged", Files.readString(kept(slot(2, "sgf"))));
  }

  /** A file that cannot be read now may hold the last game. It opens when it can be read again. */
  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void aRecordThatCannotBeReadNowIsWaitedFor(int index) throws Exception {
    failTheFirstRecoveryOnAnEmptyBoard();
    Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
    Path locked = lock(index);
    assertTrue(frame.saveAutoGame(1), "the app can close");
    assertFalse(frame.saveAutoGame(2));
    assertTrue(Files.isDirectory(locked));
    assertFalse(Files.exists(kept(locked)));
    assertNull(frame.loadedFile);
    Files.delete(locked);
    Files.writeString(locked, NEW);
    assertFalse(frame.saveAutoGame(2), "this save opens the last game instead");
    assertEquals(NEW, frame.loadedSgf);
    assertTrue(frame.saveAutoGame(1));
    assertTrue(Files.readString(slot(1, "sgf")).contains("NEW_PERIODIC"));
  }

  /** The new game must not wait for it. The unreadable file gets another name. */
  @ParameterizedTest
  @CsvSource({"1, 1", "1, 2", "2, 1", "2, 2"})
  void aNewGameIsSavedAlthoughARecordCannotBeRead(int index, int save) throws Exception {
    failTheFirstRecoveryOnAnEmptyBoard();
    Path locked = lock(index);
    setCurrentBoard();
    assertTrue(frame.saveAutoGame(save));
    assertTrue(Files.isDirectory(kept(locked)));
    assertTrue(Files.readString(slot(save, "sgf")).contains("CURRENT_SESSION"));
  }

  /** Another program holds the exit record so that it can be neither replaced nor renamed. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aNewGameGoesToThePeriodicRecordWhileTheExitRecordIsHeld(boolean periodicToo)
      throws Exception {
    config.autoResume = false;
    frame.restoreStartupGame(new String[0]);
    assertRecovered();
    String held = Files.readString(slot(1, "sgf"));
    frame.heldRecords = new java.util.HashSet<>();
    frame.heldRecords.add(slot(1, "sgf"));
    if (periodicToo) frame.heldRecords.add(slot(2, "sgf"));
    assertEquals(!periodicToo, frame.saveAutoGame(1));
    assertEquals(held, Files.readString(slot(1, "sgf")));
    assertNull(AutomaticSaveIntent.read(directory));
    if (periodicToo) {
      assertEquals(NEW, Files.readString(slot(2, "sgf")));
      frame.heldRecords.clear();
      assertTrue(frame.saveAutoGame(1), "closing again works once the files are free");
      assertTrue(Files.readString(slot(1, "sgf")).contains("CURRENT_SESSION"));
      return;
    }
    // The next start must prefer the new game to the older exit record.
    config.saveBoard = new JSONObject(Files.readString(metadataFile()));
    config.saveBoardConfig = config.saveBoard.getJSONObject("save");
    config.autoResume = true;
    frame = RulesLayerTestHarness.allocate(RecoveryFrame.class);
    Lizzie.frame = frame;
    frame.restoreStartupGame(new String[0]);
    assertTrue(frame.loadedSgf.contains("CURRENT_SESSION"));
  }

  /** Deleting leaves the file, but the user must not see the game again. */
  @Test
  void theExitRecordThatWasDeletedDoesNotOpenAgain() throws Exception {
    frame.restoreStartupGame(new String[0]);
    assertRecovered();
    assertEquals(NEW, frame.loadedSgf);
    delete(1);
    assertTrue(frame.getTempGameList().isEmpty());
    SwingUtilities.invokeAndWait(() -> Lizzie.board.clear(false));
    assertTrue(frame.saveAutoGame(1), "the app can close");
    assertEquals(NEW, Files.readString(slot(1, "sgf")), "deleting leaves the file");

    restart();
    assertNull(frame.loadedFile);
    assertNull(frame.recoveryWarning);
    assertTrue(frame.saveAutoGame(2));
    assertNull(frame.loadedFile);

    setCurrentBoard();
    assertTrue(frame.saveAutoGame(1), "a new game replaces it");
    assertFalse(Files.exists(slot("autoGame1-copy.sgf")), "without keeping it");
    assertEquals(1, frame.getTempGameList().size());
    restart();
    assertTrue(frame.loadedSgf.contains("CURRENT_SESSION"));
  }

  /** The list shows the periodic record while it could not be moved to the exit record. */
  @Test
  void thePeriodicRecordThatWasDeletedLeavesTheExitRecord() throws Exception {
    Files.delete(slot(1, "sgf"));
    Files.createDirectory(slot(1, "sgf"));
    Files.writeString(slot(1, "sgf").resolve("keep"), "blocks the recovery");
    frame.restoreStartupGame(new String[0]);
    assertEquals(2, frame.getTempGameList().get(0).index);
    delete(2);
    Files.delete(slot(1, "sgf").resolve("keep"));
    Files.delete(slot(1, "sgf"));

    restart();
    assertNull(frame.loadedFile, "the only file left is the deleted one");
    Files.writeString(slot(1, "sgf"), OLD);
    restart();
    assertEquals(OLD, frame.loadedSgf);

    setCurrentBoard();
    assertTrue(frame.saveAutoGame(2));
    restart();
    assertTrue(frame.loadedSgf.contains("CURRENT_SESSION"));
  }

  private void delete(int index) throws Exception {
    assertTrue(frame.deleteAutomaticGameAsync(index).get(5, TimeUnit.SECONDS));
  }

  private void restart() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5))));
    config.saveBoard = new JSONObject(Files.readString(metadataFile()));
    config.saveBoardConfig = config.saveBoard.getJSONObject("save");
    frame = RulesLayerTestHarness.allocate(RecoveryFrame.class);
    Lizzie.frame = frame;
    frame.restoreStartupGame(new String[0]);
  }

  /** The room gives its board a size and the names of the players before the first move. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anOnlineRoomWithoutAMoveLeavesTheRecordsAlone(boolean resume) throws Exception {
    config.autoResume = resume;
    failTheFirstRecoveryOnAnEmptyBoard();
    boolean previousOnline = LizzieFrame.urlSgf;
    try {
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
            LizzieFrame.urlSgf = true;
            Lizzie.board.getHistory().getGameInfo().setPlayerBlack("black in the room");
            Lizzie.board.getHistory().getGameInfo().setPlayerWhite("white in the room");
          });
      assertFalse(Lizzie.board.hasNothingToKeep());
      assertTheNextSaveChangesNothing();
      SwingUtilities.invokeAndWait(
          () -> Lizzie.board.getHistory().getStart().getData().comment = "written by the user");
      assertTrue(frame.saveAutoGame(1));
      assertTrue(Files.readString(slot(1, "sgf")).contains("written by the user"));
    } finally {
      LizzieFrame.urlSgf = previousOnline;
    }
  }

  private Path lock(int index) throws IOException {
    Path locked = slot(index, "sgf");
    if (index == 1) Files.delete(slot(2, "sgf"));
    Files.delete(locked);
    return Files.createDirectory(locked);
  }

  @Test
  void aDamagedRecordDoesNotReplaceOneThatWasKeptBefore() throws Exception {
    config.autoResume = false;
    Files.writeString(kept(slot(2, "sgf")), "kept before");
    Files.writeString(slot(2, "sgf"), "damaged now");
    frame.restoreStartupGame(new String[0]);
    assertTrue(frame.saveAutoGame(1));
    assertEquals("kept before", Files.readString(kept(slot(2, "sgf"))));
    assertEquals(
        "damaged now",
        Files.readString(directory.resolve("save/autoGame2.sgf.unreadable-backup.1")));
  }

  @Test
  void unreadablePeriodicSourceIsNotTreatedAsMissing() throws Exception {
    Files.delete(slot(2, "sgf"));
    Files.createDirectory(slot(2, "sgf"));
    Path blocker = slot(2, "sgf").resolve("keep");
    Files.writeString(blocker, "do not delete");
    frame.restoreStartupGame(new String[0]);
    assertFalse(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1), "the older game on the board is already in its record");
    assertEquals("do not delete", Files.readString(blocker));
    assertEquals(OLD, Files.readString(slot(1, "sgf")));
    assertEquals(originalMetadata, Files.readString(metadataFile()));
    assertEquals(1, frame.recoveryFailures);
  }

  @Test
  void absentPeriodicMetadataDoesNotInheritTheOldExitCursor() throws Exception {
    config.saveBoardConfig.remove("save-auto-game-time2");
    config.saveBoardConfig.remove("save-auto-game-move-number2");
    config.saveBoardConfig.remove("save-auto-game-move-list2");
    config.saveTempBoard();
    frame.restoreStartupGame(new String[0]);
    TempGameData entry = frame.getTempGameList().get(0);
    assertEquals("", entry.time);
    assertEquals(0, entry.curMoveNumer);
    assertEquals("", entry.moves);
    assertEquals(NEW, Files.readString(slot(1, "sgf")));
  }

  @Test
  void failedSgfPromotionResumesTheSourceAndKeepsBothRecordsBeforeANewGameIsSaved() throws Exception {
    Files.delete(slot(1, "sgf"));
    Files.createDirectory(slot(1, "sgf"));
    Path blocker = slot(1, "sgf").resolve("keep");
    Files.writeString(blocker, "do not delete");
    frame.restoreStartupGame(new String[0]);
    assertEquals(slot(2, "sgf").toFile(), frame.loadedFile);
    assertEquals(NEW, frame.loadedSgf);
    assertPendingRecord();
    setCurrentBoard();
    assertTrue(frame.saveAutoGame(2));
    assertEquals(1, frame.recoveryFailures);
    assertFalse(Files.exists(slot("autoGame2-copy.sgf")), "it was opened");
    assertTrue(Files.readString(slot(2, "sgf")).contains("CURRENT_SESSION"));
    assertTrue(frame.saveAutoGame(1));
    assertEquals(
        "do not delete", Files.readString(kept(slot(1, "sgf")).resolve(blocker.getFileName())));
    assertTrue(Files.readString(slot(1, "sgf")).contains("CURRENT_SESSION"));
  }

  @Test
  void failedMetadataCommitRetainsTheSourceAndSupportsRestartRecovery() throws Exception {
    Field filename = Config.class.getDeclaredField("saveBoardFilename");
    filename.setAccessible(true);
    Path blocked = directory.resolve("blocked-metadata");
    Files.createDirectory(blocked);
    Files.writeString(blocked.resolve("keep"), "do not delete");
    filename.set(config, blocked.toString());
    frame.restoreStartupGame(new String[0]);
    assertEquals(slot(2, "sgf").toFile(), frame.loadedFile);
    assertPendingRecord();
    setCurrentBoard();
    assertFalse(frame.saveAutoGame(2));
    assertFalse(frame.saveAutoGame(1));
    assertFalse(Files.exists(slot("autoGame2-copy.sgf")), "no copies that cannot help");
    assertEquals(NEW, Files.readString(slot(2, "sgf")));
    assertEquals(originalMetadata, Files.readString(metadataFile()));
    assertEquals(-5, config.saveBoardConfig.getInt("save-auto-game-index2"));
    filename.set(config, metadataFile().toString());
    // Simulate restart from the unchanged disk manifest after SGF copy succeeded.
    config.saveBoard = new JSONObject(Files.readString(metadataFile()));
    config.saveBoardConfig = config.saveBoard.getJSONObject("save");
    frame = RulesLayerTestHarness.allocate(RecoveryFrame.class);
    Lizzie.frame = frame;
    frame.restoreStartupGame(new String[0]);
    assertRecovered();
    assertEquals(NEW, frame.loadedSgf);
    frame.saveAutoGame(1);
    assertTrue(Files.readString(slot(1, "sgf")).contains("NEW_PERIODIC"));
  }

  @Test
  void successfulRecoveryIsNotRepeatedAfterRestartWithAnInactiveSource() throws Exception {
    frame.restoreStartupGame(new String[0]);
    setCurrentBoard();
    frame.saveAutoGame(1);
    assertEquals(NEW, Files.readString(slot(2, "sgf")));
    config.saveBoard = new JSONObject(Files.readString(metadataFile()));
    config.saveBoardConfig = config.saveBoard.getJSONObject("save");
    frame = RulesLayerTestHarness.allocate(RecoveryFrame.class);
    Lizzie.frame = frame;
    frame.restoreStartupGame(new String[0]);
    assertTrue(frame.loadedSgf.contains("CURRENT_SESSION"));
    assertFalse(frame.loadedSgf.contains("NEW_PERIODIC"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void optionalPreviewFailureOrAbsenceDoesNotPreventRecovery(boolean blocked) throws Exception {
    if (blocked) {
      Files.delete(slot(1, "bmp"));
      Files.createDirectory(slot(1, "bmp"));
      Files.writeString(slot(1, "bmp").resolve("keep"), "do not delete");
    } else {
      Files.delete(slot(2, "bmp"));
    }
    frame.restoreStartupGame(new String[0]);
    assertRecovered();
    assertFalse(Files.isRegularFile(slot(1, "bmp")));
  }

  private void failTheFirstRecoveryOnAnEmptyBoard() throws Exception {
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    BoardHistoryList empty = Lizzie.board.getHistory();
    Files.writeString(slot(2, "sgf"), "not an SGF");
    frame.restoreStartupGame(new String[0]);
    assertEquals(1, frame.recoveryFailures);
    assertSame(empty, Lizzie.board.getHistory(), "nothing opened");
    frame.loadedFile = null;
    // The file can be read again.
    Files.writeString(slot(2, "sgf"), NEW);
  }

  private static void editTheEmptyBoard(String edit) throws Exception {
    BoardHistoryList history = Lizzie.board.getHistory();
    SwingUtilities.invokeAndWait(() -> {
      switch (edit) {
        case "move" -> Lizzie.board.place(2, 2, Stone.BLACK);
        case "stone" -> history.getData().stones[0] = Stone.BLACK;
        case "comment" -> history.getData().comment = "typed meanwhile";
        case "player" -> history.getGameInfo().setPlayerBlack("typed meanwhile");
        default -> {}
      }
    });
  }

  private void assertTheNextSaveKeepsTheCurrentGame() throws Exception {
    BoardHistoryList history = Lizzie.board.getHistory();
    assertTrue(frame.saveAutoGame(2));
    assertSame(history, Lizzie.board.getHistory());
    assertNull(frame.loadedFile);
    assertEquals(NEW, Files.readString(slot(1, "sgf")), "the last game remains recoverable");
    assertFalse(Files.readString(slot(2, "sgf")).contains("NEW_PERIODIC"));
  }

  private void assertTheNextSaveChangesNothing() throws Exception {
    BoardHistoryList history = Lizzie.board.getHistory();
    String records = records();
    assertTrue(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1));
    assertSame(history, Lizzie.board.getHistory());
    assertNull(frame.loadedFile);
    assertEquals(records, records());
  }

  /** The names and the content of everything in the folder of the records. */
  private String records() throws IOException {
    StringBuilder text = new StringBuilder();
    try (var files = Files.list(directory.resolve("save"))) {
      for (Path file : files.sorted().toList()) {
        text.append(file.getFileName()).append(Files.isDirectory(file) ? "/" : "=");
        if (Files.isRegularFile(file)) {
          text.append(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
        }
        text.append('\n');
      }
    }
    return text.toString();
  }

  private void assertPendingRecord() {
    TempGameData entry = frame.getTempGameList().get(0);
    assertEquals(2, entry.index);
    assertEquals("new time", entry.time);
    assertEquals(2, entry.curMoveNumer);
    assertEquals("new cursor", entry.moves);
  }

  private void assertRecovered() throws IOException {
    assertEquals(NEW, Files.readString(slot(1, "sgf")));
    assertEquals(NEW, Files.readString(slot(2, "sgf")));
    JSONObject persisted = new JSONObject(Files.readString(metadataFile()));
    assertEquals("keep", persisted.getString("other"));
    assertTrue(persisted.getJSONObject("save").similar(config.saveBoardConfig));
    assertEquals(1, config.saveBoardConfig.getInt("save-auto-game-index1"));
    assertEquals(-1, config.saveBoardConfig.getInt("save-auto-game-index2"));
    TempGameData entry = frame.getTempGameList().get(0);
    assertEquals(1, entry.index);
    assertEquals("new time", entry.time);
    assertEquals(2, entry.curMoveNumer);
    assertEquals("new cursor", entry.moves);
    try (var files = Files.walk(directory)) {
      assertFalse(files.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")));
    }
  }

  private static Path kept(Path record) {
    return record.resolveSibling(record.getFileName() + ".unreadable-backup");
  }

  private void setCurrentBoard() {
    Lizzie.board.setHistory(SGFParser.parseSgf(CURRENT, true));
  }

  private Path metadataFile() {
    return directory.resolve("save/save");
  }

  private Path slot(String name) {
    return directory.resolve("save").resolve(name);
  }

  private Path slot(int index, String extension) {
    return directory.resolve("save/autoGame" + index + "." + extension);
  }

  static class RecoveryFrame extends LizzieFrame {
    @Override
    public void redrawBoardrendererBackground() {}

    File loadedFile;
    String loadedSgf;
    JSONObject metadataAtLoad;
    int recoveryFailures;
    String recoveryWarning;
    boolean failToOpen;
    private String draft;
    private AutomaticRecord opening;
    java.util.Set<Path> heldRecords;

    @Override
    protected void replaceAutomaticSgf(Path file, String sgf) throws IOException {
      if (heldRecords != null && heldRecords.contains(file)) throw new IOException("held: " + file);
      super.replaceAutomaticSgf(file, sgf);
    }

    void typeComment(String text) {
      commentEditPane = new javax.swing.JScrollPane();
      draft = text;
    }

    @Override
    public void setCommentEditable(boolean editable) {
      assertFalse(editable);
      commentEditPane.setVisible(false);
      Lizzie.board.getHistory().getCurrentHistoryNode().getData().setAuthoredComment(draft);
    }

    @Override
    public void resetTitle() {}

    @Override
    protected void savedGameEditFailed(IOException failure) {
      assertTrue(SwingUtilities.isEventDispatchThread());
      recoveryFailures++;
      recoveryWarning = failure.getMessage();
    }

    /** Null means that the file does not open. */
    protected BoardHistoryList parse(String sgf) {
      return SGFParser.parseSgf(sgf, true);
    }

    /** What was read opens, not what the file holds by now. */
    @Override
    protected boolean openAutomaticRecord(AutomaticRecord record) {
      opening = record;
      try {
        return loadFile(record.path().toFile(), true, true);
      } finally {
        opening = null;
      }
    }

    @Override
    public boolean loadFile(File file, boolean fromTemp, boolean showHint) {
      assertTrue(SwingUtilities.isEventDispatchThread());
      if (failToOpen) return false;
      try {
        loadedFile = file;
        loadedSgf = opening != null ? opening.sgf() : SgfFileReader.read(file.toPath());
        metadataAtLoad =
            new JSONObject(
                    Files.readString(
                        Lizzie.config.getWorkDirectory().toPath().resolve("save/save")))
                .getJSONObject("save");
        BoardHistoryList history = parse(loadedSgf);
        if (history == null) return false;
        Lizzie.board.setHistory(history);
        return true;
      } catch (IOException failure) {
        throw new AssertionError(failure);
      }
    }

    @Override
    public void refresh() {}

    @Override
    public void refresh(int mode) {}

    @Override
    public void clearKataEstimate() {}

    @Override
    public void requestProblemListRefresh() {}

    @Override
    public void refreshProblemListSnapshot() {}

    @Override
    public Image saveMainBoardToImageOri() {
      return new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
    }
  }
}
