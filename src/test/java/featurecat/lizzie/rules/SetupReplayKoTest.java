package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.AnalysisRequestBuilder;
import featurecat.lizzie.analysis.KataGoRules;
import featurecat.lizzie.analysis.Leelaz;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SetupReplayKoTest {
  // Three independent kos. Recoloring ba lets the sixth capture recreate the setup.
  private static final String SETUP =
      "AB[aa][ca][ab][cb][fb][ec][gc][fd][ia][ka][ib][kb][ja]"
          + "AW[bb][ac][cc][bd][ba][ea][ga][eb][gb][fa][jb][ic][kc][jd]";
  private static final String MOVES = ";B[bc];W[fc];B[jc];W[bb];B[fb];W[jb]";
  private static final String SINGLE_KO =
      "(;SZ[5]RU[Japanese]PL[B]AB[aa][ca][ab][cb][ba]AW[bb][ac][cc][bd];B[bc]";

  @Test
  void reversingAnEditedTurnRestoresReplayOfTheCaptureUnderTerritoryScoring() throws Exception {
    try (var env = RulesLayerTestHarness.open()) {
      Lizzie.config.analysisSpecificRules = KataGoRules.parse("japanese").orElseThrow().toGtpArgument();
      BoardHistoryList history = SGFParser.parseSgf(SINGLE_KO + ")", true);
      BoardHistoryNode capture = history.getStart().next().orElseThrow();
      history.setHead(capture);
      env.board().setHistory(history);
      assertEquals(1, capture.getData().blackCaptures);
      Lizzie.leelaz.canAddPlayer = true;
      env.board().changeNextTurn();
      // The new starting position has no way to communicate the prisoner under these rules.
      assertThrows(IllegalArgumentException.class,
          () -> AnalysisRequestBuilder.buildRequest("changed", capture, 10, false, false, false));

      env.board().changeNextTurn();
      var request = AnalysisRequestBuilder.buildRequest("restored", capture, 10, false, false, false);
      assertEquals(List.of(List.of("B", "B3")), request.getJSONArray("moves").toList());
      history.place(1, 1, Stone.WHITE);
      assertSame(capture, history.getCurrentHistoryNode(), "immediate recapture must remain illegal");
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "B[aa]|(;B[bb])(;PL[B])|1", "B[aa]|(;PL[B])(;B[bb])|0",
      "B[]|(;B[bb])(;PL[B])|1", "B[]|(;PL[B])(;B[bb])|0"
  })
  void branchPlayerSnapshotUsesThePlayedTurn(String action, String branches, int selected)
      throws Exception {
    try (var env = RulesLayerTestHarness.open()) {
      Lizzie.config.analysisSpecificRules = "";
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[5];" + action + branches + ")", true);
      env.board().setHistory(history);
      BoardHistoryNode branch = history.getStart().next().orElseThrow()
          .getVariation(selected).orElseThrow();
      var request = AnalysisRequestBuilder.buildRequest("branch", branch, 10, false, false, false);
      assertEquals(List.of(), request.getJSONArray("moves").toList());
      assertEquals("B", request.getString("initialPlayer"));
      if (action.equals("B[aa]")) {
        assertEquals(List.of(List.of("B", "A5")), request.getJSONArray("initialStones").toList());
      }
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "(;B[bb])(;AW[dd])|1", "(;AW[dd])(;B[bb])|0"
  })
  void setupOnlySiblingInheritsThePlayedTurn(String branches, int selected) throws Exception {
    try (var env = RulesLayerTestHarness.open()) {
      Lizzie.config.analysisSpecificRules = "";
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[5];B[aa]" + branches + ")", true);
      env.board().setHistory(history);
      BoardHistoryNode setup = history.getStart().next().orElseThrow()
          .getVariation(selected).orElseThrow();
      var request = AnalysisRequestBuilder.buildRequest("setup", setup, 10, false, false, false);
      assertEquals("W", request.getString("initialPlayer"));
      assertEquals(List.of(List.of("B", "A5"), List.of("W", "D2")),
          request.getJSONArray("initialStones").toList());
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "(;B[ee])(;PL[W])|1", "(;PL[W])(;B[ee])|0",
      "(;B[])(;DD[true];PL[W]C[note])|1"
  })
  void branchPlayerSnapshotPreservesImmediateKo(String branches, int selected) throws Exception {
    try (var env = RulesLayerTestHarness.open()) {
      Lizzie.config.analysisSpecificRules = "";
      BoardHistoryList history = SGFParser.parseSgf(SINGLE_KO + branches + ")", true);
      BoardHistoryNode branch = history.getStart().next().orElseThrow()
          .getVariation(selected).orElseThrow();
      if (branch.getData().dummy) branch = branch.next().orElseThrow();
      history.setHead(branch);
      env.board().setHistory(history);
      var request = AnalysisRequestBuilder.buildRequest("branch-ko", branch, 10, false, false, false);
      history.place(1, 1, Stone.WHITE);
      assertSame(branch, history.getCurrentHistoryNode(), "immediate recapture must be rejected");
      assertEquals(List.of(List.of("B", "B3")), request.getJSONArray("moves").toList());
    }
  }

  @Test
  void erasingLastSetupPointKeepsCaptureThroughPlayUndoAndSgf() throws Exception {
    try (var env = RulesLayerTestHarness.open()) {
      Board board = env.board();
      BoardHistoryList history = SGFParser.parseSgf(SINGLE_KO + ";AW[ee]C[note]TR[bb])", true);
      history.setHead(history.getStart().getLast());
      board.setHistory(history);
      Lizzie.config.analysisSpecificRules = "";
      board.editMove(new int[] {4, 4}, false, true);
      assertEquals(Stone.EMPTY, env.stoneAt(4, 4));
      assertCaptureStillBinds(board);

      board.cleanedit();
      assertEquals(Stone.WHITE, env.stoneAt(4, 4));
      assertSame(env.current(), env.current().findEngineSnapshotAnchor());
      board.reedit();
      assertCaptureStillBinds(board);

      String saved = SGFParser.saveToString(false);
      BoardHistoryList reopened = SGFParser.parseSgf(saved, true);
      reopened.setHead(reopened.getStart().getLast());
      board.setHistory(reopened);
      assertCaptureStillBinds(board);
    }
  }

  private static void assertCaptureStillBinds(Board board) {
    BoardHistoryList history = board.getHistory();
    BoardHistoryNode selected = history.getCurrentHistoryNode();
    assertEquals("note", selected.getData().comment);
    assertEquals("bb", selected.getData().getProperty("TR"));
    assertEquals(1, selected.getData().blackCaptures);
    assertFalse(selected.getData().blackToPlay);
    board.place(1, 1, Stone.WHITE);
    assertSame(selected, history.getCurrentHistoryNode(), "immediate recapture must be rejected");
    assertSame(history.getStart(), selected.findEngineSnapshotAnchor());
    var request = AnalysisRequestBuilder.buildRequest("ko", selected, 10, false, false, false);
    assertEquals(List.of(List.of("B", "B3")), request.getJSONArray("moves").toList());
    assertEquals("B", request.getString("initialPlayer"));
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      ";PL[W];PL[W]|false", ";DD[true];PL[W]|false", ";DD[true];PL[B]|true",
      ";PL[W]AB[ba]|true", ";PL[W]AE[ee]|true", ";PL[B];PL[W]|true", ";W[];B[]|true"
  })
  void onlyRealSetupOrPassAllowsRecapture(String between, boolean legal) throws Exception {
    try (var env = RulesLayerTestHarness.open()) {
      BoardHistoryList history = SGFParser.parseSgf(SINGLE_KO + between + ")", true);
      history.setHead(history.getStart().getLast());
      env.board().setHistory(history);
      BoardHistoryNode before = env.current();
      history.place(1, 1, Stone.WHITE);
      assertEquals(legal, before != env.current());
      // SGF imports apply the same rule when deciding which recorded moves to admit.
      BoardHistoryList loaded = SGFParser.parseSgf(SINGLE_KO + between + ";W[bb])", true);
      assertEquals(legal,
          RulesLayerTestHarness.sameLastMove(loaded.getStart().getLast().getData(), 1, 1));
    }
  }

  @Test
  void illegalSideVariationRejectsLiveEditAndKeepsExistingUndo() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(13)) {
      Board board = env.board();
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[13]RU[Tromp-Taylor]PL[B]" + SETUP + "(;B[ml])(" + MOVES + "))", true);
      BoardHistoryNode root = history.getStart();
      BoardHistoryNode cycle = root.getVariation(1).orElseThrow();
      while (cycle.next().isPresent()) cycle = cycle.next().orElseThrow();
      assertEquals(6, cycle.getData().moveNumber);
      history.setHead(root.getVariation(0).orElseThrow());
      board.setHistory(history);
      BoardHistoryNode selected = history.getCurrentHistoryNode();
      selected.getData().comment = "previous edit";
      board.saveListForEdit();
      selected.getData().comment = "current";
      board.editMove(new int[] {1, 0}, true, false);

      assertSame(history, board.getHistory());
      assertSame(selected, history.getCurrentHistoryNode());
      assertEquals(Stone.WHITE, root.getData().stones[Board.getIndex(1, 0)]);
      assertEquals("current", selected.getData().comment);
      board.cleanedit();
      assertEquals("previous edit", board.getHistory().getData().comment);
    }
  }

  @ParameterizedTest
  @CsvSource({"'', false", "RU[Japanese], true"})
  void confirmedEngineKoAppliesOnlyWithoutADeclaredRule(String declaration, boolean legal)
      throws Exception {
    try (var env = RulesLayerTestHarness.open(13)) {
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[13]PL[B]" + declaration + SETUP + MOVES + ")", true);
      env.board().setHistory(history);
      SGFParser.adoptCurrentHistoryExternalRules();
      KataGoRules positional = KataGoRules.parse("Tromp-Taylor").orElseThrow();
      Lizzie.setPrimaryEngine(new Leelaz("") {
        @Override
        public KataGoRules currentConfirmedRules() {
          return positional;
        }
      });
      assertEquals(legal, recolor(history) != null);
    }
  }

  @ParameterizedTest
  @CsvSource({
      "Tromp-Taylor, B, false",
      "Tromp-Taylor, W, false",
      "AGA, B, false",
      "AGA, W, false", // The first B restarts history on the setup stones with Black to play.
      "Japanese, B, true"
  })
  void rulesAndSideToPlayDetermineWhetherTheCycleIsLegal(
      String rules, String rootPlayer, boolean legal) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(13)) {
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[13]RU[" + rules + "]PL[" + rootPlayer + "]" + SETUP + MOVES + ")", true);
      assertEquals(legal, recolor(history) != null);
    }
  }

  @ParameterizedTest
  @CsvSource({
      "POSITIONAL, false, false",
      "SITUATIONAL, false, false",
      "SPIGHT,     false, true",
      "SITUATIONAL, true, true"
  })
  void onlySpightAndTakingTheButtonLiftSuperkoAtAPass(
      String ko, boolean button, boolean legal) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(13)) {
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[13]PL[B]" + SETUP + MOVES.replace(";W[fc]", ";W[];B[];W[fc]") + ")", true);
      history.publishManualRules(KataGoRules.parse("aga").orElseThrow()
          .overlayEditor("AREA", ko, false, "NONE", "N-1", button, true));
      assertEquals(legal, recolor(history) != null);
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "simple|''", "New Zealand|''", "Tromp-Taylor|''", "Tromp-Taylor|;DD[true];PL[W]"
  })
  void outOfTurnMoveCanSelfCaptureAndReturnToAnOlderPosition(String rule, String between)
      throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      if (rule.equals("simple")) {
        rule = KataGoRules.parse("new-zealand").orElseThrow()
            .overlayEditor("AREA", "SIMPLE", true, "NONE", "0", false, true).toGtpArgument();
      }
      String sgf = "(;SZ[5]RU[" + rule + "]PL[B]AB[ca]AW[ab][bb];B[aa]" + between + ";B[ba])";
      BoardHistoryList history = SGFParser.parseSgf(sgf, true);
      BoardHistoryList edited = history.editSetupStone(history.getStart(), 2, 0, Stone.WHITE, null);
      assertNotNull(edited);
      BoardData played = edited.getStart().getLast().getData();
      assertEquals(2, played.whiteCaptures);
      assertEquals(edited.getStart().getData().zobrist, played.zobrist);
      BoardData direct = SGFParser.parseSgf(sgf.replace("AB[ca]AW", "AW[ca]"), true)
          .getStart().getLast().getData();
      assertEquals(played.whiteCaptures, direct.whiteCaptures);
      assertArrayEquals(played.stones, direct.stones);
      env.board().setHistory(edited);
      BoardHistoryList reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      assertEquals(played.moveNumber, reopened.getStart().getLast().getData().moveNumber);
      assertArrayEquals(played.stones, reopened.getStart().getLast().getData().stones);
    }
  }

  @Test
  void outOfTurnPassClearsOnlyItsOwnVariationHistory() throws Exception {
    try (var ignored = RulesLayerTestHarness.open(13)) {
      // The first variation seeds its history at the root. The second resets after B[bc],
      // so it may later return to the root stones.
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[13]RU[Tromp-Taylor]PL[B]"
          + SETUP + "(;W[])(" + MOVES.replace(";W[fc]", ";B[];W[fc]") + "))", true);
      assertNotNull(recolor(history));
    }
  }

  @Test
  void setupRestartsKoHistoryInsideAVariation() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(13)) {
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[13]RU[Tromp-Taylor]PL[B]"
          + SETUP + MOVES.replace(";W[bb]", ";AB[aa];W[bb]") + ")", true);
      assertNotNull(recolor(history));
    }
  }

  @ParameterizedTest
  @CsvSource({"W,false", "B,true"})
  void aPlayerOnlySnapshotInterruptsTheCycleOnlyWhenItChangesTheTurn(String next, boolean legal)
      throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(13)) {
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[13]RU[Tromp-Taylor]PL[B]"
          + SETUP + MOVES.replace(";W[fc]", ";PL[" + next + "];W[fc]") + ")", true);
      assertEquals(legal, recolor(history) != null);
    }
  }

  @Test
  void erasingTheOnlyMidgameSetupPointRestoresEarlierKoHistory() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(13)) {
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[13]RU[Tromp-Taylor]PL[B]"
          + closedCycleSetup() + MOVES.replace(";B[jc]", ";AW[mm];B[jc]") + ")", true);
      history.setHead(history.getStart().getLast());
      BoardHistoryNode owner = history.setupStoneOwner(12, 12);
      assertNotNull(owner);
      assertNull(history.editSetupStone(owner, 12, 12, Stone.EMPTY, null));
      assertEquals(Stone.WHITE, owner.getData().stones[Board.getIndex(12, 12)]);
    }
  }

  @Test
  void legacySetupOnTheRecaptureCannotHideItsIllegalPlayedPosition() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(13)) {
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[13]RU[Tromp-Taylor]PL[B]" + SETUP + MOVES + ")", true);
      history.setHead(history.getStart().getLast());
      history.addExtraStone(12, 12, Stone.BLACK);
      assertNull(recolor(history));
      assertEquals(Stone.BLACK, history.getData().stones[Board.getIndex(12, 12)]);
    }
  }

  @Test
  void unrelatedEditPreservesAlreadyRecordedCycle() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(13)) {
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[13]RU[Tromp-Taylor]PL[B]"
          + closedCycleSetup() + "[mm]" + MOVES + ")", true);
      BoardHistoryNode root = history.getStart();
      assertEquals(root.getData().zobrist, root.getLast().getData().zobrist);
      assertNotNull(history.editSetupStone(root, 12, 12, Stone.BLACK, null));
    }
  }

  private static String closedCycleSetup() {
    return SETUP.replace("AW[bb]", "[ba]AW[bb]").replace("[bd][ba]", "[bd]");
  }

  private static BoardHistoryList recolor(BoardHistoryList history) {
    return history.editSetupStone(history.getStart(), 1, 0, Stone.BLACK, null);
  }
}
