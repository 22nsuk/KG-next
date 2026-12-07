package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.util.OsPlatform;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import jnr.constants.platform.Fcntl;
import jnr.constants.platform.OpenFlags;
import jnr.posix.POSIXFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class ContributionResultFileTest {
  @TempDir Path temp;

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void validatesAndReadsTheNonblockingDescriptorAcrossPathReplacement() throws Exception {
    var system = POSIXFactory.getPOSIX();
    var name = Path.of("game.sgf");
    Files.writeString(temp.resolve(name), "(;RE[B+R])");
    int parent = system.open(temp.toString(), OpenFlags.O_DIRECTORY.intValue(), 0);
    assertTrue(parent >= 0);
    try {
      int fd = UnixContributionResult.openChild(parent, name, false);
      try {
        int flags = system.fcntl(fd, Fcntl.F_GETFL);
        assertTrue(flags >= 0 && (flags & OpenFlags.O_NONBLOCK.intValue()) != 0);
        var replacement = Files.writeString(temp.resolve("replacement.sgf"), "(;RE[W+R])");
        Files.move(replacement, temp.resolve(name), StandardCopyOption.REPLACE_EXISTING);
        assertArrayEquals("(;RE[B+R])".getBytes(StandardCharsets.UTF_8),
            UnixContributionResult.readRegularPrefix(fd));
      } finally {
        system.close(fd);
      }
    } finally {
      system.close(parent);
    }
    assertEquals("(;RE[W+R])", ContributionResultFile.readSharedPrefix(temp, name.toString()));
  }

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void fifoResultIsRejectedWithoutWaitingForAWriter() throws Exception {
    Path root = Files.createDirectory(temp.resolve("launch"));
    Path fifo = root.resolve("game.sgf");
    Process mkfifo = new ProcessBuilder("mkfifo", fifo.toString()).redirectErrorStream(true).start();
    String output = new String(mkfifo.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, mkfifo.waitFor(), output);
    // A plain read-only open of a FIFO waits for a writer. The native reader must not, and it
    // reports "not a regular file" rather than "native access unavailable".
    assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
      assertThrows(FileNotFoundException.class,
          () -> ContributionResultFile.readSharedPrefix(root, "game.sgf"));
      IOException local = assertThrows(IOException.class,
          () -> ContributionResultFile.readLocalPrefix(root, fifo.toString()));
      assertInstanceOf(FileNotFoundException.class, local.getCause());
    });
  }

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
    String otherGame = "(;SZ[19]RE[W+R])";
    Files.writeString(other.resolve("game.sgf"), otherGame);
    Path link = root.resolve("linked");
    if (OsPlatform.isWindows()) {
      // Creating a directory junction does not require symlink privileges on Windows.
      Process junction = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
          link.toString(), other.toString()).start();
      assertEquals(0, junction.waitFor());
    } else {
      Files.createSymbolicLink(link, other);
      Path leaf = Files.createSymbolicLink(games.resolve("link.sgf"), other.resolve("game.sgf"));
      assertEquals(otherGame, ContributionResultFile.readLocalPrefix(root, leaf.toString()));
      assertThrows(IOException.class, () -> ContributionResultFile.readSharedPrefix(root, leaf.toString()));
    }
    try {
      assertEquals(otherGame, ContributionResultFile.readLocalPrefix(root, "linked/game.sgf"));
      assertThrows(IOException.class, () -> ContributionResultFile.readSharedPrefix(root, "linked/game.sgf"));
    } finally {
      Files.delete(link);
    }
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void heldWindowsComponentsCannotBeRenamedOrReplacedBeforeTheRead() throws Exception {
    Path root = Files.createDirectory(temp.resolve("launch"));
    Path games = Files.createDirectory(root.resolve("games"));
    Path sgf = Files.writeString(games.resolve("game.sgf"), "(;RE[B+R])");
    Path replacement = Files.writeString(root.resolve("replacement.sgf"), "(;RE[W+R])");
    var held = new ArrayList<Path>();
    Path relative = Path.of("games", "game.sgf");
    byte[] read = ContributionResultFile.readWindows(root, relative, component -> {
      held.add(component);
      if (component.equals(games)) {
        // game.sgf is not open yet, so only this handle keeps the directory from becoming a
        // junction to another record. An attribute-only handle would allow this rename.
        assertThrows(IOException.class, () -> Files.move(games, root.resolve("moved")));
      } else {
        assertThrows(IOException.class,
            () -> Files.move(replacement, sgf, StandardCopyOption.REPLACE_EXISTING));
      }
    });
    assertEquals(List.of(games, sgf), held);
    assertArrayEquals("(;RE[B+R])".getBytes(StandardCharsets.UTF_8), read);
    // Closing the handles releases the directory.
    Files.move(games, root.resolve("moved"));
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
