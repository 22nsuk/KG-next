package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.HumanSlAnalysisRunner;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.gui.BoardRenderer;
import featurecat.lizzie.gui.HumanSlGameController;
import featurecat.lizzie.gui.HumanSlTrainingBar;
import featurecat.lizzie.gui.Input;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.SelectedSuggestionRenderer;
import featurecat.lizzie.training.HumanSlTrainingConfig;
import featurecat.lizzie.training.HumanSlTrainingSession;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A game that goes on from the middle of a record is a variation of it. */
class GameForwardNavigationTest {
  private static final String RECORD =
      "(;SZ[5];B[aa];W[bb];B[cc];W[dd];B[ee];W[ae];B[ea]C[here];W[ac])";
  private static final String MAIN = "aa bb cc dd ee ae ea ac";
  // The engine's move 3 is the one of the record, the user's move 4 is not.
  private static final String GAME = "aa bb cc ca ac";
  // The game goes on in the second variation, which has two more moves after it.
  private static final String REUSED =
      "(;SZ[5];B[aa];W[bb](;B[cc];W[dd];B[ee])(;B[ce];W[ec];B[ae];W[ea]))";

  private enum Forward {
    STEPS {
      @Override
      void go() {
        for (int i = 0; i < 4; i++) forward(1);
      }
    },
    TEN {
      @Override
      void go() {
        forward(10);
      }
    },
    LAST {
      @Override
      void go() throws Exception {
        key(KeyEvent.VK_END, 0);
      }
    };

    abstract void go() throws Exception;
  }

  /** What the buttons and the wheel call. */
  private static boolean forward(int moves) {
    return Lizzie.board.nextMovesOfTheUser(moves, false);
  }

