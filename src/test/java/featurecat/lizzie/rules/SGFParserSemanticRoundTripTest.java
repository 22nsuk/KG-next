package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * SGFParser model-semantic tests and parse → write → parse round-trip. Complements existing
 * root-setup / node-kind SGF coverage; asserts board/history meaning rather than SGF bytes.
 */
class SGFParserSemanticRoundTripTest {
  private static final int SIZE = 5;
  @TempDir Path tempDirectory;

  @ParameterizedTest
  @ValueSource(strings = {"AP[Other];B[aa]PL[B]", "AP[KG-next];B[aa]PL[B]AW[bb]"})
  void mixedSetupKeepsItsOwnPosition(String nodes) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String record = "(;SZ[5]" + nodes + "C[setup];B[cc])";
      assertTrue(SGFParser.loadFromStringforedit(record));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(record, true))) {
        var move = history.getStart().next().orElseThrow();
        assertNull(move.getData().getProperty("PL"));
        var setup = move.next().orElseThrow();
        assertTrue(setup.getData().isSnapshotNode());
        assertEquals("B", setup.getData().getProperty("PL"));
        assertEquals("setup", setup.getData().comment);
      }
    }
  }

  @Test
  void editedPlaceholderKeepsItsTurnAndContinuationOnReopen() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      var board = fixture.board();
      board.place(0, 0, Stone.BLACK);
      board.getHistory().pass(Stone.WHITE, true, true);
      Lizzie.leelaz.canAddPlayer = true;
      board.changeNextTurn();
      var placeholder = board.getData();
      board.place(1, 1, placeholder.blackToPlay ? Stone.BLACK : Stone.WHITE);
      String record = SGFParser.saveToString(false);
      assertTrue(SGFParser.loadFromStringforedit(record));
      for (var history : List.of(board.getHistory(), SGFParser.parseSgf(record, true))) {
        var restored = history.getStart().next().orElseThrow().getVariation(0).orElseThrow();
        assertTrue(restored.getData().dummy);
        assertEquals(placeholder.getProperty("PL"), restored.getData().getProperty("PL"));
        assertEquals(placeholder.blackToPlay, restored.getData().blackToPlay);
        assertArrayEquals(new int[] {1, 1}, restored.next().orElseThrow().getData().lastMove.orElseThrow());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void replaySelectsTheSameSiblingAfterSavingAnEditedTurn(boolean pass) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Board board = fixture.board();
      Lizzie.leelaz.canAddPlayer = true;
      if (pass) board.pass(Stone.BLACK);
      else board.place(0, 0, Stone.BLACK);
      board.changeNextTurn();
      board.getData().comment = "edited";
      board.place(1, 1, Stone.BLACK);
      board.moveToAnyPosition(board.getHistory().getStart());
      if (pass) board.pass(Stone.BLACK);
      else board.place(0, 0, Stone.BLACK);
      board.place(2, 2, Stone.WHITE);

      String saved = SGFParser.saveToString(false);
      var detached = SGFParser.parseSgf(saved, true);
      assertTrue(SGFParser.loadFromStringforedit(saved));
      for (var history : List.of(detached, board.getHistory())) {
        var root = history.getStart();
        assertEquals(2, root.numberOfChildren());
        history.toStart();
        if (pass) history.pass(Stone.BLACK);
        else history.place(0, 0, Stone.BLACK);
        assertSame(root.getVariation(1).orElseThrow(), history.getCurrentHistoryNode());
        assertArrayEquals(new int[] {2, 2}, history.getCurrentHistoryNode().next().orElseThrow()
            .getData().lastMove.orElseThrow());
        var edited = root.getVariation(0).orElseThrow();
        assertTrue(edited.requiresEngineSnapshot());
        assertTrue(edited.getData().blackToPlay);
        assertEquals("edited", edited.getData().comment);
        assertArrayEquals(new int[] {1, 1}, edited.next().orElseThrow().getData().lastMove.orElseThrow());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void observedRootKeepsCountsMarkerAndNumberedStonesAcrossSetupEdit(boolean deleteMarker)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Board board = fixture.board();
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]AB[aa][bb]AW[ee]PL[W]LB[ee:note])"));
      BoardData observed = board.getData();
      observed.moveNumber = 42;
      observed.blackCaptures = 4;
      observed.whiteCaptures = 3;
      observed.lastMove = Optional.of(new int[] {1, 1});
      observed.lastMoveColor = Stone.BLACK;
      int aa = Board.getIndex(0, 0), bb = Board.getIndex(1, 1), ee = Board.getIndex(4, 4);
      observed.moveNumberList[aa] = 12;
      observed.moveNumberList[bb] = 42;
      observed.moveNumberList[ee] = 20;
      // Reopen the unedited record first to catch a stale serialized payload after a later edit.
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      board.editMove(deleteMarker ? new int[] {1, 1} : new int[] {0, 0}, false, true);
      board.place(2, 2, Stone.WHITE);
      board.pass(Stone.BLACK);
      board.moveToAnyPosition(board.getHistory().getStart());
      board.getHistory().pass(Stone.WHITE, true);

      for (int round = 0; round < 2; round++) {
        String saved = SGFParser.saveToString(false);
        BoardHistoryList detached = SGFParser.parseSgf(saved, true);
        assertTrue(SGFParser.loadFromStringforedit(saved));
        for (var history : List.of(detached, board.getHistory())) {
          BoardHistoryNode root = history.getStart();
          BoardData data = root.getData();
          assertTrue(data.isSnapshotNode());
          assertFalse(data.blackToPlay);
          assertEquals(42, data.moveNumber);
          assertEquals(4, data.blackCaptures);
          assertEquals(3, data.whiteCaptures);
          assertEquals("ee:note", data.getProperty("LB"));
          assertEquals(deleteMarker ? 12 : 0, data.moveNumberList[aa]);
          assertEquals(deleteMarker ? 0 : 42, data.moveNumberList[bb]);
          assertEquals(20, data.moveNumberList[ee]);
          if (deleteMarker) {
            assertTrue(data.lastMove.isEmpty());
            assertEquals(Stone.EMPTY, data.lastMoveColor);
          } else {
            assertArrayEquals(new int[] {1, 1}, data.lastMove.orElseThrow());
            assertEquals(Stone.BLACK, data.lastMoveColor);
          }
          assertEquals(2, root.numberOfChildren());
          BoardHistoryNode move = root.getVariation(0).orElseThrow();
          assertEquals(43, move.getData().moveNumber);
          assertEquals(43, move.getData().moveNumberList[Board.getIndex(2, 2)]);
          assertEquals(20, move.getData().moveNumberList[ee]);
          assertEquals(44, move.next().orElseThrow().getData().moveNumber);
          BoardData pass = root.getVariation(1).orElseThrow().getData();
          assertTrue(pass.isPassNode());
          assertEquals(43, pass.moveNumber);
          assertEquals(4, pass.blackCaptures);
          assertEquals(3, pass.whiteCaptures);
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "true, true"})
  void foreignRootPositionValuesSurviveRepeatedSaves(boolean edit, boolean observed) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String lookalike = "KG-next/1 42 3 2 Bbb Bbb:42";
      List<String> original = edit
          ? List.of("first", lookalike, "KG-next/1 plain", lookalike, "last")
          : List.of(lookalike);
      String sgf = "(;SZ[5]AP[Other]AB[bb][ee]KGRP[" + String.join("][", original)
          + "]" + (observed ? ")" : ";W[cc]KGRP[" + lookalike + "])");
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      Board board = fixture.board();
      if (edit) board.editMove(new int[] {4, 4}, false, true);
      if (observed) {
        BoardData root = board.getHistory().getStart().getData();
        root.moveNumber = 10;
        root.blackCaptures = 1;
        root.moveNumberList[Board.getIndex(1, 1)] = 8;
        board.place(2, 2, Stone.WHITE);
        board.getData().addProperty("KGRP", lookalike);
      }
      for (int round = 0; round < 2; round++) {
        String saved = SGFParser.saveToString(false);
        assertTrue(SGFParser.loadFromStringforedit(saved));
        for (var history : List.of(board.getHistory(), SGFParser.parseSgf(saved, true))) {
          BoardData root = history.getStart().getData();
          assertEquals(original, root.getPropertyValues("KGRP"));
          assertEquals(observed ? 10 : 0, root.moveNumber);
          assertEquals(observed ? 1 : 0, root.blackCaptures);
          assertEquals(observed ? 8 : 0, root.moveNumberList[Board.getIndex(1, 1)]);
          assertTrue(root.lastMove.isEmpty());
          assertEquals(edit ? Stone.EMPTY : Stone.BLACK, root.stones[Board.getIndex(4, 4)]);
          BoardData move = history.getEnd().getData();
          assertEquals(observed ? 11 : 1, move.moveNumber);
          assertEquals(List.of(lookalike), move.getPropertyValues("KGRP"));
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false, KG-next", "true, KG-next", "false, Other", "true, Other"})
  void mixedRootKeepsOpaquePositionValues(boolean detached, String producer) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String payload = "KG-next/1 42 4 3 Baa Baa:42";
      boolean owned = producer.equals("KG-next");
      List<String> opaque = owned ? List.of("left", "right") : List.of("left", payload, "right");
      String game = "(;AP[" + producer + "]SZ[5]AB[aa]KGRP[left][" + payload
          + "]W[bb]KGRP[right];B[cc]KGRP[child])";
      for (int round = 0; round < 2; round++) {
        var root = openForRoundTrip(fixture.board(), game, detached).getStart();
        assertEquals(opaque, root.getData().getPropertyValues("KGRP"));
        assertEquals(owned ? 42 : 0, root.getData().moveNumber);
        var move = root.next().orElseThrow();
        assertEquals(owned ? 43 : 1, move.getData().moveNumber);
        assertEquals(owned ? 4 : 0, move.getData().blackCaptures);
        assertEquals(owned ? 3 : 0, move.getData().whiteCaptures);
        assertTrue(move.getData().getPropertyValues("KGRP").isEmpty());
        assertEquals(List.of("child"), move.next().orElseThrow().getData().getPropertyValues("KGRP"));
        if (round == 0) game = SGFParser.saveToString(false);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "AP[other]KGRP[KG-next/1 42 3 2 Bbb Bbb:42]",
      "AP[KG-next]KGRP[KG-next/1 2147483647 3 2 Bbb Bbb:42]",
      "AP[KG-next]KGRP[KG-next/1 42 2147483648 2 Bbb Bbb:42]",
      "AP[KG-next]KGRP[KG-next/1 42 3 2 Bbb Bbb:42 Waa:1]",
      "AP[KG-next]KGRP[KG-next/1 42 3 2 Bbb Bbb:42 Bbb:2]"
  })
  void foreignOrDamagedRootPayloadCannotPartiallyOverrideStandardSetup(String extension)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;SZ[5]" + extension + "AB[bb]PL[W];W[cc])";
      for (int round = 0; round < 2; round++) {
        BoardHistoryList detached = SGFParser.parseSgf(sgf, true);
        assertTrue(SGFParser.loadFromStringforedit(sgf));
        for (var history : List.of(detached, fixture.board().getHistory())) {
          BoardData root = history.getStart().getData();
          assertEquals(0, root.moveNumber);
          assertEquals(0, root.blackCaptures);
          assertEquals(0, root.whiteCaptures);
          assertTrue(root.lastMove.isEmpty());
          assertEquals(Stone.BLACK, root.stones[Board.getIndex(1, 1)]);
          assertEquals(0, root.moveNumberList[Board.getIndex(1, 1)]);
          assertFalse(root.blackToPlay);
          assertEquals(1, history.getEnd().getData().moveNumber);
        }
        sgf = SGFParser.saveToString(false);
      }
    }
  }

  @Test
  void editUndoRedoAtRootPreservesAnalyzedMoveMetadataImmediately() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]C[original]LZ[KataGo 45 123 2.5 1.25 0\n"
              + "move A5 visits 123 winrate 5500 pv A5 B4]"
              + ";B[aa]LZ[KataGo 40 100 1.5 1.25 0\n"
              + "move B4 visits 100 winrate 6000 pv B4 C3]"
              + ";W[bb]LZ[KataGo 35 80 0.5 1.25 0\n"
              + "move C3 visits 80 winrate 6500 pv C3 D2])"));
      Board board = Lizzie.board;
      assertImportedMoveMetadata(board);
      board.saveListForEdit();
      board.getData().comment = "edited";
      board.cleanedit();
      assertEquals("original", board.getData().comment);
      assertImportedMoveMetadata(board);
      board.reedit();
      assertEquals("edited", board.getData().comment);
      assertImportedMoveMetadata(board);
    }
  }

  private static void assertImportedMoveMetadata(Board board) {
    var root = board.getHistory().getStart();
    assertSame(root, board.getHistory().getCurrentHistoryNode());
    var first = root.next().orElseThrow();
    assertTrue(root.nodeInfo.analyzed);
    assertTrue(root.nodeInfoMain.analyzed);
    assertEquals(100, root.nodeInfo.playouts);
    assertEquals(123, root.nodeInfo.previousPlayouts);
    assertTrue(first.nodeInfo.analyzed);
    assertTrue(first.nodeInfoMain.analyzed);
    assertEquals(80, first.nodeInfo.playouts);
    assertEquals(100, first.nodeInfo.previousPlayouts);
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "(;SZ[5]AB[aa]AW[ee](;W[cc];B[])(;B[bb];W[]))",
      "(;SZ[5]PL[W];AB[aa]AW[ee](;W[cc];B[])(;B[bb];W[]))"
  })
  void branchEditsAndDirectTurnChangePersistCurrentInitialState(String sgf) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      Board board = Lizzie.board;
      BoardHistoryNode initial = board.getHistory().getStart();
      if (initial.next().orElseThrow().getData().isSnapshotNode()) {
        initial = initial.next().orElseThrow();
      }
      assertFalse(initial.getData().blackToPlay);
      board.moveToAnyPosition(initial.getVariation(1).orElseThrow());
      assertFalse(initial.getData().blackToPlay, "browsing does not infer from the side branch");
      board.moveBranchUp();
      assertFalse(initial.getData().blackToPlay, "promotion does not reinterpret the initial state");
      assertTreeSemanticsEqual(board.getHistory(),
          SGFParser.parseSgf(SGFParser.saveToString(false), true));
      board.deleteMoveNoHint();
      assertFalse(initial.getData().blackToPlay, "deleting the first action preserves the turn");
      board.moveToAnyPosition(initial);
      Lizzie.leelaz.canAddPlayer = true;
      int children = initial.numberOfChildren();
      board.changeNextTurn();
      assertTrue(initial.getData().blackToPlay);
      assertEquals(children, initial.numberOfChildren());
      assertEquals(0, initial.getData().moveNumber);
      BoardHistoryList expected = board.getHistory();
      for (int round = 0; round < 2; round++) {
        BoardHistoryList reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
        assertTreeSemanticsEqual(expected, reopened);
        board.setHistory(reopened);
        expected = reopened;
      }
    }
  }

  @Test
  void deletingWhiteFirstActionReplaysBlackPassWithoutChangingInitialTurn() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5];AB[aa]AW[ee];W[cc];B[])"));
      Board board = Lizzie.board;
      board.nextMove(false);
      board.nextMove(false);
      board.nextMove(false);
      board.editMove(new int[] {2, 2}, false, true);
      BoardHistoryNode setup = board.getHistory().getStart().next().orElseThrow();
      assertTrue(setup.getData().isSnapshotNode());
      assertFalse(setup.getData().blackToPlay);
      assertEquals(0, setup.getData().moveNumber);
      BoardData pass = setup.next().orElseThrow().getData();
      assertTrue(pass.isPassNode());
      assertEquals(Stone.BLACK, pass.lastMoveColor);
      assertEquals(1, pass.moveNumber);
      assertEquals(Stone.EMPTY, pass.stones[Board.getIndex(2, 2)]);
      for (int round = 0; round < 2; round++) {
        BoardHistoryList expected = board.getHistory();
        BoardHistoryList reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
        assertTreeSemanticsEqual(expected, reopened);
        board.setHistory(reopened);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void singleStartingStoneEditPreservesPositionUndoAndSavedSgf(
      boolean convertedPosition, boolean recolor) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String metadata =
          "SZ[5]KM[6.5]RU[Japanese]PB[Black player]PW[White player]RE[W+R]"
              + "C[starting position]XX[keep me]";
      String setup =
          "AB[aa]" + (convertedPosition ? "" : "[ad]") + "[cc][ee]AW[bc][cb][cd][dc]";
      assertTrue(SGFParser.loadFromStringforedit(
          "(;" + metadata + (convertedPosition ? "PL[B]" : "PL[W]") + setup
              + (convertedPosition ? ";B[ad]" : "") + ")"));
      Board board = Lizzie.board;
      if (convertedPosition) {
        board.nextMove(false);
        assertTrue(board.convertCurrentPositionToStartingPosition());
      }
      assertFalse(board.isSetupMode(), "ordinary context-menu editing remains available");
      BoardHistoryList before = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      BoardHistoryList expected = SGFParser.parseSgf(
          "(;" + metadata + "PL[W]AB[ad][cc][ee]AW[bc][cb][cd][dc]"
              + (recolor ? "[aa]" : "") + ")", true);

      board.editMove(new int[] {0, 0}, recolor, !recolor);

      assertTreeSemanticsEqual(expected, board.getHistory());
      assertEquals(expected.getData().zobrist, board.getData().zobrist);
      assertEquals(Stone.BLACK, board.getData().stones[Board.getIndex(2, 2)],
          "a setup stone with no liberties must not be captured while reconstructing the position");
      assertStartingPositionMetadata(board);
      board.cleanedit();
      assertTreeSemanticsEqual(before, board.getHistory());
      assertStartingPositionMetadata(board);
      board.reedit();
      assertTreeSemanticsEqual(expected, board.getHistory());
      assertStartingPositionMetadata(board);

      Path saved = tempDirectory.resolve("starting-position.sgf");
      SGFParser.save(board, saved.toString());
      assertTrue(SGFParser.load(saved.toString(), false, false));
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertTreeSemanticsEqual(expected, board.getHistory());
      assertStartingPositionMetadata(board);
    }
  }

  @ParameterizedTest
  @CsvSource({
      "AW[cc],AB[cc],false,BLACK",
      "AB[cc],AW[aa][cc],true,WHITE",
      "AB[cc],AB[aa][cc],true,BLACK"
  })
  void startingEditPreservesDeclaredSetupColorThroughSave(
      String root, String setup, boolean recolor, Stone expected) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]" + root + ";B[ee];" + setup + ")"));
      Board board = Lizzie.board;
      int cc = Board.getIndex(2, 2);
      board.editMove(new int[] {2, 2}, recolor, !recolor);
      Stone editedRoot = recolor ? Stone.WHITE : Stone.EMPTY;
      assertEquals(editedRoot, board.getHistory().getStart().getData().stones[cc]);
      assertEquals(expected, board.getHistory().getEnd().getData().stones[cc]);
      BoardHistoryList reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      assertEquals(editedRoot, reopened.getStart().getData().stones[cc]);
      assertArrayEquals(
          board.getHistory().getEnd().getData().stones, reopened.getEnd().getData().stones);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void editsSetupOnItsOwnVariationAndRetainsRootAndSiblings(boolean recolor) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;SZ[5]C[game](;AB[aa][cc]AW[ee]C[setup];W[bd])(;AB[aa];W[bc]))";
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      Board board = fixture.board();
      BoardHistoryNode root = board.getHistory().getStart();
      root.getVariation(1).orElseThrow().getData().setPlayouts(100);
      board.moveToAnyPosition(root.getVariation(0).orElseThrow().next().orElseThrow());

      board.editMove(new int[] {0, 0}, recolor, !recolor);

      String setup = recolor ? "AB[cc]AW[aa][ee]" : "AB[cc]AW[ee]";
      BoardHistoryList expected = SGFParser.parseSgf(sgf.replace("AB[aa][cc]AW[ee]", setup), true);
      assertTreeSemanticsEqual(expected, board.getHistory());
      assertEquals(100, board.getHistory().getStart().getVariation(1).orElseThrow()
          .getData().getPlayouts());
      assertArrayEquals(new int[] {1, 3}, board.getData().lastMove.orElseThrow());
      assertTreeSemanticsEqual(expected, SGFParser.parseSgf(SGFParser.saveToString(false), true));
      board.cleanedit();
      assertTreeSemanticsEqual(SGFParser.parseSgf(sgf, true), board.getHistory());
      board.reedit();
      assertTreeSemanticsEqual(expected, board.getHistory());
    }
  }

  @Test
  void editingALaterSetupDeclarationAtAMoveCoordinateKeepsOriginalMove() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5];B[cc];AB[cc]C[diagram])"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      board.editMove(new int[] {2, 2}, true, false);
      int cc = Board.getIndex(2, 2);
      assertEquals(Stone.WHITE, board.getData().stones[cc]);
      assertEquals(0, board.getData().moveNumberList[cc]);
      BoardData move = board.getHistory().getEnd().previous().orElseThrow().getData();
      assertEquals(Stone.BLACK, move.stones[cc]);
      assertEquals(1, move.moveNumberList[cc]);
      assertEquals("diagram", board.getData().comment);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"HA[2]PL[W]AB[aa][cc]AW[ee]", "HA[2];PL[W]AB[aa][cc]AW[ee]"})
  void editedHandicapIsRecognizedBeforeAndAfterSave(String setup) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]" + setup + ";W[bd])"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      board.editMove(new int[] {4, 4}, false, true);
      for (BoardHistoryList history : List.of(board.getHistory(),
          SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        BoardHistoryNode handicap = history.getEnd().previous().orElseThrow();
        assertTrue(InitialHandicapSetup.isInitialHandicap(handicap, 2, SIZE, SIZE));
        assertEquals(Stone.EMPTY, handicap.getData().stones[Board.getIndex(4, 4)]);
      }
    }
  }

  @Test
  void repeatedStartingEditsKeepDescendantSetupAcrossReopen() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]AB[aa][cc];B[ee];AB[cc])"));
      Board board = Lizzie.board;
      board.editMove(new int[] {0, 0}, false, true);
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      board.editMove(new int[] {2, 2}, false, true);
      int cc = Board.getIndex(2, 2);
      assertEquals(Stone.EMPTY, board.getHistory().getStart().getData().stones[cc]);
      assertEquals(Stone.BLACK, board.getHistory().getEnd().getData().stones[cc]);
    }
  }

  @Test
  void startingEditSavesOnlyAuthoredCommentFromAnalyzedNode() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]AB[aa];B[ee]C[author note])"));
      Board board = Lizzie.board;
      board.getHistory().getEnd().getData().setGeneratedComment(() -> "old analysis + author note");
      board.editMove(new int[] {0, 0}, false, true);
      BoardHistoryList reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      assertEquals("author note", reopened.getEnd().getData().comment);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void startingStoneEditRetainsLegalContinuationsAndSelectedVariation(boolean recolor)
      throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String continuations =
          "(;W[cc]C[main]TR[cc];C[note]XX[transparent];B[]C[pass])"
              + "(;W[dd]C[side]LB[dd:S];AB[cd]AW[bd]AE[ee]PL[B]C[setup];B[ed]C[tail])";
      String prefix = "(;SZ[5]PL[W]KM[6.5]C[starting position]XX[keep me]";
      assertTrue(SGFParser.loadFromStringforedit(
          prefix + "AB[aa][ee]AW[bb]" + continuations + ")"));
      Board board = Lizzie.board;
      board.moveToAnyPosition(board.getHistory().getStart().getVariation(1).orElseThrow()
          .next().orElseThrow().next().orElseThrow());
      BoardHistoryList before = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      BoardHistoryList expected = SGFParser.parseSgf(
          prefix + "AB[ee]AW[bb]" + (recolor ? "[aa]" : "")
              + continuations + ")", true);

      board.editMove(new int[] {0, 0}, recolor, !recolor);

      assertTreeSemanticsEqual(expected, board.getHistory());
      assertSame(board.getHistory().getStart().getVariation(1).orElseThrow()
          .next().orElseThrow().next().orElseThrow(), board.getHistory().getCurrentHistoryNode());
      assertEquals("cc", board.getHistory().getStart().getVariation(0).orElseThrow()
          .getData().getProperty("TR"));
      assertEquals("dd:S", board.getHistory().getStart().getVariation(1).orElseThrow()
          .getData().getProperty("LB"));
      assertEquals("B", board.getHistory().getStart().getVariation(1).orElseThrow()
          .next().orElseThrow().getData().getProperty("PL"));
      board.cleanedit();
      assertTreeSemanticsEqual(before, board.getHistory());
      assertSame(board.getHistory().getStart().getVariation(1).orElseThrow()
          .next().orElseThrow().next().orElseThrow(), board.getHistory().getCurrentHistoryNode());
      board.reedit();
      assertTreeSemanticsEqual(expected, board.getHistory());
      assertSame(board.getHistory().getStart().getVariation(1).orElseThrow()
          .next().orElseThrow().next().orElseThrow(), board.getHistory().getCurrentHistoryNode());
      assertTreeSemanticsEqual(expected, SGFParser.parseSgf(SGFParser.saveToString(false), true));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void startingStoneEditRecalculatesCapturesInFollowingMoves(boolean recolor) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]PL[B]AB[ba]AW[aa];B[ab];W[ee])"));
      Board board = Lizzie.board;
      board.nextMove(false);
      board.nextMove(false);
      assertEquals(Stone.EMPTY, board.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(1, board.getData().blackCaptures);
      BoardHistoryList expected = SGFParser.parseSgf(
          "(;SZ[5]PL[B]AW[aa]" + (recolor ? "[ba]" : "") + ";B[ab];W[ee])", true);

      board.editMove(new int[] {1, 0}, recolor, !recolor);

      assertTreeSemanticsEqual(expected, board.getHistory());
      assertEquals(Stone.WHITE, board.getData().stones[Board.getIndex(0, 0)],
          "the old capture no longer occurs after the surrounding setup stone changes");
      assertEquals(0, board.getData().blackCaptures);
      assertEquals(2, board.getData().moveNumber);
      assertTreeSemanticsEqual(expected, SGFParser.parseSgf(SGFParser.saveToString(false), true));
    }
  }

  @Test
  void analysisSurvivesOnlyOnTheVariationWithTheSameIndependentSetup() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String analysis = "LZ[KataGo 45 4000]LZ2[Second 55 2000]";
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]AB[aa];B[ee]" + analysis
          + "(;AB[aa][bc]C[anchor]" + analysis + ";W[dd]" + analysis + ")"
          + "(;AB[bc]" + analysis + ";W[dd]" + analysis + "))"));
      Board board = fixture.board();
      BoardData anchor = board.getHistory().getStart().next().orElseThrow()
          .getVariation(0).orElseThrow().getData();
      assertEquals(4000, anchor.getPlayouts());
      anchor.setGeneratedComment(() -> "difference from old parent");
      board.editMove(new int[] {0, 0}, false, true);
      for (BoardHistoryList history : List.of(board.getHistory(),
          SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        BoardHistoryNode root = history.getStart();
        assertEquals(Stone.EMPTY, root.getData().stones[Board.getIndex(0, 0)]);
        BoardHistoryNode split = root.next().orElseThrow();
        assertEquals(0, split.getData().getPlayouts());
        for (int variation = 0; variation < 2; variation++) {
          BoardHistoryNode setup = split.getVariation(variation).orElseThrow();
          if (variation == 0) assertEquals("anchor", setup.getData().authoredComment());
          for (var node : List.of(setup, setup.next().orElseThrow())) {
            assertEquals(variation == 0 ? 4000 : 0, node.getData().getPlayouts());
            assertEquals(variation == 0 ? 2000 : 0, node.getData().getPlayouts2());
          }
        }
      }
    }
  }

  @Test
  void matchingSetupStonesWithDifferentPrisonersStillInvalidateAnalysis() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AB[ba]AW[aa];B[ab];AE[aa][ba]AB[cc];W[dd]LZ[KataGo 45 4000])"));
      Board board = fixture.board();
      BoardData before = board.getHistory().getEnd().getData();
      assertEquals(4000, before.getPlayouts());
      assertEquals(1, before.blackCaptures);
      board.editMove(new int[] {1, 0}, false, true);
      BoardData after = board.getHistory().getEnd().getData();
      assertArrayEquals(before.stones, after.stones);
      assertEquals(0, after.blackCaptures);
      assertEquals(0, after.getPlayouts());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ordinarySaveReopensWithThePlayedCaptureModeAfterThePreferenceChanges(boolean noCapture)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.noCapture = noCapture;
      String game = "(;SZ[5]PL[B]AB[ba][cb][bc]AW[bb];B[ab];W[ee];B["
          + (noCapture ? "cc" : "bb") + "];W[dd]C[final note])";
      assertTrue(SGFParser.loadFromStringforedit(game));
      Board board = fixture.board();
      BoardHistoryList original = board.getHistory();
      assertEquals(4, original.getEnd().getData().moveNumber);
      assertEquals(noCapture ? 0 : 1, original.getEnd().getData().blackCaptures);
      String saved = SGFParser.captureSave(board, false);

      Lizzie.config.noCapture = !noCapture;
      assertTrue(SGFParser.loadFromStringforedit(saved));
      for (var reopened : List.of(board.getHistory(), SGFParser.parseSgf(saved, true))) {
        assertEquals("final note", reopened.getEnd().getData().comment);
        assertTreeSemanticsEqual(original, reopened);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ordinarySavePreservesMixedCaptureModesAndTheContinuation(boolean branch) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Board board = fixture.board();
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AP[Other]KGCM[1]AB[ba][cb][bc]AW[bb];B[ab]KGNC[1]"
              + (branch ? ";W[cc]" : "") + ")"));
      var capture = board.getHistory().getStart().next().orElseThrow();
      assertEquals(1, capture.getData().blackCaptures);
      board.moveToAnyPosition(capture);
      Lizzie.config.noCapture = true;
      board.place(4, 4, Stone.WHITE, branch);
      board.place(1, 1, Stone.BLACK);
      board.place(3, 3, Stone.WHITE);
      board.getData().comment = "continuation";
      assertEquals(4, board.getData().moveNumber);

      BoardHistoryList original = board.getHistory();
      String saved = SGFParser.captureSave(board, false);
      for (boolean preference : List.of(true, false)) {
        Lizzie.config.noCapture = preference;
        assertTrue(SGFParser.loadFromStringforedit(saved));
        for (var reopened : List.of(board.getHistory(), SGFParser.parseSgf(saved, true))) {
          assertTreeSemanticsEqual(original, reopened);
          var root = reopened.getStart();
          assertEquals(List.of("1"), root.getData().getPropertyValues("KGCM"));
          var first = root.next().orElseThrow();
          assertEquals(List.of("1"), first.getData().getPropertyValues("KGNC"));
          var last = first.getVariation(branch ? 1 : 0).orElseThrow()
              .next().orElseThrow().next().orElseThrow().getData();
          assertEquals("continuation", last.comment);
        }
        saved = SGFParser.saveToString(false);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void branchExportRecordsOnlyTheCaptureModesOnTheSelectedLine(boolean mixed)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Board board = fixture.board();
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AB[ba]AW[aa]C[private root];B[ab]C[private move]LZ[KataGo 50 100];W[cc])"));
      var capture = board.getHistory().getStart().next().orElseThrow();
      board.moveToAnyPosition(capture);
      Lizzie.config.noCapture = true;
      board.place(4, 4, Stone.WHITE, true);
      if (!mixed) board.moveToAnyPosition(capture.getVariation(0).orElseThrow());
      var selected = board.getHistory().getCurrentHistoryNode();
      Lizzie.config.noCapture = false;
      for (String mode : List.of("standard", "raw", "legacy raw")) {
        var export = new java.util.concurrent.FutureTask<>(() -> mode.equals("legacy raw")
            ? SGFParser.saveMainTrunkRawToString()
            : SGFParser.saveSnapshot(board, mode.equals("raw"), false, true));
        javax.swing.SwingUtilities.invokeAndWait(export);
        String saved = export.get();
        assertSame(selected, board.getHistory().getCurrentHistoryNode());
        assertTrue(saved.contains("KGCM[KG-next/1][1]"));
        assertEquals(mixed, saved.contains("KGNC[1]"));
        if (!mode.equals("standard")) {
          assertFalse(saved.contains("private"));
          assertFalse(saved.contains("LZ["));
        }
        Lizzie.config.noCapture = true;
        var reopened = SGFParser.parseSgf(saved, true);
        assertEquals(1, reopened.getStart().next().orElseThrow().numberOfChildren());
        assertArrayEquals(selected.getData().lastMove.orElseThrow(),
            reopened.getEnd().getData().lastMove.orElseThrow());
        assertEquals(Stone.EMPTY, reopened.getEnd().getData().stones[Board.getIndex(0, 0)]);
        assertEquals(mixed, reopened.getEnd().getData().playedWithoutCaptures);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void deferredSaveUsesTheCaptureModeOfThePlayedMove(boolean noCapture) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Board board = fixture.board();
      Lizzie.config.noCapture = noCapture;
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]AB[ba]AW[aa];B[ab])"));
      Lizzie.config.noCapture = !noCapture;
      var snapshot = SGFParser.captureSaveSnapshot(board, board.getHistory(), false);
      Lizzie.config.noCapture = noCapture;
      String saved = snapshot.serialize();
      assertTrue(saved.contains("KGCM[KG-next/1][1]"));
      assertEquals(noCapture, saved.contains("KGNC[1]"));
      Lizzie.config.noCapture = !noCapture;
      var reopened = SGFParser.parseSgf(saved, true).getEnd().getData();
      assertEquals(noCapture ? Stone.WHITE : Stone.EMPTY, reopened.stones[Board.getIndex(0, 0)]);
      assertEquals(noCapture ? 0 : 1, reopened.blackCaptures);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void setupReplayKeepsEachMovesCaptureModeAfterTheOptionChanges(boolean firstNoCapture)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.noCapture = firstNoCapture;
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]AB[ba][ed][cc]AW[aa][ee];B[ab])"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      Lizzie.config.noCapture = !firstNoCapture;
      board.place(3, 4, Stone.BLACK);
      BoardData recorded = board.getData();
      assertEquals(2, recorded.moveNumber);
      assertEquals(firstNoCapture ? Stone.WHITE : Stone.EMPTY, recorded.stones[Board.getIndex(0, 0)]);
      assertEquals(firstNoCapture ? Stone.EMPTY : Stone.WHITE, recorded.stones[Board.getIndex(4, 4)]);
      assertEquals(1, recorded.blackCaptures);
      board.editMove(new int[] {2, 2}, false, true);
      String saved = SGFParser.saveToString(false);
      BoardHistoryList reopened = SGFParser.parseSgf(saved, true);
      assertTreeSemanticsEqual(board.getHistory(), reopened);
      assertEquals(recorded.stones[Board.getIndex(4, 4)],
          reopened.getEnd().getData().stones[Board.getIndex(4, 4)]);
      board.cleanedit();
      board.reedit();
      // A second edit after undo/redo exercises the independent history copies as well.
      Lizzie.config.noCapture = firstNoCapture;
      board.editMove(new int[] {1, 0}, true, false);
      BoardData edited = board.getData();
      assertEquals(Stone.EMPTY, edited.stones[Board.getIndex(2, 2)]);
      assertEquals(Stone.WHITE, edited.stones[Board.getIndex(1, 0)]);
      assertEquals(Stone.WHITE, edited.stones[Board.getIndex(0, 0)]);
      assertEquals(recorded.stones[Board.getIndex(4, 4)], edited.stones[Board.getIndex(4, 4)]);
      assertEquals(firstNoCapture ? 1 : 0, edited.blackCaptures);
      Path file = tempDirectory.resolve("mixed-captures.sgf");
      SGFParser.save(board, file.toString());
      assertTrue(SGFParser.load(file.toString(), false, false));
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      BoardData loaded = board.getHistory().getEnd().getData();
      assertArrayEquals(edited.stones, loaded.stones);
      assertEquals(edited.blackCaptures, loaded.blackCaptures);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void unrelatedRootEditPreservesCapturedStonesAndPrisonersOnReopen(boolean noCapture)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.noCapture = noCapture;
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]AB[ba][ee]AW[aa];B[ab])"));
      Board board = fixture.board();
      Lizzie.config.noCapture = !noCapture;
      board.editMove(new int[] {4, 4}, false, true);
      for (var history : List.of(board.getHistory(),
          SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        BoardData end = history.getEnd().getData();
        assertEquals(Stone.EMPTY, end.stones[Board.getIndex(4, 4)]);
        assertEquals(noCapture ? Stone.WHITE : Stone.EMPTY, end.stones[Board.getIndex(0, 0)]);
        assertEquals(noCapture ? 0 : 1, end.blackCaptures);
      }
    }
  }

  @Test
  void changedHandicapRestoreInvalidatesAnalysisEvenWithTheSameSetupStones() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]HA[2]PL[W]AB[aa];AB[aa][cc]PL[W];W[dd]LZ[KataGo 45 4000])"));
      Board board = fixture.board();
      BoardHistoryNode before = board.getHistory().getStart().next().orElseThrow();
      assertFalse(InitialHandicapSetup.isInitialHandicap(before, 2, SIZE, SIZE));
      assertEquals(4000, before.next().orElseThrow().getData().getPlayouts());
      board.editMove(new int[] {0, 0}, false, true);
      BoardHistoryNode after = board.getHistory().getStart().next().orElseThrow();
      assertTrue(InitialHandicapSetup.isInitialHandicap(after, 2, SIZE, SIZE));
      assertArrayEquals(before.getData().stones, after.getData().stones);
      assertEquals(0, after.next().orElseThrow().getData().getPlayouts());
    }
  }

  @ParameterizedTest
  @CsvSource({"false, true", "true, false"})
  void syncReportsCaptureModeChangesAndReplaysTheUpdatedMove(boolean sideBranch, boolean noCapture)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String trunk = "(;SZ[5]AP[KG-next]KGCM[1]AW[aa][ba]";
      String game = trunk + (sideBranch ? "(;B[ee])(;B[ab]%s))" : ";B[ab]%s)");
      Board board = fixture.board();
      BoardHistoryList local = SGFParser.parseSgf(game.formatted(noCapture ? "" : "KGNC[1]"), true);
      BoardHistoryList incoming =
          SGFParser.parseSgf(game.formatted(noCapture ? "KGNC[1]" : ""), true);
      board.setHistory(local);
      assertEquals(1, local.sync(incoming));
      assertEquals(-1, local.sync(incoming));
      String saved = SGFParser.saveToString(false);
      assertEquals(noCapture, saved.contains("KGNC[1]"));
      for (BoardHistoryList history : List.of(local, SGFParser.parseSgf(saved, true))) {
        board.setHistory(history);
        board.moveToAnyPosition(history.getStart().getVariation(sideBranch ? 1 : 0).orElseThrow());
        board.editMove(new int[] {1, 0}, true, false);
        assertEquals(Stone.BLACK, board.getData().stones[Board.getIndex(1, 0)]);
        assertEquals(noCapture ? Stone.WHITE : Stone.EMPTY,
            board.getData().stones[Board.getIndex(0, 0)]);
        assertEquals(noCapture ? 0 : 1, board.getData().blackCaptures);
      }
    }
  }

  @Test
  void syncUpdatesPrisonersWhenLaterSetupMakesTheStonesMatch() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;SZ[5]AP[KG-next]KGCM[1]AB[ba]AW[aa];B[ab]%s;AE[aa];W[ee])";
      var current = SGFParser.parseSgf(game.formatted("KGNC[1]"), true);
      var incoming = SGFParser.parseSgf(game.formatted(""), true);
      current.toStart();
      var end = current.getEnd();
      assertEquals(0, end.getData().blackCaptures);
      assertEquals(1, current.sync(incoming));
      assertEquals(1, end.getData().blackCaptures);
    }
  }

  @Test
  void ambiguousTrialCaptureFlagsUpgradeWithoutChangingThePosition() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;SZ[5]AP[KG-next: next-dev]KGCM[1]AB[ba]AW[aa];B[ab]KGNC[1])";
      for (int round = 0; round < 2; round++) {
        assertTrue(SGFParser.loadFromStringforedit(game));
        for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
          assertEquals(Stone.WHITE, history.getEnd().getData().stones[Board.getIndex(0, 0)]);
          assertEquals(0, history.getEnd().getData().blackCaptures);
          assertTrue(history.getStart().getData().getPropertyValues("KGCM").isEmpty());
        }
        game = SGFParser.saveToString(false);
        assertTrue(game.contains("KGCM[KG-next/1][1]"), game);
        assertTrue(game.contains("KGNC[1]"), game);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ";W[]KGNC[1]"})
  void gamesWithoutStoneMovesKeepForeignCaptureProperties(String tail) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;SZ[5]AP[Other]KGCM[opaque][KG-next/plain]" + tail + ")";
      assertTrue(SGFParser.loadFromStringforedit(game));
      String saved = SGFParser.captureSave(fixture.board(), false);
      var reopened = SGFParser.parseSgf(saved, true);
      assertEquals(List.of("opaque", "KG-next/plain"),
          reopened.getStart().getData().getPropertyValues("KGCM"));
      if (tail.isEmpty()) {
        assertEquals(0, reopened.getStart().numberOfChildren());
      } else {
        assertTrue(reopened.getEnd().getData().isPassNode());
        assertEquals(List.of("1"), reopened.getEnd().getData().getPropertyValues("KGNC"));
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "KGCM[1][KG-next/plain]"})
  void unmarkedKgNextFilesUseTheImportPreferenceUntilSaved(String marker) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;SZ[5]AP[KG-next]" + marker + "AB[ba]AW[aa];B[ab]KGNC[1])";
      for (boolean noCapture : List.of(false, true)) {
        Lizzie.config.noCapture = noCapture;
        assertTrue(SGFParser.loadFromStringforedit(game));
        Board board = fixture.board();
        String saved = SGFParser.captureSave(board, false);
        Lizzie.config.noCapture = !noCapture;
        for (var history : List.of(board.getHistory(), SGFParser.parseSgf(saved, true))) {
          var end = history.getEnd().getData();
          assertEquals(noCapture ? 0 : 1, end.blackCaptures);
          assertEquals(List.of("1"), end.getPropertyValues("KGNC"));
          assertEquals(marker.isEmpty() ? List.of() : List.of("1"),
              history.getStart().getData().getPropertyValues("KGCM"));
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"custom, false", "1, false", "1, true", "KG-next/plain, true"})
  void foreignCapturePropertiesSurviveSavingAndEditing(String value, boolean noCapture) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;SZ[5]AP[Other]KGCM[1][KG-next/1][1]AB[ba][ee]AW[aa]"
          + ";B[ab]KGNC[first][1][" + value + "])";
      Board board = fixture.board();
      for (boolean edited : List.of(false, true)) {
        Lizzie.config.noCapture = noCapture;
        assertTrue(SGFParser.loadFromStringforedit(game));
        if (edited) board.editMove(new int[] {4, 4}, false, true);
        String saved = SGFParser.saveToString(false);
        Lizzie.config.noCapture = !noCapture;
        for (int round = 0; round < 2; round++) {
          assertTrue(SGFParser.loadFromStringforedit(saved));
          for (var reopened : List.of(board.getHistory(), SGFParser.parseSgf(saved, true))) {
            var root = reopened.getStart().getData();
            assertEquals(List.of("1", "KG-next/1", "1"), root.getPropertyValues("KGCM"));
            assertEquals(edited ? Stone.EMPTY : Stone.BLACK, root.stones[Board.getIndex(4, 4)]);
            var move = reopened.getEnd().getData();
            assertEquals(List.of("first", "1", value), move.getPropertyValues("KGNC"));
            assertEquals(noCapture ? Stone.WHITE : Stone.EMPTY, move.stones[Board.getIndex(0, 0)]);
            assertEquals(noCapture ? 0 : 1, move.blackCaptures);
          }
          saved = SGFParser.saveToString(false);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"KGRP[KG-next/1 42 4 3 Baa Baa:42]W[bb]",
      "W[bb]KGRP[KG-next/1 42 4 3 Baa Baa:42]"})
  void mixedRootActionUsesObservedSetupCountersRegardlessOfPropertyOrder(String tail) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;AP[KG-next]SZ[5]AB[aa]" + tail + "C[first])";
      for (int round = 0; round < 2; round++) {
        assertTrue(SGFParser.loadFromStringforedit(game));
        for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
          BoardData root = history.getStart().getData();
          assertEquals(42, root.moveNumber);
          assertEquals(4, root.blackCaptures);
          assertEquals(3, root.whiteCaptures);
          assertEquals(42, root.moveNumberList[Board.getIndex(0, 0)]);
          assertArrayEquals(new int[] {0, 0}, root.lastMove.orElseThrow());
          BoardData move = history.getEnd().getData();
          assertEquals(43, move.moveNumber);
          assertEquals(4, move.blackCaptures);
          assertEquals(3, move.whiteCaptures);
          assertEquals("first", move.comment);
        }
        game = SGFParser.saveToString(false);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void legacySavedOverwriteSurvivesSaveAndReopen(boolean detached) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      // Produced and reopened by the pre-KGCM writer at 25a01b1d.
      String game = "(;CA[UTF-8]AB[aa]PL[W]SZ[5]KM[7.5]PW[]PB[]AP[KG-next: next-dev]RE[]"
          + "(;W[bb])(;W[cc])(;W[aa]C[keep];B[dd]))";
      for (int round = 0; round < 2; round++) {
        var root = openForRoundTrip(fixture.board(), game, detached).getStart();
        assertEquals(3, root.numberOfChildren());
        assertArrayEquals(new int[] {1, 1}, root.getVariation(0).orElseThrow().getData().lastMove.orElseThrow());
        assertArrayEquals(new int[] {2, 2}, root.getVariation(1).orElseThrow().getData().lastMove.orElseThrow());
        assertEquals(Stone.BLACK, root.getData().stones[0]);
        var removal = root.getVariation(2).orElseThrow();
        assertTrue(removal.getData().isSnapshotNode());
        assertEquals(Stone.EMPTY, removal.getData().stones[0]);
        var move = removal.next().orElseThrow();
        assertEquals(Stone.WHITE, move.getData().stones[0]);
        assertEquals(1, move.getData().moveNumber);
        assertEquals(0, move.getData().whiteCaptures);
        assertEquals("keep", move.getData().comment);
        assertArrayEquals(new int[] {3, 3}, move.next().orElseThrow().getData().lastMove.orElseThrow());
        if (round == 0) {
          game = SGFParser.saveToString(false);
          assertTrue(game.contains("AE[aa]"), game);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void implicitRootRestoresCountersBeforeTheNextMove(boolean detached) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(SZ[5]AP[KG-next]KGRP[KG-next/1 42 4 3 -];B[aa])";
      for (int round = 0; round < 2; round++) {
        var root = openForRoundTrip(fixture.board(), game, detached).getStart();
        var move = root.next().orElseThrow().getData();
        assertEquals(43, move.moveNumber);
        assertEquals(4, move.blackCaptures);
        assertEquals(3, move.whiteCaptures);
        assertEquals(42, root.getData().moveNumber);
        if (round == 0) game = SGFParser.saveToString(false);
      }
    }
  }

  private static BoardHistoryList openForRoundTrip(Board board, String game, boolean detached) {
    if (detached) board.setHistory(SGFParser.parseSgf(game, true));
    else assertTrue(SGFParser.loadFromStringforedit(game));
    return board.getHistory();
  }

  @Test
  void acceptedForeignOverwriteAndItsSharedSiblingSurviveRepeatedSaves() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String branches = "(;W[bb];B[ee])(;W[bb];B[dd])(;W[cc])(;C[replace]W[aa];B[bc])";
      String game = "(;SZ[5]AB[aa]" + branches + ")";
      for (int round = 0; round < 3; round++) {
        assertTrue(SGFParser.loadFromStringforedit(game));
        for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
          var root = history.getStart();
          assertEquals(3, root.numberOfChildren());
          assertEquals(2, root.getVariation(0).orElseThrow().numberOfChildren());
          var setup = root.getVariation(2).orElseThrow();
          assertTrue(setup.getData().isSnapshotNode());
          assertEquals(0, setup.getData().moveNumber);
          assertEquals(Stone.BLACK, root.getData().stones[0]);
          assertEquals(Stone.EMPTY, setup.getData().stones[0]);
          var move = setup.next().orElseThrow();
          assertEquals("replace", move.getData().comment);
          assertEquals(1, move.getData().moveNumber);
          assertEquals(Stone.WHITE, move.getData().stones[0]);
          assertEquals(0, move.getData().whiteCaptures);
          var hash = root.getData().zobrist.clone();
          hash.toggleStone(0, 0, Stone.BLACK);
          assertEquals(hash, setup.getData().zobrist);
          hash.toggleStone(0, 0, Stone.WHITE);
          assertEquals(hash, move.getData().zobrist);
          assertArrayEquals(new int[] {1, 2}, move.next().orElseThrow().getData().lastMove.orElseThrow());
        }
        String saved = SGFParser.saveToString(false);
        if (round > 0) assertEquals(game.substring(game.indexOf("](")), saved.substring(saved.indexOf("](")));
        game = saved;
      }
    }
  }

  @Test
  void recolorStageLetsOldReadersClearStonesWithoutAddingModernHistoryNodes() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;SZ[5]AB[aa]AW[bb](;AW[aa]AB[bb]C[recolored];B[cc])(;W[dd]))";
      assertTrue(SGFParser.loadFromStringforedit(game));
      String saved = SGFParser.saveToString(false);
      assertTrue(saved.contains(";KGRC[KG-next/1]AE[aa][bb];PL["), saved);
      for (int round = 0; round < 2; round++) {
        for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(saved, true))) {
          var root = history.getStart();
          assertEquals(2, root.numberOfChildren());
          assertEquals(Stone.BLACK, root.getData().stones[0]);
          var colored = root.getVariation(0).orElseThrow();
          assertEquals("recolored", colored.getData().comment);
          assertEquals(Stone.WHITE, colored.getData().stones[0]);
          assertEquals(Stone.BLACK, colored.getData().stones[Board.getIndex(1, 1)]);
          assertArrayEquals(new int[] {2, 2}, colored.next().orElseThrow().getData().lastMove.orElseThrow());
        }
        assertTrue(SGFParser.loadFromStringforedit(saved));
        String next = SGFParser.saveToString(false);
        assertEquals(saved.substring(saved.indexOf("](")), next.substring(next.indexOf("](")));
        saved = next;
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "AP[other];KGRC[KG-next/1]AE[aa];PL[W]AW[aa]",
      "AP[KG-next];KGRC[KG-next/1]AE[aa]C[keep];PL[W]AW[aa]",
      "AP[KG-next];KGRC[KG-next/1]AE[aa];PL[W]AW[bb]",
      "AP[KG-next];KGRC[KG-next/1]AE[aa](;PL[W]AW[aa])(;B[cc])"})
  void authoredOrModifiedRecolorLookalikesRemainInTheTree(String tail) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;SZ[5]AB[aa]" + tail + ")";
      for (int round = 0; round < 2; round++) {
        assertTrue(SGFParser.loadFromStringforedit(game));
        for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
          var stage = history.getStart().next().orElseThrow();
          assertEquals("KG-next/1", stage.getData().getProperty("KGRC"));
          assertEquals(Stone.EMPTY, stage.getData().stones[0]);
          assertTrue(stage.numberOfChildren() > 0);
        }
        game = SGFParser.saveToString(false);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
      "5, a, dd, ''", "5, aaa, dd, ''", "5, zz, dd, PL[W]", "5, a, dd, AB[bb]C[before]",
      "52, bogus, 3_3, ''", "52, 0_0_, 3_3, PL[W]"
  })
  void malformedRecordedCoordinatesDiscardOnlyTheirVariation(
      int size, String bad, String good, String leadingProperties) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(size)) {
      String game = "(;AP[KG-next]SZ[" + size + "](;" + leadingProperties
          + "B[" + bad + "]C[invalid];W[" + good
          + "])(;B[" + good + "]C[valid]))";
      assertTrue(SGFParser.loadFromStringforedit(game));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
        var root = history.getStart();
        assertEquals(1, root.numberOfChildren());
        var child = root.getVariation(0).orElseThrow();
        assertEquals("valid", child.getData().comment);
        assertArrayEquals(new int[] {3, 3}, child.getData().lastMove.orElseThrow());
      }
      assertFalse(SGFParser.saveToString(false).contains("invalid"));
    }
  }

  @ParameterizedTest
  @CsvSource({"KG-next, KGCM[1], WHITE, 2", "KG-next, '', EMPTY, 2", "Other, KGCM[1], EMPTY, 1"})
  void onlyMarkedKgNextGamesReadCaptureOverridesOnTheirOwnVariation(
      String producer, String marker, Stone expected, int variationCount) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;SZ[5]AP[" + producer + "]" + marker + "AB[ba]AW[aa]"
          + "(;KGNC[1]B[ab])(;B[ab]C[KGNC]))";
      assertTrue(SGFParser.loadFromString(sgf, false));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(sgf, true))) {
        BoardHistoryNode root = history.getStart();
        int aa = Board.getIndex(0, 0);
        assertEquals(variationCount, root.numberOfChildren());
        assertEquals(expected, root.getVariation(0).orElseThrow().getData().stones[aa]);
        if (variationCount == 2) {
          assertEquals(Stone.EMPTY, root.getVariation(1).orElseThrow().getData().stones[aa]);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void editedRecordKeepsSeparateBranchesWithTheSameMoveOrPass(boolean pass) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]AB[ee];B[aa])"));
      Board board = fixture.board();
      BoardHistoryList live = board.getHistory();
      BoardHistoryNode fork = live.getEnd();
      for (int i = 0; i < 2; i++) {
        live.setHead(fork);
        if (pass) live.pass(Stone.WHITE, i > 0);
        else live.place(1, 1, Stone.WHITE, i > 0);
        live.getData().comment = i == 0 ? "first" : "second";
        live.place(2 + i, 2 + i, Stone.BLACK);
      }

      board.editMove(new int[] {4, 4}, false, true);
      BoardHistoryList edited = board.getHistory();
      BoardHistoryNode editedFork = edited.getStart().next().orElseThrow();
      assertEquals(Stone.EMPTY, edited.getStart().getData().stones[Board.getIndex(4, 4)]);
      assertEquals(2, editedFork.numberOfChildren());
      assertEquals("first", editedFork.getVariation(0).orElseThrow().getData().comment);
      assertEquals("second", editedFork.getVariation(1).orElseThrow().getData().comment);

      String saved = SGFParser.saveToString(false);
      assertTreeSemanticsEqual(edited, SGFParser.parseSgf(saved, true));
      assertTrue(SGFParser.loadFromStringforedit(saved));
      assertTreeSemanticsEqual(edited, board.getHistory());

      Path file = Files.writeString(tempDirectory.resolve("identical-siblings.sgf"), saved);
      assertTrue(SGFParser.load(file.toString(), false, false));
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertTreeSemanticsEqual(edited, board.getHistory());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"B[aa]", "B[]"})
  void externalCommonActionKeepsBothContinuationsAfterSameColorMove(String action) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;SZ[5](;" + action + ";B[bb])(;" + action + ";W[cc]))";
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      for (var record : List.of(fixture.board().getHistory(), SGFParser.parseSgf(sgf, true),
          SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        var root = record.getStart();
        assertEquals(1, root.numberOfChildren(), "shared first action");
        var shared = root.next().orElseThrow();
        assertTrue(shared.getData().blackToPlay);
        assertEquals(2, shared.numberOfChildren());
        assertArrayEquals(new int[] {1, 1},
            shared.getVariation(0).orElseThrow().getData().lastMove.orElseThrow());
        assertArrayEquals(new int[] {2, 2},
            shared.getVariation(1).orElseThrow().getData().lastMove.orElseThrow());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"W[dd],false", "W[],false", "W[dd],true", "W[],true"})
  void allImportedSiblingsUseTheSameNumberingPreference(String action, boolean restart) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.newMoveNumberInBranch = restart;
      String prefix = "(;SZ[5]AB[ee];B[aa]MN[20]";
      String branches = "(;W[bb])(;W[cc])(;" + action + ";B[de]))";
      assertTrue(SGFParser.loadFromStringforedit(prefix + branches));
      BoardHistoryList fragment = SGFParser.parseSgf(prefix + ")", true);
      fragment.setHead(fragment.getEnd());
      SGFParser.parseBranch(fragment, branches);
      for (var record : List.of(fixture.board().getHistory(), SGFParser.parseSgf(prefix + branches, true),
          SGFParser.parseSgf(SGFParser.saveToString(false), true), fragment)) {
        var fork = record.getStart().next().orElseThrow();
        assertEquals(21, fork.getVariation(0).orElseThrow().getData().moveMNNumber);
        assertEquals(restart ? 1 : 21, fork.getVariation(1).orElseThrow().getData().moveMNNumber);
        var third = fork.getVariation(2).orElseThrow();
        BoardData data = third.getData();
        assertEquals(restart ? 0 : 20, data.moveNumberList[Board.getIndex(0, 0)]);
        assertEquals(restart ? 1 : 21, data.moveMNNumber);
        if (data.isMoveNode()) {
          assertEquals(restart ? 1 : 21, data.moveNumberList[Board.getIndex(3, 3)]);
        }
        assertEquals(restart ? 2 : 22,
            third.next().orElseThrow().getData().moveNumberList[Board.getIndex(3, 4)]);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"'',1,2", "';PL[W]',1,2", "MN[30],31,31"})
  void setupDoesNotConsumeTheFirstNumberOfAVariation(String setupSuffix, int sideNumber, int mainNumber)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.newMoveNumberInBranch = true;
      String sgf = "(;AP[KG-next]SZ[5];B[aa](;W[bb])(;AW[dd]" + setupSuffix + ";W[cc]))";
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      for (var record : List.of(fixture.board().getHistory(), SGFParser.parseSgf(sgf, true))) {
        var fork = record.getStart().next().orElseThrow();
        var setup = fork.getVariation(1).orElseThrow();
        var first = setup;
        while (first.getData().isSnapshotNode()) first = first.next().orElseThrow();
        assertEquals(sideNumber, first.getData().moveNumberList[Board.getIndex(2, 2)]);
        setup.moveUp();
        assertEquals(mainNumber, first.getData().moveNumberList[Board.getIndex(2, 2)]);
        setup.moveDown();
        assertEquals(sideNumber, first.getData().moveNumberList[Board.getIndex(2, 2)]);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void setupAtAnObservedRootKeepsItsAbsoluteMoveCount(boolean restart) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.newMoveNumberInBranch = restart;
      String sgf = "(;AP[KG-next]SZ[5]AB[ee]KGRP[KG-next/1 42 0 0 -](;B[aa])(;AW[dd];W[cc]))";
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      for (var record : List.of(fixture.board().getHistory(),
          SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        var setup = record.getStart().getVariation(1).orElseThrow();
        var move = setup.next().orElseThrow().getData();
        assertEquals(42, setup.getData().moveNumber);
        assertEquals(43, move.moveNumber);
        assertEquals(restart ? 1 : 43, move.moveMNNumber);
        setup.moveUp();
        assertEquals(43, move.moveMNNumber);
        assertEquals(43, move.moveNumberList[Board.getIndex(2, 2)]);
      }
    }
  }

  @Test
  void renumberingASuicidalVariationLabelsOnlySurvivingStones() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(3)) {
      Lizzie.config.newMoveNumberInBranch = true;
      Lizzie.leelaz.canSuicidal = true;
      String sgf = "(;SZ[3]PL[B]AB[bb]AW[ba][ab][cb][ac][cc](;B[])(;B[bc]))";
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      for (var record : List.of(fixture.board().getHistory(),
          SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        var branch = record.getStart().getVariation(1).orElseThrow();
        var data = branch.getData();
        int point = Board.getIndex(1, 2);
        assertEquals(Stone.EMPTY, data.stones[point]);
        assertEquals(1, data.moveMNNumber);
        assertEquals(0, data.moveNumberList[point]);
        branch.moveUp();
        branch.moveDown();
        assertEquals(0, data.moveNumberList[point]);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
      "W[cc], false, 3", "W[], false, 3", "PL[B]AB[cc], false, 2",
      "W[cc], true, 2", "W[], true, 2", "PL[B]AB[cc], true, 1"
  })
  void reopeningKgNextRespectsBranchNumbering(
      String branchStart, boolean startFromOne, int continuationNumber) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.newMoveNumberInBranch = startFromOne;
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5];B[aa](;W[bb])(;" + branchStart + ";B[dd]))"));
      BoardHistoryList source = fixture.board().getHistory();
      String saved = SGFParser.saveToString(false);
      assertTrue(SGFParser.loadFromStringforedit(saved));
      var options = SGFParser.ParseOptions.capture();
      Lizzie.config.newMoveNumberInBranch = !startFromOne;
      BoardHistoryList detached = SGFParser.parseSgf(saved, true, options);

      for (var history : List.of(source, fixture.board().getHistory(), detached)) {
        BoardData continuation = history.getStart().next().orElseThrow()
            .getVariation(1).orElseThrow().next().orElseThrow().getData();
        assertEquals(startFromOne ? 0 : 1, continuation.moveNumberList[Board.getIndex(0, 0)]);
        assertEquals(continuationNumber, continuation.moveNumberList[Board.getIndex(3, 3)]);
      }
    }
  }

  @Test
  void kgNextSetupVariationKeepsAnEarlierDummy() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String saved = "(;SZ[5]AP[KG-next];B[aa](;DD[true]C[dummy])"
          + "(;PL[W]AB[bb]C[setup];W[cc]))";
      assertTrue(SGFParser.loadFromStringforedit(saved));
      BoardHistoryList live = fixture.board().getHistory();
      BoardHistoryNode fork = live.getStart().next().orElseThrow();
      assertEquals(2, fork.numberOfChildren());
      BoardData dummy = fork.getVariation(0).orElseThrow().getData();
      assertTrue(dummy.dummy);
      assertEquals("dummy", dummy.comment);
      BoardData setup = fork.getVariation(1).orElseThrow().getData();
      assertTrue(setup.isSnapshotNode());
      assertEquals("setup", setup.comment);
      assertTreeSemanticsEqual(live, SGFParser.parseSgf(SGFParser.saveToString(false), true));
    }
  }

  @ParameterizedTest
  @CsvSource({
      "1, false, AP[KG-next]", "1, true, AP[KG-next]",
      "2, false, AP[KG-next]", "2, true, AP[KG-next]",
      "1, false, AP[KG-next: next-dev]", "2, true, AP[KG-next: next-dev]KGCM[1]",
      "2, false, AP[KG-next: next-dev]KGCM[KG-next/1][1]"
  })
  void rejectedRecordedMoveDiscardsItsPayloadAndDescendants(
      int earlierSiblings, boolean payloadBeforeMove, String header)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String rejected = "C[rejected\\];(;W[ee\\])]LB[dd:bad]LZ[KataGo 25 900]"
          + "LZ2[Second 45 500]PB[bad]KM[40]";
      String action = payloadBeforeMove ? rejected + "W[aa]" : "W[aa]" + rejected;
      String siblings = earlierSiblings == 1 ? "(;W[bb])" : "(;W[bb])(;W[bc])";
      String saved = "(;SZ[5]" + header + ";PB[Black]KM[6.5]B[aa]C[parent]LB[aa:keep]LZ[KataGo 50 100]"
          + siblings + "(;" + action + ";B[cc](;W[dd])(;W[de]))"
          + "(;W[bd]C[sibling];B[ee]))";
      assertTrue(SGFParser.loadFromStringforedit(saved));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(saved, true))) {
        assertEquals("Black", history.getGameInfo().getPlayerBlack());
        assertEquals(6.5, history.getGameInfo().getKomi());
        BoardHistoryNode fork = history.getStart().next().orElseThrow();
        assertEquals("parent", fork.getData().comment);
        assertEquals(List.of("aa:keep"), fork.getData().getProperties().get("LB"));
        assertEquals(100, fork.getData().getPlayouts());
        assertEquals(0, fork.getData().getPlayouts2());
        assertEquals(earlierSiblings + 1, fork.numberOfChildren());
        for (int i = 0; i < earlierSiblings; i++) {
          var child = fork.getVariation(i).orElseThrow();
          assertArrayEquals(new int[] {1, i + 1}, child.getData().lastMove.orElseThrow());
          assertEquals(Stone.BLACK, child.getData().stones[Board.getIndex(0, 0)]);
          assertEquals(0, child.numberOfChildren());
        }
        var sibling = fork.getVariation(earlierSiblings).orElseThrow();
        assertArrayEquals(new int[] {1, 3}, sibling.getData().lastMove.orElseThrow());
        assertEquals(1, sibling.numberOfChildren());
        assertEquals("sibling", sibling.getData().comment);
        assertArrayEquals(
            new int[] {4, 4}, sibling.next().orElseThrow().getData().lastMove.orElseThrow());
      }
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "PL[B]|''", "AB[cc]PL[B]|(;PL[W]C[keep])", "DD[true]|(;DD[true]C[keep])",
      "B[dd]PL[B]|(;W[ee]C[keep])"
  })
  void rejectedMixedNodeDiscardsOnlyItsOwnChanges(String prefix, String earlier)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;AP[KG-next]SZ[5];B[aa]C[parent]" + earlier + "(;" + prefix
          + "C[rejected]LB[cc:bad]LZ2[Second 45 500]W[aa];B[cd])(;W[bb]C[valid]))";
      assertTrue(SGFParser.loadFromStringforedit(game));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
        var parent = history.getStart().next().orElseThrow();
        assertEquals("parent", parent.getData().comment);
        assertEquals(earlier.isEmpty() ? 1 : 2, parent.numberOfChildren());
        if (!earlier.isEmpty()) assertEquals("keep", parent.getVariation(0).orElseThrow().getData().comment);
        var valid = parent.getVariation(parent.numberOfChildren() - 1).orElseThrow();
        assertEquals("valid", valid.getData().comment);
        assertEquals(Stone.EMPTY, valid.getData().stones[Board.getIndex(2, 2)]);
        assertEquals(0, valid.numberOfChildren());
      }
    }
  }

  @Test
  void rejectedFirstChildRestoresTheParentsDisplayedTurn() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;AP[KG-next]SZ[5];B[aa](;B[dd]W[aa])(;PL[W]C[valid]))";
      assertTrue(SGFParser.loadFromStringforedit(game));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
        var parent = history.getStart().next().orElseThrow();
        assertFalse(parent.getData().blackToPlay);
        assertEquals(1, parent.numberOfChildren());
        assertEquals("valid", parent.next().orElseThrow().getData().comment);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "DD[true]"})
  void setupAfterAMoveKeepsBothSidesOfTheMoveAcrossReaders(String dummy) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String mixed = ";PL[B]C[before]" + dummy + "B[bb]AW[aa]AE[ee]PL[W]C[after]LB[bb:label];W[dd]";
      String variations = "(" + mixed + ")(;B[cc]C[sibling]))";
      String sgf = "(;AP[KG-next]SZ[5]AB[aa][ee]" + variations;
      BoardHistoryList branch = SGFParser.parseSgf("(;SZ[5]AB[aa][ee])", true);
      SGFParser.parseBranch(branch, variations);
      for (int round = 0; round < 2; round++) {
        assertTrue(SGFParser.loadFromStringforedit(sgf));
        for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(sgf, true), branch)) {
          var root = history.getStart();
          assertEquals(2, root.numberOfChildren());
          assertEquals("sibling", root.getVariation(1).orElseThrow().getData().comment);
          var before = root.next().orElseThrow();
          assertEquals("before", before.getData().comment);
          assertEquals(Stone.BLACK, before.getData().stones[Board.getIndex(0, 0)]);
          if (!dummy.isEmpty()) assertTrue(before.getVariation(0).orElseThrow().getData().dummy);
          var move = before.getVariation(dummy.isEmpty() ? 0 : 1).orElseThrow();
          assertTrue(move.getData().isMoveNode());
          assertEquals(Stone.BLACK, move.getData().stones[Board.getIndex(0, 0)]);
          assertEquals(Stone.BLACK, move.getData().stones[Board.getIndex(1, 1)]);
          var after = move.next().orElseThrow();
          assertTrue(after.getData().isSnapshotNode());
          assertEquals("after", after.getData().comment);
          assertEquals("bb:label", after.getData().getProperty("LB"));
          assertEquals(Stone.WHITE, after.getData().stones[Board.getIndex(0, 0)]);
          assertEquals(Stone.EMPTY, after.getData().stones[Board.getIndex(4, 4)]);
          assertFalse(after.getData().blackToPlay);
          assertEquals(2, after.next().orElseThrow().getData().moveNumber);
        }
        sgf = SGFParser.saveToString(false);
      }
    }
  }

  @Test
  void setupAfterADummyKeepsTheDummyPositionAndTheNextMove() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;AP[KG-next]SZ[5]AB[aa];PL[B]DD[true]C[setup]AW[aa]B[bb]C[move])";
      for (int round = 0; round < 2; round++) {
        assertTrue(SGFParser.loadFromStringforedit(sgf));
        for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(sgf, true))) {
          var leading = history.getStart().next().orElseThrow();
          var dummy = leading.getVariation(0).orElseThrow();
          assertTrue(dummy.getData().dummy);
          assertEquals(Stone.BLACK, dummy.getData().stones[Board.getIndex(0, 0)]);
          var setup = dummy.next().orElseThrow();
          assertTrue(setup.getData().isSnapshotNode());
          assertEquals("setup", setup.getData().comment);
          assertEquals(Stone.WHITE, setup.getData().stones[Board.getIndex(0, 0)]);
          var move = setup.next().orElseThrow();
          assertEquals("move", move.getData().comment);
          assertEquals(Stone.BLACK, move.getData().stones[Board.getIndex(1, 1)]);
        }
        sgf = SGFParser.saveToString(false);
      }
    }
  }

  @Test
  void acceptedMoveUsesSetupEarlierInItsNode() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;AP[KG-next]SZ[5];B[aa](;AE[aa]W[aa]C[valid])(;W[bb]))";
      assertTrue(SGFParser.loadFromStringforedit(game));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
        var parent = history.getStart().next().orElseThrow();
        assertEquals(2, parent.numberOfChildren());
        var setup = parent.getVariation(0).orElseThrow();
        assertEquals(Stone.EMPTY, setup.getData().stones[Board.getIndex(0, 0)]);
        var move = setup.next().orElseThrow().getData();
        assertEquals(Stone.WHITE, move.stones[Board.getIndex(0, 0)]);
        assertEquals(Stone.BLACK, parent.getVariation(1).orElseThrow().getData().stones[Board.getIndex(0, 0)]);
      }
    }
  }

  @Test
  void rejectedRootMoveDiscardsItsSetupAndGameFields() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;AP[KG-next]SZ[5]DT[2020-01-01]AB[aa]PL[W]C[bad]PB[bad]W[aa];B[bb])";
      assertTrue(SGFParser.loadFromStringforedit(game));
      for (var history : List.of(fixture.board().getHistory(), SGFParser.parseSgf(game, true))) {
        var root = history.getStart();
        assertEquals(0, root.numberOfChildren());
        assertEquals(Stone.EMPTY, root.getData().stones[Board.getIndex(0, 0)]);
        assertNull(root.getData().getProperty("DT"));
        assertNull(root.getData().getProperty("PL"));
        assertTrue(root.getData().blackToPlay);
        assertNotEquals("bad", history.getGameInfo().getPlayerBlack());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false, 1", "true, 1", "false, 2", "true, 2"})
  void recoloringSetupToParentColorRespectsBranchNumbering(boolean restart, int branch) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.newMoveNumberInBranch = restart;
      String siblings = branch == 1 ? "(;W[bb])" : "(;W[bb])(;W[dd])";
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5];B[aa]" + siblings + "(;AW[aa];W[cc]))"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getStart().next().orElseThrow()
          .getVariation(branch).orElseThrow());
      board.editMove(new int[] {0, 0}, true, false);
      for (var history : List.of(board.getHistory(),
          SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        var setup = history.getStart().next().orElseThrow().getVariation(branch).orElseThrow();
        for (var node : List.of(setup, setup.next().orElseThrow())) {
          assertEquals(Stone.BLACK, node.getData().stones[Board.getIndex(0, 0)]);
          assertEquals(restart ? 0 : 1, node.getData().moveNumberList[Board.getIndex(0, 0)]);
        }
      }
    }
  }

  @Test
  void recoloringAfterSyncRestoresTheUpdatedAncestorLabel() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      String game = "(;SZ[5];B[aa]MN[%d];W[bb];AW[aa];W[cc])";
      Board board = fixture.board();
      BoardHistoryList local = SGFParser.parseSgf(game.formatted(7), true);
      board.setHistory(local);
      BoardData continuation = local.getStart().next().orElseThrow().next().orElseThrow().getData();
      continuation.setPlayouts(4000);
      local.sync(SGFParser.parseSgf(game.formatted(9), true));
      assertEquals(4000, continuation.getPlayouts(), "renumbering preserves local position analysis");
      local.toStart();
      board.moveToAnyPosition(local.getEnd());
      board.editMove(new int[] {0, 0}, true, false);
      assertEquals(Stone.BLACK, board.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(9, board.getData().moveNumberList[Board.getIndex(0, 0)]);
    }
  }

  @Test
  void survivingMoveKeepsItsNumberThroughRedundantSetupAndLaterActions() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AW[ba];B[aa]MN[7];W[ab];AB[aa];W[];B[ee])"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      board.editMove(new int[] {1, 0}, false, true);

      int aa = Board.getIndex(0, 0);
      BoardHistoryList reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      for (BoardHistoryList history : List.of(board.getHistory(), reopened)) {
        BoardHistoryNode node = history.getStart();
        assertEquals(Stone.EMPTY, node.getData().stones[Board.getIndex(1, 0)]);
        for (int i = 0; i < 5; i++) {
          node = node.next().orElseThrow();
          assertEquals(Stone.BLACK, node.getData().stones[aa]);
          assertEquals(7, node.getData().moveNumberList[aa], "lost move number at node " + i);
        }
      }
    }
  }

  @Test
  void startingStoneEditUsesExplicitMoveNumberForRestoredStones() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AB[aa][bb][bc];B[ee];W[ac];B[de];W[ab];B[ad]MN[2])"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      int ab = Board.getIndex(0, 1);
      int ac = Board.getIndex(0, 2);
      int ad = Board.getIndex(0, 3);
      assertEquals(Stone.EMPTY, board.getData().stones[ab]);
      assertEquals(Stone.EMPTY, board.getData().stones[ac]);

      board.editMove(new int[] {0, 0}, false, true);

      BoardData edited = board.getData();
      BoardData reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true).getEnd().getData();
      assertEquals(Stone.WHITE, edited.stones[ab]);
      assertEquals(Stone.WHITE, edited.stones[ac]);
      assertEquals(1, reopened.moveNumberList[ab]);
      assertEquals(0, reopened.moveNumberList[ac]);
      assertEquals(2, edited.moveNumberList[ad]);
      assertArrayEquals(reopened.moveNumberList, edited.moveNumberList);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void startingStoneEditUsesExplicitNumbersWithinTheirVariations(boolean restart) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.newMoveNumberInBranch = restart;
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AP[KG-next]AB[aa][bb][bc];B[ee];W[ac];B[de]"
              + "(;W[ab];B[ad]MN[2];W[ce])(;W[ab];B[ad]MN[2];W[ce])(;W[ed]))"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      board.editMove(new int[] {0, 0}, false, true);

      int ab = Board.getIndex(0, 1);
      int ac = Board.getIndex(0, 2);
      int ad = Board.getIndex(0, 3);
      int ce = Board.getIndex(2, 4);
      int de = Board.getIndex(3, 4);
      int ed = Board.getIndex(4, 3);
      BoardHistoryList reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      for (BoardHistoryList history : List.of(board.getHistory(), reopened)) {
        BoardHistoryNode fork = history.getStart().next().orElseThrow()
            .next().orElseThrow().next().orElseThrow();
        assertEquals(2, fork.getData().moveNumberList[ac]);
        assertEquals(3, fork.getData().moveNumberList[de]);
        assertEquals(3, fork.numberOfChildren());
        for (int branch = 0; branch < 2; branch++) {
          BoardHistoryNode numbered = fork.getVariation(branch).orElseThrow().next().orElseThrow();
          boolean keepPrefix = branch == 1 && !restart;
          for (BoardHistoryNode node : List.of(numbered, numbered.next().orElseThrow())) {
            BoardData data = node.getData();
            assertEquals(Stone.WHITE, data.stones[ab]);
            assertEquals(Stone.WHITE, data.stones[ac]);
            assertEquals(1, data.moveNumberList[ab]);
            assertEquals(keepPrefix ? 2 : 0, data.moveNumberList[ac]);
            assertEquals(2, data.moveNumberList[ad]);
            assertEquals(keepPrefix ? 3 : 0, data.moveNumberList[de]);
          }
          assertEquals(3, numbered.next().orElseThrow().getData().moveNumberList[ce]);
        }
        BoardData unnumbered = fork.getVariation(2).orElseThrow().getData();
        assertEquals(restart ? 0 : 2, unnumbered.moveNumberList[ac]);
        assertEquals(restart ? 0 : 3, unnumbered.moveNumberList[de]);
        assertEquals(restart ? 1 : 4, unnumbered.moveNumberList[ed]);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
      "W[ab]MN[2], WHITE, 2",
      "W[ab];B[ed]MN[3], WHITE, 2",
      "AW[ab];W[ed]MN[3], WHITE, 0",
      "W[ed]MN[3], EMPTY, 0"
  })
  void explicitMoveNumberLabelsOnlyTheSurvivingMove(
      String continuation, Stone abStone, int abNumber) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AB[aa][bb][bc][ca];B[ee];W[ac];B[de];W[ab];B[ad];" + continuation + ")"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      BoardData before = board.getData();
      board.editMove(new int[] {2, 0}, false, true);
      BoardData edited = board.getData();
      BoardData reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true).getEnd().getData();

      int ab = Board.getIndex(0, 1);
      int ca = Board.getIndex(2, 0);
      assertEquals(Stone.BLACK, before.stones[ca]);
      assertEquals(Stone.EMPTY, edited.stones[ca]);
      for (BoardData data : List.of(before, edited, reopened)) {
        assertEquals(abStone, data.stones[ab]);
        assertEquals(abNumber, data.moveNumberList[ab]);
      }
    }
  }

  @Test
  void explicitMoveNumberIsRemovedWhenAnEditedCaptureMakesASetupActive() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AW[aa]AB[bb][bc];B[ee];W[ac];B[de];W[ab];B[ad];AW[ab];W[ed]MN[3])"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      int ab = Board.getIndex(0, 1);
      int ed = Board.getIndex(4, 3);
      assertEquals(1, board.getData().moveNumberList[ab]);

      board.editMove(new int[] {0, 0}, true, false);

      BoardData reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true).getEnd().getData();
      for (BoardData data : List.of(board.getData(), reopened)) {
        assertEquals(Stone.WHITE, data.stones[ab]);
        assertEquals(0, data.moveNumberList[ab]);
        assertEquals(3, data.moveNumberList[ed]);
      }
    }
  }

  @Test
  void manualMoveNumberStopsAtAnExistingMainLineFork() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history =
          SGFParser.parseSgf("(;SZ[5]AP[KG-next];B[ee];W[ac](;B[de];W[ab])(;B[ed]))", true);
      history.setHead(history.getEnd());
      history.moveNumber(2);

      int[] numbers = history.getMoveNumberList();
      assertEquals(2, numbers[Board.getIndex(0, 1)]);
      assertEquals(1, numbers[Board.getIndex(3, 4)]);
      assertEquals(2, numbers[Board.getIndex(0, 2)]);
      assertEquals(1, numbers[Board.getIndex(4, 4)]);
    }
  }

  @Test
  void startingStoneEditNumbersARecordedMoveThatNoLongerSelfCaptures() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(3)) {
      Lizzie.leelaz.canSuicidal = true;
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[3]PL[B]AB[bb]AW[ba][ab][cb][ac][cc];B[bc])"));
      Board board = Lizzie.board;
      board.nextMove(false);
      assertEquals(Stone.EMPTY, board.getData().stones[Board.getIndex(1, 1)]);
      assertEquals(Stone.EMPTY, board.getData().stones[Board.getIndex(1, 2)]);
      BoardHistoryList expected = SGFParser.parseSgf(
          "(;SZ[3]PL[B]AB[bb]AW[ba][ab][cb][cc];B[bc])", true);

      board.editMove(new int[] {0, 2}, false, true);

      assertTreeSemanticsEqual(expected, board.getHistory());
      assertEquals(Stone.BLACK, board.getData().stones[Board.getIndex(1, 1)]);
      assertEquals(Stone.BLACK, board.getData().stones[Board.getIndex(1, 2)]);
      assertEquals(0, board.getData().whiteCaptures);
      assertEquals(0, board.getData().moveNumberList[Board.getIndex(1, 1)]);
      assertEquals(1, board.getData().moveNumberList[Board.getIndex(1, 2)]);
      assertEquals(1, board.moveNumberByCoord(new int[] {1, 2}),
          "the surviving recorded move must remain editable as move 1, not as a setup stone");
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "true, true"})
  void startingStoneEditKeepsBranchNumberingAfterReopen(boolean startFromOne, boolean promote)
      throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.newMoveNumberInBranch = startFromOne;
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]AW[ba][dd];B[aa](;W[ee])(;W[ab]))"));
      Board board = Lizzie.board;
      board.editMove(new int[] {3, 3}, false, true);
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      BoardHistoryNode fork = board.getHistory().getStart().next().orElseThrow();
      BoardHistoryNode variation = fork.getVariation(1).orElseThrow();
      if (promote) fork.moveChildUp(variation);
      boolean restart = startFromOne && !promote;
      board.moveToAnyPosition(variation);
      assertEquals(Stone.EMPTY, board.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(restart ? 1 : 2, board.getData().moveNumberList[Board.getIndex(0, 1)]);
      BoardHistoryList expected = SGFParser.parseSgf(
          promote ? "(;SZ[5];B[aa](;W[ab])(;W[ee]))" : "(;SZ[5];B[aa](;W[ee])(;W[ab]))", true);

      board.editMove(new int[] {1, 0}, false, true);

      assertTreeSemanticsEqual(expected, board.getHistory());
      assertEquals(Stone.BLACK, board.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(restart ? 0 : 1, board.getData().moveNumberList[Board.getIndex(0, 0)],
          "the surviving ancestor's label follows the opened variation's numbering");
      assertEquals(restart ? 1 : 2, board.getData().moveNumberList[Board.getIndex(0, 1)]);
      assertEquals(1, board.moveNumberByCoord(new int[] {0, 0}),
          "editing the surviving ancestor stone must still target its original move");
    }
  }

  private static void assertStartingPositionMetadata(Board board) {
    assertEquals("Black player", board.getHistory().getGameInfo().getPlayerBlack());
    assertEquals("White player", board.getHistory().getGameInfo().getPlayerWhite());
    assertEquals("W+R", board.getHistory().getGameInfo().getResult());
    assertEquals("Japanese", board.getHistory().getStart().getData().getProperty("RU"));
    assertEquals("keep me", board.getHistory().getStart().getData().getProperty("XX"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void illegalStartingStoneEditPreservesTreeAndPreviousUndoOrRedo(boolean hasRedo)
      throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]PL[B]AB[ba]AW[ab];B[aa]C[original])"));
      Board board = Lizzie.board;
      board.nextMove(false);
      board.saveListForEdit();
      board.getData().comment = "previous edit";
      if (hasRedo) board.cleanedit();
      BoardHistoryList before = board.getHistory();
      BoardHistoryNode selected = before.getCurrentHistoryNode();
      String saved = SGFParser.saveToString(false);

      // Turning ba white would make the retained black aa move suicidal.
      board.editMove(new int[] {1, 0}, true, false);

      assertSame(before, board.getHistory());
      assertSame(selected, board.getHistory().getCurrentHistoryNode());
      assertEquals(saved, SGFParser.saveToString(false));
      assertEquals(!hasRedo, board.canUndoEdit());
      assertEquals(hasRedo, board.canRedoEdit());
      if (hasRedo) board.reedit();
      else board.cleanedit();
      assertEquals(hasRedo ? "previous edit" : "original", board.getData().comment);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "PL[B]", "PL[W]"})
  void editUndoRedoPreservesIndependentInitialSetupAndResolvedTurn(String player) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5]" + player + ";AB[aa]AW[ee];W[cc];B[])"));
      Board board = Lizzie.board;
      board.nextMove(false);
      board.nextMove(false);
      board.nextMove(false);
      BoardHistoryList expected = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      board.saveListForEdit();
      board.cleanedit();
      assertTreeSemanticsEqual(expected, board.getHistory());
      assertEquals(BoardNodeKind.PASS, board.getData().getNodeKind());
      board.reedit();
      assertTreeSemanticsEqual(expected, board.getHistory());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void dummyFirstBranchRetainsSelectedNodeAcrossDeleteUndoRedo(boolean deletePass)
      throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      Board board = Lizzie.board;
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5];AB[aa]AW[ee]PL[W])"));
      board.nextMove(false);
      board.pass(Stone.BLACK, false, true);
      board.previousMove(false);
      board.getHistory().place(2, 2, Stone.WHITE, true);
      BoardHistoryNode white = board.getHistory().getCurrentHistoryNode();
      white.getData().comment = "real white move";
      white.getData().engineName = "KataGo";
      white.getData().setPlayouts(123);
      white.getData().analysisHeaderSlots = 3;
      board.getHistory().pass(Stone.BLACK);
      BoardHistoryNode pass = board.getHistory().getCurrentHistoryNode();
      assertFalse(pass.getData().dummy);
      assertEquals(BoardNodeKind.PASS, pass.getData().getNodeKind());
      assertEquals(2, pass.getData().moveNumber);
      board.moveToAnyPosition(deletePass ? pass : white);
      Stone dummyColor = board.getHistory().getStart().getVariation(0).orElseThrow()
          .getVariation(0).orElseThrow().getData().lastMoveColor;
      BoardHistoryList before = SGFParser.parseSgf(SGFParser.saveToString(false), true);

      board.deleteMoveNoHint();
      BoardHistoryList after = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      board.cleanedit();
      // SGF derives the placeholder's color from the inherited turn; a playable snapshot retains
      // its original (non-move) color. Its exported meaning and the real selected node stay equal.
      assertTreeSemanticsEqual(before, SGFParser.parseSgf(SGFParser.saveToString(false), true));
      assertDummySiblingAnalysis(board.getHistory(), true);
      BoardHistoryNode setup = board.getHistory().getStart().getVariation(0).orElseThrow();
      assertFalse(setup.getData().blackToPlay);
      assertTrue(setup.getVariation(0).orElseThrow().getData().dummy);
      assertEquals(dummyColor, setup.getVariation(0).orElseThrow().getData().lastMoveColor);
      BoardHistoryNode restoredWhite = setup.getVariation(1).orElseThrow();
      assertSame(deletePass ? restoredWhite.getVariation(0).orElseThrow() : restoredWhite,
          board.getHistory().getCurrentHistoryNode());

      board.reedit();
      assertTreeSemanticsEqual(after, SGFParser.parseSgf(SGFParser.saveToString(false), true));
      setup = board.getHistory().getStart().getVariation(0).orElseThrow();
      assertFalse(setup.getData().blackToPlay);
      assertSame(deletePass ? setup.getVariation(1).orElseThrow() : setup,
          board.getHistory().getCurrentHistoryNode());
      if (deletePass) assertDummySiblingAnalysis(board.getHistory(), true);
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "(;SZ[5];W[cc])|false", "(;SZ[5];B[cc])|true",
      "(;SZ[5];W[])|false", "(;SZ[5];B[])|true",
      "(;SZ[5]AB[aa][ee];W[cc])|false",
      "(;SZ[5]AB[aa]AW[ee];W[cc])|false",
      "(;SZ[5]PL[B]AB[aa];W[cc])|true",
      "(;SZ[5]HA[2]AB[aa][ee];B[cc])|true",
      "(;SZ[5]HA[3]AB[aa][ee];W[cc])|false",
      "(;SZ[5]HA[2]AB[aa][ee])|false",
      "(;SZ[5]HA[3]AB[aa][ee])|true", "(;SZ[5]HA[2])|true",
      "(;SZ[5]AB[aa][ee])|true",
      "(;SZ[5](;W[cc])(;B[bb]))|false",
      "(;SZ[5](;B[cc])(;W[bb]))|true",
      "(;SZ[5];C[note]TR[aa];W[cc])|false",
      "(;SZ[5];AB[aa];W[cc])|true",
      "(;SZ[5]AB[aa];AE[aa];W[cc])|true",
      "(;SZ[5];PL[W];W[cc])|true"
  })
  void initialTurnUsesLocalFirstActionAfterExplicitPlayer(String sgf, boolean black)
      throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList parsed = SGFParser.parseSgf(sgf, true);
      assertEquals(black, parsed.getStart().getData().blackToPlay, sgf);
      Lizzie.board.setHistory(parsed);
      BoardHistoryList first = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      assertTreeSemanticsEqual(parsed, first);
      assertEquals(black ? "B" : "W", first.getStart().getData().getProperty("PL"));
      Lizzie.board.setHistory(first);
      assertTreeSemanticsEqual(first, SGFParser.parseSgf(SGFParser.saveToString(false), true));
    }
  }

  @Test
  void explicitPlayerPersistsAcrossSetupUntilReplaced() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[5]PL[B];AB[aa][ee];PL[W];W[cc])", true);
      BoardHistoryNode root = history.getStart();
      BoardHistoryNode setup = root.next().orElseThrow();
      BoardHistoryNode player = setup.next().orElseThrow();
      assertTrue(root.getData().blackToPlay);
      assertTrue(setup.getData().blackToPlay);
      assertFalse(player.getData().blackToPlay);
      assertEquals(0, setup.getData().moveNumber);
      assertEquals(Stone.WHITE, player.next().orElseThrow().getData().lastMoveColor);
    }
  }

  @Test
  void initialSetupEntrypointsAgreeAndDetachedDoesNotTouchLiveHistory() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;SZ[5]HA[3];C[setup]AB[aa]AW[ee];W[];B[cc])";
      BoardHistoryList live = Lizzie.board.getHistory();
      BoardHistoryList expected = SGFParser.parseSgf(sgf, true);
      assertSame(live, Lizzie.board.getHistory());
      assertTrue(expected.getStart().getData().blackToPlay);
      assertFalse(expected.getStart().next().orElseThrow().getData().blackToPlay);
      assertTrue(SGFParser.loadFromString(sgf, false));
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      Path file = tempDirectory.resolve("initial-turn.sgf");
      Files.writeString(file, sgf);
      assertTrue(SGFParser.load(file.toString(), false, false));
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
    }
  }

  @Test
  void importedInitialBranchesResolveLocallyWithoutRejudgingExistingPosition() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[5];B[bb])", true);
      SGFParser.parseBranch(history, ";AB[aa];W[cc]");
      BoardHistoryNode setup = history.getStart().getVariation(1).orElseThrow();
      assertTrue(history.getStart().getData().blackToPlay);
      assertFalse(setup.getData().blackToPlay);
      assertEquals(Stone.WHITE, setup.next().orElseThrow().getData().lastMoveColor);
      BoardHistoryList inherited = SGFParser.parseSgf("(;SZ[5]PL[B])", true);
      SGFParser.parseBranch(inherited, ";AB[aa];W[cc]");
      assertTrue(inherited.getStart().next().orElseThrow().getData().blackToPlay);
      BoardHistoryList midgame = SGFParser.parseSgf("(;SZ[5];B[bb];W[dd])", true);
      midgame.next();
      midgame.next();
      SGFParser.parseBranch(midgame, ";AB[aa];W[cc]");
      BoardHistoryNode midSetup = midgame.getStart().next().orElseThrow()
          .next().orElseThrow().next().orElseThrow();
      assertTrue(midSetup.getData().blackToPlay);
    }
  }

  @Test
  void setupBoundariesResolveIndependentlyInEveryInitialVariation() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[5](;AB[aa];C[transparent];W[cc])(;AW[ee];B[bb]))", true);
      BoardHistoryNode root = history.getStart();
      assertTrue(root.getData().blackToPlay);
      assertFalse(root.getVariation(0).orElseThrow().getData().blackToPlay);
      assertTrue(root.getVariation(1).orElseThrow().getData().blackToPlay);
      BoardHistoryList removed = SGFParser.parseSgf(
          "(;SZ[5]AB[aa];AE[aa];W[cc])", true);
      assertTrue(removed.getStart().getData().blackToPlay);
      assertFalse(removed.getStart().next().orElseThrow().getData().blackToPlay);
    }
  }

  @Test
  void legacyEmptyNodeBeforeDummyRemainsReadable() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;SZ[5](;;DD[true])(;W[]C[real]))";
      BoardHistoryList expected = SGFParser.parseSgf("(;SZ[5](;DD[true])(;W[]C[real]))", true);
      assertTreeSemanticsEqual(expected, SGFParser.parseSgf(sgf, true));
      assertTrue(SGFParser.loadFromString(sgf, false));
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      BoardHistoryList branch = SGFParser.parseSgf("(;SZ[5])", true);
      SGFParser.parseBranch(branch, sgf.substring(sgf.indexOf('(', 1)));
      assertTreeSemanticsEqual(expected, branch);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ";AB[aa]AW[ee]"})
  void serializedDummySiblingPreservesRealMoveAndPassAcrossParsers(String setup) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      Board board = Lizzie.board;
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[5]" + setup + ")"));
      if (!setup.isEmpty()) board.nextMove(false);
      board.pass(Stone.BLACK, false, true);
      board.previousMove(false);
      board.getHistory().place(2, 2, Stone.WHITE, true);
      board.getHistory().getData().comment = "real white move";
      board.getHistory().getData().engineName = "KataGo";
      board.getHistory().getData().setPlayouts(123);
      board.getHistory().getData().analysisHeaderSlots = 3;
      board.getHistory().pass(Stone.BLACK);
      BoardHistoryList expected = board.getHistory();
      String saved = SGFParser.saveToString(false);

      for (int round = 0; round < 2; round++) {
        BoardHistoryList detached = SGFParser.parseSgf(saved, true);
        assertSame(expected, board.getHistory(), "detached import leaves the live tree alone");
        assertTreeSemanticsEqual(expected, detached);
        assertDummySiblingAnalysis(detached, !setup.isEmpty());
        assertTrue(detached.getStart().getData().blackToPlay);
        assertTrue(SGFParser.loadFromString(saved, false));
        assertTreeSemanticsEqual(expected, board.getHistory());
        assertDummySiblingAnalysis(board.getHistory(), !setup.isEmpty());
        assertTrue(SGFParser.loadFromStringforedit(saved));
        assertTreeSemanticsEqual(expected, board.getHistory());
        assertDummySiblingAnalysis(board.getHistory(), !setup.isEmpty());
        expected = board.getHistory();
        saved = SGFParser.saveToString(false);
      }

      BoardHistoryList branch = SGFParser.parseSgf("(;SZ[5]" + setup + ")", true);
      if (!setup.isEmpty()) branch.next();
      SGFParser.parseBranch(branch, saved.substring(saved.indexOf('(', 1)));
      assertTreeSemanticsEqual(expected, branch);
    }
  }

  private static void assertDummySiblingAnalysis(BoardHistoryList history, boolean independentSetup) {
    BoardHistoryNode parent = history.getStart();
    if (independentSetup) parent = parent.getVariation(0).orElseThrow();
    BoardData white = parent.getVariation(1).orElseThrow().getData();
    assertEquals("KataGo", white.engineName);
    assertEquals(123, white.getPlayouts());
  }

  @Test
  void atomicAutoSavePreservesDummySiblingsSetupTurnsAndAnalysis() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.enableLizzieCache = true;
      String sgf =
          "(;SZ[5]HA[2]AB[aa][ee]PL[W]KM[0.5]C[root]"
              + "LZOP[KataGo 40 10 2 1 0 rootVisits=10\n"
              + "move C3 visits 10 winrate 6000 pv C3]"
              + "(;DD[true]C[placeholder]LZ[KataGo 45 123 2 1 0 rootVisits=123])"
              + "(;W[bb]C[selected]LZ[KataGo 30 100 3 1 0 rootVisits=100\n"
              + "move D4 visits 50 winrate 7000 pv D4 C4]"
              + ";AE[aa]AB[cc]PL[B]C[setup]LZ[KataGo 35 200 4 1 0 rootVisits=200]"
              + ";B[dd]C[end]LZ[KataGo 20 300 5 1 0 rootVisits=300])"
              + "(;W[]C[pass sibling]LZ[KataGo 25 250 6 1 0 rootVisits=250]))";
      assertTrue(SGFParser.loadFromString(sgf, false));
      BoardHistoryList expected = env.board().getHistory();
      Path saved = tempDirectory.resolve("combined-auto-save.sgf");
      Files.writeString(saved, "(;SZ[5]C[previous complete record])");

      for (int round = 0; round < 2; round++) {
        BoardHistoryList live = env.board().getHistory();
        BoardHistoryNode selected =
            live.getStart().getVariation(1).orElseThrow().next().orElseThrow()
                .next().orElseThrow();
        live.setHead(selected);
        SGFParser.save(env.board(), saved.toString(), true);
        assertSame(live, env.board().getHistory());
        assertSame(selected, live.getCurrentHistoryNode(), "detached save preserves the live cursor");
        assertTrue(Files.readString(saved).contains("AP[KG-next:"));
        assertTrue(SGFParser.load(saved.toString(), false, false));
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        BoardHistoryList reopened = env.board().getHistory();
        assertTreeSemanticsEqual(expected, reopened);
        BoardHistoryNode root = reopened.getStart();
        assertEquals(0.5, reopened.getGameInfo().getKomi(), 0.0001);
        assertEquals(3, root.numberOfChildren());
        assertFalse(root.getData().blackToPlay);
        assertEquals(10, root.getData().getPlayouts());
        BoardData dummy = root.getVariation(0).orElseThrow().getData();
        assertTrue(dummy.dummy);
        assertEquals("placeholder", dummy.comment);
        assertEquals(123, dummy.getPlayouts());
        BoardHistoryNode white = root.getVariation(1).orElseThrow();
        assertEquals(Stone.WHITE, white.getData().lastMoveColor);
        assertFalse(white.getData().dummy);
        assertEquals(100, white.getData().rootVisits);
        assertEquals(List.of("D4", "C4"), white.getData().bestMoves.get(0).variation);
        BoardHistoryNode setup = white.next().orElseThrow();
        assertTrue(setup.getData().isSnapshotNode());
        assertTrue(setup.getData().blackToPlay);
        assertEquals("B", setup.getData().getProperty("PL"));
        assertEquals(Stone.EMPTY, setup.getData().stones[Board.getIndex(0, 0)]);
        assertEquals(Stone.BLACK, setup.getData().stones[Board.getIndex(2, 2)]);
        assertEquals(200, setup.getData().getPlayouts());
        BoardData end = setup.next().orElseThrow().getData();
        assertEquals(Stone.BLACK, end.lastMoveColor);
        assertFalse(end.blackToPlay);
        assertEquals(300, end.getPlayouts());
        BoardData pass = root.getVariation(2).orElseThrow().getData();
        assertTrue(pass.isPassNode());
        assertFalse(pass.dummy);
        assertEquals(Stone.WHITE, pass.lastMoveColor);
        assertEquals(250, pass.getPlayouts());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"W[]", "W[cc]", "B[]", "B[cc]"})
  void dummyPassCannotSupplyInitialTurnEvidence(String action) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;SZ[5];DD[true]" + action + ")";
      BoardHistoryList detached = SGFParser.parseSgf(sgf, true);
      assertTrue(detached.getStart().getData().blackToPlay);
      assertTrue(detached.getStart().getVariation(0).orElseThrow().getData().dummy);
      assertEquals(2, detached.getStart().numberOfChildren());
      BoardData real = detached.getStart().getVariation(1).orElseThrow().getData();
      assertFalse(real.dummy);
      assertEquals(action.startsWith("B") ? Stone.BLACK : Stone.WHITE, real.lastMoveColor);
      assertEquals(action.endsWith("[]") ? BoardNodeKind.PASS : BoardNodeKind.MOVE,
          real.getNodeKind());
      assertEquals(1, real.moveNumber);
      assertTrue(SGFParser.loadFromString(sgf, false));
      assertTreeSemanticsEqual(detached, Lizzie.board.getHistory());
      assertTrue(SGFParser.loadFromStringforedit(sgf));
      assertTreeSemanticsEqual(detached, Lizzie.board.getHistory());
      BoardHistoryList branch = SGFParser.parseSgf("(;SZ[5])", true);
      SGFParser.parseBranch(branch, ";DD[true]" + action);
      assertTreeSemanticsEqual(detached, branch);
      for (int round = 0; round < 2; round++) {
        BoardHistoryList reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
        assertTreeSemanticsEqual(detached, reopened);
        Lizzie.board.setHistory(reopened);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"W[cc], LZ, false", "W[], LZ, false", "B[cc], LZOP, false",
      "B[], LZOP, false", "W[cc], LZ, true", "W[], LZ, true",
      "B[cc], LZOP, true", "B[], LZOP, true"})
  void sameNodeDummyPayloadBelongsToRealActionRegardlessOfPropertyOrder(
      String action, String analysisTag, boolean rootNode) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.extraMode = featurecat.lizzie.ExtraMode.Double_Engine;
      String payload = "C[note]LB[aa:A]" + analysisTag
          + "[KataGo 45 12.3k 2.5 1.2 0 rootVisits=12345\n"
          + "move D4 visits 321 winrate 5500 pv D4]" + analysisTag + "2"
          + "[Second 55 23.5k -2.5 1.3 0 rootVisits=23456\n"
          + "move E5 visits 432 winrate 4500 pv E5]";
      for (String node : List.of("DD[true]" + payload + action,
          payload + "DD[true]" + action, "DD[true]" + action + payload)) {
        String sgf = "(;SZ[5]" + (rootNode ? "" : ";") + node + ")";
        for (String entry : List.of("detached", "live", "edit", "branch", "file")) {
          BoardHistoryList history;
          if (entry.equals("detached")) {
            history = SGFParser.parseSgf(sgf, true);
          } else if (entry.equals("branch")) {
            history = SGFParser.parseSgf("(;SZ[5])", true);
            SGFParser.parseBranch(history, ";" + node);
          } else {
            if (entry.equals("live")) assertTrue(SGFParser.loadFromString(sgf, false));
            else if (entry.equals("edit")) assertTrue(SGFParser.loadFromStringforedit(sgf));
            else {
              Path input = tempDirectory.resolve("dummy-payload.sgf");
              Files.writeString(input, sgf);
              assertTrue(SGFParser.load(input.toString(), false, false));
              javax.swing.SwingUtilities.invokeAndWait(() -> {});
            }
            history = Lizzie.board.getHistory();
          }
          assertSameNodeDummyPayload(history, action, entry + ": " + node);
          Lizzie.board.setHistory(history);
          for (int round = 0; round < 2; round++) {
            Path saved = tempDirectory.resolve("dummy-payload-saved.sgf");
            Files.writeString(saved, SGFParser.saveToString(false));
            assertTrue(SGFParser.load(saved.toString(), false, false));
            javax.swing.SwingUtilities.invokeAndWait(() -> {});
            assertSameNodeDummyPayload(Lizzie.board.getHistory(), action,
                entry + " reopen " + round + ": " + node);
          }
        }
      }
    }
  }

  private static void assertSameNodeDummyPayload(
      BoardHistoryList history, String action, String context) {
    BoardHistoryNode root = history.getStart();
    assertEquals("", root.getData().comment, context);
    assertNull(root.getData().getProperty("LB"), context);
    assertEquals(0, root.getData().getPlayouts(), context);
    assertEquals(0, root.getData().getPlayouts2(), context);
    assertEquals(2, root.numberOfChildren(), context);
    BoardHistoryNode dummy = root.getVariation(0).orElseThrow();
    assertTrue(dummy.getData().dummy, context);
    assertEquals(0, dummy.numberOfChildren(), context);
    assertEquals("", dummy.getData().comment, context);
    assertNull(dummy.getData().getProperty("LB"), context);
    assertEquals(0, dummy.getData().getPlayouts(), context);
    assertEquals(0, dummy.getData().getPlayouts2(), context);
    assertTrue(dummy.getData().bestMoves.isEmpty(), context);
    assertTrue(dummy.getData().bestMoves2.isEmpty(), context);
    BoardData real = root.getVariation(1).orElseThrow().getData();
    assertFalse(real.dummy, context);
    assertEquals(action.endsWith("[]") ? BoardNodeKind.PASS : BoardNodeKind.MOVE,
        real.getNodeKind(), context);
    assertEquals(action.startsWith("B") ? Stone.BLACK : Stone.WHITE, real.lastMoveColor, context);
    assertEquals(1, real.moveNumber, context);
    assertEquals("note", real.comment, context);
    assertEquals("aa:A", real.getProperty("LB"), context);
    assertEquals(12345, real.getPlayouts(), context);
    assertEquals(23456, real.getPlayouts2(), context);
    assertEquals("KataGo", real.engineName, context);
    assertEquals("Second", real.engineName2, context);
    assertEquals(321, real.bestMoves.get(0).playouts, context);
    assertEquals(List.of("D4"), real.bestMoves.get(0).variation, context);
    assertEquals(432, real.bestMoves2.get(0).playouts, context);
    assertEquals(List.of("E5"), real.bestMoves2.get(0).variation, context);
  }

  @ParameterizedTest
  @CsvSource({"true, false", "true, true", "false, false", "false, true"})
  void rootPayloadScanRespectsEscapesSetupAndNodeBoundaries(
      boolean sameNodeDummy, boolean setup) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.extraMode = featurecat.lizzie.ExtraMode.Double_Engine;
      String comment = "note];(;DD[true]W[cc])\\tail";
      String sgf = "(;SZ[5]" + (setup ? "AB[ee]PL[B]" : "")
          + "C[note\\];(;DD[true\\]W[cc\\])\\\\tail]LB[aa:A]"
          + "LZ[KataGo 45 123]LZ2[Second 55 234]"
          + (sameNodeDummy ? "" : ";") + "DD[true]W[cc])";
      for (String entry : List.of("detached", "live", "edit", "file")) {
        if (entry.equals("detached")) Lizzie.board.setHistory(SGFParser.parseSgf(sgf, true));
        else if (entry.equals("live")) assertTrue(SGFParser.loadFromString(sgf, false));
        else if (entry.equals("edit")) assertTrue(SGFParser.loadFromStringforedit(sgf));
        else {
          Path input = tempDirectory.resolve("escaped-root.sgf");
          Files.writeString(input, sgf);
          assertTrue(SGFParser.load(input.toString(), false, false));
          javax.swing.SwingUtilities.invokeAndWait(() -> {});
        }
        for (int round = 0; round < 3; round++) {
          BoardHistoryNode root = Lizzie.board.getHistory().getStart();
          assertEquals(2, root.numberOfChildren(), entry);
          assertTrue(root.getData().isSnapshotNode());
          assertEquals(0, root.getData().moveNumber);
          assertTrue(root.getData().blackToPlay);
          assertEquals(setup ? Stone.BLACK : Stone.EMPTY,
              root.getData().stones[Board.getIndex(4, 4)]);
          BoardData dummy = root.getVariation(0).orElseThrow().getData();
          assertTrue(dummy.dummy);
          BoardData real = root.getVariation(1).orElseThrow().getData();
          assertEquals(Stone.WHITE, real.lastMoveColor);
          assertTrue(real.isMoveNode());
          assertEquals(1, real.moveNumber);
          BoardData owner = sameNodeDummy ? real : root.getData();
          BoardData other = sameNodeDummy ? root.getData() : real;
          assertEquals(comment, owner.comment, entry);
          assertEquals("aa:A", owner.getProperty("LB"), entry);
          assertEquals(123, owner.getPlayouts(), entry);
          assertEquals(234, owner.getPlayouts2(), entry);
          for (BoardData empty : List.of(dummy, other)) {
            assertEquals("", empty.comment, entry);
            assertNull(empty.getProperty("LB"), entry);
            assertEquals(0, empty.getPlayouts(), entry);
            assertEquals(0, empty.getPlayouts2(), entry);
          }
          if (round < 2) {
            assertTrue(SGFParser.loadFromString(SGFParser.saveToString(false), false));
          }
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"LZ", "LZOP"})
  void standaloneDummyKeepsPayloadAcrossTwoSavedFileReopens(String analysisTag) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.extraMode = featurecat.lizzie.ExtraMode.Double_Engine;
      String sgf = "(;SZ[5]C[parent]LB[bb:P](;DD[true]C[placeholder]LB[aa:A]"
          + analysisTag + "[KataGo 45 123]" + analysisTag + "2[Second 55 234])"
          + "(;W[]C[sibling]LB[cc:S]))";
      assertTrue(SGFParser.loadFromString(sgf, false));
      for (int round = 0; round < 3; round++) {
        BoardHistoryNode root = Lizzie.board.getHistory().getStart();
        assertEquals("parent", root.getData().comment);
        assertEquals("bb:P", root.getData().getProperty("LB"));
        assertEquals(0, root.getData().getPlayouts());
        assertEquals(0, root.getData().getPlayouts2());
        assertEquals(2, root.numberOfChildren());
        BoardData dummy = root.getVariation(0).orElseThrow().getData();
        assertTrue(dummy.dummy);
        assertEquals("placeholder", dummy.comment);
        assertEquals("aa:A", dummy.getProperty("LB"));
        assertEquals(123, dummy.getPlayouts());
        assertEquals(234, dummy.getPlayouts2());
        assertEquals("KataGo", dummy.engineName);
        assertEquals("Second", dummy.engineName2);
        BoardData sibling = root.getVariation(1).orElseThrow().getData();
        assertFalse(sibling.dummy);
        assertTrue(sibling.isPassNode());
        assertEquals(Stone.WHITE, sibling.lastMoveColor);
        assertEquals(1, sibling.moveNumber);
        assertEquals("sibling", sibling.comment);
        assertEquals("cc:S", sibling.getProperty("LB"));
        assertEquals(0, sibling.getPlayouts());
        assertEquals(0, sibling.getPlayouts2());
        if (round < 2) {
          Path saved = tempDirectory.resolve("standalone-dummy.sgf");
          Files.writeString(saved, SGFParser.saveToString(false));
          assertTrue(SGFParser.load(saved.toString(), false, false));
          javax.swing.SwingUtilities.invokeAndWait(() -> {});
        }
      }
    }
  }

  @Test
  void dummyPayloadBufferStopsAtNodeAndVariationBoundaries() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String branches = "(;DD[true]C[placeholder]LZ[KataGo 45 123])"
          + "(;DD[true]C[real]LZ[KataGo 55 345]W[cc];B[aa]C[next])"
          + "(;W[dd]C[side])";
      String sgf = "(;SZ[5]" + branches + ")";
      for (String entry : List.of("detached", "live", "edit", "branch")) {
        BoardHistoryList history;
        if (entry.equals("detached")) history = SGFParser.parseSgf(sgf, true);
        else if (entry.equals("branch")) {
          history = SGFParser.parseSgf("(;SZ[5])", true);
          SGFParser.parseBranch(history, sgf.substring(sgf.indexOf("(;DD")));
        } else {
          if (entry.equals("live")) assertTrue(SGFParser.loadFromString(sgf, false));
          else assertTrue(SGFParser.loadFromStringforedit(sgf));
          history = Lizzie.board.getHistory();
        }
        BoardHistoryNode root = history.getStart();
        assertEquals(4, root.numberOfChildren(), entry);
        BoardData standaloneDummy = root.getVariation(0).orElseThrow().getData();
        assertTrue(standaloneDummy.dummy);
        assertEquals("placeholder", standaloneDummy.comment);
        assertEquals(123, standaloneDummy.getPlayouts());
        BoardData splitDummy = root.getVariation(1).orElseThrow().getData();
        assertTrue(splitDummy.dummy);
        assertEquals("", splitDummy.comment);
        assertEquals(0, splitDummy.getPlayouts());
        BoardHistoryNode real = root.getVariation(2).orElseThrow();
        assertEquals("real", real.getData().comment);
        assertEquals(345, real.getData().getPlayouts());
        assertEquals("next", real.next().orElseThrow().getData().comment);
        assertEquals(0, real.next().orElseThrow().getData().getPlayouts());
        BoardData side = root.getVariation(3).orElseThrow().getData();
        assertFalse(side.dummy);
        assertEquals("side", side.comment);
        assertEquals(0, side.getPlayouts());
      }
    }
  }

  @Test
  void completedHandicapDefaultDoesNotRequireEngineRestoreEligibility() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList staged = SGFParser.parseSgf("(;SZ[5]HA[2];AB[aa];AB[ee])", true);
      BoardHistoryNode partial = staged.getStart().next().orElseThrow();
      BoardHistoryNode complete = partial.next().orElseThrow();
      assertTrue(partial.getData().blackToPlay);
      assertFalse(complete.getData().blackToPlay);
      assertFalse(InitialHandicapSetup.isInitialHandicap(complete, 2, SIZE, SIZE));
      BoardHistoryList invalidPl = SGFParser.parseSgf(
          "(;SZ[5]HA[2]PL[invalid]AB[aa][ee])", true);
      assertFalse(invalidPl.getStart().getData().blackToPlay);
    }
  }

  @ParameterizedTest
  @CsvSource({"file, true", "file, false", "string, true", "string, false"})
  void handicapImportPreservesSavedAnalysisUntilNewStreamExceedsItsVisits(
      String entrypoint, boolean readKomi) throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.readKomi = readKomi;
      Lizzie.config.enableLizzieCache = true;
      String sgf =
          "(;SZ[5]HA[2]AB[aa][ee]PL[W]KM[0.5]"
              + "LZOP[b11 99.8 392 -18.1 13.6 0 rootVisits=392\n"
              + "move C3 visits 392 winrate 20 scoreMean -18.1 pv C3]"
              + ";W[bb];B[cc]LZ[b11 99.8 102k -18.1 13.9 0 rootVisits=101709\n"
              + "move D4 visits 2638 winrate 20 scoreMean -18.1 pv D4 C4])";
      if (entrypoint.equals("file")) {
        Path input = tempDirectory.resolve("handicap-analysis.sgf");
        Files.writeString(input, sgf);
        assertTrue(SGFParser.load(input.toString(), false, false));
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
      } else {
        assertTrue(SGFParser.loadFromString(sgf, false));
      }
      BoardHistoryList history = env.board().getHistory();
      assertEquals(0.5, history.getGameInfo().getKomi(), 0.0001);
      assertEquals(392, history.getStart().getData().getPlayouts());
      assertTrue(env.board().nextMove(false));
      assertTrue(env.board().nextMove(false));
      BoardData data = env.board().getData();
      assertEquals(2, data.moveNumber);
      assertEquals(101709, data.getPlayouts());
      assertEquals(101709, data.rootVisits);
      assertEquals("b11", data.engineName);
      assertEquals(0.2, data.winrate, 0.0001);
      assertEquals(-18.1, data.scoreMean, 0.0001);
      assertEquals(List.of("D4", "C4"), data.bestMoves.get(0).variation);

      BoardHistoryList saved = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      assertEquals(101709,
          saved.getStart().next().orElseThrow().next().orElseThrow().getData().getPlayouts());

      MoveData incoming = new MoveData();
      incoming.coordinate = "C4";
      incoming.isKataData = true;
      incoming.winrate = 25;
      incoming.scoreMean = -5;
      Object newStream = new Object();
      for (int visits : new int[] {1000, 101709, 101710}) {
        incoming.playouts = visits;
        BoardData.AnalysisAdoption adoption = data.adoptOrdinaryAnalysis(
            new ArrayList<>(List.of(incoming)), "b11", Lizzie.leelaz, visits, visits,
            null, newStream, false, false);
        boolean deeper = visits > 101709;
        assertEquals(deeper ? BoardData.AnalysisAdoption.FULL : BoardData.AnalysisAdoption.REJECTED,
            adoption);
        assertEquals(deeper ? visits : 101709, data.getPlayouts());
        assertEquals(deeper ? 25 : 0.2, data.winrate, 0.0001);
        assertEquals(deeper ? -5 : -18.1, data.scoreMean, 0.0001);
        assertEquals(deeper ? "C4" : "D4", data.bestMoves.get(0).coordinate);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"\n", "\\n", "\\r\\n"})
  void detachedAndLiveImportsKeepResultSeparateFromComments(String newline) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String sgf = "(;SZ[5]RE[B+R]" + newline + ";B[aa](;W[bb])(;W[cc]))";
      BoardHistoryList live = Lizzie.board.getHistory();
      live.getGameInfo().setResult("W+R");
      RulesLayerTestHarness.TrackingFrame frame =
          (RulesLayerTestHarness.TrackingFrame) Lizzie.frame;
      int publications = frame.resultPublications;
      var titleField = featurecat.lizzie.gui.LizzieFrame.class.getDeclaredField("resultTitle");
      titleField.setAccessible(true);
      Object title = titleField.get(frame);
      BoardHistoryList detached = SGFParser.parseSgf(sgf, true);
      assertSame(live, Lizzie.board.getHistory());
      assertEquals("W+R", live.getGameInfo().getResult());
      assertEquals(title, titleField.get(frame));
      assertEquals(publications, frame.resultPublications);
      assertTrue(SGFParser.loadFromString(sgf, false));
      assertTreeSemanticsEqual(Lizzie.board.getHistory(), detached);
      assertEquals("B+R", detached.getGameInfo().getResult());
      Lizzie.board.setHistory(detached);
      assertTrue(SGFParser.loadFromString(SGFParser.saveToString(false), false));
      assertEquals("B+R", Lizzie.board.getHistory().getGameInfo().getResult());
      assertTreeSemanticsEqual(detached, Lizzie.board.getHistory());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "(;SZ[5]\\r;B[aa])", "(;SZ[5]\\\\n;B[aa])",
      "(;SZ[5]K\\nM[6.5];B[aa])", "(;SZ[5]K\\n\\nM[6.5];B[aa])",
      "(;SZ[5]\\n;B[aa](;W[bb])", "(;SZ[5]\\n;B[aa]C[unfinished)",
      "(;SZ[5]\\n;B[aa])\\n(;SZ[5]"
  })
  void ambiguousStructuralEscapesCannotReplaceLoadedHistory(String invalid) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertTrue(SGFParser.loadFromString("(;SZ[5];B[cc])", false));
      BoardHistoryList original = Lizzie.board.getHistory();
      BoardHistoryNode current = original.getCurrentHistoryNode();
      assertNull(SGFParser.parseSgf(invalid, true));
      assertFalse(SGFParser.loadFromString(invalid, false));
      assertSame(original, Lizzie.board.getHistory());
      assertFalse(SGFParser.loadFromStringforedit(invalid));
      assertSame(original, Lizzie.board.getHistory());
      assertSame(current, original.getCurrentHistoryNode());
      Path file = tempDirectory.resolve("ambiguous.sgf");
      Files.writeString(file, invalid);
      assertFalse(SGFParser.load(file.toString(), false, false));
      assertSame(original, Lizzie.board.getHistory());
      assertSame(current, original.getCurrentHistoryNode());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"\\n", "\\r\\n"})
  void structuralNewlinesPreserveMovesBranchesAndPropertyValues(String newline) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String normal =
          "(;SZ[5]\nKM[6.5]XX[keep\\\\n]C[中文 \\] \\\\ slash\nsecond line]"
              + "\n;B[aa]\n(;W[bb]C[main];B[cc])\n(;W[dd]C[variation];B[ee]))";
      String escaped = normal.replace("\n;", newline + ";")
          .replace("\nKM", newline + "KM").replace("\n(", newline + "(");
      BoardHistoryList expected = SGFParser.parseSgf(normal, true);
      BoardHistoryList live = Lizzie.board.getHistory();
      BoardHistoryList actual = SGFParser.parseSgf(escaped, true);
      assertSame(live, Lizzie.board.getHistory());
      assertTreeSemanticsEqual(expected, actual);
      assertEquals(expected.getStart().getData().getProperty("XX"),
          actual.getStart().getData().getProperty("XX"));
      assertEquals(List.of("BLACK 0,0", "WHITE 1,1", "BLACK 2,2"), mainlineMoves(actual));
      assertTrue(SGFParser.loadFromString(escaped, false));
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      assertTrue(SGFParser.loadFromStringforedit(escaped));
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      Path input = tempDirectory.resolve("escaped.sgf");
      Files.writeString(input, escaped);
      assertTrue(SGFParser.load(input.toString(), false, false));
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      assertEquals(escaped, Files.readString(input));
      Path saved = tempDirectory.resolve("saved.sgf");
      Files.writeString(saved, SGFParser.saveToString(false));
      assertTrue(SGFParser.load(saved.toString(), false, false));
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      assertTreeSemanticsEqual(expected, SGFParser.parseSgf(SGFParser.saveToString(false), true));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"LZ", "LZOP", "LZ2", "LZOP2"})
  void exactRootAndSparseCandidateMetricsSurviveAdoptAndRepeatedSave(String tag) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      boolean secondary = tag.endsWith("2");
      String sgf = "(;SZ[5]" + tag
          + "[KataGo 45 12.3k 2.5 1.2 0 rootVisits=12345\n"
          + "move C3 visits 50000 winrate 5500 order 10 edgeVisits 0 pv C3 D4])";
      for (int round = 0; round < 3; round++) {
        BoardHistoryList history = SGFParser.parseSgf(sgf, true);
        Lizzie.board.setHistory(history);
        BoardData data = history.getStart().getData();
        assertEquals(12345, secondary ? data.getPlayouts2() : data.getPlayouts());
        assertEquals(12345, secondary ? data.rootVisits2 : data.rootVisits);
        var move = (secondary ? data.bestMoves2 : data.bestMoves).get(0);
        assertEquals(50000, move.playouts);
        assertEquals(10, move.order);
        assertEquals(0, move.edgeVisits);
        assertEquals(List.of("C3", "D4"), move.variation);
        BoardData copy = data.clone();
        assertEquals(12345, secondary ? copy.rootVisits2 : copy.rootVisits);
        sgf = SGFParser.saveToString(false);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"0,0", "12345,12345", "000123,123", "2147483647,2147483647",
      "12.3k,12300", "1.25M,1250000", "'1,234',1234", "+25,25", "-25,0",
      "12.6,13", "visits:123,123", "invalid,0", "１２３,0",
      // Preserve the existing overflow fallback in this performance-only change.
      "2147483648,-2147483648"})
  void analysisNumbersKeepIntegerAndLegacyImportSemantics(String text, int expected)
      throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      for (String tag : List.of("LZ", "LZOP", "LZ2", "LZOP2")) {
        boolean secondary = tag.endsWith("2");
        BoardData header = SGFParser.parseSgf(
            "(;SZ[5]" + tag + "[KataGo 45 " + text + "])", true).getStart().getData();
        assertEquals(expected, secondary ? header.getPlayouts2() : header.getPlayouts(), tag);
        BoardData data = SGFParser.parseSgf("(;SZ[5]" + tag
            + "[KataGo 45 100\nmove C3 visits " + text + " winrate " + text
            + " pv C3 D4])", true).getStart().getData();
        MoveData move = (secondary ? data.bestMoves2 : data.bestMoves).get(0);
        assertEquals(expected, move.playouts, tag);
        assertEquals(expected / 100.0, move.winrate, tag);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"LZ", "LZOP", "LZ2", "LZOP2"})
  void analysisWhitespaceKeepsCandidatesPvVisitsAndOwnership(String tag) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      Lizzie.config.limitMaxSuggestion = 0;
      Lizzie.config.limitBranchLength = 2;
      boolean secondary = tag.endsWith("2");
      BoardData data = SGFParser.parseSgf("(;SZ[5]" + tag
          + "[KataGo\t45   100\t2.5 1.2 0\n"
          + "move\tC3   visits\t100\fwinrate\t5500 prior\u000B1000 pv C3\tD4 E5 pvVisits 100\t90 80"
          + " info move D4 visits 50 winrate 4500 pv D4 C3"
          + " ownership\t0.25  -0.5\t1.0 trailing])", true).getStart().getData();
      List<MoveData> moves = secondary ? data.bestMoves2 : data.bestMoves;
      assertEquals(2, moves.size());
      assertEquals("C3", moves.get(0).coordinate);
      assertEquals(100, moves.get(0).playouts);
      assertEquals(55, moves.get(0).winrate);
      assertEquals(10, moves.get(0).policy);
      assertEquals(1.2, moves.get(0).scoreStdev);
      assertEquals(List.of("C3", "D4"), moves.get(0).variation);
      assertEquals(List.of("100", "90", "80"), moves.get(0).pvVisits);
      assertEquals("D4", moves.get(1).coordinate);
      assertEquals(50, moves.get(1).playouts);
      assertEquals(List.of(0.25, -0.5, 1.0), secondary ? data.estimateArray2 : data.estimateArray);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "\t", "\r\n", "\f", "\u000B", " \t\n\r\f\u000B"})
  void branchSuffixWhitespacePreservesBothVariationsAcrossEntryPoints(String gap) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String branches = "(;W[bb]C[first])(;W[cc]C[second])" + gap + ")";
      String sgf = "(;SZ[5];B[aa]" + branches;
      BoardHistoryList expected = SGFParser.parseSgf(sgf, true);
      BoardHistoryNode fork = expected.getStart().next().orElseThrow();
      assertEquals(2, fork.numberOfChildren());
      assertEquals("first", fork.getVariation(0).orElseThrow().getData().comment);
      assertEquals("second", fork.getVariation(1).orElseThrow().getData().comment);
      assertTrue(SGFParser.loadFromString(sgf, false));
      assertTreeSemanticsEqual(expected, Lizzie.board.getHistory());
      BoardHistoryList imported = SGFParser.parseSgf("(;SZ[5];B[aa])", true);
      imported.setHead(imported.getEnd());
      SGFParser.parseBranch(imported, branches);
      assertTreeSemanticsEqual(expected, imported);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"LZ", "LZOP", "LZ2", "LZOP2"})
  void headerOnlyExactRootAndDowngradedLegacyRemainDistinct(String tag) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      boolean secondary = tag.endsWith("2");
      String sgf = "(;SZ[5]" + tag + "[KataGo 45 12.3k 2.5 1.2 0 rootVisits=12345])";
      for (int round = 0; round < 2; round++) {
        BoardHistoryList history = SGFParser.parseSgf(sgf, true);
        Lizzie.board.setHistory(history);
        BoardData data = history.getStart().getData();
        assertEquals(12345, secondary ? data.getPlayouts2() : data.getPlayouts());
        assertEquals(12345, secondary ? data.rootVisits2 : data.rootVisits);
        sgf = SGFParser.saveToString(false);
      }
      BoardData legacy = SGFParser.parseSgf(
          "(;SZ[5]" + tag + "[KataGo 45 12k 2.5 1.2 0])", true).getStart().getData();
      assertEquals(12000, secondary ? legacy.getPlayouts2() : legacy.getPlayouts());
      assertEquals(-1, secondary ? legacy.rootVisits2 : legacy.rootVisits);
    }
  }

  @Test
  void mainlineMovesPreserveOrderColorAndBoard() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history =
          SGFParser.parseSgf("(;SZ[5];B[ba];W[cc];B[de];W[ee])", true);

      assertEquals(List.of("BLACK 1,0", "WHITE 2,2", "BLACK 3,4", "WHITE 4,4"), mainlineMoves(history));
      BoardHistoryNode end = history.getEnd();
      assertEquals(Stone.BLACK, end.getData().stones[Board.getIndex(1, 0)]);
      assertEquals(Stone.WHITE, end.getData().stones[Board.getIndex(2, 2)]);
      assertEquals(4, end.getData().moveNumber);
      assertTrue(end.getData().blackToPlay);
    }
  }

  @Test
  void variationsKeepParentChildStructureAndDistinctBoards() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history =
          SGFParser.parseSgf("(;SZ[5];B[aa](;W[bb];B[cc])(;W[dd];B[ee]))", true);

      BoardHistoryNode root = history.getStart();
      BoardHistoryNode black = root.next().orElseThrow();
      assertEquals(2, black.numberOfChildren());
      BoardHistoryNode mainWhite = black.getVariation(0).orElseThrow();
      BoardHistoryNode varWhite = black.getVariation(1).orElseThrow();
      assertTrue(RulesLayerTestHarness.sameLastMove(mainWhite.getData(), 1, 1));
      assertTrue(RulesLayerTestHarness.sameLastMove(varWhite.getData(), 3, 3));
      assertSame(black, mainWhite.previous().orElseThrow());
      assertSame(black, varWhite.previous().orElseThrow());
      assertEquals(Stone.WHITE, mainWhite.getData().stones[Board.getIndex(1, 1)]);
      assertEquals(Stone.EMPTY, mainWhite.getData().stones[Board.getIndex(3, 3)]);
      assertEquals(Stone.WHITE, varWhite.getData().stones[Board.getIndex(3, 3)]);
      assertEquals(Stone.EMPTY, varWhite.getData().stones[Board.getIndex(1, 1)]);
      assertEquals(List.of("BLACK 0,0", "WHITE 1,1", "BLACK 2,2"), mainlineMoves(history));
    }
  }

  @Test
  void abAwAndPlApplyAsRootSetupNotAsMoves() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history =
          SGFParser.parseSgf("(;SZ[5]AB[aa][ee]AW[cc]PL[W])", true);

      BoardHistoryNode root = history.getStart();
      assertEquals(0, root.numberOfChildren());
      assertEquals(0, root.getData().moveNumber);
      assertEquals(Stone.BLACK, root.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(Stone.BLACK, root.getData().stones[Board.getIndex(4, 4)]);
      assertEquals(Stone.WHITE, root.getData().stones[Board.getIndex(2, 2)]);
      assertFalse(root.getData().blackToPlay);
      assertTrue(root.getData().getProperties().containsKey("AB"));
      assertTrue(root.getData().getProperties().containsKey("AW"));
    }
  }

  @Test
  void komiIsAppliedWhenParseSgfFirstFlagIsTrue() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList withKomi = SGFParser.parseSgf("(;SZ[5]KM[6.5];B[aa])", true);
      assertEquals(6.5, withKomi.getGameInfo().getKomi(), 0.0001);

      BoardHistoryList withoutFirstFlag = SGFParser.parseSgf("(;SZ[5]KM[6.5];B[aa])", false);
      assertEquals(
          7.5,
          withoutFirstFlag.getGameInfo().getKomi(),
          0.0001,
          "parseSgf(..., false) currently skips applying the KM tag to GameInfo.");
    }
  }

  @Test
  void handicapPropertySetsGameInfoAndWhiteToPlayOnAbSetup() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history =
          SGFParser.parseSgf("(;SZ[5]HA[2]AB[aa][ee];W[cc])", true);

      assertEquals(2, history.getGameInfo().getHandicap());
      BoardHistoryNode root = history.getStart();
      assertFalse(root.getData().blackToPlay, "handicap AB without PL should leave White to play.");
      assertEquals(Stone.BLACK, root.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(Stone.BLACK, root.getData().stones[Board.getIndex(4, 4)]);
      assertEquals(1, root.numberOfChildren());
      assertEquals(Stone.WHITE, root.next().orElseThrow().getData().lastMoveColor);
    }
  }

  @Test
  void passIsEmptyMoveValueAndDoesNotChangeStones() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[5];B[cc];W[];B[aa])", true);

      BoardHistoryNode pass = history.getStart().next().orElseThrow().next().orElseThrow();
      assertTrue(pass.getData().isPassNode());
      assertEquals(Stone.WHITE, pass.getData().lastMoveColor);
      assertEquals(Stone.BLACK, pass.getData().stones[Board.getIndex(2, 2)]);
      assertEquals(Stone.EMPTY, pass.getData().stones[Board.getIndex(0, 0)]);
      BoardHistoryNode afterPass = pass.next().orElseThrow();
      assertEquals(Stone.BLACK, afterPass.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(3, afterPass.getData().moveNumber);
    }
  }

  @Test
  void commentsSupportChineseUnicodeEscapedBracketBackslashAndMultiline() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      String sgf =
          "(;SZ[5]C[根注释：中文 and \\] and \\\\ slash\nsecond line];B[aa]C[move \\] and κ])";
      BoardHistoryList history = SGFParser.parseSgf(sgf, true);

      assertEquals(
          "根注释：中文 and ] and \\ slash\nsecond line",
          history.getStart().getData().comment);
      assertEquals(
          "move ] and κ",
          history.getStart().next().orElseThrow().getData().comment);
    }
  }

  @Test
  void unknownNonCriticalPropertiesAreKeptOnTheModel() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history =
          SGFParser.parseSgf("(;SZ[5]XX[keep-me]GN[Friendly];B[aa]LB[aa:A])", true);

      assertEquals("keep-me", history.getStart().getData().getProperty("XX"));
      assertEquals("Friendly", history.getStart().getData().getProperty("GN"));
      assertEquals("aa:A", history.getStart().next().orElseThrow().getData().getProperty("LB"));
    }
  }

  @Test
  void tolerantPrefixSuffixAndOptionalRootSemicolonStillParse() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList wrapped =
          SGFParser.parseSgf("junk before\n(;SZ[5];B[aa]) trailing", true);
      assertNotNull(wrapped);
      assertEquals(List.of("BLACK 0,0"), mainlineMoves(wrapped));

      BoardHistoryList optionalSemicolon = SGFParser.parseSgf("(SZ[5];B[bb])", true);
      assertNotNull(optionalSemicolon);
      assertEquals(List.of("BLACK 1,1"), mainlineMoves(optionalSemicolon));
    }
  }

  @Test
  void emptyAndNonSgfStringsParseWithoutThrowing() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      assertDoesNotThrow(() -> SGFParser.parseSgf("", true));
      assertNull(SGFParser.parseSgf("", true));
      assertDoesNotThrow(() -> SGFParser.parseSgf("not sgf", true));
      assertFalse(SGFParser.isSGF("not sgf"));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "not sgf",
        "(",
        ")",
        ";",
        "B[aa]",
        "(;SZ[5];B[",
        "(;SZ[5];B[aa]"
      })
  void incompleteOrNonSgfInputIsHandledWithoutThrowing(String raw) throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList parsed = assertDoesNotThrow(() -> SGFParser.parseSgf(raw, true));
      if (parsed != null) {
        assertTrue(
            parsed.getStart() != null,
            "a parsed tree should have a root even when the input is nonstandard.");
      }
    }
  }

  @Test
  void invalidCoordinatesAreDroppedRatherThanThrown() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history =
          assertDoesNotThrow(() -> SGFParser.parseSgf("(;SZ[5];B[zz];W[aa])", true));
      assertNotNull(history);
      // Current behavior: off-board B[zz] is ignored, so White's move becomes the first child.
      assertEquals(List.of("WHITE 0,0"), mainlineMoves(history));
    }
  }

  @Test
  void parseAppliesCapturesAndMoveNumbers() throws Exception {
    try (RulesLayerTestHarness ignored = RulesLayerTestHarness.open(SIZE)) {
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[5];B[ba];W[aa];B[ab])", true);
      BoardHistoryNode capture = history.getEnd();
      assertEquals(Stone.EMPTY, capture.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(1, capture.getData().blackCaptures);
      assertEquals(3, capture.getData().moveNumber);
    }
  }

  @Test
  void representativeSemanticRoundTripPreservesTreeSetupAndText() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(SIZE)) {
      String source =
          "(;SZ[5]KM[6.5]HA[2]PL[W]AB[ee]AW[ce]"
              + "C[根注释：中文 and \\] and \\\\ slash\nsecond line]"
              + "XX[keep-me]"
              + ";W[ba]C[white approach]"
              + ";B[aa]"
              + ";W[ab]C[captures the corner]"
              + ";B[]C[black pass]"
              + ";W[cc]"
              + "(;B[cd]C[mainline]"
              + ";W[dc])"
              + "(;B[db]C[branch unicode κ]))";

      BoardHistoryList first = SGFParser.parseSgf(source, true);
      assertNotNull(first);
      Lizzie.board.setHistory(first);
      String written = SGFParser.saveToString(false);
      BoardHistoryList second = SGFParser.parseSgf(written, true);
      assertNotNull(second);

      assertTreeSemanticsEqual(first, second);
      assertFalse(
          written.equals(source),
          "round-trip is allowed to change whitespace, property order, and wrappers.");
    }
  }

  @Test
  void livePlayCaptureVariationAndCommentRoundTrip() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(SIZE)) {
      Board board = env.board();
      board.getHistory().getGameInfo().setKomiNoMenu(0.5);
      board.setupPlaceStone(4, 4, Stone.BLACK);
      board.setupSetSideToPlay(true);
      board.getHistory().getStart().getData().comment = "live root 中文";

      board.place(1, 0, Stone.BLACK);
      board.place(0, 0, Stone.WHITE);
      board.place(0, 1, Stone.BLACK);
      env.current().getData().comment = "captured with ] and \\";
      BoardHistoryNode capture = env.current();
      board.pass(Stone.WHITE);
      board.previousMove(false);
      board.place(2, 2, Stone.WHITE, true);
      env.current().getData().comment = "variation";

      String written = SGFParser.saveToString(false);
      BoardHistoryList roundTrip = SGFParser.parseSgf(written, true);
      assertNotNull(roundTrip);

      assertEquals(0.5, roundTrip.getGameInfo().getKomi(), 0.0001);
      assertEquals(Stone.BLACK, roundTrip.getStart().getData().stones[Board.getIndex(4, 4)]);
      assertTrue(roundTrip.getStart().getData().comment.contains("live root 中文"));

      BoardHistoryNode rtCapture = findCaptureNode(roundTrip.getStart());
      assertNotNull(rtCapture);
      assertEquals(1, rtCapture.getData().blackCaptures);
      assertEquals(Stone.EMPTY, rtCapture.getData().stones[Board.getIndex(0, 0)]);
      assertTrue(rtCapture.getData().comment.contains("captured with ] and \\"));
      assertEquals(2, capture.numberOfChildren());
      assertEquals(2, rtCapture.numberOfChildren());
    }
  }

  @Test
  void foxStandaloneHandicapNormalizesToWhiteToPlayAndPreservesRoundTrip() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(19)) {
      String source = "(;SZ[19]HA[7]KM[0.5];AB[pd][dp][dd][pp][dj][pj][jj];W[fq];B[qq])";
      BoardHistoryList history = SGFParser.parseSgf(source, true);
      assertNotNull(history);

      BoardHistoryNode root = history.getStart();
      BoardData rootData = root.getData();
      assertEquals(BoardNodeKind.SNAPSHOT, rootData.getNodeKind());
      assertFalse(rootData.isHistoryActionNode());
      assertEquals(0, rootData.moveNumber);
      assertTrue(rootData.blackToPlay, "empty root defaults to Black to play");
      assertFalse(
          InitialHandicapSetup.isInitialHandicap(root, 7, 19, 19),
          "empty root with HA should not be recognized as initial handicap setup");

      BoardHistoryNode setupNode = root.next().orElseThrow();
      BoardData setupData = setupNode.getData();
      assertEquals(BoardNodeKind.SNAPSHOT, setupData.getNodeKind());
      assertFalse(setupData.isHistoryActionNode());
      assertEquals(0, setupData.moveNumber);
      assertFalse(
          setupData.blackToPlay,
          "eligible standalone initial handicap setup must be normalized to White to play");
      assertTrue(
          InitialHandicapSetup.isInitialHandicap(setupNode, 7, 19, 19),
          "standalone setup with 7 valid black stones and HA=7 must be recognized");

      BoardHistoryNode move1 = setupNode.next().orElseThrow();
      BoardData move1Data = move1.getData();
      assertEquals(BoardNodeKind.MOVE, move1Data.getNodeKind());
      assertTrue(move1Data.isHistoryActionNode());
      assertEquals(Stone.WHITE, move1Data.lastMoveColor);
      assertEquals(1, move1Data.moveNumber);
      assertTrue(move1Data.blackToPlay);

      BoardHistoryNode move2 = move1.next().orElseThrow();
      BoardData move2Data = move2.getData();
      assertEquals(BoardNodeKind.MOVE, move2Data.getNodeKind());
      assertTrue(move2Data.isHistoryActionNode());
      assertEquals(Stone.BLACK, move2Data.lastMoveColor);
      assertEquals(2, move2Data.moveNumber);
      assertFalse(move2Data.blackToPlay);

      Lizzie.board.setHistory(history);
      String written = SGFParser.saveToString(false);
      BoardHistoryList roundTrip = SGFParser.parseSgf(written, true);
      assertNotNull(roundTrip);

      BoardHistoryNode rtRoot = roundTrip.getStart();
      BoardHistoryNode rtSetup = rtRoot.next().orElseThrow();
      BoardHistoryNode rtMove1 = rtSetup.next().orElseThrow();
      BoardHistoryNode rtMove2 = rtMove1.next().orElseThrow();

      assertEquals(BoardNodeKind.SNAPSHOT, rtRoot.getData().getNodeKind());
      assertEquals(0, rtRoot.getData().moveNumber);
      assertTrue(rtRoot.getData().blackToPlay);

      assertEquals(BoardNodeKind.SNAPSHOT, rtSetup.getData().getNodeKind());
      assertEquals(0, rtSetup.getData().moveNumber);
      assertFalse(rtSetup.getData().blackToPlay);
      assertArrayEquals(setupData.stones, rtSetup.getData().stones);

      assertEquals(BoardNodeKind.MOVE, rtMove1.getData().getNodeKind());
      assertEquals(Stone.WHITE, rtMove1.getData().lastMoveColor);
      assertEquals(1, rtMove1.getData().moveNumber);

      assertEquals(BoardNodeKind.MOVE, rtMove2.getData().getNodeKind());
      assertEquals(Stone.BLACK, rtMove2.getData().lastMoveColor);
      assertEquals(2, rtMove2.getData().moveNumber);

      assertTreeSemanticsEqual(history, roundTrip);
    }
  }

  @Test
  void foxStandaloneHandicapExplicitWhiteToPlayPreserved() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(19)) {
      String source = "(;SZ[19]HA[7]KM[0.5];AB[pd][dp][dd][pp][dj][pj][jj]PL[W];W[fq];B[qq])";
      BoardHistoryList history = SGFParser.parseSgf(source, true);
      assertNotNull(history);

      BoardHistoryNode root = history.getStart();
      assertTrue(root.getData().blackToPlay);

      BoardHistoryNode setupNode = root.next().orElseThrow();
      assertEquals(0, setupNode.getData().moveNumber);
      assertFalse(setupNode.getData().blackToPlay, "explicit PL[W] must be White to play");
      assertTrue(
          InitialHandicapSetup.isInitialHandicap(setupNode, 7, 19, 19),
          "explicit PL[W] initial handicap must be recognized");

      BoardHistoryNode move1 = setupNode.next().orElseThrow();
      assertEquals(Stone.WHITE, move1.getData().lastMoveColor);
      assertEquals(1, move1.getData().moveNumber);

      BoardHistoryNode move2 = move1.next().orElseThrow();
      assertEquals(Stone.BLACK, move2.getData().lastMoveColor);
      assertEquals(2, move2.getData().moveNumber);

      Lizzie.board.setHistory(history);
      String written = SGFParser.saveToString(false);
      BoardHistoryList roundTrip = SGFParser.parseSgf(written, true);
      assertNotNull(roundTrip);
      assertTreeSemanticsEqual(history, roundTrip);
    }
  }

  @Test
  void foxStandaloneHandicapExplicitBlackToPlayPreservedAndNotRecognized() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(19)) {
      String source = "(;SZ[19]HA[7]KM[0.5];AB[pd][dp][dd][pp][dj][pj][jj]PL[B];B[fq];W[qq])";
      BoardHistoryList history = SGFParser.parseSgf(source, true);
      assertNotNull(history);

      BoardHistoryNode root = history.getStart();
      assertTrue(root.getData().blackToPlay);

      BoardHistoryNode setupNode = root.next().orElseThrow();
      assertEquals(0, setupNode.getData().moveNumber);
      assertTrue(
          setupNode.getData().blackToPlay,
          "explicit PL[B] must remain Black to play and must not be overwritten to White");
      assertFalse(
          InitialHandicapSetup.isInitialHandicap(setupNode, 7, 19, 19),
          "explicit PL[B] must not be recognized as initial handicap setup");

      BoardHistoryNode move1 = setupNode.next().orElseThrow();
      assertEquals(Stone.BLACK, move1.getData().lastMoveColor);
      assertEquals(1, move1.getData().moveNumber);

      BoardHistoryNode move2 = move1.next().orElseThrow();
      assertEquals(Stone.WHITE, move2.getData().lastMoveColor);
      assertEquals(2, move2.getData().moveNumber);

      Lizzie.board.setHistory(history);
      String written = SGFParser.saveToString(false);
      BoardHistoryList roundTrip = SGFParser.parseSgf(written, true);
      assertNotNull(roundTrip);
      assertTreeSemanticsEqual(history, roundTrip);
    }
  }

  @Test
  void legacyRootHandicapSetupPreservesWhiteToPlayAndRoundTrip() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(19)) {
      String withoutPl = "(;SZ[19]HA[2]AB[dp][pd];W[pp];B[dd])";
      BoardHistoryList history1 = SGFParser.parseSgf(withoutPl, true);
      assertNotNull(history1);

      BoardHistoryNode root1 = history1.getStart();
      assertEquals(0, root1.getData().moveNumber);
      assertFalse(root1.getData().blackToPlay, "root handicap setup without PL defaults to White to play");
      assertTrue(InitialHandicapSetup.isInitialHandicap(root1, 2, 19, 19));

      BoardHistoryNode move1 = root1.next().orElseThrow();
      assertEquals(Stone.WHITE, move1.getData().lastMoveColor);
      assertEquals(1, move1.getData().moveNumber);

      BoardHistoryNode move2 = move1.next().orElseThrow();
      assertEquals(Stone.BLACK, move2.getData().lastMoveColor);
      assertEquals(2, move2.getData().moveNumber);

      Lizzie.board.setHistory(history1);
      String written1 = SGFParser.saveToString(false);
      BoardHistoryList roundTrip1 = SGFParser.parseSgf(written1, true);
      assertNotNull(roundTrip1);
      assertTreeSemanticsEqual(history1, roundTrip1);

      String withPlW = "(;SZ[19]HA[2]AB[dp][pd]PL[W];W[pp];B[dd])";
      BoardHistoryList history2 = SGFParser.parseSgf(withPlW, true);
      assertNotNull(history2);
      BoardHistoryNode root2 = history2.getStart();
      assertFalse(root2.getData().blackToPlay);
      assertTrue(InitialHandicapSetup.isInitialHandicap(root2, 2, 19, 19));
    }
  }

  @Test
  void invalidOrConflictingSetupsAreNotRecognizedAsInitialHandicap() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open(19)) {
      // 1. Count conflict: HA=5 but only 2 stones placed
      String countConflict = "(;SZ[19]HA[5]KM[0.5];AB[pd][dp];W[fq])";
      BoardHistoryList historyConflict = SGFParser.parseSgf(countConflict, true);
      assertNotNull(historyConflict);
      BoardHistoryNode conflictNode = historyConflict.getStart().next().orElseThrow();
      assertFalse(
          InitialHandicapSetup.isInitialHandicap(conflictNode, 5, 19, 19),
          "count conflict (2 stones vs HA=5) must not be recognized as initial handicap");
      assertFalse(
          conflictNode.getData().blackToPlay,
          "first White move determines turn independently of handicap eligibility");

      // 2. Setup with AW (preset white stone)
      String withAw = "(;SZ[19]HA[2]KM[0.5];AB[pd][dp]AW[dd];W[fq])";
      BoardHistoryList historyAw = SGFParser.parseSgf(withAw, true);
      assertNotNull(historyAw);
      BoardHistoryNode awNode = historyAw.getStart().next().orElseThrow();
      assertFalse(
          InitialHandicapSetup.isInitialHandicap(awNode, 2, 19, 19),
          "setup with AW must not be recognized as initial handicap");
      assertFalse(
          awNode.getData().blackToPlay,
          "mixed setup can be White to play without handicap eligibility");

      // 3. Setup with AE
      String withAe = "(;SZ[19]HA[2]KM[0.5];AB[pd][dp]AE[dd];W[fq])";
      BoardHistoryList historyAe = SGFParser.parseSgf(withAe, true);
      assertNotNull(historyAe);
      BoardHistoryNode aeNode = historyAe.getStart().next().orElseThrow();
      assertFalse(
          InitialHandicapSetup.isInitialHandicap(aeNode, 2, 19, 19),
          "setup with AE must not be recognized as initial handicap");

      // 4. Midgame setup: setup node appears after real moves
      String midgame = "(;SZ[19]HA[2]KM[0.5];B[dp];W[pd];AB[dd][pp];W[fq])";
      BoardHistoryList historyMidgame = SGFParser.parseSgf(midgame, true);
      assertNotNull(historyMidgame);
      BoardHistoryNode b1 = historyMidgame.getStart().next().orElseThrow();
      BoardHistoryNode w1 = b1.next().orElseThrow();
      BoardHistoryNode midSetup = w1.next().orElseThrow();
      assertFalse(
          InitialHandicapSetup.isInitialHandicap(midSetup, 2, 19, 19),
          "midgame setup with genuine move ancestors must not be recognized as initial handicap");

      // 5. Empty root with HA
      String emptyRootSgf = "(;SZ[19]HA[7]KM[0.5];W[fq])";
      BoardHistoryList historyEmptyRoot = SGFParser.parseSgf(emptyRootSgf, true);
      assertNotNull(historyEmptyRoot);
      BoardHistoryNode emptyRoot = historyEmptyRoot.getStart();
      assertFalse(
          InitialHandicapSetup.isInitialHandicap(emptyRoot, 7, 19, 19),
          "empty root must not be recognized as initial handicap");
      assertFalse(emptyRoot.getData().blackToPlay, "first White move determines empty-root turn");
    }
  }

  private static BoardHistoryNode findCaptureNode(BoardHistoryNode root) {
    ArrayList<BoardHistoryNode> pending = new ArrayList<>();
    pending.add(root);
    while (!pending.isEmpty()) {
      BoardHistoryNode node = pending.remove(pending.size() - 1);
      if (node.getData().blackCaptures > 0 || node.getData().whiteCaptures > 0) {
        return node;
      }
      pending.addAll(node.getVariations());
    }
    return null;
  }

  static List<String> mainlineMoves(BoardHistoryList history) {
    List<String> moves = new ArrayList<>();
    BoardHistoryNode node = history.getStart();
    while (node.next().isPresent()) {
      node = node.next().get();
      moves.add(describeMove(node));
    }
    return moves;
  }

  private static String describeMove(BoardHistoryNode node) {
    BoardData data = node.getData();
    if (data.isPassNode()) {
      return data.lastMoveColor + " pass";
    }
    if (data.lastMove.isPresent()) {
      int[] coord = data.lastMove.get();
      return data.lastMoveColor + " " + coord[0] + "," + coord[1];
    }
    return String.valueOf(data.getNodeKind());
  }

  static void assertTreeSemanticsEqual(BoardHistoryList expected, BoardHistoryList actual) {
    assertEquals(expected.getGameInfo().getKomi(), actual.getGameInfo().getKomi(), 0.0001);
    assertEquals(expected.getGameInfo().getHandicap(), actual.getGameInfo().getHandicap());
    assertNodeSemanticsEqual(expected.getStart(), actual.getStart());
  }

  private static void assertNodeSemanticsEqual(BoardHistoryNode expected, BoardHistoryNode actual) {
    BoardData expectedData = expected.getData();
    BoardData actualData = actual.getData();
    assertEquals(expectedData.getNodeKind(), actualData.getNodeKind());
    assertEquals(expectedData.moveNumber, actualData.moveNumber);
    assertEquals(expectedData.lastMoveColor, actualData.lastMoveColor);
    assertEquals(expectedData.blackToPlay, actualData.blackToPlay);
    assertEquals(expectedData.blackCaptures, actualData.blackCaptures);
    assertEquals(expectedData.whiteCaptures, actualData.whiteCaptures);
    assertEquals(expectedData.dummy, actualData.dummy);
    assertEquals(normalizeComment(expectedData.comment), normalizeComment(actualData.comment));
    assertLastMoveEqual(expectedData.lastMove, actualData.lastMove);
    assertArrayEquals(expectedData.stones, actualData.stones);
    assertPropertyPresentIfOriginalHadIt(expectedData, actualData, "XX");
    assertPropertyPresentIfOriginalHadIt(expectedData, actualData, "AB");
    assertPropertyPresentIfOriginalHadIt(expectedData, actualData, "AW");
    assertEquals(expected.numberOfChildren(), actual.numberOfChildren());
    for (int i = 0; i < expected.numberOfChildren(); i++) {
      assertNodeSemanticsEqual(
          expected.getVariation(i).orElseThrow(), actual.getVariation(i).orElseThrow());
    }
  }

  private static void assertLastMoveEqual(Optional<int[]> expected, Optional<int[]> actual) {
    assertEquals(expected.isPresent(), actual.isPresent());
    expected.ifPresent(value -> assertArrayEquals(value, actual.orElseThrow()));
  }

  private static void assertPropertyPresentIfOriginalHadIt(
      BoardData expected, BoardData actual, String key) {
    String expectedValue = expected.getProperty(key);
    if (expectedValue != null && !expectedValue.isEmpty()) {
      assertNotNull(actual.getProperty(key), "property " + key + " should survive round-trip");
    }
  }

  private static String normalizeComment(String comment) {
    return comment == null ? "" : comment;
  }
}
