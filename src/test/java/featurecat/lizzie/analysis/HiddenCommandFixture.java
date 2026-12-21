package featurecat.lizzie.analysis;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

/** One user-hidden engine command and the failures a launch of it produces. */
public final class HiddenCommandFixture {
  private HiddenCommandFixture() {}

  public static final List<String> ARGV =
      List.of(
          "C:\\HiddenVault7\\engines\\katago.exe",
          "gtp",
          "-model",
          "D:\\models\\secret-net-b40.bin.gz",
          "-config",
          "D:\\HiddenVault7\\host-token-q9.cfg",
          "-override-config",
          "numSearchThreads=8,serverPass=Q9pass");

  public static final String COMMAND = String.join(" ", ARGV);

  /** Text that must never survive anywhere a hidden command is presented or persisted. */
  public static final List<String> CANARIES =
      List.of("HiddenVault7", "secret-net-b40", "host-token-q9", "Q9pass");

  public static final String WORKING_DIRECTORY = "C:\\HiddenVault7";

  /** Engine output that names a runtime library under the hidden engine's directory. */
  public static final String DLL_FAILURE_LINE =
      "Could not find C:\\HiddenVault7\\engines\\cudnn64_9.dll";

  /**
   * Engine output naming libraries KG-next does not require, spelled like runtime families: an API
   * set carrying a hidden word, and a CUDA runtime of a version no runtime profile names.
   */
  public static final List<String> UNCONFIRMED_LIBRARY_LINES =
      List.of(
          "Could not find api-ms-win-HiddenVault7-l1-1-0.dll", "cudart64_93179.dll was not found");

  /** The names in {@link #UNCONFIRMED_LIBRARY_LINES}, as the output parser reports them. */
  public static final List<String> UNCONFIRMED_LIBRARIES =
      List.of("api-ms-win-HiddenVault7-l1-1-0.dll", "cudart64_93179.dll");

  /** Parts of {@link #UNCONFIRMED_LIBRARIES} no shared hidden-command record may contain. */
  public static final List<String> UNCONFIRMED_LIBRARY_FRAGMENTS =
      List.of("api-ms-win", "cudart64_");

  /** The JDK's own failure for starting {@link #ARGV} in {@link #WORKING_DIRECTORY}. */
  public static IOException processCreateFailure() {
    return launchFailure(ARGV, WORKING_DIRECTORY);
  }

  /** Starts a program that cannot exist and returns the exception the JDK raised for it. */
  public static IOException launchFailure(List<String> argv, String directory) {
    ProcessBuilder builder = new ProcessBuilder(argv);
    if (directory != null) builder.directory(new File(directory));
    try {
      Process process = builder.start();
      process.destroyForcibly();
      throw new AssertionError("Fixture program unexpectedly started: " + argv.get(0));
    } catch (IOException expected) {
      return expected;
    }
  }

  public static void assertNoCanary(String text) {
    assertNoFragment(text, CANARIES);
  }

  /**
   * The random tag {@code LogRecordAuthenticator} puts right after the level of a shared log record
   * header ({@code SanitizingEncoder.RECORD_HEADER}). It names nothing, and a three-letter fragment
   * turns up in about one tag in 6,400. Only that header field is skipped: the same text anywhere
   * else in a record, or in text that is not a log record, is checked as written.
   */
  private static final Pattern RECORD_HEADER_PROOF =
      Pattern.compile(
          "^(\\S{10}\\s+\\S{12}\\s+(?:TRACE|DEBUG|INFO|WARN|ERROR)) proof=[A-Za-z0-9_-]{43}",
          Pattern.MULTILINE);

  public static void assertNoFragment(String text, List<String> fragments) {
    if (text == null) return;
    String searched = RECORD_HEADER_PROOF.matcher(text).replaceAll("$1 proof=");
    for (String fragment : fragments) {
      if (searched.contains(fragment)) {
        throw new AssertionError("Hidden command fragment '" + fragment + "' leaked into: " + text);
      }
    }
  }
}
