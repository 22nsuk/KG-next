package featurecat.lizzie.util;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;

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
    return keep(record, true);
  }

  /** Called on the shared save worker, for a record that recovery may be about to replace. */
  public static Path keepCopy(Path record) throws IOException {
    return keep(record, false);
  }

  private static Path keep(Path record, boolean move) throws IOException {
    for (int suffix = 0; ; suffix++) {
      Path kept =
          record.resolveSibling(
              record.getFileName() + ".unreadable-backup" + (suffix == 0 ? "" : "." + suffix));
      try {
        return move ? Files.move(record, kept) : Files.copy(record, kept);
      } catch (FileAlreadyExistsException existing) {
        // An earlier one stays too.
      }
    }
  }
}
