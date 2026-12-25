package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.ExactSnapshotRestoreProtocolFixture;
import featurecat.lizzie.analysis.GameInfo;
import featurecat.lizzie.analysis.Leelaz;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A step through the moves restores the engine later than it is asked for. The engine must end with
 * the game that is shown then, not with the one of the moment when the restore was captured.
 */
class BoardRestoreGameChangeTest {
  @TempDir Path tempDir;

  private Leelaz previousSecondary;
  private RulesLayerTestHarness rules;
  private final List<String> positions = new ArrayList<>();
  private ExactSnapshotRestoreProtocolFixture.Transport written;
  private Leelaz engine;

  @BeforeEach
  void setUp() throws Exception {
    previousSecondary = Lizzie.leelaz2;
    rules = RulesLayerTestHarness.open(19);
    Lizzie.config = ConfigTestHelper.createForTests(tempDir);
    Lizzie.leelaz2 = null;
    EngineManager.isEmpty = false;
    engine = new Leelaz("");
    written =
        ExactSnapshotRestoreProtocolFixture.installAsync(
            engine,
            command -> {
              if (command.startsWith("loadsgf ")) {
                positions.add(Files.readString(Path.of(command.substring(8))));
              }
              return ExactSnapshotRestoreProtocolFixture.Response.success();
            });
    engine.started = engine.isLoaded = engine.isKatago = true;
    engine.komi = 7.5f;
    Lizzie.setPrimaryEngine(engine);
  }

  @AfterEach
  void tearDown() throws Exception {
    written.close();
    rules.close();
    Lizzie.leelaz2 = previousSecondary;
  }

  enum When {
    /** An earlier restore still waits for its answer. */
    BEFORE_THE_RESTORE_IS_SENT,
    /** The restore was found to be current, but its komi is not in the queue yet. */
    AS_THE_RESTORE_IS_SENT
  }

  @ParameterizedTest
  @CsvSource({
    "false, BEFORE_THE_RESTORE_IS_SENT, 6.5, 8.5",
    "false, BEFORE_THE_RESTORE_IS_SENT, 6.5, 7.5",
    "true, BEFORE_THE_RESTORE_IS_SENT, 6.5, 8.5",
    "false, AS_THE_RESTORE_IS_SENT, 6.5, 8.5",
    // The default komi, which a restore names only if the engine may have another one.
    "false, AS_THE_RESTORE_IS_SENT, 6.5, 7.5"
  })
  void aStepBackKeepsTheKomiChangedMeanwhile(boolean setup, When when, double before, double after)
      throws Exception {
    Runnable[] asSent = {() -> {}};
    Board board =
        new Board() {
          @Override
          public void clearAfterMove() {}

          @Override
          void beforeHistoryNavigationRootReplayCommand(String command) {
            Runnable change = asSent[0];
            asSent[0] = () -> {};
            change.run();
          }
        };
    Lizzie.board = board;
    BoardData root = BoardData.empty(19, 19);
    if (setup) root.stones[Board.getIndex(15, 15)] = Stone.BLACK;
    BoardHistoryList history = new BoardHistoryList(root);
    board.setHistory(history);
    history.place(3, 3, Stone.BLACK, false);
    history.place(15, 3, Stone.WHITE, false);
    GameInfo game = history.getGameInfo();
    game.setKomi(before);
    engine.sendCommand("komi " + before);
    history.previous();

    Method prepare =
        Board.class.getDeclaredMethod("prepareHistoryNavigationRestore", boolean.class);
    prepare.setAccessible(true);
    Object restore = prepare.invoke(board, false);
    Method run = Board.class.getDeclaredMethod("runHistoryNavigationRestore", restore.getClass());
    run.setAccessible(true);
    // As the dialog for the komi does.
    Runnable change =
        () -> {
          game.setKomi(after);
          game.changeKomi();
          engine.sendCommand("komi " + after);
        };
    if (when == When.AS_THE_RESTORE_IS_SENT) {
      asSent[0] = change;
      run.invoke(board, restore);
    } else {
      CountDownLatch mayRestore = new CountDownLatch(1);
      ExecutorService queue = restoreQueue();
      queue.submit(
          () -> {
            mayRestore.await();
            return null;
          });
      try {
        // While the board is locked, the restore goes to the queue.
        synchronized (board) {
          run.invoke(board, restore);
        }
        change.run();
      } finally {
        mayRestore.countDown();
      }
      queue.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }

    List<String> sent = written.commands();
    List<String> komi = sent.stream().filter(line -> line.startsWith("komi ")).toList();
    assertEquals(after, game.getKomi());
    if (setup) {
      String position = positions.get(positions.size() - 1);
      assertTrue(position.contains("KM[" + after + "]"), position);
      // Rules changed meanwhile are never taken back: a restore does not name any.
      assertFalse(position.contains("RU["), position);
      assertTrue(sent.lastIndexOf("komi " + after) < sent.size() - 1, sent.toString());
    } else {
      assertEquals("komi " + after, komi.get(komi.size() - 1), sent.toString());
    }
    assertFalse(sent.stream().anyMatch(line -> line.contains("rules")), sent.toString());
    // The engine must still have been brought to the position after the first move.
    int start = Math.max(sent.lastIndexOf("clear_board"), lastLoad(sent));
    assertEquals(
        List.of("play B D16"),
        sent.subList(start + 1, sent.size()).stream()
            .filter(line -> line.startsWith("play "))
            .toList(),
        sent.toString());
  }

  private static int lastLoad(List<String> sent) {
    for (int index = sent.size() - 1; index >= 0; index--) {
      if (sent.get(index).startsWith("loadsgf ")) return index;
    }
    return -1;
  }

  private static ExecutorService restoreQueue() throws Exception {
    Field queue = Board.class.getDeclaredField("HISTORY_RESTORE_EXECUTOR");
    queue.setAccessible(true);
    return (ExecutorService) queue.get(null);
  }
}
