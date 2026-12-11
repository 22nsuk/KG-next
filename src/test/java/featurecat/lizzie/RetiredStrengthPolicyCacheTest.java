package featurecat.lizzie;

import static featurecat.lizzie.FileAccessTestSupport.denyParentWrite;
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
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class RetiredStrengthPolicyCacheTest {
  /** A SHA-256 cache key as the estimate wrote it: 64 lowercase hex digits. */
  private static final String KEY = "0123456789abcdef".repeat(4);

  private static final String OTHER_KEY = "fedcba9876543210".repeat(4);

  @TempDir Path userHome;

  @Test
  void removesTheCacheItsLogsAndTheEmptyFolders() throws Exception {
    List<Path> written = estimateFiles();

    assertTrue(RetiredStrengthPolicyCache.removeFrom(userHome));

    for (Path file : written) assertFalse(exists(file), file.toString());
    assertFalse(exists(userHome.resolve(".lizzie")), "The emptied home folder goes too");
    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome), "Second start does nothing");
  }

  @Test
  void filesTheEstimateDidNotNameKeepTheirFolders() throws Exception {
    List<Path> written = estimateFiles();
    Path cache = cacheFolder();
    Path logs = cache.resolve("engine-logs");
    List<Path> kept =
        List.of(
            write(cache.resolve(KEY.substring(1) + ".json")),
            write(cache.resolve(KEY + "0.json")),
            // Names that differ only in case from the estimate's would be the same file on Windows.
            write(cache.resolve("ABCDEF0123456789".repeat(4) + ".json")),
            write(cache.resolve(KEY + ".json.bak")),
            write(cache.resolve("copy-" + KEY + ".json")),
            write(cache.resolve(KEY + ".tmp")),
            write(cache.resolve(KEY + "12x.tmp")),
            write(cache.resolve(KEY + "123456789012345678901.tmp")),
            write(cache.resolve("policy-analysis.cfg.bak")),
            write(cache.resolve("notes.txt")),
            write(logs.resolve("20261021-101010-abcdef12.log")),
            write(logs.resolve("20261019-084812-1A2B3C4D.log.1")),
            write(logs.resolve("2026101-084812-1A2B3C4D.log")),
            write(logs.resolve("20261019-084812-1A2B3C4.log")),
            write(logs.resolve("katago.log")),
            write(userHome.resolve(".lizzie").resolve("other-app.json")));

    assertTrue(RetiredStrengthPolicyCache.removeFrom(userHome));

    for (Path file : written) assertFalse(exists(file), file.toString());
    for (Path file : kept) assertTrue(Files.isRegularFile(file), "Kept " + file);
    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome), "Nothing else is the cache's");
    for (Path file : kept) assertTrue(Files.isRegularFile(file), "Still kept " + file);
  }

  @Test
  void otherFoldersAreNotEntered() throws Exception {
    Path cache = cacheFolder();
    Path inner = write(Files.createDirectory(cache.resolve("backup")).resolve(KEY + ".json"));
    Path folderNamedLikeAFile = Files.createDirectory(cache.resolve(OTHER_KEY + ".json"));
    Path nestedLogs =
        write(
            Files.createDirectories(cache.resolve("old").resolve("engine-logs"))
                .resolve("20261019-084812-1A2B3C4D.log"));

    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));

    assertTrue(Files.isRegularFile(inner));
    assertTrue(Files.isDirectory(folderNamedLikeAFile));
    assertTrue(Files.isRegularFile(nestedLogs));
  }

  @Test
  void anEmptyLeftoverCacheFolderIsRemoved() throws Exception {
    Files.createDirectories(cacheFolder().resolve("engine-logs"));

    assertTrue(RetiredStrengthPolicyCache.removeFrom(userHome));

    assertFalse(exists(userHome.resolve(".lizzie")));
  }

  @Test
  void withoutTheCacheFolderNothingIsTouched() throws Exception {
    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome), "No .lizzie folder");

    Path home = Files.createDirectory(userHome.resolve(".lizzie"));
    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));
    assertTrue(Files.isDirectory(home), "An empty .lizzie without the cache may be another app's");

    Path looseKey = write(home.resolve(KEY + ".json"));
    Path looseConfig = write(home.resolve("policy-analysis.cfg"));
    Path looseLog =
        write(
            Files.createDirectory(home.resolve("engine-logs"))
                .resolve("20261019-084812-1A2B3C4D.log"));
    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));
    assertTrue(Files.isRegularFile(looseKey));
    assertTrue(Files.isRegularFile(looseConfig));
    assertTrue(Files.isRegularFile(looseLog));
  }

  @Test
  void filesNamedLikeTheFoldersAreLeftAlone() throws Exception {
    Path homeFile = userHome.resolve(".lizzie");
    Files.writeString(homeFile, "not a folder");
    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));
    assertTrue(Files.isRegularFile(homeFile));
    Files.delete(homeFile);

    Path cacheFile = Files.createDirectory(homeFile).resolve("strength-humansl40-policy-cache");
    Files.writeString(cacheFile, "not a folder");
    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));
    assertTrue(Files.isRegularFile(cacheFile));
    Files.delete(cacheFile);

    Path policy = write(cacheFolder().resolve(KEY + ".json"));
    Path logsFile = write(cacheFolder().resolve("engine-logs"));
    assertTrue(RetiredStrengthPolicyCache.removeFrom(userHome));
    assertFalse(exists(policy));
    assertTrue(Files.isRegularFile(logsFile), "A file named like the log folder is not a log");
    assertTrue(Files.isDirectory(cacheFolder()), "The file keeps the cache folder");
  }

  @Test
  void linksAreNotFollowed() throws Exception {
    Path elsewhere = Files.createDirectory(userHome.resolve("elsewhere"));
    Path targetCache = Files.createDirectory(elsewhere.resolve("strength-humansl40-policy-cache"));
    Path targetPolicy = write(targetCache.resolve(KEY + ".json"));
    Path linkedHome = userHome.resolve(".lizzie");
    assumeTrue(createSymbolicLink(linkedHome, elsewhere), "Symbolic links are not available");

    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));
    assertTrue(Files.isSymbolicLink(linkedHome));
    assertTrue(Files.isRegularFile(targetPolicy), "A linked .lizzie is not the estimate's folder");

    Files.delete(linkedHome);
    Path home = Files.createDirectory(linkedHome);
    Path linkedCache = home.resolve("strength-humansl40-policy-cache");
    assertTrue(createSymbolicLink(linkedCache, targetCache));
    assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));
    assertTrue(Files.isSymbolicLink(linkedCache));
    assertTrue(Files.isRegularFile(targetPolicy), "A linked cache folder is not the cache");

    Files.delete(linkedCache);
    Path cache = cacheFolder();
    Path policy = write(cache.resolve(OTHER_KEY + ".json"));
    Path targetLogs = Files.createDirectory(elsewhere.resolve("engine-logs"));
    Path targetLog = write(targetLogs.resolve("20261019-084812-1A2B3C4D.log"));
    Path linkedLogs = cache.resolve("engine-logs");
    assertTrue(createSymbolicLink(linkedLogs, targetLogs));
    Path linkedPolicy = cache.resolve(KEY + ".json");
    assertTrue(createSymbolicLink(linkedPolicy, targetPolicy));

    assertTrue(RetiredStrengthPolicyCache.removeFrom(userHome));

    assertFalse(exists(policy), "The cache's own file is removed");
    assertTrue(Files.isSymbolicLink(linkedLogs), "A linked log folder stays");
    assertTrue(Files.isRegularFile(targetLog));
    assertTrue(Files.isSymbolicLink(linkedPolicy), "A link named like a policy is not a policy");
    assertTrue(Files.isRegularFile(targetPolicy));
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void junctionsAreNotFollowed() throws Exception {
    Path elsewhere = Files.createDirectory(userHome.resolve("elsewhere"));
    Path targetCache = Files.createDirectory(elsewhere.resolve("strength-humansl40-policy-cache"));
    Path targetPolicy = write(targetCache.resolve(KEY + ".json"));
    Path targetLogs = Files.createDirectory(elsewhere.resolve("engine-logs"));
    Path targetLog = write(targetLogs.resolve("20261019-084812-1A2B3C4D.log"));
    Path home = userHome.resolve(".lizzie");
    Deque<Path> junctions = new ArrayDeque<>();
    try {
      // A directory junction needs no symbolic-link privilege, so it must be created, not skipped.
      createJunction(junctions, home, elsewhere);
      assertTrue(
          Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS),
          "Java reports the junction as a folder, which is why a link check alone lets it through");
      assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));
      assertTrue(Files.isRegularFile(targetPolicy), "The cache behind a .lizzie junction stays");
      Files.delete(junctions.pop());

      Files.createDirectory(home);
      Path cacheJunction = home.resolve("strength-humansl40-policy-cache");
      createJunction(junctions, cacheJunction, targetCache);
      assertFalse(RetiredStrengthPolicyCache.removeFrom(userHome));
      assertTrue(Files.isRegularFile(targetPolicy), "The files behind a cache junction stay");
      Files.delete(junctions.pop());

      Path cache = cacheFolder();
      Path policy = write(cache.resolve(OTHER_KEY + ".json"));
      Path logsJunction = cache.resolve("engine-logs");
      createJunction(junctions, logsJunction, targetLogs);
      assertTrue(RetiredStrengthPolicyCache.removeFrom(userHome));
      assertFalse(exists(policy));
      assertTrue(exists(logsJunction), "The log junction stays");
      assertTrue(Files.isRegularFile(targetLog), "The log behind the junction stays");
    } finally {
      // Deleting a junction removes only the junction, not the files behind it.
      while (!junctions.isEmpty()) {
        Files.deleteIfExists(junctions.pop());
      }
    }
  }

  @Test
  void aFailedDeletionDoesNotStopTheOthersAndTheNextStartRetries() throws Exception {
    List<Path> written = estimateFiles();
    Path cache = cacheFolder();
    Path logs = cache.resolve("engine-logs");
    Path log = logs.resolve("20261019-084812-1A2B3C4D.log");
    assumeTrue(
        Files.getFileAttributeView(logs, PosixFileAttributeView.class) != null,
        "Denying deletion this way needs POSIX permissions");
    try (AutoCloseable ignored = denyParentWrite(logs)) {
      assumeFalse(Files.isWritable(logs), "Permissions are not enforced for this user");

      assertThrows(IOException.class, () -> RetiredStrengthPolicyCache.removeFrom(userHome));

      assertTrue(Files.isRegularFile(log), "The log stays so the next start retries");
      assertFalse(exists(cache.resolve(KEY + ".json")), "Other cache files are still removed");
      assertFalse(exists(cache.resolve("policy-analysis.cfg")));
      assertTrue(Files.isDirectory(cache), "The log folder keeps the cache folder");
    }

    assertTrue(RetiredStrengthPolicyCache.removeFrom(userHome));
    for (Path file : written) assertFalse(exists(file), file.toString());
    assertFalse(exists(userHome.resolve(".lizzie")));
  }

  /** What the estimate wrote: policies, an unfinished write, its configuration and KataGo logs. */
  private List<Path> estimateFiles() throws IOException {
    Path cache = cacheFolder();
    Path logs = Files.createDirectories(cache.resolve("engine-logs"));
    List<Path> files =
        List.of(
            write(cache.resolve(KEY + ".json")),
            write(cache.resolve(OTHER_KEY + ".json")),
            write(cache.resolve(KEY + "18446744073709551615.tmp")),
            write(cache.resolve(OTHER_KEY + "7.tmp")),
            write(cache.resolve("policy-analysis.cfg")),
            write(logs.resolve("20261019-084812-1A2B3C4D.log")),
            write(logs.resolve("20261020-000000-0F9E8D7C.log")));
    return files;
  }

  private Path cacheFolder() throws IOException {
    return Files.createDirectories(
        userHome.resolve(".lizzie").resolve("strength-humansl40-policy-cache"));
  }

  private static Path write(Path file) throws IOException {
    return Files.writeString(file, file.getFileName().toString());
  }

  private static boolean exists(Path path) {
    return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
  }

  private static boolean createSymbolicLink(Path link, Path target) {
    try {
      Files.createSymbolicLink(link, target);
      return true;
    } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
      return false;
    }
  }

  private static void createJunction(Deque<Path> junctions, Path junction, Path target)
      throws Exception {
    Process mklink =
        new ProcessBuilder(
                "cmd.exe", "/d", "/c", "mklink", "/J", junction.toString(), target.toString())
            .redirectErrorStream(true)
            .start();
    String output = new String(mklink.getInputStream().readAllBytes(), Charset.defaultCharset());
    assertEquals(0, mklink.waitFor(), output);
    junctions.push(junction);
  }
}
