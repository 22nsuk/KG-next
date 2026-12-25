package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.ScoreResult;
import featurecat.lizzie.gui.SubBoardRenderer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The score belongs to the game on the board, so it ends when another game takes the board. */
class ScoreOfReplacedGameTest {
  @TempDir Path temp;
  private RulesLayerTestHarness env;
  private SubBoardRenderer previousSubBoardRenderer;
  private ScoringFrame frame;

  @BeforeEach
  void openBoard() throws Exception {
    previousSubBoardRenderer = LizzieFrame.subBoardRenderer;
    env = RulesLayerTestHarness.open(9);
    LizzieFrame.subBoardRenderer = RulesLayerTestHarness.allocate(SubBoardRenderer.class);
    LizzieFrame.boardRenderer.setBoardLength(400, 400);
    Lizzie.config.readKomi = true;
    frame = RulesLayerTestHarness.allocate(ScoringFrame.class);
    frame.offEdt = Collections.synchronizedList(new ArrayList<>());
    Lizzie.frame = frame;
  }

  @AfterEach
  void closeBoard() throws Exception {
    SwingUtilities.invokeAndWait(() -> {});
    env.close();
    LizzieFrame.subBoardRenderer = previousSubBoardRenderer;
  }

  @ParameterizedTest
  @CsvSource({
    "9, open a file, 19", "19, open a file, 19", "19, open a small file, 9",
    "9, paste a game, 19", "9, open a GIB file, 19", "9, change the size, 13",
    "19, clear the board, 19", "19, clear for a file, 19", "19, open an online room, 19",
    "19, place handicap stones, 19",
    "9, follow an online game, 19", "9, show an online game, 19", "19, undo an edit, 19"
  })
  void theScoreEndsWhenAnotherGameTakesTheBoard(int size, String change, int newSize)
      throws Exception {
    env.board().reopen(size, size);
    env.board().place(2, 2, Stone.BLACK);
    Board.GameStateSnapshot before = env.board().captureGameState();
    score();

    switch (change) {
      case "open a file" -> assertTrue(SGFParser.load(file("a.sgf", 19), false, false));
      case "open a small file" -> assertTrue(SGFParser.load(file("a.sgf", 9), false, false));
      case "paste a game" -> assertTrue(SGFParser.loadFromString(sgf(19), false));
      case "open a GIB file" -> {
        Path gib = temp.resolve("a.gib");
        Files.writeString(gib, "\\[GAMEINFOMAIN=GONGJE:65,\\]\r\nSTO 0 1 1 3 3\nSTO 0 2 2 15 15\n");
        assertTrue(GIBParser.load(gib.toString()));
      }
      case "change the size" -> env.board().reopen(13, 13);
      case "clear the board" -> env.board().clear(false);
      case "clear for a file" -> env.board().clearWithoutPrimaryEngineForwarding();
      case "open an online room" -> env.board().clearForOnline();
      case "place handicap stones" -> assertTrue(env.board().setupFixedHandicap(4));
      case "follow an online game" ->
          env.board().syncOnlineHistory(SGFParser.parseSgf(sgf(19), true), history -> null);
      case "show an online game" -> env.board().setHistory(SGFParser.parseSgf(sgf(19), true));
      case "undo an edit" -> env.board().restoreGameState(before);
      default -> throw new AssertionError(change);
    }

    assertEquals(newSize, Board.boardWidth);
    assertFalse(frame.isInScoreMode);
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(1, frame.closed);
    assertEquals(List.of(), frame.offEdt);
  }

  /** The window of the old score closes later, and must not take a new score with it. */
  @Test
  void aNewScoreStaysOpen() throws Exception {
    score();
    SwingUtilities.invokeAndWait(
        () -> {
          env.board().clear(false);
          score();
        });
    SwingUtilities.invokeAndWait(() -> {});

    assertTrue(frame.isInScoreMode);
    assertEquals(0, frame.closed);
  }

  @Test
  void theScoreStaysWithItsGame() throws Exception {
    env.board().place(2, 2, Stone.BLACK);
    score();
    int shown = frame.drawn;

    env.board().getHistory().getGameInfo().setKomi(0.5);
    SwingUtilities.invokeAndWait(() -> {});

    assertTrue(frame.isInScoreMode);
    assertEquals(shown + 1, frame.drawn);
  }

  /** The same as the button that counts the points, without a real window. */
  private void score() {
    GroupInfo info = new GroupInfo();
    info.oriStones = env.board().getData().stones;
    info.groupStatus = new GroupStatus[Board.boardWidth][Board.boardHeight];
    for (GroupStatus[] column : info.groupStatus)
      for (int y = 0; y < column.length; y++) column[y] = new GroupStatus();
    info.scoreResult = RulesLayerTestHarness.allocate(ScoreWindow.class);
    env.board().boardGroupInfo = info;
    frame.isInScoreMode = true;
    env.board().showGroupResult();
  }

  private String file(String name, int size) throws Exception {
    return Files.writeString(temp.resolve(name), sgf(size)).toString();
  }

  private static String sgf(int size) {
    return "(;GM[1]SZ[" + size + "]KM[6.5];B[cc];W[gg])";
  }

  private static final class ScoreWindow extends ScoreResult {
    private ScoreWindow() {
      super(null);
    }

    @Override
    public void setScore(
        int blackAlive, int blackPoint, int whiteAlive, int whitePoint, int blackCaptures,
        int whiteCaptures, double komi) {}

    @Override
    public void setVisible(boolean visible) {}
  }

  private static final class ScoringFrame extends LizzieFrame {
    private int drawn;
    private int closed;
    private List<String> offEdt;

    @Override
    public void drawScore(GroupInfo info) {
      drawn++;
    }

    @Override
    public void clearScore() {
      closed++;
      if (!SwingUtilities.isEventDispatchThread()) offEdt.add("clearScore");
    }

    @Override
    public void refresh() {}

    @Override
    public void refresh(int mode) {}

    @Override
    public void resetTitle() {}

    @Override
    public void setPlayers(String whitePlayer, String blackPlayer) {}

    @Override
    public void setResult(String result) {}

    @Override
    public void clearKataEstimate() {}

    @Override
    public void requestProblemListRefresh() {}

    @Override
    protected void scheduleMovelistRefreshAfterKifuLoad() {}

    @Override
    public void scheduleResumeAnalysisAfterLoad(int delayMillis, Runnable action) {}

    @Override
    public void updateTitle() {}

    @Override
    public boolean stopAiPlayingAndPolicy() {
      return false;
    }
  }
}
