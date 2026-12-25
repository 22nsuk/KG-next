package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.util.AutomaticRecords;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A board and a record of the same game must agree on whether somebody made something. */
class EmptyGameRuleTest {
  @TempDir Path directory;
  private RulesLayerTestHarness rules;

  @BeforeEach
  void prepare() throws Exception {
    rules = RulesLayerTestHarness.open();
    Lizzie.config = ConfigTestHelper.createForTests(directory);
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
  }

  @AfterEach
  void restore() throws Exception {
    rules.close();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "", "C[]", "C[  ]", "C[\n\t ]", "C[\\n]", "PB[]", "PB[ ]", "PW[ ]", "RE[ ]", "GC[ ]", "GN[]",
        "EV[ ]", "RO[ ]", "PC[ ]", "ON[ ]", "OT[ ]", "US[ ]", "SO[ ]", "AN[ ]", "CP[ ]", "BR[ ]",
        "WR[ ]", "BT[ ]", "WT[ ]", "TM[ ]", "KM[6.5]", "HA[0]", "HA[2]", "RU[japanese]", "RU[ ]",
        "DT[2020-01-01]", "DT[ ]", "KGP[x]", "KGP[ ]", "PL[W]", "DZ[G]", "KO[0]", "FF[4]GM[1]CA[UTF-8]ST[2]",
        "KGCM[KG-next/1]", ";", ";;", "C[\u00a0]", "C[\u2007]", "C[\u202f]", "C[\u3000]", "C[\u200b]",
        "C[\ufeff]", "C[ \u00a0\u2060 ]", "PB[\u00a0]", "GN[\u202f]", ";DD[true]", ";DD[true]C[\u00a0]",
        ";DD[true];DD[true]", "(;DD[true])(;DD[true]C[ ])"
      })
  void nothingOnEitherSide(String fields) throws Exception {
    assertVerdict(fields, true);
    // A placeholder shows that a sync has begun.
    boolean synced = !Lizzie.board.getHistory().getStart().getVariations().isEmpty();
    assertEquals(!synced, takesTheSizeOfAnEngine(), fields);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "C[note]", "C[ note ]", "PB[a]", "PW[a]", "RE[B+R]", "GC[note]", "GN[name]", "EV[cup]",
        "LB[aa:1]", "TR[aa]", "SQ[aa]", "MA[aa]", "CR[aa]", "AB[aa]", "AW[aa]", "HA[2]AB[aa][bb]",
        "XX[ ]", ";B[aa]", ";B[]", ";W[bb]C[ ]", "C[ ];C[note]", "PB[ ]PW[a]", "C[\u00a0a\u00a0]",
        "C[.]", "C[\u2764\ufe0f]", ";DD[true]C[REAL]", ";DD[true]LB[aa:1]", "DD[aa]", ";DD[aa]", "LB[aa: ]", "FG[]",
        "FG[1: ]", "N[name]", ";DD[true]N[name]", ";DD[true];B[aa]",
        "(;DD[true])(;B[]C[REAL])", "(;DD[true])(;B[aa])", "(;DD[true])(;DD[true]C[REAL])",
        ";DD[true](;DD[true])(;DD[true]C[REAL])"
      })
  void somethingOnBothSides(String fields) throws Exception {
    assertVerdict(fields, false);
    String before = SGFParser.saveToString(false);
    assertFalse(takesTheSizeOfAnEngine(), "an engine must not drop " + fields);
    assertEquals(before, SGFParser.saveToString(false));
  }

  /**
   * Every SimpleText and Text property of <a href="https://www.red-bean.com/sgf/proplist_ff.html">
   * FF[1] to FF[4]</a> but CA, DT and RU, which say nothing about a game even with a value.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "AN", "AS", "BR", "BT", "C", "CP", "EV", "GC", "GN", "ID", "IP", "IY", "N", "ON", "OT", "PB",
        "PC", "PW", "RE", "RO", "SO", "SU", "US", "WR", "WT"
      })
  void aTextOfTheStandardCountsOnceItShowsSomething(String property) throws Exception {
    for (String blank : new String[] {"", " ", "\u00a0"}) {
      assertVerdict(property + "[" + blank + "]", true);
      assertVerdict(";DD[true]" + property + "[" + blank + "]", true);
    }
    assertVerdict(property + "[REAL]", false);
  }

  /** What was dropped while reading cannot be shown, so such a record must not replace a game. */
  @ParameterizedTest
  @ValueSource(strings = {";B[zz]", "C[note]C[ ]"})
  void aRecordThatOpensAsAnEmptyBoardHoldsNoGame(String fields) throws Exception {
    assertVerdict(fields, true);
  }

  /** The analysis of an empty board writes a comment for the start of the game. */
  @ParameterizedTest
  @CsvSource({"false,false", "true,false", "false,true", "true,true"})
  void theCommentOfAnEngineIsNothingInARecordEither(boolean kata, boolean blank) throws Exception {
    String saved = saved(() -> analyse(kata, blank ? " " : ""));
    assertTrue(saved.contains("C["), saved);
    assertTrue(boardHoldsNoGame(), saved);
    assertVerdict(saved, true);
  }

  @Test
  void aNoteBesideTheCommentOfAnEngineIsSomething() throws Exception {
    String saved = saved(() -> analyse(true, "my note"));
    assertTrue(saved.contains("my note"), saved);
    assertVerdict(saved, false);
  }

  /**
   * Trees of every shape, written by the app and read again. The board, its file and what was put
   * into the tree must agree.
   */
  @Test
  void aBoardIsEmptyExactlyWhenItsFileHoldsNothing() throws Exception {
    int[] verdicts = {0, 0};
    for (int seed = 0; seed < 4000; seed++) {
      Random random = new Random(seed);
      boolean[] something = {false};
      String sgf = saved(() -> something[0] = growTree(random));
      String tree = "seed " + seed + ": " + sgf;
      assertEquals(!something[0], boardHoldsNoGame(), tree);
      boolean[] record = {false};
      SwingUtilities.invokeAndWait(
          () -> record[0] =
              AutomaticRecords.holdsNoGame(sgf, SGFParser.ParseOptions.capture()));
      assertEquals(!something[0], record[0], "record of " + tree);
      verdicts[something[0] ? 1 : 0]++;
    }
    assertTrue(verdicts[0] > 400 && verdicts[1] > 400, Arrays.toString(verdicts));
  }

  /** Returns whether anything in the tree was made by somebody. */
  private static boolean growTree(Random random) {
    BoardHistoryList history = new BoardHistoryList(BoardData.empty(5, 5));
    Lizzie.board.setHistory(history);
    List<BoardHistoryNode> nodes = new ArrayList<>(List.of(history.getStart()));
    // Most trees hold few things, so that empty ones are common, too.
    int rare = random.nextBoolean() ? 60 : 8;
    boolean something = false;
    for (int more = random.nextInt(6); more > 0; more--) {
      history.setHead(nodes.get(random.nextInt(nodes.size())));
      Stone color = random.nextBoolean() ? Stone.BLACK : Stone.WHITE;
      if (random.nextInt(rare) == 0) {
        something = true;
        if (random.nextBoolean()) history.pass(color, true);
        else {
          // Two moves on one point would not be a game that can be read again.
          int point = nodes.size();
          history.place(point % 5, point / 5, color, true);
        }
      } else {
        history.pass(color, true, true);
      }
      nodes.add(history.getCurrentHistoryNode());
    }
    String[] nothing = {"", " ", "\n\t", "\u00a0", "\u2007 ", "\u202f", "\u3000", "\u200b\ufeff"};
    for (BoardHistoryNode node : nodes) {
      BoardData data = node.getData();
      boolean note = random.nextInt(rare) == 0;
      data.comment = note ? "REAL" : nothing[random.nextInt(nothing.length)];
      boolean mark = random.nextInt(rare) == 0;
      if (mark) data.setProperty("LB", "aa:1");
      boolean name = random.nextInt(rare) == 0;
      if (name || random.nextInt(3) == 0) {
        data.setProperty("GN", name ? "REAL" : nothing[random.nextInt(nothing.length)]);
      }
      boolean nodeName = random.nextInt(rare) == 0;
      if (nodeName || random.nextInt(3) == 0) {
        data.setProperty("N", nodeName ? "REAL" : nothing[random.nextInt(nothing.length)]);
      }
      something |= note || mark || name || nodeName;
    }
    boolean player = random.nextInt(rare) == 0;
    history.getGameInfo()
        .setPlayerBlack(player ? "REAL" : nothing[random.nextInt(nothing.length)]);
    history.setHead(nodes.get(random.nextInt(nodes.size())));
    return something || player;
  }

  /** A synced position without its moves gets its counters into the file. */
  @Test
  void thePositionOfASyncIsSomethingOnBothSides() throws Exception {
    String saved = saved(() -> Lizzie.board.getHistory().getStart().getData().blackCaptures = 3);
    assertTrue(saved.contains("KGRP["), saved);
    assertVerdict(saved, false);
  }

  static String savedWithTheCommentOfAnEngine() throws Exception {
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(5, 5)));
    return saved(() -> analyse(true, ""));
  }

  private static void analyse(boolean kata, String note) {
    BoardData data = Lizzie.board.getHistory().getStart().getData();
    data.setAuthoredComment(note);
    MoveData best = new MoveData();
    best.coordinate = "C3";
    best.playouts = 100;
    best.winrate = 48.5;
    best.isKataData = kata;
    best.scoreMean = -0.4;
    best.variation = List.of("C3");
    data.isKataData = kata;
    data.engineName = "engine";
    data.bestMoves = new ArrayList<>(List.of(best));
    data.winrate = 48.5;
    data.scoreMean = -0.4;
    data.setPlayouts(100);
    SGFParser.appendComment();
  }

  private static String saved(Runnable change) throws Exception {
    String[] saved = {null};
    SwingUtilities.invokeAndWait(
        () -> {
          change.run();
          try {
            saved[0] =
                SGFParser.captureSaveSnapshot(Lizzie.board, Lizzie.board.getHistory(), true)
                    .serialize();
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        });
    return saved[0];
  }

  private static void assertVerdict(String fields, boolean nothing) throws Exception {
    String sgf = fields.contains("SZ[") ? fields : "(;SZ[5]" + fields + ")";
    boolean[] record = {false};
    SwingUtilities.invokeAndWait(
        () -> {
          record[0] = AutomaticRecords.holdsNoGame(sgf, SGFParser.ParseOptions.capture());
          assertTrue(SGFParser.loadFromString(sgf), sgf);
        });
    assertEquals(
        "board " + nothing + ", record " + nothing,
        "board " + boardHoldsNoGame() + ", record " + record[0], sgf);
  }

  private static boolean takesTheSizeOfAnEngine() {
    BoardHistoryList before = Lizzie.board.getHistory();
    int[] size = Lizzie.board.reopenOnlyBoardIfEmpty(13, 13);
    boolean replaced = Lizzie.board.getHistory() != before;
    assertArrayEquals(replaced ? new int[] {13, 13} : new int[] {5, 5}, size);
    return replaced;
  }

  private static boolean boardHoldsNoGame() throws Exception {
    boolean[] nothing = {false};
    SwingUtilities.invokeAndWait(
        () -> {
          nothing[0] = GameEditSnapshot.holdsNoGame(Lizzie.board);
          try {
            var save = SGFParser.captureSaveSnapshot(Lizzie.board, Lizzie.board.getHistory(), true);
            assertEquals(nothing[0], save.holdsNoGame(featurecat.lizzie.gui.LizzieFrame.urlSgf));
          } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
          }
        });
    return nothing[0];
  }
}
