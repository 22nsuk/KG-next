package featurecat.lizzie.analysis;

import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.platform.win32.WinNT;
import featurecat.lizzie.util.OsPlatform;
import featurecat.lizzie.util.SgfFileReader;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Reads bounded SGF prefixes and confines external SSH results to the launch directory. */
final class ContributionResultFile {
  // Only root metadata is needed. Long move trees may continue beyond this prefix.
  static final int MAX_PREFIX_BYTES = 8 * 1024 * 1024;
  private static final LinkOption NO_FOLLOW = LinkOption.NOFOLLOW_LINKS;
  private static final Pattern DOS_DEVICE = Pattern.compile(
      "(?i)(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9\u00b9\u00b2\u00b3]) *(?:\\..*)?");

  private ContributionResultFile() {}

  static String readSharedPrefix(Path directory, String reportedPath) throws IOException {
    Path root = directory.toAbsolutePath().normalize();
    Path relative = relativeResult(root, Path.of(reportedPath));
    byte[] bytes = OsPlatform.isWindows()
        ? readWindows(root, relative) : UnixContributionResult.readShared(root, relative);
    return SgfFileReader.decode(bytes);
  }

  static String readLocalPrefix(Path directory, String reportedPath) throws IOException {
    Path file = directory.resolve(reportedPath);
    if (!Files.isReadable(file)) return "";
    if (!OsPlatform.isWindows()) return SgfFileReader.decode(UnixContributionResult.readLocal(file));
    try (var input = new java.io.FileInputStream(file.toFile())) {
      return SgfFileReader.decode(readBytes(input));
    }
  }

  static Path relativeResult(Path root, Path reported) throws IOException {
    if (reported.getRoot() != null && !reported.isAbsolute()) throw unmappedResult();
    Path file = root.resolve(reported).normalize();
    // Reject other drives and network shares before performing any I/O on a reported name.
    if (!file.startsWith(root) || file.equals(root)
        || (root.getParent() == null && !root.toString().startsWith("\\\\"))) {
      throw unmappedResult();
    }
    return root.relativize(file);
  }

  private static IOException unmappedResult() {
    return new IOException("Unmapped contribution result");
  }

  private static byte[] readBytes(InputStream input) throws IOException {
    return input.readNBytes(MAX_PREFIX_BYTES);
  }

  private static byte[] readWindows(Path root, Path relative) throws IOException {
    return readWindows(root, relative, component -> {});
  }

  /** {@code held} sees each component once its handle is open and checked; tests use it. */
  static byte[] readWindows(Path root, Path relative, Consumer<Path> held) throws IOException {
    // Windows has no SecureDirectoryStream. Keep each component open without write/delete
    // sharing so it cannot be renamed, deleted or replaced before the final read. Windows enforces
    // share modes only for handles with data or delete access, so each handle also asks for
    // FILE_READ_DATA (FILE_LIST_DIRECTORY on a directory). An attribute-only handle would let a
    // directory be renamed and replaced by a junction before its child is opened.
    var handles = new ArrayDeque<WinNT.HANDLE>();
    Kernel32 kernel = Kernel32.INSTANCE;
    Path current = root;
    try {
      for (Path name : relative) {
        String text = name.toString();
        if (text.endsWith(".") || text.endsWith(" ") || DOS_DEVICE.matcher(text).matches()) {
          throw unmappedResult();
        }
        current = current.resolve(name);
        String path = current.toString();
        String nativePath = path.startsWith("\\\\")
            ? "\\\\?\\UNC\\" + path.substring(2) : "\\\\?\\" + path;
        var handle = kernel.CreateFile(nativePath,
            WinNT.FILE_READ_ATTRIBUTES | WinNT.FILE_READ_DATA,
            WinNT.FILE_SHARE_READ, null, WinNT.OPEN_EXISTING,
            WinNT.FILE_FLAG_OPEN_REPARSE_POINT | WinNT.FILE_FLAG_BACKUP_SEMANTICS, null);
        if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
          int error = kernel.GetLastError();
          if (error == WinError.ERROR_FILE_NOT_FOUND || error == WinError.ERROR_PATH_NOT_FOUND) {
            throw new NoSuchFileException(text);
          }
          throw new IOException("Could not open contribution result component (" + error + ")");
        }
        handles.push(handle);
        var attributes = Files.readAttributes(current, BasicFileAttributes.class, NO_FOLLOW);
        if (attributes.isSymbolicLink() || attributes.isOther()) throw unmappedResult();
        held.accept(current);
      }
      if (!Files.isRegularFile(current, NO_FOLLOW)) {
        throw new FileNotFoundException("Not a regular contribution result file");
      }
      try (var input = Files.newInputStream(current, NO_FOLLOW)) {
        return readBytes(input);
      }
    } finally {
      for (var handle : handles) kernel.CloseHandle(handle);
    }
  }
}
