package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DamagedRecordExceptionTest {
  @TempDir Path directory;

  /** While the damaged intent cannot be moved, every save tries again. */
  @Test
  void tryingAgainAddsNoSecondCopyOfTheSameGame() throws Exception {
    Path record = Files.writeString(directory.resolve("autoGame1.sgf"), "(;C[first])");
    for (int i = 0; i < 3; i++) DamagedRecordException.keepCopy(record);
    assertEquals(List.of("(;C[first])", "(;C[first])"), contents());
    Files.writeString(record, "(;C[second])");
    for (int i = 0; i < 3; i++) DamagedRecordException.keepCopy(record);
    assertEquals(List.of("(;C[first])", "(;C[second])", "(;C[second])"), contents());
  }

  @Test
  void aCopyThatFailsLeavesNothingBehind() throws Exception {
    Path absent = directory.resolve("autoGame1.sgf");
    assertThrows(IOException.class, () -> DamagedRecordException.keepCopy(absent));
    assertEquals(List.of(), contents());
  }

  /** The record may disappear between the check and the copy, or be a dangling link. */
  @Test
  void aCopyThatFailsLeavesTheEarlierCopy() throws Exception {
    Files.writeString(directory.resolve("autoGame1-copy.sgf"), "(;C[earlier])");
    Path absent = directory.resolve("autoGame1.sgf");
    assertThrows(IOException.class, () -> DamagedRecordException.keepCopy(absent));
    assertEquals(List.of("(;C[earlier])"), contents());
  }

  /** Reading a folder fails only once the copy exists already. */
  @Test
  void aCopyThatFailsHalfwayIsDeleted() throws Exception {
    Path record = Files.createDirectory(directory.resolve("autoGame1.sgf"));
    assertThrows(IOException.class, () -> DamagedRecordException.keepCopy(record));
    try (var files = Files.list(directory)) {
      assertEquals(List.of(record), files.toList());
    }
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
