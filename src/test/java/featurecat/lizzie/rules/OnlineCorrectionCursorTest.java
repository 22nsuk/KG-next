package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class OnlineCorrectionCursorTest {
  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void correctionKeepsSelectedReviewOnItsOriginalLine(boolean alternateSetup, boolean takeback)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      String sgf = "(;SZ[5];B[aa](;W[bb](;B[cc])(;B[dd];W[ad]C[my review]))(;W[ee]))";
      var displayed = SGFParser.parseSgf(sgf, true);
      var fork = displayed.getStart().next().orElseThrow();
      var reviewed = fork.next().orElseThrow().getVariation(1).orElseThrow();
      displayed.setHead(reviewed.next().orElseThrow());

      publishCorrection(displayed, alternateSetup, takeback);

      var oldMove = fork.getVariation(2).orElseThrow();
      var retained = oldMove.getVariation(1).orElseThrow().next().orElseThrow();
      assertEquals("my review", retained.getData().comment);
      assertSame(retained, displayed.getCurrentHistoryNode());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void retainedReviewSurvivesAChangedParentTurnOrARepeatedMainMove(boolean repeatedMove)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var displayed =
          SGFParser.parseSgf("(;SZ[5];B[aa];W[bb](;B[cc])(;B[dd]C[my review]))", true);
      var fork = displayed.getStart().next().orElseThrow();
      displayed.setHead(fork.next().orElseThrow().getVariation(1).orElseThrow());
      var feed = displayed.copyOnlineRecord();
      feed.setHead(feed.getMainEnd());
      assertTrue(feed.playOnlineMove(2, new int[] {1, 3}, repeatedMove ? Stone.WHITE : Stone.BLACK));
      if (repeatedMove) assertTrue(feed.playOnlineMove(2, new int[] {1, 1}, Stone.WHITE));

      displayed.sync(feed);

      var retained = fork.getVariation(1).orElseThrow().getVariation(1).orElseThrow();
      assertEquals("my review", retained.getData().comment);
      assertSame(retained, displayed.getCurrentHistoryNode());
    }
  }

  @Test
  void removedReviewReturnsToItsForkWhenAnotherVariationUsesTheSameIndex() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var displayed = SGFParser.parseSgf("(;SZ[5];B[aa](;W[bb])(;W[cc]))", true);
      var fork = displayed.getStart().next().orElseThrow();
      displayed.setHead(fork.getVariation(1).orElseThrow());

      displayed.sync(SGFParser.parseSgf("(;SZ[5];B[aa](;W[bb])(;W[dd]))", true));

      assertSame(fork, displayed.getCurrentHistoryNode());
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void mainLineSelectionFollowsCorrectionToTheLastAvailableMove(
      boolean alternateSetup, boolean takeback)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var displayed = SGFParser.parseSgf("(;SZ[5];B[aa];W[bb]C[keep];B[cc])", true);
      displayed.setHead(displayed.getMainEnd());

      publishCorrection(displayed, alternateSetup, takeback);

      assertEquals(takeback ? 1 : 2, displayed.getMoveNumber());
      assertSame(displayed.getMainEnd(), displayed.getCurrentHistoryNode());
    }
  }

  private static void publishCorrection(
      BoardHistoryList displayed, boolean alternateSetup, boolean takeback) {
    if (alternateSetup) {
      displayed.applyOnlineUpdate(tree -> correct(tree, takeback));
    } else {
      var feed = displayed.copyOnlineRecord();
      correct(feed, takeback);
      displayed.sync(feed);
    }
  }

  private static void correct(BoardHistoryList tree, boolean takeback) {
    tree.setHead(tree.getMainEnd());
    if (takeback) assertTrue(tree.playOnlineMove(1, new int[] {0, 0}, Stone.BLACK));
    else assertTrue(tree.playOnlineMove(2, new int[] {1, 3}, Stone.WHITE));
  }
}
