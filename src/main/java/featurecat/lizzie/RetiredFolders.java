package featurecat.lizzie;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** Folder checks for the one-time cleanups that remove what retired features left behind. */
final class RetiredFolders {
  private RetiredFolders() {}

  /**
   * Whether {@code path} is a folder itself. {@code Files.isDirectory(path, NOFOLLOW_LINKS)} is not
   * enough: Java reports a Windows junction as a directory that is not a symbolic link, so the
   * files behind it and the junction would be deleted. Reparse points show up as {@code
   * isOther()}.
   */
  static boolean isPlainDirectory(Path path) {
    try {
      BasicFileAttributes attributes =
          Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      return attributes.isDirectory() && !attributes.isOther();
    } catch (IOException unreadable) {
      return false;
    }
  }
}
