package featurecat.lizzie.util;

import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import featurecat.lizzie.util.katago.tuning.KataGoMeasuredFingerprint;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;

/** The options a KataGo built on ONNX Runtime needs, read from the marker KG-next installs. */
final class KataGoOnnxOptions {
  private static final String PROVIDER = "onnxProvider";

  private KataGoOnnxOptions() {}

  /**
   * The options for the engine at {@code enginePath}, the provider first; empty when its marker
   * names no ONNX backend.
   */
  static Map<String, String> forEngine(Path enginePath, Path runtimeDirectory) {
    Map<String, String> options = new LinkedHashMap<>();
    String backend = KataGoEngineLocation.readBackendMarker(enginePath);
    if ("directml".equals(backend)) {
      options.put(PROVIDER, "directml");
    } else if ("openvino".equals(backend) || "openvino-npu".equals(backend)) {
      options.put(PROVIDER, "openvino");
      options.put(
          "onnxOpenVINOCacheDir",
          runtimeDirectory
              .resolve("katago-openvino-cache")
              .toAbsolutePath()
              .normalize()
              .toString());
      if ("openvino-npu".equals(backend)) {
        options.put("onnxOpenVINODeviceType", "NPU");
      }
    }
    return options;
  }

  /**
   * Adds the options that a launch of KG-next's own engine lacks. KataGo's ONNX backend stops at
   * startup without {@code onnxProvider}, and the first-run and quick-analysis commands are written
   * without it.
   *
   * <p>An override replaces what a config file says, so {@code configs}, the {@code -config} files
   * of the command, are read first. The command is returned as it is when it or a config names a
   * provider, and when a config cannot be read: KG-next does not know then what it would replace.
   */
  static List<String> withMissingOptions(
      List<String> command,
      Path enginePath,
      List<Path> configs,
      Path runtimeDirectory,
      BooleanSupplier cancelled) {
    Map<String, String> options = forEngine(enginePath, runtimeDirectory);
    if (options.isEmpty() || configs.isEmpty()) {
      return command;
    }
    try {
      KataGoCommandSpec spec = KataGoCommandSpec.parse(command);
      Set<String> configured = configuredOptions(options.keySet(), configs, cancelled);
      if (configured.contains(PROVIDER)
          || spec.hasOverrideMatching(PROVIDER::equalsIgnoreCase)) {
        return command;
      }
      options.keySet().removeAll(configured);
      return spec.withManagedOverrides(options);
    } catch (IOException | IllegalArgumentException unreadable) {
      return command;
    }
  }

  private static Set<String> configuredOptions(
      Set<String> keys, List<Path> configs, BooleanSupplier cancelled) throws IOException {
    Set<String> configured = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    for (Path file : KataGoMeasuredFingerprint.configFiles(configs, cancelled)) {
      for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
        String key = line.trim().split("[\\s=#]", 2)[0];
        if (keys.stream().anyMatch(key::equalsIgnoreCase)) {
          configured.add(key);
        }
      }
    }
    return configured;
  }
}
