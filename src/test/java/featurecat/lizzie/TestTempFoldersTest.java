package featurecat.lizzie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestTempFoldersTest {
  @TempDir Path temporary;

  @Test
  void deletesNestedFoldersAndFiles() throws IOException {
    Path root = Files.createDirectories(temporary.resolve("root"));
    Files.writeString(root.resolve("a.txt"), "a");
    Files.writeString(root.resolve("b.txt"), "b");
    Files.writeString(Files.createDirectories(root.resolve("one/two")).resolve("c.txt"), "c");

    TestTempFolders.deleteTree(root);

    assertFalse(Files.exists(root));
    TestTempFolders.deleteTree(root);
  }

  @Test
  void removesLinksWithoutTouchingTheirTargets() throws IOException {
    Path outside = Files.createDirectories(temporary.resolve("outside"));
    Files.writeString(outside.resolve("keep.txt"), "keep");
    Path root = Files.createDirectories(temporary.resolve("root"));
    boolean linked = true;
    try {
      Files.createSymbolicLink(root.resolve("link"), outside);
    } catch (IOException | UnsupportedOperationException unavailable) {
      linked = false;
    }
    assumeTrue(linked, "symbolic links are unavailable");

    TestTempFolders.deleteTree(root);

    assertFalse(Files.exists(root));
    assertEquals("keep", Files.readString(outside.resolve("keep.txt")));
  }
}
