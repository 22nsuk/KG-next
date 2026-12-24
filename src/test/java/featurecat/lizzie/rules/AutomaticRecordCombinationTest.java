package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.SgfSaveTestSupport;
import featurecat.lizzie.util.AutomaticSaveIntent;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every state of the board, both automatic records, the save intent and the resume setting, instead
 * of chosen examples. A session starts, the board changes, the app saves and closes, and the next
 * session starts.
 */
class AutomaticRecordCombinationTest {
  private static final String EXIT = "EXIT_GAME";
  private static final String PERIODIC = "PERIODIC_GAME";
  private static final String TYPED = "TYPED_NOW";

  private enum BoardState {
    UNTOUCHED(false),
    RESIZED(false),
    RESIZED_BACK(false),
    ENGINE_KOMI(false),
    CHOSEN_KOMI(false),
    CLEARED(false),
    UNDONE(false),
    COMMENT(true),
    PLAYER(true),
    MOVE(true);

    final boolean holdsNewContent;

    BoardState(boolean holdsNewContent) {
      this.holdsNewContent = holdsNewContent;
    }
  }

  private enum Record {
    GAME,
    ABSENT,
    DAMAGED,
    UNREADABLE
  }

  private enum Intent {
    NONE,
    FOR_EXIT,
    FOR_PERIODIC,
    DAMAGED,
    UNREADABLE
  }

  private record Combination(
      BoardState board, Record exit, Record periodic, boolean active, Intent intent,
      boolean resume, boolean periodicSaveFirst) {}

  @TempDir Path directory;
  private RulesLayerTestHarness rules;
  private Config config;
  private File previousCurFile;

