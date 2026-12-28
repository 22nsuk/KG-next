package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.LizzieFrame;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A game that goes on from the middle of a record is a variation of it. */
class GameForwardNavigationTest {
  // The engine's move 3 is the one of the record, the user's move 4 is not.
  private static final String RECORD =
      "(;SZ[5];B[aa];W[bb];B[cc];W[dd];B[ee];W[ae];B[ea];W[ac])";

  private enum Forward {
    STEPS {
      @Override
      void go() {
        for (int i = 0; i < 4; i++) Lizzie.board.nextMove(false);
      }
    },
    NUMBER {
      @Override
      void go() {
        Lizzie.board.goToMoveNumberBeyondBranch(5);
      }
    },
    BEFORE_THE_NEXT {
      @Override
      void go() {
        Lizzie.board.goToPositionBeforeMoveBeyondBranch(6);
      }
    },
    LAST {
      @Override
      void go() {
        Lizzie.frame.lastMove();
      }
    };

    abstract void go();
  }

  @ParameterizedTest
  @EnumSource(Forward.class)
  void forwardComesBackToTheGame(Forward forward) throws Exception {
    try (Game game = new Game()) {
      Lizzie.board.goToMoveNumber(1);
      forward.go();
      assertEquals("game 5", game.at());
    }
  }

  @Test
  void aGameByAnalysisIsNoDifferent() throws Exception {
    try (Game game = new Game()) {
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
      Lizzie.board.goToMoveNumber(3);
      Lizzie.board.nextMove(false);
      assertEquals("game 4", game.at());
    }
  }

  /** The control: this has always been so. */
  @ParameterizedTest
  @EnumSource(value = Forward.class, names = {"STEPS", "NUMBER", "BEFORE_THE_NEXT"})
  void withoutAGameForwardIsTheMainLine(Forward forward) throws Exception {
    try (Game game = new Game()) {
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      Lizzie.board.goToMoveNumber(1);
      forward.go();
      assertEquals("record 5", game.at());
    }
  }

  @Test
  void aPositionThatNobodyHasLeftGoesOnInTheMainLine() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      // The parser goes through the second variation last.
      env.board().setHistory(SGFParser.parseSgf("(;SZ[5];B[aa](;W[bb];B[cc])(;W[dd];B[ee]))", true));
      Lizzie.frame.isPlayingAgainstLeelaz = true;
      Lizzie.board.goToMoveNumber(3);
      assertEquals("cc", last(env.current()));
    }
  }

  @Test
  void aNumberThatOnlyTheRecordHasIsFoundThere() throws Exception {
    for (int from : new int[] {5, 3, 1}) {
      try (Game game = new Game()) {
        Lizzie.board.goToMoveNumber(from);
        Lizzie.board.goToMoveNumberBeyondBranch(7);
        assertEquals("record 7", game.at(), "from " + from);
      }
    }
  }

  @Test
  void aMoveListedFromTheMainTrunkIsFoundThere() throws Exception {
    for (int from : new int[] {5, 3, 1}) {
      try (Game game = new Game()) {
        Lizzie.board.goToMoveNumber(from);
        Lizzie.board.goToMoveNumberOnMainTrunk(4);
        assertEquals("record 4", game.at(), "from " + from);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {5, 3, 1})
  void aClickOnTheMainLineOfTheGraphGoesThere(int from) throws Exception {
    try (Game game = new Game()) {
      Lizzie.board.goToMoveNumber(from);
      Method click =
          LizzieFrame.class.getDeclaredMethod(
              "goToWinrateGraphTarget", BoardHistoryNode.class, boolean.class);
      click.setAccessible(true);
      assertTrue((boolean) click.invoke(Lizzie.frame, game.record.get(6), false));
      assertEquals("record 6", game.at());
    }
  }

  @Test
  void aDeletedMoveIsNotComeBackTo() throws Exception {
    try (Game game = new Game()) {
      Lizzie.board.goToMoveNumber(4);
      BoardHistoryNode own = Lizzie.board.getHistory().getCurrentHistoryNode();
      own.deleteChild(0);
      Lizzie.board.goToMoveNumber(3);
      Lizzie.board.goToMoveNumber(5);
      assertEquals("game 4", game.at());
      Lizzie.board.goToMoveNumber(3);
      BoardHistoryNode fork = Lizzie.board.getHistory().getCurrentHistoryNode();
      fork.deleteChild(fork.indexOfNode(own));
      Lizzie.board.goToMoveNumber(1);
      Lizzie.board.goToMoveNumber(5);
      assertEquals("record 5", game.at());
    }
  }

  @Test
  void theRecordKeepsItsOrder() throws Exception {
    try (Game game = new Game()) {
      Lizzie.board.goToMoveNumber(0);
      Lizzie.frame.lastMove();
      assertTrue(game.record.get(8).isMainTrunk());
      assertFalse(game.own.get(1).isMainTrunk());
      assertEquals(8, Lizzie.board.getHistory().mainTrunkLength());
    }
  }

  private static String last(BoardHistoryNode node) {
    int[] at = node.getData().lastMove.orElseThrow();
    return "" + (char) ('a' + at[0]) + (char) ('a' + at[1]);
  }

  /** Goes on from move 2 with two moves of its own after the record's move 3. */
  private static final class Game implements AutoCloseable {
    private final RulesLayerTestHarness env = RulesLayerTestHarness.open();
    private final List<BoardHistoryNode> record = new ArrayList<>();
    private final List<BoardHistoryNode> own = new ArrayList<>();

    Game() throws Exception {
      Board board = env.board();
      board.setHistory(SGFParser.parseSgf(RECORD, true));
      for (BoardHistoryNode node = board.getHistory().getStart();
          node != null;
          node = node.next().orElse(null)) record.add(node);
      board.goToMoveNumber(2);
      Lizzie.frame.isPlayingAgainstLeelaz = true;
      board.place(2, 2, Stone.BLACK);
      assertEquals("record 3", at());
      board.place(2, 0, Stone.WHITE);
      own.add(env.current());
      board.place(0, 2, Stone.BLACK);
      own.add(env.current());
      assertEquals("game 5", at());
    }

    String at() {
      BoardHistoryNode node = env.current();
      return (own.contains(node) ? "game " : "record ") + node.getData().moveNumber;
    }

    @Override
    public void close() throws Exception {
      env.close();
    }
  }
}
