package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Variations share their parent's move info. Whatever changes the current position must leave the
 * moves of the new displayed line there at once, without waiting for another update.
 */
class BoardDisplayedLineAfterMoveTest {
  private interface Move {
    void run(Game game) throws Exception;
  }

  private record Way(String from, String to, Move move) {}

  /** Every way to another position. A null destination is a node that the way itself adds. */
  static List<Named<Way>> ways() {
    List<Named<Way>> ways = new ArrayList<>();
    // Playing on the board.
    add(ways, "play a variation", "start", "v1", g -> g.board.place(2, 2, Stone.BLACK));
    add(ways, "play a variation and its recorded pass", "start", "p2", g -> {
      g.board.place(2, 2, Stone.BLACK);
      g.board.pass(Stone.WHITE);
    });
    add(ways, "play a new variation", "start", null, g -> g.board.place(4, 4, Stone.BLACK));
    add(ways, "play a new variation and pass", "start", null, g -> {
      g.board.place(4, 4, Stone.BLACK);
      g.board.pass(Stone.WHITE);
    });
    add(ways, "play a synchronized move", "start", "v1",
        g -> g.board.applyReadBoardSyncLocally(
            () -> g.board.place(2, 2, Stone.BLACK, false, true, false)));
    add(ways, "play an engine game move", "start", "v1", g -> g.board.commitEngineGamePlace(
        g.history(), g.start, true, 2, 2, Stone.BLACK, false, false, false));
    // Navigation.
    add(ways, "previous move", "v1", "start", g -> g.board.previousMove(false));
    add(ways, "next variation", "m2", "v3", g -> g.board.nextVariation(1));
    add(ways, "move number", "y3", "start", g -> g.board.goToMoveNumber(0));
    add(ways, "main line", "y3", "m3", g -> g.board.goToMoveNumberOnMainTrunk(3));
    add(ways, "any position", "m3", "y3", g -> g.board.moveToAnyPosition(g.node("y3")));
    add(ways, "any position while loading", "m3", "y3", g -> {
      g.board.isLoadingFile = true;
      g.board.moveToAnyPosition(g.node("y3"));
      g.board.isLoadingFile = false;
    });
    // Direct use of the displayed history: replayed lists, imports, suggestions and rollbacks.
    add(ways, "history place", "start", "v1", g -> g.history().place(2, 2, Stone.BLACK));
    add(ways, "history pass", "start", "p2", g -> {
      g.history().place(2, 2, Stone.BLACK);
      g.history().pass(Stone.WHITE);
    });
    add(ways, "history add or go to", "start", "v1",
        g -> g.history().addOrGoto(g.node("v1").getData().clone()));
    add(ways, "history head", "m3", "y3", g -> g.history().setHead(g.node("y3")));
    add(ways, "history previous", "v3", "m2", g -> g.history().previous());
    add(ways, "history variation", "p2", "y3", g -> g.history().nextVariation(1));
    add(ways, "history start", "y3", "start", g -> g.history().toStart());
    add(ways, "history branch top", "y3", "p2", g -> g.history().toBranchTop());
    add(ways, "history move number", "y3", "v1", g -> g.history().goToMoveNumber(1, false));
    add(ways, "recorded variation", "start", null,
        g -> g.history().appendVariationMove(4, 4, Stone.BLACK, true));
    // Online records.
    add(ways, "online move", "m2", null,
        g -> assertTrue(g.history().playOnlineMove(3, new int[] {4, 4}, Stone.BLACK)));
    add(ways, "online move for an earlier position", "y3", null,
        g -> assertTrue(g.history().playOnlineMove(1, new int[] {4, 4}, Stone.BLACK)));
    add(ways, "online update", "m2", null, g -> g.history().applyOnlineUpdate(
        history -> history.playOnlineMove(3, new int[] {4, 4}, Stone.BLACK)));
    add(ways, "online replacement", "m3", null,
        g -> g.board.replaceOnlineHistory(new Game("y3").history(), current -> false));
    // A rejected move, and whole records. Deleting a move clears the infos and updates them all.
    add(ways, "failed synchronized move", "m3", "m2",
        g -> assertTrue(g.board.discardFailedReadBoardMove(g.node("m3")).isPresent()));
    add(ways, "load a record", "m3", null, g -> g.board.setHistory(new Game("y3").history()));
    add(ways, "load a file", "m3", null, g -> g.board.setFileHistory(
        new Game("y3").history(), false, false, false, false));
    add(ways, "undo or end a trial", "y3", null, g -> {
      Board.GameStateSnapshot saved = g.board.captureGameState();
      g.board.goToMoveNumber(0);
      g.board.restoreGameState(saved);
    });
    add(ways, "undo a clear", "y3", "m3", g -> {
      Board.ClearStateSnapshot saved = g.board.captureClearState();
      g.board.setHistory(emptyHistory());
      // Nothing shows the record now, so nothing follows this move.
      g.history.setHead(g.node("m3"));
      g.board.restoreClearState(saved);
    });
    // A position that becomes the start of a new record, which is then played on.
    add(ways, "a flattened position", "m3", null, g -> {
      g.board.flatten();
      goToTheOtherVariation(g.board);
    });
    add(ways, "a flattened problem", "m3", null, g -> {
      BoardHistoryList shown = g.history();
      g.board.flattenWithCondition(
          shown.getStones(), shown.getZobrist().clone(), true, List.of(), 6.5);
      goToTheOtherVariation(g.board);
    });
    return ways;
  }

