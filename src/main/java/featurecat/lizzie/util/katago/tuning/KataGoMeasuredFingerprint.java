package featurecat.lizzie.util.katago.tuning;

import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupSnapshot;
import featurecat.lizzie.util.NvidiaGpuDetector.GpuInfo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;

/** Fresh content identity for one measured launch; never hashes model files on the event thread. */
public final class KataGoMeasuredFingerprint {
  private static final Set<String> SCENE_TUNING_KEYS =
      Set.of(
          "numSearchThreads",
          "numAnalysisThreads",
          "numSearchThreadsPerAnalysisThread",
          "nnMaxBatchSize");
  // Evidence runs use distinct output directories. Only locations are ignored, never log behavior.
  private static final Set<String> OUTPUT_LOCATION_KEYS =
      Set.of("homeDataDir", "logDir", "logFile", "logDirDated");

  private KataGoMeasuredFingerprint() {}

  public static JSONObject capture(SetupSnapshot snapshot, GpuInfo gpu) throws IOException {
    return capture(snapshot, gpu, snapshot == null ? List.of() : snapshot.sourceArguments);
  }

  public static JSONObject capture(
      SetupSnapshot snapshot, GpuInfo gpu, List<String> effectiveCommand) throws IOException {
    return capture(snapshot, gpu, effectiveCommand, () -> false);
  }

  public static JSONObject capture(
      SetupSnapshot snapshot,
      GpuInfo gpu,
      List<String> effectiveCommand,
      BooleanSupplier cancelled) throws IOException {
    if (SwingUtilities.isEventDispatchThread())
      throw new IOException("Fingerprint requires a worker thread");
    checkCancelled(cancelled);
    if (snapshot == null
        || gpu == null
        || gpu.name.isBlank()
        || gpu.driverVersion.isBlank()
        || gpu.memoryMiB <= 0) throw new IOException("Incomplete local engine or GPU identity");
    List<Path> configs = configPaths(snapshot);
    if (configs.isEmpty()) throw new IOException("No configuration file in the engine command");
    List<Path> files = configFiles(configs, cancelled);
    List<String> included = new ArrayList<>();
    for (Path file : files.subList(1, files.size())) included.add(sha256(file, cancelled));
    Map<String, String> semantics = new TreeMap<>();
    KataGoCommandSpec.parse(effectiveCommand)
        .effectiveOverrides()
        .forEach(
            (key, value) -> {
              if (!SCENE_TUNING_KEYS.contains(key) && !OUTPUT_LOCATION_KEYS.contains(key))
                semantics.put(key, value);
            });
    validateArguments(effectiveCommand);
    return new JSONObject()
        .put("engineSha256", sha256(snapshot.enginePath, cancelled))
        .put("modelSha256", sha256(snapshot.activeWeightPath, cancelled))
        .put("configSha256", sha256(configs.get(0), cancelled))
        .put("configIncludes", new JSONArray(included))
        .put("gpuName", gpu.name)
        .put("driverVersion", gpu.driverVersion)
        .put("memoryMiB", gpu.memoryMiB)
        .put("commandSemantics", new JSONObject(semantics));
  }

  private static List<Path> configPaths(SetupSnapshot snapshot) throws IOException {
    List<Path> paths = new ArrayList<>();
    List<String> args = snapshot.sourceArguments;
    for (int index = 2; index < args.size(); index++) {
      if ("-config".equals(args.get(index)) || "--config".equals(args.get(index))) {
        if (++index >= args.size()) throw new IOException("Missing configuration argument");
        Path path = Path.of(args.get(index));
        paths.add(path.isAbsolute() ? path : snapshot.executionDirectory.resolve(path));
      }
    }
    return paths;
  }

