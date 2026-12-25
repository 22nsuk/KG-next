package featurecat.lizzie.util;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
}
