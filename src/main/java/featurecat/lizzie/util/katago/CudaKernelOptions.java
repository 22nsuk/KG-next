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
import java.util.Optional;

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
   * The kernel switches as one launch or measurement sees them.
   *
   * <p>Capture it once with {@link #current()} and give the same value to every part of that run
   * (its command, its CUDA compatibility probe and what it records), so a change in KataGo Auto
   * Setup halfway through cannot leave them disagreeing.
   */
  public record Choice(boolean fusedFfnDisabled) {
    /** Reads the saved switch now. */
    public static Choice current() {
      Config config = Lizzie.config;
      return new Choice(config != null && config.katagoCudaFusedFfnDisabled);
    }

    /**
     * Returns the overrides KG-next adds when launching {@code executable} with {@code command}.
     *
     * <p>Empty when the switch is at its default, when the executable is not a bundled CUDA build
     * (TensorRT, OpenCL, Metal and user-supplied engines are left alone), or when the command
     * already sets the key itself: a value the user typed into the engine command always wins.
     */
    public Map<String, String> launchOverrides(Path executable, List<String> command) {
      if (!fusedFfnDisabled || !appliesTo(executable) || typedValue(command).isPresent()) {
        return Map.of();
      }
      return Map.of(FUSED_FFN_OVERRIDE, "false");
    }

    /** Returns {@code command} with {@link #launchOverrides} added; the input is not changed. */
    public List<String> withLaunchOverrides(List<String> command, Path executable) {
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
     * Returns the kernel keys a launch of {@code command} ends up with: the value typed into the
     * command, or else what {@link #launchOverrides} adds. A CUDA compatibility probe runs with
     * these, so it tests the kernel the engine will use.
     */
    public Map<String, String> effectiveOverrides(Path executable, List<String> command) {
      if (!appliesTo(executable)) {
        return Map.of();
      }
      Optional<String> typed = typedValue(command);
      return typed.isPresent()
          ? Map.of(FUSED_FFN_OVERRIDE, typed.get())
          : launchOverrides(executable, command);
    }
  }

  /** {@link Choice#launchOverrides} with the switch as saved now. */
  public static Map<String, String> launchOverrides(Path executable, List<String> command) {
    return Choice.current().launchOverrides(executable, command);
  }

  /** {@link Choice#withLaunchOverrides} with the switch as saved now. */
  public static List<String> withLaunchOverrides(List<String> command, Path executable) {
    return Choice.current().withLaunchOverrides(command, executable);
  }

  /**
   * Returns the suffix that binds a CUDA compatibility probe result to the kernel keys it ran with
   * ({@link Choice#effectiveOverrides}), or an empty string when there are none, so probe markers
   * saved before these switches existed stay valid.
   */
  public static String probeSignatureSuffix(Map<String, String> kernelOverrides) {
    if (kernelOverrides == null || kernelOverrides.isEmpty()) {
      return "";
    }
    List<String> keys = new ArrayList<>(kernelOverrides.keySet());
    keys.sort(null);
    StringBuilder suffix = new StringBuilder(SIGNATURE_PREFIX);
    for (int i = 0; i < keys.size(); i++) {
      if (i > 0) {
        suffix.append(',');
      }
      suffix.append(keys.get(i)).append('=').append(kernelOverrides.get(keys.get(i)));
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

  /**
   * Returns the {@code cudaUseFusedFFN} value typed into {@code command}. KataGo matches config
   * keys exactly (ConfigParser keeps them in a std::map), so a key spelled with other letter case
   * is an unused key to the engine and is not the user's value here either.
   */
  private static Optional<String> typedValue(List<String> command) {
    if (command == null || command.isEmpty()) {
      return Optional.empty();
    }
    try {
      return KataGoCommandSpec.parse(command).overrideValue(FUSED_FFN_OVERRIDE);
    } catch (IllegalArgumentException malformed) {
      return Optional.empty();
    }
  }
}
