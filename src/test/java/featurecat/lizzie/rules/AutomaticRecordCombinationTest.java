package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.SgfSaveTestSupport;
import featurecat.lizzie.util.AutomaticSaveIntent;
import featurecat.lizzie.util.DeletedAutomaticRecord;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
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
 * Every state of the board, both automatic records, the save intent, the way the app starts and what
 * the user deleted from the list, instead of chosen examples. A session starts, the board changes, the
 * app saves and closes, and the next session starts.
 *
 * <p>Every save is forced to the disk, so all combinations take minutes there. By default a subset
 * runs in which any three of these states meet in every possible way. Run them all with {@code
 * -Dkgnext.allCombinations=true}, preferably with {@code java.io.tmpdir} in memory, or a part of them
 * with {@code 1/4}, {@code 2/4} and so on.
 */
class AutomaticRecordCombinationTest {
  private static final String EXIT = "EXIT_GAME";
  private static final String PERIODIC = "PERIODIC_GAME";
  private static final String TYPED = "TYPED_NOW";
  private static final String OUTSIDE = "FROM_OUTSIDE";
  private final HeldFiles heldFiles = new HeldFiles();

  private enum BoardState {
    UNTOUCHED(false),
    RESIZED(false),
    RESIZED_BACK(false),
    ENGINE_KOMI(false),
    CHOSEN_KOMI(false),
    CLEARED(false),
    CLEARED_AND_RESIZED(false),
    UNDONE(false),
    COMMENT(true),
    PLAYER(true),
    /** A move that was tried during a sync, seen from the start of the game. */
    MOVE_BESIDE_PLACEHOLDER(true),
    MOVE(true);

    final boolean holdsNewContent;

    BoardState(boolean holdsNewContent) {
      this.holdsNewContent = holdsNewContent;
    }
  }

  private enum Record {
    GAME(true),
    ABSENT(false),
    DAMAGED(false),
    UNREADABLE(true),
    /** One byte of the comment is not UTF-8. The file still opens. */
    BAD_BYTE(true),
    /** The comment holds letters for which the detector names a charset unknown to Java. */
    HZ_LETTERS(true),
    /** The beginning is missing. Opening a file is tolerant enough to show the rest. */
    FRAGMENT(true),
    /** An older version saved an empty board. */
    EMPTY(false),
    /** The same with a name and a comment of nothing but blanks of several kinds. */
    BLANK_COMMENT(false),
    /** The first node only keeps the place of a remote move. The game is in the next variation. */
    BESIDE_PLACEHOLDER(true),
    /** Another program keeps it from being read, renamed or replaced until the app has closed. */
    HELD(true);

    /** Whether it holds something that must not be lost. */
    final boolean holdsGame;

    Record(boolean holdsGame) {
      this.holdsGame = holdsGame;
    }

    /** Recovery must not put anything else in place of the exit record. */
    boolean isWhole() {
      return holdsGame && this != UNREADABLE && this != FRAGMENT && this != HELD;
    }

    boolean holdsNothing() {
      return this == ABSENT || this == EMPTY || this == BLANK_COMMENT;
    }
  }

  private enum Intent {
    NONE,
    FOR_EXIT,
    FOR_PERIODIC,
    DAMAGED,
    UNREADABLE
  }

  private enum Start {
    WITHOUT_LAST_GAME,
    WITH_LAST_GAME,
    /** The user opens a file with the app. */
    WITH_NAMED_FILE
  }

  /** What happens to the periodic record before the app closes. */
  private enum Saves {
    ONLY_AT_THE_END,
    PERIODIC_FIRST,
    /** Something else, such as a sync, replaces it between two periodic saves. */
    REPLACED_BY_A_GAME,
    REPLACED_BY_A_DAMAGED_GAME;

    boolean isReplaced() {
      return this == REPLACED_BY_A_GAME || this == REPLACED_BY_A_DAMAGED_GAME;
    }
  }

  /** What the saved-game list says about a deletion. */
  private enum Deletion {
    NONE,
    EXIT,
    PERIODIC,
    /** The exit record was deleted, and then a save replaced it but never reached the manifest. */
    EXIT_BEFORE_THE_GAME,
    /** An older version deleted the exit record and wrote nothing but the index. */
    EXIT_WITHOUT_CONTENT
  }

