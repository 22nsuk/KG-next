package featurecat.lizzie.util;

import featurecat.lizzie.logging.SgfObservation;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Writes a captured SGF without exposing a truncated destination, even when replacement fails. */
public final class AtomicSgfFileWriter {
  private AtomicSgfFileWriter() {}

  @FunctionalInterface
  interface Replacement {
    void replace(Path staged, Path target) throws IOException;
  }

  public static void write(Path target, String sgf) throws IOException {
    write(target, sgf, AtomicTextFileWriter::replaceAtomically);
  }

  /** Copies a record as it is. Writing its decoded text would also keep a wrong guess at it. */
  public static void write(Path target, byte[] record) throws IOException {
    write(target, ByteBuffer.wrap(record), AtomicTextFileWriter::replaceAtomically);
  }

  static void write(Path target, String sgf, Replacement replacement) throws IOException {
    write(target, StandardCharsets.UTF_8.encode(sgf), replacement);
  }

  private static void write(Path target, ByteBuffer content, Replacement replacement)
      throws IOException {
    try {
      AtomicTextFileWriter.write(target, content, replacement::replace);
      SgfObservation.recordSave(null);
    } catch (IOException | RuntimeException failure) {
      SgfObservation.recordSave(failure);
      throw failure;
    }
  }
}