  @BeforeEach
  void prepare() throws Exception {
    SgfSaveTestSupport.awaitPending();
    rules = RulesLayerTestHarness.open();
    previousCurFile = LizzieFrame.curFile;
    config = ConfigTestHelper.createForTests(directory);
    config.playSound = false;
    Lizzie.config = config;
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
  void closingAlwaysWorksAndNoCombinationLosesTheLastGameOrTheNewOne() throws Exception {
    List<String> problems = new ArrayList<>();
    int combinations = 0;
    for (Combination combination : combinations()) {
      combinations++;
      try {
        check(combination, problems);
      } catch (Exception | AssertionError failure) {
        problems.add(combination + ": " + failure);
      }
    }
    assertTrue(combinations > 2000, "ran " + combinations);
    assertEquals(
        "",
        String.join("\n", problems.subList(0, Math.min(25, problems.size()))),
        problems.size() + " of " + combinations + " combinations");
  }

  private static List<Combination> combinations() {
    List<Combination> all = new ArrayList<>();
    for (BoardState board : BoardState.values()) {
      for (Record exit : Record.values()) {
        for (Record periodic : Record.values()) {
          for (boolean active : new boolean[] {false, true}) {
            for (Intent intent : Intent.values()) {
              // A valid intent names the game that was written after it.
              if (intent == Intent.FOR_EXIT && exit != Record.GAME) continue;
              if (intent == Intent.FOR_PERIODIC && periodic != Record.GAME) continue;
              for (boolean resume : new boolean[] {false, true}) {
                for (boolean first : new boolean[] {false, true}) {
                  all.add(
                      new Combination(board, exit, periodic, active, intent, resume, first));
                }
              }
            }
          }
        }
      }
    }
    return all;
  }

  private void check(Combination combination, List<String> problems) throws Exception {
    writeRecords(combination);
    Set<String> last = lastGames(combination);

    config.autoResume = combination.resume();
    var frame = start();
    boolean opened = frame.loadedSgf != null;
    change(combination.board());
    if (combination.periodicSaveFirst()) {
      frame.saveAutoGame(2);
      SwingUtilities.invokeAndWait(() -> {});
    }
    if (!frame.saveAutoGame(1)) problems.add(combination + ": the app cannot close");
    SwingUtilities.invokeAndWait(() -> {});

    // A new game replaces the last one as always when that was opened before, or when the user
    // does not want it to open and nothing was wrong with the records.
    boolean replaced =
        combination.board().holdsNewContent
            && (opened || (!combination.resume() && isSettled(combination)));
    Set<String> kept = keptGames();
    if (!replaced) {
      for (String game : last) {
        if (!kept.contains(game)) problems.add(combination + ": lost " + game);
      }
    }
    config.saveBoard = new JSONObject(Files.readString(directory.resolve("save/save")));
    config.saveBoardConfig = config.saveBoard.getJSONObject("save");
    config.autoResume = true;
    var next = start();
    // A damaged record is tried first. The first periodic save sets it aside and opens the next.
    if (next.loadedSgf == null) next.saveAutoGame(2);
    SwingUtilities.invokeAndWait(() -> {});
    if (combination.board().holdsNewContent) {
      if (!holdsTheNewContent(combination.board())) {
        problems.add(combination + ": the new game does not open, but " + next.loadedSgf);
      }
    } else if (last.size() == 1 && kept.containsAll(last) && isReadable(combination)) {
      if (next.loadedSgf == null || !next.loadedSgf.contains(last.iterator().next())) {
        problems.add(combination + ": " + last + " does not open, but " + next.loadedSgf);
      }
    }
    Set<String> stillKept = keptGames();
    if (!replaced) {
      for (String game : last) {
        if (kept.contains(game) && !stillKept.contains(game)) {
          problems.add(combination + ": the next start lost " + game);
        }
      }
    }
  }

  /** The games that nothing newer replaces. Without a clear answer both records count. */
  private static Set<String> lastGames(Combination combination) {
    boolean exit = holdsGame(combination.exit());
    boolean periodic = holdsGame(combination.periodic());
    Set<String> games = new HashSet<>();
    switch (combination.intent()) {
      case FOR_EXIT -> games.add(EXIT);
      case FOR_PERIODIC -> games.add(PERIODIC);
      case DAMAGED, UNREADABLE -> {
        if (exit) games.add(EXIT);
        if (periodic) games.add(PERIODIC);
      }
      case NONE -> {
        if (combination.active() && periodic) games.add(PERIODIC);
        if (exit && (!combination.active() || combination.periodic() != Record.GAME)) {
          games.add(EXIT);
        }
      }
    }
    return games;
  }

  private static boolean holdsGame(Record record) {
    return record == Record.GAME || record == Record.UNREADABLE;
  }

  private static boolean isReadable(Combination combination) {
    // The app waits for a file that cannot be read while there is no new game to save.
    return combination.exit() != Record.UNREADABLE
        && combination.periodic() != Record.UNREADABLE
        && combination.intent() != Intent.UNREADABLE;
  }

  private static boolean isSettled(Combination combination) {
    return combination.intent() != Intent.DAMAGED
        && combination.intent() != Intent.UNREADABLE
        && !(combination.intent() == Intent.NONE
            && combination.active()
            && combination.periodic() == Record.UNREADABLE);
  }

  private AutomaticSaveRecoveryTest.RecoveryFrame start() throws Exception {
    // Another size also drops what an edit of the combination before could undo.
    Lizzie.board.reopenOnlyBoard(7, 7);
    Lizzie.board.reopenOnlyBoard(5, 5);
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    var frame = RulesLayerTestHarness.allocate(StartedFrame.class);
    Lizzie.frame = frame;
    frame.restoreStartupGame(new String[0]);
    SwingUtilities.invokeAndWait(() -> {});
    return frame;
  }

  private static void change(BoardState state) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          Board board = Lizzie.board;
          var info = board.getHistory().getGameInfo();
          switch (state) {
            case UNTOUCHED -> {}
            case RESIZED -> board.reopenOnlyBoardIfEmpty(13, 13);
            case RESIZED_BACK -> {
              board.reopenOnlyBoardIfEmpty(13, 13);
              board.reopenOnlyBoardIfEmpty(5, 5);
            }
            case ENGINE_KOMI -> info.setKomiNoMenu(6.5);
            case CHOSEN_KOMI -> {
              info.setKomiNoMenu(0.5);
              info.changeKomi();
            }
            case CLEARED -> board.clear(false);
            case UNDONE -> {
              board.clear(false);
              board.editMove(new int[] {1, 1}, true, false);
              board.cleanedit();
            }
            case COMMENT -> board.getHistory().getStart().getData().comment = TYPED;
            case PLAYER -> info.setPlayerBlack(TYPED);
            case MOVE -> board.place(4, 0, Stone.BLACK);
          }
        });
  }

  private static boolean holdsTheNewContent(BoardState state) {
    BoardHistoryList history = Lizzie.board.getHistory();
    return switch (state) {
      case COMMENT -> TYPED.equals(history.getStart().getData().comment);
      case PLAYER -> TYPED.equals(history.getGameInfo().getPlayerBlack());
      case MOVE -> history.getData().stones[Board.getIndex(4, 0)] == Stone.BLACK;
      default -> throw new AssertionError(state);
    };
  }

  private void writeRecords(Combination combination) throws Exception {
    SgfSaveTestSupport.awaitPending();
    Path save = directory.resolve("save");
    if (Files.exists(save)) {
      try (var files = Files.walk(save)) {
        for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
      }
    }
    Files.createDirectories(save);
    config.saveBoardConfig =
        new JSONObject()
            .put("save-auto-game-index1", 1)
            .put("save-auto-game-index2", combination.active() ? -5 : -1);
    for (int index : new int[] {1, 2}) {
      config
          .saveBoardConfig
          .put("save-auto-game-time" + index, "time " + index)
          .put("save-auto-game-move-number" + index, 1)
          .put("save-auto-game-move-list" + index, "");
    }
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig);
    config.saveTempBoard();
    writeRecord(combination.exit(), save.resolve("autoGame1.sgf"), EXIT);
    writeRecord(combination.periodic(), save.resolve("autoGame2.sgf"), PERIODIC);
    Path marker = save.resolve("automatic-save-intent.json");
    switch (combination.intent()) {
      case NONE -> {}
      case FOR_EXIT ->
          AutomaticSaveIntent.write(directory, 1, game(EXIT), config.saveBoardConfig);
      case FOR_PERIODIC ->
          AutomaticSaveIntent.write(directory, 2, game(PERIODIC), config.saveBoardConfig);
      case DAMAGED -> Files.writeString(marker, "{broken");
      case UNREADABLE -> Files.createDirectory(marker);
    }
  }

  private static void writeRecord(Record record, Path file, String name) throws IOException {
    switch (record) {
      case GAME -> Files.writeString(file, game(name));
      case ABSENT -> {}
      case DAMAGED -> Files.writeString(file, "no game");
      // Reading a directory fails and renaming it works, as with a file without read permission.
      case UNREADABLE -> {
        Files.createDirectory(file);
        Files.writeString(file.resolve("content"), game(name));
      }
    }
  }

  private static String game(String name) {
    return "(;SZ[5]C[" + name + "];B[aa];W[bb])";
  }

  private Set<String> keptGames() throws IOException {
    Set<String> kept = new HashSet<>();
    try (var files = Files.walk(directory.resolve("save"))) {
      files
          .filter(Files::isRegularFile)
          .forEach(
              file -> {
                try {
                  String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                  if (text.contains(EXIT)) kept.add(EXIT);
                  if (text.contains(PERIODIC)) kept.add(PERIODIC);
                } catch (IOException failure) {
                  throw new UncheckedIOException(failure);
                }
              });
    }
    return kept;
  }

  static final class StartedFrame extends AutomaticSaveRecoveryTest.RecoveryFrame {
    @Override
    public boolean loadFile(File file, boolean fromTemp, boolean showHint) {
      if (!file.isFile()) return false;
      loadedSgf = null;
      if (super.loadFile(file, fromTemp, showHint)) return true;
      loadedSgf = null;
      return false;
    }
  }
}
