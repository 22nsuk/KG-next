package featurecat.lizzie.util;

import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import featurecat.lizzie.util.katago.tuning.KataGoMeasuredFingerprint;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
      String cache =
          runtimeDirectory.resolve("katago-openvino-cache").toAbsolutePath().normalize().toString();
      // The ONNX engines run KataGo 1.18, which splits an override at every comma, also a quoted
      // one, and stops. The engine starts without a cache too.
      if (cache.indexOf(',') < 0) {
        options.put("onnxOpenVINOCacheDir", cache);
      }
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
   * provider, and when KG-next cannot be sure to read either as KataGo does: it does not know then
   * what it would replace. Like KataGo, this tells keys apart by case.
   */
  static List<String> withMissingOptions(
      List<String> command,
      Path enginePath,
      List<Path> configs,
      Path runtimeDirectory,
      BooleanSupplier cancelled) {
    Map<String, String> options = forEngine(enginePath, runtimeDirectory);
    if (options.isEmpty()
        || configs.isEmpty()
        || command.stream().anyMatch(KataGoOnnxOptions::mayHoldProvider)) {
      return command;
    }
    try {
      KataGoCommandSpec spec = KataGoCommandSpec.parse(command);
      Set<String> configured = configuredOptions(options.keySet(), configs, cancelled);
      if (configured.contains(PROVIDER)) {
        return command;
      }
      options.keySet().removeAll(configured);
      return spec.withManagedOverrides(options);
    } catch (IOException | IllegalArgumentException unreadable) {
      return command;
    }
  }

  /**
   * Whether KataGo may read a provider where KG-next sees none, so that anything but a plain
   * command stays untouched. KataGo takes an option and its value also from one argument, splits it
   * at the first space, and reads no option after {@code --}. A quote that is still in an argument
   * is gone when a Windows engine gets it, and KataGo 1.18 splits an override at a comma in quotes.
   */
  private static boolean mayHoldProvider(String argument) {
    return argument.contains(PROVIDER)
        || argument.startsWith("-config ")
        || argument.startsWith("-override-config ")
        || argument.indexOf('"') >= 0
        || argument.equals("--")
        || argument.equals("-ignore_rest");
  }

  private static Set<String> configuredOptions(
      Set<String> keys, List<Path> configs, BooleanSupplier cancelled) throws IOException {
    Set<String> configured = new HashSet<>();
    for (Path file : KataGoMeasuredFingerprint.configFiles(configs, cancelled)) {
      for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
        String key = line.trim().split("[\\s=#]", 2)[0];
        if (keys.contains(key)) {
          configured.add(key);
        }
      }
    }
    return configured;
  }
}
