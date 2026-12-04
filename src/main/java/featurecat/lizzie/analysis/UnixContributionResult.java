package featurecat.lizzie.analysis;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import jnr.constants.platform.Errno;
import jnr.constants.platform.OpenFlags;
import jnr.ffi.LibraryLoader;
import jnr.ffi.Platform;
import jnr.ffi.annotations.SaveError;
import jnr.posix.POSIX;
import jnr.posix.POSIXFactory;

/** Opens results without waiting for FIFO writers and reads only from verified regular files. */
final class UnixContributionResult {
  // jnr-posix supplies fstat for the host ABI. openat is the directory-relative form of open.
  public interface LibC {
    @SaveError int openat(int directory, String name, int flags);
  }

  private static final POSIX SYSTEM = POSIXFactory.getPOSIX();
  private static final LibC LIBC = LibraryLoader.create(LibC.class)
      .load(Platform.getNativePlatform().getStandardCLibraryName());

  private UnixContributionResult() {}

  static byte[] readLocal(Path file) throws IOException {
    // Trusted local engines can report absolute paths and files reached through symlinks.
    int fd = openPath(file, false);
    try {
      return readRegularPrefix(fd);
    } catch (IOException failure) {
      throw new IOException("Could not read contribution result " + file, failure);
    } finally {
      SYSTEM.close(fd);
    }
  }

  static byte[] readShared(Path root, Path relative) throws IOException {
    int fd = openPath(root, true);
    try {
      for (int i = 0; i < relative.getNameCount(); i++) {
        int child = openChild(fd, relative.getName(i), i + 1 < relative.getNameCount());
        SYSTEM.close(fd);
        fd = child;
      }
      return readRegularPrefix(fd);
    } finally {
      SYSTEM.close(fd);
    }
  }

  private static int openPath(Path path, boolean directory) throws IOException {
    if (!SYSTEM.isNative() || !OpenFlags.O_NONBLOCK.defined() || !OpenFlags.O_CLOEXEC.defined()
        || !OpenFlags.O_NOCTTY.defined()
        || (directory && (!OpenFlags.O_DIRECTORY.defined() || !OpenFlags.O_NOFOLLOW.defined()))) {
      throw new IOException("Safe native Unix file access unavailable");
    }
    int fd = SYSTEM.open(path.toString(), readFlags(directory), 0);
    if (fd < 0) throw error(SYSTEM.errno());
    return fd;
  }

  // The caller owns the returned descriptor until it finishes inspecting and reading it.
  static int openChild(int parent, Path name, boolean directory) throws IOException {
    int flags = readFlags(directory) | OpenFlags.O_NOFOLLOW.intValue();
    int fd = LIBC.openat(parent, name.toString(), flags);
    if (fd < 0) throw error(jnr.ffi.Runtime.getRuntime(LIBC).getLastError());
    return fd;
  }

  private static int readFlags(boolean directory) {
    return OpenFlags.O_RDONLY.intValue() | OpenFlags.O_CLOEXEC.intValue()
        | OpenFlags.O_NONBLOCK.intValue() | OpenFlags.O_NOCTTY.intValue()
        | (directory ? OpenFlags.O_DIRECTORY.intValue() : 0);
  }

  static byte[] readRegularPrefix(int fd) throws IOException {
    var stat = SYSTEM.allocateStat();
    if (SYSTEM.fstat(fd, stat) < 0) throw error(SYSTEM.errno());
    if (!stat.isFile()) throw new FileNotFoundException("Not a regular contribution result file");
    var bytes = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    while (bytes.size() < ContributionResultFile.MAX_PREFIX_BYTES) {
      int limit = Math.min(buffer.length, ContributionResultFile.MAX_PREFIX_BYTES - bytes.size());
      int n = SYSTEM.read(fd, buffer, limit);
      if (n < 0) {
        int errno = SYSTEM.errno();
        if (errno == Errno.EINTR.intValue()) continue;
        throw error(errno);
      }
      if (n == 0) break;
      bytes.write(buffer, 0, n);
    }
    return bytes.toByteArray();
  }

  private static IOException error(int errno) {
    return errno == Errno.ENOENT.intValue() ? new NoSuchFileException("Contribution result")
        : new IOException("Could not read contribution result (errno " + errno + ")");
  }
}
