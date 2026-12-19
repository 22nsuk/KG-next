package featurecat.lizzie.util.katago;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Launch-time CUDA kernel switches for bundled KataGo CUDA engines.
 *
 * <p>The only switch today turns KataGo's CUTLASS fused FFN kernel off. KG-next never forces the
 * kernel on: {@code cudaUseFusedFFN=true} stops engines without CUTLASS and GPUs below compute
 * capability 8.0 from starting, while the engine default ({@code auto}) already picks the kernel
 * where it is safe. With the default setting this class adds nothing, so launch commands stay
 * byte-for-byte unchanged.
 */
public final class CudaKernelOptions {
  /** {@code config.txt} {@code ui} key; {@code true} means the fused FFN kernel is turned off. */
  public static final String FUSED_FFN_DISABLED_KEY = "katago-cuda-fused-ffn-disabled";

  static final String FUSED_FFN_OVERRIDE = "cudaUseFusedFFN";

  private static final String SIGNATURE_PREFIX = "|cudaOptions=";

  private CudaKernelOptions() {}

  /**
   * Returns the overrides KG-next adds when launching {@code executable} with {@code command}.
   *
   * <p>Empty when the setting is at its default, when the executable is not a bundled CUDA build
   * (TensorRT, OpenCL, Metal and user-supplied engines are left alone), or when the command already
   * sets the key itself: a value the user typed into the engine command always wins.
   */
  public static Map<String, String> launchOverrides(Path executable, List<String> command) {
    Config config = Lizzie.config;
    return launchOverrides(executable, command, config != null && config.katagoCudaFusedFfnDisabled);
  }

  static Map<String, String> launchOverrides(
      Path executable, List<String> command, boolean fusedFfnDisabled) {
    if (!fusedFfnDisabled || !appliesTo(executable) || userSets(command, FUSED_FFN_OVERRIDE)) {
      return Map.of();
    }
    return Map.of(FUSED_FFN_OVERRIDE, "false");
  }

  /** Returns {@code command} with {@link #launchOverrides} added; the input list is not changed. */
  public static List<String> withLaunchOverrides(List<String> command, Path executable) {
    if (command == null) {
      return null;
    }
    Map<String, String> overrides = launchOverrides(executable, command);
    if (overrides.isEmpty()) {
      return command;
    }
    try {
      return KataGoCommandSpec.parse(command).withManagedOverrides(overrides);
    } catch (IllegalArgumentException malformed) {
      // A dangling -override-config is reported by KataGo itself; do not mask it here.
      return command;
    }
  }

  /**
   * Returns the suffix that binds a CUDA compatibility probe result to the kernel switches it ran
   * with, or an empty string at the default setting so existing probe markers stay valid.
   */
  public static String probeSignatureSuffix(Path executable) {
    Map<String, String> overrides = launchOverrides(executable, List.of());
    if (overrides.isEmpty()) {
      return "";
    }
    List<String> keys = new ArrayList<>(overrides.keySet());
    keys.sort(null);
    StringBuilder suffix = new StringBuilder(SIGNATURE_PREFIX);
    for (int i = 0; i < keys.size(); i++) {
      if (i > 0) {
        suffix.append(',');
      }
      suffix.append(keys.get(i)).append('=').append(overrides.get(keys.get(i)));
    }
    return suffix.toString();
  }

  /** Returns whether the kernel switches can apply to {@code executable}. */
  public static boolean appliesTo(Path executable) {
    if (executable == null || !Config.isBundledKataGoExecutable(executable)) {
      return false;
    }
    String backend = KataGoRuntimeHelper.resolveNvidiaBackend(executable);
    if (backend == null) {
      return false;
    }
    String normalized = backend.toLowerCase(Locale.ROOT);
    return !normalized.equals("nvidia-tensorrt") && !normalized.equals("nvidia50-trt");
  }

  /** Saves the fused FFN switch; the next engine start uses it. */
  public static void setFusedFfnDisabled(boolean disabled) throws IOException {
    Config config = Lizzie.config;
    if (config == null || config.uiConfig == null) {
      return;
    }
    synchronized (config) {
      config.updateConfigSections((ui, leelaz) -> ui.put(FUSED_FFN_DISABLED_KEY, disabled));
      config.katagoCudaFusedFfnDisabled = disabled;
    }
  }

  private static boolean userSets(List<String> command, String key) {
    if (command == null || command.isEmpty()) {
      return false;
    }
    try {
      return KataGoCommandSpec.parse(command).hasOverrideMatching(key::equalsIgnoreCase);
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }
}
