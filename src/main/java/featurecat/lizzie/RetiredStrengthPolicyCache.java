package featurecat.lizzie;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Removes the policy cache that the experimental HumanSL 40 strength estimate kept in the user's
 * home folder. The estimate is gone, so nothing reads the cache any more.
 */
final class RetiredStrengthPolicyCache {
  /** The folder in the user's home that the estimate created for its cache. */
  static final String HOME_FOLDER_NAME = ".lizzie";

  static final String CACHE_FOLDER_NAME = "strength-humansl40-policy-cache";

  /** The {@code logDir} of the estimate's KataGo policy worker, inside the cache folder. */
  static final String ENGINE_LOG_FOLDER_NAME = "engine-logs";

  /**
   * Cached policies ({@code <SHA-256>.json}), writes that never finished ({@code
   * Files.createTempFile(cache, <SHA-256>, ".tmp")} adds an unsigned random number) and the
   * worker's configuration file.
   */
  private static final Pattern CACHE_FILE =
      Pattern.compile("[0-9a-f]{64}(?:\\.json|[0-9]{1,20}\\.tmp)|policy-analysis\\.cfg");

  /** KataGo's names for logs in a {@code logDir}: {@code yyyyMMdd-HHmmss-<8 hex digits>.log}. */
  private static final Pattern ENGINE_LOG = Pattern.compile("[0-9]{8}-[0-9]{6}-[0-9A-F]{8}\\.log");

  private RetiredStrengthPolicyCache() {}

  /**
   * Deletes the files the estimate wrote in {@code .lizzie/strength-humansl40-policy-cache} under
   * {@code userHome} and in its {@code engine-logs} folder, then each of those folders if nothing
   * else is in it, and {@code .lizzie} if it is empty once the cache folder is gone. Only regular
   * files with the names the estimate gave are deleted, without entering other folders: anything
   * else keeps its folder. A symbolic link, a Windows junction or any other reparse point in place
   * of one of these folders is left alone. A failed deletion does not stop the others; the first
   * failure is thrown after them. The next start retries only while the cache folder remains: an
   * empty {@code .lizzie} that could not be deleted once the cache folder was gone is left as is.
   *
   * @return whether a file or folder was removed
   */
  static boolean removeFrom(Path userHome) throws IOException {
    Path home = userHome.resolve(HOME_FOLDER_NAME);
    Path cache = home.resolve(CACHE_FOLDER_NAME);
    if (!RetiredFolders.isPlainDirectory(home) || !RetiredFolders.isPlainDirectory(cache)) {
      return false;
    }
    Removal removal = new Removal();
    Path logs = cache.resolve(ENGINE_LOG_FOLDER_NAME);
    if (RetiredFolders.isPlainDirectory(logs)) {
      removal.deleteFiles(logs, ENGINE_LOG);
      removal.deleteFolderIfEmpty(logs);
    }
    removal.deleteFiles(cache, CACHE_FILE);
    if (removal.deleteFolderIfEmpty(cache)) {
      removal.deleteFolderIfEmpty(home);
    }
    if (removal.failure != null) {
      throw removal.failure;
    }
    return removal.removed;
  }

  private static final class Removal {
    private boolean removed;
    private IOException failure;

    void deleteFiles(Path folder, Pattern names) {
      List<Path> files = new ArrayList<>();
      try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
        for (Path entry : entries) {
          if (names.matcher(entry.getFileName().toString()).matches()
              && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
            files.add(entry);
          }
        }
      } catch (IOException unreadable) {
        record(unreadable);
      } catch (DirectoryIteratorException unreadable) {
        record(unreadable.getCause());
      }
      for (Path file : files) {
        try {
          Files.delete(file);
          removed = true;
        } catch (NoSuchFileException alreadyGone) {
          // Nothing left to remove.
        } catch (IOException kept) {
          record(kept);
        }
      }
    }

    /** Deletes {@code folder} when it is empty; returns whether it was deleted. */
    boolean deleteFolderIfEmpty(Path folder) {
      try {
        Files.delete(folder);
        removed = true;
        return true;
      } catch (DirectoryNotEmptyException keptForOtherFiles) {
        // Something the estimate did not write is in the folder; leave it to the user.
      } catch (NoSuchFileException alreadyGone) {
        // Nothing left to remove.
      } catch (IOException kept) {
        record(kept);
      }
      return false;
    }

    private void record(IOException kept) {
      if (failure == null) {
        failure = kept;
      } else {
        failure.addSuppressed(kept);
      }
    }
  }
}
