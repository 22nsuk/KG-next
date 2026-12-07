package featurecat.lizzie.gui;

import featurecat.lizzie.util.OsPlatform;
import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Objects;

/**
 * The directory entry a queued save writes, compared by its name alone so the event thread never
 * touches the filesystem. Directory paths may alias each other, and a volume may treat case,
 * Unicode normalization or a Windows 8.3 short name as the same entry, so two destinations
 * conflict whenever their names could match. A reservation covers every name that starts with its
 * prefix until the reserved save's result supplies the rest.
 *
 * <p>The queue reads a destination under its own lock; only the disk worker resolves one.
 */
final class SgfSaveDestination {
  private Path path;
  private String nameKey;
  private final boolean reservation;
  private boolean needsLookup;

  private SgfSaveDestination(Path path, String name, boolean reservation) {
    this.path = path;
    this.reservation = reservation;
    nameKey = Normalizer.normalize(name, Normalizer.Form.NFD);
    // A DOS 8.3 alternate name has at most twelve characters, including the dot.
    needsLookup = path != null && path.getFileName() != null && OsPlatform.isWindows()
        && name.length() <= 12;
  }

  /** The file a save will replace. */
  static SgfSaveDestination file(Path path) {
    return new SgfSaveDestination(path, Objects.toString(path.getFileName(), ""), false);
  }

  /** Every file whose name starts with {@code namePrefix}, until the reserved save writes one. */
  static SgfSaveDestination reservation(String namePrefix) {
    return new SgfSaveDestination(null, namePrefix, true);
  }

  boolean conflictsWith(SgfSaveDestination other) {
    return covers(other.nameKey) || other.covers(nameKey);
  }

  private boolean covers(String name) {
    return reservation
        ? name.regionMatches(true, 0, nameKey, 0, nameKey.length())
        : name.equalsIgnoreCase(nameKey);
  }

  /** Whether the name may be a Windows short name that the disk worker must expand first. */
  boolean needsLookup() {
    return needsLookup;
  }

  /**
   * On the disk worker: the entry to replace and publish. A short name is expanded to the long
   * name it stands for, so the queue, the atomic replacement and the published path agree.
   */
  Path resolve() throws IOException {
    if (needsLookup) {
      try {
        // Expand the leaf only: replacement addresses the entry, including a symlink itself.
        Path leaf = path.toRealPath(LinkOption.NOFOLLOW_LINKS).getFileName();
        path = path.resolveSibling(leaf);
        nameKey = Normalizer.normalize(leaf.toString(), Normalizer.Form.NFD);
      } catch (NoSuchFileException missing) {
        // For a new file the requested spelling creates the directory entry.
      }
      needsLookup = false;
    }
    return path;
  }
}
