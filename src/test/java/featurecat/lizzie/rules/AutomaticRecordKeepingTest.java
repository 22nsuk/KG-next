package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.SgfSaveTestSupport;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Which automatic records a new game may replace, over several starts of the app. */
class AutomaticRecordKeepingTest {
  private static final String FIRST = "(;SZ[5]C[FIRST];B[aa])";
  private static final String SECOND = "(;SZ[5]C[SECOND];B[aa];W[bb])";
  private static final String EMPTY =
      "(;CA[UTF-8]SZ[5]KM[6.5]PW[]PB[]AP[KG-next: next-dev]RE[]PL[B]KGCM[KG-next/1][1])";

  @TempDir Path directory;
  private RulesLayerTestHarness rules;
  private Config config;
  private final HeldFiles heldFiles = new HeldFiles();
  private HoldingFrame frame;
  private File previousCurFile;

  @BeforeEach
  void prepare() throws Exception {
    SgfSaveTestSupport.awaitPending();
    rules = RulesLayerTestHarness.open();
    previousCurFile = LizzieFrame.curFile;
    config = ConfigTestHelper.createForTests(directory);
    config.playSound = false;
    config.autoResume = true;
    Lizzie.config = config;
  }

  @AfterEach
  void restore() throws Exception {
    try {
      SgfSaveTestSupport.awaitPending();
    } finally {
      heldFiles.releaseAll();
      LizzieFrame.curFile = previousCurFile;
      if (rules != null) rules.close();
    }
  }

