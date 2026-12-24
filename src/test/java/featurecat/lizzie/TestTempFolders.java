package featurecat.lizzie;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Temporary folders that are deleted when the test JVM exits. Use this where {@code @TempDir} does
 * not fit: background work of a test may still hold or write files after the test method returns,
 * and {@code @TempDir} would then fail the test. A folder that cannot be deleted is left behind.
 */
public final class TestTempFolders {
  private static final Set<Path> FOLDERS = ConcurrentHashMap.newKeySet();

  static {
    Runtime.getRuntime()
        .addShutdownHook(new Thread(() -> FOLDERS.forEach(TestTempFolders::deleteTree)));
  }

  private TestTempFolders() {}

  public static Path create(String prefix) throws IOException {
    Path folder = Files.createTempDirectory(prefix);
    FOLDERS.add(folder);
    return folder;
  }

  /** Deletes what it can. Links are removed without touching what they point to. */
  static void deleteTree(Path root) {
    try {
      Files.walkFileTree(
          root,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path folder, BasicFileAttributes attributes) {
              // A Windows junction is reported as a directory that is also "other".
              if (!attributes.isOther()) return FileVisitResult.CONTINUE;
              delete(folder);
              return FileVisitResult.SKIP_SUBTREE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
              delete(file);
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) {
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path folder, IOException failure) {
              delete(folder);
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException ignored) {
      // The operating system's temporary folder cleanup is the fallback.
    }
  }

  private static void delete(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ignored) {
      // Still open, most likely on Windows.
    }
  }
}
