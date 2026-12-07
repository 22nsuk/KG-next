package featurecat.lizzie.gui;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.logging.SgfObservation;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.util.AtomicTextFileWriter;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** An automatic analysis result keeps its original output name and frozen board across retries. */
final class AnalysisResultSave {
  final File source;
  private final File workDirectory = Lizzie.config.getWorkDirectory();
  private final String analyzedLabel = Lizzie.resourceBundle.getString("Leelaz.analyzed");
  private final String timestamp = new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
  private SGFParser.SaveSnapshot snapshot;

  AnalysisResultSave(File source) {
    this.source = source;
  }

  void submit(Board board, BoardHistoryList history, BooleanSupplier current,
      Consumer<Path> success, Consumer<Throwable> failure) {
    Consumer<Throwable> reportFailure = error -> {
      SgfObservation.recordSave(error);
      failure.accept(error);
    };
    Path output;
    try {
      if (snapshot == null) snapshot = SGFParser.captureSaveSnapshot(board, history, false);
      output = outputPath(source, workDirectory, analyzedLabel, timestamp);
    } catch (IOException | RuntimeException error) {
      reportFailure.accept(error);
      return;
    }
    // Naming the file lets this save run before contribution saves that cannot write it.
    SgfSaveCoordinator.submitFileSave(output, destination -> {
      String sgf = snapshot.serialize();
      prepareDirectory(destination.getParent());
      AtomicTextFileWriter.write(destination, sgf);
      SgfObservation.recordSave(null);
      return destination;
    }, current, success, reportFailure);
  }

  /** The output file. Computed on the event thread, so it must not touch the filesystem. */
  static Path outputPath(File sourceFile, File workDirectory, String analyzedLabel, String timestamp)
      throws IOException {
    if (workDirectory == null) throw new IOException("Application work directory is unavailable");
    Path directory;
    String filename;
    if (sourceFile == null) {
      directory = workDirectory.toPath().toAbsolutePath().normalize().resolve("AnalyzedGames");
      filename = timestamp + ".sgf";
    } else {
      directory = sourceFile.toPath().toAbsolutePath().normalize().getParent();
      if (directory == null) directory = workDirectory.toPath().toAbsolutePath().normalize();
      String name = sourceFile.getName();
      int extension = name.lastIndexOf('.');
      String stem = extension > 0 ? name.substring(0, extension) : name;
      filename = stem + "_" + analyzedLabel + "_" + timestamp + ".sgf";
    }
    return directory.resolve(filename);
  }

  static void prepareDirectory(Path directory) throws IOException {
    Files.createDirectories(directory);
    if (!Files.isDirectory(directory) || !Files.isWritable(directory)) {
      throw new IOException("Auto-analysis directory is not writable: " + directory);
    }
  }
}
