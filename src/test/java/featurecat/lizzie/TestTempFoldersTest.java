package featurecat.lizzie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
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

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void removesJunctionsWithoutTouchingTheirTargets() throws Exception {
    Path outside = Files.createDirectories(temporary.resolve("outside"));
    Path kept = Files.writeString(outside.resolve("keep.txt"), "keep");
    Path root = Files.createDirectories(temporary.resolve("root"));
    // A directory junction needs no symbolic-link privilege, so it must be created, not skipped.
    Process mklink =
        new ProcessBuilder(
                "cmd.exe",
                "/d",
                "/c",
                "mklink",
                "/J",
                root.resolve("junction").toString(),
                outside.toString())
            .redirectErrorStream(true)
            .start();
    String output = new String(mklink.getInputStream().readAllBytes(), Charset.defaultCharset());
    assertEquals(0, mklink.waitFor(), output);
    assertEquals("keep", Files.readString(root.resolve("junction/keep.txt")));

    TestTempFolders.deleteTree(root);

    assertFalse(Files.exists(root));
    assertEquals("keep", Files.readString(kept));
  }
}