  @ParameterizedTest
  @EnumSource(Forward.class)
  void forwardComesBackToTheGame(Forward forward) throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(1);
      forward.go();
      assertEquals(GAME, line());
    }
  }

  @ParameterizedTest
  @EnumSource(Forward.class)
  void alsoWhenTheFirstMoveIsNotTheOneOfTheRecord(Forward forward) throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "ce", "pass", "ac")) {
      Lizzie.board.goToMoveNumber(1);
      forward.go();
      assertEquals("aa bb ce pass ac", line());
    }
  }

  @ParameterizedTest
  @EnumSource(Forward.class)
  void aGameWithNothingAfterItsStartGoesOnAsBefore(Forward forward) throws Exception {
    try (RulesLayerTestHarness env = game("(;SZ[5];B[aa];W[bb])", 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(1);
      forward.go();
      assertEquals(GAME, line());
    }
  }

  /** The control: this has always been so. */
  @ParameterizedTest
  @EnumSource(Forward.class)
  void withoutAGameForwardIsTheMainLine(Forward forward) throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      Lizzie.board.goToMoveNumber(1);
      forward.go();
      assertEquals(forward == Forward.STEPS ? "aa bb cc dd ee" : MAIN, line());
    }
  }

  @Test
  void aGameByAnalysisIsNoDifferent() throws Exception {
    try (RulesLayerTestHarness env = record(RECORD, 2)) {
      Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
      play("cc", "ca", "ac");
      Lizzie.board.goToMoveNumber(3);
      forward(1);
      assertEquals("aa bb cc ca", line());
    }
  }

  @Test
  void aBoardThatOnlyAnswersAnotherProgramIsNotAGame() throws Exception {
    try (RulesLayerTestHarness env = record(RECORD, 2)) {
      Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
      Lizzie.frame.bothSync = true;
      play("cc", "ca", "ac");
      Lizzie.board.goToMoveNumber(3);
      forward(1);
      assertEquals("aa bb cc dd", line());
    }
  }

  /** The menu of the board adds the line of a suggestion, here with the renderer that shows it. */
  @ParameterizedTest
  @ValueSource(ints = {5, 4, 3, 1})
  void aSuggestionAddedAsAVariationIsNotTheGame(int from) throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(from);
      String position = line();
      int variations = env.current().numberOfChildren();
      addSuggestion();
      assertEquals(position, line());
      assertTrue(env.current().numberOfChildren() > variations, "added");
      if (from == 5) Lizzie.board.goToMoveNumber(3);
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME, line());
    }
  }

  /**
   * At the end of another variation these are put on the board like the moves of the game. "ce" is
   * a position with the engine to move and "ce ec" one with the user to move.
   */
  @ParameterizedTest
  @CsvSource({
    "ce, nothing", "ce, suggestion", "ce, two suggestions", "ce, insert", "ce, switch", "ce, drag",
    "ce, delete", "ce ec, nothing", "ce ec, suggestion", "ce ec, two suggestions", "ce ec, insert",
    "ce ec, switch", "ce ec, drag", "ce ec, delete"
  })
  void whatIsAddedAtTheEndOfAnotherVariationIsNotTheGame(String variation, String what)
      throws Exception {
    String other = variation.equals("ce") ? "(;B[ce])" : "(;B[ce];W[ec])";
    try (RulesLayerTestHarness env =
        game("(;SZ[5];B[aa];W[bb](;B[cc];W[ca];B[ac])" + other + ")", 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(2);
      Lizzie.board.moveToAnyPosition(env.current().getVariations().get(1));
      while (forward(1)) {}
      assertEquals("aa bb " + variation, line());
      int[] last = env.current().getData().lastMove.orElseThrow();
      switch (what) {
        case "nothing" -> {}
        case "suggestion" -> Lizzie.frame.addSuggestionAsBranch(suggests("E4"));
        case "two suggestions" -> Lizzie.frame.addSuggestionAsBranch(suggests("E4", "E3"));
        case "insert" -> Lizzie.frame.insertMove(new int[] {4, 1}, variation.equals("ce ec"));
        case "switch" -> Lizzie.board.editMove(last, true, false);
        case "delete" -> Lizzie.board.editMove(last, false, true);
        default -> drag(last, new int[] {4, 1});
      }
      if (what.equals("nothing")) assertEquals("aa bb " + variation, line());
      if (what.contains("suggestion") || what.equals("insert")) {
        assertTrue(line().startsWith("aa bb " + variation + " eb"), line());
      }
      if (what.equals("drag")) assertTrue(line().endsWith(" eb"), line());
      Lizzie.board.goToMoveNumber(2);
      forward(1);
      assertEquals("aa bb cc", line());
      Lizzie.board.goToMoveNumber(2);
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME, line());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"B[]", "B[];PL[W]"})
  void aPassAtTheLeafAlsoCountsWhenAddingASuggestion(String leaf) throws Exception {
    try (RulesLayerTestHarness env =
        game("(;SZ[5];B[aa];W[bb](;B[cc];W[ca];B[ac])(;" + leaf + "))", 5)) {
      Lizzie.board.goToMoveNumber(2);
      Lizzie.board.moveToAnyPosition(env.current().getVariations().get(1));
      while (forward(1)) {}
      BoardHistoryNode before = env.current();
      Lizzie.frame.addSuggestionAsBranch(suggests("pass", "E4"));
      assertTrue(before.next().isEmpty());
      assertEquals(before, env.current());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aSuggestionDoesNotResetTheUsersClock(boolean userBlack) throws Exception {
    boolean showing = LizzieFrame.isShowingByoTime;
    try (RulesLayerTestHarness env =
        game("(;SZ[5];B[aa];W[bb](;B[cc];W[ca];B[ac])(;B[ce]))", 5)) {
      Lizzie.board.goToMoveNumber(2);
      BoardHistoryNode fork = env.current();
      Lizzie.board.moveToAnyPosition(fork.getVariations().get(1));
      Lizzie.frame.playerIsBlack = userBlack;
      LizzieFrame.isShowingByoTime = true;
      Lizzie.frame.maxByoTimes = 15;
      Lizzie.frame.byoSeconds = 13;
      Lizzie.frame.addSuggestionAsBranch(suggests("E4", "pass"));
      assertEquals("aa bb ce eb pass", line());
      assertEquals(13, Lizzie.frame.byoSeconds);
      Lizzie.board.moveToAnyPosition(fork);
      assertEquals(13, Lizzie.frame.byoSeconds);
      Lizzie.frame.playerIsBlack = true;
      Lizzie.board.pass();
      assertEquals(15, Lizzie.frame.byoSeconds);
    } finally {
      LizzieFrame.isShowingByoTime = showing;
    }
  }

  /** At a leaf, adding a suggestion advances the board. Every later undo needs a matching play. */
  @ParameterizedTest
  @CsvSource({
    "aga, true,  E4,         eb,         W E4",
    "aga, false, E4,         eb,         W E4",
    "aga, true,  E4 D2,      eb dd,      W E4|B D2",
    "aga, false, E4 D2,      eb dd,      W E4|B D2",
    "aga, true,  E4 pass D2, eb pass dd, W E4|B pass|W D2",
    "aga, false, E4 pass D2, eb pass dd, W E4|B pass|W D2",
    "aga, true,  E4 pass pass,    eb pass, W E4|B pass",
    "aga, false, E4 pass PASS D2, eb pass, W E4|B pass",
    "aga, true,  E4 resign pass,  eb,      W E4",
    "aga, false, E4 ReSiGn D2,    eb,      W E4",
    "aga, true,  E4 Z9 pass,      eb,      W E4",
    "aga, false, E4 E4 pass,      eb,      W E4",
    "japanese, true, E4 pass pass D2, eb pass pass dd, W E4|B pass|W pass|B D2",
    "korean, false, E4 pass pass D2, eb pass pass dd, W E4|B pass|W pass|B D2",
    "aga-button, true,  E4 pass pass D2,   eb pass pass dd, W E4|B pass|W pass|B D2",
    "aga-button, false, E4 pass pass pass, eb pass pass,    W E4|B pass|W pass",
    "aga-button, true,  E4 pass D2 pass pass, eb pass dd pass, W E4|B pass|W D2|B pass"
  })
  void addingAtALeafKeepsTheEngineAtTheDisplayedPosition(
      String rules, boolean engineTurn, String moves, String recorded, String plays) throws Exception {
    try (RulesLayerTestHarness env =
        game("(;SZ[5]RU[" + rules + "];B[aa];W[bb](;B[cc];W[ca];B[ac])(;B[ce]))", 5)) {
      Lizzie.board.goToMoveNumber(2);
      BoardHistoryNode common = env.current();
      Lizzie.board.moveToAnyPosition(common.getVariations().get(1));
      assertEquals("aa bb ce", line());
      Lizzie.frame.playerIsBlack = engineTurn;
      List<String> commands = new ArrayList<>();
      Lizzie.setPrimaryEngine(
          new Leelaz("") {
            @Override
            public boolean isStarted() {
              return true;
            }

            @Override
            public boolean isLoaded() {
              return true;
            }

            @Override
            public void playMove(Stone color, String move, boolean addPlayer, boolean blackToPlay) {
              commands.add((color.isBlack() ? "B " : "W ") + move);
            }

            @Override
            public void genmove(String color) {
              commands.add("genmove " + color);
            }

            @Override
            public void undo(boolean addPlayer, boolean blackToPlay) {
              commands.add("undo");
            }
          });
      EngineManager.isEmpty = false;
      Lizzie.frame.addSuggestionAsBranch(suggests(moves.split(" ")));
      assertEquals("aa bb ce " + recorded, line());
      List<String> expected = List.of(plays.split("[|]"));
      assertEquals(expected, commands);
      int length = expected.size();
      Lizzie.board.moveToAnyPosition(common);
      assertEquals("aa bb", line());
      assertEquals(java.util.Collections.nCopies(length + 1, "undo"),
          commands.subList(length, commands.size()));
      forward(3);
      assertEquals(GAME, line());
      assertEquals(List.of("B C3", "W C5", "B A3"), commands.subList(2 * length + 1, commands.size()));
    }
  }

  /** The game is a variation of the record itself. As after an edit, until the next move. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void whatIsAddedAtTheEndOfTheGameIsNotTheGame(boolean coach) throws Exception {
    try (RulesLayerTestHarness env = coach ? coachGame() : game(RECORD, 2, "cc", "ca", "ac")) {
      BoardHistoryNode end = env.current();
      Lizzie.frame.addSuggestionAsBranch(suggests("E4", "E3", "D2"));
      assertEquals(GAME + " eb ec dd", line());
      Lizzie.board.goToMoveNumber(1);
      key(KeyEvent.VK_END, 0);
      assertEquals(MAIN, line());
      Lizzie.board.moveToAnyPosition(end);
      play("ce");
      Lizzie.board.goToMoveNumber(1);
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME + " ce", line());
    }
  }

  /** The engine has answered in the variation: the game goes on there. */
  @Test
  void aSuggestionThatTheEngineAnswersIsTheGame() throws Exception {
    try (RulesLayerTestHarness env = game(REUSED, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(5);
      Lizzie.frame.addSuggestionAsBranch(suggests("E4", "E3"));
      assertEquals(GAME + " eb ec", line());
      play("ce");
      Lizzie.board.goToMoveNumber(1);
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME + " eb ec ce", line());
    }
  }

  /** A move is put after stones that were set up without playing the others again. */
  @Test
  void aMoveInsertedAfterASetupIsNotTheGame() throws Exception {
    try (RulesLayerTestHarness env =
        game("(;SZ[5];B[aa];W[bb](;B[cc];W[ca];B[ac])(;AB[ee]))", 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(2);
      Lizzie.board.moveToAnyPosition(env.current().getVariations().get(1));
      Lizzie.frame.insertMove(new int[] {4, 1}, true);
      assertTrue(line().endsWith(" eb"), line());
      Lizzie.board.moveToAnyPosition(env.current().previous().get().previous().orElseThrow());
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME, line());
    }
  }

  private static BoardRenderer suggests(String... moves) throws Exception {
    // The frame of the harness is made without its fields.
    Consumer<String> play =
        move -> Board.asCoordinates(move).ifPresent(at -> Lizzie.board.place(at[0], at[1]));
    Field place = LizzieFrame.class.getDeclaredField("placeVariation");
    place.setAccessible(true);
    place.set(Lizzie.frame, play);
    return new SelectedSuggestionRenderer(List.of(moves), new int[] {0, 0});
  }

  private static void drag(int[] from, int[] to) throws Exception {
    Field start = LizzieFrame.class.getDeclaredField("startcoords");
    start.setAccessible(true);
    start.set(Lizzie.frame, from);
    Lizzie.frame.DraggedReleased(
        0,
        0,
        new SelectedSuggestionRenderer(List.of("E4"), to),
        Lizzie.board.getData().lastMoveColor,
        true,
        from);
  }

  private static void addSuggestion() {
    new BoardRenderer(false) {
      @Override
      public Optional<List<String>> selectedVariation() {
        return Optional.of(List.of("E4", "E3", "D2"));
      }
    }.addSuggestionAsBranch();
  }

  /** What the list of the moves does for a move of the main line. */
  @ParameterizedTest
  @ValueSource(ints = {5, 3, 1})
  void aMoveListedFromTheMainLineIsFoundThere(int from) throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(from);
      Lizzie.frame.moveToMainTrunk();
      Lizzie.board.goToPositionBeforeMove(5);
      assertEquals("aa bb cc dd", line());
    }
  }

  @Test
  void aNumberIsThatOfTheRecord() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(1);
      Lizzie.board.goToMoveNumberBeyondBranch(5);
      assertEquals("aa bb cc dd ee", line());
      Lizzie.board.goToMoveNumberBeyondBranch(7);
      assertEquals("aa bb cc dd ee ae ea", line());
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {5, 3, 1})
  void aClickOnTheMainLineOfTheGraphGoesThere(int from) throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      BoardHistoryNode target = env.board().getHistory().getStart();
      for (int i = 0; i < 6; i++) target = target.next().orElseThrow();
      Lizzie.board.goToMoveNumber(from);
      Method click =
          LizzieFrame.class.getDeclaredMethod(
              "goToWinrateGraphTarget", BoardHistoryNode.class, boolean.class);
      click.setAccessible(true);
      assertTrue((boolean) click.invoke(Lizzie.frame, target, false));
      assertEquals("aa bb cc dd ee ae", line());
    }
  }

  @Test
  void lookingAtAMoveBeforeTheForkChangesNothing() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumberOnMainTrunk(1);
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME, line());
      Lizzie.board.goToMoveNumber(1);
      assertFalse(Lizzie.board.goToMoveNumberOnMainTrunk(1));
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME, line());
    }
  }

  /** The engine waits at the end of the game, also when the record goes on from there. */
  @ParameterizedTest
  @EnumSource(Forward.class)
  void theGameEndsBeforeTheOldMovesAfterIt(Forward forward) throws Exception {
    try (RulesLayerTestHarness env = game(REUSED, 2, "ce", "ec")) {
      Lizzie.board.goToMoveNumber(1);
      for (int i = 0; i < 3; i++) {
        forward.go();
        assertEquals("aa bb ce ec", line(), "time " + i);
      }
      // Beside the game and after it this is the record, as always.
      Lizzie.board.moveToAnyPosition(env.current().next().orElseThrow());
      forward(1);
      assertEquals("aa bb ce ec ae ea", line());
      Lizzie.board.goToMoveNumber(4);
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      forward(1);
      assertEquals("aa bb ce ec ae", line());
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {KeyEvent.VK_DOWN, KeyEvent.VK_PAGE_DOWN, KeyEvent.VK_END})
  void theKeysDoNotLeaveTheGameWithTheCoach(int key) throws Exception {
    try (RulesLayerTestHarness env = record(RECORD, 2)) {
      playWithCoach("ca", "ac", "cc", "ec");
      // Played once more, so that what followed is not of the game any longer.
      Lizzie.board.goToMoveNumber(3);
      play("ac");
      assertEquals(1, env.current().numberOfChildren());
      for (int i = 0; i < 3; i++) {
        key(key, 0);
        assertEquals("aa bb ca ac", line(), "time " + i);
      }
      Lizzie.board.goToMoveNumber(1);
      for (int i = 0; i < 4; i++) key(key, 0);
      assertEquals("aa bb ca ac", line());
      SwingUtilities.invokeAndWait(
          () -> {
            for (int step : new int[] {-1, 1, 1, 1}) Lizzie.board.navigateHistorySteps(step);
          });
      assertEquals("aa bb ca ac", line());
    }
  }

  /** The move of the engine arrives while the children of its position are looked through. */
  @Test
  void theNextMoveIsLookedForUnderTheLockOfTheBoard() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(3);
      boolean[] locked = {true};
      BoardHistoryNode node = env.current();
      node.variations =
          new ArrayList<>(node.variations) {
            @Override
            public Iterator<BoardHistoryNode> iterator() {
              locked[0] &= Thread.holdsLock(Lizzie.board);
              return super.iterator();
            }
          };
      forward(1);
      assertEquals("aa bb cc ca", line());
      assertTrue(locked[0]);
    }
  }

  @Test
  void aTrialLeavesTheGameAsItWas() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(2);
      Board.GameStateSnapshot before = Lizzie.board.beginTrial();
      play("da", "db");
      Lizzie.board.restoreGameState(before);
      assertEquals("aa bb", line());
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME, line());
    }
  }

  @Test
  void anEditTakenBackLeavesTheGameAsItWas() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(2);
      Lizzie.board.deleteMoveNoHintAfter();
      Lizzie.board.cleanedit();
      assertEquals("aa bb", line());
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME, line());
    }
  }

  /** The moves are played again by the edit, the last variation last. */
  @Test
  void afterAnEditForwardIsTheMainLineUntilTheNextMove() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(1);
      Lizzie.frame.insertMove(new int[] {4, 3}, false);
      forward(3);
      assertEquals("aa ed bb cc dd", line());
      play("be");
      Lizzie.board.goToMoveNumber(1);
      key(KeyEvent.VK_END, 0);
      assertEquals("aa ed bb cc dd be", line());
    }
  }

  @Test
  void anotherMoveInstead() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(4);
      play("ec", "ce");
      Lizzie.board.goToMoveNumber(1);
      key(KeyEvent.VK_END, 0);
      assertEquals("aa bb cc ca ec ce", line());
      Lizzie.board.goToMoveNumber(4);
      play("ac");
      Lizzie.board.goToMoveNumber(1);
      forward(10);
      assertEquals(GAME, line());
    }
  }

  @Test
  void deletedMovesAreNotComeBackTo() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.deleteMove();
      Lizzie.board.goToMoveNumber(1);
      forward(10);
      assertEquals("aa bb cc ca", line());
      Lizzie.board.deleteMove();
      Lizzie.board.goToMoveNumber(1);
      forward(10);
      assertEquals("aa bb cc", line());
    }
  }

  @Test
  void theNextGameIsNotTheOneBefore() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      Lizzie.frame.moveToMainTrunk();
      Lizzie.board.goToMoveNumber(4);
      begin();
      Lizzie.board.goToMoveNumber(2);
      forward(2);
      assertEquals("aa bb cc dd", line());
      play("ec", "ce");
      Lizzie.board.goToMoveNumber(1);
      forward(10);
      assertEquals("aa bb cc dd ec ce", line());
    }
  }

  /** The undo brings back the nodes of the game before, and what it had marked. */
  @ParameterizedTest
  @ValueSource(strings = {"delete", "insert", "trial", "delete, then the coach"})
  void whatIsTakenBackInTheNextGameIsNotTheOneBefore(String edit) throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "ce", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(2);
      Board.GameStateSnapshot trial = null;
      if (edit.equals("trial")) trial = Lizzie.board.beginTrial();
      else if (edit.equals("insert")) Lizzie.frame.insertMove(new int[] {4, 3}, true);
      else Lizzie.board.deleteMoveNoHintAfter();
      if (edit.endsWith("coach")) startCoach();
      else begin();
      if (trial != null) Lizzie.board.restoreGameState(trial);
      else Lizzie.board.cleanedit();
      assertEquals("aa bb", line());
      key(KeyEvent.VK_END, 0);
      assertEquals(MAIN, line());
      Lizzie.board.goToMoveNumber(4);
      play("ec");
      Lizzie.board.goToMoveNumber(1);
      key(KeyEvent.VK_END, 0);
      assertEquals("aa bb cc dd ec", line());
    }
  }

  /** The edit plays all moves after it again, and the way back to the root is as long. */
  @Test
  void anEditForgetsTheGameOnce() throws Exception {
    int[] walks = new int[2];
    for (int i = 0; i < 2; i++) {
      try (RulesLayerTestHarness env = record(i == 0 ? "(;SZ[5];B[aa];W[bb];B[cc])" : RECORD, 0)) {
        Counting history = new Counting(env.board().getHistory().getStart());
        env.board().setHistory(history);
        Lizzie.board.goToMoveNumber(1);
        history.walks = 0;
        Lizzie.frame.insertMove(new int[] {4, 3}, false);
        assertEquals(history, env.board().getHistory());
        walks[i] = history.walks;
      }
    }
    assertEquals(walks[0], walks[1]);
  }

  @Test
  void anInsertedMoveTakenBackLeavesTheGameAsItWas() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(2);
      Lizzie.frame.insertMove(new int[] {4, 3}, true);
      Lizzie.board.cleanedit();
      key(KeyEvent.VK_END, 0);
      assertEquals(GAME, line());
    }
  }

  private static class Counting extends BoardHistoryList {
    private int walks;

    Counting(BoardHistoryNode position) {
      super(BoardData.empty(5, 5));
      setHead(position);
    }

    @Override
    public BoardHistoryNode getStart() {
      walks++;
      return super.getStart();
    }

    int walks(Runnable forward) {
      toStart();
      walks = 0;
      forward.run();
      return walks;
    }
  }

  /** The way back to the root is as long as the record, so it is not gone at every step. */
  @Test
  void theLastMoveLooksForTheGameOnce() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Counting history = new Counting(env.current());
      env.board().setHistory(history);
      int single =
          history.walks(
              () -> {
                while (Lizzie.board.nextMove(false)) ;
              });
      assertEquals(MAIN, line());
      // The game has three steps less than the record.
      assertTrue(history.walks(() -> forward(10)) <= single + 1, "in the game");
      assertEquals(GAME, line());
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      assertEquals(single, history.walks(() -> forward(8)), "without a game");
      assertEquals(MAIN, line());
      int queued =
          history.walks(() -> assertDoesNotThrow(() -> onEdt(() -> Lizzie.board.navigateHistorySteps(8))));
      assertEquals(MAIN, line());
      Lizzie.frame.humanSlGame = RulesLayerTestHarness.allocate(HumanSlGameController.class);
      assertTrue(
          history.walks(() -> assertDoesNotThrow(() -> onEdt(() -> Lizzie.board.navigateHistorySteps(8))))
              <= queued + 1,
          "queued");
      assertEquals(GAME, line());
    }
  }

  private static void onEdt(Runnable action) throws Exception {
    SwingUtilities.invokeAndWait(action);
  }

  @Test
  void theRecordKeepsItsOrder() throws Exception {
    try (RulesLayerTestHarness env = game(RECORD, 2, "cc", "ca", "ac")) {
      Lizzie.board.goToMoveNumber(0);
      key(KeyEvent.VK_END, 0);
      assertFalse(env.current().isMainTrunk());
      assertEquals(8, Lizzie.board.getHistory().mainTrunkLength());
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      Lizzie.board.goToMoveNumber(0);
      Lizzie.frame.lastMove();
      assertEquals(MAIN, line());
    }
  }

  /** The keys are not blocked in a game with the coach. */
  @ParameterizedTest
  @ValueSource(strings = {"down", "page down", "control down", "end", "fast", "far"})
  void theKeysComeBackToTheGameWithTheCoach(String key) throws Exception {
    try (RulesLayerTestHarness env = coachGame()) {
      Lizzie.board.goToMoveNumber(1);
      switch (key) {
        case "down" -> {
          for (int i = 0; i < 4; i++) key(KeyEvent.VK_DOWN, 0);
        }
        case "page down" -> key(KeyEvent.VK_PAGE_DOWN, 0);
        case "control down" -> key(KeyEvent.VK_DOWN, InputEvent.CTRL_DOWN_MASK);
        case "end" -> key(KeyEvent.VK_END, 0);
        case "fast" ->
            SwingUtilities.invokeAndWait(
                () -> {
                  for (int step : new int[] {1, 1, 1, -1, 1, 1}) Lizzie.board.navigateHistorySteps(step);
                });
        default -> SwingUtilities.invokeAndWait(() -> Lizzie.board.navigateHistorySteps(9));
      }
      assertEquals(GAME, line());
    }
  }

  /** The moves to the next comment are counted along the main line. */
  @ParameterizedTest
  @ValueSource(ints = {2, 1})
  void theNextCommentIsThatOfTheMainLine(int from) throws Exception {
    try (RulesLayerTestHarness env = coachGame()) {
      Lizzie.board.goToMoveNumber(from);
      key(KeyEvent.VK_DOWN, InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK);
      assertEquals("aa bb cc dd ee ae ea", line());
    }
  }

  /** From move 2 of the record, played as the coach and its pupil do. */
  private static RulesLayerTestHarness coachGame() throws Exception {
    RulesLayerTestHarness env = record(RECORD, 2);
    playWithCoach("cc", "ca", "ac");
    assertEquals(GAME, line());
    return env;
  }

  private static void playWithCoach(String... moves) throws Exception {
    HumanSlGameController coach = startCoach();
    Method place =
        HumanSlGameController.class.getDeclaredMethod("placeLocal", int.class, int.class, Stone.class);
    place.setAccessible(true);
    for (String move : moves) {
      Stone color = Lizzie.board.getData().blackToPlay ? Stone.BLACK : Stone.WHITE;
      assertTrue((boolean) place.invoke(coach, move.charAt(0) - 'a', move.charAt(1) - 'a', color));
    }
  }

  /** Black is the pupil, whose turn it is. */
  private static HumanSlGameController startCoach() throws Exception {
    Field bar = LizzieFrame.class.getDeclaredField("humanSlTrainingBar");
    bar.setAccessible(true);
    bar.set(Lizzie.frame, new HumanSlTrainingBar());
    HumanSlGameController coach =
        new HumanSlGameController(
            new HumanSlAnalysisRunner("katago analysis", Path.of("human.bin")) {
              @Override
              public void cancelActiveRequests() {}

              @Override
              public void close() {}
            },
            HumanSlTrainingConfig.builder()
                .playerColor(HumanSlTrainingConfig.PlayerColor.BLACK)
                .fromCurrentPosition(true)
                .build(),
            new HumanSlTrainingSession());
    coach.start();
    assertTrue(Lizzie.frame.hasActiveHumanSlGame());
    return coach;
  }

  private static RulesLayerTestHarness record(String sgf, int from) throws Exception {
    RulesLayerTestHarness env = RulesLayerTestHarness.open();
    env.board().setHistory(SGFParser.parseSgf(sgf, true));
    env.board().goToMoveNumber(from);
    return env;
  }

  private static RulesLayerTestHarness game(String sgf, int from, String... moves) throws Exception {
    RulesLayerTestHarness env = record(sgf, from);
    begin();
    play(moves);
    return env;
  }

  private static void begin() throws Exception {
    Method begin = LizzieFrame.class.getDeclaredMethod("beginGame", boolean.class);
    begin.setAccessible(true);
    begin.invoke(Lizzie.frame, false);
  }

  private static void play(String... moves) {
    for (String move : moves) {
      if (move.equals("pass")) Lizzie.board.pass();
      else Lizzie.board.place(move.charAt(0) - 'a', move.charAt(1) - 'a');
    }
  }

  private static void key(int code, int modifiers) throws Exception {
    KeyEvent event =
        new KeyEvent(
            new JPanel(), KeyEvent.KEY_PRESSED, 0L, modifiers, code, KeyEvent.CHAR_UNDEFINED);
    SwingUtilities.invokeAndWait(() -> new Input().keyPressed(event));
  }

  /** The moves up to the position shown. */
  private static String line() {
    StringBuilder moves = new StringBuilder();
    for (BoardHistoryNode node = Lizzie.board.getHistory().getCurrentHistoryNode();
        node.previous().isPresent();
        node = node.previous().get()) {
      moves.insert(
          0,
          node.getData()
              .lastMove
              .map(at -> " " + (char) ('a' + at[0]) + (char) ('a' + at[1]))
              .orElse(" pass"));
    }
    return moves.toString().trim();
  }
}