  private record Combination(
      BoardState board, Record exit, Record periodic, boolean active, Intent intent,
      Start start, Saves saves, Deletion deletion) {
    boolean isPossible() {
      // Otherwise the app has written nothing that could be replaced.
      if (saves.isReplaced() && (!board.holdsNewContent || periodic == Record.HELD)) return false;
      // A valid intent names the game that was written after it.
      if (intent == Intent.FOR_EXIT && !exit.isWhole() && exit != Record.HELD) return false;
      if (intent == Intent.FOR_PERIODIC && !periodic.isWhole() && periodic != Record.HELD) {
        return false;
      }
      return switch (deletion) {
        case NONE -> true;
        // Deleting the periodic record also makes it inactive.
        case PERIODIC -> periodic != Record.ABSENT && !active;
        default -> exit != Record.ABSENT;
      };
    }

    int[] states() {
      return new int[] {
        board.ordinal(), exit.ordinal(), periodic.ordinal(), active ? 1 : 0,
        intent.ordinal(), start.ordinal(), saves.ordinal(), deletion.ordinal()
      };
    }

    /** A pending intent for the same record says that it was saved again after the deletion. */
    boolean isDeleted(String game) {
      return game.equals(EXIT)
          ? deletion == Deletion.EXIT
              && exit.holdsGame && exit != Record.UNREADABLE
              && intent != Intent.FOR_EXIT
          : deletion == Deletion.PERIODIC
              && periodic.holdsGame && periodic != Record.UNREADABLE
              && intent != Intent.FOR_PERIODIC;
    }
  }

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
    int failed = 0;
    int combinations = 0;
    String part = System.getProperty("kgnext.allCombinations", "false");
    boolean all = !part.equals("false");
    int[] share = part.contains("/")
        ? java.util.Arrays.stream(part.split("/")).mapToInt(Integer::parseInt).toArray()
        : new int[] {1, 1};
    int position = 0;
    for (Combination combination : all ? combinations() : coverEveryThreeStates(combinations())) {
      if (position++ % share[1] != share[0] - 1) continue;
      combinations++;
      int before = problems.size();
      try {
        check(combination, problems);
      } catch (Exception | AssertionError failure) {
        problems.add(combination + ": " + failure);
      }
      if (problems.size() > before) failed++;
    }
    assertTrue(combinations > (all ? 100000 / share[1] : 400), "ran " + combinations);
    assertEquals(
        "",
        String.join("\n", problems.subList(0, Math.min(25, problems.size()))),
        failed + " of " + combinations + " combinations, " + problems.size() + " problems");
  }

  private static List<Combination> combinations() {
    List<Combination> all = new ArrayList<>();
    for (BoardState board : BoardState.values()) {
      for (Record exit : Record.values()) {
        for (Record periodic : Record.values()) {
          for (boolean active : new boolean[] {false, true}) {
            for (Intent intent : Intent.values()) {
              for (Start start : Start.values()) {
                for (Saves saves : Saves.values()) {
                  for (Deletion deletion : Deletion.values()) {
                    Combination combination =
                        new Combination(
                            board, exit, periodic, active, intent, start, saves, deletion);
                    if (combination.isPossible()) all.add(combination);
                  }
                }
              }
            }
          }
        }
      }
    }
    return all;
  }

  /** Takes the combinations first that add the most. The result is the same in every run. */
  private static List<Combination> coverEveryThreeStates(List<Combination> all) {
    List<Combination> chosen = new ArrayList<>();
    BitSet covered = new BitSet();
    for (int least = 56; least > 0; least--) {
      for (Combination combination : all) {
        int[] threes = threeStates(combination);
        if (java.util.Arrays.stream(threes).filter(three -> !covered.get(three)).count() < least) {
          continue;
        }
        for (int three : threes) covered.set(three);
        chosen.add(combination);
      }
    }
    return chosen;
  }

  private static int[] threeStates(Combination combination) {
    int[] states = combination.states();
    int[] result = new int[56];
    int kind = 0;
    for (int a = 0; a < states.length; a++) {
      for (int b = a + 1; b < states.length; b++) {
        for (int c = b + 1; c < states.length; c++) {
          // No state has more than sixteen values.
          result[kind] = (kind++ << 12) | (states[a] << 8) | (states[b] << 4) | states[c];
        }
      }
    }
    return result;
  }

  private void check(Combination combination, List<String> problems) throws Exception {
    writeRecords(combination);
    Set<String> last = lastGames(combination);

    boolean resume = combination.start() == Start.WITH_LAST_GAME;
    config.autoResume = resume;
    var frame = start(combination);
    String opened = frame.loadedSgf == null ? "" : frame.loadedSgf;
    checkNothingDeletedOpened(combination, frame.loadedSgf, problems);
    change(combination.board());
    if (combination.saves() != Saves.ONLY_AT_THE_END) {
      frame.saveAutoGame(2);
      SwingUtilities.invokeAndWait(() -> {});
    }
    if (combination.saves().isReplaced()) {
      String game = game(OUTSIDE + " (now)");
      if (combination.saves() == Saves.REPLACED_BY_A_DAMAGED_GAME) {
        game = game.substring(0, game.length() - 2);
      }
      Files.writeString(directory.resolve("save/autoGame2.sgf"), game);
      if (!frame.saveAutoGame(2)) problems.add(combination + ": no save after the replacement");
      SwingUtilities.invokeAndWait(() -> {});
    }
    boolean closed = frame.saveAutoGame(1);
    // A new game has no place then. Nothing else keeps the app open.
    boolean nowhere = combination.board().holdsNewContent
        && combination.exit() == Record.HELD && combination.periodic() == Record.HELD;
    if (closed == nowhere) problems.add(combination + ": closed " + closed);
    SwingUtilities.invokeAndWait(() -> {});
    release();
    frame.held = List.of();
    if (nowhere && !frame.saveAutoGame(1)) problems.add(combination + ": still open");

    // A new game replaces the one that was opened before, as always. It also replaces the last one
    // when the user does not want that to open and nothing was wrong with the records.
    Set<String> mustStay = new HashSet<>(last);
    if (combination.board().holdsNewContent) {
      mustStay.removeIf(
          game -> opened.contains(game) || (!resume && isSettled(combination)));
    }
    // Like any other game that nobody opened, it only goes when the last one is not wanted.
    boolean replacedUnseen = combination.saves() == Saves.REPLACED_BY_A_DAMAGED_GAME
        || (combination.saves() == Saves.REPLACED_BY_A_GAME && resume);
    if (replacedUnseen) mustStay.add(OUTSIDE);
    if (isInOrder(combination) && !replacedUnseen
        && (!resume || opened.contains("GAME") || last.isEmpty())) {
      for (String name : copies()) problems.add(combination + ": needless " + name);
    }
    Set<String> kept = keptGames();
    for (String game : mustStay) {
      if (!kept.contains(game)) problems.add(combination + ": lost " + game);
    }
    config.saveBoard = new JSONObject(Files.readString(directory.resolve("save/save")));
    config.saveBoardConfig = config.saveBoard.getJSONObject("save");
    config.autoResume = true;
    var next = start(null);
    // A damaged record is tried first. The first periodic save sets it aside and opens the next.
    if (next.loadedSgf == null) next.saveAutoGame(2);
    SwingUtilities.invokeAndWait(() -> {});
    checkNothingDeletedOpened(combination, next.loadedSgf, problems);
    if (combination.board().holdsNewContent) {
      if (!holdsTheNewContent(combination.board())) {
        problems.add(combination + ": the new game does not open, but " + next.loadedSgf);
      }
    } else if (last.size() == 1
        && kept.containsAll(last)
        && isReadable(combination)
        && !isIntendedRecordDamaged(combination)
        && !mayBeOlderThanTheDeletedGame(combination)
        && !isOlderGameWithAnotherKomi(combination, opened, last)) {
      if (next.loadedSgf == null || !next.loadedSgf.contains(last.iterator().next())) {
        problems.add(combination + ": " + last + " does not open, but " + next.loadedSgf);
      }
    }
    Set<String> stillKept = keptGames();
    for (String game : mustStay) {
      if (kept.contains(game) && !stillKept.contains(game)) {
        problems.add(combination + ": the next start lost " + game);
      }
    }
  }

  private static void checkNothingDeletedOpened(
      Combination combination, String loaded, List<String> problems) {
    if (loaded == null) return;
    for (String game : List.of(EXIT, PERIODIC)) {
      if (combination.isDeleted(game) && loaded.contains(game)) {
        problems.add(combination + ": opened the deleted " + game);
      }
    }
    // The exit record was the last game. The older periodic one must not take its place.
    if (combination.isDeleted(EXIT)
        && combination.intent() == Intent.NONE
        && !combination.active()
        && loaded.contains(PERIODIC)) {
      problems.add(combination + ": opened an older game instead of the deleted one");
    }
  }

  /** What the app can find out before a new game replaces anything. Later the file is free again. */
  private static boolean isHidden(Combination combination, Record record) {
    return record == Record.HELD && combination.board().holdsNewContent;
  }

  /** The games that nothing newer replaces. Without a clear answer both records count. */
  private static Set<String> lastGames(Combination combination) {
    boolean exit = combination.exit().holdsGame;
    boolean periodic = combination.periodic().holdsGame;
    Set<String> games = new HashSet<>();
    switch (combination.intent()) {
      case FOR_EXIT -> games.add(EXIT);
      case FOR_PERIODIC -> games.add(PERIODIC);
      case DAMAGED, UNREADABLE -> {
        if (exit) games.add(EXIT);
        if (periodic) games.add(PERIODIC);
      }
      case NONE -> {
        // While the last game is damaged, the other one may be the last good one.
        if (!isSettled(combination)) {
          if (exit) games.add(EXIT);
          if (periodic) games.add(PERIODIC);
        } else if (!isLastDeleted(combination)) {
          games.add(isPeriodicLast(combination) ? PERIODIC : EXIT);
          games.removeIf(game -> !(game.equals(EXIT) ? exit : periodic));
        }
      }
    }
    games.removeIf(combination::isDeleted);
    return games;
  }

  /** Nobody can tell then whether the inactive periodic record is newer. It is only kept. */
  private static boolean mayBeOlderThanTheDeletedGame(Combination combination) {
    return combination.deletion() == Deletion.EXIT
        && combination.intent() == Intent.DAMAGED
        && !combination.active();
  }

  /** An older game opened while the last one was held. With another komi it is a game to save. */
  private static boolean isOlderGameWithAnotherKomi(
      Combination combination, String opened, Set<String> last) {
    return (combination.board() == BoardState.ENGINE_KOMI
            || combination.board() == BoardState.CHOSEN_KOMI)
        && !opened.isEmpty() && last.stream().noneMatch(opened::contains);
  }

  private static boolean isReadable(Combination combination) {
    // The app waits for a file that cannot be read while there is no new game to save.
    return combination.exit() != Record.UNREADABLE
        && combination.periodic() != Record.UNREADABLE
        && combination.intent() != Intent.UNREADABLE;
  }

  private static boolean isPeriodicLast(Combination combination) {
    return switch (combination.intent()) {
      case FOR_EXIT -> false;
      case FOR_PERIODIC -> true;
      default -> {
        boolean periodic = combination.active();
        Record newest = periodic ? combination.periodic() : combination.exit();
        // Deleting an empty record does not bring back an older game either.
        boolean deleted = combination.deletion() == Deletion.EXIT && !periodic;
        yield newest.holdsNothing() && !deleted ? !periodic : periodic;
      }
    };
  }

  private static boolean isLastDeleted(Combination combination) {
    boolean periodic = isPeriodicLast(combination);
    Record last = periodic ? combination.periodic() : combination.exit();
    return combination.deletion() == (periodic ? Deletion.PERIODIC : Deletion.EXIT)
        && last != Record.UNREADABLE && !isHidden(combination, last)
        && combination.intent() != (periodic ? Intent.FOR_PERIODIC : Intent.FOR_EXIT);
  }

  /** Whether the records say for certain which game is the last one, and it is whole. */
  private static boolean isSettled(Combination combination) {
    Record last = isPeriodicLast(combination) ? combination.periodic() : combination.exit();
    return combination.intent() != Intent.DAMAGED
        && combination.intent() != Intent.UNREADABLE
        && !isIntendedRecordDamaged(combination)
        && !isHidden(combination, last)
        && (last.isWhole() || last == Record.HELD || last.holdsNothing()
            || isLastDeleted(combination));
  }

  /** Then nothing may be left beside the records. */
  private static boolean isInOrder(Combination combination) {
    return isSettled(combination)
        && combination.exit() != Record.UNREADABLE && combination.exit() != Record.HELD
        && combination.periodic() != Record.UNREADABLE && combination.periodic() != Record.HELD;
  }

  private List<String> copies() throws IOException {
    try (var files = Files.list(directory.resolve("save"))) {
      return files.map(file -> file.getFileName().toString())
          .filter(name -> name.contains("-copy") || name.contains("backup")).toList();
    }
  }

  /** Also under another name: here an unreadable file can be renamed. */
  private void release() throws IOException {
    heldFiles.releaseAll();
    Path save = directory.resolve("save");
    if (!Files.exists(save)) return;
    try (var files = Files.list(save)) {
      files.forEach(file -> file.toFile().setReadable(true));
    }
  }

  /** Its content does not match the intent any more, so nobody can tell whether it is the new one. */
  private static boolean isIntendedRecordDamaged(Combination combination) {
    return switch (combination.intent()) {
      case FOR_EXIT -> combination.exit() == Record.BAD_BYTE;
      case FOR_PERIODIC -> combination.periodic() == Record.BAD_BYTE;
      default -> false;
    };
  }

  /** Null means the next session, when no other program is in the way any more. */
  private StartedFrame start(Combination combination) throws Exception {
    // Another size also drops what an edit of the combination before could undo.
    Lizzie.board.reopenOnlyBoard(7, 7);
    Lizzie.board.reopenOnlyBoard(5, 5);
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    var frame = RulesLayerTestHarness.allocate(StartedFrame.class);
    frame.held = List.of();
    if (combination != null) {
      if (combination.exit() == Record.HELD) hold(1);
      if (combination.periodic() == Record.HELD) hold(2);
      frame.held = heldFiles.toRefuse();
    }
    Lizzie.frame = frame;
    boolean named = combination != null && combination.start() == Start.WITH_NAMED_FILE;
    frame.restoreStartupGame(named ? new String[] {"read"} : new String[0]);
    SwingUtilities.invokeAndWait(() -> {});
    return frame;
  }

  private void hold(int index) throws IOException {
    heldFiles.hold(directory.resolve("save/autoGame" + index + ".sgf"));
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
            case CLEARED_AND_RESIZED -> {
              board.clear(false);
              board.reopenOnlyBoardIfEmpty(13, 13);
            }
            case UNDONE -> {
              board.clear(false);
              board.editMove(new int[] {1, 1}, true, false);
              board.cleanedit();
            }
            case COMMENT -> board.getHistory().getStart().getData().comment = TYPED;
            case MOVE_BESIDE_PLACEHOLDER -> {
              board.getHistory().toStart();
              board.getHistory().pass(Stone.BLACK, true, true);
              board.getHistory().toStart();
              board.getHistory().place(4, 0, Stone.BLACK, true);
              board.getHistory().toStart();
            }
            case PLAYER -> info.setPlayerBlack(TYPED);
            case MOVE -> board.place(4, 0, Stone.BLACK);
          }
        });
  }

  private static boolean holdsTheNewContent(BoardState state) {
    BoardHistoryList history = Lizzie.board.getHistory();
    return switch (state) {
      case COMMENT -> TYPED.equals(history.getStart().getData().comment);
      case MOVE_BESIDE_PLACEHOLDER ->
          history.getStart().getVariations().stream()
              .anyMatch(node -> node.getData().stones[Board.getIndex(4, 0)] == Stone.BLACK);
      case PLAYER -> TYPED.equals(history.getGameInfo().getPlayerBlack());
      case MOVE -> history.getData().stones[Board.getIndex(4, 0)] == Stone.BLACK;
      default -> throw new AssertionError(state);
    };
  }

  private void writeRecords(Combination combination) throws Exception {
    SgfSaveTestSupport.awaitPending();
    Path save = directory.resolve("save");
    release();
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
    Path exit = save.resolve("autoGame1.sgf");
    Path periodic = save.resolve("autoGame2.sgf");
    if (combination.deletion() == Deletion.EXIT_BEFORE_THE_GAME) {
      Files.writeString(exit, "(;SZ[5]C[DELETED_BEFORE])");
      DeletedAutomaticRecord.mark(config.saveBoardConfig, 1, exit);
      Files.delete(exit);
    }
    writeRecord(combination.exit(), exit, EXIT);
    writeRecord(combination.periodic(), periodic, PERIODIC);
    switch (combination.deletion()) {
      case EXIT -> DeletedAutomaticRecord.mark(config.saveBoardConfig, 1, exit);
      case PERIODIC -> DeletedAutomaticRecord.mark(config.saveBoardConfig, 2, periodic);
      case EXIT_WITHOUT_CONTENT -> config.saveBoardConfig.put("save-auto-game-index1", -2);
      case NONE, EXIT_BEFORE_THE_GAME -> {}
    }
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig);
    config.saveTempBoard();
    Path marker = save.resolve("automatic-save-intent.json");
    switch (combination.intent()) {
      case NONE -> {}
      case FOR_EXIT ->
          AutomaticSaveIntent.write(
              directory, 1, intended(combination.exit(), EXIT), config.saveBoardConfig);
      case FOR_PERIODIC ->
          AutomaticSaveIntent.write(
              directory, 2, intended(combination.periodic(), PERIODIC), config.saveBoardConfig);
      case DAMAGED -> Files.writeString(marker, "{broken");
      case UNREADABLE -> Files.createDirectory(marker);
    }
  }

  private static void writeRecord(Record record, Path file, String name) throws IOException {
    switch (record) {
      case GAME, HELD, BESIDE_PLACEHOLDER -> Files.writeString(file, intended(record, name));
      case EMPTY -> Files.writeString(file, "(;KM[7.5]SZ[5]AP[Lizzie])");
      case BLANK_COMMENT -> Files.writeString(file, "(;KM[7.5]SZ[5]AP[Lizzie]N[ ]C[ \u00a0\u2007\u202f\u200b ])");
      case ABSENT -> {}
      case DAMAGED -> Files.writeString(file, "no game");
      case BAD_BYTE ->
          Files.write(file, game(name + " \u00ff").getBytes(StandardCharsets.ISO_8859_1));
      case HZ_LETTERS -> Files.writeString(file, intended(record, name));
      case FRAGMENT -> Files.writeString(file, "\0\0\0;B[aa]C[" + name + "];W[bb])");
      // Reading a directory fails and renaming it works, as with a file without read permission.
      case UNREADABLE -> {
        Files.createDirectory(file);
        Files.writeString(file.resolve("content"), game(name));
      }
    }
  }

  /** What the app wrote before the file was damaged. */
  private static String intended(Record record, String name) {
    if (record == Record.BESIDE_PLACEHOLDER) {
      return "(;SZ[5](;DD[true])(;B[aa]C[" + name + " x];W[bb]))";
    }
    return game(record == Record.HZ_LETTERS ? name + " ~{VPND~}" : name + " x");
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
                  if (text.contains(OUTSIDE)) kept.add(OUTSIDE);
                } catch (IOException failure) {
                  throw new UncheckedIOException(failure);
                }
              });
    }
    return kept;
  }

  static final class StartedFrame extends AutomaticRecordKeepingTest.HoldingFrame {
    @Override
    protected BoardHistoryList parse(String sgf) {
      try {
        var game =
            SGFParser.prepareFileGame(
                SGFParser.prepareFileContent(sgf), SGFParser.ParseOptions.capture());
        // The fragment opens in the app. Its nodes do not matter here, only that it does.
        return game == null
            ? null
            : SGFParser.parseSgf(sgf.startsWith("(;") ? sgf : "(;SZ[5]C[opened]" + sgf.trim(), true);
      } catch (RuntimeException invalidSgf) {
        return null;
      }
    }

    @Override
    public boolean loadFile(File file, boolean fromTemp, boolean showHint) {
      return file.isFile() && super.loadFile(file, fromTemp, showHint);
    }
  }
}
