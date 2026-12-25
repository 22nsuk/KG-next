package featurecat.lizzie.util;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The whole content of an automatic record was read and it is not a record, so another try cannot
 * help. A file that cannot be read, such as a locked one, must stay an ordinary {@link IOException}.
 */
public final class DamagedRecordException extends IOException {
  private static final long serialVersionUID = 1L;
  private final transient Path record;

  public DamagedRecordException(String message, Path record, Throwable cause) {
    super(message + ": " + record, cause);
    this.record = record;
  }

  public Path record() {
    return record;
  }

  /** Called on the shared save worker. Makes way for the next save and keeps the content. */
  public Path setAside() throws IOException {
    for (int suffix = 0; ; suffix++) {
      try {
        return Files.move(record, backup(suffix));
      } catch (FileAlreadyExistsException existing) {
        // An earlier one stays too.
      }
    }
  }

  /** The name that {@link #setAside} gives the record as long as nothing else takes it. */
  public Path nextBackup() {
    int suffix = 0;
    while (Files.exists(backup(suffix), LinkOption.NOFOLLOW_LINKS)) suffix++;
    return backup(suffix);
  }

  private Path backup(int suffix) {
    return record.resolveSibling(
        record.getFileName() + ".unreadable-backup" + (suffix == 0 ? "" : "." + suffix));
  }

  /**
   * Called on the shared save worker, for a record that is not damaged but may be the newest one and
   * about to be replaced. The copy, such as {@code autoGame1-copy.sgf}, can be opened as it is.
   * Trying again does not add another copy of the same content.
   */
  public static void keepCopy(Path record) throws IOException {
    String name = record.getFileName().toString();
    int extension = name.lastIndexOf('.');
    for (int suffix = 1; ; suffix++) {
      Path copy =
          record.resolveSibling(
              name.substring(0, extension)
                  + "-copy"
                  + (suffix == 1 ? "" : "-" + suffix)
                  + name.substring(extension));
      try (var content = Files.newInputStream(record)) {
        FileChannel created;
        try {
          created =
              FileChannel.open(copy, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException existing) {
          if (hasSameContent(record, copy)) return;
          continue;
        }
        // From here on the copy is ours, so an incomplete one may be deleted.
        try (created) {
          content.transferTo(Channels.newOutputStream(created));
          // The record itself is replaced next, and that is on the disk at once.
          created.force(true);
        } catch (IOException failure) {
          try {
            Files.deleteIfExists(copy);
          } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
          }
          throw failure;
        }
        return;
      }
    }
  }

  /**
   * Called on the shared save worker, before a game that nobody has opened yet may be replaced. A
   * record that cannot be read can often still be renamed.
   *
   * @return whether the record may be replaced now
   */
  public static boolean keepSafe(Path record) {
    if (Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) return true;
    try {
      if (Files.isRegularFile(record)) {
        keepCopy(record);
        return true;
      }
    } catch (IOException unreadable) {
      // Renaming it keeps it too.
    }
    return moveAside(record);
  }

  /**
   * Called on the shared save worker after a record could not be replaced. Another program may let
   * it be renamed. One that can be read stays: then something else, such as a full disk, failed.
   *
   * @return whether trying again can help
   */
  public static boolean makeWayIfUnreadable(Path record) {
    if (Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) return false;
    try (var content = Files.newInputStream(record)) {
      content.read();
      return false;
    } catch (IOException unreadable) {
      return moveAside(record);
    }
  }

  /** Called on the shared save worker. Another program may hold it. */
  public static boolean moveAside(Path record) {
    try {
      new DamagedRecordException("Unreadable automatic record", record, null).setAside();
      return true;
    } catch (IOException held) {
      return false;
    }
  }

  /** A copy that cannot be read counts as another one. A record that cannot fails when copied. */
  private static boolean hasSameContent(Path record, Path copy) {
    try {
      return Files.mismatch(record, copy) == -1;
    } catch (IOException unreadable) {
      return false;
    }
  }
}
