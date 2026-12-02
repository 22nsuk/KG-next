package featurecat.lizzie.util;

import featurecat.lizzie.logging.SgfObservation;
import java.io.IOException;
import java.nio.file.Path;

/** Writes a captured SGF without exposing a truncated destination, even when replacement fails. */
public final class AtomicSgfFileWriter {
  private AtomicSgfFileWriter() {}

  @FunctionalInterface
  interface Replacement {
    void replace(Path staged, Path target) throws IOException;
  }

  public static void write(Path target, String sgf) throws IOException {
    write(target, sgf, false);
  }

  public static void write(Path target, String sgf, boolean protectDiagnostics) throws IOException {
    write(target, sgf, AtomicTextFileWriter::replaceAtomically, protectDiagnostics);
  }

  static void write(Path target, String sgf, Replacement replacement) throws IOException {
    write(target, sgf, replacement, false);
  }

  private static void write(
      Path target, String sgf, Replacement replacement, boolean protectDiagnostics) throws IOException {
    Path destination = target.toAbsolutePath().normalize();
    try {
      AtomicTextFileWriter.write(destination, sgf, replacement::replace);
      SgfObservation.record("save", "ok", destination.toString(), null, protectDiagnostics);
    } catch (IOException | RuntimeException failure) {
      SgfObservation.record("save", "failed", destination.toString(), failure, protectDiagnostics);
      throw failure;
    }
  }
}
