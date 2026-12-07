package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.util.OsPlatform;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SgfSaveDestinationTest {
  @Test
  void filesConflictByNameAcrossDirectoriesCaseAndNormalization() {
    var composed = SgfSaveDestination.file(Path.of("games", "Café.sgf"));

    assertTrue(composed.conflictsWith(SgfSaveDestination.file(Path.of("alias", "CAFÉ.SGF"))));
    assertFalse(composed.conflictsWith(SgfSaveDestination.file(Path.of("games", "Cafe.sgf"))));
    assertFalse(composed.conflictsWith(SgfSaveDestination.file(Path.of("games", "Café.sgf.bak"))));
  }

  @Test
  void reservationCoversEveryNameThatStartsWithItsPrefix() {
    var reserved = SgfSaveDestination.reservation("1_game_Café(");

    assertTrue(reserved.conflictsWith(
        SgfSaveDestination.file(Path.of("games", "1_GAME_Café(W+R).sgf"))));
    assertTrue(SgfSaveDestination.file(Path.of("games", "1_game_Café(B+3.5).sgf"))
        .conflictsWith(reserved), "conflict is symmetric");
    assertFalse(reserved.conflictsWith(
        SgfSaveDestination.file(Path.of("games", "2_game_Café(W+R).sgf"))));
    assertFalse(reserved.conflictsWith(SgfSaveDestination.file(Path.of("games", "1_game.sgf"))));

    assertTrue(reserved.conflictsWith(SgfSaveDestination.reservation("1_game_")));
    assertFalse(reserved.conflictsWith(SgfSaveDestination.reservation("2_game_")));
  }

  @Test
  void onlyAWindowsNameThatMayBeShortIsLookedUp() {
    assertEquals(
        OsPlatform.isWindows(),
        SgfSaveDestination.file(Path.of("games", "PROGRA~1.SGF")).needsLookup());
    assertFalse(
        SgfSaveDestination.file(Path.of("games", "1_game_Black_VS_White.sgf")).needsLookup());
    assertFalse(SgfSaveDestination.reservation("1_").needsLookup());
  }

  @Test
  void newFileKeepsItsRequestedSpelling(@TempDir Path directory) throws Exception {
    Path requested = directory.resolve("new.sgf");
    var destination = SgfSaveDestination.file(requested);

    assertEquals(requested, destination.resolve());
    assertFalse(destination.needsLookup(), "a lookup runs at most once");
  }
}
