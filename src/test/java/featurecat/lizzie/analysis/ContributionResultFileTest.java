package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.util.OsPlatform;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class ContributionResultFileTest {
  @TempDir Path temp;

  @Test
  void sharedResultCannotExceedTheReadBudget() throws Exception {
    Path file = temp.resolve("large.sgf");
    try (var output = new java.io.RandomAccessFile(file.toFile(), "rw")) {
      output.writeBytes("(;SZ[19]RE[B+R];B[aa]C[");
      output.seek(ContributionResultFile.MAX_PREFIX_BYTES);
      output.writeBytes("end of long comment])");
    }
    String prefix = ContributionResultFile.readSharedPrefix(temp, "large.sgf");
    assertTrue(prefix.length() <= ContributionResultFile.MAX_PREFIX_BYTES);
    assertFalse(prefix.contains("end of long comment"));
    assertEquals("B+R", featurecat.lizzie.rules.SGFParser.parseResult(prefix));
  }

  @Test
  void readsSharedFilesButDoesNotFollowDirectoryLinks() throws Exception {
    Path root = Files.createDirectory(temp.resolve("launch"));
    Path games = Files.createDirectory(root.resolve("shared games"));
    String contents = "(;SZ[19]RE[B+R])";
    Path sgf = Files.writeString(games.resolve("game.sgf"), contents);
    assertEquals(contents, ContributionResultFile.readSharedPrefix(root, sgf.toString()));
    assertEquals(contents, ContributionResultFile.readSharedPrefix(root, root.relativize(sgf).toString()));

    Path other = Files.createDirectory(temp.resolve("other"));
    Files.writeString(other.resolve("game.sgf"), "(;SZ[19]RE[W+R])");
    Path link = root.resolve("linked");
    if (OsPlatform.isWindows()) {
      // Creating a directory junction does not require symlink privileges on Windows.
      Process junction = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
          link.toString(), other.toString()).start();
      assertEquals(0, junction.waitFor());
    } else {
      Files.createSymbolicLink(link, other);
      Path leaf = Files.createSymbolicLink(games.resolve("link.sgf"), other.resolve("game.sgf"));
      assertThrows(IOException.class, () -> ContributionResultFile.readSharedPrefix(root, leaf.toString()));
    }
    try {
      assertThrows(IOException.class, () -> ContributionResultFile.readSharedPrefix(root, "linked/game.sgf"));
    } finally {
      Files.delete(link);
    }
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void windowsPathsAreMappedBeforeAnyFileOrNetworkAccess() throws Exception {
    Path root = Path.of("C:\\shared games");
    for (String outside : List.of("\\\\example.invalid\\share\\game.sgf", "D:\\games\\game.sgf",
        "C:game.sgf", "\\games\\game.sgf", "..\\game.sgf", "C:\\shared games 2\\game.sgf")) {
      assertThrows(IOException.class, () -> ContributionResultFile.relativeResult(root, Path.of(outside)));
    }
    Path share = Path.of("\\\\example.invalid\\share\\games");
    assertEquals(Path.of("one.sgf"), ContributionResultFile.relativeResult(share, share.resolve("one.sgf")));
    for (String device : List.of("NUL.sgf", "dir.../one.sgf")) {
      assertEquals("Unmapped contribution result",
          assertThrows(IOException.class, () -> ContributionResultFile.readSharedPrefix(temp, device)).getMessage());
    }
  }
}