  private static void goToTheOtherVariation(Board board) throws Exception {
    BoardHistoryList history = board.getHistory();
    BoardHistoryNode start = history.getStart();
    history.place(4, 4, Stone.BLACK);
    BoardHistoryNode first = history.getCurrentHistoryNode();
    history.setHead(start);
    history.place(4, 3, Stone.BLACK, true);
    int i = 0;
    for (BoardHistoryNode node : List.of(start, first, history.getCurrentHistoryNode())) {
      Game.analyze(node.getData(), 40 + 3 * i++);
    }
    refresh(board);
    history.setHead(first);
  }

  private static void add(
      List<Named<Way>> ways, String name, String from, String to, Move move) {
    ways.add(Named.of(name, new Way(from, to, move)));
  }

  @ParameterizedTest
  @MethodSource("ways")
  void displayedLineIsInTheSharedInfoAtOnce(Way way) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Board board = new Board() {
        @Override
        public void clearAfterMove() {} // resets widgets, which this test does not have
      };
      Lizzie.board = board;
      Game game = new Game(way.from);
      board.setHistory(game.history);
      game.board = board;
      refresh(board);
      Map<BoardHistoryNode, BoardHistoryNode> before = assertDisplayedLine(board);

      way.move.run(game);

      if (way.to != null) {
        assertEquals(game.node(way.to), board.getHistory().getCurrentHistoryNode());
      }
      assertNotEquals(before, assertDisplayedLine(board), "the way must display another line");
      refresh(board);
      assertDisplayedLine(board);
    }
  }

  /** Checks both engines at every fork of the displayed line and returns the moves shown there. */
  private static Map<BoardHistoryNode, BoardHistoryNode> assertDisplayedLine(Board board) {
    Map<BoardHistoryNode, BoardHistoryNode> shown = new IdentityHashMap<>();
    BoardHistoryNode node = board.getHistory().getCurrentHistoryNode();
    for (BoardHistoryNode move = node; move.previous().isPresent(); move = move.previous().get()) {
      shown.put(move.previous().get(), move);
    }
    for (; node.next(true).isPresent(); node = node.next(true).get()) {
      shown.put(node, node.next(true).get());
    }
    shown.keySet().removeIf(fork -> fork.numberOfChildren() < 2);
    assertTrue(!shown.isEmpty());
    shown.forEach((fork, move) -> {
      BoardData data = move.getData();
      BoardData parent = fork.getData();
      assertMove(fork.nodeInfo, data, data.getPlayouts(), parent.getPlayouts(), data.winrate,
          board.lastWinrateDiff(move));
      assertMove(fork.nodeInfo2, data, data.getPlayouts2(), parent.getPlayouts2(), data.winrate2,
          board.lastWinrateDiff2(move));
    });
    return shown;
  }

  private static void assertMove(NodeInfo info, BoardData move, int playouts, int previousPlayouts,
      double winrate, double diffWinrate) {
    assertArrayEquals(move.lastMove.orElseThrow(), info.coords);
    assertEquals(playouts, info.playouts);
    assertEquals(previousPlayouts, info.previousPlayouts);
    assertEquals(playouts > 0 && previousPlayouts > 0, info.analyzed);
    if (info.analyzed) {
      assertEquals(100 - winrate, info.winrate, 1e-9);
      assertEquals(diffWinrate, info.diffWinrate, 1e-9);
    }
  }

  private static BoardHistoryList emptyHistory() {
    return new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight));
  }

  private static void refresh(Board board) throws Exception {
    CountDownLatch completed = new CountDownLatch(1);
    board.setMovelistAll(completed::countDown);
    assertTrue(completed.await(5, TimeUnit.SECONDS));
  }

  /**
   * An analyzed record with forks on the main line and in a variation:
   *
   * <pre>
   * start - m1 - m2 - m3
   *       |         - v3
   *       - v1 - p2 (a pass) - x3
   *                          - y3
   * </pre>
   */
  private static final class Game {
    private final BoardHistoryList history = emptyHistory();
    private final BoardHistoryNode start = history.getStart();
    private final Map<String, BoardHistoryNode> nodes = new LinkedHashMap<>();
    private Board board;

    Game(String current) {
      nodes.put("start", start);
      play("start", "m1", 1, 1, Stone.BLACK);
      play("m1", "m2", 1, 2, Stone.WHITE);
      play("m2", "m3", 3, 1, Stone.BLACK);
      play("m2", "v3", 3, 3, Stone.BLACK);
      play("start", "v1", 2, 2, Stone.BLACK);
      history.pass(Stone.WHITE);
      nodes.put("p2", history.getCurrentHistoryNode());
      play("p2", "x3", 0, 1, Stone.BLACK);
      play("p2", "y3", 0, 3, Stone.BLACK);
      int i = 0;
      for (BoardHistoryNode node : nodes.values()) analyze(node.getData(), 40 + 3 * i++);
      history.setHead(node(current));
    }

    private void play(String before, String name, int x, int y, Stone color) {
      BoardHistoryNode parent = node(before);
      history.setHead(parent);
      history.place(x, y, color, parent.numberOfChildren() > 0);
      nodes.put(name, history.getCurrentHistoryNode());
    }

    BoardHistoryNode node(String name) {
      return nodes.get(name);
    }

    /** The one on the board, which some ways replace. */
    BoardHistoryList history() {
      return board == null ? history : board.getHistory();
    }

    private static void analyze(BoardData data, double winrate) {
      data.tryToSetBestMoves(candidates(winrate), "test", false, 200, null);
      data.tryToSetBestMoves2(candidates(winrate + 1), "test", false, 300, null);
    }

    private static List<MoveData> candidates(double winrate) {
      MoveData candidate = new MoveData();
      candidate.coordinate = "D4";
      candidate.playouts = 200;
      candidate.winrate = winrate;
      return new ArrayList<>(List.of(candidate));
    }
  }
}