  private static void validateArguments(List<String> arguments) throws IOException {
    if (arguments.size() < 2
        || !("gtp".equals(arguments.get(1)) || "analysis".equals(arguments.get(1)))) {
      throw new IOException("Only direct local GTP or analysis commands support measured profiles");
    }
    Set<String> valued =
        Set.of(
            "-model",
            "--model",
            "-weights",
            "--weights",
            "-config",
            "--config",
            "-override-config",
            "--override-config");
    for (int index = 2; index < arguments.size(); index++) {
      String token = arguments.get(index);
      if (valued.contains(token)) {
        if (++index >= arguments.size()) throw new IOException("Missing command argument");
      } else if (!"-quit-without-waiting".equals(token)) {
        throw new IOException("Unmeasured command argument: " + token);
      }
    }
  }

  /**
   * The configuration files KataGo reads for {@code configs}, the {@code -config} files in the
   * order KataGo applies them: each one followed by the files it includes, depth first, each as
   * its real path (every link followed). Throws for a directive other than {@code @include}, an
   * absolute or repeated include, more than 64 files or a file over 4 MiB, which a measured
   * fingerprint or a probe key cannot follow.
   */
  public static List<Path> configFiles(List<Path> configs, BooleanSupplier cancelled)
      throws IOException {
    List<Path> files = new ArrayList<>();
    Set<Path> visited = new HashSet<>();
    for (Path config : configs) collectConfigFiles(config, visited, files, cancelled);
    return files;
  }

  private static void collectConfigFiles(
      Path path, Set<Path> visited, List<Path> files, BooleanSupplier cancelled)
      throws IOException {
    checkCancelled(cancelled);
    Path real = path.toRealPath();
    if (visited.size() >= 64 || !visited.add(real))
      throw new IOException("Repeated or excessive config includes");
    files.add(real);
    if (Files.size(real) > 4 * 1024 * 1024) throw new IOException("Configuration file too large");
    for (String raw : Files.readAllLines(real)) {
      checkCancelled(cancelled);
      String line = raw.split("#", 2)[0].trim();
      if (!line.startsWith("@")) continue;
      String[] directive = line.split("[\\s=]+", 2);
      if (directive.length != 2 || !"@include".equals(directive[0])) {
        throw new IOException("Unsupported config directive");
      }
      String value = directive[1].trim();
      if (value.length() >= 2
          && ((value.startsWith("\"") && value.endsWith("\""))
              || (value.startsWith("'") && value.endsWith("'"))))
        value = value.substring(1, value.length() - 1);
      Path child = Path.of(value);
      // KataGo takes repeated quotes off too, so a name that still has one may be another file.
      if (value.isBlank() || child.isAbsolute() || value.matches("[\"'].*|.*[\"']"))
        throw new IOException("Unsupported config include path");
      // KataGo resolves an include from the directory of the path it opened the including file
      // by, as written (config_parser.cpp): through a link to that file, the link's directory,
      // not its target's. The file system then follows links and ".." as it does for KataGo.
      collectConfigFiles(
          path.toAbsolutePath().getParent().resolve(child), visited, files, cancelled);
    }
  }

  /** Intentionally fresh: same-length replacements with preserved timestamps must invalidate. */
  public static String sha256(Path path) throws IOException {
    return sha256(path, () -> false);
  }

  public static String sha256(Path path, BooleanSupplier cancelled) throws IOException {
    checkCancelled(cancelled);
    if (path == null) throw new IOException("Missing fingerprint input");
    BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class);
    if (!before.isRegularFile()) throw new IOException("Fingerprint input is not a regular file");
    MessageDigest hash;
    try {
      hash = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
    try (InputStream input = Files.newInputStream(path)) {
      byte[] buffer = new byte[64 * 1024];
      while (true) {
        checkCancelled(cancelled);
        int count = input.read(buffer);
        if (count < 0) break;
        hash.update(buffer, 0, count);
      }
    }
    checkCancelled(cancelled);
    BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class);
    if (before.size() != after.size()
        || !before.lastModifiedTime().equals(after.lastModifiedTime())
        || !Objects.equals(before.fileKey(), after.fileKey()))
      throw new IOException("Fingerprint input changed while reading");
    return HexFormat.of().formatHex(hash.digest());
  }

  private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
    if (cancelled.getAsBoolean()) throw new CancellationException("Fingerprint cancelled");
    if (Thread.currentThread().isInterrupted()) throw new IOException("Fingerprint cancelled");
  }
}
