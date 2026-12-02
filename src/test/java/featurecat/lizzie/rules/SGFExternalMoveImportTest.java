package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SGFExternalMoveImportTest {
  private static final String GAME = "(;SZ[5]RU[Japanese]AB[aa]AW[ab][bb][ca];W[ee]C[parent]";
  private static final String SUICIDE = ";B[ba]C[bad];W[dd]";

  @TempDir Path tempDirectory;

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void declaredRulesDropRejectedMoveAndContinuation(boolean openFile) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(5)) {
      Lizzie.leelaz.canSuicidal = true;
      String sgf = GAME + SUICIDE + ")";
      BoardHistoryList history;
      if (openFile) {
        Path file = Files.writeString(tempDirectory.resolve("rejected.sgf"), sgf);
        assertTrue(SGFParser.load(file.toString(), false, false));
        SwingUtilities.invokeAndWait(() -> {});
        history = fixture.board().getHistory();
      } else {
        history = SGFParser.parseSgf(sgf, true);
      }
      assertRejectedContinuation(history);
    }
  }

  @Test
  void branchPasteDropsRejectedMoveAndContinuation() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(5)) {
      Lizzie.leelaz.canSuicidal = true;
      var history = SGFParser.parseSgf(GAME + ";B[cc]C[existing])", true);
      history.next();
      var parent = history.getCurrentHistoryNode();
      var existing = parent.next().orElseThrow();
      assertEquals(-1, SGFParser.parseBranch(history, SUICIDE));
      assertSame(parent, history.getCurrentHistoryNode());
      assertEquals("parent", parent.getData().comment);
      assertEquals(1, parent.numberOfChildren());
      assertSame(existing, parent.next().orElseThrow());
      assertEquals("existing", existing.getData().comment);
    }
  }

  @Test
  void runtimeAllowsSameSelfCaptureWithoutDeclaredRules() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(5)) {
      Lizzie.leelaz.canSuicidal = true;
      var history = SGFParser.parseSgf(GAME.replace("RU[Japanese]", "") + SUICIDE + ")", true);
      var parent = history.getStart().next().orElseThrow();
      var move = parent.next().orElseThrow();
      assertEquals("parent", parent.getData().comment);
      assertEquals("bad", move.getData().comment);
      assertEquals(2, move.getData().whiteCaptures);
      assertArrayEquals(new int[] {3, 3}, move.next().orElseThrow().getData().lastMove.orElseThrow());
    }
  }

  @Test
  void rejectionLeavesSiblingMetadataAndAcceptedOverwriteThroughSaveAndReopen() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(5)) {
      Lizzie.leelaz.canSuicidal = true;
      String prefix =
          GAME.replace("SZ[5]", "SZ[5]KM[6.5]PB[Black]") + "LB[ee:keep]LZ[KataGo 50 100]";
      String branches = "(;B[]C[pass])"
          + "(;AB[ce]C[before]LB[bb:bad]LZ2[Second 45 500]KM[40]PB[bad]"
          + "B[ba]C[escaped\\];(;W[ab\\])];W[dd](;B[de])(;B[cd]))"
          + "(;B[dd]C[normal]LB[dd:sibling];W[de]C[continuation])"
          + "(;C[replace]LB[bb:overwrite]B[bb];W[ec]C[after overwrite]))";
      var detached = SGFParser.parseSgf(prefix + branches, true);
      var pasted = SGFParser.parseSgf(prefix + ")", true);
      pasted.next();
      assertTrue(SGFParser.parseBranch(pasted, branches) >= 0);
      for (var history : List.of(detached, pasted)) {
        assertSurvivingVariations(history);
        fixture.board().setHistory(history);
        String saved = SGFParser.saveToString(false);
        assertSurvivingVariations(SGFParser.parseSgf(saved, true));
        assertTrue(SGFParser.loadFromString(saved, false));
        assertSurvivingVariations(fixture.board().getHistory());
      }
    }
  }

  @Test
  void offBoardPointSkipsItsPayloadAndKeepsTheNextMove() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(5)) {
      String fragment = ";LB[dd:bad]B[zz]C[ignored];W[dd]C[valid]";
      var detached = SGFParser.parseSgf(GAME + fragment + ")", true);
      var pasted = SGFParser.parseSgf(GAME + ")", true);
      pasted.next();
      assertEquals(0, SGFParser.parseBranch(pasted, fragment));
      for (var history : List.of(detached, pasted)) {
        var parent = history.getStart().next().orElseThrow();
        assertEquals("parent", parent.getData().comment);
        assertNull(parent.getData().getProperty("LB"));
        assertEquals(1, parent.numberOfChildren());
        var move = parent.next().orElseThrow();
        assertArrayEquals(new int[] {3, 3}, move.getData().lastMove.orElseThrow());
        assertEquals("valid", move.getData().comment);
        assertNull(move.getData().getProperty("LB"));
      }
    }
  }

  @Test
  void offBoardRootPointPreservesSetupAndGameDeclarations() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(5)) {
      String sgf = "(;SZ[5]AB[aa]PL[W]KM[6.5]C[ignored]B[zz]AW[bb]"
          + "RU[Japanese]GN[legacy]LB[cc:ignored];W[dd]C[valid])";
      assertTrue(SGFParser.loadFromString(sgf, false));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(sgf, true))) {
        var root = history.getStart();
        assertEquals(6.5, history.getGameInfo().getKomi());
        assertEquals("Japanese", root.getData().getProperty("RU"));
        assertEquals("legacy", root.getData().getProperty("GN"));
        assertEquals("", root.getData().comment);
        assertNull(root.getData().getProperty("LB"));
        assertFalse(root.getData().blackToPlay);
        assertEquals(Stone.BLACK, root.getData().stones[Board.getIndex(0, 0)]);
        assertEquals(Stone.WHITE, root.getData().stones[Board.getIndex(1, 1)]);
        assertEquals(1, root.numberOfChildren());
        var move = root.next().orElseThrow();
        assertArrayEquals(new int[] {3, 3}, move.getData().lastMove.orElseThrow());
        assertEquals("valid", move.getData().comment);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"DD[true]", "B[dd]"})
  void rejectedMixedNodeKeepsEarlierSibling(String initial) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(5)) {
      String provisional = initial.startsWith("DD") ? "AB[ce]" : initial;
      String sgf = GAME + "(;" + initial + "C[existing])"
          + "(;" + provisional + "C[rejected]B[ba];W[ab])"
          + "(;B[de]C[valid]))";
      var history = SGFParser.parseSgf(sgf, true);
      var parent = history.getStart().next().orElseThrow();
      assertEquals(2, parent.numberOfChildren());
      var existing = parent.getVariation(0).orElseThrow();
      assertSame(parent, existing.previous().orElseThrow());
      assertEquals("existing", existing.getData().comment);
      assertEquals(0, existing.numberOfChildren());
      assertEquals("valid", parent.getVariation(1).orElseThrow().getData().comment);
    }
  }

  private static void assertRejectedContinuation(BoardHistoryList history) {
    var parent = history.getStart().next().orElseThrow();
    assertArrayEquals(new int[] {4, 4}, parent.getData().lastMove.orElseThrow());
    assertEquals("parent", parent.getData().comment);
    assertEquals(0, parent.numberOfChildren());
  }

  private static void assertSurvivingVariations(BoardHistoryList history) {
    var parent = history.getStart().next().orElseThrow();
    assertEquals("parent", parent.getData().comment);
    assertEquals(List.of("ee:keep"), parent.getData().getProperties().get("LB"));
    assertEquals(100, parent.getData().getPlayouts());
    assertEquals(0, parent.getData().getPlayouts2());
    assertEquals(6.5, history.getGameInfo().getKomi());
    assertEquals("Black", history.getGameInfo().getPlayerBlack());
    assertEquals(3, parent.numberOfChildren());

    var pass = parent.getVariation(0).orElseThrow();
    assertTrue(pass.getData().isPassNode());
    assertEquals("pass", pass.getData().comment);
    assertEquals(0, pass.numberOfChildren());
    var sibling = parent.getVariation(1).orElseThrow();
    assertArrayEquals(new int[] {3, 3}, sibling.getData().lastMove.orElseThrow());
    assertEquals("normal", sibling.getData().comment);
    assertEquals("dd:sibling", sibling.getData().getProperty("LB"));
    assertEquals(Stone.EMPTY, sibling.getData().stones[Board.getIndex(2, 4)]);
    assertEquals("continuation", sibling.next().orElseThrow().getData().comment);

    var removal = parent.getVariation(2).orElseThrow();
    int point = Board.getIndex(1, 1);
    assertEquals(Stone.WHITE, parent.getData().stones[point]);
    assertTrue(removal.getData().isSnapshotNode());
    assertEquals(Stone.EMPTY, removal.getData().stones[point]);
    var replacement = removal.next().orElseThrow();
    assertEquals(Stone.BLACK, replacement.getData().stones[point]);
    assertEquals("replace", replacement.getData().comment);
    assertEquals("bb:overwrite", replacement.getData().getProperty("LB"));
    assertEquals("after overwrite", replacement.next().orElseThrow().getData().comment);
  }
}
