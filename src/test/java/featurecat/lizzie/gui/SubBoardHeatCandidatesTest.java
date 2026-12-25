package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.rules.Zobrist;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The heat map shows visits by LCB rank, but the candidates are also what judges the next move. */
class SubBoardHeatCandidatesTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void heatMapDoesNotChangeTheMatchOfTheNextMove(boolean heatFirst) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board();
      Lizzie.config.matchAiMoves = 3;
      Lizzie.config.matchAiPercentsPlayouts = 50;
      List<MoveData> candidates = candidates(100, 25);
      BoardHistoryNode start = board.getHistory().getStart();
      start.getData().tryToSetBestMoves(candidates, "test", false, 125, null);
      Stone[] stones = start.getData().stones.clone();
      stones[Board.getIndex(1, 1)] = Stone.BLACK;
      board.getHistory().add(
          BoardData.move(
              stones, new int[] {1, 1}, Stone.BLACK, false, new Zobrist(), 1,
              new int[stones.length], 0, 0, 50, 0));
      BoardHistoryNode played = start.next().orElseThrow();
      played.getData().tryToSetBestMoves(candidates(80, 20), "test", false, 100, null);
      board.getHistory().setHead(start);

      if (heatFirst) heat(true);
      board.updateMovelist(played);
      heat(true);
      board.updateMovelist(played);

      assertArrayEquals(new int[] {1, 1}, start.nodeInfo.coords);
      assertEquals(0.25, start.nodeInfo.percentsMatch, 1e-9);
      assertFalse(start.nodeInfo.isMatchAi);
      assertEquals(100, start.getData().bestMoves.get(0).playouts);
      assertEquals(25, start.getData().bestMoves.get(1).playouts);
    }
  }

  @Test
  void heatMapShowsTheVisitsByLcbRankEveryTime() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board();
      BoardData data = board.getHistory().getStart().getData();
      data.tryToSetBestMoves(candidates(100, 25), "test", false, 125, null);
      int[] own = heat(false);
      int[] byLcb = heat(true);
      assertArrayEquals(byLcb, heat(true));

      // The second candidate has the higher LCB, so it is drawn with the 100 visits of the first.
      data.tryToSetBestMoves(candidates(25, 100), "test", false, 125, null);

      assertArrayEquals(heat(false), byLcb);
      assertFalse(Arrays.equals(own, byLcb));
      assertTrue(Arrays.stream(byLcb).anyMatch(pixel -> pixel != 0));
    }
  }

  private static Board board() {
    Lizzie.config.extraMode = ExtraMode.Normal;
    Board board = new Board();
    Lizzie.board = board;
    board.setHistory(
        new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight)));
    return board;
  }

  private static List<MoveData> candidates(int firstVisits, int secondVisits) {
    return new ArrayList<>(
        List.of(candidate(2, firstVisits, 40), candidate(1, secondVisits, 60)));
  }

  private static MoveData candidate(int x, int visits, double lcb) {
    MoveData candidate = new MoveData();
    candidate.coordinate = Board.convertCoordinatesToName(x, 1);
    candidate.playouts = visits;
    candidate.winrate = 50;
    candidate.lcb = lcb;
    return candidate;
  }

  private static int[] heat(boolean lcbColor) throws Exception {
    Lizzie.config.leelaversion = 17;
    Lizzie.config.showlcbcolor = lcbColor;
    SubBoardRenderer renderer = RulesLayerTestHarness.allocate(SubBoardRenderer.class);
    renderer.showHeatAfterCalc = true;
    set(renderer, "boardWidth", 100);
    set(renderer, "boardHeight", 100);
    set(renderer, "squareWidth", 20);
    set(renderer, "squareHeight", 20);
    set(renderer, "scaledMarginWidth", 10);
    set(renderer, "scaledMarginHeight", 10);
    set(renderer, "cachedHeatImage", new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB));
    Method draw = SubBoardRenderer.class.getDeclaredMethod("drawLeelazSuggestions");
    draw.setAccessible(true);
    draw.invoke(renderer);
    Field image = SubBoardRenderer.class.getDeclaredField("heatimage");
    image.setAccessible(true);
    return ((BufferedImage) image.get(renderer)).getRGB(0, 0, 100, 100, null, 0, 100);
  }

  private static void set(SubBoardRenderer renderer, String name, Object value) throws Exception {
    Field field = SubBoardRenderer.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(renderer, value);
  }
}
