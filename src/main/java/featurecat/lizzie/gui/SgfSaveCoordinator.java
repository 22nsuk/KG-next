package featurecat.lizzie.gui;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.enginegame.EngineGamePresentation;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.util.AtomicSgfFileWriter;
import featurecat.lizzie.util.Utils;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileNameExtensionFilter;
import org.json.JSONObject;

/** Captures on the UI thread; the save worker serializes detached inputs and writes their SGF. */
public final class SgfSaveCoordinator {
  enum Mode {
    NORMAL(false, false, false, true),
    RAW(true, false, false, true),
    RAW_COMMENT(true, true, false, false),
    CURRENT_BRANCH(true, false, true, false);

    final boolean raw;
    final boolean comments;
    final boolean branch;
    final boolean updateCurrentFile;

    Mode(boolean raw, boolean comments, boolean branch, boolean updateCurrentFile) {
      this.raw = raw;
      this.comments = comments;
      this.branch = branch;
      this.updateCurrentFile = updateCurrentFile;
    }
  }

  private static final SgfSaveQueue SAVES =
      new SgfSaveQueue(
          new ThreadPoolExecutor(
              1,
              1,
              30,
              TimeUnit.SECONDS,
              new ArrayBlockingQueue<>(16),
              task -> {
                Thread worker = new Thread(task, "lizzie-sgf-save");
                worker.setDaemon(true);
                return worker;
              }),
          SwingUtilities::invokeLater,
          AtomicSgfFileWriter::write);

  // EDT-owned. Independent files can commit out of order; each UI field follows its latest
  // successful save that still belongs to the displayed game.
  private static long manualSaveSequence;
  private static long publishedFileSequence;
  private static long publishedFolderSequence;

  private SgfSaveCoordinator() {}

  /**
   * A save whose files the queue cannot see. It waits for every earlier request, including a
   * contribution whose result is still being read. Use {@link #submitFileSave} for one known file.
   */
  static <T> CompletableFuture<T> submitSave(
      SgfSaveQueue.IOOperation<T> operation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    return SAVES.submit(operation, stillCurrent, success, failure);
  }

  /** A save to one known file; it may run before earlier requests that cannot name that file. */
  static <T> CompletableFuture<T> submitFileSave(
      Path target, SgfSaveQueue.FileOperation<T> operation, BooleanSupplier stillCurrent,
      Consumer<T> success, Consumer<Throwable> failure) {
    return SAVES.submitFile(target, operation, stillCurrent, success, failure);
  }

  static <T> CompletableFuture<T> submitPreparedSave(
      SgfSaveQueue.Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    return SAVES.submitPrepared(preparation, stillCurrent, success, failure);
  }

  /** Saves an already captured automatic result; only immutable payloads cross to the worker. */
  public static CompletableFuture<Path> saveCaptured(
      Path target, String snapshot, BooleanSupplier stillCurrent,
      Consumer<Path> success, Consumer<Throwable> failure) {
    return saveCaptured(target, () -> snapshot, stillCurrent, success, failure);
  }

  public static CompletableFuture<Path> saveCaptured(
      Path target, SGFParser.SaveSnapshot snapshot, BooleanSupplier stillCurrent,
      Consumer<Path> success, Consumer<Throwable> failure) {
    return saveCaptured(target, snapshot::serialize, stillCurrent, success, failure);
  }

  private static CompletableFuture<Path> saveCaptured(
      Path target, SgfSaveQueue.IOOperation<String> snapshot, BooleanSupplier stillCurrent,
      Consumer<Path> success, Consumer<Throwable> failure) {
    Path destination = target.toAbsolutePath().normalize();
    return SAVES.submitFile(
        destination, path -> writeCaptured(path, snapshot.run()),
        stillCurrent, success, failure);
  }

