package featurecat.lizzie.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * What an automatic record held when it was read. The file is shared with syncs, backups and other
 * programs, so reading it twice may give two games. Everything that is decided about a record and
 * done with it uses one such reading: judging it, opening it, promoting it and recognizing it later.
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
    AutomaticRecord now = read(path);
    return bytes == null
        ? isAbsent() == now.isAbsent() && isUnreadable() == now.isUnreadable()
        : content.equals(now.content);
  }
}
