package featurecat.lizzie.util.katago.tuning;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Shell32Util;
import java.io.File;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;

/**
 * A child process that reports the arguments it received the way KataGo reads them: on Windows
 * it splits its own command line with CommandLineToArgvW, as KataGo's mainargs.cpp does, and
 * elsewhere it takes them as the system passed them.
 */
public final class ReceivedArguments {
  /** {@code java -cp <classpath> <this class> <output>} come before the arguments under test. */
  private static final int OWN_ARGUMENTS = 5;

  /** Read from the file system, as some tests simulate another os.name. */
  private static final boolean WINDOWS = File.separatorChar == '\\';

  private ReceivedArguments() {}

  /**
   * Starts {@code command} with this class in place of its program and returns the arguments
   * after the program, as that program receives them.
   */
  public static List<String> of(List<String> command, Path workDirectory) throws Exception {
    Path output = Files.createTempFile(workDirectory, "received", ".json");
    List<String> child = new ArrayList<>();
    String java = WINDOWS ? "java.exe" : "java";
    child.add(Path.of(System.getProperty("java.home"), "bin", java).toString());
    child.add("-cp");
    child.add(classPath());
    child.add(ReceivedArguments.class.getName());
    child.add(output.toString());
    child.addAll(command.subList(1, command.size()));
    Process process = new ProcessBuilder(child).redirectErrorStream(true).start();
    String printed = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
      process.destroyForcibly();
      throw new IllegalStateException("The argument recorder failed: " + printed);
    }
    JSONArray received = new JSONArray(Files.readString(output, StandardCharsets.UTF_8));
    List<String> arguments = new ArrayList<>(received.length());
    for (int i = 0; i < received.length(); i++) {
      arguments.add(received.getString(i));
    }
    return arguments;
  }

  /** The override settings KataGo reads from what it receives when {@code command} runs. */
  public static Map<String, String> settings(List<String> command, Path workDirectory)
      throws Exception {
    return read(of(command, workDirectory));
  }

  /**
   * The override settings KataGo reads from the arguments it received. A key given an empty value
   * is not among them: KataGo removes it (ConfigParser::overrideKeys).
   */
  public static Map<String, String> read(List<String> received) {
    List<String> command = new ArrayList<>(List.of("katago"));
    command.addAll(received);
    // What arrived is past the Windows command line: KataGo reads it as it is.
    Map<String, String> settings =
        new HashMap<>(KataGoCommandSpec.parse(command, false).effectiveOverrides());
    settings.values().removeIf(String::isEmpty);
    return settings;
  }

  /** Whether KataGo 1.19 reads the overrides it received instead of stopping on them. */
  public static boolean readsWhole(List<String> received) {
    List<String> command = new ArrayList<>(List.of("katago"));
    command.addAll(received);
    return KataGoCommandSpec.parse(command, false).readable();
  }

  public static void main(String[] args) throws Exception {
    List<String> received;
    if (WINDOWS) {
      String line = Kernel32.INSTANCE.GetCommandLineW().getWideString(0);
      String[] split = Shell32Util.CommandLineToArgv(line);
      received = Arrays.asList(split).subList(OWN_ARGUMENTS, split.length);
    } else {
      received = Arrays.asList(args).subList(1, args.length);
    }
    Files.writeString(
        Path.of(args[0]), new JSONArray(received).toString(), StandardCharsets.UTF_8);
  }

  private static String classPath() throws URISyntaxException {
    List<String> entries = new ArrayList<>();
    for (Class<?> type :
        List.of(ReceivedArguments.class, Native.class, Shell32Util.class, JSONArray.class)) {
      entries.add(
          Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
    }
    return String.join(File.pathSeparator, entries);
  }

  private interface Kernel32 extends Library {
    Kernel32 INSTANCE = Native.load("kernel32", Kernel32.class);

    Pointer GetCommandLineW();
  }
}