  /** Prepare one contribution on the owner thread when its destination is ready to write. */
  public record ContributionFile(Path directory, String namePrefix, CompletableFuture<String> result,
      java.util.function.Supplier<SGFParser.SaveSnapshot> snapshot) {
    private SgfSaveQueue.IOOperation<Path> prepareWrite(String resolved) {
      SGFParser.SaveSnapshot prepared = snapshot.get();
      return () -> write(resolved, prepared);
    }

    private Path write(String resolved, SGFParser.SaveSnapshot prepared) throws IOException {
      String stem = safeFileName(namePrefix + "(" + resolved + ")");
      if (stem.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 250) {
        stem = shortenContributionStem(stem);
      }
      Path destination = directory.resolve(stem + ".sgf").normalize();
      if (!directory.equals(destination.getParent())) {
        throw new IOException("Invalid contribution filename");
      }
      return writeCaptured(destination, prepared.serializeWithResult(resolved));
    }
  }

  /** Register the write order now. Neither a deferred capture nor its result occupies the worker. */
  public static CompletableFuture<Path> reserveContribution(String prefix,
      CompletableFuture<ContributionFile> capture, BooleanSupplier stillCurrent,
      Consumer<Path> success, Consumer<Throwable> failure) {
    String safePrefix = safeFileName(prefix);
    String reserved = shortenContributionStem(safePrefix);
    if (reserved.length() < safePrefix.length()) {
      // A shortened prefix could end inside a combining sequence. Reserve through a stable separator.
      reserved = reserved.substring(0, reserved.lastIndexOf('_') + 1);
    }
    var result = capture.thenCompose(ContributionFile::result);
    return SAVES.submitReservation(
        reserved, result, () -> capture.join().prepareWrite(result.join()),
        stillCurrent, success, failure);
  }

  public static void renewContribution(CompletableFuture<Path> reservation) {
    SAVES.renewReservation(reservation);
  }

  private static String shortenContributionStem(String stem) {
    int length = Math.min(60, stem.codePointCount(0, stem.length()));
    return stem.substring(0, stem.offsetByCodePoints(0, length));
  }

  private static Path writeCaptured(Path destination, String sgf) throws IOException {
    Files.createDirectories(destination.getParent());
    AtomicSgfFileWriter.write(destination, sgf);
    return destination;
  }

