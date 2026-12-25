package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AutomaticRecordTest {
  @TempDir Path directory;

  /** While the damaged intent cannot be moved, every save tries again. */
  @Test
  void tryingAgainAddsNoSecondCopyOfTheSameGame() throws Exception {
    Path record = Files.writeString(directory.resolve("autoGame1.sgf"), "(;C[first])");
    for (int i = 0; i < 3; i++) assertTrue(AutomaticRecord.read(record).keep(false));
    assertEquals(List.of("(;C[first])", "(;C[first])"), contents());
    Files.writeString(record, "(;C[second])");
    for (int i = 0; i < 3; i++) assertTrue(AutomaticRecord.read(record).keep(false));
    assertEquals(List.of("(;C[first])", "(;C[second])", "(;C[second])"), contents());
  }

  @Test
  void anAbsentRecordNeedsNothing() throws Exception {
    Files.writeString(directory.resolve("autoGame1-copy.sgf"), "(;C[earlier])");
    assertTrue(AutomaticRecord.read(directory.resolve("autoGame1.sgf")).keep(false));
    assertEquals(List.of("(;C[earlier])"), contents());
  }

  /** The copy does not need the file any more. */
  @Test
  void theCopyHoldsWhatWasRead() throws Exception {
    Path record = Files.writeString(directory.resolve("autoGame1.sgf"), "(;C[judged])");
    AutomaticRecord judged = AutomaticRecord.read(record);
    Files.writeString(record, "(;C[arrived])");
    assertTrue(judged.keep(false));
    assertFalse(judged.isUnchanged());
    assertEquals(List.of("(;C[arrived])", "(;C[judged])"), contents());
    Files.delete(record);
    assertTrue(judged.keep(false));
    assertEquals(List.of("(;C[judged])"), contents());
  }

  @Test
  void whatWasNotJudgedIsNotMovedAside() throws Exception {
    Path record = Files.writeString(directory.resolve("autoGame1.sgf"), "damaged");
    AutomaticRecord judged = AutomaticRecord.read(record);
    Files.writeString(record, "(;C[arrived])");
    assertThrows(AutomaticRecord.ChangedException.class, () -> judged.keep(true));
    assertEquals("(;C[arrived])", Files.readString(record));
    assertEquals(List.of("(;C[arrived])"), contents());
  }

  /** A folder cannot be read as a record, like a file that another program holds. */
  @Test
  void anUnreadableRecordIsMovedAsLongAsItIsUnreadable() throws Exception {
    Path record = Files.createDirectory(directory.resolve("autoGame1.sgf"));
    AutomaticRecord judged = AutomaticRecord.read(record);
    assertTrue(judged.isUnreadable());
    assertTrue(judged.keep(false));
    assertFalse(Files.exists(record));
    assertTrue(Files.isDirectory(directory.resolve("autoGame1.sgf.unreadable-backup")));
    Files.writeString(record, "(;C[free again])");
    assertThrows(AutomaticRecord.ChangedException.class, () -> judged.keep(false));
    assertEquals("(;C[free again])", Files.readString(record));
  }

  private List<String> contents() throws IOException {
    try (var files = Files.list(directory)) {
      return files
          .map(
              file -> {
                try {
                  return Files.readString(file);
                } catch (IOException failure) {
                  throw new AssertionError(failure);
                }
              })
          .sorted()
          .toList();
    }
  }
}
