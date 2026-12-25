package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.util.AutomaticRecords;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
        "KGCM[KG-next/1]", ";", ";;"
      })
  void nothingOnEitherSide(String fields) throws Exception {
    assertVerdict(fields, true);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "C[note]", "C[ note ]", "PB[a]", "PW[a]", "RE[B+R]", "GC[note]", "GN[name]", "EV[cup]",
        "LB[aa:1]", "TR[aa]", "SQ[aa]", "MA[aa]", "CR[aa]", "AB[aa]", "AW[aa]", "HA[2]AB[aa][bb]",
        "XX[ ]", ";B[aa]", ";B[]", ";W[bb]C[ ]", "C[ ];C[note]", "PB[ ]PW[a]"
      })
  void somethingOnBothSides(String fields) throws Exception {
    assertVerdict(fields, false);
  }

  /** What was dropped while reading cannot be shown, so such a record must not replace a game. */
  @ParameterizedTest
  @ValueSource(strings = {";B[zz]", ";DD[true]", "C[note]C[ ]"})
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
    String sgf = fields.startsWith("(") ? fields : "(;SZ[5]" + fields + ")";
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

  private static boolean boardHoldsNoGame() throws Exception {
    boolean[] nothing = {false};
    SwingUtilities.invokeAndWait(
        () -> nothing[0] = GameEditSnapshot.holdsNoGame(Lizzie.board));
    return nothing[0];
  }
}