  private static String safeFileName(String name) {
    return name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}\\p{Cs}]", "_");
  }

  static void chooseAndSave(Mode mode) {
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> chooseAndSave(mode));
      return;
    }
    Leelaz engine = Lizzie.leelaz;
    boolean pondering =
        engine != null && engine.isPondering() && !EngineGamePresentation.current().playing();
    if (pondering) engine.togglePonder();
    try {
      JSONObject filesystem = Lizzie.config.persisted.getJSONObject("filesystem");
      JFileChooser chooser = new JFileChooser(filesystem.getString("last-folder"));
      chooser.setFileFilter(new FileNameExtensionFilter("*.sgf", "SGF"));
      chooser.setMultiSelectionEnabled(false);
      String name = Lizzie.board.getHistory().getGameInfo().getSaveFileName();
      String timestamp = new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
      chooser.setSelectedFile(new File(name.isEmpty() ? timestamp : safeFileName(name) + "_" + timestamp));
      if (chooser.showSaveDialog(Lizzie.frame) != JFileChooser.APPROVE_OPTION) return;
      File target = LizzieFrame.sgfSaveTarget(chooser.getSelectedFile());
      if (target.exists()
          && JOptionPane.showConfirmDialog(
                  Lizzie.frame,
                  Lizzie.resourceBundle.getString("LizzieFrame.prompt.sgfExists"),
                  Lizzie.resourceBundle.getString("LizzieFrame.warning"),
                  JOptionPane.OK_CANCEL_OPTION)
              != JOptionPane.OK_OPTION) return;
      captureAndSave(mode, target);
    } finally {
      if (pondering
          && Lizzie.leelaz == engine
          && !engine.isPondering()
          && !engine.restsOnTheUsersTurn()) engine.togglePonder();
    }
  }

  static void saveOriginal(File target) {
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> saveOriginal(target));
      return;
    }
    captureAndSave(Mode.NORMAL, target);
  }

  static void savePlayedGame(
      Board board,
      BoardHistoryList history,
      BoardHistoryNode root,
      Consumer<IOException> onFailure) {
    try {
      requireCurrentGame(board, history, root);
      String name = history.getGameInfo().getSaveFileName();
      SGFParser.SaveSnapshot snapshot = SGFParser.captureSnapshot(board, false, false, false);
      requireCurrentGame(board, history, root);
      String timestamp = new SimpleDateFormat("yyyy-MM-dd-HH-mmss").format(new Date());
      // Player names are display text, not paths (including on Windows).
      String safeName = safeFileName(name);
      // Leave room for the timestamp and unique suffix even with four-byte UTF-8 characters.
      int nameLength = Math.min(48, safeName.codePointCount(0, safeName.length()));
      safeName = safeName.substring(0, safeName.offsetByCodePoints(0, nameLength));
      String prefix = timestamp + (safeName.isEmpty() ? "" : "(" + safeName + ")") + "-";
      Path directory = Lizzie.config.getWorkDirectory().toPath().resolve("MyGames");
      submitSave(
          () -> writePlayedGame(directory, prefix, snapshot.serialize()),
          () -> true,
          ignored -> {},
          failure -> playedGameSaveFailed(onFailure, failure));
    } catch (IOException | RuntimeException failure) {
      playedGameSaveFailed(onFailure, failure);
    }
  }

  private static Path writePlayedGame(Path directory, String prefix, String snapshot)
      throws IOException {
    Files.createDirectories(directory);
    // Reservation and cleanup are disk operations too. They must never run on the event thread.
    Path target = Files.createTempFile(directory, prefix, ".sgf");
    try {
      AtomicSgfFileWriter.write(target, snapshot);
      return target;
    } catch (IOException | RuntimeException failure) {
      try {
        BasicFileAttributes attributes =
            Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        // Preserve a completed SGF after any post-commit error; only remove our empty reservation.
        if (attributes.isRegularFile() && attributes.size() == 0) Files.deleteIfExists(target);
      } catch (NoSuchFileException absent) {
        // There is no reservation left to remove.
      } catch (IOException cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
  }

  private static void requireCurrentGame(
      Board board, BoardHistoryList history, BoardHistoryNode root) throws IOException {
    if (Lizzie.board != board || board.getHistory() != history || history.getStart() != root) {
      throw new IOException("The completed game changed before its SGF could be captured");
    }
  }

  private static void playedGameSaveFailed(Consumer<IOException> onFailure, Throwable failure) {
    onFailure.accept(
        failure instanceof IOException
            ? (IOException) failure
            : new IOException("Could not save the completed game", failure));
  }

  private static void captureAndSave(Mode mode, File target) {
    Board board = Lizzie.board;
    BoardHistoryList history = board.getHistory();
    BoardHistoryNode root = history.getStart();
    JSONObject filesystem = Lizzie.config.persisted.getJSONObject("filesystem");
    try {
      SGFParser.SaveSnapshot snapshot =
          SGFParser.captureSnapshot(board, mode.raw, mode.comments, mode.branch);
      long sequence = ++manualSaveSequence;
      SAVES.submit(
          target.toPath(),
          snapshot::serialize,
          () ->
              Lizzie.board == board && board.getHistory() == history && history.getStart() == root,
          destination -> {
            if (mode.updateCurrentFile && sequence > publishedFileSequence) {
              LizzieFrame.curFile = destination.toFile();
              publishedFileSequence = sequence;
            }
            if (target.getParent() != null && sequence > publishedFolderSequence) {
              filesystem.put("last-folder", target.getParent());
              publishedFolderSequence = sequence;
            }
          },
          failure -> showFailure());
    } catch (IOException | RuntimeException failure) {
      showFailure();
    }
  }

  private static void showFailure() {
    Utils.showMsg(Lizzie.resourceBundle.getString("LizzieFrame.saveFileFailed"));
  }

  /** Await current writes and their UI completion, retaining any failure in that request set. */
  public static CompletableFuture<Void> pendingSaves() {
    return SAVES.pending();
  }

  /** Counts accepted save/edit operations, including those that subsequently fail. */
  static long acceptedSaveRevision() {
    return SAVES.acceptedRevision();
  }
}
