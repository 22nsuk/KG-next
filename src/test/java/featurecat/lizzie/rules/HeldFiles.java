package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.nio.file.ExtendedOpenOption;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Files that another program lets nobody read, replace or rename. Windows does all of that itself for
 * a file that is open without sharing. Elsewhere no program can stop a rename, so a test must also
 * refuse the files in {@link #toRefuse}.
 */
final class HeldFiles {
  private static final boolean WINDOWS = File.separatorChar == '\\';
  private final Map<Path, FileChannel> held = new LinkedHashMap<>();

  void hold(Path file) throws IOException {
    if (WINDOWS) {
      held.put(
          file,
          FileChannel.open(
              file,
              Set.of(
                  StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ,
                  ExtendedOpenOption.NOSHARE_WRITE, ExtendedOpenOption.NOSHARE_DELETE)));
    } else {
      assertTrue(file.toFile().setReadable(false, false));
      held.put(file, null);
    }
    assertFalse(Files.isReadable(file), "needs a user without all rights");
  }

  void release(Path file) throws IOException {
    if (!held.containsKey(file)) return;
    FileChannel channel = held.remove(file);
    if (channel != null) channel.close();
    else file.toFile().setReadable(true);
  }

  void releaseAll() throws IOException {
    for (Path file : List.copyOf(held.keySet())) release(file);
  }

  List<Path> toRefuse() {
    return WINDOWS ? List.of() : List.copyOf(held.keySet());
  }
}