  /** Another program keeps the last game from being read, renamed or replaced. */
  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void aHeldGameIsKeptOnceTheFileIsFree(boolean periodicFirst, boolean heldNextTimeToo)
      throws Exception {
    records(FIRST, SECOND, false);
    start(1);
    assertNull(frame.loadedSgf);
    play("NEW");
    if (periodicFirst) assertTrue(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1), "the app can close");
    assertKept("SECOND", "NEW");
    if (heldNextTimeToo) {
      start(1);
      assertTrue(frame.loadedSgf.contains("NEW"));
      play("NEWER");
      assertTrue(frame.saveAutoGame(1));
      assertKept("SECOND", "NEWER");
    }
    start();
    assertTrue(frame.loadedSgf.contains("NEW"));
    assertKept("FIRST", "SECOND", "NEW");
    var names = files().keySet();
    assertTrue(frame.saveAutoGame(1));
    start();
    assertEquals(names, files().keySet(), "kept once");
  }

  /** A sync or a restored backup changes the record that this session has just written. */
  @ParameterizedTest
  @CsvSource({
    "1, damaged, false, false, true", "1, damaged, false, true, true",
    "1, damaged, true, false, true", "1, damaged, true, true, true",
    "2, damaged, false, false, true", "2, damaged, false, true, true",
    "2, damaged, true, false, true", "2, damaged, true, true, true",
    "1, fragment, true, false, true", "2, fragment, true, false, true",
    "1, game, true, false, true", "2, game, true, false, true",
    "1, game, false, false, false", "2, game, false, false, false",
    "1, game, false, true, false", "2, game, false, true, false",
    "1, nothing, true, false, false", "2, nothing, true, false, false"
  })
  void aRecordThatSomethingElseChangedIsJudgedAsAfterARestart(
      int slot, String content, boolean resume, boolean restart, boolean kept) throws Exception {
    records(null, null, false);
    config.autoResume = resume;
    start();
    play("NEW");
    for (int i = 0; i < 2; i++) assertTrue(frame.saveAutoGame(slot));
    assertNoCopies();
    String outside =
        switch (content) {
          case "damaged" -> "(;SZ[5]C[my (note) text];B[aa];W[bb];B[c";
          case "fragment" -> ";B[aa]C[my (note) text];W[bb])";
          case "game" -> "(;SZ[5]C[my (note) text];B[aa])";
          default -> EMPTY;
        };
    Files.writeString(record(slot), outside);
    if (restart) start();
    play("NEWER");
    for (int i = 0; i < 2; i++) assertTrue(frame.saveAutoGame(slot));
    assertTrue(files().get("autoGame" + slot + ".sgf").contains("NEWER"));
    if (!kept) assertNoCopies();
    else {
      assertKept(outside);
      var others = files();
      others.keySet().removeIf(name -> name.matches("autoGame[12]\\.sgf"));
      assertEquals(List.of(outside), List.copyOf(others.values()), "kept once");
    }
  }

  /** The game that this session opened is not the one that the first save finds. */
  @ParameterizedTest
  @CsvSource({"true, true", "false, false"})
  void aGameThatTookThePlaceOfTheOpenedOneIsKept(boolean replaced, boolean kept) throws Exception {
    records(FIRST, null, false);
    start();
    assertEquals(FIRST, frame.loadedSgf);
    Files.writeString(record(1), replaced ? SECOND : FIRST);
    play("NEW");
    assertTrue(frame.saveAutoGame(1));
    if (kept) assertKept("SECOND", "NEW");
    else assertNoCopies();
  }

  /**
   * A sync or a restored backup replaces the last game right after the app has read it, each time
   * that it does: before judging, opening, promoting or replacing it. Only when the app noticed that
   * in time to open the new one, a later game takes its place as usual.
   */
  @ParameterizedTest
  @CsvSource({
    "1, 1, game", "1, 2, game", "2, 1, game", "2, 2, game",
    "1, 1, damaged", "1, 2, damaged", "2, 1, damaged", "2, 2, damaged"
  })
  void aGameThatArrivesAfterAnyReadingIsKept(int last, int saved, String arriving)
      throws Exception {
    String third =
        arriving.equals("game") ? "(;SZ[5]C[THIRD];B[cc])" : "(;SZ[5]C[my (THIRD) text];B[aa];W[b";
    int fired = 0;
    while (true) {
      records(FIRST, last == 2 ? SECOND : null, last == 2);
      int wanted = fired + 1;
      int[] readings = {0};
      begin(
          new String[0],
          () -> frame.afterReading =
              record -> {
                if (record.equals(record(last)) && ++readings[0] == wanted) write(record, third);
              });
      boolean seen = third.equals(frame.loadedSgf);
      play("NEW");
      assertTrue(frame.saveAutoGame(saved));
      if (readings[0] < wanted) break;
      fired++;
      frame.afterReading = null;
      play("NEWER");
      assertTrue(frame.saveAutoGame(1));
      assertKept("NEWER");
      if (!seen) assertKept(third);
      start();
      assertTrue(frame.loadedSgf.contains("NEWER"));
    }
    assertTrue(fired >= (last == 2 ? 1 : 2), "readings: " + fired);
  }

  /** The app gives up for now instead of replacing what it has not judged. */
  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void aRecordThatKeepsChangingIsNotReplaced(int slot) throws Exception {
    records(FIRST, null, false);
    start();
    play("NEW");
    if (slot == 2) assertTrue(frame.saveAutoGame(2));
    int[] arrived = {0};
    frame.afterReading =
        record -> {
          if (record.equals(record(slot))) write(record, "(;SZ[5]C[THIRD" + ++arrived[0] + "];B[cc])");
        };
    play("NEWER");
    assertFalse(frame.saveAutoGame(slot));
    assertEquals(3, arrived[0]);
    frame.afterReading = null;
    assertTrue(files().get("autoGame" + slot + ".sgf").contains("THIRD3"));
    assertTrue(frame.saveAutoGame(slot));
    assertKept("THIRD3", "NEWER");
  }

  /**
   * A sync replaces a record at the very moment at which it is kept, and may put it back before the
   * app looks again. The copy must hold what was judged, and what arrived is judged too.
   */
  @ParameterizedTest
  @CsvSource({
    "1, game, false", "1, game, true", "2, game, false", "2, game, true",
    "1, damaged, false", "1, damaged, true", "2, damaged, false", "2, damaged, true"
  })
  void aRecordThatChangesWhileItIsKeptIsNotLost(int slot, String content, boolean back)
      throws Exception {
    records(null, null, false);
    start();
    play("NEW");
    for (int i = 0; i < 2; i++) assertTrue(frame.saveAutoGame(slot));
    String judged =
        content.equals("game") ? "(;SZ[5]C[JUDGED];B[bb])" : "(;SZ[5]C[my (JUDGED) text];B[aa];W[b";
    write(record(slot), judged);
    int[] kept = {0};
    frame.beforeKeeping = record -> {
      if (record.equals(record(slot)) && ++kept[0] == 1) write(record, "(;SZ[5]C[ARRIVED];B[cc])");
    };
    frame.afterKeeping = record -> {
      if (back && record.equals(record(slot)) && kept[0] == 1) write(record, judged);
    };
    play("NEWER");
    assertTrue(frame.saveAutoGame(slot));
    assertTrue(files().get("autoGame" + slot + ".sgf").contains("NEWER"));
    assertEquals(back && content.equals("game") ? 1 : 2, kept[0], "judged again after a change");
    // Without a way back, the sync itself has replaced the damaged record by a good one.
    if (back || content.equals("game")) assertKept(judged);
    if (!back) assertKept("ARRIVED");
  }

  /** The damaged last game makes way, but a sync has just repaired it: that one is the last game. */
  @Test
  void aDamagedRecordThatIsRepairedWhileItMakesWayOpens() throws Exception {
    records(FIRST, "not an SGF", true);
    start();
    assertNull(frame.loadedSgf);
    frame.beforeKeeping = record -> {
      if (record.equals(record(2))) write(record, SECOND);
    };
    assertFalse(frame.saveAutoGame(2), "it opens the last game instead of saving");
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(SECOND, frame.loadedSgf);
    assertKept("SECOND");
  }

  private static void write(Path record, String sgf) {
    try {
      Files.writeString(record, sgf);
    } catch (IOException failure) {
      throw new java.io.UncheckedIOException(failure);
    }
  }

  /** An older game was shown, because nobody could tell which one is the last. It opens now. */
  @Test
  void aGameThatIsAboutToOpenGetsNoCopy() throws Exception {
    records(FIRST, SECOND, false);
    featurecat.lizzie.util.AutomaticSaveIntent.write(directory, 2, SECOND, config.saveBoardConfig);
    Path intent = directory.resolve("save/automatic-save-intent.json");
    begin(new String[0], () -> heldFiles.hold(intent));
    assertEquals(FIRST, frame.loadedSgf);
    release();
    frame.saveAutoGame(2);
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(SECOND, frame.loadedSgf);
    assertNoCopies();
  }

  /** Nobody can see whether the held record is still what this session wrote. */
  @Test
  void theOtherRecordIsKeptWhileTheLastOneCannotBeRead() throws Exception {
    records(FIRST, null, false);
    config.autoResume = false;
    start();
    play("NEW");
    assertTrue(frame.saveAutoGame(2));
    String damaged = "(;SZ[5]C[my (note) text];B[aa];W[bb];B[c";
    Files.writeString(record(2), damaged);
    heldFiles.hold(record(2));
    frame.held = heldFiles.toRefuse();
    play("NEWER");
    assertTrue(frame.saveAutoGame(1));
    assertKept(FIRST, "NEWER");
    release();
    assertTrue(frame.saveAutoGame(2));
    assertKept(FIRST, "NEWER", damaged);
  }

  /** An engine that starts sets its size, and an empty board loses its comment. Or a game arrives. */
  @ParameterizedTest
  @CsvSource({"1, false", "2, false", "1, true", "2, true"})
  void aBoardThatChangesDuringASaveReplacesNoGameWithNothing(int slot, boolean filled)
      throws Exception {
    boolean interrupted = true;
    for (int step = 1; interrupted; step++) {
      records(null, null, false);
      start();
      play("NEW");
      assertTrue(frame.saveAutoGame(slot));
      var board = RulesLayerTestHarness.allocate(ChangingBoard.class);
      board.startStonelist = new java.util.ArrayList<>();
      board.movelistwr = new java.util.ArrayList<>();
      Lizzie.board = board;
      BoardData start = BoardData.empty(filled ? 5 : 6, 5);
      if (!filled) start.comment = "note";
      Lizzie.board.setHistory(new BoardHistoryList(start));
      var game = SGFParser.parseSgf("(;SZ[5]C[ARRIVED];B[aa])", true);
      board.change = filled ? () -> board.setHistory(game) : () -> board.reopenOnlyBoardIfEmpty(13, 13);
      board.stepsLeft = step;
      assertTrue(frame.saveAutoGame(slot), "step " + step);
      interrupted = board.stepsLeft == 0;
      board.stepsLeft = 0;
      if (board.changing != null) {
        board.changing.join(10_000);
        assertFalse(board.changing.isAlive());
      }
      String saved = files().get("autoGame" + slot + ".sgf");
      assertTrue(saved.contains("NEW") || saved.contains(filled ? "ARRIVED" : "note"),
          "step " + step + ": " + saved);
      assertTrue(!saved.contains("note") || saved.contains("SZ[6:5]"), "step " + step + ": " + saved);
      assertTrue(step > 1 || interrupted, "the save must look at the board");
    }
  }

  /** Another thread changes it when the save asks for the game for the given time. */
  private static final class ChangingBoard extends Board {
    private volatile int stepsLeft;
    private Runnable change;
    private Thread changing;

    @Override
    public BoardHistoryList getHistory() {
      if (stepsLeft > 0 && SwingUtilities.isEventDispatchThread() && --stepsLeft == 0) {
        changing = new Thread(() -> { synchronized (this) { change.run(); } });
        changing.start();
        // It is done, or it waits for the save.
        while (changing.isAlive() && changing.getState() != Thread.State.BLOCKED) Thread.onSpinWait();
      }
      return super.getHistory();
    }

    @Override
    public synchronized void setMovelistAll(Runnable onComplete) {}
  }

  /** A virus scanner or a backup looks at the record that this session has just written. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aRecordOfThisSessionThatIsHeldForAMomentGetsNoCopyItself(boolean opened) throws Exception {
    records(FIRST, null, false);
    config.autoResume = opened;
    start();
    play("NEW");
    assertTrue(frame.saveAutoGame(2));
    heldFiles.hold(record(2));
    frame.held = heldFiles.toRefuse();
    play("NEWER");
    assertFalse(frame.saveAutoGame(2), "nothing can replace it now");
    assertTrue(files().containsKey("autoGame1.sgf"));
    release();
    assertTrue(frame.saveAutoGame(2));
    assertTrue(files().get("autoGame2.sgf").contains("NEWER"));
    // The other game was in danger as long as nobody could read this one.
    assertEquals(opened ? null : FIRST, files().get("autoGame1-copy.sgf"));
    assertEquals(opened ? 2 : 3, files().size(), files().toString());
    assertFalse(Files.readString(directory.resolve("save/save")).contains("unkept"));
    assertTrue(frame.saveAutoGame(1));
    assertEquals(opened ? 2 : 3, files().size(), files().toString());
  }

  /** The file may be free again before the same session saves the next time. */
  @Test
  void aHeldGameIsKeptBeforeTheSameSessionReplacesIt() throws Exception {
    records(FIRST, SECOND, false);
    start(1);
    play("NEW");
    assertTrue(frame.saveAutoGame(1));
    release();
    assertTrue(frame.saveAutoGame(1));
    assertTrue(files().get("autoGame1.sgf").contains("NEW"));
    assertKept("FIRST", "SECOND");
  }

  /** The held one is the newest here, and the exit record takes the new game. */
  @Test
  void aHeldPeriodicRecordDoesNotKeepTheAppOpen() throws Exception {
    records(FIRST, SECOND, true);
    start(2);
    play("NEW");
    assertTrue(frame.saveAutoGame(1));
    start();
    assertTrue(frame.loadedSgf.contains("NEW"));
    play("NEWER");
    assertTrue(frame.saveAutoGame(2));
    assertKept("FIRST", "SECOND", "NEW", "NEWER");
  }

  @Test
  void nothingIsReplacedWhileBothRecordsAreHeld() throws Exception {
    records(FIRST, SECOND, false);
    start(1, 2);
    play("NEW");
    assertFalse(frame.saveAutoGame(1));
    release();
    assertTrue(frame.saveAutoGame(1), "closing again works once the files are free");
    assertKept("FIRST", "SECOND", "NEW");
  }

  /** What could not be kept may be gone before the next try. Then nothing is left to wait for. */
  @ParameterizedTest
  @ValueSource(strings = {"absent", "empty"})
  void aListedRecordThatHoldsNothingAnyMoreIsReplaced(String now) throws Exception {
    records(now.equals("empty") ? EMPTY : null, null, false);
    config.saveBoardConfig.put("save-auto-game-unkept-1", true);
    config.saveTempBoard();
    start();
    play("NEW");
    assertTrue(frame.saveAutoGame(1));
    assertTrue(files().get("autoGame1.sgf").contains("NEW"));
    assertFalse(config.saveBoardConfig.has("save-auto-game-unkept-1"));
    assertNoCopies();
  }

  /** It can be read again, but it can still not be kept, for example because the disk is full. */
  @Test
  void aNewerGameDoesNotReplaceAListedRecordAtTheStart() throws Exception {
    records(FIRST, SECOND, true);
    config.saveBoardConfig.put("save-auto-game-unkept-1", true);
    config.saveTempBoard();
    begin(new String[0], () -> frame.held = List.of(record(1)));
    assertEquals(SECOND, frame.loadedSgf);
    assertEquals(FIRST, files().get("autoGame1.sgf"));
    start();
    assertEquals(SECOND, frame.loadedSgf);
    assertEquals(FIRST, files().get("autoGame1-copy.sgf"));
  }

  @Test
  void aListedRecordThatTheUserDeletesNeedsNoCopy() throws Exception {
    records(FIRST, null, false);
    config.saveBoardConfig.put("save-auto-game-unkept-1", true);
    config.saveTempBoard();
    begin(new String[0], () -> frame.held = List.of(record(1)));
    assertTrue(frame.deleteAutomaticGameAsync(1).get(5, TimeUnit.SECONDS));
    frame.held = List.of();
    play("NEW");
    assertTrue(frame.saveAutoGame(1));
    assertNoCopies();
  }

  /** The size, the komi and the program that wrote it are no game either. */
  @Test
  void anEmptyBoardFromAFileReplacesNothing() throws Exception {
    records(FIRST, null, false);
    config.autoResume = false;
    start();
    for (String empty : List.of(EMPTY, "(;KM[7.5]SZ[5]AP[Lizzie])")) {
      show(empty);
      assertTrue(frame.saveAutoGame(2));
      assertTrue(frame.saveAutoGame(1));
    }
    assertEquals(FIRST, files().get("autoGame1.sgf"));
    assertNull(files().get("autoGame2.sgf"));
  }

  @Test
  void anUnusableEntryInTheManifestMeansNothing() throws Exception {
    for (Object entry : new Object[] {"maybe", 5, new JSONObject(), JSONObject.NULL}) {
      records(FIRST, SECOND, false);
      config.saveBoardConfig.put("save-auto-game-unkept-1", entry);
      config.saveTempBoard();
      start();
      assertEquals(FIRST, frame.loadedSgf);
      play("NEW");
      assertTrue(frame.saveAutoGame(1));
      assertNoCopies();
    }
  }

  /** The last good game must not go because the newest record is damaged. */
  @ParameterizedTest
  @CsvSource({
    "2, off, exit", "2, off, periodic", "2, resume, exit", "2, resume, periodic",
    "2, file, exit", "2, file, periodic", "1, off, exit", "1, off, periodic",
    "1, resume, exit", "1, resume, periodic", "1, file, exit", "1, file, periodic"
  })
  void theOtherGameIsKeptWhenTheLastOneIsDamaged(int damaged, String startup, String firstSave)
      throws Exception {
    String zeros = "\0".repeat(300);
    records(damaged == 1 ? zeros : FIRST, damaged == 2 ? zeros : SECOND, damaged == 2);
    config.autoResume = startup.equals("resume");
    start(startup.equals("file") ? new String[] {"read"} : new String[0]);
    boolean opened = frame.loadedSgf != null;
    play("NEW");
    if (firstSave.equals("periodic")) assertTrue(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1));
    if (!opened) assertKept(damaged == 1 ? "SECOND" : "FIRST");
    assertKept("NEW", zeros);
  }

  /** The beginning is missing, but the rest can still be shown. The exit record cannot be opened. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aFragmentOpensUntilANewGameIsSaved(boolean intentDamaged) throws Exception {
    String fragment = ";B[aa]C[FRAGMENT];W[bb])";
    records("not an SGF", fragment, true);
    if (intentDamaged) {
      Files.writeString(directory.resolve("save/automatic-save-intent.json"), "{");
    }
    for (int day = 0; day < 3; day++) {
      start();
      assertEquals(fragment, frame.loadedSgf, "day " + day);
      frame.saveAutoGame(2);
      assertEquals(fragment, files().get("autoGame2.sgf"));
      if (!intentDamaged) assertNoCopies();
    }
    play("NEW");
    assertTrue(frame.saveAutoGame(1));
    assertKept(fragment);
    start();
    assertTrue(frame.loadedSgf.contains("NEW"));
  }

  /** The power fails after the first record was renamed. What is left looks like ordinary use. */
  @Test
  void theOtherRecordIsKeptAfterAStopBetweenTheTwo() throws Exception {
    String fragment = ";B[aa]C[FRAGMENT];W[bb])";
    records(fragment, SECOND, false);
    config.autoResume = false;
    begin(new String[0], () -> frame.stopAfter = record(1));
    play("NEW");
    assertThrows(IllegalStateException.class, () -> frame.saveAutoGame(2));
    var left = files();
    assertEquals(2, left.size(), left.toString());
    assertEquals(fragment, left.get("autoGame1.sgf.unreadable-backup"));
    assertEquals(SECOND, left.get("autoGame2.sgf"));
    start();
    play("NEWER");
    assertTrue(frame.saveAutoGame(2));
    assertKept(fragment, SECOND, "NEWER");
  }

  /** Older versions also saved empty boards. */
  @ParameterizedTest
  @CsvSource({
    "true, lizzie", "true, next", "true, blank", "true, engine", "true, placeholder",
    "true, N[ ]", "true, N[\u00a0]", "false, N[ ]", "false, N[\u00a0]",
    "true, \u00a0", "true, \u2007", "true, \u202f", "true, \u200b",
    "false, lizzie", "false, next", "false, blank", "false, engine", "false, placeholder",
    "false, \u00a0", "false, \u2007", "false, \u202f", "false, \u200b"
  })
  void anEmptyPeriodicRecordReplacesNothing(boolean resume, String writer) throws Exception {
    String empty =
        switch (writer) {
          case "next" -> EMPTY;
          case "blank" -> EMPTY.replace("RE[]", "RE[]C[  ]");
          case "engine" -> EmptyGameRuleTest.savedWithTheCommentOfAnEngine();
          case "placeholder" -> EMPTY.replace("KGCM", ";DD[true]KGCM");
          case "lizzie" -> "(;KM[7.5]SZ[5]AP[Lizzie])";
          case "N[ ]", "N[\u00a0]" -> EMPTY.replace("RE[]", "RE[]" + writer);
          default -> EMPTY.replace("RE[]", "RE[]C[" + writer + "]");
        };
    assertEquals(
        writer.equals("blank") || writer.equals("engine") || writer.length() == 1,
        empty.contains("C["), empty);
    records(FIRST, empty, true);
    config.autoResume = resume;
    start();
    assertEquals(resume ? FIRST : null, frame.loadedSgf);
    assertEquals(FIRST, files().get("autoGame1.sgf"));
    assertTrue(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1));
    assertKept("FIRST");
    assertNoCopies();
  }

  @ParameterizedTest
  @CsvSource({"N[ ], false", "N[\u00a0], false", "C[\u00a0]N[ ], false", "N[name], true"})
  void onlyANodeNameThatShowsSomethingReplacesTheLastGame(String name, boolean saved)
      throws Exception {
    records(FIRST, null, false);
    config.autoResume = false;
    start();
    show("(;SZ[5]" + name + ")");
    assertTrue(frame.saveAutoGame(1));
    assertEquals(saved, files().get("autoGame1.sgf").contains(name), files().toString());
    assertEquals(!saved, files().get("autoGame1.sgf").equals(FIRST), files().toString());
  }

  /** During a sync the app keeps the place of the next remote move before a move of the user. */
  @ParameterizedTest
  @CsvSource({"true, true", "true, false", "false, true", "false, false"})
  void aMoveTriedOnTheEmptyBoardOfASyncIsSavedAndOpens(boolean online, boolean backToStart)
      throws Exception {
    records(FIRST, null, false);
    config.autoResume = false;
    start();
    boolean previousOnline = LizzieFrame.urlSgf;
    try {
      SwingUtilities.invokeAndWait(
          () -> {
            if (online) LizzieFrame.urlSgf = true;
            else frame.syncBoard = true;
            Lizzie.board.place(2, 2, Stone.BLACK);
            if (backToStart) Lizzie.board.getHistory().toStart();
          });
      assertTrue(frame.saveAutoGame(1));
    } finally {
      LizzieFrame.urlSgf = previousOnline;
      frame.syncBoard = false;
    }
    String saved = files().get("autoGame1.sgf");
    assertTrue(saved.contains("(;DD[true])(;B[cc]"), saved);
    config.autoResume = true;
    start();
    assertEquals(saved, frame.loadedSgf);
  }

  /** The first node can be a placeholder for an empty branch. What it holds or hides is a game. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(;SZ[5](;DD[true])(;B[]C[REAL]))", "(;SZ[5];DD[true]C[REAL])",
        "(;SZ[5](;DD[true](;DD[true])(;DD[true]C[REAL])))"
      })
  void aGameBehindAPlaceholderIsSavedAndOpens(String game) throws Exception {
    records(FIRST, null, false);
    config.autoResume = false;
    start();
    show(game);
    SwingUtilities.invokeAndWait(() -> Lizzie.board.getHistory().toStart());
    assertTrue(frame.saveAutoGame(1));
    assertTrue(files().get("autoGame1.sgf").contains("REAL"), files().toString());
    records(FIRST, game, true);
    config.autoResume = true;
    start();
    assertEquals(game, frame.loadedSgf);
  }

  /** It opens as an empty board, so it replaces nothing, but something was in it. */
  @ParameterizedTest
  @CsvSource({
    "true, (;SZ[5];B[zz])", "true, (;SZ[5]C[my (note) text];B[aa];W[bb];B[c",
    "false, (;SZ[5];B[zz])", "false, (;SZ[5]C[my (note) text];B[aa];W[bb];B[c"
  })
  void aRecordWhoseMovesCannotBeShownIsSetAside(boolean resume, String record) throws Exception {
    records(FIRST, record, true);
    config.autoResume = resume;
    start();
    assertEquals(resume ? FIRST : null, frame.loadedSgf);
    play("NEW");
    assertTrue(frame.saveAutoGame(2));
    assertTrue(frame.saveAutoGame(1));
    assertKept(record, "NEW");
    if (!resume) assertKept("FIRST");
  }

  /** The user chose another game. That replaces the last one, as in every version so far. */
  @Test
  void aNamedFileReplacesTheLastGameAsBefore() throws Exception {
    records(FIRST, SECOND, false);
    start("read");
    play("NEW");
    assertTrue(frame.saveAutoGame(1));
    assertTrue(files().get("autoGame1.sgf").contains("NEW"));
    assertNoCopies();
  }

  /** Ordinary use for many starts, and never a file that nobody asked for. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ordinaryUseLeavesNoCopies(boolean resume) throws Exception {
    records(null, null, false);
    config.autoResume = resume;
    String last = null;
    for (int day = 0; day < 24; day++) {
      if (day % 8 == 7) config.autoResume = !config.autoResume;
      start(day % 6 == 5 ? new String[] {"read"} : new String[0]);
      if (last != null && config.autoResume && day % 6 != 5) {
        assertTrue(frame.loadedSgf.contains(last), "day " + day);
      }
      switch (day % 4) {
        case 0 -> play("GAME" + day);
        case 1 -> {
          show("(;SZ[5]C[GAME" + day + "];B[cc])");
          assertTrue(frame.saveAutoGame(2));
          SwingUtilities.invokeAndWait(() -> Lizzie.board.clear(false));
          assertTrue(frame.saveAutoGame(2), "an empty board");
          play("GAME" + day);
        }
        case 2 -> {
          play("GAME" + day);
          for (int i = 0; i < 3; i++) assertTrue(frame.saveAutoGame(2));
        }
        default -> {}
      }
      // The power fails on some days, after a periodic save.
      boolean crash = day % 4 == 2 && day % 8 == 2;
      if (!crash) assertTrue(frame.saveAutoGame(1), "day " + day);
      if (day % 4 != 3) last = "GAME" + day;
      assertNoCopies();
      String manifest = Files.readString(directory.resolve("save/save"));
      assertFalse(manifest.contains("unkept"), manifest);
    }
  }

  /** The comment belongs to the board on which it was started, not to the last game. */
  @Test
  void aCommentStartedWhileTheLastGameIsReadStaysOnItsBoard() throws Exception {
    records(FIRST, "not an SGF", true);
    start();
    assertNull(frame.loadedSgf);
    BoardHistoryList shown = Lizzie.board.getHistory();
    Files.writeString(directory.resolve("save/autoGame2.sgf"), SECOND);
    frame.loadedSgf = null;
    try (var blocked = SgfSaveTestSupport.blockWorker()) {
      var save = new java.util.concurrent.atomic.AtomicReference<
          java.util.concurrent.CompletableFuture<Boolean>>();
      SwingUtilities.invokeAndWait(() -> save.set(frame.saveAutoGameAsync(2)));
      SwingUtilities.invokeAndWait(() -> frame.typeComment("typed meanwhile"));
      blocked.release();
      save.get().get(5, TimeUnit.SECONDS);
    }
    SwingUtilities.invokeAndWait(() -> {});
    assertSame(shown, Lizzie.board.getHistory());
    assertNull(frame.loadedSgf);
    assertTrue(frame.commentEditPane.isVisible(), "the user goes on typing");
  }

  /** The same game was saved again after its deletion, and the manifest could not say so. */
  @Test
  void aGameSavedAgainAfterItsDeletionOpens() throws Exception {
    records(FIRST, null, false);
    featurecat.lizzie.util.DeletedAutomaticRecord.mark(
        config.saveBoardConfig, 1, directory.resolve("save/autoGame1.sgf"));
    config.saveTempBoard();
    featurecat.lizzie.util.AutomaticSaveIntent.write(directory, 1, FIRST, config.saveBoardConfig);
    var filename = Config.class.getDeclaredField("saveBoardFilename");
    filename.setAccessible(true);
    Path blocked = Files.createDirectories(directory.resolve("blocked/not empty")).getParent();
    begin(new String[0], () -> filename.set(config, blocked.toString()));
    assertEquals(FIRST, frame.loadedSgf);
  }

  private void records(String exit, String periodic, boolean periodicIsNewer) throws Exception {
    SgfSaveTestSupport.awaitPending();
    Path save = Files.createDirectories(directory.resolve("save"));
    try (var old = Files.list(save)) {
      for (Path file : old.toList()) Files.delete(file);
    }
    config.saveBoardConfig =
        new JSONObject()
            .put("save-auto-game-index1", 1)
            .put("save-auto-game-index2", periodicIsNewer ? -5 : -1);
    for (int index : new int[] {1, 2}) {
      config
          .saveBoardConfig
          .put("save-auto-game-time" + index, "time " + index)
          .put("save-auto-game-move-number" + index, 1)
          .put("save-auto-game-move-list" + index, "");
    }
    config.saveBoard = new JSONObject().put("save", config.saveBoardConfig);
    config.saveTempBoard();
    if (exit != null) Files.writeString(save.resolve("autoGame1.sgf"), exit);
    if (periodic != null) Files.writeString(save.resolve("autoGame2.sgf"), periodic);
  }

  private void start(String... args) throws Exception {
    begin(args, () -> {});
  }

  /** Another program holds these records for the whole session. */
  private void start(int first, int... others) throws Exception {
    List<Integer> held = new java.util.ArrayList<>(List.of(first));
    for (int other : others) held.add(other);
    begin(
        new String[0],
        () -> {
          for (int index : held) heldFiles.hold(record(index));
          frame.held = heldFiles.toRefuse();
        });
  }

  private interface Setup {
    void run() throws Exception;
  }

  private void begin(String[] args, Setup setup) throws Exception {
    SgfSaveTestSupport.awaitPending();
    heldFiles.releaseAll();
    config.saveBoard = new JSONObject(Files.readString(directory.resolve("save/save")));
    config.saveBoardConfig = config.saveBoard.getJSONObject("save");
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    frame = RulesLayerTestHarness.allocate(HoldingFrame.class);
    frame.held = List.of();
    Lizzie.frame = frame;
    setup.run();
    frame.restoreStartupGame(args);
    SwingUtilities.invokeAndWait(() -> {});
  }

  private static void play(String name) throws Exception {
    show("(;SZ[5]C[" + name + "];B[dd])");
  }

  private static void show(String sgf) throws Exception {
    SwingUtilities.invokeAndWait(() -> Lizzie.board.setHistory(SGFParser.parseSgf(sgf, true)));
  }

  private Path record(int index) {
    return directory.resolve("save/autoGame" + index + ".sgf");
  }

  private void release() throws IOException {
    heldFiles.releaseAll();
    frame.held = List.of();
  }

  private void assertKept(String... contents) throws IOException {
    var files = files();
    for (String content : contents) {
      assertTrue(files.values().stream().anyMatch(text -> text.contains(content)), files.toString());
    }
  }

  private void assertNoCopies() throws IOException {
    for (String name : files().keySet()) {
      assertTrue(name.matches("autoGame[12]\\.sgf"), name);
    }
  }

  /** Everything but the manifest and the previews. What cannot be read now counts as empty. */
  private TreeMap<String, String> files() throws IOException {
    var files = new TreeMap<String, String>();
    try (var all = Files.list(directory.resolve("save"))) {
      for (Path file : all.toList()) {
        String name = file.getFileName().toString();
        if (name.equals("save") || name.endsWith(".bmp")) continue;
        files.put(
            name,
            Files.isReadable(file)
                ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8) : "");
      }
    }
    return files;
  }

  static class HoldingFrame extends AutomaticSaveRecoveryTest.RecoveryFrame {
    List<Path> held;
    Path stopAfter;
    /** Runs right after a record was read, on the thread that read it. */
    java.util.function.Consumer<Path> afterReading;
    /** They run around the copying or renaming of a record that was judged. */
    java.util.function.Consumer<Path> beforeKeeping;
    java.util.function.Consumer<Path> afterKeeping;

    @Override
    protected featurecat.lizzie.util.AutomaticRecord readAutomaticRecord(Path record) {
      var read = super.readAutomaticRecord(record);
      if (afterReading != null) afterReading.accept(record);
      return read;
    }

    @Override
    protected boolean keepAutomaticRecord(
        featurecat.lizzie.util.AutomaticRecord record, boolean makesWay)
        throws featurecat.lizzie.util.AutomaticRecord.ChangedException {
      if (beforeKeeping != null) beforeKeeping.accept(record.path());
      try {
        boolean kept =
            !held.contains(record.path()) && super.keepAutomaticRecord(record, makesWay);
        if (record.path().equals(stopAfter)) throw new IllegalStateException("stopped here");
        return kept;
      } finally {
        if (afterKeeping != null) afterKeeping.accept(record.path());
      }
    }

    @Override
    protected void replaceAutomaticSgf(Path file, String sgf) throws IOException {
      if (held.contains(file)) throw new IOException("held: " + file);
      super.replaceAutomaticSgf(file, sgf);
    }

    @Override
    protected BoardHistoryList parse(String sgf) {
      // The app also opens a fragment. Only that it does matters here.
      if (sgf.startsWith(";")) return super.parse("(;SZ[5]C[opened]" + sgf);
      return sgf.startsWith("(;") ? super.parse(sgf) : null;
    }

    @Override
    public boolean loadFile(File file, boolean fromTemp, boolean showHint) {
      if (!Files.isReadable(file.toPath())) return false;
      if (super.loadFile(file, fromTemp, showHint)) return true;
      loadedSgf = null;
      return false;
    }
  }
}
