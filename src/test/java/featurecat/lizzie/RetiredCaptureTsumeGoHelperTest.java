package featurecat.lizzie;

import static featurecat.lizzie.FileAccessTestSupport.denyParentWrite;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class RetiredCaptureTsumeGoHelperTest {
  private static final byte[] JAR = {'P', 'K', 3, 4};

  @TempDir Path work;

  @Test
  void removesTheExtractedJarAndItsFolder() throws Exception {
    Path jar = extractedJar();

    assertTrue(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));

    assertFalse(Files.exists(jar, LinkOption.NOFOLLOW_LINKS));
    assertFalse(Files.exists(work.resolve("captureTsumeGo"), LinkOption.NOFOLLOW_LINKS));
    assertFalse(RetiredCaptureTsumeGoHelper.removeExtractedJar(work), "Second start does nothing");
  }

  @Test
  void otherFilesKeepTheFolder() throws Exception {
    Path jar = extractedJar();
    Path other = work.resolve("captureTsumeGo").resolve("notes.txt");
    Files.writeString(other, "user file");

    assertTrue(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));

    assertFalse(Files.exists(jar));
    assertTrue(Files.isRegularFile(other), "Only the helper jar may be deleted");
    assertFalse(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));
    assertTrue(Files.isRegularFile(other));
  }

  @Test
  void anEmptyLeftoverFolderIsRemoved() throws Exception {
    Files.createDirectory(work.resolve("captureTsumeGo"));

    assertTrue(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));

    assertFalse(Files.exists(work.resolve("captureTsumeGo")));
  }

  @Test
  void withoutTheFolderNothingIsTouched() throws Exception {
    Path unrelated = work.resolve("CaptureTsumeGo1.2.jar");
    Files.write(unrelated, JAR);
    Path sameNameFile = work.resolve("captureTsumeGo.txt");
    Files.writeString(sameNameFile, "keep");

    assertFalse(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));

    assertArrayEquals(JAR, Files.readAllBytes(unrelated));
    assertTrue(Files.isRegularFile(sameNameFile));
  }

  @Test
  void aFileNamedLikeTheFolderIsLeftAlone() throws Exception {
    Path file = work.resolve("captureTsumeGo");
    Files.writeString(file, "not a folder");

    assertFalse(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));

    assertTrue(Files.isRegularFile(file));
  }

  @Test
  void linksAreNotFollowed() throws Exception {
    Path elsewhere = Files.createDirectory(work.resolve("elsewhere"));
    Path target = elsewhere.resolve("CaptureTsumeGo1.2.jar");
    Files.write(target, JAR);
    Path linkedFolder = work.resolve("captureTsumeGo");
    assumeTrue(createSymbolicLink(linkedFolder, elsewhere), "Symbolic links are not available");

    assertFalse(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));
    assertTrue(Files.isSymbolicLink(linkedFolder));
    assertArrayEquals(JAR, Files.readAllBytes(target));

    Files.delete(linkedFolder);
    Path folder = Files.createDirectory(work.resolve("captureTsumeGo"));
    Path linkedJar = folder.resolve("CaptureTsumeGo1.2.jar");
    assertTrue(createSymbolicLink(linkedJar, target));

    assertFalse(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));
    assertTrue(Files.isSymbolicLink(linkedJar), "A linked jar is not the extracted copy");
    assertArrayEquals(JAR, Files.readAllBytes(target));
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void junctionsAreNotFollowed() throws Exception {
    Path elsewhere = Files.createDirectory(work.resolve("elsewhere"));
    Path target = Files.write(elsewhere.resolve("CaptureTsumeGo1.2.jar"), JAR);
    Path junction = work.resolve("captureTsumeGo");
    // A directory junction needs no symbolic-link privilege, so it must be created, not skipped.
    Process mklink =
        new ProcessBuilder(
                "cmd.exe", "/d", "/c", "mklink", "/J", junction.toString(), elsewhere.toString())
            .redirectErrorStream(true)
            .start();
    String output = new String(mklink.getInputStream().readAllBytes(), Charset.defaultCharset());
    assertEquals(0, mklink.waitFor(), output);
    try {
      assertTrue(
          Files.isDirectory(junction, LinkOption.NOFOLLOW_LINKS),
          "Java reports the junction as a folder, which is why a link check alone let it through");

      assertFalse(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));

      assertTrue(Files.exists(junction, LinkOption.NOFOLLOW_LINKS), "The junction stays");
      assertArrayEquals(JAR, Files.readAllBytes(target), "The jar behind the junction stays");
    } finally {
      // Deleting a junction removes only the junction.
      Files.deleteIfExists(junction);
    }
  }

  @Test
  void aFailedDeletionKeepsTheJarForTheNextStart() throws Exception {
    Path jar = extractedJar();
    Path folder = jar.getParent();
    assumeTrue(
        Files.getFileAttributeView(folder, PosixFileAttributeView.class) != null,
        "Denying deletion this way needs POSIX permissions");
    try (AutoCloseable ignored = denyParentWrite(folder)) {
      assumeFalse(Files.isWritable(folder), "Permissions are not enforced for this user");
      assertThrows(IOException.class, () -> RetiredCaptureTsumeGoHelper.removeExtractedJar(work));
      assertTrue(Files.isRegularFile(jar), "The jar stays so the next start retries");
    }

    assertTrue(RetiredCaptureTsumeGoHelper.removeExtractedJar(work));
    assertFalse(Files.exists(folder));
  }

  private Path extractedJar() throws IOException {
    Path folder = Files.createDirectories(work.resolve("captureTsumeGo"));
    return Files.write(folder.resolve("CaptureTsumeGo1.2.jar"), JAR);
  }

  private static boolean createSymbolicLink(Path link, Path target) {
    try {
      Files.createSymbolicLink(link, target);
      return true;
    } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
      return false;
    }
  }
}
