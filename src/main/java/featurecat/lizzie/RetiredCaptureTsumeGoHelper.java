package featurecat.lizzie;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Removes the tsumego screen-capture helper that earlier builds extracted into the work directory.
 * The feature and its bundled jar are gone, so nothing runs the extracted copy any more.
 */
final class RetiredCaptureTsumeGoHelper {
  /** Where earlier builds extracted the helper, relative to the work directory. */
  static final String HELPER_DIR_NAME = "captureTsumeGo";

  static final String HELPER_JAR_NAME = "CaptureTsumeGo1.2.jar";

  private RetiredCaptureTsumeGoHelper() {}

  /**
   * Deletes {@code captureTsumeGo/CaptureTsumeGo1.2.jar} under {@code workDirectory}, then the
   * {@code captureTsumeGo} folder if nothing else is in it. Only a folder itself is cleaned: a
   * symbolic link, a Windows junction or any other reparse point in its place is left alone, and so
   * is a linked jar. Other files are left alone too. A failed deletion leaves the file for the next
   * start to retry.
   *
   * @return whether the jar or the folder was removed
   */
  static boolean removeExtractedJar(Path workDirectory) throws IOException {
    Path folder = workDirectory.resolve(HELPER_DIR_NAME);
    if (!RetiredFolders.isPlainDirectory(folder)) {
      return false;
    }
    boolean removed = false;
    Path jar = folder.resolve(HELPER_JAR_NAME);
    if (Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) {
      Files.delete(jar);
      removed = true;
    }
    try {
      Files.delete(folder);
      removed = true;
    } catch (DirectoryNotEmptyException keptForOtherFiles) {
      // Something other than the helper is in the folder; leave it to the user.
    }
    return removed;
  }
}
