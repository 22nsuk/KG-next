package featurecat.lizzie.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * What an automatic record held when it was read. The file is shared with syncs, backups and other
 * programs, so reading it twice may give two games. Everything that is decided about a record and
 * done with it uses one such reading: judging, copying, opening, promoting and recognizing it later.
 * Right before a record is replaced, {@link #isUnchanged} tells whether the decision still holds.
 */
public final class AutomaticRecord {
  private final Path path;
  /** Null when there was nothing to read. */
  private final byte[] bytes;
  /** Null when the record was read or absent. */
  private final IOException failure;
  private final String content;

  private AutomaticRecord(Path path, byte[] bytes, IOException failure) {
    this.path = path;
    this.bytes = bytes;
    this.failure = failure;
    this.content = bytes == null ? null : AutomaticSaveIntent.digest(bytes);
  }

  public static AutomaticRecord read(Path path) {
    try {
      return new AutomaticRecord(path, Files.readAllBytes(path), null);
    } catch (IOException failure) {
      return Files.notExists(path, LinkOption.NOFOLLOW_LINKS)
          ? new AutomaticRecord(path, null, null)
          : new AutomaticRecord(path, null, failure);
    }
  }

  public Path path() {
    return path;
  }

  public boolean isAbsent() {
    return bytes == null && failure == null;
  }

  public boolean isUnreadable() {
    return failure != null;
  }

  /** The bytes as they were read; null when absent. */
  public byte[] bytes() throws IOException {
    if (failure != null) throw new IOException("Cannot read the automatic record", failure);
    return bytes;
  }

  /** The text that opens as the game; null when absent or unreadable. */
  public String sgf() {
    return bytes == null ? null : SgfFileReader.decode(bytes);
  }

  /** Identifies what the record held; null when absent or unreadable. */
  public String content() {
    return content;
  }

  /** Whether the file still is as it was read. One that could not be read must be so still. */
  public boolean isUnchanged() {
    return holdsSameAs(read(path));
  }

  private boolean holdsSameAs(AutomaticRecord other) {
    return bytes == null
        ? isAbsent() == other.isAbsent() && isUnreadable() == other.isUnreadable()
        : content.equals(other.content);
  }

  /** A record is not the one any more that was judged. Judging it again can help. */
  public static final class ChangedException extends IOException {
    private static final long serialVersionUID = 1L;

    ChangedException(Path record) {
      super("The automatic record has changed meanwhile: " + record);
    }
  }

  /**
   * Called on the shared save worker, before a game that nobody has opened yet may be replaced. The
   * copy gets what was read, not what the file holds by now. One that could not be read can often
   * still be renamed. Nobody knows then what it holds.
   *
   * @param makesWay whether the record is renamed instead of copied, because it does not open
   * @return whether the record may be replaced now
   */
  public boolean keep(boolean makesWay) throws ChangedException {
    if (isAbsent() || (makesWay && moveAside())) return true;
    if (!isUnreadable()) {
      try {
        writeCopy();
        return true;
      } catch (IOException noCopy) {
        // Renaming it keeps it too.
      }
    }
    return moveAside();
  }

  /**
   * Called on the shared save worker after a record could not be replaced. Another program may let
   * it be renamed. One that can be read stays: then something else, such as a full disk, failed.
   *
   * @return whether trying again can help
   */
  public static boolean makeWayIfUnreadable(Path path) throws ChangedException {
    AutomaticRecord now = read(path);
    return now.isUnreadable() && now.moveAside();
  }

  /**
   * Renames the record and then looks at what was renamed: nothing can take its place any more. When
   * it is something else, it goes back and must be judged.
   *
   * @return false when another program holds it
   */
  private boolean moveAside() throws ChangedException {
    Path moved;
    try {
      moved = new DamagedRecordException("Unreadable automatic record", path, null).setAside();
    } catch (IOException held) {
      return false;
    }
    if (holdsSameAs(read(moved))) return true;
    try {
      Files.move(moved, path);
    } catch (IOException taken) {
      // Yet another one has arrived. Both stay.
    }
    throw new ChangedException(path);
  }

  /**
   * The copy, such as {@code autoGame1-copy.sgf}, can be opened as it is. Trying again does not add
   * another copy of the same content.
   */
  private void writeCopy() throws IOException {
    String name = path.getFileName().toString();
    int extension = name.lastIndexOf('.');
    for (int suffix = 1; ; suffix++) {
      Path copy =
          path.resolveSibling(
              name.substring(0, extension)
                  + "-copy"
                  + (suffix == 1 ? "" : "-" + suffix)
                  + name.substring(extension));
      FileChannel created;
      try {
        created = FileChannel.open(copy, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      } catch (FileAlreadyExistsException existing) {
        // One that cannot be read counts as another one.
        if (content.equals(read(copy).content)) return;
        continue;
      }
      // From here on the copy is ours, so an incomplete one may be deleted.
      try (created) {
        ByteBuffer rest = ByteBuffer.wrap(bytes);
        while (rest.hasRemaining()) created.write(rest);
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
